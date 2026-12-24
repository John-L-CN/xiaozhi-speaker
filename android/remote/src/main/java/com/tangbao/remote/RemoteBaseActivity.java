package com.tangbao.remote;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;

import com.tangbao.remote.ui.kit.AppDialog;
import com.tangbao.remote.ui.kit.SettingsPage;
import com.tangbao.remote.ui.kit.Theme;
import com.tangbao.remote.ui.kit.Toast2;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Iterator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 绑定局域网音箱的原生设置页基类：加载/保存配置、PIN 401 重连与失败回滚。 */
public abstract class RemoteBaseActivity extends Activity {

    public static final String EXTRA_HOST = "host";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_PIN = "pin";

    protected final Handler ui = new Handler(Looper.getMainLooper());
    protected final ExecutorService bg = Executors.newSingleThreadExecutor();
    protected LanSpeakerApi api;
    protected String host;
    protected int port;
    protected String pin = "";
    protected JSONObject cfg = new JSONObject();
    protected volatile boolean binding;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        Intent in = getIntent();
        host = in.getStringExtra(EXTRA_HOST);
        port = in.getIntExtra(EXTRA_PORT, 8080);
        pin = in.getStringExtra(EXTRA_PIN);
        if (host == null || host.isEmpty()) {
            host = RemoteSession.targetHost(this);
            port = RemoteSession.targetPort(this);
        }
        if (pin == null || pin.isEmpty()) pin = RemoteSession.targetPin(this);
        api = new LanSpeakerApi(host, port, pin);
    }

    protected SettingsPage newPage(String title) {
        SettingsPage p = new SettingsPage(this, title);
        setContentView(p);
        return p;
    }

    protected abstract void bindRows();

    protected void loadConfig(final Runnable afterUi) {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONObject fresh = api.getConfig();
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            cfg = fresh;
                            runBound(afterUi);
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            handleError(t, new Runnable() {
                                @Override
                                public void run() {
                                    loadConfig(afterUi);
                                }
                            });
                        }
                    });
                }
            }
        });
    }

    protected void runBound(Runnable r) {
        binding = true;
        try {
            bindRows();
            if (r != null) r.run();
        } finally {
            binding = false;
        }
    }

    protected void patchConfig(final String section, final JSONObject fields, final String toastOk) {
        try {
            JSONObject curSec = cfg.optJSONObject(section);
            if (curSec == null) {
                curSec = new JSONObject();
                cfg.put(section, curSec);
            }
            deepMerge(curSec, fields);
        } catch (Throwable ignored) {
        }
        runBound(null);

        bg.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject secPatch = new JSONObject().put(section, fields);
                    final JSONObject fresh = api.patchConfig(secPatch);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            cfg = fresh;
                            runBound(null);
                            if (toastOk != null) Toast2.show(RemoteBaseActivity.this, toastOk);
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            loadConfig(new Runnable() {
                                @Override
                                public void run() {
                                    handleError(t, null);
                                }
                            });
                        }
                    });
                }
            }
        });
    }

    protected void handleError(Throwable t, Runnable retryAction) {
        String msg = t.getMessage() == null ? "操作失败" : t.getMessage();
        if (t instanceof LanSpeakerApi.ApiException
                && ((LanSpeakerApi.ApiException) t).httpCode == 401) {
            promptPinDialog(retryAction);
        } else {
            Toast2.show(this, msg);
        }
    }

    protected void promptPinDialog(final Runnable retryAction) {
        AppDialog.input(this, "输入音箱后台密码", "这台音箱开启了 Web 后台访问密码",
                "后台密码", pin, InputType.TYPE_CLASS_TEXT, 0, false, "连接",
                new AppDialog.OnSubmit() {
                    @Override
                    public boolean onSubmit(String text) {
                        pin = text.trim();
                        api.setPin(pin);
                        if (host.equals(RemoteSession.targetHost(RemoteBaseActivity.this))) {
                            RemoteSession.savePin(RemoteBaseActivity.this, pin);
                        }
                        if (retryAction != null) retryAction.run();
                        else loadConfig(null);
                        return true;
                    }
                });
    }

    public static void deepMerge(JSONObject base, JSONObject patch) throws JSONException {
        Iterator<String> it = patch.keys();
        while (it.hasNext()) {
            String k = it.next();
            Object v = patch.get(k);
            if (v instanceof JSONObject && base.optJSONObject(k) != null) {
                deepMerge(base.getJSONObject(k), (JSONObject) v);
            } else {
                base.put(k, v);
            }
        }
    }

    protected static JSONObject sectionOf(JSONObject root, String key) {
        JSONObject o = root.optJSONObject(key);
        return o == null ? new JSONObject() : o;
    }

    protected static String maskTail(String s, int keep) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("••••");
        return sb + s.substring(Math.max(0, s.length() - keep));
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        bg.shutdownNow();
        super.onDestroy();
    }
}
