package com.cs.simlab.biz.journey;

import java.util.Random;
import com.cs.simlab.common.util.SimRand;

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
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Random;
import org.slf4j.Logger;
import java.util.Random;
import org.slf4j.LoggerFactory;

import java.util.Random;
import java.time.LocalDate;
import java.util.Random;
import java.time.LocalDateTime;
import java.util.Random;
import java.time.Period;
import java.util.Random;
import java.time.format.DateTimeFormatter;
import java.util.Random;
import java.util.List;

/**
 * 急诊动线的执行手：一次动作 = 一次 HIS 接口调用，状态正本在 HIS。
 *
 * <p>走到哪一步、下一步该做什么由 {@code EmergencyService} 的状态机决定，这里只负责
 * 「按当前上下文把这一步做出来」，并把 HIS 返回的 id（急诊记录、留观床、住院单）写回上下文。
 * 一条急诊要跨分诊护士、急诊医生、收费员三个岗位：登记与复评是分诊护士，接诊与结局是急诊医生，
 * 建档是收费员——岗位给错会直接 403，不是数据问题。
 */
public final class EmergencyActor {

    private static final Logger log = LoggerFactory.getLogger(EmergencyActor.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** ICU 待分床队列上限：超过就留观等床，不让急诊把 ICU 待床队列灌成几百条。 */
    private static final int ICU_QUEUE_CAP = 6;

    /** 候诊中（登记完成，等医生接诊）。 */
    public static final String STAGE_WAITING = "WAITING";
    /** 诊治中（已接诊，等处置结论）。 */
    public static final String STAGE_ACCEPTED = "ACCEPTED";
    /** 留观中（占床，等转住院或离院）。 */
    public static final String STAGE_OBSERVED = "OBSERVED";
    /** 终态：离院。 */
    public static final String STAGE_DISCHARGED = "DISCHARGED";
    /** 终态：转住院。 */
    public static final String STAGE_ADMITTED = "ADMITTED";
    /** 终态：死亡。 */
    public static final String STAGE_DEAD = "DEAD";

    private final JsonHttp http;
    private final RolePool pool;

    public EmergencyActor(JsonHttp http, RolePool pool) {
        this.http = http;
        this.pool = pool;
    }

    /**
     * 一次急诊的编排上下文。
     *
     * <p>只存「怎么找回这条记录」和「走到哪一步」，临床事实（分级、MEWS、床位）每次回读 HIS 覆盖，
     * 避免仿真侧缓存和 HIS 打架。
     */
    public static final class Visit {
        public long emergencyId;
        public String emergencyNo = "";
        public long registId;
        public long patientId;
        public String patientNo = "";
        public String patientName = "";
        public int gender = 1;
        public int age = 40;

        public long deptId;
        public String deptName = "";
        public long doctorId;
        public String doctorName = "";
        public String doctorUser = "";

        public int level = 3;
        public String zone = "绿区";
        public String chiefComplaint = "";
        public String diagnosis = "";
        public String vitalSigns = "";
        public int consciousness = 1;
        public String greenChannel = "无";

        public boolean reevaluated;
        public int reevalCount;

        public long wardId;
        public long bedId;
        public String bedNo = "";
        public long admissionId;

        public String stage = STAGE_WAITING;
        public String registeredAt = "";
        public String acceptedAt = "";
        public String observedAt = "";
        public String outcome = "";
        public String lastActionAt = "";
        public int failStreak;
        public String note = "";

        public LocalDateTime registeredTime() { return parse(registeredAt); }
        public LocalDateTime acceptedTime() { return parse(acceptedAt); }
        public LocalDateTime observedTime() { return parse(observedAt); }

        private static LocalDateTime parse(String v) {
            try {
                return v == null || v.isBlank() ? null : LocalDateTime.parse(v, TS);
            } catch (Exception e) {
                return null;
            }
        }
    }

    /** 单步结果：成功/失败、耗时、HIS 业务码，交给上层落留痕。 */
    public record StageResult(boolean ok, boolean skipped, String stage, String message,
                              int httpStatus, int bizCode, long ms) {
        public static StageResult pass(String stage, String message, CallResult r) {
            return new StageResult(true, false, stage, message,
                    r == null ? 200 : r.httpStatus(), r == null ? 200 : r.bizCode(),
                    r == null ? 0L : r.elapsedMs());
        }

        public static StageResult fail(String stage, String message, CallResult r) {
            return new StageResult(false, false, stage, message,
                    r == null ? 0 : r.httpStatus(), r == null ? -1 : r.bizCode(),
                    r == null ? 0L : r.elapsedMs());
        }

        public static StageResult skip(String stage, String message) {
            return new StageResult(true, true, stage, message, 0, 0, 0L);
        }
    }

    // ── 登记 ───────────────────────────────────────────────────

    /** 建档（收费员）→ 急诊登记（分诊护士）→ 回读列表拿急诊记录 ID 与急诊号。 */
    public StageResult register(Visit v) {
        // 登记与复评都必须落在「本人岗位科室」：DeptScopeGuard 按登记科室收口，跨科直接 403
        RoleSession triage = pool.oneForDept("ertriage", v.deptId);
        RoleSession doctor = pool.oneForDept("erdoctor", v.deptId);
        RoleSession cashier = pool.one("cashier");
        if (triage == null) {
            return StageResult.fail(STAGE_WAITING, "缺急诊分诊护士岗位账号（ertriage）", null);
        }
        if (doctor == null) {
            return StageResult.fail(STAGE_WAITING, "缺急诊医生岗位账号（erdoctor）", null);
        }
        if (cashier == null) {
            return StageResult.fail(STAGE_WAITING, "缺收费员岗位账号（建档要用）", null);
        }

        // 先建档：register 支持新患者模式，但它不回急诊记录 ID；
        // 自己建档后再登记，就能用患者号回读列表精确定位这条急诊，避免按姓名猜。
        Persona persona = PersonaFactory.next(16, 88);
        AllergyFactory.Profile allergy = AllergyFactory.of(persona);
        JsonNode created = createPatient(cashier, persona);
        if (created == null) {
            return StageResult.fail(STAGE_WAITING, "患者建档失败（收费员账号无患者新增权限或患者域报错）", null);
        }
        v.patientId = created.path("id").asLong(0);
        v.patientNo = created.path("patientNo").asText("");
        v.patientName = persona.name();
        v.gender = persona.gender();
        v.age = persona.birthDate() == null ? 40 : Period.between(persona.birthDate(), LocalDate.now()).getYears();
        if (v.patientId <= 0) {
            return StageResult.fail(STAGE_WAITING, "建档未返回患者 ID", null);
        }
        // 急诊分诊护士(10054)有 patient:profile:add，登记过敏史不用再换岗位
        AllergyWriter.write(http, triage, v.patientId, allergy);

        v.doctorId = doctor.employeeId();
        v.doctorName = doctor.realName();
        v.doctorUser = doctor.realName();

        ObjectNode body = http.mapper().createObjectNode();
        body.put("patientId", v.patientId);
        body.put("patientNo", v.patientNo);
        body.put("patientName", v.patientName);
        body.put("gender", v.gender);
        body.put("age", v.age);
        body.put("chiefComplaint", v.chiefComplaint);
        body.put("triageLevel", v.level);
        body.put("deptId", v.deptId);
        body.put("deptName", v.deptName);
        // 指定接诊医生 = 派单，assign_type 落「手工指派」；不指定就按当日值班表自动派，
        // 值班表没铺时进待派单池——池里的单要靠医生命中去认领，仿真这里直接派给本人更稳。
        body.put("doctorId", v.doctorId);
        body.put("doctorName", v.doctorName);
        body.put("greenChannel", v.greenChannel);
        body.put("vitalSigns", v.vitalSigns);
        body.put("consciousness", v.consciousness);
        body.put("diagnosis", v.diagnosis);

        CallResult r = http.post("/emergency/register", triage.token(), body.toString());
        if (r.bizCode() != 200) {
            return StageResult.fail(STAGE_WAITING, "急诊登记被拒：" + r.message(), r);
        }

        JsonNode row = findRow(triage.token(), v.patientName, v.patientId);
        if (row == null) {
            return StageResult.fail(STAGE_WAITING, "登记成功但回读列表未找到该急诊记录（患者 " + v.patientName + "）", r);
        }
        v.emergencyId = row.path("id").asLong(0);
        v.emergencyNo = row.path("emergencyNo").asText("");
        v.registId = row.path("registId").asLong(0);
        v.zone = row.path("zone").asText(zoneOf(v.level));
        v.registeredAt = LocalDateTime.now().format(TS);
        v.lastActionAt = v.registeredAt;
        v.stage = STAGE_WAITING;
        log.info("[急诊仿真] 登记 {} {}（{}级 {}，{}）", v.emergencyNo, v.patientName,
                v.level, levelLabel(v.level), v.chiefComplaint);
        return StageResult.pass(STAGE_WAITING,
                "登记成功：" + v.emergencyNo + " " + levelLabel(v.level) + " " + zoneOf(v.level), r);
    }

    private JsonNode createPatient(RoleSession cashier, Persona persona) {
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
        CallResult r = http.post("/patient/patientUpsert", cashier.token(), p.toString());
        if (r.bizCode() != 200) {
            log.warn("[急诊仿真] 建档失败：{}", r.message());
            return null;
        }
        return r.data();
    }

    /**
     * 回读急诊列表定位这条记录。
     *
     * <p>列表的 keyword 只模糊匹配「患者姓名 / 急诊号 / 主诉」，不吃患者号，所以按姓名查，
     * 再用患者 ID 精确认人；同一患者当天重复登记时取最新一条（列表默认按创建时间倒序）。
     */
    public JsonNode findRow(String token, String patientName, long patientId) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("keyword", patientName);
        q.put("pageNum", 1);
        q.put("pageSize", 20);
        CallResult r = http.post("/emergency/list", token, q.toString());
        if (r.bizCode() != 200) {
            return null;
        }
        JsonNode records = r.data().path("records");
        if (!records.isArray()) {
            return null;
        }
        JsonNode byName = null;
        for (JsonNode row : records) {
            long rowPatientId = row.path("patientId").asLong(0);
            if (patientId > 0 && rowPatientId == patientId) {
                return row;
            }
            if (byName == null && patientName.equals(row.path("patientName").asText(""))) {
                byName = row;
            }
        }
        return byName;
    }

