package com.dimerry.artrack;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;
import android.view.TextureView;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * 叠加视频的 GPU 渲染层。
 *
 * <p>解码器直接输出到本类的 SurfaceTexture（OES 外部纹理），每帧在 GL 线程里
 * 把纹理按追踪四边形的透视变换画到 TextureView 上——全程零 CPU 像素拷贝，
 * 不再有「抽帧 + Bitmap + drawBitmapMesh」那套 12fps 的卡顿。
 *
 * <p>背景透明：清屏色 alpha=0，只画四边形范围内的视频，四边形外仍能看到相机预览。
 */
public class VideoGlView extends TextureView implements TextureView.SurfaceTextureListener {

    private static final String TAG = "VideoGlView";

    private static final String VS =
            "attribute vec4 aPos;\n" +
            "attribute vec4 aTex;\n" +
            "uniform mat4 uST;\n" +
            "uniform mat3 uRot;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "  gl_Position = aPos;\n" +
            "  vec2 uv = (uST * aTex).xy;\n" +
            "  vTex = (uRot * vec3(uv, 1.0)).xy;\n" +
            "}\n";

    private static final String FS =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "uniform samplerExternalOES uTex;\n" +
            "uniform float uGain;\n" +
            "uniform int uBt2020;       // 1=按 BT.2020→BT.709 转换色域\n" +
            "uniform vec2 uCrop;        // 视频→目标框的居中裁切\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "  vec2 uv = (vTex - 0.5) * uCrop + 0.5;\n" +
            "  vec3 c = texture2D(uTex, uv).rgb;\n" +
            // 色域转换独立于色调映射：BT.2020 素材（含 Dolby Vision 基础层）都要转回 709
            "  if (uBt2020 > 0) {\n" +
            "    c = clamp(vec3(dot(c, vec3(1.6605, -0.5876, -0.0728)),\n" +
            "                   dot(c, vec3(-0.1246, 1.1329, -0.0083)),\n" +
            "                   dot(c, vec3(-0.0182, -0.1006, 1.1187))), 0.0, 1.0);\n" +
            "  }\n" +
            "  gl_FragColor = vec4(c * uGain, 1.0);\n" +
            "}\n";

    private final Object lock = new Object();
    private volatile boolean directMode = false;
    private final HandlerThread glThread;
    private final Handler gl;
    private final Runnable onReady;
    private final Runnable onFrame;

    /** 显示坐标（View 像素）下的四边形，TL,TR,BR,BL */
    private final float[] quad = new float[8];
    private volatile boolean hasQuad = false;
    private volatile int viewW = 0;
    private volatile int viewH = 0;
    private volatile int rotationDeg = 0;

    private EGLDisplay egDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext egContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface egSurface = EGL14.EGL_NO_SURFACE;
    private EGLConfig egConfig;

    private SurfaceTexture videoSt;
    private Surface videoSurface;
    private int texId = 0;
    /**
     * 被追踪目标在显示方向上的真实宽高比（w/h），由识别结果带进来。
     * 裁切必须以它为准：投影后四边形的边长会随斜视角度变化（越斜越扁），
     * 拿实测边长当"目标比例"会让视频每换一个角度看就缩放一次，看起来就是"被裁了"。
     */
    private volatile float targetAspect = 0f;
    /** 视频比目标框"更宽"就横向裁、更窄就纵向裁，保证画面铺满四角 */
    private float[] cropFor(float[] q) {
        // 铺满 + 居中裁切：四边形几何直通（不再等比收缩），宽高比差异由这里裁掉多余部分。
        float vw = videoW, vh = videoH;
        if (vw <= 0 || vh <= 0) return new float[]{1f, 1f};
        // 优先用目标的真实比例（与视角无关）；拿不到时退回实测边长
        float target = targetAspect;
        if (!(target > 0f)) {
            float quadW = (float) Math.hypot(q[2] - q[0], q[3] - q[1]);
            float quadH = (float) Math.hypot(q[6] - q[0], q[7] - q[1]);
            if (quadW <= 0 || quadH <= 0) return new float[]{1f, 1f};
            target = quadW / quadH;
        }
        // 显示方向上的视频宽高比：旋转 90/270 时宽高互换
        float video = (rotationDeg == 90 || rotationDeg == 270)
                ? (float) vh / vw : (float) vw / vh;
        if (video > target) {
            return new float[]{target / video, 1f};
        }
        return new float[]{1f, video / target};
    }

