package bench;

import com.dimerry.artrack.FeatureMatcher;
import com.dimerry.artrack.RotationMath;
import com.dimerry.artrack.TrackParams;
import com.dimerry.artrack.TrackerEngine;

import nu.pattern.OpenCV;

import org.opencv.core.Mat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 离线回放基准：同一段合成序列上跑不同参数组合，输出锁定率、角点误差、抖动与分阶段耗时。
 *
 * <p>用法：{@code ./run.sh --profile=new,newNone,newLines,newAuto --frames=360 --targets=1}</p>
 */
public final class BenchMain {

    public static void main(String[] args) {
        OpenCV.loadLocally();
        Map<String, String> o = parse(args);

        if (o.containsKey("selftest")) {
            selfTestRotation();
            return;
        }

        int frames = intOpt(o, "frames", 360);
        int targets = intOpt(o, "targets", 1);
        int seed = intOpt(o, "seed", 7);
        trace = o.containsKey("trace");
        ABSENT = o.containsKey("absent");
        int fw = intOpt(o, "w", 1280);
        int fh = intOpt(o, "h", 960);
        String[] profiles = o.getOrDefault("profile",
                "new,newNone,newLines,newAuto")
                .split(",");

        Synth synth = new Synth(seed, frames, fw, fh, 960, 720);
        synth.hard = o.containsKey("hard");
        synth.shrink = o.containsKey("shrink");
        if (o.containsKey("px")) synth.sizeFrac = Double.parseDouble(o.get("px"));
        System.out.printf(Locale.US,
                "场景: %dx%d 帧数=%d 目标数=%d seed=%d  (角点误差单位: 输出帧像素, 高分辨率长边 %d)%n%n",
                fw, fh, frames, targets, seed, 960);
        System.out.printf(Locale.US, "%-8s %7s %6s %7s %7s %7s %7s %6s  %s%n",
                "profile", "hits", "lock", "rmse(bias)", "p95", "max", "tail", "jitter", "track%", "单帧耗时");
        System.out.println("--------------------------------------------------------------------------------------------------");

        for (String prof : profiles) {
            TrackParams p = profile(prof.trim());
            applyOverrides(p, o);
            Metrics m = run(synth, p, targets, frames);
            print(prof.trim(), m);
        }
    }

