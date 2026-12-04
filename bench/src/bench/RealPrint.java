package bench;

import com.dimerry.artrack.FeatureMatcher;
import com.dimerry.artrack.TrackParams;

import nu.pattern.OpenCV;

import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.MatOfPoint2f;
import org.opencv.core.Point;
import org.opencv.core.Scalar;
import org.opencv.core.Size;
import org.opencv.imgcodecs.Imgcodecs;
import org.opencv.imgproc.Imgproc;

import java.util.Locale;

/**
 * 真实照片版"打印件识别"自检：把一张真照片当成打印件，用已知单应把它贴到合成取景画面里，
 * 再跑与 App 完全相同的 {@link FeatureMatcher}，比较回传四角和真值的差。
 *
 * <p>用法：{@code ./run.sh-real /path/to/upright.jpg}（见 run-real.sh）。
 * 目的是在没有真机的情况下回答"框歪了是算法算错，还是目标模板/坐标映射不对"。</p>
 */
public final class RealPrint {

    /** 合成相机的焦距（按画面宽度比例），手机主摄大约 0.9~1.1 */
    private static final double FOCAL_RATIO = 0.95;
    /** poseQuad 里对画面做的等比缩放（等价于焦距缩放），真值自洽需要乘回去 */
    private static double lastPoseScale = 1;

    public static void main(String[] args) {
        OpenCV.loadLocally();
        String path = args.length > 0 ? args[0] : "print.jpg";
        boolean stale = args.length > 1 && "stale".equals(args[1]);

        Mat bgr = Imgcodecs.imread(path);
        if (bgr.empty()) {
            System.out.println("读不到 " + path);
            return;
        }
        Imgproc.cvtColor(bgr, bgr, Imgproc.COLOR_BGR2GRAY);
        Mat target = new Mat();
        double sc = 1600.0 / Math.max(bgr.cols(), bgr.rows());
        Imgproc.resize(bgr, target, new Size(Math.round(bgr.cols() * sc), Math.round(bgr.rows() * sc)));
        bgr.release();
        if (stale) {
            Mat r = new Mat();
            Core.rotate(target, r, Core.ROTATE_90_CLOCKWISE);
            target.release();
            target = r;
        }
        System.out.printf(Locale.US, "目标图 %dx%d%s%n", target.cols(), target.rows(),
                stale ? "（旋转 90° 模拟旧缓存）" : "");

        int hiW = 720, hiH = 960;
        double fx = hiW * FOCAL_RATIO;
        // 真值四角：由「真实 3D 平面位姿 + 针孔投影」生成，因此无约束单应也能完美表达，
        // 这样两路的差别只来自拟合噪声，而不是模型不自洽
        double[][] quadN = poseQuad(fx, hiW, hiH, target);
        fx *= lastPoseScale;    // 画面被等比放大过，等效焦距同比例放大
        System.out.printf(Locale.US, "quadN: (%.3f,%.3f) (%.3f,%.3f) (%.3f,%.3f) (%.3f,%.3f)%n",
                quadN[0][0], quadN[0][1], quadN[1][0], quadN[1][1],
                quadN[2][0], quadN[2][1], quadN[3][0], quadN[3][1]);

        TrackParams on = new TrackParams();
        on.planarPose = true;
        TrackParams off = new TrackParams();
        off.planarPose = false;
        FeatureMatcher mA = new FeatureMatcher(on);
        FeatureMatcher mB = new FeatureMatcher(off);
        mA.setFocalPx(fx);
        mB.setFocalPx(fx);
        mA.addTarget(target, "print", 0);
        mB.addTarget(target, "print", 0);

        Mat hi = render(target, quadN, hiW, hiH, true);
        Mat lo = render(target, quadN, 480, 640, true);
        double[][] expect = scaleQuad(quadN, hiW, hiH);

        if (args.length > 2 && "selfcheck".equals(args[2])) {
            selfCheck(fx, quadN, hiW, hiH, target);
        }
        System.out.printf(Locale.US, "合成取景：%dx%d  fx=%.0f px  画面噪声/模糊已加%n", hiW, hiH, fx);
        if (args.length > 1 && "seq".equals(args[args.length - 1])) {
            seq("约束开（6DoF）", mA, target, quadN, hiW, hiH);
            seq("约束关（原 8DoF）", mB, target, quadN, hiW, hiH);
        } else {
            run("约束开（6DoF）", mA, lo, hi, expect, hiW);
            run("约束关（原 8DoF）", mB, lo, hi, expect, hiW);
        }
        mA.release();
        mB.release();
        target.release();
    }

