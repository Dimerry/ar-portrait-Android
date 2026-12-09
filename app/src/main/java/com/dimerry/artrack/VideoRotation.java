package com.dimerry.artrack;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 视频显示方向判定，单位是「顺时针角度」0/90/180/270。
 *
 * <p>容器里的 rotation 元数据不可靠：荣耀机型会把竖拍视频写成横帧 + rot，
 * 部分 iPhone 动态照片的 MOV 干脆没有 rotation 标记，还有的元数据和帧内容对不上。
 * 这里以配对的照片为参照做内容匹配：把视频若干帧分别旋转 0/90/180/270 后与照片
 * 做灰度归一化互相关，取最相似的角度；只有匹配不可信时才退回元数据。</p>
 *
 * <p>结果缓存在视频旁边的 {@code <name>.rot} 里，播放器和 AR 叠加层共用同一份，
 * 保证两条渲染链路方向一致，也避免每次扫描都重新解码比对。</p>
 */
public final class VideoRotation {

    private static final String TAG = "VideoRotation";
    private static final String SUFFIX = ".rotv2";
    private static final int GRID = 64;
    private static final int SAMPLE_LONG_SIDE = 128;
    private static final int[] ANGLES = {0, 90, 180, 270};
    /** 内容匹配分数低于此值时不采信，退回元数据 */
    private static final float MIN_SCORE = 0.30f;
    /** 最优与次优角度至少要拉开的差距，避免镜像/对称场景误判 */
    private static final float MIN_MARGIN = 0.05f;
    /** 高分判定：真实动态照片的匹配分数通常在 0.6 以上 */
    private static final float STRONG_SCORE = 0.45f;
    private static final float STRONG_MARGIN = 0.10f;

    private VideoRotation() {
    }

    // ---------------- 缓存 ----------------

    private static File sidecar(File video) {
        return new File(video.getParentFile(), video.getName() + SUFFIX);
    }