    private static TrackParams profile(String name) {
        if (name.equals("new")) return new TrackParams();
        TrackParams p = TrackParams.legacy();
        switch (name) {
            case "legacy":
                break;
            // 与 App 默认参数完全一致，只换角点精化方式：这才是 lines 的公平对照
            case "newLines":
                return withRefine(new TrackParams(), TrackParams.RefineMode.LINES);
            case "newNone":
                return withRefine(new TrackParams(), TrackParams.RefineMode.NONE);
            case "newAuto":
                return withRefine(new TrackParams(), TrackParams.RefineMode.AUTO);
            case "new":
                // App 当前默认参数
                return new TrackParams();
            case "smallOff": {          // 关掉小目标放宽，作为对照
                TrackParams q = new TrackParams();
                q.trackSmallRelax = false;
                return q;
            }
            case "verify": {            // 跟踪期定期 ORB 校验（15 帧一次）
                TrackParams q = new TrackParams();
                q.verifyEvery = 15;
                return q;
            }
            case "verifyOff": {         // 关掉校验，作为对照
                TrackParams q = new TrackParams();
                q.verifyEvery = 0;
                return q;
            }
            case "drift": {             // 故意关掉重播种：让光流自己漂，作为漂移对照
                TrackParams q = new TrackParams();
                q.verifyEvery = 0;
                q.reseedEvery = 100000;
                q.nccReseedFrames = 0;
                return q;
            }
            case "driftVerify": {       // 同样不重播种，但每 15 帧用 ORB 拉一次
                TrackParams q = new TrackParams();
                q.verifyEvery = 15;
                q.reseedEvery = 100000;
                q.nccReseedFrames = 0;
                return q;
            }
            case "noNcc": {              // 关掉 NCC 门控：量 ECC 模板校验的开销
                TrackParams q = new TrackParams();
                q.nccGate = false;
                return q;
            }
            case "verify1": {           // 每帧都校验：用来量单次校验的真实开销
                TrackParams q = new TrackParams();
                q.verifyEvery = 1;
                return q;
            }
            case "roi":
                p.roiFlow = true;
                break;
            case "merged":
                p.mergedMatch = true;
                break;
            case "speed":
                p.roiFlow = true;
                p.mergedMatch = true;
                break;
            case "idle":
                p.idleAfterMs = 1500;
                p.idleIntervalMs = 100;
                break;
            case "ncc":
                p.nccGate = true;
                p.quadrantGate = true;
                p.maxTrackMiss = 2;
                p.reseedEvery = 180;
                p.nccReseedFrames = 3;
                break;
            case "geom":
                p.refineMode = TrackParams.RefineMode.NONE;
                break;
            case "refineAuto":
                p.nccGate = true;
                p.quadrantGate = true;
                p.maxTrackMiss = 2;
                p.reseedEvery = 180;
                p.nccReseedFrames = 3;
                p.refineMode = TrackParams.RefineMode.AUTO;
                break;
            case "refineNone":
                p.nccGate = true;
                p.quadrantGate = true;
                p.maxTrackMiss = 2;
                p.reseedEvery = 180;
                p.nccReseedFrames = 3;
                p.refineMode = TrackParams.RefineMode.NONE;
                break;
            case "refineLines":
                p.nccGate = true;
                p.quadrantGate = true;
                p.maxTrackMiss = 2;
                p.reseedEvery = 180;
                p.nccReseedFrames = 3;
                p.refineMode = TrackParams.RefineMode.LINES;
                break;
            case "lines":
                p.refineMode = TrackParams.RefineMode.LINES;
                break;
            case "auto":
                p.nccGate = true;
                p.quadrantGate = true;
                p.maxTrackMiss = 2;
                p.reseedEvery = 180;
                p.nccReseedFrames = 3;
                p.refineMode = TrackParams.RefineMode.AUTO;
                break;
            case "full":
                p.idleAfterMs = 1500;
                p.idleIntervalMs = 100;
                p.reseedEvery = 180;
                p.nccReseedFrames = 3;
                p.roiFlow = true;
                p.mergedMatch = true;
                p.nccGate = true;
                p.quadrantGate = true;
                p.maxTrackMiss = 2;
                p.refineMode = TrackParams.RefineMode.AUTO;
                break;
            default:
                throw new IllegalArgumentException("未知 profile: " + name);
        }
        return p;
    }

    private static TrackParams withRefine(TrackParams p, TrackParams.RefineMode m) {
        p.refineMode = m;
        return p;
    }

    private static void applyOverrides(TrackParams p, Map<String, String> o) {
        p.tplLongSide = intOpt(o, "tplSide", p.tplLongSide);
        p.hiLongSide = intOpt(o, "hiSide", p.hiLongSide);
        p.matchLongSide = intOpt(o, "matchSide", p.matchLongSide);
        p.reseedEvery = intOpt(o, "reseed", p.reseedEvery);
        p.targetLevels = intOpt(o, "targetLevels", p.targetLevels);
        p.targetLevelsDeep = intOpt(o, "targetLevelsDeep", p.targetLevelsDeep);
        if (o.containsKey("nccMin")) p.nccMin = Float.parseFloat(o.get("nccMin"));
        if (o.containsKey("smallArea")) p.smallTrackArea = Float.parseFloat(o.get("smallArea"));
        if (o.containsKey("nccReseed")) p.nccReseedFrames = intOpt(o, "nccReseed", p.nccReseedFrames);
        if (o.containsKey("smallPts")) p.minTrackPtsSmall = intOpt(o, "smallPts", p.minTrackPtsSmall);
        if (o.containsKey("minInliers")) p.minInliers = intOpt(o, "minInliers", p.minInliers);
        p.searchHiAfterMs = intOpt(o, "searchHiAfterMs", p.searchHiAfterMs);
        if (o.containsKey("noIdle")) { p.idleAfterMs = 0; }
    }

    static final class Metrics {
        int frames, processed, hits, lockFrame = -1, lost, trackFrames, orbs;
        double rmse, p95, max, jitter;
        double biasX, biasY, sumBiasX, sumBiasY;
        double scanMs = -1, trackMs = -1, tailRmse;
        double sumScanMs, sumTrackMs;
        int outOfFrame;
        int nScan, nTrack;
        double[] stage = new double[6];
        int targetsHitWrong;
    }

