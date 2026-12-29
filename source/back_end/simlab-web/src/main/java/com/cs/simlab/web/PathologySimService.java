package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

/**
 * 病理闭环：术中/切除标本登记 → 接收 → 取材 → 制块 → 切片 → 初诊 → 审核 → 发布。
 *
 * <p><b>为什么建单只挑「产生标本的术式」</b>：真实病理单不是每台手术都开。清创、缝合、置管、
 * 取石这类术式没有可送检的组织，开了就是凭空造单；胆囊切除、肿瘤根治、活检清扫这些才是
 * 「切下来的东西必须送病理」。所以这里按术式名判一遍，只给会送出组织的台次立单。
 *
 * <p><b>报告人 ≠ 审核人</b>是病理的硬规矩（同一人写+审等于没审），所以审核这一步换一个
 * 同角色（医技人员 10017）不同人的会话发；池里抽到同一个人时不审，等下一轮。
 *
 * <p>全部走 HIS 真实接口（{@code /medicaltech/pathology/*}），不直连业务库。
 */
@Component
public class PathologySimService {

    private static final Logger log = LoggerFactory.getLogger(PathologySimService.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    /** 会送出组织的术式关键词，命中才立病理单。 */
    private static final String[] SPECIMEN_WORDS = {
            "切除", "根治", "活检", "清扫", "肿物", "肿块", "肿瘤", "段切", "whipple", "根治性"
    };
    /** 明确没有可送检组织的术式关键词，先判这一类（避免「胆囊取石术」被「切除」误命中）。 */
    private static final String[] NO_SPECIMEN_WORDS = {
            "取石", "缝合", "清创", "引流", "复位", "固定", "置管", "穿刺", "造影", "修补", "置换",
            "造影术", "内固定", "拔除", "拆除", "换药", "扩创"
    };

    private final BizSimProperties props;
    private final JourneyService journey;
    private final JsonHttp http;

    private final LongAdder created = new LongAdder();
    private final LongAdder advanced = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final List<String> failures = new CopyOnWriteArrayList<>();
    private final Instant startedAt = Instant.now();
    private final Map<String, Long> coolUntil = new ConcurrentHashMap<>();

    public PathologySimService(BizSimProperties props, JourneyService journey) {
        this.props = props;
        this.journey = journey;
        this.http = new JsonHttp(props.getBaseUrl());
    }

    public boolean poolReady() {
        RolePool pool = poolOrNull();
        return pool != null && !pool.all("medtech").isEmpty();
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
        BizSimProperties.Pathology cfg = props.getPathology();
        RolePool pool = poolOrNull();
        if (pool == null) {
            return status();
        }
        RoleSession doc = pool.one("medtech");
        if (doc == null) {
            addFailure("-", "病理巡检", "岗位池缺少医技人员（medtech）会话");
            return status();
        }
        doc = pool.reloginOrSelf(doc, 30);
        RoleSession auditor = pool.one("ecginsp");
        if (auditor != null) {
            auditor = pool.reloginOrSelf(auditor, 30);
        }

        int budget = Math.max(0, cfg.getMaxPerRound());
        // 手术申请的分页接口按岗位科室收口数据范围，医技人员看不到外科的台次；
        // 取数用一个全院可读的只读会话（admin 只读，不代做任何业务动作）。
        RoleSession lister = pool.one("admin");
        if (lister != null) {
            lister = pool.reloginOrSelf(lister, 30);
        }
        budget = createForTodaySurgery(cfg, lister != null ? lister : doc, doc, budget);
        advancePending(cfg, doc, auditor, budget);
        return status();
    }

    // ── 建单：当日完成手术里会送出组织的那几台 ──────────────────

    private int createForTodaySurgery(BizSimProperties.Pathology cfg, RoleSession lister, RoleSession doc,
                                      int budget) {
        if (budget <= 0) {
            return 0;
        }
        LocalDate today = LocalDate.now();
        List<JsonNode> ops = finishedSurgeryToday(lister, today);
        if (ops.isEmpty()) {
            return budget;
        }
        int made = 0;
        List<Long> touchedPatients = new ArrayList<>();
        for (JsonNode op : ops) {
            if (budget <= 0) {
                break;
            }
            String opName = op.path("actualOperationName").asText(op.path("plannedOperationName").asText(""));
            if (!needsPathology(opName)) {
                continue;
            }
            long patientId = op.path("patientId").asLong(0);
            if (patientId <= 0) {
                continue;
            }
            // 同一患者当日多台手术只立一张单：病理按标本批开，不按台次开
            if (touchedPatients.contains(patientId) || cooled("create:" + patientId + ":" + today)) {
                continue;
            }
            touchedPatients.add(patientId);
            if (hasOrderToday(doc, patientId, today)) {
                continue;
            }
            budget--;
            if (createOne(cfg, doc, op, opName, today)) {
                made++;
            }
        }
        return budget;
    }

    private List<JsonNode> finishedSurgeryToday(RoleSession session, LocalDate day) {
        List<JsonNode> out = new ArrayList<>();
        String path = "/patient/inpatient/operationApply/listPage?operationStatus=3"
                + "&plannedDateFrom=" + day.format(DAY)
                // 左闭右开（< plannedDateTo），上界给次日
                + "&plannedDateTo=" + day.plusDays(1).format(DAY)
                + "&pageNum=1&pageSize=200";
        CallResult res = http.get(path, session.token());
        if (res.bizCode() != 200) {
            addFailure(session.realName(), "查当日完成手术", res.bizCode() + " " + res.message());
            return out;
        }
        for (JsonNode n : res.data().path("records")) {
            out.add(n);
        }
        return out;
    }

    /** 术式是否产生可送检组织：先排掉明确无标本的（取石/缝合/清创…），再看有没有切除类词。 */
    private boolean needsPathology(String opName) {
        if (opName == null || opName.isBlank()) {
            return false;
        }
        String name = opName.toLowerCase();
        for (String w : NO_SPECIMEN_WORDS) {
            if (name.contains(w)) {
                return false;
            }
        }
        for (String w : SPECIMEN_WORDS) {
            if (name.contains(w.toLowerCase())) {
                return true;
            }
        }
        return false;
    }

    private boolean hasOrderToday(RoleSession session, long patientId, LocalDate day) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("patientId", patientId);
        body.put("startDate", day.format(DAY));
        body.put("endDate", day.format(DAY));
        body.put("pageNum", 1);
        body.put("pageSize", 10);
        CallResult res = http.post("/medicaltech/pathology/listPage", session.token(), body.toString());
        if (res.bizCode() != 200) {
            addFailure(session.realName(), "查当日病理单", res.bizCode() + " " + res.message());
            return false;
        }
        return res.data().path("total").asLong(0) > 0;
    }

