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
            + "\"wake\":{\"enabled\":true,\"threshold\":0.62,\"sensitivity\":0.5,\"cooldownMs\":1200,"
            + "\"words\":[\"小智小智\",\"你好小智\"]},"
            + "\"dialog\":{\"continuous\":true,\"followupMs\":6000,\"maxTurns\":12,\"bargeIn\":\"keyword\","
            + "\"bargeRatio\":1.45,\"bargeMinMs\":320,\"bargeGraceMs\":260},"
            + "\"audio\":{\"inputGain\":1.0,\"aec\":true,\"sampleRate\":16000},"
            + "\"asr\":{\"endpoint\":\"\",\"apiKey\":\"\",\"model\":\"whisper-1\",\"language\":\"zh\"},"
            + "\"llm\":{\"endpoint\":\"\",\"apiKey\":\"\",\"model\":\"gpt-4o-mini\","
            + "\"systemPrompt\":\"你是小智，一台智能音箱。回答口语化、简洁，控制在两句以内，不要使用 Markdown。\","
            + "\"maxTokens\":300,\"temperature\":0.6},"
            + "\"tts\":{\"engine\":\"system\",\"endpoint\":\"\",\"apiKey\":\"\",\"model\":\"tts-1\","
            + "\"voice\":\"alloy\",\"speed\":1.0,\"rate\":0.5},"
            + "\"weather\":{\"city\":\"北京\",\"lat\":39.9042,\"lon\":116.4074,\"refreshMin\":30,\"unit\":\"c\"},"
            + "\"ui\":{\"subtitles\":true,\"captionLines\":3,\"clock24h\":true,\"brightness\":0.85,"
            + "\"nightDim\":true,\"screenOffMin\":0,\"clockStyle\":\"hero\"},"
            + "\"album\":{\"enabled\":true,\"folder\":\"\",\"intervalSec\":20,\"shuffle\":true,"
            + "\"kenBurns\":true,\"dim\":0.35},"
            + "\"music\":{\"base\":\"\",\"searchPath\":\"/search?keyword={keyword}&page=1&limit={limit}\","
            + "\"urlPath\":\"/url?id={id}\",\"directUrl\":\"\",\"timeoutMs\":15000,\"limit\":8},"
            + "\"skills\":{\"enabled\":true,\"announceTrack\":true},"
            + "\"xiaozhi\":{\"enabled\":true,\"otaUrl\":\"https://api.tenclass.net/xiaozhi/ota/\","
            + "\"wsUrl\":\"\",\"token\":\"\",\"deviceMac\":\"\",\"clientId\":\"\","
            + "\"mode\":\"auto\",\"asrMode\":\"cloud\"}"
            + "}";

    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static JSONObject cache;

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
        cache = base;
        return cache;
    }

    public static String configJson(Context c) {
        return config(c).toString();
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

    public static JSONArray words(Context c) {
        JSONObject w = config(c).optJSONObject("wake");
        return w == null ? new JSONArray() : w.optJSONArray("words");
    }
}
