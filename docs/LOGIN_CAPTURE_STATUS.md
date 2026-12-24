# 登录凭据抓取落地状态（2026-12-25 更新）

> 实验分支：`experiment/doubao-llm-tts-shared-cookie`

## 当前方案：音箱只保留粘贴，抓取交给手机「糖包 Cookie 助手」

老音箱设备（Android 4.4 / Android 7 系统 WebView 55）内置官方网页登录一直受浏览器内核限制：系统 WebView 太旧打不开页面、DeepSeek 短信接口有验证码风控、豆包 2046 需要可交互的官方验证页；而为老设备打包 GeckoView 会让音箱包体增大数十 MB 以上，还无法覆盖 Android 4.4。

现已改为**职责分离**架构：

- **音箱本体（`:app`）**：
  - 移除 GeckoView 依赖、`full` flavor 与 `src/full/` 资源扩展、Maven `maven.mozilla.org` 仓库。
  - 移除内置网页登录页（`DoubaoLoginActivity`、`DeepSeekLoginActivity`、登录引擎抽象、Gecko 桥接）以及 App 内原生扫码弹窗与 DeepSeek 短信登录弹窗；只保留「粘贴 Cookie」「粘贴 DeepSeek Token」和接收局域网推送。
  - APK 统一为单一精简构建，不再分 Lite / Full；OTA 忽略历史 `-full` 资产，旧 Full 安装可平滑升级。
  - 局域网接口支持助手发现与写入：
    - 公开接口 `GET /api/auth/status` 增加 `"device":"tangbao-speaker"`、`"product":"糖包音箱"`、`"model"`，NDS 广播附带 TXT `product=tangbao-speaker`；
    - 豆包沿用 `POST /api/doubao/tts/cookie`（`X-Admin-Pin` 支持带密码推送）；
    - 新增 `POST /api/deepseek/token`（`{"token":"...","applyProvider":true}`），通过 `Prefs.patch` 落盘并实时下发 Rust 核心。
- **手机「糖包 Cookie 助手」（`:cookie-helper`）**：
  - 独立小 APK（几十 KB 级），`minSdk 26`，零第三方运行库，直接用现代手机自带系统 WebView 抓取豆包 Cookie 与 DeepSeek `localStorage.userToken`。
  - 支持局域网并发 `/24` 子网扫描 + NSD 辅助发现 + 手动 IP 添加，支持自动/一键推送、PIN 后台密码推送；遇到自动发现不生效，可「复制 Cookie」手动粘贴。
  - 内置「音箱遥控」页（苹果风套壳 WebView 加载音箱 WebUI `http://ip:port/`），还可把当前豆包 Cookie 一键填入 WebUI 保存。
  - UI 直接复用音箱项目的 `ui/kit` 苹果风组件库（Theme / SettingsPage / SettingsSection / SettingsRow / IOSSwitch / SegmentedControl / AppDialog / Toast2）。

## 真机验证（2026-12-25）

- 测试手机：`TYH211U`（`192.168.1.37`，Android 10，系统 WebView Chromium 80；已通过无线 ADB `192.168.1.37:5555` 连接与测试，拔 USB 不受影响）。
- 音箱测试机：`LGT31`（`192.168.1.5`，Android 7.0，armeabi-v7a）。新版音箱 APK 已通过 `adb install -r` 安装成功（`Success`），但随后该机 Wi-Fi adbd 挂起（TCP 5555 接受连接后无 ADB 握手响应），应用重装后被系统停止未自动拉起；需在音箱本机点一下应用图标或重启设备恢复（助手端也已用局域网模拟音箱完整验证自动发现、401 密码提示、PIN 正确推送与 WebUI 注入保存链路）。
- Cookie 助手 JVM 单测：`CredentialParserTest`、`NetScanPlanTest`、`LanClientTest`（含 PIN 头、401 响应与两类凭据推送）全部通过；音箱侧 `:app:testDebugUnitTest` 全量通过。

## 历史记录（已被上述方案取代的实验）

- PR #136～#147 期间曾尝试：Custom Tabs（撤销）、统一 WebView / GeckoView 登录引擎、豆包扫码 2046 跟随 redirect、DeepSeek 原生验证码 PoW（`DeepSeekHashV1`，实测发送短信接口返回 `RECAPTCHA_VERIFY_FAILED`）、GeckoView 内置 WebExtension 抓 Cookie/Token（Full v7 页面可渲染，未完成端到端登录闭环）、TBS X5 调研（未接入）。
- 这些实验中的音箱端 GeckoView / 登录页 / 登录 UI 代码已在本分支清理删除，不再维护；Web 后台（浏览器访问）保留原有扫码与电脑脚本抓取作为可选辅助。