    // ── 复评 ───────────────────────────────────────────────────

    /**
     * 候诊中复评：只升不降。级别从 3 调到 2、2 调到 1，体征同步变差，MEWS 由服务端重算。
     * 复评是台账质控的抓手，原因必须写，且要能看出「凭什么改级」。
     */
    public StageResult reevaluate(Visit v) {
        RoleSession triage = pool.oneForDept("ertriage", v.deptId);
        if (triage == null) {
            return StageResult.fail(STAGE_WAITING, "缺急诊分诊护士岗位账号（复评要用 opd:emergency:reeval）", null);
        }
        if (v.level <= 1) {
            return StageResult.skip(STAGE_WAITING, "已是 I 级，无法再上调");
        }
        int after = v.level - 1;
        String vitals = vitalsOf(after);
        int consciousness = after <= 2 ? 2 : 1;

        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", v.emergencyId);
        body.put("triageLevel", after);
        body.put("consciousness", consciousness);
        body.put("vitalSigns", vitals);
        body.put("reason", "候诊期间" + reevalReason(after) + "，复评上调至" + levelLabel(after));

        CallResult r = http.post("/emergency/reevaluate", triage.token(), body.toString());
        if (r.bizCode() != 200) {
            return StageResult.fail(STAGE_WAITING, "复评被拒：" + r.message(), r);
        }
        v.level = after;
        v.zone = zoneOf(after);
        v.vitalSigns = vitals;
        v.consciousness = consciousness;
        v.reevaluated = true;
        v.reevalCount++;
        v.lastActionAt = LocalDateTime.now().format(TS);
        log.info("[急诊仿真] 复评 {} {} → {}级", v.emergencyNo, v.patientName, after);
        return StageResult.pass(STAGE_WAITING, "复评上调至 " + levelLabel(after) + "（" + v.zone + "）", r);
    }

