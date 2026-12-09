#!/usr/bin/env bash
# ============================================================
# P1-1 构建竞态专项验证（本地，可重复）
#
# 缺陷：createCampaign 带 @Transactional，但构建任务在事务提交前
#       就交给了后台线程。构建线程是另一条连接，读不到未提交的
#       mail_batch 行，写 mail_batch_slice 时撞
#       mail_batch_slice_batch_id_fkey 外键违约 → 批次 build_status=failed
#       （QA 报告里的「随机卡住构建中 / 构建失败」即此）。
#
# 判据：
#   连续提交 N 个「立即发送」批次后，
#     A. build_status 必须全部进终态 done，failed = 0
#     B. 库内不得出现该外键违约的 last_error（旧缺陷的铁证）
#
# 用法： bash backend/verify_build_race.sh [N]
# 退出码：0 通过，1 复现到缺陷
# ============================================================
set -uo pipefail

TOOLS=${TOOLS:-/opt/data/tools}
APP=${APP:-$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)}
PORT=${PORT:-8095}
N=${1:-20}
JAR=$APP/target/mailops-demo-0.1.0.jar

PASS=0; FAIL=0
ok()  { PASS=$((PASS+1)); printf '  \033[32m✓\033[0m %s\n' "$1"; }
bad() { FAIL=$((FAIL+1)); printf '  \033[31m✗\033[0m %s\n    → %s\n' "$1" "${2:-}"; }
chk() { [ "$2" = "$3" ] && ok "$1" || bad "$1" "期望[$3] 实际[$2]"; }
grp() { printf '\n\033[36m════ %s ════\033[0m\n' "$1"; }

export JAVA_HOME=$TOOLS/jdk/jdk-21.0.13.1+2
export PATH=$JAVA_HOME/bin:$PATH

API="http://127.0.0.1:$PORT/api"
CK=/tmp/hv-race-ck.txt
rm -f $CK

q() { /opt/data/.venv/bin/python - "$1" <<'PY'
import sys, psycopg
with psycopg.connect("postgresql://mailops@127.0.0.1:5432/mailops") as c:
    r = c.execute(sys.argv[1]).fetchone()
    print("" if r is None else (r[0] if r[0] is not None else ""))
PY
}

ps -eo pid,args | grep "server.port=$PORT" | grep -v grep | awk '{print $1}' | xargs -r kill -9
sleep 1

grp "启动实例（端口 $PORT，显式开启演示数据源）"
MAIL_ALLOW_DEMO_SOURCE=true java -Xmx700m -jar "$JAR" --server.port=$PORT >/tmp/hv-race-app.log 2>&1 &
PID=$!
UP=0
for i in $(seq 1 40); do
  curl -s --max-time 1 "$API/health" >/dev/null 2>&1 && { UP=1; break; }
  sleep 1
done
chk "实例启动成功" "$UP" "1"
trap 'kill $PID 2>/dev/null; wait $PID 2>/dev/null; rm -f $CK /tmp/hv-race-*.json' EXIT

curl -s -o /dev/null -c $CK -b $CK -X POST "$API/auth/login" \
  -H 'Content-Type: application/json' -d '{"username":"admin","password":"Admin@12345"}' >/dev/null

cat >/tmp/hv-race-body.json <<JSON
{"name":"P1-1 竞态探测","type":"营销转化","subject":"【race】",
 "sender":"Milly Studio <no-reply@example.com>","segments":["high"],
 "excludeRules":{"unsubscribed":true,"internal":true},
 "scheduleType":"now","rate":10000,"priority":"normal","sliceSize":500,"confirmed":true,
 "blocks":[{"type":"text","id":"t1","on":true,"order":2,"content":"hi \${nickname}"}]}
JSON

grp "连续提交 $N 个立即发送批次（每批提交后立刻查构建状态）"
DONE=0; FAILED=0; OTHER=0
BATCHES=""
for k in $(seq 1 $N); do
  BN=$(curl -s -b $CK -X POST "$API/campaigns" -H 'Content-Type: application/json' \
       --data-binary @/tmp/hv-race-body.json | python3 -c 'import sys,json;print(json.load(sys.stdin).get("batchNo",""))' 2>/dev/null)
  if [ -z "$BN" ]; then OTHER=$((OTHER+1)); continue; fi
  BATCHES="$BATCHES $BN"
  # 等它进终态（最多 20 秒）；竞态是即时的，第一个查询就能看出问题
  ST=""
  for i in $(seq 1 20); do
    ST=$(q "select build_status from mail_batch where batch_no='$BN'")
    case "$ST" in done|failed) break;; esac
    sleep 1
  done
  case "$ST" in
    done)   DONE=$((DONE+1));;
    failed) FAILED=$((FAILED+1)); printf '  \033[31m!\033[0m %s build_status=failed\n' "$BN";;
    *)      OTHER=$((OTHER+1)); printf '  \033[31m!\033[0m %s 停在 build_status=%s（20s 无变化）\n' "$BN" "$ST";;
  esac
  sleep 1
done

chk "全部批次进入 done 终态" "$DONE" "$N"
chk "构建失败数为 0（旧缺陷会 ≥1）" "$FAILED" "0"

grp "库内证据：不得有 mail_batch_slice 外键违约"
BADFN=$(q "select count(*) from mail_batch where created_at > now() - interval '10 minutes' and coalesce(last_error,'') like '%mail_batch_slice_batch_id_fkey%'")
chk "无外键违约批次" "$BADFN" "0"
REMAIN=$(q "select count(*) from mail_batch where created_at > now() - interval '10 minutes' and build_status='building'")
chk "本轮无残留 building 批次" "$REMAIN" "0"

for BN in $BATCHES; do
  curl -s -b $CK -o /dev/null -X DELETE "$API/campaigns/$BN" 2>/dev/null
done
ok "探测批次已清理"

printf '\n════════════════════════════\n  通过 %d   失败 %d\n════════════════════════════\n' "$PASS" "$FAIL"
[ "$FAIL" = "0" ]
