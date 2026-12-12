package com.cs.simlab.biz.persona;

import java.time.LocalDate;
import java.time.Period;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

/**
 * 过敏史造数：近四成患者带着一条到三条过敏记录，药物、食物、接触物三类都覆盖。
 *
 * <p>过敏不是随手拼一个「青霉素过敏」：青霉素过敏写用药后全身荨麻疹，海鲜过敏写进食后口唇肿胀，
 * 花粉过敏写春秋季连续喷嚏、眼结膜充血；严重程度决定表现与处理，只有重度以上才出现喉头水肿、
 * 血压下降。儿童以食物过敏为主，老年人以药物过敏为主，这是门诊里真实的人群分布。
 *
 * <p>输出直接对齐 HIS 健康档案 {@code /patient/allergy/allergyUpsert} 的字段口径
 * （类型、过敏原、严重程度、表现、首次日期、发生次数、处理措施），
 * 同时给出一句能写进病历「过敏史」的文本，避免病历里永远只有一句「否认药物及食物过敏史」。
 */
public final class AllergyFactory {

    /**
     * 一条过敏记录，字段与 PatientAllergyUpsertDTO 一一对应。
     *
     * @param keyword 药物名匹配关键字：输液选药时用来避开患者已知过敏的药物（食物/接触物为空）
     */
    public record Item(String type, String allergen, String keyword, String severity,
                       String symptoms, String treatment, LocalDate firstDate, int occurrenceCount) {
    }

    /** 一位患者的过敏集合；空集合表示确实没有过敏史。 */
    public record Profile(List<Item> items) {

        public boolean hasAllergy() {
            return !items.isEmpty();
        }

        /** 病历「过敏史」原文：没有就写否认，有就逐条写清过敏原、程度与表现。 */
        public String text() {
            if (items.isEmpty()) {
                return "否认药物及食物过敏史";
            }
            return items.stream()
                    .map(i -> i.allergen() + "过敏（" + i.severity() + "，" + i.symptoms() + "）")
                    .collect(Collectors.joining("；"));
        }

        /** 主档文本投影口径：与 HIS 自己拼的「过敏原（程度）、…」保持一致。 */
        public String summary() {
            if (items.isEmpty()) {
                return "";
            }
            return items.stream()
                    .map(i -> i.allergen() + "（" + i.severity() + "）")
                    .collect(Collectors.joining("、"));
        }

        /** 选药避让：药物名里出现任一过敏关键字，就认为这条药不能用。 */
        public boolean conflictsWith(String drugName) {
            if (drugName == null || drugName.isBlank()) {
                return false;
            }
            for (Item i : items) {
                if (!i.keyword().isBlank() && drugName.contains(i.keyword())) {
                    return true;
                }
            }
            return false;
        }
    }

    /** 过敏原定义；baseSeverity 是这类过敏最常见的程度，个体上仍会上下浮动一档。 */
    private record Allergen(String type, String name, String keyword,
                            String symptom, String severeSymptom,
                            String baseSeverity, int weight) {
    }

