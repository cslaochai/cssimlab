package com.cs.simlab.web;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 设备上报「检查完成」时的影像元数据校验。
 *
 * <p>接真机后这些字段来自 MPPS / DICOM 报文，不一定自洽：StudyUID 可能缺失或被截断，
 * 序列清单可能漏、imageCount 可能与各序列求和对不上。业务侧不能盲信，否则回填给 HIS 的
 * 图像数会和 PACS 实际张数不符，报告与图像对不上账。
 *
 * <p>口径：StudyUID 非法直接拒绝回填（没有 UID 就没法追溯那一组图）；序列缺失或张数
 * 不一致只告警，并以「序列求和」为准回填——求和值来自逐条明细，比汇总字段可信。
 */
public final class ImagingStudyMetadata {

    public record Check(String studyUid, int imageCount, boolean studyUidValid,
                        boolean seriesValid, boolean countConsistent, String reason) {
        /** UID 与序列清单都可用，才允许回填。 */
        public boolean acceptable() {
            return studyUidValid && seriesValid;
        }
    }

    private ImagingStudyMetadata() {
    }

    public static Check check(JsonNode data) {
        String uid = data.path("studyUid").asText("").trim();
        boolean uidOk = isDicomUid(uid);

        JsonNode series = data.path("series");
        int sum = 0;
        boolean seriesOk = series.isArray() && series.size() > 0;
        if (seriesOk) {
            for (JsonNode s : series) {
                int n = s.path("instanceCount").asInt(0);
                if (n <= 0 || s.path("sopClass").asText("").isBlank()) {
                    seriesOk = false;
                    break;
                }
                sum += n;
            }
        }

        int declared = data.path("imageCount").asInt(0);
        boolean consistent = seriesOk && declared == sum;
        int count = seriesOk ? sum : Math.max(0, declared);

        String reason;
        if (!uidOk) {
            reason = "StudyUID 不是合法 DICOM UID";
        } else if (!seriesOk) {
            reason = "序列清单缺失或 instanceCount 非法";
        } else if (!consistent) {
            reason = "imageCount=" + declared + " 与序列求和 " + sum + " 不一致";
        } else {
            reason = "";
        }
        return new Check(uid, count, uidOk, seriesOk, consistent, reason);
    }

    /** DICOM UID：数字段以点分隔、至少三段、总长不超过 64；唯一性由内容本身保证。 */
    static boolean isDicomUid(String uid) {
        if (uid == null || uid.isBlank() || uid.length() > 64) {
            return false;
        }
        String[] parts = uid.split("\\.");
        if (parts.length < 3) {
            return false;
        }
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 20) {
                return false;
            }
            for (int i = 0; i < p.length(); i++) {
                if (!Character.isDigit(p.charAt(i))) {
                    return false;
                }
            }
        }
        return true;
    }
}
