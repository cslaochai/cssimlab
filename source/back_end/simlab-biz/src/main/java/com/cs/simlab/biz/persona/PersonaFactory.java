package com.cs.simlab.biz.persona;

import com.cs.simlab.biz.persona.RegionTable.Region;

import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 造人：按人口分布抽年龄、性别、姓名，再拼出一个**校验位正确**的 18 位身份证号。
 *
 * <p>身份证号不能随手拼：HIS 建档接口校验 GB 11643 的 mod 11-2 校验位，错了直接 400，
 * 造出来全是失败请求。这里按国标算校验位，第 17 位奇偶也跟着性别走——
 * 这两个细节错了，假数据一眼就能被看出来。
 *
 * <p>姓名不是「姓 + 一个词」硬拼：姓从 240 个常见姓氏里按人口占比加权抽，
 * 名字用字按出生年代分池——五六十岁的叫建国、秀英，八九十年代的多是伟、强、丽、娟，
 * 00 后才是子轩、梓涵；单字名、双字名按年代给不同比例，组合出百万级的名字空间。
 * 王李张刘陈就是比「祝、靳、湛」常见，这是真实的人口结构，不为了好看把权重拉平。
 * 住址和身份证前 6 位落在同一个区县，覆盖到县城、乡镇和自然村，不都挤在长沙市区。
 */
public final class PersonaFactory {

    // ── 姓氏：240 个常见姓氏按全国人口占比加权，前 20 个占三成以上 ────────
    private static final String[] SURNAMES = {
            "王", "李", "张", "刘", "陈", "杨", "黄", "赵", "吴", "周",
            "徐", "孙", "马", "朱", "胡", "郭", "何", "林", "罗", "高",
            "郑", "梁", "谢", "宋", "唐", "许", "韩", "冯", "邓", "曹",
            "彭", "曾", "肖", "田", "董", "袁", "潘", "蒋", "蔡", "余",
            "杜", "叶", "程", "苏", "魏", "吕", "丁", "任", "沈", "姚",
            "卢", "姜", "崔", "钟", "谭", "陆", "汪", "范", "金", "石",
            "廖", "贾", "夏", "韦", "付", "方", "白", "邹", "孟", "熊",
            "秦", "邱", "江", "尹", "薛", "闫", "段", "雷", "侯", "龙",
            "史", "陶", "黎", "贺", "顾", "毛", "郝", "龚", "邵", "万",
            "钱", "严", "覃", "武", "戴", "莫", "孔", "向", "汤", "常",
            "温", "康", "施", "文", "牛", "樊", "葛", "邢", "安", "齐",
            "易", "乔", "伍", "庞", "颜", "倪", "庄", "聂", "章", "鲁",
            "岳", "翟", "殷", "詹", "申", "欧", "耿", "关", "兰", "焦",
            "祝", "左", "柳", "甘", "洪", "骆", "蓝", "游", "毕", "谷",
            "裴", "初", "霍", "翁", "隋", "桂", "桑", "苗", "花", "曲",
            "惠", "巫", "卜", "祖", "舒", "屈", "项", "房", "蒲", "储",
            "车", "楚", "佟", "云", "官", "时", "丛", "昌", "单", "宗",
            "麦", "苑", "权", "粟", "班", "咸", "揭", "杭", "索", "池",
            "边", "靳", "燕", "居", "衡", "步", "都", "束", "幸", "通",
            "戈", "廉", "岑", "封", "荆", "栗", "荣", "帅", "刁", "良",
            "迟", "邝", "农", "司", "卓", "宾", "应", "简", "阳", "冷",
            "冀", "谌", "尧", "符", "益", "练", "鄢", "茹", "沙", "商",
            "尚", "师", "宿", "谈", "屠", "蔚", "闻", "习", "冼", "相",
            "胥", "宣", "尤", "俞", "郁", "湛", "甄", "植", "仲", "欧阳"};

