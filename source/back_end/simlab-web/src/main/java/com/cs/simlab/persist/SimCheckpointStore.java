package com.cs.simlab.persist;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.cs.simlab.device.state.DeviceStateStore;
import com.cs.simlab.persist.entity.SimDeviceSnapshot;
import com.cs.simlab.persist.mapper.SimDeviceSnapshotMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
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

    /** 检查点默认可信时长（分钟）：超过就不拿来续跑，按初始态上线。 */
    private final long trustSeconds;

    private final SimDeviceSnapshotMapper snapshotMapper;
    private final ObjectMapper mapper;

    public SimCheckpointStore(SimDeviceSnapshotMapper snapshotMapper, ObjectMapper mapper,
                              @Value("${cs-platform.checkpoint-trust-minutes:60}") long trustMinutes) {
        this.snapshotMapper = snapshotMapper;
        this.mapper = mapper;
        this.trustSeconds = Math.max(1, trustMinutes) * 60L;
    }

    @Override
    public Map<String, Object> loadCheckpoint(String deviceId) {
        try {
            SimDeviceSnapshot row = snapshotMapper.selectOne(
                    new QueryWrapper<SimDeviceSnapshot>().eq("device_id", deviceId).last("limit 1"));
            if (row == null || row.getCheckpointJson() == null || row.getCheckpointJson().isBlank()) {
                log.info("[simlab-persist] {} 无检查点，按初始态上线", deviceId);
                return null;
            }
            LocalDateTime at = row.getCheckpointAt() == null ? row.getUpdateTime() : row.getCheckpointAt();
            long ageSec = at == null ? -1 : Duration.between(at, LocalDateTime.now()).getSeconds();
            if (at == null || ageSec > trustSeconds) {
                log.info("[simlab-persist] {} 检查点过期（age={}s, trust={}s, at={}），按初始态上线",
                        deviceId, ageSec, trustSeconds, at);
                return null;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> cp = mapper.readValue(row.getCheckpointJson(), Map.class);
            log.debug("[simlab-persist] {} 命中检查点（age={}s）", deviceId, ageSec);
            return cp;
        } catch (Exception e) {
            log.warn("[simlab-persist] {} 检查点读取失败，按初始态上线", deviceId, e);
            return null;
        }
    }
}