    private boolean createOne(BizSimProperties.Pathology cfg, RoleSession session, JsonNode op, String opName,
                              LocalDate day) {
        long patientId = op.path("patientId").asLong(0);
        String part = specimenPart(opName);
        ObjectNode body = http.mapper().createObjectNode();
        body.put("patientId", patientId);
        body.put("patientNo", op.path("patientNo").asText(""));
        body.put("patientName", op.path("patientName").asText(""));
        body.put("gender", op.path("gender").asInt(9));
        body.put("age", op.path("age").asInt(0));
        body.put("visitDate", day.format(DAY));
        if (op.path("applyDeptId").asLong(0) > 0) {
            body.put("applyDeptId", op.path("applyDeptId").asLong());
        }
        body.put("applyDeptName", op.path("applyDeptName").asText(""));
        if (op.path("applyDoctorId").asLong(0) > 0) {
            body.put("applyDoctorId", op.path("applyDoctorId").asLong());
        }
        body.put("applyDoctorName", op.path("applyDoctorName").asText(""));
        body.put("clinicalDiagnosis", op.path("preopDiagnosis").asText(""));
        body.put("examType", 1);
        body.put("specimenType", "切除标本");
        body.put("specimenPart", part);
        body.put("isFrozen", 0);
        body.put("remark", "SIM_SEED:pathology 术中切除标本送检");

        CallResult res = http.post("/medicaltech/pathology/orderUpsert", session.token(), body.toString());
        if (res.bizCode() == 200) {
            created.increment();
            log.debug("病理建单：{} {} 部位 {}", op.path("patientName").asText(""), opName, part);
            return true;
        }
        addFailure(session.realName(), "病理建单 " + op.path("patientName").asText(""),
                res.bizCode() + " " + res.message());
        coolUntil.put("create:" + patientId + ":" + day, minutesLater(cfg.getCooldownMinutes()));
        return false;
    }

