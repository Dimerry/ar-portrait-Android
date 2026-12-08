package com.dimerry.artrack;

/**
 * TraceAR 6DoF pose 的渲染期外推。
 *
 * <p>Rust 的 {@code Session} 输出的是 SE(3) 滤波后的位姿、滤波速度/角速度、以及
 * 滤波群延迟。分析帧只有 ~15–30 Hz，而屏幕是 60/90 Hz；直接在分析帧上贴视频会
 * 台阶式跳动。这里按 TraceAR 网页 SDK 的 {@code poseAt} 语义做三件事：</p>
 *
 * <ol>
 *   <li>按速度把「滤波位姿」和「本帧原始位姿」混合：静止时用滤波值（锁住噪声），
 *       一动起来就快速偏向原始值，消除滤波滞后；</li>
 *   <li>只按线速度外推到显示时刻（旋转不外推：平面位姿的旋转歧义会把噪声放大）；</li>
 *   <li>渲染线程对四元数做半程 slerp，把 30 Hz 的姿态更新磨成 60 Hz 的连续转动。</li>
 * </ol>
 *
 * <p>坐标系：object 以标记中心为原点，X 向右、Y 向上、Z 指向观察者；camera 为
 * OpenCV 约定（X 右、Y 下、Z 前）。渲染只取投影后的四角，与旧链路不同：
 * <b>这里的四角来自 pose+K 的透视投影，不再来自单应，也不做任何四边形平滑。</b></p>
 */
final class TracearPose {

    private boolean valid;
    /** 本帧位姿是否来自 sub-pixel tracker；Detected 帧只允许低权重参与。 */
    private boolean tracked;
    private int storeIdx = -1;
    private long captureMs;
    private int frameW, frameH;
    private int targetW, targetH;

    private final double[] q = new double[4];
    private final double[] t = new double[3];
    private final double[] rq = new double[4];
    private final double[] rt = new double[3];
    private final double[] v = new double[3];
    private final double[] w = new double[3];
    private double focalRatio;

    /** 上一渲染帧的四元数，用于半程 slerp（跨分析帧保持）。 */
    private double[] renderQ;

    /** Web SDK 同款：用原始 pose 的帧间位移算 EMA，驱动 filtered/raw 混合。 */
    private double emaSpeed;
    private double emaAngSpeed;
    private boolean hasPrevRaw;
    private long prevCaptureMs;
    private final double[] prevRawQ = new double[4];
    private final double[] prevRawT = new double[3];

    // 复用缓冲，避免每个 vsync 分配。
    private final double[] baseQ = new double[4];
    private final double[] baseT = new double[3];
    private final double[] predT = new double[3];
    private final double[] predQ = new double[4];
    private final double[] rot = new double[9];

    boolean isValid() {
        return valid;
    }

    int frameW() {
        return frameW;
    }

    int frameH() {
        return frameH;
    }

    int targetW() {
        return targetW;
    }

    int targetH() {
        return targetH;
    }

    long captureMs() {
        return captureMs;
    }

    float targetAspect() {
        return targetH > 0 ? targetW / (float) targetH : 0f;
    }

    void update(TracearScanner.ScanResult sr) {
        if (sr == null || !sr.poseValid || sr.frameW <= 0 || sr.frameH <= 0
                || sr.targetW <= 0 || sr.targetH <= 0) {
            reset();
            return;
        }
        if (sr.storeIdx != storeIdx || !valid) {
            renderQ = null;
            emaSpeed = 0;
            emaAngSpeed = 0;
            hasPrevRaw = false;
        }
        // 瞬时速度必须来自 RAW 连续帧：滤波速度落后于运动起点；
        // 再对瞬时速度做 EMA，静止时单帧噪声不会把 alpha 顶起来。
        long poseTs = sr.poseMs > 0 ? sr.poseMs : sr.tsMs;
        if (hasPrevRaw && poseTs > prevCaptureMs && poseTs - prevCaptureMs < 500) {
            double dt = Math.max((poseTs - prevCaptureMs) / 1000.0, 1e-3);
            double instSpeed = dist(sr.rawT, prevRawT) / dt;
            double instAng = quatAngle(sr.rawQ, prevRawQ) / dt;
            emaSpeed += 0.35 * (instSpeed - emaSpeed);
            emaAngSpeed += 0.35 * (instAng - emaAngSpeed);
        } else {
            emaSpeed = 0;
            emaAngSpeed = 0;
        }
        copy(sr.rawT, prevRawT);
        copy(sr.rawQ, prevRawQ);
        prevCaptureMs = poseTs;
        hasPrevRaw = true;
        storeIdx = sr.storeIdx;
        tracked = sr.status == 2;
        captureMs = poseTs;
        frameW = sr.frameW;
        frameH = sr.frameH;
        targetW = sr.targetW;
        targetH = sr.targetH;
        focalRatio = sr.focalRatio > 0 ? sr.focalRatio : 0.785;
        copy(sr.poseQ, q);
        copy(sr.poseT, t);
        copy(sr.rawQ, rq);
        copy(sr.rawT, rt);
        copy(sr.velocity, v);
        copy(sr.angularVelocity, w);
        normalize(q);
        normalize(rq);
        // z 必须在相机前方；位姿分解失败/在平面后方时不渲染
        valid = t[2] > 1e-6 && isFinite(q) && isFinite(t);
    }

