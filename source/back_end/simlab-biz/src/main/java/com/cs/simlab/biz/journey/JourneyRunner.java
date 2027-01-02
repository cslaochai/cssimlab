package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.insurance.MssInsuranceClient;
import com.cs.simlab.biz.persona.AllergyFactory;
import com.cs.simlab.biz.persona.DeptProfile;
import com.cs.simlab.biz.persona.Persona;
import com.cs.simlab.biz.persona.PersonaFactory;
import com.cs.simlab.biz.persona.Vitals;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.FailureKind;
import com.cs.simlab.common.http.FailureLog;
import com.cs.simlab.common.http.FailurePolicy;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.common.metric.MetricsRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 一条门诊动线：建档 → 挂号 → 缴挂号费 → 签到 → 分诊 → 叫号接诊 → 病历+处方 → 结诊
 * → 缴诊疗费 → 药房发药 →（可选）检验/检查出报告。
 *
 * <p>顺序是硬的：签到接口先查挂号单账单，未支付直接拒。所以「先缴费再签到」不是我们的选择，
 * 是 HIS 的规则。任何一步失败即中断，返回断点与原因，交给调用方按站统计。
 */
public final class JourneyRunner {

    private static final Logger log = LoggerFactory.getLogger(JourneyRunner.class);

    private final BizSimProperties props;
    private final JsonHttp http;
    private final MasterDataService master;
    private final RolePool pool;
    private final MetricsRegistry metrics;
    /** 医保局端开户；关掉或不配就是纯自费造数。 */
    private final MssInsuranceClient insurance;
    /** 扫码收款（HIS 出码 → chaipay 付款 → HIS 入账）；关掉或没配就是纯现金收费。 */
    private final ChaipayPayer qrPayer;
    /** 固定种子：患者画像、体征、站点停留时长可复现（0 = 每次不同）。 */
    private final java.util.Random random;

    /** 直连 HIS 库的只读资料口（在岗人员、患者历史病历）：写一律走接口。 */
    private final HisDbDirectory hisDb;

    /** 检验危急值的产生侧：按 HIS 字典阈值概率性录出越界结果，让 HIS 自己判定登记。 */
    private final LabCriticalPlanner criticalPlanner;

    /** 药房在架可用药品集合，5 分钟复用一次，避免每开一张方都翻一遍库存。 */
    private volatile Set<Long> stockedDrugIds;
    private volatile long stockedDrugIdsAt;

    /**
     * 已知没有可用签名证书的员工（姓名）：检验/检查报告审核要落电子签名，
     * 没配证书的人一签就报错。记住一次就不再往他身上试，免得当天几百份报告反复撞同一堵墙。
     */
    private final Set<String> noCertStaff = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * 医生接诊串行锁：同一医生同一时刻只允许一个患者处在「叫号→问诊→结诊」段。
     * key=员工ID；static 保证 reinit 重建 Runner 后仍互斥。虚拟线程下用 ReentrantLock，
     * 不在候诊 dwell 期间持锁（候诊不占医生），结诊提交完成即释放（缴费/发药不占医生）。
     */
    // 医生级接诊锁统一收到 OpdConsultLocks：超时接管 sweep 用 tryLock 与正常接诊互斥。

    public JourneyRunner(BizSimProperties props, JsonHttp http, MasterDataService master,
                         RolePool pool, MetricsRegistry metrics, MssInsuranceClient insurance) {
        this.props = props;
        this.http = http;
        this.master = master;
        this.pool = pool;
        this.metrics = metrics;
        this.insurance = insurance;
        this.qrPayer = new ChaipayPayer(props, http, metrics);
        this.hisDb = HisDbDirectory.from(props);
        this.random = new java.util.Random(props.getSeed() == 0 ? System.nanoTime() : props.getSeed() ^ 0x51A7C3E9L);
        this.criticalPlanner = LabCriticalPlanner.from(props, this.random);
    }

    /** 一步的执行记录，端到端调试时直接打在响应里。 */
    public record StepTrace(String step, boolean ok, int code, String message, long ms) {
    }

    public record Trace(boolean success, String failedStep, String failedReason,
                        VisitSession session, List<StepTrace> steps) {
    }

    private final List<StepTrace> steps = new ArrayList<>();

    public Trace run(boolean withLab, boolean withInspection) {
        return run(null, null, withLab, withInspection);
    }

    /**
     * @param persona 指定患者；传 null 表示「先定科室、再定人」——号源落在哪个科室，
     *                就在那个科室看得见的人群里造人。三岁孩子挂进老年病科这种一眼假的组合，
     *                根因就是以前人先造好、号源再随手挑，两边各抽各的。
     */
    public Trace run(Persona persona, boolean withLab, boolean withInspection) {
        return run(persona, null, withLab, withInspection);
    }

    /**
     * 复诊：档案已经在 HIS 里，跳过建档直接挂号走链路。
     *
     * <p>这是「建了就要用」的落点——新建过一次的患者从池子里再回来，
     * 涨的是就诊次，不再是患者档案。
     */
    public Trace run(ReusedPatient reused, boolean withLab, boolean withInspection) {
        return run(null, reused, withLab, withInspection, null);
    }

    /**
     * 预约到院：号是前几天在 HIS 里约好的，今天本人来了。
     *
     * <p>建档、挂号、挂号费账单都已经落库，这里只接后半程——缴费、签到、分诊、接诊、结诊、发药。
     * 不能再走一次挂号：HIS 按「患者 + 排班 + 就诊类型」判重，同一张预约号重挂必被拒。
     * 没到院的人不进这里，留给日终结转判爽约。
     */
    public Trace run(AdoptedAppoint adopt, boolean withLab, boolean withInspection) {
        return run(null, null, withLab, withInspection, adopt);
    }

    private Trace run(Persona persona, ReusedPatient reused, boolean withLab, boolean withInspection) {
        return run(persona, reused, withLab, withInspection, null);
    }

