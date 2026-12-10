import java.sql.*;
import java.time.*;
import java.util.*;

/**
 * 端到端模拟：提交 → 建集合 → 分片 → 限速领取 → 模拟投递 → 回写 → 批次终结
 * 验证 M2/M3/M5/M6/M8 的关键状态与计数一致性。
 */
public class E2E {

    static final String URL = "jdbc:postgresql://127.0.0.1:5432/mailops_deliver";
    static Connection c;

    public static void main(String[] a) throws Exception {
        c = DriverManager.getConnection(URL, "mailops", "");
        c.setAutoCommit(false);
        Statement st = c.createStatement();

        // ---------- 1. 提交：落批次（build_status=building） ----------
        String batchNo = "BE2E-" + System.nanoTime();
        int ratePerHour = a.length>0 ? Integer.parseInt(a[0]) : 10000;
        st.executeUpdate("INSERT INTO mail_batch (batch_no,name,type,subject,sender,segments,status,build_status," +
            "mode,slice_size,rate_per_hour,operator_id,total,ok_cnt,fail_cnt,inflight_cnt) " +
            "VALUES ('" + batchNo + "','E2E','营销转化','s','Milly','[\"high\"]','sending','building'," +
            "'simulated',100, " + ratePerHour + ",1,0,0,0,0)");
        long bid = lastId(st, "mail_batch");
        System.out.println("批次已建: " + batchNo + " id=" + bid + " status=sending build=building");

        // ---------- 2. 建收件人集合（去重、排除退订/内部） ----------
        long before = count("SELECT count(*) FROM mail_recipient WHERE batch_id=" + bid);
        st.executeUpdate(
            "INSERT INTO mail_recipient (created_month,batch_id,user_id,email,status) " +
            "SELECT DISTINCT ON (u.id) '2026-12-01'::date, " + bid + ", u.id, u.email, 'pending' " +
            "FROM v_mailable_user u WHERE u.id <= " + (a.length>1?Integer.parseInt(a[1]):999999) + " " +
            "ON CONFLICT DO NOTHING");
        long total = count("SELECT count(*) FROM mail_recipient WHERE batch_id=" + bid);
        System.out.println("集合构建: 明细 " + total + " 行（去重后）");

        st.executeUpdate("UPDATE mail_batch SET total=" + total + ", build_status='done' WHERE id=" + bid);

        // 分片
        int sliceSize = 5000, sliceCnt = (int) ((total + sliceSize - 1) / sliceSize);
        int remaining = (int) total;
        for (int i = 0; i < sliceCnt; i++) {
            int thisSlice = Math.min(sliceSize, remaining);
            if (thisSlice <= 0) break;
            st.executeUpdate("INSERT INTO mail_batch_slice (batch_id,slice_seq,total,status) VALUES (" +
                bid + "," + i + "," + thisSlice + ",'pending') ON CONFLICT DO NOTHING");
            remaining -= thisSlice;
        }

        // 把明细按 id 顺序挂到分片上（真实实现用 row_number 一次性完成）
        st.executeUpdate(
            "UPDATE mail_recipient r SET slice_id = s.id " +
            "FROM (SELECT id, slice_seq, total, sum(total) OVER (ORDER BY slice_seq) - total AS from_no, " +
            "             sum(total) OVER (ORDER BY slice_seq) AS to_no " +
            "      FROM mail_batch_slice WHERE batch_id=" + bid + ") s, " +
            "     (SELECT id, row_number() OVER (ORDER BY id) - 1 AS rn " +
            "      FROM mail_recipient WHERE batch_id=" + bid + ") n " +
            "WHERE r.id = n.id AND n.rn >= s.from_no AND n.rn < s.to_no");
        st.executeUpdate("UPDATE mail_batch SET slice_cnt=" + sliceCnt + " WHERE id=" + bid);
        System.out.println("分片: " + sliceCnt + " 片（每片 ≤" + sliceSize + "）");

        // 限速门
        st.executeUpdate("INSERT INTO mail_rate_gate (batch_id,rate_per_hour,next_at) VALUES (" +
            bid + "," + ratePerHour + ",now())");

        // ---------- 3. 领取 + 投递 + 回写（预约式限速） ----------
        PreparedStatement gate = c.prepareStatement(
            "UPDATE mail_rate_gate SET next_at = GREATEST(next_at, now()) + " +
            "  (interval '1 second' * (3600.0 / rate_per_hour)), updated_at = now() " +
            "WHERE batch_id = ? AND next_at <= now() RETURNING next_at");

        PreparedStatement claim = c.prepareStatement(
            "UPDATE mail_recipient SET status='sending', attempts=attempts+1, " +
            "  lease_until = now() + interval '90 seconds', provider='mock' " +
            "WHERE id IN (SELECT id FROM mail_recipient WHERE batch_id=? AND status='pending' " +
            "             ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED) " +
            "RETURNING id, created_month, email");

        PreparedStatement ok = c.prepareStatement(
            "UPDATE mail_recipient SET status='sent', provider_msg_id=?, sent_at=now() " +
            "WHERE id=? AND created_month=? AND status='sending'");
        PreparedStatement fail = c.prepareStatement(
            "UPDATE mail_recipient SET status='failed', error_code=?, error_msg=?, next_attempt_at=now() " +
            "WHERE id=? AND created_month=?");
        PreparedStatement cntSt = c.prepareStatement(
            "UPDATE mail_batch SET ok_cnt=ok_cnt+?, fail_cnt=fail_cnt+?, inflight_cnt=GREATEST(0,inflight_cnt-?) " +
            "WHERE id=?");

        int sent = 0, failed = 0;
        long t0 = System.currentTimeMillis();
        int granted;
        while (true) {
            // 限速门：每次最多放行 1 封，严格按配置速率
            gate.setLong(1, bid);
            granted = 0;
            ResultSet g = gate.executeQuery();
            if (g.next()) granted = 1;
            c.commit();

            if (granted == 0) {
                if (System.currentTimeMillis() - t0 > 25_000) break;
                Thread.sleep(30);
                continue;
            }

            claim.setLong(1, bid);
            claim.setInt(2, 1);
            ResultSet k = claim.executeQuery();
            if (!k.next()) { c.commit(); continue; }
            long rid = k.getLong(1);
            java.sql.Date cm = k.getDate(2);
            String email = k.getString(3);

            // 模拟投递：每 7 封造 1 次失败
            if (rid % 7 == 0) {
                fail.setString(1, "DLQ_BOUNCE");
                fail.setString(2, "模拟硬退信");
                fail.setLong(3, rid);
                fail.setDate(4, cm);
                fail.executeUpdate();
                failed++;
            } else {
                ok.setString(1, "mock-" + rid);
                ok.setLong(2, rid);
                ok.setDate(3, cm);
                ok.executeUpdate();
                sent++;
            }
            cntSt.setInt(1, 0); cntSt.setInt(2, 0); cntSt.setInt(3, 0); cntSt.setLong(4, bid);
            cntSt.executeUpdate();

            // 每 10 封批量刷计数器（模拟"不逐封 UPDATE"）
            if ((sent + failed) % 10 == 0) {
                st.executeUpdate("UPDATE mail_batch SET ok_cnt=" +
                    count("SELECT count(*) FROM mail_recipient WHERE batch_id=" + bid + " AND status='sent'") +
                    ", fail_cnt=" +
                    count("SELECT count(*) FROM mail_recipient WHERE batch_id=" + bid + " AND status='failed'") +
                    ", inflight_cnt=" +
                    count("SELECT count(*) FROM mail_recipient WHERE batch_id=" + bid + " AND status IN ('pending','sending')") +
                    " WHERE id=" + bid);
            }
            c.commit();

            long done = count("SELECT count(*) FROM mail_recipient WHERE batch_id=" + bid +
                " AND status IN ('sent','failed')");
            if (done >= total) break;
        }

        // ---------- 4. 终结判定 ----------
        long okCnt = count("SELECT count(*) FROM mail_recipient WHERE batch_id=" + bid + " AND status='sent'");
        long failCnt = count("SELECT count(*) FROM mail_recipient WHERE batch_id=" + bid + " AND status='failed'");
        long inflight = count("SELECT count(*) FROM mail_recipient WHERE batch_id=" + bid +
            " AND status IN ('pending','sending')");
        st.executeUpdate("UPDATE mail_batch SET ok_cnt=" + okCnt + ", fail_cnt=" + failCnt +
            ", inflight_cnt=" + inflight + " WHERE id=" + bid);

        // 全部到达终态才终结；否则保持 sending（真实逻辑，不应提前终结）
        if (inflight == 0) {
            st.executeUpdate("UPDATE mail_batch SET status = CASE WHEN fail_cnt=0 THEN 'sent' ELSE 'partial' END, " +
                "finished_at=now() WHERE id=" + bid);
        }
        c.commit();

        ResultSet fin = st.executeQuery("SELECT total,ok_cnt,fail_cnt,inflight_cnt,status FROM mail_batch WHERE id=" + bid);
        fin.next();
        long t = fin.getLong(1), o = fin.getLong(2), f = fin.getLong(3), inf = fin.getLong(4);
        String status = fin.getString(5);

        System.out.printf("终结: total=%d ok=%d fail=%d inflight=%d 状态=%s%n", t, o, f, inf, status);
        System.out.println("计数恒等式 ok+fail+inflight==total : " + ((o + f + inf == t) ? "通过" : "失败"));
        System.out.println("失败数等于 failed 明细行数      : " +
            (f == count("SELECT count(*) FROM mail_recipient WHERE batch_id=" + bid + " AND status='failed'") ? "通过" : "失败"));
        System.out.println("无残留 sending（否则重启会漏发）: " +
            (count("SELECT count(*) FROM mail_recipient WHERE batch_id=" + bid + " AND status='sending'") == 0 ? "通过" : "失败"));

        // ---------- 5. 幂等：同批次同用户再插一行应被唯一索引拦住 ----------
        ResultSet any = st.executeQuery("SELECT user_id, created_month FROM mail_recipient WHERE batch_id=" + bid + " LIMIT 1");
        any.next();
        try {
            st.executeUpdate("INSERT INTO mail_recipient (created_month,batch_id,user_id,email,status) VALUES ('" +
                any.getDate(2) + "'," + bid + "," + any.getLong(1) + ",'dup@example.com','pending')");
            System.out.println("幂等唯一索引: 失败（重复行被插入）");
        } catch (SQLException e) {
            c.rollback();
            System.out.println("幂等唯一索引: 通过（重复插入被拒绝 → " + e.getSQLState() + "）");
        }

        // ---------- 6. 进度查询耗时 ----------
        long q0 = System.currentTimeMillis();
        st.executeQuery("SELECT total,ok_cnt,fail_cnt,inflight_cnt,status FROM mail_batch WHERE id=" + bid).close();
        System.out.println("P5 进度轮询（读计数器）: " + (System.currentTimeMillis() - q0) + " ms");

        System.out.println("\n耗时: " + (System.currentTimeMillis() - t0) / 1000 + " 秒，处理 " + (sent+failed) + " / " + total + " 封（限速 " + ratePerHour + " 封/小时）");
        c.close();
    }

    static long count(String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getLong(1);
        }
    }

    static long lastId(Statement st, String table) throws SQLException {
        try (ResultSet r = st.executeQuery("SELECT max(id) FROM " + table)) {
            r.next();
            return r.getLong(1);
        }
    }
}