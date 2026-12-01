# System Design：电商 Payment Service（商户侧）

**题目：** 用户在 shopping cart 点击 Pay，我们如何处理支付？

**范围：** 一个电商的 XO（Checkout Orchestration）服务发起支付，Payment Service 调用外部 PSP；假设 PSP 支持立即 capture。重点是防重复扣款、支付状态、同步和异步恢复、failover、ledger 和对账。退款、分账和自建 card vault 先不展开。

**目标：** 同一个订单最多成功扣款一次；明确失败后可以创建新的支付尝试。网络请求和消息可能重复或丢失，所以我们追求的是 **exactly-once effect（一次扣款的效果）**，不是假装网络一定只投递一次。

> **重要前提：** 我们的数据库只能控制本地状态。防止 PSP 重复扣款还依赖 PSP 的幂等保证或可靠查单；如果结果无法确认，就保持 UNKNOWN，而不是承诺一定能自动完成。

## 1. Clarify：先问清楚

| 问题 | 简单英语 | 练习假设 |
| --- | --- | --- |
| 我们是哪一侧？ | "Are we building the merchant's payment service using a PSP?" | 单个电商，调用外部 PSP |
| 什么时候算付款成功？ | "Do we capture immediately, or capture later?" | 立即 capture；确认 captured 才算成功 |
| PSP 支持什么？ | "Does the PSP support idempotency, webhooks and status lookup?" | 要确认具体能力、引用格式和有效期 |
| 遇到未知结果怎么办？ | "If we cannot confirm the result, can the payment stay pending?" | 可以，后续查单、对账或人工处理 |

> "I'll design the merchant's payment service. Each order should be charged at most once. I'll focus on retries, payment state and recovery. I'll assume immediate capture for now."

## 2. 简化架构图

```mermaid
flowchart LR
    User["Customer<br/>Click Pay"]
    XO["XO Service<br/>Checkout Orchestration"]
    OrderDB[("Order DB<br/>Orders + Dispatch Task")]
    Service["Payment Service"]
    DB[("Payment DB<br/>Payments + Ledger + Outbox")]
    PSP["External PSP"]
    Worker["Recovery Worker"]

    User -->|"Pay"| XO
    XO -->|"Initiate payment"| Service
    Service -->|"Capture"| PSP
    PSP -->|"Result / webhook"| Service
    XO -->|"Order"| OrderDB
    Service -->|"Payment + ledger"| DB
    DB -->|"Outbox event"| XO
    Worker -->|"Scan pending"| DB
    Worker -->|"Recover / check PSP"| Service
```

**读图：** XO 创建订单并发起支付；Payment Service 先写自己的数据库，再调用 PSP。PSP 超时后，Recovery Worker 通过 Payment Service 查询 PSP；确认结果后，支付状态、ledger 和 outbox 在同一个本地事务里更新。XO 接收结果，幂等更新自己的订单。同步响应沿请求路径返回，图中不再画返回箭头。

**职责：** 本例把 Order Service 的简化职责放在 XO 中：XO 管订单和结账编排；Payment Service 管支付尝试、PSP 和 ledger。真实系统也可以把 Order Service 单独拆出来。图里不画 Kafka：简单方案可以由 worker 直接读数据库的 outbox；以后多个组件需要事件时再考虑队列。

## 3. 简化模型：一笔订单和它的支付尝试

XO 和 Payment Service 各有自己的数据库，**不是一个跨服务事务**。一笔订单可以有多次**明确失败后**的新支付尝试；每次尝试保存一条记录，不能把未知的旧尝试覆盖掉。

| 数据 | 关键内容 | 作用 |
| --- | --- | --- |
| `orders`（XO） | `order_id`, `checkout_id`, `customer_id`, `amount`, `currency`, `status`, `current_attempt_key` | 记录订单金额、状态和当前支付尝试 |
| `payments` | `payment_id`, `order_id`, `status`, `amount`, `currency` | 一条记录代表一次支付尝试 |
| `payments` | `client_key`, `request_hash`, `psp_key`, `psp_id`, `processing_stage`, `next_check_at` | 防重、查单、按阶段恢复 |
| `ledger` | `journal_id`, `payment_id`, 平衡的借贷分录 | 记录已确认的资金变化；一个成功 capture 只记一次 |
| `outbox` | `event_id`, `order_id`, `client_key`, `payment_id`, `type`, 投递状态 | 可靠通知 XO，并关联当前支付尝试 |

