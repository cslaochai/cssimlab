import java.sql.*;

/** 查权限码落在哪些角色上，以及关键演示账号挂了哪些角色。 */
public class RolePermProbe {
    public static void main(String[] args) throws Exception {
        String url = "jdbc:mysql://192.168.88.132:3306/hn_biz_his?useUnicode=true&characterEncoding=utf8&useSSL=false"
                + "&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&connectTimeout=5000&socketTimeout=20000";
        String[] perms = {"ipd:inpatient:edit", "ipd:inpatient:add", "ipd:nurse:add", "ipd:nurse:edit",
                "ipd:order:add", "ipd:nurse:list", "ipd:order:edit", "charge:inpatient:list"};
        try (Connection c = DriverManager.getConnection(url, "xz_feng", "Feng123456!")) {
            String sql = "SELECT m.permission, m.menu_name, rm.role_id, r.role_name "
                    + "FROM sys_menu m JOIN sys_role_menu rm ON rm.menu_id = m.id "
                    + "JOIN sys_role r ON r.id = rm.role_id "
                    + "WHERE m.permission IN (" + String.join(",", java.util.Arrays.stream(perms).map(p -> "'" + p + "'").toList()) + ") "
                    + "ORDER BY m.permission, rm.role_id";
            System.out.println("--- 权限 → 角色");
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
                while (rs.next()) {
                    System.out.println(rs.getString(1) + " | " + rs.getString(2) + " | role="
                            + rs.getLong(3) + " " + rs.getString(4));
                }
            }

            System.out.println("--- 关键账号的角色");
            String sql2 = "SELECT u.username, u.real_name, u.employee_id, p.role_id, p.dept_id, p.post_name "
                    + "FROM sys_user u LEFT JOIN sys_employee_post p ON p.employee_id = u.employee_id "
                    + "WHERE u.username IN ('admin','luoherui','luweibin','fengxuejing','caoyaxia') "
                    + "ORDER BY u.username";
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql2)) {
                while (rs.next()) {
                    System.out.println(rs.getString(1) + " " + rs.getString(2) + " emp=" + rs.getLong(3)
                            + " role=" + rs.getLong(4) + " dept=" + rs.getLong(5) + " post=" + rs.getString(6));
                }
            }
        }
    }
}
