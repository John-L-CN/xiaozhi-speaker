package com.xiaozhi.speaker.ui.settings;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.xiaozhi.speaker.data.PhotoStore;
import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.ui.kit.IOSSlider;
import com.xiaozhi.speaker.ui.kit.IOSSwitch;
import com.xiaozhi.speaker.ui.kit.IconDraw;
import com.xiaozhi.speaker.ui.kit.SegmentedControl;
import com.xiaozhi.speaker.ui.kit.SettingsPage;
import com.xiaozhi.speaker.ui.kit.SettingsRow;
import com.xiaozhi.speaker.ui.kit.SettingsSection;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Toast2;
import com.xiaozhi.speaker.ui.kit.Ui;
import com.xiaozhi.speaker.util.Perms;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 背景壁纸设置：支持动态 HTML 网页（默认梵高《星月夜》）、视频循环、本地相册轮播与纯色背景。
 */
public class AlbumSettingsActivity extends Activity {

    private static final int REQ_FOLDER = 1201;
    private static final int REQ_IMAGES = 1202;
    private static final int REQ_PICK_HTML = 1203;
    private static final int REQ_PICK_VIDEO = 1204;
    private static final long MAX_HTML_BYTES = 8L * 1024L * 1024L;
    private static final long MAX_VIDEO_BYTES = 64L * 1024L * 1024L;

    private static final String[] MODES = {"html", "video", "photos", "none"};
    private static final String[] MODE_LABELS = {"HTML 网页", "视频", "相册", "纯色"};

    private SettingsPage page;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    private final Throttle intervalThrottle = new Throttle();
    private final Throttle dimThrottle = new Throttle();

    private SettingsRow htmlRow;
    private SettingsRow videoRow;
    private SettingsRow intervalRow;
    private SettingsRow dimRow;
    private SettingsRow folderRow;
    private LinearLayout previewBox;
    private TextView folderNote;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        page = new SettingsPage(this, "背景壁纸");
        setContentView(page);

        buildModeSection();
        buildHtmlSection();
        buildVideoSection();
        buildAlbumSection();
        buildPreviewSection();

