package com.dimerry.artrack;

import android.graphics.Bitmap;

/**
 * 33³ 3D LUT：把一组 {@link FilterParams} 烘焙成查找表，预览与成片用同一张表。
 *
 * <p>烘焙在这里做而不是每次渲染时算，是因为一张表 35937 个点，算一次几毫秒，
 * 之后每像素只要 8 次查表 + 三线性插值。</p>
 *
 * <p>没有空间类效果（颗粒、暗角、局部蒙版）——LUT 只能是逐像素的映射，
 * 这些需要另开一遍逐像素处理，v1 先不做。</p>
 */
public final class LutFilter {

    public static final int N = 33;

    private final int[] lut = new int[N * N * N];
    public final FilterParams params;

    private LutFilter(FilterParams p) {
        this.params = p;
        bake();
    }

    private LutFilter(int[] cube) {
        this.params = null;
        System.arraycopy(cube, 0, lut, 0, lut.length);
    }

    /** 参数是恒等变换时返回 null，调用方据此跳过整条滤镜链路 */
    public static LutFilter from(FilterParams p) {
        if (p == null || p.isIdentity()) return null;
        return new LutFilter(p);
    }

    /**
     * 从烘焙好的 33³ LUT 位图还原，供内置的胶片滤镜（由 HALD 色卡离线转出来）使用。
     *
     * <p>位图布局与 {@link #toHaldBitmap()} 一致：宽 N、高 N²，像素 (x=蓝, y=N*红+绿)。</p>
     */
    public static LutFilter fromHaldBitmap(Bitmap bmp) {
        if (bmp == null || bmp.getWidth() != N || bmp.getHeight() != N * N) return null;
        int[] px = new int[N * N * N];
        bmp.getPixels(px, 0, N, 0, 0, N, N * N);
        int[] cube = new int[N * N * N];
        for (int r = 0; r < N; r++) {
            for (int g = 0; g < N; g++) {
                for (int b = 0; b < N; b++) {
                    cube[(b * N + g) * N + r] = px[(r * N + g) * N + b];
                }
            }
        }
        return new LutFilter(cube);
    }

    private void bake() {
        float[] rgb = new float[3];
        for (int b = 0; b < N; b++) {
            for (int g = 0; g < N; g++) {
                for (int r = 0; r < N; r++) {
                    shade(params, r / (N - 1f), g / (N - 1f), b / (N - 1f), rgb);
                    int R = to8(rgb[0]), G = to8(rgb[1]), B = to8(rgb[2]);
                    lut[(b * N + g) * N + r] = 0xFF000000 | (R << 16) | (G << 8) | B;
                }
            }
        }
    }

    // ======================= 参数 → 颜色 =======================

