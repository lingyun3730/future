import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.TimeUnit;

/**
 * 手写有界阻塞队列（Coupang 工程类 coding 练习 1）
 *
 * 要求：
 * - 构造时 capacity <= 0 抛 IllegalArgumentException
 * - enqueue(null) 抛 NullPointerException
 * - 队列满时 enqueue 阻塞，队列空时 dequeue 阻塞
 * - 用环形数组实现；ReentrantLock + 两个 Condition（notFull / notEmpty）
 * - 方法签名：void enqueue(T item) throws InterruptedException
 *             T dequeue() throws InterruptedException
 *             int size()
 */
public class BoundedBlockingQueue<T> {

    // TODO: 字段
     private final Object[] items; //(或泛型数组，注意创建方式)
     private final int capacity;
     private int head;   // 队头下标
     private int tail;   // 下一个写入位置
     private int count;  // 当前元素个数
     private final ReentrantLock lock = new ReentrantLock();
     private final Condition notFull = lock.newCondition();
     private final Condition notEmpty = lock.newCondition();

    public BoundedBlockingQueue(int capacity) {
        // TODO: 校验 capacity，初始化数组和字段
        head = 0;
        tail = -1;
        count = 0;
        this.capacity = capacity;
        if(capacity <= 0) {
            throw new IllegalArgumentException("capacity could not be negative");
        }
        items = new Object[capacity];
    }

    public void enqueue(T item) throws InterruptedException {
        // TODO:
        // 1. 判空
        // 2. lock.lock()，try 里 while (count == capacity) notFull.await();
        // 3. 放入 tail 位置，推进 tail（取模），count++
        // 4. notEmpty.signal()
        // 5. finally 里 unlock
        if(item == null) {
            throw new NullPointerException("item is null");
        }
        lock.lock();
        try {
            while(count == capacity) {
                notFull.await();
            }
            tail = (tail + 1) % capacity;
            items[tail] = item;
            count ++;
            notEmpty.signal();
        }  finally {
            lock.unlock();
        }
    }

    public T dequeue() throws InterruptedException {
        // TODO:
        // 1. lock.lock()，try 里 while (count == 0) notEmpty.await();
        // 2. 取出 head 位置元素，清空槽位（帮助 GC），推进 head，count--
        // 3. notFull.signal()
        // 4. 返回元素；finally 里 unlock
        lock.lock();
        try {
            while(count == 0) {
                notEmpty.await();
            }
            T element = (T) items[head];
            items[head] = null;
            head = (head + 1) % capacity;
            count--;
            notFull.signal();
            return element;
        } finally {
            lock.unlock();
        }
    }

    //non-blocking  offer, return return false directly
    public boolean offer(T item) {
        lock.lock();
        try {
            if (item == null) {
                throw new NullPointerException("item should never be null");
            }
            if(count == capacity) {
                return false;
            }
            tail = (tail + 1) % capacity;
            items[tail] = item;
            count ++;
            notEmpty.signal();
            return true;
        } finally {
            lock.unlock();
        }
    }

    //non-blocking poll(), return null directly when there is no element
    public T poll() {
        lock.lock();
        try {
            if(count == 0) {
                return null;
            }
            T item = (T) items[head];
            items[head] = null;
            head = (head + 1) % capacity;
            count--;
            notFull.signal();
            return item;
        } finally {
            lock.unlock();
        }
    }

    //带超时的
    public T poll(long timeout, TimeUnit unit) throws InterruptedException {
        long nanos = unit.toNanos(timeout);
        lock.lock();
        try {
           while(count == 0) {
               if(nanos <= 0) {
                   return null;
               }
               nanos = notEmpty.awaitNanos(nanos);
           }
           T item = (T) items[head];
           items[head] = null;
           head = (head + 1) % capacity;
           count --;
           notFull.signal();
           return item;
        } finally {
            lock.unlock();
        }
    }

    // 带超时的
    public boolean offer(T item, long timeout, TimeUnit unit) throws InterruptedException {
        if(item == null) {
            throw new NullPointerException("item should not be null");
        }
        long nanos = unit.toNanos(timeout);
        lock.lock();
        try{
            while(count == capacity) {
                if(nanos <= 0) {
                    return false;
                }
                nanos = notFull.awaitNanos(nanos);
            }
            tail = (tail + 1) % capacity;
            items[tail] = item;
            count ++;
            notEmpty.signal();
            return true;
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        // TODO: 加锁读取 count，或说明为什么可以直接读
        lock.lock();
        try {
            return count;
        } finally {
            lock.unlock();
        }
    }

    // 可选：写一个 main 做简单并发测试
    public static void main(String[] args) throws InterruptedException {
        // TODO: 1 个生产者 + 1 个消费者，或多个线程验证不丢不重、阻塞生效
        BoundedBlockingQueue<Integer> queue = new BoundedBlockingQueue<>(1);
        System.out.println("enqueue status is :" + queue.offer(1));
        System.out.println("enqueue status is :" + queue.offer(2));
        System.out.println("pull non blocking :" + queue.poll());
        System.out.println("pull non blocking :" + queue.poll());

        BoundedBlockingQueue<Integer> queue2 = new BoundedBlockingQueue<>(1);
        System.out.println("enqueue with timeout is :" + queue2.offer(1, 500, TimeUnit.MILLISECONDS));
        System.out.println("enqueue with timeout is :" + queue2.offer(2, 500, TimeUnit.MILLISECONDS));
        System.out.println("pull with timeout :" + queue2.poll(500, TimeUnit.MILLISECONDS));
        System.out.println("pull with timeout :" + queue2.poll(500, TimeUnit.MILLISECONDS));

        BoundedBlockingQueue<Integer> queue1 = new BoundedBlockingQueue<>(5);
        Thread t1 = new Thread(() -> {
            try {
                for(int i = 1; i <=100; i++) {
                    queue1.enqueue(i);
                    System.out.println("写入" + i);
                    Thread.sleep(100);
                }
            } catch(InterruptedException e) {
                e.printStackTrace();
            }
        });
        Thread t2 = new Thread(() -> {
            try {
                for(;;) {
                    System.out.println("读出" + queue1.dequeue());
                        Thread.sleep(100);
                }
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
        });
        t1.start();
        t2.start();
    }
}
