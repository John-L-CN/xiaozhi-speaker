# 配置模型（Java 与 Rust 共享，唯一真相）

存储：`SharedPreferences("xiaozhi")` 里键 `config_json` 保存整份 JSON；Rust 通过
`nativeSetConfig(json)` 拿到同一份内容。**任何新增字段必须同时改 Java 默认值与 Rust 结构体**。

```json
{
  "wake": {
    "enabled": true,
    "threshold": 0.62,
    "sensitivity": 0.5,
    "kwsThreshold": 0.15,
    "kwsScore": 2.5,
    "cooldownMs": 1200,
    "words": ["糖包糖包", "你好糖包", "糖包你好"]
  },
  "dialog": {
    "continuous": true,
    "followupMs": 6000,
    "maxTurns": 12,
    "bargeIn": "keyword",
    "bargeRatio": 1.45,
    "bargeMinMs": 320,
    "bargeGraceMs": 260
  },
  "audio": {
    "inputGain": 1.0,
    "aec": true,
    "sampleRate": 16000
  },
  "asr": { "provider": "doubao", "doubaoOrganize": true, "endpoint": "", "apiKey": "", "model": "whisper-1", "language": "zh" },
  "llm": {
    "provider": "deepseek_web", "endpoint": "", "apiKey": "", "model": "deepseek-web",
    "systemPrompt": "你是这台智能音箱的语音助手。回答口语化、简洁，控制在两句以内，不要使用 Markdown。",
    "maxTokens": 300, "temperature": 0.6, "reasoningEffort": "none"
  },
  "tts": {
    "engine": "doubao", "endpoint": "", "apiKey": "", "model": "tts-1",
    "voice": "alloy", "speed": 1.0, "rate": 0.5
  },
  "weather": { "city": "北京", "lat": 39.9042, "lon": 116.4074, "refreshMin": 30, "unit": "c" },
  "ui": {
    "subtitles": true, "captionLines": 3, "clock24h": true,
    "brightness": 0.85, "nightDim": true, "screenOffMin": 0,
    "clockStyle": "hero", "lyrics": true,
    "lyricPosition": "bottom", "lyricAlign": "center"
  },
  "album": { "enabled": true, "folder": "", "intervalSec": 20, "shuffle": true, "kenBurns": true, "dim": 0.35 },
  "music": {
    "base": "", "searchPath": "/search?keyword={keyword}&page=1&limit={limit}",
    "urlPath": "/url?id={id}", "directUrl": "", "timeoutMs": 15000, "limit": 8
  },
  "skills": { "enabled": true, "announceTrack": true },
  "xiaozhi": {
    "enabled": false,
    "otaUrl": "https://api.tenclass.net/xiaozhi/ota/",
    "wsUrl": "", "token": "",
    "deviceMac": "02:xx:xx:xx:xx:xx", "clientId": "<uuid>",
    "mode": "manual",
    "asrMode": "cloud",
    "allowPhoto": false
  },
  "update": { "enabled": true },
  "web": {
    "enabled": true,
    "port": 8080,
    "pin": "",
    "showHint": true
  }
}
```

### 小智（`xiaozhi`）

| 字段 | 取值 | 说明 |
|---|---|---|
| `asrMode` | `cloud`（保留兼容字段，界面已不暴露） | 小智 AI 官方云端通道已下线，运行时不再读取该字段 |
| `mode` | `manual`（默认）/ `auto` / `realtime` | 实际下发：`auto`、空值统一按 `manual` 发送，句尾由设备本地 VAD 判定并在静音 1.6s 后发 `listen stop`，服务端不会在用户停顿处提前断句；`realtime` 原样透传（需服务端 AEC） |
| `deviceMac` / `clientId` | MAC / UUID | OTA 认设备用；`clientId` 必须是 UUID，否则 400 `Invalid client ID` |
| `wsUrl` / `token` | 空 = 走 OTA | 手填可跳过 OTA（调试/自建服务） |
| `allowPhoto` | `false`（默认）/ `true` | 允许小智在对话中调用 `self.camera.take_photo` 拍照；需同时授予系统相机权限，关闭时工具不会出现在 `tools/list` 中 |

**迁移**：`mig_version < 17` 会把 `xiaozhi.enabled` 强制写为 `false`；`xz_*` 命令与 `/api/xiaozhi/*` 接口返回已下线。`mig_version < 18` 时，仍在使用旧品牌默认唤醒词（小智四词）的配置会迁移为糖包三词，自定义唤醒词保持不变。`deviceMac` / `clientId` 等字段只用于旧配置兼容和身份保留。

