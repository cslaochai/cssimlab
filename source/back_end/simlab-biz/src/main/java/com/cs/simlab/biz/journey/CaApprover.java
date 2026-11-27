package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.auth.Sm2Encryptor;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CA 认证中心的「虚拟审核员 / 操作员」：把 HIS 提交的医生签名证书申请单走完 审核 → 签发。
 *
 * <p>为什么必须有这一步：CA 对外 API 只开 apply / cancel / revoke，审批与签发只在管理端；
 * 且 GM/T 0034 §5.2.2 要求审核人不得与提交人同一人、签发与审核分离。HIS 提交后单子停在
 * PENDING，没人批就永远不签发，审方 / 发药 / 检验记账全部报「尚未完成 CA 签发」。
 *
 * <p>按 CA 上真实存在的账号登录（口令走 SM2 密文，与 CA 前端同口径）：
 * 审核员从「我的待办」认领被指派给自己的单并批准，操作员再按批准快照签发；
 * CA 签发后主动推送 HIS，HIS 校验证书公钥一致后回填生效。
 *
 * <p>待审单由 CA 按「当前待审积压最少」自动分派给某个审核员，所以这里配置全部审核员，
 * 逐个登录尝试认领——不是自己的单既看不到也批不了（服务端硬校验登录人 == 被指派人）。
 * 任何一步失败只记日志，不挡门诊链路。
 */
public final class CaApprover {

    private static final Logger log = LoggerFactory.getLogger(CaApprover.class);

    private static final String PATH_APPLICATIONS_APPROVE = "/admin/applications/approve";
    private static final String PATH_APPLICATIONS_ISSUE = "/admin/applications/issue";
    private static final String PATH_WORKFLOW_TODO = "/admin/workflows/todo";
    private static final String PATH_CERTS_PAGE = "/admin/certs/page";
    private static final String PATH_CERT_PEM = "/admin/certs/cert-pem";

    private final JsonHttp ca;
    private final List<Account> approvers;
    private final Account operator;
    /** 每张单「审核 + 签发」之间的最小间隔：CA 每张单要推 HIS 两次，HIS 回调限流 30 次/分钟/IP。 */
    private final long intervalMs;

    /** 账号 → token：登录一次复用，失败即清掉下次重登。 */
    private final Map<String, String> tokens = new ConcurrentHashMap<>();

    public CaApprover(String baseUrl, List<String> approverAccounts, String operatorAccount, long intervalMs) {
        this.ca = new JsonHttp(baseUrl);
        this.intervalMs = intervalMs <= 0 ? 4500 : intervalMs;
        this.approvers = new ArrayList<>();
        if (approverAccounts != null) {
            for (String raw : approverAccounts) {
                Account account = Account.parse(raw);
                if (account != null) {
                    approvers.add(account);
                }
            }
        }
        this.operator = Account.parse(operatorAccount);
    }

    /** 审核（找不到待审就跳过）→ 签发；返回申请单是否已走到签发。 */
    public boolean approveAndIssue(String applyNo) {
        if (applyNo == null || applyNo.isBlank()) {
            return false;
        }
        if (approvers.isEmpty() || operator == null) {
            log.warn("CA 审批账号未配置，申请单 {} 留在待审核（可在 CA 后台人工审批）", applyNo);
            return false;
        }
        try {
            approve(applyNo);
            boolean done = issue(applyNo);
            if (done) {
                // HIS 的 CA 回调限流 30 次/分钟/IP，一张单两次推送 → 每张间隔 ≥4s 才安全
                Thread.sleep(intervalMs);
            }
            return done;
        } catch (Exception e) {
            log.warn("CA 审批签发失败（applyNo={}）：{}", applyNo, e.toString());
            return false;
        }
    }

    /**
     * 已签发但 HIS 没回填时（CA 推送被 HIS 限流挡掉）的补救：从 CA 取这张证书的 PEM，
     * 交给 HIS 走「线下回填」通道。HIS 会校验证书公钥与本地密钥对一致，取错证书也写不进去。
     *
     * @param subjectCn 证书持有人姓名（= 医生姓名）
     * @return 证书 PEM；取不到返回 null
     */
    public String issuedPem(String subjectCn) {
        if (subjectCn == null || subjectCn.isBlank() || operator == null) {
            return null;
        }
        try {
            String token = token(operator);
            ObjectNode query = ca.mapper().createObjectNode();
            query.put("pageNo", 1);
            query.put("pageSize", 10);
            query.put("keyword", subjectCn);
            query.put("certType", "CLIENT");
            query.put("status", "VALID");
            CallResult page = ca.post(PATH_CERTS_PAGE, token, query.toString());
            if (page.bizCode() != 200 || page.data() == null) {
                tokens.remove(operator.username);
                log.warn("CA 证书列表查询失败（{}）：{} {}", subjectCn, page.bizCode(), page.message());
                return null;
            }
            long certId = 0;
            for (JsonNode row : page.data().path("records")) {
                if (subjectCn.equals(row.path("subjectCn").asText(""))) {
                    certId = row.path("id").asLong();
                    break; // 列表按签发时间倒序，取最新一张
                }
            }
            if (certId <= 0) {
                log.info("CA 上没有 {} 的有效证书，跳过回填", subjectCn);
                return null;
            }
            ObjectNode body = ca.mapper().createObjectNode();
            body.put("id", certId);
            CallResult pem = ca.post(PATH_CERT_PEM, token, body.toString());
            // cert-pem 直接返回 PEM 文本，不是 Result 包装，只能从原始响应体取
            String text = pem.raw();
            return pem.httpStatus() == 200 && text != null && text.contains("BEGIN CERTIFICATE") ? text : null;
        } catch (Exception e) {
            log.warn("取 CA 证书 PEM 失败（{}）：{}", subjectCn, e.toString());
            return null;
        }
    }

