package com.tangbao.speaker.web;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class WebConfigTtsPatchTest {

    @Test
    public void cloudTtsFieldsInWebUiAreNotDroppedBySanitizer() throws Exception {
        JSONObject raw = new JSONObject("{\"tts\":{\"engine\":\"cloud\",\"endpoint\":\" http://127.0.0.1:18080/v1 \","
                + "\"apiKey\":\"k-test\",\"model\":\"tts-x\",\"voice\":\"v1\"}}");
        JSONObject clean = WebConfigHelper.sanitizePatch(raw, new JSONObject());
        JSONObject tts = clean.getJSONObject("tts");
        assertEquals("cloud", tts.getString("engine"));
        assertEquals("http://127.0.0.1:18080/v1", tts.getString("endpoint"));
        assertEquals("k-test", tts.getString("apiKey"));
        assertEquals("tts-x", tts.getString("model"));
        assertEquals("v1", tts.getString("voice"));
        assertTrue(tts.length() == 5);
    }

    @Test
    public void openaiAsrFieldsInWebUiAreNotDroppedBySanitizer() throws Exception {
        JSONObject raw = new JSONObject("{\"asr\":{\"provider\":\"openai\",\"endpoint\":\"http://127.0.0.1:18080/v1\","
                + "\"apiKey\":\"ak\",\"model\":\"whisper-mock\",\"language\":\"zh\"}}");
        JSONObject clean = WebConfigHelper.sanitizePatch(raw, new JSONObject());
        JSONObject asr = clean.getJSONObject("asr");
        assertEquals("openai", asr.getString("provider"));
        assertEquals("http://127.0.0.1:18080/v1", asr.getString("endpoint"));
        assertEquals("ak", asr.getString("apiKey"));
        assertEquals("whisper-mock", asr.getString("model"));
        assertEquals("zh", asr.getString("language"));
    }
}
