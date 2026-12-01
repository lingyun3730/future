# Design: Payment Gateway for Thousands of Merchants（含 Card Vault 和 Risk Service，完整版）

> 题目：Design the gateway for thousands of merchants: where card data is stored, how you keep only the last four digits visible, and how a payment's status stays correct across retries.

**这是第 3 轮 system design 最可能的题。这一份文件把 Card Vault、Payment Service、Bank Adapter、Risk Service 放在一起，通篇准备。**

说明：这是通用的行业做法，不是我们公司的实际设计。面试时说 "I'd design it this way"，不要说成"我们做过"。更详细的支付流程、状态机、对账见 `payment-processor-design-prep.md`；API 校验和拆任务见 `payment-endpoint-validation.md`。

## 0. 怎么讲：一条主线，两个部分

```text
Part A 卡数据（安全）：卡号只在 vault -> 其他系统只拿 token + last4 -> 只有 Bank Adapter 能还原
Part B 支付状态（正确性）：幂等键 -> 先落库 PENDING -> 风控 -> 调银行 -> 条件更新 -> 恢复 worker -> 对账
两部分的连接点：支付请求里只有 token；风控只看脱敏特征；重试时只带 token，从不需要卡号
```

建议的讲述顺序（约 5 分钟）：Clarify（1 分钟）-> 架构总览（1 分钟）-> Part A（1.5 分钟，**只讲 §0.5 简化版**）-> Part B 含风控（1.5 分钟）-> 取舍和扩展（30 秒）-> 确认。

## 0.5 Vault 简化版（面试先讲这个，约 1 分钟；下面 §2、§3 是被追问时才用的完整版）

**一句话：卡号只存在 vault 里。其他系统只拿 token 和后四位。**

**只记 4 步：**

```text
(1) 浏览器 ──卡号──▶ Vault ──token──▶ 浏览器      收卡：卡号只走这一条路
(2) 商户服务器 ──token + 金额──▶ 我们的 Payment Service   商户只传 token
(3) Payment Service 只存 token + 后四位              我们的库里没有卡号
(4) Bank Adapter ──token──▶ Vault 换回卡号 ──▶ 银行   只有这一步能拿到卡号，用完就丢
```

**只讲 3 层保护（回答"卡号存哪、怎么只显示后四位"）：**

| 层 | 一句话 | English |
| --- | --- | --- |
| 1. 存 | 卡号加密后存在单独的 vault，密钥放在 KMS，不和数据放一起 | "Card numbers are encrypted in a separate vault, and the key lives in a key management service." |
| 2. 用 | 只有 Bank Adapter 能把 token 换回卡号，每次都记审计日志 | "Only the bank adapter can turn a token back into a card number, and every request is logged." |
| 3. 看 | 入库时后四位单独存一列，展示只读这一列；接口只返回白名单字段；日志脱敏 | "The last four digits are stored in their own column, so the rest of the system never needs the full number." |

**先不要讲（被追问再展开，细节在下面的 §3）：**
信封加密（DEK / KEK）、一次性 token 绑定支付、卡指纹、密钥轮换、vault 分片、PCI 范围。

**最容易被追问的 4 个问题，一句话答：**

| 问题 | 答案 | English（简短版） |
| --- | --- | --- |
| token 和加密有什么区别？ | token 是随机编号，和卡号没有数学关系，只能查 vault；加密的密文有密钥就能解开 | "A token is a random ID with no link to the card number, so you can only look it up in the vault. Encrypted data can be decrypted with the key." |
| token 被偷了怎么办？ | 单独没用：它绑定商户，只有 Bank Adapter 能还原，一次性 token 很快过期 | "A stolen token is not useful alone. It belongs to one merchant, only the bank adapter can turn it back into a card number, and one-time tokens expire quickly." |
| vault 挂了怎么办？ | 不绕过。未创建支付时可返回 503；已创建则保持 PENDING，由 worker 恢复，商户用同一个 key 查询或重试 | "We don't bypass it. If the payment already exists, it stays pending and a worker resumes it. The merchant uses the same key." |
| 为什么卡号不经过 Payment Service？ | 隔离卡号可以缩小 PCI 范围；具体范围还要根据连接、权限和合规评估确认 | "This reduces our PCI scope. The exact scope depends on the system and the compliance assessment." |
| BIN 是什么？ | 卡号前 6 位，表示发卡银行、卡组织、卡类型 | "The BIN is the first six digits of the card. It tells us the issuing bank and card type, so we can use it for risk checks without the full number." |
| 为什么能显示后四位？ | 信息量小，无法还原卡号，合规允许；单独一列，展示不需要解密 | "The last four digits can't rebuild the card number, and we store them in their own column, so showing them never needs decryption." |

**1 分钟英文口述：**
> "Card numbers live only in a vault. The browser sends the card number straight to the vault and gets back a token, so the merchant server never sees it. Our payment service stores only the token and the last four digits. When we call the bank, the bank adapter swaps the token for the card number, uses it once, and drops it. Only the adapter is allowed to do that, and every request is logged. The last four digits are stored in a separate column, so showing them never needs decryption. The trade-off is one extra call to the vault for each bank request."

---

## 1. Clarify 和假设

先问（至多 5 个，每个带默认假设）：

| # | 问题 | English | 默认假设 |
| --- | --- | --- | --- |
| 1 | 卡号由谁收集？商户服务器还是浏览器？ | Who sends the card data: the merchant's server or the browser? | 浏览器通过 hosted fields 直接发给 vault，商户请求里只有 token |
| 2 | 规模：峰值 TPS？ | What traffic should I plan for? | 平均几百 TPS，峰值约 1–2k（白板上写明，可调整） |
| 3 | 要支持存卡（以后再扣）吗？ | Do we need stored cards for repeat payments? | 要（订阅、复购） |
| 4 | 风控是现成的服务，还是我也要设计？ | Is there an existing risk service, or should I design it? | 现成的服务，我只设计集成方式 |
| 5 | 范围外？ | What is out of scope? | 3DS、结算、对账细节、退款先不展开，但会说明位置 |

确认句：`"I'll assume X, Y, Z, and leave 3DS and settlement out. Does that match what you had in mind?"`

**估算（说出来，不用精确）：**
- 峰值 1–2k TPS，每笔支付约 1KB，每笔至少 2 次写（插入 PENDING、更新结果）。
- 按平均 200 TPS 算，一年约 63 亿笔；假设每笔 1KB，原始数据约 6.3TB/年，还未计算索引、操作记录、副本和备份。是否分片取决于容量、保留期、访问模式和压测结果，不能仅凭估算断言单库不够。
- 每次调银行前要调一次 vault 还原，所以 vault 的请求量和调银行同量级，是**关键路径**。
- 存卡量远小于支付量，增长慢。

### 1.1 如果题目要求 Global PSP：补问范围和 NFR

这份设计默认先讲**授权**；capture、void、refund、结算和 FX 不要因为 AI 给了清单就全部默认纳入。先问面试官，这些功能需要设计到什么深度；被要求扩展生命周期时看 §4.8。

| 问题 | 面试中的假设和取舍 |
| --- | --- |
| 规模与突发 | 例如**假设**平均 2,000 TPS、峰值 20,000 TPS（10 倍）；不是实际数据。明确突发持续时间、每商户分布和读写比例，再估算容量、压测和限流 |
| 延迟 | 例如**目标**：我们的内部处理开销 p99 < 150ms，银行耗时另计；先定义计量边界和是否包括 vault、风控、数据库。数字要跟面试官确认，整体 p99 不能直接由各组件 p99 相加得到 |
| 全球可用性 | 明确区域故障时哪些请求可以继续、哪些要等待或拒绝；入口可用不代表支付已经被安全接收，返回成功或 202 前必须持久化到可恢复存储 |
| 一致性 | 支付/操作的本地状态用数据库事务和约束保证；报表、webhook 和对账可异步、最终一致。银行调用不在本地事务里，不能承诺跨银行的全局 ACID 或自动恰好一次 |
| 区域间故障 | 可按支付指定一个主写区域，切换时通过协调、租约和 fencing 等机制防止旧主继续写；若无法安全确认写入权，宁可暂时不处理该支付。数据库 fencing 无法撤回旧区域已发出的银行请求，所以银行幂等、查单或对账仍然必需。跨区复制、RPO/RTO 和数据驻留需另行确认 |
| FX | 如需 FX，先确认汇率来源、报价有效期、费用与锁价责任；记录 quote ID、币种、金额和到期时间。报价过期或结果未知时不能默认为有效；完整结算/FX 不在当前基线内 |

CAP 不要简化成“整个系统既强一致又高可用”：网络分区时，针对同一支付的写入要说明**安全性和可用性之间的取舍**；其他独立读路径可以做不同选择。

> "I'll first confirm which payment operations are in scope, the traffic and the latency target. I keep payment state consistent in the database, and use asynchronous processing for notifications and reporting. If a region fails, I won't let two regions process the same payment at the same time."

## 2. 总体架构

### 2.1 角色

```text
[Browser]          用户浏览器，页面里嵌着 vault 提供的输入框（hosted fields，iframe）
[Merchant Server]  商户后端
[API Gateway]      我们的入口：认证、限流、请求 id
[Payment Service]  核心：校验、幂等、状态机、编排。不碰卡号
[Risk Service]     风控：给每笔支付打分，决定放行、拒绝或要求额外验证
[Card Vault]       卡号保险库：加密存卡号，发 token，唯一存卡号的地方
[Bank Adapter]     调银行的适配层：向 vault 换卡号，调银行，翻译结果
[Bank]             银行 / 卡组织
[Payment DB]       支付库：支付、幂等记录、outbox（只有 token、last4、brand）
[Webhook Worker]   异步通知商户
```

### 2.2 整体框架图（先看这张，再看下面的编号说明）

**怎么读：** 方框是组件，箭头是调用方向，括号里的数字是步骤编号。**主流程按 (1)(2)(3)... 的顺序看**；(14)(15) 是异步的后台流程。

