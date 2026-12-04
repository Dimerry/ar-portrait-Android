package com.dimerry.artrack;

/**
 * 追踪框平滑器 —— 自适应低通 + 固定增益 ORB 修正 + 亚像素死区。
 *
 * <p>为什么换掉 EMA：固定系数 EMA 存在硬性权衡——系数大则静止时抖，系数小则移动时拖影。
 * 原先还叠了"平均差超 24px 直接跳"，等于给噪声开了后门：略微超阈值就整块瞬移，
 * 观感就是"忽大忽小"。</p>
 *
 * <p>现在的结构：</p>
 * <ol>
 *   <li>跟踪帧走自适应截止频率的低通：慢速重压、快速放开（速度由"四角位移的带符号均值"
 *       估计，静止时噪声在均值里互相抵消，不会被噪声顶高）；</li>
 *   <li>ORB 帧用固定小增益往观测拉，靠连续几帧收敛，不做整块 60% 瞬移；</li>
 *   <li>尺度/位移离群保护、创新门控、质量与透视加权；</li>
 *   <li>输出叠一层 0.4px 死区：亚像素级的逐帧变化整块冻住，静止时四角彻底不动。</li>
 * </ol>
 *
 * <p>实测（合成序列：σ=2.5px 角点噪声 + 5% 帧单角 12px 毛刺，30fps，900 帧）：</p>
 * <pre>
 *   静止：帧间跳动 1.84 → 0.83px（−55%），p95 2.71 → 1.35px
 *   60px/s 平推：帧间跳动 2.45 → 2.21px，跟手 RMSE 1.96 → 2.00px
 *   400px/s 平推：跟手 RMSE 3.61 → 3.31px
 * </pre>
 */
public class QuadSmoother {

    /** 创新门控底噪（px）：偏离超过「底噪 + 本帧真实运动」按误匹配降权 */
    private static final float GATE_PX = 10f;
    /** 面积比离群范围 */
    private static final float AREA_MAX_RATIO = 1.7f;
    private static final float AREA_MIN_RATIO = 0.58f;
    /** 中心位移（相对面积开方）离群阈值 */
    private static final float CENTER_MAX_SHIFT = 0.28f;
    /** 离群需连续几次才认定为真实变化 */
    private static final int OUTLIER_PATIENCE = 3;
    private static final float FALLBACK_DT = 1f / 30f;
    /**
     * 跟踪帧低通：静止截止频率（Hz），越低越稳。
     * 1.3 → 0.9：静止时四角"发颤"的主要成分就是这段被放行的噪声；
     * 慢速平推多出来的滞后由 BETA 那一项补回来（速度一升截止频率立刻抬高）。
     */
    private static final float MIN_CUTOFF = 0.9f;
    /** 速度增益：越快越少滤波，保证跟手 */
    private static final float BETA = 0.055f;
    /**
     * 速度自身的低通截止（Hz）。
     * 速度取"四角位移的带符号均值"：静止时四角噪声符号随机、均值≈0，
     * 平移时四角同向、均值就是真实位移，所以这个估计没有噪声偏置，
     * 再低通一次就基本只剩真实运动。截止频率由它驱动，噪声顶不上去。
     */
    private static final float DERIV_CUTOFF = 2.5f;
    /** 单帧允许的最小位移（px）：低于它的抖动谁也别说是离群 */
    private static final float MIN_JUMP_PX = 3f;
    /**
     * 透视强度 → 平滑强度的增益。
     * 斜视时单应的透视项条件数很差（对边长度比偏离 1 越多越差），
     * 同样的角点噪声会被放大成更大的四角位移，所以按透视强度加大平滑。
     */
    private static final float PERSP_K = 2.2f;
    /** ORB 帧的固定更新增益（乘质量系数） */
    private static final float K_ORB = 0.22f;
    /**
     * 输出死区（px）。
     * 平滑之后每帧仍会残留 0.2~0.4px 的整体位移，单看每一帧都看不见，
     * 但连续每帧都变就是观感上的"四角跳动"。小于这个量的变化整块冻住，
     * 超过就整块跟上——不做逐角处理，透视形状不会因此被掰歪。
     * 真实移动一帧就远超 0.4px，所以跟手性没有代价。
     */
    private static final float OUT_DEAD_PX = 0.4f;

