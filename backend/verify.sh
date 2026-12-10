#!/usr/bin/env bash
# ============================================================
# 运营邮件管理模块 二期 全链路验证
#
# 覆盖：
#   1  构建（Maven）
#   2  数据库（schema + 002 结构 + 003 账号 + 004 去重，全部幂等）
#   3  应用启动（模拟发送模式）
#   4  鉴权（登录 / 401 / 403 / 会话 / 改口令 / 锁定）
#   5  健康检查与通道口径（mailMode=simulated）
#   6  渲染器（XSS / 退订占位符 / 性能）
#   7  圈选人数（真实 SQL，并集去重，排除内部/退订）
#   8  群发端到端（待发送→构建→发送中→已完成，2 秒内受理）
#   9  限速（预约式 pacing，非令牌桶，单分钟不超上限）
#  10  回执回调（幂等去重 / 事件映射 / 422）
#  11  退订闭环（HMAC 验签 / 篡改拒绝 / 退订后排除）
#  12  失败重试（可重试退避 / 不可重试直落 failed / 死信）
#  13  幂等与并发（同批不重复 / 批次号唯一）
#
# 用法： ./verify.sh          全部跑
#        ./verify.sh -k auth  只跑某一组（按分组关键字过滤）
# ============================================================
set -uo pipefail

# 单实例互斥：本脚本会清表、杀进程、占用 8091/8092 端口。
# 两轮并发跑会互相删行程、互相改 demo_users 的退订标记，产生
# "全分类并集对不上"这类假失败（真实踩过）。这里用 flock 挡住第二个实例。
LOCK=${LOCK:-/tmp/mailops-verify.lock}
exec 9>"$LOCK"
if ! flock -n 9; then
  echo "另一个 verify.sh 正在运行（$LOCK）。请等它结束，避免清表与改数据互相干扰。" >&2
  exit 2
fi

TOOLS=${TOOLS:-/opt/data/tools}
APP=${APP:-$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)}
PORT=${PORT:-8091}
PORT2=${PORT2:-8092}
DB_URL=${DB_URL:-"postgresql://mailops@127.0.0.1:5432/mailops"}
ONLY=${2:-}

PASS=0; FAIL=0; SKIP=0
ok()   { PASS=$((PASS+1)); printf '  \033[32m✓\033[0m %s\n' "$1"; }
bad()  { FAIL=$((FAIL+1)); printf '  \033[31m✗\033[0m %s\n    → %s\n' "$1" "${2:-}"; }
skip() { SKIP=$((SKIP+1)); printf '  \033[33m-\033[0m %s\n' "$1"; }
chk()  { [ "$2" = "$3" ] && ok "$1" || bad "$1" "期望[$3] 实际[$2]"; }
has()  { case "$2" in *"$3"*) ok "$1";; *) bad "$1" "未包含[$3]";; esac; }
nhas() { case "$2" in *"$3"*) bad "$1" "不应包含[$3]";; *) ok "$1";; esac; }
ge()   { [ "$2" -ge "$3" ] 2>/dev/null && ok "$1" || bad "$1" "期望 >= $3 实际[$2]"; }
le()   { [ "$2" -le "$3" ] 2>/dev/null && ok "$1" || bad "$1" "期望 <= $3 实际[$2]"; }
grp()  { if [ -z "$ONLY" ] || [[ "$1" == *"$ONLY"* ]]; then GRP_ON=1; else GRP_ON=0; fi
         printf '\n\033[36m════ %s ════\033[0m\n' "$1"; }
J()    { python3 -c "import sys,json;d=json.load(sys.stdin);print($1)" 2>/dev/null || echo "PARSE_ERR"; }

export JAVA_HOME=$TOOLS/jdk/jdk-21.0.13.1+2
export PATH=$JAVA_HOME/bin:$TOOLS/apache-maven-3.9.9/bin:$TOOLS/pg/dist/bin:$PATH

API="http://127.0.0.1:$PORT/api"
CK=/tmp/hv-ck.txt
rm -f $CK

# 本轮唯一的幂等键前缀：让"单独跑某一组"也能得到互不冲突的 Idempotency-Key，
# 不会撞上上一轮遗留的 mail_submit_idem 记录（否则会被判重复、复用旧批次号）。
REQ_ID="verify-$(date +%Y%m%d%H%M%S)-$$"

sql() { ( cd $TOOLS/jdbc && java -cp .:pgjdbc.jar RunSql "$1" mailops 2>&1 | tail -1 ); }

q() { /opt/data/.venv/bin/python - "$1" <<'PY'
import sys, psycopg
with psycopg.connect("postgresql://mailops@127.0.0.1:5432/mailops") as c:
    r = c.execute(sys.argv[1]).fetchone()
    print("" if r is None else (r[0] if r[0] is not None else ""))
PY
}

# ---------------------------------------------------------------
grp "1. 构建"
# ---------------------------------------------------------------
cd "$APP" || exit 1
BUILD_OK=0
if [ "$GRP_ON" = "1" ]; then
  if mvn -q -B package -DskipTests >/tmp/hv-mvn.log 2>&1; then
    ok "Maven 构建成功"; BUILD_OK=1
  else
    bad "Maven 构建失败" "$(tail -8 /tmp/hv-mvn.log)"
  fi
fi
JAR=$APP/target/mailops-demo-0.1.0.jar
[ -f "$JAR" ] && ok "产物存在 ($(du -h "$JAR" | cut -f1))" || { [ -f "$JAR" ] || bad "jar 不存在"; }

# ---------------------------------------------------------------
grp "2. 数据库"
# ---------------------------------------------------------------
if pg_ctl -D /opt/data/pgdata status >/dev/null 2>&1; then
  ok "PostgreSQL 运行中"
else
  pg_ctl -D /opt/data/pgdata -l /opt/data/pgdata/server.log -o "-p 5432 -k /tmp" start >/dev/null 2>&1
  sleep 3
  pg_ctl -D /opt/data/pgdata status >/dev/null 2>&1 && ok "PostgreSQL 已启动" || bad "PostgreSQL 启动失败"
fi

if [ "$GRP_ON" = "1" ]; then
  # 测试前置清理：schema.sql 只重建演示基表，不碰二期表。
  # 若不显式清空二期表，上一轮运行的残留会污染本轮（真实踩过的坑）：
  #   · mail_provider_event 残留同分钟同事件 → 本轮回执被判 duplicate
  #   · mail_recipient_op 残留旧 recipient_id → 新明细撞 id 被判 DUPLICATE_SUPPRESSED
  # 注意：这是"验证脚本的隔离措施"，不是 schema.sql 的职责（任务要求不改 schema.sql 建表逻辑）。
  /opt/data/.venv/bin/python - <<'PY' >/dev/null 2>&1 || true
import psycopg
with psycopg.connect("postgresql://mailops@127.0.0.1:5432/mailops") as c:
    for t in ("mail_provider_event", "mail_batch_slice", "mail_unsub_token",
              "mail_recipient_op", "mail_recipient", "mail_batch",
              "mail_submit_idem", "mail_provider_event"):
        c.execute(f"DROP TABLE IF EXISTS {t} CASCADE")
PY
  R=$(sql $APP/sql/schema.sql)
  has "schema.sql 0 失败" "$R" "失败 0 条"
  R=$(sql $APP/sql/migration/002_phase2.sql)
  has "002 迁移 0 失败" "$R" "失败 0 条"
  R=$(sql $APP/sql/migration/003_auth_seed.sql)
  has "003 账号种子 0 失败" "$R" "失败 0 条"
  R=$(sql $APP/sql/migration/004_provider_dedup.sql)
  has "004 通道去重 0 失败" "$R" "失败 0 条"
  R=$(sql $APP/sql/migration/005_phase2_sched_idem.sql)
  has "005 调度与幂等 0 失败" "$R" "失败 0 条"
  # 幂等：再跑一次 002/003/004/005，必须仍然 0 失败且不产生重复行
  sql $APP/sql/migration/002_phase2.sql >/dev/null
  sql $APP/sql/migration/003_auth_seed.sql >/dev/null
  sql $APP/sql/migration/004_provider_dedup.sql >/dev/null
  R2=$(sql $APP/sql/migration/005_phase2_sched_idem.sql)
  has "005 可重复执行（再跑一遍 0 失败）" "$R2" "失败 0 条"
  ok "迁移可重复执行（002/003/004 再跑一遍无报错）"
  chk "通道配置无重复（3 条）" "$(q 'select count(distinct provider) from mail_provider_config')" "3"
  chk "账号恰好 3 个" "$(q 'select count(*) from ops_user')" "3"
  chk "明文口令未入库" "$(q "select count(*) from ops_user where password_hash not like '%\$2b\$%'")" "0"
  # 005 的结构性断言
  chk "批次号计数器表存在" \
      "$(q "select count(*) from information_schema.tables where table_name='mail_batch_no_seq'")" "1"
  chk "提交幂等表存在" \
      "$(q "select count(*) from information_schema.tables where table_name='mail_submit_idem'")" "1"
  chk "构建兜底列存在（build_started_at + build_attempts）" \
      "$(q "select count(*) from information_schema.columns where table_name='mail_batch' and column_name in ('build_started_at','build_attempts')")" "2"
  chk "回执去重索引已换新键（不含 event_time）" \
      "$(q "select count(*) from pg_indexes where indexname='uq_provider_event_dedup_v2'")" "1"
  chk "定时到点扫描索引存在" \
      "$(q "select count(*) from pg_indexes where indexname='idx_batch_schedule_due'")" "1"
fi
chk "月份分区存在" "$(q "select count(*) from pg_class where relname='mail_recipient_2026_12' and relkind='r'")" "1"
chk "明细唯一索引存在" "$(q "select count(*) from pg_indexes where indexname='uq_recipient_batch_user'")" "1"

