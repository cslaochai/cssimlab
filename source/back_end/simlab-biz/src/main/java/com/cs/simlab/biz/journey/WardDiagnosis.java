package com.cs.simlab.biz.journey;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 住院主诊断按「收治科室」取，而不是全院都写社区获得性肺炎。
 *
 * <p>住院和门诊不一样：门诊是患者挑科室，住院是病区收人——患者最后落在哪个科室，
 * 主要诊断就得是那个科室看得懂的病。呼吸内科收肺炎、神经内科收脑梗、骨科收骨折，
 * 病案首页的主要诊断与科室对不上，DRG 分组、科室成本核算、质控全是脏数据。
 *
 * <p>这里的诊断只做「科室常见住院病种」的粗粒度匹配，不追求病种权重和真实占比；
 * 表里查不到的病区退回全科医学科口径，宁可写「发热待查」，也不硬套肺炎。
 */
public final class WardDiagnosis {

    /**
     * 一个住院诊断：名称 + ICD-10 编码 + 适用人群。
     *
     * <p>诊断必须和患者的年龄、性别对得上——23 岁的人主要诊断写「新生儿黄疸」，
     * 病案质控、DRG 入组、医保结算全都会当成脏数据。年龄统一折算成天：新生儿 28 天内、
     * 儿童 14 岁以内都是按天卡，成人用 18×365 起步，边界只留一天误差。
     */
    public record Case(String name, String icd, int minDays, int maxDays, int gender) {

        /** 是否适用于该患者：ageDays 为整岁换算的天数，gender 1 男 2 女 0 未知。 */
        public boolean fits(int ageDays, int gender) {
            if (ageDays < minDays || ageDays > maxDays) {
                return false;
            }
            return this.gender == 0 || gender == 0 || this.gender == gender;
        }
    }

    private static final Map<String, List<Case>> TABLE = new LinkedHashMap<>();

