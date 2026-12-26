package com.tangbao.remote;

import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.LinearLayout;

import com.tangbao.remote.ui.kit.AppDialog;
import com.tangbao.remote.ui.kit.IconDraw;
import com.tangbao.remote.ui.kit.SettingsPage;
import com.tangbao.remote.ui.kit.SettingsRow;
import com.tangbao.remote.ui.kit.SettingsSection;
import com.tangbao.remote.ui.kit.Theme;
import com.tangbao.remote.ui.kit.Toast2;
import com.tangbao.remote.ui.kit.Ui;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 与音箱 WebUI 对齐的音乐与技能设置：绘本馆直连、洛雪音源导入与管理、默认播放与本地技能。 */
public class RemoteMusicSettingsActivity extends RemoteBaseActivity {
    private static final int REQ_PICK_MUSIC_FILE = 4301;
    private static final int MAX_IMPORT_BYTES = 4 * 1024 * 1024;

    private SettingsSection book, importSec, sources, music, skills;
    private String bookStatus = "尚未检测绘本服务";

    private interface ApiCall {
        JSONObject run() throws Exception;
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        SettingsPage page = newPage("音乐与技能");
        page.toolbar().action("刷新", () -> loadConfig(null));
        book = page.section("家庭绘本馆（ListenBook 直连）");
        importSec = page.section("导入洛雪音源");
        sources = page.section("已导入音源列表（失效自动顺延切换）");
        music = page.section("默认播放设置");
        skills = page.section("语音技能");
        page.note("所有修改实时同步到当前绑定的音箱；粘贴或文件导入支持洛雪 .js 脚本与 .json 配置。");
        loadConfig(null);
    }

    @Override protected void bindRows() {
        bindBook();
        bindImport();
        bindSources();
        bindMusicAndSkills();
    }

    private void bindBook() {
        book.clearRows();
        JSONObject b = sectionOf(cfg, "book");
        book.switchRow(IconDraw.MUSIC, "启用绘本语音点播",
                "开启后直接说「播放小猪佩奇绘本」或「随便放一本绘本」",
                b.optBoolean("enabled", false), v -> save("book", "enabled", v));

        String baseUrl = b.optString("baseUrl", "");
        SettingsRow urlRow = book.row(IconDraw.LIST, "绘本服务地址",
                baseUrl.isEmpty() ? "未填写（如 http://192.168.1.21:3002）" : baseUrl, true);
        Ui.clickable(urlRow, () -> AppDialog.input(this, "绘本服务地址", "ListenBook 服务的 http:// 或 https:// 地址",
                "http://192.168.1.21:3002", baseUrl, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI,
                0, false, "保存", text -> {
                    String v = text.trim();
                    if (!v.isEmpty() && !v.startsWith("http://") && !v.startsWith("https://")) {
                        Toast2.show(this, "请填写完整的 http:// 或 https:// 地址");
                        return false;
                    }
                    save("book", "baseUrl", v);
                    return true;
                }));

        String token = b.optString("token", "");
        SettingsRow tokenRow = book.row(IconDraw.KEY, "访问 Token（可选）",
                token.isEmpty() ? "未设置" : "已设置（点击修改或清空）", true);
        Ui.clickable(tokenRow, () -> AppDialog.input(this, "绘本访问 Token", "绘本服务未启用鉴权可留空",
                "Token", token, InputType.TYPE_CLASS_TEXT, 0, false, "保存", text -> {
                    save("book", "token", text.trim());
                    return true;
                }));

        int timeoutMs = b.optInt("timeoutMs", 15000);
        SettingsRow timeoutRow = book.row(IconDraw.CLOCK, "请求超时毫秒", "范围 1000–120000", true);
        timeoutRow.value(String.valueOf(timeoutMs));
        Ui.clickable(timeoutRow, () -> AppDialog.input(this, "请求超时毫秒", "范围 1000–120000",
                "15000", String.valueOf(timeoutMs), InputType.TYPE_CLASS_NUMBER, 0, false, "保存", text -> {
                    try {
                        int v = Integer.parseInt(text.trim());
                        if (v < 1000 || v > 120000) {
                            Toast2.show(this, "请输入 1000–120000 之间的毫秒数");
                            return false;
                        }
                        save("book", "timeoutMs", v);
                        return true;
                    } catch (NumberFormatException e) {
                        Toast2.show(this, "请输入有效数字");
                        return false;
                    }
                }));

        SettingsRow stRow = book.row(IconDraw.INFO, "服务状态", bookStatus, false);
        stRow.setClickable(false);

        SettingsRow testRow = book.row(IconDraw.BOLT, "测试绘本服务连接", "使用当前保存的地址与 Token 测试", true);
        Ui.clickable(testRow, this::testBook);

        SettingsRow listRow = book.row(IconDraw.FOLDER, "刷新书库并点选播放", "获取最新 30 本绘本，点击书名即可播放", true);
        Ui.clickable(listRow, this::refreshBooks);

        SettingsRow randomRow = book.row(IconDraw.HEART, "随便放一本绘本", "从绘本馆随机挑选一本播放", true);
        Ui.clickable(randomRow, () ->
                runApi(() -> api.bookPlay(new JSONObject().put("random", true)), "开始播放绘本", false));

        SettingsRow searchRow = book.row(IconDraw.SPEAKER, "搜索绘本并播放", "输入绘本或故事名搜播，留空则随机播放", true);
        Ui.clickable(searchRow, () -> AppDialog.input(this, "搜播绘本", "例如：小猪佩奇 下雪了",
                "输入绘本或故事名", InputType.TYPE_CLASS_TEXT, 0, false, "播放", text -> {
                    String q = text.trim();
                    runApi(() -> api.bookPlay(new JSONObject()
                            .put("query", q).put("random", q.isEmpty())), "开始播放绘本", false);
                    return true;
                }));
    }

