package com.dimerry.artrack;

import org.opencv.core.Mat;
import org.opencv.core.MatOfPoint2f;
import org.opencv.core.Point;
import org.opencv.core.Size;
import org.opencv.core.TermCriteria;
import org.opencv.imgproc.Imgproc;

/**
 * 四角精化。两种策略：
 *
 * <ul>
 *   <li>{@code CORNERS}：沿用 cornerSubPix，在角点附近找 Harris/最小特征值响应最强的位置。</li>
 *   <li>{@code LINES}：沿每条边做法向梯度搜索，鲁棒拟合四条直线再求交点。</li>
 * </ul>
 *
 * <p>打印照片真正稳定可用的几何线索是"纸边"这条长直线，而不是某个角点：角点附近往往
 * 同时有桌面纹理、高光、圆角，cornerSubPix 容易被这些响应拉走。线拟合把整条边上几十个
 * 采样点一起用来约束，抗遮挡和高光的余量更大。反过来说，浅色纸放在浅色桌上时纸边几乎
 * 没有对比度，LINES 必须能干净地失败并回退。</p>
 */
public final class TemplateRefiner {

    public static final int UNCHANGED = 0;
    public static final int BY_CORNERS = 1;
    public static final int BY_LINES = 2;

    /** 每条边的采样数 */
    private static final int EDGE_SAMPLES = 28;
    /** 法向搜索半径（像素） */
    private static final double SEARCH_RADIUS = 5.0;
    /** 法向采样步长 */
    private static final double SEARCH_STEP = 0.5;
    /** 有效采样点比例下限 */
    private static final double MIN_VALID_RATIO = 0.55;
    /** 直线残差离群门限（像素） */
    private static final double LINE_INLIER_PX = 1.2;
    /** 边缘最小梯度（灰度差），低于它认为没有可见边界 */
    private static final double MIN_EDGE_STRENGTH = 8.0;

    /** 复用采样缓冲：lines() 每帧要用 w*h 的 byte[]，不复用就是 700KB/帧的垃圾 */
    private static byte[] scratch;

    private TemplateRefiner() {
    }

    /**
     * @param gray    高分辨率灰度帧
     * @param corners 8 个 float（TL,TR,BR,BL），原地修改
     * @return 用了哪种策略
     */
    public static int refine(Mat gray, float[] corners, TrackParams p) {
        if (gray == null || gray.empty() || corners == null || corners.length < 8) return UNCHANGED;
        switch (p.refineMode) {
            case NONE:
                return UNCHANGED;
            case CORNERS:
                return cornerSubPix(gray, corners) ? BY_CORNERS : UNCHANGED;
            case LINES:
                return lines(gray, corners) ? BY_LINES : UNCHANGED;
            case AUTO:
            default:
                if (lines(gray, corners)) return BY_LINES;
                return cornerSubPix(gray, corners) ? BY_CORNERS : UNCHANGED;
        }
    }

    // ======================= 角点法 =======================

    static boolean cornerSubPix(Mat gray, float[] cs) {
        double margin = 6;
        for (int i = 0; i < 4; i++) {
            float x = cs[i * 2], y = cs[i * 2 + 1];
            if (!(x > margin && y > margin && x < gray.cols() - margin && y < gray.rows() - margin)) {
                return false;
            }
        }
        MatOfPoint2f m = new MatOfPoint2f(
                new Point(cs[0], cs[1]), new Point(cs[2], cs[3]),
                new Point(cs[4], cs[5]), new Point(cs[6], cs[7]));
        try {
            Imgproc.cornerSubPix(gray, m, new Size(6, 6), new Size(-1, -1),
                    new TermCriteria(TermCriteria.COUNT | TermCriteria.EPS, 25, 0.02));
            Point[] rp = m.toArray();
            if (rp.length != 4) return false;
            for (int i = 0; i < 4; i++) {
                if (!Double.isFinite(rp[i].x) || !Double.isFinite(rp[i].y)) return false;
                cs[i * 2] = (float) rp[i].x;
                cs[i * 2 + 1] = (float) rp[i].y;
            }
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            m.release();
        }
    }

    // ======================= 线拟合法 =======================

