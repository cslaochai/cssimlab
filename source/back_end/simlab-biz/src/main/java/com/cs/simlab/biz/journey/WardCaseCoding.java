package com.cs.simlab.biz.journey;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.common.util.SimRand;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 病案首页的「其他诊断 + 手术操作 + 入院病情」造数：主诊断之外那一半。
 *
 * <p>只写主诊断的病案首页在 DRG 侧是废数据：CC/MCC 只从<b>其他诊断</b>判，
 * 没有其他诊断，病例永远落在不带 CC/MCC 的基础组，权重低一档、清单报盘也没有 CC/MCC 段。
 * 这里的表按主诊断的大类（ICD 首字母章节）配常见合并症与对应术式，全部取
 * HIS 里「医保贯标已验证 + CHS-DRG 2.0 的 CC/MCC 目录命中」的编码：
 * 编码员不会看到一条查不到贯标码的假诊断，DRG 分组也不会因为编码不在目录里判成 NONE。
 *
 * <p>三条口径，改表前先看：
 * <ol>
 *   <li><b>合并症不是并发症</b>：骨质疏松、低蛋白、低钾、后遗症这类入院时已存在，入院病情记 1-有；
 *       心功能不全、呼吸衰竭、脓毒症属院内进展，记 4-无。乱填入院病情，医保端「入院病情与前次就诊不符」直接退回。</li>
 *   <li><b>儿科不造 CC/MCC</b>：18 岁以下不写其他诊断——真实病案里儿童极少按成人 CC/MCC 目录判。</li>
 *   <li><b>术式必须跟主诊断对得上</b>：胆囊结石不给剖宫产，股骨颈骨折不给阑尾切除。
 *       手术表里的编码都在 biz_drg_set 里挂着 ADRG，分组才走得到手术组。</li>
 * </ol>
 *
 * <p>写入口只有病案首页整表保存（{@code /patient/inpatient/summary/save}）：它整表替换诊断与手术，
 * 所以必须先读详情、把已有主诊断带上，否则主诊断会被这次保存顺手删掉。
 */
public final class WardCaseCoding {

