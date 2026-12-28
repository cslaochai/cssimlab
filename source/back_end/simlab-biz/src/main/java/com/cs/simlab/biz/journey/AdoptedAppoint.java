package com.cs.simlab.biz.journey;

/**
 * 一张今天已约、还没到院的预约号（{@code regist_source=4-预约}，{@code regist_status=1-已挂号}）。
 *
 * <p>预约号是提前几天在 HIS 里建好的：建档、挂号、挂号费账单都已经落库。
 * 患者今天到场，链路要接的是「后半程」——缴费、签到、分诊、接诊、结诊、发药，
 * 不能再用这张单重新挂一次号（HIS 按「患者 + 排班 + 就诊类型」判重，会直接返回不可重复）。
 *
 * <p>所以这里只带「他是谁、约的是哪个号、账单是哪张」，其余临床内容照旧按科室与年龄生成。
 */
public record AdoptedAppoint(long registId, long billId, long patientId,
                             String patientNo, String patientName,
                             int gender, int age,
                             long scheduleId, long slotId, String slotTime,
                             long deptId, String deptName, long doctorId, String doctorName) {

    /** 到院时用于日志与轨迹的一句话：谁、哪个科、几点约的号。 */
    public String brief() {
        return patientName + "（" + deptName + " " + slotTime + " 预约号）";
    }
}
