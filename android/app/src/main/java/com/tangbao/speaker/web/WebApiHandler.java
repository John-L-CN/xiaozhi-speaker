package com.tangbao.speaker.web;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioManager;
import android.media.audiofx.AcousticEchoCanceler;
import android.os.Build;
import android.os.Debug;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;

import com.tangbao.speaker.core.CoreBridge;
import com.tangbao.speaker.data.Alarm;
import com.tangbao.speaker.data.AlarmStore;
import com.tangbao.speaker.data.DoubaoCookieParser;
import com.tangbao.speaker.data.PhotoStore;
import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.service.AsrModelManager;
import com.tangbao.speaker.service.LocalAsr;
import com.tangbao.speaker.service.LocalKws;
import com.tangbao.speaker.service.MusicPlayer;
import com.tangbao.speaker.service.SkillRouter;
import com.tangbao.speaker.service.SpeakerService;
import com.tangbao.speaker.service.WakeWords;
import com.tangbao.speaker.update.UpdateManager;
import com.tangbao.speaker.util.BootTrace;
import com.tangbao.speaker.util.WebViewSupport;
import com.tangbao.speaker.util.Logs;
import com.tangbao.speaker.util.PerfDiag;
import com.tangbao.speaker.util.Perms;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileFilter;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Web 后台全部静态资源与 REST API 路由处理。
 */
public final class WebApiHandler implements HttpServer.Handler {

    private static final String TAG = "XZApi";
    private static final String SP_NAME = "tangbao";
    private static final String KEY_LAST_ERROR = "last_error";
    /** 导出时内存日志的默认上限；超过就只取尾部，避免报告过大。 */
    private static final int EXPORT_LOG_LIMIT = 4000;

    private final Context app;
    // 状态页会轮询，避免每次请求都调用系统 WebView。登录入口另行实时检测。
    private volatile int webViewMajor = -1;
    private final WebAdminServer server;
    private final WebAuth auth;
    private final WebStateHub hub;
    private final Handler main = new Handler(Looper.getMainLooper());

    public WebApiHandler(Context app, WebAdminServer server, WebAuth auth, WebStateHub hub) {
        this.app = app.getApplicationContext();
        this.server = server;
        this.auth = auth;
        this.hub = hub;
        // Web 后台先于业务线程初始化日志目录也安全，init 幂等
        Logs.init(this.app);
    }

    @Override
    public HttpServer.Response handle(HttpServer.Request req) {
        String path = req.path;
        if (!path.startsWith("/api/")) {
            return handleStatic(req);
        }
        long t0 = System.currentTimeMillis();
        HttpServer.Response resp = routeApi(req, path);
        if (!isNoisyApi(path)) {
            Logs.d(TAG, req.method + " " + safeLogText(path) + " → " + resp.status
                    + " (" + (System.currentTimeMillis() - t0) + "ms)");
        }
        return resp;
    }

    /** 请求路径来自客户端，落日志前去掉控制字符，避免伪造日志行。 */
    private static String safeLogText(String raw) {
        if (raw == null || raw.length() == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            sb.append(c < 0x20 || c == 0x7f ? '?' : c);
        }
        return sb.toString();
    }

    /** 轮询类接口不记请求日志，免得把 1.5s 一次的轮询刷满日志环。 */
    private static boolean isNoisyApi(String path) {
        return "/api/status".equals(path)
                || "/api/logs".equals(path)
                || "/api/album/thumb".equals(path);
    }

