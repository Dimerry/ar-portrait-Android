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
 * <p>把 {@link TargetStore} 里的每张目标照片编译成 TraceAR 的 {@code .tracear} 标记
 * （编译结果缓存到 {@code files/targets/.tracear/}），然后逐帧把相机 Y 平面交给
 * Rust 核心做「检测 ↔ 亚像素跟踪」。输出直接适配成现有的
 * {@link FeatureMatcher.ScanResult}，因此 MainActivity 的叠加、平滑、陀螺仪预测
 * 都不需要改。</p>
 *
 * <p>构建和扫描分线程：目标库变化时后台重建一套新引擎，构建期间
 * {@link #isReady()} 为 false，分析器自动退回 OpenCV；新引擎就绪后原子替换。</p>
 */
final class TracearScanner {

    private static final String TAG = "TracearScanner";
    /** 编译标记时的长边。TraceAR 网页版默认 512，这里留一点余量给远距离目标。 */
    private static final int MARKER_MAX_SIDE = 640;
    /** 运行时输出帧长边；和现有识别内核的 hi 帧 960 对齐，叠加坐标精度不变。 */
    private static final int FRAME_MAX_SIDE = 960;
    /** 丢失后每帧最多尝试几个目标（TraceAR 多目标检测预算）。 */
    private static final int MAX_PER_FRAME = 4;
    /** 同时只跟踪一个目标：和产品「一张照片播放一段视频」的语义一致。 */
    private static final int MAX_TRACKED = 1;

    private final TargetStore store;
    private final Object lock = new Object();

    private long handle;
    /** native marker index -> TargetStore index，逐项平行。 */
    private int[] storeIndices = new int[0];
    private int[] markerWidths = new int[0];
    private int[] markerHeights = new int[0];

    private long builtVersion = -1;
    private volatile long attemptedVersion = -1;
    private volatile boolean ready;
    private volatile boolean building;
    private volatile boolean enabled;
    private volatile boolean released;
    private volatile String lastError = "";

    private byte[] yBuf = new byte[0];
    private volatile float sceneLuma;

    TracearScanner(TargetStore store) {
        this.store = store;
    }

    static boolean available() {
        return TracearNative.available();
    }

    void setEnabled(boolean on) {
        this.enabled = on;
        // 构建不在设置开关时启动：等真正进扫描模式、分析器第一次调 ensureBuilt 再开始，
        // 避免拍照模式下也去解码/编译整库。上次失败（瞬时 OOM/native 异常）则允许重试。
        if (on && !ready && !building && store.size() > 0) attemptedVersion = -1;
    }

    boolean enabled() {
        return enabled && TracearNative.available() && !released;
    }

    boolean isReady() {
        return ready && !released;
    }

    boolean hasTargets() {
        return isReady() && markerWidths.length > 0;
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

    /**
     * 目标库版本变化时启动一次后台重建。分析线程每帧调用；只有真的需要
     * 重建且当前没有构建任务时才会起线程，开销是一次 volatile 读。
     */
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
            ready = false;          // 构建期间退回 OpenCV，避免用旧索引
        }
        Thread t = new Thread(this::build, "tracear-build");
        t.setDaemon(true);
        t.start();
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
                if (src == null || !src.isFile()) continue;
                File cache = store.tracearCacheFile(src.getName(), MARKER_MAX_SIDE);
                byte[] blob = readFile(cache);
                if (blob == null) {
                    blob = compileTarget(i);
                    if (blob != null) writeFile(cache, blob);
                }
                if (blob == null || blob.length < 20) continue;
                int mi = TracearNative.nativeAddMarker(newHandle, blob, 1.0);
                if (mi < 0) continue;
                int[] size = TracearNative.nativeMarkerSize(newHandle, mi);
                int mw = size != null && size.length == 2 ? size[0] : 0;
                int mh = size != null && size.length == 2 ? size[1] : 0;
                if (mw <= 0 || mh <= 0) continue;
                indices.add(i);
                widths.add(mw);
                heights.add(mh);
                compiled++;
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
                // 旧引擎的索引可能已经过期（目标增删），不再使用；
                // 目标库版本变化或下次 onResume 时再重建
                destroyLocked();
                ready = false;
                builtVersion = -1;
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
                // 构建期间页面退出：新引擎直接销毁，不要把它换进来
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
            builtVersion = version;
            attemptedVersion = version;
            lastError = "";
            ready = true;
            building = false;
        }
        pruneCaches(version);
    }

    /** 删掉旧编译参数/已删除目标留下的 .tracear，只保留当前库、当前参数的缓存。 */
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
        Bitmap bmp = store.loadForMatcher(index);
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
     * 逐帧检测/跟踪。返回 null 表示「本帧不该走 TraceAR」（未启用/未就绪），
     * 调用方应回退 OpenCV；返回非 null 时即使没命中也要上抛，供丢失计数使用。
     */
    FeatureMatcher.ScanResult scan(ImageProxy image, int rotation, long tsMs) {
        if (!enabled() || !isReady()) return null;
        final int w = image.getWidth();
        final int h = image.getHeight();
        if (w <= 0 || h <= 0) return null;
        int need = w * h;
        if (yBuf.length != need) yBuf = new byte[need];

        long t0 = System.nanoTime();
        if (!fillY(image.getPlanes()[0], w, h, yBuf)) return null;
        updateLuma(yBuf, need);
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
                if (handle == 0 || !ready) return null;
                long nativeStart = System.nanoTime();
                raw = TracearNative.nativeProcessY(handle, yBuf, w, w, h, ow, oh, rot, tsMs);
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

    private FeatureMatcher.ScanResult toResult(double[] raw, int frameW, int frameH,
                                               int rawW, int rawH, int rotation,
                                               long tsMs, long prepNs, long nativeNs) {
        FeatureMatcher.ScanResult sr = new FeatureMatcher.ScanResult();
        sr.frameW = frameW;
        sr.frameH = frameH;
        sr.rawW = rawW;
        sr.rawH = rawH;
        sr.rotation = rotation;
        sr.tsMs = tsMs;
        sr.total = store.size();
        sr.scanned = markerCount();
        sr.stats.prepMs = prepNs / 1e6;
        sr.stats.matchMs = nativeNs / 1e6;

        int count = raw.length / TracearNative.RESULT_STRIDE;
        sr.scanned = count;
        int best = -1;
        double bestScore = -1;
        for (int i = 0; i < count; i++) {
            int base = i * TracearNative.RESULT_STRIDE;
            int status = (int) raw[base];
            if (status <= 0) continue;
            double nGood = raw[base + 10];
            double quality = raw[base + 12];
            double score = status * 1e9 + quality * 1e6 + nGood;
            if (score > bestScore) {
                bestScore = score;
                best = i;
            }
        }
        if (best < 0) return sr;
        if (best >= markerWidths.length || best >= storeIndices.length) return sr;
        int base = best * TracearNative.RESULT_STRIDE;
        int status = (int) raw[base];
        double[] H = new double[9];
        System.arraycopy(raw, base + 1, H, 0, 9);
        int mw = markerWidths[best];
        int mh = markerHeights[best];
        sr.result.ok = true;
        System.arraycopy(projectCorners(H, mw, mh), 0, sr.result.corners, 0, 8);
        sr.result.inliers = (int) raw[base + 10];
        sr.result.goodMatches = sr.result.inliers;
        sr.result.ncc = (float) raw[base + 12];
        sr.result.refine = TemplateRefiner.UNCHANGED;
        sr.storeIdx = storeIndices[best];
        sr.targetAspect = mh > 0 ? mw / (float) mh : 0f;
        sr.tracked = status == 2;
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

    /**
     * 把 ImageProxy 的 Y 平面整理成紧凑的 w*h 灰度缓冲。绝大多数机型
     * pixelStride=1、rowStride=width，一次 memcpy；有行尾 padding 时逐行拷。
     */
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
}
