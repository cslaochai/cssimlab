package com.cs.simlab.biz.auth;

/**
 * 一个已切好的岗位身份：token 与它代表的 角色×科室 绑死。
 *
 * <p>岗位是会话级选择，存在 token 里。造数时每个虚拟用户固定拿一个 session，
 * 中途再切岗位会让数据范围跳来跳去，造出来的业务量对不上任何一个真实窗口的行为。
 */
public record Session(String token, String roleCode, long deptId) {
}
