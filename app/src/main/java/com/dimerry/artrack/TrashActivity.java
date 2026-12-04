package com.dimerry.artrack;

import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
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
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 回收站：照片库里「移至回收站」的照片暂存在这里，可恢复或彻底删除。
 * 条目默认保留 30 天，过期在进入页面时自动清理。
 */
public class TrashActivity extends ComponentActivity {

    private TargetStore store;

    private LinearLayout header;
    private LinearLayout bar;
    private LinearLayout body;
    private GridLayout grid;
    private TextView emptyText;
    private TextView countText;
    private TextView restoreBtn;
    private TextView purgeBtn;

    private final Set<Integer> selected = new HashSet<>();
    private final SimpleDateFormat dayFmt = new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ModeKit.applyBars(this);
        store = TargetStore.get(this);
        store.reload();
        store.purgeExpired();
        setContentView(buildRoot());
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (store == null) return;
        store.reload();
        if (grid != null) refresh();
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
        title.setText("回收站");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setTextColor(ModeKit.text(this));
        header.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView clearAll = new TextView(this);
        clearAll.setText("清空");
        clearAll.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        clearAll.setTextColor(ModeKit.danger(this));
        clearAll.setGravity(Gravity.CENTER_VERTICAL);
        clearAll.setPadding(dp(10), dp(6), dp(10), dp(6));
        clearAll.setOnClickListener(v -> confirmClearAll());
        header.addView(clearAll);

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
        emptyText.setText("回收站是空的\n在照片库选择照片后点「移至回收站」");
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

        bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), dp(10), dp(16), dp(10));

        restoreBtn = new TextView(this);
        restoreBtn.setText("恢复");
        restoreBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        restoreBtn.setTextColor(ModeKit.text(this));
        restoreBtn.setGravity(Gravity.CENTER);
        restoreBtn.setPadding(dp(6), dp(10), dp(6), dp(10));
        restoreBtn.setOnClickListener(v -> doRestore());
        bar.addView(restoreBtn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        purgeBtn = new TextView(this);
        purgeBtn.setText("彻底删除");
        purgeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        purgeBtn.setTextColor(ModeKit.danger(this));
        purgeBtn.setGravity(Gravity.CENTER);
        purgeBtn.setPadding(dp(6), dp(10), dp(6), dp(10));
        purgeBtn.setOnClickListener(v -> confirmPurge());
        bar.addView(purgeBtn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            header.setPadding(dp(8), bars.top + dp(6), dp(8), dp(6));
            body.setPadding(dp(14), dp(6), dp(14), dp(20));
            bar.setPadding(dp(16), dp(10), dp(16), bars.bottom + dp(10));
            return insets;
        });
        return root;
    }

    private void refresh() {
        if (grid == null) return;
        grid.removeAllViews();
        List<TargetStore.TrashItem> list = store.trashItems();
        int n = list.size();
        countText.setText(n == 0 ? "回收站为空" :
                "共 " + n + " 张 · 保留 30 天，超过后将自动清理 · 点按选择");
        emptyText.setVisibility(n == 0 ? View.VISIBLE : View.GONE);
        // 索引已按删除时间倒序，选中集合也用同一顺序
        selected.removeIf(i -> i >= n);

        int cell = Math.round((getResources().getDisplayMetrics().widthPixels
                - UiKit.dp(this, 14 * 2 + 6 * 2)) / 3f);
        for (int i = 0; i < n; i++) {
            grid.addView(buildCell(i, list.get(i), cell));
        }
        updateBar();
    }

    private View buildCell(final int idx, TargetStore.TrashItem it, int size) {
        LinearLayout frame = new LinearLayout(this);
        frame.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ModeKit.card(this));
        bg.setCornerRadius(UiKit.dp(this, 10));
        bg.setStroke(dp(selected.contains(idx) ? 2 : 0),
                selected.contains(idx) ? ModeKit.text(this) : 0);
        frame.setBackground(bg);
        frame.setPadding(dp(2), dp(2), dp(2), dp(2));

        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        Bitmap t = store.trashThumb(idx);
        if (t != null) iv.setImageBitmap(t);
        iv.setAlpha(0.85f);
        frame.addView(iv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, size));

        TextView name = new TextView(this);
        name.setText(it.name == null ? "" : it.name);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        name.setTextColor(ModeKit.sub(this));
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setPadding(dp(4), dp(3), dp(4), 0);
        frame.addView(name, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView when = new TextView(this);
        when.setText(it.deletedAt > 0 ? dayFmt.format(new Date(it.deletedAt)) + " 删除" : "已删除");
        when.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        when.setTextColor(ModeKit.sub(this));
        when.setSingleLine(true);
        when.setPadding(dp(4), 0, dp(4), dp(3));
        frame.addView(when, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
        lp.width = size;
        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        lp.setMargins(dp(3), dp(3), dp(3), dp(3));
        frame.setLayoutParams(lp);

        frame.setOnClickListener(v -> {
            if (!selected.remove(idx)) selected.add(idx);
            refresh();
        });
        return frame;
    }

    private void updateBar() {
        int n = selected.size();
        restoreBtn.setEnabled(n > 0);
        restoreBtn.setText(n > 0 ? "恢复（" + n + "）" : "恢复");
        restoreBtn.setAlpha(n > 0 ? 1f : 0.4f);
        purgeBtn.setEnabled(n > 0);
        purgeBtn.setText(n > 0 ? "彻底删除（" + n + "）" : "彻底删除");
        purgeBtn.setAlpha(n > 0 ? 1f : 0.4f);
    }

    private void doRestore() {
        if (selected.isEmpty()) {
            toast("先点选要恢复的照片");
            return;
        }
        final List<Integer> idxs = new ArrayList<>(selected);
        idxs.sort((a, b) -> b - a);
        int ok = 0;
        for (int i : idxs) {
            if (store.restore(i)) ok++;
        }
        selected.clear();
        toast(ok > 0 ? "已恢复 " + ok + " 张到照片库" : "恢复失败");
        refresh();
    }

    private void confirmPurge() {
        if (selected.isEmpty()) {
            toast("先点选要彻底删除的照片");
            return;
        }
        final List<Integer> idxs = new ArrayList<>(selected);
        Dialogs.message(this, "彻底删除",
                "将永久删除所选 " + idxs.size() + " 张照片，无法恢复。",
                "彻底删除", "取消", (Dialog d) -> {
                    d.dismiss();
                    idxs.sort((a, b) -> b - a);
                    int ok = 0;
                    for (int i : idxs) {
                        if (store.purge(i)) ok++;
                    }
                    selected.clear();
                    toast("已彻底删除 " + ok + " 张");
                    refresh();
                });
    }

    private void confirmClearAll() {
        final int n = store.trashSize();
        if (n == 0) {
            toast("回收站已经是空的");
            return;
        }
        Dialogs.message(this, "清空回收站",
                "将永久删除回收站里的 " + n + " 张照片，无法恢复。",
                "清空", "取消", (Dialog d) -> {
                    d.dismiss();
                    int c = store.purgeAll();
                    selected.clear();
                    toast("已清空 " + c + " 张");
                    refresh();
                });
    }

    private int dp(float v) {
        return Math.round(UiKit.dp(this, v));
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
