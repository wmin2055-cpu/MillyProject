# 运营邮件管理模块 · Monorepo

Milly 运营后台的推广邮件管理模块，前后端在同一仓库统一管理。二期已加入登录鉴权、角色权限、真实发信通道、分批限速与逐条明细。

## 目录结构

```
mailops/
├── backend/          Spring Boot 3.2.4 + Java 21 + PostgreSQL 15/17
│   └── sql/
│       ├── schema.sql            一期表结构（含示例数据）
│       └── migration/            二期迁移，必须按序执行
├── frontend/         Vue 3 + Vite 5 + Element Plus
├── docs/
│   ├── 运维手册.md                部署、备份、故障处理（二期）
│   ├── 运营使用手册.md            运营人员操作指南（二期）
│   ├── 开发交接说明.md            架构、接口、已知缺陷（二期）
│   ├── design/                   技术方案与界面设计
│   └── prototype/                原型截图与示例邮件
└── scripts/          启动、构建、部署脚本
```

## 三份手册先看哪个

| 你是 | 看这个 |
|---|---|
| 要把系统装到服务器、保证它不挂 | `docs/运维手册.md` |
| 要用系统发营销邮件 | `docs/运营使用手册.md` |
| 要改这套代码 | `docs/开发交接说明.md` |

三份手册里所有命令都在真实机器上执行过，输出是实际抓取的。已知缺陷在运维手册第 9 节统一登记（编号 1–10），另外两份手册引用同一套编号。

## 快速开始

### 1. 环境要求

| 组件 | 版本 | 说明 |
|---|---|---|
| JDK | 21 | 后端编译运行。**必须是 21**，17 编译不过 |
| Maven | 3.9+ | 后端构建 |
| Node.js | 18+ | 前端构建 |
| PostgreSQL | 15 或 17 | 需启用 `pg_trgm` 扩展 |

构建环境变量参考 `backend/env.example.sh`（拷成 `backend/env.sh` 后 source，`scripts/dev.sh` 会自动读取）。

### 2. 初始化数据库

**二期必须跑五个 SQL，顺序不能变**（`schema.sql` 只建一期表，不跑后面四个会登录失败或并发提交 500）：

```bash
createdb -U mailops mailops
psql -U mailops -d mailops -c 'CREATE EXTENSION IF NOT EXISTS pg_trgm'

psql -U mailops -d mailops -f backend/sql/schema.sql
psql -U mailops -d mailops -f backend/sql/migration/002_phase2.sql
psql -U mailops -d mailops -f backend/sql/migration/003_auth_seed.sql
psql -U mailops -d mailops -f backend/sql/migration/004_provider_dedup.sql
psql -U mailops -d mailops -f backend/sql/migration/005_phase2_sched_idem.sql
```

五个脚本都幂等，可重复执行。**但 `003_auth_seed.sql` 会把三个初始账号的口令重置回初始值**，改过口令后不要再跑它。

`005_phase2_sched_idem.sql` 建 `mail_batch_no_seq`（批次号原子分配）与 `mail_submit_idem`（提交幂等），给 `mail_batch` 加 `build_started_at` / `build_attempts`（僵尸兜底），建定时扫描索引 `idx_batch_schedule_due`，并把回执去重键换成 `uq_provider_event_dedup_v2`（去掉 `event_time`，避免服务商重推跨分钟事件重复计数；换键前会先删历史重复行）。**漏跑 005 的症状**：服务能起能登录，但并发提交撞批次号唯一键报 500，构建卡住后没有兜底列，回执仍会重复累加。

跑完自检：`select count(*) from pg_tables where schemaname='public'` 期望 **21**。

初始账号见运维手册 5.2：`admin` / `Admin@12345`、`operator` / `Operator@12345`、`viewer` / `Viewer@12345`。上线前必须改。

`schema.sql` 内置的明细分区只到 **2027-02**，之后需手工补分区（命令见运维手册 4.4）。

### 3. 启动服务

最简单的方式：

```bash
# 两个终端分别跑
bash scripts/dev.sh backend     # 后端，8090
bash scripts/dev.sh frontend    # 前端，5173
```

> **端口注意**：`application.properties` 里写的是 `server.port=8080`，但 `scripts/dev.sh` 用 `--server.port=8090` 覆盖成了 8090，`frontend/vite.config.js` 的代理也指向 8090。所以**用 dev.sh 启动就是 8090**；如果直接 `mvn spring-boot:run`（不经 dev.sh）则是 8080，此时前端代理会连不上，需要自己加 `--server.port=8090` 或改 vite 配置。

手工启动：

```bash
cd backend && mvn spring-boot:run -Dspring-boot.run.arguments=--server.port=8090
cd frontend && npm install && npm run dev
```

