# 运营（推广）邮件管理模块 · 项目技术方案（Java + PostgreSQL）

| 项目 | 内容 |
|---|---|
| 模块名称 | 运营邮件管理（推广邮件管理） |
| 依据文档 | 《运营邮件管理模块PRD V1.0（原型评审版）》、`运营邮件管理模块原型.html` |
| 方案版本 | V1.2（后端 Java + 数据库 PostgreSQL） |
| 覆盖范围 | P1 推广邮件列表、P2 模板编排编辑器、P3 用户分类管理、P4 群发用户选择、P5 发送详情 |
| 相对 V1.1 的变更 | 数据库 MySQL 8 → **PostgreSQL 16**；恢复 jsonb 列与列内查询能力；恢复 pg_trgm 模糊搜索；明细表恢复声明式分区；数据访问层改为 JPA + JdbcTemplate |
| 方案状态 | 待客户确认（含 6 项关键口径，见第 10 节） |

---

## 1. 范围与边界

### 1.1 本期交付

1. 五个页面的前端实现，视觉与交互对齐高保真原型。
2. 邮件模板的 CRUD、草稿、版本快照；7 类内容模块（brand / text / article / media / promo / community / footer）的可编排能力。
3. blocks JSON → 邮件 HTML 的渲染管线（Java 实现，全系统唯一渲染源）。
4. 群发任务：分类圈选、单人添加、排除规则、立即/定时、速率与优先级、二次确认。
5. 异步群发执行：分批、全局限速、重试、进度与成败回写。
6. 用户分类阈值维护与预估人数统计。
7. 批次详情与效果统计回看。

### 1.2 明确不做（本期）

- 邮件模板多语言、A/B 版本（PRD 第 8 节后续迭代）。
- 逐条收件人明细的页面展示与导出（但**明细必须入库**，见 5.1）。
- 视频素材。
- 分类的新增/删除/重命名（PRD 明确禁止，仅保留阈值可调）。

### 1.3 外部依赖

| 依赖项 | 用途 | 不满足的后果 |
|---|---|---|
| 用户中心接口或只读库 | 邮箱、积分余额、最近登录时间、累计付费金额、退订状态、内部测试账号标记 | 分类圈选与人数统计无法实现 |
| 邮件发送服务商 | 实际投递（阿里云 DirectMail / 腾讯云 / SendGrid / SES） | 只能做模拟发送 |
| 退订/退信回调地址 | 送达率、失败原因、退订回执 | 效果统计只能显示"提交成功" |
| 素材存储（对象存储 + CDN） | 图片 / GIF 上传与外链 | 需降级为 Base64 内嵌（体积大、易被判垃圾邮件） |
| 现有后台登录态与权限体系 | 谁可编辑、谁可群发 | 本期先按两角色近似实现，待权限方案定稿再细化 |
| PostgreSQL 16 实例 | 主库与只读副本 | 低于 12 版本缺少声明的分区与 jsonb 部分能力，需评估 |

---

## 2. 技术选型

### 2.1 后端栈

| 层 | 选型 | 选型理由 |
|---|---|---|
| 语言与框架 | **Java 21 + Spring Boot 3.2** | 与现有后台同栈，复用登录态、权限、审计、发布流程；Java 21 虚拟线程承担邮件 API 的 IO 等待 |
| 数据访问 | **Spring Data JPA（Hibernate 6.4）+ JdbcTemplate** | 单表 CRUD 用 JPA；批量写明细、分类集合统计、分区查询用 JdbcTemplate 手写 SQL。两者分工明确，不互相打架 |
| jsonb 映射 | Hibernate 6 `@JdbcTypeCode(SqlTypes.JSON)` | blocks 直接映射为强类型对象，读写都在 POJO 层，不用手拼 JSON 字符串 |
| JSON 多态 | Jackson `@JsonTypeInfo` + `@JsonSubTypes` | blocks 按 type 反序列化为具体模块类，字段拼错编译期即报错 |
| HTML 构建 | Jsoup | 构建 DOM 树自动转义文案（含 `&`、`<` 不破坏结构），杜绝字符串拼接注入 |
| 数据库 | **PostgreSQL 16** | `jsonb` 存 blocks 并支持列内查询；`pg_trgm` 支撑模糊搜索；原生 RANGE 分区管理海量明细；`GIN` 索引加速 jsonb 检索 |
| 迁移工具 | **Flyway 10** | 版本化迁移，PG 支持成熟，与 Spring Boot 集成简单 |
| 缓存与队列 | **Redis 7 + Redisson** | ZSET 延迟队列、Lua 令牌桶全局限速、HINCRBY 进度计数，一套中间件解决 |
| 定时调度 | ShedLock + Spring `@Scheduled` | 多副本下同一任务只执行一次；不引入 XXL-Job 等额外组件 |
| 批处理 | Spring Batch | 收件人集合构建、人数重算的分片与重启能力 |
| 连接池 | HikariCP | Spring Boot 默认；`maximumPoolSize` 是并发真上限 |
| 观测 | Micrometer + Prometheus + Grafana + Loki | 队列积压、发送速率、失败率三指标必看 |
| 测试 | JUnit 5 + Mockito + Testcontainers + Playwright | 渲染器走基线快照对比；PG 与 Redis 用 Testcontainers 起真容器 |

