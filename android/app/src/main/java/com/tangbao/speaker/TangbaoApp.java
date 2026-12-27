package com.tangbao.speaker;

import android.app.Application;

import java.io.PrintWriter;
import java.io.StringWriter;

import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.service.DeviceControl;
import com.tangbao.speaker.service.LocalKws;
import com.tangbao.speaker.update.UpdateManager;
import com.tangbao.speaker.util.BootTrace;
import com.tangbao.speaker.util.Logs;
import com.tangbao.speaker.web.WebAdminServer;
import com.tangbao.speaker.web.WebStateHub;

/**
 * 应用入口：初始化日志中心与事件汇总中心，并在启用时拉起内置 Web 后台监听，
 * 确保无屏/不可触摸设备上电打开 App 即具备局域网可管理能力。
 */
public class TangbaoApp extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        DeviceControl.ensureLifecycleTracker(this);
        BootTrace.begin(this);
        Logs.init(this);
        BootTrace.mark(this, "app:Logs.init");
        installCrashLogger();
        Logs.i("XZApp", "进程启动 pid=" + android.os.Process.myPid()
                + "，机型 " + android.os.Build.MODEL + "，Android " + android.os.Build.VERSION.RELEASE);
        // 唤醒引擎不依赖服务/核心：进程一起就并行加载（ARMv7 老设备构建 ONNX 图约 12~14s），
        // 尽量让「糖包糖包」在开机/重启后最早就绪。
        try {
            if (Prefs.getBool(this, "wake.enabled", true)) {
                LocalKws.get().init(this);
            }
        } catch (Throwable t) {
            Logs.w("XZApp", "early wake-engine init failed", t);
        }
        WebStateHub.get(this).ensureStarted();
        BootTrace.mark(this, "app:WebStateHub");
        if (Prefs.getBool(this, "web.enabled", true)) {
            WebAdminServer.get(this).syncFromPrefs();
            BootTrace.mark(this, "app:WebAdminServer");
        }
        try {
            // 静默检查 GitHub Release（国内镜像优先），每日最多一次，发现新版自动下载
            UpdateManager.get(this).autoCheck();
        } catch (Throwable t) {
            Logs.w("XZApp", "自动更新检查启动失败", t);
        }
    }

    /**
     * 未捕获异常先写进 app.log 再交给系统默认处理。
     *
     * <p>默认的未捕获异常处理器会直接把进程打死，日志里什么都不留，
     * 用户导出日志时只能看到「日志到此为止」。这里先把栈落盘，
     * 下一次「导出日志」就能看到真正的崩溃点。
     */
    private void installCrashLogger() {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread th, Throwable ex) {
                try {
                    StringWriter sw = new StringWriter();
                    ex.printStackTrace(new PrintWriter(sw));
                    String stack = sw.toString();
                    if (stack.length() > 4000) {
                        stack = stack.substring(0, 4000) + "…";
                    }
                    Logs.e("XZCrash", "未捕获异常 @" + th.getName() + "\n" + stack);
                    Logs.flush();
                } catch (Throwable ignored) {
                }
                if (prev != null) {
                    prev.uncaughtException(th, ex);
                }
            }
        });
    }
}
