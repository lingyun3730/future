# MySQL 锁（与 MVCC 串联，Day 3 续）

## 一、先把全局图建起来：InnoDB 锁的分类

按粒度从大到小：

1. 全局锁：FLUSH TABLES WITH READ LOCK（FTWRL），让全库只读，用于全库逻辑备份。
   - 和 MVCC 的关系：mysqldump --single-transaction 在 RR 下开一个一致性快照就能做一致性备份，不需要全局锁
2. 表级锁：
   - 表锁 LOCK TABLES READ/WRITE：MyISAM 时代常用，InnoDB 基本不用
   - 元数据锁 MDL（5.5+）：访问表时自动加 MDL 读锁，DDL 加 MDL 写锁。读写互斥。一个长事务持有 MDL 读锁时，DDL 等写锁，后面所有读请求都被 DDL 阻塞 → 经典线上雪崩。排查 processlist，避免长事务，DDL 前查长事务
   - 意向锁 IS / IX：表级锁，用来快速判断“表里有没有行锁”，避免加表锁时逐行检查。加行锁前自动加意向锁。意向锁之间相互兼容，意向锁与表 S/X 锁互斥
   - AUTO-INC 锁：自增主键分配用，轻量互斥；innodb_autoinc_lock_mode=2（交替）并发最好
3. 行级锁（InnoDB 核心），加在索引记录上，不是数据行本身：
   - Record Lock 记录锁：锁住一条索引记录
   - Gap Lock 间隙锁：锁住索引记录之间的开区间 (a, b)，只阻止插入，不阻止读。间隙锁之间互不冲突
   - Next-Key Lock 临键锁：记录锁 + 前面的间隙锁，区间左开右闭 (a, b]，RR 下加锁的默认算法
   - Insert Intention Lock 插入意向锁：insert 前在目标间隙申请的锁。它和间隙锁冲突（所以有间隙锁时插不进去），多个插入意向锁之间互相兼容
   - 隐式锁：刚插入的记录没有显式锁，靠事务 ID 保护，其他事务加锁冲突时再转成显式锁

## 二、共享锁和排他锁

- S 锁（共享锁）：SELECT ... LOCK IN SHARE MODE（8.0 的 FOR SHARE）。多个 S 锁可共存
- X 锁（排他锁）：SELECT ... FOR UPDATE、UPDATE、DELETE、INSERT。X 与 S、X 都互斥
- 普通 SELECT 是快照读，不加任何锁
- 兼容性：行级 S-S 兼容，S-X 冲突，X-X 冲突；表级意向锁 IS/IX 之间兼容，但与表 S/X 互斥

## 三、MVCC 和锁怎么配合（把前一讲串起来）

1. 普通 SELECT（快照读）：
   - 不加锁，走 ReadView + undo 版本链
   - 所以“读不阻塞写，写不阻塞读”，并发读非常快
   - 代价：读到的是快照，可能不是最新数据（RR 整个事务同一个快照）
2. 当前读（FOR UPDATE / UPDATE / DELETE）：
   - 不走 ReadView，直接读最新已提交版本并加锁
   - 写-写互斥：同一行不能被两个事务同时改，防丢失更新
   - 防幻读：范围查询用 next-key lock 锁住范围，阻止其他事务插入
   - 读写互斥：FOR UPDATE 会等待正在修改该行未提交的事务
3. 一句总结：MVCC 管“读”（快照，不加锁）；锁管“写”和“当前读”。RR 防幻读 = 快照读靠 MVCC，当前读靠 next-key lock
4. 回看昨天的例子：A 更新未提交，B 的普通 select 不阻塞读到旧版本（MVCC）；B 的 for update 被 A 的 X 锁阻塞（锁）

## 四、行锁到底锁了什么：走不走索引决定锁的范围

锁加在索引记录上。例子：表 t(id 主键, c int, d int)，c 上有普通索引。

1. 唯一索引等值命中已存在的记录：UPDATE t SET d=1 WHERE id=10
   → 只加 id=10 这条记录上的记录锁（Record Lock），不锁间隙
2. 唯一索引等值但记录不存在：UPDATE t SET d=1 WHERE id=100（100 不存在）
   → 对 100 所在的间隙加间隙锁，阻止别人插入 100，防止幻影
3. 普通二级索引等值：WHERE c=5，c 上有 10 条记录
   → 在二级索引 c 上对扫描到的值和间隙加 next-key lock，同时回表后在主键记录上加记录锁
4. 普通二级索引等值但值不存在：WHERE c=999
   → 在索引 c 上加间隙锁
5. 范围查询：WHERE id > 10 AND id < 20
   → 对扫描到的记录及间隙加 next-key lock，锁住整个范围，防止范围内插入
6. 不走索引：WHERE d=100（d 没索引）
   → 全表扫描，所有记录都加锁，所有间隙也锁住，效果接近锁表。这就是“索引失效会把行锁变成表锁”的原因
7. 没有命中任何记录也会锁住间隙（正是防幻读的机制）
8. LIMIT 能减小锁定范围，但排序和 limit 的组合要小心（先锁后筛）

排查加锁：8.0 看 performance_schema.data_locks，5.7 看 information_schema.innodb_locks；也看 explain 的 type 和 key。

## 五、RR 和 RC 在加锁上的区别

- RR（默认）：
  - 快照读：事务内同一份 ReadView
  - 当前读：默认使用 next-key lock，有间隙锁，锁范围大，并发度低，死锁概率高