### 2.2 前端栈

| 层 | 选型 | 说明 |
|---|---|---|
| 框架 | Vue 3.4 + TypeScript + Vite + Element Plus | 与原型的信息密度、表格表单形态匹配 |
| 状态与路由 | Pinia + Vue Router | 编排状态单 store，撤销/重做易实现 |
| 模块编排 | SortableJS + 受控渲染 | 7 类模块固定、位置约束刚性，自研比通用低代码引擎可控 |
| 预览 | **iframe + srcDoc，内容来自后端 `POST /api/mail/preview`** | 与后台 CSS 完全隔离；渲染源唯一，预览即实发 |
| 预览交互 | 300ms 防抖 + `AbortController` 取消 | 连续编辑只发最后一次请求 |

### 2.3 为什么这个组合成立：三项能力恰好对上三个难点

| 难点 | PostgreSQL 提供的能力 |
|---|---|
| blocks 要整存、也要能查 | `jsonb` 可整存也可用 `->>`、`@>` 做列内检索；`GIN` 索引让"按某模块类型筛模板"这类需求不必上 ES |
| 单人昵称/邮箱模糊搜索 | `pg_trgm` + `GIN` 索引，`ILIKE '%kw%'` 可走索引，千万级单表仍在百毫秒内 |
| 20 万+ 收件人明细 | 原生 `RANGE` 按月分区，查询只扫目标分区；旧分区 `DETACH` 后直接归档，不锁表 |

### 2.4 被否决的方案及理由

| 候选 | 否决理由 |
|---|---|
| 保留 Node 渲染微服务供 Java 调用 | 为省一点代码引入第二套运行时、第二套 CI、第二套部署单元，运维成本高于收益 |
| Java 渲染器 + 前端本地也渲染（两套逻辑） | 跨语言两套渲染必然漂移，快照测试拦不住，直接违背"预览即实发" |
| MJML 编译邮件 | 对原型中深色背景、衬线大标题、左右双图 VS 徽章等精细版式控制不足，二次适配成本大于自研 |
| Thymeleaf / FreeMarker 渲染 | 每次渲染解析模板，性能差；模块顺序与开关是动态结构，模板引擎表达力不足 |
| MySQL 8 | `jsonb` 能力弱（JSON 列不能高效列内检索）、无 `pg_trgm` 等价物、分区要求分区键进主键会污染查询 |
| RabbitMQ / RocketMQ 做发送队列 | 限速实现别扭（消费端 sleep 阻塞消费线程）；Redis 令牌桶支持全局精确限速且无额外中间件 |
| 用 PG 的 `SKIP LOCKED` 当队列 | 可行但吞吐与限速控制远不如 Redis，且会让发送压力落到主库；仅作为 Redis 不可用时的降级方案 |
| 同步群发（请求内发送） | 20 万级收件人必然超时，无法限速与重试 |

### 2.5 三个必须避开的坑

**① 虚拟线程的 pin 问题**

JDK 21 中虚拟线程遇到 `synchronized` 块会把载体线程 pin 住，等于失去虚拟线程的意义（JDK 22+ 才修复）。渲染器必须无状态化，共享结构用 `ReentrantLock` 或干脆不可变。

**② 虚拟线程不解决连接数**

真正瓶颈是 HikariCP 的 `maximumPoolSize`，不是线程数。Worker 并发按库容量配，不要因为"线程便宜"就无限开。

**③ PostgreSQL 分区键必须在主键内**

PG 的声明式分区要求主键包含分区键。`mail_recipient` 主键设计为 `(id, created_month)`，按 `created_month` 月度分区。这是个硬约束，表结构一开始就要按这个来，后期改代价极大。

---

## 3. 系统架构