```text
  ┌─────────────┐   (1) card number + publishable key               ┌─────────────────────────┐
  │   Browser   │──────────────────────────────────────────────────▶│       Card Vault        │
  │  (iframe)   │◀──────────────────────────────────────────────────│      encrypt + KMS      │
  └─────────────┘   (2) one-time token                              │       + vault DB        │
         │                                             ┌───────────▶│                         │
         │                                             │            └─────────────────────────┘
         │ token handed to merchant page               │                       ▲
         │                                             │ (6) metadata, no PAN  │
         │                                             │                       │
         ▼                                             │                       │
  ┌─────────────┐ (3)   ┌─────────────┐ (4)   ┌─────────────────┐              │
  │  Merchant   │──────▶│ API Gateway │──────▶│ Payment Service │              │
  │   Server    │◀──────│             │◀──────│                 │              │
  └─────────────┘ (13)  └─────────────┘       └─────────────────┘              │ (9) detokenize
        ▲                                       │      │      │                │ (mTLS, audited)
        │                 (5) save, (12) update │      │      │(8) charge      │
        │                      ┌────────────────┘      │      └─────────┐      │
        │                      │                       │                │      │
        │                      │                       │ (7) risk check │      │
        │                      │                       │                │      │
        │ (14) webhook         │                       │                │      │
        │                      ▼                       ▼                ▼      │
        │               ┌─────────────┐         ┌─────────────┐     ┌─────────────────────┐ (10)    ┌───────────┐
        │               │ Payment DB  │         │Risk Service │     │    Bank Adapter     │────────▶│   Bank    │
        │               └─────────────┘         └─────────────┘     └─────────────────────┘◀────────└───────────┘
        │                 │   ▲                                           ▲                 (11)
        │                 │   │                                           │
        │   ┌─────────────┘   │                                           │
        │   │ outbox          │                                           │
        │   ▼                 │                                           │
  ┌───────────────┐           │ (15) scan PENDING                         │
  │Webhook Worker │           │                                           │
  └───────────────┘           │                                           │
                              │                                           │
                        ┌───────────────────┐ (15) ask bank with payment_id
                        │  Recovery Worker  │ ────────────────────────────┘
                        └───────────────────┘
```

**三个阶段：**
- **阶段 A：收卡（1）（2）**：卡号只走"浏览器 -> vault"这一条路。
- **阶段 B：创建支付（3）到（8）、（10）到（13）**：商户只传 token。
- **阶段 C：后台（14）（15）**：通知商户、恢复未完成的支付。

### 2.3 每个编号做了什么

| 编号 | 从 -> 到 | 传什么 | 做什么 |
| --- | --- | --- | --- |
| **(1)** | Browser -> Card Vault | 卡号 + 商户的 publishable key | 用户在 vault 提供的 iframe 里输入卡号，**直接发给 vault**。商户页面的 JS 和服务器都读不到卡号。vault 校验 Luhn，用信封加密保存，另存 last4、bin6、brand 和指纹 |
| **(2)** | Card Vault -> Browser | 一次性 token | 返回随机 token（短有效期）。页面把 token 交给商户服务器（图中 Browser 到 Merchant 的竖线） |
| **(3)** | Merchant Server -> API Gateway | `POST /v1/payments`：token、金额、币种；请求头 `Authorization`（API key）、`Idempotency-Key` | 商户发起支付，**请求里只有 token，没有卡号** |
| **(4)** | API Gateway -> Payment Service | 同上，加认证得到的 `merchant_id`、`request_id` | Gateway 用 API key 的哈希查出 `merchant_id`（认证），限流，生成 `request_id`；校验失败的请求在这里或下一步就 422 返回，不再往下走 |
| **(5)** | Payment Service -> Payment DB | 新建一条支付记录 | 先**校验请求**（收集全部错误）；再**幂等**：`INSERT` 一条 `PENDING`，唯一约束 `(merchant_id, idempotency_key)`。插入成功才继续；冲突就读已有记录，返回原结果或 202 |
| **(6)** | Payment Service -> Card Vault | `GET metadata`（内网 mTLS） | 校验 token（存在吗、属于这个商户吗、没过期吗），拿 last4、brand、bin、指纹。**没有卡号**。失败就终止，不调风控和银行 |
| **(7)** | Payment Service -> Risk Service | 脱敏特征：bin6、last4、brand、指纹、金额、IP、设备 | 风控打分。**DECLINE -> 条件更新为 DECLINED(source=RISK)，不调银行，直接到 (13)**；ALLOW -> 继续。结果存进记录（`risk_decision`），重试不重新评分。超时 -> 默认放行并标记 UNSCORED |
| **(8)** | Payment Service -> Bank Adapter | `payment_id`、token、金额、币种 | 请求去银行授权。`payment_id` 可作为银行引用；是否同时提供幂等保证取决于银行接口 |
| **(9)** | Bank Adapter -> Card Vault | token（内网 mTLS，仅 Bank Adapter 在白名单） | **detokenize：换回卡号**，写审计日志。第一次使用时把一次性 token 绑定到这个 `payment_id`。卡号只在 adapter 内存里，用完清除 |
| **(10)** | Bank Adapter -> Bank | 卡号、金额、币种、引用 = `payment_id` | 按银行的格式组装请求，带超时调用银行 |
| **(11)** | Bank -> Bank Adapter -> Payment Service | 银行的回复 | adapter 把结果翻译成 **APPROVED / DECLINED / UNKNOWN**。**超时是 UNKNOWN，不是 DECLINED** |
| **(12)** | Payment Service -> Payment DB | 条件更新 + outbox | `UPDATE ... SET status=? WHERE payment_id=? AND status='PENDING'`，**同一个事务里写一条 outbox 事件**。UNKNOWN 则保持 PENDING |
| **(13)** | Payment Service -> API Gateway -> Merchant Server | 响应 | Authorized / Declined 返回 200；Rejected 返回 422；PENDING 返回 202 |
| **(14)** | Webhook Worker -> Merchant | webhook（签名、`event_id`） | **异步**：Worker 读 outbox 里未发送的事件，POST 给商户，失败退避重试。商户用 `event_id` 去重 |
| **(15)** | Recovery Worker -> Payment DB / Bank | 扫描到期的 PENDING；按阶段恢复 | **异步**：领取到期的支付，按内部阶段恢复；银行结果未知时，向同一家银行查询，确认后条件更新状态并写 outbox，之后由 (14) 通知商户。详见 §4.6 |

**按场景走一遍：**

| 场景 | 经过的编号 |
| --- | --- |
| 收卡 | (1) -> (2) |
| 正常支付成功 | (3) -> (4) -> (5) -> (6) -> (7) -> (8) -> (9) -> (10) -> (11) -> (12) -> (13)，之后 (14) |
| 请求格式错误 | (3) -> (4) -> (5) 之前的校验 -> 422，不调任何下游 |
| 风控拒绝 | (3) -> ... -> (7) DECLINE -> (12) -> (13)，不走 (8) 到 (11) |
| 商户重复请求（同 key） | (3) -> (4) -> (5) 发现已有记录 -> 返回原结果，不走后面 |
| 银行超时 | ... -> (10) 超时 -> (11) UNKNOWN -> (12) 保持 PENDING -> (13) 返回 202；之后 (15) 确认 -> (12) -> (14) |
| 调完银行进程崩溃 | 记录是 PENDING -> (15) 恢复 -> (12) -> (14) |

### 2.4 谁能看到什么

| 角色 | 完整卡号 | token | last4 / brand / bin |
| --- | --- | --- | --- |
| Browser（输入时） | 只输入，不保存 | 是 | - |
| Merchant Server | **否** | 是 | 是 |
| API Gateway / Payment Service / Payment DB / 日志 | **否** | 是 | 是 |
| Risk Service | **否** | 是（或不需要） | 是，加卡指纹 |
| Bank Adapter | 仅调银行那一刻，用完即丢 | 是 | 是 |
| Card Vault | 是（加密保存） | 是 | 是 |

**关键决定：卡号从不经过 Payment Service 和 Risk Service。** 好处是缩小 PCI 范围；具体哪些组件仍在范围内，需按数据流、连接和权限评估。代价：每次调银行多一次 vault 调用。

## 3. Part A：卡数据怎么存、怎么保护

### 3.1 什么是 tokenization

**用一个没有意义的随机字符串代替卡号去流转，真实卡号只存在 vault。**

```text
 存：卡号 -> vault：1) Luhn 校验  2) 生成随机 token（128 位随机数）
                   3) 加密卡号后存库，连同 token、merchant_id、last4、brand
                   4) 返回 token
 用：Bank Adapter 带 token -> vault：1) 检查调用方是不是 Bank Adapter、token 是不是这个商户的
                                   2) 解密，返回卡号，写审计日志
```

| 问题 | 答案 |
| --- | --- |
| token 怎么来的 | **随机生成**，和卡号没有数学关系 |
| 能从 token 反推卡号吗 | **不能**，只能查 vault |
| 和加密有什么区别 | 密文能用密钥解开；token 只是查表的编号，没有密钥能解 |
| token 被偷了怎么办 | 单独没用：绑定商户，detokenize 只有 Bank Adapter 能调，一次性 token 有短有效期 |

**两种 token：**
- **一次性 token**：浏览器输入卡号后得到，短有效期（如 15 分钟）。
- **可重复使用的 token**：商户用 `POST /v1/cards` 换来的（存卡），绑定商户，用于订阅、复购。

### 3.2 Vault API

| 接口 | 谁调用 | 作用 | 认证 |
| --- | --- | --- | --- |
| `POST /v1/tokens` | 浏览器 hosted fields | 提交卡号，返回一次性 token | 商户的 publishable key（只能建 token，不能扣款） |
| `POST /v1/cards` | 商户服务器 | 把一次性 token 换成可重复使用的 card token | 商户 secret key |
| `GET /internal/cards/{token}/metadata` | **Payment Service、Risk Service** | 返回 last4、brand、bin、expiry、商户归属、指纹。**没有卡号** | 内网 mTLS + 服务白名单 |
| `POST /internal/detokenize` | **只有 Bank Adapter** | token 换卡号 | 内网 mTLS + 服务身份白名单，不对外暴露 |
| `DELETE /v1/cards/{id}` | 商户或合规流程 | 删除卡 | 商户 secret key |

要点：
- **metadata 接口是集成的关键**：Payment Service 要校验 token（存在吗、属于这个商户吗、没过期吗）、要拿 last4 展示、要给风控脱敏特征，都靠它，从不需要卡号。
- detokenize 是内部接口，不进 API Gateway，不接受外部流量。
- **一次性 token 绑定到支付**：第一次使用时，vault 用条件更新把 token 绑到这个 `payment_id`（`WHERE bound_payment_id IS NULL`）。同一个支付后续（超时重试、恢复）可以再次还原；**别的支付不能用这个 token**。这样防止 token 被重复使用，又不影响重试。
- tokenize 接口按 IP 和商户限流，防止被拿来"试卡"（card testing）。

### 3.3 数据模型（vault 自己的库，独立账号、独立网络、独立凭证）

