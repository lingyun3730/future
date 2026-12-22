# 项目 Story：InHouse Buyer FX Enablement（Adyen Buyer FX → In-house 迁移）

## 一、一句话版本

eBay 为买家提供本币支付和换汇服务并收 markup；Buyer FX 有 processor 换汇和 in-house 换汇两种模式，processor 模式要付 FX cost。我作为 leader，主导把 Adyen 的 card 交易中符合条件的币种从 processor Buyer FX 迁移到 In-house Buyer FX，覆盖方案设计、跨系统改造推进和上线协调，对买家完全透明，核心收益是降低 FX cost。

## 二、背景

- Buyer FX：买家以本币支付，eBay 做换汇并加 markup 赚取收入
- 两种模式：
  1. Processor FX：processor 负责换汇，eBay 不做 FX trade，但向 processor 支付 FX cost
  2. In-house Buyer FX：processor 只收买家支付的币种，eBay 自己与 vendor 做 FX trade
- 目标：尽可能把可行币种迁到 in-house，减少付给 processor 的 FX cost
- 起点：最初只有 Adyen 作为 card transaction processor，项目是把 Adyen Buyer FX 迁到 in-house；我是 migration leader，负责设计、推进和协调上线
- 结果：买家侧透明，报价不变 [待补充：迁移币种数、国家数、时间、成本节省]

## 三、改动范围（端到端，只涉及后端）

1. Processor merchant account 配置
   - 存在两个 merchant account，部分 entity 可复用已有 merchant account，部分需新建（取决于 processor 支持情况）
   - 迁移实质是把币种从一个 merchant account 迁到另一个
   - 系统最初不支持 In-house Buyer FX，需要补齐配置和能力
2. Inbound gateway / Outbound gateway
   - 评估并改造是否能处理这些 merchant account 的请求，特别是特定币种的处理（如币种精度、特殊币种）
3. Payment Graph（路由核心）
   - 决定请求发往哪个 merchant account，需要维护正确的 mapping 关系
   - 向下游记账和 recon 系统提供 Hint，用于调整记账和 recon 逻辑
4. Accounting / Reconciliation
   - In-house FX 有新的记账需求，部分 data point 的计算公式变化
   - recon 依赖 Payment Graph 的 Hint 调整对账逻辑
5. Vendor FX trade
   - 复用 seller FX 的 trade 流程（eBay 与 vendor 做 FX trade），只需测试
   - 按 journal type 做好分账，保证有充足资金 payout 给 seller

## 四、设计亮点（面试主动说）

1. 对买家完全透明：报价不变、前端无改动，只改后端配置和链路，降低上线风险
2. 配置驱动 + 路由映射：通过 Payment Graph 维护 merchant account mapping，下游通过 Hint 感知变化
3. 复用已有能力：FX trade 复用 seller FX 流程，不重复造轮子，只补分账和对账适配
4. 端到端一致性：支付路由、网关、记账公式、对账、seller 资金分账一起改，体现跨系统交付能力
5. 领导力：作为 leader 协调多方、识别依赖、推进上线

## 五、60 秒口述版本

“Buyer FX 是 eBay 给买家提供的本币支付换汇服务，有两种模式：一种交给 processor 换汇，我们要付 FX cost；一种是我们自己做 In-house，processor 只收买家币种，我们和 vendor 做 FX trade。我主导了 Adyen Buyer FX 到 In-house 的迁移，把能做 in-house 的币种都迁过去。对买家完全透明，报价不变。改动是端到端的后端改造：迁移涉及 processor merchant account 的配置和币种归属调整，inbound/outbound gateway 要支持新 merchant account 和特定币种；核心是 Payment Graph 里请求到 merchant account 的映射，并向记账和对账系统输出 Hint，驱动它们的记账公式和对账逻辑调整；FX trade 复用 seller FX 的流程，按 journal type 分账保证 seller payout 资金充足。我负责整体设计、跨团队协调和上线推进。”

## 六、高频追问（待准备答案）

1. 迁移规模和结果：迁移了多少币种/国家、时间跨度、涉及哪些团队、节省多少 cost、成功率/拒绝率变化
2. 上线策略：按币种/entity 分批灰度？配置开关怎么控制？出问题怎么快速切回旧 merchant account？回滚预案是什么？
3. Payment Graph 的 mapping 怎么维护、怎么保证一致？Hint 的数据结构是什么？下游如何消费？改了 mapping 后记账/对账如何同步切换？
4. 为什么有的 entity 复用 merchant account，有的要新建？取决于 Adyen 什么限制？涉及法律实体、结算币种、资质？
5. Inbound/Outbound gateway 具体改了什么？特定币种处理有哪些坑（零小数/三位小数币种、舍入、限额）？
6. Accounting 具体哪些 data point 公式变了？新记账分录是什么？如何验证公式正确、如何和历史数据对账？
7. “保证有充足的钱 payout 给 seller”具体机制？FX trade 的时机、资金池、分账规则、流动性风险怎么管？
8. 测试策略：端到端如何测？支付、退款、拒付、部分退款在 in-house FX 下怎么处理？如何做账务重算核对？
9. 项目推进：最大风险/阻塞是什么？怎么协调跨团队依赖？有没有延期或冲突怎么解决？
10. 如果重做会改进什么？

