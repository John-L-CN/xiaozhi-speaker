package com.xiaozhi.speaker.service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 离线唤醒词 → sherpa-onnx KWS 的 keywords.txt 文案。
 *
 * <p><b>为什么不需要录音</b>：KWS 模型吃的是「声母 + 带调韵母」的音素序列
 * （例如 {@code x iǎo zh ì @小智小智}），不是人声模板。内置几个常用唤醒词的音素表，
 * 用户勾一下就能用；自定义词按同一格式写拼音即可。
 *
 * <p><b>为什么必须校验</b>：sherpa-onnx 的 C++ 层遇到未知 token 或空行语法错会直接
 * {@code exit(-1)}（进程级退出），所以每条候选行都要对着 tokens.txt 严格校验，
 * 再兜底回退到默认唤醒词。
 *
 * <p>纯 Java、不依赖 Android，方便 JVM 单测（见 {@code test/…/WakeWordsTest.java}）。
 */
public final class WakeWords {

    public static final String DEFAULT_WAKE_WORDS = "糖包糖包,你好糖包,糖包你好";
    public static final String[] BUILTIN_WORDS = {"糖包糖包", "你好糖包", "糖包你好"};
    public static final int DEFAULT_THRESHOLD_PERCENT = 15;
    public static final int MIN_THRESHOLD_PERCENT = 5;
    public static final int MAX_THRESHOLD_PERCENT = 60;

    /**
     * 端侧唤醒门限（写进 keywords.txt 的 {@code #}，0~1，越小越容易被叫醒）。
     *
     * <p>0 表示「不写 #，交给全局 keywordsThreshold」——UI 上等于「自动，跟随灵敏度」。
     * 默认 0.15 比旧的自动值（灵敏度 0.62 → 19%）更低，远场/正常音量更容易命中。
     */
    public static final float DEFAULT_KWS_THRESHOLD = 0.15f;
    public static final float MIN_KWS_THRESHOLD = 0.05f;
    public static final float MAX_KWS_THRESHOLD = 0.60f;

    /** 端侧关键词加权（写进 keywords.txt 的 {@code :} boosting score，越大越容易被叫醒）。 */
    public static final float DEFAULT_KWS_BOOST = 2.5f;
    public static final float MIN_KWS_BOOST = 1.0f;
    public static final float MAX_KWS_BOOST = 4.0f;

    /**
     * 统一唤醒灵敏度档位：用户唯一可见的唤醒灵敏度旋钮。
     *
     * <p>一个档位同时决定灵敏度与 sherpa 门限，档位表必须与 Rust
     * {@code config.rs} 的 {@code WAKE_LEVEL_*} 常量保持一致：
     * <ul>
     *   <li>conservative：灵敏度 0.30，KWS 门限 0.20（DTW 阈值 0.674）</li>
     *   <li>standard：灵敏度 0.62，KWS 门限 0.15（DTW 阈值 0.604）</li>
     *   <li>sensitive：灵敏度 0.85，KWS 门限 0.12（DTW 阈值 0.553）</li>
     * </ul>
     */
    public static final String LEVEL_CONSERVATIVE = "conservative";
    public static final String LEVEL_STANDARD = "standard";
    public static final String LEVEL_SENSITIVE = "sensitive";
    /** 旧配置没有档位字段时，按灵敏度回显最接近的档位。 */
    public static final float STANDARD_SENSITIVITY = 0.62f;

    private WakeWords() {
    }

    /** 关键词文案 + 真正生效的唤醒词 + 被跳过的原因（展示到设置页/日志）。 */
    public static final class Built {
        public final String keywordsText;
        public final List<String> labels;
        public final List<String> warnings;

        Built(String keywordsText, List<String> labels, List<String> warnings) {
            this.keywordsText = keywordsText;
            this.labels = labels;
            this.warnings = warnings;
        }
    }

    /** 糖包音箱内置唤醒词的音素表（保留完整带韵母发音，抑制过短音素误唤醒）。 */
    private static final String[][] PRESETS = {
            {"糖包糖包", "t áng b āo t áng b āo @糖包糖包"},
            {"你好糖包", "n ǐ h ǎo t áng b āo @你好糖包"},
            {"糖包你好", "t áng b āo n ǐ h ǎo @糖包你好"},
    };

    /** 旧版小智音箱内置词：不再展示在 UI，但老用户已有配置仍能正常解析。 */
    private static final String[][] LEGACY_PRESETS = {
            {"小智小智", "x iǎo zh ì x iǎo zh ì @小智小智\n"
                    + "x iǎo z ì x iǎo z ì @小智小智"},
            {"小智同学", "x iǎo zh ì t óng x ué @小智同学\n"
                    + "x iǎo z ì t óng x ué @小智同学"},
            {"你好小智", "n ǐ h ǎo x iǎo zh ì @你好小智\n"
                    + "n ǐ h ǎo x iǎo z ì @你好小智"},
            {"小智你好", "x iǎo zh ì n ǐ h ǎo @小智你好\n"
                    + "x iǎo z ì n ǐ h ǎo @小智你好"},
    };

