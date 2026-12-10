# 酒店预订系统设计（Hotel Booking System）

> 面向 system design 面试的完整论述。结构：问题与范围 → 估算 → 总体架构 → API → 数据库 → 核心流程 → 技术深挖 → 扩展与故障 → 面试表达。
> 图全部使用 Mermaid，可在白板上 1:1 复刻，也可以按自己的理解简化。

---

## 1. 问题与范围

### 1.1 要解决的问题
用户搜索酒店，选择房型和入住日期，下单、支付、得到确认。系统的**核心难点不是吞吐，而是正确性**：同一间房同一晚不能卖给两个人（防超卖），并且**预订、支付、确认三者最终一致**。

### 1.2 范围

| 范围内 | 范围外（面试时明确说出） |
|---|---|
| 搜索可订房型（允许短暂过期） | 前端页面设计 |
| 预订、预占库存（Hold）与超时释放 | 多币种、税费细则 |
| 支付衔接（只讲与订单的一致性） | 支付系统内部实现（见 `ecommerce-payment-service-design.md`） |
| 取消与退款 | 评价、推荐、会员积分 |
| 外部供应商库存（作为扩展追问） | 酒店后台管理系统 |

### 1.3 非功能需求
- **强一致**：库存不允许超卖；订单与支付状态最终一致。
- **可用性**：搜索可降级、可读旧数据；预订写路径优先保证正确，其次可用。
- **可恢复**：任何一步超时或崩溃都能被修复（幂等 + 对账）。

> 面试开场句：「我先确认范围：重点是库存与订单，目标是不超卖、预订支付确认一致，搜索允许短暂过期。取消退款在范围内，多币种和前端不做。」

---

## 2. 容量估算

| 指标 | 计算 | 结果 |
|---|---|---|
| 订单量 | 约 100 万单/天 | 平均 11 QPS，峰值约 110 QPS（10 倍大促） |
| 搜索量 | 约为预订的 100 倍 | 平均约 1100 QPS，峰值约 11000 QPS |
| 一年订单存储 | 100 万 × 365 × 1KB | 约 365 GB |

**结论（要说出来）：**
1. 写入吞吐很小，**难点是正确性，不是规模**。单个关系型数据库主库足以承载订单和库存，第一版不分库分表。
2. 读多写少，压力在搜索，靠**缓存 + 搜索索引**解决。
3. 真正的压力来自**热点**：大促时少数热门酒店的同一行库存被集中争抢。

---

## 3. 总体架构

```mermaid
flowchart LR
    U[用户 App/Web] --> GW[API Gateway<br/>鉴权 限流]
    GW --> SS[Search Service]
    GW --> BS[Booking Service]
    SS --> ES[(Elasticsearch<br/>酒店与价格索引)]
    SS --> RC[(Redis 缓存<br/>可订性快照)]
    BS --> DB[(MySQL 主库<br/>inventory bookings payments refunds outbox)]
    BS --> PAY[Payment Service]
    PAY --> PSP[第三方 PSP]
    DB -- binlog --> CDC[CDC 如 Debezium<br/>读取 outbox 表]
    CDC --> MQ[[Kafka]]
    MQ --> NS[Notification Service]
    MQ --> RW[Refund Worker]
    MQ --> SUP[Supplier Adapter]
    SUP --> EXT[外部供应商]
    EXPW[Expire Worker<br/>过期释放] --> DB
    REC[Reconciliation Job<br/>对账] --> DB
```

