package com.dimerry.artrack;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 滤镜清单：内置几套（纯参数，没有版权素材）+ 用户导入的 Lightroom 预设。
 *
 * <p>导入的预设解析成参数后存成 json，下次启动重新烘焙 LUT（一张表几毫秒），
 * 比存二进制 LUT 更好改、也更容易看出参数。</p>
 */
public final class FilterStore {

    private static final String TAG = "FilterStore";
    public static final String ID_NONE = "none";

    public static final class Item {
        public final String id;
        public final String name;
        public final FilterParams params;
        public final boolean builtin;
        /** 非空表示这张表不靠参数烘焙，而是直接读 assets 里现成的 33³ LUT */
        private final String asset;
        private final Context appCtx;
        private LutFilter lut;

        Item(Context ctx, String id, String name, FilterParams params, boolean builtin, String asset) {
            this.appCtx = ctx;
            this.id = id;
            this.name = name;
            this.params = params;
            this.builtin = builtin;
            this.asset = asset;
        }

        /** 懒加载：只有被预览或选中时才建表 */
        public synchronized LutFilter lut() {
            if (lut == null) {
                try {
                    if (asset != null) {
                        Bitmap bmp = null;
                        try (InputStream in = appCtx.getAssets().open(asset)) {
                            bmp = BitmapFactory.decodeStream(in);
                        }
                        lut = LutFilter.fromHaldBitmap(bmp);
                        if (bmp != null) bmp.recycle();
                    } else if (params != null) {
                        lut = LutFilter.from(params);
                    }
                } catch (Throwable t) {
                    android.util.Log.w("FilterStore", "load filter failed: " + name, t);
                }
            }
            return lut;
        }
    }

    private final Context ctx;
    private final File dir;
    private final List<Item> items = new ArrayList<>();

    public FilterStore(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.dir = new File(this.ctx.getFilesDir(), "filters");
        load();
    }

    public List<Item> items() {
        return items;
    }

    public Item byId(String id) {
        for (Item it : items) if (it.id.equals(id)) return it;
        return items.isEmpty() ? null : items.get(0);
    }

    private void load() {
        items.clear();
        items.add(new Item(ctx, ID_NONE, "原图", new FilterParams(), true, null));
        items.add(new Item(ctx, "builtin:chrome", "Classic Chrome", classicChrome(), true, null));
        // 胶片模拟：离线用 Adobe 的 Look 套在 HALD 恒等色卡上导出，再转成 33³ LUT 打进 assets
        items.add(new Item(ctx, "builtin:classic_neg", "CLASSIC Neg", null, true,
                "luts/classic_neg.png"));
        items.add(new Item(ctx, "builtin:nostalgic_neg", "NOSTALGIC Neg", null, true,
                "luts/nostalgic_neg.png"));
        items.add(new Item(ctx, "builtin:teal_orange", "Teal & Orange", null, true,
                "luts/teal_orange.png"));
        for (BuiltinPreset p : builtins()) {
            items.add(new Item(ctx, "builtin:" + p.key, p.name, p.params, true, null));
        }
        if (dir.exists() || dir.mkdirs()) {
            File[] files = dir.listFiles((d, n) -> n.endsWith(".json"));
            if (files != null) {
                for (File f : files) {
                    try {
                        String s = readFile(f);
                        FilterParams p = FilterParams.fromJson(new JSONObject(s));
                        String base = f.getName().substring(0, f.getName().length() - 5);
                        String name = p.name != null && !p.name.isEmpty() ? p.name : base;
                        items.add(new Item(ctx, "file:" + base, name, p, false, null));
                    } catch (Throwable t) {
                        Log.w(TAG, "load filter failed " + f.getName(), t);
                    }
                }
            }
        }
    }

