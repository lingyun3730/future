字节手撕 Java 输入输出与常用库速查

0. 两套环境先分清

- LeetCode：核心代码模式。类名 Solution，方法签名题目给好，不用处理输入输出，但非 java.lang 的类要自己写 import。
- 牛客 / 飞书 IDE（字节手撕）：ACM 模式。类名必须叫 Main（public class Main），文件 Main.java，不能写 package 声明，输入输出全部自己处理。

1. 万能模板（背下来）

Scanner 版（面试 90% 场景够用，写起来最快）：

```java
import java.util.*;

public class Main {
    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);
        int n = sc.nextInt();
        int[] nums = new int[n];
        for (int i = 0; i < n; i++) nums[i] = sc.nextInt();
        // ... 你的算法 ...
        System.out.println(result);
    }
}
```

BufferedReader 版（数据量大、按行读时用它，10^5 级别以上建议）：

```java
import java.util.*;
import java.io.*;

public class Main {
    public static void main(String[] args) throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
        int n = Integer.parseInt(br.readLine().trim());
        String[] parts = br.readLine().trim().split(" ");
        int[] nums = new int[n];
        for (int i = 0; i < n; i++) nums[i] = Integer.parseInt(parts[i]);
        // ...
        System.out.println(result);
    }
}
```

2. 高频输入模式速查

- 一行整数：int n = sc.nextInt();
- 一行数组（空格分隔）：循环 nextInt()，或 br.readLine().split(" ")
- 一行字符串：sc.next()（不吞空格）、sc.nextLine()（整行）
- 不知道多少个测试用例：while (sc.hasNextInt()) { ... }，或 while ((line = br.readLine()) != null && !line.isEmpty())
- 先读 n 再读 n 行的题：先 sc.nextInt()，然后必须补一句 sc.nextLine() 吃掉换行符，否则第一个 nextLine() 读到空串（经典坑）

3. 按题型常用 import

java.lang（不用 import，自动有）：
- String、StringBuilder（字符串题必备；循环里用 + 拼是 O(n^2)，必须用 StringBuilder）
- Integer / Long：parseInt、parseLong、MAX_VALUE、MIN_VALUE
- Math：max/min/abs/pow/sqrt
- Character：isDigit、toLowerCase、toUpperCase
- System.out.println / System.in

java.util.*（基本所有题都要）：
- Scanner
- ArrayList、LinkedList（LinkedList 当队列/栈用；LC 297 里 new LinkedList<>(Arrays.asList(data.split(",")))）
- HashMap、HashSet、TreeMap（floorKey/ceilingKey 按 key 二分）、TreeSet（floor/ceiling）、LinkedHashMap（LRU 用，按插入/访问序）
- ArrayDeque（双端队列；LC 239 滑动窗口最大值的单调队列用它，比 Stack 快）
- PriorityQueue（TopK；最大堆 new PriorityQueue<>((a,b) -> b - a)）
- Arrays（sort、binarySearch、fill、asList）
- Collections（sort、reverse、max、min、reverseOrder、swap）
- Random（蓄水池抽样 LC 382：new Random()）
- StringJoiner（带分隔符拼接，比 StringBuilder 省心）

java.io.*：BufferedReader、InputStreamReader（快速读入）

java.math.*：BigInteger、BigDecimal（大数相加相乘；面试一般要求手写模拟，先手写再用它验证）

多线程手写题（生产者消费者、交替打印 ABC）：
- java.util.concurrent.*：Semaphore、CountDownLatch、CyclicBarrier、BlockingQueue、ThreadPoolExecutor
- java.util.concurrent.locks.*：ReentrantLock + Condition
- java.util.concurrent.atomic.*：AtomicInteger
- 或者裸 synchronized + wait/notify

4. 高频库函数速查

Arrays：
- Arrays.sort(nums) 升序
- int[] 降序要装箱：Integer[] box = Arrays.stream(nums).boxed().toArray(Integer[]::new); Arrays.sort(box, Collections.reverseOrder());（面试里更简单：升序排完从后往前取）
- 二维数组按第一列排序：Arrays.sort(intervals, (a, b) -> a[0] - b[0])
- Arrays.binarySearch(arr, target)：找到返回下标，没找到返回 -(插入点+1)
- Arrays.fill(arr, val)

Map / 集合：
- Collections.sort(list)、Collections.reverse(list)
- new ArrayList<>(set) 快速去重
- map.getOrDefault(key, 0)、map.putIfAbsent、map.computeIfAbsent(k, v -> new ArrayList<>())（图邻接表常用）
- map.merge(key, 1, Integer::sum) 计数加一

堆：
- 最小堆（默认）：new PriorityQueue<>()
- 最大堆：new PriorityQueue<>(Collections.reverseOrder()) 或 (a, b) -> b - a
- 按元素第二维排序：new PriorityQueue<>((a, b) -> a[1] - b[1])

Deque：
- offerFirst/offerLast、pollFirst/pollLast、peekFirst/peekLast
- 单调队列去尾模板：while (!dq.isEmpty() && nums[dq.peekLast()] < x) dq.pollLast();

字符串：
- s.toCharArray()、s.charAt(i)、s.substring(begin, end)
- s.split(" ")：注意 Java 的 split 默认丢弃尾部空串；要保留用 s.split(",", -1)
- String.join(",", list)
- new String(chars)
- sb.append / reverse / deleteCharAt / insert / toString
- 字符转数字：c - '0'；数字转字符：(char)(d + '0')

5. 高频陷阱

- Scanner 的 nextInt() 后接 nextLine() 会读到空串，先补一句 nextLine()
- 循环里字符串拼接用 StringBuilder，别用 +=（O(n^2)）
- 求和、乘法先想溢出：需要时用 long，中间结果 (long)a * b
- Integer.parseInt 不会自动去空格，读行先 .trim()
- int[] 原始数组不能用 Collections.reverseOrder() 直接降序，要装箱
- split 后可能出现空串（连续分隔符），判断 isEmpty()
- PriorityQueue 比较器写 a - b 时小心 int 溢出，用 Integer.compare(a, b) 最稳
- 牛客上类名必须是 Main，不能带 package 语句，否则直接编译错误