**组件职责：**
- **Search Service**：只读，走 ES + Redis，容忍短暂过期。
- **Booking Service**：无状态，所有库存和订单变更在**数据库事务**里完成，是正确性的唯一来源。
- **Expire Worker**：扫描过期的 `HELD` 订单并释放库存。
- **Outbox + CDC + Kafka**：Booking Service **只写 DB**（状态变更和 outbox 同事务），不直接写 Kafka；CDC 读取 outbox 再发到 Kafka，避免"DB 与 Kafka 双写"不一致。无 CDC 时可用轮询 outbox 的发送进程替代。
- **Payment Service**：负责与 PSP 交互（扣款、退款、查单），以 `payment_id` / `refund_id` 作幂等键；订单服务只关心结果。
- **Refund Worker**：消费 `BookingCancelled`、`RefundRequested` 事件，按 `refunds` 表调用 Payment Service 退款；超时标记 UNKNOWN 并用 `refund_id` 查单，失败重试，重试用尽转人工；成功后更新 `refunds` 状态。退款与取消解耦，所以取消接口不会被 PSP 慢拖住。
- **Notification Service**：消费 `BookingConfirmed`、`BookingExpired`、`BookingCancelled` 等事件，发邮件、短信、推送；按 `event_id` 去重，失败重试并进入 DLQ；通知失败**不影响**订单状态。
- **Supplier Adapter**：消费 `SupplierConfirmRequested`，调用外部供应商 book；超时用同一 `client_ref` 查单，明确失败才触发补偿（`RefundRequested`）。屏蔽各供应商接口差异。
- **Reconciliation Job**：以订单为准校对库存，兜底发现偏差；同时对账订单与支付、供应商的状态。

---

## 4. API 设计

通用约定：
- 所有写接口要求 `Idempotency-Key` 请求头（客户端生成的 UUID）。
- 金额使用整数最小单位（分）+ 币种，**不用浮点**。
- 价格由服务端计算，**不信任客户端传来的价格**。
- 错误格式统一：`{ "code": "...", "message": "...", "request_id": "..." }`。

### 4.1 接口一览

| 接口 | 作用 | 幂等 |
|---|---|---|
| `GET /v1/hotels/{hotel_id}/availability` | 查询可订房型和价格 | 天然幂等（只读） |
| `POST /v1/bookings` | 创建预订并预占库存 | 是（`Idempotency-Key`） |
| `POST /v1/bookings/{id}/pay` | 发起支付 | 是 |
| `GET /v1/bookings/{id}` | 查询订单状态 | 只读 |
| `POST /v1/bookings/{id}/cancel` | 取消并退款 | 是 |

### 4.2 `POST /v1/bookings`

请求：
```json
{
  "hotel_id": 1001,
  "room_type_id": 20,
  "check_in": "2026-12-20",
  "check_out": "2026-12-23",
  "rooms": 1,
  "guest": { "name": "Alice", "email": "a@example.com" }
}
```

响应 `201 Created`：
```json
{
  "booking_id": "bk_8f3a",
  "status": "HELD",
  "total_amount": 120000,
  "currency": "USD",
  "hold_expires_at": "2026-12-10T11:15:00Z"
}
```

| 状态码 | 含义 |
|---|---|
| 201 | 创建成功，库存已预占 |
| 200 | 相同 `Idempotency-Key` 重复提交，返回原结果 |
| 409 | 库存不足，或相同 key 但请求内容不同 |
| 422 | 参数非法（日期、间数） |
| 429 | 被限流 |

### 4.3 `POST /v1/bookings/{id}/pay`
- 请求：`{ "payment_token": "tok_xxx" }`（卡信息不经过订单服务）。
- 行为：条件更新 `HELD → PAYMENT_PENDING`（要求未过期），再调用 Payment Service，`payment_id` 以 `booking_id` 派生，保证幂等。
- 响应：`202 Accepted`，最终状态通过轮询 `GET` 或 webhook 获得。

### 4.4 `POST /v1/bookings/{id}/cancel`
- 只有 `CONFIRMED`（以及按规则允许的状态）可取消。
- 同一事务内：改状态、回补库存、创建退款记录、写 outbox。退款**异步**执行。
- 重复点击返回已有结果，**不会退两次**。

### 4.5 订单状态机

