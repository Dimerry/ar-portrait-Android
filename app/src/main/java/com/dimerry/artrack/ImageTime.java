package com.dimerry.artrack;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;
import android.util.Log;

import androidx.exifinterface.media.ExifInterface;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 图片创建时间：作品默认名要用它（服务端按这个时间生成标题）。
 *
 * <p>优先级：
 * <ol>
 *   <li>原图 EXIF {@code DateTimeOriginal}（相机/手机写入的拍摄时间，最可靠）</li>
 *   <li>系统相册的 {@code DATE_TAKEN} / {@code DATE_ADDED}</li>
 *   <li>文件修改时间（没有 EXIF 的截图、导出图等）</li>
 *   <li>当前时间（兜底，理论上不会走到）</li>
 * </ol>
 *
 * <p>注意必须在 {@link MediaPrep#prepare} 之前调用：HEIC 在本地转成 JPEG 后
 * EXIF 会丢，转完再读就只能拿到文件时间了。
 */
final class ImageTime {

    private static final String TAG = "ImageTime";
    private static final String EXIF_FMT = "yyyy:MM:dd HH:mm:ss";

    private ImageTime() {
    }

    /** 按优先级取一张图片的创建时间（毫秒时间戳，必定 &gt; 0）。 */
    static long best(Context ctx, Uri uri, File file) {
        long ms = fromExif(file);
        if (ms <= 0) ms = fromMediaStore(ctx, uri);
        if (ms <= 0 && file != null) ms = file.lastModified();
        if (ms <= 0) ms = System.currentTimeMillis();
        return ms;
    }

    /** EXIF DateTimeOriginal（缺失时退回 DateTime）。 */
    static long fromExif(File f) {
        if (f == null || !f.isFile()) return 0L;
        try {
            ExifInterface ex = new ExifInterface(f.getAbsolutePath());
            long ms = parse(ex.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL));
            if (ms > 0) return ms;
            return parse(ex.getAttribute(ExifInterface.TAG_DATETIME));
        } catch (Throwable t) {
            Log.w(TAG, "exif time failed: " + f.getName(), t);
            return 0L;
        }
    }

    /** 系统相册的 DATE_TAKEN（毫秒）或 DATE_ADDED（秒）。 */
    static long fromMediaStore(Context ctx, Uri uri) {
        if (ctx == null || uri == null
                || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            return 0L;
        }
        try (Cursor c = ctx.getContentResolver().query(uri,
                new String[]{MediaStore.Images.Media.DATE_TAKEN,
                        MediaStore.Images.Media.DATE_ADDED},
                null, null, null)) {
            if (c != null && c.moveToFirst()) {
                long ms = c.getLong(0);
                if (ms > 0) return ms;
                long sec = c.getLong(1);
                if (sec > 0) return sec * 1000L;
            }
        } catch (Throwable t) {
            Log.w(TAG, "media date failed: " + uri, t);
        }
        return 0L;
    }

    /** `2021:11:19 20:42:58` → 毫秒；格式不对返回 0。 */
    private static long parse(String s) {
        if (s == null || s.trim().length() < 19) return 0L;
        try {
            SimpleDateFormat f = new SimpleDateFormat(EXIF_FMT, Locale.US);
            f.setLenient(false);
            Date d = f.parse(s.trim().substring(0, 19));
            long ms = d == null ? 0L : d.getTime();
            // 相机偶尔写 0000:00:00，解析可能得到 0 或负数
            return ms > 0 ? ms : 0L;
        } catch (Throwable t) {
            return 0L;
        }
    }
}
