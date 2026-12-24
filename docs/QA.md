# QA 与验收记录

> 本文件只记录当前版本（糖包音箱 / Tangbao Speaker）的可复现检查项。历史版本记录随旧云端链路一起归档清理。

## 1. 静态零残留检查

在项目根目录执行（`rg` 或 `git grep -n -i` 均可）：

```bash
git grep -n -i -E 'zanjie1999|workdayAlarmClock|AutoGain|XiaozhiAudio|OpusCodec|concentus|LEGACY_PRESETS|thresholdPercent' -- \
  rust/core/src rust/core/tests android/app/src android/app/build.gradle android/app/proguard-rules.pro scripts
git grep -n -i -E 'com\.xiaozhi\.speaker|com_xiaozhi_speaker|xiaozhi_core|libxiaozhi_core|XiaozhiApp|XiaozhiCamera|XiaozhiDeviceAdmin|XzSession|XiaozhiCfg|XiaozhiStatus|XiaozhiHello|XiaozhiUplink|mcp_tools_list|call_tool_for_mcp|self\.camera\.take_photo|self\.audio_speaker|api\.tenclass\.net' -- \
  rust/core/src rust/core/tests android/app/src android/app/build.gradle android/app/proguard-rules.pro scripts
```

验收标准：两条命令在指定范围内命中数为 0（`book.rs` 中外部 ListenBook 服务的 `X-MCP-Token` 请求头除外）。

原生产物检查：

```bash
find android/app/src/main/jniLibs -name '*.so' -print
```

应只剩 `libtangbao_core.so`（各 ABI / universal）、`libsherpa-onnx-jni.so` 与 x86 的 `libonnxruntime.so`；不得出现 `libxiaozhi_core.so`。

## 2. Rust 单测

```bash
cd rust/core
cargo test
```

当前基准：库单测 277 项通过、0 项忽略；`engine_flow` 4 项通过；`live_doubao` 1 项需真实凭据的网络测试忽略。其中动态增益新增 7 项（底噪不抬升、远场轻提升、近场峰值保护、冻结不漂移、静音平滑回落、保留底噪清增益、软限幅单调有界）。

## 3. Android 单测

```bash
cd android
gradle --no-daemon :app:testDebugUnitTest :cookie-helper:testDebugUnitTest
```

覆盖配置脱敏与清洗（`camera.allowPhoto`）、唤醒词三档映射与自定义音素、Web 服务鉴权、日志导出、闹钟规则、播放器模式、脚本引擎等 JVM 用例。若 Web 服务测试因本机端口占用报 `BindException`，请先释放端口或重跑。

## 4. Rust Android 交叉编译

```bash
bash scripts/build-rust.sh
```

产物：`android/app/src/main/jniLibs/{armeabi-v7a,arm64-v8a,x86,x86_64}/libtangbao_core.so`。

## 5. 全量 APK 与 R8 检查

```bash
bash scripts/verify.sh
```

脚本依次执行：Rust 单测 → 四 ABI release 交叉编译 → Gradle 单测与 Debug/Release 构建 → 多架构 Release APK 产物检查 → `dexdump` 确认 `Lcom/tangbao/speaker/core/CoreBridge;` 与 `Lcom/k2fsa/sherpa/onnx/KeywordSpotter;` 未被混淆。

## 6. 真机手工检查项

自动化测试无法替代以下真机行为，发布前需人工确认：

- 首次授权麦克风 / 相机 / 通知权限后，前台服务与 KWS 能正常启动；
- 远场唤醒 → 豆包 ASR → 直连 LLM → 豆包 TTS 的端到端播报；
- 播报期间实时打断 / 唤醒词打断与回声门降级提示；
- 打开「允许 AI 拍照」后 `camera_describe` 拍照与多模态描述；
- 断网时本地唤醒词模板、闹钟与相册仍可用；
- 自动更新从当前 GitHub 仓库（`UpdatePolicy.REPO` 暂保留 `John-L-CN/xiaozhi-speaker`）检查 Release 与覆盖安装。
