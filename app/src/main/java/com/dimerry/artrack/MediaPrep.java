package com.dimerry.artrack;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Log;
import android.util.Size;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 上传前本地预处理：把「动态照片」拆成静态主图 + 内嵌视频，把 HEIC 转成 JPEG。
 *
 * <p>为什么在客户端做：
 * <ul>
 *   <li>服务端对 HEIC 会再转一次 JPEG、对视频会重新编码，落盘内容与本地原文件不同；
 *       上传前先按本地能控制的格式处理，服务端只是原样存图 + 转码视频，
 *       本地上传后可以直接用这份文件入目标库，不必等同步下载回来。</li>
 *   <li>文件管理器会把长文件名截断，看不到 .heic/.jpg；这里只按文件头判断，
 *       不依赖扩展名。</li>
 * </ul>
 *
 * <p>预处理失败一律回退原文件，不让上传失败。临时文件由 {@link Prepared#cleanup()} 删除。
 */
public final class MediaPrep {

    private static final String TAG = "MediaPrep";
    /** 动态照片的视频一定在文件尾部，只扫最后 64 MB（与服务端上限一致） */
    private static final long SCAN_BYTES = 64L * 1024 * 1024;
    /** 小于 512 KB 的文件不可能是动态照片，省一次扫描 */
    private static final long MIN_MOTION_BYTES = 512L * 1024;
    private static final int CHUNK = 1024 * 1024;
    private static final String[] MP4_BRANDS = {
            "isom", "iso2", "iso4", "iso5", "iso6", "mp41", "mp42", "avc1", "qt  "
    };

    private MediaPrep() {
    }

    public static final class Prepared {
        /** 实际上传的主图（可能是转换后的临时文件） */
        public File image;
        public String imageMime = "image/jpeg";
        /** 实际上传的视频（可能是从动态照片里拆出来的临时文件），可为 null */
        public File video;
        public String videoMime = "video/mp4";
        public String imageKind = "unknown";
        public boolean imageConverted;

        private final List<File> temps = new ArrayList<>();

        /** 删除预处理生成的临时文件；原始文件不受影响 */
        public void cleanup() {
            for (File f : temps) {
                try {
                    if (f != null && f.exists()) f.delete();
                } catch (Throwable ignore) {
                }
            }
            temps.clear();
        }

        private void temp(File f) {
            if (f != null) temps.add(f);
        }
    }

    /**
     * @param image         从相册复制到本地的原图
     * @param selectedVideo 用户单独选的视频，可为 null
     */
    public static Prepared prepare(Context ctx, File image, File selectedVideo) {
        Prepared p = new Prepared();
        p.image = image;
        p.imageKind = UploadKit.kindOf(image);
        p.imageMime = UploadKit.mimeOfKind(p.imageKind);

        if (selectedVideo != null && selectedVideo.isFile() && selectedVideo.length() > 0) {
            p.video = selectedVideo;
            p.videoMime = UploadKit.mimeOf(selectedVideo);
        }

        File dir = new File(ctx.getCacheDir(), "upload_prep");
        if (!dir.exists() && !dir.mkdirs()) return p;

        if ("heic".equals(p.imageKind)) {
            File jpg = newTemp(dir, "img", ".jpg");
            if (decodeToJpeg(image, jpg)) {
                p.image = jpg;
                p.imageMime = "image/jpeg";
                p.imageConverted = true;
                p.temp(jpg);
            } else {
                // 部分老机型不能解 HEIC：回退原图，交给服务端转
                try {
                    jpg.delete();
                } catch (Throwable ignore) {
                }
            }
            // 图转成功才拆视频；否则服务端转 HEIC 时仍会自己抽轨，避免重复/孤儿
            if (p.video == null && p.imageConverted) {
                Extracted ex = extractEmbedded(dir, image);
                if (ex != null) {
                    p.video = ex.file;
                    p.videoMime = "video/mp4";
                    p.temp(ex.file);
                }
            }
        } else if ("jpg".equals(p.imageKind)
                && image != null && image.length() >= MIN_MOTION_BYTES) {
            // 即使已经单独选了视频，也把 JPEG 尾部内嵌视频切掉：
            // 否则服务端还会再抽一份没人引用的孤儿视频。
            Extracted ex = extractEmbedded(dir, image);
            if (ex != null) {
                File cut = newTemp(dir, "img", ".jpg");
                if (copyRange(image, 0, ex.start, cut) && "jpg".equals(UploadKit.kindOf(cut))) {
                    p.image = cut;
                    p.imageMime = "image/jpeg";
                    p.imageConverted = true;
                    p.temp(cut);
                    if (p.video == null) {
                        p.video = ex.file;
                        p.videoMime = "video/mp4";
                            p.temp(ex.file);
                    } else {
                        try {
                            ex.file.delete();
                        } catch (Throwable ignore) {
                        }
                    }
                } else {
                    try {
                        cut.delete();
                        ex.file.delete();
                    } catch (Throwable ignore) {
                    }
                }
            }
        }
        return p;
    }

    // ---------------- 拆动态照片 ----------------

    private static final class Extracted {
        final long start;
        final File file;

        Extracted(long start, File file) {
            this.start = start;
            this.file = file;
        }
    }

    /**
     * 从文件尾部找内嵌 MP4，切出来并用 MediaExtractor 验证「确有视频轨」才认。
     * 失败返回 null，不抛异常。
     */
    private static Extracted extractEmbedded(File dir, File src) {
        if (src == null || !src.isFile() || src.length() < MIN_MOTION_BYTES) return null;
        List<Long> candidates = findCandidates(src);
        for (long start : candidates) {
            File out = newTemp(dir, "vid", ".mp4");
            if (copyRange(src, start, src.length(), out)
                    && out.length() > 1024 && hasVideoTrack(out)) {
                return new Extracted(start, out);
            }
            try {
                out.delete();
            } catch (Throwable ignore) {
            }
        }
        return null;
    }

    /**
     * 从后往前扫尾部 64 MB，找 `ftyp` + MP4 品牌。返回候选 box 起点（ftyp 前 4 字节），
     * 越靠后越先试。分块读，避免为一次扫描分配几十 MB 内存。
     */
    private static List<Long> findCandidates(File f) {
        List<Long> hits = new ArrayList<>();
        Set<Long> seen = new LinkedHashSet<>();
        long size = f.length();
        long scanStart = Math.max(0, size - SCAN_BYTES);
        byte[] buf = new byte[CHUNK + 8];
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long end = size;
            while (end > scanStart && hits.size() < 8) {
                long from = Math.max(scanStart, end - CHUNK);
                int len = (int) (end - from);
                if (len < 12) break;
                raf.seek(from);
                raf.readFully(buf, 0, len);
                for (int i = len - 8; i >= 4; i--) {
                    if (buf[i] != 'f' || buf[i + 1] != 't' || buf[i + 2] != 'y' || buf[i + 3] != 'p') {
                        continue;
                    }
                    String brand = new String(buf, i + 4, 4, java.nio.charset.StandardCharsets.US_ASCII);
                    if (!isMp4Brand(brand)) continue;
                    long candidate = from + i - 4;
                    if (candidate < scanStart || candidate <= 0 || !seen.add(candidate)) continue;
                    hits.add(candidate);
                    if (hits.size() >= 8) break;
                }
                // 往前多留 8 字节，避免 ftyp 跨块漏掉
                end = from + 8;
            }
        } catch (Throwable t) {
            Log.w(TAG, "scan tail failed " + f.getName(), t);
        }
        return hits;
    }

    private static boolean isMp4Brand(String b) {
        for (String x : MP4_BRANDS) if (x.equals(b)) return true;
        return false;
    }

    public static boolean hasVideoTrack(File f) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat fmt = ex.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) return true;
            }
        } catch (Throwable ignore) {
        } finally {
            try {
                ex.release();
            } catch (Throwable ignore) {
            }
        }
        return false;
    }

    // ---------------- 文件操作 ----------------

    private static File newTemp(File dir, String prefix, String suffix) {
        return new File(dir, prefix + "_" + System.nanoTime() + suffix);
    }

    private static boolean copyRange(File src, long start, long end, File dst) {
        if (start < 0 || end <= start) return false;
        RandomAccessFile in = null;
        OutputStream out = null;
        try {
            in = new RandomAccessFile(src, "r");
            in.seek(start);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[256 * 1024];
            long left = end - start;
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n <= 0) break;
                out.write(buf, 0, n);
                left -= n;
            }
            out.flush();
            return dst.length() > 0;
        } catch (Throwable t) {
            Log.w(TAG, "copy range failed " + src.getName(), t);
            return false;
        } finally {
            try {
                if (in != null) in.close();
            } catch (Throwable ignore) {
            }
            try {
                if (out != null) out.close();
            } catch (Throwable ignore) {
            }
        }
    }

    /**
     * HEIC → JPEG，长边限制 4096，避免 48MP 图一次性吃掉几百 MB 内存。
     * API 28+ 用 ImageDecoder（会按 EXIF/irot 摆正方向）；老系统退回 BitmapFactory。
     */
    private static boolean decodeToJpeg(File src, File dst) {
        Bitmap bmp = null;
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                ImageDecoder.Source source = ImageDecoder.createSource(src);
                bmp = ImageDecoder.decodeBitmap(source, (decoder, info, s) -> {
                    Size size = info.getSize();
                    int w = Math.max(1, size.getWidth());
                    int h = Math.max(1, size.getHeight());
                    int longSide = Math.max(w, h);
                    if (longSide > 4096) {
                        float scale = 4096f / longSide;
                        decoder.setTargetSize(Math.max(1, Math.round(w * scale)),
                                Math.max(1, Math.round(h * scale)));
                    }
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                });
            } else {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(src.getAbsolutePath(), bounds);
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false;
                int longSide = Math.max(bounds.outWidth, bounds.outHeight);
                int sample = 1;
                while (longSide / sample > 4096) sample *= 2;

                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = sample;
                opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
                bmp = BitmapFactory.decodeFile(src.getAbsolutePath(), opts);
            }
            if (bmp == null) return false;
            try (OutputStream os = new FileOutputStream(dst)) {
                return bmp.compress(Bitmap.CompressFormat.JPEG, 92, os) && dst.length() > 0;
            }
        } catch (Throwable t) {
            Log.w(TAG, "heic decode failed " + src.getName(), t);
            return false;
        } finally {
            if (bmp != null) bmp.recycle();
        }
    }
}