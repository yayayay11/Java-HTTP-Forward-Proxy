package com.proxy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 测试 4：RuleConfigLoader 配置加载正确性。
 * - 全局配置 key=value 解析
 * - 三种规则语法（BLOCK exact/suffix、ROUTE regex、ALLOW）
 * - 非法行 warn 跳过不崩溃
 * - 注释和空行忽略
 * - 配置文件不存在返回 null
 */
public class RuleConfigLoaderTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("========== Test 4: RuleConfigLoader ==========");

        testLoadFullConfig();
        testParseBlockExact();
        testParseBlockSuffix();
        testParseRoute();
        testParseAllow();
        testBadLinesDontCrash();
        testFileNotFoundReturnsNull();
        testCommentsAndEmptyLines();

        System.out.println("------------------------------------------");
        System.out.println("  PASS: " + passed + "  FAIL: " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    static void testLoadFullConfig() throws Exception {
        Path tmp = Files.createTempFile("proxy-test-", ".conf");
        try {
            String content = "" +
                    "port=9999\n" +
                    "bind=127.0.0.1\n" +
                    "default=block\n" +
                    "coreThreads=8\n" +
                    "maxThreads=64\n" +
                    "queueCap=256\n" +
                    "# 一些规则\n" +
                    "BLOCK exact bad.com\n" +
                    "BLOCK suffix evil.net\n" +
                    "ALLOW\n";
            Files.writeString(tmp, content);
            RuleConfigLoader.LoadResult r = RuleConfigLoader.load(tmp.toString());
            check("not null", true, r != null);
            check("port=9999", 9999, r.config.port());
            check("bind=127.0.0.1", "127.0.0.1", r.config.bindAddr());
            check("default=BLOCK", Rule.Action.BLOCK, r.config.defaultAction());
            check("coreThreads=8", 8, r.config.coreThreads());
            check("maxThreads=64", 64, r.config.maxThreads());
            check("queueCap=256", 256, r.config.queueCap());
            check("rules size=3", 3, r.rules.size());

            // 验证规则真的生效
            check("block exact hits", Rule.Action.BLOCK, r.rules.get(0).match("bad.com", 80));
            check("block suffix hits subdomain", Rule.Action.BLOCK, r.rules.get(1).match("sub.evil.net", 80));
            check("allow rule passes", Rule.Action.ALLOW, r.rules.get(2).match("anything.com", 80));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static void testParseBlockExact() {
        RuleConfigLoader.LoadResult r = RuleConfigLoader.loadLines(List.of(
                "BLOCK exact bad-site.com"
        ));
        check("exact hits", Rule.Action.BLOCK, r.rules.get(0).match("bad-site.com", 80));
        check("exact misses", null, r.rules.get(0).match("www.bad-site.com", 80));
    }

    static void testParseBlockSuffix() {
        RuleConfigLoader.LoadResult r = RuleConfigLoader.loadLines(List.of(
                "BLOCK suffix ads.com"
        ));
        check("suffix hits", Rule.Action.BLOCK, r.rules.get(0).match("ads.com", 80));
        check("suffix subdomain hits", Rule.Action.BLOCK, r.rules.get(0).match("api.ads.com", 443));
        check("suffix prefix NOT hit", null, r.rules.get(0).match("myads.com", 80));
    }

    static void testParseRoute() {
        RuleConfigLoader.LoadResult r = RuleConfigLoader.loadLines(List.of(
                "ROUTE regex old-api\\.com new-backend.k8s 8443"
        ));
        Rule route = r.rules.get(0);
        check("route action is ROUTE", Rule.Action.ROUTE, route.match("old-api.com", 80));
        check("route host", "new-backend.k8s", route.routeHost());
        check("route port", 8443, route.routePort());
        check("route miss on subdomain", null, route.match("api.old-api.com", 80));
    }

    static void testParseAllow() {
        RuleConfigLoader.LoadResult r = RuleConfigLoader.loadLines(List.of(
                "ALLOW"
        ));
        check("allow returns ALLOW", Rule.Action.ALLOW, r.rules.get(0).match("whatever.com", 80));
    }

    static void testBadLinesDontCrash() {
        // 混合好的和坏的行 —— 应该 warn 但不抛异常，好行仍然生效
        RuleConfigLoader.LoadResult r = RuleConfigLoader.loadLines(List.of(
                "port=not-a-number",           // 数字不好 → warn，保持默认 8888
                "BLOCK exact good.com",        // 好行
                "BLOCK broken line",           // 语法缺参数 → warn
                "ROUTE regex also-broken",     // 缺 3 个参数 → warn
                "ALLOW"                        // 好行
        ));
        check("config default port kept", 8888, r.config.port());
        check("rules still 2 good", 2, r.rules.size());
    }

    static void testFileNotFoundReturnsNull() throws Exception {
        RuleConfigLoader.LoadResult r = RuleConfigLoader.load("C:/definitely/not/exist/rules.conf");
        check("missing file returns null", true, r == null);
    }

    static void testCommentsAndEmptyLines() {
        RuleConfigLoader.LoadResult r = RuleConfigLoader.loadLines(List.of(
                "# 这是注释",
                "",
                "   ",
                "# 又一行注释",
                "BLOCK exact a.com",
                "",
                "ALLOW"
        ));
        check("comments/blanks ignored → rules=2", 2, r.rules.size());
    }

    // ---- helper ----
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
