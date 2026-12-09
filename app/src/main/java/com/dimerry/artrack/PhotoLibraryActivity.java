package com.dimerry.artrack;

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
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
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
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 本地照片库：浏览 / 添加 / 查看识别目标。
 * 点按进入大图（大图内可播放叠加视频 / 移入回收站）；长按进入多选模式，底部常驻「移至回收站」。
 * 完全离线，所有照片都存在 filesDir/targets，不依赖任何云端服务。
 */
public class PhotoLibraryActivity extends ComponentActivity {

    private TargetStore store;
    private final Handler main = new Handler(Looper.getMainLooper());
    private ActivityResultLauncher<PickVisualMediaRequest> pickLauncher;
    /** 老系统没有系统相册选择器时，退回 START_ACTIVITY_FOR_RESULT 的结果码 */
    private static final int REQ_PICK = 0x51;

    private LinearLayout header;
    private LinearLayout bar;
    private LinearLayout body;
    private GridLayout grid;
    private TextView emptyText;
    private TextView countText;
    private TextView trashBtn;

    /** 多选模式：非空即表示多选状态中 */
    private final Set<Integer> selected = new HashSet<>();

    private boolean importing = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ModeKit.applyBars(this);
        store = TargetStore.get(this);
        store.reload();

        // 照片可单选/多选；带视频时只接受「1 张照片 + 1 段视频」，具体规则在 importPhotos 里校验
        pickLauncher = registerForActivityResult(new ActivityResultContracts.PickMultipleVisualMedia(20),
                uris -> {
                    if (uris != null && !uris.isEmpty()) importPhotos(uris);
                });

