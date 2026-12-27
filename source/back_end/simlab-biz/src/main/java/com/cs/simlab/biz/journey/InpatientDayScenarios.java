package com.cs.simlab.biz.journey;

import java.util.Random;
import com.cs.simlab.common.util.SimRand;

import java.util.Random;
import com.cs.simlab.biz.config.BizSimProperties;
import java.util.Random;
import com.cs.simlab.biz.insurance.MssInsuranceClient;
import java.util.Random;
import com.cs.simlab.biz.persona.AllergyFactory;
import java.util.Random;
import com.cs.simlab.biz.persona.DeptProfile;
import java.util.Random;
import com.cs.simlab.biz.persona.PersonaFactory;
import java.util.Random;
import com.cs.simlab.common.http.CallResult;
import java.util.Random;
import com.cs.simlab.common.http.JsonHttp;
import java.util.Random;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Random;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.Random;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Random;
import java.math.BigDecimal;
import java.util.Random;
import java.time.LocalDate;
import java.util.Random;
import java.time.LocalDateTime;
import java.util.Random;
import java.time.format.DateTimeFormatter;
import java.util.Random;
import java.util.ArrayList;
import java.util.Random;
import java.util.LinkedHashMap;
import java.util.Random;
import java.util.List;
import java.util.Random;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/**
 * 住院一日：一位患者从入院到出院的一天，按护士真实班次与医生真实动作走一遍。
 *
 * <p>现有住院仿真只有边角用例（重复入院、床位冲突、未结算出院），
 * 缺的是「在院期间到底发生了什么」：医生开医嘱、护士校对、护士执行并计费，
 * 以及护理文书三件套（三测单 / 护理记录单 / 护理评估单）。
 *
 * <p>时间轴压缩在 30 小时里（D0 入院 → D1 出院前），所有时点都落在过去：
 * <pre>
 *   D0 09:00  医生开入院医嘱（长期 3 + 临时 4）
 *   D0 09:20  护士校对（未校对不能执行）
 *   D0 09:30  入院护理评估：Braden / Morse / NRS / Caprini / 管路滑脱
 *   D0 10:00  入院首次三测 + 护理记录（白班）
 *   D0 12:00  执行临时医嘱（抽血、CT、心电图、输液）→ 计费
 *   D0 15:00  白班第二次三测
 *   D0 23:00  小夜三测 + 护理记录
 *   D1 07:00  大夜三测 + 护理记录
 *   D1 09:00  Braden 复查（高危每日一次）+ 执行长期医嘱
 *   D1 10:00  结算 → 出院 → 床位释放
 * </pre>
 *
 * <p>护理文书与护理评估不需要电子签名，医嘱链路要（医生开立、护士校对各一次软签），
 * 所以两种情况分开报：证书不可用时医嘱那一段给 SKIP，护理文书照常造完。
 */
public final class InpatientDayScenarios {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private static final int BED_FREE = 1;
    private static final int ADMIT_IN_HOSPITAL = 1;

    private final JsonHttp http;
    private final RolePool pool;
    private final CertSeeder certSeeder;
    private final String signPin;
    private final MssInsuranceClient insurance;
    /** 出院结算收款：医保结算完自付差额走 chaipay 扫码，失败再回退现金。 */
    private final ChaipayPayer qrPayer;

    public InpatientDayScenarios(JsonHttp http, RolePool pool, CertSeeder certSeeder, String signPin,
                                 MssInsuranceClient insurance, BizSimProperties props) {
        this.http = http;
        this.pool = pool;
        this.certSeeder = certSeeder;
        this.signPin = com.cs.simlab.biz.config.SimSignPin.of(signPin);
        this.insurance = insurance;
        this.qrPayer = new ChaipayPayer(props, http, null);
    }

    public Map<String, Object> run() {
        List<Map<String, Object>> steps = new ArrayList<>();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("steps", steps);

        RoleSession doctor = pool.one("doctor");
        if (doctor == null) {
            doctor = pool.one("respdoc");
        }
        RoleSession nurse = pool.one("nurse");
        RoleSession cashier = pool.one("cashier");
        RoleSession itadmin = pool.one("itadmin");
        if (doctor == null || nurse == null) {
            out.put("success", false);
            out.put("failedReason", "缺住院医生或护士岗位账号（respdoc / nurse）");
            return out;
        }

        LocalDateTime now = LocalDateTime.now().withNano(0);
        // 入院 30 小时前：整条时间轴（含次日晨复查）都落在过去，不制造未来时间戳
        LocalDateTime admitAt = now.minusHours(30);
        // 入院/出院登记走护士站：ipd:inpatient:edit 只授给「护士(3)/护士长(10)」，住院医生没有这个码。
        // 床位、护理文书、医嘱执行都落在护士本科室，避免跨科数据范围被拒。
        RoleSession registrar = nurse;

        // ── 0. 电子签名：医生开医嘱、护士校对都要软签，没证书整条医嘱链就断在这 ──
        Map<String, Object> cert = new LinkedHashMap<>();
        cert.put("step", "准备电子签名证书");
        cert.put("doctor", doctor.realName());
        cert.put("nurse", nurse.realName());
        boolean doctorCert = false;
        boolean nurseCert = false;
        if (certSeeder != null && itadmin != null) {
            try {
                doctorCert = certSeeder.ensureIssued(itadmin, doctor.employeeId(), doctor.realName(),
                        doctor.deptId(), "");
                nurseCert = certSeeder.ensureIssued(itadmin, nurse.employeeId(), nurse.realName(),
                        nurse.deptId(), "");
                // [封印 2026-11-29] 不再调用 /emr/signCert/changePin：PIN 已在库里统一为 246810
                // certSeeder.ensurePin(doctor, signPin, List.of("123456"));
                // certSeeder.ensurePin(nurse, signPin, List.of("123456"));
            } catch (Exception e) {
                cert.put("error", e.getMessage());
            }
        }
        cert.put("doctorCert", doctorCert);
        cert.put("nurseCert", nurseCert);
        cert.put("status", doctorCert && nurseCert ? "OK" : "WARN");
        cert.put("tip", "证书由 CA 签发后回填 HIS；没有 CA 时医嘱段会 SKIP，护理文书不受影响");
        steps.add(cert);

        // ── 1. 选床：优先护士所在科室的病区（入院登记与护理文书都在这个科室的数据范围内） ──
        JsonNode ward = wardWithFreeBed(doctor, nurse.deptId());
        if (ward == null) {
            out.put("success", false);
            out.put("failedReason", "没有空闲床位的病区（床位是硬上限，先腾床或加床）");
            return out;
        }
        JsonNode bed = freeBedIn(doctor, ward.path("wardId").asLong());
        if (bed == null) {
            out.put("success", false);
            out.put("failedReason", "病区 " + ward.path("wardName").asText("") + " 取不到空闲床位");
            return out;
        }

        long wardId = ward.path("wardId").asLong();
        long deptId = ward.path("deptId").asLong();
        String wardName = ward.path("wardName").asText("");
        long bedId = bed.path("bedId").asLong();
        String bedNo = bed.path("bedNo").asText("");

        // 本科室没床、床位退到别的科室时，护士/医生一并切到该科室。
        // HIS 的住院单、医嘱、护理文书都按「本科室」数据范围过滤，拿原科室的 token 去查，单据一律看不见。
        RoleSession deptNurse = pool.wardNurseFor(deptId);
        RoleSession deptDoctor = pool.doctorByDept(deptId);
        if (deptNurse != null || deptDoctor != null) {
            if (deptNurse != null) {
                nurse = deptNurse;
                registrar = nurse;
            }
            if (deptDoctor != null) {
                doctor = deptDoctor;
            }
            if (certSeeder != null && itadmin != null) {
                try {
                    doctorCert = certSeeder.ensureIssued(itadmin, doctor.employeeId(), doctor.realName(),
                            doctor.deptId(), "");
                    nurseCert = certSeeder.ensureIssued(itadmin, nurse.employeeId(), nurse.realName(),
                            nurse.deptId(), "");
                    cert.put("doctor", doctor.realName());
                    cert.put("nurse", nurse.realName());
                    cert.put("doctorCert", doctorCert);
                    cert.put("nurseCert", nurseCert);
                    cert.put("status", doctorCert && nurseCert ? "OK" : "WARN");
                } catch (Exception e) {
                    cert.put("error", e.getMessage());
                }
            }
        }

        // ── 2. 建档 → 入院 ──
        PersonaCard persona = createPatient(cashier, steps, ward.path("deptName").asText(""));
        if (persona == null) {
            out.put("success", false);
            out.put("failedReason", "建档失败，见步骤明细");
            return out;
        }
        // 入院诊断按病区所属科室取，并且要跟患者年龄/性别对得上，呼吸内科才写肺炎、新生儿科才写黄疸
        WardDiagnosis.Case diag = WardDiagnosis.pick(ward.path("deptName").asText(""), wardName,
                persona.ageDays, persona.gender);
        long admissionId = admit(registrar, doctor, persona, wardId, bedId, deptId, admitAt,
                diag.name(), diag.icd(), steps);
        if (admissionId <= 0) {
            out.put("success", false);
            out.put("failedReason", "入院办理失败，见步骤明细");
            return out;
        }
        out.put("patientId", persona.patientId);
        out.put("patientNo", persona.patientNo);
        out.put("admissionId", admissionId);
        out.put("wardName", wardName);
        out.put("bedNo", bedNo);
        out.put("admitTime", admitAt.format(TS));

        // ── 3. 医生开医嘱（长期 + 临时）→ 护士校对 ──
        boolean ordersReady = false;
        if (doctorCert && nurseCert) {
            ordersReady = saveOrders(doctor, admissionId, admitAt, steps)
                    && verifyOrders(nurse, admissionId, steps);
        } else {
            Map<String, Object> skip = new LinkedHashMap<>();
            skip.put("step", "医生命令链");
            skip.put("status", "SKIP");
            skip.put("detail", "医生或护士没有有效签名证书，医嘱开立/校对会被签名域拒绝；"
                    + "换证书可用环境或先跑门诊（会顺带办证）");
            steps.add(skip);
        }

        // ── 4. 护理评估：入科当班一张入院评估单一次填完，Braden 高危次日晨复评 ──
        int assessCount = saveAssessments(nurse, admissionId, admitAt, steps);

        // ── 5. 三测单 + 护理记录单：白班 / 小夜 / 大夜 ──
        int recordCount = saveNursingRecords(nurse, admissionId, admitAt, steps);

        // ── 6. 护士执行医嘱 → 计费 ──
        int execCount = 0;
        if (ordersReady) {
            execCount = execOrders(nurse, admissionId, now, steps);
        }

        // ── 7. 账单核对 ──
        Map<String, Object> bill = billOf(cashier, admissionId, admitAt.toLocalDate(), now.toLocalDate(), steps);

        // ── 8. 结算 → 出院 → 床位释放 ──
        boolean discharged = settleAndDischarge(cashier, registrar, doctor, persona, admissionId,
                wardId, bedId, diag.name(), now, steps);

        out.put("success", discharged);
        out.put("assessmentCount", assessCount);
        out.put("nursingRecordCount", recordCount);
        out.put("execCount", execCount);
        out.put("bill", bill);
        out.put("discharged", discharged);
        out.put("bedReleased", discharged && isBedFree(doctor, wardId, bedId));

        // 一段小小的自检：账、文书、评估三者都要有数，缺哪块直接说
        List<String> gaps = new ArrayList<>();
        if (!ordersReady) {
            gaps.add("医嘱链路未跑通（证书/签名）");
        }
        if (execCount <= 0 && ordersReady) {
            gaps.add("医嘱执行 0 条（待执行队列为空或执行被拒）");
        }
        if (assessCount < 4) {
            gaps.add("护理评估少于 4 张（入院五类量表未评齐）");
        }
        if (recordCount < 6) {
            gaps.add("护理文书少于 6 条（三测 5 个时点 + 护理记录 3 条）");
        }
        if (bill == null || ((BigDecimal) bill.getOrDefault("totalAmount", BigDecimal.ZERO)).signum() <= 0) {
            gaps.add("账单金额为 0（执行未计费或计费入参不全）");
        }
        out.put("gaps", gaps);
        return out;
    }