    /**
     * 近似 Lightroom 的处理顺序：白平衡 → 曝光 → 对比 → 高光/阴影 → 黑白场 →
     * 曲线 → 饱和度 → 分离色调。全部在 sRGB 域里做，和 ACES/线性工作流有差距，
     * 但对 8bit JPEG 足够。
     */
    private static void shade(FilterParams p, float r, float g, float b, float[] out) {
        // 白平衡：暖调抬红压蓝
        float t = p.temperature / 100f;
        if (t != 0) {
            r *= 1f + t * 0.16f;
            b *= 1f - t * 0.16f;
        }
        float ti = p.tint / 100f;
        if (ti != 0) {
            g *= 1f - ti * 0.10f;
        }

        if (p.exposure != 0) {
            float k = (float) Math.pow(2, p.exposure);
            r *= k;
            g *= k;
            b *= k;
        }

        if (p.contrast != 0) {
            float c = 1f + p.contrast / 100f * 0.9f;
            float pivot = 0.45f;
            r = (r - pivot) * c + pivot;
            g = (g - pivot) * c + pivot;
            b = (b - pivot) * c + pivot;
        }

        if (p.highlights != 0 || p.shadows != 0) {
            float lum = clamp(luma(r, g, b));
            float hiW = lum * lum;
            float shW = (1f - lum) * (1f - lum);
            float kh = p.highlights / 100f * 0.45f;
            float ks = p.shadows / 100f * 0.45f;
            // 高光：正数往 1 拉、负数往 0 压；阴影反之
            r += kh * hiW * (r - 0f) * 0.5f + ks * shW * (1f - r) * 0.5f;
            g += kh * hiW * (g - 0f) * 0.5f + ks * shW * (1f - g) * 0.5f;
            b += kh * hiW * (b - 0f) * 0.5f + ks * shW * (1f - b) * 0.5f;
        }

        float white = p.whites / 100f * 0.25f;
        float black = p.blacks / 100f * 0.25f;
        if (white != 0 || black != 0) {
            r = r + white * r + black * (1f - r) * 0.5f;
            g = g + white * g + black * (1f - g) * 0.5f;
            b = b + white * b + black * (1f - b) * 0.5f;
        }

        if (p.curveRGB != null) {
            r = curve(p.curveRGB, r);
            g = curve(p.curveRGB, g);
            b = curve(p.curveRGB, b);
        }
        if (p.curveR != null) r = curve(p.curveR, r);
        if (p.curveG != null) g = curve(p.curveG, g);
        if (p.curveB != null) b = curve(p.curveB, b);

        float sat = p.saturation / 100f;
        if (sat != 0) {
            float l = luma(r, g, b);
            r = l + (r - l) * (1f + sat);
            g = l + (g - l) * (1f + sat);
            b = l + (b - l) * (1f + sat);
        }
        float vib = p.vibrance / 100f;
        if (vib != 0) {
            // 越不饱和的颜色受的影响越大
            float mx = Math.max(r, Math.max(g, b));
            float mn = Math.min(r, Math.min(g, b));
            float amount = vib * (1f - (mx - mn));
            float l = luma(r, g, b);
            r = l + (r - l) * (1f + amount);
            g = l + (g - l) * (1f + amount);
            b = l + (b - l) * (1f + amount);
        }

        if (p.splitShadowSat != 0 || p.splitHighlightSat != 0) {
            float lum = clamp(luma(r, g, b));
            float bal = p.splitBalance / 100f;
            float split = clamp((lum - 0.5f) + bal * 0.5f + 0.5f);
            float hiW = split * split;
            float shW = (1f - split) * (1f - split);
            float[] sh = hueRGB(p.splitShadowHue);
            float[] hi = hueRGB(p.splitHighlightHue);
            float ks = p.splitShadowSat / 100f * 0.30f;
            float kh = p.splitHighlightSat / 100f * 0.30f;
            r += (sh[0] - 0.5f) * ks * shW * 2f + (hi[0] - 0.5f) * kh * hiW * 2f;
            g += (sh[1] - 0.5f) * ks * shW * 2f + (hi[1] - 0.5f) * kh * hiW * 2f;
            b += (sh[2] - 0.5f) * ks * shW * 2f + (hi[2] - 0.5f) * kh * hiW * 2f;
        }

        out[0] = clamp(r);
        out[1] = clamp(g);
        out[2] = clamp(b);
    }

    private static float curve(float[] c, float v) {
        float x = clamp(v) * 255f;
        int i = (int) x;
        if (i >= 255) return clamp(c[255]);
        float f = x - i;
        return c[i] + (c[i + 1] - c[i]) * f;
    }

    /** 色相（0~360）→ 该色相最饱和时的 RGB，用于分离色调 */
    private static float[] hueRGB(float hue) {
        float h = ((hue % 360f) + 360f) % 360f / 60f;
        int i = (int) h;
        float f = h - i;
        float q = 1 - f, t = f;
        switch (i) {
            case 0: return new float[]{1, t, 0};
            case 1: return new float[]{q, 1, 0};
            case 2: return new float[]{0, 1, t};
            case 3: return new float[]{0, q, 1};
            case 4: return new float[]{t, 0, 1};
            default: return new float[]{1, 0, q};
        }
    }

    private static float luma(float r, float g, float b) {
        return 0.2126f * r + 0.7152f * g + 0.0722f * b;
    }

    private static float clamp(float v) {
        return v < 0 ? 0 : (v > 1 ? 1 : v);
    }

    private static int to8(float v) {
        int i = Math.round(clamp(v) * 255f);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }

    // ======================= 应用到图像 =======================

