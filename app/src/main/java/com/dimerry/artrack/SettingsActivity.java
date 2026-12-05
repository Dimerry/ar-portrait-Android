package com.dimerry.artrack;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.database.Cursor;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.core.content.FileProvider;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 独立设置界面：完全脱离相机（相机里只留齿轮入口）。
 * 日间白底黑字、夜间深底白字，随系统 uiMode 自动切换。
 */
public class SettingsActivity extends ComponentActivity {

    private volatile boolean destroyed = false;
    private static final String TAG = "Settings";
    static final String PREFS = "artrack";
    static final String K_HEIF = "capture_heif";
    /** 陀螺仪补偿：把上一帧位姿按实测转角推到预览末帧时刻 */
    static final String K_PREDICT = "gyro_predict";
    /** 陀螺补偿强度：把位姿往前推多少毫秒（0/20/40/60） */
    static final String K_PRED_SPAN = "predict_span_ms";
    /** 旧版布尔值：叠加视频时是否画追踪框（仅用于迁移到 K_BORDER_MODE） */
    static final String K_BORDER_VIDEO = "border_with_video";
    /**
     * 追踪框显示方式：0=已关闭，1=已开启，2=仅追踪框（不叠视频，调试用）。
     * 为了让设置页点一下就能循环，存成整数而不是三个开关。
     */
    static final String K_BORDER_MODE = "border_mode";
    static final int BORDER_OFF = 0, BORDER_ON = 1, BORDER_ONLY = 2;
    /** 识别引擎：true = TraceAR Rust 核心（实验），false = 原 OpenCV 内核 */
    static final String K_TRACEAR = "tracear_engine";

    private Backend backend;
    private TargetStore store;
    private CaptureQueue queue;
    private SharedPreferences sp;

    private LinearLayout content;
    private LinearLayout header;
    private final Handler main = new Handler(Looper.getMainLooper());

    /** 已确认有新版本、等安装权限或等接着走的更新信息 */
    private UpdateKit.Info pendingUpdate;
    /** 刚打开「安装未知应用」授权页，返回时要继续更新流程 */
    private boolean awaitingInstallPermission;
    /** 包已下好但缺安装权限时暂存，授权回来直接装，不再重下 */
    private File pendingInstallApk;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ModeKit.applyBars(this);
        backend = new Backend(this);
        store = TargetStore.get(this);
        queue = new CaptureQueue(this);
        sp = getSharedPreferences(PREFS, MODE_PRIVATE);

