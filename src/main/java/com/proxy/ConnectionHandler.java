package com.proxy;

import com.proxy.util.AddressGuard;
import com.proxy.util.SimpleLogger;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * 单个客户端连接的处理逻辑（Runnable，由线程池调度）。
 *
 * 支持两种代理模式：
 *  1. HTTP CONNECT 隧道 —— 客户端显式请求建立到目标的隧道（HTTPS 必备）
 *  2. 普通 HTTP 请求转发 —— 客户端发完整 URL，代理代为转发
 *
 * 资源管理要点（参考同类项目的内存泄漏教训）：
 *  - 所有 Socket/Stream 都用 try-with-resources，确保关闭；
 *  - 两个转发线程（client→remote、remote→client）必须都能感知对端关闭并退出；
 *  - 设置 SO_TIMEOUT 避免僵尸连接永久占用线程。
 */
public class ConnectionHandler implements Runnable {

    /** 单次读取的缓冲大小：8KB，兼顾吞吐量与堆占用 */
    private static final int BUF_SIZE = 8192;
    /** 连接/读写超时（毫秒） */
    private static final int SO_TIMEOUT_MS = 30_000;
    /** 连接远程服务器的超时 */
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    /** 单行请求头/块大小行的最大长度，超过视为恶意输入（防内存耗尽） */
    private static final int MAX_LINE_BYTES = 16 * 1024;

    private final Socket clientSocket;
    private final RuleEngine ruleEngine;
    private final ExecutorService relayPool; // 用于隧道模式的双向转发线程
    private final StatsCollector stats;      // 可为 null（测试/嵌入场景）

    public ConnectionHandler(Socket clientSocket, RuleEngine ruleEngine, ExecutorService relayPool) {
        this(clientSocket, ruleEngine, relayPool, null);
    }

    public ConnectionHandler(Socket clientSocket, RuleEngine ruleEngine,
                             ExecutorService relayPool, StatsCollector stats) {
        this.clientSocket = clientSocket;
        this.ruleEngine = ruleEngine;
        this.relayPool = relayPool;
        this.stats = stats;
    }

    @Override
    public void run() {
        String clientAddr = clientSocket.getRemoteSocketAddress().toString();
        SimpleLogger.info("Accepted connection from " + clientAddr);
        if (stats != null) stats.recordConnection();
        try (clientSocket) {
            clientSocket.setSoTimeout(SO_TIMEOUT_MS);
            BufferedInputStream  clientIn  = new BufferedInputStream(clientSocket.getInputStream());
            BufferedOutputStream clientOut = new BufferedOutputStream(clientSocket.getOutputStream());

            // 读取请求首行："CONNECT host:port HTTP/1.1" 或 "GET http://host:port/path HTTP/1.1"
            String requestLine = readLine(clientIn);
            if (requestLine == null || requestLine.isEmpty()) {
                SimpleLogger.warn("Empty request from " + clientAddr);
                return;
            }
            SimpleLogger.debug("[" + clientAddr + "] " + requestLine);

            String[] parts = requestLine.split(" ", 3);
            if (parts.length < 2) {
                writeHttpError(clientOut, 400, "Bad Request");
                return;
            }
            String method = parts[0].toUpperCase();
            String target = parts[1];

            if ("CONNECT".equals(method)) {
                handleConnect(target, clientIn, clientOut, clientAddr);
            } else {
                handleHttp(method, target, clientIn, clientOut, clientAddr);
            }
        } catch (SocketTimeoutException ste) {
            SimpleLogger.info("Connection timeout from " + clientAddr);
        } catch (IOException ioe) {
            SimpleLogger.debug("Connection closed: " + clientAddr + " - " + ioe.getMessage());
        } catch (Exception e) {
            SimpleLogger.error("Unexpected error handling " + clientAddr, e);
        }
        SimpleLogger.info("Connection closed: " + clientAddr);
    }

    // =====================================================================
    //  HTTP CONNECT 隧道模式
    // =====================================================================

