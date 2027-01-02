package com.cs.simlab.biz.journey;

import com.cs.simlab.common.util.SimRand;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.hisread.HisReadPort;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 主数据缓存：当日号源、可用药品、检验/检查项目。
 *
 * <p>全链路造数不能写死 ID。号源每天变、药品下架、项目改价，写死的 ID 在真实库里活不过一周。
 * 这里在启动和补号时各刷一次，之后每张挂号单都从真实号源池里取——顺带把「手工填变量池」
 * 这个运维动作彻底去掉。
 */
public final class MasterDataService {

    private static final Logger log = LoggerFactory.getLogger(MasterDataService.class);

    private final BizSimProperties props;
    private final JsonHttp http;
    private final ScheduleSeeder seeder;

    /**
     * HIS 库只读端口（可空）：目录类数据（药品、检验/检查项目）直连 HIS 库一条 SQL 取全。
     *
     * <p>HIS 的 {@code selectList} 是按科室/数据范围过滤的下拉接口，拿它当「全量目录」用：
     * 一页有上限、口径由接口自己拼，而且每个目录都要走一次登录态。库直读只看表，口径写在 SQL 里。
     */
    private volatile HisReadPort hisRead;

    private volatile List<SlotInfo> slots = new ArrayList<>();
    /** 当天当班看板：排班的分配口径，号源池只是它的原料。 */
    private volatile OpdDayBoard board;
    /** 排班窗口（今日起 N 天）是否已铺过：装配后只铺一次，补号轮次不再重复查排班。 */
    private volatile boolean windowSeeded;
    /** 滚动补窗的节流时间戳：缺口判断是一条只读 SQL，一分钟看一次足够。 */
    private volatile long lastWindowTopUpAt;
    private static final long WINDOW_TOP_UP_INTERVAL_MS = 60_000L;
    private volatile Drug drug;
    /** 西药目录 / 中成药目录：开方按真实目录随机取，不再全院共用一味维生素C。 */
    private volatile List<Drug> westernCatalog;
    private volatile List<Drug> patentCatalog;
    private volatile Item labItem;
    private volatile Item inspectionItem;
    /**
     * 检验/检查项目全池（带价格）。
     *
     * <p>以前一次就诊只开一个写死的项目（血常规 + 胸部正位片），门诊次均费用被压到 66 元，
     * 三甲的实际口径是 350-450 元——差额不在挂号费，在「开几项、开哪一档」。
     * 这里把整份目录拉回来，开单时按价格带挑，常规项 + 选检项组合着开。
     */
    private volatile List<PriceItem> labPool;
    private volatile List<PriceItem> inspectionPool;

    public MasterDataService(BizSimProperties props, JsonHttp http) {
        this.props = props;
        this.http = http;
        this.seeder = new ScheduleSeeder(props, http);
    }

    /** 注入 HIS 花名册矩阵；为空时 seeder 自行退回 yml 兜底。 */
    public void setRosterDepts(List<BizSimProperties.Journey.Dept> depts) {
        seeder.setRosterDepts(depts);
    }

    /** 注入 HIS 库只读端口：药品/检验/检查目录改直读库，取不到再退回接口。 */
    public void setHisRead(HisReadPort hisRead) {
        this.hisRead = hisRead;
    }

    /**
     * 注入全院排班权限的岗位（医务调配员 10045）：补排班必须用它写，
     * 科室排班员是 data_scope=3，写别的科室会被 HIS 拒成「无权新增该科室的排班」。
     */
    public void setHospitalScheduler(RoleSession session) {
        seeder.setHospitalScheduler(session);
    }

    /** 按科室取本科室排班员：开班优先用本人岗位，跨科才退回全院排班岗。 */
    public void setDeptScheduler(java.util.function.LongFunction<RoleSession> deptScheduler) {
        seeder.setDeptScheduler(deptScheduler);
    }

    /** 读单元规则表（连续夜班上限）用的账号，一般给系统管理员。 */
    public void setRuleReader(RoleSession session) {
        seeder.setRuleReader(session);
    }

