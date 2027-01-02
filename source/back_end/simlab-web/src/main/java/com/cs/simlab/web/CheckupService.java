package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.CheckupActor;
import com.cs.simlab.biz.journey.CaApprover;
import com.cs.simlab.biz.journey.CertSeeder;
import com.cs.simlab.biz.journey.CheckupActor.Act;
import com.cs.simlab.biz.journey.CheckupActor.ResultValue;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.biz.persona.Persona;
import com.cs.simlab.biz.persona.PersonaFactory;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.FailureAction;
import com.cs.simlab.common.http.FailureGuard;
import com.cs.simlab.common.http.FailureKind;
import com.cs.simlab.common.http.FailurePolicy;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 体检中心闭环状态机：登记 → 检查中 → 待总检 → 已出报告。
 *
 * <p>为什么体检要单独一条链路：门诊、住院、急诊都由门诊链路按号源自己长出来，
 * 体检是「按天来客」的独立业务，一天就十来位，不跟着门诊挂号走。
 * 之前体检的数据是脚本一次性塞进去的（固定 08:05、编号连号、写完就停），
 * 所以页面上永远是那几天，今天看还是前天的数据。
 *
 * <p>这里按真实节奏持续跑：
 * <ol>
 *   <li>每天在登记时段内补几位新体检人（今日登记数到上限就停手，第二天再补）；</li>
 *   <li>在办单每轮推一档：已登记 → 开始体检；检查中 → 把套餐里的检验/检查单在医技站跑完，
 *       再补录一般检查结果；结果齐 → 待总检；待总检 → 总检医师写结论；待审核 → 终检医师签发。</li>
 * </ol>
 *
 * <p>只推「今天登记」的单：历史体检单是体检档案，不该被仿真进程翻出来改状态；
 * 人工今天就登记的单跟仿真的同处一档，一起走完——真实体检中心也是攒够一批就统一总检。
 */
@Service
public class CheckupService {

    private static final Logger log = LoggerFactory.getLogger(CheckupService.class);

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 与 HIS CheckupStatusEnum 对齐：1 已登记 / 2 检查中 / 3 待总检 / 4 已出报告。 */
    private static final int REGISTERED = 1;
    private static final int IN_PROGRESS = 2;
    private static final int FINISHED = 3;
    /** HIS CheckupReportStatusEnum：0 草稿 / 1 待审核 / 2 已签发 / 3 已退回。 */
    private static final int REPORT_PENDING_AUDIT = 1;
    /** 医技记录状态：检验 6 已审核、检查 5 已审核（与 JourneyRunner 同一口径）。 */
    private static final int LAB_AUDITED = 6;
    private static final int INS_AUDITED = 5;

    private static final String SUGGESTION = "建议低盐低脂饮食、规律运动，异常项目 3-6 个月后复查";

    private final BizSimProperties props;
    private final JourneyService journey;
    private final CheckupActor actor;
    private final Random random;

    /** 单步失败冷却：键是「动作@单据ID」，同一处报错别每轮都撞。 */
    private final Map<String, LocalDateTime> cooldown = new ConcurrentHashMap<>();
    /**
     * 失败账本：按 HIS 返回码分类给冷却。
     *
     * <p>原来的 {@link #cooldown} 一刀切 3 分钟，于是「签名 PIN 错误」「适应证不符」这类
     * 重试一万次也不会变的拒绝，被每 3 分钟原样重发一次，日志刷满 WARN。
     * 永久性拒绝关 2 小时，网络/5xx 才按分钟级退避。
     */
    private final FailureGuard failures = new FailureGuard("checkup");
    /** 每张单最近一次失败的类型与文案：冷却时长要按类型算，单靠 cooldown 表拿不到。 */
    private final Map<String, FailureKind> lastFailKind = new ConcurrentHashMap<>();
    private final Map<String, String> lastFailMessage = new ConcurrentHashMap<>();
    /** 本轮观察：最近动作环形缓冲，给只读观察台用。 */
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    private final Map<String, Integer> todayCount = new LinkedHashMap<>();
    private LocalDate counterDate = LocalDate.now();
    private LocalDateTime lastRoundAt;
    private String lastNote = "";
    private int roundNo;

    /** 套餐缓存：套餐一天变不了几次，每轮都拉一遍反而多几十次调用。 */
    private List<JsonNode> packageCache = List.of();
    private LocalDateTime packageCachedAt;
    /** 第二位检查技师的证书是不是已经补过（补过就别每轮再问一次）。 */
    private boolean tech2CertReady;
    /** 体检终检医师（签发报告）的证书是不是已经补过。 */
    private boolean auditCertReady;
    /** 体检检查单的执行科室：检查项目目录里心电、超声、骨密度都挂这个科。 */
    private static final long TECH_DEPT_ID = 19580036L;
    private static final String TECH_DEPT_NAME = "放射科";
    private static final String MEDTECH_USER = "fanghuizhen";
    private static final String MEDTECH_NAME = "房慧珍";

    public CheckupService(BizSimProperties props, JourneyService journey) {
        this.props = props;
        this.journey = journey;
        long seed = props.getSeed() == 0 ? System.nanoTime() : props.getSeed();
        this.random = new Random(seed);
        this.actor = new CheckupActor(new JsonHttp(props.getBaseUrl()), random);
    }

    private BizSimProperties.Checkup cfg() {
        return props.getCheckup();
    }