```mermaid
stateDiagram-v2
    [*] --> HELD: 创建预订 扣库存
    HELD --> EXPIRED: 超时未支付 回补库存
    HELD --> PAYMENT_PENDING: 发起支付
    PAYMENT_PENDING --> CONFIRMED: 支付成功
    PAYMENT_PENDING --> EXPIRED: 支付失败 回补库存
    PAYMENT_PENDING --> SUPPLIER_PENDING: 支付成功 需供应商确认
    SUPPLIER_PENDING --> CONFIRMED: 供应商确认成功
    SUPPLIER_PENDING --> CANCELLED: 供应商明确失败 补偿退款
    CONFIRMED --> CANCELLED: 用户取消 回补库存
    EXPIRED --> [*]
    CANCELLED --> [*]
    CONFIRMED --> [*]
```

规则：**每次状态变化都是条件更新（`WHERE status = 旧状态`），影响行数为 1 才算成功**，这是幂等和防并发的基础。

---

## 5. 数据库设计

### 5.1 ER 关系

```mermaid
erDiagram
    HOTEL ||--o{ ROOM_TYPE : has
    ROOM_TYPE ||--o{ INVENTORY : "每晚一行"
    BOOKING ||--o{ BOOKING_NIGHT : "每晚一行"
    BOOKING ||--o| REFUND : may_have
    BOOKING ||--o{ PAYMENT_ATTEMPT : has
    BOOKING ||--o{ OUTBOX : emits
```

### 5.2 `inventory`（库存，**防超卖的核心**）

| 字段 | 含义 |
|---|---|
| `hotel_id` | 酒店 |
| `room_type_id` | 房型 |
| `stay_date` | 住宿日期（每晚一行） |
| `total` | 该房型当晚总房间数 |
| `available` | 当晚剩余可订数 |
| `version` | 乐观锁版本号（可选，见 §7.1） |

约束与索引：
- `PRIMARY KEY (hotel_id, room_type_id, stay_date)`（即唯一索引）
- `CHECK (available >= 0 AND available <= total)`，数据库层面兜底

### 5.3 `bookings`（订单）

| 字段 | 含义 |
|---|---|
| `booking_id` | 主键 |
| `client_key` | 客户端幂等键，`UNIQUE` |
| `user_id` | 下单用户 |
| `hotel_id` `room_type_id` | 酒店、房型 |
| `check_in` `check_out` `rooms` | 入住、退房（不含当晚）、间数 |
| `status` | 状态机中的状态 |
| `total_amount` `currency` | 服务端计算的金额 |
| `hold_expires_at` | 预占过期时间 |
| `supplier_ref` | 供应商确认号（外部库存时使用） |
| `created_at` `updated_at` | 时间 |

索引：`UNIQUE(client_key)`、`(status, hold_expires_at)`（过期扫描）、`(user_id, created_at)`（用户查订单）。

### 5.4 其他表

| 表 | 关键字段 | 说明 |
|---|---|---|
| `payment_attempts` | `booking_id`, `payment_id`(UNIQUE), `status` | 一次支付尝试，`payment_id` 作为对 Payment Service 的幂等键 |
| `refunds` | `booking_id`(UNIQUE), `refund_id`, `amount`, `status`, `next_check_at` | 每个订单最多一条，保证不退两次 |
| `outbox` | `id`, `aggregate_id`, `event_type`, `payload`, `created_at` | 与状态变更同事务写入，CDC 或轮询发送到 Kafka |
| `inventory_audit` | `before`, `after`, `reason`, `operator` | 对账修正留痕 |

### 5.5 关键 SQL

**预占（一个事务，多晚一起扣）：**
```sql
BEGIN;

UPDATE inventory
SET available = available - :rooms
WHERE hotel_id = :h AND room_type_id = :r
  AND stay_date >= :check_in AND stay_date < :check_out
  AND available >= :rooms;
-- 影响行数必须等于入住晚数，否则 ROLLBACK 并返回 409

INSERT INTO bookings (...status='HELD', hold_expires_at=NOW()+INTERVAL 15 MINUTE...);
INSERT INTO outbox (...);

COMMIT;
```