```
┌──────────────────────────────────────────────────────────┐
│ 浏览器（现有运营后台内嵌）                                │
│  P1 列表 │ P2 编辑器 │ P3 分类 │ P4 群发 │ P5 详情         │
└───────────────┬──────────────────────────────────────────┘
                │ HTTPS / JSON（复用现有网关与登录态）
┌───────────────▼──────────────────────────────────────────┐
│ API 服务（Spring Boot）                                   │
│  TemplateController │ SegmentController │ CampaignController│
│  PreviewController  │ AssetController   │ CallbackController│
│  ┌─────────────────────────────────────────────┐         │
│  │ mail-render 模块（Java，唯一渲染源）         │         │
│  │ blocks → DOM(Jsoup) → HTML                  │         │
│  └─────────────────────────────────────────────┘         │
└──────┬────────────────┬───────────────────┬──────────────┘
       │                │                   │
┌──────▼──────────┐ ┌───▼──────────────┐ ┌──▼───────────────┐
│ PostgreSQL 16   │ │ Redis 7          │ │ 对象存储 + CDN    │
│ 主库 + 只读副本 │ │ ZSET 延迟队列    │ │ 素材上传          │
│ jsonb / GIN     │ │ Lua 令牌桶       │ └──────────────────┘
│ pg_trgm         │ │ HINCRBY 进度     │
│ 明细月度分区    │ └───┬──────────────┘
└─────────────────┘     │ 拉取 + 取令牌
              ┌─────────▼──────────┐        ┌────────────────┐
              │ Worker（Spring Boot │───────▶│ 邮件服务商 API │
              │ 独立进程，可多副本）│◀───────│ 回执：送达/退信 │
              └────────────────────┘        └────────────────┘
```

### 3.1 六个关键设计决策

**① 渲染器是唯一源，前端不本地渲染**

Java 的 `MailRenderer` 接受 blocks 与上下文，产出完整 HTML。编辑器每次变更经 300ms 防抖后调 `/api/mail/preview` 取 HTML 塞进 iframe；提交群发时后端调同一个 `MailRenderer` 并落库。**预览与实发由同一份代码产出，物理上不可能漂移**。代价是预览多一次往返（局域网 5–15ms），换来零漂移。

**② 样式在构建时直接内联，无 CSS inliner 步骤**

渲染器自己构建 DOM，样式在构建时写入元素 `style`。不需要"生成后做 CSS 内联"这一步——inliner 是给外部样式表用的，我们没有。同时避开 Outlook 支持不佳的复杂选择器。

**③ 模板快照**

批次提交时把 blocks 与最终 HTML 一并存入 `mail_batch.template_snapshot(jsonb)` 与 `rendered_html(text)`。之后编辑模板不影响历史回看；"再次群发"以快照为起点，不复用模板最新版。解决 PRD 中"发送详情要回看邮件内容"与"模板会继续被修改"的矛盾。

**④ 收件人明细必须入库，且按月分区**

PRD 说本期不展示逐条明细，但明细必须写，否则：失败重试无法定位、重复发送无法去重、送达率无法核对、退订回调无法关联。**PG 原生按月 RANGE 分区**，主键 `(id, created_month)`；超过 6 个月的分区 `DETACH PARTITION` 后归档到冷表，归档操作不锁在线表——这正是选 PG 而非 MySQL 的实际收益。

**⑤ 人数预估走离线重算，不做实时 count**

7 个分类全量统计在千万级用户下是重查询。方案：`segment_stats` 由 Spring Batch 每小时重算，走**只读副本**；运营改阈值保存时触发一次异步重算，前端显示"计算中"，算完刷新。群发提交时按缓存值 + 实时增量二次校验，差异超 5% 提示。

**⑥ 全局限速落在 Redis 令牌桶，不在应用线程**

PRD 的 1000 / 3000 / 5000 / 10000 封/小时映射为 Redis 令牌桶（Lua 原子取令牌）。**无论 Worker 几副本都共享同一个桶，即全局精确限速**。应用侧只负责"取到令牌就发、取不到就等"，不自己 sleep 限流——两处限流会双重衰减。

---

## 4. 数据模型（PostgreSQL 16）

### 4.1 核心表

