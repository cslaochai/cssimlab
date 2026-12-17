package com.cs.simlab.web;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.auth.Session;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.device.device.BedOccupancyProvider;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 用 HIS 的 ADT 在院名单判断床位是否有人，给床垫/监护仪做"空床待机"门禁。
 *
 * <p>数据口径：
 * <ul>
 *   <li>病区全集：{@code GET /system/ward/selectList}（只要求登录，不要求住院菜单权限）——
 *       全院的病区都要有名字，才能把「消化内科二病区 09床」这种位置解析成具体病区；</li>
 *   <li>在院名单：{@code GET /patient/inpatient/listPage?admitStatus=1}，取 wardName + bedNo。
 *       只认在院状态，已出院/转出的人不能继续给床位提供体征。</li>
 * </ul>
 *
 * <p>刷新 30 秒一次：ADT 入院/出院后，床垫最迟半分钟内切换"待机/采集"。
 * 刷新失败保留上一份名单（HIS 抖动时不要把整层病区误判成空床）；从未取到过则返回 null，设备保持原行为。
 */
public class HisRestBedOccupancyProvider implements BedOccupancyProvider {

    private static final Logger log = LoggerFactory.getLogger(HisRestBedOccupancyProvider.class);

    /** 刷新间隔：床垫 5 秒一拍，30 秒足够跟上入出院，也不会把 HIS 打满。 */
    private static final long REFRESH_MS = 30_000;
    /** 分页大小：HIS 的 MyBatis-Plus 分页有单页上限（实测 200），请求 500 也只回 200。 */
    private static final int PAGE_SIZE = 200;
    private static final int MAX_PAGES = 10;

    private final BizSimProperties props;
    private JsonHttp http;
    private AuthClient auth;
    private Session session;

    /** 病区名 → 该病区当前有在院患者的床号集合；只在刷新成功时整体替换，读侧无锁。 */
    private volatile Map<String, Set<String>> occupiedByWard = Map.of();
    /** 全院启用病区名（含空病区）。位置解析靠它，不靠"有人才有病区"的名单。 */
    private volatile Set<String> wardNames = Set.of();
    private volatile boolean loaded;
    private volatile long loadedAt;
    /** 下次允许重试的时间：刷新失败后 30 秒内不再打 HIS，避免 14 台设备每 5 秒轮着重试。 */
    private volatile long nextAttemptAt;
    private volatile long lastWarnAt;

    public HisRestBedOccupancyProvider(BizSimProperties props) {
        this.props = props;
    }

    @Override
    public Boolean hasPatient(String location, String bedNo) {
        if (location == null || location.isBlank() || bedNo == null || bedNo.isBlank()) {
            return null;
        }
        ensureFresh();
        if (!loaded) {
            return null;
        }
        String ward = resolveWard(location);
        if (ward == null) {
            // 位置里没写具体病区（老台账/自由文本），不猜；设备保持原行为
            return null;
        }
        return occupiedByWard.getOrDefault(ward, Set.of()).contains(normBed(bedNo));
    }

    private String resolveWard(String location) {
        String loc = squash(location);
        String best = null;
        for (String w : wardNames) {
            if (w != null && !w.isBlank() && loc.contains(squash(w))
                    && (best == null || w.length() > best.length())) {
                best = w;
            }
        }
        return best;
    }

    private synchronized void ensureFresh() {
        long now = System.currentTimeMillis();
        if (loadedAt != 0 && now - loadedAt < REFRESH_MS) {
            return;
        }
        if (now < nextAttemptAt) {
            return;
        }
        nextAttemptAt = now + REFRESH_MS;
        refresh();
    }

    private void refresh() {
        try {
            ensureLogin();
            Set<String> wards = loadWardNames();
            Map<String, Set<String>> occupied = loadOccupiedBeds();
            mergeIcuOccupied(occupied);
            if (wards.isEmpty()) {
                // 病区主数据都取不到，位置无法解析，宁可保持上一份/未知，也不拿空集合误判全院空床
                logWarnThrottled("病区清单为空，本轮不更新床垫门禁");
                return;
            }
            this.wardNames = Set.copyOf(wards);
            this.occupiedByWard = occupied;
            this.loaded = true;
            this.loadedAt = System.currentTimeMillis();
            int total = occupied.values().stream().mapToInt(Set::size).sum();
            log.info("床垫在院门禁已刷新：{} 个病区，{} 张在院床", wards.size(), total);
        } catch (Exception e) {
            logWarnThrottled("刷新床垫在院门禁失败（保留上一份名单）：" + e.getMessage());
        }
    }

    private Set<String> loadWardNames() {
        CallResult r = http.get("/system/ward/selectList", session.token());
        if ((r.bizCode() == 401 || r.bizCode() == 403) && session != null) {
            invalidateSession();
            ensureLogin();
            r = http.get("/system/ward/selectList", session.token());
        }
        if (!r.transportOk() || r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            throw new IllegalStateException("取病区清单失败：code=" + r.bizCode() + " " + r.message());
        }
        Set<String> out = new HashSet<>();
        for (JsonNode n : r.data()) {
            String name = n.path("wardName").asText("");
            if (!name.isBlank()) {
                out.add(name);
            }
        }
        return out;
    }

