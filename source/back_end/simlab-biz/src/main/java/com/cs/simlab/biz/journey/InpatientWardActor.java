package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.insurance.MssInsuranceClient;
import com.cs.simlab.biz.persona.AllergyFactory;
import com.cs.simlab.biz.persona.DeptProfile;
import com.cs.simlab.biz.persona.Persona;
import com.cs.simlab.biz.persona.PersonaFactory;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 住院在院过程的阶段动作执行器（纯动作，不含调度与留痕）。
 *
 * <p>与一次性跑完的 {@link InpatientDayScenarios} 不同：这里把入院后的链路拆成一串可独立调用的
 * 阶段动作（开嘱 → 校对 → 评估 → 首班护理 → 执行计费 → 对账 → 结算出院），每个动作吃一份
 * {@link WardContext} 快照、回写进度计数，由 web 层状态机按轮次挑一个阶段推进。
 *
 * <p>职责边界：HIS 是业务正本——在不在院、医嘱/账单/文书状态都以 HIS 接口回读为准；本执行器
 * 只模拟「人来操作」，用岗位 token 调 HIS 既有接口，不直连 HIS 库、不改 HIS 表结构。
 * 编排上下文（挂的哪张 admissionId、床位、人设、走到哪个阶段）由调用方落在仿真留痕库。
 */
public final class InpatientWardActor {

    private static final Logger log = LoggerFactory.getLogger(InpatientWardActor.class);

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private static final int BED_FREE = 1;

    /** 阶段常量：与留痕实例 stage 字段一致，按住院先后顺序排列。 */
    public static final String STAGE_ADMITTED = "ADMITTED";
    public static final String STAGE_ORDER_WRITTEN = "ORDER_WRITTEN";
    public static final String STAGE_ORDER_VERIFIED = "ORDER_VERIFIED";
    public static final String STAGE_ASSESSED = "ASSESSED";
    public static final String STAGE_NURSING_RECORDED = "NURSING_RECORDED";
    public static final String STAGE_ORDERS_EXECUTED = "ORDERS_EXECUTED";
    public static final String STAGE_BILLED = "BILLED";
    public static final String STAGE_SETTLED = "SETTLED";
    public static final String STAGE_DISCHARGED = "DISCHARGED";

    /** HIS 住院列表反查口径：在院状态。 */
    public enum HisState { IN_HOSPITAL, DISCHARGED, NOT_FOUND, UNKNOWN }

    private final JsonHttp http;
    private final RolePool pool;
    private final CertSeeder certSeeder;
    private final String signPin;
    private final MssInsuranceClient insurance;
    /** 出院结算收款：医保结算后自付差额走 chaipay 扫码，失败再回退现金。 */
    private final ChaipayPayer qrPayer;

    public InpatientWardActor(JsonHttp http, RolePool pool, CertSeeder certSeeder,
                              String signPin, MssInsuranceClient insurance, BizSimProperties props) {
        this.http = http;
        this.pool = pool;
        this.certSeeder = certSeeder;
        this.signPin = signPin == null || signPin.isBlank() ? "246813" : signPin;
        this.insurance = insurance;
        this.qrPayer = new ChaipayPayer(props, http, null);
    }

    // ── 上下文快照 ──────────────────────────────────────────

    /**
     * 一位在院仿真患者的编排上下文。序列化成 JSON 落仿真留痕库，重启后按 admissionId 恢复。
     * 业务事实（在院与否、医嘱/账单状态）不在这里记，每轮推进前回读 HIS 对账。
     */
    public static final class WardContext {
        public long patientId;
        public String patientNo = "";
        public String patientName = "";
        public long admissionId;
        public long wardId;
        public String wardName = "";
        public long bedId;
        public String bedNo = "";
        public long deptId;
        public String deptName = "";
        /** 入院时年龄（天）与性别：出院重取诊断、病案首页都按它卡，旧上下文缺这个字段时按成人处理。 */
        public int ageDays = -1;
        public int gender;
        /** 本次住院的主要诊断（按收治科室取），出院诊断与病案首页都以它为准。 */
        public String diagnosisName = "";
        public String diagnosisCode = "";
        public long doctorId;
        public String doctorName = "";
        /** 入院时参保结果快照：只用于仿真选结算方式，险种正本以 HIS 住院账户为准，不在这里记业务事实。 */
        public boolean insured;
        public String insuranceType;
        public String admitTime = "";
        /** 医生/护士证书是否就绪：不可用时医嘱段跳过，护理文书照常造。 */
        public boolean certReady;
        public int assessCount;
        public int recordCount;
        public int execCount;
        /** 上一次阶段推进时间（TS），用于阶段间隔控制。 */
        public String lastStageAt = "";
        /** 下一批待补的巡视文书轮次（0/1/2），超出表示三测时点已补齐。 */
        public int roundIndex;
        /** 上一次尝试时间（TS），用于失败冷却。 */
        public String lastAttemptAt = "";
        /** 连续对账/推进失败次数，超阈值由状态机兜底收尾。 */
        public int failStreak;
        public String note = "";

        public LocalDateTime admitAt() {
            return parseTs(admitTime);
        }

        public LocalDateTime lastStage() {
            return parseTs(lastStageAt);
        }
    }

    /** 入院结果：成功带上下文，失败带原因。 */
    public record AdmitOutcome(WardContext ctx, String failReason) {
        public boolean ok() { return ctx != null; }
    }

    /** 单个阶段动作结果。{@code skipped=true} 表示条件不满足主动跳过（如无证书跳过医嘱段），不算失败。 */
    public record StageResult(boolean ok, boolean skipped, String stage, String message,
                              Integer httpStatus, Integer bizCode, Long ms,
                              Map<String, Object> extra) {
        public static StageResult pass(String stage, String message, Map<String, Object> extra) {
            return new StageResult(true, false, stage, message, null, null, 0L, extra);
        }

        public static StageResult skip(String stage, String message) {
            return new StageResult(true, true, stage, message, null, null, 0L, Map.of());
        }

        public static StageResult fail(String stage, String message, CallResult r) {
            return new StageResult(false, false, stage, message,
                    r == null ? null : r.httpStatus(), r == null ? null : r.bizCode(),
                    r == null ? 0L : r.elapsedMs(), Map.of());
        }
    }

    // ── 入院：建档 → 选床 → 办理入院 ──────────────────────────