| 表 | 关键字段 | 说明 |
|---|---|---|
| `mail_template` | id, code(唯一), name, type, subject, sender, enabled, blocks(**jsonb**), version, created_by, created_at, updated_at | `code` 保存后不可改；`blocks` 建 GIN 索引 |
| `mail_template_version` | template_id, version, blocks(jsonb), created_by, created_at | 每次保存追加版本，支持回滚 |
| `mail_batch` | id, batch_no(唯一), template_id, template_snapshot(jsonb), rendered_html(text), subject, sender, segments(jsonb), picked_users(jsonb), exclude_rules(jsonb), schedule_type, scheduled_at, rate_per_hour, priority, status, total, ok, fail, created_by, created_at, started_at, finished_at | 一次群发 = 一个批次 |
| `mail_recipient` | id, created_month(date), batch_id, user_id, email, status, error_code, error_msg, attempts, provider_msg_id, sent_at | **主键 (id, created_month)**；按 `created_month` RANGE 月度分区 |
| `segment_def` | id, dim, name, op(gte/range/fixed), min, max, unit, is_preset, updated_at | 7 条预置，不可增删 |
| `segment_stats` | segment_id, count, computed_at | 预估人数缓存 |
| `mail_provider_event` | batch_id, user_id, event_type, provider_msg_id, reason, occurred_at | 退信/退订/投诉回调 |
| `mail_asset` | id, filename, mime, size, url, uploaded_by, created_at | 素材元数据 |
| `mail_audit_log` | id, target_type, target_id, action, operator, before(jsonb), after(jsonb), created_at | 模板与阈值变更留痕 |

### 4.2 索引策略

| 表 | 索引 | 用途 |
|---|---|---|
| `mail_template` | `GIN (blocks jsonb_path_ops)` | 按模块类型筛模板 |
| `mail_template` | `btree (code)`, `btree (type, enabled)` | 列表查询 |
| `mail_batch` | `btree (batch_no)`, `btree (status, created_at desc)` | 列表分页与状态筛 |
| `mail_recipient` | `btree (batch_id, status)`, `btree (user_id)` | 批次明细与用户维度重查 |
| `用户表`（现有） | `GIN (nick gin_trgm_ops)`, `GIN (email gin_trgm_ops)` | 单人模糊搜索 |

### 4.3 分区与归档

```sql
CREATE TABLE mail_recipient (
  id BIGSERIAL,
  created_month DATE NOT NULL,
  batch_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  email VARCHAR(255) NOT NULL,
  status VARCHAR(16) NOT NULL,
  error_code VARCHAR(64),
  error_msg TEXT,
  attempts SMALLINT DEFAULT 0,
  provider_msg_id VARCHAR(128),
  sent_at TIMESTAMPTZ,
  PRIMARY KEY (id, created_month)
) PARTITION BY RANGE (created_month);
```

- 每月由定时任务提前创建下月分区（`CREATE TABLE ... PARTITION OF ... FOR VALUES FROM ... TO ...`）。
- 超过 6 个月：`ALTER TABLE ... DETACH PARTITION CONCURRENTLY` → `pg_dump` 归档 → `DROP TABLE`。全程不锁在线表。
- **必须提前建分区**：分区不存在时插入会报错，这是上线前最容易漏的一项，写进运维检查清单。

### 4.4 状态机（mail_batch.status）

```
draft ──提交(立即)──▶ sending ──全部完成──▶ sent
                            └─部分失败──▶ partial
draft ──提交(定时)──▶ scheduled ──到点──▶ sending
sending ──重试耗尽/致命错误──▶ failed
sending ──人工暂停──▶ paused ──恢复──▶ sending
scheduled / paused ──取消──▶ cancelled
```

列表映射：`scheduled` → 定时待发送；`sending`/`paused` → 发送中；`sent`/`partial` → 已发送（失败数下挂）；`failed` → 发送失败。

### 4.5 批次号生成

`B<YYYYMMDD>-<当日序号>`，如 `B20261128-01`。用 PG 序列按日分组（`nextval` + 唯一约束兜底）或 Redis `INCR mailseq:20261128`（当日过期）。推荐 Redis，简单且无锁竞争。

---

## 5. 关键流程

### 5.1 渲染管线（Java 实现细节）

```
blocks(jsonb) ─ Jackson 多态反序列化 ─▶ List<MailBlock>
              ─▶ normalize（位置与开关规则）
              ─▶ 规则校验（产出 warnings）
              ─▶ Jsoup DOM 构建（每个 BlockRenderer 一个类）
              ─▶ 输出 HTML
```

关键实现点：

1. **多态反序列化**：`MailBlock` 为 sealed interface，七个子类 `BrandBlock / TextBlock / ArticleBlock / MediaBlock / PromoBlock / CommunityBlock / FooterBlock`；Jackson 用 `@JsonTypeInfo(property="type")` + `@JsonSubTypes` 分派。比 `Map<String,Object>` 取值安全得多。
2. **渲染器注册**：`Map<BlockType, BlockRenderer>` 由 Spring 注入；新增模块类型只加一个类，不动分发逻辑。
3. **normalize 规则**（对应 PRD 4.2.1 与第 7 节）：
   - brand 强制首位、footer 强制末位，中间模块按 `order` 排序；
   - `on=false` 不渲染但配置保留；
   - 空文案 / 空链接的按钮不渲染（PRD 7.4）；
   - 图片未上传用占位图 + warning；
   - 页脚缺版权 / 退订 / 隐私入口 → warning，不阻断。