        page.note("默认内置梵高《星月夜》动态 3D 景深网页，自动按屏幕比例适配。");
        page.note("本地导入的 HTML 或视频会复制到应用私有目录，重启设备仍可正常显示。");
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshSourceLabels();
        loadPreview();
    }

    @Override
    protected void onDestroy() {
        intervalThrottle.stop();
        dimThrottle.stop();
        bg.shutdownNow();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 模式与遮罩

    private void buildModeSection() {
        SettingsSection sec = page.section("显示模式");

        sec.switchRow(IconDraw.PHOTO, "启用背景壁纸", "关闭后首页使用纯黑/浅灰简洁背景",
                Prefs.getBool(this, "album.enabled", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(AlbumSettingsActivity.this, "album.enabled", checked);
                    }
                });

        String cur = Prefs.getString(this, "album.mode", "html");
        int sel = 0;
        for (int i = 0; i < MODES.length; i++) {
            if (MODES[i].equals(cur)) {
                sel = i;
                break;
            }
        }
        sec.segmentRow(IconDraw.WAVE, "壁纸类型", MODE_LABELS, sel, new SegmentedControl.OnSelect() {
            @Override
            public void onSelect(int index) {
                String m = MODES[index];
                if ("none".equals(m)) {
                    Prefs.patch(AlbumSettingsActivity.this, "{\"album\":{\"mode\":\"none\"}}");
                } else {
                    Prefs.patch(AlbumSettingsActivity.this,
                            "{\"album\":{\"enabled\":true,\"mode\":\"" + m + "\"}}");
                }
            }
        });

        float dim = Prefs.getFloat(this, "album.dim", 0.22f);
        dim = Math.max(0f, Math.min(0.8f, dim));
        dimRow = sec.sliderRow(IconDraw.MOON, "暗化程度", dim / 0.8f,
                new IOSSlider.OnValueChange() {
                    @Override
                    public void onChanged(float value, boolean fromUser) {
                        final float v = value * 0.8f;
                        dimRow.subtitle(Math.round(v * 100) + "% 遮罩");
                        dimThrottle.submit(new Runnable() {
                            @Override
                            public void run() {
                                Prefs.patch(AlbumSettingsActivity.this, "{\"album\":{\"dim\":"
                                        + String.format(Locale.US, "%.3f", v) + "}}");
                            }
                        });
                    }
                });
        dimRow.subtitle(Math.round(dim * 100) + "% 遮罩");
    }

    // ---------------------------------------------------------------- HTML 动态网页壁纸

    private void buildHtmlSection() {
        SettingsSection sec = page.section("HTML 动态网页背景");

        htmlRow = sec.valueRow(IconDraw.CLOUD, "当前 HTML", htmlLabel(), new Runnable() {
            @Override
            public void run() {
                showSourceDialog(true);
            }
        });

        SettingsRow pickHtml = sec.row(IconDraw.FOLDER, "导入本地 .html 文件",
                "从设备存储挑选动态网页并自动等比适配", true);
        Ui.clickable(pickHtml, new Runnable() {
            @Override
            public void run() {
                openPicker("*/*", REQ_PICK_HTML);
            }
        });

        SettingsRow restoreRow = sec.row(IconDraw.WEATHER_SUN, "恢复默认《星月夜》",
                "切换回内置梵高《星月夜》3D 动态星空", false);
        Ui.clickable(restoreRow, new Runnable() {
            @Override
            public void run() {
                Prefs.patch(AlbumSettingsActivity.this,
                        "{\"album\":{\"enabled\":true,\"mode\":\"html\",\"htmlSource\":\"builtin://starry_night\"}}");
                refreshSourceLabels();
                Toast2.show(AlbumSettingsActivity.this, "已切换为默认《星月夜》HTML 背景");
            }
        });
    }

    // ---------------------------------------------------------------- 视频背景

    private void buildVideoSection() {
        SettingsSection sec = page.section("视频壁纸（静音循环）");

        videoRow = sec.valueRow(IconDraw.INFO, "当前视频源", videoLabel(), new Runnable() {
            @Override
            public void run() {
                showSourceDialog(false);
            }
        });

        SettingsRow pickVideo = sec.row(IconDraw.FOLDER, "从设备选择视频",
                "支持 MP4 / WebM，自动等比裁剪铺满屏幕", true);
        Ui.clickable(pickVideo, new Runnable() {
            @Override
            public void run() {
                openPicker("video/*", REQ_PICK_VIDEO);
            }
        });
    }

    // ---------------------------------------------------------------- 本地相册轮播

    private void buildAlbumSection() {
        SettingsSection sec = page.section("本地相册轮播");

        folderRow = sec.valueRow(IconDraw.FOLDER, "照片文件夹", folderLabel(), new Runnable() {
            @Override
            public void run() {
                if (!Perms.hasImages(AlbumSettingsActivity.this)) {
                    Perms.ensure(AlbumSettingsActivity.this, REQ_IMAGES, "images");
                }
                try {
                    startActivityForResult(new Intent(AlbumSettingsActivity.this,
                            FolderPickerActivity.class), REQ_FOLDER);
                } catch (android.content.ActivityNotFoundException e) {
                    Toast2.show(AlbumSettingsActivity.this,
                            "文件夹选择页没有在 AndroidManifest 里注册");
                }
            }
        });

        int iv = Prefs.getInt(this, "album.intervalSec", 20);
        iv = Math.max(5, Math.min(120, iv));
        intervalRow = sec.sliderRow(IconDraw.CLOCK, "切换间隔", (iv - 5) / 115f,
                new IOSSlider.OnValueChange() {
                    @Override
                    public void onChanged(float value, boolean fromUser) {
                        final int v = 5 + Math.round(value * 115f / 5f) * 5;
                        intervalRow.subtitle(v + " 秒换一张");
                        intervalThrottle.submit(new Runnable() {
                            @Override
                            public void run() {
                                Prefs.setInt(AlbumSettingsActivity.this, "album.intervalSec", v);
                            }
                        });
                    }
                });
        intervalRow.subtitle(iv + " 秒换一张");

        sec.switchRow(IconDraw.LIST, "随机播放", "关掉后按文件名顺序播",
                Prefs.getBool(this, "album.shuffle", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(AlbumSettingsActivity.this, "album.shuffle", checked);
                    }
                });

        sec.switchRow(IconDraw.WAVE, "Ken Burns 推拉", "照片缓慢放大平移，老设备卡顿可关闭",
                Prefs.getBool(this, "album.kenBurns", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(AlbumSettingsActivity.this, "album.kenBurns", checked);
                    }
                });
    }

    private void showSourceDialog(final boolean isHtml) {
        final EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        et.setSingleLine(true);
        et.setText(Prefs.getString(this, isHtml ? "album.htmlSource" : "album.videoSource",
                isHtml ? "builtin://starry_night" : ""));
        et.setHint(isHtml ? "builtin://starry_night 或 https://..." : "https://.../*.mp4 或 local://...");
        new AlertDialog.Builder(this)
                .setTitle(isHtml ? "设置 HTML / 网页地址" : "设置视频地址")
                .setView(et)
                .setPositiveButton("应用", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String val = et.getText() == null ? "" : et.getText().toString().trim();
                        if (isHtml && val.length() == 0) {
                            val = "builtin://starry_night";
                        }
                        try {
                            org.json.JSONObject alb = new org.json.JSONObject();
                            alb.put("enabled", true);
                            alb.put("mode", isHtml ? "html" : "video");
                            alb.put(isHtml ? "htmlSource" : "videoSource", val);
                            Prefs.patch(AlbumSettingsActivity.this,
                                    new org.json.JSONObject().put("album", alb).toString());
                            refreshSourceLabels();
                            Toast2.show(AlbumSettingsActivity.this,
                                    isHtml ? "已应用 HTML 背景" : "已应用视频背景");
                        } catch (Throwable ignored) {
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void openPicker(String mime, int reqCode) {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType(mime);
            startActivityForResult(i, reqCode);
        } catch (Throwable t) {
            Toast2.show(this, "设备未提供文件选择器");
        }
    }

    private void refreshSourceLabels() {
        if (htmlRow != null) {
            htmlRow.value(htmlLabel());
        }
        if (videoRow != null) {
            videoRow.value(videoLabel());
        }
        if (folderRow != null) {
            folderRow.value(folderLabel());
        }
    }

    private String htmlLabel() {
        String s = Prefs.getString(this, "album.htmlSource", "builtin://starry_night").trim();
        if (s.length() == 0 || "builtin://starry_night".equals(s)) {
            return "默认 · 梵高《星月夜》";
        }
        if (s.startsWith("local://")) {
            return s.substring("local://".length());
        }
        return shortPath(s);
    }

    private String videoLabel() {
        String s = Prefs.getString(this, "album.videoSource", "").trim();
        if (s.length() == 0) {
            return "未选择";
        }
        if (s.startsWith("local://")) {
            return s.substring("local://".length());
        }
        return shortPath(s);
    }

    private String folderLabel() {
        String f = Prefs.getString(this, "album.folder", "");
        if (f.length() == 0) {
            return "未选择";
        }
        return shortPath(f);
    }

    private static String shortPath(String p) {
        String[] parts = p.split("/");
        if (parts.length <= 3) {
            return p;
        }
        return "…/" + parts[parts.length - 2] + "/" + parts[parts.length - 1];
    }

    // ---------------------------------------------------------------- 预览

    private void buildPreviewSection() {
        previewBox = Ui.column(this);
        LinearLayout head = Ui.row(this);
        TextView t = Ui.text(this, "相册预览", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        head.addView(t, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        folderNote = Ui.text(this, "", Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
        head.addView(folderNote);
        LinearLayout.LayoutParams hp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        hp.leftMargin = Ui.dp(6);
        hp.topMargin = Ui.dp(18);
        hp.bottomMargin = Ui.dp(8);
        previewBox.addView(head, hp);

        page.custom(previewBox);
    }

    private void loadPreview() {
        if (previewBox == null) {
            return;
        }
        while (previewBox.getChildCount() > 1) {
            previewBox.removeViewAt(1);
        }
        String folder = Prefs.getString(this, "album.folder", "");
        if (folder.length() == 0) {
            folderNote.setText("未选择文件夹");
            previewBox.addView(hint("仅「相册」模式需要选择照片目录"), belowHead());
            return;
        }
        if (!Perms.hasImages(this)) {
            folderNote.setText("缺少相册权限");
            previewBox.addView(hint("需要存储/相册权限才能读缩略图"), belowHead());
            return;
        }
        folderNote.setText("读取中…");
        final String dir = folder;
        bg.execute(new Runnable() {
            @Override
            public void run() {
                final List<String> paths = PhotoStore.list(AlbumSettingsActivity.this, dir);
                final int n = Math.min(6, paths.size());
                final Bitmap[] bmps = new Bitmap[n];
                for (int i = 0; i < n; i++) {
                    bmps[i] = PhotoStore.load(paths.get(i), 220, 220);
                }
                final String[] names = new String[n];
                for (int i = 0; i < n; i++) {
                    names[i] = paths.get(i);
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        showThumbs(bmps, names, paths.size());
                    }
                });
            }
        });
    }

    private void showThumbs(Bitmap[] bmps, String[] paths, int total) {
        if (previewBox == null) {
            return;
        }
        while (previewBox.getChildCount() > 1) {
            previewBox.removeViewAt(1);
        }
        folderNote.setText(total + " 张图片");
        if (bmps.length == 0) {
            previewBox.addView(hint("这个文件夹里没有图片（jpg/png/webp/bmp）"), belowHead());
            return;
        }
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout strip = Ui.row(this);
        strip.setPadding(0, 0, Ui.dp(16), 0);
        for (int i = 0; i < bmps.length; i++) {
            final String p = paths[i];
            ThumbView tv = new ThumbView(this);
            tv.setBitmap(bmps[i]);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(Ui.dp(88), Ui.dp(88));
            lp.rightMargin = Ui.dp(8);
            strip.addView(tv, lp);
            Ui.clickable(tv, new Runnable() {
                @Override
                public void run() {
                    previewImage(p);
                }
            });
        }
        hs.addView(strip, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        previewBox.addView(hs, belowHead());
    }

    private LinearLayout.LayoutParams belowHead() {
        LinearLayout.LayoutParams lp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(6);
        lp.bottomMargin = Ui.dp(4);
        return lp;
    }

    private TextView hint(String text) {
        return Ui.text(this, text, Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
    }

    private void previewImage(String path) {
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        FrameLayout box = new FrameLayout(this);
        box.setBackgroundColor(0xFF000000);
        final ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        box.addView(iv, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        TextView close = Ui.text(this, "点任意位置关闭", Theme.T_SUB, Theme.TEXT_FAINT,
                Theme.regular());
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        clp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        clp.bottomMargin = Ui.dp(28);
        box.addView(close, clp);
        d.setContentView(box);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0xFF000000));
        }
        d.show();
        w = d.getWindow();
        if (w != null) {
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT);
        }
        Ui.clickable(box, new Runnable() {
            @Override
            public void run() {
                d.dismiss();
            }
        });
        bg.execute(new Runnable() {
            @Override
            public void run() {
                final Bitmap bmp = PhotoStore.load(path, 1280, 1280);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (bmp != null) {
                            iv.setImageBitmap(bmp);
                        } else {
                            Toast2.show(AlbumSettingsActivity.this, "这张图读不出来");
                        }
                    }
                });
            }
        });
    }

    private static final class ThumbView extends View {
        private Bitmap bmp;
        private final Path clip = new Path();
        private final RectF rect = new RectF();

        ThumbView(Context c) {
            super(c);
            setWillNotDraw(false);
        }

        void setBitmap(Bitmap b) {
            bmp = b;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float rad = Ui.dp(12);
            rect.set(0, 0, w, h);
            clip.reset();
            clip.addRoundRect(rect, rad, rad, Path.Direction.CW);
            canvas.save();
            canvas.clipPath(clip);
            if (bmp != null && !bmp.isRecycled()) {
                float bw = bmp.getWidth();
                float bh = bmp.getHeight();
                float scale = Math.max(w / bw, h / bh);
                float dw = bw * scale;
                float dh = bh * scale;
                RectF dst = Ui.rect((w - dw) / 2f, (h - dh) / 2f, (w + dw) / 2f, (h + dh) / 2f);
                canvas.drawBitmap(bmp, null, dst, null);
            } else {
                canvas.drawColor(Theme.CARD_HI);
            }
            canvas.restore();
        }
    }

    // ---------------------------------------------------------------- 结果

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) {
            return;
        }
        if (req == REQ_FOLDER) {
            String path = data.getStringExtra("path");
            if (path != null && path.length() > 0) {
                Prefs.patch(this, "{\"album\":{\"enabled\":true,\"mode\":\"photos\",\"folder\":"
                        + org.json.JSONObject.quote(path) + "}}");
                folderRow.value(folderLabel());
                loadPreview();
                Toast2.show(this, "已切换为相册背景");
            }
        } else if (req == REQ_PICK_HTML || req == REQ_PICK_VIDEO) {
            final Uri uri = data.getData();
            if (uri != null) {
                importUriBackground(uri, req == REQ_PICK_HTML);
            }
        }
    }

    private void importUriBackground(final Uri uri, final boolean isHtml) {
        Toast2.show(this, isHtml ? "正在导入 HTML 壁纸…" : "正在导入视频壁纸…");
        bg.execute(new Runnable() {
            @Override
            public void run() {
                String origName = queryDisplayName(uri);
                String ext = isHtml ? ".html" : pickVideoExt(origName);
                final String fileName = (isHtml ? "html_" : "video_") + System.currentTimeMillis() + ext;
                File dir = new File(getFilesDir(), "backgrounds");
                if (!dir.exists()) {
                    dir.mkdirs();
                }
                File dst = new File(dir, fileName);
                long limit = isHtml ? MAX_HTML_BYTES : MAX_VIDEO_BYTES;
                boolean ok = false;
                String err = "";
                try (InputStream in = getContentResolver().openInputStream(uri);
                     FileOutputStream out = new FileOutputStream(dst)) {
                    if (in == null) {
                        err = "无法打开所选文件";
                    } else {
                        byte[] buf = new byte[16384];
                        long total = 0;
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            total += n;
                            if (total > limit) {
                                err = "文件过大，超过上限（" + (limit / (1024 * 1024)) + " MB）";
                                break;
                            }
                            out.write(buf, 0, n);
                        }
                        ok = err.isEmpty() && total > 0;
                    }
                } catch (Throwable t) {
                    err = t.getMessage();
                }
                if (!ok) {
                    dst.delete();
                }
                final boolean success = ok;
                final String msg = err;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!success) {
                            Toast2.show(AlbumSettingsActivity.this,
                                    "导入失败：" + (msg == null ? "未知错误" : msg));
                            return;
                        }
                        try {
                            org.json.JSONObject alb = new org.json.JSONObject();
                            alb.put("enabled", true);
                            alb.put("mode", isHtml ? "html" : "video");
                            alb.put(isHtml ? "htmlSource" : "videoSource", "local://" + fileName);
                            Prefs.patch(AlbumSettingsActivity.this,
                                    new org.json.JSONObject().put("album", alb).toString());
                            refreshSourceLabels();
                            Toast2.show(AlbumSettingsActivity.this,
                                    isHtml ? "HTML 壁纸已导入并启用" : "视频壁纸已导入并启用");
                        } catch (Throwable ignored) {
                        }
                    }
                });
            }
        });
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    return c.getString(idx);
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String pickVideoExt(String name) {
        if (name == null) {
            return ".mp4";
        }
        String low = name.toLowerCase(Locale.ROOT);
        for (String ext : new String[]{".mp4", ".webm", ".mkv", ".mov", ".m4v"}) {
            if (low.endsWith(ext)) {
                return ext;
            }
        }
        return ".mp4";
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_IMAGES) {
            loadPreview();
        }
    }

    /** 滑块节流：~60ms 一次，松手后补最后一次。 */
    private static final class Throttle {
        private final Handler h = new Handler(Looper.getMainLooper());
        private long last;
        private Runnable pending;

        void submit(final Runnable r) {
            long now = SystemClock.uptimeMillis();
            if (pending != null) {
                h.removeCallbacks(pending);
                pending = null;
            }
            long wait = 60 - (now - last);
            if (wait <= 0) {
                last = now;
                r.run();
                return;
            }
            pending = new Runnable() {
                @Override
                public void run() {
                    pending = null;
                    last = SystemClock.uptimeMillis();
                    r.run();
                }
            };
            h.postDelayed(pending, wait);
        }

        void stop() {
            h.removeCallbacksAndMessages(null);
            pending = null;
        }
    }
}
