package com.dimerry.artrack;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/**
 * 相机快门键：双层环 + 内实心圆。
 *
 * <p>短按拍照：按下时内圆收缩，松手回弹。
 * 长按录像：内圆进一步缩小、外环放大，外环从 12 点方向顺时针以绿色填充进度，
 * 松手结束。最长时长与计时文字由调用方（MainActivity）控制。
 */
public class ShutterButton extends View {

    /** 长按回调：由相机页决定能否开始/结束录像 */
    public interface OnRecordListener {
        /** 长按达到阈值；返回 true 表示录像已开始，按钮进入录制态 */
        boolean onRecordStart();

        /** 松手结束录像（正常保存） */
        void onRecordStop();

        /** 手势被系统取消，按停止处理 */
        void onRecordCancel();
    }

    /** 按下多久算长按（毫秒）。与系统长按阈值一致，减少误触发录像 */
    private static final long LONG_PRESS_MS = 500;
    /** 短按按下的内圆缩放 */
    private static final float PRESS_SCALE = 0.86f;
    /** 录制中的内圆缩放（比短按更小） */
    private static final float RECORD_SCALE = 0.62f;
    /** 录制中外环向外扩张的幅度 */
    private static final float GROW_DP = 6f;

    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint inner = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gloss = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint progress = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcOval = new RectF();

    /** 内圆缩放：1=常态，0.86=按下，0.62=录制 */
    private float press = 1f;
    /** 当前是否处于"可拍照"状态，false 时整体变灰 */
    private boolean ready = true;

    /** 是否已进入长按录制态 */
    private boolean recording = false;
    /** 录制进度 0~1，外环绿色弧的扫过角度 */
    private float recordProgress = 0f;
    /** 外环扩张动画进度 0~1 */
    private float recordGrow = 0f;
    /** 本次按下是否已经触发过长按（避免松手再拍一张） */
    private boolean longPressFired = false;

    private OnRecordListener recordListener;
    private ValueAnimator anim;
    private ValueAnimator growAnim;

    private final Runnable longPress = () -> {
        if (recording || !ready || recordListener == null) return;
        longPressFired = true;
        if (!recordListener.onRecordStart()) {
            // 录像起不来（相机未就绪等）：吞掉这次抬起，别又拍成照片
            animateTo(1f);
            return;
        }
        enterRecording();
    };

    public ShutterButton(Context c) {
        super(c);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(dp(3f));
        ring.setColor(Color.parseColor("#E6FFFFFF"));
        inner.setStyle(Paint.Style.FILL);
        inner.setColor(Color.WHITE);
        gloss.setStyle(Paint.Style.STROKE);
        gloss.setStrokeWidth(dp(1.5f));
        gloss.setColor(Color.parseColor("#40FFFFFF"));
        progress.setStyle(Paint.Style.STROKE);
        progress.setStrokeWidth(dp(4.5f));
        progress.setStrokeCap(Paint.Cap.ROUND);
        progress.setColor(UiKit.OK);
        setClickable(true);
        setFocusable(true);
    }

    private float dp(float v) {
        return UiKit.dp(getContext(), v);
    }

    public void setReady(boolean r) {
        if (ready == r) return;
        ready = r;
        if (!r) {
            removeCallbacks(longPress);
            longPressFired = false;
        }
        invalidate();
    }

    public void setOnRecordListener(OnRecordListener l) {
        recordListener = l;
    }

    /** 录像进度 0~1，由 MainActivity 的计时器推进 */
    public void setRecordProgress(float p) {
        p = Math.max(0f, Math.min(1f, p));
        if (Math.abs(p - recordProgress) < 0.001f) return;
        recordProgress = p;
        invalidate();
    }

    /** 外部强制退出录制态（例如录像启动后马上失败） */
    public void setRecording(boolean on) {
        if (on) enterRecording();
        else exitRecording();
    }

    private void enterRecording() {
        if (recording) return;
        recording = true;
        recordProgress = 0f;
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        animateGrow(1f);
        animateTo(RECORD_SCALE);
        invalidate();
    }