    private static final List<Allergen> ALLERGENS = List.of(
            // ── 药物 ──────────────────────────────────────────────
            new Allergen("药物", "青霉素", "青霉素",
                    "用药后全身荨麻疹、瘙痒", "用药后喉头水肿、呼吸困难、血压下降", "重度", 16),
            new Allergen("药物", "阿莫西林", "阿莫西林",
                    "服药后躯干散在斑丘疹，瘙痒明显", "服药后口唇及眼睑水肿、喘息", "中度", 9),
            new Allergen("药物", "头孢曲松", "头孢",
                    "静滴后颜面潮红、全身风团", "静滴数分钟后喉头水肿、呼吸困难", "重度", 9),
            new Allergen("药物", "头孢呋辛", "头孢",
                    "服药后皮肤瘙痒、散在皮疹", "服药后全身大片风团、胸闷", "中度", 6),
            new Allergen("药物", "磺胺类（复方磺胺甲噁唑）", "磺胺",
                    "服药后全身皮疹伴发热", "服药后全身皮疹、口腔黏膜糜烂", "重度", 5),
            new Allergen("药物", "阿奇霉素", "阿奇霉素",
                    "静滴后上肢散在红色丘疹", "静滴后全身风团、喉头发紧", "轻度", 4),
            new Allergen("药物", "左氧氟沙星", "左氧氟沙星",
                    "输液过程中皮肤瘙痒、风团", "输液后呼吸困难、血压下降", "中度", 5),
            new Allergen("药物", "万古霉素", "万古霉素",
                    "输注时面颈部潮红、瘙痒", "输注时血压下降、全身风团", "重度", 2),
            new Allergen("药物", "碘造影剂", "造影剂",
                    "增强 CT 注射后皮肤瘙痒、眼睑水肿", "注射后喉头水肿、血压 70/40mmHg", "危及生命", 6),
            new Allergen("药物", "阿司匹林", "阿司匹林",
                    "服药后哮喘发作、口唇水肿", "服药后严重喘息、呼吸困难", "中度", 6),
            new Allergen("药物", "布洛芬", "布洛芬",
                    "服药后胃部不适伴散在皮疹", "服药后全身风团、面部肿胀", "轻度", 5),
            new Allergen("药物", "对乙酰氨基酚", "对乙酰氨基酚",
                    "服药后全身散在红色丘疹", "服药后全身皮疹伴肝功能异常", "轻度", 3),
            new Allergen("药物", "甲硝唑", "甲硝唑",
                    "服药后恶心、面部潮红、心悸", "服药后全身风团、呼吸困难", "中度", 3),
            new Allergen("药物", "破伤风抗毒素", "破伤风",
                    "皮试后局部红肿、全身风团", "注射后喉头水肿、呼吸困难", "重度", 3),
            new Allergen("药物", "利多卡因", "利多卡因",
                    "局麻后心悸、头晕、皮肤瘙痒", "局麻后意识模糊、血压下降", "重度", 2),
            new Allergen("药物", "胰岛素", "胰岛素",
                    "注射部位硬结伴全身荨麻疹", "注射后全身风团、呼吸困难", "中度", 2),
            new Allergen("药物", "别嘌醇", "别嘌醇",
                    "服药后全身皮疹、瘙痒", "服药 2 周后全身皮疹伴发热、肝肾损伤", "重度", 2),
            new Allergen("药物", "卡马西平", "卡马西平",
                    "服药后躯干红斑、瘙痒", "服药后全身大疱性皮疹、黏膜糜烂", "危及生命", 1),
            new Allergen("药物", "中药注射剂（喜炎平）", "喜炎平",
                    "静滴后皮肤瘙痒、散在皮疹", "静滴后寒战、高热、呼吸困难", "重度", 3),

            // ── 食物 ──────────────────────────────────────────────
            new Allergen("食物", "虾蟹（海鲜）", "",
                    "进食后全身荨麻疹、口唇肿胀", "进食后喉头水肿、呼吸困难", "中度", 15),
            new Allergen("食物", "芒果", "",
                    "进食后口周红斑、瘙痒", "进食后口唇肿胀、全身风团", "轻度", 8),
            new Allergen("食物", "花生", "",
                    "进食后皮肤瘙痒、散在风团", "进食后喉头发紧、呼吸困难、意识模糊", "危及生命", 6),
            new Allergen("食物", "鸡蛋", "",
                    "进食后呕吐伴全身风团", "进食后喉头水肿、喘息", "中度", 5),
            new Allergen("食物", "牛奶", "",
                    "饮奶后腹泻、皮肤皮疹", "饮奶后呕吐、全身风团、喘息", "中度", 5),
            new Allergen("食物", "小麦", "",
                    "进食面食后腹胀、皮肤瘙痒", "进食面食后全身风团、呼吸困难", "中度", 3),
            new Allergen("食物", "坚果", "",
                    "进食后口周瘙痒、散在皮疹", "进食后口唇肿胀、喘息", "重度", 5),
            new Allergen("食物", "酒精", "",
                    "饮酒后面部潮红、心悸", "饮酒后全身风团、呼吸困难", "轻度", 7),
            new Allergen("食物", "菠萝", "",
                    "进食后口周瘙痒、皮疹", "进食后口唇肿胀、全身风团", "轻度", 4),
            new Allergen("食物", "猕猴桃", "",
                    "进食后口腔刺痛、唇周红肿", "进食后喉头发紧、全身风团", "轻度", 3),
            new Allergen("食物", "鱼", "",
                    "进食后全身风团、腹泻", "进食后喉头水肿、呼吸困难", "中度", 4),

            // ── 其他：环境与接触物 ─────────────────────────────────
            new Allergen("其他", "花粉（蒿属/豚草）", "",
                    "春秋季鼻痒、连续喷嚏、眼结膜充血", "接触花粉后喘息、胸闷", "轻度", 10),
            new Allergen("其他", "尘螨", "",
                    "晨起鼻塞、打喷嚏，打扫房间时加重", "接触后咳嗽、喘息", "轻度", 9),
            new Allergen("其他", "乳胶", "",
                    "戴手套后手部皮疹、瘙痒", "接触后全身风团、呼吸困难", "中度", 4),
            new Allergen("其他", "动物皮毛", "",
                    "接触猫狗后鼻痒、皮肤风团", "接触后喘息、眼睑水肿", "轻度", 6),
            new Allergen("其他", "冷空气", "",
                    "遇冷后皮肤风团、瘙痒", "受冷后全身风团、喉头水肿", "轻度", 3),
            new Allergen("其他", "紫外线", "",
                    "日晒后暴露部位红斑、瘙痒", "暴晒后全身皮疹、发热", "轻度", 2),
            new Allergen("其他", "碘伏", "",
                    "消毒后局部红肿、水疱", "接触后全身风团、呼吸困难", "中度", 4),
            new Allergen("其他", "金属镍", "",
                    "佩戴金属饰品后接触部位湿疹", "接触后全身皮疹", "轻度", 2),
            new Allergen("其他", "染发剂", "",
                    "染发后头皮红肿、渗液", "染发后颜面水肿、呼吸困难", "中度", 2),
            new Allergen("其他", "霉菌", "",
                    "潮湿季节鼻塞、咳嗽", "接触后喘息、胸闷", "轻度", 2),
            new Allergen("其他", "蜂毒", "",
                    "蜇伤后局部红肿、全身风团", "蜇伤后喉头水肿、血压下降", "危及生命", 1)
    );

