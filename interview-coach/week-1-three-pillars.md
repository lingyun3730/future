# 第 1 周：MySQL / Kafka / Redis 三件套强化周

目标：三样都达到“面试官连追三层还能接住”的程度，并且能在支付场景里用出来。
现状：Redis 笔记（java-interview/05-redis.md）概念清楚，需要补底层深度和追问；Kafka 笔记（04-kafka.md）覆盖面很全，需要补高可用细节、事务和场景题；MySQL 没有笔记，从零学，耗时最多。

## 每天 6 小时的结构

1. 热身 10 分钟：前一天内容的快问快答
2. MySQL 新学 2–2.5 小时：我详细讲，你记笔记到 notes/mysql-*.md，讲完我出 3–5 道检查题
3. 应用实战 1.5–2 小时：用当天知识点做一道支付场景设计或 SQL/逻辑题，我点评追问
4. Redis / Kafka 深挖 1–1.5 小时：对照已有笔记复习，我出深度追问，答不上来的进错题本
5. 收尾 20 分钟：更新错题本，写 3 行当天总结

## Day 2：索引基础 + Redis 底层结构 + Kafka 高吞吐

- MySQL：B+Tree 为什么适合做索引；聚簇索引与二级索引；回表与覆盖索引；最左前缀；索引下推；索引失效场景；联合索引顺序；唯一索引与普通索引（change buffer）；主键选型
- Redis 深挖：SDS、listpack、quicklist、intset、hashtable、跳表等编码；ZSet 为什么用跳表；单线程模型与阻塞点；IO 多线程做了什么
- Kafka 深挖：顺序写、page cache、零拷贝（sendfile）、批量与压缩、分区并行；segment 与稀疏索引
- 应用：给支付订单表和账务流水表设计索引；分析一条慢 SQL

## Day 3：事务与 MVCC + Redis 持久化/淘汰 + Kafka 可靠性

- MySQL：ACID；隔离级别；脏读、不可重复读、幻读；快照读与当前读；undo 版本链与 ReadView；RC 与 RR 的 ReadView 生成时机；幻读怎么解决
- Redis 深挖：RDB、AOF、混合持久化；fork 与写时复制；AOF 重写缓冲；过期删除（惰性加定期）；8 种淘汰策略；近似 LRU
- Kafka 深挖：ISR、HW 与 LEO、Leader Epoch；acks、min.insync.replicas、unclean leader election；消息不丢失三段链路
- 应用：余额并发扣减（条件更新、乐观锁、悲观锁对比）；同一笔扣款重复请求的幂等

## Day 4：锁 + Redis 高可用 + Kafka 消费

- MySQL：全局锁、表锁、意向锁、行锁、记录锁、间隙锁、临键锁、插入意向锁；死锁产生与排查；乐观锁与悲观锁
- Redis 深挖：主从复制（全量、增量、repl_backlog）；Sentinel 选主流程；Cluster（16384 slot、MOVED 与 ASK、gossip、故障转移、脑裂、hash tag）
- Kafka 深挖：Consumer Group 与 rebalance（Eager vs Cooperative Sticky、静态成员）；offset 管理；消费语义；重复消费来源
- 应用：库存防超卖，MySQL 并发扣减怎么加锁不超卖、不死锁

## Day 5：日志与复制 + 缓存一致性 + Kafka 事务/Outbox

- MySQL：redo log（WAL、buffer pool、checkpoint）、undo log、binlog（格式）、两阶段提交；主从复制、半同步、主从延迟、读写分离
- Redis 深挖：Cache Aside 时序问题、延迟双删、binlog 订阅删除；穿透/击穿/雪崩再深挖；热 key 与大 key 的发现和处理；多级缓存
- Kafka 深挖：幂等 producer（PID 与序列号）、Kafka 事务与 EOS、read_committed；Outbox / CDC；故障与重试导致乱序怎么处理
- 应用：支付回调处理系统（MySQL 状态机与唯一键 + Redis 防重 + Kafka Outbox）

## Day 6：优化与分库分表 + Redis 锁/限流 + Kafka 积压/延迟

- MySQL：explain 关键字段、慢查询、深分页、join、大事务、buffer pool、change buffer、分库分表、全局 ID、跨分片查询、在线扩容
- Redis 深挖：分布式锁（SET NX PX、Lua 释放、watchdog、Redlock 争议、fencing token、可重入）；事务、Lua、pipeline；固定窗口/滑动窗口/ZSet 限流实现
- Kafka 深挖：积压排查处理；死信、重试、延迟消息；消息丢失场景总表；Kafka / RocketMQ / RabbitMQ 对比
- 应用：秒杀与优惠券系统的库存扣减（Redis 预热 + Lua 原子扣减 + MQ 异步下单 + 幂等 + 限流）

## Day 7：综合验收

- 上午：MySQL + Redis + Kafka 混合快问快答 30 题（闭卷）
- 下午：60 分钟全链路设计模拟：设计跨境收单支付系统（含账本、回调、通知），必须用上三件套并说清取舍，我按 2-2 标准打分追问
- 晚上：错题全部重写一遍，更新 progress.md；确认第 2 周业务设计题前的薄弱点

## 笔记和产出

- notes/mysql-index.md、notes/mysql-mvcc.md、notes/mysql-lock.md、notes/mysql-log.md、notes/mysql-optimize.md
- 每天错题补进 progress.md 的错题本
- Redis / Kafka 的深度补充可以追加到原笔记末尾（java-interview/ 下），或写到 notes/ 里并注明对应章节
