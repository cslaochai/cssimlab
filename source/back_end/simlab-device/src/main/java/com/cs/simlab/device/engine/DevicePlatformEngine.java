package com.cs.simlab.device.engine;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.cs.simlab.device.event.DeviceEventSink;
import com.cs.simlab.device.device.AirDisinfector;
import com.cs.simlab.device.device.AssetBeacon;
import com.cs.simlab.device.device.BabyTag;
import com.cs.simlab.device.device.BedOccupancyProvider;
import com.cs.simlab.device.device.BedSensor;
import com.cs.simlab.device.device.ColdChainDevice;
import com.cs.simlab.device.device.DeliveryRobot;
import com.cs.simlab.device.device.DefibrillatorDevice;
import com.cs.simlab.device.device.DeviceRuntime;
import com.cs.simlab.device.device.DialysisMachine;
import com.cs.simlab.device.device.EnvironmentSensor;
import com.cs.simlab.device.device.GasTerminal;
import com.cs.simlab.device.device.ImagingScanner;
import com.cs.simlab.device.device.IncubatorDevice;
import com.cs.simlab.device.device.InfusionDevice;
import com.cs.simlab.device.device.PatientMonitor;
import com.cs.simlab.device.device.PowerCabinetDevice;
import com.cs.simlab.device.device.RespiratorDevice;
import com.cs.simlab.device.device.SmartCabinet;
import com.cs.simlab.device.device.SterilizerDevice;
import com.cs.simlab.device.device.WaterSystemDevice;
import com.cs.simlab.device.roster.DeviceRosterEntry;
import com.cs.simlab.device.roster.DeviceRosterProvider;
import com.cs.simlab.device.state.DeviceStateStore;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 设备池：按配置创建三类设备，各自独立连接、独立采样周期、独立故障概率。
 * 每台设备的初始上报时刻随机错开，避免"所有设备同一秒刷屏"这种不真实的表现。
 */
@Component
public class DevicePlatformEngine {

    private static final Logger log = LoggerFactory.getLogger(DevicePlatformEngine.class);

    private static final String[] COLD_AREAS = {"药房", "药库", "预防保健科", "检验科", "血库", "静配中心"};
    private static final String[] COLD_CABINETS = {"冷藏柜1号", "冷藏柜2号", "阴凉柜1号", "疫苗柜", "标本冷藏柜", "备用药冰箱"};
    private static final String[] ICU_BEDS = {"ICU-1床", "ICU-2床", "ICU-3床", "ICU-4床", "ICU-5床",
            "ICU-6床", "ICU-7床", "ICU-8床", "ICU-9床", "ICU-10床"};
    private static final String[] ASSET_NAMES = {"输液泵", "注射泵", "营养泵", "多参数监护仪",
            "振动排痰机", "心电图机", "除颤监护仪", "便携式彩超", "转运呼吸机", "纤维支气管镜", "床旁超声", "亚低温治疗仪"};
    private static final String[] ASSET_AREAS = {"住院楼3F-消化内科病区", "住院楼3F-消化内科病区", "住院楼3F-消化内科病区",
            "住院楼3F-消化内科病区", "住院楼4F-呼吸内科病区", "住院楼5F-心内科", "急诊楼1F-抢救室",
            "急诊楼1F-抢救室", "急诊楼1F-抢救室", "住院楼6F-ICU", "住院楼6F-ICU", "住院楼6F-ICU"};

    private static final String[][] ROOMS = {
            {"手术室1间", "手术室"}, {"手术室2间", "手术室"}, {"ICU-1区", "ICU"},
            {"产房1间", "产房"}, {"导管室", "手术室"}, {"日间手术室", "手术室"}};
    private static final String[] GAS_FLOORS = {"3F", "3F", "4F", "5F", "6F", "2F"};
    private static final String[] CABINET_DEPTS = {"麻醉科", "ICU", "肿瘤科"};
    private static final String[] CABINET_NAMES = {"毒麻药品柜", "备用药柜", "化疗药柜"};

    private final DevicePlatformProperties props;
    private final ObjectProvider<DeviceRosterProvider> rosterProvider;
    private final ObjectProvider<BedOccupancyProvider> bedOccupancyProvider;
    private final ObjectProvider<DeviceEventSink> eventSinkProvider;
    private final ObjectProvider<DeviceStateStore> stateStoreProvider;
    /** 启动解析到的留痕回调；未装配时为 null，设备事件只走 MQTT。 */
    private DeviceEventSink eventSink;
    private final List<DeviceRuntime> devices = new CopyOnWriteArrayList<>();
    /** 本轮台账档案（设备基础信息落 profile 表用）；兜底造数时为空。 */
    private volatile List<DeviceRosterEntry> rosterEntries = List.of();
    /** 由 HIS 台账建起来的设备编号；反向对账只对这些负责，兜底造出来的设备不在此列。 */
    private final Set<String> rosterManaged = ConcurrentHashMap.newKeySet();
    private final AtomicLong startedAt = new AtomicLong();

