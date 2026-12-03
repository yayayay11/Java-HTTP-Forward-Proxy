package com.proxy.util;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 极简日志工具：避免引入外部依赖，格式统一。
 */
public final class SimpleLogger {

    public enum Level { DEBUG, INFO, WARN, ERROR }

    private static volatile Level currentLevel = Level.INFO;
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private SimpleLogger() {}

    public static void setLevel(Level level) { currentLevel = level; }
    public static Level currentLevel()      { return currentLevel; }

    public static void debug(String msg) { log(Level.DEBUG, msg); }
    public static void info(String msg)  { log(Level.INFO,  msg); }
    public static void warn(String msg)  { log(Level.WARN,  msg); }
    public static void error(String msg) { log(Level.ERROR, msg); }

    public static void error(String msg, Throwable t) {
        log(Level.ERROR, msg + " | " + t.getClass().getSimpleName() + ": " + t.getMessage());
        if (currentLevel == Level.DEBUG) {
            t.printStackTrace(System.err);
        }
    }

    private static void log(Level lvl, String msg) {
        if (lvl.ordinal() < currentLevel.ordinal()) return;
        String line = String.format("[%s] [%s] [%s] %s",
                LocalDateTime.now().format(FMT),
                lvl,
                Thread.currentThread().getName(),
                msg);
        if (lvl == Level.ERROR || lvl == Level.WARN) {
            System.err.println(line);
        } else {
            System.out.println(line);
        }
    }
}
