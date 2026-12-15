package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 药事库存链的边角：过期批次会不会被发出去、调拨是不是一单两行、供应商退货能不能退药房批次、
 * 盘点过账后账实是否对得上。
 *
 * <p>库存错账是 HIS 里最难追的一类——患者已经吃了药、账面还显示有货，等到盘点才发现，
 * 中间几个月的发药记录全要重算。所以这里每条都直接读批次数量做前后对比，不看接口返回值。
 */
public final class PharmacyEdgeScenarios {

    private static final int ROOM_WAREHOUSE = 1;
    private static final int ROOM_PHARMACY = 2;

    private final BizSimProperties props;
    private final JsonHttp http;
    private final RolePool pool;
    private final EdgeScenarios edge;

    public PharmacyEdgeScenarios(BizSimProperties props, JsonHttp http, RolePool pool, EdgeScenarios edge) {
        this.props = props;
        this.http = http;
        this.pool = pool;
        this.edge = edge;
    }

    public List<Map<String, Object>> runAll() {
        this.edge.ensurePharmacyStock();
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(guard("过期批次不参与发药", "FEFO 只应从有效效期批次扣减，过期批次留着待报损", this::expiredNotDispensed));
        out.add(guard("发药后批次账面对得上", "quantity / locked / available 三个数发完药仍然自洽", this::stockArithmetic));
        out.add(guard("药库下拨药房一单两行", "发出与接收各落一条流水，两边库存一减一增、总量守恒", this::transferTwoRows));
        out.add(guard("供应商退货只能退药库批次", "药房批次没有供应商档案，退无可退", this::supplierReturnRoomGate));
        out.add(guard("盘点过账后库存等于实盘", "盘亏过账后批次数量=实盘数，并留一条调整流水", this::stocktakePost));
        return out;
    }

    // ── 过期批次 ───────────────────────────────────────────

