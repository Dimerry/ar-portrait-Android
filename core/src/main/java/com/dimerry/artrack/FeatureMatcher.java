package com.dimerry.artrack;

import org.opencv.calib3d.Calib3d;
import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.MatOfByte;
import org.opencv.core.MatOfDouble;
import org.opencv.core.MatOfFloat;
import org.opencv.core.MatOfKeyPoint;
import org.opencv.core.MatOfPoint2f;
import org.opencv.core.MatOfPoint3f;
import org.opencv.core.Point;
import org.opencv.core.Point3;
import org.opencv.core.Rect;
import org.opencv.core.Scalar;
import org.opencv.core.Size;
import org.opencv.core.TermCriteria;
import org.opencv.core.KeyPoint;
import org.opencv.features2d.ORB;
import org.opencv.imgproc.Imgproc;
import org.opencv.video.Video;

import java.util.ArrayList;
import java.util.List;

/**
 * 多目标特征识别 + 锁定后的光流跟踪。
 *
 * <p>识别：每帧只提一次特征，再与候选目标匹配。匹配用 {@code Core.batchDistance}
 * 一次算出 K=2 的近邻，比 {@code BFMatcher.knnMatch} 快一点，更重要的是不再为每个
 * 描述子分配一个 MAT 对象；多个候选目标还会拼成一张描述子矩阵，把 N 次匹配压成 1 次。</p>
 *
 * <p>跟踪：锁定后每帧只跑 ROI 上的 LK 光流 + 一次单应，再按模板相关系数做校验
 * （跟丢/跟到相似纹理）。ECC 对齐实测无收益已删除，只保留 computeECC 作相关评分。</p>
 */
public class FeatureMatcher {

    private static final String TAG = "FeatureMatcher";

    /** 只读空掩膜：多个 Builder 线程共用 */
    private static final Mat EMPTY_MASK = new Mat();

    /** 一次匹配的结果 */
    public static class Result {
        /** 目标四角在分析帧坐标系中的位置，顺序 TL, TR, BR, BL */
        public final float[] corners = new float[8];
        public boolean ok;
        public int goodMatches;
        public int inliers;
        /** 与模板的相关系数，<0 表示本帧没算 */
        public float ncc = -1f;
        /** 用了哪种角点精化（TemplateRefiner 常量） */
        public int refine = TemplateRefiner.UNCHANGED;
        /** 内点点对（目标图坐标 / 帧坐标），仅供初始化光流跟踪使用 */
        Point[] objPts;
        Point[] imgPts;
    }

    /** 分阶段耗时，bench 与 HUD 共用 */
    public static class Stats {
        public double orbMs;
        public double matchMs;
        public double trackMs;
        public double alignMs;
        public double refineMs;
        /** 取帧（缩放/旋转）耗时 */
        public double prepMs;

        public void reset() {
            orbMs = matchMs = trackMs = alignMs = refineMs = prepMs = 0;
        }
    }

    /** 一次扫描的汇总结果 */
    public static class ScanResult {
        public Result result = new Result();
        /** 命中的目标在 TargetStore 中的索引；-1 表示本帧没认出来 */
        public int storeIdx = -1;
        /**
         * 命中目标在显示方向上的真实宽高比（w/h）。叠加视频与照片比例不一致时要居中裁切，
         * 裁多少只能按这个常数算 —— 用投影后四边形的边长算会随斜视角度漂，视频看起来就像被裁掉。
         */
        public float targetAspect = 0f;
        /** 本帧实际参与匹配的目标数 */
        public int scanned = 0;
        /** 库内目标总数 */
        public int total = 0;
        /** true 表示本帧走的是光流跟踪（未做 ORB 检测与匹配） */
        public boolean tracked = false;
        /** 输出坐标系的尺寸（高分辨率帧优先） */
        public int frameW = 0;
        public int frameH = 0;
        /** 未旋转分析帧的尺寸，陀螺仪预测要用它构造内参 */
        public int rawW = 0;
        public int rawH = 0;
        /** 旋到显示方向的角度 */
        public int rotation = 0;
        /** 采集时刻（毫秒，与 SystemClock.elapsedRealtime 同基准） */
        public long tsMs = 0;
        /** 分析回调到达时刻（elapsedRealtime，调用方填），用于拆分管线各段延迟 */
        public long arriveMs = 0;
        /** 从进 analyze 到出结果的墙钟耗时（毫秒） */
        public long latencyMs = 0;
        public Stats stats = new Stats();
    }

    /** 记录命中目标：索引 + 显示方向宽高比（叠加视频的裁切要用） */
    private static void setHit(ScanResult sr, Target t) {
        if (sr == null || t == null) return;
        sr.storeIdx = t.storeIdx;
        sr.targetAspect = t.h > 0 ? t.w / (float) t.h : 0f;
    }

    /** 库里的一个目标模板 */
    static final class Target {
        int storeIdx;
        String name;
        /** 细尺度描述子（8 层金字塔）：近处目标用，定位准 */
        Mat desc;
        List<Point> pts = new ArrayList<>();
        /** 深金字塔描述子（12 层）：远处小目标用，靠粗尺度层捞回可辨识的特征 */
        Mat descDeep;
        List<Point> ptsDeep = new ArrayList<>();
        /** 模板像素尺寸（角点坐标系） */
        int w = 1, h = 1;
        /** 模板灰度小图，用于模板相关评分（computeECC） */
        Mat tpl;
        int tplW = 1, tplH = 1;
    }

    private final TrackParams p;
    private final ORB targetOrb;
    /** 深金字塔版本：只给"远距离搜索"用 */
    private final ORB targetOrbDeep;
    private final ORB frameOrb;

    private final List<Target> targets = new ArrayList<>();
    /** 整库轮转游标，只由库轮转推进 */
    private int libCursor = 0;
    /**
     * 自上次命中以来已经比过的目标数。达到库容量就说明"整库扫过一圈了"，
     * 引擎才允许进入省电的降频扫描（否则 110 张的库要 2 秒才扫完，体感就是"卡"）。
     */
    private int sweepScanned = 0;

    // ======================= 最近命中（MRU） =======================

    /**
     * 最近识别成功的目标，最近的排前面。
     *
     * <p>库里有 110 个目标、每帧预算只有两个时，整库轮转一圈要 50 多帧；
     * 而实际使用中"刚才认出来的那张"被反复对准的概率最高。这里让最近命中的目标
     * 每帧都占一个名额，命中过的目标下一帧就能直接确认，整库只有当最近这些都不匹配时
     * 才继续轮转。</p>
     */
    private static final int RECENT_MAX = 8;
    private final int[] recentIdx = new int[RECENT_MAX];
    private int recentN = 0;
    private double lastAlignMs = 0;
    private double lastRefineMs = 0;

    // ======================= 光流跟踪状态 =======================

    private int trackIdx = -1;
    private Mat prevGray;
    /** 是否已经处在跟踪态（用于内点数迟滞；seed 后必须用严格阈值重新进入） */
    private boolean inTrack;
    private MatOfPoint2f prevPts;
    /** 跟踪点由低清坐标撒到高分辨率帧时的倍率 */
    private float trackScale = 1f;
    /** 与 prevPts 一一对应的目标图坐标（固定不变，每帧重算单应以抑制漂移） */
    private Point[] trackObjPts;
    private int trackFrames = 0;
    private int trackMiss = 0;
    /** 连续低相关帧数，用于自适应重播种 */
    private int lowScoreStreak = 0;
    private boolean resetTrackFlag = false;

    // ======================= 复用缓冲 =======================

    private final Mat emptyMask = new Mat();
    private final Mat distMat = new Mat();
    private final Mat nidxMat = new Mat();
    private Mat mergedDesc = new Mat();
    private int[] rowTarget = new int[0];
    private int[] rowBase = new int[0];
    private int[] pairIdx = new int[0];
    private int[] pairDist = new int[0];
    private final Mat backWarp = new Mat();

