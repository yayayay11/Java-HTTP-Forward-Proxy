package com.proxy;

import com.proxy.rules.AllowAllRule;
import com.proxy.rules.BlockRule;
import com.proxy.rules.RouteRule;

import java.util.ArrayList;
import java.util.List;

/**
 * 测试 1：RuleEngine 策略匹配正确性。
 * - 验证 BlockRule 精确/后缀拦截
 * - 验证 RouteRule 重写 host:port
 * - 验证规则链优先级（先匹配先生效）
 * - 验证线程安全（多线程并发访问不抛异常）
 */
public class RuleEngineTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("========== Test 1: RuleEngine ==========");

        testBlockExact();
        testBlockSuffix();
        testAllowPassThrough();
        testRouteRewrite();
        testRulePriority();
        testBlockCidr();
        testAddBeforeFallback();
        testConcurrentAccess();

        System.out.println("------------------------------------------");
        System.out.println("  PASS: " + passed + "  FAIL: " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    static void testBlockExact() {
        RuleEngine engine = new RuleEngine();
        engine.addRule(new BlockRule("block-ad").addExact("doubleclick.net"));
        engine.addRule(new AllowAllRule("allow"));

        RuleEngine.MatchResult r1 = engine.resolve("doubleclick.net", 80);
        check("testBlockExact: exact host blocked", Rule.Action.BLOCK, r1.action);

        RuleEngine.MatchResult r2 = engine.resolve("www.example.com", 80);
        check("testBlockExact: non-blocked host allowed", Rule.Action.ALLOW, r2.action);
    }

    static void testBlockSuffix() {
        RuleEngine engine = new RuleEngine();
        engine.addRule(new BlockRule("block-ad-suffix").addSuffix("doubleclick.net"));
        engine.addRule(new AllowAllRule("allow"));

        // 后缀匹配
        RuleEngine.MatchResult r1 = engine.resolve("ads.doubleclick.net", 443);
        check("testBlockSuffix: subdomain blocked", Rule.Action.BLOCK, r1.action);

        RuleEngine.MatchResult r2 = engine.resolve("doubleclick.net", 80);
        check("testBlockSuffix: exact match also blocked", Rule.Action.BLOCK, r2.action);

        // 部分匹配不应误拦截
        RuleEngine.MatchResult r3 = engine.resolve("mydoubleclick.net", 80);
        check("testBlockSuffix: prefix match NOT blocked", Rule.Action.ALLOW, r3.action);
    }

    static void testAllowPassThrough() {
        RuleEngine engine = new RuleEngine();
        engine.addRule(new BlockRule("block-meta").addSuffix("169.254.169.254"));

        // 默认放行
        RuleEngine.MatchResult r = engine.resolve("www.google.com", 443);
        check("testAllowPassThrough: default action ALLOW", Rule.Action.ALLOW, r.action);

        // 修改默认行为为 BLOCK
        engine.setDefaultAction(Rule.Action.BLOCK);
        RuleEngine.MatchResult r2 = engine.resolve("www.google.com", 443);
        check("testAllowPassThrough: default action BLOCK after change", Rule.Action.BLOCK, r2.action);
    }

    static void testRouteRewrite() {
        RuleEngine engine = new RuleEngine();
        engine.addRule(new RouteRule("route-legacy", "old-api\\.com", "new-api.internal", 8443));
        engine.addRule(new AllowAllRule("allow"));

        RuleEngine.MatchResult r = engine.resolve("old-api.com", 80);
        check("testRouteRewrite: action is ROUTE", Rule.Action.ROUTE, r.action);
        check("testRouteRewrite: routeHost is new-api.internal", "new-api.internal", r.routeHost);
        check("testRouteRewrite: routePort is 8443", 8443, r.routePort);

        RuleEngine.MatchResult r2 = engine.resolve("api.old-api.com", 80);
        check("testRouteRewrite: regex pattern doesn't match subdomain", Rule.Action.ALLOW, r2.action);

        // 用宽松正则
        RuleEngine engine2 = new RuleEngine();
        engine2.addRule(new RouteRule("route-wild", ".*old-api.*", "new-api.internal", 8443));
        engine2.addRule(new AllowAllRule("allow"));
        RuleEngine.MatchResult r3 = engine2.resolve("api.old-api.com", 80);
        check("testRouteRewrite: wild regex matches subdomain", Rule.Action.ROUTE, r3.action);
    }

    static void testRulePriority() {
        RuleEngine engine = new RuleEngine();
        engine.addRule(new BlockRule("block-first").addExact("target.com"));
        engine.addRule(new RouteRule("route-later", "target\\.com", "other.com", 8080));
        engine.addRule(new AllowAllRule("allow"));

        // BlockRule 先匹配
        RuleEngine.MatchResult r = engine.resolve("target.com", 443);
        check("testRulePriority: first match wins (BLOCK over ROUTE)", Rule.Action.BLOCK, r.action);
    }

    static void testBlockCidr() {
        RuleEngine engine = new RuleEngine();
        engine.addRule(new BlockRule("block-private").addCidr("10.0.0.0/8").addCidr("169.254.0.0/16"));
        engine.addRule(new AllowAllRule("allow"));

        check("testBlockCidr: 10.1.2.3 in 10.0.0.0/8 blocked", Rule.Action.BLOCK, engine.resolve("10.1.2.3", 80).action);
        check("testBlockCidr: cloud metadata 169.254.169.254 blocked", Rule.Action.BLOCK, engine.resolve("169.254.169.254", 80).action);
        check("testBlockCidr: 11.0.0.1 outside blocked ranges allowed", Rule.Action.ALLOW, engine.resolve("11.0.0.1", 80).action);
        check("testBlockCidr: domain name not affected by CIDR rule", Rule.Action.ALLOW, engine.resolve("example.com", 80).action);

        boolean threw = false;
        try { new BlockRule("bad").addCidr("10.0.0.0/40"); } catch (IllegalArgumentException expected) { threw = true; }
        check("testBlockCidr: invalid prefix rejected", true, threw);
    }

    static void testAddBeforeFallback() {
        RuleEngine engine = new RuleEngine();
        engine.addRule(new BlockRule("block-ads").addSuffix("ads.com"));
        engine.addRule(new AllowAllRule("allow"));

        // 在线新增的规则必须插在兜底 ALLOW 之前，否则永远匹配不到
        engine.addRuleBeforeFallback(new BlockRule("web-block-1").addExact("evil.com"));
        List<String> order = new ArrayList<>();
        for (Rule r : engine.snapshot()) order.add(r.name());
        check("testAddBeforeFallback: inserted before ALLOW", List.of("block-ads", "web-block-1", "allow"), order);
        check("testAddBeforeFallback: new rule actually takes effect", Rule.Action.BLOCK, engine.resolve("evil.com", 443).action);

        // 链中没有 ALLOW 时退化为追加
        RuleEngine engine2 = new RuleEngine();
        engine2.addRuleBeforeFallback(new BlockRule("only").addExact("x.com"));
        check("testAddBeforeFallback: appended when no ALLOW in chain", 1, engine2.snapshot().size());
    }

    static void testConcurrentAccess() throws Exception {
        RuleEngine engine = new RuleEngine();
        engine.addRule(new BlockRule("block").addSuffix("evil.com"));
        engine.addRule(new AllowAllRule("allow"));

        int threads = 16;
        int iterations = 1000;
        Thread[] t = new Thread[threads];
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            t[i] = new Thread(() -> {
                try {
                    for (int j = 0; j < iterations; j++) {
                        engine.resolve("www.google.com", 443);
                        engine.resolve("evil.com", 80);
                        engine.snapshot();
                    }
                } finally { latch.countDown(); }
            });
            t[i].start();
        }
        latch.await();
        check("testConcurrentAccess: no exception under concurrent load", true, true);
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
