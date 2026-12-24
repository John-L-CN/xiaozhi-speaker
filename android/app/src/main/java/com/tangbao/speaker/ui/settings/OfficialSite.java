package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;

import com.tangbao.speaker.ui.kit.Toast2;

/** 只启动浏览器提供的 Custom Tab。没有回调、脚本桥或音箱配置读写。 */
enum OfficialSite {
    DOUBAO("登录豆包官网", "https://www.doubao.com/login"),
    DEEPSEEK("登录 DeepSeek 官网", "https://chat.deepseek.com/sign_in");

    private static final String SERVICE = "android.support.customtabs.action.CustomTabsService";
    private static final String SESSION = "android.support.customtabs.extra.SESSION";
    final String title;
    final String url;

    OfficialSite(String title, String url) {
        this.title = title;
        this.url = url;
    }

    void open(Activity host) {
        PackageManager pm = host.getPackageManager();
        Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addCategory(Intent.CATEGORY_BROWSABLE);
        // 只允许默认浏览器或 Chrome 处理，不交给网站深链或旧的内置登录页。
        Intent generic = new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/"))
                .addCategory(Intent.CATEGORY_BROWSABLE);
        android.content.ComponentName browser = generic.resolveActivity(pm);
        String preferred = browser == null ? null : browser.getPackageName();
        String provider = supportsTabs(pm, preferred) ? preferred : "com.android.chrome";
        if (!supportsTabs(pm, provider)) {
            if (isDisabled(pm, provider)) {
                new AlertDialog.Builder(host)
                        .setTitle("Chrome 已停用")
                        .setMessage("请在应用设置里点“启用”，更新浏览器后返回这里重试。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("打开应用设置", (dialog, which) -> {
                            try {
                                host.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.fromParts("package", provider, null)));
                            } catch (ActivityNotFoundException | SecurityException e) {
                                Toast2.show(host, "请在系统设置的应用列表里启用 Chrome");
                            }
                        }).show();
                return;
            }
            Toast2.show(host, "请先安装或更新支持应用内标签页的浏览器，例如 Chrome");
            return;
        }
        // Android Custom Tabs 协议：空 SESSION 表示独立标签页，不建立应用通信通道。
        Bundle extras = new Bundle();
        extras.putBinder(SESSION, null);
        try {
            host.startActivity(view.setPackage(provider).putExtras(extras));
        } catch (ActivityNotFoundException | SecurityException e) {
            Toast2.show(host, "无法打开官网，请检查系统浏览器是否已启用");
        }
    }

    private static boolean supportsTabs(PackageManager pm, String name) {
        return name != null && pm.resolveService(new Intent(SERVICE).setPackage(name), 0) != null;
    }

    private static boolean isDisabled(PackageManager pm, String name) {
        try {
            return !pm.getApplicationInfo(name, 0).enabled;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }
}