    private Trace run(Persona persona, ReusedPatient reused, boolean withLab, boolean withInspection,
                      AdoptedAppoint adopt) {
        steps.clear();
        VisitSession s = new VisitSession();

        // 预约到院：号源、科室、医生都由 HIS 那张预约单定死，不重新挑号
        SlotInfo slot;
        if (adopt != null) {
            slot = new SlotInfo(adopt.scheduleId(), adopt.slotId(), adopt.slotTime(),
                    adopt.deptId(), adopt.deptName(), adopt.doctorId(), adopt.doctorName());
        } else {
            // 复诊患者性别已经定了：号源按性别挑科室，男患者不会被挂进妇科/产科
            // （新患者不用：人的性别本来就是按号源科室造的）
            slot = reused == null ? master.nextSlot() : master.nextSlot(reused.gender());
        }
        if (slot == null) {
            return fail(s, "号源", "当天没有可用号源（排班补号失败，检查 journey.dept-id / doctor-id / room-id）");
        }
        DeptProfile profile = DeptProfile.of(slot.deptName());
        if (adopt == null && persona == null && reused == null) {
            persona = PersonaFactory.forDept(slot.deptName());
        }
        // 复诊患者只有年龄、没有生日：按「今天减 N 年」还原一个生日。
        // 体征与过敏史的抽样只看年龄段，不影响链路任何一步。
        // 预约到院的患者：档案在 HIS 里已经存在，性别与年龄就用预约单上的登记值。
        int gender = adopt != null ? adopt.gender()
                : persona != null ? persona.gender() : reused.gender();
        if (adopt != null && gender != 1 && gender != 2) {
            // 档案上性别缺失（9-未知/空）时按就诊科目随机补一个，别让「未知」性别把妇科号挂成男患者
            gender = random.nextBoolean() ? 1 : 2;
        }
        LocalDate birthDate = adopt != null ? LocalDate.now().minusYears(Math.max(1, adopt.age()))
                : persona != null ? persona.birthDate()
                : LocalDate.now().minusYears(Math.max(1, reused.age()));
        int age = adopt != null ? Math.max(1, adopt.age()) : DeptProfile.ageOf(birthDate);
        DeptProfile.Visit visit = profile.visit(gender, random);
        Vitals vitals = Vitals.of(birthDate, gender, feverOf(visit), random);
        // 过敏史跟人走：同一份数据既写病历「过敏史」，也写健康档案的过敏明细
        AllergyFactory.Profile allergy = AllergyFactory.of(birthDate, gender, random);

        s.patientName = adopt != null ? adopt.patientName()
                : persona != null ? persona.name() : reused.patientName();
        s.gender = gender;
        s.maritalStatus = adopt != null ? maritalOf(age)
                : persona != null ? persona.maritalStatus() : reused.maritalStatus();
        s.idCard = adopt != null ? null : persona != null ? persona.idCard() : null;
        s.phone = adopt != null ? null : persona != null ? persona.phone() : null;
        s.age = age;
        s.allergyText = allergy.text();
        s.chiefComplaint = visit.chief();
        s.diagnosis = visit.diagnosis();
        s.diagnosisCode = visit.icd();
        s.diagnosisName = visit.diagnosis();
        s.temperature = vitals.temperature();
        s.pulse = vitals.pulse();
        s.respiration = vitals.respiration();
        s.systolic = vitals.systolic();
        s.diastolic = vitals.diastolic();
        s.height = vitals.height();
        s.weight = vitals.weight();

        s.deptId = slot.deptId();
        s.deptName = slot.deptName();
        s.doctorId = slot.doctorId();
        s.doctorName = slot.doctorName();

        RoleSession cashier = pool.one("cashier");
        // 过敏明细要有 patient:profile:add 的岗位：病区护士 10014 有，门诊分诊护士没有
        RoleSession allergyNurse = pool.one("nurse");
        // 挂号与收费是同一个窗口：HIS 的 opd:appointments:add 只授给了收费员(10015)，
        // 前台导诊(10018) 的岗位职责写明「不挂号、不收费」，拿导诊账号挂号就是 403。
        RoleSession registrar = pool.registrar();
        RoleSession pharmacist = pool.one("pharmacist");
        RoleSession clinical = pool.one("clinical");
        RoleSession lab = pool.one("lab");
        RoleSession inspection = pool.one("inspection");

        boolean insured = false;
        if (adopt != null) {
            // ① 预约到院：档案与挂号单都是提前几天就在 HIS 里建好的，这里只认单、不建单
            s.patientId = adopt.patientId();
            s.patientNo = adopt.patientNo();
            s.registId = adopt.registId();
            s.billId = adopt.billId();
            s.stage = "挂号";
            steps.add(new StepTrace("建档", true, 200, "预约患者调档 " + adopt.patientNo(), 0));
            steps.add(new StepTrace("挂号", true, 200,
                    "预约取号 " + adopt.slotTime() + "（" + adopt.deptName() + "）", 0));
        } else if (reused != null) {
            // ① 调档：老患者直接挂回原档案，复诊不再建一次档。
            // 「建了就要用」的落点——池子里的患者反复回来，涨的是就诊次，不是档案数。
            s.patientId = reused.patientId();
            s.patientNo = reused.patientNo();
            s.stage = "建档";
            steps.add(new StepTrace("建档", true, 200, "调档复用既有患者 " + reused.patientNo(), 0));
        } else {
            // ① 建档
            ObjectNode p = http.mapper().createObjectNode();
            p.put("patientName", s.patientName);
            p.put("gender", s.gender);
            p.put("idCard", s.idCard);
            p.put("birthDate", birthDate.toString());
            p.put("phone", s.phone);
            p.put("address", persona.address());
            p.put("nation", persona.nation());
            p.put("maritalStatus", persona.maritalStatus());
            p.put("bloodType", persona.bloodType());
            p.put("occupation", persona.occupation());
            p.put("cardType", 1);
            p.put("remark", PersonaFactory.SIM_PATIENT_REMARK);
            // 护士在岗时走结构化明细；缺岗位才退回主档文本，避免 HIS 自动迁移出一条「未评估」的重复记录
            if (allergy.hasAllergy() && allergyNurse == null) {
                p.put("allergyHistory", allergy.summary());
            }

            // 先在医保局端参保开户：HIS 只存费别和医保号，个账余额在医保侧，
            // 没有参保档案，挂号/收费走 2301 时医保侧认不到人，个账一分都扣不动。
            String insType = insurance == null ? null
                    : insurance.ensureInsured(s.idCard, s.patientName, s.gender, age);
            insured = insType != null;
            if (insured) {
                p.put("medicalInsuranceType", insType);
                p.put("medicalInsuranceNo", s.idCard);
            }

            CallResult created = call("建档", "/patient/patientUpsert", cashier, p);
            if (!ok(created) && created.message() != null && created.message().contains("已建档")) {
                // HIS 是「一人一档」：这张身份证前几天来过了，再建就被按重复证件号挡回。
                // 真实门诊里这就是窗口最常见的「调档」——按身份证把老档调出来接着走，不是失败。
                CallResult matched = http.get("/patient/matchByIdCard?idCard="
                        + java.net.URLEncoder.encode(s.idCard, java.nio.charset.StandardCharsets.UTF_8), cashier.token());
                if (ok(matched) && matched.data() != null && matched.data().path("id").asLong() > 0) {
                    s.patientId = matched.data().path("id").asLong();
                    s.patientNo = matched.data().path("patientNo").asText("");
                    s.stage = "建档";
                    steps.add(new StepTrace("建档", true, 200, "调档复用既有患者档案", matched.elapsedMs()));
                } else {
                    return fail(s, "建档", created.message());
                }
            } else if (!ok(created)) {
                return fail(s, "建档", created.message());
            } else {
                s.patientId = created.data().path("id").asLong();
                s.patientNo = created.data().path("patientNo").asText("");
                s.stage = "建档";
            }
            if (allergy.hasAllergy() && allergyNurse != null) {
                AllergyWriter.write(http, allergyNurse, s.patientId, allergy);
            }
        }
        // 真实节奏：窗口建卡要排队，不是点一下就好；预约到院的人不建卡，直接去收费窗口
        if (adopt == null) {
            dwell("register");
        }

        // ② 挂号（同时生成队列号与挂号账单）；号段约满就换一个号段重试。
        // 预约到院的号前几天就挂好了，这一段整段跳过——重挂会被 HIS 按「患者 + 排班 + 就诊类型」判重拒掉。
        if (adopt == null) {
            if (registrar == null) {
                return fail(s, "挂号", "缺收费员账号（挂号与收费同窗，HIS 只给 10015 挂号权限）");
            }
            CallResult regist = null;
            java.util.Set<Long> triedSlots = new java.util.HashSet<>();
            for (int attempt = 0; attempt < 5; attempt++) {
                if (attempt == 4) {
                    // 号段全约满：按加号补能再试一次，压测长跑不能停在「号被打光」上
                    master.growCapacity(pool.one("scheduler"), pool.one("outpatient"), registrar);
                    triedSlots.clear();
                }
                // 换号段只在本科室范围内换：跨科换号会让人和科室对不上（老年病科里冒出个三岁娃）
                SlotInfo use = attempt == 0 ? slot : master.nextSlot(slot.deptId(), triedSlots);
                if (use == null) {
                    break;
                }
                triedSlots.add(use.slotId());
                slot = use;
                ObjectNode a = http.mapper().createObjectNode();
                a.put("patientId", s.patientId);
                a.put("scheduleId", use.scheduleId());
                if (use.slotId() > 0) {
                    a.put("slotId", use.slotId());
                }
                if (!use.slotTime().isBlank()) {
                    a.put("slotTime", use.slotTime());
                }
                // 复诊老患者按 VisitTypeEnum 记 2-复诊：HIS 的挂号判重按「患者+排班+就诊类型」，
                // 写成初诊会和这位患者之前的初诊号撞上，整条复诊链路断在窗口。
                // 复诊还要求 revisitSource + revisitRecordId（收费策略按原就诊记录判定）：
                // 原病历 id 属于基础资料回读，直连 HIS 库取最近一份已提交病历；取不到就按初诊挂号。
                boolean revisit = reused != null;
                long originRecordId = 0L;
                if (revisit) {
                    originRecordId = hisDb == null ? 0L : hisDb.latestOutpatientRecordId(s.patientId);
                    revisit = originRecordId > 0;
                }
                a.put("visitType", revisit ? 2 : 1);
                if (revisit) {
                    a.put("revisitSource", 3);
                    a.put("revisitRecordId", originRecordId);
                }
                // 来源按真实门诊的构成摊：窗口 / 自助机 / 网上 / 预约（已经收班的班次按预约取号记）
                a.put("registSource", master.registSource(use));
                regist = call("挂号", "/appoint/appointUpsert", registrar, a);
                if (ok(regist)) {
                    break;
                }
                // 约满换号段；「不可重复」是同一患者撞了同一排班（当天已挂过这一科），
                // 同样换个号段继续——窗口的真实处理就是换医生，不是把患者赶走。
                if (!regist.message().contains("约满") && !regist.message().contains("不可重复")) {
                    break;
                }
                // 这个号段真被约满了：从本地池摘掉，别让下一个患者再撞它
                master.markSlotFull(use);
            }
            if (regist == null || !ok(regist)) {
                return fail(s, "挂号", regist == null ? "没有可用号源" : regist.message());
            }
            s.registId = regist.data().path("id").asLong();
            s.billId = regist.data().path("billId").asLong(0);
            s.queueId = regist.data().path("queueId").asLong(0);
            // 号挂出去了才算占号：看板据此知道这个班次已经看了多少人（HIS 侧的 used_source 由它自己扣）
            master.commitSlot(slot);
        }
        s.deptId = slot.deptId();
        s.deptName = slot.deptName();
        s.doctorId = slot.doctorId();
        s.doctorName = slot.doctorName();
        s.stage = "挂号";

        // 号源可能在本科室内换了医生（约满换号段，不跨科），分诊护士与医生要按最终号源重取，
        // 否则签到会拿另一个医生的队列去打接口，被科室数据范围拒成 403（不是权限缺失，是自己拿错了人）。
        RoleSession triage = pool.triageFor(slot.deptId());
        RoleSession doctor = pool.doctorNamed(slot.deptId(), slot.doctorName());

        // ③ 缴挂号费（不缴则签到被拒）
        dwell("pay");           // 挂号后走到收费窗口排队
        if (!payEncounter(cashier, s.registId, s.billId, 1, insured)) {
            return fail(s, "缴挂号费", lastPayReason);
        }
        s.stage = "缴挂号费";

        // ④ 签到 + ⑤ 分诊
        if (triage == null) {
            return fail(s, "分诊", "本科室没有门诊分诊护士账号（" + s.deptName + "）");
        }
        ObjectNode c = http.mapper().createObjectNode();
        c.put("registId", s.registId);
        CallResult checkIn = call("签到", "/queue/checkInByRegist", triage, c);
        if (!ok(checkIn)) {
            return fail(s, "签到", checkIn.message());
        }
        s.stage = "签到";
        if (s.queueId == 0) {
            s.queueId = resolveQueueId(triage, s.registId, s.deptId, s.doctorId);
        }
        if (s.queueId == 0) {
            return fail(s, "分诊", "签到后查不到排队号");
        }

        ObjectNode t = http.mapper().createObjectNode();
        t.put("queueId", s.queueId);
        t.put("temperature", Double.parseDouble(s.temperature));
        t.put("pulse", s.pulse);
        t.put("respiration", s.respiration);
        t.put("systolicBp", s.systolic);
        t.put("diastolicBp", s.diastolic);
        // 血氧按年龄给：儿童与老人略低一点，但都在正常范围内
        t.put("spo2", age >= 65 ? 95 + random.nextInt(3) : 97 + random.nextInt(3));
        t.put("height", s.height);
        t.put("weight", s.weight);
        t.put("painScore", 0);
        t.put("chiefComplaint", s.chiefComplaint);
        CallResult tri = call("分诊", "/queue/triage/save", triage, t);
        if (!ok(tri)) {
            return fail(s, "分诊", tri.message());
        }
        s.stage = "分诊";

        // ⑥ 叫号接诊：分诊完在候诊区坐着等，真实门诊等十几分钟很常见
        dwell("wait-call");
        if (doctor == null) {
            return fail(s, "接诊", "缺医生账号");
        }
        // 处方方案与检查开关只是本地准备（不推进接诊状态），放锁外算以缩短持锁时间；
        // plans/doInspection 在结诊后的发药、检查段还要用，作用域必须覆盖整个方法。
        RoleSession admin = pool.one("admin");
        boolean dentalVisit = DentalJourneyPlanner.isDental(slot.deptName());
        List<PrescriptionPlan> plans = planPrescriptions(admin, pharmacist, slot.deptName(), visit.diagnosis());
        // 产科、产前诊断不做常规胸片：放射线对胎儿，检查段整段跳过（不是失败）
        boolean doInspection = withInspection && profile.inspectionAllowed();
        List<MasterDataService.PriceItem> labItems = withLab ? pickLabItems(profile, visit) : List.of();
        List<MasterDataService.PriceItem> inspectionItems =
                doInspection ? pickInspectionItems(profile, visit) : List.of();

        // 同一医生串行接诊：拿到该医生的接诊锁后才叫号，问诊+结诊完成才放行下一位。
        // 锁等待发生在候诊 dwell 之后，相当于患者在诊室门口排队，不占用医生问诊时间。
        OpdConsultLocks.lock(doctor.employeeId());
        try {
            ObjectNode callBody = http.mapper().createObjectNode();
            callBody.put("queueId", s.queueId);
            CallResult called = call("接诊", "/queue/callNext", doctor, callBody);
            if (!ok(called)) {
                return fail(s, "接诊", called.message());
            }
            s.stage = "接诊";

            // 医生问诊：真实门诊一个患者约 10-20 分钟（journey.dwell-seconds.consult），
            // 病历和处方是在这之后才写完的；持锁期间该医生不会叫下一位。
            dwell("consult");

            // ⑦ 病历 + 处方（+ 检查/检验申请），一次结诊
            // 处方按真实目录随机开：张数 0~2 张、每张 1~3 味、西药/中成药按科室倾斜。
            // 以前全院共用一味维生素C片，HIS 里看着就像"所有人都没开处方"。
            ObjectNode rec = recordBody(s, slot, plans, labItems, inspectionItems, profile, visit);
            CallResult submitted = submitRecord(doctor, rec);
            if (!ok(submitted) && submitted.message() != null && submitted.message().contains("库存不足")) {
                // 库存页看到的可用量与开方锁库用的是同一件事的两套口径（库存列表含停用/临期批次，
                // 锁库只认在架有效批次），所以「列表看着够、一开方就不足」是常态。
                // 这类失败不判死：强补一批再结一次，药房入库本身也是真实动作。
                String forced = forceRestockAll(pharmacist, pool.one("warehouse"), plans);
                if (forced == null) {
                    submitted = call("结诊", "/medicalRecord/recordSubmitDirect", doctor, rec);
                } else {
                    log.warn("强补库存失败：{}", forced);
                }
            }
            if (!ok(submitted)) {
                return fail(s, "结诊", submitted.message());
            }
            s.recordId = parseLong(submitted.data().asText(""), 0);
            s.stage = "结诊";
        } finally {
            OpdConsultLocks.unlock(doctor.employeeId());
        }

        Long dentalExamId = null;
        if (dentalVisit) {
            dentalExamId = createDentalExam(doctor, s, visit.diagnosis());
            createDentalTreatments(doctor, s, visit.diagnosis(), dentalExamId);
        }

        // ⑧ 缴诊疗费
        if (!payEncounter(cashier, s.registId, 0, 2, insured)) {
            // 0 元单（只开了不收钱的处置）不算失败
            if (!lastPayReason.startsWith("NO_FEE")) {
                return fail(s, "缴诊疗费", lastPayReason);
            }
        }
        s.stage = "缴费";

        if (dentalVisit) {
            executeDentalTreatments(doctor, s);
        }

        // 去药房窗口排队取药
        dwell("wait-pharmacy");

        // ⑨ 药房：药师审方 → 整单发药（处方查询用医生岗位，收费/药房岗位没有该患者的数据范围）
        boolean signed = false;
        if (pharmacist != null && !plans.isEmpty()) {
            List<Long> rxIds = findPrescriptions(doctor, s);
            if (rxIds.isEmpty()) {
                return fail(s, "发药", "缴费后查不到处方");
            }
            // 本次可能开了两张处方（西药 + 中成药），逐张审方、逐张发药
            for (Long rxId : rxIds) {
                s.prescriptionId = rxId;
                ObjectNode audit = http.mapper().createObjectNode();
                audit.put("prescriptionId", rxId);
                audit.put("auditResult", 1);
                audit.put("auditOpinion", "用法用量适宜");
                audit.put("pin", props.getJourney().getSignPin());
                CallResult audited = call("审方", "/prescription/audit", doctor, audit);
                if (!ok(audited)) {
                    // 审方要带医生电子签名：签名证书没过 CA 签发（cert_status=0）时必然失败，
                    // 而发药明细正是审方通过时才生成的；同理检验/检查的费用也只在有签结诊时才记。
                    // 本机签名证书不可用时跳过这两段，不把整条动线判死。
                    log.warn("审方未通过（签名证书未签发），跳过发药：{}", audited.message());
                    steps.add(new StepTrace("发药", false, 0, "跳过：签名证书未签发", 0));
                    s.stage = "发药跳过";
                    break;
                }
                signed = true;
                ObjectNode d = http.mapper().createObjectNode();
                d.put("prescriptionId", rxId);
                CallResult disp = call("发药", "/charge/dispensing/dispenseByPrescription", pharmacist, d);
                if (!ok(disp)) {
                    return fail(s, "发药", disp.message());
                }
                s.stage = "发药";
                s.dispensed = true;
            }
        }

        // ⑩ 检验出报告
        if (withLab && lab != null && !labItems.isEmpty()) {
            // 报告医师与审核医师必须是两个人（HIS 硬校验），审核人从同岗位另取一位
            String labErr = signed ? runLaboratory(lab, pickLabAuditors(lab), s)
                    : skipStep(s, "检验", "跳过：无签结诊不记检验费，申请单不会转检验记录");
            if (labErr != null) {
                return fail(s, "检验", labErr);
            }
            s.stage = "检验";
        }

        // ⑪ 检查执行与审核
        if (doInspection && inspection != null && !inspectionItems.isEmpty()) {
            String insErr = signed ? runInspection(inspection, pool.one("radiodoc"), pool.one("radioaudit"), s)
                    : skipStep(s, "检查", "跳过：无签结诊不记检查费，申请单不会转执行单");
            if (insErr != null) {
                return fail(s, "检查", insErr);
            }
            s.stage = "检查";
        }

        return new Trace(true, "", "", s, List.copyOf(steps));
    }

