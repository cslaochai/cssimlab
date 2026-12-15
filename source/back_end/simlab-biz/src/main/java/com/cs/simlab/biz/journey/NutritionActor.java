package com.cs.simlab.biz.journey;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 营养科链路的阶段动作执行器（纯动作，不含调度与留痕）。
 *
 * <p>链路的每一步都对应 HIS 里一个真实岗位的操作，用该岗位的 token 调：
 * <ul>
 *   <li>NRS2002 筛查登记 —— 病区护士（ipd:nutrition:screenEdit，本科室数据范围）</li>
 *   <li>营养会诊发起 —— 病区护士长（ipd:nutrition:consultApply 只授给 10021）</li>
 *   <li>会诊应答/完成、膳食方案接收/退回、订餐生成与配餐签收、营养指标 —— 营养师（10031，全院）</li>
 *   <li>膳食方案登记/停餐 —— 病区护士或护士长（ipd:diet:edit）</li>
 *   <li>双向转诊登记/确认/完成 —— 门诊办管理员（10035）</li>
 * </ul>
 *
 * <p>本类只负责「像人一样点一次」。推不推进、推哪一步由 web 层状态机决定；
 * 业务事实（筛查有没有做、方案是什么状态、餐送到哪一步）一律回读 HIS，不在仿真侧另存一份。
 */
public final class NutritionActor {

    private static final Logger log = LoggerFactory.getLogger(NutritionActor.class);

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final ObjectMapper OM = new ObjectMapper();

    private final JsonHttp http;

    public NutritionActor(JsonHttp http) {
        this.http = http;
    }

    /**
     * 一步动作的结果。
     *
     * @param ok        业务码 200
     * @param step      动作标识（看板与留痕用，如 SCREEN / DIET_CONFIRM / MEAL_SIGN）
     * @param message   失败原因或成功摘要，直接展示给人看
     * @param httpStatus HTTP 状态码，403/400 这类要区分「没权限」和「入参不合法」
     * @param bizCode   HIS 响应体里的 code
     * @param ms        耗时
     * @param data      响应体 data，调用方取 id、条数这类值
     */
    public record Act(boolean ok, String step, String message, Integer httpStatus, Integer bizCode,
                      long ms, JsonNode data) {
        public long id(String field) {
            return data == null ? 0 : data.path(field).asLong(0);
        }

        public int count(String field) {
            return data == null ? 0 : data.path(field).asInt(0);
        }
    }

    // ── 营养风险筛查 ────────────────────────────────────────

    /** 该住院单已有的筛查记录，按时间倒序（HIS 侧已排好）。 */
    public List<JsonNode> screenList(String token, long admissionId) {
        return records(http.get("/patient/inpatient/nutrition/screenListByAdmission?admissionId=" + admissionId, token));
    }

    /**
     * NRS2002 筛查登记。
     *
     * @param i24h 入院 24 小时内筛查（screenSource=1）还是复筛（2）
     */
    public Act screen(String token, long admissionId, int impair, int severity, int ageScore,
                      double heightCm, double weightKg, double lossPercent, int i24h) {
        ObjectNode b = OM.createObjectNode();
        b.put("admissionId", admissionId);
        b.put("screenType", 1);
        b.put("impairScore", impair);
        b.put("severityScore", severity);
        b.put("ageScore", ageScore);
        b.put("totalScore", impair + severity + ageScore);
        b.put("heightCm", round1(heightCm));
        b.put("weightKg", round1(weightKg));
        b.put("weightLossPercent", round1(lossPercent));
        b.put("screenSource", i24h);
        b.put("screenTime", LocalDateTime.now().format(TS));
        b.put("remark", i24h == 1 ? "入院24小时内完成营养风险筛查" : "住院期间营养风险复筛");
        return act("SCREEN", "/patient/inpatient/nutrition/screenUpsert", token, b);
    }

    // ── 膳食医嘱（膳食方案）────────────────────────────────

    /** 该住院单的膳食方案（含已停止的，按创建时间倒序）。 */
    public List<JsonNode> planList(String token, long admissionId) {
        return records(http.get("/patient/inpatient/diet/planListByAdmission?admissionId=" + admissionId, token));
    }

    /**
     * 营养科工作台的「待接收」清单。
     *
     * <p>营养师的数据范围是全院（data_scope=1），工作台按 confirmStatus 过滤而不是按病区名单，
     * 医嘱校对派生出来的方案就是这样流到营养科手上的。
     */
    public List<JsonNode> pendingPlans(String token) {
        return records(pendingPlansCall(token));
    }

    // ── 营养会诊 ────────────────────────────────────────────

    /**
     * 营养科的会诊待办清单（consultCategory=2 营养会诊，按状态过滤）。
     *
     * <p>营养师的数据范围是全院，工作台按「待应答 / 已应答未完成」拉待办，
     * 不依赖病区状态机把患者一个个推过来。
     */
    public CallResult consultTodoCall(String token, int consultStatus) {
        ObjectNode b = OM.createObjectNode();
        b.put("consultCategory", 2);
        b.put("consultStatus", consultStatus);
        b.put("pageNum", 1);
        b.put("pageSize", 30);
        return http.post("/patient/inpatient/nutrition/consultListPage", token, b.toString());
    }