        setContentView(buildRoot());
        refresh();
    }

    @Override
    public void onBackPressed() {
        if (!selected.isEmpty()) {
            selected.clear();
            refresh();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (store == null) return;
        store.reload();
        if (grid != null) {
            pruneSelection();
            refresh();
        }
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

        TextView title = new TextView(this);
        title.setText("照片库");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setTextColor(ModeKit.text(this));
        header.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView add = new TextView(this);
        add.setText("+ 添加");
        add.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        add.setTextColor(ModeKit.text(this));
        add.setGravity(Gravity.CENTER_VERTICAL);
        add.setPadding(dp(10), dp(6), dp(10), dp(6));
        add.setOnClickListener(v -> {
            if (importing) {
                toast("正在添加文件，请稍候");
                return;
            }
            openPicker();
        });
        header.addView(add);

        root.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView sv = new ScrollView(this);
        sv.setClipToPadding(false);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(14), dp(6), dp(14), dp(20));

        countText = new TextView(this);
        countText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        countText.setTextColor(ModeKit.sub(this));
        countText.setPadding(dp(4), 0, dp(4), dp(8));
        body.addView(countText);

        emptyText = new TextView(this);
        emptyText.setText("还没有识别目标\n点右上角「+ 添加」选一张照片，可再配一段视频作为叠加视频");
        emptyText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        emptyText.setTextColor(ModeKit.sub(this));
        emptyText.setGravity(Gravity.CENTER);
        emptyText.setPadding(0, dp(80), 0, dp(80));
        body.addView(emptyText);

        grid = new GridLayout(this);
        grid.setColumnCount(3);
        body.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        sv.addView(body, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 底部常驻：移至回收站（无选中时不可点击）
        bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), dp(10), dp(16), dp(10));

        trashBtn = new TextView(this);
        trashBtn.setText("移至回收站");
        trashBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        trashBtn.setTextColor(ModeKit.danger(this));
        trashBtn.setGravity(Gravity.CENTER);
        trashBtn.setPadding(0, dp(12), 0, dp(12));
        trashBtn.setBackground(ModeKit.pill(this, false));
        trashBtn.setOnClickListener(v -> confirmDelete());
        bar.addView(trashBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            header.setPadding(dp(8), bars.top + dp(6), dp(8), dp(6));
            body.setPadding(dp(14), dp(6), dp(14), dp(16));
            bar.setPadding(dp(16), dp(10), dp(16), bars.bottom + dp(10));
            return insets;
        });
        return root;
    }

    /** 优先系统相册选择器（与主线一致）；老系统退回文档选择器，导入时再裁剪成「1 照片 + 1 视频」 */
    private void openPicker() {
        if (ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(this)) {
            // 照片是识别目标，视频是这张照片的叠加视频
            pickLauncher.launch(new PickVisualMediaRequest.Builder()
                    .setMediaType(ActivityResultContracts.PickVisualMedia.ImageAndVideo.INSTANCE)
                    .build());
            return;
        }
        // 没有系统相册选择器：文档选择器同时放开图片与视频，多选由 importPhotos 裁剪
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (Throwable t) {
            toast("没有可用的相册应用");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return;
        final List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            int n = data.getClipData().getItemCount();
            for (int k = 0; k < n; k++) {
                Uri u = data.getClipData().getItemAt(k).getUri();
                if (u != null) uris.add(u);
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (!uris.isEmpty()) importPhotos(uris);
    }

    private void refresh() {
        if (grid == null) return;
        grid.removeAllViews();
        int n = store.size();
        pruneSelection();
        if (n == 0) {
            countText.setText("共 0 个");
        } else if (selected.isEmpty()) {
            countText.setText("共 " + n + " 个识别目标 · 点按看大图，长按多选");
        } else {
            countText.setText("已选 " + selected.size() + " / " + n + " · 点按选择，返回键退出");
        }
        emptyText.setVisibility(n == 0 ? View.VISIBLE : View.GONE);

        int cell = Math.round((getResources().getDisplayMetrics().widthPixels
                - UiKit.dp(this, 14 * 2 + 6 * 2)) / 3f);
        for (int i = 0; i < n; i++) {
            grid.addView(buildCell(i, cell));
        }
        updateBar();
    }

    private void pruneSelection() {
        int n = store.size();
        for (Integer i : new ArrayList<>(selected)) {
            if (i >= n) selected.remove(i);
        }
    }

    private void updateBar() {
        if (trashBtn == null) return;
        int c = selected.size();
        trashBtn.setEnabled(c > 0);
        trashBtn.setAlpha(c > 0 ? 1f : 0.4f);
        trashBtn.setText(c > 0 ? "移至回收站（" + c + "）" : "移至回收站");
    }

    private View buildCell(final int idx, int size) {
        LinearLayout frame = new LinearLayout(this);
        frame.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ModeKit.card(this));
        bg.setCornerRadius(UiKit.dp(this, 10));
        boolean picked = selected.contains(idx);
        if (picked) {
            bg.setStroke(dp(2), ModeKit.text(this));
        }
        frame.setBackground(bg);
        frame.setPadding(dp(2), dp(2), dp(2), dp(2));

        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        Bitmap t = store.thumb(idx);
        if (t != null) iv.setImageBitmap(t);
        frame.addView(iv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, size));

        LinearLayout nameRow = new LinearLayout(this);
        nameRow.setOrientation(LinearLayout.HORIZONTAL);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);
        nameRow.setPadding(dp(4), dp(3), dp(4), dp(3));

        TextView name = new TextView(this);
        String dn = store.name(idx);
        if (dn == null || dn.trim().isEmpty()) {
            java.util.List<TargetStore.Item> items = store.items();
            if (idx < items.size() && items.get(idx).added > 0) {
                dn = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                        .format(new java.util.Date(items.get(idx).added));
            } else {
                dn = "照片";
            }
        }
        name.setText(dn);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        name.setTextColor(ModeKit.sub(this));
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        nameRow.addView(name, nlp);

        // 无视频时显示与云端一致的「无视频」小图标（摄像机+斜杠），不把状态混进名字
        if (store.videoFile(idx) == null) {
            View icon = new NoVideoIcon(this);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(12), dp(12));
            ilp.setMarginStart(dp(4));
            nameRow.addView(icon, ilp);
        }
        frame.addView(nameRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
        lp.width = size;
        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        lp.setMargins(dp(3), dp(3), dp(3), dp(3));
        frame.setLayoutParams(lp);

        frame.setOnClickListener(v -> {
            if (!selected.isEmpty()) {
                // 多选模式：点按切换选中
                if (!selected.remove(idx)) selected.add(idx);
                refresh();
                return;
            }
            Intent i = new Intent(this, PhotoViewActivity.class);
            i.putExtra(PhotoViewActivity.EXTRA_FILE, store.file(idx));
            startActivity(i);
        });
        frame.setOnLongClickListener(v -> {
            // 长按进入多选模式
            if (!selected.remove(idx)) selected.add(idx);
            refresh();
            return true;
        });
        return frame;
    }

    private void confirmDelete() {
        if (selected.isEmpty()) {
            toast("长按照片进入多选");
            return;
        }
        final List<Integer> idxs = new ArrayList<>(selected);
        Dialogs.message(this, "移至回收站",
                "把所选 " + idxs.size() + " 张照片移入回收站？可在设置 — 回收站恢复，系统相册原图不受影响。",
                "移至回收站", "取消", d -> {
                    d.dismiss();
                    idxs.sort((a, b) -> b - a);
                    int ok = 0;
                    for (int i : idxs) {
                        String tf = store.file(i);
                        if (store.trash(i)) {
                            PhotoDb.get(PhotoLibraryActivity.this).deleteByTargetFile(tf);
                            ok++;
                        }
                    }
                    selected.clear();
                    store.clearCurrentTargetPointer();
                    toast(ok > 0 ? "已移入回收站 " + ok + " 张" : "移入回收站失败");
                    refresh();
                });
    }

    /**
     * 导入规则：
     * 1) 单选 / 多选照片（不带视频）—— 每张照片是一个独立目标；
     * 2) 1 张照片 + 1 段视频 —— 视频作为这张照片的叠加视频；
     * 纯视频、多段视频、多张照片带视频都不入库，与主线上传语义保持一致。
     */
    private void importPhotos(final List<Uri> uris) {
        final List<Uri> photos = new ArrayList<>();
        Uri video = null;
        int videos = 0;
        for (Uri u : uris) {
            if (PhotoImport.isVideo(this, u)) {
                videos++;
                if (video == null) video = u;
            } else {
                photos.add(u);
            }
        }
        if (videos > 1) {
            toast("一次只能配一段视频，本次未导入");
            return;
        }
        if (video != null && photos.size() > 1) {
            toast("多张照片不能配视频：请只选一张照片 + 一段视频，或只选照片");
            return;
        }
        if (photos.isEmpty()) {
            toast("请至少选一张照片：视频只能作为照片的叠加视频");
            return;
        }
        if (video != null) {
            importPair(photos.get(0), video);
        } else {
            importPhotoBatch(photos);
        }
    }

    /** 只有照片：每张照片各自入库，均不带外部视频（动态照片的内嵌视频仍会保留） */
    private void importPhotoBatch(final List<Uri> uris) {
        importing = true;
        toast(uris.size() == 1 ? "正在添加照片…" : "正在添加 " + uris.size() + " 张照片…");
        new Thread(() -> {
            final long stamp = System.currentTimeMillis();
            int ok = 0, fail = 0, withVideo = 0;
            for (int i = 0; i < uris.size(); i++) {
                Uri u = uris.get(i);
                String raw = PhotoImport.displayName(this, u);
                File img = PhotoImport.copyTo(this, u, "p_" + stamp + "_" + i + "_" + raw);
                if (img == null) {
                    fail++;
                    continue;
                }
                // 与主线一致：HEIC 转 JPEG，动态照片拆出内嵌视频
                MediaPrep.Prepared prep = MediaPrep.prepare(this, img, null);
                Bitmap bmp = PhotoImport.decodeFile(prep.image, 1024);
                if (bmp == null) {
                    prep.cleanup();
                    img.delete();
                    fail++;
                    continue;
                }
                long taken = PhotoImport.takenTime(this, u);
                if (taken <= 0) taken = PhotoImport.takenTime(prep.image);
                long nameTime = taken > 0 ? taken : stamp;
                // 强制按图片创建时间命名（yyyy-MM-dd HH:mm:ss）
                String name = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                        .format(new Date(nameTime));
                File saved = persistVideo(prep.video, stamp + i);
                if (saved != null) {
                    // 导入时就算好显示方向（照片内容匹配），扫描/播放直接用缓存
                    try {
                        VideoRotation.ensure(prep.image != null ? prep.image : img, saved);
                    } catch (Throwable ignore) {
                    }
                }
                int added = store.add(bmp, name, null, saved == null ? null : saved.getAbsolutePath());
                bmp.recycle();
                prep.cleanup();
                if (added < 0) {
                    if (saved != null) saved.delete();
                    img.delete();
                    fail++;
                } else {
                    ok++;
                    if (saved != null) withVideo++;
                    // 写入本地相册数据库（云端相册 -> 数据库）
                    PhotoDb.Photo p = new PhotoDb.Photo();
                    p.name = name;
                    p.imagePath = img.getAbsolutePath();
                    p.videoPath = saved == null ? null : saved.getAbsolutePath();
                    p.createdAt = nameTime;
                    p.sizeBytes = img.length();
                    p.targetFile = store.file(added);
                    PhotoDb.get(PhotoLibraryActivity.this).insert(p);
                }
            }
            final int okN = ok, failN = fail, videoN = withVideo;
            if (okN > 0) TracearScanner.prebuildMissingAsync(store);
            main.post(() -> {
                importing = false;
                if (okN == 0) {
                    toast("读取失败，换几张照片试试");
                } else if (failN > 0) {
                    toast("已添加 " + okN + " 张，" + failN + " 张读取失败");
                } else if (videoN > 0) {
                    toast("已添加 " + okN + " 张照片（含 " + videoN + " 张动态照片）");
                } else {
                    toast("已添加 " + okN + " 张照片");
                }
                refresh();
            });
        }, "photo-import").start();
    }

    /** 「1 张照片 + 1 段视频」：视频只作为这张照片的叠加视频 */
    private void importPair(final Uri pickPhoto, final Uri pickVideo) {
        importing = true;
        toast("正在读取照片与视频…");
        new Thread(() -> {
            final long stamp = System.currentTimeMillis();
            final String photoRaw = PhotoImport.displayName(this, pickPhoto);
            File img = PhotoImport.copyTo(this, pickPhoto, "p_" + stamp + "_" + photoRaw);
            if (img == null) {
                finishImport(false, "读取照片失败", false);
                return;
            }
            File vid = null;
            if (pickVideo != null) {
                vid = PhotoImport.copyTo(this, pickVideo,
                        "v_" + stamp + "_" + PhotoImport.displayName(this, pickVideo));
            }

            // 与主线上传前的预处理一致：HEIC 转 JPEG，动态照片拆出内嵌视频
            MediaPrep.Prepared prep = MediaPrep.prepare(this, img, vid);
            Bitmap bmp = PhotoImport.decodeFile(prep.image, 1024);
            if (bmp == null) {
                prep.cleanup();
                img.delete();
                if (vid != null) vid.delete();
                finishImport(false, "这个文件解不出图片，换一张试试", false);
                return;
            }

            long taken = PhotoImport.takenTime(this, pickPhoto);
            if (taken <= 0) taken = PhotoImport.takenTime(prep.image);
            long nameTime = taken > 0 ? taken : stamp;
            // 强制按图片创建时间命名（yyyy-MM-dd HH:mm:ss）
            String name = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(new Date(nameTime));
            File saved = persistVideo(prep.video, stamp);
            if (saved != null) {
                try {
                    VideoRotation.ensure(prep.image != null ? prep.image : img, saved);
                } catch (Throwable ignore) {
                }
            }
            int added = store.add(bmp, name, null, saved == null ? null : saved.getAbsolutePath());
            bmp.recycle();
            prep.cleanup();
            if (vid != null) vid.delete();
            if (added < 0) {
                if (saved != null) saved.delete();
                img.delete();
                finishImport(false, "添加失败，请重试", false);
            } else {
                PhotoDb.Photo p = new PhotoDb.Photo();
                p.name = name;
                p.imagePath = img.getAbsolutePath();
                p.videoPath = saved == null ? null : saved.getAbsolutePath();
                p.createdAt = nameTime;
                p.sizeBytes = img.length();
                p.targetFile = store.file(added);
                PhotoDb.get(PhotoLibraryActivity.this).insert(p);
                finishImport(true, null, saved != null);
            }
        }, "photo-import").start();
    }

    /** 叠加视频持久化到 files/videos（targets 是目标图索引目录，不放视频） */
    private File persistVideo(File src, long stamp) {
        if (src == null || !src.isFile() || src.length() == 0) return null;
        File dst = new File(store.videosDir(),
                "i_" + stamp + "_" + (store.size() + 1) + PhotoImport.videoExt(src.getName()));
        return PhotoImport.copyLocal(src, dst) ? dst : null;
    }

    private void finishImport(final boolean ok, final String error, final boolean withVideo) {
        if (ok) TracearScanner.prebuildMissingAsync(store);
        main.post(() -> {
            importing = false;
            if (!ok) {
                toast(error == null ? "添加失败，请重试" : error);
            } else {
                toast(withVideo ? "已添加照片 + 叠加视频" : "已添加照片");
            }
            refresh();
        });
    }

    private int dp(float v) {
        return Math.round(UiKit.dp(this, v));
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    /** 「无视频」小图标：摄像机外形 + 一道斜杠，与云端相册一致 */
    private static class NoVideoIcon extends View {
        private final android.graphics.Paint paint =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path lens = new android.graphics.Path();

        NoVideoIcon(android.content.Context c) {
            super(c);
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setStrokeWidth(dpF(1.1f));
            paint.setColor(ModeKit.sub(c));
            paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
        }

        private float dpF(float v) {
            return UiKit.dp(getContext(), v);
        }

        @Override
        protected void onDraw(android.graphics.Canvas c) {
            float w = getWidth(), h = getHeight();
            float l = w * 0.10f, t = h * 0.26f;
            float bw = w * 0.58f, bh = h * 0.48f;
            float r = dpF(1.4f);
            c.drawRoundRect(l, t, l + bw, t + bh, r, r, paint);
            lens.reset();
            lens.moveTo(l + bw + dpF(0.8f), t + bh * 0.22f);
            lens.lineTo(w - dpF(0.8f), t);
            lens.lineTo(w - dpF(0.8f), t + bh);
            lens.lineTo(l + bw + dpF(0.8f), t + bh * 0.78f);
            lens.close();
            c.drawPath(lens, paint);
            c.drawLine(l, h - dpF(0.6f), w - dpF(0.6f), t, paint);
        }
    }
}
