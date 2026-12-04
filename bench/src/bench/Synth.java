package bench;

import com.dimerry.artrack.Homog;

import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.Point;
import org.opencv.core.Scalar;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;

import java.util.Random;

/**
 * 合成测试场景：一张"打印照片"（程序生成的强纹理图）在桌面背景上做手持运动。
 *
 * <p>位姿由参数化的单应给出，因此每帧的四角真值是精确已知的 —— 这正是离线评测
 * 需要的东西：不需要人工标注，也不受设备差异影响。</p>
 */
public final class Synth {

    public final int fw, fh;
    public final int tw, th;
    public final int frames;

    private final Mat template;
    private final Mat background;
    private final Mat noiseTex;
    private final Mat paperMaskBase;
    private final Mat warped = new Mat();
    private final Mat paperMask = new Mat();
    private final Mat frameBuf = new Mat();
    private final Mat blurBuf = new Mat();
    private final Mat kernel = new Mat();
    /** 硬场景：更强模糊/噪声/透视，并让照片周期性移出画面 */
    public boolean hard = false;
    /** 目标在画面中的宽度占比（调小 = 拉远） */
    public double sizeFrac = 0.60;
    /**
     * 匀速拉远场景：画面几乎不动，目标从占宽 0.55 一路缩到 0.09。
     * 用来验证"目标变小但画面变化不大时别丢锁"。
     */
    public boolean shrink = false;

    public Synth(long seed, int frames, int fw, int fh, int tw, int th) {
        this.frames = frames;
        this.fw = fw;
        this.fh = fh;
        this.tw = tw;
        this.th = th;
        this.template = buildTemplate(seed + 17, tw, th);
        this.background = buildBackground(seed + 31);
        this.noiseTex = buildNoise(seed + 53);
        this.paperMaskBase = new Mat(th, tw, CvType.CV_8UC1, new Scalar(255));
        frameBuf.create(fh, fw, CvType.CV_8UC1);
    }

    public Mat template() {
        Mat t = new Mat();
        template.copyTo(t);
        return t;
    }

    public double[] homographyAt(int i) {
        double t = i / 30.0;
        // 相位加速：速度 = 1 + 1.6cos(0.8t)，既有快速平移也有几乎静止的片段
        double tp = t + 2.0 * Math.sin(0.8 * t);

        double cx = fw * (0.5 + 0.14 * Math.sin(1.1 * tp) + 0.05 * Math.sin(2.7 * tp + 1.3));
        double cy = fh * (0.5 + 0.10 * Math.sin(0.9 * tp + 2.1) + 0.04 * Math.sin(3.3 * tp));
        if (shrink) {
            cx = fw * (0.5 + 0.02 * Math.sin(0.8 * t));
            cy = fh * (0.5 + 0.015 * Math.sin(0.7 * t + 0.5));
        }
        if (hard) {
            // 末段向画面外扫出去再回来：追踪会短暂丢角点，回来时需要重定位
            double e = Math.max(0, Math.sin(2 * Math.PI * (i / (double) frames - 0.55)));
            cx += fw * 0.42 * e;
            cy += fh * 0.10 * e;
        }
        double px;
        if (shrink) {
            double k = i / (double) Math.max(1, frames - 1);
            double frac = 0.55 - 0.46 * k;                 // 0.55 → 0.09
            px = fw * frac * (1 + 0.02 * Math.sin(0.9 * t));
        } else {
            px = fw * sizeFrac * (1 + 0.10 * Math.sin(0.6 * tp + 0.4));
        }
        double s = px / tw;
        double rot = shrink ? 0.02 * Math.sin(0.6 * t) : 0.09 * Math.sin(1.3 * tp + 0.7);
        double tilt = hard ? 2.0 : 1.0;
        double v = tilt * 1.3e-4 * Math.sin(0.7 * tp);
        double w = tilt * 1.0e-4 * Math.sin(0.9 * tp + 1.0);

        double[] tr = Homog.translate(cx, cy);
        double cos = Math.cos(rot), sin = Math.sin(rot);
        double[] r = {cos, -sin, 0, sin, cos, 0, 0, 0, 1};
        double[] sc = Homog.scale(s);
        double[] persp = {1, 0, 0, 0, 1, 0, v, w, 1};
        double[] center = Homog.translate(-tw / 2.0, -th / 2.0);

        double[] h = Homog.mul(tr, Homog.mul(r, Homog.mul(sc, Homog.mul(persp, center))));
        return h;
    }