    private void handleConnect(String target, BufferedInputStream clientIn,
                               BufferedOutputStream clientOut, String clientAddr) throws IOException {
        String[] hostPort = parseHostPort(target);
        if (hostPort == null || hostPort[1] == null) {
            writeHttpError(clientOut, 400, "Bad Request: CONNECT target must be host:port");
            return;
        }
        String host = hostPort[0];
        int port = Integer.parseInt(hostPort[1]);

        RuleEngine.MatchResult mr = ruleEngine.resolve(host, port);
        if (stats != null) stats.recordDecision(mr.action, mr.ruleName, host, port);
        if (mr.action == Rule.Action.BLOCK) {
            SimpleLogger.info("BLOCKED " + clientAddr + " -> " + host + ":" + port + " [" + mr.ruleName + "]");
            writeHttpError(clientOut, 403, "Forbidden by proxy rule");
            return;
        }

        // 若路由重写，使用新地址
        String realHost = (mr.action == Rule.Action.ROUTE && mr.routeHost != null) ? mr.routeHost : host;
        int    realPort = (mr.action == Rule.Action.ROUTE && mr.routePort > 0)      ? mr.routePort : port;

        // 先把 CONNECT 请求自带的请求头读完，避免残留在 socket 里的头字节被当成隧道数据转发给上游
        readHeaders(clientIn);

        // 连接前安全检查：防止域名解析到内网地址（DNS rebinding）
        AddressGuard.Result guard = AddressGuard.check(realHost);
        if (!guard.allowed) {
            SimpleLogger.info("BLOCKED by AddressGuard " + clientAddr + " -> " + guard.reason);
            if (stats != null) stats.recordDecision(Rule.Action.BLOCK, "address-guard", host, port);
            writeHttpError(clientOut, 403, "Forbidden: unsafe address (" + guard.reason + ")");
            return;
        }

        // 建立到远程服务器的连接
        try (Socket remote = new Socket()) {
            remote.connect(new InetSocketAddress(realHost, realPort), CONNECT_TIMEOUT_MS);
            remote.setSoTimeout(SO_TIMEOUT_MS);

            // 200 Connection Established
            clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            clientOut.flush();

            SimpleLogger.info("CONNECT tunnel established: " + clientAddr + " -> " + host + ":" + port
                    + (mr.action == Rule.Action.ROUTE ? " (routed to " + realHost + ":" + realPort + ")" : ""));

            // 双向转发 —— 用 shutdownInput/shutdownOutput 做半关闭检测
            relay(clientSocket.getInputStream(),  clientSocket.getOutputStream(),
                  remote.getInputStream(),       remote.getOutputStream(),
                  remote);
        } catch (IOException e) {
            SimpleLogger.warn("CONNECT failed to " + realHost + ":" + realPort + " - " + e.getMessage());
            writeHttpError(clientOut, 502, "Bad Gateway: remote unreachable");
        }
    }

    // =====================================================================
    //  普通 HTTP 请求转发
    // =====================================================================

