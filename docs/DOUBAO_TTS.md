# 豆包逆向 TTS 协议契约（直连模式）

本文档记录直连模式下「逆向豆包 TTS」与「豆包扫码登录」的协议细节，作为 `rust/core/src/net/doubao_tts.rs` 的实现基线。

> 安全声明：本文档不包含任何真实私人 Cookie、会话 Token 或账号信息。运行时凭据单独存储于 `{files_dir}/doubao_credentials.json`（Unix 权限 `0600`），不写入普通 `config_json`。

---

## 1. 扫码登录流程（TT Account SDK 4.1.x）

> 豆包登录接口要求直连，不依赖浏览器第三方 SDK。整个过程通过 3 个 HTTPS 接口完成，需要跨请求维护一个临时的内存 `cookieJar`（吸收每次响应的 `Set-Cookie`）。

### 1.1 前置：注册 `ttwid`

- **URL**：`POST https://www.doubao.com/ttwid/register/`
- **Headers**：
  - `Content-Type: application/json`
  - `Referer: https://www.doubao.com/`
  - `Accept: application/json, text/plain, */*`
  - `User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/<124..139>.0.0.0 Safari/537.36`
- **Body**：
  ```json
  {"aid":497858,"service":"www.doubao.com","host":"","unionHost":"","union":false,"needFid":false,"fid":""}
  ```
- **响应提取**：从响应头 `Set-Cookie` 中提取 `ttwid=...` 并缓存（有效期 6 小时）。若注册失败，不阻断后续取码流程。

### 1.2 获取二维码

- **URL**：`GET https://www.doubao.com/passport/web/get_qrcode/`
- **Query 参数**：
  - `next=https://www.doubao.com`
  - `passport_jssdk_version=4.1.5-beta.0`
  - `passport_jssdk_type=normal`
  - `is_from_ttaccountsdk=1`
  - `aid=497858`
  - `language=zh`
  - `account_app_language=zh-CN`
  - `ts=<当前 Unix 秒>`
  - `multi_login=1`
  - `account_sdk_source=web`
- **Headers**：
  - `Accept: application/json, text/plain, */*`
  - `Accept-Language: zh-CN,zh;q=0.9,en;q=0.8`
  - `Referer: https://www.doubao.com/chat/`
  - `User-Agent`: 同上 Chrome UA
  - `Cookie`: `ttwid=<值>`（若有）
  - `Sec-Ch-Ua` / `Sec-Ch-Ua-Mobile` / `Sec-Ch-Ua-Platform` / `Sec-Fetch-Dest` / `Sec-Fetch-Mode` / `Sec-Fetch-Site`
- **响应 JSON 关键字段**：
  - `data.error_code`：`0` 表示成功；非 `0` 时读取 `data.description`
  - `data.token`：轮询凭证（形如 `xxxx_lf` / `xxxx_hl`，原样回传）
  - `data.qrcode`：二维码 PNG 图片的 Base64 数据（可能已含 `data:image/png;base64,` 前缀，也可能为裸 Base64，需规范化避免双前缀）
  - `data.qrcode_index_url`：二维码对应的扫描 URL（可选备用）
  - `data.expire_time`：过期 Unix 秒级时间戳（约 60 秒）
- **响应头处理**：提取全部 `Set-Cookie`（如 `passport_csrf_token`）并入本次会话 `cookieJar`。

### 1.3 轮询扫码状态

- **URL**：`GET https://www.doubao.com/passport/web/check_qrconnect/`
- **Query 参数**：与 `get_qrcode` 相同，额外增加：
  - `token=<get_qrcode 返回的 token>`
  - `p_ca=4.0.17`
  - `p_ca_real=1.0.0.874`
- **Headers**：与 `get_qrcode` 相同，并附带当前累积的 `Cookie` 以及 `X-Tt-Passport-Csrf-Token: <passport_csrf_token>`（若有）。
- **响应 JSON `data.status` 状态映射**：
  - `"new"` / 其他未识别值 → `pending`（等待扫码）
  - `"scanned"` → `scanned`（已扫码，等待手机端确认）
  - `"confirm"` / `"confirmed"` → `confirmed`（登录成功）
    - 吸收本次响应的 `Set-Cookie`（含 `sessionid` / `sid_tt` / `uid_tt` 等会话 Cookie）；
    - 若响应包含 `data.redirect_url`，将其 query 参数（除 `next` 外）合并进 `cookieJar`；
    - 与全局 `ttwid` 合并去重，生成规范的 `k1=v1; k2=v2` 字符串并落盘至 `{files_dir}/doubao_credentials.json`。
  - `"expired"` → 若响应同时附带新的 `data.qrcode` 与 `data.token`，原地续期并返回 `refreshed`（附新二维码与过期时间）；否则返回 `expired`。
