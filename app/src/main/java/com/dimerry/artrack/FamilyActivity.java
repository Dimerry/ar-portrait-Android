package com.dimerry.artrack;

import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 家庭：管理员建家庭、管成员、管家庭相册；成员可浏览家庭成员与家庭相册。
 * 删除家庭 / 移出成员只影响家庭集合，不动任何人的个人照片。
 */
public class FamilyActivity extends ComponentActivity {

    private static final String TAG = "Family";
    private static final int COLS = 3;

    private Backend backend;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    /** 家庭成员缩略图缓存：限量 + 采样，避免浏览别人相册时内存持续增长 */
    private static final int THUMB_CACHE_KB = 8 * 1024;
    private final LruCache<String, Bitmap> thumbs = new LruCache<String, Bitmap>(THUMB_CACHE_KB) {
        @Override
        protected int sizeOf(String k, Bitmap b) {
            return Math.max(1, b.getByteCount() / 1024);
        }
    };

    private FrameLayout host;
    private LinearLayout body;          // 当前页面的滚动内容容器
    private boolean admin;
    private int cell;

    private final List<Backend.Family> families = new ArrayList<>();
    private Backend.Family current;

    private final Set<String> picked = new LinkedHashSet<>();
    private List<Backend.FamilyPhoto> pickPhotos = new ArrayList<>();
    private String pickOwnerId = "";
    private String pickOwnerName = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ModeKit.applyBars(this);
        backend = new Backend(this);
        int w = getResources().getDisplayMetrics().widthPixels;
        cell = (w - dp(16) - dp(COLS * 3)) / COLS;
        host = new FrameLayout(this);
        setContentView(host);
        if (!backend.loggedIn()) {
            toast("请先在设置里登录后端");
            finish();
            return;
        }
        admin = backend.isAdmin();
        renderList();
        reload();
    }

    // ---------------- 数据 ----------------

    private void reload() {
        pool.execute(() -> {
            try {
                Backend.Me me = backend.me();
                List<Backend.Family> list = backend.families();
                main.post(() -> {
                    admin = me.isAdmin();
                    families.clear();
                    families.addAll(list);
                    if (current != null) {
                        for (Backend.Family f : families) {
                            if (f.id.equals(current.id)) current = f;
                        }
                    }
                    renderList();
                });
            } catch (Throwable t) {
                main.post(() -> toast(msgOf(t)));
            }
        });
    }

    private void reloadDetail(final String familyId) {
        pool.execute(() -> {
            try {
                final Backend.Family f = backend.familyDetail(familyId);
                main.post(() -> {
                    current = f;
                    renderDetail();
                });
            } catch (Throwable t) {
                main.post(() -> toast(msgOf(t)));
            }
        });
    }

    // ---------------- 页面：家庭列表 ----------------

    private void renderList() {
        LinearLayout root = pageShell("家庭", admin ? "新建" : null, admin ? this::promptCreate : null);
        if (families.isEmpty()) {
            body.addView(emptyHint("还没有家庭\n管理员可点右上角「新建」，把家人拉进来共享照片"));
        } else {
            for (Backend.Family f : families) body.addView(familyCard(f));
        }
        show(root);
    }

    private View familyCard(final Backend.Family f) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.setBackground(ModeKit.cardBg(this, 18));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        card.setLayoutParams(lp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView name = new TextView(this);
        name.setText(f.name);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        name.setTextColor(ModeKit.text(this));
        name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        name.setSingleLine(true);
        row.addView(name, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f);
        arrow.setTextColor(ModeKit.sub(this));
        row.addView(arrow);
        card.addView(row);

        TextView meta = new TextView(this);
        meta.setText(f.memberCount + " 位成员 · " + f.photoCount + " 张家庭照片");
        meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        meta.setTextColor(ModeKit.sub(this));
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = dp(6);
        card.addView(meta, mlp);

        if (!f.members.isEmpty()) {
            TextView names = new TextView(this);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < f.members.size() && i < 5; i++) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(f.members.get(i).name());
            }
            if (f.members.size() > 5) sb.append(" 等");
            names.setText(sb.toString());
            names.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            names.setTextColor(ModeKit.accent(this));
            names.setSingleLine(true);
            LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            nlp.topMargin = dp(5);
            card.addView(names, nlp);
        }

        card.setOnClickListener(v -> reloadDetail(f.id));
        if (admin) {
            card.setOnLongClickListener(v -> {
                showFamilyMenu(f);
                return true;
            });
        }
        return card;
    }

    private void showFamilyMenu(final Backend.Family f) {
        Dialogs.items(this, f.name, null, new String[]{"改名", "删除家庭"}, (d, which) -> {
            d.dismiss();
            if (which == 0) promptRename(f);
            else confirmDeleteFamily(f);
        });
    }

    private void promptCreate() {
        EditText name = Dialogs.input(this, "家庭名称，最多 24 字", "", false);
        Dialogs.content(this, "新建家庭", name, "创建", "取消", d -> {
            d.dismiss();
            final String n = name.getText().toString().trim();
            if (n.isEmpty()) {
                toast("请填写家庭名称");
                return;
            }
            pool.execute(() -> {
                String err = backend.createFamily(n);
                main.post(() -> {
                    toast(err == null ? "家庭已创建" : err);
                    if (err == null) reload();
                });
            });
        });
    }

    private void promptRename(final Backend.Family f) {
        EditText name = Dialogs.input(this, "家庭名称，最多 24 字", f.name, false);
        Dialogs.content(this, "家庭改名", name, "保存", "取消", d -> {
            d.dismiss();
            final String n = name.getText().toString().trim();
            if (n.isEmpty()) {
                toast("请填写家庭名称");
                return;
            }
            pool.execute(() -> {
                String err = backend.renameFamily(f.id, n);
                main.post(() -> {
                    toast(err == null ? "已改名" : err);
                    if (err == null) {
                        if (current != null && current.id.equals(f.id)) reloadDetail(f.id);
                        else reload();
                    }
                });
            });
        });
    }

    private void confirmDeleteFamily(final Backend.Family f) {
        Dialogs.message(this, "删除家庭",
                "将删除「" + f.name + "」这个家庭及其家庭相册。\n\n"
                        + "成员账号与每个人的个人照片都不受影响，仍保留在各自图库中。",
                "删除家庭", "取消", d -> {
                    d.dismiss();
                    pool.execute(() -> {
                        String err = backend.deleteFamily(f.id);
                        main.post(() -> {
                            toast(err == null ? "家庭已删除" : err);
                            if (err == null) {
                                current = null;
                                reload();
                            }
                        });
                    });
                });
    }

    // ---------------- 页面：家庭详情 ----------------

    private void renderDetail() {
        if (current == null) {
            renderList();
            return;
        }
        final Backend.Family f = current;
        LinearLayout root = pageShell(f.name, admin ? "管理" : null,
                admin ? () -> showDetailMenu(f) : null);
        root.setOnClickListener(null);

        body.addView(sectionTitle("成员 " + f.members.size(), admin ? "添加成员" : null,
                admin ? () -> pickAccount(f) : null));

        for (Backend.FamilyMember m : f.members) body.addView(memberRow(f, m));

        body.addView(sectionTitle("家庭相册 " + f.album.size(), admin ? "添加照片" : null,
                admin ? () -> openPicker(f) : null));

        if (f.album.isEmpty()) {
            body.addView(emptyHint(admin
                    ? "家庭相册还是空的\n点「添加照片」从成员照片里挑"
                    : "家庭相册还是空的"));
        } else {
            body.addView(albumGrid(f.album));
        }
        show(root);
    }

    private void showDetailMenu(final Backend.Family f) {
        Dialogs.items(this, f.name, null,
                new String[]{"家庭改名", "清空家庭相册", "删除家庭"}, (d, which) -> {
                    d.dismiss();
                    if (which == 0) promptRename(f);
                    else if (which == 1) confirmClearAlbum(f);
                    else confirmDeleteFamily(f);
                });
    }

    private View memberRow(final Backend.Family f, final Backend.FamilyMember m) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(10), dp(14), dp(10));
        row.setBackground(ModeKit.cardBg(this, 16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        row.setLayoutParams(lp);

        TextView avatar = new TextView(this);
        String initial = m.name().isEmpty() ? "?" : m.name().substring(0, 1);
        avatar.setText(initial);
        avatar.setGravity(Gravity.CENTER);
        avatar.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        avatar.setTextColor(Color.WHITE);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(ModeKit.accent(this));
        avatar.setBackground(circle);
        row.addView(avatar, new LinearLayout.LayoutParams(dp(36), dp(36)));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.leftMargin = dp(12);
        row.addView(col, clp);

        TextView n = new TextView(this);
        n.setText(m.name() + ("admin".equals(m.role) ? " · 管理员" : ""));
        n.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        n.setTextColor(ModeKit.text(this));
        col.addView(n);

        TextView c = new TextView(this);
        c.setText(roleLabel(m.role) + (m.id.equals(backend.userId()) ? " · 我" : ""));
        c.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        c.setTextColor(ModeKit.sub(this));
        col.addView(c);

        row.setOnClickListener(v -> showMemberMenu(f, m));
        return row;
    }

    private void showMemberMenu(final Backend.Family f, final Backend.FamilyMember m) {
        final boolean self = m.id.equals(backend.userId());
        String[] acts = admin
                ? (self ? new String[]{"查看 TA 的照片"} : new String[]{"查看 TA 的照片", "移出家庭"})
                : new String[]{"查看 TA 的照片"};
        Dialogs.items(this, m.name(), null, acts, (d, which) -> {
            d.dismiss();
            if (which == 0) openPickerFor(f, m);
            else if (which == 1) confirmRemoveMember(f, m);
        });
    }

    private void confirmRemoveMember(final Backend.Family f, final Backend.FamilyMember m) {
        Dialogs.message(this, "移出家庭",
                "将「" + m.name() + "」移出「" + f.name + "」。\n\n"
                        + "TA 的个人照片不会被删除，只是不再出现在这个家庭里。",
                "移出", "取消", d -> {
                    d.dismiss();
                    pool.execute(() -> {
                        String err = backend.removeMember(f.id, m.id);
                        main.post(() -> {
                            toast(err == null ? "已移出家庭" : err);
                            if (err == null) reloadDetail(f.id);
                        });
                    });
                });
    }

    private void confirmClearAlbum(final Backend.Family f) {
        Dialogs.message(this, "清空家庭相册",
                "将把「" + f.name + "」的家庭相册清空。照片本体仍在各成员自己的图库里，不会被删除。",
                "清空", "取消", d -> {
                    d.dismiss();
                    pool.execute(() -> {
                        String err = backend.clearAlbum(f.id);
                        main.post(() -> {
                            toast(err == null ? "家庭相册已清空" : err);
                            if (err == null) reloadDetail(f.id);
                        });
                    });
                });
    }

    private void pickAccount(final Backend.Family f) {
        pool.execute(() -> {
            try {
                final List<Backend.Account> all = backend.accounts();
                main.post(() -> {
                    List<Backend.Account> candidates = new ArrayList<>();
                    for (Backend.Account a : all) {
                        boolean exists = false;
                        for (Backend.FamilyMember m : f.members) {
                            if (m.id.equals(a.id)) {
                                exists = true;
                                break;
                            }
                        }
                        if (!exists) candidates.add(a);
                    }
                    if (candidates.isEmpty()) {
                        toast("没有可添加的账号");
                        return;
                    }
                    final List<Backend.Account> list = candidates;
                    String[] labels = new String[list.size()];
                    for (int i = 0; i < list.size(); i++) {
                        Backend.Account a = list.get(i);
                        labels[i] = a.name() + "（" + a.username + "）· " + roleLabel(a.role);
                    }
                    Dialogs.items(FamilyActivity.this, "添加成员", null, labels, (d, which) -> {
                        d.dismiss();
                        if (which < 0 || which >= list.size()) return;
                        final Backend.Account a = list.get(which);
                        pool.execute(() -> {
                            String err = backend.addMember(f.id, a.username);
                            main.post(() -> {
                                toast(err == null ? "已加入家庭" : err);
                                if (err == null) reloadDetail(f.id);
                            });
                        });
                    });
                });
            } catch (Throwable t) {
                main.post(() -> toast(msgOf(t)));
            }
        });
    }

    // ---------------- 家庭相册网格 ----------------

    private View albumGrid(final List<Backend.FamilyPhoto> photos) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);

        LinearLayout rowView = null;
        for (int i = 0; i < photos.size(); i++) {
            if (i % COLS == 0) {
                rowView = new LinearLayout(this);
                rowView.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.bottomMargin = dp(3);
                wrap.addView(rowView, rlp);
            }
            final Backend.FamilyPhoto p = photos.get(i);
            final boolean albumMode = true;
            rowView.addView(photoCell(p, false, albumMode));
        }
        return wrap;
    }

    private View photoCell(final Backend.FamilyPhoto p, final boolean selectable, boolean albumMode) {
        FrameLayout box = new FrameLayout(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(cell, cell);
        lp.rightMargin = dp(3);
        box.setLayoutParams(lp);

        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setBackgroundColor(Color.parseColor("#1A1D23"));
        box.addView(iv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        loadThumb(p.imageName, iv);

        if (selectable) {
            final TextView mark = new TextView(this);
            mark.setGravity(Gravity.CENTER);
            mark.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            mark.setTextColor(Color.WHITE);
            GradientDrawable md = new GradientDrawable();
            md.setShape(GradientDrawable.OVAL);
            md.setColor(ModeKit.accent(this));
            md.setStroke(dp(2), Color.WHITE);
            mark.setBackground(md);
            FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(dp(22), dp(22));
            mlp.gravity = Gravity.TOP | Gravity.END;
            mlp.topMargin = dp(4);
            mlp.rightMargin = dp(4);
            box.addView(mark, mlp);
            final boolean[] on = {picked.contains(p.id)};
            mark.setVisibility(on[0] ? View.VISIBLE : View.GONE);
            mark.setText(on[0] ? String.valueOf(indexInPicked(p.id) + 1) : "");
        } else if (p.ownerName != null && !p.ownerName.isEmpty()) {
            TextView owner = new TextView(this);
            owner.setText(p.ownerName);
            owner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            owner.setTextColor(Color.WHITE);
            owner.setShadowLayer(3f, 0f, 1f, 0xCC000000);
            FrameLayout.LayoutParams olp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            olp.gravity = Gravity.BOTTOM | Gravity.START;
            olp.leftMargin = dp(4);
            olp.bottomMargin = dp(3);
            box.addView(owner, olp);
        }

        box.setOnClickListener(v -> {
            if (selectable) {
                togglePick(p, (ViewGroup) v);
            } else {
                viewPhoto(p);
            }
        });
        if (!selectable && admin) {
            box.setOnLongClickListener(v -> {
                Dialogs.items(this, "家庭相册", null, new String[]{"查看大图", "移出家庭相册"},
                        (d, which) -> {
                            d.dismiss();
                            if (which == 0) viewPhoto(p);
                            else confirmRemoveFromAlbum(p);
                        });
                return true;
            });
        }
        return box;
    }

    private void confirmRemoveFromAlbum(final Backend.FamilyPhoto p) {
        if (current == null) return;
        final String familyId = current.id;
        Dialogs.message(this, "移出家庭相册",
                "只从家庭相册移除这张照片，照片本体仍在主人的图库里。",
                "移出", "取消", d -> {
                    d.dismiss();
                    pool.execute(() -> {
                        String err = backend.removeFromAlbum(familyId, p.id);
                        main.post(() -> {
                            toast(err == null ? "已移出家庭相册" : err);
                            if (err == null) reloadDetail(familyId);
                        });
                    });
                });
    }

    private void viewPhoto(final Backend.FamilyPhoto p) {
        final ImageView iv = new ImageView(this);
        iv.setAdjustViewBounds(true);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setMinimumHeight(dp(220));
        Dialogs.content(this, p.title == null || p.title.isEmpty() ? "照片" : p.title, iv,
                "关闭", null, Dialog::dismiss);
        pool.execute(() -> {
            try {
                File f = new File(famDir(), "b_" + p.id + ".jpg");
                if (!f.exists() || f.length() == 0) {
                    if (backend.download("/f/" + p.imageName + "?w=1600", f) <= 0) return;
                }
                Bitmap b = ImageKit.decodeSampledOriented(f, 1600);
                b = Orient.apply(f, b);
                final Bitmap bf = b;
                if (bf != null) main.post(() -> iv.setImageBitmap(bf));
            } catch (Throwable t) {
                Log.w(TAG, "view photo failed", t);
            }
        });
    }

    // ---------------- 页面：挑选成员照片 ----------------

    private void openPicker(final Backend.Family f) {
        if (f.members.isEmpty()) {
            toast("先给家庭添加成员");
            return;
        }
        String[] labels = new String[f.members.size()];
        for (int i = 0; i < f.members.size(); i++) {
            Backend.FamilyMember m = f.members.get(i);
            labels[i] = m.name() + " · " + roleLabel(m.role);
        }
        Dialogs.items(this, "从谁的照片里挑", null, labels, (d, which) -> {
            d.dismiss();
            if (which < 0 || which >= f.members.size()) return;
            openPickerFor(f, f.members.get(which));
        });
    }

    private void openPickerFor(final Backend.Family f, final Backend.FamilyMember m) {
        pickOwnerId = m.id;
        pickOwnerName = m.name();
        picked.clear();
        pool.execute(() -> {
            try {
                final List<Backend.FamilyPhoto> photos = backend.memberPhotos(f.id, m.id);
                main.post(() -> {
                    pickPhotos = photos;
                    renderPicker(f, photos);
                });
            } catch (Throwable t) {
                main.post(() -> toast(msgOf(t)));
            }
        });
    }

    private void renderPicker(final Backend.Family f, final List<Backend.FamilyPhoto> photos) {
        LinearLayout root = pageShell(pickOwnerName + " 的照片",
                photos.isEmpty() ? null : "加入相册", photos.isEmpty() ? null : () -> addPicked(f));
        if (photos.isEmpty()) {
            body.addView(emptyHint("TA 还没有上传过照片"));
        } else {
            LinearLayout wrap = new LinearLayout(this);
            wrap.setOrientation(LinearLayout.VERTICAL);
            LinearLayout rowView = null;
            for (int i = 0; i < photos.size(); i++) {
                if (i % COLS == 0) {
                    rowView = new LinearLayout(this);
                    rowView.setOrientation(LinearLayout.HORIZONTAL);
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    rlp.bottomMargin = dp(3);
                    wrap.addView(rowView, rlp);
                }
                rowView.addView(photoCell(photos.get(i), true, false));
            }
            body.addView(wrap);
            TextView tip = new TextView(this);
            tip.setText("点选照片，再点右上角「加入相册」");
            tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            tip.setTextColor(ModeKit.sub(this));
            tip.setPadding(0, dp(10), 0, 0);
            body.addView(tip);
        }
        show(root);
    }

    private void togglePick(Backend.FamilyPhoto p, ViewGroup cellBox) {
        if (!picked.remove(p.id)) picked.add(p.id);
        // 直接按选中集合重建当前页，保证序号正确
        renderPicker(current == null ? new Backend.Family() : current, pickPhotos);
    }

    private void addPicked(final Backend.Family f) {
        if (picked.isEmpty()) {
            toast("先选几张照片");
            return;
        }
        final List<String> ids = new ArrayList<>(picked);
        toast("正在加入 " + ids.size() + " 张…");
        pool.execute(() -> {
            String firstErr = null;
            for (String id : ids) {
                String err = backend.addToAlbum(f.id, id);
                if (err != null && firstErr == null) firstErr = err;
            }
            final String err = firstErr;
            main.post(() -> {
                toast(err == null ? "已加入家庭相册" : err);
                picked.clear();
                reloadDetail(f.id);
            });
        });
    }

    private int indexInPicked(String id) {
        int k = 0;
        for (String s : picked) {
            if (s.equals(id)) return k;
            k++;
        }
        return 0;
    }

    // ---------------- 通用 UI ----------------

    /** 页面骨架：顶部栏 + 可滚动正文，返回根布局（并自动切到该页） */
    private LinearLayout pageShell(String title, String actionText, Runnable onAction) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ModeKit.bg(this));

        final LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(8), dp(8), dp(12), dp(8));

        TextView back = new TextView(this);
        back.setText("‹");
        back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f);
        back.setTextColor(ModeKit.text(this));
        back.setGravity(Gravity.CENTER);
        back.setOnClickListener(v -> goBack());
        header.addView(back, new LinearLayout.LayoutParams(dp(44), dp(44)));

        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
        tv.setTextColor(ModeKit.text(this));
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setSingleLine(true);
        header.addView(tv, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (actionText != null) {
            TextView action = new TextView(this);
            action.setText(actionText);
            action.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            action.setTextColor(ModeKit.accent(this));
            action.setPadding(dp(10), dp(6), dp(10), dp(6));
            action.setOnClickListener(v -> {
                if (onAction != null) onAction.run();
            });
            header.addView(action);
        }
        root.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(14), dp(6), dp(14), dp(24));
        sv.addView(content, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        body = content;

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            // 整页顶部让出状态栏高度，标题与「新建」不会被状态栏盖住、点不到
            v.setPadding(0, bars.top, 0, 0);
            content.setPadding(dp(14), dp(6), dp(14), bars.bottom + dp(20));
            return insets;
        });
        return root;
    }

    private void show(View root) {
        host.removeAllViews();
        host.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // 新页面刚挂上时不会自动收到 insets 派发，主动请求一次，保证顶部留白即时生效
        ViewCompat.requestApplyInsets(root);
    }

    private void goBack() {
        if (pickOwnerId != null && !pickOwnerId.isEmpty() && current != null) {
            pickOwnerId = "";
            renderDetail();
        } else if (current != null) {
            current = null;
            renderList();
        } else {
            finish();
        }
    }

    @Override
    public void onBackPressed() {
        goBack();
    }

    private View sectionTitle(String text, String actionText, final Runnable onAction) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        lp.bottomMargin = dp(8);
        row.setLayoutParams(lp);

        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        t.setTextColor(ModeKit.text(this));
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        row.addView(t, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (actionText != null) {
            TextView a = new TextView(this);
            a.setText(actionText);
            a.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            a.setTextColor(ModeKit.accent(this));
            a.setPadding(dp(8), dp(4), dp(2), dp(4));
            a.setOnClickListener(v -> {
                if (onAction != null) onAction.run();
            });
            row.addView(a);
        }
        return row;
    }

    private View emptyHint(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        t.setTextColor(ModeKit.sub(this));
        t.setGravity(Gravity.CENTER);
        t.setLineSpacing(dp(4), 1f);
        t.setPadding(dp(8), dp(44), dp(8), dp(44));
        return t;
    }

    // ---------------- 缩略图 ----------------

    private File famDir() {
        File d = new File(getCacheDir(), "family");
        if (!d.exists()) {
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        }
        return d;
    }

    private void loadThumb(final String imageName, final ImageView iv) {
        if (imageName == null || imageName.isEmpty()) return;
        Bitmap cached = thumbs.get(imageName);
        if (cached != null) {
            iv.setImageBitmap(cached);
            return;
        }
        pool.execute(() -> {
            try {
                File f = new File(famDir(), "t_" + imageName);
                if (!f.exists() || f.length() == 0) {
                    if (backend.download("/f/" + imageName + "?w=360", f) <= 0) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                        return;
                    }
                }
                final Bitmap b = ImageKit.decodeSampledOriented(f, 360);
                if (b == null) return;
                main.post(() -> {
                    thumbs.put(imageName, b);
                    iv.setImageBitmap(b);
                });
            } catch (Throwable t) {
                Log.w(TAG, "thumb failed " + imageName, t);
            }
        });
    }

    // ---------------- 工具 ----------------

    private static String msgOf(Throwable t) {
        String m = t.getMessage();
        return m == null || m.isEmpty() ? ("操作失败：" + t.getClass().getSimpleName()) : m;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }

    /** 家庭角色中文名 */
    private static String roleLabel(String role) {
        String r = role == null ? "" : role.toLowerCase();
        switch (r) {
            case "owner": return "创建者";
            case "editor": return "可编辑";
            case "viewer": return "可查看";
            case "admin": return "管理员";
            default: return r.isEmpty() ? "成员" : role;
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        pool.shutdownNow();
    }

}
