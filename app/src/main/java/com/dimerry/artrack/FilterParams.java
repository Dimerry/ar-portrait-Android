package com.dimerry.artrack;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 一组颜色参数。内置滤镜和从 Lightroom XMP 解析出来的预设都归一到这里，
 * 再烘焙成 3D LUT —— 预览和成片走同一个 LUT，所见即所得。
 *
 * <p>单位跟 Lightroom 对齐：exposure 是 EV，其余 -100~100，曲线是 0~1 的 256 点查找表。</p>
 */
public final class FilterParams {

    public String name = "";
    public float exposure;
    public float contrast;
    public float highlights;
    public float shadows;
    public float whites;
    public float blacks;
    public float temperature;
    public float tint;
    public float vibrance;
    public float saturation;
    public float splitShadowHue;
    public float splitShadowSat;
    public float splitHighlightHue;
    public float splitHighlightSat;
    public float splitBalance;

    /** 每个通道 256 点曲线，null 表示不变 */
    public float[] curveR;
    public float[] curveG;
    public float[] curveB;
    /** 主曲线 */
    public float[] curveRGB;

    public boolean isIdentity() {
        return exposure == 0 && contrast == 0 && highlights == 0 && shadows == 0
                && whites == 0 && blacks == 0 && temperature == 0 && tint == 0
                && vibrance == 0 && saturation == 0
                && splitShadowSat == 0 && splitHighlightSat == 0
                && curveR == null && curveG == null && curveB == null && curveRGB == null;
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("name", name);
            o.put("exposure", exposure);
            o.put("contrast", contrast);
            o.put("highlights", highlights);
            o.put("shadows", shadows);
            o.put("whites", whites);
            o.put("blacks", blacks);
            o.put("temperature", temperature);
            o.put("tint", tint);
            o.put("vibrance", vibrance);
            o.put("saturation", saturation);
            o.put("splitShadowHue", splitShadowHue);
            o.put("splitShadowSat", splitShadowSat);
            o.put("splitHighlightHue", splitHighlightHue);
            o.put("splitHighlightSat", splitHighlightSat);
            o.put("splitBalance", splitBalance);
            putCurve(o, "curveRGB", curveRGB);
            putCurve(o, "curveR", curveR);
            putCurve(o, "curveG", curveG);
            putCurve(o, "curveB", curveB);
        } catch (Throwable ignore) {
        }
        return o;
    }

    private static void putCurve(JSONObject o, String key, float[] c) throws Exception {
        if (c == null) return;
        JSONArray a = new JSONArray();
        for (float v : c) a.put(Math.round(v * 10000f) / 10000f);
        o.put(key, a);
    }

    public static FilterParams fromJson(JSONObject o) {
        FilterParams p = new FilterParams();
        p.name = o.optString("name", "");
        p.exposure = (float) o.optDouble("exposure", 0);
        p.contrast = (float) o.optDouble("contrast", 0);
        p.highlights = (float) o.optDouble("highlights", 0);
        p.shadows = (float) o.optDouble("shadows", 0);
        p.whites = (float) o.optDouble("whites", 0);
        p.blacks = (float) o.optDouble("blacks", 0);
        p.temperature = (float) o.optDouble("temperature", 0);
        p.tint = (float) o.optDouble("tint", 0);
        p.vibrance = (float) o.optDouble("vibrance", 0);
        p.saturation = (float) o.optDouble("saturation", 0);
        p.splitShadowHue = (float) o.optDouble("splitShadowHue", 0);
        p.splitShadowSat = (float) o.optDouble("splitShadowSat", 0);
        p.splitHighlightHue = (float) o.optDouble("splitHighlightHue", 0);
        p.splitHighlightSat = (float) o.optDouble("splitHighlightSat", 0);
        p.splitBalance = (float) o.optDouble("splitBalance", 0);
        p.curveRGB = getCurve(o, "curveRGB");
        p.curveR = getCurve(o, "curveR");
        p.curveG = getCurve(o, "curveG");
        p.curveB = getCurve(o, "curveB");
        return p;
    }

    private static float[] getCurve(JSONObject o, String key) {
        JSONArray a = o.optJSONArray(key);
        if (a == null || a.length() != 256) return null;
        float[] c = new float[256];
        for (int i = 0; i < 256; i++) c[i] = (float) a.optDouble(i, i / 255f);
        return c;
    }
}