    private static final int[] SURNAME_WEIGHTS = {
            72, 70, 68, 54, 46, 34, 27, 24, 23, 21,
            17, 15, 14, 13, 13, 12, 11, 10, 9, 9,
            9, 8, 7, 7, 7, 7, 7, 6, 6, 6,
            6, 6, 6, 5, 5, 5, 5, 5, 5, 5,
            4, 4, 4, 4, 4, 4, 4, 4, 4, 4,
            4, 4, 4, 4, 3, 3, 3, 3, 3, 3,
            3, 3, 3, 3, 3, 3, 3, 3, 3, 3,
            3, 3, 3, 3, 3, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 1};

    // ── 名字用字：按出生年代分池，避免六十岁的人叫「梓涵」这种穿越 ─────

    /** 1975 年前出生：建国、秀英这一代。 */
    private static final String[] OLD_M_PREFIX = {
            "建", "国", "志", "德", "永", "春", "长", "广", "有", "金",
            "玉", "明", "红", "卫", "跃", "振", "少", "家", "树", "水",
            "大", "小", "福", "来", "全", "光", "宗", "焕", "兴", "连",
            "增", "学", "启", "承", "守", "松", "茂", "云", "天", "景",
            "世", "敬", "恩", "和", "鸿", "海", "文", "武", "成", "立",
            "新", "朝", "尚", "根", "锡", "祥"};
    private static final String[] OLD_M_SUFFIX = {
            "国", "华", "军", "民", "强", "生", "明", "德", "福", "贵",
            "荣", "发", "财", "顺", "山", "林", "才", "宝", "东", "海",
            "波", "平", "安", "成", "学", "文", "庆", "泰", "康", "宁",
            "春", "秋", "松", "柏", "桐", "槐", "根", "柱", "梁", "栋",
            "祥", "瑞", "昌", "隆", "兴", "旺", "富", "裕", "达", "通",
            "远", "长", "青", "红", "兵", "勇", "刚", "毅", "忠", "孝",
            "仁", "义", "礼", "智", "信", "宽", "厚", "勤", "和", "温",
            "良", "恭", "谦", "满", "堂", "全", "胜", "利", "建", "寿",
            "光", "明", "新", "中", "水", "生", "森",
            "岳", "岩", "洲", "望", "舒", "朗", "澄", "沐", "彦", "承",
            "启", "元", "衡", "砚", "舟", "野", "阔", "铮", "铎", "钧"};
    private static final String[] OLD_M_SINGLE = {
            "福", "贵", "荣", "才", "发", "生", "山", "林", "江", "河",
            "海", "成", "明", "德", "玉", "金", "石", "全", "军", "平",
            "安", "顺", "和", "忠", "义", "礼", "智", "信", "宽", "厚",
            "勤", "泰", "康", "宁", "春", "秋", "冬", "松", "柏", "槐",
            "祥", "瑞", "昌", "隆", "兴", "旺", "富", "达", "通", "青"};
    private static final String[] OLD_F_PREFIX = {
            "秀", "桂", "玉", "淑", "凤", "菊", "月", "金", "春", "兰",
            "翠", "银", "爱", "素", "美", "雪", "云", "秋", "冬", "小",
            "巧", "亚", "彩", "瑞", "杏", "福", "惠", "莲", "荷", "梅",
            "桃", "柳", "蓉", "顺", "竹", "含", "满", "香", "珍", "宝"};
    private static final String[] OLD_F_SUFFIX = {
            "英", "兰", "芳", "珍", "花", "云", "香", "娥", "梅", "霞",
            "琴", "芝", "莲", "菊", "荣", "娟", "秀", "芬", "玉", "玲",
            "妹", "娇", "萍", "慧", "敏", "静", "华", "琼", "桂", "凤",
            "淑", "月", "春", "秋", "雪", "美", "红", "桃", "柳", "荷",
            "蓉", "媛", "瑞", "珠", "环", "娴", "翠", "彩", "银", "爱",
            "蒲", "苓", "韵", "澜", "澄", "菡", "婕", "婉", "湄", "荔",
            "薏", "蕖", "禾", "穗", "砚", "瑗", "珺", "瑾", "璐", "蔓"};
    private static final String[] OLD_F_SINGLE = {
            "英", "兰", "芳", "珍", "花", "云", "香", "娥", "梅", "霞",
            "琴", "芝", "莲", "菊", "娟", "芬", "玉", "玲", "妹", "秀",
            "桂", "凤", "淑", "月", "春", "翠", "银", "爱", "素", "美",
            "雪", "秋", "冬", "巧", "亚", "彩", "荣", "娇", "萍", "慧",
            "敏", "静", "华", "琼", "桃", "柳", "荷", "蓉", "媛", "瑞"};