    public float[] gtCorners(int i) {
        float[] c = new float[8];
        Homog.projectCorners(homographyAt(i), tw, th, c);
        return c;
    }

    /** 渲染第 i 帧（复用内部缓冲，调用方不要长期持有） */
    public Mat frame(int i) {
        double[] h = homographyAt(i);

        background.submat(0, fh, 0, fw).copyTo(frameBuf);
        Mat hm = Homog.toMat(h, null);
        // BORDER_REPLICATE：纸边像素向外延拓，避免黑边把可见边界拉进四角 1px
        Imgproc.warpPerspective(template, warped, hm, new Size(fw, fh),
                Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE, new Scalar(0));
        Imgproc.warpPerspective(paperMaskBase, paperMask, hm, new Size(fw, fh),
                Imgproc.INTER_NEAREST, Core.BORDER_CONSTANT, new Scalar(0));
        warped.copyTo(frameBuf, paperMask);
        hm.release();

        applyMotionBlur(i);
        applyNoise(i);
        applyGlare(i);
        applyOcclusion(i);
        return frameBuf;
    }

    /** 帧间位移决定运动模糊长度，模拟真实快门的拖影 */
    private void applyMotionBlur(int i) {
        if (i == 0) return;
        float[] a = gtCorners(i), b = gtCorners(i - 1);
        double dx = (a[0] + a[2] + a[4] + a[6]) / 4.0 - (b[0] + b[2] + b[4] + b[6]) / 4.0;
        double dy = (a[1] + a[3] + a[5] + a[7]) / 4.0 - (b[1] + b[3] + b[5] + b[7]) / 4.0;
        double speed = Math.hypot(dx, dy);
        int len = (int) Math.round(speed * 0.55 * (hard ? 2.2 : 1.0));
        if (len < 2) return;
        len = Math.min(len, 9);

        kernel.create(len, len, CvType.CV_32F);
        kernel.setTo(new Scalar(0));
        double ang = Math.atan2(dy, dx);
        for (int k = 0; k < len; k++) {
            double p = k - (len - 1) / 2.0;
            int x = (int) Math.round((len - 1) / 2.0 + p * Math.cos(ang));
            int y = (int) Math.round((len - 1) / 2.0 + p * Math.sin(ang));
            if (x >= 0 && y >= 0 && x < len && y < len) {
                double[] v = kernel.get(y, x);
                v[0] += 1.0;
                kernel.put(y, x, v);
            }
        }
        Core.divide(kernel, new Scalar(len), kernel);
        Imgproc.filter2D(frameBuf, blurBuf, -1, kernel);
        blurBuf.copyTo(frameBuf);
    }

    private void applyNoise(int i) {
        // 偏移必须由帧号确定：否则每个 profile 各消费一段不同的随机序列，横向对比就失去意义
        int ox = (int) ((i * 37L) % (noiseTex.cols() - fw));
        int oy = (int) ((i * 71L) % (noiseTex.rows() - fh));
        Mat patch = noiseTex.submat(oy, oy + fh, ox, ox + fw);
        double nw = hard ? 0.26 : 0.12;
        Core.addWeighted(frameBuf, 1.0, patch, nw, -nw * 128, frameBuf);
        patch.release();
    }

    /** 打印照片的高光：局部过曝，特征点全毁，考验模板校验会不会跟着跑偏 */
    private void applyGlare(int i) {
        if ((i / 37) % 5 != 2) return;
        float[] c = gtCorners(i);
        double cx = (c[0] + c[2] + c[4] + c[6]) / 4.0 + 40 * Math.sin(i);
        double cy = (c[1] + c[3] + c[5] + c[7]) / 4.0 + 25 * Math.cos(i * 1.3);
        Mat overlay = new Mat(fh, fw, CvType.CV_8UC1, new Scalar(0));
        Imgproc.ellipse(overlay, new Point(cx, cy), new Size(70, 45), 25, 0, 360,
                new Scalar(255), -1);
        Imgproc.GaussianBlur(overlay, overlay, new Size(21, 21), 0);
        Core.addWeighted(frameBuf, 1.0, overlay, 0.30, 0, frameBuf);
        overlay.release();
    }

