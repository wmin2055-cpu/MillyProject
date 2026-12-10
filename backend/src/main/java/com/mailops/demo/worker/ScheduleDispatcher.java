package com.mailops.demo.worker;

import com.mailops.demo.service.BuildExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 定时发送调度器（评审 B-5，S7-AC1）。
 *
 * 缺陷背景：`scheduleType=scheduled` 的批次只会落库成 status='scheduled' + build_status='pending'，
 * 全仓库**没有任何消费者**把它推进到 sending。实测把 scheduledAt 设为过去时间等 25 分钟，
 * 状态一动不动，`build_status` 仍是 pending —— 需求里的"定时发送"是个假入口。
 *
 * 本类补上这个消费者，每一轮做三件事（各自独立，任一失败不影响其它）：
 *   ① 到点推进：status='scheduled' AND scheduled_at <= now() → status='sending'
 *      （用条件 UPDATE ... WHERE status='scheduled' 保证多实例下只有一个生效）
 *   ② 推进后启动构建：只带 batchId，参数从 mail_batch 读回（读到的一定是已提交数据）
 *   ③ 僵尸批次兜底：build_status='building' 且 build_started_at 超时 → 重新构建或置 failed
 *
 * 为什么构建要在状态推进之后才提交：BuildExecutor 有防御，事务内提交会抛错；
 * 这里是独立调度线程、没有外层事务，天然满足。
 */
@Component
public class ScheduleDispatcher {

    private static final Logger log = LoggerFactory.getLogger(ScheduleDispatcher.class);

    private final JdbcTemplate jdbc;
    private final BuildExecutor buildExecutor;

    private final boolean enabled;
    private final int zombieTimeoutSeconds;
    private final int zombieMaxAttempts;

    public ScheduleDispatcher(JdbcTemplate jdbc, BuildExecutor buildExecutor,
                              @Value("${scheduler.enabled:true}") boolean enabled,
                              @Value("${build.zombie.timeout-seconds:600}") int zombieTimeoutSeconds,
                              @Value("${build.zombie.max-attempts:3}") int zombieMaxAttempts) {
        this.jdbc = jdbc;
        this.buildExecutor = buildExecutor;
        this.enabled = enabled;
        this.zombieTimeoutSeconds = Math.max(60, zombieTimeoutSeconds);
        this.zombieMaxAttempts = Math.max(1, zombieMaxAttempts);
    }

    @Scheduled(fixedDelayString = "${scheduler.tick-ms:10000}", initialDelay = 3000)
    public void tick() {
        if (!enabled) return;
        try {
            int promoted = promoteDue();
            if (promoted > 0) log.info("定时批次到点推进：{} 个", promoted);
        } catch (Exception e) {
            log.error("定时批次推进失败（下一轮继续）", e);
        }
        try {
            int swept = sweepZombies();
            if (swept > 0) log.warn("僵尸构建兜底：处理 {} 个批次", swept);
        } catch (Exception e) {
            log.error("僵尸构建兜底失败（下一轮继续）", e);
        }
    }

