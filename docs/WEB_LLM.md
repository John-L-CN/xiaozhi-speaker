# 逆向网页 LLM 实验说明（DeepSeek / 豆包）

> 实验分支：`experiment/doubao-llm-tts-shared-cookie`
>
> 本文件只记录协议与实现设计，不包含任何真实 Token、Cookie、账号或设备信息。
> 运行时凭据全部保存在应用私有目录，不写入 `config_json`、日志或仓库。

## 1. 当前形态

历史云端中转（OTA / WebSocket / MCP）已从 App 用户入口和运行路径中彻底移除，语音链路固定为：

```
本地唤醒 → 豆包输入法 ASR（默认）或 OpenAI 兼容 ASR
        → 本地工具/记忆/联网搜索 + LLM
        → 豆包 TTS（默认）或自定义云端 TTS / 系统 TTS
```

LLM 默认使用 **逆向豆包网页版**（与豆包 TTS 共用登录 Cookie），第二排序为 **逆向 DeepSeek 网页版**，同时保留官方 API 兼容通道：

| provider | 说明 | 凭证 |
|---|---|---|
| `doubao_web`（默认） | 逆向 `www.doubao.com` 网页对话 | 与豆包 TTS 共用 `{files_dir}/doubao_credentials.json` 里的 Cookie |
| `deepseek_web`（第二排序） | 逆向 `chat.deepseek.com` 网页对话，走 PoW + SSE | 「糖包遥控器」抓取推送，或 App「粘贴 DeepSeek Token」写入；`llm.apiKey` 保存 `localStorage.userToken` 的 `.value` / 整段 JSON |
| `deepseek` / `qwen` / `siliconflow` / `ark` / `tokenrhythm` / `openai` / `custom` | 原有 OpenAI 兼容 API 通道 | `llm.apiKey` |

音箱本体只保留粘贴 Cookie / Token（以及局域网接收 遥控器推送），不再内置登录浏览器。手机安装配套的「糖包遥控器」App 后，可在现代手机的系统 WebView 里完成官方登录并自动局域网推送给音箱（详见 [`REMOTE.md`](REMOTE.md)），让豆包网页 LLM 与豆包语音同时使用同一份 Cookie。

## 2. 豆包网页 LLM

实现：`rust/core/src/net/doubao_llm.rs`（独立编写，未复制第三方源码）。

- Endpoint：`POST https://www.doubao.com/chat/completion?<query>`
- 登录态：`Cookie` 请求头；读取 `doubao_tts::cookie_header()`，与 TTS 同一个
  `{files_dir}/doubao_credentials.json`。旧文件名 `doubao_tts_credentials.json` 会在
  首次读取时自动迁移，然后删除旧文件。
- 当前桌面客户端身份参数（2026-12 对齐）：`aid=582478`、`pc_version=2.31.4`、
  `runtime_version=3.39.0`、`chromium_version=147.0.7727.149`、`client_platform=pc_client`、
  `doubao_device_platform=desktop`、`web_platform=desktop`、`channel=win`；
  UA 以 `SamanthaDoubao/2.31.4` 结尾，`Referer: chrome://doubao-chat/`，并发送
  `sec-ch-ua: "Chromium";v="147", "Not.A/Brand";v="8"`。`device_id` / `web_id` / `fp`
  优先取 Cookie 中的同名字段，缺失时按 Cookie 派生稳定的独立值（`fp` 缺省为
  `verify_<device_id>`）；`msToken` 仅在 Cookie 确实存在时携带。
- 请求体：`messages[].content_block`（`block_type=10000`）、`option` 中的
  `conversation_init_option` / `conversation_init_ext` / `model_config` / `aggregate_params` /
  `sse_recv_event_options`，`client_meta` 带 `local_conversation_id`、`bot_id` 与位置权限声明。
- 默认模型：`doubao-fast`（普通对话，`agent_mode=2`）。可选：
  `doubao-fast` / `doubao-turbo` / `doubao-pro` / `doubao-lite` / `doubao-auto` / `doubao-think`。