    static {
        put("呼吸内科", c("社区获得性肺炎", "J18.900"),
                c("慢性阻塞性肺疾病急性加重", "J44.100"),
                c("支气管哮喘急性发作", "J45.901"),
                c("支气管扩张伴感染", "J47.x"));
        put("消化内科", c("消化性溃疡伴出血", "K27.900"),
                c("急性胰腺炎", "K85.900"),
                c("肝硬化失代偿期", "K74.600"),
                c("急性胃肠炎", "A09.900"));
        put("心血管内科", c("不稳定型心绞痛", "I20.000", 35, 95),
                c("慢性心力衰竭急性加重", "I50.900", 40, 100),
                c("急性ST段抬高型心肌梗死", "I21.000", 35, 95),
                c("心房颤动", "I48.900", 40, 100));
        put("神经内科", c("急性脑梗死", "I63.900", 40, 100),
                c("短暂性脑缺血发作", "G45.900", 40, 95),
                c("帕金森病", "G20.x", 50, 100),
                c("癫痫", "G40.900", 0, 95));
        put("内分泌科", c("2型糖尿病伴血糖控制不佳", "E11.900"),
                c("甲状腺功能亢进症", "E05.900"),
                c("糖尿病足", "E11.500"),
                c("2型糖尿病伴多个并发症", "E11.700"));
        put("肾内科", c("慢性肾脏病4期", "N18.400"),
                c("肾病综合征", "N04.900"),
                c("尿路感染", "N39.000"));
        put("血液内科", c("缺铁性贫血", "D50.900"),
                c("免疫性血小板减少症", "D69.300"),
                c("急性白血病", "C95.900"),
                c("淋巴瘤", "C85.900"));
        put("风湿免疫科", c("类风湿关节炎", "M06.900"),
                c("系统性红斑狼疮", "M32.900"),
                c("痛风性关节炎", "M10.900"));
        put("老年病科", c("脑梗死后遗症", "I69.300", 60, 100),
                c("肺部感染", "J98.402", 60, 100),
                c("慢性心力衰竭急性加重", "I50.900", 60, 100),
                c("2型糖尿病伴多个并发症", "E11.700", 60, 100),
                c("老年性骨质疏松伴骨折", "M80.900", 60, 100));
        put("普通外科", c("胆囊结石伴慢性胆囊炎", "K80.101"),
                c("腹股沟疝", "K40.900"),
                c("急性阑尾炎", "K35.800"));
        put("骨科", c("股骨颈骨折", "S72.001", 60, 100),
                c("腰椎间盘突出症", "M51.202", 18, 70),
                c("膝关节骨关节炎", "M17.900", 45, 95),
                c("桡骨远端骨折", "S52.500", 6, 95));
        put("神经外科", c("高血压脑出血", "I61.900"),
                c("慢性硬膜下血肿", "I62.000"),
                c("脑膜瘤", "D32.000"),
                c("颅脑损伤", "S06.900"));
        put("心胸外科", c("肺癌", "C34.900"),
                c("食管癌", "C15.900"),
                c("自发性气胸", "J93.100"),
                c("肺结节", "R91.100"));
        put("泌尿外科", c("肾结石", "N20.000", 18, 90),
                cm("良性前列腺增生", "N40.x", 50, 100),
                c("膀胱肿瘤", "C67.900", 18, 95),
                c("输尿管结石", "N20.100", 18, 90));
        put("烧伤整形外科", c("皮肤烧伤", "T30.000"),
                c("瘢痕挛缩", "L90.500"));
        put("血管外科", c("下肢静脉曲张", "I83.900"),
                c("下肢动脉硬化闭塞症", "I70.200"),
                c("腹主动脉瘤", "I71.400"));
        put("肝胆外科", c("胆总管结石", "K80.500"),
                c("胆囊结石伴急性胆囊炎", "K80.000"),
                c("肝囊肿", "K76.807"));
        // 子宫肌瘤高发在 35 岁以上，青春期女孩收进来写这个诊断一眼假
        put("妇科", cf("子宫肌瘤", "D25.900", 30, 65),
                cf("卵巢囊肿", "N83.200", 16, 65),
                cf("慢性盆腔炎", "N73.900", 18, 65));
        put("产科", cf("先兆临产", "O47.900", 18, 45),
                cf("胎膜早破", "O42.900", 18, 45),
                cf("妊娠期高血压疾病", "O13.x", 20, 45),
                cf("妊娠期糖尿病", "O24.400", 22, 45),
                cf("产后出血", "O72.100", 20, 45));
        put("生殖医学中心", cf("女性不孕症", "N97.900", 22, 45),
                cm("男性不育症", "N46.x", 22, 55));
        put("小儿内科", cy("小儿支气管肺炎", "J18.000"),
                cy("小儿腹泻病", "A09.900"),
                cy("急性扁桃体炎", "J03.900"));
        put("小儿外科", cy("小儿腹股沟斜疝", "K40.900"),
                cy("先天性巨结肠", "Q43.100"));
        // 新生儿科不是只有黄疸和肺炎：早产、低体重、呼吸窘迫、感染都是常见收治原因
        put("新生儿科", cn("新生儿黄疸", "P59.900"),
                cn("新生儿肺炎", "P23.900"),
                cn("早产儿", "P07.300"),
                cn("低出生体重儿", "P07.100"),
                cn("新生儿呼吸窘迫综合征", "P22.000"),
                cn("新生儿感染", "P36.900"));
        put("急诊内科", c("急性冠脉综合征", "I24.900", 35, 95),
                c("急性上消化道出血", "K92.200", 18, 95),
                c("急性胰腺炎", "K85.900", 18, 95));
        put("急诊外科", c("多发伤", "T07.x", 16, 95),
                c("四肢骨折", "S99.900", 6, 95),
                c("头部皮肤裂伤", "S01.000", 1, 95));
        put("急诊儿科", cy("支气管肺炎", "J18.000"),
                cy("小儿腹泻病", "A09.900"));
        put("重症医学科(ICU)", c("脓毒性休克", "A41.900", 18, 100),
                c("呼吸衰竭", "J96.900", 18, 100),
                c("严重创伤术后", "T07.x", 18, 100));
        put("中医内科", c("中风后遗症", "I69.300"),
                c("咳嗽病", "J98.402"));
        put("中医骨伤科", c("桡骨远端骨折", "S52.500"),
                c("腰腿痛", "M54.500"));
        put("针灸推拿科", c("面神经炎", "G51.000"),
                c("颈椎病", "M47.800"),
                c("腰椎间盘突出症", "M51.202"));
        put("中医妇科", c("月经不调", "N93.900"),
                c("盆腔炎性疾病", "N73.900"));
        // 病名带「小儿」二字，年龄必须真的卡在小儿段：用 c() 会让 60 岁的人也拿到「小儿咳嗽」
        put("中医儿科", cy("小儿咳嗽", "J20.900"),
                cy("小儿肺炎", "J18.000"));
        put("肿瘤内科", c("恶性肿瘤化疗", "Z51.100"),
                c("肺癌化疗", "Z51.100"));
        put("肿瘤外科", c("胃恶性肿瘤", "C16.900"),
                c("结肠恶性肿瘤", "C18.900"));
        put("安宁疗护病房", c("晚期恶性肿瘤安宁疗护", "Z51.500"));
        put("临床心理科", c("抑郁障碍", "F32.900"),
                c("焦虑障碍", "F41.900"));
        put("睡眠医学中心", c("睡眠障碍", "G47.000"),
                c("阻塞性睡眠呼吸暂停", "G47.300"));
        put("肝病科", c("慢性乙型病毒性肝炎", "B18.100"),
                c("肝硬化失代偿期", "K74.600"));
        put("甲乳外科", c("甲状腺结节", "E04.100", 18, 85),
                cf("乳腺纤维腺瘤", "D24.x", 18, 55),
                cf("乳腺癌", "C50.900", 30, 85));
        put("肛肠外科", c("混合痔", "K64.800"),
                c("肛瘘", "K60.300"),
                c("肛裂", "K60.200"));
        put("全科医学科", c("社区获得性肺炎", "J18.900"),
                c("原发性高血压", "I10.x"),
                c("急性支气管炎", "J20.900"));
    }

    private static Case c(String name, String icd) {
        return new Case(name, icd, 0, 120 * 365, 0);
    }