    /**
     * 签到接口只返回 void，排队号要自己查回来：分诊台当天队列按科室捞，用就诊号对上。
     */
    /** 预约到院患者的婚姻状态：档案里没带，按年龄补一个（1-已婚 2-离异 3-丧偶 0-未婚）。 */
    private int maritalOf(int age) {
        if (age < 22) {
            return 0;
        }
        int roll = random.nextInt(100);
        if (roll < 88) {
            return 1;
        }
        return roll < 96 ? 2 : 3;
    }

    private long resolveQueueId(RoleSession triage, long registId, long deptId, long doctorId) {
        // 分诊台按科室捞当天队列：并发下当天几百条，按医生收窄再翻页，直到对上就诊号
        for (int attempt = 0; attempt < 3; attempt++) {
            for (int page = 1; page <= 5; page++) {
                String path = "/queue/listPage?deptId=" + deptId + "&visitDate=" + LocalDate.now()
                        + "&pageNum=" + page + "&pageSize=200&registTypes=1,2,3,4&doctorId=" + doctorId;
                CallResult r = http.get(path, triage.token());
                if (!ok(r)) {
                    log.warn("查排队号失败：{}", r.message());
                    return 0;
                }
                JsonNode records = r.data().path("records");
                if (records.isEmpty()) {
                    break;
                }
                for (JsonNode n : records) {
                    if (n.path("registId").asLong() == registId) {
                        return n.path("id").asLong();
                    }
                }
            }
            try {
                Thread.sleep(800);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return 0;
            }
        }
        return 0;
    }

    // ── 病历体 ─────────────────────────────────────────────
    /**
     * 病历内容全部跟着「科室 + 年龄」出：主诉、现病史、诊断（含 ICD）、查体阳性体征、诊疗计划，
     * 再叠一套与年龄相称的生命体征。以前这些字段全院共用一份「反复头晕 3 天」模板，
     * 于是小儿内科三岁患儿的病历上写着「否认高血压、糖尿病史」，查体身高一米六八——
     * 数据能跑通，但演示时被临床的人看一眼就问「这谁编的」。
     */
    private ObjectNode recordBody(VisitSession s, SlotInfo slot, List<PrescriptionPlan> plans,
                                  List<MasterDataService.PriceItem> labItems,
                                  List<MasterDataService.PriceItem> inspectionItems,
                                  DeptProfile profile, DeptProfile.Visit visit) {
        ObjectNode b = http.mapper().createObjectNode();
        b.put("patientId", s.patientId);
        b.put("patientNo", s.patientNo);
        b.put("patientName", s.patientName);
        b.put("registId", s.registId);
        b.put("queueId", s.queueId);
        b.put("deptId", s.deptId);
        b.put("deptName", s.deptName);
        b.put("doctorId", s.doctorId);
        b.put("doctorName", s.doctorName);
        // 结诊九项硬性必填：主诉/现病史/过敏史/既往史/个人史/家族史/体温/收缩压/诊断
        b.put("chiefComplaint", visit.chief());
        b.put("presentIllness", visit.present());
        b.put("allergyHistory", s.allergyText);
        b.put("pastHistory", profile.pastHistory(s.age));
        b.put("personalHistory", profile.personalHistory(s.age));
        b.put("familyHistory", "否认家族遗传病史");
        b.put("marriageHistory", DeptProfile.marriageHistory(s.age, s.maritalStatus, profile.childless()));
        b.put("temperature", s.temperature);
        b.put("pulse", String.valueOf(s.pulse));
        b.put("respiration", String.valueOf(s.respiration));
        b.put("systolicPressure", String.valueOf(s.systolic));
        b.put("diastolicPressure", String.valueOf(s.diastolic));
        applyExam(b, s.age, s.pulse, visit);
        b.put("diagnosis", s.diagnosis);
        b.put("diagnosisCode", s.diagnosisCode);
        // 诊断名与诊断正文同源：只有名称没有编码的病历，质控会按 C06 扣分，DRG 也入不了组
        b.put("diagnosisName", s.diagnosisName);
        boolean dentalRecord = DentalJourneyPlanner.isDental(profile.dept());
        b.put("treatmentPlan", dentalRecord
                ? DentalJourneyPlanner.treatmentPlan(visit.diagnosis())
                : profile.plan());
        b.put("operationType", 2);
        b.put("pin", props.getJourney().getSignPin());

        if (!plans.isEmpty()) {
            ArrayNode rxs = b.putArray("prescriptions");
            for (PrescriptionPlan plan : plans) {
                ObjectNode rx = rxs.addObject();
                rx.put("prescriptionType", plan.type());
                ArrayNode details = rx.putArray("details");
                for (MasterDataService.Drug d : plan.drugs()) {
                    ObjectNode dt = details.addObject();
                    dt.put("drugId", d.id());
                    dt.put("drugName", d.name());
                    dt.put("specification", d.specification());
                    dt.put("unit", d.unit());
                    dt.put("singleDosage", dosageOf(d.name(), d.unit()));
                    dt.put("frequency", frequencyOf(d.name()));
                    dt.put("route", routeOf(d.name()));
                    dt.put("quantity", new BigDecimal(quantityOf()));
                    dt.put("duration", durationOf());
                    dt.put("remark", remarkOf(d.name()));
                }
            }
        }
        if (!labItems.isEmpty()) {
            ArrayNode arr = b.putArray("laboratoryApplies");
            for (MasterDataService.PriceItem item : labItems) {
                ObjectNode it = arr.addObject();
                it.put("itemId", item.id());
                it.put("itemName", item.name());
                it.put("specimenType", specimenOf(item.name()));
                it.put("purpose", dentalRecord
                        ? DentalJourneyPlanner.labPurpose(visit.diagnosis())
                        : profile.labPurpose());
                it.put("clinicalDiagnosis", s.diagnosis);
                it.put("isFasting", isFastingOf(item.name()));
                it.put("isEmergency", 0);
            }
        }
        if (!inspectionItems.isEmpty()) {
            ArrayNode arr = b.putArray("inspectionApplies");
            for (MasterDataService.PriceItem item : inspectionItems) {
                ObjectNode it = arr.addObject();
                it.put("itemId", item.id());
                it.put("itemName", item.name());
                // 部位跟着选中的项目走，别写「腹部」却开了胸片
                it.put("bodyPart", bodyPartOf(item.name()));
                it.put("purpose", dentalRecord
                        ? DentalJourneyPlanner.inspectionPurpose(visit.diagnosis())
                        : profile.inspectionPurpose());
                it.put("clinicalDiagnosis", s.diagnosis);
                it.put("isEmergency", 0);
            }
        }
        return b;
    }

    private List<MasterDataService.PriceItem> pickLabItems(DeptProfile profile,
                                                            DeptProfile.Visit visit) {
        if (DentalJourneyPlanner.isDental(profile.dept())) {
            return DentalJourneyPlanner.labs(visit.diagnosis(),
                    master.labPool(pool.one("admin")));
        }
        return pickLabItems();
    }

    private List<MasterDataService.PriceItem> pickInspectionItems(DeptProfile profile,
                                                                   DeptProfile.Visit visit) {
        if (DentalJourneyPlanner.isDental(profile.dept())) {
            return DentalJourneyPlanner.inspections(visit.diagnosis(),
                    master.inspectionPool(pool.one("admin")));
        }
        return pickInspectionItems();
    }

    /**
     * 检验开单：常规两项（血/尿）打底，再按概率叠一生化项和一项专项。
     *
     * <p>三甲门诊的检验不是「查个血常规」——血常规+尿常规+肝肾功/血糖是基本盘，
     * 有指征再上心肌酶、凝血、糖化。开单结构决定了次均费用，这一层不铺开，
     * 后面的记账和结算再真实也撑不起来。
     */
    private List<MasterDataService.PriceItem> pickLabItems() {
        List<MasterDataService.PriceItem> complete = master.labPool(pool.one("admin"));
        List<MasterDataService.PriceItem> out = new ArrayList<>();
        if (complete.isEmpty()) {
            MasterDataService.Item fallback = master.labItem(pool.one("admin"));
            if (fallback != null) {
                out.add(new MasterDataService.PriceItem(fallback.id(), "血常规", "", new BigDecimal("25")));
            }
            return out;
        }
        List<MasterDataService.PriceItem> routine = band(complete, 0, 40);
        List<MasterDataService.PriceItem> bio = band(complete, 40, 200);
        List<MasterDataService.PriceItem> special = band(complete, 200, Integer.MAX_VALUE);
        out.addAll(sample(routine, 2));
        if (!bio.isEmpty() && random.nextDouble() < 0.70) {
            out.add(bio.get(random.nextInt(bio.size())));
        }
        if (!special.isEmpty() && random.nextDouble() < 0.12) {
            out.add(special.get(random.nextInt(special.size())));
        }
        return out;
    }

    /**
     * 检查开单：按 60% 的就诊检查率开一项，普通影像（DR/彩超）与 CT/MR 按 3:1 出。
     *
     * <p>三甲门诊检查率本来就在四到五成，全开和全不开都不像真账；一次只开一张检查单，
     * 医技那一段报到-检查-报告-审核才不会留半截在「待检查」。
     */
    private List<MasterDataService.PriceItem> pickInspectionItems() {
        List<MasterDataService.PriceItem> complete = master.inspectionPool(pool.one("admin"));
        List<MasterDataService.PriceItem> out = new ArrayList<>();
        if (complete.isEmpty()) {
            MasterDataService.Item fallback = master.inspectionItem(pool.one("admin"));
            if (fallback != null) {
                out.add(new MasterDataService.PriceItem(fallback.id(), "胸部正位片", "", new BigDecimal("80")));
            }
            return out;
        }
        if (random.nextDouble() >= 0.60) {
            return out;
        }
        List<MasterDataService.PriceItem> plain = band(complete, 0, 300);
        List<MasterDataService.PriceItem> advanced = band(complete, 300, Integer.MAX_VALUE);
        boolean useAdvanced = !advanced.isEmpty() && random.nextDouble() < 0.25;
        List<MasterDataService.PriceItem> from = useAdvanced ? advanced : plain;
        if (from.isEmpty()) {
            from = complete;
        }
        out.add(from.get(random.nextInt(from.size())));
        return out;
    }

