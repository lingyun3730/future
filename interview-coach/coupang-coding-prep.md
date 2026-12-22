# Coupang 上海 L6-1 Coding 准备清单（LC 类 + 工程类）

用法：逐项自评（熟 / 半熟 / 不熟），不熟的优先练。题目来源：上海/中国区面经（力扣中国、V2EX、小红书、Jointaro 中国面经、Interview Support Pro 中文汇总），少量经典题为补充练习。

=====================================================================
Part 1：LeetCode 类
=====================================================================

## A. 设计数据结构（LC Design，最高频）
- [ ] LC 146 LRU Cache（必会）
- [ ] LC 460 LFU Cache（上海 2025.09 offer 面原题）
- [ ] LC 1166 Design File System（上海反馈：create path、get value；按字典序 ls；Trie + TreeMap）
- [ ] LC 588 Design In-Memory File System（同族变体：ls、mkdir、addContent、readContent、find）
- [ ] LC 208 Implement Trie / LC 211 Add and Search Word
- [ ] LC 355 Design Twitter（上海反馈出现过 Twitter：发推、关注、取最新 10 条 feed，合并 k 路）
- [ ] LC 362 Design Hit Counter / LC 359 Logger Rate Limiter（时间窗口类）
- [ ] LC 380 / 381 O(1) Insert-Delete-GetRandom
- [ ] LC 706 Design HashMap / LC 707 Design Linked List

## B. 树与 BST
- [ ] LC 270 Closest Binary Search Tree Value（电面高频，考澄清 ambiguity）
- [ ] LC 98 Validate BST
- [ ] LC 230 Kth Smallest Element in a BST
- [ ] LC 235 / 236 LCA（BST / 普通二叉树）
- [ ] LC 701 Insert / LC 450 Delete in BST
- [ ] LC 102 层序 / LC 199 右视图 / LC 105 前序中序构造 / LC 297 序列化反序列化

## C. 图（上海反馈权重高）
- [ ] LC 261 Graph Valid Tree（"在图中识别一棵树"：边数 = n-1 且连通，并查集或 DFS）
- [ ] LC 743 Network Delay Time（Dijkstra 模板）
- [ ] 最短路径的变体："最短路径上的最长边" / minimax path（Dijkstra 改松弛条件；对应 LC 1631 Path With Minimum Effort 思路）
- [ ] LC 200 Number of Islands / LC 994 Rotting Oranges / LC 1091 Shortest Path in Binary Matrix（网格 BFS/DFS）
- [ ] LC 207 / 210 Course Schedule（拓扑排序、判环）
- [ ] LC 547 / 684 / 323（并查集）

## D. 数组、字符串、滑动窗口、前缀和
- [ ] LC 3 Longest Substring Without Repeating Characters
- [ ] LC 76 Minimum Window Substring
- [ ] LC 239 Sliding Window Maximum
- [ ] LC 15 3Sum / LC 42 Trapping Rain Water
- [ ] LC 56 Merge Intervals / LC 57 Insert Interval / LC 253 Meeting Rooms II
- [ ] LC 128 Longest Consecutive Sequence
- [ ] LC 560 Subarray Sum Equals K（前缀和 + 哈希）
- [ ] LC 49 Group Anagrams / LC 5 Longest Palindromic Substring / LC 1 Two Sum
- [ ] 字符串解析 + 排序（如 LC 937 Reorder Data in Log Files 或自定义解析题）
- [ ] Rolling hash：LC 1044 Longest Duplicate Substring（hard，滚动哈希 + 二分）或 LC 187 Repeated DNA Sequences、LC 28 strStr；讲清哈希碰撞怎么处理（双哈希/校验/换 KMP）

## E. 堆与 Top-K
- [ ] LC 215 Kth Largest Element in an Array（快排 partition + 最小堆两种）
- [ ] LC 347 Top K Frequent Elements
- [ ] LC 295 Find Median from Data Stream（双堆）
- [ ] LC 23 Merge K Sorted Lists
- [ ] LC 692 Top K Frequent Words / LC 973 K Closest Points to Origin
- [ ] 流式 Top-K（订单 ID 流中出现频率最高的 K 个）思路：HashMap 计数 + 小顶堆

## F. 栈与单调栈
- [ ] LC 20 Valid Parentheses / LC 155 Min Stack
- [ ] LC 394 Decode String
- [ ] LC 739 Daily Temperatures / LC 84 Largest Rectangle in Histogram

## G. 动态规划
- [ ] LC 55 Jump Game / LC 45 Jump Game II（上海反馈出现过 Jump Game）
- [ ] LC 300 Longest Increasing Subsequence（贪心 + 二分）
- [ ] LC 72 Edit Distance / LC 115 Distinct Subsequences（一维压缩）
- [ ] LC 139 Word Break / LC 322 Coin Change / LC 1143 LCS
- [ ] 记忆化 DFS 类题（如子序列计数、路径计数）