    /** 1975~1994 出生：伟、强、丽、娟这一代。 */
    private static final String[] MID_M_PREFIX = {
            "志", "建", "文", "永", "海", "俊", "嘉", "家", "少", "立",
            "振", "宏", "晓", "小", "亚", "国", "卫", "明", "新", "春",
            "德", "长", "玉", "金", "大", "光", "宗", "焕", "兴", "连",
            "增", "学", "启", "承", "守", "树", "茂", "云", "天", "景",
            "世", "敬", "恩", "润", "鸿", "鹏", "磊", "博", "泽", "思",
            "朝", "伟", "钧", "航"};
    private static final String[] MID_M_SUFFIX = {
            "伟", "强", "军", "磊", "涛", "杰", "明", "勇", "刚", "辉",
            "鹏", "飞", "斌", "健", "峰", "亮", "波", "宇", "浩", "阳",
            "平", "东", "华", "林", "松", "生", "龙", "虎", "兵", "超",
            "凯", "旭", "宁", "建", "志", "鑫", "俊", "帅", "楠", "帆",
            "毅", "坤", "哲", "睿", "铭", "跃", "彬", "川", "洲", "昊",
            "晨", "泽", "瑞", "祺", "煜", "宸", "骁", "硕", "霖", "琛",
            "铎", "砚", "洲", "衡", "舒", "朗", "澄", "沐", "彦", "野",
            "锋", "钧", "翔", "捷", "诚"};
    private static final String[] MID_M_SINGLE = {
            "伟", "强", "军", "磊", "涛", "杰", "明", "勇", "刚", "辉",
            "鹏", "飞", "斌", "健", "峰", "亮", "波", "宇", "浩", "阳",
            "平", "东", "华", "林", "松", "龙", "虎", "兵", "超", "凯",
            "旭", "宁", "建", "志", "鑫", "俊", "帅", "楠", "帆", "毅",
            "坤", "哲", "睿", "铭", "跃", "彬", "川", "洲", "昊", "晨",
            "泽", "瑞", "祺", "煜", "宸", "骁", "硕", "霖", "琛", "锋"};
    private static final String[] MID_F_PREFIX = {
            "小", "晓", "丽", "秀", "美", "雅", "文", "淑", "海", "春",
            "玉", "亚", "梦", "静", "红", "雪", "金", "银", "彩", "秋",
            "冬", "慧", "佳", "嘉", "诗", "雨", "思", "若", "紫", "依",
            "心", "语", "安", "书", "艺", "念", "千", "星", "沐", "婉",
            "晴", "沅", "知", "楚", "亦"};
    private static final String[] MID_F_SUFFIX = {
            "芳", "娜", "敏", "静", "丽", "燕", "娟", "霞", "莉", "红",
            "玲", "丹", "萍", "华", "慧", "倩", "洁", "梅", "雪", "琳",
            "莹", "婷", "怡", "芬", "云", "艳", "秀", "蕾", "薇", "瑶",
            "珊", "璐", "萌", "妍", "媛", "佳", "思", "蓉", "兰", "玉",
            "秋", "春", "月", "萱", "涵", "琪", "悦", "欣", "桐", "曦",
            "可", "馨", "甜", "娇", "妮", "婉",
            "澜", "澄", "菡", "婕", "湄", "荔", "薏", "蕖", "禾", "穗",
            "砚", "瑗", "珺", "瑾", "璐", "蔓", "韵", "蒲", "苓", "岚"};
    private static final String[] MID_F_SINGLE = {
            "芳", "娜", "敏", "静", "丽", "燕", "娟", "霞", "莉", "红",
            "玲", "丹", "萍", "华", "慧", "倩", "洁", "梅", "雪", "琳",
            "莹", "婷", "怡", "艳", "云", "秀", "蕾", "薇", "瑶", "珊",
            "璐", "萌", "妍", "媛", "佳", "思", "蓉", "兰", "玉", "月",
            "萱", "涵", "琪", "悦", "欣", "桐", "曦", "可", "馨", "甜"};

