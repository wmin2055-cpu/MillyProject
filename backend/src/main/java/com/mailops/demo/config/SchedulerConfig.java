package com.mailops.demo.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/**
 * 定时任务调度器线程池（修复 B-5 定时批次到点后长时间不动）。
 *
 * 缺陷背景（前端 F-3 实测发现，2026-12-10）：
 * 应用只有 {@code @EnableScheduling}，没有显式配置 TaskScheduler，Spring Boot 默认
 * 使用**单线程**调度器。本工程有两个 {@code @Scheduled}：
 *
 *   ① {@code SendWorker.tick()}   —— 一轮最多领 20 封；拿不到限速许可时会
 *      {@code sleepQuietly(wait)} 精确等待（rate=1000/h 时每封约 3.6 秒），
 *      一轮最长可达 70 秒以上；
 *   ② {@code ScheduleDispatcher.tick()} —— 把到点的定时批次推进到 sending。
 *
 * 两者共用同一个线程，于是 ② 必须等 ① 跑完才轮得到。实测把 {@code scheduled_at}
 * 设成过去时间后，调度器记录「到点开始发送」竟比到点晚了 **102 秒** ——
 * 运营体感就是"到点了没发"。这不是调度器逻辑错，是线程被饿死。
 *
 * 修复：显式注册调度线程池，线程数默认 2（一个给 SendWorker，一个给调度/兜底）。
 *
 * 为什么在这里强制下限 2 而不是只写在 application.properties：
 * 外部 application.properties 会覆盖 jar 内默认值，运维若为"省内存"改成 1，
 * 饥饿问题会悄悄回来且只在定时任务上表现出来（很难联想到调度线程数）。
 * 所以这里把配置项夹到 [2, 8]，低于 2 时记 error 并按 2 运行，让问题可见但不复发。
 */
@Configuration
public class SchedulerConfig implements SchedulingConfigurer {

    private static final Logger log = LoggerFactory.getLogger(SchedulerConfig.class);

    /** 下限：至少要能同时容纳"发送轮询"与"定时调度/僵尸兜底" */
    private static final int MIN_POOL_SIZE = 2;
    /** 上限：避免误配成几十个线程白占内存（任务本身只有 2 个） */
    private static final int MAX_POOL_SIZE = 8;

    private final int configuredPoolSize;

    public SchedulerConfig(@Value("${spring.task.scheduling.pool-size:2}") int configuredPoolSize) {
        this.configuredPoolSize = configuredPoolSize;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        int size = configuredPoolSize;
        if (size < MIN_POOL_SIZE) {
            log.error("spring.task.scheduling.pool-size={} 过小，调度线程会被发送轮询饿死导致定时批次延迟；已按 {} 运行",
                    size, MIN_POOL_SIZE);
            size = MIN_POOL_SIZE;
        } else if (size > MAX_POOL_SIZE) {
            log.warn("spring.task.scheduling.pool-size={} 超过上限 {}，已按上限运行", size, MAX_POOL_SIZE);
            size = MAX_POOL_SIZE;
        }

        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(size);
        // 线程名前缀带 sched-，日志里能一眼分清"发送轮询"和"定时调度"各在哪条线程上
        scheduler.setThreadNamePrefix("sched-");
        scheduler.setDaemon(true);
        // 停机时不长时间等待正在 sleep 的发送轮询（它会在下一个 interrupt 点退出）
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        scheduler.setAwaitTerminationSeconds(5);
        scheduler.initialize();

        registrar.setTaskScheduler(scheduler);
        log.info("定时任务调度线程池已初始化：poolSize={}，线程名 sched-*", size);
    }
}
