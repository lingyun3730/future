# 酒店预订系统设计（Hotel Booking System）

> 面向 system design 面试的完整论述。结构：问题与范围 → 估算 → 总体架构 → API → 数据库 → 核心流程 → 技术深挖 → 故障与对账 → 面试表达。
> 图全部使用 Mermaid，可在白板上 1:1 复刻，也可以按自己的理解简化。
> 设计原则（全文自洽的基础）：**每一张表、每一个状态、每一个事件，都能在文中找到谁写它、谁读它、失败了怎么办。**

---

## 1. 问题与范围

### 1.1 要解决的问题
用户搜索酒店，选择房型和入住日期，下单、支付、得到确认。系统的**核心难点不是吞吐，而是正确性**：同一间房同一晚不能卖给两个人（防超卖），并且**预订、支付、确认三者最终一致**。

### 1.2 两类库存来源
| 类型 | 含义 | 库存权威 |
|---|---|---|
| `OWN`（主线） | 自有或直连酒店，房量存在我们自己的 `inventory` 表 | 我们的数据库 |
| `SUPPLIER`（扩展） | 第三方供应商的房源，我们不保存房量，只缓存快照用于搜索 | 供应商 |

主线先讲 `OWN`，`SUPPLIER` 的差异集中在 §6.4。**本地库存的扣减和回补只发生在 `OWN` 订单上。**

### 1.3 范围

| 范围内 | 范围外（面试时明确说出） |
|---|---|
| 搜索可订房型（允许短暂过期） | 前端页面设计 |
| 预订、预占库存（Hold）与超时释放 | 多币种、税费细则 |
| 支付衔接（只讲与订单的一致性） | 支付系统内部实现（见 `ecommerce-payment-service-design.md`） |
| 取消、取消政策、退款 | 评价、推荐、会员积分 |
| 订单修改（作为扩展，§7.10） | 入住后状态（入住、未到店、完成）、酒店后台 |
| 外部供应商库存（作为扩展，§6.4） | 房间号级别的分配 |

### 1.4 非功能需求
- **强一致**：自有库存不允许超卖；订单与支付状态最终一致。
- **可用性**：搜索可降级、可读旧数据；预订写路径优先保证正确，其次可用。
- **可恢复**：任何一步超时或崩溃都能被修复（幂等 + 恢复任务 + 对账）。

> 面试开场句：「我先确认范围：重点是库存与订单，目标是不超卖、预订支付确认一致，搜索允许短暂过期。取消退款在范围内，多币种和前端不做。」

---

## 2. 容量估算

| 指标 | 计算 | 结果 |
|---|---|---|
| 订单量 | 约 100 万单/天 | 平均 11 QPS，峰值约 110 QPS（10 倍大促） |
| 搜索量 | 约为预订的 100 倍 | 平均约 1100 QPS，峰值约 11000 QPS |
| 订单存储 | 100 万 × 365 × 1KB | 约 365 GB/年 |
| 库存行数（假设） | 10 万酒店 × 5 房型 × 365 天（滚动一年） | 约 1.8 亿行，约 10 GB |

**结论（要说出来）：**
1. 写入吞吐小，**难点是正确性，不是规模**。第一版用单主库 + 读副本，不分库分表。
2. 订单是增长的数据：热数据保留近几个月，更早的归档到冷存储；库存是滚动窗口，大小稳定。
3. 搜索读多写少，靠**缓存 + 搜索索引**；读流量走副本，不压主库。
4. 真正的压力来自**热点**：大促时少数热门酒店的同一行库存被集中争抢（§7.2）。
5. 库存行由每日定时任务提前生成滚动窗口（如未来 365 天）；没有库存行的日期，预占时影响行数不足，直接拒绝。

---

## 3. 总体架构

```mermaid
flowchart LR
    U[用户 App/Web] --> GW[API Gateway<br/>鉴权 限流]
    GW --> SS[Search Service]
    GW --> BS[Booking Service]
    SS --> ES[(Elasticsearch<br/>酒店信息与价格)]
    SS --> RC[(Redis<br/>可订性缓存)]
    BS --> DB[(MySQL 主库<br/>inventory bookings payment_attempts<br/>refunds outbox)]
    DB --> RR[(读副本)]
    SS -. 缓存未命中回源 .-> RR
    BS --> PAY[Payment Service]
    PAY --> PSP[第三方 PSP]
    DB -- binlog --> CDC[CDC 如 Debezium<br/>读取 outbox 表]
    PAY -- 自己的 outbox 经 CDC --> MQ
    CDC --> MQ[[Kafka]]
    MQ --> BS
    MQ --> NS[Notification Service]
    MQ --> RW[Refund Worker]
    MQ --> SUP[Supplier Adapter]
    MQ --> CR[Cache Refresher]
    CR --> RC
    SUP --> EXT[外部供应商]
    EXPW[Expire Worker<br/>过期释放] --> DB
    RECW[Recovery Worker<br/>支付恢复] --> DB
    REC[Reconciliation Job<br/>对账] --> RR
```