- `checkout_id` 在结账开始时稳定生成；XO 用唯一约束防止同一 checkout 因双击创建两个订单。刷新或重试要复用这个 checkout；不能在旧 checkout 结果未知时自动创建新的 checkout。
- Payment Service 对 `(order_id, client_key)` 建唯一约束，保存请求指纹；同 key、不同请求返回冲突。`client_key` 是 XO 为一次支付尝试保存的请求 key。
- Payment Service 再对 `order_id` 建数据库约束，保证同一订单**最多一个仍可能成功的尝试**，且已有成功扣款时不能再创建尝试。例如 PostgreSQL 可对 `PENDING / UNKNOWN / SUCCEEDED` 建按 `order_id` 的部分唯一索引。不能只靠前端按钮禁用。
- `psp_key` 在调用 PSP **之前**生成并保存；同一次尝试的安全重试使用同一个 key，是否安全取决于 PSP 的约定和有效期。
- XO 从可信购物车计算并冻结金额；Payment Service 验证 XO 身份及可信订单快照，不信任浏览器传入的价格。金额使用最小货币单位的整数加币种；调用前检查用户对订单的权限。

**订单状态只需先记三个：** `CREATED -> PAYMENT_PENDING -> PAID`。明确支付失败时 XO 可以记录 `PAYMENT_FAILED`，用户主动重试后创建新的支付尝试；支付 UNKNOWN 时订单保持 `PAYMENT_PENDING`。

## 4. 状态机：先看一条支付尝试

```mermaid
stateDiagram-v2
    [*] --> PENDING: save before PSP call
    PENDING --> SUCCEEDED: capture confirmed
    PENDING --> DECLINED: definite no capture
    PENDING --> UNKNOWN: timeout
    UNKNOWN --> SUCCEEDED: capture confirmed
    UNKNOWN --> DECLINED: definite no capture
    SUCCEEDED --> [*]
    DECLINED --> [*]
```

| 状态 | 含义 | 可以新建尝试吗？ |
| --- | --- | --- |
| `PENDING` | 已落库，正在处理 | 不可以 |
| `UNKNOWN` | PSP 可能已处理，结果未确认 | 不可以；继续查单或对账 |
| `SUCCEEDED` | PSP 确认 capture 成功 | 不可以，同一订单已付款 |
| `DECLINED` | PSP 明确确认这次没有成功扣款 | 可以，用新尝试和新 PSP key |

这里的 `SUCCEEDED` 是**capture 成功**，不是资金已经完成 settlement。UNKNOWN 长时间无法解决时，加人工处理标记并告警；不能仅因为达到重试上限就改成 DECLINED。

## 5. 用户点击 Pay：正常和超时

**正常流程：**

1. 客户在 shopping cart 点击 Pay，**请求先到 XO**。XO 创建或复用订单，保存 `PAYMENT_PENDING` 和本次 `client_key`；同一 checkout 的双击复用同一订单。
2. XO 调用 Payment Service，例如 `POST /payments`，传入 `order_id`、支付 token 和稳定的 `Idempotency-Key`。Payment Service 验证 XO 和订单快照，在短事务中防重，保存 `PENDING` 和 `psp_key`，然后提交。
3. Payment Service 在事务外同步调用 PSP；不在等待网络时持有数据库锁。
4. PSP 确认 capture：Payment Service 在一个本地事务中将支付改为 `SUCCEEDED`、写入 ledger 和 outbox，然后向 XO 返回结果。
5. XO 根据同步响应或 outbox 事件，检查 `order_id` 和当前 `client_key`，幂等地标记订单 PAID；重复或旧尝试的事件不能覆盖当前状态。支付结果已确认，但异步通知时订单展示可能短暂滞后。

如果 PSP 明确拒绝，Payment Service 在同一个事务里保存 `DECLINED` 和 outbox 事件，不写成功的 ledger；XO 收到后将对应尝试标为失败。

XO 也可能在保存订单后、发起支付前崩溃：可在 XO 本地事务中同时保存订单状态和待派发任务，恢复时用**相同 `client_key`** 重试 Payment Service。支付 token 是否允许安全短期保存、是否仍有效取决于 PSP；如果不可恢复，需要先确认旧请求未造成支付，再让用户重新输入，不能假设一定能自动继续。

