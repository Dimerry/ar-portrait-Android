package com.dimerry.artrack;

import android.util.Log;

import androidx.annotation.NonNull;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;

import org.opencv.core.CvType;
import org.opencv.core.Mat;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * CameraX 分析器：把相机帧变成灰度 Mat，剩下的判断全交给 core 里的
 * {@link TrackerEngine}（跟踪/全扫描分相、空闲降频、多目标匹配）。
 */
public class TrackerAnalyzer implements ImageAnalysis.Analyzer {

    private static final String TAG = "TrackerAnalyzer";

    public interface Listener {
        void onTrack(FeatureMatcher.ScanResult sr);
    }

    private final TrackerEngine engine;
    private final FeatureMatcher matcher;
    /** 可选：TraceAR Rust 引擎；为空/未就绪时自动走 OpenCV 老链路。 */
    private final TracearScanner tracear;
    private final Listener listener;

    /** 当前锁定的目标（由 UI 线程更新），-1 表示全库扫描 */
    private volatile int preferred = -1;
    /** 相机归一化焦距（fx/宽），用于把单应约束成 6 自由度平面位姿 */
    private volatile double focalNorm = 0;

    private Mat grayFull = new Mat();
    private byte[] yBuf = new byte[0];

    /** 当前画面的平均亮度（0~255，抽样自 Y 平面），用来把叠加视频的亮度对齐实景 */
    private volatile float sceneLuma = 0;
    private int frameCount = 0;
    private volatile boolean stopped = false;
    private volatile boolean paused = false;

    public TrackerAnalyzer(TrackerEngine engine, Listener listener) {
        this(engine, null, listener);
    }

    public TrackerAnalyzer(TrackerEngine engine, TracearScanner tracear, Listener listener) {
        this.engine = engine;
        this.matcher = engine.matcher();
        this.tracear = tracear;
        this.listener = listener;
    }

    public void setPreferred(int storeIdx) {
        this.preferred = storeIdx;
    }

    public float getSceneLuma() {
        // TraceAR 路径不建 Mat，亮度直接取 Y 平面抽样
        if (tracear != null && tracear.enabled() && tracear.isReady()) return tracear.sceneLuma();
        return sceneLuma;
    }

    public void setFocalNorm(double norm) {
        this.focalNorm = norm > 0 ? norm : 0;
    }

    public void stop() {
        this.stopped = true;
    }

    /** 冻结识别（拍照/录像瞬间）；滤镜预览画面不受影响，照常出帧 */
    public void setPaused(boolean p) {
        this.paused = p;
        if (p) {
            engine.resetTrack();
            if (tracear != null) tracear.resetTracking();
        }
    }

    @Override
    public void analyze(@NonNull ImageProxy image) {
        if (stopped) {
            image.close();
            return;
        }
        long t0 = System.currentTimeMillis();
        try {
            if (paused) {
                return;                                  // 不识别：这一帧直接丢
            }
            long tsMs = CameraClock.toElapsedMs(image.getImageInfo().getTimestamp());
            int rotation = image.getImageInfo().getRotationDegrees();
            if (tracear != null && tracear.enabled()) {
                tracear.ensureBuilt();
                if (tracear.isReady()) {
                    FeatureMatcher.ScanResult sr = tracear.scan(image, rotation, tsMs);
                    if (sr != null) {
                        sr.latencyMs = System.currentTimeMillis() - t0;
                        if (frameCount++ % 60 == 0) {
                            Log.d(TAG, "tracear frame " + sr.frameW + "x" + sr.frameH
                                    + " rot=" + rotation + " hit=" + sr.storeIdx
                                    + " tracked=" + sr.tracked
                                    + " inliers=" + sr.result.inliers
                                    + " ncc=" + sr.result.ncc
                                    + " markers=" + tracear.markerCount()
                                    + " " + (System.currentTimeMillis() - t0) + "ms");
                        }
                        listener.onTrack(sr);
                        return;
                    }
                }
            }
            if (!matcher.hasTarget()) {
                listener.onTrack(new FeatureMatcher.ScanResult());
                return;
            }
            if (focalNorm > 0) engine.setFocalPxRaw(focalNorm * image.getWidth());
            if (!engine.shouldScan(preferred, tsMs)) {
                return;                                  // 空闲降频：本帧直接丢
            }
            if (!fillGray(image, grayFull)) {
                listener.onTrack(new FeatureMatcher.ScanResult());
                return;
            }
            int budget = engine.searchBudget(preferred, tsMs);
            FeatureMatcher.ScanResult sr = engine.process(grayFull, rotation, tsMs, preferred, budget);
            sr.latencyMs = System.currentTimeMillis() - t0;
            if (frameCount++ % 60 == 0) {
                Log.d(TAG, "frame " + sr.frameW + "x" + sr.frameH + " rot=" + rotation
                        + " hit=" + sr.storeIdx + " tracked=" + sr.tracked
                        + " inliers=" + sr.result.inliers + " ncc=" + sr.result.ncc
                        + " " + (System.currentTimeMillis() - t0) + "ms");
            }
            listener.onTrack(sr);
        } catch (Throwable t) {
            Log.e(TAG, "analyze error", t);
        } finally {
            image.close();
        }
    }

    /**
     * 把 ImageProxy 的 Y 平面拷进 CV_8UC1 Mat。
     *
     * <p>原来逐行 {@code Mat.put}，960 行就是 960 次 JNI，光是这一项在低端机上就能吃掉
     * 好几毫秒；这里先拷进一个复用 byte[]，最后一次 put。</p>
     */
    private boolean fillGray(ImageProxy image, Mat dst) {
        ImageProxy.PlaneProxy plane = image.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        buf.rewind();

        int w = image.getWidth();
        int h = image.getHeight();
        int rowStride = plane.getRowStride();
        int pixStride = plane.getPixelStride();
        int lineLen = w * pixStride;
        int limit = buf.limit();
        int need = w * h;
        if (yBuf.length != need) yBuf = new byte[need];

        if (pixStride == 1 && rowStride == w && limit >= need) {
            // 绝大多数机型的 Y 平面是连续紧凑的：一次读完
            buf.get(yBuf, 0, need);
        } else {
            for (int r = 0; r < h; r++) {
                int pos = r * rowStride;
                if (pos + lineLen > limit) {
                    // 缓冲区不完整：剩余行清零，避免残留上一帧像素导致误识别
                    Arrays.fill(yBuf, r * w, need, (byte) 0);
                    break;
                }
                if (pixStride == 1) {
                    buf.position(pos);
                    buf.get(yBuf, r * w, w);
                } else {
                    for (int c = 0; c < w; c++) {
                        yBuf[r * w + c] = buf.get(pos + c * pixStride);
                    }
                }
            }
        }
        dst.create(h, w, CvType.CV_8UC1);
        dst.put(0, 0, yBuf);
        // 每 16 个像素采一个：够稳，又几乎不花时间
        long sum = 0;
        int cnt = 0;
        for (int i = 0; i < need; i += 16) {
            sum += yBuf[i] & 0xFF;
            cnt++;
        }
        sceneLuma = cnt > 0 ? (float) sum / cnt : 0f;
        return true;
    }

    public void release() {
        stopped = true;
        if (grayFull != null) grayFull.release();
        grayFull = null;
        engine.release();
    }
}