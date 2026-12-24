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
gradle :app:assembleLiteDebug      # 或 assembleLiteRelease
gradle :app:assembleFullDebug      # 可选，或 assembleFullRelease
```

产物：

- 默认 Lite（Android 4.4+）仅用系统网页组件。产物在 `android/app/build/outputs/apk/lite/{debug,release}/`。
- 可选 Full（Android 5.0+，主 ABI 为 armeabi-v7a）附带 GeckoView。产物在 `android/app/build/outputs/apk/full/{debug,release}/`。同一构建类型的两版共享包名，覆盖安装需签名相同、版本号不降级。当前 release 使用 debug 签名，上架请换自己的 keystore。
- 登录时 Chromium 主版本低于 80 会在 Lite 提示更新，可选“仍然尝试”。Android 4.4 无法单独更新网页组件。手机 Web 后台的设备信息显示音箱的组件版本，更新后如显示旧值请重启音箱应用。

## 3. 安装

```bash
adb install -r android/app/build/outputs/apk/lite/debug/app-lite-universal-debug.apk
```

Android 4.4 设备用 `adb install` 或直接把 APK 拷进设备点击安装（需允许“未知来源”）。

## 4. 首次配置

1. 允许麦克风权限（6.0+ 会弹窗；4.4 安装即授权）。
2. 「设置 → AI 对话服务」完成两步：
   - 第 1 步：默认「豆包网页版（逆向）」，与第 2 步豆包语音共用扫码登录/Cookie；第二选项为「DeepSeek 网页版（逆向）」，可点「DeepSeek 网页版一键登录」用手机号验证码 / 密码 / 扫码自动获取 Token，也可手动把 `localStorage.userToken` 的 value 填进「API Key / 登录 Token」；也可选官方 OpenAI 兼容 API
   - 第 2 步：点「豆包网页登录」用手机号验证码 / 扫码 / 抖音授权登录（遇到二次认证在官方页直接完成），或粘贴 Cookie；也可在高级设置改用系统 TTS / 自定义接口
   - 识别默认豆包输入法 ASR，无需额外配置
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