    private static boolean trace = false;
    private static boolean ABSENT = false;

    private static Metrics run(Synth synth, TrackParams p, int targets, int frames) {
        Metrics m = new Metrics();
        m.frames = frames;

        FeatureMatcher fm = new FeatureMatcher(p);
        TrackerEngine eng = new TrackerEngine(p, fm);
        boolean absent = ABSENT;
        if (absent) {
            // 画面里没有库内目标：测纯扫描态的开销与空闲降频
            fm.addTarget(new Synth(9999, 4, synth.fw, synth.fh, 960, 720).template(), "target-0", 0);
        } else {
            fm.addTarget(synth.template(), "target-0", 0);
        }
        for (int k = 1; k < targets; k++) {
            Synth other = new Synth(1000 + k * 7, 4, synth.fw, synth.fh, 960, 720);
            fm.addTarget(other.template(), "target-" + k, k);
        }

        int preferred = -1;
        int missRun = 0;
        List<Double> errs = new ArrayList<>();
        List<double[]> stageSamples = new ArrayList<>();
        List<float[]> staticCenters = new ArrayList<>();
        boolean staticPrev = false;

        for (int i = 0; i < frames; i++) {
            long ts = i * 33L;
            if (!eng.shouldScan(preferred, ts)) continue;
            Mat f = synth.frame(i);
            FeatureMatcher.ScanResult sr = eng.process(f, 0, ts, preferred, 2);
            m.processed++;

            boolean ok = sr.storeIdx == 0 && sr.result != null && sr.result.ok;
            {
                double[] st = {sr.stats.prepMs, sr.stats.orbMs, sr.stats.matchMs,
                        sr.stats.trackMs, sr.stats.alignMs, sr.stats.refineMs};
                stageSamples.add(st);
                if (sr.tracked) {
                    m.sumTrackMs += st[0] + st[3];
                    m.nTrack++;
                } else {
                    m.sumScanMs += st[0] + st[1] + st[2] + st[4] + st[5];
                    m.nScan++;
                }
            }
            float[] gt = synth.gtCorners(i);
            float s = sr.frameW > 0 ? sr.frameW / (float) synth.fw : 1f;

            if (ok) {
                if (m.lockFrame < 0) m.lockFrame = i;
                m.hits++;
                missRun = 0;
                preferred = 0;
                // 只有目标完整在画面内时才计入误差：四角出框后单应只能外推，
                // 那部分误差是几何决定的，任何算法都救不了，混进来会掩盖真实差异
                if (gtInside(gt, synth.fw, synth.fh, 5)) {
                    double err = cornerError(sr.result.corners, gt, s);
                    errs.add(err);
                    m.sumBiasX += signedBiasX(sr.result.corners, gt, s);
                    m.sumBiasY += signedBiasY(sr.result.corners, gt, s);
                } else {
                    m.outOfFrame++;
                }
                if (sr.tracked) m.trackFrames++; else m.orbs++;


                if (synth.isStatic(i) && staticPrev) {
                    float cx = quadCenterX(sr.result.corners), cy = quadCenterY(sr.result.corners);
                    staticCenters.add(new float[]{i, cx, cy});
                    if (trace) {
                        System.out.printf(Locale.US, "  static i=%d ok=%b tracked=%b err=%.2f center=(%.1f,%.1f)%n",
                                i, ok, sr.tracked, cornerError(sr.result.corners, gt, s), cx, cy);
                    }
                }
                staticPrev = synth.isStatic(i);
            } else {
                if (m.lockFrame >= 0) m.lost++;
                missRun++;
                if (missRun > 20) preferred = -1;
                staticPrev = false;
            }
            if (sr.storeIdx >= 0 && sr.storeIdx != 0) m.targetsHitWrong++;
        }

        m.scanMs = m.nScan == 0 ? -1 : m.sumScanMs / m.nScan;
        m.trackMs = m.nTrack == 0 ? -1 : m.sumTrackMs / m.nTrack;
        m.biasX = m.hits == 0 ? 0 : m.sumBiasX / m.hits;
        m.biasY = m.hits == 0 ? 0 : m.sumBiasY / m.hits;
        m.rmse = rmse(errs);
        m.tailRmse = errs.isEmpty() ? 0 : rmse(errs.subList(errs.size() * 3 / 4, errs.size()));
        m.p95 = percentile(errs, 0.95);
        m.max = 0;
        for (double d : errs) m.max = Math.max(m.max, d);
        m.jitter = jitter(staticCenters);
        for (double[] st : stageSamples) {
            for (int k = 0; k < 6; k++) m.stage[k] += st[k];
        }
        int n = Math.max(1, stageSamples.size());
        for (int k = 0; k < 6; k++) m.stage[k] /= n;
        return m;
    }

