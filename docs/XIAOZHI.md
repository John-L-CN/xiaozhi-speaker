# 小智 AI 接入笔记（协议 + 我们的实现计划）

> 这一页是「读透参考项目 + 官方协议」之后的结论，不是复述。参考项目是
> [zanjie1999/workdayAlarmClockAndroid](https://github.com/zanjie1999/workdayAlarmClockAndroid)，
> 它的闹钟调度在 Go 后端（[workdayAlarmClockGo](https://github.com/zanjie1999/workdayAlarmClockGo)），
> 安卓端是播放器/控制台 + 小智语音链路。我们只借鉴思路，实现全部自己写。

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

未绑定时轮询 `POST .../ota/activate/`（**body 不能带 code**，否则服务端无条件回 200 假成功）；
HTTP 202 = 还在等用户输入，200 = 已绑定。绑定成功后再请求 OTA 就会拿到 token。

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
{"session_id":"","type":"listen","state":"start","mode":"auto"}
{"session_id":"","type":"listen","state":"stop"}
{"session_id":"","type":"listen","state":"detect","text":"小智小智"}   // 本地唤醒/本地 ASR 的结果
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

## 6. 端侧 ASR（"轻量化端侧"）

- 引擎：**sherpa-onnx**（`libsherpa-onnx-c-api.so` + `libonnxruntime.so`），
  参考项目用它做唤醒词（KWS 模型 20 MB 级）。
- 注意：官方 sherpa .so 的 `NT_VERSION` 标的是 **API 21**，4.4 上加载会失败。
  所以设计成**能力降级**：`System.loadLibrary` 失败 → 自动退回小智云端 ASR，并在设置页明确显示。
- 模型按需下载（不塞进 APK）：默认给一个中文小模型（SenseVoice-small / Paraformer-small 量级），
  下载到 `files/asr/`，界面上能看到大小与进度。

## 6.5 真机链路实测（官方云端，2026-12-14）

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

## 7. 我们的实现状态

| 模块 | 状态 |
|---|---|
| 本地技能（倒计时/音量/音乐/报时） | ✅ 已完成（`skills.rs`，10 个单测） |
| 音乐源（洛雪兼容） | ✅ 已完成（`music.rs`，6 个单测） |
| 闹钟规则引擎（含倒班/法定工作日） | ✅ 已完成（`alarm.rs`，15 个单测） |
| 节假日日历（含调休） | ✅ 已完成（`holiday.rs`，3 个单测） |
| 小智 OTA / WebSocket / 协议帧 | ✅ 已实现并真连官方云端跑通（`xiaozhi/`，11 个单测 + 1 个 live 测试） |
| 小智会话（连接/握手/上行/下行/打断/激活） | ✅ `session.rs`，Opus 包经环形缓冲交给 Java |
| 端侧 ASR（sherpa-onnx） | 🚧 依赖已确认可用；先用云端 ASR 兜底（`asrMode=cloud`） |

## 8. 参考项目里值得学、但不要照抄的点

- **它把闹钟放在 Go 后端**：我们反过来，规则引擎放 Rust（`alarm.rs`），Java 只做 AlarmManager 调度，
  这样规则能被单测覆盖，也不依赖外部进程。
- **它用 KWS 模型做唤醒**：我们用 MFCC+DTW 自研（体积 0、可自录任意唤醒词），
  代价是抗噪不如神经网络，所以给了灵敏度/阈值可调 + 回声门。
- **它的 MCP 实现很完整**（tools/list、tools/call、视觉扩展）：值得按同样思路给音箱注册
  `setTimer` / `playMusic` / `controlVolume` 三个工具，让云端大模型能直接指挥本地执行。
- **它的 TLS 处理**：老系统 JSSE 只有 CBC，必须内置 Conscrypt；我们的网络在 Rust（rustls），
  天然绕开这个坑。