### 语音识别（`asr`）

| 字段 | 取值 | 说明 |
|---|---|---|
| `provider` | `doubao`（默认）/ `openai` | `doubao` = 豆包输入法 ASR：匿名注册设备（凭据存 `files/doubao_asr_credentials.json`，不入库），16 kHz 单声道 i16 PCM 直传；识别文本直接进入本地 LLM。`openai` = OpenAI 兼容 ASR。不再存在小智云端 Opus/STT 路径。 |
| `doubaoOrganize` | `true`（默认）/ `false` | 仅 `provider=doubao`：ASR 定稿后再调豆包「智能文字整理 / 智能纠错」（`/api/v2/ai/text_organization`，scene=6），纠错、补标点、去口头语。失败或不改写时沿用原始识别文本。 |
| `endpoint` / `apiKey` / `model` / `language` | — | 仅 `provider=openai` 使用：OpenAI 兼容 `POST {endpoint}/audio/transcriptions`（multipart WAV）。`provider=doubao` 时可留空。 |

未配置 `provider` 时缺省 `doubao`；旧配置如仍写着 `openai` 且 `endpoint` 为空，会按 `openai` 的未就绪路径提示配置。

### 直连模式大模型与视觉（`llm`）与语音合成（`tts`）

当前固定为直连模式（`xiaozhi.enabled` 恒 `false`）：`asr` 默认 `doubao`，`tts` 默认 `doubao`（逆向豆包 TTS，详见 `docs/DOUBAO_TTS.md`），`llm` 默认 `deepseek_web`（逆向 DeepSeek 网页版，详见 `docs/WEB_LLM.md`），同时支持任意 OpenAI 兼容 API：

| 字段 | 默认值 | 说明 |
|---|---|---|
| `llm.provider` | `"deepseek_web"` | `deepseek_web`（默认，逆向 DeepSeek 网页，免 API Key）/ `doubao_web`（逆向豆包网页，与 TTS 共用 Cookie）/ `deepseek` / `qwen` / `siliconflow` / `ark` / `tokenrhythm` / `openai` / `custom` |
| `llm.endpoint` | `""` | OpenAI 兼容接口地址；逆向网页 provider 不使用 |
| `llm.apiKey` | `""` | 官方 API Key；`provider=deepseek_web` 时保存 DeepSeek 网页 `localStorage.userToken` 的 `.value` |
| `llm.model` | `"deepseek-web"` | 默认 LLM 的模型标识；`doubao_web` 可选 `doubao-fast` / `doubao-turbo` / `doubao-pro` / `doubao-lite` / `doubao-auto` / `doubao-think` |
| `llm.reasoningEffort` | `"none"` | 思考等级（OpenAI 兼容 `reasoning_effort`）：`"none"`（默认关闭思考，语音最快）/ `"default"`（不传，按模型默认）/ `"minimal"` / `"low"` / `"medium"` / `"high"` |
| `llm.visionEndpoint` / `llm.visionApiKey` / `llm.visionModel` | `""` | 可选多模态视觉模型配置；官方 API 模式留空时复用主 `llm`，逆向网页通道需单独填写 OpenAI 兼容视觉接口；由「允许 AI 拍照」开关控制 |
| `llm.memoryEnabled` | `true` | 直连模式长期记忆总开关；持久化保存在 `{files_dir}/direct_memory.json`（最多 60 条，单条 ≤ 200 字） |
| `llm.webSearchEnabled` | `true` | 直连模式联网搜索总开关 |
| `llm.webSearchMode` | `"auto"` | `"auto"`（通义千问自动透传 `enable_search`，DeepSeek 等其他接口自动挂载 `self.web.search` 工具）/ `"native"` / `"tool"` |
| `llm.searchProvider` | `"builtin"` | `"builtin"`（内置免费搜索，免 Key）/ `"bocha"` / `"tavily"` / `"searxng"` |
| `llm.searchEndpoint` / `llm.searchApiKey` | `""` | 仅自定义搜索源使用；`searchApiKey` 自动脱敏不外泄 |
| `tts.engine` | `"doubao"` | `"doubao"`（默认，逆向豆包 TTS）/ `"cloud"`（自定义 OpenAI `/audio/speech`）/ `"system"`（Android 系统 TTS）；云端或豆包异常时自动回退系统 TTS |
| `tts.doubaoVoice` | `"zh_female_wenroutaozi_uranus_bigtts"` | 豆包 TTS 音色 StyleID |
| `tts.doubaoSpeed` | `1.0` | 豆包 TTS 语速（0.5 ~ 2.0） |

