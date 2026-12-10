package com.mailops.demo.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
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
 *
 * 事务边界（评审 B-4）：任务只能在主事务 **提交后** 交给本类（调用方用
 * {@code TransactionSynchronization.afterCommit}）。任务参数可以来自内存快照（首次提交），
 * 也可以只带 batchId 从库里重读（定时促销、重新构建）——后者天然安全，
 * 因为读到的一定是已提交的行。
 *
 * 回写纪律（评审 B-4 第二半）：任何回写都必须检查影响行数。命中 0 行意味着
 * "批次行不可见/不存在"，必须当错误抛出来并记日志，**不能静默**——
 * 之前的缺陷正是 UPDATE 命中 0 行、批次永久停在 building。
 */
@Service
public class BuildExecutor {

    private static final Logger log = LoggerFactory.getLogger(BuildExecutor.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final CollectionService collectionService;
    private final JdbcTemplate jdbc;
    private final ThreadPoolExecutor pool;

    /**
     * afterCommit 显式信号。
     *
     * 为什么需要它：Spring 在 `afterCommit` 回调里 `isActualTransactionActive()` 仍返回 true
     * （事务资源要等整条同步回调链跑完才清理），只看那个标志会把合法的 afterCommit 提交
     * 误判成"事务内提交"。用 ThreadLocal 显式声明"我在 afterCommit 里"，既保住防线又不误伤。
     */
    private static final ThreadLocal<Boolean> IN_AFTER_COMMIT = ThreadLocal.withInitial(() -> false);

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
                            boolean excludeRecent7d, int sliceSize) {}

    /**
     * 提交构建任务。队列满时抛 429。
     * 批次此时是 status=sending|scheduled + build_status=building|pending，total=0。
     *
     * **不得在事务内调用**：构建线程用另一条连接，看不到未提交的 mail_batch 行，
     * assignSlices 写 mail_batch_slice 会撞 mail_batch_slice_batch_id_fkey 外键违约。
     *
     * 注意：`isActualTransactionActive()` 在 `afterCommit` 回调里**仍然是 true**
     * （Spring 要等整个同步回调栈跑完才清理资源），所以不能只靠它判断。
     * 事务真正提交后的提交请走 {@link #submitAfterCommit}，它用显式信号放行；
     * 直接调本方法会抛错，防止以后有人不小心把 submit 接回事务内。
     */
    public void submit(BuildTask task) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive()
                && !IN_AFTER_COMMIT.get()) {
            throw new IllegalStateException(
                "构建任务提交时仍有未提交事务（batchId=" + task.batchId() + "）："
                + "必须在 afterCommit 之后提交，否则构建线程读不到批次行（评审 B-4）");
        }
        enqueue(task);
    }

    /** 供 afterCommit 回调使用的入口：显式声明"此刻事务已提交"。 */
    public void submitAfterCommit(BuildTask task) {
        IN_AFTER_COMMIT.set(true);
        try {
            enqueue(task);
        } finally {
            IN_AFTER_COMMIT.remove();
        }
    }

    private void enqueue(BuildTask task) {
        try {
            pool.execute(() -> run(task));
        } catch (RejectedExecutionException e) {
            throw ApiException.rateLimited("构建队列已满，请稍后重试");
        }
    }

    /**
     * 按库里已有配置重建（定时促销 / 人工"重新构建"）：只带 batchId，参数从 mail_batch 读回。
     * 相比内存快照更稳，因为它读到的一定是已提交数据。
     */
    public void submitFromDb(long batchId) {
        submit(new BuildTask(batchId, null, null, false, 0));
    }

    private void run(BuildTask task) {
        long start = System.currentTimeMillis();
        try {
            BuildTask effective = task.segments() == null && task.pickedUsers() == null
                    ? loadFromDb(task.batchId()) : task;
            // 存在性自检：批次行读不到就明确报错，不要带着"隐身批次"继续往下写
            if (!batchExists(task.batchId())) {
                throw new IllegalStateException("批次行不存在（batchId=" + task.batchId()
                        + "）：构建任务在事务提交前就被执行，或批次已被删除");
            }
            long total = collectionService.build(effective.batchId(), effective.segments(),
                    effective.pickedUsers(), effective.excludeRecent7d(), effective.sliceSize());
            log.info("批次 {} 构建完成：{} 人，耗时 {} ms",
                    task.batchId(), total, System.currentTimeMillis() - start);
        } catch (Exception e) {
            log.error("批次 {} 构建失败", task.batchId(), e);
            markBuildFailed(task.batchId(), e);
        }
    }

    /**
     * 构建失败回写。命中 0 行 = 回写本身也失败 → 抛出来并 error 级日志（评审 B-4：不得静默）。
     *
     * @return 是否成功回写
     */
    boolean markBuildFailed(long batchId, Exception e) {
        try {
            int n = jdbc.update(
                "UPDATE mail_batch SET build_status = 'failed', last_error = ?, " +
                "       status = CASE WHEN status = 'sending' THEN 'failed' ELSE status END, " +
                "       finished_at = COALESCE(finished_at, now()) WHERE id = ?",
                truncate(String.valueOf(e.getMessage()), 255), batchId);
            if (n == 0) {
                log.error("批次 {} 构建失败状态回写命中 0 行（批次行不可见或已删除）——"
                        + "该批次会停在 build_status=building，需人工处理或用 /rebuild 恢复", batchId);
                return false;
            }
            return true;
        } catch (Exception inner) {
            log.error("批次 {} 构建失败状态回写抛异常——批次会停在 building，需人工处理", batchId, inner);
            return false;
        }
    }

    private boolean batchExists(long batchId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM mail_batch WHERE id = ?", Integer.class, batchId);
        return n != null && n > 0;
    }

    /** 从库里读回构建参数（定时促销 / 重新构建用） */
    @SuppressWarnings("unchecked")
    BuildTask loadFromDb(long batchId) {
        Map<String, Object> row = jdbc.queryForMap(
            "SELECT COALESCE(segments::text,'[]') AS segments, " +
            "       COALESCE(picked_users::text,'[]') AS picked, " +
            "       COALESCE(exclude_rules::text,'{}') AS excl, slice_size FROM mail_batch WHERE id = ?",
            batchId);
        List<String> segs = new java.util.ArrayList<>();
        List<Map<String, Object>> picked = new java.util.ArrayList<>();
        boolean recent7d = false;
        try {
            for (Object o : (List<Object>) JSON.readValue((String) row.get("segments"), List.class)) {
                segs.add(String.valueOf(o));
            }
            for (Object o : (List<Object>) JSON.readValue((String) row.get("picked"), List.class)) {
                if (o instanceof Map<?, ?> m) picked.add((Map<String, Object>) m);
            }
            Object excl = JSON.readValue((String) row.get("excl"), Map.class);
            if (excl instanceof Map<?, ?> m) recent7d = Boolean.TRUE.equals(m.get("recent7d"));
        } catch (Exception e) {
            log.warn("批次 {} 的构建参数解析失败，按空参数处理：{}", batchId, e.getMessage());
        }
        int sliceSize = row.get("slice_size") == null ? 5000 : ((Number) row.get("slice_size")).intValue();
        return new BuildTask(batchId, segs, picked, recent7d, sliceSize);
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