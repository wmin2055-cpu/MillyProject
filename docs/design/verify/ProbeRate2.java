import java.sql.*;

/** 精确诊断 pacing 公式：直接观察 next_at 推进量与放行时间戳 */
public class ProbeRate2 {
    static final String URL = "jdbc:postgresql://127.0.0.1:5432/mailops_ddl_check";

    public static void main(String[] a) throws Exception {
        try (Connection c = DriverManager.getConnection(URL, "mailops", "")) {
            Statement st = c.createStatement();

            ResultSet r = st.executeQuery(
                "SELECT interval '1 hour' / 10000 AS iv_10000, " +
                "       interval '1 hour' / 1000  AS iv_1000, " +
                "       EXTRACT(EPOCH FROM (interval '1 hour' / 10000)) AS sec_10000, " +
                "       EXTRACT(EPOCH FROM (interval '1 hour' / 1000))  AS sec_1000");
            r.next();
            System.out.println("interval 除以速率的结果:");
            System.out.println("  1h/10000 = " + r.getString(1) + "  → " + r.getDouble(3) + " 秒/封（应 0.36s）");
            System.out.println("  1h/1000  = " + r.getString(2) + "  → " + r.getDouble(4) + " 秒/封（应 3.6s）");

            // 用 numeric 精确控制：先算秒，再乘
            r = st.executeQuery("SELECT (3600.0/10000)::numeric(10,4) AS s1, (3600.0/1000)::numeric(10,4) AS s2, " +
                                " (interval '1 second' * (3600.0/10000))::text AS iv1, " +
                                " (interval '1 second' * (3600.0/1000))::text AS iv2");
            r.next();
            System.out.println("乘 seconds 方案: 10000→" + r.getString(3) + "  1000→" + r.getString(4));

            // 逐次预约，打印时间与 next_at
            st.execute("DELETE FROM mail_rate_pace WHERE batch_id=99");
            st.execute("INSERT INTO mail_rate_pace (batch_id, rate_per_hour, next_at) VALUES (99, 10000, now())");
            PreparedStatement p = c.prepareStatement(
                "UPDATE mail_rate_pace SET next_at = GREATEST(next_at, now()) + " +
                "  (interval '1 second' * (3600.0 / rate_per_hour)) " +
                "WHERE batch_id = 99 AND next_at <= now() RETURNING next_at");
            System.out.println("\n10000 封/小时 预约序列（前 6 次成功）:");
            int granted = 0;
            long t0 = System.currentTimeMillis();
            while (granted < 6 && System.currentTimeMillis() - t0 < 8000) {
                ResultSet q = p.executeQuery();
                if (q.next()) {
                    granted++;
                    double elapsed = (System.currentTimeMillis() - t0) / 1000.0;
                    System.out.printf("  #%d 在 +%.2fs 放行%n", granted, elapsed);
                }
                Thread.sleep(50);
            }
            System.out.printf("实际用时 %.1f 秒放行 %d 封（理论 %.1f 秒）%n",
                (System.currentTimeMillis() - t0) / 1000.0, granted, granted * 0.36);
        }
    }
}