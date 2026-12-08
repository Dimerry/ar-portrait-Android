package com.dimerry.artrack;

import android.content.Context;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.camera.core.MeteringPointFactory;
import androidx.camera.core.Preview;
import androidx.camera.core.SurfaceRequest;
import androidx.core.content.ContextCompat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * 预览流的 GL 渲染：CameraX 把预览帧喂给这里的 SurfaceTexture，
 * 着色器里直接完成 LUT 查表，所以滤镜/白平衡和取景画面是同一路、同一分辨率、零额外延迟。
 *
 * <p>同时承接原来 PreviewView 的两件事：点按对焦的坐标换算（{@link #getMeteringPointFactory()}）
 * 并处理预览坐标系到纹理坐标系的映射。</p>
 */
public class GlPreviewView extends GLSurfaceView implements Preview.SurfaceProvider {

    private final Renderer renderer = new Renderer();
    private volatile long lastDrawLogMs = 0;
    private final Object lock = new Object();

    private SurfaceTexture surfaceTexture;
    private Surface surface;
    private Size bufferSize = new Size(1920, 1440);
    private boolean transformKnown;
    private int rotationDeg;
    private boolean mirroring;
    private Rect crop = new Rect();

    private int[] lutColors;
    private boolean lutPending;
    private boolean framePending;
    /**
     * 新一路预览的前几帧直接丢掉（不 swap，屏幕保持上一帧）。
     * 切扫描模式会重绑相机，重开后的头一两帧可能在变换/曝光还没稳定时到，
     * 画出来就是"画面瞬间转了一下"。
     */
    private int warmupFrames;
    /** 复用 Surface 后收到的帧数 / 提供序号：用来判断"复用是否真的接上了" */
    private volatile int framesSinceProvide;
    private volatile int provideToken;

    public GlPreviewView(Context ctx) {
        super(ctx);
        setEGLContextClientVersion(2);
        setRenderer(renderer);
        setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY);
        // 切后台别丢 EGL 上下文：丢了之后贴图 id 失效，预览会黑一截，还得等相机重开
        setPreserveEGLContextOnPause(true);
    }

    @Override
    public void onSurfaceRequested(@NonNull SurfaceRequest request) {
        final Size res = request.getResolution();
        synchronized (lock) {
            bufferSize = res;
            transformKnown = false;      // 新的一路预览：等变换信息到了再画
            warmupFrames = 2;            // 并且丢掉重开后的头几帧
        }
        request.setTransformationInfoListener(ContextCompat.getMainExecutor(getContext()), info -> {
            synchronized (lock) {
                transformKnown = true;
                warmupFrames = 2;        // 从"变换到位、可以画"这一刻起，再稳两帧
                rotationDeg = info.getRotationDegrees();
                mirroring = info.getMirroring();
                // 用完整缓冲区（不用 CameraX cropRect）：保证预览与分析帧/叠加映射同一区域。
                crop = new Rect(0, 0, res.getWidth(), res.getHeight());
                Trace.log("PreviewGL", "transform rot=" + rotationDeg + " mirror=" + mirroring
                        + " crop=" + crop + " buf=" + bufferSize.getWidth() + "x" + bufferSize.getHeight());
            }
            requestRender();
        });
        queueEvent(() -> {
            // 关键：**保留 SurfaceTexture**，只换一层新的 Surface 交给 CameraX。
            // SurfaceTexture 里存着上一帧，切扫描模式重绑相机时 GL 继续画这张旧帧，
            // 画面只是"停一下"，不会黑（以前每次请求都 release + 新建纹理，所以会黑一下）。
            // 不能直接复用旧 Surface：CameraX 在请求结束时会 release 它。
            SurfaceTexture st;
            synchronized (lock) {
                st = surfaceTexture;
            }
            boolean fresh = false;
            if (st == null) {
                st = renderer.createSurfaceTexture();
                if (st == null) return;
                fresh = true;
            }
            st.setDefaultBufferSize(res.getWidth(), res.getHeight());
            // 每次 provide 都刷新监听器：复用 SurfaceTexture 时也要保证帧到达计数生效。
            st.setOnFrameAvailableListener(s -> {
                synchronized (lock) {
                    framesSinceProvide++;
                }
                framePending = true;
                requestRender();
            });
            Surface s = new Surface(st);
            final int token;
            synchronized (lock) {
                if (fresh) surfaceTexture = st;
                Surface old = surface;
                surface = s;
                framesSinceProvide = 0;
                token = ++provideToken;
                if (old != null && old != s) {
                    try {
                        old.release();      // 旧的一层壳交给 GC 前先释放
                    } catch (Throwable ignore) {
                    }
                }
            }
            Trace.log("PreviewGL", (fresh ? "new" : "kept") + " surface "
                    + res.getWidth() + "x" + res.getHeight());
            request.provideSurface(s, ContextCompat.getMainExecutor(getContext()), result -> {
            });
            // 兜底：新请求一直没有帧进来（相机没接上这张 Surface）就丢掉纹理，下次重建
            postDelayed(() -> {
                if (token != provideToken || framesSinceProvide > 0) return;
                Trace.log("PreviewGL", "no frame after provide, drop texture");
                queueEvent(() -> {
                    releaseSurfaceLocked();
                    synchronized (lock) {
                        surfaceTexture = null;
                    }
                });
            }, 1500);
        });
    }


    private void releaseSurfaceLocked() {
        try {
            if (surface != null) surface.release();
        } catch (Throwable ignore) {
        }
        try {
            if (surfaceTexture != null) surfaceTexture.release();
        } catch (Throwable ignore) {
        }
        surface = null;
        surfaceTexture = null;
    }

    /** 换滤镜/白平衡时调用；null 表示恒等（纯预览） */
    public void setLut(LutFilter lut) {
        int[] colors = lut == null ? null : lut.toHaldColors();
        synchronized (lock) {
            lutColors = colors;
            lutPending = true;
        }
        requestRender();
    }

    /** 点按对焦 / 测光用：把屏幕坐标换算成传感器归一化坐标 */
    public MeteringPointFactory getMeteringPointFactory() {
        return new MeteringPointFactory() {
            @Override
            protected PointF convertPoint(float x, float y) {
                return mapToSensor(x, y);
            }
        };
    }

    private PointF mapToSensor(float vx, float vy) {
        int vw = Math.max(1, getWidth());
        int vh = Math.max(1, getHeight());
        int rot;
        Rect c;
        Size bs;
        boolean mir;
        synchronized (lock) {
            rot = rotationDeg;
            c = new Rect(crop);
            bs = bufferSize;
            mir = mirroring;
        }
        boolean quarter = rot == 90 || rot == 270;
        int dispW = quarter ? bs.getHeight() : bs.getWidth();
        int dispH = quarter ? bs.getWidth() : bs.getHeight();
        float s = Math.max(vw / (float) dispW, vh / (float) dispH);
        float sx = dispW * s / vw;
        float sy = dispH * s / vh;

        float px = (vx / vw * 2f - 1f) / sx;
        float py = (vy / vh * 2f - 1f) / sy;
        py = -py;                                     // 抵消 GL 的 Y 翻转
        double rad = Math.toRadians(rot);             // 反向旋转
        float rx = (float) (px * Math.cos(rad) - py * Math.sin(rad));
        float ry = (float) (px * Math.sin(rad) + py * Math.cos(rad));
        float u = rx * 0.5f + 0.5f;
        float v = ry * 0.5f + 0.5f;
        if (mir) u = 1f - u;                          // 抵消镜像
        float bw = bs.getWidth() > 0 ? bs.getWidth() : 1;
        float bh = bs.getHeight() > 0 ? bs.getHeight() : 1;
        float left = c.width() > 0 ? c.left / bw : 0f;
        float top = c.height() > 0 ? c.top / bh : 0f;
        float cw = c.width() > 0 ? c.width() / bw : 1f;
        float ch = c.height() > 0 ? c.height() / bh : 1f;
        return new PointF(left + u * cw, top + v * ch);
    }

    // ======================= GL =======================

    private final class Renderer implements GLSurfaceView.Renderer {
        private int program;
        private int aPos;
        private int uScale;
        private int uRot;
        private int uMirror;
        private int uCrop;
        private int uTex;
        private int uLut;
        private int texOes;
        private int texLut;
        private final FloatBuffer quad;
        private final IntBuffer lutBuf = IntBuffer.allocate(LutFilter.N * LutFilter.N * LutFilter.N);

        Renderer() {
            float[] v = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
            ByteBuffer bb = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder());
            quad = bb.asFloatBuffer();
            quad.put(v).position(0);
        }

        SurfaceTexture createSurfaceTexture() {
            if (texOes == 0) {
                int[] t = new int[1];
                GLES20.glGenTextures(1, t, 0);
                texOes = t[0];
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texOes);
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            }
            try {
                return new SurfaceTexture(texOes);
            } catch (Throwable t) {
                return null;
            }
        }

        @Override
        public void onSurfaceCreated(GL10 unused, EGLConfig config) {
            // EGL 上下文重建（从后台回来）：旧的 OES 纹理 id 已经失效，丢掉重来
            SurfaceTexture old;
            synchronized (lock) {
                old = surfaceTexture;
                surfaceTexture = null;
            }
            if (old != null) {
                try {
                    old.release();
                } catch (Throwable ignore) {
                }
                texOes = 0;
                Trace.log("PreviewGL", "context recreated, drop texture");
            }
            program = build();
            aPos = GLES20.glGetAttribLocation(program, "aPos");
            uScale = GLES20.glGetUniformLocation(program, "uScale");
            uRot = GLES20.glGetUniformLocation(program, "uRot");
            uMirror = GLES20.glGetUniformLocation(program, "uMirror");
            uCrop = GLES20.glGetUniformLocation(program, "uCrop");
            uTex = GLES20.glGetUniformLocation(program, "uTex");
            uLut = GLES20.glGetUniformLocation(program, "uLut");
            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            texLut = t[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texLut);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER,
                    GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER,
                    GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S,
                    GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T,
                    GLES20.GL_CLAMP_TO_EDGE);
        }

        @Override
        public void onSurfaceChanged(GL10 unused, int width, int height) {
            GLES20.glViewport(0, 0, width, height);
        }

        @Override
        public void onDrawFrame(GL10 unused) {
            synchronized (lock) {
                if (!transformKnown) return;      // 变换未知：先别画，否则会闪一帧方向错的画面
            }
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            if (program == 0) return;

            SurfaceTexture st;
            synchronized (lock) {
                st = surfaceTexture;
            }
            if (st == null) return;
            try {
                st.updateTexImage();
            } catch (Throwable t) {
                return;
            }
            synchronized (lock) {
                if (warmupFrames > 0) {
                    // 重绑相机后的头几帧不画：屏幕保持上一帧，避免闪一帧方向/比例不对的画面
                    warmupFrames--;
                    return;
                }
            }

            int rot;
            boolean mir;
            Rect c;
            Size bs;
            int[] lut;
            synchronized (lock) {
                rot = rotationDeg;
                mir = mirroring;
                c = new Rect(crop);
                bs = bufferSize;
                lut = lutColors;
                if (lutPending) {
                    lutPending = false;
                    uploadLut(lut);
                }
            }
            boolean quarter = rot == 90 || rot == 270;
            int dispW = quarter ? bs.getHeight() : bs.getWidth();
            int dispH = quarter ? bs.getWidth() : bs.getHeight();
            int vw = Math.max(1, getWidth());
            int vh = Math.max(1, getHeight());
            float s = Math.max(vw / (float) dispW, vh / (float) dispH);

            float bw = Math.max(1, bs.getWidth());
            float bh = Math.max(1, bs.getHeight());
            float left = c.width() > 0 ? c.left / bw : 0f;
            float top = c.height() > 0 ? c.top / bh : 0f;
            float right = c.width() > 0 ? c.right / bw : 1f;
            float bottom = c.height() > 0 ? c.bottom / bh : 1f;

            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastDrawLogMs > 2000) {
                lastDrawLogMs = now;
                Trace.log("PreviewGL", "draw vw=" + vw + " vh=" + vh
                        + " buf=" + bs.getWidth() + "x" + bs.getHeight()
                        + " disp=" + dispW + "x" + dispH
                        + " rot=" + rot + " mir=" + mir
                        + " crop=" + c + " scale=" + s);
            }

            double rad = Math.toRadians(-rot);
            GLES20.glUseProgram(program);
            GLES20.glUniform2f(uScale, dispW * s / vw, dispH * s / vh);
            GLES20.glUniform2f(uRot, (float) Math.cos(rad), (float) Math.sin(rad));
            GLES20.glUniform1f(uMirror, mir ? 1f : 0f);
            GLES20.glUniform4f(uCrop, left, top, right, bottom);

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texOes);
            GLES20.glUniform1i(uTex, 0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texLut);
            GLES20.glUniform1i(uLut, 1);

            GLES20.glEnableVertexAttribArray(aPos);
            quad.position(0);
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(aPos);
        }

        private void uploadLut(int[] colors) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texLut);
            lutBuf.clear();
            if (colors == null) {
                int n = LutFilter.N;
                for (int i = 0; i < n * n * n; i++) {
                    int b = i % n, g = (i / n) % n, r = i / (n * n);
                    lutBuf.put(0xFF000000 | ((r * 255 / (n - 1)) << 16)
                            | ((g * 255 / (n - 1)) << 8) | (b * 255 / (n - 1)));
                }
            } else {
                lutBuf.put(colors, 0, Math.min(colors.length, lutBuf.capacity()));
            }
            lutBuf.position(0);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
                    LutFilter.N, LutFilter.N * LutFilter.N, 0, GLES20.GL_RGBA,
                    GLES20.GL_UNSIGNED_BYTE, asRgba(lutBuf));
        }

        private ByteBuffer asRgba(IntBuffer argb) {
            ByteBuffer out = ByteBuffer.allocateDirect(argb.capacity() * 4)
                    .order(ByteOrder.nativeOrder());
            for (int i = 0; i < argb.capacity(); i++) {
                int cc = argb.get(i);
                out.put((byte) ((cc >> 16) & 0xFF));
                out.put((byte) ((cc >> 8) & 0xFF));
                out.put((byte) (cc & 0xFF));
                out.put((byte) ((cc >>> 24) & 0xFF));
            }
            out.position(0);
            return out;
        }

        private int build() {
            int vs = compile(GLES20.GL_VERTEX_SHADER, VERTEX);
            int fs = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT);
            if (vs == 0 || fs == 0) return 0;
            int p = GLES20.glCreateProgram();
            GLES20.glAttachShader(p, vs);
            GLES20.glAttachShader(p, fs);
            GLES20.glLinkProgram(p);
            int[] ok = new int[1];
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
            if (ok[0] == 0) {
                GLES20.glDeleteProgram(p);
                return 0;
            }
            return p;
        }

        private int compile(int type, String src) {
            int sh = GLES20.glCreateShader(type);
            GLES20.glShaderSource(sh, src);
            GLES20.glCompileShader(sh);
            int[] ok = new int[1];
            GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) {
                GLES20.glDeleteShader(sh);
                return 0;
            }
            return sh;
        }
    }

    private static final String VERTEX = ""
            + "attribute vec2 aPos;\n"
            + "uniform vec2 uScale;\n"
            + "varying vec2 vTC;\n"
            + "void main() {\n"
            + "  gl_Position = vec4(aPos * uScale, 0.0, 1.0);\n"
            + "  vTC = aPos;\n"
            + "}\n";

    private static final String FRAGMENT = ""
            + "#extension GL_OES_EGL_image_external : require\n"
            + "precision highp float;\n"
            + "varying vec2 vTC;\n"
            + "uniform samplerExternalOES uTex;\n"
            + "uniform sampler2D uLut;\n"
            + "uniform vec2 uRot;\n"
            + "uniform float uMirror;\n"
            + "uniform vec4 uCrop;\n"
            + "const float N = 33.0;\n"
            + "vec3 applyLut(vec3 c) {\n"
            + "  float rc = c.r * (N - 1.0);\n"
            + "  float rl = clamp(floor(rc), 0.0, N - 2.0);\n"
            + "  float ly = (0.5 + rl * N + c.g * (N - 1.0)) / (N * N);\n"
            + "  float uy = ly + 1.0 / N;\n"
            + "  float x = (0.5 + c.b * (N - 1.0)) / N;\n"
            + "  vec3 lo = texture2D(uLut, vec2(x, ly)).rgb;\n"
            + "  vec3 hi = texture2D(uLut, vec2(x, uy)).rgb;\n"
            + "  return mix(lo, hi, rc - rl);\n"
            + "}\n"
            + "void main() {\n"
            + "  vec2 p = vTC;\n"
            + "  p.y = -p.y;\n"
            + "  vec2 r = vec2(p.x * uRot.x - p.y * uRot.y,\n"
            + "                p.x * uRot.y + p.y * uRot.x);\n"
            + "  vec2 uv = r * 0.5 + 0.5;\n"
            + "  if (uMirror > 0.5) uv.x = 1.0 - uv.x;\n"
            + "  uv = mix(uCrop.xy, uCrop.zw, uv);\n"
            + "  vec4 c = texture2D(uTex, uv);\n"
            + "  gl_FragColor = vec4(applyLut(clamp(c.rgb, 0.0, 1.0)), 1.0);\n"
            + "}\n";
}
