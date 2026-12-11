package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 血液透析机：血流量、透析液温度、电导率、跨膜压、治疗进度。
 * 跨膜压超标/电导漂移是真实报警点，护士站和透析中心都要盯。
 */
public class DialysisMachine extends DeviceRuntime {

    private final String machineNo;

    private double bloodFlow;
    private double dialysateTemp;
    private double conductivity;
    private double tmp;
    private double elapsedMin;
    private final double totalMin;
    private double ufMl;
    private boolean tmpAlarm;

    public DialysisMachine(DevicePlatformProperties props, ScheduledExecutorService scheduler, String id,
                          String machineNo, long intervalMs) throws MqttException {
        super(props, scheduler, "dialysis", id, intervalMs);
        this.machineNo = machineNo;
        this.bloodFlow = 260 + gaussian() * 5;
        this.dialysateTemp = 37.0 + gaussian() * 0.1;
        this.conductivity = 14.0 + gaussian() * 0.1;
        this.tmp = 90 + gaussian() * 15;
        this.totalMin = rnd.nextBoolean() ? 240 : 180;
        this.elapsedMin = rnd.nextDouble(0, totalMin * 0.6);
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("machineNo", machineNo);
        m.put("totalMin", totalMin);
        return m;
    }

    @Override
    protected void step() {
        double dtMin = intervalMs / 60_000.0;
        elapsedMin += dtMin;
        if (elapsedMin >= totalMin) {
            publishEvent("TREATMENT_DONE", String.format("本疗程完成，共 %.0f 分钟", totalMin), 1);
            elapsedMin = 0;
            ufMl = 0;
            tmp = 90 + gaussian() * 15;
        }

        bloodFlow += 0.2 * (260 - bloodFlow) + gaussian() * 3;
        dialysateTemp += 0.2 * (37.0 - dialysateTemp) + gaussian() * 0.03;
        conductivity += 0.2 * (14.0 - conductivity) + gaussian() * 0.05;

        // 跨膜压随超滤推进缓慢上升，凝血时会陡升
        double baseTmp = 70 + elapsedMin * 0.25;
        tmp += 0.2 * (baseTmp - tmp) + gaussian() * 4;
        if (chance(probPerTick(0.4, true, props.getFaultScale()))) {
            tmp += rnd.nextDouble(60, 120);
            publishEvent("TMP_HIGH", String.format("跨膜压 %.0fmmHg 超限，疑似凝血", tmp), 3);
        }
        ufMl += bloodFlow * dtMin * 0.012;

        boolean over = tmp > 250;
        if (over && !tmpAlarm) {
            tmpAlarm = true;
        } else if (!over && tmpAlarm) {
            tmpAlarm = false;
        }
        updateState(tmpAlarm ? "ALARM" : "RUNNING");

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("bloodFlowMlMin", (int) Math.round(bloodFlow));
        values.put("dialysateTempC", round2(dialysateTemp));
        values.put("conductivityMsCm", round2(conductivity));
        values.put("tmpMmHg", (int) Math.round(tmp));
        values.put("elapsedMin", (int) Math.round(elapsedMin));
        values.put("remainingMin", (int) Math.max(0, Math.round(totalMin - elapsedMin)));
        values.put("ultrafiltrationMl", (int) Math.round(ufMl));

        publishTelemetry(values, tmpAlarm ? "TMP_HIGH" : null, tmpAlarm ? 3 : null);
    }

    @Override
    public Map<String, Object> checkpoint() {
        Map<String, Object> cp = new LinkedHashMap<>(super.checkpoint());
        cp.put("bloodFlow", round1(bloodFlow));
        cp.put("dialysateTemp", round2(dialysateTemp));
        cp.put("conductivity", round2(conductivity));
        cp.put("tmp", round1(tmp));
        cp.put("elapsedMin", round1(elapsedMin));
        cp.put("ufMl", round1(ufMl));
        cp.put("tmpAlarm", tmpAlarm);
        return cp;
    }

    @Override
    public boolean restoreCheckpoint(Map<String, Object> cp) {
        if (cp == null || cp.isEmpty()) {
            return false;
        }
        try {
            this.bloodFlow = cpDbl(cp, "bloodFlow", this.bloodFlow);
            this.dialysateTemp = cpDbl(cp, "dialysateTemp", this.dialysateTemp);
            this.conductivity = cpDbl(cp, "conductivity", this.conductivity);
            this.tmp = cpDbl(cp, "tmp", this.tmp);
            this.elapsedMin = cpDbl(cp, "elapsedMin", this.elapsedMin);
            this.ufMl = cpDbl(cp, "ufMl", this.ufMl);
            this.tmpAlarm = cpBool(cp, "tmpAlarm", this.tmpAlarm);
            return true;
        } catch (Exception e) {
            log.warn("{} 检查点恢复失败，按初始态上线", id, e);
            return false;
        }
    }

    @Override
    protected void onCommand(JsonNode payload) {
        publishAck(payload.path("requestId").asText(null), false, "透析机治疗参数须由本机面板设置");
    }
}
