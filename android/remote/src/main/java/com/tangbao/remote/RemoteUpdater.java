package com.tangbao.remote;

import android.annotation.TargetApi;
import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 遥控器应用内 OTA：读取本仓库 GitHub latest Release 中的 tangbao-remote-v<版本>.apk，
 * 多镜像下载 + SHA-256/大小/包名/版本码/签名证书校验，最后交给系统安装器确认安装。
 */
public final class RemoteUpdater {

    public interface Listener {
        void onChanged();
    }

    public static final class State {
        public volatile boolean checking;
        public volatile boolean downloading;
        public volatile boolean updateAvailable;
        public volatile boolean downloaded;
        public volatile int progress;
        public volatile long downloadedBytes;
        public volatile long totalBytes;
        public volatile String message = "尚未检查更新";
        public volatile String error = "";
        public volatile String mirror = "";
        public volatile String installedVersion = "";
    }

    private static final String APK_MIME = "application/vnd.android.package-archive";
    private static final String SP = "tangbao_remote_ota";
    private static final String KEY_PENDING_INSTALL_PERM = "pending_install_perm";

    private static volatile RemoteUpdater instance;
    private final Context app;
    private final State state = new State();
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<Listener> listeners = new CopyOnWriteArrayList<Listener>();
    private final Object opLock = new Object();
    private volatile RemoteUpdatePolicy.Info info;
    private volatile File downloadedFile;
    private volatile boolean pendingInstallPerm;

    private RemoteUpdater(Context c) {
        app = c.getApplicationContext();
        state.installedVersion = installedVersionName();
        pendingInstallPerm = sp().getBoolean(KEY_PENDING_INSTALL_PERM, false);
    }

    public static synchronized RemoteUpdater get(Context c) {
        if (instance == null) {
            instance = new RemoteUpdater(c.getApplicationContext());
        }
        return instance;
    }

    public State state() {
        return state;
    }