- SSE 事件：`STREAM_MSG_NOTIFY`（全量快照）、`STREAM_CHUNK`（`patch_op`）、
  `CHUNK_DELTA`（增量 `{"text":"..."}`）、`SSE_REPLY_END` / `STREAM_END`、`STREAM_ERROR`。
  解析器对快照与增量做前缀去重，忽略思考块（`block_type=10040`）。
- 错误：HTTP 非 SSE JSON、`code` / `error_code` 非零、登录过期、频控、风控都会转成可读中文；
  401/403 或 `710012000` / `710012001` / `710020202` 提示重新扫码或更新 Cookie。
  `710022004` 除了账号滑块验证外，也常由「网页 Cookie + 过期/桌面端身份伪装」触发；
  本实现已对齐桌面客户端 UA / Referer / sec-ch-ua / aid / version 等字段。若仍触发，
  需在豆包网页端完成一次人工验证，或重新扫码刷新 Cookie。

> 真机验收（2026-12-23）：Android 7.0 / armeabi-v7a 设备升级安装后，豆包 Cookie 登录态保留
> （`loggedIn: true`），临时切换到 `doubao_web` 执行「测试能否对话」成功返回正常中文回复，
> 随后已把设备原 LLM provider 恢复为测试前的值。
- 限制：不支持 OpenAI Function Calling；由 `reverse_llm.rs` 用统一的 JSON 工具调用约定适配。
  网页接口的模型参数（`max_tokens`、`temperature`、`reasoning_effort`）不保证生效，
  本实现不依赖这些参数。

## 3. DeepSeek 网页 LLM

实现：`rust/core/src/net/deepseek_web.rs`（独立编写，未复制第三方源码）。

### 3.1 凭证

**推荐（手机 遥控器推送）**：在现代手机安装「糖包遥控器」App → 点「WebView 登录抓 Token」在系统 WebView 官方页登录 → 自动读取 `localStorage.userToken` 并通过局域网推送到音箱（`POST /api/deepseek/token`，默认写入 `llm.apiKey` 并切到 `deepseek_web`）。音箱本机也可点设置 → AI 对话服务 →「粘贴 DeepSeek Token」手动填入。不自行实现 DeepSeek 短信/验证码接口，直接复用官方页面。

**手动（Web 后台 / 备用）**：登录 `https://chat.deepseek.com`，在浏览器控制台执行：

```js
copy(localStorage.userToken)
```

把复制内容粘贴到 App / Web 后台的「API Key / 登录 Token」输入框（整段 JSON 也可）。
该值以 Bearer Token 发送，**不是**官方开放平台 API Key；Rust 端会自动提取 value 并去掉 `Bearer ` 前缀。
Token 存入 `config_json` 的 `llm.apiKey`，Web 读取时由既有逻辑打码。

**实验性原生验证码登录（旧 WebView/无 Gecko 兜底）**：Rust 提供 `deepseek_web_send_sms_code` / `deepseek_web_login_sms`（`deepseek_web::send_sms_verification_code` / `login_with_mobile_sms`），发送前请求 `/api/v0/users/create_guest_challenge` 并带 `X-DS-Guest-PoW-Response`；接口字段来自 2026-12-24 `chat.deepseek.com` 前端静态 JS（commit-id `9740c4b5`）的 `/api/v0/users/create_sms_verification_code`、`/api/v0/users/login_by_mobile_sms` 与 `mfa/*` 路径。缺少 captcha token、或服务端要求 MFA/二次验证时返回错误并引导回官方网页登录页。LGT31 实测发送验证码返回 `RECAPTCHA_VERIFY_FAILED (HTTP 200/code=0/biz_code=2)`，说明 guest PoW 链路可到达服务端，但 reCAPTCHA 人机验证仍需官方页面完成。`deepseek_web::login_password` 仅底层保留，非产品路径。

### 3.2 请求流程

