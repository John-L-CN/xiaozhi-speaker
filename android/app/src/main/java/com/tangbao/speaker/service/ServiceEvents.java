package com.tangbao.speaker.service;

import android.content.Context;
import android.content.Intent;
import com.tangbao.speaker.util.Logs;
import org.json.JSONObject;

import static com.tangbao.speaker.service.SpeakerService.*;

/** 设备事件仅广播到本应用包。 */
final class ServiceEvents {
    private static final String TAG = "XZSpeaker";
    private final Context context;

    ServiceEvents(Context context) {
        this.context = context;
    }

    void broadcastEvent(String type, String json, String cmd) {
        try {
            Intent i = new Intent(ACTION_EVENT).setPackage(context.getPackageName());
            i.putExtra(EXTRA_TYPE, type);
            i.putExtra(EXTRA_JSON, json == null ? "{}" : json);
            if (cmd != null) {
                i.putExtra(EXTRA_CMD, cmd);
            }
            context.sendBroadcast(i);
        } catch (Throwable t) {
            // 广播队列溢出或应用被冻结
            Logs.w(TAG, "broadcast event failed", t);
        }
    }

    void broadcastError(String code, String msg) {
        try {
            JSONObject j = new JSONObject();
            j.put("type", "error");
            j.put("code", code == null ? "unknown" : code);
            j.put("msg", msg == null ? "" : msg);
            broadcastEvent("error", j.toString(), null);
        } catch (Throwable t) {
            Logs.w(TAG, "broadcast error failed", t);
        }
    }
}
