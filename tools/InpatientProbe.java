import org.bouncycastle.asn1.gm.GMNamedCurves;
import org.bouncycastle.asn1.x9.X9ECParameters;
import org.bouncycastle.crypto.engines.SM2Engine;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.crypto.params.ParametersWithRandom;
import org.bouncycastle.math.ec.ECPoint;
import org.bouncycastle.util.encoders.Hex;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 住院链路接口探针：登录（SM2 加密口令）后逐条打接口，按「路由在不在 / 有没有权限 / 参数拒不拒」分类。
 * 用法：java -cp bcprov.jar InpatientProbe.java http://127.0.0.1:8081 report.txt
 */
public class InpatientProbe {

    private static final X9ECParameters X9 = GMNamedCurves.getByName("sm2p256v1");
    private static final ECDomainParameters DOMAIN =
            new ECDomainParameters(X9.getCurve(), X9.getG(), X9.getN(), X9.getH());
    private static final SecureRandom RANDOM = new SecureRandom();

    private static String base;
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();

    private record Resp(int http, String body) {
    }

    private record Probe(String role, String label, String method, String path, String body) {
    }

    public static void main(String[] args) throws Exception {
        base = args.length > 0 ? args[0] : "http://127.0.0.1:8081";
        String outFile = args.length > 1 ? args[1] : "inpatient-probe.txt";

        Map<String, String> accounts = new LinkedHashMap<>();
        accounts.put("admin", "admin");
        accounts.put("respdoc", "luoherui");
        accounts.put("doctor", "wangyong");
        accounts.put("cashier", "fengxuejing");
        accounts.put("nurse1", "caitong");
        accounts.put("nurse2", "liming");
        accounts.put("pharmacist", "yangsufen");

        StringBuilder sb = new StringBuilder();
        sb.append("BASE ").append(base).append('\n');

        Map<String, String> tokens = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : accounts.entrySet()) {
            String token = login(e.getValue());
            tokens.put(e.getKey(), token);
            sb.append("LOGIN ").append(e.getKey()).append('(').append(e.getValue()).append(") -> ")
                    .append(token == null ? "FAILED " + lastLoginDebug : "ok " + token.substring(0, Math.min(16, token.length())) + "...")
                    .append('\n');
        }

        StringBuilder tokensDump = new StringBuilder();
        for (Map.Entry<String, String> t : tokens.entrySet()) {
            if (t.getValue() != null) tokensDump.append(t.getKey()).append('\t').append(t.getValue()).append('\n');
        }
        Files.writeString(Path.of(outFile + ".tokens"), tokensDump.toString(), StandardCharsets.UTF_8);
        if (args.length > 2 && "login-only".equals(args[2])) {
            System.out.println("login-only, tokens written");
            return;
        }

        List<Probe> probes = new ArrayList<>();
        // 住院患者与床位
        probes.add(new Probe("respdoc", "在院患者分页", "GET", "/api/patient/inpatient/listPage?admitStatus=1&pageNum=1&pageSize=1", null));
        probes.add(new Probe("respdoc", "病区列表", "GET", "/api/patient/inpatient/ward/list", null));
        probes.add(new Probe("respdoc", "床位列表", "GET", "/api/patient/inpatient/bed/list?wardId=1&bedStatus=1", null));
        // 医嘱与计费
        probes.add(new Probe("respdoc", "医嘱分页", "GET",
                "/api/patient/inpatient/order/listPage?pageNum=1&pageSize=1", null));
        probes.add(new Probe("respdoc", "开立医嘱", "POST", "/api/patient/inpatient/order/save", "{}"));
        probes.add(new Probe("nurse1", "护士校对", "POST", "/api/patient/inpatient/order/verify", "{}"));
        probes.add(new Probe("nurse1", "待执行队列", "GET",
                "/api/patient/inpatient/order/execPendingList?pageNum=1&pageSize=1", null));
        probes.add(new Probe("nurse1", "执行并计费", "POST", "/api/patient/inpatient/order/exec/complete", "{}"));
        // 出院带药
        probes.add(new Probe("respdoc", "带药开立", "POST", "/api/patient/dischargeDrug/upsert", "{}"));
        probes.add(new Probe("pharmacist", "带药发药", "POST", "/api/patient/dischargeDrug/dispense", "{}"));
        // 账务
        probes.add(new Probe("cashier", "预交金余额", "GET",
                "/api/charge/inpatient/account/prepay/balance?admissionId=1", null));
        probes.add(new Probe("cashier", "收预交金", "POST", "/api/charge/inpatient/account/prepay/save", "{}"));
        probes.add(new Probe("cashier", "住院日清单", "GET",
                "/api/charge/inpatient/account/dailyBill?admissionId=1", null));
        probes.add(new Probe("cashier", "结算试算", "GET",
                "/api/charge/inpatient/account/settlement/preview?admissionId=1", null));
        probes.add(new Probe("cashier", "出院结算", "POST",
                "/api/charge/inpatient/account/settlement/settle", "{}"));
        probes.add(new Probe("cashier", "住院账务概览", "GET",
                "/api/charge/inpatient/account/summary?admissionId=1", null));
        probes.add(new Probe("cashier", "欠费策略", "GET", "/api/charge/inpatient/arrears/policy", null));
        // 出院与病案
        probes.add(new Probe("respdoc", "办理出院", "POST", "/api/patient/inpatient/discharge", "{}"));
        probes.add(new Probe("respdoc", "病案首页", "GET",
                "/api/patient/inpatient/record/page?admissionId=1", null));
        probes.add(new Probe("admin", "DRG 报表", "GET", "/api/report/drg/list?pageNum=1&pageSize=1", null));

