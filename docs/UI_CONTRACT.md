# 糖包音箱 · Java 层契约（唯一真相）

包名 `com.tangbao.speaker`，**纯 Android framework，零第三方依赖**，minSdk 19 / targetSdk 34。
所有 UI 用代码构建（不用 layout XML，除 `activity_home.xml` 允许），视觉令牌只允许来自 `ui.kit.Theme`。

## 0. 文件归属（严禁跨文件写）

| 归属 | 文件 |
|---|---|
| Lead | `core/CoreBridge.java`、`ui/kit/*`（Theme/Ui/IconDraw/SoftCard/IOSSwitch/IOSSlider/SegmentedControl/SettingsRow/SettingsSection/SettingsPage/Toolbar/WheelPicker/Toast2/Blur）、Rust 全部 |
| Agent D（主页） | `ui/HomeActivity.java`、`ui/ClockView.java`、`ui/WeatherView.java`、`ui/AlbumView.java`、`ui/CaptionStrip.java`、`ui/StatusOrb.java`、`ui/HomeChrome.java`、`res/layout/activity_home.xml`（可选） |
| Agent E（设置） | `ui/settings/SettingsActivity.java`、`VoiceSettingsActivity.java`、`InterruptSettingsActivity.java`、`DisplaySettingsActivity.java`、`AlbumSettingsActivity.java`、`WeatherSettingsActivity.java`、`NetworkSettingsActivity.java`、`AboutActivity.java`、`ui/settings/FolderPickerActivity.java` |
| Agent F（服务/数据） | `service/SpeakerService.java`、`service/TtsPlayer.java`、`service/AudioInput.java`、`service/AlarmSoundService.java`、`service/AlarmReceiver.java`、`service/BootReceiver.java`、`service/Notifier.java`、`data/Prefs.java`、`data/AlarmStore.java`、`data/Alarm.java`、`data/PhotoStore.java`、`util/Perms.java` |
| Agent G（闹钟 UI） | `ui/alarm/AlarmListActivity.java`、`ui/alarm/AlarmEditActivity.java`、`ui/alarm/RingActivity.java` |

## 1. 已有 kit API（直接调用，不要重写）

```java
// Theme：颜色常量 BG/CARD/CARD_HI/TEXT/TEXT_DIM/TEXT_FAINT/ACCENT/GREEN/ORANGE/RED/PURPLE/YELLOW；
// 圆角 R_CARD=22f/R_SHEET=28f；字号 T_HERO/T_TITLE/T_HEAD/T_BODY/T_SUB/T_TINY；
// Theme.dp(float)->float, Theme.dpi(float)->int, Theme.sp(float)->float,
// Theme.thin()/light()/regular()/medium()/clock(), Theme.alpha(int,float), Theme.mix(int,int,float)
// Ui：dp(float)->int, round(int,float)->GradientDrawable, roundStroke(...), gradient(int,int,float),
//     pressable(View,float radiusDp,int base,int pressed), text(Context,String,float sp,int color,Typeface),
//     column(Context), row(Context), lp(int,int), llp(int,int), pad(View,l,t,r,b), padH, margins,
//     paint(int,float,boolean stroke), clickable(View,Runnable), immersive(Activity), fullscreen(Activity)
// IconDraw：静态常量 MIC MIC_OFF GEAR CLOCK ALARM PHOTO CLOUD WIFI KEY INFO CHEVRON_R CHEVRON_L
//     CHECK PLUS CLOSE STOP SUN MOON SPEAKER LIST VOLUME WAVE INTERRUPT TEXT FOLDER BOLT
//     WEATHER_SUN WEATHER_CLOUD WEATHER_RAIN WEATHER_SNOW WEATHER_THUNDER WEATHER_FOG
//     THERMOMETER HUMIDITY BACK DOTS HEART TRASH BELL
//     IconDraw.draw(Canvas,int icon,float cx,float cy,float sizePx,int color)
// SoftCard(Context).radius(float).fill(int).noShadow().noBorder()  // 圆角+柔和阴影卡片
// IOSSwitch(Context)：setChecked(boolean[,boolean animate])、isChecked()、setOnCheckedChange(OnCheckedChange)
// IOSSlider(Context)：setValue(float)、getValue()、setOnValueChange(OnValueChange)、showValue(boolean,String)
// SegmentedControl(Context)：setItems(String[],int)、getSelected()、setSelected(int,boolean)、setOnSelect(OnSelect)
// SettingsPage(Activity,String title)：section(String header)->SettingsSection、note(String)、
//     primaryButton(String,Runnable)、ghostButton(String,Runnable)、custom(View)、toolbar()、content()
// SettingsSection：row(icon,title,subtitle,chevron)、valueRow(icon,title,value,Runnable)、
//     switchRow(icon,title,subtitle,checked,OnCheckedChange)、sliderRow(icon,title,value,OnValueChange)、
//     segmentRow(icon,title,String[],selected,OnSelect)、custom(icon,title,subtitle,View right)
// WheelPicker(Context)：setItems(String[])、setSelected(int,boolean)、getSelected()、getValue()、setOnChange(OnChange)
// Toast2.show(Activity,String)
// Blur.blur(Bitmap,float radiusPx)->Bitmap
```

