package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.persona.AllergyFactory;
import com.cs.simlab.biz.persona.Persona;
import com.cs.simlab.biz.persona.PersonaFactory;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.common.loop.LoopSpec;
import com.cs.simlab.common.scenario.JsonPathLite;
import com.cs.simlab.common.scenario.VarContext;
import com.cs.simlab.common.util.SimRand;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 闭环走查器：按节点链把一条行业闭环从头走到尾，逐节点给出结论。
 *
 * <p>与 {@code *Scenarios} 的区别：那些是「一条用例一个方法」，断言写在 Java 里；
 * 这里是「一条闭环一份 YAML」，节点是数据。78 条闭环不可能都写成类，但都能写成节点链。
 *
 * <p>节点结论分六种，别都塞进 pass/fail：
 * <ul>
 *   <li>OK：走到且业务成功；</li>
 *   <li>EXPECTED：撞到闸门被拒，正是这条边角要验的；</li>
 *   <li>GAP：代码里根本没有这个接口（缺口，不是用例失败）；</li>
 *   <li>SEED：造前置数据（在院患者、库存血袋）；</li>
 *   <li>SKIP：缺岗位账号，环境不具备；</li>
 *   <li>BLOCKED：前序节点没成，本节点没跑（不判好坏）。</li>
 * </ul>
 */
public final class LoopWalker {