    /** 连拍 N 帧不同噪声：看四角"形状抖动"（长宽比标准差）和平均误差 */
    private static void seq(String label, FeatureMatcher fm, Mat target, double[][] quadN,
                            int hiW, int hiH) {
        double[][] expect = scaleQuad(quadN, hiW, hiH);
        double sumErr = 0, maxErr = 0, sumAsp = 0, sumAsp2 = 0;
        int hit = 0;
        final int frames = 24;
        for (int i = 0; i < frames; i++) {
            Mat hi = render(target, quadN, hiW, hiH, true);
            Mat lo = render(target, quadN, 480, 640, true);
            FeatureMatcher.ScanResult sr = fm.scan(lo, hi, -1, 2, i * 33L, false);
            hi.release();
            lo.release();
            if (sr.result == null || !sr.result.ok) continue;
            hit++;
            float[] c = sr.result.corners;
            double e = 0;
            for (int k = 0; k < 4; k++) {
                e += Math.hypot(c[k * 2] - expect[k][0], c[k * 2 + 1] - expect[k][1]);
            }
            e /= 4;
            sumErr += e;
            maxErr = Math.max(maxErr, e);
            double asp = Math.hypot(c[2] - c[0], c[3] - c[1])
                    / Math.hypot(c[6] - c[0], c[7] - c[1]);
            sumAsp += asp;
            sumAsp2 += asp * asp;
        }
        if (hit == 0) {
            System.out.printf(Locale.US, "%-14s 全部未命中%n", label);
            return;
        }
        double meanAsp = sumAsp / hit;
        double sdAsp = Math.sqrt(Math.max(0, sumAsp2 / hit - meanAsp * meanAsp));
        System.out.printf(Locale.US,
                "%-14s 命中%d/%d 平均角误差=%.1f px 最差=%.1f px 长宽比 %.4f±%.4f (抖动 %.2f%%)%n",
                label, hit, frames, sumErr / hit, maxErr, meanAsp, sdAsp, 100 * sdAsp / meanAsp);
    }

