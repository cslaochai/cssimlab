package com.cs.simlab.biz.journey;

import com.cs.simlab.common.util.SimRand;

import com.cs.simlab.biz.persona.Persona;
import com.cs.simlab.biz.persona.PersonaFactory;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 体检中心的阶段动作执行器（纯动作，不含调度与留痕）。
 *
 * <p>一条体检单在 HIS 里的生命周期是四档：1 已登记 → 2 检查中 → 3 待总检 → 4 已出报告。
 * 这里把每一档需要的动作都封成独立方法：
 * 前台登记、体检医生录一般检查结果、医技站把套餐里的检验/检查单跑完（结果由医技审核后回填）、
 * 总检医师写结论、终检医师签字签发。
 *
 * <p>契约口径：结果值与异常标志一律按项目参考范围生成，不写「1.0」这种万金油数字——
 * 报告页按参考范围标红，乱填的数一眼就能看出是造的。
 */
public final class CheckupActor {

    private static final Logger log = LoggerFactory.getLogger(CheckupActor.class);

    private static final ObjectMapper OM = new ObjectMapper();

    /** 参考范围里的区间写法：3.5-9.5 / 4-10 / 1.005-1.030 */
    private static final Pattern RANGE = Pattern.compile("^\\s*(-?\\d+(?:\\.\\d+)?)\\s*[-~]\\s*(-?\\d+(?:\\.\\d+)?)\\s*$");
    /** 上限写法：<40 / ≤6.8 */
    private static final Pattern UPPER = Pattern.compile("^\\s*[<≤]\\s*(-?\\d+(?:\\.\\d+)?)\\s*$");
    /** 下限写法：>1.0 / ≥1.2 */
    private static final Pattern LOWER = Pattern.compile("^\\s*[>≥]\\s*(-?\\d+(?:\\.\\d+)?)\\s*$");

    /** 检验记录状态：与 HIS LabRecordStatusEnum 对齐（3 已接收 / 5 已出结果 / 6 已审核）。 */
    private static final int LAB_RESULTED = 5;

    private final JsonHttp http;
    private final Random random;

    public CheckupActor(JsonHttp http) {
        this(http, SimRand.r());
    }

    public CheckupActor(JsonHttp http, Random random) {
        this.http = http;
        this.random = random;
    }

    /** 一步动作的结果（与会诊、营养的 Act 同构，看板与留痕用同一套字段）。 */
    public record Act(boolean ok, String step, String message, Integer httpStatus, Integer bizCode,
                      long ms, JsonNode data) {
    }

    /** 一条结果行的取值：值 + 异常标志 + 小结。 */
    public record ResultValue(String value, int abnormalFlag, String summary) {
    }

    /**
     * 一条待录的检验明细（编码/名称/单位/参考范围）。
     *
     * <p>只用体检结果行拼，不去检验单详情里捞：体检下发检验单时按组合下单一整张执行单，
     * 单上的明细要等结果录入后才存在——拿「明细为空」当故障，链路就永远走不过检验这一档。
     */
    public record LabLine(String code, String name, String unit, String ref) {
    }

    // ── 患者 ────────────────────────────────────────────────

    /** 体检人建档：走患者主索引，重复身份证会命中已有档案（体检中心也是这套入口）。 */
    public Act upsertPatient(String token, Persona persona) {
        ObjectNode p = OM.createObjectNode();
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
        return act("PATIENT_UPSERT", "/patient/patientUpsert", token, p);
    }

    // ── 套餐 / 登记 ──────────────────────────────────────────

    /** 可用于登记的套餐：只取「定价已生效 + 已启用」的，性别限制交给前台按患者挑。 */
    public CallResult packages(String token) {
        ObjectNode q = OM.createObjectNode();
        q.put("reviewStatus", 2);
        q.put("status", 1);
        q.put("pageNum", 1);
        q.put("pageSize", 100);
        return http.post("/patient/checkup/package/listPage", token, q.toString());
    }

    public Act createRecord(String token, long patientId, long packageId, LocalDate checkupDate, String remark) {
        ObjectNode b = OM.createObjectNode();
        b.put("patientId", patientId);
        b.put("personType", 1);
        b.put("packageId", packageId);
        b.put("checkupDate", checkupDate.toString());
        if (remark != null && !remark.isBlank()) {
            b.put("remark", remark);
        }
        return act("CHECKUP_REGISTER", "/patient/checkup/record/create", token, b);
    }