    public FeatureMatcher(TrackParams params) {
        this.p = params == null ? new TrackParams() : params;
        this.targetOrb = ORB.create(p.targetFeatures, 1.2f, Math.max(1, p.targetLevels), 31, 0, 2,
                ORB.HARRIS_SCORE, 31, 20);
        this.targetOrbDeep = ORB.create(p.targetFeatures, 1.2f,
                Math.max(p.targetLevels, p.targetLevelsDeep), 31, 0, 2,
                ORB.HARRIS_SCORE, 31, 20);
        this.frameOrb = ORB.create(p.frameFeatures, 1.2f, 8, 31, 0, 2,
                ORB.HARRIS_SCORE, 31, 20);
    }

    public TrackParams params() {
        return p;
    }

    // ======================= 目标库 =======================

    // ---------------- 最近命中（MRU） ----------------

    /**
     * 恢复"最近命中"顺序（进程重启后由持久化的记录回填）。
     *
     * @param storeIdxs 最近命中过的目标下标，最近的在前；无效值会被忽略
     */
    public synchronized void setRecent(int[] storeIdxs) {
        recentN = 0;
        if (storeIdxs == null) return;
        for (int idx : storeIdxs) {
            if (recentN >= RECENT_MAX) break;
            if (idx < 0 || findTarget(idx) == null) continue;
            boolean dup = false;
            for (int i = 0; i < recentN; i++) {
                if (recentIdx[i] == idx) {
                    dup = true;
                    break;
                }
            }
            if (!dup) recentIdx[recentN++] = idx;
        }
    }

    /** 记一次命中：把目标提到最前 */
    public synchronized void noteHit(int storeIdx) {
        if (storeIdx < 0) return;
        int pos = -1;
        for (int i = 0; i < recentN; i++) {
            if (recentIdx[i] == storeIdx) {
                pos = i;
                break;
            }
        }
        if (pos == 0) return;
        int from = pos < 0 ? recentN : pos;
        int start = Math.min(from, RECENT_MAX - 1);
        for (int i = start; i > 0; i--) recentIdx[i] = recentIdx[i - 1];
        recentIdx[0] = storeIdx;
        if (pos < 0 && recentN < RECENT_MAX) recentN++;
    }

    /** 自上次命中以来是否已经整库扫过一圈（引擎据此决定要不要降频省电） */
    public synchronized boolean sweepDone() {
        return targets.isEmpty() || sweepScanned >= targets.size();
    }

    // ======================= 相机内参 =======================

    /**
     * 当前高分辨率帧的像素焦距（fx=fy，主点按画面中心）。
     * 0 表示还没拿到内参：{@link TrackParams#planarPose} 的约束会自动跳过。
     */
    private volatile double focalPx = 0;

    /** 由引擎每帧按"原始内参 × 到 hi 帧的缩放"喂进来 */
    public void setFocalPx(double fx) {
        focalPx = fx > 0 ? fx : 0;
    }

    public synchronized boolean hasTarget() {
        return !targets.isEmpty();
    }

    public synchronized int targetCount() {
        return targets.size();
    }

    /**
     * 特征提取的纯计算部分：只读 {@link TrackParams} 和传入的 ORB 实例，不碰共享状态，
     * 所以目标库预热时可以多个 {@link Builder} 各带一套 ORB 并行 build，最后统一 addBuilt。
     */
    static Target buildTarget(Mat image, TrackParams p, ORB orb, ORB orbDeep) {
        if (image == null || image.empty()) return null;
        Mat gray = null;
        Mat scaled = null;
        try {
            gray = toGray(image);
            double s = p.targetLongSide / (double) Math.max(gray.cols(), gray.rows());
            if (s < 0.999) {
                scaled = new Mat();
                int nw = Math.max(16, (int) Math.round(gray.cols() * s));
                int nh = Math.max(16, (int) Math.round(gray.rows() * s));
                Imgproc.resize(gray, scaled, new Size(nw, nh), 0, 0, Imgproc.INTER_AREA);
            } else {
                scaled = gray;
            }

            MatOfKeyPoint kp = new MatOfKeyPoint();
            Mat desc = new Mat();
            orb.detectAndCompute(scaled, EMPTY_MASK, kp, desc);
            List<Point> pts = new ArrayList<>();
            for (KeyPoint k : kp.toList()) pts.add(k.pt);
            kp.release();

            if (desc.empty() || pts.size() < 20) {
                // 第二遍只加对比度、不改尺寸（描述子坐标必须和模板像素一一对应）。
                // 翻拍件、逆光片、纯色画面常常第一遍点数不够，直接判死会让库里
                // 永远缺一个目标，而它其实还能靠几何校验认出来。
                Mat eq = new Mat();
                try {
                    Imgproc.equalizeHist(scaled, eq);
                    MatOfKeyPoint kp2 = new MatOfKeyPoint();
                    Mat desc2 = new Mat();
                    orb.detectAndCompute(eq, EMPTY_MASK, kp2, desc2);
                    List<Point> pts2 = new ArrayList<>();
                    for (KeyPoint k : kp2.toList()) pts2.add(k.pt);
                    kp2.release();
                    if (!desc2.empty() && pts2.size() > pts.size()) {
                        desc.release();
                        desc = desc2;
                        pts = pts2;
                    } else {
                        desc2.release();
                    }
                } catch (Throwable ignore) {
                } finally {
                    eq.release();
                }
            }

            if (desc.empty() || pts.size() < 8) {
                Diag.d(TAG, "目标特征太少(" + pts.size() + ")，跳过");
                desc.release();
                return null;
            }

            int tw = scaled.cols(), th = scaled.rows();
            double ts = p.tplLongSide / (double) Math.max(tw, th);
            Mat tpl = new Mat();
            int tplW = tw, tplH = th;
            if (ts < 0.999) {
                tplW = Math.max(16, (int) Math.round(tw * ts));
                tplH = Math.max(16, (int) Math.round(th * ts));
                Imgproc.resize(scaled, tpl, new Size(tplW, tplH), 0, 0, Imgproc.INTER_AREA);
            } else {
                scaled.copyTo(tpl);
            }

            Mat descDeep = new Mat();
            List<Point> ptsDeep = new ArrayList<>();
            if (p.targetLevelsDeep > p.targetLevels) {
                MatOfKeyPoint kp2 = new MatOfKeyPoint();
                orbDeep.detectAndCompute(scaled, EMPTY_MASK, kp2, descDeep);
                for (KeyPoint k : kp2.toList()) ptsDeep.add(k.pt);
                kp2.release();
            } else {
                desc.copyTo(descDeep);
                ptsDeep.addAll(pts);
            }

            Target t = new Target();
            t.desc = desc;
            t.pts = pts;
            t.descDeep = descDeep;
            t.ptsDeep = ptsDeep;
            t.w = tw;
            t.h = th;
            t.tpl = tpl;
            t.tplW = tplW;
            t.tplH = tplH;
            return t;
        } catch (Throwable e) {
            Diag.d(TAG, "buildTarget error " + e);
            return null;
        } finally {
            if (gray != null) gray.release();
            if (scaled != null && scaled != gray) scaled.release();
        }
    }

    /** 加入 / 替换一个目标（单线程版；批量预热用 {@link Builder} + {@link #addBuilt}） */
    public synchronized boolean addTarget(Mat image, String name, int storeIdx) {
        Target t = buildTarget(image, p, targetOrb, targetOrbDeep);
        if (t == null) return false;
        return addBuilt(t, name, storeIdx);
    }

    /**
     * 把已经算好特征的目标挂进库。多个构建线程可以并行 build，再在这里串行入库；
     * 同一个 storeIdx 的旧目标会被替换（旧 Mat 释放）。
     */
    public synchronized boolean addBuilt(Target t, String name, int storeIdx) {
        if (t == null) return false;
        for (int i = 0; i < targets.size(); i++) {
            Target old = targets.get(i);
            if (old.storeIdx == storeIdx) {
                releaseTarget(old);
                targets.remove(i);
                break;
            }
        }
        t.storeIdx = storeIdx;
        t.name = name == null ? "" : name;
        targets.add(t);
        Diag.d(TAG, "目标就绪 #" + storeIdx + " " + t.pts.size() + "点 " + t.w + "x" + t.h
                + " 库内共" + targets.size());
        return true;
    }

