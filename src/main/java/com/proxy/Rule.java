package com.proxy;

import java.util.Collections;
import java.util.List;

/**
 * 策略接口：每个规则决定对某个目标（host:port）的处理方式。
 */
public interface Rule {

    enum Action {
        ALLOW,   // 放行，代理直接转发
        BLOCK,   // 拦截，返回 403
        ROUTE    // 转发到其他上游（RouteRule 会重写目标地址）
    }

    /**
     * @param host 请求的目标主机（CONNECT 请求中的 host，或普通 HTTP 的 Host 头）
     * @param port 目标端口
     * @return 匹配结果；不匹配则返回 null 让下一条规则继续
     */
    Action match(String host, int port);

    /**
     * 仅当 Action == ROUTE 时有效：返回重写后的目标 host。
     */
    default String routeHost() { return null; }

    /**
     * 仅当 Action == ROUTE 时有效：返回重写后的目标 port。
     */
    default int routePort() { return -1; }

    /** 规则名称，便于日志和调试 */
    String name();

    /** 规则类型标识，供管理 API 展示（BLOCK / ROUTE / ALLOW） */
    default String type() { return "CUSTOM"; }

    /** 人类可读的规则描述，供管理面板展示 */
    default String description() { return name(); }

    /**
     * 序列化回 rules.conf 的一行或多行配置文本（用于运行时改动持久化）。
     * 默认实现输出注释，具体规则应覆盖此方法输出可解析的语法。
     */
    default List<String> toConfigLines() {
        return Collections.singletonList("# " + description());
    }
}
