# Payment Gateway：90 分钟面试高频问答

**用法：** 先记中文关键词，再用自己的话讲英文。每题按 **Conclusion → Reason → Failure / Trade-off** 组织；不要把所有问题一次性讲完，让面试官选择深入的方向。

**设计基线：** 我们站在 PSP / Payment Gateway 一侧，为多个商户处理卡支付。先讲授权主流程，再按面试官要求扩展 capture、refund、ledger 和多区域。银行、收单机构和卡组织的实际连接方式及能力需要确认；不假设一定直接连接每个银行。

完整设计和图见 [payment-gateway-card-vault-design.md](payment-gateway-card-vault-design.md)。

## 0. 90 分钟怎么推进

| 时间 | 目标 |
| --- | --- |
| 0–10 分钟 | Clarify：角色、支付操作、流量、延迟、银行能力 |
| 10–25 分钟 | 画高层架构，走一笔正常授权，写基本 API 和状态 |
| 25–70 分钟 | 根据面试官兴趣深入幂等、恢复、Vault、银行接入和支付生命周期 |
| 70–85 分钟 | 扩展性、多租户、多区域和取舍 |
| 85–90 分钟 | 总结并提问 |

时间只是示例。面试官打断时先回答问题；不要为了讲完准备的内容而忽略追问。

**先练这 10 题：** 2、4、5、7、9、12、16、20、24、27。熟悉后再练其他题和追问。

## 1. 开场与正常流程

### Q1. What would you clarify before designing the gateway?

**关键词：** 角色、范围、规模、卡数据、银行能力。

> First, I would confirm that we are building a gateway for multiple merchants, not a payment service for one merchant. I would ask which operations are in scope: authorization only, or also capture and refunds.
>
> I would also ask about expected traffic, latency and availability. For card data, I would check whether customers use our hosted fields and whether merchants need to save cards. Finally, I would ask what our banking partners support, especially idempotency and status lookup.

### Q2. Walk me through a normal payment.

**关键词：** 收卡 → token → 商户请求 → PENDING → 风控 → 银行 → 状态。

> The customer enters card details through our hosted fields. The card vault protects the card data and returns a token. The merchant then sends the token, amount and idempotency key to our payment API.
>
> We authenticate the merchant, validate the request and save a pending payment before calling an external partner. After a risk check, we choose a suitable bank or acquirer and call it through an adapter.
>
> If we receive a clear authorization result, we update the payment and return it to the merchant. We can also save an outbox event in the same transaction and notify the merchant asynchronously.

### Q3. What API and payment data would you start with?

**关键词：** 创建、查询、商户范围、支付状态。

> I would start with `POST /payments` to create a payment and `GET /payments/{id}` to check its status. The create request includes an idempotency key, a card token, amount and currency.
>
> In the payment database, I would save the merchant ID, payment ID, key, request details, status and the selected bank. I would also save the references and recovery information needed to check an unfinished operation.
>
> The merchant ID comes from authentication. Every lookup must check that the payment belongs to that merchant.

## 2. Idempotency 与并发

### Q4. How do you prevent a merchant retry from creating a duplicate payment?

**关键词：** merchant ID + key 唯一约束；相同 key、不同请求返回冲突。

> I would ask the merchant to send an idempotency key. We save it with the merchant ID and use a database unique constraint, so two requests with the same merchant and key cannot create two payments.
>
> If the request is a retry with the same details, we return the existing result or its current status. If the same key is used with different details, we return a conflict.
>
> This protects our API. It does not by itself guarantee that the bank will process an external request only once.

### Q5. What happens when two requests with the same key arrive at the same time?

**关键词：** 数据库原子插入；不能先查再插。

> Both requests try to create the payment, but the unique constraint allows only one to succeed. The other request reads the existing payment and returns its result, or a pending response if it is still processing.
>
> I would not rely on checking first and then inserting, because both requests might find no record at the same time. The key is scoped to the merchant, so different merchants can use the same key.

### Q6. What is a request fingerprint, and do we need one?

**关键词：** 同一个 key 的请求内容是否一致；比较字段或规范化后 hash。

> A fingerprint helps us check whether a retry has the same important request details. For example, the same key should not be reused with a different amount or currency.
>
> We can compare the saved fields directly, or hash a normalized representation of them. I would not hash raw JSON bytes, because field order or formatting can differ without changing the request.
>
> The fingerprint is not the duplicate-prevention mechanism; the unique constraint on the key is.

### Q7. How do you handle the race between a worker and a webhook?

**关键词：** 条件更新；状态和后续本地写入同事务；冲突不静默忽略。

