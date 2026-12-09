package com.mailops.demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 应用入口。
 *
 * 两个进程角色（架构方案附录 A「Worker 用 profile 启动」）：
 *   java -Xmx900m -jar mailops-demo.jar                                   # API（默认，含内嵌 Worker）
 *   java -Xmx600m -jar mailops-demo.jar --spring.profiles.active=worker   # 独立 Worker
 *
 * 同一 jar 内通过 profile 区分，不拆 Maven 模块；API 侧可用 worker.enabled=false 关掉内嵌 Worker。
 */
@SpringBootApplication
@EnableScheduling
public class DemoApplication {
    public static void main(String[] args) {
        SpringApplication.run(DemoApplication.class, args);
    }
}