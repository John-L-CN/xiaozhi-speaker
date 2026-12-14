package com.xiaozhi.speaker.ui.alarm;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.DialogInterface;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.xiaozhi.speaker.data.Alarm;
import com.xiaozhi.speaker.data.AlarmStore;
import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.ui.kit.IOSSwitch;
import com.xiaozhi.speaker.ui.kit.IconDraw;
import com.xiaozhi.speaker.ui.kit.SegmentedControl;
import com.xiaozhi.speaker.ui.kit.SettingsPage;
import com.xiaozhi.speaker.ui.kit.SettingsRow;
import com.xiaozhi.speaker.ui.kit.SettingsSection;
import com.xiaozhi.speaker.ui.kit.SoftCard;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Toast2;
import com.xiaozhi.speaker.ui.kit.Ui;
import com.xiaozhi.speaker.ui.kit.WheelPicker;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/**
 * 闹钟编辑页：时间滚轮 + 规则列表（就地展开参数编辑器）+ 标签/铃声/震动/渐强/贪睡/天气/最长响铃/跳过下一次。
 *
 * <p>规则只在 Java 侧编辑，解释与下次触发时间由 Rust 核心算（{@link AlarmStore#nextInfo}）。
 * 页面不做任何“今天是不是工作日”的判断，避免两套算法打架。
 */
public class AlarmEditActivity extends Activity {

    // ---- 选项表 ----
    private static final String[] RING_KEYS = {"system", "notification", "silent"};
    private static final String[] RING_NAMES = {"系统闹钟", "通知音", "静音"};
    private static final int[] FADE_LIST = {0, 10, 20, 30};
    private static final int[] SNOOZE_LIST = {5, 9, 10, 15};
    private static final int[] MAXRING_LIST = {60, 180, 300, 600, 0};
    private static final String[] MAXRING_NAMES = {"1 分钟", "3 分钟", "5 分钟", "10 分钟", "一直响"};

    private static final String[] WEEK_LABELS = {"一", "二", "三", "四", "五", "六", "日"};

    /** 周期格：只允许这三种，顺序即点按循环顺序。 */
    private static final String[] CYCLE_KINDS = {"day", "night", "off"};
    private static final String[] CYCLE_LABELS = {"白", "夜", "休"};

    /** 规则种类，顺序即「添加规则」面板顺序。 */
    private static final String[] KINDS = {"daily", "once", "weekdays", "legalWorkday",
            "legalRestDay", "bigSmallWeek", "shift", "interval", "monthlyDay", "specificDates"};
    private static final String[] KIND_NAMES = {"每天", "仅一次", "每周几", "法定工作日",
            "法定休息日", "大小周", "倒班轮转", "每隔 N 天", "每月某日", "指定日期"};
    private static final String[] KIND_TIPS = {
            "每天都响，最常用的那种",
            "只在指定的那一天响一次",
            "挑星期几，比如只在周一、周三、周五",
            "跟着国家调休走，补班的日子也响",
            "只在周末和法定假日响，补班不响",
            "这周大周、下周小周，周六交替上班",
            "白班、夜班、休息按固定周期循环",
            "从某个起始日算起，每隔 N 天响一次",
            "每月固定几号，或者每月最后一天",
            "生日、纪念日这类日子，可写多个月日"};

    // ---- 页面状态 ----
    private Alarm editing;
    private boolean h24 = true;

    private int hour = 7;
    private int minute = 30;
    private int hourIdx = 0;
    private boolean pm = false;

    private WheelPicker hourPicker;
    private WheelPicker minutePicker;
    private TextView ampmBtn;
    private EditText labelInput;

    private String ringtone = "system";
    private boolean vibrate = true;
    private int fadeSec = 20;
    private int snoozeMin = 9;
    private boolean speakWeather = false;
    private int maxRingSec = 300;
    private boolean skipNext = false;

    private SettingsRow ringRow;
    private SettingsRow fadeRow;
    private SettingsRow snoozeRow;
    private SettingsRow maxRingRow;

    /** 工作副本：每条规则一个 JSONObject，字段与 Rust serde 逐字对齐。 */
    private final List<JSONObject> rules = new ArrayList<>();
    /** 当前展开的规则下标，-1 表示全部收起（同一时间只展开一条，避免滚轮堆叠）。 */
    private int expanded = -1;
    private boolean pendingScroll = false;

    private SettingsPage page;
    private LinearLayout rulesCol;
    private TextView ruleTitle;
    private TextView ruleSub;
    private View expandedCardView;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Theme.apply(this);
        Theme.applySystemBars(this);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        h24 = Prefs.getBool(this, "ui.clock24h", true);

        String id = getIntent() == null ? null : getIntent().getStringExtra("alarm_id");
        editing = (id == null || id.length() == 0) ? null : AlarmStore.get(this, id);

        if (editing != null) {
            hour = editing.hour;
            minute = editing.minute;
            ringtone = editing.ringtone == null || editing.ringtone.length() == 0
                    ? "system" : editing.ringtone;
            vibrate = editing.vibrate;
            fadeSec = editing.fadeSec;
            snoozeMin = editing.snoozeMin;
            speakWeather = editing.speakWeather;
            maxRingSec = editing.maxRingSec;
            skipNext = editing.skipNext;
            loadRules(editing.rules);
            if (rules.isEmpty()) {
                // 历史数据只有 repeat：转成一条 weekdays，实在没有就给 daily
                JSONObject conv = legacyRule(editing);
                rules.add(conv == null ? Alarm.rule("daily") : conv);
            }
        } else {
            defaultTime();
            rules.add(Alarm.rule("daily"));
        }

        page = new SettingsPage(this, editing == null ? "新建闹钟" : "编辑闹钟");
        page.toolbar().action("保存", new Runnable() {
            @Override
            public void run() {
                save();
            }
        });

        page.custom(buildTimeCard());
        buildRulesBlock();
        buildForm();
        buildDelete();