**如果 PSP 超时：**

1. PSP 可能已经扣款，所以 Payment Service 将状态设为 `UNKNOWN`，通过 XO 返回 `202` 和 `payment_id`；页面显示处理中，订单保持 `PAYMENT_PENDING`。
2. Recovery Worker 查同一家 PSP；PSP 也可能发 webhook。两条路径都使用条件更新，防止重复完成支付和重复记账。
3. 确认成功后更新支付、ledger 和 outbox；确认没有扣款才可标记 `DECLINED`。仍无法确认则等待、对账或人工处理。

如果服务在调用 PSP 后、记录超时前崩溃，记录可能仍是 `PENDING`。Worker 也要扫描过期的 PENDING；根据已保存的处理阶段判断下一步，不能只扫描 UNKNOWN，也不能假设 PSP 一定没收到。

> "The customer clicks Pay and the request goes to XO. XO creates the order and starts the payment. The payment service saves a pending payment before calling the PSP. If the PSP confirms capture, we save the result and ledger entries in one transaction. If the PSP times out, we return pending through XO and check the same PSP later."

## 6. Exactly once：每一层保护什么？

| 层 | 做法 | 保护什么 |
| --- | --- | --- |
| 客户 -> XO | 稳定的 `checkout_id` + 订单唯一约束 | 同一 checkout 的双击不创建两个订单 |
| XO -> Payment Service | `client_key` + 数据库唯一约束 + 请求指纹 | 同一个支付请求重试不重复创建 |
| 同一订单 | 数据库原子约束：最多一个未决或已成功的尝试 | 双击或刷新时，即使 key 不同也不能同时发起两次扣款 |
| 我们 -> PSP | 同一尝试使用稳定的 PSP key | **只有 PSP 保证幂等且仍在有效期内**，才可安全按约定重试 |
| 本地完成 | 条件更新支付 + ledger 唯一约束，同一事务提交 | 并发响应、worker 和 webhook 不重复记录成功或记账 |
| XO 订单通知 | 状态和 outbox 同事务；XO 在自己的事务里记录事件 ID 并条件更新订单 | 至少一次投递可能重复，但订单更新不重复生效 |

**双击例子：** 同一 checkout 的两个请求到 XO，先复用同一个订单；到 Payment Service 后，即使带不同的 key，数据库也只允许一个仍可能成功的尝试。另一个返回已有支付或冲突，不再调用 PSP。只有第一次明确没有扣款，才允许新的尝试。若系统为同一个购物车创建了两个不同 checkout / 订单，单靠 Payment Service 的 `order_id` 约束不能跨订单去重。

**保证边界：** PSP 不支持安全幂等时，不能因为“查不到”就认定没扣款：查询可能有延迟。我们可能必须保持 UNKNOWN 并人工处理。**最多扣一次是安全目标；最终自动完成还依赖 PSP 可用、查单能力和恢复机制，不能无条件承诺。**

> "Messages can be delivered more than once. We use a unique key and an order-level constraint to prevent duplicate work. We also need the PSP's idempotency guarantee to make retries safe. If the result is still unknown, we wait instead of risking another charge."

## 7. 同步、异步和 failover

### 同步 -> 异步

- **同步优先：** 正常情况下等 PSP 返回，用户可以直接看到结果。代价是 PSP 慢时占用线程或连接，所以要设置超时、限流和资源隔离。
- **异步恢复：** 超时返回 202；worker 例如每 5 秒扫描到期的 `PENDING / UNKNOWN`，分批领取，事务外查询 PSP。未知时用退避和抖动安排下次查询；数字是示例，不是固定要求。
- PSP webhook 要验签，先持久化再返回 2xx；按 PSP 账户和 `event_id` 去重。Webhook 可能在同步响应之前到达，因此请求 PSP 时带我们预先保存的 `payment_id` 作为引用，并保存无法立即匹配的事件。条件更新和 ledger 唯一约束防止并发重复完成。

### Failover：先问是否已经发出去

| 场景 | 处理 |
| --- | --- |
| Payment Service 或 worker 崩溃 | 数据已落库，其他实例在 lease 到期后接手；lease 只能减少并发，不能保证 PSP 只被调用一次 |
| PSP 超时或结果未知 | **不切换另一家 PSP**；先查原 PSP。同一请求能否重试取决于原 PSP 的幂等保证 |
| 能证明请求不可能被原 PSP 处理 | 才考虑切换，同时确保旧处理者不会晚发原请求；如果不能证明，就保持 UNKNOWN |
| 数据库主实例切换 | 需要持久化、协调和 fencing，避免两个主节点同时写；无法安全确认写入权时暂停新支付。数据库 fencing 无法撤回已经发出的 PSP 请求 |

