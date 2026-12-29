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
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.LongAdder;

/**
 * 医疗废物闭环：科室日终登记 → 暂存间交接 → 处置公司处置。
 *
 * <p><b>为什么按「科室 × 日 × 类别」而不是每台手术一条</b>：《医疗废物管理条例》与《医疗卫生机构医疗
 * 废物管理办法》要求产生科室按日登记类别、重量、交接双方；一台手术产生的是敷料、刀片针头、切下组织
 * 混在一起的一批废物，实际是当天按类别汇总称重交接，不是逐台建单。所以这里按当日**已完成手术的申请
 * 科室**取科室清单，给每个科室补「感染性 / 损伤性 / 病理性」三类日登记，没有手术的科室不硬造。
 *
 * <p><b>岗位分工</b>：登记走手术室护士（10042，{@code asset:waste:add}），交接与处置走供应室管理员
 * （10049，{@code asset:waste:edit}）——HIS 里这两个码就是这么分的，仿真不拿管理员代做。
 *
 * <p>全部动作只走 HIS 真实接口，不直连业务库；岗位会话从岗位池取，过期前自动重登。
 */
@Component
public class WasteSimService {

    private static final Logger log = LoggerFactory.getLogger(WasteSimService.class);
    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    /** 医废类别：1-感染性 2-损伤性 3-病理性（4-药物性 5-化学性 只在有相应业务时才有，不批量造）。 */
    private static final int TYPE_INFECTIOUS = 1;
    private static final int TYPE_SHARP = 2;
    private static final int TYPE_PATHOLOGIC = 3;

    private final BizSimProperties props;
    private final JourneyService journey;
    private final JsonHttp http;

    private final LongAdder registered = new LongAdder();
    private final LongAdder handedOver = new LongAdder();
    private final LongAdder disposed = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final List<String> failures = new CopyOnWriteArrayList<>();
    private final Instant startedAt = Instant.now();
    /** 单步失败冷却：key = 步骤:科室或单据id。 */
    private final Map<String, Long> coolUntil = new ConcurrentHashMap<>();

    public WasteSimService(BizSimProperties props, JourneyService journey) {
        this.props = props;
        this.journey = journey;
        this.http = new JsonHttp(props.getBaseUrl());
    }

    // ── 岗位池 ────────────────────────────────────────────