    private HttpServer.Response routeApi(HttpServer.Request req, String path) {
        if (!auth.isPublicPath(path) && !auth.isAuthorized(req)) {
            return error(401, "未登录或密码错误");
        }

        try {
            if ("/api/auth/status".equals(path) && isGet(req)) {
                return handleAuthStatus(req);
            }
            if ("/api/auth/login".equals(path) && isPost(req)) {
                return handleLogin(req);
            }
            if ("/api/auth/logout".equals(path) && isPost(req)) {
                return handleLogout(req);
            }
            if ("/api/status".equals(path) && isGet(req)) {
                return handleStatus(req);
            }
            if ("/api/diag".equals(path) && isGet(req)) {
                return handleDiag();
            }
            if ("/api/vision/status".equals(path) && isGet(req)) {
                return handleVisionStatus();
            }
            if ("/api/advanced/shizuku".equals(path)) {
                if (isGet(req)) {
                    return ok(com.tangbao.speaker.shizuku.ShizukuBridge.statusJson(app));
                }
                if (isPost(req)) {
                    JSONObject body = bodyJson(req);
                    Object enabled = body.opt("enabled");
                    if (!(enabled instanceof Boolean)) {
                        return error(400, "enabled 必须为布尔值");
                    }
                    Prefs.setBool(app, com.tangbao.speaker.shizuku.ShizukuPolicy.PREFS_KEY, (Boolean) enabled);
                    return ok(com.tangbao.speaker.shizuku.ShizukuBridge.statusJson(app));
                }
            }
            if ("/api/update".equals(path) && isGet(req)) {
                return ok(new JSONObject().put("update", updateJson()));
            }
            if ("/api/update/check".equals(path) && isPost(req)) {
                UpdateManager.get(app).checkNow();
                return ok(new JSONObject().put("update", updateJson()));
            }
            if ("/api/update/install".equals(path) && isPost(req)) {
                String msg = UpdateManager.get(app).installDownloaded();
                if (msg != null) {
                    return error(400, msg);
                }
                return ok(new JSONObject().put("msg", "已拉起系统安装器").put("update", updateJson()));
            }
            if ("/api/logs".equals(path) && isGet(req)) {
                return handleLogs(req);
            }
            if ("/api/logs/export".equals(path) && isGet(req)) {
                return handleLogsExport(req);
            }
            if ("/api/logs/clear".equals(path) && isPost(req)) {
                return handleLogsClear();
            }
            if ("/api/error/clear".equals(path) && isPost(req)) {
                return handleErrorClear();
            }
            if ("/api/config".equals(path)) {
                if (isGet(req)) {
                    return ok(new JSONObject().put("config", WebConfigHelper.maskConfigForRead(Prefs.config(app))));
                }
                if ("PATCH".equals(req.method) || isPost(req)) {
                    return handlePatchConfig(req);
                }
            }
            if ("/api/config/reset".equals(path) && isPost(req)) {
                Prefs.resetToDefaults(app);
                return ok(new JSONObject().put("config", WebConfigHelper.maskConfigForRead(Prefs.config(app))));
            }
            if ("/api/backup".equals(path) && isGet(req)) {
                return handleBackupExport();
            }
            if ("/api/backup/restore".equals(path) && isPost(req)) {
                return handleBackupRestore(req);
            }
            if ("/api/service".equals(path) && isPost(req)) {
                return handleServiceToggle(req);
            }
            if ("/api/mic".equals(path) && isPost(req)) {
                return handleMicMute(req);
            }
            if ("/api/volume".equals(path) && isPost(req)) {
                return handleVolume(req);
            }
            if ("/api/voice/action".equals(path) && isPost(req)) {
                return handleVoiceAction(req);
            }
            if ("/api/voice/simulate".equals(path) && isPost(req)) {
                return handleSimulateText(req);
            }
            if ("/api/voice/audio".equals(path) && isPost(req)) {
                return handleVoiceAudio(req);
            }
            if ("/api/voice/test-llm".equals(path) && isPost(req)) {
                return handleTestCmd("test_llm", new JSONObject().put("cmd", "test_llm"), 25_000L);
            }
            if ("/api/voice/test-tts".equals(path) && isPost(req)) {
                return handleTestTts(req);
            }
            if ("/api/direct/mode".equals(path) && isPost(req)) {
                // 设备固定使用端侧直连模式。
                return ok(new JSONObject()
                        .put("direct", true)
                        .put("config", WebConfigHelper.maskConfigForRead(Prefs.config(app))));
            }
            if ("/api/direct/test-llm".equals(path) && isPost(req)) {
                return handleTestCmd("test_llm", new JSONObject().put("cmd", "test_llm"), 25_000L);
            }
            if ("/api/direct/test-tts".equals(path) && isPost(req)) {
                return handleTestTts(req);
            }
            if ("/api/direct/test-asr".equals(path) && isPost(req)) {
                JSONObject b = bodyJson(req);
                JSONObject cmd = new JSONObject().put("cmd", "test_asr");
                if (b.has("provider")) cmd.put("provider", b.optString("provider", ""));
                if (b.has("endpoint")) cmd.put("endpoint", b.optString("endpoint", ""));
                if (b.has("apiKey")) cmd.put("apiKey", b.optString("apiKey", ""));
                if (b.has("model")) cmd.put("model", b.optString("model", ""));
                if (b.has("language")) cmd.put("language", b.optString("language", ""));
                return handleTestCmd("test_asr", cmd, 25_000L);
            }
            if ("/api/direct/llm-models".equals(path) && isPost(req)) {
                JSONObject b = bodyJson(req);
                JSONObject cmd = new JSONObject().put("cmd", "list_llm_models");
                if (b.has("endpoint")) cmd.put("endpoint", b.optString("endpoint", ""));
                if (b.has("apiKey")) cmd.put("apiKey", b.optString("apiKey", ""));
                return handleTestCmd("list_llm_models", cmd, 25_000L);
            }
            if ("/api/doubao/tts/status".equals(path) && isGet(req)) {
                ensureCoreNonMic();
                return ok(new JSONObject(CoreBridge.request("{\"cmd\":\"doubao_tts_status\"}")));
            }
            if ("/api/doubao/tts/qr/start".equals(path) && isPost(req)) {
                return handleTestCmd("doubao_tts_qr_start",
                        new JSONObject().put("cmd", "doubao_tts_qr_start"), 20_000L);
            }
            if ("/api/doubao/tts/qr/poll".equals(path) && isGet(req)) {
                String tok = req.queryParam("token", "").trim();
                if (tok.isEmpty()) {
                    return error(400, "缺少 token 参数");
                }
                return handleTestCmd("doubao_tts_qr_poll",
                        new JSONObject().put("cmd", "doubao_tts_qr_poll").put("token", tok), 20_000L);
            }
            if ("/api/doubao/tts/cookie".equals(path) && isPost(req)) {
                JSONObject b = bodyJson(req);
                String cookie = DoubaoCookieParser.extractCookie(b.optString("cookie", ""));
                if (cookie.isEmpty()) {
                    return error(400, "未识别到豆包 Cookie：可粘贴 Cookie 请求头，或浏览器「Copy as cURL」整段文本");
                }
                ensureCoreNonMic();
                JSONObject cmd = new JSONObject().put("cmd", "doubao_tts_set_cookie").put("cookie", cookie);
                JSONObject res = new JSONObject(CoreBridge.request(cmd.toString()));
                if (!res.optBoolean("ok", false)) {
                    return error(400, res.optString("msg", "保存 Cookie 失败"));
                }
                app.sendBroadcast(new android.content.Intent(
                        com.tangbao.speaker.data.LlmConfig.ACTION_CREDENTIAL_SAVED)
                        .setPackage(app.getPackageName()));
                return ok(res);
            }
            if ("/api/deepseek/token".equals(path) && isPost(req)) {
                JSONObject b = bodyJson(req);
                String token = com.tangbao.speaker.data.LlmConfig.parseTokenInput(b.optString("token", ""));
                if (token.isEmpty()) {
                    return error(400, "未识别到 DeepSeek Token");
                }
                boolean applyProvider = !b.has("applyProvider") || b.optBoolean("applyProvider", true);
                JSONObject llm = new JSONObject().put("apiKey", token);
                if (applyProvider) {
                    llm.put("provider", "deepseek_web")
                            .put("endpoint", "")
                            .put("model", "deepseek-web");
                }
                Prefs.patch(app, new JSONObject().put("llm", llm));
                Logs.i(TAG, "局域网写入 DeepSeek Token（applyProvider=" + applyProvider + "）");
                return ok(new JSONObject().put("providerApplied", applyProvider));
            }
            if ("/api/doubao/tts/logout".equals(path) && isPost(req)) {
                ensureCoreNonMic();
                return ok(new JSONObject(CoreBridge.request("{\"cmd\":\"doubao_tts_logout\"}")));
            }
            if ("/api/doubao/tts/voices".equals(path) && isGet(req)) {
                ensureCoreNonMic();
                return ok(new JSONObject(CoreBridge.request("{\"cmd\":\"doubao_tts_voices\"}")));
            }
            if ("/api/memory/list".equals(path) && isGet(req)) {
                ensureCoreNonMic();
                return ok(new JSONObject(CoreBridge.request("{\"cmd\":\"memory_list\"}")));
            }
            if ("/api/memory/add".equals(path) && isPost(req)) {
                JSONObject b = bodyJson(req);
                String content = b.optString("content", "").trim();
                if (content.isEmpty()) {
                    return error(400, "记忆内容不能为空");
                }
                ensureCoreNonMic();
                JSONObject cmd = new JSONObject()
                        .put("cmd", "memory_add")
                        .put("content", content)
                        .put("category", b.optString("category", "other"));
                JSONObject res = new JSONObject(CoreBridge.request(cmd.toString()));
                if (!res.optBoolean("ok", false)) {
                    return error(400, res.optString("msg", "保存记忆失败"));
                }
                return ok(res);
            }
            if ("/api/memory/delete".equals(path) && isPost(req)) {
                JSONObject b = bodyJson(req);
                String id = b.optString("id", "").trim();
                String kw = b.optString("keyword", "").trim();
                if (id.isEmpty() && kw.isEmpty()) {
                    return error(400, "请提供记忆 id 或关键词");
                }
                ensureCoreNonMic();
                JSONObject cmd = new JSONObject().put("cmd", "memory_delete");
                if (!id.isEmpty()) cmd.put("id", id);
                if (!kw.isEmpty()) cmd.put("keyword", kw);
                JSONObject res = new JSONObject(CoreBridge.request(cmd.toString()));
                if (!res.optBoolean("ok", false)) {
                    return error(400, res.optString("msg", "删除记忆失败"));
                }
                return ok(res);
            }
            if ("/api/memory/clear".equals(path) && isPost(req)) {
                ensureCoreNonMic();
                return ok(new JSONObject(CoreBridge.request("{\"cmd\":\"memory_clear\"}")));
            }
            if ("/api/wake/templates".equals(path)) {
                if (isGet(req)) {
                    return handleTemplatesList();
                }
                if ("DELETE".equals(req.method)) {
                    return handleTemplateDelete(req);
                }
            }
            if ("/api/wake/validate".equals(path) && isPost(req)) {
                return handleWakeValidate(req);
            }
            if ("/api/asr-model/install".equals(path) && isPost(req)) {
                return handleAsrInstall();
            }
            if ("/api/asr-model/delete".equals(path) && isPost(req)) {
                AsrModelManager.get(app).deleteAll();
                return ok(new JSONObject().put("msg", "端侧识别模型已删除"));
            }
            if ("/api/music/import".equals(path) && isPost(req)) {
                return handleMusicImport(req);
            }
            if ("/api/music/sources".equals(path)) {
                if (isPost(req)) {
                    return handleMusicSourceSave(req);
                }
                if ("DELETE".equals(req.method)) {
                    return handleMusicSourceDelete(req);
                }
            }
            if ("/api/music/sources/select".equals(path) && isPost(req)) {
                return handleMusicSourceCmd(req, "music_source_select");
            }
            if ("/api/music/sources/toggle".equals(path) && isPost(req)) {
                return handleMusicSourceCmd(req, "music_source_toggle");
            }
            if ("/api/music/sources/move".equals(path) && isPost(req)) {
                return handleMusicSourceCmd(req, "music_source_move");
            }
            if ("/api/music/sources/test".equals(path) && isPost(req)) {
                return handleMusicSourceTest(req);
            }
            if ("/api/book/test".equals(path) && isPost(req)) {
                return handleBookTest(req);
            }
            if ("/api/book/list".equals(path) && (isGet(req) || isPost(req))) {
                return handleBookList(req);
            }
            if ("/api/book/play".equals(path) && isPost(req)) {
                return handleBookPlay(req);
            }
            if ("/api/music/search".equals(path) && isPost(req)) {
                return handleMusicSearch(req);
            }
            if ("/api/music/playlists/search".equals(path) && isPost(req)) {
                return handleMusicPlaylistSearch(req);
            }
            if ("/api/music/playlists/play".equals(path) && isPost(req)) {
                return handleMusicPlaylistPlay(req);
            }
            if ("/api/music/play".equals(path) && isPost(req)) {
                return handleMusicPlay(req);
            }
            if ("/api/music/control".equals(path) && isPost(req)) {
                return handleMusicControl(req);
            }
            if ("/api/weather/refresh".equals(path) && isPost(req)) {
                return handleWeatherRefresh();
            }
            if ("/api/weather/locate".equals(path) && isPost(req)) {
                return handleWeatherLocate(req);
            }
            if ("/api/alarms".equals(path)) {
                if (isGet(req)) {
                    return handleAlarmList();
                }
                if (isPost(req)) {
                    return handleAlarmSave(req);
                }
                if ("DELETE".equals(req.method)) {
                    return handleAlarmDelete(req);
                }
            }
            if ("/api/alarms/toggle".equals(path) && isPost(req)) {
                return handleAlarmToggle(req);
            }
            if ("/api/alarms/skip".equals(path) && isPost(req)) {
                return handleAlarmSkip(req);
            }
            if ("/api/alarms/preview".equals(path) && isPost(req)) {
                return handleAlarmPreview(req);
            }
            if ("/api/holidays".equals(path) && isGet(req)) {
                return handleHolidayStatus();
            }
            if ("/api/holidays/refresh".equals(path) && isPost(req)) {
                return handleHolidayRefresh(req);
            }
            if ("/api/timers".equals(path)) {
                if (isGet(req)) {
                    return ok(new JSONObject().put("timers", SkillRouter.get(app).listTimers()));
                }
                if (isPost(req)) {
                    return handleTimerCreate(req);
                }
                if ("DELETE".equals(req.method)) {
                    int n = SkillRouter.get(app).cancelTimers(false);
                    return ok(new JSONObject().put("cancelled", n));
                }
            }
            if ("/api/album/folders".equals(path) && isGet(req)) {
                return handleAlbumFolders(req);
            }
            if ("/api/album/photos".equals(path) && isGet(req)) {
                return handleAlbumPhotos(req);
            }
            if ("/api/album/thumb".equals(path) && isGet(req)) {
                return handleAlbumThumb(req);
            }
            if ("/api/album/upload".equals(path) && isPost(req)) {
                return handleAlbumUpload(req);
            }
            if ("/api/background/upload".equals(path) && isPost(req)) {
                return handleBackgroundUpload(req);
            }
            if ("/api/album/photo".equals(path) && "DELETE".equals(req.method)) {
                return handleAlbumPhotoDelete(req);
            }
            if ("/api/web/config".equals(path) && isPost(req)) {
                return handleWebConfig(req);
            }
            return error(404, "未知 API 路径：" + path);
        } catch (JSONException e) {
            Logs.w(TAG, "API 参数解析失败：" + path, e);
            return error(400, "JSON 格式错误：" + e.getMessage());
        } catch (Throwable t) {
            Logs.e(TAG, "API 处理异常：" + path, t);
            return error(500, t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
        }
    }

    // ---------------------------------------------------------------- 静态页面

    private HttpServer.Response handleStatic(HttpServer.Request req) {
        if (!isGet(req) && !"HEAD".equals(req.method)) {
            return error(405, "Method Not Allowed");
        }
        String assetName;
        String contentType;
        String p = req.path;
        if ("/".equals(p) || "/index.html".equals(p)) {
            assetName = "web/index.html";
            contentType = "text/html; charset=utf-8";
        } else if ("/style.css".equals(p)) {
            assetName = "web/style.css";
            contentType = "text/css; charset=utf-8";
        } else if ("/app.js".equals(p)) {
            assetName = "web/app.js";
            contentType = "application/javascript; charset=utf-8";
        } else if ("/favicon.svg".equals(p)) {
            assetName = "web/favicon.svg";
            contentType = "image/svg+xml";
        } else if ("/capture-doubao-cookie.ps1".equals(p)) {
            // 电脑端一键抓取豆包 Cookie 的 PowerShell 脚本（在 Web 后台「电脑浏览器抓取」里下载）
            assetName = "web/capture-doubao-cookie.ps1";
            contentType = "text/plain; charset=utf-8";
        } else {
            return error(404, "资源不存在");
        }
        byte[] data = readAsset(assetName);
        if (data == null) {
            return error(404, "静态资源缺失：" + assetName);
        }
        if ("HEAD".equals(req.method)) {
            return HttpServer.Response.bytes(200, contentType, new byte[0]);
        }
        HttpServer.Response resp = HttpServer.Response.bytes(200, contentType, data)
                .header("Cache-Control", "no-cache");
        if ("/capture-doubao-cookie.ps1".equals(p)) {
            resp.header("Content-Disposition", "attachment; filename=\"capture-doubao-cookie.ps1\"");
        }
        return resp;
    }

    // ---------------------------------------------------------------- 鉴权

    /** 音箱公开身份标识：供「糖包遥控器」在局域网内无密码发现与校验设备。 */
    public static final String DEVICE_MARKER = "tangbao-speaker";

    private HttpServer.Response handleAuthStatus(HttpServer.Request req) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("device", DEVICE_MARKER);
        o.put("product", "糖包音箱");
        o.put("model", Build.MODEL == null ? "" : Build.MODEL);
        o.put("authRequired", auth.isAuthRequired());
        o.put("authenticated", auth.isAuthorized(req));
        return ok(o);
    }

    private HttpServer.Response handleLogin(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        String pin = body.optString("pin", "");
        WebAuth.LoginResult r = auth.login(pin);
        if (r.locked) {
            return error(429, "密码连续错误过多，请 " + r.retryAfterSec + " 秒后再试");
        }
        if (!r.ok) {
            return error(401, "访问密码错误");
        }
        return ok(new JSONObject().put("authenticated", true))
                .addCookie(auth.buildSetCookie(r.token));
    }

    private HttpServer.Response handleLogout(HttpServer.Request req) throws JSONException {
        auth.logout(req);
        return ok(new JSONObject().put("authenticated", false))
                .addCookie(auth.buildClearCookie());
    }

    // ---------------------------------------------------------------- 总览与状态

