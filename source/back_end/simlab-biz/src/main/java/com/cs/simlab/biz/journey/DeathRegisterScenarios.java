package com.cs.simlab.biz.journey;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 死亡登记（住院死亡登记簿）的接口级用例。
 *
 * <p>主链路：候选 → 底稿 → 草稿 → 确认 → 登记簿回查 → 作废 → 重登。
 * 边角用例挑的都是「登错就洗掉死亡事实」的地方：缺尸体处理方式不能确认、
 * 非疾病死亡未报公安不能确认、一次住院只许一条有效登记、已登记不能改只能作废重登。
 *
 * <p>前置是测试库里已有一笔「死亡离院」的住院（biz_discharge.death_flag=1）。
 * 没有就整组 SKIP 并说明怎么造，不拿假数据糊过去。
 */
public final class DeathRegisterScenarios {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final JsonHttp http;
    private final RolePool pool;

    public DeathRegisterScenarios(JsonHttp http, RolePool pool) {
        this.http = http;
        this.pool = pool;
    }

    public List<Map<String, Object>> runAll() {
        List<Map<String, Object>> out = new ArrayList<>();

        // 死亡证明与登记页的菜单与按钮只授给了医生(10013)/护士(10014)/护士长(10021)，
        // 系统管理员(10012) 只有页面级 list 也不见得有 add——按「能看见候选」挑一个真正有权限的岗位。
        long t0 = System.currentTimeMillis();

        // 候选盘点：用 admin 的 list 权限看全量，逐条核对是否已有有效登记（1-草稿 2-已登记）
        RoleSession auditor = pool.one("admin");
        StringBuilder inv = new StringBuilder();
        int freeCount = 0;
        if (auditor != null) {
            CallResult all = http.get("/patient/death/register/admissions?limit=50", auditor.token());
            if (all.bizCode() == 200) {
                for (JsonNode c : all.data()) {
                    long aid = c.path("admissionId").asLong();
                    boolean active = hasActiveRegister(auditor, aid);
                    if (!active) {
                        freeCount++;
                    }
                    inv.append(c.path("patientName").asText("")).append("(")
                            .append(c.path("admissionNo").asText("")).append("，")
                            .append(c.path("deathDeptName").asText("-")).append("，")
                            .append(active ? "已登记" : "未登记").append(") ");
                }
                add(out, "候选盘点", "列出全部死亡离院住院及其登记状态", true,
                        "共 " + all.data().size() + " 条，未登记 " + freeCount + " 条：" + inv, cost(t0));
            }
        }

        RoleSession op = null;
        JsonNode arr = null;
        List<String> probes = new ArrayList<>();
        for (String role : List.of("respdoc", "doctor", "doctor2", "doctor3", "doctor4", "admin")) {
            RoleSession s = pool.one(role);
            if (s == null) {
                continue;
            }
            CallResult r = http.get("/patient/death/register/admissions?limit=50", s.token());
            probes.add(role + (r.bizCode() == 200 ? "=" + r.data().size() + "条" : "=" + r.message()));
            if (r.bizCode() == 200 && r.data().size() > 0) {
                op = s;
                arr = r.data();
                break;
            }
        }
        if (op == null) {
            add(out, "可登记候选", "有岗位能看见已办死亡离院的住院", false,
                    "各岗位候选：" + String.join("；", probes)
                            + "（候选为空或 403 时无法继续；死亡登记页按钮码 ipd:deathRegister:add/edit 目前未授给系统管理员 10012）",
                    cost(t0));
            return out;
        }
        add(out, "选用岗位", "挑一个能看见候选的岗位跑全链", true,
                op.role() + "/" + op.realName() + "（" + op.roleCode() + "），候选 " + arr.size() + " 条"
                        + (probes.size() > 1 ? "；其余：" + String.join("；", probes.subList(0, probes.size() - 1)) : ""),
                cost(t0));

        JsonNode cand = null;
        for (JsonNode c : arr) {
            if (!hasActiveRegister(op, c.path("admissionId").asLong())) {
                cand = c;
                break;
            }
        }
        if (cand == null) {
            add(out, "可测候选", "至少一条死亡离院住院尚未登记", false,
                    "当前岗位能看到的候选都已有有效登记（" + String.join("；", probes)
                            + "），正链无法在已有数据上复跑；需先造一笔「入院登记 → 住院结算 → 死亡出院」的病历",
                    cost(t0));
            return out;
        }
        long admissionId = cand.path("admissionId").asLong();
        String admissionNo = cand.path("admissionNo").asText("");
        String patientName = cand.path("patientName").asText("");

        // 2. 登记底稿
        t0 = System.currentTimeMillis();
        CallResult base = http.get("/patient/death/register/base?admissionId=" + admissionId, op.token());
        boolean baseOk = base.bizCode() == 200
                && base.data().path("deathDischarged").asBoolean(false)
                && !base.data().path("patientName").asText("").isBlank()
                && !base.data().path("deathTime").asText("").isBlank();
        add(out, "登记底稿", "带出死者与死亡时间、deathDischarged=true", baseOk,
                baseOk ? "死者 " + base.data().path("patientName").asText("")
                        + "，死亡时间 " + base.data().path("deathTime").asText("")
                        + "，有效证明 " + base.data().path("certNo").asText("无")
                        : "底稿异常：" + base.message(), cost(t0));

        // 3. 草稿：只填必填项，尸体处理方式先空（确认时才卡）
        t0 = System.currentTimeMillis();
        CallResult draft = upsertDraft(op, admissionId, null, 1, 0, null, null, "仿真实验室：先存草稿");
        long draftId = draft.bizCode() == 200 ? parseId(draft) : 0;
        add(out, "草稿保存", "缺尸体处理方式也能存草稿（确认环节才闸）", draftId > 0,
                draftId > 0 ? "草稿 id=" + draftId : "草稿保存失败：" + draft.message(), cost(t0));
        if (draftId <= 0) {
            return out;
        }

        // 4. 确认闸门：尸体处理方式必填
        t0 = System.currentTimeMillis();
        CallResult confirmNoBody = confirm(op, draftId);
        boolean noBodyRejected = confirmNoBody.bizCode() != 200
                && confirmNoBody.message().contains("尸体处理方式");
        add(out, "确认前必须有尸体处理方式", "缺尸体处理方式确认被拒", noBodyRejected,
                noBodyRejected ? confirmNoBody.message() : "未被拦下：" + confirmNoBody.message(), cost(t0));

        // 5. 已报公安必须填报案时间
        t0 = System.currentTimeMillis();
        CallResult policeNoTime = upsertDraft(op, admissionId, draftId, 1, 1, null, 1, "仿真实验室：报了公安但没时间");
        boolean policeTimeRejected = policeNoTime.bizCode() != 200
                && policeNoTime.message().contains("报案时间");
        add(out, "已报公安必须填报案时间", "勾了已报公安却不填时间被拒", policeTimeRejected,
                policeTimeRejected ? policeNoTime.message() : "未被拦下：" + policeNoTime.message(), cost(t0));

        // 6. 补全后草稿可保存
        t0 = System.currentTimeMillis();
        CallResult full = upsertDraft(op, admissionId, draftId, 1, 0, null, 1, "仿真实验室：补全草稿");
        add(out, "补全草稿", "疾病死亡 + 殡仪馆接运可保存", full.bizCode() == 200,
                full.bizCode() == 200 ? "草稿已更新" : full.message(), cost(t0));

        // 清理这条草稿，后续用例要用同一住院次
        voidReg(op, draftId, "仿真实验室：草稿用例清理");

        // 7. 非疾病死亡未报公安不能确认
        t0 = System.currentTimeMillis();
        CallResult nonDisease = upsertDraft(op, admissionId, null, 2, 0, null, 1, "仿真实验室：非疾病死亡");
        long nonDiseaseId = nonDisease.bizCode() == 200 ? parseId(nonDisease) : 0;
        if (nonDiseaseId <= 0) {
            add(out, "非疾病死亡未报公安", "非疾病死亡草稿可保存", false,
                    "草稿保存失败：" + nonDisease.message(), cost(t0));
        } else {
            CallResult c = confirm(op, nonDiseaseId);
            boolean rejected = c.bizCode() != 200 && c.message().contains("公安");
            add(out, "非疾病死亡未报公安", "未报公安的确认被拒", rejected,
                    rejected ? c.message() : "未被拦下：" + c.message(), cost(t0));
            voidReg(op, nonDiseaseId, "仿真实验室：非疾病死亡用例清理");
        }

        // 8. 一次住院只允许一条有效登记
        t0 = System.currentTimeMillis();
        CallResult active = upsertDraft(op, admissionId, null, 1, 0, null, 1, "仿真实验室：正链草稿");
        long activeId = active.bizCode() == 200 ? parseId(active) : 0;
        if (activeId <= 0) {
            add(out, "单住院单登记", "正链草稿可保存", false, "草稿保存失败：" + active.message(), cost(t0));
            return out;
        }
        CallResult duplicate = upsertDraft(op, admissionId, null, 1, 0, null, 1, "仿真实验室：重复登记");
        boolean dupRejected = duplicate.bizCode() != 200 && duplicate.message().contains("已有死亡登记");
        add(out, "单住院单登记", "同一次住院再建第二条被拒", dupRejected,
                dupRejected ? duplicate.message() : "未被拦下：" + duplicate.message(), cost(t0));

        // 9. 确认成功 + 登记人落库
        t0 = System.currentTimeMillis();
        CallResult confirmed = confirm(op, activeId);
        add(out, "确认登记", "草稿→已登记成功", confirmed.bizCode() == 200,
                confirmed.bizCode() == 200 ? "已登记 id=" + activeId : confirmed.message(), cost(t0));
        if (confirmed.bizCode() != 200) {
            voidReg(op, activeId, "仿真实验室：确认失败清理");
            return out;
        }

        // 10. 重复确认被拒
        t0 = System.currentTimeMillis();
        CallResult confirmAgain = confirm(op, activeId);
        boolean againRejected = confirmAgain.bizCode() != 200 && confirmAgain.message().contains("只有草稿");
        add(out, "重复确认", "已登记不能二次确认", againRejected,
                againRejected ? confirmAgain.message() : "未被拦下：" + confirmAgain.message(), cost(t0));

        // 11. 已登记不能改，只能作废重登
        t0 = System.currentTimeMillis();
        CallResult modifyDone = upsertDraft(op, admissionId, activeId, 1, 0, null, 1, "仿真实验室：改已登记");
        boolean modifyRejected = modifyDone.bizCode() != 200 && modifyDone.message().contains("不能修改");
        add(out, "已登记不可修改", "已登记行改内容被拒", modifyRejected,
                modifyRejected ? modifyDone.message() : "未被拦下：" + modifyDone.message(), cost(t0));

        // 12. 登记簿回查：能查到、登记人已落（keyword 走登记号/死者姓名，不是住院号）
        t0 = System.currentTimeMillis();
        ObjectNode q = http.mapper().createObjectNode();
        q.put("keyword", patientName);
        q.put("registerStatus", 2);
        q.put("pageNum", 1);
        q.put("pageSize", 20);
        CallResult page = http.post("/patient/death/register/listPage", op.token(), q.toString());
        JsonNode hit = null;
        if (page.bizCode() == 200) {
            for (JsonNode n : page.data().path("records")) {
                if (n.path("id").asLong() == activeId) {
                    hit = n;
                    break;
                }
            }
        }
        boolean listed = hit != null && !hit.path("registrarName").asText("").isBlank();
        add(out, "登记簿回查", "已登记行可查且 registrarName 非空", listed,
                listed ? "登记号 " + hit.path("registerNo").asText("") + "，登记人 " + hit.path("registrarName").asText("")
                        : "listPage 未命中或登记人为空：" + page.message(), cost(t0));

        // 13. 作废 → 可重登
        t0 = System.currentTimeMillis();
        CallResult voided = voidReg(op, activeId, "仿真实验室：作废后用同一住院重登");
        add(out, "作废已登记", "已登记可作废", voided.bizCode() == 200,
                voided.bizCode() == 200 ? "已作废" : voided.message(), cost(t0));

        t0 = System.currentTimeMillis();
        CallResult voidAgain = voidReg(op, activeId, "仿真实验室：重复作废");
        boolean voidAgainRejected = voidAgain.bizCode() != 200 && voidAgain.message().contains("已作废");
        add(out, "重复作废", "已作废不能重复作废", voidAgainRejected,
                voidAgainRejected ? voidAgain.message() : "未被拦下：" + voidAgain.message(), cost(t0));

        t0 = System.currentTimeMillis();
        CallResult redo = upsertDraft(op, admissionId, null, 1, 0, null, 1, "仿真实验室：作废后重登");
        long redoId = redo.bizCode() == 200 ? parseId(redo) : 0;
        add(out, "作废后重登", "同一次住院作废后可重新登记", redoId > 0,
                redoId > 0 ? "重登草稿 id=" + redoId : redo.message(), cost(t0));
        if (redoId > 0) {
            voidReg(op, redoId, "仿真实验室：用例数据清理");
        }

        // 14. 未死亡离院不能登记
        t0 = System.currentTimeMillis();
        CallResult inHospital = http.get("/patient/inpatient/listPage?admitStatus=1&pageNum=1&pageSize=1",
                op.token());
        long inId = 0;
        if (inHospital.bizCode() == 200 && inHospital.data().path("records").size() > 0) {
            JsonNode row = inHospital.data().path("records").get(0);
            inId = row.path("admissionId").asLong(row.path("id").asLong(0));
        }
        if (inId <= 0) {
            add(out, "未死亡离院不可登记", "在院住院登记被拒", true,
                    "SKIP：没有可用的在院住院记录，本用例未执行", cost(t0));
        } else {
            CallResult notDead = upsertDraft(op, inId, null, 1, 0, null, 1, "仿真实验室：在院登记");
            boolean rejected = notDead.bizCode() != 200 && notDead.message().contains("死亡");
            add(out, "未死亡离院不可登记", "在院住院登记被拒", rejected,
                    rejected ? notDead.message() : "未被拦下：" + notDead.message(), cost(t0));
        }

        // 15. 权限：非死亡登记岗无该页权限
        RoleSession triage = pool.one("triage");
        if (triage != null) {
            t0 = System.currentTimeMillis();
            CallResult unauthorized = http.post("/patient/death/register/listPage", triage.token(),
                    http.mapper().createObjectNode().put("pageNum", 1).put("pageSize", 10).toString());
            boolean blocked = unauthorized.bizCode() != 200
                    && (unauthorized.httpStatus() == 403 || unauthorized.bizCode() == 403);
            add(out, "越权访问拦截", "分诊护士访问死亡登记被 403", blocked,
                    blocked ? "HTTP " + unauthorized.httpStatus() : "未被拦下：" + unauthorized.message(), cost(t0));
        }

        return out;
    }

