package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.HisDbDirectory;
import com.cs.simlab.biz.journey.HisDbDirectory.ChronicCandidate;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;

/**
 * 门诊慢特病申请审批仿真：医生按日发起，医保岗滚动审核。
 *
 * <p>日常节拍不使用历史维护接口直接写有效待遇：
 * <ol>
 *   <li>从真实住院诊断中匹配启用病种，排除在途申请和有效待遇；</li>
 *   <li>由诊断科室的医师会话调 {@code /doctorApplySubmit} 提交待审核申请；</li>
 *   <li>医保会话只处理带仿真标记的申请，调 {@code /applyApprove} 或 {@code /applyReject}；</li>
 *   <li>审核通过后由 HIS 回填备案人、备案日期和待遇有效期。</li>
 * </ol>
 *
 * <p>按日申请配额重置；审核可在后续轮次完成，避免申请和审核像同一秒由同一人办完。
 */
@Service
public class ChronicRegService {

    private static final Logger log = LoggerFactory.getLogger(ChronicRegService.class);
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final List<String> COMMON_CODES = List.of("MZ001", "MZ002", "MZ003", "MZ004");
    private static final String SEED_TAG = "SIM_SEED:chronic-apply";

    private final BizSimProperties props;
    private final JourneyService journey;
    private final JsonHttp http;
    private final HisDbDirectory hisDb;
    private final Random random;

    private final LongAdder appliedTotal = new LongAdder();
    private final LongAdder approvedTotal = new LongAdder();
    private final LongAdder rejectedTotal = new LongAdder();
    private final LongAdder failedTotal = new LongAdder();
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    private final Deque<String> failures = new ArrayDeque<>();

    private final Map<String, Integer> todayCount = new LinkedHashMap<>();
    private LocalDate counterDate = LocalDate.now();
    private final Instant startedAt = Instant.now();

    public ChronicRegService(BizSimProperties props, JourneyService journey) {
        this.props = props;
        this.journey = journey;
        this.http = new JsonHttp(props.getBaseUrl());
        this.hisDb = HisDbDirectory.from(props);
        long seed = props.getSeed() == 0 ? System.nanoTime() : props.getSeed() ^ 0x43A0C1DL;
        this.random = new Random(seed);
    }

    public boolean poolReady() {
        RolePool pool = journey.pool();
        return pool != null && !pool.all("insurance").isEmpty();
    }

    /** 一轮巡检：先审核历史待办，再按日配额提交新申请。 */
    public synchronized Map<String, Object> sweep() {
        BizSimProperties.ChronicReg cfg = props.getChronicReg();
        resetDailyIfNeeded();
        RolePool pool = journey.pool();
        if (pool == null) {
            try {
                journey.init(false);
                pool = journey.pool();
            } catch (Exception e) {
                noteFailure("-", "初始化岗位池", e.getMessage());
                return status();
            }
        }
        if (pool == null) {
            return status();
        }
        RoleSession insurance = pool.one("insurance");
        if (insurance == null) {
            noteFailure("-", "慢特病审核", "岗位池缺少医保经办会话（insurance/10027）");
            return status();
        }
        insurance = pool.reloginOrSelf(insurance, cfg.getTokenRefreshMinutes());

        List<JsonNode> catalogs = loadCatalogs(insurance);
        if (catalogs.isEmpty()) {
            return status();
        }
        Map<String, Integer> monthsByCatalog = new LinkedHashMap<>();
        for (JsonNode catalog : catalogs) {
            monthsByCatalog.put(catalog.path("id").asText(),
                    catalog.path("defaultValidMonths").asInt(0));
        }

        approvePending(cfg, insurance, monthsByCatalog);
        submitApplications(cfg, pool, insurance, catalogs);
        return status();
    }

