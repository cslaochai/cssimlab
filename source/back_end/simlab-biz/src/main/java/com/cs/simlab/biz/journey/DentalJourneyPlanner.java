package com.cs.simlab.biz.journey;

import java.util.ArrayList;
import java.util.List;

/**
 * 口腔科门诊旅程的专科目录选择器。
 *
 * <p>通用 JourneyRunner 以前按全院价格带随机挑检验/检查/药品，牙周炎患者会被开成膝关节片、
 * 甲状腺抗体和降压药。口腔科的检查、用药和椅旁处置必须按诊断收口；没有合适项目时宁可不拍、
 * 不开药，也不能从通用池里硬凑。
 */
final class DentalJourneyPlanner {

    private static final String[] LOWER_MOLARS = {"36", "46", "37", "47"};
    private static final String[] CARIES_SURFACES = {"颌面", "近中邻面", "远中邻面", "颊面"};

    private DentalJourneyPlanner() {
    }

    static boolean isDental(String deptName) {
        return deptName != null && (deptName.contains("口腔") || deptName.contains("牙科"));
    }

    static boolean isExtractionOrSurgery(String diagnosis) {
        return containsAny(diagnosis, "拔牙", "阻生齿", "拔除", "牙槽外科", "种植");
    }

    static List<MasterDataService.PriceItem> labs(String diagnosis,
                                                   List<MasterDataService.PriceItem> pool) {
        List<MasterDataService.PriceItem> out = new ArrayList<>();
        if (isExtractionOrSurgery(diagnosis)) {
            addIfPresent(out, pool, "血常规");
            addIfPresent(out, pool, "凝血");
            if (containsAny(diagnosis, "感染", "脓肿", "发热", "冠周炎")) {
                addIfPresent(out, pool, "C反应蛋白");
            }
        }
        // 普通龋齿、牙髓炎、牙周炎没有全身手术指征，不常规开甲功、血沉、血糖和生化。
        return List.copyOf(out);
    }

    static List<MasterDataService.PriceItem> inspections(String diagnosis,
                                                          List<MasterDataService.PriceItem> pool) {
        List<MasterDataService.PriceItem> out = new ArrayList<>();
        if (containsAny(diagnosis, "牙周炎")) {
            addIfPresent(out, pool, "曲面断层", "全景", "颌面部CT");
            return List.copyOf(out);
        }
        if (containsAny(diagnosis, "牙髓炎", "根尖周", "龋齿", "龋病", "牙体")) {
            addIfPresent(out, pool, "根尖片", "曲面断层", "颌面部CT");
            return List.copyOf(out);
        }
        if (isExtractionOrSurgery(diagnosis)) {
            addIfPresent(out, pool, "锥形束", "CBCT", "曲面断层", "根尖片", "颌面部CT");
        }
        return List.copyOf(out);
    }

    static List<MasterDataService.Drug> medications(String diagnosis,
                                                     List<MasterDataService.Drug> western) {
        List<MasterDataService.Drug> out = new ArrayList<>();
        if (containsAny(diagnosis, "牙周炎", "牙龈炎", "冠周炎")) {
            addDrug(out, western, "氯己定", "含漱");
            if (containsAny(diagnosis, "脓肿", "感染", "发热", "冠周炎")) {
                addDrug(out, western, "阿莫西林");
                addDrug(out, western, "甲硝唑");
            }
            return List.copyOf(out);
        }
        if (containsAny(diagnosis, "牙髓炎", "根尖周", "拔牙", "拔除")) {
            addDrug(out, western, "布洛芬", "对乙酰氨基酚", "洛索洛芬", "塞来昔布");
            if (containsAny(diagnosis, "脓肿", "感染", "发热", "根尖周炎")) {
                addDrug(out, western, "阿莫西林");
                addDrug(out, western, "甲硝唑");
            }
        }
        // 单纯龋齿充填不需要口服药；目录里没有含漱液/止痛药时也不允许回退到全院随机药。
        return List.copyOf(out);
    }

    static List<ChairProcedure> procedures(long registId, String diagnosis) {
        List<ChairProcedure> out = new ArrayList<>();
        if (containsAny(diagnosis, "牙周炎", "牙龈炎")) {
            out.add(new ChairProcedure("TRD01", "FULL", "", "全口"));
            if (containsAny(diagnosis, "脓肿", "冠周炎")) {
                out.add(new ChairProcedure("TRD05", toothFor(registId), "牙周袋", "局部牙周冲洗上药"));
            }
            return List.copyOf(out);
        }
        if (containsAny(diagnosis, "牙髓炎", "根尖周")) {
            String tooth = toothFor(registId);
            out.add(new ChairProcedure("TRD07", tooth, "根管", tooth + "牙位根管治疗"));
            return List.copyOf(out);
        }
        if (containsAny(diagnosis, "龋齿", "龋病")) {
            String tooth = toothFor(registId);
            String surface = stablePick(registId, CARIES_SURFACES);
            out.add(new ChairProcedure("TRD03", tooth, surface, tooth + "牙位" + surface + "充填"));
        }
        return List.copyOf(out);
    }

