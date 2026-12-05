package com.dimerry.artrack;

import android.content.Context;
import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.SystemClock;
import android.util.SizeF;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 后置镜头枚举与 35mm 等效焦距计算。
 *
 * <p>CameraX 只看得到公开的相机 ID（通常是主摄；这台 K20 Pro 只有 [0, 1]），
 * 厂商把广角/长焦挂在 20/21/60-63 这类未公开 ID 上。这里照 PhotonCamera
 * 的做法逐个探测：能读到 characteristics 就参与焦距计算，读不到就跳过。</p>
 *
 * <p>等效焦距 = 物理焦距 × 43.2666mm / 传感器对角线。有源阵列小于像素阵列时
 * 按比例修正传感器尺寸，否则超广角这类会偏。</p>
 */
final class CameraLensInfo {

    /** 厂商隐藏的后置镜头 ID（MIUI 等机型把超广角/长焦挂在这里） */
    private static final String[] PROBE_IDS = {"20", "21", "22", "23", "60", "61", "62", "63"};
    /** 35mm 全画幅 36×24 的对角线 */
    private static final double FILM_DIAGONAL_MM = 43.2666;
    private static final long CACHE_MS = 10_000;

    static final class Lens {
        final String id;
        final float focalMm;
        /** 35mm 等效焦距 */
        final float eqMm;

        Lens(String id, float focalMm, float eqMm) {
            this.id = id;
            this.focalMm = focalMm;
            this.eqMm = eqMm;
        }
    }

    private static List<Lens> cache;
    private static long cacheAt;

    private CameraLensInfo() {
    }

    /** 当前设备可读到的后置镜头，按等效焦距升序；10 秒内复用结果 */
    static synchronized List<Lens> backLenses(Context ctx) {
        long now = SystemClock.elapsedRealtime();
        if (cache != null && now - cacheAt < CACHE_MS) return cache;
        cache = probe(ctx);
        cacheAt = now;
        return cache;
    }

    /** 例如「15 / 26 / 53 mm（3 个）」，供设置页展示 */
    static String summary(Context ctx) {
        List<Lens> lenses = backLenses(ctx);
        if (lenses.isEmpty()) return "未探测到";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lenses.size(); i++) {
            if (i > 0) sb.append(" / ");
            sb.append(Math.round(lenses.get(i).eqMm));
        }
        return sb.append(" mm（").append(lenses.size()).append(" 个）").toString();
    }

    private static List<Lens> probe(Context ctx) {
        List<Lens> out = new ArrayList<>();
        CameraManager cm = null;
        Set<String> ids = new LinkedHashSet<>();
        try {
            cm = (CameraManager) ctx.getApplicationContext().getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return out;
            Collections.addAll(ids, cm.getCameraIdList());
        } catch (Throwable t) {
            return out;
        }
        Collections.addAll(ids, PROBE_IDS);

        for (String id : ids) {
            CameraCharacteristics c;
            try {
                c = cm.getCameraCharacteristics(id);
            } catch (Throwable t) {
                continue;       // 未公开且这台机器不认的 ID
            }
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
            float eq = equivalent35mm(c);
            if (eq <= 0f) continue;
            out.add(new Lens(id, firstFocal(c), eq));
        }

        // 同一个镜头常被挂到多个 ID（0/60/62/63）：按等效焦距去重，保留先出现的
        out.sort((a, b) -> Float.compare(a.eqMm, b.eqMm));
        List<Lens> dedup = new ArrayList<>();
        for (Lens lens : out) {
            boolean dup = false;
            for (Lens kept : dedup) {
                if (Math.abs(lens.eqMm - kept.eqMm) < 0.8f) {
                    dup = true;
                    break;
                }
            }
            if (!dup) dedup.add(lens);
        }
        return dedup;
    }

    private static float firstFocal(CameraCharacteristics c) {
        float[] focals = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        return focals == null || focals.length == 0 ? 0f : focals[0];
    }

    private static float equivalent35mm(CameraCharacteristics c) {
        float focal = firstFocal(c);
        SizeF sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (focal <= 0f || sensor == null) return 0f;
        float sensorW = sensor.getWidth();
        float sensorH = sensor.getHeight();
        Rect active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        android.util.Size pixel = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        if (active != null && pixel != null && pixel.getWidth() > 0 && pixel.getHeight() > 0) {
            sensorW *= (float) active.width() / pixel.getWidth();
            sensorH *= (float) active.height() / pixel.getHeight();
        }
        if (sensorW <= 0f || sensorH <= 0f) return 0f;
        double diag = Math.sqrt(sensorW * sensorW + sensorH * sensorH);
        if (diag <= 0d) return 0f;
        float eq = (float) (focal * FILM_DIAGONAL_MM / diag);
        // 8mm 以下是鱼眼/异常值；300mm 以上基本是错读
        return eq >= 8f && eq <= 300f ? eq : 0f;
    }
}
