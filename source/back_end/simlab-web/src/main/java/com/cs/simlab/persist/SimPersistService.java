package com.cs.simlab.persist;

import com.cs.simlab.common.util.SimRand;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.cs.simlab.persist.entity.SimDeviceEvent;
import com.cs.simlab.persist.entity.SimDeviceProfile;
import com.cs.simlab.persist.entity.SimDeviceSnapshot;
import com.cs.simlab.persist.entity.SimDeviceStateLog;
import com.cs.simlab.persist.entity.SimMetricDaily;
import com.cs.simlab.persist.entity.SimRunInstance;
import com.cs.simlab.persist.entity.SimRunStep;
import com.cs.simlab.persist.mapper.SimDeviceEventMapper;
import com.cs.simlab.persist.mapper.SimDeviceProfileMapper;
import com.cs.simlab.persist.mapper.SimDeviceSnapshotMapper;
import com.cs.simlab.persist.mapper.SimDeviceStateLogMapper;
import com.cs.simlab.persist.mapper.SimMetricDailyMapper;
import com.cs.simlab.persist.mapper.SimRunInstanceMapper;
import com.cs.simlab.persist.mapper.SimRunStepMapper;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 仿真留痕持久化服务。
 *
 * <p>定位：只做实例/环节/快照/日聚合的落库与查询。所有写操作都做异常兜底——
 * 留痕库不可用时只记 warn，不影响仿真主流程（内存态照常跑）。
 */
@Slf4j
@Service
public class SimPersistService {

    private final SimRunInstanceMapper instanceMapper;
    private final SimRunStepMapper stepMapper;
    private final SimDeviceSnapshotMapper snapshotMapper;
    private final SimMetricDailyMapper dailyMapper;
    private final SimDeviceEventMapper eventMapper;
    private final SimDeviceProfileMapper profileMapper;
    private final SimDeviceStateLogMapper stateLogMapper;

    /** 启动时把上次进程遗留的在途实例统一标记为中断（内存态已清空，不可能还在跑）。 */
    @PostConstruct
    public void recoverOnStartup() {
        // 门诊/输液/催办/库存等短链路 30 分钟未动即视为重启遗留；住院是跨天长流程，
        // 生命周期可达数小时，单独给长阈值，避免重启后把仍在院的仿真患者误判中断。
        recoverInterrupted(30, null);
        recoverInterrupted(72 * 60, "INPATIENT");
    }

    public SimPersistService(SimRunInstanceMapper instanceMapper,
                             SimRunStepMapper stepMapper,
                             SimDeviceSnapshotMapper snapshotMapper,
                             SimMetricDailyMapper dailyMapper,
                             SimDeviceEventMapper eventMapper,
                             SimDeviceProfileMapper profileMapper,
                             SimDeviceStateLogMapper stateLogMapper) {
        this.instanceMapper = instanceMapper;
        this.stepMapper = stepMapper;
        this.snapshotMapper = snapshotMapper;
        this.dailyMapper = dailyMapper;
        this.eventMapper = eventMapper;
        this.profileMapper = profileMapper;
        this.stateLogMapper = stateLogMapper;
    }

    // ------------------------------------------------------------------
    // 实例
    // ------------------------------------------------------------------

    /** 发起实例；幂等键命中在途实例时直接返回已有实例，避免重复申请。 */
    public Long startInstance(InstanceCreate create) {
        if (create == null || create.idempotencyKey() == null || create.idempotencyKey().isBlank()) {
            return null;
        }
        try {
            SimRunInstance existing = instanceMapper.selectOne(
                    new QueryWrapper<SimRunInstance>()
                            .eq("idempotency_key", create.idempotencyKey())
                            .eq("status", "RUNNING")
                            .last("limit 1"));
            if (existing != null) {
                return existing.getId();
            }
            return insertNewInstance(create);
        } catch (Exception e) {
            if (isDuplicateIdempotencyKey(e)) {
                log.warn("[simlab-persist] 幂等键已存在，放弃重复创建: {}", create.idempotencyKey());
            } else {
                log.warn("[simlab-persist] 实例落库失败（不影响仿真）: {}", e.getMessage());
            }
            return null;
        }
    }

