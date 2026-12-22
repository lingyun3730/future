字节/TikTok 最高频算法题清单

1. 链表与哈希（Day 1 - Day 2）

• LC 146. LRU 缓存（字节必考 No.1，要求手写 HashMap + 双向链表，不能直接用 LinkedHashMap） -- completed
• LC 25. K 个一组翻转链表（字节高频，考察指针操作基本功） -- 先写普通的链表反转，再递归，记住反转链表的前驱和后驱节点。
• LC 206. 反转链表（迭代 + 递归双解法） -- 迭代写法， 熟
• LC 23. 合并 K 个升序链表（优先队列 PriorityQueue 解法，贴合多路数据归并） -- 先写两两合并，再写归并排序的左右。
• LC 128. 最长连续序列（HashSet 实现 O(N) 复杂度） --- 需要再做一遍
• LC 560. 和为 K 的子数组（前缀和 + 哈希表） -- done 1， 需要再做一遍


2. 二叉树（Day 3 - Day 4，贴合内容多级分类树场景）

• LC 102. 二叉树的层序遍历（BFS 模板题）
• LC 236. 二叉树的最近公共祖先（递归经典题） -- completed
• LC 297. 二叉树的序列化与反序列化（考察数据存储与还原能力） -- 先序遍历，null也编码进去，解码的时候用list, 用一个删掉一个
• LC 124. 二叉树中的最大路径和（字节高频 Hard，树形 DP）  -- helper函数要写出来
• LC 105. 从前序与中序遍历序列构造二叉树 -- completed, 用下标构造递归， map记录一下inorder的位置简单很多了
• LC 199. 二叉树的右视图


3. 双指针与滑动窗口（Day 5 - Day 6，贴合限流窗口与字符串处理）

• LC 3. 无重复字符的最长子串（字节超高频，滑动窗口模板） -- completed
• LC 76. 最小覆盖子串（滑动窗口进阶） --completed
• LC 15. 三数之和（排序 + 双指针去重细节）
• LC 42. 接雨水（双指针空间优化 O(1) 解法） -- completed
• LC 209. 长度最小的子数组 -- completed
• LC 438. 找到字符串中所有字母异位词 -- completed



4. 堆、二分与排序（Day 8 - Day 9，贴合内容榜单 TopK 与检索）

• LC 215. 数组中的第 K 个最大元素（手写快排 Partition + 最小堆双解法）
• LC 347. 前 K 个高频元素（贴合热门歌曲/短剧 TopK 榜单） --completed
• LC 295. 数据流的中位数（大顶堆 + 小顶堆对顶堆经典题）
• LC 33. 搜索旋转排序数组（二分查找变形）
• LC 56. 合并区间（时间段/版权有效期合并场景） --completed
• LC 162. 寻找峰值  --completed, 二分查找

5. 图论、回溯与动态规划（Day 10 - Day 11，贴合审核 DAG 编排与文本查重）

• LC 207. 课程表 & LC 210. 课程表 II（重中之重：拓扑排序，直接对应“上传 -> 转码 -> 机审 -> 上架”的 DAG 任务依赖编排） -- Completed
• LC 200. 岛屿数量（DFS/BFS 网格搜索）
• LC 46. 全排列 & LC 39. 组合总和（回溯模板）
• LC 72. 编辑距离（动态规划，贴合标题/歌词相似度计算）
• LC 300. 最长递增子序列（贪心 + 二分 \(O(N \log N)\) 优化） -- completed 1


6. 小红书/牛客面经补充题（统计自 5414 篇面经；含 LeetCode 未收录题）

统计背景：LC 3（129 次）、LC 146（55 次）、LC 206（40 次）是 TOP3。时间紧优先刷 LC3→LC146→LC206→LC215→LC25→LC5→LC200→LC53→LC88→LC19 十道，约覆盖 40% 考察概率。其中 LC 5 / 53 / 88 / 19 之前不在本清单里，补在下面。

LC 上有题号的：

• LC 5. 最长回文子串（TOP10，中心扩展为主、DP 为辅，两种都写一遍）
• LC 19. 删除链表的倒数第 N 个结点（TOP10，快慢指针，dummy 节点处理删头情况）
• LC 53. 最大子数组和（TOP10，Kadane：dp[i] = max(nums[i], dp[i-1] + nums[i])，可空间优化到 O(1)）
• LC 88. 合并两个有序数组（TOP10，从后往前填，倒序双指针 O(1) 额外空间）
• LC 239. 滑动窗口最大值（小红书面经高频，单调递减队列，队列里存下标便于判断越界）
• LC 78. 子集（回溯模板，和 LC 46 全排列对照练：子集是"选/不选"，全排列是有序排列）
• LC 45. 跳跃游戏 II（贪心：每一步在上一步能到的范围内，选下一步能跳最远的位置）
• LC 160. 相交链表（双指针各走一遍对方的路，第二次在入口相遇；或先走长度差）
• LC 31. 下一个排列（两遍扫描：从右找第一个 a[i] < a[i+1]，与右边比它大的最小数交换，反转后缀；和"小于N的最大数"是同一套按位贪心思想）
• LC 543. 二叉树的直径（树形 DP：经过某节点的最长路径 = 左深 + 右深，全局取 max）
• LC 572. 另一个树的子树 / 剑指 Offer 26. 树的子结构（面经原题多为"判断子结构"：子结构不要求整棵子树完全相同，条件比 LC 572 宽松，两个都练）
• LC 382. 链表随机节点（蓄水池抽样模板，字节爱考，顺便把 1/n 概率的证明背下来）
• LC 54. 螺旋矩阵（面经里的"蛇形遍历"，边界收缩四步循环模板）
• LC 902. 最大为 N 的数字组合（"小于N的最大数"的计数版同源题，数位 DP 思路）

