# TasCreed 字节版 Story（对应简历：Financial Reporting Subsystem 多线程框架 + etcd）

英文原版与详尽问答：projects/tascreed-story.md、projects/tascreed-diagrams.md

## 一、60 秒中文口述版

“在 eBay 做财务报表时，我们用的内部分布式任务框架叫 TasCreed，它是一个嵌入在 Spring Boot 应用里的轻量级执行框架：一个 Job 定义成 Step 的 DAG，每个 Step 可以分片成多个 Task 在多台机器上并行跑。它没有 leader，每个节点对等，Worker 自己去 etcd 抢 Task，抢占时用 etcd 的 lease 加心跳保活；节点挂了心跳停，lease 过期，Task 自动释放，别的节点重跑。所以框架是至少一次语义，Task 必须幂等，比如报表分片用固定文件名写文件，重跑直接覆盖。我是这个框架的重度使用者，主要拿它跑财务报表；调试时发现有些线程会无限重试停不下来，我就在基础框架里加了指数退避等重试策略，并暴露了 kill API；后来节点内存不够时也用 kill 把 Task 释放给别的节点，之后调小单机最大 worker 数。团队后来基于 etcd 数据做了一个带权限控制的 portal 做集中监控和 kill。这个框架对应简历里‘用可故障转移的多线程框架加 etcd 分发报表生成任务’。”

## 二、主线（口述结构）

1. 为什么需要：财务报表每天生成、数据量大、单机跑不完、不能靠人盯着，节点挂了要能自愈
2. 模型：Job → Step DAG → Task（按 sharding 拆 N 个分片并行）；Job 用 jobName + trigger（如日期）去重
3. 无 leader：所有节点对等，Worker 自己抢 Task
4. 一致性协调：etcd（Raft）做 bulletin；用一个全局锁串行化抢占；adoption key 绑定 lease（TTL），工作线程每 TTL/3 心跳续约，崩溃后 lease 过期自动删除 key，Task 回到 todo 被别的节点领走
5. 语义：at-least-once，Task 必须幂等（固定文件名覆盖写）
6. 状态：Task 有 UNDONE / SUCCESS / FAILED（可重试的预期失败）/ ERROR（不可重试异常）；Step 有 CAN_FAIL 允许失败不阻塞后续；只有 SUCCESS 的 Job 归档，失败 Job 留在 bulletin 可人工重试
7. 我的贡献：调试中发现无限重试无法及时停止 → 给基础框架加 retry 策略（指数退避）和 kill API；节点过载时用 kill 释放 adoption 让别的节点接手，之后调 max workers 参数；团队后来做了带权限的 portal

## 三、我的改进故事（STAR，中文版）

### 故事 1：无限重试（止血 + 治本）
- S：调试报表 Job 时发现某些线程无限重试（依赖挂了或任务永远成功不了），一直占资源，没法及时停
- T：让重试更聪明，并给运维一个不用发版就能停掉坏循环的手段
- A：在基础框架增加 retry 策略（指数退避，让重试间隔越来越长，避免持续打依赖）；暴露 kill API——删除 etcd 里的 adoption key，Worker 下次心跳发现失败且不可重试，occupation 标记不再存活，Task 释放
- R：可以快速止损；kill 只是止血（Task 仍是 todo，可能被别的节点再领走），根治靠 backoff、ban job、修根因
- 注意口径：逻辑上“kill 删 adoption → 心跳发现 → 释放”，生效最多约一个心跳周期（TTL/3）；不是立刻取消正在跑的线程（具体停止机制 [待补]）

### 故事 2：节点内存不够（kill 是目的）
- S：无 leader 设计下节点自己抢任务，无法按资源容量分配，任务跑之前也不知道内存开销；有时某节点抢太多 Task 内存不够
- T：快速释放压力，恢复 Job
- A：kill 掉该节点部分 Task，删除 adoption，Task 回 todo，由内存足够的节点接手；无需重启或发版
- R：快速恢复；事后调小“单实例最大 worker 数”参数
- 和故事 1 的区别：内存问题里 Task 本身没问题，换节点跑正好；无限重试里换节点也会失败，kill 只是止血

### 框架后续：Portal
- 使用方变多后，团队做了 UI portal：可视化 etcd 中的运行中 Job 和 Task adoption，集中监控管理；发现无效重试或节点过载可在 portal 上 kill；带权限控制（我的具体角色 [待补]）

## 四、高频追问与回答要点

