package com.dimerry.artrack;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * 命中后的叠加视频播放：MediaCodec 硬解 → 输出到 {@link VideoGlView} 的 SurfaceTexture
 * → GPU 按追踪四边形做透视贴图。
 *
 * <p>和旧实现（MediaMetadataRetriever 抽帧 → Bitmap → Canvas.drawBitmapMesh）相比：
 * 没有逐帧 JPEG/YUV→ARGB 转换、没有每帧上传大位图，帧率跟随源视频，
 * 1080p 也能稳定出帧，CPU 占用基本只剩解码器本身。
 *
 * <p>支持两种源：本地完整文件直接播；远程地址则边下边播（后台顺序下载写缓存，
 * 解码器按需读磁盘），不必等整段视频下完就能出画面。
 */
public class VideoOverlay {

    /** 解码/网络失败回调（主线程） */
    public interface ErrorSink {
        void onError(String msg);
    }

    /** 播放进度（0..100），主线程回调，仅本地/已缓存源可用 */
    public interface ProgressSink {
        void onProgress(int percent);
    }

    private static final String TAG = "VideoOverlay";

    /** 播放源 */
    public static final class Source {
        public final File local;
        public final String url;
        public final String cookie;
        public final File cache;
        /** 边下边播的缓存文件下满后回调（主线程），用于登记为本地文件 */
        public final Runnable onCached;
        /** 边下边播的下载进度（0..100），在下载线程回调，供状态栏显示真实缓冲进度 */
        public final ProgressSink downloadSink;

        private Source(File local, String url, String cookie, File cache, Runnable onCached,
                       ProgressSink downloadSink) {
            this.local = local;
            this.url = url;
            this.cookie = cookie;
            this.cache = cache;
            this.onCached = onCached;
            this.downloadSink = downloadSink;
        }

        public static Source ofFile(File f) {
            return new Source(f, null, null, null, null, null);
        }

        public static Source streaming(String url, String cookie, File cache) {
            return new Source(null, url, cookie, cache, null, null);
        }

        public static Source streaming(String url, String cookie, File cache, Runnable onCached) {
            return new Source(null, url, cookie, cache, onCached, null);
        }

        public static Source streaming(String url, String cookie, File cache, Runnable onCached,
                                       ProgressSink downloadSink) {
            return new Source(null, url, cookie, cache, onCached, downloadSink);
        }

