package com.cs.simlab.biz.journey;

import java.util.Random;
import com.cs.simlab.biz.config.BizSimProperties;
import java.util.Random;
import com.cs.simlab.biz.persona.AllergyFactory;
import java.util.Random;
import com.cs.simlab.biz.persona.Persona;
import java.util.Random;
import com.cs.simlab.biz.persona.PersonaFactory;
import java.util.Random;
import com.cs.simlab.common.http.CallResult;
import java.util.Random;
import com.cs.simlab.common.http.JsonHttp;
import java.util.Random;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Random;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.Random;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Random;
import org.slf4j.Logger;
import java.util.Random;
import org.slf4j.LoggerFactory;

import java.util.Random;
import java.math.BigDecimal;
import java.util.Random;
import java.net.URLEncoder;
import java.util.Random;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.time.LocalDate;
import java.util.Random;
import java.time.Period;
import java.util.Random;
import java.util.ArrayList;
import java.util.Random;
import java.util.LinkedHashMap;
import java.util.Random;
import java.util.List;
import java.util.Random;
import java.util.Map;

/**
 * 门诊输液室（M10）一条护理过程：
 * 建档 → 挂号 → 缴挂号费 → 签到分诊 → 医生接诊开静滴处方 → 结诊 → 缴费（药费）
 * → 输液站待接单队列查到本单 → 签到接单（建输液单）→ 分配座位 → 皮试 → 开始输注 → 巡视 → 结束
 * → 自动记静脉输液费 → 缴费。
 *
 * <p>处方由医生开、输液站接单执行：护士端不再手敲药名建单。{@code /medicaltech/infusionRoom/admit}
 * 是「无处方的手工补录」通道，仿真不走它——它一不挂处方，二不校验缴费，跑出来的输液单在台账里没有来源。
 *
 * <p>和门诊全链路的区别：输液不是「一条请求」，是一次持续 1~3 小时的在院过程。
 * 所以这里的方法会真的等（等空座、等皮试观察窗、等输液到点），而不是点一下就走。
 * 时间倍速只压缩「输液时长/巡视间隔」，皮试的 15 分钟观察窗由 HIS 服务端按真实时钟判，压不了。
 */
public final class InfusionRunner {

    private static final Logger log = LoggerFactory.getLogger(InfusionRunner.class);

    /** 皮试观察窗（HIS 服务端卡 15 分钟，留 20 秒余量） */
    private static final long SKIN_TEST_OBSERVE_MS = 15 * 60_000L + 20_000L;

    /** 需要皮试的抗菌药族：目录里挑到这类主药，处方明细带 is_skin_test=1 */
    private static final String[] SKIN_TEST_KEYWORDS = {"头孢", "青霉素", "哌拉西林", "阿莫西林", "美洛西林", "氨苄西林"};

    /** 一条门诊排班的号源上限（与 HIS OpdSourceQuota.PER_SHIFT_MAX 同口径：一条排班 = 一个出诊诊次，20 号） */
    private static final int SHIFT_SOURCE_CAP = 20;

    private final BizSimProperties props;
    private final JsonHttp http;
    private final MasterDataService master;
    private final RolePool pool;
    private final ChaipayPayer qrPayer;
    private final BizSimProperties.Infusion cfg;
    /** 固定种子：主药挑选、皮试阳性/中途取消/不良反应抽签可复现（0 = 每次不同）。 */
    private final java.util.Random random;
    /** 进度留痕回调：可空，单测/离线跑时不挂。 */
    private InfusionProgressSink sink;

    public void setSink(InfusionProgressSink sink) {
        this.sink = sink;
    }

    private void emit(String stage, String nextAction, Map<String, Object> data, Step step) {
        if (sink != null) {
            try {
                sink.onProgress(stage, nextAction, data, step);
            } catch (Exception ignored) {
                // 留痕失败不阻断护理过程
            }
        }
    }

    public InfusionRunner(BizSimProperties props, JsonHttp http, MasterDataService master, RolePool pool) {
        this.props = props;
        this.http = http;
        this.master = master;
        this.pool = pool;
        this.cfg = props.getInfusion();
        this.qrPayer = new ChaipayPayer(props, http, null);
        this.random = new java.util.Random(props.getSeed() == 0 ? System.nanoTime() : props.getSeed() ^ 0x7E2A91C3L);
    }

    public record Step(String step, boolean ok, int code, String message, long ms) {
    }

    public record Run(boolean success, String stage, String reason,
                      Map<String, Object> data, List<Step> steps) {
    }

    private record Seat(long id, String seatNo, String area) {
    }

    /** 本次门诊就诊（挂号 + 队列 + 接诊医生） */
    private record Visit(long registId, long deptId, String deptName, long doctorId, String doctorName, long queueId) {
    }

    /** 医生开出的静滴处方（一张处方 = 一组药 = 一瓶） */
    private record IvRx(long prescriptionId, String prescriptionNo, String mainDrug, String drugSummary,
                        boolean skinTest) {
    }

