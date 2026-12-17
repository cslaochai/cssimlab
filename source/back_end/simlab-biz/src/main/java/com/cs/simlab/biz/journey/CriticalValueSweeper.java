package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 危急值闭环办理器：把 HIS 里待接收/已接收未处置的危急值捞出来，由具备危急值处置权限的
 * 临床岗位账号真实调接收、处置接口闭环。
 *
 * <p>HIS 的危急值由检验结果命中规则时生成并给开单医生发站内信；临床侧接收、记录处置措施后闭环。
 * 仿真这里只负责「人来处理」这一段：先接收（仅状态 1 调用），再写处置措施（状态 1/2 均可），
 * 每一步都走 HIS 自己的接口与事务，待办闭环由 HIS 落账。当前权限口径下检验技师与临床药师
 * 拥有全量数据范围与处置码，仿真优先用临床药师（临床侧角色），缺岗再退回检验技师。
 *
 * <p>纪律与超时催办同一套：失败单据冷却一段时间别刷屏；一轮最多处置几单，积压慢慢消化。
 */
public final class CriticalValueSweeper {

    private static final Logger log = LoggerFactory.getLogger(CriticalValueSweeper.class);

    private static final int STATUS_PENDING = 1;
    private static final int STATUS_RECEIVED = 2;

    private final BizSimProperties props;
    private final JsonHttp http;
    private final RolePool pool;

    /** 危急值ID → 上次失败尝试时间戳，用于失败冷却。 */
    private final Map<String, Long> lastAttemptAt = new HashMap<>();

    public CriticalValueSweeper(BizSimProperties props, JsonHttp http, RolePool pool) {
        this.props = props;
        this.http = http;
        this.pool = pool;
    }

    /** 一条危急值的办理结果，直接拿来写留痕环节。 */
    public record Action(String kind, String bizId, String patientName, String itemName,
                         String criticalNo, String handlerName, String path, boolean ok, boolean skipped,
                         Integer httpStatus, Integer bizCode, Long ms, String result) {
    }

    /** 一轮巡检汇总。{@code skipped} 非空表示这一轮没巡起来（缺岗位 / 拉单失败等）。 */
    public record Report(int scanned, int handled, int failed, int skippedCount,
                         String skipped, List<Action> actions) {
        public boolean moved() {
            return !actions.isEmpty();
        }
    }

    public synchronized Report sweep() {
        RoleSession handler = pickHandler();
        if (handler == null) {
            return new Report(0, 0, 0, 0, "岗位池没有可处置危急值的临床会话", List.of());
        }
        BizSimProperties.Journey cfg = props.getJourney();
        int budget = Math.max(1, cfg.getCriticalValueWatchMaxPerSweep());
        long cooldownMs = Math.max(1, cfg.getCriticalValueWatchCooldownMinutes()) * 60_000L;
        long now = System.currentTimeMillis();

        List<Action> actions = new ArrayList<>();
        int scanned = 0;
        String listError = null;

        for (int status : new int[]{STATUS_PENDING, STATUS_RECEIVED}) {
            if (actions.size() >= budget) {
                break;
            }
            ObjectNode query = http.mapper().createObjectNode();
            query.put("status", status);
            query.put("pageNum", 1);
            query.put("pageSize", 50);
            CallResult list = http.post("/medicaltech/criticalValue/listPage", handler.token(), query.toString());
            if (list.bizCode() != 200) {
                log.debug("拉取危急值列表失败（{}，status={}）：{}", handler.realName(), status, list.message());
                if (listError == null) {
                    listError = list.message();
                }
                continue;
            }
            JsonNode records = list.data().path("records");
            if (!records.isArray() || records.isEmpty()) {
                continue;
            }
            for (JsonNode cv : records) {
                if (actions.size() >= budget) {
                    break;
                }
                scanned++;
                String bizId = cv.path("id").asText("");
                if (bizId.isBlank()) {
                    continue;
                }
                Long last = lastAttemptAt.get(bizId);
                if (last != null && now - last < cooldownMs) {
                    continue;
                }
                Action action = handleOne(handler, cv, status);
                if (!action.ok()) {
                    lastAttemptAt.put(bizId, now);
                } else {
                    lastAttemptAt.remove(bizId);
                }
                actions.add(action);
            }
        }

        boolean allListFailed = actions.isEmpty() && listError != null;
        int handled = (int) actions.stream().filter(a -> a.ok() && !a.skipped()).count();
        int failed = (int) actions.stream().filter(a -> !a.ok()).count();
        int skippedCount = (int) actions.stream().filter(Action::skipped).count();
        log.info("危急值闭环巡检：待处理 {} 条，本轮办理 {} 条（成功 {}，失败 {}，跳过 {}）",
                scanned, actions.size(), handled, failed, skippedCount);
        return new Report(scanned, handled, failed, skippedCount,
                allListFailed ? "拉取危急值失败：" + listError : null, actions);
    }