    private ScheduledExecutorService scheduler;

    /** 开局参数（设定点、初始余量、错峰偏移）的随机流；种子固定时整体可复现。 */
    private final Random rnd;

    public DevicePlatformEngine(DevicePlatformProperties props,
                                ObjectProvider<DeviceRosterProvider> rosterProvider,
                                ObjectProvider<BedOccupancyProvider> bedOccupancyProvider,
                                ObjectProvider<DeviceEventSink> eventSinkProvider,
                                ObjectProvider<DeviceStateStore> stateStoreProvider) {
        this.props = props;
        this.rosterProvider = rosterProvider;
        this.bedOccupancyProvider = bedOccupancyProvider;
        this.eventSinkProvider = eventSinkProvider;
        this.stateStoreProvider = stateStoreProvider;
        this.rnd = new Random(props.getSeed() == 0 ? System.nanoTime() : props.getSeed());
    }

    @PostConstruct
    public void start() {
        if (!"producer".equalsIgnoreCase(props.getRole())) {
            log.info("role={}，本次不启动设备模拟", props.getRole());
            return;
        }
        if (props.isSingleInstance() && !acquireProducerLock()) {
            log.error("broker {} 上已有另一个 SimLab 生产者在跑——同一批 deviceNo 会被两条时间轴交替上报"
                    + "（载重一秒 0、一秒 10kg，空闲只剩一两秒，就是这个造成的）。本次不启动设备模拟，请只保留一个实例。",
                    props.getBroker());
            return;
        }
        eventSink = eventSinkProvider.getIfAvailable();

        // 每台设备一个定时任务、回调里只做轻量发布，线程数按设备量给够
        scheduler = Executors.newScheduledThreadPool(16, r -> {
            Thread t = new Thread(r, "cs-platform-scheduler");
            t.setDaemon(true);
            return t;
        });

        try {
            List<DeviceRosterEntry> roster = loadRosterSafely();
            if (roster.isEmpty()) {
                if (props.isFallbackDevices()) {
                    createColdChain();
                    createInfusion();
                    createAsset();
                    createExtra();
                    // 兜底设备也纳入台账受管：HIS 台账一旦恢复，就以台账为准换掉这里多造出来的
                    for (DeviceRuntime d : devices) {
                        rosterManaged.add(d.getId());
                    }
                    log.warn("HIS 设备台账不可用，按本地默认规模兜底造数（fallback-devices=true）：{} 台。"
                            + "这批设备 HIS 台账里可能并不存在，只用于脱离 HIS 的设备层排练", devices.size());
                } else {
                    log.error("HIS 设备台账不可用，本次不生成任何设备数据；台账恢复后由绑定巡检每 10 秒自动补上线");
                }
            } else {
                this.rosterEntries = roster;
                createFromRoster(roster);
                log.info("设备清单来自 HIS 台账：{} 台", devices.size());
            }
            // 设备串行建连要十几秒，并发建连压到 2~3 秒（真机也是各自上电，本来就不串行）
            connectAll();
            // 先接好留痕回调：恢复阶段设备要发"续跑"事件，回调没接上这条事件就落不了库
            devices.forEach(this::wireSink);
            // 建连完成、开跑之前读检查点：机器人在途车次、输液泵剩余液量、扫描进度就地从这里续上
            restoreStates();
            scheduleTicks();
        } catch (Exception e) {
            log.error("设备模拟器启动失败：{}", e.getMessage(), e);
        }

        startedAt.set(System.currentTimeMillis());
        Map<String, Integer> byType = new LinkedHashMap<>();
        for (DeviceRuntime d : devices) {
            byType.merge(d.getType(), 1, Integer::sum);
        }
        log.info("设备模拟器已启动：{} 台设备 {}，broker={}", devices.size(), byType, props.getBroker());
    }

    private void createColdChain() throws Exception {
        for (int i = 0; i < props.getColdchainCount(); i++) {
            String id = String.format("FRIDGE-%02d", i + 1);
            String area = COLD_AREAS[i % COLD_AREAS.length];
            String cabinet = COLD_CABINETS[i % COLD_CABINETS.length];
            double base = 3.5 + rnd.nextDouble(2.5); // 每台柜子设定点略有差异
            devices.add(new ColdChainDevice(props, scheduler, id, area, cabinet, base));
        }
    }

