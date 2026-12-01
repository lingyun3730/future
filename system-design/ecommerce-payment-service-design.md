# System Design：电商 Payment Service（商户侧）

**练习题：** “Design a payment service for an e-commerce website.”

**这次确认的范围：** 一个电商调用外部 PSP；支持结账支付、订单状态同步和退款。不是多卖家 marketplace，不设计卖家分账，也不自建 PSP、银行路由或 card vault。以下数字和 API 是面试假设，不是实际系统或某家 PSP 的真实接口。

## 1. 先区分：商户侧和 PSP 侧

```text
顾客 -> 电商 Order / Payment Service -> 外部 PSP -> 银行 / 卡组织
                本次设计范围                 外部依赖
```

| 问题 | 电商 Payment Service | PSP / Gateway |
| --- | --- | --- |
| 调用方 | 自己的订单系统、前端、客服 | 多个商户 |
| 支付请求发给谁 | 外部 PSP | 收单行 / 其他处理方 |
| 重点 | 订单与支付同步、重复请求、接 webhook、退款和对账 | 商户接入、卡数据保护、银行适配和路由 |
| 银行响应格式 | 由 PSP 处理；我们适配 PSP API 和错误 | PSP 适配不同银行的协议和错误 |

**一条主线：** 订单确认金额 -> 用户付款 -> 创建支付尝试 -> 调 PSP -> 同步结果或等待 -> 接 webhook -> 更新订单 -> 退款 / 对账。

## 2. Clarify：先确认什么？

| 问题 | 简单英语 | 本设计假设 |
| --- | --- | --- |
| 我们是哪一侧？ | "Are we designing the merchant's payment service, using an external PSP?" | 单个电商 |
| 支付和退款范围？ | "Do we need refunds? Can customers pay again after a decline?" | 支持部分退款；明确失败后可重新支付 |
| 什么时候算付款成功？ | "Do we capture immediately, or authorize now and capture later?" | 假设 PSP 支持立即 capture；只有确认 captured 才把订单标记为 PAID |
| 流量和延迟？ | "What are the average and peak traffic? Should checkout return the result immediately?" | 数字由面试官给；正常优先同步返回，未知时异步 |
| PSP 和卡数据？ | "Does the PSP provide hosted fields, webhooks, idempotency and a status API?" | hosted fields 和 webhook 可用；幂等、查单能力与有效期需确认 |

**范围外：** 多卖家分账、自建 vault、自己对接银行、完整清结算。3DS、库存预留和订单取消只讲与支付的接口；如面试官要求，可以展开。`AUTHORIZED` 不等于 `CAPTURED`；如果业务要求先授权后发货时 capture，需要单独设计对应操作。

> "I'll design the merchant's payment service for one e-commerce business. It calls an external PSP. I'll cover checkout, order updates and refunds. I'll assume immediate capture for now. Does that match what you had in mind?"

## 3. 一边画图，一边讲架构

**怎么画：** 先画用户、Order Service、Payment Service 和 PSP；再画各自的数据库；最后加 webhook、outbox 和后台恢复。Kafka 不是第一版的必选项。

```mermaid
flowchart LR
    Customer["Customer / Browser"]

    subgraph Merchant["E-commerce"]
        API["E-commerce API"]
        Order["Order Service"]
        OrderDB[("Order DB<br/>Orders + Outbox")]
        Payment["Payment Service"]
        PaymentDB[("Payment DB<br/>Payments, Attempts, Refunds<br/>Inbox + Outbox")]
        Recovery["Recovery Worker"]
        Relay["Outbox Relay"]
        Fulfillment["Fulfillment"]
    end

    subgraph Provider["External PSP"]
        Hosted["Hosted Fields"]
        PSP["PSP API / Webhooks"]
    end

    Customer -->|"Card details"| Hosted
    Hosted -->|"Payment token"| Customer
    Customer -->|"Checkout + token"| API
    API -->|"Order"| Order
    API -->|"Payment"| Payment
    Payment -->|"Verify order + amount"| Order
    Order -->|"Read / write"| OrderDB
    Payment -->|"Read / write"| PaymentDB
    Payment -->|"Payment / refund"| PSP
    PSP -->|"Signed webhook"| Payment
    Recovery -->|"Scan pending"| PaymentDB
    Recovery -->|"Check status"| PSP
    PaymentDB -->|"Outbox event"| Relay
    Relay -->|"Payment / refund result"| Order
    OrderDB -->|"Fulfillment outbox event"| Fulfillment
```

- **Order Service**：创建订单，提供可信的金额、币种和订单状态；接收支付结果后更新订单。
- **Payment Service**：管理支付尝试、退款、PSP 适配和 webhook；不信任浏览器传来的价格。
- **PSP**：处理卡数据、与下游银行交互，并按其 API 返回结果或发 webhook。
- **各自的 DB**：服务可以有各自事务，不能假设跨两个 DB 和 PSP 是一个事务。通过 outbox、去重和恢复推进。

