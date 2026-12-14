package com.xiaozhi.speaker.ui.alarm;

import android.app.Activity;
import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.xiaozhi.speaker.data.Alarm;
import com.xiaozhi.speaker.data.AlarmStore;
import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.service.SpeakerService;
import com.xiaozhi.speaker.ui.kit.IconDraw;
import com.xiaozhi.speaker.ui.kit.IOSSwitch;
import com.xiaozhi.speaker.ui.kit.SoftCard;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Toast2;
import com.xiaozhi.speaker.ui.kit.Toolbar;
import com.xiaozhi.speaker.ui.kit.Ui;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/**
 * 闹钟列表页：闹钟卡片（时间 + 规则描述 + 下次响铃）+ 开关 + 长按操作 + 底部节假日数据状态卡。
 *
 * <p>规则描述与下次触发时间全部来自 Rust 核心（{@link AlarmStore#nextInfo}），
 * 页面只负责排版，不自行判断节假日。
 */
public class AlarmListActivity extends Activity {

    private static final String[] WEEK_NAMES = {"周日", "周一", "周二", "周三", "周四", "周五", "周六"};

    private FrameLayout root;
    private LinearLayout page;
    private LinearLayout listCol;
    private View emptyBox;
    private ScrollView scroll;
    private boolean h24 = true;

    private SoftCard holidayCard;
    private TextView holidayText;
    private TextView updateBtn;
    private boolean updating = false;

    private final Handler ui = new Handler(Looper.getMainLooper());

    /** 更新节假日期间补刷两次：核心的 holiday_refresh 是异步的。 */
    private final Runnable pollHoliday = new Runnable() {
        @Override
        public void run() {
            refreshHoliday();
        }
    };

    private final Runnable pollDone = new Runnable() {
        @Override
        public void run() {
            updating = false;
            restoreUpdateBtn();
            refreshHoliday();
        }
    };