> 豆包 TTS 登录 Cookie 单独存储在 `{files_dir}/doubao_tts_credentials.json`（Unix `0600` 权限），不写入 `config_json`，日志/配置导出自动脱敏。

### 唤醒灵敏度档位（`wake.level`）

用户侧只有一个唤醒灵敏度旋钮：三档单选。一个档位同时决定灵敏度、端侧 KWS 门限与 DTW 兜底阈值，
两套引擎对同一档位的含义完全一致（表定义见 `rust/core/src/config.rs` 与 `WakeWords.java`）：

| `wake.level` | 界面 | 灵敏度 | KWS 门限 `#` | DTW 兜底阈值 | KWS 加权 `:` |
|---|---|---|---|---|---|
| `sensitive` | 更灵敏 | 0.85 | 0.12 | 0.553 | 2.5（固定） |
| `standard` | 标准 | 0.62 | 0.15 | 0.604 | 2.5（固定） |
| `conservative` | 更保守 | 0.30 | 0.20 | 0.674 | 2.5（固定） |

- 写入 `wake.level` 时同时把 `sensitivity` / `threshold` / `kwsThreshold` / `kwsScore` 派生落盘，
  不会再出现「灵敏度一动就把手调门限清零」这类互相覆盖。
- **旧配置兼容**：`wake.level` 为空串（默认）时完全沿用旧行为——手调 `kwsThreshold`（>0）优先，
  否则按旧灵敏度公式 `50-50*s`；`kwsScore` 原样生效；DTW 仍用 `0.74-0.22*s`。
  旧用户改过一次档位后，旧门限/加权由档位统一接管。
- `wake.kwsThreshold` / `wake.kwsScore` / `wake.sensitivity` 保留为兼容字段，界面不再暴露；
  设置页原本的三个滑块（唤醒灵敏度、唤醒门限、关键词增益）合并为这一个档位分段控件。

`wake.words` 是唤醒词数组，每项可以是内置名或一行拼音音素：

| 写法 | 例子 | 说明 |
|---|---|---|
| 内置名 | `糖包糖包`、`你好糖包`、`糖包你好` | 免录音，直接生效；旧版小智默认词保留为兼容预设，自定义词仍按拼音自动转音素 |
| 中文自定义 | `小爱同学` | 2~10 个汉字，自动转成拼音音素（pinyin4j）；设置页「自定义唤醒词」与 Web 后台均可填写 |
| 自定义音素 | `x iǎo zh ì @小智` | 空格分隔声母/带调韵母，`@` 后是显示名；未知音素会被跳过并回退默认 |
| 自定义带调参 | `x iǎo zh ì :3.0 #0.12 @小智` | 自带 `:` 加权 / `#` 门限，此时不再被全局配置覆盖 |

端侧唤醒跑的是 sherpa-onnx KWS（keywords.txt）。

- 每一行的 `:` 加权与 `#` 门限由 `wake.level` 统一换算（见上表）：加权固定 2.5，门限取档位值；
  旧配置（`level` 为空）沿用旧规则——手调 `kwsThreshold` 优先、`kwsScore` 原样生效。
- 用户自己在唤醒词行里写死的 `:` / `#` 仍然优先，不被全局配置覆盖。
- 旧字段含义：`wake.kwsThreshold` 默认 0.15（0 = 跟随灵敏度，范围 0.05~0.60），
  `wake.kwsScore` 默认 2.5（范围 1.0~4.0）；两者界面已不再暴露，仅用于旧配置兼容。
- 录音模板（MFCC+DTW）只在 KWS 不可用时兜底，阈值由同一档位换算（`0.74 - 0.22 * 灵敏度`，
  0.35~0.95，越大越严）。

### 打断（`dialog.bargeIn`）

| 值 | 界面 | 行为 |
|---|---|---|
| `auto` / `any` | 允许说话打断 = 开（自动） | 播报中任何说话都打断；检测到强回声且采集链路未启用 AEC 时自动降级为「唤醒词」打断 |
| `keyword` | 高级调试：唤醒词 | 播报中喊唤醒词才打断 |
| `off` | 允许说话打断 = 关 | 播报时不理人声 |

