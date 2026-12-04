package com.dimerry.artrack;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/**
 * 自绘图标按钮：圆形玻璃底 + 线性图标。
 * 不依赖 drawable 资源，避免为一个图标塞一堆 xml。
 */
public class IconView extends View {

    public static final int FLASH = 1;
    /** 相册：点开系统相册导入目标图 */
    public static final int GALLERY = 13;
    /** 相机翻转：前后摄切换 */
    public static final int FLIP_CAM = 14;
    /** 设置：齿轮 */
    public static final int GEAR = 16;

    private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();

    private int type = FLASH;
    private boolean active = false;
    private boolean solid = true;
    /** >0 时使用固定边长（px） */
    private int fixedSize = 0;
    /** 激活态颜色，默认青色，闪光灯用黄色 */
    private int activeColor = UiKit.ACCENT;

    public IconView(Context c, int type) {
        super(c);
        this.type = type;
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        fill.setStyle(Paint.Style.FILL);
        setClickable(true);
        setFocusable(true);
    }

    /** 选中态：底色泛青、图标变青 */
    public void setActive(boolean on) {
        if (active != on) {
            active = on;
            invalidate();
        }
    }

    /** 自定义激活态颜色（例如闪光灯用黄色） */
    public void setActiveColor(int color) {
        this.activeColor = color;
        invalidate();
    }

    /** 无底色（用于嵌在面板里的按钮） */
    public void setSolid(boolean s) {
        solid = s;
        invalidate();
    }

    /** 固定测量边长（px），用于顶栏一排小图标 */
    public void setSize(int px) {
        fixedSize = Math.max(1, px);
        requestLayout();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        if (fixedSize > 0) {
            setMeasuredDimension(fixedSize, fixedSize);
        } else {
            int d = (int) UiKit.dp(getContext(), 46);
            setMeasuredDimension(resolveSize(d, widthMeasureSpec), resolveSize(d, heightMeasureSpec));
        }
    }

    private float dp(float v) {
        return UiKit.dp(getContext(), v);
    }

