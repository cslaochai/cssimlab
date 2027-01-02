package com.cs.simlab.persist.hisread.mapper;

import com.cs.simlab.persist.hisread.HisDrugPO;
import com.cs.simlab.persist.hisread.HisItemPO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * HIS 库只读 Mapper：SQL 直接查 HIS 业务库，不走 HIS 的 HTTP 接口。
 *
 * <p>跨库口径：HIS 库（{@code hn_biz_his}）与仿真留痕库（{@code hn_simlab}）在同一个 MySQL 实例、
 * 同一个账号下，用全限定表名就能查，不必再起第二个数据源和第二个 {@code SqlSessionFactory}
 * （多数据源会让 Spring Boot 的 MyBatis 自动配置退出，主库的 Mapper 跟着失效）。
 *
 * <p>本接口只允许 SELECT：写（新增/修改/删除、走业务流程）必须调 HIS 接口，才有留痕、校验与权限。
 */
@Mapper
public interface HisReadMapper {

    /** 药品目录：启用、未删，按 drug_type 分西药(1)/中成药(2)。 */
    @Select("""
            SELECT id, drug_code AS code, drug_name AS name, specification AS spec, unit,
                   IFNULL(special_flag, 0) AS specialFlag, drug_type AS drugType
            FROM hn_biz_his.sys_drug
            WHERE del_flag = 0 AND status = 1 AND drug_type = #{drugType}
            ORDER BY id
            """)
    List<HisDrugPO> drugs(@Param("drugType") int drugType);

    /** 检验项目目录：启用、未删。 */
    @Select("""
            SELECT id, item_code AS code, item_name AS name, IFNULL(price, 0) AS price
            FROM hn_biz_his.sys_laboratory_item
            WHERE del_flag = 0 AND status = 1
            ORDER BY price, id
            """)
    List<HisItemPO> laboratoryItems();

    /** 检查项目目录：启用、未删。 */
    @Select("""
            SELECT id, item_code AS code, item_name AS name, IFNULL(price, 0) AS price
            FROM hn_biz_his.sys_inspection_item
            WHERE del_flag = 0 AND status = 1
            ORDER BY price, id
            """)
    List<HisItemPO> inspectionItems();

    // ───────── 以下按「HIS 接口同形」返回 Map，供 JsonHttp 的库读委托直接接管 GET ─────────

    /** 病区清单及实时床位数：与 {@code GET /patient/inpatient/ward/list} 同形。 */
    @Select("""
            SELECT w.ward_id     AS wardId,
                   w.ward_code   AS wardCode,
                   w.ward_name   AS wardName,
                   w.dept_id     AS deptId,
                   d.dept_name   AS deptName,
                   COUNT(b.bed_id) AS totalBeds,
                   SUM(CASE WHEN b.bed_status = 1 THEN 1 ELSE 0 END) AS freeBeds,
                   SUM(CASE WHEN b.bed_status = 2 THEN 1 ELSE 0 END) AS occupiedBeds,
                   SUM(CASE WHEN b.bed_status = 0 THEN 1 ELSE 0 END) AS brokenBeds
            FROM hn_biz_his.sys_ward w
            LEFT JOIN hn_biz_his.sys_department d ON d.id = w.dept_id AND d.del_flag = 0
            LEFT JOIN hn_biz_his.sys_bed b ON b.ward_id = w.ward_id AND b.del_flag = 0
            WHERE w.status = 1
            GROUP BY w.ward_id, w.ward_code, w.ward_name, w.dept_id, d.dept_name
            ORDER BY w.ward_id
            """)
    List<Map<String, Object>> wards();

    /**
     * 管床关系清单：与 {@code GET /patient/inpatient/attending/list} 同形。
     *
     * <p>relation_type：1 主管、2 主诊组长、3 协作。出院评估、出院登记、病案签名只认主管或所在医疗组成员，
     * 仿真按这张表找该用谁的会话，属于纯事实查询，直连库读。
     */
    @Select("""
            <script>
            SELECT id,
                   admission_id AS admissionId,
                   patient_id AS patientId,
                   patient_name AS patientName,
                   employee_id AS employeeId,
                   employee_name AS employeeName,
                   dept_id AS deptId,
                   dept_name AS deptName,
                   ward_id AS wardId,
                   bed_id AS bedId,
                   relation_type AS relationType,
                   status,
                   DATE_FORMAT(effective_time, '%Y-%m-%d %H:%i:%s') AS effectiveTime
            FROM hn_biz_his.biz_attending_relation
            WHERE del_flag = 0
            <if test="admissionId != null"> AND admission_id = #{admissionId}</if>
            <if test="status != null"> AND status = #{status}</if>
            ORDER BY relation_type, id
            </script>
            """)
    List<Map<String, Object>> attendingRelations(@Param("admissionId") Long admissionId,
                                                 @Param("status") Integer status);

    /** 护理评估按类型各取最新一条：与 {@code GET /patient/inpatient/nursing/assessment/latestByType} 同形。 */
    @Select("""
            SELECT a.assess_type AS assessType,
                   a.total_score AS totalScore,
                   a.risk_level AS riskLevel,
                   DATE_FORMAT(a.assess_time, '%Y-%m-%d %H:%i:%s') AS assessTime,
                   a.assess_nurse_name AS assessNurseName
            FROM hn_biz_his.biz_nursing_assessment a
                     JOIN (SELECT assess_type, MAX(assess_time) AS mt
                           FROM hn_biz_his.biz_nursing_assessment
                           WHERE admission_id = #{admissionId} AND del_flag = 0
                           GROUP BY assess_type) t
                          ON t.assess_type = a.assess_type AND t.mt = a.assess_time
            WHERE a.admission_id = #{admissionId} AND a.del_flag = 0
            ORDER BY a.assess_type
            """)
    List<Map<String, Object>> latestAssessments(@Param("admissionId") Long admissionId);

    /** 床位清单：与 {@code GET /patient/inpatient/bed/list} 同形（可按病区/科室/状态过滤）。 */
    @Select("""
            <script>
            SELECT b.bed_id     AS bedId,
                   b.bed_no     AS bedNo,
                   b.ward_id    AS wardId,
                   w.ward_name  AS wardName,
                   b.dept_id    AS deptId,
                   d.dept_name  AS deptName,
                   b.bed_type   AS bedType,
                   b.bed_status AS bedStatus,
                   b.patient_id AS patientId,
                   p.patient_name AS patientName,
                   b.remark     AS remark
            FROM hn_biz_his.sys_bed b
            LEFT JOIN hn_biz_his.sys_ward w ON w.ward_id = b.ward_id
            LEFT JOIN hn_biz_his.sys_department d ON d.id = b.dept_id AND d.del_flag = 0
            LEFT JOIN hn_biz_his.biz_patient p ON p.id = b.patient_id AND p.del_flag = 0
            WHERE b.del_flag = 0
            <if test="wardId != null"> AND b.ward_id = #{wardId}</if>
            <if test="deptId != null"> AND b.dept_id = #{deptId}</if>
            <if test="bedStatus != null"> AND b.bed_status = #{bedStatus}</if>
            ORDER BY b.ward_id, b.bed_no
            </script>
            """)
    List<Map<String, Object>> beds(@Param("wardId") Long wardId,
                                   @Param("deptId") Long deptId,
                                   @Param("bedStatus") Integer bedStatus);

    /** 药品下拉：与 {@code GET /system/drug/selectList?drugType=} 同形。 */
    @Select("""
            SELECT id, drug_code AS drugCode, drug_name AS drugName,
                   specification, unit, IFNULL(special_flag, 0) AS specialFlag
            FROM hn_biz_his.sys_drug
            WHERE del_flag = 0 AND status = 1 AND drug_type = #{drugType}
            ORDER BY id
            """)
    List<Map<String, Object>> drugSelectList(@Param("drugType") int drugType);

    /** 检验项目下拉：与 {@code GET /system/medical-item/laboratory/selectList} 同形。 */
    @Select("""
            SELECT id, item_code AS itemCode, item_name AS itemName, IFNULL(price, 0) AS price
            FROM hn_biz_his.sys_laboratory_item
            WHERE del_flag = 0 AND status = 1
            ORDER BY price, id
            """)
    List<Map<String, Object>> laboratorySelectList();

    /** 检查项目下拉：与 {@code GET /system/medical-item/inspection/selectList} 同形。 */
    @Select("""
            SELECT id, item_code AS itemCode, item_name AS itemName, IFNULL(price, 0) AS price
            FROM hn_biz_his.sys_inspection_item
            WHERE del_flag = 0 AND status = 1
            ORDER BY price, id
            """)
    List<Map<String, Object>> inspectionSelectList();

    /**
     * 住院列表（在院/已出院）：与 {@code GET /patient/inpatient/listPage} 的 records 同形。
     *
     * <p>不按登录岗位收口：仿真读的是全院事实，调用方自己按 admissionId 匹配。
     */
    @Select("""
            <script>
            SELECT a.admission_id      AS admissionId,
                   a.admission_no      AS admissionNo,
                   a.patient_id        AS patientId,
                   p.patient_no        AS patientNo,
                   p.patient_name      AS patientName,
                   p.gender            AS gender,
                   TIMESTAMPDIFF(YEAR, p.birth_date, CURDATE()) AS age,
                   a.dept_id           AS deptId,
                   d.dept_name         AS deptName,
                   a.ward_id           AS wardId,
                   w.ward_name         AS wardName,
                   a.bed_id            AS bedId,
                   b.bed_no            AS bedNo,
                   a.admit_doctor_id   AS doctorId,
                   a.admit_time        AS admitTime,
                   a.admit_way         AS admitWay,
                   a.discharge_time    AS dischargeTime,
                   a.admit_status      AS admitStatus,
                   a.diagnosis         AS diagnosis,
                   a.admit_diagnosis_code AS diagnosisCode,
                   a.regist_no         AS registNo
            FROM hn_biz_his.biz_admission a
            LEFT JOIN hn_biz_his.biz_patient p ON p.id = a.patient_id AND p.del_flag = 0
            LEFT JOIN hn_biz_his.sys_department d ON d.id = a.dept_id AND d.del_flag = 0
            LEFT JOIN hn_biz_his.sys_ward w ON w.ward_id = a.ward_id
            LEFT JOIN hn_biz_his.sys_bed b ON b.bed_id = a.bed_id
            WHERE a.del_flag = 0
            <if test="admitStatus != null"> AND a.admit_status = #{admitStatus}</if>
            <if test="deptId != null"> AND a.dept_id = #{deptId}</if>
            <if test="patientId != null"> AND a.patient_id = #{patientId}</if>
            ORDER BY a.admit_time DESC, a.admission_id DESC
            LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> admissionPage(@Param("admitStatus") Integer admitStatus,
                                            @Param("deptId") Long deptId,
                                            @Param("patientId") Long patientId,
                                            @Param("offset") int offset,
                                            @Param("size") int size);

    /** 结算单主表：与 {@code GET /charge/settlementBill/getDetailById} 的 data 同形（列名就地转驼峰）。 */
    @Select("SELECT * FROM hn_biz_his.biz_settlement_bill WHERE id = #{billId}")
    Map<String, Object> settlementBill(@Param("billId") Long billId);

    /** 结算单收费明细行。 */
    @Select("""
            SELECT * FROM hn_biz_his.biz_settlement_bill_item
            WHERE bill_id = #{billId} AND del_flag = 0
            ORDER BY id
            """)
    List<Map<String, Object>> settlementBillItems(@Param("billId") Long billId);

    /** 结算单支付流水。 */
    @Select("""
            SELECT * FROM hn_biz_his.biz_payment_txn
            WHERE bill_id = #{billId} AND del_flag = 0
            ORDER BY id
            """)
    List<Map<String, Object>> paymentTxns(@Param("billId") Long billId);

    /** 排班时段号源：与 {@code GET /schedule/slotList?scheduleId=} 同形（列名就地转驼峰）。 */
    @Select("""
            SELECT * FROM hn_biz_his.biz_clinic_source_slot
            WHERE schedule_id = #{scheduleId} AND del_flag = 0
            ORDER BY seq, start_time
            """)
    List<Map<String, Object>> clinicSlots(@Param("scheduleId") Long scheduleId);

    /** 患者处方列表：与 {@code GET /prescription/getByPatientId} 同形；registId 传空即不限就诊。 */
    @Select("""
            <script>
            SELECT * FROM hn_biz_his.biz_prescription
            WHERE patient_id = #{patientId} AND del_flag = 0
            <if test="registId != null"> AND regist_id = #{registId}</if>
            ORDER BY id DESC
            </script>
            """)
    List<Map<String, Object>> prescriptions(@Param("patientId") Long patientId,
                                             @Param("registId") Long registId);

    /** 检验报告头：与 {@code GET /medicaltech/laboratory/getDetailById} 的 data.record 同形。 */
    @Select("SELECT * FROM hn_biz_his.biz_laboratory_record WHERE id = #{recordId}")
    Map<String, Object> laboratoryRecord(@Param("recordId") Long recordId);

    /** 检验报告结果项：data.results。 */
    @Select("""
            SELECT * FROM hn_biz_his.biz_lab_result
            WHERE record_id = #{recordId} AND del_flag = 0
            ORDER BY sort_order, id
            """)
    List<Map<String, Object>> laboratoryResults(@Param("recordId") Long recordId);

    /** 住院详情头：{@code GET /patient/inpatient/detail} 的 data.admission。 */
    @Select("""
            SELECT a.*,
                   a.admission_id AS id,
                   p.patient_no, p.patient_name, p.gender,
                   TIMESTAMPDIFF(YEAR, p.birth_date, CURDATE()) AS age,
                   p.id_card, p.medical_insurance_no,
                   d.dept_name, w.ward_name, b.bed_no,
                   e.emp_name AS doctor_name
            FROM hn_biz_his.biz_admission a
            LEFT JOIN hn_biz_his.biz_patient p ON p.id = a.patient_id AND p.del_flag = 0
            LEFT JOIN hn_biz_his.sys_department d ON d.id = a.dept_id AND d.del_flag = 0
            LEFT JOIN hn_biz_his.sys_ward w ON w.ward_id = a.ward_id
            LEFT JOIN hn_biz_his.sys_bed b ON b.bed_id = a.bed_id
            LEFT JOIN hn_biz_his.sys_employee e ON e.id = a.admit_doctor_id
            WHERE a.admission_id = #{admissionId} AND a.del_flag = 0
            """)
    Map<String, Object> admissionDetail(@Param("admissionId") Long admissionId);

    /** 住院首页（可能为空：还没生成）。 */
    @Select("""
            SELECT * FROM hn_biz_his.biz_inpatient_summary
            WHERE admission_id = #{admissionId} AND del_flag = 0
            ORDER BY id DESC LIMIT 1
            """)
    Map<String, Object> inpatientSummary(@Param("admissionId") Long admissionId);

    /** 住院诊断列表（病案编码要按 diagType 区分主/其他诊断）。 */
    @Select("""
            SELECT * FROM hn_biz_his.biz_inpatient_diagnosis
            WHERE admission_id = #{admissionId} AND del_flag = 0
            ORDER BY diag_type, seq_no
            """)
    List<Map<String, Object>> inpatientDiagnoses(@Param("admissionId") Long admissionId);

    /** 住院手术明细（首页手术栏）。 */
    @Select("""
            SELECT * FROM hn_biz_his.biz_inpatient_operation
            WHERE admission_id = #{admissionId} AND del_flag = 0
            ORDER BY seq_no, id
            """)
    List<Map<String, Object>> inpatientOperations(@Param("admissionId") Long admissionId);

    /** 病区下拉：与 {@code GET /system/ward/selectList} 同形（sys_ward 无 del_flag，按 status 收口）。 */
    @Select("""
            SELECT ward_id AS wardId, ward_code AS wardCode, ward_name AS wardName, dept_id AS deptId,
                   d.dept_name AS deptName, IFNULL(total_beds, 0) AS totalBeds,
                   IFNULL(w.occupied_beds, 0) AS occupiedBeds, w.status AS status
            FROM hn_biz_his.sys_ward w
            LEFT JOIN hn_biz_his.sys_department d ON d.id = w.dept_id AND d.del_flag = 0
            WHERE w.status = 1
            ORDER BY w.ward_id
            """)
    List<Map<String, Object>> wardSelectList();

    /** 单个科室：与 {@code GET /system/department/getById} 同形。 */
    @Select("""
            SELECT * FROM hn_biz_his.sys_department
            WHERE id = #{deptId} AND del_flag = 0
            """)
    Map<String, Object> departmentById(@Param("deptId") Long deptId);

    /** 某住院单的全部转科记录：与 {@code GET /patient/inpatient/transferRecord/listByAdmission} 同形。 */
    @Select("""
            SELECT * FROM hn_biz_his.biz_inpatient_transfer
            WHERE admission_id = #{admissionId} AND del_flag = 0
            ORDER BY id
            """)
    List<Map<String, Object>> transfersByAdmission(@Param("admissionId") Long admissionId);

    /** 转科单分页：与 {@code GET /patient/inpatient/transferRecord/listPage} 的 records 同形。 */
    @Select("""
            <script>
            SELECT * FROM hn_biz_his.biz_inpatient_transfer
            WHERE del_flag = 0
            <if test="transferStatus != null"> AND transfer_status = #{transferStatus}</if>
            <if test="toDeptId != null"> AND to_dept_id = #{toDeptId}</if>
            <if test="fromDeptId != null"> AND from_dept_id = #{fromDeptId}</if>
            <if test="admissionId != null"> AND admission_id = #{admissionId}</if>
            ORDER BY apply_time DESC, id DESC
            LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> transferPage(@Param("transferStatus") Integer transferStatus,
                                            @Param("toDeptId") Long toDeptId,
                                            @Param("fromDeptId") Long fromDeptId,
                                            @Param("admissionId") Long admissionId,
                                            @Param("offset") int offset,
                                            @Param("size") int size);

    /** 员工分页：与 {@code GET /system/employee/listPage} 的 records 同形（岗位另行拼 posts）。 */
    @Select("""
            <script>
            SELECT id, emp_code, emp_name, emp_type, gender, birth_date, hire_date, dept_id, dept_name,
                   ward_id, title, specialty, phone, email, status, employment_status, leave_date
            FROM hn_biz_his.sys_employee
            WHERE del_flag = 0
            <if test="deptId != null"> AND dept_id = #{deptId}</if>
            <if test="empName != null"> AND emp_name LIKE CONCAT('%', #{empName}, '%')</if>
            <if test="status != null"> AND status = #{status}</if>
            <if test="employmentStatus != null"> AND employment_status = #{employmentStatus}</if>
            ORDER BY id
            LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> employees(@Param("deptId") Long deptId,
                                         @Param("empName") String empName,
                                         @Param("status") Integer status,
                                         @Param("employmentStatus") Integer employmentStatus,
                                         @Param("offset") int offset,
                                         @Param("size") int size);

    /** 一批员工的岗位（含角色码、科室名、生效/失效日），供拼 posts 子数组。 */
    @Select("""
            <script>
            SELECT p.employee_id AS employeeId, p.role_id AS roleId, r.role_code AS roleCode,
                   r.role_name AS roleName, p.dept_id AS deptId, d.dept_name AS deptName,
                   p.is_primary AS isPrimary, p.effective_date AS effectiveDate, p.expire_date AS expireDate
            FROM hn_biz_his.sys_employee_post p
            LEFT JOIN hn_biz_his.sys_role r ON r.id = p.role_id AND r.del_flag = 0
            LEFT JOIN hn_biz_his.sys_department d ON d.id = p.dept_id AND d.del_flag = 0
            WHERE p.employee_id IN
            <foreach collection="empIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            ORDER BY p.employee_id, p.role_id
            </script>
            """)
    List<Map<String, Object>> employeePosts(@Param("empIds") List<Long> empIds);

    // ───────── 分页 total：与上面的分页查询同条件，别用「当前页条数」冒充总数 ─────────

    /** 住院列表总数。 */
    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_admission a
            WHERE a.del_flag = 0
            <if test="admitStatus != null"> AND a.admit_status = #{admitStatus}</if>
            <if test="deptId != null"> AND a.dept_id = #{deptId}</if>
            <if test="patientId != null"> AND a.patient_id = #{patientId}</if>
            </script>
            """)
    long admissionCount(@Param("admitStatus") Integer admitStatus,
                        @Param("deptId") Long deptId,
                        @Param("patientId") Long patientId);

    /** 转科单总数。 */
    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_inpatient_transfer
            WHERE del_flag = 0
            <if test="transferStatus != null"> AND transfer_status = #{transferStatus}</if>
            <if test="toDeptId != null"> AND to_dept_id = #{toDeptId}</if>
            <if test="fromDeptId != null"> AND from_dept_id = #{fromDeptId}</if>
            <if test="admissionId != null"> AND admission_id = #{admissionId}</if>
            </script>
            """)
    long transferCount(@Param("transferStatus") Integer transferStatus,
                        @Param("toDeptId") Long toDeptId,
                        @Param("fromDeptId") Long fromDeptId,
                        @Param("admissionId") Long admissionId);

    /** 员工总数。 */
    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.sys_employee
            WHERE del_flag = 0
            <if test="deptId != null"> AND dept_id = #{deptId}</if>
            <if test="empName != null"> AND emp_name LIKE CONCAT('%', #{empName}, '%')</if>
            <if test="status != null"> AND status = #{status}</if>
            <if test="employmentStatus != null"> AND employment_status = #{employmentStatus}</if>
            </script>
            """)
    long employeeCount(@Param("deptId") Long deptId,
                        @Param("empName") String empName,
                        @Param("status") Integer status,
                        @Param("employmentStatus") Integer employmentStatus);

    // ───────── 医保结算清单（/charge/settlement/listPage）─────────

    /** 医保结算清单分页行。 */
    @Select("""
            <script>
            SELECT s.* FROM hn_biz_his.biz_yb_settlement s
            WHERE s.del_flag = 0
            <if test="patientId != null"> AND s.patient_id = #{patientId}</if>
            <if test="patientName != null"> AND s.patient_name LIKE CONCAT('%', #{patientName}, '%')</if>
            <if test="settlementStatus != null"> AND s.settlement_status = #{settlementStatus}</if>
            ORDER BY s.create_time DESC, s.id DESC
            LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> insuranceSettlements(@Param("patientId") Long patientId,
                                                  @Param("patientName") String patientName,
                                                  @Param("settlementStatus") Integer settlementStatus,
                                                  @Param("offset") int offset,
                                                  @Param("size") int size);

    /** 医保结算清单总数。 */
    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_yb_settlement s
            WHERE s.del_flag = 0
            <if test="patientId != null"> AND s.patient_id = #{patientId}</if>
            <if test="patientName != null"> AND s.patient_name LIKE CONCAT('%', #{patientName}, '%')</if>
            <if test="settlementStatus != null"> AND s.settlement_status = #{settlementStatus}</if>
            </script>
            """)
    long insuranceSettlementCount(@Param("patientId") Long patientId,
                                  @Param("patientName") String patientName,
                                  @Param("settlementStatus") Integer settlementStatus);

    // ───────── 住院日清单（/charge/inpatient/account/dailyBill）─────────

    /** 住院净额记账行（含红冲负行，口径同 FeeRecordServiceImpl#listNetByEncounter）。 */
    @Select("""
            <script>
            SELECT r.fee_no, r.item_type, r.item_code, r.item_name, r.specification, r.unit,
                   r.quantity, r.price, r.amount, r.book_time, r.source_no
            FROM hn_biz_his.biz_fee_record r
            WHERE r.del_flag = 0 AND r.fee_status &lt;&gt; 4
              AND r.encounter_type = 1 AND r.encounter_id = #{admissionId}
            <if test="beginDate != null"> AND r.book_date &gt;= #{beginDate}</if>
            <if test="endDate != null"> AND r.book_date &lt;= #{endDate}</if>
            ORDER BY r.book_time, r.id
            </script>
            """)
    List<Map<String, Object>> inpatintFeeRecords(@Param("admissionId") Long admissionId,
                                                 @Param("beginDate") String beginDate,
                                                 @Param("endDate") String endDate);

    /** 住院单头（日清单表头：住院号 + 患者名）。 */
    @Select("""
            SELECT a.admission_no AS admissionNo, p.patient_name AS patientName
            FROM hn_biz_his.biz_admission a
            LEFT JOIN hn_biz_his.biz_patient p ON p.id = a.patient_id
            WHERE a.admission_id = #{admissionId}
            """)
    Map<String, Object> admissionHead(@Param("admissionId") Long admissionId);

    // ───────── 电子签名证书（/emr/signCert/listPage）─────────

    /** 证书分页行（不取私钥/证书链/PIN 盐这类大字段，仿真只读状态）。 */
    @Select("""
            <script>
            SELECT c.id, c.cert_no, c.emp_id, c.emp_name, c.dept_id, c.dept_name, c.key_algo,
                   c.key_fingerprint, c.issued_mode, c.cert_status, c.valid_from, c.valid_to,
                   c.revoke_reason, c.revoke_time, c.revoke_by_name, c.revoke_type,
                   c.last_used_time, c.sign_count, c.ca_apply_no, c.ca_apply_status,
                   c.ca_last_message, c.create_time
            FROM hn_biz_his.sys_sign_cert c
            WHERE c.del_flag = 0
            <if test="empId != null"> AND c.emp_id = #{empId}</if>
            <if test="certStatus != null"> AND c.cert_status = #{certStatus}</if>
            <if test="issuedMode != null"> AND c.issued_mode = #{issuedMode}</if>
            <if test="keyword != null">
              AND (c.cert_no LIKE CONCAT('%', #{keyword}, '%')
                OR c.emp_name LIKE CONCAT('%', #{keyword}, '%')
                OR c.key_fingerprint LIKE CONCAT('%', #{keyword}, '%'))
            </if>
            ORDER BY c.id DESC
            LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> signCerts(@Param("empId") Long empId,
                                        @Param("certStatus") Integer certStatus,
                                        @Param("issuedMode") Integer issuedMode,
                                        @Param("keyword") String keyword,
                                        @Param("offset") int offset,
                                        @Param("size") int size);

    /** 证书总数。 */
    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.sys_sign_cert c
            WHERE c.del_flag = 0
            <if test="empId != null"> AND c.emp_id = #{empId}</if>
            <if test="certStatus != null"> AND c.cert_status = #{certStatus}</if>
            <if test="issuedMode != null"> AND c.issued_mode = #{issuedMode}</if>
            <if test="keyword != null">
              AND (c.cert_no LIKE CONCAT('%', #{keyword}, '%')
                OR c.emp_name LIKE CONCAT('%', #{keyword}, '%')
                OR c.key_fingerprint LIKE CONCAT('%', #{keyword}, '%'))
            </if>
            </script>
            """)
    long signCertCount(@Param("empId") Long empId,
                       @Param("certStatus") Integer certStatus,
                       @Param("issuedMode") Integer issuedMode,
                       @Param("keyword") String keyword);

    // ───────── 死亡登记候选（/patient/death/register/admissions）─────────

    /** 已办「死亡」离院的住院（口径同 DeathRegistrationServiceImpl#admissionCandidates，不按科室收口）。 */
    @Select("""
            <script>
            SELECT a.admission_id  AS admissionId,
                   a.admission_no  AS admissionNo,
                   d.patient_id    AS patientId,
                   p.patient_name  AS patientName,
                   d.discharge_time AS deathTime,
                   COALESCE(s.dept_name,
                            (SELECT dn.dept_name FROM hn_biz_his.sys_department dn WHERE dn.id = a.dept_id)) AS deathDeptName,
                   s.bed_no        AS deathBedNo,
                   1               AS deathDischarged,
                   (SELECT c.id FROM hn_biz_his.biz_death_certificate c
                     WHERE c.del_flag = 0 AND c.cert_status &lt;&gt; 4 AND c.admission_id = a.admission_id
                     ORDER BY c.id DESC LIMIT 1)       AS certId,
                   (SELECT c.cert_no FROM hn_biz_his.biz_death_certificate c
                     WHERE c.del_flag = 0 AND c.cert_status &lt;&gt; 4 AND c.admission_id = a.admission_id
                     ORDER BY c.id DESC LIMIT 1)       AS certNo,
                   (SELECT c.cert_status FROM hn_biz_his.biz_death_certificate c
                     WHERE c.del_flag = 0 AND c.cert_status &lt;&gt; 4 AND c.admission_id = a.admission_id
                     ORDER BY c.id DESC LIMIT 1)       AS certStatus
              FROM hn_biz_his.biz_discharge d
              JOIN hn_biz_his.biz_admission a ON a.admission_id = d.admission_id AND a.del_flag = 0
              JOIN hn_biz_his.biz_patient p ON p.id = d.patient_id AND p.del_flag = 0
              LEFT JOIN hn_biz_his.biz_inpatient_summary s ON s.admission_id = d.admission_id AND s.del_flag = 0
             WHERE d.del_flag = 0 AND d.death_flag = 1
               AND d.discharge_id = (SELECT MAX(d3.discharge_id) FROM hn_biz_his.biz_discharge d3
                                      WHERE d3.admission_id = d.admission_id AND d3.del_flag = 0)
            <if test="keyword != null">
              AND (p.patient_name LIKE CONCAT('%', #{keyword}, '%')
                OR a.admission_no LIKE CONCAT('%', #{keyword}, '%'))
            </if>
             ORDER BY d.discharge_time DESC
             LIMIT #{limit}
            </script>
            """)
    List<Map<String, Object>> deathAdmissions(@Param("keyword") String keyword, @Param("limit") int limit);

    // ───────── 死亡证明详情（/patient/death/cert/getDetailById）─────────

    /** 死亡证明详情（口径同 DeathCertificateServiceImpl#getDetailById，死因链另查）。 */
    @Select("""
            SELECT c.id, c.cert_no, c.admission_id, c.discharge_id, c.patient_id, c.patient_name,
                   c.gender, c.nation, c.birth_date, c.age, c.id_card, c.occupation, c.marital_status,
                   c.death_time, c.death_place, c.death_dept_id, c.death_dept_name,
                   c.death_ward_name, c.death_bed_no, c.clinical_diagnosis, c.underlying_icd_code,
                   c.underlying_icd_name, c.past_history, c.autopsy_flag, c.autopsy_result,
                   c.relative_name, c.relative_relation, c.relative_phone,
                   c.physician_id, c.physician_name, c.fill_time,
                   c.reviewer_id, c.reviewer_name, c.review_time, c.review_opinion,
                   c.cert_status, c.issue_time, c.print_count, c.last_print_time, c.printer_name,
                   c.void_reason, c.void_by, c.void_time, c.orig_cert_id,
                   c.report_status, c.report_deadline, c.report_time, c.report_no, c.report_error,
                   c.remark,
                   a.admission_no AS admissionNo,
                   p.patient_no   AS patientNo,
                   (SELECT o.cert_no FROM hn_biz_his.biz_death_certificate o WHERE o.id = c.orig_cert_id) AS origCertNo,
                   (SELECT n.cert_no FROM hn_biz_his.biz_death_certificate n
                     WHERE n.del_flag = 0 AND n.orig_cert_id = c.id ORDER BY n.id DESC LIMIT 1) AS reissueCertNo,
                   (SELECT n.id FROM hn_biz_his.biz_death_certificate n
                     WHERE n.del_flag = 0 AND n.orig_cert_id = c.id ORDER BY n.id DESC LIMIT 1) AS reissueCertId,
                   (SELECT r.id FROM hn_biz_his.biz_death_registration r
                     WHERE r.del_flag = 0 AND r.admission_id = c.admission_id
                       AND r.register_status <> 3 ORDER BY r.id DESC LIMIT 1) AS registerId,
                   (SELECT r.register_no FROM hn_biz_his.biz_death_registration r
                     WHERE r.del_flag = 0 AND r.admission_id = c.admission_id
                       AND r.register_status <> 3 ORDER BY r.id DESC LIMIT 1) AS registerNo,
                   (SELECT r.register_status FROM hn_biz_his.biz_death_registration r
                     WHERE r.del_flag = 0 AND r.admission_id = c.admission_id
                       AND r.register_status <> 3 ORDER BY r.id DESC LIMIT 1) AS registerStatus,
                   (SELECT COUNT(*) FROM hn_biz_his.biz_discharge d
                     WHERE d.del_flag = 0 AND d.admission_id = c.admission_id AND d.death_flag = 1) > 0 AS deathDischarged
              FROM hn_biz_his.biz_death_certificate c
              LEFT JOIN hn_biz_his.biz_admission a ON a.admission_id = c.admission_id
              LEFT JOIN hn_biz_his.biz_patient p ON p.id = c.patient_id
             WHERE c.del_flag = 0 AND c.id = #{id}
            """)
    Map<String, Object> deathCertDetail(@Param("id") Long id);

    /** 死因链（Ⅰ/Ⅱ部分按 part、seq_no 正序）。 */
    @Select("""
            SELECT id, cert_id, part, seq_no, icd_code, icd_name, interval_text
              FROM hn_biz_his.biz_death_certificate_cause
             WHERE cert_id = #{certId}
             ORDER BY part ASC, seq_no ASC
            """)
    List<Map<String, Object>> deathCertCauses(@Param("certId") Long certId);

    // ───────── ICU 床位看板（/patient/icu/bedBoard、/patient/icu/stay/admissions）─────────

    /** ICU 床位一览（含在科患者与最近一次监护读数，口径同 BizIcuStayMapper#selectBedBoard）。 */
    @Select("""
            <script>
            SELECT b.bed_id, b.bed_no, b.ward_id, w.ward_name, b.bed_type, b.bed_status,
                   s.id AS stay_id, s.stay_no, s.patient_id, s.patient_no, s.patient_name,
                   s.care_level, s.in_time, s.in_gcs, s.monitor_count,
                   lm.record_time AS last_monitor_time, lm.sbp AS last_sbp, lm.dbp AS last_dbp,
                   lm.pulse AS last_pulse, lm.spo2 AS last_spo2, lm.temperature AS last_temperature,
                   lm.gcs_total AS last_gcs_total
              FROM hn_biz_his.sys_bed b
              LEFT JOIN hn_biz_his.sys_ward w ON w.ward_id = b.ward_id
              LEFT JOIN hn_biz_his.biz_icu_stay s ON s.bed_id = b.bed_id AND s.del_flag = 0 AND s.status = 1
              LEFT JOIN hn_biz_his.biz_icu_monitor lm
                     ON lm.id = (SELECT m2.id FROM hn_biz_his.biz_icu_monitor m2
                                  WHERE m2.del_flag = 0 AND m2.stay_id = s.id
                                  ORDER BY m2.record_time DESC, m2.id DESC LIMIT 1)
             WHERE b.del_flag = 0 AND b.bed_type = 'ICU'
            <if test="wardId != null"> AND b.ward_id = #{wardId}</if>
             ORDER BY b.ward_id ASC, b.bed_no ASC
            </script>
            """)
    List<Map<String, Object>> icuBedBoard(@Param("wardId") Long wardId);

