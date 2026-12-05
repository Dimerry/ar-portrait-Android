package com.dimerry.artrack;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.util.List;

/**
 * 相册上传的公共流程：设置页和云端相册都用它，避免两处各写一份。
 *
 * <p>规则：N 张照片各自成一个作品（可另配 1 段视频）；上传前本地拆动态照片/HEIC，
 * 上传成功后回填本地目标的 remoteId 并入库。</p>
 */
final class UploadFlow {

    private static final String TAG = "UploadFlow";

    private UploadFlow() {
    }

    interface Done {
        /** 在 UI 线程回调 */
        void onDone();
    }

    static void upload(Context ctx, Backend backend, List<Uri> uris, Done done) {
        UploadKit.Batch batch = UploadKit.classify(ctx, uris);
        if (batch.error != null) {
            Toast.makeText(ctx, batch.error, Toast.LENGTH_SHORT).show();
            return;
        }
        final Context app = ctx.getApplicationContext();
        final List<Uri> photos = batch.photos;
        final Uri pickedVideo = batch.videos.isEmpty() ? null : batch.videos.get(0);
        final Handler main = new Handler(Looper.getMainLooper());
        Toast.makeText(ctx, photos.size() > 1 ? "开始上传 " + photos.size() + " 张照片…" : "开始上传…",
                Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            TargetStore store = TargetStore.get(app);
            CaptureQueue queue = new CaptureQueue(app);
            int okCount = 0;
            String firstErr = null;
            for (Uri photoUri : photos) {
                String name = UploadKit.displayName(app, photoUri);
                CaptureQueue.Entry e = queue.findByPhotoName(name);

                File img = null;
                File video = null;
                if (e != null) {
                    if (e.photoPath != null) {
                        File f = new File(e.photoPath);
                        if (f.exists() && f.length() > 0) img = f;
                    }
                    if (photos.size() == 1 && e.videoPath != null) {
                        File v = new File(e.videoPath);
                        if (v.exists() && v.length() > 0) video = v;
                    }
                }
                if (img == null) img = UploadKit.copyToCache(app, photoUri, name);
                if (pickedVideo != null) {
                    video = UploadKit.copyToCache(app, pickedVideo, UploadKit.displayName(app, pickedVideo));
                }
                if (img == null) {
                    firstErr = "读取相册照片失败";
                    break;
                }
                // 必须在 MediaPrep 之前取时间：HEIC 本地转 JPEG 后 EXIF 会丢
                final long takenAtMs = ImageTime.best(app, photoUri, img);
                MediaPrep.Prepared prep = null;
                try {
                    prep = MediaPrep.prepare(app, img, video);
                    Backend.Upload up = backend.uploadCapture(prep.image, prep.imageMime,
                            prep.video, prep.videoMime, takenAtMs);
                    if (!up.ok) {
                        firstErr = up.error == null ? "未知原因" : up.error;
                        break;
                    }
                    TargetSync.addUploaded(app, backend, store, prep.image, prep.video, up);
                    if (e != null) queue.markUploaded(name, up.id);
                    okCount++;
                } catch (Throwable t) {
                    Log.w(TAG, "upload failed", t);
                    firstErr = t.getClass().getSimpleName();
                    break;
                } finally {
                    if (prep != null) prep.cleanup();
                }
            }
            final int ok = okCount;
            final int total = photos.size();
            final String err = firstErr;
            main.post(() -> {
                String msg;
                if (err != null) {
                    msg = ok > 0 ? "已上传 " + ok + "/" + total + " 张，失败：" + err : "上传失败：" + err;
                } else if (total > 1) {
                    msg = "已上传 " + ok + " 张照片";
                } else {
                    msg = "上传完成，已加入目标库";
                }
                Toast.makeText(app, msg, Toast.LENGTH_SHORT).show();
                if (done != null) done.onDone();
            });
        }, "upload").start();
    }
}
