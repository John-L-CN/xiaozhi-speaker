# 构建指南

## 0. 环境

| 组件 | 版本 | 说明 |
|---|---|---|
| JDK | 17 | AGP 8.7.3 要求 |
| Android SDK | platform 34 / build-tools 34.0.0 | `minSdk 19`，`targetSdk 34` |
| Android NDK | 27.2.12479018 | 交叉编译 Rust |
| Gradle | 8.9 | 项目根 `android/` |
| Rust | 1.100+ | `aarch64/armv7/i686/x86_64-linux-android` 四个 target |
| cargo-ndk | 4.x | `cargo ndk` 子命令 |

一次性安装（本机已装好，路径写死在脚本里）：

```bash
bash scripts/install-toolchain.sh
```

## 1. 编译 Rust 核心

```bash
bash scripts/build-rust.sh
```

等价于：

```bash
export ANDROID_NDK_HOME=/home/AIcode/android-sdk/ndk/27.2.12479018
cd rust/core
cargo ndk -t armeabi-v7a -t arm64-v8a -t x86 -t x86_64 \
          -o ../../android/app/src/main/jniLibs build --release
```

产物：`android/app/src/main/jniLibs/<abi>/libtangbao_core.so`（release 配置开了 `lto`、`strip`、`panic=abort`）。

## 1.5 端侧模型（构建期拉取，产物自带）

```bash
bash scripts/fetch-models.sh          # 幂等；--force 重下
```

- `assets/models/kws/`：KWS 唤醒词模型（zh-en 3M 2025-12-20：fp32 encoder 约 12 MB + decoder 0.74 MB + joiner 0.33 MB + tokens，共约 13 MB）
- `assets/models/asr/`：离线识别模型（int8 zipformer，40 MB，4 文件，HF + hf-mirror 双源）

Gradle 的 `preBuild` 挂了 `fetchTangbaoModels`：缺模型时自动跑脚本，已有则跳过。
模型不进 git（`.gitignore` 里 `assets/models/`），所以**新克隆第一次构建需要联网**；
装进 APK 后，设备端不再下载（`AsrModelManager.installFromAssets()` 直接拷）。

## 2. 打 APK

```bash
cd android
export JAVA_HOME=$(dirname $(dirname $(readlink -f $(which java))))
export ANDROID_HOME=/home/AIcode/android-sdk
gradle :app:assembleDebug :app:assembleRelease              # 音箱（不再分 Lite / Full，不打包 GeckoView）
gradle :cookie-helper:assembleDebug :cookie-helper:assembleRelease  # 配套「糖包 Cookie 助手」
```

产物：

- 音箱（Android 4.4+，统一精简版）：`android/app/build/outputs/apk/{debug,release}/app-<abi>.apk` 与 `app-universal.apk`（debug 文件名带 `-debug` 后缀）。包名与签名在 debug/release 间规则与旧版一致；当前 release 使用 debug 签名，上架请换自己的 keystore。
- Cookie 助手（Android 8.0 / API 26+，零第三方运行库、只用系统 WebView）：`android/cookie-helper/build/outputs/apk/{debug,release}/cookie-helper[-debug].apk`（约几十 KB 级，无浏览器内核、无模型与原生库）。
- 对外发布/交付时文件名需带版本号（版本来源为 git tag），例如 `tangbao-speaker-vX.Y.Z-armeabi-v7a.apk` 与 `tangbao-cookie-helper-v0.1.0.apk`。

## 3. 安装

```bash
# 音箱（按设备 ABI 选择）
adb install -r android/app/build/outputs/apk/debug/app-armeabi-v7a-debug.apk
# 现代手机上的 Cookie 助手
adb install -r android/cookie-helper/build/outputs/apk/debug/cookie-helper-debug.apk
```

Android 4.4 设备用 `adb install` 或直接把 APK 拷进设备点击安装（需允许“未知来源”）。

## 4. 首次配置

1. 允许麦克风权限（6.0+ 会弹窗；4.4 安装即授权）。
2. 获取 Cookie / Token（两种方式任选）：
   - **手机 Cookie 助手自动推送（推荐）**：在现代手机安装「糖包 Cookie 助手」→ 自动扫描局域网音箱（或手动输入音箱 IP）→ 点「WebView 登录抓取」在系统 WebView 官方页完成登录 → 自动推送给勾选音箱；也可一键复制 Cookie 手动粘贴。若音箱设了后台密码，在助手里填上密码（作为 `X-Admin-Pin` 发送）。详见 [`COOKIE_HELPER.md`](COOKIE_HELPER.md)。
   - **音箱本机粘贴**：在「设置 → AI 对话服务」点第 2 步「粘贴 Cookie」粘贴豆包 Cookie（支持 Cookie 请求头 / Copy as cURL 整段文本），或选「DeepSeek 网页版」后点「粘贴 DeepSeek Token」粘贴 `userToken`；也可在 Web 后台网页粘贴。也可选官方 OpenAI 兼容 API。
   - 识别默认豆包输入法 ASR，无需额外配置；播报声音来源也可在高级设置改用系统 TTS / 自定义接口。
3. 回主页，说「糖包糖包」→ 听到应答后直接说问题（唤醒词可在「语音与唤醒」里自定义或改用内置离线 KWS）。

## 5. 单元测试（不需要设备）

```bash
cd rust/core && cargo test        # 117 个用例：FFT/MFCC/VAD/DTW/KWS/WAV/SSE/配置/闹钟
```

## 6. 常见问题

| 现象 | 处理 |
|---|---|
| `cargo ndk` 报找不到 NDK | 确认 `ANDROID_NDK_HOME` 指向 `ndk/27.2.12479018` |
| Gradle 卡在下载依赖 | 本机走 Xray 代理，`android/gradle.properties` 已写 `systemProp.*.proxy*` |
| `ring` 编译失败 | 确认 NDK 版本与 target 齐全：`rustup target list --installed` 应含 4 个 android target |
| 装机后一唤醒就崩 | 看 `adb logcat -s XZCore`，多为 `.so` 未打包（`abiFilters` 与产物 ABI 不匹配） |
| 4.4 设备装不上 | `minSdk 19`，但部分 ROM 需要 `android:targetSdkVersion` 降级；可临时把 `targetSdk` 改 28 再装 |
| 无声音/采集失败 | 「语音与唤醒 → 麦克风自检」看电平；若恒为 -90，检查是否被其他应用占用麦克风 |

## 7. 目录约定

- `jniLibs/` 只放构建产物，**不要手改**；`.so` 由 `scripts/build-rust.sh` 生成。
- 修改 Rust 接口（`jni_api.rs` 的 `Java_...` 函数名）必须同步 `core/CoreBridge.java`，否则 `UnsatisfiedLinkError`。
