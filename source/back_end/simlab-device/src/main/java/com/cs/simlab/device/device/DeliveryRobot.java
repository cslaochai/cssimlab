package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 送药机器人 / AGV：任务状态、位置节点、电量、载重、里程。
 * 真实场景里最烦人的不是电量，是等电梯和走廊被挡。
 */
public class DeliveryRobot extends DeviceRuntime {

    private static final String[] ROUTE = {"药房", "住院部大厅", "1号电梯", "12楼走廊", "护士站"};

    private final String homeArea;
    private int node;
    private double battery = 85;
    private double loadKg;
    private String taskState = "IDLE";
    private double odometer;

    public DeliveryRobot(DevicePlatformProperties props, ScheduledExecutorService scheduler, String id,
                         String homeArea, long intervalMs) throws MqttException {
        super(props, scheduler, "robot", id, intervalMs);
        this.homeArea = homeArea;
        this.node = 0;
        declarePower("battery_dock", "电池·回桩充电");
    }

    @Override
    public Integer batteryPct() {
        return (int) Math.round(battery);
    }

    /** 机器人不换电，电量低是自己回桩充电；这里只是把演示用的电量压下去。 */
    public synchronized void setBattery(double pct) {
        this.battery = Math.max(0, Math.min(100, pct));
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("homeArea", homeArea);
        m.put("route", String.join(" → ", ROUTE));
        return m;
    }

    @Override
    protected void step() {
        switch (taskState) {
            case "IDLE" -> {
                if (chance(0.25)) {
                    taskState = "LOADING";
                    node = 0;
                    loadKg = round1(rnd.nextDouble(3, 12));
                    publishEvent("TASK_START", String.format("装药完成，载重 %.1fkg，送往 %s", loadKg, ROUTE[ROUTE.length - 1]), 1);
                }
            }
            case "LOADING" -> taskState = "DELIVERING";
            case "DELIVERING" -> {
                if (chance(probPerTick(2, false, props.getEventScale()))) {
                    publishEvent("ELEVATOR_WAIT", "等待电梯，预计停留 40 秒", 1);
                }
                if (chance(0.5)) {
                    node = Math.min(node + 1, ROUTE.length - 1);
                    odometer = round1(odometer + 35);
                }
                if (node >= ROUTE.length - 1) {
                    taskState = "ARRIVED";
                    publishEvent("TASK_COMPLETE", "已到达护士站，共行驶 " + odometer + " 米", 1);
                }
            }
            case "ARRIVED" -> {
                taskState = "RETURNING";
                node = ROUTE.length - 1;
                loadKg = 0;
            }
            case "RETURNING", "PAUSED" -> {
                if ("RETURNING".equals(taskState) && chance(0.6)) {
                    node = Math.max(node - 1, 0);
                }
                if ("RETURNING".equals(taskState) && node == 0) {
                    taskState = "IDLE";
                }
            }
            case "CHARGING" -> {
                battery = Math.min(100, battery + 2);
                if (battery >= 95) {
                    taskState = "IDLE";
                    publishEvent("CHARGE_COMPLETE", "充电完成，" + (int) battery + "%", 1);
                }
            }
            default -> taskState = "IDLE";
        }

        if (!"CHARGING".equals(taskState)) {
            battery = Math.max(0, battery - 0.15);
        }
        if (battery < 20 && !"CHARGING".equals(taskState)) {
            publishEvent("BATTERY_LOW", String.format("剩余电量 %.0f%%，自动返航充电", battery), 2);
            taskState = "CHARGING";
        }

        updateState(battery < 20 ? "ALARM" : ("IDLE".equals(taskState) ? "IDLE" : "RUNNING"));

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("state", taskState);
        values.put("location", ROUTE[node]);
        values.put("battery", (int) Math.round(battery));
        values.put("loadKg", loadKg);
        values.put("odometerM", odometer);

        publishTelemetry(values, battery < 20 ? "BATTERY_LOW" : null, battery < 20 ? 2 : null);
    }

    @Override
    protected void onCommand(JsonNode payload) {
        String cmd = payload.path("cmd").asText("");
        switch (cmd) {
            case "PAUSE" -> {
                taskState = "PAUSED";
                publishStatus("PAUSED");
                publishAck(payload.path("requestId").asText(null), true, "已暂停");
            }
            case "RESUME" -> {
                taskState = "DELIVERING";
                publishStatus("RUNNING");
                publishAck(payload.path("requestId").asText(null), true, "继续配送");
            }
            case "GO_HOME" -> {
                taskState = "RETURNING";
                publishAck(payload.path("requestId").asText(null), true, "返回出发点");
            }
            default -> publishAck(payload.path("requestId").asText(null), false, "不支持该指令");
        }
    }
}