        boolean sameAs(Source o) {
            if (o == null) return false;
            if (local != null || o.local != null) {
                return local != null && o.local != null && local.equals(o.local);
            }
            return url != null && url.equals(o.url);
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean running = false;
    private volatile boolean shutdown = false;
    /** 每次 play/stop 递增；旧解码/音轨线程看到代数变化就自行退出，不能复活。 */
    private volatile int playGen = 0;
    private Thread worker;
    private MediaCodec codec;
    private volatile MediaPlayer player;
    private volatile boolean muted = false;

    public void setMuted(boolean m) {
        muted = m;
        final MediaPlayer mp = player;
        if (mp != null) {
            try { mp.setVolume(m ? 0f : 1f, m ? 0f : 1f); } catch (Throwable ignore) {}
        }
    }
    private Source current;
    private CacheDataSource stream;
    private VideoGlView glView;

    public void attach(VideoGlView view) {
        this.glView = view;
    }

    public boolean isPlaying() {
        return running;
    }

    public void play(Context ctx, Source src, ErrorSink onError) {
        play(ctx, src, onError, null);
    }

    public void play(final Context ctx, final Source src, final ErrorSink onError,
                     final ProgressSink onProgress) {
        if (shutdown) {
            if (onError != null) main.post(() -> onError.onError("播放器已释放"));
            return;
        }
        if (src == null) return;
        if (src.local == null && src.url == null) return;
        if (src.local != null && (!src.local.exists() || src.local.length() == 0)) return;
        if (running && src.sameAs(current)) return;
        Trace.log("Video", "play src=" + (src.local != null ? src.local.getAbsolutePath() : src.url));
        stop();
        final int gen = ++playGen;
        running = true;
        current = src;
        CacheDataSource ownStream = null;

        if (src.local == null) {
            try {
                ownStream = new CacheDataSource(src.url, src.cookie, src.cache, () -> {
                    if (src.onCached != null) main.post(() -> {
                        if (gen == playGen) src.onCached.run();
                    });
                }, src.downloadSink);
                stream = ownStream;
                ownStream.start();
            } catch (Throwable t) {
                Log.w(TAG, "stream source failed", t);
                stream = null;
                error(onError, "无法建立视频数据流", gen);
                running = false;
                return;
            }
        }

        startAudio(ctx, src, gen);

        final CacheDataSource ds = ownStream;
        final Context appCtx = ctx.getApplicationContext();
        worker = new Thread(() -> decodeLoop(appCtx, src, ds, onError, onProgress, gen),
                "video-decode");
        worker.start();
    }

    // ---------------- 音轨 ----------------

    /**
     * 音轨线程：prepare() 对网络源会阻塞到缓冲就绪（甚至超时），放主线程会直接 ANR。
     * 用 HandlerThread 而不是裸线程，是因为 MediaPlayer 的部分路径要求调用线程有 Looper。
     */
    private volatile android.os.HandlerThread audioThread;
    private volatile Handler audioHandler;

    private Handler audioHandler() {
        if (shutdown) return null;
        if (audioHandler == null) {
            synchronized (this) {
                if (shutdown) return null;
                if (audioHandler == null) {
                    android.os.HandlerThread t = new android.os.HandlerThread("video-audio");
                    t.start();
                    audioThread = t;
                    audioHandler = new Handler(t.getLooper());
                }
            }
        }
        return audioHandler;
    }

    /** 退出时释放音轨线程（解码线程由 stop() 收口） */
    public void shutdown() {
        shutdown = true;
        stop();
        Handler h = audioHandler;
        audioHandler = null;
        if (h != null) h.removeCallbacksAndMessages(null);
        android.os.HandlerThread t = audioThread;
        audioThread = null;
        if (t != null) t.quitSafely();
    }

    private void startAudio(final Context ctx, final Source src, final int gen) {
        Handler h = audioHandler();
        if (h == null) return;
        h.post(() -> {
            if (!running || gen != playGen) return;
            MediaPlayer mp = null;
            try {
                mp = new MediaPlayer();
                if (src.local != null) {
                    mp.setDataSource(src.local.getAbsolutePath());
                } else {
                    Map<String, String> headers = new HashMap<>();
                    if (src.cookie != null && !src.cookie.isEmpty()) headers.put("Cookie", src.cookie);
                    mp.setDataSource(ctx, Uri.parse(src.url), headers);
                }
                mp.setLooping(true);
                mp.setVolume(muted ? 0f : 1f, muted ? 0f : 1f);
                mp.setOnErrorListener((m, what, extra) -> {
                    Log.w(TAG, "audio error " + what + "/" + extra);
                    return true;
                });
                mp.prepare();
                mp.start();
                Trace.log("Video", "audio started");
                if (running && gen == playGen) player = mp;
                else releasePlayer(mp);   // stop()/新 play 抢先了：自己造的播放器自己释放
            } catch (Throwable t) {
                Log.w(TAG, "audio prepare failed", t);
                Trace.log("Video", "audio failed", t);
                if (mp != null) releasePlayer(mp);
            }
        });
    }

    // ---------------- 视频解码（直接输出到 Surface） ----------------

    private void decodeLoop(final Context appCtx, final Source src,
                            final CacheDataSource ownStream,
                            final ErrorSink onError, final ProgressSink onProgress, final int gen) {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec c = null;
        boolean ownsSurface = false;
        Surface localSurface = null;
        try {
            if (gen != playGen) return;
            Trace.log("Decode", "start");
            if (src.local != null) {
                ex.setDataSource(src.local.getAbsolutePath());
            } else {
                CacheDataSource ds = ownStream;
                if (ds == null) {
                    error(onError, "视频数据流未建立", gen);
                    return;
                }
                ex.setDataSource(ds);
            }

            // 有些云端转码出来的片子第一条视频轨是 Dolby Vision 增强层
            // (video/dolby-vision)，本机没有这个解码器，createDecoderByType 直接
            // NAME_NOT_FOUND。这里按"能解的优先"挑轨道，DV 轨排在最后兜底。
            int vTrack = -1;
            MediaFormat fmt = null;
            int bestScore = Integer.MIN_VALUE;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith("video/")) continue;
                int score = mimeScore(mime);
                if (score > bestScore) {
                    bestScore = score;
                    vTrack = i;
                    fmt = f;
                }
            }
            if (vTrack < 0 || fmt == null) {
                error(onError, "视频轨道缺失", gen);
                return;
            }
            try {
                StringBuilder sb = new StringBuilder("tracks:");
                for (int i = 0; i < ex.getTrackCount(); i++) {
                    MediaFormat tf = ex.getTrackFormat(i);
                    sb.append(" [").append(i).append("] ")
                            .append(tf.getString(MediaFormat.KEY_MIME));
                    if (tf.containsKey(MediaFormat.KEY_WIDTH)) {
                        sb.append(' ').append(tf.getInteger(MediaFormat.KEY_WIDTH))
                                .append('x').append(tf.getInteger(MediaFormat.KEY_HEIGHT));
                    }
                    if (i == vTrack) sb.append(" <== picked");
                }
                Trace.log("Video", sb.toString());
            } catch (Throwable ignore) {
            }
            ex.selectTrack(vTrack);

            String mime = fmt.getString(MediaFormat.KEY_MIME);
            int rotation = 0;
            try {
                if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                    rotation = fmt.getInteger(MediaFormat.KEY_ROTATION);
                }
            } catch (Throwable ignore) {
            }
            // 部分机型（如 HONOR）会把视频帧直接编码成竖屏，却仍带 rot=90，
            // 再转一次就会“顺时针多转 90°”。帧本身已经是竖屏时忽略旋转元数据。
            int effectiveRot = rotation;
            int fw = 0, fh = 0;
            try {
                fw = fmt.getInteger(MediaFormat.KEY_WIDTH);
                fh = fmt.getInteger(MediaFormat.KEY_HEIGHT);
            } catch (Throwable ignore) {
            }
            if ((effectiveRot == 90 || effectiveRot == 270) && fh > fw && fw > 0) {
                effectiveRot = 0;
            }
            // 与播放器共用同一套判定：优先用配对照片做内容匹配（结果缓存在视频旁的 .rot），
            // 只有找不到照片/匹配不可信时才用上面的元数据。
            if (src.local != null) {
                int decided = VideoRotation.ensureForVideo(appCtx, src.local);
                if (decided >= 0) effectiveRot = decided;
            }
            final int rot = effectiveRot;
            final int vfw = fw, vfh = fh;
            Trace.log("VideoGl", "track " + fw + "x" + fh + " rot=" + rotation
                    + " effective=" + effectiveRot);
            final VideoGlView view = glView;
            if (view == null) {
                error(onError, "渲染层未初始化", gen);
                return;
            }
            if (gen != playGen) return;
            main.post(() -> {
                if (gen == playGen) view.setVideoRotation(rot);
            });
            try {
                main.post(() -> {
                    if (gen == playGen) view.setVideoSize(vfw, vfh);
                });
            } catch (Throwable ignore) {
            }

