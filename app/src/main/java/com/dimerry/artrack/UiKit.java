package com.dimerry.artrack;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;

/** 统一视觉：深色玻璃面板 + 青色强调，避免各控件各写一套背景。 */
public final class UiKit {

    /** 强调色（青） */
    public static final int ACCENT = Color.parseColor("#22D3EE");
    /** 正常追踪（青绿） */
    public static final int OK = Color.parseColor("#4ADE80");
    /** 中等置信（琥珀） */
    public static final int WARN = Color.parseColor("#FBBF24");
    /** 低置信（橙红） */
    public static final int BAD = Color.parseColor("#FB7185");

    private UiKit() {
    }

    public static float dp(Context c, float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics());
    }

    /** 玻璃底：半透明深色 + 极细描边 */
    public static GradientDrawable glass(Context c, float radiusDp) {
        return glass(c, radiusDp, Color.parseColor("#B30B0E14"),
                Color.parseColor("#33FFFFFF"));
    }

    public static GradientDrawable glass(Context c, float radiusDp, int fill, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(fill);
        d.setCornerRadius(dp(c, radiusDp));
        d.setStroke((int) Math.max(1, dp(c, 0.6f)), stroke);
        return d;
    }
}
