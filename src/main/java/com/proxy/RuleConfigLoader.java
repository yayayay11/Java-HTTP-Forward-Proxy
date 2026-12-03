package com.proxy;

import com.proxy.rules.AllowAllRule;
import com.proxy.rules.BlockRule;
import com.proxy.rules.RouteRule;
import com.proxy.util.SimpleLogger;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * 配置文件加载器。
 *
 * 文件格式：
 *   - 以 '#' 开头的行为注释，空行忽略
 *   - 全局配置用 key=value（port / bind / default / coreThreads / maxThreads / queueCap）
 *   - 规则一行一条，按解析顺序注册到 RuleEngine（先匹配先生效）：
 *       BLOCK  exact  <host>
 *       BLOCK  suffix <suffix>
 *       BLOCK  cidr   <a.b.c.d/prefix>
 *       ROUTE  regex  <regex> <newHost> <newPort>
 *       ALLOW
 *
 * 非法行只 warn 跳过，不抛异常中断加载（运维友好）。
 */
public class RuleConfigLoader {

    /** 加载器自身计数，给匿名规则起名字时用 */
    private static final AtomicCounter COUNTER = new AtomicCounter();

    /** 一个极小的递增计数器，不用 java.util.concurrent.atomic，避免额外依赖说明。 */
    private static class AtomicCounter {
        private int v;
        public synchronized int inc() { return ++v; }
    }

    /**
     * 把当前规则链写回配置文件（保留全局配置行与文件头注释，只重写规则区）。
     * 用于管理后台在线增删规则后的持久化。
     *
     * @param filePath 配置文件路径
     * @param cfg      全局配置
     * @param rules    当前规则链
     */
    public static void save(String filePath, ProxyConfig cfg, List<Rule> rules) throws IOException {
        Path p = Paths.get(filePath);
        List<String> out = new ArrayList<>();

        out.add("# =======================================================");
        out.add("#  HTTP Proxy 运行配置文件（由管理后台更新）");
        out.add("# =======================================================");
        out.add("");
        out.add("port=" + cfg.port());
        out.add("bind=" + cfg.bindAddr());
        out.add("default=" + (cfg.defaultAction() == Rule.Action.BLOCK ? "block" : "allow"));
        out.add("coreThreads=" + cfg.coreThreads());
        out.add("maxThreads=" + cfg.maxThreads());
        out.add("queueCap=" + cfg.queueCap());
        out.add("");
        out.add("# ---- 规则链（按先后顺序匹配，先到先赢）----");
        for (Rule r : rules) {
            out.addAll(r.toConfigLines());
        }

        Files.write(p, out, java.nio.charset.StandardCharsets.UTF_8);
        SimpleLogger.info("Config saved to " + filePath + " (" + rules.size() + " rules)");
    }

    /**
     * 从文件加载：返回 (ProxyConfig, List<Rule>) 对。
     * 文件不存在返回 null 让调用方 fallback。
     */
    public static LoadResult load(String filePath) throws IOException {
        if (filePath == null || filePath.isBlank()) return null;
        Path p = Paths.get(filePath);
        if (!Files.exists(p)) {
            SimpleLogger.warn("Config file not found: " + filePath);
            return null;
        }
        SimpleLogger.info("Loading config from " + filePath);
        return loadLines(Files.readAllLines(p));
    }

    /** 方便单元测试：直接传 String 列表。 */
    static LoadResult loadLines(List<String> lines) {
        ProxyConfig cfg = new ProxyConfig();
        List<Rule> rules = new ArrayList<>();

        for (int lineNo = 1; lineNo <= lines.size(); lineNo++) {
            String raw = lines.get(lineNo - 1).trim();
            if (raw.isEmpty() || raw.startsWith("#")) continue;

            if (raw.contains("=")) {
                // 全局配置 key=value
                int eq = raw.indexOf('=');
                String key = raw.substring(0, eq).trim().toLowerCase();
                String val = raw.substring(eq + 1).trim();
                applyGlobal(cfg, key, val, lineNo);
            } else {
                // 规则行
                applyRule(rules, raw, lineNo);
            }
        }

        SimpleLogger.info("Config loaded: " + cfg + ", rules=" + rules.size());
        return new LoadResult(cfg, rules);
    }