    private void exitRecording() {
        if (!recording) return;
        recording = false;
        recordProgress = 0f;
        animateGrow(0f);
        animateTo(1f);
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        // 88dp：留出外环放大 6dp + 描边，绘制不会被 View 边界裁掉
        int size = (int) dp(88);
        setMeasuredDimension(resolveSize(size, widthMeasureSpec), resolveSize(size, heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth(), h = getHeight();
        float cx = w / 2f, cy = h / 2f;
        // 常态外环半径；录制时按 recordGrow 向外扩张，最大仍在 View 内
        float rBase = Math.min(w, h) / 2f - dp(9f);
        float rRing = rBase + dp(GROW_DP) * recordGrow;

        int ringColor = !ready ? Color.parseColor("#4DFFFFFF")
                : (recording ? Color.parseColor("#B3FFFFFF") : Color.parseColor("#E6FFFFFF"));
        ring.setColor(ringColor);

        // 外环 + 细高光内环
        canvas.drawCircle(cx, cy, rRing, ring);
        canvas.drawCircle(cx, cy, rRing - dp(5f), gloss);

        // 内圆：录制时缩到 0.62
        float rIn = rBase - dp(11f);
        int color = Color.WHITE;
        if (!ready) color = Color.parseColor("#66FFFFFF");
        inner.setColor(color);
        canvas.drawCircle(cx, cy, rIn * press, inner);

        // 录制进度：12 点方向（-90°）顺时针扫过，绿色
        if (recording && recordProgress > 0f) {
            arcOval.set(cx - rRing, cy - rRing, cx + rRing, cy + rRing);
            canvas.drawArc(arcOval, -90f, 360f * recordProgress, false, progress);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                animateTo(PRESS_SCALE);
                longPressFired = false;
                removeCallbacks(longPress);
                if (ready && recordListener != null) {
                    postDelayed(longPress, LONG_PRESS_MS);
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                // 长按尚未触发但手指已经移出按钮：取消长按，避免误录
                if (!recording && !longPressFired && !isInside(e.getX(), e.getY())) {
                    removeCallbacks(longPress);
                }
                return true;
            case MotionEvent.ACTION_UP:
                removeCallbacks(longPress);
                if (recording) {
                    exitRecording();
                    longPressFired = false;
                    if (recordListener != null) recordListener.onRecordStop();
                    return true;
                }
                boolean fired = longPressFired;
                longPressFired = false;
                animateTo(1f);
                if (!fired && ready && isInside(e.getX(), e.getY())) performClick();
                return true;
            case MotionEvent.ACTION_CANCEL:
                removeCallbacks(longPress);
                longPressFired = false;
                if (recording) {
                    exitRecording();
                    if (recordListener != null) recordListener.onRecordCancel();
                } else {
                    animateTo(1f);
                }
                return true;
        }
        return super.onTouchEvent(e);
    }

    private boolean isInside(float x, float y) {
        float cx = getWidth() / 2f, cy = getHeight() / 2f;
        float r = Math.min(getWidth(), getHeight()) / 2f;
        return Math.hypot(x - cx, y - cy) <= r * 1.05f;
    }

    private void animateTo(float target) {
        if (anim != null) anim.cancel();
        anim = ValueAnimator.ofFloat(press, target);
        anim.setDuration(target < 1f ? 90 : 220);
        anim.setInterpolator(new DecelerateInterpolator());
        anim.addUpdateListener(a -> {
            press = (float) a.getAnimatedValue();
            invalidate();
        });
        anim.start();
    }

    private void animateGrow(float target) {
        if (growAnim != null) growAnim.cancel();
        growAnim = ValueAnimator.ofFloat(recordGrow, target);
        growAnim.setDuration(target > recordGrow ? 160 : 220);
        growAnim.setInterpolator(new DecelerateInterpolator());
        growAnim.addUpdateListener(a -> {
            recordGrow = (float) a.getAnimatedValue();
            invalidate();
        });
        growAnim.start();
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }
}