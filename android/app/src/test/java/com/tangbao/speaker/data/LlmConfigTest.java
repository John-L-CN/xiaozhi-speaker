package com.tangbao.speaker.data;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** {@link LlmConfig} 配置就绪判定单测（含豆包共享凭据文件在核心未初始化时的读盘路径）。 */
public class LlmConfigTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static JSONObject llm(String provider, String endpoint, String apiKey) throws Exception {
        return new JSONObject()
                .put("provider", provider)
                .put("endpoint", endpoint == null ? "" : endpoint)
                .put("apiKey", apiKey == null ? "" : apiKey);
    }

    private void writeCred(String name, String json) throws Exception {
        File f = new File(tmp.getRoot(), name);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    public void parsesTokenInputFormats() {
        assertEquals("tok-123", LlmConfig.parseTokenInput("tok-123"));
        assertEquals("tok-123", LlmConfig.parseTokenInput("\"tok-123\""));
        assertEquals("tok-123", LlmConfig.parseTokenInput("{\"value\":\"tok-123\"}"));
        assertEquals("tok-123", LlmConfig.parseTokenInput("Bearer tok-123"));
        assertEquals("", LlmConfig.parseTokenInput("  "));
        assertEquals("", LlmConfig.parseTokenInput("null"));
        assertEquals("", LlmConfig.parseTokenInput(null));
    }

    @Test
    public void deepSeekWebRequiresToken() throws Exception {
        assertTrue(LlmConfig.isConfigured(llm("deepseek_web", "", "userToken-abc"), tmp.getRoot()));
        assertFalse(LlmConfig.isConfigured(llm("deepseek_web", "", "  "), tmp.getRoot()));
    }

    @Test
    public void doubaoWebReadsSharedCredentialFileWithoutCore() throws Exception {
        // 首次读取：尚无凭据文件
        assertFalse(LlmConfig.isConfigured(llm("doubao_web", "", ""), tmp.getRoot()));

        // 新版共享凭据文件（豆包登录后由 Rust 侧写入）
        writeCred(LlmConfig.CRED_FILE,
                new JSONObject().put("cookie", "sessionid=abc; ttwid=xyz").toString());
        assertTrue(LlmConfig.isConfigured(llm("doubao_web", "", ""), tmp.getRoot()));
    }

    @Test
    public void doubaoWebAcceptsLegacyCredentialFile() throws Exception {
        writeCred(LlmConfig.LEGACY_CRED_FILE,
                new JSONObject().put("cookie", "sid_tt=abc").toString());
        assertTrue(LlmConfig.isConfigured(llm("doubao_web", "", ""), tmp.getRoot()));
    }

    @Test
    public void doubaoWebRejectsEmptyOrBrokenCredentialFile() throws Exception {
        writeCred(LlmConfig.CRED_FILE, new JSONObject().put("cookie", "   ").toString());
        writeCred(LlmConfig.LEGACY_CRED_FILE, "{not-json");
        assertFalse(LlmConfig.isConfigured(llm("doubao_web", "", ""), tmp.getRoot()));
    }

    @Test
    public void officialProviderRequiresEndpointAndKeyOrLocalHost() throws Exception {
        assertTrue(LlmConfig.isConfigured(
                llm("deepseek", "https://api.deepseek.com/v1", "sk-123"), tmp.getRoot()));
        assertFalse(LlmConfig.isConfigured(
                llm("deepseek", "https://api.deepseek.com/v1", ""), tmp.getRoot()));
        assertFalse(LlmConfig.isConfigured(
                llm("deepseek", "", "sk-123"), tmp.getRoot()));
        // 本机/局域网自建（Ollama / vLLM）可免 API Key
        assertTrue(LlmConfig.isConfigured(
                llm("custom", "http://127.0.0.1:11434/v1", ""), tmp.getRoot()));
        assertTrue(LlmConfig.isConfigured(
                llm("custom", "http://192.168.1.50:8000/v1", ""), tmp.getRoot()));
    }

    @Test
    public void photoInputNoticeReflectsBothReverseVisionChannels() {
        assertTrue(LlmConfig.PHOTO_INPUT_NOTICE.contains("逆向豆包"));
        assertTrue(LlmConfig.PHOTO_INPUT_NOTICE.contains("DeepSeek"));
        assertTrue(LlmConfig.PHOTO_INPUT_NOTICE.contains("自定义视觉模型"));
        assertFalse(LlmConfig.PHOTO_INPUT_NOTICE.contains("不支持照片输入"));
    }
}
