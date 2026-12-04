package com.dimerry.artrack;

import org.opencv.core.CvType;
import org.opencv.core.Mat;

/**
 * 3x3 单应矩阵的小工具，统一用 double[9]（行主序）在 Java 侧做组合运算，
 * 只在调用 OpenCV 时转成 Mat，避免每帧几十次 JNI 小对象分配。
 */
public final class Homog {

    private Homog() {
    }

    public static double[] fromMat(Mat m) {
        if (m == null || m.empty() || m.rows() != 3 || m.cols() != 3) return null;
        if (m.depth() == org.opencv.core.CvType.CV_32F) {
            // Mat.get(double[]) 不接受 CV_32F，得单独读 float
            float[] f = new float[9];
            m.get(0, 0, f);
            double[] d = new double[9];
            for (int i = 0; i < 9; i++) d[i] = f[i];
            return d;
        }
        double[] d = new double[9];
        m.get(0, 0, d);
        return d;
    }

    public static Mat toMat(double[] h, Mat dst) {
        Mat m = dst == null ? new Mat(3, 3, CvType.CV_64F) : dst;
        if (m.rows() != 3 || m.cols() != 3 || m.type() != CvType.CV_64F) {
            m.create(3, 3, CvType.CV_64F);
        }
        m.put(0, 0, h);
        return m;
    }

    public static Mat toMatF(double[] h) {
        Mat m = new Mat(3, 3, CvType.CV_32F);
        float[] f = new float[9];
        for (int i = 0; i < 9; i++) f[i] = (float) h[i];
        m.put(0, 0, f);
        return m;
    }

    /** a * b（行主序） */
    public static double[] mul(double[] a, double[] b) {
        double[] r = new double[9];
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                r[i * 3 + j] = a[i * 3] * b[j]
                        + a[i * 3 + 1] * b[3 + j]
                        + a[i * 3 + 2] * b[6 + j];
            }
        }
        return r;
    }

    /** 对 (x,y) 做单应变换，结果写进 out[0],out[1] */
    public static boolean apply(double[] h, double x, double y, float[] out) {
        double w = h[6] * x + h[7] * y + h[8];
        if (Math.abs(w) < 1e-9) return false;
        out[0] = (float) ((h[0] * x + h[1] * y + h[2]) / w);
        out[1] = (float) ((h[3] * x + h[4] * y + h[5]) / w);
        return true;
    }

    /** 四个角 (0,0)-(w,0)-(w,h)-(0,h) 投影，写进 out[8]（x0,y0,...） */
    public static boolean projectCorners(double[] h, double w, double hgt, float[] out) {
        double[][] px = {{0, 0}, {w, 0}, {w, hgt}, {0, hgt}};
        float[] tmp = new float[2];
        for (int i = 0; i < 4; i++) {
            if (!apply(h, px[i][0], px[i][1], tmp)) return false;
            out[i * 2] = tmp[0];
            out[i * 2 + 1] = tmp[1];
        }
        return true;
    }

    /** 3x3 求逆走纯 Java：每帧都要用，省掉两次 Mat 分配与 JNI */
    public static double[] inverse(double[] h) {
        double[] inv = RotationMath.invert3(h);
        if (inv == null) return null;
        // 归一化到 h[8] 相同量级，避免数值上偏离太远
        if (Math.abs(inv[8]) > 1e-9) {
            double k = 1.0 / inv[8];
            for (int i = 0; i < 9; i++) inv[i] *= k;
        }
        return inv;
    }

    /** 缩放矩阵 diag(s,s,1) */
    public static double[] scale(double s) {
        return new double[]{s, 0, 0, 0, s, 0, 0, 0, 1};
    }

    /**
     * cv::resize 的坐标映射：dst(x) 采样自 src((x+0.5)/s - 0.5)，即
     * u_src = s*u_dst + (s-1)/2 —— 比纯缩放多了半个像素的平移项。
     * 模板小图是用 resize 缩出来的，做模板空间对齐时必须带上这一项，
     * 否则整块位姿会系统性偏移约 0.3px。
     */
    public static double[] resizeMatrix(double s) {
        double t = (s - 1.0) / 2.0;
        return new double[]{s, 0, t, 0, s, t, 0, 0, 1};
    }

    /** 平移矩阵 */
    public static double[] translate(double dx, double dy) {
        return new double[]{1, 0, dx, 0, 1, dy, 0, 0, 1};
    }
}