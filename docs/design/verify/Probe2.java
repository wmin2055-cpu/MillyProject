import java.sql.*;
import java.util.*;

/** 验证二期设计中的关键 SQL：队列取数、进度聚合、重试筛选、20 万行写入耗时 */
public class Probe2 {

    static final String URL = "jdbc:postgresql://127.0.0.1:5432/mailops_ddl_check";

    static long time(Runnable r) {
        long t0 = System.nanoTime();
        r.run();
        return (System.nanoTime() - t0) / 1_000_000;
    }

    public static void main(String[] a) throws Exception {
        try (Connection c = DriverManager.getConnection(URL, "mailops", "")) {
            Statement st = c.createStatement();

            // 准备：一个批次 + 20 万分片明细
            st.execute("DELETE FROM mail_recipient");
            st.execute("DELETE FROM mail_batch_slice");
            st.execute("DELETE FROM mail_batch WHERE batch_no LIKE 'BPROBE%'");
            st.execute("INSERT INTO mail_batch (batch_no,name,type,subject,segments,status,total,mode,slice_size) " +
                       "VALUES ('BPROBE-01','压测批次','营销转化','s','[]','sending',200000,'simulated',5000)");
            ResultSet r = st.executeQuery("SELECT id FROM mail_batch WHERE batch_no='BPROBE-01'");
            r.next();
            long batchId = r.getLong(1);

            for (int s = 0; s < 40; s++) {
                st.execute("INSERT INTO mail_batch_slice (batch_id,slice_seq,total,status) VALUES ("
                        + batchId + "," + s + ",5000,'pending')");
            }

            final long bid = batchId;
            long ms = time(() -> {
                try {
                    st.execute(
                        "INSERT INTO mail_recipient (created_month,batch_id,slice_id,user_id,email,status) " +
                        "SELECT '2026-12-01'::date, " + bid + ", s.id, g, 'u'||g||'@example.com', 'pending' " +
                        "FROM mail_batch_slice s, generate_series(1,5000) g WHERE s.batch_id=" + bid);
                } catch (SQLException e) {
                    throw new RuntimeException(e);
                }
            });
            System.out.println("写入 20 万条明细（单语句 INSERT..SELECT）: " + ms + " ms");

            r = st.executeQuery("SELECT count(*) FROM mail_recipient");
            r.next();
            System.out.println("明细行数: " + r.getLong(1));

            // 1) 进度聚合：从明细聚合 vs 从计数器读
            ms = time(() -> {
                try {
                    ResultSet x = st.executeQuery(
                        "SELECT status, count(*) FROM mail_recipient WHERE batch_id=" + bid + " GROUP BY status");
                    while (x.next()) System.out.println("  聚合 status=" + x.getString(1) + " cnt=" + x.getLong(2));
                } catch (SQLException e) { throw new RuntimeException(e); }
            });
            System.out.println("全批次按状态聚合: " + ms + " ms");

            ms = time(() -> {
                try {
                    ResultSet x = st.executeQuery(
                        "SELECT name, total, ok_cnt, fail_cnt FROM mail_batch WHERE id=" + bid);
                    while (x.next()) System.out.println("  计数器读 total=" + x.getLong(2)
                            + " ok=" + x.getLong(3) + " fail=" + x.getLong(4));
                } catch (SQLException e) { throw new RuntimeException(e); }
            });
            System.out.println("直接读计数器: " + ms + " ms  ← P5 轮询应走这条");

            // 2) SKIP LOCKED 兜底队列：模拟 4 个 worker 并发领取同一分片
            st.execute("UPDATE mail_recipient SET status='pending' WHERE batch_id=" + bid);
            c.setAutoCommit(false);
            PreparedStatement p1 = c.prepareStatement(
                "SELECT id, created_month FROM mail_recipient " +
                "WHERE batch_id=? AND status='pending' ORDER BY id LIMIT 200 FOR UPDATE SKIP LOCKED");
            p1.setLong(1, bid);
            ResultSet k1 = p1.executeQuery();
            List<Long> got = new ArrayList<>();
            while (k1.next()) got.add(k1.getLong(1));
            c.commit();
            c.setAutoCommit(true);
            System.out.println("SKIP LOCKED 单批领取: " + got.size() + " 条（请求 200）");

            // 3) 重试筛选：走 next_attempt_at 部分索引
            st.execute("CREATE INDEX IF NOT EXISTS idx_recipient_retry ON mail_recipient (status,next_attempt_at) " +
                       "WHERE status IN ('pending','failed')");
            st.execute("UPDATE mail_recipient SET status='failed', attempts=1, " +
                       "next_attempt_at = now() - interval '1 min' WHERE batch_id=" + bid + " AND id % 10 = 0");
            r = st.executeQuery("EXPLAIN (COSTS OFF) SELECT id FROM mail_recipient " +
                "WHERE status='failed' AND next_attempt_at <= now() AND batch_id=" + bid + " LIMIT 100");
            System.out.println("EXPLAIN 重试筛选:");
            while (r.next()) System.out.println("  " + r.getString(1));

            // 4) 退订去重：mail_recipient_op 主键冲突即幂等
            r = st.executeQuery("SELECT id FROM mail_recipient LIMIT 1");
            r.next();
            long rid = r.getLong(1);
            st.execute("INSERT INTO mail_recipient_op (recipient_id,op) VALUES (" + rid + ",'send') ON CONFLICT DO NOTHING");
            st.execute("INSERT INTO mail_recipient_op (recipient_id,op) VALUES (" + rid + ",'send') ON CONFLICT DO NOTHING");
            r = st.executeQuery("SELECT count(*) FROM mail_recipient_op WHERE recipient_id=" + rid);
            r.next();
            System.out.println("幂等占位重复插入后行数: " + r.getLong(1) + "（应为 1）");

            // 5) 事件回写：按 provider_msg_id 更新明细，验证索引
            st.execute("UPDATE mail_recipient SET provider_msg_id='msg-'||id, status='sent', sent_at=now() " +
                       "WHERE batch_id=" + bid + " AND id % 100 = 1");
            r = st.executeQuery("EXPLAIN (COSTS OFF) SELECT id FROM mail_recipient WHERE provider_msg_id='msg-1'");
            System.out.println("EXPLAIN 按 msg_id 反查:");
            while (r.next()) System.out.println("  " + r.getString(1));

            // 6) 分区剪枝确认
            r = st.executeQuery("EXPLAIN (COSTS OFF) SELECT count(*) FROM mail_recipient " +
                "WHERE created_month = '2026-12-01' AND batch_id=" + bid);
            System.out.println("EXPLAIN 分区剪枝:");
            while (r.next()) System.out.println("  " + r.getString(1));
        }
    }
}
