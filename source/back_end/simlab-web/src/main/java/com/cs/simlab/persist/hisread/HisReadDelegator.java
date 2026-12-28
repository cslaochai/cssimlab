package com.cs.simlab.persist.hisread;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.common.http.ReadDelegator;
import com.cs.simlab.persist.hisread.mapper.HisReadMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * GET 读取的库直读委托：把「读 HIS」从接口切到直连 HIS 库。
 *
 * <p>口径：**读直连库、写走 HIS 接口**。凡是「某张表里的事实」（病区、床位、人员、目录、
 * 单据、报告……）都从库读，一条 SQL 取全，不受接口分页/数据范围影响；会话身份（当前登录人）、
 * 公钥、服务端算出来的东西没有表可读，仍走接口——本类对这些路径返回 {@code null}，
 * {@link JsonHttp#get} 就会照旧发 HTTP。
 *
 * <p>返回结果与接口同形（{@code {code:200,message:"success",data:[...]}}），调用点不用改：
 * 这也是为什么挂在 {@link JsonHttp} 入口而不是逐个 service 改。
 */
@Component
public class HisReadDelegator implements ReadDelegator {

    private static final Logger log = LoggerFactory.getLogger(HisReadDelegator.class);

    /** 出参时间格式：与 HIS CommonJacksonConfig 的 DATETIME/DATE/TIME_PATTERN 对齐。 */
    private static final DateTimeFormatter DATETIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final HisReadMapper mapper;
    private final ObjectMapper json = new ObjectMapper();

    public HisReadDelegator(HisReadMapper mapper) {
        this.mapper = mapper;
    }

    /** 注册到 JsonHttp：40 多个 service 各自 new 的实例都从这里拿到委托。 */
    @PostConstruct
    void register() {
        JsonHttp.setReadDelegator(this);
        log.info("HIS 读已切换为库直读：病区/床位/药品目录/检验检查目录/住院名单/结算单详情（会话身份、公钥、PDF 校验仍走接口）");
    }

    @Override
    public CallResult read(String path, String token) {
        if (path == null || path.isBlank()) {
            return null;
        }
        int q = path.indexOf('?');
        String base = q < 0 ? path : path.substring(0, q);
        String query = q < 0 ? "" : path.substring(q + 1);
        switch (base) {
            case "/patient/inpatient/ward/list":
                return ok(mapper.wards());
            case "/patient/inpatient/bed/list":
                return ok(mapper.beds(longParam(query, "wardId"), longParam(query, "deptId"),
                        intParam(query, "bedStatus")));
            case "/system/drug/selectList": {
                Integer type = intParam(query, "drugType");
                return ok(mapper.drugSelectList(type == null ? 1 : type));
            }
            case "/system/medical-item/laboratory/selectList":
                return ok(mapper.laboratorySelectList());
            case "/system/medical-item/inspection/selectList":
                return ok(mapper.inspectionSelectList());
            case "/patient/inpatient/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.max(1, intOr(intParam(query, "pageSize"), 10));
                Integer admitStatus = intParam(query, "admitStatus");
                Long deptId = longParam(query, "deptId");
                Long patientId = longParam(query, "patientId");
                List<Map<String, Object>> rows = mapper.admissionPage(admitStatus, deptId, patientId,
                        (pageNum - 1) * pageSize, pageSize);
                return okPage(rows, pageNum, pageSize, mapper.admissionCount(admitStatus, deptId, patientId));
            }
            case "/charge/settlementBill/getDetailById": {
                Long id = longParam(query, "id");
                Map<String, Object> bill = id == null ? null : mapper.settlementBill(id);
                if (bill == null) {
                    // 账单不存在：交回接口，让接口按业务口径回错误码，不在这里编 200
                    return null;
                }
                ObjectNode data = rowNode(bill);
                data.set("items", rowsArray(mapper.settlementBillItems(id)));
                data.set("txns", rowsArray(mapper.paymentTxns(id)));
                return okObject(data);
            }
            case "/schedule/slotList": {
                Long scheduleId = longParam(query, "scheduleId");
                return scheduleId == null ? null : ok(mapper.clinicSlots(scheduleId));
            }
            case "/prescription/getByPatientId": {
                Long patientId = longParam(query, "patientId");
                return patientId == null ? null : ok(mapper.prescriptions(patientId, longParam(query, "registId")));
            }
            case "/medicaltech/laboratory/getDetailById": {
                Long recordId = longParam(query, "recordId");
                Map<String, Object> record = recordId == null ? null : mapper.laboratoryRecord(recordId);
                if (record == null) {
                    return null;
                }
                ObjectNode data = json.createObjectNode();
                data.set("record", rowNode(record));
                data.set("results", rowsArray(mapper.laboratoryResults(recordId)));
                data.putNull("report");
                data.set("images", json.createArrayNode());
                return okObject(data);
            }
            case "/patient/inpatient/detail": {
                Long admissionId = longParam(query, "admissionId");
                Map<String, Object> admission = admissionId == null ? null : mapper.admissionDetail(admissionId);
                if (admission == null) {
                    return null;
                }
                Map<String, Object> summary = mapper.inpatientSummary(admissionId);
                ObjectNode data = json.createObjectNode();
                data.set("admission", rowNode(admission));
                data.set("summary", summary == null ? json.createObjectNode() : rowNode(summary));
                data.set("diagnoses", rowsArray(mapper.inpatientDiagnoses(admissionId)));
                data.set("operations", rowsArray(mapper.inpatientOperations(admissionId)));
                return okObject(data);
            }
            case "/system/ward/selectList":
                return ok(mapper.wardSelectList());
            case "/system/department/getById": {
                Long deptId = longParam(query, "deptId");
                Map<String, Object> dept = deptId == null ? null : mapper.departmentById(deptId);
                return dept == null ? null : okObject(rowNode(dept));
            }
            case "/patient/inpatient/transferRecord/listByAdmission": {
                Long admissionId = longParam(query, "admissionId");
                return admissionId == null ? null : ok(mapper.transfersByAdmission(admissionId));
            }
            case "/patient/inpatient/transferRecord/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.max(1, intOr(intParam(query, "pageSize"), 10));
                Integer status = intParam(query, "transferStatus");
                Long toDeptId = longParam(query, "toDeptId");
                Long fromDeptId = longParam(query, "fromDeptId");
                Long admissionId = longParam(query, "admissionId");
                return okPage(mapper.transferPage(status, toDeptId, fromDeptId, admissionId,
                        (pageNum - 1) * pageSize, pageSize), pageNum, pageSize,
                        mapper.transferCount(status, toDeptId, fromDeptId, admissionId));
            }
            case "/system/employee/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.max(1, intOr(intParam(query, "pageSize"), 10));
                List<Map<String, Object>> rows = mapper.employees(longParam(query, "deptId"),
                        textParam(query, "empName"), intParam(query, "status"),
                        intParam(query, "employmentStatus"), (pageNum - 1) * pageSize, pageSize);
                attachPosts(rows);
                return okPage(rows, pageNum, pageSize,
                        mapper.employeeCount(longParam(query, "deptId"), textParam(query, "empName"),
                                intParam(query, "status"), intParam(query, "employmentStatus")));
            }
            case "/emergency/wardSelectList":
                // 急诊病区下拉与住院病区下拉同源（EmergencyServiceImpl#wardSelectList 就是 inpatientFacadeService.listWards()）
                return ok(mapper.wardSelectList());
            case "/emergency/bedSelectList":
                return ok(mapper.beds(longParam(query, "wardId"), null, intParam(query, "bedStatus")));
            case "/charge/settlement/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.max(1, intOr(intParam(query, "pageSize"), 10));
                Long patientId = longParam(query, "patientId");
                String patientName = textParam(query, "patientName");
                Integer settlementStatus = intParam(query, "settlementStatus");
                List<Map<String, Object>> rows = mapper.insuranceSettlements(patientId, patientName,
                        settlementStatus, (pageNum - 1) * pageSize, pageSize);
                return okPage(rows, pageNum, pageSize,
                        mapper.insuranceSettlementCount(patientId, patientName, settlementStatus));
            }
            case "/charge/inpatient/account/dailyBill": {
                Long admissionId = longParam(query, "admissionId");
                if (admissionId == null) {
                    return null;
                }
                return dailyBill(admissionId, textParam(query, "beginDate"), textParam(query, "endDate"));
            }
            case "/emr/signCert/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.max(1, intOr(intParam(query, "pageSize"), 10));
                Long empId = longParam(query, "empId");
                Integer certStatus = intParam(query, "certStatus");
                Integer issuedMode = intParam(query, "issuedMode");
                String keyword = textParam(query, "keyword");
                List<Map<String, Object>> rows = mapper.signCerts(empId, certStatus, issuedMode, keyword,
                        (pageNum - 1) * pageSize, pageSize);
                return okPage(rows, pageNum, pageSize,
                        mapper.signCertCount(empId, certStatus, issuedMode, keyword));
            }
            case "/patient/death/register/admissions":
                return ok(mapper.deathAdmissions(textParam(query, "keyword"),
                        Math.min(200, Math.max(1, intOr(intParam(query, "limit"), 50)))));
            case "/patient/death/cert/getDetailById": {
                Long id = longParam(query, "id");
                Map<String, Object> cert = id == null ? null : mapper.deathCertDetail(id);
                if (cert == null) {
                    return null;
                }
                ObjectNode data = rowNode(cert);
                data.set("causes", rowsArray(mapper.deathCertCauses(id)));
                return okObject(data);
            }
            case "/patient/icu/bedBoard":
                return ok(mapper.icuBedBoard(longParam(query, "wardId")));
            case "/patient/icu/stay/admissions":
                return ok(mapper.icuAdmissionCandidates(textParam(query, "keyword"), longParam(query, "deptId"),
                        Math.min(200, Math.max(1, intOr(intParam(query, "limit"), 100)))));
            case "/medicaltech/ecg/getDetailByRecordId": {
                Long recordId = longParam(query, "recordId");
                // 1 = 检查报告（ReportTypeEnum.INSPECTION）
                return recordId == null ? null : inspectionDetail(recordId, 1);
            }
            case "/medicaltech/radiology/report/getDetailByRecordId": {
                Long recordId = longParam(query, "recordId");
                return recordId == null ? null : inspectionDetail(recordId, 1);
            }
            case "/patient/inpatient/operationApply/listByAdmission": {
                Long admissionId = longParam(query, "admissionId");
                return admissionId == null ? null : ok(mapper.operationApplies(admissionId));
            }
            case "/patient/inpatient/order/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.max(1, intOr(intParam(query, "pageSize"), 10));
                Long admissionId = longParam(query, "admissionId");
                Long patientId = longParam(query, "patientId");
                Integer orderType = intParam(query, "orderType");
                Integer orderStatus = intParam(query, "orderStatus");
                Integer orderClass = intParam(query, "orderClass");
                String orderGroup = textParam(query, "orderGroup");
                String keyword = textParam(query, "keyword");
                Integer pendingVerifyOnly = intParam(query, "pendingVerifyOnly");
                List<Map<String, Object>> rows = mapper.inpatientOrders(admissionId, patientId, orderType,
                        orderStatus, orderClass, orderGroup, keyword, pendingVerifyOnly,
                        (pageNum - 1) * pageSize, pageSize);
                return okPage(rows, pageNum, pageSize, mapper.inpatientOrderCount(admissionId, patientId,
                        orderType, orderStatus, orderClass, orderGroup, keyword, pendingVerifyOnly));
            }
            case "/charge/settlementBill/listPendingFees": {
                Integer encounterType = intParam(query, "encounterType");
                Long encounterId = longParam(query, "encounterId");
                if (encounterType == null || encounterId == null) {
                    return null;
                }
                List<Map<String, Object>> fees = mapper.pendingFeeRecords(encounterType, encounterId);
                BigDecimal total = BigDecimal.ZERO;
                for (Map<String, Object> fee : fees) {
                    total = total.add(decimal(fee.get("amount")));
                }
                BigDecimal gap = mapper.unpaidBillGap(encounterType, encounterId);
                ObjectNode data = json.createObjectNode();
                data.set("fees", rowsArray(fees));
                data.put("totalAmount", total);
                data.put("unpaidBillAmount", gap == null ? BigDecimal.ZERO : gap);
                return okObject(data);
            }
            case "/system/icd10/selectList":
                return ok(mapper.icd10SelectList(textParam(query, "keyword"),
                        intOr(intParam(query, "limit"), 50)));
            case "/system/dutyType/list": {
                // 「当前账号能不能管这条线」HIS 由 user.getRoles()/getDeptId() 判定：
                // admin 角色全通，其余看本账号科室是否等于归口科室
                boolean admin = "admin".equalsIgnoreCase(claimText(token, "currentRole"));
                Long myDept = claimLong(token, "deptId");
                List<Map<String, Object>> types = mapper.dutyTypes();
                for (Map<String, Object> type : types) {
                    long manageDeptId = field(type, "manageDeptId") instanceof Number n ? n.longValue() : 0L;
                    type.put("manageable", admin || (myDept != null && myDept == manageDeptId));
                }
                return ok(types);
            }
            case "/system/dutyPost/selectList":
                return ok(mapper.dutyPosts(longParam(query, "dutyTypeId"), intParam(query, "dutyScope"),
                        intParam(query, "orgType"), longParam(query, "orgId")));
            case "/system/department/tree":
                return okTree(mapper.departments());
            case "/system/employee/getById": {
                Long id = longParam(query, "id");
                Map<String, Object> row = id == null ? null : mapper.employeeById(id);
                if (row == null) {
                    return null;
                }
                List<Map<String, Object>> rows = new ArrayList<>();
                rows.add(row);
                attachPosts(rows);
                return okObject(rowNode(row));
            }
            case "/system/user/getById": {
                Long id = longParam(query, "id");
                Map<String, Object> row = id == null ? null : mapper.userById(id);
                if (row == null) {
                    return null;
                }
                ObjectNode user = rowNode(row);
                Object empId = field(row, "empId");
                ArrayNode roles = json.createArrayNode();
                if (empId instanceof Number n) {
                    for (String code : mapper.employeeRoleCodes(n.longValue())) {
                        roles.add(code);
                    }
                }
                user.set("roles", roles);
                return okObject(user);
            }
            case "/system/employee/simClinicRoster": {
                List<Map<String, Object>> doctors = mapper.clinicRosterDoctors();
                Map<Long, String> triage = new HashMap<>();
                for (Map<String, Object> row : mapper.clinicRosterTriage()) {
                    long deptId = field(row, "deptId") instanceof Number n ? n.longValue() : 0L;
                    Object name = field(row, "triageUsername");
                    triage.putIfAbsent(deptId, name == null ? null : String.valueOf(name));
                }
                for (Map<String, Object> row : doctors) {
                    long deptId = field(row, "deptId") instanceof Number n ? n.longValue() : 0L;
                    row.put("triageUsername", triage.get(deptId));
                }
                return ok(doctors);
            }
            case "/system/message/listPage": {
                // 消息按「发给我」取：接收人是 employeeId，不在 JWT 里，先由 userId 换
                Long userId = claimLong(token, "userId");
                Long receiverId = userId == null ? null : mapper.employeeIdOfUser(userId);
                if (receiverId == null) {
                    return null;
                }
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.max(1, intOr(intParam(query, "pageSize"), 10));
                Integer readStatus = intParam(query, "readStatus");
                Integer handleStatus = intParam(query, "handleStatus");
                String bizType = textParam(query, "bizType");
                String keyword = textParam(query, "keyword");
                List<Map<String, Object>> rows = mapper.messages(receiverId, readStatus, handleStatus,
                        bizType, keyword, (pageNum - 1) * pageSize, pageSize);
                return okPage(rows, pageNum, pageSize,
                        mapper.messageCount(receiverId, readStatus, handleStatus, bizType, keyword));
            }
            case "/medicaltech/inspection/getDetailById": {
                Long recordId = longParam(query, "recordId");
                return recordId == null ? null : inspectionRecordDetail(recordId);
            }
            case "/patient/matchByIdCard": {
                String idCard = textParam(query, "idCard");
                if (idCard == null) {
                    return null;
                }
                Map<String, Object> row = mapper.patientByIdCard(idCard.trim().toUpperCase());
                // 没命中不是错误：接口出参就是 data=null，建档页据此走新建
                ObjectNode data = row == null ? null : rowNode(row);
                if (data != null && field(row, "phone") != null) {
                    data.put("phoneMasked", maskPhone(text(field(row, "phone"))));
                    data.remove("phone");
                }
                return okNullable(data);
            }
            case "/supplies/consumable/selectList":
                return ok(mapper.consumableSelectList());
            case "/pharmacy/getStockById": {
                Long stockId = longParam(query, "stockId");
                Map<String, Object> row = stockId == null ? null : mapper.drugStock(stockId);
                return row == null ? null : okObject(rowNode(row));
            }
            case "/patient/inpatient/record/listPage": {
                Long admissionId = longParam(query, "admissionId");
                if (admissionId == null) {
                    return null;
                }
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.max(1, intOr(intParam(query, "pageSize"), 10));
                Integer recordType = intParam(query, "recordType");
                Integer recordStatus = intParam(query, "recordStatus");
                List<Map<String, Object>> rows = mapper.inpatientRecords(admissionId, recordType,
                        recordStatus, (pageNum - 1) * pageSize, pageSize);
                return okPage(rows, pageNum, pageSize,
                        mapper.inpatientRecordCount(admissionId, recordType, recordStatus));
            }
            case "/patient/inpatient/record/detail": {
                Long id = longParam(query, "id");
                Map<String, Object> row = id == null ? null : mapper.inpatientRecord(id);
                if (row == null) {
                    return null;
                }
                ObjectNode data = rowNode(row);
                // 与 InpatientRecordDetailVO 同形：顶层就是文书本身，缺要素明细数组（页面不用）
                data.set("elements", json.createArrayNode());
                return okObject(data);
            }
            case "/emr/getRecordDetailById": {
                Long recordId = longParam(query, "recordId");
                Map<String, Object> record = recordId == null ? null : mapper.medicalRecord(recordId);
                if (record == null) {
                    return null;
                }
                ObjectNode data = json.createObjectNode();
                data.set("record", rowNode(record));
                data.set("prescriptions", rowsArray(mapper.prescriptionsByRecord(recordId)));
                data.set("inspectionApplies", rowsArray(mapper.inspectionAppliesByRecord(recordId)));
                data.set("laboratoryApplies", rowsArray(mapper.laboratoryAppliesByRecord(recordId)));
                return okObject(data);
            }
            case "/patient/daySurgery/itemSelectList":
                return ok(mapper.daySurgeryItems(longParam(query, "deptId")));
            case "/patient/dischargeDrug/selectList": {
                Long admissionId = longParam(query, "admissionId");
                return admissionId == null ? null : ok(mapper.dischargeDrugs(admissionId));
            }
            case "/charge/ybChronic/catalogSelectList":
                return ok(mapper.chronicCatalogSelectList());
            case "/nursing/schedule/nursingShifts": {
                List<Map<String, Object>> shifts = mapper.nursingShifts();
                // 夜班判定同 BizScheduleServiceImpl#isNightShift：起班早于 08:00 或不早于 16:00
                for (Map<String, Object> shift : shifts) {
                    String start = text(field(shift, "startTime"));
                    shift.put("night", start != null && start.length() >= 5
                            && (start.compareTo("08:00") < 0 || start.compareTo("16:00") >= 0));
                }
                return ok(shifts);
            }
            case "/patient/death/cert/admissionBase": {
                Long admissionId = longParam(query, "admissionId");
                Map<String, Object> row = admissionId == null ? null : mapper.deathPatientSnapshot(admissionId);
                return row == null ? null : okObject(rowNode(row));
            }
            case "/patient/death/register/base": {
                Long admissionId = longParam(query, "admissionId");
                Map<String, Object> row = admissionId == null ? null : mapper.deathRegisterBase(admissionId);
                return row == null ? null : okObject(rowNode(row));
            }
            case "/patient/inpatient/operationCount/getByApply": {
                Long applyId = longParam(query, "applyId");
                Map<String, Object> row = applyId == null ? null : mapper.operationCountByApply(applyId);
                if (row == null) {
                    return okNullable(null);
                }
                ObjectNode data = rowNode(row);
                // 清点明细与派生计数页面才用，仿真只判"清点单在不在"，给空数组不虚报数字
                data.set("items", json.createArrayNode());
                data.put("itemCount", 0);
                return okObject(data);
            }
            default:
                // 没有表可读（会话身份、公钥、PDF 校验、服务端计算结果…）：交回 HTTP
                return null;
        }
    }

    /**
     * 住院日清单：净额记账行按天聚合（口径同 InpatientAccountServiceImpl#dailyBill）。
     *
     * <p>只看「这天发生过这笔费用」，不看结算状态——结算完清单变空是一线最典型的投诉；
     * 红冲是另写一行负数、不动原行，所以负行照样带出来，否则合计比实际应收大。
     */
    private CallResult dailyBill(long admissionId, String beginDate, String endDate) {
        List<Map<String, Object>> rows = mapper.inpatintFeeRecords(admissionId, beginDate, endDate);
        java.util.TreeMap<String, ObjectNode> byDay = new java.util.TreeMap<>();
        BigDecimal total = BigDecimal.ZERO;
        int itemCount = 0;
        for (Map<String, Object> row : rows) {
            LocalDateTime bookTime = asLocalDateTime(row.get("book_time"));
            String day = bookTime == null ? null : bookTime.format(DATE_FMT);
            if (day == null || outOfRange(day, beginDate, endDate)) {
                continue;
            }
            ObjectNode dayNode = byDay.get(day);
            if (dayNode == null) {
                dayNode = json.createObjectNode();
                dayNode.put("date", day);
                dayNode.put("dayTotal", BigDecimal.ZERO);
                dayNode.putArray("items");
                byDay.put(day, dayNode);
            }
            Integer itemType = asInt(row.get("item_type"));
            BigDecimal amount = decimal(row.get("amount"));
            ObjectNode item = json.createObjectNode();
            item.put("feeNo", text(row.get("fee_no")));
            item.put("itemType", itemType == null ? 0 : itemType);
            item.put("itemTypeName", itemTypeName(itemType));
            item.put("itemCode", text(row.get("item_code")));
            item.put("itemName", text(row.get("item_name")));
            item.put("specification", text(row.get("specification")));
            item.put("unit", text(row.get("unit")));
            item.put("quantity", decimal(row.get("quantity")));
            item.put("price", decimal(row.get("price")));
            item.put("amount", amount);
            item.put("occurTime", bookTime.format(DATETIME_FMT));
            item.put("sourceNo", text(row.get("source_no")));
            ((ArrayNode) dayNode.get("items")).add(item);
            dayNode.put("dayTotal", dayNode.get("dayTotal").decimalValue().add(amount));
            total = total.add(amount);
            itemCount++;
        }

        Map<String, Object> head = mapper.admissionHead(admissionId);
        ObjectNode data = json.createObjectNode();
        data.put("admissionId", String.valueOf(admissionId));
        data.put("admissionNo", head == null ? null : text(head.get("admissionNo")));
        data.put("patientName", head == null ? null : text(head.get("patientName")));
        data.put("beginDate", byDay.isEmpty() ? null : byDay.keySet().iterator().next());
        data.put("endDate", byDay.isEmpty() ? null : byDay.lastKey());
        data.put("totalAmount", total);
        data.put("itemCount", itemCount);
        ArrayNode days = json.createArrayNode();
        for (ObjectNode dayNode : byDay.values()) {
            days.add(dayNode);
        }
        data.set("days", days);
        return okObject(data);
    }

    private boolean outOfRange(String day, String beginDate, String endDate) {
        if (beginDate != null && !beginDate.isBlank() && day.compareTo(beginDate) < 0) {
            return true;
        }
        return endDate != null && !endDate.isBlank() && day.compareTo(endDate) > 0;
    }

    private LocalDateTime asLocalDateTime(Object v) {
        if (v instanceof LocalDateTime t) {
            return t;
        }
        if (v instanceof Timestamp ts) {
            return ts.toLocalDateTime();
        }
        if (v instanceof LocalDate d) {
            return d.atStartOfDay();
        }
        if (v instanceof java.sql.Date sd) {
            return sd.toLocalDate().atStartOfDay();
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                return LocalDateTime.parse(s.trim().replace(' ', 'T'));
            } catch (RuntimeException e) {
                return null;
            }
        }
        return null;
    }

    private BigDecimal decimal(Object v) {
        if (v instanceof BigDecimal bd) {
            return bd;
        }
        if (v instanceof Number n) {
            return new BigDecimal(n.toString());
        }
        if (v == null) {
            return BigDecimal.ZERO;
        }
        try {
            return new BigDecimal(String.valueOf(v));
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    private Integer asInt(Object v) {
        return v instanceof Number n ? n.intValue() : null;
    }

    private String text(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    /** 收费项目大类文案（同 cslk 的 PaymentItemTypeEnum：1 诊查 2 西药 3 中成药 4 中药饮片 5 检查 6 检验 7 治疗 8 耗材 9 手术）。 */
    private String itemTypeName(Integer code) {
        if (code == null) {
            return "";
        }
        return switch (code) {
            case 1 -> "门诊诊查费";
            case 2 -> "西药";
            case 3 -> "中成药";
            case 4 -> "中药饮片";
            case 5 -> "检查";
            case 6 -> "检验";
            case 7 -> "治疗";
            case 8 -> "耗材材料";
            case 9 -> "手术费";
            default -> "";
        };
    }

    /**
     * 心电/放射详情：记录头 + 最新报告拼成一个扁平对象（HIS 出参就是扁平的）。
     *
     * <p>两处键改名必须留着：记录行的 {@code id} 改成 {@code recordId}、报告行的 {@code id} 改成
     * {@code reportId}——调用方会先读 {@code data.id} 当报告主键（JourneyRunner 放射报告那段就是），
     * 留着记录 id 会被拿去当报告 id 去审签。
     */
    /** 检查详情（/medicaltech/inspection/getDetailById）：{@code record}/{@code report} 分包，与 InspectionDetailVO 同形。 */
    private CallResult inspectionRecordDetail(long recordId) {
        Map<String, Object> rec = mapper.inspectionRecord(recordId);
        if (rec == null) {
            return null;
        }
        ObjectNode data = json.createObjectNode();
        data.set("record", rowNode(rec));
        Map<String, Object> rep = mapper.inspectionReport(recordId, 1);
        data.set("report", rep == null ? json.nullNode() : rowNode(rep));
        data.set("images", json.createArrayNode());
        return okObject(data);
    }

    private CallResult inspectionDetail(long recordId, int reportType) {
        Map<String, Object> rec = mapper.inspectionRecord(recordId);
        if (rec == null) {
            return null;
        }
        ObjectNode data = rowNode(rec);
        JsonNode recId = data.remove("id");
        if (recId != null) {
            data.set("recordId", recId);
        }
        Map<String, Object> rep = mapper.inspectionReport(recordId, reportType);
        if (rep != null) {
            ObjectNode r = rowNode(rep);
            JsonNode repId = r.remove("id");
            if (repId != null) {
                r.set("reportId", repId);
            }
            r.fields().forEachRemaining(e -> data.set(e.getKey(), e.getValue()));
        }
        return okObject(data);
    }

    /** 库行 → 接口同形的分页响应（{@code data = {records, total, pages, current, size}}）。 */
    private CallResult okPage(List<Map<String, Object>> rows, int pageNum, int pageSize, long total) {
        ObjectNode body = json.createObjectNode();
        body.put("code", 200);
        body.put("message", "success");
        ObjectNode data = body.putObject("data");
        data.set("records", rowsArray(rows));
        data.put("total", total);
        data.put("pages", total <= 0 ? 0 : (int) ((total + pageSize - 1) / pageSize));
        data.put("current", pageNum);
        data.put("size", pageSize);
        return new CallResult(200, "library", body, 0L);
    }

    /** 库行 → 接口同形的成功响应。id 类字段转字符串（HIS 出参用 ToStringSerializer 防 JS 丢精度）。 */
    private CallResult ok(List<Map<String, Object>> rows) {
        ObjectNode body = json.createObjectNode();
        body.put("code", 200);
        body.put("message", "success");
        body.set("data", rowsArray(rows));
        return new CallResult(200, "library", body, 0L);
    }

    /** 科室扁平行 → 树（同 SysDepartmentServiceImpl#tree：parentId=0 或无父节点即根）。 */
    private CallResult okTree(List<Map<String, Object>> rows) {
        Map<Long, ObjectNode> byId = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            if (row.get("id") instanceof Number n) {
                byId.put(n.longValue(), rowNode(row));
            }
        }
        ArrayNode roots = json.createArrayNode();
        for (Map<String, Object> row : rows) {
            if (!(row.get("id") instanceof Number n)) {
                continue;
            }
            ObjectNode node = byId.get(n.longValue());
            long parentId = field(row, "parentId") instanceof Number p ? p.longValue() : 0L;
            ObjectNode parent = byId.get(parentId);
            if (parentId == 0L || parent == null || parent == node) {
                roots.add(node);
                continue;
            }
            JsonNode children = parent.get("children");
            ArrayNode array = children instanceof ArrayNode a ? a : json.createArrayNode();
            array.add(node);
            parent.set("children", array);
        }
        ObjectNode body = json.createObjectNode();
        body.put("code", 200);
        body.put("message", "success");
        body.set("data", roots);
        return new CallResult(200, "library", body, 0L);
    }

    /** JWT 声明原文（不验签，只读 payload；取不到返回 null）。 */
    private String claimText(String token, String name) {
        if (token == null || token.isBlank()) {
            return null;
        }
        String[] parts = token.split("\\.");
        if (parts.length < 2) {
            return null;
        }
        try {
            String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
            JsonNode node = json.readTree(payload);
            JsonNode value = node.get(name);
            return value == null || value.isNull() ? null : value.asText();
        } catch (Exception e) {
            log.debug("JWT 声明解析失败（{}）：{}", name, e.getMessage());
            return null;
        }
    }

    private Long claimLong(String token, String name) {
        String v = claimText(token, name);
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 单对象出参（详情类接口）：{@code data} 一个对象，调用方自己往里塞子表。 */
    private CallResult okObject(ObjectNode data) {
        ObjectNode body = json.createObjectNode();
        body.put("code", 200);
        body.put("message", "success");
        body.set("data", data);
        return new CallResult(200, "library", body, 0L);
    }

    /** 查不到也要回 200 + data:null（接口出参就是 null，别交回 HTTP 拖慢流程）。 */
    private CallResult okNullable(ObjectNode data) {
        ObjectNode body = json.createObjectNode();
        body.put("code", 200);
        body.put("message", "success");
        body.set("data", data == null ? json.nullNode() : data);
        return new CallResult(200, "library", body, 0L);
    }

    /** 手机号打码（与 HIS SensitiveMaskUtil 同形：前 3 + **** + 后 4）。 */
    private String maskPhone(String phone) {
        if (phone == null || phone.length() < 7) {
            return phone;
        }
        return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 4);
    }

    private ArrayNode rowsArray(List<Map<String, Object>> rows) {
        ArrayNode data = json.createArrayNode();
        for (Map<String, Object> row : rows) {
            data.add(rowNode(row));
        }
        return data;
    }

    /** 单行 → 接口同形对象（列名下划线转驼峰，id 类转字符串）。 */
    private ObjectNode rowNode(Map<String, Object> row) {
        ObjectNode node = json.createObjectNode();
        for (Map.Entry<String, Object> e : row.entrySet()) {
            String key = camel(e.getKey());
            Object v = e.getValue();
            if (v == null) {
                node.putNull(key);
            } else if (v instanceof LocalDateTime t) {
                // 与 HIS 出参口径逐字一致（CommonJacksonConfig：yyyy-MM-dd HH:mm:ss），
                // 别让库直读吐 ISO 的 T 分隔，调用方按空格格式解析会静默退回兜底时间
                node.put(key, t.format(DATETIME_FMT));
            } else if (v instanceof LocalDate d) {
                node.put(key, d.format(DATE_FMT));
            } else if (v instanceof Timestamp ts) {
                node.put(key, ts.toLocalDateTime().format(DATETIME_FMT));
            } else if (v instanceof java.sql.Date sd) {
                node.put(key, sd.toLocalDate().format(DATE_FMT));
            } else if (v instanceof java.sql.Time st) {
                node.put(key, st.toLocalTime().format(TIME_FMT));
            } else if (v instanceof List<?> list) {
                ArrayNode arr = json.createArrayNode();
                for (Object o : list) {
                    if (o instanceof Map<?, ?> mm) {
                        Map<String, Object> cast = new LinkedHashMap<>();
                        mm.forEach((k, vv) -> cast.put(String.valueOf(k), vv));
                        arr.add(rowNode(cast));
                    } else if (o != null) {
                        arr.addPOJO(o);
                    }
                }
                node.set(key, arr);
            } else if (v instanceof BigDecimal bd) {
                // 金额/单价：原样保留小数（转 long 会把 0.50 截成 0）
                if (isIdKey(key)) {
                    node.put(key, bd.toPlainString());
                } else {
                    node.put(key, bd);
                }
            } else if (v instanceof Double d) {
                node.put(key, d);
            } else if (v instanceof Float f) {
                node.put(key, f);
            } else if (isIdKey(key) && v instanceof Number n) {
                node.put(key, String.valueOf(n.longValue()));
            } else if (v instanceof Number n) {
                node.put(key, n.longValue());
            } else if (v instanceof Boolean b) {
                node.put(key, b);
            } else {
                node.put(key, String.valueOf(v));
            }
        }
        return node;
    }

    /** {@code payable_amount} → {@code payableAmount}；已是驼峰的原样返回。 */
    private String camel(String column) {
        if (column == null || column.indexOf('_') < 0) {
            return column;
        }
        StringBuilder sb = new StringBuilder(column.length());
        boolean upper = false;
        for (int i = 0; i < column.length(); i++) {
            char c = column.charAt(i);
            if (c == '_') {
                upper = true;
            } else if (upper) {
                sb.append(Character.toUpperCase(c));
                upper = false;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 员工行挂上岗位子数组 {@code posts}（HIS 出参里岗位是嵌套的，库读要自己拼）。 */
    private void attachPosts(List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (row.get("id") instanceof Number n) {
                ids.add(n.longValue());
            }
        }
        if (ids.isEmpty()) {
            return;
        }
        Map<Long, List<Map<String, Object>>> byEmp = new HashMap<>();
        for (Map<String, Object> post : mapper.employeePosts(ids)) {
            Object empId = field(post, "employeeId");
            long key = empId instanceof Number n ? n.longValue() : 0L;
            byEmp.computeIfAbsent(key, k -> new ArrayList<>()).add(post);
        }
        for (Map<String, Object> row : rows) {
            long empId = row.get("id") instanceof Number n ? n.longValue() : 0L;
            row.put("posts", byEmp.getOrDefault(empId, List.of()));
        }
    }

    /** 库行取列：Map 的键是列名原文（下划线），统一按驼峰名取，避免两种写法各查一半。 */
    private Object field(Map<String, Object> row, String name) {
        if (row == null || row.isEmpty()) {
            return null;
        }
        Object direct = row.get(name);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (name.equals(camel(e.getKey()))) {
                return e.getValue();
            }
        }
        return null;
    }

    /** URL 参数原文（中文按 UTF-8 解回，别把 %E5%BC%A0 直接塞进 LIKE）。 */
    private String textParam(String query, String name) {
        String v = param(query, name);
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return URLDecoder.decode(v, StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            return v;
        }
    }

    private int intOr(Integer v, int fallback) {
        return v == null ? fallback : v;
    }

    private boolean isIdKey(String key) {
        return key.endsWith("Id") || "id".equals(key);
    }

    private Long longParam(String query, String name) {
        String v = param(query, name);
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Integer intParam(String query, String name) {
        String v = param(query, name);
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String param(String query, String name) {
        if (query == null || query.isBlank()) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            if (pair.substring(0, eq).equals(name)) {
                return pair.substring(eq + 1);
            }
        }
        return null;
    }
}



