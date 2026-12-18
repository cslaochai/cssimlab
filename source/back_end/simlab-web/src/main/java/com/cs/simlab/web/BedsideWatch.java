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
import java.util.concurrent.ConcurrentHashMap;

/**
 * 床旁设备接入巡检：常驻节拍，随机给在院患者把床旁设备（输液泵共享池）接上、用毕收回。
 *
 * <p>病区患者监护页上的设备不是"配"上去的，是临床上真走完了一整套共享调配：
 * 病区护士发起借用申请 → 设备科在统一待办审批 → 设备科发放（HIS 同时把泵绑到患者住院号，
 * 护士站/监护页立刻能看到这台泵）→ 患者出院或治疗结束 → 护士申请归还 → 设备科验收（HIS 解绑，泵回共享池）。
 * 这里每一轮都按这条真链路跑，不直接改绑定表、不碰数据库。
 *
 * <p>发多少台不是拍脑袋：按病区占用床位数算，每个病区都有目标台数（{@code target-ratio}，
 * 并保证每病区至少 {@code per-ward-min} 台、最多 {@code per-ward-max} 台），随机挑人而不是全病区都挂。
 * 真实三甲一个病区常备两三台输液泵，监护大屏上也不会"全院只有两台泵"。
 *
 * <p>审批走 HIS 统一待办（{@code /workflow/runtime}），不再调已下线的
 * {@code /iot/deviceRental/approve}——接口不存在时每轮都会留下一张「待审批」的死单，
 * 几百轮下来把待办列表刷满，泵一台也发不出去。
 */
@Component
public class BedsideWatch {

    private static final Logger log = LoggerFactory.getLogger(BedsideWatch.class);

    /** 共享调配单单据状态（DeviceRentalOrderStatusEnum）。 */
    private static final int ST_PENDING_APPROVE = 1;
    private static final int ST_PENDING_ISSUE = 2;
    private static final int ST_IN_USE = 3;
    private static final int ST_PENDING_ACCEPT = 4;

    /** 审批人候选（按顺序试）：设备与供应室管理员 → 护士长。HIS 流程节点是 role:10049（设备与供应室管理员）。 */
    private static final List<String> APPROVER_ROLES = List.of("asset", "headnurse");
    /** 审批链路排查用：只在第一次失配时打一行明细，不刷屏 */
    private final java.util.concurrent.atomic.AtomicBoolean debugOnce = new java.util.concurrent.atomic.AtomicBoolean(true);

    private final BizSimProperties props;
    private final JourneyService journey;
    private final DevicePlatformEngine devices;
    private final SimTickScheduler ticker;
    private final JsonHttp http;
    private final Random rng;
    /** 科室 → 病区护士会话（同一科室反复登录太贵，按 deptId 缓存）。 */
    private final Map<Long, RoleSession> wardNurses = new ConcurrentHashMap<>();