`auto` 与 `any` 在引擎里等价；`auto` 是界面写入的新值（语义更清晰），旧配置里的 `any` 继续有效。
界面只保留「允许说话打断」开关：开 → `auto`，关 → `off`。打断模式、自动降级与
`bargeRatio`、`bargeMinMs`、`bargeGraceMs` 由算法内部管理，界面（App 与 Web 后台）已不再暴露。

### 音乐源（`music`）

兼容洛雪音乐生态的 HTTP 服务：`{base}` + `searchPath`（`{keyword}`/`{limit}` 占位）+ `urlPath`（`{id}` 占位）。
解析时兼容多种返回结构（`data[]` / `data.list[]` / `songs[]`，字段 `name|songname|title`、
`singer|artist|artists`、`id|songmid|hash`），取流兼容 `data:"url"` / `data.url` / `url`。
`directUrl` 非空时直接播这个地址（调试/单曲循环用）。

### 本地技能（`skills`）

`enabled` 打开后，识别文本先过本地意图解析（`rust/core/src/skills.rs`），命中就直接执行、
不走云端，零延迟且断网可用：倒计时/取消倒计时/设闹钟/播放暂停切歌/音量增减与静音/报时/日期/天气/查询 Web 后台地址/停止。
未命中才交给云端对话。

### 自动更新（`update`）

| 字段 | 默认值 | 说明 |
|---|---|---|
| `enabled` | `true` | 启动时经 GitHub 国内镜像检查最新 Release 并自动下载新版；由 Android `UpdateManager` 消费，Rust 仅保留字段 |

关闭后不再后台检查或自动重试；「设置 → 关于与自检 → 软件更新」里的手动检查仍可用。详见 [`UPDATE.md`](UPDATE.md)。

### Web 后台管理（`web`）

| 字段 | 默认值 | 说明 |
|---|---|---|
| `enabled` | `true` | 是否启动设备内置局域网 HTTP 管理服务（独立于常驻语音聆听服务） |
| `port` | `8080` | 监听端口（1024–65535），被占用时自动向后顺延最多 10 个端口 |
| `pin` | `""` | 访问密码（PIN）；空串代表局域网免密直连，非空时需登录签发 HttpOnly Cookie 或带 `X-Admin-Pin` 请求头 |
| `showHint` | `true` | 是否在设备主屏底部与引导卡片显示当前局域网访问地址 |

字段语义要点：

- `dialog.bargeIn`: `"off" | "keyword" | "auto" | "any"`
  - `off`：播报时完全不响应打断，只能点屏幕上的「停止」。
  - `keyword`：播报时必须再次命中唤醒词才打断（抗噪最强，适合无 AEC 设备）。
  - `auto` / `any`：播报时任何人声（超过自适应回声门）持续 `bargeMinMs` 即打断；
    强回声且无 AEC 时自动降级为 `keyword`。
- `bargeRatio`：回声门倍数（兼容保留字段，已从 App/Web 界面移除）。实际门限为
  `回声峰值 + max(20·log10(ratio), 9dB)`；原可调区间 1.15~2.60 对应的 `20·log10(ratio)`
  恒小于 9dB，滑块实际不起作用，由算法内部统一管理。
- `bargeMinMs` / `bargeGraceMs` / `bargeAutoFallback`：已由算法内部自适应管理，从 App/Web 界面移除，
  仅保留 JSON 字段兼容旧配置。
- `audio.autoGain` / `audio.inputGain` / `audio.aec`：已由自动音频管线统一管理，从 App/Web 界面移除
  （仅保留诊断工具中的只读采集状态与电平监测）。`autoGain` 开启时忽略手动 `inputGain`，避免双重放大削波。
- `ui.clockScale`：时钟大小 0.6~1.8（1.0 = 自适应基准字号），主屏与 Web 后台共用。
- `ui.clockAlign`：时钟水平位置 `left` / `center` / `right`。
- `ui.clockOffsetY`：时钟上下偏移 -60~60（dp，正数向下）。
- `ui.autoHideMs`：底部控制栏与 Web 提示无操作后自动隐藏的毫秒数（左上角状态与右上角天气常驻），
  默认 5000；`0` = 不自动隐藏；点屏幕或双击可唤回。范围 0~60000。
- `ui.lyrics`（默认 `true`）：播放音乐时是否在首页显示同步歌词；绘本、纯音乐或取不到歌词时自动隐藏。
  歌词优先从已配置的洛雪聚合源 `/lyric` 获取，失败后依次回退 QQ 音乐、网易云的公开歌词接口；
  匹配会同时核对歌名与歌手，避免翻唱/同名曲套错歌词。
