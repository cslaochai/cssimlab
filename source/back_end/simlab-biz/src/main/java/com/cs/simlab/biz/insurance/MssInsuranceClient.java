package com.cs.simlab.biz.insurance;

import com.cs.simlab.common.util.SimRand;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import com.cs.simlab.biz.auth.Sm2Encryptor;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 医保局端（CSMIS）参保开户，兼一个内存台账给看板看。
 *
 * <p>HIS 只存费别和医保号，个人账户余额在医保局端，所以「给患者建医保账户」这件事
 * 只能落在医保侧：先参保登记（同时开个账），再回写 HIS 的费别/医保号。
 * 之后 HIS 挂号、收费走 2301 时，医保侧才认这个人、才扣得动个账。
 *
 * <p>参保查询（/insure/person/query）要求国密报文信封，这里改用管理端 listPage 判断是否已参保，
 * 避免为了一个「在不在」去铺整套 SM2/SM4 网关加密。
 *
 * <p>险种分布（与 HIS MedicalInsuranceTypeEnum 码值一致）：
 * 医保侧参保者按配置随机拆成 城镇职工医保(2) / 城乡居民医保(3) / 公费医疗(4) / 商业医疗保险(0)，
 * 未抽中参保的按自费（不建档、不返回费别）。
 */
public class MssInsuranceClient {

    private static final Logger log = LoggerFactory.getLogger(MssInsuranceClient.class);
    private static final String EMPLOYEE = "城镇职工医保";
    private static final String RESIDENT = "城乡居民医保";
    private static final String FREE_MEDICAL = "公费医疗";
    private static final String COMMERCIAL = "商业医疗保险";
    private static final long TOKEN_TTL_MS = 30 * 60 * 1000L;
    private static final long TOTAL_TTL_MS = 30 * 1000L;
    private static final int RECENT_LIMIT = 30;
    private static final DateTimeFormatter HHMMSS = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final BizSimProperties.Insurance cfg;
    private final JsonHttp http;
    private volatile String token;
    private volatile long tokenAt;
    private volatile long totalCache;
    private volatile long totalAt;

    /** 看板台账：进程内最近 30 笔开户，不做持久化——造数进程重启就该从零算。 */
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    private int enrolled;
    private int failed;
    private int employeeCount;
    private int residentCount;
    private int freeMedicalCount;
    private int commercialCount;
    private BigDecimal balanceSum = BigDecimal.ZERO;
    private String lastError = "";
    private String lastAt = "";

    public MssInsuranceClient(BizSimProperties.Insurance cfg) {
        this.cfg = cfg;
        this.http = new JsonHttp(cfg.getBaseUrl());
    }

    /**
     * 确保这个人在医保侧有参保档案。
     *
     * @return HIS 的费别名（城镇职工医保/城乡居民医保/公费医疗/商业医疗保险）；未抽中参保或医保侧不可用时返回 null，调用方按自费造
     */
    public String ensureInsured(String idCard, String name, int gender, int age) {
        return ensureInsured(idCard, name, gender, age, false);
    }

    /**
     * @param forceEnroll true = 跳过参保概率随机，强制走开户（专用开户入口用）；
     *                    false = 按 insuredRatio 随机，未抽中按自费建档
     */
    public synchronized String ensureInsured(String idCard, String name, int gender, int age, boolean forceEnroll) {
        if (!cfg.isEnabled() || idCard == null || idCard.isBlank() || name == null) {
            return null;
        }
        String t = token();
        if (t == null) {
            return miss(idCard, name, "医保局端登录失败");
        }
        try {
            JsonNode exist = findPerson(t, idCard);
            if (exist != null) {
                String type = typeName(exist.path("insuranceType").asText(""));
                if (type.isEmpty()) {
                    // 历史档案险种码不在口径内：不返回空费别，按自费处理
                    return selfPay(idCard, name);
                }
                record(idCard, name, type, decimal(exist.path("accountBalance")), "已有档案", true, false);
                return type;
            }
            // 新患者按参保概率随机：未抽中的按自费建档，不在医保侧开户，也不计入开户失败。
            if (!forceEnroll && SimRand.r().nextDouble() >= cfg.getInsuredRatio()) {
                return selfPay(idCard, name);
            }
            // 已决定参保：在 4 类险种里随机拆分（商业/公费/职工/居民）
            String insuranceType = pickInsuranceCode(age);
            boolean employee = "2".equals(insuranceType);
            boolean freeMedical = "4".equals(insuranceType);
            BigDecimal balance = employee
                    ? BigDecimal.valueOf(SimRand.r().nextInt(
                            cfg.getEmployeeAccountMin(), cfg.getEmployeeAccountMax() + 1))
                    : BigDecimal.ZERO;
            ObjectNode body = http.mapper().createObjectNode();
            body.put("idCard", idCard);
            body.put("insuranceNo", idCard);
            body.put("name", name);
            body.put("gender", String.valueOf(gender));
            body.put("insuranceType", insuranceType);
            body.put("personStatus", 1);
            body.put("accountBalance", balance);
            body.put("region", cfg.getRegion());
            body.put("statusRemark", "SimLab 仿真患者同步开户");
            // 参保档案的其余必填项：医保局端不再替经办补，缺了参保人管理里就是一片「—」
            body.put("birthDate", birthOf(idCard));
            body.put("personType", personType(employee || freeMedical, age));
            body.put("insuredDate", java.time.LocalDate.now().toString());
            body.put("unitName", unitName(insuranceType, employee, age));
            body.put("payBase", employee
                    ? BigDecimal.valueOf(SimRand.r().nextInt(62, 159) * 100L)
                    : BigDecimal.ZERO);
            body.put("payMonths", employee
                    ? 12 + SimRand.r().nextInt(168)
                    : SimRand.r().nextInt(36));
            body.put("treatStatus", 1);
            CallResult saved = http.post("/insure/person/save", t, body.toString());
            if (saved.bizCode() != 200) {
                log.warn("参保登记失败 {} {}：{}", idCard, name, saved.message());
                return miss(idCard, name, saved.message());
            }
            String type = typeName(insuranceType);
            record(idCard, name, type, balance, "新开户", true, false);
            return type;
        } catch (Exception e) {
            // 医保侧挂了不能把门诊链路带死，按自费继续跑，日志里能看出是哪一步没成
            log.warn("参保登记异常 {} {}：{}", idCard, name, e.getMessage());
            return miss(idCard, name, e.getMessage());
        }
    }