    public void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) {
            listeners.add(l);
        }
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void notifyListeners() {
        ui.post(new Runnable() {
            @Override
            public void run() {
                for (Listener l : listeners) {
                    try {
                        l.onChanged();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    private SharedPreferences sp() {
        return app.getSharedPreferences(SP, Context.MODE_PRIVATE);
    }

    public String installedVersionName() {
        try {
            return app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "0";
        }
    }

    /** 后台检查最新 Release；有新版自动下载（与音箱自动更新体验一致）。 */
    public void checkAndDownload() {
        synchronized (opLock) {
            if (state.checking || state.downloading) {
                return;
            }
            state.checking = true;
            state.downloading = false;
            state.error = "";
            state.progress = 0;
            state.downloaded = false;
            state.message = "正在检查遥控器更新…";
        }
        state.installedVersion = installedVersionName();
        notifyListeners();
        exec.execute(new Runnable() {
            @Override
            public void run() {
                checkAndDownloadSync();
            }
        });
    }

    private void checkAndDownloadSync() {
        String lastErr = "检查失败";
        RemoteUpdatePolicy.Info found = null;
        int mirrorUsed = 0;
        String mirrorName = "";
        boolean releaseWithoutRemote = false;

        for (int i = 0; i < RemoteUpdatePolicy.MIRRORS.length; i++) {
            try {
                JSONObject json = fetchLatestJson(i);
                RemoteUpdatePolicy.Info parsed = RemoteUpdatePolicy.parseInfo(json);
                found = parsed;
                mirrorUsed = i;
                mirrorName = RemoteUpdatePolicy.MIRROR_NAMES[i];
                if (parsed == null) {
                    releaseWithoutRemote = true;
                }
                break;
            } catch (Throwable t) {
                lastErr = describe(t);
            }
        }

        synchronized (opLock) {
            state.checking = false;
            state.mirror = mirrorName;
            if (found == null) {
                state.updateAvailable = false;
                state.message = releaseWithoutRemote
                        ? "最新 Release 未附带遥控器更新包（当前 v" + state.installedVersion + "）"
                        : "检查更新失败：" + lastErr;
                if (!releaseWithoutRemote) {
                    state.error = lastErr;
                }
                notifyListeners();
                return;
            }
            state.installedVersion = installedVersionName();
            if (!found.isNewerThan(state.installedVersion)) {
                state.updateAvailable = false;
                state.message = "已是最新版本 v" + state.installedVersion + "（最新包 v" + found.version + "）";
                notifyListeners();
                return;
            }
            info = found;
            state.updateAvailable = true;
            state.downloading = true;
            state.progress = 0;
            state.message = "发现 v" + found.version + "，正在通过 " + mirrorName + " 下载…";
        }
        notifyListeners();
        downloadSync(found, mirrorUsed);
    }

    public void downloadAgain() {
        RemoteUpdatePolicy.Info target = info;
        if (target == null) {
            checkAndDownload();
            return;
        }
        synchronized (opLock) {
            if (state.checking || state.downloading) {
                return;
            }
            state.downloading = true;
            state.downloaded = false;
            state.progress = 0;
            state.error = "";
            state.message = "正在重新下载 v" + target.version + "…";
        }
        notifyListeners();
        exec.execute(new Runnable() {
            @Override
            public void run() {
                downloadSync(target, 0);
            }
        });
    }

    private void downloadSync(RemoteUpdatePolicy.Info target, int startMirror) {
        String lastErr = "下载失败";
        for (int k = 0; k < RemoteUpdatePolicy.MIRRORS.length; k++) {
            final int idx = (startMirror + k) % RemoteUpdatePolicy.MIRRORS.length;
            String urlStr = RemoteUpdatePolicy.downloadUrl(idx, target.downloadUrl);
            File dir = updatesDir(app);
            File part = new File(dir, target.assetName + ".part");
            File out = new File(dir, target.assetName);
            synchronized (opLock) {
                state.mirror = RemoteUpdatePolicy.MIRROR_NAMES[idx];
                state.message = "正在通过 " + state.mirror + " 下载 v" + target.version + "…";
            }
            notifyListeners();
            try {
                RemoteDownload.downloadVerified(new URL(urlStr), part, out, target.size, target.digest,
                        new RemoteDownload.Progress() {
                            private long lastPost;
                            @Override
                            public void onProgress(long doneBytes, long totalBytes) {
                                long now = System.currentTimeMillis();
                                if (now - lastPost < 250L && doneBytes < totalBytes) {
                                    return;
                                }
                                lastPost = now;
                                synchronized (opLock) {
                                    state.downloadedBytes = doneBytes;
                                    state.totalBytes = totalBytes > 0 ? totalBytes : target.size;
                                    state.progress = totalBytes > 0 ? (int) Math.min(100L, doneBytes * 100L / totalBytes) : 0;
                                    state.message = String.format(Locale.US, "正在下载 v%s %d%%", target.version, state.progress);
                                }
                                notifyListeners();
                            }
                        });
                String apkErr = validateApk(app, out);
                if (apkErr != null) {
                    // 包名/签名/版本码不符不是换镜像能解决的，立即停止下载重试
                    //noinspection ResultOfMethodCallIgnored
                    out.delete();
                    throw new NonRetryableException(apkErr);
                }
                synchronized (opLock) {
                    state.downloading = false;
                    state.downloaded = true;
                    state.progress = 100;
                    state.downloadedBytes = out.length();
                    state.totalBytes = out.length();
                    state.message = "v" + target.version + " 已下载并校验通过，点击安装";
                    state.error = "";
                    downloadedFile = out;
                }
                notifyListeners();
                return;
            } catch (NonRetryableException nre) {
                synchronized (opLock) {
                    state.downloading = false;
                    state.downloaded = false;
                    state.error = nre.getMessage();
                    state.message = "安装包校验未通过：" + nre.getMessage();
                }
                notifyListeners();
                return;
            } catch (Throwable t) {
                lastErr = describe(t);
            }
        }
        synchronized (opLock) {
            state.downloading = false;
            state.downloaded = false;
            state.error = lastErr;
            state.message = "下载失败：" + lastErr;
        }
        notifyListeners();
    }

    private static final class NonRetryableException extends IOException {
        NonRetryableException(String m) {
            super(m);
        }
    }

    private static JSONObject fetchLatestJson(int mirrorIndex) throws IOException {
        HttpURLConnection c = null;
        try {
            URL u = new URL(RemoteUpdatePolicy.apiUrl(mirrorIndex) + "?t=" + System.currentTimeMillis());
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(18000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", "tangbao-remote-ota");
            c.setRequestProperty("Accept", "application/vnd.github+json");
            int code = c.getResponseCode();
            if (code != 200) {
                throw new IOException("HTTP " + code);
            }
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 2 * 1024 * 1024) {
                    in.close();
                    throw new IOException("Release 元数据过大");
                }
            }
            in.close();
            try {
                return new JSONObject(bos.toString("UTF-8"));
            } catch (org.json.JSONException je) {
                throw new IOException("Release JSON 解析失败", je);
            }
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    public String installDownloaded(Activity host) {
        File f = downloadedFile;
        if (f == null || !f.isFile()) {
            return "还没有已下载校验的安装包";
        }
        Context launcher = host != null ? host : app;
        if (Build.VERSION.SDK_INT >= 26 && !Api26.canRequestPackageInstalls(app)) {
            try {
                pendingInstallPerm = true;
                sp().edit().putBoolean(KEY_PENDING_INSTALL_PERM, true).apply();
                Intent perm = Api26.unknownSourcesIntent(app);
                if (host == null) {
                    perm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                }
                launcher.startActivity(perm);
                return "请在系统设置中允许「安装未知应用」，返回后自动继续安装";
            } catch (Throwable t) {
                pendingInstallPerm = false;
                sp().edit().putBoolean(KEY_PENDING_INSTALL_PERM, false).apply();
                return "打开安装权限设置失败";
            }
        }
        pendingInstallPerm = false;
        sp().edit().putBoolean(KEY_PENDING_INSTALL_PERM, false).apply();

        Uri uri = Build.VERSION.SDK_INT >= 24
                ? UpdateFileProvider.uriFor(app, f)
                : Uri.fromFile(f);
        grantReadToInstallers(uri, Intent.ACTION_VIEW);
        grantReadToInstallers(uri, Intent.ACTION_INSTALL_PACKAGE);
        if (tryStartInstaller(launcher, host == null, uri, Intent.ACTION_VIEW)) {
            return null;
        }
        if (tryStartInstaller(launcher, host == null, uri, Intent.ACTION_INSTALL_PACKAGE)) {
            return null;
        }
        return "启动系统安装器失败";
    }

    public String resumePendingInstall(Activity host) {
        if (!pendingInstallPerm) {
            return null;
        }
        if (Build.VERSION.SDK_INT >= 26 && !Api26.canRequestPackageInstalls(app)) {
            return null;
        }
        pendingInstallPerm = false;
        sp().edit().putBoolean(KEY_PENDING_INSTALL_PERM, false).apply();
        return installDownloaded(host);
    }

    private void grantReadToInstallers(Uri uri, String action) {
        try {
            PackageManager pm = app.getPackageManager();
            Intent probe = new Intent(action);
            probe.setDataAndType(uri, APK_MIME);
            List<android.content.pm.ResolveInfo> handlers = pm.queryIntentActivities(probe, 0);
            for (android.content.pm.ResolveInfo ri : handlers) {
                try {
                    app.grantUriPermission(ri.activityInfo.packageName, uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean tryStartInstaller(Context launcher, boolean newTask, Uri uri, String action) {
        try {
            Intent i = new Intent(action);
            i.setDataAndType(uri, APK_MIME);
            i.setClipData(ClipData.newRawUri("apk", uri));
            int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION;
            if (newTask) flags |= Intent.FLAG_ACTIVITY_NEW_TASK;
            i.addFlags(flags);
            launcher.startActivity(i);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    static File updatesDir(Context c) {
        File d = new File(c.getApplicationContext().getFilesDir(), "updates");
        if (!d.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        }
        return d;
    }

    private static String validateApk(Context c, File file) {
        try {
            PackageManager pm = c.getPackageManager();
            int flags = Build.VERSION.SDK_INT >= 28 ? Api28.signatureFlags() : PackageManager.GET_SIGNATURES;
            PackageInfo current = pm.getPackageInfo(c.getPackageName(), flags);
            PackageInfo archive = pm.getPackageArchiveInfo(file.getAbsolutePath(), flags);
            if (archive == null || archive.applicationInfo == null) {
                return "安装包解析失败";
            }
            if (!c.getPackageName().equals(archive.packageName)) {
                return "安装包包名与当前应用不一致";
            }
            if (versionCode(archive) <= versionCode(current)) {
                return "安装包版本不高于当前版本";
            }
            byte[] a = signerDigest(current);
            byte[] b = signerDigest(archive);
            if (a == null || b == null || !MessageDigest.isEqual(a, b)) {
                return "安装包签名与当前应用不一致";
            }
            return null;
        } catch (Throwable t) {
            return "安装包校验异常";
        }
    }

    private static long versionCode(PackageInfo pi) {
        return Build.VERSION.SDK_INT >= 28 ? Api28.longVersionCode(pi) : (long) pi.versionCode;
    }

    private static byte[] signerDigest(PackageInfo pi) throws Exception {
        Signature[] signatures;
        if (Build.VERSION.SDK_INT >= 28) {
            signatures = Api28.signatures(pi);
        } else {
            signatures = pi.signatures;
        }
        if (signatures == null || signatures.length == 0) {
            return null;
        }
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(signatures[0].toByteArray());
        return md.digest();
    }

    private static String describe(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        return m == null || m.isEmpty() ? t.getClass().getSimpleName() : m;
    }

    @TargetApi(28)
    private static final class Api28 {
        static int signatureFlags() {
            return PackageManager.GET_SIGNING_CERTIFICATES;
        }
        static long longVersionCode(PackageInfo pi) {
            return pi.getLongVersionCode();
        }
        static Signature[] signatures(PackageInfo pi) {
            SigningInfo info = pi.signingInfo;
            return info == null ? null : info.getApkContentsSigners();
        }
    }

    @TargetApi(26)
    private static final class Api26 {
        static boolean canRequestPackageInstalls(Context c) {
            return c.getPackageManager().canRequestPackageInstalls();
        }
        static Intent unknownSourcesIntent(Context c) {
            Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
            i.setData(Uri.parse("package:" + c.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            return i;
        }
    }
}
