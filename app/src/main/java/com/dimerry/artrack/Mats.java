package com.dimerry.artrack;

import android.graphics.Bitmap;

import org.opencv.android.Utils;
import org.opencv.core.Mat;
import org.opencv.imgproc.Imgproc;

/** Bitmap → OpenCV Mat 的 Android 侧适配（core/ 里不能出现 Android 依赖） */
public final class Mats {

    private Mats() {
    }

    /**
     * 转成灰度 Mat，必要时先按 maxSide 缩放，避免 12MP 原图直接进 native 内存。
     */
    public static Mat gray(Bitmap bmp, int maxSide) {
        if (bmp == null) return null;
        Bitmap work = bmp;
        Bitmap scaled = null;
        int w = bmp.getWidth(), h = bmp.getHeight();
        int longSide = Math.max(w, h);
        if (maxSide > 0 && longSide > maxSide) {
            float s = maxSide / (float) longSide;
            scaled = Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(w * s)),
                    Math.max(1, Math.round(h * s)), true);
            work = scaled;
        }
        Mat rgba = new Mat();
        Mat gray = new Mat();
        try {
            Utils.bitmapToMat(work, rgba);
            if (rgba.channels() == 4) {
                Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY);
            } else if (rgba.channels() == 3) {
                Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGB2GRAY);
            } else {
                rgba.copyTo(gray);
            }
            return gray;
        } finally {
            rgba.release();
            if (scaled != null && !scaled.isRecycled()) scaled.recycle();
        }
    }
}