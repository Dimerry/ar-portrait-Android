package com.dimerry.artrack;

/**
 * 追踪内核的日志出口。
 *
 * <p>core/ 目录下的代码要同时被 Android 端和桌面 bench 编译，因此不能直接引用
 * {@code android.util.Log}。App 启动时注入真正的日志实现，bench 不注入就走 stdout。</p>
 */
public final class Diag {

    public interface Sink {
        void log(String tag, String msg);
    }

    private static volatile Sink sink;

    private Diag() {
    }

    public static void setSink(Sink s) {
        sink = s;
    }

    public static void d(String tag, String msg) {
        Sink s = sink;
        if (s != null) {
            s.log(tag, msg);
        } else {
            System.out.println("[" + tag + "] " + msg);
        }
    }
}