    private void createInfusion() throws Exception {
        for (int i = 0; i < props.getInfusionCount(); i++) {
            String id = String.format("PUMP-%02d", i + 1);
            String bed = ICU_BEDS[i % ICU_BEDS.length];
            double rate = new double[]{30, 45, 60, 80}[rnd.nextInt(4)];
            double remaining = rnd.nextDouble(60, 500);
            devices.add(new InfusionDevice(props, scheduler, id, bed, rate, remaining));
        }
    }

    private void createAsset() throws Exception {
        for (int i = 0; i < props.getAssetCount(); i++) {
            String id = String.format("ASSET-%02d", i + 1);
            String name = ASSET_NAMES[i % ASSET_NAMES.length];
            String home = ASSET_AREAS[i % ASSET_AREAS.length];
            devices.add(new AssetBeacon(props, scheduler, id, name, home));
        }
    }

    /** 按 yml 里的 extra-devices 创建扩展设备，加场景只需改配置。 */
    private void createExtra() throws Exception {
        for (Map.Entry<String, DevicePlatformProperties.DeviceSpec> e : props.getExtraDevices().entrySet()) {
            String type = e.getKey();
            DevicePlatformProperties.DeviceSpec spec = e.getValue();
            if (spec.getCount() <= 0) {
                continue;
            }
            for (int i = 0; i < spec.getCount(); i++) {
                int n = i + 1;
                switch (type) {
                    case "env" -> {
                        String[] room = ROOMS[i % ROOMS.length];
                        devices.add(new EnvironmentSensor(props, scheduler, String.format("ENV-%02d", n),
                                room[0], room[1], spec.getIntervalMs()));
                    }
                    case "gas" -> devices.add(new GasTerminal(props, scheduler, String.format("GAS-%02d", n),
                            "医用气体终端" + n, GAS_FLOORS[i % GAS_FLOORS.length], spec.getIntervalMs()));
                    case "bed" -> devices.add(new BedSensor(props, scheduler, String.format("BED-%02d", n),
                            ICU_BEDS[i % ICU_BEDS.length], "住院楼6F-ICU", spec.getIntervalMs(), occupancyOrNull()));
                    case "monitor" -> devices.add(new PatientMonitor(props, scheduler, String.format("MON-%02d", n),
                            ICU_BEDS[i % ICU_BEDS.length], "住院楼6F-ICU",
                            String.format("ZY-2026-%04d", 1000 + n), spec.getIntervalMs(),
                            ICU_BEDS[i % ICU_BEDS.length], occupancyOrNull()));
                    case "dialysis" -> devices.add(new DialysisMachine(props, scheduler, String.format("HD-%02d", n),
                            "透析机" + n, spec.getIntervalMs()));
                    case "cabinet" -> devices.add(new SmartCabinet(props, scheduler, String.format("CAB-%02d", n),
                            CABINET_DEPTS[i % CABINET_DEPTS.length], CABINET_NAMES[i % CABINET_NAMES.length],
                            spec.getIntervalMs()));
                    case "uv" -> {
                        String[] room = ROOMS[i % ROOMS.length];
                        devices.add(new AirDisinfector(props, scheduler, String.format("UV-%02d", n),
                                room[0], spec.getIntervalMs()));
                    }
                    case "robot" -> devices.add(new DeliveryRobot(props, scheduler, String.format("RBT-%02d", n),
                            "中心药房", spec.getIntervalMs()));
                    case "ct", "mri", "dr", "ultrasound" -> devices.add(new ImagingScanner(props, scheduler,
                            type, String.format(imagingPrefix(type) + "-%02d", n), imagingRoom(type, i),
                            spec.getIntervalMs()));
                    case "respirator" -> devices.add(new RespiratorDevice(props, scheduler,
                            String.format("RESP-%02d", n), "ICU 病区", spec.getIntervalMs(), "SIMV"));
                    case "defibrillator" -> devices.add(new DefibrillatorDevice(props, scheduler,
                            String.format("DEF-%02d", n), "急诊抢救室", spec.getIntervalMs(), false));
                    case "incubator" -> devices.add(new IncubatorDevice(props, scheduler,
                            String.format("INC-%02d", n), "NICU", spec.getIntervalMs(), i % 2 == 0));
                    case "sterilizer" -> devices.add(new SterilizerDevice(props, scheduler,
                            String.format("STER-%02d", n), "CSSD 灭菌间", spec.getIntervalMs(), i % 2 == 1));
                    case "water" -> devices.add(new WaterSystemDevice(props, scheduler,
                            String.format("WATER-%02d", n), "水处理间", spec.getIntervalMs()));
                    case "power" -> devices.add(new PowerCabinetDevice(props, scheduler,
                            String.format("PWR-%02d", n), "配电房", spec.getIntervalMs(), i % 2 == 0 ? 80 : 400));
                    default -> log.warn("未知设备类型 {}，跳过（支持 env/gas/bed/monitor/dialysis/cabinet/uv/robot/"
                            + "ct/mri/dr/ultrasound/respirator/defibrillator/incubator/sterilizer/water/power）", type);
                }
            }
        }
    }

