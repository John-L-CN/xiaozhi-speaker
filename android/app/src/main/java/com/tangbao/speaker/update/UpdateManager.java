package com.tangbao.speaker.update;

import android.annotation.TargetApi;
import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.util.Logs;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * 应用自动更新：通过 GitHub 国内镜像读取 Release，按设备 ABI 下载 APK，
 * 校验通过后交给系统安装器确认安装。
 *
 * <p>网络、下载与校验全部在单线程后台执行；UI 通过 {@link Listener} 拿状态，
 * 回调固定派发到主线程。Release 元数据与已下载安装包会落盘，进程重启后仍可安装。
 */
public final class UpdateManager {

    private static final String TAG = "XZUpdate";
    private static final String SP = "tangbao_update";
    private static final String KEY_LAST_CHECK = "last_check";
    private static final String KEY_LAST_ATTEMPT = "last_attempt";
    private static final String KEY_LAST_MIRROR = "last_mirror";
    private static final String KEY_INFO = "pending_info";
    private static final String KEY_FILE = "pending_file";
    private static final String KEY_PENDING_INSTALL_PERM = "pending_install_perm";
    private static final String APK_MIME = "application/vnd.android.package-archive";
    private static final int MAX_API_BYTES = 2 * 1024 * 1024;
    private static final long RETRY_INTERVAL_MS = 10L * 60L * 1000L;
    /** 常驻进程每 6 小时醒一次检查节流窗口，真实网络检查仍受 24 小时间隔约束。 */
    private static final long RECHECK_TICK_MS = 6L * 60L * 60L * 1000L;

    public interface Listener {
        void onUpdateChanged(State state);
    }

    /** 一个 Release 里挑选出的更新包信息（不可变，可持久化）。 */
    public static final class UpdateInfo {
        public final String version;
        public final String tag;
        public final String title;
        public final String htmlUrl;
        public final String assetName;
        public final String downloadUrl;
        public final long size;
        public final String digest;

        UpdateInfo(String version, String tag, String title, String htmlUrl,
                   String assetName, String downloadUrl, long size, String digest) {
            this.version = version;
            this.tag = tag;
            this.title = title;
            this.htmlUrl = htmlUrl;
            this.assetName = assetName;
            this.downloadUrl = downloadUrl;
            this.size = size;
            this.digest = digest;
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("version", version);
                o.put("tag", tag);
                o.put("title", title);
                o.put("htmlUrl", htmlUrl);
                o.put("assetName", assetName);
                o.put("downloadUrl", downloadUrl);
                o.put("size", size);
                o.put("digest", digest);
            } catch (JSONException ignored) {
            }
            return o;
        }

