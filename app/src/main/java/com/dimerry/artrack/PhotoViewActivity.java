package com.dimerry.artrack;

import android.app.Dialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 单张大图：从本地照片库点按进入。
 * 底部操作：播放视频 / 匹配视频（无视频时）、更改视频（已有视频时）、移至回收站。
 * 匹配/更改只接受一段视频，视频存到 files/videos。
 */
public class PhotoViewActivity extends ComponentActivity {

    public static final String EXTRA_FILE = "file";
    /** 老系统没有系统相册选择器时，退回 START_ACTIVITY_FOR_RESULT 的结果码 */
    private static final int REQ_VIDEO = 0x61;

    private TargetStore store;
    private int idx = -1;
    private String videoPath;
    private final Handler main = new Handler(Looper.getMainLooper());
    private ActivityResultLauncher<PickVisualMediaRequest> videoLauncher;
    private boolean attaching = false;

    private LinearLayout header;
    private LinearLayout bar;
    private TextView playBtn;
    private TextView changeBtn;
    private TextView sub;
    private TextView titleView;
    private String addedLine = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ModeKit.applyBars(this);
        store = TargetStore.get(this);
        store.reload();

        // 匹配/更改视频：只选一段视频
        videoLauncher = registerForActivityResult(new ActivityResultContracts.PickVisualMedia(),
                uri -> {
                    if (uri != null) attachVideo(uri);
                });

