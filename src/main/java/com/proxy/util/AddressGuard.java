package com.proxy.util;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * 连接前地址安全检查 —— 堵住 DNS rebinding 漏洞。
 *
 * 背景：规则里的 CIDR 拦截只匹配请求中"直接写出来的 IP 字面量"。
 * 如果攻击者用一个域名，而该域名解析到内网地址（如 127.0.0.1、169.254.169.254），
 * 规则层是拦不住的 —— 这就是 DNS rebinding 攻击。
 *
 * 本工具在真正建立连接【之前】，把目标域名解析成 IP，再逐个检查安全性。
 * 命中危险地址就拒绝连接，让攻击在发出第一个字节前就失败。
 *
 * 设计取舍：
 *  - 只检查域名，不检查 IP 字面量（字面量已由规则引擎的 CIDR 规则负责，避免重复）
 *  - 用 InetAddress 自带的语义判断（loopback / link-local / site-local），
 *    比手写 IP 段更可靠，且天然覆盖 IPv6
 */
public final class AddressGuard {

    private AddressGuard() {}

    /** 检查结果：allowed=true 表示安全可连接 */
    public static final class Result {
        public final boolean allowed;
        public final String reason;
        private Result(boolean allowed, String reason) {
            this.allowed = allowed;
            this.reason = reason;
        }
        static Result allow() { return new Result(true, null); }
        static Result deny(String reason) { return new Result(false, reason); }
    }

    /**
     * 检查目标 host 是否可安全连接。
     *
     * @param host 目标主机名或 IP 字面量
     * @return 检查结果；域名无法解析时也拒绝（fail-closed）
     */
    public static Result check(String host) {
        if (host == null || host.isBlank()) {
            return Result.deny("empty host");
        }
        // IP 字面量交给规则引擎的 CIDR 规则处理，这里不重复检查
        if (isIpLiteral(host)) {
            return Result.allow();
        }

        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            return Result.deny("cannot resolve host: " + host);
        }
        if (addresses == null || addresses.length == 0) {
            return Result.deny("no address for host: " + host);
        }

        // 只要有一个解析结果是危险地址就拒绝（防止 DNS 返回混合结果被绕过）
        for (InetAddress addr : addresses) {
            String danger = classify(addr);
            if (danger != null) {
                return Result.deny(host + " resolves to " + addr.getHostAddress()
                        + " (" + danger + ")");
            }
        }
        return Result.allow();
    }

    /** 判断某个解析结果是否危险，返回危险原因；安全则返回 null。 */
    private static String classify(InetAddress addr) {
        if (addr.isAnyLocalAddress())      return "wildcard/any address";
        if (addr.isLoopbackAddress())      return "loopback address";
        if (addr.isLinkLocalAddress())     return "link-local (incl. cloud metadata)";
        if (addr.isSiteLocalAddress())     return "site-local / private network";
        if (addr.isMulticastAddress())     return "multicast address";

        // IPv6 私有地址 fc00::/7 —— InetAddress 没有直接方法，手动判断前 7 位
        byte[] b = addr.getAddress();
        if (b.length == 16 && (b[0] & 0xFE) == 0xFC) {
            return "IPv6 unique-local address";
        }
        // 0.0.0.0/8 里除 0.0.0.0 外的地址（isAnyLocalAddress 只覆盖 0.0.0.0）
        if (b.length == 4 && (b[0] & 0xFF) == 0) {
            return "0.0.0.0/8 reserved range";
        }
        return null;
    }

    /** 粗判是否为 IP 字面量：IPv6 含冒号，IPv4 是四段点分数字。 */
    private static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) return true; // IPv6（含 [::1] 的方括号形式）
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) return false;
            for (int i = 0; i < p.length(); i++) {
                if (!Character.isDigit(p.charAt(i))) return false;
            }
        }
        return true;
    }
}