> Both the worker and the webhook handler may receive a result for the same operation. They use a conditional update so only a valid transition can succeed.
>
> The successful handler updates the operation and related payment state in the same local transaction. If a financial journal or outbox event is required, we protect it with an appropriate unique constraint as well.
>
> If the update affects no rows, we read the current state. It may be a duplicate, an old event, or a conflicting result that needs investigation.

### Q8. When would you use conditional updates versus version-based CAS?

**关键词：** 条件状态流转；版本保护之前读取的多个字段。

> For a simple state transition, a conditional update is often enough. For example, we only change an operation to successful when its current state is pending or unknown.
>
> If my decision depends on several values I read earlier, I can use a version number. I update only if the version is unchanged; otherwise, I reload the record and decide again.
>
> Both approaches control our local database. Neither one alone prevents a bank from processing duplicate external requests.

## 3. 银行超时与恢复

### Q9. What if the bank times out?

**关键词：** UNKNOWN，不是失败；查原银行；202。

> A timeout does not mean the bank rejected the payment. The bank may have processed it, but we may have lost the response.
>
> I keep the operation pending or unknown and return a pending response to the merchant. A recovery worker checks the original bank using a reference that the bank supports.
>
> If we cannot confirm the result, we continue checking, use reconciliation or ask for manual review. The trade-off is that the payment may remain pending longer.

### Q10. What if the bank says “not found”?

**关键词：** 查询可能延迟；不存在不等于请求未处理。

> I would not immediately treat “not found” as a failure. The bank’s query results may be delayed, or the original request may still be in flight.
>
> I would check the bank’s API contract and continue recovery. If the bank guarantees idempotency for the same operation and the key is still valid, we can consider retrying according to that contract.
>
> Otherwise, we keep the result unknown until we have enough evidence or involve reconciliation and manual review.

### Q11. What if our service crashes before or after the bank call?

**关键词：** 调用前落库；PENDING 不证明请求未发送。

> We save the payment operation and its request key before calling the bank, and we call the bank outside the database transaction.
>
> If the service crashes, another worker can find the unfinished operation. But a pending record alone does not tell us whether the bank received the request, because the crash may have happened before or after sending it.
>
> The worker checks the original bank or safely retries under the bank’s idempotency rules. If we cannot prove what happened, we keep the operation unresolved.

### Q12. Can we switch to another bank when the first one times out?

**关键词：** 新请求可以路由；旧请求未知时不能盲目 failover。

> If the first bank times out, it may already have processed the payment. Sending the same operation to another bank could cause a duplicate.
>
> If a circuit breaker opens, I can route new eligible payments to a healthy bank. For the existing payment, I first check the original bank.
>
> I only switch the existing operation if I can establish that the first bank cannot process it, including any delayed request that might still be in flight.

### Q13. How do you tell retryable, non-retryable and unknown errors apart?

**关键词：** 明确拒绝 vs 可安全重试 vs 结果未知。

> A clear business decline, such as a declined authorization, is not something we should blindly retry. Invalid input should also be corrected before sending it again.
>
> Some temporary errors are retryable, but only when the partner contract tells us the operation can be safely retried. A timeout, connection loss or some server errors may leave the result unknown.
>
> For an unknown result, I check the original operation first. The exact mapping depends on the bank’s protocol, not just the HTTP status code.

## 4. 授权与支付生命周期

### Q14. What is the difference between authorization and capture?

**关键词：** 授权通常预留；capture 请求收款；settlement 是下一阶段。

> Authorization checks whether a payment can be approved and usually reserves the funds. Capture is a separate operation that requests the funds.
>
> I store authorization and capture as separate operations, each with its own status, partner reference and idempotency key. A retry of one operation must reuse that operation’s key.
>
> An approved authorization is not a successful capture, and a successful capture does not mean settlement is complete.

### Q15. What if capture and void arrive at the same time?

**关键词：** 原子检查并预留；短事务；未知时保留预留。

> First, I check the authorization status and available amount in a short database transaction. A capture reserves the amount and creates a pending operation in that transaction.
>
> A concurrent void checks the same state and reservation. If the operations conflict, only one is allowed to proceed under our business rules; the other gets a conflict or reloads the latest state.
>
> We call the bank after committing. If the result is unknown, we keep the reservation until the operation is resolved.

### Q16. How do you prevent duplicate or excessive partial refunds?

**关键词：** refund key；已退 + 待退不能超过已 capture。

