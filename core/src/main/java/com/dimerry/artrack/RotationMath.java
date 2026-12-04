package com.dimerry.artrack;

/**
 * 旋转相关的小工具（纯 Java）。
 *
 * <p>陀螺仪预测要把"相机在曝光时刻到上屏时刻之间转了多少"换算成图像平面上的单应：
 * {@code H = K R K^-1}。这里只放数学，Android 侧只负责采样。</p>
 */
public final class RotationMath {

    private RotationMath() {
    }

    /** 单位矩阵（行主序 3x3） */
    public static double[] eye3() {
        return new double[]{1, 0, 0, 0, 1, 0, 0, 0, 1};
    }

    public static double[] mul3(double[] a, double[] b) {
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

    public static double[] transpose(double[] a) {
        return new double[]{a[0], a[3], a[6], a[1], a[4], a[7], a[2], a[5], a[8]};
    }

    /**
     * Rodrigues：角速度 omega(rad/s，机体坐标系) 作用 dt 秒的增量旋转。
     */
    public static double[] expMap(double wx, double wy, double wz, double dt) {
        double ax = wx * dt, ay = wy * dt, az = wz * dt;
        double theta = Math.sqrt(ax * ax + ay * ay + az * az);
        if (theta < 1e-12) {
            return eye3();
        }
        double kx = ax / theta, ky = ay / theta, kz = az / theta;
        double c = Math.cos(theta), s = Math.sin(theta), v = 1 - c;
        return new double[]{
                c + kx * kx * v, kx * ky * v - kz * s, kx * kz * v + ky * s,
                ky * kx * v + kz * s, c + ky * ky * v, ky * kz * v - kx * s,
                kz * kx * v - ky * s, kz * ky * v + kx * s, c + kz * kz * v
        };
    }

    /** 相机内参矩阵（像素焦距 + 主点） */
    public static double[] cameraK(double fpx, double cx, double cy) {
        return new double[]{fpx, 0, cx, 0, fpx, cy, 0, 0, 1};
    }

    /**
     * 未旋转图像的 K 换到"旋转后图像"的坐标系。
     *
     * <p>OpenCV 的 ROTATE_90_CLOCKWISE 把 src(x,y) 映射到 dst(H-1-y, x)，对应矩阵 M，
     * 旋转后相机矩阵是 M·K，注意它不再是 [[f,0,cx],[0,f,cy]] 的标准形，
     * 所以不能"直接用同样的 f 和新的主点"糊弄过去。</p>
     *
     * @param rotationDeg 0/90/180/270
     * @param k           未旋转图像的 3x3 内参
     * @param wUnrot      未旋转图像宽（列数）
     * @param hUnrot      未旋转图像高（行数）
     */
    public static double[] rotateK(int rotationDeg, double[] k, int wUnrot, int hUnrot) {
        double[] m;
        switch (rotationDeg) {
            case 90:
                m = new double[]{0, -1, hUnrot - 1, 1, 0, 0, 0, 0, 1};
                break;
            case 180:
                m = new double[]{-1, 0, wUnrot - 1, 0, -1, hUnrot - 1, 0, 0, 1};
                break;
            case 270:
                m = new double[]{0, 1, 0, -1, 0, wUnrot - 1, 0, 0, 1};
                break;
            default:
                return k.clone();
        }
        return mul3(m, k);
    }

    /**
     * 纯旋转引起的图像单应：H = K · R · K^-1。
     *
     * @param rDelta 把"曝光时刻相机坐标"映射到"当前相机坐标"的旋转
     */
    public static double[] homographyFromRotation(double[] rDelta, double[] k) {
        double[] kinv = invert3(k);
        if (kinv == null) return null;
        return mul3(mul3(k, rDelta), kinv);
    }

    /** 3x3 求逆（伴随矩阵，够用且没有 JNI） */
    public static double[] invert3(double[] m) {
        double a = m[0], b = m[1], c = m[2];
        double d = m[3], e = m[4], f = m[5];
        double g = m[6], h = m[7], i = m[8];
        double A = e * i - f * h;
        double B = -(d * i - f * g);
        double C = d * h - e * g;
        double det = a * A + b * B + c * C;
        if (Math.abs(det) < 1e-12) return null;
        double inv = 1.0 / det;
        return new double[]{
                A * inv, (c * h - b * i) * inv, (b * f - c * e) * inv,
                B * inv, (a * i - c * g) * inv, (c * d - a * f) * inv,
                C * inv, (b * g - a * h) * inv, (a * e - b * d) * inv
        };
    }

    /**
     * 把"机体坐标系下的增量旋转"换算到相机坐标系。
     *
     * <p>后置相机相对 Android 机体坐标系（x 右 / y 上 / z 朝屏幕外）是
     * x 同向、y 反向、z 反向，即 R_cb = diag(1,-1,-1)：
     * R_delta = R_cb · M · R_cb。</p>
     */
    public static double[] bodyToCamera(double[] mBody) {
        double[] rcb = {1, 0, 0, 0, -1, 0, 0, 0, -1};
        return mul3(mul3(rcb, mBody), rcb);
    }
}