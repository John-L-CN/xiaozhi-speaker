package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.shizuku.PrivilegedPolicy;
import com.tangbao.speaker.shizuku.ShizukuBridge;
import com.tangbao.speaker.shizuku.ShizukuOps;
import com.tangbao.speaker.shizuku.ShizukuPolicy;
import com.tangbao.speaker.ui.kit.IconDraw;
import com.tangbao.speaker.ui.kit.IOSSwitch;
import com.tangbao.speaker.ui.kit.SettingsPage;
import com.tangbao.speaker.ui.kit.SettingsRow;
import com.tangbao.speaker.ui.kit.SettingsSection;
import com.tangbao.speaker.ui.kit.Theme;
import com.tangbao.speaker.ui.kit.Toast2;
import com.tangbao.speaker.ui.kit.Ui;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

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
    private SettingsRow allowlistRow;
    private SettingsPage page;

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
        page = new SettingsPage(this, "高级选项");
        setContentView(page);

        SettingsSection shizuku = page.section("Shizuku 授权（默认关闭）");
        switchRow = shizuku.switchRow(IconDraw.GEAR, "启用 Shizuku 高级能力",
                "开启后才检查并使用 Shizuku；关闭时基础音箱功能不受影响",
                Prefs.getBool(this, ShizukuPolicy.PREFS_KEY, false),
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(AdvancedSettingsActivity.this, ShizukuPolicy.PREFS_KEY, checked);
                        if (!checked) {
                            ShizukuOps.get(AdvancedSettingsActivity.this).unbindAll(true);
                        }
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

        buildPrivilegedCaps();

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
                ? "打开 Shizuku 主界面 → 应用管理 → 糖包音箱（Shizuku 撤销时会自动结束本应用进程）"
                : "打开 Shizuku 主界面查看授权；未安装 Shizuku 时会提示无法打开");
        if (allowlistRow != null) {
            String csv = Prefs.getString(this, PrivilegedPolicy.PREF_APP_ALLOWLIST, "");
            int n = (csv == null || csv.trim().isEmpty()) ? 0 : csv.split(",").length;
            allowlistRow.subtitle(n == 0
                    ? "允许清单为空（默认 0 个应用）；点击选择应用"
                    : "已允许 " + n + " 个应用：" + csv + "（点击修改）");
        }
    }

    private void buildPrivilegedCaps() {
        SettingsSection sec = page.section("手机与电源能力（需本机逐项确认，默认关闭）");
        addCapSwitch(sec, IconDraw.MOON, "显示电源控制", "允许模型使用真休眠 / 锁屏关屏工具（Shizuku 固定按键命令）", PrivilegedPolicy.CAP_POWER);
        addCapSwitch(sec, IconDraw.INTERRUPT, "返回 / 主页 / 最近任务", "允许模型模拟导航按键；不接收任意键码", PrivilegedPolicy.CAP_NAV);
        addCapSwitch(sec, IconDraw.PLAY, "媒体播放按键", "允许模型发送播放/暂停、下一首、上一首系统媒体键", PrivilegedPolicy.CAP_MEDIA);
        addCapSwitch(sec, IconDraw.VOLUME, "媒体音量控制", "允许模型加/减媒体音量（走系统音量接口；注入音量键在部分 ROM 无效）", PrivilegedPolicy.CAP_VOLUME);
        addCapSwitch(sec, IconDraw.BOLT, "启动允许清单内应用", "仅允许清单内的包名可启动；默认清单为空", PrivilegedPolicy.CAP_APP_LAUNCH);

        allowlistRow = sec.row(IconDraw.LIST, "允许启动的应用清单", "读取中…", true);
        Ui.clickable(allowlistRow, new Runnable() {
            @Override
            public void run() {
                showAppPicker();
            }
        });
        SettingsRow presetRow = sec.row(IconDraw.CHECK, "加入系统「设置」到允许清单", "快速添加系统设置应用，便于先体验清单限制", true);
        Ui.clickable(presetRow, new Runnable() {
            @Override
            public void run() {
                String pkg = ShizukuOps.get(AdvancedSettingsActivity.this).addSystemSettingsToAllowlist();
                Toast2.show(AdvancedSettingsActivity.this, pkg != null ? "已加入允许清单：" + pkg : "未能解析系统设置应用");
                refresh();
            }
        });
        SettingsRow clearRow = sec.row(IconDraw.TRASH, "清空允许清单", "恢复为默认空清单，所有应用启动请求都将被拒绝", true);
        Ui.clickable(clearRow, new Runnable() {
            @Override
            public void run() {
                Prefs.setString(AdvancedSettingsActivity.this, PrivilegedPolicy.PREF_APP_ALLOWLIST, "");
                Toast2.show(AdvancedSettingsActivity.this, "已清空允许清单");
                refresh();
            }
        });
    }

    private void addCapSwitch(SettingsSection sec, int icon, String title, String sub, final String cap) {
        sec.switchRow(icon, title, sub,
                Prefs.getBool(this, PrivilegedPolicy.PREF_CAP_PREFIX + cap, false),
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(AdvancedSettingsActivity.this, PrivilegedPolicy.PREF_CAP_PREFIX + cap, checked);
                        if (!checked && !anyCapEnabled()) {
                            ShizukuOps.get(AdvancedSettingsActivity.this).unbindAll(true);
                        }
                    }
                });
    }

    private boolean anyCapEnabled() {
        String[] caps = {PrivilegedPolicy.CAP_POWER, PrivilegedPolicy.CAP_NAV, PrivilegedPolicy.CAP_MEDIA,
                PrivilegedPolicy.CAP_VOLUME, PrivilegedPolicy.CAP_APP_LAUNCH};
        for (String c : caps) {
            if (Prefs.getBool(this, PrivilegedPolicy.PREF_CAP_PREFIX + c, false)) {
                return true;
            }
        }
        return false;
    }

    private void showAppPicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> apps = getPackageManager().queryIntentActivities(intent, 0);
            Collections.sort(apps, new Comparator<ResolveInfo>() {
                @Override
                public int compare(ResolveInfo a, ResolveInfo b) {
                    CharSequence la = a.loadLabel(getPackageManager());
                    CharSequence lb = b.loadLabel(getPackageManager());
                    return String.valueOf(la).compareTo(String.valueOf(lb));
                }
            });
            final List<String> pkgs = new ArrayList<String>();
            final List<String> labels = new ArrayList<String>();
            String csv = Prefs.getString(this, PrivilegedPolicy.PREF_APP_ALLOWLIST, "");
            final boolean[] checked;
            for (ResolveInfo ri : apps) {
                if (ri.activityInfo == null || ri.activityInfo.packageName == null) continue;
                String pkg = ri.activityInfo.packageName;
                if (pkgs.contains(pkg)) continue;
                pkgs.add(pkg);
                CharSequence lb = ri.loadLabel(getPackageManager());
                labels.add((lb == null ? pkg : lb) + "（" + pkg + "）");
            }
            checked = new boolean[pkgs.size()];
            for (int i = 0; i < pkgs.size(); i++) {
                checked[i] = PrivilegedPolicy.isPackageAllowed(pkgs.get(i), csv);
            }
            new AlertDialog.Builder(this)
                    .setTitle("选择允许启动的应用（仅本机生效）")
                    .setMultiChoiceItems(labels.toArray(new String[0]), checked,
                            new DialogInterface.OnMultiChoiceClickListener() {
                                @Override
                                public void onClick(DialogInterface dialog, int which, boolean isChecked) {
                                    checked[which] = isChecked;
                                }
                            })
                    .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            String next = "";
                            for (int i = 0; i < pkgs.size(); i++) {
                                if (checked[i]) {
                                    next = PrivilegedPolicy.addPackageToCsv(next, pkgs.get(i));
                                }
                            }
                            Prefs.setString(AdvancedSettingsActivity.this, PrivilegedPolicy.PREF_APP_ALLOWLIST, next);
                            refresh();
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
        } catch (Throwable t) {
            Toast2.show(this, "读取桌面应用列表失败，可改用系统设置示例或稍后重试");
        }
    }
}