    /**
     * 到点推进 scheduled → sending，并为推进成功的批次启动构建。
     *
     * 条件 UPDATE 是并发正确的关键：多实例同时扫到同一批时，
     * 只有一个实例的 UPDATE 会命中（status 已不再是 scheduled），其余命中 0 行直接跳过，
     * 不会出现两个实例各建一次收件人集合（那会因为唯一索引去重而"看起来正常"，但分片会重复）。
     *
     * @return 推进成功的批次数
     */
    int promoteDue() {
        List<Map<String, Object>> due = jdbc.queryForList(
            "SELECT id, batch_no, build_status FROM mail_batch " +
            "WHERE status = 'scheduled' AND scheduled_at IS NOT NULL AND scheduled_at <= now() " +
            "ORDER BY scheduled_at ASC LIMIT 20");

        int promoted = 0;
        for (Map<String, Object> row : due) {
            long batchId = ((Number) row.get("id")).longValue();
            String batchNo = String.valueOf(row.get("batch_no"));
            String buildStatus = row.get("build_status") == null ? null : String.valueOf(row.get("build_status"));

            int n = jdbc.update(
                "UPDATE mail_batch SET status = 'sending', started_at = COALESCE(started_at, now()), " +
                "       build_status = 'building', build_started_at = now(), build_attempts = build_attempts + 1 " +
                " WHERE id = ? AND status = 'scheduled'", batchId);
            if (n == 0) {
                // 被别的实例/人工取消抢先了，跳过
                continue;
            }
            promoted++;

            // 已构建过的批次（复用/重试）不必重建，直接让 Worker 接手
            if ("done".equals(buildStatus)) {
                jdbc.update("UPDATE mail_batch SET build_status = 'done' WHERE id = ?", batchId);
                log.info("定时批次 {} 到点开始发送（明细已构建，跳过重建）", batchNo);
                continue;
            }
            try {
                buildExecutor.submitFromDb(batchId);
                log.info("定时批次 {} 到点开始发送（集合构建已提交）", batchNo);
            } catch (Exception e) {
                // 调度线程里不能把异常抛给调用方，明确把批次标失败，让运营看得到
                log.error("定时批次 {} 构建任务提交失败", batchNo, e);
                jdbc.update(
                    "UPDATE mail_batch SET build_status = 'failed', status = 'failed', " +
                    "       last_error = ?, finished_at = COALESCE(finished_at, now()) WHERE id = ?",
                    "定时批次构建任务提交失败：" + e.getMessage(), batchId);
            }
        }
        return promoted;
    }

    /**
     * 僵尸构建兜底（评审 B-4 的兜底半边）。
     *
     * 判定：build_status='building' 且 build_started_at（缺失则退回 created_at）早于 now()-timeout。
     * 处理：还有重试额度 → 重新提交构建（同步 build_attempts+1）；额度用尽 → 明确置 failed 并写原因。
     * 无论如何都不让批次永久停在 building。
     *
     * @return 本轮处理的批次数
     */
    int sweepZombies() {
        List<Map<String, Object>> zombies = jdbc.queryForList(
            "SELECT id, batch_no, build_attempts FROM mail_batch " +
            "WHERE build_status = 'building' " +
            "  AND COALESCE(build_started_at, created_at) < now() - (? || ' seconds')::interval " +
            "ORDER BY COALESCE(build_started_at, created_at) ASC LIMIT 20", zombieTimeoutSeconds);

        int handled = 0;
        for (Map<String, Object> row : zombies) {
            long batchId = ((Number) row.get("id")).longValue();
            String batchNo = String.valueOf(row.get("batch_no"));
            int attempts = row.get("build_attempts") == null ? 0 : ((Number) row.get("build_attempts")).intValue();
            handled++;

            if (attempts >= zombieMaxAttempts) {
                int n = jdbc.update(
                    "UPDATE mail_batch SET build_status = 'failed', last_error = ?, " +
                    "       status = CASE WHEN status IN ('sending','scheduled') THEN 'failed' ELSE status END, " +
                    "       finished_at = COALESCE(finished_at, now()) " +
                    " WHERE id = ? AND build_status = 'building'",
                    "构建超时 " + zombieTimeoutSeconds + " 秒，已重试 " + attempts + " 次仍失败（僵尸批次兜底）",
                    batchId);
                if (n > 0) log.error("批次 {} 构建僵尸且重试额度用尽，已置 failed", batchNo);
                continue;
            }

            int n = jdbc.update(
                "UPDATE mail_batch SET build_started_at = now(), build_attempts = build_attempts + 1, " +
                "       build_status = 'building' " +
                " WHERE id = ? AND build_status = 'building'", batchId);
            if (n == 0) continue;
            try {
                buildExecutor.submitFromDb(batchId);
                log.warn("批次 {} 构建超时，已重新提交构建（第 {} 次）", batchNo, attempts + 1);
            } catch (Exception e) {
                log.error("批次 {} 僵尸重建提交失败，置 failed", batchNo, e);
                jdbc.update(
                    "UPDATE mail_batch SET build_status = 'failed', last_error = ? WHERE id = ?",
                    "僵尸批次重建提交失败：" + e.getMessage(), batchId);
            }
        }
        return handled;
    }
}