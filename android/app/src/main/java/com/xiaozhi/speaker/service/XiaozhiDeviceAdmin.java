package com.xiaozhi.speaker.service;

import android.app.admin.DeviceAdminReceiver;
import android.content.Context;
import android.content.Intent;

/** 设备管理员接收器：仅用于申请「强制锁屏」权限，让语音「关闭屏幕」能真正熄屏。 */
public class XiaozhiDeviceAdmin extends DeviceAdminReceiver {
    @Override
    public void onEnabled(Context context, Intent intent) {
        super.onEnabled(context, intent);
        DeviceControl.onAdminEnabled(context);
    }

    @Override
    public void onDisabled(Context context, Intent intent) {
        super.onDisabled(context, intent);
        DeviceControl.onAdminDisabled();
    }
}
