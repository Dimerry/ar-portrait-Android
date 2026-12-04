package com.dimerry.artrack;

import org.opencv.core.Core;
import org.opencv.core.Mat;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;

/**
 * 分析帧的缩放/旋转。抽出来是为了 bench 能用完全相同的取帧路径，
 * 而不是各写一份"看起来一样"的实现。
 */
public final class FramePrep {

    private FramePrep() {
    }

    /**
     * 缩放到指定长边（不旋转）。
     *
     * @return 结果 Mat；无需缩放时直接返回 src，调用方不要释放
     */
    public static Mat scaleTo(Mat src, int longSide, Mat scratch) {
        int w = src.cols(), h = src.rows();
        if (w <= 0 || h <= 0) return src;
        double s = longSide / (double) Math.max(w, h);
        if (s >= 0.999) return src;
        int nw = Math.max(16, (int) Math.round(w * s));
        int nh = Math.max(16, (int) Math.round(h * s));
        Mat dst = scratch == null ? new Mat() : scratch;
        Imgproc.resize(src, dst, new Size(nw, nh), 0, 0, Imgproc.INTER_AREA);
        return dst;
    }

    /** 按 rotation 旋到显示方向；rotation 为 0 时直接返回 src */
    public static Mat rotate(Mat src, int rotation, Mat scratchRot) {
        if (rotation == 0) return src;
        Mat dst = scratchRot == null ? new Mat() : scratchRot;
        Core.rotate(src, dst, rotateCode(rotation));
        return dst;
    }

    public static int rotateCode(int rotationDeg) {
        switch (rotationDeg) {
            case 90:
                return Core.ROTATE_90_CLOCKWISE;
            case 180:
                return Core.ROTATE_180;
            case 270:
                return Core.ROTATE_90_COUNTERCLOCKWISE;
            default:
                return -1;
        }
    }
}