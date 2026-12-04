package com.dimerry.artrack;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

/**
 * 检查更新：默认读取 GitHub Releases；也可以在构建时把更新源改成自建 ar-portrait。
 *
 * 更新源由 BuildConfig.UPDATE_FEED_URL 决定（Gradle 属性 AR_UPDATE_FEED_URL）：
 * - 默认：https://api.github.com/repos/Dimerry/ar-portrait-Android/releases/latest
 * - 自建：http://<ar-portrait>:8090/api/app/latest
 *
 * 两种返回格式自动识别：GitHub 有 tag_name，ar-portrait 有 versionCode。
 * 下载地址支持相对路径（自建服务端返回 /api/app/download/...）。
 */
final class UpdateKit {

    private static final String TAG = "UpdateKit";

    static final String GITHUB_FEED_URL =
            "https://api.github.com/repos/Dimerry/ar-portrait-Android/releases/latest";

    private UpdateKit() {
    }

    static class Info {
        int versionCode;
        int minSupportedVersionCode;
        String versionName = "";
        long size;
        String notes = "";
        String url = "";
        String sha256 = "";
        String feed = "";
        boolean fromGithub;
        String error;
        boolean available;
    }

    static String feedUrl() {
        String u = BuildConfig.UPDATE_FEED_URL;
        if (u == null || u.trim().isEmpty()) return GITHUB_FEED_URL;
        return u.trim();
    }

    static Info check() {
        Info info = new Info();
        info.feed = feedUrl();
        try {
            String body = get(info.feed);
            if (body.contains("\"tag_name\"")) parseGithub(body, info);
            else parseSelfHosted(body, info);
        } catch (Throwable t) {
            Log.w(TAG, "check failed", t);
            String msg = t.getMessage();
            info.error = msg == null || msg.isEmpty() ? "网络错误" : msg;
        }
        return info;
    }

