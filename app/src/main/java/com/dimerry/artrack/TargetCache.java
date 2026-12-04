package com.dimerry.artrack;

import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.Point;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * 目标 ORB 特征落盘缓存。
 *
 * <p>111 张目标每次启动都要重新解码 + 跑两遍 ORB（8 层 + 12 层），手机上要几十秒。
 * 这里把提取结果（描述子、关键点、240px 模板）按目标缓存到 {@code targets/.orb/}，
 * 下次启动直接构造 Mat，整库 1 秒内装完。缓存头里带参数 key 和源文件长度/修改时间，
 * 换图、换参数、删库都会自动失效。</p>
 *
 * <p>纯派生数据：缓存目录可以随时删，删了只是下次预热重新算一遍。</p>
 */
final class TargetCache {

    /** "ARTC" */
    private static final int MAGIC = 0x41525443;
    private static final int VERSION = 1;
    /** ORB 描述子固定 32 字节 */
    private static final int DESC_COLS = 32;

    private TargetCache() {
    }

    /** 缓存键：ORB 参数一改，旧缓存全部作废 */
    static String key(TrackParams p) {
        return VERSION + ":" + p.targetFeatures + ":" + p.targetLevels + ":"
                + p.targetLevelsDeep + ":" + p.targetLongSide + ":" + p.tplLongSide;
    }

    /** 读缓存；文件不存在、参数/源文件对不上、内容损坏都返回 null，调用方回退到重新提取 */
    static FeatureMatcher.Target load(File cache, File src, String key) {
        if (cache == null || src == null || !cache.isFile() || !src.isFile()) return null;
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(new FileInputStream(cache), 64 * 1024))) {
            if (in.readInt() != MAGIC) return null;
            if (in.readInt() != VERSION) return null;
            if (!key.equals(in.readUTF())) return null;
            if (in.readLong() != src.length()) return null;
            if (in.readLong() != src.lastModified()) return null;
            int tw = in.readInt(), th = in.readInt();
            int tplW = in.readInt(), tplH = in.readInt();
            int n = in.readInt(), nd = in.readInt();
            if (tw <= 0 || th <= 0 || tplW <= 0 || tplH <= 0) return null;
            if (n <= 0 || n > 20000 || nd <= 0 || nd > 20000) return null;

            byte[] db = new byte[n * DESC_COLS];
            in.readFully(db);
            Mat desc = new Mat(n, DESC_COLS, CvType.CV_8U);
            desc.put(0, 0, db);

            byte[] pb = new byte[n * 8];
            in.readFully(pb);
            List<Point> pts = toPoints(pb, n);

            byte[] ddb = new byte[nd * DESC_COLS];
            in.readFully(ddb);
            Mat descDeep = new Mat(nd, DESC_COLS, CvType.CV_8U);
            descDeep.put(0, 0, ddb);

            byte[] pdb = new byte[nd * 8];
            in.readFully(pdb);
            List<Point> ptsDeep = toPoints(pdb, nd);

            byte[] tb = new byte[tplW * tplH];
            in.readFully(tb);
            Mat tpl = new Mat(tplH, tplW, CvType.CV_8U);
            tpl.put(0, 0, tb);

            FeatureMatcher.Target t = new FeatureMatcher.Target();
            t.desc = desc;
            t.pts = pts;
            t.descDeep = descDeep;
            t.ptsDeep = ptsDeep;
            t.w = tw;
            t.h = th;
            t.tpl = tpl;
            t.tplW = tplW;
            t.tplH = tplH;
            return t;
        } catch (Throwable e) {
            return null;
        }
    }

    /** 写缓存（先写 .tmp 再 rename，进程被杀不会留下半截文件） */
    static void save(File cache, File src, String key, FeatureMatcher.Target t) {
        if (cache == null || src == null || t == null || t.desc == null || t.tpl == null) return;
        File tmp = new File(cache.getPath() + ".tmp");
        try (DataOutputStream out = new DataOutputStream(
                new BufferedOutputStream(new FileOutputStream(tmp), 64 * 1024))) {
            out.writeInt(MAGIC);
            out.writeInt(VERSION);
            out.writeUTF(key);
            out.writeLong(src.length());
            out.writeLong(src.lastModified());
            out.writeInt(t.w);
            out.writeInt(t.h);
            out.writeInt(t.tplW);
            out.writeInt(t.tplH);
            int n = t.desc.rows();
            int nd = t.descDeep == null ? n : t.descDeep.rows();
            out.writeInt(n);
            out.writeInt(nd);

            byte[] db = new byte[n * DESC_COLS];
            t.desc.get(0, 0, db);
            out.write(db);

            out.write(pointsToBytes(t.pts, n));

            byte[] ddb = new byte[nd * DESC_COLS];
            if (t.descDeep == null) {
                System.arraycopy(db, 0, ddb, 0, ddb.length);
            } else {
                t.descDeep.get(0, 0, ddb);
            }
            out.write(ddb);
            out.write(pointsToBytes(t.ptsDeep == null ? t.pts : t.ptsDeep, nd));

            byte[] tb = new byte[t.tplW * t.tplH];
            t.tpl.get(0, 0, tb);
            out.write(tb);
            out.flush();
        } catch (Throwable e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(cache)) {
            //noinspection ResultOfMethodCallIgnored
            cache.delete();
            if (!tmp.renameTo(cache)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    private static byte[] pointsToBytes(List<Point> pts, int n) {
        ByteBuffer bb = ByteBuffer.allocate(n * 8).order(ByteOrder.LITTLE_ENDIAN);
        int m = Math.min(n, pts.size());
        for (int i = 0; i < m; i++) {
            Point p = pts.get(i);
            bb.putFloat((float) p.x);
            bb.putFloat((float) p.y);
        }
        return bb.array();
    }

    private static List<Point> toPoints(byte[] b, int n) {
        ByteBuffer bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        List<Point> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add(new Point(bb.getFloat(), bb.getFloat()));
        return out;
    }
}
