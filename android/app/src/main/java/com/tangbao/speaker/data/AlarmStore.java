package com.tangbao.speaker.data;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import com.tangbao.speaker.core.CoreBridge;
import com.tangbao.speaker.service.AlarmReceiver;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 闹钟仓库：JSON 落盘 + AlarmManager 精确调度。
 *
 * <p>下次触发时间用 {@link Calendar} 计算（自动处理夏令时/闰秒），
 * 与 rust `alarm.rs` 的算法等价；以 Java 为准，因为调度发生在这里。
 */
public final class AlarmStore {

    private static final String FILE = "alarms.json";
    /** 排期算法版本：老版本算出来的 nextAtMs 需要作废重算。 */
    private static final int SCHEDULE_EPOCH = 2;
    private static List<Alarm> cache;

    private AlarmStore() {
    }

    private static File file(Context c) {
        return new File(c.getFilesDir(), FILE);
    }

    public static synchronized List<Alarm> all(Context c) {
        if (cache == null) {
            cache = load(c);
            // 排期算法升级（时区单位修正）后，旧值一律作废重算
            android.content.SharedPreferences sp = c.getSharedPreferences("tangbao", Context.MODE_PRIVATE);
            if (sp.getInt("schedule_epoch", 0) < SCHEDULE_EPOCH) {
                for (Alarm a : cache) {
                    a.nextAtMs = 0L;
                }
                sp.edit().putInt("schedule_epoch", SCHEDULE_EPOCH).apply();
            }
            // 进程重启（含开机、时区变化、应用升级）后 AlarmManager 里的闹钟已丢，
            // 首次访问时补排一次，顺便把 nextAtMs 修正并落盘。
            long now = System.currentTimeMillis();
            boolean need = false;
            for (Alarm a : cache) {
                // nextAtMs == 0（从没算过）或已经过期（时区/规则改过、错过一次响铃）都要重排
                if (a.enabled && (a.nextAtMs == 0 || a.nextAtMs <= now)) {
                    need = true;
                    break;
                }
            }
            if (need) {
                for (Alarm a : cache) {
                    if (a.enabled) {
                        schedule(c, a);
                    }
                }
                sort(cache);
            }
        }
        return cache;
    }

