package com.proxy.rules;

import com.proxy.Rule;

/**
 * 放行所有请求的默认规则（放在规则链最后即可）。
 */
public class AllowAllRule implements Rule {

    private final String name;

    public AllowAllRule() { this("allow-all"); }
    public AllowAllRule(String name) { this.name = name; }

    @Override
    public Action match(String host, int port) {
        return Action.ALLOW;
    }

    @Override
    public String name() { return name; }

    @Override
    public String type() { return "ALLOW"; }

    @Override
    public String description() { return "放行所有请求（兜底规则）"; }

    @Override
    public java.util.List<String> toConfigLines() {
        return java.util.Collections.singletonList("ALLOW");
    }
}
