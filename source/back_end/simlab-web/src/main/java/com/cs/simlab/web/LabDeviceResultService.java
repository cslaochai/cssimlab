package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * 检验设备/LIS 结果模拟器。
 *
 * <p>节拍器只扫描 HIS 中「已接收/检验中」的单据，用检验技师会话读取项目明细，
 * 按参考范围生成仪器结果，再通过 MQTT 发往 HIS。仿真侧不直连 HIS 数据库，
 * 也不直接调用 HIS 录入接口伪造人工提交；HIS 消费后仍保留待审核状态与审核 CA 闸。
 */
@Service
public class LabDeviceResultService {

    private static final Logger log = LoggerFactory.getLogger(LabDeviceResultService.class);

    private final JourneyService journey;
    private final BizSimProperties props;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final JsonHttp http;

    private volatile MqttClient mqttClient;

    public LabDeviceResultService(JourneyService journey, BizSimProperties props) {
        this.journey = journey;
        this.props = props;
        this.http = new JsonHttp(props.getBaseUrl());
    }

    public synchronized int sweep() {
        BizSimProperties.LabSim cfg = props.getLabSim();
        if (cfg == null || !cfg.isEnabled()) {
            return 0;
        }
        if (!"mq".equalsIgnoreCase(cfg.getTransport())) {
            log.debug("[lab-device] 当前仅支持 MQTT 回传，transport={}", cfg.getTransport());
            return 0;
        }

        RoleSession tech = labSession();
        if (tech == null) {
            log.debug("[lab-device] 岗位池无检验技师，跳过本轮设备结果仿真");
            return 0;
        }

        int sent = 0;
        int budget = Math.max(1, cfg.getMaxPerSweep());
        for (int status : new int[]{3, 4}) {
            if (sent >= budget) {
                break;
            }
            JsonNode records = listRecords(tech, status, cfg.getBatchSize());
            if (records == null) {
                continue;
            }
            for (JsonNode row : records) {
                if (sent >= budget) {
                    break;
                }
                try {
                    if (publishOne(tech, row, cfg)) {
                        sent++;
                    }
                } catch (Exception e) {
                    log.warn("[lab-device] 检验单 {} 结果回传失败：{}",
                            row.path("recordNo").asText(), e.getMessage());
                }
            }
        }
        if (sent > 0) {
            log.info("[lab-device] 本轮模拟设备回传 {} 张检验单", sent);
        }
        return sent;
    }

    private RoleSession labSession() {
        RolePool pool = journey.pool();
        if (pool == null || !pool.has("lab")) {
            journey.init(false);
            pool = journey.pool();
        }
        return pool == null ? null : pool.one("lab");
    }

    private JsonNode listRecords(RoleSession tech, int status, int pageSize) {
        ObjectNode query = objectMapper.createObjectNode();
        query.put("pageNum", 1);
        query.put("pageSize", Math.max(1, pageSize));
        query.put("recordStatus", status);
        CallResult result = http.post("/medicaltech/laboratory/listPage", tech.token(), query.toString());
        if (result.bizCode() != 200) {
            log.debug("[lab-device] 查询状态 {} 检验单失败：{}", status, result.message());
            return null;
        }
        JsonNode records = result.data().path("records");
        return records.isArray() ? records : null;
    }

