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

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * 检查预约仿真：医技预约岗把「待预约检查申请」占号成预约单，再把到点的今日单签到，交给检查仿真引擎排队出结果。
 *
 * <p>只走 HIS 真实接口与真实岗位账号，不直连业务库：
 * <ol>
 *   <li>{@code /medicaltech/examAppoint/pendingListPage} 拉近期就诊的待预约申请（按就诊日期窗口，历史单不碰）；</li>
 *   <li>{@code /medicaltech/examAppoint/recommend} 拿该项目可承接设备的最近空档（同时补齐号源格子，幂等）；</li>
 *   <li>{@code /medicaltech/examAppoint/book} 占号，备注带 {@link #TAG} 便于区分仿真单；</li>
 *   <li>{@code /medicaltech/examAppoint/arrive} 只给「今天、已到时段前后」的已预约单签到，签到后由
 *       {@link InspectionSimService} 接排队、候检、出结果。</li>
 * </ol>
 *
 * <p>不做的事：不把历史（就诊日期在窗口外）未预约申请硬约到今天——患者当天不在院，真实医院对这类单的处理是
 * 超时关闭，不是补一个未来的号。
 */
@Service
public class ExamAppointSimService {

    private static final Logger log = LoggerFactory.getLogger(ExamAppointSimService.class);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    /** 仿真单备注标记：人工演示单不带，仿真只推进自己占的号。 */
    private static final String TAG = "SIM_SEED:exam-appoint";

    private static final String PENDING_PATH = "/medicaltech/examAppoint/pendingListPage";
    private static final String RECOMMEND_PATH = "/medicaltech/examAppoint/recommend";
    private static final String BOOK_PATH = "/medicaltech/examAppoint/book";
    private static final String LIST_PATH = "/medicaltech/examAppoint/listPage";
    private static final String ARRIVE_PATH = "/medicaltech/examAppoint/arrive";

    /** 检查记录查询 + 放射报告链（与检查工作站/放射报告同一批接口）。 */
    private static final String INSPECTION_LIST_PATH = "/medicaltech/inspection/list";
    private static final String RADIO_SUBMIT_PATH = "/medicaltech/radiology/report/submit";
    private static final String RADIO_DETAIL_PATH = "/medicaltech/radiology/report/getDetailByRecordId?recordId=";
    private static final String RADIO_AUDIT_PATH = "/medicaltech/radiology/report/audit";
    private static final String RADIO_PUBLISH_PATH = "/medicaltech/radiology/report/publish?reportId=";

    /** 预约单状态：1-已预约 2-已到检 3-已完成 4-已取消 5-爽约。 */
    private static final int BOOKED = 1;
    /** 检查记录状态：1-已登记 2-已签到 3-检查中 4-已出结果 5-已审核 6-已发布。 */
    private static final int RESULTED = 4;
    /** 报告状态：0-草稿 1-待审核 3-已审核 4-已发布。 */
    private static final int REPORT_DRAFT = 0;
    private static final int REPORT_PENDING_REVIEW = 1;
    private static final int REPORT_PUBLISHED = 4;

    private final JsonHttp http;
    private final AuthClient auth;
    private final Random random;

    private final String user;
    private final String password;
    private final int bookBatchSize;
    private final int windowDays;
    private final int arriveBatchSize;
    private final int arriveAheadMinutes;
    private final int arriveWindowMinutes;
    private final double todayRatio;
    private final int execBatchSize;
    private final String signPin;
    private final String listUser;
    private final String radiodocUser;
    private final String radioauditUser;

    private String token;

    private final LongAdder bookedTotal = new LongAdder();
    private final LongAdder bookFailedTotal = new LongAdder();
    private final LongAdder noDeviceTotal = new LongAdder();
    private final LongAdder arrivedTotal = new LongAdder();
    private final LongAdder arriveFailedTotal = new LongAdder();
    private final LongAdder executedTotal = new LongAdder();
    private final LongAdder reportedTotal = new LongAdder();
    private final LongAdder publishedTotal = new LongAdder();
    private final LongAdder execFailedTotal = new LongAdder();
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    private final Deque<String> failures = new ArrayDeque<>();

    /** 按岗位缓存的会话：一个账号一个 token，换人不换号。 */
    private final Map<String, Staff> staffs = new ConcurrentHashMap<>();

    public ExamAppointSimService(
            BizSimProperties props,
            @Value("${cs-sim.exam-appoint.user:qiqihang}") String user,
            @Value("${cs-sim.exam-appoint.password:123456}") String password,
            @Value("${cs-sim.exam-appoint.book-batch-size:8}") int bookBatchSize,
            @Value("${cs-sim.exam-appoint.window-days:2}") int windowDays,
            @Value("${cs-sim.exam-appoint.arrive-batch-size:5}") int arriveBatchSize,
            @Value("${cs-sim.exam-appoint.arrive-ahead-minutes:30}") int arriveAheadMinutes,
            @Value("${cs-sim.exam-appoint.arrive-window-minutes:180}") int arriveWindowMinutes,
            @Value("${cs-sim.exam-appoint.today-ratio:0.6}") double todayRatio,
            @Value("${cs-sim.exam-appoint.exec-batch-size:4}") int execBatchSize,
            @Value("${cs-sim.exam-appoint.sign-pin:246810}") String signPin,
            @Value("${cs-sim.exam-appoint.list-user:admin}") String listUser,
            @Value("${cs-sim.exam-appoint.radiodoc:cenlinyue}") String radiodocUser,
            @Value("${cs-sim.exam-appoint.radioaudit:lizhizheng}") String radioauditUser) {
        this.http = new JsonHttp(props.getBaseUrl());
        this.auth = new AuthClient(this.http);
        this.random = new Random(props.getSeed() == 0 ? System.nanoTime() : props.getSeed() ^ 0x45A77L);
        this.user = user;
        this.password = password;
        this.bookBatchSize = Math.max(1, bookBatchSize);
        this.windowDays = Math.max(0, windowDays);
        this.arriveBatchSize = Math.max(1, arriveBatchSize);
        this.arriveAheadMinutes = Math.max(0, arriveAheadMinutes);
        this.arriveWindowMinutes = Math.max(this.arriveAheadMinutes, arriveWindowMinutes);
        this.todayRatio = Math.max(0, Math.min(1, todayRatio));
        this.execBatchSize = Math.max(0, execBatchSize);
        this.signPin = signPin;
        this.listUser = listUser;
        this.radiodocUser = radiodocUser;
        this.radioauditUser = radioauditUser;
    }

    /** 一轮：先给今日到点单签到，再把已签到单推进到报告发布，最后补新预约。 */
    public synchronized Map<String, Object> sweep() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("arrived", arrivePhase());
        } catch (Exception e) {
            log.warn("检查预约仿真 签到一轮异常：{}", e.getMessage());
            out.put("arriveError", e.getMessage());
        }
        if (execBatchSize > 0) {
            try {
                out.put("executed", executePhase());
            } catch (Exception e) {
                log.warn("检查预约仿真 检查执行一轮异常：{}", e.getMessage());
                out.put("executeError", e.getMessage());
            }
        }
        try {
            out.put("booked", bookPhase());
        } catch (Exception e) {
            log.warn("检查预约仿真 占号一轮异常：{}", e.getMessage());
            out.put("bookError", e.getMessage());
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 占号预约
    // ------------------------------------------------------------------

    private int bookPhase() {
        LocalDate today = LocalDate.now();
        ObjectNode q = http.mapper().createObjectNode();
        q.put("startDate", today.minusDays(windowDays).format(DATE));
        q.put("endDate", today.format(DATE));
        q.put("pageNum", 1);
        q.put("pageSize", Math.min(100, bookBatchSize * 4));

        CallResult r = post(PENDING_PATH, q.toString());
        if (!ok(r)) {
            fail("拉待预约申请", "-", r, bookFailedTotal);
            return 0;
        }
        JsonNode rows = r.data() == null ? null : r.data().path("records");
        if (rows == null || !rows.isArray() || rows.isEmpty()) {
            log.debug("检查预约仿真 窗口内（近 {} 天）没有待预约申请", windowDays);
            return 0;
        }

        int booked = 0;
        for (JsonNode row : rows) {
            if (booked >= bookBatchSize) {
                break;
            }
            String applyId = text(row, "applyId");
            String applyNo = text(row, "applyNo");
            if (applyId.isBlank()) {
                continue;
            }
            try {
                if (bookOne(applyId, applyNo, today)) {
                    booked++;
                }
            } catch (Exception e) {
                bookFailedTotal.increment();
                log.warn("检查预约仿真 占号异常 {}：{}", applyNo, e.getMessage());
            }
        }
        return booked;
    }

    private boolean bookOne(String applyId, String applyNo, LocalDate today) {
        ObjectNode rec = http.mapper().createObjectNode();
        rec.put("applyId", applyId);
        CallResult rr = post(RECOMMEND_PATH, rec.toString());
        if (!ok(rr)) {
            fail("推荐时段", applyNo, rr, bookFailedTotal);
            return false;
        }
        JsonNode options = rr.data() == null ? null : rr.data().path("options");
        if (options == null || !options.isArray() || options.isEmpty()) {
            noDeviceTotal.increment();
            String msg = rr.data() == null ? "" : text(rr.data(), "message");
            log.info("检查预约仿真 {} 无可用时段：{}", applyNo, msg);
            return false;
        }
        JsonNode pick = pickOption(options, today);
        if (pick == null) {
            return false;
        }

        ObjectNode body = http.mapper().createObjectNode();
        body.put("applyId", applyId);
        body.put("deviceId", text(pick, "deviceId"));
        body.put("examDate", text(pick, "examDate"));
        body.put("startTime", text(pick, "startTime"));
        body.put("remark", TAG);
        CallResult br = post(BOOK_PATH, body.toString());
        if (!ok(br)) {
            fail("占号", applyNo, br, bookFailedTotal);
            return false;
        }
        bookedTotal.increment();
        String apptNo = br.data() == null ? "" : text(br.data(), "apptNo");
        log.info("检查预约仿真 占号成功 {} → {} {} {} {}（设备 {}）",
                applyNo, apptNo, text(pick, "examDate"), text(pick, "startTime"),
                text(br.data(), "itemName"), text(pick, "deviceName"));
        remember(Map.of("applyNo", applyNo, "apptNo", apptNo,
                "examDate", text(pick, "examDate"), "startTime", text(pick, "startTime"),
                "deviceName", text(pick, "deviceName")));
        return true;
    }

    /**
     * 选时段：按比例优先今天（今日已预约/到检才有数），今天没空档就退到最近一天。
     * 今天的空档还得留出赶路时间：早于「此刻 + arrive-ahead」的时段不选，否则签到时患者还没到。
     */
    private JsonNode pickOption(JsonNode options, LocalDate today) {
        boolean wantToday = random.nextDouble() < todayRatio;
        LocalTime earliest = LocalTime.now().plusMinutes(arriveAheadMinutes);
        List<JsonNode> todayCells = new ArrayList<>();
        for (JsonNode o : options) {
            if (today.format(DATE).equals(text(o, "examDate")) && !text(o, "startTime").isBlank()) {
                if (toTime(text(o, "startTime")).isAfter(earliest)) {
                    todayCells.add(o);
                }
            }
        }
        if (wantToday && !todayCells.isEmpty()) {
            return todayCells.get(random.nextInt(todayCells.size()));
        }
        return options.get(0);
    }

    // ------------------------------------------------------------------
    // 到检签到
    // ------------------------------------------------------------------

    private int arrivePhase() {
        LocalDate today = LocalDate.now();
        ObjectNode q = http.mapper().createObjectNode();
        q.put("startDate", today.format(DATE));
        q.put("endDate", today.format(DATE));
        q.put("status", BOOKED);
        q.put("pageNum", 1);
        q.put("pageSize", Math.min(100, arriveBatchSize * 6));

        CallResult r = post(LIST_PATH, q.toString());
        if (!ok(r)) {
            fail("拉今日预约", "-", r, arriveFailedTotal);
            return 0;
        }
        JsonNode rows = r.data() == null ? null : r.data().path("records");
        if (rows == null || !rows.isArray() || rows.isEmpty()) {
            return 0;
        }

        LocalDateTime now = LocalDateTime.now();
        int arrived = 0;
        for (JsonNode row : rows) {
            if (arrived >= arriveBatchSize) {
                break;
            }
            String apptId = text(row, "id");
            String apptNo = text(row, "apptNo");
            if (apptId.isBlank() || row.path("status").asInt(0) != BOOKED) {
                continue;
            }
            LocalDateTime slot = slotAt(text(row, "examDate"), text(row, "startTime"));
            if (slot == null) {
                continue;
            }
            // 只签「快到点/刚到点不久」的单：提前超过 arrive-ahead 或迟到超过窗口都留给人工处理
            if (now.isBefore(slot.minusMinutes(arriveAheadMinutes))
                    || now.isAfter(slot.plusMinutes(arriveWindowMinutes))) {
                continue;
            }
            ObjectNode body = http.mapper().createObjectNode();
            body.put("apptId", apptId);
            CallResult ar = post(ARRIVE_PATH, body.toString());
            if (ok(ar)) {
                arrived++;
                arrivedTotal.increment();
                log.info("检查预约仿真 到检签到 {}（{} {}）", apptNo, text(row, "examDate"), text(row, "startTime"));
            } else {
                fail("到检签到", apptNo, ar, arriveFailedTotal);
            }
        }
        return arrived;
    }

    private LocalDateTime slotAt(String examDate, String startTime) {
        if (examDate.isBlank() || startTime.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(examDate, DATE).atTime(toTime(startTime));
        } catch (Exception e) {
            return null;
        }
    }

    private LocalTime toTime(String value) {
        String v = value.trim();
        if (v.length() > 5) {
            v = v.substring(0, 5);
        }
        return LocalTime.parse(v, HHMM);
    }

    // ------------------------------------------------------------------
    // 检查执行：已签到 → 检查中 → 出结果 → 写报告 → 审核 → 发布
    // ------------------------------------------------------------------

    /**
     * 把「已出结果」的放射检查单推进到报告发布。
     *
     * <p>分工：预约台负责占号与签到（记录 2-已签到），{@link InspectionSimService} 负责设备回传
     * （签到时排进候检队列、到点把片子拍完写进记录 4-已出结果）；这里补最后一段——
     * 放射诊断医师写报告并签报告医师名（CA/PIN）→ 另一位诊断医师审核（不许自审自写）→ 发布，
     * 记录走到 5-已审核、6-已发布，临床端才看得见。
     *
     * <p>只做放射项目：超声/心电的检查单在检查站走「结果录入 + 双人审核」，执行科室在超声科、心电室，
     * 技师数据范围与这里登录的放射技师不同，混在一起会把「数据范围不符」当成链路故障每轮重撞。
     */
    private int executePhase() {
        // 列表用只读管理员拉：技师岗位的数据范围是「本科室」，跨科室的待写报告单会漏在外面
        Staff reader = staff(listUser);
        if (reader == null) {
            return 0;
        }
        ObjectNode q = http.mapper().createObjectNode();
        q.put("recordStatus", RESULTED);
        q.put("pageNum", 1);
        q.put("pageSize", 100);

        CallResult r = call(INSPECTION_LIST_PATH, reader, q.toString());
        if (!ok(r)) {
            fail("拉已出结果检查记录", "-", r, execFailedTotal);
            return 0;
        }
        JsonNode rows = inspectionRows(r.data());
        if (rows == null || !rows.isArray() || rows.isEmpty()) {
            return 0;
        }

        int done = 0;
        for (JsonNode row : rows) {
            if (done >= execBatchSize) {
                break;
            }
            String recordId = text(row, "id");
            String itemName = text(row, "inspectionItemName");
            String deptName = text(row, "inspectionDeptName");
            if (recordId.isBlank()) {
                continue;
            }
            // 服务端的 recordStatus 过滤不总是生效（接口兼容读写两种口径），拿到的行自己再筛一遍
            if (row.path("recordStatus").asInt(0) != RESULTED) {
                continue;
            }
            if (!isRadiologyItem(deptName, itemName)) {
                log.debug("检查预约仿真 跳过非放射项目 {}（{} / {}）", recordId, itemName, deptName);
                continue;
            }
            try {
                if (driveRadiologyReport(recordId, itemName)) {
                    done++;
                }
            } catch (Exception e) {
                execFailedTotal.increment();
                log.warn("检查预约仿真 报告链路异常 {}：{}", recordId, e.getMessage());
            }
        }
        return done;
    }

    /** 检查列表出参两种形状：/list 直接给数组，/listPage 包一层 records。 */
    private JsonNode inspectionRows(JsonNode data) {
        if (data == null || data.isMissingNode() || data.isNull()) {
            return null;
        }
        return data.isArray() ? data : data.path("records");
    }

    /**
     * 是不是放射诊断工作站能出报告的项目（DR/CT/MR/钼靶/造影/透视/摄片）。
     *
     * <p>彩超、心电、骨密度、内镜这些项目在检查项目目录里也可能挂在放射科执行，
     * 但报告由超声、心电工作站出，送放射诊断口必被拒——按项目名先挑出来，别每轮重撞。
     */
    private boolean isRadiologyItem(String deptName, String itemName) {
        if (itemName.isBlank()) {
            return false;
        }
        String n = itemName;
        for (String keyword : List.of("彩超", "超声", "心电图", "骨密度", "内镜", "胃镜", "肠镜",
                "肺功能", "脑电图", "肌电图", "眼底", "TCD", "动脉硬化", "PPD", "结核菌素")) {
            if (n.contains(keyword)) {
                return false;
            }
        }
        if (n.contains("DR") || n.contains("CT") || n.contains("MR") || n.contains("片")
                || n.contains("造影") || n.contains("钼靶") || n.contains("透视") || n.contains("摄片")) {
            return true;
        }
        return deptName.contains("放射");
    }

    /** 一张放射单走完报告链：写报告（没有就提交）→ 审核（待审核才审）→ 发布。 */
    private boolean driveRadiologyReport(String recordId, String itemName) {
        Staff doc = staff(radiodocUser);
        Staff audit = staff(radioauditUser);
        if (doc == null || audit == null) {
            return false;
        }

        CallResult detail = http.get(RADIO_DETAIL_PATH + recordId, doc.token);
        if (detail.httpStatus() == 401 || detail.bizCode() == 401) {
            staffs.remove(doc.username);
            doc = staff(doc.username);
            if (doc == null) {
                return false;
            }
            detail = http.get(RADIO_DETAIL_PATH + recordId, doc.token);
        }
        String reportId = text(detail.data(), "reportId");
        int reportStatus = detail.data() == null ? -1 : detail.data().path("reportStatus").asInt(-1);

        if (reportStatus == REPORT_PUBLISHED) {
            return false;
        }
        if (reportId.isBlank() || reportStatus <= REPORT_DRAFT) {
            ObjectNode rep = http.mapper().createObjectNode();
            rep.put("recordId", recordId);
            rep.put("examMethod", itemName);
            rep.put("reportContent", "影像清晰，受检部位未见明确异常密度影及占位征象。");
            rep.put("conclusion", "未见明显异常，请结合临床。");
            rep.put("suggestions", "如有不适随诊复查。");
            rep.put("positiveFlag", 0);
            rep.put("isCritical", 0);
            rep.put("pin", signPin);
            CallResult submitted = call(RADIO_SUBMIT_PATH, doc, rep.toString());
            if (!ok(submitted)) {
                if (String.valueOf(submitted.message()).contains("不是放射检查")) {
                    // 彩超/心电/骨密度这类项目挂在放射科名下但由超声、心电工作站出报告，
                    // 送进放射诊断口必被拒；这不是链路故障，交给对应工作站的仿真去写。
                    log.debug("检查预约仿真 跳过非放射项目 {}（{}）", recordId, itemName);
                    return false;
                }
                fail("写报告", recordId, submitted, execFailedTotal);
                return false;
            }
            reportedTotal.increment();
            reportId = text(submitted.data(), "reportId");
            reportStatus = REPORT_PENDING_REVIEW;
            if (reportId.isBlank()) {
                fail("取报告号", recordId, submitted, execFailedTotal);
                return false;
            }
        }

        if (reportStatus == REPORT_PENDING_REVIEW) {
            ObjectNode review = http.mapper().createObjectNode();
            review.put("reportId", reportId);
            review.put("pin", signPin);
            CallResult audited = call(RADIO_AUDIT_PATH, audit, review.toString());
            if (!ok(audited)) {
                String msg = String.valueOf(audited.message());
                if (msg.contains("自己书写")) {
                    // 存量报告里有写报告人就是这位审核人的（早期链路两人混用），换另一位诊断医师审
                    CallResult retry = call(RADIO_AUDIT_PATH, doc, review.toString());
                    if (!ok(retry)) {
                        fail("审核报告", recordId, retry, execFailedTotal);
                        return false;
                    }
                } else if (msg.contains("已有审核医师签名")) {
                    // 记录状态与签名不一致的存量单：签名已落，重签必被拒，不去重撞
                    log.debug("检查预约仿真 报告已签名，跳过 {}（{}）", recordId, msg);
                    return false;
                } else {
                    fail("审核报告", recordId, audited, execFailedTotal);
                    return false;
                }
            }
        }

        CallResult published = call(RADIO_PUBLISH_PATH + reportId, audit, "{}");
        if (!ok(published)) {
            fail("发布报告", recordId, published, execFailedTotal);
            return false;
        }

        executedTotal.increment();
        publishedTotal.increment();
        String patientName = text(published.data(), "patientName");
        log.info("检查预约仿真 放射报告已发布 记录 {} / {} / {}（报告 {}）",
                recordId, patientName.isBlank() ? "患者" : patientName, itemName, reportId);
        remember(Map.of("recordId", recordId, "itemName", itemName, "reportId", reportId,
                "patientName", patientName, "status", "已发布"));
        return true;
    }

    // ------------------------------------------------------------------
    // 登录 / 重试 / 工具
    // ------------------------------------------------------------------

    /** 岗位会话：登录拿 token，顺手带回真实姓名（结果录入/报告要填操作人）。 */
    private static final class Staff {
        private final String username;
        private final String realName;
        private String token;

        private Staff(String username, String token, String realName) {
            this.username = username;
            this.token = token;
            this.realName = realName;
        }
    }

    private Staff staff(String username) {
        Staff cached = staffs.get(username);
        if (cached != null) {
            return cached;
        }
        return loginStaff(username);
    }

    private synchronized Staff loginStaff(String username) {
        Staff cached = staffs.get(username);
        if (cached != null) {
            return cached;
        }
        try {
            Session session = auth.login(username, password);
            CallResult info = http.get("/auth/info", session.token());
            String realName = ok(info) ? text(info.data(), "realName") : "";
            Staff staff = new Staff(username, session.token(), realName);
            staffs.put(username, staff);
            log.info("检查预约仿真 岗位登录成功 {}（{} / role={}）", username,
                    realName.isBlank() ? "姓名未知" : realName, session.roleCode());
            return staff;
        } catch (Exception e) {
            log.warn("检查预约仿真 岗位登录失败 {}：{}", username, e.getMessage());
            return null;
        }
    }

    private CallResult call(String path, Staff staff, String body) {
        CallResult r = http.post(path, staff.token, body);
        if (r.httpStatus() == 401 || r.bizCode() == 401) {
            staffs.remove(staff.username);
            Staff fresh = loginStaff(staff.username);
            if (fresh == null) {
                return r;
            }
            r = http.post(path, fresh.token, body);
        }
        return r;
    }

    private CallResult post(String path, String body) {
        if (token == null || token.isBlank()) {
            login();
        }
        CallResult r = http.post(path, token, body);
        if (r.httpStatus() == 401 || r.bizCode() == 401) {
            login();
            r = http.post(path, token, body);
        }
        return r;
    }

    private synchronized String login() {
        Session session = auth.login(user, password);
        token = session.token();
        log.info("检查预约仿真 {} 登录成功（role={}）", user, session.roleCode());
        return token;
    }

    private boolean ok(CallResult r) {
        return r != null && r.transportOk() && r.bizCode() == 200;
    }

    private void fail(String step, String key, CallResult r, LongAdder counter) {
        counter.increment();
        String msg = r == null ? "无响应" : r.bizCode() + " " + r.message();
        log.warn("检查预约仿真{}失败 {}：{}", step, key, msg);
        synchronized (failures) {
            failures.addLast(step + " " + key + "：" + msg);
            while (failures.size() > 20) {
                failures.removeFirst();
            }
        }
    }

    private void remember(Map<String, Object> row) {
        synchronized (recent) {
            recent.addFirst(row);
            while (recent.size() > 20) {
                recent.removeLast();
            }
        }
    }

    private String text(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.path(field);
        return v == null || v.isMissingNode() || v.isNull() ? "" : v.asText("").trim();
    }

    /** 只读运行计数，供日志/观察台取用。 */
    public synchronized Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bookedTotal", bookedTotal.sum());
        m.put("bookFailedTotal", bookFailedTotal.sum());
        m.put("noDeviceTotal", noDeviceTotal.sum());
        m.put("arrivedTotal", arrivedTotal.sum());
        m.put("arriveFailedTotal", arriveFailedTotal.sum());
        m.put("executedTotal", executedTotal.sum());
        m.put("reportedTotal", reportedTotal.sum());
        m.put("publishedTotal", publishedTotal.sum());
        m.put("execFailedTotal", execFailedTotal.sum());
        m.put("bookBatchSize", bookBatchSize);
        m.put("windowDays", windowDays);
        m.put("arriveBatchSize", arriveBatchSize);
        m.put("execBatchSize", execBatchSize);
        m.put("todayRatio", todayRatio);
        m.put("recent", new ArrayList<>(recent));
        synchronized (failures) {
            m.put("failures", new ArrayList<>(failures));
        }
        return m;
    }
}
