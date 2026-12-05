package com.dimerry.artrack;

import android.graphics.Bitmap;
import android.util.Log;

import androidx.camera.core.ImageProxy;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * TraceAR 引擎的 Android 适配层。
 *
 * <p>把 {@link TargetStore} 里的目标照片编译成 TraceAR 的 {@code .tracear} 标记
 * （缓存到 {@code files/targets/.tracear/}），逐帧把相机 Y 平面交给 Rust 核心做
 * 「检测 ↔ 亚像素跟踪」。Rust 返回 6DoF pose、SE(3) 滤波后的速度/角速度/群延迟，
 * 渲染层（{@link TracearPose}）用它们做显示时刻的外推，不再经过旧的单应四边形
 * 平滑或陀螺仪链路。</p>
 */
final class TracearScanner {

    private static final String TAG = "TracearScanner";
    /** 编译标记时的长边。TraceAR 网页版默认 512，这里留一点余量给远距离目标。 */
    private static final int MARKER_MAX_SIDE = 640;
    /** 运行时输出帧长边；和原 hi 帧 960 对齐，叠加坐标精度不变。 */
    private static final int FRAME_MAX_SIDE = 640;
    /** 丢失后每帧最多尝试几个目标（TraceAR 多目标检测预算）。 */
    private static final int MAX_PER_FRAME = 4;
    /** 同时只跟踪一个目标：和产品「一张照片播放一段视频」的语义一致。 */
    private static final int MAX_TRACKED = 1;
    /**
     * 标记的物理宽度（协议单位）。位姿渲染按「1 = 标记宽」投影：
     * TracearPose 的对象坐标固定用 [-0.5, 0.5]，这里必须与它保持一致。
     */
    private static final double MARKER_PHYS_WIDTH = 1.0;

    /** 一帧的结果，字段布局与 native 的 37 个 double 对齐。 */
    static final class Result {
        /** 本帧采集时刻的单应投影角点，仅用于对焦/诊断；渲染用 pose。 */
        final float[] corners = new float[8];
        boolean ok;
        int goodMatches;
        int inliers;
        /** Tracking: attempted patches (fine + optional coarse). Detection: total matches. */
        int matches;
        float ncc = -1f;
    }

    static final class Stats {
        float prepMs;
        float nativeMs;
    }

    static final class ScanResult {
        final Result result = new Result();
        final Stats stats = new Stats();
        int storeIdx = -1;
        /** false = 引擎还在构建/本帧没有可用结果，不要按「丢失」处理。 */
        boolean engineReady;
        boolean tracked;
        int status;
        float quality;
        int frameW;
        int frameH;
        int rawW;
        int rawH;
        int rotation;
        long tsMs;
        /** 分析帧交付时刻（elapsedRealtime），渲染期外推用它代替曝光时刻，
         *  和 Web SDK 的 msg.timestamp 语义一致（相机管线延迟不再被重复补偿）。 */
        long poseMs;
        long arriveMs;
        long latencyMs;
        int scanned;
        int total;
        float targetAspect;
        int targetW;
        int targetH;

        /** 6DoF：object(marker plane) -> OpenCV camera，x=marker 右，y=marker 下，z=前。 */
        boolean poseValid;
        final double[] poseQ = new double[4];   // x,y,z,w
        final double[] poseT = new double[3];
        final double[] rawQ = new double[4];
        final double[] rawT = new double[3];
        final double[] velocity = new double[3];
        final double[] angularVelocity = new double[3];
        double posLagS;
        double rotLagS;
        double focalRatio;
    }

    private final TargetStore store;
    private final Object lock = new Object();

    private long handle;
    private int[] storeIndices = new int[0];
    private int[] markerWidths = new int[0];
    private int[] markerHeights = new int[0];

    private volatile long attemptedVersion = -1;
    private volatile boolean ready;
    private volatile boolean building;
    private volatile boolean released;
    private volatile String lastError = "";
    private volatile int buildDone;
    private volatile int buildTotal;