**过期释放（幂等）：**
```sql
-- 先抢状态，影响 1 行才回补库存
UPDATE bookings SET status='EXPIRED'
WHERE booking_id=:id AND status='HELD' AND hold_expires_at < NOW();
-- 若影响 1 行，同事务内：
UPDATE inventory SET available = available + :rooms WHERE ... (同样的日期范围);
```

要点：
- 按**日期升序**加锁，避免多晚事务之间死锁。
- 退房日不占库存（`stay_date < check_out`）。
- 先改订单状态、成功才改库存，保证释放只发生一次。

---

## 6. 核心流程

### 6.1 预订与支付（正常路径）

```mermaid
sequenceDiagram
    participant U as 用户
    participant B as Booking Service
    participant D as MySQL
    participant P as Payment Service
    participant M as Kafka
    U->>B: POST /bookings (Idempotency-Key)
    B->>D: 事务 扣库存 + 建订单 HELD + outbox
    D-->>B: 成功
    B-->>U: 201 HELD hold_expires_at
    U->>B: POST /bookings/id/pay
    B->>D: HELD 条件更新为 PAYMENT_PENDING
    B->>P: 创建支付 幂等键 payment_id
    P-->>B: 支付成功 回调或轮询
    B->>D: 事务 PAYMENT_PENDING 更新为 CONFIRMED + outbox
    D-->>M: 事件 BookingConfirmed
    M-->>U: 通知 邮件或推送
```

### 6.2 预占超时释放

```mermaid
flowchart TD
    A[Expire Worker 定时运行] --> B[查 status=HELD 且已过期<br/>SKIP LOCKED 分批]
    B --> C{条件更新<br/>HELD 到 EXPIRED<br/>影响 1 行?}
    C -- 否 --> D[已被支付或其他任务处理 跳过]
    C -- 是 --> E[同事务回补库存]
    E --> F[写 outbox 通知]
```

关键点：
- `PAYMENT_PENDING` 不会被过期任务处理，避免用户付款途中房被释放。
- 极端情况：库存已释放，但支付成功回调晚到 → **自动退款补偿**，订单标记失败，并通知用户。

### 6.3 取消与退款

```mermaid
flowchart TD
    A[POST cancel] --> B[事务开始]
    B --> C{条件更新<br/>CONFIRMED 到 CANCELLED<br/>影响 1 行?}
    C -- 否 --> D[重复请求 返回已有结果]
    C -- 是 --> E[回补库存]
    E --> F[插入 refunds<br/>booking_id UNIQUE]
    F --> G[写 outbox]
    G --> H[事务提交]
    H --> I[Refund Worker 异步调用 PSP<br/>refund_id 作幂等键]
    I --> J{结果}
    J -- 成功 --> K[refund SUCCEEDED]
    J -- 超时 --> L[标记 UNKNOWN 用 refund_id 查单]
    J -- 明确失败或重试用尽 --> M[转人工 不撤销取消 不恢复库存]
```

原则：**退款是我们对用户的义务**，失败不能回滚取消；进度记录在 `refunds` 表，不在订单状态里再加 `CANCEL_PENDING`。

### 6.4 外部供应商确认（Saga）

```mermaid
sequenceDiagram
    participant B as Booking Service
    participant S as Supplier Adapter
    participant X as 外部供应商
    participant P as Payment Service
    B->>B: 支付成功 状态 SUPPLIER_PENDING
    B->>S: 事件 请求确认 引用 booking_id
    S->>X: book(client_ref = booking_id)
    alt 成功
        X-->>S: 确认号
        S->>B: 更新 CONFIRMED supplier_ref
    else 超时 结果未知
        S->>X: 用同一 client_ref 查询
        X-->>S: 成功 失败 或 查无
        Note over S: 查无则退避后用同一引用重试<br/>超过上限转人工 不自动退款
    else 明确失败
        S->>B: 补偿
        B->>P: 退款 幂等
        B->>B: 订单 CANCELLED 释放预占
    end
```