    // ── 真实住院链路：LOS 驱动 + HIS 判定 ────────────────────

    /**
     * 真实住院链路：按病种住院天数造满整段住院数据，出院不由仿真写结论。
     *
     * <p>和 {@link #run()} 的区别：
     * <ul>
     *   <li>住院天数按病种区间抽样（肺炎 6~10 天、心衰 8~14 天、髋部骨折 8~16 天），
     *       不再固定「次日出院」；入院时点从出院时点倒推，所有记录都落在过去。</li>
     *   <li>三测按每天 08/14/20 三个时点造满全程：前 3 天是发热期，之后体温正常，
     *       「连续 3 天体温正常」这类标准才有数据可判。</li>
     *   <li>出院走 HIS 的评估链：取 draft（HIS 逐条判定）→ 医生确认人工项并签名 →
     *       结算 → 出院。draft 不达标就不签、不出院，直接报出卡在哪几条。</li>
     * </ul>
     *
     * <p>仿真只造数据、造时点、按角色调接口；「能不能出」由 HIS 判，「批不批」由上级医师签。
     *
     * @param losDays       指定住院天数，&lt;=0 时按病种区间抽样
     * @param icdCodeInput  入院诊断 ICD 编码，留空时按收治科室取
     * @param diagnosisName 入院诊断名称，留空时按收治科室取
     */
    public Map<String, Object> runRealistic(int losDays, String icdCodeInput, String diagnosisNameInput) {
        List<Map<String, Object>> steps = new ArrayList<>();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scenario", "inpatient-realistic");
        out.put("steps", steps);

        RoleSession doctor = pool.one("doctor");
        if (doctor == null) {
            doctor = pool.one("respdoc");
        }
        RoleSession nurse = pool.one("nurse");
        RoleSession cashier = pool.one("cashier");
        RoleSession itadmin = pool.one("itadmin");
        if (doctor == null || nurse == null) {
            out.put("success", false);
            out.put("failedReason", "缺住院医生或护士岗位账号（respdoc / nurse）");
            return out;
        }

        // 诊断留到选完病区再定：住院主要诊断必须与收治科室对得上

        // ── 0. 电子签名证书：医嘱链路要软签，没有证书这一段会 SKIP ──
        Map<String, Object> cert = new LinkedHashMap<>();
        cert.put("step", "准备电子签名证书");
        cert.put("doctor", doctor.realName());
        cert.put("nurse", nurse.realName());
        boolean doctorCert = false;
        boolean nurseCert = false;
        if (certSeeder != null && itadmin != null) {
            try {
                doctorCert = certSeeder.ensureIssued(itadmin, doctor.employeeId(), doctor.realName(),
                        doctor.deptId(), "");
                nurseCert = certSeeder.ensureIssued(itadmin, nurse.employeeId(), nurse.realName(),
                        nurse.deptId(), "");
            } catch (Exception e) {
                cert.put("error", e.getMessage());
            }
        }
        cert.put("doctorCert", doctorCert);
        cert.put("nurseCert", nurseCert);
        cert.put("status", doctorCert && nurseCert ? "OK" : "WARN");
        steps.add(cert);

        // ── 1. 选床（优先护士本科室病区，护理文书的数据范围跟着科室走） ──
        JsonNode ward = wardWithFreeBed(doctor, nurse.deptId());
        if (ward == null) {
            out.put("success", false);
            out.put("failedReason", "没有空闲床位的病区");
            return out;
        }
        JsonNode bed = freeBedIn(doctor, ward.path("wardId").asLong());
        if (bed == null) {
            out.put("success", false);
            out.put("failedReason", "病区 " + ward.path("wardName").asText("") + " 取不到空闲床位");
            return out;
        }
        long wardId = ward.path("wardId").asLong();
        long deptId = ward.path("deptId").asLong();
        String wardName = ward.path("wardName").asText("");
        long bedId = bed.path("bedId").asLong();
        String bedNo = bed.path("bedNo").asText("");
        out.put("wardName", wardName);
        out.put("bedNo", bedNo);

        // 本科室没床、床位退到别的科室时，护士/医生一并切到该科室：
        // 医嘱校对、护理文书都按「本科室」数据范围过滤，拿原科室的 token 查不到该住院的单据。
        RoleSession deptNurse = pool.wardNurseFor(deptId);
        RoleSession deptDoctor = pool.doctorByDept(deptId);
        if (deptNurse != null || deptDoctor != null) {
            if (deptNurse != null) {
                nurse = deptNurse;
            }
            if (deptDoctor != null) {
                doctor = deptDoctor;
            }
            if (certSeeder != null && itadmin != null) {
                try {
                    doctorCert = certSeeder.ensureIssued(itadmin, doctor.employeeId(), doctor.realName(),
                            doctor.deptId(), "");
                    nurseCert = certSeeder.ensureIssued(itadmin, nurse.employeeId(), nurse.realName(),
                            nurse.deptId(), "");
                    cert.put("doctor", doctor.realName());
                    cert.put("nurse", nurse.realName());
                    cert.put("doctorCert", doctorCert);
                    cert.put("nurseCert", nurseCert);
                    cert.put("status", doctorCert && nurseCert ? "OK" : "WARN");
                } catch (Exception e) {
                    cert.put("error", e.getMessage());
                }
            }
        }

        // ── 2. 建档（人跟着病区走）→ 定诊断（科室 + 年龄/性别）→ 住院天数 → 时间轴 ──
        PersonaCard persona = createPatient(cashier, steps, ward.path("deptName").asText(""));
        if (persona == null) {
            out.put("success", false);
            out.put("failedReason", "建档失败，见步骤明细");
            return out;
        }
        WardDiagnosis.Case wardDiag = WardDiagnosis.pick(ward.path("deptName").asText(""), wardName,
                persona.ageDays, persona.gender);
        String icdCode = icdCodeInput == null || icdCodeInput.isBlank() ? wardDiag.icd() : icdCodeInput.trim();
        String diagnosisName = diagnosisNameInput == null || diagnosisNameInput.isBlank()
                ? wardDiag.name() : diagnosisNameInput.trim();
        int stayDays = losDays > 0 ? Math.min(losDays, 40) : sampleLos(icdCode);

        LocalDateTime now = LocalDateTime.now().withNano(0);
        // 出院时点固定在「5 分钟前」，入院时点由它倒推 stayDays 天，时间轴全程落在过去
        LocalDateTime dischargeAt = now.minusMinutes(5);
        LocalDateTime admitAt = dischargeAt.minusDays(stayDays).withHour(9).withMinute(10).withSecond(0);

        out.put("losDays", stayDays);
        out.put("icdCode", icdCode);
        out.put("admissionDiagnosis", diagnosisName);
        out.put("admitTime", admitAt.format(TS));
        out.put("plannedDischargeTime", dischargeAt.format(TS));

        // ── 3. 入院（诊断码一并落库，评估才匹配得到标准项） ──
        long admissionId = admit(nurse, doctor, persona, wardId, bedId, deptId, admitAt,
                diagnosisName, icdCode, steps);
        if (admissionId <= 0) {
            out.put("success", false);
            out.put("failedReason", "入院办理失败，见步骤明细");
            return out;
        }
        out.put("patientId", persona.patientId);
        out.put("patientNo", persona.patientNo);
        out.put("admissionId", admissionId);

        // ── 3. 医嘱：全程护理组 + 静脉抗感染组（静脉组单独成组，出院前整组停） ──
        boolean ordersReady = false;
        if (doctorCert && nurseCert) {
            saveStayOrders(doctor, admissionId, admitAt, stayDays, steps);
            ordersReady = verifyOrders(nurse, admissionId, steps);
        } else {
            Map<String, Object> skip = new LinkedHashMap<>();
            skip.put("step", "医生命令链");
            skip.put("status", "SKIP");
            skip.put("detail", "医生或护士没有有效签名证书，医嘱开立/校对会被签名域拒绝");
            steps.add(skip);
        }

        // ── 4. 护理评估（入院五类量表 + Braden 次晨复评） ──
        int assessCount = saveAssessments(nurse, admissionId, admitAt, steps);

        // ── 5. 三测 + 护理记录：按住院天数造满全程 ──
        int recordCount = saveStayRecords(nurse, admissionId, admitAt, dischargeAt, stayDays, steps);

        // ── 6. 执行当天待执行医嘱（历史执行计划由日启动批补，单次跑只落当天） ──
        int execCount = ordersReady ? execOrders(nurse, admissionId, now, steps) : 0;

        // ── 6.5 床日费用补记：床位费/护理费/住院诊查费 + 每日治疗药品，按住院天数逐日补 ──
        int bedDayRows = bookBedDayFees(cashier, admissionId, persona.patientId, persona.patientNo,
                persona.name, deptId, ward.path("deptName").asText(""), doctor.employeeId(),
                doctor.realName(), admitAt, stayDays, steps);

        // ── 7. 账单核对 ──
        Map<String, Object> bill = billOf(cashier, admissionId, admitAt.toLocalDate(),
                now.toLocalDate(), steps);

        // ── 8. 停静脉抗感染（感染控制、改口服；护士执行后再停，先停会让当天计划落空） ──
        if (ordersReady) {
            stopAllIvOrders(nurse, doctor, admissionId, steps);
        }

        // ── 9. 出院评估 → 签名 → 结算 → 出院 ──
        Map<String, Object> assessment = assessmentAndDischarge(doctor, nurse, cashier, persona,
                admissionId, wardId, bedId, diagnosisName, stayDays, dischargeAt, steps);

        boolean discharged = Boolean.TRUE.equals(assessment.get("discharged"));
        out.put("success", discharged);
        out.put("discharged", discharged);
        out.put("stayedInHospital", !discharged);
        out.put("assessment", assessment);
        out.put("assessmentCount", assessCount);
        out.put("nursingRecordCount", recordCount);
        out.put("execCount", execCount);
        out.put("bill", bill);
        out.put("bedReleased", discharged && isBedFree(nurse, wardId, bedId));
        out.put("billingNote", "单次跑只执行当天计划，历史日账单要等日启动批（DailyBatch）补记");

        List<String> gaps = new ArrayList<>();
        if (!ordersReady) {
            gaps.add("医嘱链路未跑通（证书/签名）");
        }
        if (!discharged) {
            gaps.add(String.valueOf(assessment.getOrDefault("blocker", "出院链路未走通")));
        }
        out.put("gaps", gaps);
        return out;
    }