    private byte[] yBuf = new byte[0];
    private volatile float sceneLuma;
    private boolean loggedPath;

    TracearScanner(TargetStore store) {
        this.store = store;
    }

    static boolean available() {
        return TracearNative.available();
    }

    boolean isReady() {
        return ready && !released;
    }

    boolean isBuilding() {
        return building && !released;
    }

    int buildDone() {
        return buildDone;
    }

    int buildTotal() {
        return buildTotal;
    }

    int markerCount() {
        synchronized (lock) {
            return markerWidths.length;
        }
    }

    float sceneLuma() {
        return sceneLuma;
    }

    String lastError() {
        return lastError;
    }

    /** 目标库版本变化时启动一次后台重建；分析线程每帧调用。 */
    void ensureBuilt() {
        if (!TracearNative.available() || released) return;
        long version = store.version();
        if (building) return;
        if (attemptedVersion == version) return;
        synchronized (lock) {
            if (building || released) return;
            if (attemptedVersion == version) return;
            building = true;
            attemptedVersion = version;
            ready = false;
            buildDone = 0;
            buildTotal = store.size();
        }
        Thread t = new Thread(this::build, "tracear-build");
        t.setDaemon(true);
        t.start();
    }

    /** 目标库被清空/删除后，允许下一次 ensureBuilt 重建。 */
    void invalidate() {
        synchronized (lock) {
            attemptedVersion = -1;
            ready = false;
        }
    }

    private void build() {
        final long version = store.version();
        final int n = store.size();
        long newHandle = 0;
        final List<Integer> indices = new ArrayList<>(n);
        final List<Integer> widths = new ArrayList<>(n);
        final List<Integer> heights = new ArrayList<>(n);
        boolean ok = false;
        String error = "";
        try {
            newHandle = TracearNative.nativeCreate();
            if (newHandle == 0) throw new IllegalStateException("nativeCreate returned 0");
            TracearNative.nativeSetMaxTracked(newHandle, MAX_TRACKED);
            TracearNative.nativeSetMaxPerFrame(newHandle, MAX_PER_FRAME);

            int compiled = 0;
            for (int i = 0; i < n && !released; i++) {
                if (store.version() != version) {
                    error = "目标库在编译期间变化，稍后重试";
                    attemptedVersion = -1;
                    break;
                }
                File src = store.fileFor(i);
                if (src == null || !src.isFile()) {
                    buildDone = i + 1;
                    continue;
                }
                File cache = store.tracearCacheFile(src.getName(), MARKER_MAX_SIDE);
                byte[] blob = readFile(cache);
                if (blob == null) {
                    blob = compileTarget(i);
                    if (blob != null) writeFile(cache, blob);
                }
                if (blob != null && blob.length >= 20) {
                    int mi = TracearNative.nativeAddMarker(newHandle, blob, MARKER_PHYS_WIDTH);
                    if (mi >= 0) {
                        int[] size = TracearNative.nativeMarkerSize(newHandle, mi);
                        int mw = size != null && size.length == 2 ? size[0] : 0;
                        int mh = size != null && size.length == 2 ? size[1] : 0;
                        if (mw > 0 && mh > 0) {
                            indices.add(i);
                            widths.add(mw);
                            heights.add(mh);
                            compiled++;
                        }
                    }
                }
                buildDone = i + 1;
            }
            ok = compiled > 0 && store.version() == version && !released;
            if (!ok && error.isEmpty()) {
                error = n == 0 ? "目标库为空" : "没有可用的目标";
            }
            Log.d(TAG, "build done: " + compiled + "/" + n + " markers, ok=" + ok);
        } catch (Throwable t) {
            error = t.toString();
            Log.e(TAG, "build failed", t);
        }

        if (!ok) {
            if (newHandle != 0) {
                try {
                    TracearNative.nativeDestroy(newHandle);
                } catch (Throwable ignored) {
                }
            }
            synchronized (lock) {
                lastError = error;
                building = false;
                destroyLocked();
                ready = false;
                if (store.version() == version) attemptedVersion = version;
            }
            return;
        }

        int[] idx = new int[indices.size()];
        int[] ws = new int[indices.size()];
        int[] hs = new int[indices.size()];
        for (int i = 0; i < idx.length; i++) {
            idx[i] = indices.get(i);
            ws[i] = widths.get(i);
            hs[i] = heights.get(i);
        }
        synchronized (lock) {
            if (released) {
                try {
                    TracearNative.nativeDestroy(newHandle);
                } catch (Throwable ignored) {
                }
                building = false;
                return;
            }
            destroyLocked();
            handle = newHandle;
            storeIndices = idx;
            markerWidths = ws;
            markerHeights = hs;
            attemptedVersion = version;
            lastError = "";
            ready = true;
            building = false;
        }
        pruneCaches(version);
    }