    /** 登记列表：按体检日期 + 状态取，分页第一页足够（体检一天也就十来位）。 */
    public CallResult records(String token, Integer status, LocalDate checkupDate, Integer reportStatus) {
        ObjectNode q = OM.createObjectNode();
        if (status != null) {
            q.put("recordStatus", status);
        }
        if (checkupDate != null) {
            q.put("checkupDate", checkupDate.toString());
        }
        if (reportStatus != null) {
            q.put("reportStatus", reportStatus);
        }
        q.put("pageNum", 1);
        q.put("pageSize", 100);
        return http.post("/patient/checkup/record/listPage", token, q.toString());
    }

    /** 登记详情：带结果明细（每条明细有 resultId / 医技挂接 / 参考范围）。 */
    public CallResult detail(String token, long recordId) {
        return http.get("/patient/checkup/record/getDetailById?recordId=" + recordId, token);
    }

    /** 开始体检：1 → 2。 */
    public Act start(String token, long recordId) {
        return act("CHECKUP_START", "/patient/checkup/record/start?recordId=" + recordId, token, null);
    }

    /** 录一条结果（结果录齐时 HIS 自己把登记推到「待总检」）。 */
    public Act saveResult(String token, long resultId, ResultValue v, String checkerName) {
        ObjectNode b = OM.createObjectNode();
        b.put("resultId", resultId);
        b.put("resultValue", v.value());
        b.put("abnormalFlag", v.abnormalFlag());
        if (v.summary() != null && !v.summary().isBlank()) {
            b.put("summaryText", v.summary());
        }
        b.put("checkerName", checkerName);
        return act("CHECKUP_RESULT", "/patient/checkup/result/save", token, b);
    }

    /** 总检提交：写结论/建议，报告进「待审核」，等另一名医师终检签发。 */
    public Act submit(String token, long recordId, String conclusion, String suggestion) {
        ObjectNode b = OM.createObjectNode();
        b.put("recordId", recordId);
        b.put("conclusion", conclusion);
        if (suggestion != null && !suggestion.isBlank()) {
            b.put("suggestion", suggestion);
        }
        Act act = act("CHECKUP_CONCLUDE", "/patient/checkup/report/submit", token, b);
        // 已经提交过的报告再提交，HIS 会回「已提交，等待终检医师审核」——这一步其实已经完成了，
        // 不当作失败，否则每轮回扫都会刷一条假故障。
        if (!act.ok() && String.valueOf(act.message()).contains("已提交")) {
            return new Act(true, act.step(), "报告已提交，等待终检", act.httpStatus(), act.bizCode(), 0, act.data());
        }
        return act;
    }

    /** 终检签发：报告 2 已签发 + 登记 4 已出报告，同时生成签名 PDF。 */
    public Act audit(String token, long recordId, String opinion, String pin) {
        ObjectNode b = OM.createObjectNode();
        b.put("recordId", recordId);
        if (opinion != null && !opinion.isBlank()) {
            b.put("opinion", opinion);
        }
        if (pin != null && !pin.isBlank()) {
            b.put("pin", pin);
        }
        return act("CHECKUP_AUDIT", "/patient/checkup/report/audit", token, b);
    }

    // ── 医技（体检下发的检验/检查单） ────────────────────────

    /**
     * 一张体检检验单跑完：采样 → 接收 → 按参考范围录结果 → 审核。
     *
     * <p>体检侧的检验结果行不开给前台录，全靠检验科审核后回填；不把这一段跑掉，
     * 登记就永远停在「已登记/检查中」，总检提交也会被「结果未回传」拦下。
     */
    public Act runLab(String token, long labRecordId, String operator, String pin,
                      List<LabLine> lines, Integer gender) {
        return runLab(token, operator, token, operator, labRecordId, pin, lines, gender);
    }