> Each refund request has its own idempotency key. If the same refund is retried, we return the existing refund operation instead of creating another one.
>
> For different refunds arriving concurrently, we check and reserve the amount in a short transaction. The total of completed and pending refunds must not exceed the captured amount.
>
> If the bank clearly rejects a refund, we can release its reservation. If the result is unknown, we keep it reserved and recover the original operation.

### Q17. How do you connect authorization to capture?

**关键词：** 保存授权结果和 capture 待执行工作；capture 独立 key。

> If the product requires automatic capture, I save the authorization result and durable capture work in the same local transaction before starting the capture call. The capture operation has its own ID and idempotency key, and it refers to the original authorization.
>
> The normal request can start capture after the local transaction commits. If the process crashes, a worker can find the saved work and continue.
>
> The authorization reference links the operations; it is not automatically the capture idempotency key. The exact fields depend on the partner’s API.

## 5. Card Vault、安全和风控

### Q18. How do you protect card data?

**关键词：** hosted fields、tokenization、Vault、最小权限。

> I would use hosted fields so the customer sends card details directly to our card vault. The vault protects the data and returns a token; the merchant and core payment service use the token rather than the full card number.
>
> When a bank call requires card data, only an authorized component can request it from the vault. We encrypt sensitive data, restrict and audit access, and do not put card data in logs.
>
> We do not retain CVV after authorization. This design can reduce the number of systems handling card data, but the actual PCI scope still depends on the implementation and assessment.

### Q19. What if the vault is slow or unavailable?

**关键词：** 不绕过；隔离资源；已接收支付可恢复。

> The vault is on the critical path, so I would use timeouts, isolated resources and monitoring. If it is unavailable, we do not bypass it or send card data through an unapproved path.
>
> If we have safely saved the payment, it can remain pending and resume the appropriate step later. If we cannot safely accept the request, we should return an error rather than pretend it was accepted.
>
> The trade-off is that a vault outage can affect payment availability, but we preserve the security boundary.

### Q20. What if the risk service is down?

**关键词：** 明确 fail-open / fail-closed；按风险政策；告警。

> I would not choose one policy for every merchant without discussing the business and compliance requirements. For some low-risk traffic, we may use limited fallback rules and mark the payment as unscored. For higher-risk traffic, we may need to reject or pause the payment.
>
> In either case, I would use a short timeout, save the risk decision or fallback outcome, and alert on the outage. The trade-off is between payment availability and fraud exposure.
>
> A retry should not silently bypass a previously recorded risk decision.

### Q21. How do you authenticate merchants and protect their data?

**关键词：** 认证确定 merchant ID；每次访问做授权。

> We authenticate the merchant using an API credential and derive the merchant ID from that authenticated identity, not from the request body.
>
> Every payment lookup and operation checks that the resource belongs to the merchant. Tokens and idempotency keys are also scoped to the correct merchant.
>
> Internally, services should have only the permissions they need. We keep credentials in a secret store and never include them in logs.

## 6. Bank Adapter、路由和隔离

### Q22. How would you design the bank adapter?

**关键词：** 统一接口；协议转换；能力因渠道而异。

> Different banks or acquirers may use different protocols, request fields and error codes. I would put these differences behind adapters, so the payment service uses a common interface for operations such as authorization, capture and status lookup.
>
> Each adapter translates requests and maps responses into our common results. It also needs to reflect what the partner actually supports, including idempotency, lookup and any key expiry.
>
> The payment service owns the payment state; the adapter should not independently maintain a competing payment status.

### Q23. How do you choose a bank and isolate failures?

**关键词：** 商户配置、币种、能力、可用性；独立资源。

> I would choose an eligible bank or acquirer using the merchant’s configuration, payment method, currency and the partner’s availability. Before calling it, we save the selected partner and the request reference or key supported by that partner, so recovery knows where to look.
>
> Each partner has its own timeout, connection pool, rate limit and circuit breaker. This helps prevent one slow partner from consuming resources needed by others.
>
> Routing rules can evolve using cost or success-rate data, but we must not switch an operation whose result is still unknown.

### Q24. How do you handle merchants with very different traffic?

**关键词：** 商户身份和数据隔离；限流、配额和热点。

> I would isolate merchants in both data and traffic. Every request is authenticated, and all payment access is checked against the merchant identity.
>
> For traffic, I would start with per-merchant rate limits and resource quotas, including reasonable burst capacity. That helps prevent a large merchant from overwhelming the shared system.
>
> I would monitor latency, errors and throughput by merchant. If a merchant is exceptionally large, dedicated resources may help, but they add cost and operational complexity.

## 7. Webhook、Outbox 和异步处理

### Q25. How do you reliably notify merchants?

