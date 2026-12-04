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
 * "最近命中优先"自检：造 N 个互不相同的目标，验证
 * <ol>
 *   <li>冷启动整库轮转能在有限帧内命中；</li>
 *   <li>命中过的目标，下一轮（哪怕中间看过别处）1~2 帧内就能重新确认。</li>
 * </ol>
 *
 * <p>用法：{@code ./run-mru（不带参数，默认 40 个目标）}</p>
 */
public final class MruTest {

    private static final int N = 40;
    private static final int HIW = 720, HIH = 960;

    public static void main(String[] args) {
        OpenCV.loadLocally();
        String imgA = args.length > 0 ? args[0] : "printA.jpg";
        String imgB = args.length > 1 ? args[1] : "printB.jpg";
        Mat a = gray(imgA);
        Mat b = gray(imgB);
        if (a.empty() || b.empty()) {
            System.out.println("读不到输入图：" + imgA + " / " + imgB);
            return;
        }
        TrackParams p = new TrackParams();
        FeatureMatcher fm = new FeatureMatcher(p);
        // 先塞一堆合成的干扰目标（模拟"库里还有上百张别的照片"）
        for (int i = 0; i < N - 2; i++) {
            Mat t = texture(i, 400, 300);
            fm.addTarget(t, "t" + i, i);
            t.release();
        }
        int idxA = N - 2, idxB = N - 1;
        fm.addTarget(a, "A", idxA);
        fm.addTarget(b, "B", idxB);
        System.out.println("目标数 " + fm.targetCount() + "（A=#" + idxA + " B=#" + idxB + "）");

        Mat empty = desk(HIW, HIH), emptyLo = desk(480, 640);
        Mat fa = render(a, HIW, HIH), faLo = render(a, 480, 640);
        Mat fb = render(b, HIW, HIH), fbLo = render(b, 480, 640);

        int cold = firstHit(fm, faLo, fa, 60, 0);
        System.out.printf(Locale.US, "冷启动命中 A：第 %d 帧%s%n", cold,
                cold < 60 ? "" : "（没命中！）");

        int lookAway = 0;
        for (int i = 0; i < 6; i++) {
            FeatureMatcher.ScanResult sr = fm.scan(emptyLo, empty, -1, 4, 5000L + i * 50L, false);
            if (sr.result != null && sr.result.ok) lookAway++;
        }
        System.out.println("看别处 6 帧误命中 " + lookAway + " 次");

        int again = firstHit(fm, faLo, fa, 20, 9000);
        System.out.printf(Locale.US, "回到 A：第 %d 帧重新确认%s%n", again,
                again <= 2 ? "（最近命中优先生效）" : "（没用上最近命中，需要检查 pickTargets）");

        int switchB = firstHit(fm, fbLo, fb, 60, 12000);
        System.out.printf(Locale.US, "换到 B：第 %d 帧命中%s%n", switchB,
                switchB < 60 ? "" : "（轮转被饿死？）");

        int backA = firstHit(fm, faLo, fa, 20, 16000);
        System.out.printf(Locale.US, "再回 A：第 %d 帧重新确认%n", backA);
        System.out.println((cold < 60 && again <= 2 && switchB < 60 && backA <= 2) ? "PASS" : "FAIL");
        fm.release();
    }

    private static Mat gray(String path) {
        Mat bgr = Imgcodecs.imread(path);
        if (bgr.empty()) return bgr;
        Mat g = new Mat();
        Imgproc.cvtColor(bgr, g, Imgproc.COLOR_BGR2GRAY);
        bgr.release();
        Mat scaled = new Mat();
        double s = 960.0 / Math.max(g.cols(), g.rows());
        Imgproc.resize(g, scaled, new Size(Math.round(g.cols() * s), Math.round(g.rows() * s)));
        g.release();
        return scaled;
    }

    private static int firstHit(FeatureMatcher fm, Mat lo, Mat hi, int limit, long t0) {
        for (int f = 0; f < limit; f++) {
            FeatureMatcher.ScanResult sr = fm.scan(lo, hi, -1, 4, t0 + f * 50L, false);
            if (sr.result != null && sr.result.ok) return f + 1;
        }
        return limit;
    }

    /** 每个 seed 一张纹理不同的"打印照片" */
    private static Mat texture(int seed, int w, int h) {
        Mat m = new Mat(h, w, CvType.CV_8UC1);
        Core.randu(m, 30, 225);
        Imgproc.GaussianBlur(m, m, new Size(5, 5), 0);
        java.util.Random r = new java.util.Random(seed * 7919L);
        for (int i = 0; i < 14; i++) {
            int x = r.nextInt(w - 40), y = r.nextInt(h - 30);
            int ww = 20 + r.nextInt(60), hh = 15 + r.nextInt(50);
            int v = 20 + r.nextInt(200);
            Imgproc.rectangle(m, new Point(x, y), new Point(x + ww, y + hh), new Scalar(v), -1);
        }
        Imgproc.putText(m, "#" + seed, new Point(12, h - 18),
                Imgproc.FONT_HERSHEY_SIMPLEX, 0.8, new Scalar(255), 2);
        return m;
    }

    private static Mat desk(int w, int h) {
        Mat n = new Mat(h, w, CvType.CV_8UC1);
        Core.randu(n, 40, 120);
        Imgproc.GaussianBlur(n, n, new Size(9, 9), 0);
        return n;
    }

    private static Mat render(Mat print, int w, int h) {
        Mat frame = desk(w, h);
        MatOfPoint2f src = new MatOfPoint2f(
                new Point(0, 0), new Point(print.cols() - 1, 0),
                new Point(print.cols() - 1, print.rows() - 1), new Point(0, print.rows() - 1));
        MatOfPoint2f dst = new MatOfPoint2f(
                new Point(0.08 * w, 0.20 * h), new Point(0.90 * w, 0.16 * h),
                new Point(0.92 * w, 0.95 * h), new Point(0.06 * w, 0.93 * h));
        Mat hmat = Imgproc.getPerspectiveTransform(src, dst);
        Mat warped = new Mat();
        Imgproc.warpPerspective(print, warped, hmat, new Size(w, h));
        Mat mask = new Mat(h, w, CvType.CV_8UC1, new Scalar(0));
        Mat white = new Mat(print.rows(), print.cols(), CvType.CV_8UC1, new Scalar(255));
        Imgproc.warpPerspective(white, mask, hmat, new Size(w, h));
        warped.copyTo(frame, mask);
        src.release();
        dst.release();
        hmat.release();
        warped.release();
        mask.release();
        white.release();
        return frame;
    }
}