    /**
     * 同一张检验单拆成两个人：一个录结果（报告医师），一个审核。
     *
     * <p>HIS 硬拦「报告医师与审核医师必须是两个人」，同一个人录完就点审核必然被拒；
     * 体检链路里这是必踩的一脚，所以审核这一半要用另一套会话。
     */
    public Act runLab(String inputToken, String inputBy, String auditToken, String auditBy,
                      long labRecordId, String pin, List<LabLine> lines, Integer gender) {
        // 先看单子走到哪了：已经有结果行的单不能再走采样/接收——那会把状态倒回「已接收」，
        // 结果和签名都在、单子却永远回不到「已审核」，这正是体检检验卡死的真正原因。
        if (labHasResult(inputToken, labRecordId)) {
            return auditLab(auditToken, auditBy, labRecordId, pin);
        }
        ObjectNode sample = OM.createObjectNode();
        sample.put("recordId", labRecordId);
        sample.put("sampleBy", inputBy);
        CallResult sampled = http.post("/medicaltech/specimen/sample", inputToken, sample.toString());
        if (sampled.bizCode() != 200) {
            return toAct("LAB_SAMPLE", sampled);
        }

        ObjectNode receive = OM.createObjectNode();
        receive.put("recordId", labRecordId);
        receive.put("receiveBy", inputBy);
        CallResult received = http.post("/medicaltech/laboratory/receive", inputToken, receive.toString());
        if (received.bizCode() != 200) {
            return toAct("LAB_RECEIVE", received);
        }

        List<LabLine> targets = lines == null ? new ArrayList<>() : new ArrayList<>(lines);
        if (targets.isEmpty()) {
            // 体检结果行一条都没挂到这张执行单上（历史数据/套餐配置异常）：退回组合本身录一行，
            // 至少让执行单能审核，不至于把整条体检链路堵死在这里。
            CallResult detail = http.get("/medicaltech/laboratory/getDetailById?recordId=" + labRecordId, inputToken);
            if (detail.bizCode() != 200) {
                return toAct("LAB_DETAIL", detail);
            }
            JsonNode head = detail.data().path("record");
            String code = head.path("laboratoryItemCode").asText("");
            String name = head.path("laboratoryItemName").asText("");
            if (name.isBlank()) {
                return new Act(false, "LAB_DETAIL", "检验单既无体检明细也读不到组合项目", detail.httpStatus(),
                        detail.bizCode(), 0, detail.data());
            }
            targets.add(new LabLine(code, name, "", ""));
        }

        ObjectNode result = OM.createObjectNode();
        result.put("recordId", labRecordId);
        result.put("executeBy", inputBy);
        result.put("pin", pin);
        result.put("diagnosis", "健康体检");
        result.put("suggestions", "结合临床，必要时复查");
        ArrayNode rows = result.putArray("results");
        for (LabLine line : targets) {
            ResultValue v = makeValue(line.name(), line.code(), line.ref(), gender, false);
            ObjectNode row = rows.addObject();
            row.put("laboratoryItemCode", line.code());
            row.put("laboratoryItemName", line.name());
            row.put("resultValue", v.value());
            row.put("resultUnit", line.unit() == null ? "" : line.unit());
            row.put("referenceRange", line.ref() == null ? "" : line.ref());
            row.put("abnormalFlag", v.abnormalFlag());
        }
        CallResult input = http.post("/medicaltech/laboratory/inputResult", inputToken, result.toString());
        if (input.bizCode() != 200 && !String.valueOf(input.message()).contains("重复签名")) {
            return toAct("LAB_RESULT", input);
        }
        // 「已有报告医师签名」说明结果其实已经录过、只是记录状态没跟上：继续走审核才是对的那一步
        return auditLab(auditToken, auditBy, labRecordId, pin);
    }

    /** 审核检验单（审核人必须与报告医师不同人，且要有有效签名证书）。 */
    private Act auditLab(String auditToken, String auditBy, long labRecordId, String pin) {
        ObjectNode audit = OM.createObjectNode();
        audit.put("recordId", labRecordId);
        audit.put("auditBy", auditBy);
        audit.put("pin", pin);
        CallResult audited = http.post("/medicaltech/laboratory/audit", auditToken, audit.toString());
        return toAct("LAB_AUDIT", audited);
    }

    /**
     * 是不是心电项目（常规心电图 / 动态心电图）：这两类只在心电工作站闭环。
     */
    private boolean isEcgItem(String itemName) {
        return itemName != null && itemName.contains("心电");
    }

    /**
     * 读检查单当前状态（0 = 读不到，按需要重跑处理）。
     *
     * <p>详情也要过科室数据范围：超声技师读不了放射科的单，所以逐个技师问，
     * 谁读得到就用谁读到的那份。
     */
    private int inspectionStatus(List<RoleSession> techs, long recordId) {
        if (techs == null) {
            return 0;
        }
        for (RoleSession tech : techs) {
            if (tech == null) {
                continue;
            }
            CallResult d = http.get("/medicaltech/inspection/getDetailById?recordId=" + recordId, tech.token());
            if (d.bizCode() == 200) {
                return d.data().path("record").path("recordStatus").asInt(0);
            }
        }
        return 0;
    }

    /**
     * 只做审核这一步：报告已经出结果，缺的是第二位技师的签字。
     * 审核人必须与报告医师不同人（HIS 硬拦），所以先试第二技师，被说「自己审自己」就换人。
     */
    private Act auditInspection(List<RoleSession> techs, RoleSession tech2, long recordId, String pin) {
        java.util.List<RoleSession> candidates = new java.util.ArrayList<>();
        if (tech2 != null) {
            candidates.add(tech2);
        }
        if (techs != null) {
            for (RoleSession s : techs) {
                if (s != null && !candidates.contains(s)) {
                    candidates.add(s);
                }
            }
        }
        CallResult last = null;
        for (RoleSession candidate : candidates) {
            ObjectNode audit = OM.createObjectNode();
            audit.put("recordId", recordId);
            audit.put("pin", pin);
            last = http.post("/medicaltech/inspection/audit", candidate.token(), audit.toString());
            if (last.bizCode() == 200) {
                return toAct("INS_AUDIT", last);
            }
            if (!String.valueOf(last.message()).contains("自己")) {
                break;
            }
        }
        return last == null
                ? new Act(false, "INS_AUDIT", "没有可用的检查审核岗位", 0, 0, 0, null)
                : toAct("INS_AUDIT", last);
    }