要点：
- **供应商才是库存权威**，我们不追求与它强一致；搜索用缓存快照，**最终依据是下单时的实时确认**。
- 超时 = UNKNOWN，不是失败。不盲目重发，用同一个引用查询或幂等重试。
- 只有**明确失败**才退款；不确定时转人工和对账，防止出现"票已出却退了钱"。
- 若支付支持 auth/capture：**先授权 → 供应商确认成功 → 再 capture**；失败则 void，用户几乎无感，无退款风险。代价是授权有有效期。

---

## 7. 技术深挖

### 7.1 防超卖三板斧（外加 Redis 预扣）

| 方案 | 做法 | 优点 | 缺点 / 适用 |
|---|---|---|---|
| **① 原子条件更新（首选）** | `UPDATE ... SET available=available-n WHERE available>=n`，看影响行数 | 简单、正确、无需显式锁、一条 SQL | 热点行串行；本系统默认方案 |
| **② 乐观锁（version）** | 读出 `version`，`UPDATE ... WHERE version=旧值`，失败重试 | 读多冲突少时无锁等待 | 冲突多时大量重试、浪费；对库存这种扣减计数，条件更新更直接 |
| **③ 悲观锁（SELECT FOR UPDATE）** | 事务内先锁行，再检查再更新 | 逻辑直观，可做复杂校验 | 持锁时间长，吞吐低，易死锁；检查逻辑复杂时才用 |
| **④ Redis 预扣 + MQ 异步落库** | Redis Lua 原子扣减，成功后异步落库 | 极高吞吐，适合秒杀 | 一致性复杂：Redis 与 DB 不一致、Redis 挂了、落库失败要回补；**DB 仍是权威** |

**乐观锁 vs 悲观锁（一句话）：** 乐观锁假设冲突少，提交时才检查，冲突就重试；悲观锁假设冲突多，先加锁再操作，别人等待。

**为什么酒店库存首选条件更新：** 扣减本身就是"检查+修改"，一条 SQL 即原子，不需要先读后写，也就没有读写间隙。

**Redis 分布式锁不是正确性的唯一保证：** 锁会过期、客户端会暂停（GC），可能出现两个持锁者；最终正确性必须落在 DB 的条件更新或唯一约束上。分布式锁只能当"减少冲突的优化"。

**Redis 预扣的完整流程（秒杀场景）：**
1. Lua 脚本原子判断并 `DECRBY`；不足直接拒绝。
2. 成功者写订单（DB 条件更新兜底）；失败则 `INCRBY` 回补 Redis。
3. 定期以 DB 为准校正 Redis；Redis 故障降级回 DB 直扣并限流。

### 7.2 大促热点（单行争抢）
- **问题**：几千请求更新同一行 → 行锁排队 → 连接池被占满 → 超时重试放大，拖慢其他酒店。不会超卖，坏的是吞吐和延迟。
- **对策（由简到繁）：**
  1. 单条条件更新 + 短事务，事务内不做外部 IO。
  2. **入口限流 / 排队**：库存 10 间却有几千人抢，绝大多数注定失败，提前拒绝最划算。
  3. **分段库存**：一个房型拆成 N 行分散热点；代价是求和查询、碎片化（某段剩 1 间但要订 2 间）。
  4. **Redis 预扣 + DB 兜底**：见 §7.1。
- **选择**：先 1 + 2；真正的秒杀再加 4；3 很少用。

### 7.3 缓存三大问题（搜索路径）
搜索缓存的是"某酒店某日期范围的可订性快照"，允许短暂过期。

