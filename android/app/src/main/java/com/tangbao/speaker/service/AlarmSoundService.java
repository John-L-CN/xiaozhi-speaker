package com.tangbao.speaker.service;

import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Vibrator;

import com.tangbao.speaker.data.Alarm;
import com.tangbao.speaker.data.AlarmStore;
import com.tangbao.speaker.util.Logs;

import java.util.Locale;

/**
 * 闹钟响铃服务：系统铃声循环播放 + 渐强 + 震动，配一条低优先级前台通知。
 *
 * <p>铃声与震动都在本服务里管，{@code RingActivity} 只负责界面，
 * 这样「界面被系统挡住/被用户划掉」时铃声仍能继续，直到用户真的按「停止」。
 */
public class AlarmSoundService extends Service {

    private static final String TAG = "XZAlarmSound";

    /** 开始响铃。 */
    public static final String ACTION_START = "com.tangbao.speaker.ALARM_RING";
    /** 停止响铃（通知按钮 / RingActivity 的「停止」）。 */
    public static final String ACTION_STOP = "com.tangbao.speaker.ALARM_STOP";

    private static final String EXTRA_ID = "alarm_id";
    /** 渐强步进间隔（毫秒）。 */
    private static final long FADE_STEP_MS = 200L;

    private final Handler main = new Handler(Looper.getMainLooper());
    /** 所有 MediaPlayer 调用（含 start/setVolume/release）都在此线程串行执行。 */
    private HandlerThread playerThread;
    private Handler playerHandler;
    private volatile MediaPlayer player;
    private Vibrator vibrator;
    private String alarmId;
    private long startedAt;
    private int fadeSec = 20;
    private android.media.ToneGenerator tone;
    private boolean toneRunning;
    private volatile boolean stopped;
    private volatile int ringGen;

    private final Runnable fadeTick = new Runnable() {
        @Override
        public void run() {
            MediaPlayer p = player;
            if (p == null || stopped) {
                return;
            }
            float v;
            if (fadeSec <= 0) {
                v = 1f;
            } else {
                long el = System.currentTimeMillis() - startedAt;
                float ratio = el / (fadeSec * 1000f);
                if (ratio > 1f) {
                    ratio = 1f;
                }
                v = 0.1f + 0.9f * ratio;
            }
            try {
                p.setVolume(v, v);
            } catch (Throwable t) {
                // 播放器已被释放或状态非法，停止渐强即可
                return;
            }
            if (v >= 0.999f) {
                return;
            }
            Handler h = playerHandler;
            if (h != null) {
                h.postDelayed(this, FADE_STEP_MS);
            }
        }
    };

