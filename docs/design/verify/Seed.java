import java.sql.*;

/**
 * 造测试用户（默认 2 万），含退订与内部账号，用于真实规模验证。
 * 用法: Seed [数量] [库名]
 */
public class Seed {
    public static void main(String[] a) throws Exception {
        int n = a.length > 0 ? Integer.parseInt(a[0]) : 20000;
        String db = a.length > 1 ? a[1] : "mailops_deliver";
        try (Connection c = DriverManager.getConnection(
                "jdbc:postgresql://127.0.0.1:5432/" + db, "mailops", "")) {
            Statement st = c.createStatement();
            st.execute("DELETE FROM demo_users WHERE email LIKE 'seed%'");
            st.executeUpdate(
                "INSERT INTO demo_users (nick,email,credits,last_login,paid_amount,unsubscribed,is_internal) " +
                "SELECT 'seed_'||g, 'seed'||g||'@example.com', " +
                "  (g*37)%800, now() - (g%120) * interval '1 day', " +
                "  (g%5)*20, (g%50 = 0), (g%200 = 0) " +
                "FROM generate_series(1," + n + ") g");
            ResultSet r = st.executeQuery(
                "SELECT count(*), count(*) FILTER (WHERE unsubscribed), " +
                " count(*) FILTER (WHERE is_internal), " +
                " count(*) FILTER (WHERE unsubscribed AND is_internal), " +
                " count(*) FILTER (WHERE NOT unsubscribed AND NOT is_internal) FROM demo_users");
            r.next();
            long all = r.getLong(1), unsub = r.getLong(2), internal = r.getLong(3),
                 both = r.getLong(4), mailable = r.getLong(5);
            System.out.println("用户总数=" + all + " 已退订=" + unsub + " 内部=" + internal
                + " 两者重叠=" + both + " 可投=" + mailable);
            System.out.println("算术相减 = " + (all - unsub - internal) + "（错误口径，因有重叠而偏小）");
            System.out.println("OR 并集排除 = " + mailable + "（正确口径）");
        }
    }
}