    private static void applyGlobal(ProxyConfig cfg, String key, String val, int lineNo) {
        try {
            switch (key) {
                case "port":         cfg.port(Integer.parseInt(val)); break;
                case "bind":         cfg.bindAddr(val); break;
                case "default":      cfg.defaultAction(parseAction(val)); break;
                case "corethreads":  cfg.coreThreads(Integer.parseInt(val)); break;
                case "maxthreads":   cfg.maxThreads(Integer.parseInt(val)); break;
                case "queuecap":     cfg.queueCap(Integer.parseInt(val)); break;
                default:             SimpleLogger.warn("[line " + lineNo + "] unknown key: " + key);
            }
        } catch (NumberFormatException nfe) {
            SimpleLogger.warn("[line " + lineNo + "] bad number '" + val + "' for " + key);
        }
    }

    private static Rule.Action parseAction(String s) {
        switch (s.toLowerCase()) {
            case "allow": case "pass": case "permit": return Rule.Action.ALLOW;
            case "block": case "deny": case "forbid": return Rule.Action.BLOCK;
            default: return Rule.Action.ALLOW;
        }
    }

    private static void applyRule(List<Rule> rules, String line, int lineNo) {
        String[] parts = line.split("\\s+", 2);
        String cmd = parts[0].toUpperCase();
        String rest = parts.length > 1 ? parts[1].trim() : "";

        switch (cmd) {
            case "BLOCK": {
                String[] sub = rest.split("\\s+", 2);
                if (sub.length != 2) { warnSyntax(lineNo, line); break; }
                String mode = sub[0].toLowerCase();
                String target = sub[1];
                // 合并到已有 BlockRule（同名 suffix/exact 一起处理更高效），
                // 但配置文件想每行一条语义清晰 → 每行新建一个，逻辑等价
                BlockRule r = new BlockRule("block-" + mode + "-#" + COUNTER.inc());
                if (mode.equals("exact")) {
                    r.addExact(target);
                } else if (mode.equals("suffix")) {
                    r.addSuffix(target);
                } else if (mode.equals("cidr")) {
                    try {
                        r.addCidr(target);
                    } catch (IllegalArgumentException iae) {
                        warnSyntax(lineNo, line + "  " + iae.getMessage());
                        break;
                    }
                } else {
                    warnSyntax(lineNo, line);
                    break;
                }
                rules.add(r);
                break;
            }
            case "ROUTE": {
                String[] sub = rest.split("\\s+");
                if (sub.length != 4 || !sub[0].equalsIgnoreCase("regex")) {
                    warnSyntax(lineNo, line + "  expected: ROUTE regex <pattern> <host> <port>");
                    break;
                }
                try {
                    int port = Integer.parseInt(sub[3]);
                    rules.add(new RouteRule("route-#" + COUNTER.inc(), sub[1], sub[2], port));
                } catch (NumberFormatException nfe) {
                    warnSyntax(lineNo, line + "  port must be integer");
                }
                break;
            }
            case "ALLOW": {
                rules.add(new AllowAllRule("allow-#" + COUNTER.inc()));
                break;
            }
            default:
                warnSyntax(lineNo, line + "  unknown command: " + cmd);
        }
    }

    private static void warnSyntax(int lineNo, String msg) {
        SimpleLogger.warn("[line " + lineNo + "] syntax error: " + msg);
    }

    /** 返回值容器。 */
    public static class LoadResult {
        public final ProxyConfig config;
        public final List<Rule> rules;
        public LoadResult(ProxyConfig config, List<Rule> rules) {
            this.config = config;
            this.rules = rules;
        }
    }
}