启动后打开 `http://127.0.0.1:5173`，会跳登录页。后端健康检查：

```bash
curl -s http://127.0.0.1:8090/api/health
```

关键字段：`status=UP`、`dbOk=true`、`mailMode`（`simulated` = 模拟发送，邮件不会真的发出去）、`demoSourceAllowed`。

### 4. 本地跑通需要的环境变量

二期的演示数据源默认是 **fail-closed**（防止生产误用演示用户表）。本地开发必须显式开启，否则人数估算直接 422、提交批次直接失败：

```bash
export MAIL_ALLOW_DEMO_SOURCE=true
```

发信通道默认 `mail.provider=mock`，即模拟发送。要验证真实 SMTP 投递，配完 `smtp.*` 后把 `mail.provider` 改成 `smtp`，并**用 `/api/health` 的 `mailMode` 字段确认真的切过去了**——凭据不全时应用不会启动失败，而是静默降级回 mock（见开发交接说明 3 节）。

### 5. 验证

```bash
# 后端单元测试（48 个用例）
cd backend && mvn -B test

# 全链路验证（17 组、218 项断言，需后端与数据库已启动）
cd backend && ./verify.sh
# 只跑某一组： ./verify.sh -k auth

# 前端生产构建（按路由分包）→ frontend/dist/
cd frontend && npm run build
```

`verify.sh` 实测输出 **通过 218 / 失败 0 / 跳过 0**（RC=0），覆盖鉴权、渲染器、人数统计、端到端群发、限速、回执回调、退订闭环、失败重试、幂等并发，以及第 14 组「评审整改专项」的 B-3/B-4/B-5/B-6。

> **注意 B-5 段断言存在时序敏感**：同一小时内另一次独占运行出现 `通过 216 失败 2`，两项失败都在 B-5 段（`B-5 造出到点定时批次` 期望 `scheduled` 实际 `sent`、`B-5 推进后 build_status 已脱离 pending` 期望 `1` 实际 `0`）。原因是该断言先用 `now` 建批、再把库里的 `scheduled_at` 改成 2 分钟前，若调度器恰好在断言查询前把它推进完（mock 通道 2 人 3 秒发完），期望值就落空。**看到 B-5 段零星失败时先重跑确认，不要当成产品回归**；这条已记为验证脚本缺陷（运维手册 8.8）。

单测实测（`target/surefire-reports/`）：`Phase2ReviewFixesTest` 13 + `MailSenderTest` 5 + `MailRendererImplTest` 11 + `CoreLogicTest` 19 = **48 全绿**。

**`verify.sh` 必须独占跑**：它会 `DROP TABLE` 重建演示表、`pkill` 旧进程、占用 8091/8092。脚本自带 `flock`，第二个实例会 `exit 2`；同时开着演示实例读写同库也会互相污染。详见运维手册 8.8。

> 早期版本这里写着「脚本测不出构建事务竞态（缺陷 9）」——**该缺陷已修复**，第 5c 组（`./verify.sh -k 竞态`，连提 8 次）与第 14 组 B-4 段现在直接覆盖它。

### 6. 打包（前端内嵌进 jar）

前端产物要由 Spring Boot 直接托管，必须打成单包并放进 `resources/static/`。这一步以前靠人工拷贝，漏拷或拷成分包产物会让 jar 里 `index.html` 引用的 `app.js` 不存在 → 白屏。现在固定为脚本：

```bash
# 单包构建 → 同步到 backend/src/main/resources/static → 自校验
bash scripts/build-frontend.sh

# 打包（必须带 clean：target/classes/static 是增量复制，只增不删）
cd backend && mvn clean package -DskipTests

# 校验 jar 内嵌的前端确实是本次单包产物、无旧分包残留
bash scripts/build-frontend.sh --verify-jar
```

实测两个校验命令的输出都是 `静态单文件校验通过` / `jar 内静态资源校验通过`。

其他用法：`--keep` 只构建不动 static；`--verify` 只校验 static 与 `frontend/dist-single` 是否一致。

两种构建模式输出到不同目录（`dist/` 与 `dist-single/`），互不覆盖，见 `frontend/vite.config.js` 注释。

## 功能范围（P0–P5）

| 页面 | 路径 | 说明 |
|---|---|---|
| P0 登录 | `/#/login` | 账号口令登录，5 次失败锁 10 分钟 |
| P1 推广邮件列表 | `/#/campaigns` | 按关键词/类型/状态筛选、查看、再次群发 |
| P2 模板编排编辑器 | `/#/editor` | 7 类内容模块、拖拽排序、实时预览、合规提示 |
| P3 用户分类管理 | `/#/segments` | 7 个预置分类、可调阈值（管理员） |
| P4 群发用户选择 | `/#/target` | 分类圈选、单人搜索、排除规则、速率、二次确认 |
| P5 发送详情 | `/#/detail/:batchNo` | 进度统计、失败原因分布、逐条明细、重试失败项 |

