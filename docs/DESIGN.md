# 设计说明

## 1. 为什么是「Rust 核心 + Java 壳」

智能音箱的难点不在界面，而在**一直开着的麦克风**：每 20ms 一帧，要跑 VAD、算 MFCC、比对唤醒词模板、判断是否被打断，同时还要在后台跑网络。
这类活放在 Android Java 层会被 GC 和线程调度拖垮，也难测试。

因此切成两层：

| 层 | 职责 | 语言 | 可测试性 |
|---|---|---|---|
| 核心 | 音频 DSP（含动态范围处理器）、唤醒、VAD、打断仲裁、状态机、ASR/LLM/TTS 编排、天气、闹钟时间 | Rust | `cargo test`，数百个用例，无需设备 |
| 壳 | 采集/播放、UI、前台服务、闹钟调度、相册、洛雪脚本引擎 | Java + 打包的 QuickJS | JVM 单测/真机 |

两层之间只有 14 个 JNI 函数和一条 JSON 事件流（见 `docs/UI_CONTRACT.md` §2），**没有共享内存结构体**，改一边不会悄悄破坏另一边。

## 2. 音频流水线

```
AudioRecord(16k/mono/16bit, 20ms=320 采样)
   │  Java 采集线程（VOICE_RECOGNITION + 可选 AEC；手动增益仅关闭动态增益时生效）
   ▼
CoreBridge.nativeProcessAndPushPcm(short[], n)   ← 音频高频 JNI：单次调用
   │
   ├─ DynamicsProcessor：线性域功率包络 + 底噪追踪 + 向上压缩 + 软限幅（原地写回）
   ├─ Stream：重采样（设备不按 16k 给数据时按需线性插值）
   ├─ Vad.push(frame)      → rms_db / is_speech / speech_ms / silent_ms
   ├─ Kws.push(160×2)      → 唤醒词命中（仅待机/关键词打断时跑）
   └─ 状态机 on_frame()（Java 随后把同一份处理后帧喂给端侧 sherpa KWS）
         ├─ 录音缓冲（VAD 判首尾，最长 60s，静音 1.6s 收尾）
         ├─ 打断仲裁（播报期间，见 §4）
         └─ 收尾 → mpsc 交给工作线程
   ▼
工作线程（网络）：ASR → LLM(流式/工具循环) → TTS
   ├─ reply_delta 事件 → UI 字幕逐字上屏
   ├─ 云端 TTS → PCM 写入环形缓冲 → Java 播放线程拉取
   └─ 系统 TTS → 事件带文本 → Java 调 TextToSpeech
```

设计要点：

- **音频线程不做网络**。网络在工作线程，音频线程只做 O(帧长) 的 DSP，锁只持有一帧的时间。
- **事件用拉取而非回调**：`nativePollEvent()` 由 Java 一条线程轮询，避免 JNI 全局引用与重入问题。
- **PCM 用环形缓冲而非事件传输**：100ms 一块的 PCM 走 JSON/base64 会浪费内存带宽，直接 `nativeTtsPcmRead(byte[])`。

## 3. 唤醒词：MFCC + DTW（本地、可自录）

不引入神经网络运行时（体积/兼容性都不划算），用经典模板匹配：

1. 预加重 0.97 → 25ms 帧 / 10ms 移 → 汉宁窗 → 1024 点 FFT（手写 radix-2）→ 26 通道 mel → log → DCT-II 取 13 维倒谱。
2. 序列级 CMVN，抵消音量/麦克风差异。
3. 环形缓冲保留最近 1.3s 的倒谱帧；每个模板取**定长**末窗（模板帧数）做带 Sakoe-Chiba 约束的 DTW，距离归一化为 `cost/路径长度`。
4. 分数映射 `score = 1/(1+(d/5)²)`，阈值默认 0.62（灵敏度滑块映射为 `0.74 - 0.22*s`）。
5. 冷却 1.2s，防止一句话连触发。

