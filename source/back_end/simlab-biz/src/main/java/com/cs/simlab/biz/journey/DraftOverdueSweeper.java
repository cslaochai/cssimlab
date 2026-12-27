package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 超时催办办理器：把池内医生名下「草稿超时」待办捞出来，由医生本人 token 调 HIS 真实办理接口。
 *
 * <p>HIS 定时任务只负责催（发站内信），草稿本身还停在书写人手里。这条仿真补的就是「人来处理」
 * 这一环：门诊病历补全必填后结诊，住院文书直接提交。办理走的是 HIS 自己的接口与事务——
 * 病历日志、签名锚点由 HIS 落账，仿真器不碰库；消息是否闭环按 HIS 现状走，仿真每轮回读单据
 * 状态核对，已办结的不会重复提交。留痕里能看到每份单据是谁、用哪个岗位、调了哪个接口、成败如何。
 *
 * <p>三条纪律（与库存巡检同一套口径）：
 * <ul>
 *   <li>身份必须本人：消息按当前登录人收件箱过滤，会话即书写人；池子里没有的医生不拿别人顶；</li>
 *   <li>同一份草稿失败后冷却一段时间，别每轮都撞同一个报错刷屏；</li>
 *   <li>一轮最多办几份，积压慢慢消化，避免一次把待办清空、留痕刷一屏。</li>
 * </ul>
 */
public final class DraftOverdueSweeper {

    private static final Logger log = LoggerFactory.getLogger(DraftOverdueSweeper.class);

    private static final String BIZ_EMR = "emr-draft-overdue";
    private static final String BIZ_INPAT = "inpat-draft-overdue";

    /** HIS 草稿状态码：1-草稿。 */
    private static final int STATUS_DRAFT = 1;

    private final BizSimProperties props;
    private final JsonHttp http;
    private final RolePool pool;

    /** bizType:bizId → 上次尝试时间戳，用于失败冷却。 */
    private final Map<String, Long> lastAttemptAt = new HashMap<>();

    public DraftOverdueSweeper(BizSimProperties props, JsonHttp http, RolePool pool) {
        this.props = props;
        this.http = http;
        this.pool = pool;
    }

    /** 一份草稿的办理结果，直接拿来写留痕环节。{@code skipped=true} 表示单据已不是草稿、无需再办。 */
    public record Action(String kind, long bizId, String patientName, String doctorName,
                         String title, String path, boolean ok, boolean skipped, Integer httpStatus,
                         Integer bizCode, Long ms, String result) {
    }

    /** 一轮巡检汇总。{@code skipped} 非空表示这一轮没巡起来（缺岗位等）。 */
    public record Report(int scanned, int handled, int failed, int skippedCount,
                         String skipped, List<Action> actions) {
        public boolean moved() {
            return !actions.isEmpty();
        }
    }

    public synchronized Report sweep() {
        List<RoleSession> doctors = pool.allDoctors();
        if (doctors.isEmpty()) {
            return new Report(0, 0, 0, 0, "岗位池没有医生会话", List.of());
        }
        BizSimProperties.Journey cfg = props.getJourney();
        int budget = Math.max(1, cfg.getDraftWatchMaxPerSweep());
        long cooldownMs = Math.max(1, cfg.getDraftWatchCooldownMinutes()) * 60_000L;
        long now = System.currentTimeMillis();

        List<Action> actions = new ArrayList<>();
        int scanned = 0;

        for (RoleSession doctor : doctors) {
            if (actions.size() >= budget) {
                break;
            }
            scanned += drain(BIZ_EMR, doctor, cfg, cooldownMs, now, budget, actions);
            if (actions.size() >= budget) {
                break;
            }
            scanned += drain(BIZ_INPAT, doctor, cfg, cooldownMs, now, budget, actions);
        }

        int handled = (int) actions.stream().filter(a -> a.ok() && !a.skipped()).count();
        int failed = (int) actions.stream().filter(a -> !a.ok()).count();
        int skippedCount = (int) actions.stream().filter(Action::skipped).count();
        log.info("超时催办巡检：待办 {} 份，本轮办理 {} 份（成功 {}，失败 {}，跳过 {}）",
                scanned, actions.size(), handled, failed, skippedCount);
        return new Report(scanned, handled, failed, skippedCount, null, actions);
    }