不能仅凭“connect timeout”就断言请求没到 PSP；客户端、代理和协议的行为都可能不同。

> "If the service crashes, another worker can recover the saved payment. If the PSP times out, I check the same PSP first. I only switch providers if I can prove the first request could not be processed."

## 8. Ledger 和对账

**Ledger：记录我们已确认的资金变化。** 例如 PSP 确认 capture £10 后，在本地同一个事务里更新支付并写一笔平衡的 journal：借记 PSP receivable £10、贷记 payment clearing £10。账户命名和会计规则是简化示例，需要财务确认；capture 不代表资金已到账。

- 一笔 journal 包含同币种的平衡分录；对 `(payment_id, journal_type)` 建唯一约束，避免重复记账。状态更新、journal 和 outbox 要么一起提交，要么一起回滚。
- UNKNOWN 不记“已确认收款”。分录保持可审计；发现错误通过追加更正或冲销分录，不静默覆盖历史。

**对账：发现我们和 PSP 的差异。** 定期比较 PSP 的 capture 记录与本地支付 / ledger，匹配 PSP 引用、金额、币种和操作类型。报告可能延迟，所以先区分“尚未到达”和真实差异；长期不一致则告警、查单并人工处理。

例如 PSP 显示成功、我们还是 UNKNOWN：先核实同一笔操作，再用条件更新和幂等 journal 写入本地结果。如果 PSP 显示两次成功，不能假装只有一次；需要调查并按业务发起退款或人工处理。

**关系：** ledger 提供可审计的本地记录，对账发现外部差异；它们支持最终修复，但**不会自动防止重复扣款，也不保证所有差异一定能自动收敛**。

> "The ledger records confirmed money movements. Reconciliation compares our records with the PSP and finds differences. Together they help us recover, but they do not replace idempotency."

## 9. 1–2 分钟英文口述

> "I'll design the merchant's payment service. The goal is to charge each order at most once, even if the customer clicks Pay twice or a request is retried."
>
> "First, the customer clicks Pay and the request goes to XO. XO creates the order and starts a payment with an idempotency key. The payment service saves a pending payment and a stable PSP key. We use a database constraint so the same order cannot have two active payment attempts. Then we call the PSP outside the database transaction."
>
> "If the PSP confirms capture, we update the payment, write the ledger entries and save an outbox event in one transaction. XO receives the result and marks the order paid."
>
> "If the PSP times out, the result is unknown. We return 202 and keep the payment pending. A worker checks the same PSP later, and we also handle webhooks. We don't switch providers unless we know the first request could not have been processed."
>
> "The ledger records confirmed money movements, and reconciliation finds differences with the PSP. The trade-off is that an unknown payment may stay pending while we investigate."
>
> "That's the main flow. Would you like me to go deeper into idempotency, recovery or reconciliation?"

## 10. 关键追问

**Q1. 为什么 PSP 有幂等，我们还要做本地幂等？**

> "The PSP key protects the PSP call if the PSP supports it. Our key and order constraint protect our own API and prevent two active payment attempts."

**Q2. 用户刷新后用了新 key 呢？**

> "The idempotency key alone is not enough. We also check the order in the database, so a new key cannot create another active payment for the same order."

**Q3. Worker 和 webhook 同时收到成功怎么办？**

> "Both use a conditional update. Only the one that changes the payment state writes the ledger and outbox in the same transaction. The ledger also has a unique constraint."

**Q4. PSP 不支持幂等和可靠查单怎么办？**

> "I don't blindly resend. I keep the payment unknown, compare it with the PSP report, and send it for manual review if we still cannot confirm the result."

**Q5. Ledger 和对账能保证不重复扣款吗？**

> "No. They help us record and find differences after a payment. To prevent a duplicate charge, we still need safe retries and the PSP's guarantees."

**记忆顺序：** `click -> XO 创建订单 -> Payment Service 保存 PENDING -> call PSP -> success / UNKNOWN -> ledger + outbox -> XO 更新订单 -> recovery / reconciliation`。
