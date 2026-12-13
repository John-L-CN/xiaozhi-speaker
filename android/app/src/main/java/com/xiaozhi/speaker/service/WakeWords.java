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

    public static final String DEFAULT_WAKE_WORDS = "你好小智,小智小智";
    public static final int DEFAULT_THRESHOLD_PERCENT = 25;
    public static final int MIN_THRESHOLD_PERCENT = 10;
    public static final int MAX_THRESHOLD_PERCENT = 50;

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

    /** 内置唤醒词的音素表（含常见吞音/浊化变体，命中率更高）。 */
    private static final String[][] PRESETS = {
            {"你好小智", "n ǐ h ǎo x iǎo zh ì @你好小智\n"
                    + "n ǐ h ǎo x iǎo zh @你好小智\n"
                    + "n ǐ h ǎo x iǎo z ì @你好小智\n"
                    + "n ǐ h ǎo x iǎo z @你好小智"},
            {"小智小智", "x iǎo zh ì x iǎo zh ì @小智小智\n"
                    + "x iǎo zh x iǎo zh @小智小智\n"
                    + "x iǎo z ì x iǎo z ì @小智小智\n"
                    + "x iǎo z x iǎo z @小智小智"},
            {"小智同学", "x iǎo zh ì t óng x ué @小智同学\n"
                    + "x iǎo zh t óng x ué @小智同学\n"
                    + "x iǎo z ì t óng x ué @小智同学"},
            {"你好小咩", "n ǐ h ǎo x iǎo m iē @你好小咩"},
            {"嗨小智", "h āi x iǎo zh ì @嗨小智\nh āi x iǎo z @嗨小智"},
    };

    public static int clampThreshold(int percent) {
        return Math.max(MIN_THRESHOLD_PERCENT, Math.min(MAX_THRESHOLD_PERCENT, percent));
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
                        lines.add(normalizeLine(line));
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
                    lines.add(line);
                    labels.add(labelOf(line));
                } else {
                    warnings.add("忽略无效唤醒词「" + entry + "」：" + why);
                }
            } else {
                warnings.add("唤醒词「" + entry + "」不是内置词，自定义请用空格分隔拼音："
                        + "如 x iǎo zh ì @小智");
            }
        }

        if (lines.isEmpty()) {
            for (String[] p : PRESETS) {
                if (!"你好小智".equals(p[0]) && !"小智小智".equals(p[0])) {
                    continue;
                }
                for (String line : p[1].split("\n")) {
                    if (validateLine(line, validTokens) == null) {
                        lines.add(normalizeLine(line));
                    }
                }
                labels.add(p[0]);
            }
            if (input.trim().length() > 0) {
                warnings.add("没有可用的唤醒词，已回退到默认：你好小智,小智小智");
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
    static String validateLine(String line, Set<String> validTokens) {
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