    private AllergyFactory() {
    }

    public static Profile of(Persona persona) {
        return of(persona.birthDate(), persona.gender(), ThreadLocalRandom.current());
    }

    public static Profile of(LocalDate birthDate, int gender) {
        return of(birthDate, gender, ThreadLocalRandom.current());
    }

    /**
     * 按年龄、性别抽一份过敏史。
     *
     * <p>总体阳性率三成八：儿童食物过敏更多，老人药物过敏更多；女性自报过敏的比例略高。
     * 条数以一条为主，两条次之，三条是少数——真实门诊里「药物、食物、花粉全都过敏」的人不多。
     */
    public static Profile of(LocalDate birthDate, int gender, Random r) {
        LocalDate birth = birthDate == null ? LocalDate.now().minusYears(30) : birthDate;
        int age = Math.max(0, Period.between(birth, LocalDate.now()).getYears());
        double ratio = age < 14 ? 0.42 : age >= 60 ? 0.34 : 0.38;
        if (gender == 2) {
            ratio += 0.03;
        }
        if (r.nextDouble() >= ratio) {
            return new Profile(List.of());
        }

        int hit = r.nextInt(100);
        int count = hit < 60 ? 1 : hit < 90 ? 2 : 3;
        List<Allergen> remaining = new ArrayList<>(ALLERGENS);
        List<Item> items = new ArrayList<>(count);
        for (int i = 0; i < count && !remaining.isEmpty(); i++) {
            Allergen a = pick(r, age, remaining);
            remaining.remove(a);
            String severity = severityOf(a, r);
            items.add(new Item(a.type(), a.name(), a.keyword(), severity,
                    symptomsOf(a, severity), treatmentOf(a.type(), severity),
                    firstDate(r, birth), occurrence(r)));
        }
        return new Profile(List.copyOf(items));
    }

