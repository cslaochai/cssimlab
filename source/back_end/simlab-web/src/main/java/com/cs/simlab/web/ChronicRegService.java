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
 * 门诊慢特病备案仿真：医保经办按天滚动受理，每天少量几条。
 *
 * <p>患者备案是窗口按天办出来的业务，不是一次性铺满全量：
 * <ol>
 *   <li>病种从 HIS 启用中的病种目录取（排除 VFY* 自动化夹具）；</li>
 *   <li>候选患者从真实住院诊断里按病种 ICD 匹配，且该病种当前没有有效备案；</li>
 *   <li>备案提交走医保结算员岗位（insurance，10027）的会话调 HIS 真实接口
 *       {@code POST /charge/ybChronic/regUpsert}，单号/状态/重复校验都由 HIS 自己落库。</li>
 * </ol>
 *
 * <p>按日配额（maxPerDay）重置；同一患者同一病种已有有效备案会直接跳过，不重复造单。
 */
@Service
public class ChronicRegService {

    private static final Logger log = LoggerFactory.getLogger(ChronicRegService.class);
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final List<String> COMMON_CODES = List.of("MZ001", "MZ002", "MZ003", "MZ004");

    private final BizSimProperties props;
    private final JourneyService journey;
    private final JsonHttp http;
    private final HisDbDirectory hisDb;
    private final Random random;

    private final LongAdder createdTotal = new LongAdder();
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

    /** 一轮巡检：按日配额补备案，单轮最多 maxNewPerRound 条。 */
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
        RoleSession session = pool.one("insurance");
        if (session == null) {
            noteFailure("-", "慢特病备案", "岗位池缺少医保结算员（insurance）会话");
            return status();
        }
        session = pool.reloginOrSelf(session, cfg.getTokenRefreshMinutes());

        int quota = Math.max(0, cfg.getMaxPerDay() - todayCount.getOrDefault("created", 0));
        int budget = Math.min(Math.max(1, cfg.getMaxNewPerRound()), quota);
        if (budget <= 0) {
            return status();
        }