    // ── 主循环 ──────────────────────────────────────────────

    /**
     * 跑一轮：先补新登记，再把在办单各推一档。
     *
     * <p>顺序不能反：先把昨天/上午的单往前推，再拉新客——否则新登记的一进来就被推进，
     * 「已登记」这一档在页面上停留不到一轮，看着像没人排队。
     */
    public synchronized Map<String, Object> sweep() {
        Map<String, Object> out = new LinkedHashMap<>();
        BizSimProperties.Checkup c = cfg();
        lastRoundAt = LocalDateTime.now();
        roundNo++;
        resetDailyCounters();

        if (!c.isEnabled()) {
            out.put("skipped", "体检闭环已关闭（cs-sim.checkup.enabled=false）");
            lastNote = "已关闭";
            return out;
        }
        RolePool pool = ensurePool();
        if (pool == null) {
            out.put("skipped", "岗位池未就绪（HIS 未登录成功）");
            lastNote = "岗位池未就绪";
            return out;
        }
        RoleSession clerk = pool.one("checkup");
        if (clerk == null) {
            out.put("skipped", "缺体检中心前台岗位（10053），登记这一步跑不了");
            lastNote = "缺体检前台岗位";
            return out;
        }

        List<Map<String, Object>> actions = new ArrayList<>();
        int[] advanced = sweepAdvance(pool, clerk, actions);
        int registered = sweepRegister(pool, clerk, actions);

        out.put("round", roundNo);
        out.put("at", lastRoundAt.format(TS));
        out.put("registered", registered);
        out.put("started", advanced[0]);
        out.put("checked", advanced[1]);
        out.put("concluded", advanced[2]);
        out.put("issued", advanced[3]);
        out.put("actions", actions);
        out.put("today", new LinkedHashMap<>(todayCount));
        lastNote = actions.isEmpty() ? "本轮无需推进" : String.valueOf(actions.get(actions.size() - 1).get("summary"));
        log.info("体检巡检第 {} 轮：登记 {}，已登记→检查中 {}，检查中→待总检 {}，总检提交 {}，报告签发 {}，动作 {} 条",
                roundNo, registered, advanced[0], advanced[1], advanced[2], advanced[3], actions.size());
        return out;
    }

    // ── 新登记 ──────────────────────────────────────────────

    /**
     * 补今天的体检登记。
     *
     * <p>今日已登记数到上限就不再拉客；过了登记时段也不再登记——但「今天一条都没有」时兜一发，
     * 免得仿真进程下午才起来、体检登记页当天全空。
     */
    private int sweepRegister(RolePool pool, RoleSession clerk, List<Map<String, Object>> actions) {
        BizSimProperties.Checkup c = cfg();
        LocalDate today = LocalDate.now();
        int already = todayRecords(clerk).size();
        int room = Math.min(c.getMaxNewPerRound(), Math.max(0, c.getMaxPerDay() - already));
        if (room <= 0) {
            return 0;
        }
        int hour = LocalTime.now().getHour();
        boolean inWindow = hour >= c.getStartHour() && hour < c.getEndHour();
        if (!inWindow && already > 0) {
            return 0;
        }
        List<JsonNode> packages = packages(clerk);
        if (packages.isEmpty()) {
            actions.add(row("CHECKUP_PACKAGE", false, "没有可用于登记的体检套餐（需定价已生效 + 已启用）", "", 0));
            return 0;
        }
        RoleSession builder = pool.one("cashier");
        if (builder == null) {
            builder = clerk;
        }

        int done = 0;
        for (int i = 0; i < room; i++) {
            Persona persona = PersonaFactory.next(18, 72);
            Act pat = actor.upsertPatient(builder.token(), persona);
            if (!pat.ok()) {
                actions.add(actRow(pat, persona.name(), 0, "建档失败：" + pat.message()));
                continue;
            }
            long patientId = pat.data().path("id").asLong(0);
            if (patientId <= 0) {
                actions.add(actRow(pat, persona.name(), 0, "建档未返回患者ID"));
                continue;
            }
            JsonNode pack = pickPackage(packages, persona.gender());
            if (pack == null) {
                actions.add(actRow(pat, persona.name(), 0, "没有匹配该患者性别的套餐"));
                continue;
            }
            long packageId = pack.path("id").asLong(0);
            Act reg = actor.createRecord(clerk.token(), patientId, packageId, today,
                    "SIM 仿真体检登记");
            String summary = reg.ok()
                    ? "登记成功：" + reg.data().path("recordNo").asText("") + " " + persona.name()
                    + " / " + pack.path("packageName").asText("")
                    : "登记被拒：" + reg.message() + "（" + persona.name() + "）";
            actions.add(actRow(reg, persona.name(), reg.data().path("id").asLong(0), summary));
            if (reg.ok()) {
                done++;
                bump("registered");
            } else if (reg.message() != null && reg.message().contains("已有未出报告")) {
                // 同一人被重复拉到（建档命中旧档案）：这不是链路故障，换下一个人
                continue;
            }
        }
        return done;
    }

    private JsonNode pickPackage(List<JsonNode> packages, Integer gender) {
        List<JsonNode> fit = new ArrayList<>();
        for (JsonNode p : packages) {
            int limit = p.path("genderLimit").asInt(0);
            if (limit == 0 || (gender != null && limit == gender)) {
                fit.add(p);
            }
        }
        if (fit.isEmpty()) {
            return null;
        }
        return fit.get(random.nextInt(fit.size()));
    }

