-- 运营邮件管理模块 · 演示库结构（PostgreSQL 17）
-- 对应方案 4.1 核心表；这里只建演示所需最小集

DROP TABLE IF EXISTS mail_recipient CASCADE;
DROP TABLE IF EXISTS mail_batch CASCADE;
DROP TABLE IF EXISTS segment_stats CASCADE;
DROP TABLE IF EXISTS segment_def CASCADE;
DROP TABLE IF EXISTS mail_template CASCADE;
DROP TABLE IF EXISTS demo_users CASCADE;

CREATE EXTENSION IF NOT EXISTS pg_trgm;

-- ============ 模板 ============
CREATE TABLE mail_template (
  id            BIGSERIAL PRIMARY KEY,
  code          VARCHAR(64)  NOT NULL UNIQUE,
  name          VARCHAR(128) NOT NULL,
  type          VARCHAR(32)  NOT NULL,
  subject       VARCHAR(255) NOT NULL,
  sender        VARCHAR(128),
  enabled       BOOLEAN      NOT NULL DEFAULT TRUE,
  blocks        JSONB        NOT NULL DEFAULT '[]'::jsonb,
  version       INT          NOT NULL DEFAULT 1,
  created_by    VARCHAR(64),
  created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
  updated_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX idx_template_blocks ON mail_template USING gin (blocks jsonb_path_ops);
CREATE INDEX idx_template_type ON mail_template (type, enabled);

-- ============ 用户分类（7 条预置） ============
CREATE TABLE segment_def (
  id         VARCHAR(32) PRIMARY KEY,
  dim        VARCHAR(32) NOT NULL,
  name       VARCHAR(64) NOT NULL,
  op         VARCHAR(16) NOT NULL,   -- gte / range / fixed
  min_val    INT,
  max_val    INT,
  unit       VARCHAR(16),
  is_preset  BOOLEAN NOT NULL DEFAULT TRUE,
  sort_no    INT NOT NULL DEFAULT 0,
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

INSERT INTO segment_def (id, dim, name, op, min_val, max_val, unit, sort_no) VALUES
 ('high',     '积分剩余量',   '高积分用户',       'gte',   500, NULL, '积分', 1),
 ('mid',      '积分剩余量',   '中积分用户',       'range', 100, 499,  '积分', 2),
 ('low',      '积分剩余量',   '低积分用户',       'range', 1,   99,   '积分', 3),
 ('recent',   '最近登录时间', '近期未登录用户',   'range', 7,   29,   '天',   4),
 ('midlogin', '最近登录时间', '中期未登录用户',   'range', 30,  89,   '天',   5),
 ('long',     '最近登录时间', '长期未登录用户',   'gte',   90,  NULL, '天',   6),
 ('unpaid',   '付费状态',     '已注册未付费用户', 'fixed', NULL, NULL, NULL,  7);

CREATE TABLE segment_stats (
  segment_id  VARCHAR(32) PRIMARY KEY REFERENCES segment_def(id),
  cnt         BIGINT NOT NULL DEFAULT 0,
  computed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- ============ 群发批次 ============
CREATE TABLE mail_batch (
  id                BIGSERIAL PRIMARY KEY,
  batch_no          VARCHAR(32) NOT NULL UNIQUE,
  template_id       BIGINT REFERENCES mail_template(id),
  template_snapshot JSONB,
  rendered_html     TEXT,
  name              VARCHAR(128),
  type              VARCHAR(32),
  subject           VARCHAR(255),
  sender            VARCHAR(128),
  segments          JSONB,
  picked_users      JSONB,
  exclude_rules     JSONB,
  schedule_type     VARCHAR(16) NOT NULL DEFAULT 'now',  -- now / scheduled
  scheduled_at      TIMESTAMPTZ,
  rate_per_hour     INT NOT NULL DEFAULT 1000,
  priority          VARCHAR(16) NOT NULL DEFAULT 'normal',
  status            VARCHAR(16) NOT NULL DEFAULT 'draft',
  total             INT NOT NULL DEFAULT 0,
  ok_cnt            INT NOT NULL DEFAULT 0,
  fail_cnt          INT NOT NULL DEFAULT 0,
  created_by        VARCHAR(64),
  created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
  started_at        TIMESTAMPTZ,
  finished_at       TIMESTAMPTZ
);
CREATE INDEX idx_batch_status ON mail_batch (status, created_at DESC);

-- ============ 收件人明细（月度分区） ============
-- 主键必须包含分区键 created_month，这是 PG 声明式分区的硬约束
CREATE TABLE mail_recipient (
  id             BIGSERIAL,
  created_month  DATE   NOT NULL,
  batch_id       BIGINT NOT NULL,
  user_id        BIGINT NOT NULL,
  email          VARCHAR(255) NOT NULL,
  status         VARCHAR(16) NOT NULL DEFAULT 'pending',
  error_code     VARCHAR(64),
  error_msg      TEXT,
  attempts       SMALLINT NOT NULL DEFAULT 0,
  provider_msg_id VARCHAR(128),
  sent_at        TIMESTAMPTZ,
  PRIMARY KEY (id, created_month)
) PARTITION BY RANGE (created_month);

CREATE TABLE mail_recipient_2026_12 PARTITION OF mail_recipient
  FOR VALUES FROM ('2026-12-01') TO ('2027-01-01');
CREATE TABLE mail_recipient_2027_01 PARTITION OF mail_recipient
  FOR VALUES FROM ('2027-01-01') TO ('2027-02-01');
CREATE TABLE mail_recipient_2027_02 PARTITION OF mail_recipient
  FOR VALUES FROM ('2027-02-01') TO ('2027-03-01');

CREATE INDEX idx_recipient_batch ON mail_recipient (batch_id, status);
CREATE INDEX idx_recipient_user ON mail_recipient (user_id);

-- ============ 演示用户表（真实项目替换为现有用户中心） ============
CREATE TABLE demo_users (
  id          BIGSERIAL PRIMARY KEY,
  nick        VARCHAR(64)  NOT NULL,
  email       VARCHAR(255) NOT NULL UNIQUE,
  credits     INT NOT NULL DEFAULT 0,
  last_login  TIMESTAMPTZ,
  paid_amount NUMERIC(12,2) NOT NULL DEFAULT 0,
  unsubscribed BOOLEAN NOT NULL DEFAULT FALSE,
  is_internal  BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX idx_users_nick_trgm  ON demo_users USING gin (nick  gin_trgm_ops);
CREATE INDEX idx_users_email_trgm ON demo_users USING gin (email gin_trgm_ops);

INSERT INTO demo_users (nick, email, credits, last_login, paid_amount, is_internal) VALUES
 ('sunny_xx',   'sunny_xx@example.com',   628, now() - interval '2 days',  0,    false),
 ('mia_lab',    'mia_lab@example.com',    214, now() - interval '12 days', 0,    false),
 ('cherry_88',  'cherry_88@example.com',    37, now() - interval '45 days', 0,    false),
 ('guest_0091', 'guest_0091@example.com',    0, now() - interval '95 days', 0,    false),
 ('luna_moon',  'luna_moon@example.com',     12, now() - interval '30 days', 0,   false),
 ('alex_blue',  'alex_blue@example.com',    520, now() - interval '1 day',   99,  false),
 ('技术测试号',  'qa-internal@example.com',  999, now() - interval '3 days',  0,   true);

-- 分类人数示例（真实项目由 Spring Batch 定时重算）
INSERT INTO segment_stats (segment_id, cnt) VALUES
 ('high', 12480), ('mid', 38215), ('low', 51730),
 ('recent', 15640), ('midlogin', 18933), ('long', 22108), ('unpaid', 96302);

-- ============ 批次与明细示例数据 ============
INSERT INTO mail_batch
 (batch_no, name, type, subject, segments, rate_per_hour, status, total, ok_cnt, fail_cnt, created_at, finished_at)
VALUES
 ('B20261128-01','新人首周回流礼包','回流促活','【专属礼包】欢迎回来！你的回归礼包已到账','["low","unpaid"]',1000,'sent',51730,50214,186, now() - interval '9 days', now() - interval '9 days'),
 ('B20261119-01','沉默用户唤醒邮件','回流促活','好久不见，你的专属福利已就位','["midlogin","long"]',3000,'partial',500,450,50, now() - interval '18 days', now() - interval '18 days'),
 ('B20261202-01','订阅高级会员 7 折推广','营销转化','UNLOCK PREMIUM · 70% OFF 仅限今日','["mid","low"]',5000,'scheduled',1200,0,0, now() - interval '5 days', NULL);

-- 明细写入分区表
INSERT INTO mail_recipient (created_month, batch_id, user_id, email, status, sent_at)
SELECT '2026-12-01'::date, b.id, g, 'u' || g || '@example.com',
       CASE WHEN g % 100 < 95 THEN 'sent' ELSE 'failed' END,
       now()
FROM mail_batch b, generate_series(1, 500) g
WHERE b.batch_no = 'B20261119-01';

INSERT INTO mail_recipient (created_month, batch_id, user_id, email, status)
SELECT '2026-12-01'::date, b.id, g, 'u' || g || '@example.com', 'pending'
FROM mail_batch b, generate_series(1, 1200) g
WHERE b.batch_no = 'B20261202-01';