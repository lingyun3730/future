# System Design：电商 Payment Service（商户侧）

**题目：** 用户在 shopping cart 点击 Pay，我们如何处理支付？

**范围：** 一个电商的 XO（Checkout Orchestration）服务发起支付，Payment Service 调用外部 PSP。用户只点击一次 Pay；本例假设 PSP 支持先 authorization、随后全额 capture。重点是防重复扣款、支付状态、同步和异步恢复、failover、ledger 和对账。退款、分账和自建 card vault 先不展开。

**目标：** 同一个订单最多成功扣款一次；明确失败后可以创建新的支付尝试。网络请求和消息可能重复或丢失，所以我们追求的是 **exactly-once effect（一次扣款的效果）**，不是假装网络一定只投递一次。

> **重要前提：** 我们的数据库只能控制本地状态。防止 PSP 重复扣款还依赖 PSP 的幂等保证或可靠查单；如果结果无法确认，就保持 UNKNOWN，而不是承诺一定能自动完成。

## 面试重点：只围绕 Payment Service

先讲一笔支付，再围绕三个问题深挖：

1. **怎么防重复？** `client_key` 防同一请求重试；订单级唯一约束防同一订单用不同 key 并发发起支付；AUTH 和 CAPTURE 各有自己的 PSP 幂等键。
2. **怎么恢复失败？** 调 PSP 前保存 operation；超时是 UNKNOWN，不是失败。Worker 查原 PSP，或处理 PSP webhook；无法确认时继续等待或人工处理。
3. **怎么记录和核对？** 只对确认成功的 capture 记 ledger，防止重复记账；对账发现本地与 PSP 的差异，不代替 PSP 幂等。

**容易说错：**

- `AUTHORIZED` 不等于已扣款；`CAPTURED` 也不等于资金已经 settlement。
- PSP 超时、部分 5xx 或查单暂时找不到，不代表请求一定失败；不能盲目重发或切换 PSP。
- Capture 明确失败，不代表旧授权已释放；确认未 capture 且授权已撤销或过期后，才能关闭旧尝试。
- 数据库约束和 worker lease 只控制本地处理，不能单独保证 PSP 只执行一次；安全重试要看 PSP 的幂等契约及有效期。
- 一次订单可以有多次**安全结束后的**支付尝试；但已有成功支付，或旧尝试仍可能成功时，不能新建尝试。

**XO 只作为调用方：** 它保存订单和当前 `client_key`，从 Payment Service 取得支付状态。第一版通过同步响应和状态查询更新订单，不展开 XO 的消息队列、outbox 或事件去重。

## 1. Clarify：先问清楚

| 问题 | 简单英语 | 练习假设 |
| --- | --- | --- |
| 我们是哪一侧？ | "Are we building the merchant's payment service using a PSP?" | 单个电商，调用外部 PSP |
| 什么时候算付款成功？ | "Do we capture immediately after authorization, or capture later?" | 授权成功后立即发起 capture；确认 captured 才算成功 |
| PSP 支持什么？ | "Does the PSP support idempotency, webhooks and status lookup?" | 要确认具体能力、引用格式和有效期 |
| 遇到未知结果怎么办？ | "If we cannot confirm the result, can the payment stay pending?" | 可以，后续查单、对账或人工处理 |

> "I'll design the merchant's payment service. Each order should be charged at most once. I'll focus on retries, payment state and recovery. I'll authorize first and then capture the full amount."

## 2. 简化架构图

```mermaid
flowchart LR
    User["Customer<br/>Click Pay"]
    XO["XO Service<br/>Checkout Orchestration"]
    OrderDB[("Order DB<br/>Orders")]
    Service["Payment Service"]
    DB[("Payment DB<br/>Payments + Operations<br/>Ledger")]
    PSP["External PSP"]
    Worker["Recovery Worker"]

    User -->|"Pay"| XO
    XO -->|"Initiate / query payment"| Service
    Service -->|"Authorize / Capture"| PSP
    PSP -->|"Result / webhook"| Service
    XO -->|"Order"| OrderDB
    Service -->|"Payment + ledger"| DB
    Worker -->|"Scan pending"| DB
    Worker -->|"Recover / check PSP"| Service
```