    void reset() {
        valid = false;
        tracked = false;
        storeIdx = -1;
        renderQ = null;
        hasPrevRaw = false;
        emaSpeed = 0;
        emaAngSpeed = 0;
    }

    /**
     * 把标记平面投影到「显示时刻」的帧坐标。
     *
     * @param nowMs 当前 elapsedRealtime 毫秒
     * @param scale 帧坐标 -> View 坐标的缩放
     * @param dx    帧坐标 -> View 坐标的 x 平移
     * @param dy    帧坐标 -> View 坐标的 y 平移
     * @param mirror 前置摄像头：分析帧未镜像，显示要翻转
     * @param out    输出 TL,TR,BR,BL 共 8 个 float（View 坐标）
     * @return false 表示位姿无效/标记在相机后方
     */
    boolean project(long nowMs, float scale, float dx, float dy, boolean mirror, float[] out) {
        if (!valid || out == null || out.length < 8) return false;
        predict(nowMs);
        // object -> camera：标记宽 = 1（phys_width 传 1.0），高按标记像素比例
        double hw = 0.5;
        double hh = targetH / (2.0 * targetW);
        double fx = focalRatio * Math.max(frameW, frameH);
        double cx = frameW / 2.0;
        double cy = frameH / 2.0;
        // TL(-hw,+hh), TR(+hw,+hh), BR(+hw,-hh), BL(-hw,-hh)
        double[] xs = {-hw, hw, hw, -hw};
        double[] ys = {hh, hh, -hh, -hh};
        for (int i = 0; i < 4; i++) {
            double px = xs[i], py = ys[i], pz = 0;
            // R * p
            double x = rot[0] * px + rot[1] * py + rot[2] * pz + predT[0];
            double y = rot[3] * px + rot[4] * py + rot[5] * pz + predT[1];
            double z = rot[6] * px + rot[7] * py + rot[8] * pz + predT[2];
            if (z <= 1e-6) return false;
            double u = fx * x / z + cx;
            double vv = fx * y / z + cy;
            if (!Double.isFinite(u) || !Double.isFinite(vv)) return false;
            if (mirror) u = frameW - u;
            out[i * 2] = (float) (u * scale + dx);
            out[i * 2 + 1] = (float) (vv * scale + dy);
        }
        return true;
    }

    /**
     * 按 TraceAR SDK 的 render-time prediction 语义，把位姿推进到 {@code nowMs}。
     * 结果写进 {@link #predQ}/{@link #predT}/{@link #rot}。
     */
    private void predict(long nowMs) {
        double latency = clamp((nowMs - captureMs) / 1000.0, 0.0, 0.1);

        // 1) 速度自适应的 filtered/raw 混合
        double alphaSpeed = Math.max(
                smoothstep(emaSpeed, 0.1, 0.5),
                smoothstep(emaAngSpeed, 0.15, 0.8));
        double dp = dist(rt, t) / Math.max(Math.abs(t[2]), 0.2);
        double dq = quatAngle(q, rq);
        double alpha = Math.max(alphaSpeed, smoothstep(dp, 0.004, 0.02));
        double alphaRot = Math.max(alphaSpeed * 0.5, smoothstep(dq, 0.025, 0.09));
        if (!tracked) {
            // Detected 帧的 H 只经过一次全图检测，噪声比跟踪帧大；保留向 filtered
            // pose 的收敛能力，但把 raw 权重压住，避免检测帧把显示位姿拽跳。
            alpha = Math.min(alpha, 0.25);
            alphaRot = Math.min(alphaRot, 0.15);
        }

        for (int i = 0; i < 3; i++) {
            baseT[i] = t[i] + (rt[i] - t[i]) * alpha;
        }
        slerp(q, rq, alphaRot, baseQ);

        // 2) 只外推平移；速度死区 + 最大 0.2 个标记宽的位移
        double vx = Math.abs(v[0]) < 0.01 ? 0 : v[0];
        double vy = Math.abs(v[1]) < 0.01 ? 0 : v[1];
        double vz = Math.abs(v[2]) < 0.01 ? 0 : v[2];
        double step = Math.sqrt(vx * vx + vy * vy + vz * vz) * latency;
        double posScale = step > 0.2 ? 0.2 / step : 1.0;
        predT[0] = baseT[0] + vx * latency * posScale;
        predT[1] = baseT[1] + vy * latency * posScale;
        predT[2] = baseT[2] + vz * latency * posScale;

        // 3) 渲染侧半程 slerp：30 Hz 位姿更新 -> 60 Hz 连续转动
        if (renderQ == null) {
            copy(baseQ, predQ);
            renderQ = new double[4];
        } else {
            slerp(renderQ, baseQ, 0.5, predQ);
        }
        copy(predQ, renderQ);
        quatToMatrix(predQ, rot);
        valid = predT[2] > 1e-6;
    }

