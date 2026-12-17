package com.cs.simlab.biz.journey;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 住院床日费用：一天该收哪些项，以及按天补记到 HIS 记账台账。
 *
 * <p>住院费用在真账上不是"出院时一次性一笔"，而是每天滚出来的：床位费/护理费/诊查费
 * 一天一条，药品按续方，检验影像按频次，治疗耗材按实际执行。HIS 的护理待执行队列只给
 * "当天"的计划，补历史日只能走 {@code /charge/feeRecord/book}（按 sourceType+sourceId+itemCode 幂等）。
 *
 * <p>金额口径按三甲全院平均床日摆（约 2,200 元）：基础包是内科为主的床日（约 1,370 元，
 * 含床位/护理/诊查、抗感染与对症用药、常规检验、按频次穿插的影像、基础治疗与耗材），
 * 再按住院ID 稳定哈希给约 45% 的患者叠加一档手术/介入/输血/高值耗材，
 * 把外科与介入科室的量摊到全院平均上——不能人人都按手术科室的床日算。
 */
public final class WardDayCharge {

    private WardDayCharge() {
    }

    /**
     * 划账幂等键：入院ID 取低位再拼天数，避免 19 位雪花 ID ×100 溢出 Long。
     * 同一天重跑拿到同一 sourceId，HIS 侧判重不会重复记账。
     */
    public static long sourceId(long admissionId, int day) {
        return (admissionId % 100_000_000_000L) * 1_000L + Math.max(0, Math.min(day, 999));
    }

