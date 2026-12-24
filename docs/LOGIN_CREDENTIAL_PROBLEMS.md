# App 内逆向获取豆包 / DeepSeek 登录态：遇到的问题与已尝试方案

> **2026-12-25 后续结论（本文保留为历史问题记录）**：音箱本体已移除 GeckoView / Full 分版与内置登录页（WebView 登录、原生扫码与短信弹窗），只保留粘贴 Cookie/Token；官方页登录与抓取改由现代手机上的独立小 App「糖包 Cookie 助手」完成并局域网推送，另配套壳 WebUI 遥控端。最新状态见 [`LOGIN_CAPTURE_STATUS.md`](LOGIN_CAPTURE_STATUS.md) 与 [`COOKIE_HELPER.md`](COOKIE_HELPER.md)。

> 记录时间：2026-12-24　　实验分支：`experiment/doubao-llm-tts-shared-cookie`（当前 HEAD：`4ce1fc1`）
>
> 目的：把「App 内拿到豆包 Cookie / DeepSeek Token」这件事上踩过的坑、试过的方案和还没解决的问题集中写清楚，方便外部同学一起出主意。
>
> 本文不含任何真实 Cookie、Token、账号或设备序列号；文中提到的失败码、接口路径均来自公开协议或本地脱敏日志。

---

## 1. 背景与目标

糖包音箱（Android App，`applicationId=com.tangbao.speaker`，`minSdk=19`，`targetSdk=34`）把大模型对话和 TTS 都改成**端侧直连网页版**，不再走云端中转：

- **豆包**：`doubao_web`（默认 provider）
  - 网页 LLM：`POST https://www.doubao.com/chat/completion`（`rust/core/src/net/doubao_llm.rs`）
  - 豆包 TTS：`wss://ws-samantha.doubao.com/samantha/audio/tts`（`rust/core/src/net/doubao_tts.rs`）
  - 两者**共用一份 Cookie**，存于 `{filesDir}/doubao_credentials.json`（0600，不写进 config_json / 日志）
- **DeepSeek**：`deepseek_web`（第二选项）
  - 登录态是浏览器 `localStorage.userToken`（不是 Cookie），作为 `Authorization: Bearer` 发给内部 API；Token 存于 `config_json.llm.apiKey`
  - 请求有 PoW（`x-ds-pow-response`，`DeepSeekHashV1`）已实现（`rust/core/src/net/deepseek_web.rs`）
- **其它**：OpenAI 兼容官方 API（官方 key）继续保留。

**需求前提**（决定方案取舍）：

1. **普通用户零门槛**：在音箱/手机 App 里点几下就能登录，不能要求用户开开发者工具、复制 Cookie、装脚本；
2. **设备跨度大**：从 Android 4.4（API 19）到 Android 14 都有，很多老机系统 WebView 很旧；
3. **弱网 / 国内网络可用**，包体越小越好；
4. **不自己实现短信 / 验证码 / 风控接口**：尽量直接复用官方登录页面或官方登录流程；
5. 登录凭据只落本机应用私有目录，对 Web 后台只暴露脱敏摘要（如 `sessionid=****n123（共 N 项）`）。

---

## 2. 豆包 Cookie 的三条获取路径（现状）

| 路径 | 入口 | 需要什么 | 状态 |
|---|---|---|---|
| A. 内置浏览器打开官方登录页（WebView） | 设置 → AI 对话服务 → 豆包网页登录 | 系统 WebView ≥ Chromium 80 | 新设备可用；老设备打不开 |
| B. 内置浏览器打开官方登录页（GeckoView 119） | 同上，自动根据 WebView 版本切换 | armeabi-v7a + Android 5.0+ + 包体 +60MB | 老设备（Android 7 / WebView 55）实测能渲染出页面，**真实登录后自动保存尚未端到端验证** |
| C. 不经过 App 浏览器，外部/后台获取后粘贴 | Web 后台 / 设置页粘贴 Cookie、Copy as cURL、PowerShell CDP 抓取脚本 | 需要电脑浏览器 / 开发者工具 / 跑脚本 | 功能可用（已验证），但门槛高、手机端不可用 |
| D. 纯 HTTP 扫码登录（App 扫码对话框 / Web 后台「手机扫码登录」） | Rust `doubao_tts::qr_start/qr_poll` | 手机豆包/抖音 App 扫码 | 能出码、能到 scanned；**确认阶段部分账号触发 2046 二次认证 → 失败** |

