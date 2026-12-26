package com.tangbao.speaker.shizuku;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/**
 * 运行在 Shizuku 高权限进程中的固定动作执行器。
 * 只接受整数按键码与经 PackageManager 解析出的组件名，所有命令以 argv 数组执行，绝不拼接 shell 字符串。
 */
public class ShizukuExecutorService extends IShizukuExecutor.Stub {

    public ShizukuExecutorService() {
    }

    private static final class ProcResult {
        int code;
        String out;
        ProcResult(int code, String out) {
            this.code = code;
            this.out = out;
        }
    }

    private static ProcResult runProc(String[] cmd, long timeoutMs) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
            p = pb.start();
            final Process proc = p;
            final ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread drain = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        InputStream in = proc.getInputStream();
                        byte[] b = new byte[4096];
                        int n;
                        while ((n = in.read(b)) != -1) {
                            synchronized (buf) {
                                if (buf.size() < 65536) {
                                    int keep = Math.min(n, 65536 - (int) buf.size());
                                    buf.write(b, 0, keep);
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }, "tb-sz-drain");
            drain.setDaemon(true);
            drain.start();

            long deadline = System.currentTimeMillis() + Math.max(200L, timeoutMs);
            Integer code = null;
            while (System.currentTimeMillis() < deadline) {
                try {
                    code = p.exitValue();
                    break;
                } catch (IllegalThreadStateException stillRunning) {
                    Thread.sleep(40L);
                }
            }
            if (code == null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
                return new ProcResult(-2, "timeout");
            }
            drain.join(300L);
            String out;
            synchronized (buf) {
                out = new String(buf.toByteArray(), "UTF-8");
            }
            return new ProcResult(code, out.trim());
        } catch (Throwable t) {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
            return new ProcResult(-3, t.getClass().getSimpleName());
        }
    }

    @Override
    public int execKey(int keycode) {
        if (!PrivilegedPolicy.isKeycodeAllowedForService(keycode)) {
            return -1;
        }
        return runProc(new String[]{"/system/bin/input", "keyevent", Integer.toString(keycode)}, 3000L).code;
    }

    @Override
    public int execSleep() {
        // KEYCODE_SLEEP=223 只会进入休眠，不会像电源键那样切换成亮屏。
        return runProc(new String[]{"/system/bin/input", "keyevent", "223"}, 3000L).code;
    }

    @Override
    public int execLock() {
        String st = powerState();
        if (!st.contains("mWakefulness=Awake")) {
            return 0;
        }
        return runProc(new String[]{"/system/bin/input", "keyevent", "26"}, 3000L).code;
    }

    @Override
    public String powerState() {
        ProcResult r = runProc(new String[]{"/system/bin/dumpsys", "power"}, 4000L);
        if (r.code != 0 || r.out == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int found = 0;
        for (String line : r.out.split("\n")) {
            String t = line.trim();
            if (t.contains("mWakefulness=") || t.contains("mHoldingDisplaySuspendBlocker=")
                    || t.contains("Display Power:") || t.contains("mScreenState")) {
                if (sb.length() > 0) sb.append(" | ");
                sb.append(t.length() > 120 ? t.substring(0, 120) : t);
                found++;
                if (found >= 6) break;
            }
        }
        String s = sb.toString();
        return s.length() > 500 ? s.substring(0, 500) : s;
    }

    @Override
    public String execLaunch(String componentFlat) {
        if (componentFlat == null || componentFlat.length() < 3 || componentFlat.length() > 200
                || !componentFlat.matches("[A-Za-z0-9_.$/]+") || componentFlat.indexOf('/') < 0) {
            return "-1|invalid component";
        }
        ProcResult r = runProc(new String[]{"/system/bin/am", "start", "-n", componentFlat}, 5000L);
        String out = r.out.length() > 400 ? r.out.substring(0, 400) : r.out;
        return r.code + "|" + out;
    }

    @Override
    public void destroy() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(80L);
                } catch (InterruptedException ignored) {
                }
                System.exit(0);
            }
        }, "tb-sz-exit");
        t.start();
    }
}
