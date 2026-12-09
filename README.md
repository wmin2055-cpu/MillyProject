# 运营邮件管理模块 · Monorepo

Milly 运营后台的推广邮件管理模块，前后端在同一仓库统一管理。

## 目录结构

```
mailops/
├── backend/          Spring Boot 3.2 + Java 21 + PostgreSQL 17
├── frontend/         Vue 3 + Vite 5 + Element Plus
├── docs/
│   ├── design/       技术方案
│   └── prototype/    原型截图与示例邮件
└── scripts/          一键启动与验证脚本
```

## 快速开始

### 1. 环境要求

| 组件 | 版本 | 说明 |
|---|---|---|
| JDK | 21 | 后端编译运行 |
| Maven | 3.9+ | 后端构建 |
| Node.js | 18+ | 前端构建 |
| PostgreSQL | 17 | 数据库，需启用 `pg_trgm` |

后端环境变量可参考 `backend/env.example.sh`。

### 2. 初始化数据库

```bash
# 建库（默认 mailops / 用户 mailops）
createdb -U mailops mailops

# 建表与示例数据
psql -U mailops -d mailops -f backend/sql/schema.sql
```

`schema.sql` 会自动创建 `pg_trgm` 扩展、月度 RANGE 分区与示例数据。生产环境需注意分区提前创建，见 `docs/design` 方案第 4 节。

### 3. 启动服务

```bash
# 后端（默认 8090）
cd backend && mvn spring-boot:run

# 前端（默认 5173，已配置 /api 代理到后端）
cd frontend && npm install && npm run dev
```

前端开发服务器代理 `/api` 到 `http://127.0.0.1:8090`，改端口需同步改 `frontend/vite.config.js`。

### 4. 验证

```bash
# 后端单元测试
cd backend && mvn test

# 全链路验证（需后端与数据库已启动）
cd backend && ./verify.sh

# 前端生产构建（按路由分包）→ frontend/dist/
cd frontend && npm run build
```

### 5. 打包（前端内嵌进 jar）

前端产物要由 Spring Boot 直接托管，必须打成单包并放进 `resources/static/`。这一步以前靠人工拷贝，漏拷或拷成分包产物会让 jar 里 `index.html` 引用的 `app.js` 不存在 → 白屏。现在固定为脚本：

```bash
# 单包构建 → 同步到 backend/src/main/resources/static → 自校验
bash scripts/build-frontend.sh

# 打包（必须带 clean：target/classes/static 是增量复制，只增不删）
cd backend && mvn clean package -DskipTests

# 校验 jar 内嵌的前端确实是本次单包产物、无旧分包残留
bash scripts/build-frontend.sh --verify-jar
```

其他用法：`--keep` 只构建不动 static；`--verify` 只校验 static 与 `frontend/dist-single` 是否一致。

两种构建模式输出到不同目录（`dist/` 与 `dist-single/`），互不覆盖，见 `frontend/vite.config.js` 注释。

## 功能范围（P1–P5）

| 页面 | 路径 | 说明 |
|---|---|---|
| P1 推广邮件列表 | `/#/campaigns` | 筛选、分页、预览、再次群发、删除 |
| P2 模板编排编辑器 | `/#/editor` | 7 类内容模块、拖拽排序、实时预览 |
| P3 用户分类管理 | `/#/segments` | 7 个预置分类、阈值校验 |
| P4 群发用户选择 | `/#/target` | 分类圈选、单人搜索、排除规则、二次确认 |
| P5 发送详情 | `/#/detail/:batchNo` | 效果统计、邮件回看、再次群发 |

## 核心设计

**单一渲染源**：`backend/render/MailRendererImpl` 是预览和实发的唯一 HTML 来源，物理上不可能漂移。前端编辑器每次变更防抖 300ms 调用 `/api/mail/preview`，群发提交时后端用同一渲染器生成正式 HTML。

**邮件客户端兼容**：输出为 table 布局、600px 定宽、样式全部内联，不输出 `<style>` 标签（客户端会剥离）。

**合规告警**：缺少品牌头部、页脚、退订说明、隐私协议时渲染器返回 warnings，不静默通过。

## 当前完成度

已完成可点原型：前后端与数据库跑通全流程，渲染器有 11 个单元测试。

**尚未完成**（需在生产环境推进）：

- 真实邮件服务商接入（当前发送成功/失败数不回传）
- Redis 队列与独立 Worker（限速设计已定，未落地）
- 逐条收件人明细展示（第一期不做，见 PRD 第 8 节）
- 20 万量级压测与邮件客户端真机兼容验证
- 前端组件测试、后端集成测试（当前仅渲染器有单测）

## 文档

- 技术方案：`docs/design/运营邮件管理模块_项目技术方案_JavaPG_v1.2.md`
- 原型截图：`docs/prototype/`
- 示例邮件：`docs/prototype/sample-email.html`
