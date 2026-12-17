package com.cs.simlab.web;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一节拍器的只读查询 + 排查控制接口。
 *
 * <p>看板不接这些按钮（观察台只读）；留给 IDE / curl 排查「现在有哪些任务在跑、卡在哪」。
 */
@RestController
@RequestMapping("/api/sim/ticks")
public class SimTickController {

    private final SimTickScheduler ticker;

    public SimTickController(SimTickScheduler ticker) {
        this.ticker = ticker;
    }

    @GetMapping
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paused", ticker.isPaused());
        out.put("tasks", ticker.status());
        return out;
    }

    @PostMapping("/pause")
    public Map<String, Object> pauseAll() {
        ticker.pauseAll();
        return status();
    }

    @PostMapping("/resume")
    public Map<String, Object> resumeAll() {
        ticker.resumeAll();
        return status();
    }

    @PostMapping("/{name}/pause")
    public Map<String, Object> pause(@PathVariable String name) {
        return result(ticker.pause(name), name);
    }

    @PostMapping("/{name}/resume")
    public Map<String, Object> resume(@PathVariable String name) {
        return result(ticker.resume(name), name);
    }

    @PostMapping("/{name}/run")
    public Map<String, Object> run(@PathVariable String name) {
        return result(ticker.triggerNow(name), name);
    }

    private Map<String, Object> result(boolean ok, String name) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", ok);
        out.put("name", name);
        if (!ok) {
            out.put("message", "节拍任务不存在或已结束：" + name);
        }
        return out;
    }
}