    /** 未装配 ADT 门禁时返回 null，设备保持原行为（脱离 HIS 排练时仍能出数）。 */
    private BedOccupancyProvider occupancyOrNull() {
        try {
            return bedOccupancyProvider.getIfAvailable();
        } catch (Exception e) {
            return null;
        }
    }

    /** 拉 HIS 台账清单；取不到（未配置实现 / HIS 不可达）返回空列表，走本地兜底规模。 */
    private List<DeviceRosterEntry> loadRosterSafely() {
        DeviceRosterProvider provider;
        try {
            provider = rosterProvider.getIfAvailable();
        } catch (Exception e) {
            provider = null;
        }
        if (provider == null) {
            return List.of();
        }
        try {
            List<DeviceRosterEntry> roster = provider.loadRoster();
            return roster == null ? List.of() : roster;
        } catch (Exception e) {
            log.warn("拉取 HIS 设备台账失败，退回本地默认规模：{}", e.getMessage());
            return List.of();
        }
    }

    /** 按 HIS 台账逐条建运行时；编号/类型/名称/位置以台账为准，仿真参数仍走配置。 */
    private void createFromRoster(List<DeviceRosterEntry> roster) throws Exception {
        for (DeviceRosterEntry e : roster) {
            if (e.deviceNo() == null || e.deviceNo().isBlank()) {
                continue;
            }
            DeviceRuntime d = buildRuntime(e);
            if (d != null) {
                devices.add(d);
                rosterManaged.add(e.deviceNo());
            }
        }
    }

    /** 台账档案 → 对应设备运行时；未知类型记一条告警后跳过。 */
    private DeviceRuntime buildRuntime(DeviceRosterEntry e) throws Exception {
        String no = e.deviceNo();
        String type = e.deviceType() == null ? "" : e.deviceType();
        return switch (type) {
            case "asset" -> new AssetBeacon(props, scheduler, no,
                    stripTag(orElse(e.deviceName(), no)), orElse(e.location(), e.deptName()));
            case "infusion" -> new InfusionDevice(props, scheduler, no,
                    orElse(e.bedNo(), e.location()),
                    new double[]{30, 45, 60, 80}[rnd.nextInt(4)], rnd.nextDouble(60, 500));
            case "coldchain" -> {
                // 同是冷链，药房冰箱(4℃)/血小板箱(22℃)/血浆解冻箱(37℃) 的设定点差一个数量级，
                // 按设备名里的温度标记取，取不到才退回药房冰箱的 4℃ 区间。
                String cab = orElse(e.deviceName(), no);
                double base;
                Double upper;
                if (cab.contains("37")) {
                    base = 37.0;
                    upper = 40.0;
                } else if (cab.contains("22")) {
                    base = 22.0;
                    upper = 24.0;
                } else if (cab.contains("4℃") || cab.contains("4度")) {
                    base = 4.0;
                    upper = 8.0;
                } else {
                    base = 3.5 + rnd.nextDouble(2.5);
                    upper = null;
                }
                yield new ColdChainDevice(props, scheduler, no,
                        orElse(e.deptName(), e.location()), cab, base, upper);
            }
            case "env" -> new EnvironmentSensor(props, scheduler, no,
                    orElse(e.location(), e.deptName()), orElse(e.deptName(), "病区"),
                    extraInterval("env", 10_000));
            case "gas" -> new GasTerminal(props, scheduler, no,
                    orElse(e.deviceName(), e.location()), floorOf(e.location()),
                    extraInterval("gas", 10_000));
            case "bed" -> new BedSensor(props, scheduler, no,
                    orElse(e.bedNo(), e.location()), orElse(e.location(), e.deptName()),
                    extraInterval("bed", 5_000), occupancyOrNull());
            case "monitor" -> new PatientMonitor(props, scheduler, no,
                    orElse(e.location(), e.bedNo()), orElse(e.deptName(), ""), "",
                    extraInterval("monitor", 5_000), e.bedNo(), occupancyOrNull());
            case "dialysis" -> new DialysisMachine(props, scheduler, no,
                    orElse(e.deviceName(), no), extraInterval("dialysis", 5_000));
            case "cabinet" -> new SmartCabinet(props, scheduler, no,
                    orElse(e.deptName(), ""), orElse(e.deviceName(), no),
                    extraInterval("cabinet", 10_000));
            case "uv" -> new AirDisinfector(props, scheduler, no,
                    orElse(e.location(), e.deptName()), extraInterval("uv", 30_000));
            case "robot" -> new DeliveryRobot(props, scheduler, no,
                    orElse(e.location(), e.deptName()), extraInterval("robot", 3_000));
            case "ct", "mri", "dr", "ultrasound" -> new ImagingScanner(props, scheduler, type, no,
                    orElse(e.location(), e.deptName()), extraInterval(type, 8_000));
            // 生命支持与后勤：台账类型直接映射到运行时，位置取档案 location，缺了退回科室名
            case "respirator" -> new RespiratorDevice(props, scheduler, no,
                    orElse(e.location(), e.deptName()), extraInterval("respirator", 10_000),
                    anesthesiaMode(e.deviceName()));
            case "defibrillator" -> new DefibrillatorDevice(props, scheduler, no,
                    orElse(e.location(), e.deptName()), extraInterval("defibrillator", 30_000),
                    contains(e.deviceName(), "AED"));
            case "incubator" -> new IncubatorDevice(props, scheduler, no,
                    orElse(e.location(), e.deptName()), extraInterval("incubator", 10_000),
                    contains(e.deviceName(), "辐射") || contains(e.deviceName(), "保暖"));
            case "sterilizer" -> new SterilizerDevice(props, scheduler, no,
                    orElse(e.location(), e.deptName()), extraInterval("sterilizer", 15_000),
                    contains(e.deviceName(), "等离子") || contains(e.deviceName(), "环氧乙烷")
                            || contains(e.deviceName(), "内镜"));
            case "water" -> new WaterSystemDevice(props, scheduler, no,
                    orElse(e.location(), e.deptName()), extraInterval("water", 10_000));
            case "power" -> new PowerCabinetDevice(props, scheduler, no,
                    orElse(e.location(), e.deptName()), extraInterval("power", 10_000),
                    powerCapacity(e.deviceName()));
            default -> {
                log.warn("未知设备类型 {}（{}），跳过", type, no);
                yield null;
            }
        };
    }

