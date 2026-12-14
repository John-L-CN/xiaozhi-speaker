package com.xiaozhi.speaker.service;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** {@link LxScriptEngine} 纯 Java 辅助函数与安全校验单元测试。 */
public class LxScriptEngineTest {

    @Test
    public void safeScriptNameGuardsTraversalAndNonJs() {
        assertTrue(LxScriptEngine.isSafeScriptName("src-js-abcd1234.js"));
        assertFalse(LxScriptEngine.isSafeScriptName(null));
        assertFalse(LxScriptEngine.isSafeScriptName(""));
        assertFalse(LxScriptEngine.isSafeScriptName("../evil.js"));
        assertFalse(LxScriptEngine.isSafeScriptName("sub/test.js"));
        assertFalse(LxScriptEngine.isSafeScriptName("sub\\test.js"));
        assertFalse(LxScriptEngine.isSafeScriptName("source.json"));
    }

    @Test
    public void errorJsonProducesStructuredFailure() throws Exception {
        JSONObject obj = new JSONObject(LxScriptEngine.errorJson("脚本解析失败"));
        assertFalse(obj.getBoolean("ok"));
        assertEquals("脚本解析失败", obj.getString("msg"));
    }

    @Test
    public void redirectUrlResolvesRelativeAndCrossHost() throws Exception {
        assertEquals(
                "https://cdn.example.com/audio/1.mp3?token=abc",
                LxScriptEngine.computeRedirectUrl("https://api.example.com/url", "https://cdn.example.com/audio/1.mp3?token=abc"));
        assertEquals(
                "https://api.example.com/v2/stream.mp3",
                LxScriptEngine.computeRedirectUrl("https://api.example.com/v1/url?id=1", "/v2/stream.mp3"));
    }

    @Test
    public void joinHeaderValuesHandlesEmptySingleMultiple() {
        assertEquals("", LxScriptEngine.joinHeaderValues(null));
        assertEquals("", LxScriptEngine.joinHeaderValues(Collections.<String>emptyList()));
        assertEquals("bytes 0-0/1234", LxScriptEngine.joinHeaderValues(Collections.singletonList("bytes 0-0/1234")));
        assertEquals("a=1, b=2", LxScriptEngine.joinHeaderValues(Arrays.asList("a=1", "b=2")));
    }
}
