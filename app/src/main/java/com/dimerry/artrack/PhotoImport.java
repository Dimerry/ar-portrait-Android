package com.dimerry.artrack;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/** 从系统相册 Uri 读取照片，统一处理解码、EXIF 旋正与文件名。 */
final class PhotoImport {

    private static final String TAG = "PhotoImport";

    private PhotoImport() {
    }

    /** 解码为最长边不超过 maxSide 的位图，并按 EXIF 方向旋正；失败返回 null */
    static Bitmap decode(Context ctx, Uri uri, int maxSide) {
        InputStream in = null;
        File tmp = null;
        try {
            ContentResolver cr = ctx.getContentResolver();
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            in = cr.openInputStream(uri);
            BitmapFactory.decodeStream(in, null, bounds);
            close(in);
            in = null;

            int sample = 1;
            int w = bounds.outWidth, h = bounds.outHeight;
            if (w <= 0 || h <= 0) return null;
            while (Math.max(w, h) / sample > maxSide) sample *= 2;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            in = cr.openInputStream(uri);
            Bitmap bmp = BitmapFactory.decodeStream(in, null, o);
            close(in);
            in = null;
            if (bmp == null) return null;

            int degrees = exifDegrees(ctx, uri);
            if (degrees != 0) bmp = rotate(bmp, degrees);
            return bmp;
        } catch (Throwable t) {
            Log.w(TAG, "decode failed", t);
            return null;
        } finally {
            close(in);
            if (tmp != null) tmp.delete();
        }
    }