    /**
     * 已决定参保的人群里随机抽险种码：商业医疗保险(0) / 公费医疗(4) / 城镇职工医保(2) / 城乡居民医保(3)。
     * 比例均来自配置；两者之和超出 1 时截断，剩余份额仍归职工/居民。
     */
    private String pickInsuranceCode(int age) {
        double roll = SimRand.r().nextDouble();
        double commercial = Math.max(0, cfg.getCommercialRatio());
        double freeMedical = Math.max(0, cfg.getFreeMedicalRatio());
        if (roll < commercial) {
            return "0";
        }
        if (roll < commercial + freeMedical) {
            return "4";
        }
        boolean employee = age >= 18 && (age >= 60 || SimRand.r().nextDouble() < cfg.getEmployeeRatio());
        return employee ? "2" : "3";
    }

    /** 看板数据：今日开户、险种分布、个账合计、最近开户明细。 */
    public synchronized Map<String, Object> board() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", cfg.isEnabled());
        out.put("baseUrl", cfg.getBaseUrl());
        out.put("enrolled", enrolled);
        out.put("failed", failed);
        out.put("employee", employeeCount);
        out.put("resident", residentCount);
        out.put("freeMedical", freeMedicalCount);
        out.put("commercial", commercialCount);
        out.put("balanceSum", balanceSum);
        out.put("lastAt", lastAt);
        out.put("lastError", lastError);
        out.put("totalInsured", totalInsured());
        out.put("recent", new ArrayList<>(recent));
        return out;
    }

    /** 医保在册参保人数（csmis 管理端总数，30 秒缓存，别让看板每 2 秒打一次库）。 */
    public long totalInsured() {
        long now = System.currentTimeMillis();
        if (now - totalAt < TOTAL_TTL_MS) {
            return totalCache;
        }
        String t = token();
        if (t == null) {
            return totalCache;
        }
        CallResult r = http.get("/insure/person/listPage?pageNum=1&pageSize=1", t);
        if (r.bizCode() == 200) {
            totalCache = r.data().path("total").asLong(0);
            totalAt = now;
        }
        return totalCache;
    }

    /** 医保侧是否已有这个人；已存在时返回档案（含险种、个账余额）。 */
    private JsonNode findPerson(String t, String idCard) {
        CallResult r = http.get("/insure/person/listPage?pageNum=1&pageSize=5&keyword="
                + java.net.URLEncoder.encode(idCard, java.nio.charset.StandardCharsets.UTF_8), t);
        if (r.bizCode() != 200) {
            return null;
        }
        for (JsonNode row : r.data().path("records")) {
            if (idCard.equals(row.path("idCard").asText(""))) {
                return row;
            }
        }
        return null;
    }

    private String miss(String idCard, String name, String why) {
        record(idCard, name, "", BigDecimal.ZERO, "失败：" + why, false, true);
        return null;
    }

    /** 随机未抽中参保：按自费建档，台账留痕但不计入开户失败。 */
    private String selfPay(String idCard, String name) {
        record(idCard, name, "", BigDecimal.ZERO, "随机自费，未参保", false, false);
        return null;
    }

    private void record(String idCard, String name, String type, BigDecimal balance, String note,
                        boolean ok, boolean failure) {
        lastAt = LocalTime.now().format(HHMMSS);
        if (ok) {
            enrolled++;
            if (EMPLOYEE.equals(type)) {
                employeeCount++;
            } else if (RESIDENT.equals(type)) {
                residentCount++;
            } else if (FREE_MEDICAL.equals(type)) {
                freeMedicalCount++;
            } else if (COMMERCIAL.equals(type)) {
                commercialCount++;
            }
            balanceSum = balanceSum.add(balance == null ? BigDecimal.ZERO : balance);
        } else if (failure) {
            failed++;
            lastError = note;
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("time", lastAt);
        row.put("name", name);
        row.put("idCard", mask(idCard));
        row.put("insuranceType", type);
        row.put("balance", balance);
        row.put("note", note);
        row.put("ok", ok);
        row.put("selfPay", !ok && !failure);
        recent.addFirst(row);
        while (recent.size() > RECENT_LIMIT) {
            recent.removeLast();
        }
    }

    /** 人员类别：职工(含公费)按 60 岁分在职/退休，居民/商业按年龄分成年/学生/儿童（与医保局端口径一致） */
    private String personType(boolean employee, int age) {
        if (employee) {
            return age >= 60 ? "12" : "11";
        }
        if (age < 7) {
            return "33";
        }
        return age < 23 ? "32" : "31";
    }

    /** 参保单位：职工落一家仿真单位，居民落学校/幼儿园/社区，公费落机关事业单位，商业落保险公司 */
    private String unitName(String insuranceType, boolean employee, int age) {
        String[] employers = {
                "长沙麓康医疗科技有限公司", "湖南湘江智能装备有限公司", "长沙城投建设集团有限公司",
                "湖南中联重科股份有限公司", "长沙银行股份有限公司", "长沙市轨道交通集团有限公司",
                "湖南大学", "中南大学湘雅医院",
        };
        String[] schools = {"长沙市雅礼中学", "湖南师范大学附属中学", "长沙市长郡中学"};
        String[] communities = {"岳麓区麓谷社区", "雨花区侯家塘社区", "芙蓉区五里牌社区", "天心区坡子街社区"};
        String[] publicUnits = {"长沙市财政局", "长沙市卫生健康委员会", "长沙市机关事务管理局", "湖南大学"};
        String[] insurers = {"中国人寿保险股份有限公司长沙分公司", "中国平安财产保险股份有限公司湖南分公司",
                "中国太平洋人寿保险股份有限公司长沙中心支公司"};
        Random rnd = SimRand.r();
        if ("4".equals(insuranceType)) {
            return publicUnits[rnd.nextInt(publicUnits.length)];
        }
        if ("0".equals(insuranceType)) {
            return insurers[rnd.nextInt(insurers.length)];
        }
        if (employee) {
            return employers[rnd.nextInt(employers.length)];
        }
        if (age < 7) {
            return "岳麓区第一幼儿园";
        }
        if (age < 23) {
            return schools[rnd.nextInt(schools.length)];
        }
        return communities[rnd.nextInt(communities.length)];
    }

    /** 身份证第 7~14 位是出生日期，取不到就返回当天 */
    private String birthOf(String idCard) {
        if (idCard == null || idCard.length() != 18) {
            return java.time.LocalDate.now().toString();
        }
        return idCard.substring(6, 10) + "-" + idCard.substring(10, 12) + "-" + idCard.substring(12, 14);
    }

    private String mask(String idCard) {
        if (idCard == null || idCard.length() < 10) {
            return idCard;
        }
        return idCard.substring(0, 6) + "********" + idCard.substring(idCard.length() - 4);
    }

    private BigDecimal decimal(JsonNode node) {
        return node == null || node.isMissingNode() || node.isNull()
                ? BigDecimal.ZERO : new BigDecimal(node.asText("0"));
    }

    /** 险种码 → HIS 费别名：2-城镇职工医保 3-城乡居民医保 4-公费医疗 0-商业医疗保险 */
    private String typeName(String code) {
        return switch (code) {
            case "2" -> EMPLOYEE;
            case "3" -> RESIDENT;
            case "4" -> FREE_MEDICAL;
            case "0" -> COMMERCIAL;
            default -> "";
        };
    }

    private String token() {
        if (token != null && System.currentTimeMillis() - tokenAt < TOKEN_TTL_MS) {
            return token;
        }
        try {
            CallResult pk = http.get("/auth/publicKey", null);
            if (pk.bizCode() != 200) {
                return null;
            }
            String publicKey = pk.data().path("publicKey").asText("");
            ObjectNode login = http.mapper().createObjectNode();
            login.put("username", cfg.getUsername());
            login.put("password", Sm2Encryptor.encryptHex(cfg.getPassword(), publicKey));
            CallResult r = http.post("/auth/login", null, login.toString());
            if (r.bizCode() != 200) {
                log.warn("医保局端登录失败：{}", r.message());
                return null;
            }
            token = r.data().path("token").asText("");
            tokenAt = System.currentTimeMillis();
            return token;
        } catch (Exception e) {
            log.warn("医保局端登录异常：{}", e.getMessage());
            return null;
        }
    }
}