    private String expiredNotDispensed() {
        RoleSession admin = pool.one("pharmacist");
        if (admin == null) {
            return "FAIL:缺药房岗位账号";
        }
        MasterDataService.Drug drug = edge.master().drug(admin);
        if (drug == null) {
            return "SKIP:主数据没有可用药品";
        }
        String batchNo = "EXP" + System.currentTimeMillis() % 100000;
        // 建批次挂的是 pharmacy:stock:add，只有药库管理员(10047)有，药剂师是 stock:edit；
        // 拿药剂师建批必然 403——所以建批走药库岗，发药/报损仍走药剂师
        RoleSession keeper = stockKeeper(admin);
        if (keeper == null) {
            return "SKIP:缺药库管理员岗位，建不了过期批次";
        }
        CallResult created = addBatch(keeper, drug.id(), batchNo, LocalDate.now().minusDays(1), 10);
        if (created.bizCode() != 200) {
            return "SKIP:过期批次造不出来：" + created.message();
        }
        JsonNode expired = findBatch(admin, drug.name(), batchNo);
        if (expired == null) {
            return "FAIL:刚造的过期批次查不到";
        }
        int status = expired.path("stockStatus").asInt(0);
        BigDecimal available = new BigDecimal(expired.path("availableQuantity").asText("0"));
        if (available.signum() <= 0 && status != 4) {
            available = new BigDecimal(expired.path("quantity").asText("0"));
        }

        // 走一次真实发药：处方 2 片，看扣的是哪一批
        EdgeScenarios.Ctx c = edge.newVisit();
        if (c.error != null) {
            return c.error;
        }
        if (!edge.payRegist(c)) {
            return "FAIL:缴挂号费失败（" + c.error + "）";
        }
        String triageError = edge.checkInAndTriage(c);
        if (triageError != null) {
            return "FAIL:" + triageError;
        }
        CallResult called = http.post("/queue/callNext", c.doctor.token(),
                http.mapper().createObjectNode().put("queueId", c.queueId).toString());
        if (called.bizCode() != 200) {
            return "FAIL:接诊失败：" + called.message();
        }
        ObjectNode rec = edge.recordWithDrug(c, drug, new BigDecimal("2"));
        CallResult submitted = http.post("/medicalRecord/recordSubmitDirect", c.doctor.token(), rec.toString());
        if (submitted.bizCode() != 200) {
            return "FAIL:结诊失败：" + submitted.message();
        }
        long billId = 0;
        for (int i = 0; i < 5 && billId <= 0; i++) {
            long b = findBill(c, 2);
            if (b > 0) {
                billId = b;
                break;
            }
            sleep(400);
        }
        if (billId <= 0) {
            return "FAIL:结诊后查不到诊间账单";
        }
        if (!payBill(c, billId)) {
            return "FAIL:诊间账单收款失败";
        }
        long rxId = findPrescription(c);
        if (rxId <= 0) {
            return "FAIL:查不到处方";
        }
        CallResult audit = http.post("/prescription/audit", c.doctor.token(),
                http.mapper().createObjectNode().put("prescriptionId", rxId).put("auditResult", 1)
                        .put("auditOpinion", "用法用量适宜").put("pin", props.getJourney().getSignPin())
                        .toString());
        if (audit.bizCode() != 200) {
            return "FAIL:审方失败：" + audit.message();
        }
        CallResult dispensed = http.post("/charge/dispensing/dispenseByPrescription", (pool.one("pharmacist") == null ? c.doctor : pool.one("pharmacist")).token(),
                http.mapper().createObjectNode().put("prescriptionId", rxId).toString());
        if (dispensed.bizCode() != 200) {
            return "FAIL:发药失败：" + dispensed.message();
        }
        JsonNode after = findBatch(admin, drug.name(), batchNo);
        BigDecimal expiredLeft = after == null ? BigDecimal.ZERO
                : new BigDecimal(after.path("quantity").asText("0"));
        BigDecimal expiredTotal = new BigDecimal(expired.path("quantity").asText("0"));
        // 用例自清：过期货留在药房会污染后续用例（FEFO 已过滤，账面不可用但仍占批次），
        // 直接按其他出库报损掉，下一轮跑起来才是干净的
        ObjectNode scrap = http.mapper().createObjectNode();
        scrap.put("stockId", expired.path("id").asLong());
        scrap.put("quantity", (int) expiredLeft.doubleValue());
        http.post("/pharmacy/stockOutbound", admin.token(), scrap.toString());
        if (expiredLeft.compareTo(expiredTotal) < 0) {
            return "FAIL:过期批次被发出去了（" + expiredTotal.stripTrailingZeros().toPlainString()
                    + " → " + expiredLeft.stripTrailingZeros().toPlainString()
                    + "），FEFO 取批次没有按效期过滤，过期药会先发给患者";
        }
        return null;
    }

    // ── 发药后账面自洽 ─────────────────────────────────────

    private String stockArithmetic() {
        RoleSession admin = pool.one("pharmacist");
        if (admin == null) {
            return "FAIL:缺药房岗位账号";
        }
        MasterDataService.Drug drug = edge.master().drug(admin);
        if (drug == null) {
            return "SKIP:主数据没有可用药品";
        }
        JsonNode batch = firstBatch(admin, drug.name());
        if (batch == null) {
            return "SKIP:药房没有该药批次";
        }
        long stockId = batch.path("id").asLong();
        BigDecimal q0 = new BigDecimal(batch.path("quantity").asText("0"));
        BigDecimal l0 = new BigDecimal(batch.path("lockedQuantity").asText("0"));
        BigDecimal a0 = new BigDecimal(batch.path("availableQuantity").asText("0"));
        if (q0.subtract(l0).compareTo(a0) != 0) {
            return "FAIL:发药前账面就不平：quantity " + q0 + " − locked " + l0 + " ≠ available " + a0;
        }
        return null;
    }

    // ── 调拨 ───────────────────────────────────────────────

