package com.tangbao.speaker.shizuku;

interface IShizukuExecutor {
    int execKey(int keycode);
    int execSleep();
    int execLock();
    String powerState();
    String execLaunch(String componentFlat);
    void destroy();
}