    private int program = 0;
    private int uBt2020Loc = -1;
    private int uCropLoc = -1;
    private int uGainLoc = -1;
    /** 叠加视频亮度系数（1=原样；实景很暗时压到 0.35 左右） */
    private volatile float gain = 1f;
    private volatile int bt2020 = 0;

    /** 1 = 素材是 BT.2020 色域，需要转 BT.709 */
    public void setBt2020(boolean on) {
        bt2020 = on ? 1 : 0;
    }

    /** 叠加视频的亮度系数：跟实景亮度对齐，避免暗环境里视频"发亮" */
    public void setBrightness(float g) {
        float v = Math.max(0.15f, Math.min(1.5f, g));
        if (Math.abs(v - gain) < 0.01f) return;
        gain = v;
        requestDraw();
    }
    private int aPosLoc, aTexLoc, uStLoc, uRotLoc;
    private final float[] rawQuad = new float[8];
    private volatile int videoW = 0, videoH = 0;
    private final float[] stMatrix = new float[16];
    private volatile boolean framePending = false;
    private volatile String lastError = "";

    public VideoGlView(Context ctx) {
        super(ctx);
        setOpaque(false);
        setSurfaceTextureListener(this);
        glThread = new HandlerThread("video-gl");
        glThread.start();
        gl = new Handler(glThread.getLooper());
        onReady = () -> {
            synchronized (lock) {
                lock.notifyAll();
            }
        };
        onFrame = this::drawFrame;
    }

    // ---------------- 对外 API ----------------

    /** 渲染引擎初始化失败原因（空串表示无） */
    public String lastError() {
        return lastError;
    }

    /**
     * 主动确保引擎已建立：TextureView 的 onSurfaceTextureAvailable 在少数机型/时序下可能
     * 早于监听注册或未回调，这里在播放前补一次，避免「视频渲染层未就绪」。
     */
    public void ensureEngine() {
        gl.post(this::retryInit);
    }

    private void retryInit() {
        if (videoSurface != null || egContext != EGL14.EGL_NO_CONTEXT) return;
        SurfaceTexture st;
        try {
            if (!isAvailable()) {
                Trace.log("VideoGl", "retry: texture not available");
                return;
            }
            st = getSurfaceTexture();
        } catch (Throwable t) {
            Trace.log("VideoGl", "retry: getSurfaceTexture failed", t);
            return;
        }
        if (st == null) {
            Trace.log("VideoGl", "retry: null texture");
            return;
        }
        initEngine(st, Math.max(1, getWidth()), Math.max(1, getHeight()));
    }

