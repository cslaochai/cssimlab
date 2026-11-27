import java.sql.*;

/** 直连 MySQL 看：连接耗时、表规模、正在跑的会话——判断「接口卡」是库的问题还是应用的问题。 */
public class DbProbe {
    public static void main(String[] args) throws Exception {
        String url = "jdbc:mysql://192.168.88.132:3306/hn_biz_his?useUnicode=true&characterEncoding=utf8&useSSL=false"
                + "&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&connectTimeout=5000&socketTimeout=20000";
        long t0 = System.currentTimeMillis();
        try (Connection c = DriverManager.getConnection(url, "xz_feng", "Feng123456!")) {
            System.out.println("connect ms=" + (System.currentTimeMillis() - t0));
            try (Statement s = c.createStatement()) {
                for (int i = 0; i < 3; i++) {
                    long a = System.currentTimeMillis();
                    try (ResultSet rs = s.executeQuery("SELECT 1")) {
                        rs.next();
                    }
                    System.out.println("select1 #" + i + " ms=" + (System.currentTimeMillis() - a));
                }

                System.out.println("--- 表规模");
                String[] tables = {"biz_admission", "biz_inpatient_order", "biz_inpatient_order_exec",
                        "biz_charge_detail", "biz_bed", "biz_patient"};
                for (String t : tables) {
                    try (ResultSet rs = s.executeQuery("SELECT TABLE_ROWS FROM information_schema.TABLES "
                            + "WHERE TABLE_SCHEMA='hn_biz_his' AND TABLE_NAME='" + t + "'")) {
                        System.out.println(t + " rows=" + (rs.next() ? rs.getLong(1) : -1));
                    } catch (Exception e) {
                        System.out.println(t + " ERR " + e.getMessage());
                    }
                }

                System.out.println("--- 运行中的会话（按耗时倒序）");
                try (ResultSet rs = s.executeQuery("SHOW FULL PROCESSLIST")) {
                    while (rs.next()) {
                        long time = rs.getLong("Time");
                        if (time < 3) continue;
                        String info = String.valueOf(rs.getString("Info")).replace('\n', ' ');
                        System.out.println("id=" + rs.getLong("Id") + " time=" + time + "s state="
                                + rs.getString("State") + " user=" + rs.getString("User")
                                + " sql=" + info.substring(0, Math.min(160, info.length())));
                    }
                }
            }
        }
    }
}
