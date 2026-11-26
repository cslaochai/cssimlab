package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 医用气体终端监测（中心供氧 / 负压吸引 / 压缩空气）。
 * 压力掉下去是真实事故，护士站要能第一时间看到是哪个楼层/哪张床。
 */
public class GasTerminal extends DeviceRuntime {

    private final String station;
    private final String floor;

    private double o2Kpa;
    private double vacuumKpa;   // 负压，负值
    private double airKpa;
    private double flowLpm;
    private long faultUntil;
    private long useUntil;
    private boolean alarm;

    public GasTerminal(DevicePlatformProperties props, ScheduledExecutorService scheduler, String id,
                       String station, String floor, long intervalMs) throws MqttException {
        super(props, scheduler, "gas", id, intervalMs);
        this.station = station;
        this.floor = floor;
        this.o2Kpa = 450 + gaussian() * 6;
        this.vacuumKpa = -55 + gaussian() * 4;
        this.airKpa = 460 + gaussian() * 6;
        this.flowLpm = 4 + rnd.nextDouble(0, 6);
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("station", station);
        m.put("floor", floor);
        m.put("gases", "O2,VAC,AIR");
        return m;
    }

    @Override
    protected void step() {
        long now = System.currentTimeMillis();

        // 用气是"插上湿化瓶/接呼吸机"才发生：大部分时间终端流量为 0，别让每个点位 24 小时都在用气
        if (useUntil < now && chance(probPerTick(3, false, props.getEventScale()))) {
            useUntil = now + rnd.nextLong(30_000, 300_000);
        }
        boolean inUse = useUntil > now;
        flowLpm = inUse ? 2 + rnd.nextDouble(0, 6) : 0;

        // 低频故障：减压阀/管路泄漏，压力持续下滑一段时间。真实减压阀故障按"月"计，演示给 0.5 次/小时/点位
        if (faultUntil < now && chance(probPerTick(0.5, false, props.getEventScale()))) {
            faultUntil = now + rnd.nextLong(60_000, 180_000);
            publishEvent("REGULATOR_FAULT", "气源减压阀异常，终端压力下降", 2);
        }
        boolean faulted = faultUntil < now ? false : faultUntil > now;

        double o2Target = faulted ? 300 : 450;
        o2Kpa += 0.12 * (o2Target - o2Kpa) + gaussian() * 2;
        airKpa += 0.12 * ((faulted ? 330 : 460) - airKpa) + gaussian() * 2;
        vacuumKpa += 0.12 * (-55 - vacuumKpa) + gaussian() * 1.5;

        // 进入报警与恢复用不同阈值（迟滞），避免压力在 380 附近抖动时反复报"低压/恢复"
        boolean low = o2Kpa < 380 || airKpa < 400 || vacuumKpa > -40;
        boolean recovered = o2Kpa > 400 && airKpa > 420 && vacuumKpa < -45;
        if (low && !alarm) {
            alarm = true;
            publishEvent("PRESSURE_LOW", String.format("O2 %.0fkPa / VAC %.0fkPa / AIR %.0fkPa",
                    o2Kpa, vacuumKpa, airKpa), 2);
        } else if (alarm && recovered) {
            alarm = false;
            publishEvent("PRESSURE_RECOVER", "气体压力恢复", 1);
        }
        updateState(alarm ? "ALARM" : "RUNNING");

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("o2Kpa", round1(o2Kpa));
        values.put("vacuumKpa", round1(vacuumKpa));
        values.put("airKpa", round1(airKpa));
        values.put("flowLpm", round1(flowLpm));

        publishTelemetry(values, alarm ? "PRESSURE_LOW" : null, alarm ? 2 : null);
    }

    @Override
    protected void onCommand(JsonNode payload) {
        publishAck(payload.path("requestId").asText(null), false, "气体终端不支持远程控制");
    }
}
