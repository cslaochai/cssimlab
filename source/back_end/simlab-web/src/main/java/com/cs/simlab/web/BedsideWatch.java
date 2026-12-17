package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.device.engine.DevicePlatformEngine;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * 床旁设备接入巡检：常驻节拍，随机给在院患者把床旁设备（输液泵共享池）接上、用毕收回。
 *
 * <p>病区患者监护页上的设备不是"配"上去的，是临床上真走完了一整套共享调配：
 * 病区护士发起借用申请 → 护士长审批 → 设备科发放（HIS 同时把泵绑到患者住院号，护士站/监护页立刻能看到这台泵）
 * → 患者出院或治疗结束 → 护士申请归还 → 设备科验收（HIS 解绑，泵回到共享池）。
 * 这里每一轮都按这条真链路跑，不直接改绑定表、不碰数据库。
 *
 * <p>每轮做四件事：
 * <ol>
 *   <li>收尾：待验收的归还单做验收（解绑，泵回池）；挂了一半的单据（待审批/待发放）补完或跳过；</li>
 *   <li>回收：使用中的单据——患者已出院就归还；用够时长后按概率"治疗结束"归还；</li>
 *   <li>随机下发：共享池里还有可借的泵、在用台数没到上限时，随机挑在院、当前没有泵的患者补 1 台；</li>
 *   <li>汇总本轮结果写日志，看板在 /api/sim/ticks 的 bedside-watch 里能看到每轮耗时与异常。</li>
 * </ol>
 *
 * <p>泵出数不在本类做：发放后 HIS 的在用绑定变了，BindWatcher 的 syncBindings 下一轮（≤10 秒）
 * 就会让那台泵上电开输，页面上的遥测随之出现。
 */
@Component
public class BedsideWatch {

    private static final Logger log = LoggerFactory.getLogger(BedsideWatch.class);

    /** 共享调配单单据状态（DeviceRentalOrderStatusEnum）。 */
    private static final int ST_PENDING_APPROVE = 1;
    private static final int ST_PENDING_ISSUE = 2;
    private static final int ST_IN_USE = 3;
    private static final int ST_PENDING_ACCEPT = 4;

    private final BizSimProperties props;
    private final JourneyService journey;
    private final DevicePlatformEngine devices;
    private final SimTickScheduler ticker;
    private final JsonHttp http;
    private final Random rng;

    @Value("${cs-sim.bedside-watch.enabled:true}")
    private boolean enabled;
    @Value("${cs-sim.bedside-watch.interval-seconds:60}")
    private int intervalSeconds;
    @Value("${cs-sim.bedside-watch.min-active:2}")
    private int minActive;
    @Value("${cs-sim.bedside-watch.max-active:4}")
    private int maxActive;
    @Value("${cs-sim.bedside-watch.assign-probability:0.6}")
    private double assignProbability;
    @Value("${cs-sim.bedside-watch.min-hold-minutes:20}")
    private int minHoldMinutes;
    @Value("${cs-sim.bedside-watch.return-probability:0.12}")
    private double returnProbability;

    public BedsideWatch(BizSimProperties props, JourneyService journey,
                        DevicePlatformEngine devices, SimTickScheduler ticker) {
        this.props = props;
        this.journey = journey;
        this.devices = devices;
        this.ticker = ticker;
        this.http = new JsonHttp(props.getBaseUrl());
        this.rng = com.cs.simlab.common.util.SimRand.r();
    }

    @PostConstruct
    public void start() {
        if (!enabled) {
            log.info("床旁设备接入巡检未启用（cs-sim.bedside-watch.enabled=false）");
            return;
        }
        int interval = Math.max(15, intervalSeconds);
        ticker.registerFixed("bedside-watch", 45, interval, () -> {
            try {
                Map<String, Object> r = sweep();
                if (r.containsKey("error")) {
                    log.warn("床旁设备接入巡检本轮未执行：{}", r.get("error"));
                }
            } catch (Exception e) {
                log.warn("床旁设备接入巡检本轮异常：{}", e.getMessage());
            }
        });
        log.info("床旁设备接入巡检已启用：每 {} 秒一轮，共享池在用目标 {}~{} 台，用满 {} 分钟后可随机归还",
                interval, minActive, maxActive, minHoldMinutes);
    }