`card_vault`

| 字段 | 说明 |
| --- | --- |
| `card_id` (PK) | token 本身，**随机生成**，不能从卡号推算 |
| `merchant_id` | 归属商户，所有查询都带它 |
| `pan_ciphertext` | 卡号加密后的结果（和有效期一起放在加密载荷里） |
| `dek_wrapped` | 数据密钥（DEK），被 KMS 里的主密钥（KEK）加密后的结果 |
| `key_version` | 用的哪一版 KEK，轮换时用 |
| `pan_fingerprint` | `HMAC(密钥, 卡号)`：识别同一张卡、去重、风控速度检查；不是明文，也不是后四位 |
| `last4`, `bin6`, `brand` | **展示和风控用，单独一列，不加密**（低敏感） |
| `bound_payment_id` | 一次性 token 绑定的支付（见 3.2） |
| `status` | ACTIVE / DELETED |
| `created_at`, `expires_at` | |

不存：**CVV 授权后不存**（PCI 不允许）。CVV 只在内存里短暂存在，授权用完即丢。

### 3.4 加密方式（Envelope Encryption）

```text
存：1. 随机生成 DEK
    2. 用 DEK 以 AES-256-GCM 加密（卡号 + 有效期），AAD = card_id + merchant_id
    3. 用 KMS 的 KEK 加密 DEK -> dek_wrapped
    4. 存 pan_ciphertext、dek_wrapped、key_version
取：1. 向 KMS 请求解开 dek_wrapped（KEK 不离开 KMS/HSM）
    2. 用 DEK 解密 pan_ciphertext
    3. 用完立即清除内存
```

为什么这样做：
- **KEK 不落地**：数据库被拖库，没有 KMS 权限也解不开。
- **AAD 绑定 card_id**：防止有人把一条密文复制到另一条记录上。
- **轮换简单**：换 KEK 只需重新加密 DEK，不用重新加密所有卡号。

取舍：每次还原多一次 KMS 调用（延迟、依赖 KMS 可用性）。

### 3.5 怎么只显示后四位（题目第二问的完整答案）

三层保护，缺一不可：

| 层 | 做法 |
| --- | --- |
| **数据层** | 入库时把 `last4`、`bin6`、`brand` 拆成**单独的列**。展示时只读这几列，**永远不解密卡号**。Payment DB 里也只有 `card_token`、`card_last4`、`card_brand` |
| **接口层** | 响应用白名单 DTO，只放 token、last4、brand、expiry，卡号字段根本不在返回对象里 |
| **日志和代码层** | 卡号有专门类型，`toString` 永远脱敏；日志过滤器匹配 13–19 位且通过 Luhn 的数字替换成 `****`；定期扫描日志和备份 |

```java
// 卡号用专门的类型包起来，toString 永远是脱敏的
public final class CardNumber {
    private final char[] value;
    public CardNumber(String pan) { /* Luhn 校验，失败就拒绝 */ this.value = pan.toCharArray(); }
    public String last4() { return new String(value, value.length - 4, 4); }
    @Override public String toString() { return "****" + last4(); }
    // 不提供 getter 返回完整卡号；还原只在 Bank Adapter 调银行的那一行
}
```

为什么后四位可以显示：信息量小，无法还原卡号，PCI 允许显示前 6 位加后 4 位。

> "At tokenization time we store the last four digits, brand and BIN in separate columns. The rest of the system reads only those, so it never needs the full number. Logs go through a masking filter, and the card number has its own type that always prints as masked."

### 3.6 谁能还原卡号，以及审计

- 只有 **Bank Adapter** 能调 detokenize，通过 mTLS 和服务身份白名单。
- 每次 detokenize 记审计日志：谁、哪张卡、为什么（payment id）、什么时候。**日志里不含卡号**。
- 没有人工解密接口。排查问题用 token 和 last4。
- 监控：detokenize 的次数、被拒绝次数、陌生服务的请求，异常就告警。

### 3.7 PCI 范围（一句话）

hosted fields + token 可以减少接触卡数据的组件、缩小合规范围，但**不是说只有接触卡号的组件才可能在范围内**。商户页面及能连接或影响卡数据环境的系统是否纳入，需要依据实际数据流、访问和 PCI 评估确认。

### 3.8 Vault 的可用性、轮换和删除

- vault 在**关键路径**：服务无状态、多副本、多可用区；数据库主从，按 `card_id` 分片；**不缓存完整卡号**（可缓存 metadata）。
- vault 或 KMS 不可用：**不绕过**。尚未创建支付时可返回 503；已创建支付则保持 PENDING，由 worker 从相应阶段恢复，商户用同一个幂等键重试或查询已有支付。
- **轮换**：KEK 定期轮换，新卡用新版本，旧数据后台重新加密 DEK（`key_version` 标记进度）。
- **删除**：商户要求删卡或卡过期，删密文并作废 token；保留合规要求的交易元数据（token、last4、金额），不含卡号。

## 4. Part B：支付流程和状态正确性

### 4.1 API

```text
POST /v1/payments        Idempotency-Key: <商户生成的唯一值>
{ "card_token": "tok_...", "amount": 1050, "currency": "GBP", "reference": "order-123" }
```

响应：

| 结果 | HTTP | body |
| --- | --- | --- |
| Authorized | 200 | `payment_id, status, last4, amount, currency` |
| Declined（银行或风控拒绝） | 200 | `payment_id, status, decline_code, decline_source (BANK/RISK)` |
| Rejected（请求无效，没调银行） | 422 | `errors: [{field, code, message}]`，一次返回全部 |
| Pending（银行超时，结果未知） | 202 | `payment_id, status: PENDING`，商户用同一个 key 重试或等 webhook |
| 同 key 不同请求体 | 409 | |
| 同 key 的请求还在处理中 | 202 或 409（返回已有 payment_id） | |

金额用 `long` 最小货币单位，不用 double。`GET /v1/payments/{id}` 查询：查询里带认证得到的 `merchant_id`，别人的支付返回 404。

### 4.2 数据模型（Payment DB）

`payments`

| 字段 | 说明 |
| --- | --- |
| `payment_id` (PK) | `pay_<分片号>_<随机串>`，分片号编在 id 里 |
| `merchant_id` | 认证得到，不从请求体取 |
| `idempotency_key` | 唯一约束 `(merchant_id, idempotency_key)` |
| `request_hash` | 请求体哈希，用来识别"同 key 不同请求" |
| `card_token`, `card_last4`, `card_brand` | 只有这些，没有卡号 |
| `amount`, `currency` | 最小货币单位和币种 |
| `status` | PENDING / AUTHORIZED / DECLINED |
| `decline_source`, `decline_code` | BANK 或 RISK，统一的错误码 |
| `risk_decision`, `risk_score` | ALLOW / DECLINE / UNSCORED，**保存下来，重试不重新评分** |
| `bank_id`, `bank_reference`, `auth_code` | 选中的银行和银行引用；引用是否保证幂等由银行决定 |
| `processing_stage`, `next_check_at` | 内部处理阶段、下次恢复时间；对商户仍可统一显示 PENDING |
| `lease_owner`, `lease_until` | 处理者的租约和到期时间 |
| `created_at`, `updated_at` | |

`outbox_events`：例如 `event_id, payment_id, type, payload, status, attempts, next_attempt_at, lease_until`。终态更新成功时，**同一数据库事务里写入事件**，避免支付已更新但通知任务没记录；投递仍可能重复，见 §4.6。

### 4.3 状态机

```text
                 ┌── 风控拒绝 ──────────────▶ DECLINED (source=RISK)
 PENDING ────────┼── 银行同意 ──────────────▶ AUTHORIZED
                 ├── 银行拒绝 ──────────────▶ DECLINED (source=BANK)
                 └── 银行超时、结果未知 ──▶ 保持 PENDING，恢复 worker 确认
```

规则：状态**只能单向前进**，终态不再变化。所有更新都是条件更新：`UPDATE ... SET status=? WHERE payment_id=? AND status='PENDING'`，影响行数为 0 说明别人已处理。

### 4.4 创建支付的完整流程

```text
 1. Gateway：认证（API key -> merchant_id）、限流、生成 request_id
 2. 校验请求（格式、金额、币种、token 格式），收集全部错误 -> 有错误返回 422，不调任何下游
 3. 幂等：INSERT payments(PENDING) 带唯一约束 (merchant_id, key)
      - 插入成功 -> 我来处理
      - 冲突 -> 读已有记录：终态则返回原结果；PENDING 则返回 202；请求哈希不同则 409
 4. 向 vault 取 metadata：token 存在吗、属于这个商户吗、没过期吗？写入 last4/brand
      - 明确无效 -> 终态 REJECTED，原因 INVALID_TOKEN（没调银行）
      - vault 不可用 -> 保持 PENDING，从该阶段恢复（见 §4.6）
 5. 调 Risk Service（短超时，见第 5 章）-> 保存 risk_decision
      - DECLINE -> 条件更新为 DECLINED(RISK)，返回，不调银行
 6. 调 Bank Adapter（带超时）：payment_id 作为银行引用
      - APPROVED/DECLINED -> 条件更新状态，同一事务写 outbox
      - UNKNOWN（超时）-> 保持 PENDING，返回 202
 7. 返回响应；Webhook Worker 异步通知商户
```

**为什么先落库再做其他事：** 任何时候数据库里都有这次操作的记录；崩溃后恢复 worker 才知道有哪些未完成的事。

**事务要短：** 步骤 3 的插入一个事务，步骤 6 的更新另一个事务，**不要在事务里等 vault、风控或银行**，否则连接池被占满。

### 4.5 重试的三层

| 谁重试 | 问题 | 做法 |
| --- | --- | --- |
| **商户 -> 我们** | 同一次付款被请求两次 | `Idempotency-Key`，唯一约束 `(merchant_id, key)`，**按商户隔离**；同 key 同请求返回原结果；同 key 不同请求（比较哈希）返回 409 |
| **我们 -> 银行** | 超时，不知道银行有没有扣 | 先落库 PENDING，`payment_id` 作银行引用；**超时不等于失败**，状态保持 PENDING，不重新扣 |
| **崩溃或丢结果** | 调完银行进程挂了 | 恢复 worker 领取到期 PENDING，按阶段恢复；银行结果未知时先查询，是否能安全重发取决于银行的明确保证 |

**并发相同 key：** 靠唯一约束原子抢占，先插入成功的处理，另一个读已有记录。**不能"先查再插"**，两个请求会同时查不到然后都插入。

