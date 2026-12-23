# 小智 AI 接入笔记（协议 + 我们的实现计划）

> **现状（实验分支 `experiment/doubao-llm-tts-shared-cookie`）**：小智 AI 官方云端通道已从 App 入口与运行路径下线，本文仅作为历史协议记录保留，便于审计与开源署名；当前对话统一走端侧直连 AI（默认逆向 DeepSeek 网页版，保留逆向豆包网页版），详见 [`WEB_LLM.md`](WEB_LLM.md)。

> 这一页是「读透参考项目 + 官方协议」之后的结论。参考项目是
> [zanjie1999/workdayAlarmClockAndroid](https://github.com/zanjie1999/workdayAlarmClockAndroid)，
> 它的闹钟调度在 Go 后端（[workdayAlarmClockGo](https://github.com/zanjie1999/workdayAlarmClockGo)），
> 安卓端是播放器/控制台 + 小智语音链路。
>
> **更正（2026-12-23）**：原文写“我们只借鉴思路，实现全部自己写”，这与事实不符。经事后核查确认，`rust/core/src/xiaozhi/proto.rs`、`ota.rs`、`android/.../AutoGain.java` 等代码直接翻译、改写了上述参考项目（含 `workdayAlarmClockGo`）的代码，闹钟规则、音乐、天气播报等也基于工作咩闹钟重构；相关版权归原作者 zanjie1999 所有。承蒙原作者谅解（非正式授权许可），本项目在署名原作者的前提下开源；详见仓库根目录 README 的《代码来源与署名声明》。其中 MCP 协议层（`rust/core/src/xiaozhi/mcp.rs` 与 `mcp/`）已按公开 JSON-RPC / MCP 线协议独立重写，不再属于上游派生代码。

## 1. 链路总览

```
[唤醒词(本地)] → [ASR] → [LLM] → [TTS] → 播放
                  ↑ 小智云端 或 本地轻量 ASR
```

官方设备（ESP32）走：**OTA 拿地址 → WebSocket 连接 → hello 握手 → 二进制 Opus 上行 → 服务端 ASR/LLM/TTS → 二进制 Opus 下行 + JSON 字幕**。

## 2. OTA（拿连接地址 / 激活码）

`POST https://api.tenclass.net/xiaozhi/ota/`，请求头：

```
Content-Type: application/json
Accept-Language: zh-CN
Device-Id: <设备 MAC>
Client-Id: <设备 UUID>
Activation-Version: 1
User-Agent: generic/1.0
```

请求体（字段照官方固件打，缺了服务端也宽容）：

```json
{"version":2,"language":"zh-CN","mac_address":"aa:bb:cc:dd:ee:ff","uuid":"<client-id>",
 "application":{"name":"xiaozhi","version":"1.0"},
 "board":{"type":"generic","name":"XiaoZhi Speaker","manufacturer":"","mac":"aa:bb:cc:dd:ee:ff"},
 "protocol":{"features":{"mcp":true}}}
```

响应两种：

```json
{"websocket":{"url":"wss://api.tenclass.net/xiaozhi/v1/","token":"..."}}
{"activation":{"code":"123456","message":"请在 xiaozhi.me 输入验证码","challenge":"..."}}
```

未绑定时轮询 `POST .../ota/activate`（**body 不能带 code**，否则服务端无条件回 200 假成功）。
激活端点有三种应答，必须分开处理（1.4.0 修的正是这里）：

| 应答 | 含义 | 正确动作 |
|---|---|---|
| `202 {"message":"Device activation timeout"}` | 用户还没在网页输码 | 继续显示激活码、3 s 后再问 |
| `200 {"message":"Device activated","device_id":3223992}` | **用户已绑定成功** | 继续问 OTA 取 token（1.4.0 前被当成「OTA 返回无法识别」直接报错） |
| `200 {"websocket":{...}}` | 已下发连接配置 | 直接连 |

`websocket.token` 为空或 `test-token` 时视为「还没绑定」，不拿它去握 WS。

## 3. WebSocket

连接头：

```
Authorization: Bearer <token>
Protocol-Version: 1
Device-Id: <mac>
Client-Id: <uuid>
```

握手：

```json
{"type":"hello","version":1,"transport":"websocket",
 "audio_params":{"format":"opus","sample_rate":16000,"channels":1,"frame_duration":60},
 "features":{"mcp":true}}
```

服务端回：

```json
{"type":"hello","transport":"websocket","session_id":"...",
 "audio_params":{"format":"opus","sample_rate":24000,"channels":1,"frame_duration":60}}
```

**关键：WebSocket 传输的二进制帧就是裸 Opus 包，没有 16 字节头**（那个头是 MQTT/UDP 变体用的）。
参考项目也是这么做的（`onMessage(bytes)` 直接丢给播放器解码）。

上行 16 kHz 单声道 60ms 帧（960 采样），下行 24 kHz 单声道 60ms。

## 4. 文本消息

客户端 → 服务端：

```json
{"session_id":"","type":"listen","state":"start","mode":"manual"}
{"session_id":"","type":"listen","state":"stop"}
{"session_id":"","type":"listen","state":"detect","text":"小智小智"}   // 本地唤醒/本地 ASR 的结果
```

> 监听模式：设备端始终自己跑 VAD 并在静音 1.6s 后发 `listen stop`，因此统一以
> `manual` 发起监听；`auto` 会让服务端按自己的 VAD 在用户句间停顿时提前出 `stt`
> （表现为「还没说完、稍微一停顿助手就抢答」）。老配置里的 `auto` 也会在发送时映射为 `manual`。

```json
{"type":"abort","reason":"wake_word_detected"}
{"type":"mcp","payload":{"jsonrpc":"2.0","id":1,"method":"tools/list"}}
```

服务端 → 客户端：

```json
{"session_id":"...","type":"stt","text":"今天天气怎么样"}
{"session_id":"...","type":"llm","emotion":"happy","text":"😊"}
{"session_id":"...","type":"tts","state":"start"}
{"session_id":"...","type":"tts","state":"sentence_start","text":"北京今天晴"}
{"session_id":"...","type":"tts","state":"stop"}
{"session_id":"...","type":"mcp","payload":{"jsonrpc":"2.0","id":7,"method":"tools/call", ...}}
```

字幕就用 `tts.sentence_start` 的 `text`；`tts.start/stop` 驱动状态机；`abort` 用于打断。

## 5. Opus 编解码怎么解决（4.4 兼容）

- **不引入 NDK**：用纯 Java 的 Concentus（`io.github.jaredmdobson:concentus:1.0.2`，
  参考项目也用这个），Java 侧负责 PCM↔Opus，Rust 只搬运二进制包。
- 这样 4.4（Dalvik）也能跑，APK 只多 400 KB。

## 6. 端侧唤醒词（KWS，不用录音）

- 模型：`sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20`（chunk-16，fp32 encoder 约 12 MB +
  decoder 0.74 MB + joiner 0.33 MB + tokens.txt，合计约 13 MB），随 APK 内置（`assets/models/kws/`）。
- 引擎：`KeywordSpotter`（v2.0.4 JNI）+ `WakeWords` 生成 `keywords.txt`。
  关键词是**音素序列**而不是人声模板：`x iǎo zh ì @小智小智`，
  所以「换唤醒词」只需要改一行配置，**不需要录三遍**。
- 门限：灵敏度 0.5 → 25%（与参考项目一致）；范围 10%~50%。
- 命中后 Java 发 `{"cmd":"wake_hit","word":"…"}` 给 Rust：待机时正常唤醒，
  播报/思考时按 `dialog.bargeIn` 当「唤醒词打断」。KWS 不可用（Android 5.0 以下、
  模型缺失）时自动退回「录制模板 + MFCC/DTW」的老路径，界面有状态提示。

## 6.1 端侧 ASR（离线整句识别，默认）

- 引擎：**sherpa-onnx**（`libsherpa-onnx-c-api.so` + `libonnxruntime.so`），
  参考项目用它做唤醒词（KWS 模型 20 MB 级）。
- 注意：官方 sherpa .so 的 `NT_VERSION` 标的是 **API 21**，4.4 上加载会失败。
  所以设计成**能力降级**：`System.loadLibrary` 失败 → 自动退回小智云端 ASR，并在设置页明确显示。
- 模型随 APK 内置：`icefall-asr-zipformer-wenetspeech-small`（int8，40 MB，4 文件），
  构建期由 `scripts/fetch-models.sh` 拉进 `assets/models/asr/`；装机首次启动拷到
  `files/asr/...`（秒级、不联网），内置资源缺失时才退回下载（HF + hf-mirror 双源、Range 续传）。
- 老配置迁移：1.4.0 起 `config mig_version=2` 会把历史遗留的 `xiaozhi.asrMode=cloud`
  一次性改成 `local`，之后尊重用户在「小智 AI → 语音识别」里的选择。

## 6.2 模拟器实测（端侧链路，2026-12-14）

Android 11 x86_64 模拟器、`sherpa-onnx 2.0.4` 同一份 `.so`/模型，跑了完整链路：

```
XZAsrModel: 端侧模型已从 APK 内置资源安装：…/files/asr/icefall-asr-zipformer-wenetspeech-small
XZKws: kws ready: 小智小智 threshold=0.25
XZLocalAsr: local asr ready, model=icefall-asr-zipformer-wenetspeech-small
XZKws: raw hit=周望军          ← KWS 命中（喂的是官方 test_wavs/5.wav）
XZKws: wake hit: 周望军        ← 发给核心
diag: {"state":"listening","kwsExternal":true,...}
XZSpeaker: asr#… ok in 296ms: 落实控物价   ← 端侧 ASR 出文字（296 ms，录音没出设备）
```

## 6.3 真机链路实测（官方云端，2026-12-14）

用 `cargo test --test live_xiaozhi -- --ignored` 直连 `api.tenclass.net`，结果：

```
OTA ok ws=wss://api.tenclass.net/xiaozhi/v1/ token_len=36
已发送 hello
服务端 hello: session=ad73d8f6 rate=24000 frame=60
发送 detect: {"session_id":"","type":"listen","state":"detect","text":"你好，介绍一下你自己"}
STT: 你好，介绍一下你自己
TTS start
LLM 情绪=happy 😊
字幕: 你好，
字幕: 我是一名AI知识解答助手，
字幕: 擅长科学、技术、历史、法律、经济、人文这些领域的问题，
字幕: 回答力求准确、有条理。
字幕: 你想聊哪方面？
TTS stop（收到 233 个音频包）
```

三条结论（都影响设计）：

1. **`listen/detect` 带 text 是有效的** —— 服务端不要求上传音频就能跑 LLM+TTS。
   所以「端侧 ASR + 小智 TTS/LLM」这条路完全成立，正是用户要的形态。
2. 下行确实是 **24 kHz / 60ms 的 Opus**（233 包 ≈ 14 秒），Java 侧 Concentus 解码即可。
3. OTA 的 `client_id` **必须是 UUID**（填别的会 400 `Invalid client ID`）；
   `device_mac` 用 `02:xx:…` 的本地管理地址即可，服务端会直接发 token（匿名设备）。

服务端还多发了一个 `{"type":"tts","state":"sentence_end"}`（文档里没有），已按「一句话结束」处理。

## 6.4 AI 拍照（视觉扩展）

设置页「小智 AI → 视觉 → 允许 AI 拍照」打开并授予相机权限后，设备向 MCP 网关声明
（Web 后台「小智 AI」页同样有「允许 AI 拍照（视觉）」开关；相机权限只能在设备端授予，
未授权时 Web 端打开会被拒绝并提示先到设备设置页授权）。
`me.xiaozhi/vision` 扩展，网关在 `initialize`（旧版）或每轮 `tools/call` 的
`_meta.clientCapabilities.extensions`（新版 `2026-07-28`）里下发带 token 的视觉上传地址。
随后模型可调用 `self.camera.take_photo`：

```
模型 → MCP tools/call(self.camera.take_photo, question, camera)
     → Android 平台 Camera 拍一张 JPEG（1280×960 附近档位，质量 85）
     → Rust 以 multipart/form-data 上传：question 文本 + file(camera.jpg)
       Authorization: Bearer <token>、Device-Id、Client-Id
     → 视觉服务返回 {"success":true,"response":"画面描述"}
     → 文字描述作为工具结果交回模型
```

设计要点：

- 开关默认关闭；关闭时拍照工具不出现在 `tools/list`，直接调用也会被拒绝。
- 开关变化后自动重连小智会话（先断开再连接），让网关重新 `server/discover` 并拉取带拍照工具的新清单；
  否则已建立的会话里模型可能仍看不到拍照能力。运行日志会记录「收到小智视觉服务配置」「小智调用拍照工具」等关键节点。
- 视觉地址按会话保存，每次重新建连先清空，避免拿上一会话的 token 上传。
- 图片只上传到网关下发的视觉地址，不落盘；单次只拍一张，不提供视频或连拍。
- Android 14+ 在有相机权限且开关打开时，前台服务类型追加 `camera`，与麦克风并存。
- 相机采集走 Android 平台 `android.hardware.Camera`（API 19+，不加第三方依赖），
  Rust 只通过注入的 JNI 回调拿 JPEG；协议拼装、上传与响应解析都有桌面单测覆盖。

## 7. 我们的实现状态

| 模块 | 状态 |
|---|---|
| 本地技能（倒计时/音量/音乐/报时） | ✅ 已完成（`skills.rs`，10 个单测） |
| 音乐源（洛雪兼容） | ✅ 已完成（`music.rs`，6 个单测） |
| 闹钟规则引擎（含倒班/法定工作日） | ✅ 已完成（`alarm.rs`，15 个单测） |
| 节假日日历（含调休） | ✅ 已完成（`holiday.rs`，3 个单测） |
| 小智 OTA / WebSocket / 协议帧 | ✅ 已实现并真连官方云端跑通（`xiaozhi/`，11 个单测 + 1 个 live 测试） |
| 小智会话（连接/握手/上行/下行/打断/激活） | ✅ `session.rs`，Opus 包经环形缓冲交给 Java |
| 端侧 ASR（sherpa-onnx 离线识别） | ✅ 模型内置 + JNI 封装 + 自动安装；模拟器实测 296 ms 出字，默认走端侧 |
| 端侧唤醒词（sherpa-onnx KWS，免录制） | ✅ 模型内置（5 MB）、关键词文本生成、命中→`wake_hit`→唤醒/唤醒词打断，模拟器实测命中 |
| AI 拍照（`self.camera.take_photo` + 视觉扩展） | ✅ 已实现：默认关闭，设置页开关 + 运行时权限；Rust 侧单测覆盖协议、上传与解析；真机需授予相机权限后实测 |

## 8. 参考项目里值得学、但不要照抄的点

- **它把闹钟放在 Go 后端**：我们反过来，规则引擎放 Rust（`alarm.rs`），Java 只做 AlarmManager 调度，
  这样规则能被单测覆盖，也不依赖外部进程。
- **它用 KWS 模型做唤醒**：我们用 MFCC+DTW 自研（体积 0、可自录任意唤醒词），
  代价是抗噪不如神经网络，所以给了灵敏度/阈值可调 + 回声门。
- **它的 MCP 实现很完整**（tools/list、tools/call、视觉扩展）：值得按同样思路给音箱注册
  `setTimer` / `playMusic` / `controlVolume` 三个工具，让云端大模型能直接指挥本地执行。
- **它的 TLS 处理**：老系统 JSSE 只有 CBC，必须内置 Conscrypt；我们的网络在 Rust（rustls），
  天然绕开这个坑。
