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
                .put("music", new JSONObject().put("apiKey", ""))
                .put("list", new JSONArray().put(new JSONObject().put("secret", "s3cr3t")));

        JSONObject masked = WebConfigHelper.maskSecretsForExport(cfg);

        assertEquals(HIDDEN, masked.getJSONObject("llm").getString("apiKey"));
        assertEquals("gpt-4o-mini", masked.getJSONObject("llm").getString("model"));
        assertEquals(HIDDEN, masked.getJSONObject("xiaozhi").getString("token"));
        assertEquals("02:00:00:00", masked.getJSONObject("xiaozhi").getString("deviceMac"));
        assertEquals(HIDDEN, masked.getJSONObject("web").getString("pin"));
        assertEquals("", masked.getJSONObject("music").getString("apiKey"));
        assertEquals(HIDDEN, masked.getJSONArray("list").getJSONObject(0).getString("secret"));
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
