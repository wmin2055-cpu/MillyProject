#!/usr/bin/env bash
# ============================================================
# MailOps 二期 QA 全量编排（可重复执行，不污染既有环境）
#
# 做三件事：
#   1. 建/重置隔离库 mailops_qa（不改动其它实例共用的 mailops 库，
#      否则并行运行的服务会抢走队列里的收件人，导致断言随机失败）
#   2. 用当前工作树构建的 jar 起两个实例，各自独立库（否则 mock 实例的 worker
#      会抢走 smtp 实例队列里的收件人，造成随机假失败）：
#        8099 → mailops_qa        mock 通道（后端断言 + E2E 用）
#        8097 → mailops_qa_fault  smtp 通道 + 本地 smtp_sink（M5 故障注入用）
#   3. 依次跑后端断言 / E2E / 故障注入，最后打印汇总
#
# 用法：
#   bash scripts/e2e/run_all.sh              # 全部
#   bash scripts/e2e/run_all.sh backend      # 只跑后端断言
#   bash scripts/e2e/run_all.sh e2e          # 只跑 E2E
#   bash scripts/e2e/run_all.sh faults       # 只跑故障注入
#
# 前提：jar 已构建（backend/target/mailops-demo-0.1.0.jar）
# 环境变量：JAR / MOCK_PORT / SMTP_PORT / SMTP_SINK_PORT / SKIP_DB_RESET
# ============================================================
set -uo pipefail

REPO=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
PY=/opt/data/.venv/bin/python
TOOLS=/opt/data/tools
JAVA_HOME=${JAVA_HOME:-$TOOLS/jdk/jdk-21.0.13.1+2}
export JAVA_HOME
export PATH=$JAVA_HOME/bin:$PATH
# 注意：本机 PLAYWRIGHT_BROWSERS_PATH 已被外部环境设为 /opt/hermes/.playwright（无浏览器），
# 用 ${VAR:-默认} 不会生效，必须显式覆盖；确有自定义需求时用 QA_PW_BROWSERS 传入。
export PLAYWRIGHT_BROWSERS_PATH=${QA_PW_BROWSERS:-/opt/data/pw-browsers}

JAR=${JAR:-$REPO/backend/target/mailops-demo-0.1.0.jar}
# 隔离库名/端口默认按进程派生：两个人（或同一人两个终端）同时跑 run_all.sh 时，
# 旧写法都会去重建同名的 mailops_qa / mailops_qa_fault —— 一方 DROP DATABASE 的瞬间，
# 另一方正在用的连接就被踢掉，表现为 psycopg "database ... does not exist"、
# 故障注入组整组失败（实测：FATAL: database "mailops_qa_fault" does not exist）。
# 端口也一样：8099/8097/2525 同时被两轮占用会让后启动的实例起不来。
# 用 pid 派生默认值后各自独立，互不干扰；需要固定值时显式传环境变量即可。
RUN_ID=${RUN_ID:-$$}
DB=${DB:-mailops_qa_$RUN_ID}
DB_FAULT=${DB_FAULT:-mailops_qa_fault_$RUN_ID}