    /**
     * 一张体检检查单跑完：报到 → 开检 → 拍片完成 → 诊断医师写报告 → 审核 → 发布。
     *
     * <p>技师只负责「拍片」，报告必须由放射诊断医师书写、另一位医师审核，
     * 所以这里要三套会话（技师 / 写报告 / 审报告）。
     *
     * <p>体检下发的检查单按项目目录落到执行科室（放射科/超声医学科/核医学科…），
     * 而技师岗位的数据范围是本科室：拿超声的技师去接放射科的单，HIS 会以
     * 「该数据所属科室不在当前岗位的数据范围内」拒掉。报到这一步没有副作用，
     * 所以在候选技师里逐个试，谁接得下来就用谁。
     */
    public Act runInspection(List<RoleSession> techs, RoleSession tech2, RoleSession ecgTech,
                             String radiodocToken, String radioauditToken,
                             long recordId, String itemName, String pin) {
        // 已经出过结果的单不能再走签到/开始/录入：检查站的签到与「开始」是无条件改状态的，
        // 每轮巡一遍就会把「已出结果」踩回「检查中」，之后永远审核不了。这里先看一眼状态。
        RoleSession probed = techs == null || techs.isEmpty() ? null : techs.get(0);
        int st = probed == null ? 0 : inspectionStatus(techs, recordId);
        if (st >= 5) {
            return new Act(true, "INS_AUDITED", "检查报告此前已审核（状态 " + st + "）", 200, 200, 0, null);
        }
        if (st == 4) {
            // 已出结果的单只差审核：心电在心电工作站审，其余（超声/骨密度）走检查站的双人审核
            if (isEcgItem(itemName)) {
                if (ecgTech == null) {
                    return new Act(true, "INS_MANUAL", "心电项目暂无医技岗，改由体检医生录结果",
                            200, 200, 0, null);
                }
                return runEcg(ecgTech.token(), radiodocToken, radioauditToken, recordId, itemName, pin);
            }
            return auditInspection(techs, tech2, recordId, pin);
        }
        CallResult checkIn = null;
        CallResult started = null;
        RoleSession tech = null;
        if (techs != null) {
            for (RoleSession candidate : techs) {
                if (candidate == null) {
                    continue;
                }
                checkIn = http.post("/medicaltech/inspection/checkIn?recordId=" + recordId, candidate.token(), "{}");
                if (checkIn.bizCode() == 200) {
                    tech = candidate;
                    break;
                }
                if (String.valueOf(checkIn.message()).contains("仅已登记记录可以签到")) {
                    // 预约台「到检即签到」已经把单子置成已签到/在检，签到口再签必被拒。
                    // 用同一个技师做下一步「开始检查」，能开就是他的科室接得下来，不能开就换下一位。
                    CallResult probeStart = http.post(
                            "/medicaltech/inspection/start?recordId=" + recordId, candidate.token(), "{}");
                    if (probeStart.bizCode() == 200) {
                        tech = candidate;
                        started = probeStart;
                        break;
                    }
                }
            }
        }
        if (tech == null) {
            String msg = checkIn == null ? "" : String.valueOf(checkIn.message());
            if (msg.contains("数据范围")) {
                // 检查项目目录里没配执行科室（如眼底照相、腹部彩超），这类单任何技师都接不下来；
                // 报到这一步没有副作用，交给体检医生直接录结果，别把它当成链路故障每轮重撞。
                return new Act(true, "INS_MANUAL", "检查单缺执行科室，改由体检医生录结果", 200, 200, 0, null);
            }
            return checkIn == null
                    ? new Act(false, "INS_CHECKIN", "没有可用的检查技师岗位", 0, 0, 0, null)
                    : toAct("INS_CHECKIN", checkIn);
        }
        if (started == null) {
            started = http.post("/medicaltech/inspection/start?recordId=" + recordId, tech.token(), "{}");
        }
        if (started.bizCode() != 200) {
            return toAct("INS_START", started);
        }

        ObjectNode shot = OM.createObjectNode();
        shot.put("recordId", recordId);
        shot.put("executeBy", "");
        shot.put("resultDescription", findingOf(itemName));
        shot.put("resultConclusion", conclusionOf(itemName));
        shot.put("suggestions", "结合临床，必要时复查");
        shot.put("pin", pin);
        CallResult finished = http.post("/medicaltech/inspection/finishShoot?recordId=" + recordId, tech.token(), "{}");
        if (finished.bizCode() != 200) {
            String msg = String.valueOf(finished.message());
            if (msg.contains("不是放射检查")) {
                // 心电图、彩超、骨密度这类项目不走拍片，走「检查结果录入」：技师录入所见，
                // 再由另一位技师审核（HIS 同样不许自己审自己的报告）。
                ObjectNode exec = OM.createObjectNode();
                exec.put("recordId", recordId);
                exec.put("executeBy", tech.realName());
                exec.put("resultDescription", findingOf(itemName));
                exec.put("resultConclusion", conclusionOf(itemName));
                exec.put("suggestions", "结合临床，必要时复查");
                exec.put("pin", pin);
                CallResult executed = http.post("/medicaltech/inspection/execute", tech.token(), exec.toString());
                if (executed.bizCode() != 200) {
                    String msg2 = String.valueOf(executed.message());
                    if (msg2.contains("心电工作站")) {
                        if (ecgTech == null) {
                            return new Act(true, "INS_MANUAL", "心电项目暂无医技岗，改由体检医生录结果",
                                    200, 200, 0, null);
                        }
                        return runEcg(ecgTech.token(), radiodocToken, radioauditToken, recordId, itemName, pin);
                    }
                    // 上一轮已经把结果和签名写进去了（这类单子状态会停在检查中），
                    // 再录一次会撞「重复签名」；当已录入处理，接着走审核，不要每轮重撞。
                    if (!msg2.contains("重复签名") && !msg2.contains("已出结果")) {
                        return toAct("INS_EXECUTE", executed);
                    }
                }
                RoleSession auditor = tech2 != null && !tech2.realName().equals(tech.realName()) ? tech2 : tech;
                ObjectNode audit = OM.createObjectNode();
                audit.put("recordId", recordId);
                audit.put("pin", pin);
                CallResult audited = http.post("/medicaltech/inspection/audit", auditor.token(), audit.toString());
                return toAct("INS_AUDIT", audited);
            }
            return toAct("INS_FINISH", finished);
        }

        ObjectNode rep = OM.createObjectNode();
        rep.put("recordId", recordId);
        rep.put("examMethod", itemName);
        rep.put("reportContent", findingOf(itemName));
        rep.put("conclusion", conclusionOf(itemName));
        rep.put("suggestions", "结合临床，必要时复查");
        rep.put("positiveFlag", 0);
        rep.put("isCritical", 0);
        rep.put("pin", pin);
        CallResult submitted = http.post("/medicaltech/radiology/report/submit", radiodocToken, rep.toString());
        if (submitted.bizCode() != 200) {
            return toAct("INS_REPORT", submitted);
        }
        long reportId = submitted.data().path("id").asLong(submitted.data().path("reportId").asLong(0));
        if (reportId <= 0) {
            CallResult d = http.get("/medicaltech/radiology/report/getDetailByRecordId?recordId=" + recordId, radiodocToken);
            if (d.bizCode() == 200) {
                reportId = d.data().path("id").asLong(d.data().path("reportId").asLong(0));
            }
        }
        if (reportId <= 0) {
            return new Act(false, "INS_REPORT", "报告已提交但未返回报告ID", submitted.httpStatus(),
                    submitted.bizCode(), 0, submitted.data());
        }

        ObjectNode review = OM.createObjectNode();
        review.put("reportId", reportId);
        review.put("pin", pin);
        CallResult reviewed = http.post("/medicaltech/radiology/report/audit", radioauditToken, review.toString());
        if (reviewed.bizCode() != 200) {
            return toAct("INS_AUDIT", reviewed);
        }
        CallResult published = http.post("/medicaltech/radiology/report/publish?reportId=" + reportId,
                radioauditToken, "{}");
        return toAct("INS_PUBLISH", published);
    }

