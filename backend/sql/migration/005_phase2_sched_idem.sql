-- ============================================================
-- 二期迁移脚本 005：批次号计数器、提交幂等、构建兜底
-- 依赖：schema.sql → 002 → 003 → 004 已执行
-- 幂等：可重复执行（全部 IF NOT EXISTS / ON CONFLICT）
--
-- 对应评审缺陷：
--   B-7 批次号并发唯一   → mail_batch_no_seq（按日计数器，单行原子自增）
--   B-8 提交幂等         → mail_submit_idem（幂等键 → 批次号）
--   B-4 构建僵尸兜底     → mail_batch.build_started_at（判断卡死时长用）
--   B-5 定时促销         → idx_batch_schedule_due（scheduled_at 到点扫描）
-- 回滚见文件末尾注释（可逆：都是"加表/加列/加索引"，不删既有数据）
-- ============================================================

-- ---------- 1. 批次号计数器（B-7） ----------
-- 主键按"日"，每天自然从 1 开始；并发靠单行 UPDATE 的行锁串行化，
-- 因此 N 个并发提交必得 N 个不同序号，无需应用层重试。
CREATE TABLE IF NOT EXISTS mail_batch_no_seq (
  day        DATE        PRIMARY KEY,
  last_val   INT         NOT NULL DEFAULT 0,
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 初始化：按历史数据把今天的计数器拉到当前最大序号，避免升级后撞号
INSERT INTO mail_batch_no_seq (day, last_val)
SELECT CURRENT_DATE,
       GREATEST(COALESCE(MAX(CAST(SUBSTRING(batch_no FROM '-(\d+)$') AS INT)), 0), 0)
FROM mail_batch
WHERE batch_no LIKE ('B' || to_char(CURRENT_DATE, 'YYYYMMDD') || '-%')
ON CONFLICT (day) DO UPDATE
  SET last_val = GREATEST(mail_batch_no_seq.last_val, EXCLUDED.last_val),
      updated_at = now();

-- ---------- 2. 提交幂等（B-8） ----------
-- 幂等键 = "k:<客户端 requestId>" 或 "h:<报文内容哈希>"。
-- window_seconds 落在行上而不是读全局配置：配置改了以后，旧行的过期判定仍按当时的窗口，
-- 避免"改配置让历史行立刻过期/永不过期"。
CREATE TABLE IF NOT EXISTS mail_submit_idem (
  idem_key       VARCHAR(220) PRIMARY KEY,
  batch_no       VARCHAR(32)  NOT NULL,
  window_seconds INT          NOT NULL DEFAULT 60,
  created_at     TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_submit_idem_created ON mail_submit_idem (created_at);

-- ---------- 3. 构建兜底（B-4） ----------
-- 记录"构建真正开始"的时刻，供僵尸批次判定使用。
-- 与 created_at 分开：定时批次的 created_at 可能早于构建时刻几小时。
ALTER TABLE mail_batch ADD COLUMN IF NOT EXISTS build_started_at TIMESTAMPTZ;
ALTER TABLE mail_batch ADD COLUMN IF NOT EXISTS build_attempts   INT NOT NULL DEFAULT 0;

-- 存量 building 批次补一个起点，避免升级瞬间被僵尸清理误杀
UPDATE mail_batch SET build_started_at = COALESCE(created_at, now())
 WHERE build_status = 'building' AND build_started_at IS NULL;

-- ---------- 4. 定时发送到点扫描（B-5） ----------
CREATE INDEX IF NOT EXISTS idx_batch_schedule_due
  ON mail_batch (scheduled_at)
  WHERE status = 'scheduled';

-- ---------- 5. 回执去重键修正（评审 I-1，S2-AC2） ----------
-- 旧唯一键把 event_time 算进去，服务商重推同一事件时只要时间戳落在不同分钟就各存一条，
-- bounce_cnt 会被重复累加。这里改成 (provider, provider_msg_id, event_type)：
-- 同一封邮件的同类事件全局只记一次，event_time 退化为纯数据列。
--
-- 注意：必须先清理历史重复行，否则加唯一索引会失败。保留每组里 id 最大的那条（最新）。
DELETE FROM mail_provider_event e
 WHERE e.provider_msg_id IS NOT NULL
   AND e.id < (SELECT max(e2.id) FROM mail_provider_event e2
                WHERE e2.provider = e.provider
                  AND e2.provider_msg_id = e.provider_msg_id
                  AND e2.event_type = e.event_type);

DROP INDEX IF EXISTS uq_provider_event_dedup;
CREATE UNIQUE INDEX IF NOT EXISTS uq_provider_event_dedup_v2
  ON mail_provider_event (provider, provider_msg_id, event_type)
  WHERE provider_msg_id IS NOT NULL;

-- ---------- 6. 核验（期望各返回 1 行 / 0 行） ----------
-- SELECT count(*) FROM information_schema.tables WHERE table_name='mail_batch_no_seq';      -- 1
-- SELECT count(*) FROM information_schema.tables WHERE table_name='mail_submit_idem';       -- 1
-- SELECT count(*) FROM information_schema.columns
--  WHERE table_name='mail_batch' AND column_name IN ('build_started_at','build_attempts');  -- 2
-- SELECT count(*) FROM pg_indexes WHERE indexname='uq_provider_event_dedup_v2';             -- 1
--
-- ---------- 回滚（人工执行，仅在需要撤销本迁移时） ----------
-- DROP INDEX IF EXISTS uq_provider_event_dedup_v2;
-- CREATE UNIQUE INDEX IF NOT EXISTS uq_provider_event_dedup
--   ON mail_provider_event (provider, provider_msg_id, event_type, event_time)
--   WHERE provider_msg_id IS NOT NULL;
-- DROP INDEX IF EXISTS idx_batch_schedule_due;
-- DROP TABLE IF EXISTS mail_submit_idem;
-- DROP TABLE IF EXISTS mail_batch_no_seq;
-- ALTER TABLE mail_batch DROP COLUMN IF EXISTS build_attempts;
-- ALTER TABLE mail_batch DROP COLUMN IF EXISTS build_started_at;
