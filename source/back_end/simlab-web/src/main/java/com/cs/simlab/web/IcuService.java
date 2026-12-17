package com.cs.simlab.web;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.auth.Session;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * ICU 专科监护链路：在院患者入 ICU → 按间隔登记床边监护记录 → 到点出科。
 *
 * <p>患者来源是 HIS「可入科候选」（在院且无在科记录），不凭空造病人；
 * 入出科与监护记录全部走 ICU 护士长会话（角色 10021 有 ipd:icu:add/edit），
 * 和页面手工操作是同一套权限与业务校验。ICU 床的床旁监护仪（MON-07..18）
 * 门禁认 ICU 在科记录，有患者在科期间遥测与波形才真正跑起来。
 */
@Service
public class IcuService {

    private static final Logger log = LoggerFactory.getLogger(IcuService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 常见 ICU 入科诊断。 */
    private static final String[] IN_DIAGS = {
            "重症肺炎", "急性呼吸衰竭", "脓毒症休克", "急性心力衰竭",
            "脑出血术后", "多发伤", "重症急性胰腺炎", "慢性阻塞性肺疾病急性加重"
    };

    private final BizSimProperties props;
    private final JourneyService journey;
    private final JsonHttp http;
    private final ObjectMapper mapper = new ObjectMapper();

    /** 单步失败冷却：键是「动作@id」，别每轮都撞同一个报错。 */
    private final Map<String, LocalDateTime> cooldown = new ConcurrentHashMap<>();
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    private int roundNo;
    private String adminToken;
    private LocalDateTime lastRoundAt;
    private String lastNote = "";

    public IcuService(BizSimProperties props, JourneyService journey) {
        this.props = props;
        this.journey = journey;
        this.http = new JsonHttp(props.getBaseUrl());
    }

    private BizSimProperties.IcuWatch cfg() {
        return props.getIcuWatch();
    }

    // ── 主循环 ──────────────────────────────────────────────

    public synchronized Map<String, Object> sweep() {
        Map<String, Object> out = new LinkedHashMap<>();
        BizSimProperties.IcuWatch c = cfg();
        lastRoundAt = LocalDateTime.now();
        roundNo++;

        if (!c.isEnabled()) {
            out.put("skipped", "ICU 链路已关闭（cs-sim.icu-watch.enabled=false）");
            lastNote = "已关闭";
            return out;
        }
        RolePool pool = ensurePool();
        if (pool == null) {
            out.put("skipped", "岗位池未就绪（HIS 未登录成功）");
            lastNote = "岗位池未就绪";
            return out;
        }
        RoleSession nurse = pool.wardNurseFor(c.getDeptId());
        if (nurse == null) {
            out.put("skipped", "缺 ICU 护理岗位（科室 " + c.getDeptId() + " 无护士/护士长账号）");
            lastNote = "缺 ICU 护理岗位";
            return out;
        }

        List<Map<String, Object>> actions = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();

        // 1. 回读在科清单（以 HIS 为准）
        List<JsonNode> active = fetchActiveStays(nurse, actions);
        if (active == null) {
            out.put("skipped", "读取 ICU 在科清单失败");
            lastNote = "读取在科清单失败";
            return out;
        }

        // 2. 到点出科：在科满设定分钟数，按转归出科
        List<JsonNode> remaining = new ArrayList<>();
        for (JsonNode stay : active) {
            if (dueForDischarge(stay, now, c.getDischargeAfterMinutes())) {
                if (discharge(nurse, stay, now, actions)) {
                    continue;
                }
            }
            remaining.add(stay);
        }

        // 3. 补床边监护记录：距离上次记录超过间隔就补一条
        int recorded = 0;
        for (JsonNode stay : remaining) {
            if (recordDue(stay, now, c.getRecordIntervalSeconds())) {
                if (recordMonitor(nurse, stay, now, actions)) {
                    recorded++;
                }
            }
        }

        // 4. 入科：在科不足上限时，从可入科候选里收人，占空闲 ICU 床
        int admitted = 0;
        int budget = Math.max(1, c.getAdmitPerRound());
        while (remaining.size() < Math.max(1, c.getMaxInIcu()) && admitted < budget) {
            if (!admitOne(nurse, remaining, now, actions)) {
                break;
            }
            admitted++;
        }

        out.put("round", roundNo);
        out.put("at", lastRoundAt.format(TS));
        out.put("inIcu", remaining.size());
        out.put("recorded", recorded);
        out.put("admitted", admitted);
        out.put("actions", actions);
        lastNote = actions.isEmpty() ? "本轮无需推进" : String.valueOf(actions.get(actions.size() - 1).get("summary"));
        remember(actions);
        return out;
    }

    private List<JsonNode> fetchActiveStays(RoleSession nurse, List<Map<String, Object>> actions) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", 1);
            body.put("pageNum", 1);
            body.put("pageSize", 100);
            CallResult r = http.post("/patient/icu/stay/listPage", nurse.token(), mapper.writeValueAsString(body));
            if (r.bizCode() != 200 || r.data() == null) {
                fail(actions, "LIST", null, "ICU 在科清单读取失败：" + r.message(), null);
                return null;
            }
            List<JsonNode> out = new ArrayList<>();
            JsonNode records = r.data().path("records");
            if (records.isArray()) {
                records.forEach(out::add);
            }
            return out;
        } catch (Exception e) {
            fail(actions, "LIST", null, "ICU 在科清单异常：" + e.getMessage(), null);
            return null;
        }
    }

    private boolean dueForDischarge(JsonNode stay, LocalDateTime now, int afterMinutes) {
        LocalDateTime inTime = parseTime(stay.path("inTime").asText(""));
        if (inTime == null) {
            return false;
        }
        return Duration.between(inTime, now).toMinutes() >= afterMinutes;
    }

    private boolean recordDue(JsonNode stay, LocalDateTime now, int intervalSeconds) {
        String last = stay.path("lastMonitorTime").asText("");
        if (last == null || last.isBlank() || "null".equals(last)) {
            return true;
        }
        LocalDateTime t = parseTime(last);
        return t == null || Duration.between(t, now).getSeconds() >= intervalSeconds;
    }

    private boolean admitOne(RoleSession nurse, List<JsonNode> active, LocalDateTime now,
                             List<Map<String, Object>> actions) {
        try {
            // 空闲 ICU 床
            CallResult bedRes = http.get("/patient/icu/bedBoard", nurse.token());
            if (bedRes.bizCode() != 200 || bedRes.data() == null || !bedRes.data().isArray()) {
                fail(actions, "ADMIT", null, "ICU 床位看板读取失败：" + bedRes.message(), null);
                return false;
            }
            List<JsonNode> freeBeds = new ArrayList<>();
            for (JsonNode b : bedRes.data()) {
                boolean disabled = b.path("bedStatus").asInt(1) == 0;
                boolean occupied = !b.path("stayId").isNull() && b.path("stayId").asLong(0) > 0;
                if (!disabled && !occupied) {
                    freeBeds.add(b);
                }
            }
            if (freeBeds.isEmpty()) {
                return false;
            }

            // 可入科候选：在院且当前无在科记录。
            // 护理岗位的数据范围是「本部门」，ICU 护士长只能看到 ICU 本科室的住院患者；
            // ICU 收人实际来自全院各病区，候选查询走全院账号读取，入科仍用护士长会话落权限与记录人。
            String readerToken = adminTokenOr(nurse.token());
            CallResult candRes = http.get("/patient/icu/stay/admissions?limit=40", readerToken);
            if ((candRes.bizCode() == 401 || candRes.bizCode() == 403) && !readerToken.equals(nurse.token())) {
                adminToken = null;
                candRes = http.get("/patient/icu/stay/admissions?limit=40", adminTokenOr(nurse.token()));
            }
            if (candRes.bizCode() != 200 || candRes.data() == null || !candRes.data().isArray()) {
                fail(actions, "ADMIT", null, "可入科候选读取失败：" + candRes.message(), null);
                return false;
            }
            List<JsonNode> candidates = new ArrayList<>();
            for (JsonNode a : candRes.data()) {
                long admissionId = a.path("admissionId").asLong(0);
                long patientId = a.path("patientId").asLong(0);
                if (admissionId <= 0 || patientId <= 0) {
                    continue;
                }
                // 排除已在别的科室 ICU 在科的（候选接口已过滤，这里防一手并避开冷却中的患者）
                if (inCooldown("ADMIT@" + admissionId, now)) {
                    continue;
                }
                candidates.add(a);
            }
            if (candidates.isEmpty()) {
                return false;
            }

            ThreadLocalRandom rnd = ThreadLocalRandom.current();
            JsonNode bed = freeBeds.get(rnd.nextInt(freeBeds.size()));
            JsonNode cand = candidates.get(rnd.nextInt(candidates.size()));
            long admissionId = cand.path("admissionId").asLong();
            String bedNo = bed.path("bedNo").asText("");

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("admissionId", String.valueOf(admissionId));
            body.put("bedId", bed.path("bedId").asText());
            body.put("careLevel", pickCareLevel(rnd));
            body.put("inTime", now.format(TS));
            body.put("inDiag", IN_DIAGS[rnd.nextInt(IN_DIAGS.length)]);
            body.put("inGcs", rnd.nextInt(11, 16));
            body.put("remark", "仿真自动入科");
            CallResult r = http.post("/patient/icu/stay/upsert", nurse.token(), mapper.writeValueAsString(body));
            if (r.bizCode() != 200) {
                markFail("ADMIT@" + admissionId, now);
                fail(actions, "ADMIT", admissionId, "入科失败：" + r.message(), bedNo);
                return false;
            }
            long stayId = r.data() == null ? 0 : r.data().path("id").asLong(0);
            if (r.data() != null) {
                active.add(r.data());
            }
            actions.add(action("ADMIT", admissionId, "入科", cand.path("patientName").asText("") + " 入 ICU " + bedNo + " 床", stayId));
            log.info("ICU 仿真：{} 入 ICU {} 床（careLevel={}）", cand.path("patientName").asText(""), bedNo, body.get("careLevel"));
            return true;
        } catch (Exception e) {
            fail(actions, "ADMIT", null, "入科异常：" + e.getMessage(), null);
            return false;
        }
    }

    private boolean recordMonitor(RoleSession nurse, JsonNode stay, LocalDateTime now,
                                  List<Map<String, Object>> actions) {
        long stayId = stay.path("id").asLong(0);
        if (stayId <= 0) {
            return false;
        }
        try {
            Map<String, Object> body = buildMonitorRecord(stayId, stay, now);
            CallResult r = http.post("/patient/icu/monitor/upsert", nurse.token(), mapper.writeValueAsString(body));
            if (r.bizCode() != 200) {
                fail(actions, "MONITOR", stayId, "监护记录失败：" + r.message(), stay.path("bedNo").asText(""));
                return false;
            }
            String summary = stay.path("patientName").asText("") + " 记录体温 " + body.get("temperature")
                    + "℃ 脉搏 " + body.get("pulse") + " 血氧 " + body.get("spo2") + "%";
            actions.add(action("MONITOR", stayId, "监护记录", summary, stayId));
            return true;
        } catch (Exception e) {
            fail(actions, "MONITOR", stayId, "监护记录异常：" + e.getMessage(), null);
            return false;
        }
    }

    private Map<String, Object> buildMonitorRecord(long stayId, JsonNode stay, LocalDateTime now) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        // 同一位患者在科期间呼吸支持/置管口径保持稳定，体征按正态小幅波动
        int seed = (int) (stayId ^ (stayId >>> 32));
        int ventMode = 1 + Math.floorMod(seed, 4);          // 1-鼻导管 2-无创 3-有创 4-脱机
        boolean airway = ventMode == 3;
        boolean cvc = Math.floorMod(seed / 3, 10) < 7;
        boolean arterial = Math.floorMod(seed / 7, 10) < 4;
        boolean catheter = true;
        boolean drain = Math.floorMod(seed / 11, 10) < 3;

        double temp = round1(36.5 + rnd.nextGaussian() * 0.45 + (rnd.nextInt(10) == 0 ? 1.1 : 0));
        int pulse = (int) Math.round(82 + rnd.nextGaussian() * 14);
        int resp = (int) Math.round(ventMode == 3 ? 18 + rnd.nextGaussian() * 2 : 19 + rnd.nextGaussian() * 3);
        int sbp = (int) Math.round(128 + rnd.nextGaussian() * 16);
        int dbp = Math.max(45, sbp - (int) Math.round(48 + rnd.nextGaussian() * 6));
        int spo2 = (int) Math.round(ventMode == 3 ? 97 + rnd.nextGaussian() * 1.6 : 96 + rnd.nextGaussian() * 2.2);
        pulse = Math.max(45, Math.min(160, pulse));
        resp = Math.max(10, Math.min(36, resp));
        spo2 = Math.max(85, Math.min(100, spo2));
        sbp = Math.max(82, Math.min(185, sbp));
        temp = Math.max(35.6, Math.min(39.8, temp));

        int eye = rnd.nextInt(10) < 8 ? 4 : 3;
        int verbal = rnd.nextInt(10) < 8 ? 5 : 4;
        int motor = rnd.nextInt(10) < 8 ? 6 : 5;

        int intake = 800 + rnd.nextInt(900);
        int output = 500 + rnd.nextInt(800);
        int urine = Math.max(150, Math.min(output, 400 + rnd.nextInt(700)));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("stayId", String.valueOf(stayId));
        body.put("recordTime", now.format(TS));
        body.put("temperature", temp);
        body.put("pulse", pulse);
        body.put("respiratory", resp);
        body.put("sbp", sbp);
        body.put("dbp", dbp);
        body.put("spo2", spo2);
        body.put("gcsEye", eye);
        body.put("gcsVerbal", verbal);
        body.put("gcsMotor", motor);
        body.put("pupil", "等大等圆，对光反射灵敏");
        body.put("cvp", 5 + rnd.nextInt(8));
        body.put("ventMode", ventMode);
        if (ventMode == 2 || ventMode == 3) {
            body.put("fio2", ventMode == 3 ? 35 + rnd.nextInt(15) : 28 + rnd.nextInt(10));
            body.put("peep", ventMode == 3 ? 5 + rnd.nextInt(4) : 0);
        }
        body.put("intakeMl", intake);
        body.put("outputMl", output);
        body.put("urineMl", urine);
        body.put("hasAirway", airway ? 1 : 0);
        body.put("hasCvc", cvc ? 1 : 0);
        body.put("hasArterial", arterial ? 1 : 0);
        body.put("hasCatheter", catheter ? 1 : 0);
        body.put("hasDrain", drain ? 1 : 0);
        body.put("conditionDesc", ventMode == 3
                ? "镇静状态，呼吸机辅助通气，生命体征尚平稳"
                : "神志清楚，精神欠佳，双肺呼吸音清，生命体征平稳");
        body.put("handling", ventMode == 3
                ? "继续呼吸机辅助通气，抗感染、补液支持，严密监测生命体征"
                : "继续原治疗方案，监测生命体征及出入量");
        body.put("remark", "仿真自动记录");
        return body;
    }

    private boolean discharge(RoleSession nurse, JsonNode stay, LocalDateTime now,
                              List<Map<String, Object>> actions) {
        long stayId = stay.path("id").asLong(0);
        if (stayId <= 0) {
            return false;
        }
        if (inCooldown("OUT@" + stayId, now)) {
            return false;
        }
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        // ICU 出科只走「转回病区」（普通/专科病房）：患者回原病区继续治疗，住院归属与床位全部联动。
        // 转院/死亡/自动离院要先在住院管理办理出院登记，不由 ICU 仿真自动触发。
        int dest;
        String reason;
        int outGcs;
        if (rnd.nextInt(100) < 78) {
            dest = 1;
            reason = "病情稳定，转入普通病房继续治疗";
            outGcs = rnd.nextInt(14, 16);
        } else {
            dest = 2;
            reason = "转入专科病房进一步治疗";
            outGcs = rnd.nextInt(13, 16);
        }
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("id", String.valueOf(stayId));
            body.put("outTime", now.format(TS));
            body.put("outDest", dest);
            body.put("outReason", reason);
            body.put("outGcs", outGcs);
            if (dest == 1 || dest == 2) {
                // 转普通/专科病房＝真正转回病区：HIS 出科会写 ICU转出单并占目标床，必须带 toBedId
                String toBedId = pickFreeWardBed(nurse, actions);
                if (toBedId == null) {
                    return false;
                }
                body.put("toBedId", toBedId);
            }
            CallResult r = http.post("/patient/icu/stay/out", nurse.token(), mapper.writeValueAsString(body));
            if (r.bizCode() != 200) {
                markFail("OUT@" + stayId, now);
                fail(actions, "OUT", stayId, "出科失败：" + r.message(), stay.path("bedNo").asText(""));
                return false;
            }
            actions.add(action("OUT", stayId, "出科", stay.path("patientName").asText("") + " " + reason, stayId));
            return true;
        } catch (Exception e) {
            markFail("OUT@" + stayId, now);
            fail(actions, "OUT", stayId, "出科异常：" + e.getMessage(), null);
            return false;
        }
    }

    /** 任选一张非 ICU 的空闲普通病床（出科转回病区用）；没有空闲床返回 null。 */
    private String pickFreeWardBed(RoleSession nurse, List<Map<String, Object>> actions) {
        try {
            CallResult res = http.get("/patient/inpatient/bed/list?bedStatus=1", nurse.token());
            if (res.bizCode() == 401 || res.bizCode() == 403) {
                res = http.get("/patient/inpatient/bed/list?bedStatus=1", adminTokenOr(nurse.token()));
            }
            if (res.bizCode() != 200 || res.data() == null || !res.data().isArray()) {
                fail(actions, "OUT", null, "可转入普通病床读取失败：" + res.message(), null);
                return null;
            }
            List<String> free = new ArrayList<>();
            for (JsonNode b : res.data()) {
                if ("ICU".equals(b.path("bedType").asText(""))) {
                    continue;
                }
                if (b.path("bedStatus").asInt(0) != 1) {
                    continue;
                }
                String bedId = b.path("bedId").asText("");
                if (!bedId.isBlank()) {
                    free.add(bedId);
                }
            }
            if (free.isEmpty()) {
                return null;
            }
            return free.get(ThreadLocalRandom.current().nextInt(free.size()));
        } catch (Exception e) {
            fail(actions, "OUT", null, "可转入普通病床读取异常：" + e.getMessage(), null);
            return null;
        }
    }

    private static int pickCareLevel(ThreadLocalRandom rnd) {
        int roll = rnd.nextInt(100);
        if (roll < 30) {
            return 1;
        }
        return roll < 80 ? 2 : 3;
    }

    private RolePool ensurePool() {
        RolePool pool = journey.pool();
        if (pool == null || pool.snapshot().isEmpty()) {
            try {
                journey.init(false);
            } catch (Exception e) {
                log.debug("岗位池初始化失败：{}", e.getMessage());
            }
            pool = journey.pool();
        }
        return pool;
    }

    private static LocalDateTime parseTime(String s) {
        if (s == null || s.isBlank() || "null".equals(s)) {
            return null;
        }
        try {
            return LocalDateTime.parse(s.trim().replace('T', ' '), TS);
        } catch (Exception e) {
            return null;
        }
    }

    private boolean inCooldown(String key, LocalDateTime now) {
        LocalDateTime until = cooldown.get(key);
        return until != null && now.isBefore(until);
    }

    private void markFail(String key, LocalDateTime now) {
        cooldown.put(key, now.plusMinutes(Math.max(1, cfg().getCooldownMinutes())));
    }

    private Map<String, Object> action(String type, Long refId, String title, String summary, Long stayId) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("type", type);
        a.put("refId", refId == null ? "" : String.valueOf(refId));
        a.put("stayId", stayId == null ? "" : String.valueOf(stayId));
        a.put("title", title);
        a.put("summary", summary);
        a.put("at", LocalDateTime.now().format(TS));
        return a;
    }

    private void fail(List<Map<String, Object>> actions, String type, Long refId, String msg, String bedNo) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("type", type);
        a.put("ok", false);
        a.put("refId", refId == null ? "" : String.valueOf(refId));
        a.put("bedNo", bedNo == null ? "" : bedNo);
        a.put("summary", msg);
        a.put("at", LocalDateTime.now().format(TS));
        actions.add(a);
        log.warn("ICU 仿真 {}：{}", type, msg);
    }

    private void remember(List<Map<String, Object>> actions) {
        for (Map<String, Object> a : actions) {
            recent.addLast(a);
            while (recent.size() > 20) {
                recent.removeFirst();
            }
        }
        if (actions.isEmpty()) {
            recent.addLast(Map.of("title", "巡检", "summary", "本轮无需推进", "at", lastRoundAt.format(TS)));
            while (recent.size() > 20) {
                recent.removeFirst();
            }
        }
    }

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("round", roundNo);
        out.put("at", lastRoundAt == null ? null : lastRoundAt.format(TS));
        out.put("note", lastNote);
        out.put("recent", new ArrayList<>(recent));
        return out;
    }

    /** 全院账号（admin）只用于读取可入科候选；登录失败退回护理岗位 token。 */
    private synchronized String adminTokenOr(String fallbackToken) {
        try {
            if (adminToken == null || adminToken.isBlank()) {
                Session s = new AuthClient(http).login(props.getUsername(), props.getPassword());
                adminToken = s.token();
            }
            return adminToken;
        } catch (Exception e) {
            adminToken = null;
            log.debug("ICU 候选读取用全院账号登录失败，退回护理岗位：{}", e.getMessage());
            return fallbackToken;
        }
    }

    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }
}