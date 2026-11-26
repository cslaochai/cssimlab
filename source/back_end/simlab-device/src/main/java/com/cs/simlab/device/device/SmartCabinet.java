package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 智能药柜/毒麻柜：柜门开关、取药明细、柜内温湿度、库存水位。
 * 毒麻药品每一次取用都要有记录，库存低于阈值要报补货。
 */
public class SmartCabinet extends DeviceRuntime {

    private final String dept;
    private final String cabinetName;

    private double temp = 20;
    private int stockPct = 75;
    private boolean doorOpen;
    private long doorUntil;
    private boolean stockWarned;
    private String lastPick = "无";

    public SmartCabinet(DevicePlatformProperties props, ScheduledExecutorService scheduler, String id,
                        String dept, String cabinetName, long intervalMs) throws MqttException {
        super(props, scheduler, "cabinet", id, intervalMs);
        this.dept = dept;
        this.cabinetName = cabinetName;
        this.stockPct = (int) rnd.nextDouble(55, 95);
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("dept", dept);
        m.put("cabinetName", cabinetName);
        return m;
    }

    @Override
    protected void step() {
        long now = System.currentTimeMillis();
        if (chance(probPerTick(10, false, props.getEventScale()))) {
            doorUntil = now + rnd.nextLong(8_000, 30_000);
            String[] drugs = {"盐酸吗啡注射液 10mg", "芬太尼注射液 2ml", "地佐辛注射液 5mg", "咪达唑仑 2ml", "肾上腺素 1ml"};
            int qty = rnd.nextInt(1, 3);
            String drug = drugs[rnd.nextInt(drugs.length)];
            lastPick = drug + " ×" + qty;
            stockPct = Math.max(0, stockPct - rnd.nextInt(1, 4));
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("drug", drug);
            detail.put("qty", qty);
            detail.put("stockPct", stockPct);
            publishEvent("CABINET_OPEN", "柜门开启并取用 " + lastPick, 1);
            publishEvent("DRUG_PICKED", "取用 " + lastPick, 1, detail);
        }
        doorOpen = doorUntil > now;
        temp += 0.1 * (20 - temp) + gaussian() * 0.3;

        if (stockPct < 20 && !stockWarned) {
            stockWarned = true;
            publishEvent("STOCK_LOW", "库存 " + stockPct + "%，需补货", 2);
        } else if (stockPct >= 40 && stockWarned) {
            stockWarned = false;
            publishEvent("STOCK_REFILLED", "库存已补充至 " + stockPct + "%", 1);
        }
        boolean overTemp = temp > 25;
        updateState(stockWarned || overTemp ? "ALARM" : "RUNNING");

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("temp", round1(temp));
        values.put("humidity", (int) Math.round(52 + gaussian() * 2));
        values.put("door", doorOpen ? "OPEN" : "CLOSED");
        values.put("stockPct", stockPct);
        values.put("lastPick", lastPick);

        publishTelemetry(values, stockWarned ? "STOCK_LOW" : null, stockWarned ? 2 : null);
    }

    @Override
    protected void onCommand(JsonNode payload) {
        publishAck(payload.path("requestId").asText(null), false, "药柜不支持远程开柜");
    }
}
