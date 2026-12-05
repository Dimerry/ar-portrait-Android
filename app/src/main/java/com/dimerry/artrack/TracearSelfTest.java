package com.dimerry.artrack;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;

import java.util.Locale;
import java.util.Random;

/**
 * 端侧 TraceAR 自检：不依赖相机、目标库或实体照片，直接
 * 「生成纹理 → 编译 .tracear → 合成一张带透视的帧 → JNI 检测/跟踪」，
 * 用来确认 APK 里的 libtracear.so、JNI 符号和结果布局都正常。
 *
 * <p>从设置页手动触发；结果只写日志并显示在对话框里。</p>
 */
final class TracearSelfTest {

    private static final int MW = 480, MH = 360;
    private static final int FW = 960, FH = 720;
    private static final double SCALE = 0.7;
    private static final double OX = 240, OY = 180;

    private TracearSelfTest() {
    }

    static String run() {
        if (!TracearNative.available()) return "libtracear.so 未加载";
        long handle = 0;
        Bitmap marker = null;
        Bitmap frame = null;
        try {
            long t0 = System.nanoTime();
            marker = texture(MW, MH);
            int[] argb = new int[MW * MH];
            marker.getPixels(argb, 0, MW, 0, 0, MW, MH);
            byte[] blob = TracearNative.nativeCompileArgb(argb, MW, MH);
            if (blob == null || blob.length < 20) return "编译标记失败";

            handle = TracearNative.nativeCreate();
            if (handle == 0) return "nativeCreate 返回 0";
            int mi = TracearNative.nativeAddMarker(handle, blob, 1.0);
            if (mi < 0) return "nativeAddMarker 失败";
            int[] size = TracearNative.nativeMarkerSize(handle, mi);
            TracearNative.nativeSetMaxTracked(handle, 1);
            TracearNative.nativeSetMaxPerFrame(handle, 4);

            frame = composeFrame(marker);
            int[] fpx = new int[FW * FH];
            frame.getPixels(fpx, 0, FW, 0, 0, FW, FH);
            byte[] y = new byte[FW * FH];
            for (int i = 0; i < y.length; i++) {
                int p = fpx[i];
                int r = (p >> 16) & 0xff, g = (p >> 8) & 0xff, b = p & 0xff;
                y[i] = (byte) ((r * 77 + g * 150 + b * 29) >> 8);
            }

            long t1 = System.nanoTime();
            double[] res = TracearNative.nativeProcessY(handle, y, FW, FW, FH, FW, FH, 0, 0);
            long t2 = System.nanoTime();
            if (res == null || res.length < TracearNative.RESULT_STRIDE) return "processY 返回空";

            int status = (int) res[0];
            double[] h = new double[9];
            System.arraycopy(res, 1, h, 0, 9);
            double x0 = projX(h, 0, 0), y0 = projY(h, 0, 0);
            double x1 = projX(h, MW, 0), y1 = projY(h, MW, 0);
            double x3 = projX(h, 0, MH), y3 = projY(h, 0, MH);
            double err = Math.max(
                    Math.hypot(x0 - OX, y0 - OY),
                    Math.max(Math.hypot(x1 - (OX + MW * SCALE), y1 - OY),
                            Math.hypot(x3 - OX, y3 - (OY + MH * SCALE))));

            // 6DoF pose 渲染路径：用 Rust 的 SE(3) 滤波位姿 + 内参投影，误差应与单应一致。
            TracearScanner.ScanResult sr = new TracearScanner.ScanResult();
            sr.storeIdx = 0;
            sr.frameW = FW;
            sr.frameH = FH;
            sr.targetW = size != null && size.length == 2 ? size[0] : MW;
            sr.targetH = size != null && size.length == 2 ? size[1] : MH;
            sr.tsMs = 0;
            sr.poseValid = res[13] != 0;
            System.arraycopy(res, 14, sr.poseQ, 0, 4);
            System.arraycopy(res, 18, sr.poseT, 0, 3);
            System.arraycopy(res, 21, sr.velocity, 0, 3);
            System.arraycopy(res, 24, sr.angularVelocity, 0, 3);
            System.arraycopy(res, 29, sr.rawQ, 0, 4);
            System.arraycopy(res, 33, sr.rawT, 0, 3);
            sr.focalRatio = res[36];
            TracearPose pose = new TracearPose();
            pose.update(sr);
            float[] pq = new float[8];
            double poseErr = -1;
            if (pose.isValid() && pose.project(0, 1f, 0f, 0f, false, pq)) {
                poseErr = Math.max(
                        Math.hypot(pq[0] - OX, pq[1] - OY),
                        Math.max(Math.hypot(pq[2] - (OX + MW * SCALE), pq[3] - OY),
                                Math.hypot(pq[6] - OX, pq[7] - (OY + MH * SCALE))));
            }
            return String.format(Locale.US,
                    "JNI: 已加载\n标记: %d B, %dx%d\n首帧: status=%d (%s)\n"
                            + "单应角点误差: %.2f px\n6DoF pose 投影误差: %s\n"
                            + "检测: %.1f ms, 总: %.1f ms",
                    blob.length, size != null && size.length == 2 ? size[0] : -1,
                    size != null && size.length == 2 ? size[1] : -1,
                    status, status == 0 ? "未识别" : (status == 1 ? "检测" : "跟踪"),
                    err, poseErr < 0 ? "无效" : String.format(Locale.US, "%.2f px", poseErr),
                    (t2 - t1) / 1e6, (t2 - t0) / 1e6);
        } catch (Throwable t) {
            return "自检异常: " + t;
        } finally {
            if (handle != 0) {
                try {
                    TracearNative.nativeDestroy(handle);
                } catch (Throwable ignored) {
                }
            }
            if (frame != null) frame.recycle();
            if (marker != null) marker.recycle();
        }
    }

