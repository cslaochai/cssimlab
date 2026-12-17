package com.cs.simlab.web;

import java.util.Random;
import com.cs.simlab.common.util.SimRand;

import java.util.Random;
import com.cs.simlab.biz.config.BizSimProperties;
import java.util.Random;
import com.cs.simlab.common.http.CallResult;
import java.util.Random;
import com.cs.simlab.common.http.JsonHttp;
import java.util.Random;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Random;
import jakarta.annotation.PreDestroy;
import java.util.Random;
import org.slf4j.Logger;
import java.util.Random;
import org.slf4j.LoggerFactory;
import java.util.Random;
import org.springframework.stereotype.Service;

import java.util.Random;
import java.time.LocalDateTime;
import java.util.Random;
import java.util.LinkedHashMap;
import java.util.Random;
import java.util.List;
import java.util.Random;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 商户准入：仿真器扮演运营专员，按节奏往 chaipay 进件。
 *
 * <p>和收单流量是两件事：收单流量是「已有商户在收款」，这里是「又有新商户进来」。
 * 走运营台的 {@code POST /api/merchants}，跟人工在商户管理页点「新增商户」同一条链路——
 * 商户号由平台按国家号段发，落库后商户管理首屏（创建时间倒序）立刻能看到新进件。
 *
 * <p>为什么不直接往库里塞：准入本身是运营动作，绕开接口就绕开了发号、状态与后续的
 * 结算卡、费率变更流程。仿真器只负责扮演运营这个岗位，剩下的事让平台自己做。
 *
 * <p>随机维度：国家/地区（38 个走廊全覆盖，国内与北美加权）、城市、商户名、行业 MCC、
 * 费率（行业基准 ± 20bps）、固定费（按结算币种最小单位）、风控等级。
 */
@Service
public class MerchantOnboardService {

    private static final Logger log = LoggerFactory.getLogger(MerchantOnboardService.class);

    /** 一条市场配方：中文名（写在商户名后缀里）、结算币种、城市池。 */
    private record Market(String name, String currency, String[] cities) {
    }

    /** 一条行业配方：MCC、费率基准（万分比）、名称里的行业词。 */
    private record Industry(String mcc, int baseFee, String[] words) {
    }

    /** 38 个走廊全覆盖；城市池取该国常见城市，国内铺得最开。 */
    private static final Map<String, Market> MARKETS = new LinkedHashMap<>();

