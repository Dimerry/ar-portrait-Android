package com.dimerry.artrack;

import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ListView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 云端相册：网格浏览 + 多选批量打印 / 删除，配色跟随系统日夜间。
 */
public class CloudAlbumActivity extends ComponentActivity {

    private static final String TAG = "CloudAlbum";
    private static final int COLS = 3;

    private Backend backend;
    private TextView uploadBtn;
    private ActivityResultLauncher<PickVisualMediaRequest> uploadLauncher;
    /** 云端列表的完整可见集合：先自己相册，再家人分享 */
    private final List<Backend.RemoteItem> data = new ArrayList<>();
    private final List<Backend.RemoteItem> own = new ArrayList<>();
    private final List<Backend.RemoteItem> shared = new ArrayList<>();
    /** ListView 行：照片行（最多 3 格）或分栏标题行 */
    private final List<Row> rows = new ArrayList<>();
    private final Set<String> selected = new LinkedHashSet<>();
    /** 缩略图 / 大图内存缓存：超出上限自动淘汰，避免浏览大量照片把内存吃满 */
    private static final int THUMB_CACHE_KB = 12 * 1024;
    private static final int BIG_CACHE_KB = 40 * 1024;
    private final LruCache<String, Bitmap> thumbs = new LruCache<String, Bitmap>(THUMB_CACHE_KB) {
        @Override
        protected int sizeOf(String k, Bitmap b) {
            return Math.max(1, b.getByteCount() / 1024);
        }
    };
    private final LruCache<String, Bitmap> bigs = new LruCache<String, Bitmap>(BIG_CACHE_KB) {
        @Override
        protected int sizeOf(String k, Bitmap b) {
            return Math.max(1, b.getByteCount() / 1024);
        }
    };

    private ListView list;
    private AlbumAdapter adapter;
    private TextView countText, selText, emptyView, printBtn, deleteBtn, allBtn, trashCount;
    /** 首次 onResume 不重复 load；从回收站等页面返回时刷新 */
    private boolean firstResume = true;
    private ProgressBar progress;
    private LinearLayout header;