    /**
     * 一天的床日费用：code, name, itemType, price, unit, quantity, catalogType。
     *
     * @param admissionId 住院ID，用来稳定决定这位患者当天走不走手术/介入档
     * @param day         住院第几天（0 起），决定检验影像的频次
     */
    public static List<String[]> basket(long admissionId, int day) {
        List<String[]> rows = new ArrayList<>();
        // ── 固定项：住一天就有的床位、护理、诊查、监护 ──
        rows.add(new String[]{"BED-3", "床位费（三人间）", "7", "45.00", "日", "1", "1"});
        rows.add(new String[]{"NUR-L1", "一级护理", "7", "40.00", "日", "1", "1"});
        rows.add(new String[]{"IPD-ZC", "住院诊查费", "7", "25.00", "日", "1", "1"});
        rows.add(new String[]{"MON-ECG", "心电监护", "7", "60.00", "日", "1", "1"});
        rows.add(new String[]{"NUR-ORAL", "口腔护理", "7", "15.00", "次", "1", "1"});
        // ── 治疗：静脉通道、输液、给药、吸氧、理疗康复 ──
        rows.add(new String[]{"IV-GTT", "静脉输液", "7", "12.00", "次", "4", "1"});
        rows.add(new String[]{"IV-INJ", "静脉注射", "7", "8.00", "次", "2", "1"});
        rows.add(new String[]{"IV-PUMP", "微量泵输注", "7", "25.00", "次", "2", "1"});
        rows.add(new String[]{"TRT-BLOOD", "静脉采血", "7", "6.00", "次", "2", "1"});
        rows.add(new String[]{"TRT-GLU", "末梢血糖监测", "7", "5.00", "次", "4", "1"});
        rows.add(new String[]{"O2-NAS", "氧气吸入（中心供氧）", "7", "8.00", "小时", "12", "1"});
        rows.add(new String[]{"TRT-PT", "物理治疗（低中频）", "7", "35.00", "次", "2", "1"});
        rows.add(new String[]{"TRT-RH", "康复训练（床上被动）", "7", "45.00", "次", "1", "1"});
        rows.add(new String[]{"TRT-ACU", "针灸治疗", "7", "40.00", "次", "1", "1"});
        if (day % 2 == 0) {
            rows.add(new String[]{"TRT-NEB", "雾化吸入", "7", "35.00", "次", "2", "1"});
        }
        if (day % 3 == 0) {
            rows.add(new String[]{"TRT-DRESS", "换药（中）", "7", "45.00", "次", "1", "1"});
        }
        // ── 耗材 ──
        rows.add(new String[]{"CONS-IV", "一次性使用输液器", "8", "8.50", "套", "3", "2"});
        rows.add(new String[]{"CONS-SYR", "一次性注射器", "8", "3.50", "支", "4", "1"});
        rows.add(new String[]{"CONS-NEEDLE", "静脉留置针", "8", "38.00", "支", "1", "2"});
        rows.add(new String[]{"CONS-DRESS", "无菌敷贴", "8", "6.00", "片", "2", "1"});
        // ── 药品：抗感染 + 对症 + 营养 + 口服维持 ──
        rows.add(new String[]{"DRUG-CRO", "注射用头孢曲松钠 2.0g", "2", "56.79", "支", "2", "2"});
        rows.add(new String[]{"DRUG-OMZ", "注射用奥美拉唑钠 40mg", "2", "32.50", "支", "1", "2"});
        rows.add(new String[]{"DRUG-AMB", "盐酸氨溴索注射液 2ml", "2", "18.60", "支", "2", "2"});
        rows.add(new String[]{"DRUG-VIT", "复方氨基酸注射液 250ml", "2", "68.00", "瓶", "1", "2"});
        rows.add(new String[]{"DRUG-FAT", "中/长链脂肪乳注射液 250ml", "2", "45.00", "瓶", "1", "2"});
        rows.add(new String[]{"DRUG-GLU", "葡萄糖注射液 5% 250ml", "2", "6.80", "瓶", "2", "1"});
        rows.add(new String[]{"DRUG-NS", "氯化钠注射液 0.9% 250ml", "2", "4.50", "瓶", "3", "1"});
        rows.add(new String[]{"DRUG-TCM", "注射用血栓通（冻干）", "3", "52.00", "支", "2", "2"});
        rows.add(new String[]{"DRUG-ORAL", "阿托伐他汀钙片 20mg", "2", "6.50", "片", "2", "1"});
        // ── 检验：入院常规每日、生化与凝血按频次 ──
        rows.add(new String[]{"LAB-CBC", "血常规（五分类）", "6", "25.00", "项", "1", "1"});
        rows.add(new String[]{"LAB-ELEC", "电解质六项", "6", "45.00", "项", "1", "1"});
        rows.add(new String[]{"LAB-URINE", "尿常规", "6", "15.00", "项", "1", "1"});
        if (day % 2 == 0) {
            rows.add(new String[]{"LAB-BIO", "生化全套", "6", "150.00", "项", "1", "1"});
        }
        if (day % 2 == 0) {
            rows.add(new String[]{"LAB-LFT", "肝功能八项", "6", "90.00", "项", "1", "1"});
        }
        if (day % 3 == 0) {
            rows.add(new String[]{"LAB-COAG", "凝血四项", "6", "60.00", "项", "1", "1"});
        }
        if (day % 2 == 0) {
            rows.add(new String[]{"LAB-MYO", "心肌酶谱", "6", "80.00", "项", "1", "1"});
        }
        if (day % 3 == 0) {
            rows.add(new String[]{"LAB-PCT", "降钙素原（PCT）", "6", "120.00", "项", "1", "1"});
        }
        if (day % 3 == 0) {
            rows.add(new String[]{"LAB-BG", "血气分析", "6", "60.00", "项", "1", "1"});
        }
        // ── 检查：按频次排，不是每天都做全套 ──
        if (day % 4 == 1) {
            rows.add(new String[]{"EXAM-CXR", "胸部正位片", "5", "80.00", "次", "1", "1"});
        }
        if (day % 5 == 2) {
            rows.add(new String[]{"EXAM-US", "腹部彩超（肝胆胰脾肾）", "5", "120.00", "次", "1", "1"});
        }
        if (day % 5 == 3) {
            rows.add(new String[]{"EXAM-ECHO", "心脏彩超", "5", "220.00", "次", "1", "1"});
        }
        if (day % 6 == 3) {
            rows.add(new String[]{"EXAM-CT", "胸部CT平扫", "5", "380.00", "次", "1", "1"});
        }
        // ── 手术/介入/输血/高值耗材档：按住院ID稳定分档，约 45% 的患者当天带一档 ──
        String[] extra = specialOf(admissionId, day);
        if (extra != null) {
            rows.add(extra);
        }
        return rows;
    }