    static {
        MARKETS.put("CN", new Market("中国", "CNY", new String[]{
                "北京", "上海", "广州", "深圳", "杭州", "成都", "重庆", "武汉", "南京", "苏州",
                "西安", "天津", "长沙", "郑州", "青岛", "宁波", "厦门", "福州", "合肥", "济南",
                "昆明", "大连", "沈阳", "哈尔滨", "南昌", "贵阳", "南宁", "无锡", "佛山", "东莞"}));
        MARKETS.put("US", new Market("美国", "USD", new String[]{
                "纽约", "洛杉矶", "旧金山", "西雅图", "芝加哥", "波士顿", "休斯顿", "达拉斯", "迈阿密", "丹佛"}));
        MARKETS.put("JP", new Market("日本", "JPY", new String[]{
                "东京", "大阪", "名古屋", "横滨", "京都", "神户", "福冈", "札幌"}));
        MARKETS.put("SG", new Market("新加坡", "SGD", new String[]{
                "新加坡", "狮城", "裕廊", "乌节", "滨海湾", "樟宜"}));
        MARKETS.put("GB", new Market("英国", "GBP", new String[]{
                "伦敦", "曼彻斯特", "爱丁堡", "伯明翰", "利物浦", "格拉斯哥", "利兹"}));
        MARKETS.put("DE", new Market("德国", "EUR", new String[]{
                "柏林", "慕尼黑", "汉堡", "法兰克福", "科隆", "斯图加特", "莱比锡"}));
        MARKETS.put("HK", new Market("中国香港", "HKD", new String[]{
                "香港", "维港", "铜锣湾", "旺角", "尖沙咀", "中环", "观塘", "沙田"}));
        MARKETS.put("FR", new Market("法国", "EUR", new String[]{
                "巴黎", "里昂", "马赛", "图卢兹", "尼斯", "波尔多", "里尔"}));
        MARKETS.put("KR", new Market("韩国", "KRW", new String[]{
                "首尔", "釜山", "仁川", "大邱", "光州", "大田", "水原"}));
        MARKETS.put("AU", new Market("澳大利亚", "AUD", new String[]{
                "悉尼", "墨尔本", "布里斯班", "珀斯", "阿德莱德", "堪培拉"}));
        MARKETS.put("BR", new Market("巴西", "BRL", new String[]{
                "圣保罗", "里约热内卢", "巴西利亚", "库里蒂巴", "阿雷格里港"}));
        MARKETS.put("CA", new Market("加拿大", "CAD", new String[]{
                "多伦多", "温哥华", "蒙特利尔", "卡尔加里", "渥太华", "埃德蒙顿"}));
        MARKETS.put("NL", new Market("荷兰", "EUR", new String[]{
                "阿姆斯特丹", "鹿特丹", "海牙", "乌得勒支", "埃因霍温"}));
        MARKETS.put("ID", new Market("印度尼西亚", "IDR", new String[]{
                "雅加达", "泗水", "万隆", "棉兰", "巴厘岛"}));
        MARKETS.put("ES", new Market("西班牙", "EUR", new String[]{
                "马德里", "巴塞罗那", "瓦伦西亚", "塞维利亚", "毕尔巴鄂"}));
        MARKETS.put("IT", new Market("意大利", "EUR", new String[]{
                "罗马", "米兰", "佛罗伦萨", "都灵", "那不勒斯", "威尼斯"}));
        MARKETS.put("TH", new Market("泰国", "THB", new String[]{
                "曼谷", "清迈", "普吉", "芭提雅", "合艾"}));
        MARKETS.put("MY", new Market("马来西亚", "MYR", new String[]{
                "吉隆坡", "槟城", "新山", "马六甲", "怡保"}));
        MARKETS.put("IN", new Market("印度", "INR", new String[]{
                "孟买", "新德里", "班加罗尔", "金奈", "海得拉巴", "浦那"}));
        MARKETS.put("PH", new Market("菲律宾", "PHP", new String[]{
                "马尼拉", "宿务", "达沃", "奎松", "碧瑶"}));
        MARKETS.put("VN", new Market("越南", "VND", new String[]{
                "胡志明市", "河内", "西贡", "岘港", "海防"}));
        MARKETS.put("AE", new Market("阿联酋", "AED", new String[]{
                "迪拜", "阿布扎比", "沙迦", "阿治曼", "拉斯海马"}));
        MARKETS.put("MX", new Market("墨西哥", "MXN", new String[]{
                "墨西哥城", "瓜达拉哈拉", "蒙特雷", "蒂华纳", "坎昆"}));
        MARKETS.put("TW", new Market("中国台湾", "TWD", new String[]{
                "台北", "台中", "高雄", "台南", "新北", "新竹"}));
        MARKETS.put("PT", new Market("葡萄牙", "EUR", new String[]{
                "里斯本", "波尔图", "科英布拉", "布拉加"}));
        MARKETS.put("SA", new Market("沙特阿拉伯", "SAR", new String[]{
                "利雅得", "吉达", "达曼", "麦加", "麦地那"}));
        MARKETS.put("BE", new Market("比利时", "EUR", new String[]{
                "布鲁塞尔", "安特卫普", "根特", "布鲁日", "列日"}));
        MARKETS.put("IE", new Market("爱尔兰", "EUR", new String[]{
                "都柏林", "科克", "戈尔韦", "利默里克"}));
        MARKETS.put("PL", new Market("波兰", "PLN", new String[]{
                "华沙", "克拉科夫", "罗兹", "弗罗茨瓦夫", "格但斯克"}));
        MARKETS.put("SE", new Market("瑞典", "SEK", new String[]{
                "斯德哥尔摩", "哥德堡", "马尔默", "乌普萨拉"}));
        MARKETS.put("TR", new Market("土耳其", "TRY", new String[]{
                "伊斯坦布尔", "安卡拉", "伊兹密尔", "安塔利亚", "布尔萨"}));
        MARKETS.put("AT", new Market("奥地利", "EUR", new String[]{
                "维也纳", "萨尔茨堡", "格拉茨", "林茨", "因斯布鲁克"}));
        MARKETS.put("ZA", new Market("南非", "ZAR", new String[]{
                "约翰内斯堡", "开普敦", "德班", "比勒陀利亚"}));
        MARKETS.put("FI", new Market("芬兰", "EUR", new String[]{
                "赫尔辛基", "坦佩雷", "图尔库", "奥卢"}));
        MARKETS.put("CH", new Market("瑞士", "CHF", new String[]{
                "苏黎世", "日内瓦", "巴塞尔", "伯尔尼", "洛桑"}));
        MARKETS.put("GR", new Market("希腊", "EUR", new String[]{
                "雅典", "塞萨洛尼基", "比雷埃夫斯", "伊拉克利翁"}));
        MARKETS.put("NO", new Market("挪威", "NOK", new String[]{
                "奥斯陆", "卑尔根", "特隆赫姆", "斯塔万格"}));
        MARKETS.put("DK", new Market("丹麦", "DKK", new String[]{
                "哥本哈根", "奥胡斯", "欧登塞", "奥尔堡"}));
    }