    private List<JsonNode> packages(RoleSession clerk) {
        BizSimProperties.Checkup c = cfg();
        if (!c.getPackageIds().isBlank()) {
            Set<Long> wanted = new LinkedHashSet<>();
            for (String s : c.getPackageIds().split(",")) {
                try {
                    wanted.add(Long.parseLong(s.trim()));
                } catch (NumberFormatException ignored) {
                    // 配错的ID直接跳过，不让一行配置把整条链路停掉
                }
            }
            if (!wanted.isEmpty()) {
                List<JsonNode> fixed = new ArrayList<>();
                for (JsonNode p : loadPackages(clerk)) {
                    if (wanted.contains(p.path("id").asLong(0))) {
                        fixed.add(p);
                    }
                }
                if (!fixed.isEmpty()) {
                    return fixed;
                }
            }
        }
        return loadPackages(clerk);
    }

    private List<JsonNode> loadPackages(RoleSession clerk) {
        LocalDateTime now = LocalDateTime.now();
        if (packageCachedAt != null && packageCachedAt.plusMinutes(30).isAfter(now) && !packageCache.isEmpty()) {
            return packageCache;
        }
        CallResult r = actor.packages(clerk.token());
        List<JsonNode> list = CheckupActor.records(r);
        if (!list.isEmpty()) {
            packageCache = list;
            packageCachedAt = now;
        }
        return packageCache;
    }

    // ── 状态推进 ────────────────────────────────────────────

    private int[] sweepAdvance(RolePool pool, RoleSession clerk, List<Map<String, Object>> actions) {
        int[] counts = new int[4];
        counts[0] = advanceRegistered(clerk, actions);
        counts[1] = advanceInProgress(pool, clerk, actions);
        // 已经推到「待总检」的单子里，可能还有医技结果没审核（签发会以「N 项未审核」拦下来）。
        // 这类单不再往前走，但医技那一侧还得继续补，否则永远签不出去。
        advanceTechBackfill(pool, clerk, actions);
        counts[2] = advanceFinished(pool, clerk, actions);
        counts[3] = advanceReports(pool, clerk, actions);
        return counts;
    }

    /**
     * 给「待总检」的单子补跑医技审核。
     *
     * <p>体检医生的报告签发要求所有挂单结果都已审核；单子到了待总检之后
     * {@link #advanceInProgress} 就不再管它，医技那一侧就断供了。
     */
    private int advanceTechBackfill(RolePool pool, RoleSession clerk, List<Map<String, Object>> actions) {
        if (!cfg().isDriveTech()) {
            return 0;
        }
        int done = 0;
        for (JsonNode rec : openByStatus(clerk, FINISHED)) {
            if (done >= cfg().getAdvancePerRound() * 3) {
                break;
            }
            long id = rec.path("id").asLong(0);
            String name = rec.path("patientName").asText("");
            if (id <= 0 || cooled("TECH@" + id)) {
                continue;
            }
            CallResult detail = actor.detail(clerk.token(), id);
            if (detail.bizCode() != 200) {
                markCool("TECH@" + id);
                continue;
            }
            JsonNode record = detail.data();
            if (driveTech(pool, record.path("results"), actions, name, id, record.path("gender").asInt(0))) {
                done++;
            } else {
                markCool("TECH@" + id);
            }
        }
        return done;
    }

    /** 1 已登记 → 2 检查中。 */
    private int advanceRegistered(RoleSession clerk, List<Map<String, Object>> actions) {
        int done = 0;
        for (JsonNode rec : openByStatus(clerk, REGISTERED)) {
            if (done >= cfg().getAdvancePerRound()) {
                break;
            }
            long id = rec.path("id").asLong(0);
            if (id <= 0 || cooled("START@" + id)) {
                continue;
            }
            Act a = actor.start(clerk.token(), id);
            actions.add(actRow(a, rec.path("patientName").asText(""), id,
                    a.ok() ? "开始体检：" + rec.path("recordNo").asText("") + " " + rec.path("patientName").asText("")
                            : "开始体检失败：" + a.message()));
            if (a.ok()) {
                done++;
                bump("started");
            } else {
                markCool("START@" + id);
            }
        }
        return done;
    }

