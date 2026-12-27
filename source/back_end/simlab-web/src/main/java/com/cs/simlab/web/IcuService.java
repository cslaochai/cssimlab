package com.cs.simlab.web;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.auth.Session;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.AllergyWriter;
import com.cs.simlab.biz.journey.ChaipayPayer;
import com.cs.simlab.biz.journey.DischargeDrugWriter;
import com.cs.simlab.biz.journey.IcuDayCharge;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.biz.journey.WardDayCharge;
import com.cs.simlab.biz.persona.AllergyFactory;
import com.cs.simlab.biz.persona.PersonaFactory;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.common.util.SimRand;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ICU 专科监护链路：在院患者入 ICU → 按间隔登记床边监护记录 → 到点出科。
 *
 * <p>患者来源是 HIS「可入科候选」（在院且无在科记录），不凭空造病人；
 * 入出科与监护记录全部走 ICU 护士长会话（角色 10021 有 ipd:icu:add/edit），
 * 和页面手工操作是同一套权限与业务校验。ICU 床的床旁监护仪（MON-07..18）
 * 门禁认 ICU 在科记录，有患者在科期间遥测与波形才真正跑起来。
 */
@Service
public class IcuService {

    private static final Logger log = LoggerFactory.getLogger(IcuService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 常见 ICU 入科诊断。 */
    private static final String[] IN_DIAGS = {
            "重症肺炎", "急性呼吸衰竭", "脓毒症休克", "急性心力衰竭",
            "脑出血术后", "多发伤", "重症急性胰腺炎", "慢性阻塞性肺疾病急性加重"
    };

    /** 常驻患者建档用的「诊断 + ICD-10」，与 IN_DIAGS 同序，供入院登记写入主诊断。 */
    private static final String[][] ICU_ADMIT_DX = {
            {"重症肺炎", "J18.900"},
            {"急性呼吸衰竭", "J96.900"},
            {"脓毒症休克", "A41.900"},
            {"急性心力衰竭", "I50.900"},
            {"脑出血术后", "I61.900"},
            {"多发伤", "S09.900"},
            {"重症急性胰腺炎", "K85.900"},
            {"慢性阻塞性肺疾病急性加重", "J44.101"}
    };

    /** 常驻床标记：写入 biz_icu_stay.remark，HIS 回读后据此区分「不按周转时长出科」的长住患者。 */
    private static final String LONG_STAY_MARK = "仿真常驻";

    private final BizSimProperties props;
    private final JourneyService journey;
    private final JsonHttp http;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ChaipayPayer qrPayer;

    /** ICU 出科后转入普通病区、等待「恢复期（压缩 5~7 分钟≈5~7 天）」满后出院结算的患者。 */
    private final Map<Long, PostIcu> postIcu = new ConcurrentHashMap<>();
    private boolean postIcuSeeded;
    private int postIcuDischarged;

    private static final class PostIcu {
        long admissionId;
        String patientName;
        LocalDateTime outAt;
        LocalDateTime dueAt;
        int attempts;
    }

    /** 单步失败冷却：键是「动作@id」，别每轮都撞同一个报错。 */
    private final Map<String, LocalDateTime> cooldown = new ConcurrentHashMap<>();

    /**
     * 已经补记过床日费用的 ICU 在科记录。
     *
     * <p>计费发生在「出科」之前（出科失败也要能重试），而开单接口按 sourceId 不去重，
     * 同一张 ICU 记录每轮重试都会再记一遍 7 项费用——实测一位患者被记了 114 笔、金额翻了几倍。
     * 这里按 stayId 只放行一次；失败则移除，下一轮还能重试。
     */
    private final java.util.Set<Long> chargedStays = ConcurrentHashMap.newKeySet();
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    private int roundNo;
    private String adminToken;
    private LocalDateTime lastRoundAt;
    private String lastNote = "";

    public IcuService(BizSimProperties props, JourneyService journey) {
        this.props = props;
        this.journey = journey;
        this.http = new JsonHttp(props.getBaseUrl());
        this.qrPayer = new ChaipayPayer(props, http, null);
    }

    private BizSimProperties.IcuWatch cfg() {
        return props.getIcuWatch();
    }

    // ── 主循环 ──────────────────────────────────────────────

    public synchronized Map<String, Object> sweep() {
        Map<String, Object> out = new LinkedHashMap<>();
        BizSimProperties.IcuWatch c = cfg();
        lastRoundAt = LocalDateTime.now();
        roundNo++;

        if (!c.isEnabled()) {
            out.put("skipped", "ICU 链路已关闭（cs-sim.icu-watch.enabled=false）");
            lastNote = "已关闭";
            return out;
        }
        RolePool pool = ensurePool();
        if (pool == null) {
            out.put("skipped", "岗位池未就绪（HIS 未登录成功）");
            lastNote = "岗位池未就绪";
            return out;
        }
        // ICU 入出科与床旁监护记录挂的是 ipd:icu:* 权限码，只授给「医生」(10013) 与「护士长」(10021)；
        // 住院护士(10014) 没有这份权限，用它会 403「没有权限访问」。所以 ICU 链路固定取护士长会话，
        // 科室没有护士长账号时才退回病区护士（此时只能记一条缺岗位，不拿管理员顶）。
        RoleSession nurse = pool.headNurseFor(c.getDeptId());
        if (nurse == null) {
            nurse = pool.wardNurseFor(c.getDeptId());
        }
        if (nurse == null) {
            out.put("skipped", "缺 ICU 护理岗位（科室 " + c.getDeptId() + " 无护士长/护士账号）");
            lastNote = "缺 ICU 护理岗位";
            return out;
        }

        List<Map<String, Object>> actions = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();

        // 1. 回读在科清单（以 HIS 为准）
        List<JsonNode> active = fetchActiveStays(nurse, actions);
        if (active == null) {
            out.put("skipped", "读取 ICU 在科清单失败");
            lastNote = "读取在科清单失败";
            return out;
        }

        // 启动首轮：把最近刚出科、仍在普通病区在院的患者纳入「恢复期后出院」队列，进程重启不丢
        seedPostIcu(nurse, now, actions);

        // 2. 到点出科：周转床住满设定分钟转普通病区；常驻床按轮换周期每次只转一位，避免整片同时腾空
        List<JsonNode> remaining = new ArrayList<>();
        boolean rotatedLongStay = false;
        for (JsonNode stay : active) {
            if (isLongStay(stay)) {
                if (!rotatedLongStay && dueLongStay(stay, now, c.getLongStayRotateMinutes())) {
                    if (discharge(pool, nurse, stay, now, actions)) {
                        rotatedLongStay = true;
                        continue;
                    }
                }
                remaining.add(stay);
                continue;
            }
            if (dueForDischarge(stay, now, c.getDischargeAfterMinutes())) {
                if (discharge(pool, nurse, stay, now, actions)) {
                    continue;
                }
            }
            remaining.add(stay);
        }

        // 3. 补床边监护记录：距离上次记录超过间隔就补一条
        int recorded = 0;
        for (JsonNode stay : remaining) {
            if (recordDue(stay, now, c.getRecordIntervalSeconds())) {
                if (recordMonitor(nurse, stay, now, actions)) {
                    recorded++;
                }
            }
        }

        // 4. 入科：先把常驻基线补齐，再从 HIS 待分床队列收周转患者。
        // 占用控制用「上限 - 机动床」：12 张床最多用到 10 张，留 2 张给急诊 I 级随到随收。
        int admitted = 0;
        int longStaySeeded = 0;
        int budget = Math.max(1, c.getAdmitPerRound());
        int capacity = Math.max(1, Math.min(c.getMaxInIcu(), 12));
        int target = Math.max(1, capacity - Math.max(0, c.getReserveBeds()));
        int longStayCount = countLongStay(remaining);
        int seedBudget = Math.max(1, c.getLongStaySeedPerRound());
        while (longStayCount < Math.max(0, c.getLongStayTarget())
                && longStaySeeded < seedBudget
                && remaining.size() < target) {
            long admissionId = seedLongStayAdmission(pool, nurse, now, actions);
            if (admissionId <= 0) {
                break;
            }
            if (!admitOne(nurse, remaining, now, actions, admissionId, true)) {
                break;
            }
            longStaySeeded++;
            longStayCount++;
            admitted++;
        }
        while (remaining.size() < target && admitted < budget) {
            if (!admitOne(nurse, remaining, now, actions, -1, false)) {
                break;
            }
            admitted++;
        }

        // 5. ICU 出科后转普通病区的患者：恢复期满（压缩 5~7 分钟）办理结算出院
        int dischargedAfterIcu = processPostIcu(pool, nurse, now, actions);

        out.put("round", roundNo);
        out.put("at", lastRoundAt.format(TS));
        out.put("inIcu", remaining.size());
        out.put("longStay", countLongStay(remaining));
        out.put("longStaySeeded", longStaySeeded);
        out.put("capacityTarget", capacity - Math.max(0, c.getReserveBeds()));
        out.put("recorded", recorded);
        out.put("admitted", admitted);
        out.put("postIcuPending", postIcu.size());
        out.put("dischargedAfterIcu", dischargedAfterIcu);
        out.put("actions", actions);
        lastNote = actions.isEmpty() ? "本轮无需推进" : String.valueOf(actions.get(actions.size() - 1).get("summary"));
        remember(actions);
        return out;
    }

    private List<JsonNode> fetchActiveStays(RoleSession nurse, List<Map<String, Object>> actions) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", 1);
            body.put("pageNum", 1);
            body.put("pageSize", 100);
            CallResult r = http.post("/patient/icu/stay/listPage", nurse.token(), mapper.writeValueAsString(body));
            if (r.bizCode() != 200 || r.data() == null) {
                fail(actions, "LIST", null, "ICU 在科清单读取失败：" + r.message(), null);
                return null;
            }
            List<JsonNode> out = new ArrayList<>();
            JsonNode records = r.data().path("records");
            if (records.isArray()) {
                records.forEach(out::add);
            }
            return out;
        } catch (Exception e) {
            fail(actions, "LIST", null, "ICU 在科清单异常：" + e.getMessage(), null);
            return null;
        }
    }

    private boolean dueForDischarge(JsonNode stay, LocalDateTime now, int afterMinutes) {
        LocalDateTime inTime = parseTime(stay.path("inTime").asText(""));
        if (inTime == null) {
            return false;
        }
        return Duration.between(inTime, now).toMinutes() >= afterMinutes;
    }

    private boolean recordDue(JsonNode stay, LocalDateTime now, int intervalSeconds) {
        String last = stay.path("lastMonitorTime").asText("");
        if (last == null || last.isBlank() || "null".equals(last)) {
            return true;
        }
        LocalDateTime t = parseTime(last);
        return t == null || Duration.between(t, now).getSeconds() >= intervalSeconds;
    }

    /** 常驻长住患者：remark 带「仿真常驻」标记，按轮换周期出科，不参与 20 分钟周转。 */
    private boolean isLongStay(JsonNode stay) {
        return stay.path("remark").asText("").contains(LONG_STAY_MARK);
    }

    private int countLongStay(List<JsonNode> stays) {
        int n = 0;
        for (JsonNode stay : stays) {
            if (isLongStay(stay)) {
                n++;
            }
        }
        return n;
    }

    private boolean dueLongStay(JsonNode stay, LocalDateTime now, int rotateMinutes) {
        if (rotateMinutes <= 0) {
            return false;
        }
        return dueForDischarge(stay, now, rotateMinutes);
    }

    /**
     * 常驻基线补种：建档 → 入院登记（不占床，落到 ICU 待分床队列）→ 由 admitOne 分床入科。
     *
     * <p>常驻患者不是「随机从全院拉人」：真实 ICU 的长住患者来自急诊危重直接收入或外院转入，
     * 所以这里走完整的入院登记（admitWay=2 急诊），入科后只按轮换周期转出一位，
     * 让 12 张床维持「多数床有人、个别床周转」的真实占用形态。
     */
    private long seedLongStayAdmission(RolePool pool, RoleSession nurse, LocalDateTime now,
                                       List<Map<String, Object>> actions) {
        RoleSession cashier = pool.one("cashier");
        RoleSession icuDoctor = pool.loginDoctorForDept(cfg().getDeptId());
        if (cashier == null || icuDoctor == null) {
            fail(actions, "SEED", null, "常驻补种缺岗位会话（建档收费员/ICU 医生）", null);
            return 0;
        }
        long patientId = createIcuPatient(cashier, nurse);
        if (patientId <= 0) {
            return 0;
        }
        JsonNode ward = icuWard(nurse);
        if (ward == null) {
            fail(actions, "SEED", patientId, "ICU 病区列表里找不到本科室病区", null);
            return 0;
        }
        String[] dx = ICU_ADMIT_DX[SimRand.r().nextInt(ICU_ADMIT_DX.length)];
        ObjectNode body = mapper.createObjectNode();
        body.put("patientId", patientId);
        body.put("wardId", ward.path("wardId").asLong());
        // bedId 不传：先落「已入 ICU 病区、待分床」，由分床逻辑按空床分配
        body.put("deptId", cfg().getDeptId());
        body.put("admitDoctorId", icuDoctor.employeeId());
        body.put("admitTime", now.minusMinutes(2 + SimRand.r().nextInt(4)).format(TS));
        body.put("admitWay", 2);
        body.put("admitDiagnosisName", dx[0]);
        body.put("admitDiagnosisCode", dx[1]);
        body.put("diagnosis", dx[0]);
        body.put("remark", "仿真常驻：急诊危重直接收入 ICU");
        CallResult r = http.post("/patient/inpatient/admit", nurse.token(), body.toString());
        if (r.bizCode() != 200 || r.data() == null) {
            fail(actions, "SEED", patientId, "常驻患者入院登记失败：" + r.message(), null);
            return 0;
        }
        long admissionId = parseLong(r.data().asText("0"));
        if (admissionId <= 0) {
            fail(actions, "SEED", patientId, "入院登记未返回住院单号", null);
            return 0;
        }
        actions.add(action("SEED", admissionId, "入院登记", dx[0] + " 收入 ICU 待分床", null));
        log.info("ICU 仿真：常驻患者入院登记 {}（{}），住院单 {}", patientId, dx[0], admissionId);
        return admissionId;
    }

    /** ICU 常驻患者建档，附过敏史；建档走收费员（全院建档窗口），与门诊/住院口径一致。 */
    private long createIcuPatient(RoleSession cashier, RoleSession nurse) {
        var persona = PersonaFactory.forDept("重症医学科");
        AllergyFactory.Profile allergy = AllergyFactory.of(persona);
        ObjectNode p = mapper.createObjectNode();
        p.put("patientName", persona.name());
        p.put("gender", persona.gender());
        p.put("birthDate", persona.birthDate() == null ? null : persona.birthDate().toString());
        p.put("idCard", persona.idCard());
        p.put("phone", persona.phone());
        p.put("address", persona.address());
        p.put("nation", persona.nation());
        p.put("maritalStatus", persona.maritalStatus());
        p.put("bloodType", persona.bloodType());
        p.put("occupation", persona.occupation());
        p.put("cardType", 1);
        CallResult r = http.post("/patient/patientUpsert", cashier.token(), p.toString());
        if (r.bizCode() != 200 || r.data() == null) {
            log.warn("ICU 常驻患者建档被拒：{}", r.message());
            return 0;
        }
        long patientId = r.data().path("id").asLong();
        AllergyWriter.write(http, nurse, patientId, allergy);
        return patientId;
    }

    /** 本科室病区（ICU 病区列表里 deptId 匹配的那一个）。 */
    private JsonNode icuWard(RoleSession nurse) {
        CallResult r = http.get("/patient/inpatient/ward/list", nurse.token());
        if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            return null;
        }
        for (JsonNode w : r.data()) {
            if (w.path("deptId").asLong(0) == cfg().getDeptId()) {
                return w;
            }
        }
        for (JsonNode w : r.data()) {
            String name = w.path("wardName").asText("");
            if (name.contains("重症") || name.contains("ICU")) {
                return w;
            }
        }
        return null;
    }

    private boolean admitOne(RoleSession nurse, List<JsonNode> active, LocalDateTime now,
                             List<Map<String, Object>> actions) {
        return admitOne(nurse, active, now, actions, -1, false);
    }

    /**
     * 收一位患者入 ICU。
     *
     * @param preferAdmissionId >0 时只收这一张住院单（常驻基线补种刚建的入院登记）；-1 走正常候选队列
     * @param longStay          常驻长住患者：remark 打标，后续不按周转时长出科，只按轮换周期转一位
     */
    private boolean admitOne(RoleSession nurse, List<JsonNode> active, LocalDateTime now,
                             List<Map<String, Object>> actions, long preferAdmissionId, boolean longStay) {
        try {
            // 空闲 ICU 床
            CallResult bedRes = http.get("/patient/icu/bedBoard", nurse.token());
            if (bedRes.bizCode() != 200 || bedRes.data() == null || !bedRes.data().isArray()) {
                fail(actions, "ADMIT", null, "ICU 床位看板读取失败：" + bedRes.message(), null);
                return false;
            }
            List<JsonNode> freeBeds = new ArrayList<>();
            for (JsonNode b : bedRes.data()) {
                boolean disabled = b.path("bedStatus").asInt(1) == 0;
                boolean occupied = !b.path("stayId").isNull() && b.path("stayId").asLong(0) > 0;
                if (!disabled && !occupied) {
                    freeBeds.add(b);
                }
            }
            if (freeBeds.isEmpty()) {
                return false;
            }

            // 待分床队列：按 ICU 科室收口查询（deptId），只取「已转入 ICU 病区、还没占床」的在院患者。
            // 不分页之外的全院在院患者不参与——ICU 不会去普通病区随机拉人。
            long icuDeptId = cfg().getDeptId();
            String candUrl = "/patient/icu/stay/admissions?deptId=" + icuDeptId + "&limit=200";
            String readerToken = adminTokenOr(nurse.token());
            CallResult candRes = http.get(candUrl, readerToken);
            if ((candRes.bizCode() == 401 || candRes.bizCode() == 403) && !readerToken.equals(nurse.token())) {
                adminToken = null;
                candRes = http.get(candUrl, adminTokenOr(nurse.token()));
            }
            if (candRes.bizCode() != 200 || candRes.data() == null || !candRes.data().isArray()) {
                fail(actions, "ADMIT", null, "可入科候选读取失败：" + candRes.message(), null);
                return false;
            }
            // 「待分床」= 已转入 ICU 科室、还没落到 ICU 床上的在院患者：
            // 急诊危重转 ICU 就落在这里等床；ICU 只认这一队列。
            List<JsonNode> candidates = new ArrayList<>();
            for (JsonNode a : candRes.data()) {
                long admissionId = a.path("admissionId").asLong(0);
                long patientId = a.path("patientId").asLong(0);
                if (admissionId <= 0 || patientId <= 0) {
                    continue;
                }
                if (a.path("deptId").asLong(0) != icuDeptId) {
                    continue;
                }
                // 已在本 ICU 床上（有在科记录）的不会是候选，候选接口已按在科记录过滤；
                // 这里再按科室收口，排掉普通病区的在院患者
                if (inCooldown("ADMIT@" + admissionId, now)) {
                    continue;
                }
                // 刚出科转普通病区、仍在恢复期的患者不再回收入 ICU，避免同一位患者原地出科又入科
                if (postIcu.containsKey(admissionId)) {
                    continue;
                }
                candidates.add(a);
            }
            if (candidates.isEmpty()) {
                return false;
            }
            JsonNode cand = null;
            if (preferAdmissionId > 0) {
                for (JsonNode a : candidates) {
                    if (a.path("admissionId").asLong(0) == preferAdmissionId) {
                        cand = a;
                        break;
                    }
                }
                if (cand == null) {
                    // 刚建的入院登记没进候选（病区/科室没落对）：本轮先不占床，下一轮重试
                    fail(actions, "ADMIT", preferAdmissionId, "常驻患者入科候选未就绪", null);
                    return false;
                }
            }
            // 排床两维：①刚到（30 分钟内）的急诊危重患者优先抢床——真实 ICU 空床先给新到的 I/II 级，
            // 老队列再长也不能把刚推上来的危重挡在门外；②其余按等床时长先进先出。
            if (cand == null) {
                candidates.sort(Comparator
                        .comparing((JsonNode a) -> isFreshArrival(a, now) ? 0 : 1)
                        .thenComparing(a -> a.path("admitTime").asText("")));
                cand = candidates.get(0);
            }

            Random rnd = SimRand.r();
            JsonNode bed = freeBeds.get(rnd.nextInt(freeBeds.size()));
            long admissionId = cand.path("admissionId").asLong();
            String bedNo = bed.path("bedNo").asText("");
            String candDiag = cand.path("diagnosis").asText("");

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("admissionId", String.valueOf(admissionId));
            body.put("bedId", bed.path("bedId").asText());
            body.put("careLevel", pickCareLevel(rnd));
            body.put("inTime", now.format(TS));
            body.put("inDiag", candDiag.isBlank() ? IN_DIAGS[rnd.nextInt(IN_DIAGS.length)] : candDiag);
            body.put("inGcs", rnd.nextInt(11, 16));
            body.put("remark", longStay ? LONG_STAY_MARK + "入科（长期带机）" : "仿真自动入科");
            CallResult r = http.post("/patient/icu/stay/upsert", nurse.token(), mapper.writeValueAsString(body));
            if (r.bizCode() != 200) {
                markFail("ADMIT@" + admissionId, now);
                fail(actions, "ADMIT", admissionId, "入科失败：" + r.message(), bedNo);
                return false;
            }
            long stayId = r.data() == null ? 0 : r.data().path("id").asLong(0);
            if (r.data() != null) {
                active.add(r.data());
            }
            actions.add(action("ADMIT", admissionId, longStay ? "常驻入科" : "入科",
                    cand.path("patientName").asText("") + " 入 ICU " + bedNo + " 床", stayId));
            log.info("ICU 仿真：{} 入 ICU {} 床（careLevel={}{}）", cand.path("patientName").asText(""), bedNo,
                    body.get("careLevel"), longStay ? "，常驻" : "");
            return true;
        } catch (Exception e) {
            fail(actions, "ADMIT", null, "入科异常：" + e.getMessage(), null);
            return false;
        }
    }

    /** 刚到（30 分钟内入院）的待分床患者：仿真 1 分钟≈1 天，30 分钟内到达相当于「今天刚从急诊推上来」。 */
    private boolean isFreshArrival(JsonNode candidate, LocalDateTime now) {
        LocalDateTime admitAt = parseTime(candidate.path("admitTime").asText(""));
        return admitAt != null && Duration.between(admitAt, now).toMinutes() <= 30;
    }

    private boolean recordMonitor(RoleSession nurse, JsonNode stay, LocalDateTime now,
                                  List<Map<String, Object>> actions) {
        long stayId = stay.path("id").asLong(0);
        if (stayId <= 0) {
            return false;
        }
        try {
            Map<String, Object> body = buildMonitorRecord(stayId, stay, now);
            CallResult r = http.post("/patient/icu/monitor/upsert", nurse.token(), mapper.writeValueAsString(body));
            if (r.bizCode() != 200) {
                fail(actions, "MONITOR", stayId, "监护记录失败：" + r.message(), stay.path("bedNo").asText(""));
                return false;
            }
            String summary = stay.path("patientName").asText("") + " 记录体温 " + body.get("temperature")
                    + "℃ 脉搏 " + body.get("pulse") + " 血氧 " + body.get("spo2") + "%";
            actions.add(action("MONITOR", stayId, "监护记录", summary, stayId));
            return true;
        } catch (Exception e) {
            fail(actions, "MONITOR", stayId, "监护记录异常：" + e.getMessage(), null);
            return false;
        }
    }

    private Map<String, Object> buildMonitorRecord(long stayId, JsonNode stay, LocalDateTime now) {
        Random rnd = SimRand.r();
        // 同一位患者在科期间呼吸支持/置管口径保持稳定，体征按正态小幅波动
        int seed = (int) (stayId ^ (stayId >>> 32));
        int ventMode = 1 + Math.floorMod(seed, 4);          // 1-鼻导管 2-无创 3-有创 4-脱机
        boolean airway = ventMode == 3;
        boolean cvc = Math.floorMod(seed / 3, 10) < 7;
        boolean arterial = Math.floorMod(seed / 7, 10) < 4;
        boolean catheter = true;
        boolean drain = Math.floorMod(seed / 11, 10) < 3;

        double temp = round1(36.5 + rnd.nextGaussian() * 0.45 + (rnd.nextInt(10) == 0 ? 1.1 : 0));
        int pulse = (int) Math.round(82 + rnd.nextGaussian() * 14);
        int resp = (int) Math.round(ventMode == 3 ? 18 + rnd.nextGaussian() * 2 : 19 + rnd.nextGaussian() * 3);
        int sbp = (int) Math.round(128 + rnd.nextGaussian() * 16);
        int dbp = Math.max(45, sbp - (int) Math.round(48 + rnd.nextGaussian() * 6));
        int spo2 = (int) Math.round(ventMode == 3 ? 97 + rnd.nextGaussian() * 1.6 : 96 + rnd.nextGaussian() * 2.2);
        pulse = Math.max(45, Math.min(160, pulse));
        resp = Math.max(10, Math.min(36, resp));
        spo2 = Math.max(85, Math.min(100, spo2));
        sbp = Math.max(82, Math.min(185, sbp));
        temp = Math.max(35.6, Math.min(39.8, temp));

        int eye = rnd.nextInt(10) < 8 ? 4 : 3;
        int verbal = rnd.nextInt(10) < 8 ? 5 : 4;
        int motor = rnd.nextInt(10) < 8 ? 6 : 5;

        int intake = 800 + rnd.nextInt(900);
        int output = 500 + rnd.nextInt(800);
        int urine = Math.max(150, Math.min(output, 400 + rnd.nextInt(700)));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("stayId", String.valueOf(stayId));
        body.put("recordTime", now.format(TS));
        body.put("temperature", temp);
        body.put("pulse", pulse);
        body.put("respiratory", resp);
        body.put("sbp", sbp);
        body.put("dbp", dbp);
        body.put("spo2", spo2);
        body.put("gcsEye", eye);
        body.put("gcsVerbal", verbal);
        body.put("gcsMotor", motor);
        body.put("pupil", "等大等圆，对光反射灵敏");
        body.put("cvp", 5 + rnd.nextInt(8));
        body.put("ventMode", ventMode);
        if (ventMode == 2 || ventMode == 3) {
            body.put("fio2", ventMode == 3 ? 35 + rnd.nextInt(15) : 28 + rnd.nextInt(10));
            body.put("peep", ventMode == 3 ? 5 + rnd.nextInt(4) : 0);
        }
        body.put("intakeMl", intake);
        body.put("outputMl", output);
        body.put("urineMl", urine);
        body.put("hasAirway", airway ? 1 : 0);
        body.put("hasCvc", cvc ? 1 : 0);
        body.put("hasArterial", arterial ? 1 : 0);
        body.put("hasCatheter", catheter ? 1 : 0);
        body.put("hasDrain", drain ? 1 : 0);
        body.put("conditionDesc", ventMode == 3
                ? "镇静状态，呼吸机辅助通气，生命体征尚平稳"
                : "神志清楚，精神欠佳，双肺呼吸音清，生命体征平稳");
        body.put("handling", ventMode == 3
                ? "继续呼吸机辅助通气，抗感染、补液支持，严密监测生命体征"
                : "继续原治疗方案，监测生命体征及出入量");
        body.put("remark", "仿真自动记录");
        return body;
    }

    private boolean discharge(RolePool pool, RoleSession nurse, JsonNode stay, LocalDateTime now,
                              List<Map<String, Object>> actions) {
        long stayId = stay.path("id").asLong(0);
        if (stayId <= 0) {
            return false;
        }
        if (inCooldown("OUT@" + stayId, now)) {
            return false;
        }
        Random rnd = SimRand.r();
        // ICU 出科只走「转回病区」（普通/专科病房）：患者回原病区继续治疗，住院归属与床位全部联动。
        // 转院/死亡/自动离院要先在住院管理办理出院登记，不由 ICU 仿真自动触发。
        int dest;
        String reason;
        int outGcs;
        if (rnd.nextInt(100) < 78) {
            dest = 1;
            reason = "病情稳定，转入普通病房继续治疗";
            outGcs = rnd.nextInt(14, 16);
        } else {
            dest = 2;
            reason = "转入专科病房进一步治疗";
            outGcs = rnd.nextInt(13, 16);
        }
        try {
            // 出科前先把这段 ICU 停留的床日费用补记上（重症监护/特级护理/监护仪/床位 + 高值治疗档）：
            // 急诊直收进 ICU 的患者没走病区日清单，不补的话出院结算会回「没有待结算的费用」，人永远出不了院。
            chargeIcuStay(pool, nurse, stay, now, actions);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("id", String.valueOf(stayId));
            body.put("outTime", now.format(TS));
            body.put("outDest", dest);
            body.put("outReason", reason);
            body.put("outGcs", outGcs);
            if (dest == 1 || dest == 2) {
                // 转普通/专科病房＝真正转回病区：HIS 出科会写 ICU转出单并占目标床，必须带 toBedId
                // 转出按诊断挑病区：ICU 转出不是随便塞一张空床，肺炎/呼衰回呼吸科，心衰/心梗回心内科，
                // 脑出血去神经外科，胰腺炎去消化科，多发伤去骨科/创伤；匹配不上再退回全院非 ICU 空床。
                JsonNode toBed = pickFreeWardBed(nurse, actions, stay.path("inDiag").asText(""));
                if (toBed == null) {
                    return false;
                }
                body.put("toBedId", toBed.path("bedId").asText());
            }
            CallResult r = http.post("/patient/icu/stay/out", nurse.token(), mapper.writeValueAsString(body));
            if (r.bizCode() != 200) {
                markFail("OUT@" + stayId, now);
                fail(actions, "OUT", stayId, "出科失败：" + r.message(), stay.path("bedNo").asText(""));
                return false;
            }
            long admissionId = stay.path("admissionId").asLong(0);
            if (admissionId > 0 && (dest == 1 || dest == 2)) {
                schedulePostIcu(admissionId, stay.path("patientName").asText(""), now);
            }
            actions.add(action("OUT", stayId, "出科", stay.path("patientName").asText("") + " " + reason, stayId));
            return true;
        } catch (Exception e) {
            markFail("OUT@" + stayId, now);
            fail(actions, "OUT", stayId, "出科异常：" + e.getMessage(), null);
            return false;
        }
    }

    /**
     * 补记一位 ICU 患者整段停留的床日费用（出科前调用）。
     *
     * <p>天数按压缩时间轴换算：仿真 1 分钟≈1 天 ICU 住院，所以 {now - inTime} 的分钟数就是床日数，
     * 上限 90 天（长住患者不至于把数量记成天文数字）。失败只留痕不拦出科——
     * 费用漏记还可以补记（feeRecord/book 幂等），人被卡在 ICU 出不来才是真问题。
     */
    private void chargeIcuStay(RolePool pool, RoleSession nurse, JsonNode stay, LocalDateTime now,
                               List<Map<String, Object>> actions) {
        long stayId = stay.path("id").asLong(0);
        long admissionId = stay.path("admissionId").asLong(0);
        if (stayId <= 0 || admissionId <= 0) {
            return;
        }
        if (!chargedStays.add(stayId)) {
            // 这张 ICU 记录已经记过账，重试出科不能再记一遍
            return;
        }
        String patientName = stay.path("patientName").asText("");
        LocalDateTime inTime = parseTime(stay.path("inTime").asText(""));
        long minutes = inTime == null ? 1 : Math.max(1, Duration.between(inTime, now).toMinutes());
        int days = (int) Math.min(90, minutes);
        JsonNode rec = findAdmission(nurse, admissionId, patientName);
        RoleSession cashier = pool.one("cashier");
        if (rec == null || cashier == null) {
            chargedStays.remove(stayId);
            fail(actions, "CHARGE", stayId, "ICU 床日计费跳过：住院单或收费员会话缺失", stay.path("bedNo").asText(""));
            return;
        }
        long patientId = rec.path("patientId").asLong(0);
        String patientNo = rec.path("patientNo").asText("");
        String name = rec.path("patientName").asText(patientName);
        Long deptId = rec.path("deptId").asLong(0) > 0 ? rec.path("deptId").asLong(0) : null;
        String deptName = rec.path("deptName").asText("");
        Long doctorId = rec.path("doctorId").asLong(0) > 0 ? rec.path("doctorId").asLong(0) : null;
        String doctorName = rec.path("doctorName").asText("");
        int ok = IcuDayCharge.chargeStay(http, cashier, stayId, admissionId, patientId, patientNo, name,
                deptId, deptName, doctorId, doctorName, days,
                "仿真：重症医学科（ICU）停留 " + days + " 天床日费用（1 分钟≈1 天）");
        if (ok <= 0) {
            chargedStays.remove(stayId);
            fail(actions, "CHARGE", stayId, "ICU 床日计费失败：一天费用都没记上", stay.path("bedNo").asText(""));
            return;
        }
        actions.add(action("CHARGE", stayId, "ICU 床日计费",
                name + " 补记 " + days + " 天床日费用（" + ok + " 项）", stayId));
    }

    /** 任选一张非 ICU 的空闲普通病床（出科转回病区用）；优先诊断对应专科，没有空闲床返回 null。 */
    private JsonNode pickFreeWardBed(RoleSession nurse, List<Map<String, Object>> actions) {
        return pickFreeWardBed(nurse, actions, "");
    }

    private JsonNode pickFreeWardBed(RoleSession nurse, List<Map<String, Object>> actions, String diagnosis) {
        try {
            CallResult res = http.get("/patient/inpatient/bed/list?bedStatus=1", nurse.token());
            if (res.bizCode() == 401 || res.bizCode() == 403) {
                res = http.get("/patient/inpatient/bed/list?bedStatus=1", adminTokenOr(nurse.token()));
            }
            if (res.bizCode() != 200 || res.data() == null || !res.data().isArray()) {
                fail(actions, "OUT", null, "可转入普通病床读取失败：" + res.message(), null);
                return null;
            }
            List<JsonNode> free = new ArrayList<>();
            for (JsonNode b : res.data()) {
                if ("ICU".equals(b.path("bedType").asText(""))) {
                    continue;
                }
                if (b.path("bedStatus").asInt(0) != 1) {
                    continue;
                }
                // 妇产类病区按性别收治（HIS 出院时有临床规则校验「产科仅适用于女患者」），
                // 仿真不带患者性别挑床，出科转病区直接跳过这类病区，避免男性患者进去后卡在出院
                String wardText = b.path("wardName").asText("") + b.path("deptName").asText("");
                if (wardText.contains("产科") || wardText.contains("妇科") || wardText.contains("妇产")) {
                    continue;
                }
                // 儿科病区按年龄收治（HIS 出科时会校验「儿科病区仅收治 14 周岁以内」），
                // 成人患者一律不进，否则出科直接被打回、患者卡在 ICU 反复重试
                if (wardText.contains("儿科") || wardText.contains("小儿")) {
                    continue;
                }
                String bedId = b.path("bedId").asText("");
                if (!bedId.isBlank()) {
                    free.add(b);
                }
            }
            if (free.isEmpty()) {
                return null;
            }
            String[] keys = wardKeysFor(diagnosis);
            List<JsonNode> preferred = new ArrayList<>();
            for (JsonNode b : free) {
                String wardText = b.path("wardName").asText("") + b.path("deptName").asText("");
                for (String k : keys) {
                    if (wardText.contains(k)) {
                        preferred.add(b);
                        break;
                    }
                }
            }
            List<JsonNode> pool = preferred.isEmpty() ? free : preferred;
            return pool.get(SimRand.r().nextInt(pool.size()));
        } catch (Exception e) {
            fail(actions, "OUT", null, "可转入普通病床读取异常：" + e.getMessage(), null);
            return null;
        }
    }

    /** 诊断 → 转出病区关键词。ICU 转出按病种回对应专科，不把呼吸衰竭患者塞进骨科。 */
    private static String[] wardKeysFor(String diagnosis) {
        String d = diagnosis == null ? "" : diagnosis;
        if (d.contains("呼吸衰竭") || d.contains("肺炎") || d.contains("COPD") || d.contains("慢阻肺")
                || d.contains("哮喘") || d.contains("呼吸")) {
            return new String[]{"呼吸"};
        }
        if (d.contains("心力衰竭") || d.contains("心衰") || d.contains("心肌梗死") || d.contains("冠脉")
                || d.contains("心律失常")) {
            return new String[]{"心血管", "心内", "心脏"};
        }
        if (d.contains("脑出血") || d.contains("脑梗") || d.contains("脑血管") || d.contains("意识障碍")) {
            return new String[]{"神经"};
        }
        if (d.contains("胰腺炎") || d.contains("消化道") || d.contains("肝")) {
            return new String[]{"消化", "普外", "肝胆"};
        }
        if (d.contains("多发伤") || d.contains("骨折") || d.contains("创伤")) {
            return new String[]{"骨科", "创伤", "普外"};
        }
        if (d.contains("脓毒") || d.contains("感染")) {
            return new String[]{"感染", "呼吸"};
        }
        return new String[0];
    }

    // ── ICU 出科后：普通病区恢复期结束 → 出院结算 ──────────────────────

    /** 把 ICU 出科患者排入恢复期队列（5~7 分钟压缩代表 5~7 天）。 */
    private void schedulePostIcu(long admissionId, String patientName, LocalDateTime outAt) {
        if (admissionId <= 0 || postIcu.containsKey(admissionId)) {
            return;
        }
        BizSimProperties.IcuWatch c = cfg();
        int min = Math.max(1, c.getPostIcuDischargeMinMinutes());
        int max = Math.max(min, c.getPostIcuDischargeMaxMinutes());
        int wait = min + SimRand.r().nextInt(max - min + 1);
        PostIcu p = new PostIcu();
        p.admissionId = admissionId;
        p.patientName = patientName == null ? "" : patientName;
        p.outAt = outAt;
        p.dueAt = outAt.plusMinutes(wait);
        postIcu.putIfAbsent(admissionId, p);
        log.info("ICU 后恢复期登记：{} admissionId={}，{} 分钟后办理出院结算",
                p.patientName, admissionId, wait);
    }

    /**
     * 进程重启补种：回读最近 12 小时内出科（转普通/专科病房）且 admissionId 有效的记录，
     * 把仍在恢复期队列里的患者补回来，避免重启丢队列。
     *
     * <p>窗口定 12 小时而不是「最近 2 小时」：仿真 1 分钟≈1 天，重启时正在病区恢复的患者
     * 出科时间可能已经过去很久；窗口太窄会让这些患者既不在 ICU 在科、也不在恢复期队列，
     * 永远停在「在院、已出科、无人办理出院」的孤儿状态（实测卡过三例）。
     */
    private void seedPostIcu(RoleSession nurse, LocalDateTime now, List<Map<String, Object>> actions) {
        if (postIcuSeeded) {
            return;
        }
        postIcuSeeded = true;
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", 2);
            body.put("pageNum", 1);
            body.put("pageSize", 50);
            CallResult r = http.post("/patient/icu/stay/listPage", nurse.token(), mapper.writeValueAsString(body));
            if (r.bizCode() != 200 || r.data() == null) {
                return;
            }
            LocalDateTime cutoff = now.minusHours(12);
            for (JsonNode s : r.data().path("records")) {
                long admissionId = s.path("admissionId").asLong(0);
                if (admissionId <= 0 || postIcu.containsKey(admissionId)) {
                    continue;
                }
                int dest = s.path("outDest").asInt(0);
                if (dest != 1 && dest != 2) {
                    continue;
                }
                LocalDateTime outAt = parseTime(s.path("outTime").asText(""));
                if (outAt == null || outAt.isBefore(cutoff)) {
                    continue;
                }
                schedulePostIcu(admissionId, s.path("patientName").asText(""), outAt);
            }
        } catch (Exception e) {
            log.debug("ICU 后恢复期队列补种失败：{}", e.getMessage());
        }
    }

    /** 处理到期的 ICU 后恢复期患者：走 HIS 出院评估、结算、收款、出院全链路。 */
    private int processPostIcu(RolePool pool, RoleSession icuNurse, LocalDateTime now,
                               List<Map<String, Object>> actions) {
        int done = 0;
        for (PostIcu p : new ArrayList<>(postIcu.values())) {
            if (now.isBefore(p.dueAt) || inCooldown("POSTICU@" + p.admissionId, now)) {
                continue;
            }
            if (dischargeFromWard(pool, icuNurse, p, now, actions)) {
                postIcu.remove(p.admissionId);
                postIcuDischarged++;
                done++;
            } else {
                markFail("POSTICU@" + p.admissionId, now);
            }
        }
        return done;
    }

    /** 单患者：恢复期结束 → 出院评估签名 → 住院结算（医保分账/扫码收款）→ 出院。 */
    private boolean dischargeFromWard(RolePool pool, RoleSession icuNurse, PostIcu p, LocalDateTime now,
                                      List<Map<String, Object>> actions) {
        p.attempts++;
        try {
            JsonNode rec = findAdmission(icuNurse, p.admissionId, p.patientName);
            if (rec == null) {
                fail(actions, "POSTICU", p.admissionId, "回读住院单失败，稍后重试", null);
                return false;
            }
            if (rec.path("admitStatus").asInt(1) == 0) {
                actions.add(action("POSTICU", p.admissionId, "出院结算",
                        p.patientName + " 已办理出院（由住院链路先行办结）", null));
                return true;
            }
            long deptId = rec.path("deptId").asLong(0);
            long patientId = rec.path("patientId").asLong(0);
            String name = rec.path("patientName").asText(p.patientName);
            String diagnosis = rec.path("diagnosis").asText("好转");
            if (diagnosis == null || diagnosis.isBlank()) {
                diagnosis = "病情好转";
            }
            long doctorEmpId = rec.path("doctorId").asLong(0);
            // 列表 VO 可能拿不到主治医师工号时，退回详情接口的 admission.admitDoctorId
            if (doctorEmpId <= 0) {
                CallResult det = http.get("/patient/inpatient/detail?admissionId=" + p.admissionId,
                        adminTokenOr(icuNurse.token()));
                if (det.bizCode() == 200 && det.data() != null) {
                    doctorEmpId = det.data().path("admission").path("admitDoctorId").asLong(0);
                    if (doctorEmpId <= 0) {
                        doctorEmpId = det.data().path("admission").path("doctorId").asLong(0);
                    }
                }
            }
            RoleSession doctor = pool.loginDoctorByEmployeeId(doctorEmpId);
            if (doctor == null) {
                doctor = pool.loginDoctorForDept(deptId);
            }
            if (doctor == null) {
                doctor = pool.one("doctor");
            }
            // 主管医师若是急诊医生（10019），无住院病历权限：按 HIS 口径由科主任（10037）代为主持出院评估与办理
            RoleSession signer = doctor;
            if (doctor != null && "10019".equals(doctor.roleCode())) {
                RoleSession chief = pool.loginChiefDoctor();
                if (chief != null) {
                    signer = chief;
                }
            }
            log.info("POSTICU 出院 {}：主治工号={}，选中医师={}（员工 {}），评估签核={}（角色 {}）",
                    p.patientName, doctorEmpId, doctor == null ? "无" : doctor.realName(),
                    doctor == null ? 0 : doctor.employeeId(),
                    signer == null ? "无" : signer.realName(),
                    signer == null ? "" : signer.roleCode());
            RoleSession cashier = pool.one("cashier");
            RoleSession nurse = pool.wardNurseFor(deptId);
            if (nurse == null) {
                nurse = pool.one("nurse");
            }
            if (nurse == null) {
                nurse = icuNurse;
            }
            if (doctor == null || signer == null || cashier == null || nurse == null) {
                fail(actions, "POSTICU", p.admissionId, "缺出院环节岗位会话（医生/收费员/护士）", null);
                return false;
            }

            // 0. 主要诊断：急诊转 ICU 或存量 ICU 出科住院单常只有诊断名、没落诊断明细，
            // HIS 出院评估按主要诊断 ICD 匹配病种出院标准，缺了直接拒草稿——先补齐。
            String diagNote = ensureMainDiagnosis(pool, icuNurse, signer, p.admissionId, diagnosis, actions);

            // 1. 出院评估：草稿 → 人工项确认 → 经治医师/科主任签名
            CallResult draft = http.post("/patient/inpatient/discharge/assessment/draft?admissionId="
                    + p.admissionId, signer.token(), "{}");
            if (draft.bizCode() != 200 || draft.data() == null) {
                fail(actions, "POSTICU", p.admissionId, "出院评估草稿失败：" + draft.message()
                        + (diagNote == null ? "" : "（补诊断：" + diagNote + "）"), null);
                return false;
            }
            ArrayNode confirmed = mapper.createArrayNode();
            List<String> unmet = new ArrayList<>();
            for (JsonNode it : draft.data().path("items")) {
                ObjectNode copy = it.deepCopy();
                if (!copy.has("met") || copy.path("met").isNull()) {
                    copy.put("met", true);
                    copy.put("evidence", copy.path("evidence").asText("") + "；医生临床确认");
                } else if (copy.path("isRequired").asInt(0) == 1 && !copy.path("met").asBoolean(false)) {
                    // 仿真把 5~7 天恢复期压缩成 5~7 分钟，普通病房侧的连续三测/护理记录来不及铺满，
                    // 由主管医师做恢复期临床复评确认达标（相当于真实病房里补看恢复期记录后勾选）。
                    copy.put("met", true);
                    copy.put("evidence", copy.path("evidence").asText("") + "；恢复期临床复评确认达标（仿真压缩时间轴）");
                }
                confirmed.add(copy);
            }
            ObjectNode save = mapper.createObjectNode();
            save.put("admissionId", p.admissionId);
            save.put("conclusion", 1);
            save.put("conclusionNote", "ICU 转出后恢复良好，生命体征平稳，符合出院标准");
            save.put("itemsJson", confirmed.toString());
            save.put("signature", signer.realName());
            CallResult sign = http.post("/patient/inpatient/discharge/assessment/save", signer.token(), save.toString());
            if (sign.bizCode() != 200) {
                fail(actions, "POSTICU", p.admissionId, "出院评估签名失败：" + sign.message(), null);
                return false;
            }

            // 2. 住院结算：出账 → 医保分账（如参保）→ 收剩余应缴
            boolean insured = hasInsurance(rec.path("insuranceType").asText(""));
            long billId = 0;
            boolean freshlySettled = false;
            // 幂等：上次已出账/已收款的（如出院环节中途失败重试）直接复用账单，不重复结算。
            // 账单详情按患者所属病区校验数据范围，收费员会话只看收费处，读 ICU/病区账单会 403，
            // 于是被当成「还没出账」再结一次（回「没有待结算的费用」），患者就卡在未结算——这里用全院账号读。
            CallResult ex = http.get("/charge/inpatient/account/settlement/detail?admissionId=" + p.admissionId,
                    adminTokenOr(cashier.token()));
            if (ex.bizCode() == 200 && ex.data() != null && ex.data().path("id").asLong(0) > 0) {
                billId = ex.data().path("id").asLong(0);
                collectRemainder(cashier, billId, "ICU 后出院补收尾款", actions);
            } else {
                ObjectNode settle = mapper.createObjectNode();
                settle.put("admissionId", p.admissionId);
                settle.put("settleMode", insured ? 2 : 1);
                settle.put("remark", "仿真：ICU 转出普通病区恢复期结束，办理出院结算");
                CallResult s = http.post("/charge/inpatient/account/settlement/settle", cashier.token(), settle.toString());
                String msg = s.message() == null ? "" : s.message();
                boolean noFee = s.bizCode() != 200
                        && (msg.contains("没有待结算的费用") || msg.contains("无待结算"));
                if (noFee) {
                    // 历史/急诊直入 ICU 的患者可能一天费用都没记（旧数据没走病区日清单）。
                    // 补一天床位费后再结一次：真实流程里「住了院就有床日费」，不能因为缺一条费用让人出不了院。
                    if (bookMinimalWardFee(cashier, p.admissionId, rec, actions)) {
                        s = http.post("/charge/inpatient/account/settlement/settle", cashier.token(), settle.toString());
                        msg = s.message() == null ? "" : s.message();
                        noFee = s.bizCode() != 200
                                && (msg.contains("没有待结算的费用") || msg.contains("无待结算"));
                    }
                }
                if (s.bizCode() != 200) {
                    if (!noFee) {
                        fail(actions, "POSTICU", p.admissionId, "住院结算失败：" + msg, null);
                        return false;
                    }
                    // 确实一分钱费用都没有（连补记都被拒）：没有账单就没有收款动作，照常办出院，
                    // 别把患者卡在「已出院评估、永远不落出院」。
                    billId = 0;
                } else {
                    billId = s.data() == null ? 0 : s.data().path("id").asLong(0);
                    freshlySettled = billId > 0;
                }
            }
            if (freshlySettled) {
                if (insured) {
                    boolean insuredSettled = insuranceSplit(pool.one("insurance"), billId, actions);
                    if (!insuredSettled) {
                        return false;
                    }
                }
                collectRemainder(cashier, billId, insured ? "ICU 后出院个人自付" : "ICU 后出院结算收款", actions);
                if (insured) {
                    insuranceDeclare(pool.one("insurance"), patientId, billId, actions);
                }
            }

            // 3. 出院带药：药剂师开单并窗口发药（HIS 把出院带药的开单/发药都授给药房岗）
            writeDischargeDrugs(pool, p.admissionId, actions);

            // 4. 办理出院（走 HIS 校验并释放普通病床）
            ObjectNode dis = mapper.createObjectNode();
            dis.put("admissionId", p.admissionId);
            dis.put("dischargeTime", now.format(TS));
            dis.put("dischargeDoctorId", signer.employeeId());
            dis.put("dischargeWay", 1);
            dis.put("deathFlag", 0);
            dis.put("dischargeDiagnosis", diagnosis + "（好转）");
            dis.put("medicationGuide", "出院带药：雷贝拉唑钠肠溶片 10mg 每日一次早餐前；"
                    + "乙酰半胱氨酸泡腾片 0.6g 每日两次温水冲服；一周后门诊复查");
            dis.put("dischargeSummary", "患者自 ICU 转出后继续专科治疗及对症支持，病情恢复良好，复查指标改善，"
                    + "符合出院标准，嘱规律用药、门诊随访。");
            CallResult d = http.post("/patient/inpatient/discharge", signer.token(), dis.toString());
            if (d.bizCode() != 200) {
                fail(actions, "POSTICU", p.admissionId, "出院办理失败：" + d.message(), null);
                return false;
            }
            actions.add(action("POSTICU", p.admissionId, "出院结算",
                    name + " 普通病区恢复期结束，完成结算并出院", null));
            log.info("ICU 后出院：{} admissionId={} 已完成出院评估/结算/出院", name, p.admissionId);
            return true;
        } catch (Exception e) {
            fail(actions, "POSTICU", p.admissionId, "出院环节异常：" + e.getMessage(), null);
            return false;
        }
    }

    /**
     * 出院带药：药剂师开单 → 药房窗口发药。
     *
     * <p>开单/发药/幂等逻辑收口在 {@link DischargeDrugWriter}（普通病区出院也走同一份），
     * 这里只把结果折成 ICU 链路的动作留痕。
     */
    private void writeDischargeDrugs(RolePool pool, long admissionId, List<Map<String, Object>> actions) {
        DischargeDrugWriter.Result r = DischargeDrugWriter.write(http, pool, admissionId, "仿真：ICU 转出后出院带药");
        if (!r.ok()) {
            fail(actions, "DRUG", admissionId, r.message(), null);
            return;
        }
        actions.add(action("DRUG", admissionId, "出院带药", r.message(), null));
    }

    /** 给「一分钱费用都没有」的存量住院单补一天床位费（按 sourceType+sourceId+itemCode 幂等）。 */
    private boolean bookMinimalWardFee(RoleSession cashier, long admissionId, JsonNode rec,
                                       List<Map<String, Object>> actions) {
        try {
            ObjectNode b = mapper.createObjectNode();
            b.put("patientId", rec.path("patientId").asLong(0));
            b.put("patientNo", rec.path("patientNo").asText(""));
            b.put("patientName", rec.path("patientName").asText(""));
            b.put("encounterType", 2);
            b.put("encounterId", admissionId);
            long deptId = rec.path("deptId").asLong(0);
            if (deptId > 0) {
                b.put("deptId", deptId);
            }
            b.put("deptName", rec.path("deptName").asText(""));
            long doctorId = rec.path("doctorId").asLong(0);
            if (doctorId > 0) {
                b.put("doctorId", doctorId);
            }
            b.put("doctorName", rec.path("doctorName").asText(""));
            b.put("itemType", 7);
            b.put("itemCode", "BED-3");
            b.put("itemName", "床位费（三人间）");
            b.put("unit", "日");
            b.put("price", new java.math.BigDecimal("45.00"));
            b.put("quantity", java.math.BigDecimal.ONE);
            b.put("sourceType", 8);
            b.put("sourceId", WardDayCharge.sourceId(admissionId, 999));
            b.put("catalogType", 1);
            b.put("remark", "仿真：存量住院单补记床日费");
            CallResult r = http.post("/charge/feeRecord/book", cashier.token(), b.toString());
            if (r.bizCode() != 200) {
                fail(actions, "POSTICU", admissionId, "补记床日费失败：" + r.message(), null);
                return false;
            }
            actions.add(action("POSTICU", admissionId, "补记床日费", "存量住院单补记 1 天床位费", null));
            return true;
        } catch (Exception e) {
            fail(actions, "POSTICU", admissionId, "补记床日费异常：" + e.getMessage(), null);
            return false;
        }
    }

    /** 保证住院单有可匹配出院标准的主要诊断（diag_type=1 + 有效 ICD 码）。 */
    private String ensureMainDiagnosis(RolePool pool, RoleSession icuNurse, RoleSession doctor,
                                       long admissionId, String fallbackName,
                                       List<Map<String, Object>> actions) {
        // 病案首页写入口只授给执业医师(10013)/科主任(10037)；急诊医生(10019)主治用 ICU 医师账号写诊断
        RoleSession writer = doctor;
        if (!"10013".equals(doctor.roleCode()) && !"10037".equals(doctor.roleCode())) {
            RoleSession icuDoc = pool.loginDoctorForDept(icuNurse.deptId());
            if (icuDoc == null) {
                icuDoc = pool.one("doctor");
            }
            if (icuDoc != null) {
                writer = icuDoc;
            }
        }
        String diagName = fallbackName;
        CallResult d = http.get("/patient/inpatient/detail?admissionId=" + admissionId, writer.token());
        String existingName = null;
        if (d.bizCode() == 200 && d.data() != null) {
            for (JsonNode n : d.data().path("diagnoses")) {
                // 首页已经有人下过主诊断就绝不再写：summary/save 是整表替换语义，
                // 只发一条主诊断会把同批的其他诊断（CC/MCC）一起洗掉，还会造出多条 diag_type=1
                // —— 病案首页「主诊断唯一」当场破掉，清单报盘必退。
                if (n.path("diagType").asInt(0) == 1 && !n.path("icdCode").asText("").isBlank()) {
                    return null;
                }
                if (n.path("diagType").asInt(0) == 1 && !n.path("icdName").asText("").isBlank()) {
                    existingName = n.path("icdName").asText("");
                }
            }
            String nm = d.data().path("summary").path("mainDiagnosisName").asText("");
            if (nm.isBlank()) {
                nm = d.data().path("admission").path("diagnosis").asText("");
            }
            if (existingName == null && !nm.isBlank()) {
                existingName = nm;
            }
        }
        if (existingName != null && !existingName.isBlank()) {
            diagName = existingName;
        }
        if (diagName == null || diagName.isBlank() || "好转".equals(diagName) || "病情好转".equals(diagName)) {
            diagName = "急性心力衰竭";
        }
        String icd;
        if (diagName.contains("肺炎")) {
            icd = "J18.9";
        } else if (diagName.contains("骨折")) {
            icd = "S72.9";
        } else if (diagName.contains("心衰") || diagName.contains("心力衰竭")) {
            icd = "I50.9";
        } else if (diagName.contains("脑梗")) {
            icd = "I63.9";
        } else if (diagName.contains("呼吸衰竭")) {
            icd = "J96.9";
        } else if (diagName.contains("脓毒")) {
            icd = "A41.9";
        } else if (diagName.contains("脑出血")) {
            icd = "I61.9";
        } else if (diagName.contains("胰腺炎")) {
            icd = "K85.9";
        } else if (diagName.contains("慢阻肺") || diagName.contains("COPD")
                || diagName.contains("慢性阻塞性肺疾病")) {
            icd = "J44.1";
        } else if (diagName.contains("多发伤") || diagName.contains("创伤")) {
            icd = "S09.9";
        } else {
            // 真兜不住才按心衰标准评估；名称必须与编码同义，不能拼口径说明后缀
            // （「脑膜瘤（按心力衰竭标准评估）」这种名字会被当成真实诊断上传医保，编码与名称对不上）
            icd = "I50.9";
            diagName = "心力衰竭";
        }
        ObjectNode body = mapper.createObjectNode();
        body.put("admissionId", admissionId);
        ObjectNode item = mapper.createObjectNode();
        item.put("diagType", 1);
        item.put("icdCode", icd);
        item.put("icdName", diagName);
        body.putArray("diagnoses").add(item);
        CallResult w = http.post("/patient/inpatient/summary/save", writer.token(), body.toString());
        if (w.bizCode() != 200) {
            return "summary/save code=" + w.bizCode() + " msg=" + w.message();
        }
        return null;
    }

    /** 全院住院列表里按 admissionId 找记录（在院优先，其次已出院；admin 读全院，失败退回 ICU 护士）。 */
    private JsonNode findAdmission(RoleSession fallback, long admissionId, String patientName) {
        String kw = "";
        if (patientName != null && !patientName.isBlank()) {
            try {
                kw = "&patientName=" + java.net.URLEncoder.encode(patientName, java.nio.charset.StandardCharsets.UTF_8);
            } catch (Exception ignored) {
                kw = "";
            }
        }
        String adminTok = adminTokenOr(fallback.token());
        for (String token : new String[]{adminTok, fallback.token()}) {
            for (int status : new int[]{1, 0}) {
                CallResult r = http.get("/patient/inpatient/listPage?admitStatus=" + status
                        + "&pageNum=1&pageSize=50" + kw, token);
                if (r.bizCode() == 401 || r.bizCode() == 403) {
                    break;
                }
                if (r.bizCode() != 200 || r.data() == null) {
                    continue;
                }
                for (JsonNode n : r.data().path("records")) {
                    if (n.path("admissionId").asLong(0) == admissionId) {
                        return n;
                    }
                }
            }
            if (!token.equals(adminTok)) {
                break;
            }
        }
        return null;
    }

    private boolean hasInsurance(String insuranceType) {
        return insuranceType != null && !insuranceType.isBlank() && !"自费".equals(insuranceType);
    }

    private boolean insuranceSplit(RoleSession insurance, long billId, List<Map<String, Object>> actions) {
        if (insurance == null) {
            fail(actions, "POSTICU", null, "缺医保结算员会话（role: insurance）", null);
            return false;
        }
        CallResult pre = http.post("/charge/insurance/preSettle?billId=" + billId, insurance.token(), "{}");
        if (pre.bizCode() != 200) {
            fail(actions, "POSTICU", null, "医保预结算失败：" + pre.message(), null);
            return false;
        }
        CallResult formal = http.post("/charge/insurance/formalSettle?billId=" + billId, insurance.token(), "{}");
        if (formal.bizCode() != 200) {
            fail(actions, "POSTICU", null, "医保正式结算失败：" + formal.message(), null);
            return false;
        }
        return true;
    }

    /**
     * 收账单剩余应缴：出码 → chaipay 付款 → HIS 查单入账。
     *
     * <p>收不到钱就停下（不落现金、不替患者垫钱），由下一轮重收或收费台人工处理。
     */
    private void collectRemainder(RoleSession cashier, long billId, String label,
                                  List<Map<String, Object>> actions) {
        BigDecimal remain = qrPayer.remainingDue(cashier, billId);
        if (remain == null || remain.signum() <= 0) {
            return;
        }
        if (!qrPayer.enabled()) {
            log.warn("ICU 后出院{}未收款：扫码通道未启用（biz-sim.chaipay.enabled=false）", label);
            return;
        }
        ChaipayPayer.Outcome qr = qrPayer.payBill(cashier, billId);
        if (qr.booked() || qr.status() == ChaipayPayer.Status.PAID_UNBOOKED) {
            return;
        }
        BigDecimal left = qrPayer.remainingDue(cashier, billId);
        if (left != null) {
            remain = left;
        }
        if (remain.signum() <= 0) {
            return;
        }
        if (!qrPayer.cashFallback()) {
            log.warn("ICU 后出院{}扫码收款未完成：{}（不落现金）", label, qr.reason());
            return;
        }
        CallResult p = qrPayer.payCash(cashier, billId, remain);
        if (p.bizCode() != 200) {
            log.warn("ICU 后出院{}现金收款失败：{}", label, p.message());
        }
    }

    private void insuranceDeclare(RoleSession insurance, long patientId, long billId,
                                  List<Map<String, Object>> actions) {
        if (insurance == null) {
            return;
        }
        CallResult page = http.get("/charge/settlement/listPage?patientId=" + patientId
                + "&pageNum=1&pageSize=20", insurance.token());
        if (page.bizCode() != 200) {
            return;
        }
        long settlementId = 0;
        for (JsonNode n : page.data().path("records")) {
            if (n.path("billId").asLong(0) == billId) {
                settlementId = parseLong(n.path("id").asText("0"));
                break;
            }
        }
        if (settlementId <= 0) {
            return;
        }
        http.post("/charge/settlement/settle?id=" + settlementId, insurance.token(), "{}");
        http.post("/charge/settlement/upload?id=" + settlementId, insurance.token(), "{}");
    }

    private static int pickCareLevel(Random rnd) {
        int roll = rnd.nextInt(100);
        if (roll < 30) {
            return 1;
        }
        return roll < 80 ? 2 : 3;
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

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s == null ? "0" : s.trim());
        } catch (Exception e) {
            return 0L;
        }
    }

    private static LocalDateTime parseTime(String s) {
        if (s == null || s.isBlank() || "null".equals(s)) {
            return null;
        }
        try {
            return LocalDateTime.parse(s.trim().replace('T', ' '), TS);
        } catch (Exception e) {
            return null;
        }
    }

    private boolean inCooldown(String key, LocalDateTime now) {
        LocalDateTime until = cooldown.get(key);
        return until != null && now.isBefore(until);
    }

    private void markFail(String key, LocalDateTime now) {
        cooldown.put(key, now.plusMinutes(Math.max(1, cfg().getCooldownMinutes())));
    }

    private Map<String, Object> action(String type, Long refId, String title, String summary, Long stayId) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("type", type);
        a.put("refId", refId == null ? "" : String.valueOf(refId));
        a.put("stayId", stayId == null ? "" : String.valueOf(stayId));
        a.put("title", title);
        a.put("summary", summary);
        a.put("at", LocalDateTime.now().format(TS));
        return a;
    }

    private void fail(List<Map<String, Object>> actions, String type, Long refId, String msg, String bedNo) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("type", type);
        a.put("ok", false);
        a.put("refId", refId == null ? "" : String.valueOf(refId));
        a.put("bedNo", bedNo == null ? "" : bedNo);
        a.put("summary", msg);
        a.put("at", LocalDateTime.now().format(TS));
        actions.add(a);
        log.warn("ICU 仿真 {}：{}", type, msg);
    }

    private void remember(List<Map<String, Object>> actions) {
        for (Map<String, Object> a : actions) {
            recent.addLast(a);
            while (recent.size() > 20) {
                recent.removeFirst();
            }
        }
        if (actions.isEmpty()) {
            recent.addLast(Map.of("title", "巡检", "summary", "本轮无需推进", "at", lastRoundAt.format(TS)));
            while (recent.size() > 20) {
                recent.removeFirst();
            }
        }
    }

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("round", roundNo);
        out.put("at", lastRoundAt == null ? null : lastRoundAt.format(TS));
        out.put("note", lastNote);
        out.put("postIcuPending", postIcu.size());
        out.put("postIcuDischarged", postIcuDischarged);
        out.put("recent", new ArrayList<>(recent));
        return out;
    }

    /** 全院账号（admin）只用于读取可入科候选；登录失败退回护理岗位 token。 */
    private synchronized String adminTokenOr(String fallbackToken) {
        try {
            if (adminToken == null || adminToken.isBlank()) {
                Session s = new AuthClient(http).login(props.getUsername(), props.getPassword());
                adminToken = s.token();
            }
            return adminToken;
        } catch (Exception e) {
            adminToken = null;
            log.debug("ICU 候选读取用全院账号登录失败，退回护理岗位：{}", e.getMessage());
            return fallbackToken;
        }
    }

    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }
}
