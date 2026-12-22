# 简历深挖思维导图（基于 resume-lintao-en.tex）

## 0. 总览

- 身份定位：7+ 年 eBay Payments 后端，FX / accounting / reconciliation / financial reporting；2024.04 起 MTS-1（Staff Engineer I），带跨团队交付
- 技能：Java、Spring Boot、多线程、SQL、Kafka、etcd；数据侧 Scala、Spark、HDFS、Hive、Parquet
- 主线故事：钱怎么从“汇率报价 → 买家支付 → 记账 → 对账 → 报表”流转，我沿着资金链路逐层负责
- 优先级（结合字节国际支付全球网络 JD）：
  - P0（必须能讲 10–15 分钟、扛住三层追问）：
    1. FX Platform and Rate Caching（FXCenter / 客户端库 / 两级缓存 / FX Core）
    2. Buyer FX & FX Revenue Optimization（InHouse Buyer FX / Dynamic Pricing / 42 国家地区扩展）
    3. Payment Accounting Data Pipeline（Kafka → HDFS，已有完整 story 文件）
    4. AI-Assisted Engineering（Claude Code / Copilot / Skills / MCP）
  - P1（准备好 3–5 分钟版本和 1 个故事）：
    5. Easy Finance Service（会计变更审批 + FAS 配置自动化）
    6. Spark-Based Financial Reporting（账龄报表 + 性能调优）
    7. Fund Management Platform（规则化资金分配，原子性/幂等/实时）
    8. Financial Reporting Subsystem（多线程 + etcd 分布式报表生成）
    9. Accounting System Migration（新旧系统余额对账）
  - P2：Morgan Stanley 实习（除非被问，一句话带过）

## 1. [P0] FX Platform and Rate Caching（2024–2026，MTS-1）

- 一句话：公司级共享汇率服务，聚合多家汇率供应商，给全公司 FX 应用提供汇率查询和金融计算
- 分支 A：FXCenter（共享汇率服务）
  - 多供应商接入、汇率数据结构、报价有效期、异常/降级
  - 追问：多供应商怎么选/怎么合并？供应商挂了怎么办？报价过期怎么处理？
- 分支 B：客户端集成库
  - 封装接入复杂度，统一缓存、刷新、降级
  - 追问：库的接口设计？升级与兼容？使用方接入成本？
- 分支 C：两级缓存（简历核心亮点，和你之前讲过的本地不可变快照对应）
  - 客户端本地缓存承接绝大多数查询；服务端缓存支撑客户端刷新，不全量打 DB
  - 技术点：本地缓存加载/刷新、不可变快照 + volatile 原子替换、完整性校验、TTL、版本号/变更通知、singleflight 防击穿、服务端缓存选型（Redis？）
  - 追问：一致性和时效怎么保证？变更如何让所有实例秒级收敛？缓存击穿/雪崩？缓存挂了降级？命中率/延迟/QPS 数字？
- 分支 D：FX Core
  - 集中化金融 FX 计算：多币种换算、舍入规则、精度（BigDecimal）、费用/加价、审计
  - 追问：金额精度怎么保证？汇率锁定和生效时间？和报价链路怎么一致？
- 待补数字：QPS、缓存命中率、延迟、供应商数量、币种对数量、可用性指标
- 可能被追问的八股连接：缓存一致性、Redis 高可用、并发容器、不可变对象、BigDecimal/舍入、分布式锁是否需要

## 2. [P0] Buyer FX & FX Revenue Optimization（2024–2026，Engineering Lead）

- 一句话：主导买家侧 FX 能力上线和两个增收项目，覆盖需求、架构、开发、测试、上线全流程
- 分支 A：InHouse Buyer FX Enablement
  - 业务：买家以本地货币支付，由平台做 FX 换算而不是发卡行；报价 → 锁汇 → 支付授权 → 清算/入账
  - 技术：报价/锁汇流程、汇率来源与时效、支付编排、幂等、与渠道/账务对接、灰度上线
  - 追问：报价和扣款汇率如何一致？锁汇过期怎么办？退款/撤销按哪个汇率？失败补偿？
- 分支 B：Dynamic Pricing（动态定价）
  - 规则/因子（币种对、支付方式、地区、成本/收益目标）、配置化、生效与回滚、审计、A/B 或灰度
  - 追问：规则怎么下发和热更新？如何防错价？风控和人工审批？
- 分支 C：Payment Currency Expansion（扩展到 42 个国家和地区）
  - 多币种精度和舍入、本地支付方式、监管/合规差异、配置驱动上线、批量测试和灰度
  - 追问：42 个国家怎么排期和分批上线？踩过哪些本地化坑？怎么回滚？
- 分支 D：跨团队领导
  - 与美国 PM、domain engineer 对齐方案和依赖，管理风险与排期
  - 追问：团队冲突怎么解决？进度延误怎么处理？你个人最大的贡献是什么？
- 待补数字：覆盖国家数、交易量、收入提升、上线周期、参与团队
- 提示：这里体现 2-2 的 ownership 和 cross-team influence，每题都准备一个 STAR 小故事

## 3. [P0] Payment Accounting Data Pipeline（2021–2024）

- 完整 story 和追问清单见 projects/ledger-kafka-hdfs-etl-story.md
- 简历三行：Kafka 消费记账数据落 HDFS（Parquet）；定义 Hive 表结构和分区；Parquet 文件合并与对账批处理
- 深挖关键词：Raft log → exporter → Kafka（RF=3/min.insync=2/acks=all/幂等 producer）→ consumer 写 HDFS（at-least-once）→ 每日去重压缩（Hive → Iceberg）→ command id 对账
- 提醒：简历写“Designed and implemented”，面试时要把“读 Raft log 到 Kafka”这段是自己的核心贡献讲清楚