**三种结果：** 同 key、同内容、已完成 -> 返回已保存的结果；同 key、内容不同 -> 本设计返回 `409`；同 key、同内容、仍在处理 -> 返回 `202` 和原 `payment_id`。先比较约定的请求指纹，再按状态返回。key 的作用范围、保留时间和请求内容如何规范化，都需要成为 API 契约；不要只用原始 JSON 字节计算哈希。

> "We save the merchant id and the idempotency key with a unique constraint. If the same request is completed, we return the saved result. If the body is different, we return 409. If it is still processing, we return 202 with the same payment id."

**恢复 worker：** 按内部阶段和 `next_check_at` 领取到期的 PENDING；银行结果未知时查询同一家银行，明确结果后条件更新并写 outbox。lease 可以减少并发处理，但可能过期，不能保证银行操作只执行一次。详细步骤、重试和人工处理见 §4.6。

**恢复路径里的卡数据：** 查询银行结果通常用原银行引用，不需要还原卡号；确实需要重新发起请求时，能否使用 token 和所需数据取决于其有效期以及银行和合规要求，不能假设一定可以自动重发。

**对账兜底：** 每天用银行报告和我们的记录比对，发现"银行扣了、我们没记"的差异。

### 4.6 异步恢复、通知和死信

**先同步、必要时异步：** 正常情况下同步调用银行，商户可以直接拿到结果；银行慢时会占用连接或线程，所以要设置超时、限流和独立资源池。银行结果未知时返回 `202 PENDING`，后台继续确认。两种路径都要处理重试和幂等。

#### A. 银行超时后怎么恢复

```text
商户 -> Payment Service -> 银行
                   <- 超时，结果未知
商户 <- 202 PENDING（payment_id）
                         Recovery Worker -> 同一家银行查询
                                      -> 状态更新 + outbox
                                      -> Webhook Worker -> 商户
```

1. **调用前**：先落库，记录内部阶段、选中的 `bank_id` 和银行引用。初始处理者也要有租约或超时期限；即使进程崩溃、没有来得及记录超时，后台也能找到过期的未完成工作。
2. **超时后**：保留 `PENDING`，记录银行结果未知并设置 `next_check_at`；不要当作拒绝，也不要换另一家银行重发。
3. **扫描和领取**：例如 worker 每 5 秒查询一批 `status = PENDING`、`next_check_at <= now()` 且租约已到期或为空的记录。按下次检查时间排序，建立合适索引；不必每次扫描整张表。每批数量和间隔是示例，不是固定标准。
4. **并发**：多个 worker 在短事务里领取记录并设置 lease，例如 PostgreSQL 用 `FOR UPDATE SKIP LOCKED`；提交事务后再调用下游。租约过期可接手，但旧 worker 可能仍在运行，因此 lease **不能**保证银行只处理一次。
5. **按阶段恢复**：尚未完成校验或风控的，恢复对应步骤；银行结果未知的，使用原银行和原引用查询。不能把所有 PENDING 都当成已调过银行，也不能跳过风控。
6. **查询结果**：银行明确同意或拒绝时，条件更新 PENDING；只有更新成功，才在同一事务写终态事件。若仍未知，设置下一次检查时间，例如 30 秒、1 分钟、2 分钟，配合退避和抖动；超过处理时限就告警、对账或人工介入，支付不能因此自动变成 DECLINED。

例如 PostgreSQL 的领取事务可以先选择以下记录，然后在**同一事务**设置 `lease_owner` 和 `lease_until`，提交后再处理：

```sql
SELECT payment_id
FROM payments
WHERE status = 'PENDING'
  AND next_check_at <= NOW()
  AND (lease_until IS NULL OR lease_until <= NOW())
ORDER BY next_check_at, payment_id
LIMIT 100
FOR UPDATE SKIP LOCKED;
```

**银行能力是前提：** 普通 reference 不一定是幂等键。只有银行明确支持同一操作的幂等重试、且在其有效范围内，才按约定用相同标识重发。查询“暂时查不到”也不一定证明银行没处理，可能有延迟；如果不能可靠确认，就保持未知，靠对账和人工处理。条件更新只保护我们自己的状态，不会阻止银行重复扣款。

#### B. 为什么有同步响应还要 webhook？

本设计假设：**每次进入终态都发 webhook**，即使同步请求已经返回结果。这样可以覆盖 HTTP 响应丢失，也让商户统一处理同步和异步的最终结果；代价是商户可能同时收到同步响应和 webhook，要能处理重复通知。是否发送每个终态是 API 契约选择，不是必须。

支付状态更新和 outbox 事件在**同一个数据库事务**提交：只有条件更新成功才创建事件。Webhook Worker 领取到期事件，发送成功后标记已发送；失败则设置下次重试时间，使用退避、抖动和次数或时限上限。

如果商户已收到 webhook，但 worker 在标记成功前崩溃，事件会再次发送。因此这是**至少一次投递**，不是恰好一次：商户按 `event_id` 持久化去重，也可用 GET 查询支付状态。事件不包含卡号、CVV 或其他不必要的敏感数据。

#### C. Dead Letter Queue（DLQ，死信）

Webhook 持续失败、达到重试上限或时限后，把事件标记为 `FAILED` 并记录原因、次数、时间，告警并提供排查及受控重放。简单方案可以直接用 outbox 表里的失败状态，不需要 Kafka；死信不是成功，也不能静默丢弃。修复后重放仍使用原 `event_id`，让商户去重。

如果是**银行结果未知**的恢复任务超过时限，转入人工处理或对账队列，但支付仍保持未知/处理中，不因为任务进了死信就标记为拒绝。

#### D. 什么时候加 Kafka？

只有 webhook 时，worker 直接读 outbox 表即可。如果风控、报表等**多个独立组件**都要消费支付事件，或者吞吐和解耦需求增加，可以考虑：

```text
状态更新 + outbox（同一事务）
    -> relay 发布到 Kafka
        -> webhook consumer -> 商户
        -> risk consumer
        -> reporting consumer
```

- Outbox relay 在 Kafka 确认接收后才标记已发布；若确认后、标记前崩溃，可能重复发布。
- 各 consumer 独立消费，按 `event_id` 等持久化去重；一个 consumer 的失败不应让其他 consumer 丢事件。不同支付事件可能乱序，消费者要结合状态版本或查询权威状态处理。
- 每个 consumer 可有自己的重试和 DLQ；将失败消息**可靠写入 DLQ 后**才确认原消息，避免转移时丢失。排查、告警、权限控制和受控重放仍然需要。
- Kafka 带来吞吐、解耦和独立消费的好处，也增加部署、监控、消息重复和顺序处理的复杂度；**不是因为有异步就必须用 Kafka**。

#### E. 一个商户的 webhook 很慢，怎么保护其他商户？

- 先用**共享 worker pool**，按商户限速、限制并发，并公平调度；商户返回超时或 5xx 时退避重试，不让一个商户占满全部 worker。
- 如确有需要，可按商户或 endpoint 维护有上限、可过期的 circuit breaker 状态；打开时暂缓该商户投递，之后放少量请求试探。不必为每个商户建独立连接池。
- 持续失败的事件可以放进**受限的慢车道**，与正常队列隔离，并保留重试、告警和 DLQ。慢车道不等于立即丢弃；必须防止慢商户在队列入口就阻塞其他商户。
- 多实例时，商户并发和速率限制需要跨实例协调，不能仅靠每台机器的内存。代价是调度和协调复杂度；先用简单方案，观察后再加隔离。
- Webhook 用 HMAC 签名保护真实性和完整性；接收方验证签名和时间戳、按 `event_id` 去重。签名不保证投递成功，密钥需要安全保存及轮换。

> "I use a shared worker pool, but I limit the concurrency for each merchant. If one merchant is slow, we retry with backoff and move its events to a slow lane if needed. Other merchants can still receive their events. We sign each webhook and include an event id for deduplication."

**口语版：**
> "I call the bank synchronously first. If the result is unknown, I return pending and a worker checks the same bank later. When the payment reaches a final state, I save an outbox event in the same transaction. A worker sends the webhook and retries failures. If several services need the event, I can publish it to Kafka. Messages that keep failing go to a dead letter queue for investigation and replay."

### 4.7 Bank Adapter：它做什么

**Payment Service 只说"对这个 token 扣多少钱"，Bank Adapter 负责变成银行能懂的请求，发出去，把回复翻译回来。**

1. **隔离卡号**：只有它需要卡号。
2. **隔离银行差异**：协议、字段、错误码因银行而异，都收在 adapter 里；加一家银行只加一个实现。

| 规则 | 原因 |
| --- | --- |
| Adapter 无状态，不写支付状态 | 状态只由 Payment Service 条件更新，避免两处写 |
| 发银行时带 `payment_id` 作引用 | 方便查询和对账；只有银行明确支持时才可作为幂等键 |
| 超时、连接断开或未知响应码无法确认结果时返回 **UNKNOWN，不是 FAILED** | 不知道银行是否已处理；只有银行明确拒绝才映射为 DECLINED |
| 银行明确拒绝映射成统一的 decline code | 商户只看到一套错误码 |
| 每家银行单独的超时、连接池、熔断、限流 | 一家慢，不拖垮其他银行 |
| 卡号只放局部变量，用完清零，不写日志、不缓存 | 缩小泄露面 |

> [TODO] 真实银行协议、查询一致性和幂等能力以实际银行为准。查询不到不一定意味着可以安全重发；不能确认时保持未知，走对账和人工处理。

**多银行路由与超时：** 先按商户配置、支付方式、币种和银行可用性选择合适的收单方，记录 `bank_id`；是否支持 BIN、成本或成功率优化取决于数据和业务规则。只有**有证据证明原请求不可能被第一家处理**，才能考虑切换；connect timeout 的具体含义取决于客户端、代理和协议，不能一概视为安全。read timeout 或其他可能已发送的情况保持 UNKNOWN；也要确认备用银行适用该交易。

> "I choose the bank using the merchant config, currency and bank availability, and save the bank id. If I can prove the first bank did not receive the request, I can try another bank. If the result is unknown, I stay with the same bank and check the status."

### 4.8 如果范围扩大：Capture、Void 和 Refund

当前 §4.3 是**授权阶段**的简化状态机；`AUTHORIZED` 在这里是授权操作的终态，不代表整个支付生命周期结束，也不等于已扣款。扩展时先确认银行能力与规则：