### 2.1 官方登录页流程（A/B）的实现

- 内置浏览器加载 `https://www.doubao.com/login`（手机号验证码 / 扫码 / 抖音授权 / 二次认证都在官方页面里完成）；
- 登录后从浏览器读取 **`.doubao.com` 下所有 Cookie（含 HttpOnly）**，筛出含 `sessionid / sessionid_ss / sid_tt / sid_guard / uid_tt / uid_tt_ss` 的登录态；
- 拼成 `k=v; k2=v2` 字符串，调 `doubao_tts_set_cookie`（Rust `set_cookie_raw` 做清洗校验）落盘；
- 保存成功后清空浏览器 Cookie / localStorage，下次打开是干净登录页，也能换账号。
- WebView 路径用 `android.webkit.CookieManager`；GeckoView 路径用内置 WebExtension（`assets/geckologin/`）：
  - `background.js` 每 1.5s `browser.cookies.getAll({domain:"doubao.com"})`，检测到登录态键且内容变化就 `runtime.sendNativeMessage("dshLogin", JSON)`；
  - `deepseek.js` 是 `chat.deepseek.com` 的 content script，读并解析 `localStorage.userToken`，经 `runtime.sendMessage` 交给 background，再由 background `sendNativeMessage` 回 App；
  - Java 侧 `WebExtension.MessageDelegate.onMessage` → `DoubaoLoginActivity.onGeckoMessage` / `DeepSeekLoginActivity.onGeckoMessage` → 复用原有保存逻辑。

### 2.2 纯 HTTP 扫码流程（D）的实现与已知差异

Rust 侧（`rust/core/src/net/doubao_tts.rs`）：

1. `POST https://www.doubao.com/ttwid/register/` 取 `ttwid`（缓存 6h）；
2. `GET /passport/web/get_qrcode/` 带 `passport_jssdk_version=4.1.5-beta.0`、`is_from_ttaccountsdk=1`、`aid=497858`、`next=https://www.doubao.com` 等参数，得到 `token` + `qrcode`（base64 PNG）+ `expire_time`；响应 `Set-Cookie` 里拿到 `passport_csrf_token`；
3. 轮询 `GET /passport/web/check_qrconnect/` 带 `token`、csrf 头 `X-Tt-Passport-Csrf-Token`、`Cookie`（ttwid + 会话 cookie）；
4. 状态 `new → scanned → confirm/confirmed`；确认后吸收 `Set-Cookie`，把 `redirect_url` 的 query 参数并入 Cookie jar 后落盘；
5. `error_code == 2046` 时直接失败提示「豆包触发账号安全二次认证（2046），请改用设置页「豆包网页登录」…」。

公开参考实现（如 `doubao2api/qr_login.py`，仅作协议对照，未复制代码）与我们当前实现的差异：

- 它先 `GET https://www.doubao.com/` 取基础 Cookie（`ttwid` 等）与 `passport_csrf_token`（缺失时调 `/passport/safe/csrf_token/?aid=497858`）；
- 它的 `get_qrcode` 只带 `aid` + `next`，同样从 `Set-Cookie` 拿 csrf；
- **确认后它用 client `follow_redirects=True` 跟跳 `redirect_url`，逐跳收集 `Set-Cookie` 来拿 `sessionid` 族**；
- 我们目前只从 `redirect_url` 的 query 参数吸收 Cookie、没跟跳。

> 本地 2026-12-24 在 PC 上复现：我们的扫码起点能拿到 `token` + 二维码 + `passport_csrf_token`，`check_qrconnect` 返回 `status=new, error_code=0`；`GET /passport/safe/csrf_token/` 那次参考流程在 Python 里远端断开（未深究）。**未完成一次真实扫码确认**，所以 2046 是否与 CSRF/跟跳缺失有关，尚未验证。

