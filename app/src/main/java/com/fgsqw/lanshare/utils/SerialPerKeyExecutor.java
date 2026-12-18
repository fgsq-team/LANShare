package com.fgsqw.lanshare.utils;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 按 key 串行、跨 key 并发、并发总量有上限的任务派发器。
 * <p>文件发送原来靠 {@link ParameterizedTaskQueue} 的单条消费线程把所有传输排队：群发给 N 台时，
 * N 条连接都建好了、对方也都点了接受，却有 N-1 台在零进度干等，总耗时≈单台×N。这里把排队粒度
 * 从「全局一条队」改成「每台设备一条队」：同一台设备仍然严格按提交顺序传（一条会话里连续发两批
 * 文件不会互相插队），不同设备并行，同时在传的设备数不超过构造时给的并发度。</p>
 * <p>不用「线程池 + 每 key 一把锁」的写法：那样会有若干线程只是卡在锁上等着，白占并发额度，
 * 极端情况下 4 个线程全卡在同一台设备的锁上，另外 3 台反而一点进度没有。这里让「谁抢到某台设备
 * 的执行权」显式化，一条设备队只跑一个 drain 任务，卡住的就是它自己的那份带宽。</p>
 */
public class SerialPerKeyExecutor {

    private final ExecutorService pool;
    /** 每台设备待传的任务，key 为设备标识；只在 {@link #locks} 上同步访问 */
    private final Map<String, Deque<Runnable>> pending = new HashMap<>();
    /** 已经在跑 drain 的设备，用来保证一台设备同时只有一个执行体 */
    private final Set<String> draining = new HashSet<>();
    private final Object locks = new Object();

    public SerialPerKeyExecutor(int parallelism) {
        this.pool = Executors.newFixedThreadPool(Math.max(1, parallelism));
    }

    /**
     * 提交一个任务。同一 key 的任务按提交顺序执行，不同 key 之间并发，最多 {@code parallelism} 个 key 同时在跑。
     */
    public void execute(String key, Runnable task) {
        boolean startDrain;
        synchronized (locks) {
            Deque<Runnable> queue = pending.get(key);
            if (queue == null) {
                queue = new ArrayDeque<>();
                pending.put(key, queue);
            }
            queue.add(task);
            startDrain = draining.add(key);
        }
        if (startDrain) {
            pool.execute(() -> drain(key));
        }
    }

    /**
     * 一条设备队的执行体：取一个跑一个，队列空了就让位。
     * <p>任务抛异常不能让执行体退出：那样 {@link #draining} 里的 key 不会被摘掉，这台设备以后
     * 再提交任务就没人 drain 了，看上去就是「发文件彻底不动了」。</p>
     */
    private void drain(String key) {
        while (true) {
            Runnable task;
            synchronized (locks) {
                Deque<Runnable> queue = pending.get(key);
                if (queue == null || queue.isEmpty()) {
                    draining.remove(key);
                    pending.remove(key);
                    return;
                }
                task = queue.poll();
            }
            try {
                task.run();
            } catch (Throwable ignored) {
                // 任务自己负责记录（发送路径里 process 已经打了日志），这里只保证整条队不断。
            }
        }
    }
}
