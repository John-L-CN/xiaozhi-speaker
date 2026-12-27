package com.tangbao.speaker.ui;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

import com.tangbao.speaker.service.DeviceControl;

/** 无前台 Activity 时拉起「设备管理员」授权页的透明跳板；内部 startActivityForResult 不带 NEW_TASK。 */
public class ScreenAdminActivity extends Activity {
    private static final int REQ_ADMIN = 731;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState == null) {
            try {
                startActivityForResult(DeviceControl.adminIntent(this), REQ_ADMIN);
            } catch (Throwable t) {
                finish();
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        finish();
    }
}