    /** 拉某一类催办待办并逐条办理；返回本轮看到的待办条数。 */
    private int drain(String bizType, RoleSession doctor, BizSimProperties.Journey cfg,
                      long cooldownMs, long now, int budget, List<Action> actions) {
        CallResult r = http.get("/system/message/listPage?bizType=" + bizType
                + "&handleStatus=0&pageNum=1&pageSize=50", doctor.token());
        if (r.bizCode() != 200) {
            log.debug("拉取催办待办失败（{}，{}）：{}", doctor.realName(), bizType, r.message());
            return 0;
        }
        JsonNode records = r.data().path("records");
        if (!records.isArray() || records.isEmpty()) {
            return 0;
        }
        int seen = 0;
        for (JsonNode msg : records) {
            if (actions.size() >= budget) {
                break;
            }
            seen++;
            long bizId = msg.path("bizId").asLong(0);
            if (bizId <= 0) {
                continue;
            }
            String key = bizType + ":" + bizId;
            Long last = lastAttemptAt.get(key);
            if (last != null && now - last < cooldownMs) {
                continue;
            }
            lastAttemptAt.put(key, now);
            Action action = BIZ_EMR.equals(bizType)
                    ? handleEmr(doctor, bizId, msg.path("title").asText(""), cfg)
                    : handleInpatient(doctor, bizId, msg.path("title").asText(""), cfg);
            actions.add(action);
        }
        return seen;
    }

    // ── 门诊病历：回读草稿 → 补齐必填 → 结诊 ──────────────────────────────

    private Action handleEmr(RoleSession doctor, long recordId, String title,
                             BizSimProperties.Journey cfg) {
        CallResult detail = http.get("/emr/getRecordDetailById?recordId=" + recordId, doctor.token());
        if (detail.bizCode() != 200) {
            return fail("门诊病历", recordId, "", doctor.realName(), title,
                    "/emr/getRecordDetailById", detail, "回读草稿失败：" + detail.message());
        }
        JsonNode record = detail.data().path("record");
        if (record.isMissingNode() || record.isNull()) {
            record = detail.data();
        }
        int status = record.path("recordStatus").asInt(0);
        if (status != STATUS_DRAFT) {
            return skip("门诊病历", recordId, record.path("patientName").asText(""),
                    doctor.realName(), title, "病历已不是草稿（状态 " + status + "），跳过");
        }

        long patientId = record.path("patientId").asLong(0);
        long registId = record.path("registId").asLong(0);
        if (patientId <= 0 || registId <= 0) {
            return fail("门诊病历", recordId, record.path("patientName").asText(""), doctor.realName(),
                    title, "/emr/getRecordDetailById", detail, "草稿缺患者/挂号信息，无法结诊");
        }

        long queueId = resolveQueueId(doctor, registId, record.path("deptId").asLong(0),
                record.path("doctorId").asLong(0), text(record, "visitDate"));

        ObjectNode body = http.mapper().createObjectNode();
        body.put("recordId", recordId);
        body.put("patientId", patientId);
        body.put("patientNo", text(record, "patientNo"));
        body.put("patientName", text(record, "patientName"));
        body.put("registId", registId);
        body.put("queueId", queueId);
        body.put("deptId", record.path("deptId").asLong(0));
        body.put("deptName", text(record, "deptName"));
        body.put("doctorId", record.path("doctorId").asLong(doctor.employeeId()));
        body.put("doctorName", textOr(record, "doctorName", doctor.realName()));

        // 正文原样带回：后端按 DTO 整体覆盖，空字段不传会把库里已有内容冲成 null
        copyText(body, record, "chiefComplaint", "反复不适 3 天");
        copyText(body, record, "presentIllness",
                "患者 3 天前无明显诱因出现不适，今来院就诊，病程中精神、食欲尚可。");
        copyText(body, record, "allergyHistory", "否认药物及食物过敏史");
        copyText(body, record, "pastHistory", "否认高血压、糖尿病、冠心病史");
        copyText(body, record, "personalHistory", "否认吸烟饮酒史，作息规律");
        copyText(body, record, "familyHistory", "否认家族遗传病史");
        copyText(body, record, "marriageHistory", "");
        copyText(body, record, "temperature", "36.5");
        copyText(body, record, "pulse", "78");
        copyText(body, record, "respiration", "18");
        copyText(body, record, "systolicPressure", "120");
        copyText(body, record, "diastolicPressure", "78");
        copyText(body, record, "generalCondition", "神志清，精神可，查体合作");
        copyText(body, record, "skinMucosa", "未见黄染及出血点");
        copyText(body, record, "headNeck", "双瞳等大等圆，对光反射灵敏");
        copyText(body, record, "chestLung", "双肺呼吸音清，未闻及干湿啰音");
        copyText(body, record, "heart", "心率齐，各瓣膜听诊区未闻及杂音");
        copyText(body, record, "abdomen", "腹平软，无压痛及反跳痛");
        copyText(body, record, "spineLimbs", "脊柱四肢无畸形，活动自如");
        copyText(body, record, "nervousSystem", "生理反射存在，病理征未引出");
        copyText(body, record, "specialistExam", "");
        copyText(body, record, "auxiliaryExam", "");
        String diagnosis = textOr(record, "diagnosis", "对症处理，门诊随访");
        body.put("diagnosis", diagnosis);
        body.put("diagnosisCode", text(record, "diagnosisCode"));
        body.put("diagnosisName", textOr(record, "diagnosisName", diagnosis));
        copyText(body, record, "treatmentPlan", "对症支持治疗，门诊随访");

        body.put("operationType", 2);
        // 对齐前端弹框语义：医生知晓质控否决项后点「仍要结诊」，forceSubmit 是 HIS 既有入参；
        // 否决项本身仍由 HIS 写进质控单留痕，仿真不放宽任何校验。
        body.put("forceSubmit", true);
        body.put("pin", cfg.getSignPin());

        CallResult submit = http.post("/medicalRecord/recordSubmitDirect", doctor.token(), body.toString());
        if (submit.bizCode() != 200) {
            return fail("门诊病历", recordId, text(record, "patientName"), doctor.realName(),
                    title, "/medicalRecord/recordSubmitDirect", submit, submit.message());
        }
        return new Action("门诊病历", recordId, text(record, "patientName"), doctor.realName(),
                title, "/medicalRecord/recordSubmitDirect", true, false, submit.httpStatus(),
                submit.bizCode(), submit.elapsedMs(), "超时草稿已结诊提交");
    }

