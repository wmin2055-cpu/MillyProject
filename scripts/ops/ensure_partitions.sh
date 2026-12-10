#!/usr/bin/env bash
# 按月预建 mail_recipient 分区（默认补未来 3 个月，幂等可重复执行）
#
# 背景：分区不会自动创建，application.properties 里的 partition.auto-create
# 是空开关（Java 侧没有实现）。分区只到 2027-02，之后提交群发会被拒（M9-AC2）。
#
# 用法：
#   bash scripts/ops/ensure_partitions.sh          # 生产（真的建分区）
#   MONTHS=6 bash scripts/ops/ensure_partitions.sh # 一次补 6 个月
#   DRY_RUN=1 bash scripts/ops/ensure_partitions.sh # 演练：同一条 SQL 在事务里跑完回滚，不落任何改动
#
# cron（每月 1 号 03:10）：
#   10 3 1 * * /opt/mailops/scripts/ops/ensure_partitions.sh >> /opt/mailops/logs/partition.log 2>&1
set -uo pipefail

APP_DIR="${APP_DIR:-/opt/mailops}"
DB="${DB:-mailops}"
MONTHS="${MONTHS:-3}"
DRY_RUN="${DRY_RUN:-0}"

if [ ! -r "$APP_DIR/.dbpass" ]; then
  echo "[$(date)] 无法读取 $APP_DIR/.dbpass" >&2
  exit 1
fi
DBPASS=$(cat "$APP_DIR/.dbpass")

# DRY_RUN=1 时把整段包在 BEGIN/ROLLBACK 里：语法与幂等行为都真跑一遍，
# 但事务回滚，生产库不留任何对象（验证脚本用，别在 cron 里开）。
if [ "$DRY_RUN" = "1" ]; then
  WRAP_PRE="BEGIN;"
  WRAP_POST="ROLLBACK;"
  echo "[dry-run] 以下 DDL 将在事务内执行并回滚，不会保留"
else
  WRAP_PRE=""
  WRAP_POST=""
fi

PGPASSWORD="$DBPASS" psql -h 127.0.0.1 -U "$DB" -d "$DB" -v ON_ERROR_STOP=1 -v months="$MONTHS" <<SQL
${WRAP_PRE}
DO \$\$
DECLARE
  m date := date_trunc('month', now())::date;
  n int  := ${MONTHS};
  i int;
  part text;
BEGIN
  IF n IS NULL OR n < 1 THEN n := 3; END IF;
  FOR i IN 0..n LOOP
    part := 'mail_recipient_' || to_char(m + (i || ' month')::interval, 'YYYY_MM');
    EXECUTE format(
      'CREATE TABLE IF NOT EXISTS %I PARTITION OF mail_recipient FOR VALUES FROM (%L) TO (%L)',
      part,
      m + (i || ' month')::interval,
      m + ((i + 1) || ' month')::interval);
    RAISE NOTICE 'partition ready: %', part;
  END LOOP;
END \$\$;
${WRAP_POST}
SQL

# 回显当前分区覆盖范围，便于 cron 日志里直接看结论
PGPASSWORD="$DBPASS" psql -h 127.0.0.1 -U "$DB" -d "$DB" -tAc \
  "select string_agg(c.relname, ' ') from pg_class c
     join pg_inherits i on i.inhrelid = c.oid
     join pg_class p on p.oid = i.inhparent
    where p.relname = 'mail_recipient'"