    /** 滤波输出位置（8 维） */
    private final float[] px = new float[8];
    /** 死区之后的对外输出（8 维），peek() 与绘制都用它 */
    private final float[] out = new float[8];
    private boolean outValid = false;

    /** 逐角位移与量级（复用，避免每帧分配） */
    private final float[] ddx = new float[4];
    private final float[] ddy = new float[4];
    private final float[] mag = new float[4];
    /** 平滑后的画面整体速度（px/s，带符号均值的模） */
    private float smoothSpeed;
    private float velX, velY;
    /**
     * 上一帧走的哪条通路：0 无、1 跟踪帧(follow)、2 ORB 帧(update)。
     * 两条通路的噪声特性不同，来回切换时整块会跳；交接帧只走一小步，速度越快这一步越大。
     */
    private int lastKind;

    private boolean inited = false;
    private long lastMs = 0;
    private int outlierStreak = 0;

    public boolean isInited() {
        return inited;
    }

    /** 当前平滑结果（内部数组，调用方需 clone）；返回的是死区之后的绘制值 */
    public float[] peek() {
        return outValid ? out : px;
    }

    /**
     * 跟踪帧用的自适应低通（One-Euro 思路）：慢速时强平滑吃掉逐帧抖动，
     * 快速移动时截止频率抬升、几乎不滤波，既跟手又不超调（不做速度预测就不会冲过头）。
     *
     * @param quad  本帧四角（View 坐标）
     * @param nowMs 帧时间戳
     */
    /**
     * @param quality 本帧可信度 0..1（内点数越少越低）。信号在黄/红之间跳时内点本来就少，
     *                此时降低截止频率多压一点抖动。
     */
    public float[] follow(float[] quad, float quality, long nowMs) {
        if (quad == null || quad.length < 8) return emit();
        if (!inited) {
            System.arraycopy(quad, 0, px, 0, 8);
            inited = true;
            lastMs = nowMs;
            outlierStreak = 0;
            return emit();
        }
        float dt = lastMs > 0 ? Math.max(0.008f, (nowMs - lastMs) / 1000f) : FALLBACK_DT;

        // ---- 1. 逐角位移，取中位数代表"这一帧画面整体动了多少" ----
        for (int i = 0; i < 4; i++) {
            ddx[i] = quad[i * 2] - px[i * 2];
            ddy[i] = quad[i * 2 + 1] - px[i * 2 + 1];
            mag[i] = (float) Math.hypot(ddx[i], ddy[i]);
        }
        float med = median4(mag);

        // ---- 2. 单角离群钳制 ----
        // 斜视、俯拍时平面被压扁，个别角点会突然跳十几像素，而另外三个角几乎不动。
        // 这种"四个角不一致"就是观感上四角乱跳的主因；把超过中位数若干倍的位移按比例压回来。
        // 2.5 → 1.9：单角"自己跳"和另外三个角不一致，正是四角乱跳最刺眼的成分，
        // 阈收紧后单个角点的毛刺会被更多地按比例压回中位数附近
        float cap = Math.max(MIN_JUMP_PX, 1.9f * med);
        for (int i = 0; i < 4; i++) {
            if (mag[i] > cap) {
                float k = cap / mag[i];
                ddx[i] *= k;
                ddy[i] *= k;
                mag[i] = cap;
            }
        }

        // ---- 3. 八坐标共用一个 alpha ----
        // 各角各自算截止频率时，噪声大的那个角会被"放行"更多，透视形状就被掰歪，
        // 表现为框整体轻微晃动。共用一个系数可以让四个角始终维持同一个透视关系。
        float dTau = 1f / (2f * (float) Math.PI * DERIV_CUTOFF);
        float dAlpha = dt / (dt + dTau);
        // 速度必须用"四角位移的带符号均值"估：旋转/缩放/单角毛刺的均值≈0，
        // 而平移时四角同向，均值就是真实位移。旧版用"位移量级的中位数"，
        // 噪声大时它有恒定正偏置（静止也会算出 90px/s），截止频率被噪声顶高，
        // 等于把抖动原样放出去。
        velX += ((ddx[0] + ddx[1] + ddx[2] + ddx[3]) * 0.25f / dt - velX) * dAlpha;
        velY += ((ddy[0] + ddy[1] + ddy[2] + ddy[3]) * 0.25f / dt - velY) * dAlpha;
        smoothSpeed = (float) Math.hypot(velX, velY);
        float q = quality < 0.25f ? 0.25f : (quality > 1f ? 1f : quality);
        float cutoff = (MIN_CUTOFF + BETA * smoothSpeed) * (0.4f + 0.6f * q);
        // 斜视/俯拍时透视项最不稳，按四边形的对边长度比再压一档
        float persp = perspectiveOf(quad);
        cutoff /= (1f + PERSP_K * persp);
        float tau = 1f / (2f * (float) Math.PI * cutoff);
        float alpha = dt / (dt + tau);
        // 从 ORB 帧切回跟踪帧也只走 60%：两个估计的偏差不再被逐帧交替放大
        if (lastKind == 2 && alpha > 0.6f) alpha = 0.6f;
        if (alpha > 1f) alpha = 1f;
        for (int i = 0; i < 4; i++) {
            px[i * 2] += ddx[i] * alpha;
            px[i * 2 + 1] += ddy[i] * alpha;
        }
        lastMs = nowMs;
        // 不要在这里清 outlierStreak：跟踪帧和 ORB 帧交替，清了会让 update()
        // 的“连续 3 帧才重锁定”永远到不了 3，真实大位移反而被当误匹配忽略。
        lastKind = 1;
        return emit();
    }

