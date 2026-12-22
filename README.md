# 小智音箱 · XiaoZhi Speaker

> [!IMPORTANT]
> **项目灵感来源：[zanjie1999/workdayAlarmClockAndroid](https://github.com/zanjie1999/workdayAlarmClockAndroid)**
>
> 本项目为纯 AI 开发，疑似有部分代码直接抄袭自上述项目，建议优先使用原项目。

一台“自己造”的智能音箱：把闲置的 Android 手机/平板变成 **语音唤醒 + 连续对话 + 可打断 + 字幕 + 横屏时钟 + 天气 + 电子相册 + 闹钟** 的桌面音响。

- **Rust 核心**（`rust/core`，~4.5k 行）：唤醒词检测、VAD、回声门/打断仲裁、对话状态机、ASR/LLM/TTS 编排、天气、闹钟时间计算。
- **Java 壳**（`android/`，纯 framework + Concentus / pinyin4j / QuickJS）：苹果风格 UI、音频采集/播放、前台服务、闹钟调度、相册、中文自定义唤醒词转音素。
- **兼容 Android 4.4（API 19）及以上**，四个 ABI（armeabi-v7a / arm64-v8a / x86 / x86_64）。

## 功能

| 能力 | 说明 |
|---|---|
| 语音唤醒 | **不用录音**：离线 KWS 模型（sherpa-onnx zipformer zh-en 3M 2025-12-20，fp32 权重约 13MB）随 APK 内置，内置「小智小智 / 小智同学 / 你好小智 / 小智你好」，支持用中文添加自定义唤醒词（自动转拼音音素）或直接写音素行；纯本地判定，**不联网、不上传** |
| 连续对话 | 「小智 AI → 对话」里有独立开关；播报结束后进入 2~12s 等待窗口，最多 12 轮 |
| 打断 | 「实时打断」（开口即断）+「唤醒词打断」（喊唤醒词才断）两个开关；内置**回声包络门**，并在当前采集链路确实未启用 AEC、且检测到强回声时自动降级为唤醒词打断；有硬件 AEC 的设备自动走通话采集链路，不会因 `AcousticEchoCanceler` 效果接口未暴露而误报“无 AEC” |
| 字幕 | 识别结果 + 回复逐字流式显示，最多 5 行，可关 |
| 横屏时钟 | 超大细体时钟 + 日期星期，hero/minimal 两种样式，夜间自动变暗、防烧屏 |
| 天气 | Open-Meteo（免密钥），城市搜索/定位，30 分钟自动刷新，中文描述 |
| 电子相册 | 指定文件夹轮播，交叉淡入 + Ken Burns 缓慢推拉，可调间隔/随机/暗化 |
| 闹钟 | **10 种规则可组合**：仅一次 / 每天 / 每周几 / **法定工作日（含调休补班）** / 法定休息日 / 大小周 / **倒班轮转（白-夜-休-休…）** / 每隔 N 天 / 每月某日（含月末）/ 指定日期；渐强、贪睡、跳过下一次、响铃时语音播报天气 |
| 倒计时 | 「倒计时十分钟」「十分钟后提醒我关火」，到点全屏提醒 + 响铃 |
| 音乐 | 兼容**洛雪音乐**生态的 HTTP 源：搜索 → 取流 → 流式播放（单曲默认播放一遍，显式要求才循环；歌单按顺序/随机/单曲循环要求播放；绘本专辑按章节播完一遍即停止）；也可直接填音频直链。播放时在首页底部同步显示歌词（当前句高亮 + 下一句预告），可在应用设置与 Web 后台开关并调整位置/对齐 |
| 本地技能 | 音量增减/静音、屏幕亮度、息屏/亮屏、打开/关闭应用、报时/日期/天气、播报 Web 后台地址、停止播报——全部本地解析或经小智 MCP 工具执行 |
| 语音服务 | **小智 AI 官方云端**（OTA → WebSocket → Opus）：激活码绑定（含「Device activated」成功态）、**端侧 ASR 默认**（模型随 APK 内置，录音不出设备）、字幕取自 `tts.sentence_start`；未连接时退回自定义 LLM/TTS 端点；**ASR 供应商可选「豆包输入法」**（Web 后台 `asr.provider=doubao`，匿名设备注册 + 16k PCM 直传；小智开启时只替换识别阶段，LLM/TTS 仍走小智） |
| AI 拍照 | **小智 AI 视觉扩展**：设置页打开「允许 AI 拍照」并授权相机后，模型可调用 `self.camera.take_photo` 拍一张 JPEG 上传到网关下发的视觉地址换回文字描述；默认关闭、不落盘 |
| Web 后台管理 | **无屏/无触摸设备专用**：内置局域网 HTTP/1.1 管理服务（默认 `8080` 端口、支持 mDNS `xiaozhi-speaker` 与可选 PIN 密码），手机/电脑浏览器可设置全部参数、查看激活码与实时字幕、上传相册、编辑 10 种闹钟规则及导出备份；也可说「后台地址是什么」语音播报 IP |
| 运行日志 | Web 后台「运行日志」页实时查看/过滤设备日志（内存 3000 条环 + 512 KB 滚动落盘），可一键导出 **TXT 报告**或 **ZIP 诊断包**（设备信息、运行状态、脱敏配置、核心事件流、线程堆栈、logcat 尽力采集）；崩溃堆栈自动落盘，无需插线抓 `adb logcat` |
| 自动更新 | 启动时经 **GitHub 国内镜像**同步最新 Release（每日最多一次），按设备 ABI 自动挑选并下载 APK，校验 SHA-256 / 包名 / 版本号 / 签名后发出安装提醒；可在「设置 → 关于与自检 → 软件更新」关闭自动更新、手动检查或立即安装 |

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
    ui/settings/             9 个设置页 + 文件夹选择器 + Web 后台管理
    ui/alarm/                闹钟列表 / 编辑 / 响铃
    service/                 前台服务、音频采集与播放、闹钟调度
    web/                     内置局域网 HTTP/1.1 服务端、PIN 鉴权、mDNS 与 REST API
    util/                    日志中心（内存环 + 滚动落盘 + 崩溃兜底）
    data/                    配置、闹钟、相册
  app/src/main/assets/web/   离线苹果风单页管理后台（HTML/CSS/JS）
rust/core/src/
  dsp/                       FFT、重采样、MFCC、VAD、DTW、唤醒词
  net/                       HTTP/SSE/WAV、ASR、LLM、TTS、天气
  state.rs                   状态机 + 回声门
  engine.rs                  流水线编排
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

首次启动 → 「设置 → 小智 AI」点「连接」（未绑定会显示 6 位激活码，去 xiaozhi.me 输入；
绑定成功后服务端回 `{"message":"Device activated"}`，设备继续自动等配置下发）
→ 「设置 → 唤醒与语音」填唤醒词（默认 `小智小智,你好小智`，**不用录音**）→ 回主页说「小智小智」。

端侧模型（KWS 5 MB + ASR 40 MB）由 `scripts/fetch-models.sh` 在构建期打进 APK，
装机后首次启动自动装到应用目录，不需要联网下载。

细节见 [`docs/BUILD.md`](docs/BUILD.md)、[`docs/DESIGN.md`](docs/DESIGN.md)。

## 隐私

唤醒判断（VAD + 唤醒词匹配）100% 在设备本地完成，麦克风数据不出设备。
只有**命中唤醒词之后**的那一轮录音才会送到你配置的 ASR/LLM 服务。密钥只存本机 `SharedPreferences`。

## 许可

MIT
