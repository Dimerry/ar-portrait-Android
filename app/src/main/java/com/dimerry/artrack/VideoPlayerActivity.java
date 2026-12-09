package com.dimerry.artrack;

import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.MediaMetadataRetriever;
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
    /** 配对照片是否为竖版；用于无旋转元数据的横向编码视频（iPhone 动态照片）兜底转正 */
    public static final String EXTRA_PHOTO_PORTRAIT = "photo_portrait";

    private final Handler main = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private TextureView texture;
    private TextView loading;
    private MediaPlayer player;
    private Surface surface;
    private int videoW = 0, videoH = 0;
    private int videoRotation = 0;
    private boolean prepared = false;
    private boolean userPaused = false;
    private boolean resumeOnReturn = false;
    private String path;
    private boolean photoPortrait = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        path = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_PATH);
        photoPortrait = getIntent() != null
                && getIntent().getBooleanExtra(EXTRA_PHOTO_PORTRAIT, false);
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
                readRotation();
                applyTransform();
                if (!userPaused) mp.start();
            });
            player.setOnVideoSizeChangedListener((mp, w, h) -> {
                videoW = w;
                videoH = h;
                readRotation();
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
     * 直接用子 View 尺寸做等比 fit，不用 setTransform（部分机型上 setTransform 会
     * 被默认铺满覆盖，表现为放大裁切）。需要旋转时把 View 按 buffer 尺寸布局，
     * 再用 View.setRotation 旋转到显示方向（避免 setTransform 冲突）。
     */
    private void applyTransform() {
        if (root == null || texture == null || videoW <= 0 || videoH <= 0) return;
        int rw = root.getWidth();
        int rh = root.getHeight();
        if (rw <= 0 || rh <= 0) {
            root.post(this::applyTransform);
            return;
        }
        boolean swap = (videoRotation == 90 || videoRotation == 270);
        int dw = swap ? videoH : videoW; // 显示宽
        int dh = swap ? videoW : videoH; // 显示高
        float scale = Math.min(rw / (float) dw, rh / (float) dh);
        int dispW = Math.max(1, Math.round(dw * scale));
        int dispH = Math.max(1, Math.round(dh * scale));
        // 旋转时：view 按 buffer 比例布局，再旋转成目标显示尺寸
        int vw = swap ? dispH : dispW;
        int vh = swap ? dispW : dispH;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(vw, vh);
        lp.gravity = Gravity.CENTER;
        texture.setLayoutParams(lp);
        texture.setPivotX(vw / 2f);
        texture.setPivotY(vh / 2f);
        texture.setRotation(videoRotation);
    }

    /** 读取视频旋转元数据；与 VideoOverlay 同一条 HONOR 兼容保护。 */
    private void readRotation() {
        int rot = readRotationMeta();
        if (rot < 0) rot += 360;
        rot = rot % 360;
        // 部分机型（如 HONOR）会把视频帧直接编码成竖屏，却仍带 rot=90，
        // 再转一次就会“顺时针多转 90°”。帧本身已经是竖屏时忽略旋转元数据。
        if ((rot == 90 || rot == 270) && videoH > videoW && videoW > 0) {
            rot = 0;
        }
        // 兜底：无旋转元数据但视频是横向编码（常见 iPhone 动态照片内嵌 MOV/MP4：
        // 传感器横向存储、无 rotation tag；服务端会按主图方向手动转正）。
        // 只有配对照片是竖版时才转：横版照片配横版视频（含荣耀横版动态照片，
        // 内嵌视频 4:3 横帧且无 rotation tag）必须原样横屏显示，不能再转 90°。
        if (rot == 0 && videoW > videoH && videoW > 0 && photoPortrait) {
            rot = 90;
        }
        videoRotation = rot;
    }

    private int readRotationMeta() {
        // 1) MediaMetadataRetriever
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(path);
            String v = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            if (v != null) {
                int rot = ((int) Float.parseFloat(v.trim())) % 360;
                if (rot != 0) return rot;
            }
        } catch (Throwable ignore) {
        } finally {
            try { r.release(); } catch (Throwable ignore) { }
        }
        // 2) MediaExtractor track format（部分 MOV/Live Photo 只在轨道里带旋转）
        android.media.MediaExtractor ex = new android.media.MediaExtractor();
        try {
            ex.setDataSource(path);
            for (int i = 0; i < ex.getTrackCount(); i++) {
                android.media.MediaFormat fmt = ex.getTrackFormat(i);
                String mime = fmt.getString(android.media.MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")
                        && fmt.containsKey(android.media.MediaFormat.KEY_ROTATION)) {
                    int rot = fmt.getInteger(android.media.MediaFormat.KEY_ROTATION);
                    if (rot != 0) return rot;
                }
            }
        } catch (Throwable ignore) {
        } finally {
            try { ex.release(); } catch (Throwable ignore) { }
        }
        return 0;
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
