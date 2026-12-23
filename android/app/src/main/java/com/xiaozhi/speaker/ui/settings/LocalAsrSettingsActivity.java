package com.xiaozhi.speaker.ui.settings;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.xiaozhi.speaker.service.AsrModelManager;
import com.xiaozhi.speaker.service.LocalAsr;
import com.xiaozhi.speaker.ui.kit.IconDraw;
import com.xiaozhi.speaker.ui.kit.SettingsPage;
import com.xiaozhi.speaker.ui.kit.SettingsRow;
import com.xiaozhi.speaker.ui.kit.SettingsSection;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Toast2;
import com.xiaozhi.speaker.ui.kit.Ui;
import com.xiaozhi.speaker.util.Logs;

/**
 * 「端侧语音识别」设置页：引擎状态、模型安装情况、占用空间、下载/取消/删除。
 *
 * <p>这一页只管模型与引擎的可见状态；真正的识别在
 * {@link com.xiaozhi.speaker.service.SpeakerService} 收到 {@code utterance} 事件后触发。
 */
public class LocalAsrSettingsActivity extends Activity {

    private static final String TAG = "XZLocalAsrUi";

    private final Handler ui = new Handler(Looper.getMainLooper());

    private SettingsPage page;

    /** 右侧状态文字自绘，才能按「可用/不可用」改颜色（SettingsRow 的 value 是固定灰）。 */
    private TextView engineValue;
    private TextView modelValue;
    private TextView spaceValue;
    private SettingsRow engineRow;
    private SettingsRow modelRow;

    private LinearLayout progressBox;
    private Bar bar;
    private TextView progressText;
    private TextView downloadBtn;
    private TextView cancelBtn;
    private TextView deleteBtn;

    private boolean downloading;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        page = new SettingsPage(this, "端侧语音识别");
        setContentView(page);

        buildStatus();
        buildModel();

        long total = AsrModelManager.get(this).totalBytes();
        page.note("隐私：端侧识别在你自己的手机上跑（sherpa-onnx + ONNX Runtime），"
                + "录音不会离开设备；只有识别出来的文字会发给你配置的 AI 服务（默认逆向 DeepSeek 网页版）去做回答。");
        page.note("模型随 APK 内置（构建期打好包），首次启动自动拷到应用目录，"
                + "不需要联网下载；下面只在内置资源缺失或想重装时才用。");
        page.note("模型：" + AsrModelManager.MODEL_NAME + "（离线中文 zipformer，约 "
                + AsrModelManager.sizeText(total) + "）。");

        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 状态

    private void buildStatus() {
        SettingsSection sec = page.section("状态");

        engineRow = sec.row(IconDraw.MIC, "端侧引擎", null, false);
        engineValue = statusText();
        engineRow.right(engineValue);

        modelRow = sec.row(IconDraw.FOLDER, "识别模型", null, false);
        modelValue = statusText();
        modelRow.right(modelValue);

        SettingsRow spaceRow = sec.row(IconDraw.LIST, "已占空间", null, false);
        spaceValue = statusText();
        spaceRow.right(spaceValue);
    }

