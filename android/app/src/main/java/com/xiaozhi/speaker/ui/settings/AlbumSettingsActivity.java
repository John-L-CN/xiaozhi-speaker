package com.xiaozhi.speaker.ui.settings;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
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
import com.xiaozhi.speaker.ui.kit.SettingsPage;
import com.xiaozhi.speaker.ui.kit.SettingsRow;
import com.xiaozhi.speaker.ui.kit.SettingsSection;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Toast2;
import com.xiaozhi.speaker.ui.kit.Ui;
import com.xiaozhi.speaker.util.Perms;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 相册背景：开关、选择文件夹（FolderPickerActivity）、切换间隔、随机、Ken Burns、
 * 暗化程度，以及最近 6 张缩略图的可点全屏预览。
 */
public class AlbumSettingsActivity extends Activity {

    private static final int REQ_FOLDER = 1201;
    private static final int REQ_IMAGES = 1202;

    private SettingsPage page;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    private final Throttle intervalThrottle = new Throttle();
    private final Throttle dimThrottle = new Throttle();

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
        page = new SettingsPage(this, "相册背景");
        setContentView(page);

        buildAlbumSection();
        buildPreviewSection();

        page.note("相册文件夹留空时用内置深色渐变背景；暗化程度越高，字幕越清楚。");
        page.note("Ken Burns 是缓慢推拉镜头，静止画面也会有呼吸感；老设备卡顿可以关掉。");
    }

    @Override
    protected void onResume() {
        super.onResume();
        loadPreview();
    }

    @Override
    protected void onDestroy() {
        intervalThrottle.stop();
        dimThrottle.stop();
        bg.shutdownNow();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 设置项

    private void buildAlbumSection() {
        SettingsSection sec = page.section("相册");

        sec.switchRow(IconDraw.PHOTO, "相册背景", "在家时轮播你自己的照片",
                Prefs.getBool(this, "album.enabled", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(AlbumSettingsActivity.this, "album.enabled", checked);
                    }
                });

        folderRow = sec.valueRow(IconDraw.FOLDER, "文件夹", folderLabel(), new Runnable() {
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

        sec.switchRow(IconDraw.WAVE, "Ken Burns 推拉", "画面缓慢放大平移",
                Prefs.getBool(this, "album.kenBurns", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(AlbumSettingsActivity.this, "album.kenBurns", checked);
                    }
                });

        float dim = Prefs.getFloat(this, "album.dim", 0.35f);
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

    private String folderLabel() {
        String f = Prefs.getString(this, "album.folder", "");
        if (f.length() == 0) {
            return "未选择（用渐变）";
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
        TextView t = Ui.text(this, "预览", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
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
            previewBox.addView(hint("先在「文件夹」里挑一个放着照片的目录"), belowHead());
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
        TextView t = Ui.text(this, text, Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
        return t;
    }

    /** 点缩略图后的全屏预览（自绘 Dialog，点任意位置关闭）。 */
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

    /** 圆角缩略图：中心裁切 + 裁剪路径。 */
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
        if (req == REQ_FOLDER && res == RESULT_OK && data != null) {
            String path = data.getStringExtra("path");
            if (path != null && path.length() > 0) {
                Prefs.setString(this, "album.folder", path);
                folderRow.value(folderLabel());
                loadPreview();
                Toast2.show(this, "已设为相册文件夹");
            }
        }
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