    private void approvePending(BizSimProperties.ChronicReg cfg, RoleSession insurance,
                                Map<String, Integer> monthsByCatalog) {
        int budget = Math.max(0, cfg.getApprovePerRound());
        if (budget == 0) {
            return;
        }
        List<JsonNode> pending = loadApplications(insurance, 0, 50);
        for (JsonNode row : pending) {
            if (budget <= 0) {
                break;
            }
            if (!isSeedApplication(row)) {
                continue;
            }
            budget--;
            String id = row.path("id").asText("");
            String regNo = row.path("regNo").asText("");
            String patientName = row.path("patientName").asText("");
            String diseaseName = row.path("diseaseName").asText("");
            boolean reject = random.nextDouble() < clampRate(cfg.getRejectRate());
            if (reject) {
                rejectOne(insurance, id, regNo, patientName, diseaseName);
            } else {
                int months = monthsByCatalog.getOrDefault(row.path("catalogId").asText(""), 0);
                approveOne(cfg, insurance, id, regNo, patientName, diseaseName, months);
            }
        }
    }

    private void approveOne(BizSimProperties.ChronicReg cfg, RoleSession insurance, String id,
                            String regNo, String patientName, String diseaseName, int defaultMonths) {
        LocalDate today = LocalDate.now();
        boolean longTerm = defaultMonths <= 0 || random.nextDouble() < clampRate(cfg.getLongRate());
        LocalDate validEnd = longTerm ? null : today.plusMonths(defaultMonths);

        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", id);
        body.put("registerDate", today.toString());
        body.put("validStart", today.toString());
        if (validEnd != null) {
            body.put("validEnd", validEnd.toString());
        }

        CallResult r = http.post("/charge/ybChronic/applyApprove", insurance.token(), body.toString());
        if (r.bizCode() == 200) {
            approvedTotal.increment();
            bump("approved");
            noteRecent("approved", insurance.realName(), regNo,
                    patientName + " / " + diseaseName + " / " + (validEnd == null ? "长期" : validEnd.toString()),
                    true);
            log.info("慢特病申请审核通过：{} {}（{}，有效期 {} ~ {}）",
                    regNo, patientName, diseaseName, today, validEnd == null ? "长期" : validEnd);
        } else {
            failedTotal.increment();
            noteFailure(insurance.realName(), "审核通过 " + regNo, r.bizCode() + " " + r.message());
        }
    }

    private void rejectOne(RoleSession insurance, String id, String regNo,
                           String patientName, String diseaseName) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", id);
        body.put("reason", "诊断依据或检查材料不充分，请补充近期检查报告后重新申请。");