    private TextView statusText() {
        TextView t = Ui.text(this, "", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        t.setSingleLine(true);
        return t;
    }

    private void refresh() {
        LocalAsr asr = LocalAsr.get();
        AsrModelManager mgr = AsrModelManager.get(this);

        boolean ready = asr.isReady();
        if (ready) {
            engineValue.setText("可用");
            engineValue.setTextColor(Theme.GREEN);
            engineRow.subtitle("离线识别已就绪");
        } else {
            engineValue.setText("不可用");
            engineValue.setTextColor(Theme.ORANGE);
            String why = asr.reason();
            engineRow.subtitle(why.length() == 0 ? "端侧引擎未就绪" : why);
        }

        boolean installed = mgr.isInstalled();
        if (installed) {
            modelValue.setText("已安装");
            modelValue.setTextColor(Theme.TEXT_DIM);
            modelRow.subtitle(AsrModelManager.MODEL_NAME);
        } else {
            modelValue.setText("未安装");
            modelValue.setTextColor(Theme.ORANGE);
            modelRow.subtitle(downloading ? "正在下载…" : "点下面的「下载模型」");
        }

        long bytes = mgr.installedBytes();
        spaceValue.setText(AsrModelManager.sizeText(bytes));
        if (cancelBtn != null && cancelBtn.getVisibility() != (downloading ? View.VISIBLE : View.GONE)) {
            // 没在下的时候把「取消」收起来，下载按钮独占一行更醒目
            cancelBtn.setVisibility(downloading ? View.VISIBLE : View.GONE);
        }
        if (downloadBtn != null) {
            downloadBtn.setAlpha(downloading ? 0.45f : 1f);
            if (!downloading) {
                boolean assets = mgr.assetsAvailable();
                downloadBtn.setText(installed ? "重新安装" : (assets ? "安装内置模型" : "下载模型"));
            }
        }
        if (deleteBtn != null) {
            deleteBtn.setAlpha(bytes > 0 && !downloading ? 1f : 0.45f);
        }
        if (progressBox != null) {
            progressBox.setVisibility(downloading ? View.VISIBLE : View.GONE);
        }
    }

    // ---------------------------------------------------------------- 模型

    private void buildModel() {
        SettingsSection sec = page.section("模型");

        progressBox = Ui.column(this);
        progressBox.setPadding(Ui.dp(16), Ui.dp(14), Ui.dp(16), Ui.dp(6));
        progressBox.setVisibility(View.GONE);

        bar = new Bar(this);
        progressBox.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(8)));
        progressText = Ui.text(this, "", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = Ui.dp(8);
        progressBox.addView(progressText, tlp);
        sec.addFull(progressBox);

        LinearLayout btns = Ui.row(this);
        btns.setPadding(Ui.dp(14), Ui.dp(10), Ui.dp(14), Ui.dp(10));

        downloadBtn = actionButton("安装模型", Theme.ACCENT, 0xFFFFFFFF);
        cancelBtn = actionButton("取消", Theme.CARD_HI, Theme.TEXT);
        deleteBtn = actionButton("删除模型", Theme.CARD_HI, Theme.TEXT_DIM);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.rightMargin = Ui.dp(8);
        btns.addView(downloadBtn, lp);
        btns.addView(cancelBtn, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        sec.addFull(btns);

        LinearLayout del = Ui.row(this);
        del.setPadding(Ui.dp(14), 0, Ui.dp(14), Ui.dp(12));
        del.addView(deleteBtn, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        sec.addFull(del);

        Ui.clickable(downloadBtn, new Runnable() {
            @Override
            public void run() {
                startInstall();
            }
        });
        Ui.clickable(cancelBtn, new Runnable() {
            @Override
            public void run() {
                AsrModelManager.get(LocalAsrSettingsActivity.this).cancel();
                Toast2.show(LocalAsrSettingsActivity.this, "已取消下载（已下载的部分保留，下次续传）");
            }
        });
        Ui.clickable(deleteBtn, new Runnable() {
            @Override
            public void run() {
                confirmDelete();
            }
        });
    }

    private TextView actionButton(String text, int bg, int fg) {
        TextView b = Ui.text(this, text, Theme.T_BODY, fg, Theme.medium());
        b.setGravity(Gravity.CENTER);
        b.setPadding(Ui.dp(8), Ui.dp(14), Ui.dp(8), Ui.dp(14));
        b.setMinHeight(Ui.dp(44));
        Ui.pressable(b, 12, bg, Theme.mix(bg, Theme.TEXT, 0.12f));
        return b;
    }

    /** 点「安装模型」：先试 APK 内置资源（秒级、不联网），内置资源缺失才走下载。 */
    private void startInstall() {
        if (downloading) {
            return;
        }
        final AsrModelManager mgr = AsrModelManager.get(this);
        if (mgr.isInstalled() && LocalAsr.get().isReady()) {
            Toast2.show(this, "模型已经装好了");
            return;
        }
        if (!mgr.isInstalled() && mgr.assetsAvailable()) {
            downloading = true;
            refresh();
            progressText.setText("正在安装 APK 内置模型…");
            bar.setProgress(0.5f);
            new Thread(new Runnable() {
                @Override
                public void run() {
                    final boolean ok = mgr.installFromAssets();
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            downloading = false;
                            if (bar != null) {
                                bar.setProgress(ok ? 1f : 0f);
                            }
                            if (ok) {
                                Toast2.show(LocalAsrSettingsActivity.this, "内置模型已安装，正在加载引擎…");
                                LocalAsr asr = LocalAsr.get();
                                asr.invalidate(false);
                                asr.init(LocalAsrSettingsActivity.this);
                            } else {
                                Toast2.show(LocalAsrSettingsActivity.this, "内置模型安装失败，可尝试下载");
                            }
                            refresh();
                        }
                    });
                }
            }, "xz-asr-install-ui").start();
            return;
        }
        startDownload();
    }

    private void startDownload() {
        if (downloading) {
            return;
        }
        final AsrModelManager mgr = AsrModelManager.get(this);
        if (mgr.isInstalled()) {
            Toast2.show(this, "模型已经装好了");
            return;
        }
        downloading = true;
        refresh();
        progressText.setText("准备下载…");
        bar.setProgress(0f);
        mgr.download(new AsrModelManager.Callback() {
            @Override
            public void onProgress(final long done, final long total, final String file) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (bar == null || progressText == null) {
                            return;
                        }
                        float p = total > 0 ? (float) ((double) done / (double) total) : 0f;
                        bar.setProgress(p);
                        int pct = Math.round(p * 100f);
                        progressText.setText(AsrModelManager.sizeText(done) + " / "
                                + AsrModelManager.sizeText(total) + "（" + pct + "%）· " + file);
                    }
                });
            }

            @Override
            public void onDone(final boolean ok, final String error) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        downloading = false;
                        if (ok) {
                            bar.setProgress(1f);
                            Toast2.show(LocalAsrSettingsActivity.this, "模型下载完成，正在加载引擎…");
                            // 丢掉旧引擎，再让 LocalAsr 在自己的线程上按新模型重载
                            // （服务没在跑时 invalidate 无处可 init，这里显式给 Context）
                            LocalAsr asr = LocalAsr.get();
                            asr.invalidate(false);
                            asr.init(LocalAsrSettingsActivity.this);
                            ui.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    refresh();
                                }
                            }, 1200);
                        } else {
                            Toast2.show(LocalAsrSettingsActivity.this,
                                    "下载失败：" + (error == null ? "未知原因" : error));
                        }
                        refresh();
                    }
                });
            }

            @Override
            public void onCancelled() {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        downloading = false;
                        refresh();
                        Toast2.show(LocalAsrSettingsActivity.this, "下载已取消");
                    }
                });
            }
        });
    }

    private void confirmDelete() {
        final AsrModelManager mgr = AsrModelManager.get(this);
        long bytes = mgr.installedBytes();
        if (bytes <= 0) {
            Toast2.show(this, "还没有下载过模型");
            return;
        }
        try {
            android.app.AlertDialog d = new android.app.AlertDialog.Builder(this)
                    .setTitle("删除端侧模型？")
                    .setMessage("将释放约 " + AsrModelManager.sizeText(bytes)
                            + "，之后端侧识别不可用，语音识别将使用设置里选择的豆包输入法或自定义 ASR。")
                    .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(android.content.DialogInterface dialog, int which) {
                            mgr.deleteAll();
                            Toast2.show(LocalAsrSettingsActivity.this, "模型已删除");
                            refresh();
                        }
                    })
                    .setNegativeButton("取消", null)
                    .create();
            d.show();
            if (d.getButton(android.app.AlertDialog.BUTTON_POSITIVE) != null) {
                d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setTextColor(Theme.RED);
            }
            if (d.getButton(android.app.AlertDialog.BUTTON_NEGATIVE) != null) {
                d.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setTextColor(Theme.TEXT_DIM);
            }
        } catch (Throwable t) {
            // 极旧 ROM 的 Dialog 主题问题：退化成直接删
            Logs.w(TAG, "dialog failed, delete directly", t);
            mgr.deleteAll();
            refresh();
        }
    }

    /** 细进度条（自绘，跟随主题色；不用 framework ProgressBar，深浅色一致）。 */
    private static final class Bar extends View {
        private float p;

        Bar(Context c) {
            super(c);
            setWillNotDraw(false);
        }

        void setProgress(float v) {
            p = v < 0f ? 0f : (v > 1f ? 1f : v);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            float track = Math.max(Ui.dp(6), h);
            float top = (h - track) / 2f;
            float r = track / 2f;
            Paint pt = Ui.paint(Theme.CONTROL_BG, 0f, false);
            canvas.drawRoundRect(new RectF(0, top, w, top + track), r, r, pt);
            if (p > 0f) {
                Paint pf = Ui.paint(Theme.ACCENT, 0f, false);
                canvas.drawRoundRect(new RectF(0, top, w * p, top + track), r, r, pf);
            }
        }
    }
}