    /**
     * 按业务当前状态补纳实例：在途直接复用；同一业务单已有终态留痕、但业务侧仍需继续推进时，
     * 重开原实例而不是插入第二行。
     *
     * <p>典型场景：住院单在 HIS 仍为在院，但仿真实例曾因重启超时/对账异常进入 INTERRUPTED、
     * ABORTED 等终态。幂等键是 {@code 业务类型:患者ID:住院ID}，唯一键不允许再 insert，
     * 因此补纳必须把原行恢复为 RUNNING；历史环节仍保留在 sim_run_step。
     */
    public Long adoptInstance(InstanceCreate create) {
        if (create == null || create.idempotencyKey() == null || create.idempotencyKey().isBlank()) {
            return null;
        }
        String key = create.idempotencyKey();
        try {
            SimRunInstance existing = findByIdempotencyKey(key);
            if (existing == null) {
                return insertNewInstance(create);
            }
            if ("RUNNING".equals(existing.getStatus())) {
                return existing.getId();
            }
            return reopenTerminalInstance(existing, create);
        } catch (Exception e) {
            // 多线程/多实例并发补纳时，check-then-insert 仍可能撞唯一键；回查赢家后再决定是否重开。
            if (isDuplicateIdempotencyKey(e)) {
                try {
                    SimRunInstance winner = findByIdempotencyKey(key);
                    if (winner != null) {
                        if ("RUNNING".equals(winner.getStatus())) {
                            return winner.getId();
                        }
                        return reopenTerminalInstance(winner, create);
                    }
                } catch (Exception retryEx) {
                    log.warn("[simlab-persist] 幂等冲突后回查/重开失败 {}: {}", key, retryEx.getMessage());
                    return null;
                }
            }
            log.warn("[simlab-persist] 补纳实例落库失败（不影响仿真）: {}", e.getMessage());
            return null;
        }
    }

    private Long insertNewInstance(InstanceCreate create) {
        SimRunInstance inst = new SimRunInstance();
        inst.setRunNo(genRunNo(create.bizType()));
        inst.setBizType(create.bizType());
        inst.setTitle(safe(create.title()));
        inst.setPatientId(create.patientId());
        inst.setPatientName(create.patientName());
        inst.setDeptId(create.deptId());
        inst.setDeptName(create.deptName());
        inst.setDoctorName(create.doctorName());
        inst.setRefNo(create.refNo());
        inst.setStatus("RUNNING");
        inst.setStage(safe(create.stage()));
        inst.setNextAction(safe(create.nextAction()));
        inst.setIdempotencyKey(create.idempotencyKey());
        inst.setDetailJson(create.detailJson());
        inst.setStartTime(LocalDateTime.now());
        instanceMapper.insert(inst);
        return inst.getId();
    }

    private SimRunInstance findByIdempotencyKey(String idempotencyKey) {
        return instanceMapper.selectOne(
                new QueryWrapper<SimRunInstance>()
                        .eq("idempotency_key", idempotencyKey)
                        .last("limit 1"));
    }

    private Long reopenTerminalInstance(SimRunInstance old, InstanceCreate create) {
        LocalDateTime now = LocalDateTime.now();
        LambdaUpdateWrapper<SimRunInstance> update = new LambdaUpdateWrapper<SimRunInstance>()
                .eq(SimRunInstance::getId, old.getId())
                .set(SimRunInstance::getTitle, safe(create.title()))
                .set(SimRunInstance::getPatientId, create.patientId())
                .set(SimRunInstance::getPatientName, create.patientName())
                .set(SimRunInstance::getDeptId, create.deptId())
                .set(SimRunInstance::getDeptName, create.deptName())
                .set(SimRunInstance::getDoctorName, create.doctorName())
                .set(SimRunInstance::getRefNo, create.refNo())
                .set(SimRunInstance::getStatus, "RUNNING")
                .set(SimRunInstance::getStage, safe(create.stage()))
                .set(SimRunInstance::getNextAction, safe(create.nextAction()))
                .set(SimRunInstance::getDetailJson, create.detailJson())
                .set(SimRunInstance::getFailReason, null)
                .set(SimRunInstance::getEndTime, null)
                // start_time 一起刷成重开时刻：住院是跨天长流程，重开若沿用上一次的 start_time，
                // 下一个进程启动时 recoverInterrupted 会按 start_time 把刚纳管的在院实例当僵尸清掉。
                .set(SimRunInstance::getStartTime, now)
                .set(SimRunInstance::getUpdateTime, now);
        instanceMapper.update(null, update);

        addStep(old.getId(), new StepRecord(
                "REOPEN", "SIM", null, null, null, true, 0L,
                "业务侧仍需继续推进，重新纳管并恢复在途状态"));
        return old.getId();
    }

