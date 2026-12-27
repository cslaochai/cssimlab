package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.engine.BizSimulationEngine;
import com.cs.simlab.common.profile.SimProfile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 看板背后的三个动作：起、停、看。
 *
 * <p>没有「改剧本」接口：剧本是文件，改完重启进程即可。
 * 提供在线编辑等于把造数器的复杂度抬到配置中心，收益为零。
 */
@RestController
@RequestMapping("/api/sim")
public class SimController {

    private static final Logger log = LoggerFactory.getLogger(SimController.class);

    private final BizSimulationEngine engine;
    private final JourneyService journey;
    private final InfusionService infusion;
    private final RobotDispatchDemandService robotDispatch;
    private final InspectionSimService inspectionSim;
    private final MwlDispatcher mwlDispatcher;
    private final ImagingSodService imagingSod;
    private final InpatientWardService wardService;
    private final EmergencyService emergencyService;
    private final IcuService icuService;
    private final BagNurseService bagNurse;
    private final OperationTheatreService operationTheatre;
    private final PayFlowTrafficService payFlow;
    private final MerchantOnboardService merchantOnboard;
    private final NutritionService nutrition;
    private final ConsultService consult;
    private final FollowupSurveyService followupSurvey;
    private final DaySurgeryService daySurgery;
    private final CheckupService checkup;
    private final TransferService transfer;
    private final ChronicRegService chronicReg;
    private final BizSimProperties props;
    private final ObjectMapper objectMapper;

    public SimController(BizSimulationEngine engine, JourneyService journey,
                         InfusionService infusion, RobotDispatchDemandService robotDispatch,
                         InspectionSimService inspectionSim, MwlDispatcher mwlDispatcher,
                         ImagingSodService imagingSod,
                         InpatientWardService wardService, EmergencyService emergencyService, IcuService icuService,
                         BagNurseService bagNurse,
                         OperationTheatreService operationTheatre, PayFlowTrafficService payFlow,
                         MerchantOnboardService merchantOnboard, NutritionService nutrition,
                         ConsultService consult,
                         FollowupSurveyService followupSurvey,
                         DaySurgeryService daySurgery,
                         CheckupService checkup,
                         TransferService transfer,
                         ChronicRegService chronicReg,
                         BizSimProperties props, ObjectMapper objectMapper) {
        this.engine = engine;
        this.journey = journey;
        this.infusion = infusion;
        this.robotDispatch = robotDispatch;
        this.inspectionSim = inspectionSim;
        this.mwlDispatcher = mwlDispatcher;
        this.imagingSod = imagingSod;
        this.wardService = wardService;
        this.emergencyService = emergencyService;
        this.icuService = icuService;
        this.bagNurse = bagNurse;
        this.operationTheatre = operationTheatre;
        this.payFlow = payFlow;
        this.merchantOnboard = merchantOnboard;
        this.nutrition = nutrition;
        this.consult = consult;
        this.followupSurvey = followupSurvey;
        this.daySurgery = daySurgery;
        this.checkup = checkup;
        this.transfer = transfer;
        this.chronicReg = chronicReg;
        this.props = props;
        this.objectMapper = objectMapper;
    }

    /**
     * 收单流量：手动补一批下单。count=0 用配置的批大小。
     * 平时由定时节拍自动跑，这个口子只是联调时想立刻看到飞线用的。
     */
    @PostMapping("/payflow/run")
    public Map<String, Object> payFlowRun(@RequestParam(defaultValue = "0") int count) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.putAll(payFlow.runOnce(count));
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 收单流量运行态：累计下单/请款/待验/失败与最近一次失败原因。 */
    @GetMapping("/payflow/status")
    public Map<String, Object> payFlowStatus() {
        return payFlow.status();
    }

    /** 商户准入运行态：累计进件/失败、最近一条进件时间与失败原因。只读。 */
    @GetMapping("/merchant-onboard/status")
    public Map<String, Object> merchantOnboardStatus() {
        return merchantOnboard.status();
    }

