package com.tangbao.speaker.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import com.tangbao.speaker.R;
import com.tangbao.speaker.ui.kit.Theme;
import com.tangbao.speaker.ui.kit.Ui;

public final class RemoteGuide {
    private RemoteGuide() {}

    static LinearLayout steps(Activity activity) {
        LinearLayout row = Ui.row(activity);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(10f), 0, 0);
        ImageView qr = new ImageView(activity);
        qr.setImageResource(R.drawable.remote_download);
        qr.setContentDescription("夸克网盘下载糖包遥控器，点按放大");
        int size = Ui.dp(112f);
        row.addView(qr, size, size);
        qr.setOnClickListener(v -> {
            ImageView large = new ImageView(activity);
            large.setImageResource(R.drawable.remote_download);
            large.setAdjustViewBounds(true);
            AlertDialog dialog = new AlertDialog.Builder(activity).setView(large).show();
            large.setOnClickListener(image -> dialog.dismiss());
        });
        LinearLayout.LayoutParams text = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        text.leftMargin = Ui.dp(12f);
        row.addView(Ui.text(activity,
                "1  安卓手机扫码，从夸克网盘安装「糖包遥控器」（点码放大）\n"
                + "2  连接同一 Wi-Fi，确认绑定自己的音箱\n"
                + "3  点「导入豆包 Cookie」，登录豆包并推送，默认用于对话和语音",
                Theme.T_SUB, Theme.TEXT, Theme.regular()), text);
        return row;
    }

    public static void show(Activity activity) {
        ScrollView scroll = new ScrollView(activity);
        scroll.setPadding(Ui.dp(16f), 0, Ui.dp(16f), Ui.dp(16f));
        scroll.setBackgroundColor(Theme.CARD);
        scroll.addView(steps(activity));
        new AlertDialog.Builder(activity).setView(scroll).setPositiveButton("关闭", null).show();
    }
}