        for (Probe p : probes) {
            String token = tokens.get(p.role());
            if (token == null) {
                sb.append("SKIP\t").append(p.role()).append('\t').append(p.label()).append("\tno-token\n");
                continue;
            }
            String verdict;
            int http;
            String biz;
            String msg;
            try {
                Resp r = send(p.method(), p.path(), token, p.body());
                http = r.http();
                biz = field(r.body(), "code");
                msg = field(r.body(), "message");
                verdict = classify(http, biz);
            } catch (Exception ex) {
                http = -1;
                biz = "";
                msg = ex.getClass().getSimpleName() + " " + String.valueOf(ex.getMessage());
                verdict = "NET";
            }
            sb.append(verdict).append('\t').append(p.role()).append('\t').append(p.label())
                    .append('\t').append(p.method()).append(' ').append(p.path())
                    .append("\thttp=").append(http).append(" biz=").append(biz)
                    .append("\t").append(clip(msg, 90)).append('\n');
        }

        Files.writeString(Path.of(outFile), sb.toString(), StandardCharsets.UTF_8);
        System.out.println("written " + outFile + " probes=" + probes.size());
    }

    private static String classify(int http, String biz) {
        if ("403".equals(biz) || http == 403 || http == 401) return "AUTH";
        if (http == 404 || "404".equals(biz)) return "GAP";
        if (http == 200 && "200".equals(biz)) return "OK";
        if (http == 200) return "REJECT";       // 路由存在，参数/业务校验拒绝
        if (http == 400) return "REJECT";
        return "OTHER";
    }

    private static String clip(String s, int n) {
        if (s == null) return "";
        s = s.replace('\n', ' ').replace('\t', ' ');
        return s.length() <= n ? s : s.substring(0, n);
    }

    /** 从 JSON 里抠一个顶层字段，避免为一个探针引 Jackson。 */
    private static String field(String json, String key) {
        if (json == null) return "";
        int i = json.indexOf("\"" + key + "\":");
        if (i < 0) return "";
        int v = i + key.length() + 3;
        while (v < json.length() && json.charAt(v) == ' ') v++;
        if (v >= json.length()) return "";
        char c = json.charAt(v);
        if (c == '"') {
            int end = json.indexOf('"', v + 1);
            return end < 0 ? "" : json.substring(v + 1, end);
        }
        int end = v;
        while (end < json.length() && ",}".indexOf(json.charAt(end)) < 0) end++;
        return json.substring(v, end).trim();
    }

    private static Resp send(String method, String path, String token, String body) throws Exception {
        // 每次新连接：服务端的 keep-alive 会被中途掐断，复用池里的连接会一直等到超时
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/json");
        if (token != null && !token.isBlank()) b.header("Authorization", "Bearer " + token);
        if ("GET".equals(method)) {
            b.GET();
        } else {
            String payload = body == null ? "{}" : body;
            b.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
        }
        HttpResponse<String> r = client.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Resp(r.statusCode(), r.body());
    }

    private static String lastLoginDebug = "";

    private static String login(String username) {
        lastLoginDebug = "";
        try {
            Resp pk = send("GET", "/api/auth/publicKey", null, null);
            String publicKey = field(pk.body(), "publicKey");
            if (publicKey.isBlank()) {
                lastLoginDebug = "publicKey empty http=" + pk.http() + " body=" + clip(pk.body(), 120);
                return null;
            }

            String json = "{\"username\":\"" + username + "\",\"password\":\"" + encrypt("123456", publicKey)
                    + "\",\"roleCode\":\"\"}";
            Resp r = send("POST", "/api/auth/login", null, json);
            if (!"200".equals(field(r.body(), "code"))) {
                lastLoginDebug = "http=" + r.http() + " body=" + clip(r.body(), 160);
                return null;
            }
            String token = field(r.body(), "token");
            if (token.isBlank()) {
                lastLoginDebug = "no token body=" + clip(r.body(), 160);
                return null;
            }
            return token;
        } catch (Exception e) {
            lastLoginDebug = "exception " + e.getClass().getSimpleName() + " " + clip(e.getMessage(), 120);
            return null;
        }
    }

    private static String encrypt(String plain, String publicKeyHex) {
        ECPoint point = X9.getCurve().decodePoint(Hex.decode(publicKeyHex));
        ECPublicKeyParameters pub = new ECPublicKeyParameters(point, DOMAIN);
        SM2Engine engine = new SM2Engine(SM2Engine.Mode.C1C3C2);
        engine.init(true, new ParametersWithRandom(pub, RANDOM));
        try {
            byte[] data = plain.getBytes(StandardCharsets.UTF_8);
            byte[] cipher = engine.processBlock(data, 0, data.length);
            String hex = Hex.toHexString(cipher);
            return hex.startsWith("04") ? hex.substring(2) : hex;
        } catch (Exception e) {
            throw new IllegalStateException("SM2 encrypt failed", e);
        }
    }
}

