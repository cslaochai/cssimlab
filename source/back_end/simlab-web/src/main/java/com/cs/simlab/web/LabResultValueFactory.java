package com.cs.simlab.web;

import com.cs.simlab.common.util.SimRand;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 按检验明细参考区间生成设备回传值。
 *
 * <p>只用于仿真仪器/LIS：数值项在区间内抽样，少量结果落到区间外；定性项以阴性/正常为主。
 * HIS 收到后仍会按自己的参考范围重新判定异常标志，不信仿真侧传入的结论。
 */
final class LabResultValueFactory {

    private static final Pattern NUMBER = Pattern.compile("(\\d+(?:\\.\\d+)?)");

    private LabResultValueFactory() {
    }

    static String generate(String itemName, String referenceRange, double abnormalRatio) {
        String ref = referenceRange == null ? "" : referenceRange.trim();
        List<Double> numbers = extractNumbers(ref);
        boolean numericShape = numbers.size() >= 2
                || (numbers.size() == 1 && ref.matches(".*[<>≤≥].*"));
        if (!numericShape && isQualitative(ref)) {
            if (SimRand.r().nextDouble() < abnormalRatio) {
                return ref.contains("阳") ? "阳性" : "异常";
            }
            if (ref.contains("阴")) {
                return "阴性";
            }
            if (ref.contains("正常")) {
                return "正常";
            }
            return "阴性";
        }

        if (numbers.size() >= 2) {
            double low = numbers.get(0);
            double high = numbers.get(1);
            if (low > high) {
                double t = low;
                low = high;
                high = t;
            }
            if (high <= low) {
                return format(low, scaleOf(ref));
            }
            if (SimRand.r().nextDouble() < abnormalRatio) {
                boolean highAbnormal = SimRand.r().nextBoolean();
                double span = high - low;
                double value = highAbnormal
                        ? high + span * (0.05 + SimRand.r().nextDouble() * 0.18)
                        : Math.max(0, low - span * (0.05 + SimRand.r().nextDouble() * 0.18));
                return format(value, scaleOf(ref));
            }
            return format(low + (high - low) * (0.08 + SimRand.r().nextDouble() * 0.84), scaleOf(ref));
        }

        if (numbers.size() == 1) {
            double bound = numbers.get(0);
            boolean upper = ref.contains("<") || ref.contains("≤") || ref.contains("不高于");
            if (upper) {
                double factor = SimRand.r().nextDouble() < abnormalRatio
                        ? 1.05 + SimRand.r().nextDouble() * 0.2
                        : 0.45 + SimRand.r().nextDouble() * 0.45;
                return format(Math.max(0, bound * factor), scaleOf(ref));
            }
            double factor = SimRand.r().nextDouble() < abnormalRatio
                    ? 0.55 + SimRand.r().nextDouble() * 0.3
                    : 1.02 + SimRand.r().nextDouble() * 0.35;
            return format(Math.max(0, bound * factor), scaleOf(ref));
        }

        if (itemName != null && (itemName.contains("颜色") || itemName.contains("外观"))) {
            return "淡黄";
        }
        return "正常";
    }

    private static boolean isQualitative(String ref) {
        return ref.contains("阴") || ref.contains("阳") || ref.contains("正常")
                || ref.contains("阴性") || ref.contains("阳性");
    }

    private static List<Double> extractNumbers(String text) {
        Matcher matcher = NUMBER.matcher(text);
        List<Double> values = new ArrayList<>();
        while (matcher.find()) {
            try {
                values.add(Double.parseDouble(matcher.group(1)));
            } catch (NumberFormatException ignored) {
                // 跳过无法解析的片段
            }
        }
        return values;
    }

    private static int scaleOf(String text) {
        Matcher matcher = NUMBER.matcher(text);
        int scale = 0;
        while (matcher.find()) {
            String token = matcher.group(1);
            int dot = token.indexOf('.');
            if (dot >= 0) {
                scale = Math.max(scale, token.length() - dot - 1);
            }
        }
        return Math.min(scale, 3);
    }

    private static String format(double value, int scale) {
        if (scale <= 0) {
            return String.valueOf(Math.round(value));
        }
        return String.format("%." + scale + "f", value);
    }
}
