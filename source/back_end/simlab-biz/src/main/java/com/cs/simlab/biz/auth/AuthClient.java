package com.cs.simlab.biz.auth;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * 登录与切岗。
 *
 * <p>登录只做一次；后续所有请求复用该 token。每轮重新登录是压测里最常见的失真来源：
 * 登录要查库、加密、签发 JWT、写登录日志，比业务请求本身还重，会把 TPS 压到只有登录的水平。
 */
public final class AuthClient {

    private final JsonHttp http;
    private final ObjectMapper mapper = new ObjectMapper();

    public AuthClient(JsonHttp http) {
        this.http = http;
    }

    public Session login(String username, String password) {
        CallResult pk = http.get("/auth/publicKey", null);
        requireOk(pk, "取登录公钥");
        String publicKey = pk.data().path("publicKey").asText();
        if (publicKey.isBlank()) {
            throw new IllegalStateException("服务端未返回 SM2 公钥");
        }

        ObjectNode body = mapper.createObjectNode();
        body.put("username", username);
        body.put("password", Sm2Encryptor.encryptHex(password, publicKey));
        body.put("roleCode", "");

        CallResult login = http.post("/auth/login", null, body.toString());
        requireOk(login, "登录");
        return new Session(login.data().path("token").asText(), login.data().path("currentRole").asText(), -1);
    }

    public Session switchPost(String token, String roleCode, long deptId) {
        ObjectNode body = mapper.createObjectNode();
        body.put("roleCode", roleCode);
        body.put("deptId", deptId);

        CallResult r = http.post("/auth/switchPost", token, body.toString());
        requireOk(r, "切换岗位 " + roleCode + "@" + deptId);
        return new Session(r.data().path("token").asText(), roleCode, deptId);
    }

    /** 该账号名下当前生效的岗位清单，用于「不配 posts 就自动全建」。 */
    public List<PostRef> postList(String token) {
        CallResult r = http.get("/auth/postList", token);
        requireOk(r, "取岗位列表");
        List<PostRef> out = new ArrayList<>();
        for (JsonNode n : r.data()) {
            String roleCode = n.path("roleCode").asText("");
            long deptId = n.path("deptId").asLong(-1);
            if (!roleCode.isBlank() && deptId > 0) {
                out.add(new PostRef(roleCode, deptId));
            }
        }
        return out;
    }

    private void requireOk(CallResult r, String action) {
        if (!r.transportOk()) {
            throw new IllegalStateException(action + " 失败：HTTP " + r.httpStatus() + " " + r.message());
        }
        if (r.bizCode() != 200) {
            throw new IllegalStateException(action + " 失败：code=" + r.bizCode() + " " + r.message());
        }
    }

    public record PostRef(String roleCode, long deptId) {
    }
}