    /** 行业配方：MCC 与费率基准共用一张表，避免进件时两个参数对不上。 */
    private static final List<Industry> INDUSTRIES = List.of(
            new Industry("4121", 245, new String[]{"出行服务", "网约车服务", "租车服务"}),
            new Industry("4722", 290, new String[]{"旅行服务", "定制旅行", "旅行社"}),
            new Industry("4814", 215, new String[]{"通信服务", "网络服务", "电信营业厅"}),
            new Industry("5045", 220, new String[]{"出口贸易", "信息技术", "商贸"}),
            new Industry("5085", 235, new String[]{"工业配件", "五金机电", "工业用品"}),
            new Industry("5311", 195, new String[]{"免税零售", "百货商店", "购物中心"}),
            new Industry("5411", 260, new String[]{"生鲜超市", "社区超市", "便利超市"}),
            new Industry("5651", 255, new String[]{"潮流服饰", "服饰集合", "时装"}),
            new Industry("5661", 250, new String[]{"鞋履", "运动鞋店", "皮鞋行"}),
            new Industry("5691", 300, new String[]{"买手集合店", "买手店", "精品买手店"}),
            new Industry("5712", 275, new String[]{"家居", "家居生活馆", "家具城"}),
            new Industry("5722", 205, new String[]{"家电", "家电量贩", "电器城"}),
            new Industry("5732", 210, new String[]{"消费电子", "数码", "电子产品"}),
            new Industry("5734", 190, new String[]{"云服务", "软件科技", "数字内容"}),
            new Industry("5812", 310, new String[]{"餐饮", "中餐厅", "餐饮连锁"}),
            new Industry("5814", 285, new String[]{"快餐", "简餐", "咖啡简餐"}),
            new Industry("5815", 230, new String[]{"数字媒体", "影音娱乐", "内容平台"}),
            new Industry("5912", 275, new String[]{"药房", "跨境药房", "大药房"}),
            new Industry("5941", 250, new String[]{"户外装备", "户外用品", "运动户外"}),
            new Industry("5942", 250, new String[]{"图书文具", "书店", "文创文具"}),
            new Industry("5944", 265, new String[]{"珠宝钟表", "腕表行", "珠宝"}),
            new Industry("5977", 265, new String[]{"美妆集合", "美妆", "化妆品"}),
            new Industry("5992", 260, new String[]{"生鲜食品", "食品商行", "进口食品"}),
            new Industry("5995", 245, new String[]{"宠物用品", "宠物生活馆", "宠物用品店"}),
            new Industry("5999", 250, new String[]{"百货商店", "跨境直邮", "精品百货"}),
            new Industry("7011", 280, new String[]{"酒店", "度假酒店", "精品酒店"}),
            new Industry("7311", 225, new String[]{"数字广告", "传媒", "广告传媒"}),
            new Industry("7372", 185, new String[]{"支付科技", "软件科技", "数据服务"}),
            new Industry("7995", 350, new String[]{"娱乐城", "娱乐场", "休闲会所"}),
            new Industry("7997", 255, new String[]{"健身中心", "体育俱乐部", "瑜伽馆"}),
            new Industry("8011", 320, new String[]{"医疗美容", "门诊部", "口腔诊所"}),
            new Industry("8062", 300, new String[]{"医院", "综合医院", "医疗中心"}),
            new Industry("8299", 305, new String[]{"在线教育", "培训中心", "职业技能学校"})
    );