---

## 3. 遇到的问题（按优先级）

### 问题 1（最主要的拦路虎）：老设备系统 WebView 过旧，官方登录页只在骨架就停住

- 现象：老设备（LGT31，Android 7.0，armeabi-v7a）系统 WebView 版本 **55.0.2883.91（Chromium 55）**，打开内置「豆包网页登录」：
  - 页面能露出豆包侧栏/骨架（HTML+CSS 加载成功），但正文与登录按钮一直没有，或只有一片空白；
  - 同机**系统自带 Chrome 78** 打开 `www.doubao.com` 能正常渲染出完整页面和右上角「登录」；
  - 结论：官方页面的前端依赖较新的 JS/CSS（可选链、空值合并等，需 Chromium ≥ 80），旧 WebView 脚本解析失败。
- 影响：任何 `system WebView < 80` 的设备（2016–2019 年大量机型；Android 4.4 自带 WebView 只有 Chromium 30/33）都无法走 A 路径。
- 已尝试的解决：
  - **GeckoView 119 内置**（已合入 PR #130）：`org.mozilla.geckoview:geckoview-armeabi-v7a:119.0.20231108221453`（MPL-2.0，Mozilla Maven）。只在「Android 5.0+ 且主 ABI 为 armeabi-v7a 且系统 WebView < 80」时启用，用 `GeckoSession` + `GeckoSessionSettings`（移动 UA 覆盖为 Chrome/119）渲染 `www.doubao.com/login`。
    - 实测（LGT31 Android 7）：**能渲染完整豆包页面，右上角「登录」按钮可见**（应用内截图确认）；首次打开需 Gecko 内核初始化，约数秒（已加「正在启动内置 GeckoView 内核…」提示）。
    - 代价：armeabi-v7a Debug APK 28MB → **96MB**（`libxul.so` 94MB 未压缩 + `omni.ja` 11.7MB）；arm64 包 30MB → 48MB；universal 65MB → 128MB；首次启动慢、内存占用明显增大（加了 `largeHeap`）。
    - 限制：GeckoView 要求 **API 21+**，**Android 4.4 用不了**；扩展读 Cookie/Token 的真实登录链路尚未端到端验证。
  - **Android 4.4 兼容防护**（PR #131）：新增纯 Java 的 `GeckoLoginBridge`（`useGecko` / `Listener` / `ReadyCallback`，反射调用 Gecko 实现），登录 Activity 不再引用任何 Gecko 类型（`javap` 验证 0 引用），4.4 上 `useGecko` 恒 false，不加载 Gecko 类，**可安装且不会因 Dalvik 校验 Gecko 类崩溃**；但登录页会退回系统 WebView（Chromium 30/33）→ 仍无法登录。
  - **升级系统 WebView**：需用户手动找 APK；`com.google.android.webview` 系统签名必须匹配（部分厂商 ROM 是厂商私钥签名，装不上）；Android 7 最高只能到 Chromium 119。普通用户门槛太高。
  - **系统 Chrome Custom Tab**：能显示页面，但 Chrome 的 Cookie 属于 Chrome 自己，App 读不到；无法拿回登录态。
  - **TBS X5（腾讯浏览服务）**：`com.tencent.tbs:tbssdk`（Maven Central，Tencent Binary License），官方称支持 Android 4.0～12/14、armeabi/armeabi-v7a/arm64-v8a，X5 5.9+ 是 Chromium M89 内核（支持现代语法），SDK 很小，内核约 30–40MB 首次运行时从腾讯 CDN 下载/热更新；API 与系统 WebView 基本一致（`CookieManager`、`evaluateJavascript`）。**未接入**；顾虑：首次需联网等下载（受腾讯 CDN/网络影响）、闭源。
  - 其它想法（未验证）：按 Android 版本拆 APK（4.4–5.x 用 TBS 小包，6+ 用 GeckoView 或系统 WebView）；或把仅 4.4 可用的老版本 WebView 换掉（如打包新版 Chromium WebView 作为独立进程 + LocalSocket 渲染？工程量大）。