    /**
     * 床日费用补记：把住院这几天按「一天一结」补全——床位费、护理费、住院诊查费、静脉输液、
     * 每日药品、检验、影像、耗材。
     *
     * <p>为什么走补记账而不是追加医嘱：护士待执行队列只给「当天」的计划，医嘱执行拿不到补历史日的能力；
     * HIS 对漏计/迟计费用的正规入口就是 feeRecord/book（按 sourceType+sourceId+itemCode 幂等），
     * 住院结算前财务本来也会照日清单核一遍缺项。sourceId 取「入院ID×100+第几天」，
     * 同一天重复跑不会重复记账。
     */
    private int bookBedDayFees(RoleSession cashier, long admissionId, long patientId, String patientNo,
                               String patientName, long deptId, String deptName, long doctorId,
                               String doctorName, LocalDateTime admitAt, int stayDays,
                               List<Map<String, Object>> steps) {
        int ok = 0;
        RoleSession operator = cashier != null ? cashier : pool.one("admin");
        for (int day = 0; day < stayDays; day++) {
            ok += WardDayCharge.chargeDay(http, operator, admissionId, patientId, patientNo, patientName,
                    deptId, deptName, doctorId, doctorName, day,
                    "住院第 " + (day + 1) + "/" + stayDays + " 天床日费用（仿真逐日计费）");
        }
        int failed = stayDays * 12 - ok;
        Map<String, Object> st = new LinkedHashMap<>();
        st.put("step", "床日费用补记（床位/护理/诊查 + 每日治疗药品）");
        st.put("api", "POST /charge/feeRecord/book");
        st.put("status", ok > 0 ? (failed == 0 ? "OK" : "PARTIAL") : "FAIL");
        st.put("bedDays", stayDays);
        st.put("booked", ok);
        st.put("failed", failed);
        steps.add(st);
        return ok;
    }

    /** 病种住院天数区间：肺炎 6~10 天，心衰 8~14 天，髋部骨折 8~16 天，其余 7~12 天。 */
    private int sampleLos(String icdCode) {
        Random rnd = SimRand.r();
        if (icdCode != null && icdCode.startsWith("J18")) {
            return 6 + rnd.nextInt(5);
        }
        if (icdCode != null && icdCode.startsWith("I50")) {
            return 8 + rnd.nextInt(7);
        }
        if (icdCode != null && icdCode.startsWith("S72")) {
            return 8 + rnd.nextInt(9);
        }
        return 7 + rnd.nextInt(6);
    }

    /**
     * 住院全程医嘱：
     * <ul>
     *   <li>全程组：一级护理、低盐低脂饮食、鼻导管吸氧 + 第 4 天起口服抗感染</li>
     *   <li>静脉组：注射用头孢曲松（静滴），出院前整组停——「无静脉用药」才判得出来</li>
     * </ul>
     * 返回静脉组首条医嘱 id，供停嘱使用。
     */
    private void saveStayOrders(RoleSession doctor, long admissionId, LocalDateTime admitAt, int stayDays,
                                List<Map<String, Object>> steps) {
        ObjectNode standing = http.mapper().createObjectNode();
        standing.put("admissionId", admissionId);
        standing.put("orderType", 1);
        standing.put("source", 1);
        standing.put("startTime", admitAt.plusMinutes(30).format(TS));
        standing.put("pin", signPin);
        standing.put("remark", "住院全程医嘱：护理级别、饮食、吸氧");
        ArrayNode si = standing.putArray("items");
        si.add(item(5, "NUR-L1", "一级护理", "日", 1, "40.00", "qd", "其他"));
        si.add(item(10, "DIET-LS", "低盐低脂饮食", "日", 1, "12.00", "qd", "口服"));
        si.add(item(4, "O2-NAS", "鼻导管吸氧 2L/min", "次", 1, "25.00", "qd", "吸入"));
        CallResult s = http.post("/patient/inpatient/order/save", doctor.token(), standing.toString());
        Map<String, Object> sst = step("医生开长期医嘱（护理/饮食/吸氧）",
                "POST /patient/inpatient/order/save", s);
        steps.add(sst);

        // 口服序贯单独成组：从住院第 4 天开始（此时仍在过去，属于补录，不是未来医嘱）
        ObjectNode oral = http.mapper().createObjectNode();
        oral.put("admissionId", admissionId);
        oral.put("orderType", 1);
        oral.put("source", 1);
        oral.put("startTime", oralStart(admitAt).format(TS));
        oral.put("pin", signPin);
        oral.put("remark", "静脉转口服序贯（住院第 4 天起）");
        ObjectNode po = item(1, "DRUG-ABX-PO", "阿莫西林克拉维酸钾片", "盒", 1, "68.00", "bid", "口服");
        po.put("spec", "0.457g*12片");
        po.put("dosage", 1);
        po.put("dosageUnit", "片");
        oral.putArray("items").add(po);
        CallResult o = http.post("/patient/inpatient/order/save", doctor.token(), oral.toString());
        steps.add(step("医生开长期医嘱（口服抗感染，第 4 天起）",
                "POST /patient/inpatient/order/save", o));

        ObjectNode iv = http.mapper().createObjectNode();
        iv.put("admissionId", admissionId);
        iv.put("orderType", 1);
        iv.put("source", 1);
        iv.put("startTime", admitAt.plusMinutes(60).format(TS));
        iv.put("pin", signPin);
        iv.put("remark", "静脉抗感染（出院前停，改口服序贯）");
        ObjectNode drug = item(1, "DRUG-ABX-IV", "注射用头孢曲松钠", "支", 1, "56.00", "qd", "静滴");
        drug.put("spec", "2.0g");
        drug.put("dosage", 2);
        drug.put("dosageUnit", "g");
        iv.putArray("items").add(drug);
        CallResult t = http.post("/patient/inpatient/order/save", doctor.token(), iv.toString());
        steps.add(step("医生开长期医嘱（静脉抗感染）", "POST /patient/inpatient/order/save", t));

        // 临时检查只在入院当天做一次：血常规、胸部 CT、心电图
        ObjectNode temp = http.mapper().createObjectNode();
        temp.put("admissionId", admissionId);
        temp.put("orderType", 2);
        temp.put("source", 1);
        temp.put("startTime", admitAt.plusMinutes(40).format(TS));
        temp.put("pin", signPin);
        temp.put("remark", "入院当日检查");
        ArrayNode ti = temp.putArray("items");
        ti.add(item(3, "LAB-CBC", "血常规", "次", 1, "25.00", "once", "其他"));
        ti.add(item(2, "IMG-CT-CHEST", "胸部 CT 平扫", "次", 1, "350.00", "once", "其他"));
        ti.add(item(2, "ECG-12", "十二导联心电图", "次", 1, "30.00", "once", "其他"));
        saveTempOrders(temp, doctor, steps);
    }