    private static void copy(double[] src, double[] dst) {
        System.arraycopy(src, 0, dst, 0, dst.length);
    }

    private static double clamp(double x, double lo, double hi) {
        return x < lo ? lo : (x > hi ? hi : x);
    }

    private static double smoothstep(double x, double lo, double hi) {
        double t = clamp((x - lo) / (hi - lo), 0, 1);
        return t * t * (3 - 2 * t);
    }

    private static double length(double[] a) {
        return Math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]);
    }

    private static double dist(double[] a, double[] b) {
        double x = a[0] - b[0], y = a[1] - b[1], z = a[2] - b[2];
        return Math.sqrt(x * x + y * y + z * z);
    }

    private static boolean isFinite(double[] a) {
        for (double x : a) if (!Double.isFinite(x)) return false;
        return true;
    }

    private static void normalize(double[] quat) {
        double n = Math.sqrt(quat[0] * quat[0] + quat[1] * quat[1]
                + quat[2] * quat[2] + quat[3] * quat[3]);
        if (!(n > 1e-12)) {
            quat[0] = 0; quat[1] = 0; quat[2] = 0; quat[3] = 1;
            return;
        }
        for (int i = 0; i < 4; i++) quat[i] /= n;
    }

    /** 两个单位四元数之间的夹角（弧度，0..pi） */
    private static double quatAngle(double[] a, double[] b) {
        double dot = Math.abs(a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3]);
        dot = clamp(dot, -1, 1);
        return 2 * Math.acos(dot);
    }

    /** 球面线性插值，结果写入 out（[x,y,z,w]）。 */
    private static void slerp(double[] a, double[] b, double t, double[] out) {
        double dot = a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3];
        double sign = 1;
        if (dot < 0) {
            dot = -dot;
            sign = -1;
        }
        if (dot > 0.9995) {
            out[0] = a[0] + (sign * b[0] - a[0]) * t;
            out[1] = a[1] + (sign * b[1] - a[1]) * t;
            out[2] = a[2] + (sign * b[2] - a[2]) * t;
            out[3] = a[3] + (sign * b[3] - a[3]) * t;
            normalize(out);
            return;
        }
        double theta0 = Math.acos(clamp(dot, -1, 1));
        double theta = theta0 * t;
        double sin0 = Math.sin(theta0);
        double s0 = Math.cos(theta) - dot * Math.sin(theta) / sin0;
        double s1 = Math.sin(theta) / sin0 * sign;
        for (int i = 0; i < 4; i++) out[i] = a[i] * s0 + b[i] * s1;
        normalize(out);
    }

    /** 单位四元数 [x,y,z,w] -> 行主序 3x3 旋转矩阵 */
    private static void quatToMatrix(double[] quat, double[] m) {
        double x = quat[0], y = quat[1], z = quat[2], w = quat[3];
        double xx = x * x, yy = y * y, zz = z * z;
        double xy = x * y, xz = x * z, yz = y * z;
        double wx = w * x, wy = w * y, wz = w * z;
        m[0] = 1 - 2 * (yy + zz);
        m[1] = 2 * (xy - wz);
        m[2] = 2 * (xz + wy);
        m[3] = 2 * (xy + wz);
        m[4] = 1 - 2 * (xx + zz);
        m[5] = 2 * (yz - wx);
        m[6] = 2 * (xz - wy);
        m[7] = 2 * (yz + wx);
        m[8] = 1 - 2 * (xx + yy);
    }
}