    /** 待接收清单的原始返回（状态机据此判断接口是否通、总数是多少）。 */
    public CallResult pendingPlansCall(String token) {
        ObjectNode b = OM.createObjectNode();
        b.put("confirmStatus", 0);
        b.put("pageNum", 1);
        b.put("pageSize", 50);
        return http.post("/patient/inpatient/diet/planListPage", token, b.toString());
    }

    /** 登记膳食方案：护士/护士长按筛查结论与病情下达膳食医嘱。 */
    public Act dietPlan(String token, long admissionId, String dietCode, String remark) {
        ObjectNode b = OM.createObjectNode();
        b.put("admissionId", admissionId);
        b.put("dietCode", dietCode);
        b.put("startTime", LocalDateTime.now().format(TS));
        b.put("remark", remark);
        return act("DIET_PLAN", "/patient/inpatient/diet/planUpsert", token, b);
    }

    /**
     * 改膳食方案的饮食类型（带 id 的 planUpsert）。
     *
     * <p>营养科接到会诊后按病情调整饮食类型是常规动作：医嘱派生出来的方案只认医嘱原文，
     * 糖尿病人的「普通饮食」要由营养师改成「糖尿病饮食」，食堂才知道做什么饭。
     */
    public Act dietAdjust(String token, long planId, long admissionId, String dietCode, String remark) {
        ObjectNode b = OM.createObjectNode();
        b.put("id", planId);
        b.put("admissionId", admissionId);
        b.put("dietCode", dietCode);
        b.put("startTime", LocalDateTime.now().format(TS));
        b.put("remark", remark);
        return act("DIET_ADJUST", "/patient/inpatient/diet/planUpsert", token, b);
    }

    /** 营养科接收或退回（退回必须写原因，HIS 侧强校验）。 */
    public Act dietConfirm(String token, long planId, boolean accept, String rejectReason) {
        ObjectNode b = OM.createObjectNode();
        ArrayNode ids = b.putArray("ids");
        ids.add(planId);
        b.put("accept", accept);
        if (!accept) {
            b.put("rejectReason", rejectReason);
        }
        return act(accept ? "DIET_ACCEPT" : "DIET_REJECT", "/patient/inpatient/diet/planConfirm", token, b);
    }

    /** 停餐：拒食、检查禁食、转出病区。 */
    public Act dietStop(String token, long planId, String reason) {
        ObjectNode b = OM.createObjectNode();
        b.put("id", planId);
        b.put("stopTime", LocalDateTime.now().format(TS));
        b.put("reason", reason);
        return act("DIET_STOP", "/patient/inpatient/diet/planStop", token, b);
    }

    // ── 订餐配送 ────────────────────────────────────────────

    /** 生成当日餐单：只给「执行中 + 口服」且仍在院的方案配餐，已生成的不重复。 */
    public Act mealGenerate(String token, LocalDate date) {
        ObjectNode b = OM.createObjectNode();
        b.put("mealDate", date.format(DATE));
        b.put("overwrite", false);
        return act("MEAL_GENERATE", "/patient/inpatient/diet/mealGenerate", token, b);
    }

    /** 当日餐单（一页取尽：一天的餐单量在几百条以内）。 */
    public List<JsonNode> mealList(String token, LocalDate date) {
        ObjectNode b = OM.createObjectNode();
        b.put("pageNum", 1);
        b.put("pageSize", 500);
        b.put("mealDate", date.format(DATE));
        return records(http.post("/patient/inpatient/diet/mealListPage", token, b.toString()));
    }

    /** 餐单状态推进：1 已配餐 / 2 已配送 / 3 已签收。 */
    public Act mealStatus(String token, List<Long> ids, int target, String dish, String signBy) {
        ObjectNode b = OM.createObjectNode();
        ArrayNode arr = b.putArray("ids");
        ids.forEach(arr::add);
        b.put("deliverStatus", target);
        if (dish != null && !dish.isBlank()) {
            b.put("dishContent", dish);
        }
        if (signBy != null && !signBy.isBlank()) {
            b.put("signBy", signBy);
        }
        return act("MEAL_" + target, "/patient/inpatient/diet/mealStatus", token, b);
    }

    // ── 营养会诊 ────────────────────────────────────────────

    public List<JsonNode> consultList(String token, long admissionId) {
        ObjectNode b = OM.createObjectNode();
        b.put("pageNum", 1);
        b.put("pageSize", 10);
        b.put("admissionId", admissionId);
        return records(http.post("/patient/inpatient/nutrition/consultListPage", token, b.toString()));
    }

