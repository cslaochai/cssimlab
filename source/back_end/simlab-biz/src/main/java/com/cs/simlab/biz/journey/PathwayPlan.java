package com.cs.simlab.biz.journey;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 住院临床路径：按入院诊断匹配「使用中」的路径模板，入径登记并按路径日步骤生成每天费用。
 *
 * <p>日清单不再用全院平均床日包：床位/护理/诊查是每天固定项，治疗、用药、检验、检查、
 * 手术/麻醉来自该患者所入路径当天（住院第 N 天）维护的步骤；路径走完后只留床日基础项。
 * 入径记录会出现在「医疗质量 → 临床路径」的在径列表里。
 */
public final class PathwayPlan {

    private PathwayPlan() {
    }

    public static final class Step {
        public int dayNo;
        public int itemType;
        public String itemCode = "";
        public String itemName = "";
        public String content = "";
    }

    public static final class Plan {
        public long pathwayId;
        public String pathwayName = "";
        public int totalDays;
        public List<Step> steps = List.of();
    }

    /** 路径步骤编码 → HIS 价表目录：{code, name, feeItemType, price, unit, qty, catalogType} */
    private static final Map<String, String[]> CATALOG = new LinkedHashMap<>();

    static {
        // 药品
        map("BP0009", "头孢唑林钠粉针", "2", "6.50", "支", "2");
        map("BP0015", "左氧氟沙星片", "2", "21.50", "盒", "2");
        map("BP0044", "布洛芬缓释胶囊", "2", "16.80", "盒", "2");
        map("BP0045", "布洛芬混悬液", "2", "25.80", "瓶", "2");
        map("BP0093", "阿托伐他汀钙片", "2", "26.80", "盒", "2");
        map("BP0107", "低分子肝素钙注射液", "2", "42.00", "支", "2");
        map("BP0108", "依诺肝素钠注射液", "2", "45.00", "支", "2");
        map("BP0149", "氨溴索注射液", "2", "5.80", "支", "2");
        map("BP0170", "二甲双胍片", "2", "9.80", "盒", "2");
        map("BP0175", "阿卡波糖片", "2", "68.00", "盒", "2");
        map("BP0252", "缩宫素注射液", "2", "5.50", "支", "2");
        map("BP0273", "0.9%氯化钠注射液", "2", "4.20", "袋", "2");
        // 检查 / 麻醉 / 内镜
        map("CT001", "头颅CT平扫", "5", "280.00", "次", "1");
        map("CT002", "胸部CT平扫", "5", "320.00", "次", "1");
        map("CT003", "腹部CT平扫", "5", "350.00", "次", "1");
        map("MR003", "腰椎MRI平扫", "5", "650.00", "次", "1");
        map("MR004", "膝关节MRI平扫", "5", "650.00", "次", "1");
        map("US001", "肝胆胰脾彩超", "5", "150.00", "次", "1");
        map("US002", "泌尿系彩超", "5", "150.00", "次", "1");
        map("US003", "子宫附件彩超", "5", "150.00", "次", "1");
        map("US005", "心脏彩超", "5", "200.00", "次", "1");
        map("XR003", "腰椎正侧位片", "5", "120.00", "次", "1");
        map("XR004", "腹部平片", "5", "90.00", "次", "1");
        map("XR005", "四肢关节正位片", "5", "100.00", "次", "1");
        map("ECG001", "常规心电图", "5", "30.00", "次", "1");
        map("ECG002", "24小时动态心电图", "5", "250.00", "次", "1");
        map("EN001", "胃镜", "5", "300.00", "次", "1");
        map("EN005", "膀胱镜", "5", "450.00", "次", "1");
        map("AN001", "全身麻醉", "7", "1200.00", "次", "1");
        map("AN002", "椎管内麻醉", "7", "600.00", "次", "1");
        map("AN004", "局部麻醉", "7", "200.00", "次", "1");
        // 检验
        map("LB001", "血常规", "6", "25.00", "项", "1");
        map("LB002", "尿常规", "6", "20.00", "项", "1");
        map("LB003", "便常规+隐血", "6", "25.00", "项", "1");
        map("LB004", "肝功能全套", "6", "60.00", "项", "1");
        map("LB006", "空腹血糖", "6", "10.00", "项", "1");
        map("LB007", "糖化血红蛋白", "6", "80.00", "项", "1");
        map("LB008", "血脂四项", "6", "50.00", "项", "1");
        map("LB013", "凝血功能四项", "6", "80.00", "项", "1");
        map("LB014", "D-二聚体", "6", "60.00", "项", "1");
        map("LB018", "C反应蛋白(CRP)", "6", "30.00", "项", "1");
        map("LB023", "痰培养+药敏", "6", "120.00", "项", "1");
        map("LB026", "幽门螺杆菌检测(呼气)", "6", "100.00", "项", "1");
        map("LB031", "血型鉴定(ABO+Rh)", "6", "40.00", "项", "1");
        map("LB036", "糖耐量试验(OGTT)", "6", "60.00", "项", "1");
        map("LB039", "同型半胱氨酸", "6", "80.00", "项", "1");
        // 治疗
        map("TR002", "皮下注射", "7", "6.00", "次", "1");
        map("TR004", "静脉输液(每组)", "7", "10.00", "次", "1");
        map("TR010", "静脉采血", "7", "5.00", "次", "1");
        map("TR014", "换药(小)", "7", "8.00", "次", "1");
        map("TR016", "拆线(小)", "7", "10.00", "次", "1");
        map("TR028", "雾化吸入", "7", "10.00", "次", "1");
        map("TR029", "氧气吸入(小时)", "7", "3.00", "次", "1");
        map("TR040", "深静脉血栓物理预防", "7", "40.00", "次", "1");
        map("TR043", "中频脉冲电治疗", "7", "30.00", "次", "1");
        map("TR046", "颈腰椎牵引", "7", "35.00", "次", "1");
        map("TR047", "运动疗法(次)", "7", "45.00", "次", "1");
        map("TR050", "吞咽功能训练(次)", "7", "48.00", "次", "1");
        map("TR052", "气压治疗(次)", "7", "35.00", "次", "1");
        map("TR054", "针灸(次)", "7", "30.00", "次", "1");
        map("TR055", "艾灸(次)", "7", "25.00", "次", "1");
        map("TR063", "造口护理(次)", "7", "55.00", "次", "1");
        map("TR066", "血糖监测(指尖)", "7", "5.00", "次", "1");
        map("TR067", "动态血糖监测(72h)", "7", "380.00", "次", "1");
        map("TR080", "床旁心电图", "7", "40.00", "次", "1");
    }

