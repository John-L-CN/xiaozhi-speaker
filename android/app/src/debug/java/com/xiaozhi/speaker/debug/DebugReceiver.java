package com.xiaozhi.speaker.debug;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.xiaozhi.speaker.core.CoreBridge;
import com.xiaozhi.speaker.service.SpeakerService;

/**
 * 仅 debug 包可用的调试入口：从 adb 直接给核心发命令，用于无麦克风环境下的验证。
 *
 * <pre>
 * adb shell am broadcast -a com.xiaozhi.speaker.DEBUG \
 *     --es cmd '{"cmd":"simulate_text","text":"倒计时十分钟"}'
 * </pre>
 */
public class DebugReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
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
        if (cmd.contains("\"simulate_text\"") || cmd.contains("\"skill_parse\"")
                || cmd.contains("\"alarm_next\"") || cmd.contains("\"holiday_status\"")
                || cmd.contains("\"diag\"") || cmd.contains("\"templates\"")
                || cmd.contains("\"xz_connect\"") || cmd.contains("\"xz_status\"")
                || cmd.contains("\"xz_send_text\"") || cmd.contains("\"xz_disconnect\"")) {
            String r = CoreBridge.request(cmd);
            Log.i("XZDebug", "result=" + r);
        } else {
            SpeakerService.command(context, cmd);
        }
    }
}