- RC：
  - 快照读：每次读都新建 ReadView，能看到最新提交
  - 当前读：基本只用记录锁，不加间隙锁（唯一性检查和外键场景例外）
  - 锁范围小，并发高，死锁少；代价是不可重复读、幻读可能出现
- 为什么很多互联网公司选 RC：减少间隙锁带来的锁冲突和死锁；配合 binlog row 格式没有主从不一致问题；需要固定快照的地方可以单独用 for update 或显式控制

## 六、死锁

1. 是什么：两个或多个事务互相持有对方需要的锁并互相等待，形成环。InnoDB 死锁检测默认开启（innodb_deadlock_detect），发现后主动回滚代价较小的事务；innodb_lock_wait_timeout（默认 50 秒）兜底锁等待
2. 和锁等待的区别：锁等待是单向等，对方提交或回滚就自动恢复；死锁需要牺牲一个事务
3. 排查：SHOW ENGINE INNODB STATUS 看最近一次死锁（冲突的锁和 SQL）、performance_schema.data_locks、业务日志
4. 经典场景：
   - 加锁顺序不一致：A 事务先更新 id=1 再更新 id=2，B 事务反过来 → 环形等待。避免：按主键排序后的顺序批量更新
   - 间隙锁死锁：RR 下两个事务都对不存在的记录加间隙锁，然后都尝试插入 → 互相等对方释放间隙。RC 加唯一索引配合可避免
   - 二级索引回表顺序不一致：两个事务走不同二级索引更新同一行，加锁顺序不同
   - 大事务、DDL 混入：长事务持锁期间又执行其他操作
5. 减少死锁的方法：
   - 小事务，尽快提交，事务里不做 RPC、不做大批量
   - 一致加锁顺序
   - 走索引，缩小锁范围
   - 能接受就用 RC
   - 热点行拆分（大商户账户）
   - 业务层捕获死锁错误码 1213 重试
6. 补：闪断和事务超时也会释放锁；autocommit=1 时单条语句也是一个事务

## 七、支付和交易场景怎么用锁

1. 余额扣减：
   - UPDATE account SET balance = balance - ? WHERE id = ? AND balance >= ?
   - 主键等值，加记录锁，条件更新原子执行，防超扣
   - 不要“先 select 再算再 update”
2. 状态机流转：
   - UPDATE orders SET status = 2, version = version + 1 WHERE order_no = ? AND status = 1 AND version = ?
   - order_no 唯一索引等值 → 记录锁；影响行数为 0 说明重复或状态非法，天然幂等
3. 幂等去重表：唯一索引插入，重复请求被唯一约束挡住；注意唯一冲突时的锁等待，配合 INSERT IGNORE 或 ON DUPLICATE KEY UPDATE
4. 悲观锁 FOR UPDATE：适合“读出来要计算再写回且冲突率高”的场景（比如对账锁定），缺点锁持有时间长、容易死锁
5. 乐观锁 version：适合冲突率低的场景，失败重试；不放锁，吞吐好
6. 热点账户：单行锁成为瓶颈，用子账户拆分、缓冲记账、异步汇总
7. 业务操作和锁的顺序：先做校验、再开事务、尽早提交；不要在事务里调第三方、发消息（用 Outbox 在事务外发）
8. DDL 上线前检查长事务和 MDL，避免被阻塞进而阻塞全表读

## 八、检查题

1. RR 下 UPDATE t SET d=1 WHERE id=10（主键存在）加什么锁？WHERE id=100（不存在）呢？
- 主键存在加记录锁，不存在加间隙锁，锁住间隙防止别人插入。
2. UPDATE t SET d=1 WHERE c=5（c 是普通二级索引，有多条）加什么锁？锁哪些范围？
- 在二级索引 c 上对扫描到的值和间隙加 next-key lock，同时回表后在主键记录上加记录锁
3. 为什么说索引失效会让行锁变成表锁？
- 可能会触发全表扫描，所有记录和间隙都加锁，效果接近锁住表
4. 间隙锁之间会冲突吗？插入意向锁和间隙锁呢？、
- 间隙锁之间不冲突，插入意向锁申请在对应的间隙插入数据，它和间隙锁是冲突的。
5. RR 和 RC 在加锁上最核心的区别是什么？互联网公司为什么偏爱 RC？
- RR
快照读：不加锁，事务用同一份readview所以不会幻读。
当前读：默认使用next-key lock，有间隙锁，锁的范围大，并发度低，死锁的概率高。
- RC
快照读：每次读都要重新创建read view, 能看到最新提交
当前读：基本上只用记录锁，不加间隙锁，所以可能幻读。
互联网公司用RC的原因是，为了减少间隙锁带来的死锁或者锁冲突，配合binlog row格式没有主从一致性的问题。
6. 说一个死锁场景，怎么排查和避免？
- 场景 1：加锁顺序不一致（最常见）
   T1: BEGIN; UPDATE account SET balance = balance - 10 WHERE id = 1;  持有 id=1 的 X 锁
   T2: BEGIN; UPDATE account SET balance = balance - 10 WHERE id = 2;  持有 id=2 的 X 锁
   T1: UPDATE account SET balance = balance + 10 WHERE id = 2;  等 T2 的锁
   T2: UPDATE account SET balance = balance + 10 WHERE id = 1;  等 T1 的锁
   T1 等 T2，T2 等 T1，成环。转账、批量分账、订单批量更新时都会遇到。