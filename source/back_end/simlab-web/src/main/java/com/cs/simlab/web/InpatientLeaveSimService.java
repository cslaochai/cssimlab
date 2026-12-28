package com.cs.simlab.web;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.auth.Session;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiFunction;

/**
 * 住院请假离院链路仿真：护士申请/离院/回院，医生批准，按随机外出时长闭环。
 *
 * <p>这是 simlab 自己的 Java 节拍造数器，不直连 HIS 业务库，全部走真实接口、真实账号：
 * <ol>
 *   <li>每轮拉请假台账，只处理 remark 带 {@link #TAG} 的在途单，绝不推进人工演示单；</li>
 *   <li>待审批 → 医生批准；已批准 → 护士登记离院；已离院且到达该单返院时刻 → 护士回院销假；</li>
 *   <li>在途并发低于上限且超过新建间隔时，从护士可见在院患者里挑无在途请假的人新建申请。</li>
 * </ol>
 *
 * <p>两档外出节奏（返院时刻全部由单据自身时间 + 单号稳定哈希推导，不依赖内存倒计时，重启不跳变）：
 * <ul>
 *   <li>正常档：预计外出 2~5 小时，实际 15~60 分钟办完提前返院；</li>
 *   <li>超期档（{@code overdue-ratio}）：预计 30~60 分钟返回，实际在预计返回后再滞留
 *       30~120 分钟，期间单据处于「已离院且超过预计返回时间」，由 HIS 逾期未归催办任务扫到并催办，
 *       最终仍会回院闭环，不永久堆积。</li>
 * </ul>
 *
 * <p>申请→审批→离院由节拍轮次自然拉开（每轮每单最多推进一步），不会出现同一秒走完的失真数据。
 */
@Service
public class InpatientLeaveSimService {

