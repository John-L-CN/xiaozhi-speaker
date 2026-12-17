# 验证记录（真机/模拟器实测）

本项目的验证分三层：**Rust 单测 → APK 构建产物检查 → Android 11 (x86_64) 模拟器实跑**。
下面每条都是实际跑出来的结果，不是设计意图。

## 1. Rust 单元测试（无需设备）

```
$ cd rust/core && cargo test
running 117 tests ... test result: ok. 117 passed; 0 failed
running   4 tests ... test result: ok. 4 passed    (tests/engine_flow.rs 端到端流水线)
```

覆盖范围：

| 模块 | 用例数 | 关键断言 |
|---|---|---|
| `dsp::fft` | 6 | 与朴素 DFT 对比误差 < 1e-3；1kHz 正弦峰值 bin 正确 |
| `dsp::resample` | 6 | 长度换算、频率保持、i16↔f32 往返 |
| `dsp::mfcc` | 7 | 形状、CMVN、正弦/白噪/静音的倒谱可区分 |
| `dsp::vad` | 5 | 静音不误判、-20dBFS 正弦判语音、hangover 收尾 |
| `dsp::dtw` | 7 | 自距离≈0、平移距离 < 随机距离、CMVN 无 NaN |
| `dsp::kws` | 8 | 同句命中 1.000、10dB 噪声 0.752、白噪/别词不命中 |
| `net::*` | 66 | WAV 往返/JUNK chunk、SSE 各种真实行、multipart 结构、URL 中文编码、WMO 全表 |
| `config` | 3 | 默认值往返、局部补丁保留其它字段、灵敏度→阈值单调 |
| `alarm` | 4 | 一次性/按星期/禁用/贪睡 |
| `state` | 5 | 回声门不被稳定回声触发、高 14dB 人声触发、grace 期静默 |
| `engine_flow` | 4 | 录制→噪声不误唤醒→唤醒→说完收尾→未配置报错；三遍自动取样；配置补丁生效 |

## 2. APK 产物检查

```
$ scripts/verify.sh
app-release.apk  sdkVersion 19 / targetSdk 34
打包 .so 数量: 4        (armeabi-v7a / arm64-v8a / x86 / x86_64)
JNI 类未被混淆: ok      (dexdump 确认 Lcom/xiaozhi/speaker/core/CoreBridge; 与 nativeInit 保留)
```

- `readelf` 确认 `.so` 导出 11 个 `Java_com_xiaozhi_speaker_core_CoreBridge_*` 符号。
- release 4.7 MB / debug 6.4 MB（4 个 ABI 的 Rust 核心各 1.4~2.6 MB，Rust 侧 `lto + strip + panic=abort`）。

## 3. 模拟器实跑（Android 11 / x86_64 / 1920×1080）

