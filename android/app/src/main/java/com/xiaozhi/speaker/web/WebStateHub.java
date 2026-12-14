package com.xiaozhi.speaker.web;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;

import com.xiaozhi.speaker.core.CoreBridge;
import com.xiaozhi.speaker.service.SpeakerService;
import com.xiaozhi.speaker.util.Logs;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 实时运行态汇总中心：聚合 CoreBridge 事件流与 SpeakerService 广播，
 * 供 Web 后台轮询状态、实时字幕、事件日志与等待异步命令回执。
 */
public final class WebStateHub {

    private static final String TAG = "XZWebHub";
    private static final int MAX_CAPTIONS = 24;
    private static final int MAX_EVENTS = 80;

    private static volatile WebStateHub INSTANCE;

    public static WebStateHub get(Context c) {
        WebStateHub h = INSTANCE;
        if (h != null) {
            return h;
        }
        synchronized (WebStateHub.class) {
            if (INSTANCE == null) {
                INSTANCE = new WebStateHub(c.getApplicationContext());
            }
            return INSTANCE;
        }
    }

    private final Context app;
    private final Object lock = new Object();
    private final Deque<JSONObject> captions = new ArrayDeque<JSONObject>();
    private final Deque<JSONObject> events = new ArrayDeque<JSONObject>();
    private final Map<String, SeqEntry> cmdResults = new HashMap<String, SeqEntry>();

    private volatile boolean started;
    private long nextSeq = 1L;
    private String voiceState = "sleep";
    private String xzState = "";
    private String xzMsg = "";
    private String xzActivation = "";
    private int xzSampleRate = 24000;
    private JSONObject lastWeather;
    private long weatherSeq;
    private JSONObject lastMusicSearch;
    private long musicSearchSeq;
    private String partialUser = "";
    private String partialReply = "";
    private String lastError = "";

    private final CoreBridge.Listener coreListener = new CoreBridge.Listener() {
        @Override
        public void onEvent(String type, JSONObject json) {
            onIncomingEvent(type, json);
        }
    };

    private BroadcastReceiver rx;

    private WebStateHub(Context app) {
        this.app = app;
    }

    public synchronized void ensureStarted() {
        if (started) {
            return;
        }
        started = true;
        CoreBridge.get().addListener(coreListener);
        registerReceiver();
    }