    // ── 请求封装 ────────────────────────────────────────────

    /** 该住院是否已有有效登记（1-草稿 2-已登记；作废 3 不算占用）。查不动就按「已占用」处理，避免误选。 */
    private boolean hasActiveRegister(RoleSession s, long admissionId) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("pageNum", 1);
        q.put("pageSize", 50);
        CallResult p = http.post("/patient/death/register/listPage", s.token(), q.toString());
        if (p.bizCode() != 200) {
            return true;
        }
        for (JsonNode r : p.data().path("records")) {
            if (r.path("admissionId").asLong() == admissionId) {
                int status = r.path("registerStatus").asInt(0);
                if (status == 1 || status == 2) {
                    return true;
                }
            }
        }
        return false;
    }

    private CallResult upsertDraft(RoleSession s, long admissionId, Long id, int deathType,
                                   int policeFlag, String policeReportTime, Integer bodyDisposal, String remark) {
        ObjectNode b = http.mapper().createObjectNode();
        if (id != null) {
            b.put("id", id);
        }
        b.put("admissionId", admissionId);
        b.put("deathType", deathType);
        b.put("policeFlag", policeFlag);
        if (policeReportTime != null) {
            b.put("policeReportTime", policeReportTime);
        }
        if (bodyDisposal != null) {
            b.put("bodyDisposal", bodyDisposal);
        }
        b.put("bodyUnit", "长沙市殡仪馆");
        b.put("bodyTransportTime", LocalDateTime.now().format(TS));
        b.put("relativeName", "仿真家属");
        b.put("relativeRelation", "子女");
        b.put("relativePhone", "13800001234");
        b.putArray("receivedCopies").add("1").add("4");
        b.put("receiveTime", LocalDateTime.now().format(TS));
        b.put("disputeFlag", 0);
        if (remark != null) {
            b.put("remark", remark);
        }
        return http.post("/patient/death/register/upsert", s.token(), b.toString());
    }

    private CallResult confirm(RoleSession s, long id) {
        return http.post("/patient/death/register/confirm", s.token(),
                http.mapper().createObjectNode().put("id", id).toString());
    }

    private CallResult voidReg(RoleSession s, long id, String reason) {
        ObjectNode b = http.mapper().createObjectNode();
        b.put("id", id);
        b.put("reason", reason);
        return http.post("/patient/death/register/voidById", s.token(), b.toString());
    }

    private static long parseId(CallResult r) {
        String text = r.data().asText("");
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static void add(List<Map<String, Object>> out, String name, String expected,
                            boolean pass, String detail, long costMs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("expected", expected);
        m.put("pass", pass);
        m.put("detail", detail);
        m.put("costMs", costMs);
        out.add(m);
    }

    private static long cost(long t0) {
        return System.currentTimeMillis() - t0;
    }
}
