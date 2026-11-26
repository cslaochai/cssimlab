package com.cs.simlab.device.consumer;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 报文质量校验（HIS 网关层）：只判断"这条数据能不能用"，不判断业务阈值。
 * <p>
 * 超温、跨膜压过高属于业务告警，交给 service 层；这里挡的是脏数据：
 * 缺字段、空值、数值变字符串、超出量程的哨兵值、时间戳漂移。
 * 真实网关也是这么分工的——采集层只保证数据可信，业务层再谈临床意义。
 */
public final class TelemetryValidator {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 时钟容差：超过这个偏差就认为终端时钟漂移，数据不可信。 */
    private static final long MAX_CLOCK_SKEW_MINUTES = 120;

    /** 每个设备类型必须上报的指标，少一个就说明报文不完整（点表来自设备型号）。 */
    private static final Map<String, Set<String>> REQUIRED = Map.ofEntries(
            Map.entry("coldchain", Set.of("temp", "humidity", "door", "power")),
            Map.entry("infusion", Set.of("rate", "remainingMl", "battery", "occluded")),
            Map.entry("asset", Set.of("rssi", "battery", "area", "gateway")),
            Map.entry("env", Set.of("temp", "humidity", "pressurePa", "door", "airVelocity")),
            Map.entry("gas", Set.of("o2Kpa", "vacuumKpa", "airKpa", "flowLpm")),
            Map.entry("bed", Set.of("inBed", "heartRate", "respRate", "turns", "bodyMovement")),
            Map.entry("monitor", Set.of("heartRate", "spo2", "sbp", "dbp", "respRate", "tempC")),
            Map.entry("dialysis", Set.of("bloodFlowMlMin", "dialysateTempC", "conductivityMsCm", "tmpMmHg",
                    "elapsedMin", "remainingMin", "ultrafiltrationMl")),
            Map.entry("cabinet", Set.of("temp", "humidity", "door", "stockPct", "lastPick")),
            Map.entry("uv", Set.of("running", "lampHours", "filterPct", "occupied")),
            Map.entry("robot", Set.of("state", "location", "battery", "loadKg", "odometerM"))
    );

    /** 必须是数字的指标；door / power / state / location 等是枚举字符串，tamper / occupied 是布尔。 */
    private static final Set<String> NUMERIC = Set.of(
            "temp", "humidity", "pressurePa", "airVelocity", "rssi", "battery", "rate", "remainingMl",
            "o2Kpa", "vacuumKpa", "airKpa", "flowLpm", "heartRate", "respRate", "turns", "bodyMovement",
            "bloodFlowMlMin", "dialysateTempC", "conductivityMsCm", "tmpMmHg", "elapsedMin", "remainingMin",
            "ultrafiltrationMl", "stockPct", "lampHours", "filterPct", "loadKg", "odometerM",
            "spo2", "sbp", "dbp", "tempC"
    );

    /** 允许为 null 的指标：婴儿腕带未配对时 matchedWith 本来就是 null。 */
    private static final Set<String> NULLABLE = Set.of("matchedWith");

    /** 量程（仪表可测范围，不是临床阈值）：超出就是传感器故障或哨兵值。 */
    private static final Map<String, double[]> RANGE = Map.ofEntries(
            Map.entry("temp", new double[]{-20, 60}),
            Map.entry("humidity", new double[]{0, 100}),
            Map.entry("pressurePa", new double[]{-50, 200}),
            Map.entry("airVelocity", new double[]{0, 2}),
            Map.entry("rssi", new double[]{-120, 0}),
            Map.entry("battery", new double[]{0, 100}),
            Map.entry("rate", new double[]{0, 400}),
            Map.entry("remainingMl", new double[]{0, 2000}),
            Map.entry("o2Kpa", new double[]{0, 1000}),
            Map.entry("airKpa", new double[]{0, 1000}),
            Map.entry("vacuumKpa", new double[]{-100, 0}),
            Map.entry("flowLpm", new double[]{0, 100}),
            Map.entry("heartRate", new double[]{0, 250}),
            Map.entry("respRate", new double[]{0, 80}),
            Map.entry("turns", new double[]{0, 1_000_000}),
            Map.entry("bodyMovement", new double[]{0, 10}),
            Map.entry("bloodFlowMlMin", new double[]{0, 600}),
            Map.entry("dialysateTempC", new double[]{0, 60}),
            Map.entry("conductivityMsCm", new double[]{0, 30}),
            Map.entry("tmpMmHg", new double[]{-100, 500}),
            Map.entry("elapsedMin", new double[]{0, 1000}),
            Map.entry("remainingMin", new double[]{0, 1000}),
            Map.entry("ultrafiltrationMl", new double[]{0, 5000}),
            Map.entry("stockPct", new double[]{0, 100}),
            Map.entry("lampHours", new double[]{0, 20000}),
            Map.entry("filterPct", new double[]{0, 100}),
            Map.entry("loadKg", new double[]{0, 100}),
            Map.entry("odometerM", new double[]{0, 1_000_000}),
            Map.entry("spo2", new double[]{0, 100}),
            Map.entry("sbp", new double[]{0, 300}),
            Map.entry("dbp", new double[]{0, 200}),
            Map.entry("tempC", new double[]{20, 45})
    );

    private TelemetryValidator() {
    }

    /**
     * 校验一条遥测报文。
     *
     * @return 问题清单；空表示这条数据可用
     */
    public static List<String> validate(JsonNode root) {
        List<String> issues = new ArrayList<>();
        if (root == null || !root.isObject()) {
            issues.add("报文不是 JSON 对象");
            return issues;
        }
        if (!root.hasNonNull("deviceId")) {
            issues.add("缺 deviceId");
        }
        String type = root.path("deviceType").asText("");
        if (type.isEmpty()) {
            issues.add("缺 deviceType");
        }
        if (!root.hasNonNull("state")) {
            issues.add("缺 state");
        }

        String ts = root.path("ts").asText("");
        if (ts.isEmpty()) {
            issues.add("缺 ts");
        } else {
            try {
                LocalDateTime time = LocalDateTime.parse(ts, TS);
                if (time.isBefore(LocalDateTime.now().minusMinutes(MAX_CLOCK_SKEW_MINUTES))) {
                    issues.add("时间戳漂移 " + ts);
                }
            } catch (Exception e) {
                issues.add("时间戳格式错误 " + ts);
            }
        }

        JsonNode metrics = root.path("metrics");
        if (!metrics.isObject() || metrics.isEmpty()) {
            issues.add("metrics 缺失或为空");
            return issues;
        }

        for (String field : REQUIRED.getOrDefault(type, Set.of())) {
            if (!metrics.has(field)) {
                issues.add("缺字段 " + field);
            }
        }

        Iterator<Map.Entry<String, JsonNode>> it = metrics.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            String key = e.getKey();
            JsonNode value = e.getValue();
            if (value == null || value.isNull()) {
                if (!NULLABLE.contains(key)) {
                    issues.add("空值 " + key);
                }
                continue;
            }
            if (NUMERIC.contains(key) && !value.isNumber()) {
                issues.add("类型不符 " + key + "=" + value.asText());
                continue;
            }
            double[] range = RANGE.get(key);
            if (range != null && value.isNumber()) {
                double v = value.asDouble();
                if (v < range[0] || v > range[1]) {
                    issues.add(String.format("超量程 %s=%s（量程 %.0f~%.0f）",
                            key, value.toString(), range[0], range[1]));
                }
            }
        }
        return issues;
    }
}
