package com.xiaozhi.speaker.data;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 闹钟数据模型。字段与 rust `alarm::Alarm` 一一对应。
 *
 * <p>**规则的唯一解释器是 Rust**：这里只存 JSON（{@link #rules}），
 * 下次触发时间与人类可读描述都通过 {@code {"cmd":"alarm_next"}} 由核心算出来，
 * 保证 Java 与 Rust 不会各算一套、结果打架。
 *
 * <p>规则种类（多选 OR）：
 * {@code once} 仅一次 · {@code daily} 每天 · {@code weekdays} 每周几 ·
 * {@code legalWorkday} 法定工作日（含调休补班）· {@code legalRestDay} 法定休息日 ·
 * {@code interval} 每隔 N 天 · {@code monthlyDay} 每月某日 · {@code specificDates} 指定日期 ·
 * {@code shift} 倒班轮转 · {@code bigSmallWeek} 大小周。
 */
public class Alarm {
    public String id = "";
    public int hour = 7;
    public int minute = 30;
    public boolean enabled = true;
    public String label = "闹钟";
    /** 规则数组（JSON），见类注释。 */
    public JSONArray rules = new JSONArray();
    /** 旧字段：兼容历史数据，Rust 读档时会迁移成 weekdays。 */
    public int[] repeat = new int[0];
    public String ringtone = "system";
    public boolean vibrate = true;
    public int fadeSec = 20;
    public int snoozeMin = 9;
    public boolean speakWeather = false;
    /** 跳过下一次（响完自动清除） */
    public boolean skipNext = false;
    /** 最长响铃秒数，0 = 一直响 */
    public int maxRingSec = 300;
    public long nextAtMs = 0L;
    /** 核心算出来的规则描述，用于列表展示（不落盘）。 */
    public String desc = "";

    public Alarm copy() {
        Alarm a = new Alarm();
        a.id = id;
        a.hour = hour;
        a.minute = minute;
        a.enabled = enabled;
        a.label = label;
        a.rules = new JSONArray();
        for (int i = 0; i < rules.length(); i++) {
            try {
                a.rules.put(new JSONObject(rules.get(i).toString()));
            } catch (Exception ignored) {
            }
        }
        a.repeat = repeat == null ? new int[0] : repeat.clone();
        a.ringtone = ringtone;
        a.vibrate = vibrate;
        a.fadeSec = fadeSec;
        a.snoozeMin = snoozeMin;
        a.speakWeather = speakWeather;
        a.skipNext = skipNext;
        a.maxRingSec = maxRingSec;
        a.nextAtMs = nextAtMs;
        a.desc = desc;
        return a;
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("hour", hour);
            o.put("minute", minute);
            o.put("enabled", enabled);
            o.put("label", label);
            o.put("rules", new JSONArray(rules.toString()));
            JSONArray arr = new JSONArray();
            if (repeat != null) {
                for (int d : repeat) {
                    arr.put(d);
                }
            }
            o.put("repeat", arr);
            o.put("ringtone", ringtone);
            o.put("vibrate", vibrate);
            o.put("fadeSec", fadeSec);
            o.put("snoozeMin", snoozeMin);
            o.put("speakWeather", speakWeather);
            o.put("skipNext", skipNext);
            o.put("maxRingSec", maxRingSec);
            o.put("nextAtMs", nextAtMs);
        } catch (JSONException ignored) {
        }
        return o;
    }

    public static Alarm fromJson(JSONObject o) {
        Alarm a = new Alarm();
        a.id = o.optString("id", "");
        a.hour = o.optInt("hour", 7);
        a.minute = o.optInt("minute", 30);
        a.enabled = o.optBoolean("enabled", true);
        a.label = o.optString("label", "闹钟");
        JSONArray r = o.optJSONArray("rules");
        a.rules = r == null ? new JSONArray() : r;
        JSONArray arr = o.optJSONArray("repeat");
        if (arr != null) {
            a.repeat = new int[arr.length()];
            for (int i = 0; i < arr.length(); i++) {
                a.repeat[i] = arr.optInt(i, 1);
            }
        }
        a.ringtone = o.optString("ringtone", "system");
        a.vibrate = o.optBoolean("vibrate", true);
        a.fadeSec = o.optInt("fadeSec", 20);
        a.snoozeMin = o.optInt("snoozeMin", 9);
        a.speakWeather = o.optBoolean("speakWeather", false);
        a.skipNext = o.optBoolean("skipNext", false);
        a.maxRingSec = o.optInt("maxRingSec", 300);
        a.nextAtMs = o.optLong("nextAtMs", 0L);
        return a;
    }

    /** 是否有规则（没有规则等于不会响）。 */
    public boolean hasRules() {
        return rules != null && rules.length() > 0;
    }

    public String timeText(boolean h24) {
        if (h24) {
            return String.format(java.util.Locale.US, "%02d:%02d", hour, minute);
        }
        int h = hour % 12;
        if (h == 0) {
            h = 12;
        }
        return String.format(java.util.Locale.US, "%d:%02d %s", h, minute, hour < 12 ? "AM" : "PM");
    }

    /** 便捷构造：每天 07:30。 */
    public static Alarm daily(int hour, int minute) {
        Alarm a = new Alarm();
        a.hour = hour;
        a.minute = minute;
        a.rules = new JSONArray();
        a.rules.put(rule("daily"));
        return a;
    }

    public static JSONObject rule(String kind) {
        JSONObject o = new JSONObject();
        try {
            o.put("kind", kind);
        } catch (JSONException ignored) {
        }
        return o;
    }
}