    /**
     * 逐像素套 LUT（三线性插值）。
     *
     * <p>按条带处理而不是整幅 getPixels：12MP 全读出来是 48MB，再叠一张输出位图
     * 很容易在低端机上 OOM。</p>
     */
    public Bitmap apply(Bitmap src) {
        if (src == null) return null;
        int w = src.getWidth(), h = src.getHeight();
        if (w <= 0 || h <= 0) return src;
        Bitmap out;
        try {
            out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        } catch (Throwable t) {
            return src;
        }
        int band = Math.max(1, Math.min(h, 800_000 / Math.max(1, w)));
        int[] px = new int[w * band];
        for (int y = 0; y < h; y += band) {
            int rows = Math.min(band, h - y);
            int n = w * rows;
            src.getPixels(px, 0, w, 0, y, w, rows);
            for (int i = 0; i < n; i++) {
                px[i] = map(px[i]);
            }
            out.setPixels(px, 0, w, 0, y, w, rows);
        }
        return out;
    }

    /** 纯增益表（白平衡用）：每个通道各乘一个系数 */
    public static LutFilter fromGains(float r, float g, float b) {
        if (Math.abs(r - 1f) < 0.001f && Math.abs(g - 1f) < 0.001f
                && Math.abs(b - 1f) < 0.001f) {
            return null;
        }
        int[] cube = new int[N * N * N];
        for (int bi = 0; bi < N; bi++) {
            for (int gi = 0; gi < N; gi++) {
                for (int ri = 0; ri < N; ri++) {
                    int R = to8(ri / (N - 1f) * r);
                    int G = to8(gi / (N - 1f) * g);
                    int B = to8(bi / (N - 1f) * b);
                    cube[(bi * N + gi) * N + ri] = 0xFF000000 | (R << 16) | (G << 8) | B;
                }
            }
        }
        return new LutFilter(cube);
    }

    /**
     * 复合：先套本表、再套 after。用于把白平衡叠到滤镜上，
     * 保证预览、照片、录像拿到的是同一张合并表。
     */
    public LutFilter compose(LutFilter after) {
        if (after == null || after == this) return this;
        int[] cube = new int[lut.length];
        for (int i = 0; i < lut.length; i++) {
            cube[i] = after.sample(lut[i]);
        }
        return new LutFilter(cube);
    }

    /** 在表里三线性插值取色（compose 用） */
    private int sample(int argb) {
        int r = (argb >> 16) & 0xFF;
        int g = (argb >> 8) & 0xFF;
        int b = argb & 0xFF;
        int ri = (r * (N - 1)) / 255;
        int gi = (g * (N - 1)) / 255;
        int bi = (b * (N - 1)) / 255;
        float fr = r * (N - 1) / 255f - ri;
        float fg = g * (N - 1) / 255f - gi;
        float fb = b * (N - 1) / 255f - bi;
        int r1 = Math.min(ri + 1, N - 1);
        int g1 = Math.min(gi + 1, N - 1);
        int b1 = Math.min(bi + 1, N - 1);
        int c000 = lut[(bi * N + gi) * N + ri];
        int c100 = lut[(bi * N + gi) * N + r1];
        int c010 = lut[(bi * N + g1) * N + ri];
        int c110 = lut[(bi * N + g1) * N + r1];
        int c001 = lut[(b1 * N + gi) * N + ri];
        int c101 = lut[(b1 * N + gi) * N + r1];
        int c011 = lut[(b1 * N + g1) * N + ri];
        int c111 = lut[(b1 * N + g1) * N + r1];
        float w000 = (1 - fr) * (1 - fg) * (1 - fb);
        float w100 = fr * (1 - fg) * (1 - fb);
        float w010 = (1 - fr) * fg * (1 - fb);
        float w110 = fr * fg * (1 - fb);
        float w001 = (1 - fr) * (1 - fg) * fb;
        float w101 = fr * (1 - fg) * fb;
        float w011 = (1 - fr) * fg * fb;
        float w111 = fr * fg * fb;
        int R = interp(c000, c100, c010, c110, c001, c101, c011, c111,
                w000, w100, w010, w110, w001, w101, w011, w111, 16);
        int G = interp(c000, c100, c010, c110, c001, c101, c011, c111,
                w000, w100, w010, w110, w001, w101, w011, w111, 8);
        int B = interp(c000, c100, c010, c110, c001, c101, c011, c111,
                w000, w100, w010, w110, w001, w101, w011, w111, 0);
        return 0xFF000000 | (R << 16) | (G << 8) | B;
    }

