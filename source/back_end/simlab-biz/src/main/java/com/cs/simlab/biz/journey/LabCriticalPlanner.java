package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 检验危急值的「产生侧」：把结果写成越过阈值，让 HIS 自己判定并登记危急值。
 *
 * <p>仿真不写危值台账、也不调危急值登记接口——那是把 HIS 的判定逻辑抄一遍。
 * 这里只负责「让检验技师录出一个真的越界结果」，阈值一律从 HIS 的
 * {@code sys_laboratory_item_detail.critical_low / critical_high} 读（只读直连），
 * 越界与否、报不报、报给谁全由 HIS 按字典判定。
 *
 * <p>没配阈值（两项都空）、库里没有这个明细项、或这次抽样没命中，就返回 null，
 * 调用方照旧录正常结果——没阈值就不该凭空造危急值。
 */
public final class LabCriticalPlanner {

    private static final Logger log = LoggerFactory.getLogger(LabCriticalPlanner.class);

    /** 阈值是基础数据，一天里动不了几次：10 分钟内复用一份。 */
    private static final long TTL_MS = 10 * 60 * 1000L;

    /** 一行的阈值口径：上下限至少有一个，单位与参考范围取 HIS 配的原文。 */
    public record Threshold(Double low, Double high, String unit, String referenceRange) {
        boolean usable() {
            return low != null || high != null;
        }
    }

    /** 这次要录的结果：值、单位、参考范围、异常标志（1-偏高 2-偏低）。 */
    public record Plan(String resultValue, String resultUnit, String referenceRange, int abnormalFlag) {
    }

    private static final Map<String, LabCriticalPlanner> SHARED = new ConcurrentHashMap<>();

    private final String url;
    private final String username;
    private final String password;
    private final double rate;
    private final Random random;

    private volatile Map<String, Threshold> cache;
    private volatile long cacheAt;
    private volatile long brokenUntil;

    private LabCriticalPlanner(String url, String username, String password, double rate, Random random) {
        this.url = url;
        this.username = username;
        this.password = password;
        this.rate = rate < 0 ? 0 : Math.min(rate, 1);
        this.random = random;
    }

    /** 没配 HIS 库直连或占比为 0 返回 null（调用方按「不产生危急值」处理）。 */
    public static LabCriticalPlanner from(BizSimProperties props, Random random) {
        if (props == null || props.getHisDb() == null) {
            return null;
        }
        BizSimProperties.HisDb db = props.getHisDb();
        if (db.getUrl() == null || db.getUrl().isBlank()) {
            return null;
        }
        double rate = props.getJourney() == null ? 0 : props.getJourney().getLabCriticalRate();
        if (rate <= 0) {
            return null;
        }
        String key = db.getUrl() + "#" + db.getUsername() + "#" + rate;
        return SHARED.computeIfAbsent(key, k -> new LabCriticalPlanner(db.getUrl(), db.getUsername(), db.getPassword(), rate, random));
    }

    /**
     * 给这条明细出一个越界结果；不该出（无阈值/没命中/库不可用）返回 null。
     *
     * @param itemCode HIS 明细项目编码，可为空
     * @param itemName HIS 明细项目名称，可为空
     */
    public Plan plan(String itemCode, String itemName) {
        if (random.nextDouble() >= rate) {
            return null;
        }
        Threshold t = thresholdOf(itemCode, itemName);
        if (t == null || !t.usable()) {
            return null;
        }
        boolean useHigh = t.high() != null && (t.low() == null || random.nextBoolean());
        double boundary = useHigh ? t.high() : t.low();
        // 越过界值 10%~30%，四舍五入到三位小数（与列精度一致）
        double factor = useHigh ? 1 + (0.10 + random.nextDouble() * 0.20)
                : 1 - (0.20 + random.nextDouble() * 0.20);
        double value = boundary * factor;
        if (value <= 0) {
            value = Math.abs(boundary) * 0.5;
        }
        BigDecimal rounded = BigDecimal.valueOf(value).setScale(3, RoundingMode.HALF_UP).stripTrailingZeros();
        return new Plan(rounded.toPlainString(), t.unit() == null ? "" : t.unit(),
                t.referenceRange() == null ? "" : t.referenceRange(), useHigh ? 1 : 2);
    }

    private Threshold thresholdOf(String itemCode, String itemName) {
        Map<String, Threshold> map = thresholds();
        if (map.isEmpty()) {
            return null;
        }
        Threshold hit = itemCode == null || itemCode.isBlank() ? null : map.get("c:" + itemCode.trim().toUpperCase());
        if (hit != null) {
            return hit;
        }
        return itemName == null || itemName.isBlank() ? null : map.get("n:" + itemName.trim());
    }

    private Map<String, Threshold> thresholds() {
        long now = System.currentTimeMillis();
        Map<String, Threshold> current = cache;
        if (current != null && now - cacheAt < TTL_MS) {
            return current;
        }
        if (now < brokenUntil) {
            return current == null ? Map.of() : current;
        }
        try {
            Map<String, Threshold> loaded = load();
            cache = loaded;
            cacheAt = now;
            return loaded;
        } catch (SQLException e) {
            // 库连不上就不产生危急值，别把整条检验动线判死
            brokenUntil = now + 60_000L;
            log.warn("直读检验危急值阈值失败，本次按「不产生危急值」处理：{}", e.getMessage());
            return current == null ? Map.of() : current;
        }
    }

    private Map<String, Threshold> load() throws SQLException {
        String sql = """
                SELECT item_code, item_name, unit, reference_range, critical_low, critical_high
                FROM sys_laboratory_item_detail
                WHERE del_flag = 0 AND status = 1
                  AND (critical_low IS NOT NULL OR critical_high IS NOT NULL)
                """;
        Map<String, Threshold> out = new HashMap<>();
        try (Connection conn = DriverManager.getConnection(url, username, password);
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Threshold t = new Threshold(
                        rs.getObject("critical_low") == null ? null : rs.getDouble("critical_low"),
                        rs.getObject("critical_high") == null ? null : rs.getDouble("critical_high"),
                        rs.getString("unit"), rs.getString("reference_range"));
                String code = rs.getString("item_code");
                String name = rs.getString("item_name");
                if (code != null && !code.isBlank()) {
                    out.put("c:" + code.trim().toUpperCase(), t);
                }
                if (name != null && !name.isBlank()) {
                    out.put("n:" + name.trim(), t);
                }
            }
        }
        log.info("直读检验危急值阈值：{} 个明细项目配了阈值", out.size());
        return out;
    }
}
