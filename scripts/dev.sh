#!/usr/bin/env bash
# 一键启动前后端开发环境
# 用法: bash scripts/dev.sh [backend|frontend|all]
set -uo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MODE="${1:-all}"

start_backend() {
  echo "=== 启动后端 (8090) ==="
  cd "$ROOT/backend" || exit 1
  [ -f ./env.sh ] && source ./env.sh
  exec mvn spring-boot:run -Dspring-boot.run.arguments=--server.port=8090
}

start_frontend() {
  echo "=== 启动前端 (5173) ==="
  cd "$ROOT/frontend" || exit 1
  [ -d node_modules ] || npm install --no-audit --no-fund
  exec npm run dev
}

case "$MODE" in
  backend)  start_backend ;;
  frontend) start_frontend ;;
  all)
    echo "先后端、再前端的场景请开两个终端："
    echo "  终端1: bash scripts/dev.sh backend"
    echo "  终端2: bash scripts/dev.sh frontend"
    exit 0
    ;;
  *) echo "用法: bash scripts/dev.sh [backend|frontend|all]"; exit 1 ;;
esac