    /**
     * 2 检查中：先把套餐里的检验/检查单在医技站跑完（结果由医技审核后回填），
     * 再补录一般检查的结果；结果一录齐，HIS 自己把单据推到「待总检」。
     */
    private int advanceInProgress(RolePool pool, RoleSession clerk, List<Map<String, Object>> actions) {
        int done = 0;
        for (JsonNode rec : openByStatus(clerk, IN_PROGRESS)) {
            if (done >= cfg().getAdvancePerRound()) {
                break;
            }
            long id = rec.path("id").asLong(0);
            String name = rec.path("patientName").asText("");
            if (id <= 0 || cooled("CHECK@" + id)) {
                continue;
            }
            CallResult detail = actor.detail(clerk.token(), id);
            if (detail.bizCode() != 200) {
                markCool("CHECK@" + id);
                actions.add(row("CHECKUP_DETAIL", false, "读体检详情失败：" + detail.message(), name, id));
                continue;
            }
            JsonNode record = detail.data();
            JsonNode results = record.path("results");

            boolean techOk = true;
            if (cfg().isDriveTech()) {
                techOk = driveTech(pool, results, actions, name, id, record.path("gender").asInt(0));
            }

            int filled = 0;
            {
                // 医技审核后结果会回填到体检结果行，回读一次再补剩下的项。
                // 医技单没跑通（项目目录没配执行科室、非放射项目没有第二签发人…）也不能把登记卡死：
                // 体检医生本来就有权直接录结果，真实体检中心也是「医技报不出来的项由总检医生补录」。
                CallResult again = actor.detail(clerk.token(), id);
                JsonNode fresh = again.bizCode() == 200 ? again.data().path("results") : results;
                for (JsonNode r : fresh) {
                    String value = r.path("resultValue").asText("");
                    if (!value.isBlank()) {
                        continue;
                    }
                    if (techAudited(r)) {
                        // 医技已审核但这一行没回填上：那是回填口径的问题，不能拿手工值盖过去
                        continue;
                    }
                    ResultValue v = actor.makeValue(r.path("itemName").asText(""), r.path("itemCode").asText(""),
                            r.path("refStandard").asText(""), record.path("gender").asInt(0), true);
                    Act saved = actor.saveResult(clerk.token(), r.path("id").asLong(0), v, clerk.realName());
                    if (saved.ok()) {
                        filled++;
                    } else {
                        actions.add(actRow(saved, name, id, "录结果失败：" + r.path("itemName").asText("") + " " + saved.message()));
                    }
                }
            }
            if (filled > 0) {
                actions.add(row("CHECKUP_RESULT", true, "录入检查结果 " + filled + " 项：" + name, name, id));
                bump("checked");
                done++;
            } else if (!techOk) {
                markCool("CHECK@" + id);
            }
        }
        return done;
    }

    /**
     * 把这张体检单的医技单跑完。
     *
     * @return 全部医技单都已是「已审核」时返回 true
     */
    private boolean driveTech(RolePool pool, JsonNode results, List<Map<String, Object>> actions,
                              String patientName, long recordId, Integer gender) {
        Map<Long, Integer> labOrders = new LinkedHashMap<>();
        Map<Long, List<CheckupActor.LabLine>> labLines = new LinkedHashMap<>();
        Map<Long, Integer> insOrders = new LinkedHashMap<>();
        Map<Long, String> insNames = new LinkedHashMap<>();
        for (JsonNode r : results) {
            long techId = r.path("techRecordId").asLong(0);
            if (techId <= 0) {
                continue;
            }
            int type = r.path("techRecordType").asInt(1);
            int status = r.path("techRecordStatus").asInt(0);
            if (type == 1) {
                labOrders.merge(techId, status, Math::max);
                labLines.computeIfAbsent(techId, k -> new ArrayList<>()).add(new CheckupActor.LabLine(
                        r.path("itemCode").asText(""), r.path("itemName").asText(""),
                        r.path("unit").asText(""), r.path("refStandard").asText("")));
            } else {
                insOrders.merge(techId, status, Math::max);
                insNames.putIfAbsent(techId, r.path("itemName").asText(""));
            }
        }
        boolean allAudited = true;
        String pin = props.getJourney().getSignPin();

        RoleSession lab = pool.one("lab");
        RoleSession lab2 = pool.one("lab2");
        for (Map.Entry<Long, Integer> e : labOrders.entrySet()) {
            if (e.getValue() >= LAB_AUDITED || lab == null) {
                continue;
            }
            // 录入与审核必须两个人：HIS 会拒「自己审自己写的报告」，缺第二位技师就退回同一人（会被拒并留痕）
            RoleSession auditor = lab2 != null && !lab2.realName().equals(lab.realName()) ? lab2 : lab;
            Act a = actor.runLab(lab.token(), lab.realName(), auditor.token(), auditor.realName(), e.getKey(), pin,
                    labLines.getOrDefault(e.getKey(), List.of()), gender);
            actions.add(actRow(a, patientName, recordId,
                    a.ok() ? "检验出报告：" + patientName : "检验执行失败：" + a.message()));
            if (!a.ok()) {
                allAudited = false;
            }
        }

        List<RoleSession> techs = pool.all("inspection");
        RoleSession tech2 = pool.one("inspection2");
        ensureTech2Cert(pool, tech2);
        RoleSession ecgTech = pool.one("ecginsp");
        RoleSession ecgDoc = pool.one("ecgdoc");
        RoleSession ecgAudit = pool.one("ecgaudit");
        RoleSession radiodoc = pool.one("radiodoc");
        RoleSession radioaudit = pool.one("radioaudit");
        RoleSession radiopub = pool.one("radiopub");
        // 心电的写与审必须两个人：写报告的人不能审自己的报告，两个别名指到同一个人时换一位
        if (ecgDoc != null && ecgAudit != null && ecgDoc.employeeId() == ecgAudit.employeeId()) {
            RoleSession other = pool.one("ecgdoc");
            if (other != null && other.employeeId() != ecgDoc.employeeId()) {
                ecgAudit = other;
            }
        }
        CheckupActor.Crew crew = new CheckupActor.Crew(techs, tech2, ecgTech, ecgDoc, ecgAudit,
                radiodoc, radioaudit, radiopub, pool::inspectionAuditorFor);
        for (Map.Entry<Long, Integer> e : insOrders.entrySet()) {
            if (e.getValue() >= INS_AUDITED || techs.isEmpty()) {
                allAudited = false;
                continue;
            }
            String itemName = insNames.getOrDefault(e.getKey(), "常规检查");
            Act a = actor.runInspection(crew, e.getKey(), itemName, pin);
            actions.add(actRow(a, patientName, recordId,
                    a.ok() ? "检查出报告：" + itemName + " / " + patientName : "检查执行失败：" + a.message()));
            if (!a.ok()) {
                allAudited = false;
            }
        }
        return allAudited;
    }