**组件职责：**
- **Search Service**：只读，走 ES + Redis，缓存未命中回源读副本，容忍短暂过期。
- **Booking Service**：无状态，**是 `inventory`、`bookings`、`payment_attempts`、`refunds`、`outbox` 的唯一写入者**，所有库存和订单变更在**数据库事务**里完成。其他服务（Payment、Supplier Adapter）想改订单，都必须通过事件或接口交给它。Expire Worker、Recovery Worker、Refund Worker 是 Booking Service 的**后台任务**（同一代码库、同一套状态推进逻辑），所以图中它们直接连数据库，并不违反"唯一写入者"。
- **Expire Worker**：扫描过期的 `HELD` 订单并释放库存（调用 Booking Service 的同一段释放逻辑）。
- **Recovery Worker**：处理支付侧的"卡住"：`payment_attempts` 已创建但没发给 Payment Service 的、`PAYMENT_PENDING` 长时间没有结果的，主动用同一个 `payment_id` 重发或查单。
- **Outbox + CDC + Kafka**：Booking Service **只写 DB**（状态变更和 outbox 同事务），不直接写 Kafka；CDC 读取 outbox 发到 Kafka，避免"DB 与 Kafka 双写"不一致。没有 CDC 时可用轮询 outbox 的发送进程替代。
- **Payment Service**：与 PSP 交互（扣款、授权、capture、void、退款、查单）；有自己的数据库和 outbox，结果通过事件通知订单服务。
- **Refund Worker**：消费 `RefundRequested`，调用 Payment Service 退款；超时标记 `UNKNOWN`，按 `next_check_at` 用 `refund_id` 查单；失败重试，重试用尽转人工；成功后更新 `refunds` 状态。退款与取消解耦，取消接口不会被 PSP 慢拖住。
- **Notification Service**：消费订单事件，发邮件、短信、推送；按 `event_id` 去重，失败重试并进入 DLQ；通知失败**不影响**订单状态。
- **Supplier Adapter**：消费 `SupplierConfirmRequested`，调用外部供应商；超时用同一 `client_ref` 查单；结果以事件告知 Booking Service，屏蔽各供应商接口差异。
- **Cache Refresher**：消费订单事件，根据受影响的「酒店、房型、日期」从读副本重新计算可订量，刷新 Redis。
- **Reconciliation Job**：以订单为准校对库存，同时对账订单与支付、供应商的状态。

### 3.1 事件清单（Kafka）

所有事件由发出方在**同一事务**内写入自己的 outbox，再经 CDC 发出。Kafka key 用 `booking_id`，保证同一订单的事件有序。消费者至少一次消费，**必须幂等**（按 `event_id` 去重，或靠条件更新/唯一约束）。

| 事件 | 发出方 | 何时发 | 消费者 | 做什么 |
|---|---|---|---|---|
| `BookingHeld` | Booking | 预占成功 | Cache Refresher | 刷新可订量 |
| `BookingConfirmed` | Booking | 订单确认 | Notification | 通知用户 |
| `BookingExpired` | Booking | 过期释放 | Cache Refresher、Notification | 刷新可订量，提醒用户 |
| `BookingCancelled` | Booking | 取消（含供应商失败） | Cache Refresher、Notification | 刷新可订量，通知 |
| `RefundRequested` | Booking | 需要退款的事务内 | Refund Worker | 异步退款 |
| `SupplierConfirmRequested` | Booking | 授权成功且为供应商订单 | Supplier Adapter | 向供应商下单 |
| `SupplierConfirmed` / `SupplierRejected` | Supplier Adapter | 供应商给出明确结果 | Booking | 确认或补偿 |
| `PaymentAuthorized` / `PaymentSucceeded` / `PaymentFailed` | Payment | 支付有结果 | Booking | 推进订单状态 |

事件只是**通知**，不是权威：消费者需要最新数据时回查 DB；事件带 `version` 以便字段演进；不放卡号等敏感数据。

---

## 4. API 设计

通用约定：
- 所有写接口要求 `Idempotency-Key` 请求头（客户端生成的 UUID），**作用域是「用户 + key」**。
- 金额使用整数最小单位（分）+ 币种，**不用浮点**。
- 价格由服务端计算；客户端传 `expected_total` 只用来**检测价格是否变了**，不当作价格依据。
- 所有按订单号的接口都校验"订单属于当前用户"（authorization）。
- 错误格式统一：`{ "code": "...", "message": "...", "request_id": "..." }`。

### 4.1 接口一览

| 接口 | 作用 | 幂等 |
|---|---|---|
| `GET /v1/hotels/search` | 按城市、日期、人数、筛选条件搜索酒店（分页） | 只读 |
| `GET /v1/hotels/{hotel_id}/availability` | 查询某酒店可订房型和价格 | 只读 |
| `POST /v1/bookings` | 创建预订并预占库存 | 是（用户 + `Idempotency-Key`） |
| `POST /v1/bookings/{id}/pay` | 发起支付（一次支付尝试） | 是 |
| `GET /v1/bookings/{id}` | 查询订单状态 | 只读 |
| `POST /v1/bookings/{id}/cancel` | 取消订单 | 是 |

`search` 和 `availability` 都**允许数据短暂过期**，只用于展示；真正的可订性在 `POST /bookings` 里由数据库判定。

### 4.2 `POST /v1/bookings`

请求：
```json
{
  "hotel_id": 1001,
  "room_type_id": 20,
  "check_in": "2026-12-20",
  "check_out": "2026-12-23",
  "rooms": 1,
  "expected_total": 120000,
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
  "cancellation_policy": { "free_until": "2026-12-18T00:00:00Z" },
  "hold_expires_at": "2026-12-10T11:15:00Z"
}
```

| 状态码 | 含义 |
|---|---|
| 201 | 创建成功，库存已预占 |
| 200 | 相同用户和 `Idempotency-Key` 重复提交，返回原结果 |
| 409 `SOLD_OUT` | 库存不足（或某晚没有库存行） |
| 409 `PRICE_CHANGED` | 实际价格与 `expected_total` 不一致，**不预占**，返回新价格让用户确认 |
| 409 `IDEMPOTENCY_MISMATCH` | 相同 key 但请求内容不同（比较 `request_hash`） |
| 422 | 参数非法（日期、间数 ≥ 1、晚数上限） |
| 429 | 被限流或超过用户同时持有的预占数上限 |

