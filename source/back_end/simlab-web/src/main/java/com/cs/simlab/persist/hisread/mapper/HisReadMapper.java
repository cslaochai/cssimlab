package com.cs.simlab.persist.hisread.mapper;

import com.cs.simlab.persist.hisread.HisDrugPO;
import com.cs.simlab.persist.hisread.HisItemPO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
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
}



