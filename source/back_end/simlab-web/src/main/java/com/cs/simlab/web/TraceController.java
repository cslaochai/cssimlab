package com.cs.simlab.web;

import com.cs.simlab.persist.SimPersistService;
import com.cs.simlab.persist.entity.SimRunInstance;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 仿真留痕追溯（只读）：实例列表、实例环节明细、当日聚合。
 *
 * <p>观察台只查不改；写操作仍保留在后端供 IDE / 直连联调，页面不暴露任何启停/重跑按钮。
 */
@RestController
@RequestMapping("/api/sim/trace")
public class TraceController {

    private final SimPersistService persist;

    public TraceController(SimPersistService persist) {
        this.persist = persist;
    }

    /** 实例列表：可按链路类型、状态过滤，默认最近 100 条。 */
    @GetMapping("/instances")
    public Map<String, Object> instances(@RequestParam(required = false) String bizType,
                                         @RequestParam(required = false) String status,
                                         @RequestParam(required = false, defaultValue = "100") int limit) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("list", persist.listInstances(bizType, status, limit));
        out.put("data", data);
        return out;
    }

    /** 实例详情：实例快照 + 环节/告警事件明细。 */
    @GetMapping("/instances/{id}")
    public Map<String, Object> instanceDetail(@PathVariable Long id) {
        Map<String, Object> out = new LinkedHashMap<>();
        SimRunInstance inst = persist.getInstance(id);
        if (inst == null) {
            out.put("code", 404);
            out.put("message", "实例不存在或已被清理");
            return out;
        }
        out.put("code", 200);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("instance", inst);
        data.put("steps", persist.listSteps(id));
        data.put("events", persist.listEventsByInstance(id));
        out.put("data", data);
        return out;
    }

    /** 最近设备事件流水（含未挂实例的纯设备告警），默认最近 100 条。 */
    @GetMapping("/events")
    public Map<String, Object> events(@RequestParam(required = false, defaultValue = "100") int limit) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("list", persist.listRecentEvents(limit));
        out.put("data", data);
        return out;
    }

    /** 当日/历史日聚合：漏斗与成功、异常计数，可按链路过滤。 */
    @GetMapping("/daily")
    public Map<String, Object> daily(@RequestParam(required = false) String bizType) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("list", persist.listDaily(bizType));
        out.put("data", data);
        return out;
    }
}