    /**
     * 一张心电检查单跑完：签到 → 采集波形 → 测量参数 → 写报告提交 → 审核 → 发布。
     *
     * <p>心电是独立工作站：签到与采集归医技岗（10017），测量/报告/审核归放射诊断医师（10030），
     * 通用检查工作站的「结果录入」对它无效（HIS 会直接拒「请到心电工作站完成」）。
     * 波形走服务端合成入口，和真机推送落的是同一张表，报告里能直接看波形。
     */
    public Act runEcg(String collectToken, String docToken, String auditToken, long recordId,
                      String itemName, String pin) {
        CallResult checked = http.post("/medicaltech/ecg/checkIn?recordId=" + recordId, collectToken, "{}");
        // 这张单可能已经在通用检查站签到过（体检单先走的是检查站），心电这边只认「已登记」，
        // 报到报错不用管，直接往下采集——采集入口只要求已签到、未出结果。
        if (checked.bizCode() != 200 && !String.valueOf(checked.message()).contains("只有「已登记」")) {
            return toAct("ECG_CHECKIN", checked);
        }

        ObjectNode wave = OM.createObjectNode();
        wave.put("recordId", recordId);
        wave.put("rhythmCode", 1);   // 1 窦性心律：体检人群里最常见的正常节律
        CallResult collected = http.post("/medicaltech/ecg/simulateWave", collectToken, wave.toString());
        if (collected.bizCode() != 200) {
            return toAct("ECG_WAVE", collected);
        }

        ObjectNode measure = OM.createObjectNode();
        measure.put("recordId", recordId);
        measure.put("hr", 60 + random.nextInt(28));
        measure.put("prMs", 140 + random.nextInt(40));
        measure.put("qrsMs", 80 + random.nextInt(24));
        measure.put("qtMs", 360 + random.nextInt(40));
        measure.put("qtcMs", 400 + random.nextInt(30));
        measure.put("pAxis", 50 + random.nextInt(20));
        measure.put("qrsAxis", 40 + random.nextInt(40));
        measure.put("tAxis", 30 + random.nextInt(40));
        measure.put("rhythmText", "窦性心律");
        CallResult measured = http.post("/medicaltech/ecg/saveMeasure", docToken, measure.toString());
        if (measured.bizCode() != 200) {
            String msg = String.valueOf(measured.message());
            // 报告已经出过、只差审核时，测量值不许再改——跳过测量直接去审核
            if (!msg.contains("已出结果") && !msg.contains("已提交") && !msg.contains("已审核")) {
                return toAct("ECG_MEASURE", measured);
            }
        }

        ObjectNode report = OM.createObjectNode();
        report.put("recordId", recordId);
        report.put("reportContent", findingOf(itemName));
        report.put("conclusion", conclusionOf(itemName));
        report.put("suggestions", "结合临床，必要时复查");
        report.put("positiveFlag", 0);
        report.put("isCritical", 0);
        report.put("pin", pin);
        CallResult submitted = http.post("/medicaltech/ecg/submit", docToken, report.toString());
        if (submitted.bizCode() != 200 && !String.valueOf(submitted.message()).contains("已有报告医师签名")) {
            return toAct("ECG_REPORT", submitted);
        }

        long reportId = submitted.bizCode() == 200 ? submitted.data().path("reportId").asLong(0) : 0;
        String probe = "submit=" + submitted.bizCode() + "/" + submitted.message();
        if (reportId <= 0) {
            // 报告已经在了：换采集岗再读一次（写报告是医师的权限，详情读取有时只放给心电工作站岗位）
            CallResult d = http.get("/medicaltech/ecg/getDetailByRecordId?recordId=" + recordId, docToken);
            if (d.bizCode() != 200) {
                probe += "；详情：" + d.message();
                d = http.get("/medicaltech/ecg/getDetailByRecordId?recordId=" + recordId, collectToken);
                if (d.bizCode() != 200) {
                    probe += "；复读：" + d.message();
                }
            }
            if (d.bizCode() == 200) {
                reportId = d.data().path("reportId").asLong(d.data().path("report").path("id").asLong(0));
                String raw = d.data().toString();
                probe += "；详情返回=" + raw.substring(0, Math.min(120, raw.length()));
            }
        }
        if (reportId <= 0) {
            return new Act(false, "ECG_REPORT", "心电报告已提交但未返回报告ID " + probe, submitted.httpStatus(),
                    submitted.bizCode(), 0, submitted.data());
        }

        ObjectNode audit = OM.createObjectNode();
        audit.put("reportId", reportId);
        audit.put("pin", pin);
        CallResult audited = http.post("/medicaltech/ecg/audit", auditToken, audit.toString());
        // 已经审过的报告不再重签，直接去发布
        if (audited.bizCode() != 200 && !String.valueOf(audited.message()).contains("已审核")) {
            return toAct("ECG_AUDIT", audited);
        }
        CallResult published = http.post("/medicaltech/ecg/publish?reportId=" + reportId, auditToken, "{}");
        if (published.bizCode() != 200 && String.valueOf(published.message()).contains("已发布")) {
            return new Act(true, "ECG_PUBLISH", "心电报告此前已发布", 200, 200, 0, null);
        }
        return toAct("ECG_PUBLISH", published);
    }

