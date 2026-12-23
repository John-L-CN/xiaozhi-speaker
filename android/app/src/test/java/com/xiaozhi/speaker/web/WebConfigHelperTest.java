package com.xiaozhi.speaker.web;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 导出脱敏单测：apiKey / token / pin 等敏感字段在日志包里必须打码。
 */
public class WebConfigHelperTest {

    private static final String HIDDEN = "***已隐藏***";

    @Test
    public void exportMaskHidesSecretsRecursively() throws Exception {
        JSONObject cfg = new JSONObject()
                .put("llm", new JSONObject().put("apiKey", "sk-123").put("model", "gpt-4o-mini"))
                .put("xiaozhi", new JSONObject().put("token", "device-token").put("deviceMac", "02:00:00:00"))
                .put("web", new JSONObject().put("pin", "1234"))
                .put("book", new JSONObject().put("enabled", true).put("baseUrl", "http://192.168.1.21:3002").put("token", "book-tok"))
                .put("music", new JSONObject().put("apiKey", "").put("sources", new JSONArray()
                        .put(new JSONObject().put("id", "s1").put("apiKey", "src-secret"))))
                .put("list", new JSONArray().put(new JSONObject().put("secret", "s3cr3t")));

        JSONObject masked = WebConfigHelper.maskSecretsForExport(cfg);

        assertEquals(HIDDEN, masked.getJSONObject("llm").getString("apiKey"));
        assertEquals("gpt-4o-mini", masked.getJSONObject("llm").getString("model"));
        assertEquals(HIDDEN, masked.getJSONObject("xiaozhi").getString("token"));
        assertEquals("02:00:00:00", masked.getJSONObject("xiaozhi").getString("deviceMac"));
        assertEquals(HIDDEN, masked.getJSONObject("web").getString("pin"));
        assertEquals(HIDDEN, masked.getJSONObject("book").getString("token"));
        assertEquals("", masked.getJSONObject("music").getString("apiKey"));
        assertEquals(HIDDEN, masked.getJSONObject("music").getJSONArray("sources").getJSONObject(0).getString("apiKey"));
        assertEquals(HIDDEN, masked.getJSONArray("list").getJSONObject(0).getString("secret"));
    }

    @Test
    public void sanitizesBookAndMusicSources() throws Exception {
        JSONObject patch = new JSONObject()
                .put("book", new JSONObject()
                        .put("enabled", true)
                        .put("baseUrl", " http://192.168.1.21:3002/ ")
                        .put("token", " tok ")
                        .put("timeoutMs", 999999))
                .put("music", new JSONObject()
                        .put("sources", new JSONArray().put(new JSONObject()
                                .put("id", " s1 ")
                                .put("mode", "bad")
                                .put("base", " https://a.example.com/ ")
                                .put("apiKey", " k "))));
        JSONObject clean = WebConfigHelper.sanitizePatch(patch, new JSONObject());
        assertEquals("http://192.168.1.21:3002", clean.getJSONObject("book").getString("baseUrl"));
        assertEquals("tok", clean.getJSONObject("book").getString("token"));
        assertEquals(120000, clean.getJSONObject("book").getInt("timeoutMs"));
        JSONObject src = clean.getJSONObject("music").getJSONArray("sources").getJSONObject(0);
        assertEquals("s1", src.getString("id"));
        assertEquals("lx_api", src.getString("mode"));
        assertEquals("https://a.example.com", src.getString("base"));
    }

    @Test
    public void sanitizesLyricSwitchPositionAndAlignment() throws Exception {
        JSONObject patch = new JSONObject().put("ui", new JSONObject()
                .put("lyrics", false)
                .put("lyricPosition", "unsupported")
                .put("lyricAlign", "right"));
        JSONObject ui = WebConfigHelper.sanitizePatch(patch, new JSONObject()).getJSONObject("ui");
        assertFalse(ui.getBoolean("lyrics"));
        assertEquals("bottom", ui.getString("lyricPosition"));
        assertEquals("right", ui.getString("lyricAlign"));

        JSONObject top = new JSONObject().put("ui", new JSONObject()
                .put("lyrics", true)
                .put("lyricPosition", "TOP")
                .put("lyricAlign", "bad"));
        JSONObject ui2 = WebConfigHelper.sanitizePatch(top, new JSONObject()).getJSONObject("ui");
        assertTrue(ui2.getBoolean("lyrics"));
        assertEquals("top", ui2.getString("lyricPosition"));
        assertEquals("center", ui2.getString("lyricAlign"));
    }