        CallResult r = http.post("/charge/ybChronic/applyReject", insurance.token(), body.toString());
        if (r.bizCode() == 200) {
            rejectedTotal.increment();
            bump("rejected");
            noteRecent("rejected", insurance.realName(), regNo,
                    patientName + " / " + diseaseName + " 材料不足", true);
            log.info("慢特病申请驳回：{} {}（{}）", regNo, patientName, diseaseName);
        } else {
            failedTotal.increment();
            noteFailure(insurance.realName(), "驳回申请 " + regNo, r.bizCode() + " " + r.message());
        }
    }

    private void submitApplications(BizSimProperties.ChronicReg cfg, RolePool pool,
                                    RoleSession insurance, List<JsonNode> catalogs) {
        int submittedToday = countSubmittedToday(insurance);
        int quota = Math.max(0, cfg.getMaxPerDay() - submittedToday);
        int budget = Math.min(Math.max(1, cfg.getMaxNewPerRound()), quota);
        if (budget <= 0) {
            return;
        }

        List<JsonNode> weighted = new ArrayList<>();
        for (JsonNode c : catalogs) {
            int times = COMMON_CODES.contains(c.path("diseaseCode").asText("")) ? 4 : 1;
            for (int i = 0; i < times; i++) {
                weighted.add(c);
            }
        }
        Collections.shuffle(weighted, random);

        Set<String> used = new HashSet<>();
        for (int n = 0; n < budget; n++) {
            JsonNode catalog = null;
            ChronicCandidate candidate = null;
            for (int attempt = 0; attempt < 12 && candidate == null; attempt++) {
                catalog = weighted.get(random.nextInt(weighted.size()));
                String diseaseCode = catalog.path("diseaseCode").asText("");
                String icd = catalog.path("icdCode").asText("");
                List<ChronicCandidate> candidates = hisDb.chronicCandidates(icd, diseaseCode, 30);
                if (candidates.isEmpty()) {
                    continue;
                }
                ChronicCandidate pick = candidates.get(random.nextInt(candidates.size()));
                String key = pick.patientId() + ":" + diseaseCode;
                if (used.contains(key)) {
                    continue;
                }
                used.add(key);
                candidate = pick;
            }
            if (catalog == null || candidate == null) {
                noteRecent("skip", "-", "-", "未找到无在途申请/有效待遇的匹配患者", true);
                continue;
            }

            RoleSession doctor = pool.doctorForDeptOrLogin(candidate.deptId());
            if (doctor == null) {
                noteRecent("skip", "-", "-",
                        candidate.deptName() + " 无可用医师会话，跳过 " + candidate.patientName(), true);
                continue;
            }
            doctor = pool.reloginOrSelf(doctor, cfg.getTokenRefreshMinutes());
            submitOne(doctor, catalog, candidate);
        }
    }

    private void submitOne(RoleSession doctor, JsonNode catalog, ChronicCandidate candidate) {
        String diseaseCode = catalog.path("diseaseCode").asText("");
        String diseaseName = catalog.path("diseaseName").asText("");
        LocalDate certifyDate = candidate.diagnoseDate() != null
                ? candidate.diagnoseDate()
                : LocalDate.now().minusDays(random.nextInt(1, 11));

        String icdCode = candidate.icdCode() == null || candidate.icdCode().isBlank()
                ? catalog.path("icdCode").asText("") : candidate.icdCode();
        String icdName = candidate.icdName() == null ? "" : candidate.icdName().trim();
        String diagnosis = icdName.isBlank()
                ? diseaseName + "（目录编码 " + catalog.path("icdCode").asText("") + "）"
                : icdName + "（" + icdCode + "）";

        ObjectNode body = http.mapper().createObjectNode();
        body.put("patientId", candidate.patientId());
        body.put("catalogId", catalog.path("id").asLong());
        body.put("certifyDate", certifyDate.toString());
        body.put("certifyBasis", diagnosis + "诊断明确，结合住院病历、检验检查结果及用药记录，"
                + "患者病情符合" + diseaseName + "门诊慢特病申请条件，提交医保审核。");
        body.put("remark", SEED_TAG + " 医生发起慢特病待遇申请");

        CallResult r = http.post("/charge/ybChronic/doctorApplySubmit", doctor.token(), body.toString());
        if (r.bizCode() == 200) {
            String regNo = r.data() == null ? "" : r.data().path("regNo").asText("");
            appliedTotal.increment();
            bump("applied");
            noteRecent("applied", doctor.realName(), regNo,
                    candidate.patientName() + " / " + diseaseName + " / " + candidate.deptName(), true);
            log.info("慢特病医生申请已提交：{} {}（{}，诊断日期 {}）",
                    regNo, candidate.patientName(), diseaseName, certifyDate);
        } else if (r.bizCode() == 400 && isDuplicateMessage(r.message())) {
            noteRecent("skip", doctor.realName(), "-",
                    candidate.patientName() + " / " + diseaseName + " 已有申请或有效待遇", true);
        } else {
            failedTotal.increment();
            noteFailure(doctor.realName(), "提交申请 " + candidate.patientName() + " / " + diseaseName,
                    r.bizCode() + " " + r.message());
        }
    }

    private List<JsonNode> loadCatalogs(RoleSession session) {
        CallResult r = http.get("/charge/ybChronic/catalogSelectList", session.token());
        if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            noteFailure(session.realName(), "查病种目录", r.bizCode() + " " + r.message());
            return List.of();
        }
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode c : r.data()) {
            String code = c.path("diseaseCode").asText("");
            String icd = c.path("icdCode").asText("");
            if (code.isBlank() || code.startsWith("VFY") || icd.isBlank()
                    || c.path("status").asInt(1) != 1) {
                continue;
            }
            out.add(c);
        }
        return out;
    }

    private List<JsonNode> loadApplications(RoleSession session, Integer status, int pageSize) {
        int size = Math.max(1, Math.min(pageSize, 100));
        String path = "/charge/ybChronic/regListPage?pageNum=1&pageSize=" + size
                + (status == null ? "" : "&regStatus=" + status);
        CallResult r = http.get(path, session.token());
        if (r.bizCode() != 200 || r.data() == null) {
            noteFailure(session.realName(), "查慢特病申请", r.bizCode() + " " + r.message());
            return List.of();
        }
        JsonNode records = r.data().path("records");
        if (!records.isArray()) {
            return List.of();
        }
        List<JsonNode> out = new ArrayList<>();
        records.forEach(out::add);
        return out;
    }

    private int countSubmittedToday(RoleSession insurance) {
        String prefix = LocalDate.now() + " ";
        int count = 0;
        for (JsonNode row : loadApplications(insurance, null, 100)) {
            String submitTime = row.path("submitTime").asText("");
            if (submitTime.startsWith(prefix) && isSeedApplication(row)) {
                count++;
            }
        }
        return count;
    }

    private boolean isSeedApplication(JsonNode row) {
        return row.path("remark").asText("").contains(SEED_TAG);
    }

    private boolean isDuplicateMessage(String message) {
        if (message == null) {
            return false;
        }
        return message.contains("已有有效备案") || message.contains("已有待审核")
                || message.contains("已有进行中的申请") || message.contains("重复");
    }

    private double clampRate(double rate) {
        return Math.max(0, Math.min(1, rate));
    }

    private void resetDailyIfNeeded() {
        LocalDate today = LocalDate.now();
        if (!today.equals(counterDate)) {
            counterDate = today;
            todayCount.clear();
        }
    }

    private void bump(String key) {
        todayCount.merge(key, 1, Integer::sum);
    }

    private void noteFailure(String who, String step, String message) {
        String line = HHMM.format(LocalTime.now()) + " " + who + " " + step + "：" + message;
        failures.addFirst(line);
        while (failures.size() > 30) {
            failures.removeLast();
        }
        noteRecent("fail", who, step, message, false);
    }

    private void noteRecent(String kind, String actor, String ref, String detail, boolean ok) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("at", HHMM.format(LocalTime.now()));
        row.put("kind", kind);
        row.put("actor", actor);
        row.put("ref", ref);
        row.put("detail", detail);
        row.put("ok", ok);
        recent.addFirst(row);
        while (recent.size() > 40) {
            recent.removeLast();
        }
    }

    /** 只读运行态：给观察台/联调查看，不暴露启停或审核按钮。 */
    public synchronized Map<String, Object> status() {
        BizSimProperties.ChronicReg cfg = props.getChronicReg();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", cfg.isEnabled());
        m.put("auto", cfg.isAuto());
        m.put("tickMinutes", cfg.getTickMinutes());
        m.put("uptimeSec", Duration.between(startedAt, Instant.now()).getSeconds());
        m.put("maxPerDay", cfg.getMaxPerDay());
        m.put("maxNewPerRound", cfg.getMaxNewPerRound());
        m.put("approvePerRound", cfg.getApprovePerRound());
        m.put("poolReady", poolReady());
        Map<String, Object> today = new LinkedHashMap<>();
        today.put("day", counterDate.toString());
        today.put("applied", todayCount.getOrDefault("applied", 0));
        today.put("approved", todayCount.getOrDefault("approved", 0));
        today.put("rejected", todayCount.getOrDefault("rejected", 0));
        m.put("today", today);
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("appliedTotal", appliedTotal.sum());
        metrics.put("approvedTotal", approvedTotal.sum());
        metrics.put("rejectedTotal", rejectedTotal.sum());
        metrics.put("failedTotal", failedTotal.sum());
        // 兼容旧观察台字段：createdTotal 只统计审核通过、真正形成待遇的申请。
        metrics.put("createdTotal", approvedTotal.sum());
        m.put("metrics", metrics);
        m.put("recent", new ArrayList<>(recent));
        m.put("failures", new ArrayList<>(failures));
        return m;
    }
}
