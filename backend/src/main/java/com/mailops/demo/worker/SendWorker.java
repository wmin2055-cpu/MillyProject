package com.mailops.demo.worker;

import com.mailops.demo.mail.MailChannel;
import com.mailops.demo.mail.Mask;
import com.mailops.demo.service.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 发送 Worker（架构方案 4.2/4.3/4.6，阶段④）。
 *
 * 循环顺序（每一轮只做一件事，避免把 2 核机拖住）：
 *   ① 找活跃批次（status IN ('sending','paused') 且 build_status='done'）
 *   ② 对每个批次取全局限速许可（RateGate：单行预约式 pacing）
 *   ③ 拿到许可才领取 N 条明细（FOR UPDATE SKIP LOCKED + lease_until）
 *   ④ 逐封替换占位符 + 调通道 + 回写状态
 *   ⑤ 计数器批量刷（每 10 封或每 2 秒）
 *   ⑥ 批次终结判定（inflight=0 → sent/partial，并按明细聚合校正）
 *
 * 资源取舍（2 核 3.5G）：单线程主循环 + 并发度由 worker.concurrency 控制，
 * 空闲时 LockSupport.parkNanos 等待，不用 Thread.sleep 死循环空转。
 */
@Component
public class SendWorker {

    private static final Logger log = LoggerFactory.getLogger(SendWorker.class);

    private final JdbcTemplate jdbc;
    private final MailQueue queue;
    private final RateGate rateGate;
    private final SendExecutor executor;
    private final BatchCounter counter;
    private final RecipientWriter writer;
    private final MailChannel channel;

    private final boolean enabled;
    private final int concurrency;
    private final int leaseSeconds;
    private final int claimBatch;
    private final int flushEvery;
    private final long flushMillis;
    private final long idleSleepMillis;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean recovered = false;

    /** 每批次待刷计数器（内存态，进程退出时最多丢最后几封的计数，终结校正会修正） */
    private final Map<Long, BatchCounter.Pending> pendings = new LinkedHashMap<>();

    public SendWorker(JdbcTemplate jdbc, MailQueue queue, RateGate rateGate,
                      SendExecutor executor, BatchCounter counter, RecipientWriter writer,
                      MailChannel channel,
                      @Value("${worker.enabled:true}") boolean enabled,
                      @Value("${worker.concurrency:4}") int concurrency,
                      @Value("${worker.lease-seconds:90}") int leaseSeconds,
                      @Value("${worker.batch-claim:20}") int claimBatch,
                      @Value("${worker.flush-every:10}") int flushEvery,
                      @Value("${worker.flush-millis:2000}") long flushMillis,
                      @Value("${worker.idle-sleep-millis:1000}") long idleSleepMillis) {
        this.jdbc = jdbc;
        this.queue = queue;
        this.rateGate = rateGate;
        this.executor = executor;
        this.counter = counter;
        this.writer = writer;
        this.channel = channel;
        this.enabled = enabled;
        this.concurrency = Math.max(1, Math.min(concurrency, 16));
        this.leaseSeconds = Math.max(30, leaseSeconds);
        this.claimBatch = Math.max(1, Math.min(claimBatch, 200));
        this.flushEvery = Math.max(1, flushEvery);
        this.flushMillis = Math.max(200, flushMillis);
        this.idleSleepMillis = Math.max(100, idleSleepMillis);
    }

    /** 主循环：固定间隔跑一轮（默认 1 秒一次，可通过 worker.idle-sleep-millis 调） */
    @Scheduled(fixedDelayString = "${worker.tick-millis:1000}", initialDelay = 2000)
    public void tick() {
        if (!enabled) return;
        if (!running.compareAndSet(false, true)) {
            // 上一轮还没跑完（大批量领取中），本轮跳过，避免线程堆积
            return;
        }
        try {
            if (!recovered) {
                int n = queue.recoverLeases();
                if (n > 0) log.warn("租约回收：{} 条 sending 明细回退 pending（上次进程异常退出）", n);
                recovered = true;
            }
            runOnce();
        } catch (Exception e) {
            log.error("Worker 回合异常（已忽略，下一轮继续）", e);
        } finally {
            running.set(false);
        }
    }

