package com.xiaozhi.speaker.web;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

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
}