    /**
     * 圆弧端点箭头：轴线严格与圆弧切线重合（尖点沿切线方向伸出，底边过端点），
     * 这样箭头不会相对弧线歪斜。deg 为圆弧端点角度，取角度增大方向为前方。
     */
    private void tangentArrow(Canvas canvas, float cx, float cy, float r, float deg, float u) {
        double a = Math.toRadians(deg);
        float px = cx + r * (float) Math.cos(a);
        float py = cy + r * (float) Math.sin(a);
        float tx = -(float) Math.sin(a);   // 切线（角度增大方向）
        float ty = (float) Math.cos(a);
        float nx = (float) Math.cos(a);    // 径向
        float ny = (float) Math.sin(a);
        float len = 2.45f, back = 0.55f, hw = 1.05f;
        path.reset();
        path.moveTo((px + tx * len) * u, (py + ty * len) * u);
        path.lineTo((px - tx * back + nx * hw) * u, (py - ty * back + ny * hw) * u);
        path.lineTo((px - tx * back - nx * hw) * u, (py - ty * back - ny * hw) * u);
        path.close();
        canvas.drawPath(path, fill);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth(), h = getHeight();
        float cx = w / 2f, cy = h / 2f;
        float r = Math.min(w, h) / 2f;

        if (solid) {
            bg.setStyle(Paint.Style.FILL);
            bg.setColor(active ? Color.parseColor("#3322D3EE") : Color.parseColor("#730B0E14"));
            canvas.drawCircle(cx, cy, r - dp(0.5f), bg);
            bg.setStyle(Paint.Style.STROKE);
            bg.setStrokeWidth(dp(0.9f));
            bg.setColor(active ? Color.parseColor("#9922D3EE") : Color.parseColor("#33FFFFFF"));
            canvas.drawCircle(cx, cy, r - dp(0.5f), bg);
        }

        int color = active ? activeColor : Color.parseColor("#E8FFFFFF");
        line.setColor(color);
        line.setStrokeWidth(dp(1.7f));
        fill.setColor(color);

        float u = Math.min(w, h) / 24f;   // 图标坐标系：24x24
        canvas.save();
        canvas.translate(cx - 12 * u, cy - 12 * u);

        switch (type) {
            case FLASH: {
                path.reset();
                path.moveTo(13 * u, 2 * u);
                path.lineTo(5 * u, 13 * u);
                path.lineTo(10.5f * u, 13 * u);
                path.lineTo(9.5f * u, 22 * u);
                path.lineTo(18 * u, 10.5f * u);
                path.lineTo(12.5f * u, 10.5f * u);
                path.close();
                canvas.drawPath(path, fill);
                break;
            }
            case GALLERY: {
                rect.set(3f * u, 4.2f * u, 21f * u, 19.8f * u);
                canvas.drawRoundRect(rect, 2.8f * u, 2.8f * u, line);
                canvas.drawCircle(8.4f * u, 9.4f * u, 1.5f * u, line);
                path.reset();
                path.moveTo(4.6f * u, 17.4f * u);
                path.lineTo(9.8f * u, 12.2f * u);
                path.lineTo(13.2f * u, 15.6f * u);
                path.lineTo(15.5f * u, 13.1f * u);
                path.lineTo(19.4f * u, 17.4f * u);
                canvas.drawPath(path, line);
                break;
            }
            case FLIP_CAM: {
                // 前后摄切换：上下对称双弧（195°→345° / 15°→165°，缺口在左右）+ 切线箭头
                final float ccx = 12f, ccy = 12f, rr = 8.6f;
                rect.set((ccx - rr) * u, (ccy - rr) * u, (ccx + rr) * u, (ccy + rr) * u);
                canvas.drawArc(rect, 195f, 150f, false, line);
                canvas.drawArc(rect, 15f, 150f, false, line);
                tangentArrow(canvas, ccx, ccy, rr, 345f, u);
                tangentArrow(canvas, ccx, ccy, rr, 165f, u);

                // 相机简笔画：机身 + 顶部取景凸起 + 镜头（比 0.6.0 放大 ~20%）
                float oldW = line.getStrokeWidth();
                line.setStrokeWidth(dp(1.45f));
                rect.set(7.1f * u, 9.3f * u, 16.9f * u, 16.6f * u);
                canvas.drawRoundRect(rect, 1.8f * u, 1.8f * u, line);
                path.reset();
                path.moveTo(9.9f * u, 9.45f * u);
                path.lineTo(10.75f * u, 7.95f * u);
                path.lineTo(13.25f * u, 7.95f * u);
                path.lineTo(14.1f * u, 9.45f * u);
                canvas.drawPath(path, line);
                canvas.drawCircle(12f * u, 12.95f * u, 1.95f * u, line);
                line.setStrokeWidth(oldW);
                break;
            }
            case GEAR: {
                // 齿轮：8 齿梯形廓形（齿根 7.9 / 齿顶 10.4，齿顶 18°，齿侧平滑过渡）+ 中心孔
                path.reset();
                final int SEG = 192;
                for (int i = 0; i <= SEG; i++) {
                    double deg = 360.0 * i / SEG;
                    double uu = (deg % 45.0) / 45.0;
                    float t;
                    if (uu < 0.20) t = 0f;
                    else if (uu < 0.30) t = (float) ((uu - 0.20) / 0.10);
                    else if (uu < 0.70) t = 1f;
                    else if (uu < 0.80) t = (float) (1.0 - (uu - 0.70) / 0.10);
                    else t = 0f;
                    t = t * t * (3 - 2 * t);
                    float rad = 7.9f + (10.4f - 7.9f) * t;
                    double a = Math.toRadians(deg);
                    float px = 12f + rad * (float) Math.cos(a);
                    float py = 12f + rad * (float) Math.sin(a);
                    if (i == 0) path.moveTo(px * u, py * u);
                    else path.lineTo(px * u, py * u);
                }
                path.close();
                canvas.drawPath(path, line);
                canvas.drawCircle(12f * u, 12f * u, 2.5f * u, line);
                break;
            }
            default:
                break;
        }
        canvas.restore();
    }
}