**读图：** XO 创建订单并发起支付；Payment Service 先写自己的数据库，再调用 PSP。PSP 超时后，Recovery Worker 通过 Payment Service 查询 PSP；确认 capture 后，支付状态和 ledger 在同一个本地事务里更新。XO 根据同步响应或查询结果更新自己的订单；订单状态可能短暂滞后。

XO 可以定期查询仍为 `PAYMENT_PENDING` 的订单，不依赖用户一直在线。若查询结果属于旧尝试，不能覆盖当前状态；发现旧尝试意外 capture 成功时，需要告警和调查，不能静默忽略。

**职责：** XO 管订单和结账编排；Payment Service 管支付尝试、PSP 和 ledger。第一版由 XO 查询 Payment Service，不引入订单通知的 outbox 或 Kafka；需要主动通知多个消费者时，再讨论事件方案。

## 3. API：一个 Pay 按钮，两步支付

以下是**我们自己的示例 API**，不是某个 PSP 的真实接口。Authorization 和 capture 是两个操作，不需要用户点两次。只列必要的接口和字段。

### 3.1 调用顺序

API 有两层：**浏览器调 XO，XO 调 Payment Service**。浏览器永远不直接调 Payment Service。

1. 浏览器用 PSP 的 SDK 拿到 `payment_token`（卡号只发给 PSP）。
2. 用户点 Pay：浏览器 -> XO `POST /checkouts/{checkout_id}/pay`，body 只有 `payment_token`。
3. XO 校验用户和订单，取出服务端冻结的金额；生成并保存这次尝试的 `client_key`。
4. XO -> Payment Service `POST /payments`，带 `Idempotency-Key`、`order_id`、`payment_token`。
5. Payment Service 先落库，再调 PSP authorize；成功后自动 capture。
6. Payment Service 返回 `payment_id` 和 `status`；XO 据此更新订单，并回复浏览器。
7. 如果是 `202`（处理中或未知），浏览器轮询 `GET /checkouts/{checkout_id}/payment`，XO 去查 Payment Service。

### 3.2 接口一览

| 调用方 -> 被调用方 | 接口 | 作用 |
| --- | --- | --- |
| Browser -> XO | `POST /checkouts/{checkout_id}/pay` | 用户点击 Pay，带支付 token |
| Browser -> XO | `GET /checkouts/{checkout_id}/payment` | 页面轮询支付结果 |
| XO -> Payment Service | `POST /payments` | 创建支付尝试并启动 authorization |
| XO -> Payment Service | `GET /payments/{payment_id}` | 按 ID 查支付状态 |
| XO -> Payment Service | `GET /payments/by-attempt?order_id=...` | 没拿到 `payment_id` 时，按订单和 `client_key` 查这次尝试 |
| PSP -> Payment Service | `POST /webhooks/psp` | PSP 异步通知结果（验签后处理） |

### 3.3 Browser -> XO：`POST /checkouts/{checkout_id}/pay`

用户点 Pay 时调用。**浏览器只传 `payment_token`**；`order_id` 由 XO 从 `checkout_id` 查出，金额用服务端冻结的值，`client_key` 由 XO 生成并保存，浏览器都不传。

```text
POST /checkouts/chk_1/pay
{ "payment_token": "tok_abc" }

200 { "status": "PAID" }          # 支付完成
202 { "status": "PROCESSING" }    # 还在处理，页面轮询 GET /checkouts/chk_1/payment
200 { "status": "FAILED" }        # 明确失败，用户可重试
```

XO 回给浏览器的 `status` 只有 `PAID / PROCESSING / FAILED`，不暴露 PSP 细节。

### 3.4 XO -> Payment Service：`POST /payments`

创建支付尝试并启动 authorization；授权确认成功后，Payment Service **内部自动**创建并执行全额 capture，XO 不需要再发一次付款请求。如果以后需要手动 capture，可另加 `POST /payments/{payment_id}/capture`，它也需要自己的幂等键；**本例不是这个模式**。

**请求**

