-- ============================================================
-- 二期迁移脚本 001：鉴权、通道配置、分片、限速、事件、审计
-- 依赖：backend/sql/schema.sql 已执行
-- 幂等：可重复执行；不使用 DO $$ 块（保证简易执行器也可跑）
-- 目标库：PostgreSQL 15 / 17 均可（15 起支持声明式分区、jsonb、pg_trgm）
-- ============================================================

-- ---------- 1. 登录鉴权 ----------
CREATE TABLE IF NOT EXISTS ops_role (
  code VARCHAR(32) PRIMARY KEY,
  name VARCHAR(64) NOT NULL
);
INSERT INTO ops_role (code, name) VALUES
  ('admin','管理员'), ('operator','运营'), ('viewer','只读')
ON CONFLICT (code) DO NOTHING;

CREATE TABLE IF NOT EXISTS ops_user (
  id            BIGSERIAL PRIMARY KEY,
  username      VARCHAR(64)  NOT NULL UNIQUE,
  password_hash VARCHAR(100) NOT NULL,
  display_name  VARCHAR(64),
  role          VARCHAR(32)  NOT NULL DEFAULT 'viewer' REFERENCES ops_role(code),
  enabled       BOOLEAN      NOT NULL DEFAULT TRUE,
  failed_count  SMALLINT     NOT NULL DEFAULT 0,
  locked_until  TIMESTAMPTZ,
  created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
  last_login_at TIMESTAMPTZ,
  CONSTRAINT ck_ops_user_role CHECK (role IN ('admin','operator','viewer'))
);
CREATE INDEX IF NOT EXISTS idx_ops_user_enabled ON ops_user (enabled, role);

-- 会话：不用 JWT。服务端存会话，支持"30 分钟无活动失效"与"强制下线"
CREATE TABLE IF NOT EXISTS ops_session (
  id           VARCHAR(64) PRIMARY KEY,
  user_id      BIGINT      NOT NULL REFERENCES ops_user(id) ON DELETE CASCADE,
  csrf_token   VARCHAR(64) NOT NULL,
  created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  last_seen_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  expires_at   TIMESTAMPTZ NOT NULL,
  client_ip    VARCHAR(64),
  user_agent   VARCHAR(255)
);
CREATE INDEX IF NOT EXISTS idx_ops_session_user ON ops_session (user_id);
CREATE INDEX IF NOT EXISTS idx_ops_session_exp  ON ops_session (expires_at);

-- ---------- 2. 发信通道配置 ----------
CREATE TABLE IF NOT EXISTS mail_provider_config (
  id          SMALLSERIAL PRIMARY KEY,
  provider    VARCHAR(32)  NOT NULL,
  name        VARCHAR(64)  NOT NULL,
  host        VARCHAR(128),
  port        INT,
  username    VARCHAR(128),
  auth_extra  JSONB        NOT NULL DEFAULT '{}'::jsonb,
  daily_quota INT          NOT NULL DEFAULT 0,
  qps_limit   NUMERIC(8,2) NOT NULL DEFAULT 20,
  enabled     BOOLEAN      NOT NULL DEFAULT TRUE,
  created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
  CONSTRAINT ck_provider_kind CHECK (provider IN ('directmail','smtp','mock'))
);
INSERT INTO mail_provider_config (provider, name, host, port, daily_quota, qps_limit, enabled)
VALUES ('mock','模拟发送（无真实凭据时使用）', NULL, NULL, 0, 20, TRUE)
ON CONFLICT DO NOTHING;