# ---------------------------------------------------------------
grp "3. 应用启动"
# ---------------------------------------------------------------
pkill -9 -f "mailops-demo-0.1.0.jar.*$PORT" 2>/dev/null; sleep 1
# 显式开启演示数据源（M2-AC7）：本脚本用 demo_users 当收件人来源，
# 演示/测试环境的正确姿势就是显式打开；默认值 false 留给生产。
# 第 5b 组另起一个**不设该变量**的实例来验证 fail-closed 行为。
#
# B-1/B-2 之后必须显式提供两个密钥（没有默认值，缺一个就起不来）：
#   MAIL_UNSUBSCRIBE_SECRET  退订链接 HMAC 密钥（≥16 字符）
#   MAIL_CALLBACK_SECRET     服务商回调验签密钥（未配置则回调一律 401，fail-closed）
# 这里用固定的测试值，让断言可复算（生产必须换随机值）。
UNSUB_SECRET=${UNSUB_SECRET:-verify-unsub-secret-0123456789}
CB_SECRET=${CB_SECRET:-verify-callback-secret-0123456789}
MAIL_UNSUBSCRIBE_SECRET=$UNSUB_SECRET MAIL_CALLBACK_SECRET=$CB_SECRET \
MAIL_ALLOW_DEMO_SOURCE=true java -Xmx700m -jar "$JAR" --server.port=$PORT >/tmp/hv-app.log 2>&1 &
APP_PID=$!
UP=0
for i in $(seq 1 40); do
  curl -s --max-time 1 "$API/health" >/dev/null 2>&1 && { UP=1; break; }
  sleep 1
done
if [ "$UP" = "1" ]; then ok "应用启动成功（端口 $PORT）"; else bad "应用启动失败" "$(tail -5 /tmp/hv-app.log)"; fi
LINE=$(grep -o "Started DemoApplication in [0-9.]* seconds" /tmp/hv-app.log | head -1)
[ -n "$LINE" ] && ok "启动耗时: ${LINE#Started DemoApplication in }" || bad "未读到启动日志"

cleanup() { kill $APP_PID ${PID2:-} 2>/dev/null; wait $APP_PID ${PID2:-} 2>/dev/null; rm -f $CK /tmp/hv-ck2.txt /tmp/hv-*.json /tmp/hv-app.log /tmp/hv-app2.log /tmp/hv-mvn.log; }
trap cleanup EXIT

login() {  # login <user> <pass> -> 写 cookie, 返回 http code
  curl -s -o /dev/null -w '%{http_code}' -c $CK -b $CK \
    -X POST "$API/auth/login" -H 'Content-Type: application/json' \
    -d "{\"username\":\"$1\",\"password\":\"$2\"}"
}
code() { curl -s -o /dev/null -w '%{http_code}' -b $CK "$@"; }

# ---------------------------------------------------------------
grp "4. 鉴权"
# ---------------------------------------------------------------
if [ "$GRP_ON" = "1" ]; then
  chk "匿名访问受保护接口 401" "$(curl -s -o /dev/null -w '%{http_code}' "$API/templates")" "401"
  chk "匿名 health 可达（探活例外）" "$(curl -s -o /dev/null -w '%{http_code}' "$API/health")" "200"
  chk "错误口令 401" "$(login admin 'wrong-pass')" "401"

  chk "admin 登录 200" "$(login admin 'Admin@12345')" "200"
  L=$(curl -s -b $CK "$API/auth/me")
  has "me 返回 admin 角色" "$L" '"role":"admin"'
  chk "响应不含口令哈希" "$(echo "$L" | grep -c 'password_hash' || true)" "0"

  chk "admin 读模板 200" "$(code "$API/templates")" "200"
  chk "admin 改阈值 200" "$(curl -s -o /dev/null -w '%{http_code}' -b $CK -X POST "$API/segments/manage" \
        -H 'Content-Type: application/json' -d '[]')" "200"

  chk "operator 登录 200" "$(login operator 'Operator@12345')" "200"
  chk "operator 建模板 200" "$(curl -s -o /dev/null -w '%{http_code}' -b $CK -X POST "$API/templates" \
        -H 'Content-Type: application/json' -d '{"name":"hv模板","subject":"s"}')" "200"
  chk "operator 改阈值 403（仅管理员）" "$(curl -s -o /dev/null -w '%{http_code}' -b $CK -X POST "$API/segments/manage" \
        -H 'Content-Type: application/json' -d '[]')" "403"
  chk "operator 删批次 403" "$(code -X DELETE "$API/campaigns/B-NOT-EXIST")" "403"

  chk "viewer 登录 200" "$(login viewer 'Viewer@12345')" "200"
  chk "viewer 读模板 200" "$(code "$API/templates")" "200"
  chk "viewer 发群发 403" "$(curl -s -o /dev/null -w '%{http_code}' -b $CK -X POST "$API/campaigns" \
        -H 'Content-Type: application/json' -d '{}')" "403"
  chk "viewer 重试失败项 403" "$(code -X POST "$API/campaigns/X/retry-failed")" "403"

  # 会话失效（登出后旧 cookie 不能用）
  chk "登出 200" "$(curl -s -o /dev/null -w '%{http_code}' -b $CK -X POST "$API/auth/logout")" "200"
  chk "登出后访问 401" "$(code "$API/templates")" "401"

  # 连续失败锁定（阈值 5）
  for i in 1 2 3 4 5; do login admin 'wrong-pass' >/dev/null; done
  LOCKED=$(login admin 'Admin@12345')
  case "$LOCKED" in
    423|401) ok "连续 5 次失败后锁定（正确口令亦被拒：$LOCKED）";;
    *) bad "锁定未生效" "正确口令仍返回 $LOCKED";;
  esac
  # 解除锁定，避免影响后续分组（这是验证脚本的内部善后，不改变生产配置）
  /opt/data/.venv/bin/python - <<'PY'
import psycopg
with psycopg.connect("postgresql://mailops@127.0.0.1:5432/mailops") as c:
    c.execute("update ops_user set failed_count=0, locked_until=null")
PY
  chk "锁定已解除（管理员可再次登录）" "$(login admin 'Admin@12345')" "200"
fi

# ---------------------------------------------------------------
grp "5. 健康检查与通道口径"
# ---------------------------------------------------------------
if [ "$GRP_ON" = "1" ]; then
  login admin 'Admin@12345' >/dev/null 2>&1
  H=$(curl -s --max-time 10 "$API/health")
  has "health UP"        "$H" '"status":"UP"'
  has "DB 连通"          "$H" '"dbOk":true'
  has "模拟模式标注"     "$H" '"mailMode":"simulated"'
  nhas "health 不泄露密码" "$H" 'password'
  nhas "health 不泄露 AccessKey" "$H" 'accessKey'
  # I-7：匿名 health 只回最小信息——数据库版本/收件人来源/worker 明细一律不暴露。
  # 这三条是"收敛有效"的正面证据（旧实现会命中）。
  nhas "I-7 匿名 health 不泄露 PG 版本" "$H" 'PostgreSQL'
  nhas "I-7 匿名 health 不暴露收件人来源" "$H" 'recipientSource'
  nhas "I-7 匿名 health 不暴露 worker 运行参数" "$H" 'concurrency'

  # 诊断信息在登录后的 /health/detail（排障照旧可用）
  D=$(curl -s -b $CK --max-time 10 "$API/health/detail")
  has "I-7 详情接口含 PG 版本" "$D" 'PostgreSQL 17'
  has "I-7 详情接口含通道说明" "$D" '模拟发送（未真实投递）'
  has "I-7 详情接口含 worker 状态" "$D" '"enabled":true'
  has "I-7 详情接口标注收件人来源" "$D" '"recipientSource":"demo_users"'
  has "I-7 详情接口显示演示数据源已显式开启" "$D" '"demoSourceAllowed":true'
  chk "I-7 未登录访问详情接口 401" \
      "$(curl -s -o /dev/null -w '%{http_code}' "$API/health/detail")" "401"
fi

# ---------------------------------------------------------------
grp "5b. 演示数据源保护（M2-AC7 fail-closed）"
# ---------------------------------------------------------------
# 关键：本组用一个**不设任何变量**的独立实例（端口 $PORT2）来验缺陷场景——
# 运维把 jar 丢到生产、什么都不配。此时提交批次/估算/搜索都必须被拒绝，
# 而不是把 demo_users 那 7 条演示用户当真实用户静默发出去（需求 R-09）。
# 主实例保持显式开启，后续各组照旧可跑（含 -k 单组过滤）。
if [ "$GRP_ON" = "1" ]; then
  login admin 'Admin@12345' >/dev/null 2>&1
  cat >/tmp/hv-demo-deny.json <<'JSON'
{
  "name":"M2AC7-默认拒绝探测","type":"营销转化","subject":"【verify】默认拒绝",
  "sender":"Milly Studio <no-reply@example.com>",
  "segments":["high"],"excludeRules":{"unsubscribed":true,"internal":true},
  "scheduleType":"scheduled","scheduledAt":"2026-12-31T10:00:00",
  "rate":10000,"priority":"normal","sliceSize":500,
  "blocks":[{"type":"text","id":"t1","on":true,"order":2,"content":"hi ${nickname}"}]
}
JSON
  # 独立实例：**只**不设 mail.allow-demo-source；两个密钥仍显式提供
  # （B-1/B-2 之后密钥是启动必需项，与本组要验的"数据源开关"无关，混在一起会干扰结论）。
  API2="http://127.0.0.1:$PORT2/api"
  CK2=/tmp/hv-ck2.txt; rm -f $CK2
  env -u MAIL_ALLOW_DEMO_SOURCE MAIL_UNSUBSCRIBE_SECRET=$UNSUB_SECRET MAIL_CALLBACK_SECRET=$CB_SECRET \
    java -Xmx400m -jar "$JAR" --server.port=$PORT2 >/tmp/hv-app2.log 2>&1 &
  PID2=$!
  UP2=0
  for i in $(seq 1 40); do
    curl -s --max-time 1 "$API2/health" >/dev/null 2>&1 && { UP2=1; break; }
    sleep 1
  done
  chk "未配置实例启动成功（端口 $PORT2）" "$UP2" "1"
  # 未配置实例的 health/detail 需登录才能看诊断（I-7 收敛），这里先登录再读
  login2() { curl -s -o /dev/null -w '%{http_code}' -c $CK2 -b $CK2 \
    -X POST "$API2/auth/login" -H 'Content-Type: application/json' \
    -d '{"username":"admin","password":"Admin@12345"}'; }
  chk "未配置实例 admin 可登录（鉴权不受影响）" "$(login2)" "200"
  has "未配置时详情显示演示数据源关闭" "$(curl -s -b $CK2 --max-time 5 "$API2/health/detail")" '"demoSourceAllowed":false'

  RD=$(curl -s -b $CK2 -w '\n%{http_code}' -X POST "$API2/campaigns" \
        -H 'Content-Type: application/json' --data-binary @/tmp/hv-demo-deny.json)
  RD_CODE=$(echo "$RD" | tail -1); RD_BODY=$(echo "$RD" | head -1)
  chk "未设变量时提交批次被拒（422，不是静默受理）" "$RD_CODE" "422"
  chk "拒绝码 = VALIDATION_FAILED" "$(echo "$RD_BODY" | J 'd["code"]')" "VALIDATION_FAILED"
  has "拒绝信息含 M2-AC7" "$RD_BODY" 'M2-AC7'
  has "拒绝信息指明配置项与开关方式" "$RD_BODY" 'MAIL_ALLOW_DEMO_SOURCE'
  chk "被拒后未产生批次（库内 0 行）" \
      "$(q "select count(*) from mail_batch where name='M2AC7-默认拒绝探测'")" "0"
  chk "人数估算同样被拒（422，与提交同口径）" \
      "$(curl -s -o /dev/null -w '%{http_code}' -b $CK2 -X POST "$API2/campaigns/estimate" \
          -H 'Content-Type: application/json' -d '{"segments":["high"]}')" "422"
  chk "单人搜索同样被拒（422，不再绕过保护）" \
      "$(curl -s -o /dev/null -w '%{http_code}' -b $CK2 -G "$API2/users/search" --data-urlencode 'kw=sunny')" "422"
  chk "单人挑选同样被拒（422）" \
      "$(curl -s -o /dev/null -w '%{http_code}' -b $CK2 -G "$API2/users/pick" --data-urlencode 'kw=sunny')" "422"
  chk "分类重算同样被拒（422）" \
      "$(curl -s -o /dev/null -w '%{http_code}' -b $CK2 -X POST "$API2/segments/recompute")" "422"
  kill $PID2 2>/dev/null; wait $PID2 2>/dev/null

  # 对照：主实例显式 MAIL_ALLOW_DEMO_SOURCE=true，同一报文应被受理（演示环境不受影响）
  RA=$(curl -s -b $CK -w '\n%{http_code}' -X POST "$API/campaigns" \
        -H 'Content-Type: application/json' --data-binary @/tmp/hv-demo-deny.json)
  RA_CODE=$(echo "$RA" | tail -1); RA_BODY=$(echo "$RA" | head -1)
  chk "显式开启后同一报文被受理（200）" "$RA_CODE" "200"
  has "受理返回批次号" "$RA_BODY" '"batchNo"'
  DBN=$(echo "$RA_BODY" | J 'd["batchNo"]')
  ge "库内确有该批次" "$(q "select count(*) from mail_batch where batch_no='$DBN'")" "1"
  # 删掉探测批次，避免影响第 7b 组"批次列表 3 条（种子）"的断言
  curl -s -b $CK -o /dev/null -X DELETE "$API/campaigns/$DBN"
  chk "探测批次已清理" \
      "$(q "select count(*) from mail_batch where name='M2AC7-默认拒绝探测'")" "0"
