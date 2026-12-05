package com.dimerry.artrack;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * ar-portrait 后端客户端：登录、拉素材库、下载图片/视频。
 *
 * 接口约定（与 ar-portrait（Rust/axum）src/main.rs 路由表对齐）：
 *   POST /api/v1/auth/login   {username,password}   → Set-Cookie: ar_sid + {user,csrfToken}
 *   GET  /api/v1/auth/me                            → {user,csrfToken}
 *   GET  /api/v1/items?page&pageSize                → {items:[{id,imageName,videoName,status,...}],total}
 *   POST /api/v1/media?name=xxx   二进制 body        → {fileName,sha256,sizeBytes}
 *   POST /api/v1/items  {imageName,videoName,...}   → item
 *   POST /api/v1/items/{id}/video  {videoName}      → 给已有作品补挂/替换视频（转码中）
 *   DELETE /api/v1/items/{id}                       → 移入回收站
 *   GET  /f/{name}                                  → 图片 / 视频原始文件（需登录态）
 * 写请求需带 X-CSRF-Token = 登录响应体里的 csrfToken（双提交，非 cookie）。
 *
 * 说明：Demo 允许自签名证书（与 WebView 壳的「允许自签名」开关同义），
 * 只放行 HTTPS 证书校验失败，不改变任何明文/加密行为。
 */
public class Backend {

    private static final String TAG = "Backend";
    private static final String PREFS = "arcloud";
    private static final String K_BASE = "base";
    private static final String K_SID = "sid";
    private static final String K_CSRF = "csrf";
    private static final String K_USER = "user";
    private static final String K_ROLE = "role";
    private static final String K_UID = "uid";
    private static final String K_NAME = "displayName";

    /** ar-portrait 的会话 cookie 名 */
    private static final String COOKIE_SID = "ar_sid";

    private static final int CONNECT_MS = 5000;
    private static final int READ_MS = 12000;
    private static final int DOWNLOAD_READ_MS = 60000;
    /** 列表分页大小（服务端上限 100） */
    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 50;