- **Authorization**：银行批准并通常预留额度。
- **Capture**：请求收取已授权金额；是否支持部分、多次 capture 由银行和业务规则决定。
- **Void**：取消尚可取消的授权；不能假设对已 capture 金额也有效。
- **Refund**：退还已 capture 的金额；可以按业务和银行规则支持部分退款。

**数据模型：** `payments` 保存支付整体状态、币种及已授权/已 capture/已退款和待处理金额；`operations` 为每次授权、capture、void 或 refund 保存独立的 `operation_id`、操作类型、金额、商户幂等键、银行引用和处理状态。操作请求意图应保留不可变，处理状态会更新；需要完整审计时可追加状态变更事件。网络重试是同一个操作，不应凭空创建新的扣款操作。

**例子：capture 与 void 并发**

1. 在**短事务 1** 中检查商户权限和操作幂等，验证授权状态和可用金额；用行锁或 `version` 条件更新（CAS）原子预留 capture 金额并创建 PENDING operation，然后提交。操作和金额预留必须在同一事务；失败则一起回滚。
2. 事务外调用银行，不持有数据库锁。并发 void 也要在事务中检查状态、待处理金额及版本；如业务规则不允许同时执行，本设计返回 `409`，不发银行。CAS 失败后先重新读取状态，再按 API 契约重试检查或返回冲突。
3. 银行明确成功或拒绝后，在**短事务 2** 中条件更新对应 operation 和 payment 的累计金额，并写 outbox。只允许一个处理者完成该 operation，避免重复累计。明确拒绝时释放预留；结果未知时保留预留，后台查询或对账，不能立刻 void 或重复 capture。
4. 部分 capture 要保证 `已 capture + 待 capture <= 已授权`；部分 refund 同样要预留，保证 `已退款 + 待退款 <= 已 capture`。是否可释放剩余授权或继续 capture 取决于银行和 API 规则。

`payments + operations` 是支付状态和操作记录，**不等于完整 ledger**；如果题目要求资金账本，还需明确账户、不可变分录和借贷平衡，并设计其与外部银行及对账的关系。

> "For the full lifecycle, I keep the payment and its operations separately. For a capture, I first reserve the amount and create a pending operation in one short transaction. Then I call the bank without holding a database lock. If the result is clear, I update the operation and payment in another transaction. If the result is unknown, I keep the amount reserved and check the bank later."

## 5. Risk Service 集成（之前没特别练的部分）

### 5.1 风控放在哪里，为什么

**位置：在落库 PENDING 之后，调银行之前。**

```text
 校验 -> 幂等 + 落库 PENDING -> vault metadata -> 【风控】 -> 调银行
```

为什么：
- 落库之后：风控结果可以保存在这条记录上，重试时直接用，不重新评分，保证同一个 key 的结果一致。
- 调银行之前：高风险就不用调银行，省钱，也避免产生不必要的授权。
- 在 vault metadata 之后：风控需要卡的脱敏特征。

### 5.2 给风控什么数据（原则：不给卡号）

| 类别 | 内容 |
| --- | --- |
| 卡特征 | `bin6`（发卡国家、类型）、`last4`、`brand`、**`pan_fingerprint`**、有效期 |
| 交易 | 金额、币种、商户 id、时间、`payment_id` |
| 环境 | 客户 IP、设备指纹、邮箱哈希（由商户或 hosted fields 提供） |
| 历史 | 同一指纹在最近 N 分钟的次数、失败次数、跨商户的使用情况 |

**为什么用 `pan_fingerprint`：** 风控最常见的规则是"同一张卡在短时间内被尝试很多次"（速度检查）。有了指纹，不需要卡号也能认出"同一张卡"；这有助于缩小 PCI 范围，具体仍需合规评估。

### 5.3 风控返回什么，我们怎么处理

| 风控结果 | 我们的动作 |
| --- | --- |
| **ALLOW** | 继续调银行 |
| **DECLINE** | 条件更新为 DECLINED（`decline_source=RISK`），返回 200 Declined，**不调银行** |
| **REVIEW / 需要 3DS**（范围外，但要提到） | 需要增加一个"需要额外验证"的状态，商户完成验证后再继续；先说明位置，不展开 |
| 超时或不可用 | 见 5.4 |

风控拒绝是**明确的终态**，不是"未知"。必须**保存 `risk_decision` 和 `risk_score`**：
- 重试同一个 key 时返回同样结果，不再次评分（评分可能因时间变化而变，会导致同一 key 不同结果）。
- 事后排查、商户争议时有依据。

### 5.4 风控挂了或很慢怎么办（降级策略，必问）

| 选择 | 做法 | 取舍 |
| --- | --- | --- |
| **默认放行（fail open）** | 超时（如 200ms 内没回）就继续，标记 `risk_decision=UNSCORED`，告警 | 不影响支付成功率；银行自己也有风控，有一定兜底；风险是欺诈暂时漏过 |
| 默认拒绝（fail closed） | 风控不可用就拒绝 | 更安全，但风控一挂支付全停，损失大 |
| **推荐** | 默认放行，**加本地简单规则兜底**（金额上限、黑名单、每商户或每卡速率限制），**高风险商户可配置为 fail closed** | 平衡可用性和风险 |

说法：`"Correctness for money comes first, but a risk outage shouldn't stop all payments. So I fail open with local fallback rules, mark the payment unscored, and alert. High-risk merchants can be configured to fail closed."`

### 5.5 技术细节

- **同步调用，短超时**（百毫秒级），因为在支付关键路径上。
- 风控服务要**幂等**：用 `payment_id` 作引用，同一支付重复评分得到相同结果或明确返回已有结果。
- 对风控服务加**熔断和独立连接池**（和银行一样，别让它拖垮 Payment Service）。
- **反馈闭环（异步）**：支付最终结果（AUTHORIZED、DECLINED、后续 chargeback）通过 outbox 事件发给风控，供模型学习和规则更新；多个组件需要时可引入 Kafka。这条不在关键路径。
- **vault 的 tokenize 接口也要风控**：攻击者用大量卡号去试（card testing）。对 tokenize 按 IP、商户限流，指纹的失败率异常时拦截。

### 5.6 风控与"状态正确"的关系

| 问题 | 答案 |
| --- | --- |
| 风控结果会影响重试吗？ | 会，所以保存并复用，重试不重新评分 |
| 风控拒绝后商户重试同一个 key？ | 返回原来的 Declined(RISK)，不再调风控或银行 |
| 风控通过但银行超时？ | 保持 PENDING，恢复 worker 确认；风控决定已保存，不重评 |
| 崩溃发生在风控之后、调银行之前？ | 根据已保存的内部阶段继续；如果无法证明请求未到银行，就按未知结果处理，查询或对账，不能仅凭查不到就重发 |

## 6. 横切：认证、授权、扩展性、可观测、测试

### 6.1 认证和授权

- **商户认证：** API key 由平台生成，库里只存 SHA-256 哈希（key 是高熵随机数，不需要 bcrypt）；请求到来时对 key 算哈希、查 `api_keys` 得到 `merchant_id`，放进请求上下文。`merchant_id` **只来自认证结果，不信请求体**。
- **授权（防 IDOR）：** 每个按 id 的查询都带 `AND merchant_id = 当前商户`，别人的返回 404（不是 403）。token 和幂等键都绑定 `merchant_id`。
- **服务间：** 内部调用用 mTLS 和服务白名单；detokenize 只允许 Bank Adapter，metadata 允许 Payment Service 和 Risk Service。
- 详见 `payment-endpoint-validation.md` §11。

### 6.2 扩展性（先找瓶颈）

| 位置 | 做法 |
| --- | --- |
| Gateway、Payment Service、Bank Adapter、Risk 调用层 | **无状态**，加机器 |
| Payment DB | 索引和短事务 -> 读写分离（写后读走主库）-> 必要时按稳定的 `hash(merchant_id, key)` 路由创建支付，ID 带分片信息；按商户的报表可走 CDC 同步的读库。细节和幂等边界见 §6.2.1 |
| Vault | 无状态多副本，数据库按 `card_id` 分片，不缓存卡号 |
| 银行、风控（外部或慢） | 超时、**每个下游单独连接池（舱壁）**、熔断、退避重试、按商户限流 |
| 非关键路径 | webhook 先由 worker 读取 outbox；多个组件需要事件时可加 Kafka，和主流程解耦 |

详见 `payment-endpoint-validation.md` §12 和 `payment-processor-design-prep.md` §6。

### 6.2.1 分片、大商户和报表：不要只看 ID

- **创建与幂等一起设计**：创建时还没有 `payment_id`，本方案用 `hash(merchant_id, idempotency_key)` 路由到稳定的逻辑分片，在该分片用唯一约束防并发重复；ID 里记录可解析的分片信息，方便 GET 和后续操作。扩缩容需要稳定的分片映射和迁移协议，不能随意更改取模数，否则重试可能路由到另一片。
- **后续操作**：capture/refund 等可以按 `payment_id` 找原分片。若这些操作的幂等键要求**商户全局唯一**，而不同支付分布在不同分片，单片唯一约束不够；要么用可靠的全局幂等目录，要么把唯一约束的范围明确设计成 `(merchant_id, payment_id, operation_type, idempotency_key)`，并向商户说明。
- **UUIDv7 不是分片方案**：时间有序 ID 有助于按时间排列，但范围分片可能集中写最新分片；它本身不保证写入均匀，也不能保证 B-tree 不分裂。分布取决于路由方式、索引和负载，需要测量。
- **商户查询**：支付被打散后，按商户查询可能跨分片；可用 CDC/outbox 把数据异步投影到商户维度的读库或分析库。读库可能有延迟，支付状态和资金决策仍以主写库为准。对读库做数据最小化和权限控制。
- **大商户**：把同一商户的不同 key 打散可以缓解单片热点，**不保证没有热点**；仍需监控流量、限流、独立资源配额。极大商户可考虑单独的 cell 或物理资源隔离，但要处理容量、迁移和运维成本。

> "I first add indexes and keep the transactions short. If we need sharding, I route new payments using the merchant id and idempotency key, so retries reach the same shard. I put the shard information in the payment id for later lookups. Merchant reports can use a separate read store, but it may be behind the payment database."

### 6.3 可观测

- 日志：JSON，带 `request_id`、`payment_id`、`idempotency_key`、`merchant_id`，**不含卡号和 CVV**。
- 指标：支付成功率、各阶段延迟（vault、风控、银行）、PENDING 数量和**最老年龄**、风控超时率、`UNSCORED` 占比、detokenize 的拒绝数。
- 告警：PENDING 积压、风控或银行错误率上升、陌生服务调用 detokenize、日志里发现疑似卡号。

