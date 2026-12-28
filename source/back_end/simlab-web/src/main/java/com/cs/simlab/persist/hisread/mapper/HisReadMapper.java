package com.cs.simlab.persist.hisread.mapper;

import com.cs.simlab.persist.hisread.HisDrugPO;
import com.cs.simlab.persist.hisread.HisItemPO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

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
                   IFNULL(occupied_beds, 0) AS occupiedBeds, status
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
}
