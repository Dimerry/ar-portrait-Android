package com.dimerry.artrack;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;

/**
 * 陀螺仪姿态预测。
 *
 * <p>分析帧的位姿是"曝光那一刻"的，而上屏时相机已经又转了几十毫秒，走动时叠加视频
 * 会明显拖在后面。纯按速度外推会超调（QuadSmoother 已经踩过这个坑），但陀螺仪给出的是
 * <b>实测</b>角度，不存在超调问题：把两时刻之间的旋转换成像素平面上的单应
 * {@code H = K·R·K⁻¹}，直接作用在上一帧的四边形上即可。</p>
 *
 * <p>本类只负责采样与积分；数学在 core 的 {@link RotationMath} 里，桌面 bench 有自检。</p>
 */
public final class GyroPredictor implements SensorEventListener {

    /** 环形缓冲长度：GAME 档约 20ms 一次，128 个样本覆盖 2.5s */
    private static final int CAP = 128;

    private final long[] times = new long[CAP];
    private final double[] rots = new double[CAP * 9];
    private final float[] omegas = new float[CAP * 3];

    private int head = 0;      // 下一个写入位置
    private int count = 0;

    private final double[] lastR = RotationMath.eye3();
    private long lastT = 0;
    private float lastWx, lastWy, lastWz;
    /**
     * 角速度死区（rad/s，≈2°/s）。静止时 MEMS 陀螺的零偏噪声就这个量级，
     * 直接积分 70ms 会把四角抖出去 1~3px，而真实挥动远大于它。
     * 用减法式死区而不是硬归零，跨过阈值时是连续的。
     */
    private static final float W_DEAD = 0.035f;

    private SensorManager manager;
    private Sensor gyro;
    private boolean running;