- **风控与特殊错误码**：
  - `data.error_code == 2046`（`account_flow=verify`，提示“为保证账号安全，暂不支持此操作”）：触发豆包网页二次验证风控，纯 HTTP 轮询无法绕过，提示用户改用设置页「豆包网页登录」（内置官方页面，见下方 1.4）完成二次认证，或手动粘贴 Cookie。
  - 二维码超过 `expire_time` 后保留 150 秒宽限期（手机确认可能晚于 60 秒显示倒计时），宽限期内若返回业务错误再按 `expired` 处理。

---

### 1.4 内置官方网页登录（推荐，支持二次认证）

- 实现：`android/app/src/main/java/com/tangbao/speaker/ui/settings/DoubaoLoginActivity.java`
- 操作路径：设置 → AI 对话服务 → 第 2 步「豆包网页登录」。
- 内置 WebView 加载官方 `https://www.doubao.com/login`，用户用手机号验证码 / 扫码 / 抖音授权登录；
  遇到 2046 的二次认证也在官方页面内完成，不自行逆向短信或风控接口。
- 登录成功后从 `CookieManager` 汇总 `www.doubao.com` / `doubao.com` 下的 Cookie，调用
  `doubao_tts_set_cookie` 写入 `{files_dir}/doubao_credentials.json`，自动退出登录页并刷新状态；
  豆包网页 LLM 与豆包 TTS 共用这份 Cookie。
- 提取成功后清理 WebView 的 Cookie / localStorage，方便下次换账号。

### 1.5 老设备 WebView 过旧与电脑浏览器抓取 Cookie

- 现象：Android 7 等老设备的系统 WebView 版本很旧（实测某机为 `55.0.2883.91`，Chromium 55），
  打开 `www.doubao.com/login` 只能渲染出 HTML/CSS 骨架，页面脚本因不支持的现代 JS 语法解析失败 →
  登录页空白、刷不出内容（同机 Chrome 78 可正常渲染官方页面）。此类设备仅升级系统 WebView 能根治：
  安装 Chromium ≥ 80 的「Android System WebView」（Android 7 最高可装 119.x）即可。
- App 内会读取 WebView UA 的 `Chrome/<major>`：主版本 < 80 时在内置登录页顶部追加过旧提示，
  并在页面加载失败时显示错误说明（`util/WebViewSupport.java`）。
- **内置 GeckoView 登录内核**（`ui/settings/GeckoLoginSupport.java`、`GeckoLoginPage.java`、`assets/geckologin/`）：
  - 依赖 `org.mozilla.geckoview:geckoview-armeabi-v7a:119.0.20231108221453`（MPL 2.0），只打进 armeabi-v7a 构建；
    Android 5.0+、主 ABI 为 armeabi-v7a 且系统 WebView Chromium < 80（或探测不到）时，豆包 / DeepSeek 登录页
    自动改用内置 GeckoView 渲染；新设备（arm64 等）继续走系统 WebView，不加载 Gecko 内核。
    实测 Android 7.0 / LGT31（系统 WebView 55）可正常渲染豆包页面并看到「登录」按钮，首次初始化需数秒。
  - 登录态由内置 WebExtension（ID `dsh-login-helper@tangbao.local`）读取：后台脚本每 1.5s
    `browser.cookies.getAll({domain:"doubao.com"})`，校验到登录态键后 `runtime.sendNativeMessage("dshLogin", JSON)` 回传；
    DeepSeek 由 content script 读取 `localStorage.userToken` 经后台转发。Java 侧 `WebExtension.MessageDelegate`
    收到消息后复用原保存逻辑（`doubao_tts_set_cookie` / `llm.apiKey`）。
  - 登录成功或退出后调用 `StorageController.clearData(ClearFlags.SITE_DATA)` 清空 Gecko 浏览数据。
  - 体积代价：armeabi-v7a APK 约 27.8MB → 91.8MB（含未压缩 `libxul.so` 94MB、`omni.ja` 11.7MB），
    universal 约 124MB；其它 ABI 因共享 `assets/omni.ja` 也增加约 14MB；Gecko 初始化较慢，首屏会先显示启动提示。
