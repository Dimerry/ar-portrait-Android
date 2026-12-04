package com.dimerry.artrack;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 本地拍摄队列：记录「已存相册、尚未手动上传云端」的拍摄条目。
 * 照片本体留在 files/captures，短视频留在 files/clips，重启后仍可上传。
 */
public class CaptureQueue {

    private static final String TAG = "CaptureQueue";
    private static final String PREFS = "arcaptures";
    private static final String KEY = "entries";
    /** 队列记录上限，超出后丢弃最老的已上传条目 */
    private static final int MAX_ENTRIES = 200;

    public static class Entry {
        /** 文件名，与相册中的 DISPLAY_NAME 一致，用于回配 */
        public String photoName;
        /** 原图绝对路径（持久目录） */
        public String photoPath;
        /** 短视频绝对路径，可空 */
        public String videoPath;
        /** 后端记录 id，非空表示已上传 */
        public String remoteId;
        public long ts;
    }

    private final SharedPreferences sp;

    public CaptureQueue(Context c) {
        sp = c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public synchronized List<Entry> all() {
        List<Entry> list = new ArrayList<>();
        String raw = sp.getString(KEY, null);
        if (raw == null || raw.isEmpty()) return list;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Entry e = new Entry();
                e.photoName = o.optString("photoName", null);
                e.photoPath = o.optString("photoPath", null);
                e.videoPath = o.optString("videoPath", null);
                e.remoteId = o.optString("remoteId", null);
                e.ts = o.optLong("ts", 0);
                list.add(e);
            }
        } catch (Throwable t) {
            Log.w(TAG, "read queue failed", t);
        }
        return list;
    }

    public synchronized Entry findByPhotoName(String name) {
        if (isBlank(name)) return null;
        Entry hit = null;
        for (Entry e : all()) {
            if (name.equals(e.photoName)) hit = e;     // 同名取最新
        }
        return hit;
    }

    public synchronized void add(Entry e) {
        List<Entry> list = all();
        list.add(e);
        trim(list);
        save(list);
    }

    /**
     * 裁剪已上传的历史条目：总量超过上限时优先丢掉最老的已上传记录，
     * 避免 SharedPreferences 里的 JSON 无上限增长（照片文件本身不动）。
     */
    private void trim(List<Entry> list) {
        if (list.size() <= MAX_ENTRIES) return;
        int remove = list.size() - MAX_ENTRIES;
        for (int i = 0; i < list.size() && remove > 0; ) {
            if (!isBlank(list.get(i).remoteId)) {
                list.remove(i);
                remove--;
            } else {
                i++;
            }
        }
    }

    public synchronized void markUploaded(String photoName, String remoteId) {
        List<Entry> list = all();
        for (Entry e : list) {
            if (photoName != null && photoName.equals(e.photoName)) e.remoteId = remoteId;
        }
        save(list);
    }

    private void save(List<Entry> list) {
        JSONArray arr = new JSONArray();
        for (Entry e : list) {
            JSONObject o = new JSONObject();
            try {
                o.put("photoName", e.photoName == null ? "" : e.photoName);
                o.put("photoPath", e.photoPath == null ? "" : e.photoPath);
                o.put("videoPath", e.videoPath == null ? "" : e.videoPath);
                o.put("remoteId", e.remoteId == null ? "" : e.remoteId);
                o.put("ts", e.ts);
                arr.put(o);
            } catch (Throwable ignore) {
            }
        }
        sp.edit().putString(KEY, arr.toString()).apply();
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