    /** GitHub Release：tag 形如 v1.0.50，资产里取第一个 APK。 */
    private static void parseGithub(String body, Info info) throws Exception {
        JSONObject o = new JSONObject(body);
        String tag = o.optString("tag_name", o.optString("name", ""));
        info.versionName = tag.startsWith("v") || tag.startsWith("V") ? tag.substring(1) : tag;
        info.versionCode = codeFromName(info.versionName);
        info.notes = o.optString("body", "");
        info.fromGithub = true;
        JSONArray assets = o.optJSONArray("assets");
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.getJSONObject(i);
                String name = a.optString("name", "");
                if (!name.toLowerCase(Locale.US).endsWith(".apk")) continue;
                info.url = a.optString("browser_download_url", "");
                info.size = a.optLong("size", 0);
                String digest = a.optString("digest", "");
                if (digest.startsWith("sha256:")) info.sha256 = digest.substring(7);
                break;
            }
        }
        info.available = !info.versionName.isEmpty() && !info.url.isEmpty();
        if (!info.available) info.error = "最新 Release 没有可用的 APK";
    }

    /** ar-portrait GET /api/app/latest：字段与旧版 /api/app/latest 一致。 */
    private static void parseSelfHosted(String body, Info info) throws Exception {
        JSONObject o = new JSONObject(body);
        info.versionCode = o.optInt("versionCode", 0);
        info.versionName = o.optString("versionName", "");
        info.size = o.optLong("sizeBytes", o.optLong("size", 0));
        info.notes = o.optString("notes", "");
        info.sha256 = o.optString("sha256", "");
        info.minSupportedVersionCode = o.optInt("minSupportedVersionCode", 0);
        info.url = o.optString("downloadUrl", "");
        if (info.url.isEmpty()) {
            String file = o.optString("file", "");
            if (!file.isEmpty()) info.url = "/api/app/download/" + file;
        }
        info.url = resolve(info.feed, info.url);
        info.available = info.versionCode > 0 && !info.url.isEmpty();
        if (!info.available) info.error = "服务端没有可用的客户端版本";
    }

    /** 1.2.0 → 10200；解析失败返回 0。 */
    static int codeFromName(String name) {
        if (name == null) return 0;
        String n = name.trim();
        if (n.startsWith("v") || n.startsWith("V")) n = n.substring(1);
        String[] p = n.split("\\.");
        if (p.length < 2) return 0;
        try {
            int major = Integer.parseInt(p[0].replaceAll("[^0-9]", ""));
            int minor = Integer.parseInt(p[1].replaceAll("[^0-9]", ""));
            int patch = p.length > 2 ? Integer.parseInt(p[2].replaceAll("[^0-9]", "")) : 0;
            return major * 10000 + minor * 100 + patch;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 更新说明最多保留几条 */
    private static final int NOTE_MAX_LINES = 4;
    /** 单条说明最多多少字 */
    private static final int NOTE_LINE_CHARS = 56;
    /** 说明总字数上限 */
    private static final int NOTE_MAX_CHARS = 200;
    /** 只看这些小节里的条目：版本号、安装步骤、免责声明之类的段落一律不要 */
    private static final String[] NOTE_SECTION_HINTS = {
            "更新内容", "更新说明", "新增", "改进", "优化", "修复", "变更", "changed", "added",
            "fixed", "new", "feature", "improve",
    };

    /**
     * 只保留更新说明里的关键条目：Release 正文常是整篇变更日志，
     * 原样塞进对话框会把「立即更新」按钮顶出屏幕。
     */
    static String briefNotes(String notes) {
        if (notes == null) return "";
        String text = notes.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder out = new StringBuilder();
        int lines = 0;
        for (String raw : pickImportantLines(text)) {
            if (lines >= NOTE_MAX_LINES || out.length() >= NOTE_MAX_CHARS) break;
            int room = NOTE_MAX_CHARS - out.length();
            if (room <= 1) break;
            String line = raw;
            if (line.length() > NOTE_LINE_CHARS) line = line.substring(0, NOTE_LINE_CHARS) + "…";
            if (line.length() > room) line = line.substring(0, room - 1) + "…";
            if (out.length() > 0) out.append('\n');
            out.append(line);
            lines++;
        }
        return out.toString();
    }

    /** 优先取「新增 / 改进 / 修复」类小节里的条目；没有小节结构时退回正文前几条 */
    private static java.util.List<String> pickImportantLines(String text) {
        java.util.List<String> picked = new java.util.ArrayList<>();
        String[] raw = text.split("\n");
        String heading = "";
        boolean inImportantSection = false;
        for (String line : raw) {
            String s = line.trim();
            if (s.isEmpty()) continue;
            if (s.startsWith("#")) {
                int level = 0;
                while (level < s.length() && s.charAt(level) == '#') level++;
                String h = cleanNoteLine(s);
                if (h.isEmpty()) continue;
                // 二级以上标题决定「这一段值不值得看」，更深的小标题沿用父级判断
                if (level <= 2) {
                    inImportantSection = isImportantSection(h);
                    heading = inImportantSection ? h : "";
                }
                continue;
            }
            if (!inImportantSection) continue;
            String item = cleanNoteLine(s);
            if (item.isEmpty() || isMetadataLine(item)) continue;
            if (picked.isEmpty() && !heading.isEmpty()) picked.add(heading);
            picked.add(item);
            if (picked.size() >= NOTE_MAX_LINES) break;
        }
        if (picked.isEmpty()) {
            for (String line : raw) {
                String item = cleanNoteLine(line);
                if (item.isEmpty() || isMetadataLine(item)) continue;
                picked.add(item);
                if (picked.size() >= NOTE_MAX_LINES) break;
            }
        }
        return picked;
    }

    private static boolean isImportantSection(String heading) {
        String h = heading.toLowerCase(java.util.Locale.US);
        for (String hint : NOTE_SECTION_HINTS) {
            if (h.contains(hint)) return true;
        }
        return false;
    }

    /** 版本号 / 包名 / 摘要 / 安装步骤之类的行：对「要不要更新」没有帮助 */
    private static boolean isMetadataLine(String s) {
        String l = s.toLowerCase(java.util.Locale.US);
        return l.startsWith("versionname") || l.startsWith("versioncode")
                || l.startsWith("包名") || l.startsWith("abi ") || l.startsWith("abi`")
                || l.startsWith("安装包") || l.startsWith("sha-256") || l.startsWith("sha256")
                || l.startsWith("最低 android") || l.startsWith("最低系统")
                || l.startsWith("target ") || l.startsWith("许可证") || l.startsWith("license");
    }

    /** 去掉 Markdown 修饰：标题井号、列表符号、图片、链接、加粗、行内代码、HTML 标签 */
    private static String cleanNoteLine(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        if (s.startsWith("![") || s.matches("^[-*_]{3,}$")) return "";
        s = s.replaceAll("!\\[[^\\]]*\\]\\([^)]*\\)", "");
        s = s.replaceAll("\\[([^\\]]+)\\]\\([^)]*\\)", "$1");
        s = s.replaceAll("<[^>]+>", "");
        s = s.replaceAll("^#+\\s*", "");
        s = s.replaceAll("^[-*+]\\s+", "");
        s = s.replaceAll("^\\d+[.)]\\s+", "");
        s = s.replace("**", "").replace("__", "").replace("`", "");
        return s.trim();
    }

    /**
     * 比较版本：GitHub 用 tag 解析出的版本号，自建服务端用 versionCode。
     * currentCode 是当前 APK 的 versionCode（1.2.0 → 62，与 tag 解析出的 10200 不同规则）。
     */
    static boolean isNewer(String currentName, int currentCode, Info u) {
        if (u == null || !u.available) return false;
        if (u.fromGithub) {
            int c = codeFromName(currentName);
            return u.versionCode > 0 && c > 0 && u.versionCode > c;
        }
        if (u.versionCode > 0 && currentCode > 0) return u.versionCode > currentCode;
        return currentName == null || !currentName.equals(u.versionName);
    }

    private static String resolve(String feed, String link) {
        if (link == null) return "";
        String l = link.trim();
        if (l.isEmpty()) return "";
        if (l.startsWith("http://") || l.startsWith("https://")) return l;
        try {
            URL f = new URL(feed);
            String base = f.getProtocol() + "://" + f.getAuthority();
            return base + (l.startsWith("/") ? l : "/" + l);
        } catch (Throwable t) {
            return l;
        }
    }

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        c.setRequestProperty("Accept", "application/vnd.github+json, application/json");
        c.setRequestProperty("User-Agent", "ar-portrait-android");
        try {
            int code = c.getResponseCode();
            if (code == 403) throw new IllegalStateException("GitHub API 限流或服务端拒绝（HTTP 403）");
            if (code == 404) throw new IllegalStateException("更新源还没有发布版本（HTTP 404）");
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) throw new IllegalStateException("HTTP " + code);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            if (code >= 400) throw new IllegalStateException("HTTP " + code);
            return bos.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    /** 下载更新包并回报进度，返回写入字节数；失败返回 -1。 */
    static long download(String url, java.io.File out, Progress p) {
        HttpURLConnection c = null;
        InputStream in = null;
        java.io.OutputStream os = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("Accept", "application/octet-stream");
            c.setRequestProperty("User-Agent", "ar-portrait-android");
            int code = c.getResponseCode();
            if (code >= 400) return -1;
            long total = c.getContentLengthLong();
            in = c.getInputStream();
            os = new java.io.FileOutputStream(out);
            byte[] buf = new byte[64 * 1024];
            long done = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
                done += n;
                if (p != null) p.onProgress(done, total);
            }
            os.flush();
            return done;
        } catch (Throwable t) {
            Log.w(TAG, "download failed", t);
            return -1;
        } finally {
            try {
                if (in != null) in.close();
            } catch (Throwable ignore) {
            }
            try {
                if (os != null) os.close();
            } catch (Throwable ignore) {
            }
            if (c != null) c.disconnect();
        }
    }

    interface Progress {
        void onProgress(long done, long total);
    }
}
