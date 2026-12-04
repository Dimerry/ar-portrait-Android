package com.dimerry.artrack;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.util.Log;
import android.util.Range;

import androidx.camera.camera2.interop.Camera2CameraControl;
import androidx.camera.camera2.interop.Camera2CameraInfo;
import androidx.camera.camera2.interop.CaptureRequestOptions;
import androidx.camera.core.Camera;

/**
 * 专业模式的手动参数：对焦距离、ISO、快门、白平衡。
 *
 * <p>CameraX 的公开 API 只有变焦/曝光补偿/对焦点，没有手动 ISO、快门、对焦距离；
 * 这些统一走 camera2 interop 的重复请求参数下发，null 表示该项回到自动。</p>
 */
final class ProCamera {

    private static final String TAG = "ProCamera";

    private Camera2CameraControl control;

    /** 最近对焦距离的倒数（屈光度）；0 表示该设备不支持手动对焦 */
    float maxFocusDiopters;
    Range<Integer> isoRange = new Range<>(100, 3200);
    Range<Long> shutterRange = new Range<>(1_000_000L, 100_000_000L);

    private Float focusDiopters;
    private Integer iso;
    private Long shutterNs;
    private Integer wbKelvin;
    /** 红绿微调：正 = 品红方向，负 = 绿方向 */
    private int wbTint;

    /** 相机重新绑定后调用；返回 false 表示这台设备用不了手动参数 */
    boolean attach(Camera camera) {
        try {
            control = Camera2CameraControl.from(camera.getCameraControl());
            Camera2CameraInfo info = Camera2CameraInfo.from(camera.getCameraInfo());
            Float d = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            maxFocusDiopters = d == null ? 0f : d;
            Range<Integer> ir = info.getCameraCharacteristic(
                    CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            if (ir != null) isoRange = ir;
            Range<Long> er = info.getCameraCharacteristic(
                    CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            if (er != null) shutterRange = er;
            apply();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "attach failed", t);
            control = null;
            maxFocusDiopters = 0f;
            return false;
        }
    }

    boolean ready() {
        return control != null;
    }

    boolean manualFocusSupported() {
        return maxFocusDiopters > 0.01f;
    }

    /** 屈光度：0 = 无穷远，越大越近；null = 自动对焦 */
    void setFocus(Float diopters) {
        focusDiopters = diopters;
        apply();
    }

    /** ISO；null = 自动 */
    void setIso(Integer value) {
        iso = value;
        apply();
    }

    /** 快门（纳秒）；null = 自动 */
    void setShutter(Long nanos) {
        shutterNs = nanos;
        apply();
    }

    /** 白平衡改走数字 LUT（见 MainActivity.currentLut），相机端保持自动 */
    void setWhiteBalance(Integer kelvin, int tint) {
        wbKelvin = kelvin;
        wbTint = kelvin == null ? 0 : tint;
    }

    /** 全部回到自动，并清掉之前下发的请求参数 */
    void reset() {
        focusDiopters = null;
        iso = null;
        shutterNs = null;
        wbKelvin = null;
        wbTint = 0;
        if (control != null) {
            try {
                control.clearCaptureRequestOptions();
            } catch (Throwable t) {
                Log.w(TAG, "clear failed", t);
            }
        }
    }

    private void apply() {
        if (control == null) return;
        CaptureRequestOptions.Builder b = new CaptureRequestOptions.Builder();
        if (focusDiopters != null) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_OFF);
            b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, focusDiopters);
        }
        if (iso != null || shutterNs != null) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE,
                    CaptureRequest.CONTROL_AE_MODE_OFF);
            if (iso != null) {
                b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso);
            }
            if (shutterNs != null) {
                b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, shutterNs);
            }
        }
        try {
            control.setCaptureRequestOptions(b.build());
        } catch (Throwable t) {
            Log.w(TAG, "apply failed", t);
        }
    }

    /**
     * 白平衡增益：以 5500K / 微调 0 为「中性参考」，把它当成 1.0 倍。
     *
     * <p>这样做有两个好处：默认位置拖动前后画面一致（不会一拖就偏色）；从任意位置
     * 拖回 5500K 也能回到和自动档相同的观感。增益三条一起归一到最小值=1，
     * 避免设备把 &lt;1 的通道钳成 1 而破坏比例。</p>
     */
    static float[] wbGains(int kelvin, int tint) {
        float[] want = rawGains(kelvin, tint);
        float[] base = rawGains(5500, 0);
        float gr = want[0] / base[0];
        float gg = want[1] / base[1];
        float gb = want[2] / base[2];
        float min = Math.min(gr, Math.min(gg, gb));
        if (min > 0f) {
            gr /= min;
            gg /= min;
            gb /= min;
        }
        return new float[]{clampGain(gr), clampGain(gg), clampGain(gb)};
    }

    /** 黑体近似：返回 (绿/红, 1, 绿/蓝) 的相对增益，红绿微调作用在绿通道上 */
    private static float[] rawGains(int kelvin, int tint) {
        double t = Math.max(1900, Math.min(12000, kelvin)) / 100.0;
        double r;
        double g;
        double b;
        if (t <= 66) {
            r = 255.0;
            g = 99.4708025861 * Math.log(t) - 161.1195681661;
        } else {
            r = 329.698727446 * Math.pow(t - 60, -0.1332047592);
            g = 288.1221695283 * Math.pow(t - 60, -0.0755148492);
        }
        if (t >= 66) {
            b = 255.0;
        } else if (t <= 19) {
            b = 0.0;
        } else {
            b = 138.5177312231 * Math.log(t - 10) - 305.0447927307;
        }
        r = Math.max(1, Math.min(255, r));
        g = Math.max(1, Math.min(255, g));
        b = Math.max(1, Math.min(255, b));
        float gr = (float) (g / r);
        float gg = 1f;
        float gb = (float) (g / b);
        int tintClamped = Math.max(-100, Math.min(100, tint));
        gg *= 1f - tintClamped / 100f * 0.35f;
        return new float[]{gr, gg, gb};
    }

    private static float clampGain(float v) {
        return Math.max(1f, Math.min(8f, v));
    }
}
