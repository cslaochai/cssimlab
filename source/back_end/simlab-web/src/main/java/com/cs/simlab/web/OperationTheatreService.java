package com.cs.simlab.web;

import com.cs.simlab.common.util.SimRand;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.FailureAction;
import com.cs.simlab.common.http.FailureLog;
import com.cs.simlab.common.http.FailureGuard;
import com.cs.simlab.common.http.FailureKind;
import com.cs.simlab.common.http.FailurePolicy;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 手术室（OR）仿真：把「今天的排台」铺出来，再按计划时段把它推进到术中、完成。
 *
 * <p>为什么要专门有这一段：公告屏只读 HIS 的手术申请单。没有仿真去申请、排台、开台、收台，
 * 屏幕上永远是最近一个排台日的旧数据——看着像屏坏了，其实是那一整天没有一台手术在走。
 *
 * <p>两条硬规则都不绕过：申请人要有手术技术授权（所以用麻醉医师账号，护士没有这台授权），
 * 主刀要有对应级别的授权；开台只写实际开始时间，状态仍停在「术前核对完成」，完成时才回写
 * 首页手术明细与手术记录病历——和手术室护士在 HIS 里点的是同一串按钮。
 */
@Component
public class OperationTheatreService {

    private static final Logger log = LoggerFactory.getLogger(OperationTheatreService.class);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter DATETIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    /**
     * 术式目录（58 条）：按科室给本科室真正常做的术式，级别、切口、麻醉方式、计划时长按真实台次标。
     *
     * <p>为什么不再全是一级：HIS 的「完成」闸门对二级及以上要求先建器械清点单并走完三轮，
     * 仿真现在自己把这张单子建出来、三轮签齐（{@link #ensureCountDone}），所以二三四级台次
     * 也能正常收台。清点数量三阶段给的是同一个数，不伪造「少了把钳子」的差异。
     *
     * <p>目录按科室分组：普外做胆囊疝气、骨科做关节骨折、甲乳做甲状腺乳腺，同一个科里乱开
     * 术式，同行一眼就能看出是编的。同一个术式跨科复用（如乳腺癌改良根治术），共用一条。
     *
     * <p>每台的计划时长写进目录：清创缝合 35 分钟、腹腔镜胆囊 80 分钟。以前全院按 90 分钟
     * 一台排，一间手术室一天只出五台，屏上就永远稀稀拉拉几条——不是屏坏了，是时长口径不像手术室。
     */
    private static final List<Template> TEMPLATES = List.of(
            // ── 普通外科 ──
            new Template("51.2300", "腹腔镜下胆囊切除术", 3, 2, 1, 80, 0, "胆囊结石伴慢性胆囊炎反复右上腹痛，结石直径>2cm，择期手术"),
            new Template("53.0501", "单侧腹股沟疝无张力修补术", 2, 1, 2, 55, 0, "右侧腹股沟斜疝，站立时包块坠入阴囊，影响日常活动"),
            new Template("47.0901", "阑尾切除术", 2, 2, 2, 50, 0, "急性阑尾炎，右下腹压痛反跳痛，白细胞升高"),
            new Template("06.3900x004", "单侧甲状腺次全切除术", 3, 1, 1, 100, 0, "结节性甲状腺肿伴气管受压移位，保守观察无缩小"),
            new Template("38.5903", "大隐静脉曲张剥脱术", 2, 1, 2, 65, 0, "左下肢大隐静脉曲张伴色素沉着，CEAP 分级 C4"),
            new Template("86.3x03", "皮下组织病损切除术", 1, 1, 4, 40, 0, "体表良性肿物逐渐增大，影响活动且有感染风险，择期切除送病理"),
            new Template("86.0400x011", "皮肤和皮下组织切开引流术", 1, 2, 4, 30, 0, "皮下脓肿形成，红肿热痛明显，保守治疗无效需切开引流"),
            new Template("86.2201", "皮肤伤口切除性清创术", 1, 2, 4, 35, 0, "皮肤软组织裂伤，需清创缝合，避免继发感染"),
            new Template("83.3101", "腱鞘囊肿切除术", 1, 1, 4, 35, 0, "腕部腱鞘囊肿进行性增大，压迫致手指麻木，保守治疗无效"),
            // ── 骨科 ──
            new Template("79.3501", "股骨骨折切开复位内固定术", 3, 2, 1, 90, 0, "右股骨颈骨折 Garden Ⅲ 型，伤前可独立行走"),
            new Template("80.6x03", "膝半月板部分切除术", 3, 0, 2, 70, 0, "右膝内侧半月板撕裂，反复交锁，保守治疗无效"),
            new Template("78.5301", "桡骨内固定术", 2, 2, 3, 65, 0, "左桡骨远端粉碎性骨折，闭合复位后位置丢失"),
            new Template("80.5109", "腰椎髓核切除术", 3, 1, 1, 110, 0, "L4/5 椎间盘突出，规范保守 6 周无效，下肢放射痛"),
            new Template("81.5100", "全髋关节置换", 4, 1, 1, 120, 0, "右髋骨关节炎Ⅳ期，静息痛影响睡眠，活动受限"),
            new Template("86.2300x005", "拔甲术", 1, 1, 3, 25, 0, "嵌甲反复甲沟感染，保守换药不愈，需拔甲引流"),
            // ── 肝胆外科 ──
            new Template("51.4100x001", "胆总管切开取石术", 4, 2, 1, 140, 0, "胆总管结石伴梗阻性黄疸，MRCP 证实结石嵌顿"),
            new Template("50.0x03", "腹腔镜下肝囊肿开窗引流术", 3, 2, 1, 85, 0, "肝右叶巨大囊肿压迫邻近脏器，腹胀明显"),
            new Template("51.9800x012", "经皮肝穿刺胆管引流术", 2, 1, 4, 45, 0, "梗阻性黄疸合并胆道感染，先行减黄控制感染"),
            new Template("50.2205", "腹腔镜下肝部分切除术", 4, 2, 1, 180, 0, "肝左外叶占位，影像提示恶性可能，需手术切除"),
            new Template("38.9302", "颈内静脉穿刺中心静脉置管术", 1, 1, 4, 25, 0, "长期静脉治疗，外周血管条件差，需中心静脉通路"),
            // ── 泌尿外科 ──
            new Template("60.2902", "经尿道前列腺切除术（TURP）", 3, 0, 2, 90, 1, "前列腺增生伴反复尿潴留，药物控制不佳"),
            new Template("56.0x00x003", "经尿道输尿管镜输尿管取石术", 3, 0, 2, 60, 0, "左输尿管上段结石 1.2cm，伴肾积水"),
            new Template("55.0106", "腹腔镜下肾囊肿去顶术", 3, 1, 1, 75, 0, "右肾下极囊肿直径 8cm，腰部胀痛"),
            new Template("61.4904", "睾丸鞘膜翻转术", 2, 1, 2, 45, 1, "左侧睾丸鞘膜积液进行性增大，坠胀不适"),
            new Template("57.3200x001", "膀胱镜检查", 2, 0, 4, 30, 0, "无痛性肉眼血尿待查，超声提示膀胱占位"),
            new Template("64.0x00", "包皮环切术", 1, 1, 1, 30, 1, "包茎反复感染，影响排尿与清洁，择期手术"),
            // ── 甲乳外科 ──
            // 保乳/腺体活检类术式标「仅女」：男性乳腺无腺体可保，男性乳腺发育做的是皮下乳腺组织切除，
            // 术式名不落在这两条上；不标会造出「男患者做乳腺部分切除」这种屏上一眼假的台次
            new Template("85.2301", "乳腺部分切除术", 2, 1, 1, 60, 2, "右乳占位 BI-RADS 4b，需术中冰冻明确性质"),
            new Template("85.1200x001", "乳腺活检术", 2, 0, 4, 40, 2, "左乳多发小结节，最大 1.5cm，需微创活检"),
            new Template("06.3100", "甲状腺病损切除术", 3, 1, 1, 95, 0, "左甲状腺结节 4cm 伴压迫感，穿刺倾向滤泡性肿瘤"),
            // ── 心胸外科 ──
            new Template("32.2002", "胸腔镜下肺大疱切除术", 3, 1, 1, 95, 0, "左侧自发性气胸反复发作，CT 见肺尖肺大疱"),
            new Template("36.1300", "三根冠状动脉的(主动脉)冠状动脉旁路移植", 4, 1, 1, 210, 0, "三支病变，左主干狭窄 70%，药物与介入均不适合"),
            new Template("37.0x00x002", "心包穿刺引流术", 2, 1, 4, 40, 0, "中等量心包积液伴心包填塞先兆，需引流缓解"),
            new Template("34.0401", "胸腔闭式引流术", 1, 2, 4, 50, 0, "肺炎合并胸腔积液，抗感染治疗后积液不吸收，需引流减压并送检明确性质"),
            // ── 肛肠外科 ──
            new Template("49.4900x003", "吻合器痔上黏膜环切术", 2, 2, 2, 55, 0, "Ⅲ度内痔反复脱出需手托回纳，保守治疗无效"),
            new Template("49.0100x004", "肛周脓肿切开引流术", 2, 2, 2, 40, 0, "肛周红肿热痛伴波动感，坐立不安，需急诊切开"),
            new Template("49.7301", "肛瘘挂线术", 2, 2, 2, 50, 0, "低位单纯性肛瘘反复溢脓，括约肌功能良好"),
            new Template("49.4500x002", "混合痔外剥内扎治疗", 2, 2, 2, 60, 0, "混合痔反复出血伴脱出，保守治疗半年无效"),
            // ── 神经外科 ──
            new Template("01.2408", "颅内血肿清除术", 4, 1, 1, 180, 0, "高血压脑出血 45ml，意识障碍进行性加重"),
            new Template("01.3108", "硬脑膜下钻孔引流术", 3, 1, 4, 70, 0, "双侧慢性硬膜下血肿，头痛伴对侧肢体乏力"),
            new Template("03.0900x010", "椎管减压术", 4, 1, 1, 200, 0, "腰椎管狭窄伴间歇性跛行 200 米，影像证实压迫"),
            new Template("02.3400x002", "脑室-腹腔分流术", 3, 1, 1, 90, 0, "交通性脑积水，进行性认知下降伴步态不稳"),
            new Template("39.5100", "钳夹动脉瘤", 4, 1, 1, 220, 0, "前交通动脉瘤 6mm，形态不规则，破裂风险高"),
            // ── 烧伤整形外科 ──
            new Template("86.6902", "中厚皮片移植术", 3, 2, 1, 110, 0, "右小腿深度烧伤创面 6%TBSA，肉芽创面需植皮"),
            new Template("86.3x01", "皮肤瘢痕切除术", 3, 1, 1, 100, 0, "面部烧伤后瘢痕挛缩致下睑外翻，影响闭眼"),
            new Template("86.9301", "皮肤扩张器植入术", 2, 1, 1, 70, 0, "头皮瘢痕性秃发，需扩张正常头皮后修复"),
            new Template("86.0401", "创面封闭式负压引流术（VSD)", 2, 2, 1, 60, 0, "左足糖尿病足溃疡深达肌腱，感染已控制需清创"),
            // ── 血管外科 ──
            new Template("38.7x04", "下腔静脉滤器置入术", 3, 0, 4, 50, 0, "下肢深静脉血栓合并肺栓塞风险，抗凝禁忌"),
            new Template("39.5000x031", "下肢动脉球囊扩张成形术", 4, 0, 4, 90, 0, "右下肢动脉硬化闭塞，间歇性跛行 100 米，ABI 0.45"),
            new Template("38.5902", "大隐静脉曲张结扎术", 2, 1, 4, 55, 0, "双下肢静脉曲张伴淤积性皮炎，微创闭合"),
            new Template("39.2700x001", "为肾透析的动静脉造瘘术", 2, 1, 4, 60, 0, "慢性肾衰需长期血透，前臂血管条件可"),
            // ── 肿瘤外科 ──
            new Template("43.9900x004", "根治性胃切除术", 4, 2, 1, 200, 0, "胃窦腺癌，术前分期 T3N1M0，需根治性切除"),
            new Template("45.7300x007", "右半结肠切除术", 4, 2, 1, 190, 0, "升结肠腺癌，肠镜活检证实，无远处转移"),
            new Template("48.6900x007", "直肠根治术", 4, 2, 1, 210, 0, "直肠上段腺癌，距肛缘 10cm，需保肛根治"),
            new Template("54.1100", "开腹探查术", 2, 1, 1, 60, 0, "不明原因腹水，影像提示腹膜增厚，需病理明确"),
            // ── 小儿外科 ──
            new Template("53.0202", "单侧腹股沟斜疝疝囊高位结扎术", 2, 1, 1, 40, 0, "右侧腹股沟斜疝反复嵌顿，1 岁 3 月，需手术"),
            new Template("62.5x00", "睾丸固定术", 2, 1, 1, 55, 1, "左侧隐睾，2 岁仍未下降至阴囊"),
            new Template("86.5900x006", "皮肤缝合术", 1, 2, 1, 35, 0, "额部裂伤 3cm，需全麻下清创缝合")
    );

    /**
     * @param code  ICD-9-CM3 编码，逐条取自 HIS {@code sys_icd9cm3}（手术申请单必须带码：
     *              不带码的台次回写下病案首页就是「有手术名、无手术码」，医保清单 A07 规则直接退单，
     *              DRG 手术组也进不去）
     * @param name  术式名，与 HIS 手术字典 op_name 逐字一致（HIS 会按名称判手术适应证与重复申请）
     * @param gender 性别适配：0-不限 / 1-仅男 / 2-仅女（男性专属术式前列腺、包皮、睾丸等标 1，
     *               排台时按患者性别过滤，避免女性患者排上男性专属术式）
     */
    private record Template(String code, String name, int level, int incision, int anesthesia, int minutes, int gender, String reason) {
    }

    private final BizSimProperties props;
    private final JourneyService journey;
    private final JsonHttp http;
    /** 外科在院名单用光时补造择期住院患者：手术室要有人上台，屏才不会上午就灯全灭。 */
    private final SurgicalWardSeeder wardSeeder;

    private final LongAdder planned = new LongAdder();
    private final LongAdder started = new LongAdder();
    private final LongAdder finished = new LongAdder();
    private final LongAdder failed = new LongAdder();

    /** 当天是否已经铺过台：铺台是幂等的，但没必要每个巡检都去翻一遍在院名单。 */
    private volatile LocalDate plannedDate;
    private volatile String lastError = "";
    /** 试通了的手术室岗位：申请/排台/核对/开台/完成都沿用它，下一个候选只在它失手时才启。 */
    private volatile String activeApplicant;
    /**
     * 择期口径是否已经被「申请人无手术授权」否定过。
     *
     * <p>本院的 手术申请 只有麻醉/手术室岗位有权限，而手术授权在医师台账上，两边对不上；
     * 一旦确认撞这条闸，后面直接按急诊加台开单，不再每台都先失败一次、多留一行报错。
     */
    private volatile boolean gateFallback;
    /** 单台失败后的冷却：HIS 拒了就别每 30 秒撞一次同一个错。 */
    private final Map<Long, Long> failUntil = new HashMap<>();
    /**
     * 术式关键词 → 必备住院诊断。
     *
     * <p>这份表不是编的，是 HIS「手术适应证」规则库 {@code biz_qc_rule_term}（rule_code=QC-OP-INDICATION-001）
     * 2026-12-21 的导出：HIS 判的是「术式名 contains 关键词」且「住院诊断 contains 必备诊断」，
     * 仿真侧提前用同一套口径挑术式，就不会先把一台必然被拒的单开出去再等它报错。
     *
     * <p>规则未覆盖的术式不判（与 HIS 同口径：规则没配 = 不拦），所以这里只列真配了的那些。
     */
    private static final Map<String, Set<String>> INDICATIONS = Map.ofEntries(
            Map.entry("胆囊切除", Set.of("胆囊结石", "胆囊炎", "胆囊息肉")),
            Map.entry("取石", Set.of("结石")),
            Map.entry("碎石", Set.of("结石")),
            Map.entry("阑尾切除", Set.of("阑尾炎")),
            Map.entry("剖宫产", Set.of("妊娠")),
            Map.entry("子宫切除", Set.of("子宫肌瘤", "子宫腺肌")),
            Map.entry("卵巢囊肿", Set.of("卵巢")),
            Map.entry("前列腺", Set.of("前列腺")),
            Map.entry("白内障", Set.of("白内障")),
            Map.entry("疝修补", Set.of("疝")),
            Map.entry("疝囊高位结扎", Set.of("疝")),
            Map.entry("骨折切开复位", Set.of("骨折")),
            Map.entry("骨折闭合复位", Set.of("骨折")),
            Map.entry("甲状腺", Set.of("甲状腺")),
            Map.entry("乳腺", Set.of("乳腺", "乳房")),
            Map.entry("扁桃体", Set.of("扁桃体")),
            // 下面这些术式 HIS 规则库没配，放行后会出现「胆囊结石做中心静脉置管」「肺癌做冠脉搭桥」
            // 这种术式与诊断两张皮的台次；同一套关键词口径在仿真侧先卡住，选人时自然换到诊断支持的术式
            Map.entry("鞘膜", Set.of("鞘膜积液", "睾丸", "疝")),
            Map.entry("中心静脉置管", Set.of("置管", "化疗", "营养", "静脉", "休克")),
            Map.entry("旁路移植", Set.of("冠状动脉", "冠心病", "心绞痛", "心肌梗")),
            Map.entry("滤器", Set.of("血栓", "栓塞", "静脉压迫")),
            Map.entry("血肿清除", Set.of("血肿", "出血")),
            Map.entry("钻孔引流", Set.of("血肿", "出血", "积液")),
            Map.entry("囊去顶", Set.of("囊肿")),
            Map.entry("膀胱镜", Set.of("膀胱", "血尿")),
            Map.entry("包皮", Set.of("包茎", "包皮", "疝")),
            Map.entry("静脉曲张", Set.of("静脉曲张")),
            Map.entry("造瘘", Set.of("透析", "肾衰", "尿毒症")),
            Map.entry("内固定", Set.of("骨折")),
            Map.entry("髓核", Set.of("突出")),
            Map.entry("半月板", Set.of("半月板", "膝关节")),
            Map.entry("全髋", Set.of("髋", "股骨颈")),
            Map.entry("皮片移植", Set.of("烧伤", "创面", "瘢痕")),
            Map.entry("VSD", Set.of("创面", "感染", "烧伤", "坏死")),
            Map.entry("根治", Set.of("癌", "恶性肿瘤", "肿瘤")),
            Map.entry("肺大疱", Set.of("气胸", "肺大疱", "肺结节", "肺"))
    );

