package com.proxy;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * QPS 压测工具 —— 纯 JDK 实现，不依赖 JMeter/wrk 等外部工具。
 *
 * 它做三件事：
 *  1. 在本机起一个极简 HTTP 后端（固定返回 200 OK），作为稳定的被代理目标；
 *  2. 用固定线程池模拟 N 个并发用户，每个线程循环发请求；
 *  3. 统计成功数、总耗时、QPS 与延迟分位数。
 *
 * 为什么用本地后端而不是 example.com：
 *  外网延迟和抖动会淹没代理本身的性能，测出来的数字没有意义。
 *  本地后端几乎零延迟，测出来的才是代理自己的处理能力。
 *
 * 用法：
 *   java -cp "build/classes;build/test-classes" com.proxy.ThroughputBenchmark <代理端口> <并发数> <每线程请求数> [后端端口]
 * 例：
 *   java -cp "build/classes;build/test-classes" com.proxy.ThroughputBenchmark 18888 50 200
 */
public final class ThroughputBenchmark {

    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS    = 5000;

    private static ExecutorService backendExecutor;

    private ThroughputBenchmark() {}

    public static void main(String[] args) throws Exception {
        int proxyPort   = args.length > 0 ? Integer.parseInt(args[0]) : 18888;
        int threads     = args.length > 1 ? Integer.parseInt(args[1]) : 50;
        int perThread   = args.length > 2 ? Integer.parseInt(args[2]) : 200;
        int backendPort = args.length > 3 ? Integer.parseInt(args[3]) : 9999;

        int total = threads * perThread;
        System.out.println("=== QPS benchmark ===");
        System.out.println("proxy=127.0.0.1:" + proxyPort
                + "  backend=127.0.0.1:" + backendPort
                + "  threads=" + threads + "  requests/thread=" + perThread
                + "  total=" + total);

        HttpServer backend = startBackend(backendPort);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        long[] latencies = new long[total];
        AtomicInteger cursor  = new AtomicInteger();
        AtomicInteger success = new AtomicInteger();
        AtomicInteger failed  = new AtomicInteger();
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch doneGate  = new CountDownLatch(threads);

        for (int t = 0; t < threads; t++) {
            pool.execute(() -> {
                try {
                    startGate.await();
                    for (int i = 0; i < perThread; i++) {
                        long begin = System.nanoTime();
                        boolean ok = oneRequest(proxyPort, backendPort);
                        long cost = (System.nanoTime() - begin) / 1_000_000L;
                        int slot = cursor.getAndIncrement();
                        if (slot < latencies.length) latencies[slot] = cost;
                        if (ok) success.incrementAndGet();
                        else    failed.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneGate.countDown();
                }
            });
        }

        startGate.countDown();
        long t0 = System.nanoTime();
        doneGate.await();
        double seconds = (System.nanoTime() - t0) / 1_000_000_000.0;

        pool.shutdownNow();
        backend.stop(0);
        if (backendExecutor != null) backendExecutor.shutdownNow();

        int actual = cursor.get();
        long[] measured = Arrays.copyOf(latencies, actual);
        Arrays.sort(measured);
        double qps = seconds > 0 ? success.get() / seconds : 0;

        System.out.println("--- result ---");
        System.out.printf("elapsed : %.3f s%n", seconds);
        System.out.println("success : " + success.get() + " / " + total);
        System.out.println("failed  : " + failed.get());
        System.out.printf("QPS     : %.1f requests/s%n", qps);
        if (measured.length > 0) {
            System.out.println("latency : avg " + avg(measured)
                    + " ms | p50 " + pct(measured, 50)
                    + " ms | p95 " + pct(measured, 95)
                    + " ms | p99 " + pct(measured, 99) + " ms");
        }
    }

    /** 在本机启动一个稳定后端，避免外网抖动影响测量。 */
    private static HttpServer startBackend(int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/ping", exchange -> {
            byte[] body = "OK".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        backendExecutor = Executors.newFixedThreadPool(8);
        server.setExecutor(backendExecutor);
        server.start();
        return server;
    }

    /** 发一次完整请求：连代理 -> 发绝对 URL -> 读完整响应，成功返回 true。 */
    private static boolean oneRequest(int proxyPort, int backendPort) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", proxyPort), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(READ_TIMEOUT_MS);
            String request = "GET http://127.0.0.1:" + backendPort + "/ping HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + backendPort + "\r\n"
                    + "Connection: close\r\n\r\n";
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.UTF_8));
            out.flush();

            InputStream in = socket.getInputStream();
            byte[] buf = new byte[512];
            int n = in.read(buf);
            if (n < 0) return false;
            String head = new String(buf, 0, n, StandardCharsets.ISO_8859_1);
            while (in.read(buf) != -1) { /* 读到 EOF，确保响应完整 */ }
            return head.startsWith("HTTP/1.1 200");
        } catch (Exception e) {
            return false;
        }
    }

    private static long avg(long[] sorted) {
        long sum = 0;
        for (long v : sorted) sum += v;
        return sorted.length == 0 ? 0 : sum / sorted.length;
    }

    private static long pct(long[] sorted, int p) {
        if (sorted.length == 0) return 0;
        int idx = (int) Math.ceil(sorted.length * p / 100.0) - 1;
        return sorted[Math.max(0, Math.min(idx, sorted.length - 1))];
    }
}