### 问题 2：纯 HTTP 扫码登录遇到 2046 二次认证，无法闭环

- 现象：扫码确认后 `check_qrconnect` 可能返回 `error_code=2046`（`account_flow=verify`，描述「为保证账号安全，暂不支持此操作」），单纯 HTTP 无法继续。
- 我们了解到的信息（主要来自**汽水音乐**（同一套字节 passport 体系）的公开逆向报告与开源实现，非豆包实测）：
  - 2046 响应 `data` 大致是 `{error_code:2046, verify_url:"…", biz_params:"…"}`；
  - `verify_url` 指向官方验证组件页面（内部走 `verify.zijieapi.com`），需要**在真实浏览器里渲染、由用户完成滑块 / 手机确认**；
  - 组件内的 XHR 需要**经本机桥接代发**（带该二维码会话的 Cookie + `a_bogus` 等签名；`security_host.html` 拦截 XHR → `POST /verify/request` 回桥）；
  - 验证完成后回传结果（`{"status":true}`），再带原决策的 `biz_params` **重发 `check_qrconnect`（`is_resend=true`）**；确认成功后还要响应 `redirect_url` 取登录态。
  - 会话需要隔离设备身份/上下文，否则容易触发 `error_code=7` 限流。
- 未确认的问题：
  - 豆包（aid=497858）的 2046 响应字段是否与汽水一致？`verify_url` 长什么样？需不需要 `a_bogus`/`msToken`？
  - 纯 HTTP 流程的 csrf 获取方式、redirect 跟跳是否影响成功/触发 2046？
  - 不做验证组件桥，直接把 `verify_url` 丢到用户手机浏览器/系统 Chrome 打开，完成验证后能否让原 QR 会话的 `check_qrconnect` 通过？（跨会话/跨 Cookie jar 验证结果大概率不绑定；无把握。）
  - 能否在**设备内自建一个本地 HTTP 桥页面**（Web admin 或本地端口），让手机/电脑浏览器打开一个桥接页，页面加载官方验证组件、XHR 经桥回放？旧设备 WebView 跑不了组件，但用户手机/电脑浏览器是现代浏览器；关键是验证组件里的 JS 签名（`bdms`/`a_bogus`）能否在非目标域页面执行，以及验证结果怎么与 QR 会话的 Cookie 绑定。
- 相关约束：我们不能/不想自研短信验证码或绕过风控接口，希望走官方验证组件。

### 问题 3：DeepSeek Token 的获取（localStorage，不是 Cookie）

- 现状：`chat.deepseek.com` 的登录态在 `localStorage.userToken`（形如 `{"value":"…","__version":"0"}` 或裸字符串 / Bearer 前缀），App 后端把它当 `Authorization: Bearer` 使用；请求还要算 PoW（已实现）。
- 获取路径：
  - 内置官方登录页 + `evaluateJavascript` 读 `localStorage.userToken`（WebView 路径）；GeckoView 路径改为 content script 读 + `runtime.sendMessage` 转发；
  - 手工：浏览器控制台 `copy(localStorage.userToken)` 粘贴；
  - 官方 API 作为备用。
- 问题：同样受 WebView 过旧影响；`localStorage` 是每域私有的，外部网页/后台读不到；DeepSeek 是否有其它可用的登录态载体/接口未知；GeckoView 扩展路径尚未用真实登录验证。

### 问题 4：手机访问 Web 后台时，无法“零门槛抓取 Cookie”