    public static int clampThreshold(int percent) {
        return Math.max(MIN_THRESHOLD_PERCENT, Math.min(MAX_THRESHOLD_PERCENT, percent));
    }

    /** 端侧门限钳制；0（或负）表示「自动」，原样保留。 */
    public static float clampKwsThreshold(float t) {
        if (!(t > 0.001f)) {
            return 0f;
        }
        return Math.max(MIN_KWS_THRESHOLD, Math.min(MAX_KWS_THRESHOLD, t));
    }

    public static float clampKwsBoost(float b) {
        if (!(b > 0.001f)) {
            return DEFAULT_KWS_BOOST;
        }
        return Math.max(MIN_KWS_BOOST, Math.min(MAX_KWS_BOOST, b));
    }

    /** 端侧门限 → 人话（0 = 自动）。 */
    public static String kwsThresholdText(float t) {
        if (!(t > 0.001f)) {
            return "自动";
        }
        return String.format(Locale.US, "%.0f%%", clampKwsThreshold(t) * 100f);
    }

    /**
     * 给一行关键词补上 sherpa 的 {@code :加权} 与 {@code #门限}（用户自己写了就不覆盖）。
     *
     * <p>keywords.txt 每行格式：{@code 音素… :boosting #threshold @显示名}。
     * boosting 越大、threshold 越小 → 越容易被叫醒；两者都缺省时走全局 keywordsScore /
     * keywordsThreshold（旧行为）。
     */
    static String tune(String line, float threshold, float boost) {
        String s = line == null ? "" : line.trim();
        if (s.length() == 0) {
            return s;
        }
        boolean hasScore = false;
        boolean hasThr = false;
        String[] parts = s.split("\\s+");
        for (String part : parts) {
            if (part.startsWith(":")) {
                hasScore = true;
            } else if (part.startsWith("#")) {
                hasThr = true;
            }
        }
        StringBuilder extra = new StringBuilder();
        if (!hasScore) {
            extra.append(String.format(Locale.US, " :%.2f", clampKwsBoost(boost)));
        }
        float thr = clampKwsThreshold(threshold);
        if (!hasThr && thr > 0f) {
            extra.append(String.format(Locale.US, " #%.3f", thr));
        }
        if (extra.length() == 0) {
            return s;
        }
        int at = s.indexOf('@');
        if (at >= 0) {
            return s.substring(0, at).trim() + extra + " " + s.substring(at);
        }
        return s + extra;
    }

    /**
     * 灵敏度 0..1 → 命中门限百分比。
     *
     * <p>0.5（默认）= 25%（与参考项目一致）；越大越灵敏（门限越低）。
     */
    public static int thresholdPercent(float sensitivity) {
        float s = Math.max(0f, Math.min(1f, sensitivity));
        return clampThreshold(Math.round(50f - 50f * s));
    }

    // ---------------------------------------------------------------- 统一桥：档位 ↔ 引擎参数

    /** 档位归一化；未知值 / 空串返回 ""（= 旧配置，沿用旧参数映射）。 */
    public static String normalizeLevel(String level) {
        String l = level == null ? "" : level.trim().toLowerCase(Locale.ROOT);
        if (LEVEL_CONSERVATIVE.equals(l) || LEVEL_STANDARD.equals(l) || LEVEL_SENSITIVE.equals(l)) {
            return l;
        }
        return "";
    }

    public static boolean isValidLevel(String level) {
        return normalizeLevel(level).length() > 0;
    }

    /** 档位 → 灵敏度（与 Rust WakeCfg::level_sensitivity 一致）。未知档位回落到标准。 */
    public static float levelSensitivity(String level) {
        String l = normalizeLevel(level);
        if (LEVEL_CONSERVATIVE.equals(l)) {
            return 0.30f;
        }
        if (LEVEL_SENSITIVE.equals(l)) {
            return 0.85f;
        }
        return STANDARD_SENSITIVITY;
    }

    /** 档位 → 端侧 KWS 门限（与 Rust WakeCfg::effective_kws_threshold 一致）。 */
    public static float levelKwsThreshold(String level) {
        String l = normalizeLevel(level);
        if (LEVEL_CONSERVATIVE.equals(l)) {
            return 0.20f;
        }
        if (LEVEL_SENSITIVE.equals(l)) {
            return 0.12f;
        }
        return DEFAULT_KWS_THRESHOLD;
    }