    /**
     * 第二位检查技师的签名证书：非放射项目的检查报告要他审核，没有证书 HIS 会拒签。
     *
     * <p>走的是 HIS 正规发证流程（生成密钥对 → 提交 CA 申请 → CA 签发回填），
     * 和门诊链路给医生补证书是同一套东西，不是往库里塞假证。
     */
    private void ensureTech2Cert(RolePool pool, RoleSession tech2) {
        if (tech2CertReady || tech2 == null) {
            return;
        }
        RoleSession itadmin = pool.one("itadmin");
        if (itadmin == null) {
            return;
        }
        try {
            BizSimProperties.Journey jc = props.getJourney();
            // 只提交申请不审批，单子会一直停在 CA 的待审核里，证书永远不生效；
            // 这里和门诊补证走同一套：真实审核员 + 操作员账号把单子审过去、签出来。
            CaApprover caApprover = jc.isCaAutoApprove()
                    ? new CaApprover(jc.getCaBaseUrl(), jc.getCaApprovers(), jc.getCaOperator(),
                            jc.getCaIssueIntervalMs())
                    : null;
            CertSeeder seeder = new CertSeeder(new JsonHttp(props.getBaseUrl()), jc.getSignPin(), caApprover);
            boolean ok = seeder.ensureIssued(itadmin, tech2.employeeId(), tech2.realName(), tech2.deptId(), "");
            tech2CertReady = ok;
            if (!ok) {
                log.debug("检查技师 {} 的签名证书尚未就绪，非放射项目本轮改由体检医生录结果", tech2.realName());
            }
        } catch (Exception e) {
            log.debug("补检查技师签名证书失败：{}", e.getMessage());
        }
    }

    /**
     * 体检终检医师的签名证书：终检签发要对报告 PDF 电子签名，没有证书 HIS 会拒签。
     * 走 HIS 正规发证流程（生成密钥对 → 提交 CA 申请 → CA 签发回填），与检查技师补证同一套。
     */
    private void ensureAuditCert(RolePool pool) {
        if (auditCertReady) {
            return;
        }
        RoleSession audit = pool.one("checkupaudit");
        if (audit == null) {
            return;
        }
        RoleSession itadmin = pool.one("itadmin");
        if (itadmin == null) {
            return;
        }
        try {
            BizSimProperties.Journey jc = props.getJourney();
            CaApprover caApprover = jc.isCaAutoApprove()
                    ? new CaApprover(jc.getCaBaseUrl(), jc.getCaApprovers(), jc.getCaOperator(),
                            jc.getCaIssueIntervalMs())
                    : null;
            CertSeeder seeder = new CertSeeder(new JsonHttp(props.getBaseUrl()), jc.getSignPin(), caApprover);
            boolean ok = seeder.ensureIssued(itadmin, audit.employeeId(), audit.realName(), audit.deptId(), "");
            auditCertReady = ok;
            if (!ok) {
                log.debug("终检医师 {} 的签名证书尚未就绪，本轮报告签发将被签名域拒绝", audit.realName());
            }
        } catch (Exception e) {
            log.debug("补终检医师签名证书失败：{}", e.getMessage());
        }
    }

    /** 这一行挂的医技单是否已经审核完：检验 6、检查 5 起算，取消的单不参与。 */
    private boolean techAudited(JsonNode row) {
        long techId = row.path("techRecordId").asLong(0);
        if (techId <= 0) {
            return false;
        }
        int status = row.path("techRecordStatus").asInt(0);
        int type = row.path("techRecordType").asInt(1);
        return type == 1 ? status >= LAB_AUDITED : status >= INS_AUDITED;
    }

    /** 3 待总检 → 总检医师写结论，报告进「待审核」。 */
    private int advanceFinished(RolePool pool, RoleSession clerk, List<Map<String, Object>> actions) {
        int done = 0;
        RoleSession doctor = pool.one("checkupdoc");
        if (doctor == null) {
            return 0;
        }
        for (JsonNode rec : openByStatus(clerk, FINISHED)) {
            if (done >= cfg().getAdvancePerRound()) {
                break;
            }
            long id = rec.path("id").asLong(0);
            String name = rec.path("patientName").asText("");
            if (id <= 0 || cooled("CONCLUDE@" + id)) {
                continue;
            }
            CallResult detail = actor.detail(doctor.token(), id);
            if (detail.bizCode() != 200) {
                markCool("CONCLUDE@" + id);
                continue;
            }
            JsonNode record = detail.data();
            String conclusion = conclusionOf(record);
            Act a = actor.submit(doctor.token(), id, conclusion, SUGGESTION);
            actions.add(actRow(a, name, id, a.ok()
                    ? "总检提交：" + record.path("recordNo").asText("") + " " + name
                    : "总检提交失败：" + a.message()));
            if (a.ok()) {
                done++;
                bump("concluded");
            } else {
                markCool("CONCLUDE@" + id);
            }
        }
        return done;
    }

