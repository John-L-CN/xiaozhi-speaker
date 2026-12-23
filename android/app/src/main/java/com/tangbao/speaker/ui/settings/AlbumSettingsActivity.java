package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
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

import com.tangbao.speaker.data.PhotoStore;
import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.ui.kit.IOSSlider;
import com.tangbao.speaker.ui.kit.IOSSwitch;
import com.tangbao.speaker.ui.kit.IconDraw;
import com.tangbao.speaker.ui.kit.SegmentedControl;
import com.tangbao.speaker.ui.kit.SettingsPage;
import com.tangbao.speaker.ui.kit.SettingsRow;
import com.tangbao.speaker.ui.kit.SettingsSection;
import com.tangbao.speaker.ui.kit.Theme;
import com.tangbao.speaker.ui.kit.Toast2;
import com.tangbao.speaker.ui.kit.Ui;
import com.tangbao.speaker.util.Perms;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 背景壁纸设置：统一「相册选择」入口（使用系统文件选择器，支持外置 SD 卡与内部存储，
 * 自动混排 HTML、视频与图片，不支持的格式默认跳过），并支持缩放模式、切换特效与画面特效。
 */
public class AlbumSettingsActivity extends Activity {

    private static final int REQ_TREE = 1201;
    private static final int REQ_LEGACY_FOLDER = 1202;
    private static final int REQ_IMAGES = 1203;
    private static final int REQ_SINGLE_FILE = 1204;
    private static final long MAX_IMPORT_BYTES = 64L * 1024L * 1024L;

    private static final String[] SCALE_MODES = {"cover", "fit_blur", "contain"};
    private static final String[] SCALE_LABELS = {"裁剪铺满", "模糊填充", "完整居中"};

    private static final String[] TRANS_MODES = {"fade", "slide", "zoom_fade", "push", "random", "none"};
    private static final String[] TRANS_LABELS = {"淡入淡出", "左右滑动", "缩放淡入", "平滑推入", "随机特效", "无特效"};

    private static final String[] MOTION_MODES = {"ken_burns", "zoom_in", "zoom_out", "float", "random", "none"};
    private static final String[] MOTION_LABELS = {"经典推拉", "缓慢放大", "缓慢缩小", "轻柔漂浮", "随机特效", "静止不动"};

    private SettingsPage page;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    private final Throttle intervalThrottle = new Throttle();
    private final Throttle dimThrottle = new Throttle();

    private IOSSwitch enableSwitch;
    private SettingsRow currentSourceRow;
    private SettingsRow transitionRow;
    private SettingsRow motionRow;
    private SettingsRow intervalRow;
    private SettingsRow dimRow;
    private LinearLayout previewBox;
    private TextView folderNote;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        page = new SettingsPage(this, "背景壁纸");
        setContentView(page);

        buildSourceSection();
        buildScaleSection();
        buildEffectsSection();
        buildPreviewSection();