    private static final Logger log = LoggerFactory.getLogger(WardCaseCoding.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 成人线：18 岁以内不造其他诊断。 */
    private static final int ADULT_DAYS = 18 * 365;

    private WardCaseCoding() {
    }

    /** 一条其他诊断：编码 + 名称 + 入院病情（1-有 2-临床未确定 3-情况不明 4-无）。 */
    public record Dx(String code, String name, int admitCondition) {
    }

    /** 一条手术操作：编码 + 名称 + 级别 + 切口等级 + 麻醉方式 + 入院后第几天做。 */
    public record Op(String code, String name, int level, int incision, int anesthesia, int dayOffset) {
    }

    /** 本次要补的内容；两个列表都可能为空。 */
    public record Plan(List<Dx> others, List<Op> opers) {
        public boolean isEmpty() {
            return others.isEmpty() && opers.isEmpty();
        }
    }

    // ── 合并症表：主诊断 ICD 首字母（或两位前缀）→ 候选 ──────────────────────
    // 编码全部来自 sys_icd_mapping(verified=1) ∩ biz_drg_ccmcc(chs-drg-2.0)，级别在括号里标了
    private static final Map<String, List<Dx>> COMORBID = new LinkedHashMap<>();

    static {
        // 呼吸系统：肺炎/慢阻肺/哮喘 → 营养与电解质是住院最常见的两条 CC，心衰是转 ICU 的那条 MCC
        put("J", dx("E77.801", "低蛋白血症", 1), dx("E87.600", "低钾血症", 1),
                dx("I50.900x002", "心功能不全", 4));
        // 心血管：心梗/心绞痛/心衰/房颤 → 低钾（利尿剂）、低蛋白，进展成呼衰是 MCC
        put("I2", dx("E87.600", "低钾血症", 1), dx("E77.801", "低蛋白血症", 1),
                dx("J96.100", "慢性呼吸衰竭", 4));
        put("I4", dx("E87.600", "低钾血症", 1), dx("E77.801", "低蛋白血症", 1),
                dx("J96.100", "慢性呼吸衰竭", 4));
        put("I5", dx("E87.600", "低钾血症", 1), dx("E77.801", "低蛋白血症", 1),
                dx("J96.100", "慢性呼吸衰竭", 4));
        // 脑血管：脑梗 → 低蛋白（吞咽障碍）、后遗症按既往史
        put("I6", dx("E77.801", "低蛋白血症", 1), dx("E87.600", "低钾血症", 1),
                dx("I50.900x002", "心功能不全", 4));
        // 骨科：骨折 → 骨质疏松是根因，低蛋白影响愈合，高龄合并心功能不全
        put("S", dx("M81.900", "骨质疏松", 1), dx("E77.801", "低蛋白血症", 1),
                dx("I50.900x002", "心功能不全", 4));
        // 消化/肝胆：禁食 → 低钾，消耗 → 低蛋白
        put("K2", dx("E87.600", "低钾血症", 1), dx("E77.801", "低蛋白血症", 1));
        put("K7", dx("E77.801", "低蛋白血症", 1), dx("E87.600", "低钾血症", 1));
        put("K8", dx("E87.600", "低钾血症", 1), dx("E77.801", "低蛋白血症", 1));
        put("K9", dx("E87.600", "低钾血症", 1), dx("E77.801", "低蛋白血症", 1));
        // 肿瘤：消耗性低蛋白 + 老年骨质疏松
        put("C", dx("E77.801", "低蛋白血症", 1), dx("M81.900", "骨质疏松", 1));
        // 妇科：低蛋白 + 肝囊肿（体检常见，不改变主诊断）
        put("D2", dx("E77.801", "低蛋白血症", 1), dx("K76.811", "肝囊肿", 1));
        put("N", dx("E77.801", "低蛋白血症", 1), dx("K76.811", "肝囊肿", 1));
        // 产科：妊娠期低蛋白、低钾（补液/止吐后）
        put("O", dx("E77.801", "低蛋白血症", 1), dx("E87.600", "低钾血症", 1));
        // 内分泌：骨质疏松与低蛋白是长期代谢病的伴发项
        put("E", dx("M81.900", "骨质疏松", 1), dx("E77.801", "低蛋白血症", 1));
        put("G", dx("G47.300x001", "睡眠呼吸暂停低通气综合征", 1), dx("E87.600", "低钾血症", 1));
        put("F", dx("G47.300x001", "睡眠呼吸暂停低通气综合征", 1), dx("E77.801", "低蛋白血症", 1));
        // ICU：脓毒症/呼吸衰竭本身是主诊断时，MCC 走院内进展
        put("A4", dx("I50.900x002", "心功能不全", 4), dx("J96.000", "急性呼吸衰竭", 4));
        put("J96", dx("I50.900x002", "心功能不全", 4), dx("E77.801", "低蛋白血症", 1));
        // 兜底：不认识的病种只给两条最普通的 CC，宁少不乱
        put("*", dx("E77.801", "低蛋白血症", 1), dx("E87.600", "低钾血症", 1));
    }

    // ── 手术表：主诊断两位/三位前缀 → 主手术 ────────────────────────────────
    // 编码全部在 biz_drg_set 里挂着 OP_* 规则集（分组走得到手术组），且贯标已核对
    private static final Map<String, Op> OPER = new LinkedHashMap<>();

    static {
        oper("K80", new Op("51.2300", "腹腔镜下胆囊切除术", 3, 2, 1, 2));
        oper("D25", new Op("68.2901", "子宫肌瘤切除术", 3, 2, 1, 2));
        oper("S72", new Op("81.5100", "全髋关节置换", 4, 1, 1, 3));
        oper("O47", new Op("74.1x01", "剖宫产术，子宫下段横切口", 3, 2, 2, 1));
        oper("O42", new Op("74.1x01", "剖宫产术，子宫下段横切口", 3, 2, 2, 1));
        oper("E04", new Op("06.2x00", "单侧甲状腺叶切除术", 3, 1, 1, 2));
        oper("K40", new Op("17.1300x001", "腹腔镜下经腹膜前腹股沟疝补片修补术（TAPP）", 3, 1, 1, 2));
        oper("I21", new Op("36.0700", "药物洗脱冠状动脉支架置入", 4, 0, 4, 1));
        oper("I20", new Op("36.0700", "药物洗脱冠状动脉支架置入", 4, 0, 4, 2));
        oper("I24", new Op("36.0700", "药物洗脱冠状动脉支架置入", 4, 0, 4, 1));
        oper("C16", new Op("43.5x03", "腹腔镜下胃大部切除伴食管-胃吻合术", 4, 2, 1, 3));
        oper("C18", new Op("17.3300", "腹腔镜右半结肠切除术", 4, 2, 1, 3));
        oper("C50", new Op("85.4500", "单侧根治性乳房切除术", 4, 1, 1, 2));
    }

    private static void put(String prefix, Dx... items) {
        COMORBID.put(prefix, List.of(items));
    }

    private static void oper(String prefix, Op op) {
        OPER.put(prefix, op);
    }

    private static Dx dx(String code, String name, int admitCondition) {
        return new Dx(code, name, admitCondition);
    }

    /**
     * 按主诊断给这次住院配其他诊断与手术。
     *
     * @param mainCode 主诊断 ICD（可带点，只取前几位匹配表）
     * @param ageDays  年龄（天）：18 岁以下不造其他诊断
     */
    public static Plan plan(String mainCode, int ageDays) {
        if (mainCode == null || mainCode.isBlank() || ageDays < ADULT_DAYS) {
            return new Plan(List.of(), List.of());
        }
        String code = mainCode.trim().toUpperCase();

        // 手术：病种命中就按 70% 做，术后其他诊断按手术科室走
        List<Op> opers = new ArrayList<>();
        Op op = matchOper(code);
        if (op != null && SimRand.r().nextInt(100) < 70) {
            opers.add(op);
        }

        List<Dx> candidates = matchComorbid(code);
        List<Dx> others = new ArrayList<>();
        if (!candidates.isEmpty()) {
            // 60% 的成人病例带并发症/合并症，其余保持单主诊断（真实病案也有干净的）
            int roll = SimRand.r().nextInt(100);
            int want = roll < 35 ? 0 : (roll < 85 ? 1 : 2);
            List<Dx> pool = new ArrayList<>(candidates);
            while (others.size() < want && !pool.isEmpty()) {
                others.add(pool.remove(SimRand.r().nextInt(pool.size())));
            }
        }
        return new Plan(others, opers);
    }

    private static Op matchOper(String code) {
        Op exact = OPER.get(code.length() >= 3 ? code.substring(0, 3) : code);
        if (exact != null) {
            return exact;
        }
        return OPER.get(code.substring(0, Math.min(2, code.length())));
    }

    private static List<Dx> matchComorbid(String code) {
        for (int len = Math.min(3, code.length()); len >= 1; len--) {
            List<Dx> hit = COMORBID.get(code.substring(0, len));
            if (hit != null) {
                return hit;
            }
        }
        List<Dx> fallback = COMORBID.get("*");
        return fallback == null ? List.of() : fallback;
    }

    /**
     * 把计划写进病案首页（整表保存，主诊断原样带上）。
     *
     * @return null 成功；非空为跳过/失败原因（只留痕，不阻断出院链路）
     */
    public static String write(JsonHttp http, RoleSession doctor, long admissionId, Plan plan,
                               LocalDateTime admitAt) {
        if (doctor == null || admissionId <= 0 || plan == null || plan.isEmpty()) {
            return null;
        }
        CallResult d = http.get("/patient/inpatient/detail?admissionId=" + admissionId, doctor.token());
        if (d.bizCode() != 200 || d.data() == null) {
            return "读病案首页失败：" + d.message();
        }
        return save(http, doctor, admissionId, d.data(), plan, admitAt);
    }
    /**
     * 只给住院 ID：读病案首页取主诊断，自行配计划再写（补数入口用）。
     *
     * @param ageDays 年龄（天）；未知传 -1，按成人处理
     * @return null 成功 / 跳过原因
     */
    public static String writeForAdmission(JsonHttp http, RoleSession doctor, long admissionId, int ageDays) {
        if (doctor == null || admissionId <= 0) {
            return null;
        }
        CallResult d = http.get("/patient/inpatient/detail?admissionId=" + admissionId, doctor.token());
        if (d.bizCode() != 200 || d.data() == null) {
            return "读病案首页失败：" + d.message();
        }
        JsonNode data = d.data();
        String mainCode = "";
        for (JsonNode n : data.path("diagnoses")) {
            if (n.path("diagType").asInt(0) == 1) {
                mainCode = n.path("icdCode").asText("");
                break;
            }
        }
        if (mainCode.isBlank()) {
            mainCode = data.path("summary").path("mainDiagnosisCode").asText("");
        }
        Plan plan = plan(mainCode, ageDays < 0 ? 30 * 365 : ageDays);
        if (plan.isEmpty()) {
            return "无可用合并症/术式";
        }
        return save(http, doctor, admissionId, data, plan, admitAtOf(data));
    }

    /** 主诊断体检结论：OK=有可用编码；MISSING=没有主诊断或编码为空；UNKNOWN=读不到（HIS 不可达/无权限），不能据此下结论。 */
    public enum MainDiagState { OK, MISSING, UNKNOWN }

    /**
     * 按诊断名称在 ICD-10 字典里解析出编码。
     *
     * <p>升级前入院的存量上下文只记了诊断名称，入院单与病案首页都只有名称、没有编码，
     * 而出院预审按编码查病种标准，于是一律驳回。名称反查字典按「同名精确命中 → 贯标码优先」取一条；
     * 编码粒度的差异（如「急性阑尾炎」K35 与 K35.9）不在这里猜，取 selectList 已按相关性排好序的第一条。
     *
     * @return 唯一可用编码；查不到返回空串（调用方不得拿名称硬造一个码）
     */
    public static String resolveIcdCode(JsonHttp http, RoleSession doctor, String name) {
        if (doctor == null || name == null || name.isBlank()) {
            return "";
        }
        String kw = java.net.URLEncoder.encode(name, java.nio.charset.StandardCharsets.UTF_8);
        CallResult r = http.get("/system/icd10/selectList?keyword=" + kw + "&limit=50", doctor.token());
        if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            return "";
        }
        List<String> std = new ArrayList<>();
        List<String> legacy = new ArrayList<>();
        for (JsonNode n : r.data()) {
            if (!name.equals(n.path("icdName").asText(""))) {
                continue;
            }
            String code = n.path("icdCode").asText("");
            if (code.isBlank()) {
                continue;
            }
            if (n.path("codeStd").asInt(0) == 1) {
                std.add(code);
            } else {
                legacy.add(code);
            }
        }
        // 医保贯标码优先：DRG 分组与清单报盘只认贯标码，历史缩写码同义但可能不在目录里判成 NONE
        if (!std.isEmpty()) {
            return std.get(0);
        }
        return legacy.isEmpty() ? "" : legacy.get(0);
    }

