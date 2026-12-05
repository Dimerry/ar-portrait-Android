package com.dimerry.artrack;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 本地相册数据库：离线版把“云端相册”改为本地数据库。
 * 每条记录对应一张导入照片（可选一段叠加视频），同时也会作为识别目标入 TargetStore。
 */
public final class PhotoDb extends SQLiteOpenHelper {

    private static final String DB_NAME = "photo_album.db";
    private static final int DB_VER = 2;
    private static final String T_PHOTO = "photo";

    private static volatile PhotoDb instance;

    public static PhotoDb get(Context c) {
        PhotoDb db = instance;
        if (db == null) {
            synchronized (PhotoDb.class) {
                db = instance;
                if (db == null) {
                    db = new PhotoDb(c.getApplicationContext());
                    instance = db;
                }
            }
        }
        return db;
    }

    public static class Photo {
        public long id;
        public String name;
        /** 本地照片文件绝对路径（应用私有目录） */
        public String imagePath;
        /** 本地叠加视频绝对路径，可空 */
        public String videoPath;
        /** 导入时间（ms） */
        public long createdAt;
        /** 文件大小（bytes） */
        public long sizeBytes;
        /** 对应 TargetStore 中的文件名（target_*.jpg），用于识别/回收站联动 */
        public String targetFile;
        /** 最近修改时间（ms），重命名时更新 */
        public long updatedAt;

        public boolean hasVideo() {
            return videoPath != null && !videoPath.isEmpty()
                    && new File(videoPath).isFile();
        }

        public String displayName() {
            String n = name == null ? "" : name.trim();
            if (!n.isEmpty()) return n;
            if (createdAt > 0) {
                return "照片 " + android.text.format.DateFormat.format("MM-dd HH:mm", createdAt);
            }
            return "照片";
        }
    }

    private PhotoDb(Context ctx) {
        super(ctx, DB_NAME, null, DB_VER);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE " + T_PHOTO + " ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "name TEXT NOT NULL DEFAULT '',"
                + "image_path TEXT NOT NULL,"
                + "video_path TEXT,"
                + "created_at INTEGER NOT NULL,"
                + "size_bytes INTEGER NOT NULL DEFAULT 0,"
                + "target_file TEXT,"
                + "updated_at INTEGER NOT NULL DEFAULT 0"
                + ")");
        db.execSQL("CREATE INDEX idx_photo_created ON " + T_PHOTO + "(created_at DESC)");
        db.execSQL("CREATE INDEX idx_photo_target ON " + T_PHOTO + "(target_file)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            try { db.execSQL("ALTER TABLE " + T_PHOTO + " ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0"); } catch (Throwable ignore) {}
        }
    }

    public synchronized long insert(Photo p) {
        if (p == null || isBlank(p.imagePath)) return -1;
        ContentValues cv = new ContentValues();
        cv.put("name", p.name == null ? "" : p.name);
        cv.put("image_path", p.imagePath);
        cv.put("video_path", p.videoPath);
        cv.put("created_at", p.createdAt > 0 ? p.createdAt : System.currentTimeMillis());
        cv.put("size_bytes", p.sizeBytes);
        cv.put("target_file", p.targetFile);
        cv.put("updated_at", p.updatedAt);
        long id = getWritableDatabase().insert(T_PHOTO, null, cv);
        p.id = id;
        return id;
    }

    public synchronized List<Photo> all() {
        List<Photo> out = new ArrayList<>();
        Cursor c = getReadableDatabase().query(T_PHOTO, null, null, null, null, null,
                "created_at DESC, id DESC");
        try {
            while (c.moveToNext()) out.add(read(c));
        } finally {
            c.close();
        }
        return out;
    }

    public synchronized Photo byId(long id) {
        Cursor c = getReadableDatabase().query(T_PHOTO, null, "id=?",
                new String[]{String.valueOf(id)}, null, null, null, "1");
        try {
            return c.moveToFirst() ? read(c) : null;
        } finally {
            c.close();
        }
    }

    public synchronized Photo byTargetFile(String targetFile) {
        if (isBlank(targetFile)) return null;
        Cursor c = getReadableDatabase().query(T_PHOTO, null, "target_file=?",
                new String[]{targetFile}, null, null, null, "1");
        try {
            return c.moveToFirst() ? read(c) : null;
        } finally {
            c.close();
        }
    }

    public synchronized void updateVideo(long id, String videoPath) {
        ContentValues cv = new ContentValues();
        cv.put("video_path", videoPath);
        getWritableDatabase().update(T_PHOTO, cv, "id=?", new String[]{String.valueOf(id)});
    }

    /** 重命名照片（只改显示名） */
    public synchronized boolean updateName(long id, String name) {
        if (id <= 0) return false;
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) return false;
        ContentValues cv = new ContentValues();
        cv.put("name", n);
        cv.put("updated_at", System.currentTimeMillis());
        return getWritableDatabase().update(T_PHOTO, cv, "id=?",
                new String[]{String.valueOf(id)}) > 0;
    }

    public synchronized void updateTargetFile(long id, String targetFile) {
        ContentValues cv = new ContentValues();
        cv.put("target_file", targetFile);
        getWritableDatabase().update(T_PHOTO, cv, "id=?", new String[]{String.valueOf(id)});
    }

    /** 删除记录；文件清理由调用方按需处理 */
    public synchronized void delete(long id) {
        getWritableDatabase().delete(T_PHOTO, "id=?", new String[]{String.valueOf(id)});
    }

    public synchronized void deleteByTargetFile(String targetFile) {
        if (isBlank(targetFile)) return;
        getWritableDatabase().delete(T_PHOTO, "target_file=?", new String[]{targetFile});
    }

    public synchronized int count() {
        Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM " + T_PHOTO, null);
        try {
            return c.moveToFirst() ? c.getInt(0) : 0;
        } finally {
            c.close();
        }
    }

    private static Photo read(Cursor c) {
        Photo p = new Photo();
        p.id = c.getLong(c.getColumnIndexOrThrow("id"));
        p.name = c.getString(c.getColumnIndexOrThrow("name"));
        p.imagePath = c.getString(c.getColumnIndexOrThrow("image_path"));
        p.videoPath = c.getString(c.getColumnIndexOrThrow("video_path"));
        p.createdAt = c.getLong(c.getColumnIndexOrThrow("created_at"));
        p.sizeBytes = c.getLong(c.getColumnIndexOrThrow("size_bytes"));
        p.targetFile = c.getString(c.getColumnIndexOrThrow("target_file"));
        int ui = c.getColumnIndex("updated_at");
        p.updatedAt = ui >= 0 ? c.getLong(ui) : 0;
        return p;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