### 4.3 `POST /v1/bookings/{id}/pay`
- 请求：`{ "payment_token": "tok_xxx" }`（卡信息不经过订单服务）。
- **一次调用 = 一次支付尝试**。同一事务内：条件更新 `HELD → PAYMENT_PENDING`（要求未过期），插入 `payment_attempts`（`attempt_no` 递增，`payment_id = booking_id + "-" + attempt_no`）。事务提交后再调用 Payment Service，`payment_id` 作幂等键。
- 如果调用前进程崩溃：Recovery Worker 发现状态为 `CREATED` 的尝试，用**同一个** `payment_id` 重发，Payment Service 幂等，不会重复扣款。
- 响应：`202 Accepted`，最终状态通过轮询 `GET` 或推送获得。
- 同一订单同一时刻只有一个进行中的尝试（订单在 `PAYMENT_PENDING`，再次调用返回已有尝试）。

### 4.4 `POST /v1/bookings/{id}/cancel`
- 允许的状态：
  - `HELD`：用户放弃，释放库存，无退款。
  - `CONFIRMED`：按取消政策退款。
  - `PAYMENT_PENDING`、`SUPPLIER_PENDING`：返回 `409 PROCESSING`，提示稍后再试（钱的状态未定，不能取消）。
  - 已是 `CANCELLED` / `EXPIRED`：幂等返回当前结果。
- 同一事务内：条件更新状态、回补库存（仅 `OWN`）、按政策计算退款金额并插入 `refunds`、写 outbox。退款**异步**执行。
- 重复点击返回已有结果，**不会退两次**。

### 4.5 订单状态机

```mermaid
stateDiagram-v2
    [*] --> HELD: 创建预订 OWN 扣库存
    HELD --> PAYMENT_PENDING: 发起支付
    HELD --> EXPIRED: 超时未支付 回补库存
    HELD --> CANCELLED: 用户放弃 回补库存
    PAYMENT_PENDING --> CONFIRMED: 自有订单 支付成功
    PAYMENT_PENDING --> SUPPLIER_PENDING: 供应商订单 授权成功
    PAYMENT_PENDING --> HELD: 支付失败 且未过期
    PAYMENT_PENDING --> EXPIRED: 支付失败 且已过期 回补库存
    SUPPLIER_PENDING --> CONFIRMED: 供应商确认且扣款成功
    SUPPLIER_PENDING --> CANCELLED: 供应商明确拒绝 撤销授权
    CONFIRMED --> CANCELLED: 用户取消 回补库存 按政策退款
    EXPIRED --> [*]
    CANCELLED --> [*]
```

规则：
1. **每次状态变化都是条件更新（`WHERE status = 旧状态`），影响行数为 1 才算成功**，这是幂等和防并发的基础。
2. **统一的库存规则**：对 `OWN` 订单，凡是进入 `EXPIRED` 或 `CANCELLED` 的那次状态变更，**同一事务内回补库存**；对 `SUPPLIER` 订单不动本地库存。
3. `PAYMENT_PENDING` 不会被过期任务处理（钱可能已经在路上），它由 Recovery Worker 收敛到确定状态（§6.2）。
4. 入住之后的状态不在本设计范围内，所以 `CONFIRMED` 只画到取消。

---

## 5. 数据库设计

### 5.1 ER 关系

```mermaid
erDiagram
    HOTEL ||--o{ ROOM_TYPE : has
    ROOM_TYPE ||--o{ INVENTORY : "每晚一行"
    BOOKING }o..o{ INVENTORY : "按酒店 房型 日期范围对应 无外键"
    BOOKING ||--o{ PAYMENT_ATTEMPT : has
    PAYMENT_ATTEMPT ||--o| REFUND : "最多一条"
    BOOKING ||--o{ OUTBOX : emits
```

`hotels`、`room_types` 是低频变化的基础数据（名称、位置、设施、默认取消政策等），由酒店后台维护，本文不展开。`bookings` 和 `inventory` 之间**不建外键**：预订按「酒店、房型、日期范围」去扣减库存行，释放时用订单上同样的字段回补。

### 5.2 `inventory`（库存，**防超卖的核心**）

| 字段 | 含义 |
|---|---|
| `hotel_id` | 酒店 |
| `room_type_id` | 房型 |
| `stay_date` | 住宿日期（每晚一行） |
| `total` | 该房型当晚总房间数 |
| `available` | 当晚剩余可订数 |
| `price` | 当晚价格（最小货币单位，动态定价会改写它） |

约束与索引：
- `PRIMARY KEY (hotel_id, room_type_id, stay_date)`
- `CHECK (available >= 0 AND available <= total)`，数据库层面兜底（需要 MySQL 8.0.16+ 才真正生效）。
- 价格和房量放在同一行：预占事务锁住这些行之后，**再读到的价格就是下单价**，不会在"检查价格"和"扣库存"之间被改。

### 5.3 `bookings`（订单）

| 字段 | 含义 |
|---|---|
| `booking_id` | 主键；编码中带有酒店路由信息，便于分片后直接定位（§7.7） |
| `user_id` | 下单用户 |
| `client_key` `request_hash` | 幂等键和请求内容摘要，`UNIQUE(user_id, client_key)` |
| `hotel_id` `room_type_id` | 酒店、房型 |
| `check_in` `check_out` `rooms` | 入住、退房（退房日不占库存）、间数 |
| `inventory_source` | `OWN` 或 `SUPPLIER` |
| `status` | 状态机中的状态 |
| `total_amount` `currency` | 服务端按库存行价格求和得到 |
| `policy_snapshot` | 下单时的取消政策快照（政策之后改了不影响已下的单） |
| `hold_expires_at` | 预占过期时间（数据库时间） |
| `supplier_ref` | 供应商确认号（`SUPPLIER` 订单） |
| `created_at` `updated_at` | 时间 |

