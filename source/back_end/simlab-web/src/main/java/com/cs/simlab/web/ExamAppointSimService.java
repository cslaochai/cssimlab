package com.cs.simlab.web;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.auth.Session;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.ChaipayPayer;
import com.cs.simlab.biz.journey.RoleSession;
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
    /** 「yyyy-MM-dd HH:mm」：换档避让时算两档间隔用。 */
    private static final DateTimeFormatter DT_MIN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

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

    /** 检查站出报告（超声/心电/内镜/骨密度/肺功能/脑电）：执行录入 → 审核 → 发布，发布即收口预约单。 */
    private static final String STATION_AUDIT_PATH = "/medicaltech/inspection/audit";
    private static final String STATION_PUBLISH_PATH = "/medicaltech/inspection/publish?recordId=";

    /** 预约号源：预约中心按设备补号（幂等，已有格保持不变）。 */
    private static final String DEVICE_LIST_PATH = "/medicaltech/examDevice/selectList";
    private static final String SLOT_GENERATE_PATH = "/medicaltech/examDevice/slotGenerate";

    /** 收费台：按就诊出账 + 扫码收款，把「已提交」检查申请变成「已缴费」后才允许占号。 */
    private static final String PENDING_ENCOUNTER_PATH = "/charge/settlementBill/pendingListPage";
    private static final String PENDING_FEES_PATH = "/charge/settlementBill/listPendingFees";
    private static final String SETTLE_PATH = "/charge/settlementBill/settle";
    private static final String BILL_LIST_PATH = "/charge/settlementBill/listPage";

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
    /** 报告链（签名+PDF）单线程跑不动，按单并行；并发数同时是 HIS 侧并发压力上限。 */
    private final java.util.concurrent.ExecutorService execPool;
    private final String signPin;
    private final String listUser;
    private final String radiodocUser;
    private final String radioauditUser;
    /** 放射报告终审签发人：HIS 三级复核要求「报告医师 / 初审 / 终审」三人各不相同，
     *  发布必须由第三人签发；未配置就当链路只做到初审，不硬撞 500。 */
    private final String radioFinalUser;
    /** 检查站审核人：按执行科室配账号（"放射科:lizhizheng,超声医学科:guyajuan,…"）。
     *  真实医院报告由本科室技师/医师审，放射诊断医师审不了超声心电的记录。 */
    private final Map<String, String> stationAuditors;
    /** 收费员账号：门诊收费台由收费处经办，检查申请先缴费才进预约队列。 */
    private final String cashierUser;
    private final int payBatchSize;
    private final ChaipayPayer qrPayer;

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
    private final LongAdder paidTotal = new LongAdder();
    private final LongAdder payFailedTotal = new LongAdder();
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    private final Deque<String> failures = new ArrayDeque<>();
    /** 单张报告链最长等待（秒）：CA 签名 + PDF 落盘实测 10~25 秒，超时即放弃本轮，别把整轮挂死。 */
    private static final int EXEC_UNIT_TIMEOUT_SEC = 150;
    /** 一轮是否在跑：sweep 不能再拿对象监视器（见 sweep 注释），改用它做「不重入」闸。 */
    private final java.util.concurrent.atomic.AtomicBoolean sweeping = new java.util.concurrent.atomic.AtomicBoolean(false);
    /** 出码窗口限流已触发：本轮收款收工，别继续硬撞网关。 */
    private final java.util.concurrent.atomic.AtomicBoolean payBackoff = new java.util.concurrent.atomic.AtomicBoolean(false);
    /** 已经报过「无可用时段」的单：死单每轮都会再查一遍，日志只留第一次，避免整条链被刷屏。 */
    private final java.util.Set<String> noSlotLogged = java.util.concurrent.ConcurrentHashMap.newKeySet();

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
            @Value("${cs-sim.exam-appoint.exec-threads:6}") int execThreads,
            @Value("${cs-sim.exam-appoint.sign-pin:246810}") String signPin,
            @Value("${cs-sim.exam-appoint.list-user:admin}") String listUser,
            @Value("${cs-sim.exam-appoint.radiodoc:cenlinyue}") String radiodocUser,
            @Value("${cs-sim.exam-appoint.radioaudit:lizhizheng}") String radioauditUser,
            @Value("${cs-sim.exam-appoint.station-audit:}") String stationAuditSpec,
            @Value("${cs-sim.exam-appoint.radiofinal:}") String radioFinalUser,
            @Value("${cs-sim.exam-appoint.cashier:hannaying}") String cashierUser,
            @Value("${cs-sim.exam-appoint.pay-batch-size:6}") int payBatchSize) {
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
        this.radioFinalUser = radioFinalUser;
        this.stationAuditors = parseStationAuditors(stationAuditSpec);
        this.cashierUser = cashierUser;
        this.payBatchSize = Math.max(1, payBatchSize);
        // 扫码收款走收费台出码 → chaipay 买家真付 → HIS 查单入账，与门诊/住院缴费同一条链路；
        // 现金兜底由 cs-sim.chaipay.cash-fallback 控制，默认关（钱没进平台不算已收）。
        this.qrPayer = new ChaipayPayer(props, this.http, null);
        int threads = Math.max(1, Math.min(16, execThreads));
        java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger();
        this.execPool = java.util.concurrent.Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "exam-report-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    /** 解析 "放射科:lizhizheng,超声医学科:guyajuan" 形式的科室→审核账号表。 */
    private static Map<String, String> parseStationAuditors(String spec) {
        Map<String, String> out = new LinkedHashMap<>();
        if (spec == null || spec.isBlank()) {
            return out;
        }
        for (String pair : spec.split(",")) {
            String[] kv = pair.split(":", 2);
            if (kv.length == 2 && !kv[0].isBlank() && !kv[1].isBlank()) {
                out.put(kv[0].trim(), kv[1].trim());
            }
        }
        return out;
    }

    /**
     * 一轮：先补号源，再给今日到点单签到，再把已签到单推进到报告发布，最后补新预约。
     *
     * <p>这里刻意**不用** synchronized：报告链在 execPool 里跑，单张要刷新岗位会话
     * （{@link #loginStaff} 也是 synchronized on this）。若整轮持锁再等 Future，
     * 工作线程进不了 loginStaff，两边互等到死——实测 21:14 之后整条检查链彻底静默。
     * 改用 CAS 闸防空转重入即可。
     */
    public Map<String, Object> sweep() {
        if (!sweeping.compareAndSet(false, true)) {
            Map<String, Object> skip = new LinkedHashMap<>();
            skip.put("skipped", true);
            return skip;
        }
        try {
            return sweepOnce();
        } finally {
            sweeping.set(false);
        }
    }

    private Map<String, Object> sweepOnce() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("slots", ensureSlotPhase());
        } catch (Exception e) {
            log.warn("检查预约仿真 补号源一轮异常：{}", e.getMessage());
            out.put("slotError", e.getMessage());
        }
        try {
            out.put("paid", cashierPhase());
        } catch (Exception e) {
            log.warn("检查预约仿真 收费一轮异常：{}", e.getMessage());
            out.put("payError", e.getMessage());
        }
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
    // 号源：预约中心按设备补号
    // ------------------------------------------------------------------
    /**
     * 给每台开放预约的检查设备补号源（今天起 7 天，幂等）。
     *
     * <p>真实医院预约中心每天按设备档位把未来号源补满，检查科室只负责放号和停号；
     * 这里用同一个 /examDevice/slotGenerate 接口补，不直接写 biz_exam_slot。
     */
    private int ensureSlotPhase() {
        Staff clerk = staff(listUser);
        if (clerk == null) {
            return 0;
        }
        CallResult r = http.get(DEVICE_LIST_PATH, clerk.token);
        if (!ok(r)) {
            fail("拉检查设备清单", "-", r, execFailedTotal);
            return 0;
        }
        JsonNode rows = r.data();
        if (rows != null && rows.has("records")) {
            rows = rows.get("records");
        }
        if (rows == null || !rows.isArray() || rows.isEmpty()) {
            return 0;
        }
        LocalDate today = LocalDate.now();
        int done = 0;
        for (JsonNode d : rows) {
            if (d.path("status").asInt(1) != 1) {
                continue;
            }
            String deviceId = text(d, "id");
            if (deviceId.isBlank()) {
                continue;
            }
            int ahead = d.path("aheadDays").asInt(windowDays + 1);
            int days = Math.max(1, Math.min(7, ahead));
            ObjectNode body = http.mapper().createObjectNode();
            body.put("deviceId", deviceId);
            body.put("startDate", today.format(DATE));
            body.put("days", days);
            CallResult gen = call(SLOT_GENERATE_PATH, clerk, body.toString());
            if (ok(gen)) {
                done++;
            } else {
                log.debug("检查预约仿真 补号源失败 {}（{}）：{}", text(d, "deviceName"), deviceId, gen.message());
            }
        }
        if (done > 0) {
            log.info("检查预约仿真 号源已补齐 {} 台设备（今天起 7 天）", done);
        }
        return done;
    }

    // ------------------------------------------------------------------
    // 收费台：按就诊出账 + 扫码收款（检查申请「已提交」→「已缴费」）
    // ------------------------------------------------------------------
    /**
     * 收费处按就诊把待收费的账收掉。
     *
     * <p>真实顺序是「医生开单（已提交）→ 收费台出账收款（已缴费）→ 预约中心占号」：
     * 检查中心只受理已缴费申请，所以不让收费相位跑，占号就会一直被
     * 「当前状态『已提交』不可预约：检查须先缴费再预约」挡住（实测 1029 张待缴费单）。
     *
     * <p>取数用收费台首屏待收费榜，出账只针对「还没有账单」的就诊；已有账单未收齐的直接收它的欠款。
     */
    private int cashierPhase() {
        Staff cashier = staff(cashierUser);
        if (cashier == null) {
            return 0;
        }
        ObjectNode q = http.mapper().createObjectNode();
        // 待收费榜是 POST 入参且必带就诊类型（门诊 1 / 住院 2）：收费台与住院账务两条窗口，
        // 服务端不肯混列，不给类型直接 400「缺少就诊类型」。仿真只造门诊检查，先取门诊窗口。
        q.put("encounterType", 1);
        q.put("pageNum", 1);
        q.put("pageSize", Math.min(50, payBatchSize * 5));
        CallResult board = call(PENDING_ENCOUNTER_PATH, cashier, q.toString());
        if (!ok(board)) {
            fail("拉收费台待收费榜", "-", board, payFailedTotal);
            return 0;
        }
        JsonNode rows = board.data() == null ? null : board.data().path("records");
        if (rows == null || !rows.isArray() || rows.isEmpty()) {
            return 0;
        }
        RoleSession session = new RoleSession("cashier", cashier.token, cashier.roleCode,
                cashier.deptId, cashier.employeeId, cashier.realName);
        payBackoff.set(false);
        int paid = 0;
        for (JsonNode row : rows) {
            if (paid >= payBatchSize || payBackoff.get()) {
                break;
            }
            int encounterType = row.path("encounterType").asInt(1);
            String encounterId = text(row, "encounterId");
            if (encounterId.isBlank()) {
                continue;
            }
            try {
                if (settleAndPay(cashier, session, encounterType, encounterId)) {
                    paid++;
                }
            } catch (Exception e) {
                payFailedTotal.increment();
                String msg = String.valueOf(e.getMessage());
                // 出码窗口限流（收费台/支付网关的反刷单闸）：本轮到此为止，下一轮再来。
                // 继续硬撞只会把整段日志刷满，一分钱也收不进来。
                if (msg.contains("出码次数异常") || msg.contains("出码过于频繁")) {
                    log.info("检查预约仿真 出码触发窗口限流，本轮收款收工（已收 {} 笔）", paid);
                    break;
                }
                log.warn("检查预约仿真 收费异常 {}：{}", encounterId, msg);
            }
        }
        return paid;
    }

    private boolean settleAndPay(Staff cashier, RoleSession session, int encounterType, String encounterId) {
        long billId = 0L;
        String unpaid = "";
        // 1) 还锁在「待结算」的记账行：先出账成账单
        CallResult fees = okGet(PENDING_FEES_PATH + "?encounterType=" + encounterType
                + "&encounterId=" + encounterId, cashier);
        JsonNode feeRows = fees == null || fees.data() == null ? null : fees.data().path("fees");
        if (feeRows != null && feeRows.isArray() && feeRows.size() > 0) {
            ObjectNode st = http.mapper().createObjectNode();
            st.put("encounterType", encounterType);
            st.put("encounterId", encounterId);
            // 出账固定按自费（settlementMode=1）：参保患者走 2 会去查医保登记，出账整体失败；
            // 医保分账是收款后另一步，不挡出账。
            st.put("settlementMode", 1);
            // 账单类型（his_bill_type）是必填：门诊检查走「2-门诊诊间结算」，住院走「3-住院中途结算」。
            // 收费员在窗口上自己选，仿真按就诊类型替它选，不传就是 400「请选择账单类型」。
            st.put("billType", encounterType == 2 ? 3 : 2);
            CallResult settled = call(SETTLE_PATH, cashier, st.toString());
            if (!ok(settled)) {
                fail("出账", encounterId, settled, payFailedTotal);
                return false;
            }
            billId = settled.data() == null ? 0L : settled.data().path("id").asLong(0);
            unpaid = settled.data() == null ? "" : text(settled.data(), "unpaidAmount");
        }
        // 2) 已出账未收齐：按就诊找那张未收清的账单
        if (billId <= 0L) {
            ObjectNode bl = http.mapper().createObjectNode();
            bl.put("encounterType", encounterType);
            bl.put("encounterId", encounterId);
            bl.put("unpaidOnly", true);
            bl.put("pageNum", 1);
            bl.put("pageSize", 5);
            CallResult bills = call(BILL_LIST_PATH, cashier, bl.toString());
            if (!ok(bills)) {
                fail("拉未收齐账单", encounterId, bills, payFailedTotal);
                return false;
            }
            JsonNode recs = bills.data() == null ? null : bills.data().path("records");
            if (recs == null || !recs.isArray() || recs.isEmpty()) {
                // 该就诊没有待收的钱：正常跳过，不当失败
                return false;
            }
            JsonNode bill = recs.get(0);
            billId = bill.path("id").asLong(0);
            unpaid = text(bill, "unpaidAmount");
        }
        if (billId <= 0L) {
            return false;
        }
        java.math.BigDecimal due = num(unpaid);
        if (due.signum() <= 0) {
            return false;
        }
        // 3) 扫码收款：出码 → chaipay 买家真付 → HIS 查单入账
        ChaipayPayer.Outcome pay = qrPayer.payBill(session, billId);
        if (pay.booked()) {
            paidTotal.increment();
            log.info("检查预约仿真 收费台收款成功 就诊 {} 账单 {} 金额 {}（{}）",
                    encounterId, billId, due.toPlainString(), pay.payNo());
            return true;
        }
        if (qrPayer.cashFallback()) {
            CallResult cash = qrPayer.payCash(session, billId, due);
            if (ok(cash)) {
                paidTotal.increment();
                log.info("检查预约仿真 收费台现金兜底收款成功 就诊 {} 账单 {} 金额 {}",
                        encounterId, billId, due.toPlainString());
                return true;
            }
            fail("现金收款", encounterId, cash, payFailedTotal);
            return false;
        }
        payFailedTotal.increment();
        String reason = pay.reason() == null ? "" : pay.reason();
        if (reason.contains("出码次数异常") || reason.contains("出码过于频繁")) {
            payBackoff.set(true);
            log.info("检查预约仿真 出码触发窗口限流，本轮收款收工：{}", reason);
            return false;
        }
        log.warn("检查预约仿真 收费失败 就诊 {} 账单 {}：{}", encounterId, billId, reason);
        return false;
    }

    private CallResult okGet(String path, Staff staff) {
        CallResult r = http.get(path, staff.token);
        if (r.httpStatus() == 401 || r.bizCode() == 401) {
            staffs.remove(staff.username);
            Staff fresh = loginStaff(staff.username);
            if (fresh != null) {
                r = http.get(path, fresh.token);
            }
        }
        return ok(r) ? r : null;
    }

    private static java.math.BigDecimal num(String v) {
        try {
            return v == null || v.isBlank() ? java.math.BigDecimal.ZERO : new java.math.BigDecimal(v.trim());
        } catch (NumberFormatException e) {
            return java.math.BigDecimal.ZERO;
        }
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
            // 还没缴费的单不归预约岗管：真实医院是收费后再进预约队列，这里跳过（收费相位下一轮补付）
            if (row.has("applyStatus") && row.path("applyStatus").asInt(0) != 2) {
                continue;
            }
            // 服务端已判「排不上号」（项目停用/不在字典/不参与预约/无在售设备承接）的直接跳过，
            // 别每轮拿它去撞推荐接口再刷一条 warn——这类单是预约岗要打电话联系患者转项或退费的死单。
            if (row.has("bookable") && !row.path("bookable").asBoolean(true)) {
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
            if (noSlotLogged.add(applyNo)) {
                log.info("检查预约仿真 {} 无可用时段：{}", applyNo, msg);
            } else {
                log.debug("检查预约仿真 {} 仍无可用时段：{}", applyNo, msg);
            }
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
        // 患者当天的预约撞车：真实预约岗会换一个时段避让，而不是把这单当失败扔掉。
        // 换档必须换到「离已试时段至少 1.5 小时」的档，否则同一个上午再撞下一次还是同一条错。
        java.util.List<String> tried = new java.util.ArrayList<>();
        tried.add(text(pick, "examDate") + " " + text(pick, "startTime"));
        for (int attempt = 0; !ok(br) && attempt < 3; attempt++) {
            String msg = br.message() == null ? "" : br.message();
            if (!msg.contains("患者冲突")) {
                break;
            }
            JsonNode alt = pickAvoiding(options, tried);
            if (alt == null) {
                break;
            }
            pick = alt;
            tried.add(text(pick, "examDate") + " " + text(pick, "startTime"));
            body.put("deviceId", text(pick, "deviceId"));
            body.put("examDate", text(pick, "examDate"));
            body.put("startTime", text(pick, "startTime"));
            br = post(BOOK_PATH, body.toString());
        }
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
     * 从候选中挑一个与已试时段都隔开至少 90 分钟的空档（患者同一上午连撞两台机器很常见）。
     *
     * @param tried 「yyyy-MM-dd HH:mm」形式的已试时段
     */
    private JsonNode pickAvoiding(JsonNode options, List<String> tried) {
        for (JsonNode o : options) {
            String date = text(o, "examDate");
            String start = text(o, "startTime");
            if (date.isBlank() || start.isBlank()) {
                continue;
            }
            java.time.LocalDateTime at = java.time.LocalDateTime.parse(date + " " + start, DT_MIN);
            boolean clash = false;
            for (String t : tried) {
                java.time.LocalDateTime prev = java.time.LocalDateTime.parse(t, DT_MIN);
                if (Math.abs(java.time.Duration.between(prev, at).toMinutes()) < 90) {
                    clash = true;
                    break;
                }
            }
            if (!clash) {
                return o;
            }
        }
        return null;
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

        java.util.List<JsonNode> todo = new java.util.ArrayList<>();
        for (JsonNode row : rows) {
            if (todo.size() >= execBatchSize) {
                break;
            }
            String recordId = text(row, "id");
            // 服务端的 recordStatus 过滤不总是生效（接口兼容读写两种口径），拿到的行自己再筛一遍
            if (!recordId.isBlank() && row.path("recordStatus").asInt(0) == RESULTED) {
                todo.add(row);
            }
        }
        if (todo.isEmpty()) {
            return 0;
        }
        // 一单报告要 CA 签名 + PDF 落盘，实测 10~25 秒；串行跑 40 单能把整个 tick 吃满，
        // 后面的占号相位只能干等。按单并行（每单独立记录、互不共享状态），并发数由 exec-threads 控。
        java.util.List<java.util.concurrent.Future<Boolean>> futures = new java.util.ArrayList<>();
        for (JsonNode row : todo) {
            futures.add(execPool.submit(() -> driveOne(row)));
        }
        int done = 0;
        for (java.util.concurrent.Future<Boolean> f : futures) {
            try {
                if (Boolean.TRUE.equals(f.get(EXEC_UNIT_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS))) {
                    done++;
                }
            } catch (java.util.concurrent.TimeoutException e) {
                f.cancel(true);
                execFailedTotal.increment();
                log.warn("检查预约仿真 报告链路单张超时 {} 秒，本轮放弃（下轮重试）", EXEC_UNIT_TIMEOUT_SEC);
            } catch (Exception e) {
                execFailedTotal.increment();
                log.warn("检查预约仿真 报告链路异常：{}", e.getMessage());
            }
        }
        return done;
    }

    /** 单张已出结果单的报告链（放射口 or 检查站口），给并行池用。 */
    private boolean driveOne(JsonNode row) {
        String recordId = text(row, "id");
        String itemName = text(row, "inspectionItemName");
        String deptName = text(row, "inspectionDeptName");
        try {
            if (!isRadiologyItem(deptName, itemName)) {
                // 非放射项目（彩超/心电/内镜/骨密度…）不走放射诊断站，改走检查站：审核 → 发布
                return driveStationReport(recordId, itemName, deptName);
            }
            return driveRadiologyReport(recordId, itemName, deptName);
        } catch (Exception e) {
            execFailedTotal.increment();
            log.warn("检查预约仿真 报告链路异常 {}：{}", recordId, e.getMessage());
            return false;
        }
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

    /** 终审签发人：配置了且与报告医师、初审医师都不是同一人才算可用。 */
    private Staff finalSigner(Staff doc, Staff audit) {
        if (radioFinalUser == null || radioFinalUser.isBlank()) {
            return null;
        }
        Staff s = staff(radioFinalUser);
        if (s == null || s.employeeId == doc.employeeId || s.employeeId == audit.employeeId) {
            return null;
        }
        return s;
    }

    /** 一张放射单走完报告链：写报告（没有就提交）→ 审核（待审核才审）→ 发布。 */
    private boolean driveRadiologyReport(String recordId, String itemName, String deptName) {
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
                    // 彩超/心电/骨密度/喉镜这类项目挂在放射科名下但报告不在放射诊断口出，
                    // 送进来必被拒；不是链路故障，转检查站审核+发布继续走完。
                    log.debug("检查预约仿真 非放射项目转检查站 {}（{}）", recordId, itemName);
                    return driveStationReport(recordId, itemName, deptName);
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
                    // 存量单里报告医师就是这位审核人（早期链路两人混用同一账号），换谁签都还是同人：
                    // 属库存脏数据，跳过明细，不按 500 计（新单写报告人与审核人是两个人，正常走通）
                    log.debug("检查预约仿真 报告人与审核人同人，跳过存量单 {}", recordId);
                    return false;
                } else if (msg.contains("不在当前岗位的数据范围内")) {
                    // 记录执行科室不是本审核人所在科室（超声/心电/内镜挂放射口执行科室的存量行）：
                    // 换科室要在站内审，放射口签不动，跳过明细，不按 500 计
                    log.debug("检查预约仿真 执行科室 {} 不在放射审核岗数据范围，跳过 {}", deptName, recordId);
                    return false;
                } else if (msg.contains("已有审核医师签名")) {
                    // 记录状态与签名不一致的存量单：签名已落，重签必被拒，不去重撞
                    log.debug("检查预约仿真 报告已签名，跳过 {}（{}）", recordId, msg);
                    return false;
                } else if (msg.contains("不是放射检查")) {
                    // 报告是存量行（早先提交时未拦），审核口才按项目类型 5 拦下：
                    // 经颅磁/心电这类功能科项目挂着放射科执行科室，报告在检查站出，转站内审核发布。
                    log.debug("检查预约仿真 放射审核口拒非放射项目，转检查站 {}（{}）", recordId, itemName);
                    return driveStationReport(recordId, itemName, deptName);
                } else {
                    fail("审核报告", recordId, audited, execFailedTotal);
                    return false;
                }
            }
        }

        // 发布 = 三级复核的终审签发：报告医师（doc）、初审（audit）都已签过，
        // HIS 拒「终审人不能与初审人同一人」，必须换第三位医师签发。
        Staff signer = finalSigner(doc, audit);
        if (signer == null) {
            log.debug("检查预约仿真 未配放射终审人，报告 {} 停在已审核待签发", reportId);
            return false;
        }
        CallResult published = call(RADIO_PUBLISH_PATH + reportId, signer, "{}");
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

    /**
     * 一张非放射单走完检查站报告链：审核（CA/PIN）→ 发布（发布即收口预约单）。
     *
     * <p>结果录入由检查仿真（设备回传/技师录入）先推到 4-已出结果，这里只补后两位：
     * 换另一位审核人签名（不许自审自写），发布后记录到 6-已发布、预约单转 3-已完成。
     */
    private boolean driveStationReport(String recordId, String itemName, String deptName) {
        String auditorUser = stationAuditors.getOrDefault(
                deptName == null ? "" : deptName.trim(), radioauditUser);
        Staff auditor = staff(auditorUser);
        if (auditor == null) {
            return false;
        }
        ObjectNode auditBody = http.mapper().createObjectNode();
        auditBody.put("recordId", recordId);
        auditBody.put("pin", signPin);
        CallResult audited = call(STATION_AUDIT_PATH, auditor, auditBody.toString());
        if (!ok(audited)) {
            String msg = String.valueOf(audited.message());
            if (msg.contains("不能重复审核") || msg.contains("已审核")) {
                // 审核已落过签的库存单：再签必被拒，直接去试发布
                log.debug("检查预约仿真 检查站记录已审核，直接发布 {}", recordId);
            } else if (msg.contains("自己书写")) {
                // 存量单报告医师与审核人是同一账号，站内换不了人：跳过明细，不按 500 计
                log.debug("检查预约仿真 检查站报告同人书写审核，跳过存量单 {}", recordId);
                return false;
            } else if (msg.contains("不在当前岗位的数据范围内")) {
                // 该执行科室没有配审核岗账号：不是链路故障，记一条明细跳过，别按 500 计
                log.debug("检查预约仿真 科室 {} 未配检查站审核账号，跳过 {}", deptName, recordId);
                return false;
            } else if (msg.contains("不在检查项目字典")) {
                // 项目编码是历史脏数据（如 IN-01），执行科室无从归属：不进字典谁都不认，
                // 这类单属于主数据欠账，跳过明细，等字典补齐后再回扫。
                log.debug("检查预约仿真 项目不在检查项目字典，跳过 {}（{}）", recordId, itemName);
                return false;
            } else {
                fail("检查站审核", recordId, audited, execFailedTotal);
                return false;
            }
        }
        CallResult published = call(STATION_PUBLISH_PATH + recordId, auditor, "{}");
        if (!ok(published)) {
            fail("检查站发布", recordId, published, execFailedTotal);
            return false;
        }
        publishedTotal.increment();
        log.info("检查预约仿真 检查站报告已发布 记录 {} / {}", recordId, itemName);
        remember(Map.of("recordId", recordId, "itemName", itemName, "status", "已发布"));
        return true;
    }

    // ------------------------------------------------------------------
    // 登录 / 重试 / 工具
    // ------------------------------------------------------------------
    /** 岗位会话：登录拿 token，顺手带回真实姓名（结果录入/报告要填操作人）。 */
    private static final class Staff {
        private final String username;
        private final String realName;
        private final String roleCode;
        private final long deptId;
        private final long employeeId;
        private String token;

        private Staff(String username, String token, String realName, String roleCode,
                      long deptId, long employeeId) {
            this.username = username;
            this.token = token;
            this.realName = realName;
            this.roleCode = roleCode;
            this.deptId = deptId;
            this.employeeId = employeeId;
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
            JsonNode d = ok(info) ? info.data() : null;
            String realName = d == null ? "" : text(d, "realName");
            long deptId = d == null ? 0L : d.path("deptId").asLong(0);
            // /auth/info 只到 userId：员工工号要另外从档案取（扫码收款/签名都按员工维留痕）
            long employeeId = 0L;
            CallResult cur = http.get("/system/employee/current", session.token());
            if (ok(cur)) {
                employeeId = cur.data().path("id").asLong(0);
                String empName = text(cur.data(), "empName");
                if (!empName.isBlank()) {
                    realName = empName;
                }
            }
            Staff staff = new Staff(username, session.token(), realName,
                    session.roleCode(), deptId, employeeId);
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
        m.put("paidTotal", paidTotal.sum());
        m.put("payFailedTotal", payFailedTotal.sum());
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