    static List<ToothMark> examTeeth(long registId, String diagnosis) {
        if (containsAny(diagnosis, "龋齿", "牙髓炎", "根尖周")) {
            String note = containsAny(diagnosis, "牙髓炎")
                    ? "深龋近髓，探痛明显，建议根管治疗"
                    : "龋坏达牙本质层，建议充填治疗";
            return List.of(new ToothMark(toothFor(registId), 2, note));
        }
        return List.of();
    }

    static String examRemark(String diagnosis) {
        if (containsAny(diagnosis, "牙周炎")) {
            return "全口牙龈红肿，探诊出血，可及牙周袋及牙石；建议全口洁治并进行口腔卫生宣教。";
        }
        if (containsAny(diagnosis, "牙髓炎")) {
            return "患牙深龋近髓，冷热刺激痛明显，叩诊轻度不适；建议根管治疗。";
        }
        if (containsAny(diagnosis, "龋齿", "龋病")) {
            return "患牙可见龋坏，探诊酸软，未见明显穿髓点；建议去腐充填。";
        }
        return "口腔检查未见明显异常。";
    }

    static String treatmentPlan(String diagnosis) {
        if (isExtractionOrSurgery(diagnosis)) {
            return "完善术前检查和口腔影像评估，排除手术禁忌后按口腔外科手术流程处置；知情同意书纸质签署后归档。";
        }
        if (containsAny(diagnosis, "牙髓炎", "根尖周")) {
            return "建议患牙根管治疗，治疗后酌情冠修复；必要时对症止痛，治疗后复查。";
        }
        if (containsAny(diagnosis, "龋齿", "龋病")) {
            return "建议去除龋坏组织后充填，行口腔卫生宣教，避免患侧咀嚼并定期复查。";
        }
        if (containsAny(diagnosis, "牙周炎", "牙龈炎")) {
            return "行口腔卫生指导、全口洁治及牙周冲洗上药；必要时龈下刮治，定期牙周复查。";
        }
        return "完善口腔检查及必要影像检查，按检查结果制定治疗方案。";
    }

    static String labPurpose(String diagnosis) {
        if (isExtractionOrSurgery(diagnosis)) {
            return "有创操作前评估感染、贫血及凝血风险";
        }
        return "";
    }

    static String inspectionPurpose(String diagnosis) {
        if (isExtractionOrSurgery(diagnosis)) {
            return "明确患牙、牙根形态及与邻近解剖结构关系";
        }
        if (containsAny(diagnosis, "牙髓炎", "根尖周", "龋齿", "龋病", "牙体")) {
            return "明确龋坏深度、牙髓状态及根尖周情况";
        }
        if (containsAny(diagnosis, "牙周炎", "牙龈炎")) {
            return "评估牙槽骨吸收及牙周组织情况";
        }
        return "评估口腔颌面部情况";
    }

    static String toothFor(long registId) {
        return stablePick(registId, LOWER_MOLARS);
    }

    private static void addIfPresent(List<MasterDataService.PriceItem> out,
                                     List<MasterDataService.PriceItem> pool,
                                     String... keywords) {
        if (pool == null || out.stream().anyMatch(x -> matchesAny(x.name(), keywords))) {
            return;
        }
        for (MasterDataService.PriceItem item : pool) {
            if (matchesAny(item.name(), keywords)) {
                out.add(item);
                return;
            }
        }
    }

    private static void addDrug(List<MasterDataService.Drug> out,
                                List<MasterDataService.Drug> pool,
                                String... keywords) {
        if (pool == null) {
            return;
        }
        for (MasterDataService.Drug drug : pool) {
            if (out.stream().anyMatch(x -> x.id() == drug.id())) {
                continue;
            }
            if (matchesAny(drug.name(), keywords)) {
                out.add(drug);
                return;
            }
        }
    }

    private static boolean matchesAny(String text, String... keywords) {
        if (text == null) {
            return false;
        }
        for (String keyword : keywords) {
            if (text.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAny(String text, String... keywords) {
        return matchesAny(text, keywords);
    }

    private static String stablePick(long seed, String[] values) {
        int hash = Long.hashCode(seed);
        int index = Math.floorMod(hash, values.length);
        return values[index];
    }

    record ChairProcedure(String itemCode, String toothCodes, String toothSurface, String bodyPart) {
    }

    record ToothMark(String toothCode, int status, String note) {
    }
}