    /** 导入 .xmp 预设，返回新条目（失败返回 null） */
    public Item importXmp(Uri uri) {
        String text;
        try {
            text = readStream(uri);
        } catch (Throwable t) {
            Log.w(TAG, "read xmp failed", t);
            return null;
        }
        String fallback = "导入预设";
        try {
            String seg = uri.getLastPathSegment();
            if (seg != null) {
                int slash = seg.lastIndexOf('/');
                if (slash >= 0) seg = seg.substring(slash + 1);
                if (seg.toLowerCase().endsWith(".xmp")) {
                    seg = seg.substring(0, seg.length() - 4);
                }
                fallback = seg;
            }
        } catch (Throwable ignore) {
        }
        FilterParams p = XmpPresetParser.parse(text, fallback);
        if (p.isIdentity()) {
            // 参数全空：多半是不认识的结构，别塞进列表里骗人
            return null;
        }
        String base = safeName(p.name);
        if (base.isEmpty()) base = "preset_" + System.currentTimeMillis();
        File out = new File(dir, base + ".json");
        int n = 1;
        while (out.exists()) out = new File(dir, base + "_" + (n++) + ".json");
        try (FileOutputStream fos = new FileOutputStream(out)) {
            fos.write(p.toJson().toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Log.w(TAG, "save preset failed", t);
            return null;
        }
        load();
        String id = "file:" + out.getName().substring(0, out.getName().length() - 5);
        return byId(id);
    }

    public void delete(String id) {
        if (id == null || !id.startsWith("file:")) return;
        File f = new File(dir, id.substring(5) + ".json");
        //noinspection ResultOfMethodCallIgnored
        f.delete();
        load();
    }

    // ======================= 内置滤镜 =======================

    private static final class BuiltinPreset {
        final String key;
        final String name;
        final FilterParams params;

        BuiltinPreset(String key, String name, FilterParams params) {
            this.key = key;
            this.name = name;
            this.params = params;
        }
    }

    private static List<BuiltinPreset> builtins() {
        List<BuiltinPreset> out = new ArrayList<>();

        FilterParams clean = base("清透");
        clean.contrast = 14;
        clean.highlights = -14;
        clean.shadows = 10;
        clean.vibrance = 12;
        clean.exposure = 0.05f;
        out.add(new BuiltinPreset("clean", clean.name, clean));

        FilterParams film = base("胶片");
        film.temperature = 14;
        film.contrast = -6;
        film.highlights = -18;
        film.shadows = 16;
        film.blacks = 8;
        film.saturation = -8;
        film.splitShadowHue = 30;
        film.splitShadowSat = 12;
        film.splitHighlightHue = 45;
        film.splitHighlightSat = 12;
        film.curveRGB = curve(new float[]{0, 0.06f, 0.5f, 0.52f, 1, 0.96f});
        out.add(new BuiltinPreset("film", film.name, film));

        FilterParams bw = base("黑白");
        bw.saturation = -100;
        bw.contrast = 16;
        bw.curveRGB = curve(new float[]{0, 0, 0.25f, 0.20f, 0.75f, 0.80f, 1, 1});
        out.add(new BuiltinPreset("bw", bw.name, bw));

        FilterParams cool = base("冷调");
        cool.temperature = -18;
        cool.tint = -4;
        cool.saturation = -6;
        cool.splitShadowHue = 210;
        cool.splitShadowSat = 14;
        out.add(new BuiltinPreset("cool", cool.name, cool));

        FilterParams warm = base("暖阳");
        warm.temperature = 20;
        warm.exposure = 0.08f;
        warm.highlights = -10;
        warm.vibrance = 10;
        warm.splitHighlightHue = 38;
        warm.splitHighlightSat = 14;
        out.add(new BuiltinPreset("warm", warm.name, warm));

        FilterParams fade = base("褪色");
        fade.contrast = -20;
        fade.blacks = 14;
        fade.saturation = -14;
        fade.curveRGB = curve(new float[]{0, 0.08f, 0.5f, 0.5f, 1, 0.94f});
        out.add(new BuiltinPreset("fade", fade.name, fade));

        FilterParams night = base("夜色");
        night.exposure = -0.12f;
        night.contrast = 18;
        night.shadows = -22;
        night.saturation = -8;
        night.temperature = -6;
        out.add(new BuiltinPreset("night", night.name, night));

        return out;
    }

    /** 自己按 Classic Chrome 的观感手调的一套参数 */
    private static FilterParams classicChrome() {
        FilterParams p = base("Classic Chrome");
        p.saturation = -16;
        p.vibrance = -6;
        p.contrast = 7;
        p.highlights = -14;
        p.shadows = 9;
        p.blacks = 5;
        p.temperature = -4;
        p.splitShadowHue = 200;
        p.splitShadowSat = 9;
        p.splitHighlightHue = 42;
        p.splitHighlightSat = 6;
        p.curveRGB = curve(new float[]{0, 0.035f, 0.25f, 0.235f, 0.75f, 0.79f, 1, 0.985f});
        return p;
    }

    private static FilterParams base(String name) {
        FilterParams p = new FilterParams();
        p.name = name;
        return p;
    }

    /** 控制点 {x0,y0,x1,y1,...}（0~1）→ 256 点表 */
    private static float[] curve(float[] pts) {
        float[] c = new float[256];
        int k = 0;
        for (int i = 0; i < 256; i++) {
            float x = i / 255f;
            while (k + 2 < pts.length && pts[k + 2] <= x) k += 2;
            float ax = pts[k], ay = pts[k + 1];
            float bx = k + 2 < pts.length ? pts[k + 2] : 1f;
            float by = k + 3 < pts.length ? pts[k + 3] : 1f;
            float t = bx > ax ? (x - ax) / (bx - ax) : 0f;
            t = Math.max(0, Math.min(1, t));
            c[i] = ay + (by - ay) * t;
        }
        return c;
    }

    // ======================= io =======================

    private static String readFile(File f) throws Exception {
        try (InputStream in = new java.io.FileInputStream(f)) {
            return read(in);
        }
    }

    private String readStream(Uri uri) throws Exception {
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IllegalStateException("openInputStream null");
            return read(in);
        }
    }

    private static String read(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        long total = 0;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > 4 * 1024 * 1024) break;      // 预设不会有这么大
            bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String safeName(String name) {
        if (name == null) return "";
        return name.replaceAll("[\\\\/:*?\"<>|\\s]+", "_").trim();
    }
}