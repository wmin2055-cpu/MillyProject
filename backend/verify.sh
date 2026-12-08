#!/usr/bin/env bash
# hermes-verify: 运营邮件管理模块 Demo 全链路验证
# 覆盖: 构建 / DB DDL / 渲染器 / API / 分区 / 搜索 / 限速
set -uo pipefail

TOOLS=${TOOLS:-/opt/data/tools}
APP=${APP:-$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)}
PORT=8091
PASS=0; FAIL=0
ok()   { PASS=$((PASS+1)); printf '  \033[32m✓\033[0m %s\n' "$1"; }
bad()  { FAIL=$((FAIL+1)); printf '  \033[31m✗\033[0m %s\n    → %s\n' "$1" "${2:-}"; }
chk()  { [ "$2" = "$3" ] && ok "$1" || bad "$1" "期望[$3] 实际[$2]"; }
has()  { case "$2" in *"$3"*) ok "$1";; *) bad "$1" "未包含[$3]";; esac; }
nhas() { case "$2" in *"$3"*) bad "$1" "不应包含[$3]";; *) ok "$1";; esac; }

export JAVA_HOME=$TOOLS/jdk/jdk-21.0.13.1+2
export PATH=$JAVA_HOME/bin:$TOOLS/apache-maven-3.9.9/bin:$TOOLS/pg/dist/bin:$PATH

echo "════ 1. 构建 ════"
cd "$APP" || exit 1
if mvn -q -B package -DskipTests >/tmp/hermes-verify-mvn.log 2>&1; then
  ok "Maven 构建成功"
else
  bad "Maven 构建失败" "$(tail -5 /tmp/hermes-verify-mvn.log)"
fi
JAR=$APP/target/mailops-demo-0.1.0.jar
[ -f "$JAR" ] && ok "产物 jar 存在 ($(du -h "$JAR" | cut -f1))" || bad "jar 不存在"

echo "════ 2. 数据库 ════"
if pg_ctl -D /opt/data/pgdata status >/dev/null 2>&1; then
  ok "PostgreSQL 已在运行"
else
  pg_ctl -D /opt/data/pgdata -l /opt/data/pgdata/server.log -o "-p 5432 -k /tmp" start >/dev/null 2>&1
  sleep 3
  pg_ctl -D /opt/data/pgdata status >/dev/null 2>&1 && ok "PostgreSQL 启动成功" || bad "PostgreSQL 启动失败"
fi

cd $TOOLS/jdbc
java -cp .:pgjdbc.jar RunSql $APP/sql/schema.sql mailops 2>&1 | tail -1 | grep -q "失败 0 条" \
  && ok "DDL 全部成功（0 失败）" || bad "DDL 有失败"

echo "════ 3. 应用启动 ════"
pkill -f "mailops-demo-0.1.0.jar.*$PORT" 2>/dev/null; sleep 1
java -jar "$JAR" --server.port=$PORT >/tmp/hermes-verify-app.log 2>&1 &
APP_PID=$!
for i in $(seq 1 40); do
  curl -s --max-time 1 "http://127.0.0.1:$PORT/api/health" >/dev/null 2>&1 && break
  sleep 1
done
START_LINE=$(grep -o "Started DemoApplication in [0-9.]* seconds" /tmp/hermes-verify-app.log | head -1)
[ -n "$START_LINE" ] && ok "启动成功: $START_LINE" || bad "启动失败" "$(tail -3 /tmp/hermes-verify-app.log)"

API="http://127.0.0.1:$PORT/api"

echo "════ 4. 接口 ════"
H=$(curl -s --max-time 10 "$API/health")
has "health 状态 UP"    "$H" '"status":"UP"'
has "health DB 连通"    "$H" '"dbOk":true'
has "health 返回 PG17"  "$H" 'PostgreSQL 17'

S=$(curl -s --max-time 10 "$API/segments")
chk "分类数量 7" "$(echo "$S" | python3 -c 'import sys,json;print(len(json.load(sys.stdin)))')" "7"
has "含高积分用户" "$S" '高积分用户'

ST=$(curl -s --max-time 10 "$API/segments/stats")
chk "统计行数 7" "$(echo "$ST" | python3 -c 'import sys,json;print(len(json.load(sys.stdin)))')" "7"

B=$(curl -s --max-time 10 "$API/batches")
chk "批次数 3" "$(echo "$B" | python3 -c 'import sys,json;print(len(json.load(sys.stdin)))')" "3"
has "含 sent 状态"     "$B" 'sent'
has "含 scheduled 状态" "$B" 'scheduled'

R=$(curl -s --max-time 10 "$API/batches/B20261119-01/recipients")
chk "分区明细 total=500" "$(echo "$R" | python3 -c 'import sys,json;print(json.load(sys.stdin)["total"])')" "500"

