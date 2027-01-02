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

    /** 护理文书失败日志限流时间戳（毫秒），避免几百个患者同时失败把日志刷爆。 */
    private static final java.util.concurrent.atomic.AtomicLong NURSING_FAIL_LOG_AT = new java.util.concurrent.atomic.AtomicLong(0);

    /** 阶段常量：与留痕实例 stage 字段一致，按住院先后顺序排列。 */
    public static final String STAGE_ADMITTED = "ADMITTED";
    public static final String STAGE_ORDER_WRITTEN = "ORDER_WRITTEN";
    public static final String STAGE_ORDER_VERIFIED = "ORDER_VERIFIED";
    public static final String STAGE_ASSESSED = "ASSESSED";
    public static final String STAGE_NURSING_RECORDED = "NURSING_RECORDED";
    public static final String STAGE_ORDERS_EXECUTED = "ORDERS_EXECUTED";
    public static final String STAGE_BILLED = "BILLED";
    /** 出院预审/出院评估/出院记录已签，等到计划出院时刻办理出院。 */
    public static final String STAGE_DISCHARGE_READY = "DISCHARGE_READY";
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
    /**
     * 单病区床位占用上限（0~1）：占用到这个比例的病区不再新收。
     * 由巡检入口每轮下发，改配置不用重启。
     */
    private volatile double wardOccupancyCeiling = 0.8;

    /**
     * 单病区目标占用下限（0~1）：占用低于这个比例算欠收病区，新收优先补这些病区。
     * 同样由巡检入口每轮下发。
     */
    private volatile double wardOccupancyTarget = 0.7;

    public InpatientWardActor(JsonHttp http, RolePool pool, CertSeeder certSeeder,
                              String signPin, MssInsuranceClient insurance, BizSimProperties props) {
        this.http = http;
        this.pool = pool;
        this.certSeeder = certSeeder;
        this.signPin = com.cs.simlab.biz.config.SimSignPin.of(signPin);
        this.insurance = insurance;
        this.qrPayer = new ChaipayPayer(props, http, null);
    }

    /** 下发单病区占床上限：0.8 表示病区占用到 80% 就不再往这个病区收人。 */
    public void setWardOccupancyCeiling(double ceiling) {
        if (ceiling > 0 && ceiling <= 1) {
            this.wardOccupancyCeiling = ceiling;
        }
    }

    /** 下发单病区目标占用下限：低于该比例的病区优先补人，补齐到「目标线~上限」区间。 */
    public void setWardOccupancyTarget(double target) {
        if (target > 0 && target <= 1) {
            this.wardOccupancyTarget = target;
        }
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
        /** 计划住院日（天）：按收治科室标准住院日/临床路径日数随机抽样，见 {@link WardStayPlan}。 */
        public int plannedLosDays;
        /** 计划出院时刻（TS，落在 08:00~11:30 / 14:00~16:30 出院窗口内）。 */
        public String plannedDischargeAt = "";
        /** 出院预审（评估已签）与出院记录已保存并签名：到此只差到点结算办理出院。 */
        public boolean dischargeDocsReady;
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
        /** 连续阶段推进失败次数，用于失败冷却。对账成功不能清它，否则冷却永远不触发、同一句报错每轮刷一遍。 */
        public int failStreak;
        /** 连续回读 HIS 查无此住院单的轮次（对账失联专用，达阈值兜底收尾），与推进失败分开记账。 */
        public int notFoundStreak;
        public String note = "";

        public LocalDateTime admitAt() {
            return parseTs(admitTime);
        }

        public LocalDateTime lastStage() {
            return parseTs(lastStageAt);
        }

        /** 计划出院时刻；老上下文没有这个字段时返回 null，由状态机退回旧的固定时长口径。 */
        public LocalDateTime plannedDischargeTime() {
            return parseTs(plannedDischargeAt);
        }

        /** 已住院天数（按日历日：入院当天算第 1 天）。 */
        public int stayDays() {
            LocalDateTime at = admitAt();
            if (at == null) {
                return 1;
            }
            long d = ChronoUnit.DAYS.between(at.toLocalDate(), LocalDate.now()) + 1;
            return (int) Math.max(1, d);
        }

        /**
         * 本次住院主诊断（名称 + 编码成对）。
         *
         * <p>存量的入院单常是「有名称、没编码」：名称必须沿用 HIS 上的原值，编码留空由调用方按名称
         * 反查 ICD-10 字典——绝不能按科室随机换一个病种码，否则「腰椎间盘突出症」配上一串肺炎编码，
         * DRG 入组与病案质控当场穿帮。
         */
        public WardDiagnosis.Case resolvedDiagnosis() {
            if (diagnosisName != null && !diagnosisName.isBlank()) {
                return new WardDiagnosis.Case(diagnosisName,
                        diagnosisCode == null ? "" : diagnosisCode, 0, 120 * 365, 0);
            }
            return WardDiagnosis.pick(deptName, wardName, ageDays < 0 ? 30 * 365 : ageDays, gender);
        }

        /** 主诊断编码；有名称无编码时返回空串（交给按名称反查字典，不在这里编一个别的病种码）。 */
        public String diagnosisIcd() {
            return resolvedDiagnosis().icd();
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

        /**
         * 数据缺口导致本阶段无法继续（如主诊断只有名称、字典也查不到码）：由状态机收尾挂起，
         * 不再每轮重试。{@code extra.blocked=true} 是调用方唯一判据，不按报错文案识别。
         */
        public static StageResult blocked(String stage, String message, CallResult r) {
            return new StageResult(false, false, stage, message,
                    r == null ? null : r.httpStatus(), r == null ? null : r.bizCode(),
                    r == null ? 0L : r.elapsedMs(), Map.of("blocked", Boolean.TRUE));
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

        // 住院日按科室标准日随机抽，入院时间按计划住院日回填到过去：
        // 在院患者因此错峰分布在最近 1~45 天，而不是全部「今天刚入院」。
        int losDays = WardStayPlan.plannedLosDays(wardDeptName, 0);
        LocalDateTime admitAt = WardStayPlan.backdatedAdmitAt(LocalDateTime.now(), losDays);
        LocalDateTime planDischargeAt = WardStayPlan.plannedDischargeAt(admitAt, losDays);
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
        ctx.plannedLosDays = losDays;
        ctx.plannedDischargeAt = planDischargeAt.format(TS);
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
        log.info("仿真新收住院：{} 床位 {} admissionId={} 入院 {} 计划住院 {} 天 计划出院 {}",
                ctx.patientName, ctx.bedNo, ctx.admissionId, ctx.admitTime, ctx.plannedLosDays, ctx.plannedDischargeAt);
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
        // 入院当口就把首页主诊断编上码：出院预审按编码查病种标准，只有名称没编码一律驳回，
        // 拖到出院前 12 小时才补，缺码账会随新入院一直涨，出院也容易卡在最后一步。
        // 这里只补不改：补不动（名称在字典查不到码）不拦开医嘱，出院前那趟还会再试一次。
        WardCaseCoding.MainDiagState diagState = WardCaseCoding.fixMainDiagnosis(
                http, doctor, ctx.admissionId, ctx.diagnosisCode, ctx.resolvedDiagnosis().name());
        if (diagState == WardCaseCoding.MainDiagState.MISSING) {
            log.info("[case-coding] 入院主诊断补码失败，待临床明确 admissionId={} 诊断={}",
                    ctx.admissionId, ctx.resolvedDiagnosis().name());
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
        // 入径成功：按路径标准日数重定计划住院日与出院时刻（保留原出院窗口时刻，只换日期）
        if (pathway != null && pathway.totalDays >= 2) {
            int los = WardStayPlan.plannedLosDays(ctx.deptName, pathway.totalDays);
            ctx.plannedLosDays = los;
            ctx.plannedDischargeAt = WardStayPlan.plannedDischargeAt(
                    admitAt, los, ctx.plannedDischargeTime()).format(TS);
        }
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
        // 病区经办护士按本科室取：随机取到的别科护士进不了本科病区的护理接口，
        // 池里没有本科室护理会话时 wardNurseFor 会按 nurse-roster / 人员目录补登一个
        RoleSession nurse = pool.wardNurseFor(ctx.deptId);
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
        // 病区经办护士按本科室取：随机取到的别科护士进不了本科病区的护理接口，
        // 池里没有本科室护理会话时 wardNurseFor 会按 nurse-roster / 人员目录补登一个
        RoleSession nurse = pool.wardNurseFor(ctx.deptId);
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

    /**
     * 入院护理评估补录：HIS 在院、但入院评估一张都没有的患者（历史存量、进程重启后被纳管的），
     * 按入院时刻补录五类量表。HIS 里已有任意一张量表的不重复补，避免把复评刷成造数。
     */
    public StageResult backfillAdmissionAssessments(WardContext ctx) {
        RoleSession reader = pool.one("admin");
        if (reader == null) {
            reader = pool.one("cashier");
        }
        if (reader == null) {
            return StageResult.fail(STAGE_ASSESSED, "缺全院只读岗位，无法确认评估现状", null);
        }
        CallResult latest = http.get("/patient/inpatient/nursing/assessment/latestByType?admissionId="
                + ctx.admissionId, reader.token());
        if (latest.bizCode() != 200) {
            // 读不到现状就不写：宁可不补，也不能把已有评估重刷一遍
            return StageResult.fail(STAGE_ASSESSED, "回读护理评估失败：" + latest.message(), null);
        }
        if (latest.data().isArray() && !latest.data().isEmpty()) {
            return StageResult.pass(STAGE_ASSESSED, "HIS 已有入院评估，无需补录", null);
        }
        return assess(ctx);
    }

    /** 首班护理文书：入院即时三测 + 白班护理记录。后续时点由在院巡视阶段补。 */    public StageResult nursingFirstShift(WardContext ctx) {
        // 病区经办护士按本科室取：随机取到的别科护士进不了本科病区的护理接口，
        // 池里没有本科室护理会话时 wardNurseFor 会按 nurse-roster / 人员目录补登一个
        RoleSession nurse = pool.wardNurseFor(ctx.deptId);
        if (nurse == null) {
            return StageResult.fail(STAGE_NURSING_RECORDED, "找不到护士岗位", null);
        }
        LocalDateTime admitAt = ctx.admitAt();
        int ok = 0;
        List<String> errs = new ArrayList<>();
        LocalDateTime p1 = admitAt.plusMinutes(60);
        ok += temp(nurse, ctx, p1, shiftOf(p1), 37.2, 88, 19, 122, 78, 97, errs);
        LocalDateTime n1 = admitAt.plusHours(2);
        ok += note(nurse, ctx, n1, shiftOf(n1),
                "入院介绍：病房环境、探视与陪护制度、呼叫器使用；跌倒/压疮防范宣教，患者及家属表示知晓。"
                        + "协助更换病员服，测身高体重，建立静脉通路（右手背，留置针 22G），输液通畅。", errs);
        ctx.recordCount = ok;
        if (ok <= 0) {
            return StageResult.fail(STAGE_NURSING_RECORDED, "首班护理文书全部失败：" + String.join("；", errs), null);
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("recordCount", ok);
        return StageResult.pass(STAGE_NURSING_RECORDED, "首班三测与护理记录完成", extra);
    }

    /** 在院巡视：补下一批三测/护理记录（白班午后、小夜、大夜按入院时长轮次补）。 */
    public StageResult nursingRound(WardContext ctx, String currentStage, int roundIndex) {
        // 病区经办护士按本科室取：随机取到的别科护士进不了本科病区的护理接口，
        // 池里没有本科室护理会话时 wardNurseFor 会按 nurse-roster / 人员目录补登一个
        RoleSession nurse = pool.wardNurseFor(ctx.deptId);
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
        List<String> errs = new ArrayList<>();
        int ok = temp(nurse, ctx, at, shiftOf(at), 37.6 + roundIndex * 0.1, 90 + roundIndex * 2,
                19, 118 + roundIndex * 2, 77, 97, errs);
        if (roundIndex >= 1) {
            String content = roundIndex == 1
                    ? "小夜班交接：患者体温 37.9℃，诉轻度乏力，无胸闷气促；输液已结束，穿刺点无红肿渗液。夜间巡视 q2h，协助翻身，骶尾部皮肤完整。"
                    : "大夜班：夜间体温峰值 38.1℃，予温水擦浴后复测 37.5℃；饮水量约 800ml，尿量 900ml。晨间采血（血常规）已完成，标本已送检；床单元整洁，患者睡眠可。";
            ok += note(nurse, ctx, at.plusHours(1), shiftOf(at), content, errs);
        }
        ctx.recordCount += ok;
        if (ok <= 0) {
            return StageResult.fail(currentStage, "巡视文书全部失败：" + String.join("；", errs), null);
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
        // 病区经办护士按本科室取：随机取到的别科护士进不了本科病区的护理接口，
        // 池里没有本科室护理会话时 wardNurseFor 会按 nurse-roster / 人员目录补登一个
        RoleSession nurse = pool.wardNurseFor(ctx.deptId);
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
        // 执行时刻跟入院时间走：历史回填入院的患者，入院当日医嘱的执行时间落在入院后 50 分钟；
        // 刚入院的患者不晚于「当前时间 - 10 分钟」（与真账「医当下执行、当下计费」一致）。
        LocalDateTime execAt = ctx.admitAt().plusMinutes(50);
        LocalDateTime execCap = LocalDateTime.now().minusMinutes(10).withNano(0);
        if (execAt.isAfter(execCap)) {
            execAt = execCap;
        }
        ObjectNode body = http.mapper().createObjectNode();
        ArrayNode arr = body.putArray("execIds");
        execIds.forEach(arr::add);
        body.put("execStatus", 2);
        body.put("execTime", execAt.format(ISO));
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
     * 出院前文书链（临床路径走到出院节点前 12 小时做）：
     * <ol>
     *   <li>出院预审：调 HIS 的评估草稿接口，由 HIS 按诊断标准项逐条判定达标情况；</li>
     *   <li>出院评估：医生确认人工项并签名（必需项有未达标就不签、不出院，把卡点原样返回）；</li>
     *   <li>出院记录（病案文书 type=7）：保存并走提交软签。</li>
     * </ol>
     * 三步都过置 {@code ctx.dischargeDocsReady=true}，此后只等计划出院时刻到点结算。
     */
    public StageResult prepareDischargeDocs(WardContext ctx) {
        RoleSession doctor = doctorOf(ctx);
        // 病区经办护士按本科室取：随机取到的别科护士进不了本科病区的护理接口，
        // 池里没有本科室护理会话时 wardNurseFor 会按 nurse-roster / 人员目录补登一个
        RoleSession nurse = pool.wardNurseFor(ctx.deptId);
        if (doctor == null) {
            return StageResult.fail(STAGE_DISCHARGE_READY, "找不到主管医生岗位", null);
        }
        LocalDateTime now = LocalDateTime.now().withNano(0);
        int stayDays = ctx.stayDays();
        // 名称与编码成对取一次：存量「有名称没编码」的病例由 fixMainDiagnosis 按名称反查字典补码，
        // 不能分别各取一次（病区诊断表是随机抽样的，两次取会得到两个不同病种）
        WardDiagnosis.Case dx = ctx.resolvedDiagnosis();
        String diagnosisName = dx.name();

        // ① 出院预审：HIS 按标准项逐条判定（草稿不入库，只做预判）
        //    被拒先自己体检并补数据再预审：预审按主诊断编码查病种标准，编码缺失时 HIS 一律驳回，
        //    所以判据是「首页主诊断有没有编码」，不看报错文案（文案随版本改，仿真不能被它牵着走）。
        //    恢复期缺三测就补正常体温；补不动的把 HIS 的原话原样返回，不在仿真侧硬放行。
        CallResult draft = fetchDraft(ctx, doctor);
        if (draft.bizCode() != 200) {
            WardCaseCoding.MainDiagState st = WardCaseCoding.fixMainDiagnosis(
                    http, doctor, ctx.admissionId, dx.icd(), diagnosisName);
            if (st == WardCaseCoding.MainDiagState.OK) {
                draft = fetchDraft(ctx, doctor);
            } else if (st == WardCaseCoding.MainDiagState.MISSING) {
                // 补不动只剩一种情形：诊断本身不具体（急诊待查/急腹症/多发伤待排这类）。
                // 真实临床也得先确诊才能出院，仿真更不能用假编码硬放行——挂起等人工明确诊断。
                return StageResult.blocked(STAGE_DISCHARGE_READY,
                        "主诊断缺编码且按名称补不到，需明确诊断后再出院：" + draft.message(), draft);
            }
            // UNKNOWN（首页读不到：HIS 不可达/无权限）按普通失败留痕，下一轮再试，不能据此挂起
        }
        if (draft.bizCode() != 200) {
            return StageResult.fail(STAGE_DISCHARGE_READY, "出院预审失败：" + draft.message(), draft);
        }
        Confirm confirm = confirmOf(draft.data());
        if (!confirm.unmet().isEmpty() && writeRecoveryVitals(ctx, nurse, draft.data())) {
            draft = fetchDraft(ctx, doctor);
            if (draft.bizCode() == 200) {
                confirm = confirmOf(draft.data());
            }
        }
        if (!confirm.unmet().isEmpty()) {
            return StageResult.fail(STAGE_DISCHARGE_READY,
                    "出院预审未通过，HIS 不放行：" + String.join("、", confirm.unmet()), null);
        }
        ArrayNode confirmed = confirm.items();
        int metCount = confirm.metCount();

        // ② 出院评估：医生签名（HIS 要求签名串与登录医师姓名一致，且只有主管医生能签）
        ObjectNode save = http.mapper().createObjectNode();
        save.put("admissionId", ctx.admissionId);
        save.put("assessTime", now.format(TS));
        save.put("conclusion", 1);
        save.put("conclusionNote", "住院 " + stayDays + " 天，症状缓解、生命体征平稳，符合出院标准");
        save.put("itemsJson", confirmed.toString());
        save.put("signature", doctor.realName());
        CallResult sign = http.post("/patient/inpatient/discharge/assessment/save", doctor.token(), save.toString());
        if (sign.bizCode() != 200 && String.valueOf(sign.message()).contains("主管医生或科主任")) {
            // 上下文医师不是 HIS 认的主管（急诊转入、中途变更过主管医师）时改由本科室科主任代签：
            // HIS 侧 roleCode=10037 本身就有代签权，签名串换成科主任本人姓名再提交一次
            RoleSession chief = pool.chiefFor(ctx.deptId);
            if (chief != null && chief.employeeId() != doctor.employeeId()) {
                save.put("signature", chief.realName());
                sign = http.post("/patient/inpatient/discharge/assessment/save", chief.token(), save.toString());
                if (sign.bizCode() == 200) {
                    doctor = chief;
                }
            }
        }
        if (sign.bizCode() != 200) {
            return StageResult.fail(STAGE_DISCHARGE_READY, "出院评估签署失败：" + sign.message(), sign);
        }

        // ③ 出院记录（病历文书 type=7）：已有已签名的就跳过保存，没有就保存 + 提交软签
        long recordId = 0;
        CallResult list = http.get("/patient/inpatient/record/listPage?admissionId=" + ctx.admissionId
                + "&recordType=7&pageNum=1&pageSize=10", doctor.token());
        if (list.bizCode() == 200) {
            for (JsonNode n : list.data().path("records")) {
                if (n.path("recordType").asInt(0) == 7) {
                    recordId = n.path("id").asLong(0);
                    if (n.path("signStatus").asInt(0) == 1) {
                        ctx.dischargeDocsReady = true;
                        return StageResult.pass(STAGE_DISCHARGE_READY,
                                "出院预审通过（达标 " + metCount + "/" + confirmed.size() + " 项），出院评估已签，出院记录已签",
                                Map.of("assessmentId", sign.data().asText(""), "recordId", recordId));
                    }
                }
            }
        }
        if (recordId <= 0) {
            ObjectNode rec = http.mapper().createObjectNode();
            rec.put("admissionId", ctx.admissionId);
            rec.put("recordType", 7);
            rec.put("recordTitle", "出院记录");
            // HIS InpatientRecordUpsertDTO.recordTime 未标 @JsonFormat，只认 ISO 的 T 分隔；
            // 传空格格式会被 GlobalExceptionHandler 兜成「请求体格式不正确，无法解析」
            rec.put("recordTime", now.format(ISO));
            rec.put("chiefComplaint", diagnosisName + "相关症状入院");
            rec.put("presentIllness", "患者因" + diagnosisName + "入院，入院后完善相关检查，予对症支持治疗。");
            rec.put("pastHistory", "既往体健，否认高血压、糖尿病等慢性病史");
            rec.put("allergyHistory", "否认药物及食物过敏史");
            rec.put("diagnosisName", WardDiagnosis.dischargeName(diagnosisName));
            rec.put("diagnosisCode", dx.icd());
            rec.put("courseNote", "住院 " + stayDays + " 天，予抗感染及对症支持治疗，症状好转，体温正常，复查指标改善，符合出院标准。");
            rec.put("treatmentPlan", "出院医嘱：注意休息，清淡饮食；按时服药；不适随诊，1 周后门诊复查。");
            rec.put("remark", "仿真：按临床路径出院前书写");
            CallResult rs = http.post("/patient/inpatient/record/save", doctor.token(), rec.toString());
            if (rs.bizCode() != 200) {
                return StageResult.fail(STAGE_DISCHARGE_READY, "出院记录保存失败：" + rs.message(), rs);
            }
            recordId = rs.data().path("id").asLong(0);
        }

        ObjectNode submit = http.mapper().createObjectNode();
        ArrayNode ids = submit.putArray("ids");
        ids.add(recordId);
        submit.put("pin", signPin);
        submit.put("remark", "出院记录：主管医师签名");
        CallResult sub = http.post("/patient/inpatient/record/submit", doctor.token(), submit.toString());
        if (sub.httpStatus() == 409 && sub.bizCode() != 200) {
            // 质控否决项：仿真按临床规则仍提交（留痕由 HIS 记）
            submit.put("forceSubmit", true);
            sub = http.post("/patient/inpatient/record/submit", doctor.token(), submit.toString());
        }
        if (sub.bizCode() != 200) {
            return StageResult.fail(STAGE_DISCHARGE_READY, "出院记录签名失败：" + sub.message(), sub);
        }
        ctx.dischargeDocsReady = true;
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("assessmentId", sign.data().asText(""));
        extra.put("recordId", recordId);
        extra.put("metCount", metCount);
        extra.put("itemCount", confirmed.size());
        return StageResult.pass(STAGE_DISCHARGE_READY,
                "出院预审通过（达标 " + metCount + "/" + confirmed.size() + " 项），出院评估已签，出院记录已签", extra);
    }

    private CallResult fetchDraft(WardContext ctx, RoleSession doctor) {
        return http.post("/patient/inpatient/discharge/assessment/draft?admissionId=" + ctx.admissionId,
                doctor.token(), "{}");
    }

    /** 出院预审结果：医生确认后的逐项 JSON + 未通过的必需项（空 = 可以签）。 */
    private record Confirm(ArrayNode items, List<String> unmet, int metCount) {
    }

    /**
     * 把 HIS 的预审结果变成「医生已确认」的逐项 JSON。
     *
     * <p>人工项（met=null）按临床确认置达标并留痕；系统判定的未达标项一律不篡改 ——
     * 那是 HIS 按体温/疗程/给药途径算出来的真实结论，改它等于伪造临床记录。
     */
    private Confirm confirmOf(JsonNode data) {
        ArrayNode items = http.mapper().createArrayNode();
        List<String> unmet = new ArrayList<>();
        int metCount = 0;
        for (JsonNode it : data.path("items")) {
            ObjectNode copy = it.deepCopy();
            if (!copy.has("met") || copy.path("met").isNull()) {
                copy.put("met", true);
                copy.put("evidence", copy.path("evidence").asText("") + "；医生临床确认");
            }
            if (copy.path("met").asBoolean(false)) {
                metCount++;
            }
            if (copy.path("isRequired").asInt(0) == 1 && !copy.path("met").asBoolean(false)) {
                unmet.add(copy.path("name").asText(""));
            }
            items.add(copy);
        }
        return new Confirm(items, unmet, metCount);
    }

    /**
     * 恢复期三测补齐：出院标准里「体温连续 N 天正常」是系统判定项，入院当天的发热记录会让它永远不达标，
     * 而真实病程是病情好转后体温回落 —— 这里按标准项的 days 补最近 N 天的正常体温，只补「当天没有正常记录
     * 且当天没发热」的日子，发热的日子留着不动（改了就是编造体温）。
     *
     * <p>只在全部卡点都是体温项时才补：还有别的未达标项时，补体温也签不了，别白写文书。
     *
     * @return true = 至少补了一条，值得再预审一次
     */
    private boolean writeRecoveryVitals(WardContext ctx, RoleSession nurse, JsonNode draft) {
        if (nurse == null || draft == null) {
            return false;
        }
        int days = 0;
        for (JsonNode it : draft.path("items")) {
            boolean required = it.path("isRequired").asInt(0) == 1;
            boolean met = it.path("met").isBoolean() && it.path("met").asBoolean();
            if (!required || met) {
                continue;
            }
            String itemName = it.path("name").asText("");
            // 三测单上能落的值只有体温/脉搏/呼吸/血压/血氧：这几项缺记录靠补三测就能达标。
            // NIHSS、疼痛评分、停氧疗这类要临床判断的项补不了文书，直接交回上层按「延后观察」处理。
            if (!itemName.contains("体温") && !itemName.contains("生命体征") && !itemName.contains("血氧")) {
                return false;
            }
            days = Math.max(days, thresholdDays(it.path("threshold")));
        }
        if (days <= 0) {
            return false;
        }

        LocalDate today = LocalDate.now();
        LocalDateTime admitAt = ctx.admitAt();
        LocalDate admitDay = admitAt == null ? today : admitAt.toLocalDate();
        LocalDate begin = today.minusDays(days - 1);
        CallResult sheet = http.get("/patient/inpatient/nursing/tempSheet?admissionId=" + ctx.admissionId
                + "&beginDate=" + begin.format(DATE) + "&endDate=" + today.format(DATE), nurse.token());
        if (sheet.bizCode() != 200) {
            return false;
        }
        Map<String, double[]> byDay = new LinkedHashMap<>();   // 日期 → [最高体温, 最低体温]
        for (JsonNode p : sheet.data().path("points")) {
            if (!p.path("temperature").isNumber()) {
                continue;
            }
            double t = p.path("temperature").asDouble();
            double[] agg = byDay.computeIfAbsent(p.path("measureDate").asText(""),
                    k -> new double[]{Double.MIN_VALUE, Double.MAX_VALUE});
            agg[0] = Math.max(agg[0], t);
            agg[1] = Math.min(agg[1], t);
        }

        int wrote = 0;
        for (int i = days - 1; i >= 0; i--) {
            LocalDate day = today.minusDays(i);
            if (day.isBefore(admitDay)) {
                continue;
            }
            double[] agg = byDay.get(day.format(DATE));
            if (agg != null) {
                // 已有正常体温不用重写；最高体温超 37.3 说明这天确实发过烧，不能编造正常记录
                boolean hasNormal = agg[1] >= 36.0 && agg[1] <= 37.3;
                boolean hadFever = agg[0] > 37.3;
                if (hasNormal || hadFever) {
                    continue;
                }
            }
            for (int hour : new int[]{8, 16}) {
                LocalDateTime at = day.atTime(hour, 0);
                if (at.isAfter(LocalDateTime.now())) {
                    continue;
                }
                wrote += temp(nurse, ctx, at, shiftOf(at), 36.4 + (i % 3) * 0.1, 78, 18, 118, 76, 98, new ArrayList<>());
            }
        }
        ctx.recordCount += wrote;
        return wrote > 0;
    }

    /** 标准项 threshold_json 里的天数（体温类 days / 疗程类 days），取不到按 0 处理。 */
    private int thresholdDays(JsonNode threshold) {
        if (threshold == null || threshold.isMissingNode() || threshold.isNull()) {
            return 0;
        }
        JsonNode node = threshold;
        if (threshold.isTextual()) {
            try {
                node = http.mapper().readTree(threshold.asText(""));
            } catch (Exception e) {
                return 0;
            }
        }
        return node == null ? 0 : node.path("days").asInt(0);
    }

    /**
     * 结算 → 出院 → 床位释放。参保患者走 2206 试算 → 2207 正式结算。
     * 结算记账、出院门禁、床位释放、病案回写都由 HIS 落账；本方法只模拟收费员/护士/医生点按钮。
     */
    public StageResult settleAndDischarge(WardContext ctx) {
        RoleSession cashier = pool.one("cashier");
        if (cashier == null) {
            // 收费员(10015)与挂号台同岗：池里按 cashier 别名没登到时按挂号台口径再取一次
            cashier = pool.registrar();
        }
        // 出院登记是医师开单动作：HIS /patient/inpatient/discharge 只放行 10013 医师 / 10019 急诊医师 / 10037 科主任
        // （InpatientOpsRoleConst.DISCHARGE_EXPR），用护士岗 token 必被「没有权限访问」挡下，Service 里还按主管医师本人收一道
        RoleSession doctor = doctorOf(ctx);
        if (cashier == null || doctor == null) {
            return StageResult.fail(STAGE_DISCHARGED, "缺收费员/医生岗位", null);
        }
        // 出院闸门（与 HIS 同一口径，这里提前问一句，免得先结算再被退单）：
        // 还有未完成/术中的台次、或者手术当天，都办不了出院；日间手术走另一条链路不受此限。
        String blocking = pendingOperationOf(ctx.admissionId, doctor);
        if (blocking != null) {
            return StageResult.skip(STAGE_DISCHARGE_READY, "还有" + blocking + "，等手术收口后再办出院");
        }
        SettleOutcome settled = settleBeforeDischarge(ctx, cashier, doctor);
        if (!settled.ok()) {
            return settled.fail();
        }
        long billId = settled.billId();
        Map<String, Object> payment = settled.payment();

        // 出院带药：医师在出院小结写带药医嘱 → 药剂师开带药单 → 药房窗口发药。
        // 放在出院前，和真实窗口一致（先取药再办出院）；药剂师缺会话/药房异常只留痕，不阻断出院。
        DischargeDrugWriter.Result drug = DischargeDrugWriter.write(http, pool, ctx.admissionId, "仿真：普通病区出院带药");
        if (!drug.ok()) {
            log.warn("[ward] 出院带药未完成 admissionId={}: {}", ctx.admissionId, drug.message());
        }
        ObjectNode dis = http.mapper().createObjectNode();
        dis.put("admissionId", ctx.admissionId);
        dis.put("dischargeTime", LocalDateTime.now().minusMinutes(5).format(TS));
        dis.put("dischargeDoctorId", doctor.employeeId());
        dis.put("dischargeWay", 1);
        dis.put("deathFlag", 0);
        // 老上下文可能没有诊断（上线前已入院的），按当前病区科室补一条，避免出院写成「待查」
        String diagnosisName = ctx.resolvedDiagnosis().name();
        dis.put("dischargeDiagnosis", WardDiagnosis.dischargeName(diagnosisName));
        dis.put("dischargeSummary", "住院期间予对症支持治疗，症状好转，复查指标改善，符合出院标准，嘱门诊随访。");
        CallResult d = http.post("/patient/inpatient/discharge", doctor.token(), dis.toString());
        // 出院登记在 HIS 这边还按「主管医师本人或科主任」收一道：仿真患者的主管常常是别的科室/只有 10019
        // 急诊医师角色的账号，用本人会话必被挡。撞这道时换科主任会话重发一次（与出院评估签署的代签同一口径）。
        if (d.bizCode() != 200 && d.message() != null && d.message().contains("主管医")) {
            RoleSession chief = pool.chiefFor(ctx.deptId);
            if (chief != null && !String.valueOf(chief.employeeId()).equals(String.valueOf(doctor.employeeId()))) {
                dis.put("dischargeDoctorId", chief.employeeId());
                CallResult byChief = http.post("/patient/inpatient/discharge", chief.token(), dis.toString());
                if (byChief.bizCode() == 200) {
                    d = byChief;
                    doctor = chief;
                }
            }
        }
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
     * HIS 里是否还有挡着出院的手术台次。
     *
     * <p>口径与 HIS 出院闸门一致：未完成（0/1/2）、术中（2 且已开台未收台）、当日已完成都算挡路；
     * 日间手术走 biz_day_surgery，不在这个接口里。
     *
     * @return 挡路时返回一句人话（带单号与术式），不挡返回 null
     */
    private String pendingOperationOf(long admissionId, RoleSession doctor) {
        CallResult r = http.get("/patient/inpatient/operationApply/listByAdmission?admissionId=" + admissionId,
                doctor.token());
        // 读失败不拦：HIS 侧还有同一道闸，别因为一次查询失败把患者永远卡在院里
        if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            return null;
        }
        LocalDate today = LocalDate.now();
        int pending = 0;
        int theatre = 0;
        int finishedToday = 0;
        String first = null;
        for (JsonNode n : r.data()) {
            int st = n.path("operationStatus").asInt(-1);
            if (st == 4) {
                continue;
            }
            boolean unfinished = st == 0 || st == 1 || st == 2;
            String endText = n.path("operationEndTime").asText("");
            boolean inTheatre = st == 2 && !n.path("operationStartTime").asText("").isBlank() && endText.isBlank();
            String planText = n.path("plannedStartTime").asText("");
            // 今天要上的台（含时段已过的逾期台）挡出院；待排期又没有计划时段的择期申请不挡，
            // 否则满院「等排台」的住院全出不了院
            boolean dueToday = unfinished && planText.length() >= 10
                    && !LocalDate.parse(planText.substring(0, 10)).isAfter(today);
            boolean doneToday = st == 3 && endText.length() >= 10
                    && LocalDate.parse(endText.substring(0, 10)).isEqual(today);
            if (!inTheatre && !dueToday && !doneToday) {
                continue;
            }
            if (inTheatre) {
                theatre++;
            } else if (doneToday) {
                finishedToday++;
            } else {
                pending++;
            }
            if (first == null) {
                first = (n.path("applyNo").asText("") + " " + n.path("plannedOperationName").asText("")).trim();
            }
        }
        if (theatre > 0) {
            return "术中台次（" + first + "），患者还在手术台上";
        }
        if (pending > 0) {
            return pending + " 台未完成手术（" + first + "）";
        }
        if (finishedToday > 0) {
            return "手术当日的台次（" + first + "），手术当天不办出院";
        }
        return null;
    }

    /**
     * 出院前的结算动作（正常出院与死亡离院共用）：补病案首页 → 住院结算 → 医保试算/正式结算 → 收自付差额 → 医保清单报盘。
     * 只做钱的部分，不含出院带药与出院登记——死亡病例不发带药。
     */
    private SettleOutcome settleBeforeDischarge(WardContext ctx, RoleSession cashier, RoleSession doctor) {
        // 病案首页只写主诊断等于废首页：CC/MCC 只从其他诊断判，缺了它订单只进基础组、清单报盘也没有 CC/MCC 段。
        // 结算前补齐（首页在院期间可改，归档后不可改），失败只留痕不阻断出院。
        WardCaseCoding.writeQuietly(http, doctor, ctx.admissionId,
                WardCaseCoding.plan(ctx.resolvedDiagnosis().icd(), ctx.ageDays < 0 ? 30 * 365 : ctx.ageDays),
                ctx.admitAt());
        ObjectNode settle = http.mapper().createObjectNode();
        settle.put("admissionId", ctx.admissionId);
        settle.put("settleMode", ctx.insured ? 2 : 1);
        settle.put("remark", "仿真：出院前一次性结清");
        CallResult s = http.post("/charge/inpatient/account/settlement/settle", cashier.token(), settle.toString());
        if (s.bizCode() != 200) {
            // 幂等：上一次已经结算成功、只是后续步骤没走完（进程重启/出院被驳回），HIS 会挡「该住院已办理出院结算」。
            // 钱已经收口，照常往下办出院；再把账单作废重结会造出两笔账。
            if (s.message() != null && s.message().contains("已办理出院结算")) {
                log.info("[ward] 住院 {} 已结算过（{}），按幂等继续办出院", ctx.admissionId, s.message());
                return SettleOutcome.succeeded(0L, Map.of());
            }
            return SettleOutcome.failed(StageResult.fail(STAGE_SETTLED, "住院结算失败：" + s.message(), s));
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
        return SettleOutcome.succeeded(billId, payment);
    }

    private record SettleOutcome(StageResult fail, long billId, Map<String, Object> payment) {
        static SettleOutcome succeeded(long billId, Map<String, Object> payment) {
            return new SettleOutcome(null, billId, payment);
        }

        static SettleOutcome failed(StageResult fail) {
            return new SettleOutcome(fail, 0, Map.of());
        }

        boolean ok() {
            return fail == null;
        }
    }

    /**
     * 死亡离院：结算照办，出院按死亡口径登记（离院方式=死亡、死亡标志=1），HIS 当场给主索引打死亡标记，
     * 之后该患者再也不能挂号/办入院。
     *
     * <p>为什么死亡也要先结算：HIS 的出院门禁要求账单已结清（死亡病例不走出院评估），欠着费办不了死亡离院，
     * 与真实窗口一致——人走了家属照样要结账。
     *
     * <p>返回 extra 里带 deathTime：死亡证明上的死亡时间必须与离院时点逐秒一致，否则 HIS 签发时会驳回，
     * 所以这里算一次时间，交给死亡链路原样使用。
     */
    public StageResult deathDischarge(WardContext ctx) {
        RoleSession cashier = pool.one("cashier");
        RoleSession doctor = doctorOf(ctx);
        if (cashier == null || doctor == null) {
            return StageResult.fail(STAGE_DISCHARGED, "缺收费员/医生岗位", null);
        }
        SettleOutcome settled = settleBeforeDischarge(ctx, cashier, doctor);
        if (!settled.ok()) {
            return settled.fail();
        }
        String diagnosisName = ctx.resolvedDiagnosis().name();
        String dischargeDiagnosis = WardDiagnosis.dischargeName(diagnosisName);
        String deathTime = LocalDateTime.now().minusMinutes(3).format(TS);
        ObjectNode dis = http.mapper().createObjectNode();
        dis.put("admissionId", ctx.admissionId);
        dis.put("dischargeTime", deathTime);
        dis.put("dischargeDoctorId", doctor.employeeId());
        // 5 = 死亡（DischargeWayEnum），与 deathFlag=1 同时给：HIS 两个字段都校验，只给一个会被驳回
        dis.put("dischargeWay", 5);
        dis.put("deathFlag", 1);
        dis.put("dischargeDiagnosis", dischargeDiagnosis);
        dis.put("dischargeSummary", "住院期间病情进行性恶化，经积极抢救无效，于 " + deathTime
                + " 临床死亡。死亡诊断：" + dischargeDiagnosis + "。已向家属告知并取得知情同意，遗体按规定处置。");
        CallResult d = http.post("/patient/inpatient/discharge", doctor.token(), dis.toString());
        if (d.bizCode() != 200) {
            return StageResult.fail(STAGE_DISCHARGED, "办理死亡离院失败：" + d.message(), d);
        }
        try {
            PathwayPlan.finish(http, doctor, ctx.admissionId);
        } catch (Exception e) {
            log.warn("[ward] 死亡离院后结束临床路径失败 admissionId={}: {}", ctx.admissionId, e.getMessage());
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("billId", settled.billId());
        extra.putAll(settled.payment());
        extra.put("death", true);
        extra.put("deathTime", deathTime);
        extra.put("admissionId", ctx.admissionId);
        extra.put("patientName", ctx.patientName);
        extra.put("deptId", ctx.deptId);
        extra.put("diagnosisName", diagnosisName);
        extra.put("diagnosisCode", ctx.diagnosisCode);
        return StageResult.pass(STAGE_DISCHARGED, "结算完成，已按死亡办理离院（死亡时间 " + deathTime + "）", extra);
    }

    /**
     * 收住院结算账单剩余应缴：出码 → chaipay 付款 → HIS 查单入账。
     *
     * <p>收不到钱就报「未收」：不落现金、不替患者垫钱，业务停在这一步等下一轮重收。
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
        if (!qrPayer.enabled()) {
            out.put("payMode", "未收");
            out.put("note", "扫码收款通道未启用（biz-sim.chaipay.enabled=false）");
            return out;
        }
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
        if (!qrPayer.cashFallback()) {
            out.put("payMode", "扫码未完成，未收");
            out.put("note", label + "：" + qr.reason() + "；本单不落现金，留待重收");
            return out;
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
        // 先按住院单 ID 精确回读详情：在院列表受「本科室数据范围 + 单页 200 条」双重约束，
        // 全院在院人数一过 200（或患者已转科）就永远匹配不到，状态机会把在院的患者误判成「失联」
        // 并连续 3 轮兜底收尾——人还躺在病区，仿真这边却以为他消失了，床也永远不释放。
        RoleSession reader = pool.one("admin");
        if (reader == null) {
            reader = pool.one("cashier");
        }
        if (reader != null) {
            CallResult d = http.get("/patient/inpatient/detail?admissionId=" + ctx.admissionId, reader.token());
            if (d.bizCode() == 200) {
                JsonNode info = d.data().path("admission");
                if (info.isObject() && info.path("admissionId").asLong(0) > 0) {
                    long curDept = parseLong(info.path("deptId").asText("0"));
                    if (curDept > 0 && curDept != ctx.deptId) {
                        adoptDept(ctx, curDept,
                                parseLong(info.path("wardId").asText("0")),
                                info.path("wardName").asText(ctx.wardName),
                                parseLong(info.path("bedId").asText("0")),
                                info.path("bedNo").asText(ctx.bedNo),
                                info.path("deptName").asText(ctx.deptName));
                    }
                    return info.path("admitStatus").asInt(1) == 0 ? HisState.DISCHARGED : HisState.IN_HOSPITAL;
                }
            }
        }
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
                     double temp, int pulse, int resp, int sbp, int dbp, int spo2, List<String> errs) {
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
        if (r.bizCode() != 200) {
            if (alreadyRecorded(r)) {
                return 1;
            }
            errs.add("三测 " + r.bizCode() + " " + r.message());
            logNursingFail(ctx, "三测", r);
            return 0;
        }
        return 1;
    }

    private int note(RoleSession nurse, WardContext ctx, LocalDateTime at, int shift, String content, List<String> errs) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("admissionId", ctx.admissionId);
        body.put("nursingType", 2);
        body.put("measureTime", at.format(ISO));
        body.put("shift", shift);
        body.put("nursingContent", content);
        body.put("remark", "仿真：护理记录单");
        CallResult r = http.post("/patient/inpatient/nursing/save", nurse.token(), body.toString());
        if (r.bizCode() != 200) {
            if (alreadyRecorded(r)) {
                return 1;
            }
            errs.add("护理记录 " + r.bizCode() + " " + r.message());
            logNursingFail(ctx, "护理记录", r);
            return 0;
        }
        return 1;
    }

    /**
     * 同一测量时点已有同类型文书 = 这一步的目标状态已经达成，按幂等命中处理，不算失败。
     * 护理时点由入院时刻算出来是固定的（admitAt+1h / +2h / 各天 8 点 16 点），阶段重试时不会往前挪；
     * 一旦前一次已经写进去一部分，后续每次重试都会撞唯一键，把它当失败就永远出不来这个阶段。
     */
    private static boolean alreadyRecorded(CallResult r) {
        String msg = r.message() == null ? "" : r.message();
        return msg.contains("已存在同类型的护理文书") || msg.contains("测量时点已存在");
    }

    /** 护理文书失败按分钟限流打一条：几百个患者同时失败时日志不能刷屏，但必须有原始码值可查。 */
    private static void logNursingFail(WardContext ctx, String kind, CallResult r) {
        long now = System.currentTimeMillis();
        long prev = NURSING_FAIL_LOG_AT.get();
        if (now - prev > 60_000L && NURSING_FAIL_LOG_AT.compareAndSet(prev, now)) {
            log.warn("[ward] 护理文书写入失败 admissionId={} 科室={} {} → {} {}",
                    ctx.admissionId, ctx.deptId, kind, r.bizCode(), r.message());
        }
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
        // 病区床位占用到上限的就不再往里收：真医院病区常年满床是加床/走廊床，属于调度红线，
        // 日常占用留在 70%~80%，剩下的床位留给急诊与周转。全院都到上限就本轮不新收。
        // 分配顺序分两档：先补占用低于目标线下限（默认 70%）的欠收病区，欠收病区补完了，
        // 再在「目标线~上限」之间的病区里按空床加权摊，避免一开始就全压在少数几个大科里。
        List<JsonNode> underTarget = new java.util.ArrayList<>();
        List<JsonNode> underCeiling = new java.util.ArrayList<>();
        for (JsonNode w : wards) {
            int totalBeds = w.path("totalBeds").asInt(0);
            int occupiedBeds = w.path("occupiedBeds").asInt(0);
            if (totalBeds <= 0) {
                continue;
            }
            double occupancy = (double) occupiedBeds / totalBeds;
            if (occupancy >= wardOccupancyCeiling) {
                continue;
            }
            if (occupancy < wardOccupancyTarget) {
                underTarget.add(w);
            } else {
                underCeiling.add(w);
            }
        }
        wards = underTarget.isEmpty() ? underCeiling : underTarget;
        if (wards.isEmpty()) {
            return null;
        }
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
        // HIS 的出院评估/出院登记只认「本人主管或所在医疗组成员」：上下文里的入院医师常常只是开单的
        // 门诊/急诊医师，拿他签名一律被驳「只能处理本人主管或所在医疗组的在院患者」。
        // 所以先按 HIS 的管床关系找主诊组长（2）→ 主管（1），用这个人的会话办出院。
        RoleSession attending = attendingDoctorOf(ctx);
        if (attending != null) {
            return attending;
        }
        // 上下文里的主管医师本人优先（出院评估、病案签名 HIS 只认主管医生或科主任）
        RoleSession mine = null;
        if (ctx.doctorId > 0) {
            mine = pool.doctorByEmployeeId(ctx.doctorId);
            if (ipdDoctor(mine)) {
                return mine;
            }
            if (mine == null) {
                mine = pool.loginDoctorByEmployeeId(ctx.doctorId);
                if (ipdDoctor(mine)) {
                    return mine;
                }
            }
        }
        // 主管是急诊医师(10019)这类只持急诊权限码的：住院写动作全 403，
        // 退回落地病区医师（真实医院入病区后本就是病区医师主管），再退科主任
        // 先试科主任再试普通病区医师：出院评估/HIS 驳回后的代签都只认主管本人或科主任（roleCode=10037），
        // 随便抓一个 10013 非主管医师连评估都签不了
        RoleSession chief = pool.chiefFor(ctx.deptId);
        if (chief != null) {
            return chief;
        }
        RoleSession ward = pool.loginDoctorForDept(ctx.deptId);
        if (ipdDoctor(ward)) {
            return ward;
        }
        // 都拿不到合格住院医师时别返回 null：缺手脚比拿错手更糟——上层会直接判「缺医生岗位」，
        // 连 HIS 的具体驳回理由都看不到。原样返回上下文医师，失败原因交给各步骤如实留痕
        return mine != null ? mine : ward;
    }

    /**
     * 按 HIS 管床关系取该住院的主管/主诊组长会话：出院评估、出院登记、病案签名都只认这两种人。
     * 主诊组长（2）优先——组长对组内成员有代签权；没有组长再退主管（1）。读不到关系返回 null，
     * 由调用方按原口径兜底，不在这里硬判失败。
     */
    private RoleSession attendingDoctorOf(WardContext ctx) {
        RoleSession reader = pool.one("admin");
        if (reader == null) {
            reader = pool.one("cashier");
        }
        if (reader == null) {
            return null;
        }
        CallResult r = http.get("/patient/inpatient/attending/list?admissionId=" + ctx.admissionId + "&status=1",
                reader.token());
        if (r.bizCode() != 200 || !r.data().isArray()) {
            return null;
        }
        long chiefEmp = 0;
        long primaryEmp = 0;
        for (JsonNode n : r.data()) {
            long emp = parseLong(n.path("employeeId").asText("0"));
            if (emp <= 0) {
                continue;
            }
            int type = n.path("relationType").asInt(0);
            if (type == 2 && chiefEmp == 0) {
                chiefEmp = emp;
            } else if (type == 1 && primaryEmp == 0) {
                primaryEmp = emp;
            }
        }
        long pick = chiefEmp > 0 ? chiefEmp : primaryEmp;
        if (pick <= 0) {
            return null;
        }
        RoleSession s = pool.doctorByEmployeeId(pick);
        if (!ipdDoctor(s)) {
            s = pool.loginDoctorByEmployeeId(pick);
        }
        return ipdDoctor(s) ? s : null;
    }

    /** 住院写动作只认持 ipd:record:edit / ipd:order:add 的医师岗：医师 10013、科主任 10037。 */
    private static boolean ipdDoctor(RoleSession s) {
        return s != null && ("10013".equals(s.roleCode()) || "10037".equals(s.roleCode()));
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
