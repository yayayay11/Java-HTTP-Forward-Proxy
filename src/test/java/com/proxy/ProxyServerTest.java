package com.proxy;

import com.proxy.rules.BlockRule;
import com.proxy.rules.AllowAllRule;

import java.io.*;
import java.net.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * 测试 2：ProxyServer HTTP 端到端转发 + 规则拦截 + CONNECT 隧道。
 * 启动一个内置 EchoServer 作为"被代理方"，然后通过 ProxyServer 转发请求。
 */
public class ProxyServerTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("========== Test 2: ProxyServer ==========");

        EchoServer echo = new EchoServer(0); // 随机端口
        echo.start();

        // ---- 测试 A：HTTP GET 转发 ----
        ProxyServer proxy1 = new ProxyServer(0);
        proxy1.addRule(new AllowAllRule("allow"));
        proxy1.setPoolParams(2, 8, 16);
        proxy1.start();
        int proxyPort = proxy1.getPort();
        int echoPort  = echo.getPort();

        testHttpGetThroughProxy(proxyPort, echoPort);
        testConnectTunnel(proxyPort, echoPort);

        proxy1.stop();

        // ---- 测试 B：规则拦截（Block） ----
        ProxyServer proxy2 = new ProxyServer(0);
        proxy2.addRule(new BlockRule("block-echo").addExact("127.0.0.1").addExact("localhost"));
        proxy2.start();
        int proxyPort2 = proxy2.getPort();

        testHttpBlocked(proxyPort2, echoPort);

        proxy2.stop();

        // ---- 测试 C：并发压力 ----
        ProxyServer proxy3 = new ProxyServer(0);
        proxy3.addRule(new AllowAllRule("allow"));
        proxy3.setPoolParams(4, 32, 64);
        proxy3.start();
        int proxyPort3 = proxy3.getPort();

        testConcurrentRequests(proxyPort3, echoPort, 20, 50);

        proxy3.stop();
        echo.stop();

        System.out.println("------------------------------------------");
        System.out.println("  PASS: " + passed + "  FAIL: " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    static void testHttpGetThroughProxy(int proxyPort, int echoPort) throws Exception {
        // 通过代理发送绝对 URI 请求
        URL url = new URL("http://127.0.0.1:" + echoPort + "/hello?name=proxy");
        Proxy proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", proxyPort));
        HttpURLConnection conn = (HttpURLConnection) url.openConnection(proxy);
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);
        conn.setRequestMethod("GET");

        int code = conn.getResponseCode();
        String body = readFully(conn.getInputStream());
        System.out.println("  [INFO] GET -> " + code + " | " + body);

        check("testHttpGetThroughProxy: status 200", 200, code);
        check("testHttpGetThroughProxy: echo contains query params", true, body.contains("name=proxy"));
        conn.disconnect();
    }

    /**
     * CONNECT 隧道：代理应回 200 Connection Established，之后客户端的字节应原样到达上游、上游响应原样回来。
     * 用明文 echo 服务模拟 TLS 握手后的任意字节流。
     */
    static void testConnectTunnel(int proxyPort, int echoPort) throws Exception {
        try (Socket s = new Socket("127.0.0.1", proxyPort)) {
            s.setSoTimeout(5000);
            OutputStream out = s.getOutputStream();
            BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));

            out.write(("CONNECT 127.0.0.1:" + echoPort + " HTTP/1.1\r\nHost: 127.0.0.1:" + echoPort
                    + "\r\nProxy-Connection: keep-alive\r\n\r\n").getBytes("UTF-8"));
            out.flush();

            String status = br.readLine();
            System.out.println("  [INFO] CONNECT -> " + status);
            check("testConnectTunnel: 200 Connection Established", true,
                    status != null && status.startsWith("HTTP/1.1 200"));
            String h;
            while ((h = br.readLine()) != null && !h.isEmpty()) { /* 跳过剩余响应头 */ }

            // 隧道已建立：在里面发一个普通 HTTP 请求，应原样到达 echo 服务并拿回响应
            out.write(("GET /via-tunnel HTTP/1.1\r\nHost: 127.0.0.1:" + echoPort + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
            out.flush();

            String respStatus = br.readLine();
            StringBuilder body = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) body.append(line);
            check("testConnectTunnel: upstream status relayed", true,
                    respStatus != null && respStatus.contains("200"));
            check("testConnectTunnel: upstream body relayed", true, body.toString().contains("ECHO GET /via-tunnel"));
        }
    }

    static void testHttpBlocked(int proxyPort, int echoPort) throws Exception {
        // 发请求到被 BlockRule 拦截的 host（127.0.0.1）
        URL url = new URL("http://127.0.0.1:" + echoPort + "/blocked");
        Proxy proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", proxyPort));
        HttpURLConnection conn = (HttpURLConnection) url.openConnection(proxy);
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);
        conn.setRequestMethod("GET");

        try {
            int code = conn.getResponseCode();
            System.out.println("  [INFO] BLOCK test -> status " + code);
            check("testHttpBlocked: returns 403", 403, code);
        } catch (IOException ioe) {
            // HttpURLConnection 在 4xx 时会抛，但也能通过 getErrorStream 读到
            int code = conn.getResponseCode();
            check("testHttpBlocked: returns 403", 403, code);
        }
    }

    static void testConcurrentRequests(int proxyPort, int echoPort, int concurrency, int perThread) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch latch = new CountDownLatch(concurrency * perThread);
        AtomicInteger successes = new AtomicInteger(0);
        AtomicInteger failures  = new AtomicInteger(0);

        for (int i = 0; i < concurrency; i++) {
            pool.submit(() -> {
                try {
                    for (int j = 0; j < perThread; j++) {
                        try {
                            URL url = new URL("http://127.0.0.1:" + echoPort + "/concurrent");
                            Proxy proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", proxyPort));
                            HttpURLConnection conn = (HttpURLConnection) url.openConnection(proxy);
                            conn.setConnectTimeout(5000);
                            conn.setReadTimeout(5000);
                            if (conn.getResponseCode() == 200) successes.incrementAndGet();
                            else failures.incrementAndGet();
                            conn.disconnect();
                        } catch (Exception e) {
                            failures.incrementAndGet();
                        } finally {
                            latch.countDown();
                        }
                    }
                } catch (Exception ignore) {}
            });
        }

        boolean done = latch.await(30, TimeUnit.SECONDS);
        pool.shutdown();
        pool.awaitTermination(5, TimeUnit.SECONDS);

        System.out.println("  [INFO] concurrency=" + concurrency + " perThread=" + perThread
                + " success=" + successes.get() + " fail=" + failures.get() + " done=" + done);
        check("testConcurrentRequests: all 1000 requests succeeded", true, successes.get() == concurrency * perThread);
        check("testConcurrentRequests: no failure", 0, failures.get());
    }

    static String readFully(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int n;
        while ((n = in.read(buf)) != -1) baos.write(buf, 0, n);
        return baos.toString("UTF-8");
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

    // ============================================================
    //  内置 EchoServer：接收 HTTP GET/POST，原样回显 path + body
    // ============================================================

    static class EchoServer {
        private final ServerSocket ss;
        private volatile boolean running;
        private Thread acceptThread;
        private final ExecutorService pool = Executors.newCachedThreadPool();

        EchoServer(int port) throws IOException {
            ss = new ServerSocket(port);
        }

        int getPort() { return ss.getLocalPort(); }

        void start() {
            running = true;
            acceptThread = new Thread(() -> {
                try {
                    while (running) {
                        Socket s = ss.accept();
                        pool.submit(() -> handle(s));
                    }
                } catch (IOException ignored) {}
            }, "echo-acceptor");
            acceptThread.setDaemon(true);
            acceptThread.start();
        }

        void stop() {
            running = false;
            try { ss.close(); } catch (IOException ignored) {}
            pool.shutdown();
        }

        static void handle(Socket s) {
            try (s) {
                s.setSoTimeout(10_000);
                InputStream in = new BufferedInputStream(s.getInputStream());
                OutputStream out = new BufferedOutputStream(s.getOutputStream());

                BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
                String line = br.readLine();
                if (line == null) return;
                String[] parts = line.split(" ", 3);
                String method = parts.length > 0 ? parts[0] : "GET";
                String path   = parts.length > 1 ? parts[1] : "/";

                // 读头
                String cl = "0";
                String h;
                while ((h = br.readLine()) != null && !h.isEmpty()) {
                    if (h.toLowerCase().startsWith("content-length:")) {
                        cl = h.substring(15).trim();
                    }
                }

                // 读 body
                int bodyLen;
                try { bodyLen = Integer.parseInt(cl); } catch (NumberFormatException nfe) { bodyLen = 0; }
                StringBuilder body = new StringBuilder();
                if (bodyLen > 0) {
                    char[] buf = new char[bodyLen];
                    br.read(buf);
                    body.append(buf);
                }

                String resp = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n"
                        + "Connection: close\r\n\r\n"
                        + "ECHO " + method + " " + path + " body=[" + body + "]";
                out.write(resp.getBytes("UTF-8"));
                out.flush();
            } catch (IOException ignored) {}
        }
    }
}