## 七、灰度、切流与 Traffic Controller（已确认，核心亮点）

- 灰度发布：按 entity 和币种分批推进
- 关键难题：如何验证迁移配置对 processor 真正生效，尤其是小币种——线上没有这么多小币种的卡，无法真实发起交易做测试
- 解决方案：Traffic Controller（基于 token 的 smoke testing 机制）
  - 与 Payment Graph 集成；工作线程（working thread）拿到 token
  - 在路由之前拦截对应交易，使其走 migration 的新配置（新 merchant account）
  - 通过线上真实交易验证 processor 是否按约定处理，支持对 200+ currency pairs 做 smoke test
  - 只有某个 currency pair 完成端到端验证后，才正式切真实流量
- 切流量与回滚：正式切换和回滚都是修改 merchant account mapping 表即可，无需发版
- 待确认细节：token 的生成方/携带方式/TTL/是否一次性；被捕获交易是真买家交易还是测试交易，如何保证用户无感、不产生资金损失；验证覆盖哪些环节（授权、清算、记账、对账、退款）

## 八、Traffic Controller 追问预演

1. token 生命周期：谁生成、怎么附着到交易上、有效期多久、能否复用、用完如何清理、并发下怎么保证只有目标交易命中
2. 拦截点：Payment Graph 路由之前哪个环节拦截？token 与交易如何绑定（币种/entity/金额）？失败时怎么走默认路径？
3. 安全与隔离：会不会误伤正常买家交易？如何防止 token 被滥用把真实流量切到未验证配置？审计和监控怎么做？
4. 验证闭环：验证什么（processor 受理/拒绝、结算币种、手续费、账务分录、对账）？测试交易后续怎么处理（取消/退款/不入账）？
5. 为什么不用 sandbox 或直接切灰度流量测？→ 小币种真实卡不可得，sandbox 与生产行为可能不一致；真实路由验证最可信
6. 灰度策略细节：先哪些 entity/币种？判定通过的标准是什么？观察多久？回滚阈值？

## 九、Traffic Controller 实现细节（已确认）

- token 通过 UI 投放，每个 currency pair 先放一个
- token 存储在一个内部自研的 Raft 强一致 KV store（类似简易版 etcd），保证 token number 的强一致读写
- 两种消费模式：
  - 乐观模式：适用于流量小的币种对。working thread 先 pick up token，真正处理完匹配交易后再更新 token number。原因：流量太小，无法预知哪个 thread 会碰到符合条件的交易；不立即更新可以减少 token 被提前占掉却等不到交易的浪费
  - 悲观模式：working thread pick up 后立即更新 token number（强一致 CAS），即使还没遇到交易；适用于流量大的币种对，保证同一 token 不会被多个线程同时消费
- 被捕获的是真实线上流量，买家会正常付款；影响面控制为每个 currency pair 仅影响一条 transaction
- 目的：让这一条真实交易走 migration 的新 merchant account 配置，验证 processor 端到端按约定处理

## 十、对这个机制的追问预演（需准备答案）

1. token number 的更新是 CAS/事务吗？Raft KV 提供什么接口保证并发唯一消费？
2. 乐观模式下两个 thread 同时读到同一 token 怎么办？低流量下概率多低？影响面多大？有没有事后校验/补偿？
3. working thread pickup 后崩溃或长时间没遇到匹配交易，token 会怎样？有没有租约/超时回收？
4. 被路由到新配置的那条真实交易如果失败，买家体验如何处理？是否有自动 fallback 到旧配置、取消或退款？
5. 为什么用内部 Raft KV 而不是 DB/Redis？强一致 + 低延迟 + 内部基础设施；讲清取舍
6. 200+ 币种对的 smoke test 如何调度和追踪进度？UI 上怎么展示每个 pair 的状态？
7. 验证完成后如何清理 token？如何防止配置残留导致后续流量误走新配置？

## 十一、Traffic Controller 追问答案（已确认）

- Raft KV 支持 CAS，以及 get、put、deduct（扣减）、increase、delete 等原语
- 默认用悲观模式；只有悲观模式拦截不到交易（历史流量太低）时才切到乐观模式；基于历史流量估计，谨慎使用乐观模式，允许 overshoot
- token 浪费可以接受：看到没消费掉就补一个
- 被拦截交易失败：token 作废；上游重试会走回旧配置；错误日志被捕获用于分析
- token 按需配置、每次一个；不需要清理——每个 token 要么处理成功，要么失败，要么因机器重启丢失；不分发多余 token
- UI 展示 token number、working thread、对应日志链接等信息，便于 triage