    @Test
    public void allowPhotoIsCoercedToBoolean() throws Exception {
        JSONObject patch = new JSONObject().put("xiaozhi", new JSONObject().put("allowPhoto", "false"));
        assertFalse(WebConfigHelper.sanitizePatch(patch, new JSONObject())
                .getJSONObject("xiaozhi").getBoolean("allowPhoto"));
        JSONObject patch2 = new JSONObject().put("xiaozhi", new JSONObject().put("allowPhoto", true));
        assertTrue(WebConfigHelper.sanitizePatch(patch2, new JSONObject())
                .getJSONObject("xiaozhi").getBoolean("allowPhoto"));
    }

    @Test
    public void exportMaskDoesNotMutateSourceConfig() throws Exception {
        JSONObject cfg = new JSONObject().put("llm", new JSONObject().put("apiKey", "sk-123"));
        WebConfigHelper.maskSecretsForExport(cfg);
        assertEquals("sk-123", cfg.getJSONObject("llm").getString("apiKey"));
    }

    @Test
    public void readMaskOnlyClearsWebPin() throws Exception {
        JSONObject cfg = new JSONObject()
                .put("web", new JSONObject().put("pin", "9999"))
                .put("llm", new JSONObject().put("apiKey", "sk-123"));
        JSONObject masked = WebConfigHelper.maskConfigForRead(cfg);
        assertEquals("", masked.getJSONObject("web").getString("pin"));
        assertEquals(true, masked.getJSONObject("web").getBoolean("hasPin"));
        assertEquals("sk-123", masked.getJSONObject("llm").getString("apiKey"));
    }

    @Test
    public void sanitizesLxScriptAudioBargeUiAndBackgrounds() throws Exception {
        JSONObject patch = new JSONObject()
                .put("audio", new JSONObject().put("inputGain", 3.5))
                .put("dialog", new JSONObject().put("bargeMinMs", 120))
                .put("ui", new JSONObject().put("captionLines", 8).put("siriEffects", false))
                .put("album", new JSONObject()
                        .put("mode", "video")
                        .put("htmlSource", " builtin://starry_night ")
                        .put("videoSource", " https://cdn.example.com/bg.mp4 "))
                .put("music", new JSONObject()
                        .put("mode", "lx_script")
                        .put("scriptFile", " src-js-1234.js ")
                        .put("sources", new JSONArray().put(new JSONObject()
                                .put("id", "src-js-1234")
                                .put("mode", "lx_script")
                                .put("scriptFile", " src-js-1234.js ")
                                .put("platforms", new JSONArray().put("KW").put("tx")))));

        JSONObject clean = WebConfigHelper.sanitizePatch(patch, new JSONObject());
        assertEquals(3.5, clean.getJSONObject("audio").getDouble("inputGain"), 0.001);
        assertEquals(120, clean.getJSONObject("dialog").getInt("bargeMinMs"));
        assertEquals(8, clean.getJSONObject("ui").getInt("captionLines"));
        assertEquals(false, clean.getJSONObject("ui").getBoolean("siriEffects"));
        assertEquals("video", clean.getJSONObject("album").getString("mode"));
        assertEquals("builtin://starry_night", clean.getJSONObject("album").getString("htmlSource"));
        assertEquals("https://cdn.example.com/bg.mp4", clean.getJSONObject("album").getString("videoSource"));

        JSONObject mus = clean.getJSONObject("music");
        assertEquals("lx_script", mus.getString("mode"));
        assertEquals("src-js-1234.js", mus.getString("scriptFile"));
        JSONObject src = mus.getJSONArray("sources").getJSONObject(0);
        assertEquals("lx_script", src.getString("mode"));
        assertEquals("src-js-1234.js", src.getString("scriptFile"));
        assertEquals("kw", src.getJSONArray("platforms").getString(0));
        assertEquals("tx", src.getJSONArray("platforms").getString(1));
    }

    @Test
    public void clampsOutOfRangeAudioGainCaptionAndSafeBgNames() throws Exception {
        JSONObject patch = new JSONObject()
                .put("audio", new JSONObject().put("inputGain", 9.0))
                .put("dialog", new JSONObject().put("bargeMinMs", 20))
                .put("ui", new JSONObject().put("captionLines", 50))
                .put("album", new JSONObject().put("mode", "invalid_mode"));
        JSONObject clean = WebConfigHelper.sanitizePatch(patch, new JSONObject());
        assertEquals(4.0, clean.getJSONObject("audio").getDouble("inputGain"), 0.001);
        assertEquals(100, clean.getJSONObject("dialog").getInt("bargeMinMs"));
        assertEquals(10, clean.getJSONObject("ui").getInt("captionLines"));
        assertEquals("html", clean.getJSONObject("album").getString("mode"));

        JSONObject musicSrcPatch = new JSONObject()
                .put("music", new JSONObject().put("source", "ALL"));
        assertEquals("all", WebConfigHelper.sanitizePatch(musicSrcPatch, new JSONObject())
                .getJSONObject("music").getString("source"));
        JSONObject badMusicSrcPatch = new JSONObject()
                .put("music", new JSONObject().put("source", "invalid_plat"));
        assertEquals("all", WebConfigHelper.sanitizePatch(badMusicSrcPatch, new JSONObject())
                .getJSONObject("music").getString("source"));

        assertEquals("scene.html", WebConfigHelper.safeBackgroundFileName("../../dir/scene", "html"));
        assertEquals("clip.mp4", WebConfigHelper.safeBackgroundFileName("../clip", "video"));
        assertEquals("loop.webm", WebConfigHelper.safeBackgroundFileName("loop.webm", "video"));
    }