    /** 监听核心事件：holiday_refresh 的 cmd_result 回来后刷新状态卡。 */
    private final BroadcastReceiver eventRx = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (i == null) {
                return;
            }
            String type = i.getStringExtra("type");
            if (!"cmd_result".equals(type)) {
                return;
            }
            String cmd = i.getStringExtra("cmd");
            if (cmd != null && cmd.contains("holiday")) {
                updating = false;
                restoreUpdateBtn();
                refreshHoliday();
            }
        }
    };

    private boolean registered = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Theme.apply(this);
        Theme.applySystemBars(this);
        setContentView(buildRoot());
    }

    @Override
    protected void onStart() {
        super.onStart();
        registerEvent();
    }

    @Override
    protected void onStop() {
        unregisterEvent();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(pollHoliday);
        ui.removeCallbacks(pollDone);
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从编辑页返回后全量刷新：all() 会重新排期并回填 nextAtMs
        h24 = Prefs.getBool(this, "ui.clock24h", true);
        rebuild();
        refreshHoliday();
    }

    private void registerEvent() {
        if (registered) {
            return;
        }
        IntentFilter f = new IntentFilter(SpeakerService.ACTION_EVENT);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(eventRx, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(eventRx, f);
            }
            registered = true;
        } catch (Throwable ignored) {
            // 注册失败（ROM 限制）时仍靠轮询刷新
        }
    }

    private void unregisterEvent() {
        if (!registered) {
            return;
        }
        try {
            unregisterReceiver(eventRx);
        } catch (Throwable ignored) {
        }
        registered = false;
    }

    // ---------------- 骨架 ----------------

    private View buildRoot() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Theme.BG);

        page = Ui.column(this);
        page.setBackgroundColor(Theme.BG);
        page.setPadding(0, statusBarHeight(), 0, navBarHeight());
        root.addView(page, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        Toolbar toolbar = new Toolbar(this, "闹钟");
        page.addView(toolbar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(56)));

        // 列表区：滚动列表 + 居中空态 + 右下悬浮加号，三者叠在一起
        FrameLayout area = new FrameLayout(this);
        page.addView(area, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setFillViewport(false);
        listCol = Ui.column(this);
        listCol.setPadding(Ui.dp(Theme.PAGE_PAD), Ui.dp(4), Ui.dp(Theme.PAGE_PAD), Ui.dp(96));
        scroll.addView(listCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        area.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        emptyBox = buildEmpty();
        FrameLayout.LayoutParams elp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        elp.gravity = Gravity.CENTER;
        area.addView(emptyBox, elp);

        FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(Ui.dp(56), Ui.dp(56));
        flp.gravity = Gravity.END | Gravity.BOTTOM;
        flp.rightMargin = Ui.dp(22);
        flp.bottomMargin = Ui.dp(18);
        area.addView(buildFab(), flp);

        // 底部固定：节假日数据状态
        LinearLayout wrap = Ui.column(this);
        wrap.setPadding(Ui.dp(Theme.PAGE_PAD), Ui.dp(6), Ui.dp(Theme.PAGE_PAD), Ui.dp(14));
        wrap.addView(buildHolidayCard());
        page.addView(wrap, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return root;
    }

    private View buildEmpty() {
        LinearLayout box = Ui.column(this);
        box.setGravity(Gravity.CENTER_HORIZONTAL);

        View icon = new View(this) {
            @Override
            protected void onDraw(Canvas canvas) {
                IconDraw.draw(canvas, IconDraw.ALARM, getWidth() / 2f, getHeight() / 2f,
                        Ui.dp(52), Theme.TEXT_FAINT, 1.4f);
            }
        };
        icon.setWillNotDraw(false);
        box.addView(icon, new LinearLayout.LayoutParams(Ui.dp(64), Ui.dp(64)));

        TextView t1 = Ui.text(this, "还没有闹钟", Theme.T_HEAD, Theme.TEXT_DIM, Theme.medium());
        t1.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams l1 = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        l1.topMargin = Ui.dp(16);
        box.addView(t1, l1);

        TextView t2 = Ui.text(this, "点右下角添加，可选倒班、大小周、法定工作日…",
                Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
        t2.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams l2 = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        l2.topMargin = Ui.dp(6);
        box.addView(t2, l2);
        return box;
    }

    /** 56dp 圆形加号钮：21+ 用 elevation 阴影，19 手绘柔和光晕。 */
    private View buildFab() {
        View fab = new View(this) {
            private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

            @Override
            protected void onDraw(Canvas canvas) {
                float r = Math.min(getWidth(), getHeight()) / 2f;
                float cx = getWidth() / 2f;
                float cy = getHeight() / 2f;
                if (Build.VERSION.SDK_INT < 21) {
                    p.setStyle(Paint.Style.FILL);
                    for (int i = 3; i >= 1; i--) {
                        p.setColor(Theme.alpha(0xFF000000, 0.10f));
                        canvas.drawCircle(cx, cy, r - Ui.dp(2) + Ui.dp(i * 1.4f), p);
                    }
                }
                p.setStyle(Paint.Style.FILL);
                p.setColor(isPressed() ? Theme.mix(Theme.ACCENT, 0xFF000000, 0.18f) : Theme.ACCENT);
                canvas.drawCircle(cx, cy, r - Ui.dp(2), p);
                IconDraw.draw(canvas, IconDraw.PLUS, cx, cy, Ui.dp(24), 0xFFFFFFFF, 2.2f);
            }
        };
        fab.setWillNotDraw(false);
        fab.setClickable(true);
        if (Build.VERSION.SDK_INT >= 21) {
            fab.setElevation(Ui.dp(6));
        }
        fab.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openEdit(null);
            }
        });
        return fab;
    }

    // ---------------- 列表 ----------------

    private void rebuild() {
        if (listCol == null) {
            return;
        }
        listCol.removeAllViews();
        List<Alarm> all = AlarmStore.all(this);
        long now = System.currentTimeMillis();
        for (Alarm a : all) {
            JSONObject info = AlarmStore.nextInfo(this, a, now);
            LinearLayout.LayoutParams lp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = Ui.dp(12);
            listCol.addView(buildCard(a, info), lp);
        }
        boolean empty = all.isEmpty();
        emptyBox.setVisibility(empty ? View.VISIBLE : View.GONE);
        scroll.setVisibility(empty ? View.INVISIBLE : View.VISIBLE);
    }

    /** 一张闹钟卡片：大号时间（+跳过标签）/ 规则描述 / 下次响铃 / 右侧开关。 */
    private View buildCard(final Alarm a, JSONObject info) {
        SoftCard card = new SoftCard(this);
        card.radius(Theme.R_CARD);

        LinearLayout line = Ui.row(this);
        line.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout left = Ui.column(this);

        LinearLayout timeLine = Ui.row(this);
        final TextView time = Ui.text(this, a.timeText(h24), 34f,
                a.enabled ? Theme.TEXT : Theme.TEXT_DIM, Theme.light());
        timeLine.addView(time);
        if (a.skipNext) {
            TextView tag = Ui.text(this, "跳过", Theme.T_TINY, Theme.ORANGE, Theme.medium());
            tag.setGravity(Gravity.CENTER);
            tag.setPadding(Ui.dp(7), Ui.dp(2), Ui.dp(7), Ui.dp(2));
            Ui.bg(tag, Ui.round(Theme.alpha(Theme.ORANGE, 0.16f), 8));
            LinearLayout.LayoutParams tlp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            tlp.leftMargin = Ui.dp(8);
            timeLine.addView(tag, tlp);
        }
        left.addView(timeLine);

        // 第二行：核心给的规则描述（多规则用 " · " 连接）
        String desc = info.optString("desc", "");
        if (desc.length() == 0) {
            desc = a.desc == null || a.desc.length() == 0 ? "未设置规则" : a.desc;
        }
        String label = a.label == null ? "" : a.label.trim();
        String line2 = desc;
        if (label.length() > 0 && !"闹钟".equals(label)) {
            line2 = desc + " · " + label;
        }
        TextView sub = Ui.text(this, line2, Theme.T_SUB,
                a.enabled ? Theme.TEXT_DIM : Theme.TEXT_FAINT, Theme.regular());
        LinearLayout.LayoutParams slp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = Ui.dp(3);
        left.addView(sub, slp);

        // 第三行：下次响铃（nextAtMs == 0 表示不会再响）
        long at = info.optLong("nextAtMs", a.nextAtMs);
        String next = nextLine(at, info);
        TextView sub2 = Ui.text(this, next, Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
        LinearLayout.LayoutParams s2lp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        s2lp.topMargin = Ui.dp(4);
        left.addView(sub2, s2lp);

        line.addView(left, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        final IOSSwitch sw = new IOSSwitch(this);
        sw.setChecked(a.enabled, false);
        sw.setOnCheckedChange(new IOSSwitch.OnCheckedChange() {
            @Override
            public void onChanged(boolean checked) {
                AlarmStore.setEnabled(AlarmListActivity.this, a.id, checked);
                // 不重建列表（否则会把正在回弹的开关移除），只更新观感
                time.setTextColor(checked ? Theme.TEXT : Theme.TEXT_DIM);
                sw.post(new Runnable() {
                    @Override
                    public void run() {
                        refresh();
                    }
                });
            }
        });
        LinearLayout.LayoutParams swlp = Ui.llp(Ui.dp(51), Ui.dp(31));
        swlp.leftMargin = Ui.dp(12);
        line.addView(sw, swlp);

        card.addView(line, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        Ui.clickable(card, new Runnable() {
            @Override
            public void run() {
                openEdit(a.id);
            }
        });
        card.setLongClickable(true);
        card.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                showActions(a);
                return true;
            }
        });
        return card;
    }

    /** 延迟一拍再重建，避免在开关回调里移除自身所在视图。 */
    private void refresh() {
        ui.post(new Runnable() {
            @Override
            public void run() {
                rebuild();
            }
        });
    }

    /** 第三行文案：「下次：明天 07:30 · 周三」/「不会响」。 */
    private String nextLine(long at, JSONObject info) {
        if (at <= 0) {
            return "不会响";
        }
        String time = info.optString("time", "");
        String wd = info.optString("weekday", "");
        Calendar t = Calendar.getInstance();
        t.setTimeInMillis(at);
        if (time.length() == 0) {
            time = String.format(Locale.US, "%02d:%02d",
                    t.get(Calendar.HOUR_OF_DAY), t.get(Calendar.MINUTE));
        }
        if (wd.length() == 0) {
            wd = WEEK_NAMES[t.get(Calendar.DAY_OF_WEEK) - 1];
        }
        String day = relativeDay(at);
        StringBuilder sb = new StringBuilder("下次：");
        if (day.length() > 0) {
            sb.append(day).append(' ');
        }
        sb.append(time);
        // 3~6 天内「日」本身就是星期几，别重复写成「下次：周四 07:30 · 周四」
        if (wd.length() > 0 && !wd.equals(day)) {
            sb.append(" · ").append(wd);
        }
        return sb.toString();
    }

    /** 今天 / 明天 / 后天 / 周几 / 几月几日。 */
    private String relativeDay(long at) {
        Calendar now = Calendar.getInstance();
        Calendar t = Calendar.getInstance();
        t.setTimeInMillis(at);
        long dn = dayStart(now);
        long dt = dayStart(t);
        int diff = (int) Math.round((dt - dn) / 86400000.0);
        if (diff <= 0) {
            return "今天";
        }
        if (diff == 1) {
            return "明天";
        }
        if (diff == 2) {
            return "后天";
        }
        if (diff < 7) {
            return "";   // 交给后面的「· 周几」表示，避免重复
        }
        return (t.get(Calendar.MONTH) + 1) + "月" + t.get(Calendar.DAY_OF_MONTH) + "日";
    }

    private static long dayStart(Calendar c) {
        Calendar x = (Calendar) c.clone();
        x.set(Calendar.HOUR_OF_DAY, 0);
        x.set(Calendar.MINUTE, 0);
        x.set(Calendar.SECOND, 0);
        x.set(Calendar.MILLISECOND, 0);
        return x.getTimeInMillis();
    }

    private void openEdit(String id) {
        Intent i = new Intent(this, AlarmEditActivity.class);
        if (id != null && id.length() > 0) {
            i.putExtra("alarm_id", id);
        }
        startActivity(i);
    }

    // ---------------- 长按操作 ----------------

    /** 长按菜单：跳过下一次 / 删除（自绘底部面板）。 */
    private void showActions(final Alarm a) {
        SoftCard sheet = new SoftCard(this);
        sheet.radius(Theme.R_SHEET);
        sheet.fill(Theme.CARD_HI);
        sheet.setPadding(Ui.dp(8), Ui.dp(14), Ui.dp(8), Ui.dp(8));

        LinearLayout col = Ui.column(this);
        TextView head = Ui.text(this, a.timeText(h24) + "  " + (a.label == null ? "闹钟" : a.label),
                Theme.T_HEAD, Theme.TEXT, Theme.medium());
        head.setPadding(Ui.dp(12), 0, 0, Ui.dp(10));
        col.addView(head);

        final Dialog dlg = bottomSheet(sheet);

        col.addView(actionRow(a.skipNext ? IconDraw.CHECK : IconDraw.STOP,
                a.skipNext ? "取消跳过" : "跳过下一次",
                a.skipNext ? "恢复按规则正常响铃" : "本次不响，下次照常", Theme.TEXT, new Runnable() {
                    @Override
                    public void run() {
                        a.skipNext = !a.skipNext;
                        AlarmStore.save(AlarmListActivity.this, a);
                        Toast2.show(AlarmListActivity.this, a.skipNext ? "已跳过下一次" : "已恢复响铃");
                        dlg.dismiss();
                        rebuild();
                    }
                }));

        col.addView(actionRow(IconDraw.TRASH, "删除", "删除后不可恢复", Theme.RED, new Runnable() {
            @Override
            public void run() {
                dlg.dismiss();
                confirmDelete(a);
            }
        }));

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

    /** 删除前的二次确认（同样自绘）。 */
    private void confirmDelete(final Alarm a) {
        SoftCard sheet = new SoftCard(this);
        sheet.radius(Theme.R_SHEET);
        sheet.fill(Theme.CARD_HI);
        sheet.setPadding(Ui.dp(8), Ui.dp(16), Ui.dp(8), Ui.dp(8));

        LinearLayout col = Ui.column(this);
        TextView title = Ui.text(this, "删除「" + a.timeText(h24) + "」？",
                Theme.T_HEAD, Theme.TEXT, Theme.medium());
        title.setPadding(Ui.dp(12), 0, 0, 0);
        col.addView(title);
        TextView msg = Ui.text(this, "删除后不可恢复。", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        msg.setPadding(Ui.dp(12), Ui.dp(6), 0, Ui.dp(12));
        col.addView(msg);

        final Dialog dlg = bottomSheet(sheet);

        col.addView(actionRow(IconDraw.TRASH, "删除闹钟", "确认删除这条闹钟", Theme.RED, new Runnable() {
            @Override
            public void run() {
                AlarmStore.delete(AlarmListActivity.this, a.id);
                dlg.dismiss();
                rebuild();
            }
        }));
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

    /** 面板里的一条动作（54dp 高）。 */
    private View actionRow(int icon, String name, String tip, int color, final Runnable r) {
        LinearLayout line = Ui.row(this);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setMinimumHeight(Ui.dp(54));
        line.setPadding(Ui.dp(12), Ui.dp(8), Ui.dp(12), Ui.dp(8));
        Ui.pressable(line, 14, 0x00000000, Theme.PRESS_OVERLAY);

        View ic = new View(this) {
            @Override
            protected void onDraw(Canvas c) {
                IconDraw.draw(c, icon, getWidth() / 2f, getHeight() / 2f,
                        Math.min(getWidth(), getHeight()) * 0.8f, colorRef, 1.7f);
            }

            private final int colorRef = color;
        };
        ic.setWillNotDraw(false);
        LinearLayout.LayoutParams ilp = Ui.llp(Ui.dp(22), Ui.dp(22));
        ilp.rightMargin = Ui.dp(14);
        line.addView(ic, ilp);

        LinearLayout texts = Ui.column(this);
        texts.addView(Ui.text(this, name, Theme.T_BODY, color, Theme.medium()));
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

    // ---------------- 节假日状态卡 ----------------

    private View buildHolidayCard() {
        holidayCard = new SoftCard(this);
        holidayCard.radius(Theme.R_CARD);
        holidayCard.fill(Theme.CARD);
        holidayCard.setPadding(Ui.dp(14), Ui.dp(12), Ui.dp(10), Ui.dp(12));

        LinearLayout line = Ui.row(this);
        line.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout texts = Ui.column(this);
        TextView title = Ui.text(this, "节假日数据", Theme.T_SUB, Theme.TEXT, Theme.medium());
        holidayText = Ui.text(this, "", Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
        holidayText.setLineSpacing(Ui.dp(2), 1f);
        LinearLayout.LayoutParams tlp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = Ui.dp(4);
        texts.addView(title);
        texts.addView(holidayText, tlp);
        line.addView(texts, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        updateBtn = Ui.text(this, "更新", Theme.T_SUB, Theme.ACCENT, Theme.medium());
        updateBtn.setGravity(Gravity.CENTER);
        updateBtn.setMinWidth(Ui.dp(64));
        updateBtn.setMinHeight(Ui.dp(44));
        updateBtn.setPadding(Ui.dp(14), 0, Ui.dp(14), 0);
        Ui.pressable(updateBtn, 12, 0x00000000, Theme.PRESS_OVERLAY);
        Ui.clickable(updateBtn, new Runnable() {
            @Override
            public void run() {
                onUpdateHoliday();
            }
        });
        LinearLayout.LayoutParams ulp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(44));
        ulp.leftMargin = Ui.dp(10);
        line.addView(updateBtn, ulp);

        holidayCard.addView(line, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return holidayCard;
    }

    private void refreshHoliday() {
        if (holidayText == null) {
            return;
        }
        JSONObject st = AlarmStore.holidayStatus(this);
        JSONArray years = st.optJSONArray("years");
        boolean stale = st.optBoolean("stale", true);
        if (stale || years == null || years.length() == 0) {
            holidayText.setText("未加载，法定工作日按周一~周五计算");
            holidayText.setTextColor(Theme.ORANGE);
            return;
        }
        StringBuilder sb = new StringBuilder("已加载 ");
        for (int i = 0; i < years.length(); i++) {
            if (i > 0) {
                sb.append("、");
            }
            sb.append(years.optInt(i));
        }
        sb.append(" · 共 ").append(st.optInt("days", 0)).append(" 天（含 ")
                .append(st.optInt("offDays", 0)).append(" 个休息日）");
        holidayText.setText(sb.toString());
        holidayText.setTextColor(Theme.TEXT_FAINT);
    }

    /** 点「更新」：核心异步拉数据，这里轮询两次 + 收听广播。 */
    private void onUpdateHoliday() {
        if (updating) {
            return;
        }
        updating = true;
        updateBtn.setText("更新中…");
        updateBtn.setTextColor(Theme.TEXT_DIM);
        AlarmStore.refreshHolidays(this);
        ui.removeCallbacks(pollHoliday);
        ui.removeCallbacks(pollDone);
        ui.postDelayed(pollHoliday, 1500);
        ui.postDelayed(pollHoliday, 4000);
        ui.postDelayed(pollDone, 6000);
    }

    private void restoreUpdateBtn() {
        ui.removeCallbacks(pollDone);
        if (updateBtn != null) {
            updateBtn.setText("更新");
            updateBtn.setTextColor(Theme.ACCENT);
        }
    }

    // ---------------- 尺寸 ----------------

    private int statusBarHeight() {
        return dimen("status_bar_height");
    }

    private int navBarHeight() {
        return dimen("navigation_bar_height");
    }

    private int dimen(String name) {
        try {
            int id = getResources().getIdentifier(name, "dimen", "android");
            return id > 0 ? getResources().getDimensionPixelSize(id) : 0;
        } catch (Throwable t) {
            return 0;
        }
    }
}