    /**
     * 结算跑批：手动调一次 {@code POST /api/settlements/run}。
     * 平时每 5 分钟自动跑，这个口子用于联调时立刻生成清算批。
     */
    @PostMapping("/payflow/settle")
    public Map<String, Object> payFlowSettle() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.putAll(payFlow.settleOnce());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /**
     * 护理排班仿真：按科室护士长账号铺班 → 片区科护士长审核 → 护理部主任备案。
     *
     * <p>异步：80 个病区 × 2 周要写几千格，HTTP 同步等会超时。起完立刻返回，
     * 进度与每个病区的结果走 /nurse-roster/status。
     */
    @PostMapping("/nurse-roster/run")
    public Map<String, Object> nurseRosterRun(@RequestParam(required = false) Long wardId,
                                              @RequestParam(required = false) Long deptId,
                                              @RequestParam(defaultValue = "0") int weeks,
                                              @RequestParam(defaultValue = "true") boolean audit,
                                              @RequestParam(defaultValue = "true") boolean file) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.putAll(journey.nurseRoster().runAsync(wardId, deptId, weeks, audit, file));
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 铺班进度：跑到第几个病区、上一次每个病区的提交/审核/备案结果。 */
    @GetMapping("/nurse-roster/status")
    public Map<String, Object> nurseRosterStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.nurseRoster().status());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /**
     * 护理花名册补齐：扫描多病区科室，按「病区数 × 2」补足在职护士（档案 + 护士岗位 + 登录账号）。
     *
     * <p>异步：逐科统计缺额并造人，起完立刻返回，进度走 /nurse-roster/top-up/status。
     */
    @PostMapping("/nurse-roster/top-up/run")
    public Map<String, Object> nurseRosterTopUpRun() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.putAll(journey.nurseRosterTopUp().runAsync());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 花名册补齐进度与上一轮每科结果。 */
    @GetMapping("/nurse-roster/top-up/status")
    public Map<String, Object> nurseRosterTopUpStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.nurseRosterTopUp().status());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /**
     * 全院总值班：医疗/护理/行政/院领导带班四条线，各归口账号排、另一个账号审。
     *
     * <p>同步返回每条约的缺口（权限/归口/资质/点位），量不大（默认 42 天 × 14 个位），
     * 不用异步；dryRun=true 只看缺口不写库。
     */
    @PostMapping("/duty-roster/run")
    public Map<String, Object> dutyRosterRun(@RequestParam(defaultValue = "0") int daysAhead,
                                             @RequestParam(defaultValue = "false") boolean dryRun) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.dutyRoster().run(daysAhead, dryRun));
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 总值班仿真进度与上一轮结果。 */
    @GetMapping("/duty-roster/status")
    public Map<String, Object> dutyRosterStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.dutyRoster().status());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /**
     * 科室医生值班在岗补铺：急诊/住院科室按定额补医生在岗班（岗位出勤通道，不挂号源）。
     *
     * <p>异步：逐科逐周逐日写班并整周提交、审核发布，起完立刻返回，进度走 /duty-doctor/status。
     */
    @PostMapping("/duty-doctor/run")
    public Map<String, Object> dutyDoctorRun() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.putAll(journey.dutyDoctorRoster().runAsync());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 医生值班在岗补铺进度与上一轮每科结果。 */
    @GetMapping("/duty-doctor/status")
    public Map<String, Object> dutyDoctorStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.dutyDoctorRoster().status());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /**
     * 医技岗在岗补铺：检验/检查/病理/超声/康复等医技科室按定额补医技在岗班（岗位出勤通道）。
     *
     * <p>异步：逐科逐周逐日写班并整周提交、审核发布，起完立刻返回，进度走 /duty-tech/status。
     */
    @PostMapping("/duty-tech/run")
    public Map<String, Object> dutyTechRun() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.putAll(journey.dutyTechRoster().runAsync());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 医技在岗补铺进度与上一轮每科结果。 */
    @GetMapping("/duty-tech/status")
    public Map<String, Object> dutyTechStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.dutyTechRoster().status());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /**
     * 行政/前台岗在岗补铺：体检中心前台导诊等行政窗口岗按定额补在岗班（岗位出勤通道）。
     *
     * <p>异步：逐科逐周逐日写班并整周提交、审核发布，起完立刻返回，进度走 /duty-admin/status。
     */
    @PostMapping("/duty-admin/run")
    public Map<String, Object> dutyAdminRun() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.putAll(journey.dutyAdminRoster().runAsync());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 行政/前台在岗补铺进度与上一轮每科结果。 */
    @GetMapping("/duty-admin/status")
    public Map<String, Object> dutyAdminStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.dutyAdminRoster().status());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 医保参保开户看板：开户计数、险种分布、个账合计、最近开户明细。 */
    @GetMapping("/insurance/board")
    public Map<String, Object> insuranceBoard() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.insuranceBoard());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 手动给一个人办医保：造新人 → 医保局端参保开户 → HIS 建档带费别（只建档不挂号）。 */
    @PostMapping("/insurance/enroll")
    public Map<String, Object> insuranceEnroll() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.enrollOnePerson());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 员工离职全流程：建医生 → CA 签发证书 → 办理离职 → 停账号、吊销证书、医务科备案。 */
    @PostMapping("/hr/leave/run")
    public Map<String, Object> hrLeaveRun() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("message", "已执行");
            out.put("data", journey.employeeLeave());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 门诊链路：跑一次，返回每一站的结果，用来定位到底是哪一步不通。 */
    @PostMapping("/journey/once")
    public Map<String, Object> journeyOnce() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.once());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 边角用例：逐条撞异常分支（未缴费签到、重复签到/发药、零元单、退号、库存压线）。 */
    @PostMapping("/journey/edge")
    public Map<String, Object> journeyEdge() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.edge());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 死亡证明四态：开证 → 审核 → 签发 → 打印 → 死因上报 → 作废 → 重开。 */
    @PostMapping("/death/cert/run")
    public Map<String, Object> deathCertRun() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.deathCert());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 病案域造数：归档核验 → 编码任务池 → 统计上报 → 急诊交班；上报只打印外发接口、不调用。 */
    @PostMapping("/archive/run")
    public Map<String, Object> archiveRun() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.archive());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 死亡登记（住院死亡登记簿）：正链 + 尸体处理/报公安/单住院单登记等闸门。 */
    @PostMapping("/death/run")
    public Map<String, Object> deathRun() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.death());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 钱与医保的边角：重复收款、超额、作废、重复退费、发票红冲、医保全链。 */
    @PostMapping("/journey/edge/finance")
    public Map<String, Object> journeyFinanceEdge() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.financeEdge());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 收费域第二批：混合支付、行级部分退费、余额不足、收款码、欠费看板、退费申请闸门。 */
    @PostMapping("/journey/edge/money")
    public Map<String, Object> journeyMoneyEdge() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.moneyEdge());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 财务结算域：记账/红冲、中途与出院结算、退费申请、发票、财务日结。 */
    @PostMapping("/journey/settlement")
    public Map<String, Object> journeySettlement() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.settlement());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** DRG/DIP：分组模拟、按病种付费结算、特例单议申诉。 */
    @PostMapping("/journey/medpay")
    public Map<String, Object> journeyMedpay() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.medpay());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 药事库存链：过期批次是否会被发出、调拨一单两行、供应商退货库位、盘点过账。 */
    @PostMapping("/journey/edge/pharmacy")
    public Map<String, Object> journeyPharmacyEdge() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.pharmacyEdge());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 医技闭环：标本没到就录结果、没拍完先出报告、报告发布后改结果/重复审核、发布报告验签。 */
    @PostMapping("/journey/edge/medtech")
    public Map<String, Object> journeyMedtechEdge() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.medtechEdge());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 住院域：重复入院、床位重复分配、未结算出院、倒填出院时间、跨病区换床、出院释放床位。 */
    @PostMapping("/journey/edge/inpatient")
    public Map<String, Object> journeyInpatientEdge() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.inpatientEdge());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /**
     * 住院一日：建档入院 → 医生开医嘱 → 护士校对 → 护理评估五类量表 →
     * 三测单/护理记录单（白班/小夜/大夜）→ 医嘱执行计费 → 结算出院。
     * count = 同日入院患者数（1~10，默认 1）；返回逐步明细与自检缺口，可直接对照护士站页面看数据。
     */
    @PostMapping("/journey/inpatient/day")
    public Map<String, Object> journeyInpatientDay(@RequestParam(defaultValue = "1") int count,
                                                   @RequestParam(defaultValue = "0") int losDays,
                                                   @RequestParam(required = false) String icdCode,
                                                   @RequestParam(required = false) String diagnosisName) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.inpatientDay(count, losDays, icdCode, diagnosisName));
        } catch (Exception e) {
            // 只回 message 的话，NPE 这种没有一点线索；栈必须留在日志里
            log.error("住院一日场景执行失败", e);
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 可走的闭环清单（行业口径 29 条执行级闭环 + 旁路，逐步补齐）。 */
    @GetMapping("/loop/list")
    public Map<String, Object> loopList() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.loops());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 走一条闭环：逐节点给结论（走通/撞闸门/缺口/缺岗位/未跑）。 */
    @PostMapping("/loop/{code}")
    public Map<String, Object> loopRun(@org.springframework.web.bind.annotation.PathVariable String code) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.loop(code));
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    @GetMapping("/journey/status")
    public Map<String, Object> journeyStatus() {
        Map<String, Object> m = journey.status();
        m.put("wardWatch", wardService.statusMap());
        // 人员目录取数口径：直连 HIS 库（his-db）还是退回接口 + yml 快照；顺带在岗人数/账号数。
        if (journey.pool() != null) {
            m.put("peopleDirectory", journey.pool().directoryStatus());
        }
        return m;
    }

    /**
     * 住院状态机手动触发一轮：准入新收 + 在途患者对账推进。
     * 页面只读观察，不暴露单独开嘱/出院按钮；这里只是把定时巡检立即跑一遍。
     */
    @PostMapping("/journey/inpatient/ward/sweep")
    public Map<String, Object> inpatientWardSweep() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", wardService.sweep());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /**
     * 病案首页「其他诊断 + 手术操作」补数：给存量住院单补 CC/MCC 与术式。
     * 一次性补历史用，不接观察台按钮——日常由住院状态机在出院结算前自动造。
     */
    @PostMapping("/case-coding/sweep")
    public Map<String, Object> caseCodingSweep(@RequestParam(defaultValue = "50") int limit) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", wardService.caseCodingSweep(limit));
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 营养科链路：只读看板（在跑什么、今天产了多少）。 */
    @GetMapping("/nutrition/status")
    public Map<String, Object> nutritionStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", nutrition.status());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 营养科链路：手动推一轮，仅 IDE/直连联调用——观察台不暴露这个按钮。 */
    @PostMapping("/nutrition/sweep")
    public Map<String, Object> nutritionSweep() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", nutrition.sweep());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 日间手术闭环：只读观察台（在途轮次、当日计数、各科室医生/护士岗位与最近动作）。 */
    @GetMapping("/day-surgery/status")
    public Map<String, Object> daySurgeryStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", daySurgery.status());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 日间手术闭环：手动推一轮（评估/安排/完成/离院/随访 + 补新登记），仅 IDE/直连联调用。 */
    @PostMapping("/day-surgery/sweep")
    public Map<String, Object> daySurgerySweep() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", daySurgery.sweep());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 出院随访-满意度闭环运行态：只读观察（随访完成/发放/推送/回收/拒答计数与最近动作）。 */
    @GetMapping("/followup-survey/status")
    public Map<String, Object> followupSurveyStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        try {
            out.put("data", followupSurvey.status());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 普通科间/药学会诊闭环：只读看板（接诊/完成计数、最近动作、各受邀科室岗位）。 */
    @GetMapping("/consult/status")
    public Map<String, Object> consultStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", consult.status());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 普通会诊闭环：手动推一轮（接诊待应答 + 已应答出结论），仅 IDE/直连联调用。 */
    @PostMapping("/consult/sweep")
    public Map<String, Object> consultSweep() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", consult.sweep());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 体检中心闭环：只读看板（今日登记/推进计数、最近动作、体检岗位）。 */
    @GetMapping("/checkup/status")
    public Map<String, Object> checkupStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", checkup.status());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 体检中心闭环：手动推一轮（补登记 + 在办单各推一档），仅 IDE/直连联调用。 */
    @PostMapping("/checkup/sweep")
    public Map<String, Object> checkupSweep() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", checkup.sweep());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 转科闭环：只读看板（今日发起/接收/撤销计数、最近动作）。 */
    @GetMapping("/transfer/status")
    public Map<String, Object> transferStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", transfer.status());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 转科闭环：手动推一轮（消化待接收单 + 按日配额补发起），仅 IDE/直连联调用。 */
    @PostMapping("/transfer/sweep")
    public Map<String, Object> transferSweep() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", transfer.sweep());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /**
     * 给放射科补一个「医技人员(10017)」岗位并签发证书。
     *
     * <p>心电、彩超、骨密度的签到与采集只授给医技人员，而放射科只有检查技师(10023)，
     * 这几张体检单没人接，体检报告就签不出去。只在需要时手工跑一次，跑完再起效于岗位池。
     */
    @PostMapping("/checkup/bootstrap")
    public Map<String, Object> checkupBootstrap() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", checkup.bootstrapMedtech());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /**
     * 采购需求巡检：立即扫一轮（药库水位 + 发药消耗 + 批次效期 + 耗材安全线 + 设备状态），
     * 只有真撑不到覆盖天数才下单。平时每天 00:30 由节拍自己跑，这个口子只给联调时立刻看结果。
     */
    @PostMapping("/journey/procurement/sweep")
    public Map<String, Object> procurementSweep() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.sweepProcurement());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /**
     * 设备维保巡检：立即扫一轮（在用设备里按保养周期挑到期的，设备科登记保养）。
     * 平时每天 07:30 由节拍自己跑，这个口子只给联调时立刻看结果。
     */
    @PostMapping("/journey/maintain/sweep")
    public Map<String, Object> maintainSweep() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.sweepEquipmentMaintain());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /**
     * 急诊动线：立即巡检一轮（按配额登记 + 在途推进复评/接诊/结局）。
     * 平时由定时节拍自己跑，这个口子用于联调时立刻看到变化。
     */
    @PostMapping("/emergency/sweep")
    public Map<String, Object> emergencySweep() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", emergencyService.sweep());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /**
     * 急诊动线：一次性走完一位患者（登记 → 复评 → 接诊 → 结局）。
     * 只用于验证接口与权限是否通；正常造数按 tick 节奏推进，不靠点。
     */
    @PostMapping("/emergency/once")
    public Map<String, Object> emergencyOnce() {
        try {
            return emergencyService.once();
        } catch (Exception e) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("code", 500);
            out.put("message", e.getMessage());
            return out;
        }
    }

    /** 急诊观察台：在诊仿真患者 + 本轮汇总 + HIS 侧急诊看板（只读）。 */
    @GetMapping("/emergency/status")
    public Map<String, Object> emergencyStatus() {
        return emergencyService.statusMap();
    }

    /** ICU 专科监护链路：手动推一轮（入科/监护/出科/出科后恢复期出院）。 */
    @PostMapping("/icu/sweep")
    public Map<String, Object> icuSweep() {
        try {
            return icuService.sweep();
        } catch (Exception e) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("code", 500);
            out.put("message", e.getMessage());
            return out;
        }
    }

    /** ICU 观察台：最近巡检动作 + 出科后恢复期出院队列状态（只读）。 */
    @GetMapping("/icu/status")
    public Map<String, Object> icuStatus() {
        return icuService.status();
    }

    /**
     * 手术室：手动铺一次当天台（申请→排台→术前核对）。
     * 公告屏演示前先把屏撑起来时用；日常走定时巡检，不需要点。
     */
    @PostMapping("/operation/plan")
    public Map<String, Object> operationPlan() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", operationTheatre.planToday());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 手术室：立即巡检一轮（补台 + 按计划时段开台/收台）。 */
    @PostMapping("/operation/tick")
    public Map<String, Object> operationTick() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", operationTheatre.once());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 手术室：今天排了哪几台、哪台在台上、哪台做完（与公告屏同一份数据）。 */
    @GetMapping("/operation/board")
    public Map<String, Object> operationBoard() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        out.put("data", operationTheatre.board());
        return out;
    }

    /**
     * 换泵动线：电量耗尽 → 病区护士申请 → 护士长审批 → 设备科发放 → 旧泵进充电桩。
     * pump 指定换哪台，空则挑电量最低的在用泵；battery 是演示时先压到的电量。
     */
    @PostMapping("/device/swap/run")
    public Map<String, Object> deviceSwap(@RequestParam(required = false) String pump,
                                          @RequestParam(required = false) Double battery) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.swapDevice(pump, battery));
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 设备实时快照（type 可过滤 infusion/asset/robot 等），看板与联调用。 */
    @GetMapping("/device/list")
    public Map<String, Object> deviceList(@RequestParam(required = false) String type) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        out.put("data", journey.deviceSnapshot(type));
        return out;
    }

    /** 电池款设备台账：供电方式 + 实时电量 + 是否靠换电恢复。 */
    @GetMapping("/device/battery")
    public Map<String, Object> deviceBattery() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        out.put("data", journey.batteryDevices());
        return out;
    }

    /** 演示用：把电池款设备电量压到指定值，触发"该换电池了"的提醒。 */
    @PostMapping("/device/battery/force")
    public Map<String, Object> deviceBatteryForce(@RequestParam String device,
                                                  @RequestParam(defaultValue = "12") double pct) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.forceBattery(device, pct));
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /**
     * 演示用：把在输的泵余量压到指定 ml，不用等几小时就能看到「余量不足/输空 → 换瓶待办」。
     * 只改余量，不代替护士换瓶；后续仍要 HIS 执行换瓶、下发 BAG_CHANGED 才会恢复输注。
     */
    @PostMapping("/device/infusion/remaining")
    public Map<String, Object> deviceInfusionRemaining(@RequestParam String device,
                                                       @RequestParam(defaultValue = "10") double ml) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.forceInfusionRemaining(device, ml));
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 现场换电：护士/设备科换电池或换腕带，设备继续用，绑定关系不动。 */
    @PostMapping("/device/battery/replace")
    public Map<String, Object> deviceBatteryReplace(@RequestParam String device,
                                                    @RequestParam(required = false) String operator) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.replaceBattery(device, operator));
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 拔掉/接回市电（插电款设备）：mains=false 转后备电池开始放电。 */
    @PostMapping("/device/power")
    public Map<String, Object> devicePower(@RequestParam String device,
                                           @RequestParam(defaultValue = "true") boolean mains) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.setMains(device, mains));
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 手工上电一台泵（备用泵首次上线），验证用。 */
    @PostMapping("/device/adopt")
    public Map<String, Object> deviceAdopt(@RequestParam String device,
                                           @RequestParam(required = false) String bed,
                                           @RequestParam(required = false, defaultValue = "45") Double rate,
                                           @RequestParam(required = false, defaultValue = "300") Double remaining) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.adoptDevice(device, bed, rate == null ? 45 : rate,
                    remaining == null ? 300 : remaining));
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 手工换绑后立即同步一次（不等 10 秒巡检），看板/联调用。 */
    @PostMapping("/device/bind/sync")
    public Map<String, Object> bindSync() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.syncBindings());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 门诊输液室：跑一位患者的完整在院过程（建档→治疗单→入座→皮试→输注→巡视→结束→打卡缴费）。 */
    @PostMapping("/infusion/once")
    public Map<String, Object> infusionOnce(@RequestParam(defaultValue = "false") boolean skinTest,
                                            @RequestParam(defaultValue = "3") int durationMinutes,
                                            @RequestParam(defaultValue = "true") boolean treatment) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", infusion.once(skinTest, durationMinutes, treatment));
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 门诊输液室常驻仿真：按到院间隔持续收人；minutes>0 时到点停止收人（在院患者继续走完）。 */
    @PostMapping("/infusion/start")
    public Map<String, Object> infusionStart(@RequestParam(required = false, defaultValue = "0") Integer minutes) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("message", "已启动");
            out.put("data", infusion.start(minutes == null ? 0 : minutes));
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    @PostMapping("/infusion/stop")
    public Map<String, Object> infusionStop() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        out.put("message", "已停止收人（在院患者继续走完）");
        out.put("data", infusion.stop());
        return out;
    }

    @GetMapping("/infusion/status")
    public Map<String, Object> infusionStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        out.put("data", infusion.status());
        return out;
    }

    /** 只看输液室实时占用（HIS 看板口径）。 */
    @GetMapping("/infusion/room")
    public Map<String, Object> infusionRoom() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        out.put("data", infusion.roomSnapshot());
        return out;
    }

    /**
     * 换瓶护士：轮询 HIS 换瓶待办，模拟护士到床旁换袋并在 HIS 上执行。
     * 常驻服务启动即自动轮询，这里只留起停与观察口给联调用；看板不暴露按钮。
     */
    @PostMapping("/bagNurse/start")
    public Map<String, Object> bagNurseStart(@RequestParam(required = false, defaultValue = "0") Integer minutes) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("message", "已启动");
            out.put("data", bagNurse.start(minutes == null ? 0 : minutes));
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    @PostMapping("/bagNurse/stop")
    public Map<String, Object> bagNurseStop() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        out.put("message", "已停止轮询（已在路上的护士继续换完）");
        out.put("data", bagNurse.stop());
        return out;
    }

    @GetMapping("/bagNurse/status")
    public Map<String, Object> bagNurseStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        out.put("data", bagNurse.status());
        return out;
    }

    /** 机器人需求发生器常驻：按节奏向 HIS 建配送单，HIS 自动派车；minutes>0 到点停止补单。 */
    @PostMapping("/robotDispatch/start")
    public Map<String, Object> robotDispatchStart(@RequestParam(required = false, defaultValue = "0") Integer minutes) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("message", "已启动");
            out.put("data", robotDispatch.start(minutes == null ? 0 : minutes));
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    @PostMapping("/robotDispatch/stop")
    public Map<String, Object> robotDispatchStop() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        out.put("message", "已停止补单（已下行的任务继续走完）");
        out.put("data", robotDispatch.stop());
        return out;
    }

    @GetMapping("/robotDispatch/status")
    public Map<String, Object> robotDispatchStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        out.put("data", robotDispatch.status());
        return out;
    }

    /** 调度 KPI 快照：状态分布、时长/排队/里程均值与中位值、按车分组完成效率，供看板对照算法版本。 */
    @GetMapping("/robotDispatch/metrics")
    public Map<String, Object> robotDispatchMetrics() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", robotDispatch.metrics());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    // ── 检查仿真：HIS 下发入口 + 看板状态 ──────────────────────

    /** HIS 缴费建单后下发检查单快照（留存待检，未开始排队计时）。 */
    @PostMapping("/medtech/assign")
    public Map<String, Object> medtechAssign(HttpServletRequest request) {
        return receiveInspection(request, false);
    }

    /** HIS 设备科签到后下发到检通知（开始排队计时，到期出结果回调 HIS）。 */
    @PostMapping("/medtech/arrive")
    public Map<String, Object> medtechArrive(HttpServletRequest request) {
        return receiveInspection(request, true);
    }

    /** 检查仿真看板：在检队列 / 已回传 / 失败计数与最近明细。 */
    @GetMapping("/inspectionSim/status")
    public Map<String, Object> inspectionSimStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        out.put("data", inspectionSim.status());
        return out;
    }

    /** 影像工作列表派单器状态：在线设备、已派检查号数。只读，供观察台核对"设备在扫谁"。 */
    @GetMapping("/inspectionSim/mwl")
    public Map<String, Object> inspectionSimMwl() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        out.put("data", mwlDispatcher.stats());
        return out;
    }

    /**
     * 影像链路八时点观察：最近 N 张影像单的申请/到检/上机/扫描/重建/写报告/审核/发布。
     * 只读聚合，缺哪个时点就标缺，齐全率与倒挂都直接给出来。
     */
    @GetMapping("/imaging/sod")
    public Map<String, Object> imagingSod(@RequestParam(defaultValue = "15") int limit) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> data = imagingSod.report(limit);
        out.put("code", data.getOrDefault("code", 200));
        out.put("data", data);
        if (data.containsKey("message")) {
            out.put("message", data.get("message"));
        }
        return out;
    }

    private Map<String, Object> receiveInspection(HttpServletRequest request, boolean arrived) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            byte[] body = request.getInputStream().readAllBytes();
            String timestamp = request.getHeader("X-Sim-Timestamp");
            String nonce = request.getHeader("X-Sim-Nonce");
            String signature = request.getHeader("X-Sim-Signature");
            if (!inspectionSim.verify(timestamp, nonce, signature, body)) {
                out.put("code", 401);
                out.put("message", "仿真下发签名校验失败");
                return out;
            }
            JsonNode payload = objectMapper.readTree(body);
            if (arrived) {
                inspectionSim.arrive(payload);
                // REST 通道同样要派单，两条通道口径一致
                mwlDispatcher.dispatch(payload);
            } else {
                inspectionSim.assign(payload);
            }
            out.put("code", 200);
            out.put("message", "已接收");
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    @PostMapping("/journey/start")
    public Map<String, Object> journeyStart(@RequestParam(required = false) String mode,
                                            @RequestParam(required = false) Integer concurrency,
                                            @RequestParam(required = false) Integer minutes) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("message", "已启动");
            out.put("data", journey.start(mode == null ? "journey" : mode,
                    concurrency == null ? 1 : concurrency,
                    minutes == null ? 0 : minutes));
        } catch (Exception e) {
            log.error("门诊链路启动失败", e);
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    @PostMapping("/journey/stop")
    public Map<String, Object> journeyStop() {
        journey.stop();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        out.put("message", "已停止");
        out.put("data", journey.status());
        return out;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return engine.status();
    }

    @PostMapping("/start")
    public Map<String, Object> start(@RequestParam(required = false) String mode,
                                     @RequestParam(required = false) Integer tps,
                                     @RequestParam(required = false) Integer concurrency,
                                     @RequestParam(required = false) Integer minutes) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            SimProfile profile = new SimProfile(
                    mode == null ? SimProfile.STEADY : mode,
                    tps == null ? props.getDefaultTps() : tps,
                    concurrency == null ? props.getDefaultConcurrency() : concurrency,
                    minutes == null ? props.getDefaultMinutes() : minutes);
            out.put("code", 200);
            out.put("message", "已启动");
            out.put("data", engine.start(profile));
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    @PostMapping("/stop")
    public Map<String, Object> stop() {
        engine.stop();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        out.put("message", "已停止");
        out.put("data", engine.status());
        return out;
    }

    /** 慢特病备案运行态：今日已生成/累计/最近一批记录与失败原因。只读。 */
    @GetMapping("/chronic-reg/status")
    public Map<String, Object> chronicRegStatus() {
        return chronicReg.status();
    }

    /** 立刻跑一轮慢特病备案（按日配额，未到配额才新增；联调/演示补一条用）。 */
    @PostMapping("/chronic-reg/run")
    public Map<String, Object> chronicRegRun() {
        try {
            return chronicReg.sweep();
        } catch (Exception e) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("code", 500);
            out.put("message", e.getMessage());
            return out;
        }
    }
}
