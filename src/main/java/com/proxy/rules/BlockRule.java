package com.proxy.rules;

import com.proxy.Rule;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 按域名后缀、完整域名、IPv4 网段或 IP 段拦截请求。
 *
 * 匹配优先级：
 * 1. 精确域名相等
 * 2. 后缀匹配（例如 "example.com" 会拦截 "www.example.com"）
 * 3. CIDR 网段（例如 "169.254.0.0/16" 会拦截 "169.254.169.254"），仅对 IPv4 字面量生效
 */
public class BlockRule implements Rule {

    private final String name;
    private final Set<String> exactHosts = new HashSet<>();
    private final Set<String> suffixHosts = new HashSet<>();
    private final List<Cidr> cidrs = new ArrayList<>();
    /** 原始文本，仅用于管理面板展示 */
    private final List<String> displayTargets = new ArrayList<>();

    public BlockRule(String name) { this.name = name; }

    public BlockRule addExact(String host) {
        exactHosts.add(host.toLowerCase());
        displayTargets.add("exact " + host);
        return this;
    }

    /** 后缀匹配，例如 "example.com" 会匹配 api.example.com、www.example.com */
    public BlockRule addSuffix(String suffix) {
        suffixHosts.add(suffix.toLowerCase());
        displayTargets.add("suffix " + suffix);
        return this;
    }

    /**
     * 网段匹配，例如 "192.168.0.0/16"、"10.0.0.0/8"。
     * 只匹配请求里的 IPv4 字面量；域名解析出来的内网地址不在这一层拦截。
     *
     * @throws IllegalArgumentException CIDR 格式非法
     */
    public BlockRule addCidr(String cidr) {
        int slash = cidr.indexOf('/');
        if (slash <= 0 || slash == cidr.length() - 1) {
            throw new IllegalArgumentException("CIDR must be a.b.c.d/prefix: " + cidr);
        }
        Long ip = ipv4ToLong(cidr.substring(0, slash).trim());
        int prefix;
        try {
            prefix = Integer.parseInt(cidr.substring(slash + 1).trim());
        } catch (NumberFormatException nfe) {
            throw new IllegalArgumentException("CIDR prefix must be a number: " + cidr);
        }
        if (ip == null || prefix < 0 || prefix > 32) {
            throw new IllegalArgumentException("Invalid CIDR: " + cidr);
        }
        long mask = prefix == 0 ? 0L : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
        cidrs.add(new Cidr(ip & mask, mask));
        displayTargets.add("cidr " + cidr);
        return this;
    }

    @Override
    public Action match(String host, int port) {
        if (host == null) return null;
        String h = host.toLowerCase();
        if (exactHosts.contains(h)) return Action.BLOCK;
        for (String s : suffixHosts) {
            if (h.equals(s) || h.endsWith("." + s)) return Action.BLOCK;
        }
        if (!cidrs.isEmpty()) {
            Long ip = ipv4ToLong(h);
            if (ip != null) {
                for (Cidr c : cidrs) {
                    if ((ip & c.mask) == c.network) return Action.BLOCK;
                }
            }
        }
        return null;
    }

    @Override
    public String name() { return name; }

    @Override
    public String type() { return "BLOCK"; }

    @Override
    public String description() {
        return displayTargets.isEmpty() ? "(无目标)" : String.join(", ", displayTargets);
    }

    @Override
    public List<String> toConfigLines() {
        List<String> lines = new ArrayList<>();
        for (String t : displayTargets) lines.add("BLOCK " + t);
        return lines;
    }

    private static final class Cidr {
        final long network;
        final long mask;
        Cidr(long network, long mask) {
            this.network = network;
            this.mask = mask;
        }
    }

    /** "a.b.c.d" → 32 位无符号数值；不是合法 IPv4 字面量时返回 null。 */
    private static Long ipv4ToLong(String s) {
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) return null;
        long v = 0;
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) return null;
            int n = 0;
            for (int i = 0; i < p.length(); i++) {
                char c = p.charAt(i);
                if (!Character.isDigit(c)) return null;
                n = n * 10 + (c - '0');
            }
            if (n > 255) return null;
            v = (v << 8) | n;
        }
        return v;
    }
}
