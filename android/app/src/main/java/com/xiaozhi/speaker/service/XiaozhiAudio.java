package com.xiaozhi.speaker.service;

import android.content.Context;
import android.content.Intent;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Process;
import android.os.SystemClock;

import com.xiaozhi.speaker.core.CoreBridge;
import com.xiaozhi.speaker.util.Logs;

import org.json.JSONObject;

/**
 * 小智音频通路：下行把 Rust 队列里的 Opus 包解码成 PCM 写 AudioTrack，上行把麦克风 PCM 编成 Opus 交给核心。
 *
 * <p>线程模型：一条 {@code xz-xz-audio} 线程只做「取包 → 解码 → write」，空闲 15 ms 轮询；
 * 上行编码跑在采集线程里（{@link #feedMic} 由 {@link AudioInput} 调用），攒满 960 采样才编一包。
 * 全类只有 {@link #lock}（下行）/ {@link #micLock}（上行）两把锁，互不嵌套。
 */
public final class XiaozhiAudio {

    private static final String TAG = "XZXzAudio";

    /** 单个 Opus 包最大字节数（60 ms 语音远小于此）。 */
    private static final int PKT_MAX = 1500;
    /** 上行包字节缓冲（32 kbps / 60 ms ≈ 240 字节，留足余量）。 */
    private static final int UP_PKT_MAX = 640;

    /** 当前实例（设置页读统计用；服务销毁后为 null）。 */
    private static volatile XiaozhiAudio active;

    private final Context app;
    private final OpusCodec codec = new OpusCodec();

    /** 下行音频排空回调（收到流结束且 AudioTrack 播完所有缓冲包后触发一次）。 */
    public interface OnDrained {
        void onDrained();
    }

    /** 首次真正写出 PCM 到 AudioTrack 时回调（用于对齐回声门启动时机）。 */
    public interface OnFirstAudio {
        void onFirstAudio();
    }

    // ---- 下行 ----
    private final Object lock = new Object();
    private final byte[] pkt = new byte[PKT_MAX];
    private final short[] pcmOut = new short[OpusCodec.DOWN_MAX];
    private AudioTrack track;
    private int trackRate;
    private volatile boolean playing;
    private volatile boolean streamEnded;
    private volatile boolean wroteAny;
    /** 本次播放从 startPlayback 起已写入的采样帧数与 head 基准，用于精确判断“真的播完”。 */
    private long framesWritten;
    private long playbackBaseFrames;
    private volatile OnDrained onDrained;
    private volatile OnFirstAudio onFirstAudio;
    private Thread thread;
    private volatile boolean run;
    /** 播放线程的唤醒监视器：没在播时报 0 唤醒，开播/退出时 notify 叫醒它。 */
    private final Object wake = new Object();

    // ---- 上行 ----
    private final Object micLock = new Object();
    private final short[] micAcc = new short[OpusCodec.UP_FRAME];
    private final byte[] upPkt = new byte[UP_PKT_MAX];
    private int micFill;
    private volatile boolean uplink;

    private volatile int downPackets;
    private volatile int downDropped;
    private volatile int upPackets;
    private volatile boolean reported;

    /** @param c 任意 Context（只用来发一条错误广播）。 */
    public XiaozhiAudio(Context c) {
        this.app = c == null ? null : c.getApplicationContext();
        active = this;
    }

    /** 当前活着的实例（服务未运行时为 null）。 */
    public static XiaozhiAudio activeInstance() {
        return active;
    }

    /** 下行成功写出的包数（设置页显示）。 */
    public int downPackets() {
        return downPackets;
    }

    /** 上行成功推给核心的包数（设置页显示）。 */
    public int upPackets() {
        return upPackets;
    }

    /** 解码/编码累计失败次数。 */
    public int codecFailures() {
        return codec.failures();
    }

    /** 上行开关（Rust 的 {@code xiaozhi_uplink}）；关闭时清空半截缓冲。 */
    public void setUplink(boolean on) {
        uplink = on;
        if (!on) {
            synchronized (micLock) {
                micFill = 0;
            }
        }
    }

    /** 设置下行 Opus 全部排空并播放完毕的回调。 */
    public void setOnDrained(OnDrained cb) {
        this.onDrained = cb;
    }

    /** 设置首次真实写入 AudioTrack 的回调。 */
    public void setOnFirstAudio(OnFirstAudio cb) {
        this.onFirstAudio = cb;
    }

    /** 通知下行流已结束：不立刻截断 AudioTrack，等队列和硬件缓冲播完再回调 {@link OnDrained}。 */
    public void markStreamEnd() {
        boolean drainNow = false;
        synchronized (lock) {
            if (!playing) {
                streamEnded = false;
                drainNow = true;
            } else {
                streamEnded = true;
            }
        }
        synchronized (wake) {
            wake.notifyAll();
        }
        if (drainNow) {
            notifyDrained();
        }
    }

    private void notifyDrained() {
        OnDrained cb = onDrained;
        if (cb != null) {
            cb.onDrained();
        }
    }

