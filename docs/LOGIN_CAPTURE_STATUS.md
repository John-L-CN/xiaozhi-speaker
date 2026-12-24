# 全设备登录凭据抓取：落地状态（2026-12-24）

> 实验分支：`experiment/doubao-llm-tts-shared-cookie`

## 1. 已完成

- **Custom Tabs 入口已撤销**（PR #136）：`OfficialSite`、设置页入口与 Manifest Custom Tabs 查询全部移除。
- **登录引擎统一**：
  - `LoginEngineSelector`（PR #137）：系统 WebView Chromium ≥ 80 优先；老 WebView 在 Full / API 21+ / armeabi-v7a 下切 GeckoView。
  - `LoginEngineHost` / `WebViewLoginPage` / `LoginPage` 扩展（PR #139）：统一创建、挂载、刷新、返回、Gecko 初始化失败回退与存储清理。
- **豆包扫码**：
  - 确认后逐跳跟随 `redirect_url` 收集 `Set-Cookie`，限制 doubao.com 域（PR #138）。
  - 扫码前预热首页 Cookie 与 `passport_csrf_token`（PR #142）。
  - 旧 WebView 且无 Gecko 时，豆包按钮改为「豆包扫码登录」走原生二维码弹窗（PR #143）。
- **DeepSeek 验证码登录**：
  - 移除原生密码登录 UI（PR #144）。
  - guest challenge `DeepSeekHashV1` PoW + `X-DS-Guest-PoW-Response`；`create_sms_verification_code` / `login_by_mobile_sms` 命令；旧 WebView 下手机号 → 6 位验证码两步弹窗（PR #145）。
  - 验证码/人机验证/风控错误文案映射（PR #146）。
  - GeckoView 登录前清理 `SITE_DATA | COOKIES`；DeepSeek 内容脚本改为首次用户交互后捕获并忽略页面已有 token（PR #147）。

## 2. 真机验证（LGT31，192.168.1.5，Android 7 / API 24 / armeabi-v7a / 系统 WebView 55）

- Lite v7 Debug：
  - 设置页显示「豆包扫码登录」；点击打开二维码弹窗并显示「请打开手机豆包或抖音 App 扫一扫」，轮询正常，无崩溃。
  - DeepSeek 入口弹出手机号验证码表单，无崩溃。
- Full v7 Debug：
  - 豆包官方登录页由 GeckoView 正常渲染（截图确认页面主体可见）。
  - DeepSeek 官方登录页（GeckoView）正常停留并显示「发送验证码 / 登录 / 密码登录」。
  - 在官方页填入测试手机号并点击「发送验证码」，页面显示「59 秒后可再次获取」，短信发出；验证码填写与登录结果待续。
- 原生 HTTP 验证码发送路径实测返回：
  - `RECAPTCHA_VERIFY_FAILED (HTTP 200/code=0/biz_code=2)`，说明 guest PoW 可到达服务端，但人机验证需要官方页面完成。

## 3. 未完成 / 阻塞

- DeepSeek 验证码真实登录闭环：已向用户手机发送验证码，等待用户提供 6 位验证码后继续提交并验证 Token；MFA / captcha 自动闭环尚未实现（当前失败时提示并引导官方网页登录）。
- 豆包扫码确认与 2046 二次认证：已能打开二维码并轮询；2046 时需要把官方验证页交回可渲染的浏览器并续接登录，尚未实现。
- Android 4.4（API 19/20）：GeckoView 要求 API 21；`com.tencent.tbs:tbssdk:54002-beta`（Tencent Binary License，Maven Central 可用）仅做了产物调研，尚未接入与真机验证；远程桥接验证页也未实现。

## 4. 下一步

1. 用户提供验证码后，在 LGT31 官方 DeepSeek 页提交，确认 `localStorage.userToken` 被扩展捕获并保存、且「测试能否对话」通过。
2. 为 2046 增加 `verify_url`/`biz_params` 返回与官方验证页入口，完成验证后重试扫码登录。
3. 在 Android 4.4 真机或模拟器上做 TBS X5 PoC（渲染官方登录页 + 读 HttpOnly Cookie / localStorage），通过后再考虑按 flavor 接入。