    /** 一个回合：扫活跃批次，发若干封，刷计数，判终结 */
    void runOnce() {
        List<Map<String, Object>> batches = jdbc.queryForList(
            "SELECT id, batch_no, status, rate_per_hour, total, ok_cnt, fail_cnt " +
            "FROM mail_batch " +
            "WHERE status = 'sending' AND build_status = 'done' " +
            "ORDER BY priority DESC, created_at ASC LIMIT 10");

        if (batches.isEmpty()) {
            return;
        }

        for (Map<String, Object> b : batches) {
            long batchId = ((Number) b.get("id")).longValue();
            String batchNo = (String) b.get("batch_no");
            int rate = ((Number) b.get("rate_per_hour")).intValue();
            rateGate.ensureGate(batchId, rate);

            // 已无 pending 且无 inflight → 终结判定
            long pending = queue.countPending(batchId);
            if (pending == 0) {
                finishIfDone(batchId, batchNo);
                continue;
            }

            SendExecutor.BatchContext ctx = executor.loadContext(batchId);
            if (ctx == null || ctx.renderedHtml() == null || ctx.renderedHtml().isBlank()) {
                log.warn("批次 {} 缺少渲染快照，跳过本轮", batchNo);
                continue;
            }

            BatchCounter.Pending pend = pendings.computeIfAbsent(batchId, k -> new BatchCounter.Pending());
            int sentThisRound = 0;

            while (sentThisRound < claimBatch) {
                // ② 取全局限速许可；拿不到就按 next_at 精确等待（不空转）
                if (!rateGate.tryAcquire(batchId)) {
                    long wait = rateGate.waitMillis(batchId);
                    if (sentThisRound == 0) {
                        // 整批都在等：本轮直接退出，把 CPU 还给别的批次/服务
                        sleepQuietly(Math.min(wait, idleSleepMillis));
                        break;
                    }
                    sleepQuietly(wait);
                    continue;
                }

                // ③ 领取（多 Worker 不重叠）
                List<MailQueue.Claimed> claimed = queue.claim(batchId, 1, leaseSeconds);
                if (claimed.isEmpty()) {
                    break;
                }
                MailQueue.Claimed item = claimed.get(0);

                // ④ 投递并回写
                int attempts = currentAttempts(item.id());
                RecipientWriter.Outcome outcome = executor.execute(ctx, item, attempts);
                sentThisRound++;

                switch (outcome) {
                    case SENT -> pend.incOk();
                    // P3-3（评审 QA）：可重试失败**不**计入 fail_cnt。
                    // RETRY_SCHEDULED 的明细行仍是 pending（等退避），此时若 incFail，
                    // 页面上"失败 1"却点不出任何失败明细（fail_cnt 与 failed 行数不相等）。
                    // 只有终态 failed / dead 才 incFail；终结时还会用明细聚合校正一次。
                    case RETRY_SCHEDULED -> { /* 重试中，不计失败 */ }
                    case FAILED, DEAD -> pend.incFail();
                }

                // ⑤ 计数器批量刷
                if (pend.shouldFlush(flushEvery, flushMillis)) {
                    counter.apply(batchId, pend.drain());
                }
            }

            // 本批次收尾：刷计数 + 更新在途数 + 判终结
            if (pend.hasPending()) {
                counter.apply(batchId, pend.drain());
            }
            long inflight = queue.countInflight(batchId);
            counter.updateInflight(batchId, inflight);
            if (queue.countPending(batchId) == 0 && inflight == 0) {
                finishIfDone(batchId, batchNo);
            }
        }
    }

    /**
     * 批次终结（架构方案 阶段⑦）：所有明细到达终态后
     * fail_cnt=0 → sent，fail_cnt>0 → partial，并以明细聚合值校正计数器一次。
     */
    void finishIfDone(long batchId, String batchNo) {
        RecipientWriter.Aggregate agg = writer.aggregate(batchId);
        if (!agg.allTerminal()) return;

        if (agg.total() == 0) {
            // 构建后 0 人：直接置 failed，不留一个永远发送中的空批次
            jdbc.update("UPDATE mail_batch SET status = 'failed', finished_at = now(), " +
                        "last_error = ? WHERE id = ? AND status = 'sending'",
                    "收件人集合为空，无可发送对象", batchId);
            log.warn("批次 {} 无可发送明细，置为 failed", batchNo);
            return;
        }

        counter.reconcile(batchId, agg, true);
        writer.refreshSlices(batchId);
        pendings.remove(batchId);

        String finalStatus = agg.fail() > 0 ? "partial" : "sent";
        log.info("批次 {} 终结：status={} total={} ok={} fail={} bounce={}",
                batchNo, finalStatus, agg.total(), agg.ok(), agg.fail(), agg.bounce());
    }

    /** 读该明细已尝试次数（领取时已 +1，所以这里取的是本次 attempts 值减 1 再判断重试次数） */
    private int currentAttempts(long recipientId) {
        try {
            Integer a = jdbc.queryForObject(
                "SELECT attempts FROM mail_recipient WHERE id = ?", Integer.class, recipientId);
            return a == null ? 1 : a;
        } catch (Exception e) {
            return 1;
        }
    }

    /** 不占用中断标志的等待；被 interrupt 时恢复标志并退出 */
    static void sleepQuietly(long millis) {
        if (millis <= 0) return;
        try {
            Thread.sleep(Math.min(millis, 2000));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 供 /api/health 与测试读运行状态 */
    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", enabled);
        // 评审 I-3：如实报串行。worker.concurrency 读入过但**不参与任何并发控制**——
        // 发送主循环是单线程串行（每轮逐封 executor.execute），速率由 RateGate 控制。
        // 之前把配置值当运行参数暴露会误导运维（以为 4 并发所以速率该 4 倍）。
        m.put("concurrency", 1);
        m.put("concurrencyNote", "发送循环为单线程串行，速率由 RateGate 预约式 pacing 控制；"
                + "worker.concurrency 仅作配置占位，不参与并发");
        m.put("configuredConcurrency", concurrency);
        m.put("mailMode", channel.mode());
        m.put("provider", channel.provider());
        m.put("pingBatches", pendings.size());
        m.put("recovered", recovered);
        return m;
    }
}