package com.cs.simlab.web;

import com.cs.simlab.common.util.SimRand;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.AllergyWriter;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.biz.persona.AllergyFactory;
import com.cs.simlab.biz.persona.PersonaFactory;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 手术科室住院造数：给手术室仿真准备「今天真能上台的人」。
 *
 * <p>为什么需要它：手术室排台只认「外科在院患者」，而仿真每天新收的外科住院患者也就几十个，
 * 一间手术室排两三台就把名单用光——屏上上午十一点就写着「今日待开始台次已排完」，看着像手术室停摆。
 * 真实的三甲是反过来：择期患者提前一两天收住院、做完术前检查，第二天上台，手术室从早排到晚。
 *
 * <p>所以这里按真实的择期节奏造人：门诊建档 → 收入本科室病区占床 → 入院时间写在昨天（不是此刻），
 * 主诉诊断按科室给（骨科是股骨颈骨折，不是肺炎）。入院时间往前放是关键，排台侧有一条
 * 「入院不足 2 小时不排」的硬规则，写此刻就等于造完还是排不上。
 *
 * <p>权限口径不绕过：建档走收费员（门诊建档窗口），入院登记走本科室护士/护士长
 * （{@code ipd:inpatient:edit} 是护士站的权限码，系统管理员只读、不代做业务），
 * 入院诊断里的经治医师用该科室团队的主刀。写库都经 HIS 接口，床位占用、病区统计跟着一起动。
 */
public class SurgicalWardSeeder {