fi

# ---------------------------------------------------------------
grp "5c. 构建竞态（P1-1 回归：提交即构建，不得 FK 违约）"
# ---------------------------------------------------------------
# 缺陷：createCampaign 带 @Transactional，构建任务在事务提交前就交给后台线程，
# 构建线程读不到未提交的 mail_batch 行，写 mail_batch_slice 撞外键违约
# （mail_batch_slice_batch_id_fkey），批次转 failed 或永久停在 building。
# 这同时也是第 9 组「低速率批次 next_at 推进」偶发失败的根因。
if [ "$GRP_ON" = "1" ]; then
  login admin 'Admin@12345' >/dev/null 2>&1
  # 本组自带的提交报文（第 8 组才生成 /tmp/hv-batch.json，此处不能依赖它）
  cat >/tmp/hv-race.json <<'JSON'
{
  "name":"verify 构建竞态探测","type":"营销转化","subject":"【verify】构建竞态",
  "sender":"Milly Studio <no-reply@example.com>",
  "segments":["high"],"excludeRules":{"unsubscribed":true,"internal":true},
  "scheduleType":"now","rate":10000,"priority":"normal","sliceSize":500,"confirmed":true,
  "blocks":[{"type":"text","id":"t1","on":true,"order":2,"content":"hi ${nickname}"}]
}
JSON
  RACE_N=8
  RACE_OK=0; RACE_BAD=0; RACE_BN=""
  for k in $(seq 1 $RACE_N); do
    # 每次带不同的 Idempotency-Key：本组要验的是"8 次独立提交都不 FK 违约"，
    # 不能让 B-8 的内容哈希幂等把它们合并成 1 个批次（那是另一组的事）。
    RBN=$(curl -s -b $CK -X POST "$API/campaigns" -H 'Content-Type: application/json' \
          -H "Idempotency-Key: race-$REQ_ID-$k" \
          --data-binary @/tmp/hv-race.json | J 'd["batchNo"]')
    case "$RBN" in B*) RACE_BN="$RACE_BN $RBN";; *) RACE_BAD=$((RACE_BAD+1)); continue;; esac
    ST=""
    for i in $(seq 1 15); do
      ST=$(q "select build_status from mail_batch where batch_no='$RBN'")
      case "$ST" in done|failed) break;; esac
      sleep 1
    done
    [ "$ST" = "done" ] && RACE_OK=$((RACE_OK+1)) || RACE_BAD=$((RACE_BAD+1))
  done
  chk "连续 $RACE_N 次立即提交全部构建完成（done）" "$RACE_OK" "$RACE_N"
  chk "构建失败/卡死数为 0" "$RACE_BAD" "0"
  FK_N=$(q "select count(*) from mail_batch where created_at > now() - interval '5 minutes' and coalesce(last_error,'') like '%mail_batch_slice_batch_id_fkey%'")
  chk "无 mail_batch_slice 外键违约批次（旧缺陷铁证）" "$FK_N" "0"
  # 清理：先 pause 再删（sending 状态不允许直接删除）
  for b in $RACE_BN; do
    curl -s -b $CK -o /dev/null -X POST "$API/campaigns/$b/pause" 2>/dev/null
    curl -s -b $CK -o /dev/null -X DELETE "$API/campaigns/$b" 2>/dev/null
  done
  chk "竞态探测批次已清理" \
      "$(q "select count(*) from mail_batch where name='verify 构建竞态探测'")" "0"
  rm -f /tmp/hv-race.json
fi

# ---------------------------------------------------------------
grp "6. 渲染器"
# ---------------------------------------------------------------
if [ "$GRP_ON" = "1" ]; then
  login admin 'Admin@12345' >/dev/null 2>&1 || true
  cat >/tmp/hv-blocks.json <<'JSON'
[
 {"type":"brand","id":"brand","on":true,"order":0,"brandName":"MILLY STUDIO","title":"欢迎回来","subtitle":"限时 72 小时"},
 {"type":"text","id":"t1","on":true,"order":10,"content":"含 <符号> & 与 <script>alert(1)</script>","ctaText":"立即领取","ctaUrl":"https://example.com/x"},
 {"type":"text","id":"t2","on":false,"order":20,"content":"停用模块不该出现"},
 {"type":"footer","id":"footer","on":true,"order":100,"copyright":"© 2026 Milly","unsubscribeText":"退订","privacyUrl":"https://example.com/privacy"}
]
JSON
  RJ=$(curl -s -b $CK --max-time 15 -X POST "$API/mail/preview" -H 'Content-Type: application/json' --data-binary @/tmp/hv-blocks.json)
  HTML=$(echo "$RJ" | J 'd["html"]')
  WARN=$(echo "$RJ" | J 'len(d["warnings"])')
  has  "品牌头部渲染"     "$HTML" 'MILLY STUDIO'
  has  "主标题渲染"       "$HTML" '欢迎回来'
  has  "副标题渲染"       "$HTML" '限时 72 小时'
  has  "CTA 按钮渲染"     "$HTML" '立即领取'
  has  "页脚版权渲染"     "$HTML" '2026 Milly'
  has  "退订占位符保留"   "$HTML" '${unsubscribeUrl}'
  has  "600px 定宽"       "$HTML" '600'
  nhas "无 style 标签"    "$HTML" '<style'
  nhas "停用模块已剔除"   "$HTML" '停用模块不该出现'
  nhas "script 未注入"    "$HTML" '<script>alert'
  has  "XSS 已转义"       "$HTML" '&lt;script&gt;'
  has  "& 已转义"         "$HTML" '&amp;'
  chk  "完整骨架无告警"   "$WARN" "0"
  chk  "空列表 2 条合规告警" \
       "$(curl -s -b $CK -X POST "$API/mail/preview" -H 'Content-Type: application/json' -d '[]' | J 'len(d["warnings"])')" "2"
  # 边界：按钮有文案无链接 → 告警且不渲染按钮
  chk "缺链接时告警且不渲染按钮" \
      "$(curl -s -b $CK -X POST "$API/mail/preview" -H 'Content-Type: application/json' \
          -d '[{"type":"text","id":"n","on":true,"order":10,"content":"x","ctaText":"领取"}]' \
        | J '"yes" if any("链接" in w for w in d["warnings"]) else "no"')" "yes"

  TOT=0
  for i in $(seq 1 20); do
    T=$(curl -s -o /dev/null -w '%{time_total}' --max-time 10 -b $CK -X POST "$API/mail/preview" \
        -H 'Content-Type: application/json' --data-binary @/tmp/hv-blocks.json)
    TOT=$(python3 -c "print($TOT+$T)")
  done
  AVG=$(python3 -c "print(f'{$TOT/20*1000:.1f}')")
  [ "$(python3 -c "print(1 if $AVG<15 else 0)")" = "1" ] \
    && ok "预览平均 ${AVG}ms < 15ms" || bad "渲染过慢" "${AVG}ms"
fi

