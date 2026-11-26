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

    private final JsonHttp http;
    private final String pin;

    public CertSeeder(JsonHttp http, String pin) {
        this.http = http;
        this.pin = pin == null || pin.isBlank() ? "123456" : pin;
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
            certId = n.path("id").asLong();
            if (n.path("certStatus").asInt(-1) == 1) {
                return true;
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
        log.info("已提交医生 {} 的签名证书 CA 申请（certId={}），CA 审核签发后自动回填", doctorName, certId);
        return true;
    }

    /**
     * 把系统下发的初始 PIN 换成本人 PIN：HIS 拒绝用初始口令签名（全网已知，等于没有二次确认）。
     * 已经换过的会报「PIN 错误」，按已就绪处理。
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
