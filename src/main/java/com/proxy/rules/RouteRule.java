package com.proxy.rules;

import com.proxy.Rule;

import java.util.regex.Pattern;

/**
 * 将匹配到的目标 host 重写为另一个上游 host:port。
 * 场景：将对 "old-api.com" 的请求路由到 "new-api.internal:8443"。
 */
public class RouteRule implements Rule {

    private final String name;
    private final Pattern hostPattern;
    private final String newHost;
    private final int newPort;

    public RouteRule(String name, String hostRegex, String newHost, int newPort) {
        this.name = name;
        this.hostPattern = Pattern.compile(hostRegex, Pattern.CASE_INSENSITIVE);
        this.newHost = newHost;
        this.newPort = newPort;
    }

    @Override
    public Action match(String host, int port) {
        if (host == null) return null;
        return hostPattern.matcher(host).matches() ? Action.ROUTE : null;
    }

    @Override
    public String routeHost() { return newHost; }

    @Override
    public int routePort() { return newPort; }

    @Override
    public String name() { return name; }

    @Override
    public String type() { return "ROUTE"; }

    @Override
    public String description() {
        return hostPattern.pattern() + " -> " + newHost + ":" + newPort;
    }

    @Override
    public java.util.List<String> toConfigLines() {
        return java.util.Collections.singletonList(
                "ROUTE regex " + hostPattern.pattern() + " " + newHost + " " + newPort);
    }
}
