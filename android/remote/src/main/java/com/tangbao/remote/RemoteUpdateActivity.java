package com.tangbao.remote;

import android.app.Activity;
import android.os.Bundle;

import com.tangbao.remote.ui.kit.SettingsPage;
import com.tangbao.remote.ui.kit.SettingsRow;
import com.tangbao.remote.ui.kit.SettingsSection;
import com.tangbao.remote.ui.kit.IconDraw;
import com.tangbao.remote.ui.kit.Theme;
import com.tangbao.remote.ui.kit.Toast2;
import com.tangbao.remote.ui.kit.Ui;

/** 遥控器 OTA 页面：检查新版本、查看下载进度、拉起系统安装器确认安装。 */
public class RemoteUpdateActivity extends Activity implements RemoteUpdater.Listener {

    private SettingsRow versionRow;
    private SettingsRow statusRow;
    private SettingsRow installRow;
    private boolean autoChecked;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        RemoteUpdater u = RemoteUpdater.get(this);

        SettingsPage p = new SettingsPage(this, "应用更新");
        setContentView(p);
        SettingsSection sec = p.section("遥控器 OTA 更新");
        versionRow = sec.row(IconDraw.INFO, "当前版本 v" + u.installedVersionName(), "更新包来自 GitHub 同一 Release", false);
        versionRow.iconColor(Theme.ACCENT);
        statusRow = sec.row(IconDraw.BOLT, "更新状态", u.state().message, false);
        statusRow.iconColor(Theme.GREEN);
        Ui.clickable(statusRow, new Runnable() {
            @Override
            public void run() {
                RemoteUpdater.get(RemoteUpdateActivity.this).checkAndDownload();
            }
        });
        Ui.clickable(versionRow, new Runnable() {
            @Override
            public void run() {
                RemoteUpdater.get(RemoteUpdateActivity.this).checkAndDownload();
            }
        });
        installRow = sec.row(IconDraw.PLUS, "安装已下载的更新", "下载并校验通过后点此拉起系统安装器", true);
        installRow.iconColor(Theme.ACCENT);
        Ui.clickable(installRow, new Runnable() {
            @Override
            public void run() {
                installNow();
            }
        });
        p.primaryButton("检查更新", new Runnable() {
            @Override
            public void run() {
                RemoteUpdater.get(RemoteUpdateActivity.this).checkAndDownload();
            }
        });
        p.note("遥控器只挑选 Release 里的 tangbao-remote-v<版本>.apk（不会下成音箱包），下载后自动校验大小、SHA-256、包名、版本码与签名证书。安装仍需系统确认。");

        if (!autoChecked) {
            autoChecked = true;
            u.checkAndDownload();
        }
        refresh();
    }

    private void installNow() {
        RemoteUpdater u = RemoteUpdater.get(this);
        String err = u.installDownloaded(this);
        if (err != null) {
            Toast2.show(this, err);
            statusRow.subtitle(err);
        } else {
            statusRow.subtitle("已拉起系统安装器，请在系统页面确认安装");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        RemoteUpdater.get(this).addListener(this);
        String r = RemoteUpdater.get(this).resumePendingInstall(this);
        if (r != null) {
            Toast2.show(this, r);
        }
        refresh();
    }

    @Override
    protected void onPause() {
        RemoteUpdater.get(this).removeListener(this);
        super.onPause();
    }

    @Override
    public void onChanged() {
        refresh();
    }

    private void refresh() {
        RemoteUpdater.State s = RemoteUpdater.get(this).state();
        if (statusRow != null) {
            statusRow.subtitle(s.message + (s.checking || s.downloading ? "" : "（点此重新检查）"));
        }
        if (installRow != null) {
            installRow.subtitle(s.downloaded ? "安装包已下载校验通过 · 点击安装" : "下载并校验通过后点此拉起系统安装器");
        }
    }
}
