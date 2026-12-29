package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.LongAdder;

/**
 * 输血闭环（血库侧 + 病区侧）：用血审批 → 配血 → 发血 → 双人核对开始输注 → 输注结束。
 *
 * <p><b>起点不造单</b>：输血申请只能由主管医师在住院医生站按患者开（写血型、指征、备血量），
 * 仿真侧不代开。这里消化 HIS 里已经存在的、还没走完的单——正好把停在「待配血」的存量单跑掉。
 *
 * <p><b>每个动作换真岗位账号</b>：审批＝医务科管理员（10036，能覆盖上级医师/科主任/医务科三档），
 * 配血与发血＝输血科（10022），输注与结束＝病区护士（10014，双人核对必须是两个不同的人）。
 * 血袋只从 HIS 的「可配血袋」清单里取，不自己编血袋号——编了就是血源不可追溯。
 *
 * <p><b>开始输注那一步的核对项不能省</b>：HIS 强制 6 项必核（腕带、血型、血袋号、配血、外观、效期），
 * 少一项直接判「双人核对不成立」，所以核对串从 HIS 的核对项清单里取，不硬编码。
 *
 * <p>全部走 HIS 真实接口（{@code /patient/inpatient/transfusionApply/*}）。
 */
@Component
public class TransfusionSimService {

    private static final Logger log = LoggerFactory.getLogger(TransfusionSimService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String BASE = "/patient/inpatient/transfusionApply";

    private final BizSimProperties props;
    private final JourneyService journey;
    private final JsonHttp http;

    private final LongAdder approved = new LongAdder();
    private final LongAdder crossmatched = new LongAdder();
    private final LongAdder issued = new LongAdder();
    private final LongAdder started = new LongAdder();
    private final LongAdder finished = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final List<String> failures = new CopyOnWriteArrayList<>();
    private final Instant startedAt = Instant.now();
    private final Map<String, Long> coolUntil = new ConcurrentHashMap<>();
    /** 已取过的可配血袋清单，避免每轮重复取。 */
    private final Map<Long, List<JsonNode>> bagCache = new ConcurrentHashMap<>();
    private volatile String checkItems;

    public TransfusionSimService(BizSimProperties props, JourneyService journey) {
        this.props = props;
        this.journey = journey;
        this.http = new JsonHttp(props.getBaseUrl());
    }

    public boolean poolReady() {
        RolePool pool = poolOrNull();
        return pool != null && !pool.all("bloodbank").isEmpty();
    }

    private RolePool poolOrNull() {
        RolePool pool = journey.pool();
        if (pool == null) {
            try {
                journey.init();
                pool = journey.pool();
            } catch (Exception e) {
                addFailure("-", "初始化岗位", e.getMessage());
                return null;
            }
        }
        return pool;
    }

    // ── 一轮 ────────────────────────────────────────────

    public synchronized Map<String, Object> sweep() {
        BizSimProperties.Transfusion cfg = props.getTransfusion();
        RolePool pool = poolOrNull();
        if (pool == null) {
            return status();
        }
        RoleSession bank = session(pool, "bloodbank");
        RoleSession approver = session(pool, "approver");
        RoleSession nurse1 = session(pool, "nurse");
        RoleSession nurse2 = session(pool, "nurse2");
        if (bank == null) {
            addFailure("-", "输血巡检", "岗位池缺少输血科（bloodbank）会话");
            return status();
        }

        // 1) 用血审批：只取 HIS 判定「这个人能审」的单（职称档由 HIS 按备血量算）
        if (approver != null) {
            int budget = Math.max(1, cfg.getMaxPerRound());
            for (JsonNode row : page(approver, "approveStatus=0&pageSize=20")) {
                if (budget <= 0) {
                    break;
                }
                long id = row.path("id").asLong(0);
                if (!row.path("canApprove").asBoolean(false) || cooled("approve:" + id)) {
                    continue;
                }
                if (approve(cfg, approver, row)) {
                    budget--;
                }
            }
        }

        // 2) 配血 → 发血：输血科的动作
        int bankBudget = Math.max(1, cfg.getMaxPerRound());
        for (JsonNode row : page(bank, "unfinishedOnly=1&pageSize=40")) {
            if (bankBudget <= 0) {
                break;
            }
            long id = row.path("id").asLong(0);
            if (row.path("canCrossmatch").asBoolean(false) && !cooled("cross:" + id)) {
                if (crossmatch(cfg, bank, row)) {
                    bankBudget--;
                }
            } else if (row.path("canIssue").asBoolean(false) && !cooled("issue:" + id)) {
                if (issue(cfg, bank, row)) {
                    bankBudget--;
                }
            }
        }

        // 3) 双人核对开始输注 → 输注结束：病区护士的动作
        if (nurse1 != null && nurse2 != null && nurse1.employeeId() != nurse2.employeeId()) {
            int nurseBudget = Math.max(1, cfg.getMaxPerRound());
            for (JsonNode row : page(nurse1, "unfinishedOnly=1&pageSize=40")) {
                if (nurseBudget <= 0) {
                    break;
                }
                long id = row.path("id").asLong(0);
                if (row.path("canStart").asBoolean(false) && !cooled("start:" + id)) {
                    if (startInfusion(cfg, nurse1, nurse2, row)) {
                        nurseBudget--;
                    }
                } else if (row.path("canFinish").asBoolean(false) && !cooled("finish:" + id)) {
                    if (finish(cfg, nurse1, row)) {
                        nurseBudget--;
                    }
                }
            }
        }
        return status();
    }

    // ── 五个动作 ────────────────────────────────────────────

    private boolean approve(BizSimProperties.Transfusion cfg, RoleSession approver, JsonNode row) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("applyId", row.path("id").asLong(0));
        body.put("approveResult", 1);
        body.put("opinion", "指征明确，备血量与检验结果相符，同意备血");
        return post(cfg, approver, BASE + "/approve", "用血审批", row, "approve:", approved, body);
    }