| 字段 | 位置 | 含义和作用 |
| --- | --- | --- |
| `Idempotency-Key`（即 `client_key`） | Header | XO 为**一次支付尝试**生成并保存的 key。同一次尝试重试时复用，用来防重复；明确失败后的新尝试才换新 key |
| `order_id` | Body | 要支付的订单。Payment Service 据此读取服务端冻结的订单快照（金额、币种） |
| `payment_token` | Body | 卡的 token，我们不接触卡号 |

**响应（所有结果都是同一个形状）**

| 字段 | 含义和作用 |
| --- | --- |
| `payment_id` | 这次支付尝试的 ID，之后查询用 |
| `status` | 支付当前状态，见第 5 节状态机 |

```text
POST /payments
Idempotency-Key: key_1
{ "order_id": "ord_1", "payment_token": "tok_abc" }

200 { "payment_id": "pay_1", "status": "CAPTURED" }
```

**HTTP 状态码和 `status` 的对应**

| 结果 | 示例响应 |
| --- | --- |
| capture 已确认 | `200`，`{ "payment_id": "pay_123", "status": "CAPTURED" }` |
| authorization 明确拒绝 | `200`，`{ "payment_id": "pay_123", "status": "AUTH_DECLINED" }`；这是本例的 API 契约 |
| authorization 或 capture 仍在处理 / 未知 | `202`，`{ "payment_id": "pay_123", "status": "AUTH_UNKNOWN" }` 等；通过 XO 查询 |
| capture 明确失败但授权尚未释放 | `202`，`{ "payment_id": "pay_123", "status": "CAPTURE_FAILED" }`；订单仍待处理，不能立即创建新支付 |
| 相同 key、请求内容不同 | `409` |
| 订单或请求无效 | `400 / 422`，不调用 PSP |

### 3.5 查询和 webhook

| 接口 | 参数 | 返回 | 什么时候用 |
| --- | --- | --- | --- |
| `GET /payments/{payment_id}` | 路径里的 `payment_id` | `payment_id`, `status` | 已经拿到 `payment_id`，轮询状态 |
| `GET /payments/by-attempt` | `order_id` + `Idempotency-Key`（`client_key`） | 同上 | `POST` 超时，没拿到 `payment_id` |
| `POST /webhooks/psp` | PSP 发来的事件 | `200` | PSP 异步通知结果；验签、按 `event_id` 去重后再更新状态 |

### 3.6 安全和超时

XO 验证用户和订单；Payment Service 认证 XO，并获取或验证服务端冻结的订单快照。**不信任浏览器传入的金额。** `GET` 查询也必须经过授权。

如果 XO 因超时没有拿到 `payment_id`，可用 `order_id` 和原 `client_key` 查该尝试，或在请求数据仍可安全使用时用原 key 重试 `POST /payments`。查不到不一定意味着原请求不可能晚到；不能仅凭查不到就换 key 发起新支付。

> "The customer calls XO once. XO creates the payment. The payment service authorizes first, then captures the full amount. If either step is still pending, we return 202 and the customer can check the status."

## 4. DB：订单、支付和操作

XO 和 Payment Service 各有自己的数据库，**不是一个跨服务事务**。一笔订单可以有多次**明确失败后**的新支付尝试；每次尝试保存一条记录，不能把未知的旧尝试覆盖掉。只列必要的字段（审计用的创建/更新时间等省略）。

**`orders`（XO 的库）：订单和当前支付尝试**

| 字段 | 含义和作用 |
| --- | --- |
| `order_id` (PK) | 订单 ID |
| `checkout_id` (UNIQUE) | 结账会话 ID，结账开始时稳定生成；唯一约束防止双击创建两个订单。刷新或重试复用它；旧 checkout 结果未知时不能自动创建新的 |
| `amount`, `currency` | 服务端冻结的金额（最小货币单位的整数）和币种；不信任浏览器传来的价格 |
| `status` | `CREATED -> PAYMENT_PENDING -> PAID`（授权明确拒绝时可记 `PAYMENT_FAILED`） |
| `current_attempt_key` | 当前支付尝试的 `client_key`；刷新或重试复用它，明确失败后才换新的 |

**`payments`（Payment Service 的库）：一笔支付尝试的整体状态**