    private void destroyLocked() {
        if (handle != 0) {
            try {
                TracearNative.nativeDestroy(handle);
            } catch (Throwable t) {
                Log.w(TAG, "destroy engine failed", t);
            }
            handle = 0;
        }
    }

    /** 解码 + 缩到 640 长边，再交给 Rust 编译。调用方在重建线程。 */
    private byte[] compileTarget(int index) {
        Bitmap bmp = store.loadTarget(index);
        if (bmp == null) return null;
        Bitmap scaled = bmp;
        try {
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            double scale = Math.min(1.0, MARKER_MAX_SIDE / (double) Math.max(w, h));
            int nw = Math.max(1, (int) Math.round(w * scale));
            int nh = Math.max(1, (int) Math.round(h * scale));
            if (nw != w || nh != h) {
                scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true);
            }
            int sw = scaled.getWidth();
            int sh = scaled.getHeight();
            int[] argb = new int[sw * sh];
            scaled.getPixels(argb, 0, sw, 0, 0, sw, sh);
            return TracearNative.nativeCompileArgb(argb, sw, sh);
        } catch (Throwable t) {
            Log.w(TAG, "compile target " + index + " failed", t);
            return null;
        } finally {
            if (scaled != bmp) scaled.recycle();
            bmp.recycle();
        }
    }

    /**
     * 逐帧检测/跟踪。引擎未就绪时返回 engineReady=false 的结果（调用方不要当丢失）。
     */
    ScanResult scan(ImageProxy image, int rotation, long tsMs) {
        final int w = image.getWidth();
        final int h = image.getHeight();
        if (!isReady()) {
            ScanResult sr = new ScanResult();
            sr.rawW = w;
            sr.rawH = h;
            sr.rotation = ((rotation % 360) + 360) % 360;
            sr.tsMs = tsMs;
            sr.total = store.size();
            return sr;
        }
        if (w <= 0 || h <= 0) return null;
        int need = w * h;
        ImageProxy.PlaneProxy plane = image.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        buf.rewind();
        int rowStride = plane.getRowStride();
        int minLen = rowStride * (h - 1) + w;
        boolean direct = buf.isDirect() && plane.getPixelStride() == 1
                && buf.limit() >= minLen;
        if (!loggedPath) {
            loggedPath = true;
            Log.d(TAG, "y-plane raw=" + w + "x" + h + " stride=" + plane.getRowStride()
                    + " pixStride=" + plane.getPixelStride() + " direct=" + direct);
        }

        long t0 = System.nanoTime();
        if (direct) {
            updateLuma(buf, need);
        } else {
            if (yBuf.length != need) yBuf = new byte[need];
            if (!fillY(plane, w, h, yBuf)) return null;
            updateLuma(yBuf, need);
        }
        int rot = ((rotation % 360) + 360) % 360;
        int rw = (rot == 90 || rot == 270) ? h : w;
        int rh = (rot == 90 || rot == 270) ? w : h;
        double scale = Math.min(1.0, FRAME_MAX_SIDE / (double) Math.max(rw, rh));
        int ow = Math.max(1, (int) Math.round(rw * scale));
        int oh = Math.max(1, (int) Math.round(rh * scale));
        long prepNs = System.nanoTime();

        double[] raw;
        try {
            synchronized (lock) {
                if (handle == 0 || !ready) {
                    ScanResult sr = new ScanResult();
                    sr.rawW = w;
                    sr.rawH = h;
                    sr.rotation = rot;
                    sr.tsMs = tsMs;
                    return sr;
                }
                long nativeStart = System.nanoTime();
                if (direct) {
                    raw = TracearNative.nativeProcessYBuffer(handle, buf,
                            rowStride, buf.limit(), w, h, ow, oh, rot, tsMs);
                } else {
                    raw = TracearNative.nativeProcessY(handle, yBuf, w, w, h, ow, oh, rot, tsMs);
                }
                long nativeNs = System.nanoTime() - nativeStart;
                if (raw == null) return null;
                return toResult(raw, ow, oh, w, h, rot, tsMs, prepNs - t0, nativeNs);
            }
        } catch (Throwable t) {
            Log.e(TAG, "process frame failed", t);
            lastError = t.toString();
            ready = false;
            return null;
        }
    }

    private ScanResult toResult(double[] raw, int frameW, int frameH,
                                int rawW, int rawH, int rotation,
                                long tsMs, long prepNs, long nativeNs) {
        ScanResult sr = new ScanResult();
        sr.engineReady = true;
        sr.frameW = frameW;
        sr.frameH = frameH;
        sr.rawW = rawW;
        sr.rawH = rawH;
        sr.rotation = rotation;
        sr.tsMs = tsMs;
        sr.total = store.size();
        sr.stats.prepMs = prepNs / 1e6f;
        sr.stats.nativeMs = nativeNs / 1e6f;

        int count = raw.length / TracearNative.RESULT_STRIDE;
        sr.scanned = count;
        int best = -1;
        double bestScore = -1;
        for (int i = 0; i < count; i++) {
            int base = i * TracearNative.RESULT_STRIDE;
            int status = (int) raw[base];
            if (status <= 0) continue;
            double score = status * 1e9 + raw[base + 12] * 1e6 + raw[base + 10];
            if (score > bestScore) {
                bestScore = score;
                best = i;
            }
        }
        if (best < 0) return sr;
        if (best >= markerWidths.length || best >= storeIndices.length) return sr;

        int base = best * TracearNative.RESULT_STRIDE;
        int status = (int) raw[base];
        int mw = markerWidths[best];
        int mh = markerHeights[best];
        double[] H = new double[9];
        System.arraycopy(raw, base + 1, H, 0, 9);
        System.arraycopy(projectCorners(H, mw, mh), 0, sr.result.corners, 0, 8);

        sr.status = status;
        sr.tracked = status == 2;
        sr.quality = (float) raw[base + 12];
        sr.result.ok = true;
        sr.result.inliers = (int) raw[base + 10];
        sr.result.matches = (int) raw[base + 11];
        sr.result.goodMatches = sr.result.inliers;
        sr.result.ncc = (float) raw[base + 12];
        sr.storeIdx = storeIndices[best];
        sr.targetW = mw;
        sr.targetH = mh;
        sr.targetAspect = mh > 0 ? mw / (float) mh : 0f;
        sr.poseValid = raw[base + 13] != 0.0;
        System.arraycopy(raw, base + 14, sr.poseQ, 0, 4);
        System.arraycopy(raw, base + 18, sr.poseT, 0, 3);
        System.arraycopy(raw, base + 21, sr.velocity, 0, 3);
        System.arraycopy(raw, base + 24, sr.angularVelocity, 0, 3);
        sr.posLagS = raw[base + 27];
        sr.rotLagS = raw[base + 28];
        System.arraycopy(raw, base + 29, sr.rawQ, 0, 4);
        System.arraycopy(raw, base + 33, sr.rawT, 0, 3);
        sr.focalRatio = raw[base + 36];
        return sr;
    }

    private static float[] projectCorners(double[] h, int mw, int mh) {
        float[] out = new float[8];
        double[] xs = {0, mw, mw, 0};
        double[] ys = {0, 0, mh, mh};
        for (int i = 0; i < 4; i++) {
            double x = xs[i], y = ys[i];
            double den = h[6] * x + h[7] * y + h[8];
            if (Math.abs(den) < 1e-9) den = 1e-9;
            out[i * 2] = (float) ((h[0] * x + h[1] * y + h[2]) / den);
            out[i * 2 + 1] = (float) ((h[3] * x + h[4] * y + h[5]) / den);
        }
        return out;
    }

    private boolean fillY(ImageProxy.PlaneProxy plane, int w, int h, byte[] out) {
        ByteBuffer buf = plane.getBuffer();
        buf.rewind();
        int rowStride = plane.getRowStride();
        int pixStride = plane.getPixelStride();
        int lineLen = w * pixStride;
        int limit = buf.limit();
        if (pixStride == 1 && rowStride == w && limit >= w * h) {
            buf.get(out, 0, w * h);
            return true;
        }
        for (int r = 0; r < h; r++) {
            int pos = r * rowStride;
            if (pos + lineLen > limit) {
                Arrays.fill(out, r * w, w * h, (byte) 0);
                break;
            }
            if (pixStride == 1) {
                buf.position(pos);
                buf.get(out, r * w, w);
            } else {
                for (int c = 0; c < w; c++) {
                    out[r * w + c] = buf.get(pos + c * pixStride);
                }
            }
        }
        return true;
    }

    private void updateLuma(byte[] y, int n) {
        long sum = 0;
        int cnt = 0;
        for (int i = 0; i < n; i += 16) {
            sum += y[i] & 0xFF;
            cnt++;
        }
        sceneLuma = cnt > 0 ? (float) sum / cnt : 0f;
    }

    private void updateLuma(ByteBuffer buf, int n) {
        int limit = Math.min(n, buf.limit());
        long sum = 0;
        int cnt = 0;
        for (int i = 0; i < limit; i += 16) {
            sum += buf.get(i) & 0xFF;
            cnt++;
        }
        sceneLuma = cnt > 0 ? (float) sum / cnt : 0f;
    }

    void resetTracking() {
        synchronized (lock) {
            if (handle != 0) {
                try {
                    TracearNative.nativeReset(handle);
                } catch (Throwable t) {
                    Log.w(TAG, "reset failed", t);
                }
            }
        }
    }

    void release() {
        released = true;
        ready = false;
        synchronized (lock) {
            destroyLocked();
            storeIndices = new int[0];
            markerWidths = new int[0];
            markerHeights = new int[0];
        }
    }

    // ---------------- 缓存文件 ----------------

    private static byte[] readFile(File f) {
        if (f == null || !f.isFile()) return null;
        long len = f.length();
        if (len <= 0 || len > 64L * 1024 * 1024) return null;
        try (InputStream in = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream((int) len)) {
            byte[] tmp = new byte[16 * 1024];
            int n;
            while ((n = in.read(tmp)) > 0) out.write(tmp, 0, n);
            return out.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeFile(File f, byte[] data) {
        if (f == null || data == null) return;
        File dir = f.getParentFile();
        if (dir != null && !dir.exists()) dir.mkdirs();
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.flush();
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(f)) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            if (!tmp.renameTo(f)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    private void pruneCaches(long version) {
        if (store.version() != version) return;
        File dir = store.tracearCacheDir();
        String[] files = dir.list();
        if (files == null) return;
        Set<String> keep = new HashSet<>();
        int n = store.size();
        for (int i = 0; i < n; i++) {
            File src = store.fileFor(i);
            if (src != null) {
                keep.add(store.tracearCacheFile(src.getName(), MARKER_MAX_SIDE).getName());
            }
        }
        for (String f : files) {
            if (!keep.contains(f)) {
                //noinspection ResultOfMethodCallIgnored
                new File(dir, f).delete();
            }
        }
    }
}