    private void testBook() {
        final JSONObject b = sectionOf(cfg, "book");
        bookStatus = "正在测试绘本服务连接…";
        runBound(null);
        bg.execute(() -> {
            try {
                final JSONObject res = api.bookTest(b.optString("baseUrl", ""), b.optString("token", ""));
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    bookStatus = res.optString("reply", "连接成功");
                    runBound(null);
                    Toast2.show(this, bookStatus);
                });
            } catch (Throwable t) {
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    bookStatus = "连接失败：" + (t.getMessage() == null ? "未知错误" : t.getMessage());
                    runBound(null);
                    handleError(t, null);
                });
            }
        });
    }

    private void refreshBooks() {
        bookStatus = "正在获取书库…";
        runBound(null);
        bg.execute(() -> {
            try {
                final JSONObject res = api.bookList("", 30);
                final JSONArray arr = res.optJSONArray("books");
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    bookStatus = res.optString("reply", "书库已刷新");
                    runBound(null);
                    if (arr == null || arr.length() == 0) {
                        AppDialog.message(this, "家庭绘本馆", "书库暂无绘本或未找到匹配专辑", "好的", null);
                        return;
                    }
                    List<String> titles = new ArrayList<>();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject item = arr.optJSONObject(i);
                        String t = item == null ? "" : item.optString("title", "");
                        titles.add((i + 1) + ". " + (t.isEmpty() ? "未命名绘本" : t));
                    }
                    AppDialog.pick(this, "书库共 " + arr.length() + " 本（点选播放）", titles, -1, which -> {
                        JSONObject item = arr.optJSONObject(which);
                        if (item == null) return;
                        runApi(() -> api.bookPlay(new JSONObject()
                                .put("albumId", item.optLong("id", 0)).put("resume", true)), "开始播放绘本", false);
                    });
                });
            } catch (Throwable t) {
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    bookStatus = "获取书库失败：" + (t.getMessage() == null ? "未知错误" : t.getMessage());
                    runBound(null);
                    handleError(t, null);
                });
            }
        });
    }

    private void bindImport() {
        importSec.clearRows();
        SettingsRow pasteRow = importSec.row(IconDraw.TEXT, "粘贴脚本 / JSON 导入",
                "支持洛雪自定义源明文 .js 脚本或 JSON 内容", true);
        Ui.clickable(pasteRow, () -> AppDialog.input(this, "导入洛雪音源",
                "粘贴 .js 脚本或 JSON 配置，服务端自动解析", "粘贴 .js / .json 内容",
                InputType.TYPE_CLASS_TEXT, 6, true, "导入", text -> {
                    if (text != null && text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_IMPORT_BYTES) {
                        Toast2.show(this, "音源内容超过 4MB 上限");
                        return false;
                    }
                    String content = text == null ? "" : text.trim();
                    if (content.isEmpty()) {
                        Toast2.show(this, "音源内容不能为空");
                        return false;
                    }
                    importContent(content);
                    return true;
                }));

        SettingsRow fileRow = importSec.row(IconDraw.FOLDER, "选择 .js / .json 文件导入",
                "从手机文件管理器选择音源脚本或配置文件", true);
        Ui.clickable(fileRow, () -> {
            try {
                Intent it = new Intent(Intent.ACTION_GET_CONTENT);
                it.addCategory(Intent.CATEGORY_OPENABLE);
                it.setType("*/*");
                startActivityForResult(Intent.createChooser(it, "选择洛雪音源文件（.js / .json）"),
                        REQ_PICK_MUSIC_FILE);
            } catch (Throwable t) {
                Toast2.show(this, "无法打开系统文件选择器");
            }
        });

        SettingsRow manualRow = importSec.row(IconDraw.PLUS, "手动添加 API / 直链音源",
                "填写服务根地址或音频直链加入多源列表", true);
        Ui.clickable(manualRow, () -> AppDialog.pick(this, "选择接口模式",
                new String[]{"聚合 API（lx_api）", "自定义源（lx_source）", "音频直链（direct）"}, -1,
                which -> showManualSourceDialog(new String[]{"lx_api", "lx_source", "direct"}[which])));
    }

    private void showManualSourceDialog(final String mode) {
        LinearLayout col = Ui.column(this);
        final EditText nameEt = formInput("音源名称（可留空）");
        col.addView(nameEt);
        final EditText baseEt = formInput("服务根地址 http://...（直链模式可不填）");
        final EditText keyEt = formInput("鉴权密钥 X-Request-Key（可留空）");
        final EditText directEt = formInput("音频直链地址 http://...（仅直链模式必填）");
        col.addView(baseEt);
        col.addView(keyEt);
        col.addView(directEt);
        AppDialog.panel(this, "手动添加音源", col, "取消", null, "添加", () -> {
            String name = nameEt.getText().toString().trim();
            String base = baseEt.getText().toString().trim();
            String apiKey = keyEt.getText().toString().trim();
            String directUrl = directEt.getText().toString().trim();
            if ("direct".equals(mode)) {
                if (!isHttpUrl(directUrl)) {
                    Toast2.show(this, "直链模式请填写完整的 http:// 或 https:// 音频地址");
                    return;
                }
            } else if (!isHttpUrl(base)) {
                Toast2.show(this, "请填写完整的 http:// 或 https:// 服务根地址");
                return;
            }
            try {
                JSONObject m = sectionOf(cfg, "music");
                JSONObject src = new JSONObject()
                        .put("id", "")
                        .put("name", name)
                        .put("mode", mode)
                        .put("base", base)
                        .put("apiKey", apiKey)
                        .put("directUrl", directUrl)
                        .put("source", m.optString("source", "all"))
                        .put("quality", m.optString("quality", "320k"))
                        .put("enabled", true);
                runApi(() -> api.saveMusicSource(src), "已添加音源到列表", false);
            } catch (JSONException ignored) {}
        });
    }

    private EditText formInput(String hint) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setTextColor(Theme.TEXT);
        et.setHintTextColor(Theme.TEXT_FAINT);
        et.setTextSize(13f);
        et.setTypeface(Typeface.DEFAULT);
        et.setSingleLine(true);
        et.setGravity(Gravity.CENTER_VERTICAL);
        et.setBackground(Ui.roundStroke(Theme.CONTROL_BG, 12f, Theme.STROKE, 0.8f));
        et.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10));
        LinearLayout.LayoutParams lp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Ui.dp(8);
        et.setLayoutParams(lp);
        return et;
    }

    private static boolean isHttpUrl(String s) {
        return s != null && (s.startsWith("http://") || s.startsWith("https://")) && s.length() > 8;
    }

    private void importContent(String content) {
        Toast2.show(this, "正在解析并导入音源…");
        bg.execute(() -> {
            try {
                final JSONObject res = api.importMusic(content);
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    applyResponse(res);
                    Toast2.show(this, "已导入 " + Math.max(1, res.optInt("count", 1)) + " 个音源");
                });
            } catch (Throwable t) {
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    handleError(t, () -> importContent(content));
                });
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_MUSIC_FILE) return;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        bg.execute(() -> {
            String content = null;
            String err = null;
            try {
                content = readUriText(uri);
            } catch (Throwable t) {
                err = t.getMessage() != null ? t.getMessage() : "读取文件失败";
            }
            final String fContent = content;
            final String fErr = err;
            ui.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (fErr != null) {
                    Toast2.show(this, fErr);
                } else if (fContent == null || fContent.trim().isEmpty()) {
                    Toast2.show(this, "文件为空或读取失败，请选择有效的 .js / .json 文件");
                } else {
                    importContent(fContent);
                }
            });
        });
    }

    private String readUriText(Uri uri) {
        InputStream in = null;
        try {
            in = getContentResolver().openInputStream(uri);
            if (in == null) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (bos.size() + n > MAX_IMPORT_BYTES) {
                    throw new IllegalStateException("文件超过 4MB 上限，未导入任何音源");
                }
                bos.write(buf, 0, n);
            }
            String s = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            if (!s.isEmpty() && s.charAt(0) == (char) 0xFEFF) s = s.substring(1);
            return s;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
        }
    }

    private void bindSources() {
        sources.clearRows();
        JSONObject m = sectionOf(cfg, "music");
        JSONArray arr = m.optJSONArray("sources");
        String activeId = m.optString("activeSourceId", "");
        if (arr == null || arr.length() == 0) {
            SettingsRow empty = sources.row(IconDraw.INFO, "暂无已导入音源",
                    "可在上方粘贴或选择 .js / .json 文件导入", false);
            empty.setClickable(false);
            return;
        }
        for (int i = 0; i < arr.length(); i++) {
            final JSONObject s = arr.optJSONObject(i);
            if (s == null) continue;
            final int index = i;
            final int total = arr.length();
            String id = s.optString("id", "");
            String mode = s.optString("mode", "");
            boolean enabled = s.optBoolean("enabled", true);
            boolean isActive = !id.isEmpty() && id.equals(activeId);
            String badge = !enabled ? "已停用" : (isActive ? "当前首选" : "备用");
            String modeLabel = modeLabel(mode);
            String name = s.optString("name", "");
            if (name.isEmpty()) name = s.optString("base", "");
            if (name.isEmpty()) name = "未命名音源";
            String addr = s.optString("scriptFile", "");
            if (!"lx_script".equals(mode)) {
                addr = "direct".equals(mode) ? s.optString("directUrl", "") : s.optString("base", "");
            }
            SettingsRow row = sources.row(IconDraw.MUSIC, name, badge + " · " + modeLabel
                    + (addr.isEmpty() ? "" : "\n" + addr), true);
            if (isActive) row.iconColor(Theme.GREEN);
            Ui.clickable(row, () -> showSourceActions(s, index, total));
        }
    }

    private static String modeLabel(String mode) {
        if ("lx_script".equals(mode)) return "洛雪 JS 脚本";
        if ("lx_api".equals(mode)) return "聚合 API";
        if ("direct".equals(mode)) return "音频直链";
        return "自定义源";
    }

    private void showSourceActions(JSONObject s, int index, int total) {
        final String id = s.optString("id", "");
        if (id.isEmpty()) return;
        final boolean enabled = s.optBoolean("enabled", true);
        final String activeId = sectionOf(cfg, "music").optString("activeSourceId", "");
        final boolean isActive = id.equals(activeId);

        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        if (!isActive) {
            labels.add("设为首选音源");
            actions.add(() -> runApi(() -> api.selectMusicSource(id), "已切换首选音源", false));
        }
        if (index > 0) {
            labels.add("上移一位");
            actions.add(() -> runApi(() -> api.moveMusicSource(id, -1), null, false));
        }
        if (index < total - 1) {
            labels.add("下移一位");
            actions.add(() -> runApi(() -> api.moveMusicSource(id, 1), null, false));
        }
        labels.add("测试该音源");
        actions.add(() -> runApi(() -> api.testMusicSource(id), "音源测试可用", true));
        labels.add(enabled ? "停用该音源" : "启用该音源");
        actions.add(() -> runApi(() -> api.toggleMusicSource(id), enabled ? "已停用该音源" : "已启用该音源", false));
        labels.add("删除该音源");
        actions.add(() -> AppDialog.confirmDanger(this, "删除音源",
                "确定从音箱删除「" + s.optString("name", id) + "」吗？", "删除",
                () -> runApi(() -> api.deleteMusicSource(id), "已删除音源", false)));

        AppDialog.pick(this, s.optString("name", "音源操作"), labels, -1, which -> {
            if (which >= 0 && which < actions.size()) actions.get(which).run();
        });
    }

    private void runApi(final ApiCall call, final String okToast, final boolean replyDialog) {
        bg.execute(() -> {
            try {
                final JSONObject res = call.run();
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    applyResponse(res);
                    String reply = res.optString("reply", "");
                    if (replyDialog && !reply.isEmpty()) {
                        AppDialog.message(this, "测试结果", reply, "知道了", null);
                    } else {
                        String toast = !reply.isEmpty() ? reply : okToast;
                        if (toast != null && !toast.isEmpty()) Toast2.show(this, toast);
                    }
                });
            } catch (Throwable t) {
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    handleError(t, null);
                });
            }
        });
    }

    private void applyResponse(JSONObject res) {
        JSONObject c = res == null ? null : res.optJSONObject("config");
        if (c != null) {
            cfg = c;
            runBound(null);
        } else {
            loadConfig(null);
        }
    }

    private void bindMusicAndSkills() {
        music.clearRows();
        skills.clearRows();
        JSONObject m = sectionOf(cfg, "music");
        JSONObject s = sectionOf(cfg, "skills");
        JSONArray arr = m.optJSONArray("sources");
        ArrayList<String> ids = new ArrayList<>(), names = new ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null || !item.optBoolean("enabled", true)) continue;
                String id = item.optString("id", "");
                if (id.isEmpty()) continue;
                ids.add(id);
                String name = item.optString("name", "");
                names.add(name.isEmpty() ? id : name);
            }
        }
        if (ids.isEmpty()) {
            music.row(IconDraw.MUSIC, "当前音源", m.optString("sourceName", "").isEmpty()
                    ? "暂无可切换的音源" : m.optString("sourceName"), false);
        } else {
            picker("当前音源", "activeSourceId", m.optString("activeSourceId", ""),
                    ids.toArray(new String[0]), names.toArray(new String[0]));
        }
        picker("默认搜索平台", "source", m.optString("source", "all"),
                new String[]{"all", "tx", "wy", "kw", "kg", "mg"},
                new String[]{"全部聚合", "QQ 音乐", "网易云音乐", "酷我", "酷狗", "咪咕"});
        picker("优先音质", "quality", m.optString("quality", "320k"),
                new String[]{"128k", "320k", "flac"}, new String[]{"标准 128k", "高品质 320k", "无损 FLAC"});
        skills.switchRow(IconDraw.BOLT, "本地语音技能", "倒计时、音量、报时和点歌",
                s.optBoolean("enabled", false), v -> save("skills", "enabled", v));
        skills.switchRow(IconDraw.MUSIC, "播放前播报歌名", null,
                s.optBoolean("announceTrack", true), v -> save("skills", "announceTrack", v));
    }

    private void picker(String title, String key, String value, String[] ids, String[] labels) {
        int index = java.util.Arrays.asList(ids).indexOf(value);
        SettingsRow row = music.row(IconDraw.MUSIC, title, index < 0 ? "请选择" : labels[index], true);
        Ui.clickable(row, () -> AppDialog.pick(this, title, labels, index, which -> {
            if (which == index) return;
            if ("activeSourceId".equals(key)) runApi(() -> api.selectMusicSource(ids[which]), "已切换首选音源", false);
            else save("music", key, ids[which]);
        }));
    }

    private void save(String section, String key, Object value) {
        if (binding) return;
        try {
            patchConfig(section, new JSONObject().put(key, value), "已同步到音箱");
        } catch (JSONException e) {
            handleError(e, null);
        }
    }
}