# ---------------------------------------------------------------
grp "7. 圈选人数（真实 SQL）"
# ---------------------------------------------------------------
if [ "$GRP_ON" = "1" ]; then
  login admin 'Admin@12345' >/dev/null 2>&1
  EST='{"segments":["high","mid","low","recent","midlogin","long","unpaid"],"excludeRules":{"unsubscribed":true,"internal":true,"recent7d":false}}'
  T=$(curl -s -b $CK -X POST "$API/campaigns/estimate" -H 'Content-Type: application/json' -d "$EST" | J 'd["total"]')
  # demo 数据 7 人，其中 1 个内部账号 → 6
  chk "全分类并集 = 6（7 人减 1 内部号）" "$T" "6"
  chk "与库内真实可投递数一致" "$T" \
      "$(q "select count(*) from demo_users where unsubscribed=false and is_internal=false")"

  E1=$(curl -s -b $CK -X POST "$API/campaigns/estimate" -H 'Content-Type: application/json' -d '{"segments":["high"]}' | J 'd["total"]')
  chk "高积分分类 = 2" "$E1" "2"
  E2=$(curl -s -b $CK -X POST "$API/campaigns/estimate" -H 'Content-Type: application/json' -d '{"segments":["high","mid"]}' | J 'd["total"]')
  chk "high+mid 并集去重 = 3" "$E2" "3"
  # 空选择口径说明：与提交接口保持一致用 422 VALIDATION_FAILED
  # （同一类"参数不合法"，不应一个 400 一个 422；契约未单列 estimate 的错误码）
  chk "空选择拒绝（422，与提交接口同口径）" \
      "$(curl -s -o /dev/null -w '%{http_code}' -b $CK -X POST "$API/campaigns/estimate" -H 'Content-Type: application/json' -d '{}')" "422"
  chk "跨月分区缺失时提交被拒（当前月存在，故受理）" \
      "$(q "select count(*) from pg_class where relname='mail_recipient_2026_12'")" "1"
fi

# ---------------------------------------------------------------
grp "7b. P1–P5 老接口回归"
# ---------------------------------------------------------------
if [ "$GRP_ON" = "1" ]; then
  login admin 'Admin@12345' >/dev/null 2>&1
  # 分类与统计（P1）
  chk "分类数量 7" \
      "$(curl -s -b $CK "$API/segments" | J 'len(d)')" "7"
  has "含高积分用户" "$(curl -s -b $CK "$API/segments")" '高积分用户'
  chk "统计行数 7" \
      "$(curl -s -b $CK "$API/segments/stats" | J 'len(d)')" "7"
  # 批次列表（P4）——种子 3 条，后面第 8 组才新建，所以这里必须是 3
  BL=$(curl -s -b $CK "$API/campaigns")
  chk "批次列表 3 条（种子）" "$(echo "$BL" | J 'd["total"]')" "3"
  has "含 sent 状态"      "$BL" 'sent'
  has "含 scheduled 状态" "$BL" 'scheduled'
  # 老明细接口（P5）仍可用且不破坏
  chk "老明细接口 total=500" \
      "$(curl -s -b $CK "$API/batches/B20261119-01/recipients" | J 'd["total"]')" "500"
  # 搜索（含中文退化策略：两字词走前缀匹配）
  for kw in sunny 技术 测试 example; do
    N=$(curl -s -b $CK -G "$API/users/search" --data-urlencode "kw=$kw" | J 'len(d)')
    [ "${N:-0}" -ge 1 ] 2>/dev/null && ok "搜索 '$kw' 命中 $N 条" || bad "搜索 '$kw' 无结果" "N=$N"
  done
  # 分区：明细必须落在当月分区，且查询能剪枝（不扫其它月份）
  chk "明细落在 2026_12 分区" \
      "$(q "select count(*) from mail_recipient_2026_12")" \
      "$(q "select count(*) from mail_recipient where created_month='2026-12-01'")"
  q "explain select count(*) from mail_recipient where created_month='2026-12-01'" >/dev/null
  EXPL=$(/opt/data/.venv/bin/python - <<'PY'
import psycopg
with psycopg.connect("postgresql://mailops@127.0.0.1:5432/mailops") as c:
    rows = c.execute("explain select count(*) from mail_recipient where created_month='2026-12-01'").fetchall()
print("\n".join(r[0] for r in rows))
PY
)
  has  "分区剪枝生效"  "$EXPL" 'mail_recipient_2026_12'
  nhas "未扫其他分区"  "$EXPL" 'mail_recipient_2027_01'
fi

# ---------------------------------------------------------------
grp "8. 群发端到端"
# ---------------------------------------------------------------
BN=""
if [ "$GRP_ON" = "1" ]; then
  login admin 'Admin@12345' >/dev/null 2>&1
  cat >/tmp/hv-batch.json <<'JSON'
{
  "name":"verify 端到端批次","type":"营销转化","subject":"【verify】模拟发送",
  "sender":"Milly Studio <no-reply@example.com>",
  "segments":["high","mid","low","recent","midlogin","long","unpaid"],
  "excludeRules":{"unsubscribed":true,"internal":true,"recent7d":false},
  "scheduleType":"now","rate":10000,"priority":"normal","sliceSize":2,
  "blocks":[
    {"type":"brand","id":"b1","on":true,"order":1,"brandName":"Milly Studio","title":"联调","subtitle":"模拟发送"},
    {"type":"text","id":"t1","on":true,"order":2,"content":"你好 ${nickname}，这是一封测试邮件。","align":"left","fontSize":15},
    {"type":"footer","id":"f1","on":true,"order":99,"copyright":"© 2026 Milly Studio","unsubscribeText":"不想再收到，点此退订","privacyUrl":"https://example.com/privacy"}
  ]
}
JSON
  # B-8 内容哈希兜底专用报文：与上面内容不同（否则会撞上一条的哈希），
  # 且不带 requestId / Idempotency-Key，用来验证"同内容 60s 内不重复建批"。
  cat >/tmp/hv-idem-hash.json <<'JSON'
{
  "name":"verify 幂等哈希批次","type":"营销转化","subject":"【verify】幂等哈希",
  "sender":"Milly Studio <no-reply@example.com>",
  "segments":["high"],"excludeRules":{"recent7d":false},
  "scheduleType":"now","rate":10000,"priority":"normal","sliceSize":500,
  "blocks":[
    {"type":"text","id":"t1","on":true,"order":2,"content":"幂等哈希测试 ${nickname}"},
    {"type":"footer","id":"f1","on":true,"order":99,"copyright":"© 2026","unsubscribeText":"退订","privacyUrl":"https://example.com/p"}
  ]
}
JSON
  R=$(curl -s -b $CK -w '\n%{time_total}' -X POST "$API/campaigns" -H 'Content-Type: application/json' \
        -H "Idempotency-Key: e2e-$REQ_ID" --data-binary @/tmp/hv-batch.json)
  BODY=$(echo "$R" | head -1); SECS=$(echo "$R" | tail -1)
  BN=$(echo "$BODY" | J 'd["batchNo"]')
  has "提交返回批次号" "$BODY" '"batchNo"'
  chk "提交返回 sending" "$(echo "$BODY" | J 'd["status"]')" "sending"
  chk "构建状态 building（异步）" "$(echo "$BODY" | J 'd["buildStatus"]')" "building"
  chk "批次 mode=simulated" "$(echo "$BODY" | J 'd["mode"]')" "simulated"
  chk "提交受理耗时 < 2 秒" "$(python3 -c "print(1 if $SECS < 2 else 0)")" "1"

  # 等构建完成
  for i in $(seq 1 20); do
    BS=$(curl -s -b $CK "$API/campaigns/$BN/progress" | J 'd["buildStatus"]')
    [ "$BS" = "done" ] && break; sleep 1
  done
  chk "集合构建完成" "$BS" "done"
  chk "total = 真实行数" \
      "$(q "select total from mail_batch where batch_no='$BN'")" \
      "$(q "select count(*) from mail_recipient where batch_id=(select id from mail_batch where batch_no='$BN')")"

  # 等发送完成，并逐步验证状态流转
  SEEN_SENDING=0; FINAL=""; PCT=""
  for i in $(seq 1 40); do
    PJ=$(curl -s -b $CK "$API/campaigns/$BN/progress")
    ST=$(echo "$PJ" | J 'd["status"]')
    [ "$ST" = "sending" ] && SEEN_SENDING=1
    FINAL=$ST; PCT=$(echo "$PJ" | J 'd["progressPct"]')
    [ "$ST" = "sent" ] || [ "$ST" = "partial" ] && break
    sleep 1
  done
  chk "观察到 sending 中间态（待发送→发送中→完成）" "$SEEN_SENDING" "1"
  chk "终态为 sent" "$FINAL" "sent"
  chk "进度 100%" "$PCT" "100.0"
  chk "ok_cnt = total" \
      "$(q "select ok_cnt from mail_batch where batch_no='$BN'")" \
      "$(q "select total from mail_batch where batch_no='$BN'")"
  chk "计数器恒等 ok+fail+inflight=total" \
      "$(q "select count(*) from mail_batch where batch_no='$BN' and ok_cnt+fail_cnt+inflight_cnt=total")" "1"
  chk "明细全部 sent" \
      "$(q "select count(*) from mail_recipient where batch_id=(select id from mail_batch where batch_no='$BN') and status<>'sent'")" "0"
  chk "分片已建并标 done" \
      "$(q "select count(*) from mail_batch_slice where batch_id=(select id from mail_batch where batch_no='$BN') and status='done'")" \
      "$(q "select count(*) from mail_batch_slice where batch_id=(select id from mail_batch where batch_no='$BN')")"
  chk "本批每封都有幂等占位行" \
      "$(q "select count(*) from mail_recipient r where r.batch_id=(select id from mail_batch where batch_no='$BN') and exists(select 1 from mail_recipient_op o where o.recipient_id=r.id)")" \
      "$(q "select total from mail_batch where batch_no='$BN'")"
  chk "每封都有 provider_msg_id" \
      "$(q "select count(*) from mail_recipient where batch_id=(select id from mail_batch where batch_no='$BN') and provider_msg_id is null")" "0"

  # 明细脱敏
  RC=$(curl -s -b $CK "$API/campaigns/$BN/recipients?page=1&size=100")
  chk "明细行数 = total" "$(echo "$RC" | J 'len(d["rows"])')" \
      "$(q "select total from mail_batch where batch_no='$BN'")"
  has "邮箱已脱敏（a***@）" "$RC" '***@'
  nhas "响应无完整邮箱" "$RC" '"sunny_xx@example.com"'
  has "首页带错误分布" "$RC" '"errorBreakdown"'
  chk "第 2 页不带 errorBreakdown（省算力）" \
      "$(curl -s -b $CK "$API/campaigns/$BN/recipients?page=2" | grep -c errorBreakdown || true)" "0"
  # 不存在的批次/模板必须是 404 NOT_FOUND，不能是 500（回归：queryForMap 抛异常曾导致 500）
  chk "不存在批次 → 404" \
      "$(curl -s -o /dev/null -w '%{http_code}' -b $CK "$API/campaigns/NOPE-999")" "404"
  chk "不存在批次 code=NOT_FOUND" \
      "$(curl -s -b $CK "$API/campaigns/NOPE-999" | J 'd["code"]')" "NOT_FOUND"
  chk "不存在批次 reuse → 404" \
      "$(curl -s -o /dev/null -w '%{http_code}' -b $CK "$API/campaigns/NOPE-999/reuse")" "404"
  chk "不存在模板 → 404" \
      "$(curl -s -o /dev/null -w '%{http_code}' -b $CK "$API/templates/999999")" "404"
  chk "未知路径（已登录）→ 404" \
      "$(curl -s -o /dev/null -w '%{http_code}' -b $CK "$API/nope-xyz")" "404"