| 字段 | 含义和作用 |
| --- | --- |
| `payment_id` (PK) | 这次尝试的 ID |
| `order_id` | 属于哪个订单 |
| `client_key` | XO 传来的尝试 key；和 `order_id` 一起唯一，用来识别重试 |
| `request_hash` | 首次请求内容的指纹；同 key 但内容不同时返回 409 |
| `amount`, `currency` | 从订单快照取得的金额和币种，用于调用 PSP 和核对 |
| `status` | 整体状态，见第 5 节状态机 |

**`payment_operations`（Payment Service 的库）：每次对 PSP 的调用**

| 字段 | 含义和作用 |
| --- | --- |
| `operation_id` (PK) | 一次 AUTH 或 CAPTURE 操作的 ID |
| `payment_id` | 属于哪笔支付；和 `type` 一起唯一，一次支付最多一个 AUTH、一个 CAPTURE |
| `type` | `AUTH` 或 `CAPTURE` |
| `status` | `PENDING / SUCCESS / FAILED / UNKNOWN`；超时是 UNKNOWN，不是失败 |
| `psp_key` | 调用前保存的、传给 PSP 的幂等键；可以安全重发还取决于 PSP 的约定和有效期 |
| `psp_reference` | PSP 返回的引用；AUTH 的引用用于关联后续 capture，也用于查单 |
| `next_check_at` | worker 什么时候再来处理这条 PENDING/UNKNOWN |
| `lease_owner`, `lease_until` | worker 的租约，减少并发处理；过期后别人可接手，**不能代替 PSP 幂等** |

**`ledger`：已确认的资金变化**

| 字段 | 含义和作用 |
| --- | --- |
| `journal_id` (PK) | 一笔 journal |
| `payment_id`, `journal_type` | 对哪笔支付、什么类型；两者唯一，一次成功 capture 只记一次 |
| 分录（账户、借贷方向、金额、币种） | 同币种平衡的借贷分录 |

**`webhook_inbox`：PSP 通知的去重**

| 字段 | 含义和作用 |
| --- | --- |
| `psp_account`, `event_id` | 哪个 PSP 账户的哪个事件；两者唯一，重复通知只处理一次 |
| `payload`, `status` | 原始内容和处理状态，先持久化再处理 |

**约束：每个约束防什么**

| 约束 | 防什么 |
| --- | --- |
| `orders(checkout_id)` 唯一 | 同一个 checkout 双击创建两个订单 |
| `payments(order_id, client_key)` 唯一 | 同一次尝试的重试；配合 `request_hash` 识别同 key 不同内容 |
| `payments(order_id)` 部分唯一（见下） | 同一订单用不同 key 并发发起，同时存在两个可能成功的尝试 |
| `payment_operations(payment_id, type)` 唯一 | 重复创建 AUTH 或 CAPTURE 操作 |
| `ledger(payment_id, journal_type)` 唯一 | 重复记账 |
| `webhook_inbox(psp_account, event_id)` 唯一 | 重复处理 PSP 通知 |

- Payment Service 验证 XO 身份及可信订单快照；调用前检查用户对订单的权限。XO 和 Payment Service 之间没有跨库外键，Payment DB 内的 operation 用外键关联 payment。
- ID 可用 UUID 或其他唯一字符串；时间用带时区的时间戳。

**例子：订单 £10，授权成功，capture 正在处理**

| 表 | 示例记录（按上面字段顺序，只列主要字段） |
| --- | --- |
| `orders` | `order_id=ord_1, checkout_id=checkout_1, amount=1000, currency=GBP, status=PAYMENT_PENDING` |
| `payments` | `payment_id=pay_1, order_id=ord_1, amount=1000, currency=GBP, status=CAPTURE_PENDING` |
| `payment_operations` | `op_1, pay_1, type=AUTH, status=SUCCESS, psp_key=auth_key_1, psp_reference=auth_ref_1` |
| `payment_operations` | `op_2, pay_1, type=CAPTURE, status=PENDING, psp_key=capture_key_1` |

授权成功的 `auth_ref_1` 用于关联后续 capture；PSP 具体需要哪些字段，要按其接口确认。只有 `op_2` 确认成功，订单才变成 PAID 并记录 capture ledger。