# 端口：默认从 RUN_ID 派生后在区间内顺延，跳过已被占用的端口，
# 避免两轮并发时后启动的实例绑定失败（旧写法固定 8099/8097/2525，必定互撞）。
port_free() { ! (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null; }
pick_port() {  # pick_port <start> <span>
  local p=$1 i=0
  while [ $i -lt $2 ]; do
    port_free $p && { echo $p; return; }
    p=$((p + 1)); i=$((i + 1))
  done
  echo $1   # 全被占则退回起点，让启动失败报出真实错误而不是静默用错端口
}
if [ -z "${MOCK_PORT:-}" ]; then MOCK_PORT=$(pick_port $((18000 + RUN_ID % 1500)) 300); fi
if [ -z "${SMTP_PORT:-}" ]; then SMTP_PORT=$(pick_port $((20000 + RUN_ID % 1500)) 300); fi
if [ -z "${SINK_PORT:-}" ]; then SINK_PORT=$(pick_port $((22000 + RUN_ID % 1500)) 300); fi

DSN="postgresql://mailops@127.0.0.1:5432/$DB"
DSN_FAULT="postgresql://mailops@127.0.0.1:5432/$DB_FAULT"
ONLY=${1:-all}
LOG_DIR=${LOG_DIR:-/tmp/mailops-qa-logs/$RUN_ID}
mkdir -p "$LOG_DIR"

PIDS=()
cleanup() {
  for p in "${PIDS[@]:-}"; do
    [ -n "$p" ] && kill "$p" 2>/dev/null
  done
  # 只等本脚本自己起的子进程，不能裸 wait（会把调用方的进程一起等）。
  for p in "${PIDS[@]:-}"; do
    [ -n "$p" ] && wait "$p" 2>/dev/null
  done
  # 收尾时删掉本轮自己建的隔离库（库名按 RUN_ID 派生，不会碰到别人的库）。
  if [ "${SKIP_DB_RESET:-0}" != "1" ] && [ -n "${DROP_ON_EXIT:-}" ]; then
    $PY - "$DB" "$DB_FAULT" <<'PYEOF' 2>/dev/null || true
import sys, psycopg
c = psycopg.connect("postgresql://mailops@127.0.0.1:5432/postgres", autocommit=True)
for db in sys.argv[1:]:
    c.execute("""select pg_terminate_backend(pid) from pg_stat_activity
                 where datname=%s and pid <> pg_backend_pid()""", (db,))
    c.execute(f'DROP DATABASE IF EXISTS "{db}"')
PYEOF
  fi
}
trap cleanup EXIT

say() { printf '\n\033[1m%s\033[0m\n' "$1"; }

# ---------- 0. 前置检查 ----------
say "0. 前置检查"
[ -f "$JAR" ] || { echo "缺少 jar: $JAR（先跑 backend/mvn -q package）"; exit 1; }
echo "  jar: $JAR ($(du -h "$JAR" | cut -f1))"
curl -s -m 3 -o /dev/null http://127.0.0.1:5432 && echo "  PostgreSQL 5432 可达"

# ---------- 1. 隔离库 ----------
if [ "${SKIP_DB_RESET:-0}" != "1" ]; then
  say "1. 重置隔离库（整库重建，避免残留行导致假失败）"
  $PY - "$DB" "$DB_FAULT" <<'PY'
import sys, psycopg
c = psycopg.connect("postgresql://mailops@127.0.0.1:5432/postgres", autocommit=True)
for db in sys.argv[1:]:
    # 先断开其它连接，否则 DROP DATABASE 会失败
    c.execute("""select pg_terminate_backend(pid) from pg_stat_activity
                 where datname=%s and pid <> pg_backend_pid()""", (db,))
    c.execute(f'DROP DATABASE IF EXISTS "{db}"')
    c.execute(f'CREATE DATABASE "{db}"')
    print(f"  {db} 已重建")
PY
  for target in "$DB" "$DB_FAULT"; do
    for f in "$REPO"/backend/sql/schema.sql \
             "$REPO"/backend/sql/migration/002_phase2.sql \
             "$REPO"/backend/sql/migration/003_auth_seed.sql \
             "$REPO"/backend/sql/migration/004_provider_dedup.sql \
             "$REPO"/backend/sql/migration/005_phase2_sched_idem.sql; do
      out=$(cd "$TOOLS/jdbc" && java -cp .:pgjdbc.jar RunSql "$f" "$target" 2>&1 | tail -1)
      echo "  [$target] $(basename "$f"): $out"
    done
  done
fi

# ---------- 2. 启动实例 ----------
say "2. 启动实例"
# B-1/B-2 之后两个密钥都没有默认值，缺一个应用就起不来（这是刻意的 fail-closed）。
# QA 套件用固定测试值，让签名/令牌断言可复算；生产必须换成随机值。
export MAIL_UNSUBSCRIBE_SECRET=${MAIL_UNSUBSCRIBE_SECRET:-qa-unsub-secret-0123456789}
export MAIL_CALLBACK_SECRET=${MAIL_CALLBACK_SECRET:-qa-callback-secret-0123456789}
MAIL_ALLOW_DEMO_SOURCE=true java -Xmx360m -jar "$JAR" \
  --server.port="$MOCK_PORT" \
  --spring.datasource.url="jdbc:postgresql://127.0.0.1:5432/$DB" \
  --spring.datasource.username=mailops --spring.datasource.password= \
  > "$LOG_DIR/mock.log" 2>&1 &
PIDS+=($!)
echo "  mock 实例 :$MOCK_PORT pid=$!"

for i in $(seq 1 60); do
  curl -s -m 2 "http://127.0.0.1:$MOCK_PORT/api/health" >/dev/null && break
  sleep 1
done
curl -s "http://127.0.0.1:$MOCK_PORT/api/health" \
  | $PY -c "import sys,json;d=json.load(sys.stdin);print('  health:',d['status'],d['mailMode'],d.get('demoSourceAllowed'))" \
  || { echo "  mock 实例未就绪，见 $LOG_DIR/mock.log"; exit 1; }

if [ "$ONLY" = "all" ] || [ "$ONLY" = "faults" ]; then
  $PY "$REPO/scripts/e2e/smtp_sink.py" --port "$SINK_PORT" \
    --reject nobody@example.com --temp tmpfail@example.com --temp-once once@example.com \
    --log "$LOG_DIR/smtp-sink.log" > "$LOG_DIR/sink.out" 2>&1 &
  PIDS+=($!)
  echo "  smtp 收信桩 :$SINK_PORT pid=$!"
  sleep 1
  MAIL_ALLOW_DEMO_SOURCE=true java -Xmx360m -jar "$JAR" \
    --server.port="$SMTP_PORT" \
    --spring.datasource.url="jdbc:postgresql://127.0.0.1:5432/$DB_FAULT" \
    --spring.datasource.username=mailops --spring.datasource.password= \
    --mail.provider=smtp --mail.smtp.host=127.0.0.1 --mail.smtp.port="$SINK_PORT" \
    --mail.smtp.username=qa --mail.smtp.password=qa \
    --mail.smtp.ssl=false --mail.smtp.starttls=false \
    > "$LOG_DIR/smtp.log" 2>&1 &
  PIDS+=($!)
  echo "  smtp 实例 :$SMTP_PORT pid=$!"
  for i in $(seq 1 60); do
    curl -s -m 2 "http://127.0.0.1:$SMTP_PORT/api/health" >/dev/null && break
    sleep 1
  done
  curl -s "http://127.0.0.1:$SMTP_PORT/api/health" \
    | $PY -c "import sys,json;d=json.load(sys.stdin);print('  health:',d['status'],d['mailMode'],d['mailProvider'])" \
    || echo "  smtp 实例未就绪，见 $LOG_DIR/smtp.log"
fi

FAILED=0

# ---------- 3. 后端断言 ----------
if [ "$ONLY" = "all" ] || [ "$ONLY" = "backend" ]; then
  say "3. 后端验收断言（契约 + 落库核对）"
  $PY "$REPO/scripts/e2e/verify_backend_suite.py" "http://127.0.0.1:$MOCK_PORT" "$DSN" \
    | tee "$LOG_DIR/backend-suite.log"
  [ "${PIPESTATUS[0]}" -ne 0 ] && FAILED=1
fi

# ---------- 4. E2E ----------
if [ "$ONLY" = "all" ] || [ "$ONLY" = "e2e" ]; then
  say "4. Playwright 端到端"
  QA_SHOT_DIR="$REPO/docs/qa/failures" \
    $PY "$REPO/scripts/e2e/run_e2e.py" "http://127.0.0.1:$MOCK_PORT" \
    | tee "$LOG_DIR/e2e.log"
  [ "${PIPESTATUS[0]}" -ne 0 ] && FAILED=1
fi

# ---------- 4b. 二期前端缺陷专项 ----------
# F-1 预览 XSS / F-2 >5 万人二次确认 / F-3 定时发送 / F-4 强制排除 /
# F-5 速率文案 / F-6 重新构建 / F-7 空态区分。59 条断言，全部在 jar 上跑。
if [ "$ONLY" = "all" ] || [ "$ONLY" = "e2e" ]; then
  say "4b. 二期前端缺陷专项（F-1 ～ F-7）"
  $PY "$REPO/scripts/e2e/verify_fe_defects.py" "http://127.0.0.1:$MOCK_PORT" "$DSN" \
    | tee "$LOG_DIR/fe-defects.log"
  [ "${PIPESTATUS[0]}" -ne 0 ] && FAILED=1
fi

# ---------- 5. 故障注入 ----------
if [ "$ONLY" = "all" ] || [ "$ONLY" = "faults" ]; then
  say "5. 故障注入（SMTP 550 / 退避重试 / 不可重试直落 failed）"
  $PY "$REPO/scripts/e2e/verify_smtp_faults.py" "http://127.0.0.1:$SMTP_PORT" "$DSN_FAULT" "$LOG_DIR/smtp-sink.log" \
    | tee "$LOG_DIR/smtp-faults.log"
  [ "${PIPESTATUS[0]}" -ne 0 ] && FAILED=1
fi

say "汇总"
grep -h "SUMMARY\|通过 " "$LOG_DIR"/*.log 2>/dev/null | sed 's/^/  /'
echo
if [ "$FAILED" = "0" ]; then
  echo "  结果：全部断言通过"
else
  echo "  结果：存在失败项，详见 $LOG_DIR"
fi
exit "$FAILED"