    /**
     * 周期对账台账，双向 diff：
     * <ul>
     *   <li>HIS 里新增的设备补建运行时并上线；</li>
     *   <li>台账里已经没有的（停用/报废/删除）的下线停报——设备不在 HIS 了，就不该再有数据。</li>
     * </ul>
     * 台账本轮取不到（HIS 不可达）时整轮跳过，不拿"空清单"把在跑的设备全下掉。
     *
     * @return 本次新上线的设备编号
     */
    public synchronized List<String> syncRoster() {
        if (scheduler == null) {
            return List.of();
        }
        List<DeviceRosterEntry> roster = loadRosterSafely();
        if (roster.isEmpty()) {
            log.warn("本轮设备台账为空（HIS 不可达或清单暂空），跳过对账，不动现有设备");
            return List.of();
        }
        List<String> adopted = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (DeviceRosterEntry e : roster) {
            if (e.deviceNo() == null || e.deviceNo().isBlank()) {
                continue;
            }
            seen.add(e.deviceNo());
            if (has(e.deviceNo())) {
                continue;
            }
            try {
                DeviceRuntime d = buildRuntime(e);
                if (d == null) {
                    continue;
                }
                devices.add(d);
                wireSink(d);
                rosterManaged.add(e.deviceNo());
                scheduler.execute(() -> {
                    try {
                        d.connect();
                    } catch (Exception ex) {
                        log.warn("{} 台账设备建连失败：{}", e.deviceNo(), ex.getMessage());
                    }
                });
                long interval = d.getIntervalMs();
                scheduler.scheduleAtFixedRate(d::tick, rnd.nextLong(500, interval), interval, TimeUnit.MILLISECONDS);
                adopted.add(e.deviceNo());
            } catch (Exception ex) {
                log.warn("台账设备 {} 上线失败：{}", e.deviceNo(), ex.getMessage());
            }
        }
        if (!adopted.isEmpty()) {
            log.info("台账新增设备已上线：{}", adopted);
        }
        retireMissing(seen);
        return adopted;
    }