    /** 1995 年后出生：子轩、梓涵这一代，现在门诊里的儿童和年轻父母。 */
    private static final String[] NEW_M_PREFIX = {
            "子", "梓", "沐", "一", "奕", "浩", "宇", "俊", "思", "嘉",
            "天", "明", "晨", "泽", "睿", "书", "承", "亦", "昱", "启",
            "星", "铭", "锦", "景", "云", "凡", "楚", "予", "言", "之",
            "以", "立", "安", "恒", "澈", "洵", "晏", "熙", "珩", "珏",
            "琰", "勋", "哲", "朗", "翊", "旭",
            "湛", "衍", "朔", "砚", "洲", "衡", "彦", "昀", "岐", "斯"};
    private static final String[] NEW_M_SUFFIX = {
            "轩", "辰", "宇", "泽", "晨", "阳", "然", "航", "凯", "瑞",
            "铭", "鑫", "睿", "豪", "杰", "涛", "博", "文", "昊", "霖",
            "楠", "祺", "煜", "硕", "琛", "骁", "宸", "鸣", "川", "舟",
            "言", "安", "宁", "远", "卓", "珩", "珏", "琰", "佑", "熙",
            "澈", "洵", "晏", "帆", "磊", "坤", "毅", "哲", "峥", "牧",
            "铎", "砚", "野", "洲", "衡", "朗", "澄", "沐", "彦", "昀"};
    private static final String[] NEW_M_SINGLE = {
            "浩", "宇", "轩", "睿", "泽", "晨", "阳", "帆", "昊", "然",
            "辰", "航", "凯", "瑞", "铭", "鑫", "毅", "坤", "哲", "楠",
            "霖", "嘉", "煜", "宸", "俊", "杰", "博", "文", "一", "川",
            "舟", "言", "安", "宁", "远", "卓", "珩", "珏", "琰", "佑",
            "熙", "澈", "洵", "晏", "峥", "牧", "铮", "野", "阔", "朗"};
    private static final String[] NEW_F_PREFIX = {
            "梓", "欣", "语", "雨", "诗", "若", "可", "沐", "思", "依",
            "雅", "梦", "紫", "芷", "一", "安", "书", "艺", "恬", "悦",
            "心", "嘉", "念", "星", "千", "妍", "汐", "婉", "晴", "沅",
            "知", "予", "初", "楚", "之", "亦", "文", "清",
            "禾", "澜", "湄", "菀", "韵", "苓", "岚", "蒲", "荔", "薏"};
    private static final String[] NEW_F_SUFFIX = {
            "涵", "萱", "怡", "琪", "琳", "悦", "婷", "瑶", "诺", "馨",
            "妍", "桐", "曦", "菲", "彤", "玥", "颖", "洁", "露", "柔",
            "昕", "潼", "淼", "溪", "可", "宁", "安", "然", "语", "心",
            "笙", "禾", "汐", "晴", "萦", "菡", "婧", "婵", "妤", "恬",
            "朦", "菀", "乔", "澜", "澄",
            "蕖", "穗", "砚", "瑗", "珺", "瑾", "蔓", "沅", "昀", "知"};
    private static final String[] NEW_F_SINGLE = {
            "婷", "悦", "欣", "怡", "萱", "涵", "琪", "琳", "娜", "倩",
            "蕾", "薇", "瑶", "珊", "璐", "萌", "妍", "媛", "佳", "思",
            "诗", "雨", "语", "芷", "若", "曦", "彤", "诺", "馨", "玥",
            "颖", "洁", "露", "柔", "昕", "潼", "淼", "溪", "可", "宁",
            "安", "然", "心", "笙", "禾", "晴", "菡", "澜", "澄", "恬"};

    // ── 住址：路名全国通用，小区/村名按区县、乡镇两级落 ─────────────

    private static final String[] STREETS = {
            "人民路", "建设路", "解放路", "中山路", "新华路", "文化路", "和平路", "朝阳路",
            "振兴路", "胜利路", "长江路", "黄河路", "青年路", "东风路", "迎宾路", "光明路",
            "幸福路", "友谊路", "育才路", "民主路", "五一路", "八一路", "滨江路", "沿江路",
            "解放东路", "建设北路", "人民南路", "城关路"};