    private static void map(String code, String name, String feeItemType, String price, String unit, String catalogType) {
        CATALOG.put(code, new String[]{code, name, feeItemType, price, unit, "1", catalogType});
    }

    public static String[] catalog(String code) {
        if (code == null) {
            return null;
        }
        return CATALOG.get(code.trim().toUpperCase());
    }

    private static final Map<Long, Plan> PLAN_CACHE = new ConcurrentHashMap<>();

    /**
     * 找到（或建立）该住院的临床路径。已入径直接回读；未入径按科室使用中模板 + 入院诊断编码前缀匹配并入径。
     * 匹配不到返回 null（由调用方回退通用床日口径）。
     */
    public static Plan resolve(JsonHttp http, RoleSession doctor, long admissionId, long deptId,
                               String diagnosisCode, String diagnosisName, LocalDate admitDate) {
        if (doctor == null || admissionId <= 0) {
            return null;
        }
        Plan cached = PLAN_CACHE.get(admissionId);
        if (cached != null) {
            return cached;
        }
        // 1. 已在径：回读在径记录（含步骤）
        Plan active = readActive(http, doctor, admissionId);
        if (active != null) {
            PLAN_CACHE.put(admissionId, active);
            return active;
        }
        // 2. 匹配使用中模板
        long pathwayId = matchPathway(http, doctor, deptId, diagnosisCode, diagnosisName);
        if (pathwayId <= 0) {
            return null;
        }
        // 3. 入径登记（入径日期取入院日期，路径日与住院日对齐）
        ObjectNode body = http.mapper().createObjectNode();
        body.put("admissionId", admissionId);
        body.put("pathwayId", pathwayId);
        body.put("enrollDate", (admitDate == null ? LocalDate.now() : admitDate).format(DateTimeFormatter.ISO_LOCAL_DATE));
        body.put("consentSigned", 1);
        body.put("enrollSource", 1);
        body.put("remark", "仿真：按入院诊断自动入径");
        CallResult enroll = http.post("/emr/pathway/enrollUpsert", doctor.token(), body.toString());
        if (enroll.bizCode() == 200 && enroll.data() != null && !enroll.data().isNull()) {
            Plan plan = fromEnroll(http, doctor, enroll.data());
            if (plan != null) {
                PLAN_CACHE.put(admissionId, plan);
                return plan;
            }
        }
        // 并发入径或状态已变：再读一次在径记录
        Plan again = readActive(http, doctor, admissionId);
        if (again != null) {
            PLAN_CACHE.put(admissionId, again);
            return again;
        }
        return null;
    }

