package com.dimerry.artrack;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/** 取景框四角折线，给取景器一点"专业相机"的框感。 */
public class ViewfinderCorners extends View {

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

    public ViewfinderCorners(Context c) {
        super(c);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(UiKit.dp(c, 2f));
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setColor(0x59FFFFFF);
        setClickable(false);
        setFocusable(false);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float len = UiKit.dp(getContext(), 22);
        float m = UiKit.dp(getContext(), 14);
        float w = getWidth(), h = getHeight();
        // 左上
        canvas.drawLine(m, m, m + len, m, p);
        canvas.drawLine(m, m, m, m + len, p);
        // 右上
        canvas.drawLine(w - m, m, w - m - len, m, p);
        canvas.drawLine(w - m, m, w - m, m + len, p);
        // 左下
        canvas.drawLine(m, h - m, m + len, h - m, p);
        canvas.drawLine(m, h - m, m, h - m - len, p);
        // 右下
        canvas.drawLine(w - m, h - m, w - m - len, h - m, p);
        canvas.drawLine(w - m, h - m, w - m, h - m - len, p);
    }
}