        String file = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_FILE);
        idx = store.indexOfFile(file);
        if (idx < 0) {
            Toast.makeText(this, "照片已不存在", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        videoPath = store.videoFile(idx);
        setContentView(buildRoot());
    }

    private View buildRoot() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ModeKit.bg(this));

        header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(8), dp(8), dp(8), dp(8));

        TextView back = new TextView(this);
        back.setText("‹");
        back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f);
        back.setTextColor(ModeKit.text(this));
        back.setGravity(Gravity.CENTER);
        back.setOnClickListener(v -> finish());
        header.addView(back, new LinearLayout.LayoutParams(dp(44), dp(44)));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setGravity(Gravity.CENTER_VERTICAL);

        titleView = new TextView(this);
        titleView.setText(displayName());
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titleView.setTextColor(ModeKit.text(this));
        titles.addView(titleView);

        sub = new TextView(this);
        long added = 0;
        java.util.List<TargetStore.Item> items = store.items();
        if (idx < items.size()) added = items.get(idx).added;
        addedLine = added > 0
                ? new SimpleDateFormat("yyyy-MM-dd HH:mm 添加", Locale.CHINA).format(new Date(added))
                : "识别目标";
        sub.setText(addedLine);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        sub.setTextColor(ModeKit.sub(this));
        titles.addView(sub);

        header.addView(titles, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setBackgroundColor(ModeKit.dark(this) ? 0xFF000000 : 0xFF101418);
        Bitmap b = store.loadFull(idx);
        if (b != null) iv.setImageBitmap(b);
        root.addView(iv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setPadding(dp(16), dp(10), dp(16), dp(10));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        playBtn = new TextView(this);
        playBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        playBtn.setTextColor(ModeKit.text(this));
        playBtn.setGravity(Gravity.CENTER);
        playBtn.setPadding(dp(6), dp(12), dp(6), dp(12));
        playBtn.setBackground(ModeKit.pill(this, false));
        playBtn.setOnClickListener(v -> {
            if (videoPath == null || videoPath.isEmpty()) pickVideo();
            else playVideo();
        });
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        plp.setMarginEnd(dp(8));
        row.addView(playBtn, plp);

        TextView renameBtn = new TextView(this);
        renameBtn.setText("重命名");
        renameBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        renameBtn.setTextColor(ModeKit.text(this));
        renameBtn.setGravity(Gravity.CENTER);
        renameBtn.setPadding(dp(14), dp(12), dp(14), dp(12));
        renameBtn.setBackground(ModeKit.pill(this, false));
        renameBtn.setOnClickListener(v -> renameCurrent());
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.setMarginEnd(dp(8));
        row.addView(renameBtn, rlp);

        // 已有视频才出现「更改视频」
        changeBtn = new TextView(this);
        changeBtn.setText("更改视频");
        changeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        changeBtn.setTextColor(ModeKit.text(this));
        changeBtn.setGravity(Gravity.CENTER);
        changeBtn.setPadding(dp(14), dp(12), dp(14), dp(12));
        changeBtn.setBackground(ModeKit.pill(this, false));
        changeBtn.setOnClickListener(v -> pickVideo());
        row.addView(changeBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        bar.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView trashBtn = new TextView(this);
        trashBtn.setText("移至回收站");
        trashBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        trashBtn.setTextColor(ModeKit.danger(this));
        trashBtn.setGravity(Gravity.CENTER);
        trashBtn.setPadding(dp(6), dp(12), dp(6), dp(12));
        trashBtn.setBackground(ModeKit.pill(this, false));
        trashBtn.setOnClickListener(v -> confirmTrash());
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(8);
        bar.addView(trashBtn, tlp);

        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            header.setPadding(dp(8), bars.top + dp(6), dp(8), dp(6));
            bar.setPadding(dp(16), dp(10), dp(16), bars.bottom + dp(10));
            return insets;
        });
        refreshVideoUi();
        return root;
    }

    /** 按当前是否已有视频刷新按钮与状态文案 */
    private void refreshVideoUi() {
        boolean has = videoPath != null && !videoPath.isEmpty();
        if (playBtn != null) playBtn.setText(has ? "播放视频" : "匹配视频");
        if (changeBtn != null) changeBtn.setVisibility(has ? View.VISIBLE : View.GONE);
        if (sub != null) sub.setText(addedLine + (has ? " · 已配视频" : " · 无视频"));
    }

    /** 选一段视频：系统相册选择器优先，老系统退回文档选择器 */
    private void pickVideo() {
        if (attaching) {
            toast("正在保存视频，请稍候");
            return;
        }
        if (ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(this)) {
            videoLauncher.launch(new PickVisualMediaRequest.Builder()
                    .setMediaType(ActivityResultContracts.PickVisualMedia.VideoOnly.INSTANCE)
                    .build());
            return;
        }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("video/*");
        try {
            startActivityForResult(i, REQ_VIDEO);
        } catch (Throwable t) {
            toast("没有可用的相册应用");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VIDEO && resultCode == RESULT_OK
                && data != null && data.getData() != null) {
            attachVideo(data.getData());
        }
    }

    /** 把选中视频复制进 files/videos 并绑定到当前照片；已有视频时替换并清理旧文件 */
    private void attachVideo(final Uri uri) {
        attaching = true;
        toast("正在保存视频…");
        new Thread(() -> {
            final long stamp = System.currentTimeMillis();
            final String raw = PhotoImport.displayName(this, uri);
            File tmp = PhotoImport.copyTo(this, uri, "v_" + stamp + "_" + raw);
            File dst = null;
            if (tmp != null && tmp.length() > 0) {
                File vd = store.videosDir();
                if (vd != null) {
                    File candidate = new File(vd,
                            "i_" + stamp + "_" + (idx + 1) + PhotoImport.videoExt(raw));
                    if (PhotoImport.copyLocal(tmp, candidate)) dst = candidate;
                }
            }
            if (tmp != null) tmp.delete();
            final File saved = dst;
            main.post(() -> {
                attaching = false;
                if (saved == null) {
                    toast("视频读取失败，换一段试试");
                    return;
                }
                final String old = videoPath;
                store.setVideo(idx, saved.getAbsolutePath());
                // 同步到本地相册数据库
                PhotoDb pdb = PhotoDb.get(PhotoViewActivity.this);
                PhotoDb.Photo rec = pdb.byTargetFile(store.file(idx));
                if (rec != null) pdb.updateVideo(rec.id, saved.getAbsolutePath());
                // 只清理由本应用维护的旧视频，避免误删外部文件
                if (old != null && !old.isEmpty() && !old.equals(saved.getAbsolutePath())) {
                    File of = new File(old);
                    File vd = store.videosDir();
                    if (of.getParentFile() != null && vd != null
                            && vd.getAbsolutePath().equals(of.getParentFile().getAbsolutePath())) {
                        of.delete();
                    }
                }
                videoPath = saved.getAbsolutePath();
                refreshVideoUi();
                toast(old == null || old.isEmpty() ? "已匹配视频" : "已更换视频");
            });
        }, "attach-video").start();
    }

    private void playVideo() {
        if (videoPath == null || videoPath.isEmpty()) {
            pickVideo();
            return;
        }
        Intent i = new Intent(this, VideoPlayerActivity.class);
        i.putExtra(VideoPlayerActivity.EXTRA_PATH, videoPath);
        i.putExtra(VideoPlayerActivity.EXTRA_PHOTO_PORTRAIT, isPhotoPortrait());
        startActivity(i);
    }

    /** 目标照片是否为竖版：目标图入库时已按 EXIF 旋正，直接看宽高即可 */
    private boolean isPhotoPortrait() {
        try {
            Bitmap bmp = ImageKit.decodeSampledOriented(new File(store.file(idx)), 8);
            if (bmp == null) return false;
            boolean portrait = bmp.getHeight() > bmp.getWidth();
            bmp.recycle();
            return portrait;
        } catch (Throwable t) {
            return false;
        }
    }

    private String displayName() {
        String n = store.name(idx);
        if (n != null && !n.trim().isEmpty()) return n;
        java.util.List<TargetStore.Item> items = store.items();
        if (idx < items.size() && items.get(idx).added > 0) {
            return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                    .format(new java.util.Date(items.get(idx).added));
        }
        return "照片";
    }

    private void renameCurrent() {
        android.widget.EditText input = Dialogs.input(this, "新的作品名称", displayName(), false);
        Dialogs.content(this, "重命名作品", input, "保存", "取消", d -> {
            d.dismiss();
            final String name = input.getText().toString().trim();
            if (name.isEmpty()) {
                toast("名称不能为空");
                return;
            }
            store.setName(idx, name);
            PhotoDb pdb = PhotoDb.get(PhotoViewActivity.this);
            PhotoDb.Photo rec = pdb.byTargetFile(store.file(idx));
            if (rec != null) pdb.updateName(rec.id, name);
            if (titleView != null) titleView.setText(name);
            toast("已重命名");
        });
    }

    private void confirmTrash() {
        Dialogs.message(this, "移至回收站",
                "把「" + store.name(idx) + "」移入回收站？可在设置 — 回收站恢复。",
                "移至回收站", "取消", (Dialog d) -> {
                    d.dismiss();
                    String tf = store.file(idx);
                    if (store.trash(idx)) {
                        PhotoDb.get(PhotoViewActivity.this).deleteByTargetFile(tf);
                        store.clearCurrentTargetPointer();
                        toast("已移入回收站");
                        finish();
                    } else {
                        toast("移入回收站失败");
                    }
                });
    }

    private int dp(float v) {
        return Math.round(UiKit.dp(this, v));
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
