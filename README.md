# 糖包音箱 · Tangbao Speaker

[优化任务清单与每轮验证记录](docs/OPTIMIZATION.md)

糖包音箱是一台把闲置 Android 手机 / 平板变成端侧直连 AI 智能音箱的应用：离线语音唤醒、连续对话、可打断、字幕、横屏时钟、天气、电子相册与闹钟都在一台设备上完成。语音识别、对话与合成直接连接用户配置的服务，不再经过历史云端中转。

- **Android 包名**：`com.tangbao.speaker`（调试包后缀 `.debug`）
- **配套遥控器**：「糖包遥控器」独立 App（桌面名「糖包遥控器」，包名 `com.tangbao.remote`）：把现代手机变成音箱随身遥控端，支持发文字对话、底栏中央大麦克风按住说话发语音、搜索点播音乐与歌单、原生同步音箱设置，另内置 Cookie/Token 抓取推送工具与全屏网页后台
- **Rust 核心**：`tangbao_core` → `libtangbao_core.so`
- **最低系统**：音箱 Android 4.4（API 19）及以上；支持 `armeabi-v7a` / `arm64-v8a` / `x86` / `x86_64`；遥控器 Android 8.0（API 26）及以上
- **唤醒词**：默认「糖包糖包 / 你好糖包 / 糖包你好」，支持中文自定义唤醒词与音素行
- **许可**：MIT，详见 [LICENSE](LICENSE)；第三方组件见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)

## 下载时选哪个版本？