    /**
     * 运行时从报错文案里学到的适应证：术式名 → 必备诊断。
     *
     * <p>这是「拿日志做判断」的落点：报错原文是「拟施手术「X」的适应证为「A」或「B」……」，
     * 把 A/B 抽出来记住，下一台就知道这个术式要先看诊断，而不是原地再撞一次。
     */
    private final Map<String, Set<String>> learnedIndications = new ConcurrentHashMap<>();
    /** 报错里「适应证为「A」或「B」」的抽取：只认中文引号，抽不到就不学，不猜。 */
    private static final Pattern QUOTED = Pattern.compile("「([^」]+)」");
    /** 已签过术前清点的台次：术中每个节拍都要补签一次的话，光查清点单就把 HIS 打满了。 */
    private final Set<Long> preopCounted = ConcurrentHashMap.newKeySet();
    /** 已补过麻醉文书（术前访视 + 麻醉记录）的台次，避免巡检反复打接口。 */
    private final Set<Long> anesthesiaFiled = ConcurrentHashMap.newKeySet();
    /**
     * 被 HIS 判过「术式与诊断不匹配（适应证不符）」的「科室ID|术式」。
     *
     * <p>这条拒绝与患者无关、与时间无关：只要诊断里没有对应诊断，换谁开、什么时候开都是同一句。
     * 记下来让模板轮转跳过它，别每台都先失败一次；一个科的术式全进了黑名单，这个科本轮就不排。
     */
    private final Set<String> blockedOps = ConcurrentHashMap.newKeySet();
    /** 失败账本：同类拒绝只报一次，冷却期内不再重复打 HIS 前先短路。 */
    private final FailureGuard failures = new FailureGuard("operation");

    /** 患者已出院/已结算的台：HIS 侧收不了口，记下来不再推进。 */
    private final Set<Long> closedCases = ConcurrentHashMap.newKeySet();
    /** 计划结束超过这么多分钟还没收台的台次，按实际时间收台（结束时间不写回计划点）。 */
    private static final long OVERTIME_FORCE_MINUTES = 20;
    /**
     * 超计划结束这么多分钟以上，判为「仿真自己停摆」而不是手术真做长了：按计划结束时间补录。
     *
     * <p>没有这条兜底时，巡检一旦被挡（清点明细读不到、权限、HIS 拒单），台次会一路挂到深夜，
     * 恢复后第一轮就把 now 当结束时间写进 HIS——病案首页和麻醉记录里会出现 4~11 小时的台次，
     * 比屏上多挂一会儿更难解释。真做长的（超 20~80 分钟）仍按实际时间收。
     */
    private static final long OVERTIME_STALL_MINUTES = 80;
    /** 逾期台次巡检节流：10 分钟一次，别每个节拍都去翻历史单。 */
    private volatile long overdueSweepAt = 0L;
    /** 团队轮转游标：今天的台次在几个外科科室之间轮着来，而不是先把一个科的患者排光。 */
    private long teamCursor = 0;
    /** 在院名单缓存（科室 → 患者）：5 分钟一刷，节拍里不做十几个分页查询。 */
    private volatile Map<Long, List<JsonNode>> wardCache = Map.of();
    private volatile long wardCacheAt = 0L;
    /** 一个候台对象：哪个科的患者、由哪个团队开台。 */
    private record Case(JsonNode admission, BizSimProperties.Operation.Team team) {
    }

    /**
     * HIS 给出的排台人员候选：主刀限「申请科室医师 + 手术授权够级」，麻醉限「麻醉岗 + 麻醉授权够级」。
     *
     * <p>{@code surgeonId = 0} 表示这个科没有够级的术者——不是排台失败，是这个术式本院做不了，
     * 该撤单+停用术式，而不是留在待排里一天天撞闸。
     */
    private record Staff(long surgeonId, String surgeonName, List<Long> anesthetistIds, List<Long> nurseIds,
                         List<Long> assistantIds, int requiredAssistants) {
        boolean staffable() {
            return surgeonId > 0;
        }
    }

    /** 本台实际排上去的主刀/麻醉：间或人被换过时，占用表要按真人记，否则下一台会重复占同一个人。 */
    private long lastSurgeon;
    private long lastAnesthetist;
    /**
     * 本台实际排上去的洗手 / 巡回护士。
     *
     * <p>2026-12-26 起 HIS 的排台入参把这两位改成必填（手术安全核查要求手术室护士在场、
     * 器械清点由洗手与巡回共同完成），之前只传术者与麻醉的排台一律被 {@code @NotNull} 拒掉，
     * 手术室巡检于是每轮都在冷却里打转，公告屏一整天「今日无排台手术」。
     */
    private long lastScrubNurse;
    private long lastCirculatingNurse;
    /**
     * 手术室护士池（手术部在岗 10042）。从 HIS 排台候选名单学来，取不到退回 count-nurses 配置。
     */
    private volatile List<Long> nursePool = List.of();
    /** 今日每位护士已经跟了几台（按 today 行重建）：派台时给台数最少的那位，屏上才不会总是同两人。 */
    private final Map<Long, Integer> nurseLoad = new HashMap<>();
    /** 今日每位助手已经跟了几台（同上）：同科室医师轮着上，别总压在同一个人身上。 */
    private final Map<Long, Integer> assistantLoad = new HashMap<>();
    /**
     * 本台实际排上去的助手。
     *
     * <p>HIS 助手人数闸口：一级 0、二级 1、三/四级 2，术式目录可单独覆盖（特大术式可要求 3 人）。
     * 人数不够排台接口直接拒单；一级（包皮环切、体表小肿物）仍允许单人主刀。
     */
    private long[] lastAssistants = new long[0];
    /**
     * 术式等级 → 够级麻醉医师（从 HIS 候选名单学来）。
     *
     * <p>麻醉池是按科室编制配的（30 人，二级到四级都有），随手派一位给四级台就会被
     * 「麻醉授权上限二级」拒掉。问到候选名单后按等级记住谁能上，下一台派台时就只在这批人里挑。
     */
    private final Map<Integer, Set<Long>> anesByLevel = new ConcurrentHashMap<>();

    /** 该住院已有同名在途台：本轮跳过，不是错误、也不该占一个新时段。 */
    private static final RuntimeException SKIPPED = new IllegalStateException("SKIPPED");
    /** 手术室调度：ipd:surgery:schedule / ipd:surgery:confirm 的唯一持有角色（2026-12-17 起）。 */
    private static final String DISPATCH_ROLE_CODE = "10055";

    /** 手术室护士：器械清点三接口的唯一权限持有岗位。 */
    private static final String COUNT_ROLE_CODE = "10042";

    public OperationTheatreService(BizSimProperties props, JourneyService journey) {
        this.props = props;
        this.journey = journey;
        this.http = new JsonHttp(props.getBaseUrl());
        this.wardSeeder = new SurgicalWardSeeder(this.http);
    }

    private BizSimProperties.Operation cfg() {
        return props.getOperation();
    }

    // ── 对外入口 ────────────────────────────────────────────

    /** 巡检一次：先补当天的台（没铺过才铺），再按计划时段推进。 */
    public synchronized Map<String, Object> once() {
        BizSimProperties.Operation c = cfg();
        Map<String, Object> out = new LinkedHashMap<>();
        if (!c.isEnabled()) {
            out.put("ok", false);
            out.put("message", "手术室仿真已关闭（cs-sim.operation.enabled=false）");
            return out;
        }
        try {
            // 每个节拍都补台 + 推进：排班是滚动的，不是早上排一次就定死
            out.put("plan", planToday());
            out.put("tick", tick());
            out.put("ok", true);
            lastError = "";
            FailureLog.clear("op:once");
        } catch (Exception e) {
            lastError = e.getMessage();
            failed.increment();
            // 同一原因 5 分钟喊一次：巡检是死循环，HIS 挂着时这里每 tick 一条会淹没真实业务错
            if (FailureLog.allow("op:once", 300)) {
                log.warn("手术室巡检未成功：{}", e.getMessage());
            } else {
                log.debug("手术室巡检仍未成功：{}", e.getMessage());
            }
            out.put("ok", false);
            out.put("message", e.getMessage());
        }
        out.put("message", lastError.isBlank() ? "巡检完成" : "最近一次失败：" + lastError);
        return out;
    }

