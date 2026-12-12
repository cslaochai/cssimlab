package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.persona.AllergyFactory;
import com.cs.simlab.biz.persona.Persona;
import com.cs.simlab.biz.persona.PersonaFactory;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.Period;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 门诊输液室（M10）一条护理过程：
 * 建档 →（挂号 → 缴挂号费 → 开治疗单）→ 入座 → 皮试 → 开始输注 → 巡视 → 结束 → 治疗打卡计费 → 缴费。
 *
 * <p>和门诊全链路的区别：输液不是「一条请求」，是一次持续 1~3 小时的在院过程。
 * 所以这里的方法会真的等（等空座、等皮试观察窗、等输液到点），而不是点一下就走。
 * 时间倍速只压缩「输液时长/巡视间隔」，皮试的 15 分钟观察窗由 HIS 服务端按真实时钟判，压不了。
 */
public final class InfusionRunner {

    private static final Logger log = LoggerFactory.getLogger(InfusionRunner.class);

    /** 皮试观察窗（HIS 服务端卡 15 分钟，留 20 秒余量） */
    private static final long SKIN_TEST_OBSERVE_MS = 15 * 60_000L + 20_000L;

    private final BizSimProperties props;
    private final JsonHttp http;
    private final MasterDataService master;
    private final RolePool pool;
    private final BizSimProperties.Infusion cfg;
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
    }

    public record Step(String step, boolean ok, int code, String message, long ms) {
    }

    public record Run(boolean success, String stage, String reason,
                      Map<String, Object> data, List<Step> steps) {
    }

    private record Seat(long id, String seatNo, String area) {
    }

    /**
     * 走完一位门诊输液患者。
     *
     * @param forceSkinTest 强制做皮试（看板「跑一次」时演示皮试链路）
     * @param durationMinutes 本次输液时长（分钟，模拟时间；实际等待按倍速折算）
     * @param withTreatment 是否连治疗申请/计费一起走
     */
    public Run run(boolean forceSkinTest, int durationMinutes, boolean withTreatment) {
        List<Step> steps = new ArrayList<>();
        Map<String, Object> data = new LinkedHashMap<>();
        long t0 = System.currentTimeMillis();

        RoleSession cashier = pool.one("cashier");
        RoleSession nurse = nurseSession();
        if (cashier == null) {
            return fail("建档", "缺收费员账号（cashier）", data, steps);
        }
        if (nurse == null) {
            return fail("入座", "缺门诊输液护士账号（" + cfg.getNurseUsername() + "，需 medtech:infusion:edit）",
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

        // ② 挂号 + 治疗申请（输液费走「门诊治疗按次打卡」，所以要挂一次就诊）
        long registId = 0;
        long applyId = 0;
        long execRecordId = 0;
        boolean treatmentOk = false;
        if (withTreatment && cfg.isWithTreatment()) {
            Treatment tr = prepareTreatment(persona, patientId, cashier, steps);
            registId = tr.registId;
            applyId = tr.applyId;
            execRecordId = tr.execRecordId;
            treatmentOk = tr.ok;
            data.put("registId", registId);
            data.put("treatmentApplyId", applyId);
            data.put("treatmentRecordId", execRecordId);
        }
        data.put("treatmentOk", treatmentOk);

        // ③ 等空座 + 入座
        Seat seat = waitSeat(nurse, age, steps);
        if (seat == null) {
            return fail("等空座", "输液室满座超过 " + cfg.getMaxSeatWaitMinutes() + " 分钟，本次放弃收治",
                    data, steps);
        }
        BizSimProperties.Infusion.Drug drug = pickDrug(allergy);
        boolean wantSkinTest = (forceSkinTest || (drug.isSkinTest() && rnd() < cfg.getSkinTestRatio()))
                && (forceSkinTest || cfg.getTimeScale() <= 2.0);
        String drugSummary = drug.getName() + "（" + drug.getVolume() + "ml，" + drug.getDripRate() + "滴/分）";
        ObjectNode admit = http.mapper().createObjectNode();
        admit.put("patientId", patientId);
        if (execRecordId > 0) {
            admit.put("treatmentRecordId", execRecordId);
        }
        admit.put("drugSummary", drugSummary);
        admit.put("seatId", seat.id());
        admit.put("needSkinTest", wantSkinTest ? 1 : 0);
        admit.put("remark", "M10 门诊输液仿真");
        CallResult admitted = call("入座", "/medicaltech/infusionRoom/admit", nurse, admit, steps);
        if (!ok(admitted)) {
            return fail("入座", admitted.message(), data, steps);
        }
        long infusionId = admitted.data().path("id").asLong();
        String infusionNo = admitted.data().path("infusionNo").asText("");
        data.put("infusionId", infusionId);
        data.put("infusionNo", infusionNo);
        data.put("drugSummary", drugSummary);
        data.put("seatNo", admitted.data().path("seatNo").asText(seat.seatNo()));
        emit("入座", wantSkinTest ? "待皮试" : "待输注", data, null);

        try {
            // ④ 皮试：打皮试 → 等 15 分钟观察窗 → 判读
            if (wantSkinTest) {
                ObjectNode st = http.mapper().createObjectNode();
                st.put("infusionId", infusionId);
                st.put("drugName", skinTestDrug(drug.getName()));
                st.put("remark", "输液前皮试");
                CallResult skin = call("打皮试", "/medicaltech/infusionRoom/skinTest", nurse, st, steps);
                if (!ok(skin)) {
                    return cleanup(infusionId, applyId, "打皮试", skin.message(), data, steps);
                }
                long skinTestId = skin.data().path("skinTestId").asLong();
                data.put("skinTestId", skinTestId);
                sleep(SKIN_TEST_OBSERVE_MS);
                boolean positive = rnd() < cfg.getSkinTestPositiveRatio();
                ObjectNode sr = http.mapper().createObjectNode();
                sr.put("skinTestId", skinTestId);
                sr.put("result", positive ? 2 : 1);
                sr.put("remark", positive ? "局部红晕、伪足，判为阳性" : "无红肿硬结，判为阴性");
                CallResult sres = call("皮试判读", "/medicaltech/infusionRoom/skinTestResult", nurse, sr, steps);
                if (!ok(sres)) {
                    return cleanup(infusionId, applyId, "皮试判读", sres.message(), data, steps);
                }
                data.put("skinTestResult", positive ? "阳性" : "阴性");
                if (!positive) {
                    emit("皮试完成", "待输注", data, null);
                }
                if (positive) {
                    // HIS 判阳性时已自动取消输液单并释放座位，未执行的治疗次数也要一起取消
                    if (applyId > 0) {
                        ObjectNode c = http.mapper().createObjectNode();
                        c.put("applyId", applyId);
                        c.put("reason", "皮试阳性，输液取消");
                        call("取消治疗单", "/emr/treatment/cancelApply", nurse, c, steps);
                    }
                    data.put("status", "皮试阳性-已取消");
                    data.put("durationSec", 0);
                    log.info("输液患者 {}：皮试阳性，已取消（座位 {} 释放）", infusionNo, seat.seatNo());
                    return new Run(true, "皮试阳性取消", "", data, List.copyOf(steps));
                }
            }

            // ⑤ 开始输注
            ObjectNode start = http.mapper().createObjectNode();
            start.put("infusionId", infusionId);
            start.put("dripRate", drug.getDripRate());
            CallResult started = call("开始输注", "/medicaltech/infusionRoom/start", nurse, start, steps);
            if (!ok(started)) {
                return cleanup(infusionId, applyId, "开始输注", started.message(), data, steps);
            }
            long infusionStartAt = System.currentTimeMillis();
            emit("输注中", "待巡视", data, null);

            // ⑥ 巡视 + 等输液结束（这里是真等：按倍速折算）
            double scale = Math.max(0.5, cfg.getTimeScale());
            long totalMs = Math.max(20_000L, (long) (durationMinutes * 60_000L / scale));
            int roundMs = (int) Math.max(8_000L,
                    (cfg.getRoundMinMinutes() + cfg.getRoundMaxMinutes()) / 2.0 * 60_000L / scale);
            int rounds = Math.min(12, Math.max(1, (int) Math.round(totalMs * 1.0 / roundMs)));
            boolean cancelMid = rnd() < cfg.getCancelRatio();
            int plannedCancelAt = cancelMid ? Math.max(1, rounds / 3) : Integer.MAX_VALUE;
            long stepMs = totalMs / (rounds + 1);
            for (int i = 1; i <= rounds; i++) {
                sleep(stepMs);
                double leftRatio = 1.0 - (double) i / (rounds + 1);
                int remain = Math.max(0, (int) Math.round(drug.getVolume() * leftRatio));
                ObjectNode rd = http.mapper().createObjectNode();
                rd.put("infusionId", infusionId);
                rd.put("dripRate", drug.getDripRate());
                rd.put("remainingVolume", remain);
                rd.put("remark", roundRemark(drug, remain, i == plannedCancelAt));
                CallResult r = call("巡视" + i + "/" + rounds, "/medicaltech/infusionRoom/round", nurse, rd, steps);
                if (!ok(r)) {
                    return cleanup(infusionId, applyId, "巡视", r.message(), data, steps);
                }
                data.put("remainingMl", remain);
                data.put("round", i);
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
                    if (ok(cr) && applyId > 0) {
                        ObjectNode ca = http.mapper().createObjectNode();
                        ca.put("applyId", applyId);
                        ca.put("reason", "输液中途取消");
                        call("取消治疗单", "/emr/treatment/cancelApply", nurse, ca, steps);
                    }
                    data.put("status", "中途取消");
                    data.put("durationSec", (System.currentTimeMillis() - infusionStartAt) / 1000);
                    log.info("输液患者 {}：输液中取消（{}），座位 {} 释放", infusionNo, c.get("cancelReason").asText(),
                            seat.seatNo());
                    return new Run(ok(cr), "中途取消", "", data, List.copyOf(steps));
                }
            }
            sleep(Math.max(5_000L, stepMs));
            int roundsDone = rounds;

            // ⑦ 结束输注：偶尔带一次不良反应
            boolean adverse = rnd() < cfg.getAdverseRatio();
            ObjectNode fin = http.mapper().createObjectNode();
            fin.put("infusionId", infusionId);
            fin.put("adverseFlag", adverse ? 1 : 0);
            if (adverse) {
                fin.put("adverseDesc", "输注后期出现轻度寒战、皮肤发痒，减慢滴速并观察后缓解");
            }
            CallResult finished = call("结束输注", "/medicaltech/infusionRoom/finish", nurse, fin, steps);
            if (!ok(finished)) {
                return cleanup(infusionId, applyId, "结束输注", finished.message(), data, steps);
            }
            data.put("status", "已完成");
            data.put("rounds", roundsDone);
            emit("结束输注", "待缴费", data, null);
            data.put("adverse", adverse);
            data.put("durationSec", (System.currentTimeMillis() - infusionStartAt) / 1000);

            // ⑧ 治疗打卡（按次计费）+ 缴治疗费
            boolean chargeOk = false;
            if (execRecordId > 0) {
                ObjectNode exec = http.mapper().createObjectNode();
                exec.put("recordId", execRecordId);
                exec.put("recordStatus", 1);
                exec.put("result", "静脉输液 " + roundsDone + " 次巡视，过程" + (adverse ? "出现轻度不良反应，已处理" : "顺利")
                        + "，输液结束拔针");
                exec.put("remark", "门诊输液室执行");
                CallResult execRes = call("治疗打卡", "/emr/treatment/execExecute", nurse, exec, steps);
                if (ok(execRes)) {
                    chargeOk = true;
                    data.put("treatmentCharge", execRes.data().path("chargeAmount").asText("")
                            + (execRes.data().path("chargeNotice").asText("").isBlank()
                            ? "" : "（" + execRes.data().path("chargeNotice").asText("") + "）"));
                    // 治疗费是「打卡即记账」，出账后还要收费窗口收款
                    payEncounter(registId, 0, "缴治疗费", cashier, steps);
                }
            }
            data.put("treatmentCharged", chargeOk);

            log.info("输液患者 {}（{}岁）座位 {} 完成：{}，巡视 {} 次，用时 {}s", infusionNo, age, seat.seatNo(),
                    drug.getName(), roundsDone, data.get("durationSec"));
            return new Run(true, "已完成", "", data, List.copyOf(steps));
        } catch (Exception e) {
            log.warn("输液会话异常：{}", e.getMessage());
            return cleanup(infusionId, applyId, "异常", e.getClass().getSimpleName() + " " + e.getMessage(), data, steps);
        }
    }

    // ── 治疗申请 ─────────────────────────────────────────────

    private record Treatment(boolean ok, long registId, long applyId, long execRecordId) {
    }

    /**
     * 挂号 → 缴挂号费 → 开治疗单（静脉输液，1 次）。
     *
     * <p>治疗站由护士开单、护士执行，权限只在 10014/10012；护士是本科室数据范围，
     * 所以挂号必须落在护士所在科室（默认心血管内科），否则开单会被科室数据范围拒。
     */
    private Treatment prepareTreatment(Persona persona, long patientId, RoleSession cashier, List<Step> steps) {
        RoleSession nurse = nurseSession();
        RoleSession registrar = pool.registrar();
        if (nurse == null || registrar == null) {
            steps.add(new Step("挂号", false, 0, "缺挂号或输液护士岗位", 0));
            return new Treatment(false, 0, 0, 0);
        }
        SlotInfo slot = master.nextSlotForDept(cfg.getNurseDeptId());
        if (slot == null) {
            // 号源被打光：按科室补号后再取（和门诊链路同一套补能）
            master.growCapacityNow(pool.one("scheduler"), pool.one("outpatient"), registrar);
            slot = master.nextSlotForDept(cfg.getNurseDeptId());
        }
        if (slot == null) {
            // 门诊链路只缓存「有余号」的班次，号打光后缓存里就查不到本科室了。
            // 输液室是归口科室、天天满号，必须直接查排班主表并按科室加号再取段。
            slot = slotByDeptDirect(registrar, pool.one("scheduler"), steps);
        }
        if (slot == null) {
            steps.add(new Step("挂号", false, 0, "科室 " + cfg.getNurseDeptId() + " 当天没有可用号源（补号后仍为空）", 0));
            return new Treatment(false, 0, 0, 0);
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
            return new Treatment(false, 0, 0, 0);
        }
        long registId = reg.data().path("id").asLong();
        long billId = reg.data().path("billId").asLong(0);
        // 挂号费先收掉：HIS 里欠费单会挂账，后面日结说不清
        payEncounter(registId, billId, "缴挂号费", cashier, steps);

        long itemId = resolveTreatmentItem(nurse, steps);
        if (itemId <= 0) {
            return new Treatment(false, registId, 0, 0);
        }
        ObjectNode ap = http.mapper().createObjectNode();
        ap.put("registId", registId);
        ap.put("treatmentItemId", itemId);
        ap.put("totalTimes", 1);
        ap.put("intervalDays", 1);
        ap.put("startDate", LocalDate.now().toString());
        ap.put("remark", "门诊输液治疗（仿真）");
        CallResult apply = call("开治疗单", "/emr/treatment/applyUpsert", nurse, ap, steps);
        if (!ok(apply)) {
            return new Treatment(false, registId, 0, 0);
        }
        long applyId = apply.data().path("apply").path("applyId").asLong();
        JsonNode execs = apply.data().path("execList");
        long recordId = execs.isArray() && execs.size() > 0 ? execs.get(0).path("recordId").asLong() : 0;
        if (recordId <= 0) {
            steps.add(new Step("开治疗单", false, 0, "治疗单已开但没有排期流水", 0));
            return new Treatment(false, registId, applyId, 0);
        }
        return new Treatment(true, registId, applyId, recordId);
    }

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
        q.put("deptId", cfg.getNurseDeptId());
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
            best = n;
            if (n.path("availableSource").asInt(0) > 0) {
                break;
            }
        }
        if (best == null) {
            return null;
        }
        long scheduleId = best.path("id").asLong();
        long deptId = best.path("deptId").asLong(cfg.getNurseDeptId());
        String deptName = best.path("deptName").asText("");
        long doctorId = best.path("doctorId").asLong(0);
        String doctorName = best.path("doctorName").asText("");
        if (best.path("availableSource").asInt(0) <= 0) {
            ObjectNode add = http.mapper().createObjectNode();
            add.put("scheduleId", scheduleId);
            add.put("addNum", 50);
            add.put("reason", "门诊输液治疗号源补充");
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

    /** 按关键字解析「静脉输液(每组)」项目，不写死价表主键；解析不到才退回配置 ID。 */
    private long resolveTreatmentItem(RoleSession nurse, List<Step> steps) {        String kw = URLEncoder.encode(cfg.getTreatmentItemKeyword() == null ? "静脉输液" : cfg.getTreatmentItemKeyword(),
                StandardCharsets.UTF_8);
        CallResult r = call("治疗项目", "/emr/treatment/item/selectList?keyword=" + kw + "&limit=30", nurse, null, steps);
        if (ok(r) && r.data().isArray()) {
            for (JsonNode n : r.data()) {
                String name = n.path("itemName").asText("");
                BigDecimal price = new BigDecimal(n.path("price").asText("0"));
                if (name.contains("静脉输液") && !name.contains("留置") && price.signum() > 0) {
                    return n.path("itemId").asLong(0);
                }
            }
        }
        return cfg.getTreatmentItemId() == null ? 0 : cfg.getTreatmentItemId();
    }

    // ── 座位 ─────────────────────────────────────────────────

    private Seat waitSeat(RoleSession nurse, int age, List<Step> steps) {
        long deadline = System.currentTimeMillis() + Math.max(1, cfg.getMaxSeatWaitMinutes()) * 60_000L;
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
            sleep(20_000L);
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
        ObjectNode pay = http.mapper().createObjectNode();
        pay.put("billId", billId);
        pay.put("sourceType", 1);
        pay.put("requestId", java.util.UUID.randomUUID().toString());
        ObjectNode item = pay.putArray("items").addObject();
        item.put("payMethod", 1);
        item.put("amount", payable);
        CallResult paid = call(stepName, "/charge/settlementBill/pay", cashier, pay, steps);
        return ok(paid);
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

    /** 输液护士：优先配置账号对应的人；多岗位池里按科室取，避免拿到别科护士被数据范围拒。 */
    private RoleSession nurseSession() {
        for (RoleSession s : pool.all("nurse")) {
            if (cfg.getNurseDeptId() != null && s.deptId() == cfg.getNurseDeptId()) {
                return s;
            }
        }
        return pool.one("nurse");
    }

    private BizSimProperties.Infusion.Drug pickDrug(AllergyFactory.Profile allergy) {
        List<BizSimProperties.Infusion.Drug> list = cfg.getDrugs();
        if (list == null || list.isEmpty()) {
            return new BizSimProperties.Infusion.Drug("0.9%氯化钠注射液 250ml", false, 250, 60);
        }
        // 已知过敏的药直接避让：给青霉素过敏的人挂一瓶头孢曲松，皮试还没做就已经是事故了
        List<BizSimProperties.Infusion.Drug> usable = new ArrayList<>();
        for (BizSimProperties.Infusion.Drug d : list) {
            if (allergy == null || !allergy.conflictsWith(d.getName())) {
                usable.add(d);
            }
        }
        if (usable.isEmpty()) {
            usable = list;
        }
        return usable.get(ThreadLocalRandom.current().nextInt(usable.size()));
    }

    private String skinTestDrug(String drugSummary) {
        // 皮试药物名取主药名（去掉溶媒与剂量），HIS 只做展示
        String s = drugSummary;
        if (s.contains("+")) {
            s = s.substring(s.indexOf('+') + 1).trim();
        }
        if (s.contains("（")) {
            s = s.substring(0, s.indexOf('（'));
        }
        return s.isBlank() ? "青霉素" : s;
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

    /** 会话中断清理：取消未完成的输液单、取消未执行的治疗次数——座位必须释放，不能把库留给下一个人。 */
    private Run cleanup(long infusionId, long applyId, String stage, String reason, Map<String, Object> data,
                        List<Step> steps) {
        RoleSession nurse = nurseSession();
        if (infusionId > 0 && nurse != null) {
            ObjectNode c = http.mapper().createObjectNode();
            c.put("infusionId", infusionId);
            c.put("cancelReason", "仿真会话中断清理（断点：" + stage + "）");
            CallResult r = http.post("/medicaltech/infusionRoom/cancel", nurse.token(), c.toString());
            steps.add(new Step("中断清理-取消输液单", ok(r), r.bizCode(), ok(r) ? "" : r.message(), r.elapsedMs()));
        }
        if (applyId > 0 && nurse != null) {
            ObjectNode c = http.mapper().createObjectNode();
            c.put("applyId", applyId);
            c.put("reason", "输液会话中断：" + stage);
            CallResult r = http.post("/emr/treatment/cancelApply", nurse.token(), c.toString());
            steps.add(new Step("中断清理-取消治疗单", ok(r), r.bizCode(), ok(r) ? "" : r.message(), r.elapsedMs()));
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
        return ThreadLocalRandom.current().nextDouble();
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(Math.max(0, ms));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