    private static final String[] COMMUNITY_PREFIX = {
            "阳光", "金色", "锦绣", "翡翠", "丽景", "湖畔", "书香", "和谐", "康乐", "温馨",
            "平安", "幸福", "龙泉", "清水", "银杏", "桂花", "竹园", "荷塘", "枫林", "春晖"};

    private static final String[] COMMUNITY_SUFFIX = {
            "小区", "花园", "家园", "新村", "公寓", "华庭", "雅居"};

    private static final String[] TOWNS = {
            "城关镇", "城郊镇", "白沙镇", "石桥镇", "双河镇", "金龙镇", "太平镇", "永安镇",
            "高桥镇", "大坪镇", "新店镇", "兴隆镇", "长乐镇", "龙泉镇", "三合镇", "双溪镇",
            "黄桥镇", "梅溪镇"};

    /** 村名用「姓氏 + 家 + 地形」，湖南、湖北乡下最常见的命名方式。 */
    private static final String[] VILLAGE_SURNAMES = {
            "刘", "王", "李", "张", "陈", "杨", "黄", "赵", "周", "吴",
            "徐", "孙", "胡", "朱", "高", "罗", "何", "郭", "马", "梁",
            "宋", "郑", "谢", "韩", "唐", "冯", "董", "程", "曹", "袁",
            "邓", "许", "沈", "曾", "彭", "吕", "苏", "卢", "蒋", "蔡"};

    private static final String[] VILLAGE_FORMS = {
            "家村", "家湾", "家坪", "家冲", "家坳", "家岭", "家台", "家沟", "家洲"};

    private static final String[] NATIONS = {
            "汉族", "土家族", "苗族", "侗族", "瑶族", "回族", "壮族", "满族", "蒙古族", "彝族",
            "白族", "布依族"};
    private static final int[] NATION_WEIGHTS = {
            925, 20, 16, 8, 6, 6, 5, 4, 3, 3, 2, 2};

    /** 血型按中国人群分布：O 34%、A 28%、B 29%、AB 9%。 */
    private static final String[] BLOOD_TYPES = {"A", "B", "O", "AB"};
    private static final int[] BLOOD_WEIGHTS = {28, 29, 34, 9};

    /** 职业按年龄给：儿童、学生、在职、退休，在职再按常见行当铺开。 */
    private static final String[] OCCUPATIONS = {
            "职员", "工人", "教师", "公务员", "医护人员", "个体经营", "农民", "自由职业",
            "企业管理者", "工程师", "会计", "销售", "司机", "厨师", "保安", "服务员", "无业"};

    private static final String[] PHONE_PREFIX = {
            "130", "131", "132", "135", "136", "137", "138", "139", "145", "147",
            "150", "151", "152", "153", "155", "156", "157", "158", "159", "166",
            "176", "177", "178", "180", "181", "182", "183", "184", "185", "186",
            "187", "188", "189", "191", "198", "199"};

    /** 各地患者占比：本院在长沙，本地为主，外省来就医的也不少。 */
    private static final List<Region>[] REGION_BUCKETS = castBuckets();
    private static final int[] REGION_WEIGHTS = {32, 28, 10, 18, 12};