    public boolean start(Context ctx) {
        if (running) return true;
        try {
            manager = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
            if (manager == null) return false;
            gyro = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
            if (gyro == null) return false;
            reset();
            running = manager.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME);
            return running;
        } catch (Throwable t) {
            return false;
        }
    }

    public void stop() {
        try {
            if (manager != null && running) manager.unregisterListener(this);
        } catch (Throwable ignore) {
        }
        running = false;
    }

    public boolean isRunning() {
        return running;
    }

    private void reset() {
        head = 0;
        count = 0;
        lastT = 0;
        lastWx = lastWy = lastWz = 0;
        System.arraycopy(RotationMath.eye3(), 0, lastR, 0, 9);
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        if (e.sensor.getType() != Sensor.TYPE_GYROSCOPE) return;
        long t = e.timestamp;                       // elapsedRealtimeNanos 基准
        float wx = dead(e.values[0]), wy = dead(e.values[1]), wz = dead(e.values[2]);
        if (lastT > 0 && t > lastT) {
            double dt = Math.min(0.1, (t - lastT) / 1e9);
            double[] inc = RotationMath.expMap(lastWx, lastWy, lastWz, dt);
            double[] r = RotationMath.mul3(lastR, inc);
            System.arraycopy(r, 0, lastR, 0, 9);
        }
        lastT = t;
        lastWx = wx;
        lastWy = wy;
        lastWz = wz;

        times[head] = t;
        System.arraycopy(lastR, 0, rots, head * 9, 9);
        omegas[head * 3] = wx;
        omegas[head * 3 + 1] = wy;
        omegas[head * 3 + 2] = wz;
        head = (head + 1) % CAP;
        if (count < CAP) count++;
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    private static float dead(float w) {
        if (w > W_DEAD) return w - W_DEAD;
        if (w < -W_DEAD) return w + W_DEAD;
        return 0f;
    }

    /** 取 t 时刻的累积旋转（相对缓冲区最早样本），用最近样本做一次增量外推 */
    private double[] rotationAt(long t) {
        if (count == 0) return RotationMath.eye3();
        int idx = -1;
        for (int k = 0; k < count; k++) {
            int i = (head - 1 - k + CAP * 2) % CAP;   // 从最新往回找
            if (times[i] <= t) {
                idx = i;
                break;
            }
        }
        if (idx < 0) return RotationMath.eye3();
        double[] r = new double[9];
        System.arraycopy(rots, idx * 9, r, 0, 9);
        long dt = t - times[idx];
        if (dt > 0 && dt < 80_000_000L) {
            double[] inc = RotationMath.expMap(omegas[idx * 3], omegas[idx * 3 + 1],
                    omegas[idx * 3 + 2], dt / 1e9);
            r = RotationMath.mul3(r, inc);
        }
        return r;
    }

    /**
     * 从曝光时刻到上屏时刻的像素平面预测单应。
     *
     * @param t0Ns        曝光时刻（elapsedRealtimeNanos）
     * @param t1Ns        上屏时刻
     * @param rotationDeg 分析帧旋到显示方向的角度
     * @param kUnrot      未旋转分析帧的内参
     * @param wUnrot      未旋转分析帧宽
     * @param hUnrot      未旋转分析帧高
     * @return 3x3 单应，作用在显示方向像素坐标上；预测跨度不合理时返回 null
     */
    public double[] predictionHomography(long t0Ns, long t1Ns, int rotationDeg,
                                         double[] kUnrot, int wUnrot, int hUnrot) {
        if (!running || count < 2) return null;
        long span = t1Ns - t0Ns;
        if (span <= 0 || span > 250_000_000L) return null;

        double[] rc = rotationAt(t0Ns);
        double[] rd = rotationAt(t1Ns);
        // 推导（记住结论，别被"看起来反了"误导）：
        //   W(t) = 机体→世界的朝向，陀螺仪给的是机体系角速度，
        //   所以 W(t1) = W(t0)·R_body，即 R_body = W(t1)ᵀ·W(t0)；
        //   静止点的相机坐标 p_cam(t) = Cᵀ·W(t)ᵀ·p_world（C 为机体→相机轴映射），
        //   于是 p_cam(t1) = Cᵀ·R_bodyᵀ·C·p_cam(t0)。
        // 下面 first 算 R_bodyᵀ（= rdᵀ·rc，缓冲区里的 rots 就是 W），
        // 再由 bodyToCamera 做 Cᵀ(·)C 的共轭 —— 合起来正好是上面的式子。
        // 方向没有反；之前"开了更糟"是补得太多（补到 now 而不是补到预览末帧），
        // 见 MainActivity.previewLagNs() 的说明。
        double[] mBody = RotationMath.mul3(RotationMath.transpose(rd), rc);
        double[] rDelta = RotationMath.bodyToCamera(mBody);
        // 关键一步：分析帧先被旋到显示方向（rotationDeg 通常是 90），光学的光轴没变，
        // 所以"绕机体 x 轴的俯仰"在旋转后的图像里落在了水平方向。旋转矩阵必须先按
        // 同一个角度在光轴上共轭一次，俯仰才回到竖直、偏航才回到水平。
        // rot=0 时这一步是恒等变换，不影响横屏。
        if (rotationDeg != 0) {
            double[] rz = RotationMath.expMap(0, 0, Math.toRadians(rotationDeg), 1);
            rDelta = RotationMath.mul3(RotationMath.mul3(rz, rDelta),
                    RotationMath.transpose(rz));
        }
        double[] k = RotationMath.rotateK(rotationDeg, kUnrot, wUnrot, hUnrot);
        // 整体方向取反。实测（rot=90，补偿 100ms）报告"补偿越大越滞后"——
        // 说明上面这串推导虽然轴向对，但整体差一个逆：预测把框推向了运动的反方向，
        // 于是补得越多、看起来越落后。旋转的逆就是转置，这里统一翻一次。
        rDelta = RotationMath.transpose(rDelta);
        return RotationMath.homographyFromRotation(rDelta, k);
    }

    /** 当前是否在采样（HUD 用） */
    public boolean available() {
        return running && count >= 2;
    }

    /** 最近一次角速度（rad/s，机体轴 x/y/z），调试用 */
    public void lastRates(float[] out) {
        if (out == null || out.length < 3) return;
        out[0] = lastWx;
        out[1] = lastWy;
        out[2] = lastWz;
    }
}