    /** 一轮巡检。返回本轮摘要（看板/日志用）。 */
    public Map<String, Object> sweep() {
        if (!devices.isProducer()) {
            // 没有设备侧生产者就不必替 HIS 造绑定：泵不会出数，绑上去反而让页面挂一台"在线但没遥测"的泵
            return Map.of("skipped", "设备侧非生产者");
        }
        try {
            if (journey.pool() == null || journey.pool().snapshot().isEmpty()) {
                journey.init(false);
            }
        } catch (Exception e) {
            return Map.of("error", "岗位池未就绪：" + e.getMessage());
        }
        RolePool pool = journey.pool();
        if (pool == null || pool.snapshot().isEmpty()) {
            return Map.of("error", "岗位池未就绪");
        }
        RoleSession nurse = pool.one("assetnurse");
        RoleSession head = pool.one("headnurse");
        RoleSession asset = pool.one("asset");
        if (nurse == null || head == null || asset == null) {
            return Map.of("error", "缺岗位（assetnurse/headnurse/asset），跳过本轮");
        }
        // 读全院口径的只读数据（在院名单、在用绑定）用系统管理员：全院数据范围、只读身份，
        // 设备科没有住院列表的读权限码，护士又是本科室范围，都读不到全院。
        RoleSession reader = pool.one("admin");
        if (reader == null) {
            reader = asset;
        }

        // 在院名单：谁有资格接床旁设备、谁已经出院要回收（全院口径）
        List<Map<String, Object>> inHospital = fetchInHospital(reader);
        if (inHospital == null) {
            return Map.of("error", "读取在院患者名单失败");
        }
        Set<String> inHospitalAdmissions = new LinkedHashSet<>();
        for (Map<String, Object> p : inHospital) {
            String id = str(p.get("admissionId"));
            if (!id.isBlank()) {
                inHospitalAdmissions.add(id);
            }
        }
        // 当前在用绑定（全院口径）：泵已经挂在哪些住院号上
        List<Map<String, Object>> binds = fetchActiveInfusionBinds(reader);
        if (binds == null) {
            return Map.of("error", "读取在用绑定失败");
        }
        Set<String> boundDevices = new LinkedHashSet<>();
        Set<String> equippedAdmissions = new LinkedHashSet<>();
        for (Map<String, Object> b : binds) {
            String no = str(b.get("deviceNo"));
            if (!no.isBlank()) {
                boundDevices.add(no);
            }
            String adm = str(b.get("admissionId"));
            if (!adm.isBlank()) {
                equippedAdmissions.add(adm);
            }
        }

        List<String> events = new ArrayList<>();
        int returned = 0, accepted = 0, assigned = 0;

        // 1) 待验收 → 设备科验收：解绑，泵回共享池
        accepted += acceptReturned(asset, events);
        // 2) 使用中 → 出院回收 / 用够时长后随机"治疗结束"
        returned += returnFinished(nurse, asset, boundDevices, inHospitalAdmissions, events);
        // 3) 补完挂了一半的单据（待审批/待发放），避免半途而废的单子一直挂着
        repairHalfDone(nurse, head, asset, inHospitalAdmissions, events);

        // 4) 随机下发：只给当前没有泵的在院患者，按共享池真实可借数来
        int active = equippedAdmissions.size();
        int target = active;
        if (active < minActive) {
            target = Math.min(minActive, maxActive);
        } else if (active < maxActive && rng.nextDouble() < assignProbability) {
            target = Math.min(maxActive, active + 1 + rng.nextInt(2));
        }
        if (target > active) {
            PumpPool pumpPool = fetchPumpPool(asset);
            if (pumpPool == null) {
                events.add("读取共享池目录失败，本轮不下发");
            } else if (pumpPool.equipmentId() <= 0) {
                events.add("共享池里没有输液泵，本轮不下发");
            } else {
                int available = Math.max(0, pumpPool.available());
                List<Map<String, Object>> candidates = new ArrayList<>();
                for (Map<String, Object> p : inHospital) {
                    String id = str(p.get("admissionId"));
                    String bedNo = str(p.get("bedNo"));
                    String wardName = str(p.get("wardName"));
                    if (id.isBlank() || bedNo.isBlank() || wardName.isBlank()) {
                        continue;
                    }
                    if (equippedAdmissions.contains(id)) {
                        continue;
                    }
                    candidates.add(p);
                }
                Collections.shuffle(candidates, rng);
                for (Map<String, Object> p : candidates) {
                    if (assigned >= target - active || available <= 0) {
                        break;
                    }
                    String err = assignOne(nurse, head, asset, pumpPool.equipmentId(), p, events);
                    if (err == null) {
                        assigned++;
                        available--;
                        equippedAdmissions.add(str(p.get("admissionId")));
                    } else {
                        events.add("发给 " + str(p.get("patientName")) + " 失败：" + err);
                        if (err.contains("可借数量不足") || err.contains("没有可发放设备")) {
                            // 池子确实空了，本轮不再试其他患者
                            break;
                        }
                    }
                }
            }
        }
        active = equippedAdmissions.size();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("inHospital", inHospitalAdmissions.size());
        out.put("active", active);
        out.put("assigned", assigned);
        out.put("returned", returned);
        out.put("accepted", accepted);
        if (!events.isEmpty()) {
            out.put("events", events);
            log.info("床旁设备接入巡检：在用 {} 台（在院 {} 人），本轮下发 {}、归还 {}、验收 {}；{}",
                    active, inHospitalAdmissions.size(), assigned, returned, accepted, String.join("；", events));
        }
        return out;
    }