        static UpdateInfo fromJson(JSONObject o) {
            if (o == null) {
                return null;
            }
            String version = o.optString("version", "");
            String assetName = o.optString("assetName", "");
            String downloadUrl = o.optString("downloadUrl", "");
            if (version.length() == 0 || !isSafeFileName(assetName)
                    || !downloadUrl.startsWith("https://github.com/")) {
                return null;
            }
            return new UpdateInfo(version, o.optString("tag", ""), o.optString("title", ""),
                    o.optString("htmlUrl", ""), assetName, downloadUrl,
                    o.optLong("size", -1L), o.optString("digest", ""));
        }
    }

    /** 可被 UI 直接读取的当前更新状态。 */
    public static final class State {
        public volatile boolean checking;
        public volatile boolean downloading;
        public volatile boolean updateAvailable;
        public volatile boolean downloaded;
        public volatile int progress;
        public volatile long downloadedBytes;
        public volatile long totalBytes;
        public volatile long lastChecked;
        public volatile String message = "尚未检查更新";
        public volatile String error;
        public volatile String mirror;
        public volatile String installedVersion = "";
        public volatile UpdateInfo info;
        public volatile File apk;
    }

    private static volatile UpdateManager singleton;

    private final Context app;
    private final SharedPreferences sp;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io;
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<Listener>();
    private final Object opLock = new Object();
    private final State state = new State();
    private final Runnable periodicCheck = new Runnable() {
        @Override
        public void run() {
            try {
                autoCheck();
            } catch (Throwable t) {
                Logs.w(TAG, "定时自动更新检查异常", t);
            }
            main.postDelayed(this, RECHECK_TICK_MS);
        }
    };
    private volatile boolean pendingInstallPermission;

    private UpdateManager(Context c) {
        app = c.getApplicationContext();
        sp = app.getSharedPreferences(SP, Context.MODE_PRIVATE);
        io = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "xz-update");
                t.setDaemon(true);
                return t;
            }
        });
        state.installedVersion = readVersionName(app);
        state.lastChecked = sp.getLong(KEY_LAST_CHECK, 0L);
        pendingInstallPermission = sp.getBoolean(KEY_PENDING_INSTALL_PERM, false);
        loadPending();
        if (state.lastChecked > 0L && !state.updateAvailable) {
            state.message = "已是最新版本 v" + state.installedVersion;
        }
        // 音箱常驻数周时仅靠进程启动检查会错过新版本；用主线程定时器覆盖长驻场景
        main.postDelayed(periodicCheck, RECHECK_TICK_MS);
    }

    public static UpdateManager get(Context c) {
        UpdateManager m = singleton;
        if (m == null) {
            synchronized (UpdateManager.class) {
                m = singleton;
                if (m == null) {
                    m = new UpdateManager(c);
                    singleton = m;
                }
            }
        }
        return m;
    }

    public State getState() {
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

    /** 启动/回到应用时调用：按 24h 间隔静默同步 Release，并自动下载。 */
    public void autoCheck() {
        if (!Prefs.getBool(app, "update.enabled", true) || isDebuggable(app)) {
            return;
        }
        final long now = System.currentTimeMillis();
        UpdateInfo info;
        int mirror;
        boolean startDownload = false;
        synchronized (opLock) {
            if (state.checking || state.downloading) {
                return;
            }
            if (state.updateAvailable && !state.downloaded && state.info != null) {
                long attempt = sp.getLong(KEY_LAST_ATTEMPT, 0L);
                if (now - attempt >= RETRY_INTERVAL_MS) {
                    info = state.info;
                    mirror = sp.getInt(KEY_LAST_MIRROR, 0);
                    state.downloading = true;
                    state.error = null;
                    state.message = "正在下载 v" + info.version + "…";
                    startDownload = true;
                } else {
                    return;
                }
            } else {
                long last = sp.getLong(KEY_LAST_CHECK, 0L);
                if (last > 0L && now - last < UpdatePolicy.AUTO_CHECK_INTERVAL_MS) {
                    return;
                }
                state.checking = true;
                state.error = null;
                state.message = "正在后台同步 GitHub Release…";
                info = null;
                mirror = 0;
            }
        }
        notifyChanged();
        if (startDownload) {
            final UpdateInfo target = info;
            final int idx = mirror;
            io.execute(new Runnable() {
                @Override
                public void run() {
                    download(target, idx);
                }
            });
        } else {
            io.execute(new Runnable() {
                @Override
                public void run() {
                    doCheck();
                }
            });
        }
    }

    /** 设置页「检查更新」：忽略 24h 节流，立即同步并下载。 */
    public void checkNow() {
        synchronized (opLock) {
            if (state.checking || state.downloading) {
                return;
            }
            state.checking = true;
            state.downloading = false;
            state.error = null;
            state.message = "正在通过国内镜像同步 GitHub Release…";
        }
        notifyChanged();
        io.execute(new Runnable() {
            @Override
            public void run() {
                doCheck();
            }
        });
    }

    /**
     * 交给系统安装器安装已下载 APK（兼容旧的无参调用）。
     *
     * @return null 表示已成功拉起安装器；否则返回给用户看的提示文本。
     */
    public String installDownloaded() {
        return installDownloaded(null);
    }

    /**
     * 交给系统安装器安装已下载 APK。
     *
     * <p>优先使用前台 {@link Activity} 上下文 + {@link Intent#ACTION_VIEW}（API 29 起
     * {@code ACTION_INSTALL_PACKAGE} 已废弃，部分国产 ROM 会静默吞掉而不抛异常）；
     * 并显式向解析到的安装器授予 content URI 读权限。
     *
     * @param host 当前前台 Activity（可为 null，回退 Application Context）
     * @return null 表示已成功拉起安装器；否则返回给用户看的提示文本。
     */
    public String installDownloaded(Activity host) {
        final File file;
        synchronized (opLock) {
            file = state.apk;
        }
        if (file == null || !file.isFile()) {
            return "安装包尚未下载";
        }
        final Context launcher = host != null ? host : app;
        if (Build.VERSION.SDK_INT >= 26 && !Api26.canRequestPackageInstalls(app)) {
            try {
                setPendingInstallPermission(true);
                Intent permIntent = Api26.unknownSourcesIntent(app);
                if (host != null) {
                    permIntent.setFlags(0);
                }
                launcher.startActivity(permIntent);
                return "请在系统设置中允许“安装未知应用”，返回后继续安装";
            } catch (Throwable t) {
                setPendingInstallPermission(false);
                Logs.w(TAG, "打开安装权限设置失败", t);
                return "打开安装权限设置失败";
            }
        }
        setPendingInstallPermission(false);
        Uri uri = Build.VERSION.SDK_INT >= 24
                ? UpdateFileProvider.uriFor(app, file)
                : Uri.fromFile(file);
        grantInstallerReadPermission(uri, Intent.ACTION_VIEW);
        grantInstallerReadPermission(uri, Intent.ACTION_INSTALL_PACKAGE);
        if (tryLaunchInstaller(launcher, host == null, uri, Intent.ACTION_VIEW)) {
            Logs.i(TAG, "已通过 ACTION_VIEW 拉起系统安装器: " + file.getName());
            return null;
        }
        if (tryLaunchInstaller(launcher, host == null, uri, Intent.ACTION_INSTALL_PACKAGE)) {
            Logs.i(TAG, "已通过 ACTION_INSTALL_PACKAGE 拉起系统安装器: " + file.getName());
            return null;
        }
        return "启动系统安装器失败";
    }

    private void grantInstallerReadPermission(Uri uri, String action) {
        // 部分 ROM 的包安装器不会继承 Intent 上的临时 URI 授权，显式授予读权限兜底。
        try {
            PackageManager pm = app.getPackageManager();
            Intent probe = new Intent(action);
            probe.setDataAndType(uri, APK_MIME);
            List<android.content.pm.ResolveInfo> handlers = pm.queryIntentActivities(probe, 0);
            for (int k = 0; k < handlers.size(); k++) {
                try {
                    String pkg = handlers.get(k).activityInfo.packageName;
                    app.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean tryLaunchInstaller(Context launcher, boolean newTask, Uri uri, String action) {
        try {
            Intent i = new Intent(action);
            i.setDataAndType(uri, APK_MIME);
            i.setClipData(ClipData.newRawUri("apk", uri));
            int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION;
            if (newTask) {
                flags |= Intent.FLAG_ACTIVITY_NEW_TASK;
            }
            i.addFlags(flags);
            launcher.startActivity(i);
            return true;
        } catch (Throwable t) {
            Logs.w(TAG, action + " 拉起安装器失败", t);
            return false;
        }
    }

    private void setPendingInstallPermission(boolean pending) {
        pendingInstallPermission = pending;
        sp.edit().putBoolean(KEY_PENDING_INSTALL_PERM, pending).apply();
    }

    /**
     * 从“安装未知应用”设置页返回时调用：权限已放开则自动继续拉起安装器。
     */
    public String resumePendingInstall() {
        return resumePendingInstall(null);
    }

    public String resumePendingInstall(Activity host) {
        if (!pendingInstallPermission) {
            return null;
        }
        if (Build.VERSION.SDK_INT >= 26 && !Api26.canRequestPackageInstalls(app)) {
            return null;
        }
        setPendingInstallPermission(false);
        if (!state.downloaded) {
            return null;
        }
        return installDownloaded(host);
    }

    // ------------------------------------------------------------------ 检查

    private static final class FetchResult {
        final UpdateInfo info;
        final int mirrorIndex;
        final String mirrorName;

        FetchResult(UpdateInfo info, int mirrorIndex, String mirrorName) {
            this.info = info;
            this.mirrorIndex = mirrorIndex;
            this.mirrorName = mirrorName;
        }
    }

    private void doCheck() {
        FetchResult result;
        try {
            result = fetchLatest();
        } catch (Throwable t) {
            failCheck(t);
            return;
        }
        final long now = System.currentTimeMillis();
        sp.edit().putLong(KEY_LAST_CHECK, now).apply();

        if (isDebuggable(app)) {
            synchronized (opLock) {
                state.checking = false;
                state.downloading = false;
                state.error = null;
                state.lastChecked = now;
                state.mirror = result.mirrorName;
                state.updateAvailable = false;
                state.info = null;
                state.message = "调试版使用独立包名，不参与自动覆盖安装";
            }
            notifyChanged();
            Logs.i(TAG, "调试版跳过自动更新: latest=" + result.info.version);
            return;
        }

        if (!UpdatePolicy.isNewer(result.info.tag, state.installedVersion)) {
            synchronized (opLock) {
                clearPendingLocked();
                state.info = null;
                state.updateAvailable = false;
                state.downloaded = false;
                state.apk = null;
                state.progress = 0;
                state.downloadedBytes = 0L;
                state.totalBytes = 0L;
                state.checking = false;
                state.downloading = false;
                state.error = null;
                state.mirror = result.mirrorName;
                state.lastChecked = now;
                state.message = "已是最新版本 v" + state.installedVersion;
            }
            Logs.i(TAG, "已是最新版本: installed=" + state.installedVersion
                    + " latest=" + result.info.version + " mirror=" + result.mirrorName);
            notifyChanged();
            return;
        }

        final UpdateInfo info = result.info;
        final File target = apkFile(info);
        final File part = partFile(info);
        boolean already = false;
        synchronized (opLock) {
            state.lastChecked = now;
            state.mirror = result.mirrorName;
            state.info = info;
            state.updateAvailable = true;
            state.error = null;
            savePendingInfoLocked(info);
            if (target.isFile() && target.length() > 0
                    && (info.size <= 0 || target.length() == info.size)) {
                state.downloaded = true;
                state.apk = target;
                state.progress = 100;
                state.downloadedBytes = target.length();
                state.totalBytes = target.length();
                state.checking = false;
                state.downloading = false;
                state.message = "v" + info.version + " 已下载，点击安装";
                savePendingFileLocked(target.getName());
                already = true;
            } else {
                cleanOtherFilesLocked(info.assetName);
                state.downloaded = false;
                state.apk = null;
                state.progress = 0;
                state.downloadedBytes = part.isFile() ? part.length() : 0L;
                state.totalBytes = info.size > 0 ? info.size : 0L;
                state.checking = false;
                state.downloading = true;
                state.message = "发现 v" + info.version + "，准备通过国内镜像下载…";
            }
        }
        notifyChanged();
        if (already) {
            Logs.i(TAG, "已存在完整更新包: " + target.getAbsolutePath());
            UpdateNotifier.notifyReady(app, info.version);
            return;
        }
        download(info, result.mirrorIndex);
    }

    private FetchResult fetchLatest() throws IOException {
        IOException last = null;
        int start = sp.getInt(KEY_LAST_MIRROR, 0);
        if (start < 0 || start >= UpdatePolicy.mirrorCount()) {
            start = 0;
        }
        for (int k = 0; k < UpdatePolicy.mirrorCount(); k++) {
            int idx = (start + k) % UpdatePolicy.mirrorCount();
            try {
                UpdateInfo info = fetchFromMirror(idx);
                sp.edit().putInt(KEY_LAST_MIRROR, idx).apply();
                return new FetchResult(info, idx, UpdatePolicy.mirrorName(idx));
            } catch (Throwable t) {
                last = asIOException(t);
                Logs.w(TAG, "镜像 " + UpdatePolicy.mirrorName(idx) + " 检查失败: " + describe(t));
            }
        }
        throw last != null ? last : new IOException("检查更新失败");
    }

    private UpdateInfo fetchFromMirror(int mirrorIndex) throws IOException {
        HttpURLConnection c = null;
        try {
            URL u = new URL(UpdatePolicy.apiUrl(mirrorIndex) + "?t=" + System.currentTimeMillis());
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(18000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", userAgent());
            c.setRequestProperty("Accept", "application/vnd.github+json");
            c.setRequestProperty("Accept-Encoding", "identity");
            int code = c.getResponseCode();
            if (code != 200) {
                throw new IOException("HTTP " + code);
            }
            String body = readLimited(c.getInputStream(), MAX_API_BYTES);
            JSONObject root = new JSONObject(body);
            if (root.optBoolean("draft", false) || root.optBoolean("prerelease", false)) {
                throw new IOException("最新 Release 不是正式版");
            }
            String tag = root.optString("tag_name", "");
            String version = UpdatePolicy.normalizeVersion(tag);
            if (version.length() == 0) {
                throw new IOException("Release 缺少版本号");
            }
            JSONArray assets = root.optJSONArray("assets");
            JSONObject asset = UpdatePolicy.pickAsset(assets, deviceAbis(),
                    "full".equals(com.tangbao.speaker.BuildConfig.FLAVOR));
            if (asset == null) {
                throw new IOException("Release 中没有适配本机架构的 APK");
            }
            String assetName = asset.optString("name", "");
            String downloadUrl = asset.optString("browser_download_url", "");
            if (!isSafeFileName(assetName)) {
                throw new IOException("Release 资产文件名不合法");
            }
            if (!downloadUrl.startsWith("https://github.com/")) {
                throw new IOException("Release 资产地址不是 GitHub");
            }
            long size = asset.optLong("size", -1L);
            if (size <= 0L) {
                size = -1L;
            }
            String digest = asset.optString("digest", "");
            if (digest.toLowerCase(Locale.US).startsWith("sha256:")) {
                digest = digest.substring(7).trim().toLowerCase(Locale.US);
            } else {
                digest = "";
            }
            String title = root.optString("name", "");
            if (title.length() == 0) {
                title = tag;
            }
            return new UpdateInfo(version, tag, title, root.optString("html_url", ""),
                    assetName, downloadUrl, size, digest);
        } catch (JSONException e) {
            throw new IOException("Release 数据解析失败", e);
        } finally {
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void failCheck(Throwable t) {
        synchronized (opLock) {
            state.checking = false;
            state.downloading = false;
            state.error = "检查更新失败：" + describe(t);
            if (!state.downloaded) {
                state.message = "检查更新失败，可点击重试";
            }
        }
        Logs.w(TAG, "检查更新失败", t);
        notifyChanged();
    }

    // ------------------------------------------------------------------ 下载与校验

    private void download(final UpdateInfo info, int preferredMirror) {
        final File dir = updatesDir(app);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            failDownload("创建更新目录失败");
            return;
        }
        final File target = apkFile(info);
        final File part = partFile(info);
        sp.edit().putLong(KEY_LAST_ATTEMPT, System.currentTimeMillis()).apply();
        int start = preferredMirror;
        if (start < 0 || start >= UpdatePolicy.mirrorCount()) {
            start = 0;
        }
        Throwable last = null;
        for (int k = 0; k < UpdatePolicy.mirrorCount(); k++) {
            int idx = (start + k) % UpdatePolicy.mirrorCount();
            String mirrorName = UpdatePolicy.mirrorName(idx);
            try {
                synchronized (opLock) {
                    state.mirror = mirrorName;
                    state.message = "正在通过 " + mirrorName + " 下载 v" + info.version + "…";
                    state.error = null;
                }
                notifyChanged();
                String url = UpdatePolicy.downloadUrl(idx, info.downloadUrl);
                fetchToFile(url, part, info, mirrorName);
                verifyDownloaded(part, info);
                if (target.exists() && !target.delete()) {
                    Logs.w(TAG, "删除旧安装包失败: " + target);
                }
                if (!part.renameTo(target)) {
                    copyFile(part, target);
                    if (!part.delete()) {
                        part.deleteOnExit();
                    }
                }
                sp.edit().putInt(KEY_LAST_MIRROR, idx).apply();
                synchronized (opLock) {
                    state.downloading = false;
                    state.checking = false;
                    state.downloaded = true;
                    state.updateAvailable = true;
                    state.apk = target;
                    state.info = info;
                    state.error = null;
                    state.progress = 100;
                    state.downloadedBytes = target.length();
                    state.totalBytes = target.length();
                    state.mirror = mirrorName;
                    state.message = "v" + info.version + " 已下载，点击安装";
                    savePendingFileLocked(target.getName());
                }
                Logs.i(TAG, "更新包就绪: " + target.getName() + " (" + target.length()
                        + " bytes, mirror=" + mirrorName + ")");
                notifyChanged();
                UpdateNotifier.notifyReady(app, info.version);
                return;
            } catch (Throwable t) {
                last = t;
                Logs.w(TAG, "镜像 " + mirrorName + " 下载失败: " + describe(t));
                if (isIntegrityFailure(t)) {
                    deleteQuiet(part);
                }
            }
        }
        failDownload("下载失败：" + describe(last));
    }

    private void failDownload(String error) {
        synchronized (opLock) {
            state.checking = false;
            state.downloading = false;
            state.error = error;
            if (!state.downloaded) {
                state.message = "下载未完成，可点击重试";
            }
        }
        Logs.w(TAG, error);
        notifyChanged();
    }

    private void fetchToFile(String url, File part, UpdateInfo info, String mirrorName)
            throws IOException {
        long have = part.isFile() ? part.length() : 0L;
        if (info.size > 0L && have > info.size) {
            deleteOrFail(part);
            have = 0L;
        }
        if (info.size > 0L && have == info.size) {
            return;
        }
        if (info.size > 0L) {
            File parent = part.getParentFile();
            long free = parent == null ? 0L : parent.getUsableSpace();
            if (free > 0L && free < (info.size - have) + 4L * 1024L * 1024L) {
                throw new IntegrityException("存储空间不足，请清理后再试");
            }
        }
        HttpURLConnection c = openDownload(url, have);
        try {
            int code = c.getResponseCode();
            if (code == 416) {
                if (info.size > 0L && have == info.size) {
                    return;
                }
                deleteOrFail(part);
                throw new IOException("HTTP 416");
            }
            if (code != 200 && code != 206) {
                throw new IOException("HTTP " + code);
            }
            boolean append = code == 206 && have > 0L;
            long start = append ? have : 0L;
            long contentLength = parseLong(c.getHeaderField("Content-Length"));
            long total = info.size > 0L ? info.size
                    : (contentLength > 0L ? start + contentLength : -1L);
            if (info.size > 0L && contentLength > 0L
                    && start + contentLength != info.size) {
                // 镜像返回的区间长度与 GitHub 资产大小不一致，丢掉重下一次更稳妥
                if (append) {
                    deleteOrFail(part);
                }
                throw new IntegrityException("镜像返回的安装包大小不一致");
            }
            InputStream in = c.getInputStream();
            FileOutputStream out = null;
            long written = 0L;
            int lastPct = -1;
            long lastEmit = 0L;
            try {
                out = new FileOutputStream(part, append);
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    written += n;
                    long done = start + written;
                    int pct = total > 0L ? (int) Math.min(100L, done * 100L / total) : 0;
                    if (pct != lastPct || done - lastEmit >= 512L * 1024L) {
                        lastPct = pct;
                        lastEmit = done;
                        synchronized (opLock) {
                            state.downloadedBytes = done;
                            state.totalBytes = total;
                            state.progress = pct;
                            state.message = "正在通过 " + mirrorName + " 下载 v"
                                    + info.version + " " + pct + "%";
                        }
                        notifyChanged();
                    }
                }
                out.flush();
            } finally {
                if (out != null) {
                    try {
                        out.close();
                    } catch (Throwable ignored) {
                    }
                }
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
            long done = start + written;
            if (info.size > 0L && done != info.size) {
                throw new IOException("下载未完成（" + done + "/" + info.size + "）");
            }
            if (total > 0L && done != total) {
                throw new IOException("下载未完成（" + done + "/" + total + "）");
            }
        } finally {
            try {
                c.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }

    private void verifyDownloaded(File file, UpdateInfo info) throws IOException {
        if (!file.isFile() || file.length() == 0L) {
            throw new IntegrityException("安装包为空");
        }
        if (info.size > 0L && file.length() != info.size) {
            throw new IntegrityException("安装包大小不一致");
        }
        if (info.digest.length() > 0) {
            String actual = sha256(file);
            if (!info.digest.equalsIgnoreCase(actual)) {
                throw new IntegrityException("SHA-256 校验失败");
            }
        }
        String apkError = validateApk(app, file);
        if (apkError != null) {
            throw new IntegrityException(apkError);
        }
    }

    private static String validateApk(Context c, File file) {
        try {
            PackageManager pm = c.getPackageManager();
            int flags = Build.VERSION.SDK_INT >= 28
                    ? Api28.signatureFlags() : PackageManager.GET_SIGNATURES;
            PackageInfo current = pm.getPackageInfo(c.getPackageName(), flags);
            PackageInfo archive = pm.getPackageArchiveInfo(file.getAbsolutePath(), flags);
            if (archive == null || archive.applicationInfo == null) {
                return "安装包解析失败";
            }
            if (archive.packageName == null
                    || !archive.packageName.equals(c.getPackageName())) {
                return "安装包包名与当前应用不一致";
            }
            if (versionCode(archive) <= versionCode(current)) {
                return "安装包版本不高于当前版本";
            }
            byte[] a = signerDigest(current);
            byte[] b = signerDigest(archive);
            if (a == null || b == null) {
                return "读取安装包签名失败";
            }
            if (!MessageDigest.isEqual(a, b)) {
                return "安装包签名与当前应用不一致";
            }
            return null;
        } catch (Throwable t) {
            return "安装包校验失败";
        }
    }

    private static long versionCode(PackageInfo pi) {
        if (Build.VERSION.SDK_INT >= 28) {
            return Api28.longVersionCode(pi);
        }
        return pi.versionCode;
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

    @TargetApi(21)
    private static final class Api21 {
        static String[] abis() {
            return Build.SUPPORTED_ABIS;
        }
    }

    private static String[] deviceAbis() {
        List<String> out = new ArrayList<String>();
        if (Build.VERSION.SDK_INT >= 21) {
            String[] list = Api21.abis();
            if (list != null) {
                for (int i = 0; i < list.length; i++) {
                    if (list[i] != null && list[i].length() > 0) {
                        out.add(list[i]);
                    }
                }
            }
        } else {
            if (Build.CPU_ABI != null && Build.CPU_ABI.length() > 0) {
                out.add(Build.CPU_ABI);
            }
            if (Build.CPU_ABI2 != null && Build.CPU_ABI2.length() > 0) {
                out.add(Build.CPU_ABI2);
            }
        }
        return out.toArray(new String[out.size()]);
    }

    // ------------------------------------------------------------------ 持久化与文件

    private void loadPending() {
        String file = sp.getString(KEY_FILE, "");
        String infoJson = sp.getString(KEY_INFO, "");
        UpdateInfo info = null;
        try {
            if (infoJson.length() > 0) {
                info = UpdateInfo.fromJson(new JSONObject(infoJson));
            }
        } catch (Throwable ignored) {
        }
        if (info == null || !UpdatePolicy.isNewer(info.tag, state.installedVersion)) {
            if (info != null) {
                clearPendingLocked();
            }
            return;
        }
        state.info = info;
        state.updateAvailable = true;
        state.message = "发现 v" + info.version + "，等待下载";
        if (isSafeFileName(file)) {
            File apk = new File(updatesDir(app), file);
            if (apk.isFile() && apk.length() > 0
                    && (info.size <= 0L || apk.length() == info.size)) {
                state.apk = apk;
                state.downloaded = true;
                state.progress = 100;
                state.downloadedBytes = apk.length();
                state.totalBytes = apk.length();
                state.message = "v" + info.version + " 已下载，点击安装";
            }
        }
    }

    private void savePendingInfoLocked(UpdateInfo info) {
        sp.edit().putString(KEY_INFO, info.toJson().toString()).apply();
    }

    private void savePendingFileLocked(String name) {
        sp.edit().putString(KEY_FILE, name).apply();
    }

    private void clearPendingLocked() {
        sp.edit().remove(KEY_INFO).remove(KEY_FILE).apply();
        deleteAllUpdateFiles();
    }

    private void deleteAllUpdateFiles() {
        File[] files = updatesDir(app).listFiles();
        if (files == null) {
            return;
        }
        for (int i = 0; i < files.length; i++) {
            String n = files[i].getName();
            if (n.endsWith(".apk") || n.endsWith(".part")) {
                deleteQuiet(files[i]);
            }
        }
    }

    private void cleanOtherFilesLocked(String keepName) {
        File[] files = updatesDir(app).listFiles();
        if (files == null) {
            return;
        }
        for (int i = 0; i < files.length; i++) {
            String n = files[i].getName();
            if (n.equals(keepName) || n.equals(keepName + ".part")) {
                continue;
            }
            if (n.endsWith(".apk") || n.endsWith(".part")) {
                deleteQuiet(files[i]);
            }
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

    private File apkFile(UpdateInfo info) {
        return new File(updatesDir(app), info.assetName);
    }

    private File partFile(UpdateInfo info) {
        return new File(updatesDir(app), info.assetName + ".part");
    }

    private static boolean isSafeFileName(String name) {
        if (name == null || name.length() == 0 || name.length() > 128) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9') || ch == '.' || ch == '_' || ch == '-';
            if (!ok) {
                return false;
            }
        }
        return !name.equals(".") && !name.equals("..");
    }

    // ------------------------------------------------------------------ 网络工具

    private HttpURLConnection openDownload(String url, long have) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", userAgent());
        c.setRequestProperty("Accept", "*/*");
        c.setRequestProperty("Accept-Encoding", "identity");
        if (have > 0L) {
            c.setRequestProperty("Range", "bytes=" + have + "-");
        }
        return c;
    }

    private String userAgent() {
        return "tangbao-speaker/" + state.installedVersion + " (Android " + Build.VERSION.SDK_INT + ")";
    }

    private static String readLimited(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        try {
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > max) {
                    throw new IOException("响应过大");
                }
                out.write(buf, 0, n);
            }
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
        return new String(out.toByteArray(), "UTF-8");
    }

    private static long parseLong(String value) {
        if (value == null) {
            return -1L;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static String sha256(File f) throws IOException {
        InputStream in = new FileInputStream(f);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (int i = 0; i < d.length; i++) {
                int v = d[i] & 0xFF;
                if (v < 16) {
                    sb.append('0');
                }
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IOException("计算 SHA-256 失败", e);
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void copyFile(File from, File to) throws IOException {
        InputStream in = new FileInputStream(from);
        FileOutputStream out = new FileOutputStream(to, false);
        try {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        } finally {
            try {
                out.close();
            } catch (Throwable ignored) {
            }
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------------ 杂项

    private void notifyChanged() {
        final Listener[] snapshot = listeners.toArray(new Listener[listeners.size()]);
        if (snapshot.length == 0) {
            return;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < snapshot.length; i++) {
                    try {
                        snapshot[i].onUpdateChanged(state);
                    } catch (Throwable t) {
                        Logs.w(TAG, "更新状态回调异常", t);
                    }
                }
            }
        });
    }

    private static String readVersionName(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return pi.versionName == null ? "0" : pi.versionName;
        } catch (Throwable t) {
            return "0";
        }
    }

    private static boolean isDebuggable(Context c) {
        try {
            ApplicationInfo ai = c.getApplicationInfo();
            return (ai.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private static IOException asIOException(Throwable t) {
        if (t instanceof IOException) {
            return (IOException) t;
        }
        return new IOException(describe(t), t);
    }

    private static String describe(Throwable t) {
        if (t == null) {
            return "未知错误";
        }
        String m = t.getMessage();
        if (m != null && m.length() > 0) {
            return m;
        }
        return t.getClass().getSimpleName();
    }

    private static boolean isIntegrityFailure(Throwable t) {
        return t instanceof IntegrityException;
    }

    private static void deleteQuiet(File f) {
        try {
            if (f != null && f.exists() && !f.delete()) {
                f.deleteOnExit();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void deleteOrFail(File f) throws IOException {
        if (f != null && f.exists() && !f.delete()) {
            throw new IOException("清理旧下载文件失败");
        }
    }

    /** 校验类失败（摘要/包信息），与普通网络中断区分：前者需要删掉坏文件。 */
    private static final class IntegrityException extends IOException {
        IntegrityException(String message) {
            super(message);
        }
    }
}
