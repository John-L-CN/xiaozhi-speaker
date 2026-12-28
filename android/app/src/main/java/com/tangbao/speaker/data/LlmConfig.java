package com.tangbao.speaker.data;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * AI 对话服务的配置就绪判定（首页引导卡 / 设置页状态共用一份口径）。
 *
 * <p>为什么豆包网页版直接读凭据文件而不是查 {@code doubao_tts_status} 命令：
 * 首页 {@code onCreate} 就会调用本判定，而 Rust 核心要等常驻服务启动后在工作线程初始化，
 * 此时同步命令只会返回 {@code {"ok":false,"msg":"core not inited"}}，
 * 已登录用户会被误判成「未配置」，每次打开 App 都弹「先配置 AI 对话服务」。
 * 凭据文件（{@code doubao_credentials.json}，兼容旧版 {@code doubao_tts_credentials.json}）
 * 由 Rust 侧写入，字段与 {@code rust/core/src/net/doubao_tts.rs::load_creds} 保持一致。
 */
public final class LlmConfig {

    public static final String ACTION_CREDENTIAL_SAVED = "com.tangbao.speaker.CREDENTIAL_SAVED";
    public static final String PROVIDER_DOUBAO_WEB = "doubao_web";
    public static final String PROVIDER_DEEPSEEK_WEB = "deepseek_web";

    /** 开启 AI 拍照时展示的识图通路说明（逆向豆包 / DeepSeek 原生识图均已实测支持）。 */
    public static final String PHOTO_INPUT_NOTICE =
            "支持逆向豆包、逆向 DeepSeek 直接识图，也可在高级设置配置自定义视觉模型";

    /** 豆包共享登录凭据文件名，见 rust/core/src/net/doubao_tts.rs。 */
    static final String CRED_FILE = "doubao_credentials.json";
    /** 旧版只给 TTS 用的凭据文件名（读取时兼容）。 */
    static final String LEGACY_CRED_FILE = "doubao_tts_credentials.json";

    private LlmConfig() {
    }

    /** 当前配置是否已完成 AI 对话服务配置。 */
    public static boolean isConfigured(Context ctx) {
        if (ctx == null) {
            return false;
        }
        JSONObject llm = Prefs.config(ctx).optJSONObject("llm");
        return isConfigured(llm, ctx.getFilesDir());
    }

    /**
     * 纯逻辑版本（便于单测）。
     *
     * @param llm      {@code config.llm} 节点
     * @param filesDir 应用 filesDir，豆包登录凭据所在目录
     */
    public static boolean isConfigured(JSONObject llm, File filesDir) {
        if (llm == null) {
            return false;
        }
        String prov = llm.optString("provider", PROVIDER_DOUBAO_WEB)
                .trim().toLowerCase(Locale.US);
        if (PROVIDER_DEEPSEEK_WEB.equals(prov)) {
            return !llm.optString("apiKey", "").trim().isEmpty();
        }
        if (PROVIDER_DOUBAO_WEB.equals(prov)) {
            return isDoubaoLoggedIn(filesDir);
        }
        String ep = llm.optString("endpoint", "").trim();
        if (ep.isEmpty()) {
            return false;
        }
        String key = llm.optString("apiKey", "").trim();
        if (!key.isEmpty()) {
            return true;
        }
        // 本机或局域网自建大模型（如 Ollama / vLLM）可无需 API Key
        String low = ep.toLowerCase(Locale.US);
        return low.contains("://localhost") || low.contains("://127.")
                || low.contains("://192.168.") || low.contains("://10.") || low.contains("://172.");
    }

    /** 豆包网页版登录态是否已落盘（与核心 status_summary 的判定口径一致：Cookie 非空即已登录）。 */
    public static boolean isDoubaoLoggedIn(File filesDir) {
        if (filesDir == null) {
            return false;
        }
        for (String name : new String[]{CRED_FILE, LEGACY_CRED_FILE}) {
            File f = new File(filesDir, name);
            if (!f.isFile() || !f.canRead()) {
                continue;
            }
            try {
                JSONObject o = new JSONObject(readUtf8(f));
                if (!o.optString("cookie", "").trim().isEmpty()) {
                    return true;
                }
            } catch (Throwable ignored) {
                // 文件损坏/正在写入：继续尝试下一个候选文件，最终视为未登录
            }
        }
        return false;
    }

    /**
     * 规范化 DeepSeek Token 输入：兼容 evaluateJavascript 返回值、localStorage.userToken 的
     * JSON（含 {@code {"value":"..."}} 包装）以及 {@code Bearer } 前缀；无效返回空串。
     */
    public static String parseTokenInput(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.isEmpty() || "null".equalsIgnoreCase(s) || "\"\"".equals(s)) {
            return "";
        }
        for (int i = 0; i < 3; i++) {
            if (s.startsWith("\"")) {
                try {
                    Object v = new org.json.JSONTokener(s).nextValue();
                    if (v instanceof String) {
                        s = ((String) v).trim();
                        continue;
                    }
                } catch (Throwable ignored) {
                }
                break;
            }
            if (s.startsWith("{")) {
                try {
                    String v = new JSONObject(s).optString("value", "").trim();
                    if (!v.isEmpty()) {
                        s = v;
                        continue;
                    }
                } catch (Throwable ignored) {
                }
                break;
            }
            break;
        }
        if (s.regionMatches(true, 0, "Bearer ", 0, 7)) {
            s = s.substring(7).trim();
        }
        return s.isEmpty() || "null".equalsIgnoreCase(s) || s.length() > 8192 ? "" : s;
    }

    private static String readUtf8(File f) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            char[] buf = new char[4096];
            int n;
            while ((n = r.read(buf)) > 0) {
                sb.append(buf, 0, n);
            }
        }
        return sb.toString();
    }
}
