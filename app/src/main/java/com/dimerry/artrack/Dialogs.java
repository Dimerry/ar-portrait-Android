package com.dimerry.artrack;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 自绘对话框：底色/文字/按钮全部取 ModeKit，跟随设置界面本身的日间/夜间，
 * 避免系统暗色 AlertDialog 里出现「黑底黑字」。
 */
public final class Dialogs {

    public interface OnOk {
        void onOk(Dialog d);
    }

    public interface OnItem {
        void onItem(Dialog d, int index);
    }

    private Dialogs() {
    }

    /** 纯文字提示 */
    public static Dialog message(Activity a, String title, String body,
                                 String okText, String cancelText, OnOk ok) {
        TextView t = new TextView(a);
        t.setText(body == null ? "" : body);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        t.setTextColor(ModeKit.sub(a));
        t.setLineSpacing(dp(a, 3), 1f);
        return content(a, title, t, okText, cancelText, ok);
    }

    /** 标题 + 自定义内容 + 底部按钮 */
    public static Dialog content(Activity a, String title, View body,
                                 final String okText, String cancelText, final OnOk ok) {
        final Dialog d = new Dialog(a);
        LinearLayout card = new LinearLayout(a);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ModeKit.card(a));
        bg.setCornerRadius(dp(a, 20));
        card.setBackground(bg);
        card.setPadding(dp(a, 20), dp(a, 18), dp(a, 20), dp(a, 8));

        if (title != null && !title.isEmpty()) {
            TextView t = new TextView(a);
            t.setText(title);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
            t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            t.setTextColor(ModeKit.text(a));
            card.addView(t);
        }

        if (body != null) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(a, 12);
            ScrollView sv = new ScrollView(a);
            sv.setClipToPadding(false);
            sv.addView(body, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            // 正文太长时给滚动区设上限：底部按钮必须始终留在屏幕里，不能被正文顶出去
            int inner = Math.max(0, dialogWidth(a) - dp(a, 40));
            body.measure(View.MeasureSpec.makeMeasureSpec(inner, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            int limit = maxBodyHeight(a);
            if (body.getMeasuredHeight() > limit) lp.height = limit;
            card.addView(sv, lp);
        }

        LinearLayout actions = new LinearLayout(a);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        actions.setPadding(0, dp(a, 10), 0, 0);

        if (cancelText != null && !cancelText.isEmpty()) {
            TextView cancel = button(a, cancelText, ModeKit.sub(a));
            cancel.setOnClickListener(v -> d.dismiss());
            actions.addView(cancel);
        }
        if (okText != null && !okText.isEmpty()) {
            TextView okBtn = button(a, okText, ModeKit.accent(a));
            okBtn.setOnClickListener(v -> {
                if (ok != null) ok.onOk(d);
                else d.dismiss();
            });
            actions.addView(okBtn);
        }
        card.addView(actions, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        show(a, d, card);
        return d;
    }

    /** 标题 + 可选预览内容 + 纵向操作项 */
    public static Dialog items(Activity a, String title, View header,
                               final String[] items, final OnItem cb) {
        final Dialog d = new Dialog(a);
        LinearLayout card = new LinearLayout(a);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ModeKit.card(a));
        bg.setCornerRadius(dp(a, 20));
        card.setBackground(bg);
        card.setPadding(dp(a, 16), dp(a, 16), dp(a, 16), dp(a, 8));

        if (title != null && !title.isEmpty()) {
            TextView t = new TextView(a);
            t.setText(title);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
            t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            t.setTextColor(ModeKit.text(a));
            t.setPadding(dp(a, 4), 0, dp(a, 4), dp(a, 10));
            card.addView(t);
        }
        if (header != null) {
            card.addView(header, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            View sp = new View(a);
            sp.setBackgroundColor(ModeKit.line(a));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(a, 0.7f)));
            slp.topMargin = dp(a, 10);
            card.addView(sp, slp);
        }

        for (int i = 0; i < items.length; i++) {
            final int idx = i;
            TextView row = new TextView(a);
            row.setText(items[i]);
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
            row.setTextColor(i == items.length - 1 ? ModeKit.danger(a) : ModeKit.text(a));
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(a, 6), dp(a, 15), dp(a, 6), dp(a, 15));
            TypedValue tv = new TypedValue();
            if (a.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
                row.setBackgroundResource(tv.resourceId);
            }
            row.setOnClickListener(v -> {
                d.dismiss();
                if (cb != null) cb.onItem(d, idx);
            });
            card.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        TextView cancel = button(a, "取消", ModeKit.sub(a));
        cancel.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        cancel.setOnClickListener(v -> d.dismiss());
        card.addView(cancel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        show(a, d, card);
        return d;
    }

    /** 输入框：配色跟随设置界面 */
    public static EditText input(Activity a, String hint, String value, boolean password) {
        EditText e = new EditText(a);
        e.setHint(hint);
        e.setText(value == null ? "" : value);
        e.setSingleLine(true);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        e.setTextColor(ModeKit.text(a));
        e.setHintTextColor(ModeKit.sub(a));
        if (password) {
            e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        e.setPadding(dp(a, 4), dp(a, 8), dp(a, 4), dp(a, 8));
        return e;
    }

    private static TextView button(Activity a, String text, int color) {
        TextView t = new TextView(a);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(a, 14), dp(a, 10), dp(a, 6), dp(a, 10));
        TypedValue tv = new TypedValue();
        if (a.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)) {
            t.setBackgroundResource(tv.resourceId);
        }
        return t;
    }

    private static final String TAG = "Dialogs";

    private static void show(Activity a, Dialog d, View card) {
        if (a == null || a.isFinishing() || a.isDestroyed()) return;
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setContentView(card);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setDimAmount(0.45f);
            int width = dialogWidth(a);
            w.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        try {
            d.show();
        } catch (WindowManager.BadTokenException e) {
            // Activity 已经退出/窗口失效，后台回调晚到时不再让应用崩溃
            Log.w(TAG, "dialog show failed", e);
        }
    }

    /** 对话框宽度：88% 屏宽，最多 420dp */
    private static int dialogWidth(Activity a) {
        int w = (int) (a.getResources().getDisplayMetrics().widthPixels * 0.88f);
        return Math.min(w, dp(a, 420));
    }

    /** 正文滚动区最大高度：给标题和按钮留出位置，保证按钮始终可见 */
    private static int maxBodyHeight(Activity a) {
        int h = a.getResources().getDisplayMetrics().heightPixels;
        int byRatio = (int) (h * 0.55f);
        int byRoom = h - dp(a, 190); // 标题 + 按钮 + 卡片内边距 + 状态栏
        return Math.max(dp(a, 96), Math.min(byRatio, byRoom));
    }

    private static int dp(Activity a, float v) {
        return Math.round(UiKit.dp(a, v));
    }
}
