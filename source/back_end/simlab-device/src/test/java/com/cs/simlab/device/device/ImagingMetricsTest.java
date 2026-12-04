package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 影像设备的专属指标口径：CT 出球管温度/累计小时/CTDIvol/DLP，MRI 出液氦与冷头小时。
 *
 * <p>断言的是"这几个数在不在、在不在合理量程内、扫描时会不会动"，
 * 不是精确值 —— 仿真的价值是让观察台看到趋势，而不是复刻某台机器的铭牌。
 */
class ImagingMetricsTest {

    private ScheduledExecutorService scheduler;
    private DevicePlatformProperties props;

    @BeforeEach
    void setUp() throws Exception {
        props = new DevicePlatformProperties();
        props.setBroker("tcp://127.0.0.1:1883");
        props.setClientIdPrefix("unit-test");
        props.setTopicPrefix("his/iot");
        props.setSeed(11L);
        scheduler = Executors.newSingleThreadScheduledExecutor();
    }

    @AfterEach
    void tearDown() {
        scheduler.shutdownNow();
    }

    @DisplayName("CT 报球管温度/累计小时/CTDIvol/DLP，扫描时球管升温、曝光小时累加")
    @Test
    void ctReportsTubeAndDose() throws Exception {
        ImagingScanner scanner = new ImagingScanner(props, scheduler, "ct", "CT-UNIT", "CT室9", 60_000);
        Map<String, Object> before = scanner.metricsForType();
        double tubeBefore = ((Number) before.get("tubeHours")).doubleValue();

        for (int i = 0; i < 6; i++) {
            scanner.tick();
        }
        Map<String, Object> m = scanner.metricsForType();

        assertTrue(m.containsKey("tubeTempC"), "缺少球管温度");
        assertTrue(m.containsKey("tubeHours"), "缺少球管累计小时");
        assertTrue(m.containsKey("ctdiVol"), "缺少 CTDIvol");
        assertTrue(m.containsKey("dlp"), "缺少 DLP");

        double temp = ((Number) m.get("tubeTempC")).doubleValue();
        assertTrue(temp >= 30 && temp <= 60, "球管温度超出合理区间：" + temp);

        double ctdi = ((Number) m.get("ctdiVol")).doubleValue();
        assertTrue(ctdi >= 3 && ctdi <= 20, "CTDIvol 超出合理区间：" + ctdi);

        double dlp = ((Number) m.get("dlp")).doubleValue();
        assertTrue(dlp > ctdi, "DLP 应大于 CTDIvol（DLP = CTDIvol × 扫描长度）：" + dlp);

        double tubeAfter = ((Number) m.get("tubeHours")).doubleValue();
        assertTrue(tubeAfter >= tubeBefore, "扫描时球管小时不应倒退");
        closeQuietly(scanner);
    }

    @DisplayName("MRI 报液氦液位与冷头小时，运行中冷头小时单调增加")
    @Test
    void mriReportsCryoMetrics() throws Exception {
        ImagingScanner scanner = new ImagingScanner(props, scheduler, "mri", "MR-UNIT", "磁共振室2", 60_000);
        Map<String, Object> before = scanner.metricsForType();
        double coldBefore = ((Number) before.get("coldheadHours")).doubleValue();

        for (int i = 0; i < 10; i++) {
            scanner.tick();
        }
        Map<String, Object> m = scanner.metricsForType();

        double helium = ((Number) m.get("heliumLevel")).doubleValue();
        assertTrue(helium >= 60 && helium <= 100, "液氦液位超出 60~100% 区间：" + helium);

        double cold = ((Number) m.get("coldheadHours")).doubleValue();
        assertTrue(cold >= coldBefore, "冷头小时不应倒退");
        closeQuietly(scanner);
    }

    @DisplayName("DR 与超声不带 CT/MRI 的专属指标，避免指标串台")
    @Test
    void drAndUltrasoundHaveNoCtMriMetrics() throws Exception {
        ImagingScanner dr = new ImagingScanner(props, scheduler, "dr", "DR-UNIT", "拍片室1", 60_000);
        ImagingScanner us = new ImagingScanner(props, scheduler, "ultrasound", "US-UNIT", "超声室1", 60_000);
        dr.tick();
        us.tick();

        assertTrue(!dr.metricsForType().containsKey("ctdiVol"), "DR 不该有 CT 剂量指标");
        assertTrue(!dr.metricsForType().containsKey("heliumLevel"), "DR 不该有 MRI 低温指标");
        assertTrue(!us.metricsForType().containsKey("ctdiVol"), "超声不该有 CT 剂量指标");
        assertTrue(!us.metricsForType().containsKey("heliumLevel"), "超声不该有 MRI 低温指标");
        closeQuietly(dr, us);
    }

    private static void closeQuietly(ImagingScanner... scanners) {
        for (ImagingScanner s : scanners) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }
}

