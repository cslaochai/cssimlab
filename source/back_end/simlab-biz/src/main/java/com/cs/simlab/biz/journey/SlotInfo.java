package com.cs.simlab.biz.journey;

/**
 * 一个可挂号的号源：排班 + 时间片。
 *
 * <p>slotId 允许为 0：排班已发布但时间片未生成时，挂号仍可只带 scheduleId，
 * 后端按排班放号；有 slotId 时才会按段扣号，两者都要能走。
 */
public record SlotInfo(long scheduleId, long slotId, String slotTime,
                       long deptId, String deptName, long doctorId, String doctorName) {
}