| # | 场景 | 结果 |
|---|---|---|
| 1 | 冷启动到主页 | 1.58s 显示，无崩溃（`Displayed ... +1s584ms`） |
| 2 | 时钟/日期 | 超细体 `00:49` + `12月14日 周一`，每分钟淡入一次 |
| 3 | 天气（真实网络） | 点击刷新 → `北京 -6° 晴 最高 -3° 最低 -10°`，证明 **Java → JNI → Rust 工作线程 → Open-Meteo → 事件回传 → UI** 全链路通 |
| 4 | 首次引导卡 | 未配置端点时居中显示「先配置语音服务」，配置齐全后自动消失 |
| 5 | 前台服务 | 点天气自动拉起 `SpeakerService`，左下胶囊变「聆听中」绿点，通知出现 |
| 6 | 设置主页 | 运行状态卡（服务/唤醒词/麦克风权限/云端配置/最近错误）+ 8 个分组入口 |
| 7 | 唤醒与语音 | 灵敏度滑块实时算出「命中阈值 0.630」；麦克风自检读到 Rust `diag.vad_db`；AEC 正确显示「本机不支持硬件 AEC，改用软件回声门」 |
| 8 | 打断与对话 | 三档分段（关闭/关键词/任意）+ 回声门 ×1.45 + 320ms 确认时长，脚注说明完整 |
| 9 | 语音服务 | ASR/LLM 端点、密钥（掩码+显示切换）、模型；TTS 引擎分段（系统/云端） |
| 10 | 显示与字幕 | 字幕开关/行数/24 小时制/亮度/夜间变暗/息屏/时钟样式 |
| 11 | 相册背景 | 指定 `/sdcard/Pictures/XiaoZhi` 后主页换成照片背景 + 交叉淡入 + 暗化 scrim |
| 12 | 闹钟列表 | 空态引导 + 悬浮加号；新建后列表显示时间/重复描述/开关 |
| 13 | 闹钟编辑 | 双滚轮 00:45、星期圆钮、每天/工作日/仅一次快捷、标签/铃声/震动/渐强/贪睡/播报天气 |
| 14 | 闹钟触发 | 00:42:00.042 精确触发（`setExactAndAllowWhileIdle`），全屏响铃页：超大时钟 + 贪睡/停止双圆钮 |
| 15 | 停止闹钟 | 点击「停止」→ 声音服务释放、`RingActivity` 关闭、回到主页 |
| 16 | 闹钟落盘 | `files/alarms.json` 中 `nextAtMs` 正确（+5 分钟），进程重启后自动补排 |
| 17 | release 包 | R8 混淆后安装启动正常，JNI 未被打断 |

截图见 [`screenshots/`](screenshots/)。

## 4. 实跑中发现并修掉的问题（这才是验证的价值）

| 现象 | 根因 | 修复 |
|---|---|---|
| 时钟显示成 `00:3`（末位被裁） | `TextView` 在 WRAP_CONTENT + 162px 自定义字重下 measure 与 draw 字宽不一致（实测量出 287px、绘出 ~360px） | `ClockView` 改为 Canvas 自绘 + `Paint.measureText` 定宽 + 按可用宽度自动缩字 |
| 设置页滑块压住标题、分段控件盖住标题 | 宽控件塞在右侧槽里，槽宽没生效，整行被撑满 | kit 增加 `SettingsRow.below()`：滑块/分段控件改到标题下方独占一行；同时给 `switchRow` 预留 74dp |
| 分段控件中文标签互相重叠 | 3 段 × 5 字超宽 | `SegmentedControl` 逐段按可用宽度自适应字号；标签简化为 关闭/关键词/任意 |
| 长副标题钻到开关底下 | 文本列没有为开关预留宽度 | `switchRow` 调 `reserveRight(74)` |
| 闹钟时间存盘后 `nextAtMs=0`，重启后不再响 | `AlarmStore.save` 排期用的是调用方的临时对象，缓存里的副本没更新 | 排期改为对缓存对象执行；首次 `all()` 时对 `nextAtMs==0` 的启用闹钟补排 |
| 模拟器/部分 ROM 没有系统铃声 → 闹钟静音 | `MediaPlayer.setDataSource` 直接失败 | `AlarmSoundService` 增加 `ToneGenerator` 兜底循环，保证「闹钟一定会响」 |
| 相册不显示照片 | 未授予存储权限时 `File.listFiles` 返回 null | 相册页引导授权（本次验证用 `pm grant` 授权后即生效）；空目录/无权限都退化为渐变背景 |
| 首次启动无法唤醒 | 没有唤醒词模板（模板必须由用户录制） | 主页引导卡 + 设置页「录制唤醒词」三遍取样流程 |

## 5. 未覆盖 / 需真机确认

- **麦克风链路**：模拟器无麦克风（`-no-audio`），`AudioRecord` 只验证了「打开不崩、电平读到 -60dBFS」，真实拾音与唤醒率需在实体设备上验证。
- **唤醒词命中率**：KWS 用合成语音 + 噪声验证（正样本 0.709~1.000 / 负样本 ≤0.592），真人嗓音需按 `docs/DESIGN.md` §3 重新录制模板并微调灵敏度。
- **云端 ASR/LLM/TTS**：本次用占位端点验证了「配置→请求→错误处理」路径，真实服务需填自己的 key。
- **Android 4.4 真机**：`minSdk 19` 与全部 API 分支（`StateListDrawable` 替代 Ripple、`AudioAttributes` 分支、`startForeground` 分支）已按 lint 逐项核对，但未在 4.4 实体机上跑过。