```sql
-- 以下是 PostgreSQL 约束示意，不是完整建表 DDL；不能只靠前端按钮禁用防重复
CREATE UNIQUE INDEX one_order_per_checkout ON orders(checkout_id);
CREATE UNIQUE INDEX one_request_per_order ON payments(order_id, client_key);
CREATE UNIQUE INDEX one_operation_per_type ON payment_operations(payment_id, type);
CREATE UNIQUE INDEX one_unresolved_or_captured_payment ON payments(order_id)
WHERE status IN ('AUTH_PENDING', 'AUTH_UNKNOWN', 'AUTHORIZED',
                 'CAPTURE_PENDING', 'CAPTURE_UNKNOWN',
                 'CAPTURE_FAILED', 'CAPTURED');
```

不同 key 的两个请求同时插入时，订单级索引只允许一个插入成功；另一个按请求 key 和订单状态返回已有结果或冲突，不发起新的 PSP 操作。不要先查再插：两个请求可能同时查不到。新增支付状态时要检查是否需要加入索引；此索引示例只覆盖本例列出的状态。

`CAPTURE_FAILED` 仍在约束里：capture 明确失败不代表已有授权自动释放。要在确认未 capture 且授权已撤销或过期后，才可安全关闭该支付并考虑新尝试。退款、部分 capture 等需要扩展操作模型。

**订单状态只需先记三个：** `CREATED -> PAYMENT_PENDING -> PAID`。授权明确拒绝时 XO 可以记录 `PAYMENT_FAILED`，用户主动重试后创建新的支付尝试；capture 失败但授权未释放或任何操作结果未知时，订单仍需等待处理，不能直接新建尝试。

### 表和失败恢复怎么对应？

| 失败或并发场景 | Payment Service 如何恢复 |
| --- | --- |
| 相同 key 重试或不同 key 双击 | 用 `payments` 的请求级和订单级约束识别已有尝试或拒绝冲突 |
| 授权成功后、发起 capture 前崩溃 | 授权状态和 CAPTURE operation 在同一事务中保存；worker 找到待执行 operation 并继续处理 |
| PSP capture 成功后、本地保存结果前崩溃 | worker 扫描未完成的 CAPTURE operation，使用已保存且 PSP 支持的引用查原 PSP；查不到不等于失败 |
| worker 和 webhook 同时确认 capture | 条件更新 operation 和 payment，在同一事务中写 ledger；journal 的唯一约束防止重复记账 |

授权引用用于将 capture 关联到授权，**不是默认的 capture 幂等键**。CAPTURE operation 在调用前保存自己的 `psp_key`；lease 只能减少并发，不能代替 PSP 对该 key 的幂等保证。

## 5. 状态机：区分 authorization 和 capture

```mermaid
stateDiagram-v2
    [*] --> AUTH_PENDING: save before authorization
    AUTH_PENDING --> AUTHORIZED: authorization approved
    AUTH_PENDING --> AUTH_DECLINED: authorization declined
    AUTH_PENDING --> AUTH_UNKNOWN: timeout
    AUTH_UNKNOWN --> AUTHORIZED: approved
    AUTH_UNKNOWN --> AUTH_DECLINED: declined
    AUTHORIZED --> CAPTURE_PENDING: start capture
    CAPTURE_PENDING --> CAPTURED: capture confirmed
    CAPTURE_PENDING --> CAPTURE_FAILED: definitely failed
    CAPTURE_PENDING --> CAPTURE_UNKNOWN: timeout
    CAPTURE_UNKNOWN --> CAPTURED: confirmed
    CAPTURE_UNKNOWN --> CAPTURE_FAILED: definitely failed
    CAPTURE_FAILED --> CLOSED: no capture and authorization released
    CAPTURED --> [*]
    AUTH_DECLINED --> [*]
    CLOSED --> [*]
```

