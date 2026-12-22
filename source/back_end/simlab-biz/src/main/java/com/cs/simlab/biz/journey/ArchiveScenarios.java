package com.cs.simlab.biz.journey;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 病案域造数：归档核验 → 编码任务池 → 病案统计上报 → 急诊交班。
 *
 * <p>这四件事在 HIS 里是病案室/统计上报员/急诊医生的岗位动作，门诊与住院动线不产生它们：
 * 结诊只把病历变成「待归档」，编码任务要人点同步、上报台账要人生成报文、交班要当班医生签字。
 * 所以单开一条造数线，按岗位账号走真实接口，每轮少做几笔，让页面上一直有「在办」的单子。
 *
 * <p>统计上报只在本系统内冻结报文，<b>不调用卫健委直报接口</b>（演示环境不连外网、也不该往真接口放数据）；
 * 报出那一刻打一行日志，写清「此处应调用哪个接口、参数是什么」，联调时照着接。
 */
public final class ArchiveScenarios {

    private static final Logger log = LoggerFactory.getLogger(ArchiveScenarios.class);

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    /** 编码结果池：主诊断都取真实 ICD-10 常用码，编码池页面看起来才像病案室在干活。 */
    private static final String[][] ICD_POOL = {
            {"J18.900", "肺炎，未特指"},
            {"I10.x00", "高血压病"},
            {"K35.900", "急性阑尾炎"},
            {"E11.900", "2型糖尿病"},
            {"J44.900", "慢性阻塞性肺疾病"},
            {"N20.000", "肾结石"},
            {"I63.900", "脑梗死"},
            {"K29.700", "慢性胃炎"},
    };

    private final JsonHttp http;
    private final RolePool pool;
    private final int archiveLimit;
    private final int codeTaskLimit;
    /** 办证用；为空表示只跑不依赖证书的段（住院归档会跳过）。 */
    private final CertSeeder seeder;
    private final String signPin;

    public ArchiveScenarios(JsonHttp http, RolePool pool, int archiveLimit, int codeTaskLimit) {
        this(http, pool, archiveLimit, codeTaskLimit, null, null);
    }

    public ArchiveScenarios(JsonHttp http, RolePool pool, int archiveLimit, int codeTaskLimit,
                            CertSeeder seeder, String signPin) {
        this.http = http;
        this.pool = pool;
        this.archiveLimit = Math.max(1, archiveLimit);
        this.codeTaskLimit = Math.max(1, codeTaskLimit);
        this.seeder = seeder;
        this.signPin = com.cs.simlab.biz.config.SimSignPin.of(signPin);
    }