    private HttpServer.Response handleStatus(HttpServer.Request req) throws JSONException {
        long since = 0L;
        try {
            since = Long.parseLong(req.queryParam("since", "0"));
        } catch (NumberFormatException ignored) {
        }
        return ok(buildStatusJson(since));
    }

    /** 组装完整状态快照：Web 轮询与日志导出共用同一份结构。 */
    private JSONObject buildStatusJson(long since) throws JSONException {
        WebStateHub.Snapshot snap = hub.snapshot(since);
        JSONObject root = new JSONObject();

        // 服务与语音状态
        boolean svcRunning = SpeakerService.isRunning();
        boolean svcWanted = Prefs.serviceOn(app);
        JSONObject svc = new JSONObject();
        svc.put("running", svcRunning);
        svc.put("enabled", svcWanted);
        svc.put("micMuted", Prefs.micMuted(app));
        svc.put("voiceState", svcRunning ? SpeakerService.currentState() : "sleep");
        svc.put("micPermission", Perms.hasMic(app));
        svc.put("imagesPermission", Perms.hasImages(app));
        svc.put("notifPermission", Perms.hasNotif(app));
        svc.put("micDb", SpeakerService.lastMicDb());
        // AcousticEchoCanceler.isAvailable() 只说明效果接口是否暴露；HAL 通话 AEC
        // 走 VOICE_COMMUNICATION，不会出现在这里，不能据此写“本机无硬件 AEC”。
        boolean aecEffectApi = false;
        try {
            aecEffectApi = AcousticEchoCanceler.isAvailable();
        } catch (Throwable ignored) {
        }
        boolean aecPathActive = SpeakerService.audioAecActive();
        svc.put("aecAvailable", aecPathActive || aecEffectApi);
        svc.put("aecEffectApi", aecEffectApi);
        svc.put("aecPathActive", aecPathActive);
        svc.put("audioPath", SpeakerService.audioDiagnostics());
        try {
            if (CoreBridge.get().isInited()) {
                JSONObject coreDiag = new JSONObject(CoreBridge.request("{\"cmd\":\"diag\"}"));
                svc.put("ambientDb", coreDiag.optDouble("ambient_db", -120.0));
                svc.put("noiseDb", coreDiag.optDouble("noise_db", -120.0));
                svc.put("echoBaselineDb", coreDiag.optDouble("echo_baseline_db", -120.0));
                svc.put("falseBargeCount", coreDiag.optInt("false_barge_count", 0));
                svc.put("forceKeywordBarge", coreDiag.optBoolean("force_keyword_barge", false));
            }
        } catch (Throwable ignored) {
        }
        root.put("service", svc);
        try {
            root.put("update", updateJson());
        } catch (Throwable ignored) {
        }

        // 端侧 KWS / ASR 引擎状态
        JSONObject engines = new JSONObject();
        engines.put("kwsReady", LocalKws.get().isReady());
        engines.put("kwsReason", LocalKws.get().reason());
        engines.put("kwsWords", LocalKws.get().activeWords());
        engines.put("kwsThreshold", LocalKws.get().threshold());
        engines.put("kwsCandidates", LocalKws.get().candidateCount());
        engines.put("kwsAccepted", LocalKws.get().acceptedCount());
        engines.put("kwsRejected", LocalKws.get().rejectedCount());
        engines.put("kwsDroppedFrames", LocalKws.get().droppedFrames());
        engines.put("kwsQueuedFrames", LocalKws.get().queuedFrames());
        engines.put("kwsLastDecodeMs", LocalKws.get().lastDecodeMs());
        engines.put("lastWakeLatencyMs", SpeakerService.lastWakeLatencyMs());
        engines.put("bootTrace", BootTrace.dump(app));
        boolean asrReady = LocalAsr.get().isReady();
        String asrReason = LocalAsr.get().reason();
        engines.put("asrReady", asrReady);
        engines.put("asrReason", asrReason);
        AsrModelManager mgr = AsrModelManager.get(app);
        engines.put("asrInstalled", mgr.isInstalled());
        engines.put("asrAssetsAvailable", mgr.assetsAvailable());
        engines.put("asrDownloading", mgr.isDownloading());
        engines.put("asrBytes", mgr.installedBytes());
        engines.put("asrTotalBytes", mgr.totalBytes());
        root.put("engines", engines);

        // 音乐播放状态
        MusicPlayer mp = MusicPlayer.get(app);
        JSONObject music = new JSONObject();
        music.put("state", mp.state());
        music.put("playing", mp.isPlaying());
        music.put("paused", mp.state() == MusicPlayer.S_PAUSED);
        music.put("name", mp.currentName());
        music.put("artist", mp.currentArtist());
        music.put("source", mp.currentSource());
        music.put("isBook", mp.isPictureBook());
        music.put("dialogGain", mp.dialogGain());
        music.put("appliedGain", mp.lastAppliedGain());
        music.put("playMode", mp.playMode());
        music.put("playModeText", mp.playModeText());
        music.put("playlistName", mp.playlistName());
        music.put("index", mp.queueIndex());
        music.put("total", mp.queueTotal());
        music.put("positionMs", mp.currentPositionMs());
        music.put("durationMs", mp.durationMs());
        music.put("bufferedPercent", mp.bufferedPercent());
        music.put("hasLyrics", mp.hasLyrics());
        music.put("text", mp.stateText());
        root.put("music", music);

        // 音量
        root.put("volume", readVolumeJson());

        // 天气（优先用实时广播，其次用 SkillRouter 缓存）
        JSONObject w = snap.lastWeather;
        if (w == null) {
            w = SkillRouter.get(app).lastWeather();
        }
        root.put("weather", w == null ? JSONObject.NULL : w);

        // 字幕、错误与事件流
        root.put("captions", snap.captions);
        root.put("partialUser", snap.partialUser);
        root.put("partialReply", snap.partialReply);
        root.put("events", snap.events);
        root.put("seq", snap.seq);

        SharedPreferences sp = app.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE);
        String storedErr = sp.getString(KEY_LAST_ERROR, "");
        String err = snap.lastError.length() > 0 ? snap.lastError : storedErr;
        root.put("lastError", err);

        // Web 后台自身信息
        JSONObject webInfo = new JSONObject();
        webInfo.put("enabled", Prefs.getBool(app, "web.enabled", true));
        webInfo.put("port", server.boundPort() > 0 ? server.boundPort() : Prefs.getInt(app, "web.port", 8080));
        webInfo.put("preferredPort", Prefs.getInt(app, "web.port", 8080));
        webInfo.put("hasPin", auth.isAuthRequired());
        webInfo.put("urls", new JSONArray(server.allUrls()));
        webInfo.put("primaryUrl", server.primaryUrl());
        webInfo.put("mdns", "tangbao-speaker._http._tcp.local");
        root.put("web", webInfo);

        // 运行诊断：运行时长、内存、线程、实际音频链路、麦克风/AEC、播放状态与更新时间
        JSONObject runtime = new JSONObject();
        runtime.put("updatedAtMs", System.currentTimeMillis());
        runtime.put("uptimeMs", SpeakerService.uptimeMs());
        try {
            Debug.MemoryInfo mi = new Debug.MemoryInfo();
            Debug.getMemoryInfo(mi);
            runtime.put("pssKb", mi.getTotalPss());
        } catch (Throwable ignored) {
        }
        Runtime rt = Runtime.getRuntime();
        runtime.put("heapUsedKb", (rt.totalMemory() - rt.freeMemory()) / 1024L);
        runtime.put("threads", Thread.activeCount());
        runtime.put("configListeners", Prefs.listenerCount());
        runtime.put("coreListeners", CoreBridge.get().listenerCount());
        runtime.put("serviceBindings", SpeakerService.activeBindingsCount());
        runtime.put("audioSource", SpeakerService.audioDiagnostics());
        runtime.put("micMuted", svc.optBoolean("micMuted", false));
        runtime.put("aecPathActive", aecPathActive);
        runtime.put("aecEffectApi", aecEffectApi);
        runtime.put("voiceState", svc.optString("voiceState", "sleep"));
        boolean speaking = SpeakerService.isSpeaking() || "speaking".equals(svc.optString("voiceState", ""));
        JSONObject musSt = music;
        boolean musicPlaying = musSt != null && musSt.optBoolean("playing", false);
        runtime.put("playing", speaking || musicPlaying);
        runtime.put("lastError", err);
        root.put("runtime", runtime);

        // 阶段三诊断：各阶段耗时、会话模式、提示词字节、限流剩余与登录失效提示
        JSONObject stage = new JSONObject();
        try {
            if (CoreBridge.get().isInited()) {
                JSONObject cd = new JSONObject(CoreBridge.request("{\"cmd\":\"diag\"}"));
                String[] keys = {"asr_ms", "organize_ms", "llm_ms", "llm_first_token_ms",
                        "tool_ms", "web_mode", "prompt_bytes", "rate_limit_remaining_ms",
                        "login_invalid", "timings"};
                for (String k : keys) {
                    if (cd.has(k)) stage.put(k, cd.opt(k));
                }
            }
        } catch (Throwable ignored) {
        }
        root.put("stage", stage);

        // 服务健康检查
        JSONObject health = new JSONObject();
        health.put("checkedAtMs", System.currentTimeMillis());
        boolean coreReady = CoreBridge.get().isInited();
        boolean webBound = server.boundPort() > 0;
        health.put("coreInited", coreReady);
        health.put("serviceRunning", svcRunning);
        health.put("webBound", webBound);
        // 最近一次识别失败会保留到清空日志，不能用于判定当前服务是否在线。
        health.put("ok", coreReady && svcRunning && webBound);
        health.put("lastError", err);
        root.put("health", health);

        // 设备元信息
        root.put("device", deviceInfoJson());
        root.put("timers", SkillRouter.get(app).listTimers());