    /** 拿不到就等一会儿（解码线程启动时 GL 线程可能还没建好 EGL），期间周期性重试初始化 */
    public Surface awaitVideoSurface(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        long lastTry = 0;
        synchronized (lock) {
            while (videoSurface == null && System.currentTimeMillis() < deadline) {
                long now = System.currentTimeMillis();
                if (now - lastTry > 600) {
                    lastTry = now;
                    gl.post(this::retryInit);
                }
                try {
                    lock.wait(120);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return videoSurface;
        }
    }

    /** TextureView 自身的 SurfaceTexture（绕过 GL 的直连兜底用） */
    public SurfaceTexture displayTexture() {
        try {
            if (!isAvailable()) return null;
            return getSurfaceTexture();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 直连兜底：GL 合成链路不可用时，把 TextureView 的 SurfaceTexture 直接交给解码器，
     * 由 TextureView 自己显示；定位退化为外接矩形（仿射），不再做透视贴合。
     */
    public void setDirectMode(boolean on) {
        directMode = on;
        if (on) {
            runOnGl(this::releaseEngine);
            Trace.log("VideoGl", "direct mode on");
        }
    }

    private void runOnGl(Runnable r) {
        if (Thread.currentThread() == glThread) {
            r.run();
            return;
        }
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        gl.post(() -> {
            try {
                r.run();
            } catch (Throwable ignore) {
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(800, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignore) {
            Thread.currentThread().interrupt();
        }
    }

    /** 追踪四边形，参数为 OverlayView 坐标系的 TL,TR,BR,BL */
    public void setQuad(float[] q) {
        if (q == null) {
            hasQuad = false;
            return;
        }
        if (directMode) {
            synchronized (rawQuad) {
                System.arraycopy(q, 0, rawQuad, 0, 8);
            }
            applyDirectQuad(q);
            return;
        }
        // 兜底：onLayoutChange 可能早于监听注册而错过，尺寸为 0 时直接取当前 View 尺寸
        if (viewW <= 0 || viewH <= 0) {
            int w = getWidth(), h = getHeight();
            if (w > 0 && h > 0) setViewSize(w, h);
        }
        synchronized (rawQuad) {
            System.arraycopy(q, 0, rawQuad, 0, 8);
        }
        applyQuad();
        requestDraw();
    }

    /** 视频原始像素尺寸（未旋转），用于把画面按等比缩放进追踪四边形 */
    public void setVideoSize(int w, int h) {
        if (w <= 0 || h <= 0) return;
        if (w == videoW && h == videoH) return;
        videoW = w;
        videoH = h;
        if (!directMode) {
            applyQuad();
            requestDraw();
        }
    }

    /**
     * 被追踪目标的真实宽高比（显示方向，w/h）。
     *
     * <p>只用来决定"视频和框比例不一致时裁哪一边"。斜视时投影四边形会被压扁，
     * 若拿它的边长当目标比例，裁切量就会随角度一路变大——用户看到的是视频越看越
     * 被裁，而不是跟着照片做透视变形。目标比例是常数，裁切量也就固定了。</p>
     */
    public void setTargetAspect(float aspect) {
        if (!(aspect > 0f)) aspect = 0f;
        if (Math.abs(aspect - targetAspect) < 1e-4f) return;
        targetAspect = aspect;
        requestDraw();
    }

    /** 收下最新四边形。视频铺满整个四边形，比例差异由 {@link #cropFor} 居中裁切处理 */
    private void applyQuad() {
        float[] src = new float[8];
        synchronized (rawQuad) {
            System.arraycopy(rawQuad, 0, src, 0, 8);
        }
        float[] dst = fitQuad(src);
        synchronized (quad) {
            System.arraycopy(dst, 0, quad, 0, 8);
            hasQuad = true;
        }
    }

    private float[] fitQuad(float[] q) {
        // 四边形直接作为视频铺满的目标：宽高比不一致的部分交给 cropFor 居中裁切，
        // 避免"视频在框内缩一圈"露出相机预览。
        return q.clone();
    }

    /** 直连模式：把整幅纹理按四边形外接矩形缩放、居中摆放 */
    private void applyDirectQuad(float[] q) {
        if (q == null) return;
        int vw = Math.max(1, getWidth());
        int vh = Math.max(1, getHeight());
        float minX = Math.min(Math.min(q[0], q[2]), Math.min(q[4], q[6]));
        float maxX = Math.max(Math.max(q[0], q[2]), Math.max(q[4], q[6]));
        float minY = Math.min(Math.min(q[1], q[3]), Math.min(q[5], q[7]));
        float maxY = Math.max(Math.max(q[1], q[3]), Math.max(q[5], q[7]));
        float cx = (minX + maxX) / 2f, cy = (minY + maxY) / 2f;
        float bw = Math.max(1f, maxX - minX), bh = Math.max(1f, maxY - minY);

        // 先按视频比例在包围盒内做等比 fit，再按旋转把源角映射到显示矩形四角
        float vAspect;
        if (videoW > 0 && videoH > 0) {
            vAspect = (rotationDeg == 90 || rotationDeg == 270)
                    ? (float) videoH / videoW : (float) videoW / videoH;
        } else {
            vAspect = (float) vw / vh;
        }
        float dw, dh;
        if (bw / bh > vAspect) {
            dh = bh;
            dw = bh * vAspect;
        } else {
            dw = bw;
            dh = bw / vAspect;
        }
        float l = cx - dw / 2f, r = cx + dw / 2f;
        float t = cy - dh / 2f, b = cy + dh / 2f;

        float[] src = {0f, 0f, vw, 0f, 0f, vh};
        float[] dst;
        switch (rotationDeg) {
            case 90:
                dst = new float[]{r, t, r, b, l, t};
                break;
            case 180:
                dst = new float[]{r, b, l, b, r, t};
                break;
            case 270:
                dst = new float[]{l, b, l, t, r, b};
                break;
            default:
                dst = new float[]{l, t, r, t, l, b};
                break;
        }
        Matrix m = new Matrix();
        m.setPolyToPoly(src, 0, dst, 0, 3);
        setTransform(m);
    }

    public void clearQuad() {
        hasQuad = false;
        if (directMode) setTransform(null);
        requestDraw();
    }

    /** 画面显隐：直连模式下清空追踪不会再重绘，停止时必须整层隐藏，否则残留最后一帧 */
    public void showVideo(boolean show) {
        setAlpha(show ? 1f : 0f);
    }

    public void setViewSize(int w, int h) {
        if (w <= 0 || h <= 0) return;
        if (w == viewW && h == viewH) return;
        viewW = w;
        viewH = h;
        requestDraw();
    }

    /** 视频旋转（0/90/180/270），用于解码器不做旋转的机器 */
    public void setVideoRotation(int deg) {
        int d = ((deg % 360) + 360) % 360;
        if (d != 0 && d != 90 && d != 180 && d != 270) d = 0;
        if (d == rotationDeg) return;
        rotationDeg = d;
        requestDraw();
    }

    public void reset() {
        clearQuad();
        gl.post(() -> {
            if (egDisplay != EGL14.EGL_NO_DISPLAY) {
                GLES20.glClearColor(0f, 0f, 0f, 0f);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                EGL14.eglSwapBuffers(egDisplay, egSurface);
            }
        });
    }

    /**
     * Activity 销毁时调用：释放 EGL 资源、退出 GL 线程，不留后台线程与 EGLContext。
     */
    public void shutdown() {
        if (shutdown) return;
        shutdown = true;
        if (glThread == null) return;
        if (!glThread.isAlive()) return;
        gl.post(() -> {
            releaseEngine();
            glThread.quitSafely();
        });
        try {
            glThread.join(400);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private volatile boolean shutdown = false;

    private void requestDraw() {
        if (shutdown) return;
        gl.post(this::drawFrame);
    }

    // ---------------- TextureView 回调 ----------------

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture st, int width, int height) {
        surfaceW = width;
        surfaceH = height;
        if (viewW <= 0 || viewH <= 0) setViewSize(width, height);
        Trace.log("VideoGl", "surface available " + width + "x" + height);
        gl.postDelayed(() -> initEngine(st, width, height), 30);
    }

    private volatile int surfaceW = 1, surfaceH = 1;

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture st, int width, int height) {
        surfaceW = Math.max(1, width);
        surfaceH = Math.max(1, height);
        setViewSize(surfaceW, surfaceH);
        gl.post(() -> {
            if (videoSt != null) videoSt.setDefaultBufferSize(surfaceW, surfaceH);
            // EGL 窗口表面绑定了旧尺寸；扫描全屏切换时必须重建，否则覆盖会错位/拉伸。
            if (egContext != EGL14.EGL_NO_CONTEXT && egDisplay != EGL14.EGL_NO_DISPLAY && egConfig != null) {
                try {
                    EGL14.eglMakeCurrent(egDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_CONTEXT);
                    if (egSurface != EGL14.EGL_NO_SURFACE) {
                        EGL14.eglDestroySurface(egDisplay, egSurface);
                        egSurface = EGL14.EGL_NO_SURFACE;
                    }
                    st.setDefaultBufferSize(surfaceW, surfaceH);
                    Surface surface = new Surface(st);
                    egSurface = EGL14.eglCreateWindowSurface(egDisplay, egConfig, surface,
                            new int[]{EGL14.EGL_NONE}, 0);
                    surface.release();
                    if (egSurface != null && egSurface != EGL14.EGL_NO_SURFACE) {
                        EGL14.eglMakeCurrent(egDisplay, egSurface, egSurface, egContext);
                        GLES20.glViewport(0, 0, surfaceW, surfaceH);
                        GLES20.glClearColor(0f, 0f, 0f, 0f);
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                        EGL14.eglSwapBuffers(egDisplay, egSurface);
                        Trace.log("VideoGl", "resize surface " + surfaceW + "x" + surfaceH);
                    } else {
                        Trace.log("VideoGl", "resize failed: no surface");
                    }
                } catch (Throwable t) {
                    Trace.log("VideoGl", "resize failed: " + t);
                }
            }
            requestDraw();
        });
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        gl.post(this::releaseEngine);
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture st) {
        // onFrameAvailable 已驱动渲染
    }

    // ---------------- GL ----------------

    private int initFailures = 0;

    private EGLConfig chooseConfig(boolean withAlpha) {
        int[] cfgAttr = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, withAlpha ? 8 : 0,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_NONE};
        EGLConfig[] cfgs = new EGLConfig[1];
        int[] n = new int[1];
        if (!EGL14.eglChooseConfig(egDisplay, cfgAttr, 0, cfgs, 0, 1, n, 0) || n[0] <= 0) {
            return null;
        }
        return cfgs[0];
    }

    private void initEngine(SurfaceTexture st, int w, int h) {
        if (egContext != EGL14.EGL_NO_CONTEXT) return;
        try {
            egDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (egDisplay == EGL14.EGL_NO_DISPLAY) throw new IllegalStateException("no EGL display");
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(egDisplay, ver, 0, ver, 1)) {
                throw new IllegalStateException("eglInitialize failed");
            }

            egConfig = chooseConfig(true);
            if (egConfig == null) egConfig = chooseConfig(false);
            if (egConfig == null) throw new IllegalStateException("no EGL config");

            st.setDefaultBufferSize(Math.max(1, w), Math.max(1, h));
            Surface surface = new Surface(st);
            egSurface = EGL14.eglCreateWindowSurface(egDisplay, egConfig, surface,
                    new int[]{EGL14.EGL_NONE}, 0);
            surface.release();
            if (egSurface == null || egSurface == EGL14.EGL_NO_SURFACE) {
                // 缓冲区格式与配置不匹配（部分机型 opaque=false 仍给 RGBX）：换无 alpha 配置再试
                EGLConfig alt = chooseConfig(false);
                if (alt != null && alt != egConfig) {
                    Surface s2 = new Surface(st);
                    egSurface = EGL14.eglCreateWindowSurface(egDisplay, alt, s2,
                            new int[]{EGL14.EGL_NONE}, 0);
                    s2.release();
                    if (egSurface != null && egSurface != EGL14.EGL_NO_SURFACE) egConfig = alt;
                }
            }
            if (egSurface == null || egSurface == EGL14.EGL_NO_SURFACE) {
                throw new IllegalStateException("createWindowSurface failed");
            }
            int[] ctxAttr = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            egContext = EGL14.eglCreateContext(egDisplay, egConfig, EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
            if (!EGL14.eglMakeCurrent(egDisplay, egSurface, egSurface, egContext)) {
                throw new IllegalStateException("eglMakeCurrent failed");
            }
            GLES20.glViewport(0, 0, Math.max(1, w), Math.max(1, h));

            program = buildProgram();
            aPosLoc = GLES20.glGetAttribLocation(program, "aPos");
            aTexLoc = GLES20.glGetAttribLocation(program, "aTex");
            uStLoc = GLES20.glGetUniformLocation(program, "uST");
            uRotLoc = GLES20.glGetUniformLocation(program, "uRot");
            uBt2020Loc = GLES20.glGetUniformLocation(program, "uBt2020");
            uCropLoc = GLES20.glGetUniformLocation(program, "uCrop");
            uGainLoc = GLES20.glGetUniformLocation(program, "uGain");

            int[] tex = new int[1];
            GLES20.glGenTextures(1, tex, 0);
            texId = tex[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            SurfaceTexture stv = new SurfaceTexture(texId);
            stv.setDefaultBufferSize(Math.max(1, w), Math.max(1, h));
            stv.setOnFrameAvailableListener(s -> {
                if (!framePending) {
                    framePending = true;
                    gl.post(onFrame);
                }
            });
            Surface surf = new Surface(stv);
            synchronized (lock) {
                videoSt = stv;
                videoSurface = surf;
            }
            GLES20.glClearColor(0f, 0f, 0f, 0f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            EGL14.eglSwapBuffers(egDisplay, egSurface);
            Log.i(TAG, "engine ready " + w + "x" + h);
            Trace.log("VideoGl", "engine ready " + w + "x" + h);
            initFailures = 0;
            lastError = "";
            onReady.run();
        } catch (Throwable t) {
            Log.w(TAG, "init engine failed", t);
            lastError = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            Trace.log("VideoGl", "init failed: " + lastError);
            releaseEngine();
            // 时序问题（SurfaceTexture 尚未接上消费者）常见于首帧，短暂延迟可自愈
            if (initFailures++ < 2) {
                gl.postDelayed(this::retryInit, initFailures == 1 ? 150 : 500);
            }
        }
    }

    private static int buildProgram() {
        int vs = compile(GLES20.GL_VERTEX_SHADER, VS);
        int fs = compile(GLES20.GL_FRAGMENT_SHADER, FS);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, vs);
        GLES20.glAttachShader(p, fs);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] != GLES20.GL_TRUE) {
            String log = GLES20.glGetProgramInfoLog(p);
            GLES20.glDeleteProgram(p);
            throw new IllegalStateException("link failed: " + log);
        }
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        return p;
    }

    private static int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] != GLES20.GL_TRUE) {
            String log = GLES20.glGetShaderInfoLog(s);
            GLES20.glDeleteShader(s);
            throw new IllegalStateException("compile failed: " + log);
        }
        return s;
    }

    private void drawFrame() {
        framePending = false;
        if (directMode) {
            // 直连模式下帧由 TextureView 自己消费，GL 层不再参与
            if (videoSt != null) {
                try {
                    videoSt.setOnFrameAvailableListener(null);
                } catch (Throwable ignore) {
                }
            }
            return;
        }
        if (egContext == EGL14.EGL_NO_CONTEXT || videoSt == null) return;
        try {
            if (!EGL14.eglMakeCurrent(egDisplay, egSurface, egSurface, egContext)) return;
            videoSt.updateTexImage();
            videoSt.getTransformMatrix(stMatrix);

            GLES20.glClearColor(0f, 0f, 0f, 0f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            // 四角是 View 坐标，必须以 View 的实际布局尺寸为准。
            // 之前优先用 viewW/H，而 viewW/H 可能被 onSurfaceChanged 的 Surface 尺寸覆盖，
            // Surface 与 View 不一致时（比如盒子从 1:1 变成 2:3）视频就会整体缩放+偏移。
            float vw = getWidth() > 0 ? getWidth() : viewW;
            float vh = getHeight() > 0 ? getHeight() : viewH;
            if (viewW > 0 && Math.abs(viewW - vw) > 2) {
                Trace.log("VideoGl", "size mismatch view=" + vw + "x" + vh
                        + " surface=" + viewW + "x" + viewH);
                viewW = (int) vw;
                viewH = (int) vh;
            }
            if (!hasQuad || vw <= 0 || vh <= 0) {
                EGL14.eglSwapBuffers(egDisplay, egSurface);
                return;
            }

            float[] q = new float[8];
            synchronized (quad) {
                System.arraycopy(quad, 0, q, 0, 8);
            }
            // View 坐标 → NDC；顺序 BL,BR,TL,TR（TRIANGLE_STRIP）
            float[] pos = new float[]{
                    ndcX(q[6], vw), ndcY(q[7], vh),
                    ndcX(q[4], vw), ndcY(q[5], vh),
                    ndcX(q[0], vw), ndcY(q[1], vh),
                    ndcX(q[2], vw), ndcY(q[3], vh)};
            float[] tex = new float[]{
                    0f, 0f,
                    1f, 0f,
                    0f, 1f,
                    1f, 1f};

            GLES20.glUseProgram(program);
            if (uBt2020Loc >= 0) GLES20.glUniform1i(uBt2020Loc, bt2020);
            if (uCropLoc >= 0) {
                float[] cr = cropFor(q);
                GLES20.glUniform2f(uCropLoc, cr[0], cr[1]);
            }
            if (uGainLoc >= 0) GLES20.glUniform1f(uGainLoc, gain);
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);

            FloatBuffer pb = buf(pos);
            GLES20.glEnableVertexAttribArray(aPosLoc);
            GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, pb);

            FloatBuffer tb = buf(tex);
            GLES20.glEnableVertexAttribArray(aTexLoc);
            GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 0, tb);

            GLES20.glUniformMatrix4fv(uStLoc, 1, false, stMatrix, 0);
            GLES20.glUniformMatrix3fv(uRotLoc, 1, false, rotMatrix(rotationDeg), 0);

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

            GLES20.glDisableVertexAttribArray(aPosLoc);
            GLES20.glDisableVertexAttribArray(aTexLoc);
            EGL14.eglSwapBuffers(egDisplay, egSurface);
        } catch (Throwable t) {
            Log.w(TAG, "draw failed", t);
        }
    }