    /** 公开的成人通用诊断：给结算/边角用例这类「没有具体患者年龄」的场景用。 */
    public static Case of(String name, String icd) {
        return c(name, icd);
    }

    /** 限定年龄段的诊断（岁）：老年病、骨科骨折这类病种有明确的高发年龄。 */
    private static Case c(String name, String icd, int minAge, int maxAge) {
        return new Case(name, icd, Math.max(0, minAge * 365), maxAge * 365 + 364, 0);
    }

    /** 仅女性诊断（妊娠、子宫、卵巢、乳腺）。 */
    private static Case cf(String name, String icd, int minAge, int maxAge) {
        return new Case(name, icd, Math.max(0, minAge * 365), maxAge * 365 + 364, 2);
    }

    /** 仅男性诊断（前列腺、男性不育）。 */
    private static Case cm(String name, String icd, int minAge, int maxAge) {
        return new Case(name, icd, Math.max(0, minAge * 365), maxAge * 365 + 364, 1);
    }

    /** 新生儿诊断：28 天以内，按天卡。 */
    private static Case cn(String name, String icd) {
        return new Case(name, icd, 0, 28, 0);
    }

    /** 儿童诊断：14 岁以内。 */
    private static Case cy(String name, String icd) {
        return new Case(name, icd, 0, 14 * 365 + 364, 0);
    }

    private static void put(String dept, Case... cases) {
        TABLE.put(dept, List.of(cases));
    }

    /**
     * 按病区所属科室挑一条与该患者年龄/性别相容的住院诊断。
     *
     * @param deptName 病区所属科室名（HIS 的 sys_department.dept_name）
     * @param wardName 病区名，科室名为空时按病区名兜底
     * @param ageDays  患者年龄（天）：成人按 年龄×365 传，新生儿传实际天数
     * @param gender   性别 1 男 / 2 女 / 0 未知
     */
    public static Case pick(String deptName, String wardName, int ageDays, int gender) {
        List<Case> list = resolve(deptName);
        if (list == null && wardName != null && !wardName.isBlank()) {
            list = resolve(wardName);
        }
        if (list == null) {
            list = TABLE.get("全科医学科");
        }
        List<Case> usable = new ArrayList<>();
        for (Case item : list) {
            if (item.fits(ageDays, gender)) {
                usable.add(item);
            }
        }
        if (usable.isEmpty()) {
            // 科室病种表跟患者对不上时，绝不硬套：改走与年龄相符的兜底诊断
            return fallback(ageDays);
        }
        // 首条是该科最常见住院病种，给 3 份权重（约五成），其余均分，避免病种看起来完全随机
        int n = usable.size();
        int idx = ThreadLocalRandom.current().nextInt(n + 2);
        return usable.get(idx < 3 ? 0 : idx - 2);
    }

    /** 兼容旧调用：没有患者年龄时按成人常见口径取，不会返回新生儿/儿童病种。 */
    public static Case pick(String deptName, String wardName) {
        return pick(deptName, wardName, 30 * 365, 0);
    }

    /**
     * 兜底诊断：新生儿写新生儿黄疸，儿童写支气管肺炎，成人写社区获得性肺炎。
     *
     * <p>兜底也必须拿「疾病诊断」，不能拿 R 码（发热待查、急性腹痛待查）凑数：
     * 病案首页规范里症状性编码不得作住院主要诊断，HIS 的 L10 一旦铺底就是否决项。
     */
    private static Case fallback(int ageDays) {
        if (ageDays <= 28) {
            return cn("新生儿黄疸", "P59.900");
        }
        if (ageDays <= 14 * 365 + 364) {
            return cy("支气管肺炎", "J18.000");
        }
        return c("社区获得性肺炎", "J18.900");
    }

    /**
     * 先精确匹配，再按包含匹配（HIS 传「心血管内科病区」「呼吸内科(一)」也能对上）。
     * 包含匹配取「最长命中」：「小儿内科病区」不能落到「内科」上。
     */
    private static List<Case> resolve(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        String key = name.trim();
        List<Case> exact = TABLE.get(key);
        if (exact != null) {
            return exact;
        }
        List<Case> best = null;
        int bestLen = 0;
        for (Map.Entry<String, List<Case>> e : TABLE.entrySet()) {
            if (key.contains(e.getKey()) && e.getKey().length() > bestLen) {
                best = e.getValue();
                bestLen = e.getKey().length();
            }
        }
        if (best != null) {
            return best;
        }
        // 反向包含只认唯一命中，避免短名（「内科」）把某一科硬套上
        List<Case> found = null;
        for (Map.Entry<String, List<Case>> e : TABLE.entrySet()) {
            if (e.getKey().contains(key)) {
                if (found != null) {
                    return null;
                }
                found = e.getValue();
            }
        }
        return found;
    }

    /** 出院诊断：入院诊断 + 转归，别把骨科的出院诊断写成肺炎。 */
    public static String dischargeName(String diagnosisName) {
        String base = diagnosisName == null || diagnosisName.isBlank() ? "待查" : diagnosisName;
        return base + "（好转）";
    }
}