    static boolean lines(Mat gray, float[] cs) {
        int w = gray.cols(), h = gray.rows();
        if (!fullyInside(cs, w, h, SEARCH_RADIUS + 3)) return false;

        // 一次性把图像抓成 byte[]：后面的采样全在 Java 里做，避免上万次 JNI 调用。
        // 调用方（FeatureMatcher.scan）串行执行，这个静态缓冲不会并发访问。
        if (scratch == null || scratch.length < w * h) scratch = new byte[w * h];
        byte[] buf = scratch;
        Mat c = gray.isContinuous() ? gray : gray.clone();
        try {
            c.get(0, 0, buf);
        } finally {
            if (c != gray) c.release();
        }

        double[][] lines = new double[4][];
        for (int e = 0; e < 4; e++) {
            int i0 = e, i1 = (e + 1) % 4;
            lines[e] = fitEdge(buf, w, h, cs[i0 * 2], cs[i0 * 2 + 1], cs[i1 * 2], cs[i1 * 2 + 1]);
            if (lines[e] == null) return false;
        }

        float[] out = new float[8];
        for (int e = 0; e < 4; e++) {
            double[] pt = intersect(lines[(e + 3) % 4], lines[e]);
            if (pt == null) return false;
            out[e * 2] = (float) pt[0];
            out[e * 2 + 1] = (float) pt[1];
        }
        if (!saneQuad(out, cs, w, h)) return false;
        System.arraycopy(out, 0, cs, 0, 8);
        return true;
    }

    /** 沿一条边拟合直线，返回归一化 {nx,ny,c}（nx*x+ny*y+c=0），失败返回 null */
    private static double[] fitEdge(byte[] buf, int w, int h,
                                    float x0, float y0, float x1, float y1) {
        double dx = x1 - x0, dy = y1 - y0;
        double len = Math.hypot(dx, dy);
        if (len < 20) return null;
        double ux = dx / len, uy = dy / len;
        double nx = -uy, ny = ux;

        int n = EDGE_SAMPLES;
        double[] px = new double[n];
        double[] py = new double[n];
        double[] strength = new double[n];
        int valid = 0;

        for (int i = 0; i < n; i++) {
            double t = 0.06 + 0.88 * i / (n - 1.0);
            double bx = x0 + dx * t, by = y0 + dy * t;
            double bestD = 0, bestG = 0;
            double prevG = gradient(buf, w, h, bx, by, nx, ny, -SEARCH_RADIUS);
            double curG = gradient(buf, w, h, bx, by, nx, ny, -SEARCH_RADIUS + SEARCH_STEP);
            for (double d = -SEARCH_RADIUS + SEARCH_STEP; d <= SEARCH_RADIUS - 1e-9; d += SEARCH_STEP) {
                double nextG = gradient(buf, w, h, bx, by, nx, ny, d + SEARCH_STEP);
                double absPrev = Math.abs(prevG), absCur = Math.abs(curG), absNext = Math.abs(nextG);
                if (absCur >= absPrev && absCur > absNext) {
                    double denom = absPrev - 2 * absCur + absNext;
                    double delta = Math.abs(denom) > 1e-6 ? 0.5 * (absPrev - absNext) / denom : 0;
                    if (Math.abs(delta) > 1.0) delta = 0;
                    double edge = d + delta * SEARCH_STEP;
                    if (absCur > bestG) {
                        bestG = absCur;
                        bestD = edge;
                    }
                }
                prevG = curG;
                curG = nextG;
            }
            if (bestG < 1e-3) continue;
            px[valid] = bx + nx * bestD;
            py[valid] = by + ny * bestD;
            strength[valid] = bestG;
            valid++;
        }
        if (valid < n * MIN_VALID_RATIO) return null;

        double maxS = 0;
        for (int i = 0; i < valid; i++) maxS = Math.max(maxS, strength[i]);
        if (maxS < MIN_EDGE_STRENGTH) return null;

        double[] line = fitLineTls(px, py, valid);
        if (line == null) return null;
        for (int iter = 0; iter < 2; iter++) {
            double[] nn = normalize(line);
            if (nn == null) return null;
            int kept = 0;
            double[] kx = new double[valid], ky = new double[valid];
            for (int i = 0; i < valid; i++) {
                double r = nn[0] * px[i] + nn[1] * py[i] + nn[2];
                if (Math.abs(r) <= LINE_INLIER_PX) {
                    kx[kept] = px[i];
                    ky[kept] = py[i];
                    kept++;
                }
            }
            if (kept < n * MIN_VALID_RATIO) {
                if (iter == 0) return null;
                break;
            }
            px = kx;
            py = ky;
            valid = kept;
            double[] refit = fitLineTls(px, py, valid);
            if (refit == null) return null;
            line = refit;
        }
        return normalize(line);
    }