    /**
     * 刷一遍当日号源；不足低水位时补排班并重新取。多科室时按科室各自判断低水位。
     *
     * @param reader 能看全院的读取账号（前台导诊/管理员）。排班员是 data_scope=3，
     *               只能看本科室的班；用它查别的科室会 500「无权查看该科室的数据」。
     */
    public synchronized void refreshSlots(RoleSession admin, RoleSession scheduler, RoleSession outpatient,
                                          RoleSession reader) {
        RoleSession visible = reader != null ? reader : (admin != null ? admin : scheduler);
        if (scheduler == null) {
            log.warn("没有排班岗位，跳过号源刷新");
            return;
        }
        LocalDate today = LocalDate.now();
        BizSimProperties.Journey cfg = props.getJourney();
        // 每次装配只铺一次排班窗口：当天起 N 天、每科 2~4 名医生分班。
        // 不能每轮补号都铺——那会把「查已有排班」放大成几百次请求，HIS 侧也全是无谓写。
        if (!windowSeeded) {
            windowSeeded = true;
            seeder.loadRooms(visible);
            // 启动只铺近 7 天（够开诊用、启动不至于卡十几分钟），窗口剩下的日子交给滚动补窗分批补。
            seeder.ensureWindowSchedule(scheduler, outpatient, visible, today,
                    Math.min(7, Math.max(1, cfg.getScheduleDaysAhead())));
        }
        // 窗口是滚动的：启动铺一次之后，每分钟按缺口补一批（窗口尾巴空了、某科只剩 0~1 人出诊）。
        // 缺口判断是一条只读 SQL，没有缺口就零写请求，不会把 HIS 写爆。
        long nowMs = System.currentTimeMillis();
        if (nowMs - lastWindowTopUpAt > WINDOW_TOP_UP_INTERVAL_MS) {
            lastWindowTopUpAt = nowMs;
            seeder.topUpWindow(scheduler, outpatient, visible, today,
                    Math.max(1, cfg.getScheduleDaysAhead()),
                    Math.max(2, cfg.getScheduleDoctorsPerDeptMin()),
                    Math.max(1, cfg.getScheduleTopUpMaxPerRound()));
        }
        List<ScheduleSeeder.Plan> plans = seeder.plans();
        java.util.LinkedHashMap<Long, String> deptNames = new java.util.LinkedHashMap<>();
        for (ScheduleSeeder.Plan p : plans) {
            deptNames.putIfAbsent(p.deptId(), p.deptName());
        }
        if (deptNames.isEmpty()) {
            deptNames.put(cfg.getDeptId(), cfg.getDeptName());
        }
        java.util.LinkedHashMap<Long, List<SlotInfo>> byDept = new java.util.LinkedHashMap<>();
        // 排班单元按 scheduleId 去重收集：补号/补排班会重复取同一个科室，后取的覆盖先取的
        java.util.LinkedHashMap<Long, OpdDayBoard.Unit> units = new java.util.LinkedHashMap<>();
        int total = 0;
        for (Long deptId : deptNames.keySet()) {
            List<SlotInfo> got = fetchSlots(visible, deptId, deptNames.get(deptId), today, units);
            byDept.put(deptId, got);
            total += got.size();
        }
        // 低水位按科室判断：单个科室号被打光就补那个科室，不要全院重排
        List<Long> refill = new ArrayList<>();
        for (var e : byDept.entrySet()) {
            if (e.getValue().size() < cfg.getLowWaterSource()) {
                refill.add(e.getKey());
            }
        }
        if (!refill.isEmpty()) {
            log.info("当日号源低于低水位 {} 的科室 {} 个，按科室补排班", cfg.getLowWaterSource(), refill.size());
            for (Long deptId : refill) {
                seeder.ensureTodaySchedule(scheduler, outpatient, visible, today, deptId);
                List<SlotInfo> got = fetchSlots(visible, deptId, deptNames.get(deptId), today, units);
                byDept.put(deptId, got);
            }
        }
        total = byDept.values().stream().mapToInt(List::size).sum();
        if (total < cfg.getLowWaterSource() && seeder.topUpSource(scheduler, visible, today)) {
            // 排班都在，只是号被打光：加号比新开班次更贴近真实门诊（加号摊到原号段）
            for (Long deptId : deptNames.keySet()) {
                byDept.put(deptId, fetchSlots(visible, deptId, deptNames.get(deptId), today, units));
            }
            total = byDept.values().stream().mapToInt(List::size).sum();
        }
        List<SlotInfo> all = new ArrayList<>();
        byDept.values().forEach(all::addAll);
        slots = all;
        board = OpdDayBoard.of(today, new ArrayList<>(units.values()),
                cfg.getOpdFillPercent(), cfg.getOpdQuotaFloor(), cfg.getOpdQuotaCeil(),
                cfg.getHeatHardRatio());
        board.logSummary();
        log.info("号源池就绪：{} 个，覆盖科室 {} 个", total, deptNames.size());
    }