    private List<MasterDataService.PriceItem> band(List<MasterDataService.PriceItem> complete, int low, int high) {
        List<MasterDataService.PriceItem> out = new ArrayList<>();
        for (MasterDataService.PriceItem it : complete) {
            double price = it.price().doubleValue();
            if (price >= low && price < high) {
                out.add(it);
            }
        }
        return out;
    }

    private List<MasterDataService.PriceItem> sample(List<MasterDataService.PriceItem> from, int count) {
        List<MasterDataService.PriceItem> out = new ArrayList<>();
        if (from.isEmpty()) {
            return out;
        }
        java.util.List<MasterDataService.PriceItem> bag = new ArrayList<>(from);
        java.util.Collections.shuffle(bag, random);
        for (int i = 0; i < count && i < bag.size(); i++) {
            out.add(bag.get(i));
        }
        return out;
    }

    private String specimenOf(String itemName) {
        if (itemName.contains("尿")) {
            return "尿液";
        }
        if (itemName.contains("便") || itemName.contains("粪")) {
            return "粪便";
        }
        if (itemName.contains("痰")) {
            return "痰液";
        }
        return "静脉血";
    }

    private int isFastingOf(String itemName) {
        return itemName.contains("血糖") || itemName.contains("血脂") || itemName.contains("肝功")
                || itemName.contains("肾功") || itemName.contains("生化") ? 1 : 0;
    }

    private String bodyPartOf(String itemName) {
        String[][] map = {
                {"胸", "胸部"}, {"肺", "胸部"}, {"心", "心脏"}, {"冠", "心脏"},
                {"腹", "腹部"}, {"肝胆", "腹部"}, {"脾", "腹部"}, {"胰", "腹部"}, {"肾", "腹部"},
                {"颅", "颅脑"}, {"脑", "颅脑"}, {"头", "颅脑"},
                {"颈", "颈部"}, {"甲状腺", "颈部"}, {"喉", "颈部"},
                {"牙", "口腔颌面部"}, {"口腔", "口腔颌面部"}, {"颌", "口腔颌面部"},
                {"乳腺", "乳腺"}, {"盆腔", "盆腔"}, {"子宫", "盆腔"}, {"前列腺", "盆腔"},
                {"脊柱", "脊柱"}, {"腰", "脊柱"}, {"骨", "四肢"}, {"关节", "四肢"}, {"膝", "四肢"},
        };
        for (String[] pair : map) {
            if (itemName.contains(pair[0])) {
                return pair[1];
            }
        }
        return "胸部";
    }

    /**
     * 检查所见随项目走：胸部 DR 写肺纹理、腹部彩超写回声、心电图写心律。
     *
     * <p>报告模板不跟项目挂钩时，腹部彩超的记录上会挂出一段「双肺野清晰」，
     * 这种穿帮比数字少更致命。
     *
     * @return [检查方法, 检查所见, 检查结论, 报告正文]
     */
    private String[] inspectionNarrative(String itemName, String diagnosis) {
        String method = itemName == null || itemName.isBlank() ? "胸部正位 DR" : itemName;
        String part = bodyPartOf(method);
        if (DentalJourneyPlanner.isDental(part) || method.contains("牙") || method.contains("颌")) {
            String finding;
            String conclusion;
            if (diagnosis != null && diagnosis.contains("牙周炎")) {
                finding = "牙槽骨可见不同程度水平吸收，牙周膜间隙稍增宽，未见明显颌骨占位性病变";
                conclusion = "牙周炎影像学表现，建议结合临床行牙周基础治疗";
            } else if (diagnosis != null && (diagnosis.contains("牙髓炎") || diagnosis.contains("根尖周"))) {
                finding = "患牙牙体硬组织低密度影近髓腔，根尖周可见低密度影，牙周膜间隙增宽";
                conclusion = "患牙牙体牙髓及根尖周炎性改变，建议根管治疗";
            } else {
                finding = "牙列及颌骨形态未见明显异常，未见明确骨折、占位或根尖周低密度影";
                conclusion = "口腔颌面部影像未见明显异常";
            }
            return new String[]{method, finding, conclusion, "影像所见：" + finding + "。\n结论：" + conclusion + "。"};
        }
        if (method.contains("心电")) {
            String finding = "窦性心律，心率 76 次/分，各导联未见明显 ST-T 改变";
            return new String[]{method, finding, "窦性心律，未见明显异常",
                    finding + "。\n结论：窦性心律，未见明显异常心电图。"};
        }
        if (method.contains("超声") || method.contains("彩超")) {
            String finding = part + "各脏器大小形态正常，实质回声均匀，未见明显占位性病变，血流信号未见异常";
            return new String[]{method, finding, part + "超声未见明显异常",
                    finding + "。\n结论：" + part + "超声未见明显异常。"};
        }
        if (method.contains("CT") || method.contains("MR") || method.contains("核磁")) {
            String finding = part + "平扫未见明显异常密度影，中线结构居中，各叶各段支气管通畅，纵隔内未见肿大淋巴结";
            return new String[]{method, finding, part + "平扫未见明显异常",
                    finding + "。\n结论：" + part + "平扫未见明显异常。"};
        }
        String finding = part + "未见明显实质性病变，心影大小形态正常，双侧膈面光滑，肋膈角锐利";
        return new String[]{method, finding, part + "未见明显异常",
                finding + "。\n结论：" + part + "未见明显异常。"};
    }

    /**
     * 查体七项：先按人群给一份「无阳性发现」的底稿，再用科室案例覆盖出问题的那一处。
     * 儿童写「心音有力」、老人写「反应略迟缓」，这些细节比数字更能说明这一段不是模板灌进去的。
     */
    private void applyExam(ObjectNode b, int age, int pulse, DeptProfile.Visit visit) {
        if (age < 14) {
            b.put("generalCondition", "神志清，精神可，营养中等，查体合作");
            b.put("skinMucosa", "皮肤黏膜无黄染，弹性可，未见皮疹及出血点");
            b.put("headNeck", "双瞳等大等圆，对光反射灵敏");
            b.put("chestLung", "双肺呼吸音清，未闻及干湿啰音");
            b.put("heart", "心率 " + pulse + " 次/分，律齐，心音有力，未闻及杂音");
            b.put("abdomen", "腹平软，肝脾未触及，无压痛");
            b.put("spineLimbs", "脊柱四肢无畸形，活动自如");
        } else if (age >= 65) {
            b.put("generalCondition", "神志清，精神可，反应略迟缓，查体合作");
            b.put("skinMucosa", "皮肤弹性稍差，未见黄染及出血点");
            b.put("headNeck", "双瞳等大等圆，对光反射稍钝");
            b.put("chestLung", "双肺呼吸音略低，未闻及明显干湿啰音");
            b.put("heart", "心率 " + pulse + " 次/分，律齐，各瓣膜听诊区未闻及明显杂音");
            b.put("abdomen", "腹平软，无压痛及反跳痛");
            b.put("spineLimbs", "脊柱轻度退行性变，四肢活动可");
        } else {
            b.put("generalCondition", "神志清，精神可，查体合作");
            b.put("skinMucosa", "未见黄染及出血点");
            b.put("headNeck", "双瞳等大等圆，对光反射灵敏");
            b.put("chestLung", "双肺呼吸音清，未闻及干湿啰音");
            b.put("heart", "心率 " + pulse + " 次/分，律齐，各瓣膜听诊区未闻及杂音");
            b.put("abdomen", "腹平软，无压痛及反跳痛");
            b.put("spineLimbs", "脊柱四肢无畸形，活动自如");
        }
        if (!visit.examField().isBlank() && !visit.examText().isBlank()) {
            // 查体里的心率跟分诊脉搏用同一个数，别一边 68 一边 80
            b.put(visit.examField(), visit.examText().replace("{pulse}", String.valueOf(pulse)));
        }
    }

    /** 感染性就诊才发烧：高血压复诊的 78 岁老人不该顶着 38.5℃ 的体温。 */
    private static boolean feverOf(DeptProfile.Visit visit) {
        String d = visit.diagnosis();
        return d.contains("炎") || d.contains("感染") || d.contains("手足口") || d.contains("黄疸");
    }

    // ── 收费 ───────────────────────────────────────────────

    private String lastPayReason = "";

    /**
     * 一次就诊的缴费：有未出账的记账行就先结算出账，再对账单收款。
     *
     * <p>billType 只是兜底路径用：挂号时后端可能已经出好账单（billId 随挂号返回），
     * 这种情况下直接付那张单，不再重复结算。
     */
    private Long createDentalExam(RoleSession doctor, VisitSession s, String diagnosis) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("patientId", s.patientId);
        body.put("patientNo", s.patientNo);
        body.put("patientName", s.patientName);
        body.put("registId", s.registId);
        body.put("deptId", s.deptId);
        body.put("deptName", s.deptName);
        body.put("doctorId", s.doctorId);
        body.put("doctorName", s.doctorName);
        body.put("dentition", 1);
        body.put("examTime", java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        body.put("status", 1);
        body.put("remark", DentalJourneyPlanner.examRemark(diagnosis));
        ArrayNode teeth = body.putArray("teeth");
        for (DentalJourneyPlanner.ToothMark mark : DentalJourneyPlanner.examTeeth(s.registId, diagnosis)) {
            ObjectNode tooth = teeth.addObject();
            tooth.put("toothCode", mark.toothCode());
            tooth.put("status", mark.status());
            tooth.put("note", mark.note());
        }
        CallResult result = postJson("口腔检查单", "/dental/upsert", doctor, body);
        if (!ok(result) || result.data() == null) {
            log.warn("口腔检查单生成失败（挂号 {}）：{}", s.registId, result.message());
            return null;
        }
        JsonNode data = result.data();
        long id = data.isNumber() ? data.asLong() : data.path("id").asLong(0);
        return id > 0 ? id : null;
    }

    private void createDentalTreatments(RoleSession doctor, VisitSession s, String diagnosis,
                                        Long dentalExamId) {
        CallResult itemResult = http.get(
                "/emr/treatment/item/selectList?stationKind=9&keyword=TRD&limit=200", doctor.token());
        if (!ok(itemResult) || itemResult.data() == null || !itemResult.data().isArray()) {
            log.warn("口腔处置项目目录查询失败（挂号 {}）：{}", s.registId, itemResult.message());
            return;
        }
        for (DentalJourneyPlanner.ChairProcedure plan :
                DentalJourneyPlanner.procedures(s.registId, diagnosis)) {
            long itemId = 0;
            for (JsonNode item : itemResult.data()) {
                if (plan.itemCode().equals(item.path("itemCode").asText())) {
                    // 下拉出参的主键叫 itemId（不是 id），写过 id 会让口腔处置单全部「未配置」跳过
                    itemId = item.path("itemId").asLong(0);
                    break;
                }
            }
            if (itemId <= 0) {
                log.warn("口腔处置项目 {} 未配置，跳过（挂号 {}）", plan.itemCode(), s.registId);
                continue;
            }
            ObjectNode body = http.mapper().createObjectNode();
            body.put("registId", s.registId);
            body.put("treatmentItemId", itemId);
            body.put("totalTimes", 1);
            body.put("intervalDays", 1);
            body.put("startDate", java.time.LocalDate.now().toString());
            if (dentalExamId != null) {
                body.put("dentalExamId", dentalExamId);
            }
            body.put("toothCodes", plan.toothCodes());
            body.put("toothSurface", plan.toothSurface());
            body.put("bodyPart", plan.bodyPart());
            body.put("diagnosis", diagnosis);
            body.put("remark", "SIM_SEED 仿真口腔椅旁处置");
            CallResult result = call("口腔处置开单", "/emr/treatment/applyUpsert", doctor, body);
            if (!ok(result)) {
                log.warn("口腔处置单生成失败（{}，挂号 {}）：{}",
                        plan.itemCode(), s.registId, result.message());
            }
        }
    }