    private static final Logger log = LoggerFactory.getLogger(InpatientLeaveSimService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String TAG = "SIM_SEED:inpatient-leave";
    private static final String LEAVE_PATH = "/patient/inpatient/leave";

    /** 请假状态：1-待审批 2-已批准 3-已离院 4-已返回。 */
    private static final int PENDING = 1, APPROVED = 2, OUT = 3;

    /** 预计外出时长不超过该分钟数的单据视为「超期档」短计划单。 */
    private static final long SHORT_PLAN_THRESHOLD_MINUTES = 90;

    private static final String[] REASONS = {
            "家属来院接回处理家庭急事，当日返院，已告知按时销假。",
            "需陪同家属到院外办理重要手续，申请临时外出，当日返回。",
            "家中有紧急事务需本人回去处理，家属全程陪同，保证按时返院。",
            "需返家取换季衣物及个人物品，当日往返，外出期间遵守注意事项。",
    };
    private static final String[] DESTINATIONS = {
            "长沙市岳麓区家中", "长沙市芙蓉区家中", "长沙市雨花区家属住处", "长沙市内政务大厅及家中",
    };
    private static final String[] ADVICES = {
            "病情平稳，同意家属陪同临时外出，已告知按时返院及外出注意事项；返院后由护士站评估并销假。",
            "同意临时外出，嘱避免劳累、按时服药，保持通讯畅通，如有不适立即返院就诊。",
            "评估一般情况可，家属陪同下可短时间离院，要求按时返院并到护士站销假。",
    };
    private static final String[] RETURN_NOTES = {
            "患者已返院，生命体征平稳，予以销假。",
            "按时返院，无不适，予以销假。",
            "家属陪同返院，一般情况可，予以销假。",
    };
    private static final String[] COMPANION_NAMES = {"胡建国", "李秀兰", "王桂芳", "张志强", "刘美玲", "陈卫国"};

    private final JsonHttp http;
    private final AuthClient auth;
    private final Random random;

    private final String nurseUser;
    private final String doctorUser;
    private final String password;
    private final int maxActive;
    private final long newIntervalMs;
    private final int stayMinMinutes;
    private final int stayMaxMinutes;
    private final double overdueRatio;
    private final int overdueExpectedMinMinutes;
    private final int overdueExpectedMaxMinutes;
    private final int overstayMinMinutes;
    private final int overstayMaxMinutes;

    private String nurseToken;
    private String doctorToken;
    // 初始为 0：启动首轮即可补第一张；是否狂建由 maxActive 与每轮最多一张兜底
    private long lastNewAtMs = 0L;

    private final LongAdder appliedTotal = new LongAdder();
    private final LongAdder overdueCreatedTotal = new LongAdder();
    private final LongAdder approvedTotal = new LongAdder();
    private final LongAdder checkedOutTotal = new LongAdder();
    private final LongAdder returnedTotal = new LongAdder();
    private final LongAdder failedTotal = new LongAdder();

    public InpatientLeaveSimService(
            BizSimProperties props,
            @Value("${cs-sim.inpatient-leave.nurse-user:caiqingyue}") String nurseUser,
            @Value("${cs-sim.inpatient-leave.doctor-user:chenyongchun}") String doctorUser,
            @Value("${cs-sim.inpatient-leave.password:123456}") String password,
            @Value("${cs-sim.inpatient-leave.max-active:3}") int maxActive,
            @Value("${cs-sim.inpatient-leave.new-interval-seconds:240}") long newIntervalSeconds,
            @Value("${cs-sim.inpatient-leave.stay-min-minutes:15}") int stayMinMinutes,
            @Value("${cs-sim.inpatient-leave.stay-max-minutes:60}") int stayMaxMinutes,
            @Value("${cs-sim.inpatient-leave.overdue-ratio:0.25}") double overdueRatio,
            @Value("${cs-sim.inpatient-leave.overdue-expected-min-minutes:30}") int overdueExpectedMin,
            @Value("${cs-sim.inpatient-leave.overdue-expected-max-minutes:60}") int overdueExpectedMax,
            @Value("${cs-sim.inpatient-leave.overstay-min-minutes:30}") int overstayMin,
            @Value("${cs-sim.inpatient-leave.overstay-max-minutes:120}") int overstayMax) {
        this.http = new JsonHttp(props.getBaseUrl());
        this.auth = new AuthClient(http);
        long seed = props.getSeed() == 0 ? System.nanoTime() : props.getSeed() ^ 0x1EAF1L;
        this.random = new Random(seed);
        this.nurseUser = nurseUser;
        this.doctorUser = doctorUser;
        this.password = password;
        this.maxActive = Math.max(1, maxActive);
        this.newIntervalMs = Math.max(30, newIntervalSeconds) * 1000L;
        this.stayMinMinutes = Math.max(1, stayMinMinutes);
        this.stayMaxMinutes = Math.max(this.stayMinMinutes, stayMaxMinutes);
        this.overdueRatio = Math.max(0, Math.min(1, overdueRatio));
        this.overdueExpectedMinMinutes = Math.max(10, overdueExpectedMin);
        this.overdueExpectedMaxMinutes = Math.max(this.overdueExpectedMinMinutes, overdueExpectedMax);
        this.overstayMinMinutes = Math.max(5, overstayMin);
        this.overstayMaxMinutes = Math.max(this.overstayMinMinutes, overstayMax);
    }

    /** 一轮推进：先处理在途单，再按配额新建。 */
    public synchronized Map<String, Object> sweep() {
        List<JsonNode> all = listRecent();
        List<JsonNode> active = new ArrayList<>();
        Map<String, JsonNode> companionByAdmission = new HashMap<>();
        for (JsonNode row : all) {
            String admissionNo = text(row, "admissionNo");
            if (!admissionNo.isBlank()) {
                companionByAdmission.putIfAbsent(admissionNo, row);
            }
            int status = row.path("leaveStatus").asInt(0);
            if (isSeed(row) && (status == PENDING || status == APPROVED || status == OUT)) {
                active.add(row);
            }
        }

        for (JsonNode row : active) {
            int status = row.path("leaveStatus").asInt(0);
            String id = text(row, "id");
            try {
                switch (status) {
                    case PENDING -> approve(id, text(row, "leaveNo"));
                    case APPROVED -> checkOut(id, text(row, "leaveNo"));
                    case OUT -> maybeCheckIn(row);
                    default -> { }
                }
            } catch (Exception e) {
                failedTotal.increment();
                log.warn("请假仿真推进异常 {}：{}", text(row, "leaveNo"), e.getMessage());
            }
        }

        maybeCreate(all, active, companionByAdmission);
        return status();
    }

    // ------------------------------------------------------------------
    // 状态推进
    // ------------------------------------------------------------------

    private void approve(String id, String leaveNo) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", id);
        body.put("allow", true);
        body.put("doctorAdvice", pick(ADVICES));
        // 请假是过程签：凭登录态落审批签名，不弹 PIN（与前端审批框一致）
        body.put("pin", "");
        CallResult r = asDoctor((h, token) -> h.post(LEAVE_PATH + "/approve", token, body.toString()));
        if (ok(r)) {
            approvedTotal.increment();
            log.info("请假仿真 医生批准 {}", leaveNo);
        } else {
            fail("批准", leaveNo, r);
        }
    }

