package com.cs.simlab.biz.journey;

/**
 * 一个已切好的岗位身份，比 Session 多带「这个人是谁」。
 *
 * <p>全链路里好几步的入参要填操作人：发药复核人、检验接收人、检查执行人都是员工姓名/工号，
 * 只拿 token 造不出来，所以登录后顺手把 /auth/info 的工号与姓名一起存下来。
 */
public record RoleSession(String role, String token, String roleCode, long deptId,
                          long employeeId, String realName) {
}
