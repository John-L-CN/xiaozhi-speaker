# 登录凭据抓取落地状态（2026-12-25 更新）

> 实验分支：`experiment/doubao-llm-tts-shared-cookie`

## 当前方案：音箱只保留粘贴，抓取交给手机「糖包遥控器」

老音箱设备（Android 4.4 / Android 7 系统 WebView 55）内置官方网页登录一直受浏览器内核限制：系统 WebView 太旧打不开页面、DeepSeek 短信接口有验证码风控、豆包 2046 需要可交互的官方验证页；而为老设备打包 GeckoView 会让音箱包体增大数十 MB 以上，还无法覆盖 Android 4.4。

现已改为**职责分离**架构：

- **音箱本体（`:app`）**：
  - 移除 GeckoView 依赖、`full` flavor 与 `src/full/` 资源扩展、Maven `maven.mozilla.org` 仓库。
  - 移除内置网页登录页（`DoubaoLoginActivity`、`DeepSeekLoginActivity`、登录引擎抽象、Gecko 桥接）以及 App 内原生扫码弹窗与 DeepSeek 短信登录弹窗；只保留「粘贴 Cookie」「粘贴 DeepSeek Token」和接收局域网推送。
  - APK 统一为单一精简构建，不再分 Lite / Full；OTA 忽略历史 `-full` 资产，旧 Full 安装可平滑升级。
  - 局域网接口支持遥控器/手机发现与写入：
    - 公开接口 `GET /api/auth/status` 增加 `"device":"tangbao-speaker"`、`"product":"糖包音箱"`、`"model"`，NDS 广播附带 TXT `product=tangbao-speaker`；
    - 豆包沿用 `POST /api/doubao/tts/cookie`（`X-Admin-Pin` 支持带密码推送）；
    - 新增 `POST /api/deepseek/token`（`{"token":"...","applyProvider":true}`），通过 `Prefs.patch` 落盘并实时下发 Rust 核心。
- **手机「糖包遥控器」（`:remote`，包名 `com.tangbao.remote`，桌面名「糖包遥控器」）**：
  - 定位升级为完整智能音箱随身遥控端，凭据抓取收纳为子工具（详见 [`REMOTE.md`](REMOTE.md)）。
  - 四大苹果风原生标签页：遥控（状态大卡、服务/静音开关、音量滑块、播放控制）、对话（文字直传 + 微信式按住说话松开发送上滑取消 + 实时字幕气泡）、音乐（搜歌/搜歌单/直接点唱）、设置（绑定换台、原生同步音箱设置、Cookie 工具、全屏网页后台、深浅色切换留在当前页）。
  - 零第三方运行库、不打包浏览器内核，`minSdk 26`；UI 直接复用音箱 `ui/kit`。
  - 音箱侧配套新增 `POST /api/voice/audio`（16kHz PCM16 原始字节或 base64 JSON）与 Rust 异步命令 `remote_voice_pcm`（复用唤醒词同一条 `utterance` ASR→技能/LLM→TTS 链路）。

## 真机验证（2026-12-25）

- 测试手机：`TYH211U`（`192.168.1.37`，Android 10，无线 ADB `192.168.1.37:5555` 连接测试，拔 USB 正常）。
- 音箱测试机：`LGT31`（`192.168.1.5`，Android 7.0，armeabi-v7a，USB ADB + 无线 ADB 均已恢复在线）。已安装包含新 `.so` 与 `/api/voice/audio` 的音箱包，并自动被手机「遥控器」扫描发现与绑定（显示 `LGT31 · 192.168.1.5:8080`）。
- 端到端实测：
  - **文字对话**：手机输入 `hello` 发送 → 音箱 `state=thinking` → 豆包回复「你好呀，有什么我可以帮你的吗？」并进入追问聆听，手机聊天气泡同步显示 `hello` 与回复。
  - **按住说话 / 上滑取消**：按住 2.3 秒松手 → 手机显示「语音已发给音箱（2300ms）」，音箱日志确认收到 `73600` 字节 PCM 并送入豆包 ASR（安静环境正常返回「没有识别到语音」，全链路无异常）；按住上滑按钮变「松开 取消发送」且松手丢弃录音、音箱无推送。
  - **凭据推送**：手机助手推送豆包 Cookie 与 DeepSeek Token 到 LGT31，`doubao_tts_status` 与 `Prefs` 即时生效（测试后已恢复音箱原 Cookie `****6c97` 与配置）。
  - **主题切换**：切深色/浅色后停留在原「设置」标签页不跳回首页；原生 AI 设置页加载音箱实时 provider 与 model 正常。
- JVM 单测：音箱与遥控器共 110+ 用例（含新增 `LanSpeakerApiTest` 验证音乐 track 原样回传、`sendVoicePcm` 二进制上传、文字模拟与 401 异常）全部通过；Rust 宿主单测 293 项全过，四 ABI `cargo ndk --release` 交叉编译成功。

## 历史记录（已被上述方案取代的实验）

- PR #136～#147 期间曾尝试：Custom Tabs（撤销）、统一 WebView / GeckoView 登录引擎、豆包扫码 2046 跟随 redirect、DeepSeek 原生验证码 PoW（`DeepSeekHashV1`，实测发送短信接口返回 `RECAPTCHA_VERIFY_FAILED`）、GeckoView 内置 WebExtension 抓 Cookie/Token（Full v7 页面可渲染，未完成端到端登录闭环）、TBS X5 调研（未接入）。
- 这些实验中的音箱端 GeckoView / 登录页 / 登录 UI 代码已在本分支清理删除，不再维护；Web 后台（浏览器访问）保留原有扫码与电脑脚本抓取作为可选辅助。