    // ── 住院文书：回读草稿 → 补齐硬必填 → 保存并提交 ─────────────────────

    private Action handleInpatient(RoleSession doctor, long recordId, String title,
                                   BizSimProperties.Journey cfg) {
        CallResult detail = http.get("/patient/inpatient/record/detail?id=" + recordId, doctor.token());
        if (detail.bizCode() != 200) {
            return fail("住院文书", recordId, "", doctor.realName(), title,
                    "/patient/inpatient/record/detail", detail, "回读文书失败：" + detail.message());
        }
        JsonNode record = detail.data();
        int status = record.path("recordStatus").asInt(0);
        if (status != STATUS_DRAFT) {
            return skip("住院文书", recordId, record.path("patientName").asText(""),
                    doctor.realName(), title, "文书已不是草稿（状态 " + status + "），跳过");
        }

        int recordType = record.path("recordType").asInt(0);
        ObjectNode saveBody = buildInpatientSaveBody(record, recordType);
        CallResult saved = http.post("/patient/inpatient/record/save", doctor.token(), saveBody.toString());
        if (saved.bizCode() != 200) {
            return fail("住院文书", recordId, record.path("patientName").asText(""), doctor.realName(),
                    title, "/patient/inpatient/record/save", saved, "草稿补全保存失败：" + saved.message());
        }

        ObjectNode body = http.mapper().createObjectNode();
        ArrayNode ids = body.putArray("ids");
        ids.add(recordId);
        body.put("remark", "仿真催办办理：超时草稿补提");
        body.put("pin", cfg.getSignPin());

        CallResult submit = http.post("/patient/inpatient/record/submit", doctor.token(), body.toString());
        if (isVeto(submit)) {
            // 临床规则否决项与门诊强结诊同口径：留痕仍在 HIS，仿真确认后带 forceSubmit 再提一次。
            body.put("forceSubmit", true);
            submit = http.post("/patient/inpatient/record/submit", doctor.token(), body.toString());
        }
        if (submit.bizCode() != 200) {
            return fail("住院文书", recordId, record.path("patientName").asText(), doctor.realName(),
                    title, "/patient/inpatient/record/submit", submit, submit.message());
        }
        return new Action("住院文书", recordId, record.path("patientName").asText(), doctor.realName(),
                title, "/patient/inpatient/record/submit", true, false, submit.httpStatus(),
                submit.bizCode(), submit.elapsedMs(), "超时草稿已提交");
    }