    /** 主诊断体检（只读）：读病案首页，看有没有 diag_type=1 且编码非空的主诊断。 */
    public static MainDiagState checkMainDiagnosis(JsonHttp http, RoleSession doctor, long admissionId) {
        if (doctor == null || admissionId <= 0) {
            return MainDiagState.UNKNOWN;
        }
        CallResult d = http.get("/patient/inpatient/detail?admissionId=" + admissionId, doctor.token());
        if (d.bizCode() != 200 || d.data() == null) {
            return MainDiagState.UNKNOWN;
        }
        for (JsonNode n : d.data().path("diagnoses")) {
            if (n.path("diagType").asInt(0) == 1 && !n.path("icdCode").asText("").isBlank()) {
                return MainDiagState.OK;
            }
        }
        return MainDiagState.MISSING;
    }

    /**
     * 补齐主诊断编码，返回体检结论。
     *
     * <p>能补就补（名称反查字典 → 写病案首页），补不动是「诊断本身不具体」（急诊待查、急腹症、
     * 多发伤待排这类），返回 MISSING 交人工明确诊断，不能拿一个不存在的码硬放行出院。
     */
    public static MainDiagState fixMainDiagnosis(JsonHttp http, RoleSession doctor, long admissionId,
                                                 String mainCode, String mainName) {
        MainDiagState state = checkMainDiagnosis(http, doctor, admissionId);
        if (state != MainDiagState.MISSING) {
            return state;
        }
        if (!repairMainDiagnosis(http, doctor, admissionId, mainCode, mainName)) {
            return MainDiagState.MISSING;
        }
        return checkMainDiagnosis(http, doctor, admissionId) == MainDiagState.OK
                ? MainDiagState.OK : MainDiagState.UNKNOWN;
    }

