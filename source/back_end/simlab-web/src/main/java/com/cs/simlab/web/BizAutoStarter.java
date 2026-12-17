package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.engine.BizSimulationEngine;
import com.cs.simlab.common.profile.SimProfile;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 开机自动起业务流量。
 *
 * <p>默认按 steady 档常驻：进程一起来就按日内曲线调 HIS，不用上页面点“启动”。
 * HIS 没起来、账号口令没配时启动会失败，这里每 60 秒重试一次，直到成功为止；
 * 成功后停掉重试。手动在看板上“停止”之后不会被重新拉起。
 *
 * <p>关掉自动档：{@code cs-sim.auto-start=false}，退回到手动点启动。
 */
@Component
public class BizAutoStarter implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BizAutoStarter.class);

    private final BizSimulationEngine engine;
    private final BizSimProperties props;
    private final JourneyService journey;
    private final InfusionService infusion;
    private final RobotDispatchDemandService robotDispatch;
    private final OperationTheatreService operationTheatre;
    private final PayFlowTrafficService payFlow;
    private final MerchantOnboardService merchantOnboard;
    private ScheduledExecutorService retry;
    /** 护理排班补铺：独立节拍，不受门诊链路「启动成功就停重试」影响。 */
    private ScheduledExecutorService rosterTick;
    /** 总值班补铺：医疗/护理/行政/院领导带班四条线，按天往前滚。 */
    private ScheduledExecutorService dutyTick;
    /** 科室医生值班在岗补铺：急诊/住院科室按定额补医生在岗班，独立节拍。 */
    private ScheduledExecutorService dutyDoctorTick;
    /** 手术室巡检：铺台/开台/收台，同样独立于门诊链路。 */
    private ScheduledExecutorService operationTick;
    /** 收单流量：直接调 chaipay 下单，跨境这部分 HIS 造不出来。 */
    private ScheduledExecutorService payFlowTick;
    /** 结算跑批：把这段时间新收的钱滚进当天清算批，出款和账单页才有数据。 */
    private ScheduledExecutorService settleTick;
    /** 商户准入：按小时往 chaipay 进件，商户管理里持续有新商户。 */
    private ScheduledExecutorService merchantTick;

    public BizAutoStarter(BizSimulationEngine engine, BizSimProperties props, JourneyService journey,
                          InfusionService infusion, RobotDispatchDemandService robotDispatch,
                          OperationTheatreService operationTheatre, PayFlowTrafficService payFlow,
                          MerchantOnboardService merchantOnboard) {
        this.engine = engine;
        this.props = props;
        this.journey = journey;
        this.infusion = infusion;
        this.robotDispatch = robotDispatch;
        this.operationTheatre = operationTheatre;
        this.payFlow = payFlow;
        this.merchantOnboard = merchantOnboard;
    }

    @Override
    public void run(ApplicationArguments args) {
        startNurseRoster();
        startDutyRoster();
        startDutyDoctor();
        startOperationTheatre();
        startPayFlow();
        startSettlement();
        startMerchantOnboard();
        // 通用引擎、门诊链路、输液各有各的开关：只想让门诊按真实节奏跑，
        // 就关掉通用引擎（cs-sim.auto-start=false）而保留 journey.auto-start=true。
        boolean anyAuto = props.isAutoStart()
                || props.getJourney().isAutoStart()
                || props.getInfusion().isAutoStart()
                || props.getRobotDispatch().isAutoStart();
        // 一行说清这次起的是什么模式：端口被别人占着时，人容易以为「服务起来了就在造数」
        log.info("仿真模式：通用引擎={} 门诊链路={} 输液={} 机器人={}；科室在岗={} 急诊={} 手术室={}",
                onOff(props.isAutoStart()), onOff(props.getJourney().isAutoStart()),
                onOff(props.getInfusion().isAutoStart()), onOff(props.getRobotDispatch().isAutoStart()),
                onOff(props.getInpatientWard().isEnabled()), onOff(props.getEmergency().isEnabled()),
                onOff(props.getOperation().isEnabled()));
        if (!anyAuto) {
            log.info("三个自动开关都关着，业务仿真等看板手动启动");
            return;
        }
        SimProfile profile = new SimProfile(props.getAutoMode(), props.getDefaultTps(),
                props.getAutoConcurrency(), props.getAutoMinutes());
        retry = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "simlab-autostart"));
        retry.scheduleWithFixedDelay(() -> attempt(profile), 0, 60, TimeUnit.SECONDS);
    }

    /**
     * 通用引擎与门诊链路各自拉起，谁没起来就 60 秒后重试。
     *
     * <p>门诊链路以前不自动起，看板上「running=false」而通用引擎 tps 正常，
     * 表现是「系统在跑但一天没建几个预约」——排班/挂号/接诊全在门诊链路里。
     */
    private void attempt(SimProfile profile) {
        boolean allOk = true;
        if (props.isAutoStart() && !engine.isRunning()) {
            try {
                engine.start(profile);
                log.info("业务仿真已自动启动：mode={} tps={} minutes={}", profile.mode(), profile.tps(), profile.minutes());
            } catch (Exception e) {
                allOk = false;
                log.warn("业务仿真自动启动未成功：{}，60 秒后重试（检查 HIS 是否在线、cs-sim.password 是否配了）", e.getMessage());
            }
        }
        if (props.getJourney().isAutoStart() && !journey.isRunning()) {
            try {
                journey.start("journey", Math.max(1, props.getJourney().getAutoConcurrency()), 0);
                log.info("门诊链路已自动启动：concurrency={}", props.getJourney().getAutoConcurrency());
            } catch (Exception e) {
                allOk = false;
                log.warn("门诊链路自动启动未成功：{}，60 秒后重试", e.getMessage());
            }
        }
        if (props.getInfusion().isAutoStart() && !infusion.status().get("running").equals(true)) {
            try {
                infusion.start(0);
                log.info("门诊输液仿真已自动启动");
            } catch (Exception e) {
                allOk = false;
                log.warn("门诊输液自动启动未成功：{}，60 秒后重试", e.getMessage());
            }
        }
        if (props.getRobotDispatch().isAutoStart() && !robotDispatch.status().get("running").equals(true)) {
            try {
                robotDispatch.start(0);
                log.info("机器人需求发生器已自动启动");
            } catch (Exception e) {
                allOk = false;
                log.warn("机器人需求发生器自动启动未成功：{}，60 秒后重试（检查 HIS 是否在线、口令是否配置）", e.getMessage());
            }
        }
        if (allOk) {
            shutdown();
        }
    }

    private void shutdown() {
        if (retry != null) {
            retry.shutdown();
        }
    }

    private static String onOff(boolean on) {
        return on ? "开" : "关";
    }

    /**
     * 护理排班自动补铺。
     *
     * <p>补的是「本周 + 下周」：真实护士长每周都要排下一周，仿真进程常驻过夜时，
     * 周一零点过后上一周就作废了，没人补就是全病区空岗。铺班是幂等的（只填空缺格），
     * 所以这里按小时巡检，已发布周只会得到一句「无草稿」就过。
     *
     * <p>关掉：{@code cs-sim.nurse-roster.auto=false}。
     */
    private void startNurseRoster() {
        if (!props.getNurseRoster().isEnabled() || !props.getNurseRoster().isAuto()) {
            return;
        }
        rosterTick = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "simlab-nurse-roster"));
        rosterTick.scheduleWithFixedDelay(() -> {
            try {
                Map<String, Object> r = journey.nurseRoster().runAsync(null, null, 0, true, true);
                if (r.get("code") instanceof Integer code && code == 200) {
                    log.info("护理排班巡检已触发（本周 + 未来周）");
                } else {
                    log.info("护理排班巡检跳过：{}", r.get("message"));
                }
            } catch (Exception e) {
                log.warn("护理排班巡检未成功：{}", e.getMessage());
            }
        }, 90, 60 * 60, TimeUnit.SECONDS);
    }

    /**
     * 总值班补铺。
     *
     * <p>跟护理排班同构：真实医院每月下旬排下个月，仿真进程常驻时本月过完就空岗。
     * 排班是幂等的（已存在的位直接跳过），所以按天巡检没有副作用；
     * 缺权限/缺资质的线只会得到一条缺口，不会反复撞报错。
     *
     * <p>关掉：{@code cs-sim.duty-roster.auto=false}（默认就是关，靠接口手动触发）。
     */
    private void startDutyRoster() {
        BizSimProperties.DutyRoster cfg = props.getDutyRoster();
        if (!cfg.isEnabled() || !cfg.isAuto()) {
            return;
        }
        int tick = Math.max(30, cfg.getTickMinutes());
        dutyTick = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "simlab-duty-roster"));
        dutyTick.scheduleWithFixedDelay(() -> {
            try {
                Map<String, Object> r = journey.dutyRoster().run(0, false);
                log.info("总值班巡检：{}", r.get("state"));
            } catch (Exception e) {
                log.warn("总值班巡检未成功：{}", e.getMessage());
            }
        }, 120, tick * 60L, TimeUnit.SECONDS);
    }

    /**
     * 科室医生值班在岗补铺。
     *
     * <p>跟护理排班同构：按本周 + 未来周给急诊/住院科室补医生在岗班，幂等（已有在岗行跳过）。
     * 写班走医务调配员(10045)，整周审核发布走管理员(10012)。
     * 关掉：{@code cs-sim.duty-doctor.auto=false}。
     */
    private void startDutyDoctor() {
        BizSimProperties.DutyDoctor cfg = props.getDutyDoctor();
        if (!cfg.isEnabled() || !cfg.isAuto()) {
            return;
        }
        dutyDoctorTick = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "simlab-duty-doctor"));
        dutyDoctorTick.scheduleWithFixedDelay(() -> {
            try {
                Map<String, Object> r = journey.dutyDoctorRoster().runAsync();
                if (r.get("code") instanceof Integer code && code == 200) {
                    log.info("医生值班在岗巡检已触发（本周 + 未来周）");
                } else {
                    log.info("医生值班在岗巡检跳过：{}", r.get("message"));
                }
            } catch (Exception e) {
                log.warn("医生值班在岗巡检未成功：{}", e.getMessage());
            }
        }, 90, 60 * 60, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void close() {
        shutdown();
        if (rosterTick != null) {
            rosterTick.shutdownNow();
        }
        if (dutyTick != null) {
            dutyTick.shutdownNow();
        }
        if (dutyDoctorTick != null) {
            dutyDoctorTick.shutdownNow();
        }
        if (operationTick != null) {
            operationTick.shutdownNow();
        }
        if (payFlowTick != null) {
            payFlowTick.shutdownNow();
        }
        if (settleTick != null) {
            settleTick.shutdownNow();
        }
        if (merchantTick != null) {
            merchantTick.shutdownNow();
        }
    }

    /**
     * 收单流量。
     *
     * <p>跟 HIS 那条链路没关系，所以单独一条节拍：HIS 挂了、账号过期了，
     * 资金流向图的跨境那一半照样得有资金在流。第一批延迟 15 秒，
     * 等 chaipay 那边先起来；下单失败只记日志，下个节拍接着试。
     */
    private void startPayFlow() {
        BizSimProperties.PayFlow cfg = props.getPayFlow();
        if (!payFlow.enabled() || !cfg.isAuto()) {
            return;
        }
        // 节拍下限放到 1 秒：图上看的是「资金一直在流」，12 秒一批三笔只会一阵一阵
        int tick = Math.max(1, cfg.getTickSeconds());
        payFlowTick = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "simlab-payflow"));
        payFlowTick.scheduleWithFixedDelay(() -> {
            try {
                Map<String, Object> r = payFlow.runOnce(0);
                if (!Integer.valueOf(200).equals(r.get("code"))) {
                    log.info("收单流量跳过：{}", r.get("message"));
                }
            } catch (Exception e) {
                log.warn("收单流量未成功：{}", e.getMessage());
            }
        }, 15, tick, TimeUnit.SECONDS);
    }

    /**
     * 结算跑批。
     *
     * <p>真实业务是 T+1 出款，演示里没必要等到第二天：收单跑起来之后按
     * {@code cs-sim.pay-flow.settle-seconds}（默认 30 分钟）调一次
     * {@code POST /api/settlements/run}，把这段时间新收的钱滚进当天的清算批，
     * 结算批次、出款、账单才有真实数据。平台侧只结「通道已成功且未结过」的尝试，
     * 重跑不会重复计，所以这个节拍可以一直挂在那儿。
     */
    private void startSettlement() {
        BizSimProperties.PayFlow cfg = props.getPayFlow();
        if (!payFlow.enabled() || !cfg.isAuto()) {
            return;
        }
        settleTick = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "simlab-settle"));
        // 间隔可配：跑一次就多出几条「渠道 × 币种」批次，5 分钟一批等于结算页整天在刷屏
        int settleSeconds = Math.max(60, cfg.getSettleSeconds());
        settleTick.scheduleWithFixedDelay(() -> {
            try {
                Map<String, Object> r = payFlow.settleOnce();
                if (!Integer.valueOf(200).equals(r.get("code"))) {
                    log.info("清算批跳过：{}", r.get("message"));
                }
            } catch (Exception e) {
                log.warn("清算批未成功：{}", e.getMessage());
            }
        }, 120, settleSeconds, TimeUnit.SECONDS);
    }

    /**
     * 商户准入。
     *
     * <p>独立节拍，跟收单、清算互不依赖：平台重启、商户被冻结都不影响新进件。
     * 间隔由 {@code cs-sim.merchant-onboard.per-hour} 折算（10 家/小时 ≈ 6 分钟一家），
     * 均匀撒点而不是整点批量进，商户管理首屏的时间戳才像真的有人在办业务。
     * 首次延迟 30 秒，等 chaipay 与运营账号先就绪。
     */
    private void startMerchantOnboard() {
        BizSimProperties.MerchantOnboard cfg = props.getMerchantOnboard();
        if (!merchantOnboard.enabled() || !cfg.isAuto()) {
            return;
        }
        int perHour = Math.max(1, cfg.getPerHour());
        long interval = Math.max(30, 3600L / perHour);
        merchantTick = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "simlab-merchant"));
        merchantTick.scheduleWithFixedDelay(() -> {
            try {
                Map<String, Object> r = merchantOnboard.onboardOnce();
                if (!Integer.valueOf(200).equals(r.get("code"))) {
                    log.info("商户进件跳过：{}", r.get("message"));
                }
            } catch (Exception e) {
                log.warn("商户进件未成功：{}", e.getMessage());
            }
        }, 30, interval, TimeUnit.SECONDS);
    }

    /**
     * 手术室巡检。
     *
     * <p>每 tick-seconds 一次：当天还没铺台就先铺，铺完按计划时段开台/收台。
     * 第一次延迟 60 秒，等门诊链路那边的岗位池先建好——麻醉医师会话是同一个池子里取的。
     */
    private void startOperationTheatre() {
        BizSimProperties.Operation cfg = props.getOperation();
        if (!cfg.isEnabled() || !cfg.isAuto()) {
            return;
        }
        int tick = Math.max(10, cfg.getTickSeconds());
        operationTick = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "simlab-operation"));
        operationTick.scheduleWithFixedDelay(() -> {
            try {
                operationTheatre.once();
            } catch (Exception e) {
                log.warn("手术室巡检未成功：{}", e.getMessage());
            }
        }, 60, tick, TimeUnit.SECONDS);
    }
}
