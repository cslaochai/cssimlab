package com.cs.simlab.persist;

import com.cs.simlab.device.device.DeviceRuntime;
import com.cs.simlab.device.engine.DevicePlatformEngine;
import com.cs.simlab.device.roster.DeviceRosterEntry;
import com.cs.simlab.web.SimTickScheduler;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 设备状态落库：当前态 10 秒一 UPSERT（含阶段、位置、业务单号、续跑检查点），
 * 状态曲线 1 分钟一批（sim_device_state_log），台账档案 10 分钟对一次（sim_device_profile）。
 *
 * <p>为什么不是"每个 tick 都写"：77 台设备 × 5 秒一次就是每秒 15 条 UPDATE，
 * 而看板/续跑只需要 10 秒粒度——真正的高频曲线在 TDengine，不在 MySQL 重复存。
 *
 * <p>留痕库不可用时只记 warn，设备仿真照常跑（这台库是"可观测"，不是"硬依赖"）。
 */
@Slf4j
@Component
public class DeviceSnapshotRecorder {

    private final DevicePlatformEngine devices;
    private final SimPersistService persist;
    private final ObjectMapper mapper;
    private final SimTickScheduler ticker;

    /** 设备号 → 科室：状态曲线按科室聚合用，避免每条都回查 profile。 */
    private final Map<String, String> deptOf = new ConcurrentHashMap<>();
    private volatile LocalDateTime lastLogAt = LocalDateTime.now();

    public DeviceSnapshotRecorder(DevicePlatformEngine devices,
                                  SimPersistService persist,
                                  ObjectMapper mapper,
                                  SimTickScheduler ticker) {
        this.devices = devices;
        this.persist = persist;
        this.mapper = mapper;
        this.ticker = ticker;
    }

    @PostConstruct
    public void start() {
        ticker.registerFixed("device-snapshot", 8, 10, () -> {
            try {
                recordSnapshots();
            } catch (Exception e) {
                log.warn("[simlab-persist] 设备状态落库异常: {}", e.getMessage());
            }
        });
        ticker.registerFixed("device-profile-sync", 60, 600, () -> {
            try {
                syncProfiles();
            } catch (Exception e) {
                log.warn("[simlab-persist] 设备档案同步异常: {}", e.getMessage());
            }
        });
    }

    // ------------------------------------------------------------------
    // 当前态 + 曲线
    // ------------------------------------------------------------------

    public void recordSnapshots() {
        List<DeviceRuntime> runtimes = devices.runtimes();
        if (runtimes.isEmpty()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        boolean writeLog = Duration.between(lastLogAt, now).getSeconds() >= 60;
        if (writeLog) {
            lastLogAt = now;
        }
        List<SimPersistService.StateLogRecord> logs = new ArrayList<>();
        for (DeviceRuntime d : runtimes) {
            try {
                Map<String, Object> snap = d.snapshot();
                Map<?, ?> metrics = snap.get("metrics") instanceof Map<?, ?> m ? m : Map.of();
                String metricsJson = mapper.writeValueAsString(metrics);
                String cpJson = mapper.writeValueAsString(d.checkpoint());
                String location = firstNonBlank(d.locationLabel(), str(metrics.get("location")));
                persist.upsertSnapshot(new SimPersistService.SnapshotRecord(
                        d.getId(), d.getType(), str(snap.get("state")), d.phase(), location,
                        d.businessRefNo(), str(snap.get("powerType")),
                        snap.get("battery") instanceof Number n ? n.intValue() : null,
                        metricsJson, cpJson, now));
                if (writeLog) {
                    logs.add(new SimPersistService.StateLogRecord(
                            d.getId(), d.getType(), deptOf.get(d.getId()), str(snap.get("state")),
                            d.phase(), snap.get("battery") instanceof Number n ? n.intValue() : null,
                            metricsJson, now));
                }
            } catch (Exception e) {
                log.warn("[simlab-persist] {} 状态落库失败", d.getId(), e);
            }
        }
        if (!logs.isEmpty()) {
            persist.insertStateLogs(logs);
        }
    }

    /** 停机兜底：进程退出前把当前在途状态落最后一帧，避免强杀/调试中断时丢失检查点。 */
    @PreDestroy
    public void flushOnShutdown() {
        try {
            recordSnapshots();
            log.info("[simlab-persist] 退出前检查点已落库");
        } catch (Exception e) {
            log.warn("[simlab-persist] 退出前兜底落库失败", e);
        }
    }

    // ------------------------------------------------------------------
    // 台账档案
    // ------------------------------------------------------------------

    /** 台账档案对账：HIS 台账一变，profile 表跟着更新（新增/改名/换科室都覆盖）。 */
    public void syncProfiles() {
        List<DeviceRosterEntry> roster = devices.rosterEntries();
        if (roster.isEmpty()) {
            return;
        }
        for (DeviceRosterEntry e : roster) {
            try {
                deptOf.put(e.deviceNo(), e.deptName());
                Map<String, Object> snap = null;
                DeviceRuntime d = devices.find(e.deviceNo());
                if (d != null) {
                    snap = d.snapshot();
                }
                persist.upsertProfile(new SimPersistService.ProfileRecord(
                        e.deviceNo(), e.deviceType(), e.deviceName(), e.deptName(), e.location(),
                        e.bedNo(), e.equipmentId(),
                        snap == null ? null : str(snap.get("powerType")),
                        specOf(e.deviceType()), "HIS_ROSTER"));
            } catch (Exception ex) {
                log.warn("[simlab-persist] {} 档案落库失败: {}", e.deviceNo(), ex.getMessage());
            }
        }
    }

    /** 能力/额定参数：仿真侧的物理约束，看板上要和真机参数对得上。 */
    private String specOf(String deviceType) {
        return switch (deviceType == null ? "" : deviceType) {
            case "robot" -> "{\"ratedLoadKg\":15,\"boxSlots\":4,\"speedMps\":1.0,\"elevatorWaitSec\":[10,300]}";
            case "ct" -> "{\"scanMinutes\":[8,12],\"contrast\":true}";
            case "mri" -> "{\"scanMinutes\":[15,30],\"contrast\":true}";
            case "dr" -> "{\"scanMinutes\":[2,5]}";
            case "ultrasound" -> "{\"scanMinutes\":[5,15]}";
            case "infusion" -> "{\"rateMlPerHour\":[10,120],\"volumeMl\":[50,500]}";
            case "monitor" -> "{\"vitals\":[\"HR\",\"SpO2\",\"NIBP\",\"RR\",\"TEMP\"]}";
            case "bed" -> "{\"signals\":[\"在床/离床\",\"体动\",\"心率\",\"呼吸\"]}";
            case "dialysis" -> "{\"sessionMinutes\":[240,270]}";
            case "coldchain" -> "{\"tempRangeC\":[2,8]}";
            default -> null;
        };
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }
}