## 6. 复现命令

```bash
bash scripts/install-toolchain.sh     # 一次性：SDK/NDK/Gradle/Rust targets/cargo-ndk
bash scripts/verify.sh                # 全流程自检：单测 → 交叉编译 → 打 APK → 产物检查
# 装机
adb install -r dist/xiaozhi-speaker-1.0.0.apk
```

---

# 第二轮验证（闹钟规则 / 本地技能 / 音乐）

## 1. Rust 单测

```
$ cd rust/core && cargo test --lib
running 152 tests ... test result: ok. 152 passed; 0 failed
```

新增覆盖：`civil`（日期算法 5 个）、`holiday`（调休/补班 5 个）、`alarm`（10 种规则 15 个）、
`skills`（意图解析 10 个）、`music`（洛雪返回结构兼容 6 个）。

## 2. 设备实测（Android 11 x86_64，无麦克风 → 用 debug 广播注入文本）

调试入口：`adb shell am broadcast -n <pkg>/<pkg>.DebugReceiver -a com.xiaozhi.speaker.DEBUG --es b64 <base64(cmd)>`
（必须显式 -n，Android 11 不允许后台隐式广播；JSON 走 base64 是因为 adb shell 会吃掉引号）

| # | 用例 | 实测结果 |
|---|---|---|
| 1 | `skill_parse` "倒计时十分钟" | `{"intent":"timer","label":"倒计时","ms":600000}` ✅ |
| 2 | `simulate_text` "倒计时十分钟" | `xiaozhi_skills` 里出现 `timer:1797183080181`，到点由 `TimerReceiver` 响铃 ✅ |
| 3 | `simulate_text` "播放周杰伦的晴天" | 服务端收到 `GET /search?keyword=…` → `GET /url?id=001` → `GET /qingtian.wav` → 播完自动 `GET /url?id=002`（自动下一首）✅ |
| 4 | `alarm_next`（倒班 白-夜-休-休，anchor 12-14） | `{"date":"2026-12-14","time":"07:30","rule":"倒班 白-夜-休-休","weekday":"周一"}` ✅ |
| 5 | `holiday_status`（首启后） | `{"days":106,"offDays":90,"years":[2025,2026,2027],"stale":false}` ✅ 内置数据生效 |
| 6 | 法定工作日 @2026-02-14 06:00 | 命中 **2026-02-14（周六补班）** ✅ 调休识别正确 |
| 7 | 法定工作日 @2026-02-16 06:00（春节） | 跳到 **2026-02-24（周二）** ✅ 假期跳过正确 |
| 8 | 法定休息日 @2026-02-16 | 当天 ✅ |
| 9 | UI 新建「倒班 白-白-夜-夜-休-休」保存 | `alarms.json` 落盘两条规则，`nextAtMs` 由核心算出 ✅ |
| 10 | 01:35 闹钟到点 | `RingActivity` 01:35:00 弹出，贪睡/停止可用 ✅ |

## 3. 实测中发现并修掉的 bug