## 2. Rust → Java 事件协议（`CoreBridge.Listener.onEvent(type, json)`）

```json
{"type":"state","state":"sleep|waked|listening|thinking|speaking|followup","since_ms":123}
{"type":"wake","word":"糖包糖包","score":0.71}
{"type":"asr_partial","text":"今天"}
{"type":"asr_final","text":"今天天气怎么样"}
{"type":"reply_delta","text":"北京"}
{"type":"reply_final","text":"北京今天晴，12 到 22 度。"}
{"type":"speak_start","engine":"cloud|system","sample_rate":24000,"text":"北京今天晴…","rate":0.5}
{"type":"speak_end","interrupted":false}
{"type":"barge_in","mode":"keyword|any","score":0.66}
{"type":"enroll","stage":"start|sampling|ok|fail","ok":true,"msg":"请说 糖包糖包"}
{"type":"weather","city":"北京","temp":12.0,"code":1,"high":22.0,"low":12.0,"desc":"大部晴朗"}
{"type":"error","code":"asr","msg":"网络连接失败"}
{"type":"log","level":"info","msg":"..."}
{"type":"notice","level":"warn","msg":"本机没有硬件 AEC，实时打断已自动降级为唤醒词打断"}
```
- 事件 `asr_final` / `reply_delta` / `reply_final` / `speak_start` / `speak_end` / `utterance` 可携带非零 `turn_id`（轮次号，旧版本忽略即可），用于追踪同一轮从识别到播报的归属；`0` 或缺失表示非对话轮次（如连通性测试）。
- `speak_start.engine=="cloud"`：Java 用 `CoreBridge.readTtsPcm(byte[])` 循环拉 PCM 写 AudioTrack（采样率 = sample_rate，16bit 单声道）。
- `speak_start.engine=="system"`：Java 用 `android.speech.tts.TextToSpeech` 播 `text`，语速 `0.6+0.8*rate`，播完调 `CoreBridge.notifyPlayback(false)`；开播前 `notifyPlayback(true)`。

## 3. Rust 同步命令（`CoreBridge.request(json) -> json`）

```json
{"cmd":"enroll_start","name":"糖包糖包"}   -> {"ok":true}
{"cmd":"enroll_stop"}                      -> {"ok":true,"saved":true}
{"cmd":"enroll_cancel"}                    -> {"ok":true}
{"cmd":"templates"}                        -> {"ok":true,"words":["糖包糖包"],"ready":true}
{"cmd":"delete_template","name":"糖包糖包"} -> {"ok":true}
{"cmd":"alarm_next","alarm":{...},"nowMs":123,"weekday":1} -> {"ok":true,"nextAtMs":123}
{"cmd":"weather_refresh"}                  -> {"ok":true}
{"cmd":"stop_speak"}                       -> {"ok":true}
{"cmd":"start_listen"}                     -> {"ok":true}
{"cmd":"diag"}                             -> {"ok":true,"version":"1.0.0","vad_db":-52.3,"templates":2}
{"cmd":"set_config","json":{...}}          -> {"ok":true}
```