        setContentView(buildRoot());
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从「安装未知应用」授权页回来：授权了就把更新流程接着走完
        if (awaitingInstallPermission) {
            awaitingInstallPermission = false;
            if (needsInstallPermission()) {
                pendingUpdate = null;
                pendingInstallApk = null;
                toast("未开启「安装未知应用」，已取消更新");
            } else if (pendingInstallApk != null) {
                // 包已经下完了，直接装，不用重新下载
                File apk = pendingInstallApk;
                pendingInstallApk = null;
                pendingUpdate = null;
                installApk(apk);
            } else if (pendingUpdate != null) {
                UpdateKit.Info u = pendingUpdate;
                pendingUpdate = null;
                showUpdatePrompt(u);
            }
        }
        // 从云端相册 / 登录等子页返回：重建，保持数值最新
        refresh();
    }

    // ======================= UI =======================

    private View buildRoot() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ModeKit.bg(this));

        header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(8), dp(8), dp(16), dp(8));

        TextView back = new TextView(this);
        back.setText("‹");
        back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f);
        back.setTextColor(ModeKit.text(this));
        back.setGravity(Gravity.CENTER);
        back.setPadding(dp(12), 0, dp(8), 0);
        back.setOnClickListener(v -> finish());
        header.addView(back, new LinearLayout.LayoutParams(dp(44), dp(44)));

        TextView title = new TextView(this);
        title.setText("设置");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setTextColor(ModeKit.text(this));
        header.addView(title, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView sv = new ScrollView(this);
        sv.setClipToPadding(false);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(4), dp(16), dp(28));
        sv.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            header.setPadding(dp(8), bars.top + dp(6), dp(16), dp(6));
            content.setPadding(dp(16), dp(4), dp(16), bars.bottom + dp(28));
            return insets;
        });
        return root;
    }

    private void refresh() {
        if (content == null) return;
        content.removeAllViews();
        boolean logged = backend != null && backend.loggedIn();

        // ---- 云端：服务器与账号合并为一行，避免两行重复 ----
        addSection("云端", new View[]{
                row("服务器 · 账号", logged ? "已登录 · " + backend.user() : "未登录",
                        null, v -> loginDialog()),
                row("云端相册", "浏览 · 上传 · 删除 · 打印", null,
                        v -> {
                            if (!logged) {
                                toast("请先登录后端账号");
                                return;
                            }
                            startActivity(new Intent(this, CloudAlbumActivity.class));
                        }),
                row("家庭", "创建家庭和分享照片",
                        null, v -> {
                            if (!logged) {
                                toast("请先登录后端账号");
                                loginDialog();
                                return;
                            }
                            startActivity(new Intent(this, FamilyActivity.class));
                        }),
                syncRow(logged),
        });

        // ---- 拍摄 ----
        addSection("拍摄", new View[]{
                row("动态照片", captureMotion() ? "开启（快门前后各 1.5 秒）" : "关闭（长按拍摄视频）", null,
                        v -> {
                            sp.edit().putBoolean(K_HEIF, !captureMotion()).apply();
                            refresh();
                        }),
                row("识别引擎", tracearText(),
                        tracearEnabled() && TracearScanner.available() ? UiKit.OK : null, v -> {
                            sp.edit().putBoolean(K_TRACEAR, !tracearEnabled()).apply();
                            refresh();
                        }),
                row("陀螺仪补偿", gyroPredict() ? "开启（扫视时四角更跟手）" : "关闭",
                        gyroPredict() ? UiKit.OK : null, v -> {
                            sp.edit().putBoolean(K_PREDICT, !gyroPredict()).apply();
                            refresh();
                        }),
                row("补偿强度", predSpan() + " ms", null, v -> {
                            int next = predSpan() >= 100 ? 0 : predSpan() + 20;
                            sp.edit().putInt(K_PRED_SPAN, next).apply();
                            refresh();
                        }),
                row("显示追踪框", borderText(), borderMode() == BORDER_OFF ? null : UiKit.OK, v -> {
                    // 三态循环：已关闭 → 已开启 → 仅追踪框 → 已关闭
                    int next = (borderMode() + 1) % 3;
                    sp.edit().putInt(K_BORDER_MODE, next).apply();
                    refresh();
                }),
        });

        // ---- 关于 ----
        addSection("关于", new View[]{
                row("版本", versionName(), null, null),
                row("模式", ModeKit.themeModeLabel(this), null, v -> {
                    ModeKit.setThemeMode(this, ModeKit.nextThemeMode(this));
                    recreate();
                }),
                row("检查更新", "GitHub / 自建服务端", null, v -> checkUpdate()),
                row("TraceAR 自检", TracearScanner.available() ? "编译 + 合成帧 → 检查 JNI" : "native 库未加载",
                        null, v -> runTracearSelfTest()),
                row("错误日志", "崩溃与运行轨迹", null, v -> crashDialog()),
        });
    }

    private void addSection(String title, View[] rows) {
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(ModeKit.sub(this));
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setPadding(dp(6), dp(16), dp(6), dp(8));
        content.addView(t);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(ModeKit.cardBg(this, 16));
        for (int i = 0; i < rows.length; i++) {
            if (i > 0) card.addView(divider());
            card.addView(rows[i]);
        }
        content.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(ModeKit.line(this));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.7f)));
        lp.leftMargin = dp(16);
        v.setLayoutParams(lp);
        return v;
    }

    private LinearLayout row(String title, String value, Integer valueColor, View.OnClickListener click) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(15), dp(16), dp(15));
        TypedValue tv = new TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
            r.setBackgroundResource(tv.resourceId);
        }

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        t.setTextColor(ModeKit.text(this));
        r.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView v = new TextView(this);
        v.setText(value == null ? "" : value);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        v.setTextColor(valueColor == null ? ModeKit.sub(this) : valueColor);
        v.setGravity(Gravity.END);
        v.setMaxLines(2);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vlp.leftMargin = dp(12);
        r.addView(v, vlp);

        if (click != null) r.setOnClickListener(click);
        return r;
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        super.onDestroy();
    }

    // ======================= 设置项 =======================

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "0.6.0";
        }
    }

    private boolean captureMotion() {
        return sp.getBoolean(K_HEIF, false);
    }

    private int predSpan() {
        return sp.getInt(K_PRED_SPAN, 40);
    }

    private int borderMode() {
        if (sp.contains(K_BORDER_MODE)) return sp.getInt(K_BORDER_MODE, BORDER_OFF);
        // 老版本只有布尔开关：迁移过来，别让用户重设一次
        return sp.getBoolean(K_BORDER_VIDEO, false) ? BORDER_ON : BORDER_OFF;
    }

    private String borderText() {
        switch (borderMode()) {
            case BORDER_ON:
                return "已开启";
            case BORDER_ONLY:
                return "仅追踪框";
            default:
                return "已关闭";
        }
    }

    private boolean gyroPredict() {
        return sp.getBoolean(K_PREDICT, true);
    }

    private boolean tracearEnabled() {
        return sp.getBoolean(K_TRACEAR, true);
    }

    private String tracearText() {
        if (!TracearScanner.available()) return "不可用（回退 OpenCV）";
        return tracearEnabled() ? "TraceAR · Rust（实验）" : "OpenCV（原）";
    }

    private int versionCode() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
        } catch (Throwable t) {
            return 0;
        }
    }

    // ======================= 登录 =======================

    private void loginDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        final EditText host = Dialogs.input(this, "服务器地址，如 http://192.168.1.10:8090",
                backend == null ? "" : backend.base(), false);
        final EditText user = Dialogs.input(this, "用户名",
                backend == null ? "" : backend.user(), false);
        final EditText pass = Dialogs.input(this, "密码", "", true);
        box.addView(host);
        box.addView(user);
        box.addView(pass);

        Dialogs.content(this, "登录后端", box, "登录", "取消", d -> {
            final String b = host.getText().toString().trim();
            final String u = user.getText().toString().trim();
            final String pw = pass.getText().toString();
            if (b.isEmpty() || u.isEmpty() || pw.isEmpty()) {
                toast("请填全地址、用户名、密码");
                return;
            }
            toast("正在登录…");
            new Thread(() -> {
                final String err = backend.login(b, u, pw);
                main.post(() -> {
                if (destroyed) return;
                    if (err != null) {
                        toast(err);
                        return;
                    }
                    d.dismiss();
                    toast("已登录：" + backend.user());
                    refresh();
                    promptSyncTargets();
                });
            }, "login").start();
        });
    }

    private void crashDialog() {
        final String crash = CrashLog.read(this);
        final String trace = Trace.read(this);
        if (crash.isEmpty() && trace.isEmpty()) {
            toast("暂无日志");
            return;
        }
        final String log = (crash.isEmpty() ? "崩溃日志：无\n" : "崩溃日志：\n" + crash)
                + "\n运行轨迹：\n" + trace;
        TextView tv = new TextView(this);
        tv.setText(log);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tv.setTextColor(ModeKit.text(this));
        tv.setTextIsSelectable(true);
        int pad = dp(12);
        tv.setPadding(pad, pad, pad, pad);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        Dialogs.content(this, "错误日志", sv, "清空", "关闭", d -> {
            CrashLog.clear(this);
            Trace.clear(this);
            d.dismiss();
            toast("已清空");
        });
    }

    /** 登录成功后询问是否同步云端目标库；后端为空时不打扰。 */
    private void promptSyncTargets() {
        new Thread(() -> {
            long total = 0;
            try {
                total = backend.stats().total;
            } catch (Throwable ignore) {
            }
            final long n = total;
            if (n <= 0) return;
            main.post(() -> {
                if (destroyed) return;
                if (isFinishing() || isDestroyed()) return;
                Dialogs.message(this, "同步目标库",
                        "后端有 " + n + " 个作品，是否现在同步到本地用于识别？",
                        "同步", "稍后", d -> {
                            d.dismiss();
                            syncCloudTargets();
                        });
            });
        }, "targets-prompt").start();
    }

    /** 云端最后一行：点击同步，长按清除本地目标库。 */
    private View syncRow(boolean logged) {
        View r = row("同步目标库", "下载目标库", null, v -> {
            if (!logged) {
                toast("请先登录后端账号");
                loginDialog();
                return;
            }
            syncCloudTargets();
        });
        r.setOnLongClickListener(v -> {
            Dialogs.message(this, "清除目标库",
                    "清除本机已下载的目标图和特征缓存？云端作品不会删除，之后可重新同步。",
                    "清除", "取消", d -> {
                        d.dismiss();
                        if (store != null) store.clear();
                        toast("本地目标库已清除");
                        refresh();
                    });
            return true;
        });
        return r;
    }

    private void syncCloudTargets() {
        if (backend == null || !backend.loggedIn()) {
            toast("请先登录后端账号");
            loginDialog();
            return;
        }
        toast("正在同步云端目标库…");
        new Thread(() -> {
            // 云端相册同步下来的视频就在 files/album，一并登记，命中后可直接本地播放
            File vdir = TargetSync.albumDir(this);
            final TargetSync.Result r = TargetSync.sync(this, backend, store,
                    vdir.exists() ? vdir : null, null);
            main.post(() -> {
                if (destroyed) return;
                if (r.total == 0 && r.failed > 0) {
                    Dialogs.message(this, "同步云端目标库", "拉取失败，请检查网络或重新登录", "知道了", null, null);
                    return;
                }
                if (r.total == 0) {
                    toast("云端还没有素材，先在云端相册上传或拍摄");
                    return;
                }
                String msg;
                if (r.upToDate) msg = r.summary() + "，无需下载";
                else if (r.added > 0) msg = "已同步：" + r.summary();
                else if (r.skipped > 0 && r.failed == 0) msg = "目标库已是最新（" + r.skipped + " 个已存在）";
                else msg = "同步失败 " + r.failed + " 项";
                if (r.failed > 0 && !r.failedNames.isEmpty()) {
                    // 有失败项就用对话框列出来：toast 一会就没了，也不知道是哪张
                    StringBuilder sb = new StringBuilder(msg);
                    sb.append("\n\n没同步成功的 ").append(r.failed).append(" 张：");
                    for (String f : r.failedNames) sb.append("\n· ").append(f);
                    Dialogs.message(SettingsActivity.this, "同步云端目标库",
                            sb.toString(), "知道了", null, null);
                } else {
                    toast(msg);
                }
                refresh();
            });
        }, "sync-targets").start();
    }

    // ======================= 检查更新 =======================

    private void checkUpdate() {
        toast("正在检查更新…");
        new Thread(() -> {
            final UpdateKit.Info u = UpdateKit.check();
            main.post(() -> {
                if (destroyed) return;
                final String currentName = versionName();
                final int currentCode = versionCode();
                if (u.error != null) {
                    Dialogs.message(this, "检查更新", "检查失败：" + u.error, "知道了", null, null);
                    return;
                }
                if (!u.available) {
                    Dialogs.message(this, "检查更新",
                            "更新源还没有发布可用的 APK。\n当前版本 " + currentName, "知道了", null, null);
                    return;
                }
                if (!UpdateKit.isNewer(currentName, currentCode, u)) {
                    Dialogs.message(this, "检查更新", "已是最新版本 " + currentName, "知道了", null, null);
                    return;
                }
                // 先把安装权限要到手再下载：否则下完才发现装不上，授权后还得重下一遍
                if (needsInstallPermission()) {
                    pendingUpdate = u;
                    promptInstallPermission();
                    return;
                }
                showUpdatePrompt(u);
            });
        }, "check-update").start();
    }

    /** 弹出「发现新版本」并进入下载；权限流程走完后从这里接着往下走 */
    private void showUpdatePrompt(final UpdateKit.Info u) {
        final String currentName = versionName();
        final int currentCode = versionCode();
        StringBuilder body = new StringBuilder();
        body.append("发现新版本 ").append(u.versionName)
                .append("（当前 ").append(currentName).append("）");
        if (u.size > 0) {
            body.append("\n安装包 ").append(String.format(java.util.Locale.US,
                    "%.1f MB", u.size / 1024f / 1024f));
        }
        // 更新说明只取关键几行：整篇变更日志会把「立即更新」按钮顶出屏幕
        String notes = UpdateKit.briefNotes(u.notes);
        if (!notes.isEmpty()) body.append("\n\n").append(notes);
        boolean forced = u.minSupportedVersionCode > 0
                && currentCode < u.minSupportedVersionCode;
        if (forced) {
            body.append("\n\n当前版本已停止支持，必须更新后才能继续使用。");
            Dialogs.message(this, "检查更新", body.toString(), "立即更新", null, d -> {
                d.dismiss();
                downloadUpdate(u);
            });
            return;
        }
        Dialogs.message(this, "检查更新", body.toString(), "立即更新", "稍后", d -> {
            d.dismiss();
            downloadUpdate(u);
        });
    }

    /** Android 8+ 没有「安装未知应用」授权时安装器拉不起来，必须先去开 */
    private boolean needsInstallPermission() {
        return android.os.Build.VERSION.SDK_INT >= 26
                && !getPackageManager().canRequestPackageInstalls();
    }

    private void promptInstallPermission() {
        Dialogs.message(this, "需要授权安装应用",
                "安装更新前需要允许本应用「安装未知应用」。\n"
                        + "点「去授权」在系统页面里打开开关，返回后会自动继续更新（已经下好的包不会重下）。",
                "去授权", "稍后", d -> {
                    d.dismiss();
                    awaitingInstallPermission = true;
                    if (!openInstallPermissionPage()) {
                        awaitingInstallPermission = false;
                        pendingUpdate = null;
                        pendingInstallApk = null;
                    }
                });
    }

    private boolean openInstallPermissionPage() {
        try {
            startActivity(new Intent(
                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName())));
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "open install permission page failed", t);
            toast("打不开授权页面，请到系统设置里允许本应用安装应用");
            return false;
        }
    }

    private void downloadUpdate(final UpdateKit.Info u) {
        final File dir = new File(getCacheDir(), "update");
        if (!dir.exists() && !dir.mkdirs()) {
            toast("无法创建下载目录");
            return;
        }
        final File apk = new File(dir, "ar-portrait-" + u.versionName + ".apk");
        if (apk.exists()) apk.delete();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        final TextView info = new TextView(this);
        info.setText("0%");
        info.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        info.setTextColor(ModeKit.sub(this));
        final ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(0);
        box.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(6)));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.topMargin = dp(6);
        box.addView(info, ilp);

        final Dialog dlg = Dialogs.content(this, "正在下载更新", box, "后台下载", "取消", d -> d.dismiss());
        new Thread(() -> {
            final long n = UpdateKit.download(u.url, apk, (done, total) -> {
                if (total <= 0) return;
                final int pct = (int) Math.min(100, done * 100 / total);
                main.post(() -> {
                if (destroyed) return;
                    bar.setProgress(pct);
                    info.setText(pct + "% · " + String.format(java.util.Locale.US,
                            "%.1f / %.1f MB", done / 1024f / 1024f, total / 1024f / 1024f));
                });
            });
            main.post(() -> {
                if (destroyed) return;
                try {
                    dlg.dismiss();
                } catch (Throwable ignore) {
                }
                if (n > 0 && apk.exists() && apk.length() > 0) {
                    String want = u.sha256 == null ? "" : u.sha256.trim();
                    String got = sha256Of(apk);
                    if (!want.isEmpty() && !want.equalsIgnoreCase(got)) {
                        // Release 给了摘要就必须一致：不一致的包一律不装（防中间人换包）
                        apk.delete();
                        Log.w(TAG, "apk sha256 mismatch want=" + want + " got=" + got);
                        toast("安装包校验失败，已丢弃，请重试");
                        return;
                    }
                    if (want.isEmpty()) Log.w(TAG, "GitHub 未提供 sha256，跳过校验");
                    installApk(apk);
                } else toast("下载失败，请检查网络后重试");
            });
        }, "update-download").start();
    }

    /** 下载包的 SHA-256（小写十六进制）；失败返回 null */
    private static String sha256Of(File f) {
        InputStream in = null;
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            in = new java.io.FileInputStream(f);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format(java.util.Locale.US, "%02x", b));
            return sb.toString();
        } catch (Throwable t) {
            Log.w(TAG, "sha256 failed", t);
            return null;
        } finally {
            try {
                if (in != null) in.close();
            } catch (Throwable ignore) {
            }
        }
    }

    private void installApk(File apk) {
        // Android 8+ 没有「安装未知应用」授权时，安装器根本拉不起来：先引导用户去开。
        // 包先留着，授权回来后直接安装，不用重新下载。
        if (needsInstallPermission()) {
            pendingInstallApk = apk;
            awaitingInstallPermission = true;
            toast("请先允许本应用安装未知来源应用");
            if (!openInstallPermissionPage()) {
                awaitingInstallPermission = false;
                pendingInstallApk = null;
            }
            return;
        }
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", apk);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable t) {
            Log.w(TAG, "install failed", t);
            toast("无法启动安装器：" + t.getMessage());
        }
    }

    // ======================= 工具 =======================

    private int dp(float v) {
        return Math.round(UiKit.dp(this, v));
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private void runTracearSelfTest() {
        if (!TracearScanner.available()) {
            toast("libtracear.so 未加载（检查 APK 的 lib/ 目录）");
            return;
        }
        toast("TraceAR 自检运行中…");
        new Thread(() -> {
            final String r = TracearSelfTest.run();
            Log.i(TAG, "tracear selftest:\n" + r);
            main.post(() -> {
                if (destroyed || isFinishing()) return;
                new AlertDialog.Builder(this)
                        .setTitle("TraceAR 自检")
                        .setMessage(r)
                        .setPositiveButton("好", null)
                        .show();
            });
        }, "tracear-selftest").start();
    }
}