    private boolean crossmatch(BizSimProperties.Transfusion cfg, RoleSession bank, JsonNode row) {
        long applyId = row.path("id").asLong(0);
        List<JsonNode> bags = bagCache.get(applyId);
        if (bags == null || bags.isEmpty()) {
            bags = availableBags(bank, applyId);
            bagCache.put(applyId, bags);
        }
        if (bags.isEmpty()) {
            addFailure(bank.realName(), "配血 " + row.path("applyNo").asText(""), "血库没有可配的同型血袋");
            coolUntil.put("cross:" + applyId, minutesLater(cfg.getCooldownMinutes()));
            return false;
        }
        // 申请几袋配几袋，最多按申请数量取（多余的留着给别的单）
        int want = Math.max(1, Math.min(row.path("bagCount").asInt(1), bags.size()));
        ArrayNode arr = http.mapper().createArrayNode();
        for (int i = 0; i < want; i++) {
            JsonNode bag = bags.get(i);
            ObjectNode b = http.mapper().createObjectNode();
            b.put("inventoryId", bag.path("inventoryId").asLong(0));
            b.put("bagNo", bag.path("bagNo").asText(""));
            b.put("donorNo", bag.path("donorNo").asText(""));
            b.put("bagAbo", bag.path("bagAbo").asText(""));
            b.put("bagRh", bag.path("bagRh").asText(""));
            b.put("bloodComponent", bag.path("componentType").asInt(0));
            b.put("spec", bag.path("spec").asText(""));
            b.put("amount", bag.path("amount").asDouble(0));
            b.put("amountUnit", bag.path("amountUnit").asText(""));
            b.put("sourceBank", bag.path("sourceName").asText(""));
            b.put("collectDate", bag.path("collectDate").asText(""));
            b.put("expireDate", bag.path("expireDate").asText(""));
            b.put("crossmatchMain", "主侧无凝集无溶血");
            b.put("crossmatchSide", "次侧无凝集无溶血");
            b.put("crossmatchResult", 1);
            arr.add(b);
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("applyId", applyId);
        body.set("bags", arr);
        body.put("crossmatchNote", "同型输注，交叉配血相合");
        boolean ok = post(cfg, bank, BASE + "/crossmatch", "配血", row, "cross:", crossmatched, body);
        if (ok) {
            // 已配走的血袋不能再给下一张单，清掉缓存
            bagCache.remove(applyId);
        }
        return ok;
    }

    private boolean issue(BizSimProperties.Transfusion cfg, RoleSession bank, JsonNode row) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("applyId", row.path("id").asLong(0));
        body.put("issueRemark", "出库核对：血袋号、血型、效期与配血单一致");
        return post(cfg, bank, BASE + "/issue", "发血", row, "issue:", issued, body);
    }