索引：`UNIQUE(user_id, client_key)`、`(status, hold_expires_at)`（过期扫描）、`(user_id, created_at)`（用户查订单）。

### 5.4 其他表

| 表 | 关键字段 | 说明 |
|---|---|---|
| `payment_attempts` | `booking_id`, `attempt_no`, `payment_id`(UNIQUE), `status`(CREATED/PENDING/SUCCEEDED/FAILED/UNKNOWN), `next_check_at` | 一次支付尝试；`UNIQUE(booking_id, attempt_no)`；`payment_id` 是对 Payment Service 的幂等键；Recovery Worker 按 `next_check_at` 收敛 |
| `refunds` | `refund_id`, `booking_id`, `payment_id`(UNIQUE), `amount`, `reason`(CANCEL/LATE_PAYMENT/SUPPLIER_FAIL), `status`, `next_check_at` | **每笔成功支付最多一条退款**（`UNIQUE(payment_id)`），重复请求不会退两次；`refund_id` 是对 PSP 的幂等键 |
| `outbox` | `id`, `aggregate_id`, `event_type`, `payload`, `created_at` | 与状态变更同事务写入，CDC 发送到 Kafka |
| `inventory_audit` | `before`, `after`, `reason`, `operator` | 对账修正留痕 |

### 5.5 关键 SQL

**预占（一个事务，多晚一起扣，仅 `OWN`）：**
```sql
BEGIN;

UPDATE inventory
SET available = available - :rooms
WHERE hotel_id = :h AND room_type_id = :r
  AND stay_date >= :check_in AND stay_date < :check_out
  AND available >= :rooms;
-- 影响行数必须等于入住晚数，否则 ROLLBACK 并返回 409 SOLD_OUT

SELECT SUM(price) * :rooms FROM inventory
WHERE hotel_id = :h AND room_type_id = :r
  AND stay_date >= :check_in AND stay_date < :check_out;
-- 行已被本事务锁住，价格不会再变；与 expected_total 不一致则 ROLLBACK 返回 PRICE_CHANGED

INSERT INTO bookings (... status='HELD', hold_expires_at = NOW() + INTERVAL 15 MINUTE, ...);
INSERT INTO outbox (... 'BookingHeld' ...);

COMMIT;
```

**过期释放（幂等）：**
```sql
BEGIN;
-- 先抢状态，影响 1 行才回补库存
UPDATE bookings SET status = 'EXPIRED'
WHERE booking_id = :id AND status = 'HELD' AND hold_expires_at < NOW();
-- 若影响 1 行，同一事务内：
UPDATE inventory SET available = available + :rooms
WHERE hotel_id = :h AND room_type_id = :r
  AND stay_date >= :check_in AND stay_date < :check_out;
INSERT INTO outbox (... 'BookingExpired' ...);
COMMIT;
```

要点：
- 范围 `UPDATE` 在 InnoDB 里按主键索引顺序加锁，也就是**日期升序**，所有事务加锁顺序一致，所以不会因多晚而互相死锁。
- 退房日不占库存（`stay_date < check_out`），`rooms >= 1` 在入口校验（否则 0 间会让影响行数为 0）。
- 先改订单状态、成功才改库存，保证释放只发生一次。
- 回补若触发 `CHECK`（`available` 会超过 `total`），整个事务回滚，订单保持原状态，并告警交给对账排查，不会静默出错。
- 时间一律用**数据库时间** `NOW()`，避免应用服务器时钟漂移。

---

## 6. 核心流程

### 6.1 预订与支付（自有库存，正常路径）

```mermaid
sequenceDiagram
    participant U as 用户
    participant B as Booking Service
    participant D as MySQL
    participant P as Payment Service
    participant M as Kafka
    U->>B: POST /bookings (Idempotency-Key)
    B->>D: 事务 扣库存 + 建订单 HELD + outbox
    B-->>U: 201 HELD 和 hold_expires_at
    U->>B: POST /bookings/id/pay
    B->>D: 事务 HELD 到 PAYMENT_PENDING + 插入 payment_attempt
    B->>P: 创建支付 幂等键 payment_id
    B-->>U: 202 处理中
    P->>M: 事件 PaymentSucceeded 经 outbox 和 CDC
    M->>B: 消费 PaymentSucceeded
    B->>D: 事务 PAYMENT_PENDING 到 CONFIRMED + outbox
    D-->>M: 事件 BookingConfirmed
    M-->>U: 通知 邮件或推送
```

关键点：
- 支付失败事件（`PaymentFailed`）：订单回到 `HELD`（若 `hold_expires_at` 未到，用户可换卡重试，产生新的 `attempt_no` 和新的 `payment_id`），已过期则 `EXPIRED` 并回补库存。
- 自有库存订单使用**直接扣款**（sale）。供应商订单需要"先授权，供应商确认后再扣款"，见 §6.4。

### 6.2 预占超时与支付恢复

**Expire Worker（只处理 `HELD`）：**
```mermaid
flowchart TD
    A[Expire Worker 定时运行] --> B[查 status=HELD 且已过期<br/>SKIP LOCKED 分批]
    B --> C{条件更新<br/>HELD 到 EXPIRED<br/>影响 1 行?}
    C -- 否 --> D[已被支付或取消 跳过]
    C -- 是 --> E[同事务回补库存和写 outbox]
```

**Recovery Worker（处理支付侧卡住的订单）：**
- 状态 `CREATED` 的尝试（调用 Payment Service 前崩溃）：用同一个 `payment_id` 重发。
- `PENDING` / `UNKNOWN` 的尝试且订单在 `PAYMENT_PENDING`：按 `next_check_at` 用 `payment_id` 查单，查到结果后和事件走同一条"推进订单状态"的逻辑。
- 超过总时间上限仍无法确定：**转人工，订单保持 `PAYMENT_PENDING`**，不自动判失败（钱可能已经扣了），库存继续占着。

