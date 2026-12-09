#!/usr/bin/env bash
# MillyProject 运营邮件管理模块 · 一键部署脚本
# 适用：Ubuntu 20.04+ / Debian 11+ / CentOS 8+ / Rocky / AlmaLinux / openEuler
# 用法：sudo bash deploy.sh
set -uo pipefail

DB_NAME=mailops
DB_USER=mailops
DB_PASS_FILE=/opt/mailops/.dbpass
APP_DIR=/opt/mailops
APP_PORT=8080
JAR_NAME=mailops-demo-0.1.0.jar
SERVICE=mailops

say()  { printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }
ok()   { printf '  \033[32m✓\033[0m %s\n' "$*"; }
warn() { printf '  \033[33m!\033[0m %s\n' "$*"; }
die()  { printf '\n\033[31m✗ %s\033[0m\n' "$*"; exit 1; }

[ "$(id -u)" -eq 0 ] || die "请用 root 运行：sudo bash deploy.sh"

# ---------- 1. 识别系统 ----------
say "识别系统环境"
if [ -f /etc/os-release ]; then
  . /etc/os-release
  OS_ID="${ID:-unknown}"; OS_VER="${VERSION_ID:-0}"; OS_NAME="${PRETTY_NAME:-$OS_ID}"
else
  die "无法识别系统（缺 /etc/os-release）"
fi
ARCH=$(uname -m)
ok "$OS_NAME / $ARCH"
case "$OS_ID" in
  ubuntu|debian) FAMILY=deb ;;
  centos|rhel|rocky|almalinux|fedora|openeuler|anolis) FAMILY=rpm ;;
  *) die "暂不支持的发行版：$OS_ID" ;;
esac
ok "包管理器族：$FAMILY"

# ---------- 2. 安装 JDK 21 / PostgreSQL ----------
say "安装 JDK 与 PostgreSQL"
if [ "$FAMILY" = deb ]; then
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -qq || warn "apt update 有警告，继续"
  apt-get install -y -qq openjdk-21-jre-headless postgresql postgresql-contrib curl || \
    die "apt 安装失败（可能需要先换源）"
elif [ "$FAMILY" = rpm ]; then
  if command -v dnf >/dev/null; then PM=dnf; else PM=yum; fi
  $PM install -y java-21-openjdk-headless postgresql-server postgresql-contrib curl || \
    die "$PM 安装失败（可能需要先换源）"
  [ -f /var/lib/pgsql/data/PG_VERSION ] || postgresql-setup --initdb >/dev/null 2>&1 || true
fi

JAVA_BIN=$(command -v java || true)
[ -x "$JAVA_BIN" ] || die "JDK 未安装成功"
JAVA_VER=$("$JAVA_BIN" -version 2>&1 | head -1)
ok "$JAVA_VER"

# ---------- 3. 启动 PostgreSQL ----------
say "启动 PostgreSQL"
if command -v systemctl >/dev/null; then
  systemctl enable --now postgresql >/dev/null 2>&1 || systemctl enable --now postgresql-17 >/dev/null 2>&1 || true
  systemctl is-active postgresql >/dev/null 2>&1 || systemctl is-active postgresql-17 >/dev/null 2>&1 || \
    warn "PostgreSQL 服务未启动，请检查"
else
  service postgresql start >/dev/null 2>&1 || warn "无法启动 PostgreSQL"
fi

