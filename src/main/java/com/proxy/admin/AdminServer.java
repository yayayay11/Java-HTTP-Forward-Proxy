package com.proxy.admin;

import com.proxy.ProxyConfig;
import com.proxy.ProxyServer;
import com.proxy.Rule;
import com.proxy.RuleConfigLoader;
import com.proxy.StatsCollector;
import com.proxy.rules.AllowAllRule;
import com.proxy.rules.BlockRule;
import com.proxy.rules.RouteRule;
import com.proxy.util.JsonUtil;
import com.proxy.util.SimpleLogger;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 管理服务器：基于 JDK 内置 HttpServer，零第三方依赖。
 *
 * 提供：
 *   GET    /api/status          运行统计 JSON
 *   GET    /api/rules           当前规则链 JSON
 *   POST   /api/rules           添加规则（JSON 请求体）
 *   DELETE /api/rules?name=xxx  按名称删除规则
 *   GET    /                    管理面板单页
 *
 * 安全：支持可选 token 认证（X-Admin-Token 头）；未设置 token 时仅靠绑定地址保护。
 */
public class AdminServer {

    private final ProxyServer proxy;
    private final StatsCollector stats;
    private final HttpServer server;
    private final ExecutorService executor;
    private final AtomicLong ruleSeq = new AtomicLong();

    /** 持久化所需的配置文件路径与配置对象；为 null 表示不持久化 */
    private final String configPath;
    private final ProxyConfig config;
    /** 管理口令；为 null/空表示不启用认证 */
    private final String token;

    public AdminServer(ProxyServer proxy, StatsCollector stats, String bindAddr, int port) throws IOException {
        this(proxy, stats, bindAddr, port, null, null, null);
    }

    public AdminServer(ProxyServer proxy, StatsCollector stats, String bindAddr, int port,
                       String configPath, ProxyConfig config, String token) throws IOException {
        this.proxy = proxy;
        this.stats = stats;
        this.configPath = configPath;
        this.config = config;
        this.token = token;
        this.server = HttpServer.create(new InetSocketAddress(bindAddr, port), 0);
        this.executor = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "admin-http-" + ruleSeq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        this.server.setExecutor(executor);

        server.createContext("/api/status", this::handleStatus);
        server.createContext("/api/rules", this::handleRules);
        server.createContext("/", this::handleStatic);
    }

    public void start() {
        server.start();
        SimpleLogger.info("Admin console listening on http://" + server.getAddress().getHostString()
                + ":" + server.getAddress().getPort());
    }

    public void stop() {
        server.stop(0);
        executor.shutdown();
        SimpleLogger.info("Admin console stopped");
    }

    public int getPort() { return server.getAddress().getPort(); }

    // ====== 安全与持久化 ======

    /** 校验管理口令；未配置 token 时直接放行。返回 true 表示认证通过。 */
    private boolean authorized(HttpExchange ex) throws IOException {
        if (token == null || token.isEmpty()) return true;
        String supplied = ex.getRequestHeaders().getFirst("X-Admin-Token");
        if (token.equals(supplied)) return true;
        sendJson(ex, 401, JsonUtil.obj("error", JsonUtil.q("Unauthorized: invalid admin token")));
        return false;
    }

    /** 规则变更后写回配置文件（best-effort：保存失败只告警，不影响运行时内存状态） */
    private void persistRules() {
        if (configPath == null || config == null) return;
        try {
            RuleConfigLoader.save(configPath, config, proxy.ruleEngine().snapshot());
        } catch (IOException e) {
            SimpleLogger.warn("Failed to persist rules: " + e.getMessage());
        }
    }

    // ====== 路由处理 ======