    private RoleSession pickHandler() {
        RoleSession clinical = pool.one("clinical");
        if (clinical != null) {
            return clinical;
        }
        return pool.one("lab");
    }

    private Action handleOne(RoleSession handler, JsonNode cv, int currentStatus) {
        String bizId = cv.path("id").asText("");
        String criticalNo = cv.path("criticalNo").asText("");
        String patientName = cv.path("patientName").asText("");
        String itemName = cv.path("itemName").asText("");
        String resultValue = cv.path("resultValue").asText("");
        String kind = currentStatus == STATUS_PENDING ? "危急值接收处置" : "危急值处置";

        long t0 = System.nanoTime();
        Integer httpStatus = null;
        Integer bizCode = null;
        StringBuilder path = new StringBuilder();

        // 状态 1-待接收：先确认接收，接收失败则不做处置
        if (currentStatus == STATUS_PENDING) {
            ObjectNode recv = http.mapper().createObjectNode();
            recv.put("criticalValueId", bizId);
            recv.put("receiveBy", handler.realName());
            CallResult r = http.post("/medicaltech/criticalValue/receive", handler.token(), recv.toString());
            httpStatus = r.httpStatus();
            bizCode = r.bizCode();
            path.append("/medicaltech/criticalValue/receive");
            if (r.bizCode() != 200) {
                return fail(kind, bizId, patientName, itemName, criticalNo, handler.realName(),
                        path.toString(), httpStatus, bizCode, elapsedMs(t0, r), "接收失败：" + r.message());
            }
            path.append(" → ");
        }

        String measure = "已复核危急值（" + itemName
                + (resultValue.isBlank() ? "" : " " + resultValue)
                + "），电话通知主管医师，按危急值处理流程处置";
        if (measure.length() > 500) {
            measure = measure.substring(0, 500);
        }
        ObjectNode handle = http.mapper().createObjectNode();
        handle.put("criticalValueId", bizId);
        handle.put("handleMeasure", measure);
        handle.put("handleBy", handler.realName());
        CallResult h = http.post("/medicaltech/criticalValue/handle", handler.token(), handle.toString());
        path.append("/medicaltech/criticalValue/handle");
        httpStatus = h.httpStatus();
        bizCode = h.bizCode();
        if (h.bizCode() != 200) {
            return fail(kind, bizId, patientName, itemName, criticalNo, handler.realName(),
                    path.toString(), httpStatus, bizCode, elapsedMs(t0, h), "处置失败：" + h.message());
        }
        return new Action(kind, bizId, patientName, itemName, criticalNo, handler.realName(),
                path.toString(), true, false, httpStatus, bizCode, elapsedMs(t0, h),
                "已接收并闭环：" + measure);
    }

    private Action fail(String kind, String bizId, String patientName, String itemName, String criticalNo,
                        String handlerName, String path, Integer httpStatus, Integer bizCode,
                        Long ms, String result) {
        return new Action(kind, bizId, patientName, itemName, criticalNo, handlerName, path,
                false, false, httpStatus, bizCode, ms, result);
    }

    private long elapsedMs(long t0, CallResult last) {
        return last.elapsedMs() > 0 ? last.elapsedMs() : (System.nanoTime() - t0) / 1_000_000;
    }
}