        List<JsonNode> catalogs = loadCatalogs(session);
        if (catalogs.isEmpty()) {
            return status();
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
                noteRecent("skip", session.realName(), "-", "未找到无有效备案的匹配患者", true);
                log.info("慢特病备案跳过：本轮未找到无有效备案的匹配患者");
                continue;
            }
            submitOne(cfg, session, catalog, candidate);
        }
        return status();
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

    private void submitOne(BizSimProperties.ChronicReg cfg, RoleSession session,
                           JsonNode catalog, ChronicCandidate candidate) {
        String diseaseCode = catalog.path("diseaseCode").asText("");
        String diseaseName = catalog.path("diseaseName").asText("");
        int defaultMonths = catalog.path("defaultValidMonths").isMissingNode()
                || catalog.path("defaultValidMonths").isNull()
                ? 0 : catalog.path("defaultValidMonths").asInt(0);
        boolean longTerm = defaultMonths <= 0 || random.nextDouble() < cfg.getLongRate();
        boolean expiring = !longTerm && random.nextDouble() < cfg.getExpiringRate();

        LocalDate today = LocalDate.now();
        LocalDate certifyDate;
        LocalDate registerDate;
        LocalDate validStart;
        LocalDate validEnd = null;
        if (expiring) {
            // 待续备样本：有效期快到期，备案日期是过去（历史已备案、现在只剩十来天）
            validEnd = today.plusDays(10 + random.nextInt(21));
            validStart = validEnd.minusMonths(defaultMonths);
            certifyDate = validStart.minusDays(random.nextInt(14));
            registerDate = validStart;
        } else {
            // 当天窗口受理：今天备案、今天生效，诊断日期在前几天
            certifyDate = today.minusDays(random.nextInt(11));
            registerDate = today;
            validStart = today;
            if (!longTerm) {
                validEnd = validStart.plusMonths(defaultMonths);
            }
        }

        String icdCode = candidate.icdCode() == null || candidate.icdCode().isBlank()
                ? catalog.path("icdCode").asText("") : candidate.icdCode();
        String icdName = candidate.icdName() == null ? "" : candidate.icdName().trim();
        String diagnosis = icdName.isBlank()
                ? diseaseName + "（目录编码 " + catalog.path("icdCode").asText("") + "）"
                : icdName + "（" + icdCode + "）";

        ObjectNode body = http.mapper().createObjectNode();
        body.put("patientId", candidate.patientId());
        body.put("patientName", candidate.patientName());
        body.put("patientNo", candidate.patientNo());
        if (candidate.medicalInsuranceNo() != null && !candidate.medicalInsuranceNo().isBlank()) {
            body.put("medicalInsuranceNo", candidate.medicalInsuranceNo());
        }
        body.put("catalogId", catalog.path("id").asLong());
        if (candidate.deptId() > 0) {
            body.put("certifyDeptId", candidate.deptId());
            if (candidate.deptName() != null) {
                body.put("certifyDeptName", candidate.deptName());
            }
        }
        if (candidate.doctorName() != null && !candidate.doctorName().isBlank()) {
            body.put("certifyDoctorName", candidate.doctorName());
        }
        body.put("certifyDate", certifyDate.toString());
        body.put("certifyBasis", diagnosis + "诊断明确，结合住院/门诊病历及检查结果，符合"
                + diseaseName + "门诊慢特病备案条件。");
        body.put("registerDeptName", "医保科");
        body.put("registerDate", registerDate.toString());
        body.put("validStart", validStart.toString());
        if (validEnd != null) {
            body.put("validEnd", validEnd.toString());
        }
        body.put("remark", "窗口受理并完成备案");

        CallResult r = http.post("/charge/ybChronic/regUpsert", session.token(), body.toString());
        if (r.bizCode() == 200) {
            String regNo = r.data().path("regNo").asText("");
            bump("created");
            createdTotal.increment();
            noteRecent("created", session.realName(), regNo,
                    candidate.patientName() + " / " + diseaseName + " / " + candidate.deptName(), true);
            log.info("慢特病备案已生成：{} {}（{}，{}，有效期 {} ~ {}）",
                    regNo, candidate.patientName(), diseaseName, diseaseCode, validStart,
                    validEnd == null ? "长期" : validEnd);
        } else if (r.bizCode() == 400 && r.message() != null && r.message().contains("已有有效备案")) {
            noteRecent("skip", session.realName(), "-",
                    candidate.patientName() + " / " + diseaseName + " 已有有效备案", true);
            log.info("慢特病备案跳过：{} {} 已有有效备案", candidate.patientName(), diseaseName);
        } else {
            failedTotal.increment();
            noteFailure(session.realName(), "备案 " + candidate.patientName() + " / " + diseaseName,
                    r.bizCode() + " " + r.message());
            log.warn("慢特病备案失败：{} / {} -> code={} {}", diseaseCode, candidate.patientName(),
                    r.bizCode(), r.message());
        }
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

    /** 只读运行态：给观察台/联调查看，不做写操作。 */
    public synchronized Map<String, Object> status() {
        BizSimProperties.ChronicReg cfg = props.getChronicReg();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", cfg.isEnabled());
        m.put("auto", cfg.isAuto());
        m.put("tickMinutes", cfg.getTickMinutes());
        m.put("uptimeSec", Duration.between(startedAt, Instant.now()).getSeconds());
        m.put("maxPerDay", cfg.getMaxPerDay());
        m.put("maxNewPerRound", cfg.getMaxNewPerRound());
        m.put("poolReady", poolReady());
        Map<String, Object> today = new LinkedHashMap<>();
        today.put("day", counterDate.toString());
        today.put("created", todayCount.getOrDefault("created", 0));
        m.put("today", today);
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("createdTotal", createdTotal.sum());
        metrics.put("failedTotal", failedTotal.sum());
        m.put("metrics", metrics);
        m.put("recent", new ArrayList<>(recent));
        m.put("failures", new ArrayList<>(failures));
        return m;
    }
}