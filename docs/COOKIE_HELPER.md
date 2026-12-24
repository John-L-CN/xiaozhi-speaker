# 糖包 Cookie 助手（独立安卓小 App）

## 定位与分工

音箱设备往往是闲置老手机/平板（Android 4.4、Android 7 自带 WebView 55），官方豆包/DeepSeek 登录页需要现代 JS 与二次认证交互，硬塞浏览器内核会让音箱 APK 大几十 MB。

因此：

- **音箱 App（`com.tangbao.speaker`）**：不再内置登录浏览器（移除 GeckoView 与 Full/Lite 分版），只保留：
  - 设置页「粘贴 Cookie」（豆包）与「粘贴 DeepSeek Token」；
  - Web 后台（局域网浏览器访问）里的粘贴 Cookie / 原有网页扫码；
  - 局域网 HTTP 接口接收「糖包 Cookie 助手」推送的凭据。
- **糖包 Cookie 助手（`com.tangbao.cookiehelper`）**：装在你的**现代手机**上（`minSdk 26`），直接用系统 WebView 登录抓凭据，再把凭据填给局域网内的音箱；同时兼作音箱 WebUI 的套壳遥控端。

## 特性一览

1. **豆包 Cookie 抓取与复制**
   - 点「WebView 登录抓取」→ 打开豆包官方登录页（支持手机号、扫码、抖音授权及页面内二次认证）→ 自动从 `CookieManager` 汇总 `doubao.com` Cookie（含 HttpOnly），确认含登录态键后自动返回主界面。
   - 抓取成功后自动清理助手内 WebView 的 Cookie/localStorage，下次换号干净；每次打开登录页前也会清空旧会话残留，防止误拿旧 Token。
   - 「复制 Cookie」一键复制到系统剪贴板，自动发现不生效时可去音箱设置页或后台网页手动粘贴。
   - 支持「从剪贴板粘贴」（自动解析 `Cookie:` 请求头、Copy as cURL 等格式）和点击「当前 Cookie」行手动编辑。
2. **DeepSeek Token 抓取**
   - 「WebView 登录抓 Token」→ 打开 `chat.deepseek.com/sign_in` → 登录后自动读取 `localStorage.userToken`（兼容 `{"value":"..."}` JSON 包装与 `Bearer ` 前缀）。
   - 同样支持复制 Token、剪贴板粘贴、手动输入。
   - 可选开关「推送 Token 时切为 DeepSeek」：推送时把音箱 `llm.provider` 切到 `deepseek_web` 并设置模型 `deepseek-web`。
3. **局域网自动扫描与推送**
   - 打开 App 自动扫一次，也可随时点「扫描局域网音箱」：并发探测本机 Wi-Fi 所在 `/24` 网段（端口默认 `8080`），并用 mDNS（NSD `_http._tcp`）结果辅助补充；每个候选 IP 都用 `GET /api/auth/status` 校验音箱身份（不会把打印机/路由器误判为音箱），需要 MulticastLock 辅助 mDNS 接收。
   - 支持「后台端口与密码」设置（若音箱 Web 后台设了访问密码，作为 `X-Admin-Pin` 请求头携带）和「手动添加音箱 IP」。
   - 发现的每台音箱带独立 iOS 开关（多选推送目标），支持「抓到凭据自动推送」与底部蓝色胶囊「一键推送到选中音箱」。推送结果逐台显示（如 `✅ 豆包：已写入（账号）` 或密码错误提示）。
4. **音箱遥控（套壳 WebUI）**
   - 顶部分段控件切到「音箱遥控」：内置系统 WebView 直接加载所选音箱的 WebUI `http://<ip>:<port>/`，界面随音箱版本天然同步，支持 WebUI 自身的 PIN 登录 Cookie 会话，可用全部网页遥控功能（音量、音乐、闹钟、配置、日志等）。
   - 额外提供「把豆包 Cookie 填进后台保存」按钮：直接把当前豆包 Cookie 注入网页的 `#db-cookie-input` 并触发「保存 Cookie」，即便自动推送失败也能一键手动填进音箱。
5. **UI 风格与体积**
   - 直接复用音箱项目的苹果风组件库 `ui/kit`（`Theme`、`Toolbar`、`SettingsPage`、`SettingsSection`、`SettingsRow`、`IOSSwitch`、`SegmentedControl`、`AppDialog`、`Toast2`），浅色 `#F2F2F7` / `#007AFF`（另有深色模式切换）。
   - 零第三方运行库、无原生 `.so`、无内置浏览器内核、无模型资产，Release APK 约几十 KB 级。

## 构建与产物命名

```bash
cd android
gradle --no-daemon :cookie-helper:testDebugUnitTest :cookie-helper:assembleRelease
```

构建产物：`android/cookie-helper/build/outputs/apk/release/cookie-helper-release.apk`（release 使用 debug 签名方便自装，上架请换正式 keystore）。

按项目发布命名规范，交付/发布前请改名为带版本号的形式，例如：

```
tangbao-cookie-helper-v0.1.0.apk
```

## 音箱侧局域网接口约定

- `GET /api/auth/status`（公开免密，发现探针）：
  返回 `{"ok":true,"device":"tangbao-speaker","product":"糖包音箱","model":"...","authRequired":bool,"authenticated":bool}`。
  助手也兼容旧版只有 `authRequired`/`authenticated` 字段的响应，但旧版音箱没有 `/api/deepseek/token` 接口，请先升级音箱到新版 APK。
- `POST /api/doubao/tts/cookie`（需 PIN 时带 `X-Admin-Pin: <密码>`）：
  Body `{"cookie":"..."}`，复用原有 `DoubaoCookieParser` 清洗与 `doubao_tts_set_cookie` 核心命令，豆包 LLM 与 TTS 共用。
- `POST /api/deepseek/token`（需 PIN 时带 `X-Admin-Pin: <密码>`）：
  Body `{"token":"...","applyProvider":true}`，`applyProvider` 为 true 时同时把 `llm.provider` 设为 `deepseek_web`、`model` 设为 `deepseek-web`、`endpoint` 清空，并通过 `Prefs.patch` 实时推给 Rust 核心。

## 常见排查

- **扫不到音箱**：确认手机和音箱连接同一个 Wi-Fi（部分访客网络/AP 隔离会拦局域网广播和互访）；在助手里用「手动添加音箱 IP」直接填音箱 IP（音箱 Web 后台首页显示局域网地址）；检查音箱 Web 后台是否开启、端口是否改过。
- **推送返回 401 / 密码错误**：在助手「后台端口与密码」里填上音箱的 Web 后台访问密码。
- **手动兜底**：点助手「复制 Cookie」，切到「音箱遥控」页在 WebUI 里粘贴（或直接点「把豆包 Cookie 填进后台保存」），也可以在音箱本机设置页粘贴。