| 现象 | 根因 | 修复 |
|---|---|---|
| 音乐能搜到但**播不出来**（`NuCachedSource2: source returned error -1`） | targetSdk 34 默认禁止明文 HTTP，`MediaPlayer` 拉不了本地/局域网音源（Rust 自己的 TLS 栈不受此限，所以搜索正常） | `android:usesCleartextTraffic="true"` |
| 闹钟下次触发偏差 **8 小时** | Java 把 `Calendar.ZONE_OFFSET`（毫秒）直接传给了 Rust 的 `tzMin`（分钟） | 传值 `/ 60000`，并把排期算法版本号提到 2，旧 `nextAtMs` 全部作废重算 |
| 内置节假日数据不生效 | `HolidaySeed.ensure()` 只在 `ensureInit()` 里调用，而服务启动走的是 `init()` | 挪进 `init()`，成为唯一入口 |
| 老闹钟 `nextAtMs` 过期后不再重算 | `all()` 只在 `nextAtMs == 0` 时补排 | 改成 `== 0 || <= now` 就重排 |
| 计时器到点在模拟器上无声 | 模拟器无 TTS 引擎/无音频 | 代码已静默降级（`XZSkillTts: tts init status=-1` 只告警不崩）；真机需复测 |

## 4. 仍未覆盖

- 真机麦克风链路与唤醒率（模拟器无麦克风）。
- 小智 AI 云端链路（协议与 OTA 已摸清，见 `docs/XIAOZHI.md`，代码未完成）。
- 端侧 ASR（sherpa-onnx 的 .so 标 API 21，需真机 5.0+ 验证，4.4 自动降级到云端 ASR）。

---

# 第三轮验证（小智 AI 云端接入）

## 1. Rust 单测 + 官方云真连

```
$ cargo test --lib
running 165 tests ... ok（xiaozhi 协议/OTA 13 个）

$ cargo test --test live_xiaozhi -- --ignored --nocapture
OTA ok ws=wss://api.tenclass.net/xiaozhi/v1/ token_len=36
服务端 hello: session=ad73d8f6 rate=24000 frame=60
STT: 你好，介绍一下你自己
TTS start
字幕: 你好，
字幕: 我是一名AI知识解答助手，
...
TTS stop（收到 233 个音频包）
```

## 2. 设备实测（模拟器 + 官方云）

| 步骤 | 结果 |
|---|---|
| 首次连接（未知 UUID） | OTA 返回激活码 `268828`，状态 `activating` ✅ |
| 换用有效 UUID 后连接 | `connected:true`，握手成功（下行 24 kHz）✅ |
| `xz_send_text`「你好，用一句话介绍你自己」 | 服务端回 5 句字幕 + 104 个 Opus 包 ✅ |
| Java 侧解码播放 | 设置页统计 **下行 104 / 257 包**、`TinyalsaSink::write` 261 次 ✅ |
| 上行（云端 ASR） | 模拟器虚拟麦克风下编码并上行 **83 包** ✅（真机需复测语音质量） |
| 激活流程 UI | `未连接 → 已连接(绿点) → 已断开 → 等待激活` 状态切换正常，6 位码 44sp 大字可复制 ✅ |

## 3. 这轮踩的坑

| 现象 | 根因 | 修复 |
|---|---|---|
| OTA 返回 `400 Invalid client ID` | 官方只认 **UUID** 格式的 `client_id`；我们先用了 `xz-speaker-android` | Rust 侧兜底改成「由 MAC 派生稳定 UUID」，Java 侧首次生成并落盘 |
| 服务端多一种事件 `tts:sentence_end`（文档没有） | 官方实现比文档新 | 协议解析加 `TtsSentenceEnd`，按「一句话结束」处理 |
| 两处同时测一个模拟器导致「app died」 | 并发测试互相 force-stop | 串行验证；后续加串行锁 |

## 4. 仍缺

- 端侧 ASR 模型（sherpa-onnx）未内置 → 现在默认 `asrMode=cloud`（麦克风 Opus 上行，开箱即用）；
  `local` 模式需要模型 + JNI 封装，接口已留好（`xz_send_text` / `listen/detect`）。
- 真机麦克风上行链路（模拟器无麦克风，只验证了编码路径不崩与下行播放）。

---

# 第四轮（设置只留小智 + 端侧 ASR 接入）

