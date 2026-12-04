package com.dimerry.artrack;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Window;
import androidx.core.view.WindowInsetsControllerCompat;

import androidx.core.view.WindowCompat;

/**
 * 日间 / 夜间配色：跟随系统 uiMode，不用另一套 theme，避免和相机的纯黑界面互相干扰。
 */
public final class ModeKit {

    private ModeKit() {
    }

    private static final String PREFS = "artrack";
    private static final String KEY_THEME = "theme_mode";

    /** system / light / dark */
    public static String themeMode(Context c) {
        String m = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_THEME, "system");
        return "light".equals(m) || "dark".equals(m) ? m : "system";
    }

    public static void setThemeMode(Context c, String mode) {
        String m = "light".equals(mode) || "dark".equals(mode) ? mode : "system";
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_THEME, m).apply();
    }

    public static String themeModeLabel(Context c) {
        switch (themeMode(c)) {
            case "light": return "白天";
            case "dark": return "夜间";
            default: return "跟随系统";
        }
    }

    public static String nextThemeMode(Context c) {
        switch (themeMode(c)) {
            case "light": return "dark";
            case "dark": return "system";
            default: return "light";
        }
    }

    public static boolean dark(Context c) {
        String m = themeMode(c);
        if ("dark".equals(m)) return true;
        if ("light".equals(m)) return false;
        int mode = c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mode == Configuration.UI_MODE_NIGHT_YES;
    }

    public static int bg(Context c) {
        return dark(c) ? Color.parseColor("#0E1014") : Color.parseColor("#F4F5F7");
    }

    public static int card(Context c) {
        return dark(c) ? Color.parseColor("#171B21") : Color.parseColor("#FFFFFF");
    }

    public static int text(Context c) {
        return dark(c) ? Color.parseColor("#F3F6F9") : Color.parseColor("#14171C");
    }

    public static int sub(Context c) {
        return dark(c) ? Color.parseColor("#98A2B3") : Color.parseColor("#6B7280");
    }

    public static int line(Context c) {
        return dark(c) ? Color.parseColor("#242A34") : Color.parseColor("#E4E7EC");
    }

    public static int accent(Context c) {
        return dark(c) ? Color.parseColor("#22D3EE") : Color.parseColor("#0E7490");
    }

    public static int danger(Context c) {
        return dark(c) ? Color.parseColor("#FB7185") : Color.parseColor("#C81E45");
    }

    /** 系统栏跟随日/夜：状态栏透明 + 图标深浅切换，导航栏取页面底色 */
    public static void applyBars(Activity a) {
        Window w = a.getWindow();
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(bg(a));
        WindowCompat.setDecorFitsSystemWindows(w, false);
        WindowInsetsControllerCompat ctl = WindowCompat.getInsetsController(w, w.getDecorView());
        if (ctl != null) {
            ctl.setAppearanceLightStatusBars(!dark(a));
            ctl.setAppearanceLightNavigationBars(!dark(a));
        }
    }

    public static GradientDrawable cardBg(Context c, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(card(c));
        d.setCornerRadius(UiKit.dp(c, radiusDp));
        return d;
    }

    public static GradientDrawable pill(Context c, boolean selected) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(UiKit.dp(c, 16));
        d.setColor(selected ? accent(c) : (dark(c) ? android.graphics.Color.parseColor("#232A33")
                : android.graphics.Color.parseColor("#EDEFF3")));
        return d;
    }
}