诊断命令及 Web `/api/status` 的 `stage` 可返回 `timings`。按 `asr_ms`、`organize_ms`、`llm_first_token_ms`、`llm_ms`、`tool_ms`、`tts_split_ms`、`tts_synth_ms`、`tts_play_ms` 分别统计最近 64 个样本。各项包含 `count`、`p50`、`p95`，使用最近秩法，单位为毫秒。无样本时对应项省略。单轮多次工具或模型请求分别计样，数据仅驻留内存。`rate_limit_remaining_ms` 随单调时钟递减至零（按当前 provider/账号隔离显示，切账号不串冷却）。其中 `tts_split_ms` 为该轮模型首个正文增量到首个可朗读分句送入 TTS 通道的耗时（每轮最多计一次），`tts_synth_ms` 为单句云端 TTS 合成耗时，`tts_play_ms` 为进入 `Speaking` 播放到 `on_playback_end` 的实际播放时长。`runtime` 额外包含 `configListeners`（`Prefs` 监听数）、`coreListeners`（`CoreBridge` 监听数）与 `serviceBindings`（当前存活的服务绑定对数）。

## 4. `data/Prefs`（Agent F 实现，所有人调用）

```java
public final class Prefs {
    public interface Listener { void onConfigChanged(JSONObject cfg); }
    public static JSONObject config(Context c);                  // 完整配置对象（含默认值）
    public static String configJson(Context c);
    public static void patch(Context c, String jsonPatch);        // 深度合并 + 持久化 + 通知 Rust + 通知 Listener
    public static void addListener(Listener l);
    public static void removeListener(Listener l);
    public static boolean getBool(Context c, String path, boolean def);   // path 形如 "dialog.continuous"
    public static int getInt(Context c, String path, int def);
    public static float getFloat(Context c, String path, float def);
    public static String getString(Context c, String path, String def);
    public static void setBool(Context c, String path, boolean v);
    public static void setInt(Context c, String path, int v);
    public static void setFloat(Context c, String path, float v);
    public static void setString(Context c, String path, String v);
    public static boolean serviceOn(Context c);                   // 用户是否开启了常驻聆听
    public static void setServiceOn(Context c, boolean on);
}
```

## 5. `service/SpeakerService`（Agent F 实现，Agent D 使用）

```java
public class SpeakerService extends Service {
    public static final String ACTION_EVENT = "com.tangbao.speaker.EVENT";     // extras: "type","json"
    public static final String ACTION_STATE = "com.tangbao.speaker.STATE";     // extras: "state"
    public static final String ACTION_DIAG  = "com.tangbao.speaker.DIAG";      // extras: "json"
    public static void start(Context c);      // 若已开则忽略；内部 startForeground
    public static void stop(Context c);
    public static boolean isRunning();
    public static void command(Context c, String cmdJson);   // 转发给 CoreBridge.request，结果以 ACTION_EVENT(type="cmd_result") 广播
}
```
要求：
- 前台通知（26+ 建 channel），文案「糖包音箱 · 正在聆听」，带「停止」action。
- AudioRecord：待机优先 `VOICE_RECOGNITION`（远场增益/降噪），失败回退 `MIC`；播放/对话会话优先 `VOICE_COMMUNICATION`（HAL AEC/NS）并切 `MODE_IN_COMMUNICATION`，16k/单声道/16bit；buffer 320 采样（20ms）。
- 采集线程：手动增益（仅关闭自动增益时）→ `CoreBridge.processAndPushPcm`（Rust 原地动态增益并送入 VAD/回声门/录音，同时写回 Java 帧）→ `LocalKws.feedAndDispatch` 吃同一帧处理结果；非 `VOICE_COMMUNICATION` 链路且 `AcousticEchoCanceler` 成功 `setEnabled(true)` 时 attach。链路打开后向核心上报实际 `aec` 状态。
- 播放线程：`speak_start(engine=cloud)` 后每 20ms 拉 PCM 写 AudioTrack（STREAM_MUSIC，采样率来自事件）；`speak_end` 或 `stop_speak` 时 flush 并停。
- 系统 TTS：`TextToSpeech` 初始化一次，`speak_start(engine=system)` 时播报；`QUEUE_FLUSH`。
- 全部 Rust 事件转发成 `ACTION_EVENT` 广播；`state` 事件额外发 `ACTION_STATE`。
- 唤醒锁：服务存活期间持有 `PARTIAL_WAKE_LOCK`。
- 配置文件变化（`Prefs` Listener）→ `CoreBridge.setConfig(json)`。

