package com.dimerry.artrack;

import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.core.view.WindowCompat;

import java.io.File;

/**
 * 本地照片库的内置视频播放器：TextureView + MediaPlayer，全屏、默认循环、
 * 点画面暂停/继续。用 TextureView 而不是 VideoView，避免 SurfaceView 在
 * 私有目录/叠层场景下只出黑屏的问题。
 */
public class VideoPlayerActivity extends ComponentActivity {

    public static final String EXTRA_PATH = "path";

    private final Handler main = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private TextureView texture;
    private TextView loading;
    private MediaPlayer player;
    private Surface surface;
    private int videoW = 0, videoH = 0;
    private boolean prepared = false;
    private boolean userPaused = false;
    private boolean resumeOnReturn = false;
    private String path;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        path = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_PATH);
        Trace.log("Player", "activity open " + path);
        if (path == null || path.isEmpty() || !new File(path).isFile()
                || new File(path).length() <= 0) {
            Toast.makeText(this, "视频文件不存在", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        texture = new TextureView(this);
        root.addView(texture, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                open(st);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                applyTransform();
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                release();
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
            }
        });
        texture.setOnClickListener(v -> toggle());

        loading = new TextView(this);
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

        TextView close = new TextView(this);
        close.setText("×");
        close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f);
        close.setTextColor(Color.WHITE);
        close.setGravity(Gravity.CENTER);
        close.setBackground(UiKit.glass(this, 16f));
        close.setPadding(dp(10), 0, dp(10), 0);
        close.setOnClickListener(v -> finish());
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(dp(44), dp(44));
        clp.gravity = Gravity.TOP | Gravity.START;
        clp.leftMargin = dp(16);
        clp.topMargin = dp(40);
        root.addView(close, clp);

        TextView hint = new TextView(this);
        hint.setText("自动循环 · 点画面暂停/继续");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        hint.setTextColor(Color.parseColor("#B3FFFFFF"));
        hint.setGravity(Gravity.CENTER);
        hint.setShadowLayer(dp(4), 0, dp(1), Color.BLACK);
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = dp(28);
        root.addView(hint, hlp);

        setContentView(root);
    }

    private void open(SurfaceTexture st) {
        release();
        try {
            surface = new Surface(st);
            player = new MediaPlayer();
            player.setDataSource(path);
            player.setSurface(surface);
            player.setLooping(true);
            player.setOnPreparedListener(mp -> {
                prepared = true;
                if (loading != null) loading.setVisibility(android.view.View.GONE);
                applyTransform();
                if (!userPaused) mp.start();
            });
            player.setOnVideoSizeChangedListener((mp, w, h) -> {
                videoW = w;
                videoH = h;
                applyTransform();
            });
            player.setOnCompletionListener(mp -> {
                if (!userPaused) {
                    mp.seekTo(0);
                    mp.start();
                }
            });
            player.setOnErrorListener((mp, what, extra) -> {
                if (loading != null) loading.setText("视频无法播放（" + what + "/" + extra + "）");
                Toast.makeText(this, "视频无法播放（" + what + "/" + extra + "）",
                        Toast.LENGTH_LONG).show();
                return true;
            });
            player.prepareAsync();
            main.postDelayed(() -> {
                if (!prepared && player != null) {
                    if (loading != null) loading.setText("视频加载超时");
                    Toast.makeText(this, "视频加载超时，文件可能损坏", Toast.LENGTH_LONG).show();
                }
            }, 12000);
        } catch (Throwable t) {
            Trace.log("Player", "MediaPlayer open failed " + android.util.Log.getStackTraceString(t));
            Toast.makeText(this, "视频打开失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /**
     * 直接用子 View 尺寸做等比 fit，而不是 TextureView.setTransform。
     * setTransform 在部分机型上会被默认铺满覆盖，表现为放大裁切。
     */
    private void applyTransform() {
        if (root == null || texture == null || videoW <= 0 || videoH <= 0) return;
        int rw = root.getWidth();
        int rh = root.getHeight();
        if (rw <= 0 || rh <= 0) {
            root.post(this::applyTransform);
            return;
        }
        float scale = Math.min(rw / (float) videoW, rh / (float) videoH);
        int w = Math.max(1, Math.round(videoW * scale));
        int h = Math.max(1, Math.round(videoH * scale));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.gravity = Gravity.CENTER;
        texture.setLayoutParams(lp);
    }

    private void toggle() {
        if (player == null || !prepared) return;
        if (player.isPlaying()) {
            userPaused = true;
            player.pause();
        } else {
            userPaused = false;
            player.start();
        }
    }

    @Override
    protected void onPause() {
        if (player != null && prepared && player.isPlaying()) {
            resumeOnReturn = true;
            player.pause();
        }
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (player != null && prepared && resumeOnReturn && !userPaused) {
            resumeOnReturn = false;
            try {
                player.start();
            } catch (Throwable ignore) {
            }
        }
    }

    private void release() {
        prepared = false;
        if (player != null) {
            try {
                player.setSurface(null);
            } catch (Throwable ignore) {
            }
            try {
                player.reset();
            } catch (Throwable ignore) {
            }
            try {
                player.release();
            } catch (Throwable ignore) {
            }
            player = null;
        }
        if (surface != null) {
            try {
                surface.release();
            } catch (Throwable ignore) {
            }
            surface = null;
        }
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        release();
        super.onDestroy();
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }
}