    // ── 结果值生成 ──────────────────────────────────────────

    /**
     * 按参考范围造一个像样的结果值。
     *
     * <p>规则：定性项目（参考范围写「阴性」）出阴性；数值项目落在范围内，
     * 只有非防疫项目才允许小幅越界出异常。防疫/传染病项目（乙肝、梅毒、HIV、结核…）
     * 永远出阴性——HIS 对阳性结果要求先开传染病报告卡才能签发，这里不去伪造报卡。
     *
     * @param gender 1 男 / 2 女 / 其他未知：参考范围分男女的项目（血红蛋白、肌酐）按性别取段
     */
    public ResultValue makeValue(String itemName, String itemCode, String refStandard, Integer gender,
                                 boolean allowAbnormal) {
        String ref = refStandard == null ? "" : refStandard.trim();
        String name = itemName == null ? "" : itemName;
        boolean publicHealth = isPublicHealth(itemCode, name);

        // 定性项目：阴性 / 正常 / (-)
        if (ref.isEmpty() || ref.contains("阴性") || "正常".equals(ref) || "-".equals(ref)) {
            boolean positive = allowAbnormal && !publicHealth && random.nextDouble() < 0.06;
            return positive
                    ? new ResultValue("阳性", 1, "建议复查")
                    : new ResultValue(ref.isEmpty() ? "未见异常" : "阴性", 0, null);
        }

        String numericRef = pickGenderSegment(ref, gender);
        Matcher range = RANGE.matcher(numericRef);
        if (range.matches()) {
            double lo = Double.parseDouble(range.group(1));
            double hi = Double.parseDouble(range.group(2));
            boolean abnormal = allowAbnormal && !publicHealth && random.nextDouble() < 0.10;
            double value = abnormal
                    ? (random.nextBoolean() ? hi + (hi - lo) * (0.05 + random.nextDouble() * 0.25)
                    : lo - (hi - lo) * (0.05 + random.nextDouble() * 0.25))
                    : lo + (hi - lo) * (0.12 + random.nextDouble() * 0.76);
            return new ResultValue(format(value, hi), abnormal ? 1 : 0, abnormal ? "偏高/偏低，建议复查" : null);
        }
        Matcher upper = UPPER.matcher(numericRef);
        if (upper.matches()) {
            double hi = Double.parseDouble(upper.group(1));
            boolean abnormal = allowAbnormal && !publicHealth && random.nextDouble() < 0.10;
            double value = abnormal ? hi * (1.05 + random.nextDouble() * 0.3)
                    : hi * (0.4 + random.nextDouble() * 0.5);
            return new ResultValue(format(value, hi), abnormal ? 1 : 0, abnormal ? "偏高，建议复查" : null);
        }
        Matcher lower = LOWER.matcher(numericRef);
        if (lower.matches()) {
            double lo = Double.parseDouble(lower.group(1));
            boolean abnormal = allowAbnormal && !publicHealth && random.nextDouble() < 0.10;
            double value = abnormal ? lo * (0.6 + random.nextDouble() * 0.25)
                    : lo * (1.1 + random.nextDouble() * 0.5);
            return new ResultValue(format(value, lo), abnormal ? 1 : 0, abnormal ? "偏低，建议复查" : null);
        }
        // 参考范围是描述性文字（如「未见异常」）：按检查/一般检查给描述
        return new ResultValue(findingOf(name), 0, null);
    }

