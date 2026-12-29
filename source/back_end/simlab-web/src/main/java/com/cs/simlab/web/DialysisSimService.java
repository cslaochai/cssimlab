package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.LongAdder;

/**
 * 血液净化闭环：在透患者排班 → 上机 → 下机。
 *
 * <p><b>为什么不新造透析患者</b>：透析档案是肾内科/血透室建档的长期随访对象，凭空造一个
 * 「新病人」等于伪造病历。这里只消化已有档里状态为「在透」的患者，按有效处方排当天班。
 *
 * <p><b>三班时段是真口径</b>：上午 08:00、下午 13:00、夜间 18:00；同一机位同一时段只坐一个人
 * （HIS 侧有唯一键守卫，撞了会直接报「机位已被占用」）。上机要称透前体重、查通路，下机要称
 * 透后体重并由 HIS 算超滤量，所以透后体重必须小于透前，否则 HIS 会把单子挡回来。
 *
 * <p>全部走 HIS 真实接口（{@code /medicaltech/dialysis/*}）。
 */
@Component
public class DialysisSimService {

    private static final Logger log = LoggerFactory.getLogger(DialysisSimService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 时段开始时间：上午/下午/夜间。 */
    private static final LocalTime[] SLOT_START = {
            null, LocalTime.of(8, 0), LocalTime.of(13, 0), LocalTime.of(18, 0)
    };

    private final BizSimProperties props;
    private final JourneyService journey;
    private final JsonHttp http;

    private final LongAdder scheduled = new LongAdder();
    private final LongAdder started = new LongAdder();
    private final LongAdder finished = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final List<String> failures = new CopyOnWriteArrayList<>();
    private final Instant startedAt = Instant.now();
    private final Map<String, Long> coolUntil = new ConcurrentHashMap<>();

    public DialysisSimService(BizSimProperties props, JourneyService journey) {
        this.props = props;
        this.journey = journey;
        this.http = new JsonHttp(props.getBaseUrl());
    }

    public boolean poolReady() {
        RolePool pool = poolOrNull();
        return pool != null && !pool.all("medtech").isEmpty();
    }

    private RolePool poolOrNull() {
        RolePool pool = journey.pool();
        if (pool == null) {
            try {
                journey.init();
                pool = journey.pool();
            } catch (Exception e) {
                addFailure("-", "初始化岗位", e.getMessage());
                return null;
            }
        }
        return pool;
    }

    // ── 一轮 ────────────────────────────────────────────

    public synchronized Map<String, Object> sweep() {
        BizSimProperties.Dialysis cfg = props.getDialysis();
        RolePool pool = poolOrNull();
        if (pool == null) {
            return status();
        }
        RoleSession nurse = pool.one("medtech");
        if (nurse == null) {
            addFailure("-", "血透巡检", "岗位池缺少医技人员（medtech）会话");
            return status();
        }
        nurse = pool.reloginOrSelf(nurse, 30);

        LocalDate today = LocalDate.now();
        List<JsonNode> archives = onDialysisArchives(nurse);
        if (archives.isEmpty()) {
            return status();
        }
        List<JsonNode> machines = usableMachines(nurse);
        if (machines.isEmpty()) {
            addFailure(nurse.realName(), "血透巡检", "没有可用透析机位");
            return status();
        }
        List<JsonNode> sessions = todaySessions(nurse, today);

        int budget = Math.max(0, cfg.getMaxPerRound());
        for (JsonNode archive : archives) {
            if (budget <= 0) {
                break;
            }
            long archiveId = archive.path("id").asLong(0);
            if (archiveId <= 0 || cooled("archive:" + archiveId)) {
                continue;
            }
            JsonNode session = sessionOf(sessions, archiveId);
            if (session == null) {
                if (schedule(cfg, nurse, archive, machines, sessions, today)) {
                    budget--;
                }
                continue;
            }
            int st = session.path("status").asInt(0);
            if (st == 1) {
                if (slotStarted(session.path("timeSlot").asInt(0), LocalTime.now())
                        && start(cfg, nurse, archive, session)) {
                    budget--;
                }
            } else if (st == 2) {
                LocalDateTime on = parseTime(session.path("onTime").asText(""));
                if (on != null && Duration.between(on, LocalDateTime.now()).toMinutes()
                        >= Math.max(1, cfg.getFinishAfterMinutes()) && finish(cfg, nurse, archive, session)) {
                    budget--;
                }
            }
        }
        return status();
    }

    // ── 三件事 ────────────────────────────────────────────

    private boolean schedule(BizSimProperties.Dialysis cfg, RoleSession nurse, JsonNode archive,
                             List<JsonNode> machines, List<JsonNode> sessions, LocalDate today) {
        LocalTime now = LocalTime.now();
        if (now.isBefore(LocalTime.of(7, 30)) || now.isAfter(LocalTime.of(16, 0))) {
            // 血透室只在 07:30–16:00 排当天的两班（夜间班留给急症，不由巡检排）
            return false;
        }
        int slot = now.isBefore(LocalTime.of(13, 0)) ? 1 : 2;
        JsonNode machine = freeMachine(machines, sessions, slot);
        if (machine == null) {
            addFailure(nurse.realName(), "血透排班", "时段 " + slot + " 机位已排满");
            coolUntil.put("archive:" + archive.path("id").asLong(0), minutesLater(cfg.getCooldownMinutes()));
            return false;
        }
        long archiveId = archive.path("id").asLong(0);
        long machineId = machine.path("id").asLong(0);
        ObjectNode body = http.mapper().createObjectNode();
        body.put("archiveId", archiveId);
        body.put("dialysisDate", today.format(DateTimeFormatter.ISO_DATE));
        body.put("timeSlot", slot);
        body.put("machineId", machineId);
        body.put("remark", "常规透析排班");
        CallResult res = http.post("/medicaltech/dialysis/session/schedule", nurse.token(), body.toString());
        if (res.bizCode() != 200) {
            addFailure(nurse.realName(), "血透排班 " + archive.path("patientName").asText(""),
                    res.bizCode() + " " + res.message());
            coolUntil.put("archive:" + archiveId, minutesLater(cfg.getCooldownMinutes()));
            return false;
        }
        // 新排的班要参与本轮后续的机位占用判断，否则同轮会把同一机位排给第二个人
        sessions.add(res.data());
        scheduled.increment();
        return true;
    }

    private boolean start(BizSimProperties.Dialysis cfg, RoleSession nurse, JsonNode archive, JsonNode session) {
        long id = session.path("id").asLong(0);
        long archiveId = archive.path("id").asLong(0);
        BigDecimal dry = decimal(archive.path("dryWeight"), new BigDecimal("60.0"));
        // 透前体重＝干体重 + 间期增重（2.0kg 上下），保证透后体重一定小于透前
        BigDecimal before = dry.add(new BigDecimal("2.1")).setScale(1, java.math.RoundingMode.HALF_UP);
        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", id);
        body.put("beforeWeight", before);
        body.put("accessCheck", "内瘘震颤良好，穿刺点无渗血，双人核对身份与透析器型号一致");
        body.put("onTime", LocalDateTime.now().withNano(0).format(TS));
        CallResult res = http.post("/medicaltech/dialysis/session/start", nurse.token(), body.toString());
        if (res.bizCode() != 200) {
            addFailure(nurse.realName(), "血透上机 " + archive.path("patientName").asText(""),
                    res.bizCode() + " " + res.message());
            coolUntil.put("archive:" + archiveId, minutesLater(cfg.getCooldownMinutes()));
            return false;
        }
        started.increment();
        return true;
    }

    private boolean finish(BizSimProperties.Dialysis cfg, RoleSession nurse, JsonNode archive, JsonNode session) {
        long archiveId = archive.path("id").asLong(0);
        BigDecimal dry = decimal(archive.path("dryWeight"), new BigDecimal("60.0"));
        BigDecimal after = dry.add(new BigDecimal("0.2")).setScale(1, java.math.RoundingMode.HALF_UP);
        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", session.path("id").asLong(0));
        body.put("afterWeight", after);
        body.put("offTime", LocalDateTime.now().withNano(0).format(TS));
        body.put("remark", "透析过程平稳，无胸闷寒战，穿刺点压迫止血良好");
        CallResult res = http.post("/medicaltech/dialysis/session/finish", nurse.token(), body.toString());
        if (res.bizCode() != 200) {
            addFailure(nurse.realName(), "血透下机 " + archive.path("patientName").asText(""),
                    res.bizCode() + " " + res.message());
            coolUntil.put("archive:" + archiveId, minutesLater(cfg.getCooldownMinutes()));
            return false;
        }
        finished.increment();
        return true;
    }

    // ── 取数 ────────────────────────────────────────────

    private List<JsonNode> onDialysisArchives(RoleSession session) {
        List<JsonNode> out = new ArrayList<>();
        ObjectNode body = http.mapper().createObjectNode();
        body.put("pageNum", 1);
        body.put("pageSize", 50);
        body.put("status", 1);
        CallResult res = http.post("/medicaltech/dialysis/archive/listPage", session.token(), body.toString());
        if (res.bizCode() != 200) {
            addFailure(session.realName(), "查透析档案", res.bizCode() + " " + res.message());
            return out;
        }
        for (JsonNode n : res.data().path("records")) {
            if (n.path("activePrescriptionId").asLong(0) > 0) {
                // 没有有效处方的档案排不了班：时长/干体重都从处方来
                out.add(n);
            }
        }
        return out;
    }

    private List<JsonNode> usableMachines(RoleSession session) {
        List<JsonNode> out = new ArrayList<>();
        CallResult res = http.get("/medicaltech/dialysis/machine/selectList", session.token());
        if (res.bizCode() != 200) {
            addFailure(session.realName(), "查透析机位", res.bizCode() + " " + res.message());
            return out;
        }
        for (JsonNode n : res.data()) {
            if (n.path("status").asInt(0) == 1) {
                out.add(n);
            }
        }
        return out;
    }

    private List<JsonNode> todaySessions(RoleSession session, LocalDate today) {
        List<JsonNode> out = new ArrayList<>();
        ObjectNode body = http.mapper().createObjectNode();
        body.put("pageNum", 1);
        body.put("pageSize", 200);
        body.put("startDate", today.format(DateTimeFormatter.ISO_DATE));
        body.put("endDate", today.format(DateTimeFormatter.ISO_DATE));
        CallResult res = http.post("/medicaltech/dialysis/session/listPage", session.token(), body.toString());
        if (res.bizCode() != 200) {
            addFailure(session.realName(), "查今日透析单", res.bizCode() + " " + res.message());
            return out;
        }
        for (JsonNode n : res.data().path("records")) {
            // 已取消的单不占机位、也不该拦住再排班
            if (n.path("status").asInt(0) != 4) {
                out.add(n);
            }
        }
        return out;
    }

    /** 同一档案当天取最新一条未取消的治疗单（重排后旧单会被取消）。 */
    private JsonNode sessionOf(List<JsonNode> sessions, long archiveId) {
        JsonNode hit = null;
        for (JsonNode s : sessions) {
            if (s.path("archiveId").asLong(0) == archiveId) {
                hit = s;
            }
        }
        return hit;
    }

    private JsonNode freeMachine(List<JsonNode> machines, List<JsonNode> sessions, int slot) {
        Set<Long> busy = new HashSet<>();
        for (JsonNode s : sessions) {
            if (s.path("timeSlot").asInt(0) == slot && s.path("status").asInt(0) != 4) {
                busy.add(s.path("machineId").asLong(0));
            }
        }
        for (JsonNode m : machines) {
            if (!busy.contains(m.path("id").asLong(0))) {
                return m;
            }
        }
        return null;
    }

    private boolean slotStarted(int slot, LocalTime now) {
        LocalTime start = slot >= 1 && slot <= 3 ? SLOT_START[slot] : null;
        return start != null && !now.isBefore(start);
    }

    private LocalDateTime parseTime(String text) {
        if (text == null || text.length() < 16) {
            return null;
        }
        try {
            return LocalDateTime.parse(text.substring(0, 19).replace('T', ' '), TS);
        } catch (Exception e) {
            return null;
        }
    }

    private BigDecimal decimal(JsonNode node, BigDecimal fallback) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return fallback;
        }
        try {
            return new BigDecimal(node.asText());
        } catch (Exception e) {
            return fallback;
        }
    }

    // ── 冷却与统计 ────────────────────────────────────────────

    private boolean cooled(String key) {
        Long until = coolUntil.get(key);
        return until != null && until > System.currentTimeMillis();
    }

    private long minutesLater(int minutes) {
        return System.currentTimeMillis() + Math.max(1, minutes) * 60_000L;
    }

    private void addFailure(String who, String step, String detail) {
        failed.increment();
        String line = (who == null ? "-" : who) + " | " + step + " | " + (detail == null ? "" : detail);
        failures.add(0, line);
        while (failures.size() > 50) {
            failures.remove(failures.size() - 1);
        }
        log.warn("血透闭环：{}", line);
    }

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", props.getDialysis().isEnabled());
        m.put("scheduled", scheduled.sum());
        m.put("started", started.sum());
        m.put("finished", finished.sum());
        m.put("failed", failed.sum());
        m.put("uptimeMinutes", (System.currentTimeMillis() - startedAt.toEpochMilli()) / 60000);
        m.put("recentFailures", new ArrayList<>(failures).subList(0, Math.min(5, failures.size())));
        return m;
    }
}