## 6. `data/Alarm` / `AlarmStore`（Agent F 实现，Agent G 使用）

```java
public class Alarm {
    public String id; public int hour, minute; public boolean enabled;
    public String label; public int[] repeat;      // 1..7，空=仅一次
    public String ringtone;                        // "system" 或铃声 uri
    public boolean vibrate; public int fadeSec, snoozeMin; public boolean speakWeather;
    public long nextAtMs;
    public Alarm copy();
}
public final class AlarmStore {
    public static java.util.List<Alarm> all(Context c);
    public static Alarm get(Context c, String id);
    public static void save(Context c, Alarm a);        // upsert + 重排
    public static void delete(Context c, String id);
    public static void setEnabled(Context c, String id, boolean on);
    public static void rescheduleAll(Context c);
    public static String describeRepeat(int[] repeat);  // "每天"/"工作日"/"周一,周三"/"仅一次"
}
```

## 7. `data/PhotoStore`（Agent F 实现，Agent D/E 使用）

```java
public final class PhotoStore {
    public static java.util.List<String> list(Context c, String folder);  // 图片绝对路径（jpg/jpeg/png/webp/bmp）
    public static android.graphics.Bitmap load(String path, int maxW, int maxH);
    public static void clearCache();
}
```

## 8. `util/Perms`（Agent F 实现，D/E/G 使用）

```java
public final class Perms {
    public static boolean hasMic(Context c);
    public static boolean hasNotif(Context c);
    public static boolean hasImages(Context c);
    public static void ensure(Activity a, int requestCode, String... which); // which: "mic"/"notif"/"images"
    public static boolean allGranted(Context c);
}
```

## 9. 页面职责

### HomeActivity（D）
横屏常驻主页：
- 背景 `AlbumView`（相册轮播 + Ken Burns + 交叉淡入 + 暗化 scrim）；无相册时用深色渐变 + 缓慢呼吸光晕。
- 左上：`ClockView`（HH:mm 超大细体 + 日期/星期）；右上：`WeatherView`（温度/描述/最高最低/图标，点击刷新）。
- 中央：`StatusOrb`（呼吸圆环，颜色随状态：sleep 灰蓝 / listening 蓝 / thinking 紫 / speaking 绿），下方一行状态文案。
- 底部：`CaptionStrip`（字幕，最多 `ui.captionLines` 行，流式逐字；无对话时隐藏）。
- 右下角竖排圆钮：设置（GEAR）、闹钟（ALARM）、相册（PHOTO）、麦克风开关（MIC/MIC_OFF）。
- 交互：点 orb = 停止播报/立即聆听；长按 orb = 打开设置；双击背景 = 全屏时钟（隐藏 chrome）；点击字幕区 = 清空。
- 首次启动（配置里 `asr.endpoint` 或 `llm.endpoint` 为空）显示一张引导卡片：「先配置语音服务 →」跳 NetworkSettingsActivity。
- 状态栏/导航栏沉浸；保持屏幕常亮（`FLAG_KEEP_SCREEN_ON`，配置 `ui.screenOffMin>0` 时改为定时息屏）。
- 监听 `ACTION_STATE`/`ACTION_EVENT`，实时更新 orb/字幕；`Toast2` 提示错误。
- 权限：进入时 `Perms.ensure(this, 100, "mic","notif")`；未授权显示遮罩引导。

### SettingsActivity（E）
分组列表（每组一个 SettingsSection）：
- 语音与唤醒 → VoiceSettingsActivity
- 打断与对话 → InterruptSettingsActivity
- 显示与字幕 → DisplaySettingsActivity
- 相册背景 → AlbumSettingsActivity
- 天气 → WeatherSettingsActivity
- 语音服务（ASR/LLM/TTS 端点与密钥）→ NetworkSettingsActivity
- 闹钟 → AlarmListActivity
- 关于与自检 → AboutActivity
顶部再加一张「运行状态」卡片：服务开关、唤醒词就绪数、麦克风权限、云端配置状态。