    private boolean isDuplicateIdempotencyKey(Throwable e) {
        StringBuilder message = new StringBuilder();
        Throwable current = e;
        while (current != null) {
            if (current.getMessage() != null) {
                message.append(current.getMessage()).append('|');
            }
            current = current.getCause();
        }
        return message.toString().contains("uk_sim_instance_idem");
    }

    /** 结束实例：成功/中断/取消等终态。 */
    public void finishInstance(Long instanceId, String status, String stage,
                               String failReason, Integer totalSec, String detailJson) {
        if (instanceId == null) {
            return;
        }
        try {
            SimRunInstance inst = instanceMapper.selectById(instanceId);
            if (inst == null) {
                return;
            }
            // 终态闸门：已经结束（成功/中断/取消/重启遗留）的实例不能再被收尾覆盖，
            // 避免迟到的完成回调把已取消/异常的单改回成功。
            if (!"RUNNING".equals(inst.getStatus())) {
                log.warn("[simlab-persist] 实例 {} 已处于 {}，跳过重复收尾", instanceId, inst.getStatus());
                return;
            }
            inst.setStatus(status);
            inst.setStage(safe(stage));
            inst.setFailReason(failReason);
            inst.setTotalSec(totalSec);
            if (detailJson != null) {
                inst.setDetailJson(detailJson);
            }
            inst.setEndTime(LocalDateTime.now());
            instanceMapper.updateById(inst);
        } catch (Exception e) {
            log.warn("[simlab-persist] 实例结束更新失败: {}", e.getMessage());
        }
    }

    /** 在途进度推进：更新当前环节、下一步待办与工作快照（不改变终态）。 */
    public void updateProgress(Long instanceId, String stage, String nextAction, String detailJson) {
        if (instanceId == null) {
            return;
        }
        try {
            SimRunInstance inst = instanceMapper.selectById(instanceId);
            if (inst == null || !"RUNNING".equals(inst.getStatus())) {
                return;
            }
            inst.setStage(safe(stage));
            inst.setNextAction(nextAction == null ? inst.getNextAction() : safe(nextAction));
            if (detailJson != null) {
                inst.setDetailJson(detailJson);
            }
            instanceMapper.updateById(inst);
        } catch (Exception e) {
            log.warn("[simlab-persist] 进度更新失败: {}", e.getMessage());
        }
    }

    /** 追加单条环节/告警事件；seq 按当前已有环节数顺延。 */
    public void addStep(Long instanceId, StepRecord step) {
        if (instanceId == null || step == null) {
            return;
        }
        appendSteps(instanceId, List.of(step));
    }

    /** 追加环节事件；seq 按当前已有环节数顺延。 */
    public void appendSteps(Long instanceId, List<StepRecord> steps) {
        if (instanceId == null || steps == null || steps.isEmpty()) {
            return;
        }
        try {
            Integer maxSeq = stepMapper.selectCount(
                    new QueryWrapper<SimRunStep>().eq("instance_id", instanceId))
                    .intValue();
            int seq = maxSeq == null ? 0 : maxSeq;
            for (StepRecord s : steps) {
                SimRunStep row = new SimRunStep();
                row.setInstanceId(instanceId);
                row.setSeq(++seq);
                row.setStep(s.step());
                row.setRole(s.role());
                row.setPath(s.path());
                row.setHttpStatus(s.httpStatus());
                row.setBizCode(s.bizCode());
                row.setEventLevel(s.eventLevel());
                row.setOk(s.ok() ? 1 : 0);
                row.setMs(s.ms() == null ? 0 : s.ms());
                row.setMessage(s.message());
                stepMapper.insert(row);
            }
        } catch (Exception e) {
            log.warn("[simlab-persist] 环节落库失败: {}", e.getMessage());
        }
    }