4. **HTML 结构**：外层 `table` 定宽 600px，内部每行一模块；样式全部内联；不使用 `<style>` 标签（Gmail 会剥离部分选择器）；深色主题外层加 `bgcolor` 兜底防反色。
5. **转义**：所有用户文案经 Jsoup DOM 构建自动转义，禁止 `String.format` 拼 HTML。
6. **占位符**：输出保留 `${unsubscribeUrl}`、`${nickname}`，**逐用户发送时替换**，不在渲染阶段固化。一份 HTML 服务整批收件人。
7. **性能**：无状态纯函数，单次渲染目标 < 15ms；预览接口按 blocks 哈希缓存，连续编辑命中缓存。
8. **快照测试**：`src/test/resources/snapshots/` 存基线 HTML，单测字符串对比；样式改动导致的差异必须人工确认后更新基线，CI 拦截无意回归。

### 5.2 群发执行（Redis 队列 + 令牌桶）

```
提交任务
 → 生成 batch_no，落 mail_batch(status = sending / scheduled)
 → Spring Batch Job：解析 segments → 集合 A
                    合并 picked_users → A ∪ picked
                    应用 exclude_rules → C
                    分批 5000 INSERT mail_recipient(pending)
 → 立即发送：直接入 ready 队列
   定时发送：ZADD delay_queue {scheduled_at} batchId，ShedLock 拉取线程每秒扫到点批次
 → Worker 拉取：取令牌 → 取 N 条 pending → 调服务商 → 回写
 → 全部完成 → 置 sent / partial
```

**令牌桶设计**

| 项 | 说明 |
|---|---|
| 存储 | Redis Hash：`{tokens, lastRefillMs, rate}` |
| 补充 | Lua 原子执行：按 `(now - lastRefillMs)` 补令牌，上限为桶容量 |
| 桶容量 | `max(1, rate/60)`，约 1 秒量；容量小则平滑，太大允许突发 |
| 取值 | 每次请求 N 个，不足返回可用数，Worker 拿到几个发几个 |
| 改速率 | 改 Hash 的 `rate`，下次补充即生效，**无需重启** |
| 优先级 | 高优先级批次用独立桶 `bucket:high`，Worker 优先拉高优先级队列 |
| 全局性 | 所有副本共享同一桶，天然全局精确限速 |

**必须处理的六个边界**

1. **幂等**：发送前 `SETNX sendlock:{batchId}:{recipientId}`，防副本切换或重试导致重复投递。
2. **可重试 vs 不可重试**：超时/限流/5xx → 退避重试 3 次（1min/5min/15min）；地址非法/硬退信/退订 → 直接 failed。
3. **进度计数**：`HINCRBY progress:{batchId} ok 1`，每 10 秒或每 100 封刷一次库，避免每封一次 UPDATE。
4. **暂停与恢复**：改 `mail_batch.status`，Worker 拉取前检查，paused 不拉；不中断在途请求。
5. **定时取消**：`ZREM delay_queue batchId` + 状态置 cancelled，双写保证不漏。
6. **退订链接逐用户签名**：`HMAC(userId + batchId, secret)`，不能统一链接；退订回写用户侧标记，后续批次默认排除。

### 5.3 单人模糊搜索（pg_trgm）

```sql
SELECT id, nick, email, credits FROM users
WHERE nick ILIKE '%' || ? || '%' OR email ILIKE '%' || ? || '%'
ORDER BY similarity(nick, ?) DESC
LIMIT 20;
```

`nick` / `email` 建 `GIN (xxx gin_trgm_ops)`，`ILIKE '%kw%'` 走索引。**中文注意点**：trigram 对中文按三字符窗口切分，两字昵称（如"小明"）召回弱——两字词建议先走前缀匹配（`nick LIKE 'kw%'`）再退化到 trigram；单表超千万且效果不达预期时上独立搜索引擎（ES），首版不做，留接口抽象。

返回候选带昵称、邮箱、剩余积分、所属分类（分类按阈值实时判定，不走缓存）。

### 5.4 分类阈值保存

校验：区间类 `min ≤ max`、非负整数、同维度区间不重叠。用 Bean Validation 自定义注解 + 业务层跨记录校验（重叠须查同维度其他分类）。失败返回字段级错误码。通过后：写库 → 触发异步重算（Spring Batch）→ 返回"人数计算中" → 前端轮询或 WebSocket 通知。

---

## 6. 项目结构

