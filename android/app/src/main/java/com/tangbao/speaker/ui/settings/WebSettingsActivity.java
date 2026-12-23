package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.ui.kit.IOSSwitch;
import com.tangbao.speaker.ui.kit.IconDraw;
import com.tangbao.speaker.ui.kit.SettingsPage;
import com.tangbao.speaker.ui.kit.SettingsSection;
import com.tangbao.speaker.ui.kit.Theme;
import com.tangbao.speaker.ui.kit.Toast2;
import com.tangbao.speaker.ui.kit.Ui;
import com.tangbao.speaker.web.NetUtil;
import com.tangbao.speaker.web.WebAdminServer;
import com.tangbao.speaker.web.WebAdminService;
import com.tangbao.speaker.web.WebConfigHelper;

import org.json.JSONObject;

import java.util.List;

/**
 * Web 后台管理配置页：展示局域网访问地址、端口配置、PIN 访问密码设置与首页提示开关。
 */
public class WebSettingsActivity extends Activity {

    private SettingsPage page;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private View stateDot;
    private TextView stateText;
    private TextView urlsText;
    private EditText portInput;
    private EditText pinInput;
    private TextView pinStatusText;

    private final WebAdminServer.StatusListener statusListener = new WebAdminServer.StatusListener() {
        @Override
        public void onWebStatusChanged() {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    refreshStatus();
                }
            });
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        page = new SettingsPage(this, "Web 后台管理");
        setContentView(page);

        buildStatusSection();
        buildServiceSection();
        buildSecuritySection();

        page.note("同一局域网下的手机或电脑浏览器打开上方地址即可管理糖包音箱全部设置；"
                + "无屏或无触摸设备也可用语音问「后台地址是什么」，糖包音箱会朗读本机局域网地址。");
        page.note("支持 mDNS 服务发现（tangbao-speaker._http._tcp.local）。");
        page.note("若设备仅连接了电脑调试线，也可在电脑执行 adb forward tcp:8080 tcp:8080 后访问 http://127.0.0.1:8080。");

        WebAdminServer.get(this).addListener(statusListener);
        refreshStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
    }

    @Override
    protected void onDestroy() {
        WebAdminServer.get(this).removeListener(statusListener);
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void buildStatusSection() {
        SettingsSection sec = page.section("访问地址");

        LinearLayout st = Ui.row(this);
        st.setMinimumHeight(Ui.dp(44));
        st.setPadding(Ui.dp(16), Ui.dp(14), Ui.dp(16), Ui.dp(8));
        stateDot = new View(this);
        LinearLayout.LayoutParams dp = Ui.llp(Ui.dp(10), Ui.dp(10));
        dp.rightMargin = Ui.dp(12);
        Ui.bg(stateDot, Ui.round(Theme.TEXT_FAINT, 5));
        st.addView(stateDot, dp);

        stateText = Ui.text(this, "检查中…", Theme.T_BODY, Theme.TEXT, Theme.medium());
        st.addView(stateText, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        sec.addFull(st);

        urlsText = Ui.text(this, "", Theme.T_SUB, Theme.ACCENT, Theme.regular());
        urlsText.setLineSpacing(Ui.dp(4), 1f);
        urlsText.setPadding(Ui.dp(16), Ui.dp(4), Ui.dp(16), Ui.dp(12));
        sec.addFull(urlsText);

        LinearLayout btns = Ui.row(this);
        btns.setPadding(Ui.dp(16), Ui.dp(2), Ui.dp(16), Ui.dp(14));
        TextView copyBtn = button("复制地址", Theme.ACCENT, 0xFFFFFFFF);
        TextView refreshBtn = button("刷新 IP", Theme.CONTROL_BG, Theme.TEXT);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp1.rightMargin = Ui.dp(10);
        btns.addView(copyBtn, lp1);
        btns.addView(refreshBtn, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        sec.addFull(btns);

        Ui.clickable(copyBtn, new Runnable() {
            @Override
            public void run() {
                copyPrimaryUrl();
            }
        });
        Ui.clickable(refreshBtn, new Runnable() {
            @Override
            public void run() {
                WebAdminService.sync(WebSettingsActivity.this);
                refreshStatus();
                Toast2.show(WebSettingsActivity.this, "已刷新网络地址");
            }
        });
    }

    private void buildServiceSection() {
        SettingsSection sec = page.section("服务与端口");

        sec.switchRow(IconDraw.WIFI, "启用 Web 后台", "允许局域网浏览器连接后台管理页面",
                Prefs.getBool(this, "web.enabled", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(WebSettingsActivity.this, "web.enabled", checked);
                        WebAdminService.sync(WebSettingsActivity.this);
                        refreshStatus();
                        Toast2.show(WebSettingsActivity.this,
                                checked ? "Web 后台已开启" : "Web 后台已关闭");
                    }
                });

        sec.switchRow(IconDraw.INFO, "主页显示访问地址", "在时钟主屏底部显示局域网入口，方便无触摸设备查看",
                Prefs.getBool(this, "web.showHint", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(WebSettingsActivity.this, "web.showHint", checked);
                    }
                });

        portInput = input(String.valueOf(Prefs.getInt(this, "web.port", 8080)), false);
        portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        sec.addFull(field("监听端口（1024–65535）", portInput, "默认 8080；被占用时会自动顺延"));

        LinearLayout row = Ui.row(this);
        row.setPadding(Ui.dp(16), Ui.dp(2), Ui.dp(16), Ui.dp(14));
        TextView savePortBtn = button("保存端口并重启服务", Theme.CONTROL_BG, Theme.TEXT);
        row.addView(savePortBtn, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        sec.addFull(row);

        Ui.clickable(savePortBtn, new Runnable() {
            @Override
            public void run() {
                savePort();
            }
        });
    }

    private void buildSecuritySection() {
        SettingsSection sec = page.section("访问密码（PIN）");

        pinStatusText = Ui.text(this, "", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        pinStatusText.setPadding(Ui.dp(16), Ui.dp(12), Ui.dp(16), Ui.dp(4));
        sec.addFull(pinStatusText);

        pinInput = input("", true);
        pinInput.setHint("输入新密码（留空可清除密码）");
        sec.addFull(field("后台访问密码", pinInput, "默认免密直连；设置密码后所有操作需先登录"));

        LinearLayout btns = Ui.row(this);
        btns.setPadding(Ui.dp(16), Ui.dp(2), Ui.dp(16), Ui.dp(14));
        TextView savePinBtn = button("保存密码", Theme.ACCENT, 0xFFFFFFFF);
        TextView clearPinBtn = button("设为免密", Theme.CONTROL_BG, Theme.TEXT);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp1.rightMargin = Ui.dp(10);
        btns.addView(savePinBtn, lp1);
        btns.addView(clearPinBtn, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        sec.addFull(btns);

        Ui.clickable(savePinBtn, new Runnable() {
            @Override
            public void run() {
                String p = pinInput.getText() == null ? "" : pinInput.getText().toString().trim();
                savePin(p);
            }
        });
        Ui.clickable(clearPinBtn, new Runnable() {
            @Override
            public void run() {
                pinInput.setText("");
                savePin("");
            }
        });
    }

    private void savePort() {
        String raw = portInput.getText() == null ? "" : portInput.getText().toString().trim();
        int port;
        try {
            port = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            Toast2.show(this, "请输入 1024–65535 之间的端口");
            return;
        }
        int clamped = WebConfigHelper.clampPort(port);
        portInput.setText(String.valueOf(clamped));
        Prefs.setInt(this, "web.port", clamped);
        WebAdminServer.get(this).reloadNow();
        refreshStatus();
        Toast2.show(this, "已应用端口 " + clamped);
    }

    private void savePin(String pin) {
        try {
            Prefs.patch(this, new JSONObject().put("web", new JSONObject().put("pin", pin)));
            WebAdminServer.get(this).syncFromPrefs();
            refreshStatus();
            Toast2.show(this, pin.length() > 0 ? "已更新后台访问密码" : "已切换为局域网免密访问");
        } catch (Throwable t) {
            Toast2.show(this, "保存失败");
        }
    }

    private void refreshStatus() {
        WebAdminServer srv = WebAdminServer.get(this);
        boolean enabled = Prefs.getBool(this, "web.enabled", true);
        boolean running = srv.isRunning();
        String err = srv.lastError();

        if (!enabled) {
            Ui.bg(stateDot, Ui.round(Theme.TEXT_FAINT, 5));
            stateText.setText("已停用");
            stateText.setTextColor(Theme.TEXT_DIM);
            urlsText.setText("打开上方「启用 Web 后台」后即可通过浏览器管理设备");
            urlsText.setTextColor(Theme.TEXT_FAINT);
        } else if (running) {
            Ui.bg(stateDot, Ui.round(Theme.GREEN, 5));
            stateText.setText("运行中 · 端口 " + srv.boundPort());
            stateText.setTextColor(Theme.GREEN);
            List<String> urls = srv.allUrls();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < urls.size(); i++) {
                if (i > 0) {
                    sb.append('\n');
                }
                sb.append(urls.get(i));
            }
            urlsText.setText(sb.toString());
            urlsText.setTextColor(Theme.ACCENT);
        } else {
            Ui.bg(stateDot, Ui.round(Theme.RED, 5));
            stateText.setText("未就绪" + (err.length() > 0 ? " · " + err : ""));
            stateText.setTextColor(Theme.RED);
            urlsText.setText(NetUtil.primaryUrl(Prefs.getInt(this, "web.port", 8080)));
            urlsText.setTextColor(Theme.TEXT_DIM);
        }

        if (pinStatusText != null) {
            boolean hasPin = Prefs.getString(this, "web.pin", "").length() > 0;
            pinStatusText.setText(hasPin ? "当前状态：已启用密码保护" : "当前状态：局域网免密直连");
            pinStatusText.setTextColor(hasPin ? Theme.GREEN : Theme.TEXT_DIM);
        }
    }

    private void copyPrimaryUrl() {
        String url = WebAdminServer.get(this).primaryUrl();
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("糖包音箱 Web 后台地址", url));
                Toast2.show(this, "已复制 " + url);
            }
        } catch (Throwable t) {
            Toast2.show(this, "复制失败");
        }
    }

    private EditText input(String value, boolean secret) {
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setText(value);
        et.setTextColor(Theme.TEXT);
        et.setHintTextColor(Theme.TEXT_FAINT);
        et.setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.sp(Theme.T_BODY));
        et.setBackground(Ui.round(Theme.CONTROL_BG, 12));
        et.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10));
        if (secret) {
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        return et;
    }

    private View field(String label, EditText et, String tip) {
        LinearLayout box = Ui.column(this);
        box.setPadding(Ui.dp(16), Ui.dp(10), Ui.dp(16), Ui.dp(10));
        TextView lb = Ui.text(this, label, Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
        box.addView(lb);
        LinearLayout.LayoutParams lp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(6);
        box.addView(et, lp);
        if (tip != null && tip.length() > 0) {
            TextView tp = Ui.text(this, tip, Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
            LinearLayout.LayoutParams tlp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = Ui.dp(5);
            box.addView(tp, tlp);
        }
        return box;
    }

    private TextView button(String text, int bg, int fg) {
        TextView b = Ui.text(this, text, Theme.T_SUB, fg, Theme.medium());
        b.setGravity(Gravity.CENTER);
        b.setPadding(Ui.dp(10), Ui.dp(11), Ui.dp(10), Ui.dp(11));
        b.setMinHeight(Ui.dp(42));
        Ui.pressable(b, 12, bg, Theme.mix(bg, Theme.TEXT, 0.14f));
        return b;
    }
}