    /** 取材部位取术式名去掉「术式后缀」的部分，写不出就整句术式名，页面上一眼能对上手术。 */
    private String specimenPart(String opName) {
        if (opName == null || opName.isBlank()) {
            return "送检组织";
        }
        String s = opName;
        for (String tail : new String[]{"切除术", "根治术", "清扫术", "活检术", "术"}) {
            if (s.endsWith(tail) && s.length() > tail.length()) {
                s = s.substring(0, s.length() - tail.length());
                break;
            }
        }
        return s.isBlank() ? opName : s;
    }

    // ── 推进在办单 ────────────────────────────────────────

    private void advancePending(BizSimProperties.Pathology cfg, RoleSession doc, RoleSession auditor, int budget) {
        if (budget <= 0) {
            return;
        }
        List<JsonNode> rows = pendingOrders(cfg, doc);
        int done = 0;
        for (JsonNode row : rows) {
            if (budget <= 0 || done >= budget) {
                break;
            }
            long id = row.path("id").asLong(0);
            int st = row.path("status").asInt(0);
            if (id <= 0 || st < 1 || st > 6 || cooled("step:" + id)) {
                continue;
            }
            done++;
            budget--;
            step(cfg, doc, auditor, row, id, st);
        }
    }

    private List<JsonNode> pendingOrders(BizSimProperties.Pathology cfg, RoleSession session) {
        List<JsonNode> out = new ArrayList<>();
        LocalDate from = LocalDate.now().minusDays(Math.max(0, cfg.getBackfillDays()));
        ObjectNode body = http.mapper().createObjectNode();
        body.put("startDate", from.format(DAY));
        body.put("endDate", LocalDate.now().format(DAY));
        body.put("pageNum", 1);
        body.put("pageSize", 60);
        CallResult res = http.post("/medicaltech/pathology/listPage", session.token(), body.toString());
        if (res.bizCode() != 200) {
            addFailure(session.realName(), "查在办病理单", res.bizCode() + " " + res.message());
            return out;
        }
        for (JsonNode n : res.data().path("records")) {
            int st = n.path("status").asInt(0);
            if (st >= 1 && st <= 6) {
                out.add(n);
            }
        }
        return out;
    }