```
mailops/
├── mailops-web/                      # 前端（Vue 3）
│   ├── src/
│   │   ├── views/
│   │   │   ├── campaign-list/        # P1
│   │   │   ├── template-editor/      # P2
│   │   │   │   ├── blocks/           # 7 类模块编辑组件
│   │   │   │   ├── PreviewPane.vue   # iframe + 后端预览 + 防抖
│   │   │   │   └── store.ts          # 编排状态 + 撤销/重做
│   │   │   ├── segment-manage/       # P3
│   │   │   ├── campaign-target/      # P4
│   │   │   └── campaign-detail/      # P5
│   │   ├── api/
│   │   ├── components/
│   │   └── styles/
│   └── e2e/                          # Playwright
├── mailops-server/                   # 后端（Maven 多模块）
│   ├── mailops-api/                  # Spring Boot 主应用
│   │   └── src/main/java/.../
│   │       ├── controller/
│   │       │   ├── TemplateController.java
│   │       │   ├── SegmentController.java
│   │       │   ├── CampaignController.java
│   │       │   ├── PreviewController.java
│   │       │   ├── AssetController.java
│   │       │   └── CallbackController.java
│   │       ├── service/
│   │       ├── repository/            # JPA Repository + JdbcTemplate DAO
│   │       ├── config/                # 安全、Redis、Jackson、Flyway
│   │       └── exception/
│   ├── mailops-render/               # 渲染模块（独立 jar，纯函数）
│   │   └── src/main/java/.../
│   │       ├── model/                # MailBlock 及 7 个子类
│   │       ├── renderer/             # 每类一个 BlockRenderer
│   │       ├── Normalizer.java
│   │       ├── MailRenderer.java
│   │       └── MailRenderWarnings.java
│   ├── mailops-worker/               # 群发 Worker（独立进程）
│   │   └── src/main/java/.../
│   │       ├── queue/                # 延迟队列、令牌桶、拉取线程
│   │       ├── sender/               # 单封投递 + 重试策略
│   │       ├── provider/             # DirectMail / SendGrid / SES 适配
│   │       ├── job/                  # Spring Batch 任务、分区维护
│   │       └── archive/              # 分区归档
│   └── mailops-common/               # DTO、枚举、错误码、工具
├── mailops-render/src/test/resources/snapshots/   # 渲染基线 HTML
├── mailops-api/src/main/resources/db/migration/   # Flyway 脚本
├── deploy/
│   ├── docker/                       # Dockerfile × 3
│   ├── compose/                      # 本地与测试（PG + Redis + MinIO）
│   ├── k8s/                          # 生产（可选）
│   └── scripts/                      # 建库、分区预建、预置分类初始化
├── docs/
└── .gitlab-ci.yml / .github/workflows/
```

设计要点：`mailops-render` 独立 Maven 模块，不依赖 Spring、不依赖数据库，**纯函数、可单测**。API 与 Worker 都依赖它，保证两边产出完全一致。这是全项目最关键的模块，单独版本、单独评审、单独快照测试。

---

## 7. 部署方案

### 7.1 环境

| 环境 | 形态 | 用途 |
|---|---|---|
| 本地 | docker compose（PG 16 + Redis 7 + MinIO + api + worker + web） | 一条命令起全链路 |
| 测试 | 单机 compose 或 1 副本 K8s | 执行用例；邮件服务商指向沙箱 |
| 生产 | K8s 或现有发布平台（API 2 副本、Worker 2–4 副本、PG 主备 + 只读副本、Redis 主从） | 正式投放 |

### 7.2 三个进程必须分开部署

| 进程 | 副本数 | 理由 |
|---|---|---|
| `mailops-api` | 2 | 承接后台请求，横向扩容简单 |
| `mailops-worker` | 2–4 | 吞吐靠它；扩副本即提吞吐，限速由 Redis 桶全局控制不受影响 |
| 定时拉取线程 | 每副本都跑 + ShedLock | ShedLock 保证同一时刻仅一个副本执行到点拉取 |

**不要**把 Worker 与 API 放同一进程：群发时 CPU 与连接池互相挤压，后台页面会明显变卡。

### 7.3 关键配置项（环境变量或配置中心，禁止进代码）