    private static void print(String name, Metrics m) {
        double hitRate = m.processed == 0 ? 0 : 100.0 * m.hits / m.processed;
        double trackPct = m.hits == 0 ? 0 : 100.0 * m.trackFrames / m.hits;
        System.out.printf(Locale.US,
                "%-8s %3d/%-3d %5d %6.2f(%+.2f,%+.2f) %6.2f %6.2f %6.2f %6.2f %4.0f%%  scan %6.2fms  track %6.2fms  (hit %.1f%%)%n",
                name, m.hits, m.processed, m.lockFrame, m.rmse, m.biasX, m.biasY, m.p95, m.max, m.tailRmse, m.jitter, trackPct,
                m.scanMs, m.trackMs, hitRate);
    }

    // ======================= 数值工具 =======================

    private static boolean gtInside(float[] c, int w, int h, double m) {
        for (int i = 0; i < 4; i++) {
            float x = c[i * 2], y = c[i * 2 + 1];
            if (!(x > m && y > m && x < w - m && y < h - m)) return false;
        }
        return true;
    }

    private static double cornerError(float[] c, float[] gt, float s) {
        double sum = 0;
        for (int i = 0; i < 4; i++) {
            double dx = c[i * 2] / s - gt[i * 2];
            double dy = c[i * 2 + 1] / s - gt[i * 2 + 1];
            sum += Math.hypot(dx, dy);
        }
        return sum / 4.0;
    }

    private static double signedBiasX(float[] c, float[] gt, float s) {
        double sum = 0;
        for (int i = 0; i < 4; i++) sum += c[i * 2] / s - gt[i * 2];
        return sum / 4.0;
    }

    private static double signedBiasY(float[] c, float[] gt, float s) {
        double sum = 0;
        for (int i = 0; i < 4; i++) sum += c[i * 2 + 1] / s - gt[i * 2 + 1];
        return sum / 4.0;
    }

    private static float quadCenterX(float[] c) {
        return (c[0] + c[2] + c[4] + c[6]) / 4f;
    }

    private static float quadCenterY(float[] c) {
        return (c[1] + c[3] + c[5] + c[7]) / 4f;
    }

    private static double rmse(List<Double> v) {
        if (v.isEmpty()) return 0;
        double s = 0;
        for (double d : v) s += d * d;
        return Math.sqrt(s / v.size());
    }

    private static double percentile(List<Double> v, double p) {
        if (v.isEmpty()) return 0;
        Double[] a = v.toArray(new Double[0]);
        Arrays.sort(a);
        int idx = (int) Math.min(a.length - 1, Math.max(0, Math.round(p * a.length) - 1));
        return a[idx];
    }

    /** 静止片段上四边形中心的逐帧抖动（GT 在该片段几乎不动，位移即可当抖动） */
    private static double jitter(List<float[]> centers) {
        if (centers.size() < 3) return 0;
        double s = 0;
        int n = 0;
        double mx = 0;
        for (int i = 1; i < centers.size(); i++) {
            float[] a = centers.get(i), b = centers.get(i - 1);
            // 只比较相邻帧：静止片段之间隔着大段运动，跨段相减会得到假抖动
            if (a[0] != b[0] + 1) continue;
            double d = Math.hypot(a[1] - b[1], a[2] - b[2]);
            mx = Math.max(mx, d);
            s += d;
            n++;
        }
        if (System.getProperty("jitterDebug") != null && mx > 0) {
            System.out.printf(Locale.US, "  jitter n=%d mean=%.2f max=%.2f%n", n, s / Math.max(1, n), mx);
        }
        return n == 0 ? 0 : s / n;
    }