LeetCode 没有收录的两道（小红书原题）：

6.1 小于 N 的最大数（回溯 + 贪心版）

题意：给定可用数字集合 A（1~9 的子集，数字可重复使用）和一个整数 N，返回由 A 中数字组成的、小于 N 的最大数。
例：A={2,4,9}, N=23121 → 22999；A={1,2,9,4}, N=2533 → 2499；A={1,2,5,4}, N=2543 → 2542；A={1,2,5,4}, N=2541 → 2525；A={1,2,9,4}, N=2111 → 1999；A={5,9}, N=5555 → 999。

前提：A 中不含 0（0 被用作"未填写"标记）；代码内部先 Arrays.sort（getMaxDigit 和取最大值都依赖升序）。

思路（从高位到低位）：
1. 能和 N 的当前位相等就相等，但个位除外——个位如果也相等，结果就等于 N，不满足"严格小于"
2. 遇到不能相等的位：填 A 中小于该位的最大数字，结束，之后所有位统一填 A 的最大值
3. 连更小的都没有：向高位回溯，找最近一个能降级的位，该位降级，之后全填最大值
4. 回溯到最高位都降不动：位数减一，全填最大值

```java
public String maxNumberLessThanN(long n, int[] digits) {
    Arrays.sort(digits); // 升序：getMaxDigit 和取最大值都依赖它
    Set<Integer> set = new HashSet<>();
    for (int d : digits) set.add(d);

    List<Integer> list = new ArrayList<>(); // 低位在前：[个位, 十位, ...]
    for (long t = n; t > 0; t /= 10) list.add((int) (t % 10));
    int size = list.size();

    int[] res = new int[size]; // 0 = 还没填（A 里没有 0，所以 0 可以当标记）
    for (int i = size - 1; i >= 0; i--) { // 从最高位往个位
        if (i > 0 && set.contains(list.get(i))) { // 能相等就相等（个位除外）
            res[i] = list.get(i);
            continue;
        }
        int lower = getMaxDigit(digits, list.get(i)); // A 中小于当前位的最大数字
        if (lower > 0) { res[i] = lower; break; }
        // 回溯：向高位找最近一个能降级的位
        boolean found = false;
        for (int j = i + 1; j < size; j++) {
            res[j] = 0; // 该位"保持相等"已不可行，废弃
            lower = getMaxDigit(digits, list.get(j));
            if (lower > 0) { res[j] = lower; found = true; break; }
        }
        if (!found) size--; // 所有高位都降不动：位数减一（修复了原文 C++ 漏掉的 i==最高位情况）
        break;
    }
    // 拼装：0 的位置全部填 A 的最大数字
    StringBuilder sb = new StringBuilder();
    for (int i = size - 1; i >= 0; i--) {
        sb.append(res[i] > 0 ? (char) (res[i] + '0') : (char) (digits[digits.length - 1] + '0'));
    }
    return sb.length() == 0 ? "-1" : sb.toString();
}

// A 中小于 target 的最大数字；没有则返回 0
private int getMaxDigit(int[] digits, int target) {
    for (int i = digits.length - 1; i >= 0; i--) {
        if (digits[i] < target) return digits[i];
    }
    return 0;
}
```

关键细节：
- "个位除外"是这个写法短的原因：N 每一位都在集合里的情况不用单独处理，走到个位时被迫降级，降不动就自然进入回溯
- 已验证：原文 5 个示例 + 5000 组随机暴力对照 + 20 万组随机互证全对
- 原文 C++ 有 bug：当第一个不匹配的位就是最高位且没有更小数字时（如 A={5,9}, N=100），回溯循环一次都不执行，不会减位数，输出 999 > N（错误，正确答案 99）。Java 版用 found 标记修复
- 如果面试官允许 A 含 0，用下面的版本（已通过 3 万组随机暴力对照 + 20 万组随机互证）

A 含 0 时的版本（与上面只差三处）：