- Web 后台（`http://<设备IP>:8080`，由 App 自带的 `WebAdminServer`）是很多用户配置设备的入口，**大量用户是用手机浏览器访问的**。
- 已尝试/已实现：
  - **粘贴 Cookie / Copy as cURL**：后端 `DoubaoCookieParser` 能解析纯 Cookie、`Cookie:` 请求头、Chrome/Edge 的 Copy as cURL（bash `\` 续行与 cmd `^` 续行）、`curl -b/--cookie`、Copy as fetch。实测通过（用 cURL 文本调 `/api/doubao/tts/cookie` 成功写入，`accountHint` 正常）。
  - **电脑一键抓取脚本**：`/capture-doubao-cookie.ps1`（APK 资产 `assets/web/capture-doubao-cookie.ps1`）在 Windows 上用 Chrome/Edge 独立临时 profile + `--remote-debugging-port` 打开登录页，经 CDP `Network.getAllCookies` 读取（含 HttpOnly）后 `POST /api/doubao/tts/cookie`（可带 Web 密码 `X-Admin-Pin`）。本地 mock 与直连设备（经 adb forward）都端到端通过。**但这需要一台 Windows 电脑 + Chrome/Edge**，对只用手机的用户不成立。
- 为什么不直接在 Web 页面里用 JS 抓：
  - `document.cookie` 拿不到 HttpOnly 的 `sessionid` 族；
  - 同源策略禁止 `http://设备IP:8080` 的页面读 `https://www.doubao.com` 的 Cookie / localStorage；
  - 书签脚本、隐藏 iframe、fetch 均因同源与 HttpOnly 失效；
  - 浏览器扩展能读（`chrome.cookies`），但让普通用户装扩展/开启开发者模式同样门槛高，手机浏览器大多不支持扩展。
- 其它想法（没做/没想清楚）：
  - 设备端做「反向代理」把豆包页面重写到 Web 后台同源下（需处理绝对 URL、CDN、CSP、WebSocket、HTTP/2、签名脚本，极复杂且易碎）；
  - 设备端 MITM 代理 + 自签证书（让手机浏览器装 CA）——门槛更高；
  - 手机浏览器「分享链接」/系统级自动化——拿不到 HttpOnly Cookie；
  - 官方是否提供类似「设备码 / OAuth 设备授权」的合法登录方式（让用户在官方 App/网页授权后把会话给设备）——目前没找到；
  - 豆包/DeepSeek 是否有官方开放平台/API key 的更低成本获取路径（可以作为产品级替代，但不属于“逆向网页版”）。

### 问题 5：登录态判断依赖核心/凭据文件的时机问题（已解决，但值得记录）

- 首页 `HomeActivity.onCreate()` 早于 `SpeakerService` 初始化 Rust 核心，此时调用 `doubao_tts_status` 返回 `core not inited`，被误判「未配置」→ 每次打开 App 都弹「先配置 AI 对话服务」，已配置过也一样。
- 解决（PR #128）：`data/LlmConfig.java` 直接读 `filesDir/doubao_credentials.json`（兼容旧名 `doubao_tts_credentials.json`，Cookie 非空即视为已登录），与 Rust `load_creds` 同口径；首页配置变更回调里补 `updateOverlays()`；设置页复用同一判断。

### 问题 6：网页 Cookie 与接口请求身份不一致 → 风控（`710022004` 等）

- `docs/WEB_LLM.md` 记录：豆包网页 LLM 的 `710022004` 除了账号滑块，也常由「网页 Cookie + 过期/桌面端身份伪装不匹配」触发；目前实现已对齐桌面客户端 UA/Referer/sec-ch-ua/aid/version/`device_id`/`web_id`/`fp` 等参数（对齐参考来自 2026-12 的公开项目）。
- 相关问题：**纯 HTTP 取得的 Cookie** 与 **浏览器里登录得到的 Cookie** 在 `msToken` / `a_bogus` / `device_id` 等指纹字段上可能不一致；`qr_start` 流程的 device 身份与调用 `/chat/completion` 时的身份要尽量一致。若触发了 710022004，需要回网页端做一次人工验证或重新登录。
- 目前 Cookie 抓取（WebView / GeckoView / cURL / 扫码）都尽量保留 `.doubao.com` 全部 Cookie（含 `ttwid` 等），但签名（`a_bogus`）是否需要、由谁生成，仍未完全确定。

### 问题 7：其它杂项

