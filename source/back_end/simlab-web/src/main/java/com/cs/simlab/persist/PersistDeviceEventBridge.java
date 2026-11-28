package com.cs.simlab.persist;

import com.cs.simlab.device.event.DeviceEventSink;
import com.cs.simlab.persist.entity.SimRunInstance;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 设备事件 → 留痕库桥接。
 *
 * <p>设备每发一条离散事件：先落 {@code sim_device_event} 流水；能反查到在途业务实例的，
 * 再往该实例追加一条设备来源环节（带告警级别）。反查不到实例的纯设备告警，
 * {@code instance_id} 留空，不强行挂接。所有解析失败只记 warn，不阻断设备上报。
 */
@Slf4j
@Component
public class PersistDeviceEventBridge implements DeviceEventSink {

    private final SimPersistService persist;
    private final ObjectMapper mapper;

    public PersistDeviceEventBridge(SimPersistService persist, ObjectMapper mapper) {
        this.persist = persist;
        this.mapper = mapper;
    }

    @Override
    public void onDeviceEvent(String deviceId, String deviceType, String refNo, String location,
                              String code, int level, String detail, Map<String, Object> extra) {
        if (persist == null || deviceId == null) {
            return;
        }
        try {
            Long instanceId = resolveInstance(deviceType, refNo, location, deviceId);
            String extraJson = extra == null || extra.isEmpty() ? null : mapper.writeValueAsString(extra);

            persist.recordDeviceEvent(new SimPersistService.EventRecord(
                    deviceId, deviceType, instanceId, refNo, code, level, detail, extraJson,
                    LocalDateTime.now()));

            if (instanceId != null) {
                // 设备来源环节：级别 3 危急记未过，其余记通过；耗时由设备侧物理过程产生，这里不计时。
                boolean ok = level < 3;
                persist.addStep(instanceId, new SimPersistService.StepRecord(
                        code, "设备", null, null, level, level, ok, 0L, detail));
            }
        } catch (Exception e) {
            log.warn("[simlab-persist] 设备事件留痕失败 {} {}: {}", deviceId, code, e.getMessage());
        }
    }

    /**
     * 反查在途实例。终态实例不参与匹配——告警不能挂到已经结束/取消的单子上。
     */
    private Long resolveInstance(String deviceType, String refNo, String location, String deviceId) {
        try {
            if ("robot".equals(deviceType) && refNo != null && !refNo.isBlank()) {
                SimRunInstance robot = persist.findByRefNo("ROBOT", refNo);
                return robot == null || !"RUNNING".equals(robot.getStatus()) ? null : robot.getId();
            }
            if ("infusion".equals(deviceType)) {
                for (SimRunInstance inst : persist.listRunning("INFUSION")) {
                    if (matches(inst, deviceId, location)) {
                        return inst.getId();
                    }
                }
            }
            // 监护仪/床垫/腕带等对应的住院链路尚未落地，暂时只记设备事件，不挂实例。
            return null;
        } catch (Exception e) {
            log.warn("[simlab-persist] 反查在途实例失败 {}: {}", deviceId, e.getMessage());
            return null;
        }
    }

    /** 实例快照 JSON 里能找到设备编号或床位/座位标签，即视为同一在途对象。 */
    private boolean matches(SimRunInstance inst, String deviceId, String location) {
        String json = inst.getDetailJson();
        if (json == null || json.isBlank()) {
            return false;
        }
        if (deviceId != null && json.contains(deviceId)) {
            return true;
        }
        if (location == null || location.isBlank()) {
            return false;
        }
        try {
            JsonNode node = mapper.readTree(json);
            String seat = text(node, "seatNo");
            String bed = text(node, "bed");
            String infusionNo = text(node, "infusionNo");
            return location.equals(seat) || location.equals(bed) || location.equals(infusionNo);
        } catch (Exception e) {
            return json.contains(location);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isNull() ? "" : v.asText("");
    }
}