-- ---------- 3. 全局限速（按批次预约式 pacing，非令牌桶） ----------
CREATE TABLE IF NOT EXISTS mail_rate_gate (
  batch_id      BIGINT PRIMARY KEY REFERENCES mail_batch(id) ON DELETE CASCADE,
  rate_per_hour INT          NOT NULL,
  next_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
  updated_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- ---------- 4. 批次分片（断点续传最小单元） ----------
CREATE TABLE IF NOT EXISTS mail_batch_slice (
  id          BIGSERIAL PRIMARY KEY,
  batch_id    BIGINT   NOT NULL REFERENCES mail_batch(id) ON DELETE CASCADE,
  slice_seq   SMALLINT NOT NULL,
  total       INT      NOT NULL DEFAULT 0,
  ok_cnt      INT      NOT NULL DEFAULT 0,
  fail_cnt    INT      NOT NULL DEFAULT 0,
  status      VARCHAR(16) NOT NULL DEFAULT 'pending',
  started_at  TIMESTAMPTZ,
  finished_at TIMESTAMPTZ,
  UNIQUE (batch_id, slice_seq),
  CONSTRAINT ck_slice_status CHECK (status IN ('pending','running','done','failed','cancelled'))
);
CREATE INDEX IF NOT EXISTS idx_slice_batch_status ON mail_batch_slice (batch_id, status);

-- ---------- 5. 服务商事件（送达/退信/投诉/退订） ----------
CREATE TABLE IF NOT EXISTS mail_provider_event (
  id              BIGSERIAL PRIMARY KEY,
  event_time      TIMESTAMPTZ NOT NULL,
  provider        VARCHAR(32) NOT NULL,
  event_type      VARCHAR(32) NOT NULL,
  batch_id        BIGINT,
  recipient_id    BIGINT,
  email_hash      VARCHAR(64),
  provider_msg_id VARCHAR(128),
  status_code     INT,
  reason          VARCHAR(128),
  raw_payload     JSONB,
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  CONSTRAINT ck_provider_event_type CHECK (event_type IN ('sent','delivered','bounce','complaint','unsubscribe'))
);
CREATE INDEX IF NOT EXISTS idx_provider_event_recip ON mail_provider_event (recipient_id);
CREATE INDEX IF NOT EXISTS idx_provider_event_batch ON mail_provider_event (batch_id, event_time DESC);

-- 事件去重：同一服务商同一 msg_id 同一事件类型只记一次
CREATE UNIQUE INDEX IF NOT EXISTS uq_provider_event_dedup
  ON mail_provider_event (provider, provider_msg_id, event_type, event_time)
  WHERE provider_msg_id IS NOT NULL;

-- ---------- 6. 幂等占位 ----------
CREATE TABLE IF NOT EXISTS mail_recipient_op (
  recipient_id BIGINT      NOT NULL,
  op           VARCHAR(16) NOT NULL,
  created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (recipient_id, op)
);

-- ---------- 7. 审计留痕 ----------
CREATE TABLE IF NOT EXISTS mail_audit_log (
  id          BIGSERIAL PRIMARY KEY,
  target_type VARCHAR(32) NOT NULL,
  target_id   VARCHAR(64) NOT NULL,
  action      VARCHAR(64) NOT NULL,
  operator    VARCHAR(64),
  before_val  JSONB,
  after_val   JSONB,
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_audit_target ON mail_audit_log (target_type, target_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_audit_operator ON mail_audit_log (operator, created_at DESC);

-- ---------- 8. 退订令牌 ----------
CREATE TABLE IF NOT EXISTS mail_unsub_token (
  token      VARCHAR(64) PRIMARY KEY,
  user_id    BIGINT      NOT NULL,
  batch_id   BIGINT      NOT NULL,
  used_at    TIMESTAMPTZ,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_unsub_token_user ON mail_unsub_token (user_id);

-- ---------- 9. mail_batch 增量字段 ----------
ALTER TABLE mail_batch
  ADD COLUMN IF NOT EXISTS operator_id   BIGINT,
  ADD COLUMN IF NOT EXISTS mode          VARCHAR(16)  NOT NULL DEFAULT 'simulated',
  ADD COLUMN IF NOT EXISTS build_status  VARCHAR(16)  NOT NULL DEFAULT 'done',
  ADD COLUMN IF NOT EXISTS slice_size    INT          NOT NULL DEFAULT 5000,
  ADD COLUMN IF NOT EXISTS slice_cnt     INT          NOT NULL DEFAULT 0,
  ADD COLUMN IF NOT EXISTS inflight_cnt  INT          NOT NULL DEFAULT 0,
  ADD COLUMN IF NOT EXISTS bounce_cnt    INT          NOT NULL DEFAULT 0,
  ADD COLUMN IF NOT EXISTS complaint_cnt INT          NOT NULL DEFAULT 0,
  ADD COLUMN IF NOT EXISTS cancel_reason VARCHAR(255),
  ADD COLUMN IF NOT EXISTS cancelled_at  TIMESTAMPTZ,
  ADD COLUMN IF NOT EXISTS last_error    VARCHAR(255),
  ADD COLUMN IF NOT EXISTS paused_at     TIMESTAMPTZ;

ALTER TABLE mail_batch DROP CONSTRAINT IF EXISTS ck_batch_mode;
ALTER TABLE mail_batch ADD CONSTRAINT ck_batch_mode CHECK (mode IN ('real','simulated'));

ALTER TABLE mail_batch DROP CONSTRAINT IF EXISTS ck_batch_build_status;
ALTER TABLE mail_batch ADD CONSTRAINT ck_batch_build_status
  CHECK (build_status IN ('pending','building','done','failed'));

CREATE INDEX IF NOT EXISTS idx_batch_scheduled ON mail_batch (status, scheduled_at)
  WHERE status = 'scheduled';
CREATE INDEX IF NOT EXISTS idx_batch_operator ON mail_batch (operator_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_batch_mode     ON mail_batch (mode, status);

-- ---------- 10. mail_recipient 增量字段 ----------
ALTER TABLE mail_recipient
  ADD COLUMN IF NOT EXISTS slice_id        BIGINT,
  ADD COLUMN IF NOT EXISTS provider        VARCHAR(32),
  ADD COLUMN IF NOT EXISTS next_attempt_at TIMESTAMPTZ,
  ADD COLUMN IF NOT EXISTS lease_until     TIMESTAMPTZ,
  ADD COLUMN IF NOT EXISTS bounce_code     VARCHAR(64),
  ADD COLUMN IF NOT EXISTS bounce_msg      TEXT;

CREATE INDEX IF NOT EXISTS idx_recipient_slice  ON mail_recipient (batch_id, slice_id);
CREATE INDEX IF NOT EXISTS idx_recipient_msgid  ON mail_recipient (provider_msg_id);
CREATE INDEX IF NOT EXISTS idx_recipient_lease  ON mail_recipient (status, lease_until)
  WHERE status = 'sending';
CREATE INDEX IF NOT EXISTS idx_recipient_retry  ON mail_recipient (status, next_attempt_at)
  WHERE status IN ('pending','failed');

ALTER TABLE mail_recipient DROP CONSTRAINT IF EXISTS ck_recipient_status;
ALTER TABLE mail_recipient ADD CONSTRAINT ck_recipient_status
  CHECK (status IN ('pending','sending','sent','bounced','complained','failed','dead','cancelled'));

-- ---------- 11. 批次内去重（M6-AC1：同批次同一用户只能一行） ----------
-- 分区表上唯一约束必须包含分区键；用唯一索引覆盖 (batch_id, user_id, created_month)
CREATE UNIQUE INDEX IF NOT EXISTS uq_recipient_batch_user
  ON mail_recipient (batch_id, user_id, created_month);

-- ---------- 12. 圈选视图 ----------
CREATE OR REPLACE VIEW v_mailable_user AS
SELECT u.id, u.nick, u.email
FROM demo_users u
WHERE u.unsubscribed = FALSE
  AND u.is_internal = FALSE;