    /**
     * 走完一位门诊输液患者。
     *
     * @param forceSkinTest  强制做皮试（看板「跑一次」时演示皮试链路）：挑抗菌药族主药，处方明细带皮试标志
     * @param durationMinutes 本次输液时长（分钟，模拟时间；实际等待按倍速折算）
     * @param withTreatment  兼容旧参数：输液费已由 HIS「结束输注」自动记账，不再单独开治疗单
     */
    public Run run(boolean forceSkinTest, int durationMinutes, boolean withTreatment) {
        List<Step> steps = new ArrayList<>();
        Map<String, Object> data = new LinkedHashMap<>();

        RoleSession cashier = pool.one("cashier");
        RoleSession nurse = nurseSession();
        RoleSession registrar = pool.registrar();
        if (cashier == null) {
            return fail("建档", "缺收费员账号（cashier）", data, steps);
        }
        if (registrar == null) {
            return fail("挂号", "缺挂号员账号（registrar）", data, steps);
        }
        if (nurse == null) {
            return fail("签到接单", "缺门诊输液护士账号（" + cfg.getNurseUsername() + "，需 medtech:infusion:edit）",
                    data, steps);
        }

        // 门诊输液室归口心血管内科，收的是成人患者；儿童输液在小儿输液区，不在这个闭环里
        Persona persona = PersonaFactory.next(16, 85);
        AllergyFactory.Profile allergy = AllergyFactory.of(persona);
        int age = Period.between(persona.birthDate(), LocalDate.now()).getYears();
        data.put("patientName", persona.name());
        data.put("age", age);

        // ① 建档
        ObjectNode p = http.mapper().createObjectNode();
        p.put("patientName", persona.name());
        p.put("gender", persona.gender());
        p.put("birthDate", persona.birthDate().toString());
        p.put("idCard", persona.idCard());
        p.put("phone", persona.phone());
        p.put("address", persona.address());
        p.put("nation", persona.nation());
        p.put("maritalStatus", persona.maritalStatus());
        p.put("bloodType", persona.bloodType());
        p.put("occupation", persona.occupation());
        p.put("cardType", 1);
        p.put("remark", PersonaFactory.SIM_PATIENT_REMARK);
        CallResult created = call("建档", "/patient/patientUpsert", cashier, p, steps);
        if (!ok(created)) {
            return fail("建档", created.message(), data, steps);
        }
        long patientId = created.data().path("id").asLong();
        String patientNo = created.data().path("patientNo").asText("");
        AllergyWriter.write(http, nurse, patientId, allergy);
        data.put("patientId", patientId);
        data.put("patientNo", patientNo);

        // ② 挂号 → 缴挂号费 → 签到分诊 → 医生接诊
        Visit visit = prepareVisit(persona, patientId, registrar, cashier, steps);
        if (visit == null) {
            return fail("挂号接诊", "本次就诊没建立起来（详见步骤）", data, steps);
        }
        data.put("registId", visit.registId());
        data.put("deptName", visit.deptName());
        data.put("doctorName", visit.doctorName());
        emit("接诊", "开处方", data, null);

        // ③ 医生开静滴处方并结诊（处方是这个闭环唯一的来源单据）
        IvRx rx = openIvPrescription(persona, patientNo, patientId, visit, allergy, forceSkinTest, steps);
        if (rx == null) {
            return fail("开处方", "医生没能开出静滴处方（详见步骤）", data, steps);
        }
        data.put("prescriptionId", rx.prescriptionId());
        data.put("prescriptionNo", rx.prescriptionNo());
        data.put("drugSummary", rx.drugSummary());
        data.put("needSkinTest", rx.skinTest());
        emit("开处方", "缴费", data, null);

        // ④ 缴药费：处方 payment_status 由收费回写，没缴费的单子不会进输液站队列
        if (!payEncounter(visit.registId(), 0, "缴药费", cashier, steps)) {
            return fail("缴药费", "药费没缴上，输液站队列不会出现这张处方", data, steps);
        }
        data.put("paid", true);
        emit("缴费", "待接单", data, null);

        // ⑤ 药师审方（可选）：审核不过只在演示上少一步，处方状态 2-待审方 同样在待接单口径内
        auditPrescription(rx, visit, steps);

        // ⑥ 输液站：待接单队列查到本单 → 签到接单
        JsonNode bottle = waitPendingBottle(nurse, patientId, steps);
        if (bottle == null) {
            return fail("待接单", "输液站队列查不到该患者已缴费的静滴处方", data, steps);
        }
        boolean wantSkinTest = bottle.path("needSkinTest").asInt(0) == 1 || rx.skinTest();
        ObjectNode si = http.mapper().createObjectNode();
        si.put("prescriptionId", bottle.path("prescriptionId").asLong(rx.prescriptionId()));
        si.put("comboGroup", bottle.path("comboGroup").asInt(0));
        si.put("remark", "M10 门诊输液仿真");
        CallResult signed = call("签到接单", "/medicaltech/infusionRoom/signIn", nurse, si, steps);
        if (!ok(signed)) {
            return fail("签到接单", signed.message(), data, steps);
        }
        long infusionId = signed.data().path("id").asLong();
        String infusionNo = signed.data().path("infusionNo").asText("");
        wantSkinTest = wantSkinTest || signed.data().path("status").asInt(0) == 1;
        data.put("infusionId", infusionId);
        data.put("infusionNo", infusionNo);
        emit("签到接单", wantSkinTest ? "待皮试" : "待输注", data, null);

        // ⑦ 分配座位：签到先落单（单子不占座），空座出来再挂座位——满座时患者就在候诊区等
        Seat seat = waitSeat(nurse, age, steps);
        if (seat == null) {
            steps.add(new Step("分配座位", false, 0,
                    "输液室满座超过 " + cfg.getMaxSeatWaitMinutes() + " 分钟，本次无座输注", 0));
            data.put("seatNo", "");
        } else {
            ObjectNode as = http.mapper().createObjectNode();
            as.put("infusionId", infusionId);
            as.put("seatId", seat.id());
            CallResult assigned = call("分配座位", "/medicaltech/infusionRoom/assignSeat", nurse, as, steps);
            data.put("seatNo", ok(assigned) ? seat.seatNo() : "");
        }

        BizSimProperties.Infusion.Drug drip = dripProfile(rx.mainDrug());
        try {
            // ⑧ 皮试：打皮试 → 等 15 分钟观察窗 → 判读
            if (wantSkinTest) {
                ObjectNode st = http.mapper().createObjectNode();
                st.put("infusionId", infusionId);
                st.put("drugName", rx.mainDrug());
                st.put("remark", "输液前皮试");
                CallResult skin = call("打皮试", "/medicaltech/infusionRoom/skinTest", nurse, st, steps);
                if (!ok(skin)) {
                    return cleanup(infusionId, "打皮试", skin.message(), data, steps);
                }
                long skinTestId = skin.data().path("skinTestId").asLong();
                data.put("skinTestId", skinTestId);
                // 观察窗按倍速折算：1 倍时就是真实 15 分钟，演示调到 10 倍即 90 秒
                sleep((long) (SKIN_TEST_OBSERVE_MS / Math.max(1.0, cfg.getTimeScale())));
                boolean positive = rnd() < cfg.getSkinTestPositiveRatio();
                ObjectNode sr = http.mapper().createObjectNode();
                sr.put("skinTestId", skinTestId);
                sr.put("result", positive ? 2 : 1);
                sr.put("remark", positive ? "局部红晕、伪足，判为阳性" : "无红肿硬结，判为阴性");
                CallResult sres = call("皮试判读", "/medicaltech/infusionRoom/skinTestResult", nurse, sr, steps);
                if (!ok(sres)) {
                    return cleanup(infusionId, "皮试判读", sres.message(), data, steps);
                }
                data.put("skinTestResult", positive ? "阳性" : "阴性");
                if (!positive) {
                    emit("皮试完成", "待输注", data, null);
                }
                if (positive) {
                    // HIS 判阳性时已自动取消输液单并释放座位
                    data.put("status", "皮试阳性-已取消");
                    data.put("durationSec", 0);
                    log.info("输液患者 {}：皮试阳性，已取消（座位 {} 释放）", infusionNo, data.get("seatNo"));
                    return new Run(true, "皮试阳性取消", "", data, List.copyOf(steps));
                }
            }

            // ⑨ 开始输注
            ObjectNode start = http.mapper().createObjectNode();
            start.put("infusionId", infusionId);
            start.put("dripRate", drip.getDripRate());
            CallResult started = call("开始输注", "/medicaltech/infusionRoom/start", nurse, start, steps);
            if (!ok(started)) {
                return cleanup(infusionId, "开始输注", started.message(), data, steps);
            }
            long infusionStartAt = System.currentTimeMillis();

            // ⑩ 巡视 + 等输液结束：所有进度落在 data 的 ck* 检查点字段里（随留痕落库），
            //    进程重启后 resume() 用同一套字段从时间戳断点接着走，不依赖线程栈
            double scale = Math.max(0.5, cfg.getTimeScale());
            long totalMs = Math.max(20_000L, (long) (durationMinutes * 60_000L / scale));
            int roundMs = (int) Math.max(8_000L,
                    (cfg.getRoundMinMinutes() + cfg.getRoundMaxMinutes()) / 2.0 * 60_000L / scale);
            int rounds = Math.min(12, Math.max(1, (int) Math.round(totalMs * 1.0 / roundMs)));
            boolean cancelMid = rnd() < cfg.getCancelRatio();
            int plannedCancelAt = cancelMid ? Math.max(1, rounds / 3) : Integer.MAX_VALUE;
            long stepMs = totalMs / (rounds + 1);
            boolean adverse = rnd() < cfg.getAdverseRatio();

            data.put("ckRegistId", visit.registId());
            data.put("ckDrugName", rx.mainDrug());
            data.put("ckDrugSummary", rx.drugSummary());
            data.put("ckDripRate", drip.getDripRate());
            data.put("ckVolume", drip.getVolume());
            data.put("ckRounds", rounds);
            data.put("ckStepMs", stepMs);
            data.put("ckPlannedCancelAt", plannedCancelAt);
            data.put("ckInfusionStartAt", infusionStartAt);
            data.put("ckNextRoundAt", infusionStartAt + stepMs);
            data.put("ckDoneRounds", 0);
            data.put("ckAdverse", adverse);
            data.put("ckFinished", false);
            // 检查点先落库再发「输注中」：哪怕在等第一轮巡视时进程被杀，重启也能认回来
            emit("输注中", "待巡视", data, null);
            return driveTreatment(data, steps);
        } catch (Exception e) {
            log.warn("输液会话异常：{}", e.getMessage());
            return cleanup(infusionId, "异常", e.getClass().getSimpleName() + " " + e.getMessage(), data, steps);
        }
    }