[打开糖包音箱下载页](https://github.com/John-L-CN/xiaozhi-speaker/releases) · **只装一个音箱版本，安装到用作音箱的设备上。**

音箱本体不再内置第三方浏览器内核（已移除 GeckoView / Full 兼容版），所有设备统一使用同一个精简包：

- 64 位手机/平板选 `*-arm64-v8a.apk`；32 位老设备（如 LGT31）选 `*-armeabi-v7a.apk`；不清楚架构就选 `*-universal.apk`。
- 旧版 Full 已安装用户可通过 OTA 或覆盖安装直接升级到统一精简包（包名、签名不变）。

如果想在手机上直接遥控音箱（发文字/发语音对话、搜歌点唱、改音箱设置），或自动抓取 Cookie/Token，再在你的**现代手机**上另装「糖包遥控器」APK（桌面显示「糖包遥控器」，`tangbao-remote-vX.Y.Z.apk`）。详见 [`docs/REMOTE.md`](docs/REMOTE.md)。

## 功能概览

| 能力 | 说明 |
|---|---|
| 离线唤醒 | sherpa-onnx KWS 模型随 APK 内置，约 13 MB；默认三组糖包唤醒词，支持中文自动转拼音音素 |
| 连续对话 | 播报结束后进入追问窗口（默认 6 秒、最多 12 轮），可选实时打断或唤醒词打断，带回声门与无 AEC 自动降级 |
| 字幕与界面 | 流式字幕、横屏时钟、天气、相册背景、苹果风设置页与动画组件 |
| 直连 AI | 默认逆向豆包网页版（与豆包语音共用登录 Cookie），第二选项为逆向 DeepSeek 网页版（粘贴 Token）；凭据可本机粘贴，或用手机「糖包遥控器」自动抓取并局域网推送；另有官方兼容 API |
| 语音识别 | 默认豆包输入法 ASR（免配置、16 kHz PCM 直传、可选纠错加标点）；可切换 OpenAI 兼容 ASR |
| 语音合成 | 默认豆包 TTS（与豆包网页 LLM 共用登录 Cookie），支持自定义云端 TTS 与系统 TTS 回退 |
| 端侧工具 | 数据驱动注册表：设备状态、音量、亮度、屏幕、应用启停、音乐、音频直链、闹钟、绘本、拍照、长期记忆、联网搜索 |
| 拍照理解 | 开启「允许 AI 拍照」后由多模态模型描述画面，默认关闭、不落盘 |
| 音乐 | 兼容洛雪音乐 HTTP 源与自定义 JS 脚本，支持歌单、歌词、队列与播放模式 |
| 闹钟 | 10 种可组合规则：仅一次 / 每天 / 每周几 / 法定工作日 / 法定休息日 / 大小周 / 倒班轮转 / 间隔 N 天 / 每月某日 / 指定日期 |
| 绘本与相册 | 家庭绘本馆 MP3 播放、指定文件夹相册背景、内置视频与 HTML 背景 |
| 手机遥控器 | 配套「糖包遥控器」App：文字/语音直传音箱对话、微信式按住说话松开发送上滑取消、搜歌/搜歌单点播、原生同步音箱设置、凭据抓取推送 |
| Web 后台 | 局域网 HTTP 管理与遥控、可选 PIN、mDNS `tangbao-speaker._http._tcp.local`、备份恢复、日志导出 |
| 自动更新 | 经 GitHub Release 检查更新、按 ABI 选包、SHA-256 / 包名 / 版本 / 签名校验；仓库地址待改名后同步更新 |
| 本地隐私 | 唤醒判断全在本地；密钥、Cookie、记忆只存应用私有目录，配置导出自动脱敏 |

### 唤醒与打断

- 继续使用 [sherpa-onnx KeywordSpotter](https://github.com/k2-fsa/sherpa-onnx)（代码 Apache-2.0），沿用仓库的中英双语 Zipformer KWS 模型及 Java/JNI 绑定。模型来源和许可说明见 [第三方声明](THIRD_PARTY_NOTICES.md)。本轮没有引入新模型、外部代码或运行库。
- 新增的候选复核、回声门调整和打断前录音缓存由本项目实现。每 20 ms 连续送入 KWS，模型命中后才检查最近 1.4 秒的能量变化，过滤静音、平稳底噪和孤立尖峰。该复核无法可靠区分电视人声和真人。建议先选标准，漏唤醒时试灵敏，误唤醒时试保守。
- 待机唤醒保留“我在”。播报时选“唤醒词”可连说“糖包糖包，改成明天”，选“实时说话”可直接说“改成明天”。两者都直接停播并送入下一轮识别，最多回带 1.4 秒的麦克风录音，可能包含唤醒词或扬声器残音。无有效回声消除且外放回声明显时，实时模式可自动回退到关键词。旧配置 any 与 auto 对应同一实时模式。
- 遥控器首页和设置页均可导入豆包 Cookie。点击“WebView 登录抓取”，登录成功后默认自动发送到选中的音箱。遥控器默认浅色，左上角可切换深浅并记住选择。设置中的“音乐与技能”可配置绘本馆地址、导入与管理洛雪音源，并管理默认播放和本地语音技能；全屏网页后台也已支持选择音源文件导入。底栏“音乐”用于点播。
- 真机验证建议在 1 米和 3 米分别测试安静、音乐外放、回答播报，逐项记录 20 次呼叫的命中数、停播延迟、识别文本首字是否完整，另在无人说话时记录每小时误唤醒次数。调参前后固定音量、摆位和唤醒词。


## 快速开始

```bash
# 1) 安装 Android SDK/NDK、Gradle、Rust Android target 与 cargo-ndk
bash scripts/install-toolchain.sh

# 2) 编译 Rust 核心 → android/app/src/main/jniLibs/<abi>/libtangbao_core.so
bash scripts/build-rust.sh

# 3) 运行单元测试并构建音箱与遥控器 APK
cd android
gradle --no-daemon :app:testDebugUnitTest :remote:testDebugUnitTest
gradle --no-daemon :app:assembleDebug :remote:assembleDebug
# 音箱产物：android/app/build/outputs/apk/debug/app-<abi>-debug.apk
# 遥控器产物：android/remote/build/outputs/apk/debug/remote-debug.apk
```

首次使用：说「糖包糖包」唤醒 → 在「AI 对话服务」里选择大模型并配置凭据（豆包 Cookie 点「粘贴 Cookie」或用手机「糖包遥控器」的凭据工具自动登录推送；DeepSeek 网页版点「粘贴 DeepSeek Token」或由遥控器抓取推送）→ 保存。遥控器用法见 [`docs/REMOTE.md`](docs/REMOTE.md)，协议与排障见 [`docs/WEB_LLM.md`](docs/WEB_LLM.md)、[`docs/CONFIG.md`](docs/CONFIG.md)、[`docs/BUILD.md`](docs/BUILD.md)。

一键自检（Linux / Git Bash）：

```bash
bash scripts/verify.sh
```

## 项目演进与历史说明

感谢 **zanjie1999** 在 [工作咩闹钟 Android 版的自动增益优化（92fc1d3）](https://github.com/zanjie1999/workdayAlarmClockAndroid/commit/92fc1d3c021d1ee0e02956f7bc8a60889abbbdef) 中分享的思路。糖包在自己的 Rust 音频处理器中独立实现了数字静音隔离和底噪增益限制，并将静音保护扩展到语音活动检测（VAD）。

本项目早期原型阶段曾参考并引用过「工作咩闹钟」（[zanjie1999/workdayAlarmClock](https://github.com/zanjie1999/workdayAlarmClock)）的部分代码与协议思路。此后项目下线了旧的云端通道，转向端侧直连 AI 架构，并重新设计了底层音频动态增益、工具层、唤醒词体系与包名；上述历史代码与协议实现已被完全弃用并移除，当前版本代码树不再包含工作咩闹钟源码或直译改写实现。

当前代码树采用独立重构实现，并以完整的 **MIT License** 发布；历史提交记录保持公开留存，用于如实呈现项目演进过程。完整第三方依赖及许可证见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

## 架构与目录

```
android/
  app/src/main/java/com/tangbao/speaker/
    core/CoreBridge.java       JNI 门面：事件泵 / PCM 桥 / 动态增益状态
    data/                      配置（Prefs）、闹钟、相册、节假日种子
    service/                   前台服务、采集与播放、KWS/ASR、音乐、闹钟、技能路由
    ui/                        主页、时钟、天气、相册、字幕、状态球
    ui/kit/                    苹果风组件库（卡片/开关/滑块/分段/滚轮）
    ui/settings/               直连 AI（仅粘贴 Cookie/Token）、语音、打断、显示、音乐、相册、天气、Web、更新设置
    ui/alarm/                  闹钟列表 / 编辑 / 响铃
    web/                       内置 HTTP 服务、PIN 鉴权、mDNS、REST API
    update/                    自动检查、下载与校验
    util/                      日志、启动追踪、权限
  app/src/main/assets/web/     离线 Web 管理后台（HTML/CSS/JS）
  app/src/main/jniLibs/        各 ABI 的 libtangbao_core.so 与 sherpa-onnx 运行库
  app/src/main/java/com/k2fsa/sherpa/onnx/   第三方 sherpa-onnx Java 绑定（不改动）
  remote/                    配套「糖包遥控器」App（文字/语音对话、音乐点播、原生音箱设置同步、Cookie 凭据工具）
rust/core/
  src/config.rs                配置模型（含 camera.allowPhoto）
  src/camera.rs                本地 JPEG 采集与校验
  src/dsp/dynamics.rs          线性域前馈动态范围处理器
  src/dsp/                     FFT、重采样、MFCC、VAD、DTW、唤醒词
  src/net/ws.rs                通用可中断 WebSocket 客户端
  src/net/                     HTTP/SSE/WAV、ASR、LLM、逆向网页通道、TTS、搜索、天气
  src/tools.rs                 数据驱动 OpenAI Function Calling 工具注册表
  src/engine.rs                采集 → VAD/KWS → 状态机 → 识别/对话/合成流水线
  src/jni_api.rs               JNI 导出
docs/                          构建、配置、接口、音源、技能、更新与协议说明
scripts/                       工具链、Rust 构建、模型下载、图标与自检脚本
```

## 第三方开源组件

本项目保留并合规公示以下主要第三方组件，完整版权与许可证信息见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)：

- **sherpa-onnx**（Apache-2.0）：离线 KWS 绑定、原生库与内置权重模型
- **ONNX Runtime**（MIT）：`libonnxruntime.so` 推理运行时
- **QuickJS Wrapper**（Apache-2.0）与 **QuickJS**（MIT）：洛雪自定义音源 JS 执行引擎
- **pinyin4j**（GPL-2.0）：中文唤醒词转拼音音素
- **holiday-cn**（CC0-1.0）：法定节假日与调休数据
- **Rust crates**（MIT / Apache-2.0 / MPL-2.0 等）：见 Cargo.lock 与声明文件

## 隐私

唤醒判断（VAD 与唤醒词匹配）和设备状态读取在本地完成；唤醒后的识别、对话与合成请求仅发往用户在设置中配置的服务。API Key、网页 Token、豆包 Cookie 与长期记忆保存在应用私有目录或本机配置中，不随仓库、日志或配置导出泄漏。

## 变更记录

### v1.12.35（2027-01-01）

- 修复询问明天、后天天气时重复播报当天实况的问题。现在可查询今天至大后天的天气，也可以一次问「明后天天气怎么样」。缺少对应日期的数据时会提示刷新。
- 改善市县名称匹配。网页修改城市后会清除旧定位坐标，同时手填的新坐标会保留。IP 定位可能指向运营商出口城市，位置不准时可手动填写市县名或经纬度。
- 音箱版本码 57，Rust 核心 1.12.35，遥控器继续使用 v1.0.4。

### v1.12.34（2026-12-28）

- 首次安装或从小智 AI 升级后，未配置对话服务的用户可用安卓手机扫码[下载糖包遥控器](https://pan.quark.cn/s/f43b19ab5ba6?entry=webother)。两台设备连接同一 Wi-Fi，确认绑定自己的音箱，再导入豆包 Cookie。推送成功后首页自动刷新。
- 自有 API 可从首页直接进入配置。设置 → AI 对话服务可随时重看扫码步骤。音箱 versionCode 56，沿用 v1.12.33 核心及遥控器 v1.0.4。

### v1.12.33（2026-12-27）

- **修复「说了再见还是在聆听 / 继续接环境音聊天」**：此前 Java 侧识别到「再见」只停音乐，核心仍把「再见」发给大模型闲聊，且大模型未调用结束工具时播报完会按连续对话进入 `followup` 免唤醒追问窗口（实测说完「再见，有需要随时叫我」后仍收音回答了环境里的「哈哈哈」）。现核心 `handle_text` 对告别语（再见/拜拜/晚安/退下/不用了/回待机 等）在本地直接收口：不等大模型、固定短答告别语并提前置 `end_after_playback`（避免极短播报竞态）、清除网页会话路由，播完直接回 `sleep` 不再进入追问聆听。
- **「停止 / 退下 / 别说了 / 闭嘴」类指令执行后直接回待机**：`Intent::Stop` 纳入播后/执行后回 `sleep` 的本地意图（此前会走 `after_turn` 继续进追问窗口）；Web/文字模拟指令里的 `Stop` 同步直接回 `Sleep`。
- 音箱 `versionName=1.12.33`（`versionCode=55`，Rust `1.12.33`），支持 OTA；遥控器维持 `v1.0.4`（继续附带同名 APK 供遥控器 OTA 解析最新 Release 使用）。

### v1.12.32（2026-12-27）

> 统一发版 tag `v1.12.32`，连同负责人刚合入 `main` 的增益修复（#168）与上一轮 LLM 失败反馈（`1.12.31` 内容）一起发布音箱与遥控器 OTA。

- **音箱（v1.12.32 / 54，Rust 1.12.32）**：包含 #168 增益与底噪修复（防止数字静音拉低底噪、限制恢复收音时增益、按原始帧隔离填零保留释放与断句计时）与 LLM 失败反馈（模型报错时给出明确字幕回复气泡并用本地系统 TTS 口播原因，说完回待机），以及 v1.12.29/1.12.30 的全部优化与开关屏幕修复。
- **糖包遥控器新增应用内 OTA（v1.0.4 / 14）**：设置页新增「关于遥控器 → 遥控器在线更新（OTA）」，无需绑定音箱即可检查本仓库最新正式 Release；只匹配 `tangbao-remote-v<版本>.apk` 并按遥控器自身版本号比较（不会误下音箱包），多国内镜像 + GitHub 源站兜底下载，校验大小、SHA-256、包名、版本码与签名证书一致后通过只读 `content://` 拉起系统安装器；未授予「安装未知应用」权限时自动跳转系统设置并在返回后接续安装。升级遥控器后未来版本均可直接 OTA 升级（旧版遥控器本身无 OTA，首次需手动安装本版 `tangbao-remote-v1.0.4.apk`）。

### v1.12.31（2026-12-27）

- **修复 LLM 失败像「消息没发出去 / 完全没反应」**：之前模型报错只发内部 `error` 事件就直接回待机，既不产生字幕/对话回复气泡也不播报原因，遥控器和网页对话里永远等不到助手回复。现失败后固定发出明确的助手回复文案（按超时、DeepSeek Token 失效、豆包 Cookie 失效/未返回正文、频控等给出可操作提示），并用本地系统 TTS 口播简短原因（不依赖可能已失效的云端语音登录），说完自动回待机不留在追问窗口。

### v1.12.30（2026-12-27）

- **修复「打开屏幕 / 关闭屏幕」后仍在聆听**：屏幕开关本地技能执行后直接回待机 `Sleep`（此前进入 `followup` 追问窗口且保护期为 0，熄屏后仍开麦收环境音，导致把环境声误识别成点歌或发给 LLM）。
- **技能确认语防自录**：`SkillTts` 播报本地确认语期间给麦克风与 KWS 加静默窗，确认语真正播完后收紧到 250ms 尾音余量即恢复待机唤醒；「停止」时同步提前解除静默窗。

### v1.12.29（2026-12-27）

> 汇总 `optimize/web-dialog-speech` 与 `fix/followup-noise` 分支全部优化与实测回归修复（详见 `docs/OPTIMIZATION.md` 与草稿/合并 PR #163、#165）。负责人于 2026-12-27 批准合入 `main` 并发布 Release / OTA。

- **网页会话与流式口播基线**：豆包/DeepSeek 网页反代首轮完整携带人设/记忆/工具手册，仅确认会话初始化成功后进入精简续聊；会话失效在未输出/无副作用时仅恢复一次；12 次轮换、人设/工具指纹变更重开会话；DeepSeek 429 冷却按账号隔离且冷却期不重复请求；口播剥离引用/Markdown/代码块噪声，表格按单元格停顿朗读，纯 JSON/代码给出短提示并保留字幕原文（#163、#165）。
- **轮次隔离、取消与超时预算**：全局单调 `turn_id` 贯穿录音/识别/LLM/工具/字幕/TTS，旧轮次迟到回调与工具幂等去重不串台；打断/超时/停止主动取消网络读写、DNS 与排队合成（HTTP 分段 100ms 取消切片）；ASR/首字/搜索/识图与整轮 45s 总预算；慢请求移入有界后台线程不阻塞实时暂停/音量/唤醒。
- **追问与唤醒**：修复追问误录与切源过渡截字（统一 160ms 开口确认与动态底噪）；自定义唤醒词重载收口到引擎自监听（不依赖服务绑定）、主设置页与语音设置页实时刷新「正在应用/生效」；自定义唤醒词行采用独立门限/加权参数提升弱音节词召回，KWS 波束固定 4 防多词共享前缀串标签。
- **「关闭屏幕」与设备控制**：修复 Android 15 系统设备管理员激活页因 `FLAG_ACTIVITY_NEW_TASK` 一闪即退的问题（前台直启不带 NEW_TASK，透明跳板兜底，提示语对齐系统「启用」按钮）；支持设置页直接申请麦克风权限。
- **Shizuku 高级选项（默认全关）**：原生高级页与网页状态展示服务可用性、授权身份、设备能力与撤销入口；能力开关仅本机原生页可改、允许清单精确匹配、模型只传固定枚举动作或包名。已支持 Shizuku 真休眠 `sleep` 与亮屏守卫锁屏 `lock`（非黑色遮罩），以及导航/媒体键/音量/启动允许清单应用的逐项开关。第二种授权方式待负责人后续确认方案。
- **绘本、音源与听感诊断**：HTTPS 绘本本地代理并发上限/写超时/切库旧流断开与拒绝前请求头排空；遥控器/网页/音箱音源导入统一 4 MiB 显式边界且失败保留旧配置；新增 `stage` 七阶段耗时与 P50/P95、`runtime` 内存/线程/AEC/监听计数/健康状态展示与导出日志脱敏。
- **长稳与界面**：核心模块按职责拆分，服务重建监听器/绑定计数可观测；「麦克风」状态按未授权/已静音/未启动区分，服务停止时不再残留旧状态文案。
- **糖包遥控器升级至 v1.0.3 (13)**：本地持久化保存豆包 Cookie、DeepSeek Token 与推送选项（进程重启不丢）；登录抓取页不再在打开/切换/抓取成功时清空 WebView Cookie 与 localStorage，「清空换号」仅清理当前平台登录态，不影响另一平台。仍附 `tangbao-remote-v1.0.3.apk`。

### v1.12.28（2026-12-25）

- **修复逆向豆包 / 逆向 DeepSeek 联网搜索失效**：联网搜索 `auto` 模式不再把逆向网页通道当作自带联网，恢复挂载本地 `web_search` 工具（豆包请求体没有联网开关、DeepSeek 仅在模型自行判断时才搜索）；只有显式选择「仅使用模型自带联网」才走原生联网（#157）。
- **DeepSeek 原生联网角标清理**：剥离 `[citation:N]` 角标（含跨流式块拆分），避免流式 TTS 念出引用标记（#157）。
- **内置搜索诊断日志**：`web_search` 记录命中条数/耗时，失败时汇总 Bing / DuckDuckGo / 维基三个源的具体原因（#158）。

### v1.12.27（2026-12-25）

- **主线回归糖包 MIT 实现**：将实验分支整体合入 `main`，移除旧 `com.xiaozhi.speaker` 包与小智云端协议栈（`XiaozhiAudio`、`OpusCodec`、旧 `AutoGain`、小智 MCP/工具命名及 tenclass 云端地址）与早期「工作咩闹钟」实现，应用内核心库、包名与工具层统一为糖包独立实现。
- **家庭绘本馆（ListenBook）**：修复 Android 7.0 等老系统因缺 ISRG Root X1 根证书导致 HTTPS 绘本流一直缓冲无法播放的问题（本机回环流代理透传 Range，支持自动连播）；修复绘本播放失败后误回退去音乐源搜同名歌曲的问题；WebUI 绘本地址/Token/超时自动保存，刷新书库与试播前自动落盘。
- **唤醒与播报打断**：新增 KWS 候选能量变化复核与解码流重置，减少底噪/尖峰误唤醒；播报/思考期间保留最近 1.4 秒音频，打断后无需等「我在」即可直接接续说新指令；打断方式统一为「关闭 / 唤醒词 / 实时说话」，唤醒灵敏度改为「保守 / 标准 / 灵敏」三档。
- **拍照识图与遥控器**：接入逆向豆包与 DeepSeek 网页原生拍照识图（#152）；「糖包遥控器」升级至 **v1.0.2 (12)**，重做对话与语音直传、原生「音乐与技能」（绘本馆配置与试播、洛雪音源导入与管理）、官网 WebView 登录抓取并自动推送 Cookie 至勾选音箱、网页后台音源文件导入及深浅色切换体验优化。
- **发版规范**：应用内 Rust 核心版本号与 `versionName`、git tag 对齐；Release 音箱包统一采用 `tangbao-speaker-v<版本>-<abi>.apk` / `tangbao-speaker-v<版本>-universal.apk` 命名并附 `SHA256SUMS-1.12.27.txt`。

## 许可

本项目代码以 **MIT License** 发布，详见 [LICENSE](LICENSE)。第三方组件继续适用各自许可证，详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