| 状态 | 含义 | 可以新建尝试吗？ |
| --- | --- | --- |
| `AUTH_PENDING / AUTH_UNKNOWN` | 授权处理中 / 结果未知 | 不可以 |
| `AUTHORIZED` | 授权批准，通常预留额度；还没确认 capture | 不可以 |
| `CAPTURE_PENDING / CAPTURE_UNKNOWN` | capture 处理中 / 结果未知 | 不可以 |
| `CAPTURED` | PSP 确认收款 | 不可以，同一订单已付款 |
| `AUTH_DECLINED` | PSP 明确拒绝授权 | 可以，新支付尝试有新的操作和 PSP key |
| `CAPTURE_FAILED` | PSP 确认本次 capture 失败，授权可能仍有效 | 不可以；先确认未 capture 且授权已释放，再关闭 |
| `CLOSED` | 确认未 capture 且授权已撤销或过期 | 可以；撤销或过期的具体处理本例不展开 |

`AUTHORIZED` 不等于已经扣款，`CAPTURED` 也不等于资金已经 settlement。两种 UNKNOWN 长时间无法解决时，加人工处理标记并告警；不能仅因为达到重试上限就改成失败。`payment_operations` 内部还可有 `PENDING / UNKNOWN / SUCCESS / FAILED`，分别记录 AUTH 和 CAPTURE 的结果。

## 6. 用户点击 Pay：正常和超时

**正常流程：**

1. 客户在 shopping cart 点击 Pay，**请求先到 XO**。XO 创建或复用订单，保存 `PAYMENT_PENDING` 和本次 `client_key`；同一 checkout 的双击复用同一订单。
2. XO 调用 Payment Service，传入 `order_id`、支付 token 和稳定的 `Idempotency-Key`。Payment Service 验证 XO 和订单快照，在短事务中防重，保存 `AUTH_PENDING`、AUTH operation 和该操作的 `psp_key`，然后提交。
3. Payment Service 在事务外调用 PSP authorization；不在等待网络时持有数据库锁。明确授权成功后，在本地事务中更新 AUTH operation 和 `AUTHORIZED`，并保存 CAPTURE operation、独立的 `psp_key` 和待执行任务。即使随后进程崩溃，worker 也能恢复 capture。
4. 处理者领取 capture 任务，更新为 `CAPTURE_PENDING` 并在事务外使用授权引用调用 PSP。同步路径和 worker 需领取同一操作；lease 不能代替 PSP 幂等。PSP 确认 capture 后，在一个本地事务中完成 CAPTURE operation、将支付改为 `CAPTURED` 并写入 ledger。
5. XO 根据同步响应或状态查询结果，检查 `order_id` 和当前 `client_key`，幂等地标记订单 PAID。支付结果已确认，但订单展示可能短暂滞后。

如果 PSP 明确拒绝 authorization，Payment Service 保存 `AUTH_DECLINED`，不写成功的 ledger；XO 从响应或查询结果得知失败。如果 capture 明确失败，记录 `CAPTURE_FAILED`，但已有授权可能仍有效，不能直接认为可以发起新支付。

XO 也可能在保存订单后、发起支付前崩溃：可在 XO 本地事务中同时保存订单状态和待派发任务，恢复时用**相同 `client_key`** 重试 Payment Service。支付 token 是否允许安全短期保存、是否仍有效取决于 PSP；如果不可恢复，需要先确认旧请求未造成支付，再让用户重新输入，不能假设一定能自动继续。

**如果 PSP 超时：**

1. **Authorization 超时：** 设为 `AUTH_UNKNOWN`，返回 `202`；不能启动 capture，先查询原 PSP 的授权结果。明确批准后才继续 capture；明确拒绝后才可允许新的支付尝试。
2. **Capture 超时：** PSP 可能已收款，设为 `CAPTURE_UNKNOWN`，返回 `202`；不能重新创建支付或盲目再 capture。确认 capture 成功后再更新支付和 ledger。
3. Recovery Worker 查同一家 PSP、对应的操作；PSP 也可能发 webhook。两条路径都使用条件更新，防止重复完成操作和重复记账。仍无法确认则等待、对账或人工处理，XO 订单保持 `PAYMENT_PENDING`。

如果服务在调用 PSP 后、记录超时前崩溃，operation 可能仍是 `PENDING`。Worker 要扫描到期的 `PENDING / UNKNOWN` operation；根据其 `type` 和保存的引用恢复，不能假设 PSP 一定没收到。只有确认 PSP 的幂等保证时才能安全重发。

