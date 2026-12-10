import java.sql.*;

/**
 * 验证两件事：
 * 1) 崩溃恢复：sending 行靠 lease_until 超时回退 pending（不丢、不重）
 * 2) 精确限速：单行 rate_bucket 用 UPDATE ... RETURNING 原子取令牌（多副本共享）
 */
public class ProbeLeak {

    static final String URL = "jdbc:postgresql://127.0.0.1:5432/mailops_ddl_check";

    public static void main(String[] a) throws Exception {
        try (Connection c = DriverManager.getConnection(URL, "mailops", "")) {
            Statement st = c.createStatement();

            st.execute("ALTER TABLE mail_recipient ADD COLUMN IF NOT EXISTS lease_until TIMESTAMPTZ");
            st.execute("CREATE INDEX IF NOT EXISTS idx_recipient_lease ON mail_recipient (status, lease_until) " +
                       "WHERE status='sending'");

            st.execute("CREATE TABLE IF NOT EXISTS mail_rate_bucket (" +
                       " bucket_key VARCHAR(64) PRIMARY KEY," +
                       " tokens NUMERIC(12,3) NOT NULL DEFAULT 0," +
                       " rate_per_sec NUMERIC(10,3) NOT NULL DEFAULT 0," +
                       " cap NUMERIC(12,3) NOT NULL DEFAULT 1," +
                       " refilled_at TIMESTAMPTZ NOT NULL DEFAULT now())");
            st.execute("INSERT INTO mail_rate_bucket (bucket_key, tokens, rate_per_sec, cap) " +
                       "VALUES ('default', 0, 2.7778, 16) ON CONFLICT (bucket_key) DO NOTHING");

            ResultSet r = st.executeQuery("SELECT id FROM mail_batch WHERE batch_no='BPROBE-01'");
            r.next();
            long bid = r.getLong(1);

            // ---- 1. 崩溃恢复：模拟领取后进程被杀 ----
            c.setAutoCommit(false);
            PreparedStatement claim = c.prepareStatement(
                "UPDATE mail_recipient SET status='sending', attempts=attempts+1, " +
                "  lease_until = now() + interval '90 seconds' " +
                "WHERE id IN (SELECT id FROM mail_recipient WHERE batch_id=? AND status='pending' " +
                "             ORDER BY id LIMIT 10 FOR UPDATE SKIP LOCKED) " +
                "RETURNING id, attempts");
            claim.setLong(1, bid);
            ResultSet k = claim.executeQuery();
            int claimed = 0;
            while (k.next()) claimed++;
            c.commit();
            c.setAutoCommit(true);
            System.out.println("领取并置 sending: " + claimed + " 条（租约 90s）");

            // 将租约强制过期，验证回退
            st.execute("UPDATE mail_recipient SET lease_until = now() - interval '1 second' " +
                       "WHERE batch_id=" + bid + " AND status='sending'");
            PreparedStatement reclaim = c.prepareStatement(
                "UPDATE mail_recipient SET status='pending', lease_until=NULL " +
                "WHERE status='sending' AND lease_until < now() AND batch_id=?");
            reclaim.setLong(1, bid);
            int back = reclaim.executeUpdate();
            System.out.println("租约过期自动回退 pending: " + back + " 条（应等于 " + claimed + "）");

            r = st.executeQuery("SELECT count(*) FROM mail_recipient WHERE batch_id=" + bid + " AND status='sending'");
            r.next();
            System.out.println("残留 sending: " + r.getLong(1) + "（应为 0，否则重启会漏发）");

            // ---- 2. 精确限速：连续 3 秒按 2.7778 封/秒取令牌 ----
            PreparedStatement tk = c.prepareStatement(
                "UPDATE mail_rate_bucket SET " +
                "  tokens = LEAST(cap, tokens + EXTRACT(EPOCH FROM (now() - refilled_at)) * rate_per_sec)," +
                "  refilled_at = now() " +
                "WHERE bucket_key = 'default' AND " +
                "  LEAST(cap, tokens + EXTRACT(EPOCH FROM (now() - refilled_at)) * rate_per_sec) >= ? " +
                "RETURNING tokens");
            tk.setDouble(1, 1.0);
            int gotTotal = 0;
            long t0 = System.nanoTime();
            for (int i = 0; i < 30; i++) {
                ResultSet t = tk.executeQuery();
                if (t.next()) gotTotal += 1;
                Thread.sleep(100);
            }
            long ms = (System.nanoTime() - t0) / 1_000_000;
            System.out.printf("限速桶：%.1f 秒内放行 %d 封（配置 2.78 封/秒，理论 %.1f）%n",
                    ms / 1000.0, gotTotal, 2.7778 * ms / 1000.0);

            // 桶被打空后应拒绝
            st.execute("UPDATE mail_rate_bucket SET tokens=0, refilled_at=now() WHERE bucket_key='default'");
            ResultSet t2 = tk.executeQuery();
            System.out.println("令牌耗尽时立即取令牌: " + (t2.next() ? "放行（错误）" : "拒绝（正确）"));
        }
    }
}