与过期任务不冲突的原因：两者都是条件更新，Expire Worker 要求 `status = HELD`，支付发起要求 `status = HELD` 且未过期，**同一时刻只有一个能成功**。

**迟到的支付成功（防御性补偿）：** 如果订单已经是 `EXPIRED` 或 `CANCELLED`，却收到该订单的 `PaymentSucceeded`（例如支付渠道先报失败、后来又成功），则不推进订单，直接插入 `refunds`（`reason = LATE_PAYMENT`，全额）并写 `RefundRequested`，通知用户。这是兜底路径，正常流程不会走到。

### 6.3 取消与退款

```mermaid
flowchart TD
    A[POST cancel] --> B[事务开始]
    B --> C{条件更新<br/>HELD 或 CONFIRMED 到 CANCELLED<br/>影响 1 行?}
    C -- 否 --> D[重复请求或状态不允许 返回当前结果]
    C -- 是 --> E[OWN 订单回补库存]
    E --> F{原状态是 CONFIRMED?}
    F -- 是 --> G[按 policy_snapshot 计算退款额<br/>大于 0 则插入 refunds 和 RefundRequested]
    F -- 否 --> H[HELD 取消 无退款]
    G --> I[写 BookingCancelled 到 outbox 并提交]
    H --> I
    I --> J[Refund Worker 异步调用 PSP<br/>refund_id 作幂等键]
    J --> K{结果}
    K -- 成功 --> L[refund SUCCEEDED]
    K -- 超时 --> M[标记 UNKNOWN 用 refund_id 查单]
    K -- 明确失败或重试用尽 --> N[转人工 不撤销取消 不恢复库存]
```

原则：
- **退款是我们对用户的义务**，失败不能回滚取消；进度记录在 `refunds` 表，不在订单状态里再加 `CANCEL_PENDING`。
- **退款金额在取消那一刻按政策快照算出并冻结**，之后重试都用这个金额，不会因政策变化而变。
- 免费取消期内全额退；之后按扣费规则部分退；不可退订单退款额为 0，不创建退款记录。

### 6.4 外部供应商订单（Saga）

与自有库存的差异：
- **不扣本地库存**。创建预订时只落订单（`HELD`，`inventory_source = SUPPLIER`）；如果供应商支持预订占位（prebook），则向供应商占位，并把 `hold_expires_at` 取我们的 TTL 与供应商占位到期时间的较小值。
- 供应商订单 `EXPIRED` / `CANCELLED` 时，只通知供应商释放占位（若有），**不回补本地库存**。
- **搜索缓存是供应商库存的快照，最终依据是下单时向供应商的实时确认。**

```mermaid
sequenceDiagram
    participant B as Booking Service
    participant P as Payment Service
    participant S as Supplier Adapter
    participant X as 外部供应商
    B->>P: 授权 不扣款 幂等键 payment_id
    P-->>B: PaymentAuthorized
    B->>B: PAYMENT_PENDING 到 SUPPLIER_PENDING 和 outbox
    B->>S: 事件 SupplierConfirmRequested
    S->>X: book 引用 client_ref 等于 booking_id
    alt 成功
        X-->>S: 确认号
        S->>B: 事件 SupplierConfirmed
        B->>P: capture 扣款 幂等
        B->>B: 保存 supplier_ref 并 SUPPLIER_PENDING 到 CONFIRMED
    else 超时 结果未知
        S->>X: 用同一 client_ref 查询
        X-->>S: 成功 失败 或 查无
        Note over S: 查无则退避后用同一引用重试<br/>超过上限转人工 不自动取消
    else 明确失败
        S->>B: 事件 SupplierRejected
        B->>P: void 撤销授权 幂等
        B->>B: SUPPLIER_PENDING 到 CANCELLED 并通知用户
    end
```

要点：
- **订单状态与支付状态的对应**：`SUPPLIER_PENDING` = 钱只是授权（冻结），尚未扣；确认成功才 capture。所以失败时用 **void**，不需要退款，用户几乎无感，没有退款失败的风险。
- 超时 = UNKNOWN，不是失败。不盲目重发，用同一个 `client_ref` 查询或幂等重试；供应商不支持幂等也不支持查询时，只能先查再发、限制重试次数、靠每日对账，超限转人工。
- **只有供应商明确拒绝才 void**；不确定时转人工，防止出现"票已出却撤销了授权"。
- **capture 失败的风险**：供应商已确认，但 capture 失败（授权过期、被拒）。先用同一 `payment_id` 重试；仍失败则通知用户补付，超时则向供应商取消订单并记录损失，转人工。授权有有效期（几天），所以供应商确认要在有效期内完成。
- 如果支付渠道不支持授权 / capture，则先扣款后确认，失败时走**退款**（`refunds.reason = SUPPLIER_FAIL`）。
- **反向的迟到风险**：我们判定失败后，供应商才回复"其实成功了"。此时需要向供应商取消，并用对账兜底。

---

## 7. 技术深挖

### 7.1 防超卖：方案对比