    private static Allergen pick(Random r, int age, List<Allergen> remaining) {
        int total = 0;
        for (Allergen a : remaining) {
            total += weightFor(a, age);
        }
        int at = r.nextInt(total);
        for (Allergen a : remaining) {
            at -= weightFor(a, age);
            if (at < 0) {
                return a;
            }
        }
        return remaining.get(0);
    }

    /** 年龄段改变过敏原权重：儿童偏食物，老年偏药物。 */
    private static int weightFor(Allergen a, int age) {
        double w = a.weight();
        if (age < 14) {
            if ("食物".equals(a.type())) {
                w *= 2.6;
            } else if ("药物".equals(a.type())) {
                w *= 0.55;
            }
        } else if (age >= 60) {
            if ("药物".equals(a.type())) {
                w *= 1.5;
            } else if ("食物".equals(a.type())) {
                w *= 0.65;
            }
        }
        return Math.max(1, (int) Math.round(w));
    }

    /** 严重程度围绕该过敏原的常见档位上下浮动，不把青霉素过敏一律写成休克。 */
    private static String severityOf(Allergen a, Random r) {
        int hit = r.nextInt(100);
        return switch (a.baseSeverity()) {
            case "危及生命" -> hit < 55 ? "危及生命" : hit < 90 ? "重度" : "中度";
            case "重度" -> hit < 60 ? "重度" : hit < 85 ? "中度" : hit < 95 ? "危及生命" : "轻度";
            case "中度" -> hit < 45 ? "中度" : hit < 80 ? "轻度" : hit < 95 ? "重度" : "危及生命";
            default -> hit < 70 ? "轻度" : hit < 95 ? "中度" : "重度";
        };
    }

    private static String symptomsOf(Allergen a, String severity) {
        return switch (severity) {
            case "危及生命" -> {
                String trigger = "药物".equals(a.type()) ? "用药后"
                        : "食物".equals(a.type()) ? "进食后" : "接触后";
                yield trigger + "出现过敏性休克：血压下降、意识模糊、呼吸困难";
            }
            case "重度" -> a.severeSymptom();
            case "中度" -> {
                if ("其他".equals(a.type())) {
                    yield a.symptom() + "，症状较前加重";
                }
                // 表现里已经写到全身的，不再重复叠一句「伴全身风团」
                if (a.symptom().contains("全身") || a.symptom().contains("风团")
                        || a.symptom().contains("荨麻疹")) {
                    yield a.symptom();
                }
                yield a.symptom() + "，皮疹范围扩大";
            }
            default -> a.symptom();
        };
    }

    private static String treatmentOf(String type, String severity) {
        String stop = "药物".equals(type) ? "立即停用" : "停止接触";
        return switch (severity) {
            case "危及生命" -> stop + "，肾上腺素肌注，补液升压，转抢救室";
            case "重度" -> stop + "，肾上腺素肌注，吸氧监护";
            case "中度" -> stop + "，抗组胺药及糖皮质激素治疗，留观";
            default -> stop + "，观察，必要时口服氯雷他定";
        };
    }

    /** 首次发生日期：落在出生之后、今年之前，不能造出「出生前就过敏」。 */
    private static LocalDate firstDate(Random r, LocalDate birth) {
        LocalDate today = LocalDate.now();
        int age = Math.max(0, Period.between(birth, today).getYears());
        int maxYearsAgo = Math.max(0, Math.min(age, 40));
        LocalDate d = today.minusYears(maxYearsAgo == 0 ? 0 : r.nextInt(maxYearsAgo + 1))
                .minusDays(r.nextInt(360));
        LocalDate earliest = birth.plusMonths(3);
        if (d.isBefore(earliest)) {
            d = earliest.plusDays(r.nextInt(30));
        }
        return d.isAfter(today) ? today.minusDays(1) : d;
    }

    /** 发生次数：多数人只记得一两次，反复接触的才有三次。 */
    private static int occurrence(Random r) {
        int hit = r.nextInt(100);
        return hit < 60 ? 1 : hit < 90 ? 2 : 3;
    }
}