    private boolean publishOne(RoleSession tech, JsonNode row, BizSimProperties.LabSim cfg) throws Exception {
        long recordId = parseId(row.path("id").asText());
        long itemId = parseId(row.path("laboratoryItemId").asText());
        if (recordId <= 0) {
            return false;
        }

        ArrayNode results = buildResults(tech, row, itemId, cfg.getAbnormalRatio());
        if (results.isEmpty()) {
            log.debug("[lab-device] 检验单 {} 无可用结果项目，跳过", row.path("recordNo").asText());
            return false;
        }

        ObjectNode data = objectMapper.createObjectNode();
        data.put("recordId", recordId);
        data.put("recordNo", row.path("recordNo").asText(""));
        data.put("specimenNo", row.path("specimenNo").asText(""));
        data.put("deviceId", cfg.getDeviceId());
        data.put("operatorId", tech.employeeId());
        data.put("operatorName", tech.realName());
        data.set("results", results);

        ObjectNode envelope = objectMapper.createObjectNode();
        envelope.put("msgId", UUID.randomUUID().toString());
        envelope.put("event", "LAB_RESULT");
        envelope.put("ts", System.currentTimeMillis());
        envelope.set("data", data);

        MqttClient client = ensureClient(cfg);
        MqttMessage message = new MqttMessage(objectMapper.writeValueAsBytes(envelope));
        message.setQos(cfg.getMqQos());
        client.publish(cfg.getMqResultTopic(), message);
        log.info("[lab-device] {} 已由 {} 生成 {} 项设备结果并发送至 {}",
                row.path("recordNo").asText(), cfg.getDeviceId(), results.size(), cfg.getMqResultTopic());
        return true;
    }

    private ArrayNode buildResults(RoleSession tech, JsonNode row, long itemId, double abnormalRatio) {
        ArrayNode results = objectMapper.createArrayNode();
        JsonNode details = listItemDetails(tech, itemId);
        if (details != null && details.isArray()) {
            for (JsonNode item : details) {
                if (item.path("status").asInt(1) != 1) {
                    continue;
                }
                String code = item.path("itemCode").asText("");
                String name = item.path("itemName").asText("");
                String unit = item.path("unit").asText("");
                String range = item.path("referenceRange").asText("");
                appendResult(results, item.path("id").asText(""), code, name, unit, range, abnormalRatio);
            }
        }
        if (!results.isEmpty()) {
            return results;
        }

        String code = row.path("laboratoryItemCode").asText("");
        String name = row.path("laboratoryItemName").asText("");
        if (!name.isBlank()) {
            appendResult(results, row.path("laboratoryItemId").asText(""), code, name, "", "", abnormalRatio);
        }
        return results;
    }

    private JsonNode listItemDetails(RoleSession tech, long itemId) {
        if (itemId <= 0) {
            return null;
        }
        CallResult result = http.get(
                "/system/medical-item/laboratory/detail/list?laboratoryItemId=" + itemId,
                tech.token());
        if (result.bizCode() != 200) {
            log.debug("[lab-device] 读取检验项目 {} 明细失败：{}", itemId, result.message());
            return null;
        }
        return result.data();
    }

    private void appendResult(ArrayNode results, String itemId, String code, String name,
                             String unit, String range, double abnormalRatio) {
        if (name == null || name.isBlank()) {
            return;
        }
        ObjectNode result = results.addObject();
        long parsedItemId = parseId(itemId);
        if (parsedItemId > 0) {
            result.put("laboratoryItemId", parsedItemId);
        }
        result.put("laboratoryItemCode", code == null ? "" : code);
        result.put("laboratoryItemName", name);
        result.put("resultValue", LabResultValueFactory.generate(name, range, abnormalRatio));
        result.put("resultUnit", unit == null ? "" : unit);
        result.put("referenceRange", range == null ? "" : range);
    }

    private synchronized MqttClient ensureClient(BizSimProperties.LabSim cfg) throws Exception {
        if (mqttClient != null && mqttClient.isConnected()) {
            return mqttClient;
        }
        if (mqttClient == null) {
            mqttClient = new MqttClient(cfg.getMqBroker(),
                    cfg.getMqClientId() + "-" + System.currentTimeMillis() % 10000,
                    new MemoryPersistence());
        }
        MqttConnectOptions options = new MqttConnectOptions();
        options.setCleanSession(true);
        options.setAutomaticReconnect(true);
        options.setConnectionTimeout(10);
        options.setKeepAliveInterval(30);
        mqttClient.connect(options);
        return mqttClient;
    }

    private static long parseId(String value) {
        if (value == null || value.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
