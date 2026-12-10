#!/usr/bin/env bash
# 恢复演练：把备份恢复进一次性演练库，逐表比行数，然后删库。
# 只在演练库上操作，绝不碰 mailops 主库。可用 DB 名后缀避免冲突。
set -uo pipefail

APP_DIR="${APP_DIR:-/opt/mailops}"
SRC_DUMP="${SRC_DUMP:-/opt/mailops/backup/20261210-164603/mailops.dump}"
DRILL_DB="${DRILL_DB:-mailops_restoretest}"
KEEP="${KEEP:-0}"          # KEEP=1 保留演练库（排查用），默认删除

[ -r "$SRC_DUMP" ] || { echo "备份文件不可读：$SRC_DUMP" >&2; exit 1; }
[ -r "$APP_DIR/.dbpass" ] || { echo "读不到 $APP_DIR/.dbpass" >&2; exit 1; }
DBPASS=$(cat "$APP_DIR/.dbpass")

echo "== 1) 建演练库 $DRILL_DB"
sudo -u postgres psql -v ON_ERROR_STOP=1 -c "DROP DATABASE IF EXISTS $DRILL_DB" || exit 1
sudo -u postgres psql -v ON_ERROR_STOP=1 -c "CREATE DATABASE $DRILL_DB OWNER mailops" || exit 1
sudo -u postgres psql -d "$DRILL_DB" -v ON_ERROR_STOP=1 -c "CREATE EXTENSION IF NOT EXISTS pg_trgm" || exit 1

echo "== 2) 恢复归档（pg_restore 对 pg_trgm 的 COMMENT 会 RC=1，属已知现象，判定看行数）"
PGPASSWORD=$DBPASS pg_restore -h 127.0.0.1 -U mailops -d "$DRILL_DB" \
  --no-owner --no-privileges "$SRC_DUMP" 2>&1 | tail -3
echo "   pg_restore rc=${PIPESTATUS[0]}"

echo "== 3) 演练库行数"
PGPASSWORD=$DBPASS psql -h 127.0.0.1 -U mailops -d "$DRILL_DB" -tAc \
  "select 'tables='||count(*) from pg_tables where schemaname='public'"
for t in demo_users mail_batch mail_template segment_def segment_stats mail_recipient; do
  n=$(PGPASSWORD=$DBPASS psql -h 127.0.0.1 -U mailops -d "$DRILL_DB" -tAc "select count(*) from $t" 2>/dev/null)
  echo "   $t = ${n:-ERR}"
done

if [ "$KEEP" != "1" ]; then
  echo "== 4) 删除演练库"
  sudo -u postgres psql -v ON_ERROR_STOP=1 -c "DROP DATABASE IF EXISTS $DRILL_DB" || exit 1
  echo "   已删除（KEEP=1 可保留）"
else
  echo "== 4) KEEP=1，保留演练库 $DRILL_DB（记得手动清理）"
fi