| 问题 | 现象 | 解法 |
|---|---|---|
| **缓存击穿** | 一个热点 key 过期的瞬间，大量请求同时打到 DB | ① **互斥锁/单飞（single flight）**：只让一个请求回源，其余等待或读旧值；② **逻辑过期**：value 带过期时间，过期后返回旧值，后台异步刷新；③ 热点 key 预热、不设过期 |
| **缓存穿透** | 请求的数据根本不存在（如乱填酒店 ID），缓存永远不命中，全部打 DB | ① **布隆过滤器**挡掉一定不存在的 key；② **空值缓存**（短 TTL）；③ 参数校验 |
| **缓存雪崩** | 大量 key 同时过期，或缓存整体宕机 | ① **过期时间加随机抖动**；② 多级缓存（本地 + Redis）；③ 限流降级、Redis 高可用集群；④ 返回兜底数据 |

**一致性策略：** 价格/可订性变化时**主动失效或更新**缓存（订阅库存变更事件）+ **短 TTL 兜底**；**下单时一定回源 DB 校验**，所以缓存过期只影响展示，不影响正确性。

### 7.4 幂等设计
- 客户端 `Idempotency-Key` + `bookings.client_key UNIQUE`：重复请求返回同一结果；同 key 不同参数返回 409。
- 状态变更用条件更新；库存只有"状态更新成功"才修改。
- 对外部调用（PSP、供应商）使用稳定派生的幂等键：`payment_id`、`refund_id`、`booking_id`。
- Redis 去重只是优化，**DB 唯一约束才是权威**。

### 7.5 分布式事务与最终一致性
预订涉及 DB、支付、供应商，无法用单个数据库事务覆盖，采用 **Saga + Outbox + 对账**：
1. **本地事务**内同时更新状态并写 outbox（**本地消息表**）。
2. CDC 或轮询把 outbox 发到 Kafka，消费者**至少一次**投递，所以消费端必须幂等。
3. 失败走**补偿**（退款、取消、释放库存），每个补偿本身幂等且可重试。
4. **定时对账**兜底：对比订单、支付、供应商、库存，发现不一致后修复。

### 7.6 高可用防护
- **限流**：令牌桶，按用户/IP/酒店维度，保护热点。
- **超时 + 退避重试 + 熔断**：保护对支付和供应商的调用（Resilience4j；Hystrix 已停止维护）。
- **降级**：搜索返回缓存旧数据；供应商不可用时隐藏其房源。
- **舱壁隔离**：搜索与预订使用独立线程池和连接池，搜索压力不拖垮写路径。

### 7.7 分库分表（第一版不需要）
- 触发条件：单库容量、写 QPS 或维护成本到达瓶颈，先**垂直拆分、读写分离、历史数据归档**。
- 分片键取舍：

| 表 | 分片键 | 原因 |
|---|---|---|
| `inventory` | `hotel_id` | 预订扣库存只触达一个酒店，单分片事务 |
| `bookings` | `booking_id`（或 `user_id`） | 按订单号查直达；按用户查需用二级索引或冗余表 |

- **跨分片查询**（如运营按时间、状态查）：用 CDC 同步到 Elasticsearch/数仓，不在业务库跨分片 JOIN。
- 一个预订只涉及一个酒店，所以库存扣减仍是单分片本地事务，这是选 `hotel_id` 的关键理由。

### 7.8 搜索（读路径简述）
- 酒店基础信息、地理位置、价格走 Elasticsearch（倒排 + geo）；
- 可订性来自 Redis 快照（由库存变更事件异步刷新）；
- 允许短暂过期；用户点击预订时由预订服务以 DB 为准校验。

---

## 8. 故障与对账

### 8.1 常见故障与处理

| 故障 | 处理 |
|---|---|
| 扣库存成功，进程崩溃，订单没建 | 扣库存与建订单同一事务，不会出现 |
| 支付成功，回调丢失 | recovery worker 按 `next_check_at` 主动向 Payment Service 查单 |
| 支付成功但订单已过期释放 | 自动退款补偿，通知用户 |
| 供应商确认超时 | UNKNOWN → 查单/同引用重试 → 超限转人工 |
| 重复回调、重复消息 | 条件更新 + 唯一约束保证幂等 |
| Redis 宕机 | 搜索降级读 DB 并限流；预扣降级为 DB 直扣 |