            view.ensureEngine();
            Surface surface = view.awaitVideoSurface(4000);
            if (surface == null) {
                String detail = view.lastError();
                Trace.log("VideoGl", "await timeout: "
                        + (detail == null || detail.isEmpty() ? "no detail" : detail));
                if (gen != playGen) return;
                // 兜底：GL 合成链路建不起来时改走 TextureView 直连，保证一定有画面
                view.setDirectMode(true);
                SurfaceTexture dst = view.displayTexture();
                if (dst == null) {
                    error(onError, "视频渲染层未就绪", gen);
                    return;
                }
                Trace.log("VideoGl", "fallback direct");
                surface = new Surface(dst);
                ownsSurface = true;
            }

            boolean bt2020 = false;
            try {
                int std = fmt.containsKey(MediaFormat.KEY_COLOR_STANDARD)
                        ? fmt.getInteger(MediaFormat.KEY_COLOR_STANDARD) : 0;
                // 6 = COLOR_STANDARD_BT2020，7 = BT2020 恒定亮度（framework 没给常量）
                bt2020 = std == MediaFormat.COLOR_STANDARD_BT2020 || std == 7;
            } catch (Throwable ignore) {
            }
            if (!bt2020 && mime != null && mime.contains("dolby-vision")) bt2020 = true;
            // 平台解码器已经做过 HDR→SDR；只保留 BT.2020→709 色域矩阵。
            if (glView != null) {
                glView.setBt2020(bt2020);
                glView.setVideoSize(fw, fh);
            }
            Trace.log("Decode", "bt2020=" + bt2020);

            // 解码器输出原始帧，旋转交给 GL，避免部分机型在这里二次旋转
            try {
                fmt.setInteger(MediaFormat.KEY_ROTATION, 0);
            } catch (Throwable ignore) {
            }