1. `POST /api/v0/chat_session/create`（body `{}`）→ `data.biz_data.chat_session.id`；
2. `POST /api/v0/chat/create_pow_challenge`（body `{"target_path":"/api/v0/chat/completion"}`）；
3. 本地解 PoW（见下），构造 `x-ds-pow-response` 请求头；
4. `POST /api/v0/chat/completion`（SSE），请求体包含
   `chat_session_id`、`prompt`、`thinking_enabled`、`search_enabled`、`model_type` 等；
5. 解析 SSE 的 JSON-Patch 形态（全量状态块 / 增量 APPEND / BATCH / 旧版
   `response/content`），只把 `RESPONSE` fragment 当正文（忽略 `THINK` 与 `SEARCH`
   状态块）交给上层。2026-12 实测协议补充：后续正文增量是裸 `{"v":"..."}`
   （无 `p` / 无 `o`，追加到最后一次显式正文路径）；`{"p":"response/fragments","v":[…]}`
   这类缺省 `o` 的块是整体 SET；`BATCH` 子项缺省 `o` 同样按 SET 处理。

默认参数：`reasoning_effort` 为 `none` / `default` / `minimal` 时 `thinking_enabled=false`
（选 low / medium / high 才开启思考，设置页可改）；联网搜索开关默认开启，
`web_search_mode=auto` 时与官方 API 接口一样挂载本地 `web_search` 工具（网页端自带联网
不稳定：豆包请求体没有联网开关，DeepSeek 仅在模型自行判断时才搜索），只有显式选
「仅使用模型自带联网」才走 `search_enabled=true` 原生联网，原生联网返回的
`[citation:N]` 角标会被剥离后再交给播报。

### 3.3 DeepSeekHashV1（PoW）

`DeepSeekHashV1` 是 SHA3-256 的变体：Keccak-f[1600] 跳过第 0 轮，只执行第 1..23 轮
（共 23 轮）；其余参数与 SHA3-256 相同（rate=136、padding `0x06` + 末位 `0x80`、输出 32 字节）。

- 前缀：`salt + "_" + expire_at + "_"`
- 输入：`前缀 + decimal(nonce)`
- 目标：`DeepSeekHashV1(input)` 等于 challenge 的 32 字节摘要
- nonce 范围：`[0, difficulty)`；找到后把
  `base64(JSON{algorithm,challenge,salt,answer,signature,target_path})` 放进
  `x-ds-pow-response` 请求头。
- 每个 challenge 一次性使用，约 300 秒过期；本实现每次请求重新申请 challenge。

单测使用 MIT 许可的参考实现生成的自建向量（`abc` / `hello deepseek` 哈希与两组 PoW 答案），
不依赖网络也能校验算法。

### 3.4 限制

- 该通道依赖网页版内部接口，DeepSeek 前端改版后可能需要同步调整；
- 新建及复用的网页会话均可能在官方网页端侧栏留下记录；
- 不提供官方 API 的稳定 SLA、审计或计费能力；
- 需要用户自己在设置页填写 Token，程序不会、也无法自动登录账号。

## 4. 逆向 provider 的工具调用适配

实现：`rust/core/src/net/reverse_llm.rs`。

音箱主对话由 `rust/core/src/net/web_dialog.rs` 管理。每个 Brain 只在内存保存一条网页会话的路由信息。独立测试、拍照识图和兼容 API 不共用该会话。兼容 API 继续发送最近最多 12 轮本地历史。

