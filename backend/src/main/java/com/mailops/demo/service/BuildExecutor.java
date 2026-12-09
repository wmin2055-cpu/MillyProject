package com.mailops.demo.service;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 集合构建异步执行（架构方案 阶段③，M2-AC5/AC6）。
 *
 * 提交接口同步只做"落批次 + 建限速门"，集合构建放后台：
 * 10 万人提交 P95 ≤ 2 秒，构建 5 分钟内完成。
 *
 * 资源取舍：单进程固定 1 个构建线程（2 核机同时跑多个 20 万行 INSERT 会互相拖慢），
 * 队列长度 100，满了直接拒绝（返回 429），不无限堆任务。
 */
@Service
public class BuildExecutor {

    private static final Logger log = LoggerFactory.getLogger(BuildExecutor.class);

    private final CollectionService collectionService;
    private final JdbcTemplate jdbc;
    private final ThreadPoolExecutor pool;

    public BuildExecutor(CollectionService collectionService, JdbcTemplate jdbc) {
        this.collectionService = collectionService;
        this.jdbc = jdbc;
        AtomicInteger seq = new AtomicInteger();
        this.pool = new ThreadPoolExecutor(
                1, 1, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(100),
                r -> {
                    Thread t = new Thread(r, "mail-collection-builder-" + seq.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    /** 批次构建任务参数（提交时快照，避免运营中途改阈值影响已提交批次） */
    public record BuildTask(long batchId, List<String> segments, List<Map<String, Object>> pickedUsers,
                            boolean excludeUnsubscribed, boolean excludeInternal, boolean excludeRecent7d,
                            int sliceSize) {}

    /**
     * 提交构建任务。队列满时抛 429。
     * 批次此时是 status=sending + build_status=building，total=0。
     */
    public void submit(BuildTask task) {
        try {
            pool.execute(() -> run(task));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            throw ApiException.rateLimited("构建队列已满，请稍后重试");
        }
    }

    private void run(BuildTask task) {
        long start = System.currentTimeMillis();
        try {
            long total = collectionService.build(task.batchId(), task.segments(), task.pickedUsers(),
                    task.excludeUnsubscribed(), task.excludeInternal(), task.excludeRecent7d(),
                    task.sliceSize());
            log.info("批次 {} 构建完成：{} 人，耗时 {} ms",
                    task.batchId(), total, System.currentTimeMillis() - start);
        } catch (Exception e) {
            log.error("批次 {} 构建失败", task.batchId(), e);
            try {
                jdbc.update(
                    "UPDATE mail_batch SET build_status = 'failed', last_error = ?, " +
                    "       status = CASE WHEN status = 'sending' THEN 'failed' ELSE status END, " +
                    "       finished_at = COALESCE(finished_at, now()) WHERE id = ?",
                    truncate(String.valueOf(e.getMessage()), 255), task.batchId());
            } catch (Exception inner) {
                log.error("批次 {} 构建失败状态回写也失败", task.batchId(), inner);
            }
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    @PreDestroy
    public void shutdown() {
        pool.shutdown();
        try {
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                pool.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pool.shutdownNow();
        }
    }
}