    static {
        try {
            TrustManager[] tm = new TrustManager[]{new X509TrustManager() {
                @Override public void checkClientTrusted(X509Certificate[] c, String a) { }
                @Override public void checkServerTrusted(X509Certificate[] c, String a) { }
                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }};
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, tm, new java.security.SecureRandom());
            HttpsURLConnection.setDefaultSSLSocketFactory(sc.getSocketFactory());
            HttpsURLConnection.setDefaultHostnameVerifier((h, s) -> true);
        } catch (Throwable t) {
            Log.w(TAG, "trust-all init failed", t);
        }
    }

    /** 云端一条记录 */
    private static String cleanName(String s) {
        if (s == null) return "";
        s = s.trim();
        if (s.isEmpty() || "null".equalsIgnoreCase(s) || "undefined".equalsIgnoreCase(s)) {
            return "";
        }
        return s;
    }

    public static class RemoteItem {
        public String id;
        public String ownerId;
        public String title;
        public String imageName;
        public String videoName;
        public String status;
        public String familyId;
        public String deletedAt;
        public String createdAt;
        public long sizeBytes;

        public boolean usable() {
            return id != null && imageName != null
                    && !"null".equalsIgnoreCase(imageName)
                    && imageName.matches("[A-Za-z0-9._-]+");
        }

        public boolean hasVideo() {
            return videoName != null
                    && !"null".equalsIgnoreCase(videoName)
                    && videoName.matches("[A-Za-z0-9._-]+");
        }

        /**
         * 给用户看的照片名：优先 title，其次创建时间。
         * 界面上不要再摆 imageName（那是服务端的 uuid.jpg），用户看不懂。
         */
        public String displayName() {
            String t = title == null ? "" : title.trim();
            if (!t.isEmpty() && !"null".equalsIgnoreCase(t)) return t;
            String ts = createdAt == null ? "" : createdAt;
            if (ts.length() >= 19) {
                try {
                    java.text.SimpleDateFormat in =
                            new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US);
                    in.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
                    java.util.Date d = in.parse(ts.substring(0, 19));
                    if (d != null) {
                        return "照片 " + new java.text.SimpleDateFormat("MM-dd HH:mm",
                                java.util.Locale.US).format(d);
                    }
                } catch (Throwable ignore) {
                }
            }
            return "照片";
        }

        /** 转码完成、视频可放心直接解码 */
        public boolean videoReady() {
            return hasVideo() && "ready".equalsIgnoreCase(status == null ? "" : status);
        }
    }

    private final Context ctx;
    private final SharedPreferences sp;
    /** id → videoName 小缓存，避免每次命中都整库拉一遍 */
    private final Map<String, String> videoNames = new ConcurrentHashMap<>();
    /** id → status（ready / processing / failed），用于提示「转码中」 */
    private final Map<String, String> statuses = new ConcurrentHashMap<>();

    public Backend(Context c) {
        this.ctx = c.getApplicationContext();
        this.sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ---------------- 账号态 ----------------

    /** 供 MediaPlayer / 边下边播数据源使用的 Cookie 头 */
    public String cookieHeader() {
        String sid = sp.getString(K_SID, "");
        return sid.isEmpty() ? "" : COOKIE_SID + "=" + sid;
    }

    /** 把 /f/xxx 之类的接口路径拼成绝对地址 */
    public String absolute(String path) {
        String b = normalizeBase(base());
        if (path == null || path.isEmpty()) return b;
        return b + (path.startsWith("/") ? path : "/" + path);
    }

    public String base() {
        return sp.getString(K_BASE, "");
    }

    public String user() {
        return sp.getString(K_USER, "");
    }

    /** 本地缓存的后端用户信息（登录时写入，me() 会刷新） */
    public static class Me {
        public String id = "";
        public String username = "";
        public String displayName = "";
        public String role = "";
        public boolean isAdmin() { return "admin".equals(role); }
    }

    public String role() { return sp.getString(K_ROLE, ""); }

    public boolean isAdmin() { return "admin".equals(role()); }

    public String userId() { return sp.getString(K_UID, ""); }

    /** 拉取当前登录用户信息并刷新本地缓存 */
    public Me me() throws IOException {
        HttpURLConnection c = open(base(), "/api/v1/auth/me", "GET", true);
        try {
            int code = c.getResponseCode();
            String text = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
            if (code == 401) throw new IOException("登录已失效，请重新登录");
            JSONObject json = safeJson(text);
            captureCsrf(json);
            if (code >= 400) throw new IOException(errOf(json, "获取账号信息失败 HTTP " + code));
            JSONObject u = json == null ? null : json.optJSONObject("user");
            if (u == null) throw new IOException("服务端返回无法解析");
            Me me = parseUser(u);
            sp.edit().putString(K_UID, me.id)
                    .putString(K_ROLE, me.role)
                    .putString(K_NAME, me.displayName)
                    .apply();
            return me;
        } finally {
            c.disconnect();
        }
    }

    private static Me parseUser(JSONObject u) {
        Me me = new Me();
        me.id = u.optString("id", "");
        me.username = u.optString("username", "");
        me.displayName = u.optString("display_name", u.optString("displayName", me.username));
        me.role = u.optString("role", "");
        return me;
    }

    public boolean loggedIn() {
        return !base().isEmpty() && !sp.getString(K_SID, "").isEmpty();
    }

    public static String normalizeBase(String raw) {
        String b = raw == null ? "" : raw.trim();
        if (b.isEmpty()) return "";
        if (!b.startsWith("http://") && !b.startsWith("https://")) b = "http://" + b;
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        return b;
    }

    /** 成功返回 null，失败返回给用户看的原因 */
    public String login(String rawBase, String username, String password) {
        final String b = normalizeBase(rawBase);
        if (b.isEmpty()) return "请填写服务器地址";
        if (username == null || username.trim().isEmpty()) return "请填写用户名";
        if (password == null || password.isEmpty()) return "请填写密码";
        try {
            JSONObject body = new JSONObject();
            body.put("username", username.trim());
            body.put("password", password);
            HttpURLConnection c = open(b, "/api/v1/auth/login", "POST", false);
            c.setRequestProperty("Content-Type", "application/json");
            byte[] payload = body.toString().getBytes(Charset.forName("UTF-8"));
            c.setFixedLengthStreamingMode(payload.length);
            try (OutputStream os = c.getOutputStream()) {
                os.write(payload);
            } catch (IOException e) {
                // 服务端可能先回错误再关流，统一按响应码处理
            }
            int code = c.getResponseCode();
            String text = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
            String sid = null;
            for (Map.Entry<String, List<String>> e : c.getHeaderFields().entrySet()) {
                if (e.getKey() == null || !e.getKey().equalsIgnoreCase("Set-Cookie")) continue;
                for (String raw : e.getValue()) {
                    String cookie = raw.split(";", 2)[0];
                    int eq = cookie.indexOf('=');
                    if (eq <= 0) continue;
                    String k = cookie.substring(0, eq).trim();
                    String v = cookie.substring(eq + 1).trim();
                    if (COOKIE_SID.equals(k) && !v.isEmpty()) sid = v;
                }
            }
            c.disconnect();
            JSONObject json = safeJson(text);
            if (code >= 400 || json == null) {
                String err = errOf(json, "");
                if (code == 401) return err.isEmpty() ? "账号或密码不正确" : err;
                return err.isEmpty() ? ("登录失败 HTTP " + code) : err;
            }
            if (sid == null) return "服务端没有下发会话，请检查地址是否正确";
            JSONObject u = json.optJSONObject("user");
            String csrf = json.optString("csrfToken", "");
            sp.edit().putString(K_BASE, b)
                    .putString(K_SID, sid)
                    .putString(K_CSRF, csrf)
                    .putString(K_USER, username.trim())
                    .putString(K_ROLE, u == null ? "" : u.optString("role", ""))
                    .putString(K_UID, u == null ? "" : u.optString("id", ""))
                    .putString(K_NAME, u == null ? username.trim()
                            : u.optString("display_name", u.optString("displayName", username.trim())))
                    .apply();
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "login failed", t);
            return "连接失败：" + t.getClass().getSimpleName() + (t.getMessage() == null ? "" : " " + t.getMessage());
        }
    }

    // ---------------- 素材库 ----------------

    /** 拉取全部未删除记录（自动翻页，最多 MAX_PAGES 页） */
    public List<RemoteItem> items() throws IOException {
        return items(false);
    }

    /** 拉取回收站记录（服务端 trash=1） */
    public List<RemoteItem> trashItems() throws IOException {
        return items(true);
    }

    private List<RemoteItem> items(boolean trash) throws IOException {
        List<RemoteItem> out = new ArrayList<>();
        for (int page = 1; page <= MAX_PAGES; page++) {
            ListPage p = itemsPage(page, PAGE_SIZE, trash);
            out.addAll(p.items);
            if (p.items.isEmpty() || out.size() >= p.total) break;
        }
        return out;
    }

    private static class ListPage {
        final List<RemoteItem> items = new ArrayList<>();
        long total;
    }

    private ListPage itemsPage(int page, int pageSize, boolean trash) throws IOException {
        String path = "/api/v1/items?page=" + page + "&pageSize=" + pageSize + (trash ? "&trash=1" : "");
        HttpURLConnection c = open(base(), path, "GET", true);
        try {
            int code = c.getResponseCode();
            String text = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
            if (code == 401) throw new IOException("登录已失效，请重新登录");
            JSONObject json = safeJson(text);
            captureCsrf(json);
            if (code >= 400) throw new IOException(errOf(json, "拉取素材库失败 HTTP " + code));
            if (json == null) throw new IOException("服务端返回无法解析");
            ListPage p = new ListPage();
            p.total = json.optLong("total", 0);
            JSONArray arr = json.optJSONArray("items");
            if (arr == null) return p;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                RemoteItem it = parseItem(o);
                if (it.usable()) p.items.add(it);
                if (it.hasVideo()) videoNames.put(it.id, it.videoName);
                if (it.status != null && !it.status.isEmpty()) statuses.put(it.id, it.status);
            }
            return p;
        } finally {
            c.disconnect();
        }
    }

    private static RemoteItem parseItem(JSONObject o) {
        RemoteItem it = new RemoteItem();
        it.id = o.optString("id", "");
        it.ownerId = o.optString("ownerId", "");
        it.title = o.optString("title", "");
        // 服务端对无视频的记录返回 JSON null；Android 的 optString 会把它变成
        // 字符串 "null"，随后被误判成有视频。这里统一清洗掉。
        it.imageName = cleanName(o.optString("imageName", ""));
        it.videoName = cleanName(o.optString("videoName", ""));
        it.status = o.optString("status", "");
        // 服务端对未共享/未删除返回 JSON null，optString 会变成 "null"，必须清洗
        it.familyId = cleanName(o.optString("familyId", ""));
        it.deletedAt = cleanName(o.optString("deletedAt", ""));
        it.createdAt = o.optString("createdAt", "");
        it.sizeBytes = o.optLong("sizeBytes", 0);
        return it;
    }

    /** 删除云端一条记录（服务端为软删除，进回收站），成功返回 null */
    public String deleteItem(String id) {
        if (id == null || id.isEmpty()) return "缺少记录 id";
        HttpURLConnection c = null;
        try {
            c = open(base(), "/api/v1/items/" + id, "DELETE", true);
            int code = c.getResponseCode();
            String text = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
            JSONObject json = safeJson(text);
            captureCsrf(json);
            if (code >= 400) return errOf(json, "删除失败 HTTP " + code);
            videoNames.remove(id);
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "delete failed", t);
            return "删除失败：" + t.getClass().getSimpleName();
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 从回收站恢复一条记录，成功返回 null */
    public String restoreItem(String id) {
        if (id == null || id.isEmpty()) return "缺少记录 id";
        return write("POST", "/api/v1/items/" + id + "/restore", null);
    }

    /** 清空回收站（永久删除可见的软删除作品），成功返回 null */
    public String emptyTrash() {
        return write("POST", "/api/v1/items/trash/empty", null);
    }

    /** 云端统计（回收站件数等） */
    public static class Stats {
        public long total;
        public long ready;
        public long processing;
        public long trashed;
        public long sizeBytes;
        public long trashedBytes;
    }

    public Stats stats() throws IOException {
        HttpURLConnection c = open(base(), "/api/v1/items/stats", "GET", true);
        try {
            int code = c.getResponseCode();
            String text = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
            if (code == 401) throw new IOException("登录已失效，请重新登录");
            JSONObject json = safeJson(text);
            captureCsrf(json);
            if (code >= 400) throw new IOException(errOf(json, "获取云端统计失败 HTTP " + code));
            if (json == null) throw new IOException("服务端返回无法解析");
            Stats st = new Stats();
            st.total = json.optLong("total", 0);
            st.ready = json.optLong("ready", 0);
            st.processing = json.optLong("processing", 0);
            st.trashed = json.optLong("trashed", 0);
            st.sizeBytes = json.optLong("sizeBytes", 0);
            st.trashedBytes = json.optLong("trashedBytes", 0);
            return st;
        } finally {
            c.disconnect();
        }
    }

    /** 申请打印一条记录，成功返回 null（打印机未接入时服务端仅入队并给出说明） */
    public String requestPrint(String itemId, String note) {
        HttpURLConnection c = null;
        try {
            JSONObject body = new JSONObject();
            body.put("copies", 1);
            body.put("note", note == null ? "" : note);
            c = open(base(), "/api/v1/items/" + itemId + "/print", "POST", true);
            c.setRequestProperty("Content-Type", "application/json");
            byte[] payload = body.toString().getBytes(Charset.forName("UTF-8"));
            c.setFixedLengthStreamingMode(payload.length);
            try (OutputStream os = c.getOutputStream()) {
                os.write(payload);
            }
            int code = c.getResponseCode();
            String text = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
            JSONObject json = safeJson(text);
            captureCsrf(json);
            if (code >= 400) return errOf(json, "申请失败 HTTP " + code);
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "print request failed", t);
            return "申请失败：" + t.getClass().getSimpleName();
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 拍摄上传结果 */
    public static class Upload {
        public boolean ok;
        public String id;
        public String error;
        /** 服务端落盘的主图文件名（HEIC 已转成 JPEG 时也在这里） */
        public String imageName;
        /** 服务端记录引用的视频文件名（可能是原片或转码产物） */
        public String videoName;
    }

    /** 最近一次 uploadMedia 的失败原因（服务端返回的 message / HTTP 码），用于给用户可读提示 */
    private volatile String lastUploadError = "";

    /** 最近一次 downloadFresh 的失败原因，用于同步失败提示 */
    public volatile String lastDownloadError = "";

    /**
     * 手机端直传一条拍摄记录：先传媒体，再写记录（ar-portrait 两步式）。
     * 服务端负责 HEIC 转码与视频统一转 H.264；作品默认名由服务端按
     * {@code takenAtMs}（图片创建时间）生成，规则与 Web 端一致。
     */
    public Upload uploadCapture(File image, String imageMime, File video, String videoMime,
                                long takenAtMs) {
        Upload up = new Upload();
        if (image == null || !image.exists() || image.length() == 0) {
            up.error = "照片文件为空";
            return up;
        }
        try {
            JSONObject img = uploadMedia(image, imageMime, "jpg");
            if (img == null) {
                up.error = "主图上传失败：" + lastUploadError;
                return up;
            }
            // optString 会把 JSON 的 null 变成字符串 "null"，必须过一遍 cleanName，
            // 否则 POST /items 带着 imageName="null" 过去，服务端就报「文件不存在:null」
            String imageName = cleanName(img.optString("fileName", ""));
            if (imageName.isEmpty()) {
                // 服务端没回文件名，后面写记录必然是「文件不存在:null」，
                // 在这里就把服务端的原话带出来，别再让它变成一个空指针错误
                up.error = "上传响应缺少 fileName：" + img.toString();
                return up;
            }
            up.imageName = imageName;
            String videoName = null;
            if (video != null && video.exists() && video.length() > 0) {
                JSONObject v = uploadMedia(video, videoMime, "mp4");
                if (v == null) {
                    up.error = "视频上传失败：" + lastUploadError;
                    return up;
                }
                videoName = cleanName(v.optString("fileName", ""));
            }
            // 没单独录视频时，用「动态照片」里内嵌的那一段（服务端 0.2.9 起会抽出来）
            if (videoName == null || videoName.isEmpty()) {
                String mv = cleanName(img.optString("videoFileName", ""));
                if (mv.matches("[A-Za-z0-9._-]+")) videoName = mv;
            }
            JSONObject body = new JSONObject();
            body.put("imageName", imageName);
            // 作品默认名由服务端按图片创建时间生成：优先原图 EXIF，缺 EXIF 时用这里
            // 上报的文件/相册时间。两端都不再自己拼 title。
            if (takenAtMs > 0) body.put("takenAt", rfc3339(takenAtMs));
            Trace.log("Upload", "items body=" + body);
            if (videoName != null && !videoName.isEmpty()) body.put("videoName", videoName);
            String sha = cleanName(img.optString("sha256", ""));
            if (!sha.isEmpty()) body.put("sha256", sha);
            HttpURLConnection c = open(base(), "/api/v1/items", "POST", true);
            c.setRequestProperty("Content-Type", "application/json");
            byte[] payload = body.toString().getBytes(Charset.forName("UTF-8"));
            c.setFixedLengthStreamingMode(payload.length);
            try (OutputStream os = c.getOutputStream()) {
                os.write(payload);
            }
            int code = c.getResponseCode();
            String text = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
            c.disconnect();
            JSONObject json = safeJson(text);
            if (code >= 400 || json == null) {
                up.error = errOf(json, "上传失败 HTTP " + code);
                return up;
            }
            up.ok = true;
            up.id = json.optString("id", "");
            up.videoName = cleanName(json.optString("videoName", ""));
            String storedImage = cleanName(json.optString("imageName", ""));
            if (!storedImage.isEmpty()) up.imageName = storedImage;
            return up;
        } catch (Throwable t) {
            Log.w(TAG, "upload failed", t);
            up.error = "上传失败：" + t.getClass().getSimpleName();
            return up;
        }
    }

    /**
     * 给已有作品补挂（或替换）一段视频：先传媒体，再调 items/{id}/video。
     * 服务端会把状态打回 processing 并排转码；成功返回 null，失败返回可展示原因。
     */
    public String attachVideo(String itemId, File video, String videoMime) {
        if (itemId == null || itemId.isEmpty()) return "缺少作品 id";
        if (video == null || !video.exists() || video.length() == 0) return "视频文件为空";
        try {
            JSONObject v = uploadMedia(video, videoMime, "mp4");
            if (v == null) return "视频上传失败：" + lastUploadError;
            String name = cleanName(v.optString("fileName", ""));
            if (name.isEmpty()) return "上传响应缺少 fileName：" + v;
            JSONObject body = new JSONObject();
            body.put("videoName", name);
            String err = write("POST", "/api/v1/items/" + encode(itemId) + "/video", body);
            if (err == null) {
                videoNames.put(itemId, name);
                statuses.put(itemId, "processing");
            }
            return err;
        } catch (Throwable t) {
            Log.w(TAG, "attach video failed", t);
            return "视频上传失败：" + t.getClass().getSimpleName();
        }
    }

    /** 毫秒时间戳 → 带本地时区偏移的 RFC3339，例如 2026-05-06T22:27:50+08:00 */
    private static String rfc3339(long ms) {
        return new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX",
                java.util.Locale.US).format(new java.util.Date(ms));
    }

    /**
     * 修改作品标题（PATCH /api/v1/items/{id}）。
     * 成功返回 null，失败返回可展示原因。
     */
    public String renameItem(String itemId, String title) {
        if (itemId == null || itemId.isEmpty()) return "缺少作品 id";
        String t = title == null ? "" : title.trim();
        if (t.isEmpty()) return "名称不能为空";
        if (t.codePointCount(0, t.length()) > 120) return "名称最多 120 字";
        try {
            JSONObject body = new JSONObject();
            body.put("title", t);
            return write("PATCH", "/api/v1/items/" + encode(itemId), body);
        } catch (Throwable e) {
            Log.w(TAG, "rename failed", e);
            return "重命名失败：" + e.getClass().getSimpleName();
        }
    }

    /**
     * POST /api/v1/media?name=xxx —— body 即文件原始字节。
     * 服务端按文件头嗅探类型，并只接受 ASCII 安全文件名，因此这里统一重命名。
     */
    private JSONObject uploadMedia(File f, String mime, String fallbackExt) throws IOException {
        String ext = extOf(f.getName(), fallbackExt);
        String name = "and_" + Long.toHexString(System.currentTimeMillis())
                + "_" + Integer.toHexString((int) (f.length() & 0xffff)) + "." + ext;
        HttpURLConnection c = null;
        try {
            c = open(base(), "/api/v1/media?name=" + encode(name), "POST", true);
            c.setConnectTimeout(CONNECT_MS);
            c.setReadTimeout(120000);
            c.setRequestProperty("Content-Type", mime == null ? "application/octet-stream" : mime);
            c.setFixedLengthStreamingMode(f.length());
            try (OutputStream os = c.getOutputStream();
                 InputStream in = new java.io.FileInputStream(f)) {
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                os.flush();
            } catch (IOException e) {
                // 服务端可能直接回错误并关流，按响应码继续处理
                Log.w(TAG, "upload stream aborted", e);
            }
            int code = c.getResponseCode();
            String text = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
            JSONObject json = safeJson(text);
            if (code >= 400 || json == null) {
                lastUploadError = errOf(json, "HTTP " + code);
                Log.w(TAG, "media upload failed: " + lastUploadError);
                return null;
            }
            lastUploadError = "";
            return json;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String extOf(String name, String fallback) {
        if (name != null) {
            int dot = name.lastIndexOf('.');
            if (dot > 0 && dot < name.length() - 1) {
                String e = name.substring(dot + 1).toLowerCase();
                if (e.matches("[a-z0-9]{1,5}")) return e;
            }
        }
        return fallback;
    }

    /** 某条记录的视频文件名；缓存未命中时拉一次素材库 */
    public String videoNameOf(String id) {
        if (id == null) return null;
        String hit = videoNames.get(id);
        if (hit != null) return hit;
        try {
            items();
        } catch (Throwable t) {
            Log.w(TAG, "videoNameOf refresh failed", t);
        }
        return videoNames.get(id);
    }

    /** 某条记录的状态（ready / processing / failed）；未知时返回空串 */
    public String statusOf(String id) {
        String s = id == null ? null : statuses.get(id);
        return s == null ? "" : s;
    }

    /** 下载进度回调（在工作线程回调，UI 需自行 post） */
    public interface Progress {
        void onProgress(long done, long total);
    }

    public long download(String path, File dst) {
        return download(path, dst, null);
    }

    /**
     * 下载 /f/xxx（或 /app/xxx.apk）到本地文件。
     *
     * 针对「远程视频只有 1.2MB/s、下到一半就断」的问题：
     *  · 大文件走多段并发 Range 请求，绕开单条 TCP 流的窗口/丢包限制；
     *  · 小文件或分段失败回退单流，失败后按 .part 断点续传；
     *  · 下载超时单独放宽到 60s，且最多重试 3 次（保留 .part，下次接着下）；
     *  · 覆盖已有文件时先删除目标，避免 rename 失败被误判为下载失败。
     * 成功返回最终字节数，失败返回 -1。
     */
    /**
     * 把「绝对 URL」压成同服务器上的路径。
     *
     * 服务端历史上会返回绝对 downloadUrl（https://public-host/...），而所有请求都要经过
     * base() 拼前缀，直接拿绝对地址会拼出 http://host/https://... 这种非法 URL，
     * 表现就是「下载失败，请检查网络后重试」。这里统一转成 path，仍从配置的服务器取，
     * 顺带也堵住了「从任意主机下载 APK」的口子。
     */
    private static String sameServerPath(String u) {
        if (u == null) return "";
        String s = u.trim();
        if (s.isEmpty()) return "";
        if (s.startsWith("http://") || s.startsWith("https://")) {
            try {
                java.net.URL x = new java.net.URL(s);
                String p = x.getPath();
                if (p == null || p.isEmpty()) return "";
                String q = x.getQuery();
                return q == null || q.isEmpty() ? p : p + "?" + q;
            } catch (Throwable t) {
                // URL 畸形时退回手工切：跳过 scheme://host 部分
                int i = s.indexOf("://");
                int j = i >= 0 ? s.indexOf('/', i + 3) : -1;
                return j >= 0 ? s.substring(j) : "";
            }
        }
        return s;
    }

    /**
     * 一次性从头下载（不复用 .part、不发 Range）。用于同步照片：小文件走这条更稳，
     * 也避免历史 .part/416 状态卡住导致同一批照片每次同步都失败。
     */
    public long downloadFresh(String path, File dst) {
        return downloadFresh(path, dst, null);
    }

    public long downloadFresh(String path, File dst, Progress cb) {
        lastDownloadError = "";
        path = sameServerPath(path);
        if (path == null || path.isEmpty() || dst == null) return -1;
        File dir = dst.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            lastDownloadError = "无法创建目录";
            return -1;
        }
        File tmp = new File(dir, dst.getName() + ".tmp");
        //noinspection ResultOfMethodCallIgnored
        tmp.delete();
        HttpURLConnection c = null;
        try {
            c = open(base(), path, "GET", true);
            c.setReadTimeout(DOWNLOAD_READ_MS);
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                lastDownloadError = "HTTP " + code;
                return -1;
            }
            long total = c.getContentLengthLong();
            long done = 0;
            try (InputStream in = c.getInputStream();
                 FileOutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    done += n;
                    if (cb != null) cb.onProgress(done, total);
                }
                out.flush();
                out.getFD().sync();
            }
            if (total > 0 && done != total) {
                lastDownloadError = "下载不完整 " + done + "/" + total;
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return -1;
            }
            if (dst.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dst.delete();
            }
            if (!tmp.renameTo(dst)) {
                lastDownloadError = "落盘失败";
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return -1;
            }
            return done;
        } catch (Throwable t) {
            lastDownloadError = t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage());
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return -1;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    public long download(String path, File dst, Progress cb) {
        if (dst == null) return -1;
        path = sameServerPath(path);
        if (path.isEmpty()) return -1;
        File dir = dst.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) return -1;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                long n = downloadOnce(path, dst, cb, attempt == 0);
                if (n > 0) return n;
            } catch (Throwable t) {
                Log.w(TAG, "download attempt " + attempt + " failed " + path, t);
            }
            try {
                Thread.sleep(700L * (attempt + 1));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return -1;
    }

    private long downloadOnce(String path, File dst, Progress cb, boolean allowSegmented)
            throws IOException {
        final File tmp = new File(dst.getParentFile(), dst.getName() + ".part");
        long offset = tmp.exists() ? tmp.length() : 0;

        if (allowSegmented && offset == 0) {
            long total = probeSize(path);
            if (total > 4L * 1024 * 1024) {
                long seg = downloadSegmented(path, dst, total, cb);
                if (seg > 0) return seg;
            }
        }

        HttpURLConnection c = null;
        boolean append = offset > 0;
        try {
            c = open(base(), path, "GET", true);
            c.setReadTimeout(DOWNLOAD_READ_MS);
            if (append) c.setRequestProperty("Range", "bytes=" + offset + "-");
            int code = c.getResponseCode();
            if (code == 416) {                       // .part 比服务端文件还长，丢掉重下
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return -1;
            }
            if (code != 200 && code != 206) return -1;
            if (code == 200) {                       // 服务端不支持续传：从头写
                append = false;
                offset = 0;
            }
            long total = -1;
            String cr = c.getHeaderField("Content-Range");
            if (cr != null) {
                int slash = cr.lastIndexOf('/');
                if (slash > 0) {
                    try {
                        total = Long.parseLong(cr.substring(slash + 1).trim());
                    } catch (Throwable ignore) {
                    }
                }
            }
            if (total < 0) {
                long len = c.getContentLengthLong();
                if (len > 0) total = len + offset;
            }
            long done = offset;
            try (InputStream in = c.getInputStream();
                 FileOutputStream fos = new FileOutputStream(tmp, append)) {
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    done += n;
                    if (cb != null) cb.onProgress(done, total);
                }
                fos.getFD().sync();
            }
            if (total > 0 && done < total) return -1;  // 半截：留给重试续传
            if (dst.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dst.delete();
            }
            if (!tmp.renameTo(dst)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return -1;
            }
            return done;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** HEAD 探长度；不支持 HEAD 时返回 -1，调用方自动回退单流下载 */
    private long probeSize(String path) {
        HttpURLConnection c = null;
        try {
            c = open(base(), path, "HEAD", true);
            c.setReadTimeout(CONNECT_MS);
            if (c.getResponseCode() != 200) return -1;
            return c.getContentLengthLong();
        } catch (Throwable t) {
            return -1;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 多段并发 Range 下载；任何一段异常则整体回退单流 */
    private long downloadSegmented(final String path, File dst, final long total, final Progress cb) {
        // 大文件多开几路：单条 TCP 在弱网/远距离链路上常被窗口与丢包卡在 1MB/s 上下
        final int parts = total > 16L * 1024 * 1024 ? 6 : 4;
        final File tmp = new File(dst.getParentFile(), dst.getName() + ".part");
        final java.util.concurrent.atomic.AtomicLong done =
                new java.util.concurrent.atomic.AtomicLong();
        final java.util.concurrent.atomic.AtomicReference<Throwable> error =
                new java.util.concurrent.atomic.AtomicReference<>();
        try {
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            final long chunk = (total + parts - 1) / parts;
            List<Thread> threads = new ArrayList<>();
            for (int i = 0; i < parts; i++) {
                final long start = i * chunk;
                final long end = Math.min(total - 1, start + chunk - 1);
                if (start > end) break;
                Thread t = new Thread(() -> {
                    HttpURLConnection c = null;
                    java.io.RandomAccessFile raf = null;
                    try {
                        c = open(base(), path, "GET", true);
                        c.setReadTimeout(DOWNLOAD_READ_MS);
                        c.setRequestProperty("Range", "bytes=" + start + "-" + end);
                        if (c.getResponseCode() != 206) throw new IOException("no range support");
                        raf = new java.io.RandomAccessFile(tmp, "rw");
                        raf.setLength(total);
                        raf.seek(start);
                        long pos = start;
                        try (InputStream in = c.getInputStream()) {
                            byte[] buf = new byte[256 * 1024];
                            int n;
                            while ((n = in.read(buf)) > 0) {
                                if (pos + n > end + 1) n = (int) (end + 1 - pos);
                                raf.write(buf, 0, n);
                                pos += n;
                                if (cb != null) cb.onProgress(done.addAndGet(n), total);
                                if (pos > end) break;
                            }
                        }
                        if (pos != end + 1) throw new IOException("short segment");
                    } catch (Throwable e) {
                        error.compareAndSet(null, e);
                    } finally {
                        if (raf != null) try { raf.close(); } catch (Throwable ignore) { }
                        if (c != null) c.disconnect();
                    }
                }, "dl-part-" + i);
                t.start();
                threads.add(t);
            }
            for (Thread t : threads) t.join();
            if (error.get() != null) {
                Log.w(TAG, "segmented download failed", error.get());
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return -1;
            }
            if (dst.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dst.delete();
            }
            if (!tmp.renameTo(dst)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return -1;
            }
            return total;
        } catch (Throwable t) {
            Log.w(TAG, "segmented download aborted", t);
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return -1;
        }
    }

    // ---------------- 家庭（Family） ----------------

    /** 家庭成员 */
    public static class FamilyMember {
        public String id = "";
        public String username = "";
        public String displayName = "";
        public String role = "";
        public int itemCount = 0;

        public String name() {
            return displayName == null || displayName.isEmpty() ? username : displayName;
        }
    }

    /** 家庭相册中的一张照片 */
    public static class FamilyPhoto {
        public String id = "";
        public String ownerId = "";
        public String ownerName = "";
        public String title = "";
        public String createdAt = "";
        public String imageName = "";
        public String videoName = "";
        public String addedAt = "";

        public boolean hasVideo() { return videoName != null && !videoName.isEmpty(); }
    }

    /** 家庭（含成员与相册） */
    public static class Family {
        public String id = "";
        public String name = "";
        public String ownerId = "";
        public String role = "";
        public String createdAt = "";
        public int memberCount = 0;
        public int photoCount = 0;
        public final List<FamilyMember> members = new ArrayList<>();
        public final List<FamilyPhoto> album = new ArrayList<>();
    }

    /** 后端账号（用于添加成员时的候选列表） */
    public static class Account {
        public String id = "";
        public String username = "";
        public String displayName = "";
        public String role = "";
        public int itemCount = 0;

        public String name() {
            return displayName == null || displayName.isEmpty() ? username : displayName;
        }
    }

    private static FamilyMember parseMember(JSONObject o) {
        FamilyMember m = new FamilyMember();
        m.id = o.optString("userId", o.optString("id", ""));
        m.username = o.optString("username", "");
        m.displayName = o.optString("displayName", m.username);
        m.role = o.optString("role", "");
        m.itemCount = o.optInt("itemCount", 0);
        return m;
    }

    private static FamilyPhoto parsePhoto(JSONObject o) {
        FamilyPhoto p = new FamilyPhoto();
        p.id = o.optString("id", "");
        p.ownerId = o.optString("ownerId", "");
        p.ownerName = o.optString("ownerName", "");
        p.title = o.optString("title", "");
        p.createdAt = o.optString("createdAt", "");
        p.imageName = o.optString("imageName", "");
        p.videoName = o.optString("videoName", "");
        p.addedAt = o.optString("addedAt", "");
        return p;
    }

    private static Family parseFamily(JSONObject o) {
        Family f = new Family();
        f.id = o.optString("id", "");
        f.name = o.optString("name", "");
        f.ownerId = o.optString("ownerId", "");
        f.role = o.optString("role", "");
        f.createdAt = o.optString("createdAt", "");
        f.memberCount = o.optInt("memberCount", 0);
        // 新接口的作品数叫 itemCount
        f.photoCount = o.optInt("itemCount", o.optInt("photoCount", 0));
        return f;
    }

    /** 我可见的家庭列表（服务端直接返回数组） */
    public List<Family> families() throws IOException {
        HttpURLConnection c = open(base(), "/api/v1/families", "GET", true);
        try {
            int code = c.getResponseCode();
            String text = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
            if (code == 401) throw new IOException("登录已失效，请重新登录");
            JSONObject json = safeJson(text);
            captureCsrf(json);
            if (code >= 400) throw new IOException(errOf(json, "获取家庭失败 HTTP " + code));
            List<Family> out = new ArrayList<>();
            JSONArray arr = jsonArrayPayload(text, "families");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) out.add(parseFamily(o));
                }
            }
            return out;
        } finally {
            c.disconnect();
        }
    }

    /** 家庭详情：成员 + 家庭相册（成员列表与家庭作品分别取一次） */
    public Family familyDetail(String id) throws IOException {
        Family f = new Family();
        f.id = id;

        HttpURLConnection c = open(base(), "/api/v1/families/" + id + "/members", "GET", true);
        try {
            int code = c.getResponseCode();
            String text = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
            if (code == 401) throw new IOException("登录已失效，请重新登录");
            JSONObject json = safeJson(text);
            captureCsrf(json);
            if (code >= 400) throw new IOException(errOf(json, "获取家庭成员失败 HTTP " + code));
            JSONArray arr = jsonArrayPayload(text, "members");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) f.members.add(parseMember(o));
                }
            }
            f.memberCount = f.members.size();
        } finally {
            c.disconnect();
        }

        HttpURLConnection c2 = open(base(), "/api/v1/families/" + id + "/items", "GET", true);
        try {
            int code = c2.getResponseCode();
            String text = readAll(code >= 400 ? c2.getErrorStream() : c2.getInputStream());
            if (code == 401) throw new IOException("登录已失效，请重新登录");
            JSONObject json = safeJson(text);
            captureCsrf(json);
            if (code >= 400) throw new IOException(errOf(json, "获取家庭相册失败 HTTP " + code));
            JSONArray arr = json == null ? null : json.optJSONArray("items");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) f.album.add(parsePhoto(o));
                }
            }
            f.photoCount = f.album.size();
        } finally {
            c2.disconnect();
        }
        return f;
    }

    /** 全部账号（仅管理员），用于挑选家庭成员 */
    public List<Account> accounts() throws IOException {
        HttpURLConnection c = open(base(), "/api/v1/users", "GET", true);
        try {
            int code = c.getResponseCode();
            String text = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
            if (code == 401) throw new IOException("登录已失效，请重新登录");
            JSONObject json = safeJson(text);
            captureCsrf(json);
            if (code >= 400) throw new IOException(errOf(json, "获取成员列表失败 HTTP " + code));
            List<Account> out = new ArrayList<>();
            JSONArray arr = jsonArrayPayload(text, "users");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    if (o.optInt("disabled", 0) == 1) continue;
                    Account a = new Account();
                    a.id = o.optString("id", "");
                    a.username = o.optString("username", "");
                    a.displayName = o.optString("displayName", a.username);
                    a.role = o.optString("role", "");
                    a.itemCount = o.optInt("itemCount", 0);
                    out.add(a);
                }
            }
            return out;
        } finally {
            c.disconnect();
        }
    }

    /**
     * 某个成员的照片。ar-portrait 没有 member-photos 接口，
     * 这里退化为「我可见的作品里按 ownerId 过滤」——自己和他人的共享家庭作品都能拿到，
     * 拿不到他人未共享的作品（服务端也不允许）。
     */
    public List<FamilyPhoto> memberPhotos(String familyId, String userId) throws IOException {
        List<FamilyPhoto> out = new ArrayList<>();
        for (RemoteItem it : items()) {
            if (userId != null && !userId.isEmpty() && !userId.equals(it.ownerId)) continue;
            FamilyPhoto p = new FamilyPhoto();
            p.id = it.id;
            p.ownerId = it.ownerId;
            p.title = it.title;
            p.createdAt = it.createdAt;
            p.imageName = it.imageName;
            p.videoName = it.videoName;
            out.add(p);
        }
        return out;
    }

    /** 创建家庭，成功返回 null */
    public String createFamily(String name) {
        try {
            JSONObject body = new JSONObject();
            body.put("name", name);
            return write("POST", "/api/v1/families", body);
        } catch (Throwable t) {
            return "创建失败：" + t.getClass().getSimpleName();
        }
    }

    /** 家庭改名：ar-portrait 未提供该接口 */
    public String renameFamily(String id, String name) {
        return "当前服务端未提供家庭改名接口，请到网页端操作";
    }

    /** 删除家庭：ar-portrait 未提供该接口 */
    public String deleteFamily(String id) {
        return "当前服务端未提供删除家庭接口，请到网页端操作";
    }

    /** 通过用户名把账号加入家庭，成功返回 null */
    public String addMember(String familyId, String username) {
        try {
            JSONObject body = new JSONObject();
            body.put("username", username);
            body.put("role", "viewer");
            return write("POST", "/api/v1/families/" + familyId + "/members", body);
        } catch (Throwable t) {
            return "添加失败：" + t.getClass().getSimpleName();
        }
    }

    /** 把成员移出家庭，成功返回 null */
    public String removeMember(String familyId, String userId) {
        return write("DELETE", "/api/v1/families/" + familyId + "/members/" + userId, null);
    }

    /** 把成员照片加入家庭相册，成功返回 null */
    public String addToAlbum(String familyId, String itemId) {
        try {
            JSONObject body = new JSONObject();
            body.put("itemId", itemId);
            return write("POST", "/api/v1/families/" + familyId + "/items", body);
        } catch (Throwable t) {
            return "加入失败：" + t.getClass().getSimpleName();
        }
    }

    /** 从家庭相册移出（不删照片本体），成功返回 null */
    public String removeFromAlbum(String familyId, String itemId) {
        return write("DELETE", "/api/v1/families/" + familyId + "/items/" + itemId, null);
    }

    /** 清空家庭相册（照片本体仍在各自图库），成功返回 null */
    public String clearAlbum(String familyId) {
        try {
            Family f = familyDetail(familyId);
            for (FamilyPhoto p : f.album) {
                String err = removeFromAlbum(familyId, p.id);
                if (err != null) return err;
            }
            return null;
        } catch (Throwable t) {
            return "清空失败：" + t.getClass().getSimpleName();
        }
    }

    private static String errOf(JSONObject json, String fallback) {
        if (json == null) return fallback;
        JSONObject e = json.optJSONObject("error");
        if (e != null) {
            String m = e.optString("message", "");
            if (m != null && !m.isEmpty()) return m;
        }
        String err = json.optString("error", "");
        if (err != null && !err.isEmpty() && !"true".equals(err) && !"{}".equals(err)) return err;
        return fallback;
    }

    /** 兼容「裸数组」与「{key:[...]}」两种返回 */
    private static JSONArray jsonArrayPayload(String text, String key) {
        if (text == null) return null;
        String t = text.trim();
        if (t.startsWith("[")) {
            try {
                return new JSONArray(t);
            } catch (Throwable e) {
                return null;
            }
        }
        JSONObject json = safeJson(t);
        return json == null ? null : json.optJSONArray(key);
    }

    private static String encode(String s) {
        try {
            return java.net.URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Throwable t) {
            return s == null ? "" : s;
        }
    }

    /** JSON 写请求统一出口：成功返回 null，失败返回可展示的原因 */
    private String write(String method, String path, JSONObject body) {
        HttpURLConnection c = null;
        try {
            c = open(base(), path, method, true);
            if (body != null) {
                c.setRequestProperty("Content-Type", "application/json");
                byte[] payload = body.toString().getBytes(Charset.forName("UTF-8"));
                c.setFixedLengthStreamingMode(payload.length);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(payload);
                }
            }
            int code = c.getResponseCode();
            String text = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
            JSONObject json = safeJson(text);
            captureCsrf(json);
            if (code >= 400) return errOf(json, "操作失败 HTTP " + code);
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "write " + path + " failed", t);
            return "网络异常：" + t.getClass().getSimpleName();
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ---------------- 底层 ----------------

    private HttpURLConnection open(String b, String path, String method, boolean withAuth) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(normalizeBase(b) + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(CONNECT_MS);
        c.setReadTimeout(READ_MS);
        c.setUseCaches(false);
        c.setRequestProperty("Accept", "application/json, */*");
        if (withAuth) {
            String sid = sp.getString(K_SID, "");
            if (!sid.isEmpty()) c.setRequestProperty("Cookie", COOKIE_SID + "=" + sid);
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                String csrf = sp.getString(K_CSRF, "");
                if (!csrf.isEmpty()) c.setRequestProperty("X-CSRF-Token", csrf);
            }
        }
        return c;
    }

    /** 服务端会在登录 / me 的响应体里回带 csrfToken，这里顺手刷新，避免写请求 403 */
    private void captureCsrf(JSONObject json) {
        if (json == null) return;
        String csrf = json.optString("csrfToken", "");
        if (!csrf.isEmpty()) sp.edit().putString(K_CSRF, csrf).apply();
    }

    private static JSONObject safeJson(String text) {
        if (text == null) return null;
        String t = text.trim();
        if (!t.startsWith("{")) return null;
        try {
            return new JSONObject(t);
        } catch (Throwable e) {
            return null;
        }
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream i = in; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = i.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        }
    }
}