    /**
     * 导出成 Media3 能吃的 2D 展开 LUT（N x N²，ARGB_8888），用来把滤镜烘焙进视频。
     *
     * <p>布局按 {@code SingleColorLut} 的约定：像素 (x=蓝, y=N*红+绿)，
     * 也就是本类 lut[]（索引 (b*N+g)*N+r）做一次转置。</p>
     */
    public Bitmap toHaldBitmap() {
        int[] px = toHaldColors();
        try {
            Bitmap bmp = Bitmap.createBitmap(N, N * N, Bitmap.Config.ARGB_8888);
            bmp.setPixels(px, 0, N, 0, 0, N, N * N);
            return bmp;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 与 toHaldBitmap 同布局的 ARGB 数组，GL 上传纹理用 */
    public int[] toHaldColors() {
        int[] px = new int[N * N * N];
        for (int r = 0; r < N; r++) {
            for (int g = 0; g < N; g++) {
                for (int b = 0; b < N; b++) {
                    px[(r * N + g) * N + b] = lut[(b * N + g) * N + r];
                }
            }
        }
        return px;
    }

    /** 三线性插值取色 */
    private int map(int argb) {
        int r = (argb >> 16) & 0xFF;
        int g = (argb >> 8) & 0xFF;
        int b = argb & 0xFF;

        int ri = (r * (N - 1)) / 255;
        int gi = (g * (N - 1)) / 255;
        int bi = (b * (N - 1)) / 255;
        float fr = r * (N - 1) / 255f - ri;
        float fg = g * (N - 1) / 255f - gi;
        float fb = b * (N - 1) / 255f - bi;

        int r1 = Math.min(ri + 1, N - 1);
        int g1 = Math.min(gi + 1, N - 1);
        int b1 = Math.min(bi + 1, N - 1);

        int c000 = lut[(bi * N + gi) * N + ri];
        int c100 = lut[(bi * N + gi) * N + r1];
        int c010 = lut[(bi * N + g1) * N + ri];
        int c110 = lut[(bi * N + g1) * N + r1];
        int c001 = lut[(b1 * N + gi) * N + ri];
        int c101 = lut[(b1 * N + gi) * N + r1];
        int c011 = lut[(b1 * N + g1) * N + ri];
        int c111 = lut[(b1 * N + g1) * N + r1];

        float w000 = (1 - fr) * (1 - fg) * (1 - fb);
        float w100 = fr * (1 - fg) * (1 - fb);
        float w010 = (1 - fr) * fg * (1 - fb);
        float w110 = fr * fg * (1 - fb);
        float w001 = (1 - fr) * (1 - fg) * fb;
        float w101 = fr * (1 - fg) * fb;
        float w011 = (1 - fr) * fg * fb;
        float w111 = fr * fg * fb;

        int R = interp(c000, c100, c010, c110, c001, c101, c011, c111,
                w000, w100, w010, w110, w001, w101, w011, w111, 16);
        int G = interp(c000, c100, c010, c110, c001, c101, c011, c111,
                w000, w100, w010, w110, w001, w101, w011, w111, 8);
        int B = interp(c000, c100, c010, c110, c001, c101, c011, c111,
                w000, w100, w010, w110, w001, w101, w011, w111, 0);
        return 0xFF000000 | (R << 16) | (G << 8) | B;
    }

    private static int interp(int c000, int c100, int c010, int c110,
                              int c001, int c101, int c011, int c111,
                              float w000, float w100, float w010, float w110,
                              float w001, float w101, float w011, float w111,
                              int shift) {
        float v = ((c000 >> shift) & 0xFF) * w000
                + ((c100 >> shift) & 0xFF) * w100
                + ((c010 >> shift) & 0xFF) * w010
                + ((c110 >> shift) & 0xFF) * w110
                + ((c001 >> shift) & 0xFF) * w001
                + ((c101 >> shift) & 0xFF) * w101
                + ((c011 >> shift) & 0xFF) * w011
                + ((c111 >> shift) & 0xFF) * w111;
        int i = Math.round(v);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }
}