    /** 启动响铃服务（可重复调用，幂等按 alarmId 处理）。 */
    public static void start(Context c, String alarmId) {
        if (c == null) {
            return;
        }
        Intent i = new Intent(c, AlarmSoundService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_ID, alarmId);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                Api26.startForegroundService(c, i);
            } else {
                c.startService(i);
            }
        } catch (Throwable t) {
            // Android 12+ 后台启动前台服务被拒；或闹钟触发时被 ROM 的省电策略拦截
            Logs.w(TAG, "start rejected, fallback to startService", t);
            try {
                c.startService(i);
            } catch (Throwable t2) {
                Logs.w(TAG, "startService also rejected", t2);
            }
        }
    }

    /** 停止响铃并释放播放器。 */
    public static void stop(Context c) {
        if (c == null) {
            return;
        }
        try {
            c.stopService(new Intent(c, AlarmSoundService.class));
        } catch (Throwable t) {
            Logs.w(TAG, "stopService failed", t);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Notifier.createChannel(this);
        ensurePlayerThread();
    }

    private void ensurePlayerThread() {
        if (playerHandler != null) {
            return;
        }
        HandlerThread t = new HandlerThread("xz-alarm-player");
        t.setPriority(Thread.MAX_PRIORITY);
        t.start();
        playerThread = t;
        playerHandler = new Handler(t.getLooper());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            // 停止是最常见的入口（通知按钮 / RingActivity），先处理，不必再进前台
            stopSelf();
            return START_NOT_STICKY;
        }
        boolean fg = enterForeground();
        if (!fg) {
            // 不是前台也不会立刻死，只是可能被回收；铃声能响多久算多久
            Logs.w(TAG, "foreground rejected, ringing as plain service");
        }
        if (intent != null) {
            String id = intent.getStringExtra(EXTRA_ID);
            if (id != null && id.length() > 0) {
                // 重复投递同一条闹钟时忽略，避免重复起播放器
                if (!id.equals(alarmId) || player == null) {
                    startRing(id);
                }
            }
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void releaseTone() {
        toneRunning = false;
        main.removeCallbacks(toneTick);
        android.media.ToneGenerator t = tone;
        tone = null;
        if (t != null) {
            try {
                t.stopTone();
            } catch (Throwable ignored) {
                // 忽略
            }
            try {
                t.release();
            } catch (Throwable ignored) {
                // 忽略
            }
        }
    }

    @Override
    public void onDestroy() {
        stopped = true;
        ringGen++;
        main.removeCallbacksAndMessages(null);
        releasePlayerAsync();
        Vibrator v = vibrator;
        vibrator = null;
        if (v != null) {
            try {
                v.cancel();
            } catch (Throwable ignored) {
                // 没有 VIBRATE 权限、或设备无马达
            }
        }
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
            // 未成功进前台
        }
        releaseTone();
        super.onDestroy();
    }

    // ---- 响铃 ----

    private void startRing(String id) {
        alarmId = id;
        Alarm a = null;
        try {
            a = AlarmStore.get(this, id);
        } catch (Throwable t) {
            // alarms.json 损坏/IO 失败：按默认参数响铃，总比不响强
            Logs.w(TAG, "read alarm failed", t);
        }
        fadeSec = a == null ? 20 : a.fadeSec;
        boolean wantVibrate = a == null || a.vibrate;
        updateNotification(a);
        stopped = false;
        startedAt = System.currentTimeMillis();
        ringGen++;
        prepareAndPlay(ringUri(a), ringGen);
        if (wantVibrate) {
            startVibrate();
        }
    }

    /** 取铃声：自定义 content:// 优先，否则系统闹钟铃声，再退通知铃声。 */
    private Uri ringUri(Alarm a) {
        try {
            if (a != null && a.ringtone != null && a.ringtone.startsWith("content:")) {
                return Uri.parse(a.ringtone);
            }
        } catch (Throwable ignored) {
            // URI 非法时走系统默认
        }
        Uri u = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_ALARM);
        if (u == null) {
            u = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION);
        }
        return u;
    }

    /**
     * 铃声兜底：用 {@link ToneGenerator} 循环播放一段提示音。
     * 部分设备/模拟器没有系统闹钟铃声（prepare 直接失败），没有兜底就等于闹钟不响。
     */
    private void startToneFallback() {
        if (stopped) {
            return;
        }
        try {
            if (tone == null) {
                tone = new android.media.ToneGenerator(AudioManager.STREAM_ALARM, 90);
            }
        } catch (Throwable t) {
            Logs.w(TAG, "tone init failed", t);
            return;
        }
        toneRunning = true;
        main.postDelayed(toneTick, 0);
    }

    private final Runnable toneTick = new Runnable() {
        @Override
        public void run() {
            if (stopped || !toneRunning || tone == null) {
                return;
            }
            try {
                tone.startTone(android.media.ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 700);
            } catch (Throwable ignored) {
                // ToneGenerator 在某些 ROM 上会抛，忽略即可
            }
            main.postDelayed(this, 1000);
        }
    };

    /**
     * 所有 MediaPlayer 操作（含 start）都必须在 player 线程执行：实测这台 Android 8.1
     * 设备的 mediaserver 会在 start() 的 binder 调用上永不返回，放主线程会直接 ANR 卡死。
     */
    private void prepareAndPlay(final Uri uri, final int gen) {
        ensurePlayerThread();
        Handler h = playerHandler;
        if (h == null) {
            return;
        }
        if (uri == null) {
            Logs.w(TAG, "no ringtone uri available");
            main.post(new Runnable() {
                @Override
                public void run() {
                    if (gen == ringGen) {
                        startToneFallback();
                    }
                }
            });
            return;
        }
        h.post(new Runnable() {
            @Override
            public void run() {
                if (stopped || gen != ringGen) {
                    return;
                }
                releasePlayerLocked();
                MediaPlayer p = new MediaPlayer();
                try {
                    if (Build.VERSION.SDK_INT >= 21) {
                        Api21.alarmAttributes(p);
                    } else {
                        // API 19/20 没有 setAudioAttributes，只能用流类型（闹钟流不受媒体音量键影响）
                        p.setAudioStreamType(AudioManager.STREAM_ALARM);
                    }
                    p.setDataSource(AlarmSoundService.this, uri);
                    p.setLooping(true);
                    p.setVolume(0.1f, 0.1f);
                    p.prepare();
                    if (stopped || gen != ringGen) {
                        releaseQuietly(p);
                        return;
                    }
                    player = p;
                    p.start();
                    if (stopped || gen != ringGen) {
                        releasePlayerLocked();
                        return;
                    }
                    h.postDelayed(fadeTick, FADE_STEP_MS);
                } catch (Throwable t) {
                    // 铃声文件丢失 / 无 SD 卡读取权限 / 媒体框架忙 / 该 ROM 没带闹钟铃声
                    Logs.w(TAG, "prepare/start failed", t);
                    releaseQuietly(p);
                    player = null;
                    // 兜底：系统没有可用铃声时用 ToneGenerator 循环打点，
                    // 保证「闹钟一定会响」，而不是静默地什么都没发生。
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!stopped && gen == ringGen) {
                                startToneFallback();
                            }
                        }
                    });
                }
            }
        });
    }

    /** 在 player 线程释放播放器（调用方保证当前不在 binder 卡死路径里）。 */
    private void releasePlayerLocked() {
        MediaPlayer p = player;
        player = null;
        releaseQuietly(p);
    }

    private static void releaseQuietly(MediaPlayer p) {
        if (p == null) {
            return;
        }
        try {
            p.stop();
        } catch (Throwable ignored) {
            // 已经出错停止/被系统回收
        }
        try {
            p.release();
        } catch (Throwable ignored) {
            // 重复 release
        }
    }

    /** 销毁时把释放投递到 player 线程，主线程绝不触碰 MediaPlayer。 */
    private void releasePlayerAsync() {
        Handler h = playerHandler;
        if (h == null) {
            return;
        }
        h.removeCallbacks(fadeTick);
        h.post(new Runnable() {
            @Override
            public void run() {
                releasePlayerLocked();
            }
        });
    }

    private void startVibrate() {
        try {
            Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) {
                return;
            }
            vibrator = v;
            // 0ms 起振、800ms 震、600ms 停、800ms 震，然后从 0 重复（循环）
            v.vibrate(new long[]{0, 800, 600, 800}, 0);
        } catch (Throwable t) {
            // 无 VIBRATE 权限 / 无马达 / 系统震动被关闭
            Logs.w(TAG, "vibrate failed", t);
        }
    }

    private void updateNotification(Alarm a) {
        String text = "闹钟响铃中";
        if (a != null) {
            String time = String.format(Locale.US, "%02d:%02d", a.hour, a.minute);
            String label = a.label == null || a.label.length() == 0 ? "闹钟" : a.label;
            text = time + " · " + label;
        }
        try {
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            Notification n = Notifier.buildAlarm(this, alarmId, text);
            if (nm != null) {
                nm.notify(Notifier.ID_ALARM, n);
            }
        } catch (Throwable t) {
            // 通知权限被关，通知发不出但不影响响铃
            Logs.w(TAG, "notify failed", t);
        }
    }

    private boolean enterForeground() {
        try {
            Notification n = Notifier.buildAlarm(this, alarmId, "闹钟响铃中");
            if (Build.VERSION.SDK_INT >= 34) {
                Api29.startWithMediaType(this, n);
            } else {
                startForeground(Notifier.ID_ALARM, n);
            }
            return true;
        } catch (Throwable t) {
            // Android 14 要求 manifest 声明 foregroundServiceType；未声明时这里会抛
            // MissingForegroundServiceTypeException，退化为普通服务继续响铃
            Logs.w(TAG, "startForeground failed", t);
            try {
                startForeground(Notifier.ID_ALARM, Notifier.buildAlarm(this, alarmId, "闹钟响铃中"));
                return true;
            } catch (Throwable t2) {
                return false;
            }
        }
    }

    /** API 21+：让铃声走闹钟音频属性（不受媒体音量键影响，可绕过静音）。 */
    private static final class Api21 {
        static void alarmAttributes(MediaPlayer p) {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
            p.setAudioAttributes(attrs);
        }
    }

    /** API 26+：startForegroundService。 */
    private static final class Api26 {
        static void startForegroundService(Context c, Intent i) {
            c.startForegroundService(i);
        }
    }

    /** API 29+：带类型的前台服务声明。 */
    private static final class Api29 {
        static void startWithMediaType(AlarmSoundService s, Notification n) {
            s.startForeground(Notifier.ID_ALARM, n,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        }
    }
}