    /** 可入科候选（在院且无在科记录，口径同 BizIcuStayMapper#selectAdmissionCandidates）。 */
    @Select("""
            <script>
            SELECT a.admission_id, a.admission_no, a.patient_id, p.patient_no, p.patient_name,
                   p.gender, p.age, a.dept_id, a.diagnosis, a.admit_way, a.admit_time,
                   (SELECT d.dept_name FROM hn_biz_his.sys_department d WHERE d.id = a.dept_id) AS dept_name,
                   (SELECT b.bed_no FROM hn_biz_his.sys_bed b WHERE b.bed_id = a.bed_id AND b.del_flag = 0) AS bed_no
              FROM hn_biz_his.biz_admission a
              JOIN hn_biz_his.biz_patient p ON p.id = a.patient_id AND p.del_flag = 0
             WHERE a.del_flag = 0 AND a.admit_status = 1
               AND NOT EXISTS (SELECT 1 FROM hn_biz_his.biz_icu_stay s
                                WHERE s.del_flag = 0 AND s.status = 1 AND s.admission_id = a.admission_id)
            <if test="keyword != null">
              AND (p.patient_name LIKE CONCAT('%', #{keyword}, '%')
                OR p.patient_no LIKE CONCAT('%', #{keyword}, '%')
                OR a.admission_no LIKE CONCAT('%', #{keyword}, '%'))
            </if>
            <if test="deptId != null"> AND a.dept_id = #{deptId}</if>
             ORDER BY a.admit_time DESC
             LIMIT #{limit}
            </script>
            """)
    List<Map<String, Object>> icuAdmissionCandidates(@Param("keyword") String keyword,
                                                     @Param("deptId") Long deptId,
                                                     @Param("limit") int limit);

    // ───────── 医技检查记录/报告（心电、放射详情）─────────

    /** 检查记录行（心电/放射详情共用的记录头）。 */
    @Select("""
            SELECT r.* FROM hn_biz_his.biz_inspection_record r
             WHERE r.del_flag = 0 AND r.id = #{recordId}
            """)
    Map<String, Object> inspectionRecord(@Param("recordId") Long recordId);

    /** 某检查记录的最新报告（reportType：1-检查报告 2-检验报告）。 */
    @Select("""
            SELECT p.* FROM hn_biz_his.biz_report p
             WHERE p.del_flag = 0 AND p.record_id = #{recordId} AND p.report_type = #{reportType}
             ORDER BY p.id DESC LIMIT 1
            """)
    Map<String, Object> inspectionReport(@Param("recordId") Long recordId,
                                         @Param("reportType") int reportType);

    // ───────── 住院手术申请（/patient/inpatient/operationApply/listByAdmission）─────────

    /** 某次住院的全部手术申请（出院闸门看台次状态与计划时段）。 */
    @Select("""
            SELECT * FROM hn_biz_his.biz_operation_apply
             WHERE del_flag = 0 AND admission_id = #{admissionId}
             ORDER BY apply_time DESC, id DESC
            """)
    List<Map<String, Object>> operationApplies(@Param("admissionId") Long admissionId);

    // ───────── 住院医嘱分页（/patient/inpatient/order/listPage）─────────

    /**
     * 医嘱分页行（口径同 BizInpatientOrderMapper#selectOrderPage：按 admission 取全量医嘱 + 今日已执行/待执行计数）。
     *
     * <p>注意<b>不接管</b> {@code /patient/inpatient/order/execPendingList}：它在 HIS 侧先
     * backfillTodayPlans 把当天计划落成执行单（写副作用），库直读会把这条链路掐断。
     */
    @Select("""
            <script>
            SELECT o.*,
                   (SELECT COUNT(*) FROM hn_biz_his.biz_inpatient_order_exec e
                     WHERE e.del_flag = 0 AND e.order_id = o.id AND e.exec_status IN (2, 3)
                       AND e.plan_date = CURDATE()) AS todayExecCount,
                   (SELECT COUNT(*) FROM hn_biz_his.biz_inpatient_order_exec e
                     WHERE e.del_flag = 0 AND e.order_id = o.id AND e.exec_status = 1) AS pendingExecCount
              FROM hn_biz_his.biz_inpatient_order o
             WHERE o.del_flag = 0
            <if test="admissionId != null"> AND o.admission_id = #{admissionId}</if>
            <if test="patientId != null"> AND o.patient_id = #{patientId}</if>
            <if test="orderType != null"> AND o.order_type = #{orderType}</if>
            <if test="orderStatus != null"> AND o.order_status = #{orderStatus}</if>
            <if test="orderClass != null"> AND o.order_class = #{orderClass}</if>
            <if test="orderGroup != null"> AND o.order_group = #{orderGroup}</if>
            <if test="keyword != null">
              AND (o.item_name LIKE CONCAT('%', #{keyword}, '%') OR o.order_no LIKE CONCAT('%', #{keyword}, '%'))
            </if>
            <if test="pendingVerifyOnly != null and pendingVerifyOnly == 1"> AND o.order_status = 1</if>
             ORDER BY o.order_status ASC, o.order_time DESC, o.id DESC
             LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> inpatientOrders(@Param("admissionId") Long admissionId,
                                             @Param("patientId") Long patientId,
                                             @Param("orderType") Integer orderType,
                                             @Param("orderStatus") Integer orderStatus,
                                             @Param("orderClass") Integer orderClass,
                                             @Param("orderGroup") String orderGroup,
                                             @Param("keyword") String keyword,
                                             @Param("pendingVerifyOnly") Integer pendingVerifyOnly,
                                             @Param("offset") int offset,
                                             @Param("size") int size);

    /** 医嘱分页总数（与上面同条件）。 */
    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_inpatient_order o
             WHERE o.del_flag = 0
            <if test="admissionId != null"> AND o.admission_id = #{admissionId}</if>
            <if test="patientId != null"> AND o.patient_id = #{patientId}</if>
            <if test="orderType != null"> AND o.order_type = #{orderType}</if>
            <if test="orderStatus != null"> AND o.order_status = #{orderStatus}</if>
            <if test="orderClass != null"> AND o.order_class = #{orderClass}</if>
            <if test="orderGroup != null"> AND o.order_group = #{orderGroup}</if>
            <if test="keyword != null">
              AND (o.item_name LIKE CONCAT('%', #{keyword}, '%') OR o.order_no LIKE CONCAT('%', #{keyword}, '%'))
            </if>
            <if test="pendingVerifyOnly != null and pendingVerifyOnly == 1"> AND o.order_status = 1</if>
            </script>
            """)
    long inpatientOrderCount(@Param("admissionId") Long admissionId,
                             @Param("patientId") Long patientId,
                             @Param("orderType") Integer orderType,
                             @Param("orderStatus") Integer orderStatus,
                             @Param("orderClass") Integer orderClass,
                             @Param("orderGroup") String orderGroup,
                             @Param("keyword") String keyword,
                             @Param("pendingVerifyOnly") Integer pendingVerifyOnly);

    // ───────── 收费台待结算费用（/charge/settlementBill/listPendingFees）─────────

    /** 待结算记账行（fee_status = 1，口径同 FeeRecordServiceImpl#listPending）。 */
    @Select("""
            SELECT r.* FROM hn_biz_his.biz_fee_record r
             WHERE r.del_flag = 0 AND r.fee_status = 1
               AND r.encounter_type = #{encounterType} AND r.encounter_id = #{encounterId}
             ORDER BY r.id ASC
            """)
    List<Map<String, Object>> pendingFeeRecords(@Param("encounterType") Integer encounterType,
                                                @Param("encounterId") Long encounterId);

    /** 未收讫账单的应缴差额合计（应付 - 已收，bill_status 1/2）。 */
    @Select("""
            SELECT IFNULL(SUM(b.payable_amount - b.paid_amount), 0)
              FROM hn_biz_his.biz_settlement_bill b
             WHERE b.del_flag = 0 AND b.bill_status IN (1, 2)
               AND b.encounter_type = #{encounterType} AND b.encounter_id = #{encounterId}
            """)
    BigDecimal unpaidBillGap(@Param("encounterType") Integer encounterType,
                             @Param("encounterId") Long encounterId);

    // ───────── 系统类目录/详情/我的消息（/system/*）─────────

    /** 诊断目录下拉（/system/icd10/selectList）：启用码，贯标码排前。 */
    @Select("""
            SELECT id, icd_code, icd_name, icd_category, code_std, status
              FROM hn_biz_his.sys_icd10
             WHERE del_flag = 0 AND status = 1
               AND (#{keyword} IS NULL OR icd_name LIKE CONCAT('%', #{keyword}, '%')
                    OR icd_code LIKE CONCAT('%', #{keyword}, '%'))
             ORDER BY code_std DESC, sort_order, id
             LIMIT #{limit}
            """)
    List<Map<String, Object>> icd10SelectList(@Param("keyword") String keyword,
                                              @Param("limit") int limit);

    /** 值班类型（/system/dutyType/list），可管标记由调用侧按当前科室算。 */
    @Select("""
            SELECT t.id, t.type_code, t.type_name, t.manage_dept_id, t.manage_dept_name,
                   t.required_staff_type, t.required_roles, t.leader_layer, t.sort_no, t.status, t.remark
              FROM hn_biz_his.biz_duty_type t
             WHERE t.del_flag = 0
             ORDER BY t.sort_no, t.id
            """)
    List<Map<String, Object>> dutyTypes();

    /** 值班点位下拉（/system/dutyPost/selectList），班次时间由 shift 带出。 */
    @Select("""
            SELECT p.id, p.post_code, p.post_name, p.duty_type_id, p.duty_scope, p.org_type, p.org_id,
                   p.role_type, p.duty_level, p.attend_mode, p.shift_id, p.required_staff_type, p.phone,
                   p.sort_no, p.status,
                   s.shift_name, s.start_time, s.end_time
              FROM hn_biz_his.biz_duty_post p
              LEFT JOIN hn_biz_his.biz_shift s ON s.id = p.shift_id AND s.del_flag = 0
             WHERE p.del_flag = 0 AND p.status = 1
               AND (#{dutyTypeId} IS NULL OR p.duty_type_id = #{dutyTypeId})
               AND (#{dutyScope} IS NULL OR p.duty_scope = #{dutyScope})
               AND (#{orgType} IS NULL OR p.org_type = #{orgType})
               AND (#{orgId} IS NULL OR p.org_id = #{orgId})
             ORDER BY p.sort_no, p.id
            """)
    List<Map<String, Object>> dutyPosts(@Param("dutyTypeId") Long dutyTypeId,
                                        @Param("dutyScope") Integer dutyScope,
                                        @Param("orgType") Integer orgType,
                                        @Param("orgId") Long orgId);

    /** 科室扁平表（/system/department/tree 的原料，树由调用侧拼）。 */
    @Select("""
            SELECT id, parent_id, dept_code, dept_name, display_name, dept_type, node_type,
                   sort_order, dept_icon, is_open, status
              FROM hn_biz_his.sys_department
             WHERE del_flag = 0
             ORDER BY sort_order, id
            """)
    List<Map<String, Object>> departments();

    /** 员工单行（/system/employee/getById）。 */
    @Select("""
            SELECT id, emp_code, emp_name, emp_type, gender, birth_date, hire_date, phone, email,
                   dept_id, dept_name, ward_id, group_id, title, specialty, education, avatar,
                   is_expert, is_registered, is_fixed, expert_price, status, employment_status,
                   leave_date, leave_reason, remark
              FROM hn_biz_his.sys_employee
             WHERE id = #{id} AND del_flag = 0
            """)
    Map<String, Object> employeeById(@Param("id") Long id);

    /** 账号单行（/system/user/getById），不取 password。 */
    @Select("""
            SELECT id, user_name, real_name, emp_id, user_type, patient_id, status,
                   last_login_time, last_login_ip, login_count, remark
              FROM hn_biz_his.sys_user
             WHERE id = #{id} AND del_flag = 0
            """)
    Map<String, Object> userById(@Param("id") Long id);

    /** 账号 → 员工 id（消息接收人按 employeeId 收，JWT 里只有 userId）。 */
    @Select("""
            SELECT emp_id FROM hn_biz_his.sys_user WHERE id = #{userId} AND del_flag = 0
            """)
    Long employeeIdOfUser(@Param("userId") Long userId);

    /** 员工角色码（判定值班类型可管：admin 角色或本归口科室）。 */
    @Select("""
            SELECT r.role_code
              FROM hn_biz_his.sys_employee_post p
              JOIN hn_biz_his.sys_role r ON r.id = p.role_id AND r.del_flag = 0
             WHERE p.employee_id = #{empId}
            """)
    List<String> employeeRoleCodes(@Param("empId") Long empId);

    /** 仿真门诊花名册：可出诊医生一行一位（口径同 SimRosterMapper#listDoctorClinics）。 */
    @Select("""
            SELECT p.dept_id AS deptId, d.dept_name AS deptName,
                   p.employee_id AS doctorId, e.emp_name AS doctorName, u.user_name AS username,
                   r.id AS roomId, r.name AS roomName
              FROM hn_biz_his.sys_employee_post p
              JOIN hn_biz_his.sys_user u ON u.emp_id = p.employee_id AND u.status = 1 AND u.del_flag = 0
              JOIN hn_biz_his.sys_employee e ON e.id = p.employee_id AND e.status = 1 AND e.del_flag = 0
                   AND e.employment_status = 1
              JOIN hn_biz_his.sys_role ro ON ro.id = p.role_id AND ro.role_code = '10013'
              JOIN hn_biz_his.sys_department d ON d.id = p.dept_id AND d.node_type = '2' AND d.status = 1
                   AND d.del_flag = 0 AND FIND_IN_SET('1', d.dept_type)
              LEFT JOIN hn_biz_his.sys_clinic_room r ON r.id = (
                   SELECT r2.id FROM hn_biz_his.sys_clinic_room r2
                    WHERE r2.dept_id = p.dept_id AND r2.status = 1 AND r2.del_flag = 0
                    ORDER BY r2.id LIMIT 1)
             WHERE e.dept_id = p.dept_id
             ORDER BY p.dept_id, p.employee_id
            """)
    List<Map<String, Object>> clinicRosterDoctors();

    /** 仿真门诊花名册：各科门诊分诊护士登录账号（同 SimRosterMapper#listTriage）。 */
    @Select("""
            SELECT p.dept_id AS deptId, u.user_name AS triageUsername
              FROM hn_biz_his.sys_employee_post p
              JOIN hn_biz_his.sys_user u ON u.emp_id = p.employee_id AND u.status = 1 AND u.del_flag = 0
              JOIN hn_biz_his.sys_role ro ON ro.id = p.role_id AND ro.role_code = '10020'
             ORDER BY p.dept_id, p.employee_id
            """)
    List<Map<String, Object>> clinicRosterTriage();

    /** 「发给我」的消息分页（/system/message/listPage），排序口径同 SysMessageServiceImpl。 */
    @Select("""
            SELECT message_id, message_no, channel, receiver_id, receiver_name, title, content,
                   biz_type, biz_id, severity, payload, handle_status, send_status, send_time,
                   read_status, read_time, create_time
              FROM hn_biz_his.sys_message
             WHERE receiver_id = #{receiverId} AND send_status = 1
               AND (#{readStatus} IS NULL OR read_status = #{readStatus})
               AND (#{handleStatus} IS NULL OR handle_status = #{handleStatus})
               AND (#{bizType} IS NULL OR biz_type = #{bizType})
               AND (#{keyword} IS NULL OR title LIKE CONCAT('%', #{keyword}, '%')
                    OR content LIKE CONCAT('%', #{keyword}, '%'))
             ORDER BY FIELD(severity, 'urgent', 'warning', 'info'), send_time DESC, message_id DESC
             LIMIT #{offset}, #{size}
            """)
    List<Map<String, Object>> messages(@Param("receiverId") Long receiverId,
                                       @Param("readStatus") Integer readStatus,
                                       @Param("handleStatus") Integer handleStatus,
                                       @Param("bizType") String bizType,
                                       @Param("keyword") String keyword,
                                       @Param("offset") int offset,
                                       @Param("size") int size);

    /** 同条件总数。 */
    @Select("""
            SELECT COUNT(*) FROM hn_biz_his.sys_message
             WHERE receiver_id = #{receiverId} AND send_status = 1
               AND (#{readStatus} IS NULL OR read_status = #{readStatus})
               AND (#{handleStatus} IS NULL OR handle_status = #{handleStatus})
               AND (#{bizType} IS NULL OR biz_type = #{bizType})
               AND (#{keyword} IS NULL OR title LIKE CONCAT('%', #{keyword}, '%')
                    OR content LIKE CONCAT('%', #{keyword}, '%'))
            """)
    long messageCount(@Param("receiverId") Long receiverId,
                      @Param("readStatus") Integer readStatus,
                      @Param("handleStatus") Integer handleStatus,
                      @Param("bizType") String bizType,
                      @Param("keyword") String keyword);

    // ───────── 患者调档 / 耗材字典 / 药品批次库存 ─────────

    /** 按身份证调既有档案（/patient/matchByIdCard），一人一档取最新一条。 */
    @Select("""
            SELECT id, patient_no, patient_name, gender, age, phone, create_time, last_visit_time
              FROM hn_biz_his.biz_patient
             WHERE id_card = #{idCard} AND del_flag = 0
             ORDER BY id DESC LIMIT 1
            """)
    Map<String, Object> patientByIdCard(@Param("idCard") String idCard);

    /** 启用耗材下拉（/supplies/consumable/selectList）。 */
    @Select("""
            SELECT id, consumable_code, consumable_name, category, specification, unit, manufacturer,
                   retail_price, is_high_value, reg_cert_no, status
              FROM hn_biz_his.sys_consumable
             WHERE del_flag = 0 AND status = 1
             ORDER BY consumable_code, id
            """)
    List<Map<String, Object>> consumableSelectList();

    /** 药品批次库存单条（/pharmacy/getStockById），带出药品名/规格/零售价。 */
    @Select("""
            SELECT s.id, s.drug_id, s.batch_no, s.production_date, s.expiry_date, s.quantity,
                   s.locked_quantity, s.available_quantity, s.cost_price, s.total_amount, s.location,
                   s.stock_room, s.supplier, s.supplier_id, s.stock_status,
                   d.drug_name, d.drug_code, d.specification, d.unit, d.manufacturer, d.retail_price
              FROM hn_biz_his.biz_drug_stock s
              LEFT JOIN hn_biz_his.sys_drug d ON d.id = s.drug_id
             WHERE s.id = #{stockId} AND s.del_flag = 0
            """)
    Map<String, Object> drugStock(@Param("stockId") Long stockId);

    // ───────── 住院文书 + 门诊病历详情 ─────────

    /** 住院文书分页（/patient/inpatient/record/listPage），列表行不带长文本。 */
    @Select("""
            SELECT id, record_no, admission_id, patient_id, patient_no, patient_name, gender, age,
                   dept_id, dept_name, ward_id, ward_name, bed_no, record_type, record_title, record_time,
                   record_status, sign_status, doctor_id, doctor_name, submit_time, archive_time, create_time
              FROM hn_biz_his.biz_inpatient_record
             WHERE del_flag = 0 AND admission_id = #{admissionId}
               AND (#{recordType} IS NULL OR record_type = #{recordType})
               AND (#{recordStatus} IS NULL OR record_status = #{recordStatus})
             ORDER BY id DESC
             LIMIT #{offset}, #{size}
            """)
    List<Map<String, Object>> inpatientRecords(@Param("admissionId") Long admissionId,
                                               @Param("recordType") Integer recordType,
                                               @Param("recordStatus") Integer recordStatus,
                                               @Param("offset") int offset,
                                               @Param("size") int size);

    /** 同条件总数。 */
    @Select("""
            SELECT COUNT(*) FROM hn_biz_his.biz_inpatient_record
             WHERE del_flag = 0 AND admission_id = #{admissionId}
               AND (#{recordType} IS NULL OR record_type = #{recordType})
               AND (#{recordStatus} IS NULL OR record_status = #{recordStatus})
            """)
    long inpatientRecordCount(@Param("admissionId") Long admissionId,
                              @Param("recordType") Integer recordType,
                              @Param("recordStatus") Integer recordStatus);

    /** 住院文书详情（全字段，仿真按原样回填再保存）。 */
    @Select("SELECT * FROM hn_biz_his.biz_inpatient_record WHERE id = #{id} AND del_flag = 0")
    Map<String, Object> inpatientRecord(@Param("id") Long id);

    /** 门诊病历头（/emr/getRecordDetailById 的 data.record）。 */
    @Select("SELECT * FROM hn_biz_his.biz_medical_record WHERE id = #{recordId} AND del_flag = 0")
    Map<String, Object> medicalRecord(@Param("recordId") Long recordId);

    /** 门诊病历下的处方（data.prescriptions）。 */
    @Select("""
            SELECT * FROM hn_biz_his.biz_prescription
             WHERE del_flag = 0 AND record_id = #{recordId}
             ORDER BY id
            """)
    List<Map<String, Object>> prescriptionsByRecord(@Param("recordId") Long recordId);

    /** 门诊病历下的检查申请（data.inspectionApplies）。 */
    @Select("""
            SELECT * FROM hn_biz_his.biz_inspection_apply
             WHERE del_flag = 0 AND record_id = #{recordId}
             ORDER BY id
            """)
    List<Map<String, Object>> inspectionAppliesByRecord(@Param("recordId") Long recordId);

    /** 门诊病历下的检验申请（data.laboratoryApplies）。 */
    @Select("""
            SELECT * FROM hn_biz_his.biz_laboratory_apply
             WHERE del_flag = 0 AND record_id = #{recordId}
             ORDER BY id
            """)
    List<Map<String, Object>> laboratoryAppliesByRecord(@Param("recordId") Long recordId);

    // ───────── 日间手术/出院带药/慢病目录/护理班次 ─────────

    /** 日间手术术式下拉（/patient/daySurgery/itemSelectList）：只给启用术式。 */
    @Select("""
            SELECT i.* FROM hn_biz_his.biz_day_surgery_item i
             WHERE i.del_flag = 0 AND i.status = 1
               AND (#{deptId} IS NULL OR i.dept_id = #{deptId}
                    OR i.dept_id IN (SELECT d.id FROM hn_biz_his.sys_department d
                                      WHERE d.parent_id = #{deptId} AND d.del_flag = 0))
             ORDER BY i.item_code ASC
            """)
    List<Map<String, Object>> daySurgeryItems(@Param("deptId") Long deptId);

    /** 出院带药清单（/patient/dischargeDrug/selectList）。 */
    @Select("""
            SELECT * FROM hn_biz_his.biz_discharge_drug
             WHERE del_flag = 0 AND admission_id = #{admissionId}
             ORDER BY id DESC
            """)
    List<Map<String, Object>> dischargeDrugs(@Param("admissionId") Long admissionId);

    /** 门诊慢特病病种目录（/charge/ybChronic/catalogSelectList）：启用且非核验占位病种。 */
    @Select("""
            SELECT id, disease_code, disease_name, disease_type, icd_code, default_valid_months, status
              FROM hn_biz_his.biz_yb_chronic_catalog
             WHERE del_flag = 0 AND status = 1 AND disease_code NOT LIKE 'VFY%'
             ORDER BY disease_type, disease_code
            """)
    List<Map<String, Object>> chronicCatalogSelectList();

    /** 护理班次下拉（/nursing/schedule/nursingShifts）：use_scope=2 且启用。 */
    @Select("""
            SELECT s.id AS shiftId, s.shift_name AS shiftName, s.start_time AS startTime,
                   s.end_time AS endTime, s.duration_minutes AS durationMinutes
              FROM hn_biz_his.biz_shift s
             WHERE s.del_flag = 0 AND s.status = 1 AND s.use_scope = 2
             ORDER BY s.start_time, s.id
            """)
    List<Map<String, Object>> nursingShifts();

    // ───────── 死亡证明快照 / 死亡登记底稿 / 手术登记计数 ─────────

    /** 死亡证明「患者一般项目快照」（/patient/death/cert/admissionBase），口径同 BizDeathCertificateMapper。 */
    @Select("""
            SELECT a.admission_id   AS admissionId,
                   a.admission_no   AS admissionNo,
                   a.patient_id     AS patientId,
                   p.patient_no     AS patientNo,
                   p.patient_name   AS patientName,
                   p.gender         AS gender,
                   p.nation         AS nation,
                   p.birth_date     AS birthDate,
                   p.id_card        AS idCard,
                   p.occupation     AS occupation,
                   p.marital_status AS maritalStatus,
                   a.admit_status   AS admitStatus,
                   a.admit_time     AS admitTime,
                   a.diagnosis      AS diagnosis,
                   COALESCE(s.dept_id, a.dept_id)                 AS deptId,
                   COALESCE(s.dept_name,
                            (SELECT d.dept_name FROM hn_biz_his.sys_department d WHERE d.id = a.dept_id)) AS deptName,
                   COALESCE(s.ward_name,
                            (SELECT w.ward_name FROM hn_biz_his.sys_ward w WHERE w.ward_id = a.ward_id))   AS wardName,
                   s.bed_no                                       AS bedNo,
                   d.discharge_time                               AS dischargeTime,
                   (SELECT COUNT(*) FROM hn_biz_his.biz_death_certificate c2
                     WHERE c2.del_flag = 0 AND c2.cert_status <> 4
                       AND c2.admission_id = a.admission_id) > 0  AS hasActiveCert
              FROM hn_biz_his.biz_admission a
              JOIN hn_biz_his.biz_patient p ON p.id = a.patient_id AND p.del_flag = 0
              LEFT JOIN hn_biz_his.biz_inpatient_summary s ON s.admission_id = a.admission_id AND s.del_flag = 0
              LEFT JOIN hn_biz_his.biz_discharge d ON d.del_flag = 0 AND d.death_flag = 1
                   AND d.admission_id = a.admission_id
             WHERE a.del_flag = 0 AND a.admission_id = #{admissionId}
             ORDER BY d.discharge_id DESC LIMIT 1
            """)
    Map<String, Object> deathPatientSnapshot(@Param("admissionId") Long admissionId);

    /** 死亡登记底稿（/patient/death/register/base），口径同 BizDeathRegistrationMapper。 */
    @Select("""
            SELECT a.admission_id  AS admissionId,
                   a.admission_no  AS admissionNo,
                   a.patient_id    AS patientId,
                   p.patient_name  AS patientName,
                   COALESCE(d.discharge_time, a.discharge_time) AS deathTime,
                   COALESCE(s.dept_id, a.dept_id)               AS deathDeptId,
                   COALESCE(s.dept_name,
                            (SELECT dn.dept_name FROM hn_biz_his.sys_department dn WHERE dn.id = a.dept_id)) AS deathDeptName,
                   s.bed_no                                     AS deathBedNo,
                   d.discharge_id IS NOT NULL                   AS deathDischarged,
                   c.id                                         AS certId,
                   c.cert_no                                    AS certNo,
                   c.cert_status                                AS certStatus,
                   c.clinical_diagnosis                         AS clinicalDiagnosis,
                   c.underlying_icd_code                        AS underlyingIcdCode,
                   c.underlying_icd_name                        AS underlyingIcdName
              FROM hn_biz_his.biz_admission a
              JOIN hn_biz_his.biz_patient p ON p.id = a.patient_id AND p.del_flag = 0
              LEFT JOIN hn_biz_his.biz_inpatient_summary s ON s.admission_id = a.admission_id AND s.del_flag = 0
              LEFT JOIN hn_biz_his.biz_discharge d ON d.discharge_id = (
                     SELECT d2.discharge_id FROM hn_biz_his.biz_discharge d2
                      WHERE d2.del_flag = 0 AND d2.death_flag = 1 AND d2.admission_id = a.admission_id
                      ORDER BY d2.discharge_id DESC LIMIT 1)
              LEFT JOIN hn_biz_his.biz_death_certificate c ON c.id = (
                     SELECT c2.id FROM hn_biz_his.biz_death_certificate c2
                      WHERE c2.del_flag = 0 AND c2.cert_status <> 4 AND c2.admission_id = a.admission_id
                      ORDER BY c2.id DESC LIMIT 1)
             WHERE a.del_flag = 0 AND a.admission_id = #{admissionId}
            """)
    Map<String, Object> deathRegisterBase(@Param("admissionId") Long admissionId);

    /** 手术登记计数（/patient/inpatient/operationCount/getByApply）。 */
    @Select("""
            SELECT * FROM hn_biz_his.biz_operation_count
             WHERE del_flag = 0 AND apply_id = #{applyId}
             ORDER BY id DESC LIMIT 1
            """)
    Map<String, Object> operationCountByApply(@Param("applyId") Long applyId);

    /**
     * 器械清点明细（/patient/inpatient/operationCount/getByApply 的 items）。
     *
     * <p>照抄 BizOperationCountItemMapper#selectByCount 的口径：同一张单、同一排序、只取未删行。
     * 收台前要把术前/关体前/关体后三轮按明细逐项登记数量，明细为空就签不了轮次——这里不能给空数组。
     */
    @Select("""
            SELECT * FROM hn_biz_his.biz_operation_count_item
             WHERE del_flag = 0 AND count_id = #{countId}
             ORDER BY seq_no ASC, id ASC
            """)
    List<Map<String, Object>> operationCountItems(@Param("countId") Long countId);

    /**
     * 共享池目录（/iot/deviceRental/catalog）：照抄 EquipmentRentalCatalogServiceImpl#listRentable。
     * keyword 同时匹配编号/名称/型号/科室，排序按名称再按编号。
     */
    @Select("""
            <script>
            SELECT e.id, e.equipment_code AS equipmentCode, e.equipment_name AS equipmentName,
                   e.category, e.dept_name AS deptName, e.brand, e.model, e.status,
                   e.last_maintain_date AS lastMaintainDate
              FROM hn_biz_his.sys_equipment e
             WHERE e.rentable = 1 AND e.status = 1 AND e.del_flag = 0
             <if test="keyword != null and keyword != ''">
               AND (e.equipment_code LIKE CONCAT('%', #{keyword}, '%')
                    OR e.equipment_name LIKE CONCAT('%', #{keyword}, '%')
                    OR e.model LIKE CONCAT('%', #{keyword}, '%')
                    OR e.dept_name LIKE CONCAT('%', #{keyword}, '%'))
             </if>
             ORDER BY e.equipment_name, e.equipment_code
            </script>
            """)
    List<Map<String, Object>> rentalCatalog(@Param("keyword") String keyword);

    /**
     * 目录项挂的物联网设备（catalog 的 totalCount/availableCount 由此算）。
     * 只取两列：设备号与所属台账；定位标签（asset）不是库存，照抄 HIS 的过滤条件。
     */
    @Select("""
            SELECT d.device_no AS deviceNo, d.equipment_id AS equipmentId
              FROM hn_biz_his.biz_iot_device d
             WHERE d.del_flag = 0 AND d.enabled = 1 AND d.device_type <> 'asset'
               AND d.equipment_id IS NOT NULL
            """)
    List<Map<String, Object>> iotDevicesWithEquipment();

    /** 在用的患者绑定设备号（biz_iot_device_bind，bind_status=1）。 */
    @Select("SELECT d.device_no FROM hn_biz_his.biz_iot_device_bind d"
            + " WHERE d.del_flag = 0 AND d.bind_status = 1")
    List<String> activeBindDeviceNos();

    /** 已借出未还的设备号（biz_device_rental_item，status=2 使用中）。 */
    @Select("SELECT i.device_no FROM hn_biz_his.biz_device_rental_item i"
            + " WHERE i.del_flag = 0 AND i.status = 2 AND i.device_no IS NOT NULL")
    List<String> activeRentalDeviceNos();

    /** 机器人站点（/iot/robotStation/options）：启用站点按楼栋→楼层→排序，同 RobotStationServiceImpl#options。 */
    @Select("""
            SELECT * FROM hn_biz_his.biz_robot_station
             WHERE enabled = 1
             ORDER BY building, floor_no, sort_order
            """)
    List<Map<String, Object>> robotStations();

    /** 车队（/iot/robotDispatch/fleet）：全院在用的机器人设备（车队无科室归属，不收口）。 */
    @Select("""
            SELECT device_no AS robotNo, device_name AS deviceName, location
              FROM hn_biz_his.biz_iot_device
             WHERE enabled = 1 AND device_type = 'robot'
             ORDER BY device_no
            """)
    List<Map<String, Object>> robotFleet();

    /** 车队挂的活跃任务：已派单(2)/配送中(3)，一台车只留一条。 */
    @Select("""
            SELECT robot_no AS robotNo, order_no AS orderNo, goods_name AS currentGoods,
                   to_station AS currentToStation, priority AS currentPriority
              FROM hn_biz_his.biz_robot_dispatch_order
             WHERE del_flag = 0 AND status IN (2, 3) AND robot_no IS NOT NULL
             ORDER BY id DESC
            """)
    List<Map<String, Object>> activeRobotOrders();

    /**
     * 换瓶待办（/iot/bagTask/list）：输液泵「余量不足/输空」未处理事件 + 在院绑定。
     * 没绑在院患者的泵不进清单（床旁没有可执行的动作），同 IotBagTaskServiceImpl#listPending。
     */
    @Select("""
            <script>
            SELECT e.id AS eventId, e.device_no AS deviceNo, e.event_code AS eventCode,
                   e.level, e.detail, e.ts,
                   e.ward_name AS wardName, e.dept_name AS deptName,
                   b.patient_id AS patientId, b.admission_id AS admissionId,
                   COALESCE(b.bed_no, e.bed_no) AS bedNo,
                   COALESCE(b.ward_id, e.ward_id) AS wardId,
                   COALESCE(b.dept_id, e.dept_id) AS deptId
              FROM hn_biz_his.biz_iot_event e
              JOIN hn_biz_his.biz_iot_device_bind b ON b.id = (
                     SELECT b2.id FROM hn_biz_his.biz_iot_device_bind b2
                      WHERE b2.device_no = e.device_no AND b2.del_flag = 0 AND b2.bind_status = 1
                        AND b2.admission_id IS NOT NULL
                      ORDER BY b2.bind_time DESC LIMIT 1)
             WHERE e.device_type = 'infusion'
               AND e.event_code IN ('NEAR_EMPTY', 'INFUSION_DONE')
               AND e.handled_flag = 0
             <if test="deptIds != null and deptIds.size() > 0">
               AND e.dept_id IN <foreach collection="deptIds" item="d" open="(" separator="," close=")">#{d}</foreach>
             </if>
             ORDER BY e.ts DESC
             LIMIT 200
            </script>
            """)
    List<Map<String, Object>> bagTasks(@Param("deptIds") List<Long> deptIds);

    /** 某科室及其全部下级科室（替换 HIS 的 deptScopeService.descendantDeptIds 递归）。 */
    @Select("""
            WITH RECURSIVE sub AS (
              SELECT d.id FROM hn_biz_his.sys_department d WHERE d.id = #{deptId} AND d.del_flag = 0
              UNION ALL
              SELECT d.id FROM hn_biz_his.sys_department d JOIN sub s ON d.parent_id = s.id WHERE d.del_flag = 0
            )
            SELECT id FROM sub
            """)
    List<Long> descendantDeptIds(@Param("deptId") Long deptId);

    /** 治疗项目下拉（/emr/treatment/item/selectList）：同 SysTreatmentItemMapper#selectOptions。 */
    @Select("""
            <script>
            SELECT i.id AS itemId, i.item_code AS itemCode, i.item_name AS itemName,
                   i.item_type AS itemType, i.station_kind AS stationKind, i.price, i.duration,
                   i.usage_method AS usageMethod, i.status,
                   i.dept_id AS execDeptId, d.dept_name AS execDeptName
              FROM hn_biz_his.sys_treatment_item i
              LEFT JOIN hn_biz_his.sys_department d ON d.id = i.dept_id AND d.del_flag = 0
             WHERE i.del_flag = 0 AND i.status = 1
             <if test="stationKind != null">AND i.station_kind = #{stationKind}</if>
             <if test="kw != null and kw != ''">
               AND (i.item_name LIKE CONCAT('%', #{kw}, '%') OR i.item_code LIKE CONCAT('%', #{kw}, '%'))
             </if>
             ORDER BY i.item_type, i.item_code LIMIT #{limit}
            </script>
            """)
    List<Map<String, Object>> treatmentItemOptions(@Param("kw") String kw, @Param("limit") int limit,
                                                  @Param("stationKind") Integer stationKind);