        setContentView(page);
        rebuildRules();
    }

    // ---------------- 初始化辅助 ----------------

    /** 新建默认时间：当前时间 +5 分钟，再向上取整到 5 的倍数。 */
    private void defaultTime() {
        Calendar c = Calendar.getInstance();
        c.add(Calendar.MINUTE, 5);
        int total = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        total = ((total + 4) / 5) * 5;
        hour = (total / 60) % 24;
        minute = total % 60;
    }

    /** 读取规则数组，并补齐缺失字段（避免编辑器读到空值）。 */
    private void loadRules(JSONArray arr) {
        if (arr == null) {
            return;
        }
        for (int i = 0; i < arr.length(); i++) {
            try {
                JSONObject o = new JSONObject(arr.get(i).toString());
                if (o.optString("kind", "").length() == 0) {
                    continue;
                }
                normalizeDefaults(o);
                rules.add(o);
            } catch (Exception ignored) {
                // 坏数据跳过，不阻塞页面
            }
        }
    }

    /** 旧数据（只有 repeat[]）迁移成一条规则。 */
    private JSONObject legacyRule(Alarm a) {
        if (a.repeat == null || a.repeat.length == 0) {
            return null;
        }
        if (a.repeat.length == 7) {
            return Alarm.rule("daily");
        }
        JSONObject o = Alarm.rule("weekdays");
        JSONArray days = new JSONArray();
        for (int d : a.repeat) {
            if (d >= 1 && d <= 7) {
                days.put(d);
            }
        }
        try {
            o.put("days", days);
        } catch (Exception ignored) {
        }
        return o;
    }

    /** 补全一条规则缺省字段。 */
    private void normalizeDefaults(JSONObject o) {
        String kind = o.optString("kind", "daily");
        try {
            if ("weekdays".equals(kind)) {
                if (o.optJSONArray("days") == null) {
                    o.put("days", new JSONArray());
                }
            } else if ("once".equals(kind)) {
                if (o.optString("date", "").length() == 0) {
                    o.put("date", isoOf(tomorrow()));
                }
            } else if ("interval".equals(kind)) {
                if (o.optInt("days", 3) < 2) {
                    o.put("days", 3);
                }
                if (o.optString("anchor", "").length() == 0) {
                    o.put("anchor", todayIso());
                }
            } else if ("monthlyDay".equals(kind)) {
                if (o.optInt("day", 1) == 0) {
                    o.put("day", 1);
                }
            } else if ("specificDates".equals(kind)) {
                if (o.optJSONArray("dates") == null) {
                    o.put("dates", new JSONArray());
                }
            } else if ("shift".equals(kind)) {
                if (o.optString("anchor", "").length() == 0) {
                    o.put("anchor", todayIso());
                }
                JSONArray cy = o.optJSONArray("cycle");
                if (cy == null || cy.length() == 0) {
                    cy = new JSONArray();
                    cy.put("day");
                    cy.put("night");
                    cy.put("off");
                    cy.put("off");
                    o.put("cycle", cy);
                }
                if (!o.has("dayHour")) {
                    o.put("dayHour", hour);
                }
                if (!o.has("dayMinute")) {
                    o.put("dayMinute", minute);
                }
                if (!o.has("nightHour")) {
                    o.put("nightHour", 19);
                }
                if (!o.has("nightMinute")) {
                    o.put("nightMinute", 30);
                }
            } else if ("bigSmallWeek".equals(kind)) {
                if (!o.has("big")) {
                    o.put("big", true);
                }
                if (o.optString("anchorMonday", "").length() == 0) {
                    o.put("anchorMonday", mondayIso(Calendar.getInstance()));
                }
            }
        } catch (Exception ignored) {
        }
    }

    // ---------------- 日期工具（全部走 java.util.Calendar，API 19 可用） ----------------

    private static Calendar startOfDay(Calendar c) {
        Calendar x = (Calendar) c.clone();
        x.set(Calendar.HOUR_OF_DAY, 0);
        x.set(Calendar.MINUTE, 0);
        x.set(Calendar.SECOND, 0);
        x.set(Calendar.MILLISECOND, 0);
        return x;
    }

    /** 两个日期相差的天数（按自然日算）。 */
    private static long dayDiff(Calendar from, Calendar to) {
        long a = startOfDay(from).getTimeInMillis();
        long b = startOfDay(to).getTimeInMillis();
        return Math.round((b - a) / 86400000.0);
    }

    private static String isoOf(Calendar c) {
        return String.format(Locale.US, "%04d-%02d-%02d",
                c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH));
    }

    private String todayIso() {
        return isoOf(Calendar.getInstance());
    }

    private Calendar tomorrow() {
        Calendar c = Calendar.getInstance();
        c.add(Calendar.DAY_OF_YEAR, 1);
        return c;
    }

    /** 该日期所在周的周一。 */
    private static String mondayIso(Calendar c) {
        Calendar x = startOfDay(c);
        int dow = x.get(Calendar.DAY_OF_WEEK);           // 周日=1 … 周六=7
        int delta = (dow - Calendar.MONDAY + 7) % 7;      // 距离本周一几天
        x.add(Calendar.DAY_OF_YEAR, -delta);
        return isoOf(x);
    }

    /** 解析 "2026-12-25" / "2026/12/25" / "1225"，失败时返回 def。 */
    private static Calendar parseIso(String s, Calendar def) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(def == null ? System.currentTimeMillis() : def.getTimeInMillis());
        c.set(Calendar.HOUR_OF_DAY, 12);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        if (s == null) {
            return c;
        }
        String t = s.trim().replace('/', '-').replace('.', '-');
        if (t.length() == 0) {
            return c;
        }
        try {
            String[] p = t.split("-");
            if (p.length >= 3) {
                c.set(Calendar.YEAR, Integer.parseInt(p[0].trim()));
                c.set(Calendar.MONTH, clamp(Integer.parseInt(p[1].trim()) - 1, 0, 11));
                int dm = clamp(Integer.parseInt(p[2].trim()), 1, 31);
                c.set(Calendar.DAY_OF_MONTH, Math.min(dm, c.getActualMaximum(Calendar.DAY_OF_MONTH)));
            } else {
                String digits = t.replaceAll("[^0-9]", "");
                if (digits.length() == 4) {
                    c.set(Calendar.MONTH, clamp(Integer.parseInt(digits.substring(0, 2)) - 1, 0, 11));
                    c.set(Calendar.DAY_OF_MONTH, clamp(Integer.parseInt(digits.substring(2)), 1, 31));
                }
            }
        } catch (Exception ignored) {
        }
        return c;
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static int daysInMonth(int year, int month0) {
        Calendar c = Calendar.getInstance();
        c.set(year, month0, 1, 12, 0, 0);
        return c.getActualMaximum(Calendar.DAY_OF_MONTH);
    }

    /** 是否形如 yyyy-MM-dd 的合法日期。 */
    private static boolean isIsoDate(String s) {
        if (s == null) {
            return false;
        }
        return s.trim().matches("\\d{4}-\\d{1,2}-\\d{1,2}")
                || s.trim().matches("\\d{4}/\\d{1,2}/\\d{1,2}");
    }

    // ---------------- 时间滚轮 ----------------

    private View buildTimeCard() {
        SoftCard card = new SoftCard(this);
        card.radius(Theme.R_SHEET);
        card.fill(Theme.CARD_HI);

        LinearLayout line = Ui.row(this);
        line.setGravity(Gravity.CENTER);

        hourPicker = new WheelPicker(this);
        hourPicker.setItemHeightDp(34f);
        hourPicker.setItems(hourItems());
        pm = hour >= 12;
        hourIdx = h24 ? hour : (hour % 12 == 0 ? 11 : hour % 12 - 1);
        hourPicker.setSelected(hourIdx, false);
        hourPicker.setOnChange(new WheelPicker.OnChange() {
            @Override
            public void onChanged(int index) {
                hourIdx = index;
                syncHour();
            }
        });
        line.addView(hourPicker, new LinearLayout.LayoutParams(Ui.dp(78),
                LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView colon = Ui.text(this, ":", 36f, Theme.TEXT_DIM, Theme.light());
        colon.setPadding(Ui.dp(4), 0, Ui.dp(4), 0);
        line.addView(colon, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        minutePicker = new WheelPicker(this);
        minutePicker.setItemHeightDp(34f);
        minutePicker.setItems(minuteItems());
        minutePicker.setSelected(minute, false);
        minutePicker.setOnChange(new WheelPicker.OnChange() {
            @Override
            public void onChanged(int index) {
                minute = index;
            }
        });
        line.addView(minutePicker, new LinearLayout.LayoutParams(Ui.dp(78),
                LinearLayout.LayoutParams.WRAP_CONTENT));

        if (!h24) {
            ampmBtn = Ui.text(this, pm ? "下午" : "上午", Theme.T_HEAD, Theme.ACCENT, Theme.medium());
            ampmBtn.setGravity(Gravity.CENTER);
            ampmBtn.setClickable(true);
            ampmBtn.setMinWidth(Ui.dp(56));
            ampmBtn.setMinHeight(Ui.dp(44));
            Ui.pressable(ampmBtn, 12, 0x00000000, Theme.PRESS_OVERLAY);
            Ui.clickable(ampmBtn, new Runnable() {
                @Override
                public void run() {
                    pm = !pm;
                    ampmBtn.setText(pm ? "下午" : "上午");
                    syncHour();
                }
            });
            LinearLayout.LayoutParams alp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                    Ui.dp(44));
            alp.leftMargin = Ui.dp(10);
            line.addView(ampmBtn, alp);
        }

        card.addView(line, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return card;
    }

    private String[] hourItems() {
        String[] out = new String[h24 ? 24 : 12];
        for (int i = 0; i < out.length; i++) {
            out[i] = h24 ? String.format(Locale.US, "%02d", i) : String.valueOf(i + 1);
        }
        return out;
    }

    private String[] minuteItems() {
        String[] out = new String[60];
        for (int i = 0; i < 60; i++) {
            out[i] = String.format(Locale.US, "%02d", i);
        }
        return out;
    }

    private void syncHour() {
        if (h24) {
            hour = hourIdx;
        } else {
            hour = (hourIdx + 1) % 12 + (pm ? 12 : 0);
        }
    }

    // ---------------- 规则区 ----------------

    /** 「规则」标题 + 规则卡片容器 + 「添加规则」按钮。 */
    private void buildRulesBlock() {
        LinearLayout content = page.content();
        TextView h = Ui.text(this, "规则", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        LinearLayout.LayoutParams hp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        hp.leftMargin = Ui.dp(6);
        hp.topMargin = Ui.dp(18);
        hp.bottomMargin = Ui.dp(8);
        content.addView(h, hp);

        rulesCol = Ui.column(this);
        content.addView(rulesCol, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams alp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        alp.topMargin = Ui.dp(4);
        content.addView(buildAddButton(), alp);
    }

    private View buildAddButton() {
        SoftCard card = new SoftCard(this);
        card.radius(Theme.R_CARD);
        card.fill(Theme.CONTROL_BG);
        card.noShadow();
        card.noBorder();
        card.setPadding(Ui.dp(14), 0, Ui.dp(14), 0);

        LinearLayout line = Ui.row(this);
        line.setGravity(Gravity.CENTER);
        View plus = new View(this) {
            @Override
            protected void onDraw(Canvas c) {
                IconDraw.draw(c, IconDraw.PLUS, getWidth() / 2f, getHeight() / 2f,
                        Math.min(getWidth(), getHeight()) * 0.7f, Theme.ACCENT, 2.2f);
            }
        };
        plus.setWillNotDraw(false);
        LinearLayout.LayoutParams plp = Ui.llp(Ui.dp(22), Ui.dp(22));
        plp.rightMargin = Ui.dp(8);
        line.addView(plus, plp);
        line.addView(Ui.text(this, "添加规则", Theme.T_BODY, Theme.ACCENT, Theme.medium()));

        card.addView(line, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.setMinimumHeight(Ui.dp(52));
        Ui.clickable(card, new Runnable() {
            @Override
            public void run() {
                showAddSheet();
            }
        });
        return card;
    }

    /** 重建整个规则列表（结构变化时调用）。 */
    private void rebuildRules() {
        if (rulesCol == null) {
            return;
        }
        ruleTitle = null;
        ruleSub = null;
        expandedCardView = null;
        if (expanded >= rules.size()) {
            expanded = -1;
        }
        rulesCol.removeAllViews();
        if (rules.isEmpty()) {
            TextView t = Ui.text(this, "还没有规则，点下面添加一条", Theme.T_SUB, Theme.TEXT_FAINT,
                    Theme.regular());
            t.setPadding(Ui.dp(6), Ui.dp(4), Ui.dp(6), Ui.dp(8));
            rulesCol.addView(t, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
        }
        for (int i = 0; i < rules.size(); i++) {
            LinearLayout.LayoutParams lp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = Ui.dp(10);
            rulesCol.addView(buildRuleCard(i), lp);
        }
        if (pendingScroll && expandedCardView != null) {
            pendingScroll = false;
            final View target = expandedCardView;
            target.post(new Runnable() {
                @Override
                public void run() {
                    target.requestRectangleOnScreen(
                            new Rect(0, 0, target.getWidth(), target.getHeight()), true);
                }
            });
        }
    }

    /** 一张规则卡片：图标 + 摘要 + 删除按钮，展开时在下方就地插入参数编辑器。 */
    private View buildRuleCard(final int idx) {
        final JSONObject r = rules.get(idx);
        SoftCard card = new SoftCard(this);
        card.radius(Theme.R_CARD);
        card.fill(Theme.CARD);
        card.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(6), Ui.dp(10));

        LinearLayout body = Ui.column(this);

        LinearLayout head = Ui.row(this);
        View icon = iconView(kindIcon(r.optString("kind", "daily")), 26, Theme.TEXT_DIM, 1.6f);
        LinearLayout.LayoutParams ilp = Ui.llp(Ui.dp(26), Ui.dp(26));
        ilp.leftMargin = Ui.dp(4);
        ilp.rightMargin = Ui.dp(12);
        head.addView(icon, ilp);

        LinearLayout texts = Ui.column(this);
        TextView title = Ui.text(this, ruleSummary(r), Theme.T_BODY, Theme.TEXT, Theme.medium());
        TextView sub = Ui.text(this, ruleSub(r), Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        texts.addView(title);
        LinearLayout.LayoutParams slp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = Ui.dp(2);
        texts.addView(sub, slp);
        head.addView(texts, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        head.addView(deleteButton(idx), Ui.llp(Ui.dp(44), Ui.dp(44)));
        body.addView(head, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        if (idx == expanded) {
            ruleTitle = title;
            ruleSub = sub;
            expandedCardView = card;
            View editor = buildRuleEditor(r);
            LinearLayout.LayoutParams elp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            elp.topMargin = Ui.dp(6);
            body.addView(editor, elp);
        }

        card.addView(body, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        Ui.clickable(card, new Runnable() {
            @Override
            public void run() {
                expanded = (expanded == idx) ? -1 : idx;
                rebuildRules();
            }
        });
        return card;
    }

    /** 44dp 触摸区的 × 删除按钮。 */
    private View deleteButton(final int idx) {
        View v = new View(this) {
            @Override
            protected void onDraw(Canvas c) {
                IconDraw.draw(c, IconDraw.CLOSE, getWidth() / 2f, getHeight() / 2f,
                        Ui.dp(14), isPressed() ? Theme.RED : Theme.TEXT_FAINT, 2f);
            }
        };
        v.setWillNotDraw(false);
        v.setClickable(true);
        Ui.pressable(v, 22, 0x00000000, 0x1AFF453A);
        v.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View x) {
                removeRule(idx);
            }
        });
        return v;
    }

    private void removeRule(int idx) {
        if (rules.size() <= 1) {
            Toast2.show(this, "至少保留一条规则");
            return;
        }
        rules.remove(idx);
        expanded = -1;
        rebuildRules();
    }

    /** 在头部的摘要/副标题就地更新，不重建整张卡片。 */
    private void refreshHeader() {
        if (expanded < 0 || expanded >= rules.size()) {
            return;
        }
        JSONObject r = rules.get(expanded);
        if (ruleTitle != null) {
            ruleTitle.setText(ruleSummary(r));
        }
        if (ruleSub != null) {
            ruleSub.setText(ruleSub(r));
        }
    }

    private View iconView(final int icon, final int sizeDp, final int color, final float stroke) {
        View v = new View(this) {
            @Override
            protected void onDraw(Canvas c) {
                IconDraw.draw(c, icon, getWidth() / 2f, getHeight() / 2f,
                        Math.min(getWidth(), getHeight()) * 0.8f, color, stroke);
            }
        };
        v.setWillNotDraw(false);
        return v;
    }

    private int kindIcon(String kind) {
        if ("daily".equals(kind)) {
            return IconDraw.SUN;
        }
        if ("once".equals(kind)) {
            return IconDraw.CLOCK;
        }
        if ("weekdays".equals(kind)) {
            return IconDraw.LIST;
        }
        if ("legalWorkday".equals(kind)) {
            return IconDraw.BOLT;
        }
        if ("legalRestDay".equals(kind)) {
            return IconDraw.MOON;
        }
        if ("bigSmallWeek".equals(kind)) {
            return IconDraw.INTERRUPT;
        }
        if ("shift".equals(kind)) {
            return IconDraw.WAVE;
        }
        if ("interval".equals(kind)) {
            return IconDraw.DOTS;
        }
        if ("monthlyDay".equals(kind)) {
            return IconDraw.ALARM;
        }
        if ("specificDates".equals(kind)) {
            return IconDraw.HEART;
        }
        return IconDraw.ALARM;
    }

    private String kindName(String kind) {
        for (int i = 0; i < KINDS.length; i++) {
            if (KINDS[i].equals(kind)) {
                return KIND_NAMES[i];
            }
        }
        return "规则";
    }

    /** 卡片副标题：种类名 + 是否可调参数。 */
    private String ruleSub(JSONObject r) {
        String kind = r.optString("kind", "daily");
        boolean parametric = "weekdays".equals(kind) || "shift".equals(kind)
                || "interval".equals(kind) || "monthlyDay".equals(kind)
                || "specificDates".equals(kind) || "once".equals(kind)
                || "bigSmallWeek".equals(kind);
        return kindName(kind) + (parametric ? " · 点按调整参数" : " · 无需参数");
    }

    /** 一句话摘要。 */
    private String ruleSummary(JSONObject r) {
        String kind = r.optString("kind", "daily");
        if ("daily".equals(kind)) {
            return "每天";
        }
        if ("legalWorkday".equals(kind)) {
            return "法定工作日";
        }
        if ("legalRestDay".equals(kind)) {
            return "法定休息日";
        }
        if ("once".equals(kind)) {
            Calendar c = parseIso(r.optString("date", ""), null);
            return "仅 " + (c.get(Calendar.MONTH) + 1) + " 月 " + c.get(Calendar.DAY_OF_MONTH) + " 日";
        }
        if ("weekdays".equals(kind)) {
            List<Integer> ds = readDays(r);
            if (ds.isEmpty()) {
                return "未选星期";
            }
            if (ds.size() == 7) {
                return "每天";
            }
            boolean work = ds.size() == 5;
            for (int d = 1; d <= 5; d++) {
                if (work && !ds.contains(d)) {
                    work = false;
                }
            }
            if (work) {
                return "每周一至周五";
            }
            StringBuilder sb = new StringBuilder("每周");
            for (int i = 0; i < ds.size(); i++) {
                if (i > 0) {
                    sb.append("、");
                }
                sb.append("周").append(WEEK_LABELS[ds.get(i) - 1]);
            }
            return sb.toString();
        }
        if ("interval".equals(kind)) {
            return "每 " + Math.max(2, r.optInt("days", 3)) + " 天";
        }
        if ("monthlyDay".equals(kind)) {
            int day = r.optInt("day", 1);
            return day < 0 ? "每月最后一天" : "每月 " + day + " 日";
        }
        if ("specificDates".equals(kind)) {
            JSONArray ds = r.optJSONArray("dates");
            if (ds == null || ds.length() == 0) {
                return "指定日期（空）";
            }
            StringBuilder sb = new StringBuilder("指定 ");
            int shown = 0;
            for (int i = 0; i < ds.length() && shown < 3; i++) {
                String s = ds.optString(i, "").trim();
                if (s.length() == 0) {
                    continue;
                }
                if (shown > 0) {
                    sb.append("、");
                }
                sb.append(dateTokenText(s));
                shown++;
            }
            if (ds.length() > shown) {
                sb.append(" 等 ").append(ds.length()).append(" 个");
            }
            return sb.toString();
        }
        if ("shift".equals(kind)) {
            JSONArray cy = cycleOf(r);
            StringBuilder sb = new StringBuilder("倒班 ");
            for (int i = 0; i < cy.length(); i++) {
                if (i > 0) {
                    sb.append("-");
                }
                sb.append(cycleLabel(cy.optString(i, "off")));
            }
            return sb.toString();
        }
        if ("bigSmallWeek".equals(kind)) {
            return r.optBoolean("big", true) ? "大小周（大周）" : "大小周（小周）";
        }
        return kindName(kind);
    }

    /** "1225" → "12 月 25 日"；"2026-05-01" → "2026-05-01"。 */
    private String dateTokenText(String token) {
        String t = token.trim();
        String digits = t.replaceAll("[^0-9]", "");
        if (!t.contains("-") && !t.contains("/") && digits.length() == 4) {
            int m = clamp(Integer.parseInt(digits.substring(0, 2)), 1, 12);
            int d = clamp(Integer.parseInt(digits.substring(2)), 1, 31);
            return m + " 月 " + d + " 日";
        }
        Calendar c = parseIso(t, null);
        return isoOf(c);
    }

    private List<Integer> readDays(JSONObject r) {
        List<Integer> out = new ArrayList<>();
        JSONArray a = r.optJSONArray("days");
        if (a == null) {
            return out;
        }
        for (int i = 0; i < a.length(); i++) {
            int d = a.optInt(i, 0);
            if (d >= 1 && d <= 7 && !out.contains(d)) {
                out.add(d);
            }
        }
        java.util.Collections.sort(out);
        return out;
    }

    private static String cycleLabel(String v) {
        if ("day".equals(v)) {
            return "白";
        }
        if ("night".equals(v)) {
            return "夜";
        }
        return "休";
    }

    /** 白/夜/休 的中文全称。 */
    private static String cycleName(String v) {
        if ("day".equals(v)) {
            return "白班";
        }
        if ("night".equals(v)) {
            return "夜班";
        }
        return "休息";
    }

    private static JSONArray cycleOf(JSONObject r) {
        JSONArray a = r.optJSONArray("cycle");
        if (a == null) {
            a = new JSONArray();
            try {
                r.put("cycle", a);
            } catch (Exception ignored) {
            }
        }
        return a;
    }

    // ---------------- 参数编辑器 ----------------

    /** 按种类分派到具体的就地编辑器。 */
    private View buildRuleEditor(JSONObject r) {
        String kind = r.optString("kind", "daily");
        if ("weekdays".equals(kind)) {
            return weekdaysEditor(r);
        }
        if ("shift".equals(kind)) {
            return shiftEditor(r);
        }
        if ("interval".equals(kind)) {
            return intervalEditor(r);
        }
        if ("monthlyDay".equals(kind)) {
            return monthlyEditor(r);
        }
        if ("specificDates".equals(kind)) {
            return datesEditor(r);
        }
        if ("once".equals(kind)) {
            return onceEditor(r);
        }
        if ("bigSmallWeek".equals(kind)) {
            return bigWeekEditor(r);
        }
        LinearLayout box = Ui.column(this);
        TextView t = Ui.text(this, "这条规则没有参数，保存后由核心按日历（含调休）计算。",
                Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
        t.setPadding(0, Ui.dp(4), 0, Ui.dp(4));
        box.addView(t);
        return box;
    }

    /** 每周几：7 个圆钮（44dp 触摸区 / 32dp 圆）+ 工作日、周末、每天三个快捷。 */
    private View weekdaysEditor(final JSONObject r) {
        LinearLayout box = Ui.column(this);
        box.setPadding(0, Ui.dp(2), 0, 0);

        final boolean[] sel = new boolean[7];
        for (int d : readDays(r)) {
            sel[d - 1] = true;
        }
        final WeekDot[] dots = new WeekDot[7];

        LinearLayout week = Ui.row(this);
        week.setGravity(Gravity.CENTER);
        for (int i = 0; i < 7; i++) {
            final int idx = i;
            WeekDot d = new WeekDot(this, WEEK_LABELS[i]);
            d.setChecked(sel[i], false);
            d.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    sel[idx] = !sel[idx];
                    dots[idx].setChecked(sel[idx], true);
                    writeDays(r, sel);
                    refreshHeader();
                }
            });
            dots[i] = d;
            LinearLayout.LayoutParams lp = Ui.llp(Ui.dp(44), Ui.dp(44));
            if (i > 0) {
                lp.leftMargin = Ui.dp(1);
            }
            week.addView(d, lp);
        }
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.addView(week, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(hsv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout quick = Ui.row(this);
        quick.setGravity(Gravity.CENTER);
        quick.setPadding(0, Ui.dp(4), 0, 0);
        quick.addView(pill("工作日", new Runnable() {
            @Override
            public void run() {
                applyDays(sel, dots, r, new boolean[]{true, true, true, true, true, false, false});
            }
        }), pillLp(true));
        quick.addView(pill("周末", new Runnable() {
            @Override
            public void run() {
                applyDays(sel, dots, r, new boolean[]{false, false, false, false, false, true, true});
            }
        }), pillLp(true));
        quick.addView(pill("每天", new Runnable() {
            @Override
            public void run() {
                applyDays(sel, dots, r, new boolean[]{true, true, true, true, true, true, true});
            }
        }), pillLp(false));
        box.addView(quick);
        return box;
    }

    private void applyDays(boolean[] sel, WeekDot[] dots, JSONObject r, boolean[] v) {
        for (int i = 0; i < 7; i++) {
            sel[i] = v[i];
            dots[i].setChecked(sel[i], true);
        }
        writeDays(r, sel);
        refreshHeader();
    }

    private void writeDays(JSONObject r, boolean[] sel) {
        JSONArray a = new JSONArray();
        for (int i = 0; i < 7; i++) {
            if (sel[i]) {
                a.put(i + 1);
            }
        }
        try {
            r.put("days", a);
        } catch (Exception ignored) {
        }
    }

    /** 倒班：起始日期 + 周期 chips + 白班/夜班时间。 */
    private View shiftEditor(final JSONObject r) {
        LinearLayout box = Ui.column(this);

        box.addView(sectionLabel("起始日期（第 1 天从这天算起）"));
        final DateRow dateRow = dateRowFor(r, "anchor", r.optString("anchor", todayIso()));
        box.addView(dateRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout quick = Ui.row(this);
        quick.addView(pill("今天", new Runnable() {
            @Override
            public void run() {
                dateRow.setIso(todayIso());
                try {
                    r.put("anchor", dateRow.iso());
                } catch (Exception ignored) {
                }
                refreshHeader();
            }
        }), pillLp(true));
        quick.addView(pill("明天", new Runnable() {
            @Override
            public void run() {
                dateRow.setIso(isoOf(tomorrow()));
                try {
                    r.put("anchor", dateRow.iso());
                } catch (Exception ignored) {
                }
                refreshHeader();
            }
        }), pillLp(false));
        LinearLayout.LayoutParams qlp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        qlp.topMargin = Ui.dp(4);
        box.addView(quick, qlp);

        box.addView(sectionLabel("周期（点方块 白→夜→休 循环）"));

        final LinearLayout chips = Ui.row(this);
        final TextView preview = Ui.text(this, "", Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
        final Runnable[] render = new Runnable[1];
        render[0] = new Runnable() {
            @Override
            public void run() {
                chips.removeAllViews();
                JSONArray cy = cycleOf(r);
                for (int i = 0; i < cy.length(); i++) {
                    final int at = i;
                    LinearLayout.LayoutParams lp = Ui.llp(Ui.dp(44), Ui.dp(44));
                    if (i > 0) {
                        lp.leftMargin = Ui.dp(4);
                    }
                    chips.addView(cell(cy.optString(i, "off"), new Runnable() {
                        @Override
                        public void run() {
                            advanceCycle(r, at);
                            render[0].run();
                            preview.setText(shiftPreview(r));
                            refreshHeader();
                        }
                    }), lp);
                }
                preview.setText(shiftPreview(r));
            }
        };

        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.addView(chips, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout cycleLine = Ui.row(this);
        cycleLine.setGravity(Gravity.CENTER_VERTICAL);
        cycleLine.addView(hsv, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView minus = stepButton("−", new Runnable() {
            @Override
            public void run() {
                JSONArray cy = cycleOf(r);
                if (cy.length() > 1) {
                    cy.remove(cy.length() - 1);
                    render[0].run();
                    refreshHeader();
                }
            }
        });
        TextView plus = stepButton("+", new Runnable() {
            @Override
            public void run() {
                JSONArray cy = cycleOf(r);
                if (cy.length() < 31) {
                    cy.put("off");
                    render[0].run();
                    refreshHeader();
                }
            }
        });
        LinearLayout.LayoutParams mlp = Ui.llp(Ui.dp(44), Ui.dp(44));
        mlp.leftMargin = Ui.dp(6);
        cycleLine.addView(minus, mlp);
        LinearLayout.LayoutParams plp = Ui.llp(Ui.dp(44), Ui.dp(44));
        plp.leftMargin = Ui.dp(4);
        cycleLine.addView(plus, plp);
        box.addView(cycleLine, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams prevLp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        prevLp.topMargin = Ui.dp(6);
        preview.setLineSpacing(Ui.dp(3), 1f);
        box.addView(preview, prevLp);

        box.addView(sectionLabel("白班时间"));
        box.addView(buildShiftTimeRow(r, true));
        box.addView(sectionLabel("夜班时间"));
        box.addView(buildShiftTimeRow(r, false));

        render[0].run();
        return box;
    }

    /** 白班/夜班的 24 小时时间输入（"07:30"）。 */
    private View buildShiftTimeRow(final JSONObject r, final boolean dayShift) {
        String hh = dayShift ? "dayHour" : "nightHour";
        String mm = dayShift ? "dayMinute" : "nightMinute";
        int defH = dayShift ? 7 : 19;
        int defM = dayShift ? 30 : 30;
        EditText et = input("07:30", hhmm(r.optInt(hh, defH), r.optInt(mm, defM)));
        et.setInputType(InputType.TYPE_CLASS_DATETIME | InputType.TYPE_DATETIME_VARIATION_TIME);
        final String keyH = hh;
        final String keyM = mm;
        et.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                int[] hm = parseHHMM(s == null ? "" : s.toString());
                if (hm == null) {
                    return;
                }
                try {
                    r.put(keyH, hm[0]);
                    r.put(keyM, hm[1]);
                } catch (Exception ignored) {
                }
                refreshHeader();
            }
        });
        return et;
    }

    /** 每隔 N 天：2..30 步进 + 起始日期。 */
    private View intervalEditor(final JSONObject r) {
        LinearLayout box = Ui.column(this);

        box.addView(sectionLabel("间隔天数（2-30 天）"));
        final TextView num = Ui.text(this, String.valueOf(Math.max(2, r.optInt("days", 3))),
                Theme.T_HEAD, Theme.TEXT, Theme.medium());
        num.setGravity(Gravity.CENTER);
        LinearLayout step = Ui.row(this);
        step.setGravity(Gravity.CENTER_VERTICAL);
        step.addView(stepButton("−", new Runnable() {
            @Override
            public void run() {
                int v = Math.max(2, r.optInt("days", 3) - 1);
                try {
                    r.put("days", v);
                } catch (Exception ignored) {
                }
                num.setText(String.valueOf(v));
                refreshHeader();
            }
        }), Ui.llp(Ui.dp(44), Ui.dp(44)));
        LinearLayout.LayoutParams nlp = Ui.llp(Ui.dp(64), Ui.dp(44));
        nlp.leftMargin = Ui.dp(6);
        step.addView(num, nlp);
        LinearLayout.LayoutParams plp = Ui.llp(Ui.dp(44), Ui.dp(44));
        plp.leftMargin = Ui.dp(6);
        step.addView(stepButton("+", new Runnable() {
            @Override
            public void run() {
                int v = Math.min(30, r.optInt("days", 3) + 1);
                try {
                    r.put("days", v);
                } catch (Exception ignored) {
                }
                num.setText(String.valueOf(v));
                refreshHeader();
            }
        }), plp);
        box.addView(step);

        box.addView(sectionLabel("起始日期（从这天开始计数）"));
        final DateRow dateRow = dateRowFor(r, "anchor", r.optString("anchor", todayIso()));
        box.addView(dateRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return box;
    }

    /** 每月某日：1..31 滚轮 + 「每月最后一天」开关。 */
    private View monthlyEditor(final JSONObject r) {
        LinearLayout box = Ui.column(this);
        final boolean last = r.optInt("day", 1) < 0;

        String[] items = new String[31];
        for (int i = 0; i < 31; i++) {
            items[i] = (i + 1) + " 日";
        }
        final WheelPicker wheel = new WheelPicker(this);
        wheel.setItemHeightDp(30f);
        wheel.setItems(items);
        wheel.setSelected(clamp(Math.max(1, r.optInt("day", 1)) - 1, 0, 30), false);
        wheel.setOnChange(new WheelPicker.OnChange() {
            @Override
            public void onChanged(int index) {
                try {
                    r.put("day", index + 1);
                } catch (Exception ignored) {
                }
                refreshHeader();
            }
        });
        wheel.setVisibility(last ? View.GONE : View.VISIBLE);
        box.addView(wheel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout lastLine = Ui.row(this);
        lastLine.setMinimumHeight(Ui.dp(52));
        LinearLayout texts = Ui.column(this);
        texts.addView(Ui.text(this, "每月最后一天", Theme.T_BODY, Theme.TEXT, Theme.regular()));
        TextView hint = Ui.text(this, "2 月自动取 28/29 日，不必关心大小月",
                Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
        LinearLayout.LayoutParams hlp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = Ui.dp(2);
        texts.addView(hint, hlp);
        lastLine.addView(texts, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        IOSSwitch lastSwitch = new IOSSwitch(this);
        lastSwitch.setChecked(last, false);
        lastSwitch.setOnCheckedChange(new IOSSwitch.OnCheckedChange() {
            @Override
            public void onChanged(boolean checked) {
                try {
                    r.put("day", checked ? -1 : Math.max(1, wheel.getSelected() + 1));
                } catch (Exception ignored) {
                }
                wheel.setVisibility(checked ? View.GONE : View.VISIBLE);
                refreshHeader();
            }
        });
        LinearLayout.LayoutParams sswlp = Ui.llp(Ui.dp(51), Ui.dp(31));
        sswlp.leftMargin = Ui.dp(10);
        lastLine.addView(lastSwitch, sswlp);
        Ui.clickable(lastLine, new Runnable() {
            @Override
            public void run() {
                lastSwitch.setChecked(!lastSwitch.isChecked());
            }
        });
        LinearLayout.LayoutParams slp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = Ui.dp(2);
        box.addView(lastLine, slp);
        return box;
    }

    /** 指定日期：逗号分隔的多日期文本。 */
    private View datesEditor(final JSONObject r) {
        LinearLayout box = Ui.column(this);
        box.addView(sectionLabel("日期列表（逗号分隔，可混写）"));
        StringBuilder init = new StringBuilder();
        JSONArray ds = r.optJSONArray("dates");
        if (ds != null) {
            for (int i = 0; i < ds.length(); i++) {
                if (init.length() > 0) {
                    init.append(",");
                }
                init.append(ds.optString(i, ""));
            }
        }
        final EditText et = input("1225,0101 或 2026-05-01", init.toString());
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        et.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                JSONArray out = new JSONArray();
                for (String token : splitDates(s == null ? "" : s.toString())) {
                    out.put(token);
                }
                try {
                    r.put("dates", out);
                } catch (Exception ignored) {
                }
                refreshHeader();
            }
        });
        box.addView(et, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(46)));
        TextView tip = Ui.text(this,
                "4 位数字表示每年那一天（1225 = 12 月 25 日）；带年份的只在那一年生效。",
                Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
        tip.setLineSpacing(Ui.dp(2), 1f);
        LinearLayout.LayoutParams tlp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = Ui.dp(6);
        box.addView(tip, tlp);
        return box;
    }

    /** 按逗号切分、去空、去重（保留输入顺序）。 */
    private static List<String> splitDates(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        String norm = text.replace('，', ',').replace(';', ',').replace('；', ',').replace('、', ',');
        for (String part : norm.split(",")) {
            String t = part.trim();
            if (t.length() > 0 && !out.contains(t)) {
                out.add(t);
            }
        }
        return out;
    }

    /** 仅一次：年/月/日选择，默认明天。 */
    private View onceEditor(final JSONObject r) {
        LinearLayout box = Ui.column(this);
        box.addView(sectionLabel("日期"));
        String cur = r.optString("date", "");
        if (!isIsoDate(cur)) {
            cur = isoOf(tomorrow());
            try {
                r.put("date", cur);
            } catch (Exception ignored) {
            }
        }
        final DateRow dateRow = dateRowFor(r, "date", cur);
        box.addView(dateRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return box;
    }

    /** 大小周：大/小周分段 + 锚点周一。 */
    private View bigWeekEditor(final JSONObject r) {
        LinearLayout box = Ui.column(this);

        box.addView(sectionLabel("本周是"));
        SegmentedControl seg = new SegmentedControl(this);
        seg.setItems(new String[]{"大周（周六上班）", "小周（双休）"}, r.optBoolean("big", true) ? 0 : 1);
        seg.setOnSelect(new SegmentedControl.OnSelect() {
            @Override
            public void onSelect(int index) {
                try {
                    r.put("big", index == 0);
                } catch (Exception ignored) {
                }
                refreshHeader();
            }
        });
        box.addView(seg, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        box.addView(sectionLabel("锚点周一（这天所在周按上面设定循环）"));
        // 用长度 1 的数组接住自身引用：匿名内部类不能直接读还没赋值完的局部变量
        final DateRow[] holder = new DateRow[1];
        holder[0] = new DateRow(r.optString("anchorMonday", mondayIso(Calendar.getInstance())),
                new Runnable() {
                    @Override
                    public void run() {
                        // 无论点哪一天，都归一到它所在周的周一
                        Calendar picked = parseIso(holder[0].iso(), null);
                        String mon = mondayIso(picked);
                        try {
                            r.put("anchorMonday", mon);
                        } catch (Exception ignored) {
                        }
                        refreshHeader();
                    }
                });
        final DateRow dateRow = holder[0];
        box.addView(dateRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout quick = Ui.row(this);
        quick.addView(pill("本周", new Runnable() {
            @Override
            public void run() {
                applyMonday(r, dateRow, 0);
            }
        }), pillLp(true));
        quick.addView(pill("下周", new Runnable() {
            @Override
            public void run() {
                applyMonday(r, dateRow, 1);
            }
        }), pillLp(true));
        quick.addView(pill("上周", new Runnable() {
            @Override
            public void run() {
                applyMonday(r, dateRow, -1);
            }
        }), pillLp(false));
        LinearLayout.LayoutParams qlp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        qlp.topMargin = Ui.dp(4);
        box.addView(quick, qlp);
        return box;
    }

    /** 造一个日期行：滚轮一变就把 ISO 日期写回规则的某个字段。 */
    private DateRow dateRowFor(final JSONObject r, final String key, String isoFallback) {
        final DateRow[] holder = new DateRow[1];
        holder[0] = new DateRow(isoFallback, new Runnable() {
            @Override
            public void run() {
                try {
                    r.put(key, holder[0].iso());
                } catch (Exception ignored) {
                }
                refreshHeader();
            }
        });
        return holder[0];
    }

    private void applyMonday(JSONObject r, DateRow dateRow, int weekOffset) {
        Calendar c = Calendar.getInstance();
        c.add(Calendar.WEEK_OF_YEAR, weekOffset);
        String iso = mondayIso(c);
        dateRow.setIso(iso);
        try {
            r.put("anchorMonday", iso);
        } catch (Exception ignored) {
        }
        refreshHeader();
    }

    // ---------------- 编辑器小部件 ----------------

    /** 编辑器里的小节标题。 */
    private TextView sectionLabel(String text) {
        TextView t = Ui.text(this, text, Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        t.setPadding(0, Ui.dp(8), 0, Ui.dp(4));
        return t;
    }

    /** 胶囊快捷按钮（44dp 高）。 */
    private TextView pill(String text, final Runnable r) {
        TextView t = Ui.text(this, text, Theme.T_SUB, Theme.TEXT, Theme.medium());
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(Ui.dp(44));
        t.setPadding(Ui.dp(14), Ui.dp(8), Ui.dp(14), Ui.dp(8));
        Ui.pressable(t, 22, Theme.CONTROL_BG, Theme.CARD_PRESS);
        Ui.clickable(t, r);
        return t;
    }

    private LinearLayout.LayoutParams pillLp(boolean gap) {
        LinearLayout.LayoutParams lp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(44));
        if (gap) {
            lp.rightMargin = Ui.dp(8);
        }
        return lp;
    }

    /** ±  按钮（44dp）。 */
    private TextView stepButton(String text, final Runnable r) {
        TextView t = Ui.text(this, text, Theme.T_HEAD, Theme.TEXT, Theme.medium());
        t.setGravity(Gravity.CENTER);
        Ui.pressable(t, 14, Theme.CONTROL_BG, Theme.CARD_PRESS);
        Ui.clickable(t, r);
        return t;
    }

    /** 周期格：44dp 触摸区，内部 32dp 圆角块。 */
    private View cell(String value, final Runnable onClick) {
        final String v = value;
        View view = new View(this) {
            private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

            @Override
            protected void onDraw(Canvas c) {
                float cx = getWidth() / 2f;
                float cy = getHeight() / 2f;
                int fill;
                int fg;
                if ("day".equals(v)) {
                    fill = Theme.alpha(Theme.ACCENT, 0.24f);
                    fg = Theme.ACCENT;
                } else if ("night".equals(v)) {
                    fill = Theme.alpha(Theme.PURPLE, 0.24f);
                    fg = Theme.PURPLE;
                } else {
                    fill = Theme.CONTROL_BG;
                    fg = Theme.TEXT_DIM;
                }
                if (isPressed()) {
                    fill = Theme.mix(fill, Theme.TEXT, 0.12f);
                }
                p.setStyle(Paint.Style.FILL);
                p.setColor(fill);
                c.drawRoundRect(Ui.rect(cx - Ui.dp(16), cy - Ui.dp(16), cx + Ui.dp(16),
                        cy + Ui.dp(16)), Ui.dp(11), Ui.dp(11), p);

                p.setTextAlign(Paint.Align.CENTER);
                p.setTextSize(Theme.sp(13));
                p.setTypeface(Theme.medium());
                p.setColor(fg);
                Paint.FontMetrics fm = p.getFontMetrics();
                c.drawText(cycleLabel(v), cx, cy - (fm.ascent + fm.descent) / 2f, p);
                p.setTextAlign(Paint.Align.LEFT);
            }
        };
        view.setWillNotDraw(false);
        view.setClickable(true);
        view.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View x) {
                onClick.run();
            }
        });
        return view;
    }

    /** 周期格点一下：白 → 夜 → 休 → 白。 */
    private void advanceCycle(JSONObject r, int at) {
        JSONArray cy = cycleOf(r);
        String v = cy.optString(at, "off");
        String next = "day";
        if ("day".equals(v)) {
            next = "night";
        } else if ("night".equals(v)) {
            next = "off";
        }
        try {
            cy.put(at, next);
        } catch (Exception ignored) {
        }
    }

    /** 周期长度 + 今天落在第几天 + 白/夜班时间。 */
    private String shiftPreview(JSONObject r) {
        JSONArray cy = cycleOf(r);
        int n = cy.length();
        StringBuilder sb = new StringBuilder("周期 ").append(n).append(" 天");
        if (n > 0) {
            Calendar anchor = parseIso(r.optString("anchor", todayIso()), null);
            long diff = dayDiff(anchor, Calendar.getInstance());
            int idx = (int) (((diff % n) + n) % n);
            sb.append(" · 今天第 ").append(idx + 1).append(" 天：").append(cycleName(cy.optString(idx, "off")));
        }
        sb.append("\n白班 ").append(hhmm(r.optInt("dayHour", 7), r.optInt("dayMinute", 30)))
                .append(" · 夜班 ").append(hhmm(r.optInt("nightHour", 19), r.optInt("nightMinute", 30)));
        return sb.toString();
    }

    private static String hhmm(int h, int m) {
        return String.format(Locale.US, "%02d:%02d", clamp(h, 0, 23), clamp(m, 0, 59));
    }

    /** 解析 "7:30" / "07:30" / "0730" / "7点30"，失败返回 null。 */
    private static int[] parseHHMM(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim().replace("：", ":").replace("点", ":").replace("分", "");
        if (t.length() == 0) {
            return null;
        }
        try {
            String hh;
            String mm;
            if (t.contains(":")) {
                String[] p = t.split(":");
                hh = p[0].trim();
                mm = p.length > 1 ? p[1].trim() : "0";
            } else if (t.length() <= 2) {
                hh = t;
                mm = "0";
            } else {
                hh = t.substring(0, t.length() - 2);
                mm = t.substring(t.length() - 2);
            }
            int h = Integer.parseInt(hh.replaceAll("[^0-9]", ""));
            int m = Integer.parseInt(mm.replaceAll("[^0-9]", ""));
            if (h < 0 || h > 23 || m < 0 || m > 59) {
                return null;
            }
            return new int[]{h, m};
        } catch (Exception e) {
            return null;
        }
    }

    /** 统一的输入框样式（无系统底板，深色圆角）。 */
    private EditText input(String hint, String value) {
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setHint(hint);
        et.setText(value);
        et.setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.sp(Theme.T_BODY));
        et.setTextColor(Theme.TEXT);
        et.setHintTextColor(Theme.TEXT_FAINT);
        et.setBackground(null);
        Ui.bg(et, Ui.round(Theme.CONTROL_BG, 12));
        et.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10));
        et.setMinHeight(Ui.dp(44));
        return et;
    }

    /** 年/月/日三滚轮横排的日期选择器。 */
    private class DateRow extends LinearLayout {
        private final WheelPicker wy;
        private final WheelPicker wm;
        private final WheelPicker wd;
        private final int y0;
        private final Runnable onChange;

        DateRow(String isoDate, final Runnable cb) {
            super(AlarmEditActivity.this);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            this.onChange = cb;
            this.y0 = Calendar.getInstance().get(Calendar.YEAR) - 1;

            String[] years = new String[8];
            for (int i = 0; i < years.length; i++) {
                years[i] = (y0 + i) + " 年";
            }
            String[] months = new String[12];
            for (int i = 0; i < 12; i++) {
                months[i] = (i + 1) + " 月";
            }
            Calendar init = parseIso(isoDate, Calendar.getInstance());

            wy = mk(years, init.get(Calendar.YEAR) - y0);
            wm = mk(months, init.get(Calendar.MONTH));
            wd = mk(dayItems(year(), month()), init.get(Calendar.DAY_OF_MONTH) - 1);

            addView(wy, wheelLp(true));
            addView(wm, wheelLp(false));
            addView(wd, wheelLp(false));
        }

        private LinearLayout.LayoutParams wheelLp(boolean first) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (!first) {
                lp.leftMargin = Ui.dp(6);
            }
            return lp;
        }

        private WheelPicker mk(String[] items, int sel) {
            WheelPicker w = new WheelPicker(AlarmEditActivity.this);
            w.setItemHeightDp(30f);
            w.setItems(items);
            w.setSelected(Math.max(0, sel), false);
            w.setOnChange(new WheelPicker.OnChange() {
                @Override
                public void onChanged(int index) {
                    sync();
                }
            });
            return w;
        }

        private String[] dayItems(int year, int month0) {
            int n = daysInMonth(year, month0);
            String[] out = new String[n];
            for (int i = 0; i < n; i++) {
                out[i] = (i + 1) + " 日";
            }
            return out;
        }

        int year() {
            return y0 + wy.getSelected();
        }

        int month() {
            return wm.getSelected();
        }

        /** 年/月变了要重算当月天数，并把日轮的选择夹回合法范围。 */
        private void sync() {
            int maxDay = daysInMonth(year(), month());
            int sel = Math.min(wd.getSelected(), maxDay - 1);
            wd.setItems(dayItems(year(), month()));
            wd.setSelected(Math.max(0, sel), false);
            if (onChange != null) {
                onChange.run();
            }
        }

        String iso() {
            return String.format(Locale.US, "%04d-%02d-%02d", year(), month() + 1,
                    Math.min(wd.getSelected() + 1, daysInMonth(year(), month())));
        }

        void setIso(String s) {
            Calendar c = parseIso(s, Calendar.getInstance());
            wy.setSelected(clamp(c.get(Calendar.YEAR) - y0, 0, 7), false);
            wm.setSelected(c.get(Calendar.MONTH), false);
            wd.setItems(dayItems(year(), month()));
            wd.setSelected(clamp(c.get(Calendar.DAY_OF_MONTH) - 1, 0,
                    daysInMonth(year(), month()) - 1), false);
        }
    }

    // ---------------- 添加规则面板 ----------------

    /** 自绘底部面板：10 种规则，每条两行（名称 + 一句人话解释）。 */
    private void showAddSheet() {
        SoftCard sheet = new SoftCard(this);
        sheet.radius(Theme.R_SHEET);
        sheet.fill(Theme.CARD_HI);
        sheet.setPadding(Ui.dp(8), Ui.dp(14), Ui.dp(8), Ui.dp(8));

        LinearLayout col = Ui.column(this);
        TextView head = Ui.text(this, "添加规则", Theme.T_HEAD, Theme.TEXT, Theme.medium());
        head.setPadding(Ui.dp(12), 0, 0, Ui.dp(10));
        col.addView(head);

        final Dialog dlg = bottomSheet(sheet);

        LinearLayout rows = Ui.column(this);
        for (int i = 0; i < KINDS.length; i++) {
            final String kind = KINDS[i];
            rows.addView(sheetRow(KIND_ICON_OF(i), KIND_NAMES[i], KIND_TIPS[i], new Runnable() {
                @Override
                public void run() {
                    addRule(kind);
                    dlg.dismiss();
                }
            }));
        }
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        sv.addView(rows, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.6f);
        int wantH = Ui.dp(60) * KINDS.length;
        col.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                Math.min(maxH, wantH)));

        TextView cancel = Ui.text(this, "取消", Theme.T_BODY, Theme.TEXT_DIM, Theme.medium());
        cancel.setGravity(Gravity.CENTER);
        cancel.setMinHeight(Ui.dp(48));
        Ui.pressable(cancel, 14, 0x00000000, Theme.PRESS_OVERLAY);
        Ui.clickable(cancel, new Runnable() {
            @Override
            public void run() {
                dlg.dismiss();
            }
        });
        LinearLayout.LayoutParams clp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(48));
        clp.topMargin = Ui.dp(4);
        col.addView(cancel, clp);

        sheet.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dlg.show();
    }

    private int KIND_ICON_OF(int i) {
        return kindIcon(KINDS[i]);
    }

    /** 面板里的一行：图标 + 名称 + 解释，56dp 高。 */
    private View sheetRow(int icon, String name, String tip, final Runnable r) {
        LinearLayout line = Ui.row(this);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setMinimumHeight(Ui.dp(56));
        line.setPadding(Ui.dp(12), Ui.dp(8), Ui.dp(12), Ui.dp(8));
        Ui.pressable(line, 14, 0x00000000, Theme.PRESS_OVERLAY);

        LinearLayout.LayoutParams ilp = Ui.llp(Ui.dp(24), Ui.dp(24));
        ilp.rightMargin = Ui.dp(14);
        line.addView(iconView(icon, 24, Theme.TEXT_DIM, 1.6f), ilp);

        LinearLayout texts = Ui.column(this);
        texts.addView(Ui.text(this, name, Theme.T_BODY, Theme.TEXT, Theme.medium()));
        TextView t = Ui.text(this, tip, Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
        LinearLayout.LayoutParams tlp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = Ui.dp(2);
        texts.addView(t, tlp);
        line.addView(texts, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Ui.clickable(line, r);
        return line;
    }

    /** 透明窗底 + 贴底圆角卡片。 */
    private Dialog bottomSheet(View content) {
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        FrameLayout wrap = new FrameLayout(this);
        wrap.setPadding(Ui.dp(12), 0, Ui.dp(12), Ui.dp(12) + navBarHeight());
        wrap.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        d.setContentView(wrap);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0x00000000));
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = WindowManager.LayoutParams.MATCH_PARENT;
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            lp.gravity = Gravity.BOTTOM;
            lp.dimAmount = 0.55f;
            w.setAttributes(lp);
        }
        return d;
    }

    private int navBarHeight() {
        try {
            int id = getResources().getIdentifier("navigation_bar_height", "dimen", "android");
            return id > 0 ? getResources().getDimensionPixelSize(id) : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 按种类造一条默认规则并展开它。 */
    private void addRule(String kind) {
        JSONObject o = Alarm.rule(kind);
        try {
            if ("once".equals(kind)) {
                o.put("date", isoOf(tomorrow()));
            } else if ("weekdays".equals(kind)) {
                JSONArray a = new JSONArray();
                for (int d = 1; d <= 5; d++) {
                    a.put(d);
                }
                o.put("days", a);
            } else if ("interval".equals(kind)) {
                o.put("days", 3);
                o.put("anchor", todayIso());
            } else if ("monthlyDay".equals(kind)) {
                o.put("day", 1);
            } else if ("specificDates".equals(kind)) {
                o.put("dates", new JSONArray());
            } else if ("shift".equals(kind)) {
                o.put("anchor", todayIso());
                JSONArray cy = new JSONArray();
                cy.put("day");
                cy.put("day");
                cy.put("night");
                cy.put("night");
                cy.put("off");
                cy.put("off");
                o.put("cycle", cy);
                o.put("dayHour", 7);
                o.put("dayMinute", 30);
                o.put("nightHour", 19);
                o.put("nightMinute", 30);
            } else if ("bigSmallWeek".equals(kind)) {
                o.put("big", true);
                o.put("anchorMonday", mondayIso(Calendar.getInstance()));
            }
        } catch (Exception ignored) {
        }
        rules.add(o);
        expanded = rules.size() - 1;
        pendingScroll = true;
        rebuildRules();
    }

    // ---------------- 其他表单项 ----------------

    private void buildForm() {
        SettingsSection sec = page.section("闹钟设置");

        // 标签
        SettingsRow labelRow = sec.row(IconDraw.TEXT, "标签", null, false);
        labelInput = new EditText(this);
        labelInput.setText(editing == null ? "闹钟" : editing.label);
        labelInput.setHint("闹钟");
        labelInput.setSingleLine(true);
        labelInput.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        labelInput.setInputType(InputType.TYPE_CLASS_TEXT);
        labelInput.setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.sp(Theme.T_BODY));
        labelInput.setTextColor(Theme.TEXT);
        labelInput.setHintTextColor(Theme.TEXT_FAINT);
        labelInput.setPadding(0, 0, 0, 0);
        labelInput.setBackground(null);
        labelRow.right(labelInput);
        labelInput.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(190), Ui.dp(44)));

        // 铃声（系统闹钟 / 通知音 / 静音，点按循环）
        ringRow = sec.valueRow(IconDraw.BELL, "铃声", ringName(ringtone), new Runnable() {
            @Override
            public void run() {
                ringtone = nextRing(ringtone);
                ringRow.value(ringName(ringtone));
            }
        });

        // 震动
        sec.switchRow(IconDraw.WAVE, "震动", "响铃时同时震动", vibrate,
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        vibrate = checked;
                    }
                });

        // 渐强
        fadeRow = sec.valueRow(IconDraw.VOLUME, "渐强", fadeName(fadeSec), new Runnable() {
            @Override
            public void run() {
                fadeSec = nextOf(FADE_LIST, fadeSec);
                fadeRow.value(fadeName(fadeSec));
            }
        });

        // 贪睡
        snoozeRow = sec.valueRow(IconDraw.CLOCK, "贪睡", snoozeMin + " 分钟", new Runnable() {
            @Override
            public void run() {
                snoozeMin = nextOf(SNOOZE_LIST, snoozeMin);
                snoozeRow.value(snoozeMin + " 分钟");
            }
        });

        // 播报天气
        sec.switchRow(IconDraw.WEATHER_CLOUD, "播报天气", "响铃时用语音播报今日天气", speakWeather,
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        speakWeather = checked;
                    }
                });

        // 最长响铃
        maxRingRow = sec.valueRow(IconDraw.STOP, "最长响铃", maxRingName(maxRingSec), new Runnable() {
            @Override
            public void run() {
                maxRingSec = nextOf(MAXRING_LIST, maxRingSec);
                maxRingRow.value(maxRingName(maxRingSec));
            }
        });

        // 跳过下一次
        sec.switchRow(IconDraw.BELL, "跳过下一次", "本次不响，下次照常", skipNext,
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        skipNext = checked;
                    }
                });
    }

    private String ringName(String key) {
        for (int i = 0; i < RING_KEYS.length; i++) {
            if (RING_KEYS[i].equals(key)) {
                return RING_NAMES[i];
            }
        }
        return RING_NAMES[0];
    }

    private String nextRing(String key) {
        for (int i = 0; i < RING_KEYS.length; i++) {
            if (RING_KEYS[i].equals(key)) {
                return RING_KEYS[(i + 1) % RING_KEYS.length];
            }
        }
        return RING_KEYS[0];
    }

    private String fadeName(int v) {
        return v <= 0 ? "关闭" : v + " 秒";
    }

    private String maxRingName(int v) {
        for (int i = 0; i < MAXRING_LIST.length; i++) {
            if (MAXRING_LIST[i] == v) {
                return MAXRING_NAMES[i];
            }
        }
        return MAXRING_NAMES[2];
    }

    private static int nextOf(int[] arr, int cur) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] == cur) {
                return arr[(i + 1) % arr.length];
            }
        }
        return arr[0];
    }

    private void buildDelete() {
        if (editing == null) {
            page.note("新建的闹钟默认开启；保存后会立即排入下一次响铃。");
            return;
        }
        TextView del = Ui.text(this, "删除闹钟", Theme.T_BODY, Theme.RED, Theme.medium());
        del.setGravity(Gravity.CENTER);
        del.setClickable(true);
        Ui.pressable(del, 14, 0x00000000, 0x1AFF453A);
        Ui.clickable(del, new Runnable() {
            @Override
            public void run() {
                confirmDelete();
            }
        });
        LinearLayout.LayoutParams lp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(48));
        lp.topMargin = Ui.dp(18);
        lp.bottomMargin = Ui.dp(28);
        page.content().addView(del, lp);
    }

    // ---------------- 保存 / 删除 ----------------

    private void save() {
        if (rules.isEmpty()) {
            Toast2.show(this, "至少保留一条规则");
            return;
        }
        JSONArray out = new JSONArray();
        for (JSONObject r : rules) {
            JSONObject fixed = finalizeRule(r);
            if (fixed == null) {
                return;      // finalizeRule 已经给出具体提示
            }
            out.put(fixed);
        }

        Alarm a = editing != null ? editing.copy() : new Alarm();
        a.hour = hour;
        a.minute = minute;
        a.rules = out;
        // 规则是唯一真相，清掉旧字段避免核心走兼容分支
        a.repeat = new int[0];
        String label = labelInput == null ? "" : labelInput.getText().toString().trim();
        a.label = label.length() == 0 ? "闹钟" : label;
        a.ringtone = ringtone;
        a.vibrate = vibrate;
        a.fadeSec = fadeSec;
        a.snoozeMin = snoozeMin;
        a.speakWeather = speakWeather;
        a.maxRingSec = maxRingSec;
        a.skipNext = skipNext;
        if (editing == null) {
            a.enabled = true;
        }
        AlarmStore.save(this, a);
        finish();
    }

    /** 校验并规整一条规则；不合法时提示并返回 null。 */
    private JSONObject finalizeRule(JSONObject r) {
        String kind = r.optString("kind", "daily");
        JSONObject o = new JSONObject();
        try {
            o.put("kind", kind);
            if ("daily".equals(kind) || "legalWorkday".equals(kind) || "legalRestDay".equals(kind)) {
                return o;
            }
            if ("once".equals(kind)) {
                String d = r.optString("date", "");
                if (!isIsoDate(d)) {
                    Toast2.show(this, "「仅一次」需要选择具体日期");
                    return null;
                }
                o.put("date", d.replace('/', '-'));
                return o;
            }
            if ("weekdays".equals(kind)) {
                List<Integer> ds = readDays(r);
                if (ds.isEmpty()) {
                    Toast2.show(this, "星期规则至少要选一天");
                    return null;
                }
                JSONArray a = new JSONArray();
                for (int d : ds) {
                    a.put(d);
                }
                o.put("days", a);
                return o;
            }
            if ("interval".equals(kind)) {
                String anchor = r.optString("anchor", "");
                if (!isIsoDate(anchor)) {
                    anchor = todayIso();
                }
                o.put("days", clamp(r.optInt("days", 3), 2, 30));
                o.put("anchor", anchor.replace('/', '-'));
                return o;
            }
            if ("monthlyDay".equals(kind)) {
                int day = r.optInt("day", 1);
                o.put("day", day < 0 ? -1 : clamp(day, 1, 31));
                return o;
            }
            if ("specificDates".equals(kind)) {
                JSONArray out = new JSONArray();
                JSONArray ds = r.optJSONArray("dates");
                if (ds != null) {
                    for (int i = 0; i < ds.length(); i++) {
                        for (String token : splitDates(ds.optString(i, ""))) {
                            out.put(token);
                        }
                    }
                }
                if (out.length() == 0) {
                    Toast2.show(this, "指定日期不能为空");
                    return null;
                }
                o.put("dates", out);
                return o;
            }
            if ("shift".equals(kind)) {
                JSONArray cy = cycleOf(r);
                JSONArray out = new JSONArray();
                boolean hasWork = false;
                for (int i = 0; i < cy.length() && out.length() < 31; i++) {
                    String v = cy.optString(i, "off");
                    if (!"day".equals(v) && !"night".equals(v)) {
                        v = "off";
                    } else {
                        hasWork = true;
                    }
                    out.put(v);
                }
                if (out.length() == 0) {
                    Toast2.show(this, "倒班周期至少要有一天");
                    return null;
                }
                if (!hasWork) {
                    Toast2.show(this, "倒班周期至少要有一天白班或夜班");
                    return null;
                }
                String anchor = r.optString("anchor", "");
                if (!isIsoDate(anchor)) {
                    anchor = todayIso();
                }
                o.put("anchor", anchor.replace('/', '-'));
                o.put("cycle", out);
                o.put("dayHour", clamp(r.optInt("dayHour", 7), 0, 23));
                o.put("dayMinute", clamp(r.optInt("dayMinute", 30), 0, 59));
                o.put("nightHour", clamp(r.optInt("nightHour", 19), 0, 23));
                o.put("nightMinute", clamp(r.optInt("nightMinute", 30), 0, 59));
                return o;
            }
            if ("bigSmallWeek".equals(kind)) {
                o.put("big", r.optBoolean("big", true));
                String mon = r.optString("anchorMonday", "");
                if (!isIsoDate(mon)) {
                    mon = mondayIso(Calendar.getInstance());
                }
                o.put("anchorMonday", mon.replace('/', '-'));
                return o;
            }
        } catch (Exception ignored) {
        }
        return o;
    }

    private void confirmDelete() {
        if (editing == null) {
            finish();
            return;
        }
        final String id = editing.id;
        String name = editing.label == null || editing.label.length() == 0 ? "闹钟" : editing.label;
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("删除闹钟")
                .setMessage("「" + name + "」删除后不可恢复。")
                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dia, int which) {
                        AlarmStore.delete(AlarmEditActivity.this, id);
                        finish();
                    }
                })
                .setNegativeButton("取消", null)
                .create();
        d.show();
        try {
            d.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(Theme.RED);
            d.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(Theme.TEXT_DIM);
        } catch (Throwable ignored) {
        }
    }

    /** 星期圆钮：外框 44dp 触摸区，内部 32dp 视觉圆。 */
    private static class WeekDot extends View {

        private final String label;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean on;

        WeekDot(android.content.Context c, String label) {
            super(c);
            this.label = label;
            setClickable(true);
        }

        void setChecked(boolean v, boolean animate) {
            on = v;
            if (animate) {
                animate().scaleX(v ? 1.08f : 1f).scaleY(v ? 1.08f : 1f)
                        .setDuration(Theme.DUR_FAST)
                        .withEndAction(new Runnable() {
                            @Override
                            public void run() {
                                animate().scaleX(1f).scaleY(1f)
                                        .setDuration(Theme.DUR_FAST).start();
                            }
                        }).start();
            }
            invalidate();
        }

        @Override
        protected void onMeasure(int w, int h) {
            setMeasuredDimension(Ui.dp(44), Ui.dp(44));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            p.setStyle(Paint.Style.FILL);
            int base = on ? Theme.ACCENT : Theme.CONTROL_BG;
            if (isPressed()) {
                base = on ? Theme.mix(Theme.ACCENT, 0xFF000000, 0.22f) : Theme.CARD_PRESS;
            }
            p.setColor(base);
            canvas.drawCircle(cx, cy, Ui.dp(16), p);

            p.setTextAlign(Paint.Align.CENTER);
            p.setTextSize(Theme.sp(13));
            p.setTypeface(on ? Theme.medium() : Theme.regular());
            p.setColor(on ? 0xFFFFFFFF : Theme.TEXT_DIM);
            Paint.FontMetrics fm = p.getFontMetrics();
            canvas.drawText(label, cx, cy - (fm.ascent + fm.descent) / 2f, p);
            p.setTextAlign(Paint.Align.LEFT);
        }
    }
}
