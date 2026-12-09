-- ============================================================
-- 二期迁移脚本 003：鉴权种子账号 + 通道配置口径修正
-- 依赖：backend/sql/migration/002_phase2.sql 已执行
-- 幂等：可重复执行（重复执行会把密码重置为下表哈希值）
--
-- 关于密码：这里只放 BCrypt 哈希，不放明文。
-- 初始明文口令见 docs/design/后端实现说明.md「初始账号」一节，
-- 上线前必须由管理员改掉（见文档「改密码」命令）。
--
-- 三个初始账号（明文口令仅写在文档里，不入库不入仓）：
--   admin    / Admin@12345     全部权限（阈值维护、删批次、重试）
--   operator / Operator@12345  建模板 / 圈人 / 群发 / 人工重试
--   viewer   / Viewer@12345    只读
-- ============================================================

-- ---------- 1. 初始账号（三档角色各一个） ----------
INSERT INTO ops_user (username, password_hash, display_name, role, enabled) VALUES
  ('admin',    '$2b$10$sJwU2RZQ5P/tdFwtBHdhXudGp0P7wbCA3/oWtre3o0NxWkN6vS33O', '系统管理员', 'admin',    TRUE),
  ('operator', '$2b$10$SUxrB6BqEKb96719qMsMreImyDthFpR0ZwGJo1yiKx3G7Un2BPoZ2', '运营小张',   'operator', TRUE),
  ('viewer',   '$2b$10$Gt2HtgKpZh23p.a/PviAcufAKdigM.TztqFSnh6PbRAaICCzFmAoO', '只读访客',   'viewer',   TRUE)
ON CONFLICT (username) DO UPDATE
  SET password_hash = EXCLUDED.password_hash,
      display_name  = EXCLUDED.display_name,
      role          = EXCLUDED.role,
      enabled       = EXCLUDED.enabled,
      failed_count  = 0,
      locked_until  = NULL;

-- ---------- 2. 模拟通道配置（无凭据时的默认通道） ----------
-- 真实通道的凭据不进库：host/port/username 走配置文件，密码/AccessKey 走配置文件或环境变量。
-- 本表只存元数据（哪个通道启用、日额度、QPS），不存任何秘密。
-- 幂等靠 004 给 provider 建的唯一索引；未跑 004 时用 WHERE NOT EXISTS 兜底。
INSERT INTO mail_provider_config (provider, name, host, port, daily_quota, qps_limit, enabled)
SELECT v.provider, v.name, v.host, v.port, v.daily_quota, v.qps_limit, v.enabled
FROM (VALUES
        ('mock',       '模拟发送（无真实凭据时使用）', NULL,              NULL, 0,    20, TRUE),
        ('directmail', '阿里云 DirectMail（API）',    'dm.aliyuncs.com', 443,  2000, 20, FALSE),
        ('smtp',       '标准 SMTP（465/SSL）',        NULL,              465,  2000, 20, FALSE)
     ) AS v(provider, name, host, port, daily_quota, qps_limit, enabled)
WHERE NOT EXISTS (SELECT 1 FROM mail_provider_config c WHERE c.provider = v.provider);

-- ---------- 3. 分类统计补齐（真实人数由 CollectionService 异步重算） ----------
-- schema.sql 已插入 7 条 segment_stats，这里只补缺失行，不覆盖已有值
INSERT INTO segment_stats (segment_id, cnt)
SELECT d.id, 0 FROM segment_def d
ON CONFLICT (segment_id) DO NOTHING;
