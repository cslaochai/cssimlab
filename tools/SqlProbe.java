import java.sql.*;

/** 临时查库：传一条 SELECT，按列打印。 */
public class SqlProbe {
    public static void main(String[] args) throws Exception {
        String url = "jdbc:mysql://192.168.88.132:3306/hn_biz_his?useUnicode=true&characterEncoding=utf8&useSSL=false"
                + "&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&connectTimeout=5000&socketTimeout=20000";
        try (Connection c = DriverManager.getConnection(url, "xz_feng", "Feng123456!");
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(args[0])) {
            ResultSetMetaData md = rs.getMetaData();
            StringBuilder head = new StringBuilder();
            for (int i = 1; i <= md.getColumnCount(); i++) {
                head.append(md.getColumnLabel(i)).append(i < md.getColumnCount() ? " | " : "");
            }
            System.out.println(head);
            int n = 0;
            while (rs.next() && n++ < 50) {
                StringBuilder row = new StringBuilder();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    row.append(rs.getString(i)).append(i < md.getColumnCount() ? " | " : "");
                }
                System.out.println(row);
            }
        }
    }
}
