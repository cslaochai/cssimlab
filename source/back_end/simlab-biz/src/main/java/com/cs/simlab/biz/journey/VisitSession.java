package com.cs.simlab.biz.journey;

/**
 * 一次就诊的状态载体：一张挂号单从建档到拿药，所有主键挂在同一条链上。
 *
 * <p>这是和「单条剧本」最本质的区别。剧本跑挂了什么都不剩；会话挂了留下完整链路，
 * 能一眼看出断在第几站、前面几站的数据有没有真的落库。
 */
public final class VisitSession {

    public String patientName;
    public int gender;
    /** 婚姻状况码值（0 未婚 / 1 已婚 / 2 离异 / 3 丧偶）：病历婚姻史要与建档一致。 */
    public int maritalStatus;
    /** 年龄（岁）：分诊体征、既往史、婚姻史都按它分档，儿童病历上不该出现「高血压病史 10 年」。 */
    public int age;
    public String idCard;
    public String phone;

    /** 本次就诊的临床内容：主诉与诊断，检验/检查申请单和报告也引用同一份。 */
    public String chiefComplaint;
    public String diagnosis;
    public String diagnosisCode;
    public String diagnosisName;
    /** 病历「过敏史」：由 AllergyFactory 按人抽，不能再写死成「否认」。 */
    public String allergyText = "否认药物及食物过敏史";

    /** 分诊体征：按年龄抽样，结诊病历与分诊台必须一致，不能这边 36.5 那边 38.2。 */
    public String temperature;
    public int pulse;
    public int respiration;
    public int systolic;
    public int diastolic;
    public int height;
    public int weight;

    public long patientId;
    public String patientNo;

    public long registId;
    public long billId;
    public long queueId;
    public long deptId;
    public String deptName;
    public long doctorId;
    public String doctorName;

    public long recordId;
    public long prescriptionId;
    public long laboratoryRecordId;
    public long executionId;

    /** 是否真的发出药：审方失败跳过发药时不能算进漏斗，否则看板会虚高。 */
    public boolean dispensed;

    /** 走到哪一站：建档/挂号/缴费/签到/分诊/接诊/结诊/发药/检验/检查。 */
    public String stage = "NEW";
    /** 中断时的原因，成功会话为空。 */
    public String abortedAt = "";
    public String abortedReason = "";
}