| 方案 | 做法 | 优点 | 缺点 / 适用 |
|---|---|---|---|
| **① 原子条件更新（首选）** | `UPDATE ... SET available=available-n WHERE available>=n`，看影响行数 | 简单、正确、无需显式锁、一条 SQL | 热点行串行；本系统默认方案 |
| **② 乐观锁（version）** | 读出 `version`，`UPDATE ... WHERE version=旧值`，失败重试 | 读多冲突少时无锁等待 | 冲突多时大量重试、浪费；库存扣减用条件更新更直接，所以 `inventory` 表**不设 `version` 列** |
| **③ 悲观锁（SELECT FOR UPDATE）** | 事务内先锁行，再检查再更新 | 逻辑直观，可做复杂校验 | 持锁时间长，吞吐低，易死锁；检查逻辑复杂时才用 |
| **④ Redis 预扣（前置过滤）+ DB 同步条件更新** | Redis Lua 原子扣减，成功的才进入 DB 事务 | 提前挡掉绝大多数注定失败的请求 | 一致性复杂（见下）；**DB 仍是唯一权威** |

**乐观锁 vs 悲观锁（一句话）：** 乐观锁假设冲突少，提交时才检查，冲突就重试；悲观锁假设冲突多，先加锁再操作，别人等待。

**为什么酒店库存首选条件更新：** 扣减本身就是"检查 + 修改"，一条 SQL 即原子，不需要先读后写，也就没有读写间隙。

**Redis 分布式锁不是正确性的唯一保证：** 锁会过期、客户端会暂停（GC），可能出现两个持锁者；最终正确性必须落在 DB 的条件更新或唯一约束上。分布式锁只能当"减少冲突的优化"。

**为什么④只做"前置过滤"，而不是"Redis 扣完异步落库"：** 通用面试里常见"Redis 扣减 + MQ 异步落库"，适合只关心抢到资格的秒杀。本系统要求**预订、支付、确认一致**，订单和库存必须在同一个数据库事务里，且用户要立刻拿到 `HELD` 和过期时间，所以 DB 扣减必须同步；Redis 只负责在入口拦截。

**Redis 预扣的完整流程：**
1. Key 为「酒店、房型、日期」维度的剩余数；多晚用一个 Lua 脚本一次判断并扣减（key 用 hash tag 保证落在同一个 slot）。任何一晚不足则整体拒绝。
2. 通过的请求进入 DB 事务（条件更新是最终裁判）。DB 失败则 `INCRBY` 回补 Redis。
3. 释放、过期、取消在 DB 提交后，也由事件触发 Redis 回补。
4. **安全方向**：Redis 回补丢了 → Redis 比真实值小 → 只会多拒绝，不会超卖；Redis 比真实值大 → 多放进来几个请求，被 DB 拒绝。所以不一致只影响吞吐，不影响正确性；定期以 DB 为准重新校准。
5. Redis 故障：降级为直接走 DB，并在入口限流。
6. 只对**已识别的热点酒店/活动**启用，普通酒店不需要。

### 7.2 大促热点（单行争抢）
- **问题**：几千请求更新同一行 → 行锁排队 → 连接池被占满 → 超时重试放大，拖慢其他酒店。不会超卖，坏的是吞吐和延迟。
- **对策（由简到繁）：**
  1. 单条条件更新 + 短事务，事务内不做外部 IO（不调支付、不调供应商）。
  2. **入口限流 / 排队**：库存 10 间却有几千人抢，绝大多数注定失败，提前拒绝最划算。
  3. **分段库存**：一个房型拆成 N 行（主键加 `segment` 列）分散热点；请求随机选一段，不够再试下一段。代价：可订量要求和、碎片化（某段剩 1 间但要订 2 间）、对账不变量变成对所有段求和。
  4. **Redis 预扣 + DB 同步条件更新**：见 §7.1。
- **选择**：先 1 + 2；真正的秒杀再加 4；3 复杂度高，很少用。

### 7.3 搜索路径与缓存

**读路径：**
- 酒店基础信息、位置、设施、筛选条件走 Elasticsearch（倒排 + geo）。
- **可订性缓存按「酒店、房型、日期」存剩余数**（不是按日期范围存），用户查询 3 晚时批量读 3 个 key 取**最小值**。这样任何日期范围都能复用同一批 key，不会因范围组合爆炸。
- 价格同样来自库存行的 `price`（索引或缓存中保存快照）。
- 缓存未命中回源读副本，不压主库。

**一致性策略（对"允许短暂过期"的具体化）：**
1. Cache Refresher 消费 `BookingHeld/Expired/Cancelled`，对受影响的「酒店、房型、日期」从读副本重算并刷新缓存，通常秒级。
2. 加**短 TTL 兜底**（如 30–60 秒），防止事件丢失导致永久过期。
3. **下单一定在 DB 里裁决**，所以缓存过期只影响展示。
4. 体验：搜索显示有房、下单返回 `SOLD_OUT`，提示"刚被订走"并推荐相近房型或日期。

| 缓存问题 | 现象 | 解法 |
|---|---|---|
| **缓存击穿** | 热点 key 过期瞬间，大量请求同时打到数据库 | ① **互斥锁 / single flight**：只让一个请求回源，其余等待或读旧值；② **逻辑过期**：value 带过期时间，过期后返回旧值，后台异步刷新；③ 热点 key 预热 |
| **缓存穿透** | 请求不存在的数据（乱填酒店 ID），缓存永远不命中 | ① **布隆过滤器**（酒店 ID 集合变化慢，很适合）；② **空值缓存**（短 TTL）；③ 参数校验 |
| **缓存雪崩** | 大量 key 同时过期，或缓存整体宕机 | ① **过期时间加随机抖动**；② 本地缓存 + Redis 多级；③ Redis 高可用、限流降级 |

### 7.4 幂等设计
- 创建预订：`UNIQUE(user_id, client_key)`；`request_hash` 不同则返回 409 `IDEMPOTENCY_MISMATCH`；相同则返回原结果。
- 状态变更用条件更新；库存只有"状态更新成功"才修改。
- 外部调用用稳定派生的幂等键：每次支付尝试 `payment_id = booking_id + attempt_no`（**重试是新的尝试，所以是新的 key**；同一尝试的重发用同一个 key）、`refund_id`、供应商 `client_ref = booking_id`。
- 消费事件按 `event_id` 去重，或依赖上面的条件更新与唯一约束。
- Redis 去重只是优化，**DB 唯一约束才是权威**。

