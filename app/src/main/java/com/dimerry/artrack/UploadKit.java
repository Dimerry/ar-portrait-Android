package com.dimerry.artrack;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;

/** 本地媒体类型识别（离线版保留的最小工具）。 */
public final class UploadKit {
    private UploadKit() {}

    public static String kindOf(File f) {
        if (f == null || !f.isFile()) return "unknown";
        try (InputStream in = new FileInputStream(f)) {
            byte[] head = new byte[64];
            int n = in.read(head);
            String k = kindOf(head, n);
            if (!"unknown".equals(k)) return k;
        } catch (Throwable ignore) {}
        return kindFromName(f.getName());
    }

    public static String mimeOf(File f) { return mimeOfKind(kindOf(f)); }

    public static String mimeOfKind(String kind) {
        if (kind == null) return "image/jpeg";
        switch (kind) {
            case "heic": return "image/heic";
            case "png": return "image/png";
            case "webp": return "image/webp";
            case "gif": return "image/gif";
            case "mp4": return "video/mp4";
            case "mov": return "video/quicktime";
            default: return "image/jpeg";
        }
    }

    public static boolean isJpeg(File f) { return "jpg".equals(kindOf(f)); }

    private static final String[] HEIF_BRANDS = {"heic","heix","hevc","heis","hevm","hevs","msf1"};
    private static final String[] MP4_BRANDS  = {"isom","iso2","iso4","iso5","iso6","mp41","mp42","avc1","qt  "};

    private static String kindOf(byte[] d, int n) {
        if (d == null || n < 12) return "unknown";
        if ((d[0]&0xFF)==0xFF && (d[1]&0xFF)==0xD8 && (d[2]&0xFF)==0xFF) return "jpg";
        if ((d[0]&0xFF)==0x89 && d[1]==0x50 && d[2]==0x4E && d[3]==0x47) return "png";
        if (d[0]=='R'&&d[1]=='I'&&d[2]=='F'&&d[3]=='F' && n>=12 && d[8]=='W'&&d[9]=='E'&&d[10]=='B'&&d[11]=='P') return "webp";
        if (d[0]=='G'&&d[1]=='I'&&d[2]=='F'&&d[3]=='8') return "gif";
        if (!(d[4]=='f'&&d[5]=='t'&&d[6]=='y'&&d[7]=='p')) return "unknown";
        String major = new String(d,8,4, java.nio.charset.StandardCharsets.US_ASCII);
        boolean heif = contains(HEIF_BRANDS, major) || "mif1".equals(major) || "mif2".equals(major);
        boolean mp4  = contains(MP4_BRANDS, major);
        for (int off=16; off+4<=Math.min(n,64); off+=4) {
            String brand = new String(d,off,4, java.nio.charset.StandardCharsets.US_ASCII);
            if (contains(HEIF_BRANDS, brand)) heif = true;
            if (contains(MP4_BRANDS, brand)) mp4 = true;
        }
        if (heif) return "heic";
        if (mp4) return "qt  ".equals(major) ? "mov" : "mp4";
        return "unknown";
    }
    private static boolean contains(String[] arr, String s) { for (String a:arr) if (a.equals(s)) return true; return false; }
    private static String kindFromName(String name) {
        String n = name == null ? "" : name.toLowerCase();
        if (n.endsWith(".heic")||n.endsWith(".heif")) return "heic";
        if (n.endsWith(".png")) return "png";
        if (n.endsWith(".webp")) return "webp";
        if (n.endsWith(".gif")) return "gif";
        if (n.endsWith(".mp4")||n.endsWith(".m4v")) return "mp4";
        if (n.endsWith(".mov")) return "mov";
        return "jpg";
    }
}
