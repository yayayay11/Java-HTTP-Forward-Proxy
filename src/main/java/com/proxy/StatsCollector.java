package com.proxy;

import com.proxy.util.JsonUtil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 运行时统计收集器：连接数、规则命中数、最近请求记录。
 *
 * 全部用原子类与并发容器，可在高并发代理场景下无锁更新；
 * 最近请求只保留有限条，避免长时间运行导致内存无限增长。
 */
public final class StatsCollector {

    /** 最近请求缓存上限 */
    private static final int MAX_RECENT = 100;

    private final long startTime = System.currentTimeMillis();
    private final AtomicLong totalConnections = new AtomicLong();
    private final AtomicLong allowCount = new AtomicLong();
    private final AtomicLong blockCount = new AtomicLong();
    private final AtomicLong routeCount = new AtomicLong();
    private final AtomicLong bytesIn = new AtomicLong();
    private final AtomicLong bytesOut = new AtomicLong();

    /** 规则名 -> 命中次数 */
    private final Map<String, AtomicLong> ruleHits = new ConcurrentHashMap<>();

    /** 最近请求（最新在前），ConcurrentLinkedDeque 无锁线程安全 */
    private final Deque<RequestRecord> recent = new ConcurrentLinkedDeque<>();

    // ====== 埋点入口 ======

    public void recordConnection() { totalConnections.incrementAndGet(); }

    public void recordDecision(Rule.Action action, String ruleName, String host, int port) {
        if (action == null) return;
        switch (action) {
            case ALLOW: allowCount.incrementAndGet(); break;
            case BLOCK: blockCount.incrementAndGet(); break;
            case ROUTE: routeCount.incrementAndGet(); break;
        }
        if (ruleName != null) {
            ruleHits.computeIfAbsent(ruleName, k -> new AtomicLong()).incrementAndGet();
        }
        recent.addFirst(new RequestRecord(host, port, action, ruleName));
        while (recent.size() > MAX_RECENT) recent.removeLast();
    }

    public void recordBytes(long in, long out) {
        bytesIn.addAndGet(in);
        bytesOut.addAndGet(out);
    }

    // ====== 读取 ======

    public long uptimeSeconds() {
        return (System.currentTimeMillis() - startTime) / 1000;
    }

    public long totalConnections()  { return totalConnections.get(); }
    public long allowCount()        { return allowCount.get(); }
    public long blockCount()        { return blockCount.get(); }
    public long routeCount()        { return routeCount.get(); }
    public long bytesIn()           { return bytesIn.get(); }
    public long bytesOut()          { return bytesOut.get(); }

    /** 序列化为 JSON，供 GET /api/status 使用。 */
    public String toJson() {
        List<String> ruleItems = new ArrayList<>();
        // 按命中次数降序输出
        List<Map.Entry<String, AtomicLong>> entries = new ArrayList<>(ruleHits.entrySet());
        entries.sort((a, b) -> Long.compare(b.getValue().get(), a.getValue().get()));
        for (Map.Entry<String, AtomicLong> e : entries) {
            ruleItems.add(JsonUtil.obj(
                    "name", JsonUtil.q(e.getKey()),
                    "hits", e.getValue().get()
            ));
        }

        List<String> recentItems = new ArrayList<>();
        for (RequestRecord r : recent) {
            recentItems.add(JsonUtil.obj(
                    "time",   JsonUtil.q(r.time),
                    "host",   JsonUtil.q(r.host),
                    "port",   r.port,
                    "action", JsonUtil.q(r.action.name()),
                    "rule",   JsonUtil.q(r.rule)
            ));
        }

        return JsonUtil.obj(
                "uptimeSeconds", uptimeSeconds(),
                "totalConnections", totalConnections(),
                "allow", allowCount(),
                "block", blockCount(),
                "route", routeCount(),
                "bytesIn", bytesIn(),
                "bytesOut", bytesOut(),
                "ruleHits", JsonUtil.arrOf(ruleItems),
                "recent", JsonUtil.arrOf(recentItems)
        );
    }

    private static final class RequestRecord {
        final String time;
        final String host;
        final int port;
        final Rule.Action action;
        final String rule;

        RequestRecord(String host, int port, Rule.Action action, String rule) {
            this.time = java.time.LocalTime.now().toString();
            this.host = host == null ? "-" : host;
            this.port = port;
            this.action = action;
            this.rule = rule == null ? "-" : rule;
        }
    }
}
