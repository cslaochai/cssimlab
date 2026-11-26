package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.engine.BizSimulationEngine;
import com.cs.simlab.common.profile.SimProfile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 看板背后的三个动作：起、停、看。
 *
 * <p>没有「改剧本」接口：剧本是文件，改完重启进程即可。
 * 提供在线编辑等于把造数器的复杂度抬到配置中心，收益为零。
 */
@RestController
@RequestMapping("/api/sim")
public class SimController {

    private final BizSimulationEngine engine;
    private final JourneyService journey;
    private final BizSimProperties props;

    public SimController(BizSimulationEngine engine, JourneyService journey, BizSimProperties props) {
        this.engine = engine;
        this.journey = journey;
        this.props = props;
    }

    /** 门诊链路：跑一次，返回每一站的结果，用来定位到底是哪一步不通。 */
    @PostMapping("/journey/once")
    public Map<String, Object> journeyOnce() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.once());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 边角用例：逐条撞异常分支（未缴费签到、重复签到/发药、零元单、退号、库存压线）。 */
    @PostMapping("/journey/edge")
    public Map<String, Object> journeyEdge() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.edge());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 死亡证明四态：开证 → 审核 → 签发 → 打印 → 死因上报 → 作废 → 重开。 */
    @PostMapping("/death/cert/run")
    public Map<String, Object> deathCertRun() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.deathCert());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 死亡登记（住院死亡登记簿）：正链 + 尸体处理/报公安/单住院单登记等闸门。 */
    @PostMapping("/death/run")
    public Map<String, Object> deathRun() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.death());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 钱与医保的边角：重复收款、超额、作废、重复退费、发票红冲、医保全链。 */
    @PostMapping("/journey/edge/finance")
    public Map<String, Object> journeyFinanceEdge() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.financeEdge());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 收费域第二批：混合支付、行级部分退费、余额不足、收款码、欠费看板、退费申请闸门。 */
    @PostMapping("/journey/edge/money")
    public Map<String, Object> journeyMoneyEdge() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.moneyEdge());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 药事库存链：过期批次是否会被发出、调拨一单两行、供应商退货库位、盘点过账。 */
    @PostMapping("/journey/edge/pharmacy")
    public Map<String, Object> journeyPharmacyEdge() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.pharmacyEdge());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 医技闭环：标本没到就录结果、没拍完先出报告、报告发布后改结果/重复审核、发布报告验签。 */
    @PostMapping("/journey/edge/medtech")
    public Map<String, Object> journeyMedtechEdge() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("data", journey.medtechEdge());
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    @GetMapping("/journey/status")
    public Map<String, Object> journeyStatus() {
        return journey.status();
    }

    @PostMapping("/journey/start")
    public Map<String, Object> journeyStart(@RequestParam(required = false) String mode,
                                            @RequestParam(required = false) Integer concurrency,
                                            @RequestParam(required = false) Integer minutes) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("code", 200);
            out.put("message", "已启动");
            out.put("data", journey.start(mode == null ? "journey" : mode,
                    concurrency == null ? 1 : concurrency,
                    minutes == null ? 0 : minutes));
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    @PostMapping("/journey/stop")
    public Map<String, Object> journeyStop() {
        journey.stop();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        out.put("message", "已停止");
        out.put("data", journey.status());
        return out;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return engine.status();
    }

    @PostMapping("/start")
    public Map<String, Object> start(@RequestParam(required = false) String mode,
                                     @RequestParam(required = false) Integer tps,
                                     @RequestParam(required = false) Integer concurrency,
                                     @RequestParam(required = false) Integer minutes) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            SimProfile profile = new SimProfile(
                    mode == null ? SimProfile.STEADY : mode,
                    tps == null ? props.getDefaultTps() : tps,
                    concurrency == null ? props.getDefaultConcurrency() : concurrency,
                    minutes == null ? props.getDefaultMinutes() : minutes);
            out.put("code", 200);
            out.put("message", "已启动");
            out.put("data", engine.start(profile));
        } catch (Exception e) {
            out.put("code", 500);
            out.put("message", e.getMessage());
        }
        return out;
    }

    @PostMapping("/stop")
    public Map<String, Object> stop() {
        engine.stop();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 200);
        out.put("message", "已停止");
        out.put("data", engine.status());
        return out;
    }
}
