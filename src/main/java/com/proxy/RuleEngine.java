package com.proxy;

import com.proxy.util.SimpleLogger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 规则引擎：按添加顺序依次匹配（策略模式）。
 *
 * 线程安全：规则可在运行时动态增删，用读写锁保护。
 * 读多写少（每秒成百上千 match，偶尔 addRule），
 * 用 ReentrantReadWriteLock 比 synchronized 更高效。
 */
public class RuleEngine {

    private final List<Rule> rules = new ArrayList<>();
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    /** 当没有任何规则匹配时的默认动作 —— 默认放行 */
    private Rule.Action defaultAction = Rule.Action.ALLOW;

    public RuleEngine() {}

    public void setDefaultAction(Rule.Action action) {
        this.defaultAction = action;
    }

    /** 当前兜底动作（无规则命中时），供管理面板展示 */
    public Rule.Action defaultAction() { return defaultAction; }

    /** 追加到规则链末尾 */
    public void addRule(Rule rule) {
        lock.writeLock().lock();
        try {
            rules.add(rule);
            SimpleLogger.info("Rule added: " + rule.name() + " (total=" + rules.size() + ")");
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 插到第一条兜底 ALLOW 规则之前；链中没有 ALLOW 时追加到末尾。
     *
     * 规则链"先到先赢"，若把新规则直接追加到链尾，它会排在兜底 ALLOW 之后永远匹配不到。
     * 管理后台在线新增规则必须走这里，否则界面上显示添加成功、实际不生效。
     */
    public void addRuleBeforeFallback(Rule rule) {
        lock.writeLock().lock();
        try {
            int idx = -1;
            for (int i = 0; i < rules.size(); i++) {
                if ("ALLOW".equals(rules.get(i).type())) { idx = i; break; }
            }
            if (idx < 0) {
                rules.add(rule);
                SimpleLogger.info("Rule appended: " + rule.name() + " (total=" + rules.size() + ")");
            } else {
                rules.add(idx, rule);
                SimpleLogger.info("Rule inserted before fallback ALLOW: " + rule.name()
                        + " (index=" + (idx + 1) + ", total=" + rules.size() + ")");
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    public void removeRule(String name) {
        lock.writeLock().lock();
        try {
            rules.removeIf(r -> r.name().equals(name));
        } finally {
            lock.writeLock().unlock();
        }
    }

    public List<Rule> snapshot() {
        lock.readLock().lock();
        try {
            return Collections.unmodifiableList(new ArrayList<>(rules));
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * 找到第一条匹配的规则并返回 MatchResult；否则返回默认动作。
     */
    public MatchResult resolve(String host, int port) {
        lock.readLock().lock();
        try {
            for (Rule r : rules) {
                Rule.Action a = r.match(host, port);
                if (a != null) {
                    if (SimpleLogger.currentLevel() == SimpleLogger.Level.DEBUG) {
                        SimpleLogger.debug("Rule matched [" + r.name() + "]: " + host + ":" + port + " -> " + a);
                    }
                    return new MatchResult(a, r.routeHost(), r.routePort(), r.name());
                }
            }
        } finally {
            lock.readLock().unlock();
        }
        if (SimpleLogger.currentLevel() == SimpleLogger.Level.DEBUG) {
            SimpleLogger.debug("No rule matched for " + host + ":" + port + "; using default " + defaultAction);
        }
        return new MatchResult(defaultAction, null, -1, "default");
    }

    public static class MatchResult {
        public final Rule.Action action;
        public final String routeHost;
        public final int routePort;
        public final String ruleName;

        public MatchResult(Rule.Action action, String routeHost, int routePort, String ruleName) {
            this.action = action;
            this.routeHost = routeHost;
            this.routePort = routePort;
            this.ruleName = ruleName;
        }
    }
}