    /** 遮挡：一段深色"手"压住照片一角，线拟合和光流都会被打断 */
    private void applyOcclusion(int i) {
        if ((i / 53) % 7 != 3) return;
        float[] c = gtCorners(i);
        int idx = (i / 7) % 4;
        double x = c[idx * 2], y = c[idx * 2 + 1];
        Mat overlay = new Mat(fh, fw, CvType.CV_8UC1, new Scalar(0));
        Imgproc.rectangle(overlay, new Point(x - 90, y - 60), new Point(x + 90, y + 60),
                new Scalar(255), -1);
        Imgproc.GaussianBlur(overlay, overlay, new Size(31, 31), 0);
        Core.addWeighted(frameBuf, 1.0, overlay, 0.55, 0, frameBuf);
        overlay.release();
    }

    public boolean isStatic(int i) {
        if (i == 0) return true;
        float[] a = gtCorners(i), b = gtCorners(i - 1);
        double dx = (a[0] + a[2] + a[4] + a[6]) / 4.0 - (b[0] + b[2] + b[4] + b[6]) / 4.0;
        double dy = (a[1] + a[3] + a[5] + a[7]) / 4.0 - (b[1] + b[3] + b[5] + b[7]) / 4.0;
        return Math.hypot(dx, dy) < 0.6;
    }

    // ======================= 素材生成 =======================

    private static Mat buildTemplate(long seed, int w, int h) {
        Random r = new Random(seed);
        Mat img = new Mat(h, w, CvType.CV_8UC1, new Scalar(180));
        // 渐变底 + 随机色块 + 细线 + 类文字条带：既有低频也有高频，接近真实照片
        for (int y = 0; y < h; y++) {
            double v = 150 + 55 * Math.sin(y * 0.011 + seed * 0.001);
            img.row(y).setTo(new Scalar(v));
        }
        for (int k = 0; k < 26; k++) {
            int x = r.nextInt(w - 120), y = r.nextInt(h - 120);
            int ww = 60 + r.nextInt(160), hh = 40 + r.nextInt(120);
            int val = 30 + r.nextInt(200);
            Imgproc.rectangle(img, new Point(x, y), new Point(x + ww, y + hh),
                    new Scalar(val), -1);
            if (r.nextBoolean()) {
                Imgproc.rectangle(img, new Point(x, y), new Point(x + ww, y + hh),
                        new Scalar(255 - val), 3);
            }
        }
        for (int k = 0; k < 40; k++) {
            Point p1 = new Point(r.nextInt(w), r.nextInt(h));
            Point p2 = new Point(r.nextInt(w), r.nextInt(h));
            Imgproc.line(img, p1, p2, new Scalar(20 + r.nextInt(120)), 1 + r.nextInt(3));
        }
        for (int k = 0; k < 18; k++) {
            int x = 30 + r.nextInt(w - 120), y = 30 + r.nextInt(h - 40);
            int len = 40 + r.nextInt(90);
            Imgproc.rectangle(img, new Point(x, y), new Point(x + len, y + 12),
                    new Scalar(10 + r.nextInt(80)), -1);
        }
        Imgproc.GaussianBlur(img, img, new Size(3, 3), 0.6);
        return img;
    }

    private static Mat buildBackground(long seed) {
        Random r = new Random(seed);
        int w = 1920, h = 1440;
        Mat bg = new Mat(h, w, CvType.CV_8UC1, new Scalar(90));
        for (int y = 0; y < h; y++) {
            double v = 70 + 30 * Math.sin(y * 0.02) + 10 * Math.sin(y * 0.31);
            bg.row(y).setTo(new Scalar(v));
        }
        // 木纹类的低频条纹 + 颗粒
        for (int k = 0; k < 60; k++) {
            double y0 = r.nextDouble() * h;
            Point p1 = new Point(0, y0);
            Point p2 = new Point(w, y0 + 40 * Math.sin(r.nextDouble() * 3));
            Imgproc.line(bg, p1, p2, new Scalar(60 + r.nextInt(40)), 5 + r.nextInt(20));
        }
        Mat grain = new Mat(h, w, CvType.CV_16S);
        Core.randn(grain, 0, 12);
        Mat grain8 = new Mat();
        grain.convertTo(grain8, CvType.CV_8UC1, 1.0, 128);
        Core.addWeighted(bg, 1.0, grain8, 0.25, -0.25 * 128, bg);
        return bg;
    }

    private static Mat buildNoise(long seed) {
        Random r = new Random(seed);
        int w = 1920, h = 1440;
        Mat n = new Mat(h, w, CvType.CV_8UC1);
        byte[] buf = new byte[w * h];
        for (int i = 0; i < buf.length; i++) {
            int v = 128 + (int) Math.round(r.nextGaussian() * 22);
            buf[i] = (byte) Math.max(0, Math.min(255, v));
        }
        n.put(0, 0, buf);
        return n;
    }
}