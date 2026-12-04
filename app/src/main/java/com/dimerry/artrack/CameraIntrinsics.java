package com.dimerry.artrack;

import android.hardware.camera2.CameraCharacteristics;
import android.util.SizeF;

import androidx.camera.camera2.interop.Camera2CameraInfo;
import androidx.camera.core.CameraInfo;

/**
 * 从 Camera2 特性里取像素焦距，供陀螺仪姿态预测使用。
 *
 * <p>f_px = f_mm * 输出宽度 / 传感器物理宽度。CameraX 的分析流一般用整个有源阵列，
 * 所以这个近似够用；个别机型有额外裁切，留了 {@link #focalScale} 供标定。</p>
 */
public final class CameraIntrinsics {

    /** 真机偏差较大时可整体缩放焦距 */
    public static volatile double focalScale = 1.0;

    private CameraIntrinsics() {
    }

    /**
     * 归一化焦距 fx/宽 = f_mm / 传感器物理宽度，与输出分辨率无关。
     * 乘上任意一帧的宽度就得到该帧的像素焦距（供 6 自由度平面位姿约束用）。
     */
    public static double focalNorm(CameraInfo info) {
        try {
            if (info != null) {
                Camera2CameraInfo c2 = Camera2CameraInfo.from(info);
                float[] focals = c2.getCameraCharacteristic(
                        CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                SizeF phys = c2.getCameraCharacteristic(
                        CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                if (focals != null && focals.length > 0 && focals[0] > 0
                        && phys != null && phys.getWidth() > 0) {
                    return focalScale * focals[0] / phys.getWidth();
                }
            }
        } catch (Throwable ignore) {
        }
        return focalScale * 0.78;   // 约 66° 水平 FOV 的兜底，和 focalPx 保持一致
    }

    /**
     * @param info    CameraX 的 CameraInfo
     * @param widthPx 未旋转分析帧的宽度
     */
    public static double focalPx(CameraInfo info, int widthPx) {
        if (widthPx <= 0) return 800;
        try {
            if (info != null) {
                Camera2CameraInfo c2 = Camera2CameraInfo.from(info);
                float[] focals = c2.getCameraCharacteristic(
                        CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                SizeF phys = c2.getCameraCharacteristic(
                        CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                if (focals != null && focals.length > 0 && focals[0] > 0
                        && phys != null && phys.getWidth() > 0) {
                    return focalScale * focals[0] * widthPx / phys.getWidth();
                }
            }
        } catch (Throwable ignore) {
            // 老机型 / 非 camera2 后端：落到经验值
        }
        // 约 66° 水平 FOV 的兜底
        return focalScale * 0.78 * widthPx;
    }
}