    /** 护士长发起营养会诊（consultCategory=2 营养会诊；急会诊 30 分钟必须应答）。 */
    public Act consultApply(String token, long admissionId, long toDeptId, long doctorId,
                           String reason, boolean urgent) {
        ObjectNode b = OM.createObjectNode();
        b.put("admissionId", admissionId);
        b.put("toDeptId", toDeptId);
        b.put("consultType", 2);
        b.put("isUrgent", urgent ? 1 : 0);
        if (doctorId > 0) {
            b.put("doctorId", doctorId);
        }
        b.put("reason", reason);
        return act("CONSULT_APPLY", "/patient/inpatient/nutrition/consultApply", token, b);
    }

    /** 营养科接诊。 */
    public Act consultAccept(String token, long consultationId, String remark) {
        ObjectNode b = OM.createObjectNode();
        b.put("consultationId", consultationId);
        b.put("remark", remark);
        return act("CONSULT_ACCEPT", "/patient/inpatient/nutrition/consultAccept", token, b);
    }

    /** 营养科完成会诊：必须给结论，没有结论的「已完成」在病历上等于没发生。 */
    public Act consultFinish(String token, long consultationId, String conclusion) {
        ObjectNode b = OM.createObjectNode();
        b.put("consultationId", consultationId);
        b.put("conclusion", conclusion);
        // consultTime 不传：DTO 是 LocalDateTime，HIS 侧没填就取当前时间，自己拼字符串反而过不了反序列化。
        return act("CONSULT_FINISH", "/patient/inpatient/nutrition/consultFinish", token, b);
    }

    // ── 营养指标监测 ────────────────────────────────────────

    /** 生成月度营养指标（scopeType 1 全院 / 2 分科室）。 */
    public Act generateStats(String token, String statMonth, int scopeType) {
        ObjectNode b = OM.createObjectNode();
        b.put("statMonth", statMonth);
        b.put("scopeType", scopeType);
        return act("STATS_" + scopeType, "/patient/inpatient/nutrition/generateStats", token, b);
    }

    // ── 双向转诊 ────────────────────────────────────────────

    /** 转诊单列表（按状态过滤，用于确认/完成/取消的回读对账）。 */
    public List<JsonNode> referralList(String token, Integer status) {
        ObjectNode b = OM.createObjectNode();
        b.put("pageNum", 1);
        b.put("pageSize", 50);
        if (status != null) {
            b.put("referralStatus", status);
        }
        return records(http.post("/patient/referral/listPage", token, b.toString()));
    }

    /**
     * 登记转诊单。
     *
     * @param direction 1 上转（转上级医院） 2 下转（转基层/社区）
     */
    public Act referralCreate(String token, long patientId, long admissionId, long fromDeptId,
                              String toHospital, int direction, String reason, String diagnosis,
                              String contactPhone) {
        ObjectNode b = OM.createObjectNode();
        b.put("patientId", patientId);
        if (admissionId > 0) {
            b.put("admissionId", admissionId);
        }
        b.put("fromDeptId", fromDeptId);
        b.put("toHospital", toHospital);
        b.put("direction", direction);
        b.put("reason", reason);
        b.put("diagnosis", diagnosis);
        b.put("contactPhone", contactPhone);
        return act("REFERRAL_CREATE", "/patient/referral/create", token, b);
    }

    /** 门诊办确认转诊。 */
    public Act referralAudit(String token, long referralId, String remark) {
        ObjectNode b = OM.createObjectNode();
        b.put("referralId", referralId);
        b.put("auditRemark", remark);
        return act("REFERRAL_AUDIT", "/patient/referral/audit", token, b);
    }

    /** 完成转诊（患者已在对方机构就诊）。 */
    public Act referralFinish(String token, long referralId, String remark) {
        ObjectNode b = OM.createObjectNode();
        b.put("referralId", referralId);
        b.put("finishRemark", remark);
        return act("REFERRAL_FINISH", "/patient/referral/finish", token, b);
    }

    /** 取消转诊（家属放弃 / 对方机构无床）。 */
    public Act referralCancel(String token, long referralId, String reason) {
        ObjectNode b = OM.createObjectNode();
        b.put("referralId", referralId);
        b.put("cancelReason", reason);
        return act("REFERRAL_CANCEL", "/patient/referral/cancel", token, b);
    }

    // ── 内部 ────────────────────────────────────────────────

    private Act act(String step, String path, String token, ObjectNode body) {
        long t0 = System.currentTimeMillis();
        CallResult r = http.post(path, token, body.toString());
        long ms = System.currentTimeMillis() - t0;
        boolean ok = r.bizCode() == 200;
        if (!ok) {
            log.debug("{} 失败 path={} http={} code={} msg={}", step, path, r.httpStatus(), r.bizCode(), r.message());
        }
        return new Act(ok, step, ok ? "ok" : r.message(), r.httpStatus(), r.bizCode(), ms, r.data());
    }

    /** 列表接口的 records：分页返回取 data.records，直接返回数组就用 data 本身。 */
    private static List<JsonNode> records(CallResult r) {
        List<JsonNode> out = new ArrayList<>();
        if (r.bizCode() != 200 || r.data() == null) {
            return out;
        }
        JsonNode d = r.data();
        JsonNode arr = d.isArray() ? d : d.path("records");
        if (arr.isArray()) {
            arr.forEach(out::add);
        }
        return out;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
