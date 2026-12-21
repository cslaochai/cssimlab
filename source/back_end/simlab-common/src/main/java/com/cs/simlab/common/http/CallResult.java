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
        // 只要拿到了 HTTP 响应就算传输成功：403/500 是被测系统的回答，不是造数机连不上。
        // 之前把 4xx/5xx 记成 httpError，权限问题会被误判成「网络不通」，排查方向直接跑偏。
        return httpStatus != 0;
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

    /**
     * 失败分类（{@link FailurePolicy}）：调用方据此决定「退避重试 / 换人 / 放下」，
     * 而不是看见不是 200 就原样再发一遍。成功返回 {@link FailureKind#OK}。
     */
    public FailureKind kind() {
        return FailurePolicy.classify(this);
    }

    /** 这次调用是否算「成功」（业务 200，或对方明确说已经做过了）。 */
    public boolean succeeded() {
        FailureKind k = kind();
        return k == FailureKind.OK || k == FailureKind.DUPLICATE;
    }

    public JsonNode data() {
        return body == null ? com.fasterxml.jackson.databind.node.MissingNode.getInstance() : body.path("data");
    }
}