    /** 出院后结束在径记录（不传时由状态机调用），让临床路径统计落到已完成。 */
    public static void finish(JsonHttp http, RoleSession doctor, long admissionId) {
        if (doctor == null || admissionId <= 0) {
            return;
        }
        PLAN_CACHE.remove(admissionId);
        CallResult active = http.get("/emr/pathway/activeEnrollByAdmission?admissionId=" + admissionId, doctor.token());
        if (active.bizCode() != 200 || active.data() == null || active.data().isNull()) {
            return;
        }
        long enrollId = active.data().path("id").asLong(0);
        if (enrollId <= 0) {
            return;
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", enrollId);
        body.put("reason", "仿真：患者出院，临床路径结束");
        http.post("/emr/pathway/finishEnroll", doctor.token(), body.toString());
    }

    private static Plan readActive(JsonHttp http, RoleSession doctor, long admissionId) {
        CallResult r = http.get("/emr/pathway/activeEnrollByAdmission?admissionId=" + admissionId, doctor.token());
        if (r.bizCode() != 200 || r.data() == null || r.data().isNull()) {
            return null;
        }
        if (r.data().path("pathwayId").asLong(0) <= 0) {
            return null;
        }
        return fromEnroll(http, doctor, r.data());
    }

    private static Plan fromEnroll(JsonHttp http, RoleSession doctor, JsonNode data) {
        Plan plan = new Plan();
        plan.pathwayId = data.path("pathwayId").asLong(0);
        plan.pathwayName = text(data, "pathwayName");
        plan.totalDays = data.path("totalDays").asInt(0);
        plan.steps = parseSteps(data.path("steps"));
        if (plan.steps.isEmpty() && plan.pathwayId > 0) {
            CallResult detail = http.get("/emr/pathway/getDetailById?id=" + plan.pathwayId, doctor.token());
            if (detail.bizCode() == 200 && detail.data() != null && !detail.data().isNull()) {
                plan.steps = parseSteps(detail.data().path("steps"));
                if (plan.totalDays <= 0) {
                    plan.totalDays = detail.data().path("totalDays").asInt(0);
                }
                if (plan.pathwayName.isBlank()) {
                    plan.pathwayName = text(detail.data(), "pathwayName");
                }
            }
        }
        if (plan.pathwayId <= 0 || plan.steps.isEmpty()) {
            return null;
        }
        if (plan.totalDays <= 0) {
            for (Step s : plan.steps) {
                plan.totalDays = Math.max(plan.totalDays, s.dayNo);
            }
        }
        return plan;
    }

    private static long matchPathway(JsonHttp http, RoleSession doctor, long deptId,
                                     String diagnosisCode, String diagnosisName) {
        CallResult r = http.get("/emr/pathway/activeSelectList" + (deptId > 0 ? "?deptId=" + deptId : ""), doctor.token());
        if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            return 0;
        }
        String code = diagnosisCode == null ? "" : diagnosisCode.trim().toUpperCase();
        String diag = diagnosisName == null ? "" : diagnosisName.trim();
        long bestId = 0;
        int bestScore = -1;
        for (JsonNode n : r.data()) {
            long id = n.path("id").asLong(0);
            if (id <= 0) {
                continue;
            }
            String prefixes = text(n, "icd10Prefix");
            if (!code.isEmpty() && !prefixes.isBlank()) {
                for (String raw : prefixes.split("[,，]")) {
                    String p = raw.trim().toUpperCase();
                    if (!p.isEmpty() && code.startsWith(p) && p.length() > bestScore) {
                        bestScore = p.length();
                        bestId = id;
                    }
                }
            }
        }
        if (bestId > 0) {
            return bestId;
        }
        // 入院诊断未带 ICD 编码的历史数据：按诊断名称对路径模板名（去掉「临床路径」后缀与合并症括注）
        if (diag.length() >= 2 && !diag.contains("待查")) {
            int nameScore = -1;
            for (JsonNode n : r.data()) {
                long id = n.path("id").asLong(0);
                if (id <= 0) {
                    continue;
                }
                String pname = text(n, "pathwayName");
                int cut = pname.indexOf('（');
                if (cut > 0 && pname.indexOf("临床路径") > cut) {
                    pname = pname.substring(0, cut);
                }
                if (pname.endsWith("临床路径")) {
                    pname = pname.substring(0, pname.length() - 4);
                }
                pname = pname.trim();
                int score = pname.equals(diag) ? 1000
                        : (pname.startsWith(diag) || diag.startsWith(pname) ? 500 + Math.min(pname.length(), diag.length()) : -1);
                if (score > nameScore) {
                    nameScore = score;
                    bestId = id;
                }
            }
        }
        return bestId;
    }