    /**
     * 压测跑到号源见底时现补：加号 + 重刷号源池。节流 20 秒，避免并发线程同时各补一轮。
     */
    public synchronized boolean growCapacity(RoleSession scheduler, RoleSession outpatient, RoleSession reader) {
        if (System.currentTimeMillis() - lastGrowAt < 20_000L) {
            return false;
        }
        lastGrowAt = System.currentTimeMillis();
        if (scheduler == null) {
            return false;
        }
        boolean grown = seeder.topUpSource(scheduler, reader, LocalDate.now());
        refreshSlots(null, scheduler, outpatient, reader);
        return grown;
    }

    private volatile long lastGrowAt;

    /**
     * 不受 20 秒节流限制的补能：边角用例一轮要挂好几次号，号池见底必须立刻补，
     * 否则「测出来的失败」其实是号源打光，不是被测行为。
     */
    public synchronized boolean growCapacityNow(RoleSession scheduler, RoleSession outpatient, RoleSession reader) {
        return growCapacityNow(scheduler, outpatient, reader, null);
    }

    /**
     * 补能（可指定科室）。
     *
     * <p>指定了 focusDeptId 就只认这个科室：调用方（如输液单链路）已经按本科室班次余量加过号，
     * 走到这里说明本科室班次都顶到诊次上限，唯一的解是给本科室再加开一个诊次（{@link ScheduleSeeder#topUpShift}）。
     * 这时**不能再走全院加号**——全院加号会把号加到别的科室有余量的班次上、返回「补到了」，
     * 本科室照样一个号没有，现象是「补号后仍为空」，把号满误报成缺陷（实测 19580005 就这么挂不上）。
     *
     * @param focusDeptId 需要补号的科室；null 时保持全院口径的旧行为（只加号）
     */
    public synchronized boolean growCapacityNow(RoleSession scheduler, RoleSession outpatient, RoleSession reader,
                                                Long focusDeptId) {
        if (scheduler == null) {
            return false;
        }
        boolean grown = focusDeptId == null
                ? seeder.topUpSource(scheduler, reader, LocalDate.now())
                : seeder.topUpShift(scheduler, outpatient, reader, LocalDate.now(), focusDeptId);
        refreshSlots(null, scheduler, outpatient, reader);
        return grown;
    }

