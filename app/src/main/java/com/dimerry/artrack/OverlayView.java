package com.dimerry.artrack;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

/**
 * 相机预览上的叠加层：追踪框（透视贴图预留）。
 * 全部用 Canvas 绘制，不引入 GL。
 */
public class OverlayView extends View {

    private static final int MESH = 8;

    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cornerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path borderPath = new Path();

    private final float[] quad = new float[8];
    private final float[] verts = new float[(MESH + 1) * (MESH + 1) * 2];
    private volatile boolean hasQuad = false;
    private volatile boolean borderVisible = true;
    private volatile int confColor = UiKit.OK;

    private final Paint cropPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private Bitmap texture;

    public OverlayView(Context ctx) {
        super(ctx);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(UiKit.dp(ctx, 2f));
        borderPaint.setStrokeJoin(Paint.Join.ROUND);

        glowPaint.setStyle(Paint.Style.STROKE);
        glowPaint.setStrokeWidth(UiKit.dp(ctx, 7f));
        glowPaint.setAlpha(56);
        glowPaint.setStrokeJoin(Paint.Join.ROUND);

        cornerPaint.setStyle(Paint.Style.STROKE);
        cornerPaint.setStrokeWidth(UiKit.dp(ctx, 3.2f));
        cornerPaint.setStrokeCap(Paint.Cap.ROUND);

        fillPaint.setStyle(Paint.Style.FILL);

        // 取景盒边框：极细的一半透明白，贴着圆角裁剪走一圈
        cropPaint.setStyle(Paint.Style.STROKE);
        cropPaint.setStrokeWidth(UiKit.dp(ctx, 1.1f));
        cropPaint.setColor(Color.parseColor("#59FFFFFF"));
    }


    public void setTexture(Bitmap bmp) {
        this.texture = bmp;
        postInvalidateOnAnimation();   // 视频抽帧驱动时需主动重绘
    }

    /** 视频叠加播放期间隐藏取景框和角标，避免盖在画面中央 */
    public void setBorderVisible(boolean on) {
        if (borderVisible != on) {
            borderVisible = on;
            postInvalidateOnAnimation();
        }
    }

    /** 旧调用：默认高置信 */
    public void setQuad(float[] q) {
        setQuad(q, 1f);
    }

    /**
     * @param q    显示坐标系下 TL,TR,BR,BL 共 8 个 float
     * @param conf 0..1 置信度，用于着色（青绿 → 琥珀 → 橙红）
     */
    public void setQuad(float[] q, float conf) {
        synchronized (quad) {
            if (q == null) {
                hasQuad = false;
            } else {
                System.arraycopy(q, 0, quad, 0, 8);
                hasQuad = true;
                confColor = conf >= 0.7f ? UiKit.OK : (conf >= 0.4f ? UiKit.WARN : UiKit.BAD);
            }
        }
        postInvalidateOnAnimation();
    }

    public void clear() {
        setQuad(null);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        // 取景边框：inside 圆角裁剪之内画一圈细线，和 previewBox 的圆角对齐
        float inset = UiKit.dp(getContext(), 0.7f);
        float radius = Math.max(0f, UiKit.dp(getContext(), 18) - inset);
        canvas.drawRoundRect(inset, inset, getWidth() - inset, getHeight() - inset,
                radius, radius, cropPaint);

        float[] q = new float[8];
        int color;
        boolean show;
        synchronized (quad) {
            System.arraycopy(quad, 0, q, 0, 8);
            show = hasQuad;
            color = confColor;
        }
        if (!show || !borderVisible) return;

        float tlx = q[0], tly = q[1];
        float trx = q[2], try_ = q[3];
        float brx = q[4], bry = q[5];
        float blx = q[6], bly = q[7];

        // 透视贴图（视频占位，未设置纹理则跳过）
        if (texture != null && !texture.isRecycled()) {
            int idx = 0;
            for (int j = 0; j <= MESH; j++) {
                float v = j / (float) MESH;
                float ax = tlx + (blx - tlx) * v, ay = tly + (bly - tly) * v;
                float bx = trx + (brx - trx) * v, by = try_ + (bry - try_) * v;
                for (int i = 0; i <= MESH; i++) {
                    float u = i / (float) MESH;
                    verts[idx++] = ax + (bx - ax) * u;
                    verts[idx++] = ay + (by - ay) * u;
                }
            }
            canvas.drawBitmapMesh(texture, MESH, MESH, verts, 0, null, 0, fillPaint);
        }

        borderPath.reset();
        borderPath.moveTo(tlx, tly);
        borderPath.lineTo(trx, try_);
        borderPath.lineTo(brx, bry);
        borderPath.lineTo(blx, bly);
        borderPath.close();

        glowPaint.setColor(color);
        canvas.drawPath(borderPath, glowPaint);

        borderPaint.setColor(color);
        canvas.drawPath(borderPath, borderPaint);

        // 四角 L 形括号
        cornerPaint.setColor(Color.WHITE);
        float diag = (float) Math.hypot(trx - tlx, try_ - tly);
        float len = Math.max(UiKit.dp(getContext(), 14), Math.min(diag * 0.12f, UiKit.dp(getContext(), 30)));
        drawCorner(canvas, tlx, tly, trx, try_, blx, bly, len);
        drawCorner(canvas, trx, try_, tlx, tly, brx, bry, len);
        drawCorner(canvas, brx, bry, trx, try_, blx, bly, len);
        drawCorner(canvas, blx, bly, tlx, tly, brx, bry, len);
    }

    /** 在顶点 p 处，沿两条边方向画 L 形括号 */
    private void drawCorner(Canvas c, float px, float py, float nx, float ny, float mx, float my, float len) {
        float d1 = (float) Math.hypot(nx - px, ny - py);
        float d2 = (float) Math.hypot(mx - px, my - py);
        if (d1 < 1f || d2 < 1f) return;
        float ax = px + (nx - px) / d1 * len;
        float ay = py + (ny - py) / d1 * len;
        float bx = px + (mx - px) / d2 * len;
        float by = py + (my - py) / d2 * len;
        c.drawLine(px, py, ax, ay, cornerPaint);
        c.drawLine(px, py, bx, by, cornerPaint);
    }
}
