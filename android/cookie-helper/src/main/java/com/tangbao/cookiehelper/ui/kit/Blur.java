package com.tangbao.cookiehelper.ui.kit;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;

/** 纯 Java 高斯近似（三次盒式模糊），不依赖 RenderScript，4.4 可用。 */
public final class Blur {

    private Blur() {
    }

    public static Bitmap blur(Bitmap src, float radiusPx) {
        if (src == null || src.isRecycled()) {
            return null;
        }
        int scale = 4;
        int w = Math.max(1, src.getWidth() / scale);
        int h = Math.max(1, src.getHeight() / scale);
        Bitmap small = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(small);
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
        c.drawBitmap(src, new android.graphics.Rect(0, 0, src.getWidth(), src.getHeight()),
                new android.graphics.Rect(0, 0, w, h), p);
        int r = Math.max(1, (int) (radiusPx / scale));
        boxBlur(small, r);
        boxBlur(small, r);
        Bitmap out = Bitmap.createScaledBitmap(small, src.getWidth(), src.getHeight(), true);
        if (out != small) {
            small.recycle();
        }
        return out;
    }

    private static void boxBlur(Bitmap bmp, int r) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int[] pix = new int[w * h];
        bmp.getPixels(pix, 0, w, 0, 0, w, h);
        int[] tmp = new int[w * h];
        horizontal(pix, tmp, w, h, r);
        vertical(tmp, pix, w, h, r);
        bmp.setPixels(pix, 0, w, 0, 0, w, h);
    }

    private static void horizontal(int[] in, int[] out, int w, int h, int r) {
        int div = r * 2 + 1;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            int a = 0, rr = 0, g = 0, bl = 0;
            for (int i = -r; i <= r; i++) {
                int x = clamp(i, 0, w - 1);
                int c = in[row + x];
                a += (c >>> 24);
                rr += (c >> 16) & 0xFF;
                g += (c >> 8) & 0xFF;
                bl += c & 0xFF;
            }
            for (int x = 0; x < w; x++) {
                out[row + x] = ((a / div) << 24) | ((rr / div) << 16) | ((g / div) << 8) | (bl / div);
                int addX = clamp(x + r + 1, 0, w - 1);
                int subX = clamp(x - r, 0, w - 1);
                int ca = in[row + addX];
                int cs = in[row + subX];
                a += (ca >>> 24) - (cs >>> 24);
                rr += ((ca >> 16) & 0xFF) - ((cs >> 16) & 0xFF);
                g += ((ca >> 8) & 0xFF) - ((cs >> 8) & 0xFF);
                bl += (ca & 0xFF) - (cs & 0xFF);
            }
        }
    }

    private static void vertical(int[] in, int[] out, int w, int h, int r) {
        int div = r * 2 + 1;
        for (int x = 0; x < w; x++) {
            int a = 0, rr = 0, g = 0, bl = 0;
            for (int i = -r; i <= r; i++) {
                int y = clamp(i, 0, h - 1);
                int c = in[y * w + x];
                a += (c >>> 24);
                rr += (c >> 16) & 0xFF;
                g += (c >> 8) & 0xFF;
                bl += c & 0xFF;
            }
            for (int y = 0; y < h; y++) {
                out[y * w + x] = ((a / div) << 24) | ((rr / div) << 16) | ((g / div) << 8) | (bl / div);
                int addY = clamp(y + r + 1, 0, h - 1);
                int subY = clamp(y - r, 0, h - 1);
                int ca = in[addY * w + x];
                int cs = in[subY * w + x];
                a += (ca >>> 24) - (cs >>> 24);
                rr += ((ca >> 16) & 0xFF) - ((cs >> 16) & 0xFF);
                g += ((ca >> 8) & 0xFF) - ((cs >> 8) & 0xFF);
                bl += (ca & 0xFF) - (cs & 0xFF);
            }
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
