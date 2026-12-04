package com.dimerry.artrack;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;

/**
 * 滤镜效果示例图：一张程序生成的风景照，给滤镜条当固定缩略图。
 *
 * <p>不用实时预览抽帧是因为每换一次滤镜都要对整幅画面跑一遍 LUT，开销大、
 * 而且画面一动缩略图就闪。固定图可以一次烘焙好、也能横向对比不同滤镜。</p>
 */
public final class FilterSwatch {

    private static Bitmap cache;
    private static int cacheKey;

    private FilterSwatch() {
    }

    public static synchronized Bitmap get(Context ctx, int w, int h) {
        int key = w * 10000 + h;
        if (cache != null && !cache.isRecycled() && cacheKey == key) return cache;
        cache = render(w, h);
        cacheKey = key;
        return cache;
    }

    private static Bitmap render(int w, int h) {
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        float horizon = h * 0.52f;

        // 天空：上深下暖
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, 0, horizon,
                new int[]{Color.parseColor("#2A4A72"), Color.parseColor("#7C9BB8"),
                        Color.parseColor("#F0B98A")},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, horizon, p);

        // 落日
        float sx = w * 0.68f, sy = horizon * 0.82f, sr = h * 0.16f;
        p.setShader(new RadialGradient(sx, sy, sr,
                new int[]{Color.parseColor("#FFF2C4"), Color.parseColor("#FFC98A00")},
                new float[]{0f, 1f}, Shader.TileMode.CLAMP));
        c.drawCircle(sx, sy, sr, p);

        // 远山（三层，越近越深）
        drawRidge(c, w, horizon, h * 0.16f, Color.parseColor("#8FA3B8"), 0.0f);
        drawRidge(c, w, horizon, h * 0.11f, Color.parseColor("#5B6E85"), 0.35f);
        drawRidge(c, w, horizon, h * 0.07f, Color.parseColor("#33445A"), 0.7f);

        // 水面
        p.setShader(new LinearGradient(0, horizon, 0, h,
                new int[]{Color.parseColor("#3E5871"), Color.parseColor("#1D2A3A")},
                null, Shader.TileMode.CLAMP));
        c.drawRect(0, horizon, w, h, p);

        // 水面反光：几条横向高光，越靠下越弱
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        for (int i = 0; i < 9; i++) {
            float y = horizon + (h - horizon) * (i + 1) / 10f;
            float half = w * (0.16f - i * 0.011f) * (i % 2 == 0 ? 1f : 0.6f);
            p.setColor(Color.argb((int) (60 - i * 5), 255, 226, 168));
            c.drawRect(sx - half, y, sx + half, y + Math.max(1f, h * 0.006f), p);
        }

        // 前景剪影
        Path fg = new Path();
        fg.moveTo(0, h);
        fg.lineTo(0, h * 0.88f);
        fg.lineTo(w * 0.18f, h * 0.80f);
        fg.lineTo(w * 0.36f, h * 0.90f);
        fg.lineTo(w * 0.55f, h * 0.86f);
        fg.lineTo(w * 0.78f, h * 0.94f);
        fg.lineTo(w, h * 0.90f);
        fg.lineTo(w, h);
        fg.close();
        p.setColor(Color.parseColor("#121A24"));
        c.drawPath(fg, p);

        // 极轻的暗角，让缩略图更聚焦
        p.setShader(new RadialGradient(w / 2f, h / 2f, Math.max(w, h) * 0.62f,
                new int[]{Color.TRANSPARENT, Color.argb(90, 0, 0, 0)},
                new float[]{0.55f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        return bmp;
    }

    private static void drawRidge(Canvas c, int w, float baseY, float amp, int color, float phase) {
        Path path = new Path();
        path.moveTo(0, baseY);
        int steps = 12;
        for (int i = 0; i <= steps; i++) {
            float t = i / (float) steps;
            float x = w * t;
            double y = baseY - amp * (0.35 + 0.65 * Math.abs(Math.sin(t * Math.PI * 1.7 + phase * 3)));
            path.lineTo(x, (float) y);
        }
        path.lineTo(w, baseY);
        path.close();
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        c.drawPath(path, p);
    }
}