    private static void releaseTarget(Target t) {
        if (t == null) return;
        if (t.desc != null) t.desc.release();
        if (t.descDeep != null) t.descDeep.release();
        if (t.tpl != null) t.tpl.release();
    }

    /**
     * 独立的目标特征构建器：自带一套 ORB，可在线程池里并行 build，
     * 不再受 {@code addTarget()} 的全局锁限制。
     */
    static final class Builder {
        private final TrackParams p;
        private final ORB orb;
        private final ORB orbDeep;

        Builder(TrackParams p) {
            this.p = p;
            this.orb = ORB.create(p.targetFeatures, 1.2f, Math.max(1, p.targetLevels), 31, 0, 2,
                    ORB.HARRIS_SCORE, 31, 20);
            this.orbDeep = ORB.create(p.targetFeatures, 1.2f,
                    Math.max(p.targetLevels, p.targetLevelsDeep), 31, 0, 2,
                    ORB.HARRIS_SCORE, 31, 20);
        }

        Target build(Mat image) {
            return buildTarget(image, p, orb, orbDeep);
        }

        void release() {
            try {
                orb.clear();
            } catch (Throwable ignore) {
            }
            try {
                orbDeep.clear();
            } catch (Throwable ignore) {
            }
        }
    }

    Builder newBuilder() {
        return new Builder(p);
    }

    private static Mat toGray(Mat image) {
        Mat g = new Mat();
        int ch = image.channels();
        if (ch == 1) {
            image.copyTo(g);
        } else if (ch == 3) {
            Imgproc.cvtColor(image, g, Imgproc.COLOR_BGR2GRAY);
        } else if (ch == 4) {
            Imgproc.cvtColor(image, g, Imgproc.COLOR_BGRA2GRAY);
        } else {
            image.copyTo(g);
        }
        return g;
    }

    public synchronized void clearTargets() {
        for (Target t : targets) releaseTarget(t);
        targets.clear();
        libCursor = 0;
        recentN = 0;
        resetTrack();
    }

    // ======================= 跟踪期校验 =======================

    /** 上一帧跟丢过：要求引擎下一帧带低清帧，好在同一帧里用 ORB 抢救回来 */
    private boolean lowResWanted;

    /** 引擎据此决定要不要建低清匹配帧（校验帧 or 上一帧跟丢要抢救） */
    public synchronized boolean wantsLowRes() {
        return lowResWanted || willVerify();
    }

    /**
     * 本帧是否该做一次"锁定目标"的 ORB 校验。
     * 引擎据此决定要不要顺带建一张低清匹配帧（跟踪态本来不建）。
     */
    /** 校验帧的唯一判据：引擎建低清帧和 scan 里执行校验都必须用它，避免两边差一帧。 */
    static boolean isVerifyFrame(int frames, int every) {
        return every > 0 && frames > 0 && frames % every == 0;
    }

    public synchronized boolean willVerify() {
        return trackIdx >= 0 && isVerifyFrame(trackFrames, p.verifyEvery)
                && prevGray != null && !prevGray.empty();
    }

    /**
     * 只对锁定目标做一次 ORB 定位，返回与识别路径同样校验过的位姿。
     * 单目标匹配很便宜：一次 800×1500 的近邻搜索 + 一次 RANSAC。
     */
    private Result verifyLocked(Target t, Mat frameGray, Mat frameHi) {
        MatOfKeyPoint kp = new MatOfKeyPoint();
        Mat desc = new Mat();
        try {
            frameOrb.detectAndCompute(frameGray, emptyMask, kp, desc);
            List<KeyPoint> kps = kp.toList();
            if (desc.empty() || kps.size() < p.minGood) return null;
            List<Target> one = new ArrayList<>(1);
            one.add(t);
            Candidate c = matchSequential(one, kps, desc, false);
            if (c == null || c.inliers < p.minInliers) return null;
            return finish(c, frameGray, frameHi, true);
        } catch (Throwable e) {
            Diag.d(TAG, "verify error " + e);
            return null;
        } finally {
            kp.release();
            desc.release();
        }
    }

    /** 两组四角的最大偏差（px） */
    private static double maxCornerDelta(float[] a, float[] b) {
        if (a == null || b == null) return Double.MAX_VALUE;
        double d = 0;
        for (int i = 0; i < 4; i++) {
            d = Math.max(d, Math.hypot(a[i * 2] - b[i * 2], a[i * 2 + 1] - b[i * 2 + 1]));
        }
        return d;
    }

    // ======================= 扫描 =======================

    /** 本帧是否会走光流跟踪（引擎据此跳过匹配帧的构建） */
    public synchronized boolean willTrack(int preferredStoreIdx) {
        return preferredStoreIdx >= 0
                && trackIdx == preferredStoreIdx
                && prevGray != null && !prevGray.empty()
                && prevPts != null && !prevPts.empty()
                && prevPts.rows() >= p.minTrackPts
                && trackObjPts != null
                && trackMiss < Math.max(1, p.maxTrackMiss)
                && trackFrames < p.reseedEvery;
    }

    /**
     * 在一帧上找库里的任意目标。
     *
     * @param frameGray 低分辨率（匹配用）灰度帧，可以为 null —— 表示上层已判定本帧走跟踪
     * @param frameHi   高分辨率灰度帧，仅用于角点精化、光流与模板对齐
     * @param tsMs      采集时刻（毫秒，elapsedRealtime 基准）
     */
    public synchronized ScanResult scan(Mat frameGray, Mat frameHi, int preferredStoreIdx,
                                        int budget, long tsMs) {
        return scan(frameGray, frameHi, preferredStoreIdx, budget, tsMs, false);
    }