1. 未填写标记从 0 改成 -1（0 变成合法数字了）
2. getMaxDigit 加 isFirst 参数：最高位禁止返回 0。原因：最高位降成 0 后，"0xxx" 数值上等于 xxx，后面再全填最大值可能反而大于 N。例：A={0,1}, N=100，若允许最高位降 0 再全填最大值，得到 0111 = 111 > 100（错误），正确答案是 11——最高位遇到 0 应该当作"降不动"，走位数减一的兜底，兜底全填最大值正好就是最优解
3. 例外：结果只有一位时（如 N=5, A={0,5}），0 本身就是合法的数（0 < 5），不是前导零，所以 isFirst 的条件是"是最高位且位数大于 1"

```java
public String maxNumberLessThanN(long n, int[] digits) {
    Arrays.sort(digits);
    if (digits[digits.length - 1] == 0) return n > 0 ? "0" : "-1"; // A={0} 特判
    Set<Integer> set = new HashSet<>();
    for (int d : digits) set.add(d);

    List<Integer> list = new ArrayList<>();
    for (long t = n; t > 0; t /= 10) list.add((int) (t % 10));
    int size = list.size();

    int[] res = new int[size];
    Arrays.fill(res, -1); // -1 = 还没填（0 现在是合法数字，不能当标记）
    for (int i = size - 1; i >= 0; i--) {
        if (i > 0 && set.contains(list.get(i))) { res[i] = list.get(i); continue; }
        int lower = getMaxDigit(digits, list.get(i), i == size - 1 && size > 1); // 最高位不许降成 0
        if (lower >= 0) { res[i] = lower; break; }
        boolean found = false;
        for (int j = i + 1; j < size; j++) {
            res[j] = -1;
            lower = getMaxDigit(digits, list.get(j), j == size - 1 && size > 1);
            if (lower >= 0) { res[j] = lower; found = true; break; }
        }
        if (!found) size--;
        break;
    }
    StringBuilder sb = new StringBuilder();
    for (int i = size - 1; i >= 0; i--) {
        sb.append(res[i] != -1 ? (char) (res[i] + '0') : (char) (digits[digits.length - 1] + '0'));
    }
    return sb.length() == 0 ? "-1" : sb.toString();
}

// 小于 target 的最大可用数字；isFirst 时不允许返回 0（避免前导零），没有则返回 -1
private int getMaxDigit(int[] digits, int target, boolean isFirst) {
    for (int i = digits.length - 1; i >= 0; i--) {
        if (digits[i] < target && !(isFirst && digits[i] == 0)) return digits[i];
    }
    return -1;
}
```

面试话术：先问清 A 的范围。A 是 1~9 就用主版本（短，用 0 当标记）；A 含 0 就用这个版本，主动讲出"最高位为什么禁止 0（0111 = 111 > 100 的例子）"是加分项。

6.2 分石子（最大化最小堆的石子数，牛客 NC565）

题意：n 堆石子，第 i 堆 a[i] 个。每次可以把一堆数量 > 1 的石子分成两堆（每堆至少 1 个）。要分裂出恰好 m 堆（m ≥ n），求这 m 堆中最小堆的最大可能值。
例：a=[3,5,6], m=5 → 答案 2：5 分成 2+3，6 分成 2+4，得到 [3,2,3,2,4]，最小堆为 2。

思路（二分答案）：
1. 对候选的最小堆大小 mid：每堆 a 最多能分出 floor(a/mid) 个大小 ≥ mid 的子堆（余数并进其中一堆即可），总堆数 Σ floor(a[i]/mid) ≥ m 就可行
2. "恰好 m 堆"不用特殊处理：每堆可选的子堆数在 [1, floor(a/mid)] 连续，总和范围是 [n, Σfloor]，m 落在范围内一定能取到
3. 可行则尝试更大的 mid（lo = mid + 1），不可行则缩小（hi = mid - 1）
4. 上界是 min(a[i])：分裂只会让堆变小，答案不可能超过初始最小堆

```java
public int maxMinPiles(int[] a, int m) {
    int lo = 1, hi = Integer.MAX_VALUE, ans = 1;
    for (int x : a) hi = Math.min(hi, x); // 上界：初始最小堆
    while (lo <= hi) {
        int mid = lo + (hi - lo) / 2;
        long cnt = 0; // long 防溢出
        for (int x : a) cnt += x / mid;
        if (cnt >= m) { ans = mid; lo = mid + 1; }
        else hi = mid - 1;
    }
    return ans;
}
```

实战提醒（字节特色，影响比题目本身更大）：

• 字节手撕是 ACM 模式（飞书 IDE / 字节在线环境），要自己写输入输出（Scanner / BufferedReader），不能只练 LC 的核心代码模式。高频题建议全部按 ACM 模式过一遍
• 写题时要边写边讲思路，沉默写完会扣分；写完主动报复杂度
• 智力题偶尔穿插：64 匹马 8 条跑道找最快 4 匹（11 轮）、赛马类问题，可单独准备
• 少数岗位要求手写 HashMap / 单例 / 线程池 / 生产者消费者等代码模板，可复用 01-multithreading.md 里的内容