    private void executeDentalTreatments(RoleSession doctor, VisitSession s) {
        List<JsonNode> applies = waitPaidDentalApplies(doctor, s);
        for (JsonNode apply : applies) {
            long applyId = apply.path("applyId").asLong(apply.path("id").asLong(0));
            if (applyId <= 0 || apply.path("applyStatus").asInt(0) != 0) {
                continue;
            }
            CallResult detail = http.get(
                    "/emr/treatment/getDetailById?applyId=" + applyId, doctor.token());
            if (!ok(detail) || detail.data() == null) {
                continue;
            }
            JsonNode execList = detail.data().path("execList");
            if (!execList.isArray()) {
                continue;
            }
            for (JsonNode exec : execList) {
                long recordId = exec.path("recordId").asLong(exec.path("id").asLong(0));
                if (recordId <= 0 || exec.path("recordStatus").asInt(0) != 0) {
                    continue;
                }
                ObjectNode body = http.mapper().createObjectNode();
                body.put("recordId", recordId);
                body.put("recordStatus", 1);
                body.put("result", "椅旁处置完成，术后注意事项已告知");
                CallResult executed = call("口腔椅旁执行", "/emr/treatment/execExecute", doctor, body);
                if (!ok(executed)) {
                    log.warn("口腔椅旁执行失败（处置单 {}）：{}", applyId, executed.message());
                }
                break;
            }
        }
    }