    /** 报告待审核 → 终检医师签发（HIS 强制总检与终检不能同一人）。 */
    private int advanceReports(RolePool pool, RoleSession clerk, List<Map<String, Object>> actions) {
        int done = 0;
        List<RoleSession> auditors = pool.all("checkupaudit");
        if (auditors == null || auditors.isEmpty()) {
            return 0;
        }
        ensureAuditCert(pool);
        CallResult list = actor.records(clerk.token(), null, null, REPORT_PENDING_AUDIT);
        for (JsonNode rec : oldestFirst(withinBackfill(CheckupActor.records(list)))) {
            if (done >= cfg().getAdvancePerRound()) {
                break;
            }
            long id = rec.path("id").asLong(0);
            String name = rec.path("patientName").asText("");
            String recordNo = rec.path("recordNo").asText("");
            String writer = rec.path("writeBy").asText("");
            if (id <= 0 || cooled("AUDIT@" + id)) {
                continue;
            }
            Act last = null;
            boolean issued = false;
            // 换人转向：PIN/证书不可用、权限不足、正好是写总检的人 —— 换下一位终检医师再来，
            // 而不是同一个人原地重试（签名失败时换人就能过，换不了才关单子等人工）
            for (RoleSession candidate : auditors) {
                if (candidate.realName().equals(writer)) {
                    continue;
                }
                Act a = actor.audit(candidate.token(), id, "同意总检意见，签发报告",
                        props.getJourney().getSignPin());
                last = a;
                if (a.ok()) {
                    issued = true;
                    done++;
                    bump("issued");
                    actions.add(actRow(a, name, id, "报告签发：" + recordNo + " " + name
                            + "（" + candidate.realName() + "）"));
                    break;
                }
                FailureKind kind = FailurePolicy.classify(a.httpStatus(), a.bizCode(), a.message());
                FailureAction action = FailurePolicy.actionOf(kind, a.message());
                actions.add(actRow(a, name, id, "报告签发失败（" + candidate.realName() + "）：" + a.message()));
                if (action != FailureAction.SWITCH_ACCOUNT) {
                    break;
                }
                log.debug("签发换人：{} 不行（{}），换下一位终检医师", candidate.realName(), kind);
            }
            if (!issued && last != null) {
                markCool("AUDIT@" + id);
            }
        }
        return done;
    }

    // ── 结论 ────────────────────────────────────────────────

    /** 总检结论按实际结果拼：异常几项、哪几项，写「未见异常」还是「建议复查」都有据可依。 */
    private String conclusionOf(JsonNode record) {
        List<String> abnormal = new ArrayList<>();
        int total = 0;
        for (JsonNode r : record.path("results")) {
            total++;
            if (r.path("abnormalFlag").asInt(0) == 1) {
                String unit = r.path("unit").asText("");
                abnormal.add(r.path("itemName").asText("") + " " + r.path("resultValue").asText("")
                        + (unit.isBlank() ? "" : unit));
            }
        }
        if (abnormal.isEmpty()) {
            return "本次体检共 " + total + " 项，未见明显异常";
        }
        List<String> head = abnormal.size() > 4 ? abnormal.subList(0, 4) : abnormal;
        String more = abnormal.size() > 4 ? " 等 " + abnormal.size() + " 项" : "";
        return "本次体检共 " + total + " 项，异常 " + abnormal.size() + " 项：" + String.join("、", head) + more
                + "，建议专科门诊复查";
    }

    // ── 只读状态 ────────────────────────────────────────────

    /** 观察台数据：链路在跑什么、今天登记/推进多少、岗位是否齐。 */
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        BizSimProperties.Checkup c = cfg();
        m.put("enabled", c.isEnabled());
        m.put("auto", c.isAuto());
        m.put("tickMinutes", c.getTickMinutes());
        m.put("maxPerDay", c.getMaxPerDay());
        m.put("window", c.getStartHour() + ":00-" + c.getEndHour() + ":00");
        m.put("round", roundNo);
        m.put("lastRoundAt", lastRoundAt == null ? null : lastRoundAt.format(TS));
        m.put("lastNote", lastNote);
        m.put("today", new LinkedHashMap<>(todayCount));

