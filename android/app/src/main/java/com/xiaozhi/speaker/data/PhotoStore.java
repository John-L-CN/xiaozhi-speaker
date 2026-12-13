package com.xiaozhi.speaker.data;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.LruCache;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** 相册：文件夹扫描 + 采样解码 + 内存缓存。 */
public final class PhotoStore {

    private static final LruCache<String, Bitmap> CACHE = new LruCache<String, Bitmap>(8) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return Math.max(1, value.getByteCount() / 1024);
        }
    };

    private PhotoStore() {
    }

    public static List<String> list(Context c, String folder) {
        List<String> out = new ArrayList<>();
        if (folder == null || folder.length() == 0) {
            return out;
        }
        File dir = new File(folder);
        if (!dir.isDirectory()) {
            return out;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return out;
        }
        for (File f : files) {
            if (!f.isFile()) {
                continue;
            }
            String n = f.getName().toLowerCase(Locale.US);
            if (n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png")
                    || n.endsWith(".webp") || n.endsWith(".bmp")) {
                out.add(f.getAbsolutePath());
            }
        }
        Collections.sort(out);
        return out;
    }

    public static Bitmap load(String path, int maxW, int maxH) {
        Bitmap cached = CACHE.get(path);
        if (cached != null && !cached.isRecycled()) {
            return cached;
        }
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, o);
            int sw = Math.max(1, o.outWidth);
            int sh = Math.max(1, o.outHeight);
            int sample = 1;
            while (sw / (sample * 2) >= maxW && sh / (sample * 2) >= maxH) {
                sample *= 2;
            }
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            o2.inPreferredConfig = Bitmap.Config.RGB_565;
            Bitmap bmp = BitmapFactory.decodeFile(path, o2);
            if (bmp != null) {
                CACHE.put(path, bmp);
            }
            return bmp;
        } catch (Throwable t) {
            return null;
        }
    }

    public static void clearCache() {
        CACHE.evictAll();
    }
}