实测（合成语音 + 噪声）：同句 1.000 / 20dB 0.806 / 10dB 0.752 / 5dB 0.709；白噪 0.523、别词 0.510~0.592、静音 0。阈值 0.62 落在正负样本中间，正负分离 ≥0.117。

**自录唤醒词**：录制 3 次，每次都存为一个独立模板（同名多模板，等于天然的说话人/语速扩展），存 `files/wake/<hex(name)>.json`。

## 4. 打断：回声包络门 + 无 AEC 自动降级（本项目的关键设计）

痛点：廉价设备的麦克风没有硬件 AEC，音箱放音会被自己录进去，任何“检测到人声就打断”的实现都会自激。

做法是不去猜回声，而是**测**它，并且承认“单麦克风 + 无 AEC”下能量判据有上限：

1. `speak_start` → `EchoGate::begin(now, noise_db)`：进入标定期。
2. 前 500ms 只观察不判定，取输入电平的**峰值包络** `P`（起播爆音只会抬高包络，不会压低）。
3. 标定结束后维持包络：缓慢变响的 TTS 用慢上升（0.5dB/帧）吸收，只有连续 240ms
   低于包络 12dB 才认为 TTS 停顿；停顿恢复后的 250ms 内不判定（重新标定），
   避免“停顿后下一句”自激。
4. 门限 `T = max(P + gain, -42dBFS)`；普通设备 `gain = max(20·log10(ratio), 9dB)`，
   强回声设备 `gain = 12dB`。输入连续超过 `T` 达 `barge_min_ms`
   （且不少于 300ms，强回声设备 450ms）才算打断。
5. 播放器 flush/pause 后 400ms 不判定（AEC 参考信号突变，残留会短暂冲高）；触发后 1200ms 冷却。
6. 人声候选期间**不抬高包络**，否则真人说话会把自己的门限顶上去，永远打不断。

**无 AEC 自动降级**：标定结束后若 `P - noise_db > 24dB`，说明外放回声远高于环境底，
基本可断定这台设备没有可用的硬件 AEC。此时 `bargeIn=any` 会自动降级为 `keyword`
（喊唤醒词才打断），主页 toast 一次，运行日志留 `warn`。理由很实际：无 AEC 时
“外放回声”和“真人说话”在能量上无法可靠区分，继续用 `any` 只会反复自激；
`keyword` 仍能打断，只是要多喊一声。可在「打断与对话 → 无 AEC 自动降级」关掉。

如果起播第一句很轻，500ms 标定没测到强回声，第一次仍可能误触发。代码还有第二道保险：
实时打断后 4.5s 内只录到 <600ms 的短噪声、且没有拿到任何识别结果，记一次「疑似回声」；
60s 内连续两次就同样自动降级。用户只是打断让它闭嘴、并没有说话（没录到人声）不计入。

打断后的收口（这次一并修掉的两个真问题）：

- **不再把播放器尾音录进新一轮**：`interrupt()` 后 250ms 的麦克风帧直接丢弃，
  Java `notify_playback(false)` 回调后再补 150ms 屏蔽；这些帧不累计 `had_speech`，
  避免上行一段噪声 → 服务端无 stt/tts → 卡在 `thinking` 十几秒。
- **拒收打断后旧回复的迟到事件**：`stt` 只在 `listening` 接受，`tts.start`/`tts.sentence_start`
  只在 `thinking`/`speaking` 接受；否则服务端稍晚到达的旧 `tts.start` 会重新拉起播放，
  看起来就像“打断了它又说起来”。
- `thinking` 看门狗从 18s 收紧到 12s，超时同时发 `abort` 清空下行，回到待机而不是一直转圈。

三种模式：

| 模式 | 判据 | 适用 |
|---|---|---|
| `off` | 不打断，只能点「停止」 | 极吵环境 / 演示 |
| `keyword` | 命中唤醒词 **且** 电平高于包络 6dB | **默认**，无 AEC 设备首选 / 自动降级目标 |
| `any` | 回声门判据成立 | 有 AEC 或外放音量小的设备 |