    /** 品牌词：两字为主，和铺底商户的命名习惯保持一致，避免一眼看出是随机串。 */
    private static final String[] BRANDS = {
            "云上", "南风", "溪川", "乔木", "云栖", "井格", "石上", "西窗", "星野", "木叶",
            "山河", "望海", "鹿鸣", "霜桥", "极光", "春江", "万象", "木石", "空谷", "知野",
            "微光", "澜山", "长河", "九章", "晨光", "山海", "晴川", "北岸", "流苏", "沙洲",
            "天青", "松间", "青禾", "白鹭", "长风", "远山", "清溪", "东篱", "半夏", "初雪",
            "流萤", "若水", "拾光", "锦书", "云帆", "星海", "听雨", "疏影", "归屿", "竹里",
            "栖迟", "野渡", "桑野", "漱石", "枕流", "映月", "北辰", "秋池", "寒山", "江雪"
    };

    /** 门店后缀：多数进件是单体店，带后缀的是分店/旗舰店这类形态。 */
    private static final String[] SUFFIXES = {"", "", "", "", "分店", "旗舰店", "概念店", "体验店", "精品店"};

    private final BizSimProperties props;
    private final JsonHttp http;
    /** 运营台进件要 JWT，且走 merchant:create 权限点。 */
    private final ChaipayConsoleSession session;

    private final AtomicLong created = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private volatile LocalDateTime lastOnboardAt;
    private volatile String lastError;

    public MerchantOnboardService(BizSimProperties props) {
        this.props = props;
        BizSimProperties.MerchantOnboard cfg = props.getMerchantOnboard();
        this.http = cfg.isEnabled() ? new JsonHttp(cfg.getBaseUrl()) : null;
        this.session = http == null ? null : new ChaipayConsoleSession(http, cfg.getUsername(), cfg.getPassword());
    }

    public boolean enabled() {
        return http != null;
    }

    /**
     * 进一家商户。
     *
     * @return {@code code=200} 表示进件成功，其余带上失败原因；失败只记日志，下个节拍接着试
     */
    public Map<String, Object> onboardOnce() {
        Map<String, Object> r = new LinkedHashMap<>();
        if (!enabled()) {
            r.put("code", 503);
            r.put("message", "商户准入仿真未启用（cs-sim.merchant-onboard.enabled=false）");
            return r;
        }
        ObjectNode body = buildApplication();
        CallResult resp;
        try {
            resp = authed("/api/merchants", body.toString());
        } catch (Exception e) {
            failed.incrementAndGet();
            lastError = e.getMessage();
            log.warn("商户进件未成功：{}", e.getMessage());
            r.put("code", 500);
            r.put("message", e.getMessage());
            return r;
        }
        if (!resp.transportOk()) {
            failed.incrementAndGet();
            lastError = resp.message();
            r.put("code", 502);
            r.put("message", "chaipay 连不上：" + resp.message());
            return r;
        }
        if (resp.bizCode() != 200) {
            failed.incrementAndGet();
            lastError = resp.message();
            log.info("商户进件被拒：{} {}（MCC {}）", body.path("name").asText(), resp.message(), body.path("mcc").asText());
            r.put("code", resp.bizCode());
            r.put("message", resp.message());
            return r;
        }
        String merchantNo = resp.data().path("merchantNo").asText("");
        created.incrementAndGet();
        lastOnboardAt = LocalDateTime.now();
        log.info("商户已进件：{} {}（{} / MCC {} / {}bps）", merchantNo,
                body.path("name").asText(), body.path("country").asText(),
                body.path("mcc").asText(), body.path("feeRateBps").asInt());
        r.put("code", 200);
        r.put("merchantNo", merchantNo);
        r.put("name", body.path("name").asText());
        r.put("country", body.path("country").asText());
        return r;
    }