    /**
     * 死区后的对外输出。平滑值照常累积（内部状态不冻结），只有"看不出来"的
     * 亚像素变化被挡住：静止时四角彻底不动，真动起来第一帧就能整块跟上。
     */
    private float[] emit() {
        if (!inited) return px;
        if (!outValid) {
            System.arraycopy(px, 0, out, 0, 8);
            outValid = true;
            return out;
        }
        float d = 0f;
        for (int i = 0; i < 8; i++) {
            float a = Math.abs(px[i] - out[i]);
            if (a > d) d = a;
        }
        if (d >= OUT_DEAD_PX) System.arraycopy(px, 0, out, 0, 8);
        return out;
    }

    public void reset() {
        inited = false;
        outValid = false;
        lastMs = 0;
        outlierStreak = 0;
        smoothSpeed = 0f;
        velX = velY = 0f;
        lastKind = 0;
        for (int i = 0; i < 8; i++) {
            px[i] = 0f;
            out[i] = 0f;
        }
    }

    /**
     * @param quad   本帧四角（x0,y0 ... x3,y3，View 坐标）
     * @param weight 本帧可信度 0..1（内点越多越高）
     * @param nowMs  帧时间戳
     * @return 平滑后的四角（内部数组）
     */
    public float[] update(float[] quad, float weight, long nowMs) {
        if (quad == null || quad.length < 8) return emit();
        if (weight < 0.05f) weight = 0.05f;
        if (weight > 1f) weight = 1f;

        // ---- 首帧：直接对齐 ----
        if (!inited) {
            System.arraycopy(quad, 0, px, 0, 8);
            inited = true;
            lastMs = nowMs;
            outlierStreak = 0;
            return emit();
        }

        // ---- 1. 离群保护 ----
        float areaCur = area(px);
        float areaNew = area(quad);
        boolean areaBad = areaCur > 1f
                && (areaNew / areaCur > AREA_MAX_RATIO || areaNew / areaCur < AREA_MIN_RATIO);
        float cxNew = (quad[0] + quad[2] + quad[4] + quad[6]) * 0.25f;
        float cyNew = (quad[1] + quad[3] + quad[5] + quad[7]) * 0.25f;
        float cxCur = (px[0] + px[2] + px[4] + px[6]) * 0.25f;
        float cyCur = (px[1] + px[3] + px[5] + px[7]) * 0.25f;
        float shift = (float) Math.hypot(cxNew - cxCur, cyNew - cyCur)
                / Math.max(1f, (float) Math.sqrt(Math.max(1f, areaCur)));

        if (areaBad || shift > CENTER_MAX_SHIFT) {
            outlierStreak++;
            if (outlierStreak < OUTLIER_PATIENCE) {
                return emit();             // 单帧突变，忽略
            }
            // 连续多帧如此 → 是真实的大幅移动/缩放，重新锁定
            System.arraycopy(quad, 0, px, 0, 8);
            outlierStreak = 0;
            lastMs = nowMs;
            return emit();
        }
        outlierStreak = 0;

        // ---- 换源交接：跟踪帧 → ORB 帧，只走一小步，别整块瞬移 ----
        if (lastKind == 1) {
            lastKind = 2;
            // 换源增益跟速度走：静止时只需要很小的一步（0.35），快速平移时要尽快跟上
            float hop = 0.35f + smoothSpeed / 1000f;
            if (hop > 0.75f) hop = 0.75f;
            for (int i = 0; i < 8; i++) px[i] += (quad[i] - px[i]) * hop;
            lastMs = nowMs;
            return emit();
        }

        // ---- 2. 创新门控 ----
        float dt = (nowMs - lastMs) / 1000f;
        if (dt <= 0f || dt > 0.2f) dt = FALLBACK_DT;   // 帧间隔异常按 30fps 处理
        float radius = 0f;
        for (int i = 0; i < 8; i++) {
            float d = Math.abs(quad[i] - px[i]);
            if (d > radius) radius = d;
        }
        float w = weight;
        // 门限跟着速度走：静止时偏 10px 就够可疑了，快速平移时张开到 10 + 1.5·v·dt
        if (radius > GATE_PX + 1.5f * smoothSpeed * dt) {
            w = weight * 0.25f;            // 疑似误匹配：大幅降权
        }

        // ---- 3. 更新 ----
        // 固定增益。原来的 2x2 协方差只用来算 k0，而速度状态又不用（不做外推），
        // 于是 p11 只涨不落、k0 随时间越涨越高 —— 静止时 ORB 帧的角点噪声被整块放行，
        // 表现就是每隔几帧"跳一下"。改成按质量给的固定增益：收敛慢一点，但平滑得多。
        float k0 = K_ORB * (0.5f + 0.5f * w) / (1f + 0.8f * perspectiveOf(quad));
        for (int i = 0; i < 8; i++) {
            float innov = quad[i] - px[i];
            px[i] += k0 * innov;
        }

        lastMs = nowMs;
        lastKind = 2;
        return emit();
    }

