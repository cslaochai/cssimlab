package com.cs.simlab.persist;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.cs.simlab.device.state.DeviceStateStore;
import com.cs.simlab.persist.entity.SimDeviceSnapshot;
import com.cs.simlab.persist.mapper.SimDeviceSnapshotMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;

/**
 * 检查点读取实现：从 sim_device_snapshot 的 checkpoint_json 读某台设备最近一次可信检查点。
 *
 * <p>刻意不依赖设备引擎——引擎在 @PostConstruct 里发起恢复，如果实现类反过来依赖引擎
 * 就成环了。这里只碰 mapper 和 JSON，和引擎没有反向依赖。
 */
@Slf4j
@Component
public class SimCheckpointStore implements DeviceStateStore {

    /** 检查点超过这个时长就不拿来续跑：停了两小时的"配送中"续上也没意义，按初始态上线更干净。 */
    private static final long TRUST_SECONDS = 20 * 60;

    private final SimDeviceSnapshotMapper snapshotMapper;
    private final ObjectMapper mapper;

    public SimCheckpointStore(SimDeviceSnapshotMapper snapshotMapper, ObjectMapper mapper) {
        this.snapshotMapper = snapshotMapper;
        this.mapper = mapper;
    }

    @Override
    public Map<String, Object> loadCheckpoint(String deviceId) {
        try {
            SimDeviceSnapshot row = snapshotMapper.selectOne(
                    new QueryWrapper<SimDeviceSnapshot>().eq("device_id", deviceId).last("limit 1"));
            if (row == null || row.getCheckpointJson() == null || row.getCheckpointJson().isBlank()) {
                return null;
            }
            LocalDateTime at = row.getCheckpointAt() == null ? row.getUpdateTime() : row.getCheckpointAt();
            if (at == null || Duration.between(at, LocalDateTime.now()).getSeconds() > TRUST_SECONDS) {
                log.debug("{} 检查点已过期（{}），按初始态上线", deviceId, at);
                return null;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> cp = mapper.readValue(row.getCheckpointJson(), Map.class);
            return cp;
        } catch (Exception e) {
            log.warn("[simlab-persist] {} 检查点读取失败: {}", deviceId, e.getMessage());
            return null;
        }
    }
}

