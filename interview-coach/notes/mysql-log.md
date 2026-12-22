# MySQL 日志与主从复制（Day 3 续 / Day 5 内容提前）

## 一、三种日志总览

1. undo log（InnoDB 引擎层，逻辑日志）
   - 记录旧版本（update 记旧值，delete 记被删行，insert 记反向删除）
   - 作用：事务回滚（原子性）、MVCC 版本链（上一讲的版本链就是它）
   - 存放在 undo 表空间；不再被任何 ReadView 需要时由 purge 线程清理
2. redo log（InnoDB 引擎层，物理日志，记录“哪个数据页做了什么修改”）
   - 作用：崩溃恢复、持久性（Durability），WAL 机制的核心
   - 固定大小，循环写（write pos 写指针 / checkpoint 擦除指针）
3. binlog（Server 层，逻辑日志，所有存储引擎通用）
   - 记录所有变更事件的逻辑日志，追加写不覆盖
   - 作用：主从复制、数据恢复/时间点恢复、CDC 数据订阅（Canal 等）
   - 格式：STATEMENT / ROW（8.0 默认，记录每行变更前后的镜像）/ MIXED

## 二、为什么需要 redo log：WAL 与脏页

- 数据页在 buffer pool 中修改，修改后的页是脏页，还没写回磁盘
- 如果每次提交都刷脏页：一个事务可能改很多页、而且是随机 IO，性能极差
- WAL（Write-Ahead Logging）做法：先顺序写 redo log 到日志文件，脏页交给后台线程异步刷盘
- 崩溃后重启：从 checkpoint 开始重放 redo log，恢复所有已提交但还没刷盘的修改
- 循环写机制：
  - write pos 不断前移，checkpoint 记录“哪些脏页已经刷盘，日志可以擦除”
  - write pos 追上 checkpoint 说明 redo 日志满了，必须推进 checkpoint（触发刷脏页），此时写入会变慢/阻塞，表现为性能抖动
  - redo 日志文件设置太小会导致 checkpoint 频繁推进，写入抖动；常见 4 个文件共 1–4GB
- 细节：刷脏页前先写 doublewrite buffer（双写缓冲），防止半页写（页只写了一半就断电），redo 无法恢复半页，需要 doublewrite 恢复完整页

## 三、binlog 与两阶段提交（2PC）

为什么 binlog 要和 redo log 一致：
- redo log 决定主库崩溃恢复后的数据；binlog 决定从库重放后的数据；两者不一致会导致主从数据不一致
- 一个事务同时涉及引擎层的 redo 和 Server 层的 binlog，必须保证“要么都生效，要么都不生效”

两阶段提交流程（事务提交时）：
1. 写 redo log，状态 prepare
2. 写 binlog（完整事务，带 XID）
3. 写 redo log，状态 commit

崩溃恢复时判断：
- redo 为 prepare 状态，binlog 中没有这个事务（binlog 不完整）→ 回滚
- redo 为 prepare 状态，binlog 中有完整事务 → 提交（相当于补 commit）
- redo 为 commit 状态 → 直接提交
- 结论：binlog 是事务是否提交的最终凭证，两边结果一致

刷盘参数（面试必问）：
- innodb_flush_log_at_trx_commit：
  0：提交时不刷盘，后台线程每秒把 redo buffer 写盘并 fsync；宕机最多丢 1 秒
  1：每次提交都写盘并 fsync；最安全（默认）
  2：每次提交 write 到操作系统缓存，不 fsync；后台每秒 fsync；MySQL 进程崩溃不丢，操作系统/机器掉电可能丢 1 秒
- sync_binlog：
  0：binlog 交给操作系统管理，可能丢
  1：每次提交都 fsync binlog，最安全
  N：累积 N 个事务再 fsync 一次，兼顾性能与风险
- “双一”配置：innodb_flush_log_at_trx_commit=1 且 sync_binlog=1，每次提交两次 fsync，能保证主库不丢数据、主从不丢事务，但吞吐最低
- 组提交 group commit：把多个事务的 redo/binlog 刷盘合并成一次 fsync，提高并发吞吐

## 四、主从复制原理

三个线程：
1. 主库 binlog dump 线程：把 binlog 推给从库
2. 从库 IO 线程：接收 binlog，写入 relay log（中继日志）
3. 从库 SQL 线程：读取 relay log 并重放
（5.7+ 支持并行复制，多个 SQL 线程重放）