    /** 进件统计：给看板与排查用，进程内的累计值，不落库。 */
    public Map<String, Object> status() {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("enabled", enabled());
        s.put("perHour", props.getMerchantOnboard().getPerHour());
        s.put("created", created.get());
        s.put("failed", failed.get());
        s.put("lastOnboardAt", lastOnboardAt);
        s.put("lastError", lastError);
        return s;
    }

    /**
     * 造一条进件申请：名称、注册地、结算币种、行业、费率、固定费、风控等级。
     *
     * <p>费率在行业基准上抖 ±20bps，收敛在 165~355bps——和铺底商户的费率区间对齐，
     * 不造出 0.9% 这种一眼假的组合。
     */
    private ObjectNode buildApplication() {
        Random rnd = SimRand.r();
        String countryCode = pickCountry(rnd);
        Market market = MARKETS.get(countryCode);
        Industry industry = INDUSTRIES.get(rnd.nextInt(INDUSTRIES.size()));

        String name = market.cities()[rnd.nextInt(market.cities().length)]
                + BRANDS[rnd.nextInt(BRANDS.length)]
                + industry.words()[rnd.nextInt(industry.words().length)]
                + SUFFIXES[rnd.nextInt(SUFFIXES.length)]
                + "（" + market.name() + "）";
        int fee = Math.max(165, Math.min(355, industry.baseFee() + rnd.nextInt(-20, 21)));
        String risk = switch (rnd.nextInt(100)) {
            case 0, 1, 2, 3, 4, 5, 6, 7, 8 -> "HIGH";
            case 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29 -> "LOW";
            default -> "NORMAL";
        };

        ObjectNode body = http.mapper().createObjectNode();
        body.put("name", name);
        body.put("country", countryCode);
        body.put("settlementCurrency", market.currency());
        body.put("mcc", industry.mcc());
        body.put("feeRateBps", fee);
        body.put("fixedFeeMinor", fixedFee(market.currency(), rnd));
        body.put("riskLevel", risk);
        return body;
    }

    /** 国家权重：国内与北美是主力市场，其余 36 个走廊均匀铺，避免小市场被挤成空白。 */
    private static final List<String> WEIGHTED_COUNTRIES = buildWeightedCountries();

    private static List<String> buildWeightedCountries() {
        List<String> list = new java.util.ArrayList<>();
        for (String code : MARKETS.keySet()) {
            int weight = switch (code) {
                case "CN", "US" -> 3;
                case "SG", "GB", "JP", "DE", "HK" -> 2;
                default -> 1;
            };
            for (int i = 0; i < weight; i++) {
                list.add(code);
            }
        }
        return List.copyOf(list);
    }

    private static String pickCountry(Random rnd) {
        return WEIGHTED_COUNTRIES.get(rnd.nextInt(WEIGHTED_COUNTRIES.size()));
    }

    /** 固定手续费按结算币种的最小单位给：日元、韩元、印尼盾这类零小数币种要按整数档。 */
    private static long fixedFee(String currency, Random rnd) {
        return switch (currency) {
            case "JPY" -> new long[]{30, 50}[rnd.nextInt(2)];
            case "KRW" -> new long[]{300, 400, 500}[rnd.nextInt(3)];
            case "IDR" -> new long[]{1000, 2000}[rnd.nextInt(2)];
            case "VND" -> new long[]{0, 0, 5000}[rnd.nextInt(3)];
            case "TWD" -> new long[]{5, 10, 15}[rnd.nextInt(3)];
            default -> new long[]{0, 0, 25, 30, 50, 100}[rnd.nextInt(6)];
        };
    }

    /**
     * 带令牌调运营台接口；401 说明令牌过期或被踢，作废重登一次再试。
     */
    private CallResult authed(String path, String body) {
        CallResult resp = http.post(path, session.token(), body);
        if (resp.transportOk() && resp.bizCode() == 401) {
            session.invalidate();
            resp = http.post(path, session.token(), body);
        }
        return resp;
    }

    @PreDestroy
    public void close() {
        if (http != null) {
            http.close();
        }
    }
}