    private static float ndcX(float x, float w) {
        return x / w * 2f - 1f;
    }

    private static float ndcY(float y, float h) {
        return 1f - y / h * 2f;
    }

    private static FloatBuffer buf(float[] data) {
        FloatBuffer b = ByteBuffer.allocateDirect(data.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(data).position(0);
        return b;
    }

    /** 采样坐标旋转矩阵（列主序 mat3） */
    private static float[] rotMatrix(int deg) {
        switch (deg) {
            case 90:      // 图像顺时针 90°：u'=v, v'=1-u
                return new float[]{0f, -1f, 0f,
                        1f, 0f, 0f,
                        0f, 1f, 1f};
            case 180:     // u'=1-u, v'=1-v
                return new float[]{-1f, 0f, 0f,
                        0f, -1f, 0f,
                        1f, 1f, 1f};
            case 270:     // u'=1-v, v'=u
                return new float[]{0f, 1f, 0f,
                        -1f, 0f, 0f,
                        1f, 0f, 1f};
            default:
                return new float[]{1f, 0f, 0f,
                        0f, 1f, 0f,
                        0f, 0f, 1f};
        }
    }

    private void releaseEngine() {
        Surface surf = null;
        SurfaceTexture stv = null;
        synchronized (lock) {
            surf = videoSurface;
            stv = videoSt;
            videoSurface = null;
            videoSt = null;
            lock.notifyAll();
        }
        try {
            if (surf != null) surf.release();
        } catch (Throwable ignore) {
        }
        try {
            if (stv != null) stv.release();
        } catch (Throwable ignore) {
        }
        if (egDisplay != EGL14.EGL_NO_DISPLAY) {
            try {
                EGL14.eglMakeCurrent(egDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT);
                if (egSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(egDisplay, egSurface);
                if (egContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(egDisplay, egContext);
                EGL14.eglTerminate(egDisplay);
            } catch (Throwable ignore) {
            }
        }
        egDisplay = EGL14.EGL_NO_DISPLAY;
        egContext = EGL14.EGL_NO_CONTEXT;
        egSurface = EGL14.EGL_NO_SURFACE;
        if (texId != 0) {
            try {
                GLES20.glDeleteTextures(1, new int[]{texId}, 0);
            } catch (Throwable ignore) {
            }
            texId = 0;
        }
        if (program != 0) {
            try {
                GLES20.glDeleteProgram(program);
            } catch (Throwable ignore) {
            }
            program = 0;
        }
    }
}
