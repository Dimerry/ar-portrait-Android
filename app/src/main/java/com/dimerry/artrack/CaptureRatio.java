package com.dimerry.artrack;

/**
 * 拍摄比例。
 *
 * <p>CameraX 只保证 4:3 / 16:9 两种流比例，1:1 和 2:3 没有原生支持，所以统按
 * "拍全帧再中心裁剪"处理：预览画裁剪引导框，成片（照片/视频/动态照片里的短片）
 * 都按同一比例裁。</p>
 *
 * <p>标注按用户习惯竖屏写：1:1、2:3、3:4、16:9。横屏时同一个选项跟着设备转，
 * 例如 3:4 在横屏下就是 4:3 的横向构图。</p>
 */
public enum CaptureRatio {

    R1_1("1:1", 1f),
    R2_3("2:3", 2f / 3f),
    R3_4("3:4", 3f / 4f),
    // 16:9 标注本身是横向写法，竖屏时要转成 9:16，所以这里存竖屏比例 9/16
    R16_9("16:9", 9f / 16f);

    public final String label;
    /** 标注顺序的宽高比（竖屏） */
    private final float portraitRatio;

    CaptureRatio(String label, float portraitRatio) {
        this.label = label;
        this.portraitRatio = portraitRatio;
    }

    /** 当前显示方向下的宽高比（宽/高） */
    public float widthOverHeight(boolean landscape) {
        return landscape ? 1f / portraitRatio : portraitRatio;
    }

    public static CaptureRatio fromName(String name, CaptureRatio fallback) {
        if (name != null) {
            for (CaptureRatio r : values()) {
                if (r.name().equals(name)) return r;
            }
        }
        return fallback;
    }

    /**
     * 在给定源尺寸里算中心裁剪窗口。
     *
     * @return {x, y, w, h}
     */
    public int[] cropRect(int srcW, int srcH, boolean landscape) {
        float target = widthOverHeight(landscape);
        float src = srcW / (float) srcH;
        int w = srcW, h = srcH;
        if (src > target) {
            w = Math.round(srcH * target);
        } else {
            h = Math.round(srcW / target);
        }
        w = Math.min(srcW, Math.max(2, even(w)));
        h = Math.min(srcH, Math.max(2, even(h)));
        return new int[]{Math.max(0, (srcW - w) / 2), Math.max(0, (srcH - h) / 2), w, h};
    }

    private static int even(int v) {
        return v % 2 == 0 ? v : v - 1;
    }
}