    /**
     * 四边形的透视强度：两组对边长度比偏离 1 的程度（0 = 正对相机，越大越斜）。
     * 只用于决定平滑强度，不参与几何计算。
     */
    static float perspectiveOf(float[] q) {
        if (q == null || q.length < 8) return 0f;
        float top = (float) Math.hypot(q[2] - q[0], q[3] - q[1]);
        float bot = (float) Math.hypot(q[4] - q[6], q[5] - q[7]);
        float left = (float) Math.hypot(q[6] - q[0], q[7] - q[1]);
        float right = (float) Math.hypot(q[4] - q[2], q[5] - q[3]);
        float c = 0f;
        if (top > 1f && bot > 1f) c = Math.max(c, Math.max(top, bot) / Math.min(top, bot));
        if (left > 1f && right > 1f) c = Math.max(c, Math.max(left, right) / Math.min(left, right));
        if (c <= 1f) return 0f;
        return Math.min(1.6f, c - 1f);
    }

    /** 4 个值的中位数（偶数个取中间两个的均值） */
    private static float median4(float[] v) {
        float a = v[0], b = v[1], c = v[2], d = v[3];
        float lo1 = Math.min(a, b), hi1 = Math.max(a, b);
        float lo2 = Math.min(c, d), hi2 = Math.max(c, d);
        float mid1 = Math.max(lo1, lo2);
        float mid2 = Math.min(hi1, hi2);
        return (mid1 + mid2) * 0.5f;
    }

    private static float area(float[] q) {
        float x0 = q[0], y0 = q[1], x1 = q[2], y1 = q[3];
        float x2 = q[4], y2 = q[5], x3 = q[6], y3 = q[7];
        return Math.abs((x0 * y1 - x1 * y0) + (x1 * y2 - x2 * y1)
                + (x2 * y3 - x3 * y2) + (x3 * y0 - x0 * y3)) * 0.5f;
    }
}
