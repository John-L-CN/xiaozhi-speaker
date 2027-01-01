package com.tangbao.speaker.web;

import com.tangbao.speaker.service.WakeWords;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/**
 * Web 后台配置校验、脱敏与上传文件名安全工具（纯 Java，不依赖 Android）。
 */
public final class WebConfigHelper {

    private WebConfigHelper() {
    }

    /**
     * 对通用 /api/config 补丁进行数值边界钳制与联动字段修正。
     * 注意：通用配置接口会移除 web 段，web.enabled / port / pin 必须走专门的 /api/web/config。
     */
    public static JSONObject sanitizePatch(JSONObject rawPatch, JSONObject current) throws JSONException {
        JSONObject p = rawPatch == null ? new JSONObject() : new JSONObject(rawPatch.toString());
        p.remove("web");

        JSONObject wake = p.optJSONObject("wake");
        if (wake != null) {
            if (wake.has("sensitivity")) {
                double s = clamp(wake.optDouble("sensitivity", 0.5), 0.0, 1.0);
                wake.put("sensitivity", round(s, 4));
                wake.put("threshold", round(0.74 - 0.22 * s, 3));
            }
            if (wake.has("kwsThreshold")) {
                // 0 = 自动（跟随灵敏度）；其余钳到 0.05~0.6，和端侧引擎接受的 # 范围一致
                double kt = clamp(wake.optDouble("kwsThreshold", 0.15), 0.0, 0.6);
                wake.put("kwsThreshold", round(kt, 3));
            }
            if (wake.has("kwsScore")) {
                wake.put("kwsScore", round(clamp(wake.optDouble("kwsScore", 2.5), 1.0, 4.0), 2));
            }
            if (wake.has("cooldownMs")) {
                wake.put("cooldownMs", clampInt(wake.optInt("cooldownMs", 1200), 200, 10000));
            }
            // 统一档位：服务端展开成派生字段（灵敏度 / 两套引擎阈值 / 固定加权），
            // 客户端只写 {"wake":{"level":"sensitive"}} 也不会留下互相打架的旧参数。
            if (wake.has("level")) {
                String lv = WakeWords.normalizeLevel(wake.optString("level", ""));
                if (lv.length() == 0) {
                    wake.remove("level");
                } else {
                    wake.put("level", lv);
                    wake.put("sensitivity", round(WakeWords.levelSensitivity(lv), 4));
                    wake.put("threshold", round(WakeWords.effectiveDtwThreshold(lv, 0f), 3));
                    wake.put("kwsThreshold", round(WakeWords.levelKwsThreshold(lv), 3));
                    wake.put("kwsScore", round(WakeWords.DEFAULT_KWS_BOOST, 2));
                }
            }
            JSONArray words = wake.optJSONArray("words");
            if (words != null) {
                JSONArray clean = new JSONArray();
                for (int i = 0; i < words.length(); i++) {
                    String w = words.optString(i, "").trim();
                    if (w.length() > 0) {
                        clean.put(w);
                    }
                }
                if (clean.length() > 0) {
                    wake.put("words", clean);
                } else {
                    wake.remove("words");
                }
            }
        }

        JSONObject dialog = p.optJSONObject("dialog");
        if (dialog != null) {
            if (dialog.has("followupMs")) {
                dialog.put("followupMs", clampInt(dialog.optInt("followupMs", 6000), 2000, 12000));
            }
            if (dialog.has("maxTurns")) {
                dialog.put("maxTurns", clampInt(dialog.optInt("maxTurns", 12), 1, 50));
            }
            if (dialog.has("bargeIn")) {
                String b = dialog.optString("bargeIn", "keyword");
                if (!"off".equals(b) && !"keyword".equals(b) && !"any".equals(b) && !"auto".equals(b)) {
                    b = "keyword";
                }
                dialog.put("bargeIn", b);
            }
            if (dialog.has("bargeRatio")) {
                dialog.put("bargeRatio", round(clamp(dialog.optDouble("bargeRatio", 1.55), 1.15, 2.60), 3));
            }
            if (dialog.has("bargeAutoFallback")) {
                dialog.put("bargeAutoFallback", dialog.optBoolean("bargeAutoFallback", true));
            }
            if (dialog.has("bargeMinMs")) {
                dialog.put("bargeMinMs", clampInt(dialog.optInt("bargeMinMs", 200), 100, 800));
            }
            if (dialog.has("bargeGraceMs")) {
                dialog.put("bargeGraceMs", clampInt(dialog.optInt("bargeGraceMs", 350), 0, 2000));
            }
        }

        JSONObject audio = p.optJSONObject("audio");
        if (audio != null) {
            if (audio.has("inputGain")) {
                audio.put("inputGain", round(clamp(audio.optDouble("inputGain", 2.2), 0.5, 4.0), 2));
            }
            if (audio.has("dynamicsOn")) {
                audio.put("dynamicsOn", audio.optBoolean("dynamicsOn", true));
            }
        }

        JSONObject asr = p.optJSONObject("asr");
        if (asr != null) {
            if (asr.has("provider")) {
                String prov = asr.optString("provider", "doubao").trim().toLowerCase(Locale.ROOT);
                if (!"openai".equals(prov) && !"doubao".equals(prov)) {
                    prov = "doubao";
                }
                asr.put("provider", prov);
            }
            if (asr.has("doubaoOrganize")) {
                asr.put("doubaoOrganize", asr.optBoolean("doubaoOrganize", true));
            }
            if (asr.has("endpoint")) {
                asr.put("endpoint", asr.optString("endpoint", "").trim());
            }
            if (asr.has("apiKey")) {
                asr.put("apiKey", asr.optString("apiKey", "").trim());
            }
            if (asr.has("model")) {
                asr.put("model", asr.optString("model", "").trim());
            }
            if (asr.has("language")) {
                asr.put("language", asr.optString("language", "").trim());
            }
        }

        JSONObject llm = p.optJSONObject("llm");
        if (llm != null) {
            if (llm.has("provider")) {
                String lp = llm.optString("provider", "doubao_web").trim().toLowerCase(Locale.ROOT);
                if (!"doubao_web".equals(lp) && !"deepseek_web".equals(lp)
                        && !"tokenrhythm".equals(lp) && !"deepseek".equals(lp) && !"qwen".equals(lp)
                        && !"siliconflow".equals(lp) && !"ark".equals(lp)
                        && !"openai".equals(lp) && !"custom".equals(lp)) {
                    lp = "custom";
                }
                llm.put("provider", lp);
            }
            if (llm.has("endpoint")) {
                llm.put("endpoint", llm.optString("endpoint", "").trim());
            }
            if (llm.has("apiKey")) {
                llm.put("apiKey", llm.optString("apiKey", "").trim());
            }
            if (llm.has("model")) {
                llm.put("model", llm.optString("model", "").trim());
            }
            if (llm.has("visionEndpoint")) {
                llm.put("visionEndpoint", llm.optString("visionEndpoint", "").trim());
            }
            if (llm.has("visionApiKey")) {
                llm.put("visionApiKey", llm.optString("visionApiKey", "").trim());
            }
            if (llm.has("visionModel")) {
                llm.put("visionModel", llm.optString("visionModel", "").trim());
            }
            if (llm.has("maxTokens")) {
                llm.put("maxTokens", clampInt(llm.optInt("maxTokens", 300), 16, 4096));
            }
            if (llm.has("temperature")) {
                llm.put("temperature", round(clamp(llm.optDouble("temperature", 0.6), 0.0, 2.0), 2));
            }
            if (llm.has("reasoningEffort")) {
                String re = llm.optString("reasoningEffort", "none").trim().toLowerCase(Locale.ROOT);
                if (!"default".equals(re) && !"none".equals(re) && !"minimal".equals(re)
                        && !"low".equals(re) && !"medium".equals(re) && !"high".equals(re)) {
                    re = "none";
                }
                llm.put("reasoningEffort", re);
            }
            if (llm.has("memoryEnabled")) {
                llm.put("memoryEnabled", llm.optBoolean("memoryEnabled", true));
            }
            if (llm.has("webSearchEnabled")) {
                llm.put("webSearchEnabled", llm.optBoolean("webSearchEnabled", true));
            }
            if (llm.has("webSearchMode")) {
                String sm = llm.optString("webSearchMode", "auto").trim().toLowerCase(Locale.ROOT);
                if (!"auto".equals(sm) && !"native".equals(sm) && !"tool".equals(sm)) {
                    sm = "auto";
                }
                llm.put("webSearchMode", sm);
            }
            if (llm.has("searchProvider")) {
                String sp = llm.optString("searchProvider", "builtin").trim().toLowerCase(Locale.ROOT);
                if (!"builtin".equals(sp) && !"bocha".equals(sp)
                        && !"tavily".equals(sp) && !"searxng".equals(sp)) {
                    sp = "builtin";
                }
                llm.put("searchProvider", sp);
            }
            if (llm.has("searchEndpoint")) {
                llm.put("searchEndpoint", llm.optString("searchEndpoint", "").trim());
            }
            if (llm.has("searchApiKey")) {
                llm.put("searchApiKey", llm.optString("searchApiKey", "").trim());
            }
        }

        JSONObject tts = p.optJSONObject("tts");
        if (tts != null) {
            if (tts.has("engine")) {
                String eng = tts.optString("engine", "doubao").trim().toLowerCase(Locale.ROOT);
                if (!"system".equals(eng) && !"cloud".equals(eng) && !"doubao".equals(eng)) {
                    eng = "system";
                }
                tts.put("engine", eng);
            }
            if (tts.has("speed")) {
                tts.put("speed", round(clamp(tts.optDouble("speed", 1.0), 0.25, 4.0), 2));
            }
            if (tts.has("rate")) {
                tts.put("rate", round(clamp(tts.optDouble("rate", 0.5), 0.0, 1.0), 2));
            }
            if (tts.has("endpoint")) {
                tts.put("endpoint", tts.optString("endpoint", "").trim());
            }
            if (tts.has("apiKey")) {
                tts.put("apiKey", tts.optString("apiKey", "").trim());
            }
            if (tts.has("model")) {
                tts.put("model", tts.optString("model", "").trim());
            }
            if (tts.has("voice")) {
                tts.put("voice", tts.optString("voice", "").trim());
            }
            if (tts.has("doubaoVoice")) {
                String dv = tts.optString("doubaoVoice", "").trim();
                if (dv.isEmpty()) {
                    dv = "zh_female_wenroutaozi_uranus_bigtts";
                }
                tts.put("doubaoVoice", dv);
            }
            if (tts.has("doubaoSpeed")) {
                tts.put("doubaoSpeed", round(clamp(tts.optDouble("doubaoSpeed", 1.0), 0.5, 2.0), 2));
            }
        }

        JSONObject weather = p.optJSONObject("weather");
        if (weather != null) {
            if (weather.has("refreshMin")) {
                weather.put("refreshMin", clampInt(weather.optInt("refreshMin", 30), 10, 180));
            }
            if (weather.has("city")) {
                String city = weather.optString("city", "").trim();
                weather.put("city", city);
                JSONObject old = current == null ? null : current.optJSONObject("weather");
                String oldCity = old == null ? "" : old.optString("city", "");
                // Web 表单会把原来的 IP 坐标一并回传。只有用户也改了坐标时才沿用坐标定位。
                boolean newCoords = weather.has("lat") && weather.has("lon")
                        && (old == null || weather.optDouble("lat") != old.optDouble("lat")
                        || weather.optDouble("lon") != old.optDouble("lon"));
                if (city.length() > 0 && !city.equals(oldCity) && !newCoords) {
                    weather.put("lat", 0.0);
                    weather.put("lon", 0.0);
                }
            }
        }

        JSONObject ui = p.optJSONObject("ui");
        if (ui != null) {
            if (ui.has("captionLines")) {
                ui.put("captionLines", clampInt(ui.optInt("captionLines", 6), 1, 10));
            }
            if (ui.has("siriEffects")) {
                ui.put("siriEffects", ui.optBoolean("siriEffects", true));
            }
            if (ui.has("brightness")) {
                ui.put("brightness", round(clamp(ui.optDouble("brightness", 0.85), 0.05, 1.0), 3));
            }
            if (ui.has("keepScreenOn")) {
                ui.put("keepScreenOn", ui.optBoolean("keepScreenOn", true));
            }
            if (ui.has("screenOffMin")) {
                ui.put("screenOffMin", clampInt(ui.optInt("screenOffMin", 0), 0, 120));
            }
            if (ui.has("clockStyle")) {
                String cs = ui.optString("clockStyle", "hero");
                if (!"hero".equals(cs) && !"minimal".equals(cs)) {
                    cs = "hero";
                }
                ui.put("clockStyle", cs);
            }
            if (ui.has("theme")) {
                String th = ui.optString("theme", "light");
                if (!"dark".equals(th) && !"light".equals(th)) {
                    th = "light";
                }
                ui.put("theme", th);
            }
            if (ui.has("clockScale")) {
                ui.put("clockScale", round(clamp(ui.optDouble("clockScale", 1.0), 0.6, 1.8), 2));
            }
            if (ui.has("clockAlign")) {
                String a = ui.optString("clockAlign", "center").trim();
                if (!"left".equals(a) && !"right".equals(a) && !"center".equals(a)) {
                    a = "center";
                }
                ui.put("clockAlign", a);
            }
            if (ui.has("clockOffsetY")) {
                ui.put("clockOffsetY", clampInt(ui.optInt("clockOffsetY", 0), -60, 60));
            }
            if (ui.has("autoHideMs")) {
                ui.put("autoHideMs", clampInt(ui.optInt("autoHideMs", 5000), 0, 60000));
            }
            if (ui.has("lyrics")) {
                ui.put("lyrics", ui.optBoolean("lyrics", true));
            }
            if (ui.has("lyricPosition")) {
                String lp = ui.optString("lyricPosition", "bottom").trim().toLowerCase(Locale.US);
                if (!"top".equals(lp) && !"bottom".equals(lp)) {
                    lp = "bottom";
                }
                ui.put("lyricPosition", lp);
            }
            if (ui.has("lyricAlign")) {
                String la = ui.optString("lyricAlign", "center").trim().toLowerCase(Locale.US);
                if (!"left".equals(la) && !"right".equals(la) && !"center".equals(la)) {
                    la = "center";
                }
                ui.put("lyricAlign", la);
            }
        }

        JSONObject album = p.optJSONObject("album");
        if (album != null) {
            if (album.has("mode")) {
                String am = album.optString("mode", "html").trim().toLowerCase(Locale.US);
                if (!"html".equals(am) && !"video".equals(am)
                        && !"photos".equals(am) && !"auto".equals(am) && !"none".equals(am)) {
                    am = "html";
                }
                album.put("mode", am);
            }
            if (album.has("htmlSource")) {
                album.put("htmlSource", album.optString("htmlSource", "builtin://starry_night").trim());
            }
            if (album.has("videoSource")) {
                album.put("videoSource", album.optString("videoSource", "").trim());
            }
            if (album.has("scaleMode")) {
                String sm = album.optString("scaleMode", "cover").trim().toLowerCase(Locale.US);
                if (!"fit_blur".equals(sm) && !"contain".equals(sm)) {
                    sm = "cover";
                }
                album.put("scaleMode", sm);
            }
            if (album.has("transition")) {
                String tr = album.optString("transition", "fade").trim().toLowerCase(Locale.US);
                if (!"slide".equals(tr) && !"zoom_fade".equals(tr)
                        && !"push".equals(tr) && !"random".equals(tr) && !"none".equals(tr)) {
                    tr = "fade";
                }
                album.put("transition", tr);
            }
            if (album.has("motion")) {
                String mo = album.optString("motion", "ken_burns").trim().toLowerCase(Locale.US);
                if (!"zoom_in".equals(mo) && !"zoom_out".equals(mo)
                        && !"float".equals(mo) && !"random".equals(mo) && !"none".equals(mo)) {
                    mo = "ken_burns";
                }
                album.put("motion", mo);
            }
            if (album.has("intervalSec")) {
                album.put("intervalSec", clampInt(album.optInt("intervalSec", 20), 5, 120));
            }
            if (album.has("dim")) {
                album.put("dim", round(clamp(album.optDouble("dim", 0.22), 0.0, 0.8), 3));
            }
        }

        JSONObject music = p.optJSONObject("music");
        if (music != null) {
            if (music.has("mode")) {
                music.put("mode", normMusicMode(music.optString("mode", "lx_api")));
            }
            if (music.has("source")) {
                music.put("source", normMusicSource(music.optString("source", "all")));
            }
            if (music.has("timeoutMs")) {
                music.put("timeoutMs", clampInt(music.optInt("timeoutMs", 15000), 1000, 120000));
            }
            if (music.has("limit")) {
                music.put("limit", clampInt(music.optInt("limit", 8), 1, 30));
            }
            if (music.has("activeSourceId")) {
                music.put("activeSourceId", music.optString("activeSourceId", "").trim());
            }
            if (music.has("scriptFile")) {
                music.put("scriptFile", music.optString("scriptFile", "").trim());
            }
            if (music.has("sources")) {
                JSONArray rawList = music.optJSONArray("sources");
                JSONArray cleanList = new JSONArray();
                if (rawList != null) {
                    int cap = Math.min(rawList.length(), 50);
                    for (int i = 0; i < cap; i++) {
                        JSONObject item = rawList.optJSONObject(i);
                        if (item == null) {
                            continue;
                        }
                        JSONObject cItem = new JSONObject();
                        cItem.put("id", item.optString("id", "").trim());
                        cItem.put("name", item.optString("name", "").trim());
                        cItem.put("mode", normMusicMode(item.optString("mode", "lx_source")));
                        cItem.put("base", item.optString("base", "").trim().replaceAll("/+$", ""));
                        cItem.put("apiKey", item.optString("apiKey", "").trim());
                        cItem.put("searchPath", item.optString("searchPath", "").trim());
                        cItem.put("urlPath", item.optString("urlPath", "").trim());
                        cItem.put("directUrl", item.optString("directUrl", "").trim());
                        cItem.put("source", item.optString("source", "").trim());
                        cItem.put("quality", item.optString("quality", "").trim());
                        cItem.put("enabled", item.optBoolean("enabled", true));
                        String sf = item.optString("scriptFile", "").trim();
                        if (sf.length() > 0) {
                            cItem.put("scriptFile", sf);
                        }
                        JSONArray rawPlats = item.optJSONArray("platforms");
                        if (rawPlats != null && rawPlats.length() > 0) {
                            JSONArray cleanPlats = new JSONArray();
                            int pCap = Math.min(rawPlats.length(), 10);
                            for (int pi = 0; pi < pCap; pi++) {
                                String pt = rawPlats.optString(pi, "").trim().toLowerCase(Locale.US);
                                if (pt.length() > 0) {
                                    cleanPlats.put(pt);
                                }
                            }
                            if (cleanPlats.length() > 0) {
                                cItem.put("platforms", cleanPlats);
                            }
                        }
                        String note = item.optString("note", "").trim();
                        if (note.length() > 0) {
                            cItem.put("note", note);
                        }
                        cleanList.put(cItem);
                    }
                }
                music.put("sources", cleanList);
            }
        }

        JSONObject book = p.optJSONObject("book");
        if (book != null) {
            if (book.has("enabled")) {
                book.put("enabled", book.optBoolean("enabled", false));
            }
            if (book.has("baseUrl")) {
                book.put("baseUrl", book.optString("baseUrl", "").trim().replaceAll("/+$", ""));
            }
            if (book.has("token")) {
                book.put("token", book.optString("token", "").trim());
            }
            if (book.has("timeoutMs")) {
                book.put("timeoutMs", clampInt(book.optInt("timeoutMs", 15000), 1000, 120000));
            }
        }

        JSONObject cam = p.optJSONObject("camera");
        if (cam != null && cam.has("allowPhoto")) {
            // 视觉开关只接受布尔值，避免 "false" 之类的字符串被误判为真
            cam.put("allowPhoto", cam.optBoolean("allowPhoto", false));
        }

        return p;
    }

