package com.cs.simlab.biz.journey;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 死亡后续链路执行器：死亡离院之后，把「死亡证明」与「死亡登记」两条文书线走完。
 *
 * <p>为什么单独一个执行器而不并在 {@link InpatientWardActor} 里：证明与登记不是住院状态机的阶段，
 * 是死亡这一个事件扇出的两条并行文书线，各有自己的岗位与权限码（见下），混进在院状态机会把
 * 「住院走到第几步」和「文书办到哪一步」两件事搅在一起。
 *
 * <p>岗位与权限码是 HIS 的真实分工，不能拿一个账号全干完：
 * <ul>
 *   <li>开证 / 打印 / 登记 / 确认 → 经治医生（10013，{@code ipd:deathCertificate:add|print}、
 *       {@code ipd:deathRegister:add|edit}），且受本科室数据范围限制</li>
 *   <li>审核 → 本科室科主任（10037，{@code ipd:deathCertificate:audit}）——科内把关</li>
 *   <li>签发 / 作废 → 医务科管理员（10036，{@code ipd:deathCertificate:issue|void}）——盖专用章</li>
 *   <li>死因监测上报 → 统计上报员（10051，{@code ipd:deathCertificate:report}）</li>
 * </ul>
 *
 * <p>三种收尾口径（{@code mode}）用来让台账每天都留有不同状态的真实单据，而不是全部一键办完：
 * <ol>
 *   <li>{@link #MODE_FULL}：一直办到上报 + 登记确认；</li>
 *   <li>{@link #MODE_AWAIT_ISSUE}：停在「已审核」，等医务科签发（台账上是一条真实待办）；</li>
 *   <li>{@link #MODE_REGISTER_DRAFT}：证明办完，登记只填不确认（家属还没来领四联）。</li>
 * </ol>
 */
public final class DeathChainActor {

    private static final Logger log = LoggerFactory.getLogger(DeathChainActor.class);

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 全链路：证明签发 + 打印 + 上报，登记确认。 */
    public static final int MODE_FULL = 0;
    /** 停在「已审核」：留一条医务科待签发的证明。 */
    public static final int MODE_AWAIT_ISSUE = 1;
    /** 证明全办完，死亡登记只保存草稿（家属未领取联次）。 */
    public static final int MODE_REGISTER_DRAFT = 2;

    /** 直接死因：院内死亡的证明上第一行通常是机制性死因，不是原发病。 */
    private static final String DIRECT_DEATH_CODE = "J96.9";
    private static final String DIRECT_DEATH_NAME = "呼吸衰竭，未特指";
    /** 主诊断缺 ICD 编码时的兜底根本死因（仿真病史里偶有只填名称没填码的老数据）。 */
    private static final String FALLBACK_CODE = "J18.9";
    private static final String FALLBACK_NAME = "肺炎，未特指";

    private final JsonHttp http;
    private final RolePool pool;

    public DeathChainActor(JsonHttp http, RolePool pool) {
        this.http = http;
        this.pool = pool;
    }

    /**
     * 跑一例死亡的后续文书。
     *
     * @param ctx       死亡离院的住院上下文（科室、患者、主诊断都取它）
     * @param deathTime 死亡离院时点（与出院办理记录逐秒一致，证明上的死亡时间必须用它）
     * @param doctor    经治医生会话（可为 null，为 null 时按科室补一位）
     * @param mode      三种收尾口径之一
     * @return 逐步留痕（step / ok / message），供观察台展示；不做任何异常上抛
     */
    public List<Map<String, Object>> run(InpatientWardActor.WardContext ctx, String deathTime,
                                         RoleSession doctor, int mode) {
        List<Map<String, Object>> steps = new ArrayList<>();
        RoleSession physician = doctor != null ? doctor : pool.doctorByDept(ctx.deptId);
        if (physician == null) {
            steps.add(note("开证", false, "缺本科室医生会话，死亡证明未开"));
            return steps;
        }
        long certId = openCertificate(ctx, deathTime, physician, steps);
        if (certId <= 0) {
            return steps;
        }
        // 科内审核：HIS 按死亡科室卡数据范围，必须找这个科室的科主任
        RoleSession chief = pool.chiefFor(ctx.deptId);
        if (chief == null) {
            steps.add(note("审核", false, "本科室缺科主任会话，证明停在草稿等审核"));
            return steps;
        }
        ObjectNode audit = http.mapper().createObjectNode();
        audit.put("id", certId);
        audit.put("opinion", "死因链与病历一致，同意出具");
        CallResult a = http.post("/patient/death/cert/audit", chief.token(), audit.toString());
        steps.add(step("审核", a, "科主任 " + chief.realName()));
        if (a.bizCode() != 200 || mode == MODE_AWAIT_ISSUE) {
            if (a.bizCode() == 200) {
                steps.add(note("签发", true, "按当天口径停在已审核，等医务科签发"));
            }
            return steps;
        }
        // 签发：医务科盖「死亡医学证明专用章」
        RoleSession approver = pool.one("approver");
        if (approver == null) {
            steps.add(note("签发", false, "缺医务科管理员会话，证明停在已审核"));
            return steps;
        }
        ObjectNode issue = http.mapper().createObjectNode();
        issue.put("id", certId);
        CallResult is = http.post("/patient/death/cert/issue", approver.token(), issue.toString());
        steps.add(step("签发", is, "医务科 " + approver.realName()));
        if (is.bizCode() != 200) {
            return steps;
        }
        // 四联打印：家属当场带走一份，打印一次计数一次
        ObjectNode print = http.mapper().createObjectNode();
        print.put("id", certId);
        steps.add(step("四联打印", http.post("/patient/death/cert/print", physician.token(), print.toString()), null));
        // 死因监测上报：疾控通道未接入，HIS 侧组装报文落库并回写上报状态
        RoleSession stat = pool.one("stat");
        CallResult rep = http.post("/patient/death/cert/report?id=" + certId,
                stat != null ? stat.token() : physician.token(), "{}");
        steps.add(step("死因上报", rep, stat == null ? "统计上报员缺会话，按医生代报" : "统计上报员"));
        register(ctx, certId, deathTime, physician, steps, mode);
        return steps;
    }

    /** 开证：死亡时间用离院时点，死因链Ⅰ部分 = 直接死因 → 主诊断（链尾即根本死因）。 */
    private long openCertificate(InpatientWardActor.WardContext ctx, String deathTime,
                                 RoleSession physician, List<Map<String, Object>> steps) {
        String primaryCode = ctx.diagnosisCode == null || ctx.diagnosisCode.isBlank()
                ? FALLBACK_CODE : ctx.diagnosisCode.trim();
        String primaryName = ctx.diagnosisName == null || ctx.diagnosisName.isBlank()
                ? FALLBACK_NAME : ctx.diagnosisName.trim();
        ObjectNode up = http.mapper().createObjectNode();
        up.put("admissionId", ctx.admissionId);
        up.put("deathTime", deathTime);
        up.put("deathPlace", 1);
        up.put("clinicalDiagnosis", primaryName);
        up.put("autopsyFlag", 0);
        up.put("pastHistory", "高血压病史 10 余年，规律服药；否认药物过敏史。");
        up.put("relativeName", "患者家属");
        up.put("relativeRelation", "子女");
        up.put("fillTime", deathTime);
        up.put("remark", "仿真：住院死亡，死亡时间取死亡离院时点");
        ArrayNode causes = up.putArray("causes");
        causes.add(cause(1, 1, DIRECT_DEATH_CODE, DIRECT_DEATH_NAME, "1天"));
        causes.add(cause(1, 2, primaryCode, primaryName, Math.max(1, ctx.stayDays()) + "天"));
        CallResult c = http.post("/patient/death/cert/upsert", physician.token(), up.toString());
        long certId = c.bizCode() == 200 ? parseId(c.data()) : 0;
        steps.add(step("开证", c, certId > 0 ? "证明ID " + certId : physician.realName()));
        return certId;
    }

    /** 死亡登记：一次住院只允许一条有效登记，登记确认前必须已填尸体处理方式。 */
    private void register(InpatientWardActor.WardContext ctx, long certId, String deathTime,
                          RoleSession physician, List<Map<String, Object>> steps, int mode) {
        LocalDateTime death = LocalDateTime.parse(deathTime, TS);
        ObjectNode reg = http.mapper().createObjectNode();
        reg.put("admissionId", ctx.admissionId);
        reg.put("certId", certId);
        reg.put("deathType", 1);
        reg.put("policeFlag", 0);
        reg.put("forensicFlag", 0);
        reg.put("bodyDisposal", 1);
        reg.put("bodyUnit", "长沙市殡仪馆");
        reg.put("bodyTransportTime", death.plusMinutes(50).format(TS));
        reg.put("relativeName", "患者家属");
        reg.put("relativeRelation", "子女");
        reg.put("receiveTime", death.plusHours(2).format(TS));
        reg.put("disputeFlag", 0);
        reg.put("remark", "仿真：住院死亡登记");
        ArrayNode copies = reg.putArray("receivedCopies");
        copies.add("1");
        copies.add("2");
        copies.add("3");
        copies.add("4");
        CallResult u = http.post("/patient/death/register/upsert", physician.token(), reg.toString());
        long regId = u.bizCode() == 200 ? parseId(u.data()) : 0;
        steps.add(step("死亡登记", u, regId > 0 ? "登记ID " + regId : null));
        if (regId <= 0 || mode == MODE_REGISTER_DRAFT) {
            if (regId > 0) {
                steps.add(note("登记确认", true, "按当天口径只存草稿，等家属领取联次后确认"));
            }
            return;
        }
        ObjectNode cf = http.mapper().createObjectNode();
        cf.put("id", regId);
        steps.add(step("登记确认", http.post("/patient/death/register/confirm", physician.token(), cf.toString()), null));
    }

    private ObjectNode cause(int part, int seqNo, String code, String name, String interval) {
        ObjectNode row = http.mapper().createObjectNode();
        row.put("part", part);
        row.put("seqNo", seqNo);
        row.put("icdCode", code);
        row.put("icdName", name);
        row.put("intervalText", interval);
        return row;
    }

    private Map<String, Object> step(String name, CallResult r, String who) {
        boolean ok = r != null && r.bizCode() == 200;
        String message = ok
                ? (who == null ? "完成" : who + " 完成")
                : (r == null ? "未执行" : r.message());
        Map<String, Object> m = note(name, ok, message);
        m.put("httpStatus", r == null ? null : r.httpStatus());
        m.put("bizCode", r == null ? null : r.bizCode());
        if (!ok) {
            log.warn("[死亡链路] {} 未通过：{}", name, message);
        }
        return m;
    }

    private Map<String, Object> note(String name, boolean ok, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("step", name);
        m.put("ok", ok);
        m.put("message", message);
        return m;
    }

    /** HIS 的 Long 主键出参可能是字符串（防丢精度）也可能是数字，两种都要认。 */
    private static long parseId(JsonNode data) {
        if (data == null || data.isNull() || data.isMissingNode()) {
            return 0;
        }
        if (data.isTextual()) {
            try {
                return Long.parseLong(data.asText().trim());
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return data.asLong(0);
    }
}
