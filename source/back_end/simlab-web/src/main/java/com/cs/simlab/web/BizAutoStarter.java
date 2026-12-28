package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.engine.BizSimulationEngine;
import com.cs.simlab.common.http.FailureLog;
import com.cs.simlab.common.profile.SimProfile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 开机自动起业务流量。
 *
 * <p>默认按 steady 档常驻：进程一起来就按日内曲线调 HIS，不用上页面点“启动”。
 * HIS 没起来、账号口令没配时启动会失败，这里每 60 秒重试一次，直到成功为止；
 * 成功后停掉重试。手动在看板上“停止”之后不会被重新拉起。
 *
 * <p>所有节拍都登记在 {@link SimTickScheduler} 上，不再各自 new 线程。
 * 关掉自动档：{@code cs-sim.auto-start=false}，退回到手动点启动。
 */
@Component
public class BizAutoStarter implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BizAutoStarter.class);

    /** 自动启动失败的退避梯度（秒）：HIS 停机越久，越没必要一分钟试一次。 */
    private static final int[] BACKOFF_SECONDS = {30, 60, 120, 180};

    /** 本轮已经试过几次：只用于选退避档位和抑制日志。 */
    private final java.util.concurrent.atomic.AtomicInteger startFailures =
            new java.util.concurrent.atomic.AtomicInteger();

    private final BizSimulationEngine engine;
    private final BizSimProperties props;
    private final JourneyService journey;
    private final InfusionService infusion;
    private final RobotDispatchDemandService robotDispatch;
    private final OperationTheatreService operationTheatre;
    private final PayFlowTrafficService payFlow;
    private final MerchantOnboardService merchantOnboard;
    private final SimTickScheduler ticker;

    public BizAutoStarter(BizSimulationEngine engine, BizSimProperties props, JourneyService journey,
                          InfusionService infusion, RobotDispatchDemandService robotDispatch,
                          OperationTheatreService operationTheatre, PayFlowTrafficService payFlow,
                          MerchantOnboardService merchantOnboard, SimTickScheduler ticker) {
        this.engine = engine;
        this.props = props;
        this.journey = journey;
        this.infusion = infusion;
        this.robotDispatch = robotDispatch;
        this.operationTheatre = operationTheatre;
        this.payFlow = payFlow;
        this.merchantOnboard = merchantOnboard;
        this.ticker = ticker;
    }

    @Override
    public void run(ApplicationArguments args) {
        startNurseRoster();
        startDutyRoster();
        startDutyDoctor();
        startDutyTech();
        startDutyAdmin();
        startOperationTheatre();
        startPayFlow();
        startSettlement();
        startMerchantOnboard();
        startOpdDayEnd();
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
        // 谁没起来就退避重试：30 → 60 → 120 → 180 秒封顶。
        // 上限压到 3 分钟：HIS 重启完这一分钟车队还是空的，看板上就是"机器人全死在桩上"——
        // 封顶 10 分钟等于每次 HIS 重启都白等十分钟。
        ticker.registerAdaptive("auto-start", 0, 60, () -> {
            int round = startFailures.incrementAndGet();
            boolean verbose = round <= 3;
            if (attempt(profile, verbose)) {
                if (round > 1) {
                    log.info("业务仿真重试 {} 次后启动成功", round - 1);
                }
                startFailures.set(0);
                return -1;
            }
            long wait = BACKOFF_SECONDS[Math.min(round - 1, BACKOFF_SECONDS.length - 1)];
            if (verbose) {
                log.info("自动启动第 {} 次未成功，{} 秒后再试（HIS 不在线时不必每分钟刷一遍日志）", round, wait);
            } else {
                log.debug("自动启动第 {} 次未成功，{} 秒后再试", round, wait);
            }
            return wait;
        });
    }

    /**
     * 通用引擎与门诊链路各自拉起，谁没起来就 60 秒后重试。
     *
     * <p>门诊链路以前不自动起，看板上「running=false」而通用引擎 tps 正常，
     * 表现是「系统在跑但一天没建几个预约」——排班/挂号/接诊全在门诊链路里。
     *
     * @return 全部已就绪（true 则重试节拍收工）
     */
    private boolean attempt(SimProfile profile, boolean verbose) {
        boolean allOk = true;
        if (props.isAutoStart() && !engine.isRunning()) {
            try {
                engine.start(profile);
                log.info("业务仿真已自动启动：mode={} tps={} minutes={}", profile.mode(), profile.tps(), profile.minutes());
            } catch (Exception e) {
                allOk = false;
                startupFailed(verbose, "业务仿真自动启动未成功：{}（检查 HIS 是否在线、cs-sim.password 是否配了）", e);
            }
        }
        if (props.getJourney().isAutoStart() && !journey.isRunning()) {
            try {
                journey.start("journey", Math.max(1, props.getJourney().getAutoConcurrency()), 0);
                log.info("门诊链路已自动启动：concurrency={}", props.getJourney().getAutoConcurrency());
            } catch (Exception e) {
                allOk = false;
                startupFailed(verbose, "门诊链路自动启动未成功：{}", e);
            }
        }
        if (props.getInfusion().isAutoStart() && !infusion.status().get("running").equals(true)) {
            try {
                infusion.start(0);
                log.info("门诊输液仿真已自动启动");
            } catch (Exception e) {
                allOk = false;
                startupFailed(verbose, "门诊输液自动启动未成功：{}", e);
            }
        }
        if (props.getRobotDispatch().isAutoStart() && !robotDispatch.status().get("running").equals(true)) {
            try {
                robotDispatch.start(0);
                log.info("机器人需求发生器已自动启动");
            } catch (Exception e) {
                allOk = false;
                startupFailed(verbose, "机器人需求发生器自动启动未成功：{}（检查 HIS 是否在线、口令是否配置）", e);
            }
        }
        return allOk;
    }

    /** 前几轮打 WARN（一眼看出为什么没起来），之后降到 DEBUG：重试节拍本身会说明还在等。 */
    private static void startupFailed(boolean verbose, String pattern, Exception e) {
        if (verbose) {
            log.warn(pattern, e.getMessage());
        } else {
            log.debug(pattern, e.getMessage());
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
        ticker.registerFixed("nurse-roster", 90, 60 * 60, () -> {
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
        });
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
        ticker.registerFixed("duty-roster", 120, tick * 60L, () -> {
            try {
                Map<String, Object> r = journey.dutyRoster().run(0, false);
                log.info("总值班巡检：{}", r.get("state"));
            } catch (Exception e) {
                log.warn("总值班巡检未成功：{}", e.getMessage());
            }
        });
    }

    /**
     * 科室医生值班在岗补铺。
     *
     * <p>跟护理排班同构：按本周 + 未来周给急诊/住院科室补医生在岗班，幂等（已有在岗行跳过）。
     * 写班走科室排班员(10038)，整周审核发布走管理员(10012)。
     * 关掉：{@code cs-sim.duty-doctor.auto=false}。
     */
    private void startDutyDoctor() {
        BizSimProperties.DutyDoctor cfg = props.getDutyDoctor();
        if (!cfg.isEnabled() || !cfg.isAuto()) {
            return;
        }
        ticker.registerFixed("duty-doctor", 90, 60 * 60, () -> {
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
        });
    }

    /**
     * 医技岗在岗补铺。
     *
     * <p>与医生在岗同构：按本周 + 未来周给检验/检查/病理/超声/康复等医技科室补医技在岗班，幂等。
     * 关掉：{@code cs-sim.duty-tech.auto=false}。
     */
    private void startDutyTech() {
        BizSimProperties.DutyDoctor cfg = props.getDutyTech();
        if (!cfg.isEnabled() || !cfg.isAuto()) {
            return;
        }
        ticker.registerFixed("duty-tech", 120, 60 * 60, () -> {
            try {
                Map<String, Object> r = journey.dutyTechRoster().runAsync();
                if (r.get("code") instanceof Integer code && code == 200) {
                    log.info("医技在岗巡检已触发（本周 + 未来周）");
                } else {
                    log.info("医技在岗巡检跳过：{}", r.get("message"));
                }
            } catch (Exception e) {
                log.warn("医技在岗巡检未成功：{}", e.getMessage());
            }
        });
    }

    /**
     * 行政/前台岗在岗补铺。
     *
     * <p>与医生/医技在岗同构：体检中心前台导诊等行政窗口岗按定额补在岗班，幂等。
     * 关掉：{@code cs-sim.duty-admin.auto=false}。
     */
    private void startDutyAdmin() {
        BizSimProperties.DutyDoctor cfg = props.getDutyAdmin();
        if (!cfg.isEnabled() || !cfg.isAuto()) {
            return;
        }
        ticker.registerFixed("duty-admin", 150, 60 * 60, () -> {
            try {
                Map<String, Object> r = journey.dutyAdminRoster().runAsync();
                if (r.get("code") instanceof Integer code && code == 200) {
                    log.info("行政/前台在岗巡检已触发（本周 + 未来周）");
                } else {
                    log.info("行政/前台在岗巡检跳过：{}", r.get("message"));
                }
            } catch (Exception e) {
                log.warn("行政/前台在岗巡检未成功：{}", e.getMessage());
            }
        });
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
        ticker.registerFixed("pay-flow", 15, tick, () -> {
            try {
                Map<String, Object> r = payFlow.runOnce(0);
                if (!Integer.valueOf(200).equals(r.get("code"))) {
                    log.info("收单流量跳过：{}", r.get("message"));
                }
            } catch (Exception e) {
                log.warn("收单流量未成功：{}", e.getMessage());
            }
        });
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
        // 间隔可配：跑一次就多出几条「渠道 × 币种」批次，5 分钟一批等于结算页整天在刷屏
        int settleSeconds = Math.max(60, cfg.getSettleSeconds());
        ticker.registerFixed("settlement", 120, settleSeconds, () -> {
            try {
                Map<String, Object> r = payFlow.settleOnce();
                if (!Integer.valueOf(200).equals(r.get("code"))) {
                    log.info("清算批跳过：{}", r.get("message"));
                }
            } catch (Exception e) {
                log.warn("清算批未成功：{}", e.getMessage());
            }
        });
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
        ticker.registerFixed("merchant-onboard", 30, interval, () -> {
            try {
                Map<String, Object> r = merchantOnboard.onboardOnce();
                if (!Integer.valueOf(200).equals(r.get("code"))) {
                    log.info("商户进件跳过：{}", r.get("message"));
                }
            } catch (Exception e) {
                log.warn("商户进件未成功：{}", e.getMessage());
            }
        });
    }

    /**
     * 开诊前收口（日终结转）。
     *
     * <p>HIS 的结转定时挂在 00:10，仿真与 HIS 早上才起，那个点没人跑，于是每天的
     * 「没到院预约号」一直停在已挂号 + 待收费。门诊链路启动时 init 里已经跑过一次，
     * 这里再挂一条兜底节拍：进程常驻过夜、链路跨天重铺时也能把前一天的遗留收掉。
     *
     * <p>幂等：同一营业日只跑一次；HIS 侧也只处理「还留着遗留的日期」。
     */
    private void startOpdDayEnd() {
        ticker.registerFixed("opd-day-end", 600, 6 * 3600, () -> {
            try {
                Map<String, Object> r = journey.dayEndSettle(false);
                log.debug("日终结转兜底巡检：{}", r.get("state"));
            } catch (Exception e) {
                log.warn("日终结转兜底巡检未成功：{}", e.getMessage());
            }
        });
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
        ticker.registerFixed("operation-theatre", 60, tick, () -> {
            try {
                operationTheatre.once();
                FailureLog.clear("op:once");
            } catch (Exception e) {
                // 同一原因 5 分钟内只喊一次：手术室巡检每 tick 一轮，HIS 挂着时这行会刷满整个日志
                if (FailureLog.allow("op:once", 300)) {
                    log.warn("手术室巡检未成功：{}", e.getMessage());
                } else {
                    log.debug("手术室巡检仍未成功：{}", e.getMessage());
                }
            }
        });
    }
}