| 变量 | 说明 |
|---|---|
| `DB_URL` / `DB_USER` / `DB_PASSWORD` | 数据源（PG 主库；统计走只读副本 URL） |
| `DB_REPLICA_URL` | 只读副本，分类统计专用 |
| `REDIS_URL` | Redis 连接 |
| `MAIL_PROVIDER` / `MAIL_API_KEY` / `MAIL_API_SECRET` | 服务商与凭据 |
| `MAIL_FROM` / `MAIL_REPLY_TO` | 发件人，须与 SPF/DKIM 域名一致 |
| `ASSET_BUCKET` / `ASSET_CDN_BASE` | 素材存储与公网基址 |
| `UNSUBSCRIBE_SECRET` | 退订 token 签名密钥 |
| `SEND_RATE_DEFAULT` | 默认速率上限 |
| `HIKARI_MAX_POOL` | 连接池上限，按库容量配 |

### 7.4 发布与回滚

- 三件镜像（web / api / worker）共用版本号；流水线：编译 → 单测 → 渲染快照对比 → 构建 → 推送 → 部署测试 → 冒烟。
- Flyway 管理迁移，只做增量，每份迁移配回滚脚本。
- 回滚：镜像回上一 tag + Flyway 回滚；**队列中的定时任务与进行中批次状态在 PG + Redis，回滚不丢**，新副本继续消费。
- **分区预建纳入发布检查单**：每次发布后确认未来 2 个月分区已存在。
- 发布避开运营群发高峰（建议 22:00 后或与运营约定白名单时段）。

### 7.5 监控指标（必须告警）

| 指标 | 阈值示例 | 含义 |
|---|---|---|
| 队列积压（pending 明细数） | > 10000 持续 10 分钟 | 发送跟不上或服务商限流 |
| 单批失败率 | > 5% | 服务商异常或域名信誉问题 |
| 定时任务延迟 | 计划时间 + 5 分钟未启动 | 拉取线程或 ShedLock 异常 |
| 令牌桶余量 | 长期为 0 | 速率配得过低，任务永远追不上 |
| 分区是否缺失 | 未来 2 个月分区不存在 | 插入会直接报错，属致命 |
| 只读副本延迟 | > 5 秒 | 分类人数统计会失真 |
| API 5xx 率 | > 1% | 服务异常 |
| 渲染耗时 | P95 > 50ms | 渲染器性能退化 |

### 7.6 安全与合规

- 模板与阈值变更全部写 `mail_audit_log`（操作人、时间、前后差异）。
- 群发二次确认弹窗必须回显真实人数、分类与排除规则（PRD 4.4.5）。
- 退订链接带 HMAC 签名防伪造；退订后写用户侧标记，后续默认排除。
- 素材上传校验 MIME 与文件头（不只信后缀），限 2MB，**禁止 SVG**（可内嵌脚本）。
- 邮件内容不得含内网地址或外网不可达链接。
- 日志中用户邮箱脱敏（`a***@example.com`）。
- ⚠️ **原型数据是示例数据**：原型中"分享""转发"等交互不涉及真实用户数据，但上线前须确认原型中出现的邮箱、昵称均为虚构，不能把原型样例数据当真实用户导入。

---

## 8. 人员安排

集群现有 11 位成员，按模块与阶段分配。

### 8.1 职责矩阵

| 成员 | 本期承担 | 主要产出 |
|---|---|---|
| 主Agent（我） | 范围确认、口径裁定、对外交付、验收 | 方案定稿、验收结论 |
| 项目经理 | 里程碑与节点把关、阻塞推动 | 排期表、节点评审记录、风险清单 |
| 产品经理 | 补齐 PRD 待确认项、验收标准 | 需求补充说明、验收标准清单 |
| 架构师 | 接口契约、表结构与分区方案、渲染管线与队列设计 | 架构文档、接口契约、DDL |
| 界面设计师 | 5 页面标注、深色邮件预览视觉、空/错/加载态 | 设计标注、走查清单 |
| 前端工程师 | P1–P5 页面、编辑器编排、预览防抖 | 前端代码、自测说明 |
| 后端工程师 | 模板/分类/批次接口、**Java 渲染器**、队列与限速、分区维护 | 后端代码、渲染基线、接口示例 |
| 测试工程师 | 用例、执行、发布签字 | 用例集、缺陷单、发布结论 |
| 代码评审员 | 代码与安全评审；**渲染模块与 SQL 单独评审** | 评审意见、阻断项清单 |
| 运维工程师 | 环境、compose/K8s、CI、监控、分区归档 | 部署脚本、环境说明、监控面板 |
| 技术文档工程师 | 接口文档、部署手册、运营使用手册 | 全套交付文档 |

### 8.2 并行批次（建议）

