package com.cs.simlab.common.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 虚拟线程 HTTP 客户端。
 *
 * <p>用 Java 21 的虚拟线程而不是固定线程池：压测时线程数量和并发数一一对应，
 * 平台线程超过几百就开始吃内存和上下文切换，虚拟线程几千并发也没压力。
 * {@code HttpClient.send} 是阻塞 API，在虚拟线程里阻塞不占平台线程，这是这套组合能用的前提。
 */
public class JsonHttp implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(JsonHttp.class);

    private final HttpClient client;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final String baseUrl;

    /**
     * 整机熔断：HIS 连不上（连接被拒、超时、DNS 失败）时，30 秒内不再发请求。
     *
     * <p>仿真巡检是死循环（10 秒一轮的手术室、3 分钟一轮的体检、每 3 秒一次的建档链），
     * HIS 一停就变成几百个线程同时撞一个连不上的端口，日志刷成一片 WARN，真正的异常看不见。
     * 这里在客户端收口：连接层失败记一次，冷却期内直接返回同一个失败结果。
     * 冷却到期放一个探测请求——通了就清账，还是不通就再关 30 秒，就是半开。
     *
     * <p>只对「连不上」熔断；HTTP 5xx 是单个接口的问题，不该拖垮整个仿真。
     */
    private static final FailureGuard HOST_GUARD = new FailureGuard("HIS");
    private static final String HOST_KEY = "his-host";

    public JsonHttp(String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .executor(executor)
                .build();
    }

    public ObjectMapper mapper() {
        return mapper;
    }

    public CallResult post(String path, String token, String body) {
        HttpRequest.Builder b = request(path, token)
                // 不带 charset：有个别接口按 application/json 精确匹配媒体类型，带参数会 415
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body == null ? "{}" : body, StandardCharsets.UTF_8));
        return send(b.build());
    }

    /**
     * 带自定义请求头的 POST：个别接口要求额外的运营说明头（如 X-Ops-Reason），
     * 头值只能是 ASCII，中文会直接被 JDK 拒发。
     */
    public CallResult post(String path, String token, String body, String headerName, String headerValue) {
        HttpRequest.Builder b = request(path, token)
                .header("Content-Type", "application/json")
                .header(headerName, headerValue)
                .POST(HttpRequest.BodyPublishers.ofString(body == null ? "{}" : body, StandardCharsets.UTF_8));
        return send(b.build());
    }

    /**
     * 表单 POST：开放平台网关（下单/付款/退款）按 form 收参，发 JSON 会直接 415。
     */
    public CallResult postForm(String path, String form) {
        HttpRequest.Builder b = request(path, null)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form == null ? "" : form, StandardCharsets.UTF_8));
        return send(b.build());
    }

    public CallResult get(String path, String token) {
        HttpRequest.Builder b = request(path, token).GET();
        return send(b.build());
    }

    private HttpRequest.Builder request(String path, String token) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(20))
                .header("Accept", "application/json");
        if (token != null && !token.isBlank()) {
            b.header("Authorization", "Bearer " + token);
        }
        return b;
    }

    private CallResult send(HttpRequest request) {
        if (HOST_GUARD.blocked(HOST_KEY)) {
            long left = HOST_GUARD.remainingSeconds(HOST_KEY);
            return new CallResult(0, "HIS 不可达，熔断中跳过本次请求（剩余 " + left + " 秒）", null, 0);
        }
        long t0 = System.nanoTime();
        try {
            HttpResponse<String> resp = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long ms = (System.nanoTime() - t0) / 1_000_000;
            JsonNode node = null;
            try {
                node = mapper.readTree(resp.body());
            } catch (IOException ignored) {
                // 非 JSON 响应（网关错误页等）保留原始文本即可
            }
            // 有响应就说明 HIS 活着：哪怕这个接口报错，也不该熔断整个仿真
            HOST_GUARD.clear(HOST_KEY);
            return new CallResult(resp.statusCode(), resp.body(), node, ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            long ms = (System.nanoTime() - t0) / 1_000_000;
            return new CallResult(0, "interrupted", null, ms);
        } catch (Exception e) {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            String msg = e.getClass().getSimpleName() + ": " + e.getMessage();
            boolean first = HOST_GUARD.record(HOST_KEY, FailureKind.TRANSPORT, msg);
            if (first) {
                log.warn("HIS 连不上，{} 秒内不再发请求（后续同类失败静默）：{}", FailurePolicy.cooldownSeconds(FailureKind.TRANSPORT), msg);
            }
            return new CallResult(0, msg, null, ms);
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