    private static Map<String, String> parse(String[] args) {
        Map<String, String> m = new TreeMap<>();
        for (String a : args) {
            if (a.startsWith("--")) {
                int eq = a.indexOf('=');
                if (eq > 0) m.put(a.substring(2, eq), a.substring(eq + 1));
                else m.put(a.substring(2), "1");
            }
        }
        return m;
    }

    private static int intOpt(Map<String, String> o, String k, int d) {
        try {
            return Integer.parseInt(o.getOrDefault(k, String.valueOf(d)));
        } catch (NumberFormatException e) {
            return d;
        }
    }

    // ======================= 陀螺仪预测的数学自检 =======================

    /**
     * 用一组 3D 点验证 H = K R K^-1 的推导与符号：
     * 相机转过 R 之后，同一个 3D 点应该落在 K R K^-1 预测的位置上。
     */
    private static void selfTestRotation() {
        double f = 880, cx = 640, cy = 480;
        double[] k = RotationMath.cameraK(f, cx, cy);
        double[] r = RotationMath.expMap(0.05, -0.08, 0.02, 1.0);

        double[][] pts3d = {{-0.2, -0.1, 1.0}, {0.3, 0.15, 1.2}, {0.0, 0.25, 0.8}, {0.25, -0.2, 1.5}};
        double[] h = RotationMath.homographyFromRotation(r, k);
        double maxErr = 0;
        for (double[] x : pts3d) {
            double[] p0 = project(k, x);
            double[] xr = apply(r, x);
            double[] p1 = project(k, xr);
            double[] pred = applyH(h, p0);
            maxErr = Math.max(maxErr, Math.hypot(pred[0] - p1[0], pred[1] - p1[1]));
        }
        System.out.printf(Locale.US, "旋转预测自检: 最大像素误差 %.2e px%n", maxErr);

        double[] m = RotationMath.expMap(0.1, 0.2, -0.05, 0.5);
        double[] back = RotationMath.expMap(-0.1, -0.2, 0.05, 0.5);
        double[] id = RotationMath.mul3(m, back);
        double off = Math.max(Math.abs(id[0] - 1), Math.max(Math.abs(id[4] - 1), Math.abs(id[8] - 1)));
        System.out.printf(Locale.US, "旋转可逆自检: 单位阵最大偏差 %.2e%n", off);

        // 机体坐标系 -> 相机坐标系 的共轭：绕机体 y 轴的偏航，应变成绕相机 -y 轴
        double[] yaw = RotationMath.expMap(0, 0.3, 0, 1.0);
        double[] cam = RotationMath.bodyToCamera(yaw);
        double[] axis = rodriguesAxis(cam);
        System.out.printf(Locale.US, "bodyToCamera 轴: (%.3f, %.3f, %.3f)%n",
                axis[0], axis[1], axis[2]);
        if (maxErr > 1e-6) {
            throw new IllegalStateException("旋转预测自检失败");
        }
    }

    private static double[] project(double[] k, double[] x) {
        double u = k[0] * x[0] + k[1] * x[1] + k[2] * x[2];
        double v = k[3] * x[0] + k[4] * x[1] + k[5] * x[2];
        double w = k[6] * x[0] + k[7] * x[1] + k[8] * x[2];
        return new double[]{u / w, v / w};
    }

    private static double[] apply(double[] m, double[] x) {
        return new double[]{
                m[0] * x[0] + m[1] * x[1] + m[2] * x[2],
                m[3] * x[0] + m[4] * x[1] + m[5] * x[2],
                m[6] * x[0] + m[7] * x[1] + m[8] * x[2]};
    }

    private static double[] applyH(double[] h, double[] p) {
        double w = h[6] * p[0] + h[7] * p[1] + h[8];
        return new double[]{
                (h[0] * p[0] + h[1] * p[1] + h[2]) / w,
                (h[3] * p[0] + h[4] * p[1] + h[5]) / w};
    }

    private static double[] rodriguesAxis(double[] r) {
        double tr = r[0] + r[4] + r[8];
        double theta = Math.acos(Math.max(-1, Math.min(1, (tr - 1) / 2)));
        double s = 2 * Math.sin(theta);
        return new double[]{(r[7] - r[5]) / s, (r[2] - r[6]) / s, (r[3] - r[1]) / s};
    }
}