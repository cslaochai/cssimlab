package com.cs.simlab.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** 影像类型推断：HIS 的检查项目编码/名称离 DICOM 模态很远，规则错了就整类单不派。 */
class ImagingModalityTest {

    private final ObjectMapper om = new ObjectMapper();

    private ObjectNode rec(String code, String name, String dept, String part) {
        ObjectNode n = om.createObjectNode();
        n.put("inspectionItemCode", code);
        n.put("inspectionItemName", name);
        n.put("inspectionDeptName", dept);
        n.put("bodyPart", part);
        return n;
    }

    @Test
    void 放射摄片按编码前缀和项目名识别为DR() {
        // XR001「胸部正位片」字面不含 DR/X线/平片，这是真实字典里的写法
        assertEquals("dr", ImagingModality.infer(rec("XR001", "胸部正位片", "放射科", "胸部")));
        assertEquals("dr", ImagingModality.infer(rec("CR002", "腰椎侧位片", "放射科", "腰椎")));
        assertEquals("dr", ImagingModality.infer(rec("DR001", "骨盆平片", "放射科", "骨盆")));
        assertEquals("dr", ImagingModality.infer(rec("MM001", "乳腺钼靶", "放射科", "乳腺")));
    }

    @Test
    void CT与MRI不被编码前缀带偏() {
        assertEquals("ct", ImagingModality.infer(rec("CT001", "胸部CT平扫", "放射科", "胸部")));
        assertEquals("mri", ImagingModality.infer(rec("MR001", "头颅磁共振", "放射科", "头颅")));
    }

    @Test
    void 超声以科室为准() {
        assertEquals("ultrasound", ImagingModality.infer(rec("US001", "腹部检查", "超声医学科", "腹部")));
    }

    @Test
    void 非影像项目一律不派() {
        assertNull(ImagingModality.infer(rec("ECG001", "十二导联心电图", "心电图室", "心脏")));
        assertNull(ImagingModality.infer(rec("ENDO001", "胃镜检查", "内镜中心", "胃")));
        assertNull(ImagingModality.infer(rec("LAB001", "血常规", "检验科", "血液")));
    }
}