    private void saveTempOrders(ObjectNode temp, RoleSession doctor, List<Map<String, Object>> steps) {
        CallResult r = http.post("/patient/inpatient/order/save", doctor.token(), temp.toString());
        steps.add(step("医生开临时医嘱（化验/检查）", "POST /patient/inpatient/order/save", r));
    }

    /**
     * 停静脉抗感染：HIS 的「静脉转口服」判的是「执行中的长期药品医嘱里还有没有 route 含静」，
     * 所以不能只停知道的某一条——按住院维度把仍在执行的静脉药品医嘱按组全停掉。
     *
     * <p>列表要用护士会话查：医嘱列表按科室数据范围收敛，病区科室与门诊医生科室不是同一个编码，
     * 医生查会得到空页（实测 orderRows=0）；停止动作仍由医生发起，因为 ipd:order:edit 只授医生。
     */
    private int stopAllIvOrders(RoleSession nurse, RoleSession doctor, long admissionId,
                                List<Map<String, Object>> steps) {
        CallResult page = http.get("/patient/inpatient/order/listPage?admissionId=" + admissionId
                + "&pageNum=1&pageSize=200", nurse.token());
        Map<String, Object> st = new LinkedHashMap<>();
        st.put("step", "停静脉抗感染医嘱（整组停）");
        st.put("api", "GET /patient/inpatient/order/listPage → POST /patient/inpatient/order/stop");
        if (page.bizCode() != 200) {
            st.put("status", "FAIL");
            st.put("code", page.bizCode());
            st.put("message", page.message());
            steps.add(st);
            return 0;
        }
        Map<String, Long> groups = new LinkedHashMap<>();
        int rows = 0;
        for (JsonNode n : page.data().path("records")) {
            rows++;
            int type = n.path("orderType").asInt(0);
            int cls = n.path("orderClass").asInt(0);
            int status = n.path("orderStatus").asInt(0);
            String route = n.path("route").asText("");
            if (type == 1 && cls == 1 && route.contains("静") && (status == 2 || status == 3)) {
                groups.putIfAbsent(n.path("orderGroup").asText("G-" + n.path("id").asText()),
                        parseLong(n.path("id").asText("0")));
            }
        }
        st.put("orderRows", rows);
        st.put("ivGroups", groups.size());
        if (groups.isEmpty()) {
            st.put("status", "SKIP");
            st.put("detail", "列表里没有「执行中的静脉药品长期医嘱」，无需停嘱");
            steps.add(st);
            return 0;
        }
        int stopped = 0;
        List<Map<String, Object>> detail = new ArrayList<>();
        for (Long id : groups.values()) {
            ObjectNode body = http.mapper().createObjectNode();
            body.put("orderId", id);
            body.put("stopReason", "感染控制，静脉转口服序贯治疗");
            CallResult r = http.post("/patient/inpatient/order/stop", doctor.token(), body.toString());
            if (r.bizCode() == 200) {
                stopped++;
            }
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("orderId", id);
            one.put("status", r.bizCode() == 200 ? "OK" : "FAIL");
            one.put("code", r.bizCode());
            if (r.bizCode() != 200) {
                one.put("message", r.message());
            }
            detail.add(one);
        }
        st.put("status", stopped == groups.size() ? "OK" : "FAIL");
        st.put("stopped", stopped);
        st.put("detail", detail);
        steps.add(st);
        return stopped;
    }

    /** 三测按天造：入院即时 1 条，之后每天 08/14/20 各 1 条，体温前 3 天发热、之后正常。 */
    private int saveStayRecords(RoleSession nurse, long admissionId, LocalDateTime admitAt,
                                LocalDateTime dischargeAt, int stayDays,
                                List<Map<String, Object>> steps) {
        int ok = 0;
        ok += temp(nurse, admissionId, admitAt.plusMinutes(30), shiftOf(admitAt.plusMinutes(30)),
                38.2, 96, 20, 124, 78, 96, steps);
        for (int d = 1; d <= stayDays; d++) {
            LocalDate day = admitAt.toLocalDate().plusDays(d);
            for (int slot = 0; slot < 3; slot++) {
                LocalDateTime at = day.atTime(8, 0).plusHours(slot * 6L);
                if (!at.isBefore(dischargeAt)) {
                    continue;
                }
                double t = stayTemperature(d, slot);
                int sbp = t > 37.3 ? 124 : 118;
                ok += temp(nurse, admissionId, at, shiftOf(at), t, 84 + slot * 2, 18, sbp, 76,
                        t > 37.3 ? 96 : 98, steps);
            }
            LocalDateTime noteAt = day.atTime(20, 0);
            if (!noteAt.isBefore(dischargeAt)) {
                noteAt = dischargeAt.minusHours(2);
            }
            ok += note(nurse, admissionId, noteAt, shiftOf(noteAt), stayNote(d, stayDays, stayTemperature(d, 2)),
                    steps);
        }
        return ok;
    }

    /** 口服序贯起始时点：住院第 4 天；住院天数不足时退到「半小时前」，不造未来医嘱。 */
    private LocalDateTime oralStart(LocalDateTime admitAt) {
        LocalDateTime at = admitAt.plusDays(3);
        LocalDateTime latest = LocalDateTime.now().withNano(0).minusMinutes(30);
        return at.isAfter(latest) ? latest : at;
    }

    private LocalDateTime notFuture(LocalDateTime at) {
        LocalDateTime latest = LocalDateTime.now().withNano(0).minusMinutes(30);
        return at.isAfter(latest) ? latest : at;
    }

    private double stayTemperature(int day, int slot) {
        if (day <= 3) {
            return slot == 0 ? 38.2 : slot == 1 ? 37.9 : 37.6;
        }
        return slot == 0 ? 37.1 : slot == 1 ? 36.8 : 37.0;
    }

    private String stayNote(int day, int stayDays, double eveningTemp) {
        if (day <= 3) {
            return "住院第 " + day + "/" + stayDays + " 天：抗感染治疗中，午后体温回升至 " + eveningTemp
                    + "℃，无畏寒寒战，咳嗽较入院减轻；继续静脉抗感染，嘱多饮水。";
        }
        if (day == 4) {
            return "住院第 " + day + "/" + stayDays + " 天：体温连续正常，咳嗽明显减轻，停静脉抗感染改口服序贯；"
                    + "复查血常规白细胞回落，继续观察。";
        }
        return "住院第 " + day + "/" + stayDays + " 天：体温正常，无发热咳嗽加重，饮食睡眠可，"
                + "拟近日复查胸片后评估出院。";
    }

