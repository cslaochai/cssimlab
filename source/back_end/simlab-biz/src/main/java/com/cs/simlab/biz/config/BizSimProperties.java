package com.cs.simlab.biz.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 业务仿真配置（cs-sim 前缀）。
 *
 * <p>账号口令是明文配在这里、启动时用 /auth/publicKey 的公钥加密后再上网——
 * 后端拒收明文口令，这一条绕不过去，所以加密逻辑必须在工具里，不在配置里。
 */
@ConfigurationProperties(prefix = "cs-sim")
public class BizSimProperties {

    /** HIS 地址，必须带 context-path（HIS 是 /api）。 */
    private String baseUrl = "http://localhost:8080/api";

    /** 登录账号：要求至少有一个可切换岗位（角色×科室）。 */
    private String username = "admin";

    /** 登录口令明文；启动时 SM2 加密后提交。 */
    private String password = "";

    /**
     * 要扮演的岗位清单。留空则启动时读 /auth/postList，把该账号名下全部岗位都建一条会话。
     * 每个岗位一个 token，整个仿真期间不重复登录——登录是最不真实、最浪费的请求。
     */
    private List<Post> posts = new ArrayList<>();

    /**
     * 变量池：键名就是场景里的 ${变量名}，引擎每次运行从池里轮转取一个。
     * 例如 patientId: ["1001","1002"]、scheduleId: ["2001"]。
     */
    private Map<String, List<String>> pools = new LinkedHashMap<>();

    /** 外部剧本目录；目录不存在时用 jar 内 scenarios/*.yaml。 */
    private String scenarioDir = "";

    /** 外部闭环定义目录；目录不存在时用 jar 内 loops/*.yaml。 */
    private String loopDir = "";

    private int defaultTps = 2;
    private int defaultConcurrency = 50;
    private int defaultMinutes = 10;

    /** 进程启动时自动起业务流量（默认开）；关掉就退回看板手动点启动。 */
    private boolean autoStart = true;

    /** 自动启动用的档位：loop 常驻循环（默认），steady 按日内曲线，burst 是压测档。 */
    private String autoMode = "loop";

    /** 自动启动的运行时长，0 = 常驻（默认）。 */
    private int autoMinutes = 0;

    /** 自动启动开几个循环 / 几个并发：loop 档下这就是「几个人同时在干活」。 */
    private int autoConcurrency = 4;

    /** 业务侧随机种子：固定值让每次启动抽样序列一致（同一场演示可复现）；0 = 每次不同。 */
    private long seed = 20260101L;

    /**
     * 岗位账号：全链路仿真要同时扮收费员、分诊护士、医生、药师、检验技师，
     * 一个账号只有一个岗位，光靠 admin 走不完全程。
     */
    private List<Account> accounts = new ArrayList<>();

    /**
     * 账号登录不上时，按角色码 + 科室回 HIS 反查当前在职的人顶上。
     *
     * <p>配置里那份账号是快照，人调岗、离职之后快照就失真了；HIS 的 sys_employee_post 才是活数据。
     * 顶不上（查不到、查到的也不在岗）就不补，照旧记一条 warn —— 少一个岗位好过错一个人。
     */
    private boolean directoryFill = true;

    /**
     * 人员目录直连 HIS 库（权威口径）。
     *
     * <p>账号/在职员工/岗位有效期从 {@code sys_employee × sys_employee_post × sys_role × sys_user}
     * 直接读，不经过接口：接口按科室/角色分页过滤，会漏人；yml 里的账号是快照，人离职/停岗后不会自己变。
     * url 留空即退回「接口目录 + yml 快照」的老路径。
     */
    private HisDb hisDb = new HisDb();

    /** 排班业务异常的处置助手（模型兜底），默认关闭。 */
    private AiArbiter aiArbiter = new AiArbiter();

    public AiArbiter getAiArbiter() { return aiArbiter; }
    public void setAiArbiter(AiArbiter aiArbiter) { this.aiArbiter = aiArbiter; }

    /** 门诊链路的主数据与造号参数（排班、诊室、收费项目）。 */
    private Journey journey = new Journey();

    /** 门诊输液室（M10）仿真参数：到院节奏、输液时长、座位占用。 */
    private Infusion infusion = new Infusion();

    /** 物流机器人需求发生器：按节奏向 HIS 建配送单，由 HIS 调度派车，机器人只接下行单。 */
    private RobotDispatch robotDispatch = new RobotDispatch();

    /** 检查仿真：接收 HIS 缴费/签到下发的检查单，排队延时后生成所见结论并回调 HIS。 */
    private InspectionSim inspectionSim = new InspectionSim();

    /** 检验设备仿真：扫描已签收检验单，按项目参考范围生成仪器结果并经 MQTT 回传 HIS。 */
    private LabSim labSim = new LabSim();

    /**
     * 医保局端（CSMIS）对接：新建的患者先在医保侧做参保登记开户，再回写 HIS 费别/医保号。
     * 关掉就是纯自费造数（原来的行为）。
     */
    private Insurance insurance = new Insurance();

    /** 病区护理排班仿真：护士长铺班 → 科护士长审核 → 护理部备案，三级各用各的账号。 */
    private NurseRoster nurseRoster = new NurseRoster();

    /** 全院总值班：医疗/护理/行政/院领导带班四条线，各归口科室用自己的账号排、另一个账号审。 */
    private DutyRoster dutyRoster = new DutyRoster();

    /** 科室医生值班在岗：急诊/住院科室按定额补医生在岗班（岗位出勤通道），消除人力缺口对照。 */
    private DutyDoctor dutyDoctor = new DutyDoctor();

    /** 医技岗在岗：检验/检查/病理/超声/康复等医技科室按定额补医技在岗班（岗位出勤通道）。 */
    private DutyDoctor dutyTech = new DutyDoctor();

    /** 行政/前台岗在岗：体检中心前台导诊等行政窗口岗按定额补在岗班（岗位出勤通道）。 */
    private DutyDoctor dutyAdmin = new DutyDoctor();

    /** 住院在院状态机：跨轮次推进在院患者，阶段上下文落仿真留痕库，HIS 实况每轮回读对账。 */
    private InpatientWard inpatientWard = new InpatientWard();

    /** 营养科链路：在院患者的筛查→膳食方案→营养科接收→订餐生成→配餐配送签收→会诊→月报，外加双向转诊。 */
    private Nutrition nutrition = new Nutrition();

    /** 日间手术链路：医生按科室开单/评估/安排/完成，病区护士离院与随访，全程真实岗位账号走 HIS 接口。 */
    private DaySurgery daySurgery = new DaySurgery();

    /** ICU 专科监护链路：在院患者入 ICU → 按间隔登记床边监护记录 → 到点出科，让 ICU 看板与床边监护仪有活数据。 */
    private IcuWatch icuWatch = new IcuWatch();

    public IcuWatch getIcuWatch() {
        return icuWatch;
    }

    public void setIcuWatch(IcuWatch icuWatch) {
        this.icuWatch = icuWatch;
    }

    /** 普通科间/药学/其他会诊闭环：按受邀科室账号接诊并出结论，只处理真实患者单据。 */
    private Consult consult = new Consult();

    /** 出院随访 → 满意度评价闭环：消化真实出院生成的随访任务，自动发放问卷并回收/推送/拒答。 */
    private FollowupSurvey followupSurvey = new FollowupSurvey();

    /**
     * 医疗废物：当日有手术/处置的科室登记 → 暂存间交接 → 处置公司处置。
     *
     * <p>医废不是临床数据，但也不是凭空造的——条例要求「科室按日按类别登记重量、交接双方签字」，
     * 所以这条节拍按科室×日×类别补登记，动作全部落在手术室护士与供应室管理员的真账号上。
     */
    private Waste waste = new Waste();

    /**
     * 病理闭环：术中/切除标本登记 → 接收 → 取材制块 → 初诊 → 审核 → 发布。
     *
     * <p>建单来源只认当日已完成手术的标本（手术申请里送检标记），不凭空造份病理单；
     * 报告人 ≠ 审核人这条业务铁律由两个同角色不同账号的会话保证。
     */
    private Pathology pathology = new Pathology();

    /**
     * 血液净化闭环：在透患者按处方排班 → 上机（称重/通路核查）→ 下机（称重/超滤量）。
     *
     * <p>只对已建档且「在透」的患者排班，靠有效处方出时长与干体重；不新造透析患者档案。
     */
    private Dialysis dialysis = new Dialysis();

    /**
     * 输血闭环：用血审批 → 配血 → 发血 → 双人核对开始输注 → 输注结束。
     *
     * <p>不代医师开申请（开单要写指征、备血量、既往输血史，属临床决定），只把 HIS 里
     * 已存在、还没走完的申请按真岗位账号往下推。
     */
    private Transfusion transfusion = new Transfusion();

    /** 病案域：归档核验 → 编码任务池 → 统计上报 → 急诊交班，病案室/统计员/急诊医生的岗位动作。 */
    private Archive archive = new Archive();

    /** 急诊动线：登记 → 候诊（可复评）→ 接诊 → 留观/转住院/离院/死亡，跨轮次推进。 */
    private Emergency emergency = new Emergency();

    /** 手术室：当天铺台 + 按计划时段把台次推进到术中、完成，公告屏才有东西可动。 */
    private Operation operation = new Operation();

    /**
     * 体检中心链路：登记 → 检查中（医技单执行/回传）→ 待总检 → 已出报告。
     *
     * <p>体检是「按天来客」的业务：真实体检中心每天早上都有人登记，不是一次铺满一个月。
     * 之前这批数据是脚本一次性塞的（固定 08:05、连号），跑完就冻在前天——
     * 所以体检要单独一条常驻节拍，按工作日持续登记并推进在办单。
     */
    private Checkup checkup = new Checkup();

    public Checkup getCheckup() {
        return checkup;
    }

    public void setCheckup(Checkup checkup) {
        this.checkup = checkup;
    }

    /**
     * 扫码收款：门诊缴费的一部分改走「收费台出码 → chaipay 建单 → 买家付款 → 异步通知入账」，
     * 让 chaipay 那条链路有真实交易，而不是只有手工点的用例。
     */
    private Chaipay chaipay = new Chaipay();

    /**
     * 收单流量：直连 chaipay 的收单接口下单，模拟境外买家刷卡/本地钱包付款。
     * HIS 只能走国内本币，跨境这部分只能由仿真器自己扮演商户侧来造。
     */
    private PayFlow payFlow = new PayFlow();

    /**
     * 商户准入：仿真器扮演运营专员，按小时往 chaipay 进件。
     *
     * <p>走运营台的 {@code POST /api/merchants}，和人工在商户管理页点「新增商户」同一条链路：
     * 发号、落库都由平台自己完成，商户管理首屏按创建时间倒序，新进件立刻能看见。
     * 平台准入放在仿真里跑，而不是拿批量脚本往库里塞——准入本身就是运营动作。
     */
    private MerchantOnboard merchantOnboard = new MerchantOnboard();

    public MerchantOnboard getMerchantOnboard() {
        return merchantOnboard;
    }

    public void setMerchantOnboard(MerchantOnboard merchantOnboard) {
        this.merchantOnboard = merchantOnboard;
    }

    public PayFlow getPayFlow() {
        return payFlow;
    }

    public void setPayFlow(PayFlow payFlow) {
        this.payFlow = payFlow;
    }

    public Chaipay getChaipay() {
        return chaipay;
    }

    public void setChaipay(Chaipay chaipay) {
        this.chaipay = chaipay;
    }

    public NurseRoster getNurseRoster() {
        return nurseRoster;
    }

    public void setNurseRoster(NurseRoster nurseRoster) {
        this.nurseRoster = nurseRoster;
    }

    public DutyDoctor getDutyDoctor() {
        return dutyDoctor;
    }

    public void setDutyDoctor(DutyDoctor dutyDoctor) {
        this.dutyDoctor = dutyDoctor;
    }

    public DutyDoctor getDutyTech() {
        return dutyTech;
    }

    public void setDutyTech(DutyDoctor dutyTech) {
        this.dutyTech = dutyTech;
    }

    public DutyDoctor getDutyAdmin() {
        return dutyAdmin;
    }

    public void setDutyAdmin(DutyDoctor dutyAdmin) {
        this.dutyAdmin = dutyAdmin;
    }

    public DutyRoster getDutyRoster() {
        return dutyRoster;
    }

    public void setDutyRoster(DutyRoster dutyRoster) {
        this.dutyRoster = dutyRoster;
    }

    public InpatientWard getInpatientWard() {
        return inpatientWard;
    }

    public void setInpatientWard(InpatientWard inpatientWard) {
        this.inpatientWard = inpatientWard;
    }

    public Nutrition getNutrition() {
        return nutrition;
    }

    public void setNutrition(Nutrition nutrition) {
        this.nutrition = nutrition;
    }

    public DaySurgery getDaySurgery() {
        return daySurgery;
    }

    public void setDaySurgery(DaySurgery daySurgery) {
        this.daySurgery = daySurgery;
    }

    public Consult getConsult() {
        return consult;
    }

    public void setConsult(Consult consult) {
        this.consult = consult;
    }

    public FollowupSurvey getFollowupSurvey() {
        return followupSurvey;
    }

    public void setFollowupSurvey(FollowupSurvey followupSurvey) {
        this.followupSurvey = followupSurvey;
    }

    public Waste getWaste() {
        return waste;
    }

    public void setWaste(Waste waste) {
        this.waste = waste;
    }

    public Pathology getPathology() {
        return pathology;
    }

    public Dialysis getDialysis() {
        return dialysis;
    }

    public Transfusion getTransfusion() {
        return transfusion;
    }

    public void setPathology(Pathology pathology) {
        this.pathology = pathology;
    }

    public Archive getArchive() {
        return archive;
    }

    public void setArchive(Archive archive) {
        this.archive = archive;
    }

    /** 转科闭环：转出科室医师发起申请，转入科室医师用本科室账号接收（或转出科室撤销）。 */
    private Transfer transfer = new Transfer();

    public Transfer getTransfer() {
        return transfer;
    }

    public void setTransfer(Transfer transfer) {
        this.transfer = transfer;
    }

    /** 门诊慢特病申请审批仿真：医生按日申请，医保岗审核登记。 */
    private ChronicReg chronicReg = new ChronicReg();

    public ChronicReg getChronicReg() {
        return chronicReg;
    }

    public void setChronicReg(ChronicReg chronicReg) {
        this.chronicReg = chronicReg;
    }

    public Emergency getEmergency() {
        return emergency;
    }

    public void setEmergency(Emergency emergency) {
        this.emergency = emergency;
    }

    public Operation getOperation() {
        return operation;
    }

    public void setOperation(Operation operation) {
        this.operation = operation;
    }

    public Insurance getInsurance() {
        return insurance;
    }

    public void setInsurance(Insurance insurance) {
        this.insurance = insurance;
    }

    public Infusion getInfusion() {
        return infusion;
    }

    public void setInfusion(Infusion infusion) {
        this.infusion = infusion;
    }

    public RobotDispatch getRobotDispatch() {
        return robotDispatch;
    }

    public void setRobotDispatch(RobotDispatch robotDispatch) {
        this.robotDispatch = robotDispatch;
    }

    public InspectionSim getInspectionSim() {
        return inspectionSim;
    }

    public void setInspectionSim(InspectionSim inspectionSim) {
        this.inspectionSim = inspectionSim;
    }

    public LabSim getLabSim() {
        return labSim;
    }

    public void setLabSim(LabSim labSim) {
        this.labSim = labSim;
    }

    public List<Account> getAccounts() {
        return accounts;
    }

    public void setAccounts(List<Account> accounts) {
        this.accounts = accounts;
    }

    public boolean isDirectoryFill() {
        return directoryFill;
    }

    public void setDirectoryFill(boolean directoryFill) {
        this.directoryFill = directoryFill;
    }

    public HisDb getHisDb() {
        return hisDb;
    }

    public void setHisDb(HisDb hisDb) {
        this.hisDb = hisDb;
    }

