package com.dimerry.artrack;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import androidx.media3.common.Effect;
import androidx.media3.common.MediaItem;
import androidx.media3.effect.Presentation;
import androidx.media3.effect.SingleColorLut;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.Effects;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.Transformer;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 视频后处理：按拍摄比例中心裁剪，并把当前滤镜烘焙进画面。
 *
 * <p>CameraX 只能录 4:3 / 16:9，1:1 和 2:3 必须重编码；滤镜又只作用在预览
 * 覆盖层上，录出来的是原始画面。两件事都需要一次转码，就合并成一遍做：
 * 用官方的 Media3 Transformer（裁剪用 {@link Presentation}，调色用
 * {@code SingleColorLut} 吃的 3D LUT），音轨、时间戳、封装细节都交给它。</p>
 */
public final class VideoCrop {

    private static final String TAG = "VideoCrop";
    private static final long TIMEOUT_S = 180;

    private VideoCrop() {
    }

    /**
     * 按比例裁剪并套用滤镜；失败时返回原文件（调用方继续用未裁剪/未调色的版本，不至于拍废）。
     *
     * @param ctx       用于构造 Transformer
     * @param src       源文件（会被删除，成功后由 out 取代）
     * @param ratio     目标比例
     * @param landscape 录制时的显示方向
     * @param lut       要烘焙进画面的滤镜，null 表示不调色
     * @param trimStartMs 裁掉的头部时长（动态照片预录里快门之前那段），0 表示不裁
     */
    public static File crop(Context ctx, File src, CaptureRatio ratio, boolean landscape,
                           LutFilter lut, long trimStartMs) {
        if (src == null || !src.isFile() || src.length() == 0) return src;
        int[] size = probe(src);
        if (size == null) return src;
        int[] rect = ratio.cropRect(size[0], size[1], landscape);
        // 预录：成片从「快门前 1.5 秒」开始，头部这段要剪掉
        long trim = Math.max(0, trimStartMs);
        if (trim > 0) {
            long dur = durationMs(src);
            // 留 300ms 余量，避免把结尾剪没了（编码启动比墙钟稍晚，时长会略短）
            if (dur > 0 && trim > dur - 300) trim = Math.max(0, dur - 300);
        }
        // 本来就是这个比例（差 1% 以内）且没有滤镜、也不用裁剪：不需要转码，原样用
        boolean needCrop = !(rect[2] >= size[0] * 0.99f && rect[3] >= size[1] * 0.99f);
        Bitmap hald = lut == null ? null : lut.toHaldBitmap();
        final boolean needTrim = trim > 0;
        final long trimMs = trim;
        if (!needCrop && hald == null && !needTrim) return src;

        List<Effect> videoEffects = new ArrayList<>();
        if (needCrop) {
            videoEffects.add(Presentation.createForWidthAndHeight(
                    rect[2], rect[3], Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP));
        }
        if (hald != null) {
            try {
                videoEffects.add(SingleColorLut.createFromBitmap(hald));
            } catch (Throwable t) {
                Log.w(TAG, "lut effect unavailable", t);
            }
        }
        if (videoEffects.isEmpty() && !needTrim) return src;

        File out = new File(src.getParentFile(), src.getName() + ".post.mp4");
        File tmp = new File(src.getParentFile(), src.getName() + ".post.tmp.mp4");
        //noinspection ResultOfMethodCallIgnored
        tmp.delete();

        HandlerThread thread = new HandlerThread("video-post");
        thread.start();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> error = new AtomicReference<>(null);
        try {
            Handler handler = new Handler(thread.getLooper());
            handler.post(() -> {
                try {
                    Transformer transformer = new Transformer.Builder(ctx)
                            .addListener(new Transformer.Listener() {
                                @Override
                                public void onCompleted(Composition composition, ExportResult result) {
                                    done.countDown();
                                }

                                @Override
                                public void onError(Composition composition, ExportResult result,
                                                    ExportException e) {
                                    error.set(e == null ? "transform error" : e.getMessage());
                                    done.countDown();
                                }
                            })
                            .build();
                    Effects effects = new Effects(Collections.emptyList(), videoEffects);
                    MediaItem.Builder mi = MediaItem.fromUri(Uri.fromFile(src)).buildUpon();
                    if (needTrim) {
                        // 头部裁剪交给播放器 seek，不额外多一遍转码
                        mi.setClippingConfiguration(new MediaItem.ClippingConfiguration.Builder()
                                .setStartPositionMs(trimMs)
                                .build());
                    }
                    EditedMediaItem item = new EditedMediaItem.Builder(mi.build())
                            .setEffects(effects)
                            .setRemoveAudio(false)
                            .build();
                    transformer.start(item, tmp.getAbsolutePath());
                } catch (Throwable t) {
                    error.set(String.valueOf(t));
                    done.countDown();
                }
            });
            if (!done.await(TIMEOUT_S, TimeUnit.SECONDS)) {
                Log.w(TAG, "video post timeout");
                return src;
            }
            if (error.get() != null || !tmp.isFile() || tmp.length() == 0) {
                Log.w(TAG, "video post failed: " + error.get());
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return src;
            }
            if (out.exists() && !out.delete()) return src;
            if (!tmp.renameTo(out)) return src;
            //noinspection ResultOfMethodCallIgnored
            src.delete();
            return out;
        } catch (Throwable t) {
            Log.w(TAG, "video post error", t);
            return src;
        } finally {
            thread.quitSafely();
        }
    }

    /** 文件时长（毫秒），取不到返回 0 */
    private static long durationMs(File f) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(f.getAbsolutePath());
            String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return d == null ? 0L : Long.parseLong(d);
        } catch (Throwable t) {
            return 0L;
        } finally {
            try {
                r.release();
            } catch (Throwable ignore) {
            }
        }
    }

    /** 用关键帧取宽高；顺带确认文件能被解析 */
    private static int[] probe(File f) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(f.getAbsolutePath());
            String w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            String rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            if (w == null || h == null) return null;
            int iw = Integer.parseInt(w), ih = Integer.parseInt(h);
            // 有些设备把方向写在 rotation 里，宽高是传感器方向
            if (rot != null && (Integer.parseInt(rot) == 90 || Integer.parseInt(rot) == 270)) {
                int t = iw;
                iw = ih;
                ih = t;
            }
            return iw > 0 && ih > 0 ? new int[]{iw, ih} : null;
        } catch (Throwable t) {
            return null;
        } finally {
            try {
                r.release();
            } catch (Throwable ignore) {
            }
        }
    }
}
