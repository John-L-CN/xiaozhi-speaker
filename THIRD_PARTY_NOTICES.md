# 第三方开源组件与许可声明

糖包音箱（Tangbao Speaker）在运行或构建时使用下列第三方开源组件与模型。各组件版权归原项目作者所有，并按其自身许可证发布；本项目不改变、不取代其许可证。

| 组件 | 来源 | 本项目用途 | 许可证 | 版权/署名 |
|---|---|---|---|---|
| sherpa-onnx | <https://github.com/k2-fsa/sherpa-onnx> | Android 端离线 KWS / ASR Java 绑定（`com.k2fsa.sherpa.onnx`）、预编译 `libsherpa-onnx-jni.so` 与内置 KWS 权重模型 | Apache-2.0 | © k2-fsa / sherpa-onnx contributors |
| ONNX Runtime | <https://github.com/microsoft/onnxruntime> | `libonnxruntime.so` 推理运行时（API 19 的 x86 兼容包） | MIT | © Microsoft Corporation |
| QuickJS Wrapper | <https://github.com/HarlonWang/quickjs-wrapper> | `wrapper-android-2.0.0.aar`、`wrapper-java-2.0.0.jar`，运行洛雪自定义音源 JS 脚本 | Apache-2.0 | © Harlon Wang |
| QuickJS 引擎 | <https://github.com/bellard/quickjs> | 由 QuickJS Wrapper 内置的 JavaScript 引擎 | MIT | © Fabrice Bellard、Charlie Gordon 及 QuickJS 贡献者 |
| pinyin4j | <https://github.com/belerweb/pinyin4j>（Maven `com.belerweb:pinyin4j:2.5.1`） | 中文自定义唤醒词转带调拼音音素 | GPL-2.0 | © pinyin4j contributors |
| holiday-cn | <https://github.com/NateScarlet/holiday-cn> | 中国法定节假日与调休 JSON 数据，用于闹钟规则 | CC0-1.0 | © NateScarlet |
| GeckoView | <https://github.com/mozilla/geckoview>（Maven `org.mozilla.geckoview:geckoview-armeabi-v7a:119.0.20231108221453`，含 `geckoview-exoplayer2`、`omni.ja`、`libxul.so`） | 老设备（armeabi-v7a 且系统 WebView 过旧）登录页内置浏览器内核（`ui/settings/GeckoLoginPage.java`、`assets/geckologin/` 内置扩展） | MPL-2.0 | © Mozilla Foundation 及 GeckoView 贡献者 |

## 核实说明

- `wrapper-android-2.0.0.aar` 与 `wrapper-java-2.0.0.jar` 的 `META-INF` 中没有附带独立 `LICENSE`/`NOTICE` 文件（仅 Android AAR 构建元数据与 `MANIFEST.MF`）；包内类名为 `com.whl.quickjs.wrapper.*`。对应上游项目 `HarlonWang/quickjs-wrapper` 的构建元数据声明许可证为 **Apache-2.0**，其内嵌 QuickJS 引擎本身为 **MIT**。因此按这两层如实标注。
- `pinyin4j` 以 **GPL-2.0** 分发。若对外分发包含该库的安装包，请按 GPL-2.0 的要求保留版权与许可证声明，并提供对应源代码或有效的源码获取方式。
- 内置的 KWS 模型文件由 `scripts/fetch-models.sh` 从 sherpa-onnx 公开模型发布渠道下载，随 sherpa-onnx 生态按 Apache-2.0 使用；具体模型卡如另有声明，以模型发布页为准。

## Rust Crate

`rust/core/Cargo.toml` 直接依赖（完整传递依赖及版本见 `rust/core/Cargo.lock`，各 crate 的许可证随其发布包提供）：

| Crate | 用途 | 许可证 |
|---|---|---|
| `base64` 0.22 | JNI 图片与二进制编码 | MIT OR Apache-2.0 |
| `jni` 0.21 | Rust ↔ Android JNI 桥接 | MIT OR Apache-2.0 |
| `serde` 1 / `serde_json` 1 | 配置与协议 JSON 序列化 | MIT OR Apache-2.0 |
| `ureq` 2.10 | HTTP 客户端（TLS 走 rustls） | MIT OR Apache-2.0 |
| `tungstenite` 0.24 | WebSocket 客户端（豆包 ASR 流式服务） | MIT OR Apache-2.0 |
| `symphonia` 0.5 | 本地音频解码（AAC / MP3 / MP4） | MPL-2.0 |

传递依赖中还包括 `ring`、`rustls`、`webpki-roots`、`flate2`、`url` 等，它们分别按其 MIT / Apache-2.0 / ISC / BSD 等许可证发布，版权归各自作者所有。

## 许可证文本

- MIT：<https://opensource.org/license/mit>
- Apache-2.0：<https://www.apache.org/licenses/LICENSE-2.0>
- GPL-2.0：<https://www.gnu.org/licenses/old-licenses/gpl-2.0.html>
- MPL-2.0：<https://www.mozilla.org/MPL/2.0/>
- CC0-1.0：<https://creativecommons.org/publicdomain/zero/1.0/>

如认为本清单存在遗漏或标注不准确，请通过项目仓库 issue 指出，我们会核实并更正。
