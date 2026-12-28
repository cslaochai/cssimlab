package com.cs.simlab.biz.journey;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 门诊重复预约号收口：把同一患者同一就诊日堆出来的多余在途号退掉。
 *
 * <p>仿真重启/多轮铺号会把同一患者在同一天反复再约一遍（内存计数跨进程丢失），
 * 本层在启动时拉未来区间的在途号，按「患者 × 就诊日」分组，每组保留最早一张，
 * 其余走 HIS 退号接口收口。退号联动账单作废/退费、医保撤销、号源归还都由 HIS
 * 侧事务完成；被业务闸门拦下的（已接诊等）记为失败、不中断后续。急诊号不占此口径。
 */
public final class AppointCleanupService {

    private static final Logger log = LoggerFactory.getLogger(AppointCleanupService.class);

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final JsonHttp http;

    public AppointCleanupService(JsonHttp http) {
        this.http = http;
    }

    /**
     * 收口一轮未来区间的重复预约号。
     *
     * @param registrar 有退号权限的挂号岗位（收费员 10015）
     * @param daysAhead 往前覆盖几天
     * @return 看板统计：在途号数 / 分组数 / 待退数 / 成功 / 失败 / 失败明细
     */
    public Map<String, Object> cleanup(RoleSession registrar, int daysAhead) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (registrar == null) {
            out.put("error", "没有挂号岗位，跳过重复号收口");
            return out;
        }
        int days = Math.max(1, Math.min(7, daysAhead));

        List<JsonNode> actives = listActive(registrar, days);
        Map<String, List<JsonNode>> grouped = new LinkedHashMap<>();
        for (JsonNode n : actives) {
            int status = n.path("registStatus").asInt(0);
            if (status != 1 && status != 2 && status != 3) {
                continue;
            }
            if (n.path("registType").asInt(0) == 3) {
                continue;
            }
            long pid = n.path("patientId").asLong(0);
            String visit = n.path("visitDate").asText("");
            if (pid <= 0 || visit.isBlank()) {
                continue;
            }
            grouped.computeIfAbsent(pid + "|" + visit, k -> new ArrayList<>()).add(n);
        }

        List<Long> cancelIds = new ArrayList<>();
        for (Map.Entry<String, List<JsonNode>> entry : grouped.entrySet()) {
            List<JsonNode> rows = entry.getValue();
            if (rows.size() <= 1) {
                continue;
            }
            rows.sort(Comparator.comparing(n -> n.path("registTime").asText("")));
            for (int i = 1; i < rows.size(); i++) {
                cancelIds.add(rows.get(i).path("id").asLong(0));
            }
        }

        AtomicInteger ok = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        List<String> failures = new ArrayList<>();
        for (Long id : cancelIds) {
            ObjectNode a = http.mapper().createObjectNode();
            a.put("registId", id);
            a.put("reason", "重复预约号收口");
            CallResult r = http.post("/appoint/cancelRegist", registrar.token(), a.toString());
            if (r.bizCode() == 200) {
                ok.incrementAndGet();
            } else {
                failed.incrementAndGet();
                if (failures.size() < 20) {
                    failures.add(id + ": " + r.message());
                }
            }
            sleep(120);
        }
        out.put("active", actives.size());
        out.put("groups", grouped.size());
        out.put("cancel", cancelIds.size());
        out.put("ok", ok.get());
        out.put("failed", failed.get());
        out.put("failures", failures);
        log.info("重复预约号收口：在途 {} 张 / {} 组，待退 {}，成功 {}，失败 {}",
                actives.size(), grouped.size(), cancelIds.size(), ok.get(), failed.get());
        return out;
    }

    /** 拉取当天起未来区间全部在途号（看板接口一次取整段，含终态行由调用方筛）。 */
    private List<JsonNode> listActive(RoleSession reader, int days) {
        LocalDate start = LocalDate.now();
        LocalDate end = LocalDate.now().plusDays(days);
        ObjectNode q = http.mapper().createObjectNode();
        q.put("startDate", start.format(DAY));
        q.put("endDate", end.format(DAY));
        CallResult r = http.post("/appoint/boardList", reader.token(), q.toString());
        List<JsonNode> out = new ArrayList<>();
        if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            return out;
        }
        r.data().forEach(out::add);
        return out;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