打断后：清空 TTS 缓冲 → `interrupt` 标志让工作线程放弃当前回复 → 直接进入 `Listening`，
把打断的那句话当作新一轮输入（不用再喊唤醒词）。

## 5. 对话状态机

```
        ┌──────────── 唤醒词命中（冷却外） ────────────┐
        ▼                                            │
     Sleep ──wake──▶ Waked ──▶ Listening ──静音900ms/12s──▶ Thinking
        ▲                        ▲                            │
        │                        │                     ASR→LLM→TTS
        │                        │                            ▼
        │                        └──── 打断 ◀──────────── Speaking
        │                                                     │
        └── 超时/关闭连续对话 ◀── Followup ◀── 播报结束（连续对话开）
```

- `Followup` 是连续对话的窗口（默认 6s）：期间直接说话即可，不必再喊唤醒词。
- 轮数上限 `dialog.maxTurns`（默认 12）防止无限对话；超限回到 `Sleep`。
- `Thinking` 期间不响应打断（避免把思考中的杂音当成命令），但 `stop_speak` 命令随时有效。

## 6. 语音服务协议（可替换）

全部走 OpenAI 兼容端点，因此可以换任何兼容实现（自建 faster-whisper、vLLM、本地 TTS 网关）：

| 环节 | 请求 | 响应 |
|---|---|---|
| ASR | `POST {asr}/audio/transcriptions`，multipart（WAV 16k + model + language） | `{"text": "..."}` |
| LLM | `POST {llm}/chat/completions`，`stream:true` | SSE `data: {"choices":[{"delta":{"content":"…"}}]}` |
| TTS | `POST {tts}/audio/speech`，`response_format:"pcm"` | 裸 PCM16LE 24k 或 WAV |

TLS 由 **rustls** 完成（内置 webpki 根证书），不依赖 Android 4.4 那套残缺的 TLS 1.2 支持——这是能在 4.4 上跑通 HTTPS 的关键。

## 7. Android 4.4 兼容性清单

| 风险 | 处理 |
|---|---|
| TLS 1.2 默认不启用 | 网络全在 Rust（rustls），Java 侧不发 HTTPS 请求 |
| 没有 SAF（`ACTION_OPEN_DOCUMENT_TREE` 是 21+） | 自绘文件夹选择器，直接读文件系统 |
| 没有 `RippleDrawable` | `Ui.pressable()` 在 19/20 用 `StateListDrawable` 换色 |
| 没有 `elevation` | `SoftCard` 用多层低透明度圆角矩形模拟柔和阴影 |
| `RenderScript` 模糊不可靠 | 自写三次盒式模糊（`Blur.java`），先降采样再模糊 |
| vector drawable 需 support 库 | 图标全部 `IconDraw` 用 Canvas 现画 |
| 通知渠道不存在 | 26+ 才建 channel，19~25 直接 `Notification.Builder` |
| 精确闹钟 | 19+ 用 `setExact`，23+ 用 `setExactAndAllowWhileIdle`，异常回退 `set` |
| 前台服务类型 | 29+ 用两参 `startForeground`，34 声明 `microphone` 类型 |

## 8. 视觉体系

- 底色 `#0B0B0F`，卡片 `#1C1C22`，描边 `1px 12% 白`，主色 iOS 蓝 `#0A84FF`。
- 圆角：卡片 22dp、胶囊 999dp、按钮 14dp。
- 字号：时钟 96sp 细体、标题 26sp、正文 15sp、副文 13sp。
- 动效：开关 160ms 减速、分段 160ms 弹性、页面淡入 260ms、状态球呼吸 2.4s 循环。
- 主页只放“看的东西”（时钟/天气/字幕/状态球），“改的东西”全在设置里；设置按“语音→对话→显示→相册→天气→服务→闹钟→关于”的信息密度排序，越往后越少动。
