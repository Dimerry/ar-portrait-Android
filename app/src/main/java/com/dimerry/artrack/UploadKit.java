package com.dimerry.artrack;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 相册多选上传共用工具：取系统相册的显示名、复制到应用缓存、按扩展名推 MIME。
 * 拍摄界面的「相册」键与设置里的「上传照片」共用同一套读取逻辑。
 */
public final class UploadKit {

    private static final String TAG = "UploadKit";

    private UploadKit() {
    }

    public static String displayName(Context ctx, Uri uri) {
        ContentResolver cr = ctx.getContentResolver();
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) return sanitize(n);
            }
        } catch (Throwable t) {
            Log.w(TAG, "display name failed", t);
        }
        return "upload_" + System.currentTimeMillis() + ".jpg";
    }

    public static String sanitize(String name) {
        String n = name == null ? "" : name.replace('/', '_').replace('\\', '_');
        return n.isEmpty() ? "upload.jpg" : n;
    }

    public static File copyToCache(Context ctx, Uri uri, String name) {
        File dir = new File(ctx.getCacheDir(), "upload");
        if (!dir.exists() && !dir.mkdirs()) return null;
        File out = new File(dir, sanitize(name));
        try (InputStream in = ctx.getContentResolver().openInputStream(uri);
             OutputStream os = new FileOutputStream(out)) {
            if (in == null) return null;
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            return out.length() > 0 ? out : null;
        } catch (Throwable t) {
            Log.w(TAG, "copy failed", t);
            return null;
        }
    }

    public static String mimeOf(String name) {
        return mimeOfKind(kindFromName(name));
    }

    /** 按文件头判断真实类型，不信任扩展名：文件管理器把名字截断也不影响 */
    public static String kindOf(File f) {
        if (f == null || !f.isFile()) return "unknown";
        try (InputStream in = new FileInputStream(f)) {
            byte[] head = new byte[64];
            int n = in.read(head);
            String k = kindOf(head, n);
            if (!"unknown".equals(k)) return k;
        } catch (Throwable t) {
            Log.w(TAG, "sniff failed " + f.getName(), t);
        }
        return kindFromName(f.getName());
    }

    public static String mimeOf(File f) {
        return mimeOfKind(kindOf(f));
    }

    public static String mimeOfKind(String kind) {
        if (kind == null) return "image/jpeg";
        switch (kind) {
            case "heic": return "image/heic";
            case "png": return "image/png";
            case "webp": return "image/webp";
            case "gif": return "image/gif";
            case "mp4": return "video/mp4";
            case "mov": return "video/quicktime";
            default: return "image/jpeg";
        }
    }

    public static boolean isJpeg(File f) {
        return "jpg".equals(kindOf(f));
    }

    /** ISO-BMFF 的 HEIF 品牌（与服务端 media.rs 的清单保持一致） */
    private static final String[] HEIF_BRANDS = {"heic", "heix", "hevc", "heis", "hevm", "hevs", "msf1"};
    /** ISO-BMFF 的视频品牌（含 QuickTime） */
    private static final String[] MP4_BRANDS = {"isom", "iso2", "iso4", "iso5", "iso6", "mp41", "mp42", "avc1", "qt  "};

    private static String kindOf(byte[] d, int n) {
        if (d == null || n < 12) return "unknown";
        if ((d[0] & 0xFF) == 0xFF && (d[1] & 0xFF) == 0xD8 && (d[2] & 0xFF) == 0xFF) return "jpg";
        if ((d[0] & 0xFF) == 0x89 && d[1] == 0x50 && d[2] == 0x4E && d[3] == 0x47) return "png";
        if (d[0] == 'R' && d[1] == 'I' && d[2] == 'F' && d[3] == 'F'
                && n >= 12 && d[8] == 'W' && d[9] == 'E' && d[10] == 'B' && d[11] == 'P') return "webp";
        if (d[0] == 'G' && d[1] == 'I' && d[2] == 'F' && d[3] == '8') return "gif";
        if (!(d[4] == 'f' && d[5] == 't' && d[6] == 'y' && d[7] == 'p')) return "unknown";

        String major = new String(d, 8, 4, java.nio.charset.StandardCharsets.US_ASCII);
        boolean heif = contains(HEIF_BRANDS, major) || "mif1".equals(major) || "mif2".equals(major);
        boolean mp4 = contains(MP4_BRANDS, major);
        for (int off = 16; off + 4 <= Math.min(n, 64); off += 4) {
            String brand = new String(d, off, 4, java.nio.charset.StandardCharsets.US_ASCII);
            if (contains(HEIF_BRANDS, brand)) heif = true;
            if (contains(MP4_BRANDS, brand)) mp4 = true;
        }
        if (heif) return "heic";
        if (mp4) return "qt  ".equals(major) ? "mov" : "mp4";
        return "unknown";
    }

    private static boolean contains(String[] arr, String s) {
        for (String a : arr) if (a.equals(s)) return true;
        return false;
    }

    private static String kindFromName(String name) {
        String n = name == null ? "" : name.toLowerCase();
        if (n.endsWith(".heic") || n.endsWith(".heif")) return "heic";
        if (n.endsWith(".png")) return "png";
        if (n.endsWith(".webp")) return "webp";
        if (n.endsWith(".gif")) return "gif";
        // 视频：服务端只认 MP4/MOV
        if (n.endsWith(".mp4") || n.endsWith(".m4v")) return "mp4";
        if (n.endsWith(".mov")) return "mov";
        return "jpg";
    }

    /** 这个 Uri 是视频还是照片。优先看 ContentResolver 的 MIME，拿不到时退回扩展名 */
    public static boolean isVideo(Context ctx, Uri u) {
        try {
            String t = ctx.getContentResolver().getType(u);
            if (t != null && t.startsWith("video/")) return true;
            if (t != null && t.startsWith("image/")) return false;
        } catch (Throwable ignore) {
        }
        String n = displayName(ctx, u).toLowerCase();
        return n.endsWith(".mp4") || n.endsWith(".mov") || n.endsWith(".m4v")
                || n.endsWith(".3gp") || n.endsWith(".webm") || n.endsWith(".mkv");
    }

    /**
     * 一次上传的选择结果：
     * - 1..N 张照片（各自成为一个作品，视频以后可以单独补）
     * - 或「1 张照片 + 1 段视频」
     * 多段视频、或多张照片配 1 段视频都不接受（避免一次请求里出现无法对应成作品的关系）。
     */
    public static final class Batch {
        public final java.util.List<Uri> photos = new java.util.ArrayList<>();
        public final java.util.List<Uri> videos = new java.util.ArrayList<>();
        /** 非空表示组合不合法，直接 toast 它 */
        public String error;
    }

    public static Batch classify(Context ctx, java.util.List<Uri> uris) {
        Batch b = new Batch();
        if (uris != null) {
            for (Uri u : uris) {
                if (isVideo(ctx, u)) b.videos.add(u);
                else b.photos.add(u);
            }
        }
        if (b.photos.isEmpty()) {
            b.error = b.videos.isEmpty() ? "请选择照片" : "请至少选择一张照片（视频要配一张照片）";
        } else if (b.videos.size() > 1) {
            b.error = "一次最多上传 1 段视频，请分批上传";
        } else if (!b.videos.isEmpty() && b.photos.size() > 1) {
            b.error = "1 段视频只能配 1 张照片，请分批上传";
        }
        return b;
    }
}