    private int cell;
    private TextView syncBtn;
    private volatile boolean syncing = false;
    private final AtomicBoolean repairing = new AtomicBoolean(false);
    private volatile boolean destroyed = false;
    private volatile String lastSyncError = "";
    private static final String KEY_SYNC_SIG = "photo_sync_sig";
    /** 每个格子自己的下载进度（0~100）与正在下载标记 */
    /** 同步线程写、UI 线程读，必须并发安全 */
    private final Map<String, Integer> itemProgress = new ConcurrentHashMap<>();
    private final Set<String> downloading = Collections.synchronizedSet(new LinkedHashSet<>());
    private final Map<String, Long> lastTick = new HashMap<>();
    private ActivityResultLauncher<String> writePermLauncher;
    /** 选一段视频挂到没有视频的作品上；系统相册允许多选时只取第一个 */
    private ActivityResultLauncher<Intent> videoPickLauncher;
    /** Android <13 没有系统照片选择器时的 OPEN_DOCUMENT 回退 */
    private ActivityResultLauncher<Intent> uploadFallbackLauncher;
    private Backend.RemoteItem pendingVideoItem;

    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ModeKit.applyBars(this);
        backend = new Backend(this);
        // Android 10 以下保存到系统相册需要写外部存储权限
        writePermLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(),
                granted -> {
                    if (granted) syncAll();
                    else toast("未授权写入系统相册，已取消同步；授权后可重试");
                });
        uploadLauncher = registerForActivityResult(
                new ActivityResultContracts.PickMultipleVisualMedia(20), uris -> {
                    if (uris != null && !uris.isEmpty()) {
                        UploadFlow.upload(this, backend, uris, this::load);
                    }
                });
        uploadFallbackLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() != RESULT_OK) return;
                    Intent data = result.getData();
                    if (data == null) return;
                    List<Uri> uris = new ArrayList<>();
                    ClipData clip = data.getClipData();
                    if (clip != null) {
                        for (int i = 0; i < clip.getItemCount(); i++) {
                            Uri u = clip.getItemAt(i).getUri();
                            if (u != null) uris.add(u);
                        }
                    } else if (data.getData() != null) {
                        uris.add(data.getData());
                    }
                    if (!uris.isEmpty()) UploadFlow.upload(this, backend, uris, this::load);
                });
        videoPickLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    Backend.RemoteItem target = pendingVideoItem;
                    pendingVideoItem = null;
                    if (target == null || result.getResultCode() != RESULT_OK) return;
                    Intent data = result.getData();
                    if (data == null) return;
                    Uri uri = null;
                    int count = 0;
                    ClipData clip = data.getClipData();
                    if (clip != null && clip.getItemCount() > 0) {
                        uri = clip.getItemAt(0).getUri();
                        count = clip.getItemCount();
                    } else if (data.getData() != null) {
                        uri = data.getData();
                        count = 1;
                    }
                    if (uri == null) return;
                    if (count > 1) toast("一次只能上传一个视频，已选择第一个");
                    uploadVideoTo(target, uri);
                });
        int w = getResources().getDisplayMetrics().widthPixels;
        cell = (w - dp(16) - dp(COLS * 3)) / COLS;
        setContentView(buildUi());
        if (!backend.loggedIn()) {
            toast("请先在设置里登录后端");
            finish();
            return;
        }
        load();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (firstResume) {
            firstResume = false;
            return;
        }
        // 从回收站恢复/清空回来，或从别处上传后回来，列表与统计都要刷新
        load();
    }

    // ---------------- UI ----------------

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ModeKit.bg(this));

        header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(8), dp(8), dp(12), dp(8));

        TextView back = new TextView(this);
        back.setText("‹");
        back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f);
        back.setTextColor(ModeKit.text(this));
        back.setGravity(Gravity.CENTER);
        back.setOnClickListener(v -> finish());
        header.addView(back, new LinearLayout.LayoutParams(dp(44), dp(44)));

        TextView title = new TextView(this);
        title.setText("云端相册");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
        title.setTextColor(ModeKit.text(this));
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        header.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        countText = new TextView(this);
        countText.setText("");
        countText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        countText.setTextColor(ModeKit.sub(this));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.rightMargin = dp(8);
        header.addView(countText, clp);

        syncBtn = new TextView(this);
        syncBtn.setText("同步");
        syncBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        syncBtn.setTextColor(ModeKit.accent(this));
        syncBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        syncBtn.setOnClickListener(v -> startSync());
        header.addView(syncBtn);

        uploadBtn = new TextView(this);
        uploadBtn.setText("上传");
        uploadBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        uploadBtn.setTextColor(ModeKit.accent(this));
        uploadBtn.setPadding(dp(10), dp(6), dp(4), dp(6));
        uploadBtn.setOnClickListener(v -> openUploadPicker());
        header.addView(uploadBtn);
        root.addView(header);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setVisibility(View.GONE);
        root.addView(progress, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));

        FrameLayout mid = new FrameLayout(this);
        list = new ListView(this);
        list.setPadding(dp(8), dp(4), dp(8), dp(4));
        list.setClipToPadding(false);
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setVerticalScrollBarEnabled(false);
        adapter = new AlbumAdapter();
        list.setAdapter(adapter);
        mid.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        emptyView = new TextView(this);
        emptyView.setText("云端还没有照片\n点右上角「上传」从相册选择");
        emptyView.setTextColor(ModeKit.sub(this));
        emptyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setVisibility(View.GONE);
        FrameLayout.LayoutParams elp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        elp.gravity = Gravity.CENTER;
        mid.addView(emptyView, elp);
        root.addView(mid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 相册下方的回收站入口
        LinearLayout trashRow = new LinearLayout(this);
        trashRow.setOrientation(LinearLayout.HORIZONTAL);
        trashRow.setGravity(Gravity.CENTER_VERTICAL);
        trashRow.setPadding(dp(16), dp(11), dp(16), dp(11));
        trashRow.setBackground(ModeKit.cardBg(this, 14));
        TextView trashLabel = new TextView(this);
        trashLabel.setText("回收站");
        trashLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        trashLabel.setTextColor(ModeKit.text(this));
        trashLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        trashRow.addView(trashLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        trashCount = new TextView(this);
        trashCount.setText("0 件");
        trashCount.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        trashCount.setTextColor(ModeKit.sub(this));
        LinearLayout.LayoutParams tclp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tclp.rightMargin = dp(6);
        trashRow.addView(trashCount, tclp);
        TextView trashArrow = new TextView(this);
        trashArrow.setText("›");
        trashArrow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f);
        trashArrow.setTextColor(ModeKit.sub(this));
        trashRow.addView(trashArrow);
        trashRow.setOnClickListener(v -> startActivity(
                new Intent(CloudAlbumActivity.this, TrashActivity.class)));
        LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        trLp.leftMargin = dp(10);
        trLp.rightMargin = dp(10);
        trLp.bottomMargin = dp(6);
        root.addView(trashRow, trLp);

        // 底部多选操作栏
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        bottom.setPadding(dp(16), dp(10), dp(16), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ModeKit.card(this));
        bg.setCornerRadius(dp(18));
        bottom.setBackground(bg);

        allBtn = actionText("全选", ModeKit.text(this), v -> toggleAll());
        bottom.addView(allBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        selText = new TextView(this);
        selText.setText("已选 0 项");
        selText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        selText.setTextColor(ModeKit.sub(this));
        selText.setGravity(Gravity.CENTER);
        bottom.addView(selText, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));

        printBtn = actionText("打印", ModeKit.accent(this), v -> printSelected());
        bottom.addView(printBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        deleteBtn = actionText("移至回收站", ModeKit.danger(this), v -> deleteSelected());
        bottom.addView(deleteBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout bottomWrap = new LinearLayout(this);
        bottomWrap.setOrientation(LinearLayout.VERTICAL);
        bottomWrap.setPadding(dp(10), dp(6), dp(10), dp(10));
        bottomWrap.addView(bottom, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(bottomWrap);

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            // 整页让出状态栏高度，标题与「同步」不会再压到状态栏区域里点不到
            v.setPadding(0, bars.top, 0, 0);
            bottomWrap.setPadding(dp(10), dp(6), dp(10), bars.bottom + dp(10));
            return insets;
        });
        updateSelectionUi();
        return root;
    }

    private TextView actionText(String text, int color, View.OnClickListener l) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(8), 0, dp(8));
        t.setOnClickListener(l);
        return t;
    }

    /** ListView 行：分栏标题或一行最多 3 张照片 */
    private static class Row {
        boolean header;
        String title;
        final List<Backend.RemoteItem> items = new ArrayList<>();
    }

    /** 「无视频」小图标：摄像机外形 + 一道斜杠，比原来那块文字角标省地方 */
    private class NoVideoIcon extends View {
        private final android.graphics.Paint paint =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path lens = new android.graphics.Path();

        NoVideoIcon(android.content.Context c) {
            super(c);
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setStrokeWidth(dpF(1.1f));
            paint.setColor(0xFFFFFFFF);
            paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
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

    /** 一个照片格子的可复用视图 */
    private static class PhotoCell {
        FrameLayout box;
        ImageView iv;
        TextView mark;
        LinearLayout nameRow;
        TextView name;
        View noVideoIcon;
        ProgressBar pb;
        Backend.RemoteItem item;
    }

    private class AlbumAdapter extends BaseAdapter {
        private static final int TYPE_HEADER = 0;
        private static final int TYPE_PHOTOS = 1;

        @Override public int getCount() { return rows.size(); }
        @Override public Object getItem(int i) { return rows.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public int getViewTypeCount() { return 2; }

        @Override
        public int getItemViewType(int i) {
            return rows.get(i).header ? TYPE_HEADER : TYPE_PHOTOS;
        }

        @Override
        public View getView(int i, View convert, ViewGroup parent) {
            Row row = rows.get(i);
            if (row.header) {
                TextView t;
                if (convert instanceof TextView) {
                    t = (TextView) convert;
                } else {
                    t = new TextView(CloudAlbumActivity.this);
                    t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                    t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                    t.setTextColor(ModeKit.sub(CloudAlbumActivity.this));
                    t.setPadding(dp(4), dp(16), dp(4), dp(6));
                }
                t.setText(row.title);
                return t;
            }
            return photoRow(convert, row);
        }
    }

    private PhotoCell newCell() {
        PhotoCell cell = new PhotoCell();
        cell.box = new FrameLayout(this);

        cell.iv = new ImageView(this);
        cell.iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cell.iv.setBackgroundColor(ModeKit.dark(this)
                ? Color.parseColor("#1A1D23") : Color.parseColor("#E7EAEF"));
        cell.box.addView(cell.iv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        cell.mark = new TextView(this);
        cell.mark.setText("");
        cell.mark.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        cell.mark.setTextColor(Color.WHITE);
        cell.mark.setGravity(Gravity.CENTER);
        GradientDrawable md = new GradientDrawable();
        md.setShape(GradientDrawable.OVAL);
        md.setColor(ModeKit.accent(this));
        md.setStroke(dp(2), Color.WHITE);
        cell.mark.setBackground(md);
        FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(dp(24), dp(24));
        mlp.gravity = Gravity.TOP | Gravity.END;
        mlp.topMargin = dp(5);
        mlp.rightMargin = dp(5);
        cell.box.addView(cell.mark, mlp);

        // 底部一行靠右：照片名 + 「无视频」小图标（没有视频时才显示图标）
        cell.nameRow = new LinearLayout(this);
        cell.nameRow.setOrientation(LinearLayout.HORIZONTAL);
        cell.nameRow.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable nbg = new GradientDrawable();
        nbg.setColor(0x99000000);
        nbg.setCornerRadius(dp(6));
        cell.nameRow.setBackground(nbg);
        cell.nameRow.setPadding(dp(5), dp(2), dp(5), dp(2));
        FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.gravity = Gravity.BOTTOM | Gravity.END;
        rlp.rightMargin = dp(4);
        rlp.bottomMargin = dp(4);
        cell.box.addView(cell.nameRow, rlp);

        cell.name = new TextView(this);
        cell.name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        cell.name.setTextColor(Color.WHITE);
        cell.name.setSingleLine(true);
        cell.name.setEllipsize(android.text.TextUtils.TruncateAt.START);
        cell.name.setMaxWidth(dp(96));
        cell.nameRow.addView(cell.name, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        cell.noVideoIcon = new NoVideoIcon(this);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(12), dp(12));
        ilp.leftMargin = dp(3);
        cell.noVideoIcon.setLayoutParams(ilp);
        cell.noVideoIcon.setVisibility(View.GONE);
        cell.nameRow.addView(cell.noVideoIcon);

        cell.pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        cell.pb.setMax(100);
        cell.pb.setProgressDrawable(progressLayer());
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(4));
        plp.gravity = Gravity.BOTTOM;
        cell.box.addView(cell.pb, plp);
        cell.pb.setVisibility(View.GONE);
        return cell;
    }

    private View photoRow(View convert, Row row) {
        LinearLayout line;
        PhotoCell[] cells;
        if (convert instanceof LinearLayout && convert.getTag() instanceof PhotoCell[]) {
            line = (LinearLayout) convert;
            cells = (PhotoCell[]) convert.getTag();
        } else {
            line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setPadding(0, 0, 0, dp(3));
            cells = new PhotoCell[COLS];
            for (int c = 0; c < COLS; c++) {
                cells[c] = newCell();
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, cell, 1f);
                lp.leftMargin = dp(1);
                lp.rightMargin = dp(1);
                line.addView(cells[c].box, lp);
            }
            line.setTag(cells);
        }
        for (int c = 0; c < COLS; c++) {
            PhotoCell cell = cells[c];
            if (c < row.items.size()) {
                cell.box.setVisibility(View.VISIBLE);
                bindCell(cell, row.items.get(c));
            } else {
                cell.box.setVisibility(View.INVISIBLE);
                cell.item = null;
            }
        }
        return line;
    }

    private void bindCell(PhotoCell cell, Backend.RemoteItem it) {
        cell.item = it;
        cell.iv.setTag(it.id);
        Bitmap th = thumbs.get(it.id);
        if (th != null) {
            cell.iv.setImageBitmap(th);
        } else {
            cell.iv.setImageDrawable(null);
            loadThumb(it, cell.iv);
        }
        boolean on = selected.contains(it.id);
        cell.mark.setVisibility(on ? View.VISIBLE : View.GONE);
        cell.mark.setText(on ? String.valueOf(indexOf(it.id) + 1) : "");

        cell.name.setText(it.displayName());
        cell.noVideoIcon.setVisibility(it.hasVideo() ? View.GONE : View.VISIBLE);

        Integer pct = itemProgress.get(it.id);
        boolean busy = downloading.contains(it.id);
        // 进度条只跟下载状态走：缩略图缓存命中不代表原图已落盘，
        // 之前用 thumbs 判断会把正在同步的格子全部藏掉。
        if (busy || pct != null) {
            cell.pb.setVisibility(View.VISIBLE);
            cell.pb.setProgress(pct == null ? 0 : pct);
        } else {
            cell.pb.setVisibility(View.GONE);
        }

        cell.box.setOnClickListener(v -> {
            if (cell.item == null) return;
            if (selected.isEmpty()) showDetail(cell.item);
            else toggle(cell.item.id);
        });
        cell.box.setOnLongClickListener(v -> {
            if (cell.item == null) return true;
            boolean wasEmpty = selected.isEmpty();
            toggle(cell.item.id);
            if (wasEmpty) toast("已进入多选模式，点击其他照片继续选择");
            return true;
        });
    }

    // ---------------- 逐格下载进度 ----------------

    private void beginItem(final String id) {
        downloading.add(id);
        itemProgress.put(id, 0);
        lastTick.put(id, 0L);
        postIfAlive(() -> adapter.notifyDataSetChanged());
    }

    private void tickItem(final String id, long done, long total) {
        long now = System.currentTimeMillis();
        Long last = lastTick.get(id);
        boolean finalTick = total > 0 && done >= total;
        if (!finalTick && last != null && now - last < 120) return;
        lastTick.put(id, now);
        final int pct = total > 0 ? (int) Math.min(99, done * 100 / total) : 0;
        postIfAlive(() -> {
            itemProgress.put(id, pct);
            adapter.notifyDataSetChanged();
        });
    }

    private void endItem(final String id) {
        downloading.remove(id);
        itemProgress.remove(id);
        lastTick.remove(id);
        postIfAlive(() -> adapter.notifyDataSetChanged());
    }

    /** 白色轨道 + 蓝色进度条的绘制层 */
    private Drawable progressLayer() {
        GradientDrawable track = new GradientDrawable();
        track.setColor(0xEBFFFFFF);
        track.setCornerRadius(dp(2));

        GradientDrawable bar = new GradientDrawable();
        bar.setColor(0xFF2F80FF);
        bar.setCornerRadius(dp(2));
        ClipDrawable clip = new ClipDrawable(bar, Gravity.LEFT, ClipDrawable.HORIZONTAL);

        LayerDrawable ld = new LayerDrawable(new Drawable[]{track, clip});
        // ProgressBar 只认带 android.R.id.progress 的层来调 level；
        // 不设 id 时 setProgress 不会改变绘制，进度条看上去永远不生效。
        ld.setId(1, android.R.id.progress);
        ld.setLayerInset(1, 0, 0, 0, 0);
        return ld;
    }

    private int indexOf(String id) {
        int k = 0;
        for (String s : selected) {
            if (s.equals(id)) return k;
            k++;
        }
        return 0;
    }

    private void toggle(String id) {
        if (id == null || id.isEmpty()) return;
        if (!selected.remove(id)) selected.add(id);
        adapter.notifyDataSetChanged();
        updateSelectionUi();
    }

    private void toggleAll() {
        if (selected.size() == data.size()) selected.clear();
        else for (Backend.RemoteItem it : data) selected.add(it.id);
        adapter.notifyDataSetChanged();
        updateSelectionUi();
    }

    private void updateSelectionUi() {
        if (selText == null) return;
        selText.setText("已选 " + selected.size() + " 项");
        boolean on = !selected.isEmpty();
        printBtn.setAlpha(on ? 1f : 0.35f);
        deleteBtn.setAlpha(on ? 1f : 0.35f);
        allBtn.setText(selected.size() == data.size() && !data.isEmpty() ? "取消全选" : "全选");
    }

    private List<Backend.RemoteItem> selectedItems() {
        List<Backend.RemoteItem> list = new ArrayList<>();
        for (Backend.RemoteItem it : data) if (selected.contains(it.id)) list.add(it);
        return list;
    }

    /**
     * 图片缓存统一为 b_<id>.jpg（原图）。老版本网格缓存 t_<id>.jpg 也是完整原图，
     * 若 b_ 不存在就直接改名复用，避免重复下载/重复占空间。
     */
    private File ensureImageFile(Backend.RemoteItem it) {
        File b = new File(albumDir(), "b_" + it.id + ".jpg");
        if (b.exists() && b.length() > 0) {
            File t = new File(albumDir(), "t_" + it.id + ".jpg");
            if (t.exists()) {
                //noinspection ResultOfMethodCallIgnored
                t.delete();
            }
            return b;
        }
        File t = new File(albumDir(), "t_" + it.id + ".jpg");
        if (t.exists() && t.length() > 0) {
            //noinspection ResultOfMethodCallIgnored
            b.delete();
            if (!t.renameTo(b)) {
                try {
                    copyFile(t, b);
                    //noinspection ResultOfMethodCallIgnored
                    t.delete();
                } catch (Throwable ignore) {
                }
            }
        }
        return b;
    }

    private static void copyFile(File src, File dst) throws Exception {
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[128 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        }
    }

    private void loadThumb(Backend.RemoteItem it, ImageView iv) {
        if (it.imageName == null || it.imageName.isEmpty()) return;
        final String name = it.imageName;
        final String id = it.id;
        pool.execute(() -> {
            // 网格缩略图与同步共用一份 b_<id>.jpg，避免同一张图存两份；
            // 老版本的 t_<id>.jpg 也是完整原图，直接改名复用，不再重复下载。
            // 缩略图单独落一份小文件（th_<id>.jpg）：以前每次进相册都要把几 MB 的原图
            // 重新解码一遍，看起来就像"缓存没保存、每次都在重新加载"。
            File th = thumbFile(it.id);
            Bitmap bmp = (th.exists() && th.length() > 0) ? ImageKit.decodeSampledOriented(th, 360) : null;
            if (bmp == null) {
                File f = ensureImageFile(it);
                if (!f.exists() || f.length() == 0) {
                    if (backend.downloadFresh("/f/" + name, f) <= 0) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                        return;
                    }
                }
                // 按目标边长计算采样率：大图不再固定 inSampleSize=2，避免单张缩略图占十几 MB
                bmp = ImageKit.decodeSampledOriented(f, 360);
                if (bmp == null) return;
                saveThumb(th, bmp);
            }
            final Bitmap shot = bmp;
            postIfAlive(() -> {
                if (!id.equals(iv.getTag())) return;   // 格子已被回收/复用，别贴错图
                thumbs.put(id, shot);
                adapter.notifyDataSetChanged();
            });
        });
    }

    // ---------------- 数据 ----------------

    private File albumDir() {
        // files/album 持久目录：系统清缓存后不会把已同步的照片/视频清掉
        return TargetSync.albumDir(this);
    }

    /** 网格缩略图文件（小图，几百 KB 以内）：命中它就不用再解码原图 */
    private File thumbFile(String id) {
        return new File(albumDir(), "th_" + id + ".jpg");
    }

    private void saveThumb(File dst, Bitmap bmp) {
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(dst)) {
            bmp.compress(Bitmap.CompressFormat.JPEG, 88, fos);
        } catch (Throwable ignore) {
        }
    }

    private File videoFile(String id) {
        return new File(albumDir(), "v_" + id + ".mp4");
    }

    /** 服务端转码版本标记：没有这个标记的 v_ 可能是旧版本缓存的本地原片 */
    private File videoMark(String id) {
        return new File(albumDir(), "v_" + id + ".mp4.server");
    }

    private boolean hasServerVideo(Backend.RemoteItem it) {
        if (it == null || !it.videoReady()) return false;
        File v = videoFile(it.id);
        return v.exists() && v.length() > 0
                && it.videoName.equals(readVideoMark(it.id));
    }

    private String readVideoMark(String id) {
        File f = videoMark(id);
        if (!f.exists()) return "";
        try {
            byte[] b = new byte[(int) Math.min(f.length(), 512)];
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                int n = in.read(b);
                return n <= 0 ? "" : new String(b, 0, n, java.nio.charset.StandardCharsets.UTF_8).trim();
            }
        } catch (Throwable t) {
            return "";
        }
    }

    private void writeVideoMark(String id, String name) {
        File f = videoMark(id);
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
            out.write(name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable ignore) {
        }
    }

    /**
     * 云端相册只播放服务端转码后的视频：旧版本缓存的本地原片（无 .server 标记）
     * 一律删除重下，避免比例/方向/裁切和照片对不上。
     */
    private File ensureServerVideo(Backend.RemoteItem it, Backend.Progress cb) {
        if (it == null || !it.videoReady()) return null;
        File v = videoFile(it.id);
        if (v.exists() && v.length() > 0 && it.videoName.equals(readVideoMark(it.id))) return v;
        // 云端“更改视频”后 videoName 变了，旧 v_ 即使有 .server 标记也必须重下。
        //noinspection ResultOfMethodCallIgnored
        v.delete();
        //noinspection ResultOfMethodCallIgnored
        videoMark(it.id).delete();
        long n = backend.download("/f/" + it.videoName, v, cb);
        if (n > 0 && MediaPrep.hasVideoTrack(v)) {
            writeVideoMark(it.id, it.videoName);
            return v;
        }
        //noinspection ResultOfMethodCallIgnored
        v.delete();
        return null;
    }

    private void load() {
        progress.setVisibility(View.VISIBLE);
        pool.execute(() -> {
            List<Backend.RemoteItem> items = null;
            Backend.Stats stats = null;
            String err = null;
            try {
                items = backend.items();
                try {
                    stats = backend.stats();
                } catch (Throwable ignore) {
                }
            } catch (Throwable t) {
                err = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            }
            final List<Backend.RemoteItem> res = items;
            final Backend.Stats st = stats;
            final String e = err;
            postIfAlive(() -> {
                progress.setVisibility(View.GONE);
                if (e != null) {
                    toast(e);
                    return;
                }
                data.clear();
                own.clear();
                shared.clear();
                String self = backend.userId();
                if (self == null) self = "";
                if (res != null) {
                    for (Backend.RemoteItem it : res) {
                        if (it == null) continue;
                        if (!self.isEmpty() && !self.equals(it.ownerId)) {
                            // 家人分享：只在家庭相册里的他人作品，单独排在自己相册后面
                            if (it.familyId != null && !it.familyId.isEmpty()) shared.add(it);
                        } else {
                            own.add(it);
                        }
                    }
                }
                data.addAll(own);
                data.addAll(shared);
                rebuildRows();

                Set<String> alive = new LinkedHashSet<>();
                for (Backend.RemoteItem it : data) {
                    if (selected.contains(it.id)) alive.add(it.id);
                }
                selected.clear();
                selected.addAll(alive);
                adapter.notifyDataSetChanged();
                refreshCountText();
                if (trashCount != null && st != null) {
                    trashCount.setText(st.trashed + " 件");
                }
                emptyView.setVisibility(data.isEmpty() ? View.VISIBLE : View.GONE);
                updateSelectionUi();
            });
        });
    }

    private void refreshCountText() {
        if (countText == null) return;
        countText.setText("共 " + data.size() + " 张"
                + (shared.isEmpty() ? "" : " · 家人分享 " + shared.size()));
    }

    private boolean canDelete(Backend.RemoteItem it) {
        if (it == null) return false;
        if (backend.isAdmin()) return true;
        String self = backend.userId();
        return self != null && !self.isEmpty() && self.equals(it.ownerId);
    }

    /** 把「我的相册 + 家人分享」切成 ListView 行（每行最多 COLS 张） */
    private void rebuildRows() {
        rows.clear();
        if (!shared.isEmpty() && !own.isEmpty()) {
            Row my = new Row();
            my.header = true;
            my.title = "我的相册 · " + own.size() + " 张";
            rows.add(my);
        }
        addPhotoRows(own);
        if (!shared.isEmpty()) {
            Row family = new Row();
            family.header = true;
            family.title = "家人分享 · " + shared.size() + " 张";
            rows.add(family);
            addPhotoRows(shared);
        }
    }

    private void addPhotoRows(List<Backend.RemoteItem> src) {
        for (int i = 0; i < src.size(); i += COLS) {
            Row row = new Row();
            row.items.addAll(src.subList(i, Math.min(i + COLS, src.size())));
            rows.add(row);
        }
    }

    /** 上传：从系统相册选照片/视频，走与设置页同一套 UploadFlow */
    private void openUploadPicker() {
        try {
            if (ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(this)) {
                uploadLauncher.launch(new PickVisualMediaRequest.Builder()
                        .setMediaType(ActivityResultContracts.PickVisualMedia.ImageAndVideo.INSTANCE)
                        .build());
            } else {
                // 老系统没有 PickVisualMedia：退回系统文件选择器（仍支持多选）。
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                uploadFallbackLauncher.launch(i);
            }
        } catch (Throwable t) {
            toast("打不开相册");
        }
    }

    // ---------------- 同步（下载全部照片和视频到本地） ----------------

    private void startSync() {
        if (syncing) {
            toast("正在同步，请稍候…");
            return;
        }
        if (Build.VERSION.SDK_INT < 29
                && ContextCompat.checkSelfPermission(this,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            writePermLauncher.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE);
            return;
        }
        syncAll();
    }

    /**
     * 同步：拉取云端列表，把每一条的照片、视频全部下载到本地，
     * 并写入系统相册（Pictures/AR相册、Movies/AR相册），相册 App 里可直接看到。
     * 已下载过的条目跳过，避免重复占空间。
     */
    private void syncAll() {
        syncing = true;
        lastSyncError = "";
        itemProgress.clear();
        downloading.clear();
        lastTick.clear();
        progress.setIndeterminate(false);
        progress.setMax(100);
        progress.setProgress(0);
        progress.setVisibility(View.VISIBLE);
        countText.setText("同步 0/…");
        if (syncBtn != null) {
            syncBtn.setText("同步中…");
            syncBtn.setAlpha(0.6f);
        }
        adapter.notifyDataSetChanged();

        pool.execute(() -> {
            List<Backend.RemoteItem> items;
            try {
                items = backend.items();
            } catch (Throwable t) {
                postIfAlive(() -> {
                    syncing = false;
                    itemProgress.clear();
                    downloading.clear();
                    if (syncBtn != null) {
                        syncBtn.setText("同步");
                        syncBtn.setAlpha(1f);
                    }
                    adapter.notifyDataSetChanged();
                    progress.setVisibility(View.GONE);
                    toast("获取云端列表失败");
                });
                return;
            }
            if (items == null) items = Collections.emptyList();
            final int total = items.size();
            int fail = 0;
            final SharedPreferences sp = getSharedPreferences("artrack", MODE_PRIVATE);

            int photos = 0, videos = 0;
            for (Backend.RemoteItem it : items) {
                if (it == null) continue;
                if (it.imageName != null && !it.imageName.isEmpty()) photos++;
                if (it.videoReady()) videos++;
            }

            // 照片清单没变且上次同步成功：直接秒完成，后台再补缺文件/相册副本。
            // 这是“同步完成后再点同步”必须秒回的关键兜底，不依赖逐文件 stat。
            final String sig = photoSignature(items);
            if (sig.length() > 0 && sig.equals(sp.getString(KEY_SYNC_SIG, ""))) {
                final List<Backend.RemoteItem> snapshot = items;
                final int p = photos, v = videos;
                postIfAlive(() -> {
                    finishSyncUi(total, p, v, 0, null, true);
                    repairInBackground(snapshot, sig);
                });
                return;
            }

            // 快速判定只看照片：视频改为「点播放时按需下载」。
            // 之前把视频也算进同步，只要有 1 段转码/网络失败，每次点同步都会重跑，
            // 看起来就是“同步永远做不完”。相册里的 gs_ 标记只影响后台补存，也不参与判定。
            boolean upToDate = total > 0;
            for (Backend.RemoteItem it : items) {
                if (it == null) continue;
                if (it.imageName != null && !it.imageName.isEmpty()) {
                    File f = ensureImageFile(it);
                    if (!f.exists() || f.length() == 0) upToDate = false;
                }
                if (it.videoReady() && !hasServerVideo(it)) upToDate = false;
            }
            if (upToDate) {
                final List<Backend.RemoteItem> snapshot = items;
                TargetSync.Result tr = null;
                if (syncing) {
                    postIfAlive(() -> countText.setText("检查目标库…"));
                    tr = TargetSync.sync(this, backend, TargetStore.get(this), albumDir(), null);
                }
                if (syncing && sig.length() > 0) {
                    sp.edit().putString(KEY_SYNC_SIG, sig).apply();
                }
                final TargetSync.Result tsr = tr;
                final int p = photos, v = videos;
                postIfAlive(() -> {
                    finishSyncUi(total, p, v, 0, tsr, true);
                    // 文件齐了就算同步完成；系统相册缺的副本在后台静默补，不再占同步进度
                    repairInBackground(snapshot, sig);
                });
                return;
            }

            // 只把「缺文件」的条目放进本轮，已成功的照片/视频不再重复处理
            final List<Backend.RemoteItem> pending = new ArrayList<>();
            for (Backend.RemoteItem it : items) {
                if (it == null) continue;
                boolean need = false;
                if (it.imageName != null && !it.imageName.isEmpty()) {
                    File f = ensureImageFile(it);
                    if (!f.exists() || f.length() == 0) need = true;
                }
                if (it.videoReady() && !hasServerVideo(it)) need = true;
                if (need) pending.add(it);
            }
            final int work = pending.size();
            for (int i = 0; i < work; i++) {
                if (!syncing) break;
                final Backend.RemoteItem it = pending.get(i);
                final int idx = i;
                postIfAlive(() -> {
                    int pct = work == 0 ? 0 : idx * 100 / work;
                    countText.setText("同步 " + (idx + 1) + "/" + work + " · " + pct + "%");
                    progress.setProgress(pct);
                });

                // 照片
                if (it.imageName != null && !it.imageName.isEmpty()) {
                    File f = new File(albumDir(), "b_" + it.id + ".jpg");
                    boolean got = f.exists() && f.length() > 0;
                    if (!got) {
                        beginItem(it.id);
                        try {
                            got = backend.downloadFresh("/f/" + it.imageName, f,
                                    (done, len) -> tickItem(it.id, done, len)) > 0;
                        } finally {
                            endItem(it.id);
                        }
                        if (!got && lastSyncError.isEmpty()) {
                            lastSyncError = it.displayName() + " "
                                    + (backend.lastDownloadError.isEmpty()
                                    ? "下载失败" : backend.lastDownloadError);
                            Trace.log("Sync", lastSyncError);
                        }
                    }
                    if (got) {
                        if (!sp.getBoolean("gs_" + it.id, false)) {
                            if (saveToGallery(f, false, "AR_" + it.id + ".jpg") != null) {
                                sp.edit().putBoolean("gs_" + it.id, true).apply();
                            }
                        }
                    } else {
                        fail++;
                    }
                }

                // 视频：只取转码完成（status=ready）的 H.264 版本，转码中的下轮同步再补。
                // 文件已存在就跳过；失败只计入失败数，下次同步只补缺失/失败项。
                if (it.videoReady()) {
                    File v = hasServerVideo(it) ? videoFile(it.id) : null;
                    if (v == null) {
                        beginItem(it.id);
                        try {
                            v = ensureServerVideo(it,
                                    (done, len) -> tickItem(it.id, done, len));
                        } finally {
                            endItem(it.id);
                        }
                    }
                    if (v != null) {
                        if (!sp.getBoolean("gv_" + it.id, false)) {
                            if (saveToGallery(v, true, "AR_" + it.id + ".mp4") != null) {
                                sp.edit().putBoolean("gv_" + it.id, true).apply();
                            }
                        }
                    } else {
                        fail++;
                        if (lastSyncError.isEmpty()) {
                            lastSyncError = it.displayName() + " 的视频下载/转码失败";
                            Trace.log("Sync", lastSyncError);
                        }
                    }
                }
            }

            // 照片、视频下完后，把云端素材补进本地目标库（识别用），否则目标库永远为 0
            TargetSync.Result tr = null;
            if (syncing) {
                postIfAlive(() -> countText.setText("同步目标库…"));
                tr = TargetSync.sync(this, backend, TargetStore.get(this), albumDir(), (done, all) ->
                        postIfAlive(() -> countText.setText("同步目标库 " + done + "/" + all)));
            }

            if (fail == 0 && syncing && sig.length() > 0) {
                sp.edit().putString(KEY_SYNC_SIG, sig).apply();
            }
            final int p = photos, v = videos, bad = fail;
            final TargetSync.Result tsr = tr;
            postIfAlive(() -> finishSyncUi(total, p, v, bad, tsr, false));
        });
    }

    /**
     * 后台兜底：补缺失照片、补系统相册副本、补目标库。全在后台，不阻塞同步 UI；
     * 若仍有照片补不回来，清掉签名，下次点同步会正常重试并提示失败。
     */
    private void repairInBackground(final List<Backend.RemoteItem> items, final String sig) {
        if (items == null || items.isEmpty() || !repairing.compareAndSet(false, true)) return;
        pool.execute(() -> {
            try {
            final SharedPreferences sp = getSharedPreferences("artrack", MODE_PRIVATE);
            boolean missing = false;
            for (Backend.RemoteItem it : items) {
                if (it == null) continue;
                if (it.imageName != null && !it.imageName.isEmpty()) {
                    File f = ensureImageFile(it);
                    if (!f.exists() || f.length() == 0) {
                        if (backend.downloadFresh("/f/" + it.imageName, f) <= 0) missing = true;
                    }
                    if (f.exists() && f.length() > 0
                            && !sp.getBoolean("gs_" + it.id, false)
                            && saveToGallery(f, false, "AR_" + it.id + ".jpg") != null) {
                        sp.edit().putBoolean("gs_" + it.id, true).apply();
                    }
                }
                if (it.videoReady()) {
                    File v = hasServerVideo(it) ? videoFile(it.id) : ensureServerVideo(it, null);
                    if (v == null) missing = true;
                    if (v != null && v.exists() && v.length() > 0
                            && !sp.getBoolean("gv_" + it.id, false)
                            && saveToGallery(v, true, "AR_" + it.id + ".mp4") != null) {
                        sp.edit().putBoolean("gv_" + it.id, true).apply();
                    }
                }
            }
            TargetSync.sync(this, backend, TargetStore.get(this), albumDir(), null);
            if (missing && sig != null) {
                sp.edit().remove(KEY_SYNC_SIG).apply();
            }
            } catch (Throwable t) {
                Log.w(TAG, "repair failed", t);
            } finally {
                repairing.set(false);
            }
        });
    }

    /**
     * 同步清单签名：照片 id/文件名 + 视频文件名/状态。
     * 照片新增/替换、视频从 processing 变 ready 都会让签名变化，触发下一次真实同步。
     */
    private static String photoSignature(List<Backend.RemoteItem> items) {
        StringBuilder sb = new StringBuilder();
        for (Backend.RemoteItem it : items) {
            if (it == null || it.imageName == null || it.imageName.isEmpty()) continue;
            sb.append(it.id).append(':').append(it.imageName)
              .append(':').append(it.videoName == null ? "" : it.videoName)
              .append(':').append(it.status == null ? "" : it.status)
              .append(';');
        }
        return sb.length() == 0 ? "" : Integer.toHexString(sb.toString().hashCode()) + ":" + sb.length();
    }

    /** 同步收尾：统一清状态、恢复按钮、提示结果 */
    private void finishSyncUi(int total, int photos, int videos, int failed,
                              TargetSync.Result tsr, boolean upToDate) {
        syncing = false;
        itemProgress.clear();
        downloading.clear();
        lastTick.clear();
        // 同步在后台线程跑，用户可能已经退出云端相册；此时不能再弹 Dialog/Toast，
        // 否则 WindowManager 会抛 BadTokenException（HONOR 上直接崩溃）。
        if (isFinishing() || isDestroyed()) return;
        if (syncBtn != null) {
            syncBtn.setText("同步");
            syncBtn.setAlpha(1f);
        }
        progress.setProgress(100);
        progress.setVisibility(View.GONE);
        refreshCountText();
        String msg = upToDate
                ? "已是最新：照片 " + photos + " 张，视频 " + videos + " 个"
                : "同步完成：照片 " + photos + " 张，视频 " + videos + " 个";
        if (tsr != null && (tsr.added > 0 || tsr.videos > 0
                || (!upToDate && tsr.skipped > 0))) {
            msg += "，" + tsr.summary();
        }
        if (failed > 0) {
            msg += "，失败 " + failed + " 项（可再点一次同步续传）";
            if (lastSyncError != null && !lastSyncError.isEmpty()) {
                msg += "：" + lastSyncError;
            }
        }
        if (failed > 0) {
            Trace.log("Sync", msg);
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        load();
    }

    /** 把本地文件写入系统相册；成功返回 uri 字符串，失败返回 null */
    private String saveToGallery(File src, boolean video, String displayName) {
        InputStream in = null;
        OutputStream out = null;
        Uri uri = null;
        boolean pending = false;
        try {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, video ? "video/mp4" : "image/jpeg");
            Uri collection;
            if (Build.VERSION.SDK_INT >= 29) {
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH,
                        (video ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_PICTURES)
                                + "/AR相册");
                cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
                pending = true;
                collection = video
                        ? MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                        : MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            } else {
                collection = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                        : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            }
            uri = getContentResolver().insert(collection, cv);
            if (uri == null) return null;
            in = new FileInputStream(src);
            out = getContentResolver().openOutputStream(uri);
            if (out == null) {
                getContentResolver().delete(uri, null, null);
                uri = null;
                return null;
            }
            byte[] buf = new byte[128 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
            if (pending) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                getContentResolver().update(uri, done, null, null);
            }
            return uri.toString();
        } catch (Throwable t) {
            if (uri != null) {
                try { getContentResolver().delete(uri, null, null); } catch (Throwable ignore) { }
            }
            Log.w(TAG, "save to gallery failed " + displayName, t);
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignore) { }
            try { if (out != null) out.close(); } catch (Throwable ignore) { }
        }
    }

    // ---------------- 批量删除 / 打印 ----------------

    private void deleteSelected() {
        final List<Backend.RemoteItem> picked = selectedItems();
        if (picked.isEmpty()) {
            toast("先选几张照片");
            return;
        }
        final List<Backend.RemoteItem> targets = new ArrayList<>();
        int skipped = 0;
        for (Backend.RemoteItem it : picked) {
            if (canDelete(it)) targets.add(it);
            else skipped++;
        }
        if (targets.isEmpty()) {
            toast("家人分享的作品只能由作者删除");
            return;
        }
        if (skipped > 0) toast("已跳过 " + skipped + " 条家人分享的作品（仅作者可删）");
        Dialogs.message(this, "移至回收站",
                "选中的 " + targets.size() + " 条记录将移入回收站，可在「回收站」中恢复；"
                        + "本地已下载的副本不受影响。",
                "移至回收站", "取消", d -> {
                    d.dismiss();
                    runBatchDelete(targets);
                });
    }

    private void runBatchDelete(List<Backend.RemoteItem> targets) {
        progress.setVisibility(View.VISIBLE);
        pool.execute(() -> {
            int ok = 0;
            String firstErr = null;
            TargetStore ts = TargetStore.get(this);
            for (Backend.RemoteItem it : targets) {
                String err = backend.deleteItem(it.id);
                if (err == null) {
                    ok++;
                    ts.removeByRemote(it.id);
                } else if (firstErr == null) {
                    firstErr = err;
                }
            }
            final int okN = ok;
            final String e = firstErr;
            postIfAlive(() -> {
                progress.setVisibility(View.GONE);
                int fail = targets.size() - okN;
                toast("已移入回收站 " + okN + " 条" + (fail > 0
                        ? "，失败 " + fail + (e != null ? "（" + e + "）" : "") : ""));
                selected.clear();
                load();
            });
        });
    }

    private void printSelected() {
        final List<Backend.RemoteItem> targets = selectedItems();
        if (targets.isEmpty()) {
            toast("先选几张照片");
            return;
        }
        EditText note = Dialogs.input(this, "备注，如尺寸 / 张数（可留空）", "", false);
        Dialogs.content(this, "申请打印 " + targets.size() + " 张", note, "提交申请", "取消", d -> {
            d.dismiss();
            runBatchPrint(targets, note.getText().toString().trim());
        });
    }

    private void runBatchPrint(List<Backend.RemoteItem> targets, String note) {
        progress.setVisibility(View.VISIBLE);
        pool.execute(() -> {
            int ok = 0;
            String firstErr = null;
            for (Backend.RemoteItem it : targets) {
                String err = backend.requestPrint(it.id, note);
                if (err == null) ok++;
                else if (firstErr == null) firstErr = err;
            }
            final int okN = ok;
            final String e = firstErr;
            postIfAlive(() -> {
                progress.setVisibility(View.GONE);
                int fail = targets.size() - okN;
                toast("已提交 " + okN + " 张" + (fail > 0
                        ? "，失败 " + fail + (e != null ? "（" + e + "）" : "") : ""));
            });
        });
    }

    // ---------------- 单条详情（点击） ----------------

    private void showDetail(Backend.RemoteItem it) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setBackgroundColor(ModeKit.dark(this)
                ? Color.parseColor("#111318") : Color.parseColor("#EDEFF3"));
        box.addView(iv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(240)));

        TextView info = new TextView(this);
        info.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        info.setTextColor(ModeKit.sub(this));
        info.setPadding(0, dp(8), 0, 0);
        info.setText(detailCaption(it));
        box.addView(info);

        Bitmap cached = bigs.get(it.id);
        if (cached != null) {
            iv.setImageBitmap(cached);
        } else {
            info.append("\n正在加载图片…");
            pool.execute(() -> {
                File f = new File(albumDir(), "b_" + it.id + ".jpg");
                if (!f.exists() || f.length() == 0) {
                    if (backend.download("/f/" + it.imageName, f) <= 0) {
                        postIfAlive(() -> info.setText(it.displayName() + "\n图片加载失败"));
                        return;
                    }
                }
                // 详情大图按屏幕长边采样，原图动辄 4000px 直接解码会 OOM
                final Bitmap bmp = ImageKit.decodeSampledOriented(f, 1600);
                postIfAlive(() -> {
                    if (bmp != null) {
                        bigs.put(it.id, bmp);
                        iv.setImageBitmap(bmp);
                        info.setText(detailCaption(it));
                    }
                });
            });
        }

        final boolean canDel = canDelete(it);
        final String[] acts;
        if (it.hasVideo()) {
            // 视频作品：重命名 / 播放 / 更改视频 / 打印 / 回收站
            acts = canDel
                    ? new String[]{"重命名", "播放视频", "更改视频", "申请打印这一张", "移至回收站"}
                    : new String[]{"重命名", "播放视频", "更改视频", "申请打印这一张"};
        } else {
            // 没有视频时不再隐藏这个位置：改成「上传视频」，把视频挂到这条作品上
            acts = canDel
                    ? new String[]{"重命名", "上传视频", "申请打印这一张", "移至回收站"}
                    : new String[]{"重命名", "上传视频", "申请打印这一张"};
        }

        Dialogs.items(this, "照片详情", box, acts, (d, which) -> {
            if (which == 0) {
                renameOne(it);
            } else if (it.hasVideo()) {
                if (which == 1) playVideo(it);
                else if (which == 2) pickVideoFor(it);
                else if (canDel && which == acts.length - 1) confirmDeleteOne(it);
                else printSelectedOne(it);
            } else {
                if (which == 1) pickVideoFor(it);
                else if (canDel && which == acts.length - 1) confirmDeleteOne(it);
                else printSelectedOne(it);
            }
        });
    }

    /** 作品详情里的重命名：改的是服务端 items.title，Web 端刷新后看到同一个名字 */
    private void renameOne(Backend.RemoteItem it) {
        EditText input = Dialogs.input(this, "新的作品名称", it.displayName(), false);
        Dialogs.content(this, "重命名作品", input, "保存", "取消", d -> {
            d.dismiss();
            final String name = input.getText().toString().trim();
            if (name.isEmpty()) {
                toast("名称不能为空");
                return;
            }
            if (name.codePointCount(0, name.length()) > 120) {
                toast("名称最多 120 字");
                return;
            }
            toast("正在保存…");
            pool.execute(() -> {
                String err = backend.renameItem(it.id, name);
                postIfAlive(() -> {
                    if (err != null) {
                        toast(err);
                        return;
                    }
                    it.title = name;
                    toast("已重命名");
                    load();
                });
            });
        });
    }

    private void printSelectedOne(Backend.RemoteItem it) {
        EditText note = Dialogs.input(this, "备注，如尺寸 / 张数（可留空）", "", false);
        Dialogs.content(this, "申请打印 · " + it.displayName(), note, "提交申请", "取消", d -> {
            d.dismiss();
            final String n = note.getText().toString().trim();
            toast("正在提交…");
            pool.execute(() -> {
                String err = backend.requestPrint(it.id, n);
                postIfAlive(() -> toast(err == null ? "已加入打印队列" : err));
            });
        });
    }

    private void confirmDeleteOne(Backend.RemoteItem it) {
        Dialogs.message(this, "移至回收站",
                "这张照片将移入回收站，可在「回收站」中恢复：\n" + it.displayName(),
                "移至回收站", "取消", d -> {
                    d.dismiss();
                    final List<Backend.RemoteItem> one = new ArrayList<>();
                    one.add(it);
                    runBatchDelete(one);
                });
    }

    private String detailCaption(Backend.RemoteItem it) {
        String name = it.displayName();
        if (!it.hasVideo()) return name + " · 无视频";
        return name + (it.videoReady() ? " · 含视频" : " · 视频转码中");
    }

    /** 无视频 → 上传视频；已有视频 → 更改视频 */
    private void pickVideoFor(Backend.RemoteItem it) {
        pendingVideoItem = it;
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("video/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            videoPickLauncher.launch(Intent.createChooser(intent, "选择视频"));
        } catch (Throwable t) {
            pendingVideoItem = null;
            toast("没有可用的视频相册");
        }
    }

    /** 复制到缓存 → 上传媒体 → 挂到作品；服务端负责转成统一 H.264 */
    private void uploadVideoTo(final Backend.RemoteItem it, final Uri uri) {
        if (backend == null || it == null) return;
        progress.setVisibility(View.VISIBLE);
        toast("正在上传视频…");
        pool.execute(() -> {
            String display = UploadKit.displayName(this, uri);
            File src = UploadKit.copyToCache(this, uri, display);
            if (src == null) {
                postIfAlive(() -> {
                    progress.setVisibility(View.GONE);
                    toast("读取视频失败");
                });
                return;
            }
            String mime = UploadKit.mimeOf(display);
            if (mime == null || !mime.startsWith("video/")) mime = "video/mp4";
            final String err = backend.attachVideo(it.id, src, mime);
            src.delete();
            postIfAlive(() -> {
                progress.setVisibility(View.GONE);
                if (err != null) {
                    toast(err);
                    return;
                }
                toast("视频已上传，服务端转码中");
                load();
            });
        });
    }

    private void playVideo(Backend.RemoteItem it) {
        toast("正在准备视频…");
        pool.execute(() -> {
            File f = ensureServerVideo(it, null);
            if (f == null) {
                postIfAlive(() -> toast("视频下载失败（服务端可能还在转码）"));
                return;
            }
            final File videoFile = f;
            final Intent player = new Intent(this, VideoPlayerActivity.class);
            player.putExtra(VideoPlayerActivity.EXTRA_PATH, videoFile.getAbsolutePath());
            postIfAlive(() -> {
                try {
                    startActivity(player);
                } catch (Throwable t) {
                    Log.w(TAG, "start video activity failed", t);
                    Trace.log("Player", "activity failed " + Log.getStackTraceString(t));
                    try {
                        VideoPlayerOverlay.show(this, videoFile);
                    } catch (Throwable t2) {
                        Log.w(TAG, "overlay video player failed", t2);
                        Trace.log("Player", "overlay failed " + Log.getStackTraceString(t2));
                        toast("视频播放器打开失败：" + t2.getClass().getSimpleName()
                                + (t2.getMessage() == null ? "" : " " + t2.getMessage()));
                    }
                }
            });
        });
    }

    // ---------------- 工具 ----------------

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }

    private float dpF(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private void postIfAlive(Runnable r) {
        main.post(() -> {
            if (destroyed || isFinishing() || isDestroyed()) return;
            r.run();
        });
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        main.removeCallbacksAndMessages(null);
        pool.shutdownNow();
        super.onDestroy();
    }

}