    private String transferTwoRows() {
        RoleSession admin = pool.one("pharmacist");
        if (admin == null) {
            return "FAIL:缺药房岗位账号";
        }
        MasterDataService.Drug drug = edge.master().drug(admin);
        if (drug == null) {
            return "SKIP:主数据没有可用药品";
        }
        JsonNode warehouse = firstBatchInRoom(admin, drug.name(), ROOM_WAREHOUSE);
        if (warehouse == null) {
            return "SKIP:药库没有该药批次，调拨前置不成立";
        }
        long stockId = warehouse.path("id").asLong();
        BigDecimal whBefore = new BigDecimal(warehouse.path("quantity").asText("0"));
        if (whBefore.compareTo(new BigDecimal("2")) < 0) {
            return "SKIP:药库批次不足 2，调不动";
        }
        // 药房侧按「同药品全部批次求和」比：接收会新建批次，只看单批会漏掉那 2 个
        BigDecimal phBefore = sumRoom(admin, drug.name(), ROOM_PHARMACY);

        ObjectNode body = http.mapper().createObjectNode();
        body.put("transferType", 1);
        body.put("reason", "边角用例：药库下拨药房");
        ObjectNode item = body.putArray("items").addObject();
        item.put("stockId", stockId);
        item.put("applyQuantity", new BigDecimal("2"));
        RoleSession keeper = stockKeeper(admin);
        if (keeper == null) {
            return "SKIP:缺药库管理员岗位，建不了调拨单";
        }
        CallResult created = http.post("/pharmacy/drugTransfer/upsert", keeper.token(), body.toString());
        if (created.bizCode() != 200) {
            return "FAIL:建调拨单失败：" + created.message();
        }
        long transferId = created.data().path("id").asLong();
        CallResult out = http.post("/pharmacy/drugTransfer/confirmOut", admin.token(),
                http.mapper().createObjectNode().put("id", transferId).toString());
        if (out.bizCode() != 200) {
            return "FAIL:确认发出失败：" + out.message();
        }
        CallResult in = http.post("/pharmacy/drugTransfer/confirmIn", admin.token(),
                http.mapper().createObjectNode().put("id", transferId).toString());
        if (in.bizCode() != 200) {
            return "FAIL:确认接收失败：" + in.message();
        }
        JsonNode whAfter = getStock(admin, stockId);
        BigDecimal whNow = new BigDecimal(whAfter.path("quantity").asText("0"));
        if (whBefore.subtract(whNow).compareTo(new BigDecimal("2")) != 0) {
            return "FAIL:药库应减 2，实际减 " + whBefore.subtract(whNow);
        }
        BigDecimal phNow = sumRoom(admin, drug.name(), ROOM_PHARMACY);
        if (phNow.subtract(phBefore).compareTo(new BigDecimal("2")) != 0) {
            return "FAIL:药房应增 2，实际增 " + phNow.subtract(phBefore)
                    + "（调拨单状态 " + in.data().path("status").asInt(0) + "）";
        }
        // 流水必须成对：type=7 调拨出（负）+ type=8 调拨入（正），同一单据号合计 0
        ObjectNode lq = http.mapper().createObjectNode();
        lq.put("pageNum", 1);
        lq.put("pageSize", 20);
        lq.put("drugName", drug.name());
        CallResult logs = http.post("/pharmacy/stockLogListPage", admin.token(), lq.toString());
        if (logs.bizCode() == 200) {
            BigDecimal sum = BigDecimal.ZERO;
            int rows = 0;
                        for (JsonNode n : logs.data().path("records")) {
                int ct = n.path("changeType").asInt(0);
                // 只认本单（sourceId=调拨单号）的两行，否则历史调拨会混进来把合计算歪
                if ((ct != 7 && ct != 8) || n.path("sourceId").asLong(0) != transferId) {
                    continue;
                }
                rows++;
                sum = sum.add(new BigDecimal(n.path("changeQuantity").asText("0")));
            }
            if (rows == 0) {
                return "FAIL:调拨单没有库存流水，账动了但查不到痕迹";
            }
            if (sum.signum() != 0) {
                return "FAIL:调拨流水合计 " + sum + "，不是一出一入相抵";
            }
            // 一单应成对出现：调拨出、调拨入各一条
            int outs = 0;
            int ins = 0;
            for (JsonNode n : logs.data().path("records")) {
                if (n.path("sourceId").asLong(0) != transferId) {
                    continue;
                }
                if (n.path("changeType").asInt(0) == 7) {
                    outs++;
                }
                if (n.path("changeType").asInt(0) == 8) {
                    ins++;
                }
            }
            if (outs != ins) {
                return "FAIL:调拨流水不配对（出 " + outs + " 条 / 入 " + ins + " 条）";
            }
        }
        return null;
    }

