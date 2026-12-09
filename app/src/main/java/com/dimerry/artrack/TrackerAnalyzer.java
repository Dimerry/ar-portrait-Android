package com.dimerry.artrack;

import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;

import java.util.List;

/**
 * CameraX 分析器：把 Y 平面和传感器时间戳直接交给 {@link TracearScanner}。
 *
 * <p>这里不再做 YUV→Mat、ORB 检测、LK 光流或单应计算；所有视觉与位姿都在 Rust
 * 核心里完成。分析器只负责「一帧进、一帧结果出」。</p>
 */
public class TrackerAnalyzer implements ImageAnalysis.Analyzer {

    private static final String TAG = "TrackerAnalyzer";

    public interface Listener {
        void onTrack(List<TracearScanner.ScanResult> results);
    }

    private final TracearScanner scanner;
    private final Listener listener;

    private int frameCount = 0;
    private volatile boolean stopped = false;
    private volatile boolean paused = false;

    public TrackerAnalyzer(TracearScanner scanner, Listener listener) {
        this.scanner = scanner;
        this.listener = listener;
    }

    public float getSceneLuma() {
        return scanner.sceneLuma();
    }

    public void stop() {
        stopped = true;
    }

    /** 冻结识别（拍照/录像瞬间）；恢复后从全新的跟踪状态开始。 */
    public void setPaused(boolean p) {
        paused = p;
        if (p) scanner.resetTracking();
    }

    @Override
    public void analyze(@NonNull ImageProxy image) {
        if (stopped) {
            image.close();
            return;
        }
        long t0 = System.currentTimeMillis();
        try {
            if (paused) return;
            scanner.ensureBuilt();
            long tsMs = CameraClock.toElapsedMs(image.getImageInfo().getTimestamp());
            int rotation = image.getImageInfo().getRotationDegrees();
            long poseMs = SystemClock.elapsedRealtime();
            List<TracearScanner.ScanResult> results = scanner.scan(image, rotation, tsMs);
            // 空结果也必须交付：上层靠「这一帧什么都没找到」来隐藏叠加视频、清理槽位。
            // 之前这里直接 return，目标移出取景器后上层永远收不到“丢失”，视频就一直挂着。
            if (results == null) results = java.util.Collections.emptyList();
            for (TracearScanner.ScanResult sr : results) {
                sr.poseMs = poseMs;
                sr.latencyMs = System.currentTimeMillis() - t0;
            }
            if (frameCount++ % 60 == 0 && !results.isEmpty()) {
                TracearScanner.ScanResult sr = results.get(0);
                int hits = 0;
                for (TracearScanner.ScanResult r : results) {
                    if (r.engineReady && r.storeIdx >= 0 && r.poseValid) hits++;
                }
                Log.d(TAG, "tracear frame " + sr.frameW + "x" + sr.frameH
                        + " raw=" + sr.rawW + "x" + sr.rawH
                        + " rot=" + rotation + " ready=" + sr.engineReady
                        + " hits=" + hits + "/" + results.size()
                        + " markers=" + scanner.markerCount()
                        + " native=" + sr.stats.nativeMs
                        + " total=" + (System.currentTimeMillis() - t0) + "ms");
            }
            listener.onTrack(results);
        } catch (Throwable t) {
            Log.e(TAG, "analyze error", t);
        } finally {
            image.close();
        }
    }

    public void release() {
        stopped = true;
    }
}