    private static String reevalReason(int after) {
        return switch (after) {
            case 1 -> "出现意识改变、循环不稳";
            case 2 -> "胸痛加重伴大汗、生命体征恶化";
            default -> "症状进展";
        };
    }

    // ── 接诊 ───────────────────────────────────────────────────

    /** 医生接诊：状态 2，同时写诊断时间、认领医生、记诊查费（先救治后付费）。 */
    public StageResult accept(Visit v) {
        RoleSession doctor = doctorOf(v);
        if (doctor == null) {
            return StageResult.fail(STAGE_WAITING, "缺急诊医生岗位账号（接诊要用 opd:emergencyDoctor:edit）", null);
        }
        // 接诊前先确认这张单在 HIS 里还挂在候诊：候诊兜底巡查、上一次进程留下的单、手工操作都可能已经接过，
        // 直接再发 status=2 只会撞「该患者已由 X 接诊，请勿重复接诊」，把已经在走的单记成失败
        if (!stillWaiting(doctor, v.emergencyId)) {
            v.stage = STAGE_ACCEPTED;
            v.acceptedAt = LocalDateTime.now().format(TS);
            v.lastActionAt = v.acceptedAt;
            return StageResult.skip(STAGE_ACCEPTED, "该急诊单已在诊治中，跳过重复接诊");
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", v.emergencyId);
        body.put("status", 2);
        CallResult r = http.post("/emergency/updateStatus", doctor.token(), body.toString());
        if (r.bizCode() != 200) {
            return StageResult.fail(STAGE_WAITING, "接诊被拒：" + r.message(), r);
        }
        v.stage = STAGE_ACCEPTED;
        v.acceptedAt = LocalDateTime.now().format(TS);
        v.lastActionAt = v.acceptedAt;
        log.info("[急诊仿真] 接诊 {} {}（{}）", v.emergencyNo, v.patientName, v.doctorName);
        return StageResult.pass(STAGE_ACCEPTED, "接诊完成，接诊医生 " + v.doctorName, r);
    }

    // ── 四条出口 ───────────────────────────────────────────────

    /**
     * 这张急诊单在 HIS 里是否还是候诊（状态 1）。
     *
     * <p>查不到状态（HIS 不可达、列表为空）时按「仍候诊」放行：宁可让 HIS 用业务文案判一次，
     * 也不能因为一次读失败把能接的单静默跳过。
     */
    private boolean stillWaiting(RoleSession doctor, long emergencyId) {
        if (emergencyId <= 0) {
            return true;
        }
        ObjectNode q = http.mapper().createObjectNode();
        q.put("emergencyStatus", 1);
        q.put("pageNum", 1);
        q.put("pageSize", 200);
        CallResult r = http.post("/emergency/list", doctor.token(), q.toString());
        if (r.bizCode() != 200) {
            return true;
        }
        JsonNode recs = r.data().path("records");
        if (!recs.isArray()) {
            return true;
        }
        for (JsonNode n : recs) {
            if (n.path("id").asLong(0) == emergencyId) {
                return true;
            }
        }
        return false;
    }

    /** 留观：必须分配病区与空闲床，占床后同一张床不会再被住院分床发出去。 */
    public StageResult observe(Visit v) {
        RoleSession doctor = doctorOf(v);
        if (doctor == null) {
            return StageResult.fail(STAGE_ACCEPTED, "缺急诊医生岗位账号", null);
        }
        JsonNode bed = freeBed(doctor.token(), true, v.age, v.age * 365, v.gender, v.diagnosis);
        if (bed == null) {
            return StageResult.fail(STAGE_ACCEPTED, "急诊病区没有空闲留观床（床位是硬约束）", null);
        }
        long wardId = bed.path("wardId").asLong(0);
        long bedId = bed.path("bedId").asLong(0);

        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", v.emergencyId);
        body.put("status", 3);
        body.put("observationWardId", wardId);
        body.put("observationBedId", bedId);
        CallResult r = http.post("/emergency/updateStatus", doctor.token(), body.toString());
        if (r.bizCode() != 200) {
            return StageResult.fail(STAGE_ACCEPTED, "转留观被拒：" + r.message(), r);
        }
        v.stage = STAGE_OBSERVED;
        v.wardId = wardId;
        v.bedId = bedId;
        v.bedNo = bed.path("bedNo").asText("");
        v.observedAt = LocalDateTime.now().format(TS);
        v.lastActionAt = v.observedAt;
        log.info("[急诊仿真] 留观 {} {} 床位 {}", v.emergencyNo, v.patientName, v.bedNo);
        return StageResult.pass(STAGE_OBSERVED,
                "转入留观：" + bed.path("wardName").asText("") + " " + v.bedNo, r);
    }

    /** 转住院：真实入院登记（入院途径=急诊），HIS 回住院单 ID，后续归住院状态机。 */
    public StageResult admit(Visit v) {
        RoleSession doctor = doctorOf(v);
        if (doctor == null) {
            return StageResult.fail(STAGE_OBSERVED, "缺急诊医生岗位账号", null);
        }
        JsonNode bed = freeBed(doctor.token(), false, v.age, v.age * 365, v.gender, v.diagnosis);
        if (bed == null) {
            return StageResult.fail(STAGE_OBSERVED, "没有收得下该患者的空闲住院床位（先腾床或加床）", null);
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", v.emergencyId);
        body.put("wardId", bed.path("wardId").asLong(0));
        body.put("bedId", bed.path("bedId").asLong(0));
        // 入院诊断按落地病区的科室取：急诊预检结论（急腹症、眩晕综合征、急诊待查）
        // 只是分诊依据，直接写进入院诊断会出现「多发伤待排」住神经内科这种错配
        WardDiagnosis.Case admitDx = WardDiagnosis.pick(bed.path("deptName").asText(""),
                bed.path("wardName").asText(""), v.age * 365, v.gender);
        body.put("diagnosis", admitDx.name());
        // 入院时间回填：急诊患者是「先留观、再收住院」，登记这一刻并不是入院那一刻。
        // 不回填的话住院天数恒为 0~1 天，床日费、平均住院日、出院统计全是对不上的。
        body.put("admitTime", backdatedAdmitTime(1, 3));
        // 主治医师按落地病区取：急诊医师(10019)在 HIS 没授 ipd:record:edit / ipd:order:add，
        // 他当主管的话出院预审、评估签名必被 403「没有权限访问」挡下；真实医院也是入病区后由病区医师接管
        attachWardDoctor(body, bed);
        CallResult r = http.post("/emergency/admit", doctor.token(), body.toString());
        if (r.bizCode() != 200) {
            return StageResult.fail(v.stage, "转住院被拒：" + r.message(), r);
        }
        v.admissionId = parseLong(r.data().asText("0"));
        v.stage = STAGE_ADMITTED;
        v.outcome = "转住院";
        v.lastActionAt = LocalDateTime.now().format(TS);
        log.info("[急诊仿真] 转住院 {} {} admissionId={}", v.emergencyNo, v.patientName, v.admissionId);
        return StageResult.pass(STAGE_ADMITTED,
                "转住院：" + bed.path("wardName").asText("") + " " + bed.path("bedNo").asText("")
                        + "（住院单 " + v.admissionId + "）", r);
    }

    /**
     * 急诊危重患者直接收入 ICU 病区：只办入院登记（途径=急诊）、不占床，
     * 患者进入 HIS「ICU 待入科患者」池，由 ICU 分床入科接管。
     */
    public StageResult admitToIcu(Visit v, long icuDeptId) {
        RoleSession doctor = doctorOf(v);
        if (doctor == null) {
            return StageResult.fail(v.stage, "缺急诊医生岗位账号", null);
        }
        CallResult wards = http.get("/emergency/wardSelectList", doctor.token());
        if (wards.bizCode() != 200 || wards.data() == null || !wards.data().isArray()) {
            return StageResult.fail(v.stage, "急诊转 ICU 被拒：病区列表读取失败 " + wards.message(), wards);
        }
        JsonNode icuWard = null;
        for (JsonNode w : wards.data()) {
            String deptName = w.path("deptName").asText("");
            String wardName = w.path("wardName").asText("");
            if (w.path("deptId").asLong(0) == icuDeptId
                    || deptName.contains("ICU") || deptName.contains("重症")
                    || wardName.contains("ICU") || wardName.contains("重症")) {
                icuWard = w;
                break;
            }
        }
        if (icuWard == null) {
            return StageResult.fail(v.stage, "急诊转 ICU 被拒：未找到重症医学科病区", null);
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", v.emergencyId);
        body.put("wardId", icuWard.path("wardId").asLong(0));
        // 不传 bedId：急诊只办入院，床位由 ICU 病区/护士长在待入科池分床
        // 入院诊断：本次急诊结论是明确病名（心衰/呼衰/多发伤）就用它；
        // 「急诊待查」这类分诊口径不是入 ICU 的诊断，按 ICU 病区常见重症取一个
        String dx = v.diagnosis == null ? "" : v.diagnosis.trim();
        if (dx.isEmpty() || dx.contains("待查")) {
            dx = WardDiagnosis.pick("重症医学科(ICU)", "", v.age * 365, v.gender).name();
        }
        body.put("diagnosis", dx);
        RoleSession icuDoctor = pool == null ? null : pool.loginDoctorForDept(icuDeptId);
        if (icuDoctor != null) {
            body.put("admitDoctorId", icuDoctor.employeeId());
        }
        // ICU 患者多数在抢救室/留观区已经待过一段时间，住院天数不能从「转科这一刻」起算，
        // 否则 ICU 全是一天出科，危重病例看着像门诊输液
        body.put("admitTime", backdatedAdmitTime(2, 6));
        CallResult r = http.post("/emergency/admit", doctor.token(), body.toString());
        if (r.bizCode() != 200) {
            return StageResult.fail(v.stage, "急诊转 ICU 被拒：" + r.message(), r);
        }
        v.admissionId = parseLong(r.data().asText("0"));
        v.stage = STAGE_ADMITTED;
        v.outcome = "转住院（ICU）";
        v.lastActionAt = LocalDateTime.now().format(TS);
        log.info("[急诊仿真] 转 ICU {} {} admissionId={}", v.emergencyNo, v.patientName, v.admissionId);
        return StageResult.pass(STAGE_ADMITTED,
                "急诊转 ICU：" + icuWard.path("wardName").asText("重症医学科(ICU)病区")
                        + " 待分床（住院单 " + v.admissionId + "）", r);
    }

    /**
     * ICU 还有没有能收下这位患者的位子。
     *
     * <p>两件事分开算：①在科数（物理床）满了才是真的进不去，危重患者留在急诊抢救室/留观等床；
     * ②待分床队列只做上限保护（{@link #ICU_QUEUE_CAP}），不能让历史积压把刚到的危重患者挡在门外——
     * 一刀切「在科 + 等床 < 上限」的写法跑久了必然把 ICU 从急诊动线上彻底摘掉。
     * 判断失败（令牌缺失、接口异常）按「有位子」放行，不让权限抖动挡住临床主线。
     */
    public boolean icuBedAvailable(long icuDeptId, int maxInIcu) {
        RoleSession nurse = pool == null ? null : pool.headNurseFor(icuDeptId);
        if (nurse == null) {
            return true;
        }
        try {
            int occupied = 0;
            CallResult bedRes = http.get("/patient/icu/bedBoard", nurse.token());
            if (bedRes.bizCode() == 200 && bedRes.data() != null && bedRes.data().isArray()) {
                for (JsonNode b : bedRes.data()) {
                    if (!b.path("stayId").isNull() && b.path("stayId").asLong(0) > 0) {
                        occupied++;
                    }
                }
            }
            int waiting = 0;
            CallResult queueRes = http.get("/patient/icu/stay/admissions?deptId=" + icuDeptId + "&limit=200", nurse.token());
            if (queueRes.bizCode() == 200 && queueRes.data() != null && queueRes.data().isArray()) {
                waiting = queueRes.data().size();
            }
            // 位子判断拆成两件事：①物理床（在科数）——满了才是真的进不去，急诊危重只能留观等床；
            // ②待分床队列上限——只做「别把 ICU 待床队列灌爆」的保护，不拿历史积压挡住刚到的危重患者。
            // 早先按「在科 + 待分床 < 上限」一刀切，队列一积压急诊就再也进不去，等于把 ICU 从急诊动线上摘掉了。
            return occupied < Math.max(1, maxInIcu) && waiting < ICU_QUEUE_CAP;
        } catch (Exception e) {
            log.warn("[急诊仿真] ICU 可收治位子探测失败，按有位子放行：{}", e.getMessage());
            return true;
        }
    }

    /** 离院：状态 5，留观床同时交还，诊查费兜底出账。 */
    public StageResult discharge(Visit v) {
        return finish(v, 5, STAGE_DISCHARGED, "离院");
    }

    /** 死亡：状态 6，死亡登记与死亡证明由死亡链路另行补。 */
    public StageResult die(Visit v) {
        return finish(v, 6, STAGE_DEAD, "抢救无效死亡");
    }

    private StageResult finish(Visit v, int status, String stage, String label) {
        RoleSession doctor = doctorOf(v);
        if (doctor == null) {
            return StageResult.fail(v.stage, "缺急诊医生岗位账号", null);
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", v.emergencyId);
        body.put("status", status);
        CallResult r = http.post("/emergency/updateStatus", doctor.token(), body.toString());
        if (r.bizCode() != 200) {
            return StageResult.fail(v.stage, label + "被拒：" + r.message(), r);
        }
        v.stage = stage;
        v.outcome = label;
        v.lastActionAt = LocalDateTime.now().format(TS);
        log.info("[急诊仿真] {} {} {}", label, v.emergencyNo, v.patientName);
        return StageResult.pass(stage, label + "完成", r);
    }

    // ── 留观巡查：按 HIS 现状收尾（不依赖本进程的编排上下文） ──────

    /**
     * 回读当前在观（状态 3）的全部急诊单。
     *
     * <p>留观超时巡查以 HIS 为唯一事实源：进程重启过的单、上一次进程留下的单、
     * 别人手工造的单，在仿真侧可能根本没有在途实例，但在 HIS 里都还挂着床。
     * 靠实例表找不出来，只能直接问 HIS「现在还有谁在留观」。
     */
    public List<JsonNode> listObservations(String token) {
        List<JsonNode> rows = new java.util.ArrayList<>();
        ObjectNode q = http.mapper().createObjectNode();
        q.put("emergencyStatus", 3);
        q.put("pageNum", 1);
        q.put("pageSize", 200);
        CallResult r = http.post("/emergency/list", token, q.toString());
        if (r.bizCode() != 200) {
            log.warn("[急诊仿真] 回读留观列表失败：{}", r.message());
            return rows;
        }
        JsonNode recs = r.data().path("records");
        if (recs.isArray()) {
            recs.forEach(rows::add);
        }
        return rows;
    }

    /**
     * 回读当前候诊中（状态 1）的全部急诊单。
     *
     * <p>候诊兜底巡查以 HIS 为唯一事实源：进程重启被标 INTERRUPTED/ABORTED 的单、
     * 上一次进程留下的单、没有对应在途实例的单，在仿真侧可能根本没有实例，
     * 但在 HIS 里还挂在候诊。靠实例表找不出来，只能直接问 HIS「现在还有谁在候诊」。
     */
    public List<JsonNode> listWaiting(String token) {
        List<JsonNode> rows = new java.util.ArrayList<>();
        ObjectNode q = http.mapper().createObjectNode();
        q.put("emergencyStatus", 1);
        q.put("pageNum", 1);
        q.put("pageSize", 200);
        CallResult r = http.post("/emergency/list", token, q.toString());
        if (r.bizCode() != 200) {
            log.warn("[急诊仿真] 回读候诊列表失败：{}", r.message());
            return rows;
        }
        JsonNode recs = r.data().path("records");
        if (recs.isArray()) {
            recs.forEach(rows::add);
        }
        return rows;
    }

    /**
     * 按急诊记录 ID 直接接诊（状态 2）：候诊兜底巡查用。
     *
     * <p>会话必须是该单登记时派给的号主医生本人——HIS 认号主，别人点接诊会被判
     * 「已由他人接诊」。调用前由上层按记录 doctorId 在急诊医生会话池里找回本人。
     */
    public StageResult acceptById(RoleSession doctor, long emergencyId, String emergencyNo) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", emergencyId);
        body.put("status", 2);
        CallResult r = http.post("/emergency/updateStatus", doctor.token(), body.toString());
        if (r.bizCode() != 200) {
            return StageResult.fail(STAGE_WAITING, "候诊兜底接诊被拒：" + r.message(), r);
        }
        log.info("[急诊仿真] 候诊兜底接诊 {}（{}）", emergencyNo, doctor.realName());
        return StageResult.pass(STAGE_ACCEPTED, "候诊兜底接诊：" + doctor.realName(), r);
    }

    /**
     * 回读当前诊治中（状态 2）的全部急诊单。
     *
     * <p>诊治中兜底同样以 HIS 为事实源：进程重启被丢、实例中断、历史遗留、没有在途实例的单，
     * 仿真侧找不到编排上下文，但在 HIS 里还挂着诊治中。靠实例表捞不出来，只能直接问 HIS。
     */
    public List<JsonNode> listTreating(String token) {
        List<JsonNode> rows = new java.util.ArrayList<>();
        ObjectNode q = http.mapper().createObjectNode();
        q.put("emergencyStatus", 2);
        q.put("pageNum", 1);
        q.put("pageSize", 200);
        CallResult r = http.post("/emergency/list", token, q.toString());
        if (r.bizCode() != 200) {
            log.warn("[急诊仿真] 回读诊治中列表失败：{}", r.message());
            return rows;
        }
        JsonNode recs = r.data().path("records");
        if (recs.isArray()) {
            recs.forEach(rows::add);
        }
        return rows;
    }

    /**
     * 按急诊记录 ID 直接转留观（状态 3）：诊治中兜底用，床位是硬约束，取不到床返回失败由上层改离院。
     */
    public StageResult observeById(RoleSession doctor, long emergencyId, String emergencyNo,
                                   int ageYears, int gender) {
        JsonNode bed = freeBed(doctor.token(), true, ageYears, ageYears * 365, gender, null);
        if (bed == null) {
            return StageResult.fail(STAGE_ACCEPTED, "急诊病区没有空闲留观床（床位是硬约束）", null);
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", emergencyId);
        body.put("status", 3);
        body.put("observationWardId", bed.path("wardId").asLong(0));
        body.put("observationBedId", bed.path("bedId").asLong(0));
        CallResult r = http.post("/emergency/updateStatus", doctor.token(), body.toString());
        if (r.bizCode() != 200) {
            return StageResult.fail(STAGE_ACCEPTED, "诊治中兜底转留观被拒：" + r.message(), r);
        }
        log.info("[急诊仿真] 诊治中兜底转留观 {} → {} {}", emergencyNo,
                bed.path("wardName").asText(""), bed.path("bedNo").asText(""));
        return StageResult.pass(STAGE_OBSERVED,
                "转留观：" + bed.path("wardName").asText("") + " " + bed.path("bedNo").asText(""), r);
    }

    /** 按急诊记录 ID 直接办结（5-离院 / 6-死亡）：超时留观兜底用。 */
    public StageResult closeById(RoleSession doctor, long emergencyId, String emergencyNo, int status) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", emergencyId);
        body.put("status", status);
        CallResult r = http.post("/emergency/updateStatus", doctor.token(), body.toString());
        String label = status == 6 ? "死亡" : "离院";
        if (r.bizCode() != 200) {
            return StageResult.fail(STAGE_OBSERVED, "留观兜底" + label + "被拒：" + r.message(), r);
        }
        log.info("[急诊仿真] 留观超时{} {}（原单 {}）", label, emergencyNo, emergencyNo);
        return StageResult.pass(status == 6 ? STAGE_DEAD : STAGE_DISCHARGED,
                "留观超时兜底：" + label, r);
    }

    /** 按急诊记录 ID 直接转住院：超时留观兜底用，床位是硬约束，取不到就返回失败由上层改离院。 */
    public StageResult admitById(RoleSession doctor, long emergencyId, String emergencyNo, String diagnosis,
                                 int ageYears, int gender) {
        JsonNode bed = freeBed(doctor.token(), false, ageYears, ageYears * 365, gender, null);
        if (bed == null) {
            return StageResult.fail(STAGE_OBSERVED, "没有空闲住院床位", null);
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", emergencyId);
        body.put("wardId", bed.path("wardId").asLong(0));
        body.put("bedId", bed.path("bedId").asLong(0));
        // 入院诊断按落地病区的科室取：急诊预检结论（急诊待查、多发伤待排）只是分诊依据，
        // 直接写进入院诊断，病案首页主诊断就成了不具体口径，出院预审按病种标准必然驳回
        WardDiagnosis.Case admitDx = WardDiagnosis.pick(bed.path("deptName").asText(""),
                bed.path("wardName").asText(""), ageYears * 365, gender);
        body.put("diagnosis", admitDx.name());
        body.put("admitTime", backdatedAdmitTime(1, 3));
        attachWardDoctor(body, bed);
        CallResult r = http.post("/emergency/admit", doctor.token(), body.toString());
        if (r.bizCode() != 200) {
            return StageResult.fail(STAGE_OBSERVED, "留观超时转住院被拒：" + r.message(), r);
        }
        log.info("[急诊仿真] 留观超时转住院 {} （分诊 {}）→ {} {}", emergencyNo,
                diagnosis == null ? "-" : diagnosis,
                bed.path("wardName").asText(""), bed.path("bedNo").asText(""));
        return StageResult.pass(STAGE_ADMITTED,
                "留观超时收住院：" + bed.path("wardName").asText("") + " " + bed.path("bedNo").asText(""), r);
    }

    /**
     * 这条急诊该由谁来操作：优先用登记时派给的那位医生本人。
     *
     * <p>接诊接口认「号主医生」，派单派给了 A，B 去接会被判「已由他人接诊」。
     * 多医生轮转之后，每个患者必须回到自己的医生会话；找不到本人才退回任意急诊医生。
     */
    private RoleSession doctorOf(Visit v) {
        RoleSession mine = pool.erDoctorByEmployeeId(v.doctorId);
        if (mine == null && v.doctorId > 0) {
            mine = pool.loginErDoctorByEmployeeId(v.doctorId, v.deptId);
        }
        return mine != null ? mine : pool.oneForDept("erdoctor", v.deptId);
    }

    /**
     * 入院登记补「主治医师」= 落地病区医师工号。
     *
     * <p>不传时 HIS 会把当前登录的急诊医师设成主管；急诊医师只持急诊权限码，
     * 患者住进病区后所有住院写动作（出院预审草稿、出院评估签名、文书保存）都会 403。
     * 取不到病区医师就留空，让 HIS 走它自己的兜底，不硬塞一个错的人。
     */
    private void attachWardDoctor(ObjectNode body, JsonNode bed) {
        long deptId = bed.path("deptId").asLong(0);
        if (pool == null || deptId <= 0) {
            return;
        }
        RoleSession wardDoctor = pool.loginDoctorForDept(deptId);
        if (wardDoctor != null && wardDoctor.employeeId() > 0) {
            body.put("admitDoctorId", wardDoctor.employeeId());
        }
    }

    // ── 选床 ───────────────────────────────────────────────────

    /**
     * 找一张空闲床：留观只进急诊病区；转住院在「收得下这位患者」的专科病区里按空床数加权抽。
     *
     * <p>以前转住院取的是「第一个有空床的病区」，结果踝关节扭伤、过敏性皮炎的成年人被收进
     * 新生儿科一病区——病区与诊断、年龄全对不上。现在年龄/性别卡不过去的病区直接不参与。
     */
    private JsonNode freeBed(String token, boolean observation, int ageYears, int ageDays, int gender,
                            String erDiagnosis) {
        CallResult wards = http.get("/emergency/wardSelectList", token);
        if (wards.bizCode() != 200 || !wards.data().isArray()) {
            return null;
        }
        List<JsonNode> list = new java.util.ArrayList<>();
        wards.data().forEach(list::add);
        if (observation) {
            // 留观床只在急诊内科/外科/儿科病区里找，并且要收得下这位患者：
            // 以前不看年龄直接取第一张空床，81 岁心衰老人被塞进急诊儿科二病区
            for (JsonNode ward : list) {
                long deptId = ward.path("deptId").asLong(0);
                boolean erWard = deptId == 19580048L || deptId == 19580049L || deptId == 19580051L;
                if (!erWard) {
                    continue;
                }
                if (!WardPicker.fits(ward.path("deptName").asText(""), ageYears, ageDays, gender)) {
                    continue;
                }
                JsonNode bed = firstFreeBed(token, ward.path("wardId").asLong(0));
                if (bed != null) {
                    return bed;
                }
            }
            return null;
        }
        // 转住院：先按急诊诊断对应到科室（结石不该收进神经内科），
        // 该科室没有空床或收不下这个年龄性别，再退回「只按年龄性别合适」的病区里抽
        List<JsonNode> pool = list;
        String hint = deptHintOf(erDiagnosis);
        if (hint != null) {
            List<JsonNode> preferred = new java.util.ArrayList<>();
            for (JsonNode ward : list) {
                if (ward.path("deptName").asText("").contains(hint)) {
                    preferred.add(ward);
                }
            }
            if (!preferred.isEmpty()) {
                pool = preferred;
            }
        }
        for (int i = 0; i < 12 && !pool.isEmpty(); i++) {
            JsonNode ward = WardPicker.pickFitting(pool, ageYears, ageDays, gender);
            if (ward == null) {
                break;
            }
            pool.remove(ward);
            JsonNode bed = firstFreeBed(token, ward.path("wardId").asLong(0));
            if (bed != null) {
                // 把病区所属科室带回去：转住院时的入院诊断要按落地科室取，
                // 不能拿急诊预检的「急诊待查」直接进病案首页
                if (bed instanceof com.fasterxml.jackson.databind.node.ObjectNode on) {
                    on.put("deptName", ward.path("deptName").asText(""));
                }
                return bed;
            }
        }
        return null;
    }

    private JsonNode firstFreeBed(String token, long wardId) {
        if (wardId <= 0) {
            return null;
        }
        CallResult beds = http.get("/emergency/bedSelectList?wardId=" + wardId + "&bedStatus=1", token);
        if (beds.bizCode() != 200 || !beds.data().isArray() || beds.data().isEmpty()) {
            return null;
        }
        for (JsonNode bed : beds.data()) {
            if (bed.path("bedStatus").asInt(0) == 1) {
                return bed;
            }
        }
        return null;
    }

    /**
     * 回填一个「过去 N 天」的入院时点。
     *
     * <p>急诊收住院不是登记这一刻才住进来的：先在抢救室/留观区处置过一阵，才办住院登记。
     * 不把入院时间往前拨，住院天数恒为 0~1 天，床日费、平均住院日、出院统计全部失真。
     */
    private static String backdatedAdmitTime(int minDays, int maxDays) {
        int span = Math.max(1, maxDays - minDays + 1);
        int days = minDays + SimRand.r().nextInt(span);
        int hours = 1 + SimRand.r().nextInt(8);
        return LocalDateTime.now().minusDays(days).minusHours(hours).format(TS);
    }

    // ── 生成临床内容（分级相关的确定性配比） ────────────────────
    /** 分级抽样：I 3% / II 12% / III 55% / IV 30%。 */
    public static int pickLevel(double l1, double l2, double l3) {
        double r = SimRand.r().nextDouble();
        if (r < l1) {
            return 1;
        }
        if (r < l1 + l2) {
            return 2;
        }
        if (r < l1 + l2 + l3) {
            return 3;
        }
        return 4;
    }

    /** 主诉按级别取：I/II 级是致命性主诉，IV 级是能自己走进来的小问题。 */
    public static String chiefComplaintOf(int level) {
        List<String> pool = switch (level) {
            case 1 -> List.of("突发意识不清 10 分钟", "胸痛伴大汗、濒死感 30 分钟", "车祸伤后呼之不应",
                    "呼吸困难、口唇发绀 1 小时", "抽搐持续不止");
            case 2 -> List.of("压榨性胸痛 1 小时，向左肩放射", "突发右侧肢体无力、言语不清 2 小时",
                    "高处坠落致左下肢畸形、疼痛", "持续性上腹痛伴呕吐 6 小时", "高热 39.8℃ 伴寒战、精神差",
                    "夜间阵发性呼吸困难、不能平卧 2 天");
            case 3 -> List.of("发热 3 天，咳嗽咳痰", "右下腹痛 8 小时", "头晕伴恶心呕吐 1 天",
                    "腰部绞痛向会阴放射 2 小时", "腹泻 5 次伴轻度脱水");
            default -> List.of("右踝扭伤 2 小时", "全身皮疹伴瘙痒 1 天", "咽痛 2 天", "手指割伤，要求换药",
                    "血压偏高，要求复测");
        };
        return pool.get(SimRand.r().nextInt(pool.size()));
    }

    /** 初步诊断跟着主诉走，别出现「扭伤」配「急性心梗」这种自相矛盾的组合。 */
    public static String diagnosisOf(String complaint) {
        // 心衰是急诊最常见的危重收治来源：端坐呼吸/夜间阵发性呼吸困难/下肢水肿加重，不是「待查」
        if (complaint.contains("不能平卧") || complaint.contains("阵发性呼吸困难") || complaint.contains("水肿加重")) {
            return "急性心力衰竭";
        }
        if (complaint.contains("胸痛")) {
            return "急性冠脉综合征待排";
        }
        if (complaint.contains("肢体无力") || complaint.contains("言语不清")) {
            return "急性脑血管病";
        }
        if (complaint.contains("坠落") || complaint.contains("车祸") || complaint.contains("畸形")) {
            return "多发伤待排";
        }
        if (complaint.contains("意识不清") || complaint.contains("抽搐")) {
            return "意识障碍查因";
        }
        if (complaint.contains("呼吸困难")) {
            return "急性呼吸衰竭";
        }
        if (complaint.contains("腹痛")) {
            return "急腹症";
        }
        if (complaint.contains("发热")) {
            return "发热待查";
        }
        if (complaint.contains("绞痛")) {
            return "泌尿系结石";
        }
        if (complaint.contains("头晕")) {
            return "眩晕综合征";
        }
        if (complaint.contains("扭伤")) {
            return "踝关节扭伤";
        }
        if (complaint.contains("皮疹")) {
            return "过敏性皮炎";
        }
        if (complaint.contains("咽痛")) {
            return "急性咽炎";
        }
        if (complaint.contains("割伤")) {
            return "手部开放性伤口";
        }
        return "急诊待查";
    }

    /** 急诊诊断 → 收治科室关键词：转住院时先往这个科送，送不进去再退回通用抽签。 */
    private static String deptHintOf(String diagnosis) {
        if (diagnosis == null || diagnosis.isBlank()) {
            return null;
        }
        if (diagnosis.contains("冠脉") || diagnosis.contains("心肌") || diagnosis.contains("心力衰竭")) {
            return "心血管内科";
        }
        if (diagnosis.contains("脑血管") || diagnosis.contains("意识障碍") || diagnosis.contains("眩晕")) {
            return "神经内科";
        }
        if (diagnosis.contains("多发伤") || diagnosis.contains("开放性") || diagnosis.contains("扭伤")) {
            return "骨科";
        }
        if (diagnosis.contains("呼吸衰竭")) {
            return "重症医学科";
        }
        if (diagnosis.contains("急腹症")) {
            return "普通外科";
        }
        if (diagnosis.contains("结石")) {
            return "泌尿外科";
        }
        if (diagnosis.contains("发热") || diagnosis.contains("肺炎")) {
            return "呼吸内科";
        }
        if (diagnosis.contains("皮炎") || diagnosis.contains("皮疹")) {
            return "皮肤科";
        }
        if (diagnosis.contains("咽炎")) {
            return "耳鼻咽喉科";
        }
        return null;
    }

    /** 绿色通道由主诉关键词命中，和 HIS 分诊台同一套口径（胸痛/卒中/创伤）。 */
    public static String greenChannelOf(String complaint) {
        if (complaint.contains("胸痛") || complaint.contains("胸闷")) {
            return "胸痛中心";
        }
        if (complaint.contains("肢体无力") || complaint.contains("言语不清") || complaint.contains("意识不清")) {
            return "卒中中心";
        }
        if (complaint.contains("坠落") || complaint.contains("车祸") || complaint.contains("畸形")
                || complaint.contains("割伤")) {
            return "创伤中心";
        }
        return "无";
    }

    /** 生命体征 JSON（HIS 侧按同一份数据算 MEWS，仿真不自己算分）。 */
    public static String vitalsOf(int level) {
        Random r = SimRand.r();
        int spo2;
        int sbp;
        int dbp;
        int pulse;
        int rr;
        double temp;
        switch (level) {
            case 1 -> {
                spo2 = r.nextInt(82, 91);
                sbp = r.nextInt(70, 91);
                dbp = r.nextInt(40, 56);
                pulse = r.nextInt(122, 156);
                rr = r.nextInt(27, 35);
                temp = 36.0 + r.nextDouble(0, 2.5);
            }
            case 2 -> {
                spo2 = r.nextInt(89, 95);
                sbp = r.nextInt(88, 106);
                dbp = r.nextInt(52, 66);
                pulse = r.nextInt(104, 132);
                rr = r.nextInt(22, 28);
                temp = 36.0 + r.nextDouble(0, 3.5);
            }
            case 3 -> {
                spo2 = r.nextInt(94, 99);
                sbp = r.nextInt(108, 152);
                dbp = r.nextInt(64, 92);
                pulse = r.nextInt(78, 112);
                rr = r.nextInt(16, 23);
                temp = 36.2 + r.nextDouble(0, 2.6);
            }
            default -> {
                spo2 = r.nextInt(96, 100);
                sbp = r.nextInt(108, 138);
                dbp = r.nextInt(66, 86);
                pulse = r.nextInt(62, 92);
                rr = r.nextInt(14, 20);
                temp = 36.2 + r.nextDouble(0, 1.0);
            }
        }
        int pain = switch (level) {
            case 1 -> r.nextInt(6, 11);
            case 2 -> r.nextInt(5, 10);
            case 3 -> r.nextInt(2, 7);
            default -> r.nextInt(0, 4);
        };
        ObjectNode v = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        v.put("temperature", Math.round(temp * 10) / 10.0);
        v.put("pulse", pulse);
        v.put("respiratory", rr);
        v.put("systolic", sbp);
        v.put("diastolic", dbp);
        v.put("spo2", spo2);
        v.put("painScore", pain);
        return v.toString();
    }

    public static int consciousnessOf(int level) {
        Random r = SimRand.r();
        return switch (level) {
            case 1 -> r.nextInt(3, 5);
            case 2 -> r.nextInt(1, 3);
            default -> 1;
        };
    }

    public static String zoneOf(int level) {
        if (level <= 2) {
            return "红区";
        }
        return level == 3 ? "黄区" : "绿区";
    }

    public static String levelLabel(int level) {
        return switch (level) {
            case 1 -> "I级濒危";
            case 2 -> "II级危重";
            case 3 -> "III级急症";
            default -> "IV级非急症";
        };
    }

    private static long parseLong(String v) {
        try {
            return Long.parseLong(v == null ? "0" : v.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}