- **Android 4.4（API 19）兼容**：APK `minSdk=19` 保持不变（`tools:overrideLibrary` 放行 GeckoView 的 API 21 要求），
  可以安装；但 GeckoView 要求 API 21+，`GeckoLoginBridge.useGecko` 在 4.4 上恒为 false，登录页继续走系统 WebView
  （4.4 自带 Chromium 30/33，仍渲染不了官方登录页）。为避免 Dalvik 校验 Gecko 类导致旧系统崩溃，
  两个登录 Activity 只引用纯 Java 的 `GeckoLoginBridge` / `LoginPage`，Gecko 实现（`GeckoLoginSupport` / `GeckoLoginPage`）
  仅在 `useGecko` 为 true 时经反射加载（已用 `javap` 确认 Activity 常量池不含 Gecko 类型引用）。
  要让 4.4 也能登录，需要额外方案（如腾讯 TBS X5 内核，支持 Android 4.0+，但依赖运行时下载内核），或升级设备。
- 不依赖设备 WebView 的替代路径 —— **电脑浏览器抓取 Cookie**（Web 后台）：
  - Web 后台「第 2 步 · 豆包账号登录」新增「电脑浏览器抓取 Cookie」说明：
    1. 电脑浏览器打开 `https://www.doubao.com/login` 登录；
    2. 一键脚本：下载 `/capture-doubao-cookie.ps1`（APK 资产 `web/capture-doubao-cookie.ps1`），
       执行 `powershell -ExecutionPolicy Bypass -File .\capture-doubao-cookie.ps1 -Device http://<设备IP>:8080`。
       脚本用独立临时用户目录拉起 Chrome/Edge（`--remote-debugging-port`），登录后经 CDP
       `Network.getAllCookies` 读取含 HttpOnly 的 `.doubao.com` Cookie，校验到登录态键后
       `POST /api/doubao/tts/cookie` 写入设备（带 Web 密码时脚本会提示输入，作为 `X-Admin-Pin` 发送）。
    3. 手工：DevTools → Network → 任意 `www.doubao.com` 请求右键 Copy → Copy as cURL，
       整段粘贴到 Web 后台输入框或 App「粘贴 Cookie」即可（后端自动提取 `cookie:` 头）。
  - 后端 `data/DoubaoCookieParser.java` 支持：纯 Cookie、`Cookie:` 请求头、Chrome/Edge
    `Copy as cURL`（bash 的 `\` 续行与 cmd 的 `^` 续行）、`curl -b/--cookie` 与 Copy as fetch；
    输入显然是命令却找不到 Cookie 时返回空串并提示，不会把整段命令当 Cookie。

## 2. 手动 Cookie 导入与凭据管理

- **存储路径**：`{files_dir}/doubao_credentials.json`（Unix 权限 `0600`）。
- **清洗规则**：
  - 去除首尾空白、回车换行（`\r`/`\n`）；
  - 若以 `Cookie:`（大小写不敏感）开头，剥离前缀；
  - 按 `;` 拆分 `k=v`，忽略空项与非法项，按 key 去重后以 `; ` 重新拼接。
- **必填校验**：至少包含有效键值对，且必须包含豆包登录态关键字段之一（`sessionid` / `sessionid_ss` / `sid_tt` / `sid_guard` / `uid_tt`）。
- **脱敏摘要**：对外状态接口仅返回 `loggedIn`、`accountHint`（如 `sessionid=****abcd（共 N 项）`）、`updatedAtMs`，严禁返回完整 Cookie 明文。

---

## 3. 豆包 TTS 合成协议（WebSocket）

### 3.1 端点与 Query 参数

- **Endpoint**：`wss://ws-samantha.doubao.com/samantha/audio/tts`
- **必填 Query 参数**（缺失会触发 `710020202 系统错误`）：