    private List<JsonNode> waitPaidDentalApplies(RoleSession doctor, VisitSession s) {
        for (int attempt = 0; attempt < 6; attempt++) {
            ObjectNode query = http.mapper().createObjectNode();
            query.put("patientId", s.patientId);
            query.put("registId", s.registId);
            query.put("pageNum", 1);
            query.put("pageSize", 50);
            CallResult result = http.post("/emr/treatment/myApplyListPage", doctor.token(), query.toString());
            List<JsonNode> dental = new ArrayList<>();
            if (ok(result) && result.data() != null) {
                JsonNode records = result.data().path("records");
                if (!records.isArray()) {
                    records = result.data().path("list");
                }
                if (records.isArray()) {
                    for (JsonNode row : records) {
                        String code = row.path("itemCode").asText("");
                        if (code.startsWith("TRD") && row.path("payStatus").asInt(0) == 1) {
                            dental.add(row);
                        }
                    }
                }
            }
            if (!dental.isEmpty()) {
                return dental;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return List.of();
    }

    private boolean payEncounter(RoleSession cashier, long encounterId, long knownBillId, int billType, boolean insured) {
        if (cashier == null) {
            lastPayReason = "缺收费员账号";
            return false;
        }
        long billId = 0;
        BigDecimal payable = BigDecimal.ZERO;
        // 结诊会自动出账（记账行 2-已锁定、账单 1-待支付），此时已有一张待付账单，直接付它
        // 结诊会自动出账（记账行 2-已锁定、账单 1-待支付），此时已有一张待付账单，直接付它。
        // 出账与结诊在同一请求里先后完成，偶有「结诊已返回、账单还没出」的百毫秒级空窗，重查几次再判 0 元单。
        long unpaid = 0;
        for (int attempt = 0; attempt < 4 && unpaid <= 0; attempt++) {
            unpaid = findUnpaidBill(cashier, encounterId);
            if (unpaid <= 0 && attempt < 3) {
                try {
                    Thread.sleep(400);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (unpaid > 0) {
            CallResult detail = http.get("/charge/settlementBill/getDetailById?id=" + unpaid, cashier.token());
            if (!ok(detail)) {
                lastPayReason = "取账单详情失败：" + detail.message();
                return false;
            }
            billId = unpaid;
            payable = new BigDecimal(detail.data().path("payableAmount").asText("0"));
        }
        if (billId <= 0) {
            CallResult pending = http.get("/charge/settlementBill/listPendingFees?encounterType=1&encounterId=" + encounterId,
                    cashier.token());
            if (!ok(pending)) {
                lastPayReason = "取待结算费用失败：" + pending.message();
                return false;
            }
            JsonNode fees = pending.data().path("fees");
            if (fees.size() > 0) {
                ObjectNode st = http.mapper().createObjectNode();
                st.put("encounterType", 1);
                st.put("encounterId", encounterId);
                st.put("billType", billType);
                // 出账固定按自费（settlementMode=1）：HIS 的出账接口对参保患者走 2 时会去查
                // 医保登记并回落「系统内部错误」，出账一失败整条动线连账单都拿不到。
                // 医保分账统一放在出账之后的 insuranceSplit（2206 试算 → 2207 正式结算）里做。
                st.put("settlementMode", 1);
                CallResult settled = call("出账", "/charge/settlementBill/settle", cashier, st);
                if (!ok(settled)) {
                    lastPayReason = "结算出账失败：" + settled.message();
                    return false;
                }
                billId = settled.data().path("id").asLong();
                payable = new BigDecimal(settled.data().path("payableAmount").asText("0"));
            } else if (knownBillId > 0) {
                CallResult detail = http.get("/charge/settlementBill/getDetailById?id=" + knownBillId, cashier.token());
                if (!ok(detail)) {
                    lastPayReason = "取账单详情失败：" + detail.message();
                    return false;
                }
                billId = knownBillId;
                payable = new BigDecimal(detail.data().path("payableAmount").asText("0"));
            } else {
                lastPayReason = "NO_FEE:本次就诊没有待结算费用";
                return true;
            }
        }
        if (insured && payable.signum() > 0) {
            // 结诊出账固定按自费（HIS 的口径：收费台结算时再做医保 split）。
            // 挂号费那张单挂号时已自动 2207，settlementMode=2，不能重复结算。
            CallResult pre = http.get("/charge/settlementBill/getDetailById?id=" + billId, cashier.token());
            int mode = pre.bizCode() == 200 ? pre.data().path("settlementMode").asInt(1) : 1;
            if (mode != 2) {
                BigDecimal after = insuranceSplit(cashier, billId);
                if (after != null) {
                    payable = after;
                }
            }
        }
        if (billId <= 0 || payable.signum() <= 0) {
            lastPayReason = "NO_FEE:账单应缴为 0";
            return true;
        }
        // 医保分账后个账那部分已经落成一条收款流水，payable 是「患者应负担合计」，
        // 所以现在能收的只有 payable - 已收 + 已退，照 payable 全额收会被 HIS 判超收。
        BigDecimal payNow = payable;
        CallResult fresh = http.get("/charge/settlementBill/getDetailById?id=" + billId, cashier.token());
        if (ok(fresh)) {
            BigDecimal p = new BigDecimal(fresh.data().path("payableAmount").asText("0"));
            BigDecimal d = new BigDecimal(fresh.data().path("paidAmount").asText("0"));
            BigDecimal r = new BigDecimal(fresh.data().path("refundAmount").asText("0"));
            payNow = p.subtract(d).add(r);
        }
        if (payNow.signum() <= 0) {
            lastPayReason = "NO_FEE:账单已结清（医保个账已扣）";
            return true;
        }
        // 收款按真实收费窗口的构成摊：一半患者掏现金，一半扫收费台出的码。
        // 两条都是收费台的真实收款动作（现金走 /charge/settlementBill/pay，扫码走出码 → chaipay → 查单入账），
        // 不是「扫码失败拿现金把账洗成已收」——那种兜底仍然关着（chaipay.cash-fallback=false）。
        if (random.nextDouble() < props.getJourney().getPayCashRatio()) {
            CallResult cash = qrPayer.payCash(cashier, billId, payNow);
            if (!ok(cash)) {
                lastPayReason = "现金收款失败：" + cash.message();
                return false;
            }
            return payRestOfVisit(cashier, encounterId, true);
        }
        // 扫码通道没开时，现金是唯一能收的窗口动作：按现金收，别把整条动线卡死。
        if (!qrPayer.enabled()) {
            CallResult cash = qrPayer.payCash(cashier, billId, payNow);
            if (!ok(cash)) {
                lastPayReason = "现金收款失败（扫码通道未启用）：" + cash.message();
                return false;
            }
            return payRestOfVisit(cashier, encounterId, true);
        }
        ChaipayPayer.Outcome qr = qrPayer.payBill(cashier, billId);
        if (qr.booked()) {
            return true;
        }
        lastPayReason = qr.reason();
        // 钱已经被 chaipay 收走、只是 HIS 没落账：绝不能再补收一笔现金，否则同一张账收两次
        if (qr.status() == ChaipayPayer.Status.PAID_UNBOOKED) {
            lastPayReason = "扫码已实收但 HIS 未落账：" + lastPayReason;
            return false;
        }
        // 回读账单：出码阶段可能已有别的入账（比如异步回调先到了），按剩余额判
        BigDecimal left = qrPayer.remainingDue(cashier, billId);
        if (left != null && left.signum() <= 0) {
            return true;
        }
        if (!qrPayer.cashFallback()) {
            lastPayReason = "扫码收款未完成（" + lastPayReason + "），本单不落现金，留给下一次重收";
            return false;
        }
        if (left != null) {
            payNow = left;
        }
        ObjectNode pay = http.mapper().createObjectNode();
        pay.put("billId", billId);
        pay.put("sourceType", 1);
        pay.put("requestId", UUID.randomUUID().toString());
        ObjectNode item = pay.putArray("items").addObject();
        item.put("payMethod", 1);
        item.put("amount", payNow);
        CallResult paid = call("收款", "/charge/settlementBill/pay", cashier, pay);
        if (!ok(paid)) {
            lastPayReason = "收款失败：" + paid.message();
            return false;
        }
        // 一次就诊常同时挂着两张单（挂号费 + 结诊处方费），收费窗口是「一次收清本次就诊」。
        // 只付刚查到那一张，另一张会永远停在待支付：本地账单挂账、医保侧已结算，
        // 对账台账里每天几百条「本地未销账」就是这么来的。
        return payRestOfVisit(cashier, encounterId, true);
    }

    /**
     * 收清本次就诊剩余待付账单（只收已出账的单，不在这里补出账）。
     *
     * <p>同一张单最多收一次：收完仍有余额说明是部分支付或数据异常，留给收费台人工看，
     * 在动线里死循环收款只会把整条仿真卡住。
     *
     * @param cashCollect 本次就诊的收款方式：true = 患者掏现金（收费台现金收款），
     *                    false = 患者扫收费台出的码。同一次就诊两种账单不能一半现金一半扫码，
     *                    收费窗口本来就是「一次收清」。
     */
    private boolean payRestOfVisit(RoleSession cashier, long encounterId, boolean cashCollect) {
        Set<Long> touched = new HashSet<>();
        for (int round = 0; round < 4; round++) {
            long next = findUnpaidBill(cashier, encounterId);
            if (next <= 0 || !touched.add(next)) {
                return true;
            }
            CallResult detail = http.get("/charge/settlementBill/getDetailById?id=" + next, cashier.token());
            if (!ok(detail)) {
                lastPayReason = "取账单详情失败：" + detail.message();
                return false;
            }
            BigDecimal due = new BigDecimal(detail.data().path("payableAmount").asText("0"))
                    .subtract(new BigDecimal(detail.data().path("paidAmount").asText("0")))
                    .add(new BigDecimal(detail.data().path("refundAmount").asText("0")));
            if (due.signum() <= 0) {
                continue;
            }
            if (cashCollect || !qrPayer.enabled()) {
                // 现金收款：收费员在窗口点收，钱与流水同时落到 biz_payment_txn
                CallResult cash = qrPayer.payCash(cashier, next, due);
                if (!ok(cash)) {
                    lastPayReason = "账单 " + next + " 现金收款失败：" + cash.message();
                    return false;
                }
                continue;
            }
            // 扫码：患者自己付，收不到钱就整单失败重来，不落现金
            // （以前这里一律打现金流水，等于收费员替患者垫钱，账上「已收」但钱没进来）。
            ChaipayPayer.Outcome qr = qrPayer.payBill(cashier, next);
            if (qr.booked()) {
                continue;
            }
            lastPayReason = qr.reason();
            if (qr.status() == ChaipayPayer.Status.PAID_UNBOOKED) {
                lastPayReason = "扫码已实收但 HIS 未落账：" + lastPayReason;
                return false;
            }
            if (!qrPayer.cashFallback()) {
                lastPayReason = "账单 " + next + " 扫码收款未完成（" + lastPayReason + "），不落现金";
                return false;
            }
            ObjectNode pay = http.mapper().createObjectNode();
            pay.put("billId", next);
            pay.put("sourceType", 1);
            pay.put("requestId", UUID.randomUUID().toString());
            ObjectNode item = pay.putArray("items").addObject();
            item.put("payMethod", 1);
            item.put("amount", due);
            CallResult payRes = call("收款", "/charge/settlementBill/pay", cashier, pay);
            if (!ok(payRes)) {
                lastPayReason = "收款失败：" + payRes.message();
                return false;
            }
        }
        return true;
    }

    /**
     * 收费台把一张自费待付账单转成医保结算：2201 试算 → 2301 正式结算（扣个账/记统筹）
     * → 返回剩余现金应缴。失败就保持原应缴金额，患者全额自付，不把缴费链路判死。
     */
    private BigDecimal insuranceSplit(RoleSession cashier, long billId) {
        // 医保接口是 POST，且要 finance:insurance:edit；收费员调只会 403，这里换医保结算员会话
        RoleSession operator = pool.one("insurance");
        if (operator == null) {
            lastPayReason = "缺医保结算员会话（role: insurance），按自费收";
            log.warn("账单 {} 缺医保结算员会话，跳过医保拆分", billId);
            return null;
        }
        CallResult pre = http.post("/charge/insurance/preSettle?billId=" + billId, operator.token(), "{}");
        record("医保预结算", pre);
        if (!ok(pre)) {
            lastPayReason = "医保预结算未通过，按自费收：" + pre.message();
            log.warn("账单 {} 医保预结算失败：{}", billId, pre.message());
            return null;
        }
        CallResult formal = http.post("/charge/insurance/formalSettle?billId=" + billId, operator.token(), "{}");
        record("医保结算", formal);
        if (!ok(formal)) {
            lastPayReason = "医保正式结算未通过，按自费收：" + formal.message();
            log.warn("账单 {} 医保正式结算失败：{}", billId, formal.message());
            return null;
        }
        CallResult detail = http.get("/charge/settlementBill/getDetailById?id=" + billId, cashier.token());
        if (!ok(detail)) {
            return null;
        }
        return new BigDecimal(detail.data().path("payableAmount").asText("0"));
    }

    /** 按就诊标识查一张还没收齐的账单（1-待支付 / 2-部分支付）。 */
    private long findUnpaidBill(RoleSession cashier, long encounterId) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("encounterType", 1);
        q.put("encounterId", encounterId);
        q.put("unpaidOnly", true);
        q.put("pageNum", 1);
        q.put("pageSize", 10);
        CallResult r = call("查未付账单", "/charge/settlementBill/listPage", cashier, q);
        if (!ok(r)) {
            log.warn("查未付账单失败：{}", r.message());
            return 0;
        }
        JsonNode records = r.data().path("records");
        for (JsonNode n : records) {
            long id = n.path("id").asLong();
            int st = n.path("billStatus").asInt(0);
            if (id > 0 && (st == 1 || st == 2)) {
                return id;
            }
        }
        return 0;
    }

    private List<Long> findPrescriptions(RoleSession reader, VisitSession s) {
        CallResult r = http.get("/prescription/getByPatientId?patientId=" + s.patientId + "&registId=" + s.registId,
                reader.token());
        if (!ok(r)) {
            log.warn("查处方失败：{}", r.message());
            return List.of();
        }
        List<Long> ids = new ArrayList<>();
        for (JsonNode n : r.data()) {
            // paymentStatus 的码值各版本不同，这里只按「属于本次就诊」收口，能不能发由发药接口兜底判断
            long id = n.path("id").asLong();
            if (id > 0) {
                ids.add(id);
            }
        }
        return ids;
    }

    // ── 医技 ───────────────────────────────────────────────

    /**
     * 检验审核人：HIS 不允许「自己写的报告自己审」，报告医师与审核医师必须是两名员工；
     * 而且审核要落电子签名，HIS 还要求审核人手里有已签发的签名证书——科室里没配证书的人
     * 一签就报「没有有效的签名证书」。
     *
     * <p>所以这里给的是候选人序列（同岗位其他人 → 输血科 → 医技岗），调用方按序试签，
     * 签不过的记进 {@link #noCertStaff} 下次跳过，不让一个没证书的账号把当天所有检验都拖死。
     */
    private List<RoleSession> pickLabAuditors(RoleSession reportedBy) {
        List<RoleSession> out = new ArrayList<>();
        // lab2 是本科室第二位检验技师，排在前面：审核要求「同科室 + 有签名证书」，
        // 跨科借人会被 HIS 按数据范围挡掉，没证书的人会被签名闸挡掉，顺序错了就是白撞。
        for (String role : List.of("lab2", "lab", "medtech")) {
            for (RoleSession candidate : pool.all(role)) {
                if (candidate == null) {
                    continue;
                }
                if (reportedBy != null && Objects.equals(candidate.realName(), reportedBy.realName())) {
                    continue;
                }
                if (noCertStaff.contains(candidate.realName())) {
                    continue;
                }
                if (!out.contains(candidate)) {
                    out.add(candidate);
                }
            }
        }
        return out;
    }

    private String runLaboratory(RoleSession lab, List<RoleSession> labAuditors, VisitSession s) {
        // 缴费推进生成检验记录与缴费同一请求内完成，但落库可见有百毫秒级延迟，空列表重查几次
        CallResult list = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            list = postJson("检验申请", "/medicaltech/laboratory/list", lab,
                    http.mapper().createObjectNode().put("patientId", s.patientId));
            if (!ok(list) || list.data().size() > 0) {
                break;
            }
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (!ok(list)) {
            return list.message();
        }
        if (list.data().size() == 0) {
            return "缴费后未生成检验记录（申请单可能未记账）";
        }
        JsonNode rec = list.data().get(0);
        long recordId = rec.path("id").asLong();
        s.laboratoryRecordId = recordId;

        ObjectNode sample = http.mapper().createObjectNode();
        sample.put("recordId", recordId);
        sample.put("sampleBy", lab.realName());
        CallResult sampled = call("采样", "/medicaltech/specimen/sample", lab, sample);
        if (!ok(sampled)) {
            return "采样：" + sampled.message();
        }

        ObjectNode receive = http.mapper().createObjectNode();
        receive.put("recordId", recordId);
        receive.put("receiveBy", lab.realName());
        CallResult received = call("接收", "/medicaltech/laboratory/receive", lab, receive);
        if (!ok(received)) {
            return "接收：" + received.message();
        }

        ObjectNode result = http.mapper().createObjectNode();
        result.put("recordId", recordId);
        result.put("executeBy", lab.realName());
        result.put("pin", props.getJourney().getSignPin());
        result.put("diagnosis", s.diagnosis);
        result.put("suggestions", "结合临床，必要时复查");
        ArrayNode items = result.putArray("results");
        JsonNode detail = http.get("/medicaltech/laboratory/getDetailById?recordId=" + recordId, lab.token()).data();
        JsonNode detailItems = detail.path("items");
        if (detailItems.isArray() && detailItems.size() > 0) {
            for (JsonNode it : detailItems) {
                ObjectNode row = items.addObject();
                row.put("laboratoryItemId", it.path("laboratoryItemId").asLong(it.path("id").asLong()));
                row.put("laboratoryItemCode", it.path("laboratoryItemCode").asText(""));
                String itemName = it.path("laboratoryItemName").asText();
                if (itemName.isBlank()) {
                    itemName = it.path("itemName").asText("");
                }
                row.put("laboratoryItemName", itemName);
                // 该明细配了危急值阈值且这次抽样命中，就录越界结果，让 HIS 判定并登记危急值；
                // 否则照旧录阴性。仿真不写危值台账，只负责造出一个真的越界结果。
                LabCriticalPlanner.Plan critical = criticalPlanner == null ? null
                        : criticalPlanner.plan(it.path("laboratoryItemCode").asText(""), itemName);
                if (critical != null) {
                    row.put("resultValue", critical.resultValue());
                    row.put("resultUnit", critical.resultUnit().isBlank()
                            ? it.path("unit").asText("") : critical.resultUnit());
                    row.put("referenceRange", critical.referenceRange().isBlank()
                            ? it.path("referenceRange").asText("") : critical.referenceRange());
                    row.put("abnormalFlag", critical.abnormalFlag());
                } else {
                    row.put("resultValue", "阴性");
                    row.put("resultUnit", it.path("unit").asText(""));
                    row.put("referenceRange", it.path("referenceRange").asText("阴性"));
                    row.put("abnormalFlag", 0);
                }
            }
        } else {
            ObjectNode row = items.addObject();
            row.put("laboratoryItemId", rec.path("laboratoryItemId").asLong());
            row.put("laboratoryItemName", rec.path("laboratoryItemName").asText("血常规"));
            row.put("resultValue", "阴性");
            row.put("abnormalFlag", 0);
        }
        CallResult input = call("录结果", "/medicaltech/laboratory/inputResult", lab, result);
        if (!ok(input)) {
            return "录结果：" + input.message();
        }

        if (labAuditors == null || labAuditors.isEmpty()) {
            // 全院只有一个人在检验岗时审不了自己的报告：报告留着待审核，别把整条动线判死
            steps.add(new StepTrace("审核报告", false, 0, "跳过：没有第二位持证检验医师可审核", 0));
            return null;
        }
        String lastErr = null;
        for (RoleSession labAudit : labAuditors) {
            if (Objects.equals(labAudit.realName(), lab.realName())) {
                continue;
            }
            ObjectNode audit = http.mapper().createObjectNode();
            audit.put("recordId", recordId);
            audit.put("auditBy", labAudit.realName());
            audit.put("pin", props.getJourney().getSignPin());
            CallResult audited = call("审核报告", "/medicaltech/laboratory/audit", labAudit, audit);
            if (ok(audited)) {
                return null;
            }
            lastErr = audited.message();
            // 换人不解决问题的是业务校验（报告状态、项目不符等），原样上抛；
            // 「没证书」「不在岗位数据范围」这两类换个审核人就有救，记下来换下一位。
            boolean replaceable = lastErr != null
                    && (lastErr.contains("证书") || lastErr.contains("数据范围"));
            if (replaceable) {
                noCertStaff.add(labAudit.realName());
                log.warn("审核人 {} 不可用（{}），换下一位", labAudit.realName(), lastErr);
                continue;
            }
            return "审核：" + lastErr;
        }
        // 全院找不到能签这张报告的第二个检验医师：报告留成「待审核」，不把患者动线判死
        steps.add(new StepTrace("审核报告", false, 0,
                "跳过：没有可用的检验审核人（无证书或不在本科室数据范围）", 0));
        return null;
    }

    private String runInspection(RoleSession inspection, RoleSession radiodoc, RoleSession radioaudit,
                                 VisitSession s) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("patientId", s.patientId);
        // 检查记录同样由缴费推进生成，空页重查几次再判「没有可执行项目」
        CallResult list = null;
        JsonNode rows = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            list = call("检查列表", "/medicaltech/inspection/list", inspection, q);
            if (!ok(list)) {
                return list.message();
            }
            rows = list.data();
            if (rows.size() > 0) {
                break;
            }
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (rows == null || rows.size() == 0) {
            return "缴费后未生成检查记录（申请单可能未记账）";
        }
        long recordId = rows.get(0).path("id").asLong();
        s.executionId = recordId;
        String examItemName = rows.get(0).path("itemName").asText(
                rows.get(0).path("inspectionItemName").asText(""));
        String[] narrative = inspectionNarrative(examItemName, s.diagnosis);

        CallResult checkIn = http.post("/medicaltech/inspection/checkIn?recordId=" + recordId,
                inspection.token(), "{}");
        record("检查报到", checkIn);
        if (!ok(checkIn)) {
            return "报到：" + checkIn.message();
        }
        CallResult started = http.post("/medicaltech/inspection/start?recordId=" + recordId,
                inspection.token(), "{}");
        record("开始检查", started);
        if (!ok(started)) {
            return "开始：" + started.message();
        }
        ObjectNode exec = http.mapper().createObjectNode();
        exec.put("recordId", recordId);
        exec.put("executeBy", inspection.realName());
        exec.put("resultDescription", narrative[1]);
        exec.put("resultConclusion", narrative[2]);
        exec.put("suggestions", "结合临床，必要时复查");
        exec.put("pin", props.getJourney().getSignPin());
        // 放射检查的报告由诊断医师在放射诊断工作站书写，技师只负责「拍片完成」
        CallResult shot = http.post("/medicaltech/inspection/finishShoot?recordId=" + recordId,
                inspection.token(), "{}");
        record("完成检查", shot);
        if (!ok(shot)) {
            return "拍片：" + shot.message();
        }
        if (radiodoc == null || radioaudit == null) {
            return "缺放射诊断医师岗位，报告写不了";
        }
        ObjectNode rep = http.mapper().createObjectNode();
        rep.put("recordId", recordId);
        rep.put("examMethod", narrative[0]);
        rep.put("reportContent", narrative[3]);
        rep.put("conclusion", narrative[2]);
        rep.put("suggestions", "结合临床，必要时复查");
        rep.put("positiveFlag", 0);
        rep.put("isCritical", 0);
        rep.put("pin", props.getJourney().getSignPin());
        CallResult submitted = call("写报告", "/medicaltech/radiology/report/submit", radiodoc, rep);
        if (!ok(submitted)) {
            return "写报告：" + submitted.message();
        }
        long reportId = submitted.data().path("id").asLong(0);
        if (reportId <= 0) {
            reportId = submitted.data().path("reportId").asLong(0);
        }
        if (reportId <= 0) {
            CallResult detail = http.get("/medicaltech/radiology/report/getDetailByRecordId?recordId=" + recordId,
                    radiodoc.token());
            if (ok(detail)) {
                reportId = detail.data().path("id").asLong(0);
                if (reportId <= 0) {
                    reportId = detail.data().path("reportId").asLong(0);
                }
            }
        }
        if (reportId <= 0) {
            return "写报告：未返回报告ID";
        }
        ObjectNode review = http.mapper().createObjectNode();
        review.put("reportId", reportId);
        review.put("pin", props.getJourney().getSignPin());
        CallResult reviewed = call("审核检查", "/medicaltech/radiology/report/audit", radioaudit, review);
        if (!ok(reviewed)) {
            return "审核：" + reviewed.message();
        }
        CallResult published = http.post("/medicaltech/radiology/report/publish?reportId=" + reportId,
                radioaudit.token(), "{}");
        record("发布报告", published);
        if (!ok(published)) {
            return "发布：" + published.message();
        }
        return null;
    }

    // ── 工具 ───────────────────────────────────────────────

    // ── 处方（随机开方） ───────────────────────────────────

    /** 一张处方：1-西药 2-中成药；drugs 已按药房在架有效批次过滤过。 */
    private record PrescriptionPlan(int type, List<MasterDataService.Drug> drugs) {
    }

    /**
     * 本次就诊开什么药：张数、品类、味数全部随机，但都落在真实药品目录里。
     *
     * <p>以前全院共用一味维生素C片，HIS 里翻十份病历都是同一张方，
     * 看着就像"医生根本没写处方"。随机处方同时承担「备药」：拿不到在架有效批次的药
     * 直接从这张处方里剔掉——宁可少开一味，也不让整条动线卡在「库存不足」。
     */
    private List<PrescriptionPlan> planPrescriptions(RoleSession admin, RoleSession pharmacist,
                                                      String deptName, String diagnosis) {
        boolean dentalVisit = DentalJourneyPlanner.isDental(deptName);
        // 真实门诊不是人人带药回家：复诊、咨询、只做检查的患者本来就可能一张方都没有，
        // 但这种「空手而归」只是少数（5%），不能变成满屏病历都没处方。
        // 口腔科是否用药由诊断决定，不能再用随机空方把牙周炎和牙髓炎混为一谈。
        if (!dentalVisit && random.nextDouble() < 0.05) {
            return List.of();
        }
        List<MasterDataService.Drug> westernCatalog = dispensible(master.westernCatalog(admin));
        List<MasterDataService.Drug> patent = dispensible(master.patentCatalog(admin));
        // 随机处方只从在架池挑；口腔对症药允许零库存入选，后续 ensureDrugStock 会走真实补货/建批。
        Set<Long> stocked = stockedDrugIds(pharmacist);
        List<MasterDataService.Drug> western = filterStocked(westernCatalog, stocked);
        patent = filterStocked(patent, stocked);
        if (western.isEmpty() && patent.isEmpty()) {
            // 目录接口不可用：退回 yml 配置的单味药，别把整条动线停掉
            MasterDataService.Drug fallback = master.drug(admin);
            if (fallback == null) {
                return List.of();
            }
            western = List.of(fallback);
            westernCatalog = western;
        }
        List<PrescriptionPlan> plans = new ArrayList<>();
        if (dentalVisit) {
            List<MasterDataService.Drug> dentalDrugs =
                    DentalJourneyPlanner.medications(diagnosis, westernCatalog);
            if (!dentalDrugs.isEmpty()) {
                plans.add(new PrescriptionPlan(1, dentalDrugs));
            }
        } else {
            boolean tcmDept = deptName != null
                    && (deptName.contains("中医") || deptName.contains("针灸") || deptName.contains("康复"));
            boolean preferPatent = !patent.isEmpty() && random.nextDouble() < (tcmDept ? 0.55 : 0.15);
            if (preferPatent) {
                plans.add(new PrescriptionPlan(2, pick(patent, drugCount())));
                if (tcmDept && !western.isEmpty() && random.nextDouble() < 0.5) {
                    plans.add(new PrescriptionPlan(1, pick(western, drugCount())));
                }
            } else if (!western.isEmpty()) {
                plans.add(new PrescriptionPlan(1, pick(western, drugCount())));
                if (!patent.isEmpty() && random.nextDouble() < 0.12) {
                    plans.add(new PrescriptionPlan(2, pick(patent, 1)));
                }
            } else {
                plans.add(new PrescriptionPlan(2, pick(patent, drugCount())));
            }
        }

        List<PrescriptionPlan> ready = new ArrayList<>();
        for (PrescriptionPlan plan : plans) {
            List<MasterDataService.Drug> ok = new ArrayList<>();
            for (MasterDataService.Drug d : plan.drugs()) {
                String err = ensureDrugStock(pharmacist, pool.one("warehouse"), d);
                if (err != null) {
                    // 补货接口没权限/失败，但药房还有现成可用量时不该把药摘掉
                    StockPick pick = validStock(pharmacist, d);
                    if (pick == null || pick.available() <= 0) {
                        log.warn("备药失败，放弃 {}：{}", d.name(), err);
                        continue;
                    }
                    log.warn("补货失败但仍有在架库存，继续开 {}：{}", d.name(), err);
                }
                ok.add(d);
            }
            if (!ok.isEmpty()) {
                ready.add(new PrescriptionPlan(plan.type(), List.copyOf(ok)));
            }
        }
        if (ready.isEmpty() && !dentalVisit) {
            // 兜底：药都被剔掉时也要开一张——直接从在架池里挑，别再走备药判断。
            // 口腔科不能用无关降压药/前列腺药兜底；没有对症药就留空处方。
            List<MasterDataService.Drug> pool = !western.isEmpty() ? western : patent;
            if (!pool.isEmpty()) {
                ready.add(new PrescriptionPlan(western.isEmpty() ? 2 : 1,
                        List.of(pool.get(random.nextInt(pool.size())))));
            }
        }
        return ready;
    }

    /**
     * 每条处方开几味：两味为主，一味少见，三味占两成半。
     *
     * <p>以前一味占 55%，处方均额只有 57 元；三甲门诊处方通常两到三味、均额 130-180 元，
     * 这个分布不调，药占比和次均费用都立不住。
     */
    private int drugCount() {
        double roll = random.nextDouble();
        return roll < 0.15 ? 1 : (roll < 0.75 ? 2 : 3);
    }

    private List<MasterDataService.Drug> pick(List<MasterDataService.Drug> pool, int n) {
        List<MasterDataService.Drug> copy = new ArrayList<>(pool);
        java.util.Collections.shuffle(copy, random);
        return copy.subList(0, Math.min(n, copy.size()));
    }

    /**
     * 门诊口服/外用为主：注射剂、疫苗、输液类不进随机处方（那属于输液室和皮试流程）；
     * 麻精毒放药（specialFlag&gt;0）同样不进随机方——它们要走专用处方、双人复核、限量登记，
     * 混进普通随机方会被发药端按「含麻精药品但未填写临床诊断/超限量」直接拦下，整条动线白跑。
     */
    private static List<MasterDataService.Drug> dispensible(List<MasterDataService.Drug> catalog) {
        List<MasterDataService.Drug> out = new ArrayList<>();
        for (MasterDataService.Drug d : catalog) {
            String n = d.name();
            if (d.controlled()) {
                continue;
            }
            if (n.contains("注射") || n.contains("粉针") || n.contains("输液") || n.contains("疫苗")) {
                continue;
            }
            out.add(d);
        }
        return out;
    }

    private static boolean externalUse(String name) {
        return name.contains("软膏") || name.contains("乳膏") || name.contains("凝胶") || name.contains("贴")
                || name.contains("搽剂") || name.contains("涂剂") || name.contains("洗剂") || name.contains("喷雾")
                || name.contains("滴眼") || name.contains("滴耳") || name.contains("滴鼻") || name.contains("栓");
    }

    private static boolean oralRinse(String name) {
        return name != null && (name.contains("含漱") || name.contains("漱口水") || name.contains("氯己定"));
    }

    private String dosageOf(String name, String unit) {
        if (oralRinse(name)) {
            return "10-15ml";
        }
        if (name.contains("滴眼") || name.contains("滴耳") || name.contains("滴鼻")) {
            return "1-2滴";
        }
        if (externalUse(name)) {
            return "适量";
        }
        if (name.contains("口服液") || name.contains("糖浆") || name.contains("合剂") || name.contains("溶液")) {
            return random.nextBoolean() ? "10ml" : "15ml";
        }
        if (name.contains("颗粒") || name.contains("散")) {
            return "1袋";
        }
        if (name.contains("胶囊")) {
            return random.nextBoolean() ? "1粒" : "2粒";
        }
        if (name.contains("丸")) {
            return "8丸";
        }
        if (name.contains("片")) {
            return random.nextDouble() < 0.75 ? "1片" : "2片";
        }
        return "1" + (unit == null || unit.isBlank() ? "次量" : unit);
    }

    private String frequencyOf(String name) {
        if (oralRinse(name)) {
            return "一日2次";
        }
        if (name.contains("滴眼") || name.contains("滴耳") || name.contains("滴鼻")) {
            return "一日4次";
        }
        if (externalUse(name)) {
            return "一日2次";
        }
        double roll = random.nextDouble();
        return roll < 0.6 ? "一日3次" : (roll < 0.9 ? "一日2次" : "一日1次");
    }

    private String routeOf(String name) {
        if (oralRinse(name)) {
            return "含漱";
        }
        return externalUse(name) ? "外用" : "口服";
    }

    private String quantityOf() {
        return random.nextDouble() < 0.7 ? "1" : "2";
    }

    private int durationOf() {
        double roll = random.nextDouble();
        return roll < 0.45 ? 3 : (roll < 0.8 ? 5 : 7);
    }

    private String remarkOf(String name) {
        if (oralRinse(name)) {
            return "含漱2分钟后吐出，勿吞咽";
        }
        if (externalUse(name)) {
            return "外用，避免接触黏膜";
        }
        double roll = random.nextDouble();
        return roll < 0.5 ? "饭后服用" : (roll < 0.8 ? "遵医嘱服用" : "服药期间忌酒");
    }

    /** 结诊判库存不足时，把本次处方里每味药都强补一批；返回 null 表示都补成功。 */
    private String forceRestockAll(RoleSession reader, RoleSession writer, List<PrescriptionPlan> plans) {
        for (PrescriptionPlan plan : plans) {
            for (MasterDataService.Drug d : plan.drugs()) {
                String err = forceRestock(reader, writer, d);
                if (err != null) {
                    return err;
                }
            }
        }
        return null;
    }

    /** 药房当前有在架可用量的药品 id 集合；接口失败时返回空集合（调用方保留全目录兜底）。 */
    private Set<Long> stockedDrugIds(RoleSession pharmacist) {
        if (pharmacist == null) {
            return Set.of();
        }
        if (stockedDrugIds != null && System.currentTimeMillis() - stockedDrugIdsAt < 5 * 60_000L) {
            return stockedDrugIds;
        }
        Set<Long> ids = new HashSet<>();
        java.time.LocalDate today = java.time.LocalDate.now();
        for (int page = 1; page <= 5; page++) {
            ObjectNode q = http.mapper().createObjectNode();
            q.put("stockRoom", 2);
            q.put("pageNum", page);
            q.put("pageSize", 200);
            CallResult list = call("查库存", "/pharmacy/stockListPage", pharmacist, q);
            if (!ok(list)) {
                break;
            }
            JsonNode records = list.data().path("records");
            int seen = 0;
            for (JsonNode r : records) {
                seen++;
                if (r.path("stockStatus").asInt(1) != 1 || r.path("availableQuantity").asDouble(0) <= 0) {
                    continue;
                }
                String expiry = r.path("expiryDate").asText("");
                if (expiry.length() >= 10
                        && java.time.LocalDate.parse(expiry.substring(0, 10)).isBefore(today)) {
                    continue;
                }
                long id = r.path("drugId").asLong();
                if (id > 0) {
                    ids.add(id);
                }
            }
            if (seen < 200) {
                break;
            }
        }
        if (!ids.isEmpty()) {
            stockedDrugIds = ids;
            stockedDrugIdsAt = System.currentTimeMillis();
        }
        return stockedDrugIds == null ? ids : stockedDrugIds;
    }

    private List<MasterDataService.Drug> filterStocked(List<MasterDataService.Drug> catalog, Set<Long> stocked) {
        if (catalog.isEmpty() || stocked == null || stocked.isEmpty()) {
            return catalog;
        }
        List<MasterDataService.Drug> out = new ArrayList<>();
        for (MasterDataService.Drug d : catalog) {
            if (stocked.contains(d.id())) {
                out.add(d);
            }
        }
        // 库存口径对不上时不要把处方池清空，宁可退回全目录
        return out.isEmpty() ? catalog : out;
    }

    /**
     * 药房备药：可用库存低于安全线就入库补一批，免得跑到一半「库存不足」把结诊卡住。
     * 查库存/入库用药剂师号（pharmacy:stock:list + edit）；建批用 {@code batchWriter}＝
     * 药库管理员（pharmacy:stock:add）——两件事分属两个岗位，任何一方都干不了对方的活，
     * 原先统一拿 admin 只会得到两个 403，这也是库里批次长期锁满的原因。
     */
    private String ensureDrugStock(RoleSession reader, RoleSession batchWriter, MasterDataService.Drug drug) {
        if (reader == null || drug == null) {
            return null;
        }
        StockPick pick = validStock(reader, drug);
        if (pick == null) {
            // 一条在架有效批次都没有（常见于只铺了过期批次的老库）：直接建一条仿真批次
            return createValidBatch(batchWriter, drug);
        }
        if (pick.available() >= props.getJourney().getStockMin()) {
            return null;
        }
        // 在架批次不够就入库；批次本身已失效（过期/停用）则另建一个新批次，
        // 对失效批次做入库等于把药入到不能用的地方——HIS 锁库不认，结诊照样报库存不足。
        if (pick.id() > 0) {
            ObjectNode in = http.mapper().createObjectNode();
            in.put("stockId", pick.id());
            in.put("quantity", props.getJourney().getRestockQuantity());
            CallResult inbound = call("药房补货", "/pharmacy/stockInbound", reader, in);
            return ok(inbound) ? null : inbound.message();
        }
        return createValidBatch(batchWriter, drug);
    }

    /**
     * 强补库存：开方已被判「可用 0」时，按库存批次直接入库一批。
     * 与 ensureDrugStock 的区别是不再看「看起来够不够」——已经不够了，补就完了。
     */
    private String forceRestock(RoleSession reader, RoleSession writer, MasterDataService.Drug drug) {
        if (reader == null || drug == null) {
            return "缺药剂师账号";
        }
        StockPick pick = validStock(reader, drug);
        if (pick == null) {
            return "药房没有 " + drug.name() + " 的在架有效批次";
        }
        if (pick.id() <= 0) {
            return createValidBatch(writer, drug);
        }
        ObjectNode in = http.mapper().createObjectNode();
        in.put("stockId", pick.id());
        // 强补一次要够跑一阵：6 并发 × 每人 2 片 ≈ 每分钟十几片，200 只能撑几分钟
        in.put("quantity", Math.max(1000, props.getJourney().getRestockQuantity()));
        // 入库走药剂师（pharmacy:stock:edit）：药库管理员只有 stock:add，对 stockInbound 是 403
        CallResult inbound = call("药房补货", "/pharmacy/stockInbound", reader, in);
        return ok(inbound) ? null : inbound.message();
    }

    /**
     * 找一条「HIS 锁库会认」的批次：在架（stock_status=1）且未过期。
     * 库存列表把过期/停用批次也算进可用量，只按列表求和会得出「够用」的错觉，
     * 一到结诊锁库就是 0 可用——这是仿真里最费时间的一类假失败。
     */
    private StockPick validStock(RoleSession pharmacist, MasterDataService.Drug drug) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("drugName", drug.name());
        q.put("stockRoom", 2);
        q.put("pageNum", 1);
        q.put("pageSize", 100);
        CallResult list = call("查库存", "/pharmacy/stockListPage", pharmacist, q);
        if (!ok(list)) {
            return null;
        }
        java.time.LocalDate today = java.time.LocalDate.now();
        long id = 0;
        double available = 0;
        for (JsonNode n : list.data().path("records")) {
            if (drug.id() > 0 && n.path("drugId").asLong() != drug.id()) {
                continue;
            }
            if (n.path("stockStatus").asInt(1) != 1) {
                continue;
            }
            String expiry = n.path("expiryDate").asText("");
            if (expiry.length() >= 10 && java.time.LocalDate.parse(expiry.substring(0, 10)).isBefore(today)) {
                continue;
            }
            available += n.path("availableQuantity").asDouble(0);
            if (id <= 0 && n.path("id").asLong() > 0) {
                id = n.path("id").asLong();
            }
        }
        if (id <= 0) {
            return null;
        }
        return new StockPick(id, available);
    }

    /** 没有可用批次（或全过期）时按药品字典建一条仿真批次，效期给两年。 */
    private String createValidBatch(RoleSession writer, MasterDataService.Drug drug) {
        if (writer == null) {
            return "缺建批账号";
        }
        String batchNo = "SIM-" + java.time.LocalDate.now() + "-A";
        ObjectNode b = http.mapper().createObjectNode();
        b.put("drugId", drug.id());
        b.put("batchNo", batchNo);
        b.put("productionDate", java.time.LocalDate.now().toString());
        b.put("expiryDate", java.time.LocalDate.now().plusYears(2).toString());
        b.put("quantity", 2000);
        b.put("costPrice", "1.00");
        b.put("stockRoom", 2);
        b.put("stockStatus", 1);
        CallResult created = call("药房建批", "/pharmacy/stockUpsert", writer, b);
        return ok(created) ? null : created.message();
    }

    private record StockPick(long id, double available) {
    }


    /** 本机动不了的一步：记一笔「跳过 + 原因」，动线继续往下走。 */
    private String skipStep(VisitSession s, String step, String reason) {
        steps.add(new StepTrace(step, false, 0, reason, 0));
        return null;
    }

    private CallResult call(String step, String path, RoleSession session, ObjectNode body) {
        if (session == null) {
            return new CallResult(0, "缺岗位", null, 0);
        }
        CallResult r = http.post(path, session.token(), body.toString());
        record(step, r);
        return r;
    }

    private CallResult postJson(String step, String path, RoleSession session, ObjectNode body) {
        if (session == null) {
            return new CallResult(0, "缺岗位", null, 0);
        }
        CallResult r = http.post(path, session.token(), body.toString());
        record(step, r);
        return r;
    }

    private void record(String step, CallResult r) {
        boolean good = ok(r);
        var stats = metrics.step("journey:" + step);
        if (r.httpStatus() == 0) {
            stats.recordHttp(r.elapsedMs());
        } else if (good) {
            stats.recordOk(r.elapsedMs());
        } else {
            stats.recordBiz(String.valueOf(r.bizCode()), r.elapsedMs());
        }
        steps.add(new StepTrace(step, good, r.bizCode(), r.message(), r.elapsedMs()));
    }

    private boolean ok(CallResult r) {
        return r.transportOk() && r.bizCode() == 200;
    }

    /**
     * 真实节奏下的站点停留。
     *
     * <p>停多久来自配置 journey.dwell-seconds（[最小, 最大] 秒，区间内随机）；
     * 没配该站点、或 realistic=false 时直接返回，等于压测档的「一路点到底」。
     */
    private void dwell(String station) {
        if (!props.getJourney().isRealistic()) {
            return;
        }
        java.util.List<Integer> range = props.getJourney().getDwellSeconds().get(station);
        if (range == null || range.isEmpty()) {
            return;
        }
        int min = range.get(0);
        int max = range.size() > 1 ? range.get(1) : min;
        int seconds = max <= min ? min : min + random.nextInt(max - min + 1);
        try {
            Thread.sleep(seconds * 1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Trace fail(VisitSession s, String step, String reason) {
        s.abortedAt = step;
        s.abortedReason = reason;
        // 中断原因必须落 warn：debug 级别下门诊链路全军覆没时日志里一个字都看不到，
        // 只能靠翻库反推是哪一步挂了。
        // 「连不上 HIS」会每 3 秒新开一个会话重复同一条：同一 step 5 分钟只留一条 warn，其余降 debug，
        // 业务类中断（审核被拒、单据状态不对）仍逐条保留，那是要看的。
        boolean transport = FailurePolicy.classifyMessage(reason) == FailureKind.TRANSPORT;
        if (!transport || FailureLog.allow("journey:" + step, 300)) {
            log.warn("会话中断于 {}：{}（患者 {} 挂号 {}）", step, reason, s.patientId, s.registId);
        } else {
            log.debug("会话中断于 {}：{}（患者 {} 挂号 {}）", step, reason, s.patientId, s.registId);
        }
        return new Trace(false, step, reason, s, List.copyOf(steps));
    }

    /**
     * 结诊提交：并发高时 HIS 会在检验/检查申请单与签名证书的行上死锁
     * （MySQLTransactionRollbackException: Deadlock found），报「系统内部错误」。
     * 死锁是瞬时冲突，同一份报文重发一次就过去了；不重试等于把已经做好的接诊白扔。
     */
    private CallResult submitRecord(RoleSession doctor, ObjectNode body) {
        CallResult r = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            r = call("结诊", "/medicalRecord/recordSubmitDirect", doctor, body);
            if (ok(r)) {
                return r;
            }
            String msg = r.message() == null ? "" : r.message();
            boolean transient_ = msg.contains("系统内部错误") || msg.contains("Deadlock") || msg.contains("死锁");
            if (!transient_) {
                return r;
            }
            try {
                Thread.sleep(120L * (attempt + 1));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return r;
            }
        }
        return r;
    }

    private static long parseLong(String v, long def) {
        try {
            return Long.parseLong(v.trim());
        } catch (Exception e) {
            return def;
        }
    }
}