    /**
     * 手术科室当日加成项。用住院ID 稳定哈希，保证同一患者同一天重跑拿到同一档，
     * 幂等判重仍成立；不同天会换档，模拟手术日、介入日、输血日的差异。
     */
    private static String[] specialOf(long admissionId, int day) {
        long h = Math.abs(admissionId / 1_000L + day * 7_919L);
        if (h % 100 >= 45) {
            return null;
        }
        return switch ((int) (h % 5)) {
            case 0 -> new String[]{"OPR-ENDO", "胃镜检查（含活检）", "7", "480.00", "次", "1", "1"};
            case 1 -> new String[]{"OPR-INTERV", "冠状动脉造影术", "7", "2800.00", "次", "1", "1"};
            case 2 -> new String[]{"BLD-FFP", "新鲜冰冻血浆 200ml", "7", "820.00", "袋", "1", "1"};
            case 3 -> new String[]{"DRUG-ALB", "人血白蛋白 10g", "2", "420.00", "瓶", "1", "2"};
            default -> new String[]{"OPR-ORTH", "骨科外固定材料（组合）", "8", "1650.00", "套", "1", "2"};
        };
    }

    /**
     * 给一位在院患者补记某一天的床日费用，返回成功笔数。
     */
    public static int chargeDay(JsonHttp http, RoleSession operator, long admissionId, long patientId,
                                String patientNo, String patientName, Long deptId, String deptName,
                                Long doctorId, String doctorName, int day, String remark) {
        return chargeRows(http, operator, admissionId, patientId, patientNo, patientName, deptId, deptName,
                doctorId, doctorName, day, null, basket(admissionId, day), remark);
    }

    /**
     * 按给定费用行补记某一天费用；bookTime 非空时落到指定日期（补历史日缺失的日清单）。
     */
    public static int chargeRows(JsonHttp http, RoleSession operator, long admissionId, long patientId,
                                 String patientNo, String patientName, Long deptId, String deptName,
                                 Long doctorId, String doctorName, int day, LocalDateTime bookTime,
                                 List<String[]> rows, String remark) {
        if (operator == null) {
            return 0;
        }
        long srcId = sourceId(admissionId, day);
        int ok = 0;
        for (String[] row : rows) {
            ObjectNode body = http.mapper().createObjectNode();
            body.put("patientId", patientId);
            body.put("patientNo", patientNo == null ? "" : patientNo);
            body.put("patientName", patientName);
            body.put("encounterType", 2);
            body.put("encounterId", admissionId);
            if (deptId != null && deptId > 0) {
                body.put("deptId", deptId);
            }
            if (deptName != null && !deptName.isBlank()) {
                body.put("deptName", deptName);
            }
            if (doctorId != null && doctorId > 0) {
                body.put("doctorId", doctorId);
            }
            if (doctorName != null && !doctorName.isBlank()) {
                body.put("doctorName", doctorName);
            }
            body.put("itemType", Integer.parseInt(row[2]));
            body.put("itemCode", row[0]);
            body.put("itemName", row[1]);
            body.put("unit", row[4]);
            body.put("price", new BigDecimal(row[3]));
            body.put("quantity", new BigDecimal(row[5]));
            body.put("sourceType", 8);
            body.put("sourceId", srcId);
            body.put("catalogType", Integer.parseInt(row[6]));
            if (bookTime != null) {
                body.put("bookTime", bookTime.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            }
            body.put("remark", remark);
            CallResult r = http.post("/charge/feeRecord/book", operator.token(), body.toString());
            if (r.bizCode() == 200) {
                ok++;
            }
        }
        return ok;
    }
}