# 找 psql（部分镜像只装了 server 不带 client 路径）
PSQL=$(command -v psql || ls /usr/lib/postgresql/*/bin/psql 2>/dev/null | head -1 || true)

# 若系统没有 psql 客户端，改用 JDBC 建库（脚本后续步骤会处理）
if [ -z "$PSQL" ]; then
  warn "系统无 psql 客户端，将用 JDBC 建库"
fi

# 等数据库真正可用
for i in $(seq 1 20); do
  if [ -n "$PSQL" ] && su - postgres -c "$PSQL -tAc 'select 1'" >/dev/null 2>&1; then
    ok "数据库就绪"; break
  fi
  sleep 1
done

# ---------- 4. 建库建用户 ----------
say "初始化数据库"
mkdir -p "$APP_DIR"
if [ ! -f "$DB_PASS_FILE" ]; then
  # 生成随机密码（不含引号等特殊字符）
  DB_PASS=$(head -c 24 /dev/urandom | tr -dc 'A-Za-z0-9' | head -c 20)
  printf '%s' "$DB_PASS" > "$DB_PASS_FILE"
  chmod 600 "$DB_PASS_FILE"
  ok "已生成数据库密码（保存在 $DB_PASS_FILE，仅 root 可读）"
else
  DB_PASS=$(cat "$DB_PASS_FILE")
  ok "复用已有数据库密码"
fi

if [ -n "$PSQL" ]; then
  HAS_ROLE=$(su - postgres -c "$PSQL -tAc \"SELECT 1 FROM pg_roles WHERE rolname='$DB_USER'\"" 2>/dev/null | tr -d '[:space:]')
  if [ -z "$HAS_ROLE" ]; then
    su - postgres -c "$PSQL -c \"CREATE ROLE $DB_USER LOGIN PASSWORD '$DB_PASS'\"" >/dev/null || die "建用户失败"
  fi
  HAS_DB=$(su - postgres -c "$PSQL -tAc \"SELECT 1 FROM pg_database WHERE datname='$DB_NAME'\"" 2>/dev/null | tr -d '[:space:]')
  if [ -z "$HAS_DB" ]; then
    su - postgres -c "$PSQL -c \"CREATE DATABASE $DB_NAME OWNER $DB_USER\"" >/dev/null || die "建库失败"
  fi
  ok "数据库 $DB_NAME / 用户 $DB_USER 就绪"
else
  warn "跳过 psql 建库，由 JDBC 步骤完成"
fi

# ---------- 5. 应用目录与文件 ----------
say "安装应用文件"
mkdir -p "$APP_DIR"/{scripts,logs,sql}
[ -f "$APP_DIR/$JAR_NAME" ] && ok "jar 已存在" || warn "jar 待上传：$APP_DIR/$JAR_NAME"
[ -f "$APP_DIR/sql/schema.sql" ] && ok "建表脚本已存在" || warn "建表脚本待上传：$APP_DIR/sql/schema.sql"

if [ ! -f "$APP_DIR/sql/schema.sql" ] || [ ! -f "$APP_DIR/$JAR_NAME" ]; then
  die "缺少 jar 或 schema.sql，请先上传到 $APP_DIR"
fi

# ---------- 6. 执行建表 ----------
say "建表与种子数据"
# schema.sql 含 DROP TABLE，重跑会清空数据 —— 仅在库为空时执行
NEED_INIT=1
if [ -n "$PSQL" ]; then
  EXIST=$(PGPASSWORD="$DB_PASS" "$PSQL" -h 127.0.0.1 -U "$DB_USER" -d "$DB_NAME" -tAc \
    "SELECT 1 FROM information_schema.tables WHERE table_name='mail_batch'" 2>/dev/null | tr -d '[:space:]')
  [ -n "$EXIST" ] && NEED_INIT=0
fi

if [ "$NEED_INIT" = "1" ]; then
  if [ -z "$PSQL" ]; then
    warn "无 psql 客户端，无法执行建表，请手动导入 $APP_DIR/sql/schema.sql"
  else
    # pg_trgm 扩展需超级用户，普通库用户无权创建
    su - postgres -c "$PSQL -d $DB_NAME -c 'CREATE EXTENSION IF NOT EXISTS pg_trgm'" >/dev/null 2>&1 || \
      warn "pg_trgm 扩展创建失败（模糊搜索可能不可用）"

    PGPASSWORD="$DB_PASS" "$PSQL" -h 127.0.0.1 -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=0 \
      -f "$APP_DIR/sql/schema.sql" > "$APP_DIR/logs/schema.log" 2>&1
    ERRS=$(grep -ci "error" "$APP_DIR/logs/schema.log" 2>/dev/null); ERRS=${ERRS:-0}
    if [ "$ERRS" -gt 0 ]; then
      warn "建表日志有 $ERRS 处 error，最近 5 行："
      grep -i "error" "$APP_DIR/logs/schema.log" | head -5
    else
      ok "建表完成，无报错"
    fi
  fi
else
  ok "检测到已有数据表，跳过建表（不覆盖现有数据）"
fi

# ---------- 7. 写配置文件 ----------
say "写入应用配置"
cat > "$APP_DIR/application.properties" <<EOF
spring.application.name=mailops
server.port=$APP_PORT

spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/$DB_NAME
spring.datasource.username=$DB_USER
spring.datasource.password=$DB_PASS
spring.datasource.driver-class-name=org.postgresql.Driver
spring.datasource.hikari.maximum-pool-size=10

logging.level.root=INFO
logging.level.com.mailops=INFO
logging.file.name=$APP_DIR/logs/app.log
EOF
chmod 600 "$APP_DIR/application.properties"
ok "配置已写入（含数据库密码，仅 root 可读）"

# ---------- 8. systemd 守护 ----------
say "配置开机自启"
cat > /etc/systemd/system/$SERVICE.service <<EOF
[Unit]
Description=MillyProject MailOps
After=network.target postgresql.service
Wants=postgresql.service

[Service]
Type=simple
User=root
WorkingDirectory=$APP_DIR
ExecStart=$JAVA_BIN -jar $APP_DIR/$JAR_NAME --spring.config.additional-location=file:$APP_DIR/application.properties
Restart=always
RestartSec=10
StandardOutput=append:$APP_DIR/logs/stdout.log
StandardError=append:$APP_DIR/logs/stderr.log

[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload
systemctl enable $SERVICE >/dev/null 2>&1
ok "systemd 服务已注册（$SERVICE）"

# ---------- 9. 启动并验证 ----------
say "启动应用"
systemctl restart $SERVICE
READY=""
for i in $(seq 1 40); do
  sleep 2
  C=$(curl -s -o /dev/null -w "%{http_code}" --max-time 5 "http://127.0.0.1:$APP_PORT/api/health" 2>/dev/null)
  if [ "$C" = "200" ]; then READY=1; ok "健康检查通过（${i}0 秒内）"; break; fi
done

if [ -z "$READY" ]; then
  warn "健康检查未通过，最近日志："
  tail -20 "$APP_DIR/logs/stderr.log" 2>/dev/null
  tail -20 "$APP_DIR/logs/app.log" 2>/dev/null
  die "启动失败，请查看上方日志"
fi

# ---------- 10. 结果 ----------
say "部署完成"
PUBLIC_IP=$(curl -s --max-time 8 ifconfig.me 2>/dev/null || echo "")
echo "  应用地址: http://${PUBLIC_IP:-<服务器IP>}:$APP_PORT/"
echo "  数据目录: $APP_DIR"
echo "  日志:     $APP_DIR/logs/"
echo "  服务管理: systemctl status|restart|stop $SERVICE"
echo "  数据库密码: sudo cat $DB_PASS_FILE"
echo
echo "  若外网打不开，请在云服务器安全组放行 TCP $APP_PORT"