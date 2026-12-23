package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.tangbao.speaker.data.PhotoStore;
import com.tangbao.speaker.ui.kit.IconDraw;
import com.tangbao.speaker.ui.kit.SettingsPage;
import com.tangbao.speaker.ui.kit.SettingsRow;
import com.tangbao.speaker.ui.kit.SettingsSection;
import com.tangbao.speaker.ui.kit.Theme;
import com.tangbao.speaker.ui.kit.Toast2;
import com.tangbao.speaker.ui.kit.Ui;
import com.tangbao.speaker.util.Perms;

import java.io.File;
import java.io.FileFilter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 自绘文件夹浏览器（minSdk 19 没有 SAF）：从 /storage/emulated/0 起步，
 * 只列子目录并显示图片数量，面包屑点一下回上级，底部按钮把绝对路径回传给相册设置。
 */
public class FolderPickerActivity extends Activity {

    private static final int REQ_IMAGES = 1301;

    private SettingsPage page;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    private TextView crumb;
    private LinearLayout listBox;
    private File base;
    private File cur;
    private int loadSeq;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        page = new SettingsPage(this, "选择文件夹");
        setContentView(page);

        base = resolveBase();
        cur = base;

        crumb = Ui.text(this, "", Theme.T_SUB, Theme.ACCENT, Theme.medium());
        crumb.setMaxLines(1);
        crumb.setEllipsize(android.text.TextUtils.TruncateAt.START);
        crumb.setGravity(Gravity.CENTER_VERTICAL);
        crumb.setPadding(Ui.dp(6), Ui.dp(14), Ui.dp(6), Ui.dp(14));
        Ui.clickable(crumb, new Runnable() {
            @Override
            public void run() {
                up();
            }
        });
        page.custom(crumb);

        listBox = Ui.column(this);
        page.custom(listBox);

        page.primaryButton("使用此文件夹", new Runnable() {
            @Override
            public void run() {
                useCurrent();
            }
        });
        page.note("只列出子文件夹，标「N 张图片」的目录会高亮；点顶部路径可回上一级。");
        page.note("图片只在本机扫描，不会上传。");