    /** 看板/调试用：今天排了哪几台、各在哪一步。 */
    public synchronized Map<String, Object> board() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            List<JsonNode> rows = todayRows(sessionToken());
            List<Map<String, Object>> cases = new ArrayList<>();
            int running = 0;
            int done = 0;
            for (JsonNode r : rows) {
                boolean isDone = r.path("operationStatus").asInt(0) == 3 || !r.path("operationEndTime").isNull();
                boolean isRunning = !r.path("operationStartTime").isNull() && r.path("operationEndTime").isNull() && !isDone;
                if (isDone) done++;
                if (isRunning) running++;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", r.path("id").asLong());
                m.put("patientName", r.path("patientName").asText(""));
                m.put("room", r.path("operationRoom").asText(""));
                m.put("plannedStart", r.path("plannedStartTime").asText(""));
                m.put("plannedEnd", r.path("plannedEndTime").asText(""));
                m.put("start", r.path("operationStartTime").asText(""));
                m.put("end", r.path("operationEndTime").asText(""));
                m.put("status", r.path("operationStatus").asInt(-1));
                m.put("statusText", r.path("operationStatusText").asText(""));
                m.put("operationName", r.path("plannedOperationName").asText(""));
                m.put("surgeonName", r.path("surgeonName").asText(""));
                m.put("anesthetistName", r.path("anesthetistName").asText(""));
                m.put("anesthesiaTypeText", r.path("anesthesiaTypeText").asText(""));
                m.put("running", isRunning);
                m.put("done", isDone);
                cases.add(m);
            }
            out.put("ok", true);
            out.put("date", LocalDate.now().format(DATE));
            out.put("night", isNight(LocalDateTime.now(), cfg()));
            out.put("rooms", cfg().roomList().size());
            out.put("anesthetists", anesthetistIds().size());
            out.put("total", rows.size());
            out.put("running", running);
            out.put("done", done);
            out.put("cases", cases);
            out.put("planned", planned.sum());
            out.put("started", started.sum());
            out.put("finished", finished.sum());
            out.put("failed", failed.sum());
            out.put("lastError", lastError);
            // 被 HIS 按适应证拒掉的术式：看板能直接看出「这个科为什么今天不排台」
            out.put("blockedOps", blockedOps.stream().sorted().toList());
            out.put("cooling", failures.snapshot(10));
        } catch (Exception e) {
            out.put("ok", false);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /**
     * 滚动排台：手术排班不是早上排死一班，而是后台随时补台。
     *
     * <p>白班：四个间同时开，谁先空出来就排谁家；一张台要同时占住「间 + 主刀 + 麻醉」三样，
     * 排之前先把今天已排的占用读出来，撞上谁就往后推——HIS 那边排台会拦人力冲突，
     * 仿真这里先算一遍，才不会一台一台被拒。
     *
     * <p>夜班（day-start 之前、day-end 之后）：只开值班间做急诊，两台之间留清场时间，
     * 屏上不至于到了晚上九点就全是灰的「已完成」。过了 day-end 不再排择期。
     *
     * <p>当天首跑如果一台都没有，白天先补一台已做完的和一台正在台上的，屏上立刻就有
     * 「已完成 / 进行中 / 待开始」三态；夜里不补——夜间只有急诊，编一台择期反而穿帮。
     */
    public synchronized Map<String, Object> planToday() {
        BizSimProperties.Operation c = cfg();
        Map<String, Object> out = new LinkedHashMap<>();
        if (!c.isEnabled()) {
            out.put("ok", false);
            out.put("message", "手术室仿真已关闭（cs-sim.operation.enabled=false）");
            return out;
        }
        String token = sessionToken();
        LocalDateTime now = LocalDateTime.now().withSecond(0).withNano(0);
        // 起点按日期轮转：固定从 1 号开始的话，每天第一台永远落 1 号（详见 rotateByDay 注释）
        List<String> rooms = rotateByDay(c.roomList(), now);
        if (rooms.isEmpty()) {
            out.put("ok", false);
            out.put("message", "rooms 没配，排不了台");
            return out;
        }

        boolean night = isNight(now, c);
        List<JsonNode> today = new ArrayList<>(todayRows(token));
        Map<Long, Boolean> usedAdmission = new HashMap<>();
        Occupancy occ = new Occupancy();
        nurseLoad.clear();
        assistantLoad.clear();
        for (JsonNode r : today) {
            usedAdmission.put(r.path("admissionId").asLong(), true);
            if (r.path("operationStatus").asInt(-1) == 4) {
                continue;      // 取消的台不占间、不占人
            }
            LocalDateTime s = parse(r.path("plannedStartTime").asText(""));
            LocalDateTime e = parse(r.path("plannedEndTime").asText(""));
            if (s == null || e == null) {
                continue;
            }
            occ.book(r.path("operationRoom").asText(""), s, e);
            occ.book(r.path("surgeonId").asLong(0), s, e);
            occ.book(r.path("anesthetistId").asLong(0), s, e);
            // 巡回 / 洗手护士也占人：同一人同一时段不能站两个间，不记则本轮会把同一位护士
            // 铺到重叠的两台上，被 HIS 按「分身」拒掉，白跑一次冷却
            occ.book(r.path("circulatingNurseId").asLong(0), s, e);
            occ.book(r.path("scrubNurseId").asLong(0), s, e);
            nurseLoad.merge(r.path("circulatingNurseId").asLong(0), 1, Integer::sum);
            nurseLoad.merge(r.path("scrubNurseId").asLong(0), 1, Integer::sum);
            // 助手同样占人（HIS 按人去重判分身），不记则本轮给同一助手派两台重叠的台
            for (String raw : r.path("assistantIds").asText("").split(",")) {
                long assistantId = parseId(raw);
                if (assistantId > 0) {
                    occ.book(assistantId, s, e);
                    assistantLoad.merge(assistantId, 1, Integer::sum);
                }
            }
        }

        List<String> notes = new ArrayList<>();
        int created = 0;

        // 今天每位麻醉已经跟了几台：派台时优先给最闲的那位，不然一重启就总是头两个人轮着上，
        // 后面几位一天零台——值班表看着就不像真的
        Map<Long, Integer> anesLoad = new HashMap<>();
        for (JsonNode r : today) {
            if (r.path("operationStatus").asInt(-1) != 4) {
                anesLoad.merge(r.path("anesthetistId").asLong(0), 1, Integer::sum);
            }
        }

        // 今天每间已经排了几台：派台按「间台数」最少的先铺。
        // 只看「谁最早能开工」时，所有间一开始都是空的、开始时间全部并列，代码保留先遇到的
        // 那一间 —— 结果每天顺着房间号一路塞（1-7 号空着、8 号以后每间三四台），
        // 真实手术室是二十间各开一两台同时干，不是把病人排成一列。
        Map<String, Integer> roomLoad = new HashMap<>();
        for (JsonNode r : today) {
            if (r.path("operationStatus").asInt(-1) != 4) {
                roomLoad.merge(r.path("operationRoom").asText(""), 1, Integer::sum);
            }
        }

        boolean firstOfDay = plannedDate == null || !plannedDate.equals(LocalDate.now());
        plannedDate = LocalDate.now();

        Map<Long, List<JsonNode>> wardByDept = null;

        // ① 当天首跑：先把「今天已经干过的活」补出来，屏上才不是一个空手术室
        //    今天一台都没有 → 先铺两台样板（已完成 / 在台上），三态齐全；
        //    已经有旧铺底的几台 → 就按今天的开台时段一路补到此刻，补齐一天的真实密度
        if (firstOfDay) {
            wardByDept = inWardByDept(token);
            if (today.isEmpty() && !night) {
                created += backfill(token, today, wardByDept, usedAdmission, occ, rooms, notes);
            }
            created += catchUpDay(token, today, wardByDept, usedAdmission, occ, rooms, notes, anesLoad, roomLoad);
        }

        // ② 滚动补台：白班按「间 × 人」一起排，夜班只在值班间开急诊
        int pending = pendingCount(today);
        int target = night ? Math.max(1, c.getNightPending()) : Math.max(1, c.getBacklog());
        int guard = 0;
        // 一轮巡检最多补造一次住院：造人是重活，别在一个 while 里把 120 个名额一次抽干
        boolean seededThisRound = false;
        while (pending < target && today.size() < c.getMaxPerDay() && guard++ < 40) {
            if (wardByDept == null) {
                wardByDept = inWardByDept(token);
            }
            Case cand = nextCase(wardByDept, usedAdmission);
            if (cand == null && !seededThisRound) {
                // 名单用光不是「今天没手术」：择期患者提前一天收住院，第二天上台。
                // 这里按这个节奏把外科住院补出来（入院时间记在昨天），补完再挑一次，
                // 不然屏上十一点就写「今日待开始台次已排完」，看着像手术室停摆。
                int sowed = wardSeeder.seed(teams(), pool(), Math.max(2, target - pending), notes);
                seededThisRound = sowed > 0;
                if (sowed > 0) {
                    wardCacheAt = 0L;
                    wardCache = Map.of();
                    wardByDept = inWardByDept(token);
                    cand = nextCase(wardByDept, usedAdmission);
                }
            }
            if (cand == null) {
                notes.add("外科各科在院名单里没有可排台的患者");
                break;
            }
            Template t = templateFor(cand.team(), today.size(), cand.admission());
            if (t == null) {
                // 这个患者本轮不该开台：记 used 让 nextCase 换人，不能 break——
                // 一个科诊断不支持就把别的科能排的台一起堵死。
                usedAdmission.put(cand.admission().path("admissionId").asLong(), true);
                String msg = cand.team().getDeptName() + " 的在院诊断不支持本科任何术式，本轮跳过";
                if (!notes.contains(msg)) {
                    notes.add(msg);
                }
                continue;
            }
            boolean emergency = night
                    || SimRand.r().nextDouble() < c.getEmergencyRate();
            Slot slot = pickSlot(occ, cand, t, now, night, emergency, anesLoad, roomLoad);
            if (slot == null) {
                notes.add(night ? "值班间今夜的空档也排满了" : "今天的台已排到 day-end 或手术间排满");
                break;
            }
            long admissionId = cand.admission().path("admissionId").asLong();
            usedAdmission.put(admissionId, true);
            try {
                if (createCase(cand, today.size(), slot, t, occ)) {
                    created++;
                    pending++;
                    today.add(syntheticSlot(slot));
                    occ.book(slot.room(), slot.start(), slot.end());
                    // 人按「实际排上去的那位」记：术者/麻醉被候选名单换过时，
                    // 还按配置里的人占位，下一台就会重复占同一个人、被 HIS 判分身
                    occ.book(lastSurgeon > 0 ? lastSurgeon : surgeonOf(cand), slot.start(), slot.end());
                    occ.book(lastAnesthetist > 0 ? lastAnesthetist : slot.anesthetistId(), slot.start(), slot.end());
                    occ.book(lastCirculatingNurse, slot.start(), slot.end());
                    occ.book(lastScrubNurse, slot.start(), slot.end());
                    nurseLoad.merge(lastCirculatingNurse, 1, Integer::sum);
                    nurseLoad.merge(lastScrubNurse, 1, Integer::sum);
                    for (long assistant : lastAssistants) {
                        occ.book(assistant, slot.start(), slot.end());
                        assistantLoad.merge(assistant, 1, Integer::sum);
                    }
                    anesLoad.merge(lastAnesthetist > 0 ? lastAnesthetist : slot.anesthetistId(), 1, Integer::sum);
                    roomLoad.merge(slot.room(), 1, Integer::sum);
                } else {
                    // 该患者已有在途台（跨天遗留），换下一个人，这个时段不算被占用
                    notes.add("跳过已有在途台的患者：" + cand.admission().path("patientName").asText(""));
                }
            } catch (Exception e) {
                // 单个患者排不进去（多为主刀/麻醉在同一时段被占、或该科数据范围不批）不该拖垮整轮：
                // 患者已记为已用，直接换下一个，否则一轮巡检只排成一两台的科室会把后面全堵住。
                noteCaseFailure(cand.admission(), cand.team(), t, e, notes);
                continue;
            }
        }

        planned.add(created);
        out.put("ok", true);
        out.put("created", created);
        out.put("todayTotal", today.size());
        out.put("backlog", pending);
        out.put("night", night);
        out.put("rooms", night ? List.of(c.getNightRoom()) : rooms);
        out.put("notes", notes);
        out.put("message", created == 0 ? "没排新台" : "新排 " + created + " 台，今天共 " + today.size() + " 台");
        return out;
    }

    /** 当天首跑的历史台：一台已结束、一台正在台上，只为让屏上三态齐全。 */
    private int backfill(String token, List<JsonNode> today, Map<Long, List<JsonNode>> wardByDept,
                         Map<Long, Boolean> used, Occupancy occ, List<String> rooms, List<String> notes) {
        LocalDateTime now = LocalDateTime.now().withSecond(0).withNano(0);
        int created = 0;
        int[][] offsets = {{-150, -60}, {-60, 30}};   // 相对现在：已做完的、正在台上的
        for (int i = 0; i < offsets.length && i < rooms.size(); i++) {
            Case cand = nextCase(wardByDept, used);
            if (cand == null) {
                notes.add("外科各科在院名单不够，历史台没补全");
                break;
            }
            used.put(cand.admission().path("admissionId").asLong(), true);
            Template t = templateFor(cand.team(), i, cand.admission());
            if (t == null) {
                notes.add(cand.team().getDeptName() + " 的在院诊断不支持本科任何术式，历史台没补");
                continue;
            }
            LocalDateTime s = now.plusMinutes(offsets[i][0]);
            LocalDateTime e = now.plusMinutes(offsets[i][1]);
            List<Long> anesthes = anesthetistsFor(t.level());
            Slot slot = new Slot(rooms.get(i), s, e, false, anesthes.get(i % anesthes.size()));
            try {
                if (createCase(cand, today.size(), slot, t, occ)) {
                    created++;
                    today.add(syntheticSlot(slot));
                    occ.book(slot.room(), s, e);
                    occ.book(lastSurgeon > 0 ? lastSurgeon : surgeonOf(cand), s, e);
                    occ.book(lastAnesthetist > 0 ? lastAnesthetist : slot.anesthetistId(), s, e);
                    occ.book(lastCirculatingNurse, s, e);
                    occ.book(lastScrubNurse, s, e);
                    nurseLoad.merge(lastCirculatingNurse, 1, Integer::sum);
                    nurseLoad.merge(lastScrubNurse, 1, Integer::sum);
                    for (long assistant : lastAssistants) {
                        occ.book(assistant, s, e);
                        assistantLoad.merge(assistant, 1, Integer::sum);
                    }
                } else {
                    notes.add("历史台跳过：" + cand.admission().path("patientName").asText("") + " 已有在途台");
                }
            } catch (Exception ex) {
                noteCaseFailure(cand.admission(), cand.team(), t, ex, notes);
            }
        }
        return created;
    }

    /**
     * 补当天已经过去的历史台：从 day-start 起，三个间同时连台，一路铺到此刻
     * （过了 day-end 就铺到收工时刻），最多铺到 max-per-day。
     *
     * <p>为什么要有这一步：仿真服务白天可能没在跑（开发重启用 IDEA、机器刚开机、昨天挂着没重启），
     * 到晚上一开机，公告屏「今日」只剩几条旧铺底的台，看着像全院停诊。真实手术室的墙屏在
     * 夜里看到的是「今天干了三十多台」——所以首跑时按当天的开台时段把这段历史补出来，
     * 计划时段落在过去的台交给下一次巡检逐台补录开台与收台，实际起止时间也就有了。
     *
     * <p>补的时候同样要占住「间 + 主刀 + 麻醉」：不然 HIS 排台会被人力冲突拒。
     */
    private int catchUpDay(String token, List<JsonNode> today, Map<Long, List<JsonNode>> wardByDept,
                           Map<Long, Boolean> used, Occupancy occ, List<String> rooms, List<String> notes,
                           Map<Long, Integer> anesLoad, Map<String, Integer> roomLoad) {
        BizSimProperties.Operation c = cfg();
        LocalDateTime now = LocalDateTime.now().withSecond(0).withNano(0);
        LocalDateTime dayStart = now.toLocalDate().atTime(LocalTime.parse(c.getDayStart()));
        LocalDateTime dayEnd = now.toLocalDate().atTime(LocalTime.parse(c.getDayEnd()));
        // 只补到此刻；已经过了收工时刻就补到收工，夜里不开择期
        LocalDateTime cut = now.isBefore(dayEnd) ? now : dayEnd;
        if (!cut.isAfter(dayStart.plusMinutes(60))) {
            return 0;      // 早上刚开台，没什么历史可补
        }
        int gap = Math.max(0, c.getRoomGapMinutes());
        int created = 0;
        int guard = 0;
        while (today.size() < c.getMaxPerDay() && guard++ < 60) {
            if (wardByDept == null) {
                wardByDept = inWardByDept(token);
            }
            Case cand = nextCase(wardByDept, used);
            if (cand == null) {
                notes.add("在院名单不够，历史台补到 " + today.size() + " 台为止");
                break;
            }
            Template t = templateFor(cand.team(), today.size(), cand.admission());
            if (t == null) {
                // 同上：跳过这个人，别让一个诊断不支持的科室终止整段补台
                used.put(cand.admission().path("admissionId").asLong(), true);
                String msg = cand.team().getDeptName() + " 的在院诊断不支持本科任何术式，历史台跳过";
                if (!notes.contains(msg)) {
                    notes.add(msg);
                }
                continue;
            }
            Slot slot = pickSlotBetween(occ, cand, t, dayStart, cut, rooms, gap, anesLoad, roomLoad);
            if (slot == null) {
                break;     // 今天的间位已经排满
            }
            long admissionId = cand.admission().path("admissionId").asLong();
            used.put(admissionId, true);
            try {
                if (createCase(cand, today.size(), slot, t, occ)) {
                    created++;
                    today.add(syntheticSlot(slot));
                    occ.book(slot.room(), slot.start(), slot.end());
                    occ.book(lastSurgeon > 0 ? lastSurgeon : surgeonOf(cand), slot.start(), slot.end());
                    occ.book(lastAnesthetist > 0 ? lastAnesthetist : slot.anesthetistId(), slot.start(), slot.end());
                    occ.book(lastCirculatingNurse, slot.start(), slot.end());
                    occ.book(lastScrubNurse, slot.start(), slot.end());
                    nurseLoad.merge(lastCirculatingNurse, 1, Integer::sum);
                    nurseLoad.merge(lastScrubNurse, 1, Integer::sum);
                    for (long assistant : lastAssistants) {
                        occ.book(assistant, slot.start(), slot.end());
                        assistantLoad.merge(assistant, 1, Integer::sum);
                    }
                    anesLoad.merge(lastAnesthetist > 0 ? lastAnesthetist : slot.anesthetistId(), 1, Integer::sum);
                    roomLoad.merge(slot.room(), 1, Integer::sum);
                }
            } catch (Exception e) {
                String msg = e.getMessage() == null ? "" : e.getMessage();
                noteCaseFailure(cand.admission(), cand.team(), t, e, notes);
                if (msg.contains("没有权限访问") || msg.contains("无权")) {
                    // 这个人的住院数据不在当前账号的数据范围内：换谁排都会被拒，别刷 WARN
                    log.debug("历史台跳过（数据范围外）admissionId={}：{}", admissionId, msg);
                }
                break;
            }
        }
        if (created > 0) {
            log.info("补齐当天历史台 {} 台（{}-{} 时段），今天共 {} 台", created,
                    dayStart.format(HHMM), cut.format(HHMM), today.size());
        }
        return created;
    }

    /** 在 [earliest, limit] 里找一个「间 + 主刀 + 麻醉」都能开工的最早时段（补历史台用）。 */
    private Slot pickSlotBetween(Occupancy occ, Case cand, Template t, LocalDateTime earliest,
                                 LocalDateTime limit, List<String> rooms, int gap,
                                 Map<Long, Integer> anesLoad, Map<String, Integer> roomLoad) {
        long surgeonId = surgeonOf(cand);
        int minutes = Math.max(15, t.minutes());
        List<Long> anesthes = anesthetistsFor(t.level());
        Slot best = null;
        for (String room : rooms) {
            if (room == null || room.isBlank()) {
                continue;
            }
            LocalDateTime free = occ.roomFree(room, gap);
            LocalDateTime start = (free == null || free.equals(LocalDateTime.MIN) || free.isBefore(earliest))
                    ? earliest : free;
            start = roundUpTo5(start);
            long anesth = 0;
            for (int i = 0; i < 3; i++) {
                LocalDateTime s1 = occ.nextFree(surgeonId, start, minutes);
                LocalDateTime chosenAt = null;
                long chosen = 0;
                for (long id : anesthes) {
                    LocalDateTime s = occ.nextFree(id, s1, minutes);
                    if (prefer(s, id, chosenAt, chosen, anesLoad)) {
                        chosenAt = s;
                        chosen = id;
                    }
                }
                if (chosenAt == null) {
                    break;
                }
                anesth = chosen;
                if (chosenAt.equals(start)) {
                    break;
                }
                start = chosenAt;
            }
            if (anesth == 0 || !occ.free(surgeonId, start, minutes)) {
                continue;
            }
            if (start.plusMinutes(minutes).isAfter(limit)) {
                continue;
            }
            if (best == null || betterRoom(room, start, best, roomLoad)) {
                best = new Slot(room, start, start.plusMinutes(minutes), false, anesth);
            }
        }
        return best;
    }

    /**
     * 派台时挑哪位麻醉：先比谁能更早空出来；同一时刻都能上的，给今天跟台最少的那位。
     *
     * <p>只按「最早空出来」挑的话，池子里总落在排在前面的两三位身上，其余几位一天零台——
     * 值班表一眼就假。所以并列时按当天的台次量摊平。
     */
    private static boolean prefer(LocalDateTime candidate, long id, LocalDateTime currentBestAt,
                                  long currentBestId, Map<Long, Integer> anesLoad) {
        if (currentBestAt == null) {
            return true;
        }
        if (candidate.isBefore(currentBestAt)) {
            return true;
        }
        if (candidate.isAfter(currentBestAt)) {
            return false;
        }
        int a = anesLoad == null ? 0 : anesLoad.getOrDefault(id, 0);
        int b = anesLoad == null ? 0 : anesLoad.getOrDefault(currentBestId, 0);
        return a < b;
    }

    /**
     * 当天的手术间遍历顺序：起点按日期在清单上轮转。
     *
     * <p>原来固定从「1号手术间」开始遍历，而每天开场时所有间都空、{@code start} 全部并列，
     * 代码用「严格早于」比较，并列就保留先遇到的那个 —— 于是每天第一台永远落 1 号、
     * 第二台 2 号……一个月下来 1 号累计 80 台、15 号以后只有二十几台，
     * 利用率表一眼就看出是造的。
     *
     * <p>起点按 epochDay 轮转后，规则不变（仍然选最早能开工的间，同一间连续接台也保留），
     * 但"每天从哪一间开始铺"会摊到全部择期间上，长周期利用率自然收敛。
     */
    private static List<String> rotateByDay(List<String> rooms, LocalDateTime at) {
        int n = rooms.size();
        if (n <= 1) {
            return rooms;
        }
        int offset = (int) Math.floorMod(at.toLocalDate().toEpochDay(), (long) n);
        if (offset == 0) {
            return rooms;
        }
        List<String> out = new ArrayList<>(n);
        out.addAll(rooms.subList(offset, n));
        out.addAll(rooms.subList(0, offset));
        return out;
    }

    /**
     * 挑一个能开工的（间 + 时段 + 麻醉）。
     *
     * <p>不是「挑最早空出来的间」就完事：HIS 排台会拦「同一主刀/麻醉不能同时分身两台」，
     * 只挑间会让后一台必然被拒。这里把间、主刀、麻醉三份占用合起来算，谁忙就把开始时间
     * 往后推，麻醉从池子里挑「最早能腾出手」的那位，最后取整体最早的那一组。
     */
    private Slot pickSlot(Occupancy occ, Case cand, Template t, LocalDateTime now,
                          boolean night, boolean emergency, Map<Long, Integer> anesLoad,
                          Map<String, Integer> roomLoad) {
        BizSimProperties.Operation c = cfg();
        long surgeonId = surgeonOf(cand);
        int minutes = night ? Math.max(20, c.getNightMinutes()) : Math.max(15, t.minutes());
        int lead = night ? Math.max(5, c.getNightLead()) : Math.max(5, c.getLeadMinutes());
        LocalDateTime limit = night
                ? nextDayStart(now, c)
                : now.toLocalDate().atTime(LocalTime.parse(c.getDayEnd()));
        List<String> rooms = night ? List.of(c.getNightRoom()) : rotateByDay(c.roomList(), now);
        LocalDateTime earliest = now.plusMinutes(lead);
        int gap = night ? Math.max(0, c.getNightGap()) : Math.max(0, c.getRoomGapMinutes());
        List<Long> anesthes = anesthetistsFor(t.level());

        Slot best = null;
        for (String room : rooms) {
            if (room == null || room.isBlank()) {
                continue;
            }
            LocalDateTime start = occ.roomFree(room, gap);
            if (start.isBefore(earliest)) {
                start = earliest;
            }
            start = roundUpTo5(start);

            long anesth = 0;
            // 主刀与麻醉互相让位：把开始时间推到两人都空出来的最早一刻，最多迭代三次
            for (int i = 0; i < 3; i++) {
                LocalDateTime s1 = occ.nextFree(surgeonId, start, minutes);
                LocalDateTime chosenAt = null;
                long chosen = 0;
                for (long id : anesthes) {
                    LocalDateTime s = occ.nextFree(id, s1, minutes);
                    if (prefer(s, id, chosenAt, chosen, anesLoad)) {
                        chosenAt = s;
                        chosen = id;
                    }
                }
                if (chosenAt == null) {
                    break;
                }
                anesth = chosen;
                if (chosenAt.equals(start)) {
                    break;
                }
                start = chosenAt;
            }
            if (anesth == 0 || !occ.free(surgeonId, start, minutes) || !occ.free(anesth, start, minutes)) {
                continue;
            }
            if (start.plusMinutes(minutes).isAfter(limit)) {
                continue;
            }
            if (best == null || betterRoom(room, start, best, roomLoad)) {
                best = new Slot(room, start, start.plusMinutes(minutes), emergency, anesth);
            }
        }
        return best;
    }

    private record Slot(String room, LocalDateTime start, LocalDateTime end, boolean emergency, long anesthetistId) {
    }

    /**
     * 间位挑选规则：先比「这间今天已经排了几台」，台数少的优先；台数并列才比谁更早能开工。
     *
     * <p>单纯取最早开工会让所有空着的间并列、由遍历顺序决定，于是每天从轮转起点顺着房间号
     * 一路塞满，另一半手术间一整天不开门。按台数摊开后，二十间各排一两台同时进行，
     * 与真实手术室「上午各路同时开台、下午收尾」的密度一致。
     */
    private static boolean betterRoom(String room, LocalDateTime start, Slot best, Map<String, Integer> roomLoad) {
        int load = roomLoad == null ? 0 : roomLoad.getOrDefault(room, 0);
        int bestLoad = roomLoad == null ? 0 : roomLoad.getOrDefault(best.room(), 0);
        if (load != bestLoad) {
            return load < bestLoad;
        }
        return start.isBefore(best.start());
    }

    /** 本地视图里的一条台次，只为算台数与空档用（不参与推进、不回写）。 */
    private JsonNode syntheticSlot(Slot s) {
        ObjectNode n = http.mapper().createObjectNode();
        n.put("operationRoom", s.room());
        n.put("plannedStartTime", s.start().format(DATETIME));
        n.put("plannedEndTime", s.end().format(DATETIME));
        n.put("operationStatus", 1);
        n.putNull("operationEndTime");
        return n;
    }

    private static LocalDateTime roundUpTo5(LocalDateTime t) {
        int m = t.getMinute();
        int bump = (5 - m % 5) % 5;
        LocalDateTime r = t.plusMinutes(bump).withSecond(0).withNano(0);
        return r;
    }

    /** 待排 + 已排 + 核对完成（还没收台）的台数。 */
    private int pendingCount(List<JsonNode> rows) {
        int n = 0;
        for (JsonNode r : rows) {
            int status = r.path("operationStatus").asInt(-1);
            boolean ended = !r.path("operationEndTime").isNull() && !r.path("operationEndTime").asText("").isBlank();
            if (status >= 0 && status <= 2 && !ended) {
                n++;
            }
        }
        return n;
    }

    /** 现在是不是夜班（day-start 之前、day-end 之后）：只有值班间开急诊。 */
    private boolean isNight(LocalDateTime now, BizSimProperties.Operation c) {
        LocalTime t = now.toLocalTime();
        LocalTime start = LocalTime.parse(c.getDayStart());
        LocalTime end = LocalTime.parse(c.getDayEnd());
        return t.isBefore(start) || !t.isBefore(end);
    }

    /** 夜班这一轮的截止时间：下一个 day-start（夜里排的台不能压到白班开台）。 */
    private LocalDateTime nextDayStart(LocalDateTime now, BizSimProperties.Operation c) {
        LocalDateTime end = now.toLocalDate().atTime(LocalTime.parse(c.getDayStart()));
        return end.isAfter(now) ? end : end.plusDays(1);
    }

    /** 间与人的占用表：一张台要同时占住手术间、主刀、助手、麻醉、巡回、洗手，任一冲突 HIS 都会拒。 */
    private static final class Occupancy {
        /**
         * 同一人相邻两台之间至少留的交接分钟：HIS 系统参数
         * {@code operation.person.handover.minutes}（2026-12-26 读为 45）。
         *
         * <p>以前只防「时段重叠」，仿真排的台前后只隔几分钟，HIS 按「接台至少 45 分钟下台更衣转运」
         * 一律拒——现在把这段间隔直接摊进占位区间，选择和判占用用的是同一口径。
         */
        private final int personGap;
        private final Map<String, List<LocalDateTime[]>> rooms = new HashMap<>();
        private final Map<Long, List<LocalDateTime[]>> people = new HashMap<>();

        Occupancy() {
            this(45);
        }

        Occupancy(int personGap) {
            this.personGap = Math.max(0, personGap);
        }

        void book(String room, LocalDateTime start, LocalDateTime end) {
            if (room == null || room.isBlank() || start == null || end == null) {
                return;
            }
            rooms.computeIfAbsent(room, k -> new ArrayList<>()).add(new LocalDateTime[]{start, end});
        }

        void book(long personId, LocalDateTime start, LocalDateTime end) {
            if (personId <= 0 || start == null || end == null) {
                return;
            }
            people.computeIfAbsent(personId, k -> new ArrayList<>())
                    .add(new LocalDateTime[]{start.minusMinutes(personGap), end.plusMinutes(personGap)});
        }

        /** 该间最早能开工的时刻（含清场间隔 gap 分钟）；从没排过就是 null，交给调用方当下班次。 */
        LocalDateTime roomFree(String room, int gap) {
            LocalDateTime free = null;
            for (LocalDateTime[] iv : rooms.getOrDefault(room, List.of())) {
                if (free == null || iv[1].isAfter(free)) {
                    free = iv[1];
                }
            }
            if (free == null) {
                return LocalDateTime.MIN;
            }
            return gap > 0 ? free.plusMinutes(gap) : free;
        }

        /** 该人从 start 起、连续 minutes 分钟能空出来的最早时刻。 */
        LocalDateTime nextFree(long personId, LocalDateTime start, int minutes) {
            List<LocalDateTime[]> list = people.getOrDefault(personId, List.of());
            if (list.isEmpty()) {
                return start;
            }
            LocalDateTime s = start;
            for (int guard = 0; guard <= list.size() + 1; guard++) {
                boolean moved = false;
                for (LocalDateTime[] iv : list) {
                    if (s.isBefore(iv[1]) && iv[0].isBefore(s.plusMinutes(minutes))) {
                        s = iv[1];
                        moved = true;
                        break;
                    }
                }
                if (!moved) {
                    break;
                }
            }
            return s;
        }

        boolean free(long personId, LocalDateTime start, int minutes) {
            LocalDateTime s = nextFree(personId, start, minutes);
            return s.isEqual(start);
        }
    }

    // ── 铺台：申请 → 排台 → 术前核对 ─────────────────────────

    /** 排台：每台都按候选岗位轮着试，哪个岗位过了就用它把三步走完。返回 false = 该患者已有在途台、本轮跳过。 */
    private boolean createCase(Case cand, int index, Slot slot, Template t, Occupancy occ) {
        boolean em = slot.emergency() || gateFallback;
        Exception last = tryCreate(cand, index, slot, t, em, occ);
        if (last != null && cfg().isEmergencyBypass() && !em && last.getMessage() != null
                && last.getMessage().startsWith("申请被拒")) {
            // 择期台被「申请人没有手术授权」挡下：HIS 对急诊允许放行留痕，退成急诊加台
            log.info("择期台改走急诊加台（申请人无手术授权，走越权留痕）：{}", last.getMessage());
            last = tryCreate(cand, index, slot, t, true, occ);
            if (last == null) {
                gateFallback = true;
                return true;
            }
        }
        if (last == SKIPPED) {
            return false;
        }
        if (last == null) {
            return true;
        }
        throw last instanceof RuntimeException re
                ? re : new IllegalStateException(last.getMessage(), last);
    }

    /** 依次试候选岗位；成功返回 null，全部失败返回最后一个错误。 */
    private Exception tryCreate(Case cand, int index, Slot slot, Template t, boolean emergency, Occupancy occ) {
        Exception last = null;
        for (String role : candidates()) {
            try {
                if (!applyAndSchedule(tokenOf(role), cand, index, slot, t, emergency, occ)) {
                    return SKIPPED;
                }
                activeApplicant = role;
                return null;
            } catch (Exception e) {
                last = e;
                // 被权限/授权闸门挡下的换下一个岗位；其余错误（如在院状态变了）没必要换人重试
                if (!looksLikeGate(e.getMessage())) {
                    throw new IllegalStateException(e.getMessage(), e);
                }
            }
        }
        return last == null ? new IllegalStateException("没有可用的申请人岗位") : last;
    }

    /** @return true = 这次真的排上了（新建或复用待排期的旧单）；false = 已有在途台，本轮不动它 */
    private boolean applyAndSchedule(String token, Case cand, int index, Slot slot,
                                     Template t, boolean emergency, Occupancy occ) {
        BizSimProperties.Operation c = cfg();
        JsonNode admission = cand.admission();
        BizSimProperties.Operation.Team team = cand.team();
        LocalDateTime start = slot.start();
        LocalDateTime end = slot.end();
        String room = slot.room();

        // ① 手术申请（申请人必须同时满足：有 ipd:surgery:add 权限、有手术技术授权、数据范围覆盖该患者科室）
        // 先看这个住院有没有同术式的在途单：HIS 侧"同住院+同术式只允许一条在途"，
        // 跨天遗留的待排期单不在今天的台次里，直接再申请会被拒（重复申请）。
        JsonNode existing = unfinishedSameApply(token, admission.path("admissionId").asLong(), t.name());
        long applyId;
        long applyDeptId;
        if (existing != null) {
            applyId = existing.path("id").asLong();
            applyDeptId = existing.path("applyDeptId").asLong(0);
            int status = existing.path("operationStatus").asInt(0);
            if (status >= 1) {
                // 已排期/已核对完成：旧台还挂着，不再重复开单，也不再动它（要改期先在 HIS 处理）
                log.info("已有在途台，跳过不再申请：applyId={} status={} {} {}", applyId, status,
                        admission.path("patientName").asText(""), t.name());
                return false;
            }
            log.info("复用未完成的旧申请：applyId={} {} {}", applyId, admission.path("patientName").asText(""), t.name());
        } else {
            ObjectNode apply = http.mapper().createObjectNode();
            apply.put("admissionId", admission.path("admissionId").asLong());
            apply.put("plannedOperationCode", t.code());
            apply.put("plannedOperationName", t.name());
            apply.put("operationLevel", t.level());
            apply.put("incisionLevel", t.incision());
            apply.put("anesthesiaType", t.anesthesia());
            apply.put("preopDiagnosis", textOr(admission.path("diagnosis").asText(""), "待查"));
            apply.put("operationReason", t.reason());
            apply.put("isEmergency", emergency ? 1 : 0);
            apply.put("isMain", 0);
            // 手术室代录：申请人落术者本人（术者有手术授权），操作人是谁由 HIS 在备注里留痕
            apply.put("applyDoctorId", team.getSurgeonId() == null ? c.getSurgeonId() : team.getSurgeonId());
            apply.put("applyDoctorName", team.getSurgeonName() == null ? "" : team.getSurgeonName());
            apply.put("remark", emergency ? "SIM 仿真：急诊加台" : "SIM 仿真：择期排台");
            CallResult saved = http.post("/patient/inpatient/operationApply/save", token, apply.toString());
            if (saved.bizCode() != 200) {
                throw new IllegalStateException("申请被拒：" + saved.message());
            }

            // save 只回单号，排台要的是申请ID：按住院把刚建的这一条捞回来
            applyId = latestPendingApplyId(token, admission.path("admissionId").asLong(), t.name());
            if (applyId <= 0) {
                throw new IllegalStateException("申请已被受理但回读不到申请单");
            }
            JsonNode fresh = unfinishedSameApply(token, admission.path("admissionId").asLong(), t.name());
            applyDeptId = fresh == null ? 0 : fresh.path("applyDeptId").asLong(0);
        }

        // ⑥ 排台前先按 HIS 的候选口径换人：配置里写死的主刀常常不够级（三级医生做四级台），
        //    麻醉池里也有二级的；先照「够格的名单」挑人，比排上去被 HIS 拒掉再退避干净得多。
        String dispatch = dispatchToken(token);
        long surgeonId = team.getSurgeonId() == null ? c.getSurgeonId() : team.getSurgeonId();
        String surgeonName = team.getSurgeonName() == null ? "" : team.getSurgeonName();
        List<Long> anesTry = List.of(slot.anesthetistId());
        Staff staff = staffOf(applyId, dispatch, t.level());
        if (staff != null) {
            if (!staff.staffable()) {
                // 这个科一个够级的主刀都没有：撤掉刚建的单，别让它在待排里挂着
                abandonApply(token, applyId, "本院" + team.getDeptName() + "无「" + t.level() + "级」手术授权医师，无法排台");
                blockedOps.add(team.getDeptId() + "|" + t.name());
                throw new IllegalStateException("无够格主刀：拟施手术「" + t.name() + "」要求 " + t.level()
                        + " 级授权，" + team.getDeptName() + " 无够格术者（已撤单并停用该术式）");
            }
            if (staff.surgeonId() != surgeonId) {
                log.info("术者换人：「{}」{} → {}（够 {} 级），术式「{}」", team.getDeptName(), surgeonName,
                        staff.surgeonName(), t.level(), t.name());
                surgeonName = staff.surgeonName();
            }
            surgeonId = staff.surgeonId();
            List<Long> ordered = new ArrayList<>();
            if (staff.anesthetistIds().contains(slot.anesthetistId())) {
                ordered.add(slot.anesthetistId()); // 计划的这位够级就照计划来，占用表才对得上
            }
            for (long id : staff.anesthetistIds()) {
                if (!ordered.contains(id)) {
                    ordered.add(id);
                }
            }
            if (!ordered.isEmpty()) {
                anesTry = new ArrayList<>(ordered.subList(0, Math.min(3, ordered.size())));
            }
        }
        lastSurgeon = surgeonId;
        lastAnesthetist = slot.anesthetistId();

        // ①′ 巡回 / 洗手护士：HIS 排台入参自 2026-12-26 起这两位必填（手术安全核查 + 器械清点）。
        //     缺这两位时排台会被 @NotNull 直接拒，手术室巡检每轮都白跑一次冷却，公告屏一天空着。
        long[] nurses = pickNurses(slot, staff, occ);
        if (nurses == null) {
            throw new IllegalStateException("排台被拒：本时段找不到两位空闲的巡回/洗手护士（护士池 "
                    + (nursePool.isEmpty() ? cfg().countNurseList().size() : nursePool.size()) + " 位都占着）");
        }
        lastCirculatingNurse = nurses[0];
        lastScrubNurse = nurses[1];

        // ①″ 助手：HIS 按「目录覆盖 → 级别默认」卡人数（一级0/二级1/三四级2），凑不齐就别派一半，
        //     人数不够排台接口同样拒单，公告屏上就是这台永远排不上。
        int requiredAssistants = requiredAssistantCount(staff, t.level());
        long[] assistants = pickAssistants(slot, staff, occ, surgeonId, requiredAssistants);
        if (assistants == null) {
            throw new IllegalStateException("排台被拒：本时段空闲助手不足（" + t.level()
                    + " 级术式至少需要 " + requiredAssistants + " 名本科室有手术授权的医师配合）");
        }
        lastAssistants = assistants;

        // ② 排台：ipd:surgery:schedule 只授 10055 手术室调度（与开单的麻醉/术者不是同一个岗位）
        //    被「同一人不能同时分身」挡下时换下一位够级麻醉，而不是把整台放弃
        CallResult scheduled = null;
        String lastScheduleMsg = "";
        for (long anesth : anesTry) {
            ObjectNode schedule = http.mapper().createObjectNode();
            schedule.put("applyId", applyId);
            schedule.put("operationRoom", room);
            schedule.put("plannedStartTime", start.format(DATETIME));
            schedule.put("plannedEndTime", end.format(DATETIME));
            schedule.put("surgeonId", surgeonId);
            schedule.put("anesthetistId", anesth);
            schedule.put("circulatingNurseId", nurses[0]);
            schedule.put("scrubNurseId", nurses[1]);
            if (assistants.length > 0) {
                var ids = schedule.putArray("assistantIds");
                for (long id : assistants) {
                    ids.add(id);
                }
            }
            schedule.put("scheduleRemark", "SIM 仿真排台");
            scheduled = http.post("/patient/inpatient/operationApply/schedule", dispatch, schedule.toString());
            if (scheduled.bizCode() == 200) {
                lastAnesthetist = anesth;
                break;
            }
            lastScheduleMsg = String.valueOf(scheduled.message());
            if (!lastScheduleMsg.contains("分身") && !lastScheduleMsg.contains("冲突")) {
                break; // 与人力冲突无关的拒绝（权限/授权/状态），换麻醉也过不了
            }
            log.info("麻醉医师分身被拦，换下一位够级麻醉续排：{}", lastScheduleMsg);
        }
        if (scheduled == null || scheduled.bizCode() != 200) {
            throw new IllegalStateException("排台被拒：" + lastScheduleMsg);
        }

        // ③ 审批：排台只是占位（OCCUPIED），审批通过才能定版
        approveApply(applyId, applyDeptId, t.level());

        // ④ 排台定版：未定版的占位单不能做术前核对（HIS 定版才允许核对；定版同样只授手术室调度）
        confirmSchedule(dispatchToken(token), applyId);

        // ⑤ 术前核对（四项必核项）
        preopCheck(token, applyId);
        log.info("已排台 applyId={} {} {}~{} {} {} 主刀={}", applyId, admission.path("patientName").asText(""),
                start.format(HHMM), end.format(HHMM), room, t.name(), surgeonName);
        return true;
    }

    /**
     * 挑本台助手。
     *
     * <p>HIS 的口径：二级及以上术式排台时必须带至少 1 名助手（2026-12-25 起，{@code isAssistantRequired}），
     * 助手要在「申请科室医师 + 有手术技术授权」的候选里，且与主刀、麻醉、护士一样受
     * 「同一人同一时段不能分身两台 + 45 分钟交换间隔」约束。要求 0 名时返回空数组（允许单人主刀）。
     *
     * <p>候选里按当日助台数从少到多挑，同科室医师才轮得开，不会一位住院总从早站到晚。
     * 空闲人数达不到要求时返回 null：只派一半会被 HIS 按人数闸口拒单，不如留给下一轮节拍重试。
     *
     * @return 空数组 = 本台不配助手；null = 需要 N 名但本时段凑不齐
     */
    private long[] pickAssistants(Slot slot, Staff staff, Occupancy occ, long surgeonId, int required) {
        if (required <= 0) {
            return new long[0];
        }
        List<Long> pool = staff == null || staff.assistantIds() == null ? List.of() : staff.assistantIds();
        if (pool.isEmpty()) {
            return null;
        }
        int minutes = (int) Math.max(15, Duration.between(slot.start(), slot.end()).toMinutes());
        List<Long> free = new ArrayList<>();
        for (long id : pool) {
            if (id == surgeonId || id <= 0) {
                continue;
            }
            if (occ.free(id, slot.start(), minutes)) {
                free.add(id);
            }
        }
        if (free.size() < required) {
            return null;
        }
        free.sort(Comparator.comparingLong(id -> assistantLoad.getOrDefault(id, 0)));
        long[] out = new long[required];
        for (int i = 0; i < required; i++) {
            out[i] = free.get(i);
        }
        return out;
    }

    /**
     * 级别默认助手下限：一级 0、二级 1、三/四级 2。HIS 候选接口带目录覆盖值时以 Staff 里的为准。
     */
    private static int defaultAssistantCount(int level) {
        return switch (level) {
            case 2 -> 1;
            case 3, 4 -> 2;
            default -> 0;
        };
    }

    private static int requiredAssistantCount(Staff staff, int level) {
        return staff != null ? staff.requiredAssistants() : defaultAssistantCount(level);
    }

    /**
     * 挑本台的巡回护士（[0]）与洗手（器械）护士（[1]）。
     *
     * <p>候选来自 HIS 排台候选名单里的手术室护士岗（10042），取不到退回 {@code count-nurses} 配置。
     * 两位必须是不同的人，且在这个时段都空闲——HIS 按「同一人同一时段不能分身两台」拦，
     * 同间还有交接分钟，仿真先把占有表算过，才不会一台一台被拒在冷却里。
     *
     * <p>在空闲的人里按当日已排台数从少到多挑：19 个间摊到全科六十多位护士身上，
     * 而不是每天都是同两个人从早连到晚。
     */
    private long[] pickNurses(Slot slot, Staff staff, Occupancy occ) {
        List<Long> pool = staff != null && staff.nurseIds() != null && staff.nurseIds().size() >= 2
                ? staff.nurseIds() : nursePool;
        if (pool.size() < 2) {
            pool = cfg().countNurseList();
        }
        if (pool.size() < 2) {
            return null;
        }
        int minutes = (int) Math.max(15, Duration.between(slot.start(), slot.end()).toMinutes());
        List<Long> free = new ArrayList<>();
        for (long id : pool) {
            if (occ.free(id, slot.start(), minutes)) {
                free.add(id);
            }
        }
        if (free.size() < 2) {
            return null;
        }
        free.sort(Comparator.comparingLong(id -> nurseLoad.getOrDefault(id, 0)));
        return new long[]{free.get(0), free.get(1)};
    }

    /**
     * HIS 口径的排台人员候选：{@code GET /operationApply/scheduleCandidates}。
     *
     * <p>为什么不自己按授权表挑：术者要「本科室 + 手术授权够级」、麻醉要「麻醉岗 + 麻醉授权够级」，
     * 这套收口在 HIS 排台界面里本来就有一份（{@code loadScheduleCandidates}）。仿真再抄一遍必然漂移，
     * 问 HIS 要名单才是单一口径。接口拿不到（旧版本/无权限）时返回 null，退回配置里的术者与麻醉池。
     */
    private Staff staffOf(long applyId, String token, int level) {
        CallResult r = http.get("/patient/inpatient/operationApply/scheduleCandidates?applyId=" + applyId, token);
        if (r.bizCode() != 200 || !r.data().isObject()) {
            return null;
        }
        JsonNode d = r.data();
        long surgeonId = 0;
        String surgeonName = "";
        for (JsonNode n : d.path("surgeons")) {
            long id = n.path("id").asLong(0);
            if (id > 0) {
                surgeonId = id;
                surgeonName = n.path("empName").asText("");
                break;
            }
        }
        List<Long> anes = new ArrayList<>();
        for (JsonNode n : d.path("anesthetists")) {
            long id = n.path("id").asLong(0);
            if (id > 0 && !anes.contains(id)) {
                anes.add(id);
            }
        }
        if (!anes.isEmpty()) {
            Set<Long> known = anesByLevel.getOrDefault(level, Set.of());
            if (known.size() != anes.size() || !known.containsAll(anes)) {
                anesByLevel.put(level, new LinkedHashSet<>(anes));
                log.info("学到 {} 级术式可上的麻醉医师 {} 位（来自 HIS 候选名单）", level, anes.size());
            }
        }
        List<Long> nurses = nurseIdsOf(d.path("nurses"));
        if (nurses.size() >= 2 && !nurses.equals(nursePool)) {
            nursePool = List.copyOf(nurses);
            log.info("学到手术室护士 {} 位（来自 HIS 排台候选，巡回/洗手从这里挑）", nurses.size());
        }
        // 助手候选：HIS 给的是「申请科室医师 + 手术技术授权」，主刀本人不再算助手
        List<Long> assistants = new ArrayList<>();
        for (JsonNode n : d.path("assistants")) {
            long id = n.path("id").asLong(0);
            if (id > 0 && id != surgeonId && !assistants.contains(id)) {
                assistants.add(id);
            }
        }
        // 最低助手人数：HIS 按「术式目录覆盖 → 级别默认」算好随候选返回；旧实例没这个字段时本地兜底
        JsonNode minNode = d.path("minAssistantCount");
        int requiredAssistants = minNode.isInt() && minNode.asInt() >= 0
                ? minNode.asInt() : defaultAssistantCount(level);
        return new Staff(surgeonId, surgeonName, anes, nurses, assistants, requiredAssistants);
    }

    /**
     * 手术室护士候选：HIS 给的是「手术室护士岗（10042）」在职名单，排台时巡回、洗手各要一位。
     *
     * <p>优先取挂手术部的人；手术部为空（演示库只给了一两位）才退回全池，不能因为科室名
     * 写法不同就把整台排不出去。顺序打散由调用方按占用与当日台数再挑，不看这里的先后。
     */
    private static List<Long> nurseIdsOf(JsonNode nurses) {
        List<Long> theatre = new ArrayList<>();
        List<Long> all = new ArrayList<>();
        for (JsonNode n : nurses) {
            long id = n.path("id").asLong(0);
            if (id <= 0 || all.contains(id)) {
                continue;
            }
            all.add(id);
            String dept = n.path("deptName").asText("");
            if (dept.contains("手术")) {
                theatre.add(id);
            }
        }
        return theatre.size() >= 2 ? theatre : all;
    }

    /**
     * 撤掉一张本院做不了的单：留在待排里只会每天被 HIS 拒一次，还把手术排班台堆成垃圾场。
     *
     * <p>取消权限（ipd:surgery:delete）在麻醉医师/医生岗上，申请人自己就能撤，不用另找账号。
     */
    private void abandonApply(String token, long applyId, String reason) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("applyId", applyId);
        body.put("cancelReason", "SIM 仿真：" + reason);
        CallResult r = http.post("/patient/inpatient/operationApply/cancel", token, body.toString());
        if (r.bizCode() == 200) {
            log.info("撤单 applyId={}：{}", applyId, reason);
        } else {
            log.warn("撤单失败 applyId={}：{}", applyId, r.message());
        }
    }

    /**
     * 审批两级走完：一级闸是**本科室**科主任核准（一~三级到此即终审），二级闸只有四级手术才送医务科复核。
     *
     * <p>HIS 的闸门口径（{@code OperationApplyServiceImpl#approve}）：科室级签字只认申请科室科主任，
     * 跨科直接 403；医务科对一~三级单一律拒「科主任核准即终审」。原来一~三级也拿医务科账号去签，
     * 每台都被拒在审批这步、定版与术前核对全走不下去，屏上就是「到点了还挂在待开始」。
     */
    private void approveApply(long applyId, long applyDeptId, int level) {
        if (applyDeptId <= 0) {
            throw new IllegalStateException("审批被拒：读不到申请科室，定不了科室级审批人");
        }
        RoleSession chief = pool().chiefFor(applyDeptId);
        if (chief == null) {
            throw new IllegalStateException("审批被拒：科室 " + applyDeptId + " 的在岗科主任（10037）取不到");
        }
        approveOnce(chief.token(), applyId, 1, "SIM 仿真：科主任核准");
        if (level >= 4) {
            // 四级手术先科室评估、再医务管理部门复核，顺序不能倒
            approveOnce(tokenOf("approver"), applyId, 2, "SIM 仿真：医务科复核通过");
        }
    }

    private void approveOnce(String token, long applyId, int approvalLevel, String opinion) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("applyId", applyId);
        body.put("approvalLevel", approvalLevel);
        body.put("approveResult", 1);
        body.put("opinion", opinion);
        CallResult r = http.post("/patient/inpatient/operationApply/approve", token, body.toString());
        if (r.bizCode() != 200 && !String.valueOf(r.message()).contains("已通过")) {
            throw new IllegalStateException("审批被拒：" + r.message());
        }
    }

    /** 排台定版：把占位转成对外承诺（发通知单、备台的前置）。 */
    private void confirmSchedule(String token, long applyId) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("applyId", applyId);
        CallResult r = http.post("/patient/inpatient/operationApply/confirmSchedule", token, body.toString());
        if (r.bizCode() != 200 && !String.valueOf(r.message()).contains("已定版")) {
            throw new IllegalStateException("排台定版被拒：" + r.message());
        }
    }

    /** 术前核对（四项必核项）。 */
    private void preopCheck(String token, long applyId) {
        ObjectNode check = http.mapper().createObjectNode();
        check.put("applyId", applyId);
        check.put("checkItems", "1,2,3,4");
        check.put("preopNote", "SIM 仿真：核对完成");
        CallResult checked = http.post("/patient/inpatient/operationApply/preopCheck", token, check.toString());
        if (checked.bizCode() != 200) {
            throw new IllegalStateException("术前核对被拒：" + checked.message());
        }
    }

    /**
     * 「已排期」但还停在占位/待审批的台：先补审批 → 定版 → 术前核对，补完返回 true 接着按计划时段推进。
     * 隔天还没定版的单前一天就已经被 HIS 释放回待排期，所以这里只处理当天排上台的占位单。
     */
    private boolean promoteScheduled(String token, long applyId, JsonNode row) {
        try {
            int approval = row.path("approvalStatus").asInt(0);
            int level = row.path("operationLevel").asInt(1);
            if (approval == 3) {
                return false; // 已驳回：得申请人改单重提，仿真不代做
            }
            if (approval == 0) {
                approveApply(applyId, row.path("applyDeptId").asLong(0), level);
            } else if (approval == 1 && level >= 4) {
                // 科主任已核准、四级还差医务科复核：补上二级闸，否则永远定不了版
                approveApply(applyId, row.path("applyDeptId").asLong(0), level);
            }
            if (row.path("scheduleStage").asInt(0) == 1) {
                confirmSchedule(dispatchToken(token), applyId);
            }
            preopCheck(token, applyId);
            log.info("补审批/定版并完成术前核对 applyId={} {} {}", applyId,
                    row.path("patientName").asText(""), row.path("plannedOperationName").asText(""));
            return true;
        } catch (Exception e) {
            failed.increment();
            failUntil.put(applyId, System.currentTimeMillis() + 5 * 60_000L);
            lastError = e.getMessage();
            log.warn("已排期台次补推进失败 applyId={}：{}", applyId, e.getMessage());
            return false;
        }
    }

    /**
     * 该住院是否已有同术式的在途申请（待排期/已排期/术前核对完成）。
     *
     * <p>HIS 的防重口径是"同一住院 + 同一拟施术式只能有一条在途"，而本服务的台次视图只按
     * plannedDate 取当天，跨天的待排期单看不见 —— 不看这一眼就会再开一张，被 HIS 拒成"重复申请"。
     */
    private JsonNode unfinishedSameApply(String token, long admissionId, String operationName) {
        CallResult r = http.get("/patient/inpatient/operationApply/listByAdmission?admissionId=" + admissionId, token);
        if (r.bizCode() != 200 || !r.data().isArray()) {
            return null;
        }
        for (JsonNode n : r.data()) {
            int status = n.path("operationStatus").asInt(-1);
            if (status != 0 && status != 1 && status != 2) {
                continue;
            }
            if (!operationName.equals(n.path("plannedOperationName").asText(""))) {
                continue;
            }
            return n;
        }
        return null;
    }

    private long latestPendingApplyId(String token, long admissionId, String operationName) {
        CallResult r = http.get("/patient/inpatient/operationApply/listByAdmission?admissionId=" + admissionId, token);
        if (r.bizCode() != 200 || !r.data().isArray()) {
            return 0;
        }
        long id = 0;
        for (JsonNode n : r.data()) {
            // 只认刚建的那条：同名、待排期（0）
            if (n.path("operationStatus").asInt(-1) != 0) {
                continue;
            }
            if (!operationName.equals(n.path("plannedOperationName").asText(""))) {
                continue;
            }
            id = Math.max(id, n.path("id").asLong());
        }
        return id;
    }

    // ── 推进：开台 → 完成 ───────────────────────────────────

    private Map<String, Object> tick() {
        String token = sessionToken();
        LocalDateTime now = LocalDateTime.now().withNano(0);
        List<JsonNode> rows = todayRows(token);
        int startedNow = 0;
        int finishedNow = 0;
        int anesthesiaFilled = 0;
        List<String> notes = new ArrayList<>();
        for (JsonNode r : rows) {
            long applyId = r.path("id").asLong();
            // 患者已出院/已结算的台：HIS 侧再也收不了口，别每 5 分钟撞一次
            if (closedCases.contains(applyId)) {
                continue;
            }
            int status = r.path("operationStatus").asInt(-1);
            if (status == 3) {
                // 今天已经收的台次：补术前访视与麻醉记录，麻醉工作站才有当天真实流水。
                // 一轮最多补 20 台，免得启动瞬间几十台一起打 HIS。
                if (!anesthesiaFiled.contains(applyId) && anesthesiaFilled < 20) {
                    anesthesiaFilled++;
                    LocalDateTime started = parse(r.path("operationStartTime").asText(""));
                    ensureAnesthesiaDocs(token, applyId, r, started);
                }
                continue;
            }
            if (status == 1) {
                // 已排期但还停在占位/待审批（审批、定版没走完）：补审批→定版→核对，当轮接着按计划时段推进
                if (cooling(applyId)) {
                    continue;
                }
                if (!promoteScheduled(token, applyId, r)) {
                    continue;
                }
                status = 2;
            }
            if (status != 2) {
                // 僵尸单：状态还是「待排期」，但已经带着手术间和计划时段、时段整段过去了。
                // 这是排台写了一半（占位没落库/状态没推进）留下的，不撤就会永远挂在屏上显示「待排·超时」。
                if (status == 0 && !cooling(applyId)) {
                    LocalDateTime zombieEnd = parse(r.path("plannedEndTime").asText(""));
                    if (zombieEnd != null && now.isAfter(zombieEnd.plusMinutes(30))) {
                        abandonApply(token, applyId, "排台未落库、计划时段已过，自动作废（重新申请后重排）");
                        closedCases.add(applyId);
                    }
                }
                continue;                // 其余待排期/已取消/已完成都不碰
            }
            if (cooling(applyId)) {
                continue;
            }
            LocalDateTime plannedStart = parse(r.path("plannedStartTime").asText(""));
            LocalDateTime plannedEnd = parse(r.path("plannedEndTime").asText(""));
            boolean hasStart = !r.path("operationStartTime").isNull() && !r.path("operationStartTime").asText("").isBlank();
            boolean hasEnd = !r.path("operationEndTime").isNull() && !r.path("operationEndTime").asText("").isBlank();

            // 患者已经不在院（出院/结算）的台：开台这一步就不该发生，已经开上的收台必被 HIS 拒。
            // 这类台不是等一等就好的，记一次原因并闭单，别每 10 秒撞一次、也别静默成「术中·超时」。
            int admitStatus = r.path("admitStatus").asInt(1);
            if (admitStatus != 1) {
                if (closedCases.add(applyId)) {
                    failed.increment();
                    String msg = "患者已离院（出院/结算），台次无法推进，需人工撤销";
                    lastError = msg;
                    notes.add("applyId=" + applyId + " " + r.path("patientName").asText("")
                            + "（" + r.path("operationRoom").asText("") + "）：" + msg);
                    log.warn("台次放弃推进 applyId={} {} {}：{}", applyId, r.path("patientName").asText(""),
                            r.path("operationRoom").asText(""), msg);
                }
                continue;
            }

            try {
                if (!hasStart && plannedStart != null && !now.isBefore(plannedStart)) {
                    if (startCase(token, applyId, plannedStart, r)) startedNow++;
                    // 补录的台（计划时段已经整段过去）当轮直接收台，别让「进行中」挂一整天
                    if (plannedEnd != null && !now.isBefore(plannedEnd)
                            && finishCase(token, applyId, plannedStart, plannedEnd, r)) {
                        finishedNow++;
                    }
                    continue;
                }
                if (hasStart && !hasEnd) {
                    // 台上还没收的台次：补一次术前清点（覆盖重启、手工开台这类没走 startCase 的情况）
                    if (r.path("operationLevel").asInt(1) >= 2 && !preopCounted.contains(applyId)) {
                        try {
                            ensureCountPhase(token, applyId, r, 1, 1);
                            preopCounted.add(applyId);
                        } catch (Exception e) {
                            // 清点单已经在术前签过、或三阶段顺序已过，都别再每 10 秒撞一次
                            preopCounted.add(applyId);
                            log.warn("术前清点补签未成 applyId={}：{}", applyId, e.getMessage());
                        }
                    }
                    if (plannedEnd != null && !now.isBefore(plannedEnd)) {
                        LocalDateTime start = parse(r.path("operationStartTime").asText(""));
                        LocalDateTime end = plannedEnd;
                        if (now.isAfter(plannedEnd.plusMinutes(OVERTIME_FORCE_MINUTES))) {
                            // 超时台按实际时间收台：屏上挂的「术中·超时」就是这台真的做长了，
                            // 结束时间不能又写回计划点，否则 HIS 里看不出超时。
                            if (now.isAfter(plannedEnd.plusMinutes(OVERTIME_STALL_MINUTES))) {
                                // 超到这个程度不是「做长了」，是仿真自己停摆（巡检/清点/权限把收台挡住了），
                                // 再把 now 写进去就是一台 4~11 小时的手术，病案和麻醉时长全跟着失真。
                                // 这种台按计划结束时间补录，日志留证，别污染 HIS 的手术时长。
                                log.warn("台次超时 {} 分钟（≥{} 分钟，判为仿真停摆），按计划结束时间补录 applyId={}",
                                        java.time.Duration.between(plannedEnd, now).toMinutes(), OVERTIME_STALL_MINUTES, applyId);
                            } else {
                                end = now;
                                log.info("台次超时 {} 分钟，按实际时间收台 applyId={}",
                                        java.time.Duration.between(plannedEnd, now).toMinutes(), applyId);
                            }
                        }
                        if (finishCase(token, applyId, start == null ? plannedStart : start, end, r)) finishedNow++;
                    }
                }
            } catch (Exception e) {
                if (stale(e.getMessage())) {
                    closedCases.add(applyId);
                    if (offWard(e.getMessage())) {
                        // 患者已经出院/结算：刷新修不好，必须人工撤销，记成失败而不是一句 info 了事
                        failed.increment();
                        lastError = e.getMessage();
                        notes.add("applyId=" + applyId + "：" + e.getMessage() + "（台次需人工撤销）");
                        log.warn("台次无法收口 applyId={}：{}", applyId, e.getMessage());
                    } else {
                        log.info("台次不再推进 applyId={}：{}", applyId, e.getMessage());
                    }
                    continue;
                }
                failed.increment();
                failUntil.put(applyId, System.currentTimeMillis() + 5 * 60_000L);
                lastError = e.getMessage();
                notes.add("applyId=" + applyId + "：" + e.getMessage());
                log.warn("台次推进失败 applyId={}：{}", applyId, e.getMessage());
            }
        }
        started.add(startedNow);
        finished.add(finishedNow);
        // 昨天及更早还挂着的台顺手收口，别让「术中·超时」跨天挂在屏上
        sweepOverdue(token, notes);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", rows.size());
        m.put("started", startedNow);
        m.put("finished", finishedNow);
        m.put("notes", notes);
        if (startedNow + finishedNow > 0) {
            log.info("手术室巡检：新开台 {}、新完成 {}（今天共 {} 台）", startedNow, finishedNow, rows.size());
        }
        return m;
    }

    /**
     * 逾期台次巡检：昨天及更早的计划时段还挂着「已排期/术前核对完成」的台，按补录口径收口。
     *
     * <p>节拍只推进「今天」的排台，昨天挂着没收的台（仿真重启、患者出院、收台被拒）会永远停在
     * 「术中」，公告屏上就是一台永不下线的超时手术。这里 10 分钟扫一次，一轮最多收 3 台。
     */
    private void sweepOverdue(String token, List<String> notes) {
        long ms = System.currentTimeMillis();
        if (ms - overdueSweepAt < 10 * 60_000L) {
            return;
        }
        overdueSweepAt = ms;
        String yesterday = LocalDate.now().minusDays(1).format(DATE);
        CallResult r = http.get("/patient/inpatient/operationApply/listPage?unfinishedOnly=1&plannedDateTo="
                + yesterday + "&pageNum=1&pageSize=50", token);
        if (r.bizCode() != 200) {
            notes.add("逾期台次巡检取数失败：" + r.message());
            return;
        }
        int done = 0;
        for (JsonNode row : records(r.data())) {
            if (done >= 3) {
                break;
            }
            long applyId = row.path("id").asLong();
            if (closedCases.contains(applyId) || cooling(applyId)) {
                continue;
            }
            if (row.path("admitStatus").asInt(1) != 1) {
                closedCases.add(applyId);
                notes.add("applyId=" + applyId + " " + row.path("patientName").asText("")
                        + "：患者已离院，逾期台次无法收口，需人工撤销");
                log.warn("逾期台次患者已离院 applyId={} {}：需人工撤销", applyId, row.path("patientName").asText(""));
                continue;
            }
            LocalDateTime ps = parse(row.path("plannedStartTime").asText(""));
            if (ps == null) {
                continue;
            }
            LocalDateTime end = parse(row.path("plannedEndTime").asText(""));
            if (end == null) {
                end = ps.plusMinutes(60);
            }
            try {
                // 已排期还停在占位/待审批的，先把审批→定版→核对补齐，否则开台会被「未核对」拒
                if (row.path("operationStatus").asInt(-1) == 1 && !promoteScheduled(token, applyId, row)) {
                    continue;
                }
                if (row.path("operationStartTime").asText("").isBlank()) {
                    startCase(token, applyId, ps, row);
                }
                if (finishCase(token, applyId, ps, end, row)) {
                    done++;
                }
            } catch (Exception e) {
                if (stale(e.getMessage())) {
                    closedCases.add(applyId);
                    notes.add("applyId=" + applyId + " 逾期台次收不了口：" + e.getMessage());
                    log.warn("逾期台次无法收口 applyId={}：{}", applyId, e.getMessage());
                } else {
                    failed.increment();
                    failUntil.put(applyId, System.currentTimeMillis() + 5 * 60_000L);
                    lastError = e.getMessage();
                    log.warn("逾期台次推进失败 applyId={}：{}", applyId, e.getMessage());
                }
            }
        }
        if (done > 0) {
            notes.add("逾期台次收口 " + done + " 台");
            log.info("逾期台次收口 {} 台", done);
        }
    }

    private boolean startCase(String token, long applyId, LocalDateTime start, JsonNode row) {        ObjectNode body = http.mapper().createObjectNode();
        body.put("applyId", applyId);
        body.put("operationStartTime", start.format(DATETIME));
        body.put("remark", "SIM 仿真：开台");
        CallResult r = http.post("/patient/inpatient/operationApply/start", token, body.toString());
        if (r.bizCode() != 200) {
            throw new IllegalStateException("开台被拒：" + r.message());
        }
        log.info("开台 {} {} 开始时间 {}", row.path("patientName").asText(""), row.path("operationRoom").asText(""),
                start.format(HHMM));
        // 术前器械清点是切皮前的事：开台就建单签第一轮，清点页在台上就能看到单号与进度
        if (row.path("operationLevel").asInt(1) >= 2) {
            try {
                ensureCountPhase(token, applyId, row, 1, 1);
                preopCounted.add(applyId);
            } catch (Exception e) {
                log.warn("术前清点未签成 applyId={}：{}", applyId, e.getMessage());
            }
        }
        // 访视在入室前就该签完，麻醉记录留到收台时补
        try {
            ensureAnesthesiaVisit(token, applyId, row);
        } catch (Exception e) {
            log.warn("麻醉术前访视未成 applyId={}：{}", applyId, e.getMessage());
        }
        return true;
    }

    private boolean finishCase(String token, long applyId, LocalDateTime start, LocalDateTime end, JsonNode row) {
        // 二级及以上：HIS 收台闸门要求先建器械清点单并走完三轮，仿真把这张单子按流程签完再收台。
        // 从第 1 轮起签而不是 2~3：补录的台（重启后才发现已经过去）术前那轮可能从没签过，
        // 直接从第 2 轮会被「必须按顺序」拒；ensureCountPhase 自己会跳过已签的轮次。
        if (row.path("operationLevel").asInt(1) >= 2) {
            ensureCountDone(token, applyId, row);
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("applyId", applyId);
        body.put("actualOperationName", row.path("plannedOperationName").asText(""));
        if (!row.path("plannedOperationCode").isNull() && !row.path("plannedOperationCode").asText("").isBlank()) {
            body.put("actualOperationCode", row.path("plannedOperationCode").asText(""));
        }
        body.put("operationStartTime", start.format(DATETIME));
        body.put("operationEndTime", end.format(DATETIME));
        body.put("bloodLoss", 10);
        body.put("intraopFindings", "术中探查所见与术前诊断相符，未见活动性出血及邻近结构损伤。");
        body.put("intraopProcedure", "常规消毒铺巾，局部麻醉满意后按计划完成操作，术中生命体征平稳，术毕留置引流/包扎妥善。");
        body.put("postopNote", "安返病房，监测生命体征与术区情况，继续原发病治疗，次日复查换药。");
        body.put("specimenSent", "无");
        body.put("remark", "SIM 仿真：收台");
        CallResult r = http.post("/patient/inpatient/operationApply/finish", token, body.toString());
        if (r.bizCode() != 200) {
            throw new IllegalStateException("收台被拒：" + r.message());
        }
        log.info("收台 {} {} {}~{}", row.path("patientName").asText(""), row.path("operationRoom").asText(""),
                start.format(HHMM), end.format(HHMM));
        ensureAnesthesiaDocs(token, applyId, row, start);
        return true;
    }

    // ── 器械清点（二三级台次） ─────────────────────────────

    /**
     * 二三级台次的器械清点：没有清点单就按标配器械包建档，再把术前、关体前、关体后三轮签齐。
     *
     * <p>三阶段数量给的是同一个数——仿真要的是「流程走完」，不是编一出异物遗留。
     * 已经签过的阶段会跳过：HIS 对重复登记是拒的，巡检重试时不能把整台卡死在这里。
     */
    private void ensureCountDone(String token, long applyId, JsonNode row) {
        ensureCountPhase(token, applyId, row, 1, 3);
    }

    /**
     * 把某一台次的清点单签出指定轮次区间（没有单子先建档）。
     *
     * <p>分两段调用才符合台上的真实节奏：开台前签「术前」，收台时签「关体前 / 关体后」。
     * 一次性把三轮签完只适合补录，正常台次会让清点单在手术进行中还显示成"待建单"。
     */
    private void ensureCountPhase(String token, long applyId, JsonNode row, int fromPhase, int toPhase) {
        // 器械清点三接口的权限点在手术室护士岗（10042）：用申请人的会话去查清点单，
        // HIS 一律回 403「没有权限访问」，台次就卡在术前核对里等成超时（2026-12-21 卡了 27 台）
        String countToken = countToken(token);
        JsonNode sheet = countSheet(countToken, applyId);
        List<Long> nurses = cfg().countNurseList();
        if (sheet == null) {
            if (nurses.size() < 2) {
                throw new IllegalStateException("未配置器械清点护士（cs-sim.operation.count-nurses）");
            }
            ObjectNode body = http.mapper().createObjectNode();
            body.put("applyId", applyId);
            body.put("instrumentNurseId", nurses.get(0));
            body.put("circulateNurseId", nurses.get(1));
            var items = body.putArray("items");
            items.add(countItem(1, "止血钳", "弯 16cm", 12));
            items.add(countItem(2, "纱布块", "10cm×10cm", 20));
            items.add(countItem(3, "圆针", "7×17", 6));
            body.put("remark", "SIM 仿真：按台次标配器械包建档");
            CallResult created = http.post("/patient/inpatient/operationCount/create", countToken, body.toString());
            if (created.bizCode() != 200) {
                throw new IllegalStateException("器械清点建档被拒：" + created.message());
            }
            sheet = countSheet(countToken, applyId);
            if (sheet == null) {
                throw new IllegalStateException("清点单已建立但回读不到");
            }
        }
        JsonNode items = sheet.path("items");
        if (!items.isArray() || items.isEmpty()) {
            throw new IllegalStateException("清点单没有明细项，无法登记三轮");
        }
        // 后端状态机要求逐轮递增：待签轮次必须 = 当前已完成轮次 + 1。
        // 先按单据当前 phase 跳过已签齐的轮次，避免兜底补签回头重签术前轮被三阶段校验拒。
        int currentPhase = sheet.path("phase").asInt(0);
        int start = Math.max(fromPhase, currentPhase + 1);
        if (start > toPhase) {
            log.info("器械清点 applyId={} 清点单={} 已推进到第 {} 轮，无需补签", applyId,
                    sheet.path("countNo").asText(""), currentPhase);
            return;
        }
        long countId = sheet.path("id").asLong();
        long nurseId = nurses.isEmpty() ? 0L : nurses.get(0);
        for (int phase = start; phase <= toPhase; phase++) {
            ObjectNode body = http.mapper().createObjectNode();
            body.put("countId", countId);
            body.put("phase", phase);
            body.put("nurseId", nurseId);
            var quantities = body.putArray("quantities");
            for (JsonNode it : items) {
                ObjectNode q = quantities.addObject();
                q.put("itemId", it.path("id").asLong());
                q.put("qty", it.path("beforeQty").asInt(0));
            }
            body.put("remark", "SIM 仿真：第 " + phase + " 轮清点相符");
            CallResult r = http.post("/patient/inpatient/operationCount/countPhase", countToken, body.toString());
            if (r.bizCode() != 200 && !(r.message() != null && r.message().contains("已"))) {
                throw new IllegalStateException("第 " + phase + " 轮清点被拒：" + r.message());
            }
        }
        log.info("器械清点 applyId={} 清点单={} 第 {}~{} 轮 {} {}", applyId, sheet.path("countNo").asText(""),
                start, toPhase, row.path("patientName").asText(""));
    }

    /**
     * 器械清点会话：三个 /operationCount/* 接口都只认手术室护士岗（10042）。
     *
     * <p>这一条和排台 403 是同一类错——动作权限挂在岗位本身，不是挂在「参与这台手术的人」身上。
     * 拿麻醉医师或术者的会话去查清点单，HIS 一律回「没有权限访问」，台次就永远停在术前核对。
     */
    private String countToken(String fallback) {
        RoleSession s = pool().byRoleCode(COUNT_ROLE_CODE);
        if (s != null) {
            return s.token();
        }
        if (FailureLog.allow("op:noCountNurse", 300)) {
            log.warn("手术室护士岗（{}）没有可用会话，器械清点退回申请人会话", COUNT_ROLE_CODE);
        }
        return fallback;
    }

    /** 某台手术已有的清点单；没有返回 null。 */
    private JsonNode countSheet(String token, long applyId) {
        CallResult r = http.get("/patient/inpatient/operationCount/getByApply?applyId=" + applyId, token);
        if (r.bizCode() != 200) {
            throw new IllegalStateException("取清点单失败：" + r.message());
        }
        JsonNode data = r.data();
        return data == null || data.isNull() ? null : data;
    }

    // ── 麻醉文书（术前访视 + 麻醉记录） ─────────────────────

    /**
     * 给一台手术补麻醉文书：术前访视签完成 + 开一张麻醉记录并提交。
     *
     * <p>麻醉工作站要的是「谁麻的、麻法、ASA、时长、记录有没有提交」，仿真不写这几张单子，
     * 那个页面就永远是空的。失败只记日志：文书缺一张不该把整台手术卡住。
     */
    private void ensureAnesthesiaDocs(String token, long applyId, JsonNode row, LocalDateTime start) {
        // 麻醉文书的权限点在麻醉岗上：手术室护士岗位的令牌进不了 /anesthesia/*，必须换麻醉医师的会话
        String anesToken = token;
        try {
            anesToken = tokenOf("anesthesia");
        } catch (Exception ignored) {
            // 岗位池里没有麻醉账号时退回原令牌，接口会明确报权限错，日志里能看到原因
        }
        try {
            ensureAnesthesiaVisit(anesToken, applyId, row);
        } catch (Exception e) {
            log.warn("麻醉术前访视未成 applyId={}：{}", applyId, e.getMessage());
        }
        try {
            ensureAnesthesiaRecord(anesToken, applyId, row, start);
        } catch (Exception e) {
            log.warn("麻醉记录未成 applyId={}：{}", applyId, e.getMessage());
        }
        anesthesiaFiled.add(applyId);
    }

    /** 术前访视：没有就建一张、按 ASA Ⅱ 级签「可施行麻醉」；已经有就跳过。 */
    private void ensureAnesthesiaVisit(String token, long applyId, JsonNode row) {
        CallResult exist = http.get("/patient/inpatient/anesthesia/visitGetByApply?applyId=" + applyId, token);
        if (exist.bizCode() != 200) {
            throw new IllegalStateException("取术前访视失败：" + exist.message());
        }
        if (exist.data() != null && !exist.data().isNull()) {
            return;
        }
        boolean emergency = row.path("isEmergency").asInt(0) == 1;
        ObjectNode body = http.mapper().createObjectNode();
        body.put("applyId", applyId);
        body.put("asaGrade", 2);
        body.put("asaEmergency", emergency ? 1 : 0);
        body.put("mallampati", 1);
        body.put("mouthOpenCm", 4.5);
        body.put("neckMobility", 1);
        body.put("difficultAirway", 0);
        body.put("airwayNote", "张口度 4.5cm，甲颏距离正常，Mallampati Ⅰ 级，无困难气道征象");
        body.put("pastAnesthesiaHistory", "既往无麻醉史，无麻醉相关不良反应");
        body.put("allergyHistory", allergyTextOf(row));
        body.put("medicationHistory", "长期用药：无；术前抗凝药已按要求停用");
        body.put("smokeDrink", "不吸烟，偶有饮酒");
        body.put("npoStatus", emergency ? 2 : 1);
        body.put("heightCm", 168);
        body.put("weightKg", 65);
        body.put("examSummary", "血常规、凝血四项、肝肾功能、电解质未见明显异常；心电图窦性心律，胸片双肺纹理清晰");
        body.put("anesthesiaPlan", planOf(row.path("anesthesiaType").asInt(1)));
        body.put("monitoringPlan", "无创血压、心电、脉搏血氧饱和度、呼气末二氧化碳持续监测");
        body.put("riskAssessment", "ASA Ⅱ 级，气道评估无困难，麻醉风险可接受");
        body.put("backupPlan", "插管困难时改喉罩或纤维支气管镜引导插管");
        body.put("conclusion", 1);
        body.put("conclusionNote", "各项检查完善，禁食禁饮达标，可施行麻醉");
        body.put("remark", "SIM 仿真：术前访视");
        CallResult saved = http.post("/patient/inpatient/anesthesia/visitSave", token, body.toString());
        if (saved.bizCode() != 200) {
            throw new IllegalStateException("术前访视保存被拒：" + saved.message());
        }
        CallResult again = http.get("/patient/inpatient/anesthesia/visitGetByApply?applyId=" + applyId, token);
        JsonNode visit = again.data();
        if (visit == null || visit.isNull() || visit.path("id").asLong() == 0) {
            throw new IllegalStateException("术前访视已保存但回读不到");
        }
        ObjectNode finish = http.mapper().createObjectNode();
        finish.put("visitId", visit.path("id").asLong());
        finish.put("conclusion", 1);
        finish.put("conclusionNote", "各项检查完善，可施行麻醉");
        CallResult done = http.post("/patient/inpatient/anesthesia/visitFinish", token, finish.toString());
        if (done.bizCode() != 200) {
            throw new IllegalStateException("术前访视完成被拒：" + done.message());
        }
    }

    /**
     * 术前访视的过敏史从患者健康档案读，档案里空着才写「否认」。
     *
     * <p>麻醉访视单看不到档案里登记的青霉素、碘造影剂过敏，等于把最该在术前知道的风险漏掉；
     * 但读档案要 patient:profile:list，麻醉岗没有，所以借护士岗位的令牌读一次（只读，不写）。
     */
    private String allergyTextOf(JsonNode row) {
        long patientId = row.path("patientId").asLong(0);
        if (patientId <= 0) {
            return "否认药物、食物及消毒剂过敏";
        }
        try {
            ObjectNode q = http.mapper().createObjectNode();
            q.put("patientId", patientId);
            CallResult r = http.post("/patient/allergy/list", tokenOf("nurse"), q.toString());
            if (r.bizCode() == 200 && r.data() != null && r.data().isArray() && !r.data().isEmpty()) {
                List<String> parts = new ArrayList<>();
                for (JsonNode n : r.data()) {
                    String name = n.path("allergenName").asText("");
                    String severity = n.path("allergySeverity").asText("");
                    if (!name.isBlank()) {
                        parts.add(severity.isBlank() ? name : name + "（" + severity + "）");
                    }
                }
                if (!parts.isEmpty()) {
                    return String.join("、", parts);
                }
            }
        } catch (Exception e) {
            log.debug("读取患者过敏史失败，术前访视按否认处理：{}", e.getMessage());
        }
        return "否认药物、食物及消毒剂过敏";
    }

    /** 麻醉记录：没有就开一张并提交；麻醉医师取排台时定的那位，没定就按池子轮。 */
    private void ensureAnesthesiaRecord(String token, long applyId, JsonNode row, LocalDateTime start) {
        CallResult exist = http.get("/patient/inpatient/anesthesia/recordGetByApply?applyId=" + applyId, token);
        if (exist.bizCode() != 200) {
            throw new IllegalStateException("取麻醉记录失败：" + exist.message());
        }
        JsonNode rec = exist.data();
        if (rec != null && !rec.isNull() && rec.path("id").asLong() > 0) {
            // 已经有记录：多半是上一轮建了单却没提交成功的草稿，继续往下补登记与提交；
            // 真已提交的会在提交那一步被 HIS 拒掉，容错里放行，不走新建。
        } else {
            List<Long> pool = cfg().anesthetistList();
            long anesthetistId = row.path("anesthetistId").asLong(0);
            if (anesthetistId == 0) {
                anesthetistId = pool.isEmpty() ? cfg().getAnesthetistId() : pool.get((int) Math.abs(applyId % pool.size()));
            }
            ObjectNode body = http.mapper().createObjectNode();
            body.put("applyId", applyId);
            body.put("anesthetistId", anesthetistId);
            int type = row.path("anesthesiaType").asInt(0);
            body.put("anesthesiaType", type >= 1 && type <= 5 ? type : 1);
            body.put("asaGrade", 2);
            if (start != null) {
                body.put("enterRoomTime", start.format(DATETIME));
            }
            body.put("remark", "SIM 仿真：麻醉记录单");
            CallResult created = http.post("/patient/inpatient/anesthesia/recordCreate", token, body.toString());
            if (created.bizCode() != 200) {
                throw new IllegalStateException("麻醉记录开立被拒：" + created.message());
            }
            CallResult again = http.get("/patient/inpatient/anesthesia/recordGetByApply?applyId=" + applyId, token);
            rec = again.data();
            if (rec == null || rec.isNull() || rec.path("id").asLong() == 0) {
                throw new IllegalStateException("麻醉记录已开立但回读不到");
            }
        }
        ObjectNode submit = http.mapper().createObjectNode();
        submit.put("id", rec.path("id").asLong());
        submit.put("remark", "SIM 仿真：麻醉记录提交");
        // 提交前先把术中体征铺上：没有体征的麻醉记录等于「台上没人在看着」，HIS 直接拒提交。
        ensureVitals(token, rec.path("id").asLong(), start, row);
        // 提交前把麻醉起止登记上：没时长算不出监护费，HIS 会直接拒提交。
        // 诱导比切皮早 15 分钟，麻醉结束比收台晚 10 分钟，这是台上的真实节奏。
        LocalDateTime surgeryStart = start != null ? start : LocalDateTime.now().withNano(0);
        // 麻醉结束优先取台次实际收台时间，取不到才用 60 分钟兜底，别让所有台次都变成同一时长
        LocalDateTime surgeryEnd = parse(row.path("operationEndTime").asText(""));
        if (surgeryEnd == null) {
            surgeryEnd = surgeryStart.plusMinutes(60);
        }
        ObjectNode upd = http.mapper().createObjectNode();
        upd.put("recordId", rec.path("id").asLong());
        upd.put("airwayDevice", 1);
        upd.put("ventilationMode", 1);
        upd.put("anesthesiaStartTime", surgeryStart.minusMinutes(15).format(DATETIME));
        upd.put("operationStartTime", surgeryStart.format(DATETIME));
        upd.put("operationEndTime", surgeryEnd.format(DATETIME));
        LocalDateTime anesEnd = surgeryEnd.plusMinutes(10);
        upd.put("anesthesiaEndTime", anesEnd.format(DATETIME));
        upd.put("leaveRoomTime", anesEnd.plusMinutes(10).format(DATETIME));
        upd.put("crystalloid", 500);
        upd.put("urineOutput", 150);
        upd.put("bloodLoss", 10);
        upd.put("anesthesiaEffect", 1);
        upd.put("postopDisposition", 1);
        upd.put("remark", "SIM 仿真：麻醉小结");
        CallResult updated = http.post("/patient/inpatient/anesthesia/recordUpdate", token, upd.toString());
        if (updated.bizCode() != 200 && !alreadyDone(updated.message())) {
            throw new IllegalStateException("麻醉记录登记被拒：" + updated.message());
        }
        CallResult submitted = http.post("/patient/inpatient/anesthesia/recordSubmit", token, submit.toString());
        if (submitted.bizCode() != 200 && !alreadyDone(submitted.message())) {
            throw new IllegalStateException("麻醉记录提交被拒：" + submitted.message());
        }
        log.info("麻醉记录 applyId={} 单号={} 医师={}", applyId, rec.path("recordNo").asText(""), rec.path("anesthetistName").asText(""));
    }

    /** 访视里的麻醉计划要跟这台台次实际用的麻醉方式对得上，别一台局麻手术写着「气管插管全麻」。 */
    private String planOf(int anesthesiaType) {
        switch (anesthesiaType) {
            case 2:
                return "椎管内麻醉（腰麻-硬膜外联合），术中按需硬膜外追加局麻药";
            case 3:
                return "超声引导下神经阻滞，辅助静脉镇静";
            case 4:
                return "局部浸润麻醉，术中监测生命体征，按需追加";
            case 5:
                return "其他麻醉方式，按术前讨论方案执行";
            default:
                return "气管插管全身麻醉，静吸复合维持，术毕按苏醒情况拔管";
        }
    }

    /** 已有生命体征就跳过，没有就按 5 分钟一个点铺满整台手术。 */
    private void ensureVitals(String token, long recordId, LocalDateTime start, JsonNode row) {
        CallResult exist = http.get("/patient/inpatient/anesthesia/listVitals?recordId=" + recordId, token);
        if (exist.bizCode() == 200 && exist.data() != null && exist.data().isArray() && !exist.data().isEmpty()) {
            return;
        }
        LocalDateTime begin = start != null ? start : LocalDateTime.now().withNano(0);
        LocalDateTime end = parse(row.path("operationEndTime").asText(""));
        if (end == null) {
            end = begin.plusMinutes(60);
        }
        java.util.Random rnd = new java.util.Random(recordId);
        // 每 15 分钟一个点，最多 16 个点：够画出术中趋势，又不至于把接口刷爆
        LocalDateTime t = begin.minusMinutes(10);
        int points = 0;
        while (!t.isAfter(end) && points < 16) {
            ObjectNode v = http.mapper().createObjectNode();
            v.put("recordId", recordId);
            v.put("sampleTime", t.format(DATETIME));
            v.put("systolic", 110 + rnd.nextInt(22));
            v.put("diastolic", 65 + rnd.nextInt(15));
            v.put("heartRate", 62 + rnd.nextInt(24));
            v.put("respiration", 12 + rnd.nextInt(5));
            v.put("temperature", java.math.BigDecimal.valueOf(36.2 + rnd.nextInt(6) / 10.0).setScale(1, java.math.RoundingMode.HALF_UP));
            v.put("spo2", 96 + rnd.nextInt(4));
            v.put("etco2", 33 + rnd.nextInt(8));
            v.put("remark", "SIM 仿真：术中监测");
            CallResult r = http.post("/patient/inpatient/anesthesia/addVital", token, v.toString());
            if (r.bizCode() != 200 && !alreadyDone(r.message())) {
                throw new IllegalStateException("术中体征登记被拒：" + r.message());
            }
            points++;
            t = t.plusMinutes(15);
        }
    }

    /** HIS 对"已提交/已审核"这类重复动作的拒绝不算失败：巡检重试时不能把整台卡死。 */
    private boolean alreadyDone(String message) {
        if (message == null) {
            return false;
        }
        return message.contains("已提交") || message.contains("已审核") || message.contains("已计费") || message.contains("已");
    }

    private ObjectNode countItem(int category, String name, String spec, int qty) {
        ObjectNode n = http.mapper().createObjectNode();
        n.put("itemCategory", category);
        n.put("itemName", name);
        n.put("spec", spec);
        n.put("beforeQty", qty);
        return n;
    }

    // ── 取数与登录 ─────────────────────────────────────────

    private List<JsonNode> todayRows(String token) {
        String day = LocalDate.now().format(DATE);
        CallResult r = http.get("/patient/inpatient/operationApply/listPage?plannedDateFrom=" + day
                + "&plannedDateTo=" + day + "&pageNum=1&pageSize=300", token);
        if (r.bizCode() != 200) {
            throw new IllegalStateException("取当天排台失败：" + r.message());
        }
        return records(r.data());
    }

    /**
     * 在院名单：只看有手术团队的那几个外科科室。
     *
     * <p>一个科一个查询（deptId 精确过滤），不拉全院 300 多号人再内存筛——
     * 也避免把内科患者排成手术台次（那在 HIS 里是跨科申请，会被数据范围挡）。
     */
    private Map<Long, List<JsonNode>> inWardByDept(String token) {
        long nowMs = System.currentTimeMillis();
        if (!wardCache.isEmpty() && nowMs - wardCacheAt < 5 * 60_000L) {
            return wardCache;      // 在院名单 5 分钟刷一次：三十秒一个节拍，不必每个节拍打十几个查询
        }
        Map<Long, List<JsonNode>> byDept = new HashMap<>();
        for (BizSimProperties.Operation.Team team : teams()) {
            Long deptId = team.getDeptId();
            if (deptId == null || byDept.containsKey(deptId)) {
                continue;
            }
            // 一科 60 条：术式目录扩到几十种以后，单台时长也拉长了（胆囊 80 分钟、胃癌根治 200 分钟），
            // 一科只取 20 条在院名单的话，上午排十几台就把名单用光，下午屏上全是「已排完」
            CallResult r = http.get("/patient/inpatient/listPage?admitStatus=1&deptId=" + deptId
                    + "&pageNum=1&pageSize=60", token);
            if (r.bizCode() != 200) {
                throw new IllegalStateException("取在院名单失败：" + r.message());
            }
            byDept.put(deptId, records(r.data()));
        }
        wardCache = byDept;
        wardCacheAt = nowMs;
        return byDept;
    }

    /** 轮着取一个候台患者：团队轮转，保证几个外科科室都上过台，不是普外一家包场。 */
    private Case nextCase(Map<Long, List<JsonNode>> wardByDept, Map<Long, Boolean> used) {
        List<BizSimProperties.Operation.Team> teams = teams();
        if (teams.isEmpty()) {
            return null;
        }
        for (int i = 0; i < teams.size(); i++) {
            BizSimProperties.Operation.Team team = teams.get((int) (teamCursor + i) % teams.size());
            if (teamFullyBlocked(team)) {
                // 这个科的术式全被 HIS 判了适应证不符：不挑它家患者，免得每轮都白挑一次
                continue;
            }
            for (JsonNode n : wardByDept.getOrDefault(team.getDeptId(), List.of())) {
                long id = n.path("admissionId").asLong();
                if (id <= 0 || used.containsKey(id)) {
                    continue;
                }
                // 铺底里的测试患者（「行标B4_20747」「权限验证探针」这种）不进手术室：
                // 墙屏上挂着这种名字，整个屏就露馅了
                if (looksLikeTestPatient(n.path("patientName").asText(""))) {
                    continue;
                }
                // 入院不足 2 小时的先不排：术前化验、访视都还没走完，当天就上台不合流程
                LocalDateTime admitTime = parse(n.path("admitTime").asText(""));
                if (admitTime != null && admitTime.isAfter(LocalDateTime.now().minusHours(2))) {
                    continue;
                }
                teamCursor++;
                return new Case(n, team);
            }
        }
        return null;
    }

    /**
     * 是不是铺底/联调留下的测试患者。
     *
     * <p>HIS 的测试数据往往是「行标B4_20747」「权限验证探针」「数据权限验证医生」这类带下划线、
     * 带行标/测试/验证字样的名字。手术室墙屏是演示时最正面的一块屏，这类名字不能上台。
     */
    private static boolean looksLikeTestPatient(String name) {
        if (name == null || name.isBlank()) {
            return true;
        }
        return name.contains("_") || name.contains("行标") || name.contains("测试")
                || name.contains("验证") || name.contains("探针") || name.contains("样例");
    }

    private List<BizSimProperties.Operation.Team> teams() {
        BizSimProperties.Operation c = cfg();
        return c.getTeams() == null ? List.of() : c.getTeams();
    }

    /** 这台的主刀：团队配了就用团队的，没配才回落到全局兜底主刀。 */
    private long surgeonOf(Case cand) {
        Long id = cand.team() == null ? null : cand.team().getSurgeonId();
        return id == null ? cfg().getSurgeonId() : id;
    }

    /** 该等级术式能上的麻醉：已从 HIS 候选名单学到就只在这批人里派；冷启动（还没学到）就用全池。 */
    private List<Long> anesthetistsFor(int level) {
        List<Long> pool = anesthetistIds();
        Set<Long> learned = anesByLevel.get(level);
        if (learned == null || learned.isEmpty()) {
            return pool;
        }
        List<Long> out = new ArrayList<>();
        for (long id : pool) {
            if (learned.contains(id)) {
                out.add(id);
            }
        }
        return out.isEmpty() ? pool : out;
    }

    /** 麻醉医师池：四个间要四位麻醉，否则 HIS 的人力冲突闸会把台次压成一条连台的队。 */
    private List<Long> anesthetistIds() {
        return cfg().anesthetistList();
    }

    /**
     * 术式按科室挑：普外做切开引流，心胸外科做胸腔引流——同一个科别里乱开会被查。
     * 同时按患者性别过滤：男性专属术式（前列腺、包皮、睾丸等）不排给女性患者，反之亦然；
     * 性别未知（0/9）时不限。
     *
     * @param gender 患者性别（1-男 2-女，其余按不限处理）
     */
    /**
     * 挑术式：科室目录 → 性别 → 适应证（诊断）→ 未被拒过的。
     *
     * <p>适应证这一步是本次转向的核心：以前是先开单、被 HIS 拒、再换人换患者，一台台撞；
     * 现在开单前先用同一套规则（{@link #INDICATIONS} + 运行中学到的 {@link #learnedIndications}）
     * 看患者的住院诊断支不支持这个术式，不支持就不开——不是术式不能做，是这个患者不能这么做。
     *
     * @return 可用术式；null = 这个患者在本轮没有能过的术式（跳过，不浪费一次请求）
     */
    private Template templateFor(BizSimProperties.Operation.Team team, int index, JsonNode admission) {
        int gender = genderOf(admission);
        String diagnosis = admission.path("diagnosis").asText("");
        List<String> ops = team.opList();
        List<Template> matched = TEMPLATES.stream()
                .filter(t -> ops.isEmpty() || ops.contains(t.name()))
                .filter(t -> t.gender() == 0 || t.gender() == gender)
                .filter(t -> !opBlocked(team, t))
                .filter(t -> diagnosisFits(t.name(), diagnosis))
                .toList();
        if (!matched.isEmpty()) {
            return matched.get(index % matched.size());
        }
        // 团队术式全是与患者性别相悖的专属术式（如甲乳科男性患者只剩乳腺术式）：退回本科室不限性别术式。
        // 回退只在本科目录内做——拿全院目录兜底会造出「甲乳外科做阑尾切除」这种跨科台次，比排不上更假
        List<Template> neutral = TEMPLATES.stream()
                .filter(t -> ops.isEmpty() || ops.contains(t.name()))
                .filter(t -> t.gender() == 0)
                .filter(t -> !opBlocked(team, t))
                .filter(t -> diagnosisFits(t.name(), diagnosis))
                .toList();
        if (!neutral.isEmpty()) {
            return neutral.get(index % neutral.size());
        }
        // 这个科的术式全被 HIS 按「适应证不符」拒过，或患者诊断一个都不支持：本轮不排
        return null;
    }

    /**
     * 患者诊断是否支撑这个术式。
     *
     * <p>口径对齐 HIS：规则未覆盖该术式 → 不判（放行）；诊断为空 → 不判（数据不足不拦）；
     * 有规则且诊断不含任一必备诊断 → 不匹配。
     */
    private boolean diagnosisFits(String opName, String diagnosis) {
        Set<String> need = requiredDiagnoses(opName);
        if (need.isEmpty() || diagnosis == null || diagnosis.isBlank()) {
            return true;
        }
        for (String d : need) {
            if (diagnosis.contains(d)) {
                return true;
            }
        }
        return false;
    }

    /** 术式的必备诊断：HIS 规则导出 + 运行中学到的，按「术式名 contains 关键词」合并（同 HIS 判定方式）。 */
    private Set<String> requiredDiagnoses(String opName) {
        if (opName == null || opName.isBlank()) {
            return Set.of();
        }
        Set<String> need = new LinkedHashSet<>();
        INDICATIONS.forEach((term, diagnoses) -> {
            if (opName.contains(term)) {
                need.addAll(diagnoses);
            }
        });
        learnedIndications.forEach((term, diagnoses) -> {
            if (opName.contains(term)) {
                need.addAll(diagnoses);
            }
        });
        return need;
    }

    /**
     * 从适应证报错里把「必备诊断」学下来。
     *
     * <p>报错原文形如：拟施手术「小儿阑尾切除术」的适应证为「阑尾炎」，本次住院诊断中未见该诊断……
     * 只取第一个「」之后的引号内容（前面那个是术式名），抽不到就放弃，不猜。
     */
    private void learnIndication(String opName, String message) {
        if (opName == null || message == null) {
            return;
        }
        int at = message.indexOf("适应证为");
        if (at < 0) {
            return;
        }
        Matcher m = QUOTED.matcher(message.substring(at));
        Set<String> need = new LinkedHashSet<>();
        while (m.find()) {
            need.add(m.group(1).trim());
        }
        if (need.isEmpty()) {
            return;
        }
        Set<String> merged = new LinkedHashSet<>(need);
        Set<String> known = learnedIndications.get(opName);
        if (known != null) {
            merged.addAll(known);
        }
        learnedIndications.put(opName, merged);
        log.info("学到适应证规则：术式「{}」需要诊断 {}（来自 HIS 报错）", opName, merged);
    }

    /** 该科室的这个术式是否已被 HIS 判过「术式与诊断不匹配」（重试不会变）。 */
    private boolean opBlocked(BizSimProperties.Operation.Team team, Template t) {
        return blockedOps.contains(team.getDeptId() + "|" + t.name());
    }

    /** 这个科的术式是不是全进了黑名单：全是就不再挑它家患者，免得每轮白挑一次。 */
    private boolean teamFullyBlocked(BizSimProperties.Operation.Team team) {
        List<String> ops = team.opList();
        if (ops.isEmpty()) {
            return false;
        }
        for (String op : ops) {
            if (!blockedOps.contains(team.getDeptId() + "|" + op)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 单台失败后的处置：先分类，再判断往哪儿转，最后只记一条该记的日志。
     *
     * <p>转向规则来自 {@link FailurePolicy#actionOf}：
     * <ul>
     *   <li>适应证不符 → 先看本地规则是否已经覆盖：没覆盖就把报错里的必备诊断学下来（下一台开单前就能按诊断挑）；
     *       已经覆盖却仍被拒，说明本地理解与 HIS 不一致，停用这个术式，不再猜。</li>
     *   <li>权限/证书类 → 换申请人续试（{@code tryCreate} 已经会换岗位，这里只留痕）。</li>
     *   <li>其余无解 → 停手交人工，WARN 只报一次。</li>
     * </ul>
     */
    private void noteCaseFailure(JsonNode admission, BizSimProperties.Operation.Team team, Template t,
                                 Exception e, List<String> notes) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        FailureKind kind = FailurePolicy.classifyMessage(msg);
        FailureAction action = FailurePolicy.actionOf(kind, msg);
        String key = team.getDeptId() + "|" + t.name();
        String diagnosis = admission == null ? "" : admission.path("diagnosis").asText("");
        String patient = admission == null ? "" : admission.path("patientName").asText("");
        switch (action) {
            case SWITCH_ITEM -> {
                boolean alreadyKnown = !requiredDiagnoses(t.name()).isEmpty()
                        && diagnosisFits(t.name(), diagnosis);
                if (alreadyKnown) {
                    // 诊断明明匹配还被拒：本地规则与 HIS 不一致，再试也是白试，停用这个术式
                    boolean first = blockedOps.add(key);
                    failures.record("op@" + key, kind, msg);
                    notes.add("术式停用（" + t.name() + "）：" + msg);
                    if (first) {
                        log.warn("术式「{}」诊断已匹配仍被拒，本进程停用（{}）：{}", t.name(), team.getDeptName(), msg);
                    }
                } else {
                    learnIndication(t.name(), msg);
                    notes.add("术式「" + t.name() + "」需诊断 " + requiredDiagnoses(t.name()) + "，" + patient
                            + " 的住院诊断是「" + diagnosis + "」→ 换患者或换术式，不再重撞");
                    log.debug("适应证不符，已学习规则并转向（{} / {}）：{}", team.getDeptName(), t.name(), msg);
                }
            }
            case SWITCH_ACCOUNT -> {
                failures.record("op@" + key, kind, msg);
                notes.add("换人续做（" + t.name() + "）：" + msg);
                log.debug("权限/证书类拒绝，换申请人续试（{} / {}）：{}", team.getDeptName(), t.name(), msg);
            }
            case ESCALATE -> {
                boolean first = failures.record("op@" + key, kind, msg);
                notes.add("停手交人工（" + t.name() + "）：" + msg);
                if (first) {
                    log.warn("台次无法自动续做，转人工（{} / {}）：{}", team.getDeptName(), t.name(), msg);
                }
            }
            default -> {
                failures.record("op@" + key, kind, msg);
                notes.add(FailurePolicy.describe(action) + "（" + t.name() + "）：" + msg);
                log.debug("台次未成（{} / {}，{}）：{}", team.getDeptName(), t.name(), kind, msg);
            }
        }
    }

    /** 患者性别码值（1-男 2-女）；节点缺失或未知（0/9）时按 0 不限处理，不把专属术式硬筛掉。 */
    private int genderOf(JsonNode admission) {
        int g = admission.path("gender").asInt(0);
        return g == 1 || g == 2 ? g : 0;
    }

    private List<JsonNode> records(JsonNode page) {
        List<JsonNode> out = new ArrayList<>();
        JsonNode records = page.path("records");
        if (records.isArray()) {
            records.forEach(out::add);
        }
        return out;
    }

    /**
     * 巡检会话空闲超过这个分钟数就先重登。
     *
     * <p>巡检每 10 秒一轮、一天下来同一条 token 会被用上千次；不重登的话 token 一旦到期
     * （或 HIS 重启把会话清了），每轮都拿旧 token 撞 401，日志连刷「手术室巡检未成功：
     * 岗位 admin 没有登录成功」，全部台次停在原地——大屏上就是一片「手术超时」。
     */
    private static final int TOKEN_REFRESH_MINUTES = 20;

    private synchronized String sessionToken() {
        if (activeApplicant != null) {
            RolePool p = pool();
            RoleSession s = p.one(activeApplicant);
            if (s != null) {
                return usable(p, s);
            }
        }
        Exception last = null;
        for (String role : candidates()) {
            try {
                return tokenOf(role);
            } catch (Exception e) {
                last = e;
            }
        }
        throw last == null ? new IllegalStateException("岗位池里没有手术室相关账号")
                : new IllegalStateException(last.getMessage(), last);
    }

    private synchronized String tokenOf(String role) {
        RolePool p = pool();
        RoleSession s = p.one(role);
        if (s == null && !p.snapshot().isEmpty()) {
            // 池里有别的岗位、唯独缺这个：多半是上次建池时 HIS 正不可达、该账号没登进来。
            // 巡检 10 秒一轮，不能一直空转等人工重启；强制重建一次（JourneyService 内部 5 分钟节流）。
            // 池整体为空时不重建：那是 HIS 没起来，交给 init() 自己按 60 秒节流补。
            journey.init(true);
            p = pool();
            s = p.one(role);
        }
        if (s == null) {
            throw new IllegalStateException("岗位「" + role + "」没有登录成功（检查 cs-sim.accounts 与口令）");
        }
        return usable(p, s);
    }

    /** 到点先重登：token 过期应当自己续上，不能表现成「岗位没了」。 */
    private String usable(RolePool p, RoleSession s) {
        RoleSession fresh = p.reloginOrSelf(s, TOKEN_REFRESH_MINUTES);
        return fresh == null ? s.token() : fresh.token();
    }

    /**
     * 排台/定版用的会话：HIS 把 ipd:surgery:schedule / confirm 只授给 10055 手术室调度，
     * 开单的麻醉医师与巡回护士都点不动「排台」。没配 dispatch-role 或该岗位没登成功时退回申请人会话，
     * 至少能把原来的行为（撞权限、留一条清楚的报错）保持住，不静默改成别的岗位。
     */
    private String dispatchToken(String fallback) {
        String role = cfg().getDispatchRole();
        RoleSession s = role.isBlank() ? null : pool().one(role);
        if (s == null) {
            // 配置别名没绑上 / 没登成功：按权限的实际持有角色码兜一层，别再拿申请人的会话去撞 403
            s = pool().byRoleCode(DISPATCH_ROLE_CODE);
        }
        if (s == null) {
            if (FailureLog.allow("op:noDispatch", 300)) {
                log.warn("排台岗位「{}」/{} 都没有可用会话，排台/定版退回申请人会话", role, DISPATCH_ROLE_CODE);
            }
            return fallback;
        }
        return s.token();
    }

    private RolePool pool() {
        RolePool p = journey.pool();
        if (p == null || p.snapshot().isEmpty()) {
            journey.init();
            p = journey.pool();
        }
        if (p == null) {
            throw new IllegalStateException("岗位池没建成，检查 HIS 是否在线、账号口令是否正确");
        }
        return p;
    }

    private List<String> candidates() {
        return cfg().applicantList();
    }

    /** 被权限/授权/科室范围挡下——换岗位重试有意义；别的错误换人没用。 */
    private static boolean looksLikeGate(String message) {
        if (message == null) {
            return false;
        }
        return message.contains("权限") || message.contains("授权") || message.contains("数据范围")
                || message.contains("403") || message.contains("准入") || message.contains("申请人");
    }

    private static boolean stale(String message) {
        String m = message == null ? "" : message;
        return m.contains("已出院") || m.contains("已结算") || m.contains("已取消")
                || m.contains("已经完成") || m.contains("已完成");
    }

    /**
     * 患者已经不在院这类拒绝：刷新一轮也修不好，台次只能人工撤销，不能记一句 info 就永久闭单。
     *
     * <p>2026-12-26 6号间那台就是这么卡住的：患者 17:52 出院，18:50 照旧被开台，19:15 收台被
     * 「该患者已出院」拒掉，命中 stale 静默闭单，屏上一直挂「术中·超时」40 分钟，看板 failed 却是 0。
     */
    private static boolean offWard(String message) {
        String m = message == null ? "" : message;
        return m.contains("已出院") || m.contains("已结算");
    }

    private boolean cooling(long applyId) {
        Long until = failUntil.get(applyId);
        return until != null && until > System.currentTimeMillis();
    }

    /** 逗号分隔的 id 串里取一个：空串、脏值一律当 0（助手字段就是这种文本）。 */
    private static long parseId(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static LocalDateTime parse(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(text.trim().replace(' ', 'T'));
        } catch (Exception e) {
            return null;
        }
    }

    private static String textOr(String v, String fallback) {
        return v == null || v.isBlank() ? fallback : v;
    }
}