    /**
     * @param deep true 表示用深金字塔模板描述子（远距离搜索）
     */
    public synchronized ScanResult scan(Mat frameGray, Mat frameHi, int preferredStoreIdx,
                                        int budget, long tsMs, boolean deep) {
        ScanResult sr = new ScanResult();
        sr.tsMs = tsMs;
        sr.total = targets.size();
        sr.stats.reset();
        long t0 = System.nanoTime();

        if (targets.isEmpty()) {
            resetTrack();
            return sr;
        }
        Mat display = (frameHi != null && !frameHi.empty()) ? frameHi : frameGray;
        if (display != null && !display.empty()) {
            sr.frameW = display.cols();
            sr.frameH = display.rows();
        }

        // ---- 第一段：已锁定目标，优先走光流跟踪 ----
        if (willTrack(preferredStoreIdx)) {
            Target t = findTarget(trackIdx);
            if (t != null) {
                Result tr = track(t, display);
                if (tr != null && tr.ok) {
                    // 引擎在 scan 之前用 willVerify() 决定要不要建低清帧，判据是“自增前”的
                    // trackFrames。这里也必须用自增前的值判断，否则两边永远差一帧：
                    // 15/30 帧建了低清帧，却在 16/31 帧才想校验，校验永远不会执行。
                    boolean verifyDue = isVerifyFrame(trackFrames, p.verifyEvery);
                    lowResWanted = false;
                    trackFrames++;
                    trackMiss = 0;
                    // 定期拉回：光流再稳也会慢性漂移，用单目标 ORB 把位姿往真值上拽一点
                    if (verifyDue && frameGray != null && !frameGray.empty()) {
                        Result vr = verifyLocked(t, frameGray, display);
                        if (vr != null) {
                            double d = maxCornerDelta(tr.corners, vr.corners);
                            if (d > p.verifyAdoptPx) {
                                // 差太多：多半已经跟丢，直接换成校验位姿并重新播种
                                Diag.d(TAG, "verify adopt d=" + (int) d);
                                seedTrack(t, vr, frameGray, frameHi);
                                sr.result = vr;
                                setHit(sr, t);
                                notePose(vr.corners, sr.frameW, sr.frameH);
                                sr.tracked = false;
                                sr.stats.trackMs = ms(t0);
                                sr.stats.alignMs = lastAlignMs;
                                sr.stats.refineMs = lastRefineMs;
                                return sr;
                            }
                            if (d > p.verifyPullPx) {
                                // 慢慢拉：每帧只拉一部分，画面看不出跳变
                                float a = Math.max(0f, Math.min(1f, p.verifyPullGain));
                                for (int i = 0; i < 8; i++) {
                                    tr.corners[i] += (vr.corners[i] - tr.corners[i]) * a;
                                }
                            }
                        }
                    }
                    if (p.nccReseedFrames > 0 && tr.ncc >= 0) {
                        if (tr.ncc < p.nccReseedScore) lowScoreStreak++;
                        else lowScoreStreak = 0;
                        if (lowScoreStreak >= p.nccReseedFrames) {
                            // 位姿已经不信了：本帧照常输出，下一帧强制 ORB 重定位
                            lowScoreStreak = 0;
                            resetTrackFlag = true;
                        }
                    }
                    sr.result = tr;
                    setHit(sr, t);
                    sr.tracked = true;
                    noteHit(trackIdx);
                    sweepScanned = 0;
                    sr.stats.trackMs = ms(t0);
                    sr.stats.alignMs = lastAlignMs;
                    sr.stats.refineMs = lastRefineMs;
                    if (resetTrackFlag) {
                        resetTrackFlag = false;
                        resetTrack();
                    }
                    return sr;
                }
            }
            // 跟丢了：先用手上的低清帧对锁定目标做一次 ORB 抢救（比等几帧再全库重扫快得多，
            // 手快速划过/短暂遮挡时基本能一帧拉回来）。本帧没有低清帧就让引擎下一帧带上。
            if (frameGray != null && !frameGray.empty()) {
                Result vr = verifyLocked(t, frameGray, display);
                if (vr != null) {
                    Diag.d(TAG, "track lost -> orb recover");
                    seedTrack(t, vr, frameGray, frameHi);
                    lowResWanted = false;
                    trackMiss = 0;
                    sr.result = vr;
                    setHit(sr, t);
                    notePose(vr.corners, sr.frameW, sr.frameH);
                    sr.tracked = false;
                    sr.stats.trackMs = ms(t0);
                    sr.stats.alignMs = lastAlignMs;
                    sr.stats.refineMs = lastRefineMs;
                    return sr;
                }
            }
            lowResWanted = true;
            trackMiss++;
            int missBudget = lastPoseSmall() ? p.maxTrackMissSmall : p.maxTrackMiss;
            if (trackMiss >= Math.max(1, missBudget)) resetTrack();
            sr.stats.trackMs = ms(t0);
            return sr;
        }

        // ---- 第二段：ORB 检测 + 匹配 ----
        if (frameGray == null || frameGray.empty()) {
            return sr;
        }
        if (trackIdx >= 0 && (trackIdx != preferredStoreIdx || trackFrames >= p.reseedEvery)) {
            resetTrack();
        }

        MatOfKeyPoint kp = new MatOfKeyPoint();
        Mat frameDesc = new Mat();
        try {
            frameOrb.detectAndCompute(frameGray, emptyMask, kp, frameDesc);
            sr.stats.orbMs = ms(t0);
            List<KeyPoint> frameKps = kp.toList();
            if (frameDesc.empty() || frameKps.size() < p.minGood) return sr;

            long tMatch = System.nanoTime();
            List<Target> order = pickTargets(preferredStoreIdx, Math.max(1, budget));
            Candidate best = match(order, frameKps, frameDesc, false);
            if (deep && best == null) {
                // 细尺度没匹配上再用深金字塔捞一次：先保精度，保不住才退而求其次
                best = match(order, frameKps, frameDesc, true);
            } else if (best == null && lastPoseSmall()) {
                // 刚才还锁着一个很小的目标（拉远过程）：它比模板小 6~9 倍，640 这一路的
                // 金字塔覆盖不到，直接上深金字塔再捞一次，别等 searchHiAfterMs 超时。
                best = match(order, frameKps, frameDesc, true);
            }
            sr.stats.matchMs = ms(tMatch);
            sr.scanned = order.size();
            sweepScanned += order.size();

            if (best == null) return sr;
            long tAlign = System.nanoTime();
            Result r = finish(best, frameGray, frameHi, true);
            sr.stats.alignMs = ms(tAlign);
            if (r == null) return sr;

            sr.result = r;
            setHit(sr, best.target);
            notePose(r.corners, sr.frameW, sr.frameH);
            // 命中即置顶：同一张照片反复对准时，下一次扫描第一顺位就能确认
            noteHit(best.target.storeIdx);
            sweepScanned = 0;
            lowResWanted = false;
            sr.stats.alignMs = lastAlignMs;
            sr.stats.refineMs = lastRefineMs;
            seedTrack(best.target, r, frameGray, frameHi);
            return sr;
        } catch (Throwable t) {
            Diag.d(TAG, "scan error " + t);
            return sr;
        } finally {
            frameDesc.release();
            kp.release();
        }
    }

    private Candidate match(List<Target> order, List<KeyPoint> frameKps, Mat frameDesc,
                            boolean deep) {
        return p.mergedMatch && order.size() > 1
                ? matchMerged(order, frameKps, frameDesc, deep)
                : matchSequential(order, frameKps, frameDesc, deep);
    }

    /** 候选目标 + 它的内点点对 */
    private static final class Candidate {
        Target target;
        List<Point> src;
        List<Point> dst;
        int inliers;
    }

    /**
     * 把所有候选目标的描述子拼成一张矩阵做一次近邻搜索。
     * 目标数量多、每帧要比好几个目标时省下重复的遍历开销。
     */
    private Candidate matchMerged(List<Target> order, List<KeyPoint> frameKps, Mat frameDesc,
                                  boolean deep) {
        int rows = 0;
        for (Target t : order) rows += descOf(t, deep).rows();
        if (rows <= 0) return null;

        if (mergedDesc.rows() != rows || mergedDesc.cols() != 32) {
            mergedDesc.release();
            mergedDesc = new Mat(rows, 32, CvType.CV_8UC1);
        }
        if (rowTarget.length < rows) {
            rowTarget = new int[rows];
            rowBase = new int[rows];
        }
        int off = 0;
        for (int ti = 0; ti < order.size(); ti++) {
            Mat d = descOf(order.get(ti), deep);
            d.copyTo(mergedDesc.rowRange(off, off + d.rows()));
            for (int i = 0; i < d.rows(); i++) {
                rowTarget[off + i] = ti;
                rowBase[off + i] = off;
            }
            off += d.rows();
        }

        Core.batchDistance(frameDesc, mergedDesc, distMat, CvType.CV_32S, nidxMat,
                Core.NORM_HAMMING, 2, emptyMask, 0, false);

        int q = frameDesc.rows();
        ensurePairBuffers(q);
        nidxMat.get(0, 0, pairIdx);
        distMat.get(0, 0, pairDist);

        List<List<Point>> srcs = new ArrayList<>(order.size());
        List<List<Point>> dsts = new ArrayList<>(order.size());
        for (int i = 0; i < order.size(); i++) {
            srcs.add(new ArrayList<Point>());
            dsts.add(new ArrayList<Point>());
        }
        for (int i = 0; i < q; i++) {
            int b = pairIdx[i * 2], s = pairIdx[i * 2 + 1];
            if (b < 0 || s < 0) continue;
            if (pairDist[i * 2] >= p.ratio * pairDist[i * 2 + 1]) continue;
            if (b >= rows) continue;
            int ti = rowTarget[b];
            if (ti < 0 || ti >= order.size()) continue;
            Target t = order.get(ti);
            int local = b - rowBase[b];
            List<Point> tp = ptsOf(t, deep);
            if (local < 0 || local >= tp.size()) continue;
            srcs.get(ti).add(tp.get(local));
            dsts.get(ti).add(frameKps.get(i).pt);
        }

        Candidate best = null;
        for (int ti = 0; ti < order.size(); ti++) {
            if (srcs.get(ti).size() < p.minGood) continue;
            Candidate c = homographyFor(order.get(ti), srcs.get(ti), dsts.get(ti));
            if (c != null && (best == null || c.inliers > best.inliers)) best = c;
        }
        return best;
    }