    // ───────── 归还 → 验收 ─────────

    /** 待验收的归还单做设备科验收：HIS 解绑，泵回共享池（全院口径查单）。 */
    private int acceptReturned(RoleSession asset, List<String> events) {
        List<Map<String, Object>> orders = listOrders(asset, ST_PENDING_ACCEPT);
        if (orders == null || orders.isEmpty()) {
            return 0;
        }
        int done = 0;
        for (Map<String, Object> o : orders) {
            String id = str(o.get("id"));
            String orderNo = str(o.get("orderNo"));
            String patientName = str(o.get("patientName"));
            CallResult r = http.post("/iot/deviceRental/accept", asset.token(),
                    "{\"id\":" + id + ",\"remark\":\"设备科验收合格，回共享池待用\"}");
            if (r.bizCode() == 200) {
                done++;
                events.add("验收归还单 " + orderNo + "（" + patientName + "），设备回共享池");
            } else {
                events.add("验收 " + orderNo + " 失败：" + r.message());
            }
        }
        return done;
    }

    /** 使用中的单据：患者已出院必收；在院且用够时长的按概率归还（每轮最多 1 张，节奏自然）。 */
    private int returnFinished(RoleSession nurse, RoleSession asset, Set<String> boundDevices,
                               Set<String> inHospitalAdmissions, List<String> events) {
        List<Map<String, Object>> orders = listOrders(nurse, ST_IN_USE);
        if (orders == null || orders.isEmpty()) {
            return 0;
        }
        boolean randomReturnUsed = false;
        int done = 0;
        LocalDateTime now = LocalDateTime.now();
        for (Map<String, Object> o : orders) {
            String id = str(o.get("id"));
            String orderNo = str(o.get("orderNo"));
            String patientName = str(o.get("patientName"));
            String admissionId = str(o.get("admissionId"));
            String deviceNo = firstDeviceNo(o);
            if (!deviceNo.isBlank() && !boundDevices.contains(deviceNo)) {
                // 已换机/已解绑的残留单（换机时 HIS 只解旧绑不给旧单办归还），不再重复处理
                continue;
            }
            String reason;
            if (admissionId.isBlank() || !inHospitalAdmissions.contains(admissionId)) {
                reason = "患者已出院，床旁设备回收";
            } else if (!randomReturnUsed && heldMinutes(o, now) >= Math.max(1, minHoldMinutes)
                    && rng.nextDouble() < returnProbability) {
                reason = "治疗结束，床旁设备归还";
                randomReturnUsed = true;
            } else {
                continue;
            }
            CallResult r = http.post("/iot/deviceRental/return", nurse.token(),
                    "{\"id\":" + id + ",\"reason\":\"" + reason + "\"}");
            if (r.bizCode() == 200) {
                done++;
                events.add("归还申请 " + orderNo + "（" + patientName + "）：" + reason);
            } else {
                events.add("归还 " + orderNo + " 失败：" + r.message());
            }
        }
        return done;
    }