    public AdmitOutcome admitNew() {
        RoleSession cashier = pool.one("cashier");
        RoleSession itadmin = pool.one("itadmin");
        if (cashier == null) {
            return new AdmitOutcome(null, "缺收费员岗位账号（建档/结算要用）");
        }
        // 先定病区，再按病区科室定人：病区收什么年龄段，患者就造什么年龄段；
        // 医生/护士也必须是这个科室的（HIS 住院单、医嘱、护理文书都按本科室数据范围过滤）。
        AdmitTarget target = admitTarget();
        if (target == null) {
            return new AdmitOutcome(null, "没有既能收人、又有本科室医生/护士在岗的病区（床位与医护是硬上限）");
        }
        JsonNode ward = target.ward();
        RoleSession doctor = target.doctor();
        RoleSession nurse = target.nurse();
        if (ward == null) {
            return new AdmitOutcome(null, "没有空闲床位的病区（床位是硬上限，先腾床或加床）");
        }
        JsonNode bed = freeBedIn(doctor, ward.path("wardId").asLong());
        if (bed == null) {
            return new AdmitOutcome(null, "病区 " + ward.path("wardName").asText("") + " 取不到空闲床位");
        }

        // 电子签名：医嘱开立/校对要软签，没证书医嘱段会被签名域拒；护理文书不受影响。
        boolean doctorCert = false;
        boolean nurseCert = false;
        if (certSeeder != null && itadmin != null) {
            try {
                doctorCert = certSeeder.ensureIssued(itadmin, doctor.employeeId(), doctor.realName(),
                        doctor.deptId(), "");
                nurseCert = certSeeder.ensureIssued(itadmin, nurse.employeeId(), nurse.realName(),
                        nurse.deptId(), "");
            } catch (Exception e) {
                log.debug("住院证书办理未就绪：{}", e.getMessage());
            }
        }
        boolean certReady = doctorCert && nurseCert;

        String wardDeptName = ward.path("deptName").asText("");
        // 建档：先在医保局端按概率参保，抽中才开户并回写费别/医保号，未抽中按自费。
        // 人跟着病区走：新生儿科收 3~27 天的，老年病科收 60 岁以上的，不会给新生儿科塞成年人
        Persona persona = PersonaFactory.forDept(wardDeptName);
        AllergyFactory.Profile allergy = AllergyFactory.of(persona);
        int age = DeptProfile.ageOf(persona.birthDate());
        int ageDays = (int) ChronoUnit.DAYS.between(persona.birthDate(), LocalDate.now());
        String insType = insurance == null ? null
                : insurance.ensureInsured(persona.idCard(), persona.name(), persona.gender(), age);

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
        if (insType != null) {
            p.put("medicalInsuranceType", insType);
            p.put("medicalInsuranceNo", persona.idCard());
        }
        CallResult created = http.post("/patient/patientUpsert", cashier.token(), p.toString());
        if (created.bizCode() != 200) {
            return new AdmitOutcome(null, "建档失败：" + created.message());
        }
        long patientId = created.data().path("id").asLong();
        String patientNo = created.data().path("patientNo").asText("");
        AllergyWriter.write(http, nurse, patientId, allergy);

        LocalDateTime admitAt = LocalDateTime.now().withNano(0);
        WardContext ctx = new WardContext();
        ctx.patientId = patientId;
        ctx.patientNo = patientNo;
        ctx.patientName = persona.name();
        ctx.wardId = ward.path("wardId").asLong();
        ctx.wardName = ward.path("wardName").asText("");
        ctx.bedId = bed.path("bedId").asLong();
        ctx.bedNo = bed.path("bedNo").asText("");
        ctx.deptId = ward.path("deptId").asLong();
        ctx.deptName = ward.path("deptName").asText("");
        ctx.ageDays = ageDays;
        ctx.gender = persona.gender();
        // 主要诊断跟收治科室走，并且必须与患者年龄/性别相容：
        // 新生儿科只出新生儿病种，妇科/产科只出女性病种，对不上时退「发热待查」而不是硬套
        WardDiagnosis.Case diag = WardDiagnosis.pick(ctx.deptName, ctx.wardName, ageDays, persona.gender());
        ctx.diagnosisName = diag.name();
        ctx.diagnosisCode = diag.icd();
        ctx.doctorId = doctor.employeeId();
        ctx.doctorName = doctor.realName();
        ctx.insured = insType != null;
        ctx.insuranceType = insType;
        ctx.admitTime = admitAt.format(TS);
        ctx.lastStageAt = admitAt.format(TS);
        ctx.certReady = certReady;

        // 入院登记走护士站：ipd:inpatient:edit 只授给护士/护士长，住院医生没有这个码。
        ObjectNode body = http.mapper().createObjectNode();
        body.put("patientId", ctx.patientId);
        body.put("wardId", ctx.wardId);
        body.put("bedId", ctx.bedId);
        body.put("deptId", ctx.deptId);
        body.put("admitDoctorId", ctx.doctorId);
        body.put("admitTime", admitAt.format(TS));
        body.put("admitWay", 1);
        body.put("admitDiagnosisName", ctx.diagnosisName);
        body.put("admitDiagnosisCode", ctx.diagnosisCode);
        body.put("diagnosis", ctx.diagnosisName);
        CallResult r = http.post("/patient/inpatient/admit", nurse.token(), body.toString());
        if (r.bizCode() != 200) {
            return new AdmitOutcome(null, "入院办理失败：" + r.message());
        }
        ctx.admissionId = parseLong(r.data().asText("0"));
        if (ctx.admissionId <= 0) {
            return new AdmitOutcome(null, "入院办理未返回住院 ID");
        }
        log.info("仿真新收住院：{} 床位 {} admissionId={}", ctx.patientName, ctx.bedNo, ctx.admissionId);
        return new AdmitOutcome(ctx, null);
    }

    // ── 阶段动作 ──────────────────────────────────────────

