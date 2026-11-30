package com.cs.simlab.biz.journey;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 医生签名证书：审方、发药、检验/检查记账都要求医生电子签名可用。
 *
 * <p>测试库里证书常常停在「已生成密钥对、未完成 CA 签发」，表现是审方 500「尚未完成 CA 签发」。
 * 这里做的是补提交 CA 申请，不是造证书——证书由 CA 签发后推回 HIS 才算数，
 * 所以失败只记日志，不挡门诊链路；CA 没就绪时整段自动跳过。
 */
public final class CertSeeder {

    private static final Logger log = LoggerFactory.getLogger(CertSeeder.class);

    /**
     * [封印 2026-11-29] 仿真侧不再调用 /emr/signCert/changePin：全库签名 PIN 已统一为 246813，
     * 换 PIN 这件事只由库侧一次性处理。调用点已全部注释，这里再留一道开关兜底，
     * 防止以后误加调用又把 HIS 的 PIN 洗回去。恢复时改回 true。
     */
    private static final boolean CHANGE_PIN_ENABLED = false;

    private final JsonHttp http;
    private final String pin;
    /** CA 端审核/签发；为空表示只提交申请、审批留给人工。 */
    private final CaApprover caApprover;

    public CertSeeder(JsonHttp http, String pin) {
        this(http, pin, null);
    }

    public CertSeeder(JsonHttp http, String pin, CaApprover caApprover) {
        this.http = http;
        // 兜底也用统一 PIN（246813）：123456 是 HIS 的系统初始口令，建出来的证书签不了
        this.pin = pin == null || pin.isBlank() ? "246813" : pin;
        this.caApprover = caApprover;
    }