    private ObjectNode buildInpatientSaveBody(JsonNode record, int recordType) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", record.path("id").asLong(0));
        body.put("admissionId", record.path("admissionId").asLong(0));
        body.put("recordType", recordType);
        body.put("recordTitle", text(record, "recordTitle"));

        copyText(body, record, "chiefComplaint", recordType == 1 ? "反复不适入院" : "");
        copyText(body, record, "presentIllness",
                recordType == 1 ? "患者入院后完善检查，予对症支持治疗，症状较前缓解。" : "");
        copyText(body, record, "pastHistory", recordType == 1 ? "否认慢性病史。" : "");
        copyText(body, record, "personalHistory", "");
        copyText(body, record, "familyHistory", "");
        copyText(body, record, "allergyHistory", recordType == 1 ? "否认药物及食物过敏史" : "");
        copyText(body, record, "temperature", recordType == 1 ? "36.5" : "");
        copyText(body, record, "pulse", recordType == 1 ? "78" : "");
        copyText(body, record, "respiration", recordType == 1 ? "18" : "");
        copyText(body, record, "systolicPressure", recordType == 1 ? "120" : "");
        copyText(body, record, "diastolicPressure", recordType == 1 ? "78" : "");
        copyText(body, record, "height", "");
        copyText(body, record, "weight", "");
        for (String field : List.of("generalCondition", "skinMucosa", "headNeck", "chestLung", "heart",
                "abdomen", "spineLimbs", "nervousSystem", "specialistExam", "auxiliaryExam",
                "treatmentPlan", "remark")) {
            copyText(body, record, field, "");
        }

        String diagnosisName = textOr(record, "diagnosisName", text(record, "admitDiagnosisName"));
        String diagnosisCode = textOr(record, "diagnosisCode", text(record, "admitDiagnosisCode"));
        body.put("diagnosisName", diagnosisName);
        body.put("diagnosisCode", diagnosisCode);
        boolean courseRecord = recordType == 2 || recordType == 3 || recordType == 6;
        copyText(body, record, "courseNote",
                courseRecord ? "患者目前病情平稳，继续当前治疗方案，观察病情变化。" : "");
        return body;
    }

    private boolean isVeto(CallResult result) {
        return result.httpStatus() == 409 || result.bizCode() == 409;
    }

    /** 按挂号反查排队号；查不到返回 0，后端结诊对 queueId=0 容错（只完结挂号、不碰队列）。 */
    private long resolveQueueId(RoleSession doctor, long registId, long deptId, long doctorId,
                                String visitDate) {
        if (registId <= 0) {
            return 0;
        }
        String date = visitDate == null || visitDate.isBlank() ? java.time.LocalDate.now().toString() : visitDate;
        String path = "/queue/listPage?deptId=" + deptId + "&doctorId=" + doctorId
                + "&visitDate=" + date + "&pageNum=1&pageSize=200";
        CallResult r = http.get(path, doctor.token());
        if (r.bizCode() != 200) {
            return 0;
        }
        JsonNode records = r.data().path("records");
        if (!records.isArray()) {
            return 0;
        }
        for (JsonNode n : records) {
            if (n.path("registId").asLong() == registId) {
                return n.path("id").asLong(0);
            }
        }
        return 0;
    }

    // ── 小工具 ──────────────────────────────────────────────────────────

    private void copyText(ObjectNode body, JsonNode record, String field, String fallback) {
        String v = text(record, field);
        if (v.isBlank()) {
            v = fallback;
        }
        if (!v.isBlank()) {
            body.put(field, v);
        }
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).asText("");
    }

    private static String textOr(JsonNode node, String field, String fallback) {
        String v = node.path(field).asText("");
        return v.isBlank() ? fallback : v;
    }

    private Action fail(String kind, long bizId, String patientName, String doctorName,
                        String title, String path, CallResult r, String reason) {
        return new Action(kind, bizId, patientName, doctorName, title, path, false, false,
                r.httpStatus(), r.bizCode(), r.elapsedMs(), reason);
    }

    private Action skip(String kind, long bizId, String patientName, String doctorName,
                        String title, String reason) {
        return new Action(kind, bizId, patientName, doctorName, title, "", true, true,
                null, null, 0L, reason);
    }
}
