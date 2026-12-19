package com.xiaozhi.speaker.service;

import net.sourceforge.pinyin4j.PinyinHelper;
import net.sourceforge.pinyin4j.format.HanyuPinyinCaseType;
import net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat;
import net.sourceforge.pinyin4j.format.HanyuPinyinToneType;
import net.sourceforge.pinyin4j.format.HanyuPinyinVCharType;

import java.util.ArrayList;
import java.util.List;

/**
 * 中文自定义唤醒词 → sherpa-onnx KWS 音素序列。
 *
 * <p>KWS 模型只吃「声母 + 带调韵母」token（例如 {@code x iǎo zh ì @小智}），
 * 这里用 pinyin4j 把用户输入的中文转成同样的音素行，让设置页/Web 后台可以直接填中文。
 * 纯 Java、无 Android 依赖，JVM 单测见 {@code WakePinyinTest}。
 */
public final class WakePinyin {

    private static final HanyuPinyinOutputFormat FORMAT = new HanyuPinyinOutputFormat();
    private static final String VOWELS = "aeiouü";
    private static final String[] TONED = {
            "āēīōūǖ", // 1 声
            "áéíóúǘ", // 2 声
            "ǎěǐǒǔǚ", // 3 声
            "àèìòùǜ", // 4 声
    };
    private static final String INITIALS = "bpmfdtnlgkhjqxrzcsyw";

    static {
        FORMAT.setCaseType(HanyuPinyinCaseType.LOWERCASE);
        FORMAT.setToneType(HanyuPinyinToneType.WITH_TONE_NUMBER);
        FORMAT.setVCharType(HanyuPinyinVCharType.WITH_U_UNICODE);
    }

    private WakePinyin() {
    }

    /**
     * 中文词 → 音素行（含 {@code @显示名}）。非法/不支持的字返回 null。
     * 例如「小智」→ {@code x iǎo zh ì @小智}。
     */
    public static String toLine(String word) {
        String clean = normalize(word);
        String phon = toPhonemes(clean);
        if (phon == null) {
            return null;
        }
        return phon + " @" + clean;
    }

    /** 中文词 → 空格分隔的音素（不含 @显示名）。 */
    public static String toPhonemes(String word) {
        String clean = normalize(word);
        if (clean.length() < 2) {
            return null;
        }
        List<String> tokens = new ArrayList<String>();
        for (int i = 0; i < clean.length(); i++) {
            char ch = clean.charAt(i);
            String[] arr;
            try {
                arr = PinyinHelper.toHanyuPinyinStringArray(ch, FORMAT);
            } catch (Throwable t) {
                return null;
            }
            if (arr == null || arr.length == 0) {
                return null;
            }
            String py = arr[0];
            if (py == null || py.length() < 2) {
                return null;
            }
            int last = py.length() - 1;
            char toneCh = py.charAt(last);
            if (toneCh < '0' || toneCh > '5') {
                return null;
            }
            int tone = toneCh - '0';
            String base = py.substring(0, last);
            int il = initialLen(base);
            String initial = il > 0 ? base.substring(0, il) : "";
            String fin = base.substring(il);
            if (fin.length() == 0) {
                return null;
            }
            String marked = applyTone(fin, tone);
            if (marked == null) {
                return null;
            }
            if (initial.length() > 0) {
                tokens.add(initial);
            }
            tokens.add(marked);
        }
        if (tokens.size() < 2) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (String t : tokens) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(t);
        }
        return sb.toString();
    }

    /** 是否只包含中文（允许中文之间的空格）。最少 2 个字，避免单字误唤醒。 */
    public static boolean isChineseWord(String word) {
        String clean = normalize(word);
        if (clean.length() < 2) {
            return false;
        }
        for (int i = 0; i < clean.length(); i++) {
            if (!isHan(clean.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    public static boolean isHan(char ch) {
        Character.UnicodeBlock b = Character.UnicodeBlock.of(ch);
        return b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
                || b == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS;
    }

    private static String normalize(String word) {
        if (word == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < word.length(); i++) {
            char ch = word.charAt(i);
            if (!Character.isWhitespace(ch)) {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static int initialLen(String base) {
        if (base.length() >= 2) {
            String two = base.substring(0, 2);
            if ("zh".equals(two) || "ch".equals(two) || "sh".equals(two)) {
                return 2;
            }
        }
        if (base.length() >= 1 && INITIALS.indexOf(base.charAt(0)) >= 0) {
            return 1;
        }
        return 0;
    }

    private static String applyTone(String fin, int tone) {
        if (tone < 1 || tone > 4) {
            return fin;
        }
        int idx = markIndex(fin);
        if (idx < 0) {
            return fin;
        }
        int vowel = VOWELS.indexOf(fin.charAt(idx));
        if (vowel < 0) {
            return fin;
        }
        char marked = TONED[tone - 1].charAt(vowel);
        StringBuilder sb = new StringBuilder(fin);
        sb.setCharAt(idx, marked);
        return sb.toString();
    }

    /** 标调位置：有 a/o/e 标 a/o/e，否则标最后一个 i/u/ü（iu→u、ui→i）。 */
    private static int markIndex(String fin) {
        int i = fin.indexOf('a');
        if (i >= 0) {
            return i;
        }
        i = fin.indexOf('o');
        if (i >= 0) {
            return i;
        }
        i = fin.indexOf('e');
        if (i >= 0) {
            return i;
        }
        for (int j = fin.length() - 1; j >= 0; j--) {
            char c = fin.charAt(j);
            if (c == 'i' || c == 'u' || c == 'ü') {
                return j;
            }
        }
        return -1;
    }
}