    private void checkOut(String id, String leaveNo) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", id);
        CallResult r = asNurse((h, token) -> h.post(LEAVE_PATH + "/checkOut", token, body.toString()));
        if (ok(r)) {
            checkedOutTotal.increment();
            log.info("请假仿真 登记离院 {}", leaveNo);
        } else {
            fail("离院", leaveNo, r);
        }
    }

    private void maybeCheckIn(JsonNode row) {
        String id = text(row, "id");
        String leaveNo = text(row, "leaveNo");
        String key = leaveNo.isBlank() ? id : leaveNo;

        LocalDateTime due = resolveReturnDue(row, key);
        if (due != null && due.isAfter(LocalDateTime.now())) {
            return; // 未到返院时刻，下轮再看
        }

        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", id);
        body.put("returnNote", pick(RETURN_NOTES));
        CallResult r = asNurse((h, token) -> h.post(LEAVE_PATH + "/checkIn", token, body.toString()));
        if (ok(r)) {
            returnedTotal.increment();
            log.info("请假仿真 登记回院 {}", leaveNo);
        } else {
            fail("回院", leaveNo, r);
        }
    }

    /**
     * 计算该单应返院时刻：
     * 短计划（超期档）= 预计返回 + 稳定滞留时长；其余 = 实际离院 + 稳定外出时长。
     * 时间字段缺失或解析失败时返回 null（不拦截回院，避免单子永久挂起）。
     */
    private LocalDateTime resolveReturnDue(JsonNode row, String key) {
        String expectedReturn = text(row, "expectedReturnTime");
        String expectedLeave = text(row, "expectedLeaveTime");
        if (!expectedReturn.isBlank() && !expectedLeave.isBlank()) {
            try {
                LocalDateTime er = LocalDateTime.parse(expectedReturn, TS);
                LocalDateTime el = LocalDateTime.parse(expectedLeave, TS);
                long plannedMinutes = Duration.between(el, er).toMinutes();
                if (plannedMinutes >= 0 && plannedMinutes <= SHORT_PLAN_THRESHOLD_MINUTES) {
                    return er.plusMinutes(stableOverstayMinutes(key));
                }
            } catch (Exception ignored) {
                // 落到正常档/实际离院时间再试
            }
        }
        String actualLeave = text(row, "actualLeaveTime");
        if (!actualLeave.isBlank()) {
            try {
                return LocalDateTime.parse(actualLeave, TS).plusMinutes(stableStayMinutes(key));
            } catch (Exception ignored) {
                return null;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 新建申请
    // ------------------------------------------------------------------

    private void maybeCreate(List<JsonNode> all, List<JsonNode> active,
                             Map<String, JsonNode> companionByAdmission) {
        if (active.size() >= maxActive) {
            return;
        }
        if (System.currentTimeMillis() - lastNewAtMs < newIntervalMs) {
            return;
        }

        Set<String> busyAdmissionNos = new HashSet<>();
        for (JsonNode row : all) {
            int status = row.path("leaveStatus").asInt(0);
            if (status == PENDING || status == APPROVED || status == OUT) {
                String no = text(row, "admissionNo");
                if (!no.isBlank()) {
                    busyAdmissionNos.add(no);
                }
            }
        }

        List<JsonNode> candidates = listInpatients();
        JsonNode pick = null;
        for (JsonNode p : candidates) {
            if (p.path("activeLeaveCount").asInt(0) > 0) {
                continue;
            }
            if (busyAdmissionNos.contains(text(p, "admissionNo"))) {
                continue;
            }
            pick = p;
            break;
        }
        if (pick == null) {
            return;
        }

        String admissionId = text(pick, "admissionId");
        String admissionNo = text(pick, "admissionNo");
        String patientName = text(pick, "patientName");
        if (admissionId.isBlank()) {
            return;
        }

        JsonNode last = companionByAdmission.get(admissionNo);
        String companionName = last != null ? text(last, "companionName") : "";
        if (companionName.isBlank()) {
            companionName = pick(COMPANION_NAMES);
        }
        int relation = last != null && last.path("companionRelation").isInt()
                ? last.path("companionRelation").asInt(99) : 99;

        boolean overdue = random.nextDouble() < overdueRatio;
        long plannedMinutes = overdue
                ? randomBetween(overdueExpectedMinMinutes, overdueExpectedMaxMinutes)
                : 120L + random.nextInt(181);

        LocalDateTime now = LocalDateTime.now();
        ObjectNode body = http.mapper().createObjectNode();
        body.put("admissionId", admissionId);
        body.put("leaveType", 1);
        body.put("reason", pick(REASONS));
        body.put("destination", pick(DESTINATIONS));
        body.put("companionName", companionName);
        body.put("companionRelation", relation);
        body.put("companionPhone", "140" + String.format("%08d", random.nextInt(100_000_000)));
        body.put("expectedLeaveTime", now.format(TS));
        body.put("expectedReturnTime", now.plusMinutes(plannedMinutes).format(TS));
        body.put("remark", TAG);

        CallResult r = asNurse((h, token) -> h.post(LEAVE_PATH + "/upsert", token, body.toString()));
        if (ok(r)) {
            appliedTotal.increment();
            if (overdue) {
                overdueCreatedTotal.increment();
            }
            lastNewAtMs = System.currentTimeMillis();
            log.info("请假仿真 新建申请 {}（{} / {}{}）",
                    r.data() == null ? "" : r.data().asText(""),
                    patientName, admissionNo, overdue ? "，超期滞留样本" : "");
        } else {
            failedTotal.increment();
            log.warn("请假仿真 新建失败 {}：{} {}", patientName, r.bizCode(), r.message());
        }
    }

    // ------------------------------------------------------------------
    // HIS 读取
    // ------------------------------------------------------------------

    private List<JsonNode> listRecent() {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("pageNum", 1);
        q.put("pageSize", 100);
        CallResult r = asNurse((h, token) -> h.post(LEAVE_PATH + "/listPage", token, q.toString()));
        if (!ok(r) || r.data() == null) {
            fail("查询台账", "-", r);
            return List.of();
        }
        JsonNode records = r.data().path("records");
        List<JsonNode> out = new ArrayList<>();
        if (records.isArray()) {
            records.forEach(out::add);
        }
        return out;
    }

    private List<JsonNode> listInpatients() {
        CallResult r = asNurse((h, token) ->
                h.get(LEAVE_PATH + "/inpatients?limit=100", token));
        if (!ok(r) || r.data() == null || !r.data().isArray()) {
            fail("查询在院患者", "-", r);
            return List.of();
        }
        List<JsonNode> all = new ArrayList<>();
        r.data().forEach(all::add);
        // 随机挑人，避免总压在列表第一个患者身上
        Collections.shuffle(all, random);
        return all;
    }

    // ------------------------------------------------------------------
    // 登录 / 重试 / 工具
    // ------------------------------------------------------------------

    private CallResult asNurse(BiFunction<JsonHttp, String, CallResult> fn) {
        return call(true, fn);
    }

    private CallResult asDoctor(BiFunction<JsonHttp, String, CallResult> fn) {
        return call(false, fn);
    }

    private CallResult call(boolean nurse, BiFunction<JsonHttp, String, CallResult> fn) {
        String token = nurse ? nurseToken : doctorToken;
        if (token == null || token.isBlank()) {
            token = login(nurse);
        }
        CallResult r = fn.apply(http, token);
        if (r.httpStatus() == 401 || r.bizCode() == 401) {
            // token 过期：强制重登一次再试，仍失败则原样返回
            token = login(nurse);
            if (nurse) {
                nurseToken = token;
            } else {
                doctorToken = token;
            }
            r = fn.apply(http, token);
        }
        return r;
    }

    private synchronized String login(boolean nurse) {
        String user = nurse ? nurseUser : doctorUser;
        Session session = auth.login(user, password);
        String token = session.token();
        if (nurse) {
            nurseToken = token;
        } else {
            doctorToken = token;
        }
        log.info("请假仿真 {} 登录成功（role={}）", user, session.roleCode());
        return token;
    }

    private boolean ok(CallResult r) {
        return r != null && r.transportOk() && r.bizCode() == 200;
    }

    private void fail(String step, String leaveNo, CallResult r) {
        failedTotal.increment();
        String msg = r == null ? "无响应" : r.bizCode() + " " + r.message();
        log.warn("请假仿真{}失败 {}：{}", step, leaveNo, msg);
    }

    private boolean isSeed(JsonNode row) {
        return text(row, "remark").contains(TAG);
    }

    private String text(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.path(field);
        return v == null || v.isMissingNode() || v.isNull() ? "" : v.asText("").trim();
    }

    private String pick(String[] arr) {
        return arr[random.nextInt(arr.length)];
    }

    private long randomBetween(int minInclusive, int maxInclusive) {
        return minInclusive + random.nextInt(Math.max(1, maxInclusive - minInclusive + 1));
    }

    /** 单号/ID 稳定哈希到正常外出时长区间，重启后同一单等待时长不变。 */
    private int stableStayMinutes(String key) {
        int span = stayMaxMinutes - stayMinMinutes + 1;
        return stayMinMinutes + Math.floorMod(stableHash(key, 0x51A7), span);
    }

    /** 超期档在预计返回后的稳定滞留时长。 */
    private int stableOverstayMinutes(String key) {
        int span = overstayMaxMinutes - overstayMinMinutes + 1;
        return overstayMinMinutes + Math.floorMod(stableHash(key, 0x7E1B), span);
    }

    private int stableHash(String key, int salt) {
        return (key == null ? "" : key).hashCode() ^ salt;
    }

    /** 只读运行计数，供日志/后续观察台取用。 */
    public Map<String, Object> status() {
        Map<String, Object> m = new HashMap<>();
        m.put("appliedTotal", appliedTotal.sum());
        m.put("overdueCreatedTotal", overdueCreatedTotal.sum());
        m.put("approvedTotal", approvedTotal.sum());
        m.put("checkedOutTotal", checkedOutTotal.sum());
        m.put("returnedTotal", returnedTotal.sum());
        m.put("failedTotal", failedTotal.sum());
        m.put("stayMinutes", stayMinMinutes + "~" + stayMaxMinutes);
        m.put("overdueRatio", overdueRatio);
        m.put("maxActive", maxActive);
        return m;
    }
}
