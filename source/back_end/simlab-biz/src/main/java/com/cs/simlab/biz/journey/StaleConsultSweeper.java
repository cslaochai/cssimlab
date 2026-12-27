package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.persona.DeptProfile;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.common.util.SimRand;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 门诊就诊超时接管器：把「已叫号、就诊中」但超过阈值仍未结诊的残留单，用经治医生本人 token
 * 补一份科室对口门诊病历并 {@code forceSubmit} 强结诊，释放队列让下一位就诊。
 *
 * <p>它与 {@link DraftOverdueSweeper} 的分工：后者按「草稿超时催办消息」处理<b>已有病历草稿</b>
 * 的单；本类处理叫号后 worker 中断/重启、<b>连病历都没建</b>的滞留队列单（按 {@code biz_queue}
 * 的就诊中状态 + 开始时间扫描）。
 *
 * <p>纪律：
 * <ul>
 *   <li>身份必须是号主医生本人（{@link RolePool#allDoctors()}），池里没有的医生不拿别人顶；</li>
 *   <li>医生接诊锁被活跃循环持有时 {@link OpdConsultLocks#tryLock} 失败即跳过，不抢正常问诊；</li>
 *   <li>只补病历文本与真实科室诊断，<b>不开处方、不产生药费</b>，避免再卡库存/缴费/发药；</li>
 *   <li>一轮限量、同一单失败冷却，积压慢慢消化；已结诊/重复提交类业务返回按跳过处理。</li>
 * </ul>
 */
public final class StaleConsultSweeper {

    private static final Logger log = LoggerFactory.getLogger(StaleConsultSweeper.class);

    /** 队列状态：3-就诊中。 */
    private static final int QUEUE_SEEING = 3;

    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final BizSimProperties props;
    private final JsonHttp http;
    private final RolePool pool;

    /** 本接管器（进程）启动时刻：{@code stale-handle-backlog=false} 时只接这之后开始的就诊。 */
    private final LocalDateTime startedAt = LocalDateTime.now();

    /** queueId → 上次失败时间戳，用于失败冷却。 */
    private final Map<String, Long> lastFailAt = new HashMap<>();

    public StaleConsultSweeper(BizSimProperties props, JsonHttp http, RolePool pool) {
        this.props = props;
        this.http = http;
        this.pool = pool;
    }

    /** 一张单的接管结果。{@code skipped=true} 表示无需处理（活跃接诊中/已被收口等）。 */
    public record Action(long queueId, long registId, String patientName, String doctorName,
                         boolean ok, boolean skipped, Integer bizCode, Long ms, String result) {
    }

    /** 一轮汇总。 */
    public record Report(int scanned, int handled, int failed, int skippedCount,
                         String skipped, List<Action> actions) {
    }

    public synchronized Report sweep() {
        List<RoleSession> doctors = pool.allDoctors();
        if (doctors.isEmpty()) {
            return new Report(0, 0, 0, 0, "岗位池没有医生会话", List.of());
        }
        BizSimProperties.Journey cfg = props.getJourney();
        int budget = Math.max(1, cfg.getStaleWatchMaxPerSweep());
        long thresholdMs = Math.max(1, cfg.getStaleConsultMinutes()) * 60_000L;
        long cooldownMs = Math.max(1, cfg.getStaleWatchCooldownMinutes()) * 60_000L;
        boolean handleBacklog = cfg.isStaleHandleBacklog();
        long now = System.currentTimeMillis();
        String visitDate = LocalDate.now().toString();

        List<Action> actions = new ArrayList<>();
        int scanned = 0;
        int skipped = 0;

        for (RoleSession doctor : doctors) {
            if (actions.size() >= budget) {
                break;
            }
            if (doctor.employeeId() <= 0) {
                continue;
            }
            JsonNode oldest = findOldestStale(doctor, visitDate, thresholdMs, handleBacklog);
            if (oldest == null) {
                continue;
            }
            scanned++;
            long queueId = oldest.path("id").asLong(0);
            String key = String.valueOf(queueId);
            Long last = lastFailAt.get(key);
            if (last != null && now - last < cooldownMs) {
                skipped++;
                continue;
            }
            // 活跃接诊循环正持有该医生锁（可能正在 10-20 分钟问诊 dwell）：本轮不抢。
            if (!OpdConsultLocks.tryLock(doctor.employeeId())) {
                skipped++;
                continue;
            }
            try {
                Action action = closeOne(doctor, oldest, cfg);
                actions.add(action);
                if (action.ok() && !action.skipped()) {
                    lastFailAt.remove(key);
                } else if (!action.ok()) {
                    lastFailAt.put(key, now);
                }
            } finally {
                OpdConsultLocks.unlock(doctor.employeeId());
            }
        }

        int handled = (int) actions.stream().filter(a -> a.ok() && !a.skipped()).count();
        int failed = (int) actions.stream().filter(a -> !a.ok()).count();
        log.info("就诊超时接管：超时候选 {}，本轮强结诊 {}，失败 {}，跳过 {}",
                scanned, handled, failed, skipped);
        return new Report(scanned, handled, failed, skipped, null, actions);
    }

    /** 查该医生当天队列，返回开始就诊最早、且超过阈值仍在就诊中的一条；没有返回 null。 */
    private JsonNode findOldestStale(RoleSession doctor, String visitDate,
                                     long thresholdMs, boolean handleBacklog) {
        String path = "/queue/listPage?deptId=" + doctor.deptId()
                + "&doctorId=" + doctor.employeeId()
                + "&visitDate=" + visitDate
                + "&pageNum=1&pageSize=200&registTypes=1,2,3,4";
        CallResult r = http.get(path, doctor.token());
        if (r.bizCode() != 200) {
            return null;
        }
        JsonNode records = r.data().path("records");
        if (!records.isArray()) {
            return null;
        }
        LocalDateTime cutoff = LocalDateTime.now().minus(Duration.ofMillis(thresholdMs));
        JsonNode best = null;
        LocalDateTime bestStart = null;
        for (JsonNode n : records) {
            if (n.path("queueStatus").asInt(0) != QUEUE_SEEING) {
                continue;
            }
            String text = n.path("startTime").asText("");
            if (text.isBlank()) {
                continue;
            }
            LocalDateTime start;
            try {
                start = LocalDateTime.parse(text, DT);
            } catch (Exception e) {
                continue;
            }
            if (start.isAfter(cutoff)) {
                continue;
            }
            // 不接历史存量时，只处理本次进程启动之后才开始的就诊。
            if (!handleBacklog && start.isBefore(startedAt)) {
                continue;
            }
            if (bestStart == null || start.isBefore(bestStart)) {
                bestStart = start;
                best = n;
            }
        }
        return best;
    }

    /** 用科室画像补一份完整但不开药的门诊病历并强结诊。 */
    private Action closeOne(RoleSession doctor, JsonNode n, BizSimProperties.Journey cfg) {
        long queueId = n.path("id").asLong(0);
        long registId = n.path("registId").asLong(0);
        long patientId = n.path("patientId").asLong(0);
        String patientNo = n.path("patientNo").asText("");
        String patientName = n.path("patientName").asText("");
        long deptId = n.path("deptId").asLong(doctor.deptId());
        String deptName = n.path("deptName").asText("");
        long doctorId = n.path("doctorId").asLong(doctor.employeeId());
        String doctorName = n.path("doctorName").asText(doctor.realName());

        if (registId <= 0 || patientId <= 0) {
            return fail(queueId, registId, patientName, doctorName, null, null,
                    "队列缺挂号/患者信息，无法结诊");
        }

        int gender = n.path("gender").asInt(0);
        int age = n.path("age").asInt(30);
        DeptProfile profile = DeptProfile.of(deptName);
        DeptProfile.Visit visit = profile.visit(gender, SimRand.r());

        ObjectNode b = http.mapper().createObjectNode();
        b.put("patientId", patientId);
        b.put("patientNo", patientNo);
        b.put("patientName", patientName);
        b.put("registId", registId);
        b.put("queueId", queueId);
        b.put("deptId", deptId);
        b.put("deptName", deptName);
        b.put("doctorId", doctorId);
        b.put("doctorName", doctorName);

        // 病历正文与正常接诊同源（科室画像），九项硬性必填全覆盖。
        b.put("chiefComplaint", visit.chief());
        b.put("presentIllness", visit.present());
        b.put("allergyHistory", "否认药物及食物过敏史");
        b.put("pastHistory", profile.pastHistory(age));
        b.put("personalHistory", profile.personalHistory(age));
        b.put("familyHistory", "否认家族遗传病史");
        b.put("marriageHistory", DeptProfile.marriageHistory(age, 0, profile.childless()));
        b.put("temperature", "36.5");
        b.put("pulse", "78");
        b.put("respiration", "18");
        b.put("systolicPressure", "120");
        b.put("diastolicPressure", "78");
        b.put("generalCondition", "神志清，精神可，查体合作");
        b.put("skinMucosa", "未见黄染及出血点");
        b.put("headNeck", "双瞳等大等圆，对光反射灵敏");
        b.put("chestLung", "双肺呼吸音清，未闻及干湿啰音");
        b.put("heart", "心率齐，各瓣膜听诊区未闻及杂音");
        b.put("abdomen", "腹平软，无压痛及反跳痛");
        b.put("spineLimbs", "脊柱四肢无畸形，活动自如");
        b.put("nervousSystem", "生理反射存在，病理征未引出");
        b.put("specialistExam", "");
        b.put("auxiliaryExam", "");
        b.put("diagnosis", visit.diagnosis());
        b.put("diagnosisCode", visit.icd());
        b.put("diagnosisName", visit.diagnosis());
        b.put("treatmentPlan", profile.plan());

        b.put("operationType", 2);
        // 质控否决项命中时由仿真代表操作者确认强结诊；否决项仍由 HIS 写质控留痕。
        b.put("forceSubmit", true);
        b.put("pin", cfg.getSignPin());

        long t0 = System.currentTimeMillis();
        CallResult submit = http.post("/medicalRecord/recordSubmitDirect", doctor.token(), b.toString());
        long ms = System.currentTimeMillis() - t0;
        if (submit.bizCode() == 200) {
            return new Action(queueId, registId, patientName, doctorName, true, false,
                    submit.bizCode(), ms, "超时就诊已强结诊：" + visit.diagnosis());
        }
        String msg = submit.message() == null ? "" : submit.message();
        // 并发下已被正常循环/草稿 sweep 收口：按幂等跳过，不计失败、不进冷却。
        if (msg.contains("已结诊") || msg.contains("已就诊") || msg.contains("已提交")
                || msg.contains("重复") || msg.contains("不存在") || msg.contains("不是就诊中")) {
            return new Action(queueId, registId, patientName, doctorName, true, true,
                    submit.bizCode(), ms, "跳过：" + msg);
        }
        return fail(queueId, registId, patientName, doctorName, submit.bizCode(), ms, msg);
    }

    private Action fail(long queueId, long registId, String patientName, String doctorName,
                        Integer bizCode, Long ms, String reason) {
        return new Action(queueId, registId, patientName, doctorName, false, false,
                bizCode, ms, reason);
    }
}
