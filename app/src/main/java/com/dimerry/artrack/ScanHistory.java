package com.dimerry.artrack;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.List;

/**
 * 最近扫描命中的目标（remoteId）热列表。
 *
 * <p>建 TraceAR 目标库时把热目标排在前面：检测轮转按 marker 下标走，几百张目标时
 * 常用的那几张照片会更早被尝试。只存 remoteId，不存图片；本地偏好，不上传。</p>
 */
public final class ScanHistory {

    private static final String PREFS = "artrack";
    private static final String KEY = "recent_targets";
    /** 热列表上限：够覆盖常用照片，又不会让排序和偏好文件无限增长。 */
    public static final int MAX = 50;

    private ScanHistory() {
    }

    /** 最近命中过的 remoteId，最新的在前。 */
    public static synchronized List<String> recent(Context c) {
        List<String> out = new ArrayList<>();
        if (c == null) return out;
        String raw = prefs(c).getString(KEY, "");
        if (raw == null || raw.isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length() && out.size() < MAX; i++) {
                String id = arr.optString(i, "").trim();
                if (!id.isEmpty() && !out.contains(id)) out.add(id);
            }
        } catch (Throwable ignore) {
        }
        return out;
    }

    /** 命中一次：移到最前并落盘。调用方应每个目标每次扫描只调一次。 */
    public static synchronized void touch(Context c, String remoteId) {
        if (c == null || remoteId == null || remoteId.trim().isEmpty()) return;
        String id = remoteId.trim();
        List<String> list = recent(c);
        list.remove(id);
        list.add(0, id);
        while (list.size() > MAX) list.remove(list.size() - 1);
        JSONArray arr = new JSONArray();
        for (String x : list) arr.put(x);
        prefs(c).edit().putString(KEY, arr.toString()).apply();
    }

    /** 排序权重：越小越热；不在列表里的返回 {@link Integer#MAX_VALUE}。 */
    public static int rank(List<String> recent, String remoteId) {
        if (recent == null || remoteId == null) return Integer.MAX_VALUE;
        int i = recent.indexOf(remoteId);
        return i < 0 ? Integer.MAX_VALUE : i;
    }

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