> "The customer clicks Pay and the request goes to XO. XO creates the order and starts the payment. We save the authorization operation before calling the PSP. If authorization succeeds, we save a capture operation and call the PSP again. Only after capture succeeds do we write the ledger and mark the order paid. If either call times out, we return pending and check that operation later."

## 7. Exactly once：每一层保护什么？

| 层 | 做法 | 保护什么 |
| --- | --- | --- |
| 客户 -> XO | 稳定的 `checkout_id` + 订单唯一约束 | 同一 checkout 的双击不创建两个订单 |
| XO -> Payment Service | `client_key` + 数据库唯一约束 + 请求指纹 | 同一个支付请求重试不重复创建 |
| 同一订单 | 数据库原子约束：最多一个未决或已成功的尝试 | 双击或刷新时，即使 key 不同也不能同时发起两次扣款 |
| 我们 -> PSP | AUTH 和 CAPTURE 分别保存稳定的 PSP key | **只有 PSP 保证幂等且仍在有效期内**，才可安全按约定重试对应操作 |
| 本地完成 | 条件更新支付 + ledger 唯一约束，同一事务提交 | 并发响应、worker 和 webhook 不重复记录成功或记账 |
| XO 订单状态 | 同步响应或查询支付状态，按当前尝试条件更新订单 | 重复查询不重复生效；状态可能短暂滞后 |

**双击例子：** 同一 checkout 的两个请求到 XO，先复用同一个订单；到 Payment Service 后，即使带不同的 key，数据库也只允许一个仍可能成功的尝试。另一个返回已有支付或冲突，不再调用 PSP。只有第一次明确没有扣款，才允许新的尝试。若系统为同一个购物车创建了两个不同 checkout / 订单，单靠 Payment Service 的 `order_id` 约束不能跨订单去重。

**保证边界：** PSP 不支持安全幂等时，不能因为“查不到”就认定没扣款：查询可能有延迟。我们可能必须保持 UNKNOWN 并人工处理。**最多扣一次是安全目标；最终自动完成还依赖 PSP 可用、查单能力和恢复机制，不能无条件承诺。**

> "We use a unique key and an order-level constraint to prevent duplicate work. We also need the PSP's idempotency guarantee to make retries safe. If the result is still unknown, we wait instead of risking another charge."

## 8. 同步、异步和 failover

### 同步 -> 异步

- **同步优先：** 正常情况下等 PSP 返回，用户可以直接看到结果。代价是 PSP 慢时占用线程或连接，所以要设置超时、限流和资源隔离。
- **异步恢复：** 超时返回 202；worker 例如每 5 秒扫描到期的 `PENDING / UNKNOWN` operation，分批领取，事务外查询 PSP。按 operation `type` 区分授权和 capture；未知时用退避和抖动安排下次查询。数字是示例，不是固定要求。
- PSP webhook 要验签，先持久化再返回 2xx；按 PSP 账户和 `event_id` 去重。Webhook 可能在同步响应之前到达：如果 PSP 支持，调用时带上预先保存的 `operation_id` 作为引用；无法立即匹配的事件要保存并稍后处理。条件更新和 ledger 唯一约束防止并发重复完成。

### Failover：先问是否已经发出去

| 场景 | 处理 |
| --- | --- |
| Payment Service 或 worker 崩溃 | 数据已落库，其他实例在 lease 到期后接手；lease 只能减少并发，不能保证 PSP 只被调用一次 |
| PSP 超时或结果未知 | **不切换另一家 PSP**；先查原 PSP。同一请求能否重试取决于原 PSP 的幂等保证 |
| 能证明请求不可能被原 PSP 处理 | 才考虑切换，同时确保旧处理者不会晚发原请求；如果不能证明，就保持 UNKNOWN |
| 数据库主实例切换 | 需要持久化、协调和 fencing，避免两个主节点同时写；无法安全确认写入权时暂停新支付。数据库 fencing 无法撤回已经发出的 PSP 请求 |

不能仅凭“connect timeout”就断言请求没到 PSP；客户端、代理和协议的行为都可能不同。