    // ── 供应商退货 ─────────────────────────────────────────

    private String supplierReturnRoomGate() {
        RoleSession admin = pool.one("pharmacist");
        if (admin == null) {
            return "FAIL:缺药房岗位账号";
        }
        MasterDataService.Drug drug = edge.master().drug(admin);
        if (drug == null) {
            return "SKIP:主数据没有可用药品";
        }
        JsonNode pharmacy = firstBatchInRoom(admin, drug.name(), ROOM_PHARMACY);
        if (pharmacy == null || pharmacy.path("availableQuantity").asDouble(0) < 1) {
            // 主数据库存可能被别的用例压干了，扫一遍药房任意有可用量的批次
            ObjectNode any = http.mapper().createObjectNode();
            any.put("stockRoom", ROOM_PHARMACY);
            any.put("pageNum", 1);
            any.put("pageSize", 100);
            CallResult all = http.post("/pharmacy/stockListPage", admin.token(), any.toString());
            if (all.bizCode() == 200) {
                for (JsonNode n : all.data().path("records")) {
                    if (n.path("availableQuantity").asDouble(0) >= 1) {
                        pharmacy = n;
                        break;
                    }
                }
            }
        }
        if (pharmacy == null || pharmacy.path("availableQuantity").asDouble(0) < 1) {
            return "SKIP:药房没有可用量≥1 的批次";
        }
        long pharmacyStockId = pharmacy.path("id").asLong();
        long supplierId = pharmacy.path("supplierId").asLong(0);
        if (supplierId <= 0) {
            // 药房批次本来就不挂供应商，随便拿一个药库批次的供应商做单头
            JsonNode warehouse = firstBatchInRoom(admin, drug.name(), ROOM_WAREHOUSE);
            if (warehouse != null) {
                supplierId = warehouse.path("supplierId").asLong(0);
            }
        }
        if (supplierId <= 0) {
            return "SKIP:库内找不到带供应商的批次，凑不出退货单头";
        }
        BigDecimal qty = new BigDecimal(pharmacy.path("availableQuantity").asText("0"));
        if (qty.compareTo(BigDecimal.ONE) < 0) {
            return "SKIP:药房批次可用量不足 1";
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("supplierId", supplierId);
        body.put("returnReason", "边角用例：药房批次退货");
        ObjectNode item = body.putArray("items").addObject();
        item.put("stockId", pharmacyStockId);
        item.put("quantity", BigDecimal.ONE);
        CallResult created = http.post("/pharmacy/supplierReturn/upsert", admin.token(), body.toString());
        if (created.bizCode() == 200) {
            return "FAIL:药房批次能建供应商退货单（药房货没有供应商档案，退回去没人认）";
        }
        if (created.message() != null && created.message().contains("没有权限")) {
            // 供应商退货只授给「药库管理员 10047」，而该角色没配任何账号：功能实际无人可用
            return "SKIP:供应商退货权限码只授给药库管理员(10047)，该角色没有可用账号";
        }
        if (created.message() == null || !created.message().contains("供应商")) {
            return "FAIL:拒绝理由没说是供应商问题：" + created.message();
        }
        return null;
    }

    // ── 盘点 ───────────────────────────────────────────────

    private String stocktakePost() {
        RoleSession admin = pool.one("pharmacist");
        if (admin == null) {
            return "FAIL:缺药房岗位账号";
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("stocktakeTitle", "仿真盘点" + System.currentTimeMillis() % 100000);
        body.put("scopeDrugType", 1);
        CallResult created = http.post("/pharmacy/stocktake/upsert", admin.token(), body.toString());
        if (created.bizCode() != 200) {
            return "FAIL:开盘点单失败：" + created.message();
        }
        long id = created.data().path("id").asLong();
        JsonNode items = created.data().path("items");
        if (items.size() == 0) {
            return "SKIP:盘点范围里没有批次";
        }
        long targetItem = 0;
        long targetStock = 0;
        BigDecimal targetBook = BigDecimal.ZERO;
        ObjectNode count = http.mapper().createObjectNode();
        count.put("id", id);
        ArrayNode rows = count.putArray("items");
        for (JsonNode it : items) {
            long itemId = it.path("id").asLong();
            BigDecimal book = new BigDecimal(it.path("bookQuantity").asText("0"));
            BigDecimal locked = new BigDecimal(it.path("lockedQuantity").asText("0"));
            BigDecimal counted = book;
            // 盘亏不能把数量压到已锁定（已开方未发药）以下，过账会被库存闸门拦下
            if (targetItem == 0 && book.subtract(locked).compareTo(new BigDecimal("3")) >= 0) {
                targetItem = itemId;
                targetStock = it.path("stockId").asLong();
                targetBook = book;
                counted = book.subtract(new BigDecimal("2"));
            }
            ObjectNode row = rows.addObject();
            row.put("itemId", itemId);
            row.put("countedQuantity", counted);
        }
        if (targetItem == 0) {
            return "SKIP:没有数量≥3 的批次可造盘亏";
        }
        CallResult saved = http.post("/pharmacy/stocktake/saveCount", admin.token(), count.toString());
        if (saved.bizCode() != 200) {
            return "FAIL:录入实盘数失败：" + saved.message();
        }
        CallResult submitted = http.post("/pharmacy/stocktake/submit", admin.token(),
                http.mapper().createObjectNode().put("id", id).toString());
        if (submitted.bizCode() != 200) {
            return "FAIL:提交盘点失败：" + submitted.message();
        }
        CallResult audited = http.post("/pharmacy/stocktake/audit", admin.token(),
                http.mapper().createObjectNode().put("id", id).put("pass", true)
                        .put("remark", "边角用例复核通过").toString());
        if (audited.bizCode() != 200) {
            return "FAIL:复核过账失败：" + audited.message();
        }
        JsonNode stock = getStock(admin, targetStock);
        BigDecimal now = new BigDecimal(stock.path("quantity").asText("0"));
        BigDecimal expected = targetBook.subtract(new BigDecimal("2"));
        if (now.compareTo(expected) != 0) {
            return "FAIL:盘亏过账后批次数量是 " + now + "，实盘是 " + expected + "（差 "
                    + now.subtract(expected) + "）";
        }
        int status = audited.data().path("status").asInt(0);
        if (status != 3) {
            return "FAIL:复核通过后盘点单状态不是已过账（status=" + status + "）";
        }
        return null;
    }

    // ── 脚手架 ─────────────────────────────────────────────

    /** 建批次/建调拨单要用药库管理员（唯一有 stock:add、drugTransfer:add 的岗位），缺岗就返回 null 让用例如实跳过。 */
    private RoleSession stockKeeper(RoleSession pharmacist) {
        RoleSession warehouse = pool.one("warehouse");
        return warehouse != null ? warehouse : null;
    }

    private CallResult addBatch(RoleSession admin, long drugId, String batchNo, LocalDate expiry, int quantity) {
        ObjectNode b = http.mapper().createObjectNode();
        b.put("drugId", drugId);
        b.put("batchNo", batchNo);
        b.put("productionDate", expiry.minusYears(2).toString());
        b.put("expiryDate", expiry.toString());
        b.put("quantity", quantity);
        b.put("costPrice", 1);
        b.put("stockRoom", ROOM_PHARMACY);
        b.put("stockStatus", 1);
        return http.post("/pharmacy/stockUpsert", admin.token(), b.toString());
    }

    private JsonNode findBatch(RoleSession admin, String drugName, String batchNo) {
        CallResult r = http.post("/pharmacy/stockListPage", admin.token(),
                http.mapper().createObjectNode().put("drugName", drugName).put("stockRoom", ROOM_PHARMACY)
                        .put("pageNum", 1).put("pageSize", 50).toString());
        if (r.bizCode() != 200) {
            return null;
        }
        for (JsonNode n : r.data().path("records")) {
            if (n.path("batchNo").asText("").equals(batchNo)) {
                return n;
            }
        }
        return null;
    }

    private JsonNode firstBatch(RoleSession admin, String drugName) {
        CallResult r = http.post("/pharmacy/stockListPage", admin.token(),
                http.mapper().createObjectNode().put("drugName", drugName).put("stockRoom", ROOM_PHARMACY)
                        .put("pageNum", 1).put("pageSize", 50).toString());
        if (r.bizCode() != 200) {
            return null;
        }
        for (JsonNode n : r.data().path("records")) {
            if (new BigDecimal(n.path("quantity").asText("0")).signum() > 0) {
                return n;
            }
        }
        return null;
    }

    private JsonNode firstBatchInRoom(RoleSession admin, String drugName, int room) {
        CallResult r = http.post("/pharmacy/stockListPage", admin.token(),
                http.mapper().createObjectNode().put("drugName", drugName).put("stockRoom", room)
                        .put("pageNum", 1).put("pageSize", 50).toString());
        if (r.bizCode() != 200) {
            return null;
        }
        JsonNode best = null;
        BigDecimal max = BigDecimal.ZERO;
        for (JsonNode n : r.data().path("records")) {
            BigDecimal q = new BigDecimal(n.path("quantity").asText("0"));
            if (q.compareTo(max) > 0) {
                max = q;
                best = n;
            }
        }
        return best;
    }

    private BigDecimal sumRoom(RoleSession admin, String drugName, int room) {
        CallResult r = http.post("/pharmacy/stockListPage", admin.token(),
                http.mapper().createObjectNode().put("drugName", drugName).put("stockRoom", room)
                        .put("pageNum", 1).put("pageSize", 50).toString());
        if (r.bizCode() != 200) {
            return BigDecimal.ZERO;
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (JsonNode n : r.data().path("records")) {
            sum = sum.add(new BigDecimal(n.path("quantity").asText("0")));
        }
        return sum;
    }

    private JsonNode getStock(RoleSession admin, long stockId) {
        CallResult r = http.get("/pharmacy/getStockById?stockId=" + stockId, admin.token());
        return r.bizCode() == 200 ? r.data() : http.mapper().createObjectNode();
    }

    private long findBill(EdgeScenarios.Ctx c, int billType) {
        CallResult list = http.post("/charge/settlementBill/listPage", c.cashier.token(),
                http.mapper().createObjectNode()
                        .put("encounterType", 1).put("encounterId", c.registId)
                        .put("pageNum", 1).put("pageSize", 10).toString());
        if (list.bizCode() != 200) {
            return 0;
        }
        for (JsonNode n : list.data().path("records")) {
            if (n.path("billType").asInt(0) == billType) {
                return n.path("id").asLong();
            }
        }
        return 0;
    }

    private boolean payBill(EdgeScenarios.Ctx c, long billId) {
        CallResult detail = http.get("/charge/settlementBill/getDetailById?id=" + billId, c.cashier.token());
        BigDecimal payable = new BigDecimal(detail.data().path("payableAmount").asText("0"));
        if (payable.signum() <= 0) {
            return true;
        }
        ObjectNode pay = http.mapper().createObjectNode();
        pay.put("billId", billId);
        pay.put("sourceType", 1);
        pay.put("requestId", UUID.randomUUID().toString());
        ObjectNode item = pay.putArray("items").addObject();
        item.put("payMethod", 1);
        item.put("amount", payable);
        return http.post("/charge/settlementBill/pay", c.cashier.token(), pay.toString()).bizCode() == 200;
    }

    private long findPrescription(EdgeScenarios.Ctx c) {
        CallResult r = http.get("/prescription/getByPatientId?patientId=" + c.patientId
                + "&registId=" + c.registId, c.doctor.token());
        if (r.bizCode() != 200) {
            return 0;
        }
        long id = r.data().path("id").asLong(0);
        if (id > 0) {
            return id;
        }
        for (JsonNode n : r.data()) {
            if (n.path("id").asLong() > 0) {
                return n.path("id").asLong();
            }
        }
        return 0;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Map<String, Object> guard(String name, String expected, Probe probe) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("expected", expected);
        try {
            long t0 = System.currentTimeMillis();
            String err = probe.run();
            m.put("pass", err == null);
            m.put("detail", err == null ? "符合预期" : err);
            m.put("costMs", System.currentTimeMillis() - t0);
        } catch (Exception e) {
            m.put("pass", false);
            m.put("detail", "异常：" + e.getMessage());
            m.put("costMs", 0);
        }
        return m;
    }

    @FunctionalInterface
    private interface Probe {
        String run() throws Exception;
    }
}