    private Candidate matchSequential(List<Target> order, List<KeyPoint> frameKps, Mat frameDesc,
                                      boolean deep) {
        Candidate best = null;
        int q = frameDesc.rows();
        ensurePairBuffers(q);
        for (Target t : order) {
            Mat d = descOf(t, deep);
            if (d == null || d.empty()) continue;
            Core.batchDistance(frameDesc, d, distMat, CvType.CV_32S, nidxMat,
                    Core.NORM_HAMMING, 2, emptyMask, 0, false);
            nidxMat.get(0, 0, pairIdx);
            distMat.get(0, 0, pairDist);
            List<Point> src = new ArrayList<>();
            List<Point> dst = new ArrayList<>();
            for (int i = 0; i < q; i++) {
                int b = pairIdx[i * 2], s = pairIdx[i * 2 + 1];
                if (b < 0 || s < 0) continue;
                if (pairDist[i * 2] >= p.ratio * pairDist[i * 2 + 1]) continue;
                List<Point> tp = ptsOf(t, deep);
                if (b >= tp.size()) continue;
                src.add(tp.get(b));
                dst.add(frameKps.get(i).pt);
            }
            if (src.size() < p.minGood) continue;
            Candidate c = homographyFor(t, src, dst);
            if (c != null && (best == null || c.inliers > best.inliers)) best = c;
        }
        return best;
    }

    /** RANSAC 单应 + 覆盖率/几何校验 */
    private Candidate homographyFor(Target t, List<Point> src, List<Point> dst) {
        MatOfPoint2f s2 = new MatOfPoint2f(src.toArray(new Point[0]));
        MatOfPoint2f d2 = new MatOfPoint2f(dst.toArray(new Point[0]));
        Mat mask = new Mat();
        Mat h = null;
        try {
            h = Calib3d.findHomography(s2, d2, Calib3d.RANSAC, p.homoThresh, mask, 500, 0.995);
            int inliers = mask.empty() ? 0 : Core.countNonZero(mask);
            if (h == null || h.empty() || inliers < p.minInliers) return null;
            if (coverRatio(mask, src, t.w, t.h) < p.minCover) return null;

            Candidate c = new Candidate();
            c.target = t;
            c.src = innerPoints(src, mask);
            c.dst = innerPoints(dst, mask);
            c.inliers = inliers;
            return c;
        } catch (Throwable e) {
            Diag.d(TAG, "homography error " + e);
            return null;
        } finally {
            s2.release();
            d2.release();
            mask.release();
            if (h != null) h.release();
        }
    }

    /** 每帧复用 K=2 的近邻结果数组，避免按帧分配 */
    private void ensurePairBuffers(int q) {
        int need = Math.max(1, q) * 2;
        if (pairIdx.length < need) {
            pairIdx = new int[need];
            pairDist = new int[need];
        }
    }

    private static List<Point> innerPoints(List<Point> pts, Mat mask) {
        int n = (int) mask.total();
        byte[] mk = new byte[n];
        mask.get(0, 0, mk);
        List<Point> out = new ArrayList<>(n);
        for (int i = 0; i < n && i < pts.size(); i++) {
            if (mk[i] != 0) out.add(pts.get(i));
        }
        return out;
    }

    /**
     * 对胜出的候选做模板校验 + 角点精化，返回最终位姿。
     * 校验没通过（相关系数太低）返回 null，避免把相似纹理认成目标。
     */
    private Result finish(Candidate c, Mat frameGray, Mat frameHi, boolean allowAlign) {
        Target t = c.target;
        Mat frame = (frameHi != null && !frameHi.empty()) ? frameHi : frameGray;
        float scale = (frameHi != null && !frameHi.empty() && frameGray != null && frameGray.cols() > 0)
                ? frameHi.cols() / (float) frameGray.cols() : 1f;

        MatOfPoint2f s2 = new MatOfPoint2f(c.src.toArray(new Point[0]));
        MatOfPoint2f d2 = new MatOfPoint2f(c.dst.toArray(new Point[0]));
        Mat hmat = null;
        try {
            if (Math.abs(scale - 1f) > 1e-3f) {
                Point[] dp = d2.toArray();
                for (Point q : dp) {
                    q.x *= scale;
                    q.y *= scale;
                }
                d2.fromArray(dp);
            }
            hmat = Calib3d.findHomography(s2, d2, 0, p.homoThresh * Math.max(1f, scale));
            double[] h = Homog.fromMat(hmat);
            if (h == null) return null;

            Result r = new Result();
            r.inliers = c.inliers;
            r.goodMatches = c.src.size();
            // 约束版先试；一旦校验不过就退回原单应——保证最差不比改之前差
            double[] hUse = frame == null ? h
                    : constrainPlanar(t, c.src, d2.toList(), frame.cols(), frame.rows(), h);
            if (!align(t, frame, hUse, r, allowAlign, p.smallTargetNcc)) {
                if (hUse == h) return null;
                if (!align(t, frame, h, r, allowAlign, p.smallTargetNcc)) return null;
            }
            r.ok = true;
            r.objPts = c.src.toArray(new Point[0]);
            // imgPts 保持在低分辨率坐标系：seedTrack 会按 trackScale 撒到高分辨率帧
            r.imgPts = c.dst.toArray(new Point[0]);
            return r;
        } finally {
            s2.release();
            d2.release();
            if (hmat != null) hmat.release();
        }
    }