| 批次 | 时间 | 参与 | 目标 |
|---|---|---|---|
| 批次 0 | 3 天 | 产品经理、架构师、项目经理、界面设计师、运维 | 口径冻结、DDL 定稿（含分区键）、设计标注、用户中心字段核对、PG 版本确认 |
| 批次 1 | 11 天 | 后端（渲染器 + 模板接口）、前端（编辑器 + 列表）、架构师 | `mailops-render` 跑通，P1/P2 可用 |
| 批次 2 | 8 天 | 后端（群发 + 队列 + 分类）、前端（P3/P4/P5）、运维 | 群发链路端到端可跑 |
| 批次 3 | 7 天 | 测试、评审员、前后端 | 缺陷收敛，20 万条压测通过 |
| 批次 4 | 2 天 | 运维、文档、主Agent | 发布与交付 |

合计约 31 个工作日。相对 Node 版：渲染器自研 +2 天、分区与归档 +1 天，但复用现有登录态、权限、审计、CI 与发布流程省 3 天，净持平略慢半天。

### 8.3 关键节点的签字人

| 节点 | 准出条件 | 签字人 |
|---|---|---|
| 口径冻结 | 第 10 节 6 项全部有结论 | 我 |
| 契约冻结 | 接口文档 + DDL（含分区键）评审通过 | 架构师 |
| 设计确认 | 5 页面标注 + 空/错/加载态齐备 | 产品经理 |
| 渲染基线 | 七类模块快照测试全部通过 | 代码评审员 |
| 代码合并 | 无阻断项 | 代码评审员 |
| 可测试 | 自测说明 + 启动方式齐备 | 前端/后端 |
| 可发布 | 用例通过 + 压测达标 + 无未关闭阻断缺陷 | 测试工程师 |
| 可上线 | 回滚方案 + 监控就绪 + 分区已预建 | 运维工程师 |
| 可交付 | 文档与实现一致 + 验收标准逐条通过 | 我 |

---

## 9. 风险清单

| 风险 | 影响 | 应对 |
|---|---|---|
| 邮件进垃圾箱 | 核心目标失败 | SPF/DKIM/DMARC 全配；新域名预热（首周每日量递增）；控制批次速率；文案避敏感词 |
| 超大群发压测不足 | 发送中断、计数错乱 | 上线前 20 万条压测；验证 Worker 水平扩容；计数用 Redis 原子操作 |
| 邮件客户端渲染差异 | 视觉与预览不一致 | 渲染快照测试 + 真机抽样（Gmail/Outlook/QQ/163/Apple Mail） |
| 分区未预建导致插入失败 | 群发直接中断 | 定时任务提前 2 个月建分区；发布检查单核对；监控告警 |
| 明细表膨胀拖慢备份 | 备份变慢、恢复变长 | 6 个月分区 DETACH 归档；归档任务纳入运维 |
| 中文昵称 trigram 召回差 | 单人搜索找不到目标 | 两字词先走前缀匹配；必要时上 ES |
| 虚拟线程 pin 导致阻塞 | API 吞吐下降 | 渲染器无状态化，禁长时间 synchronized；连接池独立评估 |
| 分类统计拖慢主库 | 后台卡顿 | 统计走只读副本 + 物化缓存；避免实时 count |
| 用户中心字段缺失 | 分类逻辑无法实现 | 批次 0 先做字段核对，缺字段立即升级 |
| 定时任务与发布冲突 | 任务丢失或重复发 | 状态双写 PG + Redis；幂等键防重；发布避开定时密集时段 |

---

## 10. 待确认口径（开发前必须定）

| # | 事项 | 建议口径 |
|---|---|---|
| 1 | 阈值区间校验 | 同维度区间互不重叠且连续覆盖（0 起、无上限）；下限 ≤ 上限；非负整数。保存即校验，冲突时提示冲突分类名 |
| 2 | 分类与单人交集 | 以用户为单位去重，只发一封；汇总人数为去重后的真实并集人数 |
| 3 | 排除规则与单人添加的冲突 | 单人添加优先于"近 7 天已收"排除，但不优先于退订与内部测试账号（退订/内部账号一律不投） |
| 4 | 权限模型 | 本期两角色：运营（编辑模板、提交群发）、管理员（外加阈值维护）。阈值修改本期不审批，仅留审计日志 |
| 5 | 送达率口径 | 送达率 = 服务商回执成功数 / 提交总数；退信与投诉单独统计，不计入成功 |
| 6 | 素材限制 | 单文件 ≤ 2MB，PNG/JPG/GIF/WebP，禁 SVG；图片统一走 CDN 外链 |

---

## 11. 下一步

1. 客户确认第 10 节 6 项口径 → 我签字冻结范围。
2. 架构师产出接口契约与 DDL 初稿（含分区键设计），批次 0。
3. 界面设计师补齐 5 页面的空/错/加载态标注。
4. 项目经理出排期表与节点计划。
5. 进入批次 1 开发。