- **GeckoView 首次加载慢**：老设备上 Gecko 初始化 + 页面加载需数秒，用户以为卡住（「好了出现了，原来只是卡住了」）；已加启动提示。
- **Web 后台 `/api/doubao/tts/cookie` 浏览器侧兼容**：不同浏览器「Copy as cURL」格式不同（bash/cmd/PowerShell），解析器只覆盖了常见格式；未验证 Safari / Firefox 的格式。
- **测试环境**：老设备通过 USB 连接后偶尔掉线；ADB 连接不稳定会给端到端验证带来干扰。
- **Android 4.4**：装得上（minSdk=19，Gecko 类已隔离），但登录页仍跑系统 WebView 30/33，不可用（详见 3.1）。

---

## 4. 已落地改动索引（方便对照代码）

| 提交 / PR | 内容 |
|---|---|
| `d1c28fc` | 默认 LLM 改为逆向豆包网页版，第二选项逆向 DeepSeek 网页版 |
| `d8c3f3b` | DeepSeek 网页版站内登录并自动获取 Token |
| `50b7ed1` | 豆包官方网页版登录并自动获取 Cookie（WebView + `doubao_tts_set_cookie`） |
| `78a7d9e` (#127) | 修复 DeepSeek 回复截断；逆向通路使用自带联网 |
| `2831a28` (#128) | 修复已配置仍弹「先配置 AI 对话服务」（LlmConfig + 刷新引导层） |
| `8396835` (#129) | 豆包 Cookie 支持电脑浏览器抓取（cURL 解析、PowerShell CDP 脚本、Web 后台入口、旧 WebView 提示） |
| `3b07f32` (#130) | 内置 GeckoView 119 渲染老设备豆包/DeepSeek 登录页 + 内置 WebExtension 抓 Cookie/Token + 清理数据 |
| `4ce1fc1` (#131) | Gecko 实现与登录 Activity 解耦（GeckoLoginBridge 反射），保证 Android 4.4 可安装可加载 |

关键文件：

- `rust/core/src/net/doubao_tts.rs`：`qr_start` / `qr_poll` / `set_cookie_raw` / `status_summary` / `cookie_header`（2046 处理在 `qr_poll`）
- `rust/core/src/net/doubao_llm.rs`：豆包网页 LLM（Cookie + 桌面身份头）
- `rust/core/src/net/deepseek_web.rs`：DeepSeek 网页 LLM（Token + PoW）
- `android/.../ui/settings/DoubaoLoginActivity.java`、`DeepSeekLoginActivity.java`：内置浏览器登录页（WebView / GeckoView 二选一）
- `android/.../ui/settings/GeckoLoginPage.java`、`GeckoLoginSupport.java`、`GeckoLoginBridge.java`、`LoginPage.java`
- `android/app/src/main/assets/geckologin/{manifest.json,background.js,deepseek.js}`：GeckoView 内置扩展
- `android/.../data/DoubaoCookieParser.java`、`LlmConfig.java`
- `android/.../web/WebApiHandler.java`（`/api/doubao/tts/cookie`、`/capture-doubao-cookie.ps1`）、`android/app/src/main/assets/web/{index.html,app.js,capture-doubao-cookie.ps1}`
- `docs/DOUBAO_TTS.md`（1.4 内置网页登录、1.5 老设备/GeckoView/电脑抓取）、`docs/WEB_LLM.md`

测试设备与实测状态（截至 2026-12-24）：

- **LGT31（Android 7.0，armeabi-v7a，系统 WebView 55，Chrome 78）**：GeckoView 119 版本已覆盖安装，豆包官方页面渲染正常、「登录」按钮可见；**真实账号登录 → 自动保存 Cookie 未端到端验证**（设备上仍停留在登录页，未实际登录）。
- **TYH211U（Android 10，arm64）**：新 WebView 正常走系统 WebView 路径，可以登录。
- **Android 4.4**：未在真机/模拟器实测；静态验证可安装、不改用 Gecko，但系统 WebView 太旧导致登录页不可用。
- 扩展读 Cookie / Token 的消息链路、各浏览器 Copy as cURL 变体等未全部实测。

---

## 5. 想请大家帮忙想的问题（按价值排序）

1. **小代价让老设备（WebView < 80，尤其 Android 4.4）跑起现代网页登录**：
   - TBS X5 在 2026 年的可用性如何（SDK 44286/54002？内核下载成功率、M89 是否够渲染 2026 版豆包登录页、是否需要在隐私合规弹窗里确认）？
   - 有没有比 GeckoView（+60MB）更小/更快的嵌入方案（Crosswalk 已停、Ultralight/CEF 不现实；TBS 动态内核算一个）？
   - 4.4 上走 TBS、5.0–6.0 老 v7 机走 GeckoView、新机走系统 WebView 的「按版本/ABI 拆包」是否值得做？
2. **2046 二次认证的完整闭环**：
   - 有没有 2026 年仍有效的豆包扫码登录开源实现，能给出 `check_qrconnect` 2046 的 `verify_url` / `biz_params` / 重发格式（GET or POST？字段名 `isResend` 还是 `is_resend`？）？
   - 能否把验证组件放到用户手机的现代浏览器里，在一个**本机 HTTP 桥接页**中运行并把 XHR 代理回设备（设备端持 QR 会话 Cookie/签名）？签名的 JS（bdms/a_bogus）该在哪里执行？
   - 或者：纯 HTTP 扫码流程中，补全 `GET /` 基础 Cookie、`/passport/safe/csrf_token/` 与 `redirect_url` 逐跳跟 Cookie 后，2046 触发率是否明显下降（是否其实不是风控，而是流程缺步骤）？
3. **手机 Web 后台的零门槛 Cookie 回传**：
   - 除「扩展 / 脚本 / 代理」外，是否存在合法且简单的浏览器能力（Credential Management API、OAuth device flow、官方 SDK 的 Web 登录回调等）可以让用户登录一次就把会话交给局域网设备？
   - 能否做一个**官方登录页 + 我们自己的 Android 内嵌 GeckoView**（已做）就足够，Web 后台只做辅助？
4. **WebView / GeckoView 之外不依赖浏览器的登录流程**：
   - 豆包/DeepSeek 是否有可用的官方/半官方「设备码登录」「扫码授权给第三方设备」接口？
   - 豆包短信验证码登录 + 二次验证的纯 HTTP 流程（不破解验证码，只复用官方接口）是否可行，是否会被更强风控拦？
5. **风控与身份一致性**：
   - 网页登录页面拿到的 Cookie 用 Rust 的桌面客户端身份头（`SamanthaDoubao/2.31.4` + aid=582478 等）调用接口，`710022004` 的触发条件到底是什么？是否需要保留页面 UA 对应的 `web_id/device_id`？是否需要 `a_bogus`？
   - 有没有低成本的登录态「保活」办法（定期刷新）避免频繁重新登录？
6. **DeepSeek Token 的替代来源**：
   - 除 `localStorage.userToken` 外，是否有长期有效的 cookie/refresh token 可用于网页 LLM（或官方 API 更省事）？
   - PoW 请求在旧设备上耗时是否可以接受（目前是 Rust 本地算）？

---

## 6. 参考与声明

- Mozilla GeckoView（MPL-2.0）：<https://github.com/mozilla/geckoview>，Maven `org.mozilla.geckoview:geckoview-armeabi-v7a:119.0.20231108221453`。
- 腾讯 TBS X5 文档（Tencent Binary License）：<https://x5.tencent.com/docs/version_list.html>，Maven `com.tencent.tbs:tbssdk`（仅调研，未引入）。
- 协议对照（仅作字段核对，未复制代码）：`docs/WEB_LLM.md` §6 所列仓库；扫码流程差异参照公开的 `doubao2api/qr_login.py`（具体许可见其仓库）。
- 2046 / `verify_url` / `biz_params` / `is_resend` 的链路描述参考公开的字节 passport 逆向资料（汽水音乐登录报告、libresoda `docs/QR-LOGIN.md`），**尚未在豆包上实测确认**。
- 若后续引入任何开源代码或第三方 SDK，请同步更新 `THIRD_PARTY_NOTICES.md` 并保留对应许可证与版权声明。
