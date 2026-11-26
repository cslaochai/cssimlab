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
    public String idCard;
    public String phone;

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