    /** 挂了一半的单据：待审批的补审批；待发放的补发放（患者已出院的跳过，等人工处理）。 */
    private void repairHalfDone(RoleSession nurse, RoleSession head, RoleSession asset,
                                Set<String> inHospitalAdmissions, List<String> events) {
        List<Map<String, Object>> pendingApprove = listOrders(nurse, ST_PENDING_APPROVE);
        if (pendingApprove != null) {
            for (Map<String, Object> o : pendingApprove) {
                String id = str(o.get("id"));
                CallResult r = http.post("/iot/deviceRental/approve", head.token(),
                        "{\"id\":" + id + ",\"approved\":true,\"remark\":\"同意，设备科安排发放\"}");
                events.add(r.bizCode() == 200
                        ? "补审批申请单 " + str(o.get("orderNo"))
                        : "补审批 " + str(o.get("orderNo")) + " 失败：" + r.message());
            }
        }
        List<Map<String, Object>> pendingIssue = listOrders(nurse, ST_PENDING_ISSUE);
        if (pendingIssue != null) {
            for (Map<String, Object> o : pendingIssue) {
                String admissionId = str(o.get("admissionId"));
                if (!admissionId.isBlank() && !inHospitalAdmissions.contains(admissionId)) {
                    continue;
                }
                String id = str(o.get("id"));
                CallResult r = http.post("/iot/deviceRental/issue", asset.token(), "{\"id\":" + id + "}");
                if (r.bizCode() == 200) {
                    events.add("补发放申请单 " + str(o.get("orderNo")));
                }
            }
        }
    }

    // ───────── 随机下发：病区护士申请 → 护士长审批 → 设备科发放 ─────────

    /** 给一位患者发一台共享池输液泵。成功返回 null，失败返回原因。 */
    private String assignOne(RoleSession nurse, RoleSession head, RoleSession asset,
                             long equipmentId, Map<String, Object> p, List<String> events) {
        String admissionId = str(p.get("admissionId"));
        String patientName = str(p.get("patientName"));
        String bedNo = str(p.get("bedNo"));
        String wardName = str(p.get("wardName"));
        String wardId = str(p.get("wardId"));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("admissionId", admissionId);
        body.put("patientName", patientName);
        body.put("bedNo", bedNo);
        body.put("wardId", wardId.isBlank() ? null : wardId);
        body.put("wardName", wardName);
        body.put("purpose", "遵医嘱静脉输液治疗，床旁输液泵");
        body.put("urgency", 2);
        body.put("deliveryPlace", wardName + bedNo + "床");
        body.put("remark", "仿真：床旁设备接入巡检随机发放");
        body.put("items", List.of(Map.of("equipmentId", equipmentId)));
        CallResult created;
        try {
            created = http.post("/iot/deviceRental/create", nurse.token(), http.mapper().writeValueAsString(body));
        } catch (Exception e) {
            return "提交借用申请异常：" + e.getMessage();
        }
        if (created.bizCode() != 200) {
            return "申请被拒：" + created.message();
        }
        String orderId = created.data().asText();
        CallResult approved = http.post("/iot/deviceRental/approve", head.token(),
                "{\"id\":" + orderId + ",\"approved\":true,\"remark\":\"同意，设备科安排发放\"}");
        if (approved.bizCode() != 200) {
            return "审批失败：" + approved.message();
        }
        CallResult issued = http.post("/iot/deviceRental/issue", asset.token(), "{\"id\":" + orderId + "}");
        if (issued.bizCode() != 200) {
            return "发放失败：" + issued.message();
        }
        CallResult detail = http.get("/iot/deviceRental/getDetailById?id=" + orderId, asset.token());
        String deviceNo = detail.data() == null ? "" : detail.data().path("items").path(0).path("deviceNo").asText("");
        events.add("接入 " + patientName + "（" + wardName + bedNo + "床）" + (deviceNo.isBlank() ? "" : " ← " + deviceNo)
                + "，申请单 " + str(detail.data() == null ? "" : detail.data().path("orderNo").asText("")));
        return null;
    }