        updateCrumb();
        if (!Perms.hasImages(this)) {
            Perms.ensure(this, REQ_IMAGES, "images");
        }
        render();
    }

    @Override
    protected void onDestroy() {
        bg.shutdownNow();
        super.onDestroy();
    }

    /** 起始根目录：/storage/emulated/0 → /sdcard → Environment 外部目录。 */
    private File resolveBase() {
        File a = new File("/storage/emulated/0");
        if (a.isDirectory()) {
            return a;
        }
        File b = new File("/sdcard");
        if (b.isDirectory()) {
            return b;
        }
        File c = Environment.getExternalStorageDirectory();
        if (c != null && c.isDirectory()) {
            return c;
        }
        return new File("/");
    }

    private void up() {
        if (cur == null) {
            return;
        }
        if (cur.getAbsolutePath().equals(base.getAbsolutePath())) {
            Toast2.show(this, "已经在起始目录了");
            return;
        }
        File p = cur.getParentFile();
        if (p == null) {
            Toast2.show(this, "已经到顶了");
            return;
        }
        go(p);
    }

    private void go(File dir) {
        if (dir == null) {
            return;
        }
        cur = dir;
        updateCrumb();
        page.scroller().scrollTo(0, 0);
        render();
    }

    private void updateCrumb() {
        String path = cur == null ? base.getAbsolutePath() : cur.getAbsolutePath();
        boolean atRoot = cur != null && cur.getAbsolutePath().equals(base.getAbsolutePath());
        crumb.setText((atRoot ? "当前：" : "↑ 上一级：") + path);
    }

    private void useCurrent() {
        if (cur == null) {
            Toast2.show(this, "还没有进入任何文件夹");
            return;
        }
        Intent out = new Intent();
        out.putExtra("path", cur.getAbsolutePath());
        setResult(RESULT_OK, out);
        finish();
    }

    // ---------------------------------------------------------------- 列表

    private void render() {
        if (listBox == null || cur == null) {
            return;
        }
        final int seq = ++loadSeq;
        listBox.removeAllViews();
        SettingsSection loading = new SettingsSection(this);
        loading.row(IconDraw.FOLDER, "正在读取…", cur.getAbsolutePath(), false);
        listBox.addView(loading, boxLp());

        final File dir = cur;
        bg.execute(new Runnable() {
            @Override
            public void run() {
                List<String[]> rows = new ArrayList<>();   // {name, path, count}
                boolean blocked = false;
                File[] subs = null;
                if (Perms.hasImages(FolderPickerActivity.this) || dir.canRead()) {
                    subs = dir.listFiles(new FileFilter() {
                        @Override
                        public boolean accept(File f) {
                            String n = f.getName();
                            return f.isDirectory() && !n.startsWith(".");
                        }
                    });
                }
                if (subs == null) {
                    blocked = true;
                } else {
                    List<File> dirs = new ArrayList<>();
                    Collections.addAll(dirs, subs);
                    Collections.sort(dirs, new Comparator<File>() {
                        @Override
                        public int compare(File a, File b) {
                            return a.getName().compareToIgnoreCase(b.getName());
                        }
                    });
                    for (File f : dirs) {
                        int count = PhotoStore.list(FolderPickerActivity.this,
                                f.getAbsolutePath()).size();
                        rows.add(new String[]{f.getName(), f.getAbsolutePath(), String.valueOf(count)});
                    }
                }
                final List<String[]> frows = rows;
                final boolean fblocked = blocked;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (seq != loadSeq) {
                            return;
                        }
                        showRows(frows, fblocked);
                    }
                });
            }
        });
    }

    private void showRows(List<String[]> rows, boolean blocked) {
        if (listBox == null) {
            return;
        }
        listBox.removeAllViews();

        if (blocked) {
            SettingsSection sec = new SettingsSection(this);
            sec.row(IconDraw.INFO, "无法读取这个文件夹", "可能缺少存储/相册权限", false);
            listBox.addView(sec, boxLp());
            TextView grant = Ui.text(this, "授予读取权限", Theme.T_BODY, Theme.TEXT, Theme.medium());
            grant.setGravity(Gravity.CENTER);
            grant.setPadding(0, Ui.dp(14), 0, Ui.dp(14));
            Ui.pressable(grant, 14, Theme.CONTROL_BG, Theme.CARD_PRESS);
            Ui.clickable(grant, new Runnable() {
                @Override
                public void run() {
                    Perms.ensure(FolderPickerActivity.this, REQ_IMAGES, "images");
                }
            });
            LinearLayout.LayoutParams lp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.topMargin = Ui.dp(10);
            listBox.addView(grant, lp);
            return;
        }

        SettingsSection sec = new SettingsSection(this);
        if (rows.isEmpty()) {
            sec.row(IconDraw.FOLDER, "没有子文件夹", "选当前这一层也可以，点底部「使用此文件夹」", false);
        } else {
            for (String[] r : rows) {
                final String path = r[1];
                int count = 0;
                try {
                    count = Integer.parseInt(r[2]);
                } catch (Exception ignored) {
                }
                SettingsRow row = sec.row(IconDraw.FOLDER, r[0],
                        count > 0 ? count + " 张图片" : "无图片", true);
                row.iconColor(count > 0 ? Theme.ACCENT : Theme.TEXT_FAINT);
                Ui.clickable(row, new Runnable() {
                    @Override
                    public void run() {
                        go(new File(path));
                    }
                });
            }
        }
        listBox.addView(sec, boxLp());
    }

    private LinearLayout.LayoutParams boxLp() {
        LinearLayout.LayoutParams lp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(4);
        return lp;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_IMAGES) {
            render();
        }
    }

    @Override
    public void onBackPressed() {
        if (cur != null) {
            File p = cur.getParentFile();
            boolean atRoot = cur.getAbsolutePath().equals(base.getAbsolutePath());
            if (p != null && !atRoot) {
                go(p);
                return;
            }
        }
        super.onBackPressed();
    }
}