    private void handleStatus(HttpExchange ex) throws IOException {
        if (!authorized(ex)) return;
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, JsonUtil.obj("error", JsonUtil.q("Method not allowed")));
            return;
        }
        // status 数据由 StatsCollector 提供，末尾补当前规则总数与兜底动作
        String body = stats.toJson();
        body = body.substring(0, body.length() - 1)
                + ",\"rulesTotal\":" + proxy.ruleEngine().snapshot().size()
                + ",\"defaultAction\":\"" + proxy.ruleEngine().defaultAction().name() + "\"}";
        sendJson(ex, 200, body);
    }

    private void handleRules(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod().toUpperCase();
        try {
            if ("OPTIONS".equals(method)) {
                sendJson(ex, 200, "{}");
                return;
            }
            if (!authorized(ex)) return;
            if ("GET".equals(method)) {
                sendJson(ex, 200, rulesArrayJson());
            } else if ("POST".equals(method)) {
                String req = readAll(ex.getRequestBody());
                Map<String, Object> json = JsonUtil.parseObject(req);
                Rule rule = createRuleFromJson(json);
                // 插在兜底 ALLOW 之前，而不是追加到链尾 —— 否则新规则永远匹配不到
                proxy.addRuleBeforeFallback(rule);
                persistRules();
                SimpleLogger.info("Admin: rule added -> " + rule.name());
                sendJson(ex, 200, JsonUtil.obj(
                        "ok", true,
                        "name", JsonUtil.q(rule.name()),
                        "total", proxy.ruleEngine().snapshot().size()
                ));
            } else if ("DELETE".equals(method)) {
                String name = queryParam(ex.getRequestURI().getRawQuery(), "name");
                if (name == null || name.isEmpty()) {
                    sendJson(ex, 400, JsonUtil.obj("error", JsonUtil.q("Missing 'name' parameter")));
                    return;
                }
                int before = proxy.ruleEngine().snapshot().size();
                proxy.removeRule(name);
                persistRules();
                int after = proxy.ruleEngine().snapshot().size();
                sendJson(ex, 200, JsonUtil.obj(
                        "ok", true,
                        "removed", before - after,
                        "total", after
                ));
            } else {
                sendJson(ex, 405, JsonUtil.obj("error", JsonUtil.q("Method not allowed")));
            }
        } catch (IllegalArgumentException iae) {
            sendJson(ex, 400, JsonUtil.obj("error", JsonUtil.q(iae.getMessage())));
        } catch (Exception e) {
            SimpleLogger.error("Admin API error", e);
            sendJson(ex, 500, JsonUtil.obj("error", JsonUtil.q(e.getMessage())));
        }
    }

    private void handleStatic(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        if (!"/".equals(path) && !"/index.html".equals(path)) {
            sendJson(ex, 404, JsonUtil.obj("error", JsonUtil.q("Not found")));
            return;
        }
        byte[] html = loadIndexHtml();
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        ex.sendResponseHeaders(200, html.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(html);
        }
    }

    // ====== 业务逻辑 ======

    private String rulesArrayJson() {
        List<String> items = new ArrayList<>();
        int index = 1;
        for (Rule r : proxy.ruleEngine().snapshot()) {
            items.add(JsonUtil.obj(
                    "index", index++,
                    "name", JsonUtil.q(r.name()),
                    "type", JsonUtil.q(r.type()),
                    "description", JsonUtil.q(r.description())
            ));
        }
        return JsonUtil.arrOf(items);
    }

    private Rule createRuleFromJson(Map<String, Object> json) {
        String type = str(json.get("type")).toUpperCase();
        String seq = String.valueOf(ruleSeq.incrementAndGet());

        switch (type) {
            case "BLOCK": {
                String mode = str(json.get("mode")).toLowerCase();
                String target = str(json.get("target"));
                if (target.isEmpty()) throw new IllegalArgumentException("BLOCK requires 'target'");
                BlockRule r = new BlockRule("web-block-" + seq);
                switch (mode) {
                    case "exact":  r.addExact(target); break;
                    case "suffix": r.addSuffix(target); break;
                    case "cidr":   r.addCidr(target); break;
                    default: throw new IllegalArgumentException("BLOCK mode must be exact/suffix/cidr");
                }
                return r;
            }
            case "ROUTE": {
                String pattern = str(json.get("pattern"));
                String host = str(json.get("host"));
                if (pattern.isEmpty() || host.isEmpty()) {
                    throw new IllegalArgumentException("ROUTE requires 'pattern' and 'host'");
                }
                int port = (int) num(json.get("port"), 80);
                return new RouteRule("web-route-" + seq, pattern, host, port);
            }
            case "ALLOW":
                return new AllowAllRule("web-allow-" + seq);
            default:
                throw new IllegalArgumentException("type must be BLOCK / ROUTE / ALLOW");
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static long num(Object o, long def) {
        if (o instanceof Number) return ((Number) o).longValue();
        if (o instanceof String) {
            try { return Long.parseLong((String) o); } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static String queryParam(String rawQuery, String key) {
        if (rawQuery == null) return null;
        for (String pair : rawQuery.split("&")) {
            int i = pair.indexOf('=');
            if (i < 0) continue;
            if (pair.substring(0, i).equals(key)) {
                String v = pair.substring(i + 1);
                return java.net.URLDecoder.decode(v, StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    // ====== HTTP 工具 ======

    private void sendJson(HttpExchange ex, int code, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        // 不发 CORS 头：面板与 API 同源，不需要跨域；
        // 若允许任意来源跨域调用，用户浏览器打开的恶意网页就能向 127.0.0.1 的管理接口发 POST/DELETE。
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) baos.write(buf, 0, n);
        return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }

    /** 从 classpath 加载前端页面（打包在 jar / classes 目录中） */
    private static byte[] loadIndexHtml() throws IOException {
        try (InputStream in = AdminServer.class.getResourceAsStream("/web/index.html")) {
            if (in == null) {
                return "<html><body><h2>index.html not found</h2></body></html>"
                        .getBytes(StandardCharsets.UTF_8);
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }
}