        RolePool pool = journey.pool();
        if (pool != null) {
            Map<String, Object> roles = new LinkedHashMap<>();
            for (String role : List.of("checkup", "checkupdoc", "checkupaudit", "lab",
                    "inspection", "inspection2", "ecginsp", "ecgdoc", "ecgaudit",
                    "radiodoc", "radioaudit", "usdoc", "usaudit", "insaudit")) {
                roles.put(role, pool.all(role).stream().map(s -> s.realName() + "@" + s.deptId()).toList());
            }
            m.put("roles", roles);
        }
        List<Map<String, Object>> rows;
        synchronized (recent) {
            rows = new ArrayList<>(recent);
        }
        m.put("recent", rows);
        return m;
    }

    /**
     * 体检检查单都落在放射科（检查项目目录里心电、超声、骨密度的执行科室也是它），
     * 而心电工作站、超声工作站的签到/采集只授给「医技人员(10017)」——放射科原本没有这个岗位，
     * 这几张单就没人接得下来，体检报告永远卡在「医技未审核」。
     * 这里按 HIS 正规流程补一个岗位：员工建档 + 登录账号 + 岗位(10017@放射科) + CA 发证。
     */
    public Map<String, Object> bootstrapMedtech() {
        Map<String, Object> out = new LinkedHashMap<>();
        RoleSession admin = ensurePool().one("admin");
        RoleSession itadmin = ensurePool().one("itadmin");
        if (admin == null || itadmin == null) {
            out.put("ok", false);
            out.put("note", "缺 admin / itadmin 岗位会话，无法建号发证");
            return out;
        }
        JsonHttp http = new JsonHttp(props.getBaseUrl());

        long empId = findEmpId(http, admin, MEDTECH_NAME);
        if (empId <= 0) {
            ObjectNode create = http.mapper().createObjectNode();
            create.put("userName", MEDTECH_USER);
            create.put("realName", MEDTECH_NAME);
            create.put("userType", 1);
            create.put("status", 1);
            create.put("gender", 2);
            // 员工建档的身份证号必填（HIS 侧服务层强校验），医技建号不带给 400
            create.put("idCard", PersonaFactory.idCardForStaff(2));
            create.put("title", "401");
            create.put("position", "31");
            ObjectNode post = create.putArray("posts").addObject();
            post.put("roleCode", "10017");
            post.put("deptId", TECH_DEPT_ID);
            post.put("isPrimary", 1);
            CallResult created = http.post("/system/user/userUpsert", admin.token(), create.toString());
            if (created.bizCode() != 200) {
                out.put("ok", false);
                out.put("note", "建号失败：" + created.message());
                return out;
            }
            empId = findEmpId(http, admin, MEDTECH_NAME);
        }
        out.put("empId", empId);
        if (empId <= 0) {
            out.put("ok", false);
            out.put("note", "建号后回查不到员工 " + MEDTECH_NAME);
            return out;
        }

        BizSimProperties.Journey jc = props.getJourney();
        CaApprover caApprover = jc.isCaAutoApprove()
                ? new CaApprover(jc.getCaBaseUrl(), jc.getCaApprovers(), jc.getCaOperator(),
                        jc.getCaIssueIntervalMs())
                : null;
        CertSeeder seeder = new CertSeeder(http, jc.getSignPin(), caApprover);
        boolean issued = seeder.ensureIssued(itadmin, empId, MEDTECH_NAME, TECH_DEPT_ID, TECH_DEPT_NAME);
        out.put("issued", issued);
        out.put("ok", issued);
        out.put("note", issued
                ? MEDTECH_NAME + "（" + MEDTECH_USER + "，10017@" + TECH_DEPT_NAME + "）岗位与签名证书已就绪"
                : "建号完成但证书未到生效状态，CA 后台需再看一眼");
        return out;
    }

    private long findEmpId(JsonHttp http, RoleSession admin, String empName) {
        String q = java.net.URLEncoder.encode(empName, java.nio.charset.StandardCharsets.UTF_8);
        CallResult r = http.get("/system/employee/listPage?empName=" + q + "&pageNum=1&pageSize=10",
                admin.token());
        if (r.bizCode() != 200) {
            return 0;
        }
        for (JsonNode row : r.data().path("records")) {
            if (empName.equals(row.path("empName").asText(""))) {
                return row.path("id").asLong(0);
            }
        }
        return 0;
    }

    // ── 内部工具 ────────────────────────────────────────────

    private List<JsonNode> todayRecords(RoleSession clerk) {
        return CheckupActor.records(actor.records(clerk.token(), null, LocalDate.now(), null));
    }

    /**
     * 在办单：按状态拉全部在办单（不限今天），按回溯窗口过滤，老的先推。
     *
     * <p>为什么不看「今天」：仿真进程重启、夜里停机、演示中途停摆，都会在已登记/检查中
     * 留下一批半截单。只扫今天的话它们永远停在原地，页面上越积越多，看着像链路卡死。
     * 收口范围由 {@code cs-sim.checkup.backfill-days} 控制，更早的体检档案不翻。
     */
    private List<JsonNode> openByStatus(RoleSession clerk, int status) {
        CallResult raw = actor.records(clerk.token(), status, null, null);
        if (raw == null || raw.bizCode() != 200) {
            // 拉不到单子要留痕：静默返回空列表时，页面上就是「一堆单子永远不动」而日志干净得像没问题。
            // 但同一个原因连续出现只报一次（HIS 停机时 5 分钟一轮的 WARN 会把日志刷满）。
            FailureKind kind = FailurePolicy.classify(raw);
            String msg = raw == null ? "无响应" : raw.bizCode() + " " + raw.message();
            if (failures.record("CHECKUP_LIST@" + status, kind, msg)) {
                log.warn("拉体检单失败（{}，状态 {}，{}）：{}", clerk.realName(), status,
                        FailurePolicy.describe(kind), msg);
            } else {
                log.debug("拉体检单仍失败（状态 {}，{}）：{}", status, kind, msg);
            }
            return List.of();
        }
        return oldestFirst(withinBackfill(CheckupActor.records(raw)));
    }

    /** 只留最近 backfill-days 天内的单；日期读不出来就照常推进，宁可多跑一遍也别漏。 */
    private List<JsonNode> withinBackfill(List<JsonNode> rows) {
        LocalDate floor = LocalDate.now().minusDays(Math.max(1, cfg().getBackfillDays()));
        List<JsonNode> kept = new ArrayList<>();
        for (JsonNode r : rows) {
            String date = r.path("checkupDate").asText("");
            if (date.length() >= 10) {
                try {
                    if (LocalDate.parse(date.substring(0, 10)).isBefore(floor)) {
                        continue;
                    }
                } catch (RuntimeException ignored) {
                    // 日期格式不认识：照常推进
                }
            }
            kept.add(r);
        }
        return kept;
    }

    /** 体检先来先做：同样的轮次配额，先给最早登记的单，别让新单把老单挤在队尾。 */
    private List<JsonNode> oldestFirst(List<JsonNode> rows) {
        List<JsonNode> sorted = new ArrayList<>(rows);
        sorted.sort(Comparator
                .comparing((JsonNode r) -> r.path("checkupDate").asText(""))
                .thenComparing(r -> r.path("recordNo").asText("")));
        return sorted;
    }

    private RolePool ensurePool() {
        RolePool pool = journey.pool();
        if (pool == null || pool.snapshot().isEmpty()) {
            try {
                journey.init(false);
            } catch (Exception e) {
                log.debug("岗位池初始化失败：{}", e.getMessage());
            }
            pool = journey.pool();
        }
        return pool;
    }

    private void resetDailyCounters() {
        LocalDate today = LocalDate.now();
        if (!today.equals(counterDate)) {
            counterDate = today;
            todayCount.clear();
        }
    }

    private void bump(String key) {
        todayCount.merge(key, 1, Integer::sum);
    }

    private Map<String, Object> row(String step, boolean ok, String summary, String patient, long recordId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("at", LocalDateTime.now().format(TS));
        row.put("step", step);
        row.put("ok", ok);
        row.put("summary", summary);
        row.put("patient", patient == null ? "" : patient);
        row.put("recordId", recordId);
        push(row);
        if (!ok) {
            bump("fails");
        }
        return row;
    }

    private Map<String, Object> actRow(Act a, String patient, long recordId, String summary) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("at", LocalDateTime.now().format(TS));
        row.put("step", a.step());
        row.put("ok", a.ok());
        row.put("ms", a.ms());
        row.put("summary", summary);
        row.put("patient", patient == null ? "" : patient);
        row.put("recordId", recordId);
        if (!a.ok()) {
            FailureKind kind = FailurePolicy.classify(a.httpStatus(), a.bizCode(), a.message());
            row.put("error", "HTTP " + a.httpStatus() + " / " + a.bizCode() + " " + a.message());
            row.put("failKind", kind.name());
            bump("fails");
            // 冷却时长要按「这张单为什么失败」算：markCool 的键是「步骤@单据ID」，
            // 这里按单据 ID 与「CHECK@ID」各记一份，后面无论哪个步骤关冷却都能查到原因
            if (recordId > 0) {
                lastFailKind.put("CHECK@" + recordId, kind);
                lastFailMessage.put("CHECK@" + recordId, summary);
                lastFailKind.put(String.valueOf(recordId), kind);
                lastFailMessage.put(String.valueOf(recordId), summary);
            }
            lastFailKind.put(a.step() + "@" + recordId, kind);
            lastFailMessage.put(a.step() + "@" + recordId, summary);
            if (kind == FailureKind.DUPLICATE) {
                // 对方说的是「已经做过了」：这不是故障，别当失败刷日志
                log.debug("体检{}已是目标状态（{}）：{}", a.step(), recordId, a.message());
            } else if (failures.record(a.step() + "@" + recordId, kind, summary)) {
                log.warn("体检{}失败（{}，{}）：{}", a.step(), recordId, FailurePolicy.describe(kind), summary);
            } else {
                // 冷却期内重复撞同一个拒绝：只进看板，不再写 WARN
                log.debug("体检{}仍在冷却（{}，{}）：{}", a.step(), recordId, kind, summary);
            }
        }
        push(row);
        return row;
    }

    private void push(Map<String, Object> row) {
        synchronized (recent) {
            recent.addFirst(row);
            while (recent.size() > 40) {
                recent.removeLast();
            }
        }
    }

    private boolean cooled(String key) {
        LocalDateTime until = cooldown.get(key);
        if (until != null && until.isAfter(LocalDateTime.now())) {
            return true;
        }
        return failures.blocked(key);
    }

    /**
     * 关掉这张单一段时间，时长由最近一次失败的类型决定：
     * 业务规则拒绝（PIN 错、适应证不符）2 小时，网络/5xx 走分钟级退避，都过不了配置的兜底冷却。
     */
    private void markCool(String key) {
        // 键是「步骤@单据ID」：失败类型按单据 ID 记，哪一步关的冷却都能对上同一张单的原因
        int at = key.indexOf('@');
        String idPart = at > 0 ? key.substring(at + 1) : "";
        FailureKind kind = lastFailKind.getOrDefault(idPart,
                lastFailKind.getOrDefault(key, FailureKind.SERVER));
        String msg = lastFailMessage.getOrDefault(idPart, lastFailMessage.getOrDefault(key, ""));
        long seconds = FailurePolicy.cooldownSeconds(kind);
        if (seconds <= 0) {
            seconds = Math.max(60L, cfg().getCooldownMinutes() * 60L);
        }
        failures.record(key, kind, msg);
        cooldown.put(key, LocalDateTime.now().plusSeconds(seconds));
    }
}
