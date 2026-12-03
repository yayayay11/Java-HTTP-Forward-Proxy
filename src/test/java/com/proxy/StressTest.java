package com.proxy;

import com.proxy.rules.AllowAllRule;
import com.proxy.util.ThreadPoolFactory;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 测试 3：线程池 + 优雅关闭 + 线程泄漏检测 + 内存安全。
 *
 * 关注点（同类项目中常见的 P0 问题）：
 * - 线程池 shutdown 后不会残留非守护线程
 * - 反复创建/销毁代理服务不会累积线程
 * - 高并发下队列有界 + CallerRunsPolicy 不丢任务
 * - OOM 防护：大量并发请求后内存不会持续增长（GC 后回落）
 */
public class StressTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("========== Test 3: Stress & Resource Leak ==========");

        testThreadPoolShutdown();
        testRepeatedStartStop();
        testBoundedQueueNoOOM();
        testCallerRunsPolicy();

        System.out.println("------------------------------------------");
        System.out.println("  PASS: " + passed + "  FAIL: " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    static void testThreadPoolShutdown() throws Exception {
        // 创建一个短生命周期的线程池，提交任务后关闭
        ThreadPoolExecutor pool = ThreadPoolFactory.newProxyPool(2, 4, 8);
        CountDownLatch latch = new CountDownLatch(100);
        for (int i = 0; i < 100; i++) {
            pool.submit(() -> latch.countDown());
        }
        boolean allDone = latch.await(5, TimeUnit.SECONDS);
        check("testThreadPoolShutdown: all 100 tasks completed", true, allDone);

        ThreadPoolFactory.shutdownGracefully(pool, 3, TimeUnit.SECONDS);
        check("testThreadPoolShutdown: pool terminated", true, pool.isTerminated());
    }

    static void testRepeatedStartStop() throws Exception {
        // 连续创建/销毁 10 个 ProxyServer，检查线程数不累积
        Runtime runtime = Runtime.getRuntime();
        int before = Thread.activeCount();
        System.gc(); // 尽量清理

        for (int i = 0; i < 10; i++) {
            ProxyServer s = new ProxyServer(0);
            s.addRule(new AllowAllRule("allow"));
            s.setPoolParams(2, 4, 8);
            s.start();
            // 短暂运行接受几个连接再关闭
            Thread.sleep(50);
            s.stop();
        }
        System.gc();
        Thread.sleep(200);

        int after = Thread.activeCount();
        System.out.println("  [INFO] active threads before=" + before + " after=" + after);
        // 允许多余 5 个线程（GC 线程等），不应有 10 个 server 的残留
        check("testRepeatedStartStop: no accumulated threads", true, after - before < 10);
    }

    static void testBoundedQueueNoOOM() throws Exception {
        // 核心大小为 1，max 为 1，队列容量 100
        // 提交 1000 个阻塞任务（每个持有 Semaphore），CallerRunsPolicy 会让主线程也参与执行
        ThreadPoolExecutor pool = ThreadPoolFactory.newProxyPool(1, 1, 100);
        Semaphore sem = new Semaphore(0);
        AtomicInteger completed = new AtomicInteger(0);

        long memBefore = usedMemory();
        System.out.println("  [INFO] heap used before tasks: " + memBefore + " KB");

        // 提交前 100 个阻塞任务填满队列
        for (int i = 0; i < 100; i++) {
            pool.submit(() -> { sem.acquireUninterruptibly(); completed.incrementAndGet(); });
        }
        // 再提交 900 个——CallerRunsPolicy 会同步执行这些（但这些任务会 acquire 而阻塞，
        // 不过没关系，我们只是验证不会 OOM）
        try {
            for (int i = 0; i < 900; i++) {
                pool.submit(() -> { completed.incrementAndGet(); }); // 非阻塞任务会在主线程同步跑
            }
        } catch (OutOfMemoryError oom) {
            check("testBoundedQueueNoOOM: no OOM", true, false);
            throw oom;
        } finally {
            // 释放前 100 个阻塞任务
            sem.release(100);
        }

        ThreadPoolFactory.shutdownGracefully(pool, 5, TimeUnit.SECONDS);

        long memAfter = usedMemory();
        System.out.println("  [INFO] heap used after shutdown + GC: " + memAfter + " KB");

        check("testBoundedQueueNoOOM: all 1000 tasks executed", 1000, completed.get());
        // GC 后内存应该回落（允许多余 1MB 因为 JVM 可能不立即归还）
        check("testBoundedQueueNoOOM: memory stable after GC", true, memAfter < memBefore + 2048);
    }

    static void testCallerRunsPolicy() throws Exception {
        // 核心=1，max=1，队列=1 —— 让 CallerRunsPolicy 被触发
        ThreadPoolExecutor pool = ThreadPoolFactory.newProxyPool(1, 1, 1);
        AtomicInteger counter = new AtomicInteger(0);
        AtomicInteger callerThreadHits = new AtomicInteger(0);
        String mainThread = Thread.currentThread().getName();

        // 先启动一个阻塞任务占住唯一 worker
        Semaphore hold = new Semaphore(0);
        pool.submit(() -> { hold.acquireUninterruptibly(); counter.incrementAndGet(); });

        // 再提交 1 个填满队列
        pool.submit(() -> counter.incrementAndGet());

        // 第 3 个必然触发 CallerRunsPolicy（由提交线程 = main 线程执行）
        CountDownLatch latch = new CountDownLatch(1);
        pool.submit(() -> {
            if (mainThread.equals(Thread.currentThread().getName())) callerThreadHits.incrementAndGet();
            counter.incrementAndGet();
            latch.countDown();
        });
        latch.await(3, TimeUnit.SECONDS);
        hold.release();
        ThreadPoolFactory.shutdownGracefully(pool, 3, TimeUnit.SECONDS);

        check("testCallerRunsPolicy: all 3 tasks executed", 3, counter.get());
        check("testCallerRunsPolicy: main thread executed one task", 1, callerThreadHits.get());
    }

    static long usedMemory() {
        Runtime r = Runtime.getRuntime();
        System.gc();
        System.gc();
        return (r.totalMemory() - r.freeMemory()) / 1024;
    }

    static void check(String name, Object expected, Object actual) {
        boolean ok = (expected == null && actual == null) || (expected != null && expected.equals(actual));
        if (ok) {
            passed++;
            System.out.println("  [PASS] " + name);
        } else {
            failed++;
            System.out.println("  [FAIL] " + name + "  expected=" + expected + "  actual=" + actual);
        }
    }
}
