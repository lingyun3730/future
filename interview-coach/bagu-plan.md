# 八股（基础知识）每日模块

定位：每天 40–50 分钟。目标是能用“是什么 → 原理和为什么 → 对比取舍 → 坑和失效场景 → 在系统设计里怎么用”讲 2 分钟，不是背结论。

资料：
- 已有的 java-interview 笔记直接用来复习：01-multithreading、02-hashmap、03-jvm、04-kafka、05-redis
- 缺口：MySQL、网络与 OS、分布式基础。由我讲并出追问，你的新笔记放在 system-design-coach/notes/
- 每天形式：前一天内容 5 道快问快答 → 当天模块精读/听讲 → 我出 5–8 道追问 → 答不上来的进错题本
- 如果当天系统设计实战超时，八股压到 30 分钟只过错题，不整块取消

## 21 天安排

第 1 周

- Day 2  MySQL 索引：B+Tree 为什么适合索引；聚簇索引 vs 二级索引；回表与覆盖索引；最左前缀、索引下推（ICP）、索引失效场景（函数、隐式类型转换、前导模糊、OR、不满足最左）；唯一索引 vs 普通索引（change buffer）；自增主键 vs UUID；联合索引顺序
- Day 3  Redis 数据结构与线程模型（复习 05-redis.md）：SDS、quicklist、listpack、hashtable、intset、跳表；ZSet 为什么用跳表；单线程 + IO 多线程；为什么快；阻塞命令（keys、大 key 删除、flush）
- Day 4  MySQL 事务与 MVCC：ACID；隔离级别与脏读、不可重复读、幻读；快照读 vs 当前读；undo 版本链 + ReadView；RC 与 RR 的 ReadView 生成时机；间隙锁 / 临键锁怎么解决幻读
- Day 5  MySQL 日志与锁：redo log（WAL、buffer pool、checkpoint）、undo、binlog；两阶段提交；主从复制、半同步、主从延迟与读写分离；行锁、表锁、意向锁、记录锁、间隙锁、临键锁；死锁与排查
- Day 6  Kafka（复习 04-kafka.md）：高吞吐原因（顺序写、page cache、零拷贝、批量、压缩）；acks、min.insync.replicas、ISR、HW/LEO、Leader Epoch；幂等 producer 与事务；rebalance 与消费协议；消息积压处理；消息丢失和重复的场景清单
- Day 7  周测 1：MySQL + Redis + Kafka 混合快问快答 30 题，错题重写一遍

第 2 周

- Day 8  Redis 持久化与高可用：RDB、AOF、混合持久化、fork 与写时复制、AOF 重写；过期删除（惰性 + 定期）；8 种淘汰策略；主从复制全量/增量、repl_backlog；Sentinel；Cluster（16384 slot、MOVED/ASK、gossip、故障转移、脑裂）
- Day 9  Redis 缓存与锁：穿透、击穿、雪崩、一致性、热 key、大 key；SET NX EX、Lua 原子性、pipeline；Redisson watchdog、Redlock 争议；结合秒杀和优惠券场景讲
- Day 10 MySQL 优化与分库分表 + ES 基础：explain 关键字段、慢查询、深分页、join、大事务、buffer pool；分库分表、全局 ID、跨分片查询、在线扩容；ES 倒排索引、近实时刷新、分片、与 MySQL 数据同步
- Day 11 分布式基础：CAP / PACELC / BASE、一致性模型；2PC、TCC、Saga、本地消息表、Outbox；分布式 ID、限流算法、一致性哈希、幂等
- Day 12 Java 并发（复习 01-multithreading.md、02-hashmap.md）：线程池参数与拒绝策略、阻塞队列；synchronized 锁升级；ReentrantLock / AQS；volatile、CAS、ABA；ConcurrentHashMap；ThreadLocal；可见性与有序性
- Day 13 周测 2：Day 8–12 内容混合快问快答 30 题，错题重写
- Day 14 JVM（复习 03-jvm.md）：内存区域、对象创建与布局、GC 算法与分代、CMS / G1 / ZGC 关键差异、类加载与双亲委派；排查工具 jps、jstack、jmap、Arthas；OOM 和 CPU 飙高排查思路

第 3 周

- Day 15 网络基础：TCP 三次握手、四次挥手、TIME_WAIT 与 CLOSE_WAIT、滑动窗口与拥塞控制、keep-alive；HTTP / HTTPS / TLS 握手、HTTP 1.1 vs 2 vs 3、长轮询 / SSE / WebSocket；DNS、CDN
- Day 16 OS 与 IO 模型：进程、线程、协程、上下文切换、用户态与内核态；阻塞 / 非阻塞 / IO 多路复用，select、poll、epoll 区别；零拷贝、page cache；虚拟内存
- Day 17 分布式系统专题：Raft 选主、日志复制、任期号；Quorum；脑裂；多地域部署、单元化、数据合规；熔断限流降级、注册中心、RPC 原理
- Day 18 八股综合测验（弱项优先 30 题）
- Day 19 只过错题本（配合项目深挖模拟）
- Day 20 八股综合测验 2（配合全真模拟 4）
- Day 21 错题总回顾 + 面试前速记清单
