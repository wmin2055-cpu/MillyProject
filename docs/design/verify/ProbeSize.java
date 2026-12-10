import java.sql.*;

/** 量化 20 万明细的真实磁盘占用与索引成本（分区父表需按分区求和） */
public class ProbeSize {
    public static void main(String[] a) throws Exception {
        try (Connection c = DriverManager.getConnection(
                "jdbc:postgresql://127.0.0.1:5432/mailops_ddl_check", "mailops", "")) {
            Statement st = c.createStatement();
            ResultSet r = st.executeQuery(
                "SELECT pg_size_pretty(sum(pg_total_relation_size(relid))) AS total, " +
                "       pg_size_pretty(sum(pg_relation_size(relid))) AS heap, " +
                "       sum(pg_total_relation_size(relid))::bigint AS bytes " +
                "FROM pg_partition_tree('mail_recipient') WHERE isleaf");
            r.next();
            long bytes = r.getLong("bytes");
            System.out.println("mail_recipient 分区总计: " + r.getString("total")
                    + "  堆: " + r.getString("heap"));

            r = st.executeQuery("SELECT count(*) FROM mail_recipient");
            r.next();
            long rows = r.getLong(1);

            r = st.executeQuery(
                "SELECT c.relname, pg_size_pretty(pg_relation_size(c.oid)) sz " +
                "FROM pg_class c JOIN pg_index i ON i.indexrelid=c.oid " +
                "WHERE i.indrelid IN (SELECT relid FROM pg_partition_tree('mail_recipient') WHERE isleaf) " +
                "ORDER BY pg_relation_size(c.oid) DESC");
            long idxTotal = 0;
            System.out.println("索引占用（各分区明细）:");
            while (r.next()) System.out.println("  " + r.getString(1) + " = " + r.getString(2));

            r = st.executeQuery(
                "SELECT sum(pg_indexes_size(relid))::bigint FROM pg_partition_tree('mail_recipient') WHERE isleaf");
            r.next();
            idxTotal = r.getLong(1);
            System.out.println("索引合计: " + (idxTotal / 1024 / 1024) + " MB");

            r = st.executeQuery("SELECT pg_size_pretty(pg_database_size(current_database()))");
            r.next();
            System.out.println("整库大小(含探测数据): " + r.getString(1));

            double perRow = (double) bytes / rows;
            System.out.printf("每行含索引摊销: %.1f 字节%n", perRow);
            System.out.printf("推演 240 万行（每月一次 20 万 × 12 月）: %.0f MB%n", perRow * 2_400_000 / 1048576);
            System.out.printf("推演 120 万行（6 个月归档窗口）: %.0f MB%n", perRow * 1_200_000 / 1048576);
        }
    }
}