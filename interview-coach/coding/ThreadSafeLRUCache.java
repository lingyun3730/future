import java.util.concurrent.locks.ReentrantLock;
import java.util.*;
import java.util.concurrent.*;

/**
 * 线程安全 LRU Cache（Coupang 工程类 coding 练习 2）
 * <p>
 * 第一阶段（先不做 TTL）：
 * - 构造传入 capacity，容量 <= 0 抛 IllegalArgumentException
 * - V get(K key)：存在返回 value 并刷新为最近使用；不存在返回 null
 * - void put(K key, V value)：已存在则更新 value 并刷新为最近使用；
 * 不存在则插入，超出容量时淘汰最久未使用的条目
 * - 所有方法线程安全
 * - 不允许 null key（允许 null value 可选，先约定不允许更简单）
 * <p>
 * 要求手写 HashMap + 双向链表，不用 LinkedHashMap
 * <p>
 * 第二阶段（做完第一阶段再加）：
 * - 给每个 entry 加过期时间 TTL：构造传 ttlMillis；get 时惰性判断过期并删除；
 * 过期条目在 get 时视为不存在；可选后台清理线程
 */
public class ThreadSafeLRUCache<K, V> {

    // TODO: 内部节点类 Node（key, value, prev, next）
    // TODO: 字段：capacity, HashMap<K, Node>, 双向链表（dummy head/tail 哨兵）, 锁
    private class Node {
        K key;
        V value;
        Node next;
        Node pre;
        long expireAt;
    }

    private Node head;
    private Node tail;
    private int cap;
    private HashMap<K, Node> map;
    private final ReentrantLock lock = new ReentrantLock();
    private final long ttlNanos;

    public ThreadSafeLRUCache(int capacity) {
       this(capacity, -1);
    }

    public ThreadSafeLRUCache(int capacity, long ttlMillis) {
        if (capacity <= 0) throw new IllegalArgumentException("Capacity should be positive");
        if (ttlMillis <= 0 && ttlMillis != -1) throw new IllegalArgumentException("ttlMillis should be larger than 0 or -1 for non expiration");
        this.ttlNanos = (ttlMillis == -1) ? -1 : TimeUnit.MILLISECONDS.toNanos(ttlMillis);
        head = new Node();
        tail = new Node();
        head.next = tail;
        tail.pre = head;
        this.cap = capacity;
        map = new HashMap<>();
    }

    private boolean isExpired(Node node) {
        return ttlNanos > 0 && System.nanoTime() > node.expireAt;
    }

    public V get(K key) {
        lock.lock();
        try {
            Node node = map.get(key);
            if (node == null) {
                return null;
            }
            if (isExpired(node)) {
                removeNode(node);
                map.remove(node.key);
                return null;
            }
            removeNode(node);
            addNodeToHead(node);
            return node.value;
        } finally {
            lock.unlock();
        }
    }

    public void put(K key, V value) {
        lock.lock();
        try {
            Node node = map.get(key);
            if (node != null && isExpired(node)) {
                map.remove(node.key);
                removeNode(node);
                node = null;
            }
            if (node == null) {
                if (map.size() >= cap) {
                    //remove node
                    Node last = tail.pre;
                    map.remove(last.key);
                    removeNode(last);
                }
                node = new Node();
                node.key = key;
                node.value = value;
                node.expireAt = System.nanoTime() + ttlNanos;
                addNodeToHead(node);
                map.put(key, node);
            } else {
                node.value = value;
                removeNode(node);
                addNodeToHead(node);
            }
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        lock.lock();
        try {
            return map.size();
        } finally {
            lock.unlock();
        }
    }

    private void addNodeToHead(Node node) {
        Node next = head.next;
        head.next = node;
        node.pre = head;
        node.next = next;
        next.pre = node;
    }

    private void removeNode(Node node) {
        Node pre = node.pre;
        Node next = node.next;
        pre.next = next;
        next.pre = pre;
    }

    // 先写设计，再写代码；main 里至少测试：
    // 1) 容量 2，put(a,1) put(b,2) get(a) put(c,3) -> b 被淘汰
    // 2) put 已存在的 key 更新值并刷新顺序
    // 3) 多线程并发 put/get 不抛异常、size 不超过 capacity
    public static void main(String[] args) {
        // TODO
        // Test 1: 容量 2，put a,1 / b,2 / get(a) / put c,3 -> b 应被淘汰
        ThreadSafeLRUCache<String, Integer> threadSafeLRUCache = new ThreadSafeLRUCache<>(2);
        threadSafeLRUCache.put("a", 1);
        threadSafeLRUCache.put("b", 2);
        threadSafeLRUCache.get("a");
        threadSafeLRUCache.put("c", 3);
        System.out.println("get(b) after eviction (expect null): " + threadSafeLRUCache.get("b"));
        System.out.println("cache size is: " + threadSafeLRUCache.size());
        // Test 2: 更新已存在的 key：get(a) 后 a 是最近使用，put(b,3) 之后 b 被淘汰，put(a,10) 应该更新值并刷新顺序
        ThreadSafeLRUCache<String, Integer> updateCache = new ThreadSafeLRUCache<>(2);
        updateCache.put("a", 1);
        updateCache.put("b", 2);
        updateCache.get("a");
        updateCache.put("a", 10);
        System.out.println("get(a) after update (expect 10): " + updateCache.get("a"));
        System.out.println("get(b) still present (expect 2): " + updateCache.get("b"));
        // Test 3: concurrent put/get
        final int CAPACITY = 100;
        ThreadSafeLRUCache<Integer, Integer> concurrentCache = new ThreadSafeLRUCache<>(CAPACITY);
        int threadCount = 8;
        int opsPerThread = 10000;
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threadCount; t++) {
            final int tid = t;
            futures.add(pool.submit(() -> {
                Random random = new Random(tid);
                for (int i = 0; i < opsPerThread; i++) {
                    int key = random.nextInt(500);
                    if (tid % 2 == 0) {
                        concurrentCache.put(key, i);
                    } else {
                        concurrentCache.get(key);
                    }
                }
                return null;
            }));
        }
        try {
            for (Future<?> f : futures) {
                f.get(); // 有异常会在这里抛出来
            }
        } catch (Exception e) {
            throw new RuntimeException("concurrent test failed", e);
        } finally {
            pool.shutdown();
        }
        if (concurrentCache.size() > CAPACITY) {
            throw new AssertionError("size exceeds capacity: " + concurrentCache.size());
        }
        System.out.println("concurrent test passed, size = " + concurrentCache.size());


        ThreadSafeLRUCache<String, Integer> threadSafeLRUCache1 = new ThreadSafeLRUCache<>(2, 500); //500ms 的过期时间
        threadSafeLRUCache1.put("d", 10);
        System.out.println("The current value of 'd' is: " + threadSafeLRUCache1.get("d"));
        try {
            Thread.sleep(501);
        } catch(InterruptedException e) {
            //todo
        }
        System.out.println("After timeout, the current value of 'd' is: " + threadSafeLRUCache1.get("d"));
    }
}