    private static final int[] ID_WEIGHTS = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};
    private static final char[] ID_CHECK = {'1', '0', 'X', '9', '8', '7', '6', '5', '4', '3', '2'};

    /** 仿真患者落库标记：建档写进 remark，便于与真实/铺底患者区分、批量清理。 */
    public static final String SIM_PATIENT_REMARK = "SIM 仿真造数";

    /**
     * 进程内最近用过的姓名（LRU 3 万）。门诊大屏上并排两个「张伟」，演示时会被当成造数 bug，
     * 所以最近这一段窗口内尽量不重名；跨进程、重启后仍可能撞名——真正的唯一性是身份证号。
     */
    private static final Map<String, Boolean> RECENT_NAMES = Collections.synchronizedMap(
            new LinkedHashMap<>(1024, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > 30000;
                }
            });

    static {
        // 姓氏和权重是两张平行表，加减姓氏时漏改一边就会错位（王抽成「欧阳」），启动时先拦一道
        if (SURNAMES.length != SURNAME_WEIGHTS.length) {
            throw new IllegalStateException("姓氏表与权重表长度不一致：" + SURNAMES.length
                    + " vs " + SURNAME_WEIGHTS.length);
        }
    }

    private PersonaFactory() {
    }

    public static Persona next() {
        return next(ThreadLocalRandom.current());
    }

    public static Persona next(Random r) {
        int gender = r.nextInt(100) < 51 ? 1 : 2;
        return build(r, gender, birthDate(r));
    }

    /**
     * 指定年龄段造人：住院、门诊输液这类「科室已经定死」的动线用。
     *
     * <p>呼吸内科病区收进来一个两岁半的肺炎患儿，家属签字的床位卡上写着成人床——这种事在
     * 真实医院里会被当成数据错乱。既然科室不换，人就得在科室收治的年龄段里挑。
     */
    public static Persona next(int minAge, int maxAge) {
        Random r = ThreadLocalRandom.current();
        int gender = r.nextInt(100) < 51 ? 1 : 2;
        int age = minAge + r.nextInt(Math.max(1, maxAge - minAge + 1));
        return build(r, gender, LocalDate.now().minusYears(age).minusDays(r.nextInt(365)));
    }

    /**
     * 按科室造人：号源落在哪个科室，这个人就该是那个科室看得见的那一类人。
     *
     * <p>老年病科不会有三岁患者，产科不会有男患者，新生儿科的年龄按天算——这些不是「优化」，
     * 是分诊台第一眼就能看出来的东西。年龄还决定名字的年代感（老一辈建国、00 后梓涵）和
     * 身份证生日，所以顺序必须是先定科室、再定时辰八字，最后拼身份证。
     */
    public static Persona forDept(String deptName) {
        Random r = ThreadLocalRandom.current();
        DeptProfile profile = DeptProfile.of(deptName);
        int gender = r.nextInt(100) < profile.malePercent() ? 1 : 2;
        LocalDate birth = profile.birthDate(r);
        // 产科、生殖医学中心的患者建档时就是已婚：未婚青年写「婚后未育 1 年」对不上
        int fixedMarital = profile.requiresMarried() && DeptProfile.ageOf(birth) >= 20 ? 1 : -1;
        return build(r, gender, birth, fixedMarital);
    }

    /** 性别、生日定下来之后的公共拼装：区县、姓名、身份证、手机号、婚姻职业血型。 */
    private static Persona build(Random r, int gender, LocalDate birth) {
        return build(r, gender, birth, -1);
    }

    /**
     * @param fixedMarital 指定的婚姻状况（0/1/2/3），-1 表示按年龄随机
     */
    private static Persona build(Random r, int gender, LocalDate birth, int fixedMarital) {
        Region region = region(r);
        String name = name(r, gender, birth.getYear());
        String idCard = idCard(r, birth, gender, region.areaCode());
        String phone = phone(r);
        int marital = fixedMarital >= 0 ? fixedMarital : maritalStatus(r, birth);
        String occupation = occupation(r, birth);
        String blood = BLOOD_TYPES[pick(r, BLOOD_WEIGHTS)];
        String nation = NATIONS[pick(r, NATION_WEIGHTS)];
        String address = address(r, region);
        return new Persona(name, gender, birth, idCard, phone, nation,
                marital, occupation, blood, address);
    }

    /** 年龄分布按门诊实际情况：老人小孩占比明显高于均匀分布。 */
    private static LocalDate birthDate(Random r) {
        int age;
        int bucket = r.nextInt(100);
        if (bucket < 12) {
            age = r.nextInt(13);                       // 0~12 儿科
        } else if (bucket < 55) {
            age = 13 + r.nextInt(32);                  // 13~44 主力
        } else if (bucket < 83) {
            age = 45 + r.nextInt(20);                  // 45~64 慢病
        } else {
            age = 65 + r.nextInt(21);                  // 65~85 老年
        }
        LocalDate today = LocalDate.now();
        return today.minusYears(age).minusDays(r.nextInt(365));
    }

    private static String name(Random r, int gender, int birthYear) {
        for (int i = 0; i < 24; i++) {
            String candidate = composeName(r, gender, birthYear);
            if (RECENT_NAMES.putIfAbsent(candidate, Boolean.TRUE) == null) {
                return candidate;
            }
        }
        // 抽 24 次还撞名：改用三字名（姓名组合空间比单字名大两个数量级），
        // 演示时宁可名字长一点，也别让大屏上出现第二个同名患者
        return composeTriple(r, gender, birthYear);
    }

    /** 强制三字名：跳过单字名分支，用「姓 + 双字名」拼，撞字时重抽第二字。 */
    private static String composeTriple(Random r, int gender, int birthYear) {
        String surname = SURNAMES[pick(r, SURNAME_WEIGHTS)];
        NamePool pool = NamePool.of(birthYear, gender);
        String first = pool.prefix()[r.nextInt(pool.prefix().length)];
        String last = pool.suffix()[r.nextInt(pool.suffix().length)];
        for (int i = 0; i < 3 && first.equals(last); i++) {
            last = pool.suffix()[r.nextInt(pool.suffix().length)];
        }
        return surname + first + last;
    }

    private static String composeName(Random r, int gender, int birthYear) {
        String surname = SURNAMES[pick(r, SURNAME_WEIGHTS)];
        NamePool pool = NamePool.of(birthYear, gender);
        // 单字名的比例按年代走：老一辈单字名多，00 后基本是双字名
        if (r.nextInt(100) < pool.singlePercent()) {
            return surname + pool.single()[r.nextInt(pool.single().length)];
        }
        String first = pool.prefix()[r.nextInt(pool.prefix().length)];
        String last = pool.suffix()[r.nextInt(pool.suffix().length)];
        // 撞字的名字（张伟伟）不像真名，第二个字重抽一次
        for (int i = 0; i < 3 && first.equals(last); i++) {
            last = pool.suffix()[r.nextInt(pool.suffix().length)];
        }
        return surname + first + last;
    }

    /** 名字三组池子按出生年代取；单字名比例也跟着年代给。 */
    private record NamePool(String[] single, String[] prefix, String[] suffix, int singlePercent) {
        static NamePool of(int birthYear, int gender) {
            boolean male = gender == 1;
            if (birthYear < 1975) {
                return male
                        ? new NamePool(OLD_M_SINGLE, OLD_M_PREFIX, OLD_M_SUFFIX, 26)
                        : new NamePool(OLD_F_SINGLE, OLD_F_PREFIX, OLD_F_SUFFIX, 26);
            }
            if (birthYear < 1995) {
                return male
                        ? new NamePool(MID_M_SINGLE, MID_M_PREFIX, MID_M_SUFFIX, 16)
                        : new NamePool(MID_F_SINGLE, MID_F_PREFIX, MID_F_SUFFIX, 16);
            }
            return male
                    ? new NamePool(NEW_M_SINGLE, NEW_M_PREFIX, NEW_M_SUFFIX, 6)
                    : new NamePool(NEW_F_SINGLE, NEW_F_PREFIX, NEW_F_SUFFIX, 6);
        }
    }

    /**
     * 造一个校验位正确的员工身份证号（在职年龄 25~60 岁，长沙岳麓区划）。
     *
     * <p>HIS 的员工建档接口把身份证号改成了必填（新增必填、编辑不许清空），
     * 造人脚本不带上证件号直接 400，所以人事/护士补员/医技建号三处统一走这里，
     * 生日与第 17 位奇偶都跟性别对齐，不是随手拼的 18 位数字。
     */
    public static String idCardForStaff(int gender) {
        Random r = ThreadLocalRandom.current();
        LocalDate birth = LocalDate.now().minusYears(25 + r.nextInt(36)).minusDays(r.nextInt(365));
        return idCard(r, birth, gender == 0 ? 1 : gender, "430104");
    }

    /** 18 位：6 位区划 + 8 位生日 + 3 位顺序（第 17 位奇偶跟性别）+ 1 位校验。 */
    private static String idCard(Random r, LocalDate birth, int gender, String areaCode) {        StringBuilder sb = new StringBuilder(18)
                .append(areaCode)
                .append(String.format("%04d%02d%02d", birth.getYear(), birth.getMonthValue(), birth.getDayOfMonth()));
        // 顺序码前两位随意，第 17 位（末位顺序码）男奇女偶——这是身份证的硬规则，反了就是假数据
        int pair = r.nextInt(100);
        int parity = gender == 1 ? 2 * r.nextInt(5) + 1 : 2 * r.nextInt(5);
        sb.append(String.format("%02d", pair)).append(parity);
        int sum = 0;
        for (int i = 0; i < 17; i++) {
            sum += (sb.charAt(i) - '0') * ID_WEIGHTS[i];
        }
        sb.append(ID_CHECK[sum % 11]);
        return sb.toString();
    }

    private static String phone(Random r) {
        StringBuilder sb = new StringBuilder(PHONE_PREFIX[r.nextInt(PHONE_PREFIX.length)]);
        for (int i = 0; i < 8; i++) {
            sb.append(r.nextInt(10));
        }
        return sb.toString();
    }

    private static int maritalStatus(Random r, LocalDate birth) {
        int age = LocalDate.now().getYear() - birth.getYear();
        if (age < 22) {
            return 0;
        }
        int hit = r.nextInt(100);
        if (age >= 70) {
            // 这个年纪的人几乎都成过家，丧偶比例明显上升；「七十多岁未婚」是极少数
            if (hit < 8) {
                return 0;
            }
            if (hit < 66) {
                return 1;
            }
            return hit < 74 ? 2 : 3;
        }
        if (hit < 62) {
            return 1;
        }
        if (hit < 88) {
            return 0;
        }
        return hit < 96 ? 2 : 3;
    }

    private static String occupation(Random r, LocalDate birth) {
        int age = LocalDate.now().getYear() - birth.getYear();
        if (age < 6) {
            return "儿童";
        }
        if (age < 18) {
            return "学生";
        }
        if (age >= 60) {
            return "退休";
        }
        return OCCUPATIONS[r.nextInt(OCCUPATIONS.length)];
    }

    /** 区县决定身份证前 6 位，也决定住址落在哪个省市区县。 */
    private static Region region(Random r) {
        int bucket = pick(r, REGION_WEIGHTS);
        List<Region> list = REGION_BUCKETS[bucket];
        return list.get(r.nextInt(list.size()));
    }

    /** 市区住到「路 + 号 + 小区 + 楼栋」，县城还会有一半落在乡镇村里。 */
    private static String address(Random r, Region region) {
        StringBuilder sb = new StringBuilder(region.fullName());
        boolean urban = region.county().endsWith("区");
        if (urban || r.nextInt(100) < 55) {
            sb.append(STREETS[r.nextInt(STREETS.length)]).append(r.nextInt(300) + 1).append("号");
            if (r.nextInt(100) < 60) {
                sb.append(COMMUNITY_PREFIX[r.nextInt(COMMUNITY_PREFIX.length)])
                        .append(COMMUNITY_SUFFIX[r.nextInt(COMMUNITY_SUFFIX.length)]);
                if (r.nextInt(100) < 75) {
                    sb.append(r.nextInt(18) + 1).append("栋")
                            .append(r.nextInt(4) + 1).append("单元")
                            .append(String.format("%d%02d室", r.nextInt(18) + 1, r.nextInt(4) + 1));
                }
            }
        } else {
            sb.append(TOWNS[r.nextInt(TOWNS.length)])
                    .append(VILLAGE_SURNAMES[r.nextInt(VILLAGE_SURNAMES.length)])
                    .append(VILLAGE_FORMS[r.nextInt(VILLAGE_FORMS.length)])
                    .append(r.nextInt(12) + 1).append("组")
                    .append(r.nextInt(60) + 1).append("号");
        }
        return sb.toString();
    }

    private static int pick(Random r, int[] weights) {
        int total = 0;
        for (int w : weights) {
            total += w;
        }
        int hit = r.nextInt(total);
        for (int i = 0; i < weights.length; i++) {
            hit -= weights[i];
            if (hit < 0) {
                return i;
            }
        }
        return 0;
    }

    @SuppressWarnings("unchecked")
    private static List<Region>[] castBuckets() {
        return new List[]{RegionTable.CHANGSHA, RegionTable.HUNAN, RegionTable.HUBEI,
                RegionTable.MIGRANT, RegionTable.OTHER};
    }
}