    /** 参考范围里的「男…/女…」拆开，按性别取对应段。 */
    private String pickGenderSegment(String ref, Integer gender) {
        if (!ref.contains("男") || !ref.contains("女")) {
            return ref;
        }
        int idx = ref.indexOf("女");
        String malePart = ref.substring(ref.indexOf("男") + 1, idx);
        String femalePart = ref.substring(idx + 1);
        malePart = malePart.replace("/", "").trim();
        femalePart = femalePart.replace("/", "").trim();
        return gender != null && gender == 1 ? malePart : femalePart;
    }

    /** 小数位数跟着量级走：血糖 5.6、白细胞 6.3、血红蛋白 145。 */
    private String format(double value, double scale) {
        if (Math.abs(scale) >= 100) {
            return String.format("%.0f", value);
        }
        if (Math.abs(scale) >= 10) {
            return String.format("%.1f", value);
        }
        return String.format("%.2f", value);
    }

    /** 检查项目的影像/心电描述。 */
    public static String findingOf(String itemName) {
        String n = itemName == null ? "" : itemName;
        if (n.contains("心电")) {
            return "窦性心律，心率 72 次/分，各导联未见明显 ST-T 改变";
        }
        if (n.contains("胸") || n.contains("DR") || n.contains("CT")) {
            return "双肺野清晰，肺纹理走行自然，未见明显实质性病变；心影大小形态正常，纵隔居中";
        }
        if (n.contains("腹") || n.contains("超声") || n.contains("B超") || n.contains("彩超")) {
            return "肝、胆、胰、脾、双肾形态大小正常，未见明显异常回声";
        }
        if (n.contains("甲状腺")) {
            return "甲状腺形态大小正常，实质回声均匀，未见明显结节";
        }
        if (n.contains("骨密度")) {
            return "骨量正常，T 值 -0.6";
        }
        if (n.contains("身高")) {
            return "168 cm";
        }
        if (n.contains("体重")) {
            return "63 kg";
        }
        if (n.contains("血压")) {
            return "118/76 mmHg";
        }
        if (n.contains("视力")) {
            return "左 5.0 / 右 5.0";
        }
        if (n.contains("内科") || n.contains("外科") || n.contains("耳鼻") || n.contains("口腔") || n.contains("眼科")) {
            return "未见明显异常";
        }
        return "未见明显异常";
    }