- `ui.lyricPosition`：歌词条位置，`bottom`（默认，播放坞栏上方）/ `top`（顶栏下方）。
- `ui.lyricAlign`：歌词对齐，`left` / `center`（默认）/ `right`。应用「外观与显示 → 音乐歌词」与
  Web 后台「外观与相册」共用这三项配置。
- `wake.level`：统一唤醒灵敏度档位（`conservative` / `standard` / `sensitive`），见上文唤醒词小节；
  界面与 Web 后台的唯一唤醒灵敏度控件。为空串表示旧配置，沿用旧字段。
- `wake.sensitivity` 0..1：旧字段（映射 `threshold = 0.74 - 0.22 * sensitivity`）；设置了 `level` 时被档位覆盖。
- `wake.kwsThreshold` / `wake.kwsScore`：旧字段（端侧 sherpa KWS 的 `#门限` / `:加权`）；设置了 `level` 时由档位派生，原值不再生效。
- `wake.words`：模板名。模板本体存 `files/wake/<hash>.json`（Rust 管理），
  词表为空时唤醒功能不可用（UI 引导录制）。
- `tts.engine`: `"doubao"`（默认，逆向豆包 TTS）或 `"cloud"`（OpenAI 兼容 `/audio/speech`）或 `"system"`（安卓自带 TTS，离线可用）。
- `tts.rate`：系统 TTS 语速 0..1，映射 `setSpeechRate(0.6 + 0.8*rate)`。
- `weather.lat/lon` 为 0 时由 `geocode(city)` 自动补全。
- `album.mode`：背景来源，`video`（默认，内置 10 秒静音循环视频）、`html`、`photos`、`none`。
- `album.videoSource`：视频来源，默认 `builtin://default_loop`（内置循环视频，前 5 秒正放 + 倒放；**1280×720 / 24fps / H.264 High@4.1 / CRF 18** 高保真编码，无音轨，faststart）。播放音乐时的卡顿已在线程层修复（MediaPlayer 移出主线程），无需再降分辨率。
- `album.htmlSource`：HTML 来源，默认 `builtin://starry_night`（内置《星月夜》）。
- `album.folder`：相册目录绝对路径（`photos` 模式使用）。

## 闹钟规则（`Alarm.rules`，多选 OR）

规则由 Rust 解释（`rust/core/src/alarm.rs`），Java 只存 JSON。一条闹钟可以挂多条规则，
任意命中即响；同一天命中多条时取最早的时间。

```json
{"kind":"once","date":"2026-12-25"}
{"kind":"daily"}
{"kind":"weekdays","days":[1,3,5]}
{"kind":"legalWorkday"}
{"kind":"legalRestDay"}
{"kind":"interval","days":3,"anchor":"2026-12-01"}
{"kind":"monthlyDay","day":31}
{"kind":"monthlyDay","day":-1}
{"kind":"specificDates","dates":["1225","2026-05-01"]}
{"kind":"shift","anchor":"2026-12-14","cycle":["day","night","off","off"],
 "dayHour":7,"dayMinute":30,"nightHour":19,"nightMinute":30}
{"kind":"bigSmallWeek","big":true,"anchorMonday":"2026-12-07"}
```

- `legalWorkday` / `legalRestDay` 查节假日日历（`files/holidays/{year}.json`，来源
  [NateScarlet/holiday-cn](https://github.com/NateScarlet/holiday-cn)，CC0），能正确处理
  春节/国庆与**调休补班**；没有数据时退回「周一~周五」并在设置页标 `stale`。
- `shift` 的 `cycle` 元素只能是 `"day"`（白班）/`"night"`（夜班）/`"off"`（休息），
  周期长度任意（上二休二、白夜休休、四班三倒都能描述），白/夜班可以不同时间。
- `bigSmallWeek`：`anchorMonday` 所在的周按 `big` 解释，之后一周隔一周交替；大周六天班、小周五天班。

## 闹钟数据（独立文件 `files/alarms.json`）

```json
{ "alarms": [ {
  "id": "a1712", "hour": 7, "minute": 30, "enabled": true,
  "label": "起床", "repeat": [1,2,3,4,5],   // 1=周一 … 7=周日，空数组=仅一次
  "ringtone": "system", "vibrate": true, "fadeSec": 20, "snoozeMin": 9,
  "speakWeather": true, "nextAtMs": 0
} ] }
```

`nextAtMs` 由 Rust `alarm::next_trigger` 计算，Java 用它去 `AlarmManager.setExact`。