    private static double projX(double[] h, double x, double y) {
        double d = h[6] * x + h[7] * y + h[8];
        if (Math.abs(d) < 1e-9) d = 1e-9;
        return (h[0] * x + h[1] * y + h[2]) / d;
    }

    private static double projY(double[] h, double x, double y) {
        double d = h[6] * x + h[7] * y + h[8];
        if (Math.abs(d) < 1e-9) d = 1e-9;
        return (h[3] * x + h[4] * y + h[5]) / d;
    }

    private static Bitmap texture(int w, int h) {
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(Color.rgb(40, 40, 40));
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Random r = new Random(7);
        for (int i = 0; i < 220; i++) {
            int v = 60 + r.nextInt(196);
            p.setColor(Color.rgb(v, v, v));
            int x = r.nextInt(w), yy = r.nextInt(h);
            int rw = 4 + r.nextInt(40), rh = 4 + r.nextInt(40);
            if (r.nextBoolean()) c.drawRect(x, yy, x + rw, yy + rh, p);
            else c.drawOval(x, yy, x + rw, yy + rh, p);
        }
        p.setStrokeWidth(2f);
        for (int i = 0; i < 40; i++) {
            p.setColor(Color.rgb(120 + r.nextInt(136), 120 + r.nextInt(136),
                    120 + r.nextInt(136)));
            c.drawLine(r.nextInt(w), r.nextInt(h), r.nextInt(w), r.nextInt(h), p);
        }
        return bmp;
    }

    private static Bitmap composeFrame(Bitmap marker) {
        Bitmap frame = Bitmap.createBitmap(FW, FH, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(frame);
        c.drawColor(Color.rgb(24, 24, 24));
        Matrix m = new Matrix();
        m.postScale((float) SCALE, (float) SCALE);
        m.postTranslate((float) OX, (float) OY);
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        c.drawBitmap(marker, m, p);
        return frame;
    }
}