    /**
     * 把「模板平面 → 画面」的单应压成 6 自由度平面位姿。
     *
     * <p>普通单应有 8 个自由度，其中两维对应各向异性拉伸/剪切，噪声一大就会被拟合成
     * “被拉歪的矩形”——这正是框比例会跑、会随抖动变形的原因。印刷照片是已知长宽比的
     * 刚体矩形，这里用 fx 做一次 PnP，把位姿投影回四角再重建单应，多出来的两维被按死。</p>
     *
     * @param obj  模板坐标下的内点点对
     * @param img  同一批点在当前帧（hi 帧）里的坐标
     * @return 约束后的单应；内参缺失、点数不够或位移过大时返回原值
     */
    private double[] constrainPlanar(Target t, List<Point> obj, List<Point> img,
                                     int frameW, int frameH, double[] h) {
        if (!p.planarPose || h == null || focalPx <= 0) return h;
        int n = Math.min(obj.size(), img.size());
        if (n < 6 || frameW <= 0 || frameH <= 0) return h;

        final double f = focalPx;
        final double cx = frameW / 2.0, cy = frameH / 2.0;
        MatOfPoint3f objMat = null, rectObj = null;
        MatOfPoint2f imgMat = null, rectSrc = null, rectDst = null;
        Mat k = null, rvec = null, tvec = null, rmat = null, h2 = null;
        MatOfDouble dist = null;
        try {
            // 1) 由 K⁻¹H 分解出位姿当初值：这一步没有平面位姿的"镜像双解"歧义
            double[] kinv = {1 / f, 0, -cx / f, 0, 1 / f, -cy / f, 0, 0, 1};
            double[] m = Homog.mul(kinv, h);
            double[] c1 = {m[0], m[3], m[6]};
            double[] c2 = {m[1], m[4], m[7]};
            double[] c3 = {m[2], m[5], m[8]};
            double n1 = Math.hypot(Math.hypot(c1[0], c1[1]), c1[2]);
            double n2 = Math.hypot(Math.hypot(c2[0], c2[1]), c2[2]);
            if (n1 < 1e-9 || n2 < 1e-9) return h;
            double lambda = 2.0 / (n1 + n2);
            if (c3[2] * lambda < 0) lambda = -lambda;
            double[] tv = {c3[0] * lambda, c3[1] * lambda, c3[2] * lambda};
            if (tv[2] <= 1e-6) return h;
            double[] r1 = {c1[0] * lambda, c1[1] * lambda, c1[2] * lambda};
            double rn1 = Math.hypot(Math.hypot(r1[0], r1[1]), r1[2]);
            for (int i = 0; i < 3; i++) r1[i] /= rn1;
            double[] r2 = {c2[0] * lambda, c2[1] * lambda, c2[2] * lambda};
            double d12 = r1[0] * r2[0] + r1[1] * r2[1] + r1[2] * r2[2];
            for (int i = 0; i < 3; i++) r2[i] -= d12 * r1[i];
            double rn2 = Math.hypot(Math.hypot(r2[0], r2[1]), r2[2]);
            if (rn2 < 1e-9) return h;
            for (int i = 0; i < 3; i++) r2[i] /= rn2;
            double[] r3 = {
                    r1[1] * r2[2] - r1[2] * r2[1],
                    r1[2] * r2[0] - r1[0] * r2[2],
                    r1[0] * r2[1] - r1[1] * r2[0]};
            rmat = new Mat(3, 3, CvType.CV_64F);
            rmat.put(0, 0, new double[]{
                    r1[0], r2[0], r3[0],
                    r1[1], r2[1], r3[1],
                    r1[2], r2[2], r3[2]});
            rvec = new Mat(3, 1, CvType.CV_64F);
            Calib3d.Rodrigues(rmat, rvec);
            tvec = new Mat(3, 1, CvType.CV_64F);
            tvec.put(0, 0, tv);

            // 2) 带初值的 PnP 精修：最小化内点重投影误差，把位姿压回 6 自由度
            Point3[] op = new Point3[n];
            Point[] ip = new Point[n];
            for (int i = 0; i < n; i++) {
                Point o = obj.get(i);
                Point q = img.get(i);
                op[i] = new Point3(o.x, o.y, 0);
                ip[i] = q;
            }
            objMat = new MatOfPoint3f(op);
            imgMat = new MatOfPoint2f(ip);
            k = new Mat(3, 3, CvType.CV_64F);
            k.put(0, 0, new double[]{f, 0, cx, 0, f, cy, 0, 0, 1});
            dist = new MatOfDouble();
            if (!Calib3d.solvePnP(objMat, imgMat, k, dist, rvec, tvec, true,
                    Calib3d.SOLVEPNP_ITERATIVE)) {
                return h;
            }

            // 3) 用精修后的位姿重投影模板矩形
            rectObj = new MatOfPoint3f(
                    new Point3(0, 0, 0), new Point3(t.w, 0, 0),
                    new Point3(t.w, t.h, 0), new Point3(0, t.h, 0));
            rectSrc = new MatOfPoint2f(
                    new Point(0, 0), new Point(t.w, 0), new Point(t.w, t.h), new Point(0, t.h));
            rectDst = new MatOfPoint2f();
            MatOfDouble d0 = new MatOfDouble();
            Calib3d.projectPoints(rectObj, rvec, tvec, k, d0, rectDst);
            d0.release();
            Point[] q = rectDst.toArray();
            if (q.length != 4) return h;

            // 4) 位移门控：焦距不准/位姿拟合歪时约束会把框甩开，宁可不用
            float[] before = new float[8];
            if (!Homog.projectCorners(h, t.w, t.h, before)) return h;
            double maxShift = p.planarMaxShift * Math.hypot(frameW, frameH);
            for (int i = 0; i < 4; i++) {
                if (!Double.isFinite(q[i].x) || !Double.isFinite(q[i].y)) return h;
                if (Math.hypot(q[i].x - before[i * 2], q[i].y - before[i * 2 + 1]) > maxShift) {
                    return h;
                }
            }
            h2 = Imgproc.getPerspectiveTransform(rectSrc, rectDst);
            double[] out = Homog.fromMat(h2);
            return out == null ? h : out;
        } catch (Throwable e) {
            Diag.d(TAG, "constrainPlanar error " + e);
            return h;
        } finally {
            if (objMat != null) objMat.release();
            if (rectObj != null) rectObj.release();
            if (imgMat != null) imgMat.release();
            if (rectSrc != null) rectSrc.release();
            if (rectDst != null) rectDst.release();
            if (k != null) k.release();
            if (rvec != null) rvec.release();
            if (tvec != null) tvec.release();
            if (rmat != null) rmat.release();
            if (dist != null) dist.release();
            if (h2 != null) h2.release();
        }
    }

    // ======================= 光流跟踪 =======================