    /**
     * 医生开长期 + 临时医嘱。证书不可用时跳过医嘱链，由状态机继续走护理段。
     * 单价为仿真造数的简化口径（HIS 医嘱保存直接取入参价、不反查价表）；真实医生站是选项目后从价表回填，
     * 后续若要高保真，可改为先回读 HIS 价表字典再带价，这里不在仿真侧另立价格口径。
     */
    public StageResult writeOrders(WardContext ctx) {
        if (!ctx.certReady) {
            return StageResult.skip(STAGE_ORDER_WRITTEN, "医生或护士无有效签名证书，医嘱开立跳过（护理文书照常）");
        }
        RoleSession doctor = doctorOf(ctx);
        if (doctor == null) {
            return StageResult.fail(STAGE_ORDER_WRITTEN, "找不到主管医生岗位", null);
        }
        LocalDateTime admitAt = ctx.admitAt();

        ObjectNode standing = http.mapper().createObjectNode();
        standing.put("admissionId", ctx.admissionId);
        standing.put("orderType", 1);
        standing.put("source", 1);
        standing.put("startTime", admitAt.plusMinutes(30).format(TS));
        standing.put("pin", signPin);
        standing.put("remark", "入院长期医嘱：护理级别、饮食、吸氧");
        ArrayNode si = standing.putArray("items");
        si.add(item(5, "NUR-L1", "一级护理", "日", 1, "40.00", "qd", "其他"));
        // 膳食医嘱按 10（临床营养）开：HIS 在校对通过时才把营养医嘱派生为膳食方案，
        // 营养科工作台上的「待接收」就是这么来的。挂成 9（其他）只会产生一条计费项，
        // 营养科永远收不到单——这正是之前膳食医嘱执行页只有存量、没有在途单据的原因。
        String[] diet = dietOrderOf(ctx.diagnosisName);
        si.add(item(10, diet[0], diet[1], "日", 1, "12.00", "qd", "口服"));
        si.add(item(4, "O2-NAS", "鼻导管吸氧 2L/min", "次", 1, "25.00", "qd", "吸入"));

        // 按入院诊断入临床路径：入径记录推送到「医疗质量 → 临床路径」，第 1 天路径步骤同时作为入院当日临时医嘱开立
        PathwayPlan.Plan pathway = PathwayPlan.resolve(http, doctor, ctx.admissionId, ctx.deptId,
                ctx.diagnosisCode, ctx.diagnosisName, admitAt.toLocalDate());
        List<String[]> pathItems = new ArrayList<>();
        if (pathway != null) {
            Map<String, String[]> picked = new LinkedHashMap<>();
            Map<String, Integer> qty = new LinkedHashMap<>();
            for (PathwayPlan.Step step : pathway.steps) {
                if (step.dayNo != 1) {
                    continue;
                }
                String[] cat = PathwayPlan.catalog(step.itemCode);
                if (cat == null) {
                    continue;
                }
                picked.putIfAbsent(cat[0], cat);
                qty.merge(cat[0], 1, Integer::sum);
            }
            for (Map.Entry<String, String[]> e : picked.entrySet()) {
                String[] row = e.getValue().clone();
                row[5] = String.valueOf(qty.getOrDefault(e.getKey(), 1));
                pathItems.add(row);
            }
        }

        ObjectNode temp = http.mapper().createObjectNode();
        temp.put("admissionId", ctx.admissionId);
        temp.put("orderType", 2);
        temp.put("source", 1);
        temp.put("startTime", admitAt.plusMinutes(40).format(TS));
        temp.put("pin", signPin);
        temp.put("remark", pathway != null ? "入院当日按临床路径开立（" + pathway.pathwayName + " 第1天）" : "入院当日检查与治疗");
        ArrayNode ti = temp.putArray("items");
        if (!pathItems.isEmpty()) {
            for (String[] row : pathItems) {
                int feeType = Integer.parseInt(row[2]);
                int orderClass;
                String route;
                if (feeType == 2 || feeType == 3) {
                    orderClass = 1;
                    route = "口服";
                } else if (feeType == 5) {
                    orderClass = 2;
                    route = "其他";
                } else if (feeType == 6) {
                    orderClass = 3;
                    route = "其他";
                } else {
                    orderClass = 4;
                    route = "其他";
                }
                ti.add(item(orderClass, row[0], row[1], row[4], Integer.parseInt(row[5]), row[3], "once", route));
            }
        } else {
            ti.add(item(3, "LAB-CBC", "血常规", "次", 1, "25.00", "once", "其他"));
            ti.add(item(2, "IMG-CT-CHEST", "胸部 CT 平扫", "次", 1, "350.00", "once", "其他"));
            ti.add(item(2, "ECG-12", "十二导联心电图", "次", 1, "30.00", "once", "其他"));
            ObjectNode drug = item(1, "DRUG-NS500", "0.9% 氯化钠注射液", "瓶", 1, "45.00", "bid", "静滴");
            drug.put("spec", "500ml");
            drug.put("dosage", 500);
            drug.put("dosageUnit", "ml");
            ti.add(drug);
        }

        CallResult s = http.post("/patient/inpatient/order/save", doctor.token(), standing.toString());
        if (s.bizCode() != 200) {
            return StageResult.fail(STAGE_ORDER_WRITTEN, "长期医嘱开立失败：" + s.message(), s);
        }
        CallResult t = http.post("/patient/inpatient/order/save", doctor.token(), temp.toString());
        if (t.bizCode() != 200) {
            return StageResult.fail(STAGE_ORDER_WRITTEN, "临时医嘱开立失败：" + t.message(), t);
        }
        return StageResult.pass(STAGE_ORDER_WRITTEN, "长期 + 临时医嘱已开立", Map.of());
    }

