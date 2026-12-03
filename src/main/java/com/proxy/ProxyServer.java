package com.proxy;

import com.proxy.admin.AdminServer;
import com.proxy.rules.AllowAllRule;
import com.proxy.rules.BlockRule;
import com.proxy.rules.RouteRule;
import com.proxy.util.SimpleLogger;
import com.proxy.util.ThreadPoolFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * HTTP/HTTPS 代理主类。
 *
 * 典型用法：
 * <pre>
 *   ProxyServer server = new ProxyServer(8888);
 *   server.addRule(new BlockRule("block-ads").addSuffix("doubleclick.net"));
 *   server.addRule(new RouteRule("legacy-route", "old-api\\.com", "new-api.internal", 8443));
 *   server.start();
 *   // ...
 *   server.stop();
 * </pre>
 */
public class ProxyServer {

    private final int port;
    private final String bindAddr;
    private ServerSocket serverSocket;
    private ThreadPoolExecutor workerPool;
    private ThreadPoolExecutor relayPool; // 隧道模式双向转发用
    private final RuleEngine ruleEngine;
    private final StatsCollector stats = new StatsCollector();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread acceptThread;

    // ====== 管理后台 ======
    private AdminServer adminServer;
    private boolean adminEnabled = false;
    private String adminBind = "127.0.0.1"; // 默认只监听本机，安全起见
    private int adminPort = 8089;
    private String adminConfigPath;          // 规则持久化目标文件
    private ProxyConfig adminConfig;         // 持久化时保留的全局配置
    private String adminToken;               // 管理口令，null 表示不启用认证

    // ====== 可配置参数 ======
    private int coreThreads = 4;
    private int maxThreads  = 256;
    private int queueCap    = 1024;

    public ProxyServer(int port) { this("127.0.0.1", port); }

    public ProxyServer(String bindAddr, int port) {
        this.port = port;
        this.bindAddr = bindAddr;
        this.ruleEngine = new RuleEngine();
        // 默认最后一条规则放行所有（可在 addRule 前自行调整）
        this.ruleEngine.setDefaultAction(Rule.Action.ALLOW);
    }

    /** 直接操作引擎，链式调用 addRule/removeRule 等 */
    public RuleEngine ruleEngine() { return ruleEngine; }

    public void setPoolParams(int coreThreads, int maxThreads, int queueCap) {
        this.coreThreads = coreThreads;
        this.maxThreads = maxThreads;
        this.queueCap = queueCap;
    }

    /** 启用管理后台（在 start() 之前调用） */
    public void enableAdmin(String bindAddr, int port) {
        enableAdmin(bindAddr, port, null, null, null);
    }

    /** 启用管理后台，带配置持久化与口令认证 */
    public void enableAdmin(String bindAddr, int port, String configPath,
                            ProxyConfig config, String adminToken) {
        this.adminEnabled = true;
        this.adminBind = bindAddr;
        this.adminPort = port;
        this.adminConfigPath = configPath;
        this.adminConfig = config;
        this.adminToken = adminToken;
    }

    /** 运行时统计（只读），供测试/嵌入场景访问 */
    public StatsCollector stats() { return stats; }

    public void addRule(Rule rule) { ruleEngine.addRule(rule); }

    /** 管理后台在线加规则用：插在兜底 ALLOW 之前，保证新规则能被匹配到 */
    public void addRuleBeforeFallback(Rule rule) { ruleEngine.addRuleBeforeFallback(rule); }
    public void removeRule(String name) { ruleEngine.removeRule(name); }

    // ====== 生命周期 ======

    /**
     * 启动代理，立即返回；后台 accept 线程（非守护线程）持续服务，直到 stop() 被调用。
     * 需要阻塞等待服务结束时，可自行 join accept 线程或在 main 中保持存活。
     */
    public void start() throws IOException {
        if (running.getAndSet(true)) {
            SimpleLogger.warn("ProxyServer already running on port " + port);
            return;
        }

        workerPool = ThreadPoolFactory.newProxyPool(coreThreads, maxThreads, queueCap);
        relayPool  = ThreadPoolFactory.newRelayPool();

        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(bindAddr, port));

        int boundPort = serverSocket.getLocalPort();
        SimpleLogger.info("==============================================");
        SimpleLogger.info("  ProxyServer listening on " + bindAddr + ":" + boundPort);
        SimpleLogger.info("  Worker pool: core=" + coreThreads + " max=" + maxThreads + " queue=" + queueCap);
        SimpleLogger.info("  Rules count: " + ruleEngine.snapshot().size());
        SimpleLogger.info("==============================================");

        acceptThread = new Thread(this::acceptLoop, "proxy-acceptor");
        acceptThread.setDaemon(false);
        acceptThread.start();

