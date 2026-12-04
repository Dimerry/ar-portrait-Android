package com.dimerry.artrack;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 未捕获异常落盘（files/crash-last.txt），闪退后可回到 App 查看原因 */
public final class CrashLog {

    private static volatile boolean installed = false;

    private CrashLog() {
    }

    public static void install(final Context ctx) {
        if (installed) return;
        installed = true;
        final Context app = ctx.getApplicationContext();
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                write(app, t, e);
            } catch (Throwable ignore) {
            }
            if (prev != null) prev.uncaughtException(t, e);
        });
    }

    public static File file(Context ctx) {
        return new File(ctx.getFilesDir(), "crash-last.txt");
    }

    private static void write(Context app, Thread t, Throwable e) throws Exception {
        StringWriter sw = new StringWriter();
        sw.write("time: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()) + "\n");
        sw.write("thread: " + t.getName() + "\n");
        sw.write("device: " + Build.MANUFACTURER + " " + Build.MODEL
                + " / Android " + Build.VERSION.RELEASE + " (sdk " + Build.VERSION.SDK_INT + ")\n");
        sw.write("version: " + app.getPackageName() + "\n\n");
        e.printStackTrace(new PrintWriter(sw));
        FileOutputStream fos = new FileOutputStream(file(app), false);
        try {
            fos.write(sw.toString().getBytes("UTF-8"));
            fos.flush();
        } finally {
            fos.close();
        }
    }

    public static String read(Context ctx) {
        File f = file(ctx);
        if (!f.exists() || f.length() == 0) return "";
        try {
            byte[] b = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            try {
                int off = 0;
                while (off < b.length) {
                    int n = in.read(b, off, b.length - off);
                    if (n <= 0) break;
                    off += n;
                }
            } finally {
                in.close();
            }
            return new String(b, "UTF-8");
        } catch (Throwable e) {
            return "";
        }
    }

    public static void clear(Context ctx) {
        try {
            file(ctx).delete();
        } catch (Throwable ignore) {
        }
    }
}
