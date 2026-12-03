package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 影像设备工作列表口径：接单后以检查号上机、重复下发幂等、在扫单不可撤销、
 * 无预约时回落本地检查号（这类单不产生 HIS 结果）。
 *
 * <p>不连 broker：publish 在未连接时静默返回，状态都在内存里，断言的是设备行为本身。
 */
class ImagingWorklistTest {

    private final ObjectMapper json = new ObjectMapper();

    private ScheduledExecutorService scheduler;
    private ImagingScanner scanner;

    @BeforeEach
    void setUp() throws Exception {
        DevicePlatformProperties props = new DevicePlatformProperties();
        props.setBroker("tcp://127.0.0.1:1883");
        props.setClientIdPrefix("unit-test");
        props.setTopicPrefix("his/iot");
        props.setSeed(7L);
        scheduler = Executors.newSingleThreadScheduledExecutor();
        scanner = new ImagingScanner(props, scheduler, "ct", "CT-UNIT", "CT室9", 60_000);
    }

    @AfterEach
    void tearDown() {
        try {
            scanner.close();
        } catch (Exception ignored) {
        }
        scheduler.shutdownNow();
    }

    @DisplayName("接单后以检查号上机，重复下发不追加队列")
    @Test
    void assignBindsAccessionNumber() {
        scanner.onCommand(assign("JY20261130000001"));
        assertEquals(1, scanner.statusExtra().get("worklistSize"));

        // HIS 补发 ARRIVED 时工作列表会被重复下发，必须幂等
        scanner.onCommand(assign("JY20261130000001"));
        assertEquals(1, scanner.statusExtra().get("worklistSize"));

        advanceToScanning();
        assertEquals("JY20261130000001", scanner.currentAccession());
        assertEquals(0, scanner.statusExtra().get("worklistSize"));
        assertTrue(scanner.localExamRef().startsWith("JY"));
        // 检查号不进设备状态：遥测只报设备自身
        assertFalse(scanner.statusExtra().containsKey("currentAccession"));
        assertFalse(scanner.statusExtra().containsKey("examRef"));
    }

    @DisplayName("正在扫描的检查不能被撤销，排队的可以")
    @Test
    void cancelOnlyWorksBeforeStudyStarts() {
        scanner.onCommand(assign("JY20261130000002"));
        scanner.onCommand(assign("JY20261130000003"));
        advanceToScanning();

        scanner.onCommand(cancel("JY20261130000002"));
        // 在扫的那一单不能被撤掉
        assertEquals("JY20261130000002", scanner.currentAccession());

        scanner.onCommand(cancel("JY20261130000003"));
        // 排队的那一单被移除
        assertEquals(0, scanner.statusExtra().get("worklistSize"));
    }

    @DisplayName("无预约时自由扫描，检查号回落本地序列")
    @Test
    void freeScanWithoutWorklist() {
        advanceToScanning();
        assertEquals("", scanner.currentAccession());
        String ref = scanner.localExamRef();
        assertTrue(ref.startsWith("EX-"), "无单时检查号应为本地序列，实际 " + ref);
        assertFalse(ref.startsWith("JY"), "无单时不应出现 HIS 检查号");
    }

    /**
     * 推进物理过程到"扫描中"。预热 2~4 拍，扫描至少 6 拍，
     * 所以推 6 拍时一定已上机且尚未扫完，不会出现"刚好结束"的边界。
     */
    private void advanceToScanning() {
        for (int i = 0; i < 6; i++) {
            scanner.tick();
        }
    }

    private ObjectNode assign(String accession) {
        ObjectNode cmd = json.createObjectNode();
        cmd.put("requestId", "mwl-" + accession);
        cmd.put("type", "MWL_ASSIGN");
        ObjectNode data = cmd.putObject("data");
        data.put("accessionNumber", accession);
        data.put("recordId", 123456L);
        data.put("patientName", "张*");
        data.put("sex", 1);
        data.put("age", 56);
        data.put("itemCode", "CT001");
        data.put("itemName", "胸部CT平扫");
        data.put("bodyPart", "胸部");
        data.put("scheduledAt", "2026-11-30 10:20:00");
        return cmd;
    }

    private ObjectNode cancel(String accession) {
        ObjectNode cmd = json.createObjectNode();
        cmd.put("requestId", "cancel-" + accession);
        cmd.put("type", "MWL_CANCEL");
        cmd.putObject("data").put("accessionNumber", accession);
        return cmd;
    }
}