    /** 检查结论：和描述分开写，报告页「结论」那一行才不会空着。 */
    public static String conclusionOf(String itemName) {
        String n = itemName == null ? "" : itemName;
        if (n.contains("心电")) {
            return "窦性心律，未见异常";
        }
        if (n.contains("胸") || n.contains("DR") || n.contains("CT")) {
            return "胸部未见明显异常";
        }
        if (n.contains("腹") || n.contains("超声") || n.contains("B超") || n.contains("彩超")) {
            return "腹部超声未见明显异常";
        }
        if (n.contains("甲状腺")) {
            return "甲状腺未见明显异常";
        }
        return "未见明显异常";
    }

    /** 防疫/传染病项目：与 HIS 侧 CheckupPublicHealthSupport 同一份关键词，阳性会拦签发。 */
    public static boolean isPublicHealth(String itemCode, String itemName) {
        String text = (itemCode == null ? "" : itemCode) + " " + (itemName == null ? "" : itemName);
        text = text.toUpperCase();
        String[] keywords = {"乙肝", "HBSAG", "表面抗原", "乙肝两对半", "乙肝五项",
                "梅毒", "TPPA", "TRUST", "RPR", "HIV", "艾滋", "获得性免疫缺陷",
                "结核", "PPD", "结核菌素", "T-SPOT", "丙肝", "HCV", "丙型肝炎",
                "核酸", "新冠", "SARS-COV", "疫苗", "防疫", "检疫", "淋球菌", "衣原体", "支原体"};
        for (String k : keywords) {
            if (text.contains(k)) {
                return true;
            }
        }
        return false;
    }

    // ── 列表解析 ────────────────────────────────────────────

    /** 分页接口的 records：兼容 data.records 与 data 直接是数组两种返回。 */
    public static List<JsonNode> records(CallResult r) {
        List<JsonNode> out = new ArrayList<>();
        if (r == null || r.bizCode() != 200 || r.data() == null) {
            return out;
        }
        JsonNode d = r.data();
        JsonNode arr = d.isArray() ? d : d.path("records");
        if (arr.isArray()) {
            arr.forEach(out::add);
        }
        return out;
    }

    // ── 内部 ────────────────────────────────────────────────

    /** 检验单当前状态；读不到按 0（当作还没出结果）处理，宁可多录一次也不要漏录。 */
    private int labStatus(String token, long labRecordId) {
        CallResult r = http.get("/medicaltech/laboratory/getDetailById?recordId=" + labRecordId, token);
        if (r.bizCode() != 200) {
            return 0;
        }
        return r.data().path("record").path("recordStatus").asInt(0);
    }

    /** 检验单是否已经有结果（状态到「已出结果」或有结果行）。 */
    private boolean labHasResult(String token, long labRecordId) {
        CallResult r = http.get("/medicaltech/laboratory/getDetailById?recordId=" + labRecordId, token);
        if (r.bizCode() != 200) {
            return false;
        }
        if (r.data().path("record").path("recordStatus").asInt(0) >= LAB_RESULTED) {
            return true;
        }
        JsonNode results = r.data().path("results");
        return results.isArray() && results.size() > 0;
    }

    private Act act(String step, String path, String token, ObjectNode body) {        long t0 = System.currentTimeMillis();
        CallResult r = body == null ? http.post(path, token, "{}") : http.post(path, token, body.toString());
        return toAct(step, r, System.currentTimeMillis() - t0);
    }

    private Act toAct(String step, CallResult r) {
        return toAct(step, r, 0);
    }

    private Act toAct(String step, CallResult r, long ms) {
        boolean ok = r.bizCode() == 200;
        if (!ok) {
            log.debug("{} 失败 http={} code={} msg={}", step, r.httpStatus(), r.bizCode(), r.message());
        }
        return new Act(ok, step, ok ? "ok" : r.message(), r.httpStatus(), r.bizCode(), ms, r.data());
    }
}
