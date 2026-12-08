package com.dimerry.artrack;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * 轻量运行轨迹：每步即时落盘，用于 native 崩溃 / 被系统杀死这类「拿不到 Java 堆栈」的场景。
 * 崩溃后重开 App 即可看到最后执行到哪一步。
 */
public final class Trace {

    private static final Object LOCK = new Object();
    private static final long MAX_BYTES = 96 * 1024;
    /** 主线程只负责格式化并入队；落盘由单个后台线程做，避免每 20 帧卡一次 IO。 */
    private static final BlockingQueue<String> QUEUE = new ArrayBlockingQueue<>(256);
    private static volatile Thread writer;
    private static volatile File file;

    private Trace() {
    }

    public static void init(Context ctx) {
        synchronized (LOCK) {
            file = new File(ctx.getApplicationContext().getFilesDir(), "trace.txt");
        }
    }

    public static void log(String tag, String msg) {
        try { android.util.Log.d("ARTrace", tag + ": " + msg); } catch (Throwable ignore) {}
        if (file == null) return;
        // 格式化仍在调用线程（保留准确时间/线程名），但不再同步打开/写入文件。
        String line = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date())
                + " [" + Thread.currentThread().getName() + "] " + tag + ": " + msg + "\n";
        if (!QUEUE.offer(line)) {
            // 队列满时宁可丢最旧的一条，也不能阻塞主线程。
            QUEUE.poll();
            QUEUE.offer(line);
        }
        ensureWriter();
    }

    private static void ensureWriter() {
        if (writer != null) return;
        synchronized (LOCK) {
            if (writer != null) return;
            Thread t = new Thread(() -> {
                while (true) {
                    try {
                        writeLine(QUEUE.take());
                    } catch (InterruptedException e) {
                        synchronized (LOCK) {
                            if (writer == Thread.currentThread()) writer = null;
                        }
                        Thread.currentThread().interrupt();
                        return;
                    } catch (Throwable ignore) {
                    }
                }
            }, "trace-writer");
            t.setDaemon(true);
            writer = t;
            t.start();
        }
    }

    private static void writeLine(String line) {
        synchronized (LOCK) {
            if (file == null) return;
            try {
                if (file.length() > MAX_BYTES) {
                    File old = new File(file.getPath() + ".old");
                    old.delete();
                    file.renameTo(old);
                }
                FileOutputStream out = new FileOutputStream(file, true);
                try {
                    out.write(line.getBytes("UTF-8"));
                    out.flush();
                } finally {
                    out.close();
                }
            } catch (Throwable ignore) {
            }
        }
    }

    /** 读日志前把队列里还没落盘的行刷掉，崩溃前最后几步尽量不丢。 */
    private static void flushQueue() {
        String line;
        while ((line = QUEUE.poll()) != null) writeLine(line);
    }

    public static void log(String tag, String msg, Throwable t) {
        log(tag, msg + " ! " + t.getClass().getSimpleName() + ": " + t.getMessage());
    }

    /** 展示用：最新的一行在最上面 */
    public static String read(Context ctx) {
        flushQueue();
        String old = readFile(new File(ctx.getFilesDir(), "trace.txt.old"));
        String cur = readFile(new File(ctx.getFilesDir(), "trace.txt"));
        return reverseLines(old + cur);
    }

    private static String reverseLines(String s) {
        if (s == null || s.isEmpty()) return "";
        String[] lines = s.split("\n", -1);
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = lines.length - 1; i >= 0; i--) {
            String ln = lines[i];
            if (ln == null || ln.isEmpty()) continue;
            sb.append(ln).append('\n');
        }
        return sb.toString();
    }

    private static String readFile(File f) {
        if (!f.exists() || f.length() == 0) return "";
        try {
            byte[] buf = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            try {
                int off = 0;
                while (off < buf.length) {
                    int n = in.read(buf, off, buf.length - off);
                    if (n <= 0) break;
                    off += n;
                }
            } finally {
                in.close();
            }
            return new String(buf, "UTF-8");
        } catch (Throwable e) {
            return "";
        }
    }

    public static void clear(Context ctx) {
        QUEUE.clear();
        new File(ctx.getFilesDir(), "trace.txt").delete();
        new File(ctx.getFilesDir(), "trace.txt.old").delete();
    }
}