    // ───────── HIS 只读查询 ─────────

    /** 在院患者名单（全院口径，分页拉全）。失败返回 null。 */
    private List<Map<String, Object>> fetchInHospital(RoleSession session) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int page = 1; page <= 15; page++) {
            CallResult r = http.get("/patient/inpatient/listPage?admitStatus=1&pageNum=" + page
                    + "&pageSize=200", session.token());
            if (r.bizCode() != 200 || r.data() == null) {
                return null;
            }
            JsonNode records = r.data().path("records");
            if (!records.isArray()) {
                break;
            }
            for (JsonNode n : records) {
                out.add(http.mapper().convertValue(n, Map.class));
            }
            if (records.size() < 200) {
                break;
            }
        }
        return out;
    }

    /** HIS 当前在用的输液泵绑定（全院口径）。失败返回 null。 */
    private List<Map<String, Object>> fetchActiveInfusionBinds(RoleSession session) {
        CallResult r = http.post("/iot/bind/listActiveBinds", session.token(), "{\"deviceType\":\"infusion\"}");
        if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            return null;
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode n : r.data()) {
            out.add(http.mapper().convertValue(n, Map.class));
        }
        return out;
    }

    /** 共享池目录里找输液泵（优先「输液泵（共享池）」这条台账）。失败返回 null。 */
    private PumpPool fetchPumpPool(RoleSession session) {
        CallResult r = http.get("/iot/deviceRental/catalog", session.token());
        if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            return null;
        }
        PumpPool fallback = null;
        for (JsonNode n : r.data()) {
            String name = n.path("equipmentName").asText("");
            if (!name.contains("输液泵")) {
                continue;
            }
            PumpPool p = new PumpPool(n.path("id").asLong(0), name, n.path("availableCount").asInt(0));
            if (name.contains("共享池")) {
                return p;
            }
            if (fallback == null) {
                fallback = p;
            }
        }
        return fallback;
    }

    /** 申请单分页（按状态）。失败返回 null。 */
    private List<Map<String, Object>> listOrders(RoleSession session, int status) {
        CallResult r = http.post("/iot/deviceRental/listPage", session.token(),
                "{\"status\":" + status + ",\"pageNum\":1,\"pageSize\":50}");
        if (r.bizCode() != 200 || r.data() == null) {
            return null;
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode n : r.data().path("records")) {
            out.add(http.mapper().convertValue(n, Map.class));
        }
        return out;
    }

    private static String firstDeviceNo(Map<String, Object> order) {
        Object items = order.get("items");
        if (items instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> first) {
            Object d = first.get("deviceNo");
            return d == null ? "" : String.valueOf(d);
        }
        return "";
    }

    private static long heldMinutes(Map<String, Object> order, LocalDateTime now) {
        String issueTime = str(order.get("issueTime")).trim();
        if (issueTime.isBlank()) {
            return 0;
        }
        try {
            // HIS 的 VO 没加 @JsonFormat 时是 ISO（2026-12-17T16:45:00），加了是空格分隔，两种都认
            String normalized = issueTime.replace(' ', 'T');
            if (normalized.length() > 19) {
                normalized = normalized.substring(0, 19);
            }
            return Duration.between(LocalDateTime.parse(normalized, DateTimeFormatter.ISO_LOCAL_DATE_TIME), now).toMinutes();
        } catch (Exception e) {
            return 0;
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private record PumpPool(long equipmentId, String equipmentName, int available) {
    }
}