    /** 读取照片创建时间（EXIF DateTimeOriginal / DateTimeDigitized / DateTime），失败返回 0 */
    static long takenTime(Context ctx, Uri uri) {
        InputStream in = null;
        try {
            in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) return 0;
            return exifTime(new ExifInterface(in));
        } catch (Throwable t) {
            return 0;
        } finally {
            close(in);
        }
    }

    static long takenTime(File f) {
        if (f == null || !f.isFile()) return 0;
        try {
            return exifTime(new ExifInterface(f.getAbsolutePath()));
        } catch (Throwable t) {
            return 0;
        }
    }

    private static long exifTime(ExifInterface exif) {
        String[] tags = {ExifInterface.TAG_DATETIME_ORIGINAL,
                ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_DATETIME};
        for (String tag : tags) {
            long t = parseExifTime(exif.getAttribute(tag));
            if (t > 0) return t;
        }
        return 0;
    }

    private static long parseExifTime(String v) {
        if (v == null) return 0;
        v = v.trim();
        if (v.isEmpty()) return 0;
        try {
            java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat(
                    "yyyy:MM:dd HH:mm:ss", java.util.Locale.US);
            fmt.setLenient(false);
            java.util.Date d = fmt.parse(v);
            return d == null ? 0 : d.getTime();
        } catch (Throwable ignore) {
            return 0;
        }
    }

    /** 相册里的显示名（已去掉路径与非法字符），取不到时用时间戳兜底 */
    static String displayName(Context ctx, Uri uri) {
        String fallback = "photo_" + System.currentTimeMillis() + ".jpg";
        try (Cursor c = ctx.getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null) {
                    n = simpleName(n);
                    if (!n.isEmpty()) return n;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "display name failed", t);
        }
        return fallback;
    }

    /** 仅保留文件名，去掉扩展名，去掉会破坏 index.txt 的字符 */
    static String simpleName(String raw) {
        String n = raw == null ? "" : raw;
        int slash = Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\'));
        if (slash >= 0) n = n.substring(slash + 1);
        int dot = n.lastIndexOf('.');
        if (dot > 0) n = n.substring(0, dot);
        n = n.replace('|', ' ').replace('\n', ' ').trim();
        if (n.length() > 60) n = n.substring(0, 60);
        return n;
    }

    private static int exifDegrees(Context ctx, Uri uri) {
        InputStream in = null;
        try {
            in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) return 0;
            ExifInterface exif = new ExifInterface(in);
            switch (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL)) {
                case ExifInterface.ORIENTATION_ROTATE_90:
                    return 90;
                case ExifInterface.ORIENTATION_ROTATE_180:
                    return 180;
                case ExifInterface.ORIENTATION_ROTATE_270:
                    return 270;
                default:
                    return 0;
            }
        } catch (Throwable t) {
            return 0;
        } finally {
            close(in);
        }
    }

    private static Bitmap rotate(Bitmap src, int degrees) {
        Matrix m = new Matrix();
        m.postRotate(degrees);
        Bitmap out = Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
        if (out != src) src.recycle();
        return out;
    }

    private static void close(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (Throwable ignore) {
            }
        }
    }

    /** 判断选中的 Uri 是否为视频（优先看 MIME，其次看扩展名） */
    static boolean isVideo(Context ctx, Uri uri) {
        if (uri == null) return false;
        try {
            String t = ctx.getContentResolver().getType(uri);
            if (t != null && !t.isEmpty()) return t.startsWith("video/");
        } catch (Throwable ignore) {
        }
        String s = uri.toString().toLowerCase(java.util.Locale.US);
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        return s.endsWith(".mp4") || s.endsWith(".mov") || s.endsWith(".mkv")
                || s.endsWith(".webm") || s.endsWith(".3gp") || s.endsWith(".avi")
                || s.endsWith(".m4v");
    }

    /** 取视频首帧作为识别目标封面，按视频旋转信息旋正并缩到 maxSide 以内；失败返回 null */
    static Bitmap videoFrame(Context ctx, Uri uri, int maxSide) {
        android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
        try {
            r.setDataSource(ctx, uri);
            Bitmap bmp = r.getFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (bmp == null) return null;
            int degrees = 0;
            try {
                String rot = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                if (rot != null) degrees = ((int) Float.parseFloat(rot)) % 360;
            } catch (Throwable ignore) {
            }
            if (degrees != 0) bmp = rotate(bmp, degrees);
            int longSide = Math.max(bmp.getWidth(), bmp.getHeight());
            if (longSide > maxSide) {
                float scale = (float) maxSide / longSide;
                Bitmap scaled = Bitmap.createScaledBitmap(bmp,
                        Math.max(1, Math.round(bmp.getWidth() * scale)),
                        Math.max(1, Math.round(bmp.getHeight() * scale)), true);
                if (scaled != bmp) bmp.recycle();
                bmp = scaled;
            }
            return bmp;
        } catch (Throwable t) {
            Log.w(TAG, "video frame failed", t);
            return null;
        } finally {
            try {
                r.release();
            } catch (Throwable ignore) {
            }
        }
    }

    /** 把视频 Uri 复制到目标目录（同名则保留原文件），返回落盘文件；失败返回 null */
    static File copyVideo(Context ctx, Uri uri, File dstDir, String fileName) {
        if (dstDir == null) return null;
        if (!dstDir.exists() && !dstDir.mkdirs()) return null;
        File out = new File(dstDir, fileName);
        InputStream in = null;
        OutputStream os = null;
        try {
            in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) return null;
            os = new FileOutputStream(out);
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            os.flush();
            if (out.length() <= 0) {
                out.delete();
                return null;
            }
            return out;
        } catch (Throwable t) {
            Log.w(TAG, "copy video failed", t);
            out.delete();
            return null;
        } finally {
            close(in);
            if (os != null) {
                try {
                    os.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /** 解码本地文件为最长边不超过 maxSide 的位图，并按 EXIF 方向旋正；失败返回 null */
    static Bitmap decodeFile(File f, int maxSide) {
        if (f == null || !f.isFile()) return null;
        Bitmap bmp = null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), bounds);
            int w = bounds.outWidth, h = bounds.outHeight;
            if (w <= 0 || h <= 0) return null;

            int sample = 1;
            while (Math.max(w, h) / sample > maxSide) sample *= 2;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            bmp = BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            if (bmp == null) return null;

            int degrees = 0;
            try {
                ExifInterface exif = new ExifInterface(f.getAbsolutePath());
                switch (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL)) {
                    case ExifInterface.ORIENTATION_ROTATE_90:
                        degrees = 90;
                        break;
                    case ExifInterface.ORIENTATION_ROTATE_180:
                        degrees = 180;
                        break;
                    case ExifInterface.ORIENTATION_ROTATE_270:
                        degrees = 270;
                        break;
                    default:
                        degrees = 0;
                }
            } catch (Throwable ignore) {
            }
            if (degrees != 0) bmp = rotate(bmp, degrees);
            return bmp;
        } catch (Throwable t) {
            Log.w(TAG, "decode file failed", t);
            if (bmp != null) bmp.recycle();
            return null;
        }
    }

    /** 把 Uri 内容复制到指定文件（叠加视频持久化用）；失败返回 false 并清掉半截文件 */
    static boolean copyToFile(Context ctx, Uri uri, File dst) {
        InputStream in = null;
        OutputStream os = null;
        try {
            in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) return false;
            os = new FileOutputStream(dst);
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            os.flush();
            return dst.length() > 0;
        } catch (Throwable t) {
            Log.w(TAG, "copy to file failed", t);
            dst.delete();
            return false;
        } finally {
            close(in);
            if (os != null) {
                try {
                    os.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /** 本地文件复制（把预处理出的视频搬进目标库视频目录） */
    static boolean copyLocal(File src, File dst) {
        if (src == null || !src.isFile()) return false;
        InputStream in = null;
        OutputStream os = null;
        try {
            in = new java.io.FileInputStream(src);
            os = new FileOutputStream(dst);
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            os.flush();
            return dst.length() > 0;
        } catch (Throwable t) {
            Log.w(TAG, "copy local failed", t);
            dst.delete();
            return false;
        } finally {
            close(in);
            if (os != null) {
                try {
                    os.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /** 视频落盘扩展名：沿用原始后缀（白名单），取不到就用 .mp4 */
    static String videoExt(String name) {
        String n = name == null ? "" : name.toLowerCase(java.util.Locale.US);
        int dot = n.lastIndexOf('.');
        String ext = dot >= 0 ? n.substring(dot) : "";
        switch (ext) {
            case ".mp4":
            case ".mov":
            case ".m4v":
            case ".3gp":
            case ".webm":
            case ".mkv":
            case ".avi":
                return ext;
            default:
                return ".mp4";
        }
    }

    /** 把 Uri 原样搬到缓存目录（保底用于解码失败的格式） */
    static File copyTo(Context ctx, Uri uri, String fileName) {
        File dir = new File(ctx.getCacheDir(), "import");
        if (!dir.exists() && !dir.mkdirs()) return null;
        File out = new File(dir, fileName);
        InputStream in = null;
        OutputStream os = null;
        try {
            in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) return null;
            os = new FileOutputStream(out);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            return out.length() > 0 ? out : null;
        } catch (Throwable t) {
            return null;
        } finally {
            close(in);
            if (os != null) {
                try {
                    os.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }
}
