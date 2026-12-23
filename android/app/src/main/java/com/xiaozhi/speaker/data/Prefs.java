package com.xiaozhi.speaker.data;

import android.content.Context;
import android.content.SharedPreferences;

import com.xiaozhi.speaker.core.CoreBridge;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 配置中心：一份 JSON 同时喂给 UI 与 Rust（{@link CoreBridge#setConfig}）。
 *
 * <p>读写路径用点号表示嵌套，例如 {@code "dialog.continuous"}。
 * 任何写入都会深度合并、落盘、通知 Rust 与所有监听者。
 */
public final class Prefs {

    private static final String FILE = "xiaozhi";
    private static final String KEY = "config_json";

    public interface Listener {
        void onConfigChanged(JSONObject cfg);
    }

    /** 与 rust/core/src/config.rs 的 Default 实现保持一致。 */
    private static final String DEFAULTS = "{"
            + "\"wake\":{\"enabled\":true,\"threshold\":0.604,\"sensitivity\":0.62,\"cooldownMs\":1200,"
            + "\"kwsThreshold\":0.15,\"kwsScore\":2.5,"
            + "\"words\":[\"糖包糖包\",\"你好糖包\",\"糖包你好\"]},"
            + "\"dialog\":{\"continuous\":true,\"followupMs\":6000,\"maxTurns\":12,\"bargeIn\":\"keyword\","
            + "\"bargeRatio\":1.55,\"bargeMinMs\":200,\"bargeGraceMs\":350,\"bargeAutoFallback\":true},"
            + "\"audio\":{\"inputGain\":2.2,\"autoGain\":true,\"aec\":true,\"sampleRate\":16000},"
            + "\"asr\":{\"provider\":\"doubao\",\"doubaoOrganize\":true,\"endpoint\":\"\",\"apiKey\":\"\",\"model\":\"whisper-1\",\"language\":\"zh\"},"
            + "\"llm\":{\"provider\":\"deepseek_web\",\"endpoint\":\"\",\"apiKey\":\"\",\"model\":\"deepseek-web\","
            + "\"systemPrompt\":\"你是这台智能音箱的语音助手。回答口语化、简洁，控制在两句以内，不要使用 Markdown。\","
            + "\"maxTokens\":300,\"temperature\":0.6,\"reasoningEffort\":\"none\","
            + "\"visionEndpoint\":\"\",\"visionApiKey\":\"\",\"visionModel\":\"\","
            + "\"memoryEnabled\":true,\"webSearchEnabled\":true,\"webSearchMode\":\"auto\","
            + "\"searchProvider\":\"builtin\",\"searchEndpoint\":\"\",\"searchApiKey\":\"\"},"
            + "\"tts\":{\"engine\":\"doubao\",\"endpoint\":\"\",\"apiKey\":\"\",\"model\":\"tts-1\","
            + "\"voice\":\"alloy\",\"speed\":1.0,\"rate\":0.5,"
            + "\"doubaoVoice\":\"zh_female_wenroutaozi_uranus_bigtts\",\"doubaoSpeed\":1.0},"
            + "\"weather\":{\"city\":\"北京\",\"lat\":39.9042,\"lon\":116.4074,\"refreshMin\":30,\"unit\":\"c\"},"
            + "\"ui\":{\"subtitles\":true,\"captionLines\":6,\"clock24h\":true,\"brightness\":0.85,"
            + "\"clockScale\":1.0,\"clockAlign\":\"center\",\"clockOffsetY\":0,\"autoHideMs\":5000,"
            + "\"nightDim\":true,\"keepScreenOn\":true,\"screenOffMin\":0,\"clockStyle\":\"hero\",\"theme\":\"light\",\"siriEffects\":true,"
            + "\"lyrics\":true,\"lyricPosition\":\"bottom\",\"lyricAlign\":\"center\"},"
            + "\"album\":{\"enabled\":true,\"mode\":\"video\",\"htmlSource\":\"builtin://starry_night\",\"videoSource\":\"builtin://default_loop\",\"folder\":\"\","
            + "\"scaleMode\":\"cover\",\"transition\":\"fade\",\"motion\":\"ken_burns\",\"intervalSec\":20,\"shuffle\":true,"
            + "\"kenBurns\":true,\"dim\":0.22},"
            + "\"music\":{\"mode\":\"lx_api\",\"source\":\"all\",\"quality\":\"320k\",\"sourceName\":\"\",\"apiKey\":\"\","
            + "\"base\":\"\",\"searchPath\":\"/search?keyword={keyword}&source={source}&page=1&limit={limit}\","
            + "\"urlPath\":\"/url?id={id}&source={source}&quality={quality}\",\"directUrl\":\"\",\"scriptFile\":\"\",\"timeoutMs\":15000,\"limit\":8,"
            + "\"sources\":[],\"activeSourceId\":\"\"},"
            + "\"book\":{\"enabled\":false,\"baseUrl\":\"\",\"token\":\"\",\"timeoutMs\":15000},"
            + "\"skills\":{\"enabled\":false,\"announceTrack\":true},"
            + "\"xiaozhi\":{\"enabled\":false,\"otaUrl\":\"https://api.tenclass.net/xiaozhi/ota/\","
            + "\"wsUrl\":\"\",\"token\":\"\",\"deviceMac\":\"\",\"clientId\":\"\","
            + "\"mode\":\"manual\",\"asrMode\":\"cloud\",\"allowPhoto\":false},"
            + "\"update\":{\"enabled\":true},"
            + "\"web\":{\"enabled\":true,\"port\":8080,\"pin\":\"\",\"showHint\":true}"
            + "}";

    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static JSONObject cache;

    /**
     * 配置迁移版本。每次「老用户必须跟着改」的升级就 +1：
     * 2 = 识别方式统一改成端侧
     * 3 = 端侧仅保留三组唤醒词，识别默认走小智云端 Opus（低配老设备免 43MB 模型与识别超时）
     * 4 = 升级打断回声门默认值、清洗异常洛雪音源地址并迁移多音源/绘本默认结构
     * 5 = 提升默认麦克风增益至 ×2.2 与更容易打断、开启 Siri 动效/增大字幕、默认开启星月夜 HTML 背景
     * 6 = 开启远场自适应 AGC、默认屏幕常亮、壁纸缩放/切换/画面特效字段、提高默认唤醒灵敏度至 0.62
     * 9 = 默认开启洛雪风格全平台聚合搜索（music.source: kw -> all）
     * 10 = 默认背景由内置《星月夜》HTML 换成内置 10 秒静音循环视频（只迁移仍在使用旧默认的用户）
     * 11 = 新增内置唤醒词「小智你好」（旧默认三词组自动补上，自定义过的不动）
     * 12 = 默认启用豆包输入法 ASR（未自定义 OpenAI 兼容端点的旧配置自动切换为 doubao）
     * 13 = 小智模式默认改回云端 Opus 识别并关闭本地技能截胡（统一由云端小智 + MCP 处理与语音回复）
     * 14 = 补全直连模式 LLM provider/视觉模型与豆包 TTS 默认字段（不强改小智开关）
     * 15 = 补全 llm.reasoningEffort 默认值
     * 16 = 补全 DeepSeek 默认地址与长期记忆/联网搜索默认字段
     * 17 = 小智 AI 云端通道下线，强制直连模式；默认 LLM 切为逆向 DeepSeek 网页版，
     *      默认 TTS 切为豆包（与豆包网页 LLM 共用登录 Cookie）
     * 18 = 项目更名「糖包音箱」：仍在使用旧默认唤醒词的用户迁移为
     *      糖包糖包 / 你好糖包 / 糖包你好，自定义唤醒词保持不变
     */
    private static final int MIG_VERSION = 18;

    private Prefs() {
    }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public static synchronized JSONObject config(Context c) {
        if (cache != null) {
            return cache;
        }
        String raw = sp(c).getString(KEY, null);
        JSONObject base;
        try {
            base = new JSONObject(DEFAULTS);
        } catch (JSONException e) {
            base = new JSONObject();
        }
        if (raw != null && raw.length() > 0) {
            try {
                merge(base, new JSONObject(raw));
            } catch (JSONException ignored) {
            }
        }
        migrate(c, base);
        ensureIdentity(c, base);
        syncActiveMusicSource(c, base);
        cache = base;
        return cache;
    }

    /**
     * 启动/升级时校正顶层 music 摘要字段与 activeSourceId 指向的音源条目保持一致
     * （修复历史版本切换/故障转移时漏写 scriptFile 导致升级后顶层脚本名错位的问题）。
     */
    private static void syncActiveMusicSource(Context c, JSONObject cfg) {
        try {
            JSONObject mus = cfg.optJSONObject("music");
            if (mus == null) {
                return;
            }
            String activeId = mus.optString("activeSourceId", "").trim();
            JSONArray srcs = mus.optJSONArray("sources");
            if (activeId.isEmpty() || srcs == null) {
                return;
            }
            for (int i = 0; i < srcs.length(); i++) {
                JSONObject s = srcs.optJSONObject(i);
                if (s != null && activeId.equals(s.optString("id", ""))) {
                    String sf = s.optString("scriptFile", "").trim();
                    String mode = s.optString("mode", "").trim();
                    boolean changed = false;
                    if (!mode.isEmpty() && !mode.equals(mus.optString("mode", ""))) {
                        mus.put("mode", mode);
                        changed = true;
                    }
                    if ("lx_script".equals(mode) && !sf.isEmpty()
                            && !sf.equals(mus.optString("scriptFile", ""))) {
                        mus.put("scriptFile", sf);
                        changed = true;
                    }
                    if (changed) {
                        sp(c).edit().putString(KEY, cfg.toString()).apply();
                    }
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static String configJson(Context c) {
        return config(c).toString();
    }

    /** 首次启动即持久化随机生成的本机 MAC (02:xx…) 与 UUID，防止多台设备撞 ID。 */
    private static void ensureIdentity(Context c, JSONObject cfg) {
        try {
            JSONObject x = cfg.optJSONObject("xiaozhi");
            if (x == null) {
                x = new JSONObject();
                cfg.put("xiaozhi", x);
            }
            boolean changed = false;
            String mac = x.optString("deviceMac", "").trim();
            if (mac.length() == 0) {
                StringBuilder sb = new StringBuilder("02");
                java.util.Random r = new java.util.Random();
                for (int i = 0; i < 5; i++) {
                    sb.append(':').append(String.format(java.util.Locale.US, "%02x", r.nextInt(256)));
                }
                x.put("deviceMac", sb.toString());
                changed = true;
            }
            String cid = x.optString("clientId", "").trim();
            if (cid.length() == 0) {
                x.put("clientId", java.util.UUID.randomUUID().toString());
                changed = true;
            }
            if (changed) {
                sp(c).edit().putString(KEY, cfg.toString()).apply();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 一次性迁移：补齐/纠正老版本留下的配置（只跑一次，之后尊重用户的选择）。 */
    private static void migrate(Context c, JSONObject cfg) {
        int mig;
        try {
            mig = sp(c).getInt("mig_version", 0);
        } catch (Throwable t) {
            mig = 0;
        }
        if (mig >= MIG_VERSION) {
            return;
        }
        try {
            if (mig < 3) {
                JSONObject x = cfg.optJSONObject("xiaozhi");
                if (x != null) {
                    // v3: 默认走小智云端 Opus 识别，端侧只跑三组唤醒词
                    x.put("asrMode", "cloud");
                }
                JSONObject w = cfg.optJSONObject("wake");
                if (w != null) {
                    JSONArray words = w.optJSONArray("words");
                    boolean isOldDefault = words == null || words.length() == 0;
                    if (!isOldDefault && words.length() == 2) {
                        String a = words.optString(0, "");
                        String b = words.optString(1, "");
                        if (("小智小智".equals(a) && "你好小智".equals(b))
                                || ("你好小智".equals(a) && "小智小智".equals(b))) {
                            isOldDefault = true;
                        }
                    }
                    if (isOldDefault) {
                        JSONArray def = new JSONArray();
                        def.put("小智小智");
                        def.put("小智同学");
                        def.put("你好小智");
                        w.put("words", def);
                    } else {
                        JSONArray filtered = new JSONArray();
                        for (int i = 0; i < words.length(); i++) {
                            String word = words.optString(i, "").trim();
                            if ("你好小咩".equals(word) || "嗨小智".equals(word) || word.length() == 0) {
                                continue;
                            }
                            filtered.put(word);
                        }
                        if (filtered.length() == 0) {
                            filtered.put("小智小智");
                            filtered.put("小智同学");
                            filtered.put("你好小智");
                        }
                        w.put("words", filtered);
                    }
                }
                JSONObject u = cfg.optJSONObject("ui");
                if (u != null && u.optString("theme", "").length() == 0) {
                    u.put("theme", "light");
                }
            }
            if (mig < 4) {
                JSONObject dlg = cfg.optJSONObject("dialog");
                if (dlg != null) {
                    if (Math.abs(dlg.optDouble("bargeRatio", 1.85) - 1.45) < 0.01) {
                        dlg.put("bargeRatio", 1.85);
                    }
                    if (dlg.optInt("bargeGraceMs", 500) == 260) {
                        dlg.put("bargeGraceMs", 500);
                    }
                }
                JSONObject mus = cfg.optJSONObject("music");
                if (mus != null) {
                    String mBase = mus.optString("base", "").trim();
                    if (mBase.length() > 0 && !isValidHttpUrl(mBase)) {
                        mus.put("base", "");
                        mBase = "";
                    }
                    String mDirect = mus.optString("directUrl", "").trim();
                    if (mDirect.length() > 0 && !isValidHttpUrl(mDirect)) {
                        mus.put("directUrl", "");
                        mDirect = "";
                    }
                    JSONArray srcs = mus.optJSONArray("sources");
                    if (srcs == null || srcs.length() == 0) {
                        srcs = new JSONArray();
                        String mode = mus.optString("mode", "lx_api");
                        boolean hasValid = isValidHttpUrl(mBase)
                                || ("direct".equals(mode) && isValidHttpUrl(mDirect));
                        if (hasValid) {
                            JSONObject item = new JSONObject();
                            item.put("id", "src-legacy");
                            item.put("name", mus.optString("sourceName", ""));
                            item.put("mode", mode);
                            item.put("base", mBase.replaceAll("/+$", ""));
                            item.put("apiKey", mus.optString("apiKey", ""));
                            item.put("searchPath", mus.optString("searchPath",
                                    "/search?keyword={keyword}&source={source}&page=1&limit={limit}"));
                            item.put("urlPath", mus.optString("urlPath",
                                    "/url?id={id}&source={source}&quality={quality}"));
                            item.put("directUrl", mDirect);
                            item.put("source", mus.optString("source", "kw"));
                            item.put("quality", mus.optString("quality", "320k"));
                            item.put("enabled", true);
                            srcs.put(item);
                            mus.put("activeSourceId", "src-legacy");
                        } else {
                            mus.put("activeSourceId", "");
                        }
                        mus.put("sources", srcs);
                    }
                }
                if (cfg.optJSONObject("book") == null) {
                    cfg.put("book", new JSONObject()
                            .put("enabled", false)
                            .put("baseUrl", "")
                            .put("token", "")
                            .put("timeoutMs", 15000));
                }
            }
            if (mig < 5) {
                JSONObject dlg = cfg.optJSONObject("dialog");
                if (dlg != null) {
                    if (Math.abs(dlg.optDouble("bargeRatio", 1.55) - 1.85) < 0.02) {
                        dlg.put("bargeRatio", 1.55);
                    }
                    if (dlg.optInt("bargeMinMs", 200) == 320) {
                        dlg.put("bargeMinMs", 200);
                    }
                    if (dlg.optInt("bargeGraceMs", 350) == 500) {
                        dlg.put("bargeGraceMs", 350);
                    }
                }
                JSONObject aud = cfg.optJSONObject("audio");
                if (aud != null && aud.optDouble("inputGain", 2.2) <= 1.35) {
                    aud.put("inputGain", 2.2);
                }
                JSONObject u = cfg.optJSONObject("ui");
                if (u != null) {
                    if (u.optInt("captionLines", 6) <= 3) {
                        u.put("captionLines", 6);
                    }
                    if (!u.has("siriEffects")) {
                        u.put("siriEffects", true);
                    }
                }
                JSONObject alb = cfg.optJSONObject("album");
                if (alb != null && alb.optString("mode", "").trim().isEmpty()) {
                    String existingFolder = alb.optString("folder", "").trim();
                    boolean hadAlbum = alb.optBoolean("enabled", false) && !existingFolder.isEmpty();
                    if (hadAlbum) {
                        alb.put("mode", "photos");
                        if (!alb.has("htmlSource")) {
                            alb.put("htmlSource", "builtin://starry_night");
                        }
                        if (!alb.has("videoSource")) {
                            alb.put("videoSource", "");
                        }
                    } else {
                        alb.put("enabled", true);
                        alb.put("mode", "html");
                        alb.put("htmlSource", "builtin://starry_night");
                        if (!alb.has("videoSource")) {
                            alb.put("videoSource", "");
                        }
                        alb.put("dim", 0.22);
                    }
                }
            }
            if (mig < 6) {
                JSONObject aud = cfg.optJSONObject("audio");
                if (aud != null && !aud.has("autoGain")) {
                    aud.put("autoGain", true);
                }
                JSONObject wk = cfg.optJSONObject("wake");
                if (wk != null && Math.abs(wk.optDouble("sensitivity", 0.62) - 0.5) < 0.005) {
                    wk.put("sensitivity", 0.62);
                    wk.put("threshold", 0.604);
                }
                JSONObject u = cfg.optJSONObject("ui");
                if (u != null && !u.has("keepScreenOn")) {
                    u.put("keepScreenOn", true);
                }
                JSONObject alb = cfg.optJSONObject("album");
                if (alb != null) {
                    if (!alb.has("scaleMode")) {
                        alb.put("scaleMode", "cover");
                    }
                    if (!alb.has("transition")) {
                        alb.put("transition", "fade");
                    }
                    if (!alb.has("motion")) {
                        alb.put("motion", alb.optBoolean("kenBurns", true) ? "ken_burns" : "none");
                    }
                }
            }
            if (mig < 7) {
                // 1.9.0：唤醒门限改成可手调（sherpa #）+ 关键词加权（:），并补上短词「小智」
                JSONObject wk7 = cfg.optJSONObject("wake");
                if (wk7 != null) {
                    if (!wk7.has("kwsThreshold")) {
                        wk7.put("kwsThreshold", 0.15);
                    }
                    if (!wk7.has("kwsScore")) {
                        wk7.put("kwsScore", 2.5);
                    }
                }
            }
            if (mig < 8) {
                // 1.9.0：主屏控件 5 秒自动隐藏 + 时钟大小/位置可调
                JSONObject ui8 = cfg.optJSONObject("ui");
                if (ui8 != null) {
                    if (!ui8.has("clockScale")) {
                        ui8.put("clockScale", 1.0);
                    }
                    if (!ui8.has("clockAlign")) {
                        ui8.put("clockAlign", "center");
                    }
                    if (!ui8.has("clockOffsetY")) {
                        ui8.put("clockOffsetY", 0);
                    }
                    if (!ui8.has("autoHideMs")) {
                        ui8.put("autoHideMs", 5000);
                    }
                }
            }
            if (mig < 9) {
                // 1.9.5：默认开启洛雪风格全平台聚合搜歌
                JSONObject mus9 = cfg.optJSONObject("music");
                if (mus9 != null) {
                    String s9 = mus9.optString("source", "").trim();
                    if (s9.isEmpty() || "kw".equals(s9)) {
                        mus9.put("source", "all");
                    }
                }
            }
            if (mig < 10) {
                // 默认背景换成内置循环视频；用户自定义的网页/视频/相册保持不动
                JSONObject alb10 = cfg.optJSONObject("album");
                if (alb10 != null) {
                    String mode10 = alb10.optString("mode", "").trim().toLowerCase(java.util.Locale.US);
                    String html10 = alb10.optString("htmlSource", "").trim();
                    boolean oldDefault = (mode10.isEmpty() || "html".equals(mode10))
                            && (html10.isEmpty() || "builtin://starry_night".equalsIgnoreCase(html10));
                    if (oldDefault) {
                        alb10.put("mode", "video");
                        alb10.put("videoSource", "builtin://default_loop");
                    }
                }
            }
            if (mig < 11) {
                // 新增内置唤醒词「小智你好」：只给仍在使用旧默认三词组的用户补上，
                // 用户改过唤醒词/加过自定义词时完全尊重原选择。
                JSONObject wk11 = cfg.optJSONObject("wake");
                if (wk11 != null) {
                    JSONArray words11 = wk11.optJSONArray("words");
                    if (words11 != null && words11.length() == 3) {
                        boolean hasA = false, hasB = false, hasC = false;
                        for (int i = 0; i < words11.length(); i++) {
                            String w = words11.optString(i, "").trim();
                            if ("小智小智".equals(w)) hasA = true;
                            else if ("小智同学".equals(w)) hasB = true;
                            else if ("你好小智".equals(w)) hasC = true;
                        }
                        if (hasA && hasB && hasC) {
                            words11.put("小智你好");
                            wk11.put("words", words11);
                        }
                    }
                }
            }
            if (mig < 12) {
                // 默认切换为豆包输入法 ASR（未手动配置自定义 OpenAI ASR 端点的老配置自动迁移）
                JSONObject asr12 = cfg.optJSONObject("asr");
                if (asr12 == null) {
                    asr12 = new JSONObject();
                    cfg.put("asr", asr12);
                }
                String prov12 = asr12.optString("provider", "").trim();
                String ep12 = asr12.optString("endpoint", "").trim();
                if ((prov12.isEmpty() || "openai".equalsIgnoreCase(prov12)) && ep12.isEmpty()) {
                    asr12.put("provider", "doubao");
                }
                if (!asr12.has("doubaoOrganize")) {
                    asr12.put("doubaoOrganize", true);
                }
            }
            if (mig < 13) {
                // 小智官方 WS 不支持长文本 detect；小智模式默认切回云端 Opus 识别并关闭本地技能截胡，
                // 统一由云端小智 + MCP 完成理解、工具调用与云端语音回复。
                JSONObject xz13 = cfg.optJSONObject("xiaozhi");
                boolean xzOn = xz13 == null || xz13.optBoolean("enabled", true);
                JSONObject asr13 = cfg.optJSONObject("asr");
                if (xzOn && asr13 != null && "doubao".equalsIgnoreCase(asr13.optString("provider", "").trim())) {
                    asr13.put("provider", "openai");
                }
                JSONObject sk13 = cfg.optJSONObject("skills");
                if (sk13 == null) {
                    sk13 = new JSONObject();
                    cfg.put("skills", sk13);
                }
                sk13.put("enabled", false);
            }
            if (mig < 14) {
                // 补全直连模式相关默认值，不强改现有小智用户的 xiaozhi.enabled 状态
                JSONObject llm14 = cfg.optJSONObject("llm");
                if (llm14 == null) {
                    llm14 = new JSONObject();
                    cfg.put("llm", llm14);
                }
                if (!llm14.has("provider") || llm14.optString("provider", "").trim().isEmpty()) {
                    llm14.put("provider", "deepseek");
                }
                if (!llm14.has("visionEndpoint")) {
                    llm14.put("visionEndpoint", "");
                }
                if (!llm14.has("visionApiKey")) {
                    llm14.put("visionApiKey", "");
                }
                if (!llm14.has("visionModel")) {
                    llm14.put("visionModel", "");
                }
                JSONObject tts14 = cfg.optJSONObject("tts");
                if (tts14 == null) {
                    tts14 = new JSONObject();
                    cfg.put("tts", tts14);
                }
                if (!tts14.has("doubaoVoice") || tts14.optString("doubaoVoice", "").trim().isEmpty()) {
                    tts14.put("doubaoVoice", "zh_female_wenroutaozi_uranus_bigtts");
                }
                if (!tts14.has("doubaoSpeed")) {
                    tts14.put("doubaoSpeed", 1.0);
                }
            }
            if (mig < 15) {
                // 补齐思考等级默认值（默认关闭思考，保证升级后直连语音回复最快）
                JSONObject llm15 = cfg.optJSONObject("llm");
                if (llm15 == null) {
                    llm15 = new JSONObject();
                    cfg.put("llm", llm15);
                }
                if (!llm15.has("reasoningEffort") || llm15.optString("reasoningEffort", "").trim().isEmpty()) {
                    llm15.put("reasoningEffort", "none");
                }
            }
            if (mig < 16) {
                JSONObject llm16 = cfg.optJSONObject("llm");
                if (llm16 == null) {
                    llm16 = new JSONObject();
                    cfg.put("llm", llm16);
                }
                if (!llm16.has("memoryEnabled")) llm16.put("memoryEnabled", true);
                if (!llm16.has("webSearchEnabled")) llm16.put("webSearchEnabled", true);
                if (!llm16.has("webSearchMode") || llm16.optString("webSearchMode", "").trim().isEmpty()) {
                    llm16.put("webSearchMode", "auto");
                }
                if (!llm16.has("searchProvider") || llm16.optString("searchProvider", "").trim().isEmpty()) {
                    llm16.put("searchProvider", "builtin");
                }
                if (!llm16.has("searchEndpoint")) llm16.put("searchEndpoint", "");
                if (!llm16.has("searchApiKey")) llm16.put("searchApiKey", "");
                String prov16 = llm16.optString("provider", "").trim().toLowerCase(java.util.Locale.US);
                String ep16 = llm16.optString("endpoint", "").trim();
                String key16 = llm16.optString("apiKey", "").trim();
                String model16 = llm16.optString("model", "").trim();
                if ((prov16.isEmpty() || "deepseek".equals(prov16)) && ep16.isEmpty()) {
                    llm16.put("provider", "deepseek");
                    llm16.put("endpoint", "https://api.deepseek.com/v1");
                    if ((model16.isEmpty() || "gpt-4o-mini".equals(model16)) && key16.isEmpty()) {
                        llm16.put("model", "deepseek-chat");
                    }
                }
            }
            if (mig < 17) {
                // 小智 AI 官方云端通道下线：老配置也强制回到本地直连。
                JSONObject xz17 = cfg.optJSONObject("xiaozhi");
                if (xz17 == null) {
                    xz17 = new JSONObject();
                    cfg.put("xiaozhi", xz17);
                }
                xz17.put("enabled", false);
                JSONObject llm17 = cfg.optJSONObject("llm");
                if (llm17 == null) {
                    llm17 = new JSONObject();
                    cfg.put("llm", llm17);
                }
                String prov17 = llm17.optString("provider", "").trim().toLowerCase(java.util.Locale.US);
                String ep17 = llm17.optString("endpoint", "").trim();
                String key17 = llm17.optString("apiKey", "").trim();
                String model17 = llm17.optString("model", "").trim();
                boolean defaultOfficial = ("deepseek".equals(prov17) && key17.isEmpty()
                        && ("https://api.deepseek.com/v1".equals(ep17) || ep17.isEmpty())
                        && (model17.isEmpty() || "deepseek-chat".equals(model17) || "deepseek-web".equals(model17)));
                if (prov17.isEmpty() || defaultOfficial) {
                    llm17.put("provider", "deepseek_web");
                    llm17.put("endpoint", "");
                    llm17.put("model", "deepseek-web");
                }
                if (llm17.optString("systemPrompt", "").trim().isEmpty()) {
                    llm17.put("systemPrompt", "你是这台智能音箱的语音助手。回答口语化、简洁，控制在两句以内，不要使用 Markdown。");
                }
                JSONObject tts17 = cfg.optJSONObject("tts");
                if (tts17 != null) {
                    String eng17 = tts17.optString("engine", "").trim().toLowerCase(java.util.Locale.US);
                    String tep17 = tts17.optString("endpoint", "").trim();
                    if (eng17.isEmpty() || ("system".equals(eng17) && tep17.isEmpty())) {
                        tts17.put("engine", "doubao");
                    }
                }
            }
            if (mig < 18) {
                // 旧品牌唤醒词是默认值就迁移为糖包；用户自定义过的唤醒词原样保留。
                JSONObject wk18 = cfg.optJSONObject("wake");
                if (wk18 == null) {
                    wk18 = new JSONObject();
                    cfg.put("wake", wk18);
                }
                JSONArray old = wk18.optJSONArray("words");
                boolean oldDefault = old == null || old.length() == 0;
                if (!oldDefault) {
                    oldDefault = true;
                    for (int i = 0; i < old.length(); i++) {
                        String w = old.optString(i, "").trim();
                        if (!("小智小智".equals(w) || "小智同学".equals(w)
                                || "你好小智".equals(w) || "小智你好".equals(w))) {
                            oldDefault = false;
                            break;
                        }
                    }
                }
                if (oldDefault) {
                    JSONArray fresh = new JSONArray();
                    fresh.put("糖包糖包");
                    fresh.put("你好糖包");
                    fresh.put("糖包你好");
                    wk18.put("words", fresh);
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            sp(c).edit().putInt("mig_version", MIG_VERSION)
                    .putString(KEY, cfg.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    /** 深度合并补丁并广播。 */
    public static synchronized void patch(Context c, String jsonPatch) {
        try {
            patch(c, new JSONObject(jsonPatch));
        } catch (JSONException ignored) {
        }
    }

    public static synchronized void patch(Context c, JSONObject patch) {
        JSONObject cfg = config(c);
        merge(cfg, patch);
        sp(c).edit().putString(KEY, cfg.toString()).apply();
        CoreBridge.get().setConfig(cfg.toString());
        for (Listener l : LISTENERS) {
            try {
                l.onConfigChanged(cfg);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 恢复出厂默认配置，但保留设备绑定身份（deviceMac/clientId）与 Web 后台配置（避免无屏设备失联）。
     */
    public static synchronized void resetToDefaults(Context c) {
        JSONObject cur = config(c);
        String mac = "";
        String cid = "";
        JSONObject webKeep = null;
        try {
            JSONObject xz = cur.optJSONObject("xiaozhi");
            if (xz != null) {
                mac = xz.optString("deviceMac", "");
                cid = xz.optString("clientId", "");
            }
            JSONObject w = cur.optJSONObject("web");
            if (w != null) {
                webKeep = new JSONObject(w.toString());
            }
        } catch (Throwable ignored) {
        }
        JSONObject fresh;
        try {
            fresh = new JSONObject(DEFAULTS);
            JSONObject xz = fresh.optJSONObject("xiaozhi");
            if (xz != null) {
                if (mac.length() > 0) {
                    xz.put("deviceMac", mac);
                }
                if (cid.length() > 0) {
                    xz.put("clientId", cid);
                }
            }
            if (webKeep != null) {
                fresh.put("web", webKeep);
            }
        } catch (JSONException e) {
            fresh = new JSONObject();
        }
        ensureIdentity(c, fresh);
        cache = fresh;
        sp(c).edit().putString(KEY, fresh.toString()).apply();
        CoreBridge.get().setConfig(fresh.toString());
        for (Listener l : LISTENERS) {
            try {
                l.onConfigChanged(fresh);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 在「小智 AI」与「直连模式」之间平滑切换。
     *
     * @param directMode true = 切入直连模式（xiaozhi.enabled=false）；false = 切回小智 AI
     */
    public static synchronized void switchAiMode(Context c, boolean directMode) {
        try {
            JSONObject cur = config(c);
            JSONObject patch = new JSONObject();
            JSONObject xz = new JSONObject();
            xz.put("enabled", !directMode);
            patch.put("xiaozhi", xz);

            if (directMode) {
                JSONObject curAsr = cur.optJSONObject("asr");
                String asrEp = curAsr != null ? curAsr.optString("endpoint", "").trim() : "";
                if (asrEp.isEmpty()) {
                    JSONObject asr = new JSONObject();
                    asr.put("provider", "doubao");
                    patch.put("asr", asr);
                }
                JSONObject curTts = cur.optJSONObject("tts");
                String ttsEng = curTts != null ? curTts.optString("engine", "system").trim() : "system";
                String ttsEp = curTts != null ? curTts.optString("endpoint", "").trim() : "";
                if ("system".equalsIgnoreCase(ttsEng) && ttsEp.isEmpty()) {
                    JSONObject tts = new JSONObject();
                    tts.put("engine", "doubao");
                    patch.put("tts", tts);
                }
                JSONObject curLlm = cur.optJSONObject("llm");
                String llmEp = curLlm != null ? curLlm.optString("endpoint", "").trim() : "";
                if (llmEp.isEmpty()) {
                    String prov = curLlm != null ? curLlm.optString("provider", "deepseek").trim() : "deepseek";
                    String presetEp = presetEndpointForProvider(prov);
                    if (!presetEp.isEmpty()) {
                        JSONObject llm = new JSONObject();
                        llm.put("endpoint", presetEp);
                        patch.put("llm", llm);
                    }
                }
            }
            patch(c, patch);
            if (directMode) {
                CoreBridge.request("{\"cmd\":\"xz_disconnect\"}");
            } else {
                CoreBridge.request("{\"cmd\":\"xz_connect\"}");
            }
        } catch (Throwable ignored) {
        }
    }

    public static String presetEndpointForProvider(String provider) {
        if (provider == null) return "https://api.deepseek.com/v1";
        String p = provider.trim().toLowerCase(java.util.Locale.US);
        if ("deepseek_web".equals(p) || "doubao_web".equals(p)) return "";
        if ("qwen".equals(p)) return "https://dashscope.aliyuncs.com/compatible-mode/v1";
        if ("siliconflow".equals(p)) return "https://api.siliconflow.cn/v1";
        if ("ark".equals(p)) return "https://ark.cn-beijing.volces.com/api/v3";
        if ("tokenrhythm".equals(p)) return "https://tokenrhythm.studio/v1";
        if ("openai".equals(p)) return "https://api.openai.com/v1";
        if ("custom".equals(p)) return "";
        return "https://api.deepseek.com/v1";
    }

    public static void addListener(Listener l) {
        if (l != null && !LISTENERS.contains(l)) {
            LISTENERS.add(l);
        }
    }

    public static void removeListener(Listener l) {
        LISTENERS.remove(l);
    }

    // ---- 路径读写 ----

    public static boolean getBool(Context c, String path, boolean def) {
        Object v = get(c, path);
        return v instanceof Boolean ? (Boolean) v : def;
    }

    public static int getInt(Context c, String path, int def) {
        Object v = get(c, path);
        return v instanceof Number ? ((Number) v).intValue() : def;
    }

    public static float getFloat(Context c, String path, float def) {
        Object v = get(c, path);
        return v instanceof Number ? ((Number) v).floatValue() : def;
    }

    public static String getString(Context c, String path, String def) {
        Object v = get(c, path);
        return v instanceof String ? (String) v : def;
    }

    public static void setBool(Context c, String path, boolean v) {
        set(c, path, v);
    }

    public static void setInt(Context c, String path, int v) {
        set(c, path, v);
    }

    public static void setFloat(Context c, String path, float v) {
        set(c, path, v);
    }

    public static void setString(Context c, String path, String v) {
        set(c, path, v);
    }

    private static Object get(Context c, String path) {
        String[] parts = path.split("\\.");
        JSONObject cur = config(c);
        for (int i = 0; i < parts.length - 1; i++) {
            JSONObject next = cur.optJSONObject(parts[i]);
            if (next == null) {
                return null;
            }
            cur = next;
        }
        return cur.opt(parts[parts.length - 1]);
    }

    private static void set(Context c, String path, Object v) {
        try {
            JSONObject patch = new JSONObject();
            JSONObject cur = patch;
            String[] parts = path.split("\\.");
            for (int i = 0; i < parts.length - 1; i++) {
                JSONObject next = new JSONObject();
                cur.put(parts[i], next);
                cur = next;
            }
            cur.put(parts[parts.length - 1], v);
            patch(c, patch);
        } catch (JSONException ignored) {
        }
    }

    /** 深合并：对象递归、数组与标量直接替换。 */
    private static void merge(JSONObject base, JSONObject patch) {
        java.util.Iterator<String> it = patch.keys();
        while (it.hasNext()) {
            String k = it.next();
            Object pv = patch.opt(k);
            Object bv = base.opt(k);
            if (pv instanceof JSONObject && bv instanceof JSONObject) {
                merge((JSONObject) bv, (JSONObject) pv);
            } else {
                try {
                    base.put(k, pv);
                } catch (JSONException ignored) {
                }
            }
        }
    }

    public static boolean serviceOn(Context c) {
        return sp(c).getBoolean("service_on", false);
    }

    public static void setServiceOn(Context c, boolean on) {
        sp(c).edit().putBoolean("service_on", on).apply();
    }

    /** 麦克风静音：只停采集/聆听，常驻服务（音乐、闹钟、天气）继续运行。 */
    public static boolean micMuted(Context c) {
        return sp(c).getBoolean("mic_muted", false);
    }

    public static void setMicMuted(Context c, boolean muted) {
        sp(c).edit().putBoolean("mic_muted", muted).apply();
    }

    public static JSONArray words(Context c) {
        JSONObject w = config(c).optJSONObject("wake");
        return w == null ? new JSONArray() : w.optJSONArray("words");
    }

    /** 校验 HTTP/HTTPS 地址合法性（拦截 `"http:"`、`http://${host}` 等异常残留）。 */
    public static boolean isValidHttpUrl(String raw) {
        if (raw == null) {
            return false;
        }
        String u = raw.trim();
        if (u.length() == 0) {
            return false;
        }
        for (int i = 0; i < u.length(); i++) {
            char ch = u.charAt(i);
            if (Character.isWhitespace(ch) || ch == '"' || ch == '\'' || ch == '`'
                    || ch == '$' || ch == '{' || ch == '}' || ch == '<' || ch == '>' || ch == '\\') {
                return false;
            }
        }
        String after;
        if (u.startsWith("http://")) {
            after = u.substring(7);
        } else if (u.startsWith("https://")) {
            after = u.substring(8);
        } else {
            return false;
        }
        int end = after.length();
        for (char stop : new char[]{'/', '?', '#'}) {
            int p = after.indexOf(stop);
            if (p >= 0 && p < end) {
                end = p;
            }
        }
        String authority = after.substring(0, end);
        if (authority.length() == 0) {
            return false;
        }
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close <= 1) {
                return false;
            }
            String ipv6 = authority.substring(1, close);
            if (!ipv6.contains(":")) {
                return false;
            }
            for (int i = 0; i < ipv6.length(); i++) {
                char c = ipv6.charAt(i);
                if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')
                        || (c >= 'A' && c <= 'F') || c == ':' || c == '.')) {
                    return false;
                }
            }
            String rest = authority.substring(close + 1);
            if (rest.length() == 0) {
                return true;
            }
            if (!rest.startsWith(":") || rest.length() == 1) {
                return false;
            }
            return isValidPort(rest.substring(1));
        }
        int colon = authority.indexOf(':');
        String host = authority;
        if (colon >= 0) {
            if (authority.indexOf(':', colon + 1) >= 0) {
                return false;
            }
            host = authority.substring(0, colon);
            String port = authority.substring(colon + 1);
            if (host.length() == 0 || !isValidPort(port)) {
                return false;
            }
        }
        if ("localhost".equalsIgnoreCase(host)) {
            return true;
        }
        if (host.length() == 0 || host.startsWith(".") || host.endsWith(".")
                || !host.contains(".") || host.contains("..")) {
            return false;
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '.';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidPort(String p) {
        if (p == null || p.length() == 0 || p.length() > 5) {
            return false;
        }
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        try {
            int val = Integer.parseInt(p);
            return val >= 1 && val <= 65535;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
