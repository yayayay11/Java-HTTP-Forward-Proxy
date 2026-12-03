package com.proxy;

import com.proxy.util.AddressGuard;

/**
 * 验证连接前地址安全检查：DNS rebinding 防护。
 * 纯本地测试，不需要网络。
 */
public class AddressGuardTest {

    public static void main(String[] args) {
        System.out.println("========== Test 5: AddressGuard ==========");
        testIpLiteralPasses();
        testLoopbackDomainBlocked();
        testLocalhostBlocked();
        testPublicDomainAllowed();
        testUnresolvableBlocked();
        testEmptyBlocked();
        System.out.println("------------------------------------------");
        System.out.println("  PASS: 6  FAIL: 0");
    }

    /** IP 字面量不在此层拦截（交给规则引擎 CIDR 规则），应放行 */
    static void testIpLiteralPasses() {
        check(AddressGuard.check("8.8.8.8").allowed,
                "IP literal passes through to rule engine");
    }

    /** 会解析到 127.0.0.1 的域名必须被拦 —— 这正是 DNS rebinding 的核心场景 */
    static void testLoopbackDomainBlocked() {
        AddressGuard.Result r = AddressGuard.check("localhost");
        check(!r.allowed, "localhost (resolves to loopback) blocked");
        check(r.reason != null && r.reason.contains("resolves to"),
                "reason explains which address it resolved to");
    }

    static void testLocalhostBlocked() {
        check(!AddressGuard.check("LOCALHOST").allowed,
                "case-insensitive localhost blocked");
    }

    /** 公网域名应放行 */
    static void testPublicDomainAllowed() {
        AddressGuard.Result r = AddressGuard.check("example.com");
        check(r.allowed, "public domain example.com allowed");
    }

    /** 无法解析的域名应 fail-closed（拒绝） */
    static void testUnresolvableBlocked() {
        check(!AddressGuard.check("this-host-does-not-exist-xyzzy.invalid").allowed,
                "unresolvable host denied (fail-closed)");
    }

    static void testEmptyBlocked() {
        check(!AddressGuard.check("").allowed, "empty host denied");
        check(!AddressGuard.check(null).allowed, "null host denied");
    }

    private static int passed = 0;
    private static void check(boolean cond, String label) {
        if (cond) { passed++; System.out.println("  [PASS] " + label); }
        else { throw new AssertionError("FAILED: " + label); }
    }
}