    @Test
    public void invalidThemeFallsBackToLightAndExplicitDarkIsKept() throws Exception {
        JSONObject bad = new JSONObject().put("ui", new JSONObject().put("theme", "bogus"));
        assertEquals("light", WebConfigHelper.sanitizePatch(bad, new JSONObject())
                .getJSONObject("ui").getString("theme"));
        JSONObject dark = new JSONObject().put("ui", new JSONObject().put("theme", "dark"));
        assertEquals("dark", WebConfigHelper.sanitizePatch(dark, new JSONObject())
                .getJSONObject("ui").getString("theme"));
    }

    @Test
    public void sanitizesAutoGainKeepScreenOnAndAlbumScaleEffects() throws Exception {
        JSONObject patch = new JSONObject()
                .put("audio", new JSONObject().put("autoGain", false))
                .put("ui", new JSONObject().put("keepScreenOn", false))
                .put("album", new JSONObject()
                        .put("mode", "auto")
                        .put("scaleMode", "fit_blur")
                        .put("transition", "zoom_fade")
                        .put("motion", "zoom_in"));
        JSONObject clean = WebConfigHelper.sanitizePatch(patch, new JSONObject());
        assertEquals(false, clean.getJSONObject("audio").getBoolean("autoGain"));
        assertEquals(false, clean.getJSONObject("ui").getBoolean("keepScreenOn"));
        JSONObject alb = clean.getJSONObject("album");
        assertEquals("auto", alb.getString("mode"));
        assertEquals("fit_blur", alb.getString("scaleMode"));
        assertEquals("zoom_fade", alb.getString("transition"));
        assertEquals("zoom_in", alb.getString("motion"));

        JSONObject bad = new JSONObject().put("album", new JSONObject()
                .put("scaleMode", "stretch_bad")
                .put("transition", "warp")
                .put("motion", "spin"));
        JSONObject norm = WebConfigHelper.sanitizePatch(bad, new JSONObject());
        assertEquals("cover", norm.getJSONObject("album").getString("scaleMode"));
        assertEquals("fade", norm.getJSONObject("album").getString("transition"));
        assertEquals("ken_burns", norm.getJSONObject("album").getString("motion"));
    }

    @Test
    public void sanitizesAsrProvider() throws Exception {
        JSONObject ok = WebConfigHelper.sanitizePatch(new JSONObject()
                .put("asr", new JSONObject().put("provider", " DouBao ")), new JSONObject());
        assertEquals("doubao", ok.getJSONObject("asr").getString("provider"));

        JSONObject bad = WebConfigHelper.sanitizePatch(new JSONObject()
                .put("asr", new JSONObject().put("provider", "whisper")), new JSONObject());
        assertEquals("doubao", bad.getJSONObject("asr").getString("provider"));

        JSONObject openai = WebConfigHelper.sanitizePatch(new JSONObject()
                .put("asr", new JSONObject().put("provider", " OpenAI ")), new JSONObject());
        assertEquals("openai", openai.getJSONObject("asr").getString("provider"));

        JSONObject org = WebConfigHelper.sanitizePatch(new JSONObject()
                .put("asr", new JSONObject().put("doubaoOrganize", false)), new JSONObject());
        assertEquals(false, org.getJSONObject("asr").getBoolean("doubaoOrganize"));
    }

