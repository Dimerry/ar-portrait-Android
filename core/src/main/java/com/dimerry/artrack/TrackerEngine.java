package com.dimerry.artrack;

import org.opencv.core.Mat;

/**
 * 追踪流水线的编排层：决定本帧走"跟踪"还是"全扫描"，据此只构建需要的那一路图像，
 * 并做空闲降频。
 *
 * <p>Android 侧只负责把相机帧变成灰度 Mat 并读出采集时间戳；bench 侧直接喂合成帧。
 * 两条路跑的是同一份代码，参数调整才有可比性。</p>
 */
public final class TrackerEngine {

    private final TrackParams p;
    private final FeatureMatcher matcher;

    private Mat scratchHi = new Mat();
    private Mat scratchLo = new Mat();
    private Mat rotHi = new Mat();
    private Mat rotLo = new Mat();

    /** 原始分析帧的像素焦距（上层按相机内参照算好）；0 = 未知，跳过位姿约束 */
    private volatile double focalPxRaw = 0;

    private long lastHitMs = -1;
    private long lastScanMs = -1;
    private long startMs = -1;
    /** 认出小目标后保持"远距离模式"到这个时刻 */
    private long deepUntilMs = -1;

    public TrackerEngine(TrackParams params, FeatureMatcher matcher) {
        this.p = params == null ? new TrackParams() : params;
        this.matcher = matcher;
    }

    public FeatureMatcher matcher() {
        return matcher;
    }

    /** 原始分析帧（未缩放、未旋转）的像素焦距 */
    public void setFocalPxRaw(double fx) {
        focalPxRaw = fx > 0 ? fx : 0;
    }

    /**
     * 空闲降频：长时间没命中时把扫描间隔拉长，命中或锁定状态下不限制。
     *
     * @param nowMs 当前时刻（与采集时间戳同基准）
     */
    public boolean shouldScan(int preferredStoreIdx, long nowMs) {
        if (p.idleAfterMs <= 0 || preferredStoreIdx >= 0) return true;
        // 整库还没扫完一圈就全速扫：110 张的库按 10fps 降频要两秒才认完，体感就是"卡"
        if (matcher != null && !matcher.sweepDone()) return true;
        if (startMs < 0) startMs = nowMs;
        // 从"最近一次命中"起算；一直没命中就从启动时刻起算，否则永远不会降频
        long ref = lastHitMs >= 0 ? lastHitMs : startMs;
        if (nowMs - ref < p.idleAfterMs) return true;
        if (lastScanMs < 0) return true;
        return nowMs - lastScanMs >= Math.max(0, p.idleIntervalMs);
    }

    /**
     * 全库扫描时每帧比几个目标。
     *
     * <p>库大（上百张）时光靠"每帧两个"轮完整库要几十帧，用户体感就是"怎么半天认不出来"。
     * 反正每帧的 ORB 检测是固定开销，多比两三个目标的边际成本很小（合并成一次近邻搜索），
     * 所以没锁定时一帧比 4 个、找了半秒还没命中就提到 6 个，整库一圈从 55 帧降到 18 帧。</p>
     */
    public int searchBudget(int preferredStoreIdx, long nowMs) {
        if (preferredStoreIdx >= 0) return 2;
        long ref = lastHitMs >= 0 ? lastHitMs : (startMs >= 0 ? startMs : nowMs);
        return nowMs - ref >= 400 ? 6 : 4;
    }

    /**
     * @param fullGray 全尺寸灰度帧（未旋转）
     * @param rotation 旋到显示方向的角度（0/90/180/270）
     * @param tsMs     采集时刻
     */
    public FeatureMatcher.ScanResult process(Mat fullGray, int rotation, long tsMs,
                                             int preferredStoreIdx, int budget) {
        long t0 = System.nanoTime();
        lastScanMs = tsMs;
        int rawW = fullGray.cols(), rawH = fullGray.rows();

        FeatureMatcher.ScanResult sr;
        boolean tracking = matcher.willTrack(preferredStoreIdx);
        Mat hiScaled = FramePrep.scaleTo(fullGray, p.hiLongSide, scratchHi);
        Mat hi = FramePrep.rotate(hiScaled, rotation, rotHi);
        long tPrep = System.nanoTime();
        // 单应约束要的是 hi 帧的像素焦距：缩放是各向同性的，乘上缩放比即可
        if (focalPxRaw > 0) {
            double s = Math.max(hi.cols(), hi.rows()) / (double) Math.max(1, Math.max(rawW, rawH));
            matcher.setFocalPx(focalPxRaw * s);
        }

        if (tracking) {
            // 跟踪态平时只需要高分辨率那一路；逢"校验帧"才顺带建一张低清匹配帧，
            // 用来对锁定目标做一次 ORB 复核（纠正光流的慢性漂移）
            Mat lo = null;
            if (matcher.wantsLowRes()) {
                Mat loScaled = FramePrep.scaleTo(hiScaled, p.matchLongSide, scratchLo);
                lo = loScaled == hiScaled ? hi : FramePrep.rotate(loScaled, rotation, rotLo);
            }
            sr = matcher.scan(lo, hi, preferredStoreIdx, budget, tsMs);
        } else {
            // 长时间没命中说明目标可能离得远：抬高匹配分辨率，别让 640 那一路把小目标抹掉
            boolean deep = preferredStoreIdx < 0
                    && (searchingSince(tsMs) || tsMs < deepUntilMs);
            int side = p.matchLongSide;
            if (deep && p.matchLongSideSearch > side) side = p.matchLongSideSearch;
            Mat loScaled = FramePrep.scaleTo(hiScaled, side, scratchLo);
            Mat lo = loScaled == hiScaled ? hi : FramePrep.rotate(loScaled, rotation, rotLo);
            sr = matcher.scan(lo, hi, preferredStoreIdx, budget, tsMs, deep);
        }

        sr.stats.prepMs = (tPrep - t0) / 1e6;
        if (sr.result != null && sr.result.ok && sr.frameW > 0 && sr.result.corners.length >= 4) {
            float[] c = sr.result.corners;
            double w = Math.hypot(c[2] - c[0], c[3] - c[1]) / sr.frameW;
            if (w < p.smallTargetFrac) deepUntilMs = tsMs + Math.max(0, p.smallHoldMs);
        }
        sr.rawW = rawW;
        sr.rawH = rawH;
        sr.rotation = rotation;
        if (sr.storeIdx >= 0 && sr.result != null && sr.result.ok) lastHitMs = tsMs;
        return sr;
    }

    /** 是否已经"找了一阵子还没找到"——用来决定要不要抬匹配分辨率 */
    private boolean searchingSince(long nowMs) {
        if (startMs < 0) startMs = nowMs;
        long ref = lastHitMs >= 0 ? lastHitMs : startMs;
        return nowMs - ref >= Math.max(0, p.searchHiAfterMs);
    }

    /** 录像等场景暂停时清掉跟踪状态，避免恢复后接上一段过期位姿 */
    public void resetTrack() {
        matcher.clearTracking();
    }

    public void release() {
        scratchHi.release();
        scratchLo.release();
        rotHi.release();
        rotLo.release();
    }
}