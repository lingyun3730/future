# 项目 Story：支付记账数据 Kafka → HDFS ETL（含追问清单）

说明：以下基于你提供的真实描述整理；标 [待补充] 的地方需要你按真实情况填数字或事实，不要编造。

## 一、一句话版本（电梯陈述）

“支付记账数据以 Raft log 的形式保存在记账系统里，我负责把只读节点导出的 journal 数据经 Kafka 可靠地投递到 HDFS，供下游分析和对账使用：按 transaction_id 分区保序，生产者用 RF=3、min.insync=2、acks=all 和幂等生产者，消费端先落 HDFS 再手动提交，接受至少一次，用每日去重压缩任务处理重复和小文件，并跑每日对账任务比对 Oracle 与 HDFS 的数量，不一致告警。”

## 二、背景与目标

1. 记账系统的数据源：支付记账数据以 Raft log 形式存在，只读节点（read mode）能读取并序列化为 journal 数据；account entry 和 journal entry 两类
2. 问题：HDFS/数仓需要这些记账数据做分析与对账；不能影响在线记账写入，也不能丢数据
3. 目标：端到端不丢、可重放；同笔交易数据有序；重复可被消化；可发现差异

## 三、整体架构（口述时按这条线画图）

Raft 记账集群（写主 + 只读节点 read mode）
  → Exporter 服务（用 read client 读取 Raft log 并序列化为 journal）
  → Kafka（两个 topic：account entry、journal entry；各 5 个 partition；RF=3，min.insync.replicas=2；key = transaction_id）
  → Consumer（消费 journal，批量写入 HDFS，写完持久化后手动提交 offset）
  → HDFS（每日定时 batch job 去重 + 合并小文件）
  → 下游 Hive/Spark 分析
Oracle journal 表 ←（另一方数据源）→ 每日 recon job 比对 Oracle 与 HDFS 的 journal 数量，不一致告警

[待补充：两个 topic 的具体名称；每天数据量/QPS；HDFS 目录按什么分区；consumer 实例数；定时任务用什么跑]

## 四、关键设计决策和理由（面试时挑 3 个重点讲）

1. 为什么从 Raft log 导而不是直接查业务库
   - Raft log 是事实源、持久、可重放；只读节点隔离，不影响在线写入
   - 导出时要只读已提交（committed）的日志条目，配合 commit index 判断
   - 导出进度要持久化，重启能续传；重复导出靠下游去重兜底

2. 为什么 Kafka 在中间
   - 解耦导出和 HDFS 写入，削峰、缓冲、可重放；下游出问题不影响上游
   - 多个消费者组可独立消费（如实时链路和离线链路）

3. 分区与顺序
   - 按 transaction_id 做 key，保证同一笔交易的所有 journal 进入同一 partition，分区内有顺序
   - 5 个 partition：并行度上限是 5，[待补充：选择 5 的依据是吞吐还是拍脑袋，最好有估算]
   - 风险：分区扩容会改变 key 路由导致乱序，所以提前规划；单笔超大交易可能造成分区倾斜

4. 可靠性配置
   - RF=3：挂 1 个 broker 不丢
   - min.insync.replicas=2 + acks=all：写入必须至少 2 个同步副本确认；ISR 只剩 leader 时写入被拒绝（宁可暂时不可写，也不确认只存在一份的数据）
   - 幂等生产者：单分区单会话内重试不重复、不乱序
   - 另外要关闭不干净的 leader 选举，避免落后的副本当 leader 丢数据

5. 消费端语义：at-least-once
   - 先持久化到 HDFS，成功后再手动提交 offset
   - 崩溃场景：写完没来得及提交 → 重启后重复消费 → 产生重复数据，这是已知且可接受的
   - 幂等落盘：建议/如果你们做了，用“分区号 + offset 范围”或事务号+序号做确定性文件名，写临时文件再 rename，重试覆盖同一文件，避免重复

6. 每日去重与小文件合并
   - 重复来源：生产端重试（幂等生产者只能覆盖单会话）、消费端写后未提交就崩溃、rebalance、重放
   - 小文件来源：频繁刷盘/提交、多分区多消费者；小文件消耗 NameNode 内存和 HDFS 配额
   - 每天定时 batch job 去重（按业务主键）并合并小文件
   - 代价：数据有 T+N 的加工延迟；白天未压缩的数据下游要能容忍重复，或者只读压缩后的结果

7. 对账
   - 每日 recon job 对比 Oracle journal 数量与 HDFS journal 数量，不一致告警人工排查
   - 改进方向（面试加分）：数量相等不代表一致（可能一多一少抵消、可能值错），应该按主键做全量或抽样比对，加金额汇总/校验和、按小时或分区粒度；差异落差异表；支持按 offset 回放 Kafka 补数

8. 可恢复性
   - Kafka 保留期内：重置 offset 重放或按时间范围重放；重放产生重复由去重消化
   - 超出保留期：从 Raft log 回源重导
   - [待补充：Kafka 保留时间设了多久，是否覆盖补数窗口]

## 五、60 秒面试版本（中文口述）

“这个项目是把支付记账数据可靠地同步到 HDFS。源数据是记账系统的 Raft log，我们通过只读节点读已提交日志，由 exporter 服务序列化成 journal 投递到 Kafka。Kafka 分两个 topic：account entry 和 journal entry，各 5 个分区；以 transaction_id 为 key 保证同笔交易的 journal 在同一分区有序；副本数 3、min.insync.replicas 2、acks=all、开启幂等生产者，保证已确认的消息不丢、重试不乱序。消费端拉取 journal 批量写 HDFS，先落盘成功再手动提交 offset，所以是 at-least-once，可能产生重复；我们每天跑一个 batch job 做去重和小文件合并，解决 HDFS 小文件配额问题。另外每天跑对账任务，比对落入 Oracle 的 journal 数量和 HDFS 的数量，不一致就告警。整个链路保证端到端不丢、可重放，数据延迟在 [待补充] 以内。”

