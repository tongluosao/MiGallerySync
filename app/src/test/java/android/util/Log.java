package android.util;

import java.io.PrintWriter;
import java.io.StringWriter;

/**
 * Minimal unit-test replacement for the Android log API.
 *
 * <p>为什么需要它：单测跑在 JVM 上，{@code mockable-android-37.jar} 里的
 * {@code android.util.Log} 每个方法都是 {@code throw new RuntimeException("Stub!")}，
 * 而模块的生产代码（{@code core.Logger}、{@code provider} 直接用的 tag 日志）在正常路径上
 * 就会打日志。这个桩放在 test 源集里，运行时优先于 mockable jar，把日志调用变成空操作。
 *
 * <p>必须覆盖生产中真实用到的<b>全部</b>重载：少一个不是"少打一行日志"，而是
 * {@code NoSuchMethodError} —— JVM 在第一次执行到那条调用时抛，测试会以一个和断言毫无关系的
 * 异常挂掉（曾经就因为只有 {@code println} 而让 {@code Log.w(tag, msg, throwable)} 全挂）。
 */
public final class Log {

    private Log() {
    }

    public static int println(int priority, String tag, String message) {
        return 0;
    }

    public static boolean isLoggable(String tag, int level) {
        return false;
    }

    public static int v(String tag, String msg) {
        return 0;
    }

    public static int v(String tag, String msg, Throwable tr) {
        return 0;
    }

    public static int d(String tag, String msg) {
        return 0;
    }

    public static int d(String tag, String msg, Throwable tr) {
        return 0;
    }

    public static int i(String tag, String msg) {
        return 0;
    }

    public static int i(String tag, String msg, Throwable tr) {
        return 0;
    }

    public static int w(String tag, String msg) {
        return 0;
    }

    public static int w(String tag, String msg, Throwable tr) {
        return 0;
    }

    public static int w(String tag, Throwable tr) {
        return 0;
    }

    public static int e(String tag, String msg) {
        return 0;
    }

    public static int e(String tag, String msg, Throwable tr) {
        return 0;
    }

    public static int wtf(String tag, String msg) {
        return 0;
    }

    public static int wtf(String tag, Throwable tr) {
        return 0;
    }

    public static int wtf(String tag, String msg, Throwable tr) {
        return 0;
    }

    /** 生产代码偶发用它把异常折成一行日志；没有它同样会 NoSuchMethodError。 */
    public static String getStackTraceString(Throwable tr) {
        if (tr == null) {
            return "";
        }
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        tr.printStackTrace(pw);
        pw.flush();
        return sw.toString();
    }
}