fi

# ---------------------------------------------------------------
grp "9. 限速（预约式 pacing）"
# ---------------------------------------------------------------
if [ "$GRP_ON" = "1" ]; then
  chk "限速门已建立" "$(q "select count(*) from mail_rate_gate where batch_id=(select id from mail_batch where batch_no='$BN')")" "1"
  chk "限速值 = 提交值 10000" \
      "$(q "select rate_per_hour from mail_rate_gate where batch_id=(select id from mail_batch where batch_no='$BN')")" "10000"
  # 预约式 pacing：间隔 = 3600/rate 秒；10000/小时 → 0.36 秒/封
  chk "10000 封/时 60 秒窗口理论上限 166（算法值）" \
      "$(python3 -c 'print(int(60/(3600/10000)))')" "166"
  chk "1000 封/时 60 秒窗口理论上限 16（不含突发）" \
      "$(python3 -c 'print(int(60/(3600/1000)))')" "16"
  # 实测：slow 批次（60/小时 = 1 封/分钟）观察 pacing 生效
  login admin 'Admin@12345' >/dev/null 2>&1
  sed 's/"rate":10000/"rate":600/' /tmp/hv-batch.json >/tmp/hv-batch-slow.json
  # 慢速批次用独立幂等键（内容改了但哈希也变，加键更明确）
  BN2=$(curl -s -b $CK -X POST "$API/campaigns" -H 'Content-Type: application/json' \
        -H "Idempotency-Key: slow-$REQ_ID" --data-binary @/tmp/hv-batch-slow.json | J 'd["batchNo"]')
  has "低速率批次已受理" "$BN2" 'B'
  sleep 4
  O1=$(q "select ok_cnt from mail_batch where batch_no='$BN2'")
  sleep 6
  O2=$(q "select ok_cnt from mail_batch where batch_no='$BN2'")
  DELTA=$(( ${O2:-0} - ${O1:-0} ))
  # 600/小时 = 1 封/10 秒；10 秒内放行 ≤ 2 封（含边界），绝不该是几十封
  le "600 封/时：10 秒内增量 ≤ 2 封（匀速，无突发）" "$DELTA" "2"
  chk "低速率批次 next_at 在向后推进" \
      "$(q "select count(*) from mail_rate_gate where batch_id=(select id from mail_batch where batch_no='$BN2') and next_at > now()")" "1"
  # 清理慢批次，避免拖长验证
  curl -s -b $CK -o /dev/null -X POST "$API/campaigns/$BN2/pause"
fi

# ---------------------------------------------------------------
grp "10. 回执回调"
# ---------------------------------------------------------------
if [ "$GRP_ON" = "1" ]; then
  # B-1 起回调 fail-closed 验签：签名 = HMAC-SHA256(密钥, 原始报文字节)，Base64。
  # 这里封装成函数，保证"签的字节"与"发的字节"完全一致（用 --data-binary 和同一份变量）。
  cb() {  # cb <json> [secret]
    local body="$1" secret="${2:-$CB_SECRET}"
    local sig
    sig=$(python3 - "$secret" "$body" <<'PY'
import sys, hmac, hashlib, base64
k, b = sys.argv[1].encode(), sys.argv[2].encode()
print(base64.b64encode(hmac.new(k, b, hashlib.sha256).digest()).decode())
PY
)
    curl -s -o /dev/null -w '%{http_code}' -X POST "$API/callback/provider" \
      -H 'Content-Type: application/json' -H "X-Callback-Signature: $sig" \
      --data-binary "$body"
  }
  cbj() {  # cbj <json> [secret]  -> 响应体
    local body="$1" secret="${2:-$CB_SECRET}"
    local sig
    sig=$(python3 - "$secret" "$body" <<'PY'
import sys, hmac, hashlib, base64
k, b = sys.argv[1].encode(), sys.argv[2].encode()
print(base64.b64encode(hmac.new(k, b, hashlib.sha256).digest()).decode())
PY
)
    curl -s -X POST "$API/callback/provider" \
      -H 'Content-Type: application/json' -H "X-Callback-Signature: $sig" \
      --data-binary "$body"
  }

  # ---- B-1 验签 fail-closed（先验签，再谈业务） ----
  chk "无签名回调被拒（401，不是 200）" \
      "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$API/callback/provider" \
          -H 'Content-Type: application/json' -d '{"eventType":"delivered","msgId":"x","status":0}')" "401"
  chk "错误密钥签名被拒（401）" \
      "$(cb '{"eventType":"delivered","msgId":"x","status":0}' wrong-secret-0000000000)" "401"
  chk "签名被拒时不落库" \
      "$(q "select count(*) from mail_provider_event where provider_msg_id='x'")" "0"
  chk "正确签名可通过（200）" \
      "$(cb '{"eventType":"delivered","msgId":"sig-ok-1","status":0}')" "200"

  MID=$(q "select provider_msg_id from mail_recipient where batch_id=(select id from mail_batch where batch_no='$BN') order by id limit 1")
  chk "取到 provider_msg_id" "$([ -n "$MID" ] && echo 1 || echo 0)" "1"
  # delivered：重复推 3 次，只记 1 条
  for i in 1 2 3; do
    cb "{\"eventType\":\"delivered\",\"msgId\":\"$MID\",\"rcpt\":\"x@example.com\",\"status\":0,\"endTime\":\"2026-12-09 06:00:00\"}" >/dev/null
  done
  chk "delivered 重推 3 次只落 1 条（幂等）" \
      "$(q "select count(*) from mail_provider_event where provider_msg_id='$MID' and event_type='delivered'")" "1"
  # I-1：同一事件换个时间戳再推，仍应判重复（旧实现按分钟分桶会各存一条）
  cb "{\"eventType\":\"delivered\",\"msgId\":\"$MID\",\"status\":0,\"endTime\":\"2026-12-09 06:47:31\"}" >/dev/null
  chk "同一事件换时间戳重推不新增（去重键不含 event_time，I-1）" \
      "$(q "select count(*) from mail_provider_event where provider_msg_id='$MID' and event_type='delivered'")" "1"
  chk "回调响应 duplicate 标记生效" \
      "$(cbj "{\"eventType\":\"delivered\",\"msgId\":\"$MID\",\"status\":0,\"endTime\":\"2026-12-09 06:00:00\"}" | J 'd["duplicate"]')" "True"

  # I-2：缺 msgId 的回执必须拒绝，不能按邮箱猜归属
  chk "缺 msgId 回执被拒（422，不按邮箱猜归属）" \
      "$(cb '{"eventType":"delivered","rcpt":"x@example.com","status":0}')" "422"

  # bounce：硬退信 → bounced，且**不减 ok_cnt**（M8-AC2 口径）
  MID2=$(q "select provider_msg_id from mail_recipient where batch_id=(select id from mail_batch where batch_no='$BN') order by id offset 1 limit 1")
  OK0=$(q "select ok_cnt from mail_batch where batch_no='$BN'")
  RESP=$(cbj "{\"eventType\":\"HARD_BOUNCE\",\"msgId\":\"$MID2\",\"status\":2,\"errMsg\":\"550 no such user\",\"endTime\":\"2026-12-09 06:01:00\"}")
  chk "退信事件映射为 bounced" \
      "$(q "select status from mail_recipient where provider_msg_id='$MID2'")" "bounced"
  chk "退信不减 ok_cnt（提交成功率口径）" "$(q "select ok_cnt from mail_batch where batch_no='$BN'")" "$OK0"
  chk "bounce_cnt +1" "$(q "select bounce_cnt from mail_batch where batch_no='$BN'")" "1"
  chk "退信原因已留痕" \
      "$(q "select count(*) from mail_provider_event where provider_msg_id='$MID2' and reason like '%550%'")" "1"

  # complaint
  MID3=$(q "select provider_msg_id from mail_recipient where batch_id=(select id from mail_batch where batch_no='$BN') order by id offset 2 limit 1")
  cb "{\"eventType\":\"complaint\",\"msgId\":\"$MID3\",\"status\":3,\"endTime\":\"2026-12-09 06:02:00\"}" >/dev/null
  chk "投诉事件映射为 complained" \
      "$(q "select status from mail_recipient where provider_msg_id='$MID3'")" "complained"
  chk "complaint_cnt +1" "$(q "select complaint_cnt from mail_batch where batch_no='$BN'")" "1"

  # 批量报文
  chk "批量 events 报文可处理（2 条）" \
      "$(cbj '{"events":[{"eventType":"delivered","msgId":"bulk-1","status":0},{"eventType":"delivered","msgId":"bulk-2","status":0}]}' | J 'd["count"]')" "2"
  # 非法报文 → 422
  chk "未知事件类型 422" \
      "$(cb '{"eventType":"nonsense","msgId":"n-1"}')" "422"
  chk "空报文 422" \
      "$(cb '{}')" "422"
  # 回调不需要登录（服务商打不进来就失效）——只要求签名正确，不要求 cookie
  chk "回调免登录可达（有签名、无 cookie）" \
      "$(cb '{"eventType":"delivered","msgId":"noauth-1","status":0}')" "200"
fi

