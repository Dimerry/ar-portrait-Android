package com.dimerry.artrack;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 云端回收站：列表展示软删除作品，可单条恢复或清空。
 *
 * <p>对应后端 /api/v1/items?trash=1、/api/v1/items/{id}/restore、
 * /api/v1/items/trash/empty。
 */
public class TrashActivity extends ComponentActivity {

    private static final String TAG = "Trash";

    private Backend backend;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private volatile boolean targetSyncQueued = false;
    private final List<Backend.RemoteItem> data = new ArrayList<>();
    private final LruCache<String, Bitmap> thumbs = new LruCache<String, Bitmap>(8 * 1024) {
        @Override
        protected int sizeOf(String k, Bitmap b) {
            return Math.max(1, b.getByteCount() / 1024);
        }
    };

    private ListView list;
    private TrashAdapter adapter;
    private TextView countText, emptyBtn, emptyView;
    private ProgressBar progress;
    private boolean busy = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ModeKit.applyBars(this);
        backend = new Backend(this);
        setContentView(buildUi());
        if (!backend.loggedIn()) {
            toast("请先在设置里登录后端");
            finish();
            return;
        }
        load();
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ModeKit.bg(this));

        LinearLayout header = new LinearLayout(this);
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
        title.setText("回收站");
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
        clp.rightMargin = dp(10);
        header.addView(countText, clp);

        emptyBtn = new TextView(this);
        emptyBtn.setText("清空回收站");
        emptyBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        emptyBtn.setTextColor(ModeKit.danger(this));
        emptyBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        emptyBtn.setOnClickListener(v -> confirmEmpty());
        header.addView(emptyBtn);
        root.addView(header);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setVisibility(View.GONE);
        root.addView(progress, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));

        FrameLayout mid = new FrameLayout(this);
        list = new ListView(this);
        list.setPadding(dp(10), dp(4), dp(10), dp(4));
        list.setClipToPadding(false);
        list.setDivider(new ColorDrawable(Color.TRANSPARENT));
        list.setDividerHeight(dp(8));
        list.setVerticalScrollBarEnabled(false);
        adapter = new TrashAdapter();
        list.setAdapter(adapter);
        mid.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        emptyView = new TextView(this);
        emptyView.setText("回收站是空的");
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

        TextView hint = new TextView(this);
        hint.setText("清空回收站会永久删除照片和视频，无法恢复；删除的作品可先点「恢复」找回。");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        hint.setTextColor(ModeKit.sub(this));
        hint.setPadding(dp(16), dp(8), dp(16), dp(10));
        root.addView(hint);

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(0, bars.top, 0, 0);
            hint.setPadding(dp(16), dp(8), dp(16), bars.bottom + dp(10));
            return insets;
        });
        return root;
    }

    private void load() {
        if (busy) return;
        busy = true;
        progress.setVisibility(View.VISIBLE);
        emptyBtn.setAlpha(0.4f);
        pool.execute(() -> {
            List<Backend.RemoteItem> items = null;
            String err = null;
            try {
                items = backend.trashItems();
            } catch (Throwable t) {
                err = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            }
            final List<Backend.RemoteItem> res = items;
            final String e = err;
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                busy = false;
                progress.setVisibility(View.GONE);
                emptyBtn.setAlpha(1f);
                if (e != null) {
                    toast(e);
                    return;
                }
                data.clear();
                if (res != null) {
                    String self = backend.userId();
                    boolean admin = backend.isAdmin();
                    for (Backend.RemoteItem it : res) {
                        if (it == null) continue;
                        // 非管理员只看自己的回收站；服务端 stats 也是这个口径
                        if (!admin && (self == null || !self.equals(it.ownerId))) continue;
                        data.add(it);
                    }
                }
                adapter.notifyDataSetChanged();
                countText.setText(data.size() + " 件");
                emptyView.setVisibility(data.isEmpty() ? View.VISIBLE : View.GONE);
            });
        });
    }

    private void confirmRestore(final Backend.RemoteItem it) {
        if (busy) return;
        Dialogs.message(this, "恢复作品",
                "把这条作品从回收站恢复？恢复后会重新出现在云端相册。",
                "恢复", "取消", d -> {
                    d.dismiss();
                    restore(it);
                });
    }

    private void restore(final Backend.RemoteItem it) {
        busy = true;
        progress.setVisibility(View.VISIBLE);
        pool.execute(() -> {
            final String err = backend.restoreItem(it.id);
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                busy = false;
                progress.setVisibility(View.GONE);
                if (err != null) {
                    toast(err);
                    return;
                }
                toast("已恢复，正在补回目标库…");
                load();
                // 恢复后异步把作品补回本地目标库，避免「已恢复但认不出来」。
                // 连续恢复时只排一次，不能每次都起裸线程并发全库同步。
                if (!targetSyncQueued) {
                    targetSyncQueued = true;
                    pool.execute(() -> {
                        try {
                            TargetSync.sync(getApplicationContext(), backend,
                                    TargetStore.get(getApplicationContext()), null);
                        } catch (Throwable t) {
                            Log.w(TAG, "target sync after restore failed", t);
                        } finally {
                            targetSyncQueued = false;
                        }
                    });
                }
            });
        });
    }

    private void confirmEmpty() {
        if (busy) return;
        if (data.isEmpty()) {
            toast("回收站已经是空的");
            return;
        }
        Dialogs.message(this, "清空回收站",
                "将永久删除回收站中的 " + data.size() + " 件作品及照片/视频文件，无法恢复。",
                "清空", "取消", d -> {
                    d.dismiss();
                    emptyTrash();
                });
    }

    private void emptyTrash() {
        busy = true;
        progress.setVisibility(View.VISIBLE);
        pool.execute(() -> {
            final String err = backend.emptyTrash();
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                busy = false;
                progress.setVisibility(View.GONE);
                if (err != null) {
                    toast(err);
                    return;
                }
                toast("回收站已清空");
                load();
            });
        });
    }

    private class TrashAdapter extends BaseAdapter {
        @Override public int getCount() { return data.size(); }
        @Override public Object getItem(int i) { return data.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override
        public View getView(int i, View convert, ViewGroup parent) {
            LinearLayout row;
            ImageView iv;
            TextView title, meta, restore;
            if (convert == null) {
                row = new LinearLayout(TrashActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(12), dp(10), dp(10), dp(10));
                row.setBackground(ModeKit.cardBg(TrashActivity.this, 14));

                iv = new ImageView(TrashActivity.this);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setBackgroundColor(ModeKit.dark(TrashActivity.this)
                        ? Color.parseColor("#1A1D23") : Color.parseColor("#E7EAEF"));
                row.addView(iv, new LinearLayout.LayoutParams(dp(64), dp(64)));

                LinearLayout info = new LinearLayout(TrashActivity.this);
                info.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                ilp.leftMargin = dp(12);
                row.addView(info, ilp);

                title = new TextView(TrashActivity.this);
                title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
                title.setTextColor(ModeKit.text(TrashActivity.this));
                title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                title.setSingleLine(true);
                title.setEllipsize(android.text.TextUtils.TruncateAt.END);
                info.addView(title);

                meta = new TextView(TrashActivity.this);
                meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                meta.setTextColor(ModeKit.sub(TrashActivity.this));
                meta.setSingleLine(true);
                LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                mlp.topMargin = dp(5);
                info.addView(meta, mlp);

                restore = new TextView(TrashActivity.this);
                restore.setText("恢复");
                restore.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                restore.setTextColor(ModeKit.accent(TrashActivity.this));
                restore.setPadding(dp(10), dp(7), dp(6), dp(7));
                row.addView(restore);

                row.setTag(new Object[]{iv, title, meta, restore});
            } else {
                row = (LinearLayout) convert;
                Object[] tags = (Object[]) row.getTag();
                iv = (ImageView) tags[0];
                title = (TextView) tags[1];
                meta = (TextView) tags[2];
                restore = (TextView) tags[3];
            }
            Backend.RemoteItem it = data.get(i);
            iv.setTag(it.id);
            Bitmap bmp = thumbs.get(it.id);
            if (bmp != null) {
                iv.setImageBitmap(bmp);
            } else {
                iv.setImageDrawable(null);
                loadThumb(it, iv);
            }
            title.setText(it.title == null || it.title.isEmpty()
                    ? "作品 " + it.id.substring(0, Math.min(8, it.id.length())) : it.title);
            meta.setText("删除于 " + fmtDate(it.deletedAt)
                    + " · " + fmtSize(it.sizeBytes));
            restore.setOnClickListener(v -> confirmRestore(it));
            row.setOnClickListener(v -> confirmRestore(it));
            return row;
        }
    }

    private void loadThumb(final Backend.RemoteItem it, final ImageView iv) {
        if (it.imageName == null || it.imageName.isEmpty()) return;
        final String id = it.id;
        pool.execute(() -> {
            // 用独立前缀：不能把 160px 回收站缩略图写进相册原图缓存 b_<id>.jpg，
            // 否则恢复后云端相册/另存会用 160px 图。
            File f = new File(TargetSync.albumDir(this), "tr_" + id + ".jpg");
            if (!f.exists() || f.length() == 0) {
                if (backend.download("/f/" + it.imageName + "?w=160", f) <= 0) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                    return;
                }
            }
            final Bitmap bmp = ImageKit.decodeSampledOriented(f, 160, true);
            if (bmp == null) return;
            main.post(() -> {
                if (!id.equals(iv.getTag())) {
                    bmp.recycle();
                    return;
                }
                thumbs.put(id, bmp);
                adapter.notifyDataSetChanged();
            });
        });
    }

    private static String fmtDate(String s) {
        if (s == null) return "";
        s = s.trim();
        if (s.length() >= 16 && s.charAt(10) == 'T') {
            return s.substring(0, 10) + " " + s.substring(11, 16);
        }
        return s;
    }

    private static String fmtSize(long b) {
        if (b <= 0) return "0 B";
        double kb = b / 1024.0;
        if (kb < 1024) return String.format(Locale.US, "%.0f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb);
        return String.format(Locale.US, "%.2f GB", mb / 1024.0);
    }

    private int dp(float v) {
        return (int) UiKit.dp(this, v);
    }

    private void toast(String s) {
        if (isFinishing() || isDestroyed()) return;
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        pool.shutdownNow();
    }
}