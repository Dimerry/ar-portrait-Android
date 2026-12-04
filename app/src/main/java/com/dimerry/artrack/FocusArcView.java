package com.dimerry.artrack;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

/**
 * 专业模式的焦距环：围着快门上半圈的一圈放射短线，沿环拖动调焦。
 *
 * <p>左边 = 近，右边 = 远，拖到最右端 = 自动对焦。手指附近的刻度整体变长，
 * 相邻间距按同一比例均匀放大（不是只撑开某一格）。刻度只用白色，不掺强调色。</p>
 */
public class FocusArcView extends View {

    public interface Listener {
        /** p：0 = 最近，1 = 最远；auto = true 表示交给相机自动对焦 */
        void onFocus(float p, boolean auto);
    }

    private static final int TICKS = 64;
    private static final float START_DEG = 180f;
    private static final float END_DEG = 360f;
    /** 波浪影响的角度范围（度） */
    private static final float WAVE_SIGMA = 16f;
    /** 波浪处相邻刻度的间距放大倍数 */
    private static final float WAVE_SPREAD = 0.85f;

    private final Paint tickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;

    private Listener listener;
    /** 0 = 近（左），1 = 远（右） */
    private float p;
    private boolean auto = true;
    private boolean touching;
    private float touchAngle = END_DEG;

    public FocusArcView(Context ctx) {
        super(ctx);
        density = getResources().getDisplayMetrics().density;
        tickPaint.setStrokeCap(Paint.Cap.ROUND);
        tickPaint.setStyle(Paint.Style.STROKE);
        labelPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        labelPaint.setTextAlign(Paint.Align.CENTER);
        labelPaint.setTextSize(dp(9));
        labelPaint.setColor(Color.argb(220, 255, 255, 255));
    }

    public void setListener(Listener l) {
        listener = l;
    }

    /** 回到自动：指示停到最右端 */
    public void resetToAuto() {
        p = 1f;
        auto = true;
        touching = false;
        touchAngle = END_DEG;
        invalidate();
    }

    private float dp(float v) {
        return v * density;
    }

    /** 刻度带的内半径：贴着快门（快门半径 44dp），所以环能半包住它 */
    private float ringRadius() {
        float bySize = Math.min(getWidth(), getHeight()) / 2f - dp(10);
        return Math.max(dp(48), Math.min(dp(65), bySize));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float cx = w / 2f;
        float cy = h / 2f;
        float r = ringRadius();
        float wave = touching ? touchAngle : START_DEG + (END_DEG - START_DEG) * p;

        for (int i = 0; i < TICKS; i++) {
            float a = START_DEG + (END_DEG - START_DEG) * i / (TICKS - 1f);
            float d = a - wave;
            float waveAmt = (float) Math.exp(-(d * d) / (2f * WAVE_SIGMA * WAVE_SIGMA));

            // 以波心为中心整体放大角度：相邻刻度的间距按同一比例变大
            float a2 = wave + d * (1f + WAVE_SPREAD * waveAmt);
            a2 = Math.max(START_DEG, Math.min(END_DEG, a2));

            float len = dp(3.5f) + dp(9f) * waveAmt;
            double rad = Math.toRadians(a2);
            float cos = (float) Math.cos(rad);
            float sin = (float) Math.sin(rad);

            tickPaint.setStrokeWidth(dp(1.2f) + dp(1.2f) * waveAmt);
            tickPaint.setColor(Color.argb((int) (95 + 150 * waveAmt), 255, 255, 255));

            canvas.drawLine(
                    cx + cos * r, cy + sin * r,
                    cx + cos * (r + len), cy + sin * (r + len),
                    tickPaint);
        }

        // 最右端 = 自动
        double endRad = Math.toRadians(END_DEG - 4f);
        float ax = cx + (float) Math.cos(endRad) * (r + dp(20));
        float ay = cy + (float) Math.sin(endRad) * (r + dp(20));
        labelPaint.setColor(Color.argb(auto ? 235 : 110, 255, 255, 255));
        canvas.drawText("A", ax, ay + dp(3), labelPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            if (!nearRing(e)) return false;      // 让快门拿到这一下
            touching = true;
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            updateFromTouch(e, false);
            return true;
        }
        if (!touching) return false;
        if (action == MotionEvent.ACTION_MOVE) {
            updateFromTouch(e, false);
            return true;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            updateFromTouch(e, true);
            touching = false;
            invalidate();
            return true;
        }
        return true;
    }

    private boolean nearRing(MotionEvent e) {
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float dx = e.getX() - cx;
        float dy = e.getY() - cy;
        float dist = (float) Math.hypot(dx, dy);
        float r = ringRadius();
        // 只吃上半圈的刻度带：下半圈和快门本体重叠，必须让给快门按钮
        if (dy > dp(6)) return false;
        return dist >= r - dp(10) && dist <= r + dp(30);
    }

    private void updateFromTouch(MotionEvent e, boolean up) {
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float a = (float) Math.toDegrees(Math.atan2(e.getY() - cy, e.getX() - cx));
        if (a < 0) a += 360f;
        // 0~90° 是右下角：属于最右端（自动），别折回左端；
        // 90~180° 是左下角：属于最左端（最近）
        if (a < 90f) a = END_DEG;
        else if (a < START_DEG) a = START_DEG;
        touchAngle = Math.max(START_DEG, Math.min(END_DEG, a));

        float nextP = (touchAngle - START_DEG) / (END_DEG - START_DEG);
        boolean nextAuto = touchAngle >= END_DEG - 2f;

        boolean changed = nextAuto != auto || Math.abs(nextP - p) > 0.004f;
        p = nextP;
        auto = nextAuto;
        invalidate();
        if (changed && listener != null) listener.onFocus(p, auto);
    }
}