    /**
     * 端侧 KWS 实际生效门限。
     *
     * <p>有档位：只按档位换算；没有档位（旧配置）：沿用旧优先级
     * （手调 {@code wake.kwsThreshold} &gt; 0 直接用，否则按灵敏度换算）。
     */
    public static float effectiveKwsThreshold(String level, float sensitivity, float legacyKwsThreshold) {
        if (isValidLevel(level)) {
            return levelKwsThreshold(level);
        }
        float manual = clampKwsThreshold(legacyKwsThreshold);
        return manual > 0f ? manual : thresholdFloat(sensitivity);
    }

    /** 端侧 KWS 实际生效加权：有档位固定 2.5，旧配置沿用 kwsScore。 */
    public static float effectiveKwsBoost(String level, float legacyBoost) {
        return isValidLevel(level) ? DEFAULT_KWS_BOOST : clampKwsBoost(legacyBoost);
    }

    /** 统一 DTW 兜底阈值（与 Rust Config::wake_threshold 一致）。 */
    public static float effectiveDtwThreshold(String level, float sensitivity) {
        float s = isValidLevel(level) ? levelSensitivity(level)
                : Math.max(0f, Math.min(1f, sensitivity));
        return Math.max(0.35f, Math.min(0.95f, 0.74f - 0.22f * s));
    }

    /** 由旧灵敏度推断最接近的档位（仅用于设置页回显，不改写配置）。 */
    public static String levelOf(float sensitivity) {
        if (sensitivity >= 0.735f) {
            return LEVEL_SENSITIVE;
        }
        if (sensitivity <= 0.46f) {
            return LEVEL_CONSERVATIVE;
        }
        return LEVEL_STANDARD;
    }

    /** 档位 → 一次性写入的 config 补丁（档位 + 派生字段同步落盘，避免旧字段拖后腿）。 */
    public static String patchForLevel(String level) {
        String l = normalizeLevel(level);
        if (l.length() == 0) {
            l = LEVEL_STANDARD;
        }
        float s = levelSensitivity(l);
        float dtw = effectiveDtwThreshold(l, s);
        float kws = levelKwsThreshold(l);
        return String.format(Locale.US,
                "{\"wake\":{\"level\":\"%s\",\"sensitivity\":%.2f,\"threshold\":%.3f,"
                        + "\"kwsThreshold\":%.3f,\"kwsScore\":%.2f}}",
                l, s, dtw, kws, DEFAULT_KWS_BOOST);
    }

    public static float thresholdFloat(float sensitivity) {
        return thresholdPercent(sensitivity) / 100f;
    }

    /** tokens.txt → 合法 token 集合（每行第一段是 token，后面是 id）。 */
    public static Set<String> parseTokenSet(String tokensTxt) {
        Set<String> out = new HashSet<String>(512);
        if (tokensTxt == null || tokensTxt.length() == 0) {
            return out;
        }
        for (String line : tokensTxt.split("\n")) {
            String t = line.trim();
            if (t.length() == 0) {
                continue;
            }
            int sp = -1;
            for (int i = 0; i < t.length(); i++) {
                if (Character.isWhitespace(t.charAt(i))) {
                    sp = i;
                    break;
                }
            }
            String token = sp > 0 ? t.substring(0, sp) : t;
            if (token.length() > 0) {
                out.add(token);
            }
        }
        return out;
    }

    /**
     * 组装 keywords.txt 内容。
     *
     * @param rawInput   逗号/换行/分号分隔的唤醒词（内置名或「拼音 @标签」自定义行）
     * @param validTokens tokens.txt 里的合法 token；null = 不校验
     */
    public static Built build(String rawInput, Set<String> validTokens) {
        return build(rawInput, validTokens, DEFAULT_KWS_THRESHOLD, DEFAULT_KWS_BOOST);
    }