| 参数 | 值 / 规则 | 说明 |
|---|---|---|
| `speaker` | 音色 StyleID | 默认 `zh_female_wenroutaozi_uranus_bigtts`（温柔桃子升级版） |
| `format` | `aac` | 必须为 `aac`（传 `mp3` 会报 `710020702`） |
| `speech_rate` | 整数 `round((speed - 1.0) * 100)` | 范围 `-100..100`（`speed=1.0` 时为 `0`） |
| `pitch` | `0` | 整数 ×100 |
| `version_code` | `20800` | 固定 |
| `language` | `zh` | 固定 |
| `device_platform` | `web` | 固定 |
| `aid` / `real_aid` | `497858` | 两者均需携带 |
| `pkg_type` | `release_version` | 固定 |
| `pc_version` | `2.46.3` | 固定 |
| `samantha_web` | `1` | 固定 |
| `use-olympus-account` | `1` | 注意为连字符 |
| `region` / `sys_region` | `CN` | 固定 |
| `device_id` | 32 位随机十六进制串 | 每次失败重试轮换 |
| `web_id` / `tea_uuid` | 32 位随机十六进制串 | 两者同值 |
| `web_tab_id` | 随机 UUID v4 | 每次请求生成 |

### 3.2 握手请求头

- `Origin: https://www.doubao.com`
- `Referer: https://www.doubao.com/`
- `Accept-Language: zh,zh-CN;q=0.9`
- `Cache-Control: no-cache`
- `User-Agent`: Chrome 桌面 UA
- `Cookie`: 登录态 Cookie 字符串

### 3.3 帧交互协议

1. 客户端连续发送两条 WebSocket 文本帧：
   ```json
   {"event":"text","text":"待合成文本"}
   {"event":"finish"}
   ```
2. 服务端推送：
   - **文本帧**（或首字节为 `{` 的二进制帧）：JSON 事件对象 `{ "event": "...", "code": 0, "message": "...", "error": "..." }`：
     - `open_success` / `sentence_start` / `sentence_end` / `synthesis_started`：过程事件，忽略；
     - `finish`：合成结束，关闭连接；
     - `error` 或 `code != 0 && code != 200`：业务错误。
   - **二进制帧**：音频流分片，格式为 **ADTS AAC**（同步头 `0xFF 0xF1` / `0xFF 0xF9`；同时兼容极少数 MP3 `ID3` / `0xFF 0xE0` 返回）。
3. 音频解码：
   - Rust 端使用纯 Rust 的 `symphonia`（`aac` + `mp3`）在内存中直接将 ADTS AAC（或 MP3）解码为 16-bit 单声道 PCM（`TtsPcm { sample_rate, pcm }`），多声道自动平均混为单声道，无任何外部 `ffmpeg` 或 C 依赖。
4. 文本长度保护：
   - 单次 WS 请求约有 60 秒合成时长限制，超长文本按 400 字以内自动分段顺序合成并拼接，且每段/每帧检查 `interrupt` 原子标志实现即时打断。

### 3.4 错误分类与重试策略

| 现象 / 错误码 | 分类 | 处理方式 |
|---|---|---|
| 握手返回非 101，响应体含 `710012001` 或 `login invalid` | `AuthExpired` | 不重试，提示「豆包登录已过期，请重新扫码或更新 Cookie」 |
| 握手返回非 101，响应体含 `710020202` | `AuthOrParam` | 提示「豆包 Cookie 无效或网络环境不匹配（710020202），请重新登录」 |
| 握手返回 `401` / `403` | `AuthExpired` | 提示重新登录 |
| 事件 `code == 4001` 或包含 `block` | `Blocked` | 轮换 `device_id` / `web_id` 后重试 |
| 事件 `code == 429` 或包含 `rate` / `limit` | `RateLimit` | 退避等待后重试 |
| 网络超时 / 断连 / 空音频 | `Transient` | 最多重试 2 次（重试前检查打断标志） |

---

## 4. 内置默认音色表

默认音色：`zh_female_wenroutaozi_uranus_bigtts`（温柔桃子·升级版）。内置 29 个常用稳定中文音色（覆盖温柔女声、甜美女声、磁性男声、阳光男声、播客风等），供 App 与 Web 后台直接选择，也支持用户输入自定义 StyleID。
