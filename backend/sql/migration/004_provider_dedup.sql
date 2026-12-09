-- ============================================================
-- 二期迁移脚本 004：通道配置去重 + 唯一约束
-- 依赖：002 / 003 已执行
-- 幂等：可重复执行
--
-- 背景：003 用 WHERE NOT EXISTS 逐条判断，但 002 已经插入过一行 mock，
-- 导致 mock 出现两行（id=1、id=8）。功能上无影响（本服务不读这张表取通道，
-- 通道由 application.properties 决定），但配置页会显示两条重复项，必须清掉。
-- 顺手给 provider 加唯一约束，杜绝后再出现同类问题（003 里 ON CONFLICT 不生效的根因）。
-- ============================================================

-- ---------- 1. 删除重复的 mock 行，只留 id 最小的那条 ----------
DELETE FROM mail_provider_config c
WHERE c.provider = 'mock'
  AND c.id > (SELECT min(id) FROM mail_provider_config WHERE provider = 'mock');

-- ---------- 2. 同法清理其它可能的重复（真实通道各留一条） ----------
DELETE FROM mail_provider_config c
WHERE c.id > (
  SELECT min(c2.id) FROM mail_provider_config c2 WHERE c2.provider = c.provider
);

-- ---------- 3. provider 唯一约束 ----------
-- 先判断是否已有同名约束，避免重复执行报错
CREATE UNIQUE INDEX IF NOT EXISTS uq_provider_config_provider
  ON mail_provider_config (provider);

-- ---------- 4. 收敛核验 ----------
-- 期望：mock / smtp / directmail 各一行，共 3 行