    private static final Logger log = LoggerFactory.getLogger(SurgicalWardSeeder.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 空床状态：sys_bed.bed_status = 1 为空床。 */
    private static final int BED_FREE = 1;

    /**
     * 科室 → 入院诊断（名称, ICD-10 码）。
     *
     * <p>只给入院诊断，不给术式：术式由排台侧按科室术式目录挑，两边各管一段，改术式不用改这里。
     * 诊断按各科最常见的择期病种写，混进别的科一眼就能看出来（骨科挂「社区获得性肺炎」就没法看了）。
     */
    private static final Map<String, String[]> DIAGNOSIS = Map.ofEntries(
            Map.entry("普通外科", new String[]{"胆囊结石伴慢性胆囊炎", "K80.101"}),
            Map.entry("骨科", new String[]{"股骨颈骨折", "S72.001"}),
            Map.entry("肝胆外科", new String[]{"胆总管结石伴胆管炎", "K80.501"}),
            Map.entry("泌尿外科", new String[]{"前列腺增生", "N40.000"}),
            Map.entry("甲乳外科", new String[]{"甲状腺结节", "E04.101"}),
            Map.entry("心胸外科", new String[]{"自发性气胸", "J93.001"}),
            Map.entry("肛肠外科", new String[]{"混合痔", "K64.301"}),
            Map.entry("神经外科", new String[]{"慢性硬膜下血肿", "I62.001"}),
            Map.entry("烧伤整形外科", new String[]{"瘢痕挛缩", "L90.501"}),
            Map.entry("血管外科", new String[]{"下肢动脉硬化闭塞症", "I70.203"}),
            Map.entry("肿瘤外科", new String[]{"结肠恶性肿瘤", "C18.900"}),
            Map.entry("小儿外科", new String[]{"小儿腹股沟斜疝", "K40.901"}));

    /** 甲乳外科的女性乳腺病种：乳腺术式的适应证要对得上（诊断含「乳腺」），男性不入这条。 */
    private static final String[] DIAGNOSIS_BREAST = {"乳房良性肿瘤", "D24.x00"};

    private final JsonHttp http;

    /** 当天已造人数与日期：一天造多少人要有上限，不然重启几次就把病区塞满。 */
    private volatile LocalDate seededDate;
    private volatile int seededToday;

    public SurgicalWardSeeder(JsonHttp http) {
        this.http = http;
    }

    /**
     * 给缺人的科室补造择期住院患者。
     *
     * @param teams  手术团队（每个团队带科室 id/名称/主刀）
     * @param pool   岗位池（取收费员建档、本科室护理岗办入院）
     * @param want   本次最多造几个人
     * @param notes  把造数结果写回排台日志，屏上/接口里能看出台次是补出来的
     * @return 真正建成的住院人数
     */
    public int seed(List<BizSimProperties.Operation.Team> teams, RolePool pool, int want, List<String> notes) {
        if (want <= 0 || teams.isEmpty()) {
            return 0;
        }
        LocalDate today = LocalDate.now();
        if (!today.equals(seededDate)) {
            seededDate = today;
            seededToday = 0;
        }
        int cap = Math.max(0, 120 - seededToday);      // 一天最多 120 人：20 间手术室一天的择期量级
        if (cap == 0) {
            return 0;
        }
        RoleSession cashier = pool.one("cashier");
        if (cashier == null) {
            notes.add("补造住院患者失败：岗位池里没有收费员账号");
            return 0;
        }

        // 科室去重：一个科室有两位主刀（两个团队），补人只补一次
        Map<Long, BizSimProperties.Operation.Team> byDept = new HashMap<>();
        for (BizSimProperties.Operation.Team t : teams) {
            if (t.getDeptId() != null) {
                byDept.putIfAbsent(t.getDeptId(), t);
            }
        }

        int made = 0;
        for (Map.Entry<Long, BizSimProperties.Operation.Team> e : byDept.entrySet()) {
            if (made >= Math.min(want, cap)) {
                break;
            }
            try {
                int n = seedOneDept(e.getValue(), cashier, pool);
                made += n;
            } catch (Exception ex) {
                notes.add("补造住院患者失败（" + e.getValue().getDeptName() + "）：" + ex.getMessage());
                log.warn("补造住院患者失败（dept={}）：{}", e.getValue().getDeptName(), ex.getMessage());
            }
        }
        if (made > 0) {
            seededToday += made;
            notes.add("外科在院名单用光，已补收 " + made + " 位择期住院患者（入院时间记在昨天，见术前检查已做完）");
        }
        return made;
    }

    /** 一个科室补 2 位：够排一台下一班，又不至于一次把病区塞满。 */
    private int seedOneDept(BizSimProperties.Operation.Team team, RoleSession cashier, RolePool pool) {
        long deptId = team.getDeptId();
        String deptName = team.getDeptName() == null ? "" : team.getDeptName();

        // 入院登记由本科室护士/护士长办理：护理岗是本科室数据范围，办到别科病区会被 HIS 判越权
        RoleSession nurse = pool.wardNurseFor(deptId);
        if (nurse == null) {
            log.warn("科室 {}（{}）没有本科室护士/护士长账号，补造住院患者跳过", deptName, deptId);
            return 0;
        }

        JsonNode ward = pickWard(nurse, deptId);
        if (ward == null) {
            return 0;
        }
        long wardId = ward.path("wardId").asLong();
        String wardName = ward.path("wardName").asText("");
        int free = ward.path("freeBeds").asInt(0);

        List<JsonNode> beds = freeBeds(nurse, wardId);
        if (beds.isEmpty()) {
            return 0;
        }

        int made = 0;
        int quota = Math.min(2, Math.min(free, beds.size()));
        for (int i = 0; i < quota; i++) {
            long bedId = beds.get(i).path("bedId").asLong();
            String bedNo = beds.get(i).path("bedNo").asText("");
            var persona = PersonaFactory.forDept(deptName);
            long patientId = createPatient(cashier, persona, nurse);
            if (patientId <= 0) {
                continue;
            }
            // 诊断按人取：甲乳外科女性才可能收乳腺病种，男性只有甲状腺病种（见 diagnosisFor）
            String[] dx = diagnosisFor(deptName, persona.gender());
            // 入院时间写昨天：择期患者是提前收进来的，体检化验访视都在这之前做完
            LocalDateTime admitAt = LocalDateTime.now()
                    .minusHours(22 + (long) (SimRand.r().nextDouble() * 26))
                    .withSecond(0).withNano(0);
            if (admit(nurse, patientId, wardId, bedId, deptId, team.getSurgeonId(), admitAt, dx)) {
                made++;
                log.info("补收择期住院：{} {}床 {}（{}，经办 {}）",
                        wardName, bedNo, dx[0], team.getSurgeonId(), nurse.realName());
            }
        }
        return made;
    }

    /** 本科室有空床的病区；优先一病区（编号小的），几栋楼轮着用反而不像一个病区。 */
    private JsonNode pickWard(RoleSession nurse, long deptId) {
        CallResult r = http.get("/patient/inpatient/ward/list", nurse.token());
        if (r.bizCode() != 200 || !r.data().isArray()) {
            throw new IllegalStateException("取病区列表失败：" + r.message());
        }
        JsonNode best = null;
        for (JsonNode w : r.data()) {
            if (w.path("deptId").asLong() != deptId || w.path("freeBeds").asInt(0) <= 0) {
                continue;
            }
            if (best == null || w.path("wardId").asLong() < best.path("wardId").asLong()) {
                best = w;
            }
        }
        return best;
    }

    private List<JsonNode> freeBeds(RoleSession nurse, long wardId) {
        CallResult r = http.get("/patient/inpatient/bed/list?wardId=" + wardId + "&bedStatus=" + BED_FREE,
                nurse.token());
        List<JsonNode> out = new ArrayList<>();
        if (r.bizCode() != 200 || !r.data().isArray()) {
            return out;
        }
        r.data().forEach(out::add);
        return out;
    }

    /** 门诊建档：患者档案是全院的，建档走收费员（门诊建档窗口就是它在做）。 */
    private long createPatient(RoleSession cashier, com.cs.simlab.biz.persona.Persona persona, RoleSession nurse) {
        AllergyFactory.Profile allergy = AllergyFactory.of(persona);
        ObjectNode p = http.mapper().createObjectNode();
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
        if (r.bizCode() != 200) {
            log.warn("患者建档被拒：{}", r.message());
            return 0;
        }
        long patientId = r.data().path("id").asLong();
        AllergyWriter.write(http, nurse, patientId, allergy);
        return patientId;
    }

    /** 入院登记：分床占床、写入院诊断，时间用昨天。经办人是本科室护士/护士长（护士站办入出院）。 */
    private boolean admit(RoleSession nurse, long patientId, long wardId, long bedId, long deptId,
                          Long doctorId, LocalDateTime admitAt, String[] dx) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("patientId", patientId);
        body.put("wardId", wardId);
        body.put("bedId", bedId);
        body.put("deptId", deptId);
        body.put("admitDoctorId", doctorId == null ? 0L : doctorId);
        body.put("admitTime", admitAt.format(TS));
        body.put("admitWay", 1);
        body.put("admitDiagnosisName", dx[0]);
        body.put("admitDiagnosisCode", dx[1]);
        body.put("diagnosis", dx[0]);
        CallResult r = http.post("/patient/inpatient/admit", nurse.token(), body.toString());
        if (r.bizCode() != 200) {
            log.warn("入院登记被拒：{}", r.message());
            return false;
        }
        return true;
    }

