# MySQL 事务与 MVCC（Day 3）

## 一、事务 ACID 与 InnoDB 的对应实现

- 原子性 Atomicity：事务内操作要么全成功要么全回滚 → undo log 记录旧值，回滚时反向执行
- 一致性 Consistency：事务前后数据满足约束和业务规则，是最终目的，由其他三个特性加约束共同保证
- 隔离性 Isolation：并发事务互不干扰 → 锁 + MVCC
- 持久性 Durability：提交后不丢 → redo log（WAL）+ buffer pool

## 二、并发事务的问题

- 脏读 dirty read：读到别的事务还没提交的数据
- 不可重复读 non-repeatable read：同一事务两次读同一行结果不同（别的事务 update/delete 并提交）
- 幻读 phantom read：同一事务两次范围查询，第二次多出别的已提交事务插入的行
- 丢失更新 lost update：两个事务都基于旧值写回新值，后写的覆盖先写的（余额 100，两个事务都改成 80）

## 三、隔离级别

1. READ UNCOMMITTED：脏读、不可重复读、幻读都可能
2. READ COMMITTED：防脏读；不可重复读、幻读可能（Oracle、PostgreSQL 默认）
3. REPEATABLE READ：防脏读、不可重复读；SQL 标准允许幻读，InnoDB 用 MVCC + next-key lock 基本防住（InnoDB 默认）
4. SERIALIZABLE：全部防住，读也加共享锁，并发度最低

补充：互联网业务很多把隔离级别设为 RC，因为 RC 基本不加间隙锁，死锁更少，配合 binlog row 格式没有主从不一致问题；但 InnoDB 默认是 RR，面试默认按 RR 回答。

## 四、快照读 vs 当前读

- 快照读（一致性非锁定读）：普通 SELECT，走 MVCC 读历史版本，不加锁
- 当前读：读最新版本并加锁，包括 SELECT ... FOR UPDATE、SELECT ... LOCK IN SHARE MODE、UPDATE、DELETE、INSERT（UPDATE/DELETE 先要当前读定位行）
- 在 RR 下，别的事务提交的新数据，快照读看不到，当前读看得到

## 五、MVCC 三要素

1. 行的隐藏字段：
   - DB_TRX_ID：最近修改这一行的事务 ID
   - DB_ROLL_PTR：回滚指针，指向 undo log 中的上一个版本
   - DB_ROW_ID：没主键时的隐藏主键（有主键时没有）
2. undo log 版本链：每次 update/delete 把旧版本写进 undo log，roll_pointer 把它们串成链表，链头是当前版本。事务回滚也靠 undo log
3. ReadView 读视图，四个字段：
   - m_ids：生成 ReadView 时仍活跃（未提交）的事务 ID 集合
   - min_trx_id：m_ids 中最小的
   - max_trx_id：系统下一个要分配的事务 ID（当前最大 + 1）
   - creator_trx_id：创建这个 ReadView 的事务 ID

可见性判断：沿版本链从新到旧，对每个版本的 trx_id：
- 等于 creator_trx_id → 自己改的，可见
- 小于 min_trx_id → 生成 ReadView 前已提交，可见
- 大于等于 max_trx_id → 生成 ReadView 后才开启的事务改的，不可见
- 在两者之间 → 看是否在 m_ids 中：在 → 当时未提交，不可见；不在 → 已提交，可见
- 不可见就顺着 roll_pointer 找下一个版本；如果版本带删除标记且删除它的事务可见，则该行不可见

## 六、RC 与 RR 的区别

- RC：每次快照读都重新生成 ReadView → 能看到别的事务的最新提交 → 不可重复读、幻读出现
- RR：事务内第一次快照读生成 ReadView，之后整个事务复用它 → 多次快照读看到同一份快照 → 可重复读，幻读被快照挡住
- 当前读不受 ReadView 影响，永远读最新已提交版本
- 注意：ReadView 是在第一次快照读时生成，不是事务开始时

## 七、RR 下幻读怎么解决

- 快照读：ReadView 固定，看不到之后插入的行
- 当前读：靠 next-key lock（记录锁 + 间隙锁）锁住查询范围，阻止其他事务往间隙里插数据
- 例子：T1 执行 select * from orders where id > 10 for update，锁住 (10, +∞) 以及记录；T2 插入 id=15 被阻塞
- 间隙锁的特点：锁的是索引记录之间的间隙（左开右闭的 next-key lock）；间隙锁之间互不冲突；插入意向锁与间隙锁冲突；查询走不到索引会锁住全部间隙，所以查询必须走索引

## 八、UPDATE 的执行流程（引出 redo/undo）

1. 当前读定位记录并加锁
2. 写 undo log（旧版本），roll_pointer 串上版本链
3. 修改 buffer pool 中的行（变成脏页）
4. 写 redo log（WAL，先写日志后刷盘）
5. 事务内需要回滚靠 undo，崩溃恢复靠 redo
6. 旧版本什么时候清理：purge 线程清理不再被任何活跃 ReadView 需要的 undo 版本；长事务会让版本链变长、purge 无法回收

## 九、支付场景：余额并发扣减

- 错误写法：先 select balance=100，应用算 80，再 update balance=80 → 两个并发事务丢失更新
- 正确写法：条件更新（当前读 + 行锁原子执行）
  UPDATE account SET balance = balance - ? WHERE id = ? AND balance >= ?
  影响行数 0 表示余额不足，不会超扣
- 乐观锁：UPDATE ... SET balance = balance - ?, version = version + 1 WHERE id = ? AND version = ?
- 悲观锁：SELECT ... FOR UPDATE 先锁行再计算更新（注意控制锁持有时间，防死锁）
- 支付判断必须当前读；余额展示用普通读可能有快照延迟
- 同一本地事务里更新余额 + 插账务流水，流水带唯一幂等键

## 十、检查题

1. RC 和 RR 的 ReadView 生成时机有何不同？分别导致什么现象？
2. 事务 A 对某行 update 了但未提交，事务 B 的普通 select 和 select ... for update 分别看到什么？为什么？
事务的普通select是快照读，看到update之前提交的内容，select...for update看
3. RR 下快照读和当前读分别怎么避免幻读？
4. undo log 版本链什么时候能被清理？长事务有什么危害？
5. 为什么 UPDATE ... WHERE balance >= ? 能防止并发超扣？它属于快照读还是当前读？