    /**
     * 审核：逐个审核员查「我的待办」，谁的待办里有这张单就由谁批。
     * 找不到说明已被批过或已被别人领走，静默跳过，交给签发环节判断。
     */
    private void approve(String applyNo) {
        for (Account approver : approvers) {
            JsonNode item = findPending(approver, applyNo);
            if (item == null) {
                continue;
            }
            ObjectNode body = ca.mapper().createObjectNode();
            body.put("id", item.path("bizId").asLong());
            body.put("companyUscc", item.path("companyUscc").asText(""));
            body.put("comment", "仿真器自动审批：申请人身份与公钥由 HIS 受理时已核验，审核与提交分离");
            CallResult r = ca.post(PATH_APPLICATIONS_APPROVE, token(approver), body.toString());
            if (r.bizCode() == 200) {
                log.info("CA 审核通过：{} {}", applyNo, item.path("applicantName").asText(""));
                return;
            }
            // 403/401 多半是 token 过期或越权：清掉 token，下一轮重登再试
            tokens.remove(approver.username);
            log.warn("CA 审核未通过（applyNo={}, 审核员={}）：{} {}", applyNo, approver.username,
                    r.bizCode(), r.message());
        }
    }

    /** 签发：操作员待办里找到这张已批准的单，按批准快照签发（证书 PEM 由 CA 推送回 HIS 回填）。 */
    private boolean issue(String applyNo) {
        JsonNode item = findPending(operator, applyNo);
        if (item == null) {
            log.info("CA 待办里没有可签发的申请单 {}（可能已签发或仍在审核）", applyNo);
            return false;
        }
        ObjectNode body = ca.mapper().createObjectNode();
        body.put("id", item.path("bizId").asLong());
        body.put("companyUscc", item.path("companyUscc").asText(""));
        CallResult r = ca.post(PATH_APPLICATIONS_ISSUE, token(operator), body.toString());
        if (r.bizCode() == 200) {
            log.info("CA 已签发：{}（{}）", applyNo, item.path("applicantName").asText(""));
            return true;
        }
        tokens.remove(operator.username);
        log.warn("CA 签发失败（applyNo={}, 操作员={}）：{} {}", applyNo, operator.username,
                r.bizCode(), r.message());
        return false;
    }

    /** 在我的待办里按申请单号定位（bizType 固定 CERT_APPLICATION）。 */
    private JsonNode findPending(Account account, String applyNo) {
        CallResult r = ca.post(PATH_WORKFLOW_TODO, token(account), "{}");
        if (r.bizCode() != 200 || r.data() == null) {
            tokens.remove(account.username);
            log.warn("CA 待办查询失败（{}）：{} {}", account.username, r.bizCode(), r.message());
            return null;
        }
        for (JsonNode item : r.data().path("pending")) {
            if ("CERT_APPLICATION".equals(item.path("bizType").asText())
                    && applyNo.equals(item.path("bizNo").asText(""))) {
                return item;
            }
        }
        return null;
    }

    private String token(Account account) {
        return tokens.computeIfAbsent(account.username, k -> login(account));
    }

    /** CA 登录：/auth/publicKey 取 SM2 公钥 → 口令加密 → /auth/login 换 token。 */
    private String login(Account account) {
        CallResult pk = ca.get("/auth/publicKey", null);
        if (pk.bizCode() != 200) {
            throw new IllegalStateException("取 CA 登录公钥失败：" + pk.message());
        }
        String publicKey = pk.data().path("publicKey").asText("");
        if (publicKey.isBlank()) {
            throw new IllegalStateException("CA 未返回 SM2 公钥");
        }
        ObjectNode body = ca.mapper().createObjectNode();
        body.put("username", account.username);
        // CA 的登录 DTO 字段名是 passwordCipher（HIS 那边叫 password），密文口径一致：C1C3C2 不带 04 前缀
        body.put("passwordCipher", Sm2Encryptor.encryptHex(account.password, publicKey));
        CallResult r = ca.post("/auth/login", null, body.toString());
        if (r.bizCode() != 200) {
            throw new IllegalStateException("CA 登录失败（" + account.username + "）：" + r.message());
        }
        return r.data().path("token").asText("");
    }

    /** 配置项格式：{@code 账号:口令}。 */
    private record Account(String username, String password) {

        static Account parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            String s = raw.trim();
            int at = s.indexOf(':');
            if (at <= 0 || at == s.length() - 1) {
                return null;
            }
            return new Account(s.substring(0, at).trim(), s.substring(at + 1).trim());
        }
    }
}