    /**
     * 甲乳外科的诊断按性别分：女性才收乳腺病种，男性只收甲状腺病种。
     *
     * <p>原来甲乳科固定给「甲状腺结节」一条，排台侧又按科室目录轮转乳腺术式，两边各造各的，
     * 于是出现「男患者 · 甲状腺结节诊断 · 乳腺部分切除术」——诊断不支持术式，性别也不对。
     * 乳腺病种给到女性后，乳腺术式的适应证（诊断含「乳腺」）才有对应的诊断可对上。
     */
    private static String[] diagnosisFor(String deptName, int gender) {
        if (deptName.contains("甲乳") && gender == 2 && SimRand.r().nextInt(100) < 55) {
            return DIAGNOSIS_BREAST;
        }
        return diagnosisOf(deptName);
    }

    /**
     * 科室名对诊断：先精确、再包含，匹配不上给普外口径（不至于造出个空诊断）。
     */
    private static String[] diagnosisOf(String deptName) {
        String[] hit = DIAGNOSIS.get(deptName);
        if (hit != null) {
            return hit;
        }
        for (Map.Entry<String, String[]> e : DIAGNOSIS.entrySet()) {
            if (deptName.contains(e.getKey()) || e.getKey().contains(deptName)) {
                return e.getValue();
            }
        }
        return DIAGNOSIS.get("普通外科");
    }
}