## H. 矩阵
- [ ] LC 54 Spiral Matrix（顺/逆时针）
- [ ] LC 498 Diagonal Traverse（对角线遍历）
- [ ] LC 48 Rotate Image / LC 73 Set Matrix Zeroes

## I. LC 并发系列（过渡到工程类）
- [ ] LC 1114 Print in Order / 1115 Print FooBar Alternately / 1116 Print Zero Even Odd / 1117 Building H2O / 1195 Fizz Buzz Multithreaded
- [ ] LC 1188 Design Bounded Blocking Queue
- 考察点：synchronized / ReentrantLock + Condition / Semaphore / CountDownLatch / Atomic 的熟练度

=====================================================================
Part 2：非 LC 工程类 Coding
=====================================================================

形式：45–60 分钟，在共享编辑器或自己的环境写可编译可运行的 Java 代码；考察并发安全、类设计、边界和可测试性，不要求画 UML。

- [ ] 1. 线程安全 LRU Cache（+ TTL 扩展）
  要点：HashMap + 双向链表 + dummy 头尾；锁粒度选择（synchronized / ReentrantReadWriteLock / 分段锁）；TTL 惰性删除 + 后台清理；get 时更新顺序；并发下 size 与链表一致性
- [ ] 2. 线程安全 LFU Cache
  要点：key→Node、freq→双链表 两个哈希 + minFreq；并发控制（锁或 per-key）；get/put 的 O(1) 迁移
- [ ] 3. 线程安全 Token Bucket 限流器
  要点：惰性补充（lastRefillTime + (now-last)*rate，不超过 capacity）；CAS 循环或细粒度锁；多线程安全；接口 tryAcquire(n)；追问：换成滑动窗口；分布式版用 Redis ZSET + Lua
- [ ] 4. 滑动窗口限流器（单机）
  要点：ArrayDeque 存时间戳或计数器分桶；清理过期时间戳；锁保护
- [ ] 5. 按 key 有序的多线程消息消费模型
  要点：hash(orderId) % N 路由到 N 个有界 BlockingQueue；每个队列一个单线程 Worker；背压（有界队列满时阻塞/拒绝）；try-catch(Throwable) 防 worker 退出；优雅停机 stop 接收 → 排空 → awaitTermination → 释放
- [ ] 6. 影院选座 / 库存锁座并发模型
  要点：每座位状态机 AVAILABLE / LOCKED / BOOKED；只锁单个座位对象，不锁整场；先检查锁过期时间惰性释放；确认支付后 BOOKED；超时释放；防止同一座位重复锁定；扩展：多场次、一单多座、锁超时回调
- [ ] 7. 有界阻塞队列（自己实现）
  要点：数组或链表 + ReentrantLock + notFull/notEmpty 两个 Condition；put/take 阻塞与超时；避免丢失信号；对比 ArrayBlockingQueue/LinkedBlockingQueue 源码思想
- [ ] 8. 生产者-消费者 / 多线程交替打印
  要点：BlockingQueue 或 wait/notify；condition await/signal；状态变量；防虚假唤醒
- [ ] 9. Circuit Breaker（状态机）
  要点：CLOSED / OPEN / HALF_OPEN；滑动窗口统计成功率（环形数组）；最小样本量；AtomicReference 状态切换；半开放行试探请求
- [ ] 10. 内存文件系统（工程版）
  要点：Trie 节点 + TreeMap（字典序）；路径解析；目录/文件区分；并发访问可选；扩展 ls、find、move
- [ ] 11. 通知服务 / OOD 类（时间够再看）
  要点：接口抽象、多通道策略、模板方法、重试与去重、状态机

=====================================================================
自评与优先级建议
=====================================================================

第一优先（必须能 25–45 分钟盲写）：
- LC 146 LRU、LC 460 LFU、LC 1166 File System、LC 270 BST 最近值、LC 208 Trie
- 工程类 1 线程安全 LRU（TTL）、3 限流器、5 按 key 有序消费、6 影院选座
第二优先：
- 图：LC 261、LC 743、minimax 变体、LC 207/210、LC 200；字符串滑窗 LC 3/76/239；LC 355 Design Twitter
- 工程类 4 滑动窗口限流、7 有界阻塞队列、9 Circuit Breaker、2 LFU 线程安全
第三优先（有余力）：
- LC 1044 rolling hash、LC 295、LC 23、LC 115/72 DP、矩阵题；工程类 10/11

练习方法：
1. LC 题每题 25–30 分钟：出声澄清 → 思路与复杂度 → 写 Java → 跑样例 + 3 个边界 → 讲多次执行/多线程/分布式扩展
2. 工程类每题 45–60 分钟完整代码：先写接口和类职责，再实现核心，最后补并发和边界；自己写 main 或 JUnit 当场上测试
3. 用自己熟悉的环境练编译、运行、调试速度；也练共享编辑器无补全
4. 同一题 48 小时内重写一遍