### 6.4 测试

| 类别 | 用例 |
| --- | --- |
| 校验 | 多个错误一次返回；无效请求时银行和风控调用次数为 0 |
| 幂等 | 同 key 重复请求银行只被调一次；同 key 不同请求体返回 409；并发相同 key 只有一个处理 |
| 风控 | 拒绝时不调银行；超时放行并标记 UNSCORED；重试不重新评分 |
| 银行 | 同意、拒绝、超时保持 PENDING（不是 Declined） |
| 恢复 | 模拟银行调用前后崩溃、lease 过期和查询仍未知；验证不跳过风控，且不能仅靠 lease 假设银行不会重复处理 |
| 通知 | 状态和 outbox 原子提交；发送成功后崩溃会重投，消费方去重；持续失败告警并可重放 |
| 安全 | 响应和日志里没有完整卡号；商户 A 读不到商户 B 的支付 |

## 7. 失败场景总表

| 场景 | 处理 |
| --- | --- |
| 商户重复请求 | 幂等键，返回原结果 |
| 两个相同 key 并发 | 唯一约束抢占，另一个读已有记录 |
| vault 不可用 | 不绕过；未创建支付可返回 503，已创建支付保持 PENDING 并从相应阶段恢复 |
| 风控超时 | fail open + 本地规则 + UNSCORED + 告警；高风险商户 fail closed |
| 银行超时 | 保持 PENDING，不是 Declined；恢复 worker 确认 |
| 调完银行进程崩溃 | PENDING 记录 + 恢复 worker + 银行引用查询；对账兜底 |
| 数据库被拖库 | Payment DB 里没有卡号；vault 里只有密文，没有 KMS 权限解不开 |
| Bank Adapter 被入侵 | 白名单、限速、审计、吊销身份 |
| token 被商户 B 盗用 | `merchant_id` 不一致就拒绝；一次性 token 绑定 payment |
| 日志漏出卡号 | Luhn 扫描告警，清理日志 |
| 客户端 webhook 失败 | outbox 退避重试；达到上限后标记死信并告警；签名、`event_id` 去重 |

## 8. 5 分钟英文口述稿

> **Clarify.** Who sends the card data, the merchant's server or the browser? I'll assume the browser, through hosted fields, so the merchant never sees it. I'll also assume a few hundred TPS with 1–2k at peak, a ready risk service, and I'll leave 3DS and settlement out. Does that match what you had in mind?
>
> **Architecture.** There are five main parts: the API gateway, the payment service, a risk service, a bank adapter, and a card vault. The key decision is that the full card number lives only in the vault. Everyone else handles a token.
>
> **Card storage.** The vault is isolated, with its own network, database and credentials. It uses envelope encryption: a data key encrypts the card, and a master key in KMS encrypts the data key. It returns a random token tied to the merchant. Only the bank adapter can detokenize, over mutual TLS, and every call is audited.
>
> **Last four digits.** When we tokenize, we store the last four digits, the BIN and the brand in separate columns. The payment service reads those through a metadata endpoint, so it never needs the full number. Logs go through a masking filter, and the card number has its own type that always prints as masked.
>
> **Payment flow and retries.** The merchant sends the token, the amount and an idempotency key. We insert the payment as pending, with a unique constraint on merchant id and key, so concurrent duplicates are handled by the database. Then we call risk, then the bank adapter. The bank adapter gets the card number from the vault, calls the bank with our payment id as the reference, and returns approved, declined or unknown. A timeout is unknown, not failed. We keep it pending, and a recovery worker with a lease asks the bank using the same reference. Status updates are conditional and only move forward, and reconciliation is the last safety net.
>
> **Risk.** The risk check runs after we save the payment and before we call the bank. We send only masked features: BIN, last four, brand and a keyed fingerprint of the card, plus amount, IP and device. This helps reduce PCI scope, but the exact scope needs assessment. We save the decision, so a retry doesn't re-score. If the risk service times out, we fail open with local rules, mark the payment unscored, and alert. High-risk merchants can fail closed.
>
> **Scaling.** The services are stateless, so I can add instances. I'd first measure the bottleneck, then use indexes and short transactions for the database. If we need sharding, I route by merchant id and idempotency key, so retries reach the same shard. Each external dependency gets its own timeout, connection pool and circuit breaker.
>
> **Trade-offs.** Every payment depends on the vault, so it must be highly available, and I never cache the card number. Does this cover what you wanted, or should I go deeper on one part?

## 9. 面试官可能追问

| 追问 | 答案要点 | English（简短版） |
| --- | --- | --- |
| 为什么不直接加密后存在业务库？ | 业务库访问面大，集中隔离可以缩小 PCI 范围；具体范围需评估 | A separate vault limits access to the card number and helps reduce PCI scope. The exact scope needs assessment. |
| 后四位为什么不每次解密取？ | 展示是高频读，每次解密扩大风险面，增加 KMS 调用；后四位低敏感，单独存 | Showing the last four is a frequent read. Decrypting each time adds risk and key service calls, and the last four are low-sensitivity, so I store them separately. |
| token 为什么要随机？ | 由卡号推算（哈希或可逆加密）的 token，拿到后可能反推卡号 | A token made from the card number, by a hash or reversible encryption, might be used to work out the card number. A random token has no link to it. |
| 怎么识别同一张卡？ | 带密钥的 HMAC 指纹，不用明文，也不用后四位（会重复） | A keyed HMAC fingerprint of the card number. Not the plain number, and not the last four, because those repeat across cards. |
| 风控为什么不给卡号？ | 指纹、BIN、last4 可用于部分速度和地区规则，减少卡号流转和合规范围 | The fingerprint, BIN and last four support some risk rules, so we don't need to send the full card number. |
| 风控挂了怎么办？ | 默认放行 + 本地规则 + 标记未评分 + 告警；高风险商户可 fail closed | By default, allow the payment, apply simple local rules, mark it unscored, and alert. For high-risk merchants, fail closed instead. |
| 风控的结果重试时怎么办？ | 保存在记录上，重试直接复用，不重新评分 | The decision is saved on the payment record, so a retry reuses it and does not score again. |
| 一次性 token 重试会不会失效？ | 第一次使用时绑定 payment_id，同一支付可重复还原，别的支付不能用 | The token is bound to the payment id on first use. The same payment can use it again on retry, but no other payment can. |
| 银行超时为什么不返回 Declined？ | 不知道有没有扣款，返回 Declined 商户可能换 key 重试，造成重复扣款 | We don't know if the card was charged. If we say Declined, the merchant may retry with a new key and charge the customer twice. |
| 两个并发相同 key 怎么办？ | 唯一约束原子抢占，不是先查再插 | A unique constraint on the key decides the winner in one atomic step. It is not check-then-insert. |
| 崩溃在银行调用之后怎么办？ | PENDING 记录加恢复 worker 加银行引用查询，对账兜底 | The payment stays PENDING. A recovery worker asks the bank with the same payment id, and reconciliation is the final safety net. |
| 为什么把支付和后续操作放同一分片？ | capture、refund 可和支付做本地短事务；大商户的不同支付可被打散，商户报表可走读库 | A payment and its operations stay together, so we can update them in one transaction. Merchant reports can use a separate read store. |
| 创建时没有 id，怎么保证幂等？ | 按 `hash(merchant_id, key)` 路由到分片，同 key 重试落同一分片 | Route by hash of merchant id and idempotency key, so a retry with the same key lands on the same shard. |
| vault 成为单点怎么办？ | 无状态多副本、多可用区、数据库主从；失败时明确返回，商户用同一个 key 重试 | Run many stateless copies across zones, with a primary and replicas for the database. On failure, return a clear error and let the merchant retry with the same key. |
| 密钥泄露怎么办？ | 轮换 KEK，重新加密 DEK；分层密钥缩小影响；检测和告警 | Rotate the master key and re-encrypt the data keys. Layered keys limit the damage, and we detect and alert on unusual use. |
| 内部人员怎么防？ | 没有人工解密接口，最小权限，全量审计，敏感操作双人审批 | There is no manual decrypt endpoint. We use least privilege, full audit logs, and two-person approval for sensitive actions. |
| 退款或 capture 还需要卡号吗？ | 一般用银行返回的引用，不需要卡号；需要时用 token 通过 Bank Adapter 换 | Usually not. We use the reference the bank gave us. If we need the card, the bank adapter swaps the token for it. |
| 如果商户不用 hosted fields，直接传卡号？ | 只对合格商户开放，在入口立刻转给 vault，关掉该接口的请求体日志；双方 PCI 范围变大 | Only for qualified merchants. We pass the number to the vault at the edge, turn off body logging for that endpoint, and both sides have a bigger compliance scope. |

## 9.5 练习过的追问：口语版（每题约 40–60 秒）

> 用法：先一句话给结论，再讲理由，最后一句 trade-off。数字（200ms、30 秒等）是举例，真实值以面试官或业务为准。

**Q1. 为什么先插入 PENDING，再调银行？**
> "We don't want to double charge or lose a payment. If we insert the payment after calling the bank, what if the payment service crashes after the bank charged? After it recovers, we don't know the payment ever happened. If the merchant retries, we call the bank again, and a double charge happens. So we insert a PENDING record first. If we crash, the recovery worker finds the PENDING row and asks the bank with the same payment id. The cost is one extra database write."

**Q2. 银行超时了，返回什么？**
> "When the bank times out, we don't say it failed, because the bank may have processed it. So we keep it PENDING and return 202 to the merchant with the payment id. The recovery worker scans the PENDING rows and asks the bank for the real status, using the same payment id. The merchant gets the final result by webhook, or by polling. If it is still unknown after a long time, we alert, and the daily reconciliation catches it."

**Q3. 两个相同的 Idempotency-Key 同时到，怎么办？**
> "We put a unique constraint on the merchant id and the idempotency key. When two identical requests come together, only one insert wins. The other one gets the saved response, or 202 if the first one is still in progress. We don't check first and then insert, because both requests may find nothing and both insert. If the same key comes with a different request body, we return 409. The key is per merchant, so two merchants can use the same key."

**Q4. 恢复 worker 和原请求同时处理同一笔，怎么办？**
> "A lease helps workers avoid doing the same work, but it can expire while the first worker is still running. A conditional update stops them from both changing our payment state, but it doesn't stop duplicate calls to the bank. We can safely retry with the same reference only if the bank guarantees idempotency. Otherwise, we query the bank or keep the result unknown for reconciliation."

