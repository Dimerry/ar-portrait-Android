package com.dimerry.artrack;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 把「静态 JPEG + 短视频」合成为系统相册可识别的动态照片（Motion Photo）。
 *
 * <p>格式遵循 Google Motion Photo 约定：JPEG 的 APP1 里写 XMP（GCamera +
 * Container Directory），视频以 MP4 直接追加在 JPEG 的 EOI 之后。
 * 三星/HONOR 等厂商相册与 Android 13+ 照片选择器都按这套元数据识别“动态照片”。
 *
 * <p>只用于写入系统相册的副本；上传仍使用静态 JPEG + 独立视频，
 * 避免服务端再抽一份孤儿视频。
 */
public final class MotionPhoto {

    private static final String TAG = "MotionPhoto";
    private static final String XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000";

    private MotionPhoto() {
    }

    /**
     * @param jpeg          静态主图（JPEG）
     * @param video         追加的内嵌视频（MP4）
     * @param out           输出文件（通常放 cache，写完即可删除）
     * @param presentationUs 静态帧在视频里的时间戳（微秒）；0 表示未指定
     * @return 成功返回 out，失败返回 null
     */
    public static File embed(Context ctx, File jpeg, File video, File out, long presentationUs) {
        if (jpeg == null || video == null || out == null) return null;
        if (!"jpg".equals(UploadKit.kindOf(jpeg)) || !"mp4".equals(UploadKit.kindOf(video))) {
            return null;
        }
        byte[] image;
        try {
            image = readAll(jpeg);
        } catch (Throwable t) {
            Log.w(TAG, "read jpeg failed", t);
            return null;
        }
        if (image.length < 4 || (image[0] & 0xFF) != 0xFF || (image[1] & 0xFF) != 0xD8) {
            return null;
        }
        long videoLen = video.length();
        if (videoLen <= 0) return null;

        // Primary Item:Length 要包含 XMP 段，而 XMP 段长度又随长度数字位数变化；
        // 迭代几次让它收敛（最多 4 次，正常 2 次就够）。
        long primaryLen = 0;
        byte[] seg = null;
        for (int i = 0; i < 4; i++) {
            byte[] xmp = buildXmp(primaryLen, videoLen, presentationUs)
                    .getBytes(StandardCharsets.UTF_8);
            seg = app1(xmp);
            long next = 2L + seg.length + (image.length - 2L);
            if (next == primaryLen) break;
            primaryLen = next;
        }
        // 用最终长度再重建一次，防止 4 次内没收敛（数字位数变化）时 XMP 里的长度过期
        seg = app1(buildXmp(primaryLen, videoLen, presentationUs)
                .getBytes(StandardCharsets.UTF_8));
        if (seg == null) return null;

        File dir = out.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) return null;
        try (OutputStream os = new FileOutputStream(out)) {
            os.write(image, 0, 2);              // SOI
            os.write(seg);                       // APP1 XMP
            os.write(image, 2, image.length - 2); // 其余 JPEG
            try (InputStream in = new FileInputStream(video)) {
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            }
            os.flush();
        } catch (Throwable t) {
            Log.w(TAG, "write motion photo failed", t);
            try {
                out.delete();
            } catch (Throwable ignore) {
            }
            return null;
        }
        return out;
    }

    private static byte[] app1(byte[] xmp) {
        byte[] header = XMP_HEADER.getBytes(StandardCharsets.US_ASCII);
        int payload = header.length + xmp.length;
        int len = payload + 2;
        if (len > 0xFFFF) return null;
        byte[] out = new byte[4 + payload];
        out[0] = (byte) 0xFF;
        out[1] = (byte) 0xE1;
        out[2] = (byte) ((len >> 8) & 0xFF);
        out[3] = (byte) (len & 0xFF);
        System.arraycopy(header, 0, out, 4, header.length);
        System.arraycopy(xmp, 0, out, 4 + header.length, xmp.length);
        return out;
    }

    private static String buildXmp(long primaryLen, long videoLen, long presentationUs) {
        return "<?xpacket begin=\"\ufeff\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n"
                + "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" x:xmptk=\"AR Portrait 1.0.48\">\n"
                + " <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n"
                + "  <rdf:Description rdf:about=\"\"\n"
                + "    xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\"\n"
                + "    xmlns:Container=\"http://ns.google.com/photos/1.0/container/\"\n"
                + "    xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\"\n"
                + "    GCamera:MotionPhoto=\"1\"\n"
                + "    GCamera:MotionPhotoVersion=\"1\"\n"
                + "    GCamera:MotionPhotoPresentationTimestampUs=\"" + Math.max(0, presentationUs) + "\"\n"
                + "    GCamera:MicroVideoOffset=\"" + videoLen + "\">\n"
                + "   <Container:Directory>\n"
                + "    <rdf:Seq>\n"
                + "     <rdf:li rdf:parseType=\"Resource\">"
                + "<Container:Item Item:Mime=\"image/jpeg\" Item:Semantic=\"Primary\""
                + " Item:Length=\"" + primaryLen + "\"/></rdf:li>\n"
                + "     <rdf:li rdf:parseType=\"Resource\">"
                + "<Container:Item Item:Mime=\"video/mp4\" Item:Semantic=\"MotionPhoto\""
                + " Item:Length=\"" + videoLen + "\"/></rdf:li>\n"
                + "    </rdf:Seq>\n"
                + "   </Container:Directory>\n"
                + "  </rdf:Description>\n"
                + " </rdf:RDF>\n"
                + "</x:xmpmeta>\n"
                + "<?xpacket end=\"w\"?>";
    }

    private static byte[] readAll(File f) throws Exception {
        try (InputStream in = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.max(1024, f.length()))) {
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }
}