    @Value("${cs-sim.bedside-watch.enabled:true}")
    private boolean enabled;
    @Value("${cs-sim.bedside-watch.interval-seconds:45}")
    private int intervalSeconds;
    @Value("${cs-sim.bedside-watch.target-ratio:0.22}")
    private double targetRatio;
    @Value("${cs-sim.bedside-watch.per-ward-min:1}")
    private int perWardMin;
    @Value("${cs-sim.bedside-watch.per-ward-max:4}")
    private int perWardMax;
    @Value("${cs-sim.bedside-watch.max-active:120}")
    private int maxActive;
    @Value("${cs-sim.bedside-watch.assign-per-round:3}")
    private int assignPerRound;
    @Value("${cs-sim.bedside-watch.min-hold-minutes:25}")
    private int minHoldMinutes;
    @Value("${cs-sim.bedside-watch.return-probability:0.15}")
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
        log.info("床旁设备接入巡检已启用：每 {} 秒一轮，按病区在院人数 {}% 配泵（每区 {}~{} 台，全院上限 {} 台），"
                        + "用满 {} 分钟后可随机归还",
                interval, Math.round(targetRatio * 100), perWardMin, perWardMax, maxActive, minHoldMinutes);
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
        RoleSession asset = pool.one("asset");
        if (asset == null) {
            return Map.of("error", "缺岗位（asset 设备与供应室管理员），跳过本轮");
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
        Map<String, Map<String, Object>> byAdmission = new LinkedHashMap<>();
        for (Map<String, Object> p : inHospital) {
            String id = str(p.get("admissionId"));
            if (!id.isBlank()) {
                inHospitalAdmissions.add(id);
                byAdmission.put(id, p);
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
        // 还没发出去的申请单（待审批/待发放）：已经占着号的病人本轮不再重复申请，
        // 否则每轮都给同一个人补一张单，待办列表会被同一批人刷屏
        Set<String> openOrderAdmissions = fetchOpenOrderAdmissions(asset);
        if (openOrderAdmissions == null) {
            openOrderAdmissions = Set.of();
        }

        List<String> events = new ArrayList<>();
        int returned = 0, accepted = 0, assigned = 0;

        // 1) 待验收 → 设备科验收：解绑，泵回共享池
        accepted += acceptReturned(asset, events);
        // 2) 使用中 → 出院回收 / 用够时长后随机"治疗结束"
        returned += returnFinished(pool, asset, boundDevices, inHospitalAdmissions, events);
        // 3) 补完挂了一半的单据（待审批/待发放），避免半途而废的单子一直挂着
        repairHalfDone(pool, asset, inHospitalAdmissions, events);

        // 4) 按病区目标台数下发：每区至少一台，按占用床位比例加，随机挑人
        int active = equippedAdmissions.size();
        if (active < maxActive) {
            PumpPool pumpPool = fetchPumpPool(asset);
            if (pumpPool == null) {
                events.add("读取共享池目录失败，本轮不下发");
            } else if (pumpPool.equipmentId() <= 0) {
                events.add("共享池里没有输液泵，本轮不下发");
            } else {
                int available = Math.max(0, pumpPool.available());
                List<Map<String, Object>> candidates = pickCandidates(inHospital, equippedAdmissions,
                        openOrderAdmissions);
                int quota = Math.min(Math.min(assignPerRound, maxActive - active), available);
                int attempts = 0;
                for (Map<String, Object> p : candidates) {
                    if (assigned >= quota || available <= 0) {
                        break;
                    }
                    // 失败也计入尝试次数：审批链一旦不通（接口/角色变了），不能把候选患者全试一遍刷满待办
                    if (attempts >= quota * 2) {
                        break;
                    }
                    attempts++;
                    String admissionId = str(p.get("admissionId"));
                    String err = assignOne(pool, asset, pumpPool.equipmentId(), p, events);
                    if (err == null) {
                        assigned++;
                        available--;
                        equippedAdmissions.add(admissionId);
                    } else {
                        events.add("发给 " + str(p.get("patientName")) + " 失败：" + err);
                        if (err.contains("可借数量不足") || err.contains("没有可发放设备")) {
                            // 池子确实空了，本轮不再试其他患者
                            break;
                        }
                        if (err.startsWith("审批失败")) {
                            // 审批链有问题，这一轮先停手，避免把候选患者全部刷成待审批死单
                            events.add("审批链路异常，本轮停止下发");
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
        }
        // 每轮都留一行：运维看日志能判断巡检到底跑没跑、在院多少人、几台泵在用
        log.info("床旁设备接入巡检：在用 {} 台（在院 {} 人），本轮下发 {}、归还 {}、验收 {}{}",
                active, inHospitalAdmissions.size(), assigned, returned, accepted,
                events.isEmpty() ? "" : "；" + String.join("；", events));
        return out;
    }

    // ───────── 按病区目标台数挑人 ─────────

    /**
     * 每个病区的目标台数：占用床位数 × targetRatio，夹在 [perWardMin, perWardMax] 之间。
     *
     * <p>目标台数用病区 ID 做确定性的随机扰动（不是每轮抖动），这样同一病区的泵数稳定，
     * 不会一会儿三台一会儿零台；换人挑谁才随机。
     */
    private List<Map<String, Object>> pickCandidates(List<Map<String, Object>> inHospital,
                                                     Set<String> equippedAdmissions,
                                                     Set<String> openOrderAdmissions) {
        Map<String, List<Map<String, Object>>> byWard = new LinkedHashMap<>();
        Map<String, Integer> equippedByWard = new LinkedHashMap<>();
        for (Map<String, Object> p : inHospital) {
            String admissionId = str(p.get("admissionId"));
            String wardId = str(p.get("wardId"));
            String bedNo = str(p.get("bedNo"));
            String wardName = str(p.get("wardName"));
            if (admissionId.isBlank() || wardId.isBlank() || bedNo.isBlank() || wardName.isBlank()) {
                continue;
            }
            byWard.computeIfAbsent(wardId, k -> new ArrayList<>()).add(p);
            if (equippedAdmissions.contains(admissionId)) {
                equippedByWard.merge(wardId, 1, Integer::sum);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, List<Map<String, Object>>> e : byWard.entrySet()) {
            List<Map<String, Object>> wardPatients = e.getValue();
            int occupied = wardPatients.size();
            int equipped = equippedByWard.getOrDefault(e.getKey(), 0);
            int target = wardTarget(e.getKey(), occupied);
            if (equipped >= target) {
                continue;
            }
            List<Map<String, Object>> pool = new ArrayList<>();
            for (Map<String, Object> p : wardPatients) {
                String admissionId = str(p.get("admissionId"));
                if (equippedAdmissions.contains(admissionId) || openOrderAdmissions.contains(admissionId)) {
                    continue;
                }
                pool.add(p);
            }
            Collections.shuffle(pool, rng);
            int deficit = target - equipped;
            out.addAll(pool.subList(0, Math.min(deficit, pool.size())));
        }
        Collections.shuffle(out, rng);
        return out;
    }

    private int wardTarget(String wardId, int occupied) {
        if (occupied <= 0) {
            return 0;
        }
        int ratioTarget = (int) Math.round(occupied * targetRatio);
        // 病区维度的小扰动：大内科多一台、小科室少一台，不能全院一个模子
        int jitter = (Math.abs(wardId.hashCode()) % 3) - 1;
        int target = ratioTarget + jitter;
        return Math.max(perWardMin, Math.min(perWardMax, target));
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
    private int returnFinished(RolePool pool, RoleSession asset, Set<String> boundDevices,
                               Set<String> inHospitalAdmissions, List<String> events) {
        List<Map<String, Object>> orders = listOrders(asset, ST_IN_USE);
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
            RoleSession nurse = orderNurse(pool, asset, o);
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
    private void repairHalfDone(RolePool pool, RoleSession asset, Set<String> inHospitalAdmissions,
                                List<String> events) {
        List<Map<String, Object>> pendingIssue = listOrders(asset, ST_PENDING_ISSUE);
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
        // 待审批：这是上一版把审批接口写错留下的存量单，能补的就补；补不了不刷日志
        List<Map<String, Object>> pendingApprove = listOrders(asset, ST_PENDING_APPROVE);
        if (pendingApprove != null) {
            int repaired = 0;
            int tried = 0;
            for (Map<String, Object> o : pendingApprove) {
                if (tried >= 20) {
                    break;
                }
                String admissionId = str(o.get("admissionId"));
                if (!admissionId.isBlank() && !inHospitalAdmissions.contains(admissionId)) {
                    continue;
                }
                tried++;
                String id = str(o.get("id"));
                String err = approveViaFlow(pool, asset, id, "同意，设备科安排发放");
                if (err == null) {
                    repaired++;
                }
            }
            if (repaired > 0) {
                events.add("补审批存量申请单 " + repaired + " 张");
            }
        }
    }

    // ───────── 随机下发：病区护士申请 → 设备科在统一待办审批 → 设备科发放 ─────────

    /** 给一位患者发一台共享池输液泵。成功返回 null，失败返回原因。 */
    private String assignOne(RolePool pool, RoleSession asset, long equipmentId,
                             Map<String, Object> p, List<String> events) {
        String admissionId = str(p.get("admissionId"));
        String patientName = str(p.get("patientName"));
        String bedNo = str(p.get("bedNo"));
        String wardName = str(p.get("wardName"));
        String wardId = str(p.get("wardId"));
        long deptId = p.get("deptId") instanceof Number n ? n.longValue() : 0;

        // 申请人只能是患者所在病区的护士：借用单落的是申请人科室，拿别的科室护士去申请，
        // 单据上的申请科室和患者所在病区对不上
        RoleSession nurse = wardNurse(pool, deptId);
        if (nurse == null) {
            return "缺病区护士会话（deptId=" + deptId + "）";
        }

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
        String approveErr = approveViaFlow(pool, asset, orderId, "同意，设备科安排发放");
        if (approveErr != null) {
            return "审批失败：" + approveErr;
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

    /**
     * 在 HIS 统一待办里找到这张借用单的审批任务并通过。
     *
     * <p>审批动作已经统一到流程引擎，{@code /iot/deviceRental/approve} 早就不存在了。
     * 待办按「我的待办」查询，不同审批人能不能看到由角色表达式决定，所以按候选人顺序试。
     *
     * @return 成功返回 null，失败返回原因
     */
    private String approveViaFlow(RolePool pool, RoleSession fallback, String orderId, String comment) {
        List<RoleSession> approvers = new ArrayList<>();
        for (String role : APPROVER_ROLES) {
            RoleSession s = pool.one(role);
            if (s != null && approvers.stream().noneMatch(x -> x.employeeId() == s.employeeId())) {
                approvers.add(s);
            }
        }
        if (approvers.isEmpty() && fallback != null) {
            approvers.add(fallback);
        }
        String lastErr = "没有可用审批人会话";
        for (RoleSession approver : approvers) {
            Long taskId = findTaskId(approver, orderId);
            if (taskId == null) {
                lastErr = "待办里没有这张单（" + approver.realName() + "）";
                continue;
            }
            CallResult r = http.post("/workflow/runtime/approve", approver.token(),
                    "{\"taskId\":" + taskId + ",\"message\":\"" + comment + "\"}");
            if (r.bizCode() == 200) {
                return null;
            }
            lastErr = r.message();
        }
        return lastErr;
    }

    /** 待办按流程名筛出设备借用单，按 businessId（= 借用单 ID）找任务。 */
    private Long findTaskId(RoleSession approver, String orderId) {
        for (int page = 1; page <= 3; page++) {
            // 统一待办的「我的待办」是 GET + query 参数（POST 会 405，拿不到 taskId 就会每轮留一张待审批死单）
            CallResult r = http.get("/workflow/runtime/listMyTasks?pageNum=" + page + "&pageSize=100",
                    approver.token());
            if (r.bizCode() != 200 || r.data() == null) {
                if (debugOnce.compareAndSet(true, false)) {
                    log.warn("【调试】待办查询失败：code={} msg={} approver={}", r.bizCode(), r.message(), approver.realName());
                }
                return null;
            }
            JsonNode records = r.data().path("records");
            if (!records.isArray() || records.isEmpty()) {
                if (debugOnce.compareAndSet(true, false)) {
                    log.warn("【调试】待办为空：total={} approver={}", r.data().path("total").asText(""), approver.realName());
                }
                return null;
            }
            for (JsonNode t : records) {
                if (orderId.equals(t.path("businessId").asText(""))) {
                    return t.path("taskId").asLong(0);
                }
            }
            if (debugOnce.compareAndSet(true, false)) {
                JsonNode first = records.get(0);
                log.warn("【调试】待办里没找到单 {}：本页 {} 条，首条 businessId={} taskId={} node={} approver={}",
                        orderId, records.size(), first.path("businessId").asText(""),
                        first.path("taskId").asText(""), first.path("nodeName").asText(""), approver.realName());
            }
            if (records.size() < 100) {
                return null;
            }
        }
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

    /** 还没走到发放在途的借用单占用哪些住院号（待审批/待发放/使用中）。失败返回 null。 */
    private Set<String> fetchOpenOrderAdmissions(RoleSession session) {
        Set<String> out = new LinkedHashSet<>();
        for (int status : new int[]{ST_PENDING_APPROVE, ST_PENDING_ISSUE, ST_IN_USE}) {
            List<Map<String, Object>> orders = listOrders(session, status);
            if (orders == null) {
                return null;
            }
            for (Map<String, Object> o : orders) {
                String admissionId = str(o.get("admissionId"));
                if (!admissionId.isBlank()) {
                    out.add(admissionId);
                }
            }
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
                "{\"status\":" + status + ",\"pageNum\":1,\"pageSize\":200}");
        if (r.bizCode() != 200 || r.data() == null) {
            return null;
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode n : r.data().path("records")) {
            out.add(http.mapper().convertValue(n, Map.class));
        }
        return out;
    }

    private RoleSession wardNurse(RolePool pool, long deptId) {
        if (deptId <= 0) {
            return pool.one("assetnurse");
        }
        RoleSession cached = wardNurses.get(deptId);
        if (cached != null) {
            return cached;
        }
        RoleSession s = null;
        try {
            s = pool.wardNurseFor(deptId);
        } catch (Exception e) {
            log.debug("取病区护士会话失败（deptId={}）：{}", deptId, e.getMessage());
        }
        if (s == null) {
            s = pool.one("assetnurse");
        }
        if (s != null) {
            wardNurses.put(deptId, s);
        }
        return s;
    }

    /** 归还单要用申请人所在科室的护士发起（HIS 校验单据归属）。 */
    private RoleSession orderNurse(RolePool pool, RoleSession fallback, Map<String, Object> order) {
        Object applicantDeptId = order.get("applicantDeptId");
        long deptId = applicantDeptId instanceof Number n ? n.longValue() : 0;
        RoleSession s = wardNurse(pool, deptId);
        return s == null ? fallback : s;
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