    /**
     * 补录病案首页主要诊断。
     *
     * <p>出院预审按主要诊断查病种标准，主诊断既不在入院记录、也不在诊断明细时，HIS 只能驳回，
     * 患者就永远出不了院。这里用仿真上下文里的诊断把首页主诊断补上（首页整表保存会连诊断明细
     * 一起写），已存在的其他诊断原样带上，不动手术段。
     *
     * <p>主诊断编码给空时按名称反查 ICD-10 字典补齐，仍查不到才认输。
     *
     * @param mainCode 主诊断 ICD；为空时按 mainName 反查字典，再退回首页已有的主诊断码
     * @return true = 补上并保存成功（调用方据此重试预审）
     */
    public static boolean repairMainDiagnosis(JsonHttp http, RoleSession doctor, long admissionId,
                                              String mainCode, String mainName) {
        if (doctor == null || admissionId <= 0) {
            return false;
        }
        CallResult d = http.get("/patient/inpatient/detail?admissionId=" + admissionId, doctor.token());
        if (d.bizCode() != 200 || d.data() == null) {
            return false;
        }
        JsonNode data = d.data();
        for (JsonNode n : data.path("diagnoses")) {
            if (n.path("diagType").asInt(0) == 1 && !n.path("icdCode").asText("").isBlank()) {
                // 已有主诊断，驳回原因不在这里，别乱改首页
                return false;
            }
        }
        String name = mainName != null && !mainName.isBlank()
                ? mainName : data.path("summary").path("mainDiagnosisName").asText("");
        String code = mainCode != null && !mainCode.isBlank() ? mainCode : "";
        if (code.isBlank()) {
            // 老上下文只带名称：按名称反查字典补编码，查不到再退回首页已存的码
            code = resolveIcdCode(http, doctor, name);
        }
        if (code.isBlank()) {
            code = data.path("summary").path("mainDiagnosisCode").asText("");
        }
        if (code.isBlank()) {
            return false;
        }

        ObjectNode body = http.mapper().createObjectNode();
        body.put("admissionId", admissionId);
        ArrayNode diags = body.putArray("diagnoses");
        ObjectNode main = diags.addObject();
        main.put("diagType", 1);
        main.put("icdCode", code);
        main.put("icdName", name);
        main.put("admitCondition", 1);
        for (JsonNode n : data.path("diagnoses")) {
            if (n.path("diagType").asInt(0) == 1 || n.path("icdCode").asText("").isBlank()) {
                continue;
            }
            ObjectNode row = diags.addObject();
            row.put("diagType", 2);
            row.put("icdCode", n.path("icdCode").asText(""));
            row.put("icdName", n.path("icdName").asText(""));
            int cond = n.path("admitCondition").asInt(0);
            row.put("admitCondition", cond > 0 ? cond : 1);
        }
        CallResult w = http.post("/patient/inpatient/summary/save", doctor.token(), body.toString());
        if (w.bizCode() != 200) {
            log.info("[case-coding] 补录主诊断被拒 admissionId={}：{}", admissionId, w.message());
            return false;
        }
        return true;
    }

