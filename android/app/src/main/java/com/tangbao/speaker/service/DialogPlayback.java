package com.tangbao.speaker.service;

/** 仅对进入对话时的播放器生效。音乐只调本播放器音量，绘本暂停以免漏听。 */
final class DialogPlayback {
    private Integer ducked;
    private Integer pausedBook;

    synchronized void begin(int generation, boolean book) {
        if (book) pausedBook = generation;
        else ducked = generation;
    }

    synchronized float gain(int generation) {
        return ducked != null && ducked == generation ? 0.15f : 1f;
    }

    synchronized void manualControl() {
        pausedBook = null;
    }

    synchronized boolean finish(int generation, boolean stillPaused) {
        boolean resume = stillPaused && pausedBook != null && pausedBook == generation;
        pausedBook = null;
        ducked = null;
        return resume;
    }
}