    private boolean startInfusion(BizSimProperties.Transfusion cfg, RoleSession nurse1, RoleSession nurse2,
                                  JsonNode row) {
        String items = checklist(nurse1);
        if (items == null) {
            return false;
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("applyId", row.path("id").asLong(0));
        body.put("checkItems", items);
        body.put("checkNote", "双人床旁核对，腕带与血袋信息逐项念读确认");
        body.put("checkNurseId", nurse1.employeeId());
        body.put("checkNurse2Id", nurse2.employeeId());
        body.put("infusionNurseId", nurse1.employeeId());
        body.put("infusionStartTime", LocalDateTime.now().withNano(0).format(TS));
        body.put("infusionSpeed", "先慢滴 15 滴/分观察 15 分钟，无反应后调至 40 滴/分");
        body.put("observation", "输注前生命体征：T 36.6℃，P 82 次/分，R 18 次/分，BP 118/72mmHg");
        return post(cfg, nurse1, BASE + "/startInfusion", "开始输注", row, "start:", started, body);
    }

    private boolean finish(BizSimProperties.Transfusion cfg, RoleSession nurse, JsonNode row) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("applyId", row.path("id").asLong(0));
        body.put("infusionEndTime", LocalDateTime.now().withNano(0).format(TS));
        body.put("actualAmount", row.path("plannedAmount").asDouble(1));
        body.put("observation", "输注过程无寒战、无皮疹、无胸闷，15 分钟及每小时巡视生命体征平稳");
        body.put("efficacyEval", "输注后乏力改善，复查血红蛋白较前上升");
        return post(cfg, nurse, BASE + "/finish", "输注结束", row, "finish:", finished, body);
    }

    // ── 取数 ────────────────────────────────────────────

    private List<JsonNode> page(RoleSession session, String query) {
        List<JsonNode> out = new ArrayList<>();
        CallResult res = http.get(BASE + "/listPage?pageNum=1&" + query, session.token());
        if (res.bizCode() != 200) {
            addFailure(session.realName(), "查输血单", res.bizCode() + " " + res.message());
            return out;
        }
        for (JsonNode n : res.data().path("records")) {
            out.add(n);
        }
        return out;
    }

    private List<JsonNode> availableBags(RoleSession bank, long applyId) {
        List<JsonNode> out = new ArrayList<>();
        CallResult res = http.get(BASE + "/availableBags?applyId=" + applyId, bank.token());
        if (res.bizCode() != 200) {
            addFailure(bank.realName(), "查可配血袋", res.bizCode() + " " + res.message());
            return out;
        }
        for (JsonNode n : res.data()) {
            out.add(n);
        }
        return out;
    }

    /** 输血前核对项：从 HIS 的核对项清单里取「必核」的码值，拼成接口要的串。 */
    private String checklist(RoleSession session) {
        if (checkItems != null) {
            return checkItems;
        }
        CallResult res = http.get(BASE + "/checkItemList", session.token());
        if (res.bizCode() != 200) {
            addFailure(session.realName(), "查输血核对项", res.bizCode() + " " + res.message());
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (JsonNode n : res.data()) {
            if (n.path("required").asBoolean(false)) {
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(n.path("code").asInt(0));
            }
        }
        checkItems = sb.toString();
        return checkItems;
    }

    private RoleSession session(RolePool pool, String role) {
        RoleSession s = pool.one(role);
        return s == null ? null : pool.reloginOrSelf(s, 30);
    }

    // ── 动作提交 ────────────────────────────────────────────

    private boolean post(BizSimProperties.Transfusion cfg, RoleSession session, String path, String action,
                         JsonNode row, String coolKey, LongAdder counter, ObjectNode body) {
        long id = row.path("id").asLong(0);
        CallResult res = http.post(path, session.token(), body.toString());
        if (res.bizCode() == 200) {
            counter.increment();
            log.debug("输血{}：{}", action, row.path("applyNo").asText(""));
            return true;
        }
        addFailure(session.realName(), "输血" + action + " " + row.path("applyNo").asText(""),
                res.bizCode() + " " + res.message());
        coolUntil.put(coolKey + id, minutesLater(cfg.getCooldownMinutes()));
        return false;
    }

    // ── 冷却与统计 ────────────────────────────────────────────

    private boolean cooled(String key) {
        Long until = coolUntil.get(key);
        return until != null && until > System.currentTimeMillis();
    }

    private long minutesLater(int minutes) {
        return System.currentTimeMillis() + Math.max(1, minutes) * 60_000L;
    }

    private void addFailure(String who, String step, String detail) {
        failed.increment();
        String line = (who == null ? "-" : who) + " | " + step + " | " + (detail == null ? "" : detail);
        failures.add(0, line);
        while (failures.size() > 50) {
            failures.remove(failures.size() - 1);
        }
        log.warn("输血闭环：{}", line);
    }

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", props.getTransfusion().isEnabled());
        m.put("approved", approved.sum());
        m.put("crossmatched", crossmatched.sum());
        m.put("issued", issued.sum());
        m.put("started", started.sum());
        m.put("finished", finished.sum());
        m.put("failed", failed.sum());
        m.put("uptimeMinutes", (System.currentTimeMillis() - startedAt.toEpochMilli()) / 60000);
        m.put("recentFailures", new ArrayList<>(failures).subList(0, Math.min(5, failures.size())));
        return m;
    }
}
