package com.xiaozhi.speaker.util;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

import java.util.ArrayList;
import java.util.List;

/** 运行时权限（6.0+ 申请，4.4/5.x 直接视为已授予）。 */
public final class Perms {

    private Perms() {
    }

    public static boolean granted(Context c, String perm) {
        if (Build.VERSION.SDK_INT < 23) {
            return true;
        }
        return c.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean hasMic(Context c) {
        return granted(c, Manifest.permission.RECORD_AUDIO);
    }

    /** 相机权限：AI 拍照开关打开前必须先获得。 */
    public static boolean hasCamera(Context c) {
        return granted(c, Manifest.permission.CAMERA);
    }

    public static boolean hasNotif(Context c) {
        if (Build.VERSION.SDK_INT < 33) {
            return true;
        }
        return granted(c, "android.permission.POST_NOTIFICATIONS");
    }

    public static boolean hasImages(Context c) {
        if (Build.VERSION.SDK_INT >= 33) {
            return granted(c, "android.permission.READ_MEDIA_IMAGES");
        }
        return granted(c, Manifest.permission.READ_EXTERNAL_STORAGE);
    }

    public static boolean allGranted(Context c) {
        return hasMic(c) && hasImages(c);
    }

    /** which: "mic" / "camera" / "notif" / "images" */
    public static void ensure(Activity a, int requestCode, String... which) {
        if (Build.VERSION.SDK_INT < 23) {
            return;
        }
        List<String> req = new ArrayList<>();
        for (String w : which) {
            if ("mic".equals(w) && !hasMic(a)) {
                req.add(Manifest.permission.RECORD_AUDIO);
            } else if ("camera".equals(w) && !hasCamera(a)) {
                req.add(Manifest.permission.CAMERA);
            } else if ("notif".equals(w) && !hasNotif(a) && Build.VERSION.SDK_INT >= 33) {
                req.add("android.permission.POST_NOTIFICATIONS");
            } else if ("images".equals(w) && !hasImages(a)) {
                req.add(Build.VERSION.SDK_INT >= 33
                        ? "android.permission.READ_MEDIA_IMAGES"
                        : Manifest.permission.READ_EXTERNAL_STORAGE);
            }
        }
        if (!req.isEmpty()) {
            a.requestPermissions(req.toArray(new String[0]), requestCode);
        }
    }
}