        page.note("使用系统文件选择器选择相册（支持外置 SD 卡 / U 盘），自动读取 HTML 网页、视频与图片；不支持的文件格式默认直接跳过。");
        page.note("「模糊填充」模式下（例如竖屏照片），主体完整居中显示，周围背景为放大模糊后的当前画面。");
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshLabels();
        loadPreview();
    }

    @Override
    protected void onDestroy() {
        intervalThrottle.stop();
        dimThrottle.stop();
        bg.shutdownNow();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 相册与来源选择（统一入口）

    private void buildSourceSection() {
        SettingsSection sec = page.section("相册与壁纸选择");

        SettingsRow swRow = sec.switchRow(IconDraw.PHOTO, "启用背景壁纸",
                "关闭后首页展示简洁纯色背景",
                Prefs.getBool(this, "album.enabled", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        if (checked && "none".equals(Prefs.getString(AlbumSettingsActivity.this, "album.mode", "html"))) {
                            Prefs.patch(AlbumSettingsActivity.this, "{\"album\":{\"enabled\":true,\"mode\":\"video\",\"videoSource\":\"builtin://default_loop\"}}");
                        } else {
                            Prefs.setBool(AlbumSettingsActivity.this, "album.enabled", checked);
                        }
                        refreshLabels();
                        loadPreview();
                    }
                });
        enableSwitch = findSwitch(swRow);

        currentSourceRow = sec.valueRow(IconDraw.INFO, "当前背景", currentSourceLabel(), new Runnable() {
            @Override
            public void run() {
                showQuickSourceMenu();
            }
        });

        SettingsRow pickFolder = sec.row(IconDraw.FOLDER, "相册选择（文件夹）",
                "支持 HTML、视频和图片；如果不支持，默认直接跳过", true);
        Ui.clickable(pickFolder, new Runnable() {
            @Override
            public void run() {
                openSystemFolderPicker();
            }
        });

        SettingsRow pickFile = sec.row(IconDraw.PHOTO, "选择单个文件",
                "从系统选择器挑单个 HTML 网页、视频或图片（不支持自动跳过）", true);
        Ui.clickable(pickFile, new Runnable() {
            @Override
            public void run() {
                openSingleFilePicker();
            }
        });

        SettingsRow restoreRow = sec.row(IconDraw.WEATHER_SUN, "恢复默认动态壁纸",
                "使用内置 10 秒静音循环视频（前 5 秒正放 + 倒放）", false);
        Ui.clickable(restoreRow, new Runnable() {
            @Override
            public void run() {
                Prefs.patch(AlbumSettingsActivity.this,
                        "{\"album\":{\"enabled\":true,\"mode\":\"video\",\"videoSource\":\"builtin://default_loop\",\"folder\":\"\"}}");
                if (enableSwitch != null) {
                    enableSwitch.setChecked(true, false);
                }
                refreshLabels();
                loadPreview();
                Toast2.show(AlbumSettingsActivity.this, "已恢复默认动态壁纸");
            }
        });
    }

    // ---------------------------------------------------------------- 缩放方式与遮罩

    private void buildScaleSection() {
        SettingsSection sec = page.section("画面缩放与明暗");

        String curScale = Prefs.getString(this, "album.scaleMode", "cover");
        sec.segmentRow(IconDraw.WAVE, "缩放方式", SCALE_LABELS,
                indexOf(SCALE_MODES, curScale), new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int index) {
                        String m = SCALE_MODES[index];
                        Prefs.setString(AlbumSettingsActivity.this, "album.scaleMode", m);
                    }
                });

        SettingsRow scaleHint = sec.row(IconDraw.INFO, "缩放说明",
                "裁剪铺满：填满屏幕边缘略裁 · 模糊填充：主体居中，周边放大模糊填充 · 完整居中：完整留黑边", false);
        scaleHint.setClickable(false);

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

    // ---------------------------------------------------------------- 切换特效与画面特效

    private void buildEffectsSection() {
        SettingsSection sec = page.section("切换与画面特效");

        transitionRow = sec.valueRow(IconDraw.LIST, "照片切换特效",
                TRANS_LABELS[indexOf(TRANS_MODES, Prefs.getString(this, "album.transition", "fade"))],
                new Runnable() {
                    @Override
                    public void run() {
                        showChoiceDialog("选择照片切换特效", TRANS_MODES, TRANS_LABELS,
                                Prefs.getString(AlbumSettingsActivity.this, "album.transition", "fade"),
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        transitionRow.value(TRANS_LABELS[indexOf(TRANS_MODES,
                                                Prefs.getString(AlbumSettingsActivity.this, "album.transition", "fade"))]);
                                    }
                                }, "transition");
                    }
                });

        motionRow = sec.valueRow(IconDraw.WAVE, "画面自身特效",
                MOTION_LABELS[indexOf(MOTION_MODES, Prefs.getString(this, "album.motion", "ken_burns"))],
                new Runnable() {
                    @Override
                    public void run() {
                        showChoiceDialog("选择照片本身特效", MOTION_MODES, MOTION_LABELS,
                                Prefs.getString(AlbumSettingsActivity.this, "album.motion", "ken_burns"),
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        motionRow.value(MOTION_LABELS[indexOf(MOTION_MODES,
                                                Prefs.getString(AlbumSettingsActivity.this, "album.motion", "ken_burns"))]);
                                    }
                                }, "motion");
                    }
                });

        int iv = Prefs.getInt(this, "album.intervalSec", 20);
        iv = Math.max(5, Math.min(120, iv));
        intervalRow = sec.sliderRow(IconDraw.CLOCK, "切换间隔", (iv - 5) / 115f,
                new IOSSlider.OnValueChange() {
                    @Override
                    public void onChanged(float value, boolean fromUser) {
                        final int v = 5 + Math.round(value * 115f / 5f) * 5;
                        intervalRow.subtitle(v + " 秒换下一项");
                        intervalThrottle.submit(new Runnable() {
                            @Override
                            public void run() {
                                Prefs.setInt(AlbumSettingsActivity.this, "album.intervalSec", v);
                            }
                        });
                    }
                });
        intervalRow.subtitle(iv + " 秒换下一项");

        sec.switchRow(IconDraw.LIST, "随机顺序播放", "关掉后按文件名顺序轮播",
                Prefs.getBool(this, "album.shuffle", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(AlbumSettingsActivity.this, "album.shuffle", checked);
                    }
                });
    }

    private void showChoiceDialog(String title, final String[] codes, final String[] labels,
                                  String curCode, final Runnable onPicked, final String prefField) {
        int curIdx = indexOf(codes, curCode);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setSingleChoiceItems(labels, curIdx, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String code = codes[which];
                        try {
                            JSONObject alb = new JSONObject().put(prefField, code);
                            if ("motion".equals(prefField)) {
                                alb.put("kenBurns", !"none".equals(code));
                            }
                            Prefs.patch(AlbumSettingsActivity.this, new JSONObject().put("album", alb));
                        } catch (Throwable ignored) {
                        }
                        if (onPicked != null) {
                            onPicked.run();
                        }
                        dialog.dismiss();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showQuickSourceMenu() {
        final String[] opts = {"系统相册选择（文件夹，支持 SD 卡）", "选择单个文件（HTML / 视频 / 图片）",
                "输入网络网页或视频链接", "恢复默认动态壁纸"};
        new AlertDialog.Builder(this)
                .setTitle("更换背景壁纸来源")
                .setItems(opts, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (which == 0) {
                            openSystemFolderPicker();
                        } else if (which == 1) {
                            openSingleFilePicker();
                        } else if (which == 2) {
                            showUrlDialog();
                        } else {
                            Prefs.patch(AlbumSettingsActivity.this,
                                    "{\"album\":{\"enabled\":true,\"mode\":\"video\",\"videoSource\":\"builtin://default_loop\",\"folder\":\"\"}}");
                            refreshLabels();
                            loadPreview();
                            Toast2.show(AlbumSettingsActivity.this, "已恢复默认动态壁纸");
                        }
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void showUrlDialog() {
        final EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        et.setSingleLine(true);
        et.setHint("https://...（支持网页地址或 .mp4 视频直链）");
        new AlertDialog.Builder(this)
                .setTitle("设置网络网页 / 视频地址")
                .setView(et)
                .setPositiveButton("应用", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String val = et.getText() == null ? "" : et.getText().toString().trim();
                        if (!Prefs.isValidHttpUrl(val)) {
                            Toast2.show(AlbumSettingsActivity.this, "请输入完整的 http:// 或 https:// 地址");
                            return;
                        }
                        int kind = PhotoStore.classify(val, null);
                        String mode = (kind == PhotoStore.KIND_VIDEO) ? "video" : "html";
                        try {
                            JSONObject alb = new JSONObject();
                            alb.put("enabled", true);
                            alb.put("mode", mode);
                            alb.put("video".equals(mode) ? "videoSource" : "htmlSource", val);
                            Prefs.patch(AlbumSettingsActivity.this,
                                    new JSONObject().put("album", alb).toString());
                            if (enableSwitch != null) {
                                enableSwitch.setChecked(true, false);
                            }
                            refreshLabels();
                            loadPreview();
                            Toast2.show(AlbumSettingsActivity.this, "已应用在线背景");
                        } catch (Throwable ignored) {
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void openSystemFolderPicker() {
        if (Build.VERSION.SDK_INT >= 21) {
            try {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                startActivityForResult(intent, REQ_TREE);
                return;
            } catch (Throwable ignored) {
            }
        }
        if (!Perms.hasImages(this)) {
            Perms.ensure(this, REQ_IMAGES, "images");
        }
        try {
            startActivityForResult(new Intent(this, FolderPickerActivity.class), REQ_LEGACY_FOLDER);
        } catch (Throwable t) {
            Toast2.show(this, "设备未提供文件夹选择器");
        }
    }

    private void openSingleFilePicker() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            i.setType("*/*");
            startActivityForResult(i, REQ_SINGLE_FILE);
        } catch (Throwable t) {
            Toast2.show(this, "设备未提供系统文件选择器");
        }
    }

    private void refreshLabels() {
        if (currentSourceRow != null) {
            currentSourceRow.value(currentSourceLabel());
        }
        if (transitionRow != null) {
            transitionRow.value(TRANS_LABELS[indexOf(TRANS_MODES, Prefs.getString(this, "album.transition", "fade"))]);
        }
        if (motionRow != null) {
            motionRow.value(MOTION_LABELS[indexOf(MOTION_MODES, Prefs.getString(this, "album.motion", "ken_burns"))]);
        }
        if (enableSwitch != null) {
            enableSwitch.setChecked(Prefs.getBool(this, "album.enabled", true), false);
        }
    }

    private String currentSourceLabel() {
        boolean on = Prefs.getBool(this, "album.enabled", true);
        String m = Prefs.getString(this, "album.mode", "html");
        if (!on || "none".equals(m)) {
            return "已关闭（纯色）";
        }
        if ("html".equals(m)) {
            return PhotoStore.friendlySourceLabel(this, Prefs.getString(this, "album.htmlSource", PhotoStore.BUILTIN_STARRY_NIGHT));
        }
        if ("video".equals(m)) {
            return PhotoStore.friendlySourceLabel(this, Prefs.getString(this, "album.videoSource", PhotoStore.BUILTIN_DEFAULT_VIDEO));
        }
        return PhotoStore.friendlySourceLabel(this, Prefs.getString(this, "album.folder", ""));
    }

    // ---------------------------------------------------------------- 内容预览

    private void buildPreviewSection() {
        previewBox = Ui.column(this);
        LinearLayout head = Ui.row(this);
        TextView t = Ui.text(this, "内容预览", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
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
        boolean enabled = Prefs.getBool(this, "album.enabled", true);
        String mode = Prefs.getString(this, "album.mode", "html");
        if (!enabled || "none".equals(mode)) {
            folderNote.setText("已停用");
            previewBox.addView(hint("背景壁纸已关闭，首页展示纯色底"), belowHead());
            return;
        }
        final String sourceSpec;
        if ("html".equals(mode)) {
            sourceSpec = Prefs.getString(this, "album.htmlSource", PhotoStore.BUILTIN_STARRY_NIGHT);
        } else if ("video".equals(mode)) {
            sourceSpec = Prefs.getString(this, "album.videoSource", PhotoStore.BUILTIN_DEFAULT_VIDEO);
        } else {
            sourceSpec = Prefs.getString(this, "album.folder", "");
        }
        if (sourceSpec.trim().length() == 0) {
            folderNote.setText("未选择");
            previewBox.addView(hint("点击「相册选择」挑一个文件夹，支持图片、视频和 HTML"), belowHead());
            return;
        }
        boolean needsLegacyPerm = !sourceSpec.startsWith("content://")
                && !sourceSpec.startsWith("builtin://")
                && !sourceSpec.startsWith("local://")
                && !sourceSpec.startsWith("http://")
                && !sourceSpec.startsWith("https://");
        if (needsLegacyPerm && !Perms.hasImages(this)) {
            folderNote.setText("缺少存储权限");
            previewBox.addView(hint("建议使用「相册选择（系统文件选择器）」，或授予读取权限"), belowHead());
            return;
        }

        folderNote.setText("扫描中…");
        bg.execute(new Runnable() {
            @Override
            public void run() {
                final List<PhotoStore.MediaItem> items = PhotoStore.listMedia(AlbumSettingsActivity.this, sourceSpec);
                int imgC = 0, vidC = 0, htmlC = 0;
                for (PhotoStore.MediaItem it : items) {
                    if (it.kind == PhotoStore.KIND_IMAGE) {
                        imgC++;
                    } else if (it.kind == PhotoStore.KIND_VIDEO) {
                        vidC++;
                    } else if (it.kind == PhotoStore.KIND_HTML) {
                        htmlC++;
                    }
                }
                final int n = Math.min(8, items.size());
                final Bitmap[] bmps = new Bitmap[n];
                for (int i = 0; i < n; i++) {
                    PhotoStore.MediaItem it = items.get(i);
                    if (it.kind == PhotoStore.KIND_IMAGE) {
                        bmps[i] = PhotoStore.loadBitmap(AlbumSettingsActivity.this, it.uri, 220, 220);
                    } else if (it.kind == PhotoStore.KIND_VIDEO) {
                        bmps[i] = PhotoStore.loadVideoFrame(AlbumSettingsActivity.this, it.uri);
                    }
                }
                final int fImg = imgC, fVid = vidC, fHtml = htmlC;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        showPreviewItems(items, bmps, fImg, fVid, fHtml);
                    }
                });
            }
        });
    }

    private void showPreviewItems(List<PhotoStore.MediaItem> items, Bitmap[] bmps, int imgC, int vidC, int htmlC) {
        if (previewBox == null) {
            return;
        }
        while (previewBox.getChildCount() > 1) {
            previewBox.removeViewAt(1);
        }
        if (items.isEmpty()) {
            folderNote.setText("0 项可用");
            previewBox.addView(hint("所选目录里没有支持的图片、视频或 HTML（其它文件已自动跳过）"), belowHead());
            return;
        }
        List<String> parts = new ArrayList<String>();
        if (imgC > 0) parts.add("图片 " + imgC);
        if (vidC > 0) parts.add("视频 " + vidC);
        if (htmlC > 0) parts.add("HTML " + htmlC);
        String summary = "共 " + items.size() + " 项";
        if (!parts.isEmpty()) {
            StringBuilder sb = new StringBuilder(summary).append("（");
            for (int i = 0; i < parts.size(); i++) {
                if (i > 0) sb.append(" · ");
                sb.append(parts.get(i));
            }
            sb.append("）");
            summary = sb.toString();
        }
        folderNote.setText(summary);

        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout strip = Ui.row(this);
        strip.setPadding(0, 0, Ui.dp(16), 0);
        for (int i = 0; i < bmps.length; i++) {
            final PhotoStore.MediaItem item = items.get(i);
            ThumbView tv = new ThumbView(this);
            String badge = item.kind == PhotoStore.KIND_VIDEO ? "视频"
                    : (item.kind == PhotoStore.KIND_HTML ? "HTML" : "");
            tv.setMedia(bmps[i], badge, item.name);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(Ui.dp(88), Ui.dp(88));
            lp.rightMargin = Ui.dp(8);
            strip.addView(tv, lp);
            if (item.kind == PhotoStore.KIND_IMAGE) {
                Ui.clickable(tv, new Runnable() {
                    @Override
                    public void run() {
                        previewImage(item.uri);
                    }
                });
            }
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

    private void previewImage(final String uri) {
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        FrameLayout box = new FrameLayout(this);
        box.setBackgroundColor(0xFF000000);
        final ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        box.addView(iv, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        TextView close = Ui.text(this, "点任意位置关闭", Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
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
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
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
                final Bitmap bmp = PhotoStore.loadBitmap(AlbumSettingsActivity.this, uri, 1280, 1280);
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
        private String badge = "";
        private String title = "";
        private final Path clip = new Path();
        private final RectF rect = new RectF();
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        ThumbView(Context c) {
            super(c);
            setWillNotDraw(false);
        }

        void setMedia(Bitmap b, String badge, String title) {
            this.bmp = b;
            this.badge = badge == null ? "" : badge;
            this.title = title == null ? "" : title;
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
                if (title.length() > 0) {
                    paint.setColor(Theme.TEXT_DIM);
                    paint.setTextSize(Theme.sp(10f));
                    paint.setTextAlign(Paint.Align.CENTER);
                    String show = title.length() > 8 ? title.substring(0, 7) + "…" : title;
                    canvas.drawText(show, w * 0.5f, h * 0.68f, paint);
                }
            }
            if (badge.length() > 0) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0xB8000000);
                RectF bgRect = Ui.rect(Ui.dp(6), Ui.dp(6), Ui.dp(6 + badge.length() * 10 + 10), Ui.dp(23));
                canvas.drawRoundRect(bgRect, Ui.dp(6), Ui.dp(6), paint);
                paint.setColor(0xFFFFFFFF);
                paint.setTextSize(Theme.sp(9.5f));
                paint.setTextAlign(Paint.Align.CENTER);
                canvas.drawText(badge, bgRect.centerX(), bgRect.centerY() + Ui.dp(3.3f), paint);
            }
            canvas.restore();
        }
    }

    // ---------------------------------------------------------------- 选择器结果

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) {
            return;
        }
        if (req == REQ_TREE) {
            Uri uri = data.getData();
            if (uri != null) {
                if (Build.VERSION.SDK_INT >= 19) {
                    try {
                        getContentResolver().takePersistableUriPermission(
                                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (Throwable ignored) {
                    }
                }
                applyFolderSource(uri.toString(), "已选择系统相册目录（支持 HTML / 视频 / 图片）");
            }
        } else if (req == REQ_LEGACY_FOLDER) {
            String path = data.getStringExtra("path");
            if (path != null && path.length() > 0) {
                applyFolderSource(path, "已切换为相册目录");
            }
        } else if (req == REQ_SINGLE_FILE) {
            Uri uri = data.getData();
            if (uri != null) {
                handleSingleFilePicked(uri);
            }
        }
    }

    private void applyFolderSource(String source, String toastMsg) {
        try {
            JSONObject alb = new JSONObject();
            alb.put("enabled", true);
            alb.put("mode", "photos");
            alb.put("folder", source);
            Prefs.patch(this, new JSONObject().put("album", alb));
            refreshLabels();
            loadPreview();
            Toast2.show(this, toastMsg);
        } catch (Throwable ignored) {
        }
    }

    private void handleSingleFilePicked(final Uri uri) {
        String name = PhotoStore.queryDisplayName(this, uri);
        String mime = "";
        try {
            mime = getContentResolver().getType(uri);
        } catch (Throwable ignored) {
        }
        final int kind = PhotoStore.classify(name.length() > 0 ? name : uri.toString(), mime);
        if (kind == 0) {
            Toast2.show(this, "不支持该文件格式，已自动跳过（仅支持 HTML / 视频 / 图片）");
            return;
        }
        boolean persisted = false;
        if (Build.VERSION.SDK_INT >= 19) {
            try {
                getContentResolver().takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                persisted = true;
            } catch (Throwable ignored) {
            }
        }
        if (persisted) {
            applyFolderSource(uri.toString(), "已应用背景文件（重启不丢）");
            return;
        }
        Toast2.show(this, "正在导入背景文件…");
        final String origName = name;
        bg.execute(new Runnable() {
            @Override
            public void run() {
                String ext = guessExt(origName, kind);
                final String fileName = "bg_" + System.currentTimeMillis() + ext;
                File dir = new File(getFilesDir(), "backgrounds");
                if (!dir.exists()) {
                    dir.mkdirs();
                }
                File dst = new File(dir, fileName);
                boolean ok = false;
                String err = "";
                try (InputStream in = getContentResolver().openInputStream(uri);
                     FileOutputStream out = new FileOutputStream(dst)) {
                    if (in == null) {
                        err = "无法读取所选文件";
                    } else {
                        byte[] buf = new byte[16384];
                        long total = 0;
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            total += n;
                            if (total > MAX_IMPORT_BYTES) {
                                err = "文件超过 64MB 上限";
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
                        applyFolderSource("local://" + fileName, "已导入并启用壁纸");
                    }
                });
            }
        });
    }

    private static String guessExt(String name, int kind) {
        if (name != null) {
            int dot = name.lastIndexOf('.');
            if (dot >= 0 && dot + 1 < name.length() && name.length() - dot <= 8) {
                return name.substring(dot).toLowerCase(Locale.ROOT);
            }
        }
        if (kind == PhotoStore.KIND_VIDEO) {
            return ".mp4";
        }
        if (kind == PhotoStore.KIND_HTML) {
            return ".html";
        }
        return ".jpg";
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_IMAGES) {
            loadPreview();
        }
    }

    private static IOSSwitch findSwitch(View v) {
        if (v instanceof IOSSwitch) {
            return (IOSSwitch) v;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                IOSSwitch s = findSwitch(g.getChildAt(i));
                if (s != null) {
                    return s;
                }
            }
        }
        return null;
    }

    private static int indexOf(String[] arr, String target) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i].equals(target)) {
                return i;
            }
        }
        return 0;
    }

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