    /** 下行采样率变化（{@code xiaozhi_hello.sample_rate}），下次开播生效。 */
    public void setDownRate(int sampleRate) {
        if (sampleRate >= 8000 && sampleRate <= 48000) {
            codec.setDownRate(sampleRate);
        }
    }

    /**
     * 开始一次 Opus 下行播放：按事件采样率建/复用 AudioTrack，并拉起播放线程。
     *
     * @param sampleRate {@code speak_start.sample_rate}，非法时回落 24 kHz
     * @return AudioTrack 是否可用（false 时调用方应当立刻收口）
     */
    public boolean startPlayback(int sampleRate) {
        synchronized (lock) {
            if (!openTrack(sampleRate)) {
                noteCodecFailure();
                return false;
            }
            codec.setDownRate(trackRate);
            streamEnded = false;
            wroteAny = false;
            framesWritten = 0;
            playing = true;
            try {
                track.play();
                playbackBaseFrames = track.getPlaybackHeadPosition() & 0xffffffffL;
            } catch (Throwable t) {
                // 上一次 flush 后 track 状态异常 / 被系统回收
                Logs.w(TAG, "track.play failed", t);
                playing = false;
                return false;
            }
            ensureThreadLocked();
            synchronized (wake) {
                wake.notifyAll();
            }
            return true;
        }
    }

    /** 结束本次播放（{@code speak_end} / 打断）：暂停并丢弃残余数据。 */
    public void stopPlayback() {
        synchronized (lock) {
            playing = false;
            streamEnded = false;
            wroteAny = false;
            AudioTrack t = track;
            if (t == null) {
                return;
            }
            try {
                t.pause();
            } catch (Throwable ignored) {
                // 未 play 过的实例 pause 会抛 IllegalStateException
            }
            try {
                t.flush();
            } catch (Throwable ignored) {
                // 同上
            }
        }
    }

    /**
     * 喂一帧麦克风 PCM（采集线程调用，320 采样）。
     *
     * <p>上行关闭时立刻返回；攒满 960 采样（60 ms）才编码一次，不满的留在缓冲里等下一帧。
     */
    public void feedMic(short[] pcm, int len) {
        if (!uplink || pcm == null || len <= 0) {
            return;
        }
        synchronized (micLock) {
            int off = 0;
            while (off < len) {
                if (!uplink) {
                    micFill = 0;
                    return;
                }
                int room = OpusCodec.UP_FRAME - micFill;
                int take = Math.min(room, len - off);
                System.arraycopy(pcm, off, micAcc, micFill, take);
                micFill += take;
                off += take;
                if (micFill < OpusCodec.UP_FRAME) {
                    break;
                }
                micFill = 0;
                int n = codec.encode(micAcc, 0, OpusCodec.UP_FRAME, upPkt);
                if (n > 0) {
                    CoreBridge.pushMicOpus(upPkt, n);
                    upPackets++;
                } else {
                    noteCodecFailure();
                }
            }
        }
    }