            localSurface = surface;
            MediaCodec[] holder = new MediaCodec[1];
            String usedMime = createDecoderWithFallback(mime, fmt, holder);
            c = holder[0];
            // 关键：解码器按 hevc 建出来了，但 format 里还写着 video/dolby-vision，
            // configure 会以同样的 NAME_NOT_FOUND 失败。这里把 mime 一并改掉。
            if (!usedMime.equals(mime)) {
                try {
                    MediaFormat fixed = new MediaFormat(fmt);
                    fixed.setString(MediaFormat.KEY_MIME, usedMime);
                    fmt = fixed;
                } catch (Throwable t) {
                    try {
                        fmt.setString(MediaFormat.KEY_MIME, usedMime);
                    } catch (Throwable ignore) {
                    }
                }
            }
            // 上一版重构时把这行弄丢了，导致 start() 在 Uninitialized 状态炸掉
            c.configure(fmt, surface, null, 0);
            c.start();
            codec = c;

            long durationUs = 0;
            try {
                if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                    durationUs = fmt.getLong(MediaFormat.KEY_DURATION);
                }
            } catch (Throwable ignore) {
            }
            Trace.log("Decode", "mime=" + mime + " rot=" + rot + " dur=" + durationUs / 1000 + "ms");

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (running && gen == playGen) {
                playOnce(c, ex, info, durationUs, onProgress, gen);
                if (!running || gen != playGen) break;
                // 循环播放：必须先 flush 解码器再 seek，否则旧帧/PTS 残留会卡在最后一帧
                try {
                    c.flush();
                } catch (Throwable ignore) {
                }
                try {
                    ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                } catch (Throwable t) {
                    Trace.log("Decode", "seek failed", t);
                    break;
                }
                Trace.log("Decode", "loop");
            }
        } catch (Throwable t) {
            Log.w(TAG, "decode failed", t);
            Trace.log("Decode", "failed", t);
            if (running && gen == playGen) error(onError, "视频解码失败", gen);
        } finally {
            try {
                ex.release();
            } catch (Throwable ignore) {
            }
            if (c != null) {
                try {
                    c.stop();
                } catch (Throwable ignore) {
                }
                try {
                    c.release();
                } catch (Throwable ignore) {
                }
            }
            if (gen == playGen) codec = null;
            if (ownsSurface && localSurface != null) {
                try {
                    localSurface.release();
                } catch (Throwable ignore) {
                }
            }
            Trace.log("Decode", "end");
        }
    }

    /** 从当前位置播到 EOS（调用方负责 seek 回 0 以循环） */
    /** 解码能力优先级：DV 增强层本机多半解不了，排最后 */
    private static int mimeScore(String mime) {
        if (mime.startsWith("video/avc")) return 100;
        if (mime.startsWith("video/hevc")) return 90;
        if (mime.startsWith("video/x-vnd.on2.vp9")) return 80;
        if (mime.startsWith("video/av01")) return 70;
        if (mime.startsWith("video/mp4v")) return 40;
        if (mime.contains("dolby-vision")) return -100;
        return 10;
    }

    /**
     * 建解码器：mime 不可用时依次退化。
     * Dolby Vision 的片子基本都能按 hevc / avc 解出基础层，比直接失败强。
     */
    private static String createDecoderWithFallback(String mime, MediaFormat fmt,
                                                    MediaCodec[] out)
            throws java.io.IOException {
        String[] chain;
        if (mime != null && mime.contains("dolby-vision")) {
            chain = new String[]{"video/hevc", "video/avc"};
        } else {
            chain = new String[]{mime, "video/hevc", "video/avc"};
        }
        Throwable last = null;
        for (String m : chain) {
            if (m == null) continue;
            try {
                out[0] = MediaCodec.createDecoderByType(m);
                return m;
            } catch (Throwable t) {
                last = t;
            }
        }
        if (last instanceof java.io.IOException) throw (java.io.IOException) last;
        throw new java.io.IOException("no usable video decoder for " + mime);
    }

    private void playOnce(MediaCodec c, MediaExtractor ex, MediaCodec.BufferInfo info,
                          long durationUs, ProgressSink onProgress, int gen) {
        long baseNs = 0;
        long firstPts = -1;
        boolean inputDone = false;
        int lastPct = -1;
        long lastPctTs = 0;

        while (running && gen == playGen) {
            if (!inputDone) {
                int in = c.dequeueInputBuffer(4000);
                if (in >= 0) {
                    ByteBuffer buf = c.getInputBuffer(in);
                    int size = buf == null ? -1 : ex.readSampleData(buf, 0);
                    if (size < 0) {
                        c.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    } else {
                        long pts = ex.getSampleTime();
                        c.queueInputBuffer(in, 0, size, pts, 0);
                        ex.advance();
                    }
                }
            }

            int out = c.dequeueOutputBuffer(info, 4000);
            if (out >= 0) {
                boolean render = info.size > 0;
                if (render) {
                    if (firstPts < 0) {
                        firstPts = info.presentationTimeUs;
                        baseNs = System.nanoTime();
                    }
                    // 按 PTS 控节奏：解码太快会把 Surface 队列塞满并导致时间轴紊乱
                    long targetNs = baseNs + (info.presentationTimeUs - firstPts) * 1000L;
                    long waitNs = targetNs - System.nanoTime();
                    while (running && gen == playGen && waitNs > 2_000_000L) {
                        long ms = Math.min(24L, (waitNs - 1_000_000L) / 1_000_000L);
                        try {
                            Thread.sleep(Math.max(1L, ms));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            running = false;
                            break;
                        }
                        waitNs = targetNs - System.nanoTime();
                    }
                    if (durationUs > 0 && onProgress != null) {
                        int pct = (int) Math.min(100, Math.max(0,
                                info.presentationTimeUs * 100L / durationUs));
                        long now = System.currentTimeMillis();
                        if (pct != lastPct && now - lastPctTs > 250) {
                            lastPct = pct;
                            lastPctTs = now;
                            main.post(() -> {
                                if (running && gen == playGen) onProgress.onProgress(pct);
                            });
                        }
                    }
                }
                try {
                    // 代数已变时只回收、不渲染，避免旧视频最后一帧盖到新视频上
                    c.releaseOutputBuffer(out, render && gen == playGen);
                } catch (Throwable t) {
                    Log.w(TAG, "release buffer failed", t);
                    return;
                }
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    if (onProgress != null && running && gen == playGen) {
                        main.post(() -> {
                            if (running && gen == playGen) onProgress.onProgress(100);
                        });
                    }
                    return;
                }
            } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                Trace.log("Decode", "output format changed");
            }
        }
    }

    // ---------------- 停止 ----------------

    /**
     * 异步停止：解码线程的 join 放到后台线程，主线程不被 600ms 卡住。
     * 完成后回到主线程回调。
     */
    public void stopThen(final Runnable onStopped) {
        Thread t = new Thread(() -> {
            stop();
            if (onStopped != null) main.post(onStopped);
        }, "video-retire");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        playGen++;
        Trace.log("Video", "stop");
        MediaPlayer mp = player;
        player = null;
        if (mp != null) releasePlayer(mp);

        Thread t = worker;
        worker = null;
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try {
                t.join(600);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        current = null;

        final CacheDataSource ds = stream;
        stream = null;
        if (ds != null) {
            try {
                ds.close();
            } catch (Throwable ignore) {
            }
        }
        VideoGlView v = glView;
        if (v != null) v.reset();
    }

    private static void releasePlayer(MediaPlayer mp) {
        try {
            if (mp.isPlaying()) mp.stop();
        } catch (Throwable ignore) {
        }
        try {
            mp.release();
        } catch (Throwable ignore) {
        }
    }

    private void error(final ErrorSink sink, final String msg, final int gen) {
        // 旧代的错误不能把新播放停掉；异步 stop() 也要按当前代判断。
        if (gen != playGen) return;
        // 出错即视为本轮播放结束，否则 isPlaying() 会一直为 true，调用方再也不会重试。
        // 必须真正 stop() 释放 MediaPlayer/下载流；只置 running=false 会让音轨继续循环。
        running = false;
        final ErrorSink cb = sink;
        main.post(() -> {
            if (gen != playGen) return;      // 排队期间已经切到新视频
            stop();
            if (cb != null) cb.onError(msg);
        });
    }

    // ---------------- 边下边播 ----------------

    /**
     * HTTP 渐进式数据源：后台线程按顺序把文件写进缓存，解码器随机读时
     * 已下载的部分直接读磁盘，未到位的部分短暂等待（顺序播放几乎不等待）。
     */
    private static final class CacheDataSource extends MediaDataSource {
        private static final long WAIT_MS = 20000L;   // 单次读取最多等 20s（首帧 moov 在尾部时会等）

        private final String url;
        private final String cookie;
        private final File cache;
        private final Object lock = new Object();
        private volatile long total = -1;
        private volatile long written = 0;
        private volatile boolean stop = false;
        private volatile boolean done = false;
        private volatile boolean failed = false;
        private RandomAccessFile reader;
        private Thread dl;
        private final Runnable onCached;
        private final ProgressSink downloadSink;

        CacheDataSource(String url, String cookie, File cache, Runnable onCached,
                        ProgressSink downloadSink) throws IOException {
            this.url = url;
            this.cookie = cookie == null ? "" : cookie;
            this.cache = cache;
            this.onCached = onCached;
            this.downloadSink = downloadSink;
            File dir = cache.getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            if (!cache.exists()) cache.createNewFile();
            written = cache.length();
            reader = new RandomAccessFile(cache, "r");
        }

        void start() {
            dl = new Thread(this::download, "video-stream");
            dl.start();
        }

        private void download() {
            HttpURLConnection c = null;
            FileOutputStream os = null;
            try {
                long have = written;
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(60000);
                c.setUseCaches(false);
                if (!cookie.isEmpty()) c.setRequestProperty("Cookie", cookie);
                if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
                int code = c.getResponseCode();
                if (code == 416) {
                    total = written;
                    done = true;
                    if (downloadSink != null) downloadSink.onProgress(100);
                    if (onCached != null) onCached.run();
                    return;
                }
                if (code != 200 && code != 206) {
                    failed = true;
                    return;
                }
                boolean append = true;
                if (code == 200) {
                    // 服务端忽略 Range 时是从头返回的完整文件：必须截断旧缓存再写，
                    // 否则会“上次半截 + 本次完整文件”前后拼接，视频花屏/解码失败。
                    have = 0;
                    written = 0;
                    append = false;
                }
                long len = c.getContentLengthLong();
                if (len > 0) total = have + len;
                InputStream in = c.getInputStream();
                os = new FileOutputStream(cache, append);
                byte[] buf = new byte[64 * 1024];
                int n;
                long lastPctTs = 0;
                int lastPct = -1;
                while (!stop && (n = in.read(buf)) > 0) {
                    os.write(buf, 0, n);
                    os.flush();
                    written += n;
                    synchronized (lock) {
                        lock.notifyAll();
                    }
                    if (downloadSink != null && total > 0) {
                        int pct = (int) Math.min(100, written * 100L / total);
                        long now = System.currentTimeMillis();
                        if (pct != lastPct && now - lastPctTs > 200) {
                            lastPct = pct;
                            lastPctTs = now;
                            downloadSink.onProgress(pct);
                        }
                    }
                }
                if (!stop && total > 0 && written >= total) {
                    done = true;
                    if (downloadSink != null) downloadSink.onProgress(100);
                    if (onCached != null) onCached.run();
                }
            } catch (Throwable t) {
                Log.w(TAG, "stream download failed: " + t);
                if (!stop) failed = true;
            } finally {
                try {
                    if (os != null) os.close();
                } catch (Throwable ignore) {
                }
                if (c != null) c.disconnect();
                synchronized (lock) {
                    lock.notifyAll();
                }
            }
        }

        @Override
        public int readAt(long position, byte[] buffer, int offset, int size) {
            if (position < 0) return -1;
            long end = position + size;
            long deadline = System.currentTimeMillis() + WAIT_MS;
            synchronized (lock) {
                while (written < end && !stop && !failed && !(done && total > 0 && written >= total)) {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) break;
                    try {
                        lock.wait(Math.min(left, 50));
                    } catch (InterruptedException e) {
                        return -1;
                    }
                }
            }
            if (stop) return -1;
            long avail = Math.min(end, written);
            int n = (int) (avail - position);
            if (n <= 0) return -1;
            try {
                reader.seek(position);
                reader.readFully(buffer, offset, n);
                return n;
            } catch (Throwable t) {
                return -1;
            }
        }

        @Override
        public long getSize() {
            if (total > 0) return total;
            return written > 0 ? written : -1;
        }

        @Override
        public void close() {
            stop = true;
            synchronized (lock) {
                lock.notifyAll();
            }
            Thread t = dl;
            dl = null;
            if (t != null) {
                try {
                    t.join(400);
                } catch (InterruptedException ignore) {
                }
            }
            try {
                if (reader != null) reader.close();
            } catch (Throwable ignore) {
            }
            reader = null;
        }
    }
}
