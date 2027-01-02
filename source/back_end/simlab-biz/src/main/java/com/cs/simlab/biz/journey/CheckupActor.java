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
     * 检查单现状：状态 + 执行科室。
     *
     * <p>执行科室决定「该由哪个科的诊断医师签」——心电/骨密度在功能科、彩超在超声医学科、
     * DR/CT 在放射科，各自的数据范围只管本科室，拿错科的人签字必被 403。
     */
    private record Probe(int status, long deptId) {
    }

    /**
     * 读检查单当前状态与执行科室（0 = 读不到，按需要重跑处理）。
     *
     * <p>详情也要过科室数据范围：超声技师读不了放射科的单，所以逐个技师问，
     * 谁读得到就用谁读到的那份。
     */
    private Probe probe(List<RoleSession> techs, long recordId) {
        if (techs == null) {
            return new Probe(0, 0);
        }
        for (RoleSession tech : techs) {
            if (tech == null) {
                continue;
            }
            CallResult d = http.get("/medicaltech/inspection/getDetailById?recordId=" + recordId, tech.token());
            if (d.bizCode() == 200) {
                JsonNode rec = d.data().path("record");
                return new Probe(rec.path("recordStatus").asInt(0), rec.path("inspectionDeptId").asLong(0));
            }
        }
        return new Probe(0, 0);
    }

    /** 候选签字人去重入列：同一个人（同工号）不重复试，免得同一句 403 打两遍。 */
    private static void addAuditor(List<RoleSession> list, RoleSession s) {
        if (s == null) {
            return;
        }
        for (RoleSession x : list) {
            if (x == s || (x.employeeId() > 0 && x.employeeId() == s.employeeId())) {
                return;
            }
        }
        list.add(s);
    }

    /** 这条报错换了人也救不回来（报告已审完/已发布/单据没了），不必再试下一个候选。 */
    private static boolean auditSettled(String message) {
        String m = message == null ? "" : message;
        return m.contains("已审核") || m.contains("已发布") || m.contains("已作废") || m.contains("不存在");
    }

    /**
     * 只做审核这一步：报告已经出结果，缺的是一个能签这张单的诊断医师。
     *
     * <p>HIS 两道硬拦：① 审核人要过执行科室的数据范围（功能科的单只有功能科的人签得动）；
     * ② 审核人不能是写报告的人。两个条件都不是「换个人也没用」的那种失败，
     * 所以候选顺序是「本科室诊断医师 → 第二技师 → 各技师 → 放射诊断医师」，谁签得动就用谁。
     */
    private Act auditInspection(Crew crew, long deptId, long recordId, String pin) {
        List<RoleSession> candidates = new ArrayList<>();
        addAuditor(candidates, crew.auditorFor() == null ? null : crew.auditorFor().apply(deptId));
        addAuditor(candidates, crew.tech2());
        if (crew.techs() != null) {
            for (RoleSession s : crew.techs()) {
                addAuditor(candidates, s);
            }
        }
        addAuditor(candidates, crew.radiodoc());
        addAuditor(candidates, crew.radioaudit());
        CallResult last = null;
        for (RoleSession candidate : candidates) {
            ObjectNode audit = OM.createObjectNode();
            audit.put("recordId", recordId);
            audit.put("pin", pin);
            last = http.post("/medicaltech/inspection/audit", candidate.token(), audit.toString());
            if (last.bizCode() == 200) {
                return toAct("INS_AUDIT", last);
            }
            if (auditSettled(String.valueOf(last.message()))) {
                break;
            }
        }
        return last == null
                ? new Act(false, "INS_AUDIT", "没有可用的检查审核岗位", 0, 0, 0, null)
                : toAct("INS_AUDIT", last);
    }

    /**
     * 跑一张检查单要用的整套会话。
     *
     * @param techs      检查技师（逐个试，谁接得下来就是谁执行）
     * @param tech2      第二位检查技师（非放射项目由技师签字时用）
     * @param ecgTech    心电工作站采集岗（医技人员，功能科）
     * @param ecgDoc     心电诊断医师（写测量与报告）
     * @param ecgAudit   心电诊断医师（审核发布，须与写报告的不是同一人）
     * @param radiodoc   放射诊断医师（写放射报告）
     * @param radioaudit 放射诊断医师（初审放射报告）
     * @param radiopub   放射诊断医师（终审签发，三级签署里必须是第三个人）
     * @param auditorFor 按执行科室取「能签这一科检查报告」的诊断医师（科室 → 会话）
     */
    public record Crew(List<RoleSession> techs, RoleSession tech2, RoleSession ecgTech,
                       RoleSession ecgDoc, RoleSession ecgAudit,
                       RoleSession radiodoc, RoleSession radioaudit, RoleSession radiopub,
                       java.util.function.LongFunction<RoleSession> auditorFor) {
    }

    /**
     * 一张体检检查单跑完：报到 → 开检 → 拍片完成 → 诊断医师写报告 → 审核 → 发布。
     *
     * <p>技师只负责「拍片」，报告必须由该科室的诊断医师书写、另一位医师审核，
     * 所以这里要三套会话（技师 / 写报告 / 审报告）。
     *
     * <p>体检下发的检查单按项目目录落到执行科室（放射科/超声医学科/功能科…），
     * 而各岗位的数据范围都是本科室：拿超声的技师去接放射科的单，HIS 会以
     * 「该数据所属科室不在当前岗位的数据范围内」拒掉。报到这一步没有副作用，
     * 所以在候选技师里逐个试，谁接得下来就用谁。
     */
    public Act runInspection(Crew crew, long recordId, String itemName, String pin) {
        List<RoleSession> techs = crew.techs();
        // 已经出过结果的单不能再走签到/开始/录入：检查站的签到与「开始」是无条件改状态的，
        // 每轮巡一遍就会把「已出结果」踩回「检查中」，之后永远审核不了。这里先看一眼状态。
        Probe probed = techs == null || techs.isEmpty() ? new Probe(0, 0) : probe(techs, recordId);
        int st = probed.status();
        if (st >= 5) {
            return new Act(true, "INS_AUDITED", "检查报告此前已审核（状态 " + st + "）", 200, 200, 0, null);
        }
        if (st == 4) {
            // 已出结果的单只差审核：心电在心电工作站闭环，其余（彩超/骨密度/眼底照相/PPD）
            // 走检查站，由本科室持审核码的诊断医师签。
            if (isEcgItem(itemName)) {
                if (crew.ecgTech() == null || crew.ecgDoc() == null || crew.ecgAudit() == null) {
                    return new Act(true, "INS_MANUAL", "心电诊断岗未就绪，改由体检医生录结果",
                            200, 200, 0, null);
                }
                return runEcg(crew.ecgTech().token(), crew.ecgDoc().token(), crew.ecgAudit().token(),
                        recordId, itemName, pin);
            }
            return auditInspection(crew, probed.deptId(), recordId, pin);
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
                        if (crew.ecgTech() == null || crew.ecgDoc() == null || crew.ecgAudit() == null) {
                            return new Act(true, "INS_MANUAL", "心电诊断岗未就绪，改由体检医生录结果",
                                    200, 200, 0, null);
                        }
                        return runEcg(crew.ecgTech().token(), crew.ecgDoc().token(), crew.ecgAudit().token(),
                                recordId, itemName, pin);
                    }
                    // 上一轮已经把结果和签名写进去了（这类单子状态会停在检查中），
                    // 再录一次会撞「重复签名」；当已录入处理，接着走审核，不要每轮重撞。
                    if (!msg2.contains("重复签名") && !msg2.contains("已出结果")) {
                        return toAct("INS_EXECUTE", executed);
                    }
                }
                // 审核人也得是「本科室且有审核码」的诊断医师：用写报告的那个人审会被判「自己审自己」，
                // 用别的科室的人审会被判「数据范围」。按执行科室取人，再用技师候选兜底。
                return auditInspection(crew, probed.deptId(), recordId, pin);
            }
            return toAct("INS_FINISH", finished);
        }

        if (crew.radiodoc() == null || crew.radioaudit() == null) {
            return new Act(false, "INS_REPORT", "放射诊断岗未就绪，报告写不了", 0, 0, 0, null);
        }
        String radiodocToken = crew.radiodoc().token();
        String radioauditToken = crew.radioaudit().token();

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
        // 终审签发是第三个人（写成/初审/终审三人互不兼任），且要本人 CA 软签 PIN
        RoleSession publisher = crew.radiopub() != null ? crew.radiopub() : crew.radioaudit();
        CallResult published = http.post("/medicaltech/radiology/report/publish?reportId=" + reportId
                + "&pin=" + java.net.URLEncoder.encode(pin, java.nio.charset.StandardCharsets.UTF_8),
                publisher.token(), "{}");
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

        // 波形按设备推送格式落库：HIS 只认 /ecg/collectWave（recordId + 心电类型 + waveData JSON），
        // 采集完成即把检查置成「已出结果」——心电的「拍片」就是这一步。
        int hr = 60 + random.nextInt(28);
        ObjectNode wave = OM.createObjectNode();
        wave.put("recordId", recordId);
        wave.put("ecgType", 1);      // 1 常规静息心电图（his_ecg_type）
        wave.put("deviceNo", "SIM-ECG-01");
        wave.put("waveData", ecgWaveJson(hr));
        CallResult collected = http.post("/medicaltech/ecg/collectWave", collectToken, wave.toString());
        if (collected.bizCode() != 200) {
            String waveMsg = String.valueOf(collected.message());
            // 已经采集过、只差报告的单：波形在库里，跳过采集直接去写报告
            if (!waveMsg.contains("不能重新采集") && !waveMsg.contains("还没签到")) {
                return toAct("ECG_WAVE", collected);
            }
        }

        ObjectNode measure = OM.createObjectNode();
        measure.put("recordId", recordId);
        measure.put("hr", hr);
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
        // 终审签发归报告医师本人（HIS 只拦「终审 ≠ 初审」，报告人自己签自己的报告是正常口径），
        // 这一步要本人 CA 软签 PIN，缺 PIN 会以「请输入签名 PIN」拒掉。
        String pinQuery = java.net.URLEncoder.encode(pin, java.nio.charset.StandardCharsets.UTF_8);
        CallResult published = http.post("/medicaltech/ecg/publish?reportId=" + reportId + "&pin=" + pinQuery,
                docToken, "{}");
        if (published.bizCode() != 200 && String.valueOf(published.message()).contains("已发布")) {
            return new Act(true, "ECG_PUBLISH", "心电报告此前已发布", 200, 200, 0, null);
        }
        // 报告医师已被判「终审不能与初审同人」时退回给审核人签发，两个都签不动才算失败
        if (published.bizCode() != 200 && String.valueOf(published.message()).contains("终审")) {
            published = http.post("/medicaltech/ecg/publish?reportId=" + reportId + "&pin=" + pinQuery,
                    auditToken, "{}");
        }
        return toAct("ECG_PUBLISH", published);
    }

    /**
     * 造一份 12 导联静息心电图波形（HIS 的设备推送格式，前端 EcgWavePanel 直接用这份 JSON 画纸）。
     *
     * <p>形状：{@code {sampleRate, paperSpeedMmPerS, gainMmPerMv, leads:[{name,samples:[mV…]}], rhythm:{name,samples}}}
     * 每搏按「P 波 → QRS 复合波 → T 波」三段高斯叠加，节律条取 II 导联长程。
     * 这是仿真造数（仿真归 cssimlab），HIS 侧只按设备推送落库，不解析波形内容。
     */
    private String ecgWaveJson(int hr) {
        int sampleRate = 250;
        double rr = 60.0 / Math.max(hr, 40);
        String[] names = {"I", "II", "III", "aVR", "aVL", "aVF", "V1", "V2", "V3", "V4", "V5", "V6"};
        ObjectNode root = OM.createObjectNode();
        root.put("sampleRate", sampleRate);
        root.put("paperSpeedMmPerS", 25);
        root.put("gainMmPerMv", 10);
        com.fasterxml.jackson.databind.node.ArrayNode leads = root.putArray("leads");
        for (int k = 0; k < names.length; k++) {
            // 肢体/加压/胸导联幅度取不同系数，波形不至于十二格一模一样
            double amp = k < 3 ? 1.0 : (k < 6 ? -0.55 : (k >= 9 ? 1.2 : 0.65));
            ObjectNode lead = leads.addObject();
            lead.put("name", names[k]);
            appendSamples(lead.putArray("samples"), rr, amp, sampleRate, 3);
        }
        ObjectNode rhythm = root.putObject("rhythm");
        rhythm.put("name", "II");
        appendSamples(rhythm.putArray("samples"), rr, 1.0, sampleRate, 6);
        return root.toString();
    }

    private static void appendSamples(com.fasterxml.jackson.databind.node.ArrayNode samples,
                                      double rr, double amp, int sampleRate, int beats) {
        int n = (int) Math.round(rr * beats * sampleRate);
        for (int i = 0; i < n; i++) {
            double t = i / (double) sampleRate;
            double p = t % rr;
            double mv = 0.10 * amp * Math.exp(-Math.pow((p - 0.16) / 0.022, 2))   // P
                    - 0.08 * amp * Math.exp(-Math.pow((p - 0.240) / 0.008, 2))   // Q
                    + 1.00 * amp * Math.exp(-Math.pow((p - 0.262) / 0.007, 2))   // R
                    - 0.18 * amp * Math.exp(-Math.pow((p - 0.288) / 0.010, 2))   // S
                    + 0.28 * amp * Math.exp(-Math.pow((p - 0.400) / 0.045, 2));  // T
            samples.add(Math.round(mv * 1000) / 1000.0);
        }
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

    /**
     * 检查所见/结论的规则表。按「从具体到笼统」的顺序匹配项目名，清单一律不收
     * {@code DR}/{@code CT}/{@code 超声}/{@code 彩超} 这种只说明检查手段、不说明部位的词——
     * 否则「头颅CT平扫」会拿到胸部的描述，「子宫附件彩超」会写成肝胆胰脾。
     */
    private record Finding(String[] keys, String finding, String conclusion) {
    }

    private static final List<Finding> FINDING_RULES = List.of(
            new Finding(new String[]{"心电"}, "窦性心律，心率 72 次/分，各导联未见明显 ST-T 改变", "窦性心律，未见异常"),
            new Finding(new String[]{"脑电"}, "背景活动以 α 节律为主，各导联未见异常放电", "脑电图未见明显异常"),
            new Finding(new String[]{"肺功能"}, "用力肺活量占预计值 88%，FEV1/FVC 82%，通气功能正常", "肺功能正常"),
            new Finding(new String[]{"骨密度"}, "骨量正常，T 值 -0.6", "骨量正常"),
            new Finding(new String[]{"经颅多普勒", "TCD"}, "双侧大脑中动脉血流速度正常，频谱形态未见异常", "脑血流未见明显异常"),
            new Finding(new String[]{"眼底", "眼压", "裂隙灯"}, "双眼视盘边界清，视网膜未见出血及渗出", "眼底未见明显异常"),
            new Finding(new String[]{"视力"}, "左 5.0 / 右 5.0", "视力正常"),
            new Finding(new String[]{"甲状腺"}, "甲状腺形态大小正常，实质回声均匀，未见明显结节", "甲状腺未见明显异常"),
            new Finding(new String[]{"乳腺", "钼靶"}, "双侧乳腺腺体回声均匀，未见明显占位", "乳腺未见明显异常"),
            new Finding(new String[]{"颈动脉", "颈部", "头颈部"},
                    "双侧颈动脉内中膜不厚，管腔内未见明显斑块", "颈部血管未见明显异常"),
            new Finding(new String[]{"心脏", "心动图", "冠脉"},
                    "各房室腔大小正常，室壁运动协调，各瓣膜启闭良好", "心脏未见明显异常"),
            new Finding(new String[]{"子宫", "附件", "盆腔", "妇科", "阴式", "输卵管"},
                    "子宫形态大小正常，双侧附件区未见明显异常回声", "子宫附件未见明显异常"),
            new Finding(new String[]{"肝胆", "肝", "胆", "胰", "脾", "腹部", "上腹"},
                    "肝、胆、胰、脾、双肾形态大小正常，未见明显异常回声", "腹部未见明显异常"),
            new Finding(new String[]{"膀胱", "前列腺", "泌尿", "输尿管", "肾盂", "MRU", "尿路", "睾丸", "附睾"},
                    "双肾、输尿管、膀胱形态正常，未见明显异常回声", "泌尿系未见明显异常"),
            new Finding(new String[]{"下肢", "静脉", "动脉硬化", "血管"},
                    "双侧下肢血管走行自然，管腔内未见明显异常回声", "下肢血管未见明显异常"),
            new Finding(new String[]{"颈椎"}, "颈椎生理曲度存在，椎体骨质未见异常", "颈椎未见明显异常"),
            new Finding(new String[]{"腰椎"}, "腰椎生理曲度存在，椎体骨质未见异常", "腰椎未见明显异常"),
            new Finding(new String[]{"脊柱", "胸椎", "骶髂"}, "脊柱序列连续，椎体骨质未见异常", "脊柱未见明显异常"),
            new Finding(new String[]{"骨盆", "关节", "四肢", "膝"},
                    "骨质结构完整，关节间隙正常，未见明显骨质异常", "骨关节未见明显异常"),
            new Finding(new String[]{"头颅", "颅脑", "脑"}, "脑实质内未见异常信号，脑室系统无扩大，中线结构居中", "颅脑未见明显异常"),
            new Finding(new String[]{"颌面", "鼻窦", "上颌", "鼻咽", "鼻骨", "喉"},
                    "颌面部骨质结构完整，双侧上颌窦黏膜未见增厚", "颌面部未见明显异常"),
            new Finding(new String[]{"胸部", "胸片", "肺", "胸腔"},
                    "双肺野清晰，肺纹理走行自然，未见明显实质性病变；心影大小形态正常，纵隔居中",
                    "胸部未见明显异常"),
            new Finding(new String[]{"食管", "钡餐", "钡灌肠", "消化道"},
                    "食管及胃肠道充盈良好，黏膜走行自然，未见明显充盈缺损", "消化道未见明显异常"),
            new Finding(new String[]{"骨扫描", "核素", "显像"}, "全身骨骼放射性分布均匀，未见异常浓聚灶", "骨显像未见明显异常"),
            new Finding(new String[]{"结核菌素", "PPD"}, "硬结直径 0 mm，局部无红肿", "结核菌素试验阴性"),
            new Finding(new String[]{"身高"}, "168 cm", "—"),
            new Finding(new String[]{"体重"}, "63 kg", "—"),
            new Finding(new String[]{"血压"}, "118/76 mmHg", "正常血压"),
            new Finding(new String[]{"内科", "外科", "耳鼻", "口腔"}, "未见明显异常", "未见明显异常"));

    private static Finding findRule(String itemName) {
        String n = itemName == null ? "" : itemName.toUpperCase();
        for (Finding f : FINDING_RULES) {
            for (String k : f.keys()) {
                if (n.contains(k)) {
                    return f;
                }
            }
        }
        return null;
    }

    /** 检查项目的影像/心电描述。 */
    public static String findingOf(String itemName) {
        Finding f = findRule(itemName);
        return f == null ? "未见明显异常" : f.finding();
    }

    /** 检查结论：和描述分开写，报告页「结论」那一行才不会空着。 */
    public static String conclusionOf(String itemName) {
        Finding f = findRule(itemName);
        return f == null ? "未见明显异常" : f.conclusion();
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
