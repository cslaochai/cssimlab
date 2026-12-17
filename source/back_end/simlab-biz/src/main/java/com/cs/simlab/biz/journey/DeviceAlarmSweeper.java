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
 * 设备告警处理（设备告警中心人工闭环）：把 HIS 里待处理（handledFlag=0）的物联网设备告警捞出来，
 * 由设备科岗位账号真实调 /iot/event/handle 接口确认处理/忽略，处理人与处理时间由 HIS 按登录人落账。
 *
 * <p>告警必须由人拍板：提示级（1）属作业流水，已知悉后按「忽略」闭环；警告（2）/严重（3）按「已处理」闭环，
 * 处理说明按级别写现场处置口径。冗余口径不在仿真侧造人——HIS 侧已关闭系统自动归档，没人的时候告警就挂着。
 *
 * <p>纪律与危急值/超时催办同一套：失败单据冷却一段时间别刷屏；一轮最多处理几条，积压慢慢消化。
 */
public final class DeviceAlarmSweeper {

    private static final Logger log = LoggerFactory.getLogger(DeviceAlarmSweeper.class);

    /** 与 IotEventHandleStatusEnum 对齐：1-已处理 2-已忽略 */
    private static final int FLAG_HANDLED = 1;
    private static final int FLAG_IGNORED = 2;
    private static final int LEVEL_INFO = 1;
    private static final int LEVEL_WARNING = 2;

    private final BizSimProperties props;
    private final JsonHttp http;
    private final RolePool pool;

    /** 告警ID → 上次失败尝试时间戳，用于失败冷却。 */
    private final Map<String, Long> lastAttemptAt = new HashMap<>();

    public DeviceAlarmSweeper(BizSimProperties props, JsonHttp http, RolePool pool) {
        this.props = props;
        this.http = http;
        this.pool = pool;
    }

    /** 一条告警的处理结果，直接拿来写留痕环节。 */
    public record Action(String kind, String bizId, String deviceNo, String deviceType,
                         String eventCode, String eventCodeText, String levelText, String handlerName,
                         String path, boolean ok, boolean skipped,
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
        RoleSession handler = pool.one("asset");
        if (handler == null) {
            return new Report(0, 0, 0, 0, "岗位池没有设备科（asset）会话", List.of());
        }
        BizSimProperties.Journey cfg = props.getJourney();
        int budget = Math.max(1, cfg.getDeviceAlarmWatchMaxPerSweep());
        long cooldownMs = Math.max(1, cfg.getDeviceAlarmWatchCooldownSeconds()) * 1000L;
        long now = System.currentTimeMillis();

        ObjectNode query = http.mapper().createObjectNode();
        query.put("handledFlag", 0);
        query.put("pageNum", 1);
        query.put("pageSize", 50);
        CallResult list = http.post("/iot/event/listPage", handler.token(), query.toString());
        if (list.bizCode() != 200) {
            log.debug("拉取待处理设备告警失败（{}）：{}", handler.realName(), list.message());
            return new Report(0, 0, 0, 0, "拉取设备告警失败：" + list.message(), List.of());
        }
        JsonNode records = list.data().path("records");
        List<Action> actions = new ArrayList<>();
        int scanned = 0;
        String listError = null;

        if (records.isArray()) {
            for (JsonNode ev : records) {
                if (actions.size() >= budget) {
                    break;
                }
                scanned++;
                String bizId = ev.path("id").asText("");
                if (bizId.isBlank()) {
                    continue;
                }
                Long last = lastAttemptAt.get(bizId);
                if (last != null && now - last < cooldownMs) {
                    continue;
                }
                Action action = handleOne(handler, ev);
                if (!action.ok()) {
                    lastAttemptAt.put(bizId, now);
                } else {
                    lastAttemptAt.remove(bizId);
                }
                actions.add(action);
            }
        }

        boolean allFailed = actions.isEmpty() && listError != null;
        int handled = (int) actions.stream().filter(a -> a.ok() && !a.skipped()).count();
        int failed = (int) actions.stream().filter(a -> !a.ok()).count();
        int skippedCount = (int) actions.stream().filter(Action::skipped).count();
        log.info("设备告警处理巡检：待处理 {} 条，本轮处理 {} 条（成功 {}，失败 {}，跳过 {}）",
                scanned, actions.size(), handled, failed, skippedCount);
        return new Report(scanned, handled, failed, skippedCount,
                allFailed ? listError : null, actions);
    }

    private Action handleOne(RoleSession handler, JsonNode ev) {
        String bizId = ev.path("id").asText("");
        String deviceNo = ev.path("deviceNo").asText("");
        String deviceType = ev.path("deviceType").asText("");
        String eventCode = ev.path("eventCode").asText("");
        String eventCodeText = ev.path("eventCodeText").asText(eventCode);
        int level = ev.path("level").asInt(LEVEL_WARNING);
        String levelText = ev.path("levelText").asText("");
        String kind = "设备告警处理";
        String deviceLabel = deviceNo.isBlank() ? deviceType : deviceNo;

        int flag;
        String remark;
        if (level <= LEVEL_INFO) {
            flag = FLAG_IGNORED;
            remark = "提示级流水，设备科已知悉，无需现场处置";
        } else if (level == LEVEL_WARNING) {
            flag = FLAG_HANDLED;
            remark = "设备科已核查现场（" + eventCodeText + "），告警已处理";
        } else {
            flag = FLAG_HANDLED;
            remark = "设备科已现场处置并复核（" + eventCodeText + "），告警解除";
        }
        if (remark.length() > 200) {
            remark = remark.substring(0, 200);
        }

        long t0 = System.nanoTime();
        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", bizId);
        body.put("handledFlag", flag);
        body.put("remark", remark);
        CallResult r = http.post("/iot/event/handle", handler.token(), body.toString());
        String path = "/iot/event/handle";
        if (r.bizCode() != 200) {
            return new Action(kind, bizId, deviceNo, deviceType, eventCode, eventCodeText, levelText,
                    handler.realName(), path, false, false, r.httpStatus(), r.bizCode(),
                    elapsedMs(t0, r), "处理失败：" + r.message());
        }
        return new Action(kind, bizId, deviceNo, deviceType, eventCode, eventCodeText, levelText,
                handler.realName(), path, true, false, r.httpStatus(), r.bizCode(),
                elapsedMs(t0, r), (flag == FLAG_HANDLED ? "已处理：" : "已忽略：") + remark
                        + "（" + deviceLabel + "）");
    }

    private long elapsedMs(long t0, CallResult last) {
        return last.elapsedMs() > 0 ? last.elapsedMs() : (System.nanoTime() - t0) / 1_000_000;
    }
}