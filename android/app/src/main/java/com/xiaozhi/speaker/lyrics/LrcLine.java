package com.xiaozhi.speaker.lyrics;

/**
 * 一行带时间戳的歌词（时间单位为毫秒）。
 *
 * <p>纯 Java 数据对象，供播放器、歌词视图与单元测试共用，不依赖 Android API。
 */
public final class LrcLine {
    public final int timeMs;
    public final String text;

    public LrcLine(int timeMs, String text) {
        this.timeMs = Math.max(0, timeMs);
        this.text = text == null ? "" : text;
    }
}