    /**
     * @param threshold sherpa 触发门限（{@code #}，0 = 不写，回落到全局 keywordsThreshold）
     * @param boost     sherpa 关键词加权（{@code :}）
     */
    public static Built build(String rawInput, Set<String> validTokens, float threshold, float boost) {
        final float thr = clampKwsThreshold(threshold);
        final float bst = clampKwsBoost(boost);
        LinkedHashSet<String> lines = new LinkedHashSet<String>();
        LinkedHashSet<String> labels = new LinkedHashSet<String>();
        List<String> warnings = new ArrayList<String>();

        String input = rawInput == null ? "" : rawInput;
        String[] entries = input.split("[,\\n，;；]");
        for (String raw : entries) {
            String entry = raw == null ? "" : raw.trim();
            if (entry.length() == 0) {
                continue;
            }
            String preset = presetLines(normalizeKey(entry));
            if (preset != null) {
                String label = presetLabel(normalizeKey(entry));
                int before = lines.size();
                for (String line : preset.split("\n")) {
                    String why = validateLine(line, validTokens);
                    if (why == null) {
                        lines.add(tune(normalizeLine(line), thr, bst));
                    } else {
                        warnings.add("内置唤醒词「" + label + "」的一行被跳过：" + why);
                    }
                }
                if (lines.size() > before) {
                    labels.add(label);
                } else {
                    warnings.add("内置唤醒词「" + label + "」与当前 tokens.txt 不匹配，已跳过");
                }
                continue;
            }
            if (hasWhitespace(entry)) {
                String why = validateLine(entry, validTokens);
                if (why == null) {
                    String line = normalizeLine(entry);
                    lines.add(tune(line, thr, bst));
                    labels.add(labelOf(line));
                } else {
                    warnings.add("忽略无效唤醒词「" + entry + "」：" + why);
                }
            } else {
                // 用户自定义中文唤醒词：自动转成 KWS 音素行（x iǎo zh ì @小智）
                String autoLine = WakePinyin.toLine(entry);
                if (autoLine != null) {
                    String why = validateLine(autoLine, validTokens);
                    if (why == null) {
                        lines.add(tune(autoLine, thr, bst));
                        labels.add(entry);
                    } else {
                        warnings.add("自定义唤醒词「" + entry + "」无法发音：" + why);
                    }
                } else {
                    warnings.add("唤醒词「" + entry + "」不是内置词，自定义请用中文（2 字以上）"
                            + "或空格分隔拼音：如 x iǎo zh ì @小智");
                }
            }
        }

        if (lines.isEmpty()) {
            for (String[] p : PRESETS) {
                for (String line : p[1].split("\n")) {
                    if (validateLine(line, validTokens) == null) {
                        lines.add(tune(normalizeLine(line), thr, bst));
                    }
                }
                labels.add(p[0]);
            }
            if (input.trim().length() > 0) {
                warnings.add("没有可用的唤醒词，已回退到默认：" + DEFAULT_WAKE_WORDS);
            }
        }

        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            sb.append(line).append('\n');
        }
        return new Built(sb.toString(), new ArrayList<String>(labels), warnings);
    }

    // ---------------------------------------------------------------- 内部

    private static String presetLines(String key) {
        for (String[] p : PRESETS) {
            if (p[0].equals(key)) {
                return p[1];
            }
        }
        for (String[] p : LEGACY_PRESETS) {
            if (p[0].equals(key)) {
                return p[1];
            }
        }
        return null;
    }

    private static String presetLabel(String key) {
        return key;
    }

    private static String normalizeKey(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c) || ",，.。!！?？、:：".indexOf(c) >= 0) {
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static boolean hasWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /** 单行语法校验：@标签、:加权、#阈值 之外都是音素；至少两个音素。 */
    public static String validateLine(String line, Set<String> validTokens) {
        String[] parts = line.trim().split("\\s+");
        int tokenCount = 0;
        for (String part : parts) {
            if (part.length() == 0) {
                continue;
            }
            if (part.startsWith("@")) {
                if (part.length() <= 1) {
                    return "@标签不能为空";
                }
            } else if (part.startsWith(":")) {
                if (!isFloat(part.substring(1))) {
                    return "无效加权分 " + part;
                }
            } else if (part.startsWith("#")) {
                String v = part.substring(1);
                if (!isFloat(v)) {
                    return "无效阈值 " + part;
                }
                float f = Float.parseFloat(v);
                if (f <= 0f || f >= 1f) {
                    return "阈值需在 0~1 之间：" + part;
                }
            } else {
                if (validTokens != null && validTokens.size() > 0 && !validTokens.contains(part)) {
                    return "未知音素「" + part + "」";
                }
                tokenCount++;
            }
        }
        if (tokenCount < 2) {
            return "音素序列过短（至少 2 个）";
        }
        return null;
    }

    private static boolean isFloat(String s) {
        if (s == null || s.length() == 0) {
            return false;
        }
        try {
            Float.parseFloat(s);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String normalizeLine(String line) {
        String[] parts = line.trim().split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p.length() == 0) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(p);
        }
        return sb.toString();
    }

    private static String labelOf(String line) {
        String[] parts = line.trim().split("\\s+");
        for (String p : parts) {
            if (p.startsWith("@") && p.length() > 1) {
                return p.substring(1);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (!p.startsWith(":") && !p.startsWith("#")) {
                sb.append(p);
            }
        }
        return sb.toString();
    }

    /** 逗号分隔的唤醒词 → 首个人话标签（日志/状态显示用）。 */
    public static String firstLabel(String raw) {
        Built b = build(raw, null);
        return b.labels.isEmpty() ? "" : b.labels.get(0);
    }

    public static String percentText(float sensitivity) {
        return String.format(Locale.US, "%d%%", thresholdPercent(sensitivity));
    }
}
