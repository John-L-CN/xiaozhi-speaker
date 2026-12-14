package com.xiaozhi.speaker.service;


import com.xiaozhi.speaker.util.Logs;
import io.github.jaredmdobson.concentus.OpusApplication;
import io.github.jaredmdobson.concentus.OpusDecoder;
import io.github.jaredmdobson.concentus.OpusEncoder;

/**
 * Concentus（纯 Java Opus）编解码封装：上行 16 kHz / 60 ms，下行采样率以服务端 hello 为准。
 *
 * <p>两条约束：老设备（4.4 / Dalvik）与异常码流都不允许崩——所有 Concentus 调用都套
 * try/catch，失败只累计 {@link #failures()}；编码器给上行，解码器给下行，两者各自加锁，
 * 因为编码跑在采集线程、解码跑在播放线程，而 {@link #setDownRate(int)} 来自主线程。
 */
public final class OpusCodec {

    private static final String TAG = "XZOpus";

    /** 上行采样率（Rust 侧固定按 16k 收）。 */
    public static final int UP_RATE = 16000;
    /** 上行一包采样数：60 ms = 960。 */
    public static final int UP_FRAME = 960;
    /** 下行一包最多解出多少采样点（24 kHz 下 60 ms=1440，留到 240 ms 给异常长包）。 */
    public static final int DOWN_MAX = 5760;
    /** 下行默认采样率（hello 之前，或事件里没带时）。 */
    public static final int DOWN_RATE = 24000;
    /** 上行目标码率（约 32 kbps，语音够用又不吃流量）。 */
    private static final int UP_BITRATE = 32000;

    private final Object encLock = new Object();
    private final Object decLock = new Object();

    private OpusEncoder enc;
    private OpusDecoder dec;
    private int decRate;
    private volatile int fails;

    /** 建两条编解码通道（失败不抛异常，由 {@link #ready()} 反映）。 */
    public OpusCodec() {
        encoder();
    }

    /** 编码器是否可用（不可用时上行直接跳过）。 */
    public boolean ready() {
        return encoder() != null;
    }

    /** 累计失败次数（编/解码异常各算一次）。 */
    public int failures() {
        return fails;
    }

    /**
     * 把一段 PCM 编成一包 Opus。
     *
     * @param pcm       16 kHz 单声道 short 采样
     * @param pcmOffset 起始下标
     * @param frameSize 采样数（60 ms 传 {@link #UP_FRAME}）
     * @param out       输出缓冲
     * @return 字节数；失败返回 -1
     */
    public int encode(short[] pcm, int pcmOffset, int frameSize, byte[] out) {
        if (pcm == null || out == null || frameSize <= 0) {
            return -1;
        }
        if (pcmOffset < 0 || pcmOffset + frameSize > pcm.length) {
            fail("encode range");
            return -1;
        }
        synchronized (encLock) {
            OpusEncoder e = encoder();
            if (e == null) {
                return -1;
            }
            try {
                return e.encode(pcm, pcmOffset, frameSize, out, 0, out.length);
            } catch (Throwable t) {
                fail("encode: " + t.getClass().getSimpleName());
                return -1;
            }
        }
    }

    /**
     * 把一包 Opus 解成 PCM（输出采样率 = {@link #setDownRate(int)} 设定的值）。
     *
     * @param pkt      Opus 包
     * @param offset   包内起始下标
     * @param len      包长
     * @param pcmOut  输出缓冲，长度至少 {@link #DOWN_MAX}
     * @return 实际解出的采样点数；失败/空包返回 -1 或 0
     */
    public int decode(byte[] pkt, int offset, int len, short[] pcmOut) {
        if (pkt == null || pcmOut == null || len <= 0) {
            return 0;
        }
        if (offset < 0 || offset + len > pkt.length) {
            fail("decode range");
            return -1;
        }
        synchronized (decLock) {
            OpusDecoder d = decoder();
            if (d == null) {
                return -1;
            }
            try {
                // frame_size 传上限，返回值是实际采样点数（Concentus 已按 TOC 自行解析时长）
                return d.decode(pkt, offset, len, pcmOut, 0, DOWN_MAX, false);
            } catch (Throwable t) {
                fail("decode: " + t.getClass().getSimpleName());
                return -1;
            }
        }
    }

    /** 设定下行解码采样率（变了才重建解码器；非法值忽略）。 */
    public void setDownRate(int rate) {
        if (rate < 8000 || rate > 48000) {
            return;
        }
        synchronized (decLock) {
            if (dec != null && decRate == rate) {
                return;
            }
            // 旧解码器没有显式 close，置空交给 GC（Concentus 内部只有数组）
            dec = null;
            decRate = 0;
            try {
                dec = new OpusDecoder(rate, 1);
                decRate = rate;
            } catch (Throwable t) {
                fail("decoder create @" + rate);
            }
        }
    }

    /** 释放编解码器（实例之后不可再用）。 */
    public void release() {
        synchronized (encLock) {
            enc = null;
        }
        synchronized (decLock) {
            dec = null;
            decRate = 0;
        }
    }

    // ---- 内部 ----

    private OpusEncoder encoder() {
        synchronized (encLock) {
            if (enc != null) {
                return enc;
            }
            try {
                OpusEncoder e = new OpusEncoder(UP_RATE, 1, OpusApplication.OPUS_APPLICATION_VOIP);
                e.setBitrate(UP_BITRATE);
                // 老设备 CPU 有限：低复杂度 + VBR，60 ms 帧编码稳定在个位数毫秒
                e.setComplexity(5);
                e.setUseVBR(true);
                enc = e;
            } catch (Throwable t) {
                fail("encoder create: " + t.getClass().getSimpleName());
            }
            return enc;
        }
    }

    private OpusDecoder decoder() {
        // 调用方已持 decLock；这里只保证实例存在
        if (dec != null) {
            return dec;
        }
        try {
            int rate = decRate > 0 ? decRate : DOWN_RATE;
            dec = new OpusDecoder(rate, 1);
            decRate = rate;
        } catch (Throwable t) {
            fail("decoder create: " + t.getClass().getSimpleName());
        }
        return dec;
    }

    private void fail(String what) {
        fails++;
        // 只打日志不打堆栈：码流异常会是高频事件，堆栈会把 logcat 冲爆
        Logs.w(TAG, what + " (total " + fails + ")");
    }
}