    private static void run(String label, FeatureMatcher fm, Mat lo, Mat hi,
                            double[][] expect, int hiW) {
        FeatureMatcher.ScanResult sr = fm.scan(lo, hi, -1, 2, 0L, false);
        if (sr.result == null || !sr.result.ok) {
            System.out.printf(Locale.US, "%-14s 未命中%n", label);
            return;
        }
        float[] c = sr.result.corners;
        double maxErr = 0;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            double dx = c[i * 2] - expect[i][0], dy = c[i * 2 + 1] - expect[i][1];
            double e = Math.hypot(dx, dy);
            maxErr = Math.max(maxErr, e);
            sb.append(String.format(Locale.US, " #%d=%.1f", i, e));
        }
        // 长宽比误差：约束的意义就是把这个压住
        double gotAspect = Math.hypot(c[2] - c[0], c[3] - c[1]) / Math.hypot(c[6] - c[0], c[7] - c[1]);
        double wantAspect = Math.hypot(expect[1][0] - expect[0][0], expect[1][1] - expect[0][1])
                / Math.hypot(expect[3][0] - expect[0][0], expect[3][1] - expect[0][1]);
        System.out.printf(Locale.US, "%-14s 内点=%3d 角误差%s  最大=%.1f px  长宽比 %.4f/%.4f (%.2f%%)%n",
                label, sr.result.inliers, sb, maxErr, gotAspect, wantAspect,
                100 * (gotAspect / wantAspect - 1));
    }

    /**
     * 由真实位姿手算打印件四角（归一化坐标）。
     *
     * <p>不用 solvePnP/projectPoints 反推：直接 R = Rz·Ry·Rx、p = K(RP+t)，
     * 这样真值一定和"已知长宽比 + fx 的针孔模型"自洽，两路对比才有意义。</p>
     */
    private static double[][] poseQuad(double fx, int w, int h, Mat target) {
        double rw = 1000, rh = 1000.0 * target.rows() / target.cols();
        double ax = Math.toRadians(16), ay = Math.toRadians(-9), az = Math.toRadians(6);
        // R = Rz * Ry * Rx
        double[][] rx = {{1, 0, 0}, {0, Math.cos(ax), -Math.sin(ax)}, {0, Math.sin(ax), Math.cos(ax)}};
        double[][] ry = {{Math.cos(ay), 0, Math.sin(ay)}, {0, 1, 0}, {-Math.sin(ay), 0, Math.cos(ay)}};
        double[][] rz = {{Math.cos(az), -Math.sin(az), 0}, {Math.sin(az), Math.cos(az), 0}, {0, 0, 1}};
        double[][] r = mul(rz, mul(ry, rx));
        double[][] plane = {{0, 0, 0}, {rw, 0, 0}, {rw, rh, 0}, {0, rh, 0}};
        double z0 = 2600;
        // 把光轴对准打印件中心：这样整体缩放（绕主点）不会把目标推出画面，
        // 也保证真值仍是"主点在画面中心"的针孔投影
        double[] oc = {rw / 2, rh / 2, 0};
        double[] rc = matVec(r, oc);
        double tx = -rc[0], ty = -rc[1], tz = z0 - rc[2];
        double cx = w / 2.0, cy = h / 2.0;
        double maxX = -1e9, maxY = -1e9, minX = 1e9, minY = 1e9;
        double[][] px = new double[4][2];
        for (int i = 0; i < 4; i++) {
            double x = plane[i][0], y = plane[i][1], z = plane[i][2];
            double X = r[0][0] * x + r[0][1] * y + r[0][2] * z + tx;
            double Y = r[1][0] * x + r[1][1] * y + r[1][2] * z + ty;
            double Z = r[2][0] * x + r[2][1] * y + r[2][2] * z + tz;
            px[i][0] = fx * X / Z + cx;
            px[i][1] = fx * Y / Z + cy;
            minX = Math.min(minX, px[i][0]); maxX = Math.max(maxX, px[i][0]);
            minY = Math.min(minY, px[i][1]); maxY = Math.max(maxY, px[i][1]);
        }
        // 在**像素空间**做等比缩放并居中（相似变换不破坏"针孔可见"的自洽性），
        // 最后再按各轴宽度归一化。注意不能在归一化空间里等比缩放：w≠h 会改变形状。
        double sp = Math.min(0.86 * w / (maxX - minX), 0.86 * h / (maxY - minY));
        lastPoseScale = sp;   // 把画面整体放大 sp 等价于焦距 ×sp，判据里的 fx 要跟着变
        // 只绕**主点**（画面中心）缩放：平移会把主点挪走，真值就不再是"主点在画面中心"的
        // 针孔投影，单应分解出来的两个旋转列会不正交——这是之前自检 dot=-0.065 的来源。
        double[][] q = new double[4][2];
        for (int i = 0; i < 4; i++) {
            q[i][0] = (cx + (px[i][0] - cx) * sp) / w;
            q[i][1] = (cy + (px[i][1] - cy) * sp) / h;
        }
        return q;
    }

    private static double[] matVec(double[][] m, double[] v) {
        double[] o = new double[3];
        for (int i = 0; i < 3; i++) o[i] = m[i][0] * v[0] + m[i][1] * v[1] + m[i][2] * v[2];
        return o;
    }

    private static double[][] mul(double[][] a, double[][] b) {
        double[][] c = new double[3][3];
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                for (int k = 0; k < 3; k++) c[i][j] += a[i][k] * b[k][j];
            }
        }
        return c;
    }

    /** 自检：真值单应本身就应该满足 6 自由度模型，分解再重建应当几乎不变 */
    private static void selfCheck(double fx, double[][] quadN, int w, int h, Mat target) {
        MatOfPoint2f src = new MatOfPoint2f(
                new Point(0, 0), new Point(target.cols(), 0),
                new Point(target.cols(), target.rows()), new Point(0, target.rows()));
        MatOfPoint2f dst = new MatOfPoint2f(
                new Point(quadN[0][0] * w, quadN[0][1] * h),
                new Point(quadN[1][0] * w, quadN[1][1] * h),
                new Point(quadN[2][0] * w, quadN[2][1] * h),
                new Point(quadN[3][0] * w, quadN[3][1] * h));
        Mat hm = Imgproc.getPerspectiveTransform(src, dst);
        double[] hh = new double[9];
        hm.get(0, 0, hh);
        double cx = w / 2.0, cy = h / 2.0;
        double[] kinv = {1 / fx, 0, -cx / fx, 0, 1 / fx, -cy / fx, 0, 0, 1};
        double[] m = mul3(kinv, hh);
        double[] c1 = {m[0], m[3], m[6]};
        double[] c2 = {m[1], m[4], m[7]};
        double[] c3 = {m[2], m[5], m[8]};
        double n1 = Math.hypot(Math.hypot(c1[0], c1[1]), c1[2]);
        double n2 = Math.hypot(Math.hypot(c2[0], c2[1]), c2[2]);
        double lambda = 2.0 / (n1 + n2);
        if (c3[2] * lambda < 0) lambda = -lambda;
        double[] t3 = {c3[0] * lambda, c3[1] * lambda, c3[2] * lambda};
        double[] r1 = {c1[0] * lambda, c1[1] * lambda, c1[2] * lambda};
        double rn1 = Math.hypot(Math.hypot(r1[0], r1[1]), r1[2]);
        for (int i = 0; i < 3; i++) r1[i] /= rn1;
        double[] r2 = {c2[0] * lambda, c2[1] * lambda, c2[2] * lambda};
        double d12 = r1[0] * r2[0] + r1[1] * r2[1] + r1[2] * r2[2];
        for (int i = 0; i < 3; i++) r2[i] -= d12 * r1[i];
        double rn2 = Math.hypot(Math.hypot(r2[0], r2[1]), r2[2]);
        for (int i = 0; i < 3; i++) r2[i] /= rn2;
        double[] hc = {r1[0], r2[0], t3[0], r1[1], r2[1], t3[1], r1[2], r2[2], t3[2]};
        double[] k = {fx, 0, cx, 0, fx, cy, 0, 0, 1};
        double[] hr = mul3(k, hc);
        System.out.printf(Locale.US, "SELFCHECK |c1|=%.6f |c2|=%.6f dot=%.6f%n", n1, n2, d12);
        float[] b = new float[8];
        float[] a = new float[8];
        project(hh, target.cols(), target.rows(), b);
        project(hr, target.cols(), target.rows(), a);
        for (int i = 0; i < 4; i++) {
            System.out.printf(Locale.US, "  corner#%d  before=(%.1f,%.1f) after=(%.1f,%.1f) d=%.2f%n",
                    i, b[i * 2], b[i * 2 + 1], a[i * 2], a[i * 2 + 1],
                    Math.hypot(a[i * 2] - b[i * 2], a[i * 2 + 1] - b[i * 2 + 1]));
        }
        src.release(); dst.release(); hm.release();
    }

    private static void project(double[] hh, double w, double h, float[] out) {
        double[][] p = {{0, 0}, {w, 0}, {w, h}, {0, h}};
        for (int i = 0; i < 4; i++) {
            double X = hh[0] * p[i][0] + hh[1] * p[i][1] + hh[2];
            double Y = hh[3] * p[i][0] + hh[4] * p[i][1] + hh[5];
            double W = hh[6] * p[i][0] + hh[7] * p[i][1] + hh[8];
            out[i * 2] = (float) (X / W);
            out[i * 2 + 1] = (float) (Y / W);
        }
    }

    private static double[] mul3(double[] a, double[] b) {
        double[] r = new double[9];
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                r[i * 3 + j] = a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j];
            }
        }
        return r;
    }

    private static double[][] scaleQuad(double[][] q, int w, int h) {
        double[][] out = new double[4][2];
        for (int i = 0; i < 4; i++) {
            out[i][0] = q[i][0] * w;
            out[i][1] = q[i][1] * h;
        }
        return out;
    }

    /** 把打印件按归一化四角贴到带纹理的"桌面"上，返回灰度帧 */
    private static Mat render(Mat print, double[][] quadN, int w, int h, boolean blur) {
        Mat frame = desk(w, h);
        MatOfPoint2f src = new MatOfPoint2f(
                new Point(0, 0), new Point(print.cols() - 1, 0),
                new Point(print.cols() - 1, print.rows() - 1), new Point(0, print.rows() - 1));
        double[][] q = scaleQuad(quadN, w, h);
        MatOfPoint2f dst = new MatOfPoint2f(
                new Point(q[0][0], q[0][1]), new Point(q[1][0], q[1][1]),
                new Point(q[2][0], q[2][1]), new Point(q[3][0], q[3][1]));
        Mat hmat = Imgproc.getPerspectiveTransform(src, dst);
        Mat warped = new Mat();
        Imgproc.warpPerspective(print, warped, hmat, new Size(w, h), Imgproc.INTER_LINEAR,
                Core.BORDER_TRANSPARENT, new Scalar(0));
        // 只把打印件区域盖上去（warpPerspective 的 BORDER_TRANSPARENT 对灰度不生效）
        Mat mask = new Mat(h, w, CvType.CV_8UC1, new Scalar(0));
        Mat white = new Mat(print.rows(), print.cols(), CvType.CV_8UC1, new Scalar(255));
        Imgproc.warpPerspective(white, mask, hmat, new Size(w, h));
        warped.copyTo(frame, mask);
        if (blur) {
            Imgproc.GaussianBlur(frame, frame, new Size(5, 5), 1.1);
            // 传感器噪声 + 运动模糊：让无约束单应有机会被噪声拟合成"被拉歪的矩形"
            Mat noise = new Mat(h, w, CvType.CV_8UC1);
            Core.randn(noise, 0, 12);
            Core.add(frame, noise, frame);
            noise.release();
            // 下半部分重度模糊（模拟手抖/失焦）：内点集中在上半，下半四角全靠外推，
            // 8 自由度单应最容易在这里"外推"出剪切；6 自由度约束应当更稳
            int cut = (int) (h * 0.58);
            Mat low = frame.submat(cut, h, 0, w);
            Imgproc.GaussianBlur(low, low, new Size(21, 21), 6);
            low.release();
        }
        src.release();
        dst.release();
        hmat.release();
        warped.release();
        mask.release();
        white.release();
        return frame;
    }

    /** 合成一张木纹桌面（低频噪声 + 渐变），保证打印件之外也有可匹配的纹理干扰 */
    private static Mat desk(int w, int h) {
        Mat n = new Mat(h, w, CvType.CV_8UC1);
        Core.randu(n, 40, 120);
        Imgproc.GaussianBlur(n, n, new Size(9, 9), 0);
        Mat grad = new Mat(h, w, CvType.CV_8UC1);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                double v = 70 + 30 * (x / (double) w) + 20 * Math.sin(y * 0.02);
                grad.put(y, x, (byte) Math.max(0, Math.min(255, v)));
            }
        }
        Core.addWeighted(n, 0.6, grad, 0.4, 0, n);
        grad.release();
        return n;
    }
}