图是逻辑关系，不表示所有箭头都同步发生。顾客通过 PSP 的 hosted fields 输入卡资料，电商服务收到 token，不保存 PAN 或 CVV；仍需按实际集成和数据流评估 PCI 范围。

> "The customer enters card details in the PSP's hosted fields, so our payment service receives a token, not the card number. The order service owns the order and amount. The payment service calls the PSP and keeps track of payment attempts and refunds. We use events to update the order after a payment result."

## 4. API、数据和状态

以下是**我们自己的示例 API**，不是 PSP 的真实接口：

```text
POST /orders/{order_id}/payments        Idempotency-Key: <key>
{ "payment_token": "tok_..." }
GET  /orders/{order_id}/payments/{payment_id}
POST /orders/{order_id}/refunds         Idempotency-Key: <refund-key>
{ "amount": 300 }
POST /webhooks/psp                      PSP 调用；验签后持久化事件
```

`amount` 和 `currency` 从 Order Service 的可信订单快照获取，而不是由浏览器决定；金额用最小货币单位的整数加币种。客户查询支付时检查订单归属；退款接口只授权给允许退款的角色或内部服务。

| 数据 | 主要字段 | 为什么 |
| --- | --- | --- |
| `orders`（Order DB） | `order_id`, `customer_id`, `amount`, `currency`, `status`, `version` | 订单和价格由订单系统负责 |
| `payments`（Payment DB） | `payment_id`, `order_id`, `amount`, `currency`, `status`, `captured_amount`, `refunded_amount`, `refund_pending_amount` | 保存当前支付结果和退款额度 |
| `payment_attempts` | `attempt_id`, `payment_id`, `client_key`, `request_hash`, `psp_key`, `psp_reference`, `status` | 一个订单可在明确失败后有多次尝试；每次尝试有自己的 PSP 幂等标识 |
| `refunds` | `refund_id`, `payment_id`, `amount`, `key`, `psp_key`, `status` | 退款独立幂等和恢复 |
| `webhook_inbox` / `outbox` | PSP 事件 ID、原始事件或所需安全字段、处理状态 / 内部事件 ID、投递状态 | 可靠接收 PSP 通知、可靠通知订单系统；事件中不放不必要的敏感数据 |

**简化状态：**

```text
支付尝试：PROCESSING -> CAPTURED
                    -> DECLINED（明确失败，可创建新尝试）
                    -> UNKNOWN（保持等待，不新建尝试）

订单：    AWAITING_PAYMENT -> PAID -> FULFILLING
                           -> CANCEL_REQUESTED / CANCELLED（按下方规则）
```

如果 PSP 要求 3DS，可增加 `REQUIRES_ACTION`，把 PSP 需要的安全交互信息返回给前端；用户完成验证后仍以 PSP 最终结果为准。退款有独立状态，不把订单的 PAID 直接当作退款成功。

## 5. 正常结账：从用户点击到订单付款

1. **创建订单**：Order Service 根据商品、优惠、税和配送费计算并保存金额；按业务规则冻结本次支付使用的金额和币种。顾客在 PSP hosted fields 输入卡资料，得到 token。
2. **创建支付尝试**：Payment Service 验证顾客与订单归属、订单可支付状态和服务端金额。在短事务中保存支付尝试和稳定的 PSP 幂等标识，再调用 PSP；不在数据库事务里等待网络。
3. **调用 PSP**：带 PSP 支持的幂等键，并携带我们自己的 `attempt_id` 作为商户引用或 metadata，方便 webhook 早到时关联。假设 PSP 支持立即 capture；具体字段和保证要按 PSP API 确认。
4. **明确结果**：确认 captured 后，在 Payment DB 事务内更新支付并写 `PaymentCaptured` outbox 事件。明确 declined 则记录失败；只有确定这次没有成功，才允许顾客换卡、新建尝试。
5. **更新订单**：relay 将内部事件交给 Order Service；订单服务去重、条件更新订单，在自己的数据库事务里保存结果和后续 fulfillment 事件。只有符合订单状态和金额规则时才变为 PAID 并触发履约。
6. **响应顾客**：同步有明确结果就返回；PSP 结果未知时返回 `202` 和 payment ID，页面显示处理中，通过 GET 查询或等待后端通知，不能告诉顾客“付款失败”。

> "The order service creates the order and owns the amount. We save a payment attempt before calling the PSP. If the PSP confirms capture, we save the result and an outbox event. The order service handles the event and marks the order paid. If the result is unknown, we show pending and check it later."

## 6. Deep dive：重复点击、超时和 webhook