    /** 构造返回给前端的配置副本：清空 web.pin 避免密码明文暴露，改由 hasPin 表达。 */
    public static JSONObject maskConfigForRead(JSONObject cfg) {
        try {
            JSONObject copy = new JSONObject(cfg == null ? "{}" : cfg.toString());
            JSONObject web = copy.optJSONObject("web");
            if (web == null) {
                web = new JSONObject();
                copy.put("web", web);
            }
            boolean hasPin = web.optString("pin", "").length() > 0;
            web.put("hasPin", hasPin);
            web.put("pin", "");
            return copy;
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    /** 导出日志时把这些键名的非空字符串值替换成占位符，避免把密钥一起发出去。 */
    private static final String SECRET_PLACEHOLDER = "***已隐藏***";

    private static final String[] SECRET_KEYS = {
            "apikey", "api_key", "token", "secret", "password", "pin", "accesskey", "accesstoken",
            "cookie", "sessionid", "sidtt", "visionapikey", "searchapikey"
    };

    /**
     * 导出专用脱敏：递归把 apiKey / token / password 等字段打码。
     * 与 {@link #maskConfigForRead} 的区别是这里面向「会把文件发给别人」的场景。
     */
    public static JSONObject maskSecretsForExport(JSONObject cfg) {
        try {
            JSONObject copy = new JSONObject(cfg == null ? "{}" : cfg.toString());
            scrub(copy);
            return copy;
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private static void scrub(Object node) throws JSONException {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            java.util.Iterator<String> keys = o.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                Object v = o.opt(k);
                boolean secretName = isSecretKey(k);
                if (v instanceof String) {
                    String s = (String) v;
                    if (secretName && s.length() > 0) {
                        o.put(k, SECRET_PLACEHOLDER);
                    }
                } else if (v instanceof JSONObject || v instanceof JSONArray) {
                    scrub(v);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) {
                Object v = a.opt(i);
                if (v instanceof JSONObject || v instanceof JSONArray) {
                    scrub(v);
                }
            }
        }
    }

    private static boolean isSecretKey(String key) {
        if (key == null) {
            return false;
        }
        String k = key.replace("_", "").replace("-", "").toLowerCase(Locale.US);
        for (String s : SECRET_KEYS) {
            if (k.equals(s)) {
                return true;
            }
        }
        return false;
    }

    /** 清洗上传相册图片文件名：仅保留安全字符与支持的图片扩展名，防止路径穿越。 */
    public static String safeUploadFileName(String raw) {
        String name = raw == null ? "" : raw.trim();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        name = name.replace("..", "").replaceAll("[^a-zA-Z0-9._\\-\u4e00-\u9fa5]", "_");
        while (name.startsWith(".")) {
            name = name.substring(1);
        }
        if (name.length() == 0) {
            name = "photo_" + System.currentTimeMillis() + ".jpg";
        }
        String low = name.toLowerCase(Locale.US);
        if (!low.endsWith(".jpg") && !low.endsWith(".jpeg") && !low.endsWith(".png")
                && !low.endsWith(".webp") && !low.endsWith(".bmp")) {
            name = name + ".jpg";
        }
        return name;
    }

    /** 清洗上传背景壁纸文件名（HTML 或视频），防止路径穿越并确保后缀匹配类型。 */
    public static String safeBackgroundFileName(String raw, String type) {
        boolean isVideo = "video".equalsIgnoreCase(type);
        String name = raw == null ? "" : raw.trim();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        name = name.replace("..", "").replaceAll("[^a-zA-Z0-9._\\-\u4e00-\u9fa5]", "_");
        while (name.startsWith(".")) {
            name = name.substring(1);
        }
        if (name.length() == 0) {
            name = (isVideo ? "bg_video_" : "bg_html_") + System.currentTimeMillis()
                    + (isVideo ? ".mp4" : ".html");
        }
        String low = name.toLowerCase(Locale.US);
        if (isVideo) {
            if (!low.endsWith(".mp4") && !low.endsWith(".webm") && !low.endsWith(".mkv")
                    && !low.endsWith(".mov") && !low.endsWith(".m4v")) {
                name = name + ".mp4";
            }
        } else {
            if (!low.endsWith(".html") && !low.endsWith(".htm")) {
                name = name + ".html";
            }
        }
        return name;
    }

    public static int clampPort(int port) {
        if (port < 1024 || port > 65535) {
            return 8080;
        }
        return port;
    }

    private static String normMusicMode(String m) {
        if ("lx_source".equals(m) || "lx_script".equals(m) || "direct".equals(m)) {
            return m;
        }
        return "lx_api";
    }

    private static String normMusicSource(String s) {
        String v = s == null ? "" : s.trim().toLowerCase(Locale.US);
        if ("kw".equals(v) || "wy".equals(v) || "tx".equals(v)
                || "kg".equals(v) || "mg".equals(v)) {
            return v;
        }
        return "all";
    }

    private static int clampInt(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static double clamp(double v, double lo, double hi) {
        if (Double.isNaN(v)) {
            return lo;
        }
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static double round(double v, int scale) {
        double p = Math.pow(10.0, scale);
        return Math.round(v * p) / p;
    }
}