    /** 已缓存的角度；没有缓存返回 -1 */
    public static int cached(File video) {
        if (video == null) return -1;
        File f = sidecar(video);
        if (!f.isFile() || f.length() <= 0 || f.length() > 16) return -1;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int n = in.read(buf);
            int d = Integer.parseInt(new String(buf, 0, Math.max(0, n),
                    StandardCharsets.US_ASCII).trim());
            d = ((d % 360) + 360) % 360;
            return (d == 0 || d == 90 || d == 180 || d == 270) ? d : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static void write(File video, int deg) {
        File f = sidecar(video);
        File tmp = new File(video.getParentFile(), video.getName() + SUFFIX + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(String.valueOf(deg).getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (Throwable t) {
            try {
                tmp.delete();
            } catch (Throwable ignore) {
            }
            return;
        }
        if (!tmp.renameTo(f)) {
            try {
                tmp.delete();
            } catch (Throwable ignore) {
            }
        }
    }

    // ---------------- 对外入口 ----------------

    /** 计算并缓存方向；photo 可为 null（此时只按元数据判断） */
    public static int ensure(File photo, File video) {
        int c = cached(video);
        if (c >= 0) return c;
        int d = detect(photo, video);
        write(video, d);
        return d;
    }

    /** 通过目标库找到配对照片后计算并缓存；找不到返回 -1 */
    public static int ensureForVideo(Context ctx, File video) {
        int c = cached(video);
        if (c >= 0) return c;
        File photo = null;
        try {
            photo = TargetStore.get(ctx).photoForVideo(video.getAbsolutePath());
        } catch (Throwable ignore) {
        }
        if (photo == null || !photo.isFile()) return -1;
        return ensure(photo, video);
    }

    /**
     * 容器里声明的旋转角度（顺时针），不含任何兼容修正。
     * MediaMetadataRetriever 读不到时再退回 MediaExtractor 的轨道矩阵。
     */
    public static int rawRotation(File video) {
        if (video == null || !video.isFile()) return 0;
        int rot = 0;
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(video.getAbsolutePath());
            String v = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            if (v != null) rot = ((int) Float.parseFloat(v.trim())) % 360;
        } catch (Throwable ignore) {
        } finally {
            try {
                r.release();
            } catch (Throwable ignore) {
            }
        }
        if (rot < 0) rot += 360;
        if (rot == 0) rot = extractorRotation(video);
        return rot;
    }

    /**
     * 用于「解码后自己转」的渲染链路（AR 叠加层）：元数据 + 兼容修正。
     * 帧本身已是竖屏却带 rot=90/270 时忽略旋转，否则按元数据。
     */
    public static int metadata(File video) {
        int rot = rawRotation(video);
        if (rot == 0) return 0;
        int[] s = videoSize(video);
        if ((rot == 90 || rot == 270) && s != null && s[1] > s[0] && s[0] > 0) return 0;
        return rot;
    }

    private static int extractorRotation(File video) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(video.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat fmt = ex.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")
                        && fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                    int rot = fmt.getInteger(MediaFormat.KEY_ROTATION);
                    rot = ((rot % 360) + 360) % 360;
                    if (rot != 0) return rot;
                }
            }
        } catch (Throwable ignore) {
        } finally {
            try {
                ex.release();
            } catch (Throwable ignore) {
            }
        }
        return 0;
    }

    // ---------------- 内容匹配 ----------------

    private static int detect(File photo, File video) {
        int meta = metadata(video);
        // 有 rotation 元数据就信它：Honor/部分机型的 MediaMetadataRetriever 会把元数据
        // 先应用到取出的帧上，再拿这种帧做内容匹配会把方向算反。只有元数据缺失
        // （iPhone 动态照片的 MOV 常见）才用画面内容判断。
        if (meta != 0) return meta;
        if (photo == null || !photo.isFile()) return meta;

        Bitmap pb = null;
        try {
            pb = ImageKit.decodeSampledOriented(photo, SAMPLE_LONG_SIDE);
        } catch (Throwable ignore) {
        }
        if (pb == null) return meta;
        int pw = pb.getWidth(), ph = pb.getHeight();
        float[] ref = gray64(pb);
        pb.recycle();
        if (!hasContrast(ref)) return meta;

        List<Bitmap> frames = sampleFrames(video);
        if (frames.isEmpty()) return meta;

        int[] coded = videoSize(video);
        boolean haveAspect = coded != null && coded[0] > 0 && coded[1] > 0
                && coded[0] != coded[1] && pw > 0 && ph > 0 && pw != ph;
        boolean targetLandscape = pw > ph;

        float best = -2f, second = -3f;
        int bestDeg = meta;
        for (int deg : ANGLES) {
            // 照片方向是硬约束：横版照片配横版视频，只允许 0/180，绝不能转成竖版；
            // 只有「照片竖版 + 横帧视频」才允许 90/270，避免配错素材时靠相似度乱转。
            if (haveAspect) {
                boolean candLandscape = (coded[0] > coded[1]) ^ (deg == 90 || deg == 270);
                if (candLandscape != targetLandscape) continue;
            }
            float s = -2f;
            for (Bitmap frame : frames) {
                s = Math.max(s, score(ref, frame, deg));
            }
            if (s > best) {
                second = best;
                best = s;
                bestDeg = deg;
            } else if (s > second) {
                second = s;
            }
        }
        for (Bitmap frame : frames) frame.recycle();

        int chosen;
        if (best >= STRONG_SCORE && best - second >= STRONG_MARGIN) {
            chosen = bestDeg;
        } else if (best >= MIN_SCORE && best - second >= MIN_MARGIN && bestDeg != 180) {
            chosen = bestDeg;
        } else {
            // 匹配不可信：按照片/视频方向兜底（横版照片+横版视频永远不转）
            chosen = guessFromAspect(photo, video);
        }
        Log.i(TAG, "detect " + photo.getName() + " -> meta=" + meta + " best=" + bestDeg
                + " score=" + String.format(java.util.Locale.US, "%.3f", best)
                + " second=" + String.format(java.util.Locale.US, "%.3f", second)
                + " chosen=" + chosen);
        return chosen;
    }

    /** 内容匹配不可信时的兜底：竖版照片配横帧视频，按需要转 90° */
    private static int guessFromAspect(File photo, File video) {
        try {
            Bitmap pb = ImageKit.decodeSampledOriented(photo, 32);
            if (pb == null) return 0;
            boolean photoPortrait = pb.getHeight() > pb.getWidth();
            pb.recycle();
            int[] vs = videoSize(video);
            if (vs == null || vs[0] <= 0 || vs[1] <= 0) return 0;
            boolean videoLandscape = vs[0] > vs[1];
            boolean targetLandscape = !photoPortrait;
            // 帧方向和照片方向一致就不转；不一致时转 90°（正反方向无从判断，取 90）
            return videoLandscape == targetLandscape ? 0 : 90;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 视频轨道编码宽高（未按旋转交换） */
    public static int[] videoSize(File video) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(video.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")
                        && f.containsKey(MediaFormat.KEY_WIDTH)
                        && f.containsKey(MediaFormat.KEY_HEIGHT)) {
                    return new int[]{f.getInteger(MediaFormat.KEY_WIDTH),
                            f.getInteger(MediaFormat.KEY_HEIGHT)};
                }
            }
        } catch (Throwable ignore) {
        } finally {
            try {
                ex.release();
            } catch (Throwable ignore) {
            }
        }
        return null;
    }

    /** 取几个时间点的帧，统一缩到 128 长边以内；返回的 Bitmap 未按元数据旋转 */
    private static List<Bitmap> sampleFrames(File video) {
        List<Bitmap> out = new ArrayList<>();
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(video.getAbsolutePath());
            long dur = 0;
            String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (d != null) dur = Long.parseLong(d);
            if (dur <= 0) dur = 1000;
            long[] times = {dur / 20, dur / 4, dur / 3, dur / 2, (dur * 2) / 3,
                    (dur * 3) / 4, (dur * 9) / 10};
            for (long t : times) {
                Bitmap b = frameAt(r, t);
                if (b != null) out.add(b);
                if (out.size() >= 6) break;
            }
        } catch (Throwable ignore) {
        } finally {
            try {
                r.release();
            } catch (Throwable ignore) {
            }
        }
        return out;
    }

    private static Bitmap frameAt(MediaMetadataRetriever r, long ms) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                return r.getScaledFrameAtTime(ms * 1000L,
                        MediaMetadataRetriever.OPTION_CLOSEST,
                        SAMPLE_LONG_SIDE, SAMPLE_LONG_SIDE);
            }
            Bitmap b = r.getFrameAtTime(ms * 1000L,
                    MediaMetadataRetriever.OPTION_CLOSEST);
            if (b == null) return null;
            int longSide = Math.max(b.getWidth(), b.getHeight());
            if (longSide > SAMPLE_LONG_SIDE) {
                float k = (float) SAMPLE_LONG_SIDE / longSide;
                Bitmap s = Bitmap.createScaledBitmap(b,
                        Math.max(1, Math.round(b.getWidth() * k)),
                        Math.max(1, Math.round(b.getHeight() * k)), true);
                if (s != b) b.recycle();
                b = s;
            }
            return b;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 把帧按 deg 顺时针旋转后缩成 64x64 灰度，和照片算归一化互相关 */
    private static float score(float[] ref, Bitmap frame, int deg) {
        Bitmap src = frame;
        Bitmap rotated = null;
        try {
            if (deg != 0) {
                Matrix m = new Matrix();
                m.postRotate(deg);
                rotated = Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
                src = rotated;
            }
            float[] g = gray64(src);
            return ncc(ref, g);
        } catch (Throwable t) {
            return -2f;
        } finally {
            if (rotated != null) rotated.recycle();
        }
    }

    private static float[] gray64(Bitmap b) {
        Bitmap s = Bitmap.createScaledBitmap(b, GRID, GRID, true);
        int[] px = new int[GRID * GRID];
        s.getPixels(px, 0, GRID, 0, 0, GRID, GRID);
        if (s != b) s.recycle();
        float[] g = new float[px.length];
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            g[i] = 0.299f * ((c >> 16) & 0xFF)
                    + 0.587f * ((c >> 8) & 0xFF)
                    + 0.114f * (c & 0xFF);
        }
        return g;
    }

    private static boolean hasContrast(float[] g) {
        float min = Float.MAX_VALUE, max = -Float.MAX_VALUE;
        for (float v : g) {
            if (v < min) min = v;
            if (v > max) max = v;
        }
        return max - min > 12f;
    }

    private static float ncc(float[] a, float[] b) {
        float ma = 0, mb = 0;
        for (int i = 0; i < a.length; i++) {
            ma += a[i];
            mb += b[i];
        }
        ma /= a.length;
        mb /= b.length;
        float num = 0, da = 0, db = 0;
        for (int i = 0; i < a.length; i++) {
            float x = a[i] - ma;
            float y = b[i] - mb;
            num += x * y;
            da += x * x;
            db += y * y;
        }
        if (da < 1e-4f || db < 1e-4f) return -2f;
        return num / (float) Math.sqrt(da * db);
    }
}