    private void handleHttp(String method, String target, BufferedInputStream clientIn,
                            BufferedOutputStream clientOut, String clientAddr) throws IOException {
        // 解析目标：可能是 "http://host:port/path" 或 "/path"（带 Host 头）
        String host;
        int port;
        String path;

        if (target.startsWith("http://")) {
            String rest = target.substring(7);
            int slash = rest.indexOf('/');
            String hostPart = slash >= 0 ? rest.substring(0, slash) : rest;
            path = slash >= 0 ? rest.substring(slash) : "/";
            String[] hp = parseHostPort(hostPart);
            if (hp == null) {
                writeHttpError(clientOut, 400, "Bad Request: invalid URL");
                return;
            }
            host = hp[0];
            port = hp[1] == null ? 80 : Integer.parseInt(hp[1]); // http URL 未写端口 → 80
        } else {
            // 相对路径：读 Host 头
            path = target;
            String hostHeader = findHeader(readHeaders(clientIn), "Host");
            if (hostHeader == null) {
                writeHttpError(clientOut, 400, "Bad Request: missing Host header");
                return;
            }
            String[] hp = parseHostPort(hostHeader);
            if (hp == null) {
                writeHttpError(clientOut, 400, "Bad Request: invalid Host header");
                return;
            }
            host = hp[0];
            port = hp[1] == null ? 80 : Integer.parseInt(hp[1]);
        }

        RuleEngine.MatchResult mr = ruleEngine.resolve(host, port);
        if (stats != null) stats.recordDecision(mr.action, mr.ruleName, host, port);
        if (mr.action == Rule.Action.BLOCK) {
            SimpleLogger.info("BLOCKED " + clientAddr + " -> " + host + ":" + port + " [" + mr.ruleName + "]");
            writeHttpError(clientOut, 403, "Forbidden by proxy rule");
            return;
        }

        String realHost = (mr.action == Rule.Action.ROUTE && mr.routeHost != null) ? mr.routeHost : host;
        int    realPort = (mr.action == Rule.Action.ROUTE && mr.routePort > 0)      ? mr.routePort : port;

        // 连接前安全检查：防止域名解析到内网地址（DNS rebinding）
        AddressGuard.Result guard = AddressGuard.check(realHost);
        if (!guard.allowed) {
            SimpleLogger.info("BLOCKED by AddressGuard " + clientAddr + " -> " + guard.reason);
            if (stats != null) stats.recordDecision(Rule.Action.BLOCK, "address-guard", host, port);
            writeHttpError(clientOut, 403, "Forbidden: unsafe address (" + guard.reason + ")");
            return;
        }

        SimpleLogger.debug("HTTP forward: " + method + " " + path + " -> " + realHost + ":" + realPort + " [client=" + clientAddr + "]");
        try (Socket remote = new Socket()) {
            remote.connect(new InetSocketAddress(realHost, realPort), CONNECT_TIMEOUT_MS);
            remote.setSoTimeout(SO_TIMEOUT_MS);

            OutputStream remoteOut = remote.getOutputStream();
            InputStream  remoteIn  = remote.getInputStream();

            String headers = readHeaders(clientIn);
            boolean chunked = isChunked(headers);
            String rewrittenLine = method + " " + path + " HTTP/1.1\r\n";
            String rewrittenHeaders = sanitizeAndForceClose(
                    replaceHost(headers, realHost, realPort), chunked);

            remoteOut.write(rewrittenLine.getBytes(StandardCharsets.UTF_8));
            remoteOut.write(rewrittenHeaders.getBytes(StandardCharsets.UTF_8));

            // DEBUG 模式下打印转发的完整请求（排查问题用）
            if (SimpleLogger.currentLevel() == SimpleLogger.Level.DEBUG) {
                SimpleLogger.debug("--- Forwarded request ---");
                for (String part : (rewrittenLine + rewrittenHeaders).split("\r\n")) {
                    SimpleLogger.debug("  > " + part);
                }
            }

            // 转发 body：chunked 原样透传，否则按 Content-Length 精确转发
            if (chunked) {
                pipeChunked(clientIn, remoteOut);
            } else {
                String cl = findHeader(headers, "Content-Length");
                if (cl != null) {
                    long len;
                    try { len = Long.parseLong(cl.trim()); }
                    catch (NumberFormatException nfe) { len = 0; }
                    pipeExactly(clientIn, remoteOut, len);
                }
            }
            remoteOut.flush();

            relayOnce(remoteIn, clientOut);

        } catch (IOException e) {
            SimpleLogger.warn("HTTP forward failed to " + realHost + ":" + realPort + " - " + e.getMessage());
            writeHttpError(clientOut, 502, "Bad Gateway: remote unreachable");
        }
    }

    // =====================================================================
    //  双向转发（隧道模式）
    // =====================================================================

