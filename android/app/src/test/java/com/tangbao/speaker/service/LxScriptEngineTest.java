package com.tangbao.speaker.service;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;

import javax.crypto.Cipher;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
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

    @Test
    public void base64AndMd5AndRandomMatchStandardVectors() throws Exception {
        byte[] sample = "你好，LX Music!".getBytes(StandardCharsets.UTF_8);
        String enc = LxScriptEngine.b64Encode(sample);
        assertArrayEquals(sample, LxScriptEngine.b64Decode(enc));
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", LxScriptEngine.cryptoMd5Hex(""));
        assertEquals("900150983cd24fb0d6963f7d28e17f72", LxScriptEngine.cryptoMd5Hex("abc"));

        byte[] r1 = LxScriptEngine.b64Decode(LxScriptEngine.cryptoRandomBytesB64(16));
        byte[] r2 = LxScriptEngine.b64Decode(LxScriptEngine.cryptoRandomBytesB64(16));
        assertEquals(16, r1.length);
        assertFalse(Arrays.equals(r1, r2));
    }

    @Test
    public void aesEncryptSupportsCbcAndEcb() throws Exception {
        String keyB64 = LxScriptEngine.b64Encode("0123456789abcdef".getBytes(StandardCharsets.UTF_8));
        String ivB64 = LxScriptEngine.b64Encode("fedcba9876543210".getBytes(StandardCharsets.UTF_8));
        String dataB64 = LxScriptEngine.b64Encode("hello world".getBytes(StandardCharsets.UTF_8));

        String cbc = LxScriptEngine.cryptoAesEncryptB64(dataB64, "aes-128-cbc", keyB64, ivB64);
        String ecb = LxScriptEngine.cryptoAesEncryptB64(dataB64, "aes-128-ecb", keyB64, "");
        assertFalse(cbc.isEmpty());
        assertFalse(ecb.isEmpty());
        assertNotEquals(cbc, ecb);
    }

    @Test
    public void rsaNoPaddingZeroLeftPadsToModulusAndRoundTrips() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(1024);
        KeyPair kp = kpg.generateKeyPair();
        String pubPem = "-----BEGIN PUBLIC KEY-----\n"
                + LxScriptEngine.b64Encode(kp.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        byte[] plain = "secret-aes-key".getBytes(StandardCharsets.UTF_8);
        String encB64 = LxScriptEngine.cryptoRsaEncryptB64(LxScriptEngine.b64Encode(plain), pubPem);

        Cipher dec = Cipher.getInstance("RSA/ECB/NoPadding");
        dec.init(Cipher.DECRYPT_MODE, kp.getPrivate());
        byte[] recovered = dec.doFinal(LxScriptEngine.b64Decode(encB64));
        assertEquals(128, recovered.length);
        assertArrayEquals(plain, Arrays.copyOfRange(recovered, 128 - plain.length, 128));
    }

    @Test
    public void zlibDeflateAndInflateRoundTripsAndParsesMeta() throws Exception {
        byte[] orig = "repeated text for zlib compression check! repeated text!".getBytes(StandardCharsets.UTF_8);
        String deflated = LxScriptEngine.zlibDeflateB64(LxScriptEngine.b64Encode(orig));
        byte[] inflated = LxScriptEngine.b64Decode(LxScriptEngine.zlibInflateB64(deflated));
        assertArrayEquals(orig, inflated);

        String script = "/*!\n * @name 栖弦\n * @description 全平台\n * @version 1.1.2\n * @author dev\n * @homepage https://example.com\n */\n";
        Map<String, String> meta = LxScriptEngine.parseScriptMeta(script);
        assertEquals("栖弦", meta.get("name"));
        assertEquals("全平台", meta.get("description"));
        assertEquals("1.1.2", meta.get("version"));
        assertEquals("dev", meta.get("author"));
        assertEquals("https://example.com", meta.get("homepage"));
    }
}