- 首次请求发送系统设定（人设、设备能力、长期记忆等用户手册）、本轮消息与工具清单。豆包从 SSE 获取服务端 conversation_id，续聊关闭 need_create_conversation。DeepSeek 同时需要 chat_session_id 和上一条回复的 response_message_id，后者用于 parent_message_id。
- 只有同时满足“完整手册与工具定义已成功送达”和“存在服务端会话标识”才允许续聊；仅有会话 ID 不会触发省略。确认续聊只发送动态本机时间、新问题或新产生的工具结果，不再重发用户手册、历史和工具定义（只附一句沿用本会话工具清单的提醒）。服务端仍能使用该会话已有的内容，多人共用音箱时应注意隐私。
- 实测 TB320FC 首轮提示词约 8.4 KB（手册 + 17 个工具定义），续聊约 0.3 KB；会话累计 12 次请求后轮换时为 8.4 KB 并补上一轮问答。
- 豆包在返回正文前会先在 `FULL_MSG_NOTIFY` 中给出 conversation_id。续聊响应若在输出任何正文前出现不同的会话 ID，立即中止流并按新建会话完整重试一次（未执行工具、未输出正文，日志模式为 `recovered`）；若正文已输出才发现替换，则丢弃会话标识，下一轮完整重发（日志模式为 `replaced`）。
- 会话失效错误（实测豆包返回 `718013001 预分配会话位置信息失败`）同样只在尚未输出正文时按新建会话完整重试一次；登录失效、频控、网络故障和空回复不重试，也不会重复执行设备控制工具。DeepSeek 续聊依赖 chat_session_id 与 parent_message_id；服务端拒绝或没有返回新一条 response_message_id 时清除标识，未输出内容时同样完整重试一次。
- 未取得可续聊标识或累计达到 12 次请求（含工具回合）时，下一次请求新建会话。同一账号和配置下最多补上一轮问答，工具回合只带本轮问题及工具调用链。空闲 10 分钟或更换凭据、模型、工具清单后，不补发上一轮问答；人设、长期记忆等手册内容变化同样刷新会话（每分钟变化的本机时间不计入会话指纹）。报错和结束对话工具触发时清除路由。清除本地路由不会删除服务端记录。
- 音箱的连续追问轮数单独计算。从待机重新唤醒或手动开始聆听时重置轮数，追问和播报打断不重置轮数。
- HTTP 429 和已识别的频控信息触发该通道当前凭据 60 秒冷却。不会自动重发失败的请求或重复执行工具。账号验证和额度限制仍需由服务商处理。
- 联调时查看 `[WebDialog]`，字段为 `mode`、`prompt_bytes`、`manual`（是否携带完整用户手册）、`tools`（实际携带的工具定义数）、`replay`（是否补发上一轮问答）与 `ok`。mode：new 为新建，resume 为确认初始化成功后的续聊，fallback 为缺少标识或未确认初始化后的兼容模式，rollover 为达到请求上限后重建，replaced 为已输出后才发现会话被替换、下一轮完整重发，recovered 为会话失效/被替换后未输出即完整重试成功。日志不输出会话 ID、凭据或正文。ok=true 仅表示请求成功，仍需结合追问和网页侧栏确认实际复用。

首次挂载工具时约定以下输出格式

```json
{"tool_calls":[{"name":"工具名","arguments":{}}]}
```

- 工具执行前会复查启用状态，按工具定义检查参数名、必填字段、类型、枚举与数值范围。请使用声明的字段名，整数不能写成字符串。参数不合法时返回错误，不执行该动作；
- 普通文本保留为字幕。口播在分句前过滤常见网址、引用、模板占位符、代码及 JSON，系统 TTS 回退沿用相同过滤；
- 挂载工具时先完整缓冲回复再解析：确认不是工具调用后整段送入字幕与分句器；普通文字后跟工具 JSON（或代码围栏 JSON）时丢弃前缀、不提前播报成功并执行工具；`tool_calls` 标记存在但 JSON 无法解析时直接报错，不把前缀当最终答案。参数畸形、未知工具、多工具部分失败按调用逐个交给工具层校验并回传错误结果。未挂载工具或官方 API 保持增量流式；
- 这是提示词层适配，稳定性低于官方 Function Calling；明显的无效 tool_calls 指令会报错，避免误执行。
- 逆向豆包 / 逆向 DeepSeek 在 `web_search_mode=auto`（默认且联网开关开启）时与官方
  API 接口一致挂载本地 `web_search` 工具，由模型通过 JSON 工具调用触发搜索；
  只有用户显式选「仅使用模型自带联网」才依赖网页端自带联网。