    private static double gradient(byte[] buf, int w, int h,
                                   double bx, double by, double nx, double ny, double d) {
        double x = bx + nx * d, y = by + ny * d;
        double a = sample(buf, w, h, x - nx * 0.5, y - ny * 0.5);
        double b = sample(buf, w, h, x + nx * 0.5, y + ny * 0.5);
        return b - a;
    }

    /** 双线性采样，越界返回 0 */
    private static double sample(byte[] buf, int w, int h, double x, double y) {
        if (!(x >= 0 && y >= 0 && x < w - 1 && y < h - 1)) return 0;
        int x0 = (int) x, y0 = (int) y;
        double fx = x - x0, fy = y - y0;
        int i = y0 * w + x0;
        double v00 = buf[i] & 0xFF, v10 = buf[i + 1] & 0xFF;
        double v01 = buf[i + w] & 0xFF, v11 = buf[i + w + 1] & 0xFF;
        return v00 * (1 - fx) * (1 - fy) + v10 * fx * (1 - fy)
                + v01 * (1 - fx) * fy + v11 * fx * fy;
    }

    private static double[] fitLineTls(double[] px, double[] py, int n) {
        if (n < 4) return null;
        double mx = 0, my = 0;
        for (int i = 0; i < n; i++) {
            mx += px[i];
            my += py[i];
        }
        mx /= n;
        my /= n;
        double sxx = 0, sxy = 0, syy = 0;
        for (int i = 0; i < n; i++) {
            double dx = px[i] - mx, dy = py[i] - my;
            sxx += dx * dx;
            sxy += dx * dy;
            syy += dy * dy;
        }
        double theta = 0.5 * Math.atan2(2 * sxy, sxx - syy);
        double nx = -Math.sin(theta), ny = Math.cos(theta);
        return new double[]{nx, ny, -(nx * mx + ny * my)};
    }

    private static double[] normalize(double[] line) {
        double len = Math.hypot(line[0], line[1]);
        if (len < 1e-9) return null;
        return new double[]{line[0] / len, line[1] / len, line[2] / len};
    }

    private static double[] intersect(double[] l1, double[] l2) {
        double det = l1[0] * l2[1] - l1[1] * l2[0];
        if (Math.abs(det) < 0.15) return null;
        double x = (-l1[2] * l2[1] + l2[2] * l1[1]) / det;
        double y = (-l2[2] * l1[0] + l1[2] * l2[0]) / det;
        if (!Double.isFinite(x) || !Double.isFinite(y)) return null;
        return new double[]{x, y};
    }

    private static boolean fullyInside(float[] cs, int w, int h, double margin) {
        for (int i = 0; i < 4; i++) {
            float x = cs[i * 2], y = cs[i * 2 + 1];
            if (!(x > margin && y > margin && x < w - margin && y < h - margin)) return false;
        }
        return true;
    }

    private static boolean saneQuad(float[] q, float[] orig, int w, int h) {
        for (int i = 0; i < 8; i++) {
            if (!Float.isFinite(q[i])) return false;
            if (Math.abs(q[i] - orig[i]) > 8f) return false;
        }
        int sign = 0;
        for (int i = 0; i < 4; i++) {
            float x0 = q[i * 2], y0 = q[i * 2 + 1];
            float x1 = q[((i + 1) % 4) * 2], y1 = q[((i + 1) % 4) * 2 + 1];
            float x2 = q[((i + 2) % 4) * 2], y2 = q[((i + 2) % 4) * 2 + 1];
            double cross = (x1 - x0) * (y2 - y1) - (y1 - y0) * (x2 - x1);
            int s = cross > 0 ? 1 : -1;
            if (sign == 0) sign = s;
            else if (s != sign) return false;
        }
        double minEdge = Double.MAX_VALUE;
        for (int i = 0; i < 4; i++) {
            double d = Math.hypot(q[i * 2] - q[((i + 1) % 4) * 2],
                    q[i * 2 + 1] - q[((i + 1) % 4) * 2 + 1]);
            minEdge = Math.min(minEdge, d);
        }
        return minEdge > 8;
    }
}