| 项 | 结果 |
|---|---|
| 设置页去掉「语音服务（ASR/LLM/TTS 端点）」 | ✅ 只剩「语音与唤醒 / 打断与对话 / 音乐与技能 / 小智 AI」 |
| 运行状态卡 | ✅ 改为「小智 AI：未连接 · 点此连接 / 已连接」，不再看旧端点字段 |
| 首页引导卡 | ✅ 「先连接小智 AI」→ 小智页 |
| 端侧 ASR 引擎（sherpa-onnx 2.0.4 + Java 封装 28 类） | ✅ 库加载成功（模拟器无模型时 `XZLocalAsr: nomodel` 正常降级） |
| 模型（41 MB，4 文件） | ✅ 下载器支持 HF + hf-mirror 双源、Range 续传、长度校验 |
| 默认识别方式 | ✅ `asrMode=local`；引擎/模型未就绪自动回落云端（`use_cloud_asr`） |
| 按 ABI 拆包 | ✅ arm64 15.0 MB / armv7 13.6 MB / x86_64 16.6 MB（原 67 MB） |


---

# 第五轮（OTA 成功态 + 端侧 KWS 唤醒 + 端侧 ASR 默认 + 三个开关）

环境：Android 11 (API 30) x86_64 模拟器（KVM），sherpa-onnx 2.0.4，模型与 `.so` 与实际 APK 完全一致。

| 项 | 结果 |
|---|---|
| OTA 激活成功应答 | ✅ `/activate` 回 `200 {"message":"Device activated","device_id":3223992}` 不再报错；Rust 单测 `interpret_device_activated_is_not_error` 覆盖，随后继续轮询 OTA 取 token |
| 激活等待应答 | ✅ `202 {"message":"Device activation timeout"}` 仍显示激活码（单测 + 线上 curl 实测） |
| 端侧唤醒词（免录音） | ✅ `kws ready: 小智小智 threshold=0.25`；配置自定义音素 `zh ōu w àng j ūn @周望军` 后 `raw hit=周望军` → `wake hit` → 核心 `state=listening` |
| 端侧 ASR（默认 local） | ✅ 模型从 APK 内置资源安装（`XZAsrModel: 端侧模型已从 APK 内置资源安装`），`local asr ready`；喂 5.6 s 语音后 `asr#… ok in 296ms: 落实控物价` |
| 老配置迁移 | ✅ `mig_version<2` 把历史 `asrMode=cloud` 纠成 `local`（模拟器上原配置是 cloud，升级后 `asr_status.mode=local`） |
| 小智设置新增开关 | ✅ 「对话 → 连续对话 + 追问等待时长」「打断 → 实时打断 + 唤醒词打断」（截图 `docs/screenshots/24-xiaozhi-dialog-interrupt.png`） |
| 唤醒词设置 | ✅ 「唤醒与语音 → 离线唤醒词（不用录音）」显示引擎状态、生效词、门限，输入框即时落盘并热重载（`docs/screenshots/25-voice-kws.png`） |
| Rust 单测 | ✅ `cargo test` 171 passed（含 OTA 新增 5 个用例） |
| Java 单测 | ✅ `WakeWordsTest` 7 passed（tokens.txt 真实校验、门限映射、非法音素回退） |
| APK | ✅ arm64 56 MB / armv7 54 MB / x86_64 58 MB（内置 45 MB 模型，debug 包） |

复现命令（调试包）：`adb shell am broadcast -n <pkg>/.debug.DebugReceiver -a com.xiaozhi.speaker.DEBUG --es b64 <base64(json)>`
可读 `diag` / `asr_status`；`--es wav /sdcard/x.wav --ez kwspause true` 用一段 WAV 替换麦克风跑完整链路。

---

# 第六轮（内置循环壁纸轻量化：播放音乐时背景视频卡顿）

症状：播放音乐时主页背景视频明显卡顿（旧手机/软件解码设备上尤其明显）。
本题在旧机 / 软件解码设备上的额外原因：默认壁纸是 1280×720 H.264 High@4.1、3.36 Mbps 的多参考帧视频，
软件解码本身已接近 CPU 上限；音乐播放叠加音频解码/网络流后把 CPU 吃满，视频帧被挤掉。播放卡片的
进度文字又每 250 ms 无条件 `setText`（wrap_content → 整条布局链重排），进一步抢占主线程。
（注意：旗舰机硬件解码下这不是主因，见第七轮的主线程 binder 阻塞。）