    /** 一轮造数：六段各自记账，缺岗位只少那一段，不影响其它段。 */
    public Map<String, Object> runAll() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("archive", archiveBacklog());
        out.put("inpatientArchive", dischargeArchive());
        out.put("coding", codingPool());
        out.put("report", statReport());
        out.put("handover", handover());
        out.put("borrow", borrowLog());
        return out;
    }

    // ── 病案归档：纸质签名核验 → 归档 ──────────────────────────

    private List<Map<String, Object>> archiveBacklog() {
        List<Map<String, Object>> out = new ArrayList<>();
        RoleSession op = pool.one("coder");
        if (op == null) {
            add(out, "归档核验", false, "没有病案质控员岗位（10026），跳过归档造数");
            return out;
        }
        ObjectNode q = http.mapper().createObjectNode();
        q.put("archiveStatus", 1);
        q.put("pageNum", 1);
        q.put("pageSize", archiveLimit);
        CallResult page = http.post("/charge/archive/listPage", op.token(), q.toString());
        if (page.bizCode() != 200) {
            add(out, "归档核验", false, "待归档台账读取失败：" + page.message());
            return out;
        }
        int ok = 0;
        int skipped = 0;
        int seq = 0;
        for (JsonNode row : page.data().path("records")) {
            long id = row.path("id").asLong();
            if (id <= 0) {
                continue;
            }
            seq++;
            String certNo = "ZZ" + LocalDate.now().format(DAY) + String.format("%03d", seq);
            ObjectNode v = http.mapper().createObjectNode();
            v.put("archiveId", id);
            v.put("paperCertNo", certNo);
            v.put("remark", "仿真实验室：病案室纸质签名核验");
            CallResult verify = http.post("/charge/archive/paperVerify", op.token(), v.toString());
            // 电子签名已完成的病历 HIS 会拒纸质核验（文案「无需纸质核验」），这类直接归档即可
            boolean eSigned = verify.bizCode() != 200
                    && verify.message() != null && verify.message().contains("无需纸质核验");
            if (verify.bizCode() != 200 && !eSigned) {
                skipped++;
                if (skipped <= 2) {
                    add(out, "纸质签名核验 " + row.path("archiveNo").asText(""), false, verify.message());
                }
                continue;
            }
            CallResult archive = http.post("/charge/archive/archive?id=" + id, op.token(), "{}");
            if (archive.bizCode() == 200) {
                ok++;
            } else {
                skipped++;
                if (skipped <= 2) {
                    add(out, "归档 " + row.path("archiveNo").asText(""), false, archive.message());
                }
            }
        }
        add(out, "病案归档", ok > 0,
                "本轮核验并归档 " + ok + " 份（候选 " + page.data().path("records").size() + "，跳过 " + skipped + "）");
        return out;
    }

    // ── 住院病案归档：已出院 → 经治医师补出院记录并签 → 病案室归档 ──────────

    /**
     * 住院病案的归档链路。
     *
     * <p>门诊结诊会把病历推进「待归档」，住院不会：出院接口对出院记录是软闸
     * （{@code his.discharge.require-record} 默认 false，按国家病案质控口径 MER-TL-03 允许出院后
     * 24 小时内补录），所以当天出院、超长住院、欠费离院这些简化动线办完出院就走了，
     * 病案里没有 type=7 的出院记录，{@code archive} 没有可归档的载体。
     *
     * <p>这一段按国家口径把缺口补齐：出院 → 经治医师补写出院记录并签名 → 病案室归档。
     * 三步都走真实接口，归档时间由 HIS 记在归档那一刻，档案人写病案室在岗员工，
     * 不做任何字段回填。
     */
    private List<Map<String, Object>> dischargeArchive() {
        List<Map<String, Object>> out = new ArrayList<>();
        RoleSession coder = pool.one("coder");
        if (coder == null) {
            add(out, "住院病案归档", false, "没有病案质控员岗位（10026），跳过住院归档造数");
            return out;
        }
        // 归档时未签名的文书要由归档人补签，签名证书得先有；没有证会停在「归档失败：请输入签名 PIN」
        RoleSession itadmin = pool.one("itadmin");
        if (seeder != null && itadmin != null && coder.employeeId() > 0
                && !seeder.ensureIssued(itadmin, coder.employeeId(), coder.realName(), coder.deptId(), "")) {
            add(out, "病案室签名证书", false, "归档人 " + coder.realName() + " 的签名证书未就绪，本轮跳过住院归档");
            return out;
        }
        // admitStatus=0 是已出院（AdmitStatusEnum：0-已出院 1-在院）
        CallResult page = http.get("/patient/inpatient/listPage?admitStatus=0&pageNum=1&pageSize=200", coder.token());
        if (page.bizCode() != 200) {
            add(out, "住院病案归档", false, "已出院患者读取失败：" + page.message());
            return out;
        }
        // 先归近出院的：出院到归档的间隔决定 7 日归档率，历史积压归了也只能是超时档
        List<JsonNode> discharged = new ArrayList<>();
        for (JsonNode n : page.data().path("records")) {
            if (n.path("admissionId").asLong(0) > 0 && !n.path("dischargeTime").asText("").isBlank()) {
                discharged.add(n);
            }
        }
        discharged.sort((a, b) -> b.path("dischargeTime").asText("").compareTo(a.path("dischargeTime").asText("")));
        if (discharged.isEmpty()) {
            add(out, "住院病案归档", false, "当前没有已出院且未归档的住院病案");
            return out;
        }
        int archived = 0;
        int supplemented = 0;
        int skipped = 0;
        int done = 0;
        for (JsonNode row : discharged) {
            // 一轮只推进 archiveLimit 份，剩下的留给下一轮：既让页面上一直有在办的单子，
            // 也避免一次请求把 200 条病案全查一遍
            if (done >= archiveLimit) {
                break;
            }
            long admissionId = row.path("admissionId").asLong(0);
            String patientName = row.path("patientName").asText("");
            CallResult list = http.get("/patient/inpatient/record/listPage?admissionId=" + admissionId
                    + "&pageNum=1&pageSize=200", coder.token());
            if (list.bizCode() != 200) {
                skipped++;
                if (skipped <= 3) {
                    add(out, "读取病案 " + patientName, false, list.message());
                }
                continue;
            }
            boolean hasDischargeRecord = false;
            List<Long> submittable = new ArrayList<>();
            for (JsonNode r : list.data().path("records")) {
                int type = r.path("recordType").asInt(0);
                int status = r.path("recordStatus").asInt(0);
                if (type == 7 && status >= 2) {
                    hasDischargeRecord = true;
                }
                // 归档只吃「已提交」：混一份草稿进去整批都会被拒
                if (status == 2 && r.path("id").asLong(0) > 0) {
                    submittable.add(r.path("id").asLong(0));
                }
            }
            if (!hasDischargeRecord) {
                long doctorId = row.path("doctorId").asLong(0);
                RoleSession doctor = pool.loginDoctorByEmployeeId(doctorId);
                if (doctor == null) {
                    skipped++;
                    if (skipped <= 3) {
                        add(out, "补录出院记录 " + patientName, false, "主管医师会话取不到（工号 " + doctorId + "）");
                    }
                    continue;
                }
                if (seeder != null && itadmin != null && doctor.employeeId() > 0) {
                    seeder.ensureIssued(itadmin, doctor.employeeId(), doctor.realName(), doctor.deptId(), "");
                }
                String diagnosisName = row.path("mainDiagnosisName").asText(
                        row.path("diagnosis").asText("社区获得性肺炎"));
                if (diagnosisName.isBlank()) {
                    diagnosisName = "社区获得性肺炎";
                }
                ObjectNode rec = http.mapper().createObjectNode();
                rec.put("admissionId", admissionId);
                rec.put("recordType", 7);
                rec.put("recordTitle", "出院记录");
                rec.put("recordTime", dischargeOf(row));
                rec.put("chiefComplaint", diagnosisName + "相关症状入院");
                rec.put("presentIllness", "患者因" + diagnosisName + "入院，入院后完善血常规、生化及影像检查，"
                        + "予抗感染、对症支持治疗，住院 " + row.path("inpatientDays").asInt(0) + " 天。");
                rec.put("pastHistory", "既往体健，否认高血压、糖尿病等慢性病史");
                rec.put("allergyHistory", "否认药物及食物过敏史");
                rec.put("diagnosisName", diagnosisName);
                rec.put("diagnosisCode", row.path("diagnosisCode").asText(""));
                rec.put("courseNote", "住院期间体温恢复正常，咳嗽咳痰减轻，复查炎症指标下降，"
                        + "生命体征平稳，达到出院标准，今日办理出院。");
                rec.put("treatmentPlan", "出院医嘱：注意休息，清淡饮食；按时服药；不适随诊，1 周后门诊复查。");
                rec.put("remark", "仿真实验室：按 MER-TL-03 出院后 24 小时内补录出院记录");
                CallResult save = http.post("/patient/inpatient/record/save", doctor.token(), rec.toString());
                if (save.bizCode() != 200) {
                    skipped++;
                    if (skipped <= 3) {
                        add(out, "补录出院记录 " + patientName, false, save.message());
                    }
                    continue;
                }
                long recordId = save.data().path("id").asLong(0);
                ObjectNode submit = http.mapper().createObjectNode();
                submit.putArray("ids").add(recordId);
                submit.put("pin", signPin);
                submit.put("remark", "出院记录：经治医师签名");
                CallResult sub = http.post("/patient/inpatient/record/submit", doctor.token(), submit.toString());
                if (sub.httpStatus() == 409 && sub.bizCode() != 200) {
                    // 质控否决项：病史页缺项在边角动线里常见，按「仍要提交」留痕放行
                    submit.put("forceSubmit", true);
                    sub = http.post("/patient/inpatient/record/submit", doctor.token(), submit.toString());
                }
                if (sub.bizCode() != 200) {
                    skipped++;
                    if (skipped <= 3) {
                        add(out, "补录出院记录 " + patientName, false, sub.message());
                    }
                    continue;
                }
                submittable.add(recordId);
                supplemented++;
            }
            if (submittable.isEmpty()) {
                continue;
            }
            ObjectNode archive = http.mapper().createObjectNode();
            var ids = archive.putArray("ids");
            submittable.forEach(ids::add);
            archive.put("remark", "病案室归档：出院病案按批次归档核验");
            archive.put("pin", signPin);
            CallResult arc = http.post("/patient/inpatient/record/archive", coder.token(), archive.toString());
            if (arc.httpStatus() == 409 && arc.bizCode() != 200) {
                archive.put("forceSubmit", true);
                arc = http.post("/patient/inpatient/record/archive", coder.token(), archive.toString());
            }
            if (arc.bizCode() == 200) {
                archived++;
            } else {
                skipped++;
                if (skipped <= 3) {
                    add(out, "归档病案 " + patientName, false, arc.message());
                }
            }
            done++;
        }
        add(out, "住院病案归档", archived > 0,
                "本轮归档 " + archived + " 份病案（补录并签发出院记录 " + supplemented + " 份，跳过 " + skipped + "）");
        return out;
    }

    /** 出院时刻就是出院记录的书写时刻；HIS 出入参是「yyyy-MM-dd HH:mm:ss」，文书报文要 ISO 的 T 分隔。 */
    private static String dischargeOf(JsonNode row) {
        String t = row.path("dischargeTime").asText("").replace(' ', 'T');
        if (t.length() >= 19) {
            return t.substring(0, 19);
        }
        if (t.length() == 10) {
            return t + "T00:00:00";
        }
        return LocalDateTime.now().withNano(0).format(TS);
    }

    // ── 编码任务池：同步 → 分配 → 提交 → 审核（通过/退修） ──────────

    private List<Map<String, Object>> codingPool() {
        List<Map<String, Object>> out = new ArrayList<>();
        RoleSession coder = pool.one("coder");
        RoleSession auditor = pool.one("codeaudit");
        if (coder == null) {
            add(out, "编码任务池", false, "没有病案质控员岗位（10026），跳过编码造数");
            return out;
        }
        long coderId = coder.employeeId() > 0 ? coder.employeeId() : 0L;
        if (coderId <= 0) {
            add(out, "编码任务池", false, "病案质控员会话没有员工号，无法分配编码任务");
            return out;
        }
        ObjectNode q = http.mapper().createObjectNode();
        q.put("status", 1);
        q.put("pageNum", 1);
        q.put("pageSize", codeTaskLimit);
        CallResult page = http.post("/charge/codeTask/listPage", coder.token(), q.toString());
        if (page.bizCode() == 200 && page.data().path("records").size() == 0) {
            // 池子空了才同步：sync 要从全部待归档病历里挑待编码项，积压几千份时很慢（会吃满 20 秒超时），
            // 而平时池子里本来就躺着几十条待编码，不需要每轮都重建。
            CallResult sync = http.post("/charge/codeTask/sync", coder.token(), "{}");
            add(out, "同步任务池", sync.bizCode() == 200,
                    sync.bizCode() == 200 ? "新建 " + sync.data().asInt(0) + " 条待编码任务" : sync.message());
            page = http.post("/charge/codeTask/listPage", coder.token(), q.toString());
        }
        if (page.bizCode() != 200) {
            add(out, "待编码任务", false, "任务池读取失败：" + page.message());
            return out;
        }
        int done = 0;
        int reworked = 0;
        int idx = 0;
        JsonNode rows = page.data().path("records");
        for (JsonNode row : rows) {
            long id = row.path("id").asLong();
            if (id <= 0) {
                continue;
            }
            idx++;
            ObjectNode assign = http.mapper().createObjectNode();
            assign.put("id", id);
            assign.put("coderId", coderId);
            CallResult a = http.post("/charge/codeTask/assign", coder.token(), assign.toString());
            if (a.bizCode() != 200) {
                continue;
            }
            String[] icd = ICD_POOL[(int) (id % ICD_POOL.length)];
            ObjectNode submit = http.mapper().createObjectNode();
            submit.put("id", id);
            submit.put("mainIcdCode", icd[0]);
            submit.put("mainIcdName", icd[1]);
            submit.put("otherIcdText", "J96.900 呼吸衰竭；E78.500 高脂血症");
            CallResult s = http.post("/charge/codeTask/submit", coder.token(), submit.toString());
            if (s.bizCode() != 200) {
                continue;
            }
            // 每轮留一条退修：编码池页面要能看到「审出问题打回编码员」的活单
            boolean reject = idx == rows.size();
            RoleSession auditOp = auditor != null ? auditor : coder;
            ObjectNode audit = http.mapper().createObjectNode();
            audit.put("id", id);
            audit.put("approve", !reject);
            audit.put("remark", reject ? "主诊断选择错误，请以出院诊断首页为准重编" : "编码审核通过");
            CallResult au = http.post("/charge/codeTask/audit", auditOp.token(), audit.toString());
            if (au.bizCode() == 200) {
                if (reject) {
                    reworked++;
                } else {
                    done++;
                }
            }
        }
        add(out, "编码任务", done + reworked > 0,
                "本轮完成 " + done + " 条、退修 " + reworked + " 条（候选 " + rows.size() + "）");
        return out;
    }

    // ── 病案统计上报：生成月报/手术专项 → 报出（只落报文）→ 作废 ─────────

    private List<Map<String, Object>> statReport() {
        List<Map<String, Object>> out = new ArrayList<>();
        RoleSession stat = pool.one("stat");
        if (stat == null) {
            add(out, "统计上报", false, "没有统计上报员岗位（10051），跳过上报造数");
            return out;
        }
        YearMonth lastMonth = YearMonth.now().minusMonths(1);
        // 近三个月月报：先把这个类型近期台账整页读出来，按 period_value 判重。
        // 只补「这个月还没有任何台账」的期间——已报出/已作废都说明统计员做过这件事。
        Map<String, Integer> monthly = reportStatusByPeriod(stat, 2, out);
        long submittedId = 0;
        for (int i = 0; i < 3; i++) {
            String period = lastMonth.minusMonths(i).toString();
            if (monthly.containsKey(period)) {
                add(out, "出院患者统计月报 " + period, true, "已有台账（状态 " + monthly.get(period) + "），本轮不重复生成");
                continue;
            }
            CallResult g = generate(stat, 2, 1, period);
            boolean ok = g.bizCode() == 200;
            // HIS 侧已存在同期间台账时 generate 会被业务拦下（提示「同期间同类型已存在未闭环的上报台账」）。
            // 这不是造数失败，是统计员本来就做过这件事——按「已有台账」记成功，别每轮刷一条红。
            boolean exists = !ok && g.message() != null && g.message().contains("已存在");
            add(out, "生成出院患者统计月报 " + period, ok || exists,
                    ok ? "台账 " + g.data().path("reportNo").asText("") + "（草稿）"
                            : exists ? "HIS 已有同期间台账，本轮不重复生成" : g.message());
            if (ok && i == 0) {
                submittedId = g.data().path("id").asLong();
            }
        }
        // 手术工作量专项：只有手术台次，按上月生成一份草稿
        String opPeriod = lastMonth.toString();
        if (!reportStatusByPeriod(stat, 3, out).containsKey(opPeriod)) {
            CallResult op = generate(stat, 3, 1, opPeriod);
            boolean opOk = op.bizCode() == 200;
            boolean opExists = !opOk && op.message() != null && op.message().contains("已存在");
            add(out, "生成手术工作量专项报表 " + opPeriod, opOk || opExists,
                    opOk ? "台账 " + op.data().path("reportNo").asText("") + "（草稿）"
                            : opExists ? "HIS 已有同期间台账，本轮不重复生成" : op.message());
        }

        // 报出上月月报：HIS 只冻结报文，外发由对接平台做；这里打印一行「该调什么接口」
        if (submittedId > 0) {
            ObjectNode body = http.mapper().createObjectNode();
            body.put("id", submittedId);
            CallResult s = http.post("/report/statReport/submit", stat.token(), body.toString());
            if (s.bizCode() == 200) {
                String reportNo = s.data().path("reportNo").asText("");
                String period = s.data().path("periodValue").asText(lastMonth.toString());
                String payload = "{\"orgName\":\"长沙麓康医院\",\"reportNo\":\"" + reportNo
                        + "\",\"reportType\":2,\"period\":\"" + period + "\"}";
                log.info("[仿真造数] 病案统计上报已报出 {}：卫健委统计直报接口未调用。"
                                + "此处应调用 POST /openapi/stat/report/submit，参数={}（报文已在台账冻结，可直接取用）",
                        reportNo, payload);
                add(out, "报出 " + period + " 月报", true, "已报出 " + reportNo + "；外发接口只打印未调用");
            } else {
                add(out, "报出 " + lastMonth + " 月报", false, s.message());
            }
        }
        return out;
    }

    /** 某类上报的期间 → 状态（一次读一页，够覆盖近一年的月报；读失败就当没有，交给 HIS 去拦重复）。 */
    private Map<String, Integer> reportStatusByPeriod(RoleSession s, int reportType, List<Map<String, Object>> out) {
        Map<String, Integer> map = new LinkedHashMap<>();
        ObjectNode q = http.mapper().createObjectNode();
        q.put("reportType", reportType);
        q.put("pageNum", 1);
        q.put("pageSize", 100);
        CallResult r = http.post("/report/statReport/listPage", s.token(), q.toString());
        if (r.bizCode() != 200) {
            add(out, "读取上报台账（类型 " + reportType + "）", false, r.message());
            return map;
        }
        for (JsonNode row : r.data().path("records")) {
            String period = row.path("periodValue").asText("");
            if (!period.isEmpty()) {
                map.putIfAbsent(period, row.path("status").asInt(0));
            }
        }
        return map;
    }

    private CallResult generate(RoleSession s, int reportType, int periodType, String period) {
        ObjectNode b = http.mapper().createObjectNode();
        b.put("reportType", reportType);
        b.put("periodType", periodType);
        b.put("periodValue", period);
        b.put("remark", "仿真实验室：按真实出院与手术数据生成");
        return http.post("/report/statReport/generate", s.token(), b.toString());
    }

    // ── 急诊交班：本科室未闭环患者整体过户给接班人 ─────────────────

    private List<Map<String, Object>> handover() {
        List<Map<String, Object>> out = new ArrayList<>();
        RoleSession from = pool.one("erdoctor");
        if (from == null) {
            add(out, "急诊交班", false, "没有急诊医生岗位（10019），跳过交班造数");
            return out;
        }
        long deptId = from.deptId();
        CallResult pending = http.get("/emergency/handoverPendingList?deptId=" + deptId, from.token());
        if (pending.bizCode() != 200) {
            add(out, "急诊交班", false, "待交班清单读取失败：" + pending.message());
            return out;
        }
        int count = pending.data().size();
        if (count == 0) {
            add(out, "急诊交班", false, "本科室当前没有未闭环患者，本轮不出交班单");
            return out;
        }
        CallResult takes = http.get("/emergency/handoverTakeList?deptId=" + deptId, from.token());
        JsonNode taker = null;
        if (takes.bizCode() == 200) {
            for (JsonNode n : takes.data()) {
                if (n.path("empId").asLong() != from.employeeId()) {
                    taker = n;
                    break;
                }
            }
        }
        if (taker == null) {
            add(out, "急诊交班", false, "本科室没有第二位在职医生可接班，本轮不出交班单");
            return out;
        }
        ObjectNode b = http.mapper().createObjectNode();
        b.put("deptId", deptId);
        b.put("takeEmpId", taker.path("empId").asLong());
        b.put("remark", "仿真实验室：班次责任过户，接班后复核病情与去向");
        var items = b.putArray("items");
        for (JsonNode p : pending.data()) {
            ObjectNode it = items.addObject();
            it.put("emergencyId", p.path("emergencyId").asLong());
            it.put("disposition", "接班后复核生命体征，确定留观或转归");
            it.put("handoverNote", "仿真交班：候诊/留观患者责任随班次转移");
        }
        CallResult save = http.post("/emergency/handoverSave", from.token(), b.toString());
        boolean ok = save.bizCode() == 200;
        add(out, "急诊交班", ok, ok ? "已交班 " + count + " 人 → " + taker.path("empName").asText("")
                : save.message());
        return out;
    }

    // ── 病案借阅/复印：申请 → 病案室复核 → 借出 → 归还 ──────────────

    /**
     * 借阅复印台账造数：借阅单走「申请 → 病案室复核 → 借出 → 归还」，复印单走「申请 → 复核 → 已复印」。
     *
     * <p>申请人用病案质控员（10026）沈少远，复核人必须换成另一个 10026 账号（康芳欣）：
     * HIS 的「我的待办」会滤掉自己发起的单（禁止自审，见 FlowRuntimeServiceImpl#listMyTasks），
     * 同一账号既申请又复核，单据会永远卡在待审核。
     * 复核走统一待办 {@code /workflow/runtime/approve}，与真人点「通过」是同一条流程。
     */
    private List<Map<String, Object>> borrowLog() {
        List<Map<String, Object>> out = new ArrayList<>();
        RoleSession op = pool.one("coder");
        if (op == null) {
            add(out, "借阅复印", false, "没有病案质控员岗位（10026），跳过借阅复印造数");
            return out;
        }
        RoleSession reviewer = pool.one("codeaudit");
        if (reviewer == null) {
            add(out, "借阅复印", false, "没有第二位病案质控员（10026）可做复核，跳过借阅复印造数");
            return out;
        }
        ObjectNode q = http.mapper().createObjectNode();
        q.put("pageNum", 1);
        q.put("pageSize", 100);
        CallResult ledger = http.post("/charge/archiveBorrow/listPage", op.token(), q.toString());
        if (ledger.bizCode() != 200) {
            add(out, "借阅复印", false, "借阅台账读取失败：" + ledger.message());
            return out;
        }
        // 先把存量待审核单推完：历史轮次若没有第二位复核人，单据会一直停在 1-待审核
        int approvedStock = 0;
        for (JsonNode row : ledger.data().path("records")) {
            if (row.path("status").asInt(0) != 1) {
                continue;
            }
            String kind = row.path("borrowType").asInt(0) == 1 ? "借阅" : "复印";
            if (approveBorrow(reviewer, String.valueOf(row.path("id").asLong(0)), out, kind + "复核（存量）")) {
                approvedStock++;
            }
        }
        if (approvedStock > 0) {
            add(out, "存量待审核单复核", true, "本轮推动 " + approvedStock + " 张待审核单进入借出/已复印");
            ledger = http.post("/charge/archiveBorrow/listPage", op.token(), q.toString());
            if (ledger.bizCode() != 200) {
                add(out, "借阅复印", false, "复核后台账复读失败：" + ledger.message());
                return out;
            }
        }
        int open = 0;
        for (JsonNode row : ledger.data().path("records")) {
            int st = row.path("status").asInt(0);
            if (st == 1 || st == 2) {
                open++;
            }
        }
        if (open >= 4) {
            add(out, "借阅复印", true, "台账已有 " + open + " 张在办单（待审核/已借出），本轮不重复申请");
            giveBackOne(out, ledger.data().path("records"), op);
            return out;
        }
        ObjectNode aq = http.mapper().createObjectNode();
        aq.put("archiveStatus", 2);
        aq.put("pageNum", 1);
        aq.put("pageSize", 4);
        CallResult arcs = http.post("/charge/archive/listPage", op.token(), aq.toString());
        if (arcs.bizCode() != 200) {
            add(out, "借阅复印", false, "已归档病案读取失败：" + arcs.message());
            return out;
        }
        // 用途按真实借阅理由取：医保核查、质量评审、司法取证、患者复印
        String[] purposes = {"医保飞行检查抽查病历", "医疗质量评审调阅", "司法取证调阅（律师函）", "患者复印出院记录"};
        int applied = 0;
        int idx = 0;
        for (JsonNode row : arcs.data().path("records")) {
            long archiveId = row.path("id").asLong();
            if (archiveId <= 0 || idx >= purposes.length) {
                continue;
            }
            int type = idx < 3 ? 1 : 2;
            ObjectNode b = http.mapper().createObjectNode();
            b.put("archiveId", archiveId);
            b.put("borrowType", type);
            b.put("purpose", purposes[idx]);
            if (type == 1) {
                b.put("expectReturnDate", LocalDate.now().plusDays(7).toString());
            }
            CallResult ap = http.post("/charge/archiveBorrow/apply", op.token(), b.toString());
            idx++;
            if (ap.bizCode() != 200) {
                add(out, "申请" + (type == 1 ? "借阅" : "复印") + " " + row.path("archiveNo").asText(""), false, ap.message());
                continue;
            }
            long id = ap.data().path("id").asLong(0);
            applied++;
            approveBorrow(reviewer, String.valueOf(id), out, type == 1 ? "借阅" : "复印");
        }
        add(out, "借阅复印", applied > 0, "本轮新申请 " + applied + " 张（复核走统一待办）");
        // 复审一遍台账：新单通过后也要有「已归还」这一条真实流转
        CallResult again = http.post("/charge/archiveBorrow/listPage", op.token(), q.toString());
        if (again.bizCode() == 200) {
            giveBackOne(out, again.data().path("records"), op);
        }
        return out;
    }

    /**
     * 借阅单归还：只在「还回一张之后页面仍看得到在借的单」时才归还。
     * 一条已归还都没有时先做一条；已有归还记录时至少留一张在借——借出与已归还两种状态要同时看得见。
     */
    private void giveBackOne(List<Map<String, Object>> out, JsonNode records, RoleSession op) {
        List<JsonNode> lent = new ArrayList<>();
        int returned = 0;
        for (JsonNode row : records) {
            if (row.path("borrowType").asInt(0) != 1) {
                continue;
            }
            int st = row.path("status").asInt(0);
            if (st == 2) {
                lent.add(row);
            } else if (st == 3) {
                returned++;
            }
        }
        if (lent.isEmpty() || (returned > 0 && lent.size() < 2)) {
            return;
        }
        lent.sort(java.util.Comparator.comparing(n -> n.path("expectReturnDate").asText("")));
        long id = lent.get(0).path("id").asLong(0);
        CallResult back = http.post("/charge/archiveBorrow/giveBack?id=" + id, op.token(), "{}");
        add(out, "借阅归还", back.bizCode() == 200,
                back.bizCode() == 200 ? "借阅单 " + id + " 已登记归还" : back.message());
    }

    /** 在病案质控员自己的统一待办里找到这张单并点通过；找不到就留作待审核，别硬造状态。 */
    private boolean approveBorrow(RoleSession op, String bizId, List<Map<String, Object>> out, String kind) {
        for (int page = 1; page <= 2; page++) {
            CallResult tasks = http.get("/workflow/runtime/listMyTasks?pageNum=" + page + "&pageSize=100", op.token());
            if (tasks.bizCode() != 200) {
                add(out, kind + "复核 " + bizId, false, "待办读取失败：" + tasks.message());
                return false;
            }
            for (JsonNode t : tasks.data().path("records")) {
                if (!bizId.equals(t.path("businessId").asText(""))) {
                    continue;
                }
                CallResult r = http.post("/workflow/runtime/approve", op.token(),
                        "{\"taskId\":" + t.path("taskId").asLong() + ",\"message\":\"仿真实验室：病案室复核，用途合规\"}");
                boolean ok = r.bizCode() == 200;
                add(out, kind + "复核 " + bizId, ok, ok ? "病案室复核通过" : r.message());
                return ok;
            }
            if (tasks.data().path("records").size() < 100) {
                break;
            }
        }
        add(out, kind + "复核 " + bizId, false, "统一待办里暂未出现该单，留在待审核");
        return false;
    }

    private static void add(List<Map<String, Object>> out, String name, boolean ok, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("ok", ok);
        m.put("detail", detail);
        out.add(m);
    }
}
