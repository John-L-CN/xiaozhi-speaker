package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.shizuku.ShizukuBridge;
import com.tangbao.speaker.shizuku.ShizukuPolicy;
import com.tangbao.speaker.ui.kit.IconDraw;
import com.tangbao.speaker.ui.kit.IOSSwitch;
import com.tangbao.speaker.ui.kit.SettingsPage;
import com.tangbao.speaker.ui.kit.SettingsRow;
import com.tangbao.speaker.ui.kit.SettingsSection;
import com.tangbao.speaker.ui.kit.Theme;
import com.tangbao.speaker.ui.kit.Toast2;
import com.tangbao.speaker.ui.kit.Ui;

import rikka.shizuku.Shizuku;

/**
 * 7.1 高级选项（默认关闭）：先接入 Shizuku 可用性、授权状态、设备支持能力与撤销入口。
 * 本页只管理授权与状态展示，不把模型文本直接作为系统命令执行。
 */
public class AdvancedSettingsActivity extends Activity {

    private static final int REQ_SHIZUKU = 7301;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SettingsRow switchRow;
    private SettingsRow serviceRow;
    private SettingsRow permRow;
    private SettingsRow supportRow;
    private SettingsRow requestRow;
    private SettingsRow revokeRow;

    private final Shizuku.OnRequestPermissionResultListener permListener =
            new Shizuku.OnRequestPermissionResultListener() {
                @Override
                public void onRequestPermissionResult(int requestCode, int grantResult) {
                    if (requestCode != REQ_SHIZUKU) {
                        return;
                    }
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            refresh();
                            Toast2.show(AdvancedSettingsActivity.this, "Shizuku 授权结果已更新");
                        }
                    });
                }
            };

    private final Shizuku.OnBinderReceivedListener binderReceived = new Shizuku.OnBinderReceivedListener() {
        @Override
        public void onBinderReceived() {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    refresh();
                }
            });
        }
    };

    private final Shizuku.OnBinderDeadListener binderDead = new Shizuku.OnBinderDeadListener() {
        @Override
        public void onBinderDead() {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    refresh();
                }
            });
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        SettingsPage page = new SettingsPage(this, "高级选项");
        setContentView(page);

        SettingsSection shizuku = page.section("Shizuku 授权（默认关闭）");
        switchRow = shizuku.switchRow(IconDraw.GEAR, "启用 Shizuku 高级能力",
                "开启后才检查并使用 Shizuku；关闭时基础音箱功能不受影响",
                Prefs.getBool(this, ShizukuPolicy.PREFS_KEY, false),
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(AdvancedSettingsActivity.this, ShizukuPolicy.PREFS_KEY, checked);
                        refresh();
                    }
                });
        serviceRow = shizuku.row(IconDraw.WIFI, "服务可用性", "读取中…", false);
        permRow = shizuku.row(IconDraw.KEY, "授权状态与身份", "读取中…", false);
        supportRow = shizuku.row(IconDraw.INFO, "设备支持能力", "读取中…", false);

        SettingsSection ops = page.section("授权操作");
        requestRow = ops.row(IconDraw.CHECK, "申请 Shizuku 授权",
                "在设备弹窗中确认；不会在后台自动弹窗", true);
        Ui.clickable(requestRow, new Runnable() {
            @Override
            public void run() {
                requestShizukuPermission();
            }
        });
        revokeRow = ops.row(IconDraw.CLOSE, "撤销授权 / 打开 Shizuku",
                "跳转 Shizuku「应用管理」对本应用关闭或重新开启授权", true);
        Ui.clickable(revokeRow, new Runnable() {
            @Override
            public void run() {
                openRevokeEntry();
            }
        });

        SettingsSection future = page.section("其他授权方式");
        future.row(IconDraw.INFO, "第二种授权方式", "待项目负责人确认方案后开放，当前版本不生效", false);

        page.note("撤销授权后若页面仍显示旧的已授权缓存，可重启本应用刷新。开启高级选项不会自动执行任何系统命令；息屏、手机操作等能力需在后续版本中逐项验证并单独开启。");

        if (Build.VERSION.SDK_INT >= 24) {
            try {
                Shizuku.addRequestPermissionResultListener(permListener);
                Shizuku.addBinderReceivedListener(binderReceived);
                Shizuku.addBinderDeadListener(binderDead);
            } catch (Throwable ignored) {
            }
        }
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    protected void onDestroy() {
        try {
            Shizuku.removeRequestPermissionResultListener(permListener);
            Shizuku.removeBinderReceivedListener(binderReceived);
            Shizuku.removeBinderDeadListener(binderDead);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    private void requestShizukuPermission() {
        ShizukuPolicy.Result r = ShizukuBridge.current(this);
        if (!r.canRequestPermission) {
            Toast2.show(this, r.label + "：" + r.detail);
            return;
        }
        try {
            ShizukuBridge.markRequestedOnce(this);
            Shizuku.requestPermission(REQ_SHIZUKU);
        } catch (Throwable t) {
            Toast2.show(this, "发起授权失败：" + t.getClass().getSimpleName());
        }
        refresh();
    }

    private void openRevokeEntry() {
        boolean ok = ShizukuBridge.openManager(this);
        if (ok) {
            Toast2.show(this, "在 Shizuku「应用管理」中找到本应用即可撤销或恢复授权");
        } else {
            Toast2.show(this, "未能打开 Shizuku（未安装或被系统拦截）");
        }
    }

    private void refresh() {
        if (switchRow == null) {
            return;
        }
        ShizukuPolicy.Result r = ShizukuBridge.current(this);
        serviceRow.subtitle(r.serviceAvailable ? "Shizuku 服务运行中" : r.detail);
        permRow.subtitle(r.label + " · " + r.identityLabel);
        supportRow.subtitle("Android API " + Build.VERSION.SDK_INT
                + "（Shizuku 13 需 API 24+ / 服务端 v11+）"
                + (r.serviceAvailable ? " · 设备可用" : (Build.VERSION.SDK_INT < 24 ? " · 系统不支持" : " · 待服务连接")));
        requestRow.subtitle(r.canRequestPermission
                ? "点击后弹出 Shizuku 系统授权对话框"
                : r.detail);
        revokeRow.subtitle(r.canOpenRevoke
                ? "打开 Shizuku 主界面 → 应用管理 → 糖包音箱（撤销后若显示旧缓存可重启本应用）"
                : "打开 Shizuku 主界面查看授权；未安装 Shizuku 时会提示无法打开");
    }
}