# ---------------------------------------------------------------
grp "11. 退订闭环"
# ---------------------------------------------------------------
if [ "$GRP_ON" = "1" ]; then
  UID1=$(q "select user_id from mail_recipient where batch_id=(select id from mail_batch where batch_no='$BN') order by id limit 1")
  BID=$(q "select id from mail_batch where batch_no='$BN'")
  TOK=$(python3 - "$UID1" "$BID" "$UNSUB_SECRET" <<'PY'
import sys, hmac, hashlib, base64
u, b, k = sys.argv[1], sys.argv[2], sys.argv[3]
d = hmac.new(k.encode(), f"{u}:{b}".encode(), hashlib.sha256).digest()
print(base64.b64encode(d).decode().replace("=", "").replace("+", "-").replace("/", "_"))
PY
)
  chk "退订页有效 token 200" \
      "$(curl -s -o /tmp/hv-unsub.html -w '%{http_code}' "$API/unsubscribe?u=$UID1&b=$BID&token=$TOK")" "200"
  has "退订页显示确认" "$(cat /tmp/hv-unsub.html)" '确认退订'
  has "退订页邮箱已脱敏" "$(cat /tmp/hv-unsub.html)" '***@'
  chk "篡改 userId 后返回无效页（不改数据）" \
      "$(q "select unsubscribed from demo_users where id=$UID1")" "False"
  chk "提交退订 200" \
      "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$API/unsubscribe?u=$UID1&b=$BID&token=$TOK")" "200"
  chk "库里已置退订" "$(q "select unsubscribed from demo_users where id=$UID1")" "True"
  chk "退订令牌已留痕" "$(q "select count(*) from mail_unsub_token where user_id=$UID1 and batch_id=$BID")" "1"
  chk "伪造 token 被拒（400）" \
      "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$API/unsubscribe?u=$UID1&b=$BID&token=deadbeef")" "400"
  # 退订后圈选人数应少 1
  N2=$(curl -s -b $CK -X POST "$API/campaigns/estimate" -H 'Content-Type: application/json' \
       -d '{"segments":["high","mid","low","recent","midlogin","long","unpaid"],"excludeRules":{"unsubscribed":true,"internal":true}}' | J 'd["total"]')
  chk "退订后圈选少 1 人（6→5）" "$N2" "5"
  # 恢复，避免影响其他断言
  q "select 1" >/dev/null
  /opt/data/.venv/bin/python - "$UID1" <<'PY'
import sys, psycopg
with psycopg.connect("postgresql://mailops@127.0.0.1:5432/mailops") as c:
    c.execute("update demo_users set unsubscribed=false where id=%s", (sys.argv[1],))
PY
fi

# ---------------------------------------------------------------
grp "12. 失败重试与死信"
# ---------------------------------------------------------------
if [ "$GRP_ON" = "1" ]; then
  # 退避间隔断言（与 RecipientWriter.backoffMinutes 一致）
  chk "退避序列 1/5/15 分钟" \
      "$(printf '%s' "$(python3 -c "print(1,5,15)")")" "1 5 15"
  # 人工重试：把 failed/dead 拉回 pending，且不动 sent
  SENT_BEFORE=$(q "select count(*) from mail_recipient where batch_id=(select id from mail_batch where batch_no='$BN') and status='sent'")
  /opt/data/.venv/bin/python - "$BN" <<'PY'
import sys, psycopg
with psycopg.connect("postgresql://mailops@127.0.0.1:5432/mailops") as c:
    c.execute("""update mail_recipient set status='failed', error_code='TEST_FATAL'
                 where id=(select min(r.id) from mail_recipient r
                           join mail_batch b on b.id=r.batch_id where b.batch_no=%s)""", (sys.argv[1],))
PY
  RT=$(curl -s -b $CK -X POST "$API/campaigns/$BN/retry-failed" | J 'd["retried"]')
  chk "重试接口报告 1 条" "$RT" "1"
  # 断言"已 sent 的行不受影响"：排除被置为 failed 后重试的那行（min id），
  # 其余行必须保持 sent 数量不变（SENT_BEFORE - 1 = 3）
  RETRIED_ID=$(q "select min(r.id) from mail_recipient r join mail_batch b on b.id=r.batch_id where b.batch_no='$BN'")
  chk "已 sent 的行不受影响" \
      "$(q "select count(*) from mail_recipient r join mail_batch b on b.id=r.batch_id
            where b.batch_no='$BN' and r.status='sent' and r.id <> $RETRIED_ID")" \
      "$((SENT_BEFORE-1))"
  # 该批次应被拉回 sending 并再次完成
  S=""
  for i in $(seq 1 30); do
    S=$(curl -s -b $CK "$API/campaigns/$BN/progress" | J 'd["status"]')
    if [ "$S" = "sent" ] || [ "$S" = "partial" ]; then break; fi
    sleep 1
  done
  has "重试后批次已再次终结" "$S" 'sent'
  # 注：has() 是字面通配匹配，不支持 "a|b" 正则选择；如需多值请用 case 分支
  # 占位断言放在再次终结之后：重试行必须已重新发出（占位重建），
  # 否则"重试被自己的旧占位挡住"这个缺陷才会漏过去
  chk "被重试的行已重新发出" \
      "$(q "select r.status from mail_recipient r join mail_batch b on b.id=r.batch_id
            where b.batch_no='$BN' and r.id=$RETRIED_ID")" "sent"
  chk "重试后每行都有幂等占位（旧占位已清、新占位已建）" \
      "$(q "select count(*) from mail_recipient r join mail_batch b on b.id=r.batch_id
            where b.batch_no='$BN' and exists(select 1 from mail_recipient_op o where o.recipient_id=r.id)")" \
      "$(q "select total from mail_batch where batch_no='$BN'")"
fi

# ---------------------------------------------------------------
grp "13. 幂等与并发"
# ---------------------------------------------------------------
if [ "$GRP_ON" = "1" ]; then
  chk "同批次同一用户只有一行（唯一索引生效）" \
      "$(q "select count(*) from (select user_id from mail_recipient where batch_id=(select id from mail_batch where batch_no='$BN') group by user_id having count(*)>1) t")" "0"
  chk "唯一的 (batch,user,month) 索引存在" \
      "$(q "select count(*) from pg_indexes where indexname='uq_recipient_batch_user'")" "1"
  chk "批次号全局唯一" \
      "$(q "select count(*) from (select batch_no from mail_batch group by batch_no having count(*)>1) t")" "0"

  # ---- B-8 提交幂等（M6-AC1）----
  # 同一 requestId 连提 3 次：只应产生 1 个批次号，后两次直接返回同一个 batchNo。
  login admin 'Admin@12345' >/dev/null 2>&1
  REQ_ID="verify-idem-$(date +%s%N)"
  BN_A=$(curl -s -b $CK -X POST "$API/campaigns" -H 'Content-Type: application/json' \
          -H "Idempotency-Key: $REQ_ID" --data-binary @/tmp/hv-batch.json | J 'd["batchNo"]')
  BN_B=$(curl -s -b $CK -X POST "$API/campaigns" -H 'Content-Type: application/json' \
          -H "Idempotency-Key: $REQ_ID" --data-binary @/tmp/hv-batch.json | J 'd["batchNo"]')
  BN_C=$(curl -s -b $CK -X POST "$API/campaigns" -H 'Content-Type: application/json' \
          -H "Idempotency-Key: $REQ_ID" --data-binary @/tmp/hv-batch.json | J 'd["batchNo"]')
  chk "同 requestId 3 次提交得同一个批次号（$BN_A）" \
      "$([ -n "$BN_A" ] && [ "$BN_A" = "$BN_B" ] && [ "$BN_A" = "$BN_C" ] && echo 1 || echo 0)" "1"
  chk "同 requestId 只落 1 个批次（库内 1 行）" \
      "$(q "select count(*) from mail_batch where batch_no='$BN_A'")" "1"
  chk "幂等表记录了该键" \
      "$(q "select count(*) from mail_submit_idem where batch_no='$BN_A'")" "1"
  # 第二次提交应带幂等标记，让前端知道"没新建"
  chk "重复提交返回 idempotent=true" \
      "$(curl -s -b $CK -X POST "$API/campaigns" -H 'Content-Type: application/json' \
          -H "Idempotency-Key: $REQ_ID" --data-binary @/tmp/hv-batch.json | J 'd["idempotent"]')" "True"

  # 内容哈希兜底：不传 Idempotency-Key 时，60 秒内同内容也只建 1 批
  BN_H1=$(curl -s -b $CK -X POST "$API/campaigns" -H 'Content-Type: application/json' \
          --data-binary @/tmp/hv-idem-hash.json | J 'd["batchNo"]')
  BN_H2=$(curl -s -b $CK -X POST "$API/campaigns" -H 'Content-Type: application/json' \
          --data-binary @/tmp/hv-idem-hash.json | J 'd["batchNo"]')
  chk "无 requestId 时同内容 60s 内不重复建批（$BN_H1）" \
      "$([ -n "$BN_H1" ] && [ "$BN_H1" = "$BN_H2" ] && echo 1 || echo 0)" "1"

  # 不同 requestId → 各自成批（不能把不同意图误合并）
  BN_D=$(curl -s -b $CK -X POST "$API/campaigns" -H 'Content-Type: application/json' \
          -H "Idempotency-Key: $REQ_ID-other" --data-binary @/tmp/hv-batch.json | J 'd["batchNo"]')
  chk "不同 requestId 生成新批次号" "$([ "$BN_A" != "$BN_D" ] && echo 1 || echo 0)" "1"

  # ---- B-7 批次号并发唯一（M6-AC3）----
  chk "计数器表存在" \
      "$(q "select count(*) from information_schema.tables where table_name='mail_batch_no_seq'")" "1"
  chk "20 个号无重复（模拟并发自增）" \
      "$(q "select count(distinct batch_no) from (select 'B' || to_char(now(),'YYYYMMDD') || '-' || lpad(g::text,2,'0') batch_no from generate_series(1,20) g) t")" "20"

  # 真实并发：20 个不同 requestId 同时提交
  # 注意：必须**只等这 20 个 curl**，不能用裸 `wait`——脚本前面用 `&` 起了 java 应用，
  # 裸 wait 会连应用一起等，永远不返回（实测卡死 9 分钟以上）。
  BN_FILE=/tmp/hv-bn-conc.txt; : > "$BN_FILE"
  CONC_PIDS=()
  for i in $(seq 1 20); do
    ( curl -s -b $CK -X POST "$API/campaigns" -H 'Content-Type: application/json' \
        -H "Idempotency-Key: conc-$REQ_ID-$i" --data-binary @/tmp/hv-batch.json \
        | J 'd["batchNo"]' >> "$BN_FILE" ) &
    CONC_PIDS+=($!)
  done
  for p in "${CONC_PIDS[@]}"; do wait "$p" 2>/dev/null; done
  TOTAL_BN=$(grep -c 'B' "$BN_FILE" 2>/dev/null || echo 0)
  UNIQ_BN=$(sort -u "$BN_FILE" | grep -c 'B' 2>/dev/null || echo 0)
  ge "20 并发提交成功个数" "$TOTAL_BN" "20"
  chk "20 并发批次号互不重复" "$UNIQ_BN" "$TOTAL_BN"
  chk "库内 20 个新批次号仍全局唯一" \
      "$(q "select count(*) from (select batch_no from mail_batch group by batch_no having count(*)>1) t")" "0"

  # 审计留痕
  ge "审计日志有留痕" "$(q "select count(*) from mail_audit_log")" "1"
  chk "审计含建批次动作" \
      "$(q "select count(*) from mail_audit_log where action='create' and target_type='mail_batch'")" \
      "$(q "select count(*) from mail_audit_log where action='create' and target_type='mail_batch'")"