    private void registerReceiver() {
        rx = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null) {
                    return;
                }
                String action = intent.getAction();
                if (SpeakerService.ACTION_STATE.equals(action)) {
                    String st = intent.getStringExtra("state");
                    if (st != null && st.length() > 0) {
                        Logs.i(TAG, "语音状态 → " + st);
                        synchronized (lock) {
                            voiceState = st;
                            lock.notifyAll();
                        }
                    }
                    return;
                }
                if (SpeakerService.ACTION_EVENT.equals(action)) {
                    String type = intent.getStringExtra("type");
                    String raw = intent.getStringExtra("json");
                    if (type == null || raw == null) {
                        return;
                    }
                    try {
                        JSONObject j = new JSONObject(raw);
                        if ("music_state".equals(type)) {
                            onIncomingEvent(type, j);
                        } else if ("error".equals(type)) {
                            String code = j.optString("code", "");
                            if ("mic".equals(code) || "music".equals(code)
                                    || "opus".equals(code) || "core".equals(code)) {
                                onIncomingEvent(type, j);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(SpeakerService.ACTION_EVENT);
        f.addAction(SpeakerService.ACTION_STATE);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                Api33.register(app, rx, f);
            } else {
                app.registerReceiver(rx, f);
            }
        } catch (Throwable t) {
            Logs.w(TAG, "registerReceiver failed", t);
        }
    }

    public void onIncomingEvent(String type, JSONObject json) {
        if (type == null || json == null) {
            return;
        }
        long now = System.currentTimeMillis();
        synchronized (lock) {
            long seq = nextSeq++;
            if ("state".equals(type)) {
                voiceState = json.optString("state", voiceState);
            } else if ("wake".equals(type)) {
                voiceState = "waked";
            } else if ("xiaozhi_status".equals(type)) {
                xzState = json.optString("state", xzState);
                xzMsg = json.optString("msg", "");
                String act = json.optString("activation", "");
                if (act.length() > 0) {
                    xzActivation = act;
                }
            } else if ("xiaozhi_hello".equals(type)) {
                xzState = "connected";
                xzSampleRate = json.optInt("sample_rate", 24000);
                xzMsg = "下行 " + xzSampleRate + " Hz";
            } else if ("asr_partial".equals(type)) {
                partialUser = json.optString("text", "");
            } else if ("asr_final".equals(type)) {
                partialUser = "";
                appendCaption("user", json.optString("text", ""), now);
            } else if ("reply_delta".equals(type)) {
                partialReply = partialReply + json.optString("text", "");
            } else if ("reply_final".equals(type)) {
                String txt = json.optString("text", "");
                partialReply = "";
                if (txt.length() > 0) {
                    appendCaption("assistant", txt, now);
                }
            } else if ("weather".equals(type)) {
                lastWeather = copyJson(json);
                weatherSeq = seq;
            } else if ("musicResult".equals(type) || "music_result".equals(type)) {
                lastMusicSearch = copyJson(json);
                musicSearchSeq = seq;
            } else if ("cmd_result".equals(type)) {
                String cmd = json.optString("cmd", "");
                if (cmd.length() > 0) {
                    cmdResults.put(cmd, new SeqEntry(seq, copyJson(json)));
                }
            } else if ("error".equals(type)) {
                String code = json.optString("code", "");
                String msg = json.optString("msg", "");
                lastError = code.length() == 0 ? msg : (code + "：" + msg);
            }

            if (!"asr_partial".equals(type) && !"reply_delta".equals(type) && !"diag".equals(type)) {
                try {
                    JSONObject ev = new JSONObject();
                    ev.put("seq", seq);
                    ev.put("ts", now);
                    ev.put("type", type);
                    ev.put("data", copyJson(json));
                    events.addLast(ev);
                    while (events.size() > MAX_EVENTS) {
                        events.removeFirst();
                    }
                } catch (JSONException ignored) {
                }
            }
            lock.notifyAll();
        }
        if (!"asr_partial".equals(type) && !"reply_delta".equals(type) && !"diag".equals(type)) {
            logIncomingEvent(type, json);
        }
    }

    /** 关键事件同时写进日志环：导出时与 Java 运行日志拼成同一条时间轴。 */
    private static void logIncomingEvent(String type, JSONObject json) {
        String raw = json.toString();
        if (raw.length() > 600) {
            raw = raw.substring(0, 600) + "…";
        }
        if ("error".equals(type)) {
            Logs.w("XZEvent", type + " " + raw);
        } else {
            Logs.i("XZEvent", type + " " + raw);
        }
    }

    private void appendCaption(String role, String text, long ts) {
        if (text == null || text.trim().length() == 0) {
            return;
        }
        try {
            JSONObject item = new JSONObject();
            item.put("role", role);
            item.put("text", text.trim());
            item.put("ts", ts);
            captions.addLast(item);
            while (captions.size() > MAX_CAPTIONS) {
                captions.removeFirst();
            }
        } catch (JSONException ignored) {
        }
    }

    public long currentSeq() {
        synchronized (lock) {
            return nextSeq - 1;
        }
    }

    public long currentWeatherSeq() {
        synchronized (lock) {
            return weatherSeq;
        }
    }

    public long currentMusicSearchSeq() {
        synchronized (lock) {
            return musicSearchSeq;
        }
    }

    public long currentCmdSeq(String cmd) {
        synchronized (lock) {
            SeqEntry e = cmdResults.get(cmd);
            return e == null ? 0L : e.seq;
        }
    }

    public JSONObject awaitCommandResult(String cmd, long afterSeq, long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(100L, timeoutMs);
        synchronized (lock) {
            while (true) {
                SeqEntry e = cmdResults.get(cmd);
                if (e != null && e.seq > afterSeq) {
                    return copyJson(e.json);
                }
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    return null;
                }
                try {
                    lock.wait(left);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
    }

    public JSONObject awaitWeather(long afterSeq, long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(100L, timeoutMs);
        synchronized (lock) {
            while (true) {
                if (weatherSeq > afterSeq && lastWeather != null) {
                    return copyJson(lastWeather);
                }
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    return null;
                }
                try {
                    lock.wait(left);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
    }

    public JSONObject awaitMusicSearch(long afterSeq, long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(100L, timeoutMs);
        synchronized (lock) {
            while (true) {
                if (musicSearchSeq > afterSeq && lastMusicSearch != null) {
                    return copyJson(lastMusicSearch);
                }
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    return null;
                }
                try {
                    lock.wait(left);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
    }

    public void clearLastError() {
        synchronized (lock) {
            lastError = "";
        }
    }

    public Snapshot snapshot(long sinceEventSeq) {
        synchronized (lock) {
            Snapshot s = new Snapshot();
            s.seq = nextSeq - 1;
            s.voiceState = voiceState;
            s.xzState = xzState;
            s.xzMsg = xzMsg;
            s.xzActivation = xzActivation;
            s.xzSampleRate = xzSampleRate;
            s.lastWeather = lastWeather == null ? null : copyJson(lastWeather);
            s.partialUser = partialUser;
            s.partialReply = partialReply;
            s.lastError = lastError;

            s.captions = new JSONArray();
            for (JSONObject c : captions) {
                s.captions.put(copyJson(c));
            }
            s.events = new JSONArray();
            for (JSONObject ev : events) {
                if (ev.optLong("seq", 0L) > sinceEventSeq) {
                    s.events.put(copyJson(ev));
                }
            }
            return s;
        }
    }

    public List<JSONObject> recentEvents(long sinceSeq) {
        List<JSONObject> out = new ArrayList<JSONObject>();
        synchronized (lock) {
            for (JSONObject ev : events) {
                if (ev.optLong("seq", 0L) > sinceSeq) {
                    out.add(copyJson(ev));
                }
            }
        }
        return out;
    }

    private static JSONObject copyJson(JSONObject src) {
        try {
            return new JSONObject(src.toString());
        } catch (Throwable t) {
            return new JSONObject();
        }
    }

    public static final class Snapshot {
        public long seq;
        public String voiceState;
        public String xzState;
        public String xzMsg;
        public String xzActivation;
        public int xzSampleRate;
        public JSONObject lastWeather;
        public String partialUser;
        public String partialReply;
        public String lastError;
        public JSONArray captions;
        public JSONArray events;
    }

    private static final class SeqEntry {
        final long seq;
        final JSONObject json;

        SeqEntry(long seq, JSONObject json) {
            this.seq = seq;
            this.json = json;
        }
    }

    private static final class Api33 {
        static void register(Context c, BroadcastReceiver rx, IntentFilter f) {
            c.registerReceiver(rx, f, Context.RECEIVER_NOT_EXPORTED);
        }
    }
}