    /** 医保目录类别对照（诊疗 2 优先、账单 6 兜底），同 YbMappingServiceImpl#matchByItemCodes。 */
    @Select("""
            <script>
            SELECT m.item_type AS itemType, m.item_code AS itemCode, c.insurance_level AS insuranceLevel
              FROM hn_biz_his.biz_yb_mapping m
              LEFT JOIN hn_biz_his.biz_yb_catalog c ON c.id = m.catalog_id
             WHERE m.del_flag = 0 AND m.item_code IN
            <foreach collection="itemCodes" item="code" open="(" separator="," close=")">#{code}</foreach>
            </script>
            """)
    List<Map<String, Object>> ybMappingByItemCodes(@Param("itemCodes") List<String> itemCodes);

    /** 字典项（sys_dict_data），取某类型下的码值→文案。 */
    @Select("SELECT d.dict_value AS dictValue, d.dict_label AS dictLabel FROM hn_biz_his.sys_dict_data d"
            + " WHERE d.dict_type = #{typeCode} AND d.del_flag = 0")
    List<Map<String, Object>> dictData(@Param("typeCode") String typeCode);

    /** 设备借用单头（/iot/deviceRental/getDetailById）。 */
    @Select("SELECT * FROM hn_biz_his.biz_device_rental_order WHERE del_flag = 0 AND id = #{id}")
    Map<String, Object> deviceRentalOrder(@Param("id") Long id);

    /** 借用单明细行，按 id 升序（同 IotDeviceRentalServiceImpl#itemsOf）。 */
    @Select("SELECT * FROM hn_biz_his.biz_device_rental_item WHERE del_flag = 0 AND order_id = #{orderId}"
            + " ORDER BY id")
    List<Map<String, Object>> deviceRentalItems(@Param("orderId") Long orderId);

    /** 治疗申请单头（/emr/treatment/getDetailById）。 */
    @Select("SELECT * FROM hn_biz_his.biz_treatment_apply WHERE apply_id = #{applyId}")
    Map<String, Object> treatmentApply(@Param("applyId") Long applyId);

    /** 输液座位（按区域、座位号）。 */
    @Select("SELECT * FROM hn_biz_his.biz_infusion_seat WHERE del_flag = 0 ORDER BY area, seat_no")
    List<Map<String, Object>> infusionSeats();

    /** 占座中的输液单（待皮试/待输注/输液中）。 */
    @Select("""
            <script>
            SELECT seat_id, id, patient_name, status FROM hn_biz_his.biz_outp_infusion
             WHERE del_flag = 0 AND status IN (1, 2, 3)
               AND seat_id IN <foreach collection="seatIds" item="s" open="(" separator="," close=")">#{s}</foreach>
            </script>
            """)
    List<Map<String, Object>> occupyingInfusions(@Param("seatIds") List<Long> seatIds);

    /** 今日输液单按状态计数（看板五档）。 */
    @Select("SELECT status, COUNT(*) AS cnt FROM hn_biz_his.biz_outp_infusion"
            + " WHERE del_flag = 0 AND DATE(create_time) = CURDATE() GROUP BY status")
    List<Map<String, Object>> todayInfusionStatusCounts();

    /**
     * 待接单处方头：已缴费、处方已提交/已审核/已发药，就诊日含昨天（跨零点还等着打的人）。
     * 按缴费时间倒序——输液站是「刚缴完费的人马上来打」，正序会把旧的已缴未接单处方顶满窗口。
     */
    @Select("""
            <script>
            SELECT * FROM hn_biz_his.biz_prescription
             WHERE del_flag = 0 AND payment_status = 1 AND prescription_status IN (2, 3, 4)
               AND visit_date &gt;= DATE_SUB(CURDATE(), INTERVAL 1 DAY)
            <if test="keyword != null">
               AND (patient_name LIKE CONCAT('%', #{keyword}, '%')
                 OR prescription_no LIKE CONCAT('%', #{keyword}, '%')
                 OR patient_no LIKE CONCAT('%', #{keyword}, '%'))
            </if>
             ORDER BY pay_time DESC, id DESC
             LIMIT #{limit}
            </script>
            """)
    List<Map<String, Object>> pendingPrescriptions(@Param("keyword") String keyword, @Param("limit") int limit);

    /** 待接单处方的静脉明细（排除已退药 3；途径含静脉/静滴/静注/静推/泵入）。 */
    @Select("""
            <script>
            SELECT * FROM hn_biz_his.biz_prescription_detail
             WHERE del_flag = 0
               AND (detail_status IS NULL OR detail_status &lt;&gt; 3)
               AND (route LIKE '%静脉%' OR route LIKE '%静滴%' OR route LIKE '%静注%'
                    OR route LIKE '%静推%' OR route LIKE '%泵入%')
               AND prescription_id IN <foreach collection="ids" item="i" open="(" separator="," close=")">#{i}</foreach>
             ORDER BY id
            </script>
            """)
    List<Map<String, Object>> pendingPrescriptionDetails(@Param("ids") List<Long> ids);

    /** 昨天起已签到的（处方+组合组），用于从待接单里剔除。 */
    @Select("SELECT prescription_id, combo_group FROM hn_biz_his.biz_outp_infusion"
            + " WHERE del_flag = 0 AND status <> 5 AND prescription_id IS NOT NULL AND create_time >= #{since}")
    List<Map<String, Object>> signedBottles(@Param("since") LocalDateTime since);

    /**
     * 手术申请分页（同 BizOperationApplyMapper#selectApplyPage）：申请单 + 患者号 + 住院状态 + 病历号。
     * 排序照 HIS：先按状态（待排期/已排期/术前核对完成/完成/取消），再按计划开始时间。
     */
    @Select("""
            <script>
            SELECT c.*, p.patient_no, a.admit_status, r.record_no
              FROM hn_biz_his.biz_operation_apply c
              LEFT JOIN hn_biz_his.biz_patient p ON p.id = c.patient_id AND p.del_flag = 0
              LEFT JOIN hn_biz_his.biz_admission a ON a.admission_id = c.admission_id AND a.del_flag = 0
              LEFT JOIN hn_biz_his.biz_inpatient_record r ON r.id = c.record_id AND r.del_flag = 0
             WHERE c.del_flag = 0
            <if test="admissionId != null">AND c.admission_id = #{admissionId}</if>
            <if test="patientId != null">AND c.patient_id = #{patientId}</if>
            <if test="applyDeptId != null">AND c.apply_dept_id = #{applyDeptId}</if>
            <if test="surgeonId != null">AND c.surgeon_id = #{surgeonId}</if>
            <if test="anesthetistId != null">AND c.anesthetist_id = #{anesthetistId}</if>
            <if test="operationStatus != null">AND c.operation_status = #{operationStatus}</if>
            <if test="unfinishedOnly != null">AND (#{unfinishedOnly} = 0 OR c.operation_status IN (0, 1, 2))</if>
            <if test="operationRoom != null and operationRoom != &quot;&quot;">AND c.operation_room = #{operationRoom}</if>
            <if test="plannedFrom != null">AND c.planned_start_time &gt;= #{plannedFrom}</if>
            <if test="plannedTo != null">AND c.planned_start_time &lt; #{plannedTo}</if>
            <if test="keyword != null">
               AND (c.apply_no LIKE CONCAT('%', #{keyword}, '%')
                 OR c.admission_no LIKE CONCAT('%', #{keyword}, '%')
                 OR c.patient_name LIKE CONCAT('%', #{keyword}, '%')
                 OR p.patient_no LIKE CONCAT('%', #{keyword}, '%')
                 OR c.planned_operation_name LIKE CONCAT('%', #{keyword}, '%')
                 OR c.actual_operation_name LIKE CONCAT('%', #{keyword}, '%')
                 OR c.surgeon_name LIKE CONCAT('%', #{keyword}, '%'))
            </if>
            <if test="deptIds != null and deptIds.size() > 0">
              AND c.apply_dept_id IN <foreach collection="deptIds" item="d" open="(" separator="," close=")">#{d}</foreach>
            </if>
            <if test="nurseEmployeeId != null">
              AND (c.circulating_nurse_id = #{nurseEmployeeId} OR c.scrub_nurse_id = #{nurseEmployeeId})
            </if>
             ORDER BY FIELD(c.operation_status, 0, 1, 2, 3, 4),
                      c.planned_start_time IS NULL, c.planned_start_time ASC, c.id DESC
             LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<Map<String, Object>> operationApplyPage(@Param("admissionId") Long admissionId,
                                                 @Param("patientId") Long patientId,
                                                 @Param("applyDeptId") Long applyDeptId,
                                                 @Param("surgeonId") Long surgeonId,
                                                 @Param("anesthetistId") Long anesthetistId,
                                                 @Param("operationStatus") Integer operationStatus,
                                                 @Param("unfinishedOnly") Integer unfinishedOnly,
                                                 @Param("operationRoom") String operationRoom,
                                                 @Param("plannedFrom") LocalDateTime plannedFrom,
                                                 @Param("plannedTo") LocalDateTime plannedTo,
                                                 @Param("keyword") String keyword,
                                                 @Param("deptIds") List<Long> deptIds,
                                                 @Param("nurseEmployeeId") Long nurseEmployeeId,
                                                 @Param("limit") int limit, @Param("offset") int offset);

    /** 手术申请分页总数（与 operationApplyPage 同一套条件）。 */
    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_operation_apply c
              LEFT JOIN hn_biz_his.biz_patient p ON p.id = c.patient_id AND p.del_flag = 0
             WHERE c.del_flag = 0
            <if test="admissionId != null">AND c.admission_id = #{admissionId}</if>
            <if test="patientId != null">AND c.patient_id = #{patientId}</if>
            <if test="applyDeptId != null">AND c.apply_dept_id = #{applyDeptId}</if>
            <if test="surgeonId != null">AND c.surgeon_id = #{surgeonId}</if>
            <if test="anesthetistId != null">AND c.anesthetist_id = #{anesthetistId}</if>
            <if test="operationStatus != null">AND c.operation_status = #{operationStatus}</if>
            <if test="unfinishedOnly != null">AND (#{unfinishedOnly} = 0 OR c.operation_status IN (0, 1, 2))</if>
            <if test="operationRoom != null and operationRoom != &quot;&quot;">AND c.operation_room = #{operationRoom}</if>
            <if test="plannedFrom != null">AND c.planned_start_time &gt;= #{plannedFrom}</if>
            <if test="plannedTo != null">AND c.planned_start_time &lt; #{plannedTo}</if>
            <if test="keyword != null">
               AND (c.apply_no LIKE CONCAT('%', #{keyword}, '%')
                 OR c.admission_no LIKE CONCAT('%', #{keyword}, '%')
                 OR c.patient_name LIKE CONCAT('%', #{keyword}, '%')
                 OR p.patient_no LIKE CONCAT('%', #{keyword}, '%')
                 OR c.planned_operation_name LIKE CONCAT('%', #{keyword}, '%')
                 OR c.actual_operation_name LIKE CONCAT('%', #{keyword}, '%')
                 OR c.surgeon_name LIKE CONCAT('%', #{keyword}, '%'))
            </if>
            <if test="deptIds != null and deptIds.size() > 0">
              AND c.apply_dept_id IN <foreach collection="deptIds" item="d" open="(" separator="," close=")">#{d}</foreach>
            </if>
            <if test="nurseEmployeeId != null">
              AND (c.circulating_nurse_id = #{nurseEmployeeId} OR c.scrub_nurse_id = #{nurseEmployeeId})
            </if>
            </script>
            """)
    long operationApplyCount(@Param("admissionId") Long admissionId, @Param("patientId") Long patientId,
                            @Param("applyDeptId") Long applyDeptId, @Param("surgeonId") Long surgeonId,
                            @Param("anesthetistId") Long anesthetistId,
                            @Param("operationStatus") Integer operationStatus,
                            @Param("unfinishedOnly") Integer unfinishedOnly,
                            @Param("operationRoom") String operationRoom,
                            @Param("plannedFrom") LocalDateTime plannedFrom,
                            @Param("plannedTo") LocalDateTime plannedTo,
                            @Param("keyword") String keyword, @Param("deptIds") List<Long> deptIds,
                            @Param("nurseEmployeeId") Long nurseEmployeeId);

    /**
     * 待办分页：先按全表 PENDING 分页、再在 Java 侧按候选人表达式收口，
     * 口径同 FlowRuntimeServiceImpl#listMyTasks（total 是页内过滤后的条数，不是全量）。
     */
    @Select("""
            <script>
            SELECT t.*, i.started_by_user_id AS instance_started_by
              FROM hn_biz_his.biz_flow_task t
              LEFT JOIN hn_biz_his.biz_flow_instance i ON i.id = t.instance_id
             WHERE t.task_status = 'PENDING'
             <if test="keyword != null and keyword != &quot;&quot;">
               AND (t.flow_name LIKE CONCAT('%', #{keyword}, '%') OR t.node_name LIKE CONCAT('%', #{keyword}, '%'))
             </if>
             ORDER BY t.create_time DESC
             LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<Map<String, Object>> flowTaskPendingPage(@Param("keyword") String keyword,
                                                  @Param("limit") int limit,
                                                  @Param("offset") int offset);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_flow_task t
             WHERE t.task_status = 'PENDING'
             <if test="keyword != null and keyword != &quot;&quot;">
               AND (t.flow_name LIKE CONCAT('%', #{keyword}, '%') OR t.node_name LIKE CONCAT('%', #{keyword}, '%'))
             </if>
            </script>
            """)
    long flowTaskPendingCount(@Param("keyword") String keyword);

    /** 员工姓名（待办候选处理人：user: 段按员工 ID 直接取）。 */
    @Select("SELECT id, emp_name FROM hn_biz_his.sys_employee WHERE del_flag = 0 AND id = #{id}")
    Map<String, Object> employeeBriefById(@Param("id") Long id);

    /** DRG 结算默认版本（同 DrgSchemeConfig：sys_config 的 drg.default_version，未配置返回 null）。 */
    @Select("SELECT config_value FROM hn_biz_his.sys_config WHERE config_key = 'drg.default_version' LIMIT 1")
    String drgDefaultVersion();

    /**
     * DRG 可模拟首页列表（同 DrgSimMapper#summaryList）：只出主诊断已编码的首页，
     * 按版本左连测算结果（未入组时 drgCode 为空，仿真据此挑「还没分组」的）。
     */
    @Select("""
            SELECT s.id AS summary_id, s.patient_name, s.dept_name, s.discharge_time,
                   s.main_diagnosis_code, s.main_diagnosis_name, s.is_surgery,
                   r.drg_code, r.profit_amount
              FROM hn_biz_his.biz_inpatient_summary s
              LEFT JOIN hn_biz_his.biz_drg_sim_result r
                ON r.summary_id = s.id AND r.version = #{version} AND r.del_flag = 0
             WHERE s.del_flag = 0 AND s.main_diagnosis_code IS NOT NULL AND s.main_diagnosis_code <> ''
             ORDER BY s.update_time DESC, s.id DESC
             LIMIT #{limit}
            """)
    List<Map<String, Object>> drgSummaryList(@Param("limit") int limit, @Param("version") String version);

    /** 采购单头（+ 供应商名/编码，同 BizPurchaseOrderMapper#selectOrderById 的单头部分）。 */
    @Select("""
            SELECT o.*, s.supplier_name, s.supplier_code
              FROM hn_biz_his.biz_purchase_order o
              LEFT JOIN hn_biz_his.sys_supplier s ON s.supplier_id = o.supplier_id
             WHERE o.del_flag = 0 AND o.order_id = #{orderId}
            """)
    Map<String, Object> purchaseOrderById(@Param("orderId") Long orderId);

    /** 采购药品明细（联药品字典，同 BizPurchaseOrderDetailMapper#selectDetailWithDrug）。 */
    @Select("""
            SELECT dt.order_id, dt.drug_id, dr.drug_code, dr.drug_name, dr.specification, dr.unit,
                   dt.quantity, dt.unit_price, dt.amount, dt.batch_no, dt.production_date, dt.expiry_date,
                   dt.remark, dt.create_time
              FROM hn_biz_his.biz_purchase_order_detail dt
              LEFT JOIN hn_biz_his.sys_drug dr ON dr.id = dt.drug_id
             WHERE dt.del_flag = 0 AND dt.order_id = #{orderId}
             ORDER BY dt.id ASC
            """)
    List<Map<String, Object>> purchaseOrderDetails(@Param("orderId") Long orderId);

    /** 采购设备明细（设备单走另一张明细表，字段与药品对不上）。 */
    @Select("SELECT * FROM hn_biz_his.biz_purchase_order_detail_equipment"
            + " WHERE del_flag = 0 AND order_id = #{orderId} ORDER BY id ASC")
    List<Map<String, Object>> purchaseOrderEquipmentDetails(@Param("orderId") Long orderId);

    /** 患者过敏史（同 PatientHealthProfileServiceImpl#listAllergies：只按 id 倒序，不按严重程度排序）。 */
    @Select("SELECT * FROM hn_biz_his.biz_patient_allergy WHERE patient_id = #{patientId} ORDER BY id DESC")
    List<Map<String, Object>> patientAllergyByPatient(@Param("patientId") Long patientId);

    /**
     * 门诊排班明细的号源行（同 BizClinicSourceServiceImpl#listPage + convertToScheduleVO + fillShiftDisplay）：
     * 班次名与班次时段类型由 shift 覆盖，出勤状态由绑定的排班行补。
     */
    @Select("""
            <script>
            SELECT c.id, c.staff_schedule_id, c.schedule_date, c.week_day, c.dept_id, c.dept_name,
                   c.room_id, c.room_name, c.doctor_id, c.doctor_name, c.staff_type,
                   COALESCE(s.schedule_type, c.schedule_type) AS schedule_type,
                   c.start_time, c.end_time,
                   c.shift_id, s.shift_name,
                   c.total_source, c.used_source, c.available_source, c.used_appointment_source,
                   c.regist_fee, c.diagnosis_fee, c.diagnosis_tier,
                   c.is_expert, c.expert_fee, c.is_appointment, c.appointment_source,
                   c.status, c.publish_status, c.consult_status,
                   sc.duty_status
              FROM hn_biz_his.biz_clinic_source c
              LEFT JOIN hn_biz_his.biz_shift s ON s.id = c.shift_id AND s.del_flag = 0
              LEFT JOIN hn_biz_his.biz_schedule sc ON sc.id = c.staff_schedule_id AND sc.del_flag = 0
             WHERE c.del_flag = 0
             <if test="deptId != null">AND c.dept_id = #{deptId}</if>
             <if test="staffType != null">AND c.staff_type = #{staffType}</if>
             <if test="doctorId != null">AND c.doctor_id = #{doctorId}</if>
             <if test="startDate != null">AND c.schedule_date &gt;= #{startDate}</if>
             <if test="endDate != null">AND c.schedule_date &lt;= #{endDate}</if>
             ORDER BY c.schedule_date ASC, c.start_time ASC, c.doctor_id ASC, c.id ASC
            </script>
            """)
    List<Map<String, Object>> scheduleClinicRows(@Param("deptId") Long deptId,
                                                @Param("staffType") Integer staffType,
                                                @Param("doctorId") Long doctorId,
                                                @Param("startDate") LocalDate startDate,
                                                @Param("endDate") LocalDate endDate);

    /**
     * 可挂号源（同 BizClinicSourceServiceImpl#buildScheduleSelectWrapper，员工端口径）：
     * 医生岗、当日有余号、状态正常、已发布/已变更，按时段升序。
     */
    @Select("""
            <script>
            SELECT c.id, c.staff_schedule_id, c.schedule_date, c.week_day, c.dept_id, c.dept_name,
                   c.room_id, c.room_name, c.doctor_id, c.doctor_name, c.staff_type,
                   COALESCE(s.schedule_type, c.schedule_type) AS schedule_type,
                   c.start_time, c.end_time,
                   c.shift_id, s.shift_name,
                   c.total_source, c.used_source, c.available_source, c.used_appointment_source,
                   c.regist_fee, c.diagnosis_fee, c.diagnosis_tier,
                   c.is_expert, c.expert_fee, c.is_appointment, c.appointment_source,
                   c.status, c.publish_status, c.consult_status,
                   sc.duty_status
              FROM hn_biz_his.biz_clinic_source c
              LEFT JOIN hn_biz_his.biz_shift s ON s.id = c.shift_id AND s.del_flag = 0
              LEFT JOIN hn_biz_his.biz_schedule sc ON sc.id = c.staff_schedule_id AND sc.del_flag = 0
             WHERE c.del_flag = 0 AND c.staff_type = 1
               AND c.available_source &gt; 0 AND c.status = 1 AND c.publish_status IN (2, 4)
             <if test="deptId != null">AND c.dept_id = #{deptId}</if>
             <if test="doctorId != null">AND c.doctor_id = #{doctorId}</if>
             <if test="visitDate != null">AND c.schedule_date = #{visitDate}</if>
             ORDER BY c.start_time ASC
            </script>
            """)
    List<Map<String, Object>> scheduleSelectRows(@Param("deptId") Long deptId,
                                                 @Param("doctorId") Long doctorId,
                                                 @Param("visitDate") LocalDate visitDate);

    /**
     * 门诊排班面板的「独立出勤行」（同 BizClinicSourceServiceImpl#standaloneAttendanceRows）：
     * 本次查询范围内没被任何号源行引用的排班行 —— 转休（duty_status≠1）的行与
     * 「上班·出诊但还没排号源」的行要露出来，否则面板会显示成没人排班。
     * 非出诊在岗（住院一线/医技坐班/值班听班）与非急诊科室以外的过滤条件照 HIS：急诊科室排除。
     */
    @Select("""
            <script>
            SELECT sc.id, sc.dept_id, sc.dept_name, sc.employee_id, sc.employee_name, sc.staff_type,
                   sc.schedule_date, sc.duty_status, sc.publish_status
              FROM hn_biz_his.biz_schedule sc
             WHERE sc.del_flag = 0 AND sc.org_type = 1
               AND (sc.duty_status &lt;&gt; 1
                    OR (sc.duty_status = 1 AND sc.clinic_flag = 1
                        AND (sc.attend_mode IS NULL OR sc.attend_mode NOT IN (2, 3))))
               AND NOT EXISTS (
                   SELECT 1 FROM hn_biz_his.sys_department d
                    WHERE d.id = sc.org_id AND d.dept_type = '6' AND d.del_flag = 0)
               AND NOT EXISTS (
                   SELECT 1 FROM hn_biz_his.biz_clinic_source c2
                    WHERE c2.del_flag = 0 AND c2.staff_schedule_id = sc.id
                    <if test="deptId != null">AND c2.dept_id = #{deptId}</if>
                    <if test="staffType != null">AND c2.staff_type = #{staffType}</if>
                    <if test="startDate != null">AND c2.schedule_date &gt;= #{startDate}</if>
                    <if test="endDate != null">AND c2.schedule_date &lt;= #{endDate}</if>
                  )
             <if test="deptId != null">AND sc.dept_id = #{deptId}</if>
             <if test="staffType != null">AND sc.staff_type = #{staffType}</if>
             <if test="startDate != null">AND sc.schedule_date &gt;= #{startDate}</if>
             <if test="endDate != null">AND sc.schedule_date &lt;= #{endDate}</if>
             ORDER BY sc.schedule_date ASC, sc.start_time ASC, sc.id ASC
            </script>
            """)
    List<Map<String, Object>> scheduleStandaloneRows(@Param("deptId") Long deptId,
                                                    @Param("staffType") Integer staffType,
                                                    @Param("startDate") LocalDate startDate,
                                                    @Param("endDate") LocalDate endDate);

    /** 诊室全量清单（同 SysClinicRoomServiceImpl#listAll：先科室后编号，编号是科室内顺序号）。 */
    @Select("""
            <script>
            SELECT * FROM hn_biz_his.sys_clinic_room
             WHERE 1 = 1
             <if test="name != null and name != ''">AND name LIKE CONCAT('%', #{name}, '%')</if>
             <if test="deptId != null">AND dept_id = #{deptId}</if>
             <if test="status != null">AND status = #{status}</if>
             ORDER BY dept_id ASC, code ASC
            </script>
            """)
    List<Map<String, Object>> clinicRooms(@Param("name") String name,
                                          @Param("deptId") Long deptId,
                                          @Param("status") Integer status);

    /**
     * 物联网设备清单（同 IotDeviceServiceImpl#selectList 的全院分支）：只在用设备，
     * 类型与编号可选；不套科室数据范围（仿真侧是全院视角，受限角色看到的集合不同）。
     */
    @Select("""
            <script>
            SELECT device_no, device_type, power_type, device_name, dept_name, location, bed_no,
                   equipment_id, enabled, point_level, area_type, room_id, point_no, supply_source
              FROM hn_biz_his.biz_iot_device
             WHERE del_flag = 0 AND enabled = 1
             <if test="deviceType != null and deviceType != ''">AND device_type = #{deviceType}</if>
             <if test="deviceNo != null and deviceNo != ''">AND device_no = #{deviceNo}</if>
             ORDER BY device_type ASC, device_no ASC
            </script>
            """)
    List<Map<String, Object>> iotDevices(@Param("deviceType") String deviceType,
                                         @Param("deviceNo") String deviceNo);

    /**
     * 急诊台账（同 EmergencyServiceImpl#listPage 的常用分支）：科室范围、分级、状态、关键词
     * （姓名/急诊号/主诉）；默认按登记时间倒序。
     */
    @Select("""
            <script>
            SELECT * FROM hn_biz_his.biz_emergency
             WHERE del_flag = 0
             <if test="deptId != null">AND dept_id = #{deptId}</if>
             <if test="triageLevel != null">AND triage_level = #{triageLevel}</if>
             <if test="emergencyStatus != null">AND emergency_status = #{emergencyStatus}</if>
             <if test="keyword != null and keyword != ''">
               AND (patient_name LIKE CONCAT('%', #{keyword}, '%')
                    OR emergency_no LIKE CONCAT('%', #{keyword}, '%')
                    OR chief_complaint LIKE CONCAT('%', #{keyword}, '%'))
             </if>
             ORDER BY create_time DESC, id DESC
             LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> emergencyPage(@Param("deptId") Long deptId,
                                            @Param("triageLevel") Integer triageLevel,
                                            @Param("emergencyStatus") Integer emergencyStatus,
                                            @Param("keyword") String keyword,
                                            @Param("offset") int offset,
                                            @Param("size") int size);

    /** 同上条件的总数（分页 total 必须查真值，别拿本页条数冒充）。 */
    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_emergency
             WHERE del_flag = 0
             <if test="deptId != null">AND dept_id = #{deptId}</if>
             <if test="triageLevel != null">AND triage_level = #{triageLevel}</if>
             <if test="emergencyStatus != null">AND emergency_status = #{emergencyStatus}</if>
             <if test="keyword != null and keyword != ''">
               AND (patient_name LIKE CONCAT('%', #{keyword}, '%')
                    OR emergency_no LIKE CONCAT('%', #{keyword}, '%')
                    OR chief_complaint LIKE CONCAT('%', #{keyword}, '%'))
             </if>
            </script>
            """)
    long emergencyCount(@Param("deptId") Long deptId,
                        @Param("triageLevel") Integer triageLevel,
                        @Param("emergencyStatus") Integer emergencyStatus,
                        @Param("keyword") String keyword);

