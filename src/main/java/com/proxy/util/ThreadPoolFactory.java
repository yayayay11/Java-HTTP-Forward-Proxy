package com.proxy.util;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ThreadPoolExecutor 工厂：统一参数 + 优雅关闭能力 + 拒绝策略避免任务丢失。
 *
 * 经验教训（来自类似项目）：
 * 1. corePoolSize 不能太小，否则 accept 到提交间的任务会走阻塞队列；
 * 2. 使用 CallerRunsPolicy 而非 AbortPolicy，避免任务被静默丢弃；
 * 3. 必须提供 shutdownGracefully，否则线程组泄漏会导致 JVM 无法退出。
 */
public final class ThreadPoolFactory {

    /** 隧道转发池的线程上限：每个隧道占 2 个线程 */
    private static final int DEFAULT_RELAY_MAX_THREADS = 512;

    private ThreadPoolFactory() {}

    public static ThreadPoolExecutor newProxyPool(int coreSize, int maxSize, int queueCap) {
        return new ThreadPoolExecutor(
                coreSize,
                maxSize,
                60L, TimeUnit.SECONDS,              // 空闲线程存活
                new LinkedBlockingQueue<>(queueCap), // 有界队列，防 OOM
                namedThreadFactory("proxy-worker-"),
                new ThreadPoolExecutor.CallerRunsPolicy() // 队列满时由提交线程执行，不丢任务
        );
    }

    /**
     * 隧道双向转发专用池。
     *
     * 与连接池不同，转发任务一旦在队列里排队，隧道就会处于"只有一个方向在转发"的半开状态，
     * 所以这里用 SynchronousQueue：有空闲线程就复用，没有就新建，绝不排队。
     * 达到上限后由调用方捕获 RejectedExecutionException 并关闭该隧道。
     */
    public static ThreadPoolExecutor newRelayPool() {
        return newRelayPool(DEFAULT_RELAY_MAX_THREADS);
    }

    public static ThreadPoolExecutor newRelayPool(int maxThreads) {
        return new ThreadPoolExecutor(
                0,
                maxThreads,
                60L, TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                namedThreadFactory("proxy-relay-"),
                new ThreadPoolExecutor.AbortPolicy()
        );
    }

    private static ThreadFactory namedThreadFactory(String namePrefix) {
        return new ThreadFactory() {
            private final AtomicInteger seq = new AtomicInteger(1);
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, namePrefix + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        };
    }

    /**
     * 优雅关闭：先拒绝新任务，等待正在执行的任务完成，超时后强杀。
     */
    public static void shutdownGracefully(ExecutorService pool, long timeout, TimeUnit unit) {
        if (pool == null || pool.isShutdown()) return;
        SimpleLogger.info("Shutting down thread pool...");
        pool.shutdown();
        try {
            if (!pool.awaitTermination(timeout, unit)) {
                SimpleLogger.warn("Pool did not terminate in " + timeout + " " + unit + "; forcing shutdown");
                pool.shutdownNow();
            }
        } catch (InterruptedException ie) {
            SimpleLogger.warn("Interrupted during pool shutdown; forcing");
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
        SimpleLogger.info("Thread pool shut down");
    }
}