**A. 双击或刷新怎么防重复扣款？**

- 客户请求带 `Idempotency-Key`；在约定的作用范围内用数据库唯一约束和规范化请求指纹，同 key 同请求返回已有结果或处理中；同 key 不同请求返回冲突。
- **只有 key 不够**：用户可能每次刷新生成新 key。还要在数据库事务中保证**同一订单最多一个仍可能成功的支付尝试**；已经 captured 的订单不能再发起新的支付。可以对 `payments.order_id` 设唯一约束，在该 payment 行上用锁或条件更新检查已付款状态并领取 active attempt。并发不同 key 时，后来的请求返回已有尝试或冲突，不再调用 PSP。
- PSP 调用用持久化的同一个 `psp_key`；本地幂等只能防我们重复创建，是否防 PSP 重复处理取决于 PSP 对该键的范围和有效期。超时后不能换新键盲目再扣。

> "The idempotency key handles retries of the same request. But the customer may send a new key after a refresh. So I also allow only one active payment attempt for the order. I use the same PSP key for safe retries, if the PSP supports it."

**B. PSP 超时怎么办？**

- PSP 可能已经处理；尝试保持 UNKNOWN，对顾客返回 `202` 和 payment ID。不要创建新的支付尝试，也不要换另一家 PSP 重发。
- Worker 按下次检查时间分批领取未完成尝试，用保存的 PSP 引用查单；如果 webhook 已给出明确结果，条件更新防止重复完成。同步请求、worker 和 webhook 都可能并发，完成状态和内部事件需要在短事务中一起处理。
- 例如每 5 秒扫描一批 `next_check_at` 已到且 lease 已到期的记录，领取后在事务外查询；仍未知就退避并设置下次检查时间。时间只是示例，lease 可能过期，不能靠它保证 PSP 不会重复处理。
- PSP 只有在**明确保证幂等**且仍在其有效期内，才可按其规则用同一个键重试；查询暂时“找不到”不一定证明没处理。如果无法确认，就继续等待、对账或人工介入。超时和处理任务进死信不等于支付失败。

**C. Webhook 重复、先到或乱序怎么办？**

1. 在验证签名之前不信任事件；按 PSP 协议用**原始请求体**验签、验证时间戳和账户信息。
2. 在 Payment DB 持久化 inbox 事件并以 `(psp_account, event_id)` 去重；**持久化成功后才返回 2xx**。持久化失败则返回非 2xx，让 PSP 按其策略重试。
3. Worker 异步处理 inbox。PSP 的 webhook 可能在同步响应之前到达：使用预先写入 PSP 的商户引用 `attempt_id` 关联，不能只依赖同步响应里才拿到的 PSP ID。暂时无法匹配的事件保留并告警、重试，不能直接丢弃。
4. 按操作类型和允许的状态转换条件更新，同一事务记录处理结果并按需写 outbox。重复事件不能再次发货或重复累计退款。事件可能乱序；如果无法判断哪个结果较新，就查 PSP 权威状态或等待对账，不要只按事件到达时间覆盖。
5. 商户侧的 Payment DB 是我们对订单服务暴露的支付状态；**PSP 的交易状态是外部资金结果的依据**。两者不一致时，通过查单和对账解决；不能因收到单个通知就假设所有系统都已一致。

> "I verify the webhook signature and save the event before returning 2xx. Then a worker processes it. I deduplicate by event id and check the allowed state transition. A webhook can arrive before the API response, so I send our attempt id to the PSP and use it to find the payment."

## 7. Deep dive：订单取消、库存和退款

**订单取消和支付成功同时到：**

- Order Service 用版本或条件更新处理 `AWAITING_PAYMENT` 与取消的竞争；事件可能重复，处理必须幂等。不能靠“先收到哪个消息”假装另一个结果不存在。
- PSP 结果仍未知时，可记录 `CANCEL_REQUESTED` 并向顾客说明处理中；是否继续保留库存由订单业务和库存超时策略决定。
- 如果订单已取消或库存已释放，随后才确认 capture：**不能发货、也不能丢掉这笔付款**。按业务发起幂等退款或转人工处理，直到资金和订单一致；保留记录并告警。退款结果未知时继续恢复，不假装已经退钱。

**并发部分退款：**

1. 检查退款权限、币种、订单和 payment；每个退款有独立幂等键及 PSP 操作标识。
2. 在 Payment DB 的短事务中，检查并**预留退款金额**，同时创建 PENDING refund：
   `refunded_amount + refund_pending_amount + requested_amount <= captured_amount`。用行锁或条件更新保证不同退款并发时不会超额。
3. 提交后调用 PSP；明确成功时在事务内把预留转成已退款并写内部事件，明确拒绝时释放预留。超时保持预留，worker 查询；不能因为超时立刻释放再退一次。
4. Order Service 幂等处理退款事件，更新订单显示；PSP 退款回调也需要签名验证、去重及乱序处理。