    private void step(BizSimProperties.Pathology cfg, RoleSession doc, RoleSession auditor, JsonNode row,
                      long id, int status) {
        String part = row.path("specimenPart").asText("");
        String partText = part.isBlank() ? "送检组织" : part;
        switch (status) {
            case 1 -> call(cfg, doc, row, "/medicaltech/pathology/receive", "接收",
                    b -> b.put("orderId", id));
            case 2 -> {
                // 主单「已接收」只说明标本到位；要推「已取材」必须先生成蜡块并把蜡块本身取到材
                JsonNode block = firstBlock(doc, id, row);
                if (block == null) {
                    call(cfg, doc, row, "/medicaltech/pathology/blockUpsert", "登记蜡块",
                            b -> {
                                b.put("orderId", id);
                                b.put("blockNo", "1");
                                b.put("partDesc", partText);
                                b.put("blockCount", 1);
                                b.put("sliceCount", 0);
                            });
                } else if (block.path("status").asInt(0) == 1) {
                    callBlockAction(cfg, doc, row, block, 1, "蜡块取材");
                } else {
                    call(cfg, doc, row, "/medicaltech/pathology/process", "主单取材",
                            b -> {
                                b.put("orderId", id);
                                b.put("targetStatus", 3);
                            });
                }
            }
            case 3 -> {
                JsonNode block = firstBlock(doc, id, row);
                int bs = block == null ? 0 : block.path("status").asInt(0);
                if (bs == 2) {
                    callBlockAction(cfg, doc, row, block, 2, "蜡块包埋");
                } else if (bs == 3) {
                    callBlockAction(cfg, doc, row, block, 3, "蜡块切片");
                } else if (bs == 4) {
                    call(cfg, doc, row, "/medicaltech/pathology/process", "主单制片",
                            b -> {
                                b.put("orderId", id);
                                b.put("targetStatus", 4);
                            });
                } else {
                    addFailure(doc.realName(), "病理推进 " + row.path("orderNo").asText(""),
                            "蜡块状态异常（" + bs + "），等下一轮");
                }
            }
            case 4 -> call(cfg, doc, row, "/medicaltech/pathology/report", "初诊", b -> {
                b.put("orderId", id);
                b.put("grossFindings", "灰白灰红色组织一块，大小约 2.0×1.5×0.8cm，切面灰白质中，全部取材。");
                b.put("microscopyFindings", "镜下见腺体结构基本规则，间质纤维组织增生伴慢性炎细胞浸润，"
                        + "细胞无明显异型性，未见明确肿瘤性病变。");
                b.put("diagnosis", "（" + partText + "）送检组织，镜下符合慢性炎症伴纤维组织增生，未见明确恶性证据。");
                b.put("suggestion", "建议结合临床随访。");
            });
            case 5 -> {
                if (auditor == null) {
                    addFailure(doc.realName(), "审核", "岗位池缺少第二位医技人员会话，等下一轮");
                    return;
                }
                if (auditor.realName() != null && auditor.realName().equals(doc.realName())) {
                    // 报告人不能审自己：本轮先不审，等池子里换到别人
                    return;
                }
                call(cfg, auditor, row, "/medicaltech/pathology/audit", "审核",
                        b -> b.put("orderId", id));
            }
            case 6 -> call(cfg, doc, row, "/medicaltech/pathology/publish", "发布",
                    b -> b.put("orderId", id));
            default -> {
            }
        }
    }

    /** 取病理单下的第一个蜡块（列表 VO 只给数量，蜡块状态要读详情）。 */
    private JsonNode firstBlock(RoleSession session, long orderId, JsonNode row) {
        CallResult res = http.get("/medicaltech/pathology/getDetailById?orderId=" + orderId, session.token());
        if (res.bizCode() != 200) {
            addFailure(session.realName(), "查蜡块 " + row.path("orderNo").asText(""),
                    res.bizCode() + " " + res.message());
            return null;
        }
        for (JsonNode b : res.data().path("blocks")) {
            return b;
        }
        return null;
    }

    private void callBlockAction(BizSimProperties.Pathology cfg, RoleSession session, JsonNode row,
                                 JsonNode block, int action, String actionName) {
        long blockId = block.path("id").asLong(0);
        if (blockId <= 0) {
            addFailure(session.realName(), actionName, "蜡块ID缺失");
            return;
        }
        call(cfg, session, row, "/medicaltech/pathology/blockAction", actionName, b -> {
            b.put("blockId", blockId);
            b.put("action", action);
        });
    }

    private void call(BizSimProperties.Pathology cfg, RoleSession session, JsonNode row, String path,
                      String action, Consumer<ObjectNode> filler) {
        ObjectNode body = http.mapper().createObjectNode();
        filler.accept(body);
        CallResult res = http.post(path, session.token(), body.toString());
        long id = row.path("id").asLong(0);
        if (res.bizCode() == 200) {
            advanced.increment();
            log.debug("病理{}：{} 第 {} 步", action, row.path("orderNo").asText(""), row.path("status").asInt(0));
        } else {
            addFailure(session.realName(), "病理" + action + " " + row.path("orderNo").asText(""),
                    res.bizCode() + " " + res.message());
            coolUntil.put("step:" + id, minutesLater(cfg.getCooldownMinutes()));
        }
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
        log.warn("病理闭环：{}", line);
    }

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", props.getPathology().isEnabled());
        m.put("created", created.sum());
        m.put("advanced", advanced.sum());
        m.put("failed", failed.sum());
        m.put("uptimeMinutes", (System.currentTimeMillis() - startedAt.toEpochMilli()) / 60000);
        m.put("recentFailures", new ArrayList<>(failures).subList(0, Math.min(5, failures.size())));
        return m;
    }
}