    private static List<Step> parseSteps(JsonNode arr) {
        List<Step> list = new ArrayList<>();
        if (arr == null || !arr.isArray()) {
            return list;
        }
        for (JsonNode n : arr) {
            Step s = new Step();
            s.dayNo = n.path("dayNo").asInt(0);
            s.itemType = n.path("itemType").asInt(0);
            s.itemCode = text(n, "itemCode");
            s.itemName = text(n, "itemName");
            s.content = text(n, "content");
            if (!s.itemName.isBlank() || !s.itemCode.isBlank()) {
                list.add(s);
            }
        }
        return list;
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n == null ? null : n.get(field);
        return v == null || v.isNull() ? "" : v.asText("");
    }

    /** 路径第 dayNo 天可计价步骤（按编码聚合，同一项目多次开立按数量算）。 */
    public static List<String[]> basket(Plan plan, long admissionId, LocalDate admitDate, LocalDate date) {
        if (plan == null) {
            int dayIndex = (int) Math.max(0, ChronoUnit.DAYS.between(admitDate, date));
            return WardDayCharge.basket(admissionId, dayIndex);
        }
        List<String[]> rows = new ArrayList<>();
        // 每天固定：床位费、护理费、住院诊查费
        rows.add(new String[]{"BED-3", "床位费（三人间）", "7", "45.00", "日", "1", "1"});
        rows.add(new String[]{"NUR-L1", "一级护理", "7", "40.00", "日", "1", "1"});
        rows.add(new String[]{"IPD-ZC", "住院诊查费", "7", "25.00", "日", "1", "1"});
        long dayNo = ChronoUnit.DAYS.between(admitDate, date) + 1;
        if (dayNo >= 1 && (plan.totalDays <= 0 || dayNo <= plan.totalDays)) {
            Map<String, String[]> picked = new LinkedHashMap<>();
            Map<String, Integer> qty = new LinkedHashMap<>();
            for (Step s : plan.steps) {
                if (s.dayNo != dayNo) {
                    continue;
                }
                String[] cat = catalog(s.itemCode);
                if (cat == null) {
                    continue;
                }
                if ("BED-3".equals(cat[0]) || "NUR-L1".equals(cat[0]) || "IPD-ZC".equals(cat[0])) {
                    continue;
                }
                picked.putIfAbsent(cat[0], cat);
                qty.merge(cat[0], 1, Integer::sum);
            }
            for (Map.Entry<String, String[]> e : picked.entrySet()) {
                String[] row = e.getValue().clone();
                row[5] = String.valueOf(qty.getOrDefault(e.getKey(), 1));
                rows.add(row);
            }
        }
        return rows;
    }

    /**
     * 给一位在院患者补记某一天的路径日费用，返回成功笔数。
     */
    public static int chargeDay(JsonHttp http, RoleSession operator, long admissionId, long patientId,
                                String patientNo, String patientName, Long deptId, String deptName,
                                LocalDate admitDate, LocalDate date, Plan plan, String remark) {
        int dayIndex = (int) Math.max(0, ChronoUnit.DAYS.between(admitDate, date));
        LocalDateTime bookTime = date.atTime(9, 30);
        if (bookTime.isAfter(LocalDateTime.now())) {
            bookTime = LocalDateTime.now();
        }
        List<String[]> rows = basket(plan, admissionId, admitDate, date);
        String suffix = plan == null ? "通用床日" : plan.pathwayName + " 第" + (dayIndex + 1) + "路径日";
        return WardDayCharge.chargeRows(http, operator, admissionId, patientId, patientNo, patientName,
                deptId, deptName, 0L, "", dayIndex, bookTime, rows, remark + "｜" + suffix);
    }
}