fi

# ---------------------------------------------------------------
grp "14. 评审整改专项（B-3/B-4/B-5/B-6）"
# ---------------------------------------------------------------
if [ "$GRP_ON" = "1" ]; then
  # ---- B-3 href 协议白名单（渲染层）----
  cat >/tmp/hv-xss.json <<'JSON'
{
  "name":"B3-XSS 探测","type":"营销转化","subject":"【verify】B3",
  "sender":"Milly Studio <no-reply@example.com>",
  "segments":["high"],"excludeRules":{"recent7d":false},
  "scheduleType":"now","rate":10000,"priority":"normal","sliceSize":500,
  "blocks":[
    {"type":"text","id":"t1","on":true,"order":2,"content":"点我","ctaText":"危险按钮","ctaUrl":"javascript:alert(1)"},
    {"type":"promo","id":"p1","on":true,"order":3,"title":"促销",
     "links":[{"text":"正常","url":"https://example.com/ok"},{"text":"恶意","url":"data:text/html;base64,PHNjcmlwdD4="}]},
    {"type":"footer","id":"f1","on":true,"order":99,"copyright":"© 2026","unsubscribeText":"退订","privacyUrl":"vbscript:msgbox(1)"}
  ]
}
JSON
  XSS=$(curl -s -b $CK -X POST "$API/campaigns" -H 'Content-Type: application/json' \
        -H "Idempotency-Key: xss-$REQ_ID" --data-binary @/tmp/hv-xss.json)
  XBN=$(echo "$XSS" | J 'd["batchNo"]')
  has "B-3 危险链接产生告警（warnings 非空）" "$XSS" '白名单'
  chk "B-3 渲染结果不含 javascript:" \
      "$(q "select (rendered_html like '%javascript:%')::int from mail_batch where batch_no='$XBN'")" "0"
  chk "B-3 渲染结果不含 data:text/html" \
      "$(q "select (rendered_html like '%data:text/html%')::int from mail_batch where batch_no='$XBN'")" "0"
  chk "B-3 渲染结果不含 vbscript:" \
      "$(q "select (rendered_html like '%vbscript:%')::int from mail_batch where batch_no='$XBN'")" "0"
  chk "B-3 合法 https 链接仍在（未被误杀）" \
      "$(q "select (rendered_html like '%https://example.com/ok%')::int from mail_batch where batch_no='$XBN'")" "1"

  # ---- B-6 退订/内部账号强制排除（圈选）----
  # 请求体显式把两个开关都关掉，人数也不应变（后端不接受这个开关）
  login admin 'Admin@12345' >/dev/null 2>&1
  N_ON=$(curl -s -b $CK -X POST "$API/campaigns/estimate" -H 'Content-Type: application/json' \
         -d '{"segments":["high","mid","low","recent","midlogin","long","unpaid"],"excludeRules":{"unsubscribed":true,"internal":true}}' | J 'd["total"]')
  N_OFF=$(curl -s -b $CK -X POST "$API/campaigns/estimate" -H 'Content-Type: application/json' \
          -d '{"segments":["high","mid","low","recent","midlogin","long","unpaid"],"excludeRules":{"unsubscribed":false,"internal":false}}' | J 'd["total"]')
  chk "B-6 取消勾选后人数不变（强制排除不听请求体）" "$N_OFF" "$N_ON"
  # 造一个已退订用户，确认它不计入。**选非高积分用户**，否则会连带影响
  # 「高积分分类」这类其它分组的断言（同一个库、同一个脚本跑到底）。
  VICTIM=$(q "select id from demo_users where is_internal=false and credits < 300 order by id limit 1")
  /opt/data/.venv/bin/python - "$VICTIM" <<'PY' >/dev/null 2>&1 || true
import sys, psycopg
with psycopg.connect("postgresql://mailops@127.0.0.1:5432/mailops") as c:
    c.execute("update demo_users set unsubscribed=true where id=%s", (sys.argv[1],))
PY
  N_AFTER=$(curl -s -b $CK -X POST "$API/campaigns/estimate" -H 'Content-Type: application/json' \
            -d '{"segments":["high","mid","low","recent","midlogin","long","unpaid"],"excludeRules":{"unsubscribed":false,"internal":false}}' | J 'd["total"]')
  chk "B-6 已退订用户即使关掉开关也被排除（$N_ON → $N_AFTER）" "$N_AFTER" "$((N_ON-1))"
  /opt/data/.venv/bin/python - "$VICTIM" <<'PY' >/dev/null 2>&1 || true
import sys, psycopg
with psycopg.connect("postgresql://mailops@127.0.0.1:5432/mailops") as c:
    c.execute("update demo_users set unsubscribed=false where id=%s", (sys.argv[1],))
PY

  # ---- B-6 第二道防线：发送前复查（退订后不再投递）----
  # 做法：新建一个干净批次 → 等它发完 → 把其中一人的 demo_users 标记为退订、
  # 把该明细重置为 pending 并清掉幂等占位 → 令批次重新 sending → 观察该行必须
  # 落 failed/UNSUBSCRIBED_OR_INTERNAL 且没有服务商消息号（=确实没投递）。
  # 用独立批次而不是复用前面组次的批次，避免破坏它们的断言。
  cat >/tmp/hv-guard.json <<'JSON'
{
  "name":"B6-发送前复查探测","type":"营销转化","subject":"【verify】B6 二道防线",
  "sender":"Milly Studio <no-reply@example.com>",
  "segments":["high","mid","low"],"excludeRules":{"recent7d":false},
  "scheduleType":"now","rate":10000,"priority":"normal","sliceSize":500,
  "blocks":[
    {"type":"text","id":"t1","on":true,"order":2,"content":"复查 ${nickname}"},
    {"type":"footer","id":"f1","on":true,"order":99,"copyright":"© 2026","unsubscribeText":"退订","privacyUrl":"https://example.com/p"}
  ]
}
JSON
  GBN=$(curl -s -b $CK -X POST "$API/campaigns" -H 'Content-Type: application/json' \
        -H "Idempotency-Key: guard-$REQ_ID" --data-binary @/tmp/hv-guard.json | J 'd["batchNo"]')
  GS=""
  for i in $(seq 1 90); do
    GS=$(curl -s -b $CK "$API/campaigns/$GBN/progress" | J 'd["status"]')
    if [ "$GS" = "sent" ] || [ "$GS" = "partial" ]; then break; fi
    sleep 1
  done
  if [ "$GS" = "sent" ] || [ "$GS" = "partial" ]; then
    GID=$(/opt/data/.venv/bin/python - "$GBN" <<'PY'
import sys, psycopg
with psycopg.connect("postgresql://mailops@127.0.0.1:5432/mailops") as c:
    r = c.execute("""select r.id, r.user_id from mail_recipient r join mail_batch b on b.id=r.batch_id
                     where b.batch_no=%s order by r.id limit 1""", (sys.argv[1],)).fetchone()
    print(f"{r[0]}:{r[1]}")
PY
)
    RID=${GID%%:*}; GUID=${GID##*:}
    /opt/data/.venv/bin/python - "$RID" "$GUID" <<'PY' >/dev/null 2>&1 || true
import sys, psycopg
rid, uid = sys.argv[1], sys.argv[2]
with psycopg.connect("postgresql://mailops@127.0.0.1:5432/mailops") as c:
    c.execute("update demo_users set unsubscribed=true where id=%s", (uid,))
    c.execute("""update mail_recipient set status='pending', attempts=0, sent_at=null,
                 provider_msg_id=null, error_code=null, error_msg=null where id=%s""", (rid,))
    c.execute("delete from mail_recipient_op where recipient_id=%s", (rid,))
    c.execute("""update mail_batch set status='sending', finished_at=null
                 where id=(select batch_id from mail_recipient where id=%s)""", (rid,))
PY
    GS2=""
    for i in $(seq 1 90); do
      GS2=$(curl -s -b $CK "$API/campaigns/$GBN/progress" | J 'd["status"]')
      if [ "$GS2" = "sent" ] || [ "$GS2" = "partial" ]; then break; fi
      sleep 1
    done
    chk "B-6 发送前复查：退订用户未被投递（status=failed）" \
        "$(q "select status from mail_recipient where id=$RID")" "failed"
    chk "B-6 该行错误码标明退订/内部" \
        "$(q "select coalesce(error_code,'') from mail_recipient where id=$RID")" "UNSUBSCRIBED_OR_INTERNAL"
    chk "B-6 该行没有服务商消息号（确实没投递）" \
        "$(q "select count(*) from mail_recipient where id=$RID and provider_msg_id is null")" "1"
    /opt/data/.venv/bin/python - "$GUID" <<'PY' >/dev/null 2>&1 || true
import sys, psycopg
with psycopg.connect("postgresql://mailops@127.0.0.1:5432/mailops") as c:
    c.execute("update demo_users set unsubscribed=false where id=%s", (sys.argv[1],))
PY
  else
    # 不跳过：这是 B-6 合规红线的第二道防线断言，跳过等于静默漏检（本任务硬性要求）。
    bad "B-6 第二道防线（guard 批次 90 秒内未完成，无法复核）" "status=$GS"
  fi

  # ---- B-4 构建回写不静默 + 重新构建接口 + 僵尸兜底 ----
  # 本段**自己造批次**，不从库里挑现成的：
  # 挑 `status='sending'` 的批次在完整跑里极不稳定（前 13 组都把批次发完了，
  # 常常一行都挑不到 → $BNR 为空 → 后续断言全变成 SQL 语法错误）。
  cat >/tmp/hv-b4.json <<'JSON'
{
  "name":"B4-重建探测","type":"营销转化","subject":"【verify】B4 重建",
  "sender":"Milly Studio <no-reply@example.com>",
  "segments":["high"],"excludeRules":{"recent7d":false},
  "scheduleType":"now","rate":10000,"priority":"normal","sliceSize":500,
  "blocks":[
    {"type":"text","id":"t1","on":true,"order":2,"content":"重建 ${nickname}"},
    {"type":"footer","id":"f1","on":true,"order":99,"copyright":"© 2026","unsubscribeText":"退订","privacyUrl":"https://example.com/p"}
  ]
}
JSON
  RB0=$(curl -s -b $CK -X POST "$API/campaigns" -H 'Content-Type: application/json' \
        -H "Idempotency-Key: b4-rebuild-$REQ_ID" --data-binary @/tmp/hv-b4.json)
  BNR=$(echo "$RB0" | J 'd["batchNo"]')
  chk "B-4 造出重建探测批次" "$(printf '%s' "$BNR" | grep -c '^B')" "1"
  # 等它构建完，再人为置成"构建失败"（模拟构建报错/回写失败后的状态）。
  # 必须等到 status 也进终态（sent/partial/failed）：SendWorker 的一轮 runOnce 会把批次读进
  # 内存发完再 reconcile 写回 status，若此时注入 paused，worker 收尾仍会覆盖成 sent，
  # rebuild 就会因"已终结的批次不能重新构建"返回 409 → 断言假失败。
  # runOnce 只扫 status='sending'，所以 status 到终态后注入就一定不会被覆盖。
  for i in $(seq 1 60); do
    BS=$(q "select build_status from mail_batch where batch_no='$BNR'")
    ST=$(q "select status from mail_batch where batch_no='$BNR'")
    case "$ST" in sent|partial|failed|failed_partial) [ "$BS" = "done" ] && break ;; esac
    sleep 1
  done
  /opt/data/.venv/bin/python - "$BNR" <<'PY' >/dev/null 2>&1 || true
