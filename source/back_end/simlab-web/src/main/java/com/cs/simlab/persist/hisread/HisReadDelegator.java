package com.cs.simlab.persist.hisread;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.common.http.ReadDelegator;
import com.cs.simlab.persist.hisread.mapper.HisReadMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.temporal.ChronoUnit;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

    /** 站点类型（码值→文案，同 cslk 的 RobotStationTypeEnum；库表只存码值）。 */
    private static final String[][] ROBOT_STATION_TYPES = {
            {"1", "护士站"}, {"2", "药房"}, {"3", "静配中心"}, {"4", "医技"}, {"5", "消毒供应"},
            {"6", "库房"}, {"7", "被服洗涤"}, {"8", "充电桩"}, {"9", "中转驿站"}};

    /** 配送品类与单箱基准重量（同 cslk 的 RobotGoodsTypeEnum：code 就是品类文本）。 */
    private static final Object[][] ROBOT_GOODS_TYPES = {
            {"药品", 3.6, "12 瓶 250ml 输液（周转箱半箱）"},
            {"标本", 2.0, "50 管试管（含转运架与冰袋）"},
            {"耗材", 4.0, "敷料/注射器整箱（40×30×25 周转箱七分满）"},
            {"器械包", 5.0, "单套手术器械（灭菌后含器械盒）"},
            {"被服", 6.0, "2 套床单被套（一袋）"}};

    /** 配送优先级（同 cslk 的 RobotDispatchPriorityEnum：1 常规 2 批量补货 3 急送）。 */
    private static final String[][] ROBOT_PRIORITIES = {{"1", "常规"}, {"2", "批量补货"}, {"3", "急送"}};

    /** 单车额定载重(kg)，同 cslk 的 RobotDispatchConst#NOMINAL_PAYLOAD_KG。 */
    private static final double NOMINAL_PAYLOAD_KG = 15.0d;

    /** 医保目录类别文案（同 cslk 的 FeeCatalogTypeEnum：0 自费 1 甲类 2 乙类 3 丙类）。 */
    private static final String[] FEE_CATALOG_NAMES = {"自费", "甲类", "乙类", "丙类"};
    /** 静脉类给药途径关键词（与 IvInfusionFacadeServiceImpl 同一口径）。 */
    private static final List<String> IV_ROUTE_KEYWORDS = List.of("静脉", "静滴", "静注", "静推", "泵入");
    /** 手术室护士角色码（OperationRoleConst.THEATRE_NURSE_ROLE_CODE）。 */
    private static final String OPERATION_THEATRE_NURSE_ROLE = "10042";
    /** 麻醉医师角色码（OperationRoleConst.ANESTHETIST_ROLE_CODE）。 */
    private static final String OPERATION_ANESTHETIST_ROLE = "10041";
    /** 技术授权类别（TechAuthCategoryEnum）：1 手术、2 麻醉。 */
    private static final int TECH_AUTH_SURGERY = 1;
    private static final int TECH_AUTH_ANESTHESIA = 2;
    /** 逐项授权的起始级别：三、四级手术必须 item_scope 里有这个术式。 */
    private static final int TECH_AUTH_ITEM_FROM_LEVEL = 3;
    /** 助手只要求「有手术类授权」，不设级别门槛。 */
    private static final int TECH_AUTH_BASE_LEVEL = 1;
    /** 岗位类型（StaffTypeEnum.DOCTOR）。 */
    private static final int STAFF_TYPE_DOCTOR = 1;

    /** 岗位类别（同 cslk 的 StaffTypeEnum 码值）。 */
    private static final String[] STAFF_TYPE_LABELS =
            {"", "医生", "护理", "医技", "药学", "收费", "行政其他", "护工护理辅助"};

    /** 排班发布状态（同 cslk 的 PublishStatusEnum）。 */
    private static final String[] PUBLISH_STATUS_LABELS = {"草稿", "待审核", "已发布", "调班中", "已变更"};

    /** 出勤状态（同 cslk 的 StaffDutyStatusEnum）。 */
    private static final String[] DUTY_STATUS_LABELS = {"", "上班", "休息", "请假", "培训", "停班"};
    /** ASA 分级（AsaGradeEnum）。 */
    private static final String[] ASA_GRADE_LABELS = {"", "Ⅰ级", "Ⅱ级", "Ⅲ级", "Ⅳ级", "Ⅴ级"};
    private static final String[] MALLAMPATI_LABELS = {"", "Ⅰ", "Ⅱ", "Ⅲ", "Ⅳ"};
    private static final String[] NECK_MOBILITY_LABELS = {"", "正常", "受限", "强直"};
    /** 禁食状态（NpoStatusEnum，0 起）。 */
    private static final String[] NPO_LABELS = {"未禁食", "已按要求禁食", "急诊饱胃"};
    /** 访视结论（VisitConclusionEnum，1 起）。 */
    private static final String[] VISIT_CONCLUSION_LABELS = {"", "可施行麻醉", "暂缓手术", "需会诊/进一步评估"};
    /** 访视状态（AnesthesiaVisitStatusEnum，0 起）。 */
    private static final String[] VISIT_STATUS_LABELS = {"草稿", "已完成"};
    /** 麻醉记录状态（AnesthesiaRecordStatusEnum，0 起）。 */
    private static final String[] ANESTHESIA_RECORD_STATUS_LABELS = {"记录中", "已提交", "已审核"};
    /** 气道装置（AirwayDeviceEnum，0 起）。 */
    private static final String[] AIRWAY_DEVICE_LABELS = {"无（保留自主呼吸）", "气管插管", "喉罩", "面罩", "其他"};
    /** 通气方式（VentilationModeEnum，1 起）。 */
    private static final String[] VENTILATION_LABELS = {"", "自主呼吸", "辅助通气", "控制通气"};
    /** 麻醉效果（AnesthesiaEffectEnum，1 起）。 */
    private static final String[] ANESTHESIA_EFFECT_LABELS = {"", "满意", "欠佳", "失败改麻醉方式"};
    /** 术后去向（PostopDispositionEnum，1 起）。 */
    private static final String[] POSTOP_DISPOSITION_LABELS = {"", "回病房", "入PACU", "入ICU"};
    /** 麻醉计费状态（AnesthesiaChargeStatusEnum，0 起）。 */
    private static final String[] ANESTHESIA_CHARGE_STATUS = {"未计费", "已计费", "计费失败"};
    /** 住院结算单状态（InpatientSettleStatusEnum）。 */
    private static final String[] INPATIENT_SETTLE_STATUS_LABELS = {"", "已结清", "欠费", "已作废"};
    /** 结算方式（SettlementModeEnum）。 */
    private static final String[] SETTLEMENT_MODE_LABELS = {"", "自费", "医保"};
    /** 住院欠费管控参数键（同 SystemConfigKeyConst.CHARGE_ARREARS_*）。 */
    private static final String ARREARS_WARN_LINE = "charge.arrears.warn_line";
    private static final String ARREARS_STOP_LINE = "charge.arrears.stop_line";
    private static final String ARREARS_STOP_ENABLED = "charge.arrears.stop_enabled";
    private static final String ARREARS_STOP_CLASSES = "charge.arrears.stop_classes";
    private static final String ARREARS_GREEN_CHANNEL_EXEMPT = "charge.arrears.green_channel_exempt";

    /** 护理班次（字典 his_nursing_shift：1 白班 / 2 小夜班 / 3 大夜班）。 */
    private static final String[] NURSING_SHIFT_LABELS = {"", "白班", "小夜班", "大夜班"};
    /** 是否（YesOrNoEnum：0 否 / 1 是）。 */
    private static final String[] YES_NO_LABELS = {"否", "是"};
    /** 急诊状态（EmergencyStatusEnum）。 */
    private static final String[] EMERGENCY_STATUS_LABELS = {"未知状态", "候诊", "诊治中", "留观", "转住院", "离院", "死亡"};
    /** 急诊分诊级别（EmergencyTriageLevelEnum，1 起）。 */
    private static final String[] EMERGENCY_TRIAGE_LABELS = {"", "I级濒危", "II级危重", "III级急症", "IV级非急症"};

    /** 急诊医生指派方式（EmergencyAssignTypeEnum，0 起）。 */
    private static final String[] EMERGENCY_ASSIGN_TYPE_LABELS =
            {"历史未记", "登记指定", "系统派单", "入池待派单", "接诊认领", "交班承接"};

    /** 急诊意识状态（EmergencyConsciousnessEnum，1 起；null 显示空串＝未采）。 */
    private static final String[] EMERGENCY_CONSCIOUSNESS_LABELS =
            {"", "清楚", "对声音有反应", "对疼痛有反应", "无反应"};

    /** 日间手术状态（DaySurgeryStatusEnum，1 起）。 */
    private static final String[] DAY_SURGERY_STATUS_LABELS =
            {"", "待评估", "评估通过", "已安排", "术后观察", "已出院", "已取消", "已转住院"};

    /** 日间手术离院方式（DaySurgeryLeaveTypeEnum，1 起）。 */
    private static final String[] DAY_SURGERY_LEAVE_TYPE_LABELS =
            {"", "按时离院", "转普通住院", "非计划再入院"};

    /** 死亡证明状态（DeathCertStatusEnum，1 起）。 */
    private static final String[] DEATH_CERT_STATUS_LABELS = {"", "草稿", "已审核", "已开具", "已作废"};

    /** 膳食方案（DietPlanVO 的 source_text / diet_category_text / route_text / plan_status_text）。 */
    private static final String[] DIET_PLAN_SOURCE_LABELS = {"", "医嘱派生", "营养师登记"};
    private static final String[] DIET_CATEGORY_LABELS = {"", "基本饮食", "治疗饮食", "诊断试验饮食", "营养支持"};
    private static final String[] DIET_ROUTE_LABELS = {"", "口服", "管饲", "静脉（肠外）"};
    private static final String[] DIET_PLAN_STATUS_LABELS = {"", "执行中", "已停止", "已作废"};
    /** 营养科接收状态（0 起） */
    private static final String[] DIET_CONFIRM_STATUS_LABELS = {"待接收", "已接收", "已退回"};

    /** 餐单（MealOrderVO 的 meal_type_text / deliver_status_text）。 */
    private static final String[] MEAL_TYPE_LABELS = {"", "早餐", "午餐", "晚餐", "加餐"};
    /** 配餐状态（0 起） */
    private static final String[] MEAL_DELIVER_STATUS_LABELS = {"待配餐", "已配餐", "已配送", "已签收", "已取消"};

    /** 会诊（ConsultationVO 的 type/status/category 文案；状态 0 起、类别 1 起）。 */
    private static final String[] CONSULT_STATUS_LABELS = {"待应答", "已完成", "已取消", "已应答"};
    private static final String[] CONSULT_TYPE_LABELS = {"", "科内会诊", "科间会诊", "全院会诊"};
    private static final String[] CONSULT_CATEGORY_LABELS = {"", "普通会诊", "营养会诊", "药学会诊", "其他专科会诊"};

    /** 设备维保（MaintainTypeEnum / MaintainResponsibleEnum / MaintainPlanStatusEnum / MaintainOrderStatusEnum）。 */
    private static final String[] MAINTAIN_TYPE_LABELS = {"", "保养", "维修", "巡检"};
    private static final String[] MAINTAIN_RESPONSIBLE_LABELS = {"", "原厂保修", "第三方维保", "设备科自修"};
    private static final String[] MAINTAIN_PLAN_STATUS_LABELS = {"", "待执行", "已派工", "已完成", "已取消"};
    private static final String[] MAINTAIN_ORDER_STATUS_LABELS = {"", "待派工", "已派工", "已完成", "已作废"};
    /** 维保结果（TreatmentRecordStatusEnum 正常/异常，0 起） */
    private static final String[] TREATMENT_NORMAL_LABELS = {"异常", "正常"};

    /** 物联网事件（IotEventLevelEnum / IotEventHandleStatusEnum，均 0/1 起连续）。 */
    private static final String[] IOT_EVENT_LEVEL_LABELS = {"", "提示", "警告", "严重"};
    private static final String[] IOT_EVENT_HANDLE_LABELS = {"未处理", "已处理", "已忽略"};
    /** 未定级时的应接诊时限（同 EmergencyWaitPolicy#DEFAULT_WHEN_NO_LEVEL）。 */
    private static final int EMERGENCY_DEFAULT_SEEN_MINUTES = 30;
    /** 手术申请状态（OperationApplyStatusEnum）。 */
    private static final String[] OPERATION_APPLY_STATUS = {"待排期", "已排期", "术前核对完成", "已完成", "已取消"};
    /** 麻醉方式（OperationAnesthesiaMethodEnum，1 起）。 */
    private static final String[] ANESTHESIA_METHOD_LABELS = {"", "全身麻醉", "椎管内麻醉", "神经阻滞麻醉", "局部麻醉", "其他"};
    /** 住院状态（AdmitStatusEnum）。 */
    private static final String[] ADMIT_STATUS_LABELS = {"已出院", "在院"};
    /** 手术审批状态（OperationApprovalStatusEnum）。 */
    private static final String[] OPERATION_APPROVAL_LABELS = {"待审批", "科主任已通过", "医务科已通过", "已驳回"};
    /** 排台阶段（OperationScheduleStageEnum）。 */
    private static final String[] OPERATION_STAGE_LABELS = {"未排台", "已占位", "已定版"};
    /** 手术级别 / 切口等级字典（DictTypeConst.OPERATION_LEVEL / INCISION_LEVEL）。 */
    private static final String DICT_OPERATION_LEVEL = "his_operation_level";
    private static final String DICT_INCISION_LEVEL = "his_incision_level";

    /** 治疗项目类型字典（同 cslk 的 DictTypeConst.TREATMENT_ITEM_TYPE）。 */
    private static final String TREATMENT_ITEM_TYPE_DICT = "his_treatment_item_type";

    /** 借用紧急程度（同 cslk 的 DeviceRentalUrgencyEnum：1 普通 2 紧急 3 急救）。 */
    private static final String[] DEVICE_RENTAL_URGENCY = {"普通", "紧急", "急救"};

    /** 借用单状态（同 DeviceRentalOrderStatusEnum）。 */
    private static final String[] DEVICE_RENTAL_ORDER_STATUS =
            {"待审批", "待发放", "使用中", "待验收", "已完成", "已取消", "已驳回"};

    /** 借用明细状态（同 DeviceRentalItemStatusEnum）。 */
    private static final String[] DEVICE_RENTAL_ITEM_STATUS =
            {"待发放", "使用中", "待验收", "已归还", "已取消"};

    /** 体检套餐定价审核状态（同 CheckupPackageReviewStatusEnum，0 起）。 */
    private static final String[] CHECKUP_PACKAGE_REVIEW_LABELS =
            {"草稿", "待审核", "已生效", "已驳回"};

    /** 体检报告状态（同 CheckupReportStatusEnum，0 起）。 */
    private static final String[] CHECKUP_REPORT_LABELS =
            {"草稿", "待审核", "已签发", "已退回"};

    /** 体检登记状态「已出报告」（同 CheckupStatusEnum#REPORTED）。 */
    private static final int CHECKUP_RECORD_REPORTED = 4;

    /** 危急值状态（同 CriticalValueStatusEnum，1 起）。 */
    private static final String[] CRITICAL_VALUE_STATUS_LABELS =
            {"待接收", "已接收", "已处置", "已作废"};

    /** 危急值高低（同 CriticalTypeEnum，1 起）。 */
    private static final String[] CRITICAL_TYPE_LABELS =
            {"偏低", "偏高"};

    /** 值班点位范围（同 DutyScopeEnum，1 起）。 */
    private static final String[] DUTY_SCOPE_LABELS =
            {"全院行政", "急诊", "感染", "总务", "信息", "临床科室"};

    /** 药品/耗材库位（同 StockRoomEnum：1 药库 2 药房）。 */
    private static final String[] STOCK_ROOM_LABELS = {"药库", "药房"};

    /** 药品库存流水变动类型（同 DrugStockChangeTypeEnum，9 档）。 */
    private static final String[] DRUG_STOCK_CHANGE_LABELS =
            {"入库", "发药出库", "退药回库", "其他出库", "盘盈", "盘亏", "调拨出库", "调拨入库", "退货出库"};

    /** 转诊状态（同 ReferralStatusEnum：0 待确认 1 已确认 2 已完成 3 已取消）。 */
    private static final String[] REFERRAL_STATUS_LABELS = {"待确认", "已确认", "已完成", "已取消"};

    /** 转诊方向（同 ReferralDirectionEnum：1 上转 2 下转）。 */
    private static final String[] REFERRAL_DIRECTION_LABELS = {"上转", "下转"};

    /** 治疗单缴费状态（同 TreatmentApplyPayStatusEnum：0 待缴费 1 已缴费）。 */
    private static final String[] TREATMENT_PAY_STATUS = {"待缴费", "已缴费"};

    /** 治疗单来源（同 TreatmentApplySourceEnum：1 医生申请 2 治疗室代录）。 */
    private static final String[] TREATMENT_SOURCE = {"", "医生申请", "治疗室代录"};

    private final HisReadMapper mapper;
    private final ObjectMapper json = new ObjectMapper();
    /** 拼手工对象/数组要用的节点工厂（ObjectMapper 本身没暴露 nullNode/textNode）。 */
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    public HisReadDelegator(HisReadMapper mapper) {
        this.mapper = mapper;
    }

    /** 注册到 JsonHttp：40 多个 service 各自 new 的实例都从这里拿到委托。 */
    @PostConstruct
    void register() {
        JsonHttp.setReadDelegator(this);
        log.info("HIS 读已切换为库直读：病区/床位/药品目录/检验检查目录/住院名单/结算单详情（会话身份、公钥、PDF 校验仍走接口）");
    }

    /**
     * POST 读：HIS 的复杂查询（分页、多条件筛选）走 POST + JSON 体，同样是读。
     *
     * <p>做法是把请求体摊平成查询串交给 {@link #read}：JSON 的扁平标量字段一一对应
     * {@code @RequestParam}，所以不必为同一个接口写两份逻辑。嵌套对象/数组不参与摊平
     * （这类接口的入参是 DTO 且有结构，走接口更稳）。
     */
    @Override
    public CallResult readPost(String path, String token, String body) {
        if (path == null || path.isBlank()) {
            return null;
        }
        StringBuilder query = new StringBuilder();
        if (body != null && !body.isBlank()) {
            JsonNode root;
            try {
                root = json.readTree(body);
            } catch (Exception e) {
                // 体不是 JSON：无从判断入参，交回接口
                return null;
            }
            if (root != null && root.isObject()) {
                root.fields().forEachRemaining(entry -> {
                    JsonNode v = entry.getValue();
                    if (v == null || v.isNull()) {
                        return;
                    }
                    if (v.isValueNode()) {
                        if (query.length() > 0) {
                            query.append('&');
                        }
                        query.append(encode(entry.getKey())).append('=').append(encode(v.asText()));
                    } else if (v.isArray() && v.size() > 0 && v.get(0).isValueNode()) {
                        // 简单数组（如码值集合）按逗号串传，与表单/查询串口径一致
                        StringBuilder joined = new StringBuilder();
                        for (JsonNode item : v) {
                            if (joined.length() > 0) {
                                joined.append(',');
                            }
                            joined.append(item.asText());
                        }
                        if (query.length() > 0) {
                            query.append('&');
                        }
                        query.append(encode(entry.getKey())).append('=').append(encode(joined.toString()));
                    }
                });
            }
        }
        String full = query.length() == 0 ? path : path + "?" + query;
        return read(full, token);
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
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
            case "/patient/inpatient/attending/list": {
                Long admissionId = longParam(query, "admissionId");
                if (admissionId == null) {
                    return null;
                }
                return ok(mapper.attendingRelations(admissionId, intParam(query, "status")));
            }
            case "/patient/inpatient/nursing/assessment/latestByType": {
                Long admissionId = longParam(query, "admissionId");
                if (admissionId == null) {
                    return null;
                }
                return ok(mapper.latestAssessments(admissionId));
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
                // 明细必须照实取：收台前要按明细逐项登记三轮数量（术前/关体前/关体后），
                // 给空数组会让「清点单没有明细项，无法登记三轮」把整台卡在术中·超时。
                List<Map<String, Object>> itemRows = field(row, "id") instanceof Number n
                        ? mapper.operationCountItems(n.longValue())
                        : List.of();
                ArrayNode items = json.createArrayNode();
                for (Map<String, Object> item : itemRows) {
                    items.add(rowNode(item));
                }
                data.set("items", items);
                data.put("itemCount", items.size());
                return okObject(data);
            }
            case "/iot/deviceRental/catalog": {
                List<Map<String, Object>> catalog = mapper.rentalCatalog(textParam(query, "keyword"));
                if (catalog.isEmpty()) {
                    return okNode(json.createArrayNode());
                }
                // 可借 = 台账挂的真实设备里，既没绑患者也没借出去的那些（同 IotDeviceRentalServiceImpl#availableCount）
                Set<String> binds = new HashSet<>(mapper.activeBindDeviceNos());
                Set<String> rentals = new HashSet<>(mapper.activeRentalDeviceNos());
                Map<Long, List<String>> linked = new HashMap<>();
                for (Map<String, Object> device : mapper.iotDevicesWithEquipment()) {
                    Object equipmentId = field(device, "equipmentId");
                    Object deviceNo = field(device, "deviceNo");
                    if (equipmentId instanceof Number n && deviceNo != null) {
                        linked.computeIfAbsent(n.longValue(), k -> new ArrayList<>())
                                .add(String.valueOf(deviceNo));
                    }
                }
                ArrayNode rows = json.createArrayNode();
                for (Map<String, Object> row : catalog) {
                    ObjectNode vo = rowNode(row);
                    long equipmentId = field(row, "id") instanceof Number n ? n.longValue() : 0L;
                    List<String> devices = linked.getOrDefault(equipmentId, List.of());
                    int available;
                    if (devices.isEmpty()) {
                        Object code = field(row, "equipmentCode");
                        available = code != null && rentals.contains(String.valueOf(code)) ? 0 : 1;
                    } else {
                        available = 0;
                        for (String deviceNo : devices) {
                            if (!binds.contains(deviceNo) && !rentals.contains(deviceNo)) {
                                available++;
                            }
                        }
                    }
                    vo.put("totalCount", devices.isEmpty() ? 1 : devices.size());
                    vo.put("availableCount", available);
                    rows.add(vo);
                }
                return okNode(rows);
            }
            case "/iot/robotStation/options": {
                ObjectNode data = json.createObjectNode();
                ArrayNode stations = json.createArrayNode();
                for (Map<String, Object> row : mapper.robotStations()) {
                    ObjectNode vo = rowNode(row);
                    vo.put("stationTypeLabel", stationTypeLabel(field(row, "stationType")));
                    vo.put("enabledLabel", "启用");
                    stations.add(vo);
                }
                data.set("stations", stations);
                ArrayNode stationTypes = json.createArrayNode();
                for (String[] item : ROBOT_STATION_TYPES) {
                    ObjectNode vo = stationTypes.addObject();
                    vo.put("value", Integer.parseInt(item[0]));
                    vo.put("label", item[1]);
                }
                data.set("stationTypes", stationTypes);
                ArrayNode goodsTypes = json.createArrayNode();
                for (Object[] item : ROBOT_GOODS_TYPES) {
                    ObjectNode vo = goodsTypes.addObject();
                    vo.put("code", String.valueOf(item[0]));
                    vo.put("label", String.valueOf(item[0]));
                    vo.put("unitWeightKg", (Double) item[1]);
                    vo.put("spec", String.valueOf(item[2]));
                    vo.put("maxBoxCount", (int) Math.floor(NOMINAL_PAYLOAD_KG / (Double) item[1]));
                }
                data.set("goodsTypes", goodsTypes);
                ArrayNode priorities = json.createArrayNode();
                for (String[] item : ROBOT_PRIORITIES) {
                    ObjectNode vo = priorities.addObject();
                    vo.put("value", Integer.parseInt(item[0]));
                    vo.put("label", item[1]);
                }
                data.set("priorities", priorities);
                return okObject(data);
            }
            case "/iot/robotDispatch/fleet": {
                // 遥测最新值（在线/电量/位置）在 TDengine 时序库，是另一个库的连接，本类不接；
                // 车队台数与挂着的任务单在 HIS 库，仿真侧只用这两样
                Map<String, Map<String, Object>> activeByRobot = new HashMap<>();
                for (Map<String, Object> order : mapper.activeRobotOrders()) {
                    Object robotNo = field(order, "robotNo");
                    if (robotNo != null) {
                        activeByRobot.putIfAbsent(String.valueOf(robotNo), order);
                    }
                }
                ArrayNode rows = json.createArrayNode();
                for (Map<String, Object> row : mapper.robotFleet()) {
                    ObjectNode vo = rowNode(row);
                    Object robotNo = field(row, "robotNo");
                    Map<String, Object> active = robotNo == null ? null
                            : activeByRobot.get(String.valueOf(robotNo));
                    if (active != null) {
                        vo.put("currentOrderNo", text(field(active, "orderNo")));
                        vo.put("currentGoods", text(field(active, "currentGoods")));
                        vo.put("currentToStation", text(field(active, "currentToStation")));
                        Object priority = field(active, "currentPriority");
                        vo.put("currentPriority", priority instanceof Number n ? n.intValue() : null);
                    }
                    rows.add(vo);
                }
                return okNode(rows);
            }
            case "/iot/bagTask/list": {
                Long deptId = longParam(query, "deptId");
                if (deptId == null) {
                    deptId = claimLong(token, "deptId");
                }
                List<Long> deptIds = deptId == null ? null : mapper.descendantDeptIds(deptId);
                if (deptId != null && (deptIds == null || deptIds.isEmpty())) {
                    // 传了科室却递归不出子树：不能退化成「全院」，同 HIS 的 -1 兜底
                    deptIds = List.of(-1L);
                }
                LocalDateTime now = LocalDateTime.now();
                ArrayNode rows = json.createArrayNode();
                for (Map<String, Object> row : mapper.bagTasks(deptIds)) {
                    ObjectNode vo = rowNode(row);
                    Object ts = field(row, "ts");
                    LocalDateTime arrived = ts instanceof LocalDateTime t ? t
                            : ts instanceof Timestamp st ? st.toLocalDateTime() : null;
                    vo.put("waitSeconds", arrived == null ? 0
                            : Math.max(0, Duration.between(arrived, now).getSeconds()));
                    String code = text(field(row, "eventCode"));
                    vo.put("eventCodeText", "NEAR_EMPTY".equals(code) ? "余量不足"
                            : "INFUSION_DONE".equals(code) ? "输液结束" : code);
                    rows.add(vo);
                }
                return okNode(rows);
            }
            case "/emr/treatment/item/selectList": {
                // 同 TreatmentServiceImpl#itemSelectList：默认 50 条、上限 200
                int limit = Math.min(intOr(intParam(query, "limit"), 50), 200);
                List<Map<String, Object>> rows = mapper.treatmentItemOptions(
                        textParam(query, "keyword"), limit, intParam(query, "stationKind"));
                Map<String, Integer> catalogLevels = new HashMap<>();
                List<String> codes = new ArrayList<>();
                for (Map<String, Object> row : rows) {
                    Object code = field(row, "itemCode");
                    if (code != null && !codes.contains(String.valueOf(code))) {
                        codes.add(String.valueOf(code));
                    }
                }
                if (!codes.isEmpty()) {
                    for (Map<String, Object> mapping : mapper.ybMappingByItemCodes(codes)) {
                        Object type = field(mapping, "itemType");
                        Object code = field(mapping, "itemCode");
                        if (type instanceof Number t && code != null) {
                            catalogLevels.putIfAbsent(t.intValue() + ":" + code,
                                    asInt(field(mapping, "insuranceLevel")));
                        }
                    }
                }
                Map<String, String> itemTypeLabels = new HashMap<>();
                for (Map<String, Object> dict : mapper.dictData(TREATMENT_ITEM_TYPE_DICT)) {
                    Object value = field(dict, "dictValue");
                    Object label = field(dict, "dictLabel");
                    if (value != null) {
                        itemTypeLabels.put(String.valueOf(value), text(label));
                    }
                }
                ArrayNode items = json.createArrayNode();
                for (Map<String, Object> row : rows) {
                    ObjectNode vo = rowNode(row);
                    String code = text(field(row, "itemCode"));
                    Integer level = catalogLevels.get("2:" + code);
                    if (level == null) {
                        level = catalogLevels.get("6:" + code);
                    }
                    // 未对照或落在自费档 = 0（FeeCatalogTypeEnum.SELF_PAY）
                    int catalogType = level == null || level == 0 ? 0 : level;
                    vo.put("catalogType", catalogType);
                    vo.put("catalogTypeText", FEE_CATALOG_NAMES[catalogType]);
                    Integer itemType = asInt(field(row, "itemType"));
                    vo.put("itemTypeText", itemType == null ? ""
                            : itemTypeLabels.getOrDefault(String.valueOf(itemType), ""));
                    items.add(vo);
                }
                return okNode(items);
            }
            case "/iot/deviceRental/getDetailById": {
                Long id = longParam(query, "id");
                Map<String, Object> order = id == null ? null : mapper.deviceRentalOrder(id);
                if (order == null) {
                    // 查不到就交回接口，按 HIS 的业务口径报「申请单不存在」
                    return null;
                }
                ObjectNode vo = rowNode(order);
                vo.put("urgencyText", deviceRentalUrgency(asInt(field(order, "urgency"))));
                vo.put("statusText", deviceRentalOrderStatus(asInt(field(order, "status"))));
                ArrayNode itemRows = json.createArrayNode();
                for (Map<String, Object> item : mapper.deviceRentalItems(id)) {
                    ObjectNode itemVo = rowNode(item);
                    itemVo.put("statusText", deviceRentalItemStatus(asInt(field(item, "status"))));
                    itemRows.add(itemVo);
                }
                vo.set("items", itemRows);
                return okObject(vo);
            }
            case "/emr/treatment/getDetailById": {
                Long applyId = longParam(query, "applyId");
                Map<String, Object> apply = applyId == null ? null : mapper.treatmentApply(applyId);
                if (apply == null) {
                    // 查不到交回接口，按 HIS 口径报「治疗申请不存在」
                    return null;
                }
                Map<String, String> itemTypes = dictLabels(TREATMENT_ITEM_TYPE_DICT);
                Map<String, String> applyStatuses = dictLabels("his_treatment_apply_status");
                Map<String, String> execStatuses = dictLabels("his_treatment_exec_status");
                Map<String, String> chargeStatuses = dictLabels("his_treatment_charge_status");
                Map<String, String> recordStatuses = dictLabels("his_treatment_record_status");

                ObjectNode applyVo = rowNode(apply);
                Object itemType = field(apply, "itemType");
                applyVo.put("itemTypeText", dictOf(itemTypes, itemType));
                applyVo.put("applyStatusText", dictOf(applyStatuses, field(apply, "applyStatus")));
                applyVo.put("payStatusText", codeLabel0(asInt(field(apply, "payStatus")), TREATMENT_PAY_STATUS));
                applyVo.put("sourceText", codeLabel(asInt(field(apply, "source")), TREATMENT_SOURCE));
                // 疗程进度由「总次数/已做次数」现算，表里 done_times 可能是旧值
                int total = intOr(asInt(field(apply, "totalTimes")), 1);
                int done = intOr(asInt(field(apply, "doneTimes")), 0);
                applyVo.put("doneTimes", done);
                applyVo.put("progressText", done + "/" + total);
                applyVo.put("pendingTimes", Math.max(total - done, 0));
                applyVo.put("finished", done >= total);
                BigDecimal price = decimal(field(apply, "price"));
                applyVo.put("planAmount", price == null ? null
                        : price.multiply(BigDecimal.valueOf(total)).setScale(2, RoundingMode.HALF_UP));

                ArrayNode execList = json.createArrayNode();
                for (Map<String, Object> row : mapper.treatmentRecords(applyId)) {
                    ObjectNode vo = rowNode(row);
                    vo.put("execStatusText", dictOf(execStatuses, field(row, "execStatus")));
                    vo.put("chargeStatusText", dictOf(chargeStatuses, field(row, "chargeStatus")));
                    // execute_time/record_status 在老库是 NOT NULL 带默认值，没打卡时是库填的默认值，
                    // 只有真打过卡才有意义（同 TreatmentServiceImpl#toExecVo），否则「排期」会被显示成「已做」
                    boolean isDone = asInt(field(row, "execStatus")) != null
                            && asInt(field(row, "execStatus")) == 1;
                    if (isDone) {
                        vo.put("recordStatusText", dictOf(recordStatuses, field(row, "recordStatus")));
                    } else {
                        vo.putNull("executeTime");
                        vo.putNull("recordStatus");
                        vo.putNull("recordStatusText");
                    }
                    Object planDate = field(row, "planDate");
                    LocalDate plan = planDate instanceof LocalDate d ? d
                            : planDate instanceof java.sql.Date sd ? sd.toLocalDate() : null;
                    vo.put("overdue", !isDone && plan != null && plan.isBefore(LocalDate.now()));
                    // 明细行不带患者/项目快照，按申请单补齐（同 toExecVo 的 apply 分支）
                    vo.set("applyNo", applyVo.get("applyNo"));
                    vo.set("patientId", applyVo.get("patientId"));
                    vo.set("patientNo", applyVo.get("patientNo"));
                    vo.set("patientName", applyVo.get("patientName"));
                    vo.set("itemName", applyVo.get("itemName"));
                    vo.set("itemType", applyVo.get("itemType"));
                    vo.set("itemTypeText", applyVo.get("itemTypeText"));
                    vo.set("price", applyVo.get("price"));
                    vo.set("bodyPart", applyVo.get("bodyPart"));
                    vo.set("dentalExamId", applyVo.get("dentalExamId"));
                    vo.set("toothCodes", applyVo.get("toothCodes"));
                    vo.set("toothSurface", applyVo.get("toothSurface"));
                    vo.set("diagnosis", applyVo.get("diagnosis"));
                    vo.set("deptId", applyVo.get("deptId"));
                    vo.set("deptName", applyVo.get("deptName"));
                    vo.set("execDeptId", applyVo.get("execDeptId"));
                    vo.set("execDeptName", applyVo.get("execDeptName"));
                    execList.add(vo);
                }
                ObjectNode data = json.createObjectNode();
                data.set("apply", applyVo);
                data.set("execList", execList);
                return okObject(data);
            }
            case "/appoint/listPage": {
                int pageNum = Math.max(intOr(intParam(query, "pageNum"), 1), 1);
                int pageSize = Math.min(Math.max(intOr(intParam(query, "pageSize"), 10), 1), 200);
                Long patientId = longParam(query, "patientId");
                Long doctorId = longParam(query, "doctorId");
                Integer registStatus = intParam(query, "registStatus");
                LocalDate visitDate = localDateParam(query, "visitDate");
                LocalDateTime beginTime = localDateTimeParam(query, "beginTime");
                LocalDateTime endTime = localDateTimeParam(query, "endTime");
                List<Integer> registTypes = new ArrayList<>();
                String typesParam = textParam(query, "registTypes");
                if (typesParam != null) {
                    for (String piece : typesParam.split(",")) {
                        if (piece.isBlank()) {
                            continue;
                        }
                        try {
                            registTypes.add(Integer.valueOf(piece.trim()));
                        } catch (NumberFormatException e) {
                            log.debug("挂号类型参数忽略非法值：{}", piece);
                        }
                    }
                }
                // 科室收口只按入参 deptId（HIS 另有「受限角色按授权科室」一层，那是 RBAC 的事，
                // 库直读不重建权限模型；仿真账号是全院角色，口径一致）
                Long deptId = longParam(query, "deptId");
                List<Long> deptIds = deptId == null ? null : mapper.descendantDeptIds(deptId);
                if (deptId != null && (deptIds == null || deptIds.isEmpty())) {
                    deptIds = List.of(-1L);
                }
                long total = mapper.appointCount(patientId, doctorId, visitDate, registStatus,
                        registTypes, beginTime, endTime, deptIds);
                List<Map<String, Object>> rows = total == 0 ? List.of()
                        : mapper.appointPage(patientId, doctorId, visitDate, registStatus, registTypes,
                                beginTime, endTime, deptIds, pageSize, (pageNum - 1) * pageSize);
                return okPage(rows, pageNum, pageSize, total);
            }
            case "/medicaltech/infusionRoom/pendingList":
                // 已缴费静滴处方按「处方+组合组」聚成瓶，再剔除昨天起已签到的
                return okNode(arrayOf(pendingBottles(textParam(query, "keyword"))));
            case "/medicaltech/infusionRoom/board": {
                ObjectNode data = json.createObjectNode();
                data.set("seats", arrayOf(infusionSeats()));
                int pendingTest = 0;
                int waiting = 0;
                int infusing = 0;
                int finished = 0;
                int cancelled = 0;
                for (Map<String, Object> row : mapper.todayInfusionStatusCounts()) {
                    int status = (int) number(field(row, "status"), 0);
                    int cnt = (int) number(field(row, "cnt"), 0);
                    switch (status) {
                        case 1 -> pendingTest = cnt;
                        case 2 -> waiting = cnt;
                        case 3 -> infusing = cnt;
                        case 4 -> finished = cnt;
                        case 5 -> cancelled = cnt;
                        default -> log.debug("输液单状态不在五档内：{}", status);
                    }
                }
                data.put("pendingTest", pendingTest);
                data.put("waiting", waiting);
                data.put("infusing", infusing);
                data.put("finished", finished);
                data.put("cancelled", cancelled);
                data.put("pendingSign", pendingBottles(null).size());
                return okObject(data);
            }
            case "/patient/inpatient/operationApply/listPage": {
                int pageNum = Math.max(intOr(intParam(query, "pageNum"), 1), 1);
                int pageSize = Math.min(Math.max(intOr(intParam(query, "pageSize"), 10), 1), 200);
                Long admissionId = longParam(query, "admissionId");
                Long patientId = longParam(query, "patientId");
                Long applyDeptId = longParam(query, "applyDeptId");
                Long surgeonId = longParam(query, "surgeonId");
                Long anesthetistId = longParam(query, "anesthetistId");
                Integer operationStatus = intParam(query, "operationStatus");
                Integer unfinishedOnly = intParam(query, "unfinishedOnly");
                String operationRoom = textParam(query, "operationRoom");
                String keyword = textParam(query, "keyword");
                // 日期上界取「次日 00:00:00」（不含），口径同 OperationApplyServiceImpl#normalizeTo，
                // 否则 yyyy-MM-dd 会把当天台次整天滤掉
                LocalDateTime plannedFrom = plannedBound(query, "plannedDateFrom", false);
                LocalDateTime plannedTo = plannedBound(query, "plannedDateTo", true);
                List<Long> deptIds = applyDeptId == null ? null : subtreeDeptIds(applyDeptId);
                // 手术室护士只看指派给自己的台（巡回/洗手），口径同 nurseSelfEmployeeId()
                Long nurseEmployeeId = OPERATION_THEATRE_NURSE_ROLE.equals(claimText(token, "currentRole"))
                        ? claimLong(token, "employeeId") : null;
                long total = mapper.operationApplyCount(admissionId, patientId, applyDeptId, surgeonId,
                        anesthetistId, operationStatus, unfinishedOnly, operationRoom, plannedFrom, plannedTo,
                        keyword, deptIds, nurseEmployeeId);
                List<Map<String, Object>> rows = total == 0 ? List.of()
                        : mapper.operationApplyPage(admissionId, patientId, applyDeptId, surgeonId, anesthetistId,
                                operationStatus, unfinishedOnly, operationRoom, plannedFrom, plannedTo, keyword,
                                deptIds, nurseEmployeeId, pageSize, (pageNum - 1) * pageSize);
                for (Map<String, Object> row : rows) {
                    decorateOperationApply(row);
                }
                return okPage(rows, pageNum, pageSize, total);
            }
            case "/patient/inpatient/operationApply/scheduleCandidates": {
                Long applyId = longParam(query, "applyId");
                Map<String, Object> apply = applyId == null ? null : mapper.operationApplyById(applyId);
                if (apply == null) {
                    // 没这张单就交回接口，由 HIS 按「申请单不存在」报错
                    return null;
                }
                Long deptId = longField(apply, "applyDeptId");
                Integer level = intField(apply, "operationLevel");
                String itemCode = textField(apply, "plannedOperationCode");
                String itemName = textField(apply, "plannedOperationName");
                // 授权按计划开展日判有效期；还没排台就按今天
                LocalDateTime planned = localDateTimeField(apply, "plannedStartTime");
                LocalDate operateDate = planned == null ? LocalDate.now() : planned.toLocalDate();

                Set<Long> surgeonIds = qualifiedEmployeeIds(TECH_AUTH_SURGERY, level, itemCode, operateDate);
                Set<Long> assistantIds = qualifiedEmployeeIds(TECH_AUTH_SURGERY, TECH_AUTH_BASE_LEVEL, null,
                        operateDate);
                Set<Long> anesthetistIds = qualifiedEmployeeIds(TECH_AUTH_ANESTHESIA, level, itemCode, operateDate);

                List<Map<String, Object>> deptDoctors = deptId == null ? List.of()
                        : mapper.activeEmployeesByStaffType(deptId, STAFF_TYPE_DOCTOR);
                // 助手不排除主刀：HIS 侧两组候选各自按授权过滤，同一个人可以既在主管又在助手池
                List<ObjectNode> surgeons = new ArrayList<>();
                List<ObjectNode> assistants = new ArrayList<>();
                for (Map<String, Object> row : deptDoctors) {
                    Long id = longField(row, "id");
                    if (id == null) {
                        continue;
                    }
                    if (surgeonIds.contains(id)) {
                        surgeons.add(staffOption(row));
                    }
                    if (assistantIds.contains(id)) {
                        assistants.add(staffOption(row));
                    }
                }
                List<ObjectNode> anesthetists = new ArrayList<>();
                for (Map<String, Object> row : mapper.activeEmployeesByRoleCode(OPERATION_ANESTHETIST_ROLE)) {
                    Long id = longField(row, "id");
                    if (id != null && anesthetistIds.contains(id)) {
                        anesthetists.add(staffOption(row));
                    }
                }
                List<ObjectNode> nurses = new ArrayList<>();
                for (Map<String, Object> row : mapper.activeEmployeesByRoleCode(OPERATION_THEATRE_NURSE_ROLE)) {
                    nurses.add(staffOption(row));
                }

                Integer override = itemCode == null ? null : mapper.catalogMinAssistantByCode(itemCode);
                if (override == null && itemName != null) {
                    override = mapper.catalogMinAssistantByName(itemName);
                }
                int minAssistantCount;
                if (override != null) {
                    minAssistantCount = Math.max(0, override);
                } else if (level == null) {
                    minAssistantCount = 0;
                } else {
                    // 目录没备案时按级别默认：二级 1 人、三四级 2 人，同 OperationApplyServiceImpl#requiredAssistantCount
                    minAssistantCount = switch (level) {
                        case 2 -> 1;
                        case 3, 4 -> 2;
                        default -> 0;
                    };
                }

                ObjectNode data = NF.objectNode();
                data.set("surgeons", arrayOf(surgeons));
                data.set("assistants", arrayOf(assistants));
                data.set("anesthetists", arrayOf(anesthetists));
                data.set("nurses", arrayOf(nurses));
                data.put("minAssistantCount", minAssistantCount);
                return okObject(data);
            }
            case "/nursing/schedule/nurseSelectList": {
                Integer unitType = intOr(intParam(query, "unitType"), 1);
                Long unitId = longParam(query, "unitId");
                Map<String, Object> unit = unitId == null ? null : mapper.scheduleUnit(unitType, unitId);
                if (unit == null) {
                    // 病区/门诊科室不存在或已停用：接口是业务报错，别回空下拉让人以为「科里没护士」
                    return null;
                }
                return ok(mapper.scheduleNurses(longField(unit, "deptId"),
                        textParam(query, "keyword"), 500));
            }
            case "/charge/inpatient/arrears/policy": {
                Map<String, String> config = new LinkedHashMap<>();
                for (Map<String, Object> row : mapper.arrearsConfig()) {
                    config.put(textField(row, "configKey"), textField(row, "configValue"));
                }
                ObjectNode data = NF.objectNode();
                data.set("warnLine", NF.numberNode(arrearsDecimal(config.get(ARREARS_WARN_LINE), "10000.00")));
                data.set("stopLine", NF.numberNode(arrearsDecimal(config.get(ARREARS_STOP_LINE), "20000.00")));
                data.put("stopEnabled", "1".equals(trimToNull(config.get(ARREARS_STOP_ENABLED))) ? 1 : 0);
                String classes = trimToNull(config.get(ARREARS_STOP_CLASSES));
                data.put("stopClasses", classes == null ? "2,3,4" : classes);
                data.put("greenChannelExempt",
                        ("1".equals(trimToNull(config.get(ARREARS_GREEN_CHANNEL_EXEMPT))) ? 1 : 0));
                return okObject(data);
            }
            case "/charge/inpatient/account/settlement/detail": {
                Long admissionId = longParam(query, "admissionId");
                Map<String, Object> bill = admissionId == null ? null : mapper.latestDischargeBill(admissionId);
                if (bill == null) {
                    // 未结算：接口回 data:null（不是报错），调用方据此判断「还没出账」
                    return okNullable(null);
                }
                BigDecimal payable = asDecimal(field(bill, "payableAmount"));
                BigDecimal paid = asDecimal(field(bill, "paidAmount"));
                BigDecimal arrears = (payable == null ? BigDecimal.ZERO : payable)
                        .subtract(paid == null ? BigDecimal.ZERO : paid).max(BigDecimal.ZERO);
                ObjectNode data = NF.objectNode();
                data.set("id", idTextNode(longField(bill, "id")));
                data.put("settlementNo", textField(bill, "billNo"));
                data.set("admissionId", idTextNode(longField(bill, "encounterId")));
                data.set("patientId", idTextNode(longField(bill, "patientId")));
                data.put("patientNo", textField(bill, "patientNo"));
                data.put("patientName", textField(bill, "patientName"));
                data.set("feeCount", intNode(intField(bill, "feeCount")));
                data.set("totalAmount", decimalNode(field(bill, "totalAmount")));
                data.set("discountAmount", decimalNode(field(bill, "discountAmount")));
                data.set("poolAmount", decimalNode(field(bill, "poolAmount")));
                data.set("accountAmount", decimalNode(field(bill, "accountAmount")));
                data.set("selfAmount", decimalNode(field(bill, "selfAmount")));
                data.set("payableAmount", decimalNode(field(bill, "payableAmount")));
                data.set("paidAmount", decimalNode(field(bill, "paidAmount")));
                data.set("arrearsAmount", NF.numberNode(arrears));
                int settleStatus = arrears.signum() > 0 ? 2 : 1;
                data.set("settleStatus", NF.numberNode(settleStatus));
                data.put("settleStatusText", labelOf(INPATIENT_SETTLE_STATUS_LABELS, settleStatus));
                Integer settleMode = intField(bill, "settlementMode");
                data.set("settleMode", intNode(settleMode));
                data.put("settleModeText", labelOf(SETTLEMENT_MODE_LABELS, settleMode));
                data.put("insuranceType", textField(bill, "insuranceType"));
                data.set("settleTime", timeNode(field(bill, "billTime")));
                data.set("settleBy", idTextNode(longField(bill, "billById")));
                data.put("settleByName", textField(bill, "billByName"));
                data.put("remark", textField(bill, "remark"));
                return okObject(data);
            }
            case "/settlement/reconcile": {
                LocalDate day = localDateParam(query, "date");
                if (day == null) {
                    day = LocalDate.now();
                }
                LocalDateTime dayBegin = day.atStartOfDay();
                LocalDateTime dayNext = day.plusDays(1).atStartOfDay();
                LocalDateTime end = day.atTime(23, 59, 59);

                List<Map<String, Object>> shifts = mapper.cashierSettlementsOfDay(dayBegin, dayNext);
                LocalDateTime begin = dayBegin.minusSeconds(1);
                for (Map<String, Object> shift : shifts) {
                    LocalDateTime periodBegin = asLocalDateTime(field(shift, "periodBegin"));
                    if (periodBegin != null && periodBegin.isBefore(begin)) {
                        begin = periodBegin;
                    }
                }

                // 一级：逐张班结单，用它认领的流水集合复算（左=当时定格，右=现在回算）
                BigDecimal shiftSum = BigDecimal.ZERO;
                BigDecimal shiftRecomputedTotal = BigDecimal.ZERO;
                int shiftBad = 0;
                BigDecimal shiftBadDiff = BigDecimal.ZERO;
                StringBuilder shiftBadMsg = new StringBuilder();
                for (Map<String, Object> shift : shifts) {
                    BigDecimal snap = asDecimal(field(shift, "chargeAmount"));
                    snap = snap == null ? BigDecimal.ZERO : snap;
                    shiftSum = shiftSum.add(snap);
                    Long shiftId = longField(shift, "id");
                    BigDecimal recomputed = shiftId == null ? BigDecimal.ZERO
                            : mapper.shiftRecomputedAmount(shiftId);
                    recomputed = recomputed == null ? BigDecimal.ZERO : recomputed.setScale(2, RoundingMode.HALF_UP);
                    shiftRecomputedTotal = shiftRecomputedTotal.add(recomputed);
                    if (recomputed.compareTo(snap.setScale(2, RoundingMode.HALF_UP)) != 0) {
                        shiftBad++;
                        BigDecimal diff = recomputed.subtract(snap).abs();
                        if (diff.compareTo(shiftBadDiff) > 0) {
                            shiftBadDiff = diff;
                        }
                        if (shiftBadMsg.length() < 400) {
                            shiftBadMsg.append(shiftBadMsg.length() > 0 ? "；" : "")
                                    .append(textField(shift, "settlementNo")).append(" 快照 ")
                                    .append(snap.toPlainString()).append(" 实算 ")
                                    .append(recomputed.toPlainString());
                        }
                    }
                }
                shiftSum = shiftSum.setScale(2, RoundingMode.HALF_UP);
                shiftRecomputedTotal = shiftRecomputedTotal.setScale(2, RoundingMode.HALF_UP);

                Map<String, Object> tx = mapper.txnPaidSum(begin, end);
                BigDecimal txAmount = orZero(asDecimal(field(tx, "amount"))).setScale(2, RoundingMode.HALF_UP);
                long txCount = orZeroLong(longField(tx, "cnt"));
                Map<String, Object> unassigned = mapper.txnUnassignedSum(begin, end);
                int unassignedCount = (int) orZeroLong(longField(unassigned, "cnt"));
                BigDecimal unassignedAmount = orZero(asDecimal(field(unassigned, "amount")))
                        .setScale(2, RoundingMode.HALF_UP);
                Map<String, Object> system = mapper.txnSystemCollectedSum(begin, end);
                int systemCount = (int) orZeroLong(longField(system, "cnt"));
                BigDecimal systemAmount = orZero(asDecimal(field(system, "amount")))
                        .setScale(2, RoundingMode.HALF_UP);
                BigDecimal poolAmount = orZero(mapper.billPoolAmount(begin, end)).setScale(2, RoundingMode.HALF_UP);

                List<Map<String, Object>> deptRows = mapper.detailSumByDept(begin, end);
                BigDecimal deptAmount = BigDecimal.ZERO;
                for (Map<String, Object> row : deptRows) {
                    deptAmount = deptAmount.add(orZero(asDecimal(field(row, "amount"))));
                }
                deptAmount = deptAmount.setScale(2, RoundingMode.HALF_UP);
                Map<String, Object> unattributed = mapper.detailSumUnattributed(begin, end);
                int unattributedCount = (int) orZeroLong(longField(unattributed, "cnt"));
                BigDecimal unattributedAmount = orZero(asDecimal(field(unattributed, "amount")))
                        .setScale(2, RoundingMode.HALF_UP);
                Map<String, Object> header = mapper.billHeaderSum(begin, end);
                long billHeaderCount = orZeroLong(longField(header, "cnt"));
                BigDecimal billHeaderAmount = orZero(asDecimal(field(header, "amount")))
                        .setScale(2, RoundingMode.HALF_UP);

                ArrayNode items = NF.arrayNode();

                ObjectNode lv1 = items.addObject();
                lv1.put("level", "cashierShift");
                lv1.put("levelName", "一级：交班单 ↔ 该班认领的支付流水");
                lv1.put("leftLabel", shifts.size() + " 张交班单的定格金额");
                lv1.set("leftAmount", NF.numberNode(shiftSum));
                lv1.put("rightLabel", "按本班归集指针回 L3 流水重新复算");
                lv1.set("rightAmount", NF.numberNode(shiftRecomputedTotal));
                BigDecimal d1 = shiftRecomputedTotal.subtract(shiftSum);
                lv1.set("diffAmount", NF.numberNode(d1));
                lv1.put("passed", shiftBad == 0);
                lv1.put("diffCount", shiftBad);
                lv1.put("message", shiftBad == 0
                        ? "全部 " + shifts.size() + " 张交班单与其认领的收款流水一致"
                        : shiftBad + " 张交班单与当前流水不符：" + shiftBadMsg);

                ObjectNode lv2 = items.addObject();
                BigDecimal lv2Right = txAmount.subtract(systemAmount).setScale(2, RoundingMode.HALF_UP);
                BigDecimal d2 = lv2Right.subtract(shiftSum).setScale(2, RoundingMode.HALF_UP);
                lv2.put("level", "dayVsShift");
                lv2.put("levelName", "二级：Σ交班单 ↔ 全院流水实收");
                lv2.put("leftLabel", "Σ交班单金额（有人认领的钱）");
                lv2.set("leftAmount", NF.numberNode(shiftSum));
                lv2.put("rightLabel", "全院当日实收（不含患者端自助缴纳）");
                lv2.set("rightAmount", NF.numberNode(lv2Right));
                lv2.set("diffAmount", NF.numberNode(d2));
                lv2.put("passed", d2.compareTo(BigDecimal.ZERO) == 0);
                lv2.put("diffCount", unassignedCount);
                lv2.put("message", (d2.compareTo(BigDecimal.ZERO) == 0
                        ? "交班单覆盖了当日全部 " + (txCount - systemCount) + " 笔人工收款"
                        : "差 " + d2.toPlainString() + " 元：有 " + unassignedCount + " 笔（"
                        + unassignedAmount.toPlainString() + " 元）没人交班"
                        + "（忘了交班，或交完班又收了钱）")
                        + (systemCount > 0 ? "；另有 " + systemCount + " 笔（"
                        + systemAmount.toPlainString() + " 元）由患者端自助缴纳，不经收银台，走渠道账单核对" : ""));

                ObjectNode lv3 = items.addObject();
                BigDecimal deptSum = deptAmount.add(unattributedAmount).setScale(2, RoundingMode.HALF_UP);
                BigDecimal d3 = billHeaderAmount.subtract(deptSum).setScale(2, RoundingMode.HALF_UP);
                lv3.put("level", "deptAttribution");
                lv3.put("levelName", "三级：科室归集 ↔ 账单单头");
                lv3.put("leftLabel", "Σ科室收入 + 无科室归属（明细摊行）");
                lv3.set("leftAmount", NF.numberNode(deptSum));
                lv3.put("rightLabel", "当日收讫账单的单头应收合计");
                lv3.set("rightAmount", NF.numberNode(billHeaderAmount));
                lv3.set("diffAmount", NF.numberNode(d3));
                lv3.put("passed", d3.compareTo(BigDecimal.ZERO) == 0);
                lv3.put("diffCount", unattributedCount);
                lv3.put("message", d3.compareTo(BigDecimal.ZERO) == 0
                        ? (unattributedCount == 0
                        ? billHeaderCount + " 张收讫账单的摊行已全部归到科室（" + deptRows.size()
                        + " 个科室），摊行合计与单头一致"
                        : "金额闭合；其中 " + unattributedCount + " 行（"
                        + unattributedAmount.toPlainString() + " 元）无科室归属，已单列不并入科室统计")
                        : "摊行合计与账单单头差 " + d3.toPlainString() + " 元：同一批账单拆行后与单头对不上，"
                        + "常见原因是摊行漏写/多写或只改了一边");

                boolean passed = shiftBad == 0 && d2.compareTo(BigDecimal.ZERO) == 0
                        && d3.compareTo(BigDecimal.ZERO) == 0;
                BigDecimal maxDiff = d1.abs().max(d2.abs()).max(d3.abs()).setScale(2, RoundingMode.HALF_UP);
                ObjectNode data = NF.objectNode();
                data.put("settleDate", day.toString());
                data.set("items", items);
                data.put("passed", passed);
                data.set("maxDiffAmount", NF.numberNode(maxDiff));
                data.put("unassignedCount", unassignedCount);
                data.set("unassignedAmount", NF.numberNode(unassignedAmount));
                data.set("unattributedAmount", NF.numberNode(unattributedAmount));
                StringBuilder summary = new StringBuilder("三级对账").append(passed ? "全部通过" : "未平")
                        .append("（当日全院实收 ").append(txAmount.toPlainString())
                        .append(" 元、统筹记账 ").append(poolAmount.toPlainString())
                        .append(" 元，").append(shifts.size()).append(" 张交班单");
                if (!passed) {
                    StringBuilder fail = new StringBuilder();
                    for (JsonNode item : items) {
                        if (!item.path("passed").asBoolean(true)) {
                            fail.append(fail.length() > 0 ? " / " : "").append(item.path("message").asText(""));
                        }
                    }
                    summary.append("；最大差异 ").append(maxDiff.toPlainString()).append(" 元；").append(fail);
                }
                summary.append("）");
                data.put("summary", summary.toString());
                return okObject(data);
            }
            case "/report/drg/summary/list": {
                Integer limit = intOr(intParam(query, "limit"), 50);
                String version = textParam(query, "version");
                if (version == null || version.isBlank()) {
                    version = mapper.drgDefaultVersion();
                }
                // 未配置版本时不兜底：列空目录，别悄悄按某个版本列
                ArrayNode rows = NF.arrayNode();
                if (version != null && !version.isBlank()) {
                    for (Map<String, Object> row : mapper.drgSummaryList(limit, version)) {
                        ObjectNode vo = rows.addObject();
                        vo.set("summaryId", idTextNode(longField(row, "summaryId")));
                        vo.put("patientName", textField(row, "patientName"));
                        vo.put("deptName", textField(row, "deptName"));
                        vo.set("dischargeTime", timeNode(field(row, "dischargeTime")));
                        vo.put("mainDiagCode", textField(row, "mainDiagnosisCode"));
                        vo.put("mainDiagName", textField(row, "mainDiagnosisName"));
                        vo.set("isSurgery", intNode(intField(row, "isSurgery")));
                        vo.put("simDrgCode", textField(row, "drgCode"));
                        vo.set("simProfit", decimalNode(field(row, "profitAmount")));
                    }
                }
                ObjectNode data = NF.objectNode();
                data.set("rows", rows);
                return okObject(data);
            }
            case "/purchase/getDetailById": {
                Long orderId = longParam(query, "orderId");
                Map<String, Object> order = orderId == null ? null : mapper.purchaseOrderById(orderId);
                if (order == null) {
                    // 采购订单不存在或已删除：接口是业务报错
                    return null;
                }
                ObjectNode data = rowNode(order);
                Integer bizType = intField(order, "bizType");
                ArrayNode items = NF.arrayNode();
                ArrayNode equipmentItems = NF.arrayNode();
                if (Integer.valueOf(3).equals(bizType)) {
                    for (Map<String, Object> row : mapper.purchaseOrderEquipmentDetails(orderId)) {
                        equipmentItems.add(rowNode(row));
                    }
                } else {
                    for (Map<String, Object> row : mapper.purchaseOrderDetails(orderId)) {
                        items.add(rowNode(row));
                    }
                }
                data.set("items", items);
                data.set("equipmentItems", equipmentItems);
                return okObject(data);
            }
            case "/patient/allergy/list": {
                Long patientId = longParam(query, "patientId");
                if (patientId == null) {
                    return null;
                }
                return ok(mapper.patientAllergyByPatient(patientId));
            }
            case "/schedule/list": {
                Long deptId = longParam(query, "deptId");
                if (deptId == null) {
                    // HIS 侧由科室数据范围解析出科室；这里用令牌里的科室兜底，仍拿不到就全院
                    deptId = claimLong(token, "deptId");
                }
                Integer staffType = intParam(query, "staffType");
                Long doctorId = longParam(query, "doctorId");
                LocalDate startDate = asLocalDate(textParam(query, "startDate"));
                LocalDate endDate = asLocalDate(textParam(query, "endDate"));
                ArrayNode data = json.createArrayNode();
                for (Map<String, Object> row : mapper.scheduleClinicRows(
                        deptId, staffType, doctorId, startDate, endDate)) {
                    data.add(scheduleRowNode(row, true));
                }
                for (Map<String, Object> row : mapper.scheduleStandaloneRows(
                        deptId, staffType, startDate, endDate)) {
                    data.add(scheduleRowNode(row, false));
                }
                return okNode(data);
            }
            case "/schedule/selectList": {
                Long deptId = longParam(query, "deptId");
                if (deptId == null) {
                    // 员工端按科室收口；无科室时 HIS 走「全院」分支，但调用方都带科室
                    deptId = claimLong(token, "deptId");
                }
                Long doctorId = longParam(query, "doctorId");
                LocalDate visitDate = asLocalDate(textParam(query, "visitDate"));
                ArrayNode data = json.createArrayNode();
                for (Map<String, Object> row : mapper.scheduleSelectRows(deptId, doctorId, visitDate)) {
                    data.add(scheduleRowNode(row, true));
                }
                return okNode(data);
            }
            case "/system/clinicRoom/list": {
                return ok(mapper.clinicRooms(textParam(query, "name"),
                        longParam(query, "deptId"), intParam(query, "status")));
            }
            case "/iot/device/selectList": {
                return ok(mapper.iotDevices(textParam(query, "deviceType"),
                        textParam(query, "deviceNo")));
            }
            case "/emergency/list": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Long deptId = longParam(query, "deptId");
                if (deptId == null) {
                    // HIS 侧按登录人的科室数据范围收口；这里用令牌科室，取不到即全院
                    deptId = claimLong(token, "deptId");
                }
                Integer triageLevel = intParam(query, "triageLevel");
                Integer emergencyStatus = intParam(query, "emergencyStatus");
                String keyword = textParam(query, "keyword");
                long total = mapper.emergencyCount(deptId, triageLevel, emergencyStatus, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    int offset = (pageNum - 1) * pageSize;
                    for (Map<String, Object> row : mapper.emergencyPage(
                            deptId, triageLevel, emergencyStatus, keyword, offset, pageSize)) {
                        nodes.add(emergencyRowNode(row));
                    }
                }
                int pages = (int) ((total + pageSize - 1) / pageSize);
                return okPageNodes(nodes, pageNum, pageSize, total, pages);
            }
            case "/patient/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Integer status = intParam(query, "status");
                Integer gender = intParam(query, "gender");
                String patientNo = textParam(query, "patientNo");
                String keyword = textParam(query, "keyword");
                long total = mapper.patientCount(status, patientNo, gender, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.patientPage(status, patientNo, gender, keyword,
                            (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(patientRowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/system/user/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String userName = textParam(query, "userName");
                Integer status = intParam(query, "status");
                // 与接口一致：HIS 此接口的 deptId 形参未被 service 使用，这里同样不按科室过滤
                long total = mapper.userCount(userName, status);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.userPage(userName, status,
                            (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        // 列表是纯展示口径：手机号只出脱敏值，明文不出接口（同 SysUserServiceImpl）
                        node.put("phoneMasked", maskPhone(textField(row, "phone")));
                        node.remove("phone");
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/medicaltech/laboratory/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Long patientId = longParam(query, "patientId");
                Long deptId = longParam(query, "laboratoryDeptId");
                Integer recordStatus = intParam(query, "recordStatus");
                String patientName = textParam(query, "patientName");
                String recordNo = textParam(query, "recordNo");
                String keyword = textParam(query, "keyword");
                long total = mapper.laboratoryRecordCount(patientId, deptId, recordStatus,
                        patientName, recordNo, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.laboratoryRecordPage(patientId, deptId, recordStatus,
                            patientName, recordNo, keyword, (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(recordWithoutPdfSign(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/medicaltech/laboratory/list": {
                List<ObjectNode> nodes = new ArrayList<>();
                for (Map<String, Object> row : mapper.laboratoryRecordList(
                        longParam(query, "patientId"), longParam(query, "laboratoryDeptId"))) {
                    nodes.add(recordWithoutPdfSign(row));
                }
                return okNode(arrayOf(nodes));
            }
            case "/medicaltech/inspection/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Long patientId = longParam(query, "patientId");
                Long deptId = longParam(query, "inspectionDeptId");
                Integer recordStatus = intParam(query, "recordStatus");
                String patientName = textParam(query, "patientName");
                String recordNo = textParam(query, "recordNo");
                String keyword = textParam(query, "keyword");
                long total = mapper.inspectionRecordCount(patientId, deptId, recordStatus,
                        patientName, recordNo, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.inspectionRecordPage(patientId, deptId, recordStatus,
                            patientName, recordNo, keyword, (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(recordWithoutPdfSign(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/medicaltech/inspection/list": {
                List<ObjectNode> nodes = new ArrayList<>();
                for (Map<String, Object> row : mapper.inspectionRecordList(
                        longParam(query, "patientId"), longParam(query, "inspectionDeptId"))) {
                    nodes.add(recordWithoutPdfSign(row));
                }
                return okNode(arrayOf(nodes));
            }
            case "/system/staffSchedule/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                java.time.LocalDate startDate = asLocalDate(textParam(query, "startDate"));
                java.time.LocalDate endDate = asLocalDate(textParam(query, "endDate"));
                Integer orgType = intParam(query, "orgType");
                Long orgId = longParam(query, "orgId");
                Long deptId = longParam(query, "deptId");
                if (deptId == null) {
                    // 接口按登录人数据范围收口（非 admin 只看本科室）；仿真里令牌就代表那个人，同口径
                    deptId = claimLong(token, "deptId");
                }
                Integer staffType = intParam(query, "staffType");
                Integer dutyStatus = intParam(query, "dutyStatus");
                Integer clinicFlag = intParam(query, "clinicFlag");
                String keyword = textParam(query, "keyword");
                long total = mapper.staffScheduleCount(startDate, endDate, orgType, orgId, deptId,
                        staffType, dutyStatus, clinicFlag, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.staffSchedulePage(startDate, endDate, orgType, orgId,
                            deptId, staffType, dutyStatus, clinicFlag, keyword,
                            (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/system/staffPlanRule/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Integer orgType = intParam(query, "orgType");
                Long orgId = longParam(query, "orgId");
                Integer staffType = intParam(query, "staffType");
                Integer status = intParam(query, "status");
                long total = mapper.staffPlanRuleCount(orgType, orgId, staffType, status);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.staffPlanRulePage(orgType, orgId, staffType, status,
                            (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/patient/daySurgery/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Integer status = intParam(query, "status");
                Boolean openOnly = boolParam(query, "openOnly");
                Long itemId = longParam(query, "itemId");
                Long deptId = longParam(query, "deptId");
                if (deptId == null) {
                    deptId = claimLong(token, "deptId");
                }
                String dateFrom = textParam(query, "dateFrom");
                String dateTo = textParam(query, "dateTo");
                String keyword = textParam(query, "keyword");
                // overdueOnly 未复刻（要按 max_stay_hours 与手术时间比出超时台次，仿真不用这个筛选）
                long total = mapper.daySurgeryCount(status, openOnly, deptId, itemId, dateFrom, dateTo, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.daySurgeryPage(status, openOnly, deptId, itemId,
                            dateFrom, dateTo, keyword, (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        node.put("statusText", labelOf(DAY_SURGERY_STATUS_LABELS, intField(row, "status")));
                        node.put("leaveTypeText", labelOf(DAY_SURGERY_LEAVE_TYPE_LABELS, intField(row, "leaveType")));
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/charge/archiveBorrow/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String borrowNo = textParam(query, "borrowNo");
                Integer borrowType = intParam(query, "borrowType");
                Integer status = intParam(query, "status");
                String keyword = textParam(query, "keyword");
                long total = mapper.archiveBorrowCount(borrowNo, borrowType, status, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.archiveBorrowPage(borrowNo, borrowType, status, keyword,
                            (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/purchase/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Integer bizType = intParam(query, "bizType");
                String orderNo = textParam(query, "orderNo");
                Long supplierId = longParam(query, "supplierId");
                Integer approvalStatus = intParam(query, "approvalStatus");
                String dateStart = textParam(query, "dateStart");
                String dateEnd = textParam(query, "dateEnd");
                long total = mapper.purchaseOrderCount(bizType, orderNo, supplierId, approvalStatus,
                        dateStart, dateEnd);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.purchaseOrderPage(bizType, orderNo, supplierId,
                            approvalStatus, dateStart, dateEnd, (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/appoint/boardList": {
                List<ObjectNode> nodes = new ArrayList<>();
                for (Map<String, Object> row : mapper.appointBoard(textParam(query, "startDate"),
                        textParam(query, "endDate"), longParam(query, "deptId"), longParam(query, "doctorId"))) {
                    nodes.add(rowNode(row));
                }
                return okNode(arrayOf(nodes));
            }
            case "/report/drg/result/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Long summaryId = longParam(query, "summaryId");
                Integer simStatus = intParam(query, "simStatus");
                String version = textParam(query, "version");
                String keyword = textParam(query, "keyword");
                long total = mapper.drgResultCount(summaryId, simStatus, version, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.drgResultPage(summaryId, simStatus, version, keyword,
                            (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/patient/death/cert/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Integer certStatus = intParam(query, "certStatus");
                String kw = textParam(query, "keyword");
                long total = mapper.deathCertCount(certStatus, kw);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.deathCertPage(certStatus, kw,
                            (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        node.put("certStatusText", labelOf(DEATH_CERT_STATUS_LABELS, intField(row, "certStatus")));
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/patient/icu/stay/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Integer status = intParam(query, "status");
                Long wardId = longParam(query, "wardId");
                String kw = textParam(query, "keyword");
                long total = mapper.icuStayCount(status, wardId, kw);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.icuStayPage(status, wardId, kw,
                            (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/nursing/schedule/weekMatrix": {
                Integer unitType = intOr(intParam(query, "unitType"), 1);
                Long unitId = longParam(query, "wardId");
                if (unitId == null) {
                    unitId = longParam(query, "unitId");
                }
                Map<String, Object> unit = unitId == null ? null : mapper.scheduleUnit(unitType, unitId);
                if (unit == null) {
                    // 病区/门诊单元不存在：接口是业务报错，别回一张空矩阵让人以为「这周没人排班」
                    return null;
                }
                // 周起始日按「所在周的周一」归一，同 BizScheduleServiceImpl#mondayOf
                java.time.LocalDate weekStart = asLocalDate(textParam(query, "weekStart"));
                if (weekStart == null) {
                    weekStart = java.time.LocalDate.now();
                }
                weekStart = weekStart.minusDays(weekStart.getDayOfWeek().getValue() - 1L);
                java.time.LocalDate weekEnd = weekStart.plusDays(6);
                int orgType = unitType == 1 ? 2 : 1;
                Long orgId = unitId;

                ObjectNode data = NF.objectNode();
                data.put("unitType", unitType);
                data.put("wardId", String.valueOf(unitId));
                data.put("wardName", textField(unit, "wardName"));
                data.put("deptId", textField(unit, "deptId"));
                data.put("deptName", textField(unit, "deptName"));
                data.put("weekStart", weekStart.toString());
                data.put("weekEnd", weekEnd.toString());
                ArrayNode days = data.putArray("days");
                for (int i = 0; i < 7; i++) {
                    days.add(weekStart.plusDays(i).toString());
                }
                data.set("nurses", rowsArray(mapper.scheduleNurses(longField(unit, "deptId"), null, 200)));
                ArrayNode shiftNodes = rowsArray(mapper.nursingShifts());
                for (JsonNode shift : shiftNodes) {
                    String start = shift.path("startTime").asText("");
                    ((ObjectNode) shift).put("night", start.length() >= 5
                            && (start.compareTo("08:00") < 0 || start.compareTo("16:00") >= 0));
                }
                data.set("shifts", shiftNodes);
                ArrayNode cells = NF.arrayNode();
                for (Map<String, Object> row : mapper.scheduleWeekCells(orgType, orgId, weekStart, weekEnd)) {
                    ObjectNode cell = rowNode(row);
                    cell.put("scheduleStatusText", labelOf(DUTY_STATUS_LABELS, intField(row, "scheduleStatus")));
                    cell.put("publishStatusText", labelOf(PUBLISH_STATUS_LABELS, intField(row, "publishStatus")));
                    cells.add(cell);
                }
                data.set("cells", cells);
                return okObject(data);
            }
            case "/equipment/equipment/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String keyword = textParam(query, "keyword");
                Integer category = intParam(query, "category");
                Integer status = intParam(query, "status");
                Integer rentable = intParam(query, "rentable");
                long total = mapper.equipmentCount(keyword, category, status, rentable);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.equipmentPage(keyword, category, status, rentable,
                            (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        // 口径同 EquipmentServiceImpl#toVo：过期 = 最新计量 valid_until 早于今天
                        LocalDate meteringValidUntil = asLocalDate(textField(row, "meteringValidUntil"));
                        node.put("meteringExpired",
                                meteringValidUntil != null && meteringValidUntil.isBefore(LocalDate.now()));
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/equipment/maintain/plan/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Integer planYear = intParam(query, "planYear");
                Integer planMonth = intParam(query, "planMonth");
                Long deptId = longParam(query, "deptId");
                Integer status = intParam(query, "status");
                Boolean overdueOnly = boolParam(query, "overdueOnly");
                String keyword = textParam(query, "keyword");
                long total = mapper.maintainPlanCount(planYear, planMonth, deptId, status, overdueOnly, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    LocalDate today = LocalDate.now();
                    for (Map<String, Object> row : mapper.maintainPlanPage(planYear, planMonth, deptId, status,
                            overdueOnly, keyword, (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        Integer planStatus = intField(row, "status");
                        node.put("maintainTypeText", labelOf(MAINTAIN_TYPE_LABELS, intField(row, "maintainType")));
                        node.put("responsibleText",
                                labelOf(MAINTAIN_RESPONSIBLE_LABELS, intField(row, "responsible")));
                        node.put("statusText", labelOf(MAINTAIN_PLAN_STATUS_LABELS, planStatus));
                        LocalDate planDate = asLocalDate(textField(row, "planDate"));
                        boolean open = planStatus != null && (planStatus == 1 || planStatus == 2);
                        node.put("overdueDays", open && planDate != null && planDate.isBefore(today)
                                ? (int) (today.toEpochDay() - planDate.toEpochDay()) : 0);
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/equipment/maintain/order/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Integer status = intParam(query, "status");
                Integer planYear = intParam(query, "planYear");
                Integer responsible = intParam(query, "responsible");
                Long deptId = longParam(query, "deptId");
                String keyword = textParam(query, "keyword");
                long total = mapper.maintainOrderCount(status, planYear, responsible, deptId, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.maintainOrderPage(status, planYear, responsible,
                            deptId, keyword, (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        node.put("maintainTypeText", labelOf(MAINTAIN_TYPE_LABELS, intField(row, "maintainType")));
                        node.put("responsibleText",
                                labelOf(MAINTAIN_RESPONSIBLE_LABELS, intField(row, "responsible")));
                        node.put("statusText", labelOf(MAINTAIN_ORDER_STATUS_LABELS, intField(row, "status")));
                        Integer result = intField(row, "maintainResult");
                        node.put("maintainResultText", labelOf(TREATMENT_NORMAL_LABELS, result));
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/iot/event/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String deviceType = textParam(query, "deviceType");
                String deviceNo = textParam(query, "deviceNo");
                Integer handledFlag = intParam(query, "handledFlag");
                Integer minLevel = intParam(query, "minLevel");
                String startTime = textParam(query, "startTime");
                String endTime = textParam(query, "endTime");
                long total = mapper.iotEventCount(deviceType, deviceNo, handledFlag, minLevel,
                        startTime, endTime);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.iotEventPage(deviceType, deviceNo, handledFlag,
                            minLevel, startTime, endTime, (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        node.put("levelText", labelOf(IOT_EVENT_LEVEL_LABELS, intField(row, "level")));
                        node.put("handledFlagText",
                                labelOf(IOT_EVENT_HANDLE_LABELS, intField(row, "handledFlag")));
                        // 事件码文案不全量复刻（IotEventCodeEnum 80+ 项）：不填，调用方按码值兜底显示
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/iot/deviceRental/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Integer status = intParam(query, "status");
                String keyword = textParam(query, "keyword");
                long total = mapper.deviceRentalCount(status, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.deviceRentalPage(status, keyword,
                            (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        node.put("statusText", codeLabel(intField(row, "status"), DEVICE_RENTAL_ORDER_STATUS));
                        node.put("urgencyText", codeLabel(intField(row, "urgency"), DEVICE_RENTAL_URGENCY));
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/patient/checkup/package/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Integer status = intParam(query, "status");
                Integer reviewStatus = intParam(query, "reviewStatus");
                String keyword = textParam(query, "keyword");
                long total = mapper.checkupPackageCount(status, reviewStatus, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.checkupPackagePage(status, reviewStatus, keyword,
                            (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        // review_status 为 null 时 HIS 按「草稿」出，文案跟着走
                        int review = intOr(intField(row, "reviewStatus"), 0);
                        node.put("reviewStatus", review);
                        node.put("reviewStatusText", labelOf(CHECKUP_PACKAGE_REVIEW_LABELS, review));
                        BigDecimal listPrice = asDecimal(field(row, "listPrice"));
                        BigDecimal floorRate = asDecimal(field(row, "floorRate"));
                        if (listPrice != null && floorRate != null) {
                            node.put("floorPrice", listPrice.multiply(floorRate).setScale(2, RoundingMode.HALF_UP));
                        }
                        // 可用于登记：审核已生效且套餐启用
                        node.put("effective", review == 2 && intOr(intField(row, "status"), 0) == 1);
                        // currentListPrice / priceOutdated 要按项目目录实时价逐项重算（三张目录表 join），
                        // simlab 不读这两项，刻意不复刻，调用方按缺失兜底
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/patient/checkup/record/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Integer recordStatus = intParam(query, "recordStatus");
                Integer personType = intParam(query, "personType");
                String checkupDate = textParam(query, "checkupDate");
                Integer reportStatus = intParam(query, "reportStatus");
                boolean abnormalOnly = Boolean.TRUE.equals(boolParam(query, "abnormalOnly"));
                String keyword = textParam(query, "keyword");
                long total = mapper.checkupRecordCount(recordStatus, personType, checkupDate, keyword,
                        abnormalOnly ? 1 : 0, reportStatus);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.checkupRecordPage(recordStatus, personType, checkupDate,
                            keyword, abnormalOnly ? 1 : 0, reportStatus,
                            (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        // 无报告时文案退回登记状态口径；有报告按报告状态出
                        if (field(row, "reportId") == null) {
                            node.put("reportStatusText",
                                    intOr(intField(row, "recordStatus"), 0) == CHECKUP_RECORD_REPORTED ? "已出报告" : "未生成");
                        } else {
                            node.put("reportStatusText",
                                    labelOf(CHECKUP_REPORT_LABELS, intField(row, "reportStatus")));
                            // 报告已签发时列表时间以签发时间为准（同 fillRecord 覆盖 reportTime）
                            Object issueTime = field(row, "issueTime");
                            if (issueTime != null) {
                                node.set("reportTime", node.get("issueTime"));
                            }
                        }
                        // techPendingCount（医技挂接待回条数）要查检查/检验单据状态，simlab 不读，刻意不复刻
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/medicaltech/criticalValue/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Long patientId = longParam(query, "patientId");
                Integer status = intParam(query, "status");
                Integer criticalType = intParam(query, "criticalType");
                String keyword = textParam(query, "keyword");
                String startDate = textParam(query, "startDate");
                String endDate = textParam(query, "endDate");
                boolean overdueOnly = Boolean.TRUE.equals(boolParam(query, "overdueOnly"));
                long total = mapper.criticalValueCount(patientId, status, criticalType, keyword,
                        startDate, endDate, overdueOnly ? 1 : 0);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.criticalValuePage(patientId, status, criticalType,
                            keyword, startDate, endDate, overdueOnly ? 1 : 0,
                            (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        int code = intOr(intField(row, "status"), 0);
                        Integer type = intField(row, "criticalType");
                        node.put("genderText", genderText(intField(row, "gender")));
                        node.put("statusText", codeLabel(code, CRITICAL_VALUE_STATUS_LABELS));
                        node.put("criticalTypeText", codeLabel(type, CRITICAL_TYPE_LABELS));
                        // 结果串：值 + 单位 + 偏高/偏低箭头（同 buildResultText）
                        StringBuilder result = new StringBuilder();
                        result.append(field(row, "resultValue") == null ? "" : String.valueOf(field(row, "resultValue")));
                        Object unit = field(row, "resultUnit");
                        if (unit != null && !String.valueOf(unit).isBlank()) {
                            result.append(' ').append(unit);
                        }
                        if (type != null && type == 2) {
                            result.append(" ↑");
                        } else if (type != null && type == 1) {
                            result.append(" ↓");
                        }
                        node.put("resultText", result.toString());
                        // 超时：只在待接收/已接收且 deadline 已过时为 true
                        boolean overdue = (code == 1 || code == 2) && field(row, "deadlineTime") != null
                                && deadlinePassed(field(row, "deadlineTime"));
                        node.put("overdue", overdue);
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/medicaltech/bloodBank/inventoryListPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String bagNo = textParam(query, "bagNo");
                Integer bloodType = intParam(query, "bloodType");
                Integer rhType = intParam(query, "rhType");
                Integer componentType = intParam(query, "componentType");
                Integer status = intParam(query, "status");
                String storageLoc = textParam(query, "storageLoc");
                Integer expireWithinDays = intParam(query, "expireWithinDays");
                long total = mapper.bloodInventoryCount(bagNo, bloodType, rhType, componentType, status,
                        storageLoc, expireWithinDays);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.bloodInventoryPage(bagNo, bloodType, rhType,
                            componentType, status, storageLoc, expireWithinDays,
                            (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        node.put("aboVerifyText", intOr(intField(row, "aboVerify"), 0) == 1 ? "已复核" : "未复核");
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/medicaltech/examAppoint/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String apptNo = textParam(query, "apptNo");
                String keyword = textParam(query, "keyword");
                Long patientId = longParam(query, "patientId");
                Long deviceId = longParam(query, "deviceId");
                Long examDeptId = longParam(query, "examDeptId");
                Integer status = intParam(query, "status");
                String startDate = textParam(query, "startDate");
                String endDate = textParam(query, "endDate");
                Integer deviceType = intParam(query, "deviceType");
                long total = mapper.examAppointCount(apptNo, keyword, patientId, deviceId, examDeptId,
                        status, startDate, endDate, deviceType);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.examAppointPage(apptNo, keyword, patientId, deviceId,
                            examDeptId, status, startDate, endDate, deviceType,
                            (pageNum - 1) * pageSize, pageSize)) {
                        // statusText / timeRange 由 SQL 按字典拼好，key 已是 VO 字段名
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/medicaltech/examAppoint/pendingListPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String keyword = textParam(query, "keyword");
                Long patientId = longParam(query, "patientId");
                Integer isEmergency = intParam(query, "isEmergency");
                String startDate = textParam(query, "startDate");
                String endDate = textParam(query, "endDate");
                long total = mapper.examApplyPendingCount(keyword, patientId, isEmergency, startDate, endDate);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.examApplyPendingPage(keyword, patientId, isEmergency,
                            startDate, endDate, (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        // 排得上号 = 项目在库且启用且参与预约且有在售设备承接；死单直接标原因，别让人白点
                        Integer itemStatus = intField(row, "itemStatus");
                        Integer itemAppointment = intField(row, "itemAppointment");
                        int deviceCount = intOr(intField(row, "deviceCount"), 0);
                        String blockReason = null;
                        if (field(row, "itemStatus") == null && field(row, "itemId") != null) {
                            blockReason = "项目不在检查项目字典";
                        } else if (field(row, "itemId") != null && (itemStatus == null || itemStatus != 1)) {
                            blockReason = "项目已停用";
                        } else if (field(row, "itemId") != null
                                && (itemAppointment == null || itemAppointment != 1)) {
                            blockReason = "项目不参与预约";
                        } else if (field(row, "itemId") != null && deviceCount == 0) {
                            blockReason = "无在售设备承接";
                        }
                        node.put("bookable", blockReason == null);
                        if (blockReason != null) {
                            node.put("blockReason", blockReason);
                        }
                        // 项目字典内部列只用于判 bookable，不外泄成 VO 字段
                        node.remove("itemStatus");
                        node.remove("itemAppointment");
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/shift/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String keyword = textParam(query, "keyword");
                Integer status = intParam(query, "status");
                Integer useScope = intParam(query, "useScope");
                long total = mapper.shiftCount(keyword, status, useScope);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.shiftPage(keyword, status, useScope,
                            (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/system/dutyRoster/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                // 区间缺省 = 本月（同 DutyRosterServiceImpl：begin 取月初、end 取月末）
                LocalDate today = LocalDate.now();
                String beginDate = textParam(query, "beginDate");
                String endDate = textParam(query, "endDate");
                if (beginDate == null || beginDate.isBlank()) {
                    beginDate = today.withDayOfMonth(1).toString();
                }
                if (endDate == null || endDate.isBlank()) {
                    endDate = today.withDayOfMonth(today.lengthOfMonth()).toString();
                }
                Integer shiftType = intParam(query, "shiftType");
                Integer roleType = intParam(query, "roleType");
                Long dutyTypeId = longParam(query, "dutyTypeId");
                Long employeeId = longParam(query, "employeeId");
                Long postId = longParam(query, "postId");
                Integer dutyScope = intParam(query, "dutyScope");
                boolean adminOnly = Boolean.TRUE.equals(boolParam(query, "adminOnly"));
                long total = mapper.dutyRosterCount(beginDate, endDate, shiftType, roleType, dutyTypeId,
                        employeeId, postId, dutyScope, adminOnly ? 1 : 0);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.dutyRosterPage(beginDate, endDate, shiftType, roleType,
                            dutyTypeId, employeeId, postId, dutyScope, adminOnly ? 1 : 0,
                            (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        node.put("dutyScopeText", codeLabel(intField(row, "dutyScope"), DUTY_SCOPE_LABELS));
                        node.put("publishStatusText",
                                labelOf(PUBLISH_STATUS_LABELS, intField(row, "publishStatus")));
                        // 值班类型名/级别/出勤方式等文案未复刻（simlab 只读 publishStatus 与点位主键）
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 药品批次库存：simlab 补药/清库按 stockRoom + drugName 扫批次
            case "/pharmacy/stockListPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String drugName = textParam(query, "drugName");
                Integer stockStatus = intParam(query, "stockStatus");
                Integer stockRoom = intParam(query, "stockRoom");
                long total = mapper.drugStockCount(drugName, stockStatus, stockRoom);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.drugStockPage(drugName, stockStatus, stockRoom,
                            (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        node.put("stockRoomText", codeLabel(intField(row, "stockRoom"), STOCK_ROOM_LABELS));
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 药品库存流水：simlab 核对调拨出/入成对
            case "/pharmacy/stockLogListPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String drugName = textParam(query, "drugName");
                Integer changeType = intParam(query, "changeType");
                long total = mapper.drugStockLogCount(drugName, changeType);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.drugStockLogPage(drugName, changeType,
                            (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        node.put("changeTypeText",
                                codeLabel(intField(row, "changeType"), DRUG_STOCK_CHANGE_LABELS));
                        node.put("stockRoomText", codeLabel(intField(row, "stockRoom"), STOCK_ROOM_LABELS));
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 耗材批次库存：simlab 扫近效期与可用量
            case "/supplies/stockListPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String keyword = textParam(query, "keyword");
                Integer category = intParam(query, "category");
                Integer stockStatus = intParam(query, "stockStatus");
                long total = mapper.consumableStockCount(keyword, category, stockStatus);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.consumableStockPage(keyword, category, stockStatus,
                            (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 耗材库存流水：simlab 按 changeType 取领用台账
            case "/supplies/stockLogListPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String keyword = textParam(query, "keyword");
                Integer changeType = intParam(query, "changeType");
                long total = mapper.consumableStockLogCount(keyword, changeType);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.consumableStockLogPage(keyword, changeType,
                            (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 双向转诊：simlab 按 referralStatus 过滤后回读对账
            case "/patient/referral/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Long patientId = longParam(query, "patientId");
                Integer direction = intParam(query, "direction");
                Integer referralStatus = intParam(query, "referralStatus");
                String toHospital = textParam(query, "toHospital");
                long total = mapper.referralCount(patientId, direction, referralStatus, toHospital);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.referralPage(patientId, direction, referralStatus,
                            toHospital, (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        node.put("directionText", codeLabel(intField(row, "direction"), REFERRAL_DIRECTION_LABELS));
                        node.put("referralStatusText",
                                labelOf(REFERRAL_STATUS_LABELS, intField(row, "referralStatus")));
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 上报台账：simlab 只读 periodValue / status（按 reportType 过滤后对账期间重复）
            case "/report/statReport/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String keyword = textParam(query, "keyword");
                Integer reportType = intParam(query, "reportType");
                Integer status = intParam(query, "status");
                String periodValue = textParam(query, "periodValue");
                String startDate = textParam(query, "startDate");
                String endDate = textParam(query, "endDate");
                long total = mapper.statReportCount(keyword, reportType, status, periodValue, startDate, endDate);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.statReportPage(keyword, reportType, status,
                            periodValue, startDate, endDate, (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 出院随访任务：simlab 只读 id / patientName / remark（filter followupStatus=1）
            case "/charge/followup/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Long patientId = longParam(query, "patientId");
                String patientName = textParam(query, "patientName");
                Integer followupType = intParam(query, "followupType");
                Integer followupStatus = intParam(query, "followupStatus");
                Long deptId = longParam(query, "deptId");
                boolean overdueOnly = Boolean.TRUE.equals(boolParam(query, "overdueOnly"));
                long total = mapper.followupCount(patientId, patientName, followupType, followupStatus,
                        deptId, overdueOnly);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.followupPage(patientId, patientName, followupType,
                            followupStatus, deptId, overdueOnly, (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 病案归档台账：simlab 只用 id / archiveNo（filter archiveStatus=1），未按科室范围收口
            case "/charge/archive/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Long patientId = longParam(query, "patientId");
                Integer archiveStatus = intParam(query, "archiveStatus");
                String keyword = textParam(query, "keyword");
                long total = mapper.archiveCount(patientId, archiveStatus, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.archivePage(patientId, archiveStatus, keyword,
                            (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 病案编码任务：simlab 只用 id（filter status=1，池空时调 /charge/codeTask/sync）
            case "/charge/codeTask/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String taskNo = textParam(query, "taskNo");
                Integer status = intParam(query, "status");
                Long coderId = longParam(query, "coderId");
                String keyword = textParam(query, "keyword");
                long total = mapper.codeTaskCount(taskNo, status, coderId, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.codeTaskPage(taskNo, status, coderId, keyword,
                            (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 发药明细：simlab 只用 id / prescriptionId（filter patientId）
            case "/charge/dispensing/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Long patientId = longParam(query, "patientId");
                String patientName = textParam(query, "patientName");
                String prescriptionNo = textParam(query, "prescriptionNo");
                Integer dispensingStatus = intParam(query, "dispensingStatus");
                long total = mapper.dispensingCount(patientId, patientName, prescriptionNo, dispensingStatus);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.dispensingPage(patientId, patientName, prescriptionNo,
                            dispensingStatus, (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 票据记录：simlab 只用 id / billId（filter billId + invoiceStatus）
            case "/charge/invoice/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Long patientId = longParam(query, "patientId");
                Long billId = longParam(query, "billId");
                Integer invoiceStatus = intParam(query, "invoiceStatus");
                String keyword = textParam(query, "keyword");
                long total = mapper.invoiceCount(patientId, billId, invoiceStatus, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.invoicePage(patientId, billId, invoiceStatus, keyword,
                            (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 在院欠费榜：simlab 只判 records 存在（filter keyword）
            case "/charge/inpatient/arrears/board": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String keyword = textParam(query, "keyword");
                long total = mapper.arrearsBoardCount(keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.arrearsBoardPage(keyword,
                            (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 结算账单分页：simlab 用 id/billStatus/billType/paidAmount/unpaidAmount（床旁扫码金额也取 unpaidAmount）
            case "/charge/settlementBill/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Integer encounterType = intParam(query, "encounterType");
                Long encounterId = longParam(query, "encounterId");
                Long patientId = longParam(query, "patientId");
                Boolean unpaidOnly = boolParam(query, "unpaidOnly");
                Integer billStatus = intParam(query, "billStatus");
                List<Integer> billStatusList = intListParam(query, "billStatusList");
                Integer billType = intParam(query, "billType");
                Integer settlementMode = intParam(query, "settlementMode");
                Long billById = longParam(query, "billById");
                LocalDate beginDate = localDateParam(query, "beginDate");
                LocalDate endDate = localDateParam(query, "endDate");
                String keyword = textParam(query, "keyword");
                long total = mapper.settlementBillCount(encounterType, encounterId, patientId, unpaidOnly,
                        billStatus, billStatusList, billType, settlementMode, billById, beginDate, endDate, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.settlementBillPage(encounterType, encounterId, patientId,
                            unpaidOnly, billStatus, billStatusList, billType, settlementMode, billById,
                            beginDate, endDate, keyword, (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 药品入库单分页：simlab 只判 inboundStatus / id
            case "/drugInbound/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String inboundNo = textParam(query, "inboundNo");
                Integer inboundType = intParam(query, "inboundType");
                Integer inboundStatus = intParam(query, "inboundStatus");
                String purchaseOrderNo = textParam(query, "purchaseOrderNo");
                String dateStart = textParam(query, "dateStart");
                String dateEnd = textParam(query, "dateEnd");
                long total = mapper.drugInboundCount(inboundNo, inboundType, inboundStatus, purchaseOrderNo,
                        dateStart, dateEnd);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.drugInboundPage(inboundNo, inboundType, inboundStatus,
                            purchaseOrderNo, dateStart, dateEnd, (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 在用设备绑定：接口 data 是数组（不是分页对象），调用方按 isArray 判定
            case "/iot/bind/listActiveBinds": {
                return ok(mapper.activeIotBinds(textParam(query, "deviceType")));
            }
            // 我的治疗/处置申请：「我的」按登录人 employeeId 收口，无 employeeId 时给空页（同接口口径）
            case "/emr/treatment/myApplyListPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Long doctorId = claimLong(token, "employeeId");
                if (doctorId == null) {
                    return okPageNodes(new ArrayList<>(), pageNum, pageSize, 0, 0);
                }
                String keyword = textParam(query, "keyword");
                Long patientId = longParam(query, "patientId");
                Long registId = longParam(query, "registId");
                Integer applyStatus = intParam(query, "applyStatus");
                LocalDate startDate = localDateParam(query, "startDate");
                LocalDate endDate = localDateParam(query, "endDate");
                long total = mapper.treatmentApplyCount(doctorId, keyword, patientId, registId, applyStatus,
                        startDate, endDate);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.treatmentApplyPage(doctorId, keyword, patientId, registId,
                            applyStatus, startDate, endDate, (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 死亡登记簿分页：simlab 只判 records / id / admissionId
            case "/patient/death/register/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String keyword = textParam(query, "keyword");
                Integer registerStatus = intParam(query, "registerStatus");
                Integer deathType = intParam(query, "deathType");
                long total = mapper.deathRegisterCount(keyword, registerStatus, deathType);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.deathRegisterPage(keyword, registerStatus, deathType,
                            (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 医保结算结果分页：simlab 只判 records 非空 + id / settleId
            case "/report/medpay/result/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String payMode = textParam(query, "payMode");
                Integer calcStatus = intParam(query, "calcStatus");
                Integer source = intParam(query, "source");
                String keyword = textParam(query, "keyword");
                long total = mapper.medpayResultCount(payMode, calcStatus, source, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.medpayResultPage(payMode, calcStatus, source, keyword,
                            (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 满意度发放台账：simlab 传 dispatchStatus + 大 pageSize（30）
            case "/survey/dispatch/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String keyword = textParam(query, "keyword");
                Long patientId = longParam(query, "patientId");
                Integer sourceType = intParam(query, "sourceType");
                Integer dispatchStatus = intParam(query, "dispatchStatus");
                Integer channel = intParam(query, "channel");
                Boolean overdueOnly = boolParam(query, "overdueOnly");
                long total = mapper.surveyDispatchCount(keyword, patientId, sourceType, dispatchStatus, channel,
                        overdueOnly);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.surveyDispatchPage(keyword, patientId, sourceType,
                            dispatchStatus, channel, overdueOnly, (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 供应商下拉：接口 data 是数组（只出启用档，按供应商编码升序）
            case "/supplier/selectList": {
                return ok(mapper.supplierSelectList(intParam(query, "supplierType")));
            }
            // 收费台「待收费就诊」：encounterType 是接口必填项，缺了交回 HTTP 让接口按 400 报
            case "/charge/settlementBill/pendingListPage": {
                Integer encounterType = intParam(query, "encounterType");
                if (encounterType == null) {
                    throw new IllegalStateException("pendingListPage 缺 encounterType，交回接口校验");
                }
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                String keyword = textParam(query, "keyword");
                long total = mapper.pendingEncounterCount(encounterType, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.pendingEncounterPage(encounterType, keyword,
                            (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 慢特病备案台账分页：simlab 只按 regStatus 取台账
            case "/charge/ybChronic/regListPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Integer regStatus = intParam(query, "regStatus");
                Integer diseaseType = intParam(query, "diseaseType");
                Long catalogId = longParam(query, "catalogId");
                Long patientId = longParam(query, "patientId");
                Long applicantEmpId = longParam(query, "applicantEmpId");
                String keyword = textParam(query, "keyword");
                Boolean onlyExpired = boolParam(query, "onlyExpired");
                long total = mapper.ybChronicRegCount(regStatus, diseaseType, catalogId, patientId,
                        applicantEmpId, keyword, onlyExpired);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.ybChronicRegPage(regStatus, diseaseType, catalogId,
                            patientId, applicantEmpId, keyword, onlyExpired,
                            (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 麻醉体征序列：data 是数组，调用方按 isArray 判「有无体征」
            case "/patient/inpatient/anesthesia/listVitals": {
                return ok(mapper.anesthesiaVitals(longParam(query, "recordId")));
            }
            // 可预约检查设备下拉：data 是数组（itemId 给了就只回映射表能做的设备）
            case "/medicaltech/examDevice/selectList": {
                return ok(mapper.examDeviceSelectList(intParam(query, "deviceType"),
                        longParam(query, "itemId")));
            }
            // 住院会诊分页：simlab 用 consultStatus + toDeptId 取工作台待办
            case "/patient/inpatient/consultation/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Long admissionId = longParam(query, "admissionId");
                Long patientId = longParam(query, "patientId");
                Long fromDeptId = longParam(query, "fromDeptId");
                Long toDeptId = longParam(query, "toDeptId");
                Integer consultStatus = intParam(query, "consultStatus");
                Integer consultType = intParam(query, "consultType");
                Integer consultCategory = intParam(query, "consultCategory");
                Integer isUrgent = intParam(query, "isUrgent");
                // 接口这参是整数（0/1）；调用方写 true 也认
                Integer unfinishedOnly = intParam(query, "unfinishedOnly");
                if (unfinishedOnly == null && Boolean.TRUE.equals(boolParam(query, "unfinishedOnly"))) {
                    unfinishedOnly = 1;
                }
                String keyword = textParam(query, "keyword");
                long total = mapper.consultationCount(admissionId, patientId, fromDeptId, toDeptId,
                        consultStatus, consultType, consultCategory, isUrgent, unfinishedOnly, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.consultationPage(admissionId, patientId, fromDeptId,
                            toDeptId, consultStatus, consultType, consultCategory, isUrgent, unfinishedOnly,
                            keyword, (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            // 门诊队列分页（simlab 各场景靠它把 registId 换成 queueId）：
            // 日期口径与接口一致 —— startTime/endTime 齐了按 arrive_time 区间，否则 date 按整天；
            // 排序 IFNULL(triage_level,4) ASC, sequence_no ASC（门诊行无级别 → FIFO）。
            // 不收口 deptScope：simlab 恒传 deptId，空则不限（接口侧会按登录科室收窄）。
            case "/queue/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Long deptId = longParam(query, "deptId");
                Integer queueStatus = intParam(query, "queueStatus");
                List<Integer> queueStatuses = intListParam(query, "queueStatuses");
                Long doctorId = longParam(query, "doctorId");
                Boolean unTriageOnly = boolParam(query, "unTriageOnly");
                List<Integer> registTypes = intListParam(query, "registTypes");
                String visitDate = textParam(query, "visitDate");
                String startTime = textParam(query, "startTime");
                String endTime = textParam(query, "endTime");
                String date = textParam(query, "date");
                String arriveBegin = null;
                String arriveEnd = null;
                if (startTime != null && endTime != null) {
                    arriveBegin = startTime;
                    arriveEnd = endTime;
                } else if (date != null) {
                    arriveBegin = date + " 00:00:00";
                    arriveEnd = date + " 23:59:59";
                }
                String keyword = textParam(query, "keyword");
                long total = mapper.queueCount(deptId, queueStatus, queueStatuses, doctorId, unTriageOnly,
                        registTypes, visitDate, arriveBegin, arriveEnd, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.queuePage(deptId, queueStatus, queueStatuses, doctorId,
                            unTriageOnly, registTypes, visitDate, arriveBegin, arriveEnd, keyword,
                            (pageNum - 1) * pageSize, pageSize)) {
                        nodes.add(rowNode(row));
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }            case "/emr/pathway/activeEnrollByAdmission": {
                Long admissionId = longParam(query, "admissionId");
                Map<String, Object> enroll = admissionId == null ? null : mapper.pathwayActiveEnroll(admissionId);
                if (enroll == null) {
                    // 没在径：接口回 data:null，调用方靠 null 判断「未入径」
                    return okNullable(null);
                }
                ObjectNode data = rowNode(enroll);
                Integer totalDays = intField(enroll, "totalDays");
                data.set("currentDay", intNode(pathwayCurrentDay(intField(enroll, "status"),
                        asLocalDate(field(enroll, "enrollDate")), asLocalDate(field(enroll, "finishDate")), totalDays)));
                data.set("timely", NF.booleanNode(pathwayTimely(asLocalDateTime(field(enroll, "admitTime")),
                        asLocalDateTime(field(enroll, "enrollTime")))));
                ArrayNode steps = data.putArray("steps");
                Long pathwayId = longField(enroll, "pathwayId");
                if (pathwayId != null) {
                    for (Map<String, Object> step : mapper.pathwaySteps(pathwayId)) {
                        steps.add(rowNode(step));
                    }
                }
                return okObject(data);
            }
            case "/emr/pathway/getDetailById": {
                Long pathwayId = longParam(query, "id");
                Map<String, Object> template = pathwayId == null ? null : mapper.pathwayById(pathwayId);
                if (template == null) {
                    // 模板不存在或已删除：接口是业务报错
                    return null;
                }
                ObjectNode data = rowNode(template);
                ArrayNode steps = data.putArray("steps");
                for (Map<String, Object> step : mapper.pathwaySteps(pathwayId)) {
                    steps.add(rowNode(step));
                }
                return okObject(data);
            }
            case "/emr/pathway/activeSelectList": {
                // 不传 deptId 即全院；SQL 里 <if> 判 null
                return ok(mapper.pathwayActiveList(longParam(query, "deptId")));
            }
            case "/patient/inpatient/nursing/tempSheet": {
                Long admissionId = longParam(query, "admissionId");
                Map<String, Object> header = admissionId == null ? null : mapper.tempSheetHeader(admissionId);
                if (header == null) {
                    // 入院记录不存在：接口侧是业务报错，别回一张空表
                    return null;
                }
                String beginDate = textParam(query, "beginDate");
                String endDate = textParam(query, "endDate");
                String endTime = endDate == null || endDate.isEmpty() ? null : endDate + " 23:59:59";
                List<Map<String, Object>> rows = mapper.tempSheetPoints(admissionId,
                        beginDate == null || beginDate.isEmpty() ? null : beginDate, endTime);

                ObjectNode data = NF.objectNode();
                data.set("admissionId", idTextNode(admissionId));
                data.put("patientName", textField(header, "patientName"));
                data.put("bedNo", textField(header, "bedNo"));
                data.put("beginDate", beginDate);
                data.put("endDate", endDate);
                data.put("pointCount", rows.size());
                BigDecimal minTemp = null;
                BigDecimal maxTemp = null;
                Integer maxPulse = null;
                ArrayNode points = data.putArray("points");
                for (Map<String, Object> row : rows) {
                    BigDecimal temperature = asDecimal(field(row, "temperature"));
                    Integer pulse = intField(row, "pulse");
                    ObjectNode point = points.addObject();
                    point.set("recordId", idTextNode(longField(row, "id")));
                    LocalDateTime measureTime = asLocalDateTime(field(row, "measureTime"));
                    point.set("measureTime", timeNode(field(row, "measureTime")));
                    point.put("measureDate", measureTime == null ? null : measureTime.toLocalDate().toString());
                    point.put("measureClock", measureTime == null ? null
                            : String.format("%02d:%02d", measureTime.getHour(), measureTime.getMinute()));
                    point.put("shiftText", labelOf(NURSING_SHIFT_LABELS, intField(row, "shift")));
                    point.set("temperature", temperature == null ? NF.nullNode() : NF.numberNode(temperature));
                    point.set("pulse", intNode(pulse));
                    point.set("respiration", intNode(intField(row, "respiration")));
                    Integer systolic = intField(row, "systolicPressure");
                    Integer diastolic = intField(row, "diastolicPressure");
                    point.set("systolicPressure", intNode(systolic));
                    point.set("diastolicPressure", intNode(diastolic));
                    point.put("bloodPressureText", systolic == null || diastolic == null ? ""
                            : systolic + "/" + diastolic);
                    point.set("stoolCount", intNode(intField(row, "stoolCount")));
                    point.set("urineVolume", decimalNode(field(row, "urineVolume")));
                    point.put("nurseName", textField(row, "nurseName"));

                    if (temperature != null) {
                        minTemp = minTemp == null ? temperature : minTemp.min(temperature);
                        maxTemp = maxTemp == null ? temperature : maxTemp.max(temperature);
                    }
                    if (pulse != null) {
                        maxPulse = maxPulse == null ? pulse : Math.max(maxPulse, pulse);
                    }
                }
                data.set("minTemperature", decimalNode(minTemp));
                data.set("maxTemperature", decimalNode(maxTemp));
                data.set("maxPulse", intNode(maxPulse));
                return okObject(data);
            }
            case "/system/medical-item/laboratory/detail/list": {
                Long laboratoryItemId = longParam(query, "laboratoryItemId");
                if (laboratoryItemId == null) {
                    return null;
                }
                return ok(mapper.laboratoryItemDetails(laboratoryItemId));
            }
            case "/patient/inpatient/nutrition/screenListByAdmission": {
                Long admissionId = longParam(query, "admissionId");
                if (admissionId == null) {
                    return null;
                }
                return ok(mapper.nutritionScreenByAdmission(admissionId));
            }
            case "/patient/inpatient/diet/planListByAdmission": {
                Long admissionId = longParam(query, "admissionId");
                if (admissionId == null) {
                    return null;
                }
                return ok(mapper.dietPlanByAdmission(admissionId));
            }
            case "/patient/inpatient/diet/planListPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Long admissionId = longParam(query, "admissionId");
                Long deptId = longParam(query, "deptId");
                Long wardId = longParam(query, "wardId");
                Integer source = intParam(query, "source");
                Integer dietCategory = intParam(query, "dietCategory");
                Integer route = intParam(query, "route");
                String dietCode = textParam(query, "dietCode");
                Integer planStatus = intParam(query, "planStatus");
                Integer confirmStatus = intParam(query, "confirmStatus");
                String keyword = textParam(query, "keyword");
                long total = mapper.dietPlanCount(admissionId, deptId, wardId, source, dietCategory,
                        route, dietCode, planStatus, confirmStatus, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.dietPlanPage(admissionId, deptId, wardId, source,
                            dietCategory, route, dietCode, planStatus, confirmStatus, keyword,
                            (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        node.put("sourceText", labelOf(DIET_PLAN_SOURCE_LABELS, intField(row, "source")));
                        node.put("dietCategoryText",
                                labelOf(DIET_CATEGORY_LABELS, intField(row, "dietCategory")));
                        node.put("routeText", labelOf(DIET_ROUTE_LABELS, intField(row, "route")));
                        node.put("planStatusText", labelOf(DIET_PLAN_STATUS_LABELS, intField(row, "planStatus")));
                        node.put("confirmStatusText",
                                labelOf(DIET_CONFIRM_STATUS_LABELS, intField(row, "confirmStatus")));
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/patient/inpatient/diet/mealListPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                java.time.LocalDate mealDate = asLocalDate(textParam(query, "mealDate"));
                Integer deliverStatus = intParam(query, "deliverStatus");
                Long deptId = longParam(query, "deptId");
                Long wardId = longParam(query, "wardId");
                String dietCode = textParam(query, "dietCode");
                String keyword = textParam(query, "keyword");
                long total = mapper.mealOrderCount(mealDate, deliverStatus, deptId, wardId, dietCode, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.mealOrderPage(mealDate, deliverStatus, deptId,
                            wardId, dietCode, keyword, (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        node.put("mealTypeText", labelOf(MEAL_TYPE_LABELS, intField(row, "mealType")));
                        node.put("deliverStatusText",
                                labelOf(MEAL_DELIVER_STATUS_LABELS, intField(row, "deliverStatus")));
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/patient/inpatient/nutrition/consultListPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.min(500, Math.max(1, intOr(intParam(query, "pageSize"), 10)));
                Long admissionId = longParam(query, "admissionId");
                Long patientId = longParam(query, "patientId");
                Long fromDeptId = longParam(query, "fromDeptId");
                Long toDeptId = longParam(query, "toDeptId");
                Integer consultStatus = intParam(query, "consultStatus");
                Integer consultType = intParam(query, "consultType");
                Integer consultCategory = intParam(query, "consultCategory");
                Integer isUrgent = intParam(query, "isUrgent");
                Integer unfinishedOnly = intParam(query, "unfinishedOnly");
                String keyword = textParam(query, "keyword");
                long total = mapper.consultationCount(admissionId, patientId, fromDeptId, toDeptId,
                        consultStatus, consultType, consultCategory, isUrgent, unfinishedOnly, keyword);
                List<ObjectNode> nodes = new ArrayList<>();
                if (total > 0) {
                    for (Map<String, Object> row : mapper.consultationPage(admissionId, patientId, fromDeptId,
                            toDeptId, consultStatus, consultType, consultCategory, isUrgent, unfinishedOnly,
                            keyword, (pageNum - 1) * pageSize, pageSize)) {
                        ObjectNode node = rowNode(row);
                        Integer status = intField(row, "consultStatus");
                        node.put("consultStatusText", labelOf(CONSULT_STATUS_LABELS, status));
                        node.put("consultTypeText", labelOf(CONSULT_TYPE_LABELS, intField(row, "consultType")));
                        // 口径同 HygieneConsultationService：类别 null 按普通科间会诊显示，脏值给空串
                        Integer category = intField(row, "consultCategory");
                        node.put("consultCategoryText", category == null ? CONSULT_CATEGORY_LABELS[1]
                                : labelOf(CONSULT_CATEGORY_LABELS, category));
                        node.put("isUrgentText", labelOf(YES_NO_LABELS, intField(row, "isUrgent")));
                        nodes.add(node);
                    }
                }
                return okPageNodes(nodes, pageNum, pageSize, total,
                        (int) ((total + pageSize - 1) / pageSize));
            }
            case "/survey/template/getDetailById": {
                Long templateId = longParam(query, "id");
                Map<String, Object> template = templateId == null ? null : mapper.surveyTemplateById(templateId);
                if (template == null) {
                    // 模板不存在：接口按业务口径报「问卷模板不存在」，别静默给空卷
                    return null;
                }
                ObjectNode data = rowNode(template);
                ArrayNode items = data.putArray("items");
                for (Map<String, Object> item : mapper.surveyItemsByTemplate(templateId)) {
                    items.add(rowNode(item));
                }
                return okObject(data);
            }
            case "/emergency/handoverPendingList": {
                Long requestDeptId = longParam(query, "deptId");
                Long scopeDeptId = requestDeptId != null ? requestDeptId : claimLong(token, "deptId");
                if (scopeDeptId == null) {
                    // 没给科室、令牌里也没挂科室：交回接口按「请在交班时选择科室」报错
                    return null;
                }
                boolean deptWide = "true".equals(param(query, "deptWide"));
                Long fromEmpId = deptWide ? null : claimLong(token, "employeeId");
                List<ObjectNode> rows = new ArrayList<>();
                for (Map<String, Object> row : mapper.emergencyHandoverPending(scopeDeptId, fromEmpId)) {
                    rows.add(emergencyPendingNode(row));
                }
                ArrayNode array = json.createArrayNode();
                for (ObjectNode node : rows) {
                    array.add(node);
                }
                ObjectNode body = json.createObjectNode();
                body.put("code", 200);
                body.put("message", "success");
                body.set("data", array);
                return new CallResult(200, "library", body, 0L);
            }
            case "/emergency/handoverSubmitContext": {
                Long requestDeptId = longParam(query, "deptId");
                Long scopeDeptId = requestDeptId != null ? requestDeptId : claimLong(token, "deptId");
                if (scopeDeptId == null) {
                    return null;
                }
                Long fromEmpId = claimLong(token, "employeeId");
                // 班次/排班口径未复刻：这里只按「当前在岗医生」给接班人候选（班内过户口径），
                // 交班类型不改库也不改状态，仿真只取 takerCandidates
                ObjectNode data = NF.objectNode();
                data.set("deptId", idTextNode(scopeDeptId));
                Map<String, Object> dept = mapper.departmentBrief(scopeDeptId);
                String deptName = dept == null ? null : textField(dept, "deptName");
                data.put("deptName", deptName);
                data.put("handoverType", 1);
                data.put("handoverTypeText", "班内过户");
                data.put("deptWide", false);
                data.set("shiftId", NF.nullNode());
                data.putNull("shiftName");
                data.set("scheduleDate", NF.nullNode());
                data.set("shiftBegin", NF.nullNode());
                data.set("shiftEnd", NF.nullNode());
                data.set("windowBegin", NF.nullNode());
                data.set("windowEnd", NF.nullNode());
                ArrayNode candidates = data.putArray("takerCandidates");
                for (Map<String, Object> emp : mapper.activeEmployeesByStaffType(scopeDeptId, STAFF_TYPE_DOCTOR)) {
                    Long id = longField(emp, "id");
                    if (id == null || id.equals(fromEmpId)) {
                        continue;
                    }
                    ObjectNode candidate = candidates.addObject();
                    candidate.set("empId", idTextNode(id));
                    candidate.put("empName", textField(emp, "empName"));
                    candidate.put("deptName", deptName);
                    candidate.put("sourceText", "当前在岗");
                }
                return okObject(data);
            }
            case "/patient/inpatient/anesthesia/visitGetByApply": {
                Long visitApplyId = longParam(query, "applyId");
                Map<String, Object> row = visitApplyId == null ? null
                        : mapper.anesthesiaVisitByApply(visitApplyId);
                if (row == null) {
                    // 这台手术没访视单：接口本身回 data:null（不是报错），真前端靠 null 判断「还没访视」
                    return okNullable(null);
                }
                ObjectNode vo = rowNode(row);
                Integer asaGrade = intField(row, "asaGrade");
                Integer visitStatus = intField(row, "visitStatus");
                Integer conclusion = intField(row, "conclusion");
                boolean draft = !Integer.valueOf(1).equals(visitStatus);
                vo.put("asaText", labelOf(ASA_GRADE_LABELS, asaGrade));
                vo.put("asaFullText", labelOf(ASA_GRADE_LABELS, asaGrade)
                        + (Integer.valueOf(1).equals(intField(row, "asaEmergency")) ? " E（急诊）" : ""));
                vo.put("mallampatiText", labelOf(MALLAMPATI_LABELS, intField(row, "mallampati")));
                vo.put("neckMobilityText", labelOf(NECK_MOBILITY_LABELS, intField(row, "neckMobility")));
                vo.put("npoText", labelOf(NPO_LABELS, intField(row, "npoStatus")));
                vo.put("conclusionText", labelOf(VISIT_CONCLUSION_LABELS, conclusion));
                vo.put("visitStatusText", labelOf(VISIT_STATUS_LABELS, visitStatus));
                Integer difficultAirway = intField(row, "difficultAirway");
                vo.put("difficultAirwayText", Integer.valueOf(1).equals(difficultAirway) ? "是"
                        : Integer.valueOf(0).equals(difficultAirway) ? "否" : "");
                vo.put("anesthesiaTypeText", labelOf(ANESTHESIA_METHOD_LABELS, intField(row, "anesthesiaType")));
                vo.put("emergencyText", labelOf(YES_NO_LABELS, intField(row, "isEmergency")));
                vo.put("operationStatusText", labelOf(OPERATION_APPLY_STATUS, intField(row, "operationStatus")));
                vo.set("bmi", bmiNode(field(row, "heightCm"), field(row, "weightKg")));
                vo.put("canEdit", draft);
                vo.put("canFinish", true);
                vo.put("canOpenRecord", Integer.valueOf(1).equals(visitStatus)
                        && Integer.valueOf(1).equals(conclusion));
                String warn = null;
                if (Integer.valueOf(1).equals(difficultAirway) && textField(row, "backupPlan") == null) {
                    warn = "已标记预计困难气道，但未填写备选方案";
                } else if (draft) {
                    warn = "草稿状态：尚未给出访视结论，不能作为开立麻醉记录的依据";
                } else if (!Integer.valueOf(1).equals(conclusion)) {
                    warn = "访视结论为「" + labelOf(VISIT_CONCLUSION_LABELS, conclusion) + "」，不可据此开立麻醉记录";
                } else if (Integer.valueOf(2).equals(intField(row, "npoStatus"))) {
                    warn = "急诊饱胃：返流误吸高危，诱导方式需另行评估";
                }
                vo.put("warningText", warn);
                return okObject(vo);
            }
            case "/patient/inpatient/anesthesia/recordGetByApply": {
                Long applyId = longParam(query, "applyId");
                Map<String, Object> row = applyId == null ? null : mapper.anesthesiaRecordByApply(applyId);
                if (row == null) {
                    return okNullable(null);
                }
                ObjectNode vo = rowNode(row);
                Integer recordStatus = intField(row, "recordStatus");
                boolean draft = Integer.valueOf(0).equals(recordStatus);
                boolean submitted = Integer.valueOf(1).equals(recordStatus);
                boolean audited = Integer.valueOf(2).equals(recordStatus);
                vo.put("recordStatusText", labelOf(ANESTHESIA_RECORD_STATUS_LABELS, recordStatus));
                vo.put("anesthesiaTypeText", labelOf(ANESTHESIA_METHOD_LABELS, intField(row, "anesthesiaType")));
                vo.put("applyAnesthesiaTypeText", labelOf(ANESTHESIA_METHOD_LABELS,
                        intField(row, "applyAnesthesiaType")));
                vo.put("asaText", labelOf(ASA_GRADE_LABELS, intField(row, "asaGrade")));
                vo.put("airwayDeviceText", labelOf(AIRWAY_DEVICE_LABELS, intField(row, "airwayDevice")));
                vo.put("ventilationText", labelOf(VENTILATION_LABELS, intField(row, "ventilationMode")));
                vo.put("effectText", labelOf(ANESTHESIA_EFFECT_LABELS, intField(row, "anesthesiaEffect")));
                vo.put("dispositionText", labelOf(POSTOP_DISPOSITION_LABELS, intField(row, "postopDisposition")));
                vo.put("chargeStatusText", labelOf(ANESTHESIA_CHARGE_STATUS, intField(row, "chargeStatus")));
                vo.put("visitConclusionText", labelOf(VISIT_CONCLUSION_LABELS, intField(row, "visitConclusion")));
                vo.put("emergencyText", labelOf(YES_NO_LABELS, intField(row, "isEmergency")));
                vo.put("operationStatusText", labelOf(OPERATION_APPLY_STATUS, intField(row, "operationStatus")));

                Long anesthesiaMinutes = elapsedMinutes(field(row, "anesthesiaStartTime"),
                        field(row, "anesthesiaEndTime"));
                vo.put("anesthesiaMinutes", anesthesiaMinutes);
                vo.put("anesthesiaDurationText", durationText(anesthesiaMinutes));
                Long operationMinutes = elapsedMinutes(field(row, "operationStartTime"),
                        field(row, "operationEndTime"));
                vo.put("operationMinutes", operationMinutes);
                vo.put("operationDurationText", durationText(operationMinutes));
                vo.set("billHours", billHours(anesthesiaMinutes != null ? anesthesiaMinutes : operationMinutes));

                vo.put("canEditVitals", draft);
                vo.put("canSubmit", draft);
                vo.put("canAudit", submitted);
                vo.put("canOpenPacu", submitted || audited);
                vo.put("canCharge", !draft);
                Long visitId = longField(row, "visitId");
                vo.put("visitPending", visitId == null);
                String warn = null;
                if (visitId == null) {
                    warn = "未登记术前访视";
                } else if (Integer.valueOf(2).equals(intField(row, "chargeStatus"))) {
                    warn = "计费异常：" + textField(row, "chargeFailReason");
                } else if (anesthesiaMinutes == null) {
                    warn = "缺麻醉起止时间";
                }
                vo.put("warningText", warn);

                Long recordId = longField(row, "id");
                List<Map<String, Object>> vitalRows = recordId == null ? List.of()
                        : mapper.anesthesiaVitals(recordId);
                List<ObjectNode> vitals = new ArrayList<>();
                for (Map<String, Object> vital : vitalRows) {
                    vitals.add(rowNode(vital));
                }
                List<Map<String, Object>> medRows = recordId == null ? List.of() : mapper.anesthesiaMeds(recordId);
                List<ObjectNode> meds = new ArrayList<>();
                for (Map<String, Object> med : medRows) {
                    meds.add(rowNode(med));
                }
                vo.set("vitals", arrayOf(vitals));
                vo.set("meds", arrayOf(meds));
                vo.put("vitalCount", vitals.size());
                vo.put("medCount", meds.size());
                return okObject(vo);
            }
            case "/workflow/runtime/listMyTasks": {
                int pageNum = Math.max(intOr(intParam(query, "pageNum"), 1), 1);
                int pageSize = Math.min(Math.max(intOr(intParam(query, "pageSize"), 10), 1), 200);
                String keyword = textParam(query, "keyword");
                long total = mapper.flowTaskPendingCount(keyword);
                List<Map<String, Object>> rows = total == 0 ? List.of()
                        : mapper.flowTaskPendingPage(keyword, pageSize, (pageNum - 1) * pageSize);
                Long userId = claimLong(token, "userId");
                Long employeeId = claimLong(token, "employeeId");
                String currentRole = claimText(token, "currentRole");
                // 引擎禁止自审：自己发起的实例即使命中审批人表达式也不进待办（approve 会被拒）
                Long operator = employeeId != null ? employeeId : userId;
                Map<String, List<String>> nameCache = new LinkedHashMap<>();
                List<ObjectNode> mine = new ArrayList<>();
                for (Map<String, Object> row : rows) {
                    String expr = textField(row, "assigneeExpr");
                    if (!assigneeMatches(expr, userId, employeeId, currentRole)) {
                        continue;
                    }
                    Long startedBy = longField(row, "instanceStartedBy");
                    if (startedBy != null && operator != null && startedBy.equals(operator)) {
                        continue;
                    }
                    ObjectNode vo = NF.objectNode();
                    vo.set("taskId", idTextNode(longField(row, "id")));
                    vo.set("instanceId", idTextNode(longField(row, "instanceId")));
                    vo.put("flowCode", textField(row, "flowCode"));
                    vo.put("flowName", textField(row, "flowName"));
                    vo.put("businessId", textField(row, "businessId"));
                    vo.put("nodeCode", textField(row, "nodeCode"));
                    vo.put("nodeName", textField(row, "nodeName"));
                    vo.set("nodeType", intNode(intField(row, "nodeType")));
                    vo.put("taskStatus", textField(row, "taskStatus"));
                    vo.put("statusLabel", "PENDING".equals(textField(row, "taskStatus")) ? "待处理" : null);
                    vo.putNull("assigneeName");
                    ArrayNode handlerNames = vo.putArray("handlerNames");
                    for (String name : handlerNamesOf(expr, nameCache)) {
                        handlerNames.add(name);
                    }
                    vo.set("createTime", timeNode(field(row, "createTime")));
                    vo.set("handleTime", NF.nullNode());
                    vo.putNull("handleMessage");
                    vo.set("dueTime", timeNode(field(row, "dueTime")));
                    vo.set("remindTime", timeNode(field(row, "remindTime")));
                    mine.add(vo);
                }
                return okPageNodes(mine, pageNum, pageSize, mine.size(),
                        total <= 0 ? 0 : (int) ((total + pageSize - 1) / pageSize));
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

    private BigDecimal orZero(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private long orZeroLong(Long v) {
        return v == null ? 0L : v;
    }

    /** 金额参数：空/非数字按缺省（同 ArrearsPolicySettings#decimal 的兜底）。 */
    private BigDecimal arrearsDecimal(String value, String defaultValue) {
        String v = trimToNull(value);
        if (v == null) {
            return new BigDecimal(defaultValue);
        }
        try {
            return new BigDecimal(v);
        } catch (NumberFormatException e) {
            return new BigDecimal(defaultValue);
        }
    }

    private String trimToNull(String v) {
        if (v == null) {
            return null;
        }
        String s = v.trim();
        return s.isEmpty() ? null : s;
    }

    /**
     * 路径日派生（同 PathwayServiceImpl#deriveCurrentDay）：在径按今天封顶，终态按 finish_date 定格，下限 1。
     */
    private Integer pathwayCurrentDay(Integer status, LocalDate enrollDate, LocalDate finishDate, Integer totalDays) {
        if (enrollDate == null || totalDays == null || totalDays <= 0) {
            return null;
        }
        LocalDate end = Integer.valueOf(1).equals(status) || finishDate == null ? LocalDate.now() : finishDate;
        long day = ChronoUnit.DAYS.between(enrollDate, end) + 1;
        if (day < 1) {
            day = 1;
        }
        return (int) Math.min(day, totalDays);
    }

    /** 入径是否及时（同 PathwayServiceImpl#isTimely：入院到入径登记 ≤ 1440 分钟）。 */
    private boolean pathwayTimely(LocalDateTime admitTime, LocalDateTime enrollTime) {
        if (admitTime == null || enrollTime == null) {
            return false;
        }
        long minutes = Duration.between(admitTime, enrollTime).toMinutes();
        return minutes >= 0 && minutes <= 1440L;
    }

    private LocalDate asLocalDate(Object v) {
        if (v instanceof LocalDate d) {
            return d;
        }
        if (v instanceof java.sql.Date sd) {
            return sd.toLocalDate();
        }
        if (v instanceof LocalDateTime t) {
            return t.toLocalDate();
        }
        if (v instanceof Timestamp ts) {
            return ts.toLocalDateTime().toLocalDate();
        }
        String s = v == null ? "" : String.valueOf(v).trim();
        if (s.length() >= 10) {
            try {
                return LocalDate.parse(s.substring(0, 10));
            } catch (Exception ignored) {
                return null;
            }
        }
        return null;
    }

    /** 性别文案（同 SysGenderEnum：1 男 / 2 女 / 9 未知，脏值也归未知）。 */
    private String genderText(Integer code) {
        if (code == null) {
            return "未知";
        }
        return code == 1 ? "男" : code == 2 ? "女" : "未知";
    }

    /** 时限是否已过（null 视为未过）。 */
    private boolean deadlinePassed(Object v) {
        LocalDateTime t = asLocalDateTime(v);
        return t != null && t.isBefore(LocalDateTime.now());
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

    /** 机器人站点类型文案（同 cslk 的 RobotStationTypeEnum：1 护士站 … 9 中转驿站）。 */
    private String stationTypeLabel(Object code) {        if (!(code instanceof Number n)) {
            return "";
        }
        for (String[] item : ROBOT_STATION_TYPES) {
            if (Integer.parseInt(item[0]) == n.intValue()) {
                return item[1];
            }
        }
        return "";
    }

    /** 设备借用单码值文案（同 cslk 的 DeviceRental*Enum，码值从 1 连续）。 */
    private String deviceRentalUrgency(Integer code) {
        return codeLabel(code, DEVICE_RENTAL_URGENCY);
    }

    private String deviceRentalOrderStatus(Integer code) {
        return codeLabel(code, DEVICE_RENTAL_ORDER_STATUS);
    }

    private String deviceRentalItemStatus(Integer code) {
        return codeLabel(code, DEVICE_RENTAL_ITEM_STATUS);
    }

    /** 从 1 起连续的码值表取文案；空/越界给空串（与枚举 getLabel 同口径）。 */
    private String codeLabel(Integer code, String[] labels) {
        return code == null || code < 1 || code > labels.length ? "" : labels[code - 1];
    }

    /** 从 0 起连续的码值表取文案。 */
    private String codeLabel0(Integer code, String[] labels) {
        return code == null || code < 0 || code >= labels.length ? "" : labels[code];
    }

    /** 字典某类型的码值→文案（一次查全，别逐行调）。 */
    private Map<String, String> dictLabels(String typeCode) {
        Map<String, String> labels = new HashMap<>();
        for (Map<String, Object> dict : mapper.dictData(typeCode)) {
            Object value = field(dict, "dictValue");
            if (value != null) {
                labels.put(String.valueOf(value), text(field(dict, "dictLabel")));
            }
        }
        return labels;
    }

    private String dictOf(Map<String, String> labels, Object code) {
        return code == null ? "" : labels.getOrDefault(String.valueOf(code), "");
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

    /** 手工拼 VO 的分页响应（records 已经是接口形状，不再经过列名转换）。 */
    private CallResult okPageNodes(List<ObjectNode> rows, int pageNum, int pageSize, long total, int pages) {
        ObjectNode body = json.createObjectNode();
        body.put("code", 200);
        body.put("message", "success");
        ObjectNode data = body.putObject("data");
        ArrayNode records = body.arrayNode();
        for (ObjectNode row : rows) {
            records.add(row);
        }
        data.set("records", (com.fasterxml.jackson.databind.JsonNode) records);
        data.put("total", total);
        data.put("pages", pages);
        data.put("current", pageNum);
        data.put("size", pageSize);
        return new CallResult(200, "library", body, 0L);
    }

    /** 审批人表达式匹配（同 FlowAssigneeMatcher：@@ 分隔，user:<账号ID|员工ID> 或 role:<角色编码>）。 */
    private boolean assigneeMatches(String assigneeExpr, Long userId, Long employeeId, String currentRole) {
        if (assigneeExpr == null || assigneeExpr.isBlank()) {
            return false;
        }
        String userIdText = userId == null ? "" : userId.toString();
        String employeeIdText = employeeId == null ? "" : employeeId.toString();
        String roleText = currentRole == null ? "" : currentRole;
        for (String entry : assigneeExpr.split("@@")) {
            String item = entry.trim();
            if (item.startsWith("user:") && (item.substring(5).equals(userIdText)
                    || item.substring(5).equals(employeeIdText))) {
                return true;
            }
            if (item.startsWith("role:") && item.substring(5).equals(roleText)) {
                return true;
            }
        }
        return false;
    }

    /** 表达式对应的在职员工姓名（同 FlowRuntimeServiceImpl#receiversOf，按表达式缓存）。 */
    private List<String> handlerNamesOf(String assigneeExpr, Map<String, List<String>> cache) {
        if (assigneeExpr == null || assigneeExpr.isBlank()) {
            return List.of();
        }
        List<String> cached = cache.get(assigneeExpr);
        if (cached != null) {
            return cached;
        }
        Map<String, String> names = new LinkedHashMap<>();
        for (String entry : assigneeExpr.split("@@")) {
            String item = entry.trim();
            if (item.startsWith("role:")) {
                for (Map<String, Object> emp : mapper.activeEmployeesByRoleCode(item.substring(5).trim())) {
                    Long id = longField(emp, "id");
                    String name = textField(emp, "empName");
                    if (id != null && name != null) {
                        names.putIfAbsent(String.valueOf(id), name);
                    }
                }
            } else if (item.startsWith("user:")) {
                Long employeeId = null;
                try {
                    employeeId = Long.valueOf(item.substring(5).trim());
                } catch (NumberFormatException e) {
                    log.warn("待办候选人 user: 段不是数字，跳过：{}", item);
                }
                Map<String, Object> emp = employeeId == null ? null : mapper.employeeBriefById(employeeId);
                String name = emp == null ? null : textField(emp, "empName");
                if (name != null) {
                    names.putIfAbsent(String.valueOf(employeeId), name);
                }
            }
        }
        List<String> result = List.copyOf(names.values());
        cache.put(assigneeExpr, result);
        return result;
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

    /** 已是 JSON 形状的 data（数组/对象）直接包一层成功响应。 */
    private CallResult okNode(JsonNode data) {
        ObjectNode body = json.createObjectNode();
        body.put("code", 200);
        body.put("message", "success");
        body.set("data", data);
        return new CallResult(200, "library", body, 0L);
    }

    /** 手机号打码（与 HIS SensitiveMaskUtil 同形：前 3 + **** + 后 4）。 */
    private String maskPhone(String phone) {
        if (phone == null || phone.length() < 7) {
            return phone;
        }
        return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 4);
    }

    /** 布尔查询参数：只认 "true"/"1"，其余（含缺省）当 null —— false 要能被 <if> 判成「不筛」，不能变成 false 传下去。 */
    private Boolean boolParam(String query, String name) {
        String v = textParam(query, name);
        if (v == null || v.isBlank()) {
            return null;
        }
        return "true".equalsIgnoreCase(v) || "1".equals(v);
    }

    /** 身份证打码：保前 6 后 4，中间一律 8 个星（18 位正好全长，15 位老号会短一位，不再细分）。 */
    private String maskIdCard(String idCard) {
        if (idCard == null || idCard.length() < 11) {
            return idCard;
        }
        return idCard.substring(0, 6) + "********" + idCard.substring(idCard.length() - 4);
    }

    /** 联系人姓名打码：保姓，名整体替换为 *（两字名「张*」、三字名「张**」）。 */
    private String maskName(String name) {
        if (name == null || name.isBlank()) {
            return name;
        }
        return name.charAt(0) + "*".repeat(Math.max(name.length() - 1, 1));
    }

    /** 地址打码：保前 6 字，其后以 **** 收尾（「示例省示例市示例区示例大道1号」→「示例省示例市****」）。 */
    private String maskAddress(String address) {
        if (address == null || address.length() <= 6) {
            return address;
        }
        return address.substring(0, 6) + "****";
    }

    private ArrayNode rowsArray(List<Map<String, Object>> rows) {        ArrayNode data = json.createArrayNode();
        for (Map<String, Object> row : rows) {
            data.add(rowNode(row));
        }
        return data;
    }

    /** 科室子树（含自身）；查不出子树时给 [-1]，宁可 0 条也别退化成全院。 */
    private List<Long> subtreeDeptIds(Long deptId) {
        if (deptId == null) {
            return null;
        }
        List<Long> ids = mapper.descendantDeptIds(deptId);
        return ids == null || ids.isEmpty() ? List.of(-1L) : ids;
    }

    /**
     * 手术计划时间入参：{@code yyyy-MM-dd} → 当天 00:00:00（下界）/ 次日 00:00:00（上界，不含）；
     * 带时分秒则原样。口径同 OperationApplyServiceImpl#parse。
     */
    private LocalDateTime plannedBound(String query, String name, boolean upper) {
        String v = textParam(query, name);
        if (v == null) {
            return null;
        }
        String s = v.trim().replace('T', ' ');
        if (s.length() == 10) {
            LocalDate day = LocalDate.parse(s, DATE_FMT);
            return (upper ? day.plusDays(1) : day).atStartOfDay();
        }
        return LocalDateTime.parse(s, DATETIME_FMT);
    }

    /**
     * 手术申请行补展示字段与可点动作，口径同 OperationApplyServiceImpl#decorate。
     *
     * <p>两级审批（canDeptApprove / canMedicalApprove）留在 HIS 接口侧判：那要「当前账号能签哪一级 + 科室范围」，
     * 库直读不重建 RBAC，这里一律不放行，仿真后台也不按这两个字段渲染按钮。</p>
     */
    private void decorateOperationApply(Map<String, Object> row) {
        int status = (int) number(field(row, "operationStatus"), 0);
        int approval = (int) number(field(row, "approvalStatus"), 0);
        int stage = (int) number(field(row, "scheduleStage"), 0);

        row.put("operationStatusText", codeLabel0(OPERATION_APPLY_STATUS, status));
        row.put("operationLevelText", dictOf(dictLabels(DICT_OPERATION_LEVEL), field(row, "operationLevel")));
        row.put("incisionLevelText", dictOf(dictLabels(DICT_INCISION_LEVEL), field(row, "incisionLevel")));
        row.put("anesthesiaTypeText", codeLabel1(ANESTHESIA_METHOD_LABELS,
                (int) number(field(row, "anesthesiaType"), 0)));
        row.put("isEmergencyText", YesOrNoEnumLike(field(row, "isEmergency")));
        Object isMain = field(row, "isMain");
        row.put("isMainText", isMain == null ? "" : ((int) number(isMain, 0) == 1 ? "主要手术" : "次要手术"));
        row.put("genderText", SysGenderEnumLike(field(row, "gender")));
        row.put("admitStatusText", codeLabel0(ADMIT_STATUS_LABELS, (int) number(field(row, "admitStatus"), 0)));
        row.put("approvalStatusText", codeLabel0(OPERATION_APPROVAL_LABELS, approval));
        row.put("scheduleStageText", codeLabel0(OPERATION_STAGE_LABELS, stage));

        boolean pending = status == 0;
        boolean scheduled = status == 1;
        boolean checked = status == 2;
        boolean finished = status == 3;
        boolean cancelled = status == 4;
        boolean emergencyOp = (int) number(field(row, "isEmergency"), 0) == 1;

        row.put("canEdit", pending);
        row.put("canSchedule", pending || scheduled);
        // 未定版的占位单不能术前核对（占位会被超时释放），急救台放行
        row.put("canPreopCheck", scheduled && (stage == 2 || emergencyOp));
        row.put("canFinish", checked);
        row.put("canStart", checked && field(row, "operationStartTime") == null);
        row.put("canCancel", pending || scheduled);
        row.put("canConfirm", stage == 1 && scheduled);
        row.put("canDeptApprove", false);
        row.put("canMedicalApprove", false);
        if (approval == 3) {
            // 驳回的单不许再占台
            row.put("canSchedule", false);
        }

        Object expire = field(row, "occupyExpireTime");
        if (expire instanceof LocalDateTime t) {
            row.put("occupyRemainMinutes", Duration.between(LocalDateTime.now(), t).toMinutes());
        }
        Object start = field(row, "plannedStartTime");
        Object end = field(row, "plannedEndTime");
        if (start instanceof LocalDateTime s && end instanceof LocalDateTime e) {
            row.put("plannedTimeText", s.format(DATETIME_FMT) + " ~ " + e.format(DateTimeFormatter.ofPattern("HH:mm")));
        }
    }

    /** 码值 0 起（数组下标即码值）。 */
    private String codeLabel0(String[] labels, int code) {
        return code >= 0 && code < labels.length ? labels[code] : "";
    }

    /** 码值 1 起（首元素留空占位）。 */
    private String codeLabel1(String[] labels, int code) {
        return code > 0 && code < labels.length ? labels[code] : "";
    }

    /** YesOrNoEnum（1-是 0-否）。 */
    private String YesOrNoEnumLike(Object code) {
        if (code == null) {
            return "";
        }
        int v = (int) number(code, 0);
        return v == 1 ? "是" : v == 0 ? "否" : "";
    }

    /** SysGenderEnum（1-男 2-女 9-未知）。 */
    private String SysGenderEnumLike(Object code) {
        if (code == null) {
            return "";
        }
        return switch ((int) number(code, 0)) {
            case 1 -> "男";
            case 2 -> "女";
            default -> "未知";
        };
    }

    /** ObjectNode 列表 → 数组（这些出参是手工拼的对象，不是库行原样）。 */    private ArrayNode arrayOf(List<ObjectNode> nodes) {
        ArrayNode arr = json.createArrayNode();
        for (ObjectNode node : nodes) {
            arr.add(node);
        }
        return arr;
    }

    private double number(Object v, double fallback) {
        return v instanceof Number n ? n.doubleValue() : fallback;
    }

    /** 座位图（含占用它的输液单摘要，同 InfusionRoomServiceImpl#seats）。 */
    private List<ObjectNode> infusionSeats() {
        List<Map<String, Object>> seats = mapper.infusionSeats();
        if (seats.isEmpty()) {
            return List.of();
        }
        List<Long> seatIds = new ArrayList<>();
        for (Map<String, Object> seat : seats) {
            Object id = field(seat, "id");
            if (id instanceof Number n) {
                seatIds.add(n.longValue());
            }
        }
        Map<Long, Map<String, Object>> occupying = new HashMap<>();
        if (!seatIds.isEmpty()) {
            for (Map<String, Object> inf : mapper.occupyingInfusions(seatIds)) {
                Object seatId = field(inf, "seatId");
                if (seatId instanceof Number n) {
                    occupying.putIfAbsent(n.longValue(), inf);
                }
            }
        }
        List<ObjectNode> result = new ArrayList<>();
        for (Map<String, Object> seat : seats) {
            ObjectNode vo = rowNode(seat);
            Object id = field(seat, "id");
            Map<String, Object> inf = id instanceof Number n ? occupying.get(n.longValue()) : null;
            if (inf != null) {
                vo.set("infusionId", idTextNode(field(inf, "id")));
                vo.set("patientName", textNode(field(inf, "patientName")));
                vo.put("infusionStatus", (int) number(field(inf, "status"), 0));
            }
            result.add(vo);
        }
        return result;
    }

    /**
     * 待接单瓶：已缴费静滴处方按「处方+组合组」聚合，剔除昨天起已签到的。
     * 口径同 IvInfusionFacadeServiceImpl#listPendingBottles + InfusionRoomServiceImpl#pendingList。
     */
    private List<ObjectNode> pendingBottles(String keyword) {
        List<Map<String, Object>> heads = mapper.pendingPrescriptions(keyword, 300);
        if (heads.isEmpty()) {
            return List.of();
        }
        Map<Long, Map<String, Object>> headMap = new LinkedHashMap<>();
        for (Map<String, Object> head : heads) {
            Object id = field(head, "id");
            if (id instanceof Number n) {
                headMap.put(n.longValue(), head);
            }
        }
        if (headMap.isEmpty()) {
            return List.of();
        }

        Set<String> signed = new HashSet<>();
        for (Map<String, Object> row : mapper.signedBottles(LocalDate.now().minusDays(1).atStartOfDay())) {
            Object pid = field(row, "prescriptionId");
            if (pid instanceof Number n) {
                signed.add(n.longValue() + "#" + (int) number(field(row, "comboGroup"), 0));
            }
        }

        Map<String, List<Map<String, Object>>> grouped = new LinkedHashMap<>();
        for (Map<String, Object> detail : mapper.pendingPrescriptionDetails(new ArrayList<>(headMap.keySet()))) {
            Object pid = field(detail, "prescriptionId");
            if (!(pid instanceof Number n) || !headMap.containsKey(n.longValue())) {
                continue;
            }
            Object route = field(detail, "route");
            if (route == null || !isIntravenous(String.valueOf(route))) {
                continue;
            }
            int group = (int) number(field(detail, "comboGroup"), 0);
            grouped.computeIfAbsent(n.longValue() + "#" + group, k -> new ArrayList<>()).add(detail);
        }

        List<ObjectNode> bottles = new ArrayList<>();
        for (Map.Entry<String, List<Map<String, Object>>> entry : grouped.entrySet()) {
            if (signed.contains(entry.getKey())) {
                continue;
            }
            List<Map<String, Object>> rows = entry.getValue();
            Map<String, Object> first = rows.get(0);
            Object pid = field(first, "prescriptionId");
            Map<String, Object> head = pid instanceof Number n ? headMap.get(n.longValue()) : null;
            if (head == null) {
                continue;
            }

            ObjectNode bottle = json.createObjectNode();
            bottle.set("prescriptionId", idTextNode(field(head, "id")));
            bottle.set("prescriptionNo", textNode(field(head, "prescriptionNo")));
            bottle.put("comboGroup", (int) number(field(first, "comboGroup"), 0));
            bottle.set("patientId", idTextNode(field(head, "patientId")));
            bottle.set("patientNo", textNode(field(head, "patientNo")));
            bottle.set("patientName", textNode(field(head, "patientName")));
            bottle.set("gender", intNode(field(head, "gender")));
            bottle.set("age", intNode(field(head, "age")));
            bottle.set("registId", idTextNode(field(head, "registId")));
            bottle.set("deptName", textNode(field(head, "deptName")));
            bottle.set("doctorName", textNode(field(head, "doctorName")));
            bottle.set("payTime", timeNode(field(head, "payTime")));

            ArrayNode drugs = json.createArrayNode();
            List<String> names = new ArrayList<>();
            boolean needSkinTest = false;
            for (Map<String, Object> row : rows) {
                ObjectNode drug = json.createObjectNode();
                drug.set("drugName", textNode(field(row, "drugName")));
                drug.set("specification", textNode(field(row, "specification")));
                drug.set("singleDosage", textNode(field(row, "singleDosage")));
                drug.set("quantity", decimalNode(field(row, "quantity")));
                drug.set("unit", textNode(field(row, "unit")));
                drug.set("frequency", textNode(field(row, "frequency")));
                drug.set("route", textNode(field(row, "route")));
                drugs.add(drug);
                Object drugName = field(row, "drugName");
                names.add(drugName == null ? "" : String.valueOf(drugName));
                if ((int) number(field(row, "isSkinTest"), 0) == 1) {
                    needSkinTest = true;
                }
            }
            bottle.set("drugs", drugs);
            bottle.put("drugSummary", String.join(" + ", names));
            bottle.put("needSkinTest", needSkinTest ? 1 : 0);
            bottles.add(bottle);
            if (bottles.size() >= 100) {
                // 与 HIS 的 MAX_LIMIT（100 瓶）一致
                break;
            }
        }
        return bottles;
    }

    /** 静脉类给药途径（与住院静配同一口径）。 */
    private boolean isIntravenous(String route) {
        for (String keyword : IV_ROUTE_KEYWORDS) {
            if (route.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    private JsonNode idTextNode(Object v) {
        return v == null ? NF.nullNode() : NF.textNode(String.valueOf(v));
    }

    private JsonNode textNode(Object v) {
        if (v == null) {
            return NF.nullNode();
        }
        String s = String.valueOf(v);
        return s.isEmpty() ? NF.nullNode() : NF.textNode(s);
    }

    private JsonNode timeNode(Object v) {
        if (v == null) {
            return NF.nullNode();
        }
        if (v instanceof LocalDateTime t) {
            return NF.textNode(t.format(DATETIME_FMT));
        }
        if (v instanceof Timestamp ts) {
            return NF.textNode(ts.toLocalDateTime().format(DATETIME_FMT));
        }
        return NF.textNode(String.valueOf(v));
    }

    private JsonNode decimalNode(Object v) {
        return v == null ? NF.nullNode() : NF.numberNode(decimal(v));
    }

    /** 整数字段：库里没值就留 null，别补 0（0-女 之类的码值会被补成有效含义）。 */
    private JsonNode intNode(Object v) {
        return v instanceof Number n ? NF.numberNode(n.intValue()) : NF.nullNode();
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

    /**
     * 待交班清单行（同 EmergencyServiceImpl#toPendingVO 的候诊/留观时长与超时档位算法）。
     *
     * <p>超时只对「还在候诊」的人有意义：已接诊的不该继续挂红标。
     */
    /**
     * 门诊排班一行 → ScheduleDetailVO。
     *
     * <p>{@code clinicRow=true} 是号源行（号源/费用/诊室/时段齐全）；{@code false} 是独立出勤行
     * （HIS 只填科室、医生、日期、出勤/发布状态，不填号源与费用）——两种行形状不同，不能互相补空。
     */
    private ObjectNode scheduleRowNode(Map<String, Object> row, boolean clinicRow) {
        ObjectNode vo = json.createObjectNode();
        if (clinicRow) {
            vo.set("id", idTextNode(longField(row, "id")));
            vo.set("staffScheduleId", idTextNode(longField(row, "staffScheduleId")));
            vo.put("scheduleDate", textField(row, "scheduleDate"));
            vo.set("weekDay", intNode(intField(row, "weekDay")));
            vo.put("roomId", textField(row, "roomId"));
            vo.put("roomName", textField(row, "roomName"));
            vo.put("startTime", textField(row, "startTime"));
            vo.put("endTime", textField(row, "endTime"));
            vo.set("shiftId", idTextNode(longField(row, "shiftId")));
            vo.put("shiftName", textField(row, "shiftName"));
            vo.set("scheduleType", intNode(intField(row, "scheduleType")));
            vo.set("totalSource", intNode(intField(row, "totalSource")));
            vo.set("usedSource", intNode(intField(row, "usedSource")));
            vo.set("availableSource", intNode(intField(row, "availableSource")));
            vo.set("usedAppointmentSource", intNode(intField(row, "usedAppointmentSource")));
            vo.set("registFee", decimalNode(field(row, "registFee")));
            vo.set("diagnosisFee", decimalNode(field(row, "diagnosisFee")));
            vo.set("diagnosisTier", intNode(intField(row, "diagnosisTier")));
            vo.set("isExpert", intNode(intField(row, "isExpert")));
            vo.set("expertFee", decimalNode(field(row, "expertFee")));
            vo.set("isAppointment", intNode(intField(row, "isAppointment")));
            vo.set("appointmentSource", intNode(intField(row, "appointmentSource")));
            vo.set("consultStatus", intNode(intField(row, "consultStatus")));
        } else {
            vo.set("staffScheduleId", idTextNode(longField(row, "id")));
            vo.put("scheduleDate", textField(row, "scheduleDate"));
        }
        vo.set("deptId", idTextNode(longField(row, "deptId")));
        vo.put("deptName", textField(row, "deptName"));
        Integer staffType = intField(row, "staffType");
        vo.set("staffType", intNode(staffType));
        vo.put("staffTypeName", labelOf(STAFF_TYPE_LABELS, staffType));
        vo.set("doctorId", idTextNode(longField(row, clinicRow ? "doctorId" : "employeeId")));
        vo.put("doctorName", textField(row, clinicRow ? "doctorName" : "employeeName"));
        Integer publishStatus = intField(row, "publishStatus");
        vo.set("publishStatus", intNode(publishStatus));
        vo.put("publishStatusText", labelOf(PUBLISH_STATUS_LABELS, publishStatus));
        Integer dutyStatus = intField(row, "dutyStatus");
        vo.set("dutyStatus", intNode(dutyStatus));
        vo.put("dutyStatusText", dutyStatus == null ? "" : labelOf(DUTY_STATUS_LABELS, dutyStatus));
        if (clinicRow) {
            Integer status = intField(row, "status");
            vo.set("status", intNode(status));
        }
        return vo;
    }

    /**
     * 检验/检查记录行 → 列表 VO：整行原样，只把 report_pdf_sign（text 大字段签文）置空。
     *
     * <p>HIS 侧列表也这么处理（toLaboratoryRecordVO 里 setReportPdfSign(null)），签文只在详情入口回填。
     */
    private ObjectNode recordWithoutPdfSign(Map<String, Object> row) {
        ObjectNode node = rowNode(row);
        node.putNull("reportPdfSign");
        return node;
    }

    /**
     * 患者档案一行 → PatientVO 的核心形状（同 BizPatientServiceImpl#toVO 里「只靠 biz_patient 就能算出来」的那部分）。
     *
     * <p>刻意不补：tags / todayVisit* / appointCount / lastVisit* / firstVisit*。
     * 那些要再连 biz_patient_tag、biz_visit、biz_appointment，而仿真读档案只用 id/号/姓名/性别/年龄状态；
     * 补一堆用不上的派生列，等于每次翻页多扫三张表。
     */
    private ObjectNode patientRowNode(Map<String, Object> row) {
        ObjectNode vo = rowNode(row);
        vo.put("idCardMasked", maskIdCard(textField(row, "idCard")));
        vo.put("phoneMasked", maskPhone(textField(row, "phone")));
        vo.put("contactPhoneMasked", maskPhone(textField(row, "contactPhone")));
        vo.put("contactNameMasked", maskName(textField(row, "contactName")));
        vo.put("addressMasked", maskAddress(textField(row, "address")));
        return vo;
    }

    /**
     * 急诊台账一行 → BizEmergencyVO（同 EmergencyServiceImpl#toVO）：
     * 实体全字段 + 派生的候诊时长/超时档/留观档/意识文案/待复评。
     *
     * <p>派生口径逐条照 HIS：超时只对「还在候诊」的人算，留观档只对「还在留观」的人算；
     * 已接诊/已离院的人挂红标只会让分诊台误判。
     */
    private ObjectNode emergencyRowNode(Map<String, Object> row) {
        ObjectNode vo = rowNode(row);
        Integer status = intField(row, "emergencyStatus");
        Integer triage = intField(row, "triageLevel");
        vo.put("triageLevelText", labelOf(EMERGENCY_TRIAGE_LABELS, triage));
        vo.put("emergencyStatusText", labelOf(EMERGENCY_STATUS_LABELS, status));
        vo.put("assignTypeText", labelOf(EMERGENCY_ASSIGN_TYPE_LABELS, intField(row, "assignType")));
        vo.put("consciousnessText", labelOf(EMERGENCY_CONSCIOUSNESS_LABELS, intField(row, "consciousness")));

        LocalDateTime admissionTime = asLocalDateTime(field(row, "admissionTime"));
        boolean waiting = Integer.valueOf(1).equals(status);
        LocalDateTime endAt = waiting ? LocalDateTime.now() : asLocalDateTime(field(row, "diagnosisTime"));
        Long waitMinutes = null;
        int overdueLevel = 0;
        if (admissionTime != null && endAt != null) {
            long minutes = Math.max(0, Duration.between(admissionTime, endAt).toMinutes());
            waitMinutes = minutes;
            if (waiting) {
                Integer target = intField(row, "targetSeeMinutes");
                int targetMinutes = target == null ? EMERGENCY_DEFAULT_SEEN_MINUTES : Math.max(target, 0);
                if (minutes > targetMinutes) {
                    long severeAfter = Math.max(2L * targetMinutes, (long) targetMinutes + 30);
                    overdueLevel = minutes > severeAfter ? 2 : 1;
                }
            }
        }
        vo.set("waitMinutes", waitMinutes == null ? NF.nullNode() : NF.numberNode(waitMinutes));
        vo.put("overdueLevel", overdueLevel);
        vo.put("overdueText", overdueLevel == 1 ? "超时" : (overdueLevel == 2 ? "严重超时" : ""));

        // 留观：还在观按现在算，已出观按出观时间算；档位只对「还在观」生效
        LocalDateTime obsStart = asLocalDateTime(field(row, "observationStartTime"));
        boolean observing = Integer.valueOf(3).equals(status);
        LocalDateTime obsEnd = observing ? LocalDateTime.now() : asLocalDateTime(field(row, "observationEndTime"));
        Long obsHours = null;
        if (obsStart != null && obsEnd != null) {
            obsHours = Math.max(0, Duration.between(obsStart, obsEnd).toHours());
        }
        vo.set("obsHours", obsHours == null ? NF.nullNode() : NF.numberNode(obsHours));
        int[] obsLimits = emergencyObsLimits();
        int obsLevel = 0;
        if (observing && obsHours != null) {
            obsLevel = obsHours > obsLimits[1] ? 2 : (obsHours > obsLimits[0] ? 1 : 0);
        }
        vo.put("obsLevel", obsLevel);
        vo.put("obsLevelText", obsLevel == 1 ? "超预警" : (obsLevel == 2 ? "超上限" : ""));

        // 待复评：候诊中 ∧ 已超应接诊时限 ∧ 距上次复评（或入急诊）又过一个时限
        boolean reevalDue = false;
        if (waiting && waitMinutes != null && admissionTime != null) {
            Integer target = intField(row, "targetSeeMinutes");
            int targetMinutes = target == null ? EMERGENCY_DEFAULT_SEEN_MINUTES : Math.max(target, 0);
            if (waitMinutes > targetMinutes) {
                LocalDateTime since = asLocalDateTime(field(row, "lastReevalTime"));
                if (since == null) {
                    since = admissionTime;
                }
                long sinceMinutes = Math.max(0, Duration.between(since, LocalDateTime.now()).toMinutes());
                reevalDue = sinceMinutes >= targetMinutes;
            }
        }
        vo.put("reevalDue", reevalDue);
        return vo;
    }

    /** 留观时限（预警, 上限）分钟→小时：读 sys_config，读不到按 48/72 兜底（同 EmergencyObservationPolicy）。 */
    private int[] emergencyObsLimits() {
        int warn = 48;
        int max = 72;
        for (Map<String, Object> row : mapper.emergencyObsConfig()) {
            String key = textField(row, "configKey");
            String value = textField(row, "configValue");
            if (value == null || value.isBlank()) {
                continue;
            }
            try {
                int hours = Math.max(Integer.parseInt(value.trim()), 1);
                if ("emergency.observation_warn_hours".equals(key)) {
                    warn = hours;
                } else if ("emergency.observation_max_hours".equals(key)) {
                    max = hours;
                }
            } catch (NumberFormatException ignored) {
                // 非法值按兜底继续，配置坏不该让列表整片空
            }
        }
        return new int[]{warn, max};
    }

    private ObjectNode emergencyPendingNode(Map<String, Object> row) {
        Integer status = intField(row, "emergencyStatus");
        Integer targetSee = intField(row, "targetSeeMinutes");
        Integer triage = intField(row, "triageLevel");
        ObjectNode vo = NF.objectNode();
        vo.set("emergencyId", idTextNode(longField(row, "id")));
        vo.put("emergencyNo", textField(row, "emergencyNo"));
        vo.set("patientId", idTextNode(longField(row, "patientId")));
        vo.put("patientName", textField(row, "patientName"));
        vo.set("gender", intNode(intField(row, "gender")));
        vo.set("age", intNode(intField(row, "age")));
        vo.set("triageLevel", intNode(triage));
        vo.put("triageLevelText", labelOf(EMERGENCY_TRIAGE_LABELS, triage));
        vo.set("mewsScore", intNode(intField(row, "mewsScore")));
        vo.set("emergencyStatus", intNode(status));
        vo.put("emergencyStatusText", labelOf(EMERGENCY_STATUS_LABELS, status));
        vo.put("deptName", textField(row, "deptName"));
        vo.put("chiefComplaint", textField(row, "chiefComplaint"));
        vo.put("diagnosis", textField(row, "diagnosis"));
        vo.set("doctorId", idTextNode(longField(row, "doctorId")));
        vo.put("doctorName", textField(row, "doctorName"));
        vo.put("poolFlag", longField(row, "doctorId") == null);
        vo.set("admissionTime", timeNode(field(row, "admissionTime")));
        vo.set("targetSeeMinutes", intNode(targetSee));

        LocalDateTime admissionTime = asLocalDateTime(field(row, "admissionTime"));
        boolean waiting = Integer.valueOf(1).equals(status);
        LocalDateTime endAt = waiting ? LocalDateTime.now()
                : asLocalDateTime(field(row, "diagnosisTime"));
        Long waitMinutes = null;
        int overdueLevel = 0;
        if (admissionTime != null && endAt != null) {
            long minutes = Math.max(0, Duration.between(admissionTime, endAt).toMinutes());
            waitMinutes = minutes;
            if (waiting) {
                int target = targetSee == null ? EMERGENCY_DEFAULT_SEEN_MINUTES : Math.max(targetSee, 0);
                if (minutes > target) {
                    long severeAfter = Math.max(2L * target, (long) target + 30L);
                    overdueLevel = minutes > severeAfter ? 2 : 1;
                }
            }
        }
        vo.set("waitMinutes", waitMinutes == null ? NF.nullNode() : NF.numberNode(waitMinutes));
        vo.put("overdueLevel", overdueLevel);
        vo.put("overdueText", overdueLevel == 1 ? "超时" : overdueLevel == 2 ? "严重超时" : "");

        LocalDateTime obsStart = asLocalDateTime(field(row, "observationStartTime"));
        Long obsHours = null;
        if (obsStart != null) {
            LocalDateTime obsEnd = Integer.valueOf(3).equals(status) ? LocalDateTime.now()
                    : asLocalDateTime(field(row, "observationEndTime"));
            if (obsEnd != null) {
                obsHours = Math.max(0, Duration.between(obsStart, obsEnd).toHours());
            }
        }
        vo.set("obsHours", obsHours == null ? NF.nullNode() : NF.numberNode(obsHours));
        vo.put("obsLevel", 0);
        vo.put("obsLevelText", "");

        // 待复评：候诊中 ∧ 已过应接诊时限 ∧ 距上次复评（或入急诊）又已过一个时限
        boolean reevalDue = false;
        if (waiting && waitMinutes != null && admissionTime != null) {
            int target = targetSee == null ? EMERGENCY_DEFAULT_SEEN_MINUTES : Math.max(targetSee, 0);
            if (waitMinutes > target) {
                LocalDateTime since = asLocalDateTime(field(row, "lastReevalTime"));
                if (since == null) {
                    since = admissionTime;
                }
                long sinceMinutes = Math.max(0, Duration.between(since, LocalDateTime.now()).toMinutes());
                reevalDue = sinceMinutes >= target;
            }
        }
        vo.put("reevalDue", reevalDue);
        return vo;
    }

    /** 码值 → 文案（越界/null 一律空串，与枚举 getLabel 同口径）。 */    private String labelOf(String[] labels, Integer code) {
        return code == null || code < 0 || code >= labels.length ? "" : labels[code];
    }

    /** BMI（同 AnesthesiaVisitServiceImpl#bmi：缺任一项返回 null，不编数）。 */
    private JsonNode bmiNode(Object heightCm, Object weightKg) {
        if (heightCm == null || weightKg == null) {
            return NF.nullNode();
        }
        BigDecimal h = asDecimal(heightCm);
        BigDecimal w = asDecimal(weightKg);
        if (h == null || w == null || h.signum() <= 0) {
            return NF.nullNode();
        }
        BigDecimal meter = h.divide(BigDecimal.valueOf(100), 4, RoundingMode.HALF_UP);
        return NF.numberNode(w.divide(meter.multiply(meter), 1, RoundingMode.HALF_UP));
    }

    private BigDecimal asDecimal(Object v) {
        if (v instanceof BigDecimal b) {
            return b;
        }
        if (v instanceof Number n) {
            return BigDecimal.valueOf(n.doubleValue());
        }
        if (v == null) {
            return null;
        }
        try {
            return new BigDecimal(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 两个时刻之间的分钟数（缺失或倒挂返回 null，同 TimeUtil#elapsedMinutes）。 */
    private Long elapsedMinutes(Object from, Object to) {
        LocalDateTime start = asLocalDateTime(from);
        LocalDateTime end = asLocalDateTime(to);
        if (start == null || end == null) {
            return null;
        }
        long minutes = Duration.between(start, end).toMinutes();
        return minutes < 0 ? null : minutes;
    }

    /** 时长文案（同 AnesthesiaCalcs#durationText：null → 空串）。 */
    private String durationText(Long minutes) {
        if (minutes == null) {
            return "";
        }
        if (minutes < 60) {
            return minutes + " 分钟";
        }
        long h = minutes / 60;
        long m = minutes % 60;
        return m == 0 ? h + " 小时" : h + " 小时 " + m + " 分钟";
    }

    /** 计价小时（同 AnesthesiaCalcs#billHours：向上取整，缺失或 0 分钟按 1 小时）。 */
    private JsonNode billHours(Long minutes) {
        if (minutes == null || minutes <= 0) {
            return NF.numberNode(BigDecimal.ONE);
        }
        return NF.numberNode(BigDecimal.valueOf((minutes + 59) / 60));
    }

    /**
     * 有效技术授权者：逐项口径同 EmployeeTechAuthServiceImpl#itemScopePasses。
     *
     * <p>只有手术类别、且本次要求级别到三、四级才逐项判 item_scope；其余（一二级、麻醉）授到该级即可。
     */    private Set<Long> qualifiedEmployeeIds(int category, Integer requiredLevel, String itemCode, LocalDate date) {
        boolean needItem = category == TECH_AUTH_SURGERY && requiredLevel != null
                && requiredLevel >= TECH_AUTH_ITEM_FROM_LEVEL;
        String code = itemCode == null || itemCode.isBlank() ? null : itemCode.trim();
        Set<Long> ids = new HashSet<>();
        for (Map<String, Object> row : mapper.validTechAuths(category, date)) {
            Integer held = intField(row, "techLevel");
            if (requiredLevel != null && (held == null || held < requiredLevel)) {
                continue;
            }
            String scope = textField(row, "itemScope");
            if (needItem) {
                // 三、四级必须逐项授权：没明细、或明细里没这个术式，都不算合格
                if (scope == null || code == null || Arrays.stream(scope.split(",")).map(String::trim)
                        .noneMatch(s -> s.equalsIgnoreCase(code))) {
                    continue;
                }
            }
            Long id = longField(row, "employeeId");
            if (id != null) {
                ids.add(id);
            }
        }
        return ids;
    }

    /** 排台候选的单个人员（同 OperationStaffOptionVO：id/empName/deptId/deptName/title）。 */
    private ObjectNode staffOption(Map<String, Object> row) {
        ObjectNode node = NF.objectNode();
        Long id = longField(row, "id");
        Long deptId = longField(row, "deptId");
        node.put("id", id == null ? null : String.valueOf(id));
        node.put("empName", textField(row, "empName"));
        node.put("deptId", deptId == null ? null : String.valueOf(deptId));
        node.put("deptName", textField(row, "deptName"));
        node.put("title", textField(row, "title"));
        return node;
    }

    private String textField(Map<String, Object> row, String name) {
        Object v = field(row, name);
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }

    private Long longField(Map<String, Object> row, String name) {
        Object v = field(row, name);
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.valueOf(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Integer intField(Map<String, Object> row, String name) {
        Object v = field(row, name);
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.valueOf(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private LocalDateTime localDateTimeField(Map<String, Object> row, String name) {
        Object v = field(row, name);
        if (v instanceof LocalDateTime t) {
            return t;
        }
        if (v instanceof java.sql.Timestamp ts) {
            return ts.toLocalDateTime();
        }
        if (v instanceof java.time.LocalDate d) {
            return d.atStartOfDay();
        }
        if (v instanceof java.util.Date d) {
            return java.time.Instant.ofEpochMilli(d.getTime())
                    .atZone(java.time.ZoneId.systemDefault()).toLocalDateTime();
        }
        String s = v == null ? null : String.valueOf(v).trim();
        if (s == null || s.isEmpty()) {
            return null;
        }
        try {
            return LocalDateTime.parse(s.length() > 19 ? s.substring(0, 19) : s,
                    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        } catch (RuntimeException e) {
            return null;
        }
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

    private Integer intParam(String query, String name) {        String v = param(query, name);
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 逗号分隔的整数列表入参（billStatusList 这类；空串→null，非法项跳过）。 */
    private List<Integer> intListParam(String query, String name) {
        String v = textParam(query, name);
        if (v == null) {
            return null;
        }
        List<Integer> out = new ArrayList<>();
        for (String part : v.split(",")) {
            String s = part.trim();
            if (s.isEmpty()) {
                continue;
            }
            try {
                out.add(Integer.valueOf(s));
            } catch (NumberFormatException ignored) {
                // 非法码值当没传，与接口按「不合法」报错不同：这里是列表筛选，丢一项不影响整页
            }
        }
        return out.isEmpty() ? null : out;
    }

    /** 日期入参（yyyy-MM-dd；带时间也只取日期部分）。 */
    private LocalDate localDateParam(String query, String name) {
        String v = textParam(query, name);
        if (v == null) {
            return null;
        }
        String s = v.trim().replace('T', ' ');
        if (s.length() > 10) {
            s = s.substring(0, 10);
        }
        try {
            return LocalDate.parse(s);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 日期时间入参（yyyy-MM-dd HH:mm:ss；URL 里的空格已由 textParam 解回）。 */
    private LocalDateTime localDateTimeParam(String query, String name) {
        String v = textParam(query, name);
        if (v == null) {
            return null;
        }
        String s = v.trim().replace('T', ' ');
        if (s.length() == 10) {
            s = s + " 00:00:00";
        }
        try {
            return LocalDateTime.parse(s, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        } catch (RuntimeException e) {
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