    /**
     * HIS 库只读连接：仿真只借它查人（在岗/岗位/账号），不写任何一张表。
     *
     * <p>与 {@code spring.datasource}（hn_simlab 留痕库）分开配：一个是自己的库，一个是 HIS 的库，
     * 混用会在「留痕库换地址」时把人员目录一起带走。
     */
    public static class HisDb {
        /** 形如 jdbc:mysql://host:3306/hn_biz_his?...；留空 = 不直读，退回接口目录。 */
        private String url = "";
        private String username = "";
        private String password = "";

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }
    }

    public Journey getJourney() {
        return journey;
    }

    public void setJourney(Journey journey) {
        this.journey = journey;
    }

    /**
     * 扫码收款：收费台出码 → chaipay 建单 → 买家扫码付款 → 异步通知/查单入账。
     *
     * <p>HIS 里所有缴费（门诊挂号费、结诊处方费、住院中途结算与出院自付差额）一律走这条链路，
     * 不抽签、不混现金：钱要真进 chaipay 平台，商户中心看得到这笔交易，本地账单才算已收。
     * 缴费是患者自己的动作，仿真器只负责把「扫码」这一步做出来。
     */
    public static class Chaipay {
        /** 关掉等于停止缴费动作（不会退回现金）——收款只有真实扫码一条路。 */
        private boolean enabled = true;
        /** chaipay 开放网关根地址（不含尾部斜杠）。 */
        private String gatewayUrl = "http://localhost:8099/openapi/chaipay";
        /** 出码后等 HIS 落账的轮询次数，每次间隔 400ms；默认盖过 HIS 的 5 秒查单节流。 */
        private int pollTimes = 15;
        /**
         * 扫码链路不可用时是否允许打现金流水兜底（默认 false，不打开）。
         * 打开等于收费员替患者垫钱：账单显示已收、钱其实没进来，
         * 医保对账里「本地已收、渠道无此单」那批假差异就是这么产生的。
         */
        private boolean cashFallback = false;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getGatewayUrl() {
            return gatewayUrl;
        }

        public void setGatewayUrl(String gatewayUrl) {
            this.gatewayUrl = gatewayUrl;
        }

        public boolean isCashFallback() {
            return cashFallback;
        }

        public void setCashFallback(boolean cashFallback) {
            this.cashFallback = cashFallback;
        }

        public int getPollTimes() {
            return pollTimes;
        }

        public void setPollTimes(int pollTimes) {
            this.pollTimes = pollTimes;
        }
    }

    /**
     * 收单流量：仿真器扮演境外商户/买家，直接调 chaipay 的 POST /api/payments 下单。
     *
     * <p>链路是「商户下单 → 渠道路由 → 授权 → 请款」，走的是平台真实收单接口，
     * 落 PaymentIntent 表，和手工点的用例完全同一条路，不是往库里塞假数据。
     */
    /**
     * 商户准入仿真：把「今天又有新商户进件」这件事按真实节奏跑出来。
     *
     * <p>默认 10 家/小时，节奏是均匀撒点而不是整点批量进——真实进件是一条一条来的，
     * 集中进 10 家会让商户管理首屏的时间戳挤在同一秒。
     */
    public static class MerchantOnboard {
        /** 关掉就完全不进件。 */
        private boolean enabled = true;
        /** 进程起来后自动按节奏进件。 */
        private boolean auto = true;
        /** 每小时进件家数：10 家/小时约等于 6 分钟一家。 */
        private int perHour = 10;
        /** chaipay 平台根地址（不带 /api）。 */
        private String baseUrl = "http://localhost:8099";
        /**
         * 进件账号：要 merchant:create，归运营专员(10002)。
         * 平台管理员 10001 只有 merchant:view，拿它进件一律 403。
         */
        private String username = "lichengyu";
        private String password = "admin123";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isAuto() {
            return auto;
        }

        public void setAuto(boolean auto) {
            this.auto = auto;
        }

        public int getPerHour() {
            return perHour;
        }

        public void setPerHour(int perHour) {
            this.perHour = perHour;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }
    }

    public static class PayFlow {
        /** 关掉就完全不下收单流量，资金流向图只能是 HIS 那一侧。 */
        private boolean enabled = true;
        /** 进程起来后自动按节奏跑。 */
        private boolean auto = true;
        /** chaipay 平台根地址（不带 /api）。 */
        private String baseUrl = "http://localhost:8099";
        /** 每批间隔秒数。 */
        private int tickSeconds = 5;
        /** 每批下单笔数：2 笔一批，国内与跨境各一笔。 */
        private int batchSize = 2;
        /**
         * 每批里国内本币收单的占比（0~1）：境内商户收境内买家的钱，
         * 走 CN 通道落 CN 商户，国内流向图才有全国各地的出发城市。
         * 0.5 配合 2 笔一批，就是国内、跨境各 5 秒一笔。
         */
        private double domesticRatio = 0.5;
        /**
         * 收单账号：代客下单要 chaipay:operate，归运营专员(10002)。
         * 平台管理员 10001 只读，拿它建单一律 403。
         */
        private String username = "lichengyu";
        private String password = "admin123";
        /** 清算批账号：跑批要 settlement:run，归财务专员(10003)，和收单账号分开。 */
        private String settleUsername = "wangjianjun";
        private String settlePassword = "admin123";
        /**
         * 台账账号：只读商户与通道（merchant:view + channel:view），归审计只读(10009)。
         * 收单账号是运营专员，没有通道查看权，拿它拉 /api/channels 一律 403，
         * 台账拉不到就退回内置兜底配方，国内本币单会直接归零。
         */
        private String ledgerUsername = "jixiaodong";
        private String ledgerPassword = "admin123";
        /**
         * 清算跑批间隔（秒）。平台每跑一次就多出「渠道 × 币种」几条批次，
         * 太密的话结算页一屏全是新批，看不出节奏；默认 30 分钟一批。
         */
        private int settleSeconds = 1800;
        /**
         * 买家付款间隔（毫秒）：真人从扫到码到付完款要一两秒——选卡、输密码、确认。
         * 仿真器替买家把这段等出来，平台那条链路的「受理/风控/锁汇」和「授权/入账」
         * 才会天然隔开几秒，而不是一百多毫秒全部跑完。
         */
        private int buyerPayMinMs = 900;
        private int buyerPayMaxMs = 1900;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isAuto() {
            return auto;
        }

        public void setAuto(boolean auto) {
            this.auto = auto;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public int getTickSeconds() {
            return tickSeconds;
        }

        public void setTickSeconds(int tickSeconds) {
            this.tickSeconds = tickSeconds;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public double getDomesticRatio() {
            return domesticRatio;
        }

        public void setDomesticRatio(double domesticRatio) {
            this.domesticRatio = domesticRatio;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }

        public String getSettleUsername() {
            return settleUsername;
        }

        public void setSettleUsername(String settleUsername) {
            this.settleUsername = settleUsername;
        }

        public String getSettlePassword() {
            return settlePassword;
        }

        public void setSettlePassword(String settlePassword) {
            this.settlePassword = settlePassword;
        }

        public String getLedgerUsername() {
            return ledgerUsername;
        }

        public void setLedgerUsername(String ledgerUsername) {
            this.ledgerUsername = ledgerUsername;
        }

        public String getLedgerPassword() {
            return ledgerPassword;
        }

        public void setLedgerPassword(String ledgerPassword) {
            this.ledgerPassword = ledgerPassword;
        }

        public int getSettleSeconds() {
            return settleSeconds;
        }

        public void setSettleSeconds(int settleSeconds) {
            this.settleSeconds = settleSeconds;
        }

        public int getBuyerPayMinMs() {
            return buyerPayMinMs;
        }

        public void setBuyerPayMinMs(int buyerPayMinMs) {
            this.buyerPayMinMs = buyerPayMinMs;
        }

        public int getBuyerPayMaxMs() {
            return buyerPayMaxMs;
        }

        public void setBuyerPayMaxMs(int buyerPayMaxMs) {
            this.buyerPayMaxMs = buyerPayMaxMs;
        }
    }
    public static class Account {
        /** 岗位别名：cashier / triage / doctor / pharmacist / lab / inspection / admin。 */
        private String role;
        /** 角色码（sys_role.role_code），留空则按别名映射。 */
        private String roleCode;
        private String username;
        private String password;
        /** 指定科室；留空则取该角色下第一个岗位。 */
        private Long deptId;

        public String getRole() {
            return role;
        }

        public void setRole(String role) {
            this.role = role;
        }

        public String getRoleCode() {
            return roleCode;
        }

        public void setRoleCode(String roleCode) {
            this.roleCode = roleCode;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }

        public Long getDeptId() {
            return deptId;
        }

        public void setDeptId(Long deptId) {
            this.deptId = deptId;
        }
    }

    /**
     * 门诊链路参数。号源不足时按这里的诊室与班次补排班，不依赖运维手工填变量池。
     */
    public static class Journey {
        /**
         * 门诊排班矩阵：一个科室 → 若干出诊单元（医生 × 诊室 × 号源）。
         *
         * <p>一个科室只有一个分诊护士账号、一个排班员账号的时代已经不够用：
         * 分诊护士是 data_scope=3（本科室）角色，跨科室分诊会被拒；
         * 医生叫号也只认本科室队列。所以「科室」必须是一等配置，而不是全局 dept-id 加一串医生。
         */
        private List<Dept> depts = new ArrayList<>();

        /** 当天要开诊的医生清单：一个科室多名医生，号源容量才够压测。为空时退回单医生配置。 */
        private List<Clinic> clinics = new ArrayList<>();

        /** 出诊科室（默认心血管内科）。 */
        private Long deptId = 19580005L;
        private String deptName = "心血管内科";
        /** 出诊医生：必须是该科室真实在岗的医生账号。 */
        private Long doctorId = 897001015L;
        private String doctorName = "施佳明";
        /** 诊室：启用状态的医生排班必须指定诊室，分诊台按诊室发号。 */
        private Long roomId = 8610000000000000005L;
        private String roomName = "消化内科一诊室";
        /** 班次：默认全天门诊 08:00-17:00。 */
        private Long shiftId = 890000000000000003L;
        /** 每个新排班放多少号：**一个半天**的量（上午 20 / 下午 20），全天班自动按 2 个半天 = 40 算。 */
        private int totalSource = 20;
        private String registFee = "5.00";
        private String diagnosisFee = "10.00";
        /** 可用号源少于这个数才补排班，避免每次启动都写库。 */
        private int lowWaterSource = 10;
        /** 排班窗口：从今天起往后铺几天（含今天）。真实门诊提前一周放号，挂号页才有未来号可选。 */
        private int scheduleDaysAhead = 7;
        /** 每个科室每天出诊医生数下限（按花名册轮转，不把全科医生一天排满）。 */
        private int scheduleDoctorsPerDeptMin = 2;
        /** 每个科室每天出诊医生数上限。 */
        private int scheduleDoctorsPerDeptMax = 4;
        /**
         * 一轮滚动补窗最多处理多少个「科室-日期」：补窗是写操作，一轮别把整个窗口一次刷完
         * （42 个科室 × 14 天 = 588 个组合，每轮做一小块，几分钟后自然补齐）。
         */
        private int scheduleTopUpMaxPerRound = 60;
        /** 处方用药：必须是药房有库存的普通药品（避开抗菌药，那个要处方权）。 */
        private Long drugId = -1L;
        /** 药名全称：药房库存查询只按药名过滤，没有按 drugId 查的口子，名字空着会查到别的药的批次。 */
        private String drugName = "";
        /** 开检验/检查的默认项目，-1 表示不开。 */
        private Long laboratoryItemId = -1L;
        private Long inspectionItemId = -1L;
        /** 医生签名 PIN：全库统一值，唯一出处 {@link SimSignPin#VALUE}（不要再写别的值）。 */
        private String signPin = SimSignPin.VALUE;
        /**
         * CA 认证中心地址（必须带 context-path）。HIS 提交的签名证书申请只在 CA 管理端审批签发，
         * CA 对外 API 不开放 approve/issue，所以仿真器要按真实账号登录 CA 把这一环走完。
         */
        private String caBaseUrl = "http://localhost:8092/ssl";
        /**
         * CA 审核员账号（APPROVER，格式「账号:口令」）。待审单由 CA 按积压最少自动分派给其中一人，
         * 每人只能批派给自己的单，所以列全部审核员、逐个尝试认领。
         */
        private List<String> caApprovers = new ArrayList<>();
        /** CA 操作员账号（OPERATOR，格式「账号:口令」）：对已批准的单执行签发。 */
        private String caOperator = "";
        /**
         * 每张证书「审核+签发」的最小间隔（毫秒）。CA 每张单要推 HIS 两次，
         * HIS 的回调限流是 30 次/分钟/IP，间隔小于 4 秒就会触发限流、证书回填不进来。
         */
        private long caIssueIntervalMs = 4500;
        /** 是否自动过 CA 审批：关掉只提交申请，留在 CA 后台等人工批。 */
        private boolean caAutoApprove = true;
        /**
         * 门诊量节奏：相邻两位患者的间隔（秒）。真实门诊一天几十个号，
         * 8:00-11:30 密集、下午稀疏，不是几十个并发刷进来的。
         */
        private int paceMinSeconds = 180;
        private int paceMaxSeconds = 600;
        /**
         * 复诊优先比例：每轮先按这个概率从「可复用患者池」里取老患者挂号。
         *
         * <p>取不到（池空）或概率落在新建档位时才建档，建档还受 new-patient-daily-cap 约束。
         * 这一条是「不许无限建患者」的总闸：仿真跑一天，涨的是就诊次，不是患者档案。
         */
        private double reuseRatio = 0.85;
        /**
         * 单个进程每天最多新建几个患者档案。0 = 不限。
         *
         * <p>患者池是进程内存，重启后为空，需要新建几个把池子撑起来；
         * 但绝不能回到「每秒建一个、建完就扔」——那样的档案永远没有就诊脉络。
         */
        private int newPatientDailyCap = 200;
        /**
         * 门诊当班看板：每个出诊单元（医生 × 班次）当天把号源用到几成。
         *
         * <p>门诊号的分配不再「谁近谁得」，而是先看今天谁出诊、每个班次该看多少人。
         * 80 表示 20 个号挂 16 个；配合 quota-floor，任何一个出诊的医生都不会整天挂零。
         */
        private int opdFillPercent = 80;
        /** 每个出诊单元当天至少挂出去多少号：10 个号是「这个医生真的在出诊」的下限。 */
        private int opdQuotaFloor = 10;
        /** 每个出诊单元当天最多按多少号做目标（不会超过 HIS 给这个班次的号源）。 */
        private int opdQuotaCeil = 20;
        /**
         * 配额到顶后的硬上限：超出患者最多再吃到号源的这一比例。
         *
         * <p>0.9 = 留 10% 空号，不再像以前那样顶到 100% 约满；目标使用率按科室热度档
         * （大科 70~90% / 普通 50~70% / 低频 20~40%）在 {@code DeptHeat} 区间内随机。
         */
        private double heatHardRatio = 0.9;
        /**
         * 按当天排班的目标号量自动配并发。
         *
         * <p>原来写死 42 个循环，一天只跑出 500-1000 人次，而全院当天 200 个出诊单元的号源是 4000+，
         * 于是「很多医生有班但一个号都没有」——不是分配不均，是人次根本不够摊。
         * 打开后按 目标号量 / 每人每天能跑几条 反推并发，保证一天能把排班铺满。
         */
        private boolean autoMatchLoad = true;
        /** 单个循环一天能走完几位患者（真实节奏下约 24 条/天，按实际耗时估）。 */
        private int perWorkerDaily = 18;
        /** 自动配并发的上限：HIS 单机能扛的量，超了会把它压出 5xx。 */
        private int maxAutoConcurrency = 180;
        /**
         * 启动时从 HIS 预载多少既有患者进复诊池。
         *
         * <p>原来池子只装本进程新建的 500 个患者，一天最多 700 人次就取空了——
         * 这就是「门诊量上不去」的真正闸口。真实门诊是靠存量患者反复就诊，不是每天新造几千份档案。
         */
        private int warmPatientCount = 2500;
        /** 同一患者一天最多看几次（上午看内科、下午看皮肤科是真实存在的，但不能无限次）。 */
        private int maxVisitsPerPatientPerDay = 2;
        /**
         * 门诊分诊护士按当天护理排班（unitType=2 门诊单元）的在岗表登录。
         *
         * <p>真实门诊「今天谁分诊」是排班排出来的，不是配置里写死一个人。
         * 查不到在岗表时退回配置的分诊护士，不影响链路。
         */
        private boolean triageRoster = true;
        /**
         * 门诊预约簿：给未来几天的出诊单元提前约号（regist_source=4-预约）。
         *
         * <p>真实的号七成是提前约走的；只在当天现场挂号，HIS 的预约看板永远是空的，
         * 排班也永远是「开了没人约」。开启后每天在后台铺一次，不占当天挂号链路。
         */
        private boolean appointBook = true;
        /** 预约提前几天（1=只约明天）。受 HIS 排班窗口约束，没开班的日期自然约不到。 */
        private int appointDaysAhead = 3;
        /** 每个出诊单元预置几个预约号：6 × 200 个单元 ≈ 1200 个/天，与三甲预约占比同量级。 */
        private int appointPerUnit = 6;
        /**
         * 启动时收口重复预约号：同一患者同一就诊日只留最早一张，多余号退号。
         * 一次性脏数据治理档，默认关闭；清完存量后保持关闭。
         */
        private boolean appointCleanup = false;
        /**
         * 预约到院率：约出去的号今天真来了几成。
         *
         * <p>预约簿只管「把未来几天的号约住」，到院这一环必须由当天链路接上：按这个比例从当天
         * {@code regist_status=1} 的预约号里抽一批，在原 registId/billId 上走缴费→签到→分诊→接诊→结诊→发药；
         * 没来的留给日终结转判爽约、作废一分未收的挂号费账单。
         * 写 0 就退回「只约不来」的老样子——号约了、人不到、钱不收，全积在待收费里。
         */
        private double arrivalRate = 0.8;
        /** 缴费方式里现金的占比，其余按收费台出码 + chaipay 扫码；两种都是收费台的真实收款动作。 */
        private double payCashRatio = 0.5;
        /**
         * 开诊前给缺分诊的科室补一班（用本科室护士长补今天的门诊白班，并提交+审核发布）。
         *
         * <p>门诊护理排班漏排时，那个科当天没有分诊护士：挂号能挂、签到没人接。
         * 补班是写操作，只补确实缺的科室，最多 readiness-seed-max-depts 个。
         */
        private boolean readinessSeedClinic = true;
        /** 单次开诊最多补几个科室。 */
        private int readinessSeedMaxDepts = 12;
        /**
         * 启动时先核对门诊护理排班，缺的按科室把本周铺满（用户口径：每天开机第一件事就是看谁今天有班）。
         *
         * <p>顺序是硬的：读今日出诊科室 → 读该科室门诊护理周表 → 今天一整天空着的科室，
         * 用本科室护士长把本周缺的天一次补齐（提交 + 科护士长/护理部主任审核发布）→ 再读当班表登分诊岗。
         * 只碰门诊单元，不动病区夜班。
         */
        private boolean opdNurseRoster = true;
        /** 启动这一轮最多铺几个科室的门诊周表（写操作，别把护理部接口打满）。 */
        private int opdNurseRosterMaxDepts = 60;
        /** 门诊周表「本周哪几天没人」后台补齐：今天先修好，其余日子异步补，不拖慢启动。 */
        private boolean opdNurseWeekFill = true;
        /** 门诊营业时段：这个区间之外不接诊，免得半夜还在造挂号。 */
        private String businessStart = "08:00";
        private String businessEnd = "17:00";
        /** 药房备药：可用库存低于该值就补一批，补多少由 restockQuantity 决定。 */
        private int stockMin = 20;
        private int restockQuantity = 200;
        /**
         * 药房库存水位巡检：每轮把药房在架品种的可用量与安全线比一遍，低于线的自动从药库调拨。
         * <p>链路里的备药只照顾「这张处方要用的一味药」，跑了半天没被开到的品种掉到零也没人管，
         * 这一条补的正是那个空档。
         */
        private boolean stockWatch = true;
        /** 巡检间隔（分钟）。 */
        private int stockWatchMinutes = 5;
        /** 药房安全线（最小库存单位）。真实医院按品种设高低储，这里先给一个全院默认值。 */
        private int stockSafeLine = 20;
        /** 补货目标 = 安全线 × 倍数（默认 3 倍），避免补完刚好又压线、下一轮再补。 */
        private int stockTargetFactor = 3;
        /** 一轮最多处置几个品种：一次把药库搬空、留痕刷屏都不好看。 */
        private int stockWatchMaxPerSweep = 5;
        /** 同一品种补货冷却（分钟）：防止来回刷调拨单。 */
        private int stockWatchCooldownMinutes = 30;
        /** 按品种名覆盖安全线，例如「维生素C片: 50」。 */
        private java.util.Map<String, Integer> stockWatchLines = new java.util.LinkedHashMap<>();

        /**
         * 采购需求巡检：每天扫一遍在库水位、近期消耗、批次效期与设备状态，
         * 只有真缺（撑不到覆盖天数 / 远期批次不足 / 报废停用）才下单，替代随机造采购单。
         */
        private boolean procurementWatch = true;
        /** 每天几点跑（HH:mm），默认凌晨药房交接班后。 */
        private String procurementWatchAt = "00:30";
        /** 进程刚起来时先等几分钟再跑首轮，避开岗位池还没登录的空窗。 */
        private int procurementStartupDelayMinutes = 3;
        /**
         * 设备维保巡检：每天由设备科把到了保养周期的在用设备登记一遍保养，
         * 让档案上的「下次维保日期」随真实动作往后推，而不是永远逾期。
         */
        private boolean maintainWatch = true;
        /** 每天几点跑（HH:mm），默认上午上班后设备科开始排期保养。 */
        private String maintainWatchAt = "07:30";
        /** 进程刚起来时先等几分钟再跑首轮，避开岗位池还没登录的空窗。 */
        private int maintainStartupDelayMinutes = 3;
        /** 覆盖天数：全院可用量撑不到这么多天就触发采购。 */
        private int procurementCoverDays = 7;
        /** 消耗速度的统计窗口（天）：按这段时间的发药/领用量算日均。 */
        private int procurementUsageDays = 7;
        /** 药品低储量（最低备货量）：补货目标不低于此值，触发仍按可用天数。 */
        private int procurementDrugSafeLine = 30;
        /** 一轮最多开几张采购单 / 每张最多几个品种：避免一次刷一屏单子。 */
        private int procurementMaxOrders = 3;
        private int procurementMaxLines = 8;
        /** 一轮最多给几个耗材品种建批入库。 */
        private int procurementConsumableMax = 6;
        /** 是否做到货入库：已审批的单隔天按到货处理（审核入库单 → 建批/加量）。 */
        private boolean procurementReceive = true;
        /** 同一品种下单/建批后的冷却（小时），防止每天重复开同一张单。 */
        private int procurementCooldownHours = 20;

        /**
         * 超时催办办理：每轮把池内医生名下「草稿超时」待办捞出来，由医生本人 token 调 HIS 办理接口
         * （门诊病历结诊 / 住院文书提交），办理动作与留痕都走 HIS 真实链路，仿真器只补「人来处理」这一环。
         */
        private boolean draftWatch = true;
        /** 催办巡检间隔（分钟）。 */
        private int draftWatchMinutes = 5;
        /** 一轮最多办理几份草稿：避免一次把积压全清掉、留痕刷屏。 */
        private int draftWatchMaxPerSweep = 5;
        /** 同一份草稿办理失败后的冷却（分钟）：别每轮都撞同一个报错。 */
        private int draftWatchCooldownMinutes = 30;

        /**
         * 员工签到仿真（仿真侧打卡器）：每轮读当天已发布的「上班」班次，到点用员工本人账号调 HIS
         * 自助打卡接口（/system/staffAttendance/myCheckIn|myCheckOut）。
         *
         * <p>演示环境没有考勤机，打卡这个物理动作由仿真代替员工刷；HIS 界面不放开卡按钮，
         * 「今日在岗」的到岗时间、出勤台账里的实到人数都是 HIS 真链路落的数据，HIS 侧不内置任何自动造数。
         */
        private boolean attendanceWatch = true;
        /** 打卡巡检间隔（分钟）：早班集中到岗时一轮打不完，下一轮接着打。 */
        private int attendanceWatchMinutes = 3;
        /** 提前多少分钟允许签到（真人到岗的提前量）。 */
        private int attendanceCheckInLeadMinutes = 10;
        /** 一轮最多打几张卡：每个员工一次登录，是这里最贵的一步，别一次把全院打成雪崩。 */
        private int attendanceWatchMaxPerTick = 40;
        /**
         * 漏卡补登：有排班记录就该有人到岗——当天班次已经过点（仿真当天启动晚、中间停了半天）
         * 又没签到记录的，补一次「签到 + 立即签退」，把出勤台账上的「未回填」清掉。
         * 只补当天；昨天的夜班只补签退，不补签到（补签会把到岗记到昨天，等于改写历史）。
         */
        private boolean attendanceBackfillMissed = true;

        /** 就诊超时接管开关：叫号后超过阈值仍挂「就诊中」的中断单，由仿真补科室对口病历强结诊。 */
        private boolean staleConsultWatch = true;
        /** 就诊超时阈值（分钟）：必须大于问诊 dwell 上限（20 分钟），避免抢正常刚看完的单。 */
        private int staleConsultMinutes = 25;
        /** 超时接管扫描间隔（分钟）。 */
        private int staleWatchIntervalMinutes = 1;
        /** 一轮最多强结诊几张：限量消化，避免重启瞬间批量生成病历。 */
        private int staleWatchMaxPerSweep = 5;
        /** 同一张单接管失败后的冷却（分钟）。 */
        private int staleWatchCooldownMinutes = 30;
        /** 是否接管本进程启动前就已滞留的历史单；false 时只处理启动后新产生的超时单。 */
        private boolean staleHandleBacklog = true;

        /**
         * 危急值闭环办理：每轮把 HIS 里待接收/已接收未处置的危急值捞出来，由池内临床持权账号真实调
         * 接收与处置接口闭环，待办闭环由 HIS 落账。观察台只读，不暴露手动按钮。
         */
        private boolean criticalValueWatch = true;
        /** 危急值巡检间隔（分钟）。 */
        private int criticalValueWatchMinutes = 5;
        /** 一轮最多处置几条：积压慢慢消化，避免一次清空刷屏。 */
        private int criticalValueWatchMaxPerSweep = 5;
        /** 同一条危急值办理失败后的冷却（分钟）。 */
        private int criticalValueWatchCooldownMinutes = 30;
        /**
         * 检验结果里的危急值占比（0~1，0 = 不产生）：录结果时命中「检验明细配了危急值阈值」的项目，
         * 按此概率把结果写成越过阈值，由 HIS 自己判定并登记危急值。
         */
        private double labCriticalRate = 0.2;

        /**
         * 设备告警处理（设备告警中心人工闭环）：每轮把 HIS 里待处理（handledFlag=0）的设备告警捞出来，
         * 由池内设备科岗位账号真实调 /iot/event/handle 接口确认处理/忽略，处理人由 HIS 按登录人落账。
         */
        private boolean deviceAlarmWatch = true;
        /** 设备告警巡检间隔（秒）。 */
        private int deviceAlarmWatchSeconds = 20;
        /** 一轮最多处理几条：积压慢慢消化，避免一次清空刷屏。 */
        private int deviceAlarmWatchMaxPerSweep = 10;
        /** 同一条告警办理失败后的冷却（秒）。 */
        private int deviceAlarmWatchCooldownSeconds = 120;

        /** 进程起来自动开启门诊链路（默认开）：排班、挂号、接诊不断档，不用上看板点。 */
        private boolean autoStart = true;
        /** 门诊链路并发：>1 走压测节奏（每位患者走完立刻接下一个），=1 按门诊来诊间隔排队。 */
        private int autoConcurrency = 4;

        /**
         * 真实节奏开关。
         *
         * <p>打开后每条动线在各站点按「人工耗时」停一停：窗口排队、等叫号、医生问诊都要时间，
         * 患者不是瞬移的。关掉就是压测档——一个人 2 秒走完全程，造出来的数据密度现实里不可能出现。
         */
        private boolean realistic = false;
        /** 各站点停留秒数，键=站点，值=[最小, 最大]，按真实门诊耗时给。 */
        private java.util.Map<String, java.util.List<Integer>> dwellSeconds = new java.util.LinkedHashMap<>();

        public boolean isRealistic() { return realistic; }
        public void setRealistic(boolean realistic) { this.realistic = realistic; }
        public java.util.Map<String, java.util.List<Integer>> getDwellSeconds() { return dwellSeconds; }
        public void setDwellSeconds(java.util.Map<String, java.util.List<Integer>> dwellSeconds) {
            this.dwellSeconds = dwellSeconds;
        }

        public boolean isAutoStart() { return autoStart; }
        public void setAutoStart(boolean autoStart) { this.autoStart = autoStart; }
        public int getAutoConcurrency() { return autoConcurrency; }
        public void setAutoConcurrency(int autoConcurrency) { this.autoConcurrency = autoConcurrency; }
        public List<Clinic> getClinics() { return clinics; }
        public void setClinics(List<Clinic> clinics) { this.clinics = clinics; }

        public Long getDeptId() {
            return deptId;
        }

        public void setDeptId(Long deptId) {
            this.deptId = deptId;
        }

        public String getDeptName() {
            return deptName;
        }

        public void setDeptName(String deptName) {
            this.deptName = deptName;
        }

        public Long getDoctorId() {
            return doctorId;
        }

        public void setDoctorId(Long doctorId) {
            this.doctorId = doctorId;
        }

        public String getDoctorName() {
            return doctorName;
        }

        public void setDoctorName(String doctorName) {
            this.doctorName = doctorName;
        }

        public Long getRoomId() {
            return roomId;
        }

        public void setRoomId(Long roomId) {
            this.roomId = roomId;
        }

        public String getRoomName() {
            return roomName;
        }

        public void setRoomName(String roomName) {
            this.roomName = roomName;
        }

        public Long getShiftId() {
            return shiftId;
        }

        public void setShiftId(Long shiftId) {
            this.shiftId = shiftId;
        }

        public int getTotalSource() {
            return totalSource;
        }

        public void setTotalSource(int totalSource) {
            this.totalSource = totalSource;
        }

        public String getRegistFee() {
            return registFee;
        }

        public void setRegistFee(String registFee) {
            this.registFee = registFee;
        }

        public String getDiagnosisFee() {
            return diagnosisFee;
        }

        public void setDiagnosisFee(String diagnosisFee) {
            this.diagnosisFee = diagnosisFee;
        }

        public int getLowWaterSource() {
            return lowWaterSource;
        }

        public void setLowWaterSource(int lowWaterSource) {
            this.lowWaterSource = lowWaterSource;
        }

        public int getScheduleDaysAhead() {
            return scheduleDaysAhead;
        }

        public void setScheduleDaysAhead(int scheduleDaysAhead) {
            this.scheduleDaysAhead = scheduleDaysAhead;
        }

        public int getScheduleDoctorsPerDeptMin() {
            return scheduleDoctorsPerDeptMin;
        }

        public void setScheduleDoctorsPerDeptMin(int scheduleDoctorsPerDeptMin) {
            this.scheduleDoctorsPerDeptMin = scheduleDoctorsPerDeptMin;
        }

        public int getScheduleDoctorsPerDeptMax() {
            return scheduleDoctorsPerDeptMax;
        }

        public void setScheduleDoctorsPerDeptMax(int scheduleDoctorsPerDeptMax) {
            this.scheduleDoctorsPerDeptMax = scheduleDoctorsPerDeptMax;
        }

        public int getScheduleTopUpMaxPerRound() {
            return scheduleTopUpMaxPerRound;
        }

        public void setScheduleTopUpMaxPerRound(int scheduleTopUpMaxPerRound) {
            this.scheduleTopUpMaxPerRound = scheduleTopUpMaxPerRound;
        }

        public int getPaceMinSeconds() {
            return paceMinSeconds;
        }

        public void setPaceMinSeconds(int paceMinSeconds) {
            this.paceMinSeconds = paceMinSeconds;
        }

        public int getPaceMaxSeconds() {
            return paceMaxSeconds;
        }

        public void setPaceMaxSeconds(int paceMaxSeconds) {
            this.paceMaxSeconds = paceMaxSeconds;
        }

        public double getReuseRatio() {
            return reuseRatio;
        }

        public void setReuseRatio(double reuseRatio) {
            this.reuseRatio = reuseRatio;
        }

        public int getNewPatientDailyCap() {
            return newPatientDailyCap;
        }

        public void setNewPatientDailyCap(int newPatientDailyCap) {
            this.newPatientDailyCap = newPatientDailyCap;
        }

        public int getOpdFillPercent() {
            return opdFillPercent;
        }

        public void setOpdFillPercent(int opdFillPercent) {
            this.opdFillPercent = opdFillPercent;
        }

        public int getOpdQuotaFloor() {
            return opdQuotaFloor;
        }

        public void setOpdQuotaFloor(int opdQuotaFloor) {
            this.opdQuotaFloor = opdQuotaFloor;
        }

        public int getOpdQuotaCeil() {
            return opdQuotaCeil;
        }

        public void setOpdQuotaCeil(int opdQuotaCeil) {
            this.opdQuotaCeil = opdQuotaCeil;
        }

        public double getHeatHardRatio() {
            return heatHardRatio;
        }

        public void setHeatHardRatio(double heatHardRatio) {
            this.heatHardRatio = heatHardRatio;
        }

        public boolean isAutoMatchLoad() {
            return autoMatchLoad;
        }

        public void setAutoMatchLoad(boolean autoMatchLoad) {
            this.autoMatchLoad = autoMatchLoad;
        }

        public int getPerWorkerDaily() {
            return perWorkerDaily;
        }

        public void setPerWorkerDaily(int perWorkerDaily) {
            this.perWorkerDaily = perWorkerDaily;
        }

        public int getMaxAutoConcurrency() {
            return maxAutoConcurrency;
        }

        public void setMaxAutoConcurrency(int maxAutoConcurrency) {
            this.maxAutoConcurrency = maxAutoConcurrency;
        }

        public int getWarmPatientCount() {
            return warmPatientCount;
        }

        public void setWarmPatientCount(int warmPatientCount) {
            this.warmPatientCount = warmPatientCount;
        }

        public int getMaxVisitsPerPatientPerDay() {
            return maxVisitsPerPatientPerDay;
        }

        public void setMaxVisitsPerPatientPerDay(int maxVisitsPerPatientPerDay) {
            this.maxVisitsPerPatientPerDay = maxVisitsPerPatientPerDay;
        }

        public boolean isTriageRoster() {
            return triageRoster;
        }

        public void setTriageRoster(boolean triageRoster) {
            this.triageRoster = triageRoster;
        }

        public boolean isAppointBook() {
            return appointBook;
        }

        public void setAppointBook(boolean appointBook) {
            this.appointBook = appointBook;
        }

        public int getAppointDaysAhead() {
            return appointDaysAhead;
        }

        public void setAppointDaysAhead(int appointDaysAhead) {
            this.appointDaysAhead = appointDaysAhead;
        }

        public int getAppointPerUnit() {
            return appointPerUnit;
        }

        public void setAppointPerUnit(int appointPerUnit) {
            this.appointPerUnit = appointPerUnit;
        }

        public boolean isAppointCleanup() {
            return appointCleanup;
        }

        public void setAppointCleanup(boolean appointCleanup) {
            this.appointCleanup = appointCleanup;
        }

        public double getArrivalRate() {
            return arrivalRate;
        }

        public void setArrivalRate(double arrivalRate) {
            this.arrivalRate = arrivalRate;
        }

        public double getPayCashRatio() {
            return payCashRatio;
        }

        public void setPayCashRatio(double payCashRatio) {
            this.payCashRatio = payCashRatio;
        }

        public boolean isReadinessSeedClinic() {
            return readinessSeedClinic;
        }

        public void setReadinessSeedClinic(boolean readinessSeedClinic) {
            this.readinessSeedClinic = readinessSeedClinic;
        }

        public int getReadinessSeedMaxDepts() {
            return readinessSeedMaxDepts;
        }

        public void setReadinessSeedMaxDepts(int readinessSeedMaxDepts) {
            this.readinessSeedMaxDepts = readinessSeedMaxDepts;
        }

        public boolean isOpdNurseRoster() {
            return opdNurseRoster;
        }

        public void setOpdNurseRoster(boolean opdNurseRoster) {
            this.opdNurseRoster = opdNurseRoster;
        }

        public int getOpdNurseRosterMaxDepts() {
            return opdNurseRosterMaxDepts;
        }

        public void setOpdNurseRosterMaxDepts(int opdNurseRosterMaxDepts) {
            this.opdNurseRosterMaxDepts = opdNurseRosterMaxDepts;
        }

        public boolean isOpdNurseWeekFill() {
            return opdNurseWeekFill;
        }

        public void setOpdNurseWeekFill(boolean opdNurseWeekFill) {
            this.opdNurseWeekFill = opdNurseWeekFill;
        }

        public String getBusinessStart() {
            return businessStart;
        }

        public void setBusinessStart(String businessStart) {
            this.businessStart = businessStart;
        }

        public String getBusinessEnd() {
            return businessEnd;
        }

        public void setBusinessEnd(String businessEnd) {
            this.businessEnd = businessEnd;
        }

        public int getStockMin() {
            return stockMin;
        }

        public void setStockMin(int stockMin) {
            this.stockMin = stockMin;
        }

        public int getRestockQuantity() {
            return restockQuantity;
        }

        public void setRestockQuantity(int restockQuantity) {
            this.restockQuantity = restockQuantity;
        }

        public boolean isStockWatch() {
            return stockWatch;
        }

        public void setStockWatch(boolean stockWatch) {
            this.stockWatch = stockWatch;
        }

        public int getStockWatchMinutes() {
            return stockWatchMinutes;
        }

        public void setStockWatchMinutes(int stockWatchMinutes) {
            this.stockWatchMinutes = stockWatchMinutes;
        }

        public int getStockSafeLine() {
            return stockSafeLine;
        }

        public void setStockSafeLine(int stockSafeLine) {
            this.stockSafeLine = stockSafeLine;
        }

        public int getStockTargetFactor() {
            return stockTargetFactor;
        }

        public void setStockTargetFactor(int stockTargetFactor) {
            this.stockTargetFactor = stockTargetFactor;
        }

        public int getStockWatchMaxPerSweep() {
            return stockWatchMaxPerSweep;
        }

        public void setStockWatchMaxPerSweep(int stockWatchMaxPerSweep) {
            this.stockWatchMaxPerSweep = stockWatchMaxPerSweep;
        }

        public int getStockWatchCooldownMinutes() {
            return stockWatchCooldownMinutes;
        }

        public void setStockWatchCooldownMinutes(int stockWatchCooldownMinutes) {
            this.stockWatchCooldownMinutes = stockWatchCooldownMinutes;
        }

        public java.util.Map<String, Integer> getStockWatchLines() {
            return stockWatchLines;
        }

        public void setStockWatchLines(java.util.Map<String, Integer> stockWatchLines) {
            this.stockWatchLines = stockWatchLines;
        }

        public boolean isProcurementWatch() { return procurementWatch; }

        public boolean isMaintainWatch() { return maintainWatch; }

        public String getMaintainWatchAt() { return maintainWatchAt; }

        public int getMaintainStartupDelayMinutes() { return maintainStartupDelayMinutes; }

        public void setProcurementWatch(boolean procurementWatch) { this.procurementWatch = procurementWatch; }

        public String getProcurementWatchAt() { return procurementWatchAt; }

        public void setProcurementWatchAt(String procurementWatchAt) { this.procurementWatchAt = procurementWatchAt; }

        public int getProcurementStartupDelayMinutes() { return procurementStartupDelayMinutes; }

        public void setProcurementStartupDelayMinutes(int v) { this.procurementStartupDelayMinutes = v; }

        public int getProcurementCoverDays() { return procurementCoverDays; }

        public void setProcurementCoverDays(int procurementCoverDays) { this.procurementCoverDays = procurementCoverDays; }

        public int getProcurementUsageDays() { return procurementUsageDays; }

        public void setProcurementUsageDays(int procurementUsageDays) { this.procurementUsageDays = procurementUsageDays; }

        public int getProcurementDrugSafeLine() { return procurementDrugSafeLine; }

        public void setProcurementDrugSafeLine(int procurementDrugSafeLine) { this.procurementDrugSafeLine = procurementDrugSafeLine; }

        public int getProcurementMaxOrders() { return procurementMaxOrders; }

        public void setProcurementMaxOrders(int procurementMaxOrders) { this.procurementMaxOrders = procurementMaxOrders; }

        public int getProcurementMaxLines() { return procurementMaxLines; }

        public void setProcurementMaxLines(int procurementMaxLines) { this.procurementMaxLines = procurementMaxLines; }

        public int getProcurementConsumableMax() { return procurementConsumableMax; }

        public void setProcurementConsumableMax(int procurementConsumableMax) { this.procurementConsumableMax = procurementConsumableMax; }

        public boolean isProcurementReceive() { return procurementReceive; }

        public void setProcurementReceive(boolean procurementReceive) { this.procurementReceive = procurementReceive; }

        public int getProcurementCooldownHours() { return procurementCooldownHours; }

        public void setProcurementCooldownHours(int procurementCooldownHours) { this.procurementCooldownHours = procurementCooldownHours; }

        public boolean isDraftWatch() { return draftWatch; }

        public void setDraftWatch(boolean draftWatch) { this.draftWatch = draftWatch; }

        public int getDraftWatchMinutes() { return draftWatchMinutes; }

        public void setDraftWatchMinutes(int draftWatchMinutes) { this.draftWatchMinutes = draftWatchMinutes; }

        public int getDraftWatchMaxPerSweep() { return draftWatchMaxPerSweep; }

        public void setDraftWatchMaxPerSweep(int draftWatchMaxPerSweep) { this.draftWatchMaxPerSweep = draftWatchMaxPerSweep; }

        public int getDraftWatchCooldownMinutes() { return draftWatchCooldownMinutes; }

        public void setDraftWatchCooldownMinutes(int draftWatchCooldownMinutes) { this.draftWatchCooldownMinutes = draftWatchCooldownMinutes; }

        public boolean isAttendanceWatch() { return attendanceWatch; }

        public void setAttendanceWatch(boolean attendanceWatch) { this.attendanceWatch = attendanceWatch; }

        public int getAttendanceWatchMinutes() { return attendanceWatchMinutes; }

        public void setAttendanceWatchMinutes(int attendanceWatchMinutes) { this.attendanceWatchMinutes = attendanceWatchMinutes; }

        public int getAttendanceCheckInLeadMinutes() { return attendanceCheckInLeadMinutes; }

        public void setAttendanceCheckInLeadMinutes(int attendanceCheckInLeadMinutes) { this.attendanceCheckInLeadMinutes = attendanceCheckInLeadMinutes; }

        public int getAttendanceWatchMaxPerTick() { return attendanceWatchMaxPerTick; }

        public void setAttendanceWatchMaxPerTick(int attendanceWatchMaxPerTick) { this.attendanceWatchMaxPerTick = attendanceWatchMaxPerTick; }
        public boolean isAttendanceBackfillMissed() { return attendanceBackfillMissed; }
        public void setAttendanceBackfillMissed(boolean attendanceBackfillMissed) { this.attendanceBackfillMissed = attendanceBackfillMissed; }

        public boolean isStaleConsultWatch() { return staleConsultWatch; }

        public void setStaleConsultWatch(boolean staleConsultWatch) { this.staleConsultWatch = staleConsultWatch; }

        public int getStaleConsultMinutes() { return staleConsultMinutes; }

        public void setStaleConsultMinutes(int staleConsultMinutes) { this.staleConsultMinutes = staleConsultMinutes; }

        public int getStaleWatchIntervalMinutes() { return staleWatchIntervalMinutes; }

        public void setStaleWatchIntervalMinutes(int staleWatchIntervalMinutes) { this.staleWatchIntervalMinutes = staleWatchIntervalMinutes; }

        public int getStaleWatchMaxPerSweep() { return staleWatchMaxPerSweep; }

        public void setStaleWatchMaxPerSweep(int staleWatchMaxPerSweep) { this.staleWatchMaxPerSweep = staleWatchMaxPerSweep; }

        public int getStaleWatchCooldownMinutes() { return staleWatchCooldownMinutes; }

        public void setStaleWatchCooldownMinutes(int staleWatchCooldownMinutes) { this.staleWatchCooldownMinutes = staleWatchCooldownMinutes; }

        public boolean isStaleHandleBacklog() { return staleHandleBacklog; }

        public void setStaleHandleBacklog(boolean staleHandleBacklog) { this.staleHandleBacklog = staleHandleBacklog; }

        public boolean isCriticalValueWatch() { return criticalValueWatch; }

        public void setCriticalValueWatch(boolean criticalValueWatch) { this.criticalValueWatch = criticalValueWatch; }

        public int getCriticalValueWatchMinutes() { return criticalValueWatchMinutes; }

        public void setCriticalValueWatchMinutes(int criticalValueWatchMinutes) { this.criticalValueWatchMinutes = criticalValueWatchMinutes; }

        public int getCriticalValueWatchMaxPerSweep() { return criticalValueWatchMaxPerSweep; }

        public void setCriticalValueWatchMaxPerSweep(int criticalValueWatchMaxPerSweep) { this.criticalValueWatchMaxPerSweep = criticalValueWatchMaxPerSweep; }

        public int getCriticalValueWatchCooldownMinutes() { return criticalValueWatchCooldownMinutes; }

        public void setCriticalValueWatchCooldownMinutes(int criticalValueWatchCooldownMinutes) { this.criticalValueWatchCooldownMinutes = criticalValueWatchCooldownMinutes; }

        public double getLabCriticalRate() { return labCriticalRate; }

        public void setLabCriticalRate(double labCriticalRate) { this.labCriticalRate = labCriticalRate; }

        public boolean isDeviceAlarmWatch() { return deviceAlarmWatch; }

        public void setDeviceAlarmWatch(boolean deviceAlarmWatch) { this.deviceAlarmWatch = deviceAlarmWatch; }

        public int getDeviceAlarmWatchSeconds() { return deviceAlarmWatchSeconds; }

        public void setDeviceAlarmWatchSeconds(int deviceAlarmWatchSeconds) { this.deviceAlarmWatchSeconds = deviceAlarmWatchSeconds; }

        public int getDeviceAlarmWatchMaxPerSweep() { return deviceAlarmWatchMaxPerSweep; }

        public void setDeviceAlarmWatchMaxPerSweep(int deviceAlarmWatchMaxPerSweep) { this.deviceAlarmWatchMaxPerSweep = deviceAlarmWatchMaxPerSweep; }

        public int getDeviceAlarmWatchCooldownSeconds() { return deviceAlarmWatchCooldownSeconds; }

        public void setDeviceAlarmWatchCooldownSeconds(int deviceAlarmWatchCooldownSeconds) { this.deviceAlarmWatchCooldownSeconds = deviceAlarmWatchCooldownSeconds; }

        public Long getDrugId() {
            return drugId;
        }

        public void setDrugId(Long drugId) {
            this.drugId = drugId;
        }

        public String getDrugName() {
            return drugName;
        }

        public void setDrugName(String drugName) {
            this.drugName = drugName;
        }

        public Long getLaboratoryItemId() {
            return laboratoryItemId;
        }

        public void setLaboratoryItemId(Long laboratoryItemId) {
            this.laboratoryItemId = laboratoryItemId;
        }

        public String getSignPin() { return signPin; }

        public String getCaBaseUrl() { return caBaseUrl; }

        public void setCaBaseUrl(String caBaseUrl) { this.caBaseUrl = caBaseUrl; }

        public List<String> getCaApprovers() { return caApprovers; }

        public void setCaApprovers(List<String> caApprovers) { this.caApprovers = caApprovers; }

        public String getCaOperator() { return caOperator; }

        public void setCaOperator(String caOperator) { this.caOperator = caOperator; }

        public long getCaIssueIntervalMs() { return caIssueIntervalMs; }

        public void setCaIssueIntervalMs(long caIssueIntervalMs) { this.caIssueIntervalMs = caIssueIntervalMs; }

        public boolean isCaAutoApprove() { return caAutoApprove; }

        public void setCaAutoApprove(boolean caAutoApprove) { this.caAutoApprove = caAutoApprove; }

        public static class Clinic {
            /** 所属科室；写在 depts[].clinics 下时可省略，继承科室。 */
            private Long deptId;
            private String deptName;
            private Long doctorId;
            private String doctorName;
            /** 该医生的登录账号（口令与全局一致）：一个科室要能独立叫号，医生会话必须按科室各有一条。 */
            private String username;
            private Long roomId;
            private String roomName;
            private Integer totalSource;
            public Long getDeptId() { return deptId; }
            public void setDeptId(Long deptId) { this.deptId = deptId; }
            public String getDeptName() { return deptName; }
            public void setDeptName(String deptName) { this.deptName = deptName; }
            public String getUsername() { return username; }
            public void setUsername(String username) { this.username = username; }
            public Long getDoctorId() { return doctorId; }
            public void setDoctorId(Long doctorId) { this.doctorId = doctorId; }
            public String getDoctorName() { return doctorName; }
            public void setDoctorName(String doctorName) { this.doctorName = doctorName; }
            public Long getRoomId() { return roomId; }
            public void setRoomId(Long roomId) { this.roomId = roomId; }
            public String getRoomName() { return roomName; }
            public void setRoomName(String roomName) { this.roomName = roomName; }
            public Integer getTotalSource() { return totalSource; }
            public void setTotalSource(Integer totalSource) { this.totalSource = totalSource; }
        }

        /**
         * 一个开诊科室：科室主数据 + 本科室分诊护士 + 出诊单元。
         *
         * <p>分诊护士（10020）与医生（10013）都是 data_scope=3，只能在本科室作业；
         * 因此「科室一多」时，账号也必须按科室成组配置，不能用全院账号顶。
         */
        public static class Dept {
            private Long id;
            private String name;
            /** 本科室门诊分诊护士的登录账号：签到与分诊要它。 */
            private String triageUsername;
            /**
             * 本科室排班员的登录账号：开当天的门诊班要它。
             *
             * <p>HIS 的「科室排班员」是 data_scope=3（本科室），拿一名心内科排班员去给呼吸内科
             * 建班会被服务端判「科室不在当前岗位的数据范围内」，所以矩阵里每个科室都得有自己的
             * 排班员岗位。留空 = 该科不自动开班（不拿别科账号顶，免得造出越权数据）。
             */
            private String schedulerUsername;
            private List<Clinic> clinics = new ArrayList<>();

            public Long getId() { return id; }
            public void setId(Long id) { this.id = id; }
            public String getName() { return name; }
            public void setName(String name) { this.name = name; }
            public String getTriageUsername() { return triageUsername; }
            public void setTriageUsername(String triageUsername) { this.triageUsername = triageUsername; }
            public String getSchedulerUsername() { return schedulerUsername; }
            public void setSchedulerUsername(String schedulerUsername) { this.schedulerUsername = schedulerUsername; }
            public List<Clinic> getClinics() { return clinics; }
            public void setClinics(List<Clinic> clinics) { this.clinics = clinics; }
        }

        public List<Dept> getDepts() { return depts; }
        public void setDepts(List<Dept> depts) { this.depts = depts; }
    public void setSignPin(String signPin) { this.signPin = SimSignPin.of(signPin); }

        /** 轮换 PIN 时填上一版，用于把已改过的证书再改到新值；默认空。 */
        private String previousSignPin = "";
        public String getPreviousSignPin() { return previousSignPin; }
        public void setPreviousSignPin(String previousSignPin) { this.previousSignPin = previousSignPin; }
    public Long getInspectionItemId() {
            return inspectionItemId;
        }

        public void setInspectionItemId(Long inspectionItemId) {
            this.inspectionItemId = inspectionItemId;
        }
    }

    /**
     * 医保局端（CSMIS）对接参数。
     *
     * <p>医保个人账户在医保局端，HIS 只存「费别 + 医保号」，所以新患者要能刷个账，
     * 必须先在医保侧有参保档案。这里连的是 csmis 管理端（明文接口 + 国密口令登录）。
     */
    public static class Insurance {
        /** 总开关：关掉就退回纯自费造数。 */
        private boolean enabled = true;
        /** 医保局端地址（csmis 的 /mss context-path）。 */
        private String baseUrl = "http://localhost:8090/mss";
        /** 参保登记用的医保经办账号。 */
        private String username = "admin";
        private String password = "admin123";
        /**
         * 新患者随机参保概率（0~1）：抽中的才在医保侧开户并回写 HIS 费别/医保号，
         * 未抽中的按自费建档、不在医保侧建账户。真实人群本就有一部分无医保。
         */
        private double insuredRatio = 0.70;
        /** 职工医保占比（仅在已决定参保的人里拆分），剩下的按居民医保登记（居民个账为 0，只有统筹）。 */
        private double employeeRatio = 0.65;
        /**
         * 已参保人群里商业医疗保险占比（HIS 费别 0-商业医疗保险）：不进医保统筹、无个账，
         * 登记到医保侧只为让 HIS 结算能核到参保档案并按「商业医疗保险」费别出账。
         */
        private double commercialRatio = 0.12;
        /** 已参保人群里公费医疗占比（HIS 费别 4-公费医疗）：无个账，按公费政策报销。 */
        private double freeMedicalRatio = 0.08;
        /** 职工个账开户初始余额区间（元）；居民/公费/商业恒为 0。 */
        private int employeeAccountMin = 1500;
        private int employeeAccountMax = 8000;
        /** 参保地。 */
        private String region = "长沙市";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }

        public double getInsuredRatio() {
            return insuredRatio;
        }

        public void setInsuredRatio(double insuredRatio) {
            this.insuredRatio = insuredRatio;
        }

        public double getEmployeeRatio() {
            return employeeRatio;
        }

        public void setEmployeeRatio(double employeeRatio) {
            this.employeeRatio = employeeRatio;
        }

        public double getCommercialRatio() {
            return commercialRatio;
        }

        public void setCommercialRatio(double commercialRatio) {
            this.commercialRatio = commercialRatio;
        }

        public double getFreeMedicalRatio() {
            return freeMedicalRatio;
        }

        public void setFreeMedicalRatio(double freeMedicalRatio) {
            this.freeMedicalRatio = freeMedicalRatio;
        }

        public int getEmployeeAccountMin() {
            return employeeAccountMin;
        }

        public void setEmployeeAccountMin(int employeeAccountMin) {
            this.employeeAccountMin = employeeAccountMin;
        }

        public int getEmployeeAccountMax() {
            return employeeAccountMax;
        }

        public void setEmployeeAccountMax(int employeeAccountMax) {
            this.employeeAccountMax = employeeAccountMax;
        }

        public String getRegion() {
            return region;
        }

        public void setRegion(String region) {
            this.region = region;
        }
    }

    /**
     * 门诊输液室（M10）仿真参数。
     *
     * <p>真实门诊输液是「护士站一直在收人」：隔几分钟来一个，坐下输 1~3 小时，中途巡视几次，
     * 拔针后座位立刻被下一位占用。这里按这个节奏跑，座位数由 HIS 台账决定（biz_infusion_seat），
     * 座位满了就在候座队列里等——不是硬塞。
     */
    public static class Infusion {
        /** 随进程自动开门诊输液（默认关：先让门诊主链路跑起来，输液室按需启动）。 */
        private boolean autoStart = false;
        /** 输液室护理单元（门诊部下「门诊输液室」）：护士按本科室执业，HIS 按科室数据范围校验。 */
        private Long nurseDeptId = 19580114L;
        /**
         * 输液患者的挂号科室（输液室归口的临床出诊科室，默认心血管内科 19580005）。
         *
         * <p>输液室本身是护理单元（dept_type=5），不产出诊号源，挂号挂在它名下必然「当天没有可用号源」。
         * 真实医院也是「先挂临床科室的号 → 医生开静滴处方 → 缴费 → 到输液室执行」，
         * 所以挂号/分诊/开方都走 clinicDeptId，只有接单/分座/输注这些站内动作走 nurseDeptId。
         */
        private Long clinicDeptId = 19580005L;
        /** 接单/签到/分座的护士账号（角色 10056 门诊输液护士，需 medtech:infusion:*）。 */
        private String nurseUsername = "shiqiyun";
        /** 治疗项目关键字：按「静脉输液(每组)」解析项目 ID，不写死价表主键。 */
        private String treatmentItemKeyword = "静脉输液";
        private Long treatmentItemId = 400003L;
        /** 是否连治疗申请与治疗费一起造：关掉就只造输液单（不需要挂号）。 */
        private boolean withTreatment = true;

        /** 到院间隔（秒，区间随机）；按 time-scale 等比压缩。 */
        private int arrivalMinSeconds = 420;
        private int arrivalMaxSeconds = 840;
        /** 单次输液时长（分钟，区间随机）。 */
        private int durationMinMinutes = 60;
        private int durationMaxMinutes = 180;
        /**
         * 时间倍速：1=真实时间；10=输液 1~3 小时压缩成 6~18 分钟。
         * 皮试观察窗是 HIS 服务端按真实时钟卡的（15 分钟），倍速 >2 时自动跳过皮试。
         */
        private double timeScale = 1.0;
        /** 巡视间隔（分钟，区间随机），按倍速压缩。 */
        private int roundMinMinutes = 15;
        private int roundMaxMinutes = 30;
        /** 需要皮试的比例（青霉素类药）；皮试阳性比例（阳性自动取消并释放座位）。 */
        private double skinTestRatio = 0.12;
        private double skinTestPositiveRatio = 0.05;
        /** 不良反应、中途取消（转住院/患者要求停止）的发生比例。 */
        private double adverseRatio = 0.02;
        private double cancelRatio = 0.02;
        /** 同时候座上限：座位满了还继续收人会把内存里的队列堆成山，超过就先不收。 */
        private int maxWaiting = 8;
        /** 等空座的最长时间（分钟）：超时放弃本次收治，避免患者线程挂死。 */
        private int maxSeatWaitMinutes = 30;
        /** 门诊时段：夜间不造门诊输液号（急诊输液不在 M10 范围）。 */
        private String businessStart = "08:00";
        private String businessEnd = "21:00";
        /** 输液药品池：名称、是否皮试、液体量(ml)、滴速(滴/分)。 */
        private List<Drug> drugs = new ArrayList<>(List.of(
                new Drug("0.9%氯化钠注射液 250ml + 注射用头孢曲松钠 2g", false, 250, 60),
                new Drug("5%葡萄糖注射液 250ml + 维生素C注射液 2g", false, 250, 50),
                new Drug("0.9%氯化钠注射液 100ml + 注射用青霉素钠 80万U", true, 100, 45),
                new Drug("复方氯化钠注射液 500ml", false, 500, 70),
                new Drug("0.9%氯化钠注射液 250ml + 注射用奥美拉唑钠 40mg", false, 250, 55),
                new Drug("甘露醇注射液 250ml", false, 250, 80)));

        public boolean isAutoStart() { return autoStart; }
        public void setAutoStart(boolean autoStart) { this.autoStart = autoStart; }
        public Long getNurseDeptId() { return nurseDeptId; }
        public void setNurseDeptId(Long nurseDeptId) { this.nurseDeptId = nurseDeptId; }
        public Long getClinicDeptId() { return clinicDeptId; }
        public void setClinicDeptId(Long clinicDeptId) { this.clinicDeptId = clinicDeptId; }
        public String getNurseUsername() { return nurseUsername; }
        public void setNurseUsername(String nurseUsername) { this.nurseUsername = nurseUsername; }
        public String getTreatmentItemKeyword() { return treatmentItemKeyword; }
        public void setTreatmentItemKeyword(String treatmentItemKeyword) { this.treatmentItemKeyword = treatmentItemKeyword; }
        public Long getTreatmentItemId() { return treatmentItemId; }
        public void setTreatmentItemId(Long treatmentItemId) { this.treatmentItemId = treatmentItemId; }
        public boolean isWithTreatment() { return withTreatment; }
        public void setWithTreatment(boolean withTreatment) { this.withTreatment = withTreatment; }
        public int getArrivalMinSeconds() { return arrivalMinSeconds; }
        public void setArrivalMinSeconds(int arrivalMinSeconds) { this.arrivalMinSeconds = arrivalMinSeconds; }
        public int getArrivalMaxSeconds() { return arrivalMaxSeconds; }
        public void setArrivalMaxSeconds(int arrivalMaxSeconds) { this.arrivalMaxSeconds = arrivalMaxSeconds; }
        public int getDurationMinMinutes() { return durationMinMinutes; }
        public void setDurationMinMinutes(int durationMinMinutes) { this.durationMinMinutes = durationMinMinutes; }
        public int getDurationMaxMinutes() { return durationMaxMinutes; }
        public void setDurationMaxMinutes(int durationMaxMinutes) { this.durationMaxMinutes = durationMaxMinutes; }
        public double getTimeScale() { return timeScale; }
        public void setTimeScale(double timeScale) { this.timeScale = timeScale; }
        public int getRoundMinMinutes() { return roundMinMinutes; }
        public void setRoundMinMinutes(int roundMinMinutes) { this.roundMinMinutes = roundMinMinutes; }
        public int getRoundMaxMinutes() { return roundMaxMinutes; }
        public void setRoundMaxMinutes(int roundMaxMinutes) { this.roundMaxMinutes = roundMaxMinutes; }
        public double getSkinTestRatio() { return skinTestRatio; }
        public void setSkinTestRatio(double skinTestRatio) { this.skinTestRatio = skinTestRatio; }
        public double getSkinTestPositiveRatio() { return skinTestPositiveRatio; }
        public void setSkinTestPositiveRatio(double skinTestPositiveRatio) { this.skinTestPositiveRatio = skinTestPositiveRatio; }
        public double getAdverseRatio() { return adverseRatio; }
        public void setAdverseRatio(double adverseRatio) { this.adverseRatio = adverseRatio; }
        public double getCancelRatio() { return cancelRatio; }
        public void setCancelRatio(double cancelRatio) { this.cancelRatio = cancelRatio; }
        public int getMaxWaiting() { return maxWaiting; }
        public void setMaxWaiting(int maxWaiting) { this.maxWaiting = maxWaiting; }
        public int getMaxSeatWaitMinutes() { return maxSeatWaitMinutes; }
        public void setMaxSeatWaitMinutes(int maxSeatWaitMinutes) { this.maxSeatWaitMinutes = maxSeatWaitMinutes; }
        public String getBusinessStart() { return businessStart; }
        public void setBusinessStart(String businessStart) { this.businessStart = businessStart; }
        public String getBusinessEnd() { return businessEnd; }
        public void setBusinessEnd(String businessEnd) { this.businessEnd = businessEnd; }
        public List<Drug> getDrugs() { return drugs; }
        public void setDrugs(List<Drug> drugs) { this.drugs = drugs; }

        /** 一条输液医嘱摘要：写成 HIS 输液单上的「输注内容」。 */
        public static class Drug {
            private String name;
            private boolean skinTest;
            private int volume;
            private int dripRate;

            public Drug() {
            }

            public Drug(String name, boolean skinTest, int volume, int dripRate) {
                this.name = name;
                this.skinTest = skinTest;
                this.volume = volume;
                this.dripRate = dripRate;
            }

            public String getName() { return name; }
            public void setName(String name) { this.name = name; }
            public boolean isSkinTest() { return skinTest; }
            public void setSkinTest(boolean skinTest) { this.skinTest = skinTest; }
            public int getVolume() { return volume; }
            public void setVolume(int volume) { this.volume = volume; }
            public int getDripRate() { return dripRate; }
            public void setDripRate(int dripRate) { this.dripRate = dripRate; }
        }
    }

    /**
     * 物流机器人需求发生器参数。
     *
     * <p>真实医院的配送单来自各站点（静配/药房/检验/库房/CSSD/洗涤），不是机器人自己造的。
     * 这里按节奏调 HIS 的建单接口（autoAssign=true），HIS 选空闲车、MQTT 下行，机器人接单执行；
     * 仿真器设备层不再自产任务。24 小时常驻：夜间也有急送用药和急诊标本，只是量少、急送占比高。
     */
    public static class RobotDispatch {
        /** 随进程自动开启需求发生器（默认开）；关掉退回看板手动启动。 */
        private boolean autoStart = true;
        /** 相邻两单的间隔（秒，区间随机）。 */
        private int intervalMinSeconds = 90;
        private int intervalMaxSeconds = 240;
        /**
         * 积压水位：待调度 + 配送中 + 已派单的在途单不超过「车队规模 × 该比例」，
         * 超过就本轮不补单，避免把待调度队列堆成山。1.0 = 在途单最多等于车队台数。
         */
        private double backlogRatio = 1.0;
        /** 夜间（21:00~07:00）把常规单升级为急送的概率。 */
        private double nightUrgentRatio = 0.5;
        /**
         * 发起人账号池：真实配送单来自各站点的人，不是一个超级账号发全院。
         * 配了池子就每单随机挑一个账号的身份建单（口令统一走 cs-sim.password），
         * 这样每个账号的「我的配送单」只有自己那几张，不会是几百张压在一个人头上。
         * 留空 = 沿用 cs-sim.username 单账号建单（原行为）。
         */
        private List<String> requesters = new ArrayList<>();
        /**
         * 配送线路池：发起站、取货点、收货点都用 HIS 站点主数据的站点编码（biz_robot_station.station_code）。
         * 楼层、来源类型、总重都由 HIS 按站点和品类算，仿真侧不重复维护。
         */
        private List<Trip> trips = new ArrayList<>(List.of(
                new Trip("ST-1F-PIVAS", "ST-1F-PIVAS", "ST-6F-NUR", "药品", "0.9%氯化钠注射液 250ml×24 瓶", 4, 1),
                new Trip("ST-1F-PHARM", "ST-1F-PHARM", "ST-8F-ICU", "药品", "注射用头孢曲松钠 1g×40 支", 3, 1),
                new Trip("ST-1F-PHARM", "ST-1F-PHARM", "ST-10F-NUR", "药品", "高警示药品 胰岛素笔芯×10 支（锁控箱）", 2, 3),
                new Trip("ST-1F-LAB", "ST-1F-LAB", "ST-12F-NUR", "标本", "生化标本 32 管（冷链箱）", 3, 2),
                new Trip("ST-1F-WH", "ST-1F-WH", "ST-8F-ICU", "耗材", "一次性输液器 200 支", 3, 2),
                new Trip("ST-1F-CSSDR", "ST-1F-CSSDR", "ST-10F-NUR", "器械包", "回收器械 2 篮（污染）", 2, 1),
                new Trip("ST-1F-LAUND", "ST-1F-LAUND", "ST-15F-NUR", "被服", "值班被服 6 套", 2, 1),
                new Trip("ST-1F-LAB", "ST-1F-LAB", "ST-6F-NUR", "标本", "急诊血气标本（急送）", 1, 3)));

        public boolean isAutoStart() { return autoStart; }
        public void setAutoStart(boolean autoStart) { this.autoStart = autoStart; }
        public int getIntervalMinSeconds() { return intervalMinSeconds; }
        public void setIntervalMinSeconds(int intervalMinSeconds) { this.intervalMinSeconds = intervalMinSeconds; }
        public int getIntervalMaxSeconds() { return intervalMaxSeconds; }
        public void setIntervalMaxSeconds(int intervalMaxSeconds) { this.intervalMaxSeconds = intervalMaxSeconds; }
        public double getBacklogRatio() { return backlogRatio; }
        public void setBacklogRatio(double backlogRatio) { this.backlogRatio = backlogRatio; }
        public double getNightUrgentRatio() { return nightUrgentRatio; }
        public void setNightUrgentRatio(double nightUrgentRatio) { this.nightUrgentRatio = nightUrgentRatio; }
        public List<String> getRequesters() { return requesters; }
        public void setRequesters(List<String> requesters) { this.requesters = requesters; }
        public List<Trip> getTrips() { return trips; }
        public void setTrips(List<Trip> trips) { this.trips = trips; }

        /** 一条配送线路模板：三个站点编码 + 品类 + 品名 + 箱数 + 优先级。 */
        public static class Trip {
            private String applyStationCode;
            private String fromStationCode;
            private String toStationCode;
            private String goodsType;
            private String goodsName;
            private int boxCount;
            private int priority;

            public Trip() {
            }

            public Trip(String applyStationCode, String fromStationCode, String toStationCode,
                        String goodsType, String goodsName, int boxCount, int priority) {
                this.applyStationCode = applyStationCode;
                this.fromStationCode = fromStationCode;
                this.toStationCode = toStationCode;
                this.goodsType = goodsType;
                this.goodsName = goodsName;
                this.boxCount = boxCount;
                this.priority = priority;
            }

            public String getApplyStationCode() { return applyStationCode; }
            public void setApplyStationCode(String applyStationCode) { this.applyStationCode = applyStationCode; }
            public String getFromStationCode() { return fromStationCode; }
            public void setFromStationCode(String fromStationCode) { this.fromStationCode = fromStationCode; }
            public String getToStationCode() { return toStationCode; }
            public void setToStationCode(String toStationCode) { this.toStationCode = toStationCode; }
            public String getGoodsType() { return goodsType; }
            public void setGoodsType(String goodsType) { this.goodsType = goodsType; }
            public String getGoodsName() { return goodsName; }
            public void setGoodsName(String goodsName) { this.goodsName = goodsName; }
            public int getBoxCount() { return boxCount; }
            public void setBoxCount(int boxCount) { this.boxCount = boxCount; }
            public int getPriority() { return priority; }
            public void setPriority(int priority) { this.priority = priority; }
        }
    }

    /**
     * 检查仿真参数。
     *
     * <p>真实检查是「签到 → 排队候检 → 设备采集十几二十分钟 → 出报告」。HIS 缴费建单与签到时
     * 把检查单快照推到本平台；这里按随机耗时排队，到时生成检查所见 / 结论，再回调 HIS 落待审核报告。
     * 所见结论文案、随机异常比例都在本侧，HIS 后端不内置仿真调度。
     */
    public static class InspectionSim {
        /** 总开关：关掉后不接收下发、不排队出结果。 */
        private boolean enabled = true;
        /** 单次检查耗时下限（分钟，区间随机）。 */
        private int durationMinMinutes = 12;
        /** 单次检查耗时上限（分钟，区间随机）。 */
        private int durationMaxMinutes = 20;
        /** 出轻度异常结论的比例（其余为未见异常）。 */
        private double abnormalRatio = 0.15;
        /** 与 HIS 共享的回调签名密钥，必须与 his.simlab.secret 一致。 */
        private String secret = "";
        /** HIS 结果回调路径（相对 cs-sim.base-url）。 */
        private String callbackPath = "/medicaltech/sim/inspection/result";
        /** 启动时拉取 HIS 已签到/检查中且无结果的单子补齐队列（崩溃恢复）。 */
        private boolean reconcileOnStart = true;
        /** 回调失败最大重试次数。 */
        private int maxRetries = 3;
        /** 队列扫描间隔（秒）。 */
        private int pollIntervalSeconds = 30;
        /** 传输方式：mq = 订阅 EMQX 任务主题、结果回写 EMQX（推荐）；http = 原 REST 回调。 */
        private String transport = "http";
        /** MQ broker 地址（院内 EMQX，与 his.simlab.mq-broker 一致）。 */
        private String mqBroker = "tcp://192.168.88.132:1883";
        /** MQ 客户端前缀（实际 clientId 拼进程后缀，避免多实例撞车）。 */
        private String mqClientId = "his-simlab-inspection";
        /** 订阅：HIS 下发的检查任务主题。 */
        private String mqTaskTopic = "his/sim/exam/task";
        /** 发布：检查结果主题（HIS 订阅后回填报告）。 */
        private String mqResultTopic = "his/sim/exam/result";
        /** MQ QoS：1 = 至少一次。 */
        private int mqQos = 1;
        /** 影像检查完成后，报告书写时长下限（分钟，模拟诊断医师写报告）。 */
        private int reportDelayMinMinutes = 3;
        /** 影像检查完成后，报告书写时长上限（分钟）。 */
        private int reportDelayMaxMinutes = 8;
        /** 影像类检查等设备上机的最长兜底（分钟）：超时仍未收到检查完成事件才按普通口径出结果。 */
        private int imagingFallbackMinutes = 30;

        public String getTransport() { return transport; }
        public void setTransport(String transport) { this.transport = transport; }
        public String getMqBroker() { return mqBroker; }
        public void setMqBroker(String mqBroker) { this.mqBroker = mqBroker; }
        public String getMqClientId() { return mqClientId; }
        public void setMqClientId(String mqClientId) { this.mqClientId = mqClientId; }
        public String getMqTaskTopic() { return mqTaskTopic; }
        public void setMqTaskTopic(String mqTaskTopic) { this.mqTaskTopic = mqTaskTopic; }
        public String getMqResultTopic() { return mqResultTopic; }
        public void setMqResultTopic(String mqResultTopic) { this.mqResultTopic = mqResultTopic; }
        public int getMqQos() { return mqQos; }
        public void setMqQos(int mqQos) { this.mqQos = mqQos; }
        public int getReportDelayMinMinutes() { return reportDelayMinMinutes; }
        public void setReportDelayMinMinutes(int reportDelayMinMinutes) { this.reportDelayMinMinutes = reportDelayMinMinutes; }
        public int getReportDelayMaxMinutes() { return reportDelayMaxMinutes; }
        public void setReportDelayMaxMinutes(int reportDelayMaxMinutes) { this.reportDelayMaxMinutes = reportDelayMaxMinutes; }
        public int getImagingFallbackMinutes() { return imagingFallbackMinutes; }
        public void setImagingFallbackMinutes(int imagingFallbackMinutes) { this.imagingFallbackMinutes = imagingFallbackMinutes; }

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getDurationMinMinutes() { return durationMinMinutes; }
        public void setDurationMinMinutes(int durationMinMinutes) { this.durationMinMinutes = durationMinMinutes; }
        public int getDurationMaxMinutes() { return durationMaxMinutes; }
        public void setDurationMaxMinutes(int durationMaxMinutes) { this.durationMaxMinutes = durationMaxMinutes; }
        public double getAbnormalRatio() { return abnormalRatio; }
        public void setAbnormalRatio(double abnormalRatio) { this.abnormalRatio = abnormalRatio; }
        public String getSecret() { return secret; }
        public void setSecret(String secret) { this.secret = secret; }
        public String getCallbackPath() { return callbackPath; }
        public void setCallbackPath(String callbackPath) { this.callbackPath = callbackPath; }
        public boolean isReconcileOnStart() { return reconcileOnStart; }
        public void setReconcileOnStart(boolean reconcileOnStart) { this.reconcileOnStart = reconcileOnStart; }
        public int getMaxRetries() { return maxRetries; }
        public void setMaxRetries(int maxRetries) { this.maxRetries = maxRetries; }
        public int getPollIntervalSeconds() { return pollIntervalSeconds; }
        public void setPollIntervalSeconds(int pollIntervalSeconds) { this.pollIntervalSeconds = pollIntervalSeconds; }
    }

    /**
     * 检验设备/LIS 仿真配置。
     */
    public static class LabSim {
        private boolean enabled = true;
        private int pollIntervalSeconds = 45;
        private int initialDelaySeconds = 30;
        private int batchSize = 10;
        private int maxPerSweep = 5;
        private double abnormalRatio = 0.08;
        private String transport = "mq";
        private String mqBroker = "tcp://192.168.88.132:1883";
        private String mqClientId = "his-simlab-lab";
        private String mqResultTopic = "his/sim/lab/result";
        private int mqQos = 1;
        private String deviceId = "SIM-LAB-01";

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getPollIntervalSeconds() { return pollIntervalSeconds; }
        public void setPollIntervalSeconds(int pollIntervalSeconds) { this.pollIntervalSeconds = pollIntervalSeconds; }
        public int getInitialDelaySeconds() { return initialDelaySeconds; }
        public void setInitialDelaySeconds(int initialDelaySeconds) { this.initialDelaySeconds = initialDelaySeconds; }
        public int getBatchSize() { return batchSize; }
        public void setBatchSize(int batchSize) { this.batchSize = batchSize; }
        public int getMaxPerSweep() { return maxPerSweep; }
        public void setMaxPerSweep(int maxPerSweep) { this.maxPerSweep = maxPerSweep; }
        public double getAbnormalRatio() { return abnormalRatio; }
        public void setAbnormalRatio(double abnormalRatio) { this.abnormalRatio = abnormalRatio; }
        public String getTransport() { return transport; }
        public void setTransport(String transport) { this.transport = transport; }
        public String getMqBroker() { return mqBroker; }
        public void setMqBroker(String mqBroker) { this.mqBroker = mqBroker; }
        public String getMqClientId() { return mqClientId; }
        public void setMqClientId(String mqClientId) { this.mqClientId = mqClientId; }
        public String getMqResultTopic() { return mqResultTopic; }
        public void setMqResultTopic(String mqResultTopic) { this.mqResultTopic = mqResultTopic; }
        public int getMqQos() { return mqQos; }
        public void setMqQos(int mqQos) { this.mqQos = mqQos; }
        public String getDeviceId() { return deviceId; }
        public void setDeviceId(String deviceId) { this.deviceId = deviceId; }
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public List<Post> getPosts() {
        return posts;
    }

    public void setPosts(List<Post> posts) {
        this.posts = posts;
    }

    public Map<String, List<String>> getPools() {
        return pools;
    }

    public void setPools(Map<String, List<String>> pools) {
        this.pools = pools;
    }

    public String getScenarioDir() {
        return scenarioDir;
    }

    public void setScenarioDir(String scenarioDir) {
        this.scenarioDir = scenarioDir;
    }

    public String getLoopDir() {
        return loopDir;
    }

    public void setLoopDir(String loopDir) {
        this.loopDir = loopDir;
    }

    public int getDefaultTps() {
        return defaultTps;
    }

    public void setDefaultTps(int defaultTps) {
        this.defaultTps = defaultTps;
    }

    public int getDefaultConcurrency() {
        return defaultConcurrency;
    }

    public void setDefaultConcurrency(int defaultConcurrency) {
        this.defaultConcurrency = defaultConcurrency;
    }

    public int getDefaultMinutes() {
        return defaultMinutes;
    }

    public void setDefaultMinutes(int defaultMinutes) {
        this.defaultMinutes = defaultMinutes;
    }

    public boolean isAutoStart() {
        return autoStart;
    }

    public void setAutoStart(boolean autoStart) {
        this.autoStart = autoStart;
    }

    public String getAutoMode() {
        return autoMode;
    }

    public void setAutoMode(String autoMode) {
        this.autoMode = autoMode;
    }

    public int getAutoMinutes() {
        return autoMinutes;
    }

    public void setAutoMinutes(int autoMinutes) {
        this.autoMinutes = autoMinutes;
    }

    public long getSeed() {
        return seed;
    }

    public void setSeed(long seed) {
        this.seed = seed;
    }

    /** 配置绑定完成后把统一随机源按 cs-sim.seed 重置一次：0 = 每次启动不同，正数 = 可复现。 */
    @jakarta.annotation.PostConstruct
    void initSimRand() {
        com.cs.simlab.common.util.SimRand.configure(seed);
    }

    public int getAutoConcurrency() {
        return autoConcurrency;
    }

    public void setAutoConcurrency(int autoConcurrency) {
        this.autoConcurrency = autoConcurrency;
    }

    /** 一个岗位：角色 × 科室，与 /auth/switchPost 入参一一对应。 */
    public static class Post {
        private String roleCode;
        private Long deptId;

        public String getRoleCode() {
            return roleCode;
        }

        public void setRoleCode(String roleCode) {
            this.roleCode = roleCode;
        }

        public Long getDeptId() {
            return deptId;
        }

        public void setDeptId(Long deptId) {
            this.deptId = deptId;
        }
    }

    /**
     * 病区护理排班仿真：护士长铺班 → 科护士长审核 → 护理部备案。
     *
     * <p>为什么不拿一个管理员账号统铺：HIS 这三步分别要「护理排班新增」「排班审核发布」
     * 「备案」权限，且后端拒「自己提交自己审核」。一个 token 走不完三级链，
     * 所以按科室配本科室护士长的账号——这也正是真人的操作路径，缺的岗位宁可空着不拿别科顶。
     */
    public static class NurseRoster {

        /** 总开关。关掉只是不铺护理排班，门诊排班与其它链路照旧。 */
        private boolean enabled = true;

        /** 进程起来先铺一次（本周 + 未来周），之后每 24 小时补一次过期周。 */
        private boolean auto = false;

        /** 排班前把「本轮要用、岗位临近到期」的护理岗位续期（走 /system/employee/postsUpsert，整体替换该员工岗位）。 */
        private boolean renewPost = true;

        /** 首次铺几周（含本周）。2 = 本周 + 下周。 */
        private int weeks = 2;

        /** 只铺这些科室（空 = 配置里有护士长账号的全部科室）。 */
        private List<Long> deptIds = new ArrayList<>();

        /** 单次最多铺几个病区（0 = 不限）。先小范围看效果时用。 */
        private int maxWards = 0;

        /** 科室ID → 护士长账号。同步自 sys_employee_post(role_id=10) + sys_user。 */
        private Map<String, String> headNurses = new LinkedHashMap<>();

        /** 片区科室ID → 科护士长账号。同步自 sys_department.nursing_auditor_id。 */
        private Map<String, String> auditors = new LinkedHashMap<>();

        /** 护理部主任账号（备案）。 */
        private String director = "chenmengyu";

        /**
         * 护理调配员账号。岗位到期续聘挂在「员工管理-新增」这个权限码上，
         * 系统管理员和护士长都没有，只有护理调配员(10044)/医务调配员(10045)有。
         */
        private String dispatcher = "shenxiuying";

        /**
         * 每日班次定额：班次名 → 人数。病区班次册（use_scope=2）里没有的班次自动跳过；
         * 人数只是目标值，排不满记 gap，不硬凑。
         */
        private Map<String, Integer> posts = new LinkedHashMap<>();

        /** 是否同时排门诊科室护理（unitType=2）。病区护理不受此开关影响。 */
        private boolean clinicEnabled = true;

        /** 门诊护理科室清单（空=不自动枚举，仅排下列科室）；科室ID 即 sys_department.id。 */
        private List<Long> clinicDeptIds = new ArrayList<>();

        /**
         * 门诊科室班次定额：门诊不排夜班，只排白班类。键名同 {@link #posts}，缺省主班 1、白班 1。
         */
        private Map<String, Integer> clinicPosts = new LinkedHashMap<>();

        public NurseRoster() {
            posts.put("护理主班", 1);
            posts.put("护理白班", 2);
            posts.put("护理帮班", 1);
            posts.put("护理前夜班", 1);
            posts.put("护理后夜班", 1);
            clinicPosts.put("护理主班", 1);
            clinicPosts.put("护理白班", 1);
        }

        public boolean isEnabled() {
            return enabled;
        }

        /**
         * 排班前先给「本轮要用、但岗位快到期」的护理岗位续期。
         *
         * <p>人事数据里常有一条 {@code expire_date} 落在本周的岗位（比如借调到期、合同到期）。
         * 不续，这个人从那天起就不算本病区的人，后端按「跨单元支援」整批拒，病区当天直接没人。
         */
        public boolean isRenewPost() {
            return renewPost;
        }

        public void setRenewPost(boolean renewPost) {
            this.renewPost = renewPost;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isAuto() {
            return auto;
        }

        public void setAuto(boolean auto) {
            this.auto = auto;
        }

        public int getWeeks() {
            return weeks;
        }

        public void setWeeks(int weeks) {
            this.weeks = weeks;
        }

        public List<Long> getDeptIds() {
            return deptIds;
        }

        public void setDeptIds(List<Long> deptIds) {
            this.deptIds = deptIds;
        }

        public int getMaxWards() {
            return maxWards;
        }

        public void setMaxWards(int maxWards) {
            this.maxWards = maxWards;
        }

        public Map<String, String> getHeadNurses() {
            return headNurses;
        }

        public void setHeadNurses(Map<String, String> headNurses) {
            this.headNurses = headNurses;
        }

        public Map<String, String> getAuditors() {
            return auditors;
        }

        public void setAuditors(Map<String, String> auditors) {
            this.auditors = auditors;
        }

        public String getDirector() {            return director;
        }

        public void setDirector(String director) {
            this.director = director;
        }

        public String getDispatcher() {
            return dispatcher;
        }

        public void setDispatcher(String dispatcher) {
            this.dispatcher = dispatcher;
        }

        public Map<String, Integer> getPosts() {
            return posts;
        }

        public void setPosts(Map<String, Integer> posts) {
            this.posts = posts;
        }

        public boolean isClinicEnabled() {
            return clinicEnabled;
        }

        public void setClinicEnabled(boolean clinicEnabled) {
            this.clinicEnabled = clinicEnabled;
        }

        public List<Long> getClinicDeptIds() {
            return clinicDeptIds;
        }

        public void setClinicDeptIds(List<Long> clinicDeptIds) {
            this.clinicDeptIds = clinicDeptIds;
        }

        public Map<String, Integer> getClinicPosts() {
            return clinicPosts;
        }

        public void setClinicPosts(Map<String, Integer> clinicPosts) {
            this.clinicPosts = clinicPosts;
        }
    }

    /**
     * 科室医生值班在岗参数：给急诊/住院科室补医生在岗班，走岗位出勤通道
     * （{@code /system/staffSchedule/staffScheduleUpsert}），不挂门诊号源、不占诊室。
     *
     * <p>缺口对照读的是核心出勤表 biz_staff_schedule（staff_type=1、duty_status=1、
     * publish_status ∈ {2,4}），号源池班和值班班在这张表上是同一行。这里只补在岗事实，
     * 门诊出诊号源仍由 {@code ScheduleSeeder} 那条链路铺。
     */
    public static class DutyDoctor {

        /** 总开关。 */
        private boolean enabled = true;

        /** 进程起来先续排本周窗口，之后按周期补。 */
        private boolean auto = true;

        /** 首次铺几周（含本周）。 */
        private int weeks = 2;

        /** 写班账号：科室排班员(10038，data_scope=3 本科室)，带 staff:schedule:add。 */
        private String writerUsername = "tanxiangli";

        /** 审核账号：系统管理员(10012)，岗位排班审核全局豁免。 */
        private String auditorUsername = "admin";

        /** 岗位类别（StaffTypeEnum）：1-医生 3-医技。 */
        private int staffType = 1;

        /** 池内角色码集合（按本科室岗位匹配）。 */
        private List<String> roleCodes = new ArrayList<>(List.of("10013", "10019"));

        /** 默认排班域：STAFF=岗位出勤(scope 1)，OPD=门诊/住院出勤(scope 3)，ER=急诊值班(scope 2)。 */
        private String scope = "OPD";

        /** 规则班次为 0（全班次共用）时兜底班次。 */
        private long defaultShiftId = 896730000000000104L;

        /** 是否排除窗口白班(106)：医生铺班排除，医技窗口坐班不排除。 */
        private boolean excludeWindowShift = true;

        /** 品种展示名（日志/消息用）。 */
        private String kindName = "医生";

        /** 待补在岗的科室清单。医生从科室员工清单动态拉取，这里只配单元与班次定额。 */
        private List<Dept> depts = new ArrayList<>();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isAuto() {
            return auto;
        }

        public void setAuto(boolean auto) {
            this.auto = auto;
        }

        public int getWeeks() {
            return weeks;
        }

        public void setWeeks(int weeks) {
            this.weeks = weeks;
        }

        public String getWriterUsername() {
            return writerUsername;
        }

        public void setWriterUsername(String writerUsername) {
            this.writerUsername = writerUsername;
        }

        public String getAuditorUsername() {
            return auditorUsername;
        }

        public void setAuditorUsername(String auditorUsername) {
            this.auditorUsername = auditorUsername;
        }

        public int getStaffType() {
            return staffType;
        }

        public void setStaffType(int staffType) {
            this.staffType = staffType;
        }

        public List<String> getRoleCodes() {
            return roleCodes;
        }

        public void setRoleCodes(List<String> roleCodes) {
            this.roleCodes = roleCodes;
        }

        public String getScope() {
            return scope;
        }

        public void setScope(String scope) {
            this.scope = scope;
        }

        public long getDefaultShiftId() {
            return defaultShiftId;
        }

        public void setDefaultShiftId(long defaultShiftId) {
            this.defaultShiftId = defaultShiftId;
        }

        public boolean isExcludeWindowShift() {
            return excludeWindowShift;
        }

        public void setExcludeWindowShift(boolean excludeWindowShift) {
            this.excludeWindowShift = excludeWindowShift;
        }

        public String getKindName() {
            return kindName;
        }

        public void setKindName(String kindName) {
            this.kindName = kindName;
        }

        public List<Dept> getDepts() {
            return depts;
        }

        public void setDepts(List<Dept> depts) {
            this.depts = depts;
        }

        /** 单个待补科室：排班域与班次按科室性质定。 */
        public static class Dept {

            /** 科室ID。 */
            private Long deptId;

            /** 科室名（读不到时回填，仅展示用）。 */
            private String deptName;

            /** 排班域：ER=急诊值班(scope 2)，OPD=门诊/住院岗位出勤(scope 3)。 */
            private String scope = "OPD";

            /** 值班班次ID（biz_shift）：急诊白班 / 医师值班白班。 */
            private Long shiftId;

            /** 每天在岗定额（规则表 min_staff）。 */
            private int minStaff = 1;

            public Long getDeptId() {
                return deptId;
            }

            public void setDeptId(Long deptId) {
                this.deptId = deptId;
            }

            public String getDeptName() {
                return deptName;
            }

            public void setDeptName(String deptName) {
                this.deptName = deptName;
            }

            public String getScope() {
                return scope;
            }

            public void setScope(String scope) {
                this.scope = scope;
            }

            public Long getShiftId() {
                return shiftId;
            }

            public void setShiftId(Long shiftId) {
                this.shiftId = shiftId;
            }

            public int getMinStaff() {
                return minStaff;
            }

            public void setMinStaff(int minStaff) {
                this.minStaff = minStaff;
            }
        }
    }

    /**
     * 全院总值班参数：四条线（医疗/护理/行政/院领导带班）各自归口、各自排、另一个账号审。
     *
     * <p>排班不是「管理员一键铺满」：HIS 里每条值班线有归口科室（biz_duty_type.manage_dept_id），
     * 排班人必须是归口科室的人且带 org:duty:edit，审核人必须带 org:duty:audit 且不能是本人。
     * 所以这里按线配「排班账号 + 审核账号」，缺一条线就记一条缺口，不拿系统管理员去糊。
     */
    public static class DutyRoster {
        /** 总开关。 */
        private boolean enabled = true;
        /** 是否随造数轮次自动补齐（默认关，靠 /api/sim/duty-roster/run 手动触发）。 */
        private boolean auto = false;
        /** 自动补齐间隔（分钟）。 */
        private int tickMinutes = 720;
        /** 往后铺多少天（含今天）。 */
        private int daysAhead = 30;
        /** 往前补多少天（补本月已过的日子，让「今日值班」与工时核对都查得到）。 */
        private int daysBack = 11;
        /** 每条线一份配置；键用 HIS 的值班类型编码 MEDICAL/NURSING/ADMIN/LEADER。 */
        private Map<String, Line> lines = new LinkedHashMap<>();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isAuto() {
            return auto;
        }

        public void setAuto(boolean auto) {
            this.auto = auto;
        }

        public int getTickMinutes() {
            return tickMinutes;
        }

        public void setTickMinutes(int tickMinutes) {
            this.tickMinutes = tickMinutes;
        }

        public int getDaysAhead() {
            return daysAhead;
        }

        public void setDaysAhead(int daysAhead) {
            this.daysAhead = daysAhead;
        }

        public int getDaysBack() {
            return daysBack;
        }

        public void setDaysBack(int daysBack) {
            this.daysBack = daysBack;
        }

        public Map<String, Line> getLines() {
            return lines;
        }

        public void setLines(Map<String, Line> lines) {
            this.lines = lines;
        }

        /**
         * 一条值班线的排班人与审核人。
         */
        public static class Line {
            /** 排班人账号（必须在归口科室、带 org:duty:edit）。 */
            private String registrar = "";
            /** 排班人切岗用的角色编码。 */
            private String roleCode = "";
            /** 排班人切岗用的科室（= 该线归口科室）。 */
            private Long deptId;
            /** 审核发布人账号（带 org:duty:audit，不能与排班人同一个员工）。 */
            private String auditor = "";
            private String auditorRole = "";
            private Long auditorDeptId;
            /**
             * 一天只排一个人：院领导带班是 24 小时制，白班与夜班必须同一个人，
             * 否则两个人轮不出「岗后休息 16 小时」的合规班表。
             */
            private boolean onePerDay = false;
            /** 不进这条线的候选池：院领导同时在行政值班池里，会跟自己的带班撞同一个班。 */
            private java.util.List<Long> excludeEmployeeIds = new java.util.ArrayList<>();

            public java.util.List<Long> getExcludeEmployeeIds() {
                return excludeEmployeeIds;
            }

            public void setExcludeEmployeeIds(java.util.List<Long> excludeEmployeeIds) {
                this.excludeEmployeeIds = excludeEmployeeIds;
            }

            public boolean isOnePerDay() {
                return onePerDay;
            }

            public void setOnePerDay(boolean onePerDay) {
                this.onePerDay = onePerDay;
            }

            public String getRegistrar() {
                return registrar;
            }

            public void setRegistrar(String registrar) {
                this.registrar = registrar;
            }

            public String getRoleCode() {
                return roleCode;
            }

            public void setRoleCode(String roleCode) {
                this.roleCode = roleCode;
            }

            public Long getDeptId() {
                return deptId;
            }

            public void setDeptId(Long deptId) {
                this.deptId = deptId;
            }

            public String getAuditor() {
                return auditor;
            }

            public void setAuditor(String auditor) {
                this.auditor = auditor;
            }

            public String getAuditorRole() {
                return auditorRole;
            }

            public void setAuditorRole(String auditorRole) {
                this.auditorRole = auditorRole;
            }

            public Long getAuditorDeptId() {
                return auditorDeptId;
            }

            public void setAuditorDeptId(Long auditorDeptId) {
                this.auditorDeptId = auditorDeptId;
            }
        }
    }

    /**
     * 住院在院状态机参数。
     *
     * <p>真实住院不是「点一下从入院到出院」：患者入院后要跨班次、跨天陆续开嘱、校对、评估、
     * 护理巡视、执行计费，条件成熟才结算出院。这里按轮次推进：每轮扫在途实例，回读 HIS 住院列表
     * 对账，再按阶段与停留时长推下一步。编排上下文落仿真留痕库，业务事实以 HIS 为准。
     */
    /**
     * ICU 专科监护链路参数。
     *
     * <p>不另外造病人：从 HIS「可入科候选」里挑在院患者入 ICU，按间隔补床边监护记录，
     * 满设定时长后按转归出科。ICU 床的床旁监护仪（MON-07..18）门禁认 ICU 在科记录，
     * 有患者在科才会推遥测与波形。
     */
    public static class IcuWatch {
        private boolean enabled = true;
        private boolean auto = true;
        private int firstDelaySeconds = 15;
        private int tickSeconds = 60;
        /** ICU 科室ID（重症医学科 19580050）。 */
        private long deptId = 19580050L;
        /** 在科患者目标上限。 */
        private int maxInIcu = 12;
        /** 预留给急诊 I 级的机动床位数：占用控制不去填满这几张，危重患者随到随收。 */
        private int reserveBeds = 2;
        /** 常驻长住患者目标数（呼吸机依赖/脑出血术后这类长期带机患者，不参与短周转）。 */
        private int longStayTarget = 9;
        /** 每轮最多补种几位常驻患者。 */
        private int longStaySeedPerRound = 1;
        /** 常驻患者轮换出科时间（分钟，0=不轮换）；到点只轮换一位，腾出的床由下一轮补种。 */
        private int longStayRotateMinutes = 0;
        /** 每轮最多新收入科几位。 */
        private int admitPerRound = 1;
        /** 两次监护记录的最小间隔（秒）。 */
        private int recordIntervalSeconds = 120;
        /** 在科满多少分钟（仿真口径）后出科。 */
        private int dischargeAfterMinutes = 30;
        /** ICU 出科转入普通病区后，住院满多少分钟（仿真压缩 1 天≈1 分钟，即 5~7 天）办理出院结算。 */
        private int postIcuDischargeMinMinutes = 5;
        private int postIcuDischargeMaxMinutes = 7;
        /** 单步失败冷却（分钟）。 */
        private int cooldownMinutes = 10;

        public int getPostIcuDischargeMinMinutes() { return postIcuDischargeMinMinutes; }
        public void setPostIcuDischargeMinMinutes(int v) { this.postIcuDischargeMinMinutes = v; }
        public int getPostIcuDischargeMaxMinutes() { return postIcuDischargeMaxMinutes; }
        public void setPostIcuDischargeMaxMinutes(int v) { this.postIcuDischargeMaxMinutes = v; }

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isAuto() { return auto; }
        public void setAuto(boolean auto) { this.auto = auto; }
        public int getFirstDelaySeconds() { return firstDelaySeconds; }
        public void setFirstDelaySeconds(int v) { this.firstDelaySeconds = v; }
        public int getTickSeconds() { return tickSeconds; }
        public void setTickSeconds(int v) { this.tickSeconds = v; }
        public long getDeptId() { return deptId; }
        public void setDeptId(long deptId) { this.deptId = deptId; }
        public int getMaxInIcu() { return maxInIcu; }
        public void setMaxInIcu(int maxInIcu) { this.maxInIcu = maxInIcu; }
        public int getReserveBeds() { return reserveBeds; }
        public void setReserveBeds(int reserveBeds) { this.reserveBeds = reserveBeds; }
        public int getLongStayTarget() { return longStayTarget; }
        public void setLongStayTarget(int longStayTarget) { this.longStayTarget = longStayTarget; }
        public int getLongStaySeedPerRound() { return longStaySeedPerRound; }
        public void setLongStaySeedPerRound(int v) { this.longStaySeedPerRound = v; }
        public int getLongStayRotateMinutes() { return longStayRotateMinutes; }
        public void setLongStayRotateMinutes(int v) { this.longStayRotateMinutes = v; }
        public int getAdmitPerRound() { return admitPerRound; }
        public void setAdmitPerRound(int admitPerRound) { this.admitPerRound = admitPerRound; }
        public int getRecordIntervalSeconds() { return recordIntervalSeconds; }
        public void setRecordIntervalSeconds(int v) { this.recordIntervalSeconds = v; }
        public int getDischargeAfterMinutes() { return dischargeAfterMinutes; }
        public void setDischargeAfterMinutes(int v) { this.dischargeAfterMinutes = v; }
        public int getCooldownMinutes() { return cooldownMinutes; }
        public void setCooldownMinutes(int v) { this.cooldownMinutes = v; }
    }

    public static class InpatientWard {
        /** 总开关：关掉不新收住院、不推进在院仿真患者。 */
        private boolean enabled = false;
        /** 状态机巡检间隔（分钟）。 */
        private int watchMinutes = 5;
        /** 同时在院的仿真患者上限：床位与医护是硬约束，超了本轮不再收人。 */
        private int maxInWard = 3;
        /** 每轮最多新收几位：积压慢慢消化，避免一轮把床位占满。 */
        private int newAdmitPerRound = 1;
        /** 相邻两个阶段的最小间隔（分钟，仿真压缩口径）：不到间隔本轮停在原阶段。 */
        private int minStageGapMinutes = 2;
        /** 入院满多少小时（仿真口径）才允许结算出院：旧上下文没有计划出院时刻时的兜底口径。 */
        private int dischargeAfterHours = 26;
        /** 计划出院前多少小时开始走出院预审 → 出院评估签名 → 出院记录（病案文书 type=7）→ 到点办理出院。 */
        private int dischargePrepLeadHours = 12;
        /** 单个阶段动作失败后的冷却（分钟）：别每轮都撞同一个报错。 */
        private int cooldownMinutes = 30;
        /** 连续多少轮回读 HIS 都查不到该住院单，按失联兜底收尾（避免实例永久挂在途）。 */
        private int maxNotFoundRounds = 3;
        /** 在院患者床日费用批量计费开关：真账的床位费/护理费是每天滚出来的，不是出院一次性记。 */
        private boolean dailyChargeEnabled = true;
        /** 单轮最多给几位在院患者补记当天床日费用。 */
        private int dailyChargeLimit = 10;
        /** 在院列表按每页 200 分页，单轮翻几页找人（轮转游标，不总是第一页）。 */
        private int dailyChargePages = 5;
        /** 床日计费巡检间隔（秒）：比状态机快，账要跟着天走。 */
        private int dailyChargeIntervalSeconds = 60;
        /**
         * 每天造几例院内死亡（自然日重置，当天取值在 min~max 之间随机）。
         *
         * <p>死亡不是独立造数：只有「已到计划出院时刻」的在院患者才可能走到这一步，走的是
         * 出院办理的死亡口径（离院方式=死亡 + 死亡标志），HIS 当场打主索引死亡标记；
         * 之后死亡证明（开证→科主任审核→医务科签发→打印→统计上报）与死亡登记（填报→确认）
         * 由 {@code DeathChainActor} 接着跑。取 0 即完全不造死亡。
         */
        private int deathPerDayMin = 2;
        /** 当天死亡例数上界（含）：真实三甲一天院内死亡个位数，仿真压到 2~3 例即可。 */
        private int deathPerDayMax = 3;
        /** 拿到当天死亡名额后，真正落在这位到点出院患者身上的概率：不是每个出院的人都死。 */
        private double deathChance = 0.6;
        /**
         * 单病区床位占用上限（0~1）：病区占用率到这个比例就不再往该病区收人。
         *
         * <p>真病区不会常年 100% 满床（满床意味着加床/走廊床，调度上要报警），日常在 70%~80% 之间
         * 留出周转与急诊收治的余地。按 0.8 收口：占用到 80% 的病区停止新收，让全院平均落在 70~80%。
         */
        private double wardOccupancyCeiling = 0.8;
        /**
         * 单病区目标占用下限（0~1）：占用低于这个比例的病区算「欠收」，新收优先补这些病区，
         * 补齐到 70%~80% 区间后再往高占用病区摊。
         */
        private double wardOccupancyTarget = 0.7;
        /** 单轮最多给几位「HIS 在院、但入院护理评估缺失」的纳管患者补录入院评估（五类量表）。 */
        private int assessBackfillPerRound = 20;

        public int getDeathPerDayMin() { return deathPerDayMin; }
        public void setDeathPerDayMin(int deathPerDayMin) { this.deathPerDayMin = deathPerDayMin; }
        public int getDeathPerDayMax() { return deathPerDayMax; }
        public void setDeathPerDayMax(int deathPerDayMax) { this.deathPerDayMax = deathPerDayMax; }
        public double getDeathChance() { return deathChance; }
        public void setDeathChance(double deathChance) { this.deathChance = deathChance; }

        public boolean isDailyChargeEnabled() { return dailyChargeEnabled; }
        public void setDailyChargeEnabled(boolean dailyChargeEnabled) { this.dailyChargeEnabled = dailyChargeEnabled; }
        public int getDailyChargeLimit() { return dailyChargeLimit; }
        public void setDailyChargeLimit(int dailyChargeLimit) { this.dailyChargeLimit = dailyChargeLimit; }
        public int getDailyChargePages() { return dailyChargePages; }
        public void setDailyChargePages(int dailyChargePages) { this.dailyChargePages = dailyChargePages; }
        public int getDailyChargeIntervalSeconds() { return dailyChargeIntervalSeconds; }
        public void setDailyChargeIntervalSeconds(int v) { this.dailyChargeIntervalSeconds = v; }

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getWatchMinutes() { return watchMinutes; }
        public void setWatchMinutes(int watchMinutes) { this.watchMinutes = watchMinutes; }
        public int getMaxInWard() { return maxInWard; }
        public void setMaxInWard(int maxInWard) { this.maxInWard = maxInWard; }
        public int getNewAdmitPerRound() { return newAdmitPerRound; }
        public void setNewAdmitPerRound(int newAdmitPerRound) { this.newAdmitPerRound = newAdmitPerRound; }
        public int getMinStageGapMinutes() { return minStageGapMinutes; }
        public void setMinStageGapMinutes(int minStageGapMinutes) { this.minStageGapMinutes = minStageGapMinutes; }
        public int getDischargeAfterHours() { return dischargeAfterHours; }
        public void setDischargeAfterHours(int dischargeAfterHours) { this.dischargeAfterHours = dischargeAfterHours; }
        public int getDischargePrepLeadHours() { return dischargePrepLeadHours; }
        public void setDischargePrepLeadHours(int dischargePrepLeadHours) { this.dischargePrepLeadHours = dischargePrepLeadHours; }
        public int getCooldownMinutes() { return cooldownMinutes; }
        public void setCooldownMinutes(int cooldownMinutes) { this.cooldownMinutes = cooldownMinutes; }
        public int getMaxNotFoundRounds() { return maxNotFoundRounds; }
        public void setMaxNotFoundRounds(int maxNotFoundRounds) { this.maxNotFoundRounds = maxNotFoundRounds; }
        public double getWardOccupancyCeiling() { return wardOccupancyCeiling; }
        public void setWardOccupancyCeiling(double v) { this.wardOccupancyCeiling = v; }
        public double getWardOccupancyTarget() { return wardOccupancyTarget; }
        public void setWardOccupancyTarget(double v) { this.wardOccupancyTarget = v; }
        public int getAssessBackfillPerRound() { return assessBackfillPerRound; }
        public void setAssessBackfillPerRound(int v) { this.assessBackfillPerRound = v; }
    }

    /**
     * 营养科链路参数。
     *
     * <p>营养科不自己造病人：源头是病房里在院的人。护士入院 24 小时内做完 NRS2002 筛查，
     * 高风险的人由护士长发起营养会诊、营养师接诊给结论；同时按病情下达膳食医嘱，营养科接收后
     * 按餐次生成订餐单，配餐→配送→签收逐级推进，月底出营养指标。双向转诊走门诊办管理员。
     *
     * <p>所有状态一律回读 HIS，仿真侧只留「这一轮推了哪一步」的痕迹。
     */
    public static class Nutrition {
        /** 总开关：关掉就不产生任何营养科单据。 */
        private boolean enabled = true;
        /** 开机自动巡检。 */
        private boolean auto = true;
        /** 巡检间隔（分钟）：一轮只推一档，跟住院状态机的节奏一致。 */
        private int tickMinutes = 3;
        /** 营养科（会诊接收科室）ID。 */
        private long nutritionDeptId = 19580093L;
        /** 每轮最多处理几位在院患者。 */
        private int maxPatientsPerRound = 3;
        /** 低风险（NRS2002 <3 分）患者里也造几单会诊的比例：临床上会诊不全看评分。 */
        private double consultExtraRatio = 0.15;
        /** 膳食方案被营养科接收的比例，其余按「饮食类型与病情不符」退回。 */
        private double dietAcceptRatio = 0.85;
        /** 每天几点之后才生成当日餐单（食堂早上开火）。 */
        private int mealGenerateHour = 5;
        /** 单轮最多推进多少条餐单状态：一次推太多会把待配餐/已配送的中间态冲掉。 */
        private int mealAdvancePerRound = 60;
        /** 每天几点之后生成当月营养指标。 */
        private int statsHour = 6;
        /** 患者出院（仿真实例收尾）时停掉膳食方案：人走了还接着送饭是错的。 */
        private boolean stopOnDischarge = true;
        /** 双向转诊开关。 */
        private boolean referralEnabled = true;
        /** 每轮新开转诊单的概率：转诊是低频事件，不必每轮都有。 */
        private double referralPerRoundRatio = 0.45;
        /** 上转（转上级医院）占比，其余按下转社区。 */
        private double referralUpRatio = 0.6;
        /** 转诊单登记后多少分钟由门诊办确认。 */
        private int referralAuditMinutes = 3;
        /** 确认后多少分钟完成（患者到对方机构接诊）。 */
        private int referralFinishMinutes = 8;
        /** 转诊单被取消（家属不去了 / 对方无床）的比例。 */
        private double referralCancelRatio = 0.12;
        /** 单步动作失败后的冷却（分钟）：别每轮都撞同一个报错。 */
        private int cooldownMinutes = 15;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isAuto() { return auto; }
        public void setAuto(boolean auto) { this.auto = auto; }
        public int getTickMinutes() { return tickMinutes; }
        public void setTickMinutes(int tickMinutes) { this.tickMinutes = tickMinutes; }
        public long getNutritionDeptId() { return nutritionDeptId; }
        public void setNutritionDeptId(long nutritionDeptId) { this.nutritionDeptId = nutritionDeptId; }
        public int getMaxPatientsPerRound() { return maxPatientsPerRound; }
        public void setMaxPatientsPerRound(int maxPatientsPerRound) { this.maxPatientsPerRound = maxPatientsPerRound; }
        public double getConsultExtraRatio() { return consultExtraRatio; }
        public void setConsultExtraRatio(double consultExtraRatio) { this.consultExtraRatio = consultExtraRatio; }
        public double getDietAcceptRatio() { return dietAcceptRatio; }
        public void setDietAcceptRatio(double dietAcceptRatio) { this.dietAcceptRatio = dietAcceptRatio; }
        public int getMealGenerateHour() { return mealGenerateHour; }
        public void setMealGenerateHour(int mealGenerateHour) { this.mealGenerateHour = mealGenerateHour; }
        public int getMealAdvancePerRound() { return mealAdvancePerRound; }
        public void setMealAdvancePerRound(int mealAdvancePerRound) { this.mealAdvancePerRound = mealAdvancePerRound; }
        public int getStatsHour() { return statsHour; }
        public void setStatsHour(int statsHour) { this.statsHour = statsHour; }
        public boolean isStopOnDischarge() { return stopOnDischarge; }
        public void setStopOnDischarge(boolean stopOnDischarge) { this.stopOnDischarge = stopOnDischarge; }
        public boolean isReferralEnabled() { return referralEnabled; }
        public void setReferralEnabled(boolean referralEnabled) { this.referralEnabled = referralEnabled; }
        public double getReferralPerRoundRatio() { return referralPerRoundRatio; }
        public void setReferralPerRoundRatio(double referralPerRoundRatio) { this.referralPerRoundRatio = referralPerRoundRatio; }
        public double getReferralUpRatio() { return referralUpRatio; }
        public void setReferralUpRatio(double referralUpRatio) { this.referralUpRatio = referralUpRatio; }
        public int getReferralAuditMinutes() { return referralAuditMinutes; }
        public void setReferralAuditMinutes(int referralAuditMinutes) { this.referralAuditMinutes = referralAuditMinutes; }
        public int getReferralFinishMinutes() { return referralFinishMinutes; }
        public void setReferralFinishMinutes(int referralFinishMinutes) { this.referralFinishMinutes = referralFinishMinutes; }
        public double getReferralCancelRatio() { return referralCancelRatio; }
        public void setReferralCancelRatio(double referralCancelRatio) { this.referralCancelRatio = referralCancelRatio; }
        public int getCooldownMinutes() { return cooldownMinutes; }
        public void setCooldownMinutes(int cooldownMinutes) { this.cooldownMinutes = cooldownMinutes; }
    }

    /**
     * 日间手术链路：预约登记 → 术前评估 → 手术安排 → 完成手术 → 术后观察 → 离院 → 24h 随访。
     *
     * <p>仿真按真实岗位走：开单/评估/安排/完成用术中科室的医师账号（10013），离院/随访用
     * 本科室病区护士或护士长账号（10014/10021）。系统管理员不参与任何写操作。
     * 推进节奏取 HIS 单据自己的时间字段，进程重启接着原单继续。
     */
    public static class DaySurgery {
        /** 总开关：关掉不新开单、也不推进在办单。 */
        private boolean enabled = true;
        /** 开机自动巡检。 */
        private boolean auto = true;
        /** 巡检间隔（分钟）。 */
        private int tickMinutes = 2;
        /** 启动后首轮延迟（秒）。 */
        private int firstDelaySeconds = 45;
        /** 岗位池未就绪时的追问间隔（秒）。 */
        private int poolPollSeconds = 20;
        /** 参与日间手术仿真的科室（与 HIS 准入目录的 dept_id 对齐）。 */
        private java.util.List<Long> deptIds = new java.util.ArrayList<>(java.util.List.of(19580013L, 19580020L, 19580030L));
        /** 单轮最多新开几张登记单。 */
        private int maxNewPerRound = 1;
        /** 每科每天最多新开几张（自然日重置）。 */
        private int maxNewPerDay = 6;
        /** 每科同时在办（待评估/评估通过/已安排/术后观察）上限。 */
        private int maxOpenPerDept = 12;
        /** 开单后多久才做术前评估（分钟）。 */
        private int evalDwellMinutes = 2;
        /** 评估通过后多久才安排手术（分钟）。 */
        private int arrangeDwellMinutes = 3;
        /** 手术时长下界（分钟）。 */
        private int surgeryMinMinutes = 45;
        /** 手术时长上界（分钟）。 */
        private int surgeryMaxMinutes = 90;
        /** 术后观察多久可登记离院（分钟）。 */
        private int observeMinutes = 60;
        /** 离院/转住院后多久做 24h 随访（分钟，仿真压缩口径）。 */
        private int followDelayMinutes = 10;
        /** 待评估单取消比例（患者改期/不符合条件）。 */
        private double cancelRatio = 0.08;
        /** 术前评估不通过比例（仍留在待评估，下一轮可重评）。 */
        private double evalFailRatio = 0.08;
        /** 离院方式为非计划再入院的比例（其余按时离院）。 */
        private double readmitRatio = 0.05;
        /** 单步失败冷却（分钟）。 */
        private int cooldownMinutes = 15;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isAuto() { return auto; }
        public void setAuto(boolean auto) { this.auto = auto; }
        public int getTickMinutes() { return tickMinutes; }
        public void setTickMinutes(int tickMinutes) { this.tickMinutes = tickMinutes; }
        public int getFirstDelaySeconds() { return firstDelaySeconds; }
        public void setFirstDelaySeconds(int firstDelaySeconds) { this.firstDelaySeconds = firstDelaySeconds; }
        public int getPoolPollSeconds() { return poolPollSeconds; }
        public void setPoolPollSeconds(int poolPollSeconds) { this.poolPollSeconds = poolPollSeconds; }
        public java.util.List<Long> getDeptIds() { return deptIds; }
        public void setDeptIds(java.util.List<Long> deptIds) { this.deptIds = deptIds == null ? new java.util.ArrayList<>() : deptIds; }
        public int getMaxNewPerRound() { return maxNewPerRound; }
        public void setMaxNewPerRound(int maxNewPerRound) { this.maxNewPerRound = maxNewPerRound; }
        public int getMaxNewPerDay() { return maxNewPerDay; }
        public void setMaxNewPerDay(int maxNewPerDay) { this.maxNewPerDay = maxNewPerDay; }
        public int getMaxOpenPerDept() { return maxOpenPerDept; }
        public void setMaxOpenPerDept(int maxOpenPerDept) { this.maxOpenPerDept = maxOpenPerDept; }
        public int getEvalDwellMinutes() { return evalDwellMinutes; }
        public void setEvalDwellMinutes(int evalDwellMinutes) { this.evalDwellMinutes = evalDwellMinutes; }
        public int getArrangeDwellMinutes() { return arrangeDwellMinutes; }
        public void setArrangeDwellMinutes(int arrangeDwellMinutes) { this.arrangeDwellMinutes = arrangeDwellMinutes; }
        public int getSurgeryMinMinutes() { return surgeryMinMinutes; }
        public void setSurgeryMinMinutes(int surgeryMinMinutes) { this.surgeryMinMinutes = surgeryMinMinutes; }
        public int getSurgeryMaxMinutes() { return surgeryMaxMinutes; }
        public void setSurgeryMaxMinutes(int surgeryMaxMinutes) { this.surgeryMaxMinutes = surgeryMaxMinutes; }
        public int getObserveMinutes() { return observeMinutes; }
        public void setObserveMinutes(int observeMinutes) { this.observeMinutes = observeMinutes; }
        public int getFollowDelayMinutes() { return followDelayMinutes; }
        public void setFollowDelayMinutes(int followDelayMinutes) { this.followDelayMinutes = followDelayMinutes; }
        public double getCancelRatio() { return cancelRatio; }
        public void setCancelRatio(double cancelRatio) { this.cancelRatio = cancelRatio; }
        public double getEvalFailRatio() { return evalFailRatio; }
        public void setEvalFailRatio(double evalFailRatio) { this.evalFailRatio = evalFailRatio; }
        public double getReadmitRatio() { return readmitRatio; }
        public void setReadmitRatio(double readmitRatio) { this.readmitRatio = readmitRatio; }
        public int getCooldownMinutes() { return cooldownMinutes; }
        public void setCooldownMinutes(int cooldownMinutes) { this.cooldownMinutes = cooldownMinutes; }
    }

    /**
     * 体检中心链路：登记 → 检查中 → 待总检 → 已出报告。
     *
     * <p>体检的节奏跟门诊、住院都不一样：一天来客量有限（十来位），单据生命周期却长
     * （登记、排队检查、医技出结果、总检、签发），所以按「每天补几位新登记 + 每轮推进在办单」
     * 两段式跑，而不是一轮跑完一个患者。
     */
    public static class Checkup {
        /** 总开关：关掉不再登记、也不再推进在办体检单。 */
        private boolean enabled = true;
        /** 开机自动巡检。 */
        private boolean auto = true;
        /** 巡检间隔（分钟）：体检单据按小时级推进，一轮推一档。 */
        private int tickMinutes = 5;
        /** 每天最多登记几位（今日已登记数达到就停手，明天再补）。 */
        private int maxPerDay = 6;
        /** 单轮最多新登记几位。 */
        private int maxNewPerRound = 2;
        /** 登记时段开始小时（含）：体检前台不是 24 小时开窗。 */
        private int startHour = 7;
        /** 登记时段结束小时（不含）。 */
        private int endHour = 17;
        /**
         * 在每个状态每轮最多推进几条（已登记/检查中/待总检/待审核各计）。
         *
         * <p>推进范围不限「今天」：进程重启、夜里停机、演示中途停摆都会留下一批在办单，
         * 只看今天就把它们冻在原地，页面上越积越多。
         */
        private int advancePerRound = 2;
        /** 回溯天数：只收口最近 N 天内的在办单，更早的体检档案不翻出来改。 */
        private int backfillDays = 7;
        /** 指定体检套餐ID（逗号串）：留空则按性别从「已生效且启用」的套餐里自动挑。 */
        private String packageIds = "";
        /** 单步动作失败后的冷却（分钟）：同一单别每轮都撞同一个报错。 */
        private int cooldownMinutes = 10;
        /** 是否顺手把套餐里的检验/检查单在医技站跑完（采样→接收→录结果→审核 / 报到→拍片→写报告→审核）。 */
        private boolean driveTech = true;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isAuto() { return auto; }
        public void setAuto(boolean auto) { this.auto = auto; }
        public int getTickMinutes() { return tickMinutes; }
        public void setTickMinutes(int tickMinutes) { this.tickMinutes = tickMinutes; }
        public int getMaxPerDay() { return maxPerDay; }
        public void setMaxPerDay(int maxPerDay) { this.maxPerDay = maxPerDay; }
        public int getMaxNewPerRound() { return maxNewPerRound; }
        public void setMaxNewPerRound(int maxNewPerRound) { this.maxNewPerRound = maxNewPerRound; }
        public int getStartHour() { return startHour; }
        public void setStartHour(int startHour) { this.startHour = startHour; }
        public int getEndHour() { return endHour; }
        public void setEndHour(int endHour) { this.endHour = endHour; }
        public int getAdvancePerRound() { return advancePerRound; }
        public void setAdvancePerRound(int advancePerRound) { this.advancePerRound = advancePerRound; }
        public int getBackfillDays() { return backfillDays; }
        public void setBackfillDays(int backfillDays) { this.backfillDays = backfillDays; }
        public String getPackageIds() { return packageIds; }
        public void setPackageIds(String packageIds) { this.packageIds = packageIds; }
        public int getCooldownMinutes() { return cooldownMinutes; }
        public void setCooldownMinutes(int cooldownMinutes) { this.cooldownMinutes = cooldownMinutes; }
        public boolean isDriveTech() { return driveTech; }
        public void setDriveTech(boolean driveTech) { this.driveTech = driveTech; }
    }

    /**
     * 普通科间 / 药学 / 其他专科会诊闭环：受邀科室的医师接诊 → 查体出结论 → 回写病历。
     *
     * <p>营养会诊由 {@link Nutrition} 链路负责，这里只收口类别 1/3/4 的单据；
     * 接诊与完成都必须用受邀本科室的医师会话，申请科室账号不能替别科下结论。
     */
    public static class Consult {
        /** 总开关：关掉就不再接诊/完成普通会诊。 */
        private boolean enabled = true;
        /** 开机自动巡检。 */
        private boolean auto = true;
        /** 巡检间隔（分钟）：一轮把待应答/已应答各推一档。 */
        private int tickMinutes = 3;
        /**
         * 首轮延后（秒）：进程起来先探一次，别让「改一版、重启一次」永远等不到会诊。
         *
         * <p>原来是等两个 tick（6 分钟），可岗位池登录完才一分多钟，重启频率一高就一次都没跑过。
         */
        private int firstDelaySeconds = 30;
        /** 岗位池未就绪时的追问间隔（秒）：四十多个账号登录完才谈得上按科室接诊。 */
        private int poolPollSeconds = 20;
        /**
         * 接到单到举手接诊的人工耗时（分钟，[最小, 最大]）。
         *
         * <p>护士站递交、医生看到、处理完手头病人，真实门诊是分钟级；按单据 id 取定值，
         * 同一张单重启前后算出来的耗时一样。
         */
        private int[] acceptDwellMinutes = {2, 8};
        /** 接诊到落结论的人工耗时（分钟，[最小, 最大]）：查体、翻检查、写会诊意见，不是接诊即出结论。 */
        private int[] finishDwellMinutes = {5, 15};
        /**
         * 会话最长空闲（分钟）：超过就先拿这个账号重登一次再动单。
         *
         * <p>会诊单可能躺几个小时才轮到某个科室，池里的 token 早过期；到点用本人账号重新登上去
         * 直接操作，比拿旧 token 撞 401 再记一轮冷却干净。
         */
        private int tokenRefreshMinutes = 20;
        /** 每轮最多处理多少条会诊单（接诊与完成各计）。 */
        private int maxPerRound = 10;
        /** 单步动作失败后的冷却（分钟）：同一单别每轮都撞同一个报错。 */
        private int cooldownMinutes = 15;

        // ── 自动发起普通会诊申请（滚动造数，仅类别 1；营养会诊由营养链路发起） ──

        /** 是否自动发起新的普通会诊申请（科内/科间/全院，由患者所在科室医师提交）。 */
        private boolean applyEnabled = true;
        /** 每天最多新发起多少张（自然日重置，防止刷屏）。 */
        private int maxApplyPerDay = 60;
        /** 单轮最多新发起几张（滚动补量，不一次全发完）。 */
        private int maxApplyPerRound = 1;
        /** 每轮发起一张的概率（0~1）：按 3 分钟一轮、0.15 约合每小时 3 张，页面全天有滚动数据。 */
        private double applyChance = 0.15;
        /** 单轮最多探测几个科室的在院名单（控制接口次数）。 */
        private int maxDeptProbePerRound = 8;
        /** 会诊范围比例：科内 / 全院；剩下的都按科间（科间是住院会诊最常见形态）。 */
        private double inDeptRatio = 0.15;
        private double wholeHospitalRatio = 0.15;
        /** 急会诊占比（急会诊应答时限 10 分钟，接诊耗时另用更短区间）。 */
        private double urgentRatio = 0.10;
        /** 入院满多少分钟的患者才发起会诊：刚办完入院的患者先在本科处理。 */
        private int minStayMinutes = 60;
        /** 急会诊的接诊人工耗时（分钟，[最小, 最大]）：保证在 10 分钟时限内应答，不落成超时红单。 */
        private int[] urgentAcceptDwellMinutes = {1, 3};
        /** 每天每位患者最多被发起几次会诊（自然日）。 */
        private int maxApplyPerPatientPerDay = 1;

        public boolean isApplyEnabled() { return applyEnabled; }
        public void setApplyEnabled(boolean applyEnabled) { this.applyEnabled = applyEnabled; }
        public int getMaxApplyPerDay() { return maxApplyPerDay; }
        public void setMaxApplyPerDay(int maxApplyPerDay) { this.maxApplyPerDay = maxApplyPerDay; }
        public int getMaxApplyPerRound() { return maxApplyPerRound; }
        public void setMaxApplyPerRound(int maxApplyPerRound) { this.maxApplyPerRound = maxApplyPerRound; }
        public double getApplyChance() { return applyChance; }
        public void setApplyChance(double applyChance) { this.applyChance = applyChance; }
        public int getMaxDeptProbePerRound() { return maxDeptProbePerRound; }
        public void setMaxDeptProbePerRound(int maxDeptProbePerRound) { this.maxDeptProbePerRound = maxDeptProbePerRound; }
        public double getInDeptRatio() { return inDeptRatio; }
        public void setInDeptRatio(double inDeptRatio) { this.inDeptRatio = inDeptRatio; }
        public double getWholeHospitalRatio() { return wholeHospitalRatio; }
        public void setWholeHospitalRatio(double wholeHospitalRatio) { this.wholeHospitalRatio = wholeHospitalRatio; }
        public double getUrgentRatio() { return urgentRatio; }
        public void setUrgentRatio(double urgentRatio) { this.urgentRatio = urgentRatio; }
        public int getMinStayMinutes() { return minStayMinutes; }
        public void setMinStayMinutes(int minStayMinutes) { this.minStayMinutes = minStayMinutes; }
        public int[] getUrgentAcceptDwellMinutes() { return urgentAcceptDwellMinutes; }
        public void setUrgentAcceptDwellMinutes(int[] urgentAcceptDwellMinutes) { this.urgentAcceptDwellMinutes = urgentAcceptDwellMinutes; }
        public int getMaxApplyPerPatientPerDay() { return maxApplyPerPatientPerDay; }
        public void setMaxApplyPerPatientPerDay(int maxApplyPerPatientPerDay) { this.maxApplyPerPatientPerDay = maxApplyPerPatientPerDay; }

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isAuto() { return auto; }
        public void setAuto(boolean auto) { this.auto = auto; }
        public int getTickMinutes() { return tickMinutes; }
        public void setTickMinutes(int tickMinutes) { this.tickMinutes = tickMinutes; }
        public int getFirstDelaySeconds() { return firstDelaySeconds; }
        public void setFirstDelaySeconds(int firstDelaySeconds) { this.firstDelaySeconds = firstDelaySeconds; }
        public int getPoolPollSeconds() { return poolPollSeconds; }
        public void setPoolPollSeconds(int poolPollSeconds) { this.poolPollSeconds = poolPollSeconds; }
        public int[] getAcceptDwellMinutes() { return acceptDwellMinutes; }
        public void setAcceptDwellMinutes(int[] acceptDwellMinutes) { this.acceptDwellMinutes = acceptDwellMinutes; }
        public int[] getFinishDwellMinutes() { return finishDwellMinutes; }
        public void setFinishDwellMinutes(int[] finishDwellMinutes) { this.finishDwellMinutes = finishDwellMinutes; }
        public int getTokenRefreshMinutes() { return tokenRefreshMinutes; }
        public void setTokenRefreshMinutes(int tokenRefreshMinutes) { this.tokenRefreshMinutes = tokenRefreshMinutes; }
        public int getMaxPerRound() { return maxPerRound; }
        public void setMaxPerRound(int maxPerRound) { this.maxPerRound = maxPerRound; }
        public int getCooldownMinutes() { return cooldownMinutes; }
        public void setCooldownMinutes(int cooldownMinutes) { this.cooldownMinutes = cooldownMinutes; }
    }

    /**
     * 转科闭环：转出科室医师发起申请 → 转入科室医师用自己科室的账号接收（或转出科室撤销）。
     *
     * <p>转科是「两个科室两位医师」的事：申请单必须落在转出科室医师名下，接收必须落在
     * 转入科室医师名下——HIS 按科室数据范围卡人，不能拿管理员或别科医生顶上。
     * 按天滚动造数：每天补够日配额，单张单子走完「发起 → 等人工耗时 → 接收/撤销」。
     */
    /**
     * 门诊慢特病申请审批仿真：医生按日发起申请，医保岗滚动审核。
     *
     * <p>日常节拍不直接写有效待遇：医生会话调 doctorApplySubmit 产生待审核单，
     * 医保会话调 applyApprove/applyReject 完成院内审核与登记。
     */
    public static class ChronicReg {
        /** 总开关。 */
        private boolean enabled = true;
        /** 开机自动巡检。 */
        private boolean auto = true;
        /** 巡检间隔（分钟）：默认 3 小时一轮，配合每天 3 条 ≈ 分散在白天办理。 */
        private int tickMinutes = 180;
        /** 首轮延后（秒）：等岗位池登录完。 */
        private int firstDelaySeconds = 90;
        /** 岗位池未就绪时的追问间隔（秒）。 */
        private int poolPollSeconds = 20;
        /** 每天最多新提交几条医生申请（自然日重置）。 */
        private int maxPerDay = 3;
        /** 单轮最多新提交几条申请（滚动补量）。 */
        private int maxNewPerRound = 1;
        /** 单轮最多审核多少张仿真待审核申请。 */
        private int approvePerRound = 5;
        /** 审核中驳回比例：材料不足或不符合准入，少量驳回。 */
        private double rejectRate = 0.08;
        /** 长期待遇比例；病种目录未给有效期月数时始终按长期处理。 */
        private double longRate = 0.15;
        /** 会话最长空闲（分钟）：超过先重登再提交。 */
        private int tokenRefreshMinutes = 20;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isAuto() { return auto; }
        public void setAuto(boolean auto) { this.auto = auto; }
        public int getTickMinutes() { return tickMinutes; }
        public void setTickMinutes(int tickMinutes) { this.tickMinutes = tickMinutes; }
        public int getFirstDelaySeconds() { return firstDelaySeconds; }
        public void setFirstDelaySeconds(int firstDelaySeconds) { this.firstDelaySeconds = firstDelaySeconds; }
        public int getPoolPollSeconds() { return poolPollSeconds; }
        public void setPoolPollSeconds(int poolPollSeconds) { this.poolPollSeconds = poolPollSeconds; }
        public int getMaxPerDay() { return maxPerDay; }
        public void setMaxPerDay(int maxPerDay) { this.maxPerDay = maxPerDay; }
        public int getMaxNewPerRound() { return maxNewPerRound; }
        public void setMaxNewPerRound(int maxNewPerRound) { this.maxNewPerRound = maxNewPerRound; }
        public int getApprovePerRound() { return approvePerRound; }
        public void setApprovePerRound(int approvePerRound) { this.approvePerRound = approvePerRound; }
        public double getRejectRate() { return rejectRate; }
        public void setRejectRate(double rejectRate) { this.rejectRate = rejectRate; }
        public double getLongRate() { return longRate; }
        public void setLongRate(double longRate) { this.longRate = longRate; }
        public int getTokenRefreshMinutes() { return tokenRefreshMinutes; }
        public void setTokenRefreshMinutes(int tokenRefreshMinutes) { this.tokenRefreshMinutes = tokenRefreshMinutes; }
    }

    public static class Transfer {
        /** 总开关：关掉就不再发起、也不再处理待接收转科单。 */
        private boolean enabled = true;
        /** 开机自动巡检。 */
        private boolean auto = true;
        /** 巡检间隔（分钟）：滚动发起新单、消化待接收单。 */
        private int tickMinutes = 3;
        /** 首轮延后（秒）：启动后先登岗位池，别一上来就空转。 */
        private int firstDelaySeconds = 30;
        /** 岗位池未就绪时的追问间隔（秒）。 */
        private int poolPollSeconds = 20;
        /** 每天最多发起多少张转科单（按自然日重置，防止一天刷出几百张）。 */
        private int maxPerDay = 16;
        /** 单轮最多新发起几张（滚动补量，不一次全发完）。 */
        private int maxNewPerRound = 2;
        /** 单轮最多拉几个科室的在院名单来找候选患者（控制接口次数）。 */
        private int maxDeptProbePerRound = 10;
        /** 单轮最多处理多少张待接收单（接收 + 撤销各计）。 */
        private int maxAcceptPerRound = 8;
        /** 入院满多少分钟才谈得上转科：刚办完入院的患者不动。 */
        private int minStayMinutes = 60;
        /** 发起后转入科室多久看到并接收（分钟，[最小, 最大]）；按单据 id 取定值，重启前后一致。 */
        private int[] acceptDwellMinutes = {2, 10};
        /** 待接收单里撤销的比例：床位被占/家属改主意/复查后暂不转，不是张张都能成。 */
        private double cancelRatio = 0.12;
        /** 待接收挂多久还没人接就由转出科室撤销（分钟），别一直挂着占患者。 */
        private int overdueCancelMinutes = 120;
        /** 普通转科里转入重症医学科的比例：重症床位是稀缺资源，带口子但不多。 */
        private double icuInRatio = 0.06;
        /** 会话最长空闲（分钟）：超过就先拿这个账号重登一次再动单，免拿过期 token 撞 401。 */
        private int tokenRefreshMinutes = 20;
        /** 单步动作失败后的冷却（分钟）：同一张单/同一位患者别每轮都撞同一个报错。 */
        private int cooldownMinutes = 15;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isAuto() { return auto; }
        public void setAuto(boolean auto) { this.auto = auto; }
        public int getTickMinutes() { return tickMinutes; }
        public void setTickMinutes(int tickMinutes) { this.tickMinutes = tickMinutes; }
        public int getFirstDelaySeconds() { return firstDelaySeconds; }
        public void setFirstDelaySeconds(int firstDelaySeconds) { this.firstDelaySeconds = firstDelaySeconds; }
        public int getPoolPollSeconds() { return poolPollSeconds; }
        public void setPoolPollSeconds(int poolPollSeconds) { this.poolPollSeconds = poolPollSeconds; }
        public int getMaxPerDay() { return maxPerDay; }
        public void setMaxPerDay(int maxPerDay) { this.maxPerDay = maxPerDay; }
        public int getMaxNewPerRound() { return maxNewPerRound; }
        public void setMaxNewPerRound(int maxNewPerRound) { this.maxNewPerRound = maxNewPerRound; }
        public int getMaxDeptProbePerRound() { return maxDeptProbePerRound; }
        public void setMaxDeptProbePerRound(int maxDeptProbePerRound) { this.maxDeptProbePerRound = maxDeptProbePerRound; }
        public int getMaxAcceptPerRound() { return maxAcceptPerRound; }
        public void setMaxAcceptPerRound(int maxAcceptPerRound) { this.maxAcceptPerRound = maxAcceptPerRound; }
        public int getMinStayMinutes() { return minStayMinutes; }
        public void setMinStayMinutes(int minStayMinutes) { this.minStayMinutes = minStayMinutes; }
        public int[] getAcceptDwellMinutes() { return acceptDwellMinutes; }
        public void setAcceptDwellMinutes(int[] acceptDwellMinutes) { this.acceptDwellMinutes = acceptDwellMinutes; }
        public double getCancelRatio() { return cancelRatio; }
        public void setCancelRatio(double cancelRatio) { this.cancelRatio = cancelRatio; }
        public int getOverdueCancelMinutes() { return overdueCancelMinutes; }
        public void setOverdueCancelMinutes(int overdueCancelMinutes) { this.overdueCancelMinutes = overdueCancelMinutes; }
        public double getIcuInRatio() { return icuInRatio; }
        public void setIcuInRatio(double icuInRatio) { this.icuInRatio = icuInRatio; }
        public int getTokenRefreshMinutes() { return tokenRefreshMinutes; }
        public void setTokenRefreshMinutes(int tokenRefreshMinutes) { this.tokenRefreshMinutes = tokenRefreshMinutes; }
        public int getCooldownMinutes() { return cooldownMinutes; }
        public void setCooldownMinutes(int cooldownMinutes) { this.cooldownMinutes = cooldownMinutes; }
    }

    /**
     * 手术室仿真：每天铺几台、排在哪些间和时段、谁主刀、多久巡检一次。
     *
     * <p>rooms / slots 用逗号串而不是 YAML 列表：这两项在演示里经常临时改，
     * 一行写完不用缩进对齐，也免得中文逗号写错解析失败。
     */
    public static class Operation {
        /** 总开关：关掉不铺台、不推进。 */
        private boolean enabled = true;
        /** 开机自动巡检。 */
        private boolean auto = true;
        /** 巡检间隔（秒）：开台/收台的时间误差就在这个量级。 */
        private int tickSeconds = 10;
        /** 当天最多排几台（含已完成的），防止一天无限增长。 */
        private int maxPerDay = 150;
        /** 待排+在途的台次低于这个数就补台：手术室排台是滚动排的，不是早上一次排死。 */
        private int backlog = 20;
        /** 单台计划时长（分钟）：术式目录里没写时长时用它兜底。 */
        private int slotMinutes = 40;
        /** 新排的台至少提前多少分钟通知（公告屏上才有"待开始"可看）。 */
        private int leadMinutes = 15;
        /**
         * 连台间隔（分钟）：同一间两台之间要清场、消毒、换器械。
         *
         * <p>不留这个间隔，四个间一天能排出八十台，上午就排满、下午屏上全灰；
         * 留 15 分钟才是一条真实手术室的节奏——一天三十来台，从早排到晚。
         */
        private int roomGapMinutes = 15;
        /** 白班开台时间：这之前只开急诊值班台。 */
        private String dayStart = "07:30";
        /** 白班收台时间：之后不再排择期，只剩值班间开急诊。 */
        private String dayEnd = "20:00";
        /** 夜班值班手术间（只有一个间，配 1 位值班麻醉）。 */
        private String nightRoom = "20号手术间";
        /** 夜班单台时长（分钟）。 */
        private int nightMinutes = 45;
        /** 夜班新台提前几分钟通知。 */
        private int nightLead = 10;
        /** 夜班两台之间至少空多久（分钟）：现实里夜间急诊是断续来的，不是连台。 */
        private int nightGap = 35;
        /** 夜班同时挂几台（待开始 + 在途），一般 1 台就够。 */
        private int nightPending = 1;
        /** 急诊加台概率：0.15 表示约七台里插一台急诊，直接进最近空出来的手术间。 */
        private double emergencyRate = 0.15;
        /**
         * 择期台被「手术申请人无手术授权」挡下时，退成急诊加台（放行 + 越权留痕）。
         *
         * <p>正常口径已经改成「手术室代术者开单」：申请人落 teams 里的术者，本人有授权就不该被拒。
         * 这个开关只在团队配置写错（术者没授权）时兜底，默认关——开着会让全部台次都带急诊标记。
         */
        private boolean emergencyBypass = false;
        /** 主刀医师员工ID（teams 为空时的兜底；要有手术技术授权，级别不低于术式级别）。 */
        private long surgeonId = 9302L;
        /** 申请人候选岗位（按顺序试）：手术室/麻醉有「手术申请」权限，申请人是谁由 teams 指派的术者决定。 */
        private String applicants = "admin,anesthesia,doctor";
        /**
         * 排台与定版的岗位别名：ipd:surgery:schedule 与 ipd:surgery:confirm 只授 10055 手术室调度
         * （2026-12-17 起从 10042 手术室护士岗收回），所以开单的人与排台的人不是同一个账号。
         * 这个岗位没配/没登成功时退回申请人自己的会话。
         */
        private String dispatchRole = "ordispatch";
        /** 麻醉医师员工ID（单条时兜底；anesthetists 为空才用它）。 */
        private long anesthetistId = 897001347L;
        /**
         * 麻醉医师池，逗号分隔。
         *
         * <p>为什么要一个池：HIS 排台要拦「同一人不能同时分身两台」，一个麻醉医师
         * 就把整院手术压成一条连台的队（一台 90 分钟，一天只出七台）。四个间配四位麻醉，
         * 才排得出真实手术室那种「几个间同时开台、各自连台」的样子。
         *
         * <p>按三级医院评审口径「麻醉科医师 : 手术间 ≥ 1.5 : 1」（教学医院再加 10%，
         * 上海三级综合口径 2 : 1），二十个手术间（19 个择期 + 1 个夜间值班）配 30 位麻醉医师：
         * 白天十九个间各占一位，剩余十位机动接台/顶休/顶夜班，急诊插台也调得动人。
         */
        private String anesthetists = "897001347,897001348,897001349,897001350,897001460,"
                + "897001461,897001462,897001463,897001470,897001471,897001472,897001473,897001474,"
                + "897001475,897001476,897001477,897001478,897001479,897001480,897001481,897001482,"
                + "897001483,897001484,897001485,897001486,897001487,897001488,897001489,897001490,"
                + "897001491";
        /** 手术间，逗号分隔；台次排进最早空出来的那一间。 */
        private String rooms = "1号手术间,2号手术间,3号手术间,4号手术间,5号手术间,6号手术间,7号手术间,8号手术间,9号手术间,10号手术间,11号手术间,12号手术间,13号手术间,14号手术间,15号手术间,16号手术间,17号手术间,18号手术间,19号手术间";
        /**
         * 器械清点护士（员工ID，逗号分隔，第一位洗手、第二位巡回）。
         *
         * <p>二级及以上台次收台前要先建器械清点单并走完术前/关体前/关体后三轮，
         * 清点单上签的是真人（手术室护士 高淑敏、邓雪梅），不是伪造成一个不存在的工号。
         */
        private String countNurses = "8999000000000093007,8999000000000093008";
        /**
         * 手术团队：一个外科科室 + 该科一位有手术授权的术者 + 该科常做的一级术式。
         *
         * <p>为什么按科室成组：手术单的患者科室就是申请科室，术者必须是这个科的人——
         * 让普外医生给心内科患者开一台胸腔闭式引流，在 HIS 里是要被会诊流程挡的。
         * 手术室护士拿自己的权限替术者开单（代录），申请人落术者本人。
         */
        private List<Team> teams = new ArrayList<>();

        public List<Team> getTeams() { return teams; }
        public void setTeams(List<Team> teams) { this.teams = teams; }

        /** 一个手术团队：科室、术者、该科常用一级术式。 */
        public static class Team {
            private Long deptId;
            private String deptName;
            /** 术者员工ID：必须在该科在岗，且在医师台账上有 SURGERY 技术授权。 */
            private Long surgeonId;
            private String surgeonName;
            /** 该科常做的一级术式（逗号分隔，按 TEMPLATES 里的名字匹配；空 = 用全局目录轮转）。 */
            private String ops = "";

            public Long getDeptId() { return deptId; }
            public void setDeptId(Long deptId) { this.deptId = deptId; }
            public String getDeptName() { return deptName; }
            public void setDeptName(String deptName) { this.deptName = deptName; }
            public Long getSurgeonId() { return surgeonId; }
            public void setSurgeonId(Long surgeonId) { this.surgeonId = surgeonId; }
            public String getSurgeonName() { return surgeonName; }
            public void setSurgeonName(String surgeonName) { this.surgeonName = surgeonName; }
            public String getOps() { return ops; }
            public void setOps(String ops) { this.ops = ops; }

            public java.util.List<String> opList() {
                if (ops == null || ops.isBlank()) {
                    return java.util.List.of();
                }
                return java.util.Arrays.stream(ops.split(","))
                        .map(String::trim).filter(s -> !s.isEmpty()).toList();
            }
        }

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isAuto() { return auto; }
        public void setAuto(boolean auto) { this.auto = auto; }
        public int getTickSeconds() { return tickSeconds; }
        public void setTickSeconds(int tickSeconds) { this.tickSeconds = tickSeconds; }
        public int getMaxPerDay() { return maxPerDay; }
        public void setMaxPerDay(int maxPerDay) { this.maxPerDay = maxPerDay; }
        public int getBacklog() { return backlog; }
        public void setBacklog(int backlog) { this.backlog = backlog; }
        public int getSlotMinutes() { return slotMinutes; }
        public void setSlotMinutes(int slotMinutes) { this.slotMinutes = slotMinutes; }
        public int getLeadMinutes() { return leadMinutes; }
        public void setLeadMinutes(int leadMinutes) { this.leadMinutes = leadMinutes; }
        public int getRoomGapMinutes() { return roomGapMinutes; }
        public void setRoomGapMinutes(int roomGapMinutes) { this.roomGapMinutes = roomGapMinutes; }
        public String getDayEnd() { return dayEnd; }
        public void setDayEnd(String dayEnd) { this.dayEnd = dayEnd; }
        public String getDayStart() { return dayStart; }
        public void setDayStart(String dayStart) { this.dayStart = dayStart; }
        public String getNightRoom() { return nightRoom; }
        public void setNightRoom(String nightRoom) { this.nightRoom = nightRoom; }
        public int getNightMinutes() { return nightMinutes; }
        public void setNightMinutes(int nightMinutes) { this.nightMinutes = nightMinutes; }
        public int getNightLead() { return nightLead; }
        public void setNightLead(int nightLead) { this.nightLead = nightLead; }
        public int getNightGap() { return nightGap; }
        public void setNightGap(int nightGap) { this.nightGap = nightGap; }
        public int getNightPending() { return nightPending; }
        public void setNightPending(int nightPending) { this.nightPending = nightPending; }
        public String getAnesthetists() { return anesthetists; }
        public void setAnesthetists(String anesthetists) { this.anesthetists = anesthetists; }
        public String getCountNurses() { return countNurses; }
        public void setCountNurses(String countNurses) { this.countNurses = countNurses; }

        /** 器械清点护士池（去空、去重）；顺序即洗手、巡回。 */
        public java.util.List<Long> countNurseList() {
            java.util.List<Long> out = new java.util.ArrayList<>();
            if (countNurses != null) {
                for (String s : countNurses.split(",")) {
                    String v = s.trim();
                    if (v.isEmpty()) {
                        continue;
                    }
                    try {
                        long id = Long.parseLong(v);
                        if (id > 0 && !out.contains(id)) {
                            out.add(id);
                        }
                    } catch (NumberFormatException ignored) {
                        // 配错了就当没配这一条，收台时会在日志里报缺护士
                    }
                }
            }
            return out;
        }

        /** 麻醉医师池（去空、去重）；没配就用单条 anesthetistId。 */
        public java.util.List<Long> anesthetistList() {
            java.util.List<Long> out = new java.util.ArrayList<>();
            if (anesthetists != null) {
                for (String s : anesthetists.split(",")) {
                    String v = s.trim();
                    if (v.isEmpty()) {
                        continue;
                    }
                    try {
                        long id = Long.parseLong(v);
                        if (id > 0 && !out.contains(id)) {
                            out.add(id);
                        }
                    } catch (NumberFormatException ignored) {
                        // 配错了就当没配这一条，启动日志会暴露只有一个麻醉
                    }
                }
            }
            if (out.isEmpty()) {
                out.add(anesthetistId);
            }
            return out;
        }
        public double getEmergencyRate() { return emergencyRate; }
        public void setEmergencyRate(double emergencyRate) { this.emergencyRate = emergencyRate; }
        public boolean isEmergencyBypass() { return emergencyBypass; }
        public void setEmergencyBypass(boolean emergencyBypass) { this.emergencyBypass = emergencyBypass; }
        /** 申请岗位候选（去空、去重）。排台/核对/开台/完成都沿用最终试通的那个岗位。 */
        public java.util.List<String> applicantList() {
            return java.util.Arrays.stream(applicants.split(","))
                    .map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
        }
        public long getSurgeonId() { return surgeonId; }
        public void setSurgeonId(long surgeonId) { this.surgeonId = surgeonId; }
        public String getApplicants() { return applicants; }
        public void setApplicants(String applicants) { this.applicants = applicants; }
        /** 排台/定版岗位别名（空白则退回申请人会话）。 */
        public String getDispatchRole() {
            return dispatchRole == null ? "" : dispatchRole.trim();
        }
        public void setDispatchRole(String dispatchRole) { this.dispatchRole = dispatchRole; }
        public long getAnesthetistId() { return anesthetistId; }
        public void setAnesthetistId(long anesthetistId) { this.anesthetistId = anesthetistId; }
        public String getRooms() { return rooms; }
        public void setRooms(String rooms) { this.rooms = rooms; }

        /** 手术间清单（去空、去重）。 */
        public java.util.List<String> roomList() {
            return java.util.Arrays.stream(rooms.split(","))
                    .map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
        }
    }

    /**
     * 急诊动线参数。
     *
     * <p>急诊不是「一次跑完」的就诊：登记完要候诊，候诊期间可能复评上调级别，接诊之后又分
     * 留观/转住院/离院/死亡四条出口，留观还要跨小时占床。所以这里配的是状态机的节奏与配比，
     * 而不是单条链路的步骤开关。
     */
    public static class Emergency {
        /** 总开关：关掉不登记、不推进。 */
        private boolean enabled = false;
        /** 开机自动巡检。 */
        private boolean auto = true;
        /** 巡检间隔（秒）：候诊/诊治的压缩时长都在这个量级。 */
        private int tickSeconds = 30;

        /** 接诊科室：急诊内科。分诊护士与急诊医生都是本科室数据范围。 */
        private long deptId = 19580048L;
        private String deptName = "急诊内科";

        /** 同时在诊（未闭环）上限：留观床与医生精力是硬约束。 */
        private int maxInFlight = 6;
        /** 每轮最多登记几位。 */
        private int newPerRound = 1;

        /** 分级配比：I 级濒危 / II 级危重 / III 级急症，剩下按 IV 级非急症。 */
        private double level1Ratio = 0.03;
        private double level2Ratio = 0.12;
        private double level3Ratio = 0.55;

        /** 候诊压缩时长（秒）：I 级应即刻接诊，这里只留出「看一眼再点接诊」的间隔。 */
        private int waitSeconds = 90;
        /** 接诊到处置的压缩时长（秒）。 */
        private int treatSeconds = 120;
        /** 留观观察多久（分钟）再决定转住院或离院。 */
        private int observeMinutes = 60;

        /**
         * 留观超时线（分钟）：留观到这里还没结论，就由「留观超时巡查」接管收尾。
         *
         * <p>正常留观在 {@link #observeMinutes} 内就该有转归；这里留两倍余量，只兜底那些
         * 卡住的单（进程重启被标 INTERRUPTED、转住院一直取不到床、别人造的历史数据）。
         */
        private int observeOverdueMinutes = 120;

        /**
         * 留观硬上限（分钟）：到这条线必须有结论，不许再挂着。
         *
         * <p>真实急诊留观一般 24–48 小时，仿真把时长压缩了 60 倍，8 小时对应 20 天不出结论，
         * 已经是明确的管理问题——巡查到这条线一律办结，不再等医生。
         */
        private int observeHardStopMinutes = 480;

        /** 每轮最多收尾几条超时留观（启动首轮全量扫，不受这个限制）。 */
        private int overdueSweepPerRound = 3;

        /**
         * 每轮最多兜底接诊几条候诊积压（启动首轮全量扫，不受这个限制）。
         *
         * <p>进程重启后被标 INTERRUPTED/ABORTED、或根本没有在途实例的候诊单，
         * 状态机不会再碰；这里直接回读 HIS 把卡住的候诊单按号主医生认领接诊。
         */
        private int waitSweepPerRound = 3;

        /**
         * 诊治中滞留线（分钟）：接诊到这个时长还没结论，就由「诊治中兜底」接管收尾。
         *
         * <p>正常在途实例在 {@link #treatSeconds} 秒内就该出转归；这里留 15 分钟余量，
         * 只兜底那些进程重启被丢、实例中断、历史遗留的卡住单，不抢在途实例的活。
         */
        private int treatStaleMinutes = 15;

        /** 每轮最多收尾几条滞留诊治中（启动首轮全量扫，不受这个限制）。 */
        private int treatSweepPerRound = 3;

        /** 超时留观收住院的配比，剩下的按离院办；I/II 级不论配比一律先试收住院。 */
        private double overdueAdmitRatio = 0.35;

        /**
         * 超时留观按死亡办结的配比（病人在观期间病情恶化）。
         *
         * <p>默认 0：HIS 的死亡登记簿挂在住院单上，急诊宣告死亡没有登记入口，
         * 造出来的死亡只有状态没有登记簿，比不造更糟。等 HIS 补了急诊死亡登记再打开。
         */
        private double overdueDeathRatio = 0.0;

        /** 候诊期间复评的概率：复评只升不降，用来造「级别改过、有流水」的病例。 */
        private double reevalRatio = 0.25;

        /** 接诊后的出口配比：留观 / 转住院 / 死亡，剩下按离院。 */
        private double observeRatio = 0.22;
        private double admitRatio = 0.18;
        private double deathRatio = 0.02;
        /**
         * 急诊转 ICU 的配比：I/II 级危重患者必转 ICU 病区（待分床），
         * 其余分级按此概率模拟「病情突然恶化收入 ICU」。
         */
        private double icuAdmitRatio = 0.25;

        /** 单步失败冷却（分钟）：别每轮撞同一个报错。 */
        private int cooldownMinutes = 15;
        /** 连续多少轮回读 HIS 查不到该急诊记录，按失联兜底收尾。 */
        private int maxNotFoundRounds = 3;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isAuto() { return auto; }
        public void setAuto(boolean auto) { this.auto = auto; }
        public int getTickSeconds() { return tickSeconds; }
        public void setTickSeconds(int tickSeconds) { this.tickSeconds = tickSeconds; }
        public long getDeptId() { return deptId; }
        public void setDeptId(long deptId) { this.deptId = deptId; }
        public String getDeptName() { return deptName; }
        public void setDeptName(String deptName) { this.deptName = deptName; }
        public int getMaxInFlight() { return maxInFlight; }
        public void setMaxInFlight(int maxInFlight) { this.maxInFlight = maxInFlight; }
        public int getNewPerRound() { return newPerRound; }
        public void setNewPerRound(int newPerRound) { this.newPerRound = newPerRound; }
        public double getLevel1Ratio() { return level1Ratio; }
        public void setLevel1Ratio(double level1Ratio) { this.level1Ratio = level1Ratio; }
        public double getLevel2Ratio() { return level2Ratio; }
        public void setLevel2Ratio(double level2Ratio) { this.level2Ratio = level2Ratio; }
        public double getLevel3Ratio() { return level3Ratio; }
        public void setLevel3Ratio(double level3Ratio) { this.level3Ratio = level3Ratio; }
        public int getWaitSeconds() { return waitSeconds; }
        public void setWaitSeconds(int waitSeconds) { this.waitSeconds = waitSeconds; }
        public int getTreatSeconds() { return treatSeconds; }
        public void setTreatSeconds(int treatSeconds) { this.treatSeconds = treatSeconds; }
        public int getObserveMinutes() { return observeMinutes; }
        public void setObserveMinutes(int observeMinutes) { this.observeMinutes = observeMinutes; }
        public int getObserveOverdueMinutes() { return observeOverdueMinutes; }
        public void setObserveOverdueMinutes(int observeOverdueMinutes) { this.observeOverdueMinutes = observeOverdueMinutes; }
        public int getObserveHardStopMinutes() { return observeHardStopMinutes; }
        public void setObserveHardStopMinutes(int observeHardStopMinutes) { this.observeHardStopMinutes = observeHardStopMinutes; }
        public int getOverdueSweepPerRound() { return overdueSweepPerRound; }
        public void setOverdueSweepPerRound(int overdueSweepPerRound) { this.overdueSweepPerRound = overdueSweepPerRound; }
        public int getWaitSweepPerRound() { return waitSweepPerRound; }
        public void setWaitSweepPerRound(int waitSweepPerRound) { this.waitSweepPerRound = waitSweepPerRound; }
        public int getTreatStaleMinutes() { return treatStaleMinutes; }
        public void setTreatStaleMinutes(int treatStaleMinutes) { this.treatStaleMinutes = treatStaleMinutes; }
        public int getTreatSweepPerRound() { return treatSweepPerRound; }
        public void setTreatSweepPerRound(int treatSweepPerRound) { this.treatSweepPerRound = treatSweepPerRound; }
        public double getOverdueAdmitRatio() { return overdueAdmitRatio; }
        public void setOverdueAdmitRatio(double overdueAdmitRatio) { this.overdueAdmitRatio = overdueAdmitRatio; }
        public double getOverdueDeathRatio() { return overdueDeathRatio; }
        public void setOverdueDeathRatio(double overdueDeathRatio) { this.overdueDeathRatio = overdueDeathRatio; }
        public double getReevalRatio() { return reevalRatio; }
        public void setReevalRatio(double reevalRatio) { this.reevalRatio = reevalRatio; }
        public double getObserveRatio() { return observeRatio; }
        public void setObserveRatio(double observeRatio) { this.observeRatio = observeRatio; }
        public double getAdmitRatio() { return admitRatio; }
        public void setAdmitRatio(double admitRatio) { this.admitRatio = admitRatio; }
        public double getDeathRatio() { return deathRatio; }
        public void setDeathRatio(double deathRatio) { this.deathRatio = deathRatio; }
        public double getIcuAdmitRatio() { return icuAdmitRatio; }
        public void setIcuAdmitRatio(double icuAdmitRatio) { this.icuAdmitRatio = icuAdmitRatio; }
        public int getCooldownMinutes() { return cooldownMinutes; }
        public void setCooldownMinutes(int cooldownMinutes) { this.cooldownMinutes = cooldownMinutes; }
        public int getMaxNotFoundRounds() { return maxNotFoundRounds; }
        public void setMaxNotFoundRounds(int maxNotFoundRounds) { this.maxNotFoundRounds = maxNotFoundRounds; }
    }

    /**
     * 出院随访 → 满意度评价闭环。
     *
     * <p>随访任务由 HIS 的定时任务按真实出院记录生成（remark 带 G20-FUV: 前缀）。仿真用公卫医师
     * 岗位逐轮挑几条待随访任务走「开始随访 → 完成随访」，HIS 完成随访时自动发放满意度问卷；
     * 再用门诊办岗位按真人节奏推进发放单：标记已推送、回收答卷（含少量低分自动转投诉）、
     * 标记拒答。全程只走真实 HTTP 接口，不直连业务库。
     */
    public static class FollowupSurvey {
        /** 总开关。 */
        private boolean enabled = true;
        /** 开机自动巡检。 */
        private boolean auto = true;
        /** 巡检间隔（分钟）。 */
        private int tickMinutes = 3;
        /** 启动后首轮延迟（秒）。 */
        private int firstDelaySeconds = 45;
        /** 岗位池未就绪时的追问间隔（秒）。 */
        private int poolPollSeconds = 20;
        /** 单轮最多完成几条随访任务（慢节奏造数）。 */
        private int maxFollowupPerRound = 2;
        /** 每天最多完成几条随访任务（自然日重置）。 */
        private int maxFollowupPerDay = 24;
        /** 单轮最多回收几份答卷。 */
        private int maxAnswerPerRound = 2;
        /** 单轮最多标记几条已推送。 */
        private int maxPushPerRound = 2;
        /** 单轮最多标记几条拒答。 */
        private int maxRefusePerRound = 1;
        /** 问卷刚发放多少分钟内不推进（留出待推送的自然停留）。 */
        private int newDispatchQuietMinutes = 15;
        /** 会话最长空闲（分钟），超时先用本人账号重登再动单。 */
        private int tokenRefreshMinutes = 20;
        /** 低分答卷占比（区间 0~1，低于 60 分自动转投诉）。 */
        private double lowScoreRatio = 0.06;
        /** 单步失败冷却（分钟）。 */
        private int cooldownMinutes = 15;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isAuto() { return auto; }
        public void setAuto(boolean auto) { this.auto = auto; }
        public int getTickMinutes() { return tickMinutes; }
        public void setTickMinutes(int tickMinutes) { this.tickMinutes = tickMinutes; }
        public int getFirstDelaySeconds() { return firstDelaySeconds; }
        public void setFirstDelaySeconds(int firstDelaySeconds) { this.firstDelaySeconds = firstDelaySeconds; }
        public int getPoolPollSeconds() { return poolPollSeconds; }
        public void setPoolPollSeconds(int poolPollSeconds) { this.poolPollSeconds = poolPollSeconds; }
        public int getMaxFollowupPerRound() { return maxFollowupPerRound; }
        public void setMaxFollowupPerRound(int maxFollowupPerRound) { this.maxFollowupPerRound = maxFollowupPerRound; }
        public int getMaxFollowupPerDay() { return maxFollowupPerDay; }
        public void setMaxFollowupPerDay(int maxFollowupPerDay) { this.maxFollowupPerDay = maxFollowupPerDay; }
        public int getMaxAnswerPerRound() { return maxAnswerPerRound; }
        public void setMaxAnswerPerRound(int maxAnswerPerRound) { this.maxAnswerPerRound = maxAnswerPerRound; }
        public int getMaxPushPerRound() { return maxPushPerRound; }
        public void setMaxPushPerRound(int maxPushPerRound) { this.maxPushPerRound = maxPushPerRound; }
        public int getMaxRefusePerRound() { return maxRefusePerRound; }
        public void setMaxRefusePerRound(int maxRefusePerRound) { this.maxRefusePerRound = maxRefusePerRound; }
        public int getNewDispatchQuietMinutes() { return newDispatchQuietMinutes; }
        public void setNewDispatchQuietMinutes(int newDispatchQuietMinutes) { this.newDispatchQuietMinutes = newDispatchQuietMinutes; }
        public int getTokenRefreshMinutes() { return tokenRefreshMinutes; }
        public void setTokenRefreshMinutes(int tokenRefreshMinutes) { this.tokenRefreshMinutes = tokenRefreshMinutes; }
        public double getLowScoreRatio() { return lowScoreRatio; }
        public void setLowScoreRatio(double lowScoreRatio) { this.lowScoreRatio = lowScoreRatio; }
        public int getCooldownMinutes() { return cooldownMinutes; }
        public void setCooldownMinutes(int cooldownMinutes) { this.cooldownMinutes = cooldownMinutes; }
    }

    /**
     * 医疗废物闭环：科室日终登记 → 暂存间交接 → 处置公司处置。
     *
     * <p>粒度按《医疗废物管理条例》的登记口径：产生科室 × 自然日 × 医废类别 × 重量（kg），
     * 不是每台手术一条。科室来源取当日已完成手术的申请科室；没有手术的科室不硬造。
     */
    public static class Waste {
        /** 总开关。 */
        private boolean enabled = true;
        /** 开机自动巡检。 */
        private boolean auto = true;
        /** 首轮延后（秒）：先探岗位池，池子好立刻推一轮。 */
        private int firstDelaySeconds = 60;
        /** 巡检间隔（分钟）：一天里会多次补登记与推进状态。 */
        private int tickMinutes = 30;
        /** 岗位池未就绪时的追问间隔（秒）。 */
        private int poolPollSeconds = 20;
        /** 每轮最多补登记几个科室（控制接口次数）。 */
        private int maxDeptPerRound = 6;
        /** 收集到交接的最短间隔（分钟）：刚登记就交接不符合实际，要有一个暂存过程。 */
        private int handoverAfterMinutes = 45;
        /** 交接到处置的最短间隔（分钟）。 */
        private int disposeAfterMinutes = 30;
        /** 每轮最多推进多少条交接/处置。 */
        private int maxAdvancePerRound = 20;
        /** 每轮最多登记几条（含感染性与损伤性各一条）。 */
        private int maxRegisterPerRound = 12;
        /** 处置单位名称。 */
        private String disposalCompany = "长沙医废处置中心";
        /** 感染性医废单科室单日重量区间（kg）。 */
        private double[] infectiousKg = {1.8, 6.5};
        /** 损伤性医废单科室单日重量区间（kg）。 */
        private double[] sharpKg = {0.3, 1.6};
        /** 病理性医废单科室单日重量区间（kg）：术中切下组织的日汇总。 */
        private double[] pathologicKg = {0.2, 1.2};
        /** 单步失败后的冷却（分钟）。 */
        private int cooldownMinutes = 30;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isAuto() { return auto; }
        public void setAuto(boolean auto) { this.auto = auto; }
        public int getFirstDelaySeconds() { return firstDelaySeconds; }
        public void setFirstDelaySeconds(int firstDelaySeconds) { this.firstDelaySeconds = firstDelaySeconds; }
        public int getTickMinutes() { return tickMinutes; }
        public void setTickMinutes(int tickMinutes) { this.tickMinutes = tickMinutes; }
        public int getPoolPollSeconds() { return poolPollSeconds; }
        public void setPoolPollSeconds(int poolPollSeconds) { this.poolPollSeconds = poolPollSeconds; }
        public int getMaxDeptPerRound() { return maxDeptPerRound; }
        public void setMaxDeptPerRound(int maxDeptPerRound) { this.maxDeptPerRound = maxDeptPerRound; }
        public int getHandoverAfterMinutes() { return handoverAfterMinutes; }
        public void setHandoverAfterMinutes(int handoverAfterMinutes) { this.handoverAfterMinutes = handoverAfterMinutes; }
        public int getDisposeAfterMinutes() { return disposeAfterMinutes; }
        public void setDisposeAfterMinutes(int disposeAfterMinutes) { this.disposeAfterMinutes = disposeAfterMinutes; }
        public int getMaxAdvancePerRound() { return maxAdvancePerRound; }
        public void setMaxAdvancePerRound(int maxAdvancePerRound) { this.maxAdvancePerRound = maxAdvancePerRound; }
        public int getMaxRegisterPerRound() { return maxRegisterPerRound; }
        public void setMaxRegisterPerRound(int maxRegisterPerRound) { this.maxRegisterPerRound = maxRegisterPerRound; }
        public String getDisposalCompany() { return disposalCompany; }
        public void setDisposalCompany(String disposalCompany) { this.disposalCompany = disposalCompany; }
        public double[] getInfectiousKg() { return infectiousKg; }
        public void setInfectiousKg(double[] infectiousKg) { this.infectiousKg = infectiousKg; }
        public double[] getSharpKg() { return sharpKg; }
        public void setSharpKg(double[] sharpKg) { this.sharpKg = sharpKg; }
        public double[] getPathologicKg() { return pathologicKg; }
        public void setPathologicKg(double[] pathologicKg) { this.pathologicKg = pathologicKg; }
        public int getCooldownMinutes() { return cooldownMinutes; }
        public void setCooldownMinutes(int cooldownMinutes) { this.cooldownMinutes = cooldownMinutes; }
    }

    /**
     * 病理闭环：术中或切除标本 → 接收 → 取材/制块/切片 → 初诊 → 审核 → 发布。
     *
     * <p>病理单不是随便造的：只有当日已完成手术、且该患者当日还没有病理单时才登记一张常规石蜡单，
     * 取材部位取术式名。之后每轮每单只推进一步，让「已登记 → 已接收 → 已取材 → 已切片 →
     * 已出报告 → 已审核 → 已发布」这条路在页面上真能看见。
     */
    public static class Pathology {
        /** 总开关。 */
        private boolean enabled = true;
        /** 开机自动巡检。 */
        private boolean auto = true;
        /** 首轮延后（秒）。 */
        private int firstDelaySeconds = 90;
        /** 巡检间隔（分钟）：病理是小时级业务，演示里压到 5 分钟一档。 */
        private int tickMinutes = 5;
        /** 岗位池未就绪时的追问间隔（秒）。 */
        private int poolPollSeconds = 20;
        /** 每轮最多推进几张单（含新建）。 */
        private int maxPerRound = 6;
        /** 收口最近几天没走完的在办单（重启/停机留下的半截单）。 */
        private int backfillDays = 3;
        /** 单张单子某一步失败后的冷却（分钟）。 */
        private int cooldownMinutes = 20;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isAuto() { return auto; }
        public void setAuto(boolean auto) { this.auto = auto; }
        public int getFirstDelaySeconds() { return firstDelaySeconds; }
        public void setFirstDelaySeconds(int firstDelaySeconds) { this.firstDelaySeconds = firstDelaySeconds; }
        public int getTickMinutes() { return tickMinutes; }
        public void setTickMinutes(int tickMinutes) { this.tickMinutes = tickMinutes; }
        public int getPoolPollSeconds() { return poolPollSeconds; }
        public void setPoolPollSeconds(int poolPollSeconds) { this.poolPollSeconds = poolPollSeconds; }
        public int getMaxPerRound() { return maxPerRound; }
        public void setMaxPerRound(int maxPerRound) { this.maxPerRound = maxPerRound; }
        public int getBackfillDays() { return backfillDays; }
        public void setBackfillDays(int backfillDays) { this.backfillDays = backfillDays; }
        public int getCooldownMinutes() { return cooldownMinutes; }
        public void setCooldownMinutes(int cooldownMinutes) { this.cooldownMinutes = cooldownMinutes; }
    }

    /**
     * 血液净化：排班 → 上机 → 下机。
     *
     * <p>真实透析一次 4 小时（上午/下午/夜间三班），演示要能在一个下午走完一轮，
     * 所以「上机后多久允许下机」做成配置（{@code finish-after-minutes}），默认压到 12 分钟；
     * 其它参数仍是真口径（三班时段、机位同时段唯一、超滤量＝透前－透后体重）。
     */
    public static class Dialysis {
        /** 总开关。 */
        private boolean enabled = true;
        /** 开机自动巡检。 */
        private boolean auto = true;
        /** 首轮延后（秒）。 */
        private int firstDelaySeconds = 120;
        /** 巡检间隔（分钟）。 */
        private int tickMinutes = 5;
        /** 岗位池未就绪时的追问间隔（秒）。 */
        private int poolPollSeconds = 20;
        /** 每轮最多推进几张治疗单（含排班）。 */
        private int maxPerRound = 4;
        /** 上机后多少分钟允许下机（演示压缩用，真实 4 小时）。 */
        private int finishAfterMinutes = 12;
        /** 单张单子某一步失败后的冷却（分钟）。 */
        private int cooldownMinutes = 20;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isAuto() { return auto; }
        public void setAuto(boolean auto) { this.auto = auto; }
        public int getFirstDelaySeconds() { return firstDelaySeconds; }
        public void setFirstDelaySeconds(int firstDelaySeconds) { this.firstDelaySeconds = firstDelaySeconds; }
        public int getTickMinutes() { return tickMinutes; }
        public void setTickMinutes(int tickMinutes) { this.tickMinutes = tickMinutes; }
        public int getPoolPollSeconds() { return poolPollSeconds; }
        public void setPoolPollSeconds(int poolPollSeconds) { this.poolPollSeconds = poolPollSeconds; }
        public int getMaxPerRound() { return maxPerRound; }
        public void setMaxPerRound(int maxPerRound) { this.maxPerRound = maxPerRound; }
        public int getFinishAfterMinutes() { return finishAfterMinutes; }
        public void setFinishAfterMinutes(int finishAfterMinutes) { this.finishAfterMinutes = finishAfterMinutes; }
        public int getCooldownMinutes() { return cooldownMinutes; }
        public void setCooldownMinutes(int cooldownMinutes) { this.cooldownMinutes = cooldownMinutes; }
    }

    /**
     * 输血闭环：审批 → 配血 → 发血 → 开始输注 → 结束。
     *
     * <p>一次真实输血从申请到结束要走几个小时（审批、备血、双人核对、输注观察），
     * 演示压到每轮推一步、每单一步之间冷却几分钟；审批与配血仍是真规则（职称档、同型、效期、双人核对）。
     */
    public static class Transfusion {
        /** 总开关。 */
        private boolean enabled = true;
        /** 开机自动巡检。 */
        private boolean auto = true;
        /** 首轮延后（秒）。 */
        private int firstDelaySeconds = 150;
        /** 巡检间隔（分钟）。 */
        private int tickMinutes = 5;
        /** 岗位池未就绪时的追问间隔（秒）。 */
        private int poolPollSeconds = 20;
        /** 每轮每个岗位最多推进几张单。 */
        private int maxPerRound = 3;
        /** 同一张单同一步失败后的冷却（分钟）。 */
        private int cooldownMinutes = 10;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isAuto() { return auto; }
        public void setAuto(boolean auto) { this.auto = auto; }
        public int getFirstDelaySeconds() { return firstDelaySeconds; }
        public void setFirstDelaySeconds(int firstDelaySeconds) { this.firstDelaySeconds = firstDelaySeconds; }
        public int getTickMinutes() { return tickMinutes; }
        public void setTickMinutes(int tickMinutes) { this.tickMinutes = tickMinutes; }
        public int getPoolPollSeconds() { return poolPollSeconds; }
        public void setPoolPollSeconds(int poolPollSeconds) { this.poolPollSeconds = poolPollSeconds; }
        public int getMaxPerRound() { return maxPerRound; }
        public void setMaxPerRound(int maxPerRound) { this.maxPerRound = maxPerRound; }
        public int getCooldownMinutes() { return cooldownMinutes; }
        public void setCooldownMinutes(int cooldownMinutes) { this.cooldownMinutes = cooldownMinutes; }
    }

    /**
     * 错误处置助手（可选）：HIS 的业务异常分不清类型时，交给模型读文案判「换账号 / 换人 / 放弃」。
     *
     * <p>规则表覆盖不了 HIS 的每种说法（同一件冲突有六七种措辞），漏掉的会落到 UNKNOWN。
     * 默认关闭：没配好端点就不该把每次未知异常都变成一次 8 秒超时。端点走 OpenAI 兼容协议，
     * 与 HIS 的 his.ai.* 同一套（本地 Ollama / 内网推理服务都能接）。
     */
    public static class AiArbiter {
        /** 总开关；关掉时未知异常只记一次、不重试（老行为）。 */
        private boolean enabled = false;
        /** chat 端点全 URL，代码不做路径推断。 */
        private String baseUrl = "";
        /** 访问密钥；本地 Ollama 不需要就留空。 */
        private String apiKey = "";
        private String model = "qwen2.5:7b-instruct";
        /** 单次判定超时（毫秒）。判定在写班路径上，不能等太久。 */
        private int timeoutMs = 6000;
        /** 连续失败多少次后熔断，熔断期内不再调模型。 */
        private int failureThreshold = 3;
        /** 熔断时长（秒）。 */
        private int circuitSeconds = 300;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int timeoutMs) { this.timeoutMs = timeoutMs; }
        public int getFailureThreshold() { return failureThreshold; }
        public void setFailureThreshold(int failureThreshold) { this.failureThreshold = failureThreshold; }
        public int getCircuitSeconds() { return circuitSeconds; }
        public void setCircuitSeconds(int circuitSeconds) { this.circuitSeconds = circuitSeconds; }
    }

    /**
     * 病案域造数：归档核验 → 编码任务池 → 病案统计上报 → 急诊交班。
     *
     * <p>这四件事不在门诊/住院动线里：结诊只把病历变成「待归档」，编码任务要人点同步、
     * 上报台账要人生成报文、交班要当班医生签字。用病案质控员(10026)、统计上报员(10051)、
     * 急诊医生(10019) 三个岗位的会话走真实接口，每轮少做几笔，让页面一直有在办的单子。
     *
     * <p>统计上报只在本系统冻结报文，<b>不调用卫健委直报接口</b>；报出时打一行日志写明
     * 「此处应调用哪个接口、参数是什么」，联调照着接即可。
     */
    public static class Archive {
        /** 总开关。 */
        private boolean enabled = true;
        /** 开机自动巡检。 */
        private boolean auto = true;
        /** 巡检间隔（分钟）：半小时一轮，一天约 16 轮，慢节奏补历史积压。 */
        private int tickMinutes = 30;
        /** 启动后首轮延迟（秒）。 */
        private int firstDelaySeconds = 90;
        /** 岗位池未就绪时的追问间隔（秒）。 */
        private int poolPollSeconds = 20;
        /** 单轮最多核验并归档几份（待归档积压六千多，按这个速度慢慢消化）。 */
        private int archivePerRound = 8;
        /** 单轮最多推进几条编码任务（分配→提交→审核）。 */
        private int codeTaskPerRound = 4;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isAuto() { return auto; }
        public void setAuto(boolean auto) { this.auto = auto; }
        public int getTickMinutes() { return tickMinutes; }
        public void setTickMinutes(int tickMinutes) { this.tickMinutes = tickMinutes; }
        public int getFirstDelaySeconds() { return firstDelaySeconds; }
        public void setFirstDelaySeconds(int firstDelaySeconds) { this.firstDelaySeconds = firstDelaySeconds; }
        public int getPoolPollSeconds() { return poolPollSeconds; }
        public void setPoolPollSeconds(int poolPollSeconds) { this.poolPollSeconds = poolPollSeconds; }
        public int getArchivePerRound() { return archivePerRound; }
        public void setArchivePerRound(int archivePerRound) { this.archivePerRound = archivePerRound; }
        public int getCodeTaskPerRound() { return codeTaskPerRound; }
        public void setCodeTaskPerRound(int codeTaskPerRound) { this.codeTaskPerRound = codeTaskPerRound; }
    }
}