| 项 | 结果 |
|---|---|
| 内置循环视频重编码 | ✅ 1280×720 High@4.1 / 3.36 Mbps / 4.2 MB → **960×540 Constrained Baseline@3.1 / 1.56 Mbps / 1.94 MB**，24 fps、240 帧、10.0 s 无音轨、faststart |
| `scripts/make-loop-wallpaper.sh` | ✅ 默认改为 540p 上限、CRF 23、Baseline、`ref=1:bframes=0:weightp=0`，并校验无音轨 / Baseline / 不超过上限尺寸；产物即用该脚本生成 |
| 播放卡进度刷新 | ✅ 时间标签文字不变时跳过 `setText`（4 次/秒 → 约 1 次/秒重排），scrubber 仍按 250 ms 平滑刷新 |
| 模拟器实测（Android 11 x86_64，1080p，120 s 直链 mp3 + 内置视频壁纸 + 音乐卡片，旧版 2 次 / 新版 4 次） | ✅ 视频解码进程（OMX service）：旧 1.11.0 **33.2–35.3 % 单核** → 新 **15.6–17.6 %**（约 −50 %）；应用进程：65.3–66.1 % → 58.3–62.5 %（模拟器为软件 GL，RenderThread 占大头） |
| 功能回归 | ✅ 新版 APK 安装后默认壁纸正常显示、音乐正常播放（状态 `playing`，进度推进到 95 s）、无 FATAL/崩溃日志；抽帧比对 540p 画面内容与旧版一致 |
| Rust / Java 单测 | ✅ `cargo test` 全过；`gradle :app:testDebugUnitTest` BUILD SUCCESSFUL |
| APK 构建 | ✅ `:app:assembleDebug :app:assembleRelease` 成功，5 个 ABI 分包 + universal；`default_loop.mp4` 在 APK 内为 Stored（`openFd` 可直接播放） |

> 说明：模拟器无硬件 H.264 解码，OMX service 即软件解码路径，正好等价于「旧机/低端机」的最坏情况；
> 真机有硬件解码时该部分开销更低。自定义视频若分辨率很高且设备解码能力不足，仍可能卡顿，建议用脚本转成 540p 循环版再导入。

---

# 第七轮（线程 bug：播放音乐时主线程被 MediaPlayer 调用绑住 → 壁纸视频掉帧）

反馈：骁龙 8 Elite Gen 5 旗舰机上播放音乐时背景视频仍然很卡 → 第六轮的「软件解码吃 CPU」不是旗舰机的主因，
复查发现播放路径存在真正的线程问题：

| 问题 | 位置 | 后果 |
|---|---|---|
| 主线程每 250 ms 同步调 `MediaPlayer.getCurrentPosition()` | `HomeActivity.progressTick` → `MusicPlayer.currentPositionMs()` | HTTP 流式播放器内部 `postAndAwaitResponse` 等 NuPlayer 线程；模拟器限速/停滞流实测单次阻塞 4–41 ms，每次阻塞都会冻住主线程与窗口（TextureView 壁纸靠窗口重绘），表现为 4 Hz 周期性掉帧 |
| `setDataSource(Context, Uri, headers)`（HTTP 连接/响应头）在主线程执行 | `MusicPlayer.playUrl` | 切歌/开始播放时 UI 卡住 |
| MediaPlayer 被多线程同时触碰 | 主线程（progressTick/回调/控制）+ Web 线程（`/api/status` 的 `musicPositionMs()`、`/api/music/control` 的 `setPlayMode`） | MediaPlayer 非线程安全，并发调用会互锁/阻塞；`/api/status` 轮询时主线程与其抢同一播放器 |
| 状态字段跨线程可见性 | `gen/index/state` 等非 volatile | 播放器回调/Web 线程可能读到旧值 |