### 7.5 分布式事务与最终一致性
预订涉及 DB、支付、供应商，无法用单个数据库事务覆盖，采用 **Saga + Outbox + 对账**：
1. **本地事务**内同时更新状态并写 outbox（**本地消息表**）。
2. CDC 把 outbox 发到 Kafka，消费者**至少一次**，消费端必须幂等。
3. 失败走**补偿**（退款或 void、取消、回补库存），每个补偿本身幂等且可重试。
4. **恢复任务**收敛卡住的中间态（Recovery Worker、Refund Worker 的 `next_check_at`）。
5. **定时对账**兜底：对比订单、支付、供应商、库存，发现不一致后修复。

### 7.6 高可用防护
- **限流**：令牌桶，按用户 / IP / 酒店维度，保护热点。
- **超时 + 退避重试 + 熔断**：保护对支付和供应商的调用（Resilience4j；Hystrix 已停止维护）。
- **降级**：搜索返回缓存旧数据；供应商不可用时隐藏其房源。
- **舱壁隔离**：搜索与预订使用独立线程池和连接池，搜索压力不拖垮写路径。

### 7.7 分库分表（第一版不需要）
- 触发条件：单库容量、写 QPS 或维护成本到达瓶颈，先**读写分离、历史订单归档、垂直拆分**，再分片。
- **分片键统一用 `hotel_id`**：`inventory`、`bookings`、`payment_attempts`、`refunds`、`outbox` 都按 `hotel_id` 放在**同一分片**。
  - 原因：预占要在**同一个事务**里同时写库存行和订单行。如果订单按 `booking_id`、库存按 `hotel_id` 分片，这就变成跨分片事务，必须引入分布式事务，得不偿失。
  - 一个预订只涉及一个酒店，所以所有表按 `hotel_id` 共置后，扣库存、建订单、写 outbox 仍是**单分片本地事务**。
- **`booking_id` 里编码酒店路由信息**（或查路由表），`GET /bookings/{id}` 可直接定位分片。
- **按用户查订单**：建一个异步维护的 `user_booking_index(user_id, booking_id, hotel_id)` 表（或用 ES），写入由订单事件驱动，用户列表页读它；点开详情再按 `booking_id` 路由。
- **运营按时间、状态等跨分片查询**：CDC 同步到 Elasticsearch / 数仓，不在业务库跨分片 JOIN。
- **取舍**：按 `hotel_id` 分片意味着热门酒店集中在一个分片，大促时该分片压力大。缓解靠 §7.2（限流、Redis 前置过滤、必要时把超级热点酒店迁到独立分片）。

### 7.8 防止预占滥用
预占会占用库存，是被滥用的入口（机器人占房不付款）：
- 每用户同时持有的 `HELD` 数量上限（如 3），超出返回 429。
- 预订接口的用户 / IP 限流，异常行为加验证码。
- 预占 TTL 不宜过长（如 10–15 分钟），并在界面显示倒计时。
- 监控：预占后过期率（hold expire rate）异常升高是告警信号。

### 7.9 过期扫描的规模
- 现在：定时扫描 `(status, hold_expires_at)` 索引，`SKIP LOCKED` 分批，多实例并行；110 QPS 下完全够用。
- 订单量大了之后的替代：写入时把"到期时间"放进**延迟队列**或 Redis ZSET，到点触发释放；**扫描任务仍保留作为兜底**，因为队列可能丢。

### 7.10 订单修改（扩展）
改日期或房型 = 在**同一事务**里先扣新的库存、成功后才回补旧的，保证"改不成功也不会丢掉原来的房"；价差通过补付或部分退款结算。因为同一酒店的数据在同一分片（§7.7），这个事务是本地事务。第一版也可以只支持"取消后重订"，并明确告知面试官这个取舍。

### 7.11 可观测性与安全
- **指标**：预订成功率、`SOLD_OUT` 比例、`PRICE_CHANGED` 比例、预占过期率、`PAYMENT_PENDING` 与 `SUPPLIER_PENDING` 停留时长分布、退款成功率与 `UNKNOWN` 数量、outbox 积压与 Kafka lag、DLQ 数量、对账差异数。
- **告警**：库存 `available < 0` 或 `> total`、中间态订单超时未收敛、对账差异、DLQ 增长。
- **日志**：结构化日志带 `request_id`、`booking_id`；不记录卡号、令牌、完整个人信息。
- **安全**：认证后再授权（每个订单接口校验归属）；参数化 SQL；密钥从密钥管理系统读取；个人信息加密存储；支付令牌化，卡数据不进入订单服务；接口限流与防重放。
- **测试**：并发测试（多线程抢最后一间，断言恰好一个成功、库存恰好为 0）、幂等重放、故障注入（在事务后、调用前崩溃）、对账不变量检查。

---

## 8. 故障与对账

### 8.1 常见故障与处理

| 故障 | 处理 |
|---|---|
| 扣库存成功，进程崩溃，订单没建 | 扣库存与建订单同一事务，不会出现 |
| 事务提交后、调用 Payment Service 前崩溃 | Recovery Worker 发现 `CREATED` 尝试，用同一个 `payment_id` 重发 |
| 支付成功，事件丢失或延迟 | Recovery Worker 按 `next_check_at` 用 `payment_id` 查单 |
| 收到迟到的支付成功，订单已终结 | 自动全额退款（`LATE_PAYMENT`），通知用户 |
| 供应商确认超时 | UNKNOWN → 查单 / 同引用重试 → 超限转人工 |
| 重复回调、重复消息 | 条件更新 + 唯一约束保证幂等 |
| Redis 宕机 | 搜索降级读副本并限流；预扣降级为 DB 直扣 |
| Kafka 或 CDC 暂时不可用 | outbox 在 DB 里累积，恢复后继续发送，业务写入不受影响 |