    /**
     * 出院评估与出院：HIS 出标准项和预判结论，医生只做两件事——确认系统取不到的人工项、签名。
     * 必需项有未达标或预判非「符合」时，仿真不签名、不办出院，把卡点原样返回。
     */
    private Map<String, Object> assessmentAndDischarge(RoleSession doctor, RoleSession registrar,
                                                       RoleSession cashier, PersonaCard persona, long admissionId,
                                                       long wardId, long bedId, String diagnosisName, int stayDays,
                                                       LocalDateTime dischargeAt,
                                                       List<Map<String, Object>> steps) {
        Map<String, Object> res = new LinkedHashMap<>();

        CallResult draft = http.post("/patient/inpatient/discharge/assessment/draft?admissionId=" + admissionId,
                doctor.token(), "{}");
        Map<String, Object> dst = step("出院评估草稿（HIS 逐条判定标准项）",
                "POST /patient/inpatient/discharge/assessment/draft", draft);
        steps.add(dst);
        if (draft.bizCode() != 200) {
            res.put("discharged", false);
            res.put("blocker", "评估草稿取不到：" + draft.message());
            return res;
        }

        JsonNode data = draft.data();
        String diseaseCode = data.path("diseaseCode").asText("");
        int suggested = data.path("suggestedConclusion").asInt(-1);
        res.put("diseaseCode", diseaseCode);
        res.put("suggestedConclusion", suggested);
        dst.put("diseaseCode", diseaseCode);
        dst.put("suggestedConclusion", suggested);

        ArrayNode confirmed = http.mapper().createArrayNode();
        List<String> unmet = new ArrayList<>();
        for (JsonNode it : data.path("items")) {
            ObjectNode copy = it.deepCopy();
            if (!copy.has("met") || copy.path("met").isNull()) {
                copy.put("met", true);
                copy.put("evidence", copy.path("evidence").asText("") + "；医生临床确认");
            }
            if (copy.path("isRequired").asInt(0) == 1 && !copy.path("met").asBoolean(false)) {
                unmet.add(copy.path("name").asText(""));
            }
            confirmed.add(copy);
        }
        res.put("unmetRequired", unmet);

        if (!unmet.isEmpty()) {
            res.put("discharged", false);
            res.put("blocker", "出院标准未达标，HIS 不放行：" + String.join("、", unmet));
            return res;
        }
        // 预判结论只是「系统看到的结果」：人工项取不到数时它会给出「需确认」，
        // 医生把这些项确认掉之后，结论按必需项是否全达标来定，不能直接沿用预判。

        ObjectNode save = http.mapper().createObjectNode();
        save.put("admissionId", admissionId);
        save.put("conclusion", 1);
        save.put("conclusionNote", "住院 " + stayDays + " 天，症状缓解、体温正常，符合出院标准");
        save.put("itemsJson", confirmed.toString());
        // 证书链尚未接入评估单，此处落的是可追溯的仿真签名串，后续换成真实软签
        save.put("signature", "SIM-" + doctor.realName() + "-" + dischargeAt.format(TS));
        CallResult sign = http.post("/patient/inpatient/discharge/assessment/save", doctor.token(), save.toString());
        steps.add(step("经治医师签名（结论：符合出院标准）",
                "POST /patient/inpatient/discharge/assessment/save", sign));
        if (sign.bizCode() != 200) {
            res.put("discharged", false);
            res.put("blocker", "评估单签署失败：" + sign.message());
            return res;
        }
        res.put("assessmentId", sign.data().asText(""));

        ObjectNode settle = http.mapper().createObjectNode();
        settle.put("admissionId", admissionId);
        settle.put("settleMode", persona.insured ? 2 : 1);
        settle.put("remark", "仿真：出院前一次性结清");
        CallResult s = http.post("/charge/inpatient/account/settlement/settle", cashier.token(), settle.toString());
        steps.add(step("住院结算（出院前结清）",
                "POST /charge/inpatient/account/settlement/settle", s));
        if (s.bizCode() != 200) {
            res.put("discharged", false);
            res.put("blocker", "结算失败：" + s.message());
            return res;
        }

        long billId = s.bizCode() == 200 ? s.data().path("id").asLong(0) : 0;
        if (billId > 0) {
            boolean insuredSettled = false;
            if (persona.insured) {
                insuredSettled = insuranceSplit(pool.one("insurance"), billId, steps);
            }
            // 医保分账后剩个人自付差额；自费患者则是整单。一律走收费台扫码（chaipay），失败才回退现金
            collectRemainder(cashier, billId, persona.insured ? "收个人自付差额" : "出院结算收款", steps);
            if (insuredSettled) {
                insuranceDeclare(pool.one("insurance"), persona.patientId, billId, steps);
            }
        }

        ObjectNode dis = http.mapper().createObjectNode();
        dis.put("admissionId", admissionId);
        dis.put("dischargeTime", dischargeAt.format(TS));
        dis.put("dischargeDoctorId", doctor.employeeId());
        dis.put("dischargeWay", 1);
        dis.put("deathFlag", 0);
        dis.put("dischargeDiagnosis", diagnosisName + "（好转）");
        dis.put("dischargeSummary", "住院 " + stayDays + " 天，予专科治疗及对症支持，症状好转，复查指标改善，"
                + "符合出院标准，嘱门诊随访。");
        // 出院只放行医师岗（DISCHARGE_EXPR：10013/10019/10037），护士会话会被「没有权限访问」挡下
        CallResult d = http.post("/patient/inpatient/discharge", doctor.token(), dis.toString());
        Map<String, Object> dstep = step("办理出院（走 HIS 门闩校验）", "POST /patient/inpatient/discharge", d);
        dstep.put("bedReleased", d.bizCode() == 200 && isBedFree(registrar, wardId, bedId));
        steps.add(dstep);

        res.put("discharged", d.bizCode() == 200);
        if (d.bizCode() != 200) {
            res.put("blocker", "出院被拒：" + d.message());
        }
        return res;
    }

    // ── 病历动作 ───────────────────────────────────────────

    private PersonaCard createPatient(RoleSession cashier, List<Map<String, Object>> steps, String deptName) {
        // 人跟着病区走：新生儿科按天造，老年病科 60 岁起步，产科/妇科只造女性
        var persona = PersonaFactory.forDept(deptName);
        AllergyFactory.Profile allergy = AllergyFactory.of(persona);
        // 先在医保局端按概率随机参保：抽中才开户并回写费别/医保号，未抽中按自费建档。
        int age = DeptProfile.ageOf(persona.birthDate());
        int ageDays = (int) java.time.temporal.ChronoUnit.DAYS
                .between(persona.birthDate(), LocalDate.now());
        String insType = insurance == null ? null
                : insurance.ensureInsured(persona.idCard(), persona.name(), persona.gender(), age);
        ObjectNode p = http.mapper().createObjectNode();
        p.put("patientName", persona.name());
        p.put("gender", persona.gender());
        p.put("birthDate", persona.birthDate().toString());
        p.put("idCard", persona.idCard());
        p.put("phone", persona.phone());
        p.put("address", persona.address());
        p.put("nation", persona.nation());
        p.put("maritalStatus", persona.maritalStatus());
        p.put("bloodType", persona.bloodType());
        p.put("occupation", persona.occupation());
        p.put("cardType", 1);
        p.put("remark", PersonaFactory.SIM_PATIENT_REMARK);
        if (insType != null) {
            p.put("medicalInsuranceType", insType);
            p.put("medicalInsuranceNo", persona.idCard());
        }
        CallResult created = http.post("/patient/patientUpsert", cashier.token(), p.toString());
        Map<String, Object> st = step("建档（门诊患者档案）", "POST /patient/patientUpsert", created);
        st.put("insuranceType", insType == null ? "自费" : insType);
        steps.add(st);
        if (created.bizCode() != 200) {
            return null;
        }
        AllergyWriter.write(http, pool.one("nurse"), created.data().path("id").asLong(), allergy);
        PersonaCard card = new PersonaCard();
        card.name = persona.name();
        card.patientId = created.data().path("id").asLong();
        card.patientNo = created.data().path("patientNo").asText("");
        card.insuranceType = insType;
        card.insured = insType != null;
        card.ageDays = ageDays;
        card.gender = persona.gender();
        return card;
    }