> "For a refund, I first reserve the amount and create a pending refund in one transaction. Then I call the PSP outside the transaction. If it succeeds, I update the refunded amount. If it times out, I keep the amount reserved and check the PSP later. This stops two partial refunds from exceeding the captured amount."

## 8. 可靠性、安全和扩容

| 主题 | 本设计 | 取舍 |
| --- | --- | --- |
| 同步 + 异步 | 正常支付同步返回；超时显示处理中，worker 和 webhook 恢复 | 正常体验好，但 PSP 慢时占用连接或线程；需要超时和隔离 |
| PSP 保护 | 超时、有限重试、退避、独立连接池、熔断；仅在确认安全时重试 | 减少故障扩散，但熔断时部分请求需等待或失败 |
| Outbox / Inbox | 本地事务分别保存业务状态和待发事件 / 已接收事件，消费者持久化去重 | 避免数据库和消息的双写缺口；会有重复和处理延迟 |
| 对账 | 定期比较 PSP 交易/退款记录与本地记录，核对引用、金额、币种和状态；不匹配告警并调查 | 发现遗漏或长期未知，但不是即时解决，也不能保证 PSP 一定提供及时数据 |
| 安全 | TLS；PSP 密钥放 secret manager；验签、权限校验；不记录 PAN/CVV/token 等敏感内容 | hosted fields 可缩小卡数据接触范围，但不等于无需 PCI 评估 |
| 扩容 | Payment Service 无状态；索引、短事务、worker 批量处理；必要时才考虑队列和分片 | 异步系统更复杂；读模型可能滞后，不作为资金决策的唯一依据 |

重点指标：PSP 成功率和延迟、最老 UNKNOWN 支付、webhook 验签/处理失败、outbox 积压、退款 pending 时长、对账差异。长期未解决的支付和退款需要告警及人工处理。

## 9. 1–2 分钟英文口述：把整个设计串起来

> "First, I'll confirm the scope. We are building a payment service for one e-commerce business, and we use an external PSP. I'll cover checkout, order updates and refunds. I'll assume the PSP captures the payment immediately."
>
> "The customer enters card details in the PSP's hosted fields. Our order service creates the order and owns the amount. The customer sends a payment token to our payment service. We save a payment attempt before calling the PSP."
>
> "We use an idempotency key for retries, and we allow only one active payment attempt for an order. We also send a stable key and our attempt id to the PSP. If the PSP confirms capture, we save the payment result and an outbox event in one transaction. The order service handles the event and marks the order paid."
>
> "If the PSP times out, we don't know the result. We keep the payment pending and return 202. A worker checks the PSP later. We also receive webhooks, verify the signature, save and deduplicate the event, and update the payment."
>
> "For refunds, we reserve the amount before calling the PSP. If the result is unknown, we keep it reserved until we can confirm it. We also reconcile our records with the PSP and alert on differences."
>
> "That's the main flow. Would you like me to go deeper into retries, webhooks, or refunds?"

## 10. 面试官追问：短句回答

**Q1. 为什么 PSP 已经有幂等，还要自己做？**

> "The PSP key protects the call to the PSP, if the PSP supports it. Our own key protects our API and payment records. We also need to stop a customer from creating a second active attempt with a different key."

**Q2. Webhook 先于同步响应到达怎么办？**

> "I save our attempt id before calling the PSP and send it as a reference. When the webhook arrives, I use that reference to find the attempt. If I cannot match it yet, I keep the event and retry. I don't drop it."

**Q3. 收到 webhook 后什么时候返回 2xx？**

> "I first verify the signature and save the event. Then I return 2xx and process it asynchronously. If I cannot save it, I return an error so the PSP can retry."

**Q4. 订单已取消，但 PSP 后来确认支付成功？**

> "I don't ship the order, but I also don't ignore the payment. I record the success and start a refund, or send it for manual review. If the refund result is unknown, I keep checking it."

**Q5. 怎么知道订单真的可以发货？**

> "The order service verifies the payment event and updates the order with a conditional write. In this design, we only mark it paid after capture is confirmed. Fulfillment starts from an event saved with that order update."

**Q6. PSP 一直没有结果怎么办？**

> "I keep the payment pending and alert on how long it has been pending. I query the PSP when possible and compare our records with the PSP report. If we still cannot confirm the result, someone needs to investigate."

**结束语：**

> "The main difference from a PSP design is that we call a PSP instead of banks. Our focus is keeping the order and payment in sync, and making retries, webhooks and refunds safe."

**最后如果有时间，可以问面试官：**

> "Which part of this design would you explore further?"
>
> "What are the most common problems when integrating with a payment provider?"
