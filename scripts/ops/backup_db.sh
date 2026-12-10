#!/usr/bin/env bash
# 数据库每日备份（保留 7 天，备份后立刻校验归档可读）
#
# 用法：
#   bash scripts/ops/backup_db.sh                 # 按默认路径生产运行
#   BACKUP_DIR=/tmp/bk_test bash scripts/ops/backup_db.sh   # 演练到临时目录
#
# 注意：${DB}_ 的花括号不能省。写成 $DB_ 会被 shell 当成未定义变量 DB_，
# 配合 set -u 直接报 "DB_: unbound variable" 退出；在 cron 里连报错都看不到。
set -uo pipefail

APP_DIR="${APP_DIR:-/opt/mailops}"
DB="${DB:-mailops}"
KEEP_DAYS="${KEEP_DAYS:-7}"
BACKUP_DIR="${BACKUP_DIR:-$APP_DIR/backup}"
STAMP="${STAMP:-$(date +%Y%m%d_%H%M)}"

mkdir -p "$BACKUP_DIR" || { echo "无法创建备份目录 $BACKUP_DIR"; exit 1; }

if [ ! -r "$APP_DIR/.dbpass" ]; then
  echo "[$(date)] 无法读取 $APP_DIR/.dbpass，备份终止" >> "$BACKUP_DIR/backup.log"
  exit 1
fi
DBPASS=$(cat "$APP_DIR/.dbpass")

OUT="$BACKUP_DIR/${DB}_${STAMP}.dump"

PGPASSWORD="$DBPASS" pg_dump -h 127.0.0.1 -U "$DB" -Fc --no-owner --no-privileges \
  -f "$OUT" "$DB" || {
  echo "[$(date)] 备份失败（pg_dump 非 0 退出）：$OUT" >> "$BACKUP_DIR/backup.log"
  rm -f "$OUT"
  exit 1
}

# 立刻验证归档可读；读不了就当失败并删掉半成品（避免"看起来有备份其实坏了"）
if ! pg_restore -l "$OUT" >/dev/null 2>&1; then
  echo "[$(date)] 备份文件损坏（pg_restore -l 失败）：$OUT" >> "$BACKUP_DIR/backup.log"
  rm -f "$OUT"
  exit 1
fi

# 只留 KEEP_DAYS 天
find "$BACKUP_DIR" -maxdepth 1 -name "${DB}_*.dump" -mtime +"$KEEP_DAYS" -delete

SIZE=$(du -h "$OUT" | cut -f1)
echo "[$(date)] 备份成功 $OUT $SIZE" >> "$BACKUP_DIR/backup.log"
echo "备份成功 $OUT $SIZE"