**关键词：** 状态与 outbox 同事务；签名；重试和去重。

> When we confirm a payment result, we update the payment and save an outbox event in the same local transaction. A worker then sends a signed webhook to the merchant.
>
> If delivery fails, the worker retries with backoff. Delivery may happen more than once, so the event has a stable ID and the merchant should process it idempotently.
>
> We monitor failed deliveries and provide a way to investigate or replay them. The merchant can also query the payment status.

### Q26. Do we need Kafka? What happens to failed events?

**关键词：** 简单先行；多消费者时扩展；DLQ 不是删除。

> I would start with a worker reading the outbox if that meets the throughput and delivery requirements. If several services need the event, or we need stronger decoupling, we can publish it to Kafka.
>
> Kafka does not remove the need for idempotent consumers or recovery. We still need to monitor lag, retries and events that repeatedly fail.
>
> A dead-letter queue can keep problematic events for investigation and replay. It is not a place to silently discard financial events.

## 8. Ledger、对账和资金

### Q27. Why do we need a ledger if we already have a payment table?

**关键词：** 状态与资金记录职责不同；复式记账。

> A payment table tells us the current lifecycle state, such as authorized or captured. A ledger records confirmed financial changes in a way that can be audited.
>
> For double-entry accounting, each journal contains balanced debit and credit entries. The exact accounts and when we record them depend on the financial product and accounting rules.
>
> If the ledger is in the same database, we can update payment state and the journal in one local transaction. If it is a separate service, we can use an outbox and idempotent processing, accepting temporary inconsistency.

### Q28. How does reconciliation work?

**关键词：** 对比外部记录；区分延迟与差异；调查修复。

> Reconciliation compares our payment and ledger records with the available records from the bank or acquirer, using references, amounts, currencies and operation types.
>
> First, we distinguish records that are simply delayed from real differences. For a mismatch, we check the original operation, alert the right team and decide how to correct it.
>
> The source and timing of partner reports vary. Reconciliation helps us find discrepancies, but it does not replace safe retries or automatically resolve every problem.

## 9. 扩展性、多区域和运维

### Q29. How would you scale the payment database?

**关键词：** 先测瓶颈；短事务和索引；分片和幂等一起设计。

> I would first measure the bottleneck, add the right indexes, keep transactions short and separate suitable read workloads. I would not assume we need sharding before checking traffic, data growth and retention.
>
> If we need sharding, retries with the same merchant and idempotency key must reach the same shard, where the unique constraint can work. Later operations must also be able to find the original payment.
>
> Distributing a large merchant’s payments can reduce hotspots, but merchant-wide queries may become harder. A separate read store can help, with the trade-off that it may be behind.

### Q30. How would you handle a regional outage?

**关键词：** 每笔支付一个主写区域；安全切换；外部请求不能靠 DB fencing 撤回。

> I would first confirm the recovery objectives and data residency requirements. For a payment, I want one region to own writes at a time; a new region must not take over while the old one can still write.
>
> During failover, we need coordination and fencing, and we must understand which acknowledged records are available in the new region. If we cannot safely confirm ownership or recover the operation, we pause it rather than risk a duplicate.
>
> Database fencing cannot cancel a request already sent to a bank. We still need partner idempotency, status lookup and reconciliation for external operations.

### Q31. What would you monitor, and how would you test this?

**关键词：** 状态正确性、最老 pending、渠道、告警、故障测试。

> I would monitor payment success and decline rates, latency and error rates by partner and merchant. I would also monitor the number and age of pending operations, webhook failures and recovery backlog.
>
> For testing, I would cover duplicate requests, concurrent operations, timeouts, crashes before and after the bank call, duplicate webhooks and delayed results. I would also test that one merchant cannot access another merchant’s payment.
>
> The most important thing is not only whether the service is running, but whether payments are stuck or have inconsistent outcomes.

## 10. 收尾：怎么总结

> To summarize, we designed a gateway for multiple merchants. The vault protects card data, and the payment service manages payment state and operations.
>
> We use idempotency and database constraints for merchant retries, and we save operations before calling external partners. If a result is unknown, we check the original partner instead of switching blindly.
>
> Webhooks and recovery handle asynchronous outcomes, while ledger and reconciliation help us record confirmed financial changes and find discrepancies. The main trade-off is that some payments may remain pending longer when we cannot safely confirm the result.

**练习方式：** 每次挑 3–5 题，先用中文说关键词，再用英文讲 40–60 秒。优先解释决策、原因和代价；不需要逐字背诵，也不需要假装所有银行有相同能力。
