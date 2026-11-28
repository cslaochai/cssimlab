package com.cs.simlab.persist;

import com.cs.simlab.device.engine.DevicePlatformEngine;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 设备当前态快照定时落库。
 *
 * <p>只 UPSERT 每台设备的当前态与关键指标；高频遥测曲线仍走 MQTT → HIS IoT / TDengine，
 * 这里不重复存。留痕库不可用时只记 warn，不影响设备仿真上报。
 */
@Slf4j
@Component
public class DeviceSnapshotRecorder {

    private final DevicePlatformEngine devices;
    private final SimPersistService persist;
    private final ObjectMapper mapper;

    public DeviceSnapshotRecorder(DevicePlatformEngine devices,
                                  SimPersistService persist,
                                  ObjectMapper mapper) {
        this.devices = devices;
        this.persist = persist;
        this.mapper = mapper;
    }

    @Scheduled(fixedDelayString = "30000", initialDelayString = "10000")
    public void recordSnapshots() {
        try {
            for (Map<String, Object> d : devices.snapshot()) {
                String deviceId = String.valueOf(d.get("deviceId"));
                String metricsJson = null;
                Object metrics = d.get("metrics");
                if (metrics != null) {
                    metricsJson = mapper.writeValueAsString(metrics);
                }
                Integer battery = d.get("battery") instanceof Number n ? n.intValue() : null;
                persist.upsertSnapshot(new SimPersistService.SnapshotRecord(
                        deviceId,
                        String.valueOf(d.get("deviceType")),
                        String.valueOf(d.get("state")),
                        d.get("powerType") == null ? null : String.valueOf(d.get("powerType")),
                        battery,
                        metricsJson,
                        null));
            }
        } catch (Exception e) {
            log.warn("[simlab-persist] 设备快照批量落库失败: {}", e.getMessage());
        }
    }
}