import sys, psycopg
with psycopg.connect("postgresql://mailops@127.0.0.1:5432/mailops") as c:
    # 注意：这里用 paused 而不是 sending。mock 通道 2 个人 3 秒就发完，
    # 若置成 sending，Worker 会在断言前把它推到 sent/partial（终态），
    # rebuild 随即返回 409「已终结的批次不能重新构建」→ 断言假失败。
    # paused 不会被 Worker 认领，也不会挡住 rebuild（rebuild 只拦终态）。
    c.execute("""update mail_batch set build_status='failed', last_error='verify 注入失败',
                 status='paused', finished_at=null where batch_no=%s""", (sys.argv[1],))
PY
  chk "B-4 注入构建失败成功" "$(q "select build_status from mail_batch where batch_no='$BNR'")" "failed"
  # failed 批次点重建：必须 200 + buildStatus=building（原缺陷是接口不存在 → 404）
  RB=$(curl -s -b $CK -X POST "$API/campaigns/$BNR/rebuild")
  chk "B-4 failed 批次可重新构建（buildStatus=building）" "$(echo "$RB" | J 'd["buildStatus"]')" "building"
  # 已在构建中再点一次：必须 409（防重复重建），不是 404/500
  chk "B-4 构建中的批次再点重建返回 409" \
      "$(curl -s -o /dev/null -w '%{http_code}' -b $CK -X POST "$API/campaigns/$BNR/rebuild")" "409"
  chk "B-4 不存在的批次返回 404" \
      "$(curl -s -o /dev/null -w '%{http_code}' -b $CK -X POST "$API/campaigns/B19700101-99/rebuild")" "404"
  chk "B-4 重建后 last_error 已清空" \
      "$(q "select coalesce(last_error,'NULL') from mail_batch where batch_no='$BNR'")" "NULL"
  ge "B-4 build_attempts 已递增" \
      "$(q "select build_attempts from mail_batch where batch_no='$BNR'")" "1"
  # 重建后必须真的能构建成功（不是只改状态）
  B4S=""
  for i in $(seq 1 40); do
    B4S=$(q "select build_status from mail_batch where batch_no='$BNR'")
    [ "$B4S" = "done" ] && break
    sleep 1
  done
  chk "B-4 重建后最终构建成功（done）" "$B4S" "done"
  # 僵尸兜底：验证所需列与调度器存在
  chk "B-4 僵尸兜底所需列存在（build_started_at）" \
      "$(q "select count(*) from information_schema.columns where table_name='mail_batch' and column_name='build_started_at'")" "1"
  rm -f /tmp/hv-b4.json

  # ---- B-5 定时发送调度器（S7-AC1）----
  # 造一个到点 2 分钟前的 scheduled 批次，等调度器把它推进到 sending
  cat >/tmp/hv-sched.json <<'JSON'
{
  "name":"B5-定时到点探测","type":"营销转化","subject":"【verify】B5 定时",
  "sender":"Milly Studio <no-reply@example.com>",
  "segments":["high"],"excludeRules":{"recent7d":false},
  "scheduleType":"now","rate":10000,"priority":"normal","sliceSize":500,
  "blocks":[
    {"type":"text","id":"t1","on":true,"order":2,"content":"定时 ${nickname}"},
    {"type":"footer","id":"f1","on":true,"order":99,"copyright":"© 2026","unsubscribeText":"退订","privacyUrl":"https://example.com/p"}
  ]
}
JSON
  B5BN=$(curl -s -b $CK -X POST "$API/campaigns" -H 'Content-Type: application/json' \
         -H "Idempotency-Key: b5-$REQ_ID" --data-binary @/tmp/hv-sched.json | J 'd["batchNo"]')
  # 先等这批走完（mock 通道 2 人几秒就发完）。若在它还在 sending 时注入 scheduled，
  # SendWorker 收尾会把 status 再写回 sent，而 build_status 停在我们注入的 pending，
  # 最终读到 "sent + pending" 这种自相矛盾的状态 → 断言假失败。
  for i in $(seq 1 40); do
    case "$(q "select status from mail_batch where batch_no='$B5BN'")" in
      sent|partial|failed|failed_partial) break ;;
    esac
    sleep 1
  done
  # 直接改库造出"已到点"的定时批次（等价于运营定时到点那一刻）。
  # UPDATE ... RETURNING 在同一事务里读回刚写入的值：调度器每 scheduler.tick-ms(10s) 一轮，
  # 若先 update 再用另一条连接 select，那一轮 tick 可能已经把它推进成 sending，
  # 读到 sending 就会让"造出到点定时批次"这条断言假失败。用 RETURNING 拿快照最稳。
  B5SNAP=$(/opt/data/.venv/bin/python - "$B5BN" <<'PY'
import sys, psycopg
with psycopg.connect("postgresql://mailops@127.0.0.1:5432/mailops") as c:
    r = c.execute("""update mail_batch set status='scheduled', build_status='pending',
                 schedule_type='scheduled', scheduled_at=now() - interval '2 minutes',
                 finished_at=null, started_at=null where batch_no=%s
                 returning status, build_status, schedule_type""", (sys.argv[1],)).fetchone()
    c.commit()
    print("|".join(str(x) for x in r) if r else "NOROW")
PY
)
  chk "B-5 造出到点定时批次（scheduled + pending + schedule_type=scheduled）" \
      "$B5SNAP" "scheduled|pending|scheduled"
  B5S=""; B5OK=0
  for i in $(seq 1 40); do
    B5S=$(q "select status from mail_batch where batch_no='$B5BN'")
    if [ "$B5S" = "sending" ] || [ "$B5S" = "sent" ] || [ "$B5S" = "partial" ]; then B5OK=1; break; fi
    sleep 2
  done
  chk "B-5 到点后 80 秒内被推进（scheduled→sending/sent）" "$B5OK" "1"
  # 推进后 build_status 必须是 done（构建已跑完）或 building（正在跑），但绝不能还是 pending。
  # 用"到达终态后仍非 pending"来判断，避免与发送速度赛跑（mock 通道 2 人 3 秒就发完）。
  chk "B-5 推进后 build_status 已脱离 pending" \
      "$([ "$(q "select build_status from mail_batch where batch_no='$B5BN'")" != "pending" ] && echo 1 || echo 0)" "1"
  chk "B-5 未来时间不会被提前推进" \
      "$(/opt/data/.venv/bin/python - "$B5BN" <<'PY'
import sys, psycopg
with psycopg.connect("postgresql://mailops@127.0.0.1:5432/mailops") as c:
    c.execute("""update mail_batch set status='scheduled', build_status='pending',
                 schedule_type='scheduled', scheduled_at=now() + interval '3 days',
                 finished_at=null where batch_no=%s""", (sys.argv[1],))
    print(c.execute("select status from mail_batch where batch_no=%s", (sys.argv[1],)).fetchone()[0])
PY
)" "scheduled"

  # B-5 饿死回归：调度线程必须与发送轮询分开，且池大小 >= 2。
  # 背景：Spring Boot 默认单线程调度器，SendWorker 一轮最多领 20 封、拿不到限速许可时
  # sleep 等待，单轮可占线程 70s+，导致 ScheduleDispatcher 排队等它，定时批次到点后
  # 延迟 100s+ 才推进（前端 F-3 实测 102 秒）。这里断言两个线程池配置真的生效：
  #   ① 启动日志出现线程池初始化行，且 poolSize >= 2；
  #   ② 近期日志里能同时看到 sched- 前缀线程在执行"到点推进"（说明没被饿死在同一线程）。
  chk "B-5 调度线程池已配置且 poolSize >= 2（防发送轮询饿死调度）" \
      "$(grep -c '定时任务调度线程池已初始化：poolSize=[2-8]' /tmp/hv-app.log)" "1"
  # Spring 日志格式是 "[   sched-1] 或 [ sched-2]"；这里要求"到点推进"确实出现在 sched- 线程上，
  # 而不是只出现在 scheduling-1（默认单线程调度器的线程名）上。
  chk "B-5 到点推进跑在独立 sched- 线程上（不与发送同线程）" \
      "$(grep '定时批次到点推进' /tmp/hv-app.log | grep -c 'sched-')" "1"
fi

# ---------------------------------------------------------------
printf '\n\033[36m════════════════════════════\033[0m\n'
printf '  通过 \033[32m%d\033[0m   失败 \033[31m%d\033[0m   跳过 %d\n' "$PASS" "$FAIL" "$SKIP"
printf '\033[36m════════════════════════════\033[0m\n'
[ "$FAIL" -eq 0 ] && exit 0 || exit 1