> "If the service crashes, another worker can recover the saved payment. If the PSP times out, I check the same PSP first. I only switch providers if I can prove the first request could not be processed."

## 9. Ledger 和对账

**Ledger：记录我们已确认的资金变化。** 例如 PSP 确认 capture £10 后，在本地同一个事务里更新支付并写一笔平衡的 journal：借记 PSP receivable £10、贷记 payment clearing £10。账户命名和会计规则是简化示例，需要财务确认；capture 不代表资金已到账。

- 一笔 journal 包含同币种的平衡分录；对 `(payment_id, journal_type)` 建唯一约束，避免重复记账。状态更新和 journal 在同一个 Payment DB 事务中提交。
- UNKNOWN 不记“已确认收款”。分录保持可审计；发现错误通过追加更正或冲销分录，不静默覆盖历史。

**对账：发现我们和 PSP 的差异。** 定期比较 PSP 的 capture 记录与本地支付 / ledger，匹配 PSP 引用、金额、币种和操作类型。报告可能延迟，所以先区分“尚未到达”和真实差异；长期不一致则告警、查单并人工处理。

例如 PSP 显示 capture 成功、我们还是 `CAPTURE_UNKNOWN`：先核实同一笔操作，再用条件更新和幂等 journal 写入本地结果。如果 PSP 显示两次 capture 成功，不能假装只有一次；需要调查并按业务发起退款或人工处理。

**关系：** ledger 提供可审计的本地记录，对账发现外部差异；它们支持最终修复，但**不会自动防止重复扣款，也不保证所有差异一定能自动收敛**。

> "The ledger records confirmed money movements. Reconciliation compares our records with the PSP and finds differences. Together they help us recover, but they do not replace idempotency."

## 10. 1–2 分钟英文口述

> "I'll design the merchant's payment service. The goal is to charge each order at most once, even if the customer clicks Pay twice or a request is retried."
>
> "First, the customer clicks Pay and the request goes to XO. XO creates the order and starts a payment with an idempotency key. We save an authorization operation and a PSP key before calling the PSP. A database constraint stops the same order from having two active payment attempts."
>
> "If authorization succeeds, we save a capture operation with its own PSP key and capture the full amount. If capture succeeds, we update the payment and write the ledger entries in one transaction. XO can use the response or query the payment status and mark the order paid."
>
> "If authorization or capture times out, we don't know the result. We return 202 and a worker checks the same operation with the PSP later. We don't start capture while authorization is unknown, and we don't switch providers while capture is unknown."
>
> "The ledger records confirmed money movements, and reconciliation finds differences with the PSP. The trade-off is that an unknown payment may stay pending while we investigate."
>
> "That's the main flow. Would you like me to go deeper into idempotency, recovery or reconciliation?"

## 11. 关键追问

**Q1. 为什么 PSP 有幂等，我们还要做本地幂等？**

> "The PSP key protects the PSP call if the PSP supports it. Our key and order constraint protect our own API and prevent two active payment attempts."

**Q2. 用户刷新后用了新 key 呢？**

> "The idempotency key alone is not enough. We also check the order in the database, so a new key cannot create another active payment for the same order."

**Q3. Worker 和 webhook 同时收到成功怎么办？**

> "Both use a conditional update. Only the one that confirms capture writes the ledger in the same transaction. The ledger also has a unique constraint."

**Q4. PSP 不支持幂等和可靠查单怎么办？**

> "I don't blindly resend. I keep the payment unknown, compare it with the PSP report, and send it for manual review if we still cannot confirm the result."

**Q5. Ledger 和对账能保证不重复扣款吗？**

> "No. They help us record and find differences after a payment. To prevent a duplicate charge, we still need safe retries and the PSP's guarantees."

**Q6. 为什么 AUTH 和 CAPTURE 用不同的 key？**

> "They are two different operations. Each one needs its own key, so retries of authorization do not conflict with retries of capture. For each operation, we keep using the same key on a safe retry."

**记忆顺序：** `click -> XO order -> save AUTH -> authorize -> save CAPTURE -> capture -> 更新支付 + ledger -> XO 查询 / 更新订单`。任一步结果未知：`202 -> 查询原操作 -> 对账 / 人工处理`。