流程：
1. 从库 IO 线程连上主库，上报自己的位点（或 GTID）
2. 主库 dump 线程从该位点开始推送 binlog
3. 从库写 relay log
4. 从库 SQL 线程重放，更新本地数据
5. 从库再上报新的位点，循环

复制模式：
- 异步复制（默认）：主库提交后不等从库；主库宕机时还没推过去的事务丢失，可能丢数据
- 半同步复制：主库提交后等至少一个从库确认收到 binlog 才返回成功；丢了也能从其他节点找回，但有超时退化机制
- 全同步 / 组复制（MGR）：基于 Paxos，多数派确认
- GTID：每个事务有全局唯一 ID，主从切换不用找位点，恢复和运维简单

主从延迟的原因：
1. 主库并发写、从库单线程重放（或并行度不够）
2. 大事务、大 DDL、大批量更新，从库重放耗时长
3. 从库机器差、有额外读压力
4. 网络延迟

主从延迟的解决和影响：
- 读写分离后“刚写就读不到”：写后强制读主、关键业务读主、缓存补偿、等待位点 WAIT_FOR_EXECUTED_GTID_SET
- 避免大事务，拆小；加索引减少重放时间；开并行复制
- 监控 Seconds_Behind_Master、GTID 差距
- 支付场景：扣款后立刻查询余额，走从库可能旧值，所以关键查询读主或用缓存/会话粘性

## 五、binlog 格式与 RC

- STATEMENT：记录 SQL 语句，日志小，但非确定性语句（now()、user()、update ... limit 没有 order by）会导致主从不一致
- ROW：记录每行变更的前后镜像，日志大但确定性强，不依赖上下文
- MIXED：默认 STATEMENT，特殊语句切 ROW
- 互联网公司用 RC 必须配 ROW：RC 下会发生幻读和不可重复读，语句级复制可能导致主从数据不一致；ROW 格式按行重放，保证一致
- 8.0 默认格式就是 ROW

## 六、CDC：订阅 binlog

- 用 Canal / Debezium 模拟一个从库，监听从库或主库的 binlog（ROW 格式），把变更解析成事件发到 Kafka
- 典型用途：缓存删除（替代延迟双删）、ES 搜索同步、数据仓库、Outbox 的补发
- 对应到后面的 Redis 缓存一致性和 Kafka Outbox

## 七、三种日志对比

- undo：InnoDB 引擎层，逻辑日志，存旧值，用于回滚和 MVCC，undo 表空间
- redo：InnoDB 引擎层，物理日志，记录页修改，用于崩溃恢复和持久性，循环写
- binlog：Server 层，逻辑日志，记录变更事件，用于复制、恢复、CDC，追加写

## 八、检查题

1. redo log 和 binlog 的区别？各自解决什么问题？
- redo log 是Innodb的物理日志, 它用来做断电恢复，保证了mysql的持久性。binlog是mysql server 的逻辑日志， 记录了数据库的逻辑变更，主要用于复制和时间点恢复。
2. 为什么需要两阶段提交？prepare 后崩溃、binlog 写完 commit 前崩溃分别怎么处理？
- 需要保证binlog和redo log都提交成功。
- prepare阶段之后崩溃，binlog没这个日志，回滚； binlog写完commit前崩溃，也是回滚，因为binlog没这个日志。
3. innodb_flush_log_at_trx_commit 三个值和 sync_binlog 的含义，“双一”是什么？
4. 描述一次主从复制的完整流程（线程、文件）。
5. 主从延迟的原因和解决思路？
6. 为什么互联网公司用 RC 必须配 binlog ROW 格式？
- RC 下每条语句看到的是不同的快照，一个事务内可能看到其他事务中途提交的数据，而 binlog 是按提交顺序串行的；用 STATEMENT
  格式从库重放时顺序和主库实际执行顺序对不上，会出现主从数据不一致，再加上 NOW()、LIMIT 不带 ORDER BY
  这类非确定性语句，风险更大。InnoDB 在 RC 下也直接禁止 STATEMENT，必须用 ROW。ROW 记录行级前后镜像，重放结果确定，代价是 binlog
  变大，可以配合 binlog_row_image 和拆分大事务优化。
7. redo log 写满（write pos 追上 checkpoint）会发生什么？
- redo log快要写满的时候需要加快刷脏页，如果还是写满了，写入就会受到阻塞。