页面清单和每页的按钮文案见 `docs/运营使用手册.md` 附录。

## 核心设计

**单一渲染源**：`backend/.../render/MailRendererImpl` 是预览和实发的唯一 HTML 来源，物理上不可能漂移。前端编辑器每次变更防抖 300ms 调用 `/api/mail/preview`，群发提交时后端用同一渲染器生成正式 HTML。

**邮件客户端兼容**：输出为 table 布局、600px 定宽、样式全部内联，不输出 `<style>` 标签（客户端会剥离）。

**队列不依赖中间件**：没有 Redis / MQ。`mail_recipient`（明细，按月分区）+ `mail_batch_slice`（分片）+ `mail_rate_gate`（预约式限速）三张表承担队列职责，靠 `lease_until` + `UPDATE` 行锁领取。**这套机制只在单实例下正确**，多实例会互相抢明细（运维手册缺陷 7）。

**提交是异步的**：`POST /api/campaigns` 同步只落批次 + 建限速门，2 秒内返回，`total` 初始为 0；收件人集合在后台构建，构建完成回填。前端要轮询 `/progress` 拿真实人数。

**口径纪律**：未接入送达回执前只有"提交成功率"（`ok_cnt / total`），不叫"送达率"。`ProgressController` 里字段名是 `submissionSuccessRate`。

**合规校验分级**：渲染器返回 `warnings` 列表，但**只有缺少退订链接会真的阻断投递**（`TEMPLATE_INVALID`）。缺品牌主标题、版权文案、隐私协议链接只提示不拦（实测这几种都能正常发出），见运营手册 4.2。

## 当前状态（二期）

**当前状态（二期，二审修复后）**：

- 登录鉴权与三角色权限（admin / operator / viewer），越权 403
- 7 类内容模块编排 + 单一渲染源 + 实时预览；邮件 HTML 链接协议白名单（B-3）
- 真实人数统计（`count(*)`，与最终发送行数一致，不用比例估算）；退订/内部账号**强制排除**（B-6）
- 定时发送（`ScheduleDispatcher`，到点自动推进，B-5）；立即发送同样可用
- 分批限速（1000/3000/5000/10000 封每小时，预约式 pacing）
- 逐条明细、失败原因分布、只重投失败项；**构建失败可手动重建**（B-4）
- 提交幂等键（B-8）+ 批次号原子分配（B-7），20 并发提交全部成功
- 服务商回执 HMAC 验签、未配置密钥一律 401（B-1）；退订密钥无默认值（B-2）
- SMTP / DirectMail 双通道，凭据缺失时降级模拟并显式标注
- 备份恢复流程（含 `pg_dump` / `psql` 全流程实测）

**仍未修复（详见运维手册 9.1 / 开发交接说明 6.10）**：

| # | 缺陷 | 影响 |
|---|---|---|
| 1 | 发送中改速率无接口（`RateGate.updateRate` 无调用方） | 页面提示是空头承诺，速率只能提交时定 |
| 2 | `deploy.sh` 不认 Alinux 发行版（`ID=alinux` 直接 die） | 本机无法用一键脚本，按运维手册 3.1 手工部署 |
| 3 | `deploy.sh` 不执行 002/003/004/**005** 迁移 | 脚本部署得到「看起来起来了、实际全坏」的实例 |
| 4 | 分区不自动预建（`partition.auto-create` 是空开关） | 跨月未手工建分区时提交被拒（`M9-AC2`） |
| 5 | 多实例抢同一批明细 | 只支持单实例部署；扩容须拆 worker |

**尚未落地**：

- 自动建分区（需人工按月补，否则跨月后提交被拒）
- 监控指标与告警（无 Prometheus 端点，靠每日巡检 SQL）
- 20 万量级压测、邮件客户端真机兼容验证
- 前端组件测试（当前后端 48 个单测全绿 + `verify.sh` 218 项全链路；**无 HTTP 层单测、无前端测试**，前端行为需手工验证）

## 文档

- 运维手册：`docs/运维手册.md`（部署、升级、备份、故障、缺陷登记）
- 运营使用手册：`docs/运营使用手册.md`（逐页操作、错误码、硬规矩）
- 开发交接说明：`docs/开发交接说明.md`（架构、接口清单、缺陷根因与修复方向）
- 技术方案：`docs/design/运营邮件管理模块_项目技术方案_JavaPG_v1.2.md`
- 原型截图：`docs/prototype/`
- 示例邮件：`docs/prototype/sample-email.html`