    /**
     * 取一个科室当天已发布的排班与号段。
     *
     * <p>除了给号源池用的 {@link SlotInfo}，同时把「排班单元」（科室 × 医生 × 班次 + 号源总数/已用）
     * 收进 {@code units}——看板要按班次算配额，只知道「还剩几个号」是不够的：
     * 一个班次已经挂了 18 个、还剩 2 个空号，和「一个人都没挂」是两回事。
     */
    private List<SlotInfo> fetchSlots(RoleSession admin, long deptId, String deptNameHint, LocalDate date,
                                      java.util.Map<Long, OpdDayBoard.Unit> units) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("deptId", deptId);
        q.put("visitDate", date.toString());
        CallResult list = http.post("/schedule/selectList", admin.token(), q.toString());
        List<SlotInfo> out = new ArrayList<>();
        if (list.bizCode() != 200) {
            log.warn("取排班下拉失败：{} {}", list.bizCode(), list.message());
            return out;
        }
        for (JsonNode n : list.data()) {
            long scheduleId = n.path("id").asLong();
            int available = n.path("availableSource").asInt(0);
            long doctorId = n.path("doctorId").asLong();
            String doctorName = n.path("doctorName").asText("");
            long dDeptId = n.path("deptId").asLong(deptId);
            String deptName = n.path("deptName").asText(deptNameHint);
            String shiftStart = n.path("startTime").asText("");
            String shiftEnd = n.path("endTime").asText("");
            if (scheduleId <= 0) {
                continue;
            }
            List<OpdDayBoard.Segment> segs = new ArrayList<>();
            boolean added = false;
            CallResult slotR = http.get("/schedule/slotList?scheduleId=" + scheduleId, admin.token());
            if (slotR.bizCode() == 200) {
                for (JsonNode s : slotR.data()) {
                    int left = s.path("availableSource").asInt(0);
                    String segStart = s.path("startTime").asText("");
                    segs.add(new OpdDayBoard.Segment(s.path("id").asLong(), segStart,
                            s.path("totalSource").asInt(0), s.path("usedSource").asInt(0)));
                    if (left <= 0) {
                        continue;
                    }
                    out.add(new SlotInfo(scheduleId, s.path("id").asLong(), segStart,
                            dDeptId, deptName, doctorId, doctorName));
                    added = true;
                }
            }
            // 看板按排班收，不看还剩几个号：剩 0 个的班次也要在册，否则「今天这个人没上班」和
            // 「已经挂满了」在看板上分不出来
            if (units != null) {
                units.put(scheduleId, new OpdDayBoard.Unit(scheduleId, dDeptId, deptName, doctorId, doctorName,
                        shiftStart, shiftEnd, available, 0, segs, n.path("roomName").asText("")));
            }
            if (available > 0 && !added) {
                // 号段还没生成：只带排班号也能挂号，后端按排班放号
                out.add(new SlotInfo(scheduleId, 0, "", dDeptId, deptName, doctorId, doctorName));
            }
        }
        return out;
    }

    private final java.util.concurrent.atomic.AtomicInteger slotCursor = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * 挂号取号段。
     *
     * <p>口径已经改到「今天谁出诊、每个班次该挂多少」上（见 {@link OpdDayBoard}）：
     * 缺口大的班次先给、正在开诊的班次优先、收班的班次也能补录迟到患者。
     * 原来的「随机挑一个离现在两小时内的号段」只作为看板为空（排班查询失败）时的兜底。
     */
    public SlotInfo nextSlot() {
        return nextSlot(java.util.Set.of());
    }

    /** 带头号的排除集取号段：约满的号段记下来，别反复撞同一个。 */
    public SlotInfo nextSlot(java.util.Set<Long> excludedSlotIds) {
        return nextSlot(null, excludedSlotIds, 0);
    }

    /**
     * 复诊取号段：按患者性别过滤科室（男患者不进妇科/产科），
     * 性别未定时传 0 走不限口径。新患者不用这个口径——人的性别本来就是按号源科室造的。
     */
    public SlotInfo nextSlot(int gender) {
        return nextSlot(null, java.util.Set.of(), gender);
    }

    /** 带排除集与性别口径的取号段。 */
    public SlotInfo nextSlot(Long deptId, java.util.Set<Long> excludedSlotIds, int gender) {
        OpdDayBoard b = board;
        if (b != null) {
            SlotInfo s = b.pick(deptId, excludedSlotIds, gender);
            if (s != null) {
                return s;
            }
            // 看板里还有号但这一步挑不到（全在同一批被排除的号段上）：交给兜底，不要直接判没号
        }
        return pick(deptId, excludedSlotIds);
    }

    /**
     * 限定科室的取号段：患者在本科室排到一半号段约满，换号段不能换科室。
     *
     * <p>跨科室换号等于让这个人改看别的科——三岁孩子先挂小儿内科、约满了落到老年病科，
     * 就是这么来的。真实门诊里号满了去找别的科加号是另一件事（要重新挂号），
     * 这里宁可让他等补号，也不把人和科室拆开。
     */
    public SlotInfo nextSlot(long deptId, java.util.Set<Long> excludedSlotIds) {
        OpdDayBoard b = board;
        if (b != null) {
            SlotInfo s = b.pick(deptId, excludedSlotIds);
            if (s != null) {
                return s;
            }
        }
        return pick(deptId, excludedSlotIds);
    }

    /** 挂号成功：把这一次记到看板的班次/号段上，下一次分配就知道这里已经有人了。 */
    public void commitSlot(SlotInfo slot) {
        OpdDayBoard b = board;
        if (b != null) {
            b.commit(slot);
        }
    }

    /** 这次挂号的来源：窗口 / 自助机 / 网上 / 预约（预约看板的数据口径靠它）。 */
    public int registSource(SlotInfo slot) {
        OpdDayBoard b = board;
        return b == null ? 1 : b.registSource(slot);
    }

    /** 当天门诊的目标号量：并发按它配，不再写死 42 个线程跑不满号源。 */
    public int boardQuota() {
        OpdDayBoard b = board;
        return b == null ? 0 : b.quotaTotal();
    }

    /** 当班看板快照（观察台用）。 */
    public java.util.Map<String, Object> boardStats() {
        OpdDayBoard b = board;
        return b == null ? java.util.Map.of() : b.stats();
    }

    /** 科室 → 当天班次数（开诊就绪清单用）。 */
    public java.util.Map<Long, Integer> deptUnitCounts() {
        OpdDayBoard b = board;
        return b == null ? java.util.Map.of() : b.deptUnitCounts();
    }

    /** 科室 → 排了诊室的班次数。 */
    public java.util.Map<Long, Integer> deptRoomCounts() {
        OpdDayBoard b = board;
        return b == null ? java.util.Map.of() : b.deptRoomCounts();
    }

    /**
     * 只对「今天真能签到」的科室放号。
     *
     * <p>分诊护士排班没排到人的科室，挂号会挂成、签到会卡死；宁可今天这个科不接诊。
     */
    public int restrictDepts(java.util.Collection<Long> deptIds) {
        OpdDayBoard b = board;
        return b == null ? 0 : b.retainDepts(deptIds);
    }

    private SlotInfo pick(Long deptId, java.util.Set<Long> excludedSlotIds) {
        List<SlotInfo> list = slots;
        if (list.isEmpty()) {
            return null;
        }
        LocalTime now = LocalTime.now();
        // 两小时内开诊的号段都可能被现在的患者挂到，随机挑一个：
        // 按「最接近」取会让全院患者永远挂同一个科室的同一个号段，科室分布是假的。
        List<SlotInfo> near = new ArrayList<>();
        for (SlotInfo s : list) {
            if (deptId != null && s.deptId() != deptId) {
                continue;
            }
            if (s.slotId() > 0 && excludedSlotIds.contains(s.slotId())) {
                continue;
            }
            if (s.slotTime().isBlank()) {
                continue;
            }
            LocalTime at;
            try {
                String t = s.slotTime().length() > 5 ? s.slotTime().substring(0, 5) : s.slotTime();
                at = LocalTime.parse(t);
            } catch (Exception e) {
                continue;
            }
            long gap = Math.abs(java.time.Duration.between(now, at).toMinutes());
            if (gap <= 120) {
                near.add(s);
            }
        }
        if (!near.isEmpty()) {
            return near.get(SimRand.r().nextInt(near.size()));
        }
        if (deptId != null) {
            // 本科室没有两小时内开诊的号段：在本科室范围内轮转，仍然不跨科
            List<SlotInfo> own = new ArrayList<>();
            for (SlotInfo s : list) {
                if (s.deptId() == deptId && !(s.slotId() > 0 && excludedSlotIds.contains(s.slotId()))) {
                    own.add(s);
                }
            }
            if (own.isEmpty()) {
                return null;
            }
            return own.get(SimRand.r().nextInt(own.size()));
        }
        int i = Math.floorMod(slotCursor.getAndIncrement(), list.size());
        return list.get(i);
    }

    public int slotCount() {
        return slots.size();
    }

    /**
     * 后端回「该时段号源已约满」时把该号段从本地池里摘掉。
     *
     * <p>池子是启动时整批抓的快照，号段的 available_source 在 HIS 侧只减不加；并发 40+ 个患者在
     * 同一分钟里抢同一批号段，快照里的「还剩 10 个」很快就成了假数。不摘掉满号段的话，
     * 下一个患者第一步还是会先撞它，一条动线连撞 5 次全是「约满」，看着像「没有可用号源」，
     * 实际号池里还有一百多个空号。摘掉后低水位刷新/补号会把新号段再灌进来。
     */
    public synchronized void markSlotFull(long slotId) {
        if (slotId <= 0) {
            return;
        }
        // 不原地 removeIf：别的线程正拿着 slots 的旧引用在迭代，换新列表避免并发修改
        List<SlotInfo> keep = new ArrayList<>();
        for (SlotInfo s : slots) {
            if (s.slotId() != slotId) {
                keep.add(s);
            }
        }
        slots = keep;
    }

    /** 约满时连排班一起带上：看板要把这个号段摘掉，否则下一个患者还会被分到同一个人身上。 */
    public synchronized void markSlotFull(SlotInfo slot) {
        if (slot == null) {
            return;
        }
        OpdDayBoard b = board;
        if (b != null) {
            b.markFull(slot);
        }
        markSlotFull(slot.slotId());
    }

    /**
     * 指定科室的可用号段：门诊输液这类「固定归口科室」的治疗单必须挂在本科室就诊上，
     * 否则护士开单会被 HIS 的科室数据范围拒（10014 是 data_scope=3）。
     */
    public SlotInfo nextSlotForDept(long deptId) {
        OpdDayBoard b = board;
        if (b != null) {
            SlotInfo s = b.pickForDept(deptId);
            if (s != null) {
                return s;
            }
        }
        List<SlotInfo> match = new ArrayList<>();
        for (SlotInfo s : slots) {
            if (s.deptId() == deptId) {
                match.add(s);
            }
        }
        if (match.isEmpty()) {
            return null;
        }
        LocalTime now = LocalTime.now();
        List<SlotInfo> near = new ArrayList<>();
        for (SlotInfo s : match) {
            if (s.slotTime().isBlank()) {
                continue;
            }
            try {
                String t = s.slotTime().length() > 5 ? s.slotTime().substring(0, 5) : s.slotTime();
                LocalTime at = LocalTime.parse(t);
                if (Math.abs(java.time.Duration.between(now, at).toMinutes()) <= 120) {
                    near.add(s);
                }
            } catch (Exception ignored) {
                // 号段时间脏了不影响挂号，退回轮转取
            }
        }
        List<SlotInfo> use = near.isEmpty() ? match : near;
        return use.get(SimRand.r().nextInt(use.size()));
    }

    public Drug drug(RoleSession admin) {
        if (drug != null) {
            return drug;
        }
        BizSimProperties.Journey cfg = props.getJourney();
        long wantId = cfg.getDrugId() == null ? 0 : cfg.getDrugId();
        // 读走库：西药目录一条 SQL 取全，按配置 id 命中；库不可用再退回 selectList 接口
        HisReadPort port = hisRead;
        if (port != null) {
            List<Drug> fromDb = catalogOf(port.drugs(1), wantId);
            if (!fromDb.isEmpty()) {
                drug = fromDb.get(0);
                return drug;
            }
        }
        CallResult r = http.get("/system/drug/selectList?drugType=1", admin == null ? null : admin.token());
        if (r.bizCode() == 200 && r.data() != null && r.data().isArray() && r.data().size() > 0) {
            JsonNode hit = null;
            for (JsonNode n : r.data()) {
                if (wantId > 0 && n.path("id").asLong() == wantId) {
                    hit = n;
                    break;
                }
            }
            if (hit == null) {
                hit = r.data().get(0);
            }
            String unit = hit.path("unit").asText("盒");
            drug = new Drug(hit.path("id").asLong(), hit.path("drugCode").asText(""), hit.path("drugName").asText(""),
                    hit.path("specification").asText(""), unit, unit, hit.path("specialFlag").asInt(0));
        } else if (wantId > 0) {
            // 目录拉取失败的兜底：名称留配置值，规格/单位空着，避免拿空名去库存里对批次。
            String name = cfg.getDrugName() == null ? "" : cfg.getDrugName();
            drug = new Drug(wantId, "", name, "", "盒", "盒", 0);
        }
        return drug;
    }

    /** 西药目录（drugType=1），拉取失败只缓存空表由调用方退回 {@link #drug}。 */
    public List<Drug> westernCatalog(RoleSession admin) {
        List<Drug> cached = westernCatalog;
        if (cached != null) {
            return cached;
        }
        List<Drug> loaded = loadCatalog(admin, 1);
        if (!loaded.isEmpty()) {
            westernCatalog = loaded;
        }
        return loaded;
    }

    /** 中成药目录（drugType=2）。 */
    public List<Drug> patentCatalog(RoleSession admin) {
        List<Drug> cached = patentCatalog;
        if (cached != null) {
            return cached;
        }
        List<Drug> loaded = loadCatalog(admin, 2);
        if (!loaded.isEmpty()) {
            patentCatalog = loaded;
        }
        return loaded;
    }

    private List<Drug> loadCatalog(RoleSession admin, int drugType) {
        // 读走库：drugType 1 西药 / 2 中成药，一条 SQL 取全量目录
        HisReadPort port = hisRead;
        if (port != null) {
            List<Drug> fromDb = catalogOf(port.drugs(drugType), 0);
            if (!fromDb.isEmpty()) {
                log.info("药品目录就绪（库直读）：drugType={}，{} 味", drugType, fromDb.size());
                return fromDb;
            }
        }
        CallResult r = http.get("/system/drug/selectList?drugType=" + drugType, admin == null ? null : admin.token());
        List<Drug> out = new ArrayList<>();
        if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            log.warn("药品目录(drugType={})拉取失败：{} {}", drugType, r.bizCode(), r.message());
            return out;
        }
        for (JsonNode n : r.data()) {
            long id = n.path("id").asLong();
            String name = n.path("drugName").asText("");
            if (id <= 0 || name.isBlank()) {
                continue;
            }
            String unit = n.path("unit").asText("盒");
            out.add(new Drug(id, n.path("drugCode").asText(""), name,
                    n.path("specification").asText(""), unit, unit, n.path("specialFlag").asInt(0)));
        }
        log.info("药品目录就绪：drugType={}，{} 味", drugType, out.size());
        return out;
    }

    /** 库里的药品行 → 业务用的 {@link Drug}；wantId > 0 时把它排到第一位（配置指定的那味药）。 */
    private List<Drug> catalogOf(List<HisReadPort.DrugRow> rows, long wantId) {
        List<Drug> out = new ArrayList<>(rows.size());
        Drug wanted = null;
        for (HisReadPort.DrugRow r : rows) {
            Drug d = new Drug(r.id(), r.code(), r.name(), r.spec(), r.unit(), r.unit(), r.specialFlag());
            if (wantId > 0 && r.id() == wantId) {
                wanted = d;
            }
            out.add(d);
        }
        if (wanted != null) {
            out.remove(wanted);
            out.add(0, wanted);
        }
        return out;
    }

    /** 检验项目全池（首次调用拉取，之后复用；接口失败返回空表，调用方退回单项目兜底）。 */
    public List<PriceItem> labPool(RoleSession admin) {
        List<PriceItem> pool = labPool;
        if (pool != null && !pool.isEmpty()) {
            return pool;
        }
        pool = loadItemPool("/system/medical-item/laboratory/selectList", admin, true);
        if (!pool.isEmpty()) {
            labPool = pool;
            log.info("检验项目池就绪：{} 项，单价 {}-{} 元", pool.size(),
                    pool.get(0).price(), pool.get(pool.size() - 1).price());
        }
        return pool;
    }

    /** 检查项目全池（同上）。 */
    public List<PriceItem> inspectionPool(RoleSession admin) {
        List<PriceItem> pool = inspectionPool;
        if (pool != null && !pool.isEmpty()) {
            return pool;
        }
        pool = loadItemPool("/system/medical-item/inspection/selectList", admin, false);
        if (!pool.isEmpty()) {
            inspectionPool = pool;
            log.info("检查项目池就绪：{} 项", pool.size());
        }
        return pool;
    }

    private List<PriceItem> loadItemPool(String path, RoleSession admin, boolean laboratory) {
        // 读走库：检验/检查目录各一条 SQL 取全（按价格排序），接口只做兜底
        HisReadPort port = hisRead;
        if (port != null) {
            List<HisReadPort.ItemRow> rows = laboratory ? port.laboratoryItems() : port.inspectionItems();
            if (!rows.isEmpty()) {
                List<PriceItem> fromDb = new ArrayList<>(rows.size());
                for (HisReadPort.ItemRow r : rows) {
                    fromDb.add(new PriceItem(r.id(), r.name(), r.code(), r.price()));
                }
                fromDb.sort(java.util.Comparator.comparing(PriceItem::price));
                return fromDb;
            }
        }
        CallResult r = http.get(path, admin == null ? null : admin.token());
        List<PriceItem> out = new ArrayList<>();
        if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            log.warn("项目目录拉取失败 {}：{} {}", path, r.bizCode(), r.message());
            return out;
        }
        for (JsonNode n : r.data()) {
            long id = n.path("id").asLong();
            String name = n.path("itemName").asText("");
            if (id <= 0 || name.isBlank()) {
                continue;
            }
            BigDecimal price = n.path("price").decimalValue();
            out.add(new PriceItem(id, name, n.path("itemCode").asText(""), price));
        }
        out.sort(java.util.Comparator.comparing(PriceItem::price));
        return out;
    }

    public Item labItem(RoleSession admin) {
        if (labItem != null) {
            return labItem;
        }
        BizSimProperties.Journey cfg = props.getJourney();
        long wantId = cfg.getLaboratoryItemId() == null ? 0 : cfg.getLaboratoryItemId();
        // 复用已经拉到的项目池（库直读），不再为「只取一个 id」多问一次接口
        long id = pickItemId(labPool(admin), wantId);
        if (id > 0) {
            labItem = new Item(id);
        }
        return labItem;
    }

    public Item inspectionItem(RoleSession admin) {
        if (inspectionItem != null) {
            return inspectionItem;
        }
        BizSimProperties.Journey cfg = props.getJourney();
        long wantId = cfg.getInspectionItemId() == null ? 0 : cfg.getInspectionItemId();
        long id = pickItemId(inspectionPool(admin), wantId);
        if (id > 0) {
            inspectionItem = new Item(id);
        }
        return inspectionItem;
    }

    /** 目录里按配置 id 匹配；没配 id 或没匹配上时取价格最低的一项（池已按价格排序）。 */
    private long pickItemId(List<PriceItem> pool, long wantId) {
        if (wantId > 0) {
            for (PriceItem p : pool) {
                if (p.id() == wantId) {
                    return wantId;
                }
            }
            return wantId;
        }
        return pool.isEmpty() ? 0 : pool.get(0).id();
    }

    /**
     * 药房目录里的一味药。
     *
     * <p>{@code specialFlag} 是 HIS 药品主数据的特殊管理分类：1 麻醉、2 一类精神、3 二类精神、
     * 4 毒性。门诊随机处方必须绕开这几档——麻精处方要走专用处方、双人复核和限量校验，
     * 混进普通随机方只会让发药端报「含麻精药品但未填写临床诊断」把整条动线卡死。
     */
    public record Drug(long id, String code, String name, String specification, String unit, String dispenseUnit,
                       int specialFlag) {

        public boolean controlled() {
            return specialFlag > 0;
        }
    }

    /** 检验/检查项目（只需要 id）。 */
    public record Item(long id) {
    }

    /** 目录项目带价格：开单时按价格带挑档，才能开出三甲的真实次均。 */
    public record PriceItem(long id, String name, String code, BigDecimal price) {
    }
}