    /**
     * 双向字节流转发：两个方向作为任务提交到 relayPool，任一对端 EOF 时 shutdown 对向输出，最终一起退出。
     * 不关闭底层 Socket（由外层 try-with-resources 负责），只做半关闭。
     */
    private void relay(InputStream clientIn, OutputStream clientOut,
                       InputStream remoteIn,  OutputStream remoteOut,
                       Socket remote) {
        // 用一个共享的关闭信号，任一方向出错/EOF 都能让另一方向感知
        final Object stopLock = new Object();
        final boolean[] stop = {false};
        final CountDownLatch done = new CountDownLatch(2);

        Runnable c2r = () -> {
            try {
                pipeUntilEOF(clientIn, remoteOut, stopLock, stop, true);
            } catch (IOException ignored) {
            } finally {
                synchronized (stopLock) { stop[0] = true; stopLock.notifyAll(); }
                try { remoteOut.close(); } catch (IOException ignored) {}
                done.countDown();
            }
        };

        Runnable r2c = () -> {
            try {
                pipeUntilEOF(remoteIn, clientOut, stopLock, stop, false);
            } catch (IOException ignored) {
            } finally {
                synchronized (stopLock) { stop[0] = true; stopLock.notifyAll(); }
                try { clientOut.close(); } catch (IOException ignored) {}
                done.countDown();
            }
        };

        try {
            relayPool.execute(c2r);
            relayPool.execute(r2c);
        } catch (RejectedExecutionException ree) {
            // 转发池已饱和：立即关掉隧道，避免半开连接长期占用 worker
            SimpleLogger.warn("Relay pool saturated; closing tunnel");
            synchronized (stopLock) { stop[0] = true; stopLock.notifyAll(); }
            try { remote.close(); } catch (IOException ignored) {}
            return;
        }

        try {
            synchronized (stopLock) {
                while (!stop[0]) stopLock.wait(1000);
            }
            // 给另一方向最多 2s 收尾
            done.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private void pipeUntilEOF(InputStream in, OutputStream out, Object stopLock,
                              boolean[] stop, boolean countAsIn) throws IOException {
        byte[] buf = new byte[BUF_SIZE];
        int n;
        while ((n = in.read(buf)) != -1) {
            synchronized (stopLock) {
                if (stop[0]) break;
            }
            out.write(buf, 0, n);
            out.flush();
            if (stats != null) {
                if (countAsIn) stats.recordBytes(n, 0);
                else stats.recordBytes(0, n);
            }
        }
    }

    /**
     * 单次转发：从 in 读到 EOF，全部写到 out。普通 HTTP 请求用一次就结束。
     */
    private void relayOnce(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[BUF_SIZE];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
            out.flush();
            if (stats != null) stats.recordBytes(0, n);
        }
    }

    private void pipeExactly(InputStream in, OutputStream out, long len) throws IOException {
        if (len <= 0) return; // Content-Length: 0 时不能进入下面的循环（read 返回 0 会死循环）
        byte[] buf = new byte[(int) Math.min(BUF_SIZE, len > Integer.MAX_VALUE ? BUF_SIZE : (int) len)];
        long remaining = len;
        while (remaining > 0) {
            int toRead = (int) Math.min(buf.length, remaining);
            int n = in.read(buf, 0, toRead);
            if (n == -1) break;
            out.write(buf, 0, n);
            remaining -= n;
        }
    }

    /**
     * 原样透传 chunked 请求体：保留 chunk 大小行（含扩展）、chunk 数据与结尾 trailer，
     * 直到读到 0 号 chunk（含其后的空行）。
     */
    private void pipeChunked(InputStream in, OutputStream out) throws IOException {
        byte[] crlf = "\r\n".getBytes(StandardCharsets.UTF_8);
        while (true) {
            String sizeLine = readLine(in);
            if (sizeLine == null) return; // 客户端提前断开

            long size;
            try {
                size = Long.parseLong(sizeLine.split(";", 2)[0].trim(), 16);
            } catch (NumberFormatException nfe) {
                throw new IOException("Malformed chunk size: " + sizeLine);
            }

            out.write((sizeLine + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();

            if (size == 0) {
                // 结尾：可选 trailer，直到空行
                String line;
                while ((line = readLine(in)) != null && !line.isEmpty()) {
                    out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
                }
                out.write(crlf);
                out.flush();
                return;
            }

            pipeExactly(in, out, size);
            readLine(in); // 消费 chunk 数据后的 CRLF
            out.write(crlf);
            out.flush();
        }
    }

    // =====================================================================
    //  HTTP 辅助方法
    // =====================================================================

    private void writeHttpError(OutputStream out, int code, String reason) throws IOException {
        String body = "<html><body><h1>" + code + " " + reason + "</h1><p>Proxy denied this request.</p></body></html>";
        String resp = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: text/html\r\n"
                + "Content-Length: " + body.length() + "\r\n"
                + "Connection: close\r\n\r\n"
                + body;
        out.write(resp.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /** 从输入流逐字节读取一行（\r\n 结尾）；超过 MAX_LINE_BYTES 视为攻击/异常，抛 IOException 断开。 */
    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
        int b;
        int prev = -1;
        while ((b = in.read()) != -1) {
            if (prev == '\r' && b == '\n') {
                byte[] arr = baos.toByteArray();
                return new String(arr, 0, arr.length - 1, StandardCharsets.UTF_8);
            }
            if (baos.size() >= MAX_LINE_BYTES) {
                throw new IOException("HTTP line exceeds " + MAX_LINE_BYTES + " bytes");
            }
            baos.write(b);
            prev = b;
        }
        if (baos.size() > 0) {
            byte[] arr = baos.toByteArray();
            return new String(arr, StandardCharsets.UTF_8);
        }
        return null;
    }

    /** 连续读取 HTTP 头，直到空行。返回的内容末尾包含 \r\n 分隔符。 */
    static String readHeaders(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder(512);
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            sb.append(line).append("\r\n");
        }
        sb.append("\r\n");
        return sb.toString();
    }

    static String findHeader(String headersBlock, String name) {
        String needle = name + ":";
        String[] lines = headersBlock.split("\r\n");
        for (String line : lines) {
            if (line.startsWith(needle)) {
                return line.substring(needle.length()).trim();
            }
        }
        return null;
    }

    /** 替换 Host 头为新的 host:port，或追加 Host 头。 */
    static String replaceHost(String headersBlock, String newHost, int newPort) {
        String replacement = "Host: " + newHost + (newPort != 80 && newPort != 443 ? ":" + newPort : "");
        StringBuilder sb = new StringBuilder(headersBlock.length() + 32);
        boolean replaced = false;
        String[] lines = headersBlock.split("\r\n", -1);
        for (String line : lines) {
            if (line.isEmpty()) {
                sb.append("\r\n");
                continue;
            }
            if (line.toLowerCase().startsWith("host:")) {
                if (!replaced) {
                    sb.append(replacement).append("\r\n");
                    replaced = true;
                }
            } else {
                sb.append(line).append("\r\n");
            }
        }
        if (!replaced) {
            return replacement + "\r\n" + headersBlock;
        }
        return sb.toString();
    }

    /**
     * 清洗代理专用头（不应该转发给远程服务器的头），并确保存在 Connection: close。
     *
     * 需要剥离的头：
     *  - Proxy-Connection（HTTP/1.0 代理专用）
     *  - Proxy-Authorization（代理认证）
     *  - TE / Trailer / Transfer-Encoding / Upgrade（hop-by-hop 头）
     *
     * 参考 HTTP RFC 7230 第 6.1 节：hop-by-hop 头不应被代理转发。
     */
    static String sanitizeAndForceClose(String headersBlock) {
        return sanitizeAndForceClose(headersBlock, false);
    }

    /**
     * @param keepChunked 请求体是 chunked 时需要保留 Transfer-Encoding，并丢弃冲突的 Content-Length
     */
    static String sanitizeAndForceClose(String headersBlock, boolean keepChunked) {
        String[] dropPrefixes = {
                "proxy-connection:", "proxy-authorization:",
                "te:", "trailer:", "transfer-encoding:", "upgrade:", "connection:"
        };
        String[] lines = headersBlock.split("\r\n", -1);

        // 丢弃末尾空行（header/body 分隔空行由本方法统一补，避免拼到空行之后变成 body）
        int end = lines.length;
        while (end > 0 && lines[end - 1].isEmpty()) end--;

        StringBuilder sb = new StringBuilder(headersBlock.length() + 32);
        for (int i = 0; i < end; i++) {
            String line = lines[i];
            if (line.isEmpty()) continue; // 头部中间不应出现空行

            String lower = line.toLowerCase();
            if (keepChunked && lower.startsWith("transfer-encoding:")) {
                sb.append("Transfer-Encoding: chunked\r\n");
                continue;
            }
            if (keepChunked && lower.startsWith("content-length:")) {
                continue; // chunked 与 Content-Length 冲突，按 RFC 只保留前者
            }
            boolean drop = false;
            for (String p : dropPrefixes) {
                if (lower.startsWith(p)) { drop = true; break; }
            }
            if (drop) continue;
            sb.append(line).append("\r\n");
        }

        // 统一补 Connection: close 与 header/body 之间的空行
        sb.append("Connection: close\r\n\r\n");
        return sb.toString();
    }

    /** 判断请求头里是否声明了 chunked 请求体。 */
    static boolean isChunked(String headersBlock) {
        String te = findHeader(headersBlock, "Transfer-Encoding");
        return te != null && te.toLowerCase().contains("chunked");
    }

    /**
     * 解析 "host"、"host:port" 或 "[ipv6]"、"[ipv6]:port"。
     * 返回 [host, portStr]；未写端口时 portStr 为 null，由调用方决定默认值。
     *
     * 注意：不加方括号的 IPv6 字面量（如 "::1"）无法区分主机与端口，整体视为主机。
     */
    static String[] parseHostPort(String target) {
        if (target == null || target.isEmpty()) return null;

        // [IPv6] 或 [IPv6]:port
        if (target.charAt(0) == '[') {
            int end = target.indexOf(']');
            if (end < 0) return null;
            String host = target.substring(1, end);
            if (end + 1 == target.length()) return new String[]{ host, null };
            if (target.charAt(end + 1) != ':') return null;
            String after = target.substring(end + 2);
            return isAllDigits(after) ? new String[]{ host, after } : null;
        }

        int firstColon = target.indexOf(':');
        int lastColon  = target.lastIndexOf(':');
        // 多个冒号且没有方括号 → 纯 IPv6，无端口
        if (firstColon >= 0 && firstColon != lastColon) {
            return new String[]{ target, null };
        }

        if (lastColon > 0 && lastColon < target.length() - 1) {
            String after = target.substring(lastColon + 1);
            if (isAllDigits(after)) {
                return new String[]{ target.substring(0, lastColon), after };
            }
        }
        // 未写端口
        return new String[]{ target, null };
    }

    private static boolean isAllDigits(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return false;
        }
        return true;
    }
}
