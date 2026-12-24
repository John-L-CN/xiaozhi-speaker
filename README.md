# 糖包音箱 · Tangbao Speaker

糖包音箱是一台把闲置 Android 手机 / 平板变成端侧直连 AI 智能音箱的应用：离线语音唤醒、连续对话、可打断、字幕、横屏时钟、天气、电子相册与闹钟都在一台设备上完成。语音识别、对话与合成直接连接用户配置的服务，不再经过历史云端中转。

- **Android 包名**：`com.tangbao.speaker`（调试包后缀 `.debug`）
- **Rust 核心**：`tangbao_core` → `libtangbao_core.so`
- **最低系统**：Android 4.4（API 19）及以上；支持 `armeabi-v7a` / `arm64-v8a` / `x86` / `x86_64`
- **唤醒词**：默认「糖包糖包 / 你好糖包 / 糖包你好」，支持中文自定义唤醒词与音素行
- **许可**：MIT，详见 [LICENSE](LICENSE)；第三方组件见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)

## 下载时选哪个版本？

[打开糖包音箱下载页](https://github.com/John-L-CN/xiaozhi-speaker/releases) · **只装一个版本，安装到用作音箱的设备上。** 如果用另一部手机打开了下载页，请把安装包传到音箱设备上再安装。

> 以下说明适用于同时提供 Lite 和 Full 的版本。v1.12.26 还没有分版，下载列表里没有 Full。

| 音箱设备的情况 | 推荐下载 |
|---|---|
| 较新的手机或平板，网页能正常打开 | **Lite 标准版**，安装包更小 |
| 老款 32 位 ARM 设备（如 LGT31），Android 5.0 或以上，网页经常空白或只显示一部分 | **直接装 Full 兼容版**，已内置网页组件，无需先装 Lite |
| Android 4.4 | **只能装 Lite**，系统网页组件较旧，部分网页可能无法使用 |
| 64 位 ARM 或 Intel 设备 | **选 Lite**，当前 Full 仅适配主架构为 `armeabi-v7a` 的设备 |

**找安装包时看文件名末尾**。Full 兼容版以 `-armeabi-v7a-full.apk` 结尾。不清楚设备型号时，选以 `-universal.apk` 结尾的 Lite 通用包。

如果已安装糖包，可在手机 Web 后台的「设备与核心诊断」里查看音箱的 Android 版本和处理器架构（ABI）。

## 只想在音箱上访问官网？

打开「AI 对话服务」顶部的「官网独立登录」，选「登录豆包官网」或「登录 DeepSeek 官网」。Lite 和 Full 都能使用。网页通过支持 Android Custom Tabs 的浏览器打开，关闭标签页即可回到糖包。

登录状态由浏览器管理，可能与这台设备上的普通浏览器窗口共享。糖包不会通过这两个入口读取登录状态或配置音箱对话服务。共用设备请在官网退出账号。请使用仍有安全更新的浏览器。

## 功能概览

| 能力 | 说明 |
|---|---|
| 离线唤醒 | sherpa-onnx KWS 模型随 APK 内置，约 13 MB；默认三组糖包唤醒词，支持中文自动转拼音音素 |
| 连续对话 | 播报结束后进入追问窗口（默认 6 秒、最多 12 轮），可选实时打断或唤醒词打断，带回声门与无 AEC 自动降级 |
| 字幕与界面 | 流式字幕、横屏时钟、天气、相册背景、苹果风设置页与动画组件 |
| 直连 AI | 默认逆向豆包网页版（与豆包语音共用登录 Cookie，扫码即用），第二选项为逆向 DeepSeek 网页版（App 内一键登录自动获取 Token）；另有 DeepSeek / 通义千问 / 硅基流动 / 火山方舟 / TokenRhythm / OpenAI / 自定义兼容接口 |
| 语音识别 | 默认豆包输入法 ASR（免配置、16 kHz PCM 直传、可选纠错加标点）；可切换 OpenAI 兼容 ASR |
| 语音合成 | 默认豆包 TTS（与豆包网页 LLM 共用登录 Cookie），支持自定义云端 TTS 与系统 TTS 回退 |
| 端侧工具 | 数据驱动注册表：设备状态、音量、亮度、屏幕、应用启停、音乐、音频直链、闹钟、绘本、拍照、长期记忆、联网搜索 |
| 拍照理解 | 开启「允许 AI 拍照」后由多模态模型描述画面，默认关闭、不落盘 |
| 音乐 | 兼容洛雪音乐 HTTP 源与自定义 JS 脚本，支持歌单、歌词、队列与播放模式 |
| 闹钟 | 10 种可组合规则：仅一次 / 每天 / 每周几 / 法定工作日 / 法定休息日 / 大小周 / 倒班轮转 / 间隔 N 天 / 每月某日 / 指定日期 |
| 绘本与相册 | 家庭绘本馆 MP3 播放、指定文件夹相册背景、内置视频与 HTML 背景 |
| Web 后台 | 局域网 HTTP 管理与遥控、可选 PIN、mDNS `tangbao-speaker._http._tcp.local`、备份恢复、日志导出 |
| 自动更新 | 经 GitHub Release 检查更新、按 ABI 选包、SHA-256 / 包名 / 版本 / 签名校验；仓库地址待改名后同步更新 |
| 本地隐私 | 唤醒判断全在本地；密钥、Cookie、记忆只存应用私有目录，配置导出自动脱敏 |

## 快速开始

```bash
# 1) 安装 Android SDK/NDK、Gradle、Rust Android target 与 cargo-ndk
bash scripts/install-toolchain.sh

# 2) 编译 Rust 核心 → android/app/src/main/jniLibs/<abi>/libtangbao_core.so
bash scripts/build-rust.sh

# 3) 运行单元测试并构建 APK
cd android
gradle --no-daemon :app:testLiteDebugUnitTest :app:testFullDebugUnitTest
gradle --no-daemon :app:assembleLiteDebug
# 默认标准版：android/app/build/outputs/apk/lite/debug/
# 仅 Android 5.0+ 且主 ABI 为 armeabi-v7a 的老设备可选兼容版
gradle --no-daemon :app:assembleFullDebug
```

首次使用：说「糖包糖包」唤醒 → 在 App 的「AI 对话服务」里选择大模型并填写凭据（默认逆向豆包网页版，第 2 步点「豆包网页登录」完成手机号/扫码或二次认证后对话与语音共用 Cookie；切到逆向 DeepSeek 网页版点「DeepSeek 网页版一键登录」即可自动获取并填入 Token）→ 保存。协议、字段与排障说明见 [`docs/WEB_LLM.md`](docs/WEB_LLM.md)、[`docs/CONFIG.md`](docs/CONFIG.md)、[`docs/BUILD.md`](docs/BUILD.md)。

一键自检（Linux / Git Bash）：

```bash
bash scripts/verify.sh
```

## 项目演进与历史说明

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
    ui/settings/               直连 AI、语音、打断、显示、音乐、相册、天气、Web、更新设置
    ui/alarm/                  闹钟列表 / 编辑 / 响铃
    web/                       内置 HTTP 服务、PIN 鉴权、mDNS、REST API
    update/                    自动检查、下载与校验
    util/                      日志、启动追踪、权限
  app/src/main/assets/web/     离线 Web 管理后台（HTML/CSS/JS）
  app/src/main/jniLibs/        各 ABI 的 libtangbao_core.so 与 sherpa-onnx 运行库
  app/src/main/java/com/k2fsa/sherpa/onnx/   第三方 sherpa-onnx Java 绑定（不改动）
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

## 许可

本项目代码以 **MIT License** 发布，详见 [LICENSE](LICENSE)。第三方组件继续适用各自许可证，详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