## 4. [P0] AI-Assisted Engineering（2024–2026）

- 一句话：用 Claude Code、GitHub Copilot、Skills、MCP 搭建开发工作流和 agent
- 深挖点：
  - 具体做了什么：哪个环节提效（编码、测试生成、代码评审、文档、查询分析、内部工具接入）
  - MCP 集成：接了哪些系统/工具？权限和边界？数据安全与合规（代码/财务数据不出安全边界）
  - 质量和风控：AI 生成代码的审查、测试门禁；在资金安全要求高的金融场景怎么用
  - 量化：节省时间、采用人数、工具调用量 [待补充]
- 追问：举一个最成功的例子？失败案例？怎么保证 AI 不生成有资金风险的代码？
- 适配 JD：JD3 明确提到“探索 AI Coding 在资金安全要求严格的金融领域的实践”，这是差异化亮点

## 5. [P1] Easy Finance Service（2021–2024）

- 一句话：让财务/会计团队提交和审批会计变更，满足合规要求，并对接 FAS 自动生成会计配置
- 深挖点：审批工作流状态机、角色权限和职责分离、审批留痕/审计、并发审批、幂等、配置翻译和校验、与 FAS 集成失败处理、配置版本和回滚
- 追问：合规要求具体是什么？审批流程怎么保证不可绕过？FAS 接口失败或返回异常怎么处理？

## 6. [P1] Spark-Based Financial Reporting（2021–2024）

- 一句话：用 Scala/Spark/Hive 生成支付账龄报表，并调优报表性能
- 深挖点：账龄分桶口径、数据模型、大表 join、数据倾斜、分区裁剪、shuffle 优化、缓存复用、性能提升前后数字
- 追问：数据量多大？慢在哪？怎么定位和调优？数据延迟和准确性怎么保证？

## 7. [P1] Fund Management Platform（2019–2021）

- 一句话：基于规则的资金分配平台，保证原子性、实时处理和幂等
- 深挖点：规则引擎设计、资金分配流程、原子性实现（本地事务/补偿/幂等键）、异常和重试、审计
- 追问：规则冲突怎么办？分配过程中部分失败？怎么防重复分配？和账务系统怎么一致？
- 提示：这是清结算方向的直接素材，值得补充成完整 story

## 8. [P1] Financial Reporting Subsystem（2019–2021）

- 一句话：FAS 的报表子系统，支持交易查询、实时和批量财务报表；用可故障转移的 Java 多线程框架 + etcd 服务注册分发报表生成任务
- 深挖点：任务拆分和线程池模型、失败转移和重试、etcd 注册/租约/选主、重复任务防重、报表生成性能、生产维护
- 追问：怎么保证任务只被执行一次？节点挂了怎么转移？etcd 和 ZK 对比？线程池参数和拒绝策略？
- 对应材料：TasCreed（无 leader 分布式任务执行框架，Java/Spring Boot + etcd lease/心跳，at-least-once + 幂等），详细 story 和架构图见 projects/tascreed-story.md、projects/tascreed-diagrams.md（从 round-1 迁入）
- 注意：个人贡献按笔记口径说“重度使用者 + 调试中发现无限 retry 问题，在框架里加指数退避重试策略和 kill API；团队随后做了带权限的 portal 集中监控和 kill”，不要说框架是自己设计的（开源作者是 Lionel Liu）；[待补] 项仍需补真实数字和事件

## 9. [P1] Accounting System Migration（2019–2020）

- 一句话：参与 FAS 从旧系统迁移到新系统，负责新旧系统账户余额对账
- 深挖点：迁移方案（双写/影子读/灰度切换）、对账口径和频率、差异分类和处理、回滚和兜底、上线验证
- 追问：迁移期间怎么保证不停机不出错？差异怎么发现和修？

## 10. 简历风险与要补的故事

- 总述句里写了 Payment Graph、payment routing、payment gateways，但下面没有对应项目 bullet —— 面试官可能追问，要准备各 1–2 分钟说明，或者考虑精简总述句
- 数字类缺口：FX 缓存 QPS/命中率/延迟、Buyer FX 交易量和收入、42 国家上线节奏、ETL 延迟、Spark 性能提升、AI 工具提效数据
- 每个 P0 项目准备：60 秒版本、3 分钟版本、1 个 STAR 故事（冲突/故障/取舍）、2–3 个可被追问的技术深挖点
- 与八股连接：FX 缓存 ↔ Redis/缓存一致性/并发；ETA ↔ Kafka 幂等/不丢；Fund Management ↔ 原子性/幂等；报表框架 ↔ 线程池/etcd
- 自我介绍里把“支付全链路 + FX + 跨境”串起来，正好对上国际支付全球网络 JD

## 11. 参考材料

- projects/reference-round1/：上一轮面试（round-1）整理的旧版故事，仅作参考素材：fxcenter-story.md、buyer-fx-story.md、easyfin-story.md、ai-workflow-story.md。字节版以本轮重新梳理的 story 为准
- 本轮已梳理：fxcenter-story.md、buyer-fx-inhouse-migration-story.md、ledger-kafka-hdfs-etl-story.md、tascreed-story.md + tascreed-diagrams.md
- 本轮待梳理：FX Revenue Optimization（Dynamic Pricing、Payment Currency Expansion 42 国家）、AI-Assisted Engineering、Easy Finance Service、Fund Management Platform、Accounting System Migration、Spark 报表、Payment Graph/routing/gateways
