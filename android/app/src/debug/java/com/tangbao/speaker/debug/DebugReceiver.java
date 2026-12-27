package com.tangbao.speaker.debug;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.tangbao.speaker.core.CoreBridge;
import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.service.LocalKws;
import com.tangbao.speaker.service.SpeakerService;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;

/**
 * 仅 debug 包可用的调试入口：从 adb 直接给核心发命令，用于无麦克风环境下的验证。
 *
 * <pre>
 * adb shell am broadcast -a com.tangbao.speaker.DEBUG \
 *     --es cmd '{"cmd":"simulate_text","text":"倒计时十分钟"}'
 * </pre>
 */
public class DebugReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        // 调试用：直接改唤醒词列表（免录音 KWS），改完立刻热重载
        // 调试用：从 adb 打开任意设置页（这些 Activity 不导出）
        String activity = intent.getStringExtra("activity");
        if (activity != null && activity.length() > 0) {
            try {
                Intent i = new Intent(Intent.ACTION_MAIN);
                i.setClassName(context, activity);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                context.startActivity(i);
                Log.i("XZDebug", "started " + activity);
            } catch (Throwable t) {
                Log.w("XZDebug", "start activity failed", t);
            }
            return;
        }
        String words = intent.getStringExtra("words");
        String wordsB64 = intent.getStringExtra("words_b64");
        if (wordsB64 != null && wordsB64.length() > 0) {
            try {
                words = new String(android.util.Base64.decode(wordsB64, android.util.Base64.DEFAULT),
                        "UTF-8");
            } catch (Throwable t) {
                Log.w("XZDebug", "decode words_b64 failed", t);
            }
        }
        if (words != null) {
            setWords(context, words);
            return;
        }
        if (intent.getBooleanExtra("kws_bench", false)) {
            runKwsBench(context, intent);
            return;
        }
        if (intent.getBooleanExtra("removeAdmin", false)) {
            try {
                android.app.admin.DevicePolicyManager dpm = (android.app.admin.DevicePolicyManager)
                        context.getSystemService(Context.DEVICE_POLICY_SERVICE);
                if (dpm != null && dpm.isAdminActive(com.tangbao.speaker.service.DeviceControl.adminComponent(context))) {
                    dpm.removeActiveAdmin(com.tangbao.speaker.service.DeviceControl.adminComponent(context));
                }
                Log.i("XZDebug", "removeAdmin done active="
                        + com.tangbao.speaker.service.DeviceControl.isAdminActive(context));
            } catch (Throwable t) {
                Log.w("XZDebug", "removeAdmin failed", t);
            }
            return;
        }
        // 调试用：把一段 16 kHz 单声道 WAV 当麦克风喂进整条链路（模拟人说话）
        String wav = intent.getStringExtra("wav");
        if (wav != null) {
            java.util.List<String> paths = new java.util.ArrayList<String>();
            paths.add(wav);
            String wav2 = intent.getStringExtra("wav2");
            if (wav2 != null && wav2.length() > 0) {
                paths.add(wav2);
            }
            feedWav(context, paths, intent.getBooleanExtra("nosvc", false),
                    intent.getBooleanExtra("kwspause", false));
            return;
        }
        if (intent.hasExtra("kwspause")) {
            LocalKws.get().setPaused(intent.getBooleanExtra("kwspause", false));
            return;
        }
        // 优先用 base64：adb shell 会把 JSON 里的引号/花括号吃掉，base64 最稳
        String cmd = intent.getStringExtra("b64");
        if (cmd != null && cmd.length() > 0) {
            try {
                cmd = new String(android.util.Base64.decode(cmd, android.util.Base64.DEFAULT), "UTF-8");
            } catch (Throwable t) {
                cmd = null;
            }
        }
        if (cmd == null) {
            cmd = intent.getStringExtra("cmd");
        }
        if (cmd == null) {
            return;
        }
        Log.i("XZDebug", "cmd=" + cmd);
        CoreBridge.get().ensureInit(context);
        // 调试包：命令一律同步打给核心并打印结果（服务未起时也能直接读状态）
        String r = CoreBridge.request(cmd);
        Log.i("XZDebug", "result=" + r);
        if (!CoreBridge.get().isInited() || "{\"ok\":true}".equals(r)) {
            SpeakerService.command(context, cmd);
        }
    }

    /** 仅 debug：受控声源→AudioRecord(指定源/可选 NS)→LocalKws.feed 基准测试，不保存原始音频。 */
    private static void runKwsBench(final Context context, final Intent intent) {
        final int secs = intent.getIntExtra("secs", 12);
        final int src = intent.getIntExtra("src", 6);
        final boolean useNs = intent.getBooleanExtra("ns", false);
        final float gain = intent.getFloatExtra("gain", 1.0f);
        final String wav = intent.getStringExtra("play");
        final String wav2 = intent.getStringExtra("play2");
        final float playVol = intent.getFloatExtra("playVol", 1.0f);
        final long intervalMs = intent.getLongExtra("intervalMs", 2200L);
        new Thread(new Runnable() {
            @Override
            public void run() {
                android.media.AudioRecord r = null;
                android.media.audiofx.NoiseSuppressor ns = null;
                final java.util.List<String> playLines = new java.util.ArrayList<String>();
                final boolean[] playingDone = new boolean[]{false};
                try {
                    LocalKws.get().init(context);
                    int minBuf = android.media.AudioRecord.getMinBufferSize(16000,
                            android.media.AudioFormat.CHANNEL_IN_MONO,
                            android.media.AudioFormat.ENCODING_PCM_16BIT);
                    r = new android.media.AudioRecord(src, 16000,
                            android.media.AudioFormat.CHANNEL_IN_MONO,
                            android.media.AudioFormat.ENCODING_PCM_16BIT,
                            Math.max(minBuf, 2560));
                    r.startRecording();
                    boolean nsAvail = android.media.audiofx.NoiseSuppressor.isAvailable();
                    boolean nsOn = false;
                    if (useNs && nsAvail) {
                        try {
                            ns = android.media.audiofx.NoiseSuppressor.create(r.getAudioSessionId());
                            if (ns != null) {
                                ns.setEnabled(true);
                                nsOn = ns.getEnabled();
                            }
                        } catch (Throwable t) {
                            Log.w("XZBench", "ns create failed", t);
                        }
                    }
                    final android.media.AudioRecord recRef = r;
                    final boolean nsOnFinal = nsOn;
                    Thread pt = new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                java.util.List<short[]> clips = new java.util.ArrayList<short[]>();
                                if (wav != null) clips.add(readWav(new File(wav)));
                                if (wav2 != null) clips.add(readWav(new File(wav2)));
                                int idx = 0;
                                long end = android.os.SystemClock.elapsedRealtime() + secs * 1000L - 1500L;
                                while (android.os.SystemClock.elapsedRealtime() < end) {
                                    if (clips.isEmpty()) break;
                                    short[] pcm = clips.get(idx % clips.size());
                                    idx++;
                                    int sr = 16000;
                                    android.media.AudioTrack tr = new android.media.AudioTrack(
                                            android.media.AudioManager.STREAM_NOTIFICATION, sr,
                                            android.media.AudioFormat.CHANNEL_OUT_MONO,
                                            android.media.AudioFormat.ENCODING_PCM_16BIT,
                                            pcm.length * 2, android.media.AudioTrack.MODE_STATIC);
                                    tr.setStereoVolume(playVol, playVol);
                                    tr.write(pcm, 0, pcm.length);
                                    tr.play();
                                    Thread.sleep(pcm.length / 16L + intervalMs);
                                    try {
                                        tr.stop();
                                    } catch (Throwable ignored) {
                                    }
                                    tr.release();
                                }
                            } catch (Throwable t) {
                                playLines.add("play err " + t);
                            } finally {
                                playingDone[0] = true;
                            }
                        }
                    }, "xz-bench-play");
                    pt.start();

                    short[] buf = new short[320];
                    long start = android.os.SystemClock.elapsedRealtime();
                    long frames = 0, framesTotal = 0, decodeNsSum = 0, decodeMsMax = 0, lastProgress = start;
                    double sqSum = 0, peakDb = -120, sqMeanSum = 0;
                    StringBuilder hits = new StringBuilder();
                    while (android.os.SystemClock.elapsedRealtime() - start < secs * 1000L) {
                        int n = recRef.read(buf, 0, 320);
                        if (n <= 0) continue;
                        short[] out = new short[n];
                        double sq = 0;
                        for (int i = 0; i < n; i++) {
                            int v = Math.round(buf[i] * gain);
                            if (v > 32767) v = 32767;
                            if (v < -32768) v = -32768;
                            out[i] = (short) v;
                            sq += (double) v * (double) v;
                        }
                        double rms = Math.sqrt(sq / n) / 32768.0;
                        double db = rms > 0 ? 20 * Math.log10(rms) : -120;
                        if (db > peakDb) peakDb = db;
                        sqSum += sq / n;
                        sqMeanSum += sq / n;
                        frames++;
                        framesTotal++;
                        long t0 = android.os.SystemClock.elapsedRealtimeNanos();
                        String hit = LocalKws.get().feed(out, n);
                        long dtMs = (android.os.SystemClock.elapsedRealtimeNanos() - t0) / 1000000L;
                        decodeNsSum += (android.os.SystemClock.elapsedRealtimeNanos() - t0);
                        if (dtMs > decodeMsMax) decodeMsMax = dtMs;
                        if (hit != null) {
                            long rel = android.os.SystemClock.elapsedRealtime() - start;
                            if (hits.length() > 0) hits.append(",");
                            hits.append(hit).append("@").append(rel).append("ms");
                        }
                        long now = android.os.SystemClock.elapsedRealtime();
                        if (now - lastProgress >= 2000L) {
                            lastProgress = now;
                            Log.i("XZBench", String.format(java.util.Locale.US,
                                    "progress +%ds last2sFeedFrames=%d avgFeedMs=%.2f",
                                    (now - start) / 1000L, frames,
                                    frames > 0 ? (decodeNsSum / 1000000.0 / frames) : 0.0));
                            frames = 0;
                            decodeNsSum = 0;
                        }
                    }
                    playingDone[0] = true;
                    pt.join(5000L);
                    double meanDb = framesTotal > 0 ? 10 * Math.log10((sqMeanSum / framesTotal) / (32768.0 * 32768.0)) : -120;
                    try {
                        r.stop();
                    } catch (Throwable ignored) {
                    }
                    r.release();
                    r = null;
                    if (ns != null) {
                        ns.release();
                        ns = null;
                    }
                    Log.i("XZBench", String.format(java.util.Locale.US,
                            "RESULT src=%d nsWanted=%d nsAvail=%d nsOn=%d gain=%.2f meanDb=%.1f peakDb=%.1f maxFeedMs=%d hits=[%s] playErr=%s",
                            src, useNs ? 1 : 0, nsAvail ? 1 : 0, nsOnFinal ? 1 : 0, gain, meanDb, peakDb, decodeMsMax,
                            hits.toString(), playLines.toString()));
                } catch (Throwable t) {
                    Log.w("XZBench", "bench failed", t);
                } finally {
                    if (r != null) {
                        try {
                            r.stop();
                        } catch (Throwable ignored) {
                        }
                        r.release();
                    }
                    if (ns != null) {
                        try {
                            ns.release();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        }, "xz-kws-bench").start();
    }

    /** 写入唤醒词并热重载 KWS（逗号分隔；支持「拼音 @标签」自定义行）。 */
    private static void setWords(Context context, String raw) {
        try {
            JSONArray arr = new JSONArray();
            for (String p : raw.split("[,\n，;；]")) {
                String t = p == null ? "" : p.trim();
                if (t.length() > 0) {
                    arr.put(t);
                }
            }
            if (arr.length() == 0) {
                arr.put("糖包糖包");
            }
            JSONObject patch = new JSONObject();
            patch.put("wake", new JSONObject().put("words", arr));
            Prefs.patch(context, patch);
            Log.i("XZDebug", "words=" + arr);
            LocalKws.get().init(context);
            LocalKws.get().reload(context);
        } catch (Throwable t) {
            Log.w("XZDebug", "setWords failed", t);
        }
    }

    /**
     * 把 WAV 文件按 20 ms 一帧喂进音频链路（采集线程的等价物）：
     * 一帧同时给 Rust（VAD/ASR 录音）与端侧 KWS（唤醒词）。
     */
    private static void feedWav(final Context context, final java.util.List<String> paths,
                                final boolean noService, final boolean kwsPause) {
        CoreBridge.get().ensureInit(context);
        if (!noService) {
            SpeakerService.start(context);
        }
        if (kwsPause) {
            LocalKws.get().setPaused(true);
        }
        // 采集线程不再投递帧（否则麦克风静音会和 WAV 交织，VAD/KWS 都判不出来）
        com.tangbao.speaker.service.SpeakerService.pauseAudioInput(true);
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    int frame = 320;
                    for (String path : paths) {
                        File f = new File(path);
                        short[] pcm = readWav(f);
                        Log.i("XZDebug", "feed wav " + path + " samples=" + pcm.length
                                + " (" + (pcm.length / 16) + " ms)");
                        for (int off = 0; off + frame <= pcm.length; off += frame) {
                            short[] buf = new short[frame];
                            System.arraycopy(pcm, off, buf, 0, frame);
                            CoreBridge.get().pushPcm(buf, frame);
                            if (kwsPause) {
                                String hit = LocalKws.get().feed(buf, frame);
                                if (hit != null) {
                                    Log.i("XZDebug", "kws hit=" + hit);
                                    LocalKws.get().dispatchHit(hit);
                                }
                            } else {
                                LocalKws.get().feedAndDispatch(buf, frame);
                            }
                            Thread.sleep(20);
                        }
                        // 两段音频之间留 1.2 s 静音：唤醒后 VAD 才有「说完」的边界
                        for (int i = 0; i < 60; i++) {
                            Thread.sleep(20);
                            CoreBridge.get().pushPcm(new short[frame], frame);
                        }
                    }
                    Log.i("XZDebug", "feed wav done");
                    if (kwsPause) {
                        LocalKws.get().setPaused(false);
                    }
                    com.tangbao.speaker.service.SpeakerService.pauseAudioInput(false);
                } catch (Throwable t) {
                    Log.w("XZDebug", "feedWav failed", t);
                }
            }
        }, "xz-debug-wav").start();
    }

    /** 极简 WAV 读取：只支持 PCM16 单声道；采样率不是 16k 时线性重采样。 */
    private static short[] readWav(File f) throws Exception {
        InputStream in = new FileInputStream(f);
        try {
            byte[] all = new byte[(int) f.length()];
            int off = 0;
            while (off < all.length) {
                int n = in.read(all, off, all.length - off);
                if (n <= 0) {
                    break;
                }
                off += n;
            }
            int sr = 16000;
            int channels = 1;
            int bits = 16;
            int dataOff = -1;
            int dataLen = 0;
            int p = 12;
            while (p + 8 <= off) {
                String id = new String(all, p, 4, "ASCII");
                int size = (all[p + 4] & 0xff) | ((all[p + 5] & 0xff) << 8)
                        | ((all[p + 6] & 0xff) << 16) | ((all[p + 7] & 0xff) << 24);
                if ("fmt ".equals(id)) {
                    channels = (all[p + 10] & 0xff) | ((all[p + 11] & 0xff) << 8);
                    sr = (all[p + 12] & 0xff) | ((all[p + 13] & 0xff) << 8)
                            | ((all[p + 14] & 0xff) << 16) | ((all[p + 15] & 0xff) << 24);
                    bits = (all[p + 22] & 0xff) | ((all[p + 23] & 0xff) << 8);
                } else if ("data".equals(id)) {
                    dataOff = p + 8;
                    dataLen = Math.min(size, off - dataOff);
                    break;
                }
                p += 8 + size + (size & 1);
            }
            if (dataOff < 0 || dataLen <= 0) {
                throw new IllegalStateException("没有 data 段");
            }
            int bytesPerSample = Math.max(1, bits / 8);
            int frameBytes = bytesPerSample * Math.max(1, channels);
            int n = dataLen / frameBytes;
            short[] mono = new short[n];
            for (int i = 0; i < n; i++) {
                int base = dataOff + i * frameBytes;
                int v = 0;
                for (int c = 0; c < channels; c++) {
                    int b = base + c * bytesPerSample;
                    int sample = (all[b] & 0xff) | ((all[b + 1] & 0xff) << 8);
                    v += (short) sample;
                }
                mono[i] = (short) (v / Math.max(1, channels));
            }
            if (sr == 16000) {
                return mono;
            }
            int outLen = (int) ((long) mono.length * 16000 / sr);
            short[] out = new short[outLen];
            for (int i = 0; i < outLen; i++) {
                int src = (int) ((long) i * sr / 16000);
                if (src >= mono.length) {
                    src = mono.length - 1;
                }
                out[i] = mono[src];
            }
            return out;
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