### 8.2 库存与订单对不上（对账）
库存是**计数**，订单是**事实**。对 `OWN` 订单的不变量：

`total − available = 所有占用状态订单（HELD / PAYMENT_PENDING / CONFIRMED）的间数之和`

（`SUPPLIER_PENDING` 只出现在供应商订单上，不占本地库存，不在这个公式里；分段库存时对所有段求和。）

- **常见原因**：释放没幂等（多回补）、某条路径漏回补（少回补）、Redis 回补策略错误、人工改库、事务因 `CHECK` 失败后未被处理。
- **发现**：定时对账按「酒店、房型、日期」校验；`available < 0 或 > total` 告警；长时间卡在中间状态的订单告警。对账读**读副本**，避免和在线流量抢资源，发现差异后再回主库确认。
- **修复**：先止血修 bug → 以订单为准重算 → 用带审计的修正操作（写 `inventory_audit`）→ **少扣（`available` 偏大，有超卖风险）优先处理**，必要时临时关闭该日期售卖；多扣只是少卖，影响小。

```mermaid
flowchart LR
    J[对账任务 读副本] --> Q[按订单汇总应占用数]
    Q --> C{与 total 减 available 一致?}
    C -- 是 --> OK[通过]
    C -- 否 --> A[回主库确认 告警并记录差异]
    A --> F{方向}
    F -- 少扣 有超卖风险 --> H[优先处理 必要时关闭售卖]
    F -- 多扣 少卖 --> L[修正并审计]
```

---

## 9. 面试表达

### 9.1 45 分钟时间分配

| 阶段 | 时间 | 内容 |
|---|---|---|
| 需求与范围 | 5 分钟 | 澄清，列范围内/外，说明两类库存来源 |
| 估算与结论 | 3 分钟 | 写入小、难点是正确性 |
| 架构图 + API | 8 分钟 | §3、§4 |
| 数据库与库存扣减 | 10 分钟 | §5，重点讲条件更新、多晚事务 |
| 流程：预占、支付、取消、供应商 | 10 分钟 | §6，状态机 |
| 深挖：热点、缓存、分库分表、对账 | 9 分钟 | §7、§8，由面试官追问方向决定 |

### 9.2 回答的固定形状
**Decision → Reason → Trade-off。** 例如：
> 「库存用一条条件更新原子扣减，因为扣减本身就是检查加修改，不会有读写间隙。代价是热点行会串行，所以大促我用限流和 Redis 前置过滤保护数据库，DB 始终是权威。」

### 9.3 按面试官关注点切换

| 面试官关注 | 优先讲 |
|---|---|
| 并发 / 一致性 | §5.5 条件更新、§7.1、§7.2 |
| 支付与订单一致 | §4.5 状态机、§6.1–6.4、§7.5 |
| 搜索与规模 | §7.3、§7.7、§2 估算 |
| 可靠性与运维 | §8、§7.11、Recovery / Refund Worker |
| 业务扩展 | 取消政策、订单修改（§7.10）、供应商（§6.4）、动态定价（`inventory.price`） |

### 9.4 高频追问速答

| 追问 | 一句话回答 |
|---|---|
| 怎么防超卖？ | DB 条件更新，多晚同事务，影响行数不等于晚数就回滚；Redis 只做前置过滤，不做权威 |
| 乐观锁和悲观锁区别？ | 乐观锁提交时检查冲突并重试，悲观锁先加锁别人等待；库存扣减用条件更新更简单 |
| 用户占着房不付款怎么办？ | 预占带过期时间，Expire Worker 条件更新后回补库存，幂等；另有每用户预占上限防滥用 |
| 支付失败能重试吗？ | 订单回到 `HELD`（未过期时），新一次尝试用新的 `payment_id`；同一次尝试重发用同一个 |
| 付了钱但订单失败？ | 自有库存：全额退款；供应商订单：授权阶段失败直接 void；全部幂等，并有对账兜底 |
| 缓存击穿怎么办？ | 互斥回源或逻辑过期；下单永远以 DB 裁决，缓存只影响展示 |
| 为什么不用 Redis 分布式锁？ | 锁会过期、有时钟 / GC 问题，正确性必须落在 DB 约束上 |
| 如何扩展？ | 先读写分离、归档；再按 `hotel_id` 把库存和订单分到**同一分片**，保证预占仍是本地事务；用户查订单靠索引表 / ES |
| 供应商库存要强一致吗？ | 不需要也做不到；供应商是权威，我们缓存展示，下单实时确认，对账兜底 |
| 价格变了怎么办？ | 预占事务里读到的价格才是下单价，与 `expected_total` 不一致返回 `PRICE_CHANGED`，不预占 |
| 取消政策怎么处理？ | 下单时快照政策，取消时按快照算退款额并冻结，写入 `refunds` |

### 9.5 结尾检查清单（自查）
- [ ] 说了范围内/外、两类库存来源和估算结论
- [ ] 每个写接口都有幂等设计，且作用域（用户 + key）说清
- [ ] 状态变更用条件更新；状态与 outbox 同事务
- [ ] 每个进入 `EXPIRED` / `CANCELLED` 的转移都回补库存（仅 `OWN`）
- [ ] 超时当作 UNKNOWN，先查后决定
- [ ] 分片键让预占仍是单分片事务
- [ ] 讲了热点、对账、故障恢复
- [ ] 问了"这是否符合您的预期？"
