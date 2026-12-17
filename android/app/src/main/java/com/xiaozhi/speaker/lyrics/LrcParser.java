package com.xiaozhi.speaker.lyrics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 纯 Java 的 LRC 歌词解析器。
 *
 * <p>支持：
 * <ul>
 *   <li>一行多个时间戳（{@code [00:12.00][00:15.00]歌词}）与 {@code mm:ss.xx} / {@code mm:ss:xx} /
 *       {@code hh:mm:ss.xxx} 写法；</li>
 *   <li>{@code [offset:500]} 全局偏移（正数表示歌词整体延后）；</li>
 *   <li>增强型 LRC 的逐字时间标签（{@code <00:12.34>}）会被去掉；</li>
 *   <li>忽略作词/作曲等元数据与空行，同一时间戳的多行合并。</li>
 * </ul>
 *
 * <p>没有时间戳的纯文本不当作可同步歌词返回，避免把歌曲介绍或整段文本误当成歌词。
 */
public final class LrcParser {

    /** LRC 时间标签（必须是行首连续的标签，正文中的方括号不会被误识别）。 */
    private static final Pattern TIME_TAG = Pattern.compile(
            "\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?\\]");
    private static final Pattern OFFSET_TAG = Pattern.compile(
            "\\[offset\\s*:\\s*([+-]?\\d+)\\s*\\]", Pattern.CASE_INSENSITIVE);
    private static final Pattern ENHANCED_TAG = Pattern.compile("<\\d{1,3}:\\d{1,2}(?:[.:]\\d{1,3})?>");
    private static final int MAX_LINES = 2000;

    private LrcParser() {
    }

    /**
     * 解析 LRC 文本。无法识别出任何带时间戳的歌词行时返回空列表。
     */
    public static List<LrcLine> parse(String raw) {
        if (raw == null || raw.length() == 0) {
            return Collections.emptyList();
        }
        String text = raw;
        if (text.charAt(0) == '\ufeff') {
            text = text.substring(1);
        }
        text = text.replace("\r\n", "\n").replace('\r', '\n');

        int offsetMs = 0;
        Matcher om = OFFSET_TAG.matcher(text);
        while (om.find()) {
            try {
                // 多个 offset 标签时以最后一个为准，和主流播放器一致
                offsetMs = Integer.parseInt(om.group(1));
            } catch (NumberFormatException ignored) {
                // 非法数字忽略
            }
        }

        List<TimedText> timed = new ArrayList<TimedText>();
        int order = 0;
        String[] rows = text.split("\n", -1);
        for (String row : rows) {
            String line = row == null ? "" : row.trim();
            if (line.length() == 0) {
                continue;
            }
            Matcher m = TIME_TAG.matcher(line);
            List<Integer> times = new ArrayList<Integer>();
            int cursor = 0;
            while (m.find()) {
                String between = line.substring(cursor, m.start());
                if (between.trim().length() > 0) {
                    break;
                }
                int minutes = parseInt(m.group(1));
                int seconds = parseInt(m.group(2));
                String frac = m.group(3);
                int millis = 0;
                if (frac != null && frac.length() > 0) {
                    if (frac.length() == 1) {
                        millis = parseInt(frac) * 100;
                    } else if (frac.length() == 2) {
                        millis = parseInt(frac) * 10;
                    } else {
                        millis = parseInt(frac.substring(0, 3));
                    }
                }
                times.add(minutes * 60000 + seconds * 1000 + millis);
                cursor = m.end();
            }
            if (times.isEmpty()) {
                continue;
            }
            String content = ENHANCED_TAG.matcher(line.substring(cursor)).replaceAll("").trim();
            if (content.length() == 0) {
                continue;
            }
            for (int t : times) {
                timed.add(new TimedText(Math.max(0, t + offsetMs), content, order++));
                if (timed.size() >= MAX_LINES) {
                    break;
                }
            }
            if (timed.size() >= MAX_LINES) {
                break;
            }
        }
        if (timed.isEmpty()) {
            return Collections.emptyList();
        }

        Collections.sort(timed, new Comparator<TimedText>() {
            @Override
            public int compare(TimedText a, TimedText b) {
                if (a.timeMs != b.timeMs) {
                    return a.timeMs < b.timeMs ? -1 : 1;
                }
                return a.order < b.order ? -1 : (a.order == b.order ? 0 : 1);
            }
        });

        List<LrcLine> out = new ArrayList<LrcLine>();
        for (TimedText t : timed) {
            if (!out.isEmpty() && out.get(out.size() - 1).timeMs == t.timeMs) {
                LrcLine prev = out.get(out.size() - 1);
                if (!prev.text.contains(t.text)) {
                    out.set(out.size() - 1, new LrcLine(prev.timeMs, prev.text + " / " + t.text));
                }
            } else {
                out.add(new LrcLine(t.timeMs, t.text));
            }
        }
        return out;
    }

    /**
     * 返回 {@code positionMs} 时应高亮的歌词下标。
     *
     * <p>空歌词返回 -1；第一句开始之前返回 0（把它当作即将唱到的当前句展示）。
     */
    public static int indexAt(List<LrcLine> lines, int positionMs) {
        if (lines == null || lines.isEmpty()) {
            return -1;
        }
        int lo = 0;
        int hi = lines.size() - 1;
        int ans = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (lines.get(mid).timeMs <= positionMs) {
                ans = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return ans < 0 ? 0 : ans;
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static final class TimedText {
        final int timeMs;
        final String text;
        final int order;

        TimedText(int timeMs, String text, int order) {
            this.timeMs = timeMs;
            this.text = text;
            this.order = order;
        }
    }
}