**Q5. Vault 变慢了（p99 从 20ms 到 3 秒），怎么办？**
> "I'd set a short timeout, use a separate connection pool for the vault, and add a circuit breaker. We never bypass the vault. If we already created the payment, it stays PENDING and the recovery worker resumes the vault step. A retry with the same key returns the existing payment, not a new one. Then I'd find the bottleneck: the vault instances, the database, or KMS."

**Q6. 风控服务挂了或很慢，怎么办？**
> "If the risk service is down or very slow, I fail open with local rules, mark the payment UNSCORED, and alert. We fail open because a risk outage should not stop all payments, and the bank has its own checks. The local rules are simple, like amount limits, a blocklist, and rate limits per merchant and card. But for high-risk merchants, we fail closed instead. The risk decision is saved on the payment, so a retry doesn't score again. The trade-off is that some fraud may slip through during the outage."

**Q7. 风控拒绝了，但商户说是好客户，要人工放行？**
> "We don't change any history records. If the merchant says this is a good client, the risk team should review it and make the final decision. If it really is a good client, the risk team can update their rules or add this client to a whitelist, with a limited scope and an expiry date. Then the merchant creates a new payment with a new idempotency key. The old key is tied to the saved DECLINED result, so retrying with it only returns the same answer. Only the risk team can make this change, and every change is audited."

**Q8. 商户的 webhook 一直不响应？**
> "The webhook worker uses exponential backoff, so the merchant has more time to recover, and we don't hurt it. We write the event in the same transaction as the status update, using an outbox, so we never lose it. After many retries, we mark the event as failed, and the merchant can resend it from the dashboard. We also alert on this, so we can tell the merchant in time. The merchant removes duplicates by event id, and can always poll GET payment, because a webhook is just a notification, not the source of truth."

**Q9. Token 被偷了（比如商户页面被注入恶意脚本），能干什么？**
> "A stolen token alone is not useful. It is tied to the merchant, and it expires in about 15 minutes. It is random, so nobody can work out the card number from it. It is also tied to one payment: the first time it is used, the vault ties it to the payment id with a conditional update, so another payment can't use it. Only the bank adapter can turn it back into a card number, through mTLS and a whitelist. Also, the attacker needs the merchant's API key to call us, and the API gateway checks the hash of the key."

**Q10. 每天 8000 万行，数据库怎么扩？分片后幂等怎么办？**
> "First, we add indexes, keep transactions short, add read replicas, and archive old data. If one database is still not enough, we route new payments by the merchant id and idempotency key. A retry reaches the same shard, where the unique constraint prevents duplicates. We include shard information in the payment id for later lookups. Merchant reports can use a separate read store, but that store may be behind. This also spreads a large merchant's payments, although we still need to monitor for hot shards."

**Q11. 银行扣了钱，但我们记成 DECLINED 或 PENDING，怎么发现和修复？**
> "That can happen for many reasons, and that's exactly why we need reconciliation. Every day, we compare the bank file with our payment records, matched by payment id, amount and currency. If they don't match, first we update the real status in our system and tell the merchant through an outbox webhook. But if our record is already DECLINED and the bank charged the card, we don't change it silently. We refund or reverse it, with an audit record. Second, we find out why it happened, and fix the root cause."

**Q12. 退款：商户超时重试，还有两个部分退款同时来，怎么不超额、不重复？**
> "Say the captured amount is $70, and two partial refunds, $30 and $50, come together with different idempotency keys. We reserve the amount before calling the bank. In a short transaction, we lock the payment row, check what's left, and reserve $30 for the first request. We commit, and then call the bank. The second request gets the lock after the first one, sees only $40 left, and is rejected. So the payment table keeps refunded_amount and refund_pending_amount. The amount left is captured minus refunded minus pending. If the merchant retries the same refund, the refund table has a unique constraint on the merchant id and the idempotency key, so it returns the same refund. If the bank declines, we release the reserved amount. If it times out, we keep it reserved, and the recovery worker checks with the bank."

**Q13. 接入三家银行，A 银行变慢或宕机，怎么办？**
> "In the bank adapter, each bank has its own implementation, connection pool, short timeout and circuit breaker, so one bad bank doesn't use up the resources. Each implementation turns the bank's error codes into approved, declined or unknown. If a bank is fully down and our request did not reach it, we can safely switch to another bank. But a timeout is different: the bank may have charged the card, so we don't switch. The payment stays PENDING, the recovery worker checks the same bank, and the daily reconciliation catches the rest. We save the bank id on each payment, so recovery and refunds go to the same bank. If the bank is only slow, we stop calling it for a while and retry later."

**金句：** "Fail over only when we are sure the first bank did not see the request."
**判断原则：** 凡是"切换 / 重试"，先问"对方有没有可能已经处理了"。

**开场 Clarify 多加一问：** "Do merchants save cards for later, like subscriptions?" 它决定要不要长期 card token。

**常见错误（模拟面试里出现过）：**
- 被问"token 本身"，却去讲 API key。先答被问的，再补外层保护。
- "token 不能反推出商户"：应该说**不能反推出卡号**。
- 大商户被打散可以缓解热点，但不能保证没有热点；代价是报表可能跨分片。
- 每题第一句直接给结论，最后一句说 trade-off。

**一次性 token 的一句话（Q 之外）：**
> "A one-time token is created each time the user types a card, and it expires quickly. If the merchant wants to save the card, it exchanges it for a long-lived card token."

**Q 的共同模板：** 结论 → 为什么 → 失败怎么办 → trade-off。

## 9.6 完整模拟：从开场到结束

**练习题：** “Design a global payment gateway for multiple merchants.”

**怎么用：** 这是基于我们设计的练习，不代表真实面试题或面试官答案。先按下面的顺序讲，再让面试官选择深挖；被打断时先回答问题。短句是口语提示，不用逐字背诵。

**流程：** Clarify -> 确认假设 -> 一边画图一边讲正常流程 -> Deep dive -> 取舍和总结 -> 面试官提问 / 你提问。

**时间示例：** 如果有 50 分钟，可用约 5 分钟确认需求、10 分钟画图和走流程、25 分钟 deep dive、5 分钟总结、5 分钟 questions；真实时间按面试官的安排调整。

### Step 1：Clarify——先问，不要直接假设

开场：

> "Before I start, I want to confirm the scope and requirements. I'll ask a few questions first."

| 问什么 | 简单英语 |
| --- | --- |
| 角色和范围：PSP 还是商户？先做哪些支付操作？ | "Are we building a PSP for multiple merchants? Should I focus on authorization first, or also cover capture, void and refund?" |
| 规模和延迟：平均、峰值、突发持续多久？ | "How much traffic should we expect? What are the peak traffic and latency target?" |
| 收卡和存卡：浏览器还是商户后端？以后要存卡吗？ | "Does the customer enter card details in our hosted fields? Do merchants need to save cards for later?" |
| 银行能力：是否支持幂等和查单？ | "Do the banks support idempotent requests and status lookup?" |
| 全球和范围外：区域故障有什么要求？哪些不展开？ | "What should happen if a region is down? Should I leave settlement and FX out for now?" |

根据对方回答追问，不必一次机械问完。如果没有给数字，可以主动提出**示例假设**，例如平均 2,000 TPS、峰值 20,000 TPS、内部 p99 目标 150ms；说明这些不是已知要求，且需要定义延迟包含哪些调用、突发持续时间和容量。也可以用 §1 的较小规模假设，不要同时把两组当成真实需求。

**示例假设，不是面试官的真实回答：** 我们站在 PSP 侧，先设计多商户的卡支付授权；商户可查支付并接收 webhook；浏览器通过 hosted fields 收卡；先不展开结算和 FX。银行是否支持幂等或查单仍待确认。

> "I'll start with card authorization for multiple merchants. I'll cover card security, payment status, retries and webhooks. I'll leave settlement and FX out for now. Does that match what you had in mind?"

如果面试官要求完整生命周期，就确认 capture、void 和 refund 的范围，在主流程后展开 §4.8；不要假设 authorization 已经完成扣款或结算。

### Step 2：给路线图，再画图

先用你熟悉的两部分给面试官路标：

> "I'll split the design into two parts. First, how we store and protect card data. Second, how we keep the payment state correct. I'll draw the main flow first, then go deeper into failures and trade-offs."

**按下面顺序画，边画边讲，不用一开始画完所有细节：**

1. 画 `Customer / Browser -> Card Vault`，画回来的 token；再画 `Merchant -> API Gateway -> Payment Service`。
2. 画 Payment DB、Risk Service、Bank Adapter 和 Bank；在 Payment DB 内标出 outbox。
3. 画 Recovery Worker 和 Webhook Worker；最后才按需要补 Kafka、更多银行和区域。

```text
 Browser --card details--> Card Vault --token--> Browser --token--> Merchant

 Merchant --token + idempotency key--> API Gateway --> Payment Service
                                                        |     |       |
                                                        v     v       v
                                                  Payment DB  Risk    Bank Adapter --> Bank
                                               (payments + outbox)          |
                                                                            v
                                                                      Card Vault
                                                                     (detokenize)

 Recovery Worker --> Payment DB (scan pending payments)
 Recovery Worker --> Bank Adapter --> same Bank (check status)
 Payment DB (outbox) --> Webhook Worker --> Merchant
```

图中线条表示**关系和调用**，不是所有步骤同时执行。Payment Service 在调用 Bank Adapter 前先保存 PENDING；Bank Adapter 按本设计向 vault 取卡号。只有 payment 状态更新和 outbox 写入在同一个 Payment DB 事务；银行调用不在该事务里。Kafka 是可选扩展，不在第一版图里。

### Step 3：沿着图走一笔正常支付

一边指着图，一边按顺序讲：

> "The customer enters the card details in the vault's hosted fields. The vault encrypts the card number and returns a token. The merchant sends the token, amount and idempotency key to our API gateway."
>
> "The gateway authenticates the merchant and applies rate limits. The payment service validates the request and saves a PENDING payment. We use a unique constraint on the merchant id and idempotency key to handle duplicate requests."
>
> "Next, we check risk and choose a bank. The bank adapter gets the card number from the vault and calls the bank. We save the bank id and our reference so we know where to check later."
>
> "If the bank gives us a clear result, we update the payment and return it to the merchant. In the same database transaction, we also save an outbox event. A worker sends the webhook."

**顺手写 API 和状态**，不需要一开始展开所有字段：

```text
POST /v1/payments   + Idempotency-Key -> payment_id, status
GET  /v1/payments/{payment_id}       -> status

PENDING -> AUTHORIZED / DECLINED
        -> PENDING if the bank result is unknown
```