    /** 护士校对：未校对不能执行。 */
    public StageResult verifyOrders(WardContext ctx) {
        if (!ctx.certReady) {
            return StageResult.skip(STAGE_ORDER_VERIFIED, "医嘱链未启用，校对跳过");
        }
        RoleSession nurse = pool.one("nurse");
        if (nurse == null) {
            return StageResult.fail(STAGE_ORDER_VERIFIED, "找不到护士岗位", null);
        }
        List<Long> ids = pendingVerifyOrderIds(nurse, ctx.admissionId);
        if (ids.isEmpty()) {
            return StageResult.skip(STAGE_ORDER_VERIFIED, "待校对医嘱为 0 条");
        }
        ObjectNode body = http.mapper().createObjectNode();
        ArrayNode arr = body.putArray("orderIds");
        ids.forEach(arr::add);
        body.put("pin", signPin);
        CallResult r = http.post("/patient/inpatient/order/verify", nurse.token(), body.toString());
        if (r.bizCode() != 200) {
            return StageResult.fail(STAGE_ORDER_VERIFIED, "医嘱校对失败：" + r.message(), r);
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("verifiedCount", ids.size());
        return StageResult.pass(STAGE_ORDER_VERIFIED, "已校对 " + ids.size() + " 条医嘱", extra);
    }

    /** 入院护理评估五类量表（Braden / Morse / NRS / Caprini / 管路滑脱）。 */
    public StageResult assess(WardContext ctx) {
        RoleSession nurse = pool.one("nurse");
        if (nurse == null) {
            return StageResult.fail(STAGE_ASSESSED, "找不到护士岗位", null);
        }
        // 真床旁是一张入院评估单填完一次性提交：五类量表同一动作时刻，只有秒级先后
        LocalDateTime formAt = admissionAssessAt(ctx);
        int ok = 0;
        ok += assess(nurse, ctx, 1, "Braden 压疮风险评估", formAt.minusSeconds(40),
                bradenItems(2, 2, 1, 2, 2, 2));
        ok += assess(nurse, ctx, 2, "Morse 跌倒风险评估", formAt.minusSeconds(30),
                morseItems(25, 0, 15, 10, 0, 0));
        ok += assess(nurse, ctx, 3, "NRS 疼痛评估", formAt.minusSeconds(20), nrsItems(4));
        ok += assess(nurse, ctx, 4, "Caprini 静脉血栓风险评估", formAt.minusSeconds(10),
                capriniItems(1, 1, 1, 1, 1));
        ok += assess(nurse, ctx, 5, "管路滑脱风险评估", formAt, tubeItems(2));
        ctx.assessCount = ok;
        if (ok <= 0) {
            return StageResult.fail(STAGE_ASSESSED, "护理评估全部失败", null);
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("assessCount", ok);
        return StageResult.pass(STAGE_ASSESSED, "入院评估完成 " + ok + " 张量表", extra);
    }

    /** 首班护理文书：入院即时三测 + 白班护理记录。后续时点由在院巡视阶段补。 */
    public StageResult nursingFirstShift(WardContext ctx) {
        RoleSession nurse = pool.one("nurse");
        if (nurse == null) {
            return StageResult.fail(STAGE_NURSING_RECORDED, "找不到护士岗位", null);
        }
        LocalDateTime admitAt = ctx.admitAt();
        int ok = 0;
        LocalDateTime p1 = admitAt.plusMinutes(60);
        ok += temp(nurse, ctx, p1, shiftOf(p1), 37.2, 88, 19, 122, 78, 97);
        LocalDateTime n1 = admitAt.plusHours(2);
        ok += note(nurse, ctx, n1, shiftOf(n1),
                "入院介绍：病房环境、探视与陪护制度、呼叫器使用；跌倒/压疮防范宣教，患者及家属表示知晓。"
                        + "协助更换病员服，测身高体重，建立静脉通路（右手背，留置针 22G），输液通畅。");
        ctx.recordCount = ok;
        if (ok <= 0) {
            return StageResult.fail(STAGE_NURSING_RECORDED, "首班护理文书全部失败", null);
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("recordCount", ok);
        return StageResult.pass(STAGE_NURSING_RECORDED, "首班三测与护理记录完成", extra);
    }

    /** 在院巡视：补下一批三测/护理记录（白班午后、小夜、大夜按入院时长轮次补）。 */
    public StageResult nursingRound(WardContext ctx, String currentStage, int roundIndex) {
        RoleSession nurse = pool.one("nurse");
        if (nurse == null) {
            return StageResult.fail(currentStage, "找不到护士岗位", null);
        }
        LocalDateTime admitAt = ctx.admitAt();
        // 三个后续时点：+6h 白班午后、+14h 小夜、+22h 大夜；roundIndex 超出就不再补。
        LocalDateTime[] times = {admitAt.plusHours(6), admitAt.plusHours(14), admitAt.plusHours(22)};
        if (roundIndex < 0 || roundIndex >= times.length) {
            return StageResult.skip(currentStage, "后续三测时点已补齐");
        }
        LocalDateTime at = times[roundIndex];
        int ok = temp(nurse, ctx, at, shiftOf(at), 37.6 + roundIndex * 0.1, 90 + roundIndex * 2,
                19, 118 + roundIndex * 2, 77, 97);
        if (roundIndex >= 1) {
            String content = roundIndex == 1
                    ? "小夜班交接：患者体温 37.9℃，诉轻度乏力，无胸闷气促；输液已结束，穿刺点无红肿渗液。夜间巡视 q2h，协助翻身，骶尾部皮肤完整。"
                    : "大夜班：夜间体温峰值 38.1℃，予温水擦浴后复测 37.5℃；饮水量约 800ml，尿量 900ml。晨间采血（血常规）已完成，标本已送检；床单元整洁，患者睡眠可。";
            ok += note(nurse, ctx, at.plusHours(1), shiftOf(at), content);
        }
        ctx.recordCount += ok;
        if (ok <= 0) {
            return StageResult.fail(currentStage, "巡视文书全部失败", null);
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("recordCount", ctx.recordCount);
        return StageResult.pass(currentStage, "第 " + (roundIndex + 1) + " 批巡视文书完成", extra);
    }

    /** 护士执行待执行医嘱并计费。 */
    public StageResult execOrders(WardContext ctx) {
        if (!ctx.certReady) {
            return StageResult.skip(STAGE_ORDERS_EXECUTED, "医嘱链未启用，执行计费跳过");
        }
        RoleSession nurse = pool.one("nurse");
        if (nurse == null) {
            return StageResult.fail(STAGE_ORDERS_EXECUTED, "找不到护士岗位", null);
        }
        CallResult pending = http.get("/patient/inpatient/order/execPendingList?admissionId=" + ctx.admissionId
                + "&pageNum=1&pageSize=50", nurse.token());
        List<Long> execIds = new ArrayList<>();
        if (pending.bizCode() == 200) {
            for (JsonNode n : pending.data().path("records")) {
                long id = parseLong(n.path("id").asText("0"));
                if (id > 0) {
                    execIds.add(id);
                }
            }
        }
        if (execIds.isEmpty()) {
            return StageResult.skip(STAGE_ORDERS_EXECUTED, "待执行队列为空");
        }
        ObjectNode body = http.mapper().createObjectNode();
        ArrayNode arr = body.putArray("execIds");
        execIds.forEach(arr::add);
        body.put("execStatus", 2);
        body.put("execTime", LocalDateTime.now().minusMinutes(10).format(ISO));
        body.put("execNote", "仿真：护士按计划执行");
        CallResult r = http.post("/patient/inpatient/order/exec/complete", nurse.token(), body.toString());
        if (r.bizCode() != 200) {
            return StageResult.fail(STAGE_ORDERS_EXECUTED, "医嘱执行计费失败：" + r.message(), r);
        }
        int execCount = r.data().asInt(0);
        ctx.execCount = execCount;
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("execCount", execCount);
        return StageResult.pass(STAGE_ORDERS_EXECUTED, "已执行 " + execCount + " 条医嘱并计费", extra);
    }

    /** 核对住院日清单：账随执行长出来，只回读不写。 */
    public StageResult bill(WardContext ctx) {
        RoleSession cashier = pool.one("cashier");
        if (cashier == null) {
            return StageResult.fail(STAGE_BILLED, "找不到收费员岗位", null);
        }
        LocalDate begin = ctx.admitAt().toLocalDate();
        LocalDate end = LocalDate.now();
        CallResult r = http.get("/charge/inpatient/account/dailyBill?admissionId=" + ctx.admissionId
                + "&beginDate=" + begin.format(DATE) + "&endDate=" + end.format(DATE), cashier.token());
        if (r.bizCode() != 200) {
            return StageResult.fail(STAGE_BILLED, "日清单回读失败：" + r.message(), r);
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("totalAmount", r.data().path("totalAmount").decimalValue());
        extra.put("itemCount", r.data().path("itemCount").asInt(0));
        return StageResult.pass(STAGE_BILLED, "日清单核对完成（" + extra.get("itemCount") + " 项）", extra);
    }

    /**
     * 结算 → 出院 → 床位释放。参保患者走 2206 试算 → 2207 正式结算。
     * 结算记账、出院门禁、床位释放、病案回写都由 HIS 落账；本方法只模拟收费员/护士/医生点按钮。
     */
    public StageResult settleAndDischarge(WardContext ctx) {
        RoleSession cashier = pool.one("cashier");
        RoleSession registrar = pool.one("nurse");
        RoleSession doctor = doctorOf(ctx);
        if (cashier == null || registrar == null || doctor == null) {
            return StageResult.fail(STAGE_DISCHARGED, "缺收费员/护士/医生岗位", null);
        }
        ObjectNode settle = http.mapper().createObjectNode();
        settle.put("admissionId", ctx.admissionId);
        settle.put("settleMode", ctx.insured ? 2 : 1);
        settle.put("remark", "仿真：出院前一次性结清");
        CallResult s = http.post("/charge/inpatient/account/settlement/settle", cashier.token(), settle.toString());
        if (s.bizCode() != 200) {
            return StageResult.fail(STAGE_SETTLED, "住院结算失败：" + s.message(), s);
        }
        long billId = s.data().path("id").asLong(0);
        Map<String, Object> payment = new LinkedHashMap<>();
        if (billId > 0) {
            boolean insuredSettled = false;
            if (ctx.insured) {
                // 医保接口是 POST，且要 finance:insurance:edit（收费员没有），必须走医保结算员会话
                RoleSession insurance = pool.one("insurance");
                if (insurance != null) {
                    CallResult pre = http.post("/charge/insurance/preSettle?billId=" + billId, insurance.token(), "{}");
                    if (pre.bizCode() == 200) {
                        CallResult formal = http.post("/charge/insurance/formalSettle?billId=" + billId,
                                insurance.token(), "{}");
                        insuredSettled = formal.bizCode() == 200;
                    }
                }
            }
            // 医保 2201/2301 后的个人自付差额（或自费患者整单）走收费台扫码：HIS 出码 → chaipay 付款 → HIS 入账
            payment = collectRemainder(cashier, billId, ctx.insured ? "医保后个人自付差额" : "出院结算应缴");
            if (insuredSettled && ctx.insured) {
                // 医保清单本地结算 → 出院报销报盘（2304），让医保平台侧也有这条出院结算的报盘记录
                RoleSession insurance = pool.one("insurance");
                long settlementId = findInsuranceSettlement(insurance, ctx.patientId, billId);
                if (settlementId > 0) {
                    CallResult st = http.post("/charge/settlement/settle?id=" + settlementId,
                            insurance.token(), "{}");
                    if (st.bizCode() == 200) {
                        CallResult up = http.post("/charge/settlement/upload?id=" + settlementId,
                                insurance.token(), "{}");
                        payment.put("insuranceDeclared", up.bizCode() == 200);
                    }
                }
            }
        }

        ObjectNode dis = http.mapper().createObjectNode();
        dis.put("admissionId", ctx.admissionId);
        dis.put("dischargeTime", LocalDateTime.now().minusMinutes(5).format(TS));
        dis.put("dischargeDoctorId", doctor.employeeId());
        dis.put("dischargeWay", 1);
        dis.put("deathFlag", 0);
        // 老上下文可能没有诊断（上线前已入院的），按当前病区科室补一条，避免出院写成「待查」
        String diagnosisName = ctx.diagnosisName == null || ctx.diagnosisName.isBlank()
                ? WardDiagnosis.pick(ctx.deptName, ctx.wardName,
                        ctx.ageDays < 0 ? 30 * 365 : ctx.ageDays, ctx.gender).name() : ctx.diagnosisName;
        dis.put("dischargeDiagnosis", WardDiagnosis.dischargeName(diagnosisName));
        dis.put("dischargeSummary", "住院期间予对症支持治疗，症状好转，复查指标改善，符合出院标准，嘱门诊随访。");
        CallResult d = http.post("/patient/inpatient/discharge", registrar.token(), dis.toString());
        if (d.bizCode() != 200) {
            return StageResult.fail(STAGE_DISCHARGED, "办理出院失败：" + d.message(), d);
        }
        // 出院后结束在径记录，路径统计落到已完成（失败不阻断出院）
        try {
            PathwayPlan.finish(http, doctor, ctx.admissionId);
        } catch (Exception e) {
            log.warn("[ward] 结束临床路径失败 admissionId={}: {}", ctx.admissionId, e.getMessage());
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("billId", billId);
        extra.putAll(payment);
        return StageResult.pass(STAGE_DISCHARGED, "结算完成，已办理出院并释放床位", extra);
    }

    /**
     * 收住院结算账单剩余应缴：出码→chaipay 付款→HIS 查单入账；码没付出去才回退现金。
     * 返回给留痕的收款摘要（payMode/payNo/selfPay/note）。
     */
    private Map<String, Object> collectRemainder(RoleSession cashier, long billId, String label) {
        Map<String, Object> out = new LinkedHashMap<>();
        BigDecimal remain = qrPayer.remainingDue(cashier, billId);
        if (remain == null) {
            out.put("payMode", "未收");
            out.put("note", "回读账单待缴额失败");
            return out;
        }
        out.put("selfPay", remain);
        if (remain.signum() <= 0) {
            out.put("payMode", "已结清");
            return out;
        }
        if (qrPayer.enabled()) {
            ChaipayPayer.Outcome qr = qrPayer.payBill(cashier, billId);
            if (qr.booked()) {
                out.put("payMode", "扫码");
                out.put("payNo", qr.payNo());
                out.put("note", label + "：chaipay 扫码实收 " + remain);
                return out;
            }
            if (qr.status() == ChaipayPayer.Status.PAID_UNBOOKED) {
                out.put("payMode", "扫码未落账");
                out.put("payNo", qr.payNo());
                out.put("note", qr.reason());
                return out;
            }
            BigDecimal left = qrPayer.remainingDue(cashier, billId);
            if (left != null) {
                remain = left;
            }
            if (remain.signum() <= 0) {
                out.put("payMode", "已结清");
                return out;
            }
            out.put("qrReason", qr.reason());
        }
        CallResult p = qrPayer.payCash(cashier, billId, remain);
        out.put("payMode", p.bizCode() == 200 ? "现金" : "收款失败");
        if (p.bizCode() != 200) {
            out.put("note", p.message());
        }
        return out;
    }

    /** 按患者反查医保清单 id（listPage 只支持患者/状态过滤，回报文里的 billId 对得上就取）。 */
    private long findInsuranceSettlement(RoleSession insurance, long patientId, long billId) {
        if (insurance == null) {
            return 0;
        }
        CallResult page = http.get("/charge/settlement/listPage?patientId=" + patientId
                + "&pageNum=1&pageSize=20", insurance.token());
        if (page.bizCode() != 200) {
            return 0;
        }
        for (JsonNode n : page.data().path("records")) {
            if (n.path("billId").asLong(0) == billId) {
                return n.path("id").asLong(0);
            }
        }
        return 0;
    }

    // ── HIS 对账（只读）─────────────────────────────────────

    /**
     * 按 admissionId 回读 HIS 住院列表，判定当前在院状态。
     * 列表受科室数据范围约束，查不到时返回 NOT_FOUND，由状态机按连续失败次数兜底，不单次判死。
     */
    public HisState fetchHisState(WardContext ctx) {
        // 必须用该住院所在科室的护士：住院列表按「本科室」数据范围过滤，轮转取到的别科护士
        // 只会看到本科室的单子，回读永远是「未查到住院单」。
        RoleSession nurse = pool.wardNurseFor(ctx.deptId);
        if (nurse == null) {
            nurse = pool.one("nurse");
        }
        if (nurse == null) {
            return HisState.UNKNOWN;
        }
        CallResult r = http.get("/patient/inpatient/listPage?admitStatus=1&pageNum=1&pageSize=200", nurse.token());
        if (r.bizCode() != 200) {
            return HisState.UNKNOWN;
        }
        JsonNode records = r.data().path("records");
        if (records.isArray()) {
            for (JsonNode n : records) {
                if (n.path("admissionId").asLong() == ctx.admissionId) {
                    // 列表里的科室和上下文不一致（患者被转科了）：先把上下文跟到当前科室
                    long curDept = parseLong(n.path("deptId").asText("0"));
                    if (curDept > 0 && curDept != ctx.deptId) {
                        adoptDept(ctx, curDept,
                                parseLong(n.path("wardId").asText("0")), n.path("wardName").asText(ctx.wardName),
                                parseLong(n.path("bedId").asText("0")), n.path("bedNo").asText(ctx.bedNo),
                                n.path("deptName").asText(ctx.deptName));
                    }
                    int status = n.path("admitStatus").asInt(1);
                    return status == 0 ? HisState.DISCHARGED : HisState.IN_HOSPITAL;
                }
            }
        }
        // 原科室列表里没匹配到：先看是不是被转科了（HIS 按科室范围过滤，转入别科后在原科室就看不到了）。
        // 是转科就跟随到转入科室再查一次，别把转走的患者当成「失联」兜底收尾。
        if (followTransfer(ctx, nurse)) {
            RoleSession nowNurse = pool.wardNurseFor(ctx.deptId);
            if (nowNurse == null) {
                nowNurse = nurse;
            }
            CallResult again = http.get("/patient/inpatient/listPage?admitStatus=1&pageNum=1&pageSize=200", nowNurse.token());
            if (again.bizCode() == 200 && again.data().path("records").isArray()) {
                for (JsonNode n : again.data().path("records")) {
                    if (n.path("admissionId").asLong() == ctx.admissionId) {
                        return n.path("admitStatus").asInt(1) == 0 ? HisState.DISCHARGED : HisState.IN_HOSPITAL;
                    }
                }
            }
        }
        // 在院列表没匹配到：再按已出院口径查一次，区分「已出院」与「数据范围不可见/查无此单」。
        CallResult out = http.get("/patient/inpatient/listPage?admitStatus=0&pageNum=1&pageSize=200", nurse.token());
        if (out.bizCode() == 200 && out.data().path("records").isArray()) {
            for (JsonNode n : out.data().path("records")) {
                if (n.path("admissionId").asLong() == ctx.admissionId) {
                    return HisState.DISCHARGED;
                }
            }
        }
        return HisState.NOT_FOUND;
    }

    /**
     * 住院期间患者被转科：回读该住院单的转科记录，找到已接收（transferStatus=1）的转科单，
     * 把上下文跟到转入科室/病区/床位/主管医师。
     *
     * <p>不跟随的话，原科室护士的在院列表里再也没有这位患者：状态机连查几轮查不到，
     * 会把在院患者误判「失联」收尾，患者留在 HIS 里永远出不了院、床位也腾不出来。
     *
     * @return true 表示已把上下文更新到转入科室
     */
    private boolean followTransfer(WardContext ctx, RoleSession nurse) {
        CallResult t = http.get("/patient/inpatient/transferRecord/listByAdmission?admissionId="
                + ctx.admissionId, nurse.token());
        if (t.bizCode() != 200) {
            return false;
        }
        JsonNode data = t.data();
        JsonNode rows = data.isArray() ? data : data.path("records");
        if (!rows.isArray()) {
            return false;
        }
        // 只看已接收、且转入科室不是当前上下文的转科单；多段转科取单据 id 最大的（最新一条）
        long bestId = -1;
        JsonNode latest = null;
        for (JsonNode row : rows) {
            if (row.path("transferStatus").asInt(-1) != 1) {
                continue;
            }
            long toDeptId = parseLong(row.path("toDeptId").asText("0"));
            long tid = parseLong(row.path("id").asText("0"));
            if (toDeptId <= 0 || toDeptId == ctx.deptId) {
                continue;
            }
            if (tid > bestId) {
                bestId = tid;
                latest = row;
            }
        }
        if (latest == null) {
            return false;
        }
        adoptDept(ctx,
                parseLong(latest.path("toDeptId").asText("0")),
                parseLong(latest.path("toWardId").asText("0")), latest.path("toWardName").asText(ctx.wardName),
                parseLong(latest.path("toBedId").asText("0")), latest.path("toBedNo").asText(ctx.bedNo),
                latest.path("toDeptName").asText(ctx.deptName));
        return true;
    }

    /** 把住院上下文跟到患者当前科室：科室/病区/床位，以及转入科室的主管医师（和医师签名证书）。 */
    private void adoptDept(WardContext ctx, long deptId, long wardId, String wardName,
                           long bedId, String bedNo, String deptName) {
        if (deptId <= 0 || deptId == ctx.deptId) {
            return;
        }
        ctx.deptId = deptId;
        if (deptName != null && !deptName.isBlank()) {
            ctx.deptName = deptName;
        }
        if (wardId > 0) {
            ctx.wardId = wardId;
        }
        if (wardName != null && !wardName.isBlank()) {
            ctx.wardName = wardName;
        }
        if (bedId > 0) {
            ctx.bedId = bedId;
        }
        if (bedNo != null && !bedNo.isBlank()) {
            ctx.bedNo = bedNo;
        }
        ctx.note = "患者已转科至 " + ctx.deptName + "，住院上下文跟随 HIS 当前科室";
        // 主管医师换成转入科室的医师：后续医嘱开立、出院诊断要落在本科室医师名下
        RoleSession doctor = pool.loginDoctorForDept(deptId);
        if (doctor != null) {
            ctx.doctorId = doctor.employeeId();
            ctx.doctorName = doctor.realName();
            if (ctx.certReady && certSeeder != null) {
                RoleSession itadmin = pool.one("itadmin");
                if (itadmin != null) {
                    try {
                        ctx.certReady = certSeeder.ensureIssued(itadmin, doctor.employeeId(), doctor.realName(),
                                doctor.deptId(), "");
                    } catch (Exception e) {
                        log.debug("转科后新科室医师证书办理未就绪：{}", e.getMessage());
                    }
                }
            }
        }
        log.info("住院仿真跟随转科：admissionId={} → 科室 {}（{} 病区 {} 床）",
                ctx.admissionId, ctx.deptName, ctx.wardName, ctx.bedNo);
    }

    // ── 量表与项目 ──────────────────────────────────────────

    /**
     * 入院评估的动作时刻：入科接诊当班（计划入院后 20 分钟），但绝不写未来时间。
     *
     * <p>状态机是压缩推进（相邻阶段 2 分钟），真实调接口发生在入院后几分钟，
     * 时间戳跟动作走：计划时刻还没到就取当前时刻，别在库里躺一张「未来的评估单」。
     */
    private LocalDateTime admissionAssessAt(WardContext ctx) {
        LocalDateTime admitAt = ctx.admitAt();
        LocalDateTime planned = admitAt.plusMinutes(20);
        LocalDateTime now = LocalDateTime.now().withNano(0);
        LocalDateTime at = planned.isAfter(now) ? now : planned;
        // 后面还要按秒倒推开出前四张，起点不能早于入院本身（链路极快时兜住）
        LocalDateTime earliest = admitAt.plusSeconds(40);
        return at.isBefore(earliest) ? earliest : at;
    }

    private int assess(RoleSession nurse, WardContext ctx, int type, String label,
                       LocalDateTime at, ArrayNode items) {
        int total = 0;
        for (JsonNode n : items) {
            total += n.path("score").asInt(0);
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("admissionId", ctx.admissionId);
        body.put("assessType", type);
        body.put("totalScore", total);
        body.put("itemsJson", items.toString());
        body.put("assessTime", at.format(TS));
        body.put("remark", "仿真：入院护理评估");
        CallResult r = http.post("/patient/inpatient/nursing/assessment/save", nurse.token(), body.toString());
        return r.bizCode() == 200 ? 1 : 0;
    }

    private int temp(RoleSession nurse, WardContext ctx, LocalDateTime at, int shift,
                     double temp, int pulse, int resp, int sbp, int dbp, int spo2) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("admissionId", ctx.admissionId);
        body.put("nursingType", 1);
        body.put("measureTime", at.format(ISO));
        body.put("shift", shift);
        body.put("temperature", BigDecimal.valueOf(temp));
        body.put("pulse", pulse);
        body.put("respiration", resp);
        body.put("systolicPressure", sbp);
        body.put("diastolicPressure", dbp);
        body.put("spo2", spo2);
        body.put("remark", "仿真：三测单");
        CallResult r = http.post("/patient/inpatient/nursing/save", nurse.token(), body.toString());
        return r.bizCode() == 200 ? 1 : 0;
    }

    private int note(RoleSession nurse, WardContext ctx, LocalDateTime at, int shift, String content) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("admissionId", ctx.admissionId);
        body.put("nursingType", 2);
        body.put("measureTime", at.format(ISO));
        body.put("shift", shift);
        body.put("nursingContent", content);
        body.put("remark", "仿真：护理记录单");
        CallResult r = http.post("/patient/inpatient/nursing/save", nurse.token(), body.toString());
        return r.bizCode() == 200 ? 1 : 0;
    }

    // ── 选床 / 待校对队列 ────────────────────────────────────

    /** 入院目标：有空床、本科室有医生在岗、有护理会话能办入院的病区。 */
    private record AdmitTarget(JsonNode ward, RoleSession doctor, RoleSession nurse) {
    }

    /**
     * 选病区 + 定本科室医护。按空床数加权随机，不再固定挑列表第一个有空床的病区——
     * 那个位置常年是新生儿科一病区，成年人全被塞进去，诊断只能跟着写成新生儿黄疸。
     */
    private AdmitTarget admitTarget() {
        RoleSession viewer = pool.one("doctor");
        if (viewer == null) {
            viewer = pool.one("respdoc");
        }
        if (viewer == null) {
            return null;
        }
        CallResult r = http.get("/patient/inpatient/ward/list", viewer.token());
        if (r.bizCode() != 200 || !r.data().isArray()) {
            return null;
        }
        List<JsonNode> wards = new java.util.ArrayList<>();
        r.data().forEach(wards::add);
        // 撞到没医生/没护士的科室就换下一个，最多试完手里的病区
        for (int i = 0; i < 20 && !wards.isEmpty(); i++) {
            JsonNode ward = WardPicker.pick(wards, 0);
            if (ward == null) {
                break;
            }
            wards.remove(ward);
            long deptId = ward.path("deptId").asLong();
            RoleSession doctor = pool.loginDoctorForDept(deptId);
            if (doctor == null) {
                continue;
            }
            RoleSession nurse = pool.wardNurseFor(deptId);
            if (nurse == null) {
                continue;
            }
            return new AdmitTarget(ward, doctor, nurse);
        }
        return null;
    }

    private JsonNode freeBedIn(RoleSession doctor, long wardId) {
        CallResult beds = http.get("/patient/inpatient/bed/list?wardId=" + wardId
                + "&bedStatus=" + BED_FREE, doctor.token());
        if (beds.bizCode() != 200) {
            return null;
        }
        for (JsonNode b : beds.data()) {
            if (b.path("bedStatus").asInt(0) == BED_FREE) {
                return b;
            }
        }
        return null;
    }

    private List<Long> pendingVerifyOrderIds(RoleSession nurse, long admissionId) {
        List<Long> ids = new ArrayList<>();
        CallResult r = http.get("/patient/inpatient/order/listPage?admissionId=" + admissionId
                + "&pendingVerifyOnly=1&pageNum=1&pageSize=50", nurse.token());
        if (r.bizCode() != 200) {
            return ids;
        }
        for (JsonNode n : r.data().path("records")) {
            long id = parseLong(n.path("id").asText("0"));
            if (id > 0) {
                ids.add(id);
            }
        }
        return ids;
    }

    private RoleSession doctorOf(WardContext ctx) {
        if (ctx.doctorId > 0) {
            RoleSession d = pool.doctorByEmployeeId(ctx.doctorId);
            if (d != null) {
                return d;
            }
        }
        RoleSession d = pool.one("doctor");
        return d != null ? d : pool.one("respdoc");
    }

    // ── 量表项 ──────────────────────────────────────────────

    private ArrayNode bradenItems(int sensory, int moisture, int activity, int mobility,
                                  int nutrition, int friction) {
        ArrayNode a = http.mapper().createArrayNode();
        a.add(scoreItem("sensory", "感知能力", sensory));
        a.add(scoreItem("moisture", "潮湿程度", moisture));
        a.add(scoreItem("activity", "活动能力", activity));
        a.add(scoreItem("mobility", "移动能力", mobility));
        a.add(scoreItem("nutrition", "营养摄取", nutrition));
        a.add(scoreItem("friction", "摩擦力/剪切力", friction));
        return a;
    }

    private ArrayNode morseItems(int history, int secondary, int aid, int gait, int mental, int iv) {
        ArrayNode a = http.mapper().createArrayNode();
        a.add(scoreItem("fallHistory", "近三个月跌倒史", history));
        a.add(scoreItem("secondary", "多诊断", secondary));
        a.add(scoreItem("walkAid", "使用行走辅助用具", aid));
        a.add(scoreItem("gait", "步态", gait));
        a.add(scoreItem("mental", "认知状态", mental));
        a.add(scoreItem("iv", "静脉输液/留置管路", iv));
        return a;
    }

    private ArrayNode nrsItems(int score) {
        ArrayNode a = http.mapper().createArrayNode();
        a.add(scoreItem("nrs", "疼痛数字评分（0~10）", score));
        ObjectNode site = http.mapper().createObjectNode();
        site.put("key", "site");
        site.put("label", "疼痛部位");
        site.put("value", "右下胸");
        a.add(site);
        return a;
    }

    private ArrayNode capriniItems(int age, int surgery, int bedrest, int copd, int central) {
        ArrayNode a = http.mapper().createArrayNode();
        a.add(scoreItem("age", "年龄 41~60 岁", age));
        a.add(scoreItem("surgery", "计划小手术", surgery));
        a.add(scoreItem("bedrest", "卧床 >72 小时", bedrest));
        a.add(scoreItem("copd", "慢性阻塞性肺疾病", copd));
        a.add(scoreItem("central", "中心静脉通路", central));
        return a;
    }

    private ArrayNode tubeItems(int score) {
        ArrayNode a = http.mapper().createArrayNode();
        a.add(scoreItem("peripheralIv", "外周静脉留置针", score));
        ObjectNode list = http.mapper().createObjectNode();
        list.put("key", "tubes");
        list.put("label", "留置管路清单");
        list.put("value", "右手背外周静脉留置针 22G");
        a.add(list);
        return a;
    }

    private ObjectNode scoreItem(String key, String label, int score) {
        ObjectNode n = http.mapper().createObjectNode();
        n.put("key", key);
        n.put("label", label);
        n.put("value", score + " 分");
        n.put("score", score);
        return n;
    }

    private ObjectNode item(int orderClass, String code, String name, String unit,
                            int quantity, String price, String frequency, String route) {
        ObjectNode n = http.mapper().createObjectNode();
        n.put("orderClass", orderClass);
        n.put("itemCode", code);
        n.put("itemName", name);
        n.put("unit", unit);
        n.put("quantity", quantity);
        n.put("price", new BigDecimal(price));
        n.put("frequency", frequency);
        n.put("route", route);
        return n;
    }

    // ── 小工具 ──────────────────────────────────────────────

    /**
     * 按诊断挑一条膳食医嘱：{医嘱项编码, 医嘱项名称}。
     *
     * <p>名称要能被 HIS 的 {@code NutritionRules.guessDietCode} 认出来（按名称关键字识别饮食类型），
     * 否则派生出来的方案会落到「待指定饮食」，营养科收不了单——所以这里只用能识别的标准叫法。
     */
    private static String[] dietOrderOf(String diagnosis) {
        String dx = diagnosis == null ? "" : diagnosis;
        if (dx.contains("糖尿") || dx.contains("血糖")) {
            return new String[]{"DIET-DM", "糖尿病饮食"};
        }
        if (dx.contains("肾") || dx.contains("尿毒症")) {
            return new String[]{"DIET-KID", "肾病低蛋白饮食"};
        }
        if (dx.contains("痛风") || dx.contains("尿酸")) {
            return new String[]{"DIET-GOUT", "痛风饮食"};
        }
        if (dx.contains("胃") || dx.contains("食管") || dx.contains("胰腺")) {
            return new String[]{"DIET-SFT", "软食"};
        }
        if (dx.contains("心") || dx.contains("冠") || dx.contains("高血压")) {
            return new String[]{"DIET-LS", "低盐低脂饮食"};
        }
        return new String[]{"DIET-NM", "普通饮食"};
    }

    private static int shiftOf(LocalDateTime at) {
        int hour = at.getHour();
        if (hour >= 8 && hour < 16) {
            return 1;
        }
        return hour >= 16 ? 2 : 3;
    }

    private static LocalDateTime parseTs(String v) {
        try {
            return v == null || v.isBlank() ? null : LocalDateTime.parse(v, TS);
        } catch (Exception e) {
            return null;
        }
    }

    private static long parseLong(String v) {
        try {
            return Long.parseLong(v);
        } catch (Exception e) {
            return 0;
        }
    }
}