        if (adminEnabled) {
            try {
                adminServer = new AdminServer(this, stats, adminBind, adminPort,
                        adminConfigPath, adminConfig, adminToken);
                adminServer.start();
            } catch (IOException e) {
                SimpleLogger.warn("Failed to start admin console: " + e.getMessage());
            }
        }
    }

    public boolean isRunning() { return running.get(); }

    /** 返回实际绑定后的端口；未启动时返回构造参数。 */
    public int getPort() {
        if (serverSocket != null && !serverSocket.isClosed()) return serverSocket.getLocalPort();
        return port;
    }

    /**
     * 优雅关闭：关闭 ServerSocket → 等待正在处理的连接结束 → 关闭线程池。
     */
    public void stop() {
        if (!running.getAndSet(false)) return;
        SimpleLogger.info("Stopping ProxyServer on port " + port);

        try {
            if (serverSocket != null && !serverSocket.isClosed()) {
                serverSocket.close(); // 这会让 accept() 抛 SocketException
            }
        } catch (IOException ignored) {}

        // 等待 accept 线程退出（最多 5s）
        if (acceptThread != null) {
            try { acceptThread.join(5000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }

        if (adminServer != null) adminServer.stop();

        ThreadPoolFactory.shutdownGracefully(workerPool, 15, TimeUnit.SECONDS);
        ThreadPoolFactory.shutdownGracefully(relayPool, 5, TimeUnit.SECONDS);

        SimpleLogger.info("ProxyServer stopped");
    }

    private void acceptLoop() {
        CountDownLatch latch = new CountDownLatch(1);
        try {
            while (running.get()) {
                Socket client;
                try {
                    client = serverSocket.accept();
                } catch (IOException ioe) {
                    if (!running.get()) break; // 正常关闭
                    SimpleLogger.error("accept() failed", ioe);
                    continue;
                }
                // 立即交给线程池处理
                workerPool.execute(new ConnectionHandler(client, ruleEngine, relayPool, stats));
            }
        } finally {
            latch.countDown();
        }
    }

    // ====== 命令行入口 ======

    /**
     * 命令行启动：
     *   java -cp build com.proxy.ProxyServer                         → 默认端口 8888 + 默认规则
     *   java -cp build com.proxy.ProxyServer 9090                    → 指定端口
     *   java -cp build com.proxy.ProxyServer --config rules.conf     → 从配置文件加载（文件里可覆盖端口）
     *   java -cp build com.proxy.ProxyServer --admin                 → 同时启用管理后台（127.0.0.1:8089）
     *   java -cp build com.proxy.ProxyServer --admin --admin-port 9000 --admin-bind 0.0.0.0
     */
    public static void main(String[] args) throws Exception {
        int port = 8888;
        String configPath = null;
        boolean adminEnabled = false;
        String adminBind = "127.0.0.1";
        int adminPort = 8089;
        String adminToken = System.getenv("PROXY_ADMIN_TOKEN"); // 优先从环境变量读，避免命令行泄露

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--config":
                    if (i + 1 < args.length) configPath = args[++i];
                    break;
                case "--admin":
                    adminEnabled = true;
                    break;
                case "--admin-port":
                    if (i + 1 < args.length) {
                        try { adminPort = Integer.parseInt(args[++i]); }
                        catch (NumberFormatException ignored) {}
                    }
                    break;
                case "--admin-bind":
                    if (i + 1 < args.length) adminBind = args[++i];
                    break;
                case "--admin-token":
                    if (i + 1 < args.length) adminToken = args[++i];
                    break;
                case "--log-level":
                    if (i + 1 < args.length) {
                        try { SimpleLogger.setLevel(SimpleLogger.Level.valueOf(args[++i].toUpperCase())); }
                        catch (IllegalArgumentException ignored) {}
                    }
                    break;
                default:
                    try { port = Integer.parseInt(args[i]); } catch (NumberFormatException ignored) {}
            }
        }

        // 尝试加载配置文件
        RuleConfigLoader.LoadResult result = null;
        if (configPath != null) {
            result = RuleConfigLoader.load(configPath);
            if (result == null) {
                // 用户显式指定了配置文件却加载不到：不能静默退回内置默认规则，
                // 否则自定义的拦截规则没生效而用户并不知情。
                SimpleLogger.error("Config file not found or unreadable: " + configPath
                        + " -- refusing to start with built-in defaults");
                System.exit(2);
            }
        }

        ProxyConfig cfg = (result != null) ? result.config : new ProxyConfig();
        if (configPath == null) {
            // 未传配置文件 → 保持向后兼容：用命令行端口，硬编码默认规则
            cfg.port(port);
        } else if (port != 8888) {
            // 配置文件也传了 + 命令行也写了端口 → 命令行优先
            cfg.port(port);
        }

        ProxyServer server = new ProxyServer(cfg.bindAddr(), cfg.port());
        server.setPoolParams(cfg.coreThreads(), cfg.maxThreads(), cfg.queueCap());
        server.ruleEngine().setDefaultAction(cfg.defaultAction());
        if (adminEnabled) {
            server.enableAdmin(adminBind, adminPort,
                    configPath, result != null ? cfg : null, adminToken);
        }

        if (result != null) {
            // 配置文件规则优先
            for (Rule r : result.rules) server.addRule(r);
        } else {
            // 兼容原有默认规则
            server.addRule(new com.proxy.rules.BlockRule("block-localhost-meta")
                    .addSuffix("metadata.google.internal")
                    .addSuffix("169.254.169.254"));
            server.addRule(new com.proxy.rules.AllowAllRule("allow-all"));
        }

        Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "proxy-shutdown-hook"));

        try {
            server.start();
        } catch (IOException ioe) {
            SimpleLogger.error("Failed to start", ioe);
            System.exit(1);
        }
    }
}
