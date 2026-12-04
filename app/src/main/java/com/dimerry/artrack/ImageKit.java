package com.dimerry.artrack;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.File;

/** 图片解码统一入口：采样解码 + EXIF 方向校正。 */
public final class ImageKit {

    private ImageKit() {
    }

    public static Bitmap decodeSampledOriented(File f, int maxSide) {
        return decodeSampledOriented(f, maxSide, false);
    }

    /**
     * @param slack true 时解码阈值放宽到 2*maxSide，用于缩略图保留细节
     */
    public static Bitmap decodeSampledOriented(File f, int maxSide, boolean slack) {
        if (f == null || !f.exists() || f.length() == 0) return null;
        try {
            BitmapFactory.Options probe = new BitmapFactory.Options();
            probe.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), probe);
            if (probe.outWidth <= 0 || probe.outHeight <= 0) return null;
            int sample = 1;
            int longSide = Math.max(probe.outWidth, probe.outHeight);
            int limit = slack ? maxSide * 2 : maxSide;
            while (longSide / sample > limit) sample *= 2;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap bmp = BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            return Orient.apply(f, bmp);
        } catch (Throwable t) {
            return null;
        }
    }
}