        return root;
    }

    // ---------------------------------------------------------------- 运行日志

    /** 增量日志查询：GET /api/logs?since=&limit=&level=&tag=&q= */
    private HttpServer.Response handleLogs(HttpServer.Request req) throws JSONException {
        long since = parseLong(req.queryParam("since", "0"), 0L);
        int limit = clampInt(parseInt(req.queryParam("limit", "300"), 300), 1, 1000);
        int minLevel = parseLevel(req.queryParam("level", ""), Logs.V);
        List<Logs.Entry> list = Logs.tail(since, limit, minLevel,
                req.queryParam("tag", ""), req.queryParam("q", ""));

        JSONArray arr = new JSONArray();
        for (Logs.Entry e : list) {
            JSONObject o = new JSONObject();
            o.put("seq", e.seq);
            o.put("ts", e.ts);
            o.put("lvl", e.levelChar());
            o.put("tag", e.tag);
            o.put("thread", e.thread);
            o.put("msg", e.msg);
            if (e.stack.length() > 0) {
                o.put("stack", e.stack);
            }
            arr.put(o);
        }
        JSONObject out = new JSONObject();
        out.put("seq", Logs.seq());
        out.put("total", Logs.size());
        out.put("dropped", Logs.droppedCount());
        out.put("fileBytes", Logs.logFileBytes());
        out.put("entries", arr);
        return ok(out);
    }

    /**
     * 导出日志：GET /api/logs/export?format=txt|zip&logcat=1&threads=1
     *
     * <p>txt = 单文件报告（设备信息 + 状态 + 配置 + 事件 + 内存日志 + 线程 + logcat）；
     * zip = 诊断包（report.txt + 各 JSON + logs/app.log + threads.txt + logcat.txt）。
     */
    private HttpServer.Response handleLogsExport(HttpServer.Request req) {
        String format = req.queryParam("format", "txt").trim().toLowerCase(Locale.US);
        boolean wantLogcat = !"0".equals(req.queryParam("logcat", "1"));
        boolean wantThreads = !"0".equals(req.queryParam("threads", "1"));
        boolean isZip = "zip".equals(format);

        JSONObject status;
        JSONObject config;
        JSONArray events;
        try {
            status = buildStatusJson(0L);
            config = WebConfigHelper.maskSecretsForExport(
                    WebConfigHelper.maskConfigForRead(Prefs.config(app)));
        } catch (JSONException e) {
            status = new JSONObject();
            config = new JSONObject();
        }
        events = new JSONArray();
        for (JSONObject ev : hub.recentEvents(0L)) {
            events.put(ev);
        }
        status = LogExporter.sanitizeStatus(status);
        events = LogExporter.sanitizeEvents(events);

        List<Logs.Entry> entries = Logs.snapshot();
        if (entries.size() > EXPORT_LOG_LIMIT) {
            entries = new ArrayList<Logs.Entry>(
                    entries.subList(entries.size() - EXPORT_LOG_LIMIT, entries.size()));
        }
        String threads = wantThreads ? LogExporter.captureThreads() : "";
        String logcat = wantLogcat ? LogExporter.redact(LogExporter.captureLogcat(1200)) : "";

        JSONObject meta = exportMetaJson(status);
        long now = System.currentTimeMillis();
        try {
            if (!isZip) {
                String report = LogExporter.buildReport(meta, status, config, events,
                        entries, true, threads, logcat);
                String name = LogExporter.fileName("tangbao-log", "txt", now);
                Logs.i(TAG, "导出日志（txt）：" + name + "，内存 " + entries.size() + " 条");
                return HttpServer.Response.text(200, "text/plain; charset=utf-8", report)
                        .header("Content-Disposition", "attachment; filename=\"" + name + "\"")
                        .header("Cache-Control", "no-store");
            }

            String report = LogExporter.buildReport(meta, status, config, events,
                    entries, false, threads, logcat);
            Map<String, String> texts = LogExporter.orderedMap();
            texts.put("report.txt", report);
            texts.put("status.json", jsonText(status));
            texts.put("config.json", jsonText(config));
            texts.put("events.json", jsonText(events));
            texts.put("threads.txt", threads.length() == 0 ? "（未采集）\n" : threads);
            texts.put("logcat.txt", logcat.length() == 0 ? "（未采集）\n" : logcat);
            String history = LogExporter.sanitizeLogText(Logs.fileTail(2000));
            if (history.length() > 0) {
                texts.put("logs/history-tail.log", history);
            }
            Map<String, byte[]> raw = LogExporter.newRawMap();
            byte[] live = LogExporter.sanitizeLogText(Logs.dumpText(0L, Logs.V)).getBytes("UTF-8");
            if (live.length > 0) {
                raw.put("logs/app.log", live);
            }
            byte[] zip = LogExporter.buildZip(texts, raw);
            String name = LogExporter.fileName("tangbao-log", "zip", now);
            Logs.i(TAG, "导出日志（zip）：" + name + "，" + zip.length + " 字节");
            return HttpServer.Response.bytes(200, "application/zip", zip)
                    .header("Content-Disposition", "attachment; filename=\"" + name + "\"")
                    .header("Cache-Control", "no-store");
        } catch (Throwable t) {
            Logs.e(TAG, "导出日志失败", t);
            return error(500, "导出日志失败：" + t.getMessage());
        }
    }

    private HttpServer.Response handleLogsClear() throws JSONException {
        int n = Logs.clear();
        Logs.i(TAG, "设备日志已清空（" + n + " 条）");
        return ok(new JSONObject().put("cleared", n));
    }

    /** 导出报告头部：把设备、进程、存储等环境信息汇总成扁平 JSON。 */
    private JSONObject exportMetaJson(JSONObject status) {
        JSONObject meta = new JSONObject();
        try {
            JSONObject dev = status.optJSONObject("device");
            if (dev != null) {
                meta.put("应用版本", dev.optString("appVersion", "未知"));
                meta.put("机型", dev.optString("model", "未知"));
                meta.put("设备代号", dev.optString("device", "未知"));
                meta.put("系统", dev.optString("android", "未知"));
                meta.put("ABI", dev.optString("abi", "未知"));
            }
            meta.put("包名", app.getPackageName());
            meta.put("进程 PID", android.os.Process.myPid());
            meta.put("进程运行时长", durationText(Logs.uptimeMs()));
            Runtime rt = Runtime.getRuntime();
            meta.put("JVM 堆（已用/上限）", sizeText(rt.totalMemory() - rt.freeMemory())
                    + " / " + sizeText(rt.maxMemory()));
            File filesDir = app.getFilesDir();
            if (filesDir != null) {
                meta.put("files 目录", filesDir.getAbsolutePath());
                meta.put("files 可用空间", sizeText(availableBytes(filesDir)));
            }
            meta.put("日志文件", Logs.logFileOrNull() == null ? "未启用" : Logs.logFileOrNull().getAbsolutePath());
            meta.put("内存日志条数", Logs.size());
            meta.put("落盘丢弃条数", Logs.droppedCount());
        } catch (Throwable t) {
            try {
                meta.put("采集异常", String.valueOf(t));
            } catch (JSONException ignored) {
            }
        }
        return meta;
    }

    private static long availableBytes(File dir) {
        try {
            return dir.getUsableSpace();
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static String sizeText(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        }
        if (bytes < 1024L * 1024L) {
            return (bytes / 1024L) + " KB";
        }
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private static String durationText(long ms) {
        long sec = ms / 1000L;
        if (sec < 60L) {
            return sec + " 秒";
        }
        long min = sec / 60L;
        if (min < 60L) {
            return min + " 分 " + (sec % 60L) + " 秒";
        }
        return (min / 60L) + " 小时 " + (min % 60L) + " 分";
    }

    private static String jsonText(JSONObject o) {
        return o == null ? "{}" : o.toString();
    }

    private static String jsonText(JSONArray a) {
        return a == null ? "[]" : a.toString();
    }

    private static long parseLong(String raw, long def) {
        try {
            return Long.parseLong(raw == null ? "" : raw.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static int parseInt(String raw, int def) {
        try {
            return Integer.parseInt(raw == null ? "" : raw.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static int clampInt(int v, int min, int max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static int parseLevel(String raw, int def) {
        String s = raw == null ? "" : raw.trim().toUpperCase(Locale.US);
        if (s.length() == 0) {
            return def;
        }
        char c = s.charAt(0);
        if (c == 'V') {
            return Logs.V;
        }
        if (c == 'D') {
            return Logs.D;
        }
        if (c == 'I') {
            return Logs.I;
        }
        if (c == 'W') {
            return Logs.W;
        }
        if (c == 'E') {
            return Logs.E;
        }
        return def;
    }

    /** 自动更新状态：供 Web 后台轮询与 /api/update 使用。 */
    private JSONObject updateJson() throws JSONException {
        UpdateManager.State s = UpdateManager.get(app).getState();
        JSONObject u = new JSONObject();
        u.put("installedVersion", s.installedVersion == null ? "" : s.installedVersion);
        u.put("checking", s.checking);
        u.put("downloading", s.downloading);
        u.put("updateAvailable", s.updateAvailable);
        u.put("downloaded", s.downloaded);
        u.put("progress", s.progress);
        u.put("downloadedBytes", s.downloadedBytes);
        u.put("totalBytes", s.totalBytes);
        u.put("lastChecked", s.lastChecked);
        u.put("message", s.message == null ? "" : s.message);
        u.put("error", s.error == null ? "" : s.error);
        u.put("mirror", s.mirror == null ? "" : s.mirror);
        if (s.info != null) {
            u.put("version", s.info.version);
            u.put("tag", s.info.tag);
            u.put("title", s.info.title);
            u.put("htmlUrl", s.info.htmlUrl);
            u.put("assetName", s.info.assetName);
            u.put("size", s.info.size);
            u.put("digest", s.info.digest);
        }
        return u;
    }

    private HttpServer.Response handleDiag() throws JSONException {
        ensureCoreNonMic();
        String raw = CoreBridge.request("{\"cmd\":\"diag\"}");
        JSONObject o = new JSONObject(raw);
        o.put("serviceRunning", SpeakerService.isRunning());
        o.put("micDb", SpeakerService.lastMicDb());
        o.put("kwsCandidates", LocalKws.get().candidateCount());
        o.put("kwsAccepted", LocalKws.get().acceptedCount());
        o.put("kwsRejected", LocalKws.get().rejectedCount());
        o.put("kwsDroppedFrames", LocalKws.get().droppedFrames());
        o.put("kwsQueuedFrames", LocalKws.get().queuedFrames());
        o.put("kwsLastDecodeMs", LocalKws.get().lastDecodeMs());
        o.put("lastWakeLatencyMs", SpeakerService.lastWakeLatencyMs());
        o.put("device", deviceInfoJson());
        // 播放期性能诊断：壁纸视频逐帧间隔 + 音乐播放时主线程帧间隔
        o.put("videoCadence", PerfDiag.lastVideoSummary());
        o.put("uiWhileMusic", PerfDiag.lastUiSummary());
        return ok(o);
    }

    private HttpServer.Response handleErrorClear() throws JSONException {
        hub.clearLastError();
        app.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
                .edit().putString(KEY_LAST_ERROR, "").apply();
        return ok(new JSONObject());
    }

    // ---------------------------------------------------------------- 配置与备份

    private HttpServer.Response handlePatchConfig(HttpServer.Request req) throws JSONException {
        JSONObject rawPatch = bodyJson(req);
        JSONObject cur = Prefs.config(app);
        JSONObject clean = WebConfigHelper.sanitizePatch(rawPatch, cur);
        JSONObject camClean = clean.optJSONObject("camera");
        if (camClean != null && camClean.optBoolean("allowPhoto", false) && !Perms.hasCamera(app)) {
            // 相机权限只能在设备上授予：Web 端先拒绝打开，避免工具露出却每次拍照都失败
            return error(400, "需要先在设备上授予相机权限：设备上的「允许 AI 拍照」");
        }
        Prefs.patch(app, clean);
        return ok(new JSONObject().put("config", WebConfigHelper.maskConfigForRead(Prefs.config(app))));
    }

    private HttpServer.Response handleBackupExport() throws JSONException {
        JSONObject doc = new JSONObject();
        doc.put("schemaVersion", 1);
        doc.put("exportedAt", System.currentTimeMillis());
        doc.put("appVersion", appVersionString());
        doc.put("config", WebConfigHelper.maskConfigForRead(Prefs.config(app)));
        JSONArray alarms = new JSONArray();
        for (Alarm a : AlarmStore.all(app)) {
            alarms.put(a.toJson());
        }
        doc.put("alarms", alarms);
        return HttpServer.Response.json(200, doc.toString())
                .header("Content-Disposition", "attachment; filename=\"tangbao-backup.json\"");
    }

    private HttpServer.Response handleBackupRestore(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        JSONObject cfg = body.optJSONObject("config");
        if (cfg != null) {
            JSONObject clean = WebConfigHelper.sanitizePatch(cfg, Prefs.config(app));
            Prefs.patch(app, clean);
        }
        JSONArray alarms = body.optJSONArray("alarms");
        if (alarms != null) {
            List<Alarm> existing = new ArrayList<Alarm>(AlarmStore.all(app));
            for (Alarm a : existing) {
                AlarmStore.delete(app, a.id);
            }
            for (int i = 0; i < alarms.length(); i++) {
                JSONObject ao = alarms.optJSONObject(i);
                if (ao != null) {
                    Alarm a = Alarm.fromJson(ao);
                    AlarmStore.save(app, a);
                }
            }
        }
        return ok(new JSONObject()
                .put("config", WebConfigHelper.maskConfigForRead(Prefs.config(app)))
                .put("alarmCount", AlarmStore.all(app).size()));
    }

    // ---------------------------------------------------------------- 服务、音量与对话测试

    private HttpServer.Response handleServiceToggle(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        boolean on = body.optBoolean("on", false);
        if (on) {
            if (!Perms.hasMic(app)) {
                return error(400, "设备尚未授予麦克风权限，请在设备上确认录音权限后开启");
            }
            SpeakerService.setMicMuted(app, false);
            SpeakerService.start(app);
        } else {
            SpeakerService.stop(app);
        }
        JSONObject out = new JSONObject();
        out.put("enabled", Prefs.serviceOn(app));
        out.put("running", SpeakerService.isRunning());
        return ok(out);
    }

    /** 麦克风静音开关：只停采集/聆听，不停止常驻服务与音乐播放。 */
    private HttpServer.Response handleMicMute(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        boolean muted = body.optBoolean("muted", !Prefs.micMuted(app));
        SpeakerService.setMicMuted(app, muted);
        return ok(new JSONObject()
                .put("micMuted", Prefs.micMuted(app))
                .put("running", SpeakerService.isRunning()));
    }

    private HttpServer.Response handleVolume(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            return error(500, "设备不支持音量控制");
        }
        int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        try {
            if (body.has("percent")) {
                int p = Math.max(0, Math.min(100, body.optInt("percent", 50)));
                int vol = Math.max(0, Math.min(max, Math.round(max * (p / 100f))));
                am.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0);
            } else if (body.has("delta")) {
                int delta = body.optInt("delta", 0);
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                        delta >= 0 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER, 0);
            }
            if (body.has("mute")) {
                boolean mute = body.optBoolean("mute", false);
                if (Build.VERSION.SDK_INT >= 23) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                            mute ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE, 0);
                } else {
                    setStreamMuteLegacy(am, mute);
                }
            }
        } catch (Throwable t) {
            return error(400, "系统限制修改音量：" + t.getMessage());
        }
        return ok(readVolumeJson());
    }

    @SuppressWarnings("deprecation")
    private static void setStreamMuteLegacy(AudioManager am, boolean mute) {
        am.setStreamMute(AudioManager.STREAM_MUSIC, mute);
    }

    private HttpServer.Response handleVoiceAction(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        String action = body.optString("action", "").trim();
        if (!"start_listen".equals(action) && !"stop_speak".equals(action)) {
            return error(400, "不支持的动作：" + action);
        }
        if ("start_listen".equals(action) && !Perms.hasMic(app)) {
            return error(400, "缺少麦克风权限，无法开始聆听");
        }
        SpeakerService.command(app, new JSONObject().put("cmd", action).toString());
        return ok(new JSONObject().put("action", action));
    }

    /** 当前照片实际会发送到的视觉服务，供网页与遥控器展示。 */
    private HttpServer.Response handleVisionStatus() throws JSONException {
        ensureCoreNonMic();
        JSONObject v = new JSONObject(CoreBridge.request("{\"cmd\":\"vision_status\"}"));
        if (v.optBoolean("enabled", false)) {
            boolean camOk = Perms.hasCamera(app);
            v.put("cameraPermission", camOk);
            if (!camOk) {
                v.put("label", v.optString("label", "") + "（系统未授予相机权限，暂时无法拍照）");
            }
        }
        return ok(v);
    }

    private HttpServer.Response handleSimulateText(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        String text = body.optString("text", "").trim();
        if (text.length() == 0) {
            return error(400, "指令文本不能为空");
        }
        ensureCoreNonMic();
        String parseRaw = CoreBridge.request(new JSONObject().put("cmd", "skill_parse").put("text", text).toString());
        JSONObject parsed = new JSONObject(parseRaw);
        boolean isLocal = parsed.optBoolean("local", false);
        if (!isLocal && !SpeakerService.isRunning() && Perms.hasMic(app)) {
            // 手机「遥控器」发来文字时若常驻服务未开，先拉起播放链路，确保回复能在音箱上播出来
            SpeakerService.setMicMuted(app, false);
            SpeakerService.start(app);
        }
        JSONObject cmd = new JSONObject().put("cmd", "simulate_text").put("text", text);
        if (SpeakerService.isRunning() || isLocal) {
            SpeakerService.command(app, cmd.toString());
        } else {
            CoreBridge.request(cmd.toString());
        }
        return ok(new JSONObject()
                .put("local", isLocal)
                .put("intent", parsed.opt("intent")));
    }

    /**
     * 手机「遥控器」录制的语音直接发给音箱：接收 16kHz 单声道 16bit 小端 PCM 原始字节
     * （或 JSON {@code {"pcmB64":"..."}}），交给核心的 remote_voice_pcm 走 ASR → LLM/技能 → TTS。
     */
    private HttpServer.Response handleVoiceAudio(HttpServer.Request req) throws JSONException {
        byte[] pcm = req.body;
        String ctype = req.header("content-type");
        if (ctype != null && ctype.contains("application/json")) {
            JSONObject b = bodyJson(req);
            String b64 = b.optString("pcmB64", "");
            if (b64.isEmpty()) return error(400, "缺少 pcmB64 音频数据");
            try {
                pcm = Base64.decode(b64, Base64.DEFAULT);
            } catch (Throwable t) {
                return error(400, "pcmB64 解码失败");
            }
        }
        if (pcm == null || pcm.length < 3200 || (pcm.length % 2) != 0 || pcm.length > 1_900_000) {
            return error(400, "语音 PCM 长度需在 3.2KB–1.9MB 之间且为偶数字节（16kHz/16bit 单声道）");
        }
        ensureCoreNonMic();
        if (!SpeakerService.isRunning() && Perms.hasMic(app)) {
            SpeakerService.setMicMuted(app, false);
            SpeakerService.start(app);
        }
        String pcmB64 = Base64.encodeToString(pcm, Base64.NO_WRAP);
        CoreBridge.request(new JSONObject()
                .put("cmd", "remote_voice_pcm")
                .put("pcmB64", pcmB64)
                .toString());
        Logs.i(TAG, "收到手机遥控语音 PCM：" + pcm.length + " 字节，已送核心 ASR");
        return ok(new JSONObject()
                .put("bytes", pcm.length)
                .put("msg", "语音已发给音箱，正在识别与回复"));
    }

    private HttpServer.Response handleTestTts(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        String text = body.optString("text", "你好，我是糖包音箱，Web 后台测试播报正常").trim();
        if (text.length() == 0) {
            text = "你好，我是糖包音箱";
        }
        JSONObject cmd = new JSONObject().put("cmd", "test_tts").put("text", text);
        SpeakerService.command(app, cmd.toString());
        return ok(new JSONObject().put("msg", "已提交语音播报请求"));
    }

    private HttpServer.Response handleTestCmd(String cmdName, JSONObject cmdObj, long timeoutMs) throws JSONException {
        ensureCoreNonMic();
        long after = hub.currentCmdSeq(cmdName);
        String imm = CoreBridge.request(cmdObj.toString());
        JSONObject immObj = new JSONObject(imm);
        if (immObj.optBoolean("queued", false)) {
            JSONObject res = hub.awaitCommandResult(cmdName, after, timeoutMs);
            if (res == null) {
                return error(504, "等待核心响应超时");
            }
            if (!res.optBoolean("ok", false)) {
                return error(400, res.optString("reply", res.optString("msg", "执行失败")));
            }
            return ok(res);
        }
        return ok(immObj);
    }

    // ---------------------------------------------------------------- 唤醒与端侧模型

    private HttpServer.Response handleTemplatesList() throws JSONException {
        ensureCoreNonMic();
        String raw = CoreBridge.request("{\"cmd\":\"templates\"}");
        JSONObject o = new JSONObject(raw);
        o.put("kwsReady", LocalKws.get().isReady());
        o.put("kwsWords", LocalKws.get().activeWords());
        return ok(o);
    }

    private HttpServer.Response handleTemplateDelete(HttpServer.Request req) throws JSONException {
        String name = req.queryParam("name", "").trim();
        if (name.length() == 0) {
            return error(400, "缺少模板名称");
        }
        ensureCoreNonMic();
        String raw = CoreBridge.request(new JSONObject()
                .put("cmd", "delete_template").put("name", name).toString());
        return ok(new JSONObject(raw));
    }

    private HttpServer.Response handleWakeValidate(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        String raw = body.optString("words", "");
        Set<String> tokens = loadKwsTokens();
        WakeWords.Built built = WakeWords.build(raw, tokens);
        JSONObject out = new JSONObject();
        out.put("labels", new JSONArray(built.labels));
        out.put("warnings", new JSONArray(built.warnings));
        out.put("keywordsText", built.keywordsText);
        return ok(out);
    }

    private Set<String> loadKwsTokens() {
        try {
            File f = new File(new File(app.getFilesDir(), "kws"), LocalKws.FILE_TOKENS);
            if (f.isFile()) {
                byte[] buf = readFileBytes(f);
                return WakeWords.parseTokenSet(new String(buf, "UTF-8"));
            }
            byte[] asset = readAsset(LocalKws.ASSET_DIR + "/" + LocalKws.FILE_TOKENS);
            if (asset != null) {
                return WakeWords.parseTokenSet(new String(asset, "UTF-8"));
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private HttpServer.Response handleAsrInstall() throws JSONException {
        final AsrModelManager mgr = AsrModelManager.get(app);
        if (mgr.isInstalled()) {
            LocalAsr.get().invalidate(true);
            return ok(new JSONObject().put("msg", "端侧识别模型已安装，正在加载"));
        }
        if (mgr.assetsAvailable()) {
            boolean okInstall = mgr.installFromAssets();
            if (!okInstall) {
                return error(500, "内置模型安装失败");
            }
            LocalAsr.get().invalidate(true);
            return ok(new JSONObject().put("msg", "内置端侧识别模型已安装"));
        }
        if (mgr.isDownloading()) {
            return ok(new JSONObject().put("msg", "模型正在后台下载中"));
        }
        mgr.download(new AsrModelManager.Callback() {
            @Override
            public void onProgress(long done, long total, String file) {
            }

            @Override
            public void onDone(boolean success, String err) {
                if (success) {
                    LocalAsr.get().invalidate(true);
                }
            }

            @Override
            public void onCancelled() {
            }
        });
        return ok(new JSONObject().put("msg", "已启动端侧识别模型后台下载"));
    }

    // ---------------------------------------------------------------- 音乐

    private HttpServer.Response handleMusicImport(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        String content = body.optString("content", "");
        if (content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 4 * 1024 * 1024) {
            return error(400, "音源内容超过 4MB 上限，未做任何修改");
        }
        content = content.trim();
        if (content.isEmpty()) {
            return error(400, "音源 JSON 内容不能为空");
        }
        ensureCoreNonMic();
        String raw = CoreBridge.request(new JSONObject()
                .put("cmd", "music_import")
                .put("content", content)
                .toString());
        JSONObject res = new JSONObject(raw);
        if (!res.optBoolean("ok", false)) {
            return error(400, res.optString("msg", "无法识别音源配置"));
        }
        JSONObject music = res.optJSONObject("music");
        if (music != null) {
            Prefs.patch(app, new JSONObject().put("music", music));
        }
        return ok(new JSONObject()
                .put("count", res.optInt("count", 1))
                .put("music", music == null ? new JSONObject() : music)
                .put("config", WebConfigHelper.maskConfigForRead(Prefs.config(app))));
    }

    private HttpServer.Response handleMusicSourceSave(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        ensureCoreNonMic();
        JSONObject src = body.optJSONObject("source");
        JSONObject cmd = new JSONObject()
                .put("cmd", "music_source_save")
                .put("source", src != null ? src : body);
        String raw = CoreBridge.request(cmd.toString());
        JSONObject res = new JSONObject(raw);
        if (!res.optBoolean("ok", false)) {
            return error(400, res.optString("msg", "保存音源失败"));
        }
        JSONObject music = res.optJSONObject("music");
        if (music != null) {
            Prefs.patch(app, new JSONObject().put("music", music));
        }
        return ok(new JSONObject()
                .put("music", music == null ? new JSONObject() : music)
                .put("source", res.optJSONObject("source") == null ? new JSONObject() : res.optJSONObject("source"))
                .put("config", WebConfigHelper.maskConfigForRead(Prefs.config(app))));
    }

    private HttpServer.Response handleMusicSourceDelete(HttpServer.Request req) throws JSONException {
        String id = req.queryParam("id", "").trim();
        if (id.length() == 0) {
            id = bodyJson(req).optString("id", "").trim();
        }
        if (id.length() == 0) {
            return error(400, "缺少音源 id");
        }
        ensureCoreNonMic();
        String raw = CoreBridge.request(new JSONObject()
                .put("cmd", "music_source_delete")
                .put("id", id)
                .toString());
        JSONObject res = new JSONObject(raw);
        if (!res.optBoolean("ok", false)) {
            return error(400, res.optString("msg", "删除音源失败"));
        }
        JSONObject music = res.optJSONObject("music");
        if (music != null) {
            Prefs.patch(app, new JSONObject().put("music", music));
        }
        return ok(new JSONObject()
                .put("music", music == null ? new JSONObject() : music)
                .put("config", WebConfigHelper.maskConfigForRead(Prefs.config(app))));
    }

    private HttpServer.Response handleMusicSourceCmd(HttpServer.Request req, String cmdName) throws JSONException {
        JSONObject body = bodyJson(req);
        body.put("cmd", cmdName);
        ensureCoreNonMic();
        String raw = CoreBridge.request(body.toString());
        JSONObject res = new JSONObject(raw);
        if (!res.optBoolean("ok", false)) {
            return error(400, res.optString("msg", "操作失败"));
        }
        JSONObject music = res.optJSONObject("music");
        if (music != null) {
            Prefs.patch(app, new JSONObject().put("music", music));
        }
        return ok(new JSONObject()
                .put("music", music == null ? new JSONObject() : music)
                .put("config", WebConfigHelper.maskConfigForRead(Prefs.config(app))));
    }

    private HttpServer.Response handleMusicSourceTest(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        JSONObject cmd = new JSONObject()
                .put("cmd", "music_source_test")
                .put("id", body.optString("id", "").trim());
        return handleTestCmd("music_source_test", cmd, 20_000L);
    }

    private HttpServer.Response handleBookTest(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        JSONObject cmd = new JSONObject().put("cmd", "book_test");
        if (body.has("baseUrl")) {
            cmd.put("baseUrl", body.optString("baseUrl", "").trim());
        }
        if (body.has("token")) {
            cmd.put("token", body.optString("token", "").trim());
        }
        return handleTestCmd("book_test", cmd, 15_000L);
    }

    private HttpServer.Response handleBookList(HttpServer.Request req) throws JSONException {
        String kw;
        int limit;
        if (isGet(req)) {
            kw = req.queryParam("keyword", req.queryParam("q", "")).trim();
            limit = parseInt(req.queryParam("limit", "30"), 30);
        } else {
            JSONObject body = bodyJson(req);
            kw = body.optString("keyword", body.optString("q", "")).trim();
            limit = body.optInt("limit", 30);
        }
        JSONObject cmd = new JSONObject()
                .put("cmd", "book_list")
                .put("keyword", kw)
                .put("limit", limit);
        return handleTestCmd("book_list", cmd, 15_000L);
    }

    private HttpServer.Response handleBookPlay(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        ensureCoreNonMic();
        JSONObject cmd = new JSONObject(body.toString());
        cmd.put("cmd", "book_play");
        long after = hub.currentCmdSeq("book_play");
        CoreBridge.request(cmd.toString());
        JSONObject res = hub.awaitCommandResult("book_play", after, 18_000L);
        if (res == null) {
            return error(504, "等待绘本服务响应超时");
        }
        if (!res.optBoolean("ok", false)) {
            return error(400, res.optString("reply", res.optString("msg", "绘本播放失败")));
        }
        if (!SpeakerService.isRunning() && res.has("url")) {
            final JSONObject playObj = new JSONObject(res.toString());
            main.post(new Runnable() {
                @Override
                public void run() {
                    MusicPlayer.get(app).playResolved(playObj, false);
                }
            });
        }
        return ok(res);
    }

    private HttpServer.Response handleMusicSearch(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        String kw = body.optString("keyword", "").trim();
        if (kw.length() == 0) {
            return error(400, "请输入搜歌关键词");
        }
        String src = body.optString("source", "").trim();
        ensureCoreNonMic();
        long after = hub.currentMusicSearchSeq();
        JSONObject cmd = new JSONObject().put("cmd", "music_search").put("keyword", kw);
        if (src.length() > 0) {
            cmd.put("source", src);
        }
        CoreBridge.request(cmd.toString());
        JSONObject res = hub.awaitMusicSearch(after, 18_000L);
        if (res == null) {
            return error(504, "搜歌超时，请检查音源配置或网络连接");
        }
        return ok(res);
    }

    private HttpServer.Response handleMusicPlaylistSearch(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        String kw = body.optString("keyword", body.optString("query", "")).trim();
        if (kw.length() == 0) {
            return error(400, "请输入歌单关键词，如：睡前、助眠、开车");
        }
        String src = body.optString("source", "").trim();
        int limit = clampInt(body.optInt("limit", 5), 1, 10);
        ensureCoreNonMic();
        long after = hub.currentCmdSeq("music_playlist_search");
        JSONObject cmd = new JSONObject()
                .put("cmd", "music_playlist_search")
                .put("keyword", kw)
                .put("limit", limit);
        if (src.length() > 0) {
            cmd.put("source", src);
        }
        CoreBridge.request(cmd.toString());
        JSONObject res = hub.awaitCommandResult("music_playlist_search", after, 18_000L);
        if (res == null) {
            return error(504, "搜歌单超时，请检查网络连接");
        }
        if (!res.optBoolean("ok", false)) {
            return error(400, res.optString("reply", res.optString("msg", "未找到相关歌单")));
        }
        return ok(res);
    }

    private HttpServer.Response handleMusicPlaylistPlay(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        ensureCoreNonMic();
        JSONObject cmd = new JSONObject(body.toString());
        cmd.put("cmd", "music_playlist_play");
        long after = hub.currentCmdSeq("music_playlist_play");
        CoreBridge.request(cmd.toString());
        JSONObject res = hub.awaitCommandResult("music_playlist_play", after, 20_000L);
        if (res == null) {
            return error(504, "加载歌单超时，请稍后重试");
        }
        if (!res.optBoolean("ok", false)) {
            return error(400, res.optString("reply", res.optString("msg", "歌单播放失败")));
        }
        if (!SpeakerService.isRunning() && res.has("url")) {
            final JSONObject playObj = new JSONObject(res.toString());
            main.post(new Runnable() {
                @Override
                public void run() {
                    MusicPlayer.get(app).playResolved(playObj, false);
                }
            });
        }
        return ok(res);
    }

    private HttpServer.Response handleMusicPlay(HttpServer.Request req) throws JSONException {
        final JSONObject body = bodyJson(req);
        final JSONObject track = body.optJSONObject("track");
        final String query = body.optString("query", "").trim();
        final String source = body.optString("source", "").trim();
        final String playMode = body.optString("playMode", "").trim();
        if (track == null && query.length() == 0
                && Prefs.getString(app, "music.directUrl", "").length() == 0) {
            return error(400, "请提供歌曲或关键词");
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                MusicPlayer mp = MusicPlayer.get(app);
                if (track != null) {
                    if (playMode.length() > 0) {
                        mp.setPlayMode(playMode);
                    }
                    mp.playTrack(track);
                } else {
                    mp.playByQuery(query, source, playMode);
                }
            }
        });
        return ok(new JSONObject().put("msg", "已开始播放"));
    }

    private HttpServer.Response handleMusicControl(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        final String action = body.optString("action", "").trim();
        final int posMs = body.optInt("positionMs", 0);
        final int deltaMs = body.optInt("deltaMs", 0);
        final String reqMode = body.optString("playMode", body.optString("mode", "order")).trim();
        if (!"pause".equals(action) && !"resume".equals(action)
                && !"next".equals(action) && !"prev".equals(action)
                && !"stop".equals(action) && !"seek".equals(action)
                && !"seekBy".equals(action) && !"mode".equals(action)
                && !"cycleMode".equals(action) && !"loop_single".equals(action)
                && !"loop_order".equals(action) && !"shuffle".equals(action)) {
            return error(400, "不支持的播放控制：" + action);
        }
        // 所有 MusicPlayer 状态变更都排到主线程串行执行（队列/洗牌袋不是线程安全的），
        // 这里最多等 600ms 取回模式供响应；超时也不影响动作本身。
        final String[] out = new String[]{MusicPlayer.MODE_ORDER, ""};
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    MusicPlayer mp = MusicPlayer.get(app);
                    if ("cycleMode".equals(action)) {
                        mp.cyclePlayMode();
                    } else if ("mode".equals(action)) {
                        mp.setPlayMode(reqMode);
                    } else if ("loop_single".equals(action)) {
                        mp.setPlayMode(MusicPlayer.MODE_SINGLE);
                    } else if ("loop_order".equals(action)) {
                        mp.setPlayMode(MusicPlayer.MODE_ORDER);
                    } else if ("shuffle".equals(action)) {
                        mp.setPlayMode(MusicPlayer.MODE_SHUFFLE);
                    } else if ("pause".equals(action)) {
                        mp.pause();
                    } else if ("resume".equals(action)) {
                        mp.resume();
                    } else if ("next".equals(action)) {
                        mp.next();
                    } else if ("prev".equals(action)) {
                        mp.previous();
                    } else if ("seek".equals(action)) {
                        mp.seekTo(posMs);
                    } else if ("seekBy".equals(action)) {
                        mp.seekBy(deltaMs);
                    } else {
                        mp.stop();
                    }
                    out[0] = mp.playMode();
                    out[1] = mp.playModeText();
                } catch (Throwable t) {
                    Logs.w(TAG, "music control failed: " + action, t);
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(600L, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        String nextMode = out[0];
        String nextModeText = out[1];
        return ok(new JSONObject()
                .put("action", action)
                .put("playMode", nextMode)
                .put("playModeText", nextModeText));
    }

    // ---------------------------------------------------------------- 天气

    private HttpServer.Response handleWeatherRefresh() throws JSONException {
        ensureCoreNonMic();
        long after = hub.currentWeatherSeq();
        CoreBridge.request("{\"cmd\":\"weather_refresh\"}");
        JSONObject w = hub.awaitWeather(after, 15_000L);
        if (w == null) {
            return error(504, "刷新天气超时，请检查网络或城市名称");
        }
        return ok(new JSONObject().put("weather", w));
    }

    private HttpServer.Response handleWeatherLocate(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        boolean preview = body.optBoolean("preview", false);
        String command = preview ? "weather_ip_preview" : "weather_locate";
        JSONObject cmd = new JSONObject().put("cmd", command);
        if (body.has("lat") && body.has("lon")) {
            cmd.put("lat", body.optDouble("lat", 0.0));
            cmd.put("lon", body.optDouble("lon", 0.0));
        }
        if (body.has("city")) {
            cmd.put("city", body.optString("city", ""));
        }
        ensureCoreNonMic();
        long after = hub.currentCmdSeq(command);
        CoreBridge.request(cmd.toString());
        JSONObject res = hub.awaitCommandResult(command, after, preview ? 17_000L : 15_000L);
        if (res == null) {
            return error(504, "IP 定位超时，请稍后再试或手动输入城市");
        }
        if (!res.optBoolean("ok", false)) {
            return error(400, res.optString("msg", "定位失败"));
        }
        if (preview) {
            return ok(new JSONObject().put("locate", res));
        }
        String city = res.optString("city", "").trim();
        double lat = res.optDouble("lat", 0.0);
        double lon = res.optDouble("lon", 0.0);
        JSONObject patch = new JSONObject();
        if (city.length() > 0) {
            patch.put("city", city);
        }
        patch.put("lat", lat);
        patch.put("lon", lon);
        Prefs.patch(app, new JSONObject().put("weather", patch));
        return ok(new JSONObject()
                .put("locate", res)
                .put("config", WebConfigHelper.maskConfigForRead(Prefs.config(app))));
    }

    // ---------------------------------------------------------------- 闹钟 / 节假日 / 倒计时

    private HttpServer.Response handleAlarmList() throws JSONException {
        ensureCoreNonMic();
        List<Alarm> list = AlarmStore.all(app);
        long now = System.currentTimeMillis();
        JSONArray arr = new JSONArray();
        for (Alarm a : list) {
            JSONObject item = a.toJson();
            JSONObject info = AlarmStore.nextInfo(app, a, now);
            item.put("desc", info.optString("desc", a.desc));
            item.put("nextInfo", info);
            arr.put(item);
        }
        return ok(new JSONObject().put("alarms", arr));
    }

    private HttpServer.Response handleAlarmSave(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        Alarm a = Alarm.fromJson(body);
        if (a.hour < 0 || a.hour > 23) {
            a.hour = 7;
        }
        if (a.minute < 0 || a.minute > 59) {
            a.minute = 0;
        }
        if (a.label == null || a.label.trim().length() == 0) {
            a.label = "闹钟";
        }
        if (!a.hasRules()) {
            JSONArray r = new JSONArray();
            r.put(Alarm.rule("daily"));
            a.rules = r;
        }
        AlarmStore.save(app, a);
        Alarm saved = AlarmStore.get(app, a.id);
        JSONObject out = saved == null ? a.toJson() : saved.toJson();
        if (saved != null) {
            out.put("nextInfo", AlarmStore.nextInfo(app, saved, System.currentTimeMillis()));
            out.put("desc", out.optJSONObject("nextInfo").optString("desc", saved.desc));
        }
        return ok(new JSONObject().put("alarm", out));
    }

    private HttpServer.Response handleAlarmDelete(HttpServer.Request req) throws JSONException {
        String id = req.queryParam("id", "").trim();
        if (id.length() == 0) {
            return error(400, "缺少闹钟 ID");
        }
        AlarmStore.delete(app, id);
        return ok(new JSONObject().put("deleted", id));
    }

    private HttpServer.Response handleAlarmToggle(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        String id = body.optString("id", "").trim();
        Alarm existing = AlarmStore.get(app, id);
        if (existing == null) {
            return error(404, "闹钟不存在");
        }
        boolean enabled = body.has("enabled") ? body.optBoolean("enabled", true) : !existing.enabled;
        AlarmStore.setEnabled(app, id, enabled);
        Alarm updated = AlarmStore.get(app, id);
        return ok(new JSONObject().put("alarm", updated == null ? existing.toJson() : updated.toJson()));
    }

    private HttpServer.Response handleAlarmSkip(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        String id = body.optString("id", "").trim();
        Alarm existing = AlarmStore.get(app, id);
        if (existing == null) {
            return error(404, "闹钟不存在");
        }
        existing.skipNext = body.has("skipNext") ? body.optBoolean("skipNext", false) : !existing.skipNext;
        AlarmStore.save(app, existing);
        Alarm updated = AlarmStore.get(app, id);
        return ok(new JSONObject().put("alarm", updated == null ? existing.toJson() : updated.toJson()));
    }

    private HttpServer.Response handleAlarmPreview(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        Alarm a = Alarm.fromJson(body);
        ensureCoreNonMic();
        JSONObject info = AlarmStore.nextInfo(app, a, System.currentTimeMillis());
        return ok(new JSONObject().put("nextInfo", info));
    }

    private HttpServer.Response handleHolidayStatus() throws JSONException {
        ensureCoreNonMic();
        return ok(AlarmStore.holidayStatus(app));
    }

    private HttpServer.Response handleHolidayRefresh(HttpServer.Request req) throws JSONException {
        ensureCoreNonMic();
        int y = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR);
        JSONObject cmd = new JSONObject()
                .put("cmd", "holiday_refresh")
                .put("years", new JSONArray().put(y - 1).put(y).put(y + 1));
        long after = hub.currentCmdSeq("holiday_refresh");
        CoreBridge.request(cmd.toString());
        JSONObject res = hub.awaitCommandResult("holiday_refresh", after, 18_000L);
        JSONObject st = AlarmStore.holidayStatus(app);
        if (res != null && !res.optBoolean("ok", true)) {
            return error(502, res.optString("reply", "更新节假日数据失败"));
        }
        return ok(st);
    }

    private HttpServer.Response handleTimerCreate(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        long ms = body.optLong("ms", 0L);
        if (ms <= 0 && body.has("seconds")) {
            ms = body.optLong("seconds", 0L) * 1000L;
        }
        if (ms <= 0 && body.has("minutes")) {
            ms = body.optLong("minutes", 0L) * 60_000L;
        }
        String label = body.optString("label", "");
        JSONObject res = SkillRouter.get(app).createTimer(ms, label, false);
        if (!res.optBoolean("ok", false)) {
            return error(400, res.optString("msg", "创建倒计时失败"));
        }
        res.put("timers", SkillRouter.get(app).listTimers());
        return ok(res);
    }

    // ---------------------------------------------------------------- 相册与上传

    private File builtinAlbumDir() {
        File d = new File(app.getFilesDir(), "album");
        if (!d.isDirectory()) {
            d.mkdirs();
        }
        return d;
    }

    private File resolveStorageBase() {
        File a = new File("/storage/emulated/0");
        if (a.isDirectory()) {
            return a;
        }
        File b = new File("/sdcard");
        if (b.isDirectory()) {
            return b;
        }
        File c = Environment.getExternalStorageDirectory();
        if (c != null && c.isDirectory()) {
            return c;
        }
        return builtinAlbumDir();
    }

    private HttpServer.Response handleAlbumFolders(HttpServer.Request req) throws JSONException {
        File builtin = builtinAlbumDir();
        String path = req.queryParam("path", "").trim();
        File cur = path.length() == 0 ? resolveStorageBase() : new File(path);
        if (!cur.isDirectory()) {
            cur = builtin;
        }

        JSONObject out = new JSONObject();
        out.put("builtinFolder", builtin.getAbsolutePath());
        out.put("builtinCount", PhotoStore.list(app, builtin.getAbsolutePath()).size());
        out.put("current", cur.getAbsolutePath());
        File parent = cur.getParentFile();
        out.put("parent", parent == null ? "" : parent.getAbsolutePath());
        out.put("hasImagesPermission", Perms.hasImages(app));

        JSONArray list = new JSONArray();
        File[] subs = null;
        if (cur.equals(builtin) || Perms.hasImages(app) || cur.canRead()) {
            subs = cur.listFiles(new FileFilter() {
                @Override
                public boolean accept(File f) {
                    return f.isDirectory() && !f.getName().startsWith(".");
                }
            });
        }
        if (subs != null) {
            List<File> dirs = new ArrayList<File>();
            Collections.addAll(dirs, subs);
            Collections.sort(dirs, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    return a.getName().compareToIgnoreCase(b.getName());
                }
            });
            for (File d : dirs) {
                JSONObject item = new JSONObject();
                item.put("name", d.getName());
                item.put("path", d.getAbsolutePath());
                item.put("count", PhotoStore.list(app, d.getAbsolutePath()).size());
                list.put(item);
            }
        } else {
            out.put("blocked", true);
        }
        out.put("folders", list);
        return ok(out);
    }

    private HttpServer.Response handleAlbumPhotos(HttpServer.Request req) throws JSONException {
        String folder = req.queryParam("folder", "").trim();
        if (folder.length() == 0) {
            folder = Prefs.getString(app, "album.folder", "");
        }
        if (folder.length() == 0) {
            folder = builtinAlbumDir().getAbsolutePath();
        }
        List<String> paths = PhotoStore.list(app, folder);
        String builtinPath = canonical(builtinAlbumDir());
        JSONArray arr = new JSONArray();
        for (int i = 0; i < paths.size(); i++) {
            File f = new File(paths.get(i));
            JSONObject o = new JSONObject();
            o.put("name", f.getName());
            o.put("path", f.getAbsolutePath());
            o.put("size", f.length());
            String fp = canonical(f);
            o.put("deletable", builtinPath.length() > 0 && fp.startsWith(builtinPath + File.separator));
            arr.put(o);
        }
        return ok(new JSONObject().put("folder", folder).put("photos", arr));
    }

    private HttpServer.Response handleAlbumThumb(HttpServer.Request req) {
        String rawPath = req.queryParam("path", "").trim();
        if (rawPath.length() == 0) {
            return error(400, "缺少 path 参数");
        }
        File target = new File(rawPath);
        if (!isAllowedImageFile(target)) {
            return error(403, "无权访问该路径");
        }
        Bitmap bmp = PhotoStore.load(target.getAbsolutePath(), 360, 360);
        if (bmp == null) {
            return error(404, "图片无法解码");
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 82, bos);
        return HttpServer.Response.bytes(200, "image/jpeg", bos.toByteArray())
                .header("Cache-Control", "private, max-age=300");
    }

    private HttpServer.Response handleAlbumUpload(HttpServer.Request req) throws JSONException {
        if (req.body == null || req.body.length == 0) {
            return error(400, "上传图片内容为空");
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(req.body, 0, req.body.length, opts);
        if (opts.outWidth <= 0 || opts.outHeight <= 0) {
            return error(400, "不是有效的图片文件");
        }
        String name = WebConfigHelper.safeUploadFileName(req.queryParam("name", ""));
        File dir = builtinAlbumDir();
        File out = new File(dir, name);
        if (out.exists()) {
            int dot = name.lastIndexOf('.');
            String stem = dot > 0 ? name.substring(0, dot) : name;
            String ext = dot > 0 ? name.substring(dot) : ".jpg";
            out = new File(dir, stem + "_" + (System.currentTimeMillis() % 100000) + ext);
        }
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(out);
            fos.write(req.body);
            fos.flush();
        } catch (Exception e) {
            return error(500, "保存图片失败：" + e.getMessage());
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable ignored) {
                }
            }
        }
        PhotoStore.clearCache();

        boolean autoUse = "1".equals(req.queryParam("autoUse", "1"))
                || "true".equalsIgnoreCase(req.queryParam("autoUse", "true"));
        if (autoUse) {
            String curFolder = Prefs.getString(app, "album.folder", "");
            JSONObject alb = new JSONObject();
            if (curFolder.length() == 0) {
                alb.put("folder", dir.getAbsolutePath());
                alb.put("enabled", true);
            } else {
                // 通知 AlbumView 重载图片列表
                alb.put("enabled", Prefs.getBool(app, "album.enabled", true));
            }
            Prefs.patch(app, new JSONObject().put("album", alb));
        }

        return ok(new JSONObject()
                .put("file", out.getName())
                .put("path", out.getAbsolutePath())
                .put("folder", dir.getAbsolutePath())
                .put("width", opts.outWidth)
                .put("height", opts.outHeight));
    }

    private HttpServer.Response handleBackgroundUpload(HttpServer.Request req) throws JSONException {
        if (req.body == null || req.body.length == 0) {
            return error(400, "上传文件内容为空");
        }
        String rawType = req.queryParam("type", "html").trim().toLowerCase(java.util.Locale.US);
        String type = "video".equals(rawType) ? "video" : "html";
        String name = WebConfigHelper.safeBackgroundFileName(req.queryParam("name", ""), type);

        File dir = new File(app.getFilesDir(), "backgrounds");
        if (!dir.isDirectory()) {
            dir.mkdirs();
        }
        File out = new File(dir, name);
        if (out.exists()) {
            int dot = name.lastIndexOf('.');
            String stem = dot > 0 ? name.substring(0, dot) : name;
            String ext = dot > 0 ? name.substring(dot) : ("video".equals(type) ? ".mp4" : ".html");
            out = new File(dir, stem + "_" + (System.currentTimeMillis() % 100000) + ext);
        }
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(out);
            fos.write(req.body);
            fos.flush();
        } catch (Exception e) {
            return error(500, "保存背景文件失败：" + e.getMessage());
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable ignored) {
                }
            }
        }

        String localUri = "local://" + out.getName();
        JSONObject alb = new JSONObject();
        alb.put("enabled", true);
        alb.put("mode", type);
        alb.put("video".equals(type) ? "videoSource" : "htmlSource", localUri);
        Prefs.patch(app, new JSONObject().put("album", alb));

        return ok(new JSONObject()
                .put("file", out.getName())
                .put("mode", type)
                .put("localUri", localUri)
                .put("config", WebConfigHelper.maskConfigForRead(Prefs.config(app))));
    }

    private HttpServer.Response handleAlbumPhotoDelete(HttpServer.Request req) throws JSONException {
        String name = req.queryParam("name", "").trim();
        if (name.length() == 0) {
            return error(400, "缺少文件名");
        }
        File dir = builtinAlbumDir();
        File f = new File(dir, new File(name).getName());
        String dirCan = canonical(dir);
        String fileCan = canonical(f);
        if (dirCan.length() == 0 || !fileCan.startsWith(dirCan + File.separator)) {
            return error(403, "仅允许删除内置相册目录中的照片");
        }
        if (!f.isFile() || !f.delete()) {
            return error(404, "文件不存在或无法删除");
        }
        PhotoStore.clearCache();
        Prefs.patch(app, new JSONObject().put("album",
                new JSONObject().put("enabled", Prefs.getBool(app, "album.enabled", false))));
        return ok(new JSONObject().put("deleted", f.getName()));
    }

    private boolean isAllowedImageFile(File target) {
        if (!target.isFile()) {
            return false;
        }
        String cand = canonical(target);
        if (cand.length() == 0) {
            return false;
        }
        String low = cand.toLowerCase(Locale.US);
        if (!low.endsWith(".jpg") && !low.endsWith(".jpeg") && !low.endsWith(".png")
                && !low.endsWith(".webp") && !low.endsWith(".bmp")) {
            return false;
        }
        String builtin = canonical(builtinAlbumDir());
        if (builtin.length() > 0 && cand.startsWith(builtin + File.separator)) {
            return true;
        }
        String configured = Prefs.getString(app, "album.folder", "");
        if (configured.length() > 0) {
            String cfgCan = canonical(new File(configured));
            if (cfgCan.length() > 0 && cand.startsWith(cfgCan + File.separator)) {
                return true;
            }
        }
        return false;
    }

    private static String canonical(File f) {
        try {
            return f.getCanonicalPath();
        } catch (Throwable t) {
            return "";
        }
    }

    // ---------------------------------------------------------------- Web 后台自身配置

    private HttpServer.Response handleWebConfig(HttpServer.Request req) throws JSONException {
        JSONObject body = bodyJson(req);
        boolean enabled = body.has("enabled")
                ? body.optBoolean("enabled", true)
                : Prefs.getBool(app, "web.enabled", true);
        int port = body.has("port")
                ? WebConfigHelper.clampPort(body.optInt("port", 8080))
                : Prefs.getInt(app, "web.port", 8080);
        boolean showHint = body.has("showHint")
                ? body.optBoolean("showHint", true)
                : Prefs.getBool(app, "web.showHint", true);

        String pin = Prefs.getString(app, "web.pin", "");
        boolean pinChanged = false;
        if (body.optBoolean("clearPin", false)) {
            pin = "";
            pinChanged = true;
        } else if (body.has("pin")) {
            String nextPin = body.optString("pin", "").trim();
            if (!nextPin.equals(pin)) {
                pin = nextPin;
                pinChanged = true;
            }
        }

        int oldPort = Prefs.getInt(app, "web.port", 8080);
        boolean oldEnabled = Prefs.getBool(app, "web.enabled", true);

        JSONObject webPatch = new JSONObject()
                .put("enabled", enabled)
                .put("port", port)
                .put("pin", pin)
                .put("showHint", showHint);
        Prefs.patch(app, new JSONObject().put("web", webPatch));
        if (pinChanged) {
            auth.setPin(pin);
        }

        boolean needRestart = (enabled != oldEnabled) || (port != oldPort);
        if (needRestart) {
            server.scheduleReload(350L);
        }

        JSONObject resp = new JSONObject();
        resp.put("enabled", enabled);
        resp.put("port", port);
        resp.put("hasPin", pin.length() > 0);
        resp.put("showHint", showHint);
        resp.put("restarting", needRestart);
        resp.put("urls", new JSONArray(NetUtil.urls(port)));
        HttpServer.Response r = ok(resp);
        if (pinChanged && pin.length() == 0) {
            r.addCookie(auth.buildClearCookie());
        }
        return r;
    }

    // ---------------------------------------------------------------- 工具方法

    private void ensureCoreNonMic() {
        if (!CoreBridge.get().isInited()) {
            CoreBridge.get().ensureInit(app);
        }
        CoreBridge.get().startEventPump();
    }

    private JSONObject readVolumeJson() throws JSONException {
        JSONObject v = new JSONObject();
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            v.put("percent", 0);
            v.put("muted", false);
            return v;
        }
        int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        int pct = Math.round(cur * 100f / max);
        boolean muted = cur == 0;
        if (Build.VERSION.SDK_INT >= 23) {
            try {
                muted = Api23Audio.isMuted(am);
            } catch (Throwable ignored) {
            }
        }
        v.put("current", cur);
        v.put("max", max);
        v.put("percent", pct);
        v.put("muted", muted);
        return v;
    }

    private JSONObject deviceInfoJson() throws JSONException {
        JSONObject d = new JSONObject();
        d.put("appVersion", appVersionString());
        int major = webViewMajor;
        if (major < 0) {
            major = WebViewSupport.systemWebViewMajor(app);
            webViewMajor = major;
        }
        d.put("webViewMajor", major);
        d.put("webViewTip", WebViewSupport.oldWebViewTip(major));
        d.put("model", Build.MODEL == null ? "未知" : Build.MODEL);
        d.put("device", Build.DEVICE == null ? "未知" : Build.DEVICE);
        d.put("android", "Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
        d.put("abi", abiString());
        return d;
    }

    private String appVersionString() {
        try {
            PackageInfo pi = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            return (pi.versionName == null ? "1.6.0" : pi.versionName) + " (" + code + ")";
        } catch (Throwable t) {
            return "1.6.0";
        }
    }

    private static String abiString() {
        try {
            if (Build.VERSION.SDK_INT >= 21 && Build.SUPPORTED_ABIS != null
                    && Build.SUPPORTED_ABIS.length > 0) {
                return Build.SUPPORTED_ABIS[0];
            }
            return Build.CPU_ABI == null ? "未知" : Build.CPU_ABI;
        } catch (Throwable t) {
            return "未知";
        }
    }

    private byte[] readAsset(String assetPath) {
        InputStream in = null;
        try {
            in = app.getAssets().open(assetPath);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static byte[] readFileBytes(File f) throws Exception {
        InputStream in = new java.io.FileInputStream(f);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.max(256, f.length()));
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isGet(HttpServer.Request req) {
        return "GET".equals(req.method);
    }

    private static boolean isPost(HttpServer.Request req) {
        return "POST".equals(req.method);
    }

    private static JSONObject bodyJson(HttpServer.Request req) throws JSONException {
        String raw = req.bodyText().trim();
        if (raw.length() == 0) {
            return new JSONObject();
        }
        return new JSONObject(raw);
    }

    private static HttpServer.Response ok(JSONObject data) throws JSONException {
        if (!data.has("ok")) {
            data.put("ok", true);
        }
        return HttpServer.Response.json(200, data.toString());
    }

    private static HttpServer.Response error(int status, String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("msg", msg == null ? "请求失败" : msg);
        } catch (JSONException ignored) {
        }
        return HttpServer.Response.json(status, o.toString());
    }

    private static final class Api23Audio {
        static boolean isMuted(AudioManager am) {
            return am.isStreamMute(AudioManager.STREAM_MUSIC);
        }
    }
}