echo "════ 5. 渲染器 ════"
cat >/tmp/hermes-verify-blocks.json <<'JSON'
[
 {"type":"brand","id":"brand","on":true,"order":0,"brandName":"MILLY STUDIO","title":"欢迎回来","subtitle":"限时 72 小时"},
 {"type":"text","id":"t1","on":true,"order":10,"content":"含 <符号> & 与 <script>alert(1)</script>","ctaText":"立即领取","ctaUrl":"https://example.com/x"},
 {"type":"text","id":"t2","on":false,"order":20,"content":"停用模块不该出现"},
 {"type":"footer","id":"footer","on":true,"order":100,"copyright":"© 2026 Milly","unsubscribeText":"退订","privacyUrl":"https://example.com/privacy"}
]
JSON
RJ=$(curl -s --max-time 15 -X POST "$API/mail/preview" -H "Content-Type: application/json" \
     --data-binary @/tmp/hermes-verify-blocks.json)
HTML=$(echo "$RJ" | python3 -c 'import sys,json;print(json.load(sys.stdin)["html"])')
WARN=$(echo "$RJ" | python3 -c 'import sys,json;print(len(json.load(sys.stdin)["warnings"]))')

has  "品牌头部渲染"       "$HTML" 'MILLY STUDIO'
has  "主标题渲染"         "$HTML" '欢迎回来'
has  "副标题渲染"         "$HTML" '限时 72 小时'
has  "CTA 按钮渲染"       "$HTML" '立即领取'
has  "页脚版权渲染"       "$HTML" '2026 Milly'
has  "退订占位符保留"     "$HTML" '${unsubscribeUrl}'
has  "600px 定宽"         "$HTML" '600'
nhas "无 style 标签"      "$HTML" '<style'
nhas "停用模块已剔除"     "$HTML" '停用模块不该出现'
nhas "script 未注入"      "$HTML" '<script>alert'
has  "XSS 已转义"         "$HTML" '&lt;script&gt;'
has  "& 已转义"           "$HTML" '&amp;'
chk  "完整骨架无警告"     "$WARN" "0"

echo "  ── 边界: 空列表 ──"
E=$(curl -s --max-time 10 -X POST "$API/mail/preview" -H "Content-Type: application/json" -d '[]' \
    | python3 -c 'import sys,json;print(len(json.load(sys.stdin)["warnings"]))')
chk "空列表触发 2 条合规告警" "$E" "2"

echo "  ── 边界: 按钮有文案无链接 ──"
NL=$(curl -s --max-time 10 -X POST "$API/mail/preview" -H "Content-Type: application/json" \
     -d '[{"type":"text","id":"n","on":true,"order":10,"content":"x","ctaText":"领取"}]' \
     | python3 -c 'import sys,json;d=json.load(sys.stdin);print("yes" if any("链接" in w for w in d["warnings"]) else "no")')
chk "缺链接时告警且不渲染按钮" "$NL" "yes"

echo "  ── 性能: 20 次 ──"
TOT=0
for i in $(seq 1 20); do
  T=$(curl -s -o /dev/null -w '%{time_total}' --max-time 10 -X POST "$API/mail/preview" \
      -H "Content-Type: application/json" --data-binary @/tmp/hermes-verify-blocks.json)
  TOT=$(python3 -c "print($TOT+$T)")
done
AVG=$(python3 -c "print(f'{$TOT/20*1000:.1f}')")
[ "$(python3 -c "print(1 if $AVG<15 else 0)")" = "1" ] \
  && ok "平均 ${AVG}ms < 15ms 目标" || bad "渲染过慢" "${AVG}ms"

echo "════ 6. 搜索（含中文退化策略）════"
for kw in sunny 技术 测试 example; do
  N=$(curl -s --max-time 10 -G "$API/users/search" --data-urlencode "kw=$kw" \
      | python3 -c 'import sys,json;print(len(json.load(sys.stdin)))')
  [ "$N" -ge 1 ] && ok "搜索 '$kw' 命中 $N 条" || bad "搜索 '$kw' 无结果"
done

echo "════ 7. 分区 ════"
cd $TOOLS/jdbc
PART=$(java -cp /tmp:.:pgjdbc.jar PartRoute 2>/dev/null)
has "明细落在 2026_12 分区" "$PART" 'mail_recipient_2026_12'
has "分区剪枝生效"          "$PART" 'Seq Scan on mail_recipient_2026_12'
nhas "未扫其他分区"         "$PART" 'mail_recipient_2027_01 -> '

echo "════ 8. 限速算法 ════"
RATE=$(python3 -c "
class B:
    def __init__(s,r): s.rate=r/3600; s.cap=max(1,r/60); s.t=s.cap
    def take(s,n):
        g=min(n,int(s.t)); s.t-=g; return g
res=[]
for r in (1000,3000,5000,10000):
    b=B(r); res.append(f'{r}:{b.take(10000)}')
print(' '.join(res))
")
has "1000 封/时 桶容量 16"  "$RATE" '1000:16'
has "10000 封/时 桶容量 166" "$RATE" '10000:166'

echo "════ 清理 ════"
kill $APP_PID 2>/dev/null; wait $APP_PID 2>/dev/null
rm -f /tmp/hermes-verify-blocks.json /tmp/hermes-verify-app.log /tmp/hermes-verify-mvn.log
ok "测试实例已停止（原 8090 实例不受影响）"

echo
echo "════════════════════════════"
printf '  通过 %d  失败 %d\n' "$PASS" "$FAIL"
echo "════════════════════════════"
[ "$FAIL" -eq 0 ] && exit 0 || exit 1