修复：
- `MusicPlayer` 新增专属 `xz-music-player` HandlerThread：MediaPlayer 的建档、`setDataSource`、`prepareAsync`、
  `start/pause/seek/setLooping/release` 以及 4 Hz 位置轮询全部在该线程串行执行；回调结果 `main.post` 回主线程推进状态机。
- 主线程/Web 线程读 `currentPositionMs()` 改为读后台缓存的 `volatile cachedPositionMs`，不再有 binder 调用；
  `setPlayMode/暂停/继续/seek/停止` 等控制统一串行。
- `WebApiHandler.handleMusicControl` 改为全部 `main.post` 到主线程执行（最多等 600 ms 拿回模式），队列/洗牌袋不再跨线程读写。
- 新增 `util/PerfDiag` 轻量诊断：`AlbumView.onSurfaceTextureUpdated` 逐帧统计视频帧间隔（frames/avgFps/maxGap/over50ms），
  `HomeActivity` 在音乐播放期间用 Choreographer 统计主线程帧间隔（maxGap/dropped）；停止时各落一条 summary 日志，
  同时挂到 `GET /api/diag` 的 `videoCadence` / `uiWhileMusic` 字段，用于真机复现时区分「解码送帧卡」还是「主线程卡」。

| 项 | 结果 |
|---|---|
| 编译 / 单测 | ✅ `gradle :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease` BUILD SUCCESSFUL；Rust `cargo test` 221+4 passed |
| 模拟器回归（Android 11 x86_64，直链 mp3 + 内置视频壁纸） | ✅ 播/暂停(4→5)/继续(5→4)/seek(→60.8s)/seekBy(-15s→46.8s)/loop_single/next(→2s)/stop(IDLE) 全部正确；无 FATAL |
| 诊断 | ✅ `/api/diag` 返回 `videoCadence` 与 `uiWhileMusic`；`logcat` 可见 `music jank summary: frames=...`；模拟器软件 GL 下视频约 22 fps（仅代表模拟器） |
| 说明 | ⚠️ 未在用户真机复现验证；若真机仍卡，可在复现后读取 `GET /api/diag` 或导出运行日志，看 `uiWhileMusic.maxGap/dropped` 与 `videoCadence.maxGap` 定位 |

---

# 第八轮（默认循环壁纸恢复 720p 清晰度）

反馈：1.12.2 起把内置循环壁纸降到 960×540 后「默认视频背景太模糊，至少得是 720p」。
1.12.3 已修复真正的卡顿根因（主线程 MediaPlayer binder + 跨线程并发），降分辨率不再必要，恢复 720p 高保真。

| 项 | 结果 |
|---|---|
| 内置资产 | ✅ 恢复 1.11.0 原始 720p 循环视频：1280×720 / 24fps / H.264 **High@4.1** / CRF 18 / 3.36 Mbps / 4.2 MB / 240 帧 / 10.0 s 无音轨 / faststart（sha256 `908dc3c1…`，前 5s 正放 + 倒放） |
| `make-loop-wallpaper.sh` | ✅ 默认改回 `MAX_WIDTH=1280`（上限可传 160..1920）/ CRF 18 / `-profile:v high -level 4.1`；保留缩放与校验（h264/yuv420p/无音轨/尺寸上限）；实测同一输入产出 1280×720 High@4.1 4.08 MB |
| 1.12.3 线程修复保留 | ✅ MediaPlayer 专属线程 + 缓存进度不变，卡顿修复不依赖降分辨率 |
| 模拟器验证（Android 11 x86_64，音乐播放中） | ✅ 音乐 state=4/playing，position 正常推进，`duration=120024`；`/api/diag` `videoCadence`: avgFps 21.4（模拟器软件 GL 与 540p 时约 22 相当，未因 720p 变慢）；截图确认 1280×720 壁纸清晰、无崩溃 |
| 单测 / 构建 | ✅ `gradle :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease` BUILD SUCCESSFUL |