    /** 释放播放线程、AudioTrack 与编解码器（服务 onDestroy 调用，之后不可再用）。 */
    public void release() {
        uplink = false;
        run = false;
        synchronized (wake) {
            wake.notifyAll();
        }
        synchronized (micLock) {
            micFill = 0;
        }
        Thread t;
        synchronized (lock) {
            playing = false;
            t = thread;
            thread = null;
        }
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try {
                t.join(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (lock) {
            releaseTrackLocked();
        }
        codec.release();
        if (active == this) {
            active = null;
        }
    }

    // ---- 播放线程 ----

    private void ensureThreadLocked() {
        if (thread != null) {
            return;
        }
        run = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "xz-xz-audio");
        t.setDaemon(true);
        thread = t;
        t.start();
    }

    private void loop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        } catch (Throwable ignored) {
            // 少数 ROM 限制 setpriority，失败只影响调度及时性
        }
        while (run) {
            if (!playing) {
                // 没有播报就进入等待：常驻服务里不能靠 15 ms 空转耗电
                synchronized (wake) {
                    if (run && !playing) {
                        try {
                            wake.wait(1000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
                continue;
            }
            int n;
            try {
                n = CoreBridge.ttsOpusNext(pkt);
            } catch (Throwable t) {
                n = 0;
            }
            if (n <= 0) {
                if (streamEnded) {
                    if (wroteAny) {
                        // 按 AudioTrack 实际播放头排空，不能用固定 220ms：32KB 缓冲约 680ms，
                        // 固定等待会在 TTS 还没播完时回调 OnDrained，导致音乐提前开播打断尾音。
                        waitPlaybackDrained();
                    }
                    boolean fire = false;
                    synchronized (lock) {
                        if (playing && streamEnded) {
                            playing = false;
                            streamEnded = false;
                            wroteAny = false;
                            fire = true;
                        }
                    }
                    if (fire) {
                        notifyDrained();
                    }
                    continue;
                }
                sleepQuiet(15);
                continue;
            }
            int samples = codec.decode(pkt, 0, n, pcmOut);
            if (samples <= 0) {
                downDropped++;
                noteCodecFailure();
                continue;
            }
            boolean fireFirst = false;
            AudioTrack t;
            synchronized (lock) {
                t = track;
                if (!playing || t == null) {
                    continue;
                }
            }
            // 阻塞 write 不持有 lock：主线程 stopPlayback() 只需暂停/清空缓冲就能立刻打断它，
            // 不能反过来等 write 释放锁（缓冲满时最多卡满一整个 32KB 缓冲，低端机更久）。
            try {
                int written = t.write(pcmOut, 0, samples);
                synchronized (lock) {
                    if (!playing || t != track) {
                        continue;
                    }
                    if (written > 0) {
                        framesWritten += written;
                    }
                    if (!wroteAny) {
                        wroteAny = true;
                        fireFirst = true;
                    }
                }
            } catch (Throwable e) {
                synchronized (lock) {
                    if (t == track) {
                        playing = false;
                    }
                }
                Logs.w(TAG, "track.write failed", e);
                break;
            }
            if (fireFirst) {
                OnFirstAudio cb = onFirstAudio;
                if (cb != null) {
                    cb.onFirstAudio();
                }
            }
            downPackets++;
        }
        synchronized (lock) {
            if (thread == Thread.currentThread()) {
                thread = null;
            }
        }
    }

    /** 等 AudioTrack 把已写入的最后一段真正播放完（最多 1.2s 防呆）。 */
    private void waitPlaybackDrained() {
        final long deadline = SystemClock.elapsedRealtime() + 1200L;
        while (playing && run && SystemClock.elapsedRealtime() < deadline) {
            AudioTrack t = track;
            if (t == null) {
                return;
            }
            long head;
            try {
                head = t.getPlaybackHeadPosition() & 0xffffffffL;
            } catch (Throwable ignored) {
                break;
            }
            long played = head - playbackBaseFrames;
            if (played < 0) {
                played += (1L << 32);
            }
            if (played >= framesWritten) {
                return;
            }
            sleepQuiet(20);
        }
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- AudioTrack ----

    private boolean openTrack(int sampleRate) {
        int want = sampleRate > 0 ? sampleRate : OpusCodec.DOWN_RATE;
        if (track != null && trackRate == want) {
            return true;
        }
        releaseTrackLocked();
        // 极少数设备不支持目标采样率直接输出：依次退 24k / 16k（解码器跟着换，音调才不会跑）
        int[] cands = new int[]{want, OpusCodec.DOWN_RATE, 16000};
        for (int i = 0; i < cands.length; i++) {
            int sr = cands[i];
            if (sr <= 0) {
                continue;
            }
            if (buildTrack(sr)) {
                return true;
            }
        }
        return false;
    }

    private boolean buildTrack(int sr) {
        int min = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) {
            return false;
        }
        // 低端机在 WebView/壁纸并发时会有几百毫秒调度抖动：把输出缓冲从 8KB 扩到 32KB
        // （24k/16bit 约 680ms），吸收 TTS 首包抖动，避免开头 underrun 破音/卡顿。
        int bytes = Math.max(min * 4, 32768);
        try {
            AudioTrack t = new AudioTrack(AudioManager.STREAM_MUSIC, sr, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, bytes, AudioTrack.MODE_STREAM);
            if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                try {
                    t.release();
                } catch (Throwable ignored) {
                    // 未初始化实例 release 一般安全
                }
                return false;
            }
            track = t;
            trackRate = sr;
            return true;
        } catch (Throwable t) {
            // AudioTrack 数量耗尽 / 参数不被 HAL 支持
            Logs.w(TAG, "new AudioTrack(" + sr + ") failed", t);
            return false;
        }
    }

    private void releaseTrackLocked() {
        AudioTrack t = track;
        track = null;
        trackRate = 0;
        if (t == null) {
            return;
        }
        try {
            t.pause();
        } catch (Throwable ignored) {
            // 忽略
        }
        try {
            t.flush();
        } catch (Throwable ignored) {
            // 忽略
        }
        try {
            t.release();
        } catch (Throwable ignored) {
            // 忽略
        }
    }

    // ---- 上报 ----

    /** 编解码第一次失败时广播一条 error（只报一次，避免刷屏）。 */
    private void noteCodecFailure() {
        if (reported) {
            return;
        }
        int f = codec.failures();
        if (f <= 0) {
            return;
        }
        reported = true;
        Logs.w(TAG, "opus codec failed " + f + " time(s), keep running");
        if (app == null) {
            return;
        }
        try {
            JSONObject j = new JSONObject();
            j.put("type", "error");
            j.put("code", "opus");
            j.put("msg", "Opus 编解码异常（已跳过坏包继续运行）");
            Intent i = new Intent(SpeakerService.ACTION_EVENT).setPackage(app.getPackageName());
            i.putExtra("type", "error");
            i.putExtra("json", j.toString());
            app.sendBroadcast(i);
        } catch (Throwable ignored) {
            // 广播被系统限制（后台队列满）时放弃，日志里已经有记录
        }
    }
}