    public boolean poolReady() {
        RolePool pool = poolOrNull();
        return pool != null && !pool.all("surgerynurse").isEmpty() && !pool.all("asset").isEmpty();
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

    // ── 一轮巡检 ────────────────────────────────────────────

    public synchronized Map<String, Object> sweep() {
        BizSimProperties.Waste cfg = props.getWaste();
        RolePool pool = poolOrNull();
        if (pool == null) {
            return status();
        }
        RoleSession nurse = pool.one("surgerynurse");
        RoleSession store = pool.one("asset");
        if (nurse != null) {
            nurse = pool.reloginOrSelf(nurse, 30);
        }
        if (store != null) {
            store = pool.reloginOrSelf(store, 30);
        }

        // 先推进老单（交接/处置），再补当日新登记：新登记的单本轮不参与交接，避免 0 分钟就流转完
        if (store != null) {
            advance(cfg, store);
        } else {
            addFailure("-", "交接处置", "岗位池缺少供应室管理员（asset）会话");
        }
        if (nurse != null) {
            registerToday(cfg, nurse);
        } else {
            addFailure("-", "医废登记", "岗位池缺少手术室护士（surgerynurse）会话");
        }
        return status();
    }

    // ── 登记：当日已完成手术的科室 × 三类医废 ──────────────────

    private void registerToday(BizSimProperties.Waste cfg, RoleSession nurse) {
        LocalDate today = LocalDate.now();
        Map<Long, String> depts = todayFinishedSurgeryDepts(cfg, nurse, today);
        if (depts.isEmpty()) {
            log.debug("医废登记：今日（{}）还没有已完成的手术，本轮不登记", today);
            return;
        }
        int budget = Math.max(0, cfg.getMaxRegisterPerRound());
        int deptBudget = Math.max(1, cfg.getMaxDeptPerRound());
        int doneDept = 0;
        for (Map.Entry<Long, String> e : depts.entrySet()) {
            if (budget <= 0 || doneDept >= deptBudget) {
                break;
            }
            Long deptId = e.getKey();
            String deptName = e.getValue();
            String coolKey = "reg:" + deptId + ":" + today;
            if (cooled(coolKey)) {
                continue;
            }
            doneDept++;
            Set<Integer> exist = registeredTypesToday(nurse, deptName, today);
            List<Integer> want = new ArrayList<>();
            if (!exist.contains(TYPE_INFECTIOUS)) {
                want.add(TYPE_INFECTIOUS);
            }
            if (!exist.contains(TYPE_SHARP)) {
                want.add(TYPE_SHARP);
            }
            // 病理性医废只有切下组织的科室才有；全院手术科室里不一定每个都送病理，按当日缺登记补一条更接近实况
            if (!exist.contains(TYPE_PATHOLOGIC)) {
                want.add(TYPE_PATHOLOGIC);
            }
            if (want.isEmpty()) {
                continue;
            }
            for (Integer type : want) {
                if (budget <= 0) {
                    break;
                }
                budget--;
                registerOne(cfg, nurse, deptId, deptName, type, today);
            }
        }
    }

    private Map<Long, String> todayFinishedSurgeryDepts(BizSimProperties.Waste cfg, RoleSession session, LocalDate day) {
        Map<Long, String> out = new LinkedHashMap<>();
        String path = "/patient/inpatient/operationApply/listPage?operationStatus=3"
                + "&plannedDateFrom=" + day.format(DAY)
                // 手术日历筛选是左闭右开（< plannedDateTo），故上界给次日，否则当天全被滤掉
                + "&plannedDateTo=" + day.plusDays(1).format(DAY)
                + "&pageNum=1&pageSize=200";
        CallResult res = http.get(path, session.token());
        if (res.bizCode() != 200) {
            addFailure(session.realName(), "查当日已完成手术", res.bizCode() + " " + res.message());
            return out;
        }
        for (JsonNode n : res.data().path("records")) {
            long deptId = n.path("applyDeptId").asLong(0);
            String deptName = n.path("applyDeptName").asText("");
            if (deptId > 0 && !deptName.isBlank()) {
                out.putIfAbsent(deptId, deptName);
            }
        }
        return out;
    }

    /** 某科室当日已登记的医废类别（按科室名精确比对，关键词查询只是收窄范围）。 */
    private Set<Integer> registeredTypesToday(RoleSession session, String deptName, LocalDate day) {
        Set<Integer> types = new LinkedHashSet<>();
        ObjectNode body = http.mapper().createObjectNode();
        body.put("keyword", deptName);
        body.put("collectDateBegin", day.format(DAY));
        body.put("collectDateEnd", day.format(DAY));
        body.put("pageNum", 1);
        body.put("pageSize", 100);
        CallResult res = http.post("/waste/waste/listPage", session.token(), body.toString());
        if (res.bizCode() != 200) {
            addFailure(session.realName(), "查当日医废", res.bizCode() + " " + res.message());
            return types;
        }
        for (JsonNode n : res.data().path("records")) {
            if (deptName.equals(n.path("deptName").asText(""))) {
                types.add(n.path("wasteType").asInt(0));
            }
        }
        return types;
    }

    private void registerOne(BizSimProperties.Waste cfg, RoleSession session, Long deptId, String deptName,
                             int type, LocalDate day) {
        double lo;
        double hi;
        if (type == TYPE_INFECTIOUS) {
            lo = cfg.getInfectiousKg()[0];
            hi = cfg.getInfectiousKg()[1];
        } else if (type == TYPE_SHARP) {
            lo = cfg.getSharpKg()[0];
            hi = cfg.getSharpKg()[1];
        } else {
            lo = cfg.getPathologicKg()[0];
            hi = cfg.getPathologicKg()[1];
        }
        // 重量按「科室+日+类别」取定值：同一科室同一天重启前后算出来的数一样，不会每次重跑都变
        BigDecimal kg = weightOf(deptId, day, type, lo, hi);

        ObjectNode body = http.mapper().createObjectNode();
        body.put("wasteType", type);
        body.put("weightKg", kg);
        body.put("deptId", deptId);
        body.put("deptName", deptName);
        body.put("collectTime", LocalDateTime.now().format(DT));
        CallResult res = http.post("/waste/waste/create", session.token(), body.toString());
        if (res.bizCode() == 200) {
            registered.increment();
            log.debug("医废登记：{} 类别 {} {} kg", deptName, type, kg);
        } else {
            addFailure(session.realName(), "医废登记 " + deptName,
                    res.bizCode() + " " + res.message());
            coolUntil.put("reg:" + deptId + ":" + day, minutesLater(cfg.getCooldownMinutes()));
        }
    }

    /** 确定性重量：科室+日期+类别做种子，落在区间内、保留两位小数。 */
    private BigDecimal weightOf(Long deptId, LocalDate day, int type, double lo, double hi) {
        long seed = deptId * 1000003L + day.toEpochDay() * 131L + type * 17L;
        double unit = (Math.abs(seed * 2654435761L) % 10000) / 10000.0;
        double kg = lo + (hi - lo) * unit;
        return BigDecimal.valueOf(kg).setScale(2, RoundingMode.HALF_UP);
    }

    // ── 推进：已登记 → 已交接 → 已处置 ─────────────────────

    private void advance(BizSimProperties.Waste cfg, RoleSession store) {
        int budget = Math.max(0, cfg.getMaxAdvancePerRound());
        LocalDateTime handoverLine = LocalDateTime.now().minusMinutes(Math.max(0, cfg.getHandoverAfterMinutes()));
        LocalDateTime disposeLine = LocalDateTime.now().minusMinutes(Math.max(0, cfg.getDisposeAfterMinutes()));

        // 已登记且暂存够久 → 交接
        List<JsonNode> pending = listByStatus(store, 1, cfg);
        int n = 0;
        for (JsonNode row : pending) {
            if (budget <= 0 || n >= budget) {
                break;
            }
            long id = row.path("id").asLong(0);
            LocalDateTime collectTime = parseDt(row.path("collectTime").asText(""));
            if (id <= 0 || collectTime == null || collectTime.isAfter(handoverLine) || cooled("hov:" + id)) {
                continue;
            }
            n++;
            ObjectNode body = http.mapper().createObjectNode();
            body.put("id", id);
            body.put("handoverName", store.realName());
            CallResult res = http.post("/waste/waste/handover", store.token(), body.toString());
            if (res.bizCode() == 200) {
                handedOver.increment();
            } else {
                addFailure(store.realName(), "医废交接 " + row.path("wasteNo").asText(""), res.bizCode() + " " + res.message());
                coolUntil.put("hov:" + id, minutesLater(cfg.getCooldownMinutes()));
            }
        }

        // 已交接且够久 → 处置
        List<JsonNode> handed = listByStatus(store, 2, cfg);
        int m = 0;
        for (JsonNode row : handed) {
            if (budget <= 0 || m >= budget) {
                break;
            }
            long id = row.path("id").asLong(0);
            LocalDateTime handoverTime = parseDt(row.path("handoverTime").asText(""));
            if (id <= 0 || handoverTime == null || handoverTime.isAfter(disposeLine) || cooled("dis:" + id)) {
                continue;
            }
            m++;
            ObjectNode body = http.mapper().createObjectNode();
            body.put("id", id);
            body.put("disposalCompany", cfg.getDisposalCompany());
            CallResult res = http.post("/waste/waste/dispose", store.token(), body.toString());
            if (res.bizCode() == 200) {
                disposed.increment();
            } else {
                addFailure(store.realName(), "医废处置 " + row.path("wasteNo").asText(""), res.bizCode() + " " + res.message());
                coolUntil.put("dis:" + id, minutesLater(cfg.getCooldownMinutes()));
            }
        }
    }

    private List<JsonNode> listByStatus(RoleSession session, int status, BizSimProperties.Waste cfg) {
        List<JsonNode> out = new ArrayList<>();
        ObjectNode body = http.mapper().createObjectNode();
        body.put("status", status);
        body.put("collectDateBegin", LocalDate.now().minusDays(3).format(DAY));
        body.put("collectDateEnd", LocalDate.now().format(DAY));
        body.put("pageNum", 1);
        body.put("pageSize", Math.max(20, cfg.getMaxAdvancePerRound() * 3));
        CallResult res = http.post("/waste/waste/listPage", session.token(), body.toString());
        if (res.bizCode() != 200) {
            addFailure(session.realName(), "查待推进医废", res.bizCode() + " " + res.message());
            return out;
        }
        for (JsonNode n : res.data().path("records")) {
            out.add(n);
        }
        out.sort(Comparator.comparing(x -> x.path("collectTime").asText("")));
        return out;
    }

    private LocalDateTime parseDt(String text) {
        if (text == null || text.length() < 19) {
            return null;
        }
        try {
            return LocalDateTime.parse(text.substring(0, 19), DT);
        } catch (Exception e) {
            return null;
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
        log.warn("医废闭环：{}", line);
    }

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", props.getWaste().isEnabled());
        m.put("registered", registered.sum());
        m.put("handedOver", handedOver.sum());
        m.put("disposed", disposed.sum());
        m.put("failed", failed.sum());
        m.put("uptimeMinutes", (System.currentTimeMillis() - startedAt.toEpochMilli()) / 60000);
        m.put("recentFailures", new ArrayList<>(failures).subList(0, Math.min(5, failures.size())));
        return m;
    }
}