    /**
     * 断点续跑：进程重启后由输液服务扫库里 RUNNING、处于输注阶段且带 ck 检查点的实例，
     * 用落库的 data 重新进入输注尾段。已在主流程里的实例不会被传进来（服务侧按输液号去重）。
     */
    public Run resume(Map<String, Object> data, InfusionProgressSink sink) {
        this.sink = sink;
        List<Step> steps = new ArrayList<>();
        try {
            return driveTreatment(data, steps);
        } catch (Exception e) {
            log.warn("输液会话续跑异常：{}", e.getMessage());
            return cleanup(num(data, "infusionId", 0), "续跑异常",
                    e.getClass().getSimpleName() + " " + e.getMessage(), data, steps);
        }
    }

    /**
     * 输注尾段状态机：巡视 → 中途取消/结束输注 → 输液费收款。
     * 每一轮开始前先看 {@code ckNextRoundAt} 时间戳，到点才发请求；进度先写回 data 再 emit 落库。
     */
    private Run driveTreatment(Map<String, Object> data, List<Step> steps) {
        long infusionId = num(data, "infusionId", 0);
        String infusionNo = String.valueOf(data.getOrDefault("infusionNo", ""));
        long registId = num(data, "ckRegistId", 0);
        String drugName = String.valueOf(data.getOrDefault("ckDrugName", ""));
        BizSimProperties.Infusion.Drug drip = dripProfile(drugName);
        int rounds = (int) num(data, "ckRounds", 1);
        int plannedCancelAt = (int) num(data, "ckPlannedCancelAt", Integer.MAX_VALUE);
        long stepMs = Math.max(1000L, num(data, "ckStepMs", 10_000L));
        long infusionStartAt = num(data, "ckInfusionStartAt", System.currentTimeMillis());
        long nextRoundAt = num(data, "ckNextRoundAt", infusionStartAt + stepMs);
        int done = (int) num(data, "ckDoneRounds", 0);
        boolean adverse = truthy(data.get("ckAdverse"));

        RoleSession nurse = nurseSession();
        RoleSession cashier = pool.one("cashier");
        if (nurse == null) {
            return cleanup(infusionId, "巡视", "缺门诊输液护士账号（" + cfg.getNurseUsername() + "）", data, steps);
        }

        // 停机期间错过的巡视不补做：按时间戳把轮次推进到当前应到的点（不越过取消计划点）
        long now = System.currentTimeMillis();
        int due = (int) Math.min(rounds, Math.max(done, (now - infusionStartAt) / stepMs));
        if (plannedCancelAt != Integer.MAX_VALUE) {
            due = Math.min(due, Math.max(done, plannedCancelAt));
        }
        if (due > done) {
            done = due;
            nextRoundAt = infusionStartAt + (long) done * stepMs;
            data.put("ckDoneRounds", done);
            data.put("ckNextRoundAt", nextRoundAt);
        }

        try {
            while (done < rounds) {
                if (!sleepUntil(nextRoundAt)) {
                    return cleanup(infusionId, "巡视", "会话被中断", data, steps);
                }
                int i = ++done;
                double leftRatio = 1.0 - (double) i / (rounds + 1);
                int remain = Math.max(0, (int) Math.round(drip.getVolume() * leftRatio));
                ObjectNode rd = http.mapper().createObjectNode();
                rd.put("infusionId", infusionId);
                rd.put("dripRate", drip.getDripRate());
                rd.put("remainingVolume", remain);
                rd.put("remark", roundRemark(drip, remain, i == plannedCancelAt));
                CallResult r = call("巡视" + i + "/" + rounds, "/medicaltech/infusionRoom/round", nurse, rd, steps);
                if (!ok(r)) {
                    return cleanup(infusionId, "巡视", r.message(), data, steps);
                }
                nextRoundAt += stepMs;
                data.put("remainingMl", remain);
                data.put("round", i);
                data.put("ckDoneRounds", done);
                data.put("ckNextRoundAt", nextRoundAt);
                Step roundStep = steps.get(steps.size() - 1);
                boolean nearEmpty = remain <= 20 && i < rounds;
                if (nearEmpty) {
                    // 余量临界：先记一条换水提醒事件，再继续等护士换瓶/下一轮巡视
                    Step alert = new Step("换水提醒", true, 200,
                            "余量 " + remain + "ml，提醒护士换瓶", 0);
                    steps.add(alert);
                    emit("巡视" + i + "/" + rounds, "待换水", data, alert);
                } else {
                    emit("巡视" + i + "/" + rounds, "待巡视", data, roundStep);
                }
                if (i == plannedCancelAt) {
                    ObjectNode c = http.mapper().createObjectNode();
                    c.put("infusionId", infusionId);
                    c.put("cancelReason", "输液中患者要求停止，转急诊留观");
                    CallResult cr = call("中途取消", "/medicaltech/infusionRoom/cancel", nurse, c, steps);
                    data.put("status", "中途取消");
                    data.put("ckFinished", true);
                    data.put("durationSec", (System.currentTimeMillis() - infusionStartAt) / 1000);
                    log.info("输液患者 {}：输液中取消（{}），座位 {} 释放", infusionNo, c.get("cancelReason").asText(),
                            data.get("seatNo"));
                    return new Run(ok(cr), "中途取消", "", data, List.copyOf(steps));
                }
            }
            // 最后一轮之后还有等量时间的一档（原实现 sleep(max(5s, stepMs))），同样按时间戳等到点
            if (!sleepUntil(nextRoundAt)) {
                return cleanup(infusionId, "结束输注", "会话被中断", data, steps);
            }

            // ⑪ 结束输注：HIS 在这一步按处方记静脉输液费（幂等，失败留痕不拦流程）
            ObjectNode fin = http.mapper().createObjectNode();
            fin.put("infusionId", infusionId);
            fin.put("adverseFlag", adverse ? 1 : 0);
            if (adverse) {
                fin.put("adverseDesc", "输注后期出现轻度寒战、皮肤发痒，减慢滴速并观察后缓解");
            }
            CallResult finished = call("结束输注", "/medicaltech/infusionRoom/finish", nurse, fin, steps);
            if (!ok(finished)) {
                return cleanup(infusionId, "结束输注", finished.message(), data, steps);
            }
            data.put("status", "已完成");
            data.put("rounds", rounds);
            data.put("adverse", adverse);
            data.put("ckFinished", true);
            data.put("durationSec", (System.currentTimeMillis() - infusionStartAt) / 1000);

            int chargeStatus = finished.data().path("chargeStatus").asInt(0);
            BigDecimal charged = new BigDecimal(finished.data().path("chargeAmount").asText("0"));
            String failReason = finished.data().path("chargeFailReason").asText("");
            boolean chargedOk = chargeStatus == 1;
            data.put("treatmentCharged", chargedOk);
            if (chargedOk) {
                data.put("treatmentCharge", charged.toPlainString() + " 元（静脉输液）");
            } else if (!failReason.isBlank()) {
                data.put("treatmentCharge", "未记账：" + failReason);
            }
            emit("结束输注", chargedOk ? "待缴费" : "待补记费", data, null);

            // ⑫ 缴输液费：记账行还是要收费窗口收一次款，未收到的钱在日结里是缺口
            if (chargedOk && cashier != null) {
                payEncounter(registId, 0, "缴输液费", cashier, steps);
            }

            log.info("输液患者 {}（{}岁）座位 {} 完成：{}，巡视 {} 次，用时 {}s", infusionNo, data.get("age"),
                    data.get("seatNo"), drugName, rounds, data.get("durationSec"));
            return new Run(true, "已完成", "", data, List.copyOf(steps));
        } catch (Exception e) {
            log.warn("输液会话异常：{}", e.getMessage());
            return cleanup(infusionId, "异常", e.getClass().getSimpleName() + " " + e.getMessage(), data, steps);
        }
    }

