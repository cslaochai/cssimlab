package com.cs.simlab.common.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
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
 *
 * <h3>为什么全进程共用一个 HttpClient</h3>
 * 仿真侧 30 多个 service 各自 {@code new JsonHttp(...)}。每个 HttpClient 自带一套连接池，
 * 各池的空闲 keep-alive 连接互不可见；池越多，进程对 HIS 持有的空闲连接越多，
 * 撞上「服务端已关、客户端以为还活着」的概率越高。共用一个池把这件事收敛到一处。
 *
 * <h3>死连接：为什么会出现 "header parser received no bytes"</h3>
 * JDK HttpClient 默认认为空闲连接还能复用 1200 秒，而 Tomcat 的 keepAliveTimeout 只有 20 秒。
 * 连接在服务端早就关了，客户端取出来发请求，一个字节都收不到就断，抛
 * {@code IOException: HTTP/1.1 header parser received no bytes}。
 * 这不是 HIS 挂了，换一条新连接就能成功，所以 {@link #send} 会重试一次并且<b>不计入熔断</b>——
 * 早先的实现把任何传输异常都记进全局熔断键，一次死连接就让 30 秒内全部并发都拿到
 * 「HIS 不可达」，一次抖动被放大成两百多条失败记录（实测 11 次真实触发 → 2416 条失败）。
 * 同时在类初始化里把 {@code jdk.httpclient.keepalive.timeout} 压到服务端保活之下，从源头减少这个窗口。
 */
public class JsonHttp implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(JsonHttp.class);

    /** JDK 客户端空闲连接保活时长（秒），必须短于服务端 keepAliveTimeout，否则必然复用死连接。 */
    private static final String KEEPALIVE_PROP = "jdk.httpclient.keepalive.timeout";

    private static final ExecutorService SHARED_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    private static final HttpClient SHARED_CLIENT;

    /**
     * 整机熔断：HIS 真连不上（连接被拒、连不上）时，30 秒内不再发请求。
     *
     * <p>仿真巡检是死循环（10 秒一轮的手术室、3 分钟一轮的体检、每 3 秒一次的建档链），
     * HIS 一停就变成几百个线程同时撞一个连不上的端口，日志刷成一片 WARN，真正的异常看不见。
     * 只有「连不上」才熔断：读超时和死连接重试都不记，HIS 慢不等于 HIS 没了。
     */
    private static final FailureGuard HOST_GUARD = new FailureGuard("HIS");
    private static final String HOST_KEY = "his-host";

    /**
     * 单请求上限。普通读接口 2 秒内就回，但「报告审核 / 定稿签发」这类带 CA 签名 + PDF 落盘的接口
     * 实测要 15~25 秒（签名域另起 REQUIRES_NEW 事务、PDF 走文件落盘），15 秒会把已经签成功的审核判超时，
     * 于是同一单被反复重投。放宽到 90 秒：超时只用于掐掉真正挂死的请求，不再误伤签名链路。
     */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    static {
        // 客户端要比服务端先放弃空闲连接。属性只在首次建池前生效，这里抢在 SHARED_CLIENT 之前设。
        if (System.getProperty(KEEPALIVE_PROP) == null) {
            System.setProperty(KEEPALIVE_PROP, "10");
        }
        SHARED_CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).executor(SHARED_EXECUTOR).build();
    }

    private final ObjectMapper mapper = new ObjectMapper();
    private final String baseUrl;

    public JsonHttp(String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    public ObjectMapper mapper() {
        return mapper;
    }

    public CallResult post(String path, String token, String body) {
        CallResult fromDb = readFromDb(path, token, body);
        if (fromDb != null) {
            return fromDb;
        }
        HttpRequest.Builder b = request(path, token)
                // 不带 charset：有个别接口按 application/json 精确匹配媒体类型，带参数会 415
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body == null ? "{}" : body, StandardCharsets.UTF_8));
        return send(b.build());
    }

    /**
     * POST 形态的读取（HIS 复杂查询）：先问库直读委托，不接管才真发请求。
     *
     * <p>写路径不认领，所以这里放行是安全的：委托只认「读接口」的路径，认不出的原样走 HTTP。
     */
    private CallResult readFromDb(String path, String token, String body) {
        ReadDelegator delegator = readDelegator;
        if (delegator == null) {
            return null;
        }
        try {
            return delegator.readPost(path, token, body);
        } catch (RuntimeException e) {
            // 库读失败不阻断业务：退回接口读，口径与接口返回一致
            log.warn("库直读(POST) {} 失败，退回接口：{}", path, e.getMessage());
            return null;
        }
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

    /**
     * 读 HIS 的库直读委托（全进程一个）。
     *
     * <p>仿真里 40 多个 service 各自 {@code new JsonHttp(...)}，逐个注入实例不现实，
     * 所以放在类级：装配层注册一次，所有实例的 {@link #get} 都先问它。它只接管「有表可读」的路径，
     * 认不出的路径原样走 HTTP。
     */
    private static volatile ReadDelegator readDelegator;

    /** 注册库直读委托；传 null 恢复全部走接口。 */
    public static void setReadDelegator(ReadDelegator delegator) {
        readDelegator = delegator;
    }

    public CallResult get(String path, String token) {
        ReadDelegator delegator = readDelegator;
        if (delegator != null) {
            try {
                CallResult fromDb = delegator.read(path, token);
                if (fromDb != null) {
                    return fromDb;
                }
            } catch (RuntimeException e) {
                // 库读失败不阻断业务：退回接口读，口径与接口返回一致
                log.warn("库直读 {} 失败，退回接口：{}", path, e.getMessage());
            }
        }
        HttpRequest.Builder b = request(path, token).GET();
        return send(b.build());
    }

    /**
     * DELETE：走真实接口撤一条业务记录（排班撤班等）。
     *
     * <p>不做库直读委派——删是写操作，{@link ReadDelegator} 只接 read。
     */
    public CallResult delete(String path, String token) {
        HttpRequest.Builder b = request(path, token).DELETE();
        return send(b.build());
    }

    private HttpRequest.Builder request(String path, String token) {        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(REQUEST_TIMEOUT).header("Accept", "application/json");
        if (token != null && !token.isBlank()) {
            b.header("Authorization", "Bearer " + token);
        }
        return b;
    }

    /** 一次发送的结果与原始异常（异常只在这里消费，CallResult 对外形状不变）。 */
    private record Attempt(CallResult result, Throwable error) {
    }

    private CallResult send(HttpRequest request) {
        long blockedLeft = HOST_GUARD.remainingSeconds(HOST_KEY);
        if (HOST_GUARD.blocked(HOST_KEY)) {
            return new CallResult(0, "HIS 不可达，熔断中跳过本次请求（剩余 " + blockedLeft + " 秒）", null, 0);
        }
        Attempt first = attempt(request);
        if (first.error() == null) {
            return first.result();
        }
        if (staleConnection(first.error())) {
            // 取到的是服务端已关闭的空闲连接：换新连接再来一次，这次失败不算 HIS 的账
            Attempt again = attempt(request);
            if (again.error() == null) {
                return again.result();
            }
            if (staleConnection(again.error())) {
                return new CallResult(0, again.result().message() + "（新连接仍被断开）", null, again.result().elapsedMs());
            }
            return again.result();
        }
        return first.result();
    }

    private Attempt attempt(HttpRequest request) {
        long t0 = System.nanoTime();
        try {
            HttpResponse<String> resp = SHARED_CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long ms = (System.nanoTime() - t0) / 1_000_000;
            JsonNode node = null;
            try {
                node = mapper.readTree(resp.body());
            } catch (IOException ignored) {
                // 非 JSON 响应（网关错误页等）保留原始文本即可
            }
            // 有响应就说明 HIS 活着：哪怕这个接口报错，也不该熔断整个仿真
            HOST_GUARD.clear(HOST_KEY);
            return new Attempt(new CallResult(resp.statusCode(), resp.body(), node, ms), null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            long ms = (System.nanoTime() - t0) / 1_000_000;
            return new Attempt(new CallResult(0, "interrupted", null, ms), e);
        } catch (Exception e) {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            String msg = e.getClass().getSimpleName() + ": " + e.getMessage();
            // 只有「真连不上」进熔断；读超时说明 HIS 活着只是慢，死连接说明是客户端复用的锅
            if (unreachable(e)) {
                boolean first = HOST_GUARD.record(HOST_KEY, FailureKind.TRANSPORT, msg);
                if (first) {
                    log.warn("HIS 连不上，{} 秒内不再发请求（后续同类失败静默）：{}", FailurePolicy.cooldownSeconds(FailureKind.TRANSPORT), msg);
                }
            }
            return new Attempt(new CallResult(0, msg, null, ms), e);
        }
    }

    /** 真连不上：端口拒绝、地址不可达、连接握手超时。只有这类才值得让整个仿真暂停。 */
    private static boolean unreachable(Throwable e) {
        if (e instanceof HttpConnectTimeoutException || e instanceof ConnectException) {
            return true;
        }
        String m = e == null ? "" : String.valueOf(e.getMessage());
        return m.contains("Connection refused") || m.contains("No route to host") || m.contains("Network is unreachable");
    }

    /**
     * 服务端先关的空闲连接：请求一个字节都没收到就断了。
     *
     * <p>换新连接能恢复，所以在 {@link #send} 里重试一次并且不记熔断。
     */
    private static boolean staleConnection(Throwable e) {
        if (!(e instanceof IOException) || unreachable(e)) {
            return false;
        }
        String m = String.valueOf(e.getMessage());
        return m.contains("header parser received no bytes") || m.contains("EOF reached") || m.contains("Connection reset") || m.contains("connection was closed");
    }

    @Override
    public void close() {
        // HttpClient 与虚拟线程执行器全进程共享，不能随单个 service 关闭；
        // 进程退出时随之释放。
    }
}