    private Result track(Target t, Mat cur) {
        if (cur == null || cur.empty() || prevGray == null || prevGray.empty()) return null;
        if (cur.cols() != prevGray.cols() || cur.rows() != prevGray.rows()) return null;
        long t0 = System.nanoTime();

        Point[] p0 = prevPts.toArray();
        // 拉远后目标上本来就没多少角点：小目标按更低的点数门槛继续跟
        boolean small = lastPoseSmall();
        int minPts = small ? p.minTrackPtsSmall : p.minTrackPts;
        if (p0.length < minPts) return null;

        Rect roi = p.roiFlow ? flowRoi(p0, cur.cols(), cur.rows()) : new Rect(0, 0, cur.cols(), cur.rows());
        if (roi.width < 32 || roi.height < 32) roi = new Rect(0, 0, cur.cols(), cur.rows());

        Mat a = prevGray.submat(roi);
        Mat b = cur.submat(roi);
        MatOfPoint2f prevLocal = new MatOfPoint2f(offset(p0, -roi.x, -roi.y));
        MatOfPoint2f nextLocal = new MatOfPoint2f();
        MatOfPoint2f backLocal = new MatOfPoint2f();
        MatOfByte status = new MatOfByte();
        MatOfByte backStatus = new MatOfByte();
        MatOfFloat err = new MatOfFloat();
        MatOfFloat backErr = new MatOfFloat();
        MatOfPoint2f obj2 = null, next2 = null;
        Mat mask = null;
        Mat hmat = null;
        TermCriteria crit = new TermCriteria(TermCriteria.COUNT | TermCriteria.EPS, 30, 0.01);
        Size win = new Size(21, 21);
        try {
            Video.calcOpticalFlowPyrLK(a, b, prevLocal, nextLocal, status, err,
                    win, 3, crit, 0, 0.001);
            Video.calcOpticalFlowPyrLK(b, a, nextLocal, backLocal, backStatus, backErr,
                    win, 3, crit, 0, 0.001);

            Point[] p1 = nextLocal.toArray();
            Point[] pb = backLocal.toArray();
            byte[] st = status.toArray();
            byte[] bst = backStatus.toArray();
            float[] er = err.toArray();
            int n = Math.min(Math.min(p0.length, p1.length), Math.min(st.length, trackObjPts.length));
            n = Math.min(n, Math.min(pb.length, bst.length));

            float fbTol = 2.0f * Math.max(1f, trackScale);
            List<Point> objs = new ArrayList<>();
            List<Point> curs = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (st[i] == 0 || bst[i] == 0) continue;
                Point q = p1[i];
                if (q.x < 0 || q.y < 0 || q.x >= roi.width || q.y >= roi.height) continue;
                if (er.length > i && er[i] > 30f) continue;
                Point bk = pb[i];
                // 回溯点也要换回全帧坐标再比较（p0 存的是全帧坐标）
                double bx2 = bk.x + roi.x, by2 = bk.y + roi.y;
                if (Math.hypot(bx2 - p0[i].x, by2 - p0[i].y) > fbTol) continue;
                objs.add(trackObjPts[i]);
                curs.add(new Point(q.x + roi.x, q.y + roi.y));
            }
            if (objs.size() < minPts) return null;
            if (p.quadrantGate && !quadrantsOk(curs, small ? p.quadrantsSmall : 3)) return null;

            obj2 = new MatOfPoint2f(objs.toArray(new Point[0]));
            next2 = new MatOfPoint2f(curs.toArray(new Point[0]));
            mask = new Mat();
            hmat = Calib3d.findHomography(obj2, next2, Calib3d.RANSAC,
                    p.homoThresh * Math.max(1f, trackScale), mask, 500, 0.995);
            int inliers = mask.empty() ? 0 : Core.countNonZero(mask);
            int need = inTrack
                    ? (small ? p.minTrackInliersKeepSmall : p.minTrackInliersKeep)
                    : (small ? p.minTrackInliersSmall : p.minTrackInliers);
            if (hmat == null || hmat.empty() || inliers < need) return null;

            double[] h = Homog.fromMat(hmat);
            if (h == null) return null;
            Mat refit = refitHomography(obj2, next2, mask);
            if (refit != null) {
                double[] rh = Homog.fromMat(refit);
                if (rh != null) h = rh;
                refit.release();
            }
            // 跟踪态同样压成 6 自由度：光流点少的时候，8 自由度单应最容易在形状上乱飘。
            // 同样保留"约束版不过就退原版"的退路。
            double[] hUse = constrainPlanar(t, objs, curs, cur.cols(), cur.rows(), h);

            Result r = new Result();
            r.inliers = inliers;
            r.goodMatches = objs.size();
            long tAlign = System.nanoTime();
            if (!align(t, cur, hUse, r, true, 0f)) {
                if (hUse == h) return null;
                if (!align(t, cur, h, r, true, 0f)) return null;
            }
            notePose(r.corners, cur.cols(), cur.rows());
            r.ok = true;

            // 状态推进：用当前帧和存活点替换上一帧，供下一帧继续跟踪
            if (prevGray != null) prevGray.release();
            prevGray = cur.clone();
            prevPts.release();
            prevPts = new MatOfPoint2f(curs.toArray(new Point[0]));
            trackObjPts = objs.toArray(new Point[0]);
            inTrack = true;

            return r;
        } catch (Throwable e) {
            Diag.d(TAG, "track error " + e);
            return null;
        } finally {
            prevLocal.release();
            nextLocal.release();
            backLocal.release();
            status.release();
            backStatus.release();
            err.release();
            backErr.release();
            if (obj2 != null) obj2.release();
            if (next2 != null) next2.release();
            if (mask != null) mask.release();
            if (hmat != null) hmat.release();
            if (a != null) a.release();
            if (b != null) b.release();
        }
    }

    /** 上一条被接受四边形的面积占分析帧的比例（小目标放宽判据用） */
    private float lastAreaFrac;

    /** 跟踪点包围盒外扩成 ROI；金字塔只在 ROI 上建，省掉整幅 960x720 */
    private Rect flowRoi(Point[] pts, int w, int h) {
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
        for (Point pt : pts) {
            minX = Math.min(minX, pt.x);
            minY = Math.min(minY, pt.y);
            maxX = Math.max(maxX, pt.x);
            maxY = Math.max(maxY, pt.y);
        }
        double m = Math.max(p.roiMarginMin, p.roiMargin * Math.max(maxX - minX, maxY - minY));
        int x0 = (int) Math.max(0, Math.floor(minX - m));
        int y0 = (int) Math.max(0, Math.floor(minY - m));
        int x1 = (int) Math.min(w, Math.ceil(maxX + m));
        int y1 = (int) Math.min(h, Math.ceil(maxY + m));
        return new Rect(x0, y0, Math.max(1, x1 - x0), Math.max(1, y1 - y0));
    }

    private static Point[] offset(Point[] src, double dx, double dy) {
        Point[] out = new Point[src.length];
        for (int i = 0; i < src.length; i++) out[i] = new Point(src[i].x + dx, src[i].y + dy);
        return out;
    }

    private static double quadArea(float[] q) {
        if (q == null || q.length < 8) return 0;
        double a = 0;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            a += (double) q[i * 2] * q[j * 2 + 1] - (double) q[j * 2] * q[i * 2 + 1];
        }
        return Math.abs(a) * 0.5;
    }

    /** 记下这一帧目标占画面的比例：拉远后按小目标放宽跟踪门槛 */
    private void notePose(float[] corners, int w, int h) {
        if (corners == null) return;
        double frameArea = (double) Math.max(1, w) * Math.max(1, h);
        lastAreaFrac = (float) Math.min(4.0, quadArea(corners) / frameArea);
    }

    /** 上一条位姿算不算小目标（拉远） */
    private boolean lastPoseSmall() {
        return p.trackSmallRelax && lastAreaFrac > 0 && lastAreaFrac < p.smallTrackArea;
    }

    /** 跟踪点是否还覆盖足够多的象限（分布塌到一条边上时单应外推会放大误差） */
    private static boolean quadrantsOk(List<Point> pts, int needQuadrants) {
        if (pts.size() < 8) return false;
        double cx = 0, cy = 0;
        for (Point p : pts) {
            cx += p.x;
            cy += p.y;
        }
        cx /= pts.size();
        cy /= pts.size();
        int[] q = new int[4];
        for (Point p : pts) {
            int i = (p.x >= cx ? 0 : 1) + (p.y >= cy ? 0 : 2);
            q[i]++;
        }
        int used = 0;
        for (int v : q) if (v >= 2) used++;
        return used >= Math.max(1, Math.min(4, needQuadrants));
    }

    /**
     * 模板校验（相关评分）+ 角点精化，最终四角写进 r.corners。
     *
     * @return 校验失败返回 false
     */
    private boolean align(Target t, Mat frame, double[] hIn, Result r, boolean allowAlign,
                          float strictScore) {
        if (frame == null || frame.empty()) return false;
        float[] cs = new float[8];
        if (!Homog.projectCorners(hIn, t.w, t.h, cs)) return false;
        if (!isSane(cs, frame.cols(), frame.rows())) return false;

        double[] h = hIn;
        float score = -1f;
        long tAlignStart = System.nanoTime();

        boolean inside = insideFrame(cs, frame.cols(), frame.rows(), 6);
        if (allowAlign && p.nccGate) {
            if (inside) {
                score = templateScore(frame, t, h);
                r.ncc = score;
                if (score >= 0) {
                    // 小目标（多半是离得远）在粗尺度上容易凑出"看起来合理"的单应，
                    // 它的模板相关分数明显低于正例，这里用更严的门槛挡掉
                    float req = p.nccMin;
                    if (strictScore > req && apparentWidth(cs, frame.cols()) < p.smallTargetFrac) {
                        req = strictScore;
                    }
                    if (score < req) return false;
                }
            } else {
                // 目标部分出框时不再整段跳过：warp 后可见区域仍能打分，
                // 记录 r.ncc 让低分重播种生效；但不拿边缘帧的偏心分数硬拒。
                score = templateScore(frame, t, h);
                if (score >= 0) r.ncc = score;
            }
        }
        lastAlignMs = (System.nanoTime() - tAlignStart) / 1e6;

        long tRefine = System.nanoTime();
        int mode = TemplateRefiner.refine(frame, cs, p);
        lastRefineMs = (System.nanoTime() - tRefine) / 1e6;
        if (!isSane(cs, frame.cols(), frame.rows())) return false;
        System.arraycopy(cs, 0, r.corners, 0, 8);
        r.refine = mode;
        if (r.ncc < 0) r.ncc = score;
        return true;
    }

    /** 目标在当前帧里的宽度占比（用投影后四边形的上边近似） */
    private static float apparentWidth(float[] cs, int frameW) {
        if (frameW <= 0) return 1f;
        double w = Math.hypot(cs[2] - cs[0], cs[3] - cs[1]);
        return (float) (w / frameW);
    }

    /** 把当前帧按 h 反投影到模板空间，算与模板的相关系数 */
    private float templateScore(Mat frame, Target t, double[] h) {
        if (t.tpl == null || t.tpl.empty()) return -1f;
        double s = t.tplW / (double) t.w;
        double[] hinv = Homog.inverse(h);
        if (hinv == null) return -1f;
        double[] m = Homog.mul(Homog.resizeMatrix(s), hinv);
        Mat mm = Homog.toMatF(m);
        try {
            Imgproc.warpPerspective(frame, backWarp, mm, new Size(t.tplW, t.tplH),
                    Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, new Scalar(0));
        } catch (Throwable e) {
            return -1f;
        } finally {
            mm.release();
        }
        try {
            return (float) Video.computeECC(t.tpl, backWarp);
        } catch (Throwable e) {
            return -1f;
        }
    }

    // ======================= 播种 / 复位 =======================

    private void seedTrack(Target t, Result r, Mat frameGray, Mat frameHi) {
        resetTrack();
        if (r.objPts == null || r.imgPts == null || r.objPts.length < p.minTrackPts) return;
        try {
            boolean hi = frameHi != null && !frameHi.empty()
                    && frameGray != null && frameHi.cols() > frameGray.cols() * 1.2;
            trackScale = hi ? frameHi.cols() / (float) frameGray.cols() : 1f;
            Point[] pts = new Point[r.imgPts.length];
            for (int i = 0; i < pts.length; i++) {
                pts[i] = new Point(r.imgPts[i].x * trackScale, r.imgPts[i].y * trackScale);
            }
            prevPts = new MatOfPoint2f(pts);
            trackObjPts = r.objPts.clone();
            prevGray = (hi ? frameHi : frameGray).clone();
            trackIdx = t.storeIdx;
            trackFrames = 0;
            trackMiss = 0;
        } catch (Throwable e) {
            Diag.d(TAG, "seedTrack failed " + e);
            resetTrack();
        }
    }

    /** 供上层（录像暂停、切镜头、方向变化）主动丢弃跟踪状态 */
    public synchronized void clearTracking() {
        resetTrack();
    }

    private void resetTrack() {
        trackIdx = -1;
        trackFrames = 0;
        trackMiss = 0;
        trackScale = 1f;
        inTrack = false;
        if (prevGray != null) {
            prevGray.release();
            prevGray = null;
        }
        if (prevPts != null) {
            prevPts.release();
            prevPts = null;
        }
        trackObjPts = null;
        lastAreaFrac = 0f;
    }

    public synchronized void release() {
        resetTrack();
        for (Target t : targets) {
            if (t.desc != null) t.desc.release();
            if (t.descDeep != null) t.descDeep.release();
            if (t.tpl != null) t.tpl.release();
        }
        targets.clear();
        mergedDesc.release();
        distMat.release();
        nidxMat.release();
        backWarp.release();
        emptyMask.release();
    }

    // ======================= 目标选择 =======================

    private static Mat descOf(Target t, boolean deep) {
        return deep && t.descDeep != null && !t.descDeep.empty() ? t.descDeep : t.desc;
    }

    private static List<Point> ptsOf(Target t, boolean deep) {
        return deep && t.descDeep != null && !t.descDeep.empty() ? t.ptsDeep : t.pts;
    }

    private Target findTarget(int storeIdx) {
        for (Target t : targets) {
            if (t.storeIdx == storeIdx) return t;
        }
        return null;
    }

    private List<Target> recentTargets() {
        List<Target> out = new ArrayList<>(recentN);
        for (int i = 0; i < recentN; i++) {
            Target t = findTarget(recentIdx[i]);
            if (t != null && t.desc != null && !t.desc.empty()) out.add(t);
        }
        return out;
    }

    private List<Target> pickTargets(int preferred, int budget) {
        budget = Math.max(1, budget);
        List<Target> out = new ArrayList<>(budget);
        Target locked = preferred >= 0 ? findTarget(preferred) : null;
        if (locked != null) out.add(locked);
        if (out.size() >= budget) return out;

        int n = targets.size();
        // 未锁定时给整库轮转保留 1 个名额；锁定时目标本身已占一个。
        int reserve = (locked == null && budget > 1 && n > 1) ? 1 : 0;

        // 1) 最近命中：最多 2 个，仍不占整库保留位。
        int recentRoom = Math.min(2, Math.max(0, budget - out.size() - reserve));
        if (recentRoom > 0) {
            int added = 0;
            for (Target t : recentTargets()) {
                if (added >= recentRoom || out.size() >= budget - reserve) break;
                if (out.contains(t)) continue;
                out.add(t);
                added++;
            }
        }

        // 2) 整库轮转：libCursor 只在这里推进，避免和最近命中互相拖住。
        if (out.size() >= budget || n <= out.size()) return out;
        int startPos = libCursor % n;
        int scanned = 0;
        for (int i = 0; i < n && out.size() < budget; i++) {
            scanned = i + 1;
            Target t = targets.get((startPos + i) % n);
            if (out.contains(t)) continue;
            out.add(t);
        }
        if (scanned > 0) libCursor = (startPos + scanned) % n;
        return out;
    }

    // ======================= 几何小工具 =======================

    private static Mat refitHomography(MatOfPoint2f src, MatOfPoint2f dst, Mat mask) {
        try {
            int n = (int) mask.total();
            byte[] mk = new byte[n];
            mask.get(0, 0, mk);
            Point[] sp = src.toArray(), dp = dst.toArray();
            List<Point> so = new ArrayList<>(), dob = new ArrayList<>();
            for (int i = 0; i < n && i < sp.length && i < dp.length; i++) {
                if (mk[i] == 0) continue;
                so.add(sp[i]);
                dob.add(dp[i]);
            }
            if (so.size() < 8) return null;
            MatOfPoint2f a = new MatOfPoint2f(so.toArray(new Point[0]));
            MatOfPoint2f b = new MatOfPoint2f(dob.toArray(new Point[0]));
            try {
                Mat h = Calib3d.findHomography(a, b, 0, 3.0);
                if (h == null || h.empty()) {
                    if (h != null) h.release();
                    return null;
                }
                return h;
            } finally {
                a.release();
                b.release();
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private float coverRatio(Mat mask, List<Point> src, int tw, int th) {
        if (mask == null || mask.empty()) return 0f;
        int n = (int) mask.total();
        byte[] mk = new byte[n];
        mask.get(0, 0, mk);
        double minX = 1e9, maxX = -1e9, minY = 1e9, maxY = -1e9;
        int cnt = 0;
        for (int i = 0; i < n && i < src.size(); i++) {
            if (mk[i] == 0) continue;
            Point p = src.get(i);
            minX = Math.min(minX, p.x);
            maxX = Math.max(maxX, p.x);
            minY = Math.min(minY, p.y);
            maxY = Math.max(maxY, p.y);
            cnt++;
        }
        if (cnt < 4 || tw <= 0 || th <= 0) return 0f;
        return (float) (((maxX - minX) * (maxY - minY)) / ((double) tw * th));
    }

    private boolean isSane(float[] cs, int w, int h) {
        if (cs == null || cs.length != 4 * 2) return false;
        for (float v : cs) if (!Float.isFinite(v)) return false;
        double area = 0;
        for (int i = 0; i < 4; i++) {
            float ax = cs[i * 2], ay = cs[i * 2 + 1];
            float bx = cs[((i + 1) % 4) * 2], by = cs[((i + 1) % 4) * 2 + 1];
            area += (double) ax * by - (double) bx * ay;
        }
        area = Math.abs(area) * 0.5;
        double frameArea = (double) w * h;
        if (area < frameArea * 0.012 || area > frameArea * 4.0) return false;

        int sign = 0;
        for (int i = 0; i < 4; i++) {
            float x0 = cs[i * 2], y0 = cs[i * 2 + 1];
            float x1 = cs[((i + 1) % 4) * 2], y1 = cs[((i + 1) % 4) * 2 + 1];
            float x2 = cs[((i + 2) % 4) * 2], y2 = cs[((i + 2) % 4) * 2 + 1];
            double cross = (x1 - x0) * (y2 - y1) - (y1 - y0) * (x2 - x1);
            int s = cross > 0 ? 1 : -1;
            if (sign == 0) sign = s;
            else if (s != sign) return false;
        }

        double minEdge = Double.MAX_VALUE, maxEdge = 0;
        for (int i = 0; i < 4; i++) {
            double d = Math.hypot(cs[i * 2] - cs[((i + 1) % 4) * 2],
                    cs[i * 2 + 1] - cs[((i + 1) % 4) * 2 + 1]);
            minEdge = Math.min(minEdge, d);
            maxEdge = Math.max(maxEdge, d);
        }
        return minEdge > 8 && maxEdge / minEdge < 6.0;
    }

    private static boolean insideFrame(float[] cs, int w, int h, double margin) {
        for (int i = 0; i < 4; i++) {
            float x = cs[i * 2], y = cs[i * 2 + 1];
            if (!(x > margin && y > margin && x < w - margin && y < h - margin)) return false;
        }
        return true;
    }

    private static double ms(long t0Nanos) {
        return (System.nanoTime() - t0Nanos) / 1e6;
    }

}