    /** 入院时间取首页的入院时刻，取不到退回三天前（手术日期要落在住院期内）。 */
    private static LocalDateTime admitAtOf(JsonNode data) {
        String text = data.path("admission").path("admitTime").asText("");
        if (!text.isBlank()) {
            try {
                return LocalDateTime.parse(text.length() > 19 ? text.substring(0, 19) : text, TS);
            } catch (Exception ignored) {
                // 解析不了就用相对时间，不因为格式问题把整条补数打断
            }
        }
        return LocalDateTime.now().minusDays(3);
    }

    private static String save(JsonHttp http, RoleSession doctor, long admissionId, JsonNode data,
                               Plan plan, LocalDateTime admitAt) {
        JsonNode main = null;
        for (JsonNode n : data.path("diagnoses")) {
            if (n.path("diagType").asInt(0) == 1) {
                main = n;
                break;
            }
        }
        if (main == null || main.path("icdCode").asText("").isBlank()) {
            // 没有主诊断时不动：整表保存会把空列表写进去，等于把病案首页清空
            return "病案首页无主要诊断，跳过其他诊断造数";
        }
        for (JsonNode n : data.path("diagnoses")) {
            if (n.path("diagType").asInt(0) == 2) {
                // 已经造过就原样返回：仿真每轮都会走一遍出院，不能把医生后面手改的首页覆盖回去
                return "已有其他诊断，跳过";
            }
        }

        ObjectNode body = http.mapper().createObjectNode();
        body.put("admissionId", admissionId);
        ArrayNode diags = body.putArray("diagnoses");
        diags.add(reuseMainDiag(http, main));
        for (Dx item : plan.others()) {
            ObjectNode row = diags.addObject();
            row.put("diagType", 2);
            row.put("icdCode", item.code());
            row.put("icdName", item.name());
            row.put("admitCondition", item.admitCondition());
        }
        // 首页已经有手术行（手术闭环回写，apply_id 非空）时一律不碰手术：
        // 同名会撞「已由手术闭环回写」、另加一条主要手术会撞「主要手术只能 1 条」，
        // 整表保存是同一事务，一被拒连其他诊断一起回滚。
        // 连 operations 这个键都不放：dto.operations=null 才跳过整段，放空数组会把首页 is_surgery 刷成 0。
        if (plan.opers().isEmpty() || data.path("operations").size() > 0) {
            return post(http, doctor, admissionId, body);
        }
        ArrayNode opers = body.putArray("operations");
        for (Op item : plan.opers()) {
            ObjectNode row = opers.addObject();
            row.put("isMain", 1);
            row.put("operationCode", item.code());
            row.put("operationName", item.name());
            row.put("operationDate", admitAt.plusDays(item.dayOffset()).withHour(9).withMinute(0)
                    .withSecond(0).withNano(0).format(TS));
            row.put("operationLevel", item.level());
            row.put("incisionLevel", item.incision());
            row.put("anesthesiaType", item.anesthesia());
            row.put("surgeonId", doctor.employeeId());
            row.put("surgeonName", doctor.realName());
            row.put("operationBasis", "仿真：手术记录与术后首次病程记录一致");
        }
        return post(http, doctor, admissionId, body);
    }