- 拍照识图（`camera_describe`）：显式配置 `llm.visionEndpoint` 时优先走自定义 OpenAI 兼容视觉接口；
  留空时逆向通道直接走网页原生图片上传识图（均已实测可用）：
  - `doubao_web`：`/samantha/pages/upload_image`（multipart `file_type`+`data`）→ `/alice/message/get_file_url`
    换 CDN URL → `/chat/completion` 同一消息内按 `[10052 图片附件块, 10000 文本块]` 发送，桌面身份免 `a_bogus`。
  - `deepseek_web`：上传 PoW（`target_path=/api/v0/file/upload_file`）→ `POST /api/v0/file/upload_file`
    返回 `model_kind=VISION` 的 `file_id`（已是视觉文件，无需 `fork_file_task`）→ 轮询 `fetch_files` 到 `SUCCESS`
    → completion 以 `model_type="vision"` + `ref_file_ids` 对话。

## 5. 与历史云端代码的关系

- Rust 核心与 Android 工程已彻底移除历史云端协议、MCP 层、Opus 上下行及对应配置；
- 旧配置中的 `xiaozhi` 节点只在一次启动迁移中读取 `allowPhoto` 到 `camera.allowPhoto`，随后删除；
- 语音识别、对话与合成全部走本文件描述的端侧直连链路，不再存在云端中转分支。

## 6. 协议参考与许可

以下仓库仅用于核对公开协议字段/算法说明，**本项目没有复制其源码**。若后续要复制代码，
必须先确认许可证允许并保留对应 LICENSE / NOTICE。

| 仓库 | 许可证 | 参考内容 | 核对时提交 |
|---|---|---|---|
| [SeiShonagon520/doubao2api](https://github.com/SeiShonagon520/doubao2api) | Apache-2.0 | `/chat/completion`、CHUNK_DELTA、patch_op、10040/10000 block | `a33787d` (2026-10-24) |
| [wangchuxiaoji-oss/doubao2api](https://github.com/wangchuxiaoji-oss/doubao2api) | Apache-2.0 | 豆包网页协议字段 | `95beb07` (2026-05-25) |
| [Hu410/Doubao2api](https://github.com/Hu410/Doubao2api) | 无 LICENSE 文件 | 仅协议对照（client_meta / option / 模型 key） | `b8f108b` (2026-09-25) |
| [Chsw-CC/dsh-connect-doubao-plus](https://github.com/Chsw-CC/dsh-connect-doubao-plus) | MIT | 2026-12 豆包桌面客户端身份参数、UA/Referer/sec-ch-ua 约定、`710022004` 触发原因 | `a1fa483` (2026-12-19) |
| [sanshidi/doubao-web-mcp](https://github.com/sanshidi/doubao-web-mcp) | Apache-2.0 | `/chat/completion` 新端点参数与 `a_bogus` 失效结论 | `c8f2c15` (2026-12-14) |
| [yeeqen00111/DS-Direct-Proxy](https://github.com/yeeqen00111/DS-Direct-Proxy) | MIT | DeepSeek 会话、PoW 头、completion 请求体、SSE 5 种形态 | `fcb32eb` (2026-09-07) |
| [shaohuahuawww/deepseek-pow](https://github.com/shaohuahuawww/deepseek-pow) | MIT | DeepSeekHashV1 算法说明、自建测试向量 | 本地浅克隆 2026-12-23 |
| [Fly143/deepseek-free-api](https://github.com/Fly143/deepseek-free-api) | 无 LICENSE 文件 | 仅错误码/字段对照，未复制代码 | `5219002` (2026-11-09) |
| [khs0927/deepseek-free-api](https://github.com/khs0927/deepseek-free-api) | MIT | `/api/v0/users/login` 密码登录 payload/响应字段、iOS 客户端请求头字段（仅协议对照） | `d2c8684` (2026-12-24) |

协议可能随上游网页改版变化；如发现失效，应优先按实际情况重新抓包核对，而不是直接搬运
无许可证仓库的代码。豆包 LLM 的 2026-12 客户端身份对齐参考了上表 MIT/Apache 项目，但代码仍为
本项目独立实现。