## 六、高频追问与回答要点

### 源与导出
1. 为什么读 Raft log 不读在线库？→ 事实源、持久可重放、只读节点隔离不影响在线写入
2. 怎么保证不导出未提交的数据？→ 只读 committed entries（按 commit index）
3. exporter 挂了怎么办？→ 导出进度持久化，重启从上次位置续读；重复由下游去重
4. read mode 落后或延迟对导出有什么影响？→ 监控导出 lag，保证在 SLA 内

### Kafka
5. 为什么 5 个分区？→ 并行度上限；[待补充：按数据量估算或实际原因]
6. key 用 transaction_id 的原因和风险？→ 保序；热点大交易可能倾斜，可监控和拆分
7. 为什么 RF=3、min.insync=2、acks=all？→ 三者组合含义、ISR 只剩 leader 时写入失败、宁可不可用不丢数据
8. 幂等生产者的作用范围？→ 单分区单会话内去重、防乱序；跨会话或消费端仍要幂等
9. 两个 topic 之间怎么保证一致/顺序？→ 各自按 transaction_id 分区有序；跨 topic 无全局顺序，下游按 transaction_id 关联；如果要求原子写两个 topic，用 Kafka 事务
10. 生产端失败重试怎么处理？→ acks=all 失败说明未确认，重试；配合回调记录错误和告警

### 消费与 HDFS
11. 重复数据怎么来的？→ 生产重试、消费端提交前崩溃、rebalance、重放
12. 怎么避免重复和丢？→ at-least-once + 确定性文件名/临时文件原子 rename + 去重任务；offset 处理成功才提交
13. 小文件怎么治理？→ 增大批量提交、按大小/时间滚动；每日 compaction 合并
14. consumer 挂掉或缩容会怎样？→ rebalance，分区重新分配，未提交部分重复消费，靠幂等文件去重
15. HDFS 写一半失败怎么办？→ 写临时文件、校验、成功再 rename，失败重试

### 数据正确性与对账
16. 只对数量有什么漏洞？→ 一多一少抵消、金额错误查不出；应该做 key 级、金额级比对
17. 对账不一致怎么处理？→ 告警、人工定位、按 offset 或 Raft log 回放补数、去重后重跑对账
18. 端到端可能丢在哪一步？→ 源到 exporter（可重读）、exporter 到 Kafka（acks=all 未确认则重试，offset 不前进）、Kafka 到 HDFS（未提交则重读，保留期内可回放）
19. 数据延迟和新鲜度是多少？→ [待补充]

### 容量、运维、演进
20. 流量涨 10 倍怎么办？→ 提前规划更多分区或新建 topic 双写迁移、扩消费者、批量写入、compaction 调度错峰
21. 监控哪些指标？→ 导出 lag、生产错误率、消费 lag、HDFS 写入失败率、文件数、对账差异、任务耗时
22. 如果重做会改什么？→ 确定性文件命名让落盘天然幂等；对账升级为主键+金额级；增加事务或统一 topic 减少跨 topic 协调

## 七、面试前必须核对/补充的事实清单

- 两个 topic 名称、消息 key、分区数选择依据
- 每日 journal 数据量、峰值 QPS、消息大小
- exporter 的导出进度存在哪、如何续传
- consumer 数量、HDFS 文件格式与滚动策略、提交间隔
- batch job 去重键是什么、用什么引擎、数据延迟 T+N
- Kafka 保留时间、回放/补数实际操作
- Oracle journal 数据怎么来的、recon job 比对细节和 SLA
- 有没有真实事故：对账发现过差异吗？怎么补的？这是最好的项目故事素材

## 八、已确认事实补充（2026-12-20）

- Topic：按用途命名 account entry、journal entry 两个 topic；分区数 5 是内部 Kafka 平台建议值，目的是提高并行度
- key = transaction_id；单笔交易的 journal/account entry 只有 2–10 条，分布均匀，不会造成热点 key
- 数据量：每天几千万条 journal，单条约几百字节（约 9GB/天原始量级）；峰值未精确估算，Kafka 削峰、消费端固定 batch 拉取
- 导出进度（offset）存在 etcd，投递 Kafka 成功后才更新；重启从 etcd 加载上次位置续传；崩溃窗口内会重复少量数据，由下游去重兜底；多实例靠 etcd 租约单活（或分片），需防旧 leader 脑裂重复投递
- 消费端：一个 app，9 个实例，但只有 5 个分区，同时活跃 5 个、其余空闲待命（HA 冗余）；Parquet 格式；目录按 /account_entry/date/hour 分区（按数据自带时间）
- 消费批量：达到 1000 条或 1 分钟发车；每批写成功后提交一次 offset；崩溃最多重复一小批
- 重复不会跨小时：数据按事件时间的 date/hour 分区，重放仍落同一小时目录
- 去重键：transaction_id + index（两种数据都有，可唯一确定一条分录）
- 压缩任务：Hive 每小时读入内存去重合并，机器内存要求高但够用；失败可重跑、支持断点恢复；下游 job 与 compaction job 串联，保证 compaction 期间数据可读；现已升级 Iceberg，由表格式提供去重（指定去重键）和 compaction 能力
- Oracle：另一条 dumper 线读 Raft log 写 Oracle（满足 audit 要求），本人未参与
- 对账：每天 recon job，利用 Raft log 中 command id 单调连续的特性，比对双方最新 command id 是否一致、区间内是否有洞（缺失的 command id）
