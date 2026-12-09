#!/usr/bin/env bash
# ============================================================
# 前端构建 → 内嵌进后端 jar
#
# 一期/二期一直靠人工把 frontend/dist 拷进 backend/src/main/resources/static，
# 漏拷或拷成分包产物时，jar 内嵌后会白屏（index.html 引用的 app.js 不存在）。
# 这个脚本把这一步固定下来，并在拷贝后自校验。
#
# 用法：
#   bash scripts/build-frontend.sh          # 单包构建 + 拷进 static + 自校验
#   bash scripts/build-frontend.sh --keep   # 只构建，不动 static
#   bash scripts/build-frontend.sh --verify # 不构建，只校验 static 与 dist-single 一致
#
# 之后打包 jar：
#   cd backend && mvn package -DskipTests
# ============================================================
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
FE="$ROOT/frontend"
STATIC="$ROOT/backend/src/main/resources/static"
MODE="${1:-build}"

say()  { printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }
ok()   { printf '  \033[32m✓\033[0m %s\n' "$*"; }
die()  { printf '\n\033[31m✗ %s\033[0m\n' "$*"; exit 1; }

# ---------- 校验：static 必须是单包三件套，且与 dist-single 完全一致 ----------
verify_static() {
  say "校验 static 产物"
  for f in index.html app.js app.css; do
    [ -f "$STATIC/$f" ] || die "缺 $STATIC/$f —— static 不是单包产物，打进 jar 会白屏"
  done
  ok "三件套齐全（index.html / app.js / app.css）"

  # index.html 只能引用 /app.js 与 /app.css（引用 /assets/xxx 就是分包产物）
  grep -q 'src="/app.js"' "$STATIC/index.html" || \
    die "index.html 未引用 /app.js —— 拷进来的是分包产物"
  if grep -q '/assets/' "$STATIC/index.html"; then
    die "index.html 引用了 /assets/ —— 拷进来的是分包产物，单包模式下该文件不存在"
  fi
  ok "index.html 只引用 /app.js 与 /app.css"

  # 残留分包目录会让排查变得混乱
  if [ -d "$STATIC/assets" ]; then
    die "$STATIC/assets 残留分包目录，先 rm -rf 再拷单包产物"
  fi

  if [ -d "$FE/dist-single" ]; then
    for f in index.html app.js app.css; do
      cmp -s "$FE/dist-single/$f" "$STATIC/$f" || die "$f 与 frontend/dist-single/$f 不一致（static 是旧产物）"
    done
    ok "与 frontend/dist-single 逐字节一致"
  else
    printf '  \033[33m!\033[0m dist-single 不存在，跳过一致性比对\n'
  fi
}

case "$MODE" in
  --verify)
    verify_static
    exit 0
    ;;
  --verify-jar)
    # 校验已打好的 jar：static 必须是单包三件套、内容与 dist-single 一致、无 assets 残留
    say "校验 jar 内嵌前端"
    JAR="${2:-$ROOT/backend/target/mailops-demo-0.1.0.jar}"
    [ -f "$JAR" ] || die "找不到 jar：$JAR"
    python3 - "$JAR" "$FE/dist-single" <<'PY'
import hashlib, sys, zipfile

jar, dist = sys.argv[1], sys.argv[2]
z = zipfile.ZipFile(jar)
names = [n for n in z.namelist() if n.startswith('BOOT-INF/classes/static')]
files = {n.rsplit('/', 1)[-1]: n for n in names if not n.endswith('/')}

missing = [f for f in ('index.html', 'app.js', 'app.css') if f not in files]
if missing:
    sys.exit(f'✗ jar 内 static 缺 {missing}')

stale = [n for n in names if '/assets/' in n or n.endswith('.map')]
if stale:
    sys.exit(f'✗ jar 内 static 残留 {len(stale)} 个旧分包文件，例如 {stale[:2]}；改 mvn clean package 重打')

html = z.read(files['index.html']).decode('utf8', 'ignore')
if '/assets/' in html or 'src="/app.js"' not in html:
    sys.exit('✗ jar 内 index.html 不是单包产物')

for f in ('index.html', 'app.js', 'app.css'):
    d = hashlib.md5(z.read(files[f])).hexdigest()
    local = hashlib.md5(open(f'{dist}/{f}', 'rb').read()).hexdigest()
    if d != local:
        sys.exit(f'✗ jar 内 {f} 与 dist-single 不一致（jar 是旧产物，需重新打包）')
print('  ✓ jar 内只有单包三件套，无 assets 残留')
print('  ✓ 三个文件均与 frontend/dist-single 逐字节一致')
PY
    ok "jar 内嵌前端可上线"
    exit 0
    ;;
  --keep)
    say "单包构建（不拷 static）"
    cd "$FE"
    [ -d node_modules ] || npm ci --no-audit --no-fund
    SINGLE_BUNDLE=1 npm run build
    ok "产物在 frontend/dist-single/"
    exit 0
    ;;
esac

# ---------- 1. 单包构建 ----------
say "单包构建（SINGLE_BUNDLE=1）"
cd "$FE"
[ -d node_modules ] || npm ci --no-audit --no-fund
SINGLE_BUNDLE=1 npm run build
for f in index.html app.js app.css; do
  [ -f "dist-single/$f" ] || die "构建未产出 dist-single/$f"
done
ok "dist-single/ 三件套就绪"

# ---------- 2. 覆盖 static（先清空，避免旧 assets 残留） ----------
say "同步到 backend/src/main/resources/static"
rm -rf "$STATIC"
mkdir -p "$STATIC"
cp dist-single/index.html dist-single/app.js dist-single/app.css "$STATIC"/
ok "已复制 3 个文件到 resources/static"

# ---------- 3. 自校验 ----------
verify_static

say "完成"
echo "  下一步："
echo "    cd backend && mvn clean package -DskipTests"
echo "    # 必须带 clean：target/classes/static 是增量复制，只增不删，"
echo "    # 不 clean 会把上一版的分包 assets/ 一起打进 jar。"
echo "    # 打包后用 scripts/build-frontend.sh --verify-jar 复查。"