    /** 台账里已不存在的设备：停上报、断开、移出台账受管清单；编号若日后重新登记会对账补回。 */
    private void retireMissing(Set<String> ledgerNow) {
        List<String> retired = new ArrayList<>();
        for (String no : new ArrayList<>(rosterManaged)) {
            if (ledgerNow.contains(no)) {
                continue;
            }
            DeviceRuntime d = find(no);
            rosterManaged.remove(no);
            if (d == null) {
                continue;
            }
            d.retire("HIS 台账已停用或删除");
            devices.remove(d);
            retired.add(no);
        }
        if (!retired.isEmpty()) {
            log.info("台账已移除设备，已下线停报：{}", retired);
        }
    }

    private static String orElse(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    /** 标签名去掉"定位标签"后缀，露出被标记的设备本体名。 */
    private static String stripTag(String name) {
        return name == null ? "" : name.replace("定位标签", "").trim();
    }

    private long extraInterval(String type, long fallback) {
        DevicePlatformProperties.DeviceSpec spec = props.getExtraDevices().get(type);
        if (spec != null && spec.getIntervalMs() > 0) {
            return spec.getIntervalMs();
        }
        return fallback;
    }

    private static String imagingPrefix(String type) {
        return switch (type) {
            case "ct" -> "CT";
            case "mri" -> "MRI";
            case "dr" -> "DR";
            default -> "US";
        };
    }

    private static String imagingRoom(String type, int i) {
        return switch (type) {
            case "ct" -> "CT室" + (i % 2 + 1);
            case "mri" -> "MRI室";
            case "dr" -> "DR室" + (i % 2 + 1);
            default -> "超声诊室" + (i % 2 + 1);
        };
    }

    /** 名称里带关键字的设备走对应子模型；null 安全。 */
    private static boolean contains(String name, String keyword) {
        return name != null && name.contains(keyword);
    }

    /** 呼吸机按名称选通气模式：麻醉机走 PCV，无创走 CPAP，其余默认 SIMV。 */
    private static String anesthesiaMode(String name) {
        if (name == null) {
            return "SIMV";
        }
        if (name.contains("麻醉")) {
            return "PCV";
        }
        if (name.contains("无创")) {
            return "CPAP";
        }
        return "SIMV";
    }

    /** 配电设备按名称取容量：柴发 400kW、UPS 80kVA，其余按 100kW 配电柜估。 */
    private static int powerCapacity(String name) {
        if (name != null && name.contains("400")) {
            return 400;
        }
        if (name != null && name.contains("80")) {
            return 80;
        }
        return 100;
    }

    private static String floorOf(String location) {
        if (location == null) {
            return "3F";
        }
        Matcher m = Pattern.compile("\\b\\dF\\b").matcher(location);
        return m.find() ? m.group() : "3F";
    }

    private void connectAll() throws Exception {
        int threads = Math.min(16, Math.max(4, devices.size() / 4));
        var pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "cs-platform-connect");
            t.setDaemon(true);
            return t;
        });
        var futures = new ArrayList<java.util.concurrent.Future<?>>();
        for (DeviceRuntime d : devices) {
            futures.add(pool.submit(() -> {
                try {
                    d.connect();
                } catch (Exception e) {
                    log.warn("{} 建连失败：{}", d.getId(), e.getMessage());
                }
            }));
        }
        for (var f : futures) {
            f.get();
        }
        pool.shutdown();
    }

    private void scheduleTicks() {
        for (DeviceRuntime d : devices) {
            long interval = d.getIntervalMs();
            long initialDelay = rnd.nextLong(500, interval);
            scheduler.scheduleAtFixedRate(d::tick, initialDelay, interval, TimeUnit.MILLISECONDS);
        }
    }

    public List<Map<String, Object>> snapshot() {
        List<Map<String, Object>> list = new ArrayList<>(devices.size());
        for (DeviceRuntime d : devices) {
            list.add(d.snapshot());
        }
        return list;
    }

    /** 留痕层遍历运行时用（快照/检查点落库）：只读拷贝，外部别改集合。 */
    public List<DeviceRuntime> runtimes() {
        return List.copyOf(devices);
    }

    /** 本轮从 HIS 台账拿到的设备档案；兜底造数时为空，profile 表只按台账写。 */
    public List<DeviceRosterEntry> rosterEntries() {
        return rosterEntries;
    }

    /**
     * 启动恢复：建连后、开跑前把检查点读回来。
     *
     * <p>顺序很重要——先建连再恢复，恢复时发的"续跑"事件才有人收；恢复失败只 warn，
     * 这台设备按初始态上线，不能让一台设备读不出检查点就整个设备池起不来。
     */
    private void restoreStates() {
        DeviceStateStore store = stateStoreProvider.getIfAvailable();
        if (store == null) {
            log.info("未装配设备状态存储，本次按初始态启动");
            return;
        }
        int resumed = 0;
        int reset = 0;
        int failed = 0;
        for (DeviceRuntime d : devices) {
            try {
                Map<String, Object> cp = store.loadCheckpoint(d.getId());
                if (cp == null) {
                    reset++;
                    continue;
                }
                if (d.restoreCheckpoint(cp)) {
                    resumed++;
                    log.info("{} 已从检查点续跑：phase={}", d.getId(), d.phase());
                } else {
                    reset++;
                    log.info("{} 检查点为待命/已收车，不续跑，按初始态上线", d.getId());
                }
            } catch (Exception e) {
                failed++;
                log.warn("{} 检查点恢复异常，按初始态上线", d.getId(), e);
            }
        }
        log.info("设备状态恢复：续跑 {} 台，初始态 {} 台，失败 {} 台（共 {} 台）",
                resumed, reset, failed, devices.size());
        if (eventSink != null) {
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("resumed", resumed);
            extra.put("reset", reset);
            extra.put("failed", failed);
            extra.put("total", devices.size());
            eventSink.onDeviceEvent("ENGINE", "engine", null, null,
                    "STATE_RESTORE", 1,
                    String.format("设备状态恢复：续跑 %d 台，初始态 %d 台，失败 %d 台（共 %d 台）",
                            resumed, reset, failed, devices.size()), extra);
        }
    }

    /** 把留痕回调接到单台设备；未装配回调时为空操作。 */
    private void wireSink(DeviceRuntime d) {
        if (eventSink != null) {
            d.setEventSink(eventSink);
        }
    }

    /** 按设备编号取运行时（换机/换绑时要用）。 */
    public DeviceRuntime find(String deviceId) {
        for (DeviceRuntime d : devices) {
            if (d.getId().equals(deviceId)) {
                return d;
            }
        }
        return null;
    }

    public boolean has(String deviceId) {
        return find(deviceId) != null;
    }

    /**
     * 设备科发放后，这台泵"上电上岗"：HIS 已经把它绑给患者，仿真器这边现起一台运行时，
     * 接着上一台的速率和余量继续输，电量按满电入场（备用泵来自充电桩）。
     */
    public synchronized InfusionDevice adoptInfusion(String deviceId, String bed, double rate, double remaining) throws Exception {
        DeviceRuntime exists = find(deviceId);
        if (exists instanceof InfusionDevice pump) {
            pump.recommission(rate, remaining);
            return pump;
        }
        if (scheduler == null) {
            return null;
        }
        InfusionDevice pump = new InfusionDevice(props, scheduler, deviceId, bed, rate, remaining);
        pump.setBattery(100);
        devices.add(pump);
        wireSink(pump);
        scheduler.execute(() -> {
            try {
                pump.connect();
            } catch (Exception e) {
                log.warn("{} 上电建连失败：{}", deviceId, e.getMessage());
            }
        });
        scheduler.scheduleAtFixedRate(pump::tick, 300, pump.getIntervalMs(), TimeUnit.MILLISECONDS);
        log.info("{} 已被发放到 {}，开始上报（速率 {} ml/h，余量 {} ml）", deviceId, bed, rate, remaining);
        return pump;
    }

    /** 换机下机：旧泵停流、进充电桩，电量回升后重新可借。 */
    public boolean swapOutInfusion(String deviceId, String reason) {
        DeviceRuntime d = find(deviceId);
        if (d instanceof InfusionDevice pump) {
            pump.swapOut(reason);
            return true;
        }
        return false;
    }

    /** 演示用：把某台泵电量压到指定值，低于阈值立刻上报低电告警。 */
    public boolean forceBattery(String deviceId, double pct) {
        DeviceRuntime d = find(deviceId);
        if (d instanceof InfusionDevice pump) {
            pump.setBattery(pct);
            return true;
        }
        return false;
    }

    /** 演示用：把某台泵的余量压到指定值，不用等几个小时的输液过程就能验证换瓶闭环。 */
    public boolean forceInfusionRemaining(String deviceId, double ml) {
        DeviceRuntime d = find(deviceId);
        if (d instanceof InfusionDevice pump) {
            pump.setRemaining(ml);
            return true;
        }
        return false;
    }

    /**
     * 演示用：把任意"电池款"设备的电量压到指定值（0~100），等下一次上报触发换电提醒。
     * 泵是插电款，压电量前要先 unplug，否则电池本来就在涓流满电。
     */
    public boolean forceBatteryPct(String deviceId, double pct) {
        DeviceRuntime d = find(deviceId);
        if (d instanceof InfusionDevice pump) {
            pump.setBattery(pct);
            return true;
        }
        if (d instanceof AssetBeacon beacon) {
            beacon.setBattery(pct);
            return true;
        }
        if (d instanceof BabyTag tag) {
            tag.setBattery((int) Math.round(pct));
            return true;
        }
        if (d instanceof DeliveryRobot robot) {
            robot.setBattery(pct);
            return true;
        }
        return false;
    }

    /** 现场换电：只有"电池·换电"的设备能换，插电款和回桩充电的机器人返回 false。 */
    public boolean replaceBattery(String deviceId, String operator) {
        DeviceRuntime d = find(deviceId);
        return d != null && d.batteryReplaceable() && d.replaceBattery(operator);
    }

    /** 电池款清单（含电量/是否可换电），换电调度台和看板直接用。 */
    public List<Map<String, Object>> batteryDevices() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (DeviceRuntime d : devices) {
            if (d.batteryPct() == null) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("deviceId", d.getId());
            m.put("deviceType", d.getType());
            m.put("powerType", d.snapshot().get("powerType"));
            m.put("powerTypeLabel", d.snapshot().get("powerTypeLabel"));
            m.put("battery", d.batteryPct());
            m.put("replaceable", d.batteryReplaceable());
            m.put("state", d.snapshot().get("state"));
            list.add(m);
        }
        return list;
    }

    /** 拔掉市电（转运/插座松脱/停电）：转后备电池，开始放电。 */
    public boolean unplug(String deviceId, String reason) {
        DeviceRuntime d = find(deviceId);
        if (d instanceof InfusionDevice pump) {
            pump.unplug(reason);
            return true;
        }
        return false;
    }

    /** 接回市电：电池回充、低电停机解除。 */
    public boolean plugIn(String deviceId, String reason) {
        DeviceRuntime d = find(deviceId);
        if (d instanceof InfusionDevice pump) {
            pump.plugIn(reason);
            return true;
        }
        return false;
    }

    public boolean isProducer() {
        return "producer".equalsIgnoreCase(props.getRole()) && scheduler != null;
    }

    /** 按类型/状态汇总，页面或接口直接用。 */
    public Map<String, Object> summary() {
        Map<String, Integer> byState = new LinkedHashMap<>();
        Map<String, Integer> byType = new LinkedHashMap<>();
        for (DeviceRuntime d : devices) {
            byType.merge(d.getType(), 1, Integer::sum);
            byState.merge(d.getType() + ":" + d.snapshot().get("state"), 1, Integer::sum);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("deviceCount", devices.size());
        m.put("byType", byType);
        m.put("byState", byState);
        m.put("runningMillis", startedAt.get() == 0 ? 0 : System.currentTimeMillis() - startedAt.get());
        return m;
    }

    @PreDestroy
    public void stop() {
        log.info("设备模拟器停止，断开全部连接（遗嘱会把设备置为 OFFLINE）");
        for (DeviceRuntime d : devices) {
            d.close();
        }
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        releaseProducerLock();
    }

    /** 单实例锁：同一 broker 上只能有一个生产者在跑，否则同一 deviceNo 会被两条时间轴交替上报。 */
    private java.nio.channels.FileLock instanceLock;
    private java.nio.channels.FileChannel instanceChannel;

    private boolean acquireProducerLock() {
        String key = (props.getBroker() + "|" + props.getTopicPrefix()).replaceAll("[^a-zA-Z0-9]", "_");
        java.io.File f = new java.io.File(System.getProperty("java.io.tmpdir"), "cs-simlab-producer-" + key + ".lock");
        try {
            instanceChannel = java.nio.channels.FileChannel.open(f.toPath(),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
            instanceLock = instanceChannel.tryLock();
            if (instanceLock == null) {
                instanceChannel.close();
                instanceChannel = null;
                return false;
            }
            instanceChannel.write(java.nio.ByteBuffer.wrap(
                    ("broker=" + props.getBroker() + " pid=" + ProcessHandle.current().pid() + " port="
                            + System.getProperty("server.port", "?")).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            instanceChannel.force(true);
            return true;
        } catch (Exception e) {
            // 拿不到锁文件（权限、临时目录不可写）时不阻断启动，只记一笔
            log.warn("单实例锁不可用：{}，本次按单实例自行运行", e.getMessage());
            return true;
        }
    }

    private void releaseProducerLock() {
        try {
            if (instanceLock != null && instanceLock.isValid()) {
                instanceLock.release();
            }
            if (instanceChannel != null) {
                instanceChannel.close();
            }
        } catch (Exception ignored) {
        }
        instanceLock = null;
        instanceChannel = null;
    }
}