    private static final Logger log = LoggerFactory.getLogger(LoopWalker.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public static final String OK = "OK";
    public static final String EXPECTED = "EXPECTED";
    public static final String GAP = "GAP";
    public static final String SEED = "SEED";
    public static final String SKIP = "SKIP";
    public static final String BLOCKED = "BLOCKED";
    public static final String FAIL = "FAIL";

    private final BizSimProperties props;
    private final JsonHttp http;
    private final RolePool pool;
    private final EdgeScenarios edge;

    public LoopWalker(BizSimProperties props, JsonHttp http, RolePool pool, EdgeScenarios edge) {
        this.props = props;
        this.http = http;
        this.pool = pool;
        this.edge = edge;
    }

    public Map<String, Object> walk(LoopSpec spec) {
        VarContext ctx = new VarContext();
        prefill(ctx);

        List<Map<String, Object>> trace = new ArrayList<>();
        String firstFailure = null;
        int ok = 0;
        int gap = 0;
        int skipped = 0;

        for (LoopSpec.LoopNode node : spec.nodes()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("node", node.id());
            row.put("role", node.role());
            long t0 = System.currentTimeMillis();
            try {
                String status = runNode(node, ctx, row, firstFailure);
                row.put("status", status);
                if (OK.equals(status) || EXPECTED.equals(status)) {
                    ok++;
                } else if (GAP.equals(status)) {
                    gap++;
                } else if (SKIP.equals(status) || BLOCKED.equals(status)) {
                    skipped++;
                }
                if (FAIL.equals(status) && firstFailure == null) {
                    firstFailure = node.id() + "：" + row.getOrDefault("detail", "");
                }
            } catch (Exception e) {
                row.put("status", FAIL);
                row.put("detail", "异常：" + e.getClass().getSimpleName() + " " + e.getMessage());
                if (firstFailure == null) {
                    firstFailure = node.id() + "：异常 " + e.getMessage();
                }
            }
            row.put("costMs", System.currentTimeMillis() - t0);
            trace.add(row);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("loop", spec.id());
        out.put("name", spec.name());
        out.put("ref", spec.ref());
        out.put("nodes", trace.size());
        out.put("ok", ok);
        out.put("gap", gap);
        out.put("notRun", skipped);
        out.put("firstFailure", firstFailure);
        out.put("trace", trace);
        out.put("vars", ctx.asMap());
        return out;
    }

    private String runNode(LoopSpec.LoopNode node, VarContext ctx,
                           Map<String, Object> row, String firstFailure) {
        if (node.isGap()) {
            row.put("detail", node.gapReason().isBlank() ? "无对应接口" : node.gapReason());
            return GAP;
        }
        if (node.isSeed()) {
            String err = runSeed(node.seed(), ctx, row);
            if (err != null) {
                row.put("detail", err);
                return FAIL;
            }
            row.put("detail", "前置数据已就绪");
            return SEED;
        }
        if (!node.requires().isEmpty() && node.requires().stream().anyMatch(v -> !ctx.has(v))) {
            row.put("detail", "缺前置变量：" + node.requires());
            return BLOCKED;
        }
        if (node.role().isBlank()) {
            // 以前没写 role 就拿管理员顶上：结果是管理员在办业务，权限和留痕都是错的
            row.put("detail", "节点没写执行岗位：管理员只读，不代做业务步骤");
            return SKIP;
        }
        RoleSession session = pool.one(node.role());
        if (session == null) {
            row.put("detail", "缺岗位账号：" + node.role());
            return SKIP;
        }

        if (node.waitMs() > 0) {
            // 有些节点之间的时间差是业务前提（结束必须晚于开始），仿真秒级跑完会撞上这个闸门
            try {
                Thread.sleep(node.waitMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        // 先刷新「当前时间」再渲染模板：否则 ${now} 取到的还是整轮开始那一刻，
        // 开始/结束会落在同一秒，被「结束必须晚于开始」拒掉。
        ctx.put("now", LocalDateTime.now().format(TS));
        String path = ctx.resolve(node.path());
        String body = node.body() == null ? null : ctx.resolve(node.body());
        row.put("path", path);
        CallResult r = "GET".equals(node.method()) ? http.get(path, session.token())
                : http.post(path, session.token(), body);

        row.put("http", r.httpStatus());
        row.put("biz", r.bizCode());
        if (r.bizCode() != 200) {
            row.put("detail", r.message());
        }
        if (!r.transportOk() && r.httpStatus() > 0) {
            // 404 = 接口根本不存在，这是「缺口」的第一手证据，比文档里写没写可靠
            if (r.httpStatus() == 404) {
                return GAP;
            }
            return FAIL;
        }
        if (r.bizCode() != 200 && !node.allowCodes().contains(r.bizCode())) {
            return FAIL;
        }
        boolean accepted = r.bizCode() != 200;
        if (!accepted) {
            for (Map.Entry<String, String> e : node.save().entrySet()) {
                List<JsonNode> values = JsonPathLite.find(r.data(), e.getValue());
                if (values.isEmpty()) {
                    continue;
                }
                String v = values.size() > 1
                        ? "[" + String.join(",", values.stream().map(JsonNode::toString).toList()) + "]"
                        : JsonPathLite.toVar(values.get(0));
                if (v != null) {
                    ctx.put(e.getKey(), v);
                }
            }
            if (node.check() != null && !checkPassed(node.check(), ctx)) {
                row.put("detail", "业务断言不通过：" + ctx.resolve(node.check()));
                return FAIL;
            }
        }
        return accepted ? EXPECTED : OK;
    }

    /** 前置变量：岗位工号、今天日期。节点 body 里直接用 ${emp.lab} 这类占位。 */
    private void prefill(VarContext ctx) {
        ctx.put("today", LocalDate.now().toString());
        ctx.put("now", LocalDateTime.now().format(TS));
        for (String role : List.of("admin", "cashier", "triage", "doctor", "nurse", "nurse2",
                "pharmacist", "lab", "bloodbank", "inspection", "radiodoc", "scheduler")) {
            RoleSession s = pool.one(role);
            if (s != null && s.employeeId() > 0) {
                ctx.put("emp." + role, String.valueOf(s.employeeId()));
                ctx.put("name." + role, s.realName());
            }
        }
        ctx.put("signPin", props.getJourney().getSignPin());
    }

    // ── 种子动作 ───────────────────────────────────────────────

    private String runSeed(String seed, VarContext ctx, Map<String, Object> row) {
        return switch (seed) {
            case "admission" -> seedAdmission(ctx, row);
            case "bloodBag" -> seedBloodBag(ctx, row);
            default -> "未知种子动作：" + seed;
        };
    }

    /** 在院患者：建档 → 找空床 → 入院。返回 admissionId。 */
    private String seedAdmission(VarContext ctx, Map<String, Object> row) {
        RoleSession doctor = pool.one("doctor");
        RoleSession cashier = pool.one("cashier");
        if (doctor == null || cashier == null) {
            return "缺医生或收费员账号，造不了在院患者";
        }
        // 种子在院患者落在医生本科室病区（心血管内科）；先定病区，再按病区科室造人，
        // 年龄/性别与科室画像一致，诊断才不会跟人打架
        JsonNode ward = null;
        CallResult wards = http.get("/patient/inpatient/ward/list", doctor.token());
        if (wards.bizCode() == 200) {
            for (JsonNode w : wards.data()) {
                // 必须放进医生本科室的病区：数据范围按科室卡，放进别的科室，
                // 后面审批/配血/发血全部会报「不在当前岗位的数据范围内」。
                if (w.path("deptId").asLong() == doctor.deptId() && w.path("freeBeds").asInt(0) > 0) {
                    ward = w;
                    break;
                }
            }
        }
        if (ward == null) {
            return "医生本科室（dept " + doctor.deptId() + "）没有空闲床位";
        }
        Persona persona = PersonaFactory.forDept(ward.path("deptName").asText(""));
        AllergyFactory.Profile allergy = AllergyFactory.of(persona);
        ObjectNode p = http.mapper().createObjectNode();
        p.put("patientName", persona.name());
        p.put("gender", persona.gender());
        p.put("birthDate", persona.birthDate().toString());
        p.put("idCard", persona.idCard());
        p.put("phone", persona.phone());
        p.put("address", persona.address());
        p.put("nation", persona.nation());
        p.put("maritalStatus", persona.maritalStatus());
        p.put("bloodType", persona.bloodType());
        p.put("occupation", persona.occupation());
        p.put("cardType", 1);
        p.put("remark", PersonaFactory.SIM_PATIENT_REMARK);
        CallResult created = http.post("/patient/patientUpsert", cashier.token(), p.toString());
        if (created.bizCode() != 200) {
            return "建档失败：" + created.message();
        }
        long patientId = created.data().path("id").asLong();
        ctx.put("patientId", patientId);
        AllergyWriter.write(http, pool.one("nurse"), patientId, allergy);

        long wardId = ward.path("wardId").asLong();
        long deptId = ward.path("deptId").asLong();
        // 诊断跟病区科室走，并且必须与患者年龄/性别相容
        WardDiagnosis.Case diag = WardDiagnosis.pick(ward.path("deptName").asText(""),
                ward.path("wardName").asText(""),
                (int) java.time.temporal.ChronoUnit.DAYS.between(persona.birthDate(), LocalDate.now()),
                persona.gender());
        CallResult beds = http.get("/patient/inpatient/bed/list?wardId=" + wardId + "&bedStatus=1", doctor.token());
        if (beds.bizCode() != 200 || !beds.data().iterator().hasNext()) {
            return "病区 " + wardId + " 取不到空闲床位";
        }
        JsonNode bed = beds.data().iterator().next();
        long bedId = bed.path("bedId").asLong();

        ObjectNode admit = http.mapper().createObjectNode();
        admit.put("patientId", patientId);
        admit.put("wardId", wardId);
        admit.put("bedId", bedId);
        admit.put("deptId", deptId);
        admit.put("admitDoctorId", doctor.employeeId());
        // 铺底的在院患者不是「刚刚入院」：入院时点往回拨 1~5 天，住院天数才有梯度，
        // 不然床日费、平均住院日、今日出院统计全是 0~1 天
        admit.put("admitTime", LocalDateTime.now()
                .minusDays(1 + SimRand.r().nextInt(5))
                .minusHours(1 + SimRand.r().nextInt(10))
                .format(TS));
        admit.put("admitWay", 1);
        admit.put("admitDiagnosisName", diag.name());
        admit.put("admitDiagnosisCode", diag.icd());
        admit.put("diagnosis", diag.name());
        CallResult r = http.post("/patient/inpatient/admit", doctor.token(), admit.toString());
        if (r.bizCode() != 200) {
            return "入院失败：" + r.message();
        }
        long admissionId = parseLong(r.data().asText("0"));
        if (admissionId <= 0) {
            admissionId = r.data().path("id").asLong(0);
        }
        if (admissionId <= 0) {
            return "入院成功但响应里没有 admissionId：" + r.raw();
        }
        ctx.put("admissionId", admissionId);
        row.put("detail", "在院患者已就绪 admissionId=" + admissionId + " 床位=" + bedId);
        return null;
    }

    /** 库存血袋：入库一袋 A 型 Rh 阳性悬浮红细胞，随后按袋号查回 bagId。 */
    private String seedBloodBag(VarContext ctx, Map<String, Object> row) {
        RoleSession lab = pool.one("medtech") != null ? pool.one("medtech") : pool.one("bloodbank");
        if (lab == null) {
            return "缺血库/检验科岗位账号，造不了库存血袋";
        }
        String bagNo = "SIMBAG" + System.currentTimeMillis() % 1000000L;
        ObjectNode in = http.mapper().createObjectNode();
        in.put("bagNo", bagNo);
        in.put("bloodType", 1);
        in.put("rhType", 1);
        in.put("componentType", 1);
        in.put("volume", 200);
        in.put("unitAmount", 1);
        in.put("collectDate", LocalDate.now().minusDays(7).toString());
        in.put("expireDate", LocalDate.now().plusDays(28).toString());
        in.put("sourceType", 1);
        in.put("sourceName", "仿真血站");
        in.put("donorNo", "SIMD" + System.currentTimeMillis() % 100000L);
        in.put("aboVerify", 1);
        in.put("storageLoc", "仿真血库");
        CallResult r = http.post("/medicaltech/bloodBank/inbound", lab.token(), in.toString());
        if (r.bizCode() != 200) {
            return "血袋入库失败：" + r.message();
        }
        ctx.put("bagNo", bagNo);

        ObjectNode q = http.mapper().createObjectNode();
        q.put("bagNo", bagNo);
        q.put("pageNum", 1);
        q.put("pageSize", 10);
        CallResult page = http.post("/medicaltech/bloodBank/inventoryListPage", lab.token(), q.toString());
        if (page.bizCode() == 200) {
            JsonNode records = page.data().path("records");
            if (records.iterator().hasNext()) {
                ctx.put("bagId", records.iterator().next().path("id").asLong());
            }
        }
        row.put("detail", "库存血袋 " + bagNo + " 已入库");
        return null;
    }

    private boolean checkPassed(String check, VarContext ctx) {
        String resolved = ctx.resolve(check);
        String[] parts = resolved.split("==");
        if (parts.length != 2) {
            return false;
        }
        String left = parts[0].trim();
        String right = parts[1].trim();
        try {
            return new BigDecimal(left).compareTo(new BigDecimal(right)) == 0;
        } catch (NumberFormatException ignored) {
            return left.equals(right);
        }
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }
}
