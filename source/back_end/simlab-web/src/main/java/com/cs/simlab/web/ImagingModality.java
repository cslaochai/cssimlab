package com.cs.simlab.web;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 检查单是不是影像设备做的、是哪一类影像设备。
 *
 * <p>真实 RIS 靠检查项目字典映射到机房（预约规则），仿真里没有字典，只能按项目名、
 * 科室、部位、编码推断。三条规矩：
 * 排除名单优先 —— 「心电图室」不能被编码里的 CT 字样带偏；
 * 科室明确时以科室为准 —— 超声科的「腹部检查」就是超声，不用再猜；
 * 认不出就不派 —— 宁可让这张单走人工登记，也不要把单子塞进 CT 的工作列表。
 */
public final class ImagingModality {

    /** 明确不走影像设备的项目：各有独立采集工作站。 */
    private static final String[] NON_IMAGING = {
            "心电", "脑电", "肌电", "内镜", "胃镜", "肠镜", "支气管镜",
            "肺功能", "骨密度", "听力", "眼底照相", "病理"
    };

    private ImagingModality() {
    }

    /**
     * @return {@code ct} / {@code mri} / {@code dr} / {@code ultrasound}；非影像类返回 {@code null}
     */
    public static String infer(JsonNode data) {
        if (data == null) {
            return null;
        }
        String item = data.path("inspectionItemName").asText("");
        String dept = data.path("inspectionDeptName").asText("");
        String part = data.path("bodyPart").asText("");
        String code = data.path("inspectionItemCode").asText("");
        String text = (item + " " + dept + " " + part + " " + code).toUpperCase();
        for (String k : NON_IMAGING) {
            if (text.contains(k)) {
                return null;
            }
        }
        if (dept.contains("超声")) {
            return "ultrasound";
        }
        if (text.contains("MRI") || text.contains("磁共振")) {
            return "mri";
        }
        if (text.contains("CT")) {
            return "ct";
        }
        // DR 的编码前缀与项目名都不带「DR」二字：XR001 / CR002 是放射摄片编码，
        // 「正位片 / 侧位片 / 平片 / 钼靶」是摄片项目名，只认字面 DR 会把九成放射单漏掉
        if (code.startsWith("XR") || code.startsWith("CR") || code.startsWith("DR")) {
            return "dr";
        }
        if (text.contains("DR") || text.contains("摄片") || text.contains("X线")
                || text.contains("X光") || text.contains("平片")
                || text.contains("正位片") || text.contains("侧位片")
                || text.contains("斜位片") || text.contains("轴位片")
                || text.contains("钼靶") || text.contains("透视")) {
            return "dr";
        }
        if (text.contains("超声") || text.contains("彩超") || text.contains("B超")
                || text.contains("多普勒")) {
            return "ultrasound";
        }
        return null;
    }

    public static boolean isImaging(JsonNode data) {
        return infer(data) != null;
    }
}