    /** 医生证书没签发就先建密钥对、再提交 CA 申请；返回是否已处于可用（或已提交）状态。 */
    public boolean ensureIssued(RoleSession itadmin, long doctorId, String doctorName,
                                long deptId, String deptName) {
        if (itadmin == null || doctorId <= 0) {
            return false;
        }
        JsonNode records = listCerts(itadmin, doctorId);
        if (records == null) {
            return false;
        }
        if (records.isEmpty()) {
            // 没有证书 = 连密钥对都没生成：先 keygen（本地生成密钥对并落一条待签发记录）
            ObjectNode kg = http.mapper().createObjectNode();
            kg.put("empId", doctorId);
            kg.put("empName", doctorName == null ? "" : doctorName);
            kg.put("deptId", deptId);
            kg.put("deptName", deptName == null ? "" : deptName);
            kg.put("pin", pin);
            kg.put("remark", "仿真器自动生成");
            CallResult keygen = http.post("/emr/signCert/keygen", itadmin.token(), kg.toString());
            if (keygen.bizCode() != 200) {
                log.warn("生成医生签名密钥对失败（empId={}）：{} {}", doctorId, keygen.bizCode(), keygen.message());
                return false;
            }
            log.info("已为医生 {} 生成签名密钥对", doctorName);
            records = listCerts(itadmin, doctorId);
            if (records == null || records.isEmpty()) {
                return false;
            }
        }
        long certId = 0;
        for (JsonNode n : records) {
            int certStatus = n.path("certStatus").asInt(-1);
            if (certStatus == 1) {
                return true;
            }
            // 0=待 CA 签发：排到最后一条之外优先选中，避免多科室/换发时审到已吊销的旧证
            if (certStatus == 0) {
                certId = n.path("id").asLong();
            }
        }
        if (certId <= 0) {
            for (JsonNode n : records) {
                certId = n.path("id").asLong();
            }
        }
        if (certId <= 0) {
            return false;
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("certId", certId);
        CallResult submitted = http.post("/emr/signCert/caSubmit", itadmin.token(), body.toString());
        if (submitted.bizCode() != 200) {
            log.warn("提交 CA 签发申请失败（certId={}）：{} {}", certId, submitted.bizCode(), submitted.message());
            return false;
        }
        String applyNo = submitted.data() == null ? "" : submitted.data().path("applyNo").asText("");
        log.info("已提交医生 {} 的签名证书 CA 申请（certId={}，applyNo={}）", doctorName, certId, applyNo);

        // CA 端审批 + 签发：CA 对外 API 只有申请/撤销/吊销，没人批就永远停在 PENDING，
        // 证书不会生效——审方/发药/检验记账都会报「尚未完成 CA 签发」。
        if (caApprover != null && !applyNo.isBlank() && caApprover.approveAndIssue(applyNo)) {
            log.info("CA 已审核并签发医生 {} 的签名证书（applyNo={}）", doctorName, applyNo);
        }
        // CA 状态变更是同步推回 HIS 的，这里回查一次就能看到回填结果
        records = listCerts(itadmin, doctorId);
        if (certStatusOf(records) == 1) {
            return true;
        }
        // 兜底：CA 已签发但 HIS 没收到推送（回调被限流）时，用 CA 的 PEM 走线下回填通道灌回来
        if (caApprover != null) {
            String pem = caApprover.issuedPem(doctorName);
            if (pem != null) {
                ObjectNode bind = http.mapper().createObjectNode();
                bind.put("certId", certId);
                bind.put("certPem", pem);
                bind.put("remark", "仿真器回填：CA 已签发但推送未达（回调限流）");
                CallResult bound = http.post("/emr/signCert/bind", itadmin.token(), bind.toString());
                if (bound.bizCode() == 200) {
                    log.info("CA 已签发但推送未达，已用证书 PEM 回填 HIS：{}（certId={}）", doctorName, certId);
                    records = listCerts(itadmin, doctorId);
                    if (certStatusOf(records) == 1) {
                        return true;
                    }
                } else {
                    log.warn("证书回填失败（{}）：{} {}", doctorName, bound.bizCode(), bound.message());
                }
            }
        }
        return true;
    }

    /** 取该医生任一证书的生效状态（1=有效）。 */
    private int certStatusOf(JsonNode records) {
        if (records == null) {
            return -1;
        }
        for (JsonNode n : records) {
            if (n.path("certStatus").asInt(-1) == 1) {
                return 1;
            }
        }
        return -1;
    }

    /**
     * 把系统下发的初始 PIN 换成本人 PIN：HIS 拒绝用初始口令签名（全网已知，等于没有二次确认）。
     * 已经换过的会报「PIN 错误」，按已就绪处理。
     *
     * <p>[封印 2026-11-29] 现由 {@link #CHANGE_PIN_ENABLED} 关闭：PIN 统一在库里处理，仿真不再换 PIN。
     */
    public boolean ensurePin(RoleSession doctor, String oldPin, String newPin) {
        return ensurePin(doctor, newPin, java.util.List.of(oldPin));
    }

    /**
     * 统一 PIN 时按候选旧 PIN 逐个试：HIS 只认本人当前 PIN，换过一次以后
     * 「123456」必然报错，不能把它当成「已就绪」糊过去（那样新 PIN 永远落不下去）。
     */
    public boolean ensurePin(RoleSession doctor, String newPin, java.util.List<String> oldPinCandidates) {
        if (doctor == null) {
            return false;
        }
        // [封印 2026-11-29] 开关关闭时直接返回，绝不碰 /emr/signCert/changePin
        if (!CHANGE_PIN_ENABLED) {
            log.debug("改 PIN 已封印，跳过：{}", doctor.realName());
            return false;
        }
        String lastMessage = "";
        for (String oldPin : oldPinCandidates) {
            if (oldPin == null || oldPin.isBlank() || oldPin.equals(newPin)) {
                continue;
            }
            ObjectNode body = http.mapper().createObjectNode();
            body.put("oldPin", oldPin);
            body.put("newPin", newPin);
            CallResult r = http.post("/emr/signCert/changePin", doctor.token(), body.toString());
            if (r.bizCode() == 200) {
                log.info("已将 {} 的签名 PIN 设为 {}", doctor.realName(), newPin);
                return true;
            }
            lastMessage = r.message();
            if (lastMessage != null && lastMessage.contains("不能与")) {
                // 新 PIN 与当前一致：已经是目标状态
                return true;
            }
            if (lastMessage != null && (lastMessage.contains("PIN 错误")
                    || lastMessage.contains("当前签名 PIN 不正确"))) {
                continue;
            }
            break;
        }
        if (lastMessage != null && (lastMessage.contains("PIN 错误")
                || lastMessage.contains("当前签名 PIN 不正确"))) {
            log.warn("{} 的签名 PIN 未知，未能设为 {}；如需轮换请把旧 PIN 填进 cs-sim.journey.previous-sign-pin",
                    doctor.realName(), newPin);
            return false;
        }
        log.warn("设置签名 PIN 失败（{}）：{}", doctor.realName(), lastMessage);
        return false;
    }

    private JsonNode listCerts(RoleSession itadmin, long doctorId) {        CallResult page = http.get("/emr/signCert/listPage?empId=" + doctorId + "&pageNum=1&pageSize=10",
                itadmin.token());
        if (page.bizCode() != 200) {
            log.warn("查签名证书失败：{} {}", page.bizCode(), page.message());
            return null;
        }
        return page.data().path("records");
    }
}