    /**
     * 患者档案分页（对应 POST /patient/listPage 的 records）。
     *
     * <p>与 HIS 侧的差异（刻意的）：不做「今日就诊置顶」、不查标签、不按登录人档案科室收口。
     * 这套口径是给门诊前台找人用的展示排序，仿真造数要的是「稳定可翻页的档案候选」；
     * 置顶会让同一页在不同时间去取人取到完全不同的集合。
     */
    @Select("""
            <script>
            SELECT p.id, p.patient_no AS patientNo, p.patient_name AS patientName, p.gender,
                   COALESCE(p.age, TIMESTAMPDIFF(YEAR, p.birth_date, CURDATE())) AS age,
                   p.birth_date AS birthDate, p.id_card AS idCard, p.phone,
                   p.contact_name AS contactName, p.contact_phone AS contactPhone,
                   p.contact_relation AS contactRelation, p.address, p.nation, p.occupation,
                   p.marital_status AS maritalStatus, p.blood_type AS bloodType,
                   p.allergy_history AS allergyHistory, p.medical_history AS medicalHistory,
                   p.medical_insurance_type AS medicalInsuranceType,
                   p.medical_insurance_no AS medicalInsuranceNo,
                   p.card_type AS cardType, p.card_no AS cardNo, p.photo,
                   p.total_expense AS totalExpense, p.visit_count AS visitCount,
                   p.status, p.death_flag AS deathFlag, p.death_date AS deathDate,
                   p.create_time AS createTime
            FROM hn_biz_his.biz_patient p
            WHERE p.del_flag = 0
              <if test="status != null"> AND p.status = #{status} </if>
              <if test="patientNo != null and patientNo != ''"> AND p.patient_no = #{patientNo} </if>
              <if test="gender != null"> AND p.gender = #{gender} </if>
              <if test="keyword != null and keyword != ''">
                AND (p.patient_name LIKE CONCAT('%', #{keyword}, '%')
                  OR p.patient_no LIKE CONCAT('%', #{keyword}, '%')
                  OR p.id_card LIKE CONCAT('%', #{keyword}, '%')
                  OR p.phone LIKE CONCAT('%', #{keyword}, '%'))
              </if>
            ORDER BY p.create_time DESC, p.id DESC
            LIMIT #{offset}, #{pageSize}
            </script>
            """)
    List<Map<String, Object>> patientPage(Integer status, String patientNo, Integer gender,
                                          String keyword, int offset, int pageSize);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_patient p
            WHERE p.del_flag = 0
              <if test="status != null"> AND p.status = #{status} </if>
              <if test="patientNo != null and patientNo != ''"> AND p.patient_no = #{patientNo} </if>
              <if test="gender != null"> AND p.gender = #{gender} </if>
              <if test="keyword != null and keyword != ''">
                AND (p.patient_name LIKE CONCAT('%', #{keyword}, '%')
                  OR p.patient_no LIKE CONCAT('%', #{keyword}, '%')
                  OR p.id_card LIKE CONCAT('%', #{keyword}, '%')
                  OR p.phone LIKE CONCAT('%', #{keyword}, '%'))
              </if>
            </script>
            """)
    long patientCount(Integer status, String patientNo, Integer gender, String keyword);

    /**
     * 账号分页（对应 POST /system/user/listPage）。
     *
     * <p>刻意与接口一致：HIS 那个接口的 deptId 形参在 service 里没被使用（只按 userName/status 过滤），
     * 这里同样不按 deptId 过滤 —— 多出来的过滤会让「取科室账号」在仿真侧拿到和真实系统不同的结果集。
     * 姓名/工号/科室/职称在 sys_employee 上，按 emp_id 一次 LEFT JOIN 取回（HIS 侧也是整页批量取，不逐行查）。
     */
    @Select("""
            <script>
            SELECT u.id, u.user_name AS userName, u.real_name AS realName, u.emp_id AS empId,
                   u.user_type AS userType, u.status, u.last_login_time AS lastLoginTime,
                   u.login_count AS loginCount, u.create_time AS createTime,
                   e.emp_code AS empCode, e.emp_name AS empName, e.gender, e.dept_id AS deptId,
                   e.dept_name AS deptName, e.title, e.phone
            FROM hn_biz_his.sys_user u
            LEFT JOIN hn_biz_his.sys_employee e ON e.id = u.emp_id AND e.del_flag = 0
            WHERE u.del_flag = 0
              <if test="status != null"> AND u.status = #{status} </if>
              <if test="userName != null and userName != ''">
                AND (u.user_name LIKE CONCAT('%', #{userName}, '%')
                  OR u.real_name LIKE CONCAT('%', #{userName}, '%'))
              </if>
            ORDER BY u.create_time DESC, u.id DESC
            LIMIT #{offset}, #{pageSize}
            </script>
            """)
    List<Map<String, Object>> userPage(String userName, Integer status, int offset, int pageSize);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.sys_user u
            WHERE u.del_flag = 0
              <if test="status != null"> AND u.status = #{status} </if>
              <if test="userName != null and userName != ''">
                AND (u.user_name LIKE CONCAT('%', #{userName}, '%')
                  OR u.real_name LIKE CONCAT('%', #{userName}, '%'))
              </if>
            </script>
            """)
    long userCount(String userName, Integer status);

    /**
     * 检验记录分页（对应 POST /medicaltech/laboratory/listPage）。
     *
     * <p>出参就是记录实体本身（HIS 侧 VO 是 BeanUtils 拷实体，只额外把 report_pdf_sign 置空），
     * 所以这里取整行，由 delegator 把 reportPdfSign 置 null —— 别把大字段签文漏进列表响应。
     */
    @Select("""
            <script>
            SELECT r.* FROM hn_biz_his.biz_laboratory_record r
            WHERE r.del_flag = 0
              <if test="patientId != null"> AND r.patient_id = #{patientId} </if>
              <if test="laboratoryDeptId != null"> AND r.laboratory_dept_id = #{laboratoryDeptId} </if>
              <if test="recordStatus != null"> AND r.record_status = #{recordStatus} </if>
              <if test="patientName != null and patientName != ''">
                AND r.patient_name LIKE CONCAT('%', #{patientName}, '%')
              </if>
              <if test="recordNo != null and recordNo != ''"> AND r.record_no LIKE CONCAT('%', #{recordNo}, '%') </if>
              <if test="keyword != null and keyword != ''">
                AND (r.record_no LIKE CONCAT('%', #{keyword}, '%')
                  OR r.patient_name LIKE CONCAT('%', #{keyword}, '%')
                  OR r.patient_no LIKE CONCAT('%', #{keyword}, '%')
                  OR r.apply_no LIKE CONCAT('%', #{keyword}, '%'))
              </if>
            ORDER BY r.create_time DESC, r.id DESC
            LIMIT #{offset}, #{pageSize}
            </script>
            """)
    List<Map<String, Object>> laboratoryRecordPage(Long patientId, Long laboratoryDeptId, Integer recordStatus,
                                                   String patientName, String recordNo, String keyword,
                                                   int offset, int pageSize);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_laboratory_record r
            WHERE r.del_flag = 0
              <if test="patientId != null"> AND r.patient_id = #{patientId} </if>
              <if test="laboratoryDeptId != null"> AND r.laboratory_dept_id = #{laboratoryDeptId} </if>
              <if test="recordStatus != null"> AND r.record_status = #{recordStatus} </if>
              <if test="patientName != null and patientName != ''">
                AND r.patient_name LIKE CONCAT('%', #{patientName}, '%')
              </if>
              <if test="recordNo != null and recordNo != ''"> AND r.record_no LIKE CONCAT('%', #{recordNo}, '%') </if>
              <if test="keyword != null and keyword != ''">
                AND (r.record_no LIKE CONCAT('%', #{keyword}, '%')
                  OR r.patient_name LIKE CONCAT('%', #{keyword}, '%')
                  OR r.patient_no LIKE CONCAT('%', #{keyword}, '%')
                  OR r.apply_no LIKE CONCAT('%', #{keyword}, '%'))
              </if>
            </script>
            """)
    long laboratoryRecordCount(Long patientId, Long laboratoryDeptId, Integer recordStatus,
                               String patientName, String recordNo, String keyword);

    /** 检验记录不分页（对应 POST /medicaltech/laboratory/list：按患者 + 执行科室取全部）。 */
    @Select("""
            <script>
            SELECT r.* FROM hn_biz_his.biz_laboratory_record r
            WHERE r.del_flag = 0
              <if test="patientId != null"> AND r.patient_id = #{patientId} </if>
              <if test="laboratoryDeptId != null"> AND r.laboratory_dept_id = #{laboratoryDeptId} </if>
            ORDER BY r.create_time DESC, r.id DESC
            </script>
            """)
    List<Map<String, Object>> laboratoryRecordList(Long patientId, Long laboratoryDeptId);

    /** 检查记录分页（对应 POST /medicaltech/inspection/listPage），口径同检验。 */
    @Select("""
            <script>
            SELECT r.* FROM hn_biz_his.biz_inspection_record r
            WHERE r.del_flag = 0
              <if test="patientId != null"> AND r.patient_id = #{patientId} </if>
              <if test="inspectionDeptId != null"> AND r.inspection_dept_id = #{inspectionDeptId} </if>
              <if test="recordStatus != null"> AND r.record_status = #{recordStatus} </if>
              <if test="patientName != null and patientName != ''">
                AND r.patient_name LIKE CONCAT('%', #{patientName}, '%')
              </if>
              <if test="recordNo != null and recordNo != ''"> AND r.record_no LIKE CONCAT('%', #{recordNo}, '%') </if>
              <if test="keyword != null and keyword != ''">
                AND (r.record_no LIKE CONCAT('%', #{keyword}, '%')
                  OR r.patient_name LIKE CONCAT('%', #{keyword}, '%')
                  OR r.patient_no LIKE CONCAT('%', #{keyword}, '%')
                  OR r.apply_no LIKE CONCAT('%', #{keyword}, '%'))
              </if>
            ORDER BY r.create_time DESC, r.id DESC
            LIMIT #{offset}, #{pageSize}
            </script>
            """)
    List<Map<String, Object>> inspectionRecordPage(Long patientId, Long inspectionDeptId, Integer recordStatus,
                                                   String patientName, String recordNo, String keyword,
                                                   int offset, int pageSize);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_inspection_record r
            WHERE r.del_flag = 0
              <if test="patientId != null"> AND r.patient_id = #{patientId} </if>
              <if test="inspectionDeptId != null"> AND r.inspection_dept_id = #{inspectionDeptId} </if>
              <if test="recordStatus != null"> AND r.record_status = #{recordStatus} </if>
              <if test="patientName != null and patientName != ''">
                AND r.patient_name LIKE CONCAT('%', #{patientName}, '%')
              </if>
              <if test="recordNo != null and recordNo != ''"> AND r.record_no LIKE CONCAT('%', #{recordNo}, '%') </if>
              <if test="keyword != null and keyword != ''">
                AND (r.record_no LIKE CONCAT('%', #{keyword}, '%')
                  OR r.patient_name LIKE CONCAT('%', #{keyword}, '%')
                  OR r.patient_no LIKE CONCAT('%', #{keyword}, '%')
                  OR r.apply_no LIKE CONCAT('%', #{keyword}, '%'))
              </if>
            </script>
            """)
    long inspectionRecordCount(Long patientId, Long inspectionDeptId, Integer recordStatus,
                               String patientName, String recordNo, String keyword);

    /** 检查记录不分页（对应 POST /medicaltech/inspection/list）。 */
    @Select("""
            <script>
            SELECT r.* FROM hn_biz_his.biz_inspection_record r
            WHERE r.del_flag = 0
              <if test="patientId != null"> AND r.patient_id = #{patientId} </if>
              <if test="inspectionDeptId != null"> AND r.inspection_dept_id = #{inspectionDeptId} </if>
            ORDER BY r.create_time DESC, r.id DESC
            </script>
            """)
    List<Map<String, Object>> inspectionRecordList(Long patientId, Long inspectionDeptId);

    /**
     * 员工排班分页（对应 POST /system/staffSchedule/listPage，表 biz_schedule）。
     *
     * <p>附带两个派生：班次名（biz_shift）与「挂了几条门诊号源」（biz_clinic_source 按 staff_schedule_id 计数）。
     * 科室收口由调用层决定（参数给了 deptId 就用参数，否则用令牌科室），与接口的登录人数据范围同效。
     */
    @Select("""
            <script>
            SELECT s.*, sh.shift_name AS shiftName, sh.schedule_type AS shiftScheduleType,
                   (SELECT COUNT(*) FROM hn_biz_his.biz_clinic_source c
                     WHERE c.staff_schedule_id = s.id AND c.status = 1) AS clinicSourceCount
            FROM hn_biz_his.biz_schedule s
            LEFT JOIN hn_biz_his.biz_shift sh ON sh.id = s.shift_id
            WHERE s.del_flag = 0
              <if test="startDate != null"> AND s.schedule_date &gt;= #{startDate} </if>
              <if test="endDate != null"> AND s.schedule_date &lt;= #{endDate} </if>
              <if test="orgType != null"> AND s.org_type = #{orgType} </if>
              <if test="orgId != null"> AND s.org_id = #{orgId} </if>
              <if test="deptId != null"> AND s.dept_id = #{deptId} </if>
              <if test="staffType != null"> AND s.staff_type = #{staffType} </if>
              <if test="dutyStatus != null"> AND s.duty_status = #{dutyStatus} </if>
              <if test="clinicFlag != null"> AND s.clinic_flag = #{clinicFlag} </if>
              <if test="keyword != null and keyword != ''">
                AND (s.employee_name LIKE CONCAT('%', #{keyword}, '%')
                  OR s.emp_code LIKE CONCAT('%', #{keyword}, '%'))
              </if>
            ORDER BY s.schedule_date ASC, s.start_time ASC, s.id ASC
            LIMIT #{offset}, #{pageSize}
            </script>
            """)
    List<Map<String, Object>> staffSchedulePage(java.time.LocalDate startDate, java.time.LocalDate endDate,
                                                Integer orgType, Long orgId, Long deptId, Integer staffType,
                                                Integer dutyStatus, Integer clinicFlag, String keyword,
                                                int offset, int pageSize);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_schedule s
            WHERE s.del_flag = 0
              <if test="startDate != null"> AND s.schedule_date &gt;= #{startDate} </if>
              <if test="endDate != null"> AND s.schedule_date &lt;= #{endDate} </if>
              <if test="orgType != null"> AND s.org_type = #{orgType} </if>
              <if test="orgId != null"> AND s.org_id = #{orgId} </if>
              <if test="deptId != null"> AND s.dept_id = #{deptId} </if>
              <if test="staffType != null"> AND s.staff_type = #{staffType} </if>
              <if test="dutyStatus != null"> AND s.duty_status = #{dutyStatus} </if>
              <if test="clinicFlag != null"> AND s.clinic_flag = #{clinicFlag} </if>
              <if test="keyword != null and keyword != ''">
                AND (s.employee_name LIKE CONCAT('%', #{keyword}, '%')
                  OR s.emp_code LIKE CONCAT('%', #{keyword}, '%'))
              </if>
            </script>
            """)
    long staffScheduleCount(java.time.LocalDate startDate, java.time.LocalDate endDate,
                            Integer orgType, Long orgId, Long deptId, Integer staffType,
                            Integer dutyStatus, Integer clinicFlag, String keyword);

    /** 排班定额规则分页（对应 POST /system/staffPlanRule/listPage，表 biz_staff_plan_rule）。 */
    @Select("""
            <script>
            SELECT r.*, sh.shift_name AS shiftName
            FROM hn_biz_his.biz_staff_plan_rule r
            LEFT JOIN hn_biz_his.biz_shift sh ON sh.id = r.shift_id
            WHERE r.del_flag = 0
              <if test="orgType != null"> AND r.org_type = #{orgType} </if>
              <if test="orgId != null"> AND r.org_id = #{orgId} </if>
              <if test="staffType != null"> AND r.staff_type = #{staffType} </if>
              <if test="status != null"> AND r.status = #{status} </if>
            ORDER BY r.org_type ASC, r.org_id ASC, r.id ASC
            LIMIT #{offset}, #{pageSize}
            </script>
            """)
    List<Map<String, Object>> staffPlanRulePage(Integer orgType, Long orgId, Integer staffType,
                                                Integer status, int offset, int pageSize);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_staff_plan_rule r
            WHERE r.del_flag = 0
              <if test="orgType != null"> AND r.org_type = #{orgType} </if>
              <if test="orgId != null"> AND r.org_id = #{orgId} </if>
              <if test="staffType != null"> AND r.staff_type = #{staffType} </if>
              <if test="status != null"> AND r.status = #{status} </if>
            </script>
            """)
    long staffPlanRuleCount(Integer orgType, Long orgId, Integer staffType, Integer status);

    /** 日间手术申请分页（对应 POST /patient/daySurgery/listPage，表 biz_day_surgery_apply）。 */
    @Select("""
            <script>
            SELECT a.* FROM hn_biz_his.biz_day_surgery_apply a
            WHERE a.del_flag = 0
              <if test="status != null"> AND a.status = #{status} </if>
              <if test="openOnly"> AND a.status IN (1, 2, 3, 4) </if>
              <if test="deptId != null"> AND a.dept_id = #{deptId} </if>
              <if test="itemId != null"> AND a.item_id = #{itemId} </if>
              <if test="dateFrom != null and dateFrom != ''"> AND a.plan_surgery_date &gt;= #{dateFrom} </if>
              <if test="dateTo != null and dateTo != ''"> AND a.plan_surgery_date &lt;= #{dateTo} </if>
              <if test="keyword != null and keyword != ''">
                AND (a.apply_no LIKE CONCAT('%', #{keyword}, '%')
                  OR a.patient_name LIKE CONCAT('%', #{keyword}, '%')
                  OR a.patient_no LIKE CONCAT('%', #{keyword}, '%')
                  OR a.item_name LIKE CONCAT('%', #{keyword}, '%'))
              </if>
            ORDER BY a.plan_surgery_date DESC, a.id DESC
            LIMIT #{offset}, #{pageSize}
            </script>
            """)
    List<Map<String, Object>> daySurgeryPage(Integer status, Boolean openOnly, Long deptId, Long itemId,
                                             String dateFrom, String dateTo, String keyword,
                                             int offset, int pageSize);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_day_surgery_apply a
            WHERE a.del_flag = 0
              <if test="status != null"> AND a.status = #{status} </if>
              <if test="openOnly"> AND a.status IN (1, 2, 3, 4) </if>
              <if test="deptId != null"> AND a.dept_id = #{deptId} </if>
              <if test="itemId != null"> AND a.item_id = #{itemId} </if>
              <if test="dateFrom != null and dateFrom != ''"> AND a.plan_surgery_date &gt;= #{dateFrom} </if>
              <if test="dateTo != null and dateTo != ''"> AND a.plan_surgery_date &lt;= #{dateTo} </if>
              <if test="keyword != null and keyword != ''">
                AND (a.apply_no LIKE CONCAT('%', #{keyword}, '%')
                  OR a.patient_name LIKE CONCAT('%', #{keyword}, '%')
                  OR a.patient_no LIKE CONCAT('%', #{keyword}, '%')
                  OR a.item_name LIKE CONCAT('%', #{keyword}, '%'))
              </if>
            </script>
            """)
    long daySurgeryCount(Integer status, Boolean openOnly, Long deptId, Long itemId,
                         String dateFrom, String dateTo, String keyword);

    /** 病案借阅台账分页（对应 POST /charge/archiveBorrow/listPage，表 biz_archive_borrow）。 */
    @Select("""
            <script>
            SELECT b.* FROM hn_biz_his.biz_archive_borrow b
            WHERE b.del_flag = 0
              <if test="borrowType != null"> AND b.borrow_type = #{borrowType} </if>
              <if test="status != null"> AND b.status = #{status} </if>
              <if test="borrowNo != null and borrowNo != ''"> AND b.borrow_no LIKE CONCAT('%', #{borrowNo}, '%') </if>
              <if test="keyword != null and keyword != ''">
                AND (b.borrow_no LIKE CONCAT('%', #{keyword}, '%')
                  OR b.patient_name LIKE CONCAT('%', #{keyword}, '%')
                  OR b.record_no LIKE CONCAT('%', #{keyword}, '%')
                  OR b.applicant_name LIKE CONCAT('%', #{keyword}, '%'))
              </if>
            ORDER BY b.create_time DESC, b.id DESC
            LIMIT #{offset}, #{pageSize}
            </script>
            """)
    List<Map<String, Object>> archiveBorrowPage(String borrowNo, Integer borrowType, Integer status,
                                                String keyword, int offset, int pageSize);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_archive_borrow b
            WHERE b.del_flag = 0
              <if test="borrowType != null"> AND b.borrow_type = #{borrowType} </if>
              <if test="status != null"> AND b.status = #{status} </if>
              <if test="borrowNo != null and borrowNo != ''"> AND b.borrow_no LIKE CONCAT('%', #{borrowNo}, '%') </if>
              <if test="keyword != null and keyword != ''">
                AND (b.borrow_no LIKE CONCAT('%', #{keyword}, '%')
                  OR b.patient_name LIKE CONCAT('%', #{keyword}, '%')
                  OR b.record_no LIKE CONCAT('%', #{keyword}, '%')
                  OR b.applicant_name LIKE CONCAT('%', #{keyword}, '%'))
              </if>
            </script>
            """)
    long archiveBorrowCount(String borrowNo, Integer borrowType, Integer status, String keyword);

    /**
     * 采购单分页（对应 POST /purchase/listPage，表 biz_purchase_order）。
     *
     * <p>刻意不复刻 inboundDone：那个条件要连入库单做「是否存在已入库明细」，仿真只用它筛在途单，
     * 按 approval_status 就够；真要用到时再补 join，别现在猜个口径。
     */
    @Select("""
            <script>
            SELECT o.*, s.supplier_name AS supplierName
            FROM hn_biz_his.biz_purchase_order o
            LEFT JOIN hn_biz_his.sys_supplier s ON s.supplier_id = o.supplier_id
            WHERE o.del_flag = 0
              <if test="bizType != null"> AND o.biz_type = #{bizType} </if>
              <if test="orderNo != null and orderNo != ''"> AND o.order_no LIKE CONCAT('%', #{orderNo}, '%') </if>
              <if test="supplierId != null"> AND o.supplier_id = #{supplierId} </if>
              <if test="approvalStatus != null"> AND o.approval_status = #{approvalStatus} </if>
              <if test="dateStart != null and dateStart != ''"> AND o.order_time &gt;= CONCAT(#{dateStart}, ' 00:00:00') </if>
              <if test="dateEnd != null and dateEnd != ''"> AND o.order_time &lt;= CONCAT(#{dateEnd}, ' 23:59:59') </if>
            ORDER BY o.order_time DESC, o.order_id DESC
            LIMIT #{offset}, #{pageSize}
            </script>
            """)
    List<Map<String, Object>> purchaseOrderPage(Integer bizType, String orderNo, Long supplierId,
                                                Integer approvalStatus, String dateStart, String dateEnd,
                                                int offset, int pageSize);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_purchase_order o
            WHERE o.del_flag = 0
              <if test="bizType != null"> AND o.biz_type = #{bizType} </if>
              <if test="orderNo != null and orderNo != ''"> AND o.order_no LIKE CONCAT('%', #{orderNo}, '%') </if>
              <if test="supplierId != null"> AND o.supplier_id = #{supplierId} </if>
              <if test="approvalStatus != null"> AND o.approval_status = #{approvalStatus} </if>
              <if test="dateStart != null and dateStart != ''"> AND o.order_time &gt;= CONCAT(#{dateStart}, ' 00:00:00') </if>
              <if test="dateEnd != null and dateEnd != ''"> AND o.order_time &lt;= CONCAT(#{dateEnd}, ' 23:59:59') </if>
            </script>
            """)
    long purchaseOrderCount(Integer bizType, String orderNo, Long supplierId, Integer approvalStatus,
                            String dateStart, String dateEnd);

    /** 预约看板（对应 POST /appoint/boardList：取区间内全部挂号，不分页）。 */
    @Select("""
            <script>
            SELECT a.*, p.id_card AS idCard, p.medical_insurance_type AS insuranceType
            FROM hn_biz_his.biz_appoint_info a
            LEFT JOIN hn_biz_his.biz_patient p ON p.id = a.patient_id AND p.del_flag = 0
            WHERE a.del_flag = 0
              <if test="startDate != null and startDate != ''"> AND a.visit_date &gt;= #{startDate} </if>
              <if test="endDate != null and endDate != ''"> AND a.visit_date &lt;= #{endDate} </if>
              <if test="deptId != null"> AND a.dept_id = #{deptId} </if>
              <if test="doctorId != null"> AND a.doctor_id = #{doctorId} </if>
            ORDER BY a.visit_date ASC, a.slot_start ASC, a.id ASC
            </script>
            """)
    List<Map<String, Object>> appointBoard(String startDate, String endDate, Long deptId, Long doctorId);

    /** DRG 模拟结果分页（对应 POST /report/drg/result/listPage，表 biz_drg_sim_result）。 */
    @Select("""
            <script>
            SELECT r.* FROM hn_biz_his.biz_drg_sim_result r
            WHERE r.del_flag = 0
              <if test="summaryId != null"> AND r.summary_id = #{summaryId} </if>
              <if test="simStatus != null"> AND r.sim_status = #{simStatus} </if>
              <if test="version != null and version != ''"> AND r.version = #{version} </if>
              <if test="keyword != null and keyword != ''">
                AND (r.patient_name LIKE CONCAT('%', #{keyword}, '%')
                  OR r.drg_code LIKE CONCAT('%', #{keyword}, '%')
                  OR r.drg_name LIKE CONCAT('%', #{keyword}, '%'))
              </if>
            ORDER BY r.create_time DESC, r.id DESC
            LIMIT #{offset}, #{pageSize}
            </script>
            """)
    List<Map<String, Object>> drgResultPage(Long summaryId, Integer simStatus, String version,
                                            String keyword, int offset, int pageSize);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_drg_sim_result r
            WHERE r.del_flag = 0
              <if test="summaryId != null"> AND r.summary_id = #{summaryId} </if>
              <if test="simStatus != null"> AND r.sim_status = #{simStatus} </if>
              <if test="version != null and version != ''"> AND r.version = #{version} </if>
              <if test="keyword != null and keyword != ''">
                AND (r.patient_name LIKE CONCAT('%', #{keyword}, '%')
                  OR r.drg_code LIKE CONCAT('%', #{keyword}, '%')
                  OR r.drg_name LIKE CONCAT('%', #{keyword}, '%'))
              </if>
            </script>
            """)
    long drgResultCount(Long summaryId, Integer simStatus, String version, String keyword);

    /** 死亡证明台账分页（对应 POST /patient/death/cert/listPage，表 biz_death_certificate）。 */
    @Select("""
            <script>
            SELECT c.* FROM hn_biz_his.biz_death_certificate c
            WHERE c.del_flag = 0
              <if test="certStatus != null"> AND c.cert_status = #{certStatus} </if>
              <if test="kw != null and kw != ''">
                AND (c.cert_no LIKE CONCAT('%', #{kw}, '%')
                  OR c.patient_name LIKE CONCAT('%', #{kw}, '%')
                  OR c.id_card LIKE CONCAT('%', #{kw}, '%'))
              </if>
            ORDER BY c.create_time DESC, c.id DESC
            LIMIT #{offset}, #{pageSize}
            </script>
            """)
    List<Map<String, Object>> deathCertPage(Integer certStatus, String kw, int offset, int pageSize);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_death_certificate c
            WHERE c.del_flag = 0
              <if test="certStatus != null"> AND c.cert_status = #{certStatus} </if>
              <if test="kw != null and kw != ''">
                AND (c.cert_no LIKE CONCAT('%', #{kw}, '%')
                  OR c.patient_name LIKE CONCAT('%', #{kw}, '%')
                  OR c.id_card LIKE CONCAT('%', #{kw}, '%'))
              </if>
            </script>
            """)
    long deathCertCount(Integer certStatus, String kw);

    /** ICU 在科记录分页（对应 POST /patient/icu/stay/listPage，表 biz_icu_stay）。 */
    @Select("""
            <script>
            SELECT s.* FROM hn_biz_his.biz_icu_stay s
            WHERE s.del_flag = 0
              <if test="status != null"> AND s.status = #{status} </if>
              <if test="wardId != null"> AND s.ward_id = #{wardId} </if>
              <if test="kw != null and kw != ''">
                AND (s.patient_name LIKE CONCAT('%', #{kw}, '%')
                  OR s.patient_no LIKE CONCAT('%', #{kw}, '%')
                  OR s.stay_no LIKE CONCAT('%', #{kw}, '%'))
              </if>
            ORDER BY s.in_time DESC, s.id DESC
            LIMIT #{offset}, #{pageSize}
            </script>
            """)
    List<Map<String, Object>> icuStayPage(Integer status, Long wardId, String kw, int offset, int pageSize);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_icu_stay s
            WHERE s.del_flag = 0
              <if test="status != null"> AND s.status = #{status} </if>
              <if test="wardId != null"> AND s.ward_id = #{wardId} </if>
              <if test="kw != null and kw != ''">
                AND (s.patient_name LIKE CONCAT('%', #{kw}, '%')
                  OR s.patient_no LIKE CONCAT('%', #{kw}, '%')
                  OR s.stay_no LIKE CONCAT('%', #{kw}, '%'))
              </if>
            </script>
            """)
    long icuStayCount(Integer status, Long wardId, String kw);

    /** 护理排班周矩阵的格子（对应 POST /nursing/schedule/weekMatrix 的 cells）。 */
    @Select("""
            SELECT s.id AS id, s.employee_id AS employeeId, s.employee_name AS employeeName,
                   s.schedule_date AS scheduleDate, s.shift_id AS shiftId, sh.shift_name AS shiftName,
                   s.start_time AS startTime, s.end_time AS endTime,
                   s.duty_status AS scheduleStatus, s.publish_status AS publishStatus,
                   s.attend_mode AS attendMode, s.clinic_flag AS clinicFlag
            FROM hn_biz_his.biz_schedule s
            LEFT JOIN hn_biz_his.biz_shift sh ON sh.id = s.shift_id
            WHERE s.del_flag = 0 AND s.org_type = #{orgType} AND s.org_id = #{orgId}
              AND s.schedule_date >= #{start} AND s.schedule_date <= #{end}
            ORDER BY s.schedule_date, s.start_time, s.employee_id, s.id
            """)
    List<Map<String, Object>> scheduleWeekCells(Integer orgType, Long orgId,
                                                java.time.LocalDate start, java.time.LocalDate end);

    // ── 营养（膳食方案 / 餐单 / 会诊） ─────────────────────────

    /**
     * 膳食方案分页（对应 POST /patient/inpatient/diet/planListPage）。
     *
     * <p>同 BizDietPlanMapper#selectPlanPage 的常用条件；HIS 侧还有 scopeDeptIds 数据权限，
     * 营养师是全院范围（allowedDeptIds 返 null），这里不做科室过滤。
     */
    @Select("""
            <script>
            SELECT v.id AS id, v.diet_no AS dietNo, v.admission_id AS admissionId,
                   v.patient_id AS patientId, v.patient_no AS patientNo, v.patient_name AS patientName,
                   v.dept_id AS deptId, v.dept_name AS deptName, v.ward_id AS wardId, v.ward_name AS wardName,
                   v.bed_no AS bedNo, v.order_id AS orderId, v.order_no AS orderNo, v.source AS source,
                   v.diet_code AS dietCode, v.diet_category AS dietCategory, v.diet_name AS dietName,
                   v.route AS route, v.feed_way AS feedWay, v.calorie_target AS calorieTarget,
                   v.protein_target AS proteinTarget, v.fluid_target AS fluidTarget, v.meal_types AS mealTypes,
                   v.start_time AS startTime, v.stop_time AS stopTime, v.plan_status AS planStatus,
                   v.confirm_status AS confirmStatus, v.confirm_time AS confirmTime,
                   v.confirmer_name AS confirmerName, v.reject_reason AS rejectReason,
                   v.remark AS remark, v.create_time AS createTime, a.admission_no AS admissionNo
            FROM hn_biz_his.biz_diet_plan v
            LEFT JOIN hn_biz_his.biz_admission a ON a.admission_id = v.admission_id AND a.del_flag = 0
            WHERE v.del_flag = 0
              AND (#{admissionId} IS NULL OR v.admission_id = #{admissionId})
              AND (#{deptId} IS NULL OR v.dept_id = #{deptId})
              AND (#{wardId} IS NULL OR v.ward_id = #{wardId})
              AND (#{source} IS NULL OR v.source = #{source})
              AND (#{dietCategory} IS NULL OR v.diet_category = #{dietCategory})
              AND (#{route} IS NULL OR v.route = #{route})
              AND (#{dietCode} IS NULL OR #{dietCode} = '' OR v.diet_code = #{dietCode})
              AND (#{planStatus} IS NULL OR v.plan_status = #{planStatus})
              AND (#{confirmStatus} IS NULL OR v.confirm_status = #{confirmStatus})
              AND (#{keyword} IS NULL OR #{keyword} = ''
                   OR v.patient_name LIKE CONCAT('%', #{keyword}, '%')
                   OR v.patient_no LIKE CONCAT('%', #{keyword}, '%')
                   OR v.diet_no LIKE CONCAT('%', #{keyword}, '%')
                   OR v.order_no LIKE CONCAT('%', #{keyword}, '%')
                   OR a.admission_no LIKE CONCAT('%', #{keyword}, '%'))
            ORDER BY v.confirm_status ASC, v.start_time DESC, v.id DESC
            LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> dietPlanPage(@Param("admissionId") Long admissionId,
                                          @Param("deptId") Long deptId,
                                          @Param("wardId") Long wardId,
                                          @Param("source") Integer source,
                                          @Param("dietCategory") Integer dietCategory,
                                          @Param("route") Integer route,
                                          @Param("dietCode") String dietCode,
                                          @Param("planStatus") Integer planStatus,
                                          @Param("confirmStatus") Integer confirmStatus,
                                          @Param("keyword") String keyword,
                                          @Param("offset") int offset, @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_diet_plan v
            LEFT JOIN hn_biz_his.biz_admission a ON a.admission_id = v.admission_id AND a.del_flag = 0
            WHERE v.del_flag = 0
              AND (#{admissionId} IS NULL OR v.admission_id = #{admissionId})
              AND (#{deptId} IS NULL OR v.dept_id = #{deptId})
              AND (#{wardId} IS NULL OR v.ward_id = #{wardId})
              AND (#{source} IS NULL OR v.source = #{source})
              AND (#{dietCategory} IS NULL OR v.diet_category = #{dietCategory})
              AND (#{route} IS NULL OR v.route = #{route})
              AND (#{dietCode} IS NULL OR #{dietCode} = '' OR v.diet_code = #{dietCode})
              AND (#{planStatus} IS NULL OR v.plan_status = #{planStatus})
              AND (#{confirmStatus} IS NULL OR v.confirm_status = #{confirmStatus})
              AND (#{keyword} IS NULL OR #{keyword} = ''
                   OR v.patient_name LIKE CONCAT('%', #{keyword}, '%')
                   OR v.patient_no LIKE CONCAT('%', #{keyword}, '%')
                   OR v.diet_no LIKE CONCAT('%', #{keyword}, '%')
                   OR v.order_no LIKE CONCAT('%', #{keyword}, '%')
                   OR a.admission_no LIKE CONCAT('%', #{keyword}, '%'))
            </script>
            """)
    long dietPlanCount(@Param("admissionId") Long admissionId,
                       @Param("deptId") Long deptId,
                       @Param("wardId") Long wardId,
                       @Param("source") Integer source,
                       @Param("dietCategory") Integer dietCategory,
                       @Param("route") Integer route,
                       @Param("dietCode") String dietCode,
                       @Param("planStatus") Integer planStatus,
                       @Param("confirmStatus") Integer confirmStatus,
                       @Param("keyword") String keyword);

    /** 餐单分页（对应 POST /patient/inpatient/diet/mealListPage）。 */
    @Select("""
            <script>
            SELECT m.id AS id, m.meal_no AS mealNo, m.admission_id AS admissionId, m.patient_id AS patientId,
                   m.patient_no AS patientNo, m.patient_name AS patientName, m.dept_id AS deptId,
                   m.dept_name AS deptName, m.ward_id AS wardId, m.ward_name AS wardName, m.bed_no AS bedNo,
                   m.diet_plan_id AS dietPlanId, m.diet_code AS dietCode, m.diet_name AS dietName,
                   m.meal_date AS mealDate, m.meal_type AS mealType, m.quantity AS quantity,
                   m.dish_content AS dishContent, m.deliver_status AS deliverStatus,
                   m.prepare_time AS prepareTime, m.deliver_time AS deliverTime,
                   m.deliver_by_name AS deliverByName, m.sign_time AS signTime, m.sign_by AS signBy,
                   m.cancel_reason AS cancelReason, m.source AS source, m.remark AS remark
            FROM hn_biz_his.biz_meal_order m
            WHERE m.del_flag = 0
              AND (#{mealDate} IS NULL OR m.meal_date = #{mealDate})
              AND (#{deliverStatus} IS NULL OR m.deliver_status = #{deliverStatus})
              AND (#{deptId} IS NULL OR m.dept_id = #{deptId})
              AND (#{wardId} IS NULL OR m.ward_id = #{wardId})
              AND (#{dietCode} IS NULL OR #{dietCode} = '' OR m.diet_code = #{dietCode})
              AND (#{keyword} IS NULL OR #{keyword} = ''
                   OR m.patient_name LIKE CONCAT('%', #{keyword}, '%')
                   OR m.patient_no LIKE CONCAT('%', #{keyword}, '%')
                   OR m.meal_no LIKE CONCAT('%', #{keyword}, '%'))
            ORDER BY m.meal_type ASC, m.ward_name ASC, m.bed_no ASC, m.id DESC
            LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> mealOrderPage(@Param("mealDate") java.time.LocalDate mealDate,
                                            @Param("deliverStatus") Integer deliverStatus,
                                            @Param("deptId") Long deptId,
                                            @Param("wardId") Long wardId,
                                            @Param("dietCode") String dietCode,
                                            @Param("keyword") String keyword,
                                            @Param("offset") int offset, @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_meal_order m
            WHERE m.del_flag = 0
              AND (#{mealDate} IS NULL OR m.meal_date = #{mealDate})
              AND (#{deliverStatus} IS NULL OR m.deliver_status = #{deliverStatus})
              AND (#{deptId} IS NULL OR m.dept_id = #{deptId})
              AND (#{wardId} IS NULL OR m.ward_id = #{wardId})
              AND (#{dietCode} IS NULL OR #{dietCode} = '' OR m.diet_code = #{dietCode})
              AND (#{keyword} IS NULL OR #{keyword} = ''
                   OR m.patient_name LIKE CONCAT('%', #{keyword}, '%')
                   OR m.patient_no LIKE CONCAT('%', #{keyword}, '%')
                   OR m.meal_no LIKE CONCAT('%', #{keyword}, '%'))
            </script>
            """)
    long mealOrderCount(@Param("mealDate") java.time.LocalDate mealDate,
                        @Param("deliverStatus") Integer deliverStatus,
                        @Param("deptId") Long deptId,
                        @Param("wardId") Long wardId,
                        @Param("dietCode") String dietCode,
                        @Param("keyword") String keyword);

    /** 会诊分页（对应 POST /patient/inpatient/nutrition/consultListPage）。 */
    @Select("""
            <script>
            SELECT c.consultation_id AS consultationId, c.consultation_no AS consultationNo,
                   c.patient_id AS patientId, c.admission_id AS admissionId, c.from_dept_id AS fromDeptId,
                   c.apply_doctor_id AS applyDoctorId, c.apply_doctor_name AS applyDoctorName,
                   c.to_dept_id AS toDeptId, c.consult_type AS consultType, c.consult_category AS consultCategory,
                   c.is_urgent AS isUrgent, c.reason AS reason, c.apply_time AS applyTime,
                   c.consult_time AS consultTime, c.consult_status AS consultStatus, c.accept_time AS acceptTime,
                   c.accept_doctor_id AS acceptDoctorId, c.accept_doctor_name AS acceptDoctorName,
                   c.finish_time AS finishTime, c.record_id AS recordId, c.cancel_reason AS cancelReason,
                   c.conclusion AS conclusion, c.remark AS remark,
                   p.patient_name AS patientName, p.patient_no AS patientNo, a.admission_no AS admissionNo,
                   b.bed_no AS bedNo, fd.dept_name AS fromDeptName, td.dept_name AS toDeptName
            FROM hn_biz_his.biz_consultation c
            LEFT JOIN hn_biz_his.biz_patient p ON p.id = c.patient_id AND p.del_flag = 0
            LEFT JOIN hn_biz_his.biz_admission a ON a.admission_id = c.admission_id AND a.del_flag = 0
            LEFT JOIN hn_biz_his.sys_bed b ON b.bed_id = a.bed_id AND b.del_flag = 0
            LEFT JOIN hn_biz_his.sys_department fd ON fd.id = c.from_dept_id AND fd.del_flag = 0
            LEFT JOIN hn_biz_his.sys_department td ON td.id = c.to_dept_id AND td.del_flag = 0
            WHERE c.del_flag = 0
              AND (#{admissionId} IS NULL OR c.admission_id = #{admissionId})
              AND (#{patientId} IS NULL OR c.patient_id = #{patientId})
              AND (#{fromDeptId} IS NULL OR c.from_dept_id = #{fromDeptId})
              AND (#{toDeptId} IS NULL OR c.to_dept_id = #{toDeptId})
              AND (#{consultStatus} IS NULL OR c.consult_status = #{consultStatus})
              AND (#{consultType} IS NULL OR c.consult_type = #{consultType})
              AND (#{consultCategory} IS NULL OR c.consult_category = #{consultCategory})
              AND (#{isUrgent} IS NULL OR c.is_urgent = #{isUrgent})
              AND (#{unfinishedOnly} IS NULL OR #{unfinishedOnly} = 0 OR c.consult_status IN (0, 3))
              AND (#{keyword} IS NULL OR #{keyword} = ''
                   OR c.consultation_no LIKE CONCAT('%', #{keyword}, '%')
                   OR c.reason LIKE CONCAT('%', #{keyword}, '%')
                   OR p.patient_name LIKE CONCAT('%', #{keyword}, '%')
                   OR p.patient_no LIKE CONCAT('%', #{keyword}, '%'))
            ORDER BY FIELD(c.consult_status, 0, 3, 1, 2), c.is_urgent DESC, c.apply_time DESC,
                     c.consultation_id DESC
            LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> consultationPage(@Param("admissionId") Long admissionId,
                                               @Param("patientId") Long patientId,
                                               @Param("fromDeptId") Long fromDeptId,
                                               @Param("toDeptId") Long toDeptId,
                                               @Param("consultStatus") Integer consultStatus,
                                               @Param("consultType") Integer consultType,
                                               @Param("consultCategory") Integer consultCategory,
                                               @Param("isUrgent") Integer isUrgent,
                                               @Param("unfinishedOnly") Integer unfinishedOnly,
                                               @Param("keyword") String keyword,
                                               @Param("offset") int offset, @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*)
            FROM hn_biz_his.biz_consultation c
            LEFT JOIN hn_biz_his.biz_patient p ON p.id = c.patient_id AND p.del_flag = 0
            WHERE c.del_flag = 0
              AND (#{admissionId} IS NULL OR c.admission_id = #{admissionId})
              AND (#{patientId} IS NULL OR c.patient_id = #{patientId})
              AND (#{fromDeptId} IS NULL OR c.from_dept_id = #{fromDeptId})
              AND (#{toDeptId} IS NULL OR c.to_dept_id = #{toDeptId})
              AND (#{consultStatus} IS NULL OR c.consult_status = #{consultStatus})
              AND (#{consultType} IS NULL OR c.consult_type = #{consultType})
              AND (#{consultCategory} IS NULL OR c.consult_category = #{consultCategory})
              AND (#{isUrgent} IS NULL OR c.is_urgent = #{isUrgent})
              AND (#{unfinishedOnly} IS NULL OR #{unfinishedOnly} = 0 OR c.consult_status IN (0, 3))
              AND (#{keyword} IS NULL OR #{keyword} = ''
                   OR c.consultation_no LIKE CONCAT('%', #{keyword}, '%')
                   OR c.reason LIKE CONCAT('%', #{keyword}, '%')
                   OR p.patient_name LIKE CONCAT('%', #{keyword}, '%')
                   OR p.patient_no LIKE CONCAT('%', #{keyword}, '%'))
            </script>
            """)
    long consultationCount(@Param("admissionId") Long admissionId,
                           @Param("patientId") Long patientId,
                           @Param("fromDeptId") Long fromDeptId,
                           @Param("toDeptId") Long toDeptId,
                           @Param("consultStatus") Integer consultStatus,
                           @Param("consultType") Integer consultType,
                           @Param("consultCategory") Integer consultCategory,
                           @Param("isUrgent") Integer isUrgent,
                           @Param("unfinishedOnly") Integer unfinishedOnly,
                           @Param("keyword") String keyword);

    // ── 设备档案 / 维保 / 物联网 ─────────────────────────────

    /**
     * 设备台账分页（对应 POST /equipment/equipment/listPage）。
     *
     * <p>派生口径同 EquipmentServiceImpl#toVo：下次维保 = 最近维保日 + 周期（周期 >0 才算），
     * 计量临期/过期取该设备最新一条计量记录的 valid_until。
     */
    @Select("""
            <script>
            SELECT e.id AS id, e.equipment_code AS equipmentCode, e.equipment_name AS equipmentName,
                   e.category AS category, e.dept_id AS deptId, e.dept_name AS deptName, e.brand AS brand,
                   e.model AS model, e.serial_no AS serialNo, e.supplier_id AS supplierId,
                   e.supplier_name AS supplierName, e.purchase_date AS purchaseDate,
                   e.purchase_price AS purchasePrice, e.status AS status, e.rentable AS rentable,
                   e.maintain_cycle_days AS maintainCycleDays, e.last_maintain_date AS lastMaintainDate,
                   e.warranty_end AS warrantyEnd, e.remark AS remark, e.create_time AS createTime,
                   CASE WHEN e.last_maintain_date IS NOT NULL AND e.maintain_cycle_days > 0
                        THEN DATE_ADD(e.last_maintain_date, INTERVAL e.maintain_cycle_days DAY) END
                       AS nextMaintainDate,
                   (SELECT m.valid_until FROM hn_biz_his.biz_equipment_metering m
                     WHERE m.equipment_id = e.id AND m.del_flag = 0
                     ORDER BY m.valid_until DESC, m.id DESC LIMIT 1) AS meteringValidUntil
            FROM hn_biz_his.sys_equipment e
            WHERE e.del_flag = 0
              AND (#{category} IS NULL OR e.category = #{category})
              AND (#{status} IS NULL OR e.status = #{status})
              AND (#{rentable} IS NULL OR e.rentable = #{rentable})
              AND (#{keyword} IS NULL OR #{keyword} = ''
                   OR e.equipment_code LIKE CONCAT('%', #{keyword}, '%')
                   OR e.equipment_name LIKE CONCAT('%', #{keyword}, '%')
                   OR e.model LIKE CONCAT('%', #{keyword}, '%')
                   OR e.serial_no LIKE CONCAT('%', #{keyword}, '%')
                   OR e.dept_name LIKE CONCAT('%', #{keyword}, '%'))
            ORDER BY e.id DESC
            LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> equipmentPage(@Param("keyword") String keyword,
                                            @Param("category") Integer category,
                                            @Param("status") Integer status,
                                            @Param("rentable") Integer rentable,
                                            @Param("offset") int offset, @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.sys_equipment e
            WHERE e.del_flag = 0
              AND (#{category} IS NULL OR e.category = #{category})
              AND (#{status} IS NULL OR e.status = #{status})
              AND (#{rentable} IS NULL OR e.rentable = #{rentable})
              AND (#{keyword} IS NULL OR #{keyword} = ''
                   OR e.equipment_code LIKE CONCAT('%', #{keyword}, '%')
                   OR e.equipment_name LIKE CONCAT('%', #{keyword}, '%')
                   OR e.model LIKE CONCAT('%', #{keyword}, '%')
                   OR e.serial_no LIKE CONCAT('%', #{keyword}, '%')
                   OR e.dept_name LIKE CONCAT('%', #{keyword}, '%'))
            </script>
            """)
    long equipmentCount(@Param("keyword") String keyword,
                        @Param("category") Integer category,
                        @Param("status") Integer status,
                        @Param("rentable") Integer rentable);

    /**
     * 维保计划分页（对应 POST /equipment/maintain/plan/listPage）。
     *
     * <p>{@code overdueOnly=1} 同 HIS：plan_date 早于今天且状态仍是待执行(1)/已派工(2)。
     */
    @Select("""
            <script>
            SELECT p.id AS id, p.plan_year AS planYear, p.plan_month AS planMonth,
                   p.equipment_id AS equipmentId, p.equipment_code AS equipmentCode,
                   p.equipment_name AS equipmentName, p.dept_id AS deptId, p.dept_name AS deptName,
                   p.maintain_type AS maintainType, p.cycle_days AS cycleDays, p.plan_date AS planDate,
                   p.responsible AS responsible, p.budget AS budget, p.status AS status,
                   p.order_id AS orderId, p.remark AS remark
            FROM hn_biz_his.biz_equipment_maintain_plan p
            WHERE p.del_flag = 0
              AND (#{planYear} IS NULL OR p.plan_year = #{planYear})
              AND (#{planMonth} IS NULL OR p.plan_month = #{planMonth})
              AND (#{deptId} IS NULL OR p.dept_id = #{deptId})
              AND (#{status} IS NULL OR p.status = #{status})
              AND (#{overdueOnly} IS NULL OR #{overdueOnly} = 0
                   OR (p.plan_date &lt; CURDATE() AND p.status IN (1, 2)))
              AND (#{keyword} IS NULL OR #{keyword} = ''
                   OR p.equipment_name LIKE CONCAT('%', #{keyword}, '%')
                   OR p.equipment_code LIKE CONCAT('%', #{keyword}, '%')
                   OR p.dept_name LIKE CONCAT('%', #{keyword}, '%'))
            ORDER BY p.plan_date ASC, p.equipment_code ASC
            LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> maintainPlanPage(@Param("planYear") Integer planYear,
                                               @Param("planMonth") Integer planMonth,
                                               @Param("deptId") Long deptId,
                                               @Param("status") Integer status,
                                               @Param("overdueOnly") Boolean overdueOnly,
                                               @Param("keyword") String keyword,
                                               @Param("offset") int offset, @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_equipment_maintain_plan p
            WHERE p.del_flag = 0
              AND (#{planYear} IS NULL OR p.plan_year = #{planYear})
              AND (#{planMonth} IS NULL OR p.plan_month = #{planMonth})
              AND (#{deptId} IS NULL OR p.dept_id = #{deptId})
              AND (#{status} IS NULL OR p.status = #{status})
              AND (#{overdueOnly} IS NULL OR #{overdueOnly} = 0
                   OR (p.plan_date &lt; CURDATE() AND p.status IN (1, 2)))
              AND (#{keyword} IS NULL OR #{keyword} = ''
                   OR p.equipment_name LIKE CONCAT('%', #{keyword}, '%')
                   OR p.equipment_code LIKE CONCAT('%', #{keyword}, '%')
                   OR p.dept_name LIKE CONCAT('%', #{keyword}, '%'))
            </script>
            """)
    long maintainPlanCount(@Param("planYear") Integer planYear,
                           @Param("planMonth") Integer planMonth,
                           @Param("deptId") Long deptId,
                           @Param("status") Integer status,
                           @Param("overdueOnly") Boolean overdueOnly,
                           @Param("keyword") String keyword);

    /** 维保工单分页（对应 POST /equipment/maintain/order/listPage）。 */
    @Select("""
            <script>
            SELECT o.id AS id, o.order_no AS orderNo, o.plan_id AS planId, o.equipment_id AS equipmentId,
                   o.equipment_code AS equipmentCode, o.equipment_name AS equipmentName, o.dept_id AS deptId,
                   o.dept_name AS deptName, o.maintain_type AS maintainType, o.responsible AS responsible,
                   o.assigner_name AS assignerName, o.handler_name AS handlerName, o.plan_date AS planDate,
                   o.finish_date AS finishDate, o.status AS status, o.maintain_id AS maintainId,
                   o.cost AS cost, o.maintain_result AS maintainResult, o.overdue_days AS overdueDays
            FROM hn_biz_his.biz_equipment_maintain_order o
            WHERE o.del_flag = 0
              AND (#{status} IS NULL OR o.status = #{status})
              AND (#{responsible} IS NULL OR o.responsible = #{responsible})
              AND (#{deptId} IS NULL OR o.dept_id = #{deptId})
              AND (#{planYear} IS NULL OR (o.plan_date &gt;= MAKEDATE(#{planYear}, 1)
                                          AND o.plan_date &lt; MAKEDATE(#{planYear} + 1, 1)))
              AND (#{keyword} IS NULL OR #{keyword} = ''
                   OR o.equipment_name LIKE CONCAT('%', #{keyword}, '%')
                   OR o.equipment_code LIKE CONCAT('%', #{keyword}, '%')
                   OR o.order_no LIKE CONCAT('%', #{keyword}, '%'))
            ORDER BY o.status ASC, o.plan_date ASC, o.id DESC
            LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> maintainOrderPage(@Param("status") Integer status,
                                                @Param("planYear") Integer planYear,
                                                @Param("responsible") Integer responsible,
                                                @Param("deptId") Long deptId,
                                                @Param("keyword") String keyword,
                                                @Param("offset") int offset, @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_equipment_maintain_order o
            WHERE o.del_flag = 0
              AND (#{status} IS NULL OR o.status = #{status})
              AND (#{responsible} IS NULL OR o.responsible = #{responsible})
              AND (#{deptId} IS NULL OR o.dept_id = #{deptId})
              AND (#{planYear} IS NULL OR (o.plan_date &gt;= MAKEDATE(#{planYear}, 1)
                                          AND o.plan_date &lt; MAKEDATE(#{planYear} + 1, 1)))
              AND (#{keyword} IS NULL OR #{keyword} = ''
                   OR o.equipment_name LIKE CONCAT('%', #{keyword}, '%')
                   OR o.equipment_code LIKE CONCAT('%', #{keyword}, '%')
                   OR o.order_no LIKE CONCAT('%', #{keyword}, '%'))
            </script>
            """)
    long maintainOrderCount(@Param("status") Integer status,
                            @Param("planYear") Integer planYear,
                            @Param("responsible") Integer responsible,
                            @Param("deptId") Long deptId,
                            @Param("keyword") String keyword);

    /**
     * 物联网设备事件分页（对应 POST /iot/event/listPage）。
     *
     * <p>HIS 侧按岗位科室子树收口；这里不做科室过滤（读方只有设备科/护士站会话，全院看得到）。
     */
    @Select("""
            <script>
            SELECT e.id AS id, e.device_no AS deviceNo, e.device_type AS deviceType, e.dept_id AS deptId,
                   e.dept_name AS deptName, e.ward_id AS wardId, e.ward_name AS wardName, e.bed_no AS bedNo,
                   e.location AS location, e.event_code AS eventCode, e.level AS level, e.detail AS detail,
                   e.data_json AS dataJson, e.seq AS seq, e.ts AS ts, e.handled_flag AS handledFlag,
                   e.handle_by AS handleBy, e.handle_time AS handleTime, e.handle_remark AS handleRemark,
                   e.create_time AS createTime
            FROM hn_biz_his.biz_iot_event e
            WHERE 1 = 1
              AND (#{deviceType} IS NULL OR #{deviceType} = '' OR e.device_type = #{deviceType})
              AND (#{deviceNo} IS NULL OR #{deviceNo} = '' OR e.device_no = #{deviceNo})
              AND (#{handledFlag} IS NULL OR e.handled_flag = #{handledFlag})
              AND (#{minLevel} IS NULL OR e.level &gt;= #{minLevel})
              AND (#{startTime} IS NULL OR e.ts &gt;= #{startTime})
              AND (#{endTime} IS NULL OR e.ts &lt;= #{endTime})
            ORDER BY e.ts DESC, e.id DESC
            LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> iotEventPage(@Param("deviceType") String deviceType,
                                           @Param("deviceNo") String deviceNo,
                                           @Param("handledFlag") Integer handledFlag,
                                           @Param("minLevel") Integer minLevel,
                                           @Param("startTime") String startTime,
                                           @Param("endTime") String endTime,
                                           @Param("offset") int offset, @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_iot_event e
            WHERE 1 = 1
              AND (#{deviceType} IS NULL OR #{deviceType} = '' OR e.device_type = #{deviceType})
              AND (#{deviceNo} IS NULL OR #{deviceNo} = '' OR e.device_no = #{deviceNo})
              AND (#{handledFlag} IS NULL OR e.handled_flag = #{handledFlag})
              AND (#{minLevel} IS NULL OR e.level &gt;= #{minLevel})
              AND (#{startTime} IS NULL OR e.ts &gt;= #{startTime})
              AND (#{endTime} IS NULL OR e.ts &lt;= #{endTime})
            </script>
            """)
    long iotEventCount(@Param("deviceType") String deviceType,
                       @Param("deviceNo") String deviceNo,
                       @Param("handledFlag") Integer handledFlag,
                       @Param("minLevel") Integer minLevel,
                       @Param("startTime") String startTime,
                       @Param("endTime") String endTime);

    /** 共享设备租借申请单分页（对应 POST /iot/deviceRental/listPage）。 */
    @Select("""
            <script>
            SELECT o.id AS id, o.order_no AS orderNo, o.applicant_dept_id AS applicantDeptId,
                   o.applicant_dept_name AS applicantDeptName, o.applicant_id AS applicantId,
                   o.applicant_name AS applicantName, o.patient_id AS patientId,
                   o.admission_id AS admissionId, o.patient_name AS patientName, o.bed_no AS bedNo,
                   o.ward_id AS wardId, o.ward_name AS wardName, o.purpose AS purpose, o.urgency AS urgency,
                   o.expect_return_time AS expectReturnTime, o.delivery_place AS deliveryPlace,
                   o.status AS status, o.approve_by AS approveBy, o.approve_time AS approveTime,
                   o.approve_remark AS approveRemark, o.issue_by AS issueBy, o.issue_time AS issueTime,
                   o.return_time AS returnTime, o.return_reason AS returnReason, o.accept_time AS acceptTime,
                   o.accept_remark AS acceptRemark, o.remark AS remark, o.create_time AS createTime
            FROM hn_biz_his.biz_device_rental_order o
            WHERE o.del_flag = 0
              AND (#{status} IS NULL OR o.status = #{status})
              AND (#{keyword} IS NULL OR #{keyword} = ''
                   OR o.order_no LIKE CONCAT('%', #{keyword}, '%')
                   OR o.patient_name LIKE CONCAT('%', #{keyword}, '%')
                   OR o.bed_no LIKE CONCAT('%', #{keyword}, '%')
                   OR o.applicant_name LIKE CONCAT('%', #{keyword}, '%')
                   OR o.applicant_dept_name LIKE CONCAT('%', #{keyword}, '%'))
            ORDER BY o.create_time DESC, o.id DESC
            LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> deviceRentalPage(@Param("status") Integer status,
                                               @Param("keyword") String keyword,
                                               @Param("offset") int offset, @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_device_rental_order o
            WHERE o.del_flag = 0
              AND (#{status} IS NULL OR o.status = #{status})
              AND (#{keyword} IS NULL OR #{keyword} = ''
                   OR o.order_no LIKE CONCAT('%', #{keyword}, '%')
                   OR o.patient_name LIKE CONCAT('%', #{keyword}, '%')
                   OR o.bed_no LIKE CONCAT('%', #{keyword}, '%')
                   OR o.applicant_name LIKE CONCAT('%', #{keyword}, '%')
                   OR o.applicant_dept_name LIKE CONCAT('%', #{keyword}, '%'))
            </script>
            """)
    long deviceRentalCount(@Param("status") Integer status, @Param("keyword") String keyword);

    /** 体检套餐分页（同 CheckupServiceImpl#packagePage：关键字匹套餐名，status/reviewStatus 等值，id 倒序）。 */
    @Select("""
            <script>
            SELECT p.id, p.package_name, p.package_code, p.gender_limit, p.price, p.list_price,
                   p.discount_rate, p.floor_rate, p.description, p.status, p.review_status,
                   p.submit_by, p.submit_time, p.approve_by, p.approve_time, p.approve_opinion, p.remark
              FROM hn_biz_his.sys_checkup_package p
             WHERE p.del_flag = 0
               AND (#{status} IS NULL OR p.status = #{status})
               AND (#{reviewStatus} IS NULL OR p.review_status = #{reviewStatus})
               AND (#{keyword} IS NULL OR #{keyword} = ''
                    OR p.package_name LIKE CONCAT('%', #{keyword}, '%'))
             ORDER BY p.id DESC
             LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> checkupPackagePage(@Param("status") Integer status,
                                                 @Param("reviewStatus") Integer reviewStatus,
                                                 @Param("keyword") String keyword,
                                                 @Param("offset") int offset, @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.sys_checkup_package p
             WHERE p.del_flag = 0
               AND (#{status} IS NULL OR p.status = #{status})
               AND (#{reviewStatus} IS NULL OR p.review_status = #{reviewStatus})
               AND (#{keyword} IS NULL OR #{keyword} = ''
                    OR p.package_name LIKE CONCAT('%', #{keyword}, '%'))
            </script>
            """)
    long checkupPackageCount(@Param("status") Integer status,
                             @Param("reviewStatus") Integer reviewStatus,
                             @Param("keyword") String keyword);

    /**
     * 体检登记分页（同 CheckupServiceImpl#recordPage）。
     * 项目数/异常数/待查数按明细现算（group_cnt 用 group_name 空则退 item_name 去重），
     * 报告状态按 biz_checkup_report 关联（一登记一份报告）。
     */
    @Select("""
            <script>
            SELECT r.id, r.record_no, r.patient_id, r.patient_name, r.gender, r.age, r.phone,
                   r.person_type, r.package_id, r.package_name, r.total_amount, r.checkup_date,
                   r.record_status, r.conclusion, r.doctor_name, r.report_time, r.remark,
                   COALESCE(s.group_cnt, 0) AS group_cnt,
                   COALESCE(s.item_cnt, 0) AS item_cnt,
                   COALESCE(s.abnormal_cnt, 0) AS abnormal_cnt,
                   COALESCE(s.pending_cnt, 0) AS pending_cnt,
                   p.id AS report_id, p.report_no, p.report_status, p.suggestion,
                   p.write_by, p.write_time, p.audit_by, p.audit_time, p.audit_opinion,
                   p.issue_time, p.abnormal_summary, p.infectious_summary
              FROM hn_biz_his.biz_checkup_record r
              LEFT JOIN (SELECT record_id,
                                COUNT(DISTINCT COALESCE(NULLIF(group_name, ''), item_name)) AS group_cnt,
                                COUNT(*) AS item_cnt,
                                SUM(abnormal_flag = 1) AS abnormal_cnt,
                                SUM(abnormal_flag = 2) AS pending_cnt
                           FROM hn_biz_his.biz_checkup_result
                          WHERE del_flag = 0
                          GROUP BY record_id) s ON s.record_id = r.id
              LEFT JOIN hn_biz_his.biz_checkup_report p ON p.record_id = r.id AND p.del_flag = 0
             WHERE r.del_flag = 0
               AND (#{recordStatus} IS NULL OR r.record_status = #{recordStatus})
               AND (#{personType} IS NULL OR r.person_type = #{personType})
               AND (#{checkupDate} IS NULL OR r.checkup_date = #{checkupDate})
               AND (#{keyword} IS NULL OR #{keyword} = ''
                    OR r.patient_name LIKE CONCAT('%', #{keyword}, '%')
                    OR r.record_no LIKE CONCAT('%', #{keyword}, '%'))
               AND (#{abnormalOnly} = 0 OR EXISTS (SELECT 1 FROM hn_biz_his.biz_checkup_result ar
                      WHERE ar.record_id = r.id AND ar.del_flag = 0 AND ar.abnormal_flag &lt;&gt; 0))
               AND (#{reportStatus} IS NULL OR EXISTS (SELECT 1 FROM hn_biz_his.biz_checkup_report arp
                      WHERE arp.record_id = r.id AND arp.del_flag = 0
                        AND arp.report_status = #{reportStatus}))
             ORDER BY r.checkup_date DESC, r.id DESC
             LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> checkupRecordPage(@Param("recordStatus") Integer recordStatus,
                                                @Param("personType") Integer personType,
                                                @Param("checkupDate") String checkupDate,
                                                @Param("keyword") String keyword,
                                                @Param("abnormalOnly") int abnormalOnly,
                                                @Param("reportStatus") Integer reportStatus,
                                                @Param("offset") int offset, @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*)
              FROM hn_biz_his.biz_checkup_record r
             WHERE r.del_flag = 0
               AND (#{recordStatus} IS NULL OR r.record_status = #{recordStatus})
               AND (#{personType} IS NULL OR r.person_type = #{personType})
               AND (#{checkupDate} IS NULL OR r.checkup_date = #{checkupDate})
               AND (#{keyword} IS NULL OR #{keyword} = ''
                    OR r.patient_name LIKE CONCAT('%', #{keyword}, '%')
                    OR r.record_no LIKE CONCAT('%', #{keyword}, '%'))
               AND (#{abnormalOnly} = 0 OR EXISTS (SELECT 1 FROM hn_biz_his.biz_checkup_result ar
                      WHERE ar.record_id = r.id AND ar.del_flag = 0 AND ar.abnormal_flag &lt;&gt; 0))
               AND (#{reportStatus} IS NULL OR EXISTS (SELECT 1 FROM hn_biz_his.biz_checkup_report arp
                      WHERE arp.record_id = r.id AND arp.del_flag = 0
                        AND arp.report_status = #{reportStatus}))
            </script>
            """)
    long checkupRecordCount(@Param("recordStatus") Integer recordStatus,
                            @Param("personType") Integer personType,
                            @Param("checkupDate") String checkupDate,
                            @Param("keyword") String keyword,
                            @Param("abnormalOnly") int abnormalOnly,
                            @Param("reportStatus") Integer reportStatus);

    /**
     * 危急值分页（同 CriticalValueServiceImpl#listPage）。
     * 刻意不复刻 deptScope 收口：simlab 只用检验科/医生自己的会话拉单，收口会让「患者页签看不见」的旧坑复现。
     */
    @Select("""
            <script>
            SELECT v.*
              FROM hn_biz_his.biz_critical_value v
             WHERE v.del_flag = 0
               AND (#{patientId} IS NULL OR v.patient_id = #{patientId})
               AND (#{status} IS NULL OR v.status = #{status})
               AND (#{criticalType} IS NULL OR v.critical_type = #{criticalType})
               AND (#{keyword} IS NULL OR #{keyword} = ''
                    OR v.critical_no LIKE CONCAT('%', #{keyword}, '%')
                    OR v.patient_name LIKE CONCAT('%', #{keyword}, '%')
                    OR v.item_name LIKE CONCAT('%', #{keyword}, '%'))
               AND (#{startDate} IS NULL OR #{startDate} = ''
                    OR v.report_time &gt;= CONCAT(#{startDate}, ' 00:00:00'))
               AND (#{endDate} IS NULL OR #{endDate} = ''
                    OR v.report_time &lt;= CONCAT(#{endDate}, ' 23:59:59'))
               AND (#{overdueOnly} = 0 OR (v.status IN (1, 2)
                    AND v.deadline_time IS NOT NULL AND v.deadline_time &lt; NOW()))
             ORDER BY v.status ASC, v.report_time DESC
             LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> criticalValuePage(@Param("patientId") Long patientId,
                                                @Param("status") Integer status,
                                                @Param("criticalType") Integer criticalType,
                                                @Param("keyword") String keyword,
                                                @Param("startDate") String startDate,
                                                @Param("endDate") String endDate,
                                                @Param("overdueOnly") int overdueOnly,
                                                @Param("offset") int offset, @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*)
              FROM hn_biz_his.biz_critical_value v
             WHERE v.del_flag = 0
               AND (#{patientId} IS NULL OR v.patient_id = #{patientId})
               AND (#{status} IS NULL OR v.status = #{status})
               AND (#{criticalType} IS NULL OR v.critical_type = #{criticalType})
               AND (#{keyword} IS NULL OR #{keyword} = ''
                    OR v.critical_no LIKE CONCAT('%', #{keyword}, '%')
                    OR v.patient_name LIKE CONCAT('%', #{keyword}, '%')
                    OR v.item_name LIKE CONCAT('%', #{keyword}, '%'))
               AND (#{startDate} IS NULL OR #{startDate} = ''
                    OR v.report_time &gt;= CONCAT(#{startDate}, ' 00:00:00'))
               AND (#{endDate} IS NULL OR #{endDate} = ''
                    OR v.report_time &lt;= CONCAT(#{endDate}, ' 23:59:59'))
               AND (#{overdueOnly} = 0 OR (v.status IN (1, 2)
                    AND v.deadline_time IS NOT NULL AND v.deadline_time &lt; NOW()))
            </script>
            """)
    long criticalValueCount(@Param("patientId") Long patientId,
                            @Param("status") Integer status,
                            @Param("criticalType") Integer criticalType,
                            @Param("keyword") String keyword,
                            @Param("startDate") String startDate,
                            @Param("endDate") String endDate,
                            @Param("overdueOnly") int overdueOnly);

    /** 血库库存分页（同 BloodServiceImpl#inventoryPage；文案走字典 join，口径与 dictCacheService 一致）。 */
    @Select("""
            <script>
            SELECT b.*,
                   bt.dict_label AS blood_type_text,
                   rh.dict_label AS rh_type_text,
                   cp.dict_label AS component_type_text,
                   st.dict_label AS status_text,
                   so.dict_label AS source_type_text,
                   DATEDIFF(b.expire_date, CURDATE()) AS expire_days
              FROM hn_biz_his.biz_blood_inventory b
              LEFT JOIN hn_biz_his.sys_dict_data bt
                     ON bt.dict_type = 'his_blood_type' AND bt.dict_value = CAST(b.blood_type AS CHAR)
                    AND bt.del_flag = 0
              LEFT JOIN hn_biz_his.sys_dict_data rh
                     ON rh.dict_type = 'his_blood_rh' AND rh.dict_value = CAST(b.rh_type AS CHAR)
                    AND rh.del_flag = 0
              LEFT JOIN hn_biz_his.sys_dict_data cp
                     ON cp.dict_type = 'his_blood_component' AND cp.dict_value = CAST(b.component_type AS CHAR)
                    AND cp.del_flag = 0
              LEFT JOIN hn_biz_his.sys_dict_data st
                     ON st.dict_type = 'his_blood_inventory_status' AND st.dict_value = CAST(b.status AS CHAR)
                    AND st.del_flag = 0
              LEFT JOIN hn_biz_his.sys_dict_data so
                     ON so.dict_type = 'his_blood_source_type' AND so.dict_value = CAST(b.source_type AS CHAR)
                    AND so.del_flag = 0
             WHERE b.del_flag = 0
               AND (#{bagNo} IS NULL OR #{bagNo} = '' OR b.bag_no = #{bagNo})
               AND (#{bloodType} IS NULL OR b.blood_type = #{bloodType})
               AND (#{rhType} IS NULL OR b.rh_type = #{rhType})
               AND (#{componentType} IS NULL OR b.component_type = #{componentType})
               AND (#{status} IS NULL OR b.status = #{status})
               AND (#{storageLoc} IS NULL OR #{storageLoc} = ''
                    OR b.storage_loc LIKE CONCAT('%', #{storageLoc}, '%'))
               AND (#{expireWithinDays} IS NULL OR (b.expire_date IS NOT NULL
                    AND b.expire_date &lt;= DATE_ADD(CURDATE(), INTERVAL #{expireWithinDays} DAY)))
             ORDER BY b.expire_date ASC, b.id DESC
             LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> bloodInventoryPage(@Param("bagNo") String bagNo,
                                                 @Param("bloodType") Integer bloodType,
                                                 @Param("rhType") Integer rhType,
                                                 @Param("componentType") Integer componentType,
                                                 @Param("status") Integer status,
                                                 @Param("storageLoc") String storageLoc,
                                                 @Param("expireWithinDays") Integer expireWithinDays,
                                                 @Param("offset") int offset, @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*)
              FROM hn_biz_his.biz_blood_inventory b
             WHERE b.del_flag = 0
               AND (#{bagNo} IS NULL OR #{bagNo} = '' OR b.bag_no = #{bagNo})
               AND (#{bloodType} IS NULL OR b.blood_type = #{bloodType})
               AND (#{rhType} IS NULL OR b.rh_type = #{rhType})
               AND (#{componentType} IS NULL OR b.component_type = #{componentType})
               AND (#{status} IS NULL OR b.status = #{status})
               AND (#{storageLoc} IS NULL OR #{storageLoc} = ''
                    OR b.storage_loc LIKE CONCAT('%', #{storageLoc}, '%'))
               AND (#{expireWithinDays} IS NULL OR (b.expire_date IS NOT NULL
                    AND b.expire_date &lt;= DATE_ADD(CURDATE(), INTERVAL #{expireWithinDays} DAY)))
            </script>
            """)
    long bloodInventoryCount(@Param("bagNo") String bagNo,
                             @Param("bloodType") Integer bloodType,
                             @Param("rhType") Integer rhType,
                             @Param("componentType") Integer componentType,
                             @Param("status") Integer status,
                             @Param("storageLoc") String storageLoc,
                             @Param("expireWithinDays") Integer expireWithinDays);

    /** 检查预约台账分页（同 ExamAppointmentServiceImpl#apptFilter；状态文案走 his_exam_appoint_status 字典）。 */
    @Select("""
            <script>
            SELECT v.*,
                   dict.dict_label AS status_text,
                   CONCAT(v.start_time, '-', v.end_time) AS time_range
              FROM hn_biz_his.biz_exam_appointment v
              LEFT JOIN hn_biz_his.sys_dict_data dict
                     ON dict.dict_type = 'his_exam_appoint_status'
                    AND dict.dict_value = CAST(v.status AS CHAR) AND dict.del_flag = 0
             WHERE v.del_flag = 0
               AND (#{apptNo} IS NULL OR #{apptNo} = '' OR v.appt_no = #{apptNo})
               AND (#{keyword} IS NULL OR #{keyword} = ''
                    OR v.patient_name LIKE CONCAT('%', #{keyword}, '%')
                    OR v.appt_no LIKE CONCAT('%', #{keyword}, '%')
                    OR v.item_name LIKE CONCAT('%', #{keyword}, '%')
                    OR v.device_name LIKE CONCAT('%', #{keyword}, '%'))
               AND (#{patientId} IS NULL OR v.patient_id = #{patientId})
               AND (#{deviceId} IS NULL OR v.device_id = #{deviceId})
               AND (#{examDeptId} IS NULL OR v.exam_dept_id = #{examDeptId})
               AND (#{status} IS NULL OR v.status = #{status})
               AND (#{startDate} IS NULL OR #{startDate} = '' OR v.exam_date &gt;= #{startDate})
               AND (#{endDate} IS NULL OR #{endDate} = '' OR v.exam_date &lt;= #{endDate})
               AND (#{deviceType} IS NULL OR v.device_id IN (
                     SELECT d.id FROM hn_biz_his.biz_exam_device d
                      WHERE d.device_type = #{deviceType} AND d.del_flag = 0))
             ORDER BY v.exam_date DESC, v.start_time ASC
             LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> examAppointPage(@Param("apptNo") String apptNo,
                                              @Param("keyword") String keyword,
                                              @Param("patientId") Long patientId,
                                              @Param("deviceId") Long deviceId,
                                              @Param("examDeptId") Long examDeptId,
                                              @Param("status") Integer status,
                                              @Param("startDate") String startDate,
                                              @Param("endDate") String endDate,
                                              @Param("deviceType") Integer deviceType,
                                              @Param("offset") int offset, @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*)
              FROM hn_biz_his.biz_exam_appointment v
             WHERE v.del_flag = 0
               AND (#{apptNo} IS NULL OR #{apptNo} = '' OR v.appt_no = #{apptNo})
               AND (#{keyword} IS NULL OR #{keyword} = ''
                    OR v.patient_name LIKE CONCAT('%', #{keyword}, '%')
                    OR v.appt_no LIKE CONCAT('%', #{keyword}, '%')
                    OR v.item_name LIKE CONCAT('%', #{keyword}, '%')
                    OR v.device_name LIKE CONCAT('%', #{keyword}, '%'))
               AND (#{patientId} IS NULL OR v.patient_id = #{patientId})
               AND (#{deviceId} IS NULL OR v.device_id = #{deviceId})
               AND (#{examDeptId} IS NULL OR v.exam_dept_id = #{examDeptId})
               AND (#{status} IS NULL OR v.status = #{status})
               AND (#{startDate} IS NULL OR #{startDate} = '' OR v.exam_date &gt;= #{startDate})
               AND (#{endDate} IS NULL OR #{endDate} = '' OR v.exam_date &lt;= #{endDate})
               AND (#{deviceType} IS NULL OR v.device_id IN (
                     SELECT d.id FROM hn_biz_his.biz_exam_device d
                      WHERE d.device_type = #{deviceType} AND d.del_flag = 0))
            </script>
            """)
    long examAppointCount(@Param("apptNo") String apptNo,
                          @Param("keyword") String keyword,
                          @Param("patientId") Long patientId,
                          @Param("deviceId") Long deviceId,
                          @Param("examDeptId") Long examDeptId,
                          @Param("status") Integer status,
                          @Param("startDate") String startDate,
                          @Param("endDate") String endDate,
                          @Param("deviceType") Integer deviceType);

    /**
     * 待预约检查申请分页（同 ExamAppointmentServiceImpl#pendingListPage）。
     * 申请单事实在病历域 biz_inspection_apply：取「已提交(1)/已缴费(2) 且本模块无在办预约」，
     * 排得上号（bookable）= 项目在库且启用且参与预约且有一台在售设备承接。
     */
    @Select("""
            <script>
            SELECT a.id AS apply_id, a.apply_no, a.patient_id, a.patient_no, a.patient_name,
                   a.gender, a.age, a.visit_date, a.dept_name AS apply_dept_name, a.doctor_name,
                   a.inspection_item_id AS item_id, a.inspection_item_code AS item_code,
                   a.inspection_item_name AS item_name, a.body_part, a.price, a.is_emergency,
                   a.apply_status,
                   it.duration AS exam_minutes,
                   it.status AS item_status,
                   it.is_appointment AS item_appointment,
                   COALESCE(di.device_cnt, 0) AS device_count,
                   dict.dict_label AS apply_status_text,
                   ac.id AS active_appt_id, ac.appt_no AS active_appt_no,
                   ac.exam_date AS active_exam_date,
                   CONCAT(ac.start_time, '-', ac.end_time) AS active_time_range
              FROM hn_biz_his.biz_inspection_apply a
              LEFT JOIN hn_biz_his.sys_inspection_item it
                     ON it.id = a.inspection_item_id AND it.del_flag = 0
              LEFT JOIN (SELECT item_id, COUNT(*) AS device_cnt
                           FROM hn_biz_his.biz_exam_device_item
                          WHERE del_flag = 0
                          GROUP BY item_id) di ON di.item_id = a.inspection_item_id
              LEFT JOIN hn_biz_his.sys_dict_data dict
                     ON dict.dict_type = 'his_inspection_apply_status'
                    AND dict.dict_value = CAST(a.apply_status AS CHAR) AND dict.del_flag = 0
              LEFT JOIN hn_biz_his.biz_exam_appointment ac
                     ON ac.apply_id = a.id AND ac.active_flag = 1 AND ac.del_flag = 0
             WHERE a.del_flag = 0
               AND a.apply_status IN (1, 2)
               AND NOT EXISTS (SELECT 1 FROM hn_biz_his.biz_exam_appointment x
                                WHERE x.apply_id = a.id AND x.active_flag = 1 AND x.del_flag = 0)
               AND (#{keyword} IS NULL OR #{keyword} = ''
                    OR a.apply_no LIKE CONCAT('%', #{keyword}, '%')
                    OR a.patient_name LIKE CONCAT('%', #{keyword}, '%')
                    OR a.inspection_item_name LIKE CONCAT('%', #{keyword}, '%'))
               AND (#{patientId} IS NULL OR a.patient_id = #{patientId})
               AND (#{isEmergency} IS NULL OR a.is_emergency = #{isEmergency})
               AND (#{startDate} IS NULL OR #{startDate} = '' OR a.visit_date &gt;= #{startDate})
               AND (#{endDate} IS NULL OR #{endDate} = '' OR a.visit_date &lt;= #{endDate})
             ORDER BY a.visit_date DESC, a.id DESC
             LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> examApplyPendingPage(@Param("keyword") String keyword,
                                                   @Param("patientId") Long patientId,
                                                   @Param("isEmergency") Integer isEmergency,
                                                   @Param("startDate") String startDate,
                                                   @Param("endDate") String endDate,
                                                   @Param("offset") int offset, @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*)
              FROM hn_biz_his.biz_inspection_apply a
             WHERE a.del_flag = 0
               AND a.apply_status IN (1, 2)
               AND NOT EXISTS (SELECT 1 FROM hn_biz_his.biz_exam_appointment x
                                WHERE x.apply_id = a.id AND x.active_flag = 1 AND x.del_flag = 0)
               AND (#{keyword} IS NULL OR #{keyword} = ''
                    OR a.apply_no LIKE CONCAT('%', #{keyword}, '%')
                    OR a.patient_name LIKE CONCAT('%', #{keyword}, '%')
                    OR a.inspection_item_name LIKE CONCAT('%', #{keyword}, '%'))
               AND (#{patientId} IS NULL OR a.patient_id = #{patientId})
               AND (#{isEmergency} IS NULL OR a.is_emergency = #{isEmergency})
               AND (#{startDate} IS NULL OR #{startDate} = '' OR a.visit_date &gt;= #{startDate})
               AND (#{endDate} IS NULL OR #{endDate} = '' OR a.visit_date &lt;= #{endDate})
            </script>
            """)
    long examApplyPendingCount(@Param("keyword") String keyword,
                               @Param("patientId") Long patientId,
                               @Param("isEmergency") Integer isEmergency,
                               @Param("startDate") String startDate,
                               @Param("endDate") String endDate);

    /** 班次字典分页（同 ShiftServiceImpl#pageVO：start_time + id 稳定排序）。 */
    @Select("""
            <script>
            SELECT v.*
              FROM hn_biz_his.biz_shift v
             WHERE v.del_flag = 0
               AND (#{keyword} IS NULL OR #{keyword} = '' OR v.shift_name LIKE CONCAT('%', #{keyword}, '%'))
               AND (#{status} IS NULL OR v.status = #{status})
               AND (#{useScope} IS NULL OR v.use_scope = #{useScope})
             ORDER BY v.start_time ASC, v.id ASC
             LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> shiftPage(@Param("keyword") String keyword,
                                        @Param("status") Integer status,
                                        @Param("useScope") Integer useScope,
                                        @Param("offset") int offset, @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*)
              FROM hn_biz_his.biz_shift v
             WHERE v.del_flag = 0
               AND (#{keyword} IS NULL OR #{keyword} = '' OR v.shift_name LIKE CONCAT('%', #{keyword}, '%'))
               AND (#{status} IS NULL OR v.status = #{status})
               AND (#{useScope} IS NULL OR v.use_scope = #{useScope})
            </script>
            """)
    long shiftCount(@Param("keyword") String keyword,
                    @Param("status") Integer status,
                    @Param("useScope") Integer useScope);

    /**
     * 值班表分页（同 DutyRosterServiceImpl#listPage）。
     * 点位筛选与「只看行政线」都靠 biz_duty_post.duty_scope 收口；post_name/duty_scope 由点位表 join 出来。
     */
    @Select("""
            <script>
            SELECT v.*, dp.post_name AS post_name, dp.duty_scope AS duty_scope
              FROM hn_biz_his.biz_duty_roster v
              LEFT JOIN hn_biz_his.biz_duty_post dp ON dp.id = v.post_id AND dp.del_flag = 0
             WHERE v.del_flag = 0
               AND v.duty_date &gt;= #{beginDate} AND v.duty_date &lt;= #{endDate}
               AND (#{shiftType} IS NULL OR v.shift_type = #{shiftType})
               AND (#{roleType} IS NULL OR v.role_type = #{roleType})
               AND (#{dutyTypeId} IS NULL OR v.duty_type_id = #{dutyTypeId})
               AND (#{employeeId} IS NULL OR v.employee_id = #{employeeId})
               AND (#{postId} IS NULL OR v.post_id = #{postId})
               AND (#{dutyScope} IS NULL OR v.post_id IN (SELECT p.id FROM hn_biz_his.biz_duty_post p
                     WHERE p.duty_scope = #{dutyScope} AND p.del_flag = 0))
               AND (#{adminOnly} = 0 OR v.post_id IS NULL OR v.post_id IN (
                     SELECT p.id FROM hn_biz_his.biz_duty_post p
                      WHERE p.duty_scope = 1 AND p.del_flag = 0))
             ORDER BY v.duty_date ASC, v.shift_type ASC, v.role_type ASC, v.id ASC
             LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> dutyRosterPage(@Param("beginDate") String beginDate,
                                             @Param("endDate") String endDate,
                                             @Param("shiftType") Integer shiftType,
                                             @Param("roleType") Integer roleType,
                                             @Param("dutyTypeId") Long dutyTypeId,
                                             @Param("employeeId") Long employeeId,
                                             @Param("postId") Long postId,
                                             @Param("dutyScope") Integer dutyScope,
                                             @Param("adminOnly") int adminOnly,
                                             @Param("offset") int offset, @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*)
              FROM hn_biz_his.biz_duty_roster v
             WHERE v.del_flag = 0
               AND v.duty_date &gt;= #{beginDate} AND v.duty_date &lt;= #{endDate}
               AND (#{shiftType} IS NULL OR v.shift_type = #{shiftType})
               AND (#{roleType} IS NULL OR v.role_type = #{roleType})
               AND (#{dutyTypeId} IS NULL OR v.duty_type_id = #{dutyTypeId})
               AND (#{employeeId} IS NULL OR v.employee_id = #{employeeId})
               AND (#{postId} IS NULL OR v.post_id = #{postId})
               AND (#{dutyScope} IS NULL OR v.post_id IN (SELECT p.id FROM hn_biz_his.biz_duty_post p
                     WHERE p.duty_scope = #{dutyScope} AND p.del_flag = 0))
               AND (#{adminOnly} = 0 OR v.post_id IS NULL OR v.post_id IN (
                     SELECT p.id FROM hn_biz_his.biz_duty_post p
                      WHERE p.duty_scope = 1 AND p.del_flag = 0))
            </script>
            """)
    long dutyRosterCount(@Param("beginDate") String beginDate,
                         @Param("endDate") String endDate,
                         @Param("shiftType") Integer shiftType,
                         @Param("roleType") Integer roleType,
                         @Param("dutyTypeId") Long dutyTypeId,
                         @Param("employeeId") Long employeeId,
                         @Param("postId") Long postId,
                         @Param("dutyScope") Integer dutyScope,
                         @Param("adminOnly") int adminOnly);

    /**
     * 药品批次库存分页（同 BizDrugStockMapper#selectStockPageWithDrug：stock_room ASC, expiry_date ASC, id ASC）。
     * <p>simlab 的补药/清库按 stockRoom + drugName 扫批次，看 availableQuantity / quantity / expiryDate。
     */
    @Select("<script>SELECT s.id, s.create_by, s.create_time, s.update_by, s.update_time, s.del_flag, s.remark,"
            + " s.drug_id, d.drug_code, d.drug_name, d.specification, d.unit, d.drug_type, d.retail_price,"
            + " s.batch_no, s.production_date, s.expiry_date, s.quantity, s.locked_quantity,"
            + " s.available_quantity, s.cost_price, s.total_amount, s.location, s.stock_room,"
            + " s.supplier, s.supplier_id, s.stock_status"
            + " FROM hn_biz_his.biz_drug_stock s"
            + " LEFT JOIN hn_biz_his.sys_drug d ON s.drug_id = d.id"
            + " WHERE s.del_flag = 0"
            + " <if test='drugName != null'> AND (d.drug_name LIKE CONCAT('%', #{drugName}, '%')"
            + "   OR d.drug_code LIKE CONCAT('%', #{drugName}, '%')) </if>"
            + " <if test='stockStatus != null'> AND s.stock_status = #{stockStatus} </if>"
            + " <if test='stockRoom != null'> AND s.stock_room = #{stockRoom} </if>"
            + " ORDER BY s.stock_room ASC, s.expiry_date ASC, s.id ASC LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> drugStockPage(@Param("drugName") String drugName,
                                            @Param("stockStatus") Integer stockStatus,
                                            @Param("stockRoom") Integer stockRoom,
                                            @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM hn_biz_his.biz_drug_stock s"
            + " LEFT JOIN hn_biz_his.sys_drug d ON s.drug_id = d.id WHERE s.del_flag = 0"
            + " <if test='drugName != null'> AND (d.drug_name LIKE CONCAT('%', #{drugName}, '%')"
            + "   OR d.drug_code LIKE CONCAT('%', #{drugName}, '%')) </if>"
            + " <if test='stockStatus != null'> AND s.stock_status = #{stockStatus} </if>"
            + " <if test='stockRoom != null'> AND s.stock_room = #{stockRoom} </if></script>")
    long drugStockCount(@Param("drugName") String drugName,
                        @Param("stockStatus") Integer stockStatus,
                        @Param("stockRoom") Integer stockRoom);

    /** 药品库存流水分页（同 BizDrugStockLogMapper#selectLogPageWithDrug：create_time DESC, id DESC）。 */
    @Select("<script>SELECT l.id, l.create_by, l.create_time, l.update_by, l.update_time, l.del_flag, l.remark,"
            + " l.stock_id, l.drug_id, d.drug_name, l.batch_no, l.change_type,"
            + " l.change_quantity, l.quantity_before, l.quantity_after,"
            + " l.source_type, l.source_id, l.source_no, l.operator_name, s.stock_room"
            + " FROM hn_biz_his.biz_drug_stock_log l"
            + " LEFT JOIN hn_biz_his.sys_drug d ON l.drug_id = d.id"
            + " LEFT JOIN hn_biz_his.biz_drug_stock s ON s.id = l.stock_id"
            + " WHERE l.del_flag = 0"
            + " <if test='drugName != null'> AND d.drug_name LIKE CONCAT('%', #{drugName}, '%') </if>"
            + " <if test='changeType != null'> AND l.change_type = #{changeType} </if>"
            + " ORDER BY l.create_time DESC, l.id DESC LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> drugStockLogPage(@Param("drugName") String drugName,
                                               @Param("changeType") Integer changeType,
                                               @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM hn_biz_his.biz_drug_stock_log l"
            + " LEFT JOIN hn_biz_his.sys_drug d ON l.drug_id = d.id WHERE l.del_flag = 0"
            + " <if test='drugName != null'> AND d.drug_name LIKE CONCAT('%', #{drugName}, '%') </if>"
            + " <if test='changeType != null'> AND l.change_type = #{changeType} </if></script>")
    long drugStockLogCount(@Param("drugName") String drugName,
                           @Param("changeType") Integer changeType);

    /** 耗材批次库存分页（同 BizConsumableStockMapper#selectStockPage：expiry_date ASC, id ASC）。 */
    @Select("<script>SELECT s.id, s.create_by, s.create_time, s.update_by, s.update_time, s.del_flag, s.remark,"
            + " s.consumable_id, c.consumable_code, c.consumable_name, c.category, c.specification, c.unit,"
            + " c.retail_price, c.manufacturer,"
            + " s.batch_no, s.production_date, s.expiry_date, s.quantity, s.cost_price, s.total_amount,"
            + " s.location, s.supplier, s.stock_status"
            + " FROM hn_biz_his.biz_consumable_stock s"
            + " LEFT JOIN hn_biz_his.sys_consumable c ON s.consumable_id = c.id"
            + " WHERE s.del_flag = 0"
            + " <if test='keyword != null'> AND (c.consumable_name LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR c.consumable_code LIKE CONCAT('%', #{keyword}, '%')) </if>"
            + " <if test='category != null'> AND c.category = #{category} </if>"
            + " <if test='stockStatus != null'> AND s.stock_status = #{stockStatus} </if>"
            + " ORDER BY s.expiry_date ASC, s.id ASC LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> consumableStockPage(@Param("keyword") String keyword,
                                                  @Param("category") Integer category,
                                                  @Param("stockStatus") Integer stockStatus,
                                                  @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM hn_biz_his.biz_consumable_stock s"
            + " LEFT JOIN hn_biz_his.sys_consumable c ON s.consumable_id = c.id WHERE s.del_flag = 0"
            + " <if test='keyword != null'> AND (c.consumable_name LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR c.consumable_code LIKE CONCAT('%', #{keyword}, '%')) </if>"
            + " <if test='category != null'> AND c.category = #{category} </if>"
            + " <if test='stockStatus != null'> AND s.stock_status = #{stockStatus} </if></script>")
    long consumableStockCount(@Param("keyword") String keyword,
                              @Param("category") Integer category,
                              @Param("stockStatus") Integer stockStatus);

    /** 耗材库存流水分页（同 BizConsumableStockLogMapper#selectLogPage：create_time DESC, id DESC）。 */
    @Select("<script>SELECT l.id, l.create_by, l.create_time, l.update_by, l.update_time, l.del_flag, l.remark,"
            + " l.stock_id, l.consumable_id, c.consumable_name, l.batch_no, l.change_type,"
            + " l.change_quantity, l.quantity_before, l.quantity_after,"
            + " l.source_type, l.source_id, l.source_no, l.operator_name"
            + " FROM hn_biz_his.biz_consumable_stock_log l"
            + " LEFT JOIN hn_biz_his.sys_consumable c ON l.consumable_id = c.id"
            + " WHERE l.del_flag = 0"
            + " <if test='keyword != null'> AND c.consumable_name LIKE CONCAT('%', #{keyword}, '%') </if>"
            + " <if test='changeType != null'> AND l.change_type = #{changeType} </if>"
            + " ORDER BY l.create_time DESC, l.id DESC LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> consumableStockLogPage(@Param("keyword") String keyword,
                                                     @Param("changeType") Integer changeType,
                                                     @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM hn_biz_his.biz_consumable_stock_log l"
            + " LEFT JOIN hn_biz_his.sys_consumable c ON l.consumable_id = c.id WHERE l.del_flag = 0"
            + " <if test='keyword != null'> AND c.consumable_name LIKE CONCAT('%', #{keyword}, '%') </if>"
            + " <if test='changeType != null'> AND l.change_type = #{changeType} </if></script>")
    long consumableStockLogCount(@Param("keyword") String keyword,
                                 @Param("changeType") Integer changeType);

    /**
     * 双向转诊单分页（同 ReferralServiceImpl#listPage：referral_time DESC, referral_id DESC）。
     * <p>患者/入院快照与起止科室名原本是逐条回查/批量补名，这里直接 join；
     * directionText / referralStatusText 由 Java 侧按枚举补。未按科室范围收口。
     */
    @Select("<script>SELECT r.referral_id, r.referral_no, r.patient_id, p.patient_no, p.patient_name,"
            + " r.visit_id, r.admission_id, a.admission_no, r.from_dept_id, fd.dept_name AS from_dept_name,"
            + " r.to_dept_id, td.dept_name AS to_dept_name, r.to_hospital, r.direction, r.reason, r.diagnosis,"
            + " r.contact_phone, r.referral_status, r.audit_by, r.audit_name, r.audit_time, r.audit_remark,"
            + " r.finish_time, r.finish_remark, r.referral_time, r.remark, r.create_by, r.create_time"
            + " FROM hn_biz_his.biz_referral r"
            + " LEFT JOIN hn_biz_his.biz_patient p ON p.id = r.patient_id"
            + " LEFT JOIN hn_biz_his.biz_admission a ON a.admission_id = r.admission_id"
            + " LEFT JOIN hn_biz_his.sys_department fd ON fd.id = r.from_dept_id"
            + " LEFT JOIN hn_biz_his.sys_department td ON td.id = r.to_dept_id"
            + " WHERE r.del_flag = 0"
            + " <if test='patientId != null'> AND r.patient_id = #{patientId} </if>"
            + " <if test='direction != null'> AND r.direction = #{direction} </if>"
            + " <if test='referralStatus != null'> AND r.referral_status = #{referralStatus} </if>"
            + " <if test='toHospital != null'> AND r.to_hospital LIKE CONCAT('%', #{toHospital}, '%') </if>"
            + " ORDER BY r.referral_time DESC, r.referral_id DESC LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> referralPage(@Param("patientId") Long patientId,
                                           @Param("direction") Integer direction,
                                           @Param("referralStatus") Integer referralStatus,
                                           @Param("toHospital") String toHospital,
                                           @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM hn_biz_his.biz_referral r WHERE r.del_flag = 0"
            + " <if test='patientId != null'> AND r.patient_id = #{patientId} </if>"
            + " <if test='direction != null'> AND r.direction = #{direction} </if>"
            + " <if test='referralStatus != null'> AND r.referral_status = #{referralStatus} </if>"
            + " <if test='toHospital != null'> AND r.to_hospital LIKE CONCAT('%', #{toHospital}, '%') </if></script>")
    long referralCount(@Param("patientId") Long patientId,
                       @Param("direction") Integer direction,
                       @Param("referralStatus") Integer referralStatus,
                       @Param("toHospital") String toHospital);

    /**
     * 上报台账分页（同 StatReportServiceImpl#listPage：generate_time DESC, id DESC）。
     * <p>payload 是明细 JSON，列表本来就不带（同 HIS 侧的 select 排除），这里同样不查。
     */
    @Select("<script>SELECT g.id, g.report_no, g.report_type, g.period_type, g.period_value, g.dept_id,"
            + " g.dept_name, g.title, g.discharge_count, g.death_count, g.operation_count, g.level3up_count,"
            + " g.avg_los_days, g.total_amount, g.status, g.generate_time, g.submit_time, g.operator_name,"
            + " g.submit_by_name, g.void_reason, g.remark, g.create_by, g.create_time, g.update_by, g.update_time,"
            + " g.del_flag"
            + " FROM hn_biz_his.biz_stat_report g WHERE g.del_flag = 0"
            + " <if test='keyword != null'> AND (g.report_no LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR g.title LIKE CONCAT('%', #{keyword}, '%')) </if>"
            + " <if test='reportType != null'> AND g.report_type = #{reportType} </if>"
            + " <if test='status != null'> AND g.status = #{status} </if>"
            + " <if test='periodValue != null'> AND g.period_value = #{periodValue} </if>"
            + " <if test='startDate != null'> AND g.generate_time &gt;= #{startDate} </if>"
            + " <if test='endDate != null'> AND g.generate_time &lt;= #{endDate} </if>"
            + " ORDER BY g.generate_time DESC, g.id DESC LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> statReportPage(@Param("keyword") String keyword,
                                             @Param("reportType") Integer reportType,
                                             @Param("status") Integer status,
                                             @Param("periodValue") String periodValue,
                                             @Param("startDate") String startDate,
                                             @Param("endDate") String endDate,
                                             @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM hn_biz_his.biz_stat_report g WHERE g.del_flag = 0"
            + " <if test='keyword != null'> AND (g.report_no LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR g.title LIKE CONCAT('%', #{keyword}, '%')) </if>"
            + " <if test='reportType != null'> AND g.report_type = #{reportType} </if>"
            + " <if test='status != null'> AND g.status = #{status} </if>"
            + " <if test='periodValue != null'> AND g.period_value = #{periodValue} </if>"
            + " <if test='startDate != null'> AND g.generate_time &gt;= #{startDate} </if>"
            + " <if test='endDate != null'> AND g.generate_time &lt;= #{endDate} </if></script>")
    long statReportCount(@Param("keyword") String keyword,
                         @Param("reportType") Integer reportType,
                         @Param("status") Integer status,
                         @Param("periodValue") String periodValue,
                         @Param("startDate") String startDate,
                         @Param("endDate") String endDate);

    /**
     * 出院随访任务分页（同 FollowupTaskServiceImpl#listPage：followup_time ASC, id ASC）。
     * <p>phoneMasked / overdue / surveyIssued 是派生字段，simlab 只用 id / patientName / remark，
     * 不复刻（电话脱敏与问卷回查都得另查两张表）。
     */
    @Select("<script>SELECT t.id, t.task_no, t.patient_id, t.patient_no, t.patient_name, t.phone, t.diagnosis,"
            + " t.dept_id, t.dept_name, t.followup_type, t.followup_content, t.followup_time, t.followup_status,"
            + " t.executor_id, t.executor_name, t.execute_time, t.execute_result, t.revisit_record_id,"
            + " t.revisit_appoint_id, t.patient_reply, t.patient_reply_time, t.call_channel, t.call_status,"
            + " t.call_time, t.call_attempts, t.create_by, t.create_time, t.update_by, t.update_time,"
            + " t.del_flag, t.remark"
            + " FROM hn_biz_his.biz_followup_task t WHERE t.del_flag = 0"
            + " <if test='patientId != null'> AND t.patient_id = #{patientId} </if>"
            + " <if test='patientName != null'> AND t.patient_name LIKE CONCAT('%', #{patientName}, '%') </if>"
            + " <if test='followupType != null'> AND t.followup_type = #{followupType} </if>"
            + " <if test='followupStatus != null'> AND t.followup_status = #{followupStatus} </if>"
            + " <if test='deptId != null'> AND t.dept_id = #{deptId} </if>"
            + " <if test='overdueOnly == true'> AND t.followup_status IN (1, 2) AND t.followup_time &lt; NOW() </if>"
            + " ORDER BY t.followup_time ASC, t.id ASC LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> followupPage(@Param("patientId") Long patientId,
                                           @Param("patientName") String patientName,
                                           @Param("followupType") Integer followupType,
                                           @Param("followupStatus") Integer followupStatus,
                                           @Param("deptId") Long deptId,
                                           @Param("overdueOnly") boolean overdueOnly,
                                           @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM hn_biz_his.biz_followup_task t WHERE t.del_flag = 0"
            + " <if test='patientId != null'> AND t.patient_id = #{patientId} </if>"
            + " <if test='patientName != null'> AND t.patient_name LIKE CONCAT('%', #{patientName}, '%') </if>"
            + " <if test='followupType != null'> AND t.followup_type = #{followupType} </if>"
            + " <if test='followupStatus != null'> AND t.followup_status = #{followupStatus} </if>"
            + " <if test='deptId != null'> AND t.dept_id = #{deptId} </if>"
            + " <if test='overdueOnly == true'> AND t.followup_status IN (1, 2) AND t.followup_time &lt; NOW() </if></script>")
    long followupCount(@Param("patientId") Long patientId,
                       @Param("patientName") String patientName,
                       @Param("followupType") Integer followupType,
                       @Param("followupStatus") Integer followupStatus,
                       @Param("deptId") Long deptId,
                       @Param("overdueOnly") boolean overdueOnly);

    /** 病案归档台账分页（同 MedicalRecordArchiveServiceImpl#selectArchivePage：create_time DESC, id DESC）。 */
    @Select("SELECT a.id, a.archive_no, a.record_id, a.record_no, a.patient_id, a.patient_no, a.patient_name,"
            + " a.regist_id, a.visit_date, a.dept_id, a.dept_name, a.doctor_id, a.doctor_name, a.diagnosis,"
            + " a.archive_status, r.sign_status AS sign_status, a.archive_time, a.seal_time,"
            + " a.paper_verify_status, a.paper_cert_no, a.paper_verify_by_name, a.paper_verify_time,"
            + " a.paper_verify_remark, a.sign_method, a.create_by, a.create_time, a.update_by, a.update_time,"
            + " a.del_flag, a.remark"
            + " FROM hn_biz_his.biz_medical_record_archive a"
            + " LEFT JOIN hn_biz_his.biz_medical_record r ON r.id = a.record_id AND r.del_flag = 0"
            + " WHERE a.del_flag = 0"
            + " AND (#{patientId} IS NULL OR a.patient_id = #{patientId})"
            + " AND (#{archiveStatus} IS NULL OR a.archive_status = #{archiveStatus})"
            + " AND (#{keyword} IS NULL OR a.record_no LIKE CONCAT('%', #{keyword}, '%')"
            + "      OR a.patient_name LIKE CONCAT('%', #{keyword}, '%'))"
            + " ORDER BY a.create_time DESC, a.id DESC LIMIT #{offset}, #{size}")
    List<Map<String, Object>> archivePage(@Param("patientId") Long patientId,
                                          @Param("archiveStatus") Integer archiveStatus,
                                          @Param("keyword") String keyword,
                                          @Param("offset") int offset, @Param("size") int size);

    @Select("SELECT COUNT(*) FROM hn_biz_his.biz_medical_record_archive a WHERE a.del_flag = 0"
            + " AND (#{patientId} IS NULL OR a.patient_id = #{patientId})"
            + " AND (#{archiveStatus} IS NULL OR a.archive_status = #{archiveStatus})"
            + " AND (#{keyword} IS NULL OR a.record_no LIKE CONCAT('%', #{keyword}, '%')"
            + "      OR a.patient_name LIKE CONCAT('%', #{keyword}, '%'))")
    long archiveCount(@Param("patientId") Long patientId,
                      @Param("archiveStatus") Integer archiveStatus,
                      @Param("keyword") String keyword);

    /** 病案编码任务分页（同 BizArchiveCodeTaskMapper#selectTaskPage：create_time DESC, id DESC）。 */
    @Select("<script>SELECT t.id, t.task_no, t.archive_id, t.record_no, t.patient_name, t.dept_name, t.diagnosis,"
            + " t.status, t.coder_id, t.coder_name, t.assign_time, t.main_icd_code, t.main_icd_name, t.other_icd_text,"
            + " t.submit_time, t.audit_by_id, t.audit_by_name, t.audit_remark, t.audit_time, t.return_count,"
            + " t.create_time, t.update_time"
            + " FROM hn_biz_his.biz_archive_code_task t WHERE t.del_flag = 0"
            + " <if test='taskNo != null'> AND t.task_no LIKE CONCAT('%', #{taskNo}, '%') </if>"
            + " <if test='status != null'> AND t.status = #{status} </if>"
            + " <if test='coderId != null'> AND t.coder_id = #{coderId} </if>"
            + " <if test='keyword != null'> AND (t.task_no LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR t.record_no LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR t.patient_name LIKE CONCAT('%', #{keyword}, '%')) </if>"
            + " ORDER BY t.create_time DESC, t.id DESC LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> codeTaskPage(@Param("taskNo") String taskNo,
                                           @Param("status") Integer status,
                                           @Param("coderId") Long coderId,
                                           @Param("keyword") String keyword,
                                           @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM hn_biz_his.biz_archive_code_task t WHERE t.del_flag = 0"
            + " <if test='taskNo != null'> AND t.task_no LIKE CONCAT('%', #{taskNo}, '%') </if>"
            + " <if test='status != null'> AND t.status = #{status} </if>"
            + " <if test='coderId != null'> AND t.coder_id = #{coderId} </if>"
            + " <if test='keyword != null'> AND (t.task_no LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR t.record_no LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR t.patient_name LIKE CONCAT('%', #{keyword}, '%')) </if></script>")
    long codeTaskCount(@Param("taskNo") String taskNo,
                       @Param("status") Integer status,
                       @Param("coderId") Long coderId,
                       @Param("keyword") String keyword);

    /**
     * 发药明细分页（同 BizDrugDispensingMapper#selectDispensingPage：create_time DESC, id DESC）。
     * <p>{@code specialFlag}（毒麻精放标记）不复刻：那是 narcoticControlService 按药品批量回查的派生字段，
     * simlab 只用 id / prescriptionId。
     */
    @Select("<script>SELECT d.id, d.dispensing_no, d.prescription_id, d.prescription_no, d.prescription_detail_id,"
            + " d.patient_id, d.patient_no, d.patient_name, d.drug_id, d.drug_code, d.drug_name, d.specification,"
            + " d.unit, d.quantity, d.price, d.amount, d.dispensing_status, d.pharmacist_id, d.pharmacist_name,"
            + " d.dispensing_time, d.stock_before, d.stock_after, d.create_by, d.create_time, d.update_by,"
            + " d.update_time, d.del_flag, d.remark"
            + " FROM hn_biz_his.biz_drug_dispensing d WHERE d.del_flag = 0"
            + " <if test='patientId != null'> AND d.patient_id = #{patientId} </if>"
            + " <if test='patientName != null'> AND d.patient_name LIKE CONCAT('%', #{patientName}, '%') </if>"
            + " <if test='prescriptionNo != null'> AND d.prescription_no LIKE CONCAT('%', #{prescriptionNo}, '%') </if>"
            + " <if test='dispensingStatus != null'> AND d.dispensing_status = #{dispensingStatus} </if>"
            + " ORDER BY d.create_time DESC, d.id DESC LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> dispensingPage(@Param("patientId") Long patientId,
                                             @Param("patientName") String patientName,
                                             @Param("prescriptionNo") String prescriptionNo,
                                             @Param("dispensingStatus") Integer dispensingStatus,
                                             @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM hn_biz_his.biz_drug_dispensing d WHERE d.del_flag = 0"
            + " <if test='patientId != null'> AND d.patient_id = #{patientId} </if>"
            + " <if test='patientName != null'> AND d.patient_name LIKE CONCAT('%', #{patientName}, '%') </if>"
            + " <if test='prescriptionNo != null'> AND d.prescription_no LIKE CONCAT('%', #{prescriptionNo}, '%') </if>"
            + " <if test='dispensingStatus != null'> AND d.dispensing_status = #{dispensingStatus} </if></script>")
    long dispensingCount(@Param("patientId") Long patientId,
                         @Param("patientName") String patientName,
                         @Param("prescriptionNo") String prescriptionNo,
                         @Param("dispensingStatus") Integer dispensingStatus);

    /** 票据记录分页（同 InvoiceServiceImpl#selectInvoicePage：invoice_time DESC, id DESC）。 */
    @Select("<script>SELECT i.id, i.invoice_no, i.invoice_type, i.bill_id, i.bill_no, i.orig_invoice_id, i.charge_id,"
            + " i.charge_no, i.patient_id, i.patient_no, i.patient_name, i.total_amount, i.invoice_status,"
            + " i.invoice_time, i.print_time, i.void_time, i.void_reason, i.electronic_url, i.create_by,"
            + " i.create_time, i.update_by, i.update_time, i.del_flag, i.remark"
            + " FROM hn_biz_his.biz_invoice i WHERE i.del_flag = 0"
            + " <if test='patientId != null'> AND i.patient_id = #{patientId} </if>"
            + " <if test='billId != null'> AND i.bill_id = #{billId} </if>"
            + " <if test='invoiceStatus != null'> AND i.invoice_status = #{invoiceStatus} </if>"
            + " <if test='keyword != null'> AND (i.invoice_no LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR i.bill_no LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR i.charge_no LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR i.patient_name LIKE CONCAT('%', #{keyword}, '%')) </if>"
            + " ORDER BY i.invoice_time DESC, i.id DESC LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> invoicePage(@Param("patientId") Long patientId,
                                          @Param("billId") Long billId,
                                          @Param("invoiceStatus") Integer invoiceStatus,
                                          @Param("keyword") String keyword,
                                          @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM hn_biz_his.biz_invoice i WHERE i.del_flag = 0"
            + " <if test='patientId != null'> AND i.patient_id = #{patientId} </if>"
            + " <if test='billId != null'> AND i.bill_id = #{billId} </if>"
            + " <if test='invoiceStatus != null'> AND i.invoice_status = #{invoiceStatus} </if>"
            + " <if test='keyword != null'> AND (i.invoice_no LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR i.bill_no LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR i.charge_no LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR i.patient_name LIKE CONCAT('%', #{keyword}, '%')) </if></script>")
    long invoiceCount(@Param("patientId") Long patientId,
                      @Param("billId") Long billId,
                      @Param("invoiceStatus") Integer invoiceStatus,
                      @Param("keyword") String keyword);

    /**
     * 在院欠费患者榜（口径逐条照 BizArrearsPolicyMapper#selectArrearsBoardList）：
     * 费用流水（fee_status &lt;&gt; 4）减已收款减核准减免，&gt; 0 才算欠费。
     * <p>HIS 侧 keyword 是内存过滤 patientName/patientNo，这里下推到 SQL。
     */
    @Select("""
            <script>
            SELECT * FROM (
              SELECT a.admission_id AS admissionId, a.admission_no AS admissionNo,
                     a.patient_id AS patientId, p.patient_no AS patientNo,
                     p.patient_name AS patientName, p.gender AS gender, p.age AS age,
                     p.medical_insurance_type AS insuranceType,
                     d.dept_name AS deptName, w.ward_name AS wardName, b.bed_no AS bedNo,
                     e.emp_name AS doctorName,
                     a.diagnosis AS diagnosis, a.admit_time AS admitTime,
                     DATEDIFF(IFNULL(a.discharge_time, NOW()), a.admit_time) + 1 AS inpatientDays,
                     IFNULL(fr.tot, 0) AS chargedAmount,
                     GREATEST(IFNULL(fr.tot, 0) - IFNULL(bc.net, 0) - IFNULL(wo.off, 0), 0) AS arrearsAmount
                FROM hn_biz_his.biz_admission a
                JOIN hn_biz_his.biz_patient p ON p.id = a.patient_id AND p.del_flag = 0
                LEFT JOIN hn_biz_his.sys_department d ON d.id = a.dept_id AND d.del_flag = 0
                LEFT JOIN hn_biz_his.sys_ward w ON w.ward_id = a.ward_id
                LEFT JOIN hn_biz_his.sys_bed b ON b.bed_id = a.bed_id AND b.del_flag = 0
                LEFT JOIN hn_biz_his.sys_employee e ON e.id = a.admit_doctor_id AND e.del_flag = 0
                LEFT JOIN (SELECT encounter_id, SUM(amount) tot FROM hn_biz_his.biz_fee_record
                            WHERE del_flag = 0 AND fee_status &lt;&gt; 4 AND encounter_type = 2
                            GROUP BY encounter_id) fr
                       ON fr.encounter_id = a.admission_id
                LEFT JOIN (SELECT encounter_id, SUM(amount) net FROM hn_biz_his.biz_payment_txn
                            WHERE del_flag = 0 AND txn_status = 1 AND bill_id IS NOT NULL
                              AND encounter_type = 2 GROUP BY encounter_id) bc
                       ON bc.encounter_id = a.admission_id
                LEFT JOIN (SELECT admission_id, SUM(apply_amount) off FROM hn_biz_his.biz_arrears_disposal
                            WHERE del_flag = 0 AND apply_status = 3
                            GROUP BY admission_id) wo
                       ON wo.admission_id = a.admission_id
               WHERE a.del_flag = 0 AND a.admit_status = 1
            ) t
             WHERE t.arrearsAmount &gt; 0
               AND (#{keyword} IS NULL OR t.patientName LIKE CONCAT('%', #{keyword}, '%')
                    OR t.patientNo LIKE CONCAT('%', #{keyword}, '%'))
             ORDER BY t.arrearsAmount DESC
             LIMIT #{offset}, #{size}
            </script>
            """)
    List<Map<String, Object>> arrearsBoardPage(@Param("keyword") String keyword,
                                               @Param("offset") int offset, @Param("size") int size);

    @Select("""
            <script>
            SELECT COUNT(*) FROM (
              SELECT GREATEST(IFNULL(fr.tot, 0) - IFNULL(bc.net, 0) - IFNULL(wo.off, 0), 0) AS arrearsAmount,
                     p.patient_no AS patientNo, p.patient_name AS patientName
                FROM hn_biz_his.biz_admission a
                JOIN hn_biz_his.biz_patient p ON p.id = a.patient_id AND p.del_flag = 0
                LEFT JOIN (SELECT encounter_id, SUM(amount) tot FROM hn_biz_his.biz_fee_record
                            WHERE del_flag = 0 AND fee_status &lt;&gt; 4 AND encounter_type = 2
                            GROUP BY encounter_id) fr
                       ON fr.encounter_id = a.admission_id
                LEFT JOIN (SELECT encounter_id, SUM(amount) net FROM hn_biz_his.biz_payment_txn
                            WHERE del_flag = 0 AND txn_status = 1 AND bill_id IS NOT NULL
                              AND encounter_type = 2 GROUP BY encounter_id) bc
                       ON bc.encounter_id = a.admission_id
                LEFT JOIN (SELECT admission_id, SUM(apply_amount) off FROM hn_biz_his.biz_arrears_disposal
                            WHERE del_flag = 0 AND apply_status = 3
                            GROUP BY admission_id) wo
                       ON wo.admission_id = a.admission_id
               WHERE a.del_flag = 0 AND a.admit_status = 1
            ) t
             WHERE t.arrearsAmount &gt; 0
               AND (#{keyword} IS NULL OR t.patientName LIKE CONCAT('%', #{keyword}, '%')
                    OR t.patientNo LIKE CONCAT('%', #{keyword}, '%'))
            </script>
            """)
    long arrearsBoardCount(@Param("keyword") String keyword);

    /** 急诊留观时限参数（同 EmergencyObservationPolicy：预警 48h / 上限 72h 为兜底值）。 */
    @Select("SELECT config_key, config_value FROM hn_biz_his.sys_config"
            + " WHERE config_key IN ('emergency.observation_warn_hours', 'emergency.observation_max_hours')")
    List<Map<String, Object>> emergencyObsConfig();

    // ── 三级对账（口径逐条照 BizDaySettlementMapper，含 > begin / <= end 的半开区间） ──

    /** 当日班结单（period_end 落在 [当日 00:00, 次日 00:00)）。 */
    @Select("""
            SELECT id, settlement_no, charge_amount, period_begin, period_end
              FROM hn_biz_his.biz_cashier_settlement
             WHERE period_end >= #{begin} AND period_end < #{end}
             ORDER BY period_end ASC, id ASC
            """)
    List<Map<String, Object>> cashierSettlementsOfDay(@Param("begin") LocalDateTime begin,
                                                      @Param("end") LocalDateTime end);

    /** 某张交班单认领的流水现算金额（一级对账右值）。 */
    @Select("SELECT COALESCE(SUM(amount), 0) FROM hn_biz_his.biz_payment_txn"
            + " WHERE del_flag = 0 AND cashier_settlement_id = #{settlementId}")
    java.math.BigDecimal shiftRecomputedAmount(@Param("settlementId") Long settlementId);

    /** 当日全院实收（方向=收、成功）合计与笔数。 */
    @Select("""
            SELECT COUNT(*) AS cnt, COALESCE(SUM(amount), 0) AS amount
              FROM hn_biz_his.biz_payment_txn
             WHERE del_flag = 0 AND txn_status = 1 AND direction = 1
               AND txn_time > #{begin} AND txn_time <= #{end}
            """)
    Map<String, Object> txnPaidSum(@Param("begin") LocalDateTime begin,
                                   @Param("end") LocalDateTime end);

    /** 未纳入任何交班单的收款流水（忘交班 / 交完班又收钱），系统代收 cashier_id=0 排除在外。 */
    @Select("""
            SELECT COUNT(*) AS cnt, COALESCE(SUM(amount), 0) AS amount
              FROM hn_biz_his.biz_payment_txn
             WHERE del_flag = 0 AND txn_status = 1 AND direction = 1
               AND txn_time > #{begin} AND txn_time <= #{end}
               AND cashier_settlement_id IS NULL AND cashier_id > 0
            """)
    Map<String, Object> txnUnassignedSum(@Param("begin") LocalDateTime begin,
                                         @Param("end") LocalDateTime end);

    /** 系统代收流水（患者端自助缴费，cashier_id = 0）。 */
    @Select("""
            SELECT COUNT(*) AS cnt, COALESCE(SUM(amount), 0) AS amount
              FROM hn_biz_his.biz_payment_txn
             WHERE del_flag = 0 AND txn_status = 1 AND direction = 1
               AND txn_time > #{begin} AND txn_time <= #{end} AND cashier_id = 0
            """)
    Map<String, Object> txnSystemCollectedSum(@Param("begin") LocalDateTime begin,
                                              @Param("end") LocalDateTime end);

    /** 当日收讫账单的统筹记账额。 */
    @Select("SELECT COALESCE(SUM(pool_amount), 0) FROM hn_biz_his.biz_settlement_bill"
            + " WHERE del_flag = 0 AND bill_status IN (3, 5)"
            + "   AND pay_time > #{begin} AND pay_time <= #{end}")
    java.math.BigDecimal billPoolAmount(@Param("begin") LocalDateTime begin,
                                        @Param("end") LocalDateTime end);

    /** 当日收讫账单的单头应收合计（三级对账右值）。 */
    @Select("""
            SELECT COUNT(*) AS cnt, COALESCE(SUM(total_amount), 0) AS amount
              FROM hn_biz_his.biz_settlement_bill
             WHERE del_flag = 0 AND bill_status IN (3, 5)
               AND pay_time > #{begin} AND pay_time <= #{end}
            """)
    Map<String, Object> billHeaderSum(@Param("begin") LocalDateTime begin,
                                      @Param("end") LocalDateTime end);

    /** 按科室归集摊行金额（三级对账左值的一部分）。 */
    @Select("""
            SELECT i.dept_id AS dept_id, MAX(i.dept_name) AS dept_name,
                   COUNT(*) AS cnt, COALESCE(SUM(i.amount), 0) AS amount
              FROM hn_biz_his.biz_settlement_bill_item i
              JOIN hn_biz_his.biz_settlement_bill b ON b.id = i.bill_id
             WHERE i.del_flag = 0 AND b.del_flag = 0 AND b.bill_status IN (3, 5)
               AND b.pay_time > #{begin} AND b.pay_time <= #{end}
               AND i.dept_id IS NOT NULL
             GROUP BY i.dept_id
             ORDER BY amount DESC
            """)
    List<Map<String, Object>> detailSumByDept(@Param("begin") LocalDateTime begin,
                                              @Param("end") LocalDateTime end);

    /** 无科室归属摊行（差异项，单列不并入科室统计）。 */
    @Select("""
            SELECT COUNT(*) AS cnt, COALESCE(SUM(i.amount), 0) AS amount
              FROM hn_biz_his.biz_settlement_bill_item i
              JOIN hn_biz_his.biz_settlement_bill b ON b.id = i.bill_id
             WHERE i.del_flag = 0 AND b.del_flag = 0 AND b.bill_status IN (3, 5)
               AND b.pay_time > #{begin} AND b.pay_time <= #{end}
               AND i.dept_id IS NULL
            """)
    Map<String, Object> detailSumUnattributed(@Param("begin") LocalDateTime begin,
                                              @Param("end") LocalDateTime end);

    /** 当日收讫账单的全部摊行合计（有归属 + 无归属）。 */
    @Select("""
            SELECT COUNT(*) AS cnt, COALESCE(SUM(i.amount), 0) AS amount
              FROM hn_biz_his.biz_settlement_bill_item i
              JOIN hn_biz_his.biz_settlement_bill b ON b.id = i.bill_id
             WHERE i.del_flag = 0 AND b.del_flag = 0 AND b.bill_status IN (3, 5)
               AND b.pay_time > #{begin} AND b.pay_time <= #{end}
            """)
    Map<String, Object> detailSumAll(@Param("begin") LocalDateTime begin,
                                     @Param("end") LocalDateTime end);

    /**
     * 当前有效的出院结算账单（同 SettlementBillServiceImpl#latestDischargeBill）：
     * 住院域(encounter_type=2)、出院结算(bill_type=4)，作废的不算，取 id 最大一条。
     */
    @Select("""
            SELECT * FROM hn_biz_his.biz_settlement_bill
             WHERE del_flag = 0 AND encounter_type = 2 AND encounter_id = #{admissionId}
               AND bill_type = 4 AND bill_status <> 4
             ORDER BY id DESC LIMIT 1
            """)
    Map<String, Object> latestDischargeBill(@Param("admissionId") Long admissionId);

    /**
     * 排班单元快照（同 BizScheduleMapper#selectUnit）：unitType=1 病区 / 2 门诊科室。
     */
    @Select("""
            SELECT #{unitType} AS unit_type, x.wardId AS ward_id, x.wardCode AS ward_code, x.wardName AS ward_name,
                   x.deptId AS dept_id, x.deptName AS dept_name
              FROM (
                SELECT w.ward_id AS wardId, w.ward_code AS wardCode, w.ward_name AS wardName,
                       w.dept_id AS deptId, d.dept_name AS deptName
                  FROM hn_biz_his.sys_ward w LEFT JOIN hn_biz_his.sys_department d ON d.id = w.dept_id
                 WHERE #{unitType} = 1 AND w.ward_id = #{unitId} AND w.status = 1
                UNION ALL
                SELECT t.id, t.dept_code, t.dept_name, t.id, t.dept_name
                  FROM hn_biz_his.sys_department t
                 WHERE #{unitType} = 2 AND t.id = #{unitId} AND t.del_flag = 0 AND t.status = 1
              ) x
             LIMIT 1
            """)
    Map<String, Object> scheduleUnit(@Param("unitType") Integer unitType, @Param("unitId") Long unitId);

    /**
     * 在册护士（同 BizScheduleMapper#selectNurses 的 date=null 分支 + NURSE_WHERE）：
     * 在岗未删，且岗位角色类别属护理序列（staff_type 2 护理 / 7 护工）。
     */
    @Select("""
            <script>
            SELECT e.id AS employee_id, e.emp_code AS emp_code, e.emp_name AS nurse_name,
                   e.title AS nurse_title, e.dept_id AS dept_id, e.dept_name AS dept_name
              FROM hn_biz_his.sys_employee e
             WHERE e.del_flag = 0 AND e.status = 1
               AND EXISTS (SELECT 1 FROM hn_biz_his.sys_employee_post p
                             JOIN hn_biz_his.sys_role r ON r.id = p.role_id
                            WHERE p.employee_id = e.id AND r.del_flag = 0 AND r.status = 1
                              AND r.staff_type IN (2, 7))
             <if test="deptId != null">AND e.dept_id = #{deptId}</if>
             <if test="keyword != null and keyword != ''">
               AND (e.emp_name LIKE CONCAT('%', #{keyword}, '%') OR e.emp_code LIKE CONCAT('%', #{keyword}, '%'))
             </if>
             ORDER BY e.emp_code, e.id
             LIMIT #{limit}
            </script>
            """)
    List<Map<String, Object>> scheduleNurses(@Param("deptId") Long deptId,
                                             @Param("keyword") String keyword,
                                             @Param("limit") int limit);

    /**
     * 住院欠费管控参数（真实来源 sys_config 的 charge.arrears.*，同 ArrearsPolicySettings）。
     *
     * <p>biz_arrears_policy 自 597 起只留档，判定与回显都不读它。
     */
    @Select("SELECT config_key, config_value FROM hn_biz_his.sys_config WHERE config_key LIKE 'charge.arrears.%'")
    List<Map<String, Object>> arrearsConfig();

    /** 在径记录（status=1，一次住院至多一条；同 BizPathwayEnrollMapper#selectActiveByAdmission）。 */
    @Select("SELECT * FROM hn_biz_his.biz_pathway_enroll WHERE del_flag = 0 AND status = 1"
            + " AND admission_id = #{admissionId} LIMIT 1")
    Map<String, Object> pathwayActiveEnroll(@Param("admissionId") Long admissionId);

    /** 路径模板详情（同 BizPathwayMapper#selectPathwayById）。 */
    @Select("SELECT * FROM hn_biz_his.biz_pathway WHERE id = #{id} AND del_flag = 0")
    Map<String, Object> pathwayById(@Param("id") Long id);

    /** 使用中模板下拉（status=2，按科室可过滤，同 BizPathwayMapper#selectActiveList）。 */
    @Select("""
            <script>
            SELECT * FROM hn_biz_his.biz_pathway
             WHERE del_flag = 0 AND status = 2
             <if test="deptId != null">AND dept_id = #{deptId}</if>
             ORDER BY pathway_code ASC, version DESC
            </script>
            """)
    List<Map<String, Object>> pathwayActiveList(@Param("deptId") Long deptId);

    /** 路径步骤（同 BizPathwayStepMapper#selectStepsByPathwayId）。 */
    @Select("""
            SELECT id, pathway_id, day_no, item_type, item_name, item_code, content, criteria_code, sort_no
              FROM hn_biz_his.biz_pathway_step
             WHERE del_flag = 0 AND pathway_id = #{pathwayId}
             ORDER BY day_no ASC, sort_no ASC, id ASC
            """)
    List<Map<String, Object>> pathwaySteps(@Param("pathwayId") Long pathwayId);

    /** 三测单表头（住院单 + 患者姓名 + 床号）。 */
    @Select("""
            SELECT a.admission_id, a.admission_no, a.bed_id, p.patient_name, b.bed_no
              FROM hn_biz_his.biz_admission a
              LEFT JOIN hn_biz_his.biz_patient p ON p.id = a.patient_id AND p.del_flag = 0
              LEFT JOIN hn_biz_his.sys_bed b ON b.bed_id = a.bed_id
             WHERE a.admission_id = #{admissionId} AND a.del_flag = 0
            """)
    Map<String, Object> tempSheetHeader(@Param("admissionId") Long admissionId);

    /**
     * 三测单数据点（nursing_type=1 三测单，按测量时间升序 —— 曲线不能分页）。
     *
     * <p>endTime 由调用方补齐「当天 23:59:59」，日期串直接比大小会漏掉当天时点。
     */
    @Select("""
            <script>
            SELECT * FROM hn_biz_his.biz_nursing_record
             WHERE del_flag = 0
               AND admission_id = #{admissionId}
               AND nursing_type = 1
             <if test="beginTime != null">AND measure_time &gt;= #{beginTime}</if>
             <if test="endTime != null">AND measure_time &lt;= #{endTime}</if>
             ORDER BY measure_time ASC, id ASC
            </script>
            """)
    List<Map<String, Object>> tempSheetPoints(@Param("admissionId") Long admissionId,
                                              @Param("beginTime") String beginTime,
                                              @Param("endTime") String endTime);

    /** 检验项目明细（同 MedicalItemServiceImpl#laboratoryDetailList：只取启用项，按 sort_order 升序）。 */
    @Select("""
            SELECT id, laboratory_item_id, item_code, item_name, unit, reference_range, sort_order, status
              FROM hn_biz_his.sys_laboratory_item_detail
             WHERE laboratory_item_id = #{laboratoryItemId} AND status = 1 AND del_flag = 0
             ORDER BY sort_order ASC
            """)
    List<Map<String, Object>> laboratoryItemDetails(@Param("laboratoryItemId") Long laboratoryItemId);

    /**
     * 营养风险筛查（同一住院单，投影与排序同 BizNutritionScreenMapper#selectByAdmission）。
     *
     * <p>文案列由 SQL 算出（screenTypeText/riskFlagText/screenSourceText/reScreenDue），
     * 仿真只读不重算，保证和 HIS 页面逐字一致。
     */
    @Select("""
            SELECT s.*,
                   a.admission_no,
                   a.admit_status,
                   p.gender,
                   p.age,
                   CASE s.screen_type WHEN 1 THEN 'NRS2002 营养风险筛查' WHEN 2 THEN 'PG-SGA 主观整体评估'
                                      WHEN 3 THEN 'MNA 老年微型营养评估' ELSE '未知' END AS screen_type_text,
                   CASE s.risk_flag WHEN 0 THEN '无营养风险' WHEN 1 THEN '有营养风险' ELSE '未知' END AS risk_flag_text,
                   CASE s.screen_source WHEN 1 THEN '入院48小时内' WHEN 2 THEN '病情变化复筛'
                                        WHEN 3 THEN '术后复筛' WHEN 4 THEN '定期复筛' ELSE '未知' END AS screen_source_text,
                   CASE WHEN s.next_screen_date IS NOT NULL AND s.next_screen_date <= CURDATE()
                        THEN 1 ELSE 0 END AS re_screen_due
              FROM hn_biz_his.biz_nutrition_screen s
              LEFT JOIN hn_biz_his.biz_admission a ON a.admission_id = s.admission_id AND a.del_flag = 0
              LEFT JOIN hn_biz_his.biz_patient p ON p.id = s.patient_id AND p.del_flag = 0
             WHERE s.del_flag = 0 AND s.admission_id = #{admissionId}
             ORDER BY s.screen_time DESC, s.id DESC
            """)
    List<Map<String, Object>> nutritionScreenByAdmission(@Param("admissionId") Long admissionId);

    /** 膳食方案（同一住院单，投影与排序同 BizDietPlanMapper#selectByAdmission）。 */
    @Select("""
            SELECT v.*,
                   a.admission_no,
                   a.admit_status,
                   p.gender,
                   p.age,
                   CASE v.source WHEN 1 THEN '医嘱派生' WHEN 2 THEN '营养师登记' ELSE '未知' END AS source_text,
                   CASE v.diet_category WHEN 1 THEN '基本饮食' WHEN 2 THEN '治疗饮食'
                                        WHEN 3 THEN '诊断试验饮食' WHEN 4 THEN '营养支持' ELSE '未知' END AS diet_category_text,
                   CASE v.route WHEN 1 THEN '口服' WHEN 2 THEN '管饲' WHEN 3 THEN '静脉（肠外）' ELSE '未知' END AS route_text,
                   CASE v.route WHEN 1 THEN 1 ELSE 0 END AS needs_meal,
                   CASE v.plan_status WHEN 1 THEN '执行中' WHEN 2 THEN '已停止' WHEN 3 THEN '已作废' ELSE '未知' END AS plan_status_text,
                   CASE v.confirm_status WHEN 0 THEN '待接收' WHEN 1 THEN '已接收' WHEN 2 THEN '已退回' ELSE '未知' END AS confirm_status_text,
                   (SELECT COUNT(*) FROM hn_biz_his.biz_meal_order m
                     WHERE m.del_flag = 0 AND m.diet_plan_id = v.id AND m.meal_date = CURDATE()) AS today_meal_count
              FROM hn_biz_his.biz_diet_plan v
              LEFT JOIN hn_biz_his.biz_admission a ON a.admission_id = v.admission_id AND a.del_flag = 0
              LEFT JOIN hn_biz_his.biz_patient p ON p.id = v.patient_id AND p.del_flag = 0
             WHERE v.del_flag = 0 AND v.admission_id = #{admissionId}
             ORDER BY v.plan_status ASC, v.start_time DESC, v.id DESC
            """)
    List<Map<String, Object>> dietPlanByAdmission(@Param("admissionId") Long admissionId);

    /** 问卷模板主表（随访问卷取题目用）。 */
    @Select("SELECT * FROM hn_biz_his.biz_survey_template WHERE id = #{id} AND del_flag = 0")
    Map<String, Object> surveyTemplateById(@Param("id") Long id);

    /** 问卷模板题目，按 seq_no 排（同 BizSurveyItemMapper#selectByTemplate）。 */
    @Select("SELECT * FROM hn_biz_his.biz_survey_item WHERE template_id = #{templateId} AND del_flag = 0"
            + " ORDER BY seq_no ASC, id ASC")
    List<Map<String, Object>> surveyItemsByTemplate(@Param("templateId") Long templateId);

    /** 科室名（交班口径要回显「交代哪个科」）。 */
    @Select("SELECT id, dept_name FROM hn_biz_his.sys_department WHERE id = #{deptId}")
    Map<String, Object> departmentBrief(@Param("deptId") Long deptId);

    /**
     * 急诊待交班清单（口径同 EmergencyServiceImpl#handoverScope）：
     * 本科室在治（候诊/诊治中/留观），fromEmpId 非空时只出「本人名下 + 无主」，无主的排最前。
     */
    @Select("""
            <script>
            SELECT e.* FROM hn_biz_his.biz_emergency e
             WHERE e.del_flag = 0 AND e.dept_id = #{deptId}
               AND e.emergency_status IN (1, 2, 3)
             <if test="fromEmpId != null">AND (e.doctor_id IS NULL OR e.doctor_id = #{fromEmpId})</if>
             ORDER BY (e.doctor_id IS NULL) DESC, e.admission_time ASC
            </script>
            """)
    List<Map<String, Object>> emergencyHandoverPending(@Param("deptId") Long deptId,
                                                      @Param("fromEmpId") Long fromEmpId);

    /** 麻醉术前访视单（按手术申请查，PROJECTION 同 BizAnesthesiaVisitMapper）。 */
    @Select("""
            SELECT v.*, p.patient_no, a.admission_no,
                   o.planned_operation_name, o.planned_start_time, o.operation_room,
                   o.surgeon_name, o.operation_status, o.is_emergency
              FROM hn_biz_his.biz_anesthesia_visit v
              LEFT JOIN hn_biz_his.biz_patient p ON p.id = v.patient_id AND p.del_flag = 0
              LEFT JOIN hn_biz_his.biz_admission a ON a.admission_id = v.admission_id AND a.del_flag = 0
              LEFT JOIN hn_biz_his.biz_operation_apply o ON o.id = v.apply_id AND o.del_flag = 0
             WHERE v.del_flag = 0 AND v.apply_id = #{applyId}
             LIMIT 1
            """)
    Map<String, Object> anesthesiaVisitByApply(@Param("applyId") Long applyId);

    /** 麻醉记录单（按手术申请查，PROJECTION 同 BizAnesthesiaRecordMapper）。 */
    @Select("""
            SELECT r.*, p.patient_no, a.admission_no,
                   v.visit_no, v.visit_status, v.conclusion AS visit_conclusion,
                   o.planned_operation_name, o.actual_operation_name, o.operation_room,
                   o.planned_start_time, o.operation_status,
                   o.anesthesia_type AS apply_anesthesia_type, o.surgeon_name, o.is_emergency
              FROM hn_biz_his.biz_anesthesia_record r
              LEFT JOIN hn_biz_his.biz_patient p ON p.id = r.patient_id AND p.del_flag = 0
              LEFT JOIN hn_biz_his.biz_admission a ON a.admission_id = r.admission_id AND a.del_flag = 0
              LEFT JOIN hn_biz_his.biz_anesthesia_visit v ON v.id = r.visit_id AND v.del_flag = 0
              LEFT JOIN hn_biz_his.biz_operation_apply o ON o.id = r.apply_id AND o.del_flag = 0
             WHERE r.del_flag = 0 AND r.apply_id = #{applyId}
             LIMIT 1
            """)
    Map<String, Object> anesthesiaRecordByApply(@Param("applyId") Long applyId);

    /** 术中体征（按采样时间升序，同 AnesthesiaRecordServiceImpl#listVitals）。 */
    @Select("SELECT * FROM hn_biz_his.biz_anesthesia_vital WHERE del_flag = 0 AND record_id = #{recordId}"
            + " ORDER BY sample_time, id")
    List<Map<String, Object>> anesthesiaVitals(@Param("recordId") Long recordId);

    /** 术中用药（按给药时间升序，同 #listMeds）。 */
    @Select("SELECT * FROM hn_biz_his.biz_anesthesia_med WHERE del_flag = 0 AND record_id = #{recordId}"
            + " ORDER BY med_time, id")
    List<Map<String, Object>> anesthesiaMeds(@Param("recordId") Long recordId);

    /** 单条手术申请（排台候选要按它取科室、级别、术式与计划日期）。 */
    @Select("SELECT * FROM hn_biz_his.biz_operation_apply WHERE del_flag = 0 AND id = #{applyId}")
    Map<String, Object> operationApplyById(@Param("applyId") Long applyId);

    /** 按角色码取在岗员工（麻醉师 / 手术室护士候选），同 SystemFacadeServiceImpl#listActiveEmployeesByPost。 */
    @Select("""
            SELECT e.id, e.emp_name, e.dept_id, d.dept_name, e.title
              FROM hn_biz_his.sys_employee_post p
              JOIN hn_biz_his.sys_role r ON r.id = p.role_id AND r.del_flag = 0
              JOIN hn_biz_his.sys_employee e ON e.id = p.employee_id AND e.del_flag = 0 AND e.status = 1
              LEFT JOIN hn_biz_his.sys_department d ON d.id = e.dept_id
             WHERE r.role_code = #{roleCode}
               AND (p.effective_date IS NULL OR p.effective_date <= CURDATE())
               AND (p.expire_date IS NULL OR p.expire_date >= CURDATE())
             GROUP BY e.id, e.emp_name, e.dept_id, d.dept_name, e.title
             ORDER BY e.id
            """)
    List<Map<String, Object>> activeEmployeesByRoleCode(@Param("roleCode") String roleCode);

    /** 按科室 + 岗位类型取在岗员工（本科室医生候选）。 */
    @Select("""
            SELECT e.id, e.emp_name, e.dept_id, d.dept_name, e.title
              FROM hn_biz_his.sys_employee_post p
              JOIN hn_biz_his.sys_role r ON r.id = p.role_id AND r.del_flag = 0
              JOIN hn_biz_his.sys_employee e ON e.id = p.employee_id AND e.del_flag = 0 AND e.status = 1
              LEFT JOIN hn_biz_his.sys_department d ON d.id = e.dept_id
             WHERE p.dept_id = #{deptId} AND r.staff_type = #{staffType}
               AND (p.effective_date IS NULL OR p.effective_date <= CURDATE())
               AND (p.expire_date IS NULL OR p.expire_date >= CURDATE())
             GROUP BY e.id, e.emp_name, e.dept_id, d.dept_name, e.title
             ORDER BY e.id
            """)
    List<Map<String, Object>> activeEmployeesByStaffType(@Param("deptId") Long deptId,
                                                         @Param("staffType") int staffType);

    /**
     * 有效技术授权（手术/麻醉）：只取仍在有效期内的已授权行，
     * 逐项授权（三、四级手术的 item_scope）在 Java 侧判，与 EmployeeTechAuthServiceImpl#itemScopePasses 同口径。
     */
    @Select("""
            SELECT employee_id, tech_level, item_scope FROM hn_biz_his.sys_employee_tech_auth
             WHERE auth_category = #{category} AND auth_status = 2
               AND valid_from <= #{date} AND (valid_until IS NULL OR valid_until >= #{date})
               AND employee_id IS NOT NULL
            """)
    List<Map<String, Object>> validTechAuths(@Param("category") int category, @Param("date") LocalDate date);

    /** 术式目录里的助手最低人数（先按编码查，查不到再按名称）。 */
    @Select("SELECT min_assistant_count FROM hn_biz_his.sys_operation_catalog"
            + " WHERE del_flag = 0 AND status = 1 AND item_code = #{code} LIMIT 1")
    Integer catalogMinAssistantByCode(@Param("code") String code);

    @Select("SELECT min_assistant_count FROM hn_biz_his.sys_operation_catalog"
            + " WHERE del_flag = 0 AND status = 1 AND item_name = #{name} LIMIT 1")
    Integer catalogMinAssistantByName(@Param("name") String name);

    /** 治疗按次执行流水，按 exec_seq 升序（同 TreatmentServiceImpl#getDetail）。 */
    @Select("SELECT * FROM hn_biz_his.biz_treatment_record WHERE apply_id = #{applyId} ORDER BY exec_seq")
    List<Map<String, Object>> treatmentRecords(@Param("applyId") Long applyId);

    /**
     * 挂号分页（/appoint/listPage）：挂号单自带患者/科室/医生快照，
     * 缴费状态取账单、排队号与队列状态取该挂号最新一条队列（同 AppointServiceImpl#toVOList）。
     */
    @Select("""
            <script>
            SELECT a.*, b.bill_status AS billStatus, b.payable_amount AS totalFee,
                   q.id AS queueId, q.queue_no AS queueNo, q.queue_status AS queueStatus
              FROM hn_biz_his.biz_appoint_info a
              LEFT JOIN hn_biz_his.biz_settlement_bill b ON b.id = a.bill_id
              LEFT JOIN hn_biz_his.biz_queue q ON q.id = (
                     SELECT q2.id FROM hn_biz_his.biz_queue q2
                      WHERE q2.regist_id = a.id AND q2.del_flag = 0
                      ORDER BY q2.id DESC LIMIT 1)
             WHERE a.del_flag = 0
             <if test="patientId != null">AND a.patient_id = #{patientId}</if>
             <if test="doctorId != null">AND a.doctor_id = #{doctorId}</if>
             <if test="visitDate != null">AND a.visit_date = #{visitDate}</if>
             <if test="registStatus != null">AND a.regist_status = #{registStatus}</if>
             <if test="registTypes != null and registTypes.size() > 0">
               AND a.regist_type IN <foreach collection="registTypes" item="t" open="(" separator="," close=")">#{t}</foreach>
             </if>
             <if test="beginTime != null">AND a.create_time &gt;= #{beginTime}</if>
             <if test="endTime != null">AND a.create_time &lt;= #{endTime}</if>
             <if test="deptIds != null and deptIds.size() > 0">
               AND a.dept_id IN <foreach collection="deptIds" item="d" open="(" separator="," close=")">#{d}</foreach>
             </if>
             ORDER BY a.create_time DESC, a.id DESC
             LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<Map<String, Object>> appointPage(@Param("patientId") Long patientId, @Param("doctorId") Long doctorId,
                                          @Param("visitDate") LocalDate visitDate,
                                          @Param("registStatus") Integer registStatus,
                                          @Param("registTypes") List<Integer> registTypes,
                                          @Param("beginTime") LocalDateTime beginTime,
                                          @Param("endTime") LocalDateTime endTime,
                                          @Param("deptIds") List<Long> deptIds,
                                          @Param("limit") int limit, @Param("offset") int offset);

    /** 挂号分页总数（与 appointPage 同一套条件，只换 count）。 */
    @Select("""
            <script>
            SELECT COUNT(*) FROM hn_biz_his.biz_appoint_info a
             WHERE a.del_flag = 0
             <if test="patientId != null">AND a.patient_id = #{patientId}</if>
             <if test="doctorId != null">AND a.doctor_id = #{doctorId}</if>
             <if test="visitDate != null">AND a.visit_date = #{visitDate}</if>
             <if test="registStatus != null">AND a.regist_status = #{registStatus}</if>
             <if test="registTypes != null and registTypes.size() > 0">
               AND a.regist_type IN <foreach collection="registTypes" item="t" open="(" separator="," close=")">#{t}</foreach>
             </if>
             <if test="beginTime != null">AND a.create_time &gt;= #{beginTime}</if>
             <if test="endTime != null">AND a.create_time &lt;= #{endTime}</if>
             <if test="deptIds != null and deptIds.size() > 0">
               AND a.dept_id IN <foreach collection="deptIds" item="d" open="(" separator="," close=")">#{d}</foreach>
             </if>
            </script>
            """)
    long appointCount(@Param("patientId") Long patientId, @Param("doctorId") Long doctorId,
                      @Param("visitDate") LocalDate visitDate, @Param("registStatus") Integer registStatus,
                      @Param("registTypes") List<Integer> registTypes,
                      @Param("beginTime") LocalDateTime beginTime, @Param("endTime") LocalDateTime endTime,
                      @Param("deptIds") List<Long> deptIds);
    // ==== 第 35 批：结算账单 / 药品入库 / 输液绑定 / 治疗申请 ====

    /**
     * 结算账单分页（同 SettlementBillServiceImpl#buildWrapper：bill_time DESC, id DESC）。
     *
     * <p>宽度照表全列；unpaidAmount 用 SQL 复刻 unpaidOf 口径（3-已支付/4-已作废/5-已退费 → 0，
     * 其余 payable − (paid − refund)）；feeComposition 是逐单按费用类别聚合，simlab 不用，未复刻。
     * 未按科室范围收口。
     */
    @Select("<script>SELECT b.*, CASE WHEN b.bill_status IN (3, 4, 5) THEN 0"
            + " ELSE ROUND(IFNULL(b.payable_amount, 0) - (IFNULL(b.paid_amount, 0) - IFNULL(b.refund_amount, 0)), 2)"
            + " END AS unpaid_amount"
            + " FROM hn_biz_his.biz_settlement_bill b WHERE b.del_flag = 0"
            + " <if test='encounterType != null'> AND b.encounter_type = #{encounterType} </if>"
            + " <if test='encounterId != null'> AND b.encounter_id = #{encounterId} </if>"
            + " <if test='patientId != null'> AND b.patient_id = #{patientId} </if>"
            + " <if test='unpaidOnly != null and unpaidOnly'> AND b.bill_status IN (1, 2) </if>"
            + " <if test='billStatusList != null and billStatusList.size() &gt; 0'> AND b.bill_status IN"
            + " <foreach collection='billStatusList' item='st' open='(' separator=',' close=')'>#{st}</foreach></if>"
            + " <if test='billStatus != null and (billStatusList == null or billStatusList.size() == 0)'>"
            + " AND b.bill_status = #{billStatus} </if>"
            + " <if test='billType != null'> AND b.bill_type = #{billType} </if>"
            + " <if test='settlementMode != null'> AND b.settlement_mode = #{settlementMode} </if>"
            + " <if test='billById != null'> AND b.bill_by_id = #{billById} </if>"
            + " <if test='beginDate != null'> AND b.bill_date &gt;= #{beginDate} </if>"
            + " <if test='endDate != null'> AND b.bill_date &lt;= #{endDate} </if>"
            + " <if test='keyword != null'> AND (b.bill_no LIKE CONCAT('%', #{keyword}, '%')"
            + " OR b.patient_name LIKE CONCAT('%', #{keyword}, '%')"
            + " OR b.encounter_no LIKE CONCAT('%', #{keyword}, '%')) </if>"
            + " ORDER BY b.bill_time DESC, b.id DESC LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> settlementBillPage(@Param("encounterType") Integer encounterType,
                                                @Param("encounterId") Long encounterId,
                                                @Param("patientId") Long patientId,
                                                @Param("unpaidOnly") Boolean unpaidOnly,
                                                @Param("billStatus") Integer billStatus,
                                                @Param("billStatusList") List<Integer> billStatusList,
                                                @Param("billType") Integer billType,
                                                @Param("settlementMode") Integer settlementMode,
                                                @Param("billById") Long billById,
                                                @Param("beginDate") LocalDate beginDate,
                                                @Param("endDate") LocalDate endDate,
                                                @Param("keyword") String keyword,
                                                @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM hn_biz_his.biz_settlement_bill b WHERE b.del_flag = 0"
            + " <if test='encounterType != null'> AND b.encounter_type = #{encounterType} </if>"
            + " <if test='encounterId != null'> AND b.encounter_id = #{encounterId} </if>"
            + " <if test='patientId != null'> AND b.patient_id = #{patientId} </if>"
            + " <if test='unpaidOnly != null and unpaidOnly'> AND b.bill_status IN (1, 2) </if>"
            + " <if test='billStatusList != null and billStatusList.size() &gt; 0'> AND b.bill_status IN"
            + " <foreach collection='billStatusList' item='st' open='(' separator=',' close=')'>#{st}</foreach></if>"
            + " <if test='billStatus != null and (billStatusList == null or billStatusList.size() == 0)'>"
            + " AND b.bill_status = #{billStatus} </if>"
            + " <if test='billType != null'> AND b.bill_type = #{billType} </if>"
            + " <if test='settlementMode != null'> AND b.settlement_mode = #{settlementMode} </if>"
            + " <if test='billById != null'> AND b.bill_by_id = #{billById} </if>"
            + " <if test='beginDate != null'> AND b.bill_date &gt;= #{beginDate} </if>"
            + " <if test='endDate != null'> AND b.bill_date &lt;= #{endDate} </if>"
            + " <if test='keyword != null'> AND (b.bill_no LIKE CONCAT('%', #{keyword}, '%')"
            + " OR b.patient_name LIKE CONCAT('%', #{keyword}, '%')"
            + " OR b.encounter_no LIKE CONCAT('%', #{keyword}, '%')) </if></script>")
    long settlementBillCount(@Param("encounterType") Integer encounterType,
                             @Param("encounterId") Long encounterId,
                             @Param("patientId") Long patientId,
                             @Param("unpaidOnly") Boolean unpaidOnly,
                             @Param("billStatus") Integer billStatus,
                             @Param("billStatusList") List<Integer> billStatusList,
                             @Param("billType") Integer billType,
                             @Param("settlementMode") Integer settlementMode,
                             @Param("billById") Long billById,
                             @Param("beginDate") LocalDate beginDate,
                             @Param("endDate") LocalDate endDate,
                             @Param("keyword") String keyword);

    /**
     * 药品入库单分页（同 BizDrugInboundMapper#selectInboundPage：create_time DESC, id DESC）。
     * item_count 是有效明细条数（detail_status &lt;&gt; 3 已取消）。
     */
    @Select("<script>SELECT i.*, IFNULL(d.item_count, 0) AS item_count"
            + " FROM hn_biz_his.biz_drug_inbound i"
            + " LEFT JOIN (SELECT inbound_id, COUNT(*) AS item_count FROM hn_biz_his.biz_drug_inbound_detail"
            + "            WHERE del_flag = 0 AND detail_status &lt;&gt; 3 GROUP BY inbound_id) d"
            + "       ON d.inbound_id = i.id"
            + " WHERE i.del_flag = 0"
            + " <if test='inboundNo != null'> AND i.inbound_no LIKE CONCAT('%', #{inboundNo}, '%') </if>"
            + " <if test='inboundType != null'> AND i.inbound_type = #{inboundType} </if>"
            + " <if test='inboundStatus != null'> AND i.inbound_status = #{inboundStatus} </if>"
            + " <if test='purchaseOrderNo != null'> AND i.purchase_order_no LIKE CONCAT('%', #{purchaseOrderNo}, '%') </if>"
            + " <if test='dateStart != null'> AND DATE(i.create_time) &gt;= #{dateStart} </if>"
            + " <if test='dateEnd != null'> AND DATE(i.create_time) &lt;= #{dateEnd} </if>"
            + " ORDER BY i.create_time DESC, i.id DESC LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> drugInboundPage(@Param("inboundNo") String inboundNo,
                                              @Param("inboundType") Integer inboundType,
                                              @Param("inboundStatus") Integer inboundStatus,
                                              @Param("purchaseOrderNo") String purchaseOrderNo,
                                              @Param("dateStart") String dateStart,
                                              @Param("dateEnd") String dateEnd,
                                              @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM hn_biz_his.biz_drug_inbound i WHERE i.del_flag = 0"
            + " <if test='inboundNo != null'> AND i.inbound_no LIKE CONCAT('%', #{inboundNo}, '%') </if>"
            + " <if test='inboundType != null'> AND i.inbound_type = #{inboundType} </if>"
            + " <if test='inboundStatus != null'> AND i.inbound_status = #{inboundStatus} </if>"
            + " <if test='purchaseOrderNo != null'> AND i.purchase_order_no LIKE CONCAT('%', #{purchaseOrderNo}, '%') </if>"
            + " <if test='dateStart != null'> AND DATE(i.create_time) &gt;= #{dateStart} </if>"
            + " <if test='dateEnd != null'> AND DATE(i.create_time) &lt;= #{dateEnd} </if></script>")
    long drugInboundCount(@Param("inboundNo") String inboundNo,
                          @Param("inboundType") Integer inboundType,
                          @Param("inboundStatus") Integer inboundStatus,
                          @Param("purchaseOrderNo") String purchaseOrderNo,
                          @Param("dateStart") String dateStart,
                          @Param("dateEnd") String dateEnd);

    /**
     * 当前在用设备绑定（同 IotDeviceBindMapper#selectActiveBinds，bind_time DESC）。
     * 设备名从档案表取，避免绑定表再存一份名称漂移；HIS 侧的科室范围收口在此未复刻。
     */
    @Select("SELECT b.id, b.device_no AS deviceNo, b.device_type AS deviceType,"
            + " d.device_name AS deviceName, b.patient_id AS patientId, b.admission_id AS admissionId,"
            + " b.bed_id AS bedId, b.bed_no AS bedNo, b.ward_id AS wardId, b.dept_id AS deptId,"
            + " b.bind_source AS bindSource, b.bind_by AS bindBy, b.bind_time AS bindTime"
            + " FROM hn_biz_his.biz_iot_device_bind b"
            + " LEFT JOIN hn_biz_his.biz_iot_device d ON d.device_no = b.device_no AND d.del_flag = 0"
            + " WHERE b.del_flag = 0 AND b.bind_status = 1"
            + " AND (#{deviceType} IS NULL OR b.device_type = #{deviceType})"
            + " ORDER BY b.bind_time DESC")
    List<Map<String, Object>> activeIotBinds(@Param("deviceType") String deviceType);

    /**
     * 我的治疗/处置申请分页（同 TreatmentServiceImpl#listPageMyApplies：医生本人 apply_id DESC）。
     *
     * <p>「我的」按登录人 employeeId 收口（HIS 用 CurrentUser），keyword 命中患者姓名/患者号/申请号/项目名。
     * biz_treatment_apply 没有 del_flag 列，故不加删除过滤。
     */
    @Select("<script>SELECT a.* FROM hn_biz_his.biz_treatment_apply a WHERE a.doctor_id = #{doctorId}"
            + " <if test='keyword != null'> AND (a.patient_name LIKE CONCAT('%', #{keyword}, '%')"
            + " OR a.patient_no LIKE CONCAT('%', #{keyword}, '%')"
            + " OR a.apply_no LIKE CONCAT('%', #{keyword}, '%')"
            + " OR a.item_name LIKE CONCAT('%', #{keyword}, '%')) </if>"
            + " <if test='patientId != null'> AND a.patient_id = #{patientId} </if>"
            + " <if test='registId != null'> AND a.regist_id = #{registId} </if>"
            + " <if test='applyStatus != null'> AND a.apply_status = #{applyStatus} </if>"
            + " <if test='startDate != null'> AND a.start_date &gt;= #{startDate} </if>"
            + " <if test='endDate != null'> AND a.start_date &lt;= #{endDate} </if>"
            + " ORDER BY a.apply_id DESC LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> treatmentApplyPage(@Param("doctorId") Long doctorId,
                                                 @Param("keyword") String keyword,
                                                 @Param("patientId") Long patientId,
                                                 @Param("registId") Long registId,
                                                 @Param("applyStatus") Integer applyStatus,
                                                 @Param("startDate") LocalDate startDate,
                                                 @Param("endDate") LocalDate endDate,
                                                 @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM hn_biz_his.biz_treatment_apply a WHERE a.doctor_id = #{doctorId}"
            + " <if test='keyword != null'> AND (a.patient_name LIKE CONCAT('%', #{keyword}, '%')"
            + " OR a.patient_no LIKE CONCAT('%', #{keyword}, '%')"
            + " OR a.apply_no LIKE CONCAT('%', #{keyword}, '%')"
            + " OR a.item_name LIKE CONCAT('%', #{keyword}, '%')) </if>"
            + " <if test='patientId != null'> AND a.patient_id = #{patientId} </if>"
            + " <if test='registId != null'> AND a.regist_id = #{registId} </if>"
            + " <if test='applyStatus != null'> AND a.apply_status = #{applyStatus} </if>"
            + " <if test='startDate != null'> AND a.start_date &gt;= #{startDate} </if>"
            + " <if test='endDate != null'> AND a.start_date &lt;= #{endDate} </if></script>")
    long treatmentApplyCount(@Param("doctorId") Long doctorId,
                             @Param("keyword") String keyword,
                             @Param("patientId") Long patientId,
                             @Param("registId") Long registId,
                             @Param("applyStatus") Integer applyStatus,
                             @Param("startDate") LocalDate startDate,
                             @Param("endDate") LocalDate endDate);
    // ==== 第 36 批：死亡登记 / 医保结算结果 / 满意度发放 / 供应商下拉 ====

    /**
     * 死亡登记簿分页（同 BizDeathRegistrationMapper#selectRegisterPage：death_time DESC, id DESC）。
     *
     * <p>certStatus 是证明单状态子查询；民警/纠纷/日期区间筛选 simlab 不用，未复刻；
     * HIS 的科室范围收口（受限角色只看本科）在此未复刻。
     */
    @Select("<script>SELECT r.*, (SELECT c.cert_status FROM hn_biz_his.biz_death_certificate c"
            + " WHERE c.id = r.cert_id) AS cert_status"
            + " FROM hn_biz_his.biz_death_registration r WHERE r.del_flag = 0"
            + " <if test='keyword != null'> AND (r.register_no LIKE CONCAT('%', #{keyword}, '%')"
            + " OR r.patient_name LIKE CONCAT('%', #{keyword}, '%')) </if>"
            + " <if test='registerStatus != null'> AND r.register_status = #{registerStatus} </if>"
            + " <if test='deathType != null'> AND r.death_type = #{deathType} </if>"
            + " ORDER BY r.death_time DESC, r.id DESC LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> deathRegisterPage(@Param("keyword") String keyword,
                                                @Param("registerStatus") Integer registerStatus,
                                                @Param("deathType") Integer deathType,
                                                @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM hn_biz_his.biz_death_registration r WHERE r.del_flag = 0"
            + " <if test='keyword != null'> AND (r.register_no LIKE CONCAT('%', #{keyword}, '%')"
            + " OR r.patient_name LIKE CONCAT('%', #{keyword}, '%')) </if>"
            + " <if test='registerStatus != null'> AND r.register_status = #{registerStatus} </if>"
            + " <if test='deathType != null'> AND r.death_type = #{deathType} </if></script>")
    long deathRegisterCount(@Param("keyword") String keyword,
                            @Param("registerStatus") Integer registerStatus,
                            @Param("deathType") Integer deathType);

    /**
     * 医保结算结果分页（同 MedpaySettleServiceImpl#resultPage：settle_time DESC, id DESC）。
     * payMode / keyword 的空串按「未筛选」处理（前端下拉默认值就是空串）。
     */
    @Select("<script>SELECT m.* FROM hn_biz_his.biz_medpay_settle m WHERE m.del_flag = 0"
            + " <if test='payMode != null'> AND m.pay_mode = #{payMode} </if>"
            + " <if test='calcStatus != null'> AND m.calc_status = #{calcStatus} </if>"
            + " <if test='source != null'> AND m.source = #{source} </if>"
            + " <if test='keyword != null'> AND (m.patient_name LIKE CONCAT('%', #{keyword}, '%')"
            + " OR m.bill_no LIKE CONCAT('%', #{keyword}, '%')"
            + " OR m.group_code LIKE CONCAT('%', #{keyword}, '%')"
            + " OR m.group_name LIKE CONCAT('%', #{keyword}, '%')) </if>"
            + " ORDER BY m.settle_time DESC, m.id DESC LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> medpayResultPage(@Param("payMode") String payMode,
                                               @Param("calcStatus") Integer calcStatus,
                                               @Param("source") Integer source,
                                               @Param("keyword") String keyword,
                                               @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM hn_biz_his.biz_medpay_settle m WHERE m.del_flag = 0"
            + " <if test='payMode != null'> AND m.pay_mode = #{payMode} </if>"
            + " <if test='calcStatus != null'> AND m.calc_status = #{calcStatus} </if>"
            + " <if test='source != null'> AND m.source = #{source} </if>"
            + " <if test='keyword != null'> AND (m.patient_name LIKE CONCAT('%', #{keyword}, '%')"
            + " OR m.bill_no LIKE CONCAT('%', #{keyword}, '%')"
            + " OR m.group_code LIKE CONCAT('%', #{keyword}, '%')"
            + " OR m.group_name LIKE CONCAT('%', #{keyword}, '%')) </if></script>")
    long medpayResultCount(@Param("payMode") String payMode,
                           @Param("calcStatus") Integer calcStatus,
                           @Param("source") Integer source,
                           @Param("keyword") String keyword);

    /**
     * 满意度发放台账分页（同 BizSurveyDispatchMapper#selectDispatchPage：id DESC）。
     *
     * <p>overdue 与 HIS 同口径（未完成且已过期）；手机号在这里不脱敏——simlab 是内部读方、不对外展示，
     * 接口侧脱敏由 HIS 的 decorateDispatch 负责。HIS 的科室范围收口在此未复刻。
     */
    @Select("<script>SELECT d.*,"
            + " CASE WHEN d.dispatch_status &lt; 3 AND d.expire_time IS NOT NULL AND d.expire_time &lt; NOW()"
            + " THEN 1 ELSE 0 END AS overdue"
            + " FROM hn_biz_his.biz_survey_dispatch d WHERE d.del_flag = 0"
            + " <if test='keyword != null'> AND (d.dispatch_no LIKE CONCAT('%', #{keyword}, '%')"
            + " OR d.patient_name LIKE CONCAT('%', #{keyword}, '%')) </if>"
            + " <if test='patientId != null'> AND d.patient_id = #{patientId} </if>"
            + " <if test='sourceType != null'> AND d.source_type = #{sourceType} </if>"
            + " <if test='dispatchStatus != null'> AND d.dispatch_status = #{dispatchStatus} </if>"
            + " <if test='channel != null'> AND d.channel = #{channel} </if>"
            + " <if test='overdueOnly != null and overdueOnly'> AND d.dispatch_status &lt; 3"
            + " AND d.expire_time IS NOT NULL AND d.expire_time &lt; NOW() </if>"
            + " ORDER BY d.id DESC LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> surveyDispatchPage(@Param("keyword") String keyword,
                                                 @Param("patientId") Long patientId,
                                                 @Param("sourceType") Integer sourceType,
                                                 @Param("dispatchStatus") Integer dispatchStatus,
                                                 @Param("channel") Integer channel,
                                                 @Param("overdueOnly") Boolean overdueOnly,
                                                 @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM hn_biz_his.biz_survey_dispatch d WHERE d.del_flag = 0"
            + " <if test='keyword != null'> AND (d.dispatch_no LIKE CONCAT('%', #{keyword}, '%')"
            + " OR d.patient_name LIKE CONCAT('%', #{keyword}, '%')) </if>"
            + " <if test='patientId != null'> AND d.patient_id = #{patientId} </if>"
            + " <if test='sourceType != null'> AND d.source_type = #{sourceType} </if>"
            + " <if test='dispatchStatus != null'> AND d.dispatch_status = #{dispatchStatus} </if>"
            + " <if test='channel != null'> AND d.channel = #{channel} </if>"
            + " <if test='overdueOnly != null and overdueOnly'> AND d.dispatch_status &lt; 3"
            + " AND d.expire_time IS NOT NULL AND d.expire_time &lt; NOW() </if></script>")
    long surveyDispatchCount(@Param("keyword") String keyword,
                             @Param("patientId") Long patientId,
                             @Param("sourceType") Integer sourceType,
                             @Param("dispatchStatus") Integer dispatchStatus,
                             @Param("channel") Integer channel,
                             @Param("overdueOnly") Boolean overdueOnly);

    /** 供应商下拉（同 SupplierServiceImpl#selectList：status=1，supplier_code ASC；接口 data 是数组）。 */
    @Select("<script>SELECT s.* FROM hn_biz_his.sys_supplier s WHERE s.status = 1"
            + " <if test='supplierType != null'> AND s.supplier_type = #{supplierType} </if>"
            + " ORDER BY s.supplier_code ASC</script>")
    List<Map<String, Object>> supplierSelectList(@Param("supplierType") Integer supplierType);
    // ==== 第 37 批：待收费就诊 / 慢特病备案台账 / 麻醉体征 ====

    /**
     * 收费台「待收费就诊」分页（照抄 BizSettlementBillMapper#selectPendingEncounterPage）。
     *
     * <p>外层包子查询：MP 分页 count 的 join 优化会删掉无人引用的 LEFT JOIN，内层条件引用聚合列时
     * 报 Unknown column。每张表只扫一遍（记账待收 + 账单待付各自分组后 UNION ALL，再按就诊合并）。
     * FORCE INDEX 钉住聚合索引 idx_fee_pending / idx_bill_pending，不钉优化器会选错索引、账单段独占 1s。
     */
    @Select("<script>SELECT * FROM ("
            + "  SELECT u.encounterType AS encounterType, u.encounterId AS encounterId,"
            + "         MAX(u.encounterNo) AS encounterNo, MAX(u.patientId) AS patientId,"
            + "         MAX(u.patientNo) AS patientNo, MAX(u.patientName) AS patientName,"
            + "         SUM(u.pendingFeeCount) AS pendingFeeCount, SUM(u.pendingFeeAmount) AS pendingFeeAmount,"
            + "         SUM(u.unpaidBillCount) AS unpaidBillCount, SUM(u.unpaidBillAmount) AS unpaidBillAmount,"
            + "         DATE_FORMAT(MAX(u.lastTime), '%Y-%m-%d %H:%i:%s') AS lastTime"
            + "    FROM ("
            + "          SELECT encounter_type AS encounterType, encounter_id AS encounterId,"
            + "                 MAX(encounter_no) AS encounterNo, MAX(patient_id) AS patientId,"
            + "                 MAX(patient_no) AS patientNo, MAX(patient_name) AS patientName,"
            + "                 COUNT(*) AS pendingFeeCount, SUM(amount) AS pendingFeeAmount,"
            + "                 0 AS unpaidBillCount, 0 AS unpaidBillAmount, MAX(book_time) AS lastTime"
            + "            FROM hn_biz_his.biz_fee_record FORCE INDEX (idx_fee_pending)"
            + "           WHERE del_flag = 0 AND fee_status = 1 AND encounter_type = #{encounterType}"
            + "           GROUP BY encounter_type, encounter_id"
            + "          UNION ALL"
            + "          SELECT encounter_type, encounter_id,"
            + "                 MAX(encounter_no), MAX(patient_id), MAX(patient_no), MAX(patient_name),"
            + "                 0, 0, COUNT(*), SUM(payable_amount - paid_amount), MAX(bill_time)"
            + "            FROM hn_biz_his.biz_settlement_bill FORCE INDEX (idx_bill_pending)"
            + "           WHERE del_flag = 0 AND bill_status IN (1, 2) AND encounter_type = #{encounterType}"
            + "           GROUP BY encounter_type, encounter_id"
            + "         ) u"
            + "   GROUP BY u.encounterType, u.encounterId"
            + ") t"
            + " WHERE (t.pendingFeeCount &gt; 0 OR t.unpaidBillCount &gt; 0)"
            + " <if test='keyword != null'> AND (t.patientName LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR t.patientNo LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR t.encounterNo LIKE CONCAT('%', #{keyword}, '%')) </if>"
            + " ORDER BY t.lastTime DESC, t.encounterId DESC LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> pendingEncounterPage(@Param("encounterType") Integer encounterType,
                                                   @Param("keyword") String keyword,
                                                   @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM ("
            + "  SELECT u.encounterType AS encounterType, u.encounterId AS encounterId,"
            + "         MAX(u.encounterNo) AS encounterNo, MAX(u.patientId) AS patientId,"
            + "         MAX(u.patientNo) AS patientNo, MAX(u.patientName) AS patientName,"
            + "         SUM(u.pendingFeeCount) AS pendingFeeCount, SUM(u.pendingFeeAmount) AS pendingFeeAmount,"
            + "         SUM(u.unpaidBillCount) AS unpaidBillCount, SUM(u.unpaidBillAmount) AS unpaidBillAmount,"
            + "         MAX(u.lastTime) AS lastTime"
            + "    FROM ("
            + "          SELECT encounter_type AS encounterType, encounter_id AS encounterId,"
            + "                 MAX(encounter_no) AS encounterNo, MAX(patient_id) AS patientId,"
            + "                 MAX(patient_no) AS patientNo, MAX(patient_name) AS patientName,"
            + "                 COUNT(*) AS pendingFeeCount, SUM(amount) AS pendingFeeAmount,"
            + "                 0 AS unpaidBillCount, 0 AS unpaidBillAmount, MAX(book_time) AS lastTime"
            + "            FROM hn_biz_his.biz_fee_record FORCE INDEX (idx_fee_pending)"
            + "           WHERE del_flag = 0 AND fee_status = 1 AND encounter_type = #{encounterType}"
            + "           GROUP BY encounter_type, encounter_id"
            + "          UNION ALL"
            + "          SELECT encounter_type, encounter_id,"
            + "                 MAX(encounter_no), MAX(patient_id), MAX(patient_no), MAX(patient_name),"
            + "                 0, 0, COUNT(*), SUM(payable_amount - paid_amount), MAX(bill_time)"
            + "            FROM hn_biz_his.biz_settlement_bill FORCE INDEX (idx_bill_pending)"
            + "           WHERE del_flag = 0 AND bill_status IN (1, 2) AND encounter_type = #{encounterType}"
            + "           GROUP BY encounter_type, encounter_id"
            + "         ) u"
            + "   GROUP BY u.encounterType, u.encounterId"
            + ") t"
            + " WHERE (t.pendingFeeCount &gt; 0 OR t.unpaidBillCount &gt; 0)"
            + " <if test='keyword != null'> AND (t.patientName LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR t.patientNo LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR t.encounterNo LIKE CONCAT('%', #{keyword}, '%')) </if></script>")
    long pendingEncounterCount(@Param("encounterType") Integer encounterType,
                               @Param("keyword") String keyword);

    /**
     * 慢特病备案台账分页（同 YbChronicServiceImpl#regListPage：reg_status ASC, submit_time DESC,
     * register_date DESC, id DESC）。
     *
     * <p>HIS 列表刻意不取 certify_basis 长文本；这里照表全列（simlab 不读该字段）。
     * onlyExpired＝「有效但已过期」，与接口同口径。
     */
    @Select("<script>SELECT r.* FROM hn_biz_his.biz_yb_chronic_reg r WHERE r.del_flag = 0"
            + " <if test='regStatus != null'> AND r.reg_status = #{regStatus} </if>"
            + " <if test='diseaseType != null'> AND r.disease_type = #{diseaseType} </if>"
            + " <if test='catalogId != null'> AND r.catalog_id = #{catalogId} </if>"
            + " <if test='patientId != null'> AND r.patient_id = #{patientId} </if>"
            + " <if test='applicantEmpId != null'> AND r.applicant_emp_id = #{applicantEmpId} </if>"
            + " <if test='keyword != null'> AND (r.reg_no LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR r.patient_name LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR r.patient_no LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR r.disease_name LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR r.applicant_name LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR r.register_emp_name LIKE CONCAT('%', #{keyword}, '%')) </if>"
            + " <if test='onlyExpired != null and onlyExpired'> AND r.reg_status = 1"
            + "   AND r.valid_end IS NOT NULL AND r.valid_end &lt; CURDATE() </if>"
            + " ORDER BY r.reg_status ASC, r.submit_time DESC, r.register_date DESC, r.id DESC"
            + " LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> ybChronicRegPage(@Param("regStatus") Integer regStatus,
                                               @Param("diseaseType") Integer diseaseType,
                                               @Param("catalogId") Long catalogId,
                                               @Param("patientId") Long patientId,
                                               @Param("applicantEmpId") Long applicantEmpId,
                                               @Param("keyword") String keyword,
                                               @Param("onlyExpired") Boolean onlyExpired,
                                               @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM hn_biz_his.biz_yb_chronic_reg r WHERE r.del_flag = 0"
            + " <if test='regStatus != null'> AND r.reg_status = #{regStatus} </if>"
            + " <if test='diseaseType != null'> AND r.disease_type = #{diseaseType} </if>"
            + " <if test='catalogId != null'> AND r.catalog_id = #{catalogId} </if>"
            + " <if test='patientId != null'> AND r.patient_id = #{patientId} </if>"
            + " <if test='applicantEmpId != null'> AND r.applicant_emp_id = #{applicantEmpId} </if>"
            + " <if test='keyword != null'> AND (r.reg_no LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR r.patient_name LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR r.patient_no LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR r.disease_name LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR r.applicant_name LIKE CONCAT('%', #{keyword}, '%')"
            + "   OR r.register_emp_name LIKE CONCAT('%', #{keyword}, '%')) </if>"
            + " <if test='onlyExpired != null and onlyExpired'> AND r.reg_status = 1"
            + "   AND r.valid_end IS NOT NULL AND r.valid_end &lt; CURDATE() </if></script>")
    long ybChronicRegCount(@Param("regStatus") Integer regStatus,
                           @Param("diseaseType") Integer diseaseType,
                           @Param("catalogId") Long catalogId,
                           @Param("patientId") Long patientId,
                           @Param("applicantEmpId") Long applicantEmpId,
                           @Param("keyword") String keyword,
                           @Param("onlyExpired") Boolean onlyExpired);
    // ==== 第 38 批：检查设备下拉 / 住院会诊分页 ====

    /**
     * 可预约检查设备下拉（同 ExamDeviceServiceImpl#selectList：status=1 开放预约，device_code ASC）。
     * itemId 传入时只回「映射表里确实能做该项目」的设备；接口 data 是数组。
     * deviceTypeText 是字典文案，simlab 不用，未复刻。
     */
    @Select("<script>SELECT d.* FROM hn_biz_his.biz_exam_device d"
            + " WHERE d.del_flag = 0 AND d.status = 1"
            + " <if test='deviceType != null'> AND d.device_type = #{deviceType} </if>"
            + " <if test='itemId != null'> AND d.id IN (SELECT i.device_id FROM hn_biz_his.biz_exam_device_item i"
            + "   WHERE i.item_id = #{itemId} AND i.del_flag = 0) </if>"
            + " ORDER BY d.device_code ASC</script>")
    List<Map<String, Object>> examDeviceSelectList(@Param("deviceType") Integer deviceType,
                                                   @Param("itemId") Long itemId);

    // ==== 第 39 批：门诊队列分页 ====

    /**
     * 门诊队列分页（同 QueueServiceImpl#listPage 的过滤与排序口径）。
     *
     * <p>刻意未复刻：deptScope 科室范围收口（simlab 各场景恒传 deptId）、triageLevelText 等展示文案。
     * 挂号侧快照（registNo / revisitRecordId / medicalInsuranceType / registStatus）靠 LEFT JOIN 补，
     * 一对一不放大行数。
     */
    @Select("<script>SELECT q.id, q.queue_no, q.regist_id, q.visit_date, q.patient_id, q.patient_no,"
            + " q.patient_name, q.dept_id, q.dept_name, q.doctor_id, q.doctor_name, q.queue_type,"
            + " q.regist_type, q.queue_status, q.triage_status, q.triage_level, q.room_id, q.room_name,"
            + " q.sequence_no, q.call_time, q.call_count, q.arrive_time, q.start_time, q.end_time,"
            + " q.wait_duration, q.is_overdue, q.overdue_time, q.overdue_reason, q.create_time,"
            + " a.regist_no, a.revisit_record_id, a.medical_insurance_type, a.regist_status"
            + " FROM hn_biz_his.biz_queue q"
            + " LEFT JOIN hn_biz_his.biz_appoint_info a ON a.id = q.regist_id"
            + " WHERE q.del_flag = 0"
            + " <if test='deptId != null'> AND q.dept_id = #{deptId} </if>"
            + " <if test='queueStatuses != null and queueStatuses.size() > 0'>"
            + " AND q.queue_status IN <foreach collection='queueStatuses' item='st' open='(' separator=',' close=')'>#{st}</foreach> </if>"
            + " <if test='(queueStatuses == null or queueStatuses.size() == 0) and queueStatus != null'>"
            + " AND q.queue_status = #{queueStatus} </if>"
            + " <if test='doctorId != null'> AND q.doctor_id = #{doctorId} </if>"
            + " <if test='unTriageOnly != null and unTriageOnly'> AND q.triage_status = 0 </if>"
            + " <if test='registTypes != null and registTypes.size() > 0'>"
            + " AND q.regist_type IN <foreach collection='registTypes' item='rt' open='(' separator=',' close=')'>#{rt}</foreach> </if>"
            + " <if test='visitDate != null'> AND q.visit_date = #{visitDate} </if>"
            + " <if test='arriveBegin != null'> AND q.arrive_time &gt;= #{arriveBegin} </if>"
            + " <if test='arriveEnd != null'> AND q.arrive_time &lt;= #{arriveEnd} </if>"
            + " <if test='keyword != null'> AND (q.patient_name LIKE CONCAT('%', #{keyword}, '%')"
            + " OR q.patient_no LIKE CONCAT('%', #{keyword}, '%')"
            + " OR q.queue_no LIKE CONCAT('%', #{keyword}, '%')"
            + " OR q.regist_id IN (SELECT * FROM (SELECT a2.id FROM hn_biz_his.biz_appoint_info a2"
            + " WHERE a2.regist_no LIKE CONCAT('%', #{keyword}, '%') ORDER BY a2.id LIMIT 500) t)) </if>"
            + " ORDER BY IFNULL(q.triage_level, 4) ASC, q.sequence_no ASC"
            + " LIMIT #{offset}, #{size}</script>")
    List<Map<String, Object>> queuePage(@Param("deptId") Long deptId,
                                        @Param("queueStatus") Integer queueStatus,
                                        @Param("queueStatuses") List<Integer> queueStatuses,
                                        @Param("doctorId") Long doctorId,
                                        @Param("unTriageOnly") Boolean unTriageOnly,
                                        @Param("registTypes") List<Integer> registTypes,
                                        @Param("visitDate") String visitDate,
                                        @Param("arriveBegin") String arriveBegin,
                                        @Param("arriveEnd") String arriveEnd,
                                        @Param("keyword") String keyword,
                                        @Param("offset") int offset, @Param("size") int size);

    @Select("<script>SELECT COUNT(*) FROM hn_biz_his.biz_queue q"
            + " WHERE q.del_flag = 0"
            + " <if test='deptId != null'> AND q.dept_id = #{deptId} </if>"
            + " <if test='queueStatuses != null and queueStatuses.size() > 0'>"
            + " AND q.queue_status IN <foreach collection='queueStatuses' item='st' open='(' separator=',' close=')'>#{st}</foreach> </if>"
            + " <if test='(queueStatuses == null or queueStatuses.size() == 0) and queueStatus != null'>"
            + " AND q.queue_status = #{queueStatus} </if>"
            + " <if test='doctorId != null'> AND q.doctor_id = #{doctorId} </if>"
            + " <if test='unTriageOnly != null and unTriageOnly'> AND q.triage_status = 0 </if>"
            + " <if test='registTypes != null and registTypes.size() > 0'>"
            + " AND q.regist_type IN <foreach collection='registTypes' item='rt' open='(' separator=',' close=')'>#{rt}</foreach> </if>"
            + " <if test='visitDate != null'> AND q.visit_date = #{visitDate} </if>"
            + " <if test='arriveBegin != null'> AND q.arrive_time &gt;= #{arriveBegin} </if>"
            + " <if test='arriveEnd != null'> AND q.arrive_time &lt;= #{arriveEnd} </if>"
            + " <if test='keyword != null'> AND (q.patient_name LIKE CONCAT('%', #{keyword}, '%')"
            + " OR q.patient_no LIKE CONCAT('%', #{keyword}, '%')"
            + " OR q.queue_no LIKE CONCAT('%', #{keyword}, '%')"
            + " OR q.regist_id IN (SELECT * FROM (SELECT a2.id FROM hn_biz_his.biz_appoint_info a2"
            + " WHERE a2.regist_no LIKE CONCAT('%', #{keyword}, '%') ORDER BY a2.id LIMIT 500) t)) </if></script>")
    long queueCount(@Param("deptId") Long deptId,
                    @Param("queueStatus") Integer queueStatus,
                    @Param("queueStatuses") List<Integer> queueStatuses,
                    @Param("doctorId") Long doctorId,
                    @Param("unTriageOnly") Boolean unTriageOnly,
                    @Param("registTypes") List<Integer> registTypes,
                    @Param("visitDate") String visitDate,
                    @Param("arriveBegin") String arriveBegin,
                    @Param("arriveEnd") String arriveEnd,
                    @Param("keyword") String keyword);

}








