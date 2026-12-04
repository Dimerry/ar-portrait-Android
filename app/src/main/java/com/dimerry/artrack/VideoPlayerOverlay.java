package com.dimerry.artrack;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;

/**
 * 应用内全屏视频层：直接盖在当前 Activity 的 content 上，不新建 Window/Dialog，
 * 因此不会出现 BadToken、跳系统设置或跳外部播放器的问题。
 */
public final class VideoPlayerOverlay {

    private VideoPlayerOverlay() {
    }

    public static void show(Activity activity, File file) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (file == null || !file.isFile() || file.length() <= 0) {
            Toast.makeText(activity, "视频文件不存在", Toast.LENGTH_SHORT).show();
            return;
        }

        Handler main = new Handler(Looper.getMainLooper());
        FrameLayout root = new FrameLayout(activity);
        root.setBackgroundColor(Color.BLACK);
        root.setClickable(true);

        TextureView texture = new TextureView(activity);
        texture.setKeepScreenOn(true);
        root.addView(texture, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView loading = new TextView(activity);
        loading.setText("正在加载视频…");
        loading.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        loading.setTextColor(Color.parseColor("#CCFFFFFF"));
        loading.setGravity(Gravity.CENTER);
        loading.setClickable(false);
        loading.setFocusable(false);
        FrameLayout.LayoutParams llp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.gravity = Gravity.CENTER;
        root.addView(loading, llp);

        TextView close = new TextView(activity);
        close.setText("×");
        close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f);
        close.setTextColor(Color.WHITE);
        close.setGravity(Gravity.CENTER);
        close.setBackground(UiKit.glass(activity, 16f));
        close.setPadding(dp(activity, 10), 0, dp(activity, 10), 0);
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(dp(activity, 44), dp(activity, 44));
        clp.gravity = Gravity.TOP | Gravity.START;
        clp.leftMargin = dp(activity, 16);
        clp.topMargin = dp(activity, 40);
        root.addView(close, clp);

        TextView hint = new TextView(activity);
        hint.setText("自动循环 · 点画面暂停/继续");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        hint.setTextColor(Color.parseColor("#B3FFFFFF"));
        hint.setGravity(Gravity.CENTER);
        hint.setShadowLayer(dp(activity, 4), 0, dp(activity, 1), Color.BLACK);
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = dp(activity, 28);
        root.addView(hint, hlp);

        final MediaPlayer[] player = new MediaPlayer[1];
        final Surface[] surface = new Surface[1];
        final int[] size = new int[]{0, 0};
        final boolean[] prepared = new boolean[]{false};
        final boolean[] paused = new boolean[]{false};
        final boolean[] closed = new boolean[]{false};

        Runnable applyTransform = () -> {
            if (size[0] <= 0 || size[1] <= 0) return;
            int rw = root.getWidth(), rh = root.getHeight();
            if (rw <= 0 || rh <= 0) {
                root.post(() -> {
                    if (size[0] <= 0 || size[1] <= 0) return;
                    int w0 = root.getWidth(), h0 = root.getHeight();
                    if (w0 <= 0 || h0 <= 0) return;
                    float s0 = Math.min(w0 / (float) size[0], h0 / (float) size[1]);
                    FrameLayout.LayoutParams l0 = new FrameLayout.LayoutParams(
                            Math.max(1, Math.round(size[0] * s0)),
                            Math.max(1, Math.round(size[1] * s0)));
                    l0.gravity = Gravity.CENTER;
                    texture.setLayoutParams(l0);
                });
                return;
            }
            // 用子 View 尺寸做等比 fit；TextureView.setTransform 在部分机型会被铺满覆盖
            float scale = Math.min(rw / (float) size[0], rh / (float) size[1]);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    Math.max(1, Math.round(size[0] * scale)),
                    Math.max(1, Math.round(size[1] * scale)));
            lp.gravity = Gravity.CENTER;
            texture.setLayoutParams(lp);
        };

        Runnable release = () -> {
            main.removeCallbacksAndMessages(null);
            prepared[0] = false;
            if (player[0] != null) {
                try {
                    player[0].setSurface(null);
                } catch (Throwable ignore) {
                }
                try {
                    player[0].reset();
                } catch (Throwable ignore) {
                }
                try {
                    player[0].release();
                } catch (Throwable ignore) {
                }
                player[0] = null;
            }
            if (surface[0] != null) {
                try {
                    surface[0].release();
                } catch (Throwable ignore) {
                }
                surface[0] = null;
            }
        };

        Runnable closePlayer = () -> {
            if (closed[0]) return;
            closed[0] = true;
            release.run();
            ViewGroup parent = (ViewGroup) root.getParent();
            if (parent != null) parent.removeView(root);
        };
        close.setOnClickListener(v -> closePlayer.run());
        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                if (!closed[0]) {
                    closed[0] = true;
                    release.run();
                }
            }
        });

        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                release.run();
                try {
                    surface[0] = new Surface(st);
                    player[0] = new MediaPlayer();
                    player[0].setDataSource(file.getAbsolutePath());
                    player[0].setSurface(surface[0]);
                    player[0].setLooping(true);
                    player[0].setOnPreparedListener(mp -> {
                        if (player[0] != mp) return;
                        prepared[0] = true;
                        loading.setVisibility(View.GONE);
                        applyTransform.run();
                        if (!paused[0]) {
                            try {
                                mp.start();
                            } catch (Throwable ignore) {
                            }
                        }
                    });
                    player[0].setOnVideoSizeChangedListener((mp, vw, vh) -> {
                        size[0] = vw;
                        size[1] = vh;
                        applyTransform.run();
                    });
                    player[0].setOnCompletionListener(mp -> {
                        if (!paused[0]) {
                            mp.seekTo(0);
                            mp.start();
                        }
                    });
                    player[0].setOnErrorListener((mp, what, extra) -> {
                        if (player[0] == mp) {
                            loading.setText("视频无法播放（" + what + "/" + extra + "）");
                        }
                        return true;
                    });
                    player[0].prepareAsync();
                    main.postDelayed(() -> {
                        if (!prepared[0] && !closed[0]) loading.setText("视频加载超时");
                    }, 12000);
                } catch (Throwable t) {
                    loading.setText("视频打开失败：" + t.getMessage());
                }
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                applyTransform.run();
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                release.run();
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
            }
        });

        texture.setOnClickListener(v -> {
            if (player[0] == null || !prepared[0]) return;
            if (player[0].isPlaying()) {
                paused[0] = true;
                player[0].pause();
            } else {
                paused[0] = false;
                player[0].start();
            }
        });

        activity.addContentView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private static int dp(Activity a, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                a.getResources().getDisplayMetrics()));
    }
}
