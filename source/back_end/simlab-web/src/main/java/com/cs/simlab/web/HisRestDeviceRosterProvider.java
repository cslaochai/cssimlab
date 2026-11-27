package com.cs.simlab.web;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.auth.Session;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.device.roster.DeviceRosterEntry;
import com.cs.simlab.device.roster.DeviceRosterProvider;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * 从 HIS 只读台账拉设备档案（{@code POST /iot/device/selectList}，biz_iot_device）。
 *
 * <p>模拟器运行时按真实编号/类型/名称/位置/绑定关系建池；登录态复用 cs-sim 配置的
 * 管理员账号，只读清单、不写 HIS。取数失败由引擎退回本地默认规模兜底。
 */
public class HisRestDeviceRosterProvider implements DeviceRosterProvider {

    private static final Logger log = LoggerFactory.getLogger(HisRestDeviceRosterProvider.class);

    private final BizSimProperties props;
    private JsonHttp http;
    private AuthClient auth;
    private Session session;

    public HisRestDeviceRosterProvider(BizSimProperties props) {
        this.props = props;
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

    @Override
    public List<DeviceRosterEntry> loadRoster() {
        ensureLogin();
        CallResult r = http.post("/iot/device/selectList", session.token(), "{}");
        // token 过期被踢：清会话重登一次再取，避免周期对账整轮空跑
        if ((r.bizCode() == 401 || r.bizCode() == 403) && session != null) {
            invalidateSession();
            ensureLogin();
            r = http.post("/iot/device/selectList", session.token(), "{}");
        }
        if (!r.transportOk() || r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            throw new IllegalStateException("取设备台账失败：code=" + r.bizCode() + " " + r.message());
        }
        List<DeviceRosterEntry> out = new ArrayList<>();
        for (JsonNode n : r.data()) {
            String equipmentIdText = n.path("equipmentId").asText(null);
            Long equipmentId = null;
            if (equipmentIdText != null && !equipmentIdText.isBlank()) {
                try {
                    equipmentId = Long.valueOf(equipmentIdText);
                } catch (NumberFormatException ignored) {
                    // 脏值按未绑定处理，不影响清单加载
                }
            }
            out.add(new DeviceRosterEntry(
                    n.path("deviceNo").asText(""),
                    n.path("deviceType").asText(""),
                    n.path("deviceName").asText(""),
                    n.path("deptName").asText(""),
                    n.path("location").asText(""),
                    n.path("bedNo").asText(null),
                    equipmentId));
        }
        log.info("从 HIS 台账读到设备档案 {} 条", out.size());
        return out;
    }
}
