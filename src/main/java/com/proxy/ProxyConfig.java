package com.proxy;

/**
 * 全局运行时配置：来自 rules.conf 的 key=value 行。
 */
public class ProxyConfig {

    private int port = 8888;
    private String bindAddr = "0.0.0.0";
    private Rule.Action defaultAction = Rule.Action.ALLOW;
    private int coreThreads = 4;
    private int maxThreads  = 256;
    private int queueCap    = 1024;

    public int port()                    { return port; }
    public void port(int v)              { this.port = v; }

    public String bindAddr()             { return bindAddr; }
    public void bindAddr(String v)       { this.bindAddr = v; }

    public Rule.Action defaultAction()   { return defaultAction; }
    public void defaultAction(Rule.Action v) { this.defaultAction = v; }

    public int coreThreads()             { return coreThreads; }
    public void coreThreads(int v)       { this.coreThreads = v; }

    public int maxThreads()              { return maxThreads; }
    public void maxThreads(int v)        { this.maxThreads = v; }

    public int queueCap()                { return queueCap; }
    public void queueCap(int v)          { this.queueCap = v; }

    @Override
    public String toString() {
        return "ProxyConfig{port=" + port + ", bind=" + bindAddr
                + ", default=" + defaultAction
                + ", threads=" + coreThreads + "/" + maxThreads
                + ", queue=" + queueCap + "}";
    }
}
