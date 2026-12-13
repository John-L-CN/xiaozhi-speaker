package com.xiaozhi.speaker.ui.kit;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import android.widget.LinearLayout;

/** 一组设置项（卡片容器，行间自动加细分隔线）。 */
public class SettingsSection extends SoftCard {

    private final LinearLayout body;

    public SettingsSection(Context c) {
        super(c);
        setPadding(0, Ui.dp(4), 0, Ui.dp(4));
        body = Ui.column(c);
        addView(body, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private void maybeDivider() {
        if (body.getChildCount() == 0) {
            return;
        }
        View d = new View(getContext()) {
            @Override
            protected void onDraw(Canvas canvas) {
                Paint p = Ui.paint(0x14FFFFFF, 0.7f, false);
                canvas.drawRect(Ui.dp(52), 0, getWidth(), Math.max(1, Ui.dp(0.7f)), p);
            }
        };
        d.setWillNotDraw(false);
        body.addView(d, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(1)));
    }

    public SettingsRow row(int icon, String title, String subtitle, boolean chevron) {
        maybeDivider();
        SettingsRow r = new SettingsRow(getContext(), icon, title, subtitle, chevron);
        body.addView(r, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return r;
    }

    public SettingsRow valueRow(int icon, String title, String value, Runnable onClick) {
        final SettingsRow r = row(icon, title, null, true);
        r.value(value);
        if (onClick != null) {
            r.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onClick.run();
                }
            });
        }
        return r;
    }

    public SettingsRow switchRow(int icon, String title, String subtitle, boolean checked,
                                 final IOSSwitch.OnCheckedChange cb) {
        SettingsRow r = row(icon, title, subtitle, false);
        IOSSwitch sw = new IOSSwitch(getContext());
        sw.setChecked(checked, false);
        sw.setOnCheckedChange(cb);
        r.right(sw);
        // 开关宽 51dp：给标题列留出空间，长副标题不会钻到开关底下
        r.reserveRight(74);
        r.setClickable(true);
        r.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // 点整行也能切换
                IOSSwitch s = findSwitch(v);
                if (s != null) {
                    s.setChecked(!s.isChecked());
                }
            }
        });
        return r;
    }

    private IOSSwitch findSwitch(View row) {
        LinearLayout slot = null;
        android.view.ViewGroup g = (android.view.ViewGroup) row;
        for (int i = 0; i < g.getChildCount(); i++) {
            View ch = g.getChildAt(i);
            if (ch instanceof LinearLayout) {
                LinearLayout ll = (LinearLayout) ch;
                for (int j = 0; j < ll.getChildCount(); j++) {
                    if (ll.getChildAt(j) instanceof IOSSwitch) {
                        return (IOSSwitch) ll.getChildAt(j);
                    }
                }
            }
        }
        return null;
    }

    public SettingsRow sliderRow(int icon, String title, float value,
                                 final IOSSlider.OnValueChange cb) {
        SettingsRow r = row(icon, title, null, false);
        IOSSlider s = new IOSSlider(getContext());
        s.setValue(value);
        s.setOnValueChange(cb);
        r.below(s);
        return r;
    }

    public SettingsRow segmentRow(int icon, String title, String[] items, int selected,
                                  SegmentedControl.OnSelect cb) {
        SettingsRow r = row(icon, title, null, false);
        SegmentedControl seg = new SegmentedControl(getContext());
        seg.setItems(items, selected);
        seg.setOnSelect(cb);
        r.below(seg);
        return r;
    }

    public SettingsRow custom(int icon, String title, String subtitle, View rightView) {
        SettingsRow r = row(icon, title, subtitle, false);
        r.right(rightView);
        return r;
    }

    public void addFull(View v) {
        maybeDivider();
        body.addView(v, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    public int rows() {
        return body.getChildCount();
    }
}
