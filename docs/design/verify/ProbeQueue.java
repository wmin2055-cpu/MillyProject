import java.sql.*;
import java.util.*;

/**
 * 实测：不用 Redis，仅靠 PG SKIP LOCKED + 计数器，能跑到多少封/秒。
 * 场景对齐验收目标：10000 封/小时 = 2.78 封/秒；20000 封/小时 = 5.6 封/秒。
 */
public class ProbeQueue {

    static final String URL = "jdbc:postgresql://127.0.0.1:5432/mailops_ddl_check";

    public static void main(String[] a) throws Exception {
        int claimSize = a.length > 0 ? Integer.parseInt(a[0]) : 20;
        int rounds = a.length > 1 ? Integer.parseInt(a[1]) : 50;

        try (Connection c = DriverManager.getConnection(URL, "mailops", "")) {
            Statement st = c.createStatement();
            ResultSet r = st.executeQuery("SELECT id FROM mail_batch WHERE batch_no='BPROBE-01'");
            r.next();
            long bid = r.getLong(1);
            st.execute("UPDATE mail_recipient SET status='pending', attempts=0, provider_msg_id=NULL, sent_at=NULL WHERE batch_id=" + bid);
            st.execute("UPDATE mail_batch SET ok_cnt=0, fail_cnt=0 WHERE id=" + bid);

            PreparedStatement claim = c.prepareStatement(
                "SELECT id, created_month, email FROM mail_recipient " +
                "WHERE batch_id=? AND status='pending' ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED");
            PreparedStatement mark = c.prepareStatement(
                "UPDATE mail_recipient SET status='sent', provider_msg_id=?, sent_at=now() " +
                "WHERE id=? AND created_month=?");
            PreparedStatement cnt = c.prepareStatement(
                "UPDATE mail_batch SET ok_cnt=ok_cnt+? WHERE id=?");

            c.setAutoCommit(false);
            int sent = 0;
            long t0 = System.nanoTime();
            for (int round = 0; round < rounds; round++) {
                claim.setLong(1, bid);
                claim.setInt(2, claimSize);
                ResultSet k = claim.executeQuery();
                List<Object[]> rows = new ArrayList<>();
                while (k.next()) rows.add(new Object[]{k.getLong(1), k.getDate(2), k.getString(3)});
                if (rows.isEmpty()) break;

                for (Object[] row : rows) {
                    mark.setString(1, "probe-" + row[0]);
                    mark.setLong(2, (Long) row[0]);
                    mark.setDate(3, (java.sql.Date) row[1]);
                    mark.executeUpdate();
                }
                cnt.setInt(1, rows.size());
                cnt.setLong(2, bid);
                cnt.executeUpdate();
                c.commit();
                sent += rows.size();
            }
            long ms = (System.nanoTime() - t0) / 1_000_000;
            double perSec = sent * 1000.0 / Math.max(1, ms);
            System.out.printf("claimSize=%d rounds=%d 共处理 %d 封, 耗时 %d ms%n", claimSize, rounds, sent, ms);
            System.out.printf("吞吐约 %.0f 封/秒 = %.0f 封/小时%n", perSec, perSec * 3600);
            System.out.printf("10000 封/小时 需求占用约 %.2f%% 的实测吞吐能力%n", 2.7778 / perSec * 100);
            System.out.printf("200000 封按 10000/小时 需 %.1f 小时%n", 200000 / 10000.0);

            c.setAutoCommit(true);
            r = st.executeQuery("SELECT ok_cnt, (SELECT count(*) FROM mail_recipient WHERE batch_id=" + bid + " AND status='sent') FROM mail_batch WHERE id=" + bid);
            r.next();
            System.out.println("计数器 ok_cnt=" + r.getLong(1) + " 明细实际 sent=" + r.getLong(2) + "（应一致）");
        }
    }
}