### 8.2 库存与订单对不上（对账）
库存是**计数**，订单是**事实**。不变量：

`total − available = 所有占用状态订单（HELD / PAYMENT_PENDING / SUPPLIER_PENDING / CONFIRMED）的间数之和`

- **常见原因**：释放没幂等（多回补）、某条路径漏回补（少回补）、Redis 预扣落库失败未回补、人工改库、供应商补偿未完成。
- **发现**：定时对账按「酒店+房型+日期」校验；`available<0 或 >total` 告警（加 CHECK 约束）；长时间卡在中间状态的订单告警。
- **修复**：先止血修 bug → 以订单为准重算 → 用带审计的修正操作（写 `inventory_audit`）→ **少扣（available 偏大，有超卖风险）优先处理**，必要时临时关闭该日期售卖；多扣只是少卖，影响小。

```mermaid
flowchart LR
    J[对账任务] --> Q[按订单汇总应占用数]
    Q --> C{与 total 减 available 一致?}
    C -- 是 --> OK[通过]
    C -- 否 --> A[告警 + 记录差异]
    A --> F{方向}
    F -- 少扣 有超卖风险 --> H[优先处理 必要时关闭售卖]
    F -- 多扣 少卖 --> L[修正并审计]
```

---

## 9. 面试表达

### 9.1 45 分钟时间分配

| 阶段 | 时间 | 内容 |
|---|---|---|
| 需求与范围 | 5 分钟 | 澄清，列范围内/外 |
| 估算与结论 | 3 分钟 | 写入小、难点是正确性 |
| 架构图 + API | 8 分钟 | §3、§4 |
| 数据库与库存扣减 | 10 分钟 | §5，重点讲条件更新、多晚事务 |
| 流程：预占、支付、取消、供应商 | 10 分钟 | §6，状态机 |
| 深挖：热点、缓存、分库分表、对账 | 9 分钟 | §7、§8 |

### 9.2 回答的固定形状
**Decision → Reason → Trade-off。** 例如：
> 「库存用一条条件更新原子扣减，因为扣减本身就是检查加修改，不会有读写间隙。代价是热点行会串行，所以大促我用限流和 Redis 预扣保护数据库，DB 始终是权威。」

### 9.3 高频追问速答

| 追问 | 一句话回答 |
|---|---|
| 怎么防超卖？ | DB 条件更新，多晚同事务，影响行数不等于晚数就回滚；Redis 只做加速，不做权威 |
| 乐观锁和悲观锁区别？ | 乐观锁提交时检查冲突并重试，悲观锁先加锁别人等待；库存扣减用条件更新更简单 |
| 用户占着房不付款怎么办？ | 预占带过期时间，Expire Worker 条件更新后回补库存，幂等 |
| 付了钱但订单失败？ | Saga 补偿：退款、订单取消、释放库存，全部幂等，并有对账兜底 |
| 缓存击穿怎么办？ | 互斥回源或逻辑过期；下单永远以 DB 校验，缓存只影响展示 |
| 为什么不用 Redis 分布式锁？ | 锁会过期、有时钟/GC 问题，正确性必须落在 DB 约束上 |
| 如何扩展？ | 先读写分离、归档；再按 `hotel_id` 分库存，`booking_id` 分订单，跨分片查询走 ES |
| 供应商库存要强一致吗？ | 不需要也做不到；供应商是权威，我们缓存展示，下单实时确认，对账兜底 |

### 9.4 结尾检查清单（自查）
- [ ] 说了范围内/外和估算结论
- [ ] 每个写接口都有幂等设计
- [ ] 状态变更用条件更新；状态与 outbox 同事务
- [ ] 超时当作 UNKNOWN，先查后决定
- [ ] 讲了热点、对账、故障恢复
- [ ] 问了"这是否符合您的预期？"