    /** 分段睡到目标时刻（每段最多 15 秒），到点返回 true；线程被中断返回 false。 */
    private boolean sleepUntil(long targetMs) {
        while (true) {
            long left = targetMs - System.currentTimeMillis();
            if (left <= 0) {
                return true;
            }
            try {
                Thread.sleep(Math.min(left, 15_000L));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    private static long num(Map<String, Object> d, String key, long def) {
        Object v = d.get(key);
        return v instanceof Number n ? n.longValue() : def;
    }

    private static boolean truthy(Object v) {
        if (v instanceof Boolean b) {
            return b;
        }
        return v != null && ("true".equalsIgnoreCase(v.toString()) || "1".equals(v.toString()));
    }

    // ── 就诊：挂号 → 缴费 → 签到分诊 → 接诊 ──────────────────────

    /**
     * 挂号 → 缴挂号费 → 签到 → 分诊 → 医生叫号接诊。
     *
     * <p>输液患者也是门诊患者，处方只能由接诊医生在本科室开：号必须落在输液室归口科室（默认心血管内科），
     * 否则医生端数据范围看不到患者。
     */
    private Visit prepareVisit(Persona persona, long patientId, RoleSession registrar, RoleSession cashier,
                               List<Step> steps) {
        SlotInfo slot = master.nextSlotForDept(cfg.getClinicDeptId());
        if (slot == null) {
            // 号源被打光：按科室补号后再取（和门诊链路同一套补能）。
            // 传 clinicDeptId：本科室班次都顶到 20 号诊次上限时，靠「加开一个诊次」扩容，
            // 只加号的话会出现「补号后仍为空」，把号满误报成系统缺陷。
            master.growCapacityNow(pool.one("scheduler"), pool.one("outpatient"), registrar, cfg.getClinicDeptId());
            slot = master.nextSlotForDept(cfg.getClinicDeptId());
        }
        if (slot == null) {
            // 门诊链路只缓存「有余号」的班次，号打光后缓存里就查不到本科室了。
            // 输液患者挂的是归口临床科室（clinicDeptId），不是输液室护理单元——护理单元没有出诊号源。
            slot = slotByDeptDirect(registrar, pool.one("scheduler"), steps);
        }
        if (slot == null) {
            steps.add(new Step("挂号", false, 0, "科室 " + cfg.getClinicDeptId() + " 当天没有可用号源（补号后仍为空）", 0));
            return null;
        }
        ObjectNode a = http.mapper().createObjectNode();
        a.put("patientId", patientId);
        a.put("scheduleId", slot.scheduleId());
        if (slot.slotId() > 0) {
            a.put("slotId", slot.slotId());
        }
        if (!slot.slotTime().isBlank()) {
            a.put("slotTime", slot.slotTime());
        }
        a.put("visitType", 1);
        a.put("registSource", 1);
        CallResult reg = call("挂号", "/appoint/appointUpsert", registrar, a, steps);
        if (!ok(reg)) {
            return null;
        }
        long registId = reg.data().path("id").asLong();
        long billId = reg.data().path("billId").asLong(0);
        // 挂号费先收掉：欠费单会挂账，后面日结说不清
        if (!payEncounter(registId, billId, "缴挂号费", cashier, steps)) {
            return null;
        }

        RoleSession triage = pool.triageFor(slot.deptId());
        RoleSession doctor = pool.doctorNamed(slot.deptId(), slot.doctorName());
        if (triage == null || doctor == null) {
            steps.add(new Step("分诊", false, 0,
                    "本科室缺分诊护士或医生账号（" + slot.deptName() + "）", 0));
            return null;
        }
        ObjectNode c = http.mapper().createObjectNode();
        c.put("registId", registId);
        CallResult checkIn = call("签到", "/queue/checkInByRegist", triage, c, steps);
        if (!ok(checkIn)) {
            return null;
        }
        long queueId = resolveQueueId(triage, registId, slot.deptId(), slot.doctorId());
        if (queueId <= 0) {
            steps.add(new Step("分诊", false, 0, "签到后查不到排队号", 0));
            return null;
        }
        ObjectNode t = http.mapper().createObjectNode();
        t.put("queueId", queueId);
        t.put("temperature", 36.5);
        t.put("pulse", 78);
        t.put("respiration", 18);
        t.put("systolicBp", 126);
        t.put("diastolicBp", 80);
        t.put("spo2", 97);
        t.put("height", 168);
        t.put("weight", 65);
        t.put("painScore", 0);
        t.put("chiefComplaint", "间断胸闷 3 天");
        CallResult tri = call("分诊", "/queue/triage/save", triage, t, steps);
        if (!ok(tri)) {
            return null;
        }
        ObjectNode callBody = http.mapper().createObjectNode();
        callBody.put("queueId", queueId);
        CallResult called = call("接诊", "/queue/callNext", doctor, callBody, steps);
        if (!ok(called)) {
            return null;
        }
        return new Visit(registId, slot.deptId(), slot.deptName(), slot.doctorId(), slot.doctorName(), queueId);
    }

    /**
     * 签到接口只返回 void，排队号要自己查回来：分诊台当天队列按科室捞，用就诊号对上。
     */
    private long resolveQueueId(RoleSession triage, long registId, long deptId, long doctorId) {
        for (int attempt = 0; attempt < 3; attempt++) {
            for (int page = 1; page <= 5; page++) {
                String path = "/queue/listPage?deptId=" + deptId + "&visitDate=" + LocalDate.now()
                        + "&pageNum=" + page + "&pageSize=200&registTypes=1,2,3,4&doctorId=" + doctorId;
                CallResult r = http.get(path, triage.token());
                if (!ok(r)) {
                    log.warn("查排队号失败：{}", r.message());
                    return 0;
                }
                JsonNode records = r.data().path("records");
                if (records.isEmpty()) {
                    break;
                }
                for (JsonNode n : records) {
                    if (n.path("registId").asLong() == registId) {
                        return n.path("id").asLong();
                    }
                }
            }
            sleep(800L);
        }
        return 0;
    }

    // ── 医生开静滴处方 ───────────────────────────────────────

    /**
     * 医生接诊 → 结诊（病历 + 一张静滴处方）。
     *
     * <p>处方药从 HIS 的西药目录里挑（目录里没有的药 id 开不出来）：一条溶媒 + 一条主药，
     * 两条明细同属一个输液组（comboGroup=1），到输液站就是「一瓶」。
     */
    private IvRx openIvPrescription(Persona persona, String patientNo, long patientId, Visit visit,
                                    AllergyFactory.Profile allergy, boolean forceSkinTest, List<Step> steps) {
        RoleSession doctor = pool.doctorNamed(visit.deptId(), visit.doctorName());
        if (doctor == null) {
            steps.add(new Step("结诊开方", false, 0, "缺医生账号（" + visit.doctorName() + "）", 0));
            return null;
        }
        List<MasterDataService.Drug> catalog = master.westernCatalog(pool.one("admin"));
        MasterDataService.Drug main = pickIvMain(catalog, allergy, forceSkinTest);
        if (main == null) {
            steps.add(new Step("结诊开方", false, 0, "西药目录里没有可开的注射液（drugType=1）", 0));
            return null;
        }
        MasterDataService.Drug solvent = pickSolvent(catalog);
        // 开方前先给药房备药：结诊锁库只认「在架未过期批次 + 可用量」，
        // dev 库里静滴药常被历史处方锁满（quantity 有、available 0），不备药整条输液流就卡在开方。
        String stockErr = ensureIvStock(solvent);
        if (stockErr == null) {
            stockErr = ensureIvStock(main);
        }
        if (stockErr != null) {
            log.warn("静滴备药未成功，仍尝试开方：{}", stockErr);
        }
        boolean wantSkinTest = forceSkinTest || (needsSkinTest(main.name()) && rnd() < cfg.getSkinTestRatio());

        ObjectNode b = http.mapper().createObjectNode();
        b.put("patientId", patientId);
        b.put("patientNo", patientNo);
        b.put("patientName", persona.name());
        b.put("registId", visit.registId());
        b.put("queueId", visit.queueId());
        b.put("deptId", visit.deptId());
        b.put("deptName", visit.deptName());
        b.put("doctorId", visit.doctorId());
        b.put("doctorName", visit.doctorName());
        // 结诊九项硬性必填：主诉/现病史/过敏史/既往史/个人史/家族史/体温/收缩压/诊断
        b.put("chiefComplaint", "间断胸闷 3 天");
        b.put("presentIllness", "3 天前无明显诱因出现胸闷，活动后明显，休息后可缓解，无胸痛及放射痛，"
                + "无发热、咳嗽、咯血，无夜间阵发性呼吸困难。门诊查体后拟予静脉治疗改善循环。");
        b.put("allergyHistory", allergy == null || !allergy.hasAllergy() ? "否认药物及食物过敏史" : allergy.text());
        b.put("pastHistory", "否认高血压、糖尿病病史，否认肝炎、结核等传染病史");
        b.put("personalHistory", "生于原籍，久居本地，否认吸烟饮酒嗜好");
        b.put("familyHistory", "否认家族遗传病史");
        b.put("marriageHistory", "已婚，配偶及子女体健");
        b.put("temperature", "36.5");
        b.put("pulse", "78");
        b.put("respiration", "18");
        b.put("systolicPressure", "126");
        b.put("diastolicPressure", "80");
        b.put("generalCondition", "神志清，精神可，查体合作");
        b.put("skinMucosa", "未见黄染及出血点，穿刺部位皮肤完整");
        b.put("headNeck", "双瞳等大等圆，对光反射灵敏，颈静脉无怒张");
        b.put("chestLung", "双肺呼吸音清，未闻及干湿啰音");
        b.put("heart", "心率 78 次/分，律齐，各瓣膜听诊区未闻及病理性杂音");
        b.put("abdomen", "腹平软，无压痛及反跳痛");
        b.put("spineLimbs", "脊柱四肢无畸形，双下肢无水肿");
        b.put("diagnosis", "不稳定型心绞痛");
        b.put("diagnosisCode", "I20.001");
        b.put("diagnosisName", "不稳定型心绞痛");
        b.put("treatmentPlan", "完善心电图、心肌酶，予改善循环、活血化瘀静脉治疗，观察胸闷缓解情况。");
        b.put("operationType", 2);
        b.put("pin", props.getJourney().getSignPin());

        ArrayNode rxs = b.putArray("prescriptions");
        ObjectNode rx = rxs.addObject();
        rx.put("prescriptionType", 1);
        ArrayNode details = rx.putArray("details");
        // 一个输液组：溶媒 + 主药同组（comboGroup=1），输液站按组聚合成一瓶；
        // 组号不一致会被拆成「一瓶生理盐水 + 一瓶药」两张输液单
        if (solvent != null) {
            addDetail(details, solvent, "250ml", 1, "瓶", 1, false);
        }
        addDetail(details, main, "1支", 1, main.dispenseUnit() == null || main.dispenseUnit().isBlank()
                ? "支" : main.dispenseUnit(), 1, wantSkinTest);

        CallResult submitted = call("结诊开方", "/medicalRecord/recordSubmitDirect", doctor, b, steps);
        if (!ok(submitted)) {
            return null;
        }
        long prescriptionId = findPrescriptionId(doctor, patientId, visit.registId());
        if (prescriptionId <= 0) {
            steps.add(new Step("查处方", false, 0, "结诊成功但查不到本次处方", 0));
            return null;
        }
        String prescriptionNo = "";
        CallResult rxList = http.get("/prescription/getByPatientId?patientId=" + patientId
                + "&registId=" + visit.registId(), doctor.token());
        if (ok(rxList) && rxList.data().isArray()) {
            for (JsonNode n : rxList.data()) {
                if (n.path("id").asLong() == prescriptionId) {
                    prescriptionNo = n.path("prescriptionNo").asText("");
                    break;
                }
            }
        }
        String summary = solvent == null ? main.name() : solvent.name() + " + " + main.name();
        return new IvRx(prescriptionId, prescriptionNo, stripDose(main.name()), summary, wantSkinTest);
    }

    /**
     * 静滴药备货：可用量不足就入库一批，一条在架有效批次都没有就建一条仿真批次。
     *
     * <p>查库存用药师号（药房岗才有 pharmacy:stock:* 读权限），建批/入库用 admin——
     * 药房岗对 stockUpsert 是 403，拿药师号补货只会把药一个个剔掉。
     * 返回 null 表示备好了；调用方不靠它阻断开方，失败只记日志让开方自己报原因。
     */
    private String ensureIvStock(MasterDataService.Drug drug) {
        if (drug == null) {
            return null;
        }
        RoleSession reader = pool.one("pharmacist");
        if (reader == null) {
            return "缺药剂师账号";
        }
        ObjectNode q = http.mapper().createObjectNode();
        q.put("drugName", drug.name());
        q.put("stockRoom", 2);
        q.put("pageNum", 1);
        q.put("pageSize", 100);
        CallResult list = http.post("/pharmacy/stockListPage", reader.token(), q.toString());
        if (!ok(list)) {
            return "查库存失败：" + list.message();
        }
        java.time.LocalDate today = java.time.LocalDate.now();
        long stockId = 0;
        double available = 0;
        for (JsonNode n : list.data().path("records")) {
            if (drug.id() > 0 && n.path("drugId").asLong() != drug.id()) {
                continue;
            }
            // 停用/过期批次不算可用：库存列表把它们也算进 available，只按列表求和会误判「够用」
            if (n.path("stockStatus").asInt(1) != 1) {
                continue;
            }
            String expiry = n.path("expiryDate").asText("");
            if (expiry.length() >= 10 && java.time.LocalDate.parse(expiry.substring(0, 10)).isBefore(today)) {
                continue;
            }
            available += n.path("availableQuantity").asDouble(0);
            if (stockId <= 0 && n.path("id").asLong() > 0) {
                stockId = n.path("id").asLong();
            }
        }
        int min = props.getJourney().getStockMin();
        if (stockId > 0 && available >= Math.max(min, 50)) {
            return null;
        }
        if (stockId > 0) {
            // 锁库积压（quantity 有、available 0）只能靠真入库抬可用量，建新批次解不开旧锁。
            // 入库走药剂师（pharmacy:stock:edit）：admin 反而没有这个码，管理员是运维身份不碰业务写。
            ObjectNode in = http.mapper().createObjectNode();
            in.put("stockId", stockId);
            in.put("quantity", Math.max(500, props.getJourney().getRestockQuantity()));
            CallResult inbound = http.post("/pharmacy/stockInbound", reader.token(), in.toString());
            return ok(inbound) ? null : "入库失败：" + inbound.message();
        }
        // 一条在架批次都没有才建批：建批属药库管理员职责（pharmacy:stock:add），药剂师对 stockUpsert 是 403
        RoleSession warehouse = pool.one("warehouse");
        if (warehouse == null) {
            return "缺药库管理员账号";
        }
        ObjectNode b = http.mapper().createObjectNode();
        b.put("drugId", drug.id());
        b.put("batchNo", "SIM-IV-" + today);
        b.put("productionDate", today.toString());
        b.put("expiryDate", today.plusYears(2).toString());
        b.put("quantity", 2000);
        b.put("costPrice", "1.00");
        b.put("stockRoom", 2);
        b.put("stockStatus", 1);
        CallResult created = http.post("/pharmacy/stockUpsert", warehouse.token(), b.toString());
        return ok(created) ? null : "建批失败：" + created.message();
    }

    private void addDetail(ArrayNode details, MasterDataService.Drug drug, String singleDosage, int quantity,
                           String unit, int comboGroup, boolean skinTest) {
        ObjectNode dt = details.addObject();
        dt.put("drugId", drug.id());
        dt.put("drugName", drug.name());
        dt.put("specification", drug.specification());
        dt.put("unit", unit);
        dt.put("singleDosage", singleDosage);
        dt.put("frequency", "一日一次");
        dt.put("route", "静脉滴注");
        dt.put("quantity", new BigDecimal(quantity));
        dt.put("duration", 1);
        dt.put("remark", "静脉滴注，现配现用");
        dt.put("comboGroup", comboGroup);
        // 皮试标志以本次开方意图为准：forceSkinTest 才带皮试，否则开普通静滴（护士按处方标志决定要不要打皮试）
        dt.put("isSkinTest", skinTest ? 1 : 0);
    }

    private long findPrescriptionId(RoleSession reader, long patientId, long registId) {
        CallResult r = http.get("/prescription/getByPatientId?patientId=" + patientId + "&registId=" + registId,
                reader.token());
        if (!ok(r)) {
            log.warn("查处方失败：{}", r.message());
            return 0;
        }
        for (JsonNode n : r.data()) {
            long id = n.path("id").asLong();
            if (id > 0) {
                return id;
            }
        }
        return 0;
    }

    /**
     * 药师审方：处方要签过字才审得动，证书没签发时这一步必然失败。
     * 输液站队列的口径是 2-已提交待审方 / 3-已审方 / 4-已发药，所以审不过不判死。
     */
    private void auditPrescription(IvRx rx, Visit visit, List<Step> steps) {
        RoleSession doctor = pool.doctorNamed(visit.deptId(), visit.doctorName());
        if (doctor == null) {
            return;
        }
        ObjectNode audit = http.mapper().createObjectNode();
        audit.put("prescriptionId", rx.prescriptionId());
        audit.put("auditResult", 1);
        audit.put("auditOpinion", "用法用量适宜");
        audit.put("pin", props.getJourney().getSignPin());
        CallResult audited = call("审方", "/prescription/audit", doctor, audit, steps);
        if (!ok(audited)) {
            log.warn("审方未通过（签名证书可能未签发）：{}", audited.message());
        }
    }

    // ── 待接单队列 ───────────────────────────────────────────

    /**
     * 输液站待接单队列按患者筛出本单：缴费回写处方 payment_status 有百毫秒级延迟，空列表重查几次。
     */
    private JsonNode waitPendingBottle(RoleSession nurse, long patientId, List<Step> steps) {
        for (int attempt = 0; attempt < 5; attempt++) {
            CallResult r = http.get("/medicaltech/infusionRoom/pendingList?keyword=", nurse.token());
            if (!ok(r)) {
                steps.add(new Step("待接单", false, r.bizCode(), "取待接单队列失败：" + r.message(), r.elapsedMs()));
                return null;
            }
            if (r.data().isArray()) {
                for (JsonNode n : r.data()) {
                    if (n.path("patientId").asLong() == patientId) {
                        return n;
                    }
                }
            }
            sleep(1_000L);
        }
        return null;
    }

    // ── 处方药挑选 ───────────────────────────────────────────

    /** 主药：注射液里排除溶媒；已知过敏的药直接避让（给青霉素过敏的人挂头孢是事故） */
    private MasterDataService.Drug pickIvMain(List<MasterDataService.Drug> catalog,
                                              AllergyFactory.Profile allergy, boolean forceSkinTest) {
        List<MasterDataService.Drug> usable = new ArrayList<>();
        for (MasterDataService.Drug d : catalog) {
            if (!isInjection(d.name()) || isSolvent(d.name())) {
                continue;
            }
            if (allergy != null && allergy.conflictsWith(d.name())) {
                continue;
            }
            usable.add(d);
        }
        if (usable.isEmpty()) {
            return null;
        }
        if (forceSkinTest) {
            for (MasterDataService.Drug d : usable) {
                if (needsSkinTest(d.name())) {
                    return d;
                }
            }
            // 目录里没有抗菌药族：仍按普通注射液跑一遍皮试链路（皮试药名取主药名，HIS 只做展示）
        }
        return usable.get(random.nextInt(usable.size()));
    }

    private MasterDataService.Drug pickSolvent(List<MasterDataService.Drug> catalog) {
        for (MasterDataService.Drug d : catalog) {
            if (d.name().contains("氯化钠注射液") || d.name().contains("葡萄糖注射液")) {
                return d;
            }
        }
        return null;
    }

    /** 滴速/体积参数只用于巡视余量计算：优先取配置里同名药的参数，取不到按 250ml/60 滴 */
    private BizSimProperties.Infusion.Drug dripProfile(String mainDrug) {
        List<BizSimProperties.Infusion.Drug> list = cfg.getDrugs();
        if (list != null) {
            for (BizSimProperties.Infusion.Drug d : list) {
                if (d.getName().contains(mainDrug) || mainDrug.contains(stripDose(d.getName()))) {
                    return d;
                }
            }
        }
        return new BizSimProperties.Infusion.Drug("0.9%氯化钠注射液 250ml", false, 250, 60);
    }

    private boolean isInjection(String name) {
        return name.contains("注射液") || name.contains("注射用") || name.contains("粉针");
    }

    private boolean isSolvent(String name) {
        return name.contains("氯化钠注射液") || name.contains("葡萄糖注射液") || name.contains("溶媒");
    }

    private boolean needsSkinTest(String name) {
        for (String kw : SKIN_TEST_KEYWORDS) {
            if (name.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    /** 药名去掉剂量后缀（"头孢曲松钠 1.0g" → "头孢曲松钠"） */
    private String stripDose(String name) {
        int idx = name.indexOf(' ');
        return idx > 0 ? name.substring(0, idx).trim() : name;
    }

    // ── 排班号源 ─────────────────────────────────────────────

    /**
     * 直接查本科室排班主表并加号取段。
     *
     * <p>为什么不用号源缓存：缓存只保留「还有余号」的班次，输液室这种天天打满的科室
     * 在缓存里等于不存在。这里查 /schedule/list（含 0 余号）→ 按科室加号 → 取段。
     */
    private SlotInfo slotByDeptDirect(RoleSession registrar, RoleSession scheduler, List<Step> steps) {
        if (registrar == null) {
            return null;
        }
        ObjectNode q = http.mapper().createObjectNode();
        q.put("deptId", cfg.getClinicDeptId());
        q.put("startDate", LocalDate.now().toString());
        q.put("endDate", LocalDate.now().toString());
        q.put("staffType", 1);
        q.put("pageNum", 1);
        q.put("pageSize", 50);
        CallResult list = call("查本科室排班", "/schedule/list", registrar, q, steps);
        if (!ok(list) || !list.data().isArray()) {
            return null;
        }
        JsonNode best = null;
        for (JsonNode n : list.data()) {
            if (n.path("status").asInt(0) != 1 || n.path("publishStatus").asInt(0) != 2) {
                continue;
            }
            if (best == null || n.path("availableSource").asInt(0) > best.path("availableSource").asInt(0)) {
                best = n;
            }
            if (n.path("availableSource").asInt(0) > 0) {
                break;
            }
        }
        if (best == null) {
            return null;
        }
        long scheduleId = best.path("id").asLong();
        long deptId = best.path("deptId").asLong(cfg.getClinicDeptId());
        String deptName = best.path("deptName").asText("");
        long doctorId = best.path("doctorId").asLong(0);
        String doctorName = best.path("doctorName").asText("");
        if (best.path("availableSource").asInt(0) <= 0) {
            // 加号只能在诊次上限的余量里加（HIS OpdSourceQuota.PER_SHIFT_MAX = 20 号/班）。
            // 原来固定塞 50 个，HIS 直接整条拒：「加号后总号源 70 个，超过单条排班上限 20」，
            // 表现成「补号源失败」，实际是这条班已经放满、该走加开诊次。
            int headroom = SHIFT_SOURCE_CAP - best.path("totalSource").asInt(0);
            if (headroom <= 0) {
                return null;
            }
            ObjectNode add = http.mapper().createObjectNode();
            add.put("scheduleId", scheduleId);
            add.put("addNum", headroom);
            add.put("reason", "门诊输液患者号源补充");
            CallResult added = call("补号源", "/schedule/addSource", scheduler == null ? registrar : scheduler, add, steps);
            if (!ok(added)) {
                return null;
            }
        }
        CallResult slotR = http.get("/schedule/slotList?scheduleId=" + scheduleId, registrar.token());
        if (ok(slotR) && slotR.data().isArray()) {
            JsonNode pick = null;
            for (JsonNode s : slotR.data()) {
                if (s.path("availableSource").asInt(0) <= 0) {
                    continue;
                }
                // 取最晚的一段（当前钟点之前的段号被挂到过去没有意义，HIS 只校验日期不校验钟点）
                if (pick == null
                        || s.path("startTime").asText("").compareTo(pick.path("startTime").asText("")) > 0) {
                    pick = s;
                }
            }
            if (pick != null) {
                return new SlotInfo(scheduleId, pick.path("id").asLong(), pick.path("startTime").asText(""),
                        deptId, deptName, doctorId, doctorName);
            }
        }
        // 时间片还没生成：只带 scheduleId 也能挂号，HIS 按排班放号
        return new SlotInfo(scheduleId, 0, "", deptId, deptName, doctorId, doctorName);
    }

    // ── 座位 ─────────────────────────────────────────────────

    private Seat waitSeat(RoleSession nurse, int age, List<Step> steps) {
        // 等座上限压到 2 分钟：满座时患者就在候诊区等，仿真不能为一张椅子占住整条会话；
        // 超时按「无座输注」继续，座位留给下一轮
        long deadline = System.currentTimeMillis()
                + Math.min(2, Math.max(1, cfg.getMaxSeatWaitMinutes())) * 60_000L;
        boolean waited = false;
        while (System.currentTimeMillis() < deadline) {
            CallResult board = http.get("/medicaltech/infusionRoom/board", nurse.token());
            if (ok(board)) {
                Seat seat = pickSeat(board.data().path("seats"), age);
                if (seat != null) {
                    if (waited) {
                        steps.add(new Step("候座", true, 200, "等到空座 " + seat.seatNo(), 0));
                    }
                    return seat;
                }
            }
            waited = true;
            sleep(5_000L);
        }
        return null;
    }

    private Seat pickSeat(JsonNode seats, int age) {
        List<Seat> free = new ArrayList<>();
        if (seats != null && seats.isArray()) {
            for (JsonNode s : seats) {
                if (s.path("seatStatus").asInt(0) != 1) {
                    continue;
                }
                free.add(new Seat(s.path("id").asLong(), s.path("seatNo").asText(""), s.path("area").asText("")));
            }
        }
        String preferred = age < 14 ? "儿童区" : "成人区";
        for (Seat s : free) {
            if (preferred.equals(s.area())) {
                return s;
            }
        }
        // 首选区满：成人可坐成人/儿童区外的普通座（隔离区只给隔离患者，不硬塞）
        for (Seat s : free) {
            if (!"隔离区".equals(s.area()) && !"儿童区".equals(s.area())) {
                return s;
            }
        }
        return null;
    }

    // ── 收费 ─────────────────────────────────────────────────

    private boolean payEncounter(long encounterId, long knownBillId, String stepName,
                                 RoleSession cashier, List<Step> steps) {
        long billId = 0;
        BigDecimal payable = BigDecimal.ZERO;
        long unpaid = findUnpaidBill(cashier, encounterId);
        if (unpaid > 0) {
            CallResult detail = http.get("/charge/settlementBill/getDetailById?id=" + unpaid, cashier.token());
            if (!ok(detail)) {
                steps.add(new Step(stepName, false, detail.bizCode(), "取账单详情失败：" + detail.message(), detail.elapsedMs()));
                return false;
            }
            billId = unpaid;
            payable = new BigDecimal(detail.data().path("payableAmount").asText("0"));
        }
        if (billId <= 0) {
            CallResult pending = http.get("/charge/settlementBill/listPendingFees?encounterType=1&encounterId=" + encounterId,
                    cashier.token());
            if (!ok(pending)) {
                steps.add(new Step(stepName, false, pending.bizCode(), "取待结算费用失败：" + pending.message(), pending.elapsedMs()));
                return false;
            }
            JsonNode fees = pending.data().path("fees");
            if (fees.size() > 0) {
                ObjectNode st = http.mapper().createObjectNode();
                st.put("encounterType", 1);
                st.put("encounterId", encounterId);
                st.put("billType", 2);
                st.put("settlementMode", 1);
                CallResult settled = call("出账", "/charge/settlementBill/settle", cashier, st, steps);
                if (!ok(settled)) {
                    return false;
                }
                billId = settled.data().path("id").asLong();
                payable = new BigDecimal(settled.data().path("payableAmount").asText("0"));
            } else if (knownBillId > 0) {
                CallResult detail = http.get("/charge/settlementBill/getDetailById?id=" + knownBillId, cashier.token());
                if (!ok(detail)) {
                    steps.add(new Step(stepName, false, detail.bizCode(), "取账单详情失败：" + detail.message(), detail.elapsedMs()));
                    return false;
                }
                billId = knownBillId;
                payable = new BigDecimal(detail.data().path("payableAmount").asText("0"));
            } else {
                steps.add(new Step(stepName, true, 200, "本次没有待缴费用（0 元）", 0));
                return true;
            }
        }
        if (billId <= 0 || payable.signum() <= 0) {
            steps.add(new Step(stepName, true, 200, "账单应缴为 0", 0));
            return true;
        }
        // 患者自己扫码付：HIS 出码 → chaipay 买家付款 → HIS 查单入账。
        // 收不到钱就停在这步，不替患者打现金流水（那等于收费员垫钱，账上已收但钱没进来）。
        if (!qrPayer.enabled()) {
            steps.add(new Step(stepName, false, 200, "扫码收款通道未启用（biz-sim.chaipay.enabled=false）", 0));
            return false;
        }
        ChaipayPayer.Outcome qr = qrPayer.payBill(cashier, billId);
        steps.add(new Step(stepName, qr.booked(), 200,
                qr.booked() ? "chaipay 扫码实收 " + payable : qr.reason(), 0));
        if (qr.booked()) {
            return true;
        }
        if (qr.status() == ChaipayPayer.Status.PAID_UNBOOKED) {
            // 钱已进 chaipay、HIS 还没落账：留待查单补齐，不能再收一次
            steps.add(new Step(stepName + "·待落账", false, 200, "扫码已实收但 HIS 未落账：" + qr.payNo(), 0));
        }
        return false;
    }

    private long findUnpaidBill(RoleSession cashier, long encounterId) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("encounterType", 1);
        q.put("encounterId", encounterId);
        q.put("unpaidOnly", true);
        q.put("pageNum", 1);
        q.put("pageSize", 10);
        CallResult r = http.post("/charge/settlementBill/listPage", cashier.token(), q.toString());
        if (!ok(r)) {
            return 0;
        }
        for (JsonNode n : r.data().path("records")) {
            int st = n.path("billStatus").asInt(0);
            if (n.path("id").asLong() > 0 && (st == 1 || st == 2)) {
                return n.path("id").asLong();
            }
        }
        return 0;
    }

    // ── 工具 ─────────────────────────────────────────────────

    /** 输液护士：门诊输液护士(10056) 岗位——medtech:infusion:* 归它（sql610 重建 46/10056）；旧 10014 住院护士仅作兜底。 */
    private RoleSession nurseSession() {
        RoleSession infusionNurse = pool.one("infusionnurse");
        if (infusionNurse != null) {
            return infusionNurse;
        }
        return pool.one("nurse");
    }

    private String roundRemark(BizSimProperties.Infusion.Drug drug, int remain, boolean beforeCancel) {
        if (beforeCancel) {
            return "患者诉心慌，测心率 96 次/分，准备停止输液";
        }
        if (remain <= 30) {
            return "余量不足 " + remain + "ml，准备拔针";
        }
        if (remain <= drug.getVolume() / 3) {
            return "滴速通畅，余量约 " + remain + "ml，无不适";
        }
        return "滴速 " + drug.getDripRate() + " 滴/分，穿刺点无渗漏，患者无不适";
    }

    private CallResult call(String stepName, String path, RoleSession session, ObjectNode body, List<Step> steps) {
        if (session == null) {
            steps.add(new Step(stepName, false, 0, "缺岗位", 0));
            return new CallResult(0, "缺岗位", null, 0);
        }
        CallResult r = body == null
                ? http.get(path, session.token())
                : http.post(path, session.token(), body.toString());
        steps.add(new Step(stepName, ok(r), r.bizCode(), ok(r) ? "" : r.message(), r.elapsedMs()));
        return r;
    }

    /** 会话中断清理：取消未完成的输液单——座位必须释放，不能把库留给下一个人。 */
    private Run cleanup(long infusionId, String stage, String reason, Map<String, Object> data,
                        List<Step> steps) {
        RoleSession nurse = nurseSession();
        if (infusionId > 0 && nurse != null) {
            ObjectNode c = http.mapper().createObjectNode();
            c.put("infusionId", infusionId);
            c.put("cancelReason", "仿真会话中断清理（断点：" + stage + "）");
            CallResult r = http.post("/medicaltech/infusionRoom/cancel", nurse.token(), c.toString());
            steps.add(new Step("中断清理-取消输液单", ok(r), r.bizCode(), ok(r) ? "" : r.message(), r.elapsedMs()));
        }
        data.put("status", "中断@" + stage);
        return new Run(false, stage, reason, data, List.copyOf(steps));
    }

    private Run fail(String stage, String reason, Map<String, Object> data, List<Step> steps) {
        data.put("status", "失败@" + stage);
        return new Run(false, stage, reason, data, List.copyOf(steps));
    }

    private boolean ok(CallResult r) {
        return r.transportOk() && r.bizCode() == 200;
    }

    private double rnd() {
        return random.nextDouble();
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(Math.max(0, ms));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}