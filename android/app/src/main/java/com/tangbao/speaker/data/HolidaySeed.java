package com.tangbao.speaker.data;

import android.content.Context;
import android.content.res.AssetManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * 节假日数据播种：APK 里带了最近三年的数据（assets/holidays/*.json），
 * 首次启动拷到 {@code files/holidays/}，Rust 启动时直接读缓存。
 *
 * <p>这样「法定工作日」闹钟**断网也能正确跳过春节/国庆**；联网后再用
 * {@link AlarmStore#refreshHolidays} 拉新年份。
 */
public final class HolidaySeed {

    private static final String[] YEARS = {"2025", "2026", "2027"};

    private HolidaySeed() {
    }

    public static void ensure(Context c) {
        try {
            File dir = new File(c.getFilesDir(), "holidays");
            if (!dir.exists() && !dir.mkdirs()) {
                return;
            }
            AssetManager am = c.getAssets();
            for (String y : YEARS) {
                File out = new File(dir, y + ".json");
                if (out.exists() && out.length() > 64) {
                    continue;
                }
                InputStream in = null;
                FileOutputStream os = null;
                try {
                    in = am.open("holidays/" + y + ".json");
                    os = new FileOutputStream(out);
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        os.write(buf, 0, n);
                    }
                } finally {
                    if (in != null) {
                        try {
                            in.close();
                        } catch (Throwable ignored) {
                        }
                    }
                    if (os != null) {
                        try {
                            os.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // assets 缺失/IO 失败都不影响主流程：Rust 会退回「周一~周五」
        }
    }
}