### VoiceSettingsActivity（E）
- 唤醒开关；**唤醒灵敏度三档分段控件**（更灵敏 / 标准 / 更保守 → 写 `wake.level`，
  并同步派生 `wake.sensitivity` / `wake.threshold` / `wake.kwsThreshold` / `wake.kwsScore`）；
- 唤醒词列表：内置四组开关 + 自定义中文唤醒词（逗号/换行分隔，自动转拼音音素）；
- 「诊断工具」开关（默认折叠）：仅展示只读采集链路状态与「实时输入电平」自检（`diag.vad_db`，每 500ms 刷新）。
- 唤醒门限、关键词增益、输入增益、AGC、AEC 等已全部交由算法自动管理，界面不再暴露旋钮。

### InterruptSettingsActivity（E）
- 连续对话开关（`dialog.continuous`）+ 追问等待三档分段控件（短 4s / 中 6s / 长 10s → `dialog.followupMs`）；
- **「允许说话打断」总开关**：开 → `dialog.bargeIn = auto`，关 → `off`。
- 打断模式、无 AEC 自动降级、`bargeRatio`、`bargeMinMs`、`bargeGraceMs` 均由算法内部自适应管理，不再暴露 UI。

### DisplaySettingsActivity（E）
字幕开关、字幕行数、24 小时制、亮度、夜间自动变暗、息屏时间、时钟样式（hero/minimal）。

### AlbumSettingsActivity（E）
相册开关、选择文件夹（`FolderPickerActivity`）、切换间隔、随机、Ken Burns、暗化程度、预览。

### WeatherSettingsActivity（E）
城市输入 + 定位按钮（可选：用 `LocationManager` 取经纬度）、刷新间隔、立即刷新（`weather_refresh`）、显示最近一次结果。

### NetworkSettingsActivity（E）
ASR / LLM / TTS 三段：endpoint、apiKey（密码输入框）、model、语言/音色/语速；「测试连接」按钮：
- ASR：`{"cmd":"diag"}` + 提示需实际说话；
- LLM：直接 `request({"cmd":"test_llm"})`（Rust 侧发一句 "你好" 并返回前 40 字）；
- TTS：`{"cmd":"test_tts","text":"你好，我是糖包音箱"}`。
底部「保存并应用」→ `Prefs.patch`。

### AboutActivity（E）
版本、Rust 核心版本（`diag.version`）、设备型号/系统版本/ABI、唤醒模板数、隐私说明（音频仅本地唤醒判断，云端仅在唤醒后上传）、开源许可。

### AlarmListActivity / AlarmEditActivity / RingActivity（G）
- 列表：大号时间 + 重复描述 + 开关；空态引导；底部「+ 添加闹钟」。
- 编辑：WheelPicker 时/分、重复星期圆钮、标签输入、铃声（系统默认/静音）、震动、渐强秒数、贪睡分钟、播报天气；保存/删除。
- 响铃：全屏（`showOnLockScreen`），超大时间 + 标签 + 「贪睡 9 分钟」/「停止」两个大圆钮；音量渐强（`AlarmSoundService`）；`speakWeather=true` 时用系统 TTS 播「早上好，今天北京晴，12 到 22 度」。

## 10. 硬性约束
1. **不要**引入任何第三方库、AndroidX、Kotlin、layout 里的 ConstraintLayout。
2. 所有颜色/字号/圆角从 `Theme` 取；不许硬编码新颜色（透明度叠加可用 `Theme.alpha`）。
3. 每个 Activity 必须 `Ui.immersive(this)`（主页用 `Ui.fullscreen`）。
4. 代码注释用中文，public 类/方法写 Javadoc 一句话说明。
5. API 19 兼容：不用 `java.time`、不用 `Objects.requireNonNull` 之外的新 API、不用 lambda 之外的 Java8 特性（lambda 可用，D8 会脱糖）。
6. 不要写 `System.exit`、不要 `Thread.stop`、不要在 UI 线程做 IO。
