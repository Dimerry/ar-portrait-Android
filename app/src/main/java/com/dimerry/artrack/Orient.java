package com.dimerry.artrack;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.util.Log;

import androidx.exifinterface.media.ExifInterface;

import java.io.File;

/**
 * EXIF 方向救火队。
 *
 * <p>{@link android.graphics.BitmapFactory} 只解码像素、不看 EXIF Orientation：
 * 手机竖拍的照片在文件里往往是「横向像素 + 方向 6/8」，直接解码出来是躺着的。
 * 目标库以前就是直接吃这种位图，于是模板躺了 90° —— ORB 描述子本身旋转不变，
 * 识别照样能命中，但单应矩阵是从「躺着的模板」算的，叠加视频跟着转了 90°
 * 并按错误的宽高比裁掉一大半。</p>
 */
public final class Orient {

    private static final String TAG = "Orient";

    private Orient() {
    }

    /** 按 EXIF Orientation 把位图转正；方向为 1 或解析失败时原样返回。 */
    public static Bitmap apply(File f, Bitmap bmp) {
        if (f == null || bmp == null) return bmp;
        int o = of(f);
        Matrix m = matrixFor(o);
        if (m == null) return bmp;
        try {
            Bitmap out = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
            if (out != null && out != bmp) bmp.recycle();
            return out == null ? bmp : out;
        } catch (Throwable t) {
            Log.w(TAG, "apply orientation failed: " + f.getName(), t);
            return bmp;
        }
    }

    /** 文件的 EXIF 方向值；读不到按 1（正常）处理。 */
    public static int of(File f) {
        if (f == null || !f.isFile()) return ExifInterface.ORIENTATION_NORMAL;
        try {
            return new ExifInterface(f.getAbsolutePath())
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION,
                            ExifInterface.ORIENTATION_NORMAL);
        } catch (Throwable t) {
            return ExifInterface.ORIENTATION_NORMAL;
        }
    }

    /** 需要旋转/镜像时返回矩阵，方向正常返回 null */
    private static Matrix matrixFor(int o) {
        Matrix m = new Matrix();
        switch (o) {
            case ExifInterface.ORIENTATION_ROTATE_90:
                m.postRotate(90);
                break;
            case ExifInterface.ORIENTATION_ROTATE_180:
                m.postRotate(180);
                break;
            case ExifInterface.ORIENTATION_ROTATE_270:
                m.postRotate(270);
                break;
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
                m.postScale(-1f, 1f);
                break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL:
                m.postScale(1f, -1f);
                break;
            case ExifInterface.ORIENTATION_TRANSPOSE:
                m.postRotate(90);
                m.postScale(-1f, 1f);
                break;
            case ExifInterface.ORIENTATION_TRANSVERSE:
                m.postRotate(270);
                m.postScale(-1f, 1f);
                break;
            default:
                return null;
        }
        return m;
    }
}