    private Map<String, Set<String>> loadOccupiedBeds() {
        Map<String, Set<String>> out = new HashMap<>();
        int page = 1;
        long seen = 0;
        while (page <= MAX_PAGES) {
            CallResult r = http.get("/patient/inpatient/listPage?admitStatus=1&pageNum=" + page
                    + "&pageSize=" + PAGE_SIZE, session.token());
            if ((r.bizCode() == 401 || r.bizCode() == 403) && session != null) {
                invalidateSession();
                ensureLogin();
                r = http.get("/patient/inpatient/listPage?admitStatus=1&pageNum=" + page
                        + "&pageSize=" + PAGE_SIZE, session.token());
            }
            if (!r.transportOk() || r.bizCode() != 200 || r.data() == null) {
                throw new IllegalStateException("取在院名单失败：code=" + r.bizCode() + " " + r.message());
            }
            JsonNode records = r.data().path("records");
            if (!records.isArray() || records.isEmpty()) {
                break;
            }
            for (JsonNode n : records) {
                String wardName = n.path("wardName").asText("");
                String bedNo = normBed(n.path("bedNo").asText(""));
                if (wardName.isBlank() || bedNo.isBlank()) {
                    continue;
                }
                out.computeIfAbsent(wardName, k -> new HashSet<>()).add(bedNo);
            }
            // 按服务端返回的 total 判断是否取完。不能拿请求的 pageSize 去推算：
            // HIS 会把 pageSize 截到上限，按 500 算会在第一页就误判"已取完"，漏掉后面的老患者。
            seen += records.size();
            long total = r.data().path("total").asLong(0);
            if (total <= 0 || seen >= total) {
                break;
            }
            page++;
        }
        return out;
    }

    /**
     * ICU 在科患者：普通在院名单（住院列表 wardName+bedNo）记的是患者原病房的床位，
     * ICU 入科只落 biz_icu_stay，不改住院记录——不把在科 ICU 记录并进来，ICU 床的床垫/监护仪会被门禁误判空床待机。
     * 取数失败只告警降级，不影响普通病区门禁。
     */
    private void mergeIcuOccupied(Map<String, Set<String>> occupied) {
        try {
            CallResult r = http.post("/patient/icu/stay/listPage", session.token(),
                    "{\"status\":1,\"pageNum\":1,\"pageSize\":200}");
            if ((r.bizCode() == 401 || r.bizCode() == 403) && session != null) {
                invalidateSession();
                ensureLogin();
                r = http.post("/patient/icu/stay/listPage", session.token(),
                        "{\"status\":1,\"pageNum\":1,\"pageSize\":200}");
            }
            if (!r.transportOk() || r.bizCode() != 200 || r.data() == null) {
                throw new IllegalStateException("code=" + r.bizCode() + " " + r.message());
            }
            JsonNode records = r.data().path("records");
            if (!records.isArray()) {
                return;
            }
            int n = 0;
            for (JsonNode s : records) {
                String wardName = s.path("wardName").asText("");
                String bedNo = normBed(s.path("bedNo").asText(""));
                if (wardName.isBlank() || bedNo.isBlank()) {
                    continue;
                }
                occupied.computeIfAbsent(wardName, k -> new HashSet<>()).add(bedNo);
                n++;
            }
            if (n > 0) {
                log.debug("ICU 在科门禁并入 {} 张 ICU 床", n);
            }
        } catch (Exception e) {
            logWarnThrottled("刷新 ICU 在科门禁失败（ICU 床暂按空床处理）：" + e.getMessage());
        }
    }

    private synchronized void ensureLogin() {
        if (session != null && !session.token().isBlank()) {
            return;
        }
        http = new JsonHttp(props.getBaseUrl());
        auth = new AuthClient(http);
        session = auth.login(props.getUsername(), props.getPassword());
    }

    private synchronized void invalidateSession() {
        session = null;
        if (http != null) {
            http.close();
        }
        http = null;
        auth = null;
    }

    private void logWarnThrottled(String msg) {
        long now = System.currentTimeMillis();
        if (now - lastWarnAt > 5 * 60_000) {
            lastWarnAt = now;
            log.warn(msg);
        }
    }

    /** 床号统一口径："09" 与 "9" 视为同一张床，"01床" 也归一。 */
    private static String normBed(String bedNo) {
        String s = String.valueOf(bedNo == null ? "" : bedNo).trim()
                .replace("床", "")
                .replaceAll("^0+", "");
        return s.isBlank() ? "" : s;
    }

    /** 位置比较去掉空白与全角空格，避免「09 床」和「09床」对不上。 */
    private static String squash(String s) {
        return String.valueOf(s == null ? "" : s).replaceAll("[\\s\\u3000]", "");
    }
}