    /**
     * 启动恢复：上次进程异常退出时仍挂在 RUNNING 的实例，按超时阈值统一置为 INTERRUPTED，
     * 避免重启后看板上一直显示在途、也避免被当成可复用的在途单。
     */
    public void recoverInterrupted(int staleMinutes) {
        recoverInterrupted(staleMinutes, null);
    }

    /**
     * 启动恢复：上次进程异常退出时仍挂在 RUNNING 的实例，按超时阈值统一置为 INTERRUPTED，
     * 避免重启后看板上一直显示在途、也避免被当成可复用的在途单。
     *
     * @param staleMinutes 超时阈值（分钟）
     * @param bizType      只回收该链路；null 表示全部链路
     */
    public void recoverInterrupted(int staleMinutes, String bizType) {
        try {
            LocalDateTime threshold = LocalDateTime.now().minusMinutes(staleMinutes);
            QueryWrapper<SimRunInstance> qw = new QueryWrapper<SimRunInstance>()
                    .eq("status", "RUNNING")
                    // 僵尸判据用「最后活跃时间」而不是 start_time：住院单在院几十天，start_time 天然很旧，
                    // 按 start_time 判会把仍在正常推进的在院实例一并清成中断。
                    .lt("update_time", threshold);
            if (bizType != null && !bizType.isBlank()) {
                qw.eq("biz_type", bizType);
            } else {
                // 住院是跨天长流程：不走 30 分钟短链路清理，只按 72 小时长阈值回收（否则每次重启都会把
                // 在院患者实例一律打成中断遗留，HIS 侧在院的人再没人推进出院——历史上就是这么攒出一批
                // 「全是今天入院、永远不出院」的存量患者）。
                qw.ne("biz_type", "INPATIENT");
            }
            List<SimRunInstance> stale = instanceMapper.selectList(qw);
            for (SimRunInstance inst : stale) {
                inst.setStatus("INTERRUPTED");
                inst.setFailReason("进程重启遗留，自动标记为中断");
                inst.setEndTime(LocalDateTime.now());
                instanceMapper.updateById(inst);
            }
            if (!stale.isEmpty()) {
                log.info("[simlab-persist] 启动恢复：{} 条在途实例标记为 INTERRUPTED（{}）",
                        stale.size(), bizType == null ? "全部链路" : bizType);
            }
        } catch (Exception e) {
            log.warn("[simlab-persist] 启动恢复失败: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 设备快照
    // ------------------------------------------------------------------

    /** 按设备号 UPSERT 当前态快照（含阶段、位置、业务单号与续跑检查点）。 */
    public void upsertSnapshot(SnapshotRecord snap) {
        try {
            SimDeviceSnapshot row = snapshotMapper.selectOne(
                    new QueryWrapper<SimDeviceSnapshot>().eq("device_id", snap.deviceId()).last("limit 1"));
            LocalDateTime now = LocalDateTime.now();
            if (row == null) {
                row = new SimDeviceSnapshot();
                row.setDeviceId(snap.deviceId());
                fillSnapshot(row, snap, now);
                snapshotMapper.insert(row);
            } else {
                fillSnapshot(row, snap, now);
                snapshotMapper.updateById(row);
            }
        } catch (Exception e) {
            log.warn("[simlab-persist] 设备快照落库失败 {}: {}", snap.deviceId(), e.getMessage());
        }
    }

    private void fillSnapshot(SimDeviceSnapshot row, SnapshotRecord snap, LocalDateTime now) {
        row.setDeviceType(snap.deviceType());
        row.setState(snap.state());
        row.setPhase(snap.phase());
        row.setLocation(snap.location());
        row.setBizRefNo(snap.bizRefNo());
        row.setPowerType(snap.powerType());
        row.setBattery(snap.battery());
        row.setMetricsJson(snap.metricsJson());
        row.setCheckpointJson(snap.checkpointJson());
        row.setCheckpointAt(snap.checkpointJson() == null ? null : now);
        row.setLastReport(snap.lastReport() == null ? now : snap.lastReport());
    }

    // ------------------------------------------------------------------
    // 设备档案
    // ------------------------------------------------------------------

    /** 台账档案 UPSERT：按设备号覆盖基础信息；首次上线时间只在第一次写。 */
    public void upsertProfile(ProfileRecord p) {
        if (p == null || p.deviceId() == null || p.deviceId().isBlank()) {
            return;
        }
        try {
            LocalDateTime now = LocalDateTime.now();
            SimDeviceProfile row = profileMapper.selectOne(
                    new QueryWrapper<SimDeviceProfile>().eq("device_id", p.deviceId()).last("limit 1"));
            if (row == null) {
                row = new SimDeviceProfile();
                row.setDeviceId(p.deviceId());
                row.setFirstOnline(now);
                row.setCreateTime(now);
            }
            row.setDeviceType(p.deviceType());
            row.setDeviceName(p.deviceName());
            row.setDeptName(p.deptName());
            row.setLocation(p.location());
            row.setBedNo(p.bedNo());
            row.setEquipmentId(p.equipmentId());
            row.setPowerType(p.powerType());
            row.setSpecJson(p.specJson());
            row.setSource(p.source() == null ? "HIS_ROSTER" : p.source());
            row.setRosterTime(now);
            row.setLastOnline(now);
            row.setUpdateTime(now);
            if (row.getId() == null) {
                profileMapper.insert(row);
            } else {
                profileMapper.updateById(row);
            }
        } catch (Exception e) {
            log.warn("[simlab-persist] 设备档案落库失败 {}: {}", p.deviceId(), e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 状态抽样曲线
    // ------------------------------------------------------------------

    /** 批量写状态抽样（每分钟一批，量级 = 设备台数）。 */
    public void insertStateLogs(List<StateLogRecord> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        try {
            for (StateLogRecord r : records) {
                SimDeviceStateLog row = new SimDeviceStateLog();
                row.setDeviceId(r.deviceId());
                row.setDeviceType(r.deviceType());
                row.setDeptName(r.deptName());
                row.setState(r.state());
                row.setPhase(r.phase());
                row.setBattery(r.battery());
                row.setMetricsJson(r.metricsJson());
                row.setLogTime(r.logTime() == null ? LocalDateTime.now() : r.logTime());
                stateLogMapper.insert(row);
            }
        } catch (Exception e) {
            log.warn("[simlab-persist] 状态抽样落库失败: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 日聚合
    // ------------------------------------------------------------------

    /** 累加当日某链路某指标；不存在则新建。 */
    public void bumpDaily(String bizType, String metricKey, long delta, String extraJson) {
        if (delta == 0) {
            return;
        }
        try {
            LocalDate today = LocalDate.now();
            SimMetricDaily row = dailyMapper.selectOne(
                    new QueryWrapper<SimMetricDaily>()
                            .eq("stat_date", today)
                            .eq("biz_type", bizType)
                            .eq("metric_key", metricKey)
                            .last("limit 1"));
            if (row == null) {
                row = new SimMetricDaily();
                row.setStatDate(today);
                row.setBizType(bizType);
                row.setMetricKey(metricKey);
                row.setMetricValue(delta);
                row.setExtraJson(extraJson);
                dailyMapper.insert(row);
            } else {
                row.setMetricValue(row.getMetricValue() + delta);
                if (extraJson != null) {
                    row.setExtraJson(extraJson);
                }
                dailyMapper.updateById(row);
            }
        } catch (Exception e) {
            log.warn("[simlab-persist] 日聚合落库失败: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 设备事件流水
    // ------------------------------------------------------------------

    /** 落一条设备事件；instanceId 可空（挂不到业务实例的纯设备告警）。 */
    public Long recordDeviceEvent(EventRecord event) {
        if (event == null || event.deviceId() == null) {
            return null;
        }
        try {
            SimDeviceEvent row = new SimDeviceEvent();
            row.setDeviceId(event.deviceId());
            row.setDeviceType(event.deviceType());
            row.setInstanceId(event.instanceId());
            row.setRefNo(event.refNo());
            row.setEventCode(event.eventCode());
            row.setEventLevel(event.eventLevel() == null ? 1 : event.eventLevel());
            row.setDetail(event.detail());
            row.setExtraJson(event.extraJson());
            row.setEventTime(event.eventTime() == null ? LocalDateTime.now() : event.eventTime());
            eventMapper.insert(row);
            return row.getId();
        } catch (Exception e) {
            log.warn("[simlab-persist] 设备事件落库失败 {}: {}", event.deviceId(), e.getMessage());
            return null;
        }
    }

    /** 某实例下挂接的设备事件（按时间升序）。 */
    public List<SimDeviceEvent> listEventsByInstance(Long instanceId) {
        if (instanceId == null) {
            return List.of();
        }
        try {
            return eventMapper.selectList(new QueryWrapper<SimDeviceEvent>()
                    .eq("instance_id", instanceId)
                    .orderByAsc("event_time"));
        } catch (Exception e) {
            log.warn("[simlab-persist] 实例事件查询失败: {}", e.getMessage());
            return List.of();
        }
    }

    /** 最近设备事件（追溯页设备流水用）。 */
    public List<SimDeviceEvent> listRecentEvents(int limit) {
        try {
            return eventMapper.selectList(new QueryWrapper<SimDeviceEvent>()
                    .orderByDesc("event_time")
                    .last("limit " + Math.max(1, Math.min(limit, 200))));
        } catch (Exception e) {
            log.warn("[simlab-persist] 设备事件查询失败: {}", e.getMessage());
            return List.of();
        }
    }

    // ------------------------------------------------------------------
    // 查询（只读追溯）
    // ------------------------------------------------------------------

    /** 某类链路最近一次实例的开始日期；给「每天只跑一次」的节拍做跨进程重启判重。 */
    public LocalDate lastInstanceDate(String bizType) {
        try {
            QueryWrapper<SimRunInstance> qw = new QueryWrapper<SimRunInstance>()
                    .eq("biz_type", bizType)
                    .orderByDesc("start_time")
                    .last("limit 1");
            SimRunInstance inst = instanceMapper.selectOne(qw);
            return inst == null || inst.getStartTime() == null ? null : inst.getStartTime().toLocalDate();
        } catch (Exception e) {
            log.warn("查询最近一次 {} 实例日期失败: {}", bizType, e.getMessage());
            return null;
        }
    }

    public List<SimRunInstance> listInstances(String bizType, String status, int limit) {
        try {
            QueryWrapper<SimRunInstance> qw = new QueryWrapper<>();
            if (bizType != null && !bizType.isBlank()) {
                qw.eq("biz_type", bizType);
            }
            if (status != null && !status.isBlank()) {
                qw.eq("status", status);
            }
            qw.orderByDesc("start_time").last("limit " + Math.max(1, Math.min(limit, 200)));
            return instanceMapper.selectList(qw);
        } catch (Exception e) {
            log.warn("[simlab-persist] 实例查询失败: {}", e.getMessage());
            return List.of();
        }
    }

    /** 按业务单号找实例（机器人配送单等：HIS 单据为正本，这里只留仿真侧引用）。 */
    public SimRunInstance findByRefNo(String bizType, String refNo) {
        if (refNo == null || refNo.isBlank()) {
            return null;
        }
        try {
            return instanceMapper.selectOne(
                    new QueryWrapper<SimRunInstance>()
                            .eq("biz_type", bizType)
                            .eq("ref_no", refNo)
                            .orderByDesc("start_time")
                            .last("limit 1"));
        } catch (Exception e) {
            log.warn("[simlab-persist] 按单号查询实例失败: {}", e.getMessage());
            return null;
        }
    }

    /** 某链路当前在途实例（设备事件回挂、分配避让都以此为准，终态实例不参与匹配）。 */
    public List<SimRunInstance> listRunning(String bizType) {
        try {
            QueryWrapper<SimRunInstance> qw = new QueryWrapper<>();
            qw.eq("status", "RUNNING");
            if (bizType != null && !bizType.isBlank()) {
                qw.eq("biz_type", bizType);
            }
            return instanceMapper.selectList(qw);
        } catch (Exception e) {
            log.warn("[simlab-persist] 在途实例查询失败: {}", e.getMessage());
            return List.of();
        }
    }

    /** 对账回写实例终态（不覆盖已结束的实例）。 */
    public void reconcileStatus(Long instanceId, String status, String stage, String reason) {
        if (instanceId == null) {
            return;
        }
        try {
            SimRunInstance inst = instanceMapper.selectById(instanceId);
            if (inst == null || !"RUNNING".equals(inst.getStatus())) {
                return;
            }
            inst.setStatus(status);
            inst.setStage(safe(stage));
            if (reason != null) {
                inst.setFailReason(reason);
            }
            inst.setEndTime(LocalDateTime.now());
            instanceMapper.updateById(inst);
        } catch (Exception e) {
            log.warn("[simlab-persist] 实例对账回写失败: {}", e.getMessage());
        }
    }

    public SimRunInstance getInstance(Long instanceId) {
        try {
            return instanceMapper.selectById(instanceId);
        } catch (Exception e) {
            log.warn("[simlab-persist] 实例详情查询失败: {}", e.getMessage());
            return null;
        }
    }

    public List<SimRunStep> listSteps(Long instanceId) {
        try {
            return stepMapper.selectList(
                    new QueryWrapper<SimRunStep>()
                            .eq("instance_id", instanceId)
                            .orderByAsc("seq"));
        } catch (Exception e) {
            log.warn("[simlab-persist] 环节查询失败: {}", e.getMessage());
            return List.of();
        }
    }

    public List<SimMetricDaily> listDaily(String bizType) {
        try {
            QueryWrapper<SimMetricDaily> qw = new QueryWrapper<>();
            if (bizType != null && !bizType.isBlank()) {
                qw.eq("biz_type", bizType);
            }
            qw.orderByDesc("stat_date").orderByAsc("biz_type").orderByAsc("metric_key");
            return dailyMapper.selectList(qw);
        } catch (Exception e) {
            log.warn("[simlab-persist] 日聚合查询失败: {}", e.getMessage());
            return List.of();
        }
    }

    // ------------------------------------------------------------------
    // 记录 DTO
    // ------------------------------------------------------------------

    public record InstanceCreate(String bizType, String title, Long patientId, String patientName,
                                 Long deptId, String deptName, String doctorName, String refNo,
                                 String stage, String nextAction, String idempotencyKey, String detailJson) {
    }

    public record StepRecord(String step, String role, String path, Integer httpStatus,
                             Integer bizCode, Integer eventLevel, boolean ok, Long ms, String message) {
        /** 普通业务环节构造器：无告警级别。 */
        public StepRecord(String step, String role, String path, Integer httpStatus,
                          Integer bizCode, boolean ok, Long ms, String message) {
            this(step, role, path, httpStatus, bizCode, null, ok, ms, message);
        }
    }

    /** 设备事件流水记录。 */
    public record EventRecord(String deviceId, String deviceType, Long instanceId, String refNo,
                              String eventCode, Integer eventLevel, String detail,
                              String extraJson, LocalDateTime eventTime) {
    }

    public record SnapshotRecord(String deviceId, String deviceType, String state, String phase,
                                 String location, String bizRefNo, String powerType, Integer battery,
                                 String metricsJson, String checkpointJson, LocalDateTime lastReport) {
    }

    /** 台账档案记录。 */
    public record ProfileRecord(String deviceId, String deviceType, String deviceName, String deptName,
                                String location, String bedNo, Long equipmentId, String powerType,
                                String specJson, String source) {
    }

    /** 状态抽样记录。 */
    public record StateLogRecord(String deviceId, String deviceType, String deptName, String state,
                                 String phase, Integer battery, String metricsJson,
                                 LocalDateTime logTime) {
    }

    // ------------------------------------------------------------------

    private String genRunNo(String bizType) {
        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        int rand = SimRand.r().nextInt(1000, 9999);
        return "SIM-" + safe(bizType) + "-" + ts + "-" + rand;
    }

    private String safe(String v) {
        return v == null ? "" : v;
    }
}
