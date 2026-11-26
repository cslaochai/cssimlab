package com.cs.simlab.common.http;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 一次 HTTP 调用的结果。
 *
 * <p>{@code httpStatus == 0} 表示压根没拿到响应（连接超时 / 拒绝），与「HTTP 500」区分开：
 * 前者是造数机自身或网络问题，后者是被测系统问题，处置方式完全不同。
 */
public record CallResult(int httpStatus, String raw, JsonNode body, long elapsedMs) {

    public boolean transportOk() {
        return httpStatus >= 200 && httpStatus < 400;
    }

    public int bizCode() {
        return body == null ? -1 : body.path("code").asInt(-1);
    }

    public String message() {
        if (body == null) {
            return raw;
        }
        return body.path("message").asText(raw);
    }

    public JsonNode data() {
        return body == null ? com.fasterxml.jackson.databind.node.MissingNode.getInstance() : body.path("data");
    }
}
