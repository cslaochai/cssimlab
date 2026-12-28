package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * 预约到院台：把「提前约好的号」接回当天门诊链路。
 *
 * <p>为什么要有这一层：预约簿（{@link OpdAppointBook}）每天给未来几天铺几千个号，
 * 但这些号只写进 HIS、当天没有任何环节去消费它们——患者永远「约了不来」，号停在
 * {@code 已挂号 + 待收费}，既不签到也不进候诊，只能靠半夜的日终结转判爽约收尾。
 * 仿真跑出来就是用户看到的那一幕：预约看板上一片待收费，签到数几乎是零。
 *
 * <p>这里按真实门诊的到院率抽一批出来，交给 {@link JourneyRunner#run(AdoptedAppoint, boolean, boolean)}
 * 在原挂号单上接着走；抽剩下的是真爽约，留给日终结转。
 */
public final class AppointArrivalDesk {

    private static final Logger log = LoggerFactory.getLogger(AppointArrivalDesk.class);

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    /** 单页上限：listPage 的 pageSize 被 PageParam 夹到 200。 */
    private static final int PAGE_SIZE = 200;

    /** 最多翻多少页：一天全院预约号三四千，12 页 × 200 足够，翻不到就按已拉的算。 */
    private static final int MAX_PAGES = 12;

    private final BizSimProperties props;
    private final JsonHttp http;
    private final Random random;

    /** 今天还没到院的预约号，抽好等着被链路逐个领走。 */
    private final ConcurrentLinkedDeque<AdoptedAppoint> queue = new ConcurrentLinkedDeque<>();

    private volatile LocalDate loadedDay;
    private volatile Map<String, Object> stats = new LinkedHashMap<>();

    public AppointArrivalDesk(BizSimProperties props, JsonHttp http, Random random) {
        this.props = props;
        this.http = http;
        this.random = random;
    }

    /** 还剩几个没领（看板用）。 */
    public int remaining() {
        return queue.size();
    }

    public Map<String, Object> snapshot() {
        return stats;
    }

    /**
     * 拉一遍当天已约未到院的号，按到院率抽样入队。
     *
     * <p>只在队列空或跨天时调：中途重拉会把已经领走但还没走完的患者再抽进来一次，
     * 同一张挂号单被两条循环同时推，签到就会撞「已签到」。
     *
     * @param reader 有 {@code opd:appointments:list} 的岗位（收费员 10015 就有）
     */
    public synchronized void refresh(RoleSession reader) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (reader == null) {
            out.put("error", "没有挂号查询岗位，预约到院台不启用");
            stats = out;
            return;
        }
        LocalDate today = LocalDate.now();
        List<AdoptedAppoint> all = fetchToday(reader, today);
        double rate = Math.max(0, Math.min(1, props.getJourney().getArrivalRate()));
        List<AdoptedAppoint> arrived = new ArrayList<>();
        int skippedNoBill = 0;
        for (AdoptedAppoint a : all) {
            if (a.billId() <= 0 || a.deptId() <= 0 || a.doctorId() <= 0) {
                // 没账单的号签到闸门过不去（「尚未支付」），没科室/医生的号分诊接不了，
                // 这类只能留给结转，别让链路去撞一堆死号
                skippedNoBill++;
                continue;
            }
            if (random.nextDouble() < rate) {
                arrived.add(a);
            }
        }
        Collections.sort(arrived, java.util.Comparator.comparing(AdoptedAppoint::slotTime));
        queue.clear();
        queue.addAll(arrived);
        loadedDay = today;
        out.put("date", today.format(DAY));
        out.put("booked", all.size());
        out.put("arrived", arrived.size());
        out.put("noShow", all.size() - arrived.size());
        out.put("skippedNoBill", skippedNoBill);
        out.put("arrivalRate", rate);
        stats = out;
        log.info("预约到院台 {}：当天预约号 {} 个，按到院率 {} 抽中 {} 个到院、{} 个爽约（留给日终结转）",
                today, all.size(), rate, arrived.size(), all.size() - arrived.size());
    }

    /** 队列空了才补拉（当天中途 HIS 又约进来的号不追，跨天由调用方判断）。 */
    public boolean drained(LocalDate today) {
        return queue.isEmpty() || !today.equals(loadedDay);
    }

    /** 领一张到院号；没有就返回 null，调用方退回现场挂号。 */
    public AdoptedAppoint poll() {
        return poll(java.time.LocalDateTime.now());
    }

    /**
     * 按时段领号：只有「号源时段已经到了」的患者才准到院。
     *
     * <p>以前是按到院率抽一批直接洗牌领走，11 点的号可能在 8 点半就敲门、8 点半的号排到下午，
     * 预约时段在系统里毫无意义。现在队列按 slotStart 升序，到点才放人。
     */
    public AdoptedAppoint poll(java.time.LocalDateTime now) {
        AdoptedAppoint head = queue.peekFirst();
        if (head == null) {
            return null;
        }
        java.time.LocalDateTime due = slotTime(head.slotTime());
        if (due != null && due.isAfter(now)) {
            return null;
        }
        return queue.pollFirst();
    }

    /** 队头那一位的号源时段（看板展示「下一批几点到院」）。 */
    public String nextDueSlot() {
        AdoptedAppoint head = queue.peekFirst();
        return head == null ? "" : head.slotTime();
    }

    private static java.time.LocalDateTime slotTime(String slotStart) {
        if (slotStart == null || slotStart.isBlank()) {
            return null;
        }
        try {
            String s = slotStart.trim().replace('T', ' ');
            if (s.length() == 16) {
                s = s + ":00";
            }
            return java.time.LocalDateTime.parse(s, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        } catch (Exception e) {
            // 时段解析不了就当作已到点，别让整队卡死
            return null;
        }
    }

    private List<AdoptedAppoint> fetchToday(RoleSession reader, LocalDate day) {
        List<AdoptedAppoint> out = new ArrayList<>();
        for (int page = 1; page <= MAX_PAGES; page++) {
            String path = "/appoint/listPage?visitDate=" + day.format(DAY)
                    + "&registStatus=1&pageNum=" + page + "&pageSize=" + PAGE_SIZE;
            CallResult r = http.get(path, reader.token());
            if (r.bizCode() != 200 || r.data() == null) {
                log.warn("拉当天预约号失败（第 {} 页）：code={} {}", page, r.bizCode(), r.message());
                break;
            }
            JsonNode records = r.data().path("records");
            if (records.isEmpty()) {
                break;
            }
            for (JsonNode n : records) {
                // 只看提前约的号：现场/自助/网上挂号的人当天就在窗口，不存在「到院」这一步
                if (n.path("registSource").asInt(0) != 4) {
                    continue;
                }
                out.add(new AdoptedAppoint(
                        n.path("id").asLong(0),
                        n.path("billId").asLong(0),
                        n.path("patientId").asLong(0),
                        n.path("patientNo").asText(""),
                        n.path("patientName").asText(""),
                        n.path("gender").asInt(0),
                        n.path("age").asInt(0),
                        n.path("scheduleId").asLong(0),
                        n.path("slotId").asLong(0),
                        n.path("slotStart").asText(""),
                        n.path("deptId").asLong(0),
                        n.path("deptName").asText(""),
                        n.path("doctorId").asLong(0),
                        n.path("doctorName").asText("")));
            }
        }
        return out;
    }
}