1. 为什么无 leader？→ leader 要追踪所有 worker 健康并分配任务，复杂；无 leader 每节点同构、部署扩容简单；代价是不能按资源智能分配
2. 为什么用 etcd？→ 并发抢同一 Task 需要强一致协调（Raft），etcd 的“key 不存在才创建”保证只有一节点赢；lease + 自动过期天然做故障释放，不用自己写超时清理
3. 为什么不用 Quartz / XXL-Job / Airflow / MQ？→ 需按真实原因答：Quartz 单机无分片和跨节点故障转移；leader 型调度要管理节点健康；Airflow 是独立平台，而 TasCreed 是嵌入业务的 library；MQ 没有 Step 依赖、Job 状态、归档、重试管理 [待确认当时真实决策]
4. 依赖 Step 怎么跑？→ job-watcher routine 定时读 alive job 和已完成 Task，依赖满足后推进 Step 状态并创建下一批 Task
5. at-least-once 怎么保证业务正确？→ Task 幂等：报表分片固定文件名，重跑覆盖；重复执行安全
6. 会不会两个 worker 同时跑同一 Task？→ 全局锁 + adoption key 保证正常不会；但 lease 过期而旧 worker 卡住时可能并存 → 幂等兜底
7. 心跳线程独立，任务 hang 住心跳还在？→ 确实有风险；靠幂等、任务超时和监控兜底 [待补实际做法]
8. etcd 挂了/慢？→ 心跳退避重试；不可用超过 TTL 则 lease 过期任务被重抢，幂等兜底；写操作返回可重试错误
9. FAILED 和 ERROR 区别？→ FAILED 预期失败可重试，只影响当前及依赖步骤；ERROR 意外异常，Job 标 ERROR，后续不跑（已创建的 Task 除外）；CAN_FAIL 把失败 Step 变 ACCEPTABLE_FAILED
10. 如何恢复失败 Job？→ 失败 Job 留在 bulletin，可手动重试或删掉重提 [待补实际流程]
11. 全局锁瓶颈？→ 抢占串行化，Task 分钟级、抢占频率低可接受；不适合海量小任务
12. 如何控制并行度？→ maxWorkerCountOverall、sharding 数、Job 优先级、ban/affinity
13. 怎么安全发布新版本？→ Node Duty 规则按 TasCreed/App 版本或主机名禁用职责，灰度期间多版本共存
14. 怎么监控？→ 指标 + Job 进度视图 [待补看板告警]
15. Job 卡住怎么办？→ 查 Job/Step 状态、失败 Task 日志和 adoption，再重试或修复重提 [待补真实案例]
16. kill API 原理？→ 删 adoption key；下次心跳 keepAliveOnce 失败且不可重试，occupation 标为不存活，Task 释放；复用 lease/心跳，无需新通道；最多一个心跳周期生效
17. kill 之后 Task 会怎样？→ adoption 删了 Task 仍 todo，别的 worker 可再领；重跑安全靠幂等；根据原因决定后续：过载就让它被别节点接手再调参数，永远失败就 ban job
18. 为什么不直接把 max workers 设小？→ 可以也会调，但任务内存消耗事先不知道，没法提前配准；kill 是快速恢复手段
19. 怎么决定 kill 哪些？→ 信号：同错误反复重试无进展、节点内存吃紧 [待补具体信号：重试次数、运行时长、内存指标、错误信息]
20. 为什么做 portal？→ 用的人多了，手工调 API 不可扩展；集中可视化、快速操作；权限控制防误操作
21. 你是否把改动合回开源？→ 开源仓库有 retry 策略（equal、linear backoff、exponential backoff）和删除 task adoption 的 API；是否你提交的 [待补核实，不要乱认领]
22. 框架是不是你写的？→ 不是，开源项目 owner 是 Lionel Liu；你是在内部版本贡献改进 + 报表场景的重度使用者，别说自己设计了框架
23. 最难的问题 / 如果重做会改什么？→ [待补真实最难问题]；改进方向：减少全局抢占锁、hung worker 防护、lease 过期后用 fencing 防止旧 worker 写入

## 五、简历对应与措辞注意

- 简历 bullet：“Used a failover-capable Java multithreading framework and etcd service registration to distribute report generation across cluster resources.”
- 面试要能解释“etcd service registration”实际指：用 etcd 做分布式协调——Task adoption key 绑定 lease、心跳续约、lease 过期自动释放、节点间无需 leader 通过 etcd 竞争任务；不要被追问时答不上“注册了什么”
- 口径：framework 使用 + 改进贡献（retry 策略、kill API、portal 参与[待补]），不夸大

## 六、待补事实清单

- kill 后 worker 线程本身怎么停下来、多久生效、内存何时释放（已知：删 adoption，心跳发现后释放；细节待补）
- backoff 参数：初始间隔、上限、最大次数、有无 jitter
- 触发改进的具体事件、效果数据、使用团队数
- portal 里你的具体角色（前端/后端/需求/权限设计）
- 哪些改动合入开源版（ACKNOWLEDGEMENTS 有 Lintao Dang，Contributors 没有）
- 财务报表 Job 的 Step 划分、分片数、触发方式、运行时长、幂等具体做法
- 是否用过 CAN_FAIL / Routine / Node Duty / Ban / Schedule
- 内部版与开源版差异
- 为什么当时选 TasCreed 而不是别的方案
- 线上故障、重复执行、卡死真实案例；监控告警方式
- 节点数、etcd 集群规模、报表任务规模
- 这个框架是否就是简历里那句话（已确认是）
