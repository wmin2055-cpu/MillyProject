package com.mailops.demo.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 收件人集合构建（架构方案 阶段③ + 4.4，对应 M2）。
 *
 * 口径（与架构方案附录 D 实测结论一致）：
 * - 集合 = 分类并集 ∪ 单人添加 − (退订 ∪ 内部账号 ∪ 近7天已收)
 * - 排除条件用 WHERE 的逻辑与，**禁止算术相减**（退订与内部账号重叠时会扣两次，实测差 100 人）
 * - 单人添加优先于"近7天已收"，但不优先于退订与内部账号
 * - total = INSERT 后真实明细行数，误差 0 行（M2-AC1）
 * - 唯一索引 (batch_id, user_id, created_month) 保证同批不重复（M6-AC1）
 *
 * 数据源：当前为 demo_users 演示表。二期上线前需换客户用户中心只读库，
 * 换数据源只改 {@link #DATA_SOURCE} 与 {@link #segmentCondition} 两处。
 *
 * M2-AC7：本类所有读/写 {@link #DATA_SOURCE} 的入口都先过 {@link DemoSourcePolicy#assertAllowed}，
 * 未显式开启演示数据源（默认关闭）时直接 422，不产生批次、不算出人数。
 */
@Service
public class CollectionService {

    private static final Logger log = LoggerFactory.getLogger(CollectionService.class);

    /** 收件人来源表。M2-AC7：生产配置指向 demo_users 时必须显式拒绝——见 {@link #assertNotDemoSource} */
    private static final String DATA_SOURCE = DemoSourcePolicy.DEMO_TABLE;

    /** 分类维度 → 用户表字段。7 个预置分类只涉及这三个维度，不做自定义表达式 */
    private static final Map<String, String> DIM_COLUMN = Map.of(
            "积分剩余量", "u.credits::numeric",
            "最近登录时间", "FLOOR(EXTRACT(EPOCH FROM (now() - u.last_login)) / 86400)::numeric",
            "付费状态", "u.paid_amount"
    );

    private final JdbcTemplate jdbc;
    private final DemoSourcePolicy demoPolicy;

    public CollectionService(JdbcTemplate jdbc, DemoSourcePolicy demoPolicy) {
        this.jdbc = jdbc;
        this.demoPolicy = demoPolicy;
    }

    /**
     * 构建某批次的收件人集合，并分配分片。调用方保证已校验分区存在。
     *
     * @return 真实明细行数
     */
    public long build(long batchId, List<String> segments, List<Map<String, Object>> pickedUsers,
                      boolean excludeUnsubscribed, boolean excludeInternal, boolean excludeRecent7d,
                      int sliceSize) {
        // M2-AC7：未显式开启演示数据源 → 422，不产生批次
        demoPolicy.assertAllowed("提交群发");
        List<String> segs = segments == null ? List.of() : segments;
        List<Map<String, Object>> picked = pickedUsers == null ? List.of() : pickedUsers;
        if (segs.isEmpty() && picked.isEmpty()) {
            throw ApiException.invalid(List.of("请至少选择一个分类或添加单人"));
        }

        LocalDate month = currentMonth();
        assertPartitionExists(month);

        // 分类条件（并集）
        List<String> ors = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        for (String segId : segs) {
            String cond = segmentCondition(segId, args);
            if (cond != null) ors.add("(" + cond + ")");
        }

        // 单人条件（并集，按 id+email 双重校验；不存在的用户自然不匹配）
        for (Map<String, Object> p : picked) {
            Object id = p.get("id");
            Object email = p.get("email");
            if (id == null || email == null) continue;
            long uid;
            try {
                uid = Long.parseLong(id.toString().trim());
            } catch (NumberFormatException e) {
                continue;
            }
            if (email.toString().isBlank()) continue;
            ors.add("(u.id = ? AND u.email = ?)");
            args.add(uid);
            args.add(email.toString().trim());
        }
        if (ors.isEmpty()) {
            throw ApiException.invalid(List.of("所选分类下没有可投递用户"));
        }

        StringBuilder sql = new StringBuilder();
        sql.append("INSERT INTO mail_recipient (created_month, batch_id, user_id, email, status) ");
        sql.append("SELECT ?::date, ?, u.id, u.email, 'pending' FROM ").append(DATA_SOURCE).append(" u ");
        sql.append("WHERE ").append(whereClause(ors, picked, excludeUnsubscribed, excludeInternal, excludeRecent7d));
        sql.append(" ON CONFLICT (batch_id, user_id, created_month) DO NOTHING");

        List<Object> full = new ArrayList<>();
        full.add(java.sql.Date.valueOf(month));
        full.add(batchId);
        full.addAll(args);

        int inserted = jdbc.update(sql.toString(), full.toArray());

        if (inserted > 0) {
            assignSlices(batchId, month, Math.max(1, sliceSize));
        }

        // 回填 total（真实行数）与分片数
        long realTotal = jdbc.queryForObject(
            "SELECT count(*) FROM mail_recipient WHERE batch_id = ?", Long.class, batchId);
        jdbc.update(
            "UPDATE mail_batch SET total = ?, build_status = 'done', " +
            "       slice_cnt = (SELECT count(*) FROM mail_batch_slice WHERE batch_id = ?) " +
            " WHERE id = ?",
            realTotal, batchId, batchId);

        log.info("批次 {} 集合构建完成：{} 人（分类 {} 个 / 单人 {} 个）", batchId, realTotal, segs.size(), picked.size());
        return realTotal;
    }

    /** 单人 id 列表内联（值都来自 Long 解析结果，不存在注入面）；无单人返回 null */
    private static String pickedIdsSql(List<Map<String, Object>> picked) {
        if (picked == null || picked.isEmpty()) return null;
        List<String> ids = new ArrayList<>();
        for (Map<String, Object> p : picked) {
            Object id = p.get("id");
            if (id == null) continue;
            try {
                ids.add(String.valueOf(Long.parseLong(id.toString().trim())));
            } catch (NumberFormatException ignored) {
            }
        }
        return ids.isEmpty() ? null : String.join(",", ids);
    }

    /**
     * 单个分类的匹配条件。op 取值 gte / range / fixed，与 segment_def 一致。
     * 分类型必须能在 SQL 层表达，不做比例估算（M2-AC1）。
     */
    private String segmentCondition(String segId, List<Object> args) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT dim, op, min_val, max_val, name FROM segment_def WHERE id = ?", segId);
        if (rows.isEmpty()) {
            throw ApiException.invalid(List.of("分类不存在：" + segId));
        }
        Map<String, Object> def = rows.get(0);
        String dim = (String) def.get("dim");
        String op = (String) def.get("op");
        String col = DIM_COLUMN.get(dim);
        if (col == null || op == null) {
            throw ApiException.invalid(List.of("分类「" + def.get("name") + "」维度未实现：" + dim));
        }

        Integer min = intOrNull(def.get("min_val"));
        Integer max = intOrNull(def.get("max_val"));

        return switch (op) {
            case "gte" -> {
                if (min == null) throw ApiException.invalid(List.of("分类「" + def.get("name") + "」缺下限"));
                args.add(min);
                yield col + " >= ?";
            }
            case "range" -> {
                if (min == null || max == null) {
                    throw ApiException.invalid(List.of("分类「" + def.get("name") + "」区间不完整"));
                }
                args.add(min);
                args.add(max);
                yield col + " BETWEEN ? AND ?";
            }
            case "fixed" -> {
                // 唯一的 fixed 分类是"已注册未付费用户"：付费金额为 0
                yield "COALESCE(u.paid_amount, 0) = 0";
            }
            default -> throw ApiException.invalid(List.of("分类 op 非法：" + op));
        };
    }

    /**
     * 分片分配（架构方案 4.4）：每 sliceSize 条一片，分片是断点续传最小单元。
     * 先建分片行，再按 id 顺序回填 slice_id。
     *
     * 注意：PG 不允许窗口函数与 GROUP BY 同层，也不能在 UPDATE 的 SET 里用窗口函数，
     * 所以先用子查询算好 id→seq 映射，再据此聚合/回填。
     */
    void assignSlices(long batchId, LocalDate month, int sliceSize) {
        jdbc.update("DELETE FROM mail_batch_slice WHERE batch_id = ?", batchId);

        // 1) 按明细 id 顺序算出每条明细落在第几片（row_number 不能和 GROUP BY 同层）
        jdbc.update(
            "WITH ranked AS (" +
            "  SELECT id, created_month, " +
            "         ((row_number() OVER (ORDER BY id) - 1) / ? + 1) AS seq " +
            "  FROM mail_recipient WHERE batch_id = ?" +
            ") " +
            "INSERT INTO mail_batch_slice (batch_id, slice_seq, total, ok_cnt, fail_cnt, status) " +
            "SELECT ?, seq, count(*), 0, 0, 'pending' FROM ranked GROUP BY seq ORDER BY seq",
            sliceSize, batchId, batchId);

        // 2) 明细回填 slice_id（按 id + 分区键关联，分区表必须带 created_month）
        jdbc.update(
            "WITH ranked AS (" +
            "  SELECT id, created_month, " +
            "         ((row_number() OVER (ORDER BY id) - 1) / ? + 1) AS seq " +
            "  FROM mail_recipient WHERE batch_id = ?" +
            ") " +
            "UPDATE mail_recipient r SET slice_id = s.id " +
            "FROM ranked k JOIN mail_batch_slice s ON s.batch_id = ? AND s.slice_seq = k.seq " +
            "WHERE r.id = k.id AND r.created_month = k.created_month",
            sliceSize, batchId, batchId);
    }

    /**
     * 真实人数估算（S1-AC1 / M2-AC1 前置）：与 build 同一套条件，SELECT count(*) 代替 INSERT。
     * 供"提交前二次确认"与前端人数展示使用，误差 0 行。
     */
    public long estimate(List<String> segments, List<Map<String, Object>> pickedUsers,
                         boolean excludeUnsubscribed, boolean excludeInternal, boolean excludeRecent7d) {
        // M2-AC7：估算与提交同口径，未开启演示数据源同样拒绝（否则前端能算出人数却提交失败，口径割裂）
        demoPolicy.assertAllowed("人数估算");
        List<String> segs = segments == null ? List.of() : segments;
        List<Map<String, Object>> picked = pickedUsers == null ? List.of() : pickedUsers;
        if (segs.isEmpty() && picked.isEmpty()) return 0;

        List<String> ors = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        for (String segId : segs) {
            String cond = segmentCondition(segId, args);
            if (cond != null) ors.add("(" + cond + ")");
        }
        for (Map<String, Object> p : picked) {
            Object id = p.get("id");
            Object email = p.get("email");
            if (id == null || email == null) continue;
            long uid;
            try {
                uid = Long.parseLong(id.toString().trim());
            } catch (NumberFormatException e) {
                continue;
            }
            if (email.toString().isBlank()) continue;
            ors.add("(u.id = ? AND u.email = ?)");
            args.add(uid);
            args.add(email.toString().trim());
        }
        if (ors.isEmpty()) return 0;

        String sql = "SELECT count(*) FROM " + DATA_SOURCE + " u WHERE "
                + whereClause(ors, picked, excludeUnsubscribed, excludeInternal, excludeRecent7d);
        Long n = jdbc.queryForObject(sql, Long.class, args.toArray());
        return n == null ? 0 : n;
    }

    /** 圈选 WHERE 子句（含排除条件）。build 与 estimate 共用，保证口径一致 */
    private String whereClause(List<String> ors, List<Map<String, Object>> picked,
                               boolean excludeUnsubscribed, boolean excludeInternal, boolean excludeRecent7d) {
        StringBuilder sql = new StringBuilder();
        sql.append("(").append(String.join(" OR ", ors)).append(")");
        if (excludeUnsubscribed) sql.append(" AND u.unsubscribed = FALSE");
        if (excludeInternal) sql.append(" AND u.is_internal = FALSE");
        if (excludeRecent7d) {
            // 单人添加优先于"近7天已收"（M2-4 口径）：单人命中的人不被 recent7d 排除
            String pickedIds = pickedIdsSql(picked);
            if (pickedIds == null) {
                sql.append(" AND NOT EXISTS (SELECT 1 FROM mail_recipient r " +
                           "     WHERE r.user_id = u.id AND r.status = 'sent' " +
                           "       AND r.sent_at >= now() - interval '7 days')");
            } else {
                sql.append(" AND (u.id IN (").append(pickedIds).append(") OR NOT EXISTS (" +
                           "     SELECT 1 FROM mail_recipient r " +
                           "      WHERE r.user_id = u.id AND r.status = 'sent' " +
                           "        AND r.sent_at >= now() - interval '7 days'))");
            }
        }
        return sql.toString();
    }

    /** 分类人数重算（S1）：按 segment_def 当前阈值真实统计，写入 segment_stats，失败不静默 */
    public int recomputeSegmentStats() {
        // M2-AC7：重算会读演示表，同样受开关约束
        demoPolicy.assertAllowed("分类人数重算");
        List<Map<String, Object>> defs = jdbc.queryForList(
            "SELECT id, dim, op, min_val, max_val FROM segment_def");
        int n = 0;
        for (Map<String, Object> def : defs) {
            String segId = (String) def.get("id");
            List<Object> args = new ArrayList<>();
            String cond = segmentCondition(segId, args);
            if (cond == null) continue;
            Long cnt = jdbc.queryForObject(
                "SELECT count(*) FROM " + DATA_SOURCE + " u WHERE " + cond, Long.class, args.toArray());
            jdbc.update(
                "INSERT INTO segment_stats (segment_id, cnt, computed_at) VALUES (?, ?, now()) " +
                "ON CONFLICT (segment_id) DO UPDATE SET cnt = EXCLUDED.cnt, computed_at = now()",
                segId, cnt == null ? 0 : cnt);
            n++;
        }
        return n;
    }

    /** M9-AC2：提交前校验目标月份分区存在，不存在则拒绝提交 */
    public void assertPartitionExists(LocalDate month) {
        String partition = "mail_recipient_" + month.format(DateTimeFormatter.ofPattern("yyyy_MM"));
        Integer exists = jdbc.queryForObject(
            "SELECT count(*) FROM pg_class WHERE relname = ? AND relkind = 'r'", Integer.class, partition);
        if (exists == null || exists == 0) {
            throw ApiException.invalid(List.of(
                "目标月份分区 " + partition + " 不存在，请联系运维预建后再提交（M9-AC2）"));
        }
    }

    /**
     * M2-AC7 判定入口，保留给调用方在"产生任何副作用之前"先拦截（不产生批次、不落库）。
     *
     * 判定规则与 {@link DemoSourcePolicy} 一致：仅当数据源确为演示表时才需要开关放行；
     * 若将来 {@link #DATA_SOURCE} 换成用户中心只读库，本方法天然不再拦截。
     */
    public void assertNotDemoSource() {
        if (DemoSourcePolicy.DEMO_TABLE.equals(DATA_SOURCE)) {
            demoPolicy.assertAllowed("提交群发");
        }
    }

    /** 当前数据源是否演示表（供 /api/health 展示与部署核查） */
    public boolean isDemoSource() {
        return DemoSourcePolicy.DEMO_TABLE.equals(DATA_SOURCE);
    }

    private static LocalDate currentMonth() {
        return LocalDate.now().withDayOfMonth(1);
    }

    private static Integer intOrNull(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.intValue();
        try {
            return (int) Double.parseDouble(o.toString());
        } catch (Exception e) {
            return null;
        }
    }
}
