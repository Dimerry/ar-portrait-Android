package com.dimerry.artrack;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;
import android.util.LruCache;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 多目标照片库：图片落在 filesDir/targets，索引用极简行文本（无需 JSON 依赖）。
 * 索引写盘放到后台单线程，避免主线程 fsync 卡顿。
 *
 * 线程模型：本类是进程内单例（{@link #get}），所有公开方法均加锁，
 * 因为同步线程、分析线程、主线程会并发读写同一份 items。
 */
public class TargetStore {

    private static final String TAG = "TargetStore";
    private static final String INDEX = "index.txt";
    /** 最近命中顺序（文件名，最近的在前），与目标库索引分开存，改坏也只丢"加速提示" */
    private static final String RECENT = "recent.txt";
    /** 最多记住多少个最近命中：够覆盖"来回对准几张照片"就够，太多了等于没优先 */
    private static final int RECENT_MAX = 8;
    /** 回收站：照片移入 targets_trash，索引 trash.txt，条目默认保留 30 天 */
    private static final String TRASH_DIR = "targets_trash";
    private static final String TRASH_INDEX = "trash.txt";
    public static final long TRASH_KEEP_MS = 30L * 24 * 3600 * 1000;
    private static final int THUMB_CACHE_KB = 12 * 1024;
    private static final int THUMB_SIDE = 240;

    private static volatile TargetStore instance;

    /** 全进程共用一个实例，避免多处 new 导致内存视图互相覆盖索引 */
    public static TargetStore get(Context c) {
        TargetStore s = instance;
        if (s == null) {
            synchronized (TargetStore.class) {
                s = instance;
                if (s == null) {
                    s = new TargetStore(c.getApplicationContext());
                    instance = s;
                }
            }
        }
        return s;
    }

    public static class Item {
        public String file;
        public String name;
        public long added;
        /** 云端记录 id（来自 /api/v1/items），本地目标为空 */
        public String remoteId;
        /** 已下载到本地的叠加视频绝对路径，未下载为空 */
        public String videoFile;
    }

    /** 回收站条目 */
    public static class TrashItem {
        public String file;
        public String name;
        public long added;
        /** 移入回收站的时间 */
        public long deletedAt;
        public String videoFile;
    }

    /** 索引串行写线程（带 200ms 去抖：连续改动只落盘一次） */
    private static final ScheduledExecutorService WRITER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "target-index");
                t.setDaemon(true);
                return t;
            });
    /** 待执行的索引写入，新改动会取消上一次未开始的写入 */
    private ScheduledFuture<?> pendingWrite;
    /** 待执行的最近列表写入 */
    private ScheduledFuture<?> pendingRecent;

    private final Context ctx;
    private final File dir;
    private final File trashDir;
    private final List<Item> items = new ArrayList<>();
    private final List<TrashItem> trash = new ArrayList<>();
    /** 最近命中过的目标文件名（最近的在前），用于下次启动时优先比对 */
    private final List<String> recent = new ArrayList<>();
    /** 磁盘索引的最后修改时间，用于跳过无变化的 reload */
    private volatile long indexMtime = -1;
    private volatile long trashMtime = -1;
    /** 目标列表内容代次：新增/删除/重新加载都会递增，供 matcher 判断是否需要重建 */
    private long version;
    private ScheduledFuture<?> pendingTrashWrite;
    private final LruCache<Integer, Bitmap> thumbCache =
            new LruCache<Integer, Bitmap>(THUMB_CACHE_KB) {
                @Override
                protected int sizeOf(Integer key, Bitmap b) {
                    return Math.max(1, (b.getByteCount() + 1023) / 1024);
                }
            };
    private final LruCache<Integer, Bitmap> trashCache =
            new LruCache<Integer, Bitmap>(THUMB_CACHE_KB / 3) {
                @Override
                protected int sizeOf(Integer key, Bitmap b) {
                    return Math.max(1, (b.getByteCount() + 1023) / 1024);
                }
            };

    private TargetStore(Context c) {
        this.ctx = c.getApplicationContext();
        this.dir = new File(ctx.getFilesDir(), "targets");
        if (!dir.exists()) dir.mkdirs();
        this.trashDir = new File(ctx.getFilesDir(), TRASH_DIR);
        if (!trashDir.exists()) trashDir.mkdirs();
        loadIndex();
        loadTrashIndex();
    }

    /** 磁盘索引被其他进程/页面改写后，重新从磁盘加载（内容没变则直接返回） */
    public void reload() {
        // 先等后台写盘落定，否则可能用旧磁盘内容回滚刚加入内存的条目
        flushWrites();
        synchronized (this) {
            File f = new File(dir, INDEX);
            long m = f.exists() ? f.lastModified() : 0L;
            boolean changed = m != indexMtime || m == 0L;
            if (changed) loadIndex();
            File tf = new File(trashDir, TRASH_INDEX);
            long tm = tf.exists() ? tf.lastModified() : 0L;
            if (changed || tm != trashMtime) loadTrashIndex();
        }
    }

    public synchronized List<Item> items() {
        return new ArrayList<>(items);
    }

    public synchronized int size() {
        return items.size();
    }

    /** 目标集合内容版本；只读目标名/图/视频路径时不变 */
    public synchronized long version() {
        return version;
    }

    // ---------------- 索引 ----------------

    private void loadIndex() {
        File f = new File(dir, INDEX);
        indexMtime = f.exists() ? f.lastModified() : 0L;
        items.clear();
        thumbCache.evictAll();
        if (!f.exists()) {
            // 索引没了（被清库/首次启动）：最近命中记录也一并作废
            recent.clear();
            version++;
            return;
        }
        try {
            for (String line : readAll(f)) {
                if (line.trim().isEmpty()) continue;
                String[] p = line.split("\\|", 5);
                if (p.length < 2) continue;
                Item it = new Item();
                it.file = p[0];
                it.name = p[1];
                try {
                    it.added = p.length > 2 ? Long.parseLong(p[2]) : 0L;
                } catch (NumberFormatException ignore) {
                    it.added = 0L;
                }
                it.remoteId = p.length > 3 && !p[3].isEmpty() ? p[3] : null;
                it.videoFile = p.length > 4 && !p[4].isEmpty() ? p[4] : null;
                File img = new File(dir, it.file);
                if (!img.exists()) continue;
                items.add(it);
            }
        } catch (Throwable t) {
            Log.w(TAG, "load index failed", t);
        }
        loadRecent();
        version++;
    }

    // ---------------- 最近命中顺序 ----------------

    /** 读回最近命中顺序；条目已被删除的直接跳过 */
    private void loadRecent() {
        recent.clear();
        File f = new File(dir, RECENT);
        if (!f.exists()) return;
        try {
            for (String line : readAll(f)) {
                String fn = line.trim();
                if (fn.isEmpty() || recent.contains(fn)) continue;
                if (!new File(dir, fn).exists()) continue;
                recent.add(fn);
                if (recent.size() >= RECENT_MAX) break;
            }
        } catch (Throwable t) {
            Log.w(TAG, "load recent failed", t);
        }
    }

    /** 最近命中的目标下标（最近在前）：建库后回填给 FeatureMatcher */
    public synchronized int[] recentIndices() {
        List<Integer> out = new ArrayList<>();
        for (String fn : recent) {
            int idx = indexOfFileName(fn);
            if (idx < 0 || out.contains(idx)) continue;
            out.add(idx);
        }
        int[] arr = new int[out.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = out.get(i);
        return arr;
    }

    /**
     * 记一次命中：把该目标提到最近命中序列的最前面。
     *
     * <p>只在识别命中时调用（不是每帧），写盘走后台线程，不会卡识别。</p>
     */
    public synchronized void touchRecent(int idx) {
        if (idx < 0 || idx >= items.size()) return;
        String fn = items.get(idx).file;
        if (!recent.isEmpty() && fn.equals(recent.get(0))) return;
        recent.remove(fn);
        recent.add(0, fn);
        while (recent.size() > RECENT_MAX) recent.remove(recent.size() - 1);
        saveRecent();
    }

    private int indexOfFileName(String fn) {
        if (fn == null) return -1;
        for (int i = 0; i < items.size(); i++) {
            if (fn.equals(items.get(i).file)) return i;
        }
        return -1;
    }

    private void saveRecent() {
        // 不用 String.join：minSdk 24 上它要 API 26，低版本会 NoSuchMethodError
        StringBuilder sb = new StringBuilder();
        for (String fn : recent) sb.append(fn).append('\n');
        final String data = sb.toString();
        final File f = new File(dir, RECENT);
        final File tmp = new File(dir, RECENT + ".tmp");
        if (pendingRecent != null) pendingRecent.cancel(false);
        pendingRecent = WRITER.schedule(() -> {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(data.getBytes("UTF-8"));
                fos.getFD().sync();
                if (!tmp.renameTo(f)) {
                    try (FileOutputStream out = new FileOutputStream(f)) {
                        out.write(data.getBytes("UTF-8"));
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "write recent failed", t);
            }
        }, 200, TimeUnit.MILLISECONDS);
    }

    /** 索引内容快照，调用方必须持有本对象锁 */
    private String dumpIndex() {
        StringBuilder sb = new StringBuilder();
        for (Item it : items) {
            sb.append(it.file).append('|').append(it.name).append('|').append(it.added)
              .append('|').append(it.remoteId == null ? "" : it.remoteId)
              .append('|').append(it.videoFile == null ? "" : it.videoFile).append('\n');
        }
        return sb.toString();
    }

    /** 异步落盘：主线程只做字符串拼接，真正的 write+fsync 在后台串行执行 */
    private void saveIndex() {
        final String data = dumpIndex();
        final File f = new File(dir, INDEX);
        final File tmp = new File(dir, INDEX + ".tmp");
        if (pendingWrite != null) pendingWrite.cancel(false);
        pendingWrite = WRITER.schedule(() -> writeIndex(data, tmp, f), 200, TimeUnit.MILLISECONDS);
    }

    private void writeIndex(String data, File tmp, File f) {
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(data.getBytes("UTF-8"));
            fos.getFD().sync();
            if (!tmp.renameTo(f)) {
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write(data.getBytes("UTF-8"));
                }
            }
            indexMtime = f.lastModified();
        } catch (Throwable t) {
            Log.w(TAG, "write index failed", t);
        }
    }

    /** 等待待执行的写入完成（reload 前需要读到新内容时调用） */
    public void flushWrites() {
        ScheduledFuture<?> a = pendingWrite;
        ScheduledFuture<?> b = pendingRecent;
        ScheduledFuture<?> c = pendingTrashWrite;
        if (a != null) { try { a.get(3, TimeUnit.SECONDS); } catch (Throwable ignore) { } }
        if (b != null) { try { b.get(3, TimeUnit.SECONDS); } catch (Throwable ignore) { } }
        if (c != null) { try { c.get(3, TimeUnit.SECONDS); } catch (Throwable ignore) { } }
    }

    private static List<String> readAll(File f) throws IOException {
        List<String> out = new ArrayList<>();
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"))) {
            String line;
            while ((line = r.readLine()) != null) out.add(line);
        }
        return out;
    }

    // ---------------- 增删查 ----------------

    public synchronized int add(Bitmap bmp, String name) {
        return addLocked(bmp, name, null, null);
    }

    /** 带云端来源的目标：remoteId 用于关联云端记录与视频懒下载 */
    public synchronized int add(Bitmap bmp, String name, String remoteId, String videoFile) {
        return addLocked(bmp, name, remoteId, videoFile);
    }

    private int addLocked(Bitmap bmp, String name, String remoteId, String videoFile) {
        if (bmp == null) return -1;
        // 同步时可能同一毫秒连续入库多条，文件名加序号避免互相覆盖
        String fn = "t_" + System.currentTimeMillis() + "_" + (items.size() + 1) + ".jpg";
        File out = new File(dir, fn);
        try (FileOutputStream fos = new FileOutputStream(out)) {
            bmp.compress(Bitmap.CompressFormat.JPEG, 92, fos);
        } catch (Throwable t) {
            Log.e(TAG, "save target failed", t);
            return -1;
        }
        Item it = new Item();
        it.file = fn;
        it.name = name == null || name.trim().isEmpty() ? "照片 " + (items.size() + 1) : name.trim();
        it.added = System.currentTimeMillis();
        it.remoteId = remoteId;
        it.videoFile = videoFile;
        items.add(it);
        version++;
        saveIndex();
        return items.size() - 1;
    }

    /** 某张目标对应的源文件（预热/缓存校验用） */
    public synchronized File fileFor(int idx) {
        if (idx < 0 || idx >= items.size()) return null;
        return new File(dir, items.get(idx).file);
    }

    /**
     * 目标库预热专用：只在下标校验时短暂持锁，解码放在锁外，
     * 这样多个构建线程可以并行解码，不会被 store 的监视器串行化。
     */
    public Bitmap loadForMatcher(int idx) {
        File f;
        synchronized (this) {
            if (idx < 0 || idx >= items.size()) return null;
            f = new File(dir, items.get(idx).file);
        }
        if (!f.exists()) return null;
        return decode(f, 1600);
    }

    public synchronized Bitmap loadFull(int idx) {
        if (idx < 0 || idx >= items.size()) return null;
        File f = new File(dir, items.get(idx).file);
        if (!f.exists()) return null;
        return decode(f, 1600);
    }

    /** 缩略图按需解码并缓存 */
    public synchronized Bitmap thumb(int idx) {
        if (idx < 0 || idx >= items.size()) return null;
        Bitmap b = thumbCache.get(idx);
        if (b != null && !b.isRecycled()) return b;
        File f = new File(dir, items.get(idx).file);
        if (!f.exists()) return null;
        b = decode(f, THUMB_SIDE);
        if (b != null) thumbCache.put(idx, b);
        return b;
    }

    public synchronized String name(int idx) {
        if (idx < 0 || idx >= items.size()) return "";
        return items.get(idx).name;
    }

    public synchronized String file(int idx) {
        if (idx < 0 || idx >= items.size()) return "";
        return items.get(idx).file;
    }

    public synchronized int indexOfFile(String f) {
        if (f == null) return -1;
        for (int i = 0; i < items.size(); i++) {
            if (f.equals(items.get(i).file)) return i;
        }
        return -1;
    }

    /** ORB 特征缓存目录：纯派生数据，删掉只会让下次预热重算 */
    public File orbCacheDir() {
        File d = new File(dir, ".orb");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /** 某张目标对应的特征缓存文件 */
    public File orbCacheFile(String targetFile) {
        return new File(orbCacheDir(), targetFile + ".bin");
    }

    /** 删掉已经不在库里的缓存（换图/删目标后留下的孤儿） */
    public synchronized void pruneOrbCache() {
        File d = new File(dir, ".orb");
        String[] fs = d.list();
        if (fs == null) return;
        java.util.HashSet<String> keep = new java.util.HashSet<>();
        for (Item it : items) keep.add(it.file + ".bin");
        for (String f : fs) {
            if (!keep.contains(f)) {
                //noinspection ResultOfMethodCallIgnored
                new File(d, f).delete();
            }
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) deleteRecursive(k);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    public synchronized void remove(int idx) {
        if (idx < 0 || idx >= items.size()) return;
        Item it = items.remove(idx);
        version++;
        File f = new File(dir, it.file);
        if (f.exists()) f.delete();
        File cache = new File(new File(dir, ".orb"), it.file + ".bin");
        if (cache.exists()) cache.delete();
        deleteVideo(it.videoFile);
        if (recent.remove(it.file)) saveRecent();
        saveIndex();
    }

    public synchronized String remoteId(int idx) {
        if (idx < 0 || idx >= items.size()) return null;
        return items.get(idx).remoteId;
    }

    public synchronized String videoFile(int idx) {
        if (idx < 0 || idx >= items.size()) return null;
        return items.get(idx).videoFile;
    }

    public synchronized int indexOfRemote(String remoteId) {
        if (remoteId == null) return -1;
        for (int i = 0; i < items.size(); i++) {
            if (remoteId.equals(items.get(i).remoteId)) return i;
        }
        return -1;
    }

    /** 按云端 id 移除本地条目（云端删除后同步本地） */
    public synchronized void removeByRemote(String remoteId) {
        if (remoteId == null) return;
        boolean changed = false;
        for (int i = items.size() - 1; i >= 0; i--) {
            if (remoteId.equals(items.get(i).remoteId)) {
                Item it = items.get(i);
                File f = new File(dir, it.file);
                if (f.exists()) f.delete();
                File cache = new File(new File(dir, ".orb"), it.file + ".bin");
                if (cache.exists()) cache.delete();
                deleteVideo(it.videoFile);
                if (recent.remove(it.file)) changed = true;
                items.remove(i);
                changed = true;
            }
        }
        if (changed) {
            version++;
            saveIndex();
        }
    }

    public synchronized void setVideo(int idx, String videoFile) {
        if (idx < 0 || idx >= items.size()) return;
        items.get(idx).videoFile = videoFile;
        saveIndex();
    }

    /** 视频缓存目录 */
    public File videosDir() {
        File d = new File(ctx.getFilesDir(), "videos");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /** 删除操作前清掉「当前目标」指针，避免指向已移除条目 */
    public void clearCurrentTargetPointer() {
        ctx.getSharedPreferences("artrack", Context.MODE_PRIVATE)
                .edit().remove("cur_target_file").apply();
    }

    public synchronized void clear() {
        for (Item it : items) {
            File f = new File(dir, it.file);
            if (f.exists()) f.delete();
            deleteVideo(it.videoFile);
        }
        items.clear();
        recent.clear();
        version++;
        deleteRecursive(new File(dir, ".orb"));
        saveRecent();
        saveIndex();
    }

    /** 删掉条目对应的本地叠加视频，避免磁盘只增不减 */
    private void deleteVideo(String path) {
        if (path == null || path.isEmpty()) return;
        try {
            File v = new File(path);
            if (v.exists()) v.delete();
        } catch (Throwable ignore) {
        }
    }


    // ---------------- 回收站 ----------------

    private void loadTrashIndex() {
        trash.clear();
        trashCache.evictAll();
        File f = new File(trashDir, TRASH_INDEX);
        trashMtime = f.exists() ? f.lastModified() : 0L;
        if (!f.exists()) return;
        try {
            for (String line : readAll(f)) {
                if (line.trim().isEmpty()) continue;
                String[] p = line.split("\\|", 5);
                if (p.length < 2) continue;
                TrashItem it = new TrashItem();
                it.file = p[0];
                try { it.deletedAt = Long.parseLong(p[1]); } catch (NumberFormatException e) { it.deletedAt = 0L; }
                try { it.added = p.length > 2 ? Long.parseLong(p[2]) : 0L; } catch (NumberFormatException e) { it.added = 0L; }
                it.name = p.length > 3 ? p[3] : "";
                it.videoFile = p.length > 4 && !p[4].isEmpty() ? p[4] : null;
                File img = new File(trashDir, it.file);
                if (!img.exists()) continue;
                trash.add(it);
            }
        } catch (Throwable t) {
            Log.w(TAG, "load trash index failed", t);
        }
        sortTrash();
    }

    private void sortTrash() {
        trash.sort((a, b) -> Long.compare(b.deletedAt, a.deletedAt));
    }

    private String dumpTrashIndex() {
        StringBuilder sb = new StringBuilder();
        for (TrashItem it : trash) {
            String nm = it.name == null ? "" : it.name.replace('|', '/');
            sb.append(it.file).append('|').append(it.deletedAt).append('|').append(it.added)
              .append('|').append(nm)
              .append('|').append(it.videoFile == null ? "" : it.videoFile).append('\n');
        }
        return sb.toString();
    }

    private void saveTrashIndex() {
        final String data = dumpTrashIndex();
        final File f = new File(trashDir, TRASH_INDEX);
        final File tmp = new File(trashDir, TRASH_INDEX + ".tmp");
        if (pendingTrashWrite != null) pendingTrashWrite.cancel(false);
        pendingTrashWrite = WRITER.schedule(() -> writeTrashIndex(data, tmp, f), 200, TimeUnit.MILLISECONDS);
    }

    private void writeTrashIndex(String data, File tmp, File f) {
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(data.getBytes("UTF-8"));
            fos.getFD().sync();
            if (!tmp.renameTo(f)) {
                try (FileOutputStream out = new FileOutputStream(f)) { out.write(data.getBytes("UTF-8")); }
            }
            trashMtime = f.lastModified();
        } catch (Throwable t) {
            Log.w(TAG, "write trash index failed", t);
        }
    }

    public void flushTrashIndex() {
        ScheduledFuture<?> f = pendingTrashWrite;
        if (f == null) return;
        try { f.get(3, TimeUnit.SECONDS); } catch (Throwable ignore) { }
    }

    public synchronized List<TrashItem> trashItems() { return new ArrayList<>(trash); }
    public synchronized int trashSize() { return trash.size(); }

    /** 把第 idx 个目标移入回收站（文件移动到 targets_trash，原图与叠加视频都保留） */
    public synchronized boolean trash(int idx) {
        if (idx < 0 || idx >= items.size()) return false;
        Item it = items.remove(idx);
        File src = new File(dir, it.file);
        File dst = new File(trashDir, it.file);
        boolean moved = !src.exists() || src.renameTo(dst);
        if (!moved) {
            try (java.io.FileInputStream in = new java.io.FileInputStream(src);
                 FileOutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.getFD().sync();
                moved = src.delete();
            } catch (Throwable t) {
                Log.e(TAG, "move to trash failed", t);
                items.add(Math.min(idx, items.size()), it);
                return false;
            }
        }
        TrashItem t = new TrashItem();
        t.file = it.file;
        t.name = it.name;
        t.added = it.added;
        t.deletedAt = System.currentTimeMillis();
        t.videoFile = it.videoFile;
        trash.add(t);
        sortTrash();
        thumbCache.evictAll();
        trashCache.evictAll();
        if (recent.remove(it.file)) saveRecent();
        version++;
        saveIndex();
        saveTrashIndex();
        return true;
    }

    /** 从回收站恢复到目标库末尾 */
    public synchronized boolean restore(int tidx) {
        if (tidx < 0 || tidx >= trash.size()) return false;
        TrashItem t = trash.remove(tidx);
        File src = new File(trashDir, t.file);
        File dst = new File(dir, t.file);
        boolean moved = !src.exists() || src.renameTo(dst);
        if (!moved) {
            try (java.io.FileInputStream in = new java.io.FileInputStream(src);
                 FileOutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                moved = src.delete();
            } catch (Throwable e) {
                Log.e(TAG, "restore failed", e);
                trash.add(Math.min(tidx, trash.size()), t);
                return false;
            }
        }
        Item it = new Item();
        it.file = t.file;
        it.name = t.name;
        it.added = t.added > 0 ? t.added : System.currentTimeMillis();
        it.videoFile = t.videoFile;
        items.add(it);
        thumbCache.evictAll();
        trashCache.evictAll();
        version++;
        saveIndex();
        saveTrashIndex();
        return true;
    }

    /** 彻底删除单条（不可恢复） */
    public synchronized boolean purge(int tidx) {
        if (tidx < 0 || tidx >= trash.size()) return false;
        TrashItem t = trash.remove(tidx);
        File f = new File(trashDir, t.file);
        if (f.exists()) f.delete();
        deleteVideo(t.videoFile);
        trashCache.evictAll();
        saveTrashIndex();
        return true;
    }

    /** 清空回收站，返回删除条数 */
    public synchronized int purgeAll() {
        int n = trash.size();
        for (TrashItem t : trash) {
            File f = new File(trashDir, t.file);
            if (f.exists()) f.delete();
            deleteVideo(t.videoFile);
        }
        trash.clear();
        trashCache.evictAll();
        saveTrashIndex();
        return n;
    }

    /** 清理超过保留期的回收站条目，返回清理条数 */
    public synchronized int purgeExpired() {
        long now = System.currentTimeMillis();
        int n = 0;
        for (int i = trash.size() - 1; i >= 0; i--) {
            TrashItem t = trash.get(i);
            if (t.deletedAt > 0 && now - t.deletedAt > TRASH_KEEP_MS) {
                File f = new File(trashDir, t.file);
                if (f.exists()) f.delete();
                deleteVideo(t.videoFile);
                trash.remove(i);
                n++;
            }
        }
        if (n > 0) { trashCache.evictAll(); saveTrashIndex(); }
        return n;
    }

    public synchronized Bitmap trashThumb(int tidx) {
        if (tidx < 0 || tidx >= trash.size()) return null;
        Bitmap b = trashCache.get(tidx);
        if (b != null && !b.isRecycled()) return b;
        File f = new File(trashDir, trash.get(tidx).file);
        if (!f.exists()) return null;
        b = decode(f, THUMB_SIDE);
        if (b != null) trashCache.put(tidx, b);
        return b;
    }

    public synchronized Bitmap trashFull(int tidx) {
        if (tidx < 0 || tidx >= trash.size()) return null;
        File f = new File(trashDir, trash.get(tidx).file);
        if (!f.exists()) return null;
        return decode(f, 1600);
    }

    private static Bitmap decode(File f, int maxSide) {
        return ImageKit.decodeSampledOriented(f, maxSide);
    }
}