    /** 提交整表保存；业务码非 200 时把后端提示带回去当跳过原因。 */
    private static String post(JsonHttp http, RoleSession doctor, long admissionId, ObjectNode body) {
        CallResult w = http.post("/patient/inpatient/summary/save", doctor.token(), body.toString());
        if (w.bizCode() != 200) {
            return "病案首页保存被拒：" + w.message();
        }
        return null;
    }

    /**
     * 主诊断原样回填，缺入院病情时补 1-有（主诊断入院时必然已存在）。
     *
     * <p>不补这一格，报盘 4101 的主诊断入院病情位是空的，医保端直接退单。
     */
    private static ObjectNode reuseMainDiag(JsonHttp http, JsonNode main) {
        ObjectNode row = http.mapper().createObjectNode();
        row.put("diagType", 1);
        row.put("icdCode", main.path("icdCode").asText(""));
        row.put("icdName", main.path("icdName").asText(""));
        int admit = main.path("admitCondition").asInt(0);
        row.put("admitCondition", admit > 0 ? admit : 1);
        String basis = main.path("diagnosisBasis").asText("");
        if (!basis.isBlank()) {
            row.put("diagnosisBasis", basis);
        }
        return row;
    }

    /** 给「补数」用的留痕文案：写失败一律记日志，不抛给节拍器。 */
    public static void writeQuietly(JsonHttp http, RoleSession doctor, long admissionId, Plan plan,
                                    LocalDateTime admitAt) {
        try {
            String err = write(http, doctor, admissionId, plan, admitAt);
            // 已经造过是常态（每轮出院都会走一遍），不刷日志
            if (err != null && !err.contains("已有其他诊断")) {
                log.info("[case-coding] 其他诊断/手术跳 admissionId={}：{}", admissionId, err);
            }
        } catch (Exception e) {
            log.warn("[case-coding] 其他诊断/手术异常 admissionId={}: {}", admissionId, e.getMessage());
        }
    }
}
