package com.cs.simlab.biz.journey;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 重症医学科（ICU）床日费用：ICU 住一天该收哪些项，按「停留天数 × 床日单价」一次性补记到 HIS 记账台账。
 *
 * <p>为什么必须补：ICU 患者从急诊直收进科，没走住院日清单那条路（病区日清单由
 * {@link WardDayCharge} 逐日滚账），于是这次住院在收费域里一笔应收都没有——出院结算会直接
 * 回「该就诊下没有待结算的费用」，患者永远办不完出院。ICU 床日费在真实 HIS 里也是
 * 「重症监护 + 特级护理 + 监护仪 + 床位」按天滚动，出科结算前财务照日清单核一遍。
 *
 * <p>记账幂等：sourceId 用 {@link WardDayCharge#sourceId(long, int)} 的 day=900 槽位
 * （病区日清单只占 0~99），同一患者同一 stay 重复计费不会重复落账；
 * 数量直接取「天数」，所以一位患者在 L1 里是 5~7 行，不是一天一行。
 */
public final class IcuDayCharge {

    /** ICU 费用占用的 day 槽位：与病区日清单（0~99）错开，避免同入院同项目的幂等键相撞。 */
    private static final int ICU_DAY_SLOT = 900;

    private IcuDayCharge() {
    }

    /**
     * 一天的 ICU 床日费用：code, name, itemType, price, unit, 每日数量, catalogType。
     *
     * @param stayId ICU 在科记录 ID：用来稳定决定这位患者带不带呼吸机/CRRT/白蛋白档，
     *               同一患者重跑拿到同一档，幂等判重不会被"换档"打断
     */
    public static List<String[]> basket(long stayId) {
        List<String[]> rows = new ArrayList<>();
        // ── 固定项：ICU 住一天就有的床位、特级护理、心电监护、住院诊查 ──
        rows.add(new String[]{"BED-ICU", "重症监护床位费", "7", "220.00", "日", "1", "1"});
        rows.add(new String[]{"NUR-SPEC", "特级护理", "7", "120.00", "日", "1", "1"});
        rows.add(new String[]{"MON-ECG", "心电监护", "7", "60.00", "日", "1", "1"});
        rows.add(new String[]{"IPD-ZC", "住院诊查费", "7", "25.00", "日", "1", "1"});
        // ── 每日监测：血气 + 输液耗材（ICU 每天至少两次血气） ──
        rows.add(new String[]{"LAB-BG", "血气分析", "6", "60.00", "次", "2", "1"});
        rows.add(new String[]{"CONS-IV", "一次性使用输液器", "8", "8.50", "套", "2", "2"});
        // ── 重症加成档：按 stayId 稳定分档，约 80% 的 ICU 停留带一档高值治疗 ──
        String[] extra = specialOf(stayId);
        if (extra != null) {
            rows.add(extra);
        }
        return rows;
    }

    /** 重症治疗加成项：呼吸机、CRRT、白蛋白，按 stayId 稳定哈希分档。 */
    private static String[] specialOf(long stayId) {
        long h = Math.abs(stayId / 1_000L);
        if (h % 100 >= 80) {
            return null;
        }
        return switch ((int) (h % 3)) {
            case 0 -> new String[]{"TRT-VENT", "有创呼吸机治疗", "7", "600.00", "日", "1", "1"};
            case 1 -> new String[]{"TRT-CRRT", "连续性血液净化（CRRT）", "7", "1200.00", "次", "1", "1"};
            default -> new String[]{"DRUG-ALB", "人血白蛋白 10g", "2", "420.00", "瓶", "1", "2"};
        };
    }

    /**
     * 给一位 ICU 患者补记整段停留的床日费用，返回成功笔数。
     *
     * @param days ICU 停留天数（仿真压缩口径：1 分钟≈1 天），至少 1 天
     */
    public static int chargeStay(JsonHttp http, RoleSession operator, long stayId, long admissionId,
                                 long patientId, String patientNo, String patientName,
                                 Long deptId, String deptName, Long doctorId, String doctorName,
                                 int days, String remark) {
        if (operator == null || patientId <= 0 || admissionId <= 0) {
            return 0;
        }
        int stayDays = Math.max(1, Math.min(days, 90));
        long srcId = WardDayCharge.sourceId(admissionId, ICU_DAY_SLOT);
        int ok = 0;
        for (String[] row : basket(stayId)) {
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
            body.put("quantity", new BigDecimal(row[5]).multiply(new BigDecimal(stayDays)));
            body.put("sourceType", 8);
            body.put("sourceId", srcId);
            body.put("catalogType", Integer.parseInt(row[6]));
            body.put("remark", remark);
            CallResult r = http.post("/charge/feeRecord/book", operator.token(), body.toString());
            if (r.bizCode() == 200) {
                ok++;
            }
        }
        return ok;
    }
}