    @Test
    public void sanitizesDirectModeLlmTtsAndMasksCookieSecrets() throws Exception {
        JSONObject patch = new JSONObject()
                .put("llm", new JSONObject()
                        .put("provider", " TokenRhythm ")
                        .put("visionEndpoint", " https://v.example.com/v1 ")
                        .put("visionApiKey", " sk-vis ")
                        .put("visionModel", " gpt-4o "))
                .put("tts", new JSONObject()
                        .put("engine", " DouBao ")
                        .put("doubaoVoice", "  ")
                        .put("doubaoSpeed", 3.5));
        JSONObject clean = WebConfigHelper.sanitizePatch(patch, new JSONObject());
        assertEquals("tokenrhythm", clean.getJSONObject("llm").getString("provider"));
        JSONObject reverseDs = WebConfigHelper.sanitizePatch(new JSONObject()
                .put("llm", new JSONObject().put("provider", " DeepSeek_Web ")), new JSONObject());
        assertEquals("deepseek_web", reverseDs.getJSONObject("llm").getString("provider"));
        JSONObject reverseDb = WebConfigHelper.sanitizePatch(new JSONObject()
                .put("llm", new JSONObject().put("provider", "doubao_web")), new JSONObject());
        assertEquals("doubao_web", reverseDb.getJSONObject("llm").getString("provider"));
        assertEquals("https://v.example.com/v1", clean.getJSONObject("llm").getString("visionEndpoint"));
        assertEquals("sk-vis", clean.getJSONObject("llm").getString("visionApiKey"));
        assertEquals("gpt-4o", clean.getJSONObject("llm").getString("visionModel"));
        assertEquals("doubao", clean.getJSONObject("tts").getString("engine"));
        assertEquals("zh_female_wenroutaozi_uranus_bigtts", clean.getJSONObject("tts").getString("doubaoVoice"));
        assertEquals(2.0, clean.getJSONObject("tts").getDouble("doubaoSpeed"), 0.001);

        JSONObject badProv = WebConfigHelper.sanitizePatch(new JSONObject()
                .put("llm", new JSONObject().put("provider", "unknown_x")), new JSONObject());
        assertEquals("custom", badProv.getJSONObject("llm").getString("provider"));

        JSONObject effOk = WebConfigHelper.sanitizePatch(new JSONObject()
                .put("llm", new JSONObject().put("reasoningEffort", " HIGH ")), new JSONObject());
        assertEquals("high", effOk.getJSONObject("llm").getString("reasoningEffort"));

        JSONObject effNone = WebConfigHelper.sanitizePatch(new JSONObject()
                .put("llm", new JSONObject().put("reasoningEffort", "none")), new JSONObject());
        assertEquals("none", effNone.getJSONObject("llm").getString("reasoningEffort"));

        JSONObject effBad = WebConfigHelper.sanitizePatch(new JSONObject()
                .put("llm", new JSONObject().put("reasoningEffort", "turbo_ultra")), new JSONObject());
        assertEquals("none", effBad.getJSONObject("llm").getString("reasoningEffort"));

        JSONObject msPatch = WebConfigHelper.sanitizePatch(new JSONObject()
                .put("llm", new JSONObject()
                        .put("memoryEnabled", false)
                        .put("webSearchEnabled", true)
                        .put("webSearchMode", "TOOL")
                        .put("searchProvider", "BOCHA")
                        .put("searchEndpoint", " https://api.bochaai.com/v1/web-search ")
                        .put("searchApiKey", " sk-search-123 ")), new JSONObject());
        JSONObject msLlm = msPatch.getJSONObject("llm");
        assertFalse(msLlm.getBoolean("memoryEnabled"));
        assertTrue(msLlm.getBoolean("webSearchEnabled"));
        assertEquals("tool", msLlm.getString("webSearchMode"));
        assertEquals("bocha", msLlm.getString("searchProvider"));
        assertEquals("https://api.bochaai.com/v1/web-search", msLlm.getString("searchEndpoint"));
        assertEquals("sk-search-123", msLlm.getString("searchApiKey"));

        JSONObject msBad = WebConfigHelper.sanitizePatch(new JSONObject()
                .put("llm", new JSONObject()
                        .put("webSearchMode", "bogus")
                        .put("searchProvider", "invalid")), new JSONObject());
        assertEquals("auto", msBad.getJSONObject("llm").getString("webSearchMode"));
        assertEquals("builtin", msBad.getJSONObject("llm").getString("searchProvider"));

        JSONObject secretCfg = new JSONObject()
                .put("llm", new JSONObject()
                        .put("visionApiKey", "sk-v")
                        .put("searchApiKey", "sk-s"))
                .put("extra", new JSONObject()
                        .put("cookie", "sessionid=abc")
                        .put("sessionid", "xyz")
                        .put("sid_tt", "sid123"));
        JSONObject masked = WebConfigHelper.maskSecretsForExport(secretCfg);
        assertEquals(HIDDEN, masked.getJSONObject("llm").getString("visionApiKey"));
        assertEquals(HIDDEN, masked.getJSONObject("llm").getString("searchApiKey"));
        assertEquals(HIDDEN, masked.getJSONObject("extra").getString("cookie"));
        assertEquals(HIDDEN, masked.getJSONObject("extra").getString("sessionid"));
        assertEquals(HIDDEN, masked.getJSONObject("extra").getString("sid_tt"));
    }
}