    private static List<Alarm> load(Context c) {
        List<Alarm> out = new ArrayList<>();
        File f = file(c);
        if (!f.exists()) {
            return out;
        }
        try {
            byte[] buf = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int n = in.read(buf);
            in.close();
            JSONObject root = new JSONObject(new String(buf, 0, Math.max(0, n), "UTF-8"));
            JSONArray arr = root.optJSONArray("alarms");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    out.add(Alarm.fromJson(arr.getJSONObject(i)));
                }
            }
        } catch (Exception ignored) {
        }
        sort(out);
        return out;
    }

    private static void sort(List<Alarm> list) {
        Collections.sort(list, new Comparator<Alarm>() {
            @Override
            public int compare(Alarm a, Alarm b) {
                if (a.enabled != b.enabled) {
                    return a.enabled ? -1 : 1;
                }
                long x = a.nextAtMs == 0 ? Long.MAX_VALUE : a.nextAtMs;
                long y = b.nextAtMs == 0 ? Long.MAX_VALUE : b.nextAtMs;
                return x < y ? -1 : (x == y ? 0 : 1);
            }
        });
    }

    private static void persist(Context c) {
        JSONObject root = new JSONObject();
        JSONArray arr = new JSONArray();
        for (Alarm a : all(c)) {
            arr.put(a.toJson());
        }
        try {
            root.put("alarms", arr);
            FileOutputStream out = new FileOutputStream(file(c));
            out.write(root.toString().getBytes("UTF-8"));
            out.close();
        } catch (Exception ignored) {
        }
    }

    public static synchronized Alarm get(Context c, String id) {
        for (Alarm a : all(c)) {
            if (a.id.equals(id)) {
                return a;
            }
        }
        return null;
    }

    public static synchronized void save(Context c, Alarm a) {
        if (a.id == null || a.id.length() == 0) {
            a.id = "a" + System.currentTimeMillis();
        }
        List<Alarm> list = all(c);
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id.equals(a.id)) {
                list.set(i, a.copy());
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            list.add(a.copy());
        }
        persist(c);
        // 排期要用缓存里的那一份（a 可能是调用方临时对象），否则 nextAtMs 落不进文件
        Alarm cached = get(c, a.id);
        if (cached != null) {
            schedule(c, cached);
        }
        sort(list);
    }

    public static synchronized void delete(Context c, String id) {
        List<Alarm> list = all(c);
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).id.equals(id)) {
                cancel(c, list.get(i));
                list.remove(i);
            }
        }
        persist(c);
    }

    public static synchronized void setEnabled(Context c, String id, boolean on) {
        Alarm a = get(c, id);
        if (a == null) {
            return;
        }
        a.enabled = on;
        persist(c);
        if (on) {
            schedule(c, a);
        } else {
            cancel(c, a);
        }
    }

    /** 重新排定全部闹钟（开机 / 时区变化 / 应用升级后调用）。 */
    public static synchronized void rescheduleAll(Context c) {
        for (Alarm a : all(c)) {
            if (a.enabled) {
                schedule(c, a);
            } else {
                cancel(c, a);
            }
        }
    }

    private static PendingIntent pi(Context c, Alarm a) {
        Intent i = new Intent(c, AlarmReceiver.class);
        i.setAction("com.tangbao.speaker.ALARM");
        i.putExtra("alarm_id", a.id);
        return PendingIntent.getBroadcast(c, a.id.hashCode(), i,
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
    }

    @SuppressWarnings("deprecation")
    public static void schedule(Context c, Alarm a) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) {
            return;
        }
        if (!a.enabled) {
            am.cancel(pi(c, a));
            a.nextAtMs = 0;
            persist(c);
            return;
        }
        long now = System.currentTimeMillis();
        long at = nextTrigger(c, a, now);
        a.nextAtMs = at;
        persist(c);
        if (at <= now) {
            // 规则已经不会再命中（例如「仅一次」的日期已过）：取消定时器，
            // 绝不能拿 0 去 setExact —— 那会立刻触发，形成响铃风暴。
            am.cancel(pi(c, a));
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c, a));
            } else if (Build.VERSION.SDK_INT >= 19) {
                am.setExact(AlarmManager.RTC_WAKEUP, at, pi(c, a));
            } else {
                am.set(AlarmManager.RTC_WAKEUP, at, pi(c, a));
            }
        } catch (SecurityException e) {
            // 部分 ROM 限制精确闹钟，退化为非精确
            am.set(AlarmManager.RTC_WAKEUP, at, pi(c, a));
        }
    }

    public static void cancel(Context c, Alarm a) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am != null) {
            am.cancel(pi(c, a));
        }
    }

    /**
     * 计算下一次触发时间戳（毫秒）。**规则解释权在 Rust**：把整条闹钟丢给核心，
     * 由它按法定节假日/调休/倒班周期算出来；核心未就绪时才退回本地近似实现。
     */
    public static long nextTrigger(Context c, Alarm a, long nowMs) {
        JSONObject info = nextInfo(c, a, nowMs);
        return info.optLong("nextAtMs", 0L);
    }

    /** 问核心要「下次触发 + 人类可读描述」。 */
    public static JSONObject nextInfo(Context c, Alarm a, long nowMs) {
        JSONObject out = new JSONObject();
        try {
            CoreBridge.get().ensureInit(c);
            JSONObject req = new JSONObject();
            req.put("cmd", "alarm_next");
            req.put("alarm", a.toJson());
            req.put("nowMs", nowMs);
            java.util.Calendar cal = java.util.Calendar.getInstance();
            // 注意：Java 的 ZONE_OFFSET/DST_OFFSET 是毫秒，Rust 侧 tzMin 要的是分钟
            req.put("tzMin", (cal.get(java.util.Calendar.ZONE_OFFSET)
                    + cal.get(java.util.Calendar.DST_OFFSET)) / 60000);
            String raw = CoreBridge.request(req.toString());
            JSONObject r = new JSONObject(raw);
            if (r.optBoolean("ok", false)) {
                out.put("nextAtMs", r.optLong("nextAtMs", 0L));
                out.put("date", r.optString("date", ""));
                out.put("time", r.optString("time", ""));
                out.put("weekday", r.optString("weekday", ""));
                out.put("rule", r.optString("rule", ""));
                out.put("desc", r.optString("desc", ""));
                a.desc = r.optString("desc", "");
                return out;
            }
        } catch (Throwable ignored) {
            // 核心未就绪 / native 不可用：退回本地近似
        }
        long at = legacyNextTrigger(a, nowMs);
        try {
            out.put("nextAtMs", at);
            out.put("desc", describeRepeat(a.repeat));
        } catch (JSONException ignored) {
        }
        return out;
    }

    /** 节假日状态（年份、条数、是否缺数据）。 */
    public static JSONObject holidayStatus(Context c) {
        try {
            CoreBridge.get().ensureInit(c);
            return new JSONObject(CoreBridge.request("{\"cmd\":\"holiday_status\"}"));
        } catch (Throwable t) {
            JSONObject o = new JSONObject();
            try {
                o.put("ok", false);
                o.put("stale", true);
            } catch (JSONException ignored) {
            }
            return o;
        }
    }

    /** 拉取/更新节假日数据（异步，结果走 ACTION_EVENT 的 cmd_result）。 */
    public static void refreshHolidays(Context c) {
        try {
            CoreBridge.get().ensureInit(c);
            int y = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR);
            CoreBridge.request("{\"cmd\":\"holiday_refresh\",\"years\":[" + (y - 1) + ","
                    + y + "," + (y + 1) + "]}");
        } catch (Throwable ignored) {
        }
    }

    /** 本地近似：只看星期（没有节假日数据时用）。 */
    private static long legacyNextTrigger(Alarm a, long nowMs) {
        Calendar now = Calendar.getInstance();
        now.setTimeInMillis(nowMs);
        Calendar cand = Calendar.getInstance();
        cand.setTimeInMillis(nowMs);
        cand.set(Calendar.HOUR_OF_DAY, a.hour);
        cand.set(Calendar.MINUTE, a.minute);
        cand.set(Calendar.SECOND, 0);
        cand.set(Calendar.MILLISECOND, 0);
        if (cand.getTimeInMillis() <= nowMs) {
            cand.add(Calendar.DAY_OF_YEAR, 1);
        }
        if (a.repeat == null || a.repeat.length == 0) {
            return cand.getTimeInMillis();
        }
        for (int i = 0; i < 8; i++) {
            int dow = cand.get(Calendar.DAY_OF_WEEK);
            int our = dow == Calendar.SUNDAY ? 7 : dow - 1;
            for (int d : a.repeat) {
                if (d == our) {
                    return cand.getTimeInMillis();
                }
            }
            cand.add(Calendar.DAY_OF_YEAR, 1);
        }
        return cand.getTimeInMillis();
    }

    public static String describeRepeat(int[] repeat) {
        if (repeat == null || repeat.length == 0) {
            return "仅一次";
        }
        if (repeat.length == 7) {
            return "每天";
        }
        boolean workday = repeat.length == 5;
        if (workday) {
            for (int d = 1; d <= 5; d++) {
                boolean has = false;
                for (int x : repeat) {
                    if (x == d) {
                        has = true;
                    }
                }
                if (!has) {
                    workday = false;
                }
            }
        }
        if (workday) {
            return "工作日";
        }
        String[] names = {"", "周一", "周二", "周三", "周四", "周五", "周六", "周日"};
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < repeat.length; i++) {
            int d = repeat[i];
            if (d >= 1 && d <= 7) {
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(names[d]);
            }
        }
        return sb.toString();
    }
}