这是**授权**状态机：`AUTHORIZED` 不是 capture 或 settlement。校验无效请求可返回 `422`；相同 key、不同请求本设计返回 `409`；结果未知返回 `202`。

**讲完先停下来确认：**

> "That's the main flow. Does this match what you had in mind? I can go deeper into card security, payment recovery, or another part."

### Step 4：Deep dive——选两块，不要一次讲完所有话题

**A. Card security：为什么这样设计？**

> "I keep card numbers in a separate vault to reduce the number of systems that can access them. The vault encrypts the card number, and the keys are managed separately. The payment service stores the token and last four digits, not the full number. Only the bank adapter can request the card number for a bank call, and access is audited."
>
> "The trade-off is that the vault is on the critical path. If it is unavailable, we don't bypass it. A payment that is already created stays pending, and the worker can resume the right step later."

补充：TLS 保护传输，内部按需要用 mTLS；加密保护存储。Hosted fields 和隔离有助于缩小 PCI 范围，但具体范围需要按实际环境评估。

**B. Payment correctness：重试和银行超时怎么办？**

> "First, we save the payment as PENDING before calling the bank. If the merchant retries with the same key and the same request, we return the existing result or 202 if it is still processing. If the request is different, we return 409."
>
> "If the bank times out, we don't know whether it processed the payment. We keep it PENDING and return 202. A recovery worker picks it up later and checks the same bank using the saved reference. If we get a clear result, we update the payment and save an outbox event in the same transaction."
>
> "A reference is not always an idempotency key. I need to check what the bank supports. If we cannot safely retry or confirm the result, we keep it unknown and use reconciliation or manual review. The trade-off is that some payments stay pending longer."

被问 worker 怎么扫：按内部阶段和 `next_check_at` 查到期记录、分批领取、事务外查询银行、退避重试；lease 或条件更新不能单独保证银行只处理一次，详见 §4.6。

**C. 如果面试官换方向：**

| 方向 | 先说一句什么 | 再看 |
| --- | --- | --- |
| Webhook / Kafka / DLQ | "I start with a worker reading the outbox. If several services need the event, I can add Kafka. Failed events are kept for investigation and replay." | §4.6、§9.5 Q8 |
| Capture / void / refund | "I keep the payment and its operations separately, and reserve the amount before calling the bank." | §4.8、§9.5 Q12、§9.7 Q3 |
| 多银行与超时 | "I choose a bank using the merchant config and payment details. I only switch if I know the first bank could not have processed the request." | §4.7、§9.5 Q13 |
| 扩容 / 热商户 | "I first measure the bottleneck. If we need sharding, I make sure retries still reach the same shard." | §6.2.1、§9.5 Q10 |
| 全球多区域 | "I choose one region to update each payment. If I cannot safely transfer ownership, I pause that payment." | §1.1、§9.7 Q6 |

### Step 5：总结和 trade-offs

面试快结束时，简短回到需求，不要重新讲完整流程：

> "To summarize, the vault protects card data, and the payment service keeps the payment state. We use idempotency and recovery to handle retries and unknown bank results. The main trade-offs are the extra vault call and the extra work for recovery and webhooks. For reporting and notifications, we accept some delay instead of adding them to the payment path."

如果时间允许，可补充监控：成功率、银行延迟、最老 PENDING、webhook 失败和死信告警。跨区域分区时，不能为了入口可用而对无法安全持久化或确认写入权的支付假装已接受。

### Step 6：最后的 questions

**面试官可能问你**（每次先回答问题本身，再讲原因和取舍）：

1. “What happens if the bank times out?” -> 保持 PENDING、同一家银行查单；§9.5 Q2。
2. “Can two retries charge the customer twice?” -> 本地唯一约束防重复创建，但银行侧安全重试要看其幂等保证；§9.5 Q3–Q4。
3. “Why send a webhook if the merchant already has the response?” -> 同步响应可能丢失，统一通知；代价是商户需要去重；§4.6 B。
4. “What if capture and void arrive at the same time?” -> 短事务检查状态并预留，冲突操作不发银行；§9.7 Q3。
5. “What if one merchant is much larger or slower than others?” -> 按商户限流和并发隔离，监控热点；§4.6 E、§6.2.1。

第 3 题口语版：

> "The HTTP response might be lost even after we save the result. A webhook gives the merchant another way to get the final status. We save the event with the status update, then retry delivery if needed. The trade-off is that the merchant may receive a duplicate and needs to deduplicate it."

**如果面试官最后问 “Do you have any questions for me?”** 选 1–2 个与讨论相关的问题即可，不假设对方一定能透露内部设计：

> "Which part of this design would you explore further with more time?"
>
> "What are the main reliability challenges for the team working on payments?"

**记忆主线：** 先确认 -> 画正常流程 -> 保存 PENDING -> 调银行 -> 处理 UNKNOWN -> outbox 通知 -> 按追问深入。回答追问用：**结论 -> 原因 -> 失败怎么办 -> 取舍**。

**你之前自己讲的开场（保留）：**

> "Let me start. I will split the system into two parts: part 1 is how we store and protect card data, and part 2 is how we keep the payment state correct. The key rule is that the card number should never go through the payment gateway service. Only the vault and the bank adapter ever see it.
>
> In part 1, we use a separate card vault to manage the card information. It has its own network, database and credentials. The user types the card into the vault's iframe, so the merchant never sees it. The vault uses envelope encryption and returns a random token tied to the merchant. Only the bank adapter can retrieve the card information from the vault, through mTLS, and every call is audited.
>
> In part 2, the merchant sends a request with an idempotency key and the card token. We claim the key by inserting a payment record in PENDING status, with a unique constraint on the key and the merchant id. Then the payment service calls the risk service to perform the risk check, and then calls the bank with the payment id. Once we get the bank response, the payment service updates the status with a conditional update. If the bank times out, the payment stays PENDING, and a recovery worker confirms it later. Webhooks are sent from an outbox.
>
> That's just the overview. Does it match what you had in mind? We can go deeper on either part."

## 9.7 Global PSP 扩展：简单英语串关键词

**怎么练：** §9.6 是完整演练；这里是短版复述和追问卡。先把整个流程讲顺，再练关键追问，不需要逐字背诵。数字和范围都是例子，要先和面试官确认。

### 一条主线：1–2 分钟概览

**中文记忆顺序：** 确认范围 -> 收卡换 token -> 商户请求 -> 落库防重 -> 风控和路由 -> 银行 -> 超时恢复 -> 通知。

> **Scope.** "First, let me confirm the scope. I’ll start with card authorization for multiple merchants. We can add capture and refund if needed."
>
> **Card data.** "The customer enters the card details in the vault’s hosted fields. The vault returns a token, so the merchant sends us the token instead of the card number."
>
> **Payment request.** "The merchant sends the token, the amount, and an idempotency key. We authenticate the merchant, validate the request, and save a pending payment. A unique constraint prevents duplicate payments for the same key."
>
> **Bank call.** "Next, we check risk and choose a bank. The bank adapter gets the card number from the vault and calls the bank. If the bank gives us a clear result, we update the payment and return it to the merchant."
>
> **Unknown result.** "If the bank times out, we don’t know whether it processed the payment. So we keep it pending and return 202. A worker checks the same bank later. We don’t switch banks unless we know the first bank could not have processed it."
>
> **Notification.** "When we save the final result, we also save an outbox event in the same transaction. A worker sends the webhook and retries if delivery fails. If other services need the event, we can add Kafka."
>
> **Next.** "That’s the main flow. Would you like me to go deeper on card security, payment recovery, or another part?"

**如何接追问：** 银行超时看 Q4；幂等看 Q2；capture/void 看 Q3；慢商户看 Q5；多区域看 Q6；完整步骤分别在 §4.5、§4.6 和 §4.8。面试官打断时，先回答他的问题，不必坚持讲完概览。

### 关键问题：短句回答

**Q1. 怎么开场？** `scope -> traffic -> latency -> consistency`

> "First, I want to confirm the scope. Are we only handling authorization, or do we also need capture and refund? How much traffic should we expect? I also want to agree on the latency target. For payment state, correctness comes first. Webhooks and reports can be updated later."

**Q2. 幂等和并发怎么处理？** `key -> unique constraint -> three results`

> "The merchant sends an idempotency key with each payment. We save the merchant id and the key with a unique constraint. If the same request is completed, we return the saved result. If it is still processing, we return 202. If the same key has a different request body, we return 409."

**Q3. Capture 和 void 同时到怎么办？** `payment -> operation -> reserve -> bank -> update`

> "I keep the payment and its operations separately. For a capture, I check the available amount and reserve it in a short database transaction. Then I call the bank without holding the database lock. If a void comes at the same time, I check the payment state and the pending amount. If the two operations conflict, I return 409. If the bank result is unknown, I keep the amount reserved and check the bank later."

**Q4. 银行超时可以换一家吗？** `prove -> fail over / unknown -> same bank`

> "I only switch banks if I can prove the first bank could not have processed the request. A connect timeout does not always prove that. If the result is unknown, I keep the payment pending and check the same bank. If the bank supports idempotent retries, I follow its rules and use the same reference."

**Q5. 一个商户 webhook 很慢怎么办？** `shared pool -> merchant limit -> backoff -> slow lane`

> "I use a shared worker pool and limit how many requests each merchant can use. If a merchant is slow, we retry with backoff. If needed, we move its events to a slow lane, so other merchants can still receive theirs. After too many failures, we alert and keep the event for investigation and replay."

**Q6. 全球多区域怎么处理？** `one writer -> failover -> bank still unknown`

> "I choose one region to update each payment. If that region fails, I first make sure the old region can no longer write before another region takes over. If I cannot do that safely, I pause that payment. A database lock cannot take back a bank request that was already sent, so I still need the bank's idempotency or a status check."

**卡住时用的短句：**
- "Let me start with the normal flow."（先讲正常流程）
- "The problem is that we don't know the result."（指出问题）
- "So I keep it pending and check it later."（说出决定）
- "The trade-off is that this adds more complexity."（说出代价）
- "Does this match what you had in mind?"（确认范围）

## 10. 待确认（不要编）

- [TODO] 你们实际的 vault、风控和 Bank Adapter 的做法，和上面是否一致。
- [TODO] 面试时的真实银行协议和风控接口，以面试官提供的为准。
- [TODO] "Bank Adapter 向 vault 换卡号"是本设计的假设，面试官可能有别的假设（例如银行直接接受 token），遇到时按对方的来。
