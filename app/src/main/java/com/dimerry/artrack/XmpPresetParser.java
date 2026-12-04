package com.dimerry.artrack;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightroom / Camera Raw 的 .xmp 预设解析。
 *
 * <p>XMP 预设是**参数**不是 LUT：里面记的是曝光、对比、曲线、分离色调这些滑块值。
 * 这里只取能可靠映射的部分，烘焙成 LUT 后近似还原；以下这些明确不支持：
 * 局部蒙版/径向滤镜、Clarity、Dehaze、纹理、降噪、镜头校正、相机配置文件
 * （Profile 决定了基础色彩，不解析它就只能得到近似色）。</p>
 */
public final class XmpPresetParser {

    private static final Pattern PAIR =
            Pattern.compile("(-?\\d+(?:\\.\\d+)?)\\s*,\\s*(-?\\d+(?:\\.\\d+)?)");

    private XmpPresetParser() {
    }

    public static FilterParams parse(String xml, String fallbackName) {
        FilterParams p = new FilterParams();
        p.name = firstNonEmpty(str(xml, "PresetName"), str(xml, "ShortName"),
                str(xml, "Name"), fallbackName);
        p.exposure = num(xml, "Exposure2012", 0);
        p.contrast = num(xml, "Contrast2012", 0);
        p.highlights = num(xml, "Highlights2012", 0);
        p.shadows = num(xml, "Shadows2012", 0);
        p.whites = num(xml, "Whites2012", 0);
        p.blacks = num(xml, "Blacks2012", 0);
        p.vibrance = num(xml, "Vibrance", 0);
        p.saturation = num(xml, "Saturation", 0);
        p.tint = num(xml, "Tint", 0);

        // 色温：预设里可能是 -100~100 的相对值，也可能是 2000~50000 的开尔文
        float temp = num(xml, "Temperature", 0);
        if (Math.abs(temp) > 100) {
            temp = (temp - 5500f) / 50f;
            temp = Math.max(-100, Math.min(100, temp));
        }
        p.temperature = temp;

        p.splitShadowHue = num(xml, "SplitToningShadowHue", 0);
        p.splitShadowSat = num(xml, "SplitToningShadowSaturation", 0);
        p.splitHighlightHue = num(xml, "SplitToningHighlightHue", 0);
        p.splitHighlightSat = num(xml, "SplitToningHighlightSaturation", 0);
        p.splitBalance = num(xml, "SplitToningBalance", 0);

        p.curveRGB = curve(xml, "ToneCurvePV2012");
        p.curveR = curve(xml, "ToneCurvePV2012Red");
        p.curveG = curve(xml, "ToneCurvePV2012Green");
        p.curveB = curve(xml, "ToneCurvePV2012Blue");

        if (p.name == null || p.name.trim().isEmpty()) p.name = "导入预设";
        return p;
    }

    /** 曲线：把 l 个 (x,y) 控制点线性插值成 256 点表 */
    private static float[] curve(String xml, String key) {
        String body = element(xml, key);
        if (body == null) return null;
        Matcher m = PAIR.matcher(body);
        List<float[]> pts = new ArrayList<>();
        while (m.find()) {
            try {
                float x = Float.parseFloat(m.group(1));
                float y = Float.parseFloat(m.group(2));
                if (x >= 0 && x <= 255) pts.add(new float[]{x, y});
            } catch (NumberFormatException ignore) {
            }
        }
        if (pts.size() < 2) return null;
        pts.sort((a, b) -> Float.compare(a[0], b[0]));

        float[] c = new float[256];
        int k = 0;
        for (int i = 0; i < 256; i++) {
            while (k + 1 < pts.size() && pts.get(k + 1)[0] < i) k++;
            float[] a = pts.get(k);
            float[] b = pts.get(Math.min(k + 1, pts.size() - 1));
            float y;
            if (b[0] <= a[0]) {
                y = a[1];
            } else {
                float t = (i - a[0]) / (b[0] - a[0]);
                t = Math.max(0, Math.min(1, t));
                y = a[1] + (b[1] - a[1]) * t;
            }
            c[i] = Math.max(0, Math.min(255, y)) / 255f;
        }
        return c;
    }

    /** 属性形式 crs:Foo="1" 或元素形式 <crs:Foo>1</crs:Foo> */
    private static String str(String xml, String key) {
        Matcher a = Pattern.compile("(?<![\\w:])(?:[\\w]+:)?" + key + "\\s*=\\s*\"([^\"]*)\"").matcher(xml);
        if (a.find()) return a.group(1).trim();
        String body = element(xml, key);
        return body == null ? null : body.trim();
    }

    private static float num(String xml, String key, float def) {
        String s = str(xml, key);
        if (s == null || s.isEmpty()) return def;
        try {
            return Float.parseFloat(s.replace("+", ""));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String element(String xml, String key) {
        Matcher m = Pattern.compile("(?s)<(?:[\\w]+:)?" + key + "\\b[^>]*>(.*?)</(?:[\\w]+:)?" + key + ">")
                .matcher(xml);
        return m.find() ? m.group(1) : null;
    }

    private static String firstNonEmpty(String... vals) {
        for (String v : vals) if (v != null && !v.trim().isEmpty()) return v.trim();
        return null;
    }
}