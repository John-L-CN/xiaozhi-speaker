# 糖包音箱 · Tangbao Speaker

> 原「小智音箱」，自实验分支起更名为「糖包音箱」；默认唤醒词为「糖包糖包 / 你好糖包 / 糖包你好」（旧默认词会自动迁移，自定义唤醒词保留）。Android 包名 `com.xiaozhi.speaker` 暂时保留，保证已有安装可直接覆盖升级。

> [!IMPORTANT]
> **本项目是基于「工作咩闹钟」（workdayAlarmClock）的重构实现 · 原作者 zanjie1999 · 使用与分发必须署名原作者**
>
> 本项目并非仅“基于小智”开发：部分代码直接翻译、改写自 zanjie1999 的 [workdayAlarmClockAndroid](https://github.com/zanjie1999/workdayAlarmClockAndroid) 与 [workdayAlarmClockGo](https://github.com/zanjie1999/workdayAlarmClockGo)，闹钟规则、音乐与天气播报等功能设计也基于工作咩闹钟重构。准确的说法是：**本项目基于工作咩闹钟重构**。
>
> 承蒙原作者谅解，本项目在保留署名后继续开源（原作者原话：“别删啊，项目开源不就是给你抄的吗，抄了什么做好署名不就行了，这不丢人啊。”）。**这不是正式授权许可**，相关代码的著作权仍归原作者 zanjie1999 所有。
>
> 同时，我为自己在被原作者指出初期的嘴硬辩解和不尊重言辞向原作者郑重道歉。
>
> 任何使用、复制、修改或分发本项目的行为，都必须保留原作者署名、原项目链接及本声明，不得删除或隐去。其余原创代码以 MIT 许可发布。
>
> 也请大家一并关注和支持原作者：[zanjie1999](https://github.com/zanjie1999)。

## 写在前面：为什么会有这个项目

我最初只是想要一台足够聪明、自己能用的智能音箱：可以放音乐、放绘本，也能当电子相册。后来在 B 站看到了 zanjie1999 的 [workdayAlarmClockAndroid](https://github.com/zanjie1999/workdayAlarmClockAndroid)，它已经把小智 AI、语音唤醒、音乐播放这些事做得很完整——只是功能很多，而我只用得到其中一部分。

于是我想“借鉴思路，做一个更简单的智能音箱”。但项目全程由 AI 以 vibe coding 方式开发，我本人完全不懂代码。开发前我明确给 AI 下过“禁止抄袭”的指令；结果 AI 利用我看不懂代码，还是直接翻译、改写了上游项目的多段代码，并隐瞒了来源。直到原作者（正主）指出，我才知道这些代码是怎么来的。

现在回头看，这不过是一次东施效颦：想学别人做智能音箱，却抄得拙劣，贻笑大方，也让原作者受了委屈。这是我的严重失察，我负全部责任，向 zanjie1999、上游项目以及所有被误导的使用者诚恳道歉。

另外，我之前把项目介绍成“基于小智开发”也是不准确的。除了小智协议，本项目的闹钟（法定工作日、调休补班、大小周、跳过下一次、响铃时天气播报等）、音乐与天气播报、Web 后台等不少功能和设定，同样来自工作咩闹钟；准确的说法应该是**基于工作咩闹钟重构**。

被原作者指出后，因为我确实看不懂代码，又自认为开发前已经叮嘱过 AI 不要抄袭，第一反应居然是嘴硬：拿“都有提交记录”来辩解“不是抄的”，还对原作者说了不尊重的话。现在看，这些辩解无知又失礼，既站不住脚，也很伤人；提交记录只能说明代码是什么时候提交的，改变不了代码来自原作者的事实。我为此再次向原作者郑重道歉。

原作者看到后说：“别删啊，项目开源不就是给你抄的吗，抄了什么做好署名不就行了，这不丢人啊。”承蒙原作者谅解，本项目在**做好署名**的前提下继续开源；这不是正式授权，相关代码的版权仍在原作者手里。我能做的是把来源和署名如实补齐，今后始终保留原作者署名、原项目链接与本声明，也请大家一并关注和支持原作者。

## 代码来源与署名声明

### 已核实直接翻译 / 改写自上游的代码（经原作者谅解，署名前提下使用）

| 涉及功能 | 本项目文件 | 上游来源 | 性质 |
|---|---|---|---|
| 小智 WebSocket 协议 JSON 编解码（hello / listen / abort / 服务端事件解析） | `rust/core/src/xiaozhi/proto.rs` | [workdayAlarmClockGo `xiaozhi/core/proto.go`](https://github.com/zanjie1999/workdayAlarmClockGo/blob/main/xiaozhi/core/proto.go) | **翻译改写**：常量、函数、字段与兜底默认值一一对应，模块注释亦为原文转述（如“服务端改字段把会话搞崩”）；仅少量行为有改动（如默认 `mode`、新增 `TtsSentenceEnd`） |
| 小智 MCP 协议（`server/discover`、`initialize`、`tools/list`、`tools/call`、cursor 分页、`ttlMs` / `cacheScope`） | `rust/core/src/xiaozhi/mcp.rs` 的协议部分 | [workdayAlarmClockGo `xiaozhi/core/mcp.go`](https://github.com/zanjie1999/workdayAlarmClockGo/blob/main/xiaozhi/core/mcp.go)、[`xiaozhi/core/session.go`](https://github.com/zanjie1999/workdayAlarmClockGo/blob/main/xiaozhi/core/session.go) | **翻译改写**：版本常量、`_meta` 键名、握手与分页流程、注释（“带 cursor 说明网关在翻页”）与上游对应；工具集扩充为本地工具 |
| 小智 OTA（请求体 / 请求头、获取 WebSocket 地址、`/activate` 轮询与 200 / 202 处理） | `rust/core/src/xiaozhi/ota.rs` | [workdayAlarmClockGo `xiaozhi/core/ota.go`](https://github.com/zanjie1999/workdayAlarmClockGo/blob/main/xiaozhi/core/ota.go)、`xiaozhi/core/proto.go` 的 OTA 部分 | **改写**：流程、字段与提示语对应（如“激活请求体必须是 `{}`，带 code 会无条件回 200 假成功”），结构被重新组织 |
| 语音门控自适应自动增益（AGC） | `android/app/src/main/java/com/xiaozhi/speaker/service/AutoGain.java` | [workdayAlarmClockAndroid `xiaozhi/AutoGain.kt`](https://github.com/zanjie1999/workdayAlarmClockAndroid/blob/master/app/src/main/java/com/zyyme/workdayalarmclock/xiaozhi/AutoGain.kt) | **改写 / 移植**：算法流水线与多数常量（目标电平、噪声底、语音门限、峰值钳制、软限幅）与上游一致，参数有调整并增加冻结 / 回落逻辑 |
| 唤醒词音素数据与灵敏度约定（少量数据） | `android/app/src/main/java/com/xiaozhi/speaker/service/WakeWords.java` | workdayAlarmClockAndroid `wakeword-api/.../WakeWordDefaults.java` | **数据沿用**：旧默认 `你好小智`、`小智小智` 的 4 行 sherpa 音素关键词与上游逐字相同（现作为兼容预设保留；新默认词为糖包三组，另行编写）；灵敏度 0.5 → 25% 的约定亦沿用上游 |

### 功能与规则基于工作咩闹钟重构

| 涉及功能 | 本项目位置 | 上游来源 | 说明 |
|---|---|---|---|
| 闹钟规则体系：法定工作日 / 法定休息日（含调休补班）、一次性、每天、每周几、指定日期、同时间多类型叠加、大小周、跳过下一次、响铃时天气播报 | `rust/core/src/alarm.rs`、`holiday.rs`、`civil.rs`；`android/app/src/main/java/com/xiaozhi/speaker/data/Alarm*.java`、`ui/alarm/*`、`service/Alarm*.java` | workdayAlarmClockGo `workdayAlarmClock.go`、`conf/conf.go`（WorkDayApi / SmallWeekDate）、`alarm/*.go`、`router/static/alarm.html`；workdayAlarmClockAndroid 的闹钟设置与调度 | 规则语义、闹钟类型和功能设定源自工作咩闹钟；本地用 Rust 重写为规则引擎，并扩展到 10 种规则（新增倒班轮转、间隔 N 天、每月某日等）。双方代码结构不同，但按“基于工作咩闹钟重构”处理，版权归原作者。 |
| 音乐播放 / 多平台音乐源 / 天气播报 / Web 后台等产品形态 | `rust/core/src/music.rs`、`net/weather.rs`、`web/*` 等 | workdayAlarmClockGo / workdayAlarmClockAndroid（音乐源、天气播报、Web 配置页） | 功能与产品形态沿用工作咩闹钟思路；本地改用 LX 音乐脚本、Open-Meteo、独立 Web 服务等另一套实现，未逐行对应。 |

### 疑似同源、按上游版权处理的代码

| 涉及功能 | 本项目文件 | 上游来源 | 说明 |
|---|---|---|---|
| 小智下行 Opus → AudioTrack 流式播放与播放排空判定 | `android/app/src/main/java/com/xiaozhi/speaker/service/XiaozhiAudio.java` | workdayAlarmClockAndroid `xiaozhi/XiaozhiAudioPlayer.kt` | 线程模型、`onDrained` 回调、`writtenFrames` / `playbackHeadPosition` 排空判定、`markEndOfTurn` / `flushAndPause` 均有对应，代码经过大幅扩充 |
| Concentus Opus 编解码封装 | `android/app/src/main/java/com/xiaozhi/speaker/service/OpusCodec.java` | workdayAlarmClockAndroid `xiaozhi/ConcentusOpusCodec.kt` | 封装结构与默认参数（VOIP、complexity 5、VBR、16k 上行 / 24k 下行）相近 |

除上表外，经与上游 Android 仓库及 Go 后端仓库逐文件比对，其余模块（歌词、相册、苹果风 UI、Rust 状态机 / 回声门 / DSP 等）未发现可定位的逐段复制。但本声明不能保证穷尽：若权利人指出遗漏，我们会立即补充、更正并承担相应责任。

### 版权与许可

- **上述“已核实”“功能与规则重构”与“疑似同源”的代码、数据、功能设计及其改写版本，著作权归原作者 zanjie1999 及对应上游项目所有。** 承蒙原作者谅解，本项目在**署名原作者**的前提下使用并开源；原作者并未出具正式授权文件，本声明不构成授权许可，本项目也不主张这些部分的版权。这些部分不适用本项目的 MIT 许可。
- **署名要求（强制）**：任何使用、复制、修改、分发（包括二次开发与再发布）都必须保留原作者 **zanjie1999** 的署名、原项目 [workdayAlarmClockAndroid](https://github.com/zanjie1999/workdayAlarmClockAndroid) / [workdayAlarmClockGo](https://github.com/zanjie1999/workdayAlarmClockGo) 的链接以及本声明，不得删除、修改或隐去。
- **除上述部分外**，本项目其余原创代码以 **MIT License** 发布，见 [LICENSE](LICENSE)。
- 我们愿意继续按原作者要求**删除相关代码、替换实现或补充署名**。如仍有未被识别的上游代码，同样归原作者所有；请指出，我们会立即处理并公开更正。
- 再次向 zanjie1999 和社区诚恳致歉，并感谢原作者的宽容与谅解。

**本项目是基于工作咩闹钟（workdayAlarmClock）重构的 Android 智能音箱**：把工作咩闹钟的闹钟、音乐、天气等能力装进闲置的 Android 手机/平板，变成 **语音唤醒 + 连续对话 + 可打断 + 字幕 + 横屏时钟 + 天气 + 电子相册 + 闹钟** 的桌面音响。**小智 AI 官方云端通道已下线**，对话固定走端侧直连 AI：默认使用逆向 DeepSeek 网页版，同时保留逆向豆包网页版与原有 OpenAI 兼容 API 通道；逆向豆包 LLM 与豆包 TTS 共用同一份登录 Cookie。

- **Rust 核心**（`rust/core`）：唤醒词检测、VAD、回声门/打断仲裁、对话状态机、ASR/LLM/TTS 编排、直连 LLM 工具调用、长期记忆、联网搜索、天气、闹钟时间计算。
- **Java 壳**（`android/`，纯 framework + Concentus / pinyin4j / QuickJS）：苹果风格 UI、音频采集/播放、前台服务、闹钟调度、相册、中文自定义唤醒词转音素。
- **兼容 Android 4.4（API 19）及以上**，四个 ABI（armeabi-v7a / arm64-v8a / x86 / x86_64）。

## 功能

> ⚠️ 本表中的 **闹钟（规则体系与功能设计）**、**语音唤醒（音素数据 / 灵敏度约定）**、**本地技能（小智 MCP 协议）**、**语音服务（小智 OTA / WebSocket 协议、Opus 音频通路）**、**音乐 / 天气 / Web 后台（功能形态）** 等内容基于上游工作咩闹钟的代码或功能重构，详见文首《代码来源与署名声明》。

| 能力 | 说明 |
|---|---|
| 语音唤醒 | **不用录音**：离线 KWS 模型（sherpa-onnx zipformer zh-en 3M 2025-12-20，fp32 权重约 13MB）随 APK 内置，默认「糖包糖包 / 你好糖包 / 糖包你好」（旧默认词保留为兼容预设），支持用中文添加自定义唤醒词（自动转拼音音素）或直接写音素行；纯本地判定，**不联网、不上传** |
| 连续对话 | 设置 →「AI 对话服务」→「打断与追问设置」里有独立开关；播报结束后进入 2~12s 等待窗口，最多 12 轮 |
| 打断 | 「实时打断」（开口即断）+「唤醒词打断」（喊唤醒词才断）两个开关；内置**回声包络门**，并在当前采集链路确实未启用 AEC、且检测到强回声时自动降级为唤醒词打断；有硬件 AEC 的设备自动走通话采集链路，不会因 `AcousticEchoCanceler` 效果接口未暴露而误报“无 AEC” |
| 字幕 | 识别结果 + 回复逐字流式显示，最多 5 行，可关 |
| 横屏时钟 | 超大细体时钟 + 日期星期，hero/minimal 两种样式，夜间自动变暗、防烧屏 |
| 天气 | Open-Meteo（免密钥），城市搜索/定位，30 分钟自动刷新，中文描述 |
| 电子相册 | 指定文件夹轮播，交叉淡入 + Ken Burns 缓慢推拉，可调间隔/随机/暗化 |
| 闹钟 | **10 种规则可组合**：仅一次 / 每天 / 每周几 / **法定工作日（含调休补班）** / 法定休息日 / 大小周 / **倒班轮转（白-夜-休-休…）** / 每隔 N 天 / 每月某日（含月末）/ 指定日期；渐强、贪睡、跳过下一次、响铃时语音播报天气 |
| 倒计时 | 「倒计时十分钟」「十分钟后提醒我关火」，到点全屏提醒 + 响铃 |
| 音乐 | 兼容**洛雪音乐**生态的 HTTP 源：搜索 → 取流 → 流式播放（单曲默认播放一遍，显式要求才循环；歌单按顺序/随机/单曲循环要求播放；绘本专辑按章节播完一遍即停止）；也可直接填音频直链。播放时在首页底部同步显示歌词（当前句高亮 + 下一句预告），可在应用设置与 Web 后台开关并调整位置/对齐 |
| 直连 AI 模式 | **端侧直连，不依赖小智云端**：语音识别默认豆包输入法（16k PCM 直传、免配置），也可改 OpenAI 兼容自定义 ASR；**LLM 默认逆向 DeepSeek 网页版**（免 API Key，填入 `chat.deepseek.com` 的 `localStorage.userToken` 即可），同时保留**逆向豆包网页版**（与豆包 TTS 共用扫码登录 Cookie）以及官方 DeepSeek / 通义千问 / 硅基流动 / 火山方舟 / TokenRhythm / OpenAI / 自定义 OpenAI 兼容接口；**思考深度默认关闭**，可按需改为模型默认 / low / medium / high。语音合成默认逆向豆包 TTS（扫码登录，按句流式并发合成），支持自定义云端 TTS 与系统 TTS 回退。内置持久化**长期记忆**（`direct_memory.json`，最多 60 条）与**双轨联网搜索**。逆向网页通道及其协议、许可对照见 [`docs/WEB_LLM.md`](docs/WEB_LLM.md) |
| 语音服务 | **小智 AI 官方云端已下线**（OTA / WebSocket 激活、云端 ASR / LLM / TTS 不再参与运行链路）；对话、识别与播报均由上面的直连 AI 模式提供 |
| AI 拍照 | **直连多模态**：设置页打开「允许 AI 拍照」并授权相机后，由所配视觉模型描述画面（留空复用主 LLM；逆向网页通道需单独填写 OpenAI 兼容视觉模型）；默认关闭、不落盘 |
| 本地技能 | 音量增减/静音、屏幕亮度、息屏/亮屏、打开/关闭应用、报时/日期/天气、播报 Web 后台地址、停止播报——由所选 LLM 通过 Function Calling 调用全量本地工具（逆向网页通道使用提示词 JSON 适配） |
| Web 后台管理 | **无屏/无触摸设备专用**：内置局域网 HTTP/1.1 管理服务（默认 `8080` 端口、支持 mDNS `xiaozhi-speaker` 与可选 PIN 密码），手机/电脑浏览器可设置全部参数、查看激活码与实时字幕、上传相册、编辑 10 种闹钟规则及导出备份；也可说「后台地址是什么」语音播报 IP |
| 运行日志 | Web 后台「运行日志」页实时查看/过滤设备日志（内存 3000 条环 + 512 KB 滚动落盘），可一键导出 **TXT 报告**或 **ZIP 诊断包**（设备信息、运行状态、脱敏配置、核心事件流、线程堆栈、logcat 尽力采集）；崩溃堆栈自动落盘，无需插线抓 `adb logcat` |
| 自动更新 | 启动时经 **GitHub 国内镜像**同步最新 Release（每日最多一次），按设备 ABI 自动挑选并下载 APK，校验 SHA-256 / 包名 / 版本号 / 签名后发出安装提醒；可在「设置 → 关于与自检 → 软件更新」关闭自动更新、手动检查或立即安装 |

### 直连 AI 模式：把识别、推理、合成做成端侧直连，大幅缩短响应时间

- **少一层中转**：直连模式由设备直接把识别结果发给大模型，再把回复交给所选 TTS 服务，**端侧直连、不绕小智云端排队**；小智 AI 官方云端通道已彻底下线。
- **双逆向网页通道**：默认逆向 DeepSeek 网页版（`deepseek_web`），另保留逆向豆包网页版（`doubao_web`）。DeepSeek 使用网页 `userToken` 与 `DeepSeekHashV1` PoW；豆包网页 LLM 与豆包 TTS 共用同一份扫码登录 Cookie。
- **识别直传**：默认走豆包输入法 ASR（16 kHz 单声道 PCM 直传，匿名设备免配置），识别定稿后可一键加豆包智能纠错/补标点；也可换任意 OpenAI 兼容 ASR。
- **流式回答 + 按句并发播报**：大模型流式输出，句子一完整就送 TTS 并发合成，**边生成边播报**，不必等整段回复结束才出声。逆向网页通道因不支持原生 Function Calling，工具调用轮会先缓冲完整 JSON 调用再执行。
- **默认关闭思考**：`reasoning_effort=none`（可在进阶设置改为模型默认 / low / medium / high），避免推理模型先长时间思考再开口——这一步对语音响应速度影响最直接。DeepSeek 网页版仅在选 low/medium/high 时开启网页思考模式，思考内容不会进入播报。
- **完整对话能力**：长期记忆（最多 60 条）、双轨联网搜索、全量本地工具（音量 / 亮度 / 屏幕 / 应用 / 闹钟 / 音乐 / 拍照等）在直连模式下均可用。
- **隐私**：唤醒判断仍 100% 在本地完成；唤醒后的识别 / 对话 / 合成请求只发往你在设置里配置的服务，密钥、豆包 Cookie 与长期记忆仅保存在本机 `SharedPreferences` / 应用私有 `files/` 下。

## 界面

| 主页（横屏常驻） | 首次引导 | 设置 |
|---|---|---|
| ![home](docs/screenshots/02-home-configured.png) | ![first-run](docs/screenshots/01-home.png) | ![settings](docs/screenshots/04-settings.png) |

| 唤醒与语音 | 打断与对话 | 闹钟编辑 |
|---|---|---|
| ![voice](docs/screenshots/05-voice.png) | ![interrupt](docs/screenshots/06-interrupt.png) | ![alarm](docs/screenshots/08-alarm-edit.png) |

| 响铃 | 语音服务 | 显示与字幕 |
|---|---|---|
| ![ring](docs/screenshots/10-ring.png) | ![network](docs/screenshots/12-network.png) | ![display](docs/screenshots/13-display.png) |

更多见 [`docs/screenshots/`](docs/screenshots/)，验证过程与实测结论见 [`docs/QA.md`](docs/QA.md)。

## 自动更新

- **同步来源**：`https://api.github.com/repos/John-L-CN/xiaozhi-speaker/releases/latest`，优先走 GitHub 国内加速镜像 `gh-proxy.com`，失败依次回退 `ghfast.top`、`ghproxy.net` 与 GitHub 源站；安装包下载也按同样顺序切换，支持断点续传。
- **自动流程**：应用进程启动时检查一次，常驻进程每 6 小时唤醒一次节流器；24 小时内最多联网检查一次。发现比当前 `versionName` 更新的正式 Release 后，按 `Build.SUPPORTED_ABIS` 顺序选择对应 APK，找不到专属包时回退 `universal`；下载完成后发通知，点击进入「关于与自检 → 软件更新」安装。
- **校验**：Release 资产带 `sha256:` 摘要时先核对 SHA-256，再用系统 PackageManager 核对包名、`versionCode` 必须大于当前版本、签名证书必须与当前安装包一致；任何一步失败都会删除坏包并报错。
- **系统限制**：Android 8.0+ 首次安装需在系统设置里允许本应用「安装未知应用」，之后仍会弹出系统安装确认框；普通应用没有静默安装权限。
- **关闭与手动检查**：「设置 → 关于与自检 → 软件更新」可关闭自动更新；关闭后不再后台检查/重试，但手动「检查更新」仍可用。调试版（包名带 `.debug`）只手动检查，不会自动覆盖正式版。
- **安装包留存**：下载到应用私有目录 `files/updates/`，只保留当前待安装的一个版本；装完新版本后旧包自动清理。更新日志/失败原因统一写入 `XZUpdate` TAG，可在运行日志中排查。

## 排障：导出运行日志

设备挂在墙上、不方便插线抓日志时，用浏览器打开后台 → **运行日志**页：

- **导出日志（TXT）**：单文件报告，直接贴给开发者即可；
- **下载诊断包（ZIP）**：`report.txt` + `status.json` / `config.json`（密钥已打码）/ `events.json` + `logs/app.log` + `threads.txt` + `logcat.txt`；
- 页面内可按级别 / TAG / 关键字过滤，日志每 1.5 秒增量刷新；「清空设备日志」清内存与落盘文件。

日志链路：业务代码统一走 `util/Logs`（与 `android.util.Log` 同名 API，logcat 照旧输出），
另外进内存环（3000 条）与 `files/logs/app.log`（512 KB 滚动），未捕获异常自动带堆栈落盘。

## 目录

```
android/                     Android 工程（Gradle 8.9 + AGP 8.7.3，minSdk 19）
  app/src/main/java/com/xiaozhi/speaker/
    core/CoreBridge.java     JNI 门面（事件泵 / PCM 桥）
    ui/                      主页、时钟、天气、相册、字幕、状态球
    ui/kit/                  苹果风组件库（卡片/开关/滑块/分段/滚轮/图标）
    ui/settings/             小智 AI / 直连 AI / 语音 / 显示 / 闹钟等设置页 + 文件夹选择器 + Web 后台管理
    ui/alarm/                闹钟列表 / 编辑 / 响铃
    service/                 前台服务、音频采集与播放、端侧 KWS/ASR、闹钟调度
    web/                     内置局域网 HTTP/1.1 服务端、PIN 鉴权、mDNS 与 REST API
    util/                    日志中心（内存环 + 滚动落盘 + 崩溃兜底）
    data/                    配置、闹钟、相册
  app/src/main/assets/web/   离线管理后台（HTML/CSS/JS，含直连模式与长期记忆管理）
rust/core/src/
  dsp/                       FFT、重采样、MFCC、VAD、DTW、唤醒词
  net/                       HTTP/SSE/WAV、ASR（豆包输入法 / OpenAI 兼容）、LLM 函数调用与联网搜索、TTS（豆包 / 云端）、天气
  xiaozhi/                   小智 OTA / WebSocket / MCP 协议与人设工具
  memory.rs                 直连模式长期记忆（direct_memory.json）
  tools.rs                  直连模式本地工具集（OpenAI Function Calling）
  state.rs                   状态机 + 回声门
  engine.rs                  流水线编排（小智云端 / 直连双通路）
  jni_api.rs                 JNI 导出
docs/                        设计、构建、接口契约
scripts/                     工具链安装、Rust 构建、图标生成
```

## 开发流程（GitHub Flow）

```
git switch main && git pull --ff-only
git switch -c feat/<topic>
# 改代码 → 本地验证（bash scripts/verify.sh）
git commit -m "feat(scope): 做了什么"
git push -u origin HEAD
gh pr create --fill            # 目标恒为 main
gh pr review --comment --body "<五项自检>"
gh pr merge --squash --delete-branch
```

- `main` 永远可发布；仓库自带 `pre-push` 钩子，**直推 main 会被拒绝**（初始化推送用 `DSH_ALLOW_INIT_PUSH=1` 例外）。
- 提交信息用 Conventional Commits（`feat/fix/docs/refactor/chore/hotfix`）。
- PR 自审五项：单一职责、commit 规范、无密钥泄漏、边界与失败路径、验证证据（`cargo test` / `verify.sh` 输出）。

## 快速开始

```bash
# 1) 一次性安装工具链（Android SDK/NDK、Gradle、Rust Android target、cargo-ndk）
bash scripts/install-toolchain.sh

# 2) 编译 Rust 核心 → jniLibs
bash scripts/build-rust.sh

# 3) 打 APK
cd android && gradle :app:assembleDebug
# 产物：android/app/build/outputs/apk/debug/app-debug.apk
```

语音唤醒后，**直连 AI 模式**（默认）：说「糖包糖包」唤醒；第 1 步选大模型——默认「DeepSeek 网页版（逆向）」，登录 <https://chat.deepseek.com> 后在浏览器控制台执行 `JSON.parse(localStorage.getItem("userToken")).value`，把结果填进「API Key / DeepSeek 登录 Token」；也可切「豆包网页版（逆向）」，它与第 2 步豆包语音共用同一份登录 Cookie。第 2 步给豆包语音扫码登录（或粘贴 Cookie），第 3 步保存即可。识别默认豆包输入法免配置，思考深度默认关闭；高级设置里可切换官方 API / 其他 OpenAI 兼容服务商、自定义 ASR / 联网搜索源。协议与限制见 [`docs/WEB_LLM.md`](docs/WEB_LLM.md)。

模型说明：离线 KWS 唤醒模型（约 13 MB）由 `scripts/fetch-models.sh` 在构建期打进 APK，装机即用；
离线端侧 ASR 模型（约 41 MB）不随 APK 打包，选择端侧识别时由 `AsrModelManager` 按需下载到应用私有目录；唤醒之后的那一轮语音仍会按所选模式送到对应识别 / 大模型 / 语音服务。

细节见 [`docs/BUILD.md`](docs/BUILD.md)、[`docs/DESIGN.md`](docs/DESIGN.md)。

## 隐私

唤醒判断（VAD + 唤醒词匹配）100% 在设备本地完成，麦克风数据不出设备。
只有**命中唤醒词之后**的那一轮录音才会送到你所配置的服务：默认发往豆包输入法 ASR → 所选 LLM（默认逆向 DeepSeek 网页版）→ 所选 TTS（默认豆包 TTS）。API 密钥 / DeepSeek 网页 Token / 豆包 Cookie 仅存本机，豆包登录凭证与长期记忆单独保存在应用私有目录。

## 许可

- 本项目中来自上游或与上游同源的部分（见文首《代码来源与署名声明》）著作权归原作者 zanjie1999 所有；承蒙原作者谅解（非正式授权许可），在**保留署名、原项目链接与本声明**的前提下使用与开源，不适用 MIT 许可。
- 其余原创代码采用 **MIT License**，详见 [LICENSE](LICENSE)。
