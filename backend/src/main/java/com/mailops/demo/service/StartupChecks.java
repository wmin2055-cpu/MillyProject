package com.mailops.demo.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 启动自检（评审 B-7 的配套动作 + 迁移齐备性检查）。
 *
 * 做两件事：
 *
 * ① **迁移齐备性 fail-fast**（本次补）：`mailops_fe_big` 这个老库缺 005 时应用照样能启动，
 *    之后每一次提交都 500（`column "build_attempts" does not exist` / `relation
 *    "mail_batch_no_seq" does not exist`），运维看到的是"服务已启动、但一点就崩"。
 *    这比启动失败更难排查，所以这里在启动阶段就把必需列/表点名报错并**终止启动**。
 *
 * ② 批次号计数器与历史数据对齐：迁移 005 的初始化只在执行那一刻看历史数据。
 *    之后若有人手工导入历史批次、或从备份恢复，计数器会落后于历史最大序号，
 *    第一次分配就可能撞号（虽有自增重试兜底，但会慢）。这里每次启动做一次幂等对齐。
 *
 * 注意：① 失败必须抛异常终止启动，② 失败只记 warn（计数器缺失由迁移补，不该阻断启动
 * ——但①已经把"表缺失"拦在前面了，所以到达②时表一定存在）。
 */
@Component
public class StartupChecks implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(StartupChecks.class);

    private final BatchNumberAllocator allocator;
    private final JdbcTemplate jdbc;

    /** 依赖 005 迁移的必需结构：缺任何一个都会让提交/调度 500 */
    private static final Map<String, String> REQUIRED_COLUMNS = Map.of(
        "mail_batch.build_started_at", "005 迁移未执行：ALTER TABLE mail_batch ADD COLUMN build_started_at",
        "mail_batch.build_attempts", "005 迁移未执行：ALTER TABLE mail_batch ADD COLUMN build_attempts");
    private static final List<String> REQUIRED_TABLES = List.of("mail_batch_no_seq", "mail_submit_idem");

    public StartupChecks(BatchNumberAllocator allocator, JdbcTemplate jdbc) {
        this.allocator = allocator;
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        verifySchema();

        try {
            int seq = allocator.syncWithExisting();
            log.info("批次号计数器已与历史数据对齐：今日当前最大序号 {}", seq);
        } catch (Exception e) {
            log.warn("批次号计数器自检失败（不影响启动；首次分配时会自动重试）：{}", e.getMessage());
        }
    }

    /**
     * 检查 005 迁移的产物是否齐备，缺失则抛异常终止启动。
     *
     * 为什么是 fail-fast 而不是只 warn：缺这些结构时服务"能启动但每个提交都 500"，
     * 运维无法从启动日志看出问题，只会在业务操作时反复踩坑。启动即失败最省排查成本。
     */
    void verifySchema() {
        List<String> missing = new ArrayList<>();

        for (Map.Entry<String, String> e : REQUIRED_COLUMNS.entrySet()) {
            String[] parts = e.getKey().split("\\.");
            Integer n = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.columns " +
                "WHERE table_name = ? AND column_name = ?", Integer.class, parts[0], parts[1]);
            if (n == null || n == 0) missing.add(e.getKey() + "（" + e.getValue() + "）");
        }

        for (String table : REQUIRED_TABLES) {
            Integer n = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.tables WHERE table_name = ?",
                Integer.class, table);
            if (n == null || n == 0) {
                missing.add("表 " + table + "（未执行 backend/sql/migration/005_phase2_sched_idem.sql）");
            }
        }

        if (!missing.isEmpty()) {
            throw new IllegalStateException(
                "数据库结构不完整，拒绝启动。缺以下 005 迁移产物：\n  - " + String.join("\n  - ", missing) +
                "\n修复：按 docs/运维手册 4.3 顺序执行 backend/sql/migration/005_phase2_sched_idem.sql 后重启。");
        }
        log.info("数据库结构自检通过：005 迁移产物齐备（build_started_at / build_attempts / "
                + String.join(" / ", REQUIRED_TABLES) + "）");
    }
}