    private long admit(RoleSession registrar, RoleSession doctor, PersonaCard persona,
                       long wardId, long bedId, long deptId,
                       LocalDateTime admitAt, String diagnosisName, String icdCode,
                       List<Map<String, Object>> steps) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("patientId", persona.patientId);
        body.put("wardId", wardId);
        body.put("bedId", bedId);
        body.put("deptId", deptId);
        body.put("admitDoctorId", doctor.employeeId());
        body.put("admitTime", admitAt.format(TS));
        body.put("admitWay", 1);
        body.put("admitDiagnosisName", diagnosisName);
        body.put("admitDiagnosisCode", icdCode);
        body.put("diagnosis", diagnosisName);
        CallResult r = http.post("/patient/inpatient/admit", registrar.token(), body.toString());
        steps.add(step("办理入院（门诊入院，占床）", "POST /patient/inpatient/admit", r));
        if (r.bizCode() != 200) {
            return 0;
        }
        return parseLong(r.data().asText("0"));
    }

    /**
     * 医生开两组医嘱：长期（护理级别/饮食/吸氧）+ 临时（血常规/胸部 CT/心电图/静脉输液）。
     * 长期医嘱按频次每天一条执行计划，临时医嘱执行一次即完结——两种计费路径都覆盖到。
     */
    private boolean saveOrders(RoleSession doctor, long admissionId, LocalDateTime admitAt,
                               List<Map<String, Object>> steps) {
        ObjectNode standing = http.mapper().createObjectNode();
        standing.put("admissionId", admissionId);
        standing.put("orderType", 1);
        standing.put("source", 1);
        standing.put("startTime", admitAt.plusMinutes(30).format(TS));
        standing.put("pin", signPin);
        standing.put("remark", "入院长期医嘱：护理级别、饮食、吸氧");
        ArrayNode si = standing.putArray("items");
        si.add(item(5, "NUR-L1", "一级护理", "日", 1, "40.00", "qd", "其他"));
        si.add(item(10, "DIET-LS", "低盐低脂饮食", "日", 1, "12.00", "qd", "口服"));
        si.add(item(4, "O2-NAS", "鼻导管吸氧 2L/min", "次", 1, "25.00", "qd", "吸入"));

        ObjectNode temp = http.mapper().createObjectNode();
        temp.put("admissionId", admissionId);
        temp.put("orderType", 2);
        temp.put("source", 1);
        temp.put("startTime", admitAt.plusMinutes(40).format(TS));
        temp.put("pin", signPin);
        temp.put("remark", "入院当日检查与治疗");
        ArrayNode ti = temp.putArray("items");
        ti.add(item(3, "LAB-CBC", "血常规", "次", 1, "25.00", "once", "其他"));
        ti.add(item(2, "IMG-CT-CHEST", "胸部 CT 平扫", "次", 1, "350.00", "once", "其他"));
        ti.add(item(2, "ECG-12", "十二导联心电图", "次", 1, "30.00", "once", "其他"));
        ObjectNode drug = item(1, "DRUG-NS500", "0.9% 氯化钠注射液", "瓶", 1, "45.00", "bid", "静滴");
        drug.put("spec", "500ml");
        drug.put("dosage", 500);
        drug.put("dosageUnit", "ml");
        ti.add(drug);

        CallResult s = http.post("/patient/inpatient/order/save", doctor.token(), standing.toString());
        Map<String, Object> sst = step("医生开长期医嘱（护理/饮食/吸氧）",
                "POST /patient/inpatient/order/save", s);
        sst.put("group", s.data() == null ? "" : s.data().asText(""));
        steps.add(sst);

        CallResult t = http.post("/patient/inpatient/order/save", doctor.token(), temp.toString());
        Map<String, Object> tst = step("医生开临时医嘱（化验/检查/输液）",
                "POST /patient/inpatient/order/save", t);
        tst.put("group", t.data() == null ? "" : t.data().asText(""));
        steps.add(tst);

        return s.bizCode() == 200 && t.bizCode() == 200;
    }

    /** 护士校对：未校对不能执行，这一步也是护士核对医生医嘱真实性的唯一时点。 */
    private boolean verifyOrders(RoleSession nurse, long admissionId, List<Map<String, Object>> steps) {
        List<Long> ids = pendingVerifyOrderIds(nurse, admissionId);
        Map<String, Object> st = new LinkedHashMap<>();
        st.put("step", "护士批量校对医嘱");
        st.put("api", "POST /patient/inpatient/order/verify");
        st.put("orderIds", ids.size());
        if (ids.isEmpty()) {
            st.put("status", "SKIP");
            st.put("detail", "待校对医嘱为 0 条（开立可能已被拒，见上两步）");
            steps.add(st);
            return false;
        }
        ObjectNode body = http.mapper().createObjectNode();
        ArrayNode arr = body.putArray("orderIds");
        ids.forEach(arr::add);
        body.put("pin", signPin);
        CallResult r = http.post("/patient/inpatient/order/verify", nurse.token(), body.toString());
        fill(st, r);
        st.put("status", r.bizCode() == 200 ? "OK" : "FAIL");
        steps.add(st);
        return r.bizCode() == 200;
    }

    /** 入院护理评估：Braden 压疮、Morse 跌倒、NRS 疼痛、Caprini 血栓、管路滑脱。 */
    private int saveAssessments(RoleSession nurse, long admissionId, LocalDateTime admitAt,
                                List<Map<String, Object>> steps) {
        int ok = 0;
        // 一张入院评估单填完一次性提交：五类量表同一动作时刻（入院 +30 分），只有秒级先后
        LocalDateTime formAt = admitAt.plusMinutes(30);
        ok += assess(nurse, admissionId, 1, "Braden 压疮风险评估",
                formAt.minusSeconds(40), bradenItems(2, 2, 1, 2, 2, 2), steps);
        ok += assess(nurse, admissionId, 2, "Morse 跌倒风险评估",
                formAt.minusSeconds(30), morseItems(25, 0, 15, 10, 0, 0), steps);
        ok += assess(nurse, admissionId, 3, "NRS 疼痛评估",
                formAt.minusSeconds(20), nrsItems(2), steps);
        ok += assess(nurse, admissionId, 4, "Caprini 静脉血栓风险评估",
                formAt.minusSeconds(10), capriniItems(1, 1, 1, 1, 1), steps);
        ok += assess(nurse, admissionId, 5, "管路滑脱风险评估",
                formAt, tubeItems(2), steps);
        // Braden 高危每日复评：次晨班次交接时再评一次，风险等级要能看到变化
        ok += assess(nurse, admissionId, 1, "Braden 复评（次日晨）",
                notFuture(admitAt.plusHours(24).plusMinutes(30)), bradenItems(2, 3, 2, 2, 2, 2), steps);
        return ok;
    }

    private int assess(RoleSession nurse, long admissionId, int type, String label,
                       LocalDateTime at, ArrayNode items, List<Map<String, Object>> steps) {
        int total = 0;
        for (JsonNode n : items) {
            total += n.path("score").asInt(0);
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("admissionId", admissionId);
        body.put("assessType", type);
        body.put("totalScore", total);
        body.put("itemsJson", items.toString());
        body.put("assessTime", at.format(TS));
        body.put("remark", "仿真：入院护理评估");
        CallResult r = http.post("/patient/inpatient/nursing/assessment/save", nurse.token(), body.toString());
        Map<String, Object> st = step(label + "（" + total + " 分）",
                "POST /patient/inpatient/nursing/assessment/save", r);
        if (r.bizCode() == 200) {
            st.put("riskLevel", r.data().path("riskLevel").asInt(-1));
            st.put("riskLevelText", r.data().path("riskLevelText").asText(""));
        }
        steps.add(st);
        return r.bizCode() == 200 ? 1 : 0;
    }

    /** 三测单 5 个时点 + 护理记录单 3 条（白班/小夜/大夜各一条）。 */
    private int saveNursingRecords(RoleSession nurse, long admissionId, LocalDateTime admitAt,
                                   List<Map<String, Object>> steps) {
        int ok = 0;
        // 三测：入院即时、白班午后、小夜、大夜、次晨。班次按测量时刻落在哪个班算，不写死。
        LocalDateTime p1 = admitAt.plusMinutes(60);
        LocalDateTime p2 = admitAt.plusHours(6);
        LocalDateTime p3 = admitAt.plusHours(14);
        LocalDateTime p4 = admitAt.plusHours(22);
        LocalDateTime p5 = admitAt.plusHours(28);
        ok += temp(nurse, admissionId, p1, shiftOf(p1), 37.2, 88, 19, 122, 78, 97, steps);
        ok += temp(nurse, admissionId, p2, shiftOf(p2), 37.6, 92, 20, 118, 76, 97, steps);
        ok += temp(nurse, admissionId, p3, shiftOf(p3), 37.9, 90, 19, 120, 78, 96, steps);
        ok += temp(nurse, admissionId, p4, shiftOf(p4), 38.1, 96, 21, 124, 80, 96, steps);
        ok += temp(nurse, admissionId, p5, shiftOf(p5), 37.3, 84, 18, 116, 74, 98, steps);

        // 护理记录单：正文必填，写的是护士真实会记的东西（宣教、巡视、输液观察、交接班）
        LocalDateTime n1 = admitAt.plusHours(2);
        LocalDateTime n2 = admitAt.plusHours(15);
        LocalDateTime n3 = admitAt.plusHours(26);
        ok += note(nurse, admissionId, n1, shiftOf(n1),
                "入院介绍：病房环境、探视与陪护制度、呼叫器使用；跌倒/压疮防范宣教，患者及家属表示知晓。"
                        + "协助更换病员服，测身高体重，建立静脉通路（右手背，留置针 22G），输液通畅。", steps);
        ok += note(nurse, admissionId, n2, shiftOf(n2),
                "小夜班交接：患者体温 37.9℃，诉轻度乏力，无胸闷气促；输液已结束，穿刺点无红肿渗液。"
                        + "夜间巡视 q2h，协助翻身，骶尾部皮肤完整。", steps);
        ok += note(nurse, admissionId, n3, shiftOf(n3),
                "大夜班：夜间体温峰值 38.1℃，予温水擦浴后复测 37.5℃；饮水量约 800ml，尿量 900ml。"
                        + "晨间采血（血常规）已完成，标本已送检；床单元整洁，患者睡眠可。", steps);
        return ok;
    }

    private int temp(RoleSession nurse, long admissionId, LocalDateTime at, int shift,
                     double temp, int pulse, int resp, int sbp, int dbp, int spo2,
                     List<Map<String, Object>> steps) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("admissionId", admissionId);
        body.put("nursingType", 1);
        body.put("measureTime", at.format(ISO));
        body.put("shift", shift);
        body.put("temperature", BigDecimal.valueOf(temp));
        body.put("pulse", pulse);
        body.put("respiration", resp);
        body.put("systolicPressure", sbp);
        body.put("diastolicPressure", dbp);
        body.put("spo2", spo2);
        body.put("remark", "仿真：三测单");
        CallResult r = http.post("/patient/inpatient/nursing/save", nurse.token(), body.toString());
        steps.add(step("三测单 " + at.format(TS) + "（" + temp + "℃ " + sbp + "/" + dbp + "）",
                "POST /patient/inpatient/nursing/save", r));
        return r.bizCode() == 200 ? 1 : 0;
    }

    private int note(RoleSession nurse, long admissionId, LocalDateTime at, int shift,
                     String content, List<Map<String, Object>> steps) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("admissionId", admissionId);
        body.put("nursingType", 2);
        body.put("measureTime", at.format(ISO));
        body.put("shift", shift);
        body.put("nursingContent", content);
        body.put("remark", "仿真：护理记录单");
        CallResult r = http.post("/patient/inpatient/nursing/save", nurse.token(), body.toString());
        steps.add(step("护理记录单 " + at.format(TS) + "（" + shiftName(shift) + "）",
                "POST /patient/inpatient/nursing/save", r));
        return r.bizCode() == 200 ? 1 : 0;
    }

    /** 护士执行：先把当天待执行队列拉出来，再按「已执行」登记，计费随执行一起落账。 */
    private int execOrders(RoleSession nurse, long admissionId, LocalDateTime now,
                           List<Map<String, Object>> steps) {
        CallResult pending = http.get("/patient/inpatient/order/execPendingList?admissionId=" + admissionId
                + "&pageNum=1&pageSize=50", nurse.token());
        Map<String, Object> lst = step("读取护士待执行队列", "GET /patient/inpatient/order/execPendingList", pending);
        List<Long> execIds = new ArrayList<>();
        if (pending.bizCode() == 200) {
            for (JsonNode n : pending.data().path("records")) {
                long id = parseLong(n.path("id").asText("0"));
                if (id > 0) {
                    execIds.add(id);
                }
            }
        }
        lst.put("pendingCount", execIds.size());
        steps.add(lst);
        if (execIds.isEmpty()) {
            return 0;
        }

        ObjectNode body = http.mapper().createObjectNode();
        ArrayNode arr = body.putArray("execIds");
        execIds.forEach(arr::add);
        body.put("execStatus", 2);
        body.put("execTime", now.minusMinutes(10).format(ISO));
        body.put("execNote", "仿真：护士按计划执行");
        CallResult r = http.post("/patient/inpatient/order/exec/complete", nurse.token(), body.toString());
        Map<String, Object> st = step("护士执行医嘱并计费（" + execIds.size() + " 条）",
                "POST /patient/inpatient/order/exec/complete", r);
        st.put("execCount", r.bizCode() == 200 ? r.data().asInt(0) : 0);
        steps.add(st);
        return r.bizCode() == 200 ? r.data().asInt(0) : 0;
    }

    private Map<String, Object> billOf(RoleSession cashier, long admissionId,
                                       LocalDate begin, LocalDate end,
                                       List<Map<String, Object>> steps) {
        CallResult r = http.get("/charge/inpatient/account/dailyBill?admissionId=" + admissionId
                + "&beginDate=" + begin.format(DATE) + "&endDate=" + end.format(DATE), cashier.token());
        Map<String, Object> st = step("核对住院日清单（账随执行长出来）",
                "GET /charge/inpatient/account/dailyBill", r);
        Map<String, Object> bill = new LinkedHashMap<>();
        if (r.bizCode() == 200) {
            bill.put("totalAmount", r.data().path("totalAmount").decimalValue());
            bill.put("itemCount", r.data().path("itemCount").asInt(0));
            st.put("totalAmount", bill.get("totalAmount"));
            st.put("itemCount", bill.get("itemCount"));
        }
        steps.add(st);
        return bill;
    }

    private boolean settleAndDischarge(RoleSession cashier, RoleSession registrar, RoleSession doctor,
                                       PersonaCard persona, long admissionId, long wardId, long bedId,
                                       String diagnosisName, LocalDateTime now,
                                       List<Map<String, Object>> steps) {
        ObjectNode settle = http.mapper().createObjectNode();
        settle.put("admissionId", admissionId);
        // 参保患者按医保方式出账，自费患者按自费；医保核验不过时后端会自行降级自费，不拦单。
        settle.put("settleMode", persona.insured ? 2 : 1);
        settle.put("remark", "仿真：出院前一次性结清");
        CallResult s = http.post("/charge/inpatient/account/settlement/settle", cashier.token(), settle.toString());
        Map<String, Object> sst = step("住院结算（出院前结清）",
                "POST /charge/inpatient/account/settlement/settle", s);
        steps.add(sst);

        // 参保患者出账后走 2201 试算 → 2301 正式结算 → 收自付差额（chaipay 扫码）→ 医保清单结算 → 2304 报盘，
        // 回写统筹/个账/自付拆分；任一步失败都保持已落账状态，不把出院链路判死。
        long billId = s.bizCode() == 200 ? s.data().path("id").asLong(0) : 0;
        if (billId > 0) {
            boolean insuredSettled = false;
            if (persona.insured) {
                insuredSettled = insuranceSplit(pool.one("insurance"), billId, steps);
            }
            collectRemainder(cashier, billId, persona.insured ? "收个人自付差额" : "出院结算收款", steps);
            if (insuredSettled) {
                insuranceDeclare(pool.one("insurance"), persona.patientId, billId, steps);
            }
        }

        ObjectNode dis = http.mapper().createObjectNode();
        dis.put("admissionId", admissionId);
        dis.put("dischargeTime", now.minusMinutes(5).format(TS));
        dis.put("dischargeDoctorId", doctor.employeeId());
        dis.put("dischargeWay", 1);
        dis.put("deathFlag", 0);
        dis.put("dischargeDiagnosis", WardDiagnosis.dischargeName(diagnosisName));
        dis.put("dischargeSummary", "住院期间予对症支持治疗，症状好转，复查指标改善，符合出院标准，嘱门诊随访。");
        // 同 855：出院办理用医师会话
        CallResult d = http.post("/patient/inpatient/discharge", doctor.token(), dis.toString());
        Map<String, Object> dst = step("办理出院（释放床位）", "POST /patient/inpatient/discharge", d);
        dst.put("bedReleased", d.bizCode() == 200 && isBedFree(registrar, wardId, bedId));
        steps.add(dst);
        return d.bizCode() == 200;
    }

    /**
     * 医保结算与报盘：2201 试算 → 2301 正式结算（扣个账/记统筹）→ 收个人自付差额
     * → 医保清单本地结算 → 2304 报盘上传。
     *
     * <p>每一步都落 sim_run_step，看板上能直接看出卡在哪一环。任一步失败只 return，
     * 保持已落账的状态、不影响出院——但不再是「没发出去也算过」。
     */
    private boolean insuranceSplit(RoleSession insurance, long billId, List<Map<String, Object>> steps) {
        if (insurance == null) {
            Map<String, Object> miss = new LinkedHashMap<>();
            miss.put("step", "医保结算");
            miss.put("api", "缺医保结算员会话（role: insurance）");
            miss.put("status", "SKIP");
            steps.add(miss);
            return false;
        }
        CallResult pre = http.post("/charge/insurance/preSettle?billId=" + billId, insurance.token(), "{}");
        Map<String, Object> preStep = step("医保预结算（2201）", "POST /charge/insurance/preSettle", pre);
        steps.add(preStep);
        if (pre.bizCode() != 200) {
            return false;
        }
        CallResult formal = http.post("/charge/insurance/formalSettle?billId=" + billId, insurance.token(), "{}");
        Map<String, Object> formalStep = step("医保正式结算（2301）", "POST /charge/insurance/formalSettle", formal);
        formalStep.put("splits", formal.bizCode() == 200
                ? List.of(formal.data().path("insurancePay").asText(), formal.data().path("personalAccount").asText(),
                formal.data().path("cashPay").asText()) : List.of());
        steps.add(formalStep);
        return formal.bizCode() == 200;
    }

    /**
     * 收账单剩余应缴（医保结算后的个人自付差额，或自费患者整单）。
     *
     * <p>走收费台扫码：HIS 出码 → chaipay 建单/买家付款 → HIS 查单入账。收不到钱就整单失败，
     * 不落现金（chaipay 已实收但 HIS 未落账时更不能补收，避免同一张账收两次）。
     */
    private void collectRemainder(RoleSession cashier, long billId, String label,
                                  List<Map<String, Object>> steps) {
        BigDecimal remain = qrPayer.remainingDue(cashier, billId);
        if (remain == null) {
            Map<String, Object> miss = new LinkedHashMap<>();
            miss.put("step", "回读账单待缴额");
            miss.put("api", "GET /charge/settlementBill/getDetailById?id=" + billId);
            miss.put("status", "FAIL");
            miss.put("message", "取不到账单详情，无法确认待收金额");
            steps.add(miss);
            return;
        }
        if (remain.signum() <= 0) {
            return;
        }
        if (!qrPayer.enabled()) {
            Map<String, Object> off = new LinkedHashMap<>();
            off.put("step", label + "（收款）");
            off.put("status", "FAIL");
            off.put("message", "扫码收款通道未启用（biz-sim.chaipay.enabled=false），本单未收款");
            steps.add(off);
            return;
        }
        ChaipayPayer.Outcome qr = qrPayer.payBill(cashier, billId);
        Map<String, Object> qs = new LinkedHashMap<>();
        qs.put("step", label + "（chaipay 扫码 " + remain + "）");
        qs.put("api", "POST /charge/qrPay/create → chaipay /trade/fastpay → POST /charge/qrPay/queryResult");
        qs.put("status", qr.booked() ? "PASS" : "FAIL");
        if (qr.payNo() != null && !qr.payNo().isBlank()) {
            qs.put("payNo", qr.payNo());
        }
        if (qr.reason() != null && !qr.reason().isBlank()) {
            qs.put("message", qr.reason());
        }
        steps.add(qs);
        if (qr.booked()) {
            return;
        }
        if (qr.status() == ChaipayPayer.Status.PAID_UNBOOKED) {
            return;
        }
        // 码没付出去时回读剩余应缴：出码期间可能已有其他入账，判完再决定还要不要重收
        BigDecimal left = qrPayer.remainingDue(cashier, billId);
        if (left != null) {
            remain = left;
        }
        if (remain.signum() <= 0) {
            return;
        }
        // 扫码没走通且没开现金兜底：本单就是不收，留给下一轮重收，绝不替患者垫钱
        if (!qrPayer.cashFallback()) {
            return;
        }
        CallResult p = qrPayer.payCash(cashier, billId, remain);
        steps.add(step(label + "（现金 " + remain + "）", "POST /charge/settlementBill/pay", p));
    }

    /** 医保清单本地结算（1-待结算 → 2-已结算）→ 2304 报盘上传，报盘对象是出账时按统筹金额生成的清单。 */
    private void insuranceDeclare(RoleSession insurance, long patientId, long billId,
                                  List<Map<String, Object>> steps) {
        if (insurance == null) {
            return;
        }
        long settlementId = findInsuranceSettlement(insurance, patientId, billId);
        if (settlementId <= 0) {
            Map<String, Object> miss = new LinkedHashMap<>();
            miss.put("step", "查医保清单");
            miss.put("api", "GET /charge/settlement/listPage?pageNum=1&pageSize=20");
            miss.put("status", "FAIL");
            miss.put("message", "账单 " + billId + " 名下没有医保结算清单（出账时应按统筹金额生成）");
            steps.add(miss);
            return;
        }
        CallResult settle = http.post("/charge/settlement/settle?id=" + settlementId, insurance.token(), "{}");
        steps.add(step("医保清单结算（2-已结算）", "POST /charge/settlement/settle", settle));
        if (settle.bizCode() != 200) {
            return;
        }
        CallResult upload = http.post("/charge/settlement/upload?id=" + settlementId, insurance.token(), "{}");
        Map<String, Object> upStep = step("出院报销报盘（2304）", "POST /charge/settlement/upload", upload);
        upStep.put("settlementId", settlementId);
        steps.add(upStep);
    }

    /** 按患者反查医保清单 id（listPage 只支持患者/状态过滤，回报文里的 billId 对得上就取）。 */
    private long findInsuranceSettlement(RoleSession who, long patientId, long billId) {
        CallResult page = http.get("/charge/settlement/listPage?patientId=" + patientId
                + "&pageNum=1&pageSize=20", who.token());
        if (page.bizCode() != 200) {
            return 0;
        }
        for (JsonNode n : page.data().path("records")) {
            if (n.path("billId").asLong(0) == billId) {
                return parseLong(n.path("id").asText("0"));
            }
        }
        return 0;
    }

    // ── 量表 ───────────────────────────────────────────────

    private ArrayNode bradenItems(int sensory, int moisture, int activity, int mobility,
                                  int nutrition, int friction) {
        ArrayNode a = http.mapper().createArrayNode();
        a.add(scoreItem("sensory", "感知能力", sensory));
        a.add(scoreItem("moisture", "潮湿程度", moisture));
        a.add(scoreItem("activity", "活动能力", activity));
        a.add(scoreItem("mobility", "移动能力", mobility));
        a.add(scoreItem("nutrition", "营养摄取", nutrition));
        a.add(scoreItem("friction", "摩擦力/剪切力", friction));
        return a;
    }

    private ArrayNode morseItems(int history, int secondary, int aid, int gait, int mental, int iv) {
        ArrayNode a = http.mapper().createArrayNode();
        a.add(scoreItem("fallHistory", "近三个月跌倒史", history));
        a.add(scoreItem("secondary", "多诊断", secondary));
        a.add(scoreItem("walkAid", "使用行走辅助用具", aid));
        a.add(scoreItem("gait", "步态", gait));
        a.add(scoreItem("mental", "认知状态", mental));
        a.add(scoreItem("iv", "静脉输液/留置管路", iv));
        return a;
    }

    private ArrayNode nrsItems(int score) {
        ArrayNode a = http.mapper().createArrayNode();
        a.add(scoreItem("nrs", "疼痛数字评分（0~10）", score));
        ObjectNode site = http.mapper().createObjectNode();
        site.put("key", "site");
        site.put("label", "疼痛部位");
        site.put("value", "右下胸");
        a.add(site);
        return a;
    }

    private ArrayNode capriniItems(int age, int surgery, int bedrest, int copd, int central) {
        ArrayNode a = http.mapper().createArrayNode();
        a.add(scoreItem("age", "年龄 41~60 岁", age));
        a.add(scoreItem("surgery", "计划小手术", surgery));
        a.add(scoreItem("bedrest", "卧床 >72 小时", bedrest));
        a.add(scoreItem("copd", "慢性阻塞性肺疾病", copd));
        a.add(scoreItem("central", "中心静脉通路", central));
        return a;
    }

    private ArrayNode tubeItems(int score) {
        ArrayNode a = http.mapper().createArrayNode();
        a.add(scoreItem("peripheralIv", "外周静脉留置针", score));
        ObjectNode list = http.mapper().createObjectNode();
        list.put("key", "tubes");
        list.put("label", "留置管路清单");
        list.put("value", "右手背外周静脉留置针 22G");
        a.add(list);
        return a;
    }

    private ObjectNode scoreItem(String key, String label, int score) {
        ObjectNode n = http.mapper().createObjectNode();
        n.put("key", key);
        n.put("label", label);
        n.put("value", score + " 分");
        n.put("score", score);
        return n;
    }

    private ObjectNode item(int orderClass, String code, String name, String unit,
                            int quantity, String price, String frequency, String route) {
        ObjectNode n = http.mapper().createObjectNode();
        n.put("orderClass", orderClass);
        n.put("itemCode", code);
        n.put("itemName", name);
        n.put("unit", unit);
        n.put("quantity", quantity);
        n.put("price", new BigDecimal(price));
        n.put("frequency", frequency);
        n.put("route", route);
        return n;
    }

    // ── 脚手架 ─────────────────────────────────────────────

    private static final class PersonaCard {
        String name = "";
        long patientId;
        String patientNo = "";
        boolean insured;
        String insuranceType;
        /** 年龄（天）与性别：定诊断、开医嘱按它卡，避免成人患者拿到新生儿病种。 */
        int ageDays = 30 * 365;
        int gender;
    }

    private JsonNode wardWithFreeBed(RoleSession doctor, long preferDeptId) {
        CallResult r = http.get("/patient/inpatient/ward/list", doctor.token());
        if (r.bizCode() != 200 || !r.data().isArray()) {
            return null;
        }
        List<JsonNode> wards = new ArrayList<>();
        r.data().forEach(wards::add);
        return WardPicker.pick(wards, preferDeptId);
    }

    private JsonNode freeBedIn(RoleSession doctor, long wardId) {
        CallResult beds = http.get("/patient/inpatient/bed/list?wardId=" + wardId
                + "&bedStatus=" + BED_FREE, doctor.token());
        if (beds.bizCode() != 200) {
            return null;
        }
        for (JsonNode b : beds.data()) {
            if (b.path("bedStatus").asInt(0) == BED_FREE) {
                return b;
            }
        }
        return null;
    }

    private boolean isBedFree(RoleSession doctor, long wardId, long bedId) {
        CallResult r = http.get("/patient/inpatient/bed/list?wardId=" + wardId + "&bedStatus=" + BED_FREE,
                doctor.token());
        if (r.bizCode() != 200) {
            return false;
        }
        for (JsonNode b : r.data()) {
            if (b.path("bedId").asLong() == bedId) {
                return b.path("bedStatus").asInt(0) == BED_FREE;
            }
        }
        return false;
    }

    private List<Long> pendingVerifyOrderIds(RoleSession nurse, long admissionId) {
        List<Long> ids = new ArrayList<>();
        CallResult r = http.get("/patient/inpatient/order/listPage?admissionId=" + admissionId
                + "&pendingVerifyOnly=1&pageNum=1&pageSize=50", nurse.token());
        if (r.bizCode() != 200) {
            return ids;
        }
        for (JsonNode n : r.data().path("records")) {
            long id = parseLong(n.path("id").asText("0"));
            if (id > 0) {
                ids.add(id);
            }
        }
        return ids;
    }

    private Map<String, Object> step(String name, String api, CallResult r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("step", name);
        m.put("api", api);
        m.put("status", r.bizCode() == 200 ? "OK" : "FAIL");
        fill(m, r);
        return m;
    }

    private void fill(Map<String, Object> m, CallResult r) {
        m.put("code", r.bizCode());
        m.put("httpStatus", r.httpStatus());
        m.put("costMs", r.elapsedMs());
        if (r.bizCode() != 200) {
            m.put("message", r.message());
        }
    }

    private static String shiftName(int shift) {
        return switch (shift) {
            case 1 -> "白班";
            case 2 -> "小夜班";
            case 3 -> "大夜班";
            default -> "未知";
        };
    }

    /** 8:00~16:00 白班、16:00~24:00 小夜、0:00~8:00 大夜：护理文书上的班次跟测量时刻一致。 */
    private static int shiftOf(LocalDateTime at) {
        int hour = at.getHour();
        if (hour >= 8 && hour < 16) {
            return 1;
        }
        return hour >= 16 ? 2 : 3;
    }

    private static long parseLong(String v) {
        try {
            return Long.parseLong(v);
        } catch (Exception e) {
            return 0;
        }
    }
}

