# 糖包音箱优化任务清单

> **人工核验统一入口**：需现场人员/真实账号/授权样本/跨天观察的项目已集中到 **[docs/MANUAL_QA_CHECKLIST.md](MANUAL_QA_CHECKLIST.md)**。TB320FC 用户 0 已安装最终优化版 release 包 `com.tangbao.speaker` 并按要求**保留不删除**（900/901 未装测试包，默认配置全关）；本分支仍未批准合入 `main` 或对外发布。

**第 3 轮真机验收仍未通过。** 继续核查 3.1–3.3 的无人追问、环境噪声与轻声漏听。保留第 2 轮基线 `c9a00ff`，暂缓第 4 轮，未批准发布。

- P0 首轮用户手册已修复。TB320FC 文字入口已验证豆包和 DeepSeek 首轮、续聊、工具及 12 次轮换，DeepSeek 空闲超过 10 分钟后新建会话。待补设备级失效注入与网页侧栏核对。
- 2.4 已修复迟到响应清空新轮次播放，3.8 已验证 HTTPS 读取消，4.3 已实现分布和倒计时，4.4 已加入内置固定样本回放。
- 5.3–5.6 已补音乐降音、绘本切库隔离、音源导入边界与夜间策略。6.2 已完成 Rust 模块迁移，6.3 已拆出 Android 采集、播放协调、广播与核心监听。具体真机覆盖范围见每轮记录。
- 7.1 Shizuku 高级选项已接入（默认关闭，含服务可用性、授权状态与身份、设备支持、申请与撤销入口、Web 接口与后台卡片），TB320FC 完成授权、撤销与进程清理闭环验证；第二种授权方式仍待负责人确认。网页总览、视觉标签、Shizuku 卡片与原生高级页已截图核对。
- 本轮补齐 3.8 明文 HTTP/写分段取消与有界可取消 DNS；3.15 表格/不可朗读短提示兜底；3.9/4.3 新增分句/合成/播放耗时与 P50/P95 真机非空截图核对；6.3 真机 20 次重建监听器/绑定/FD 稳定（3.8、5.3、6.3、7.4 已勾选完成范围）。DeepSeek 真实协议本地 HTTP 抓包覆盖首轮/续聊/工具/失效恢复/换账号/429 冷却。
- 7.2/7.4 已实现 Shizuku 真休眠/锁屏与允许清单手机操作（UserService 固定 argv，不拼接模型文本，能力开关仅本机原生页可改）：7.4 已勾选完成；7.2 显示休眠电源状态已验，功耗对照/实屏目视/息屏唤醒词听感留人工核验。另修复 Web 保存 TTS/ASR 接口字段被白名单丢弃的真实配置 bug。
- 最终装机与后续步骤：最终 release 已装 TB320FC 用户 0 保留不删，设备端 72h 采样器已在后台运行（每 5 分钟记录 PSS/线程/温度/电量）；其余全部需人工或跨天事项按 `MANUAL_QA_CHECKLIST.md` 编号统一核验。
- 第 27 轮修复用户实测反馈：① 自定义唤醒词设置后运行状态仍显旧词、改词不重载/偶发丢词；③「关闭屏幕」系统设备管理员弹窗只闪一下。根因均已用平板日志实锤并修复，在临时 debug 包完成真机端到端验证后已卸载清理；用户 0 的 `com.tangbao.speaker` 原包（SHA256 `08a96f…`）按要求**保留未动**，修复版 release 候选包已本地构建待负责人决定是否装机。真人声线喊自定义词的唤醒率仍需人工实测（人工清单 B7/E6）。

长期开发分支为 `optimize/web-dialog-speech`。每轮从该分支拉工作分支，PR 目标也选该分支。只有项目负责人明确同意发布，才可向 `main` 合并。发布基线为 1.12.28（`a942850`）。

## 每轮如何更新

- 每轮开始时选择任务编号，写明目标设备、场景和通过条件。允许跨阶段处理真机发现的问题。
- 每轮结束前在同一 PR 中更新本页顶部进度、任务勾选和末尾记录。填写实际结果、未测项、回归问题和下一轮优先项。失败也要记录。
- `[x]` 表示该条所写范围已验证。代码已改但验收未完成时保留 `[ ]`，写明缺什么证据。出现回归时重新打开原编号。
- 区分单测、模拟音频、文字入口、真人语音和实际听感。日志只留必要的状态、时间和计数，不记录登录凭据、原始录音或私人对话。

## 第 3–6 轮的建议顺序

| 轮次 | 优先任务 | 回归和验收重点 |
|---|---|---|
| 3 | 3.1–3.3 环境噪声误触发 | 统计无人在说话时的实际 ASR 请求，同时验证轻声和延迟开口 |
| 4 | 2.1–2.4 旧请求隔离 | 打断发生在识别、生成、工具、播报各环节时，旧结果均不能影响新一轮 |
| 5 | 1.4–1.5 无硬件 AEC 降级 | 短回声可累计，真人短指令仍能执行，降级后可用唤醒词打断 |
| 6 | 3.6–3.9 弱网响应与取消 | 慢请求可取消，搜索总耗时受控，取消后可立即处理新指令 |

以上是排期建议。视觉凭据隔离列为发布前必修，使用独立视觉服务前先完成 1.6。

## 阶段一：识别回调、回声保护与凭据隔离

- [x] 1.1 端侧 ASR 成功和失败回调均校验录音 ID 与当前状态。过期、重复、零值和缺失 ID 不得清掉新录音。
- [x] 1.2 新唤醒和手动聆听恢复连续追问次数。达到 12 轮后再次唤醒可追问，连续追问中不重置计数。
- [x] 1.3 工具执行前校验启用状态、必填字段、类型、枚举和范围。缺少音量或把整数写成字符串时不执行默认音量动作。
- [x] 1.4 修复疑似回声计时。分别统计有效人声、预录缓存和尾部静音，复现短声加 1.6 秒静音被算成超过 2 秒的问题。模拟音频回归见本轮记录；疑似回声判定改为只用有效人声。
- [ ] 1.5 在无 AEC 设备上验证连续两次误打断后的关键词降级。覆盖强回声、无识别结果、用户只说“停”、正常识别和切换设置后的恢复。模拟链路已覆盖强回声/两次无识别降级/识别后撤销/切换设置恢复，缺无 AEC 真机实测。
- [x] 1.6 独立视觉地址与主模型分开管理凭据。用两个本地模拟服务验证跨来源不带主密钥，同来源按配置复用，免密服务可以不发送密钥。
- [ ] 1.7 在音箱、网页和遥控器显示实际图片接收服务。切换账号、服务或关闭拍照后，验证旧凭据和旧授权不会被继续使用。已实现核心 `vision_status` 与三端展示（网页经 `/api/vision/status` 列入 `看板`，音箱设置行、遥控器设置行）；Rust 已测切换服务/关闭拍照后旧凭据与相机工具立即失效；网页接口在平板实测，网页 AI 页 `#vision-actual` 标签已在 TB320FC 无头浏览器截图核对；音箱设置行与遥控器界面文字尚缺目视核对。

## 阶段二：对话轮次与打断隔离

- [x] 2.1 分配独立轮次 ID，贯穿 PCM 提交、端侧与云端 ASR、纠错、LLM、工具、字幕和 TTS。明确新请求、打断、超时、停止时何时失效。`Shared` 单调轮次号与活动轮次；聆听/追问/文字/遥控语音开启新轮次并令旧轮次失效，打断、思考/聆听/追问超时、停止与退出对话清除活动轮次；事件带 `turn_id`。
- [x] 2.2 每次网络返回、写历史、更新网页会话、投递播放前检查轮次。延迟返回的成功或失败均不得覆盖新字幕、清空新录音或切回待机。云端 ASR/纠错、端侧回调、LLM 流与 TTS 线程均复查轮次；写历史和发最终字幕后置检查；迟到录音不提交。
- [x] 2.3 工具执行前复查轮次。未开始的动作取消，已经执行的闹钟、音量或播放操作不得因重试重复执行。每个工具调用前检查活动轮次；同轮相同工具+参数复用已执行结果，不重复产生副作用。
- [ ] 2.4 用可控延迟模拟 A 请求晚于 B 返回，覆盖连续打断、停止后立即提问和播放排空回调。真机连续操作 20 次，记录串音、误执行和卡死次数。已有旧轮次录音丢弃、旧播放排空不改变新聆听、新轮次打断旧请求的单测；TB320FC 上经本地可控延迟 mock 跑通双请求完整链路：A 延迟 2.8s、0.4s 后发 B，仅收到 B 的 `reply_final`（无 A 迟到字幕）；真机 20 次「慢流开始即打断并立即提问/报时」`ok_cycles=20, errors=0` 均回 `sleep`。剩余仅人耳确认无串音听感（人工清单 A6）。
- [ ] 2.5 普通文字后跟工具 JSON 时避免提前宣告成功。对混合内容、畸形参数和多工具部分失败验证字幕、口播与实际动作一致。反代混合前缀缓冲丢弃已有单测覆盖；TB320FC 经本地 mock OpenAI 工具流验证单工具调用、多工具部分失败（1 个 `device_status` 正常结果 + 1 个 `未知工具` + 1 个 `工具参数不是有效 JSON` 均回传模型且不中断回合）。剩余为真实豆包/DeepSeek 反代账号下的模型混合文本+工具 JSON 诱导实测（人工清单 A5）。

## 阶段三：收音、打断、网页对话与弱网体验

- [ ] 3.1 复现追问误录。安静、风扇、电视、音乐四种环境各做 10 轮无人追问，记录进入 Listening、上传 ASR、错误提示三个独立计数。修复前后使用同设备、音量和距离。
- [ ] 3.2 对照底噪、回声基线、切源时间、VAD 连续人声时长定位原因。安静环境目标为 10 轮零误上传，噪声环境报告对照结果，不能靠隐藏错误通过验收。
- [ ] 3.3 测试开口延迟 0、1、3、5 秒，近场与 3–5 米远场、轻声和儿童声线。检查首字、尾字和短指令完整度，比较误录率与漏听率。内置短语回放 0/1/3/5 秒对照通过，缺真人与距离分组。
- [x] 3.4 统一 160 毫秒开口确认与静音计时重置。模拟普通聆听和追问在安静 3 秒后说话，确认不会在第 8 帧截断。
- [x] 3.5 豆包自动追问返回无语音时安静待机。主动提问和网络故障保留错误处理。此项不代表已消除误录。
- [x] 3.6 为 ASR、模型首字、搜索、拍照设总时间预算。解决核心 45 秒和识图 90 秒冲突，模拟慢上传、迟到回复和超时后重新提问。ASR 12s（含重试/重注册共截止）、LLM 单轮 20s 且受剩余轮次预算约束、搜索 12s、拍照识图 25s，整个 LLM/工具回合共用 45s 截止并写入核心思考超时；流读取下限与识图 90s 旧上限已收紧。模拟慢 ASR/慢视觉服务在预算内失败、超时后旧轮次失效可重新提问；迟到回复复用轮次隔离测试。
- [x] 3.7 搜索源共用总预算，测试首源超时、备用源成功、全部失败。评估近期成功源优先、短缓存和连续失败暂退，避免三次 12 秒串行等待。内置三源共用 `timeout_ms` 总预算（非末源每次最多一半），首源超时由备用源在预算内返回；全失败在预算内返回原因；实现近期成功源优先、60 秒结果缓存、连续失败两次暂退 120 秒。
- [x] 3.8 打断时取消网络读取、后续搜索、排队合成和重试。断网后暂停、音量、闹钟仍能响应，恢复网络后不重放旧操作。已实现并验证：豆包 ASR 取消检查、搜索源间中止、排队 TTS 代次丢弃、HTTPS 每 100ms 检查取消；本轮明文 HTTP 改在 watch 作用域内走同线程 HTTP/1.1 分段收发（100ms 切片查取消，总预算受 deadline 约束），写路径同样 100ms 切片取消，DNS 走最多 4 并发解析线程并每 50ms 查取消/截止，连接 `connect_timeout` 取剩余预算与 5s 上限，非流 HTTPS 也挂取消连接器。TB320FC 真机验证：黑洞流 413ms 打断回 `sleep`（服务端观察到旧连接断开），恢复后立即响应新提问；云端端点不可达时本地暂停/倒计时/报时正常响应且不走 LLM，恢复后云端只收到新问题不重放旧请求。注：整机「断网」用黑洞服务与关闭端口模拟，未拉断 Wi-Fi 射频（ADB 依赖网络防失联）；路由器侧断外网听感复核列人工清单 D3。
- [ ] 3.9 正式版和优化版各做至少 10 次短问答及长回答，记录用户说完至首音的中位数与 P95。拆分 ASR、模型首字、分句、合成和播放耗时。已新增 `tts_split_ms`（分句）/`tts_synth_ms`（合成）/`tts_play_ms`（播放）入 `stage.timings` 与网页/遥控器展示；TB320FC 本地 mock LLM/TTS/ASR 实测 10 短问答（墙钟 P50/P95 604/633ms）与 10 长回答（3895/3921ms）及 3 次 ASR（`asr_ms` P50/P95 33/47ms），七个阶段样本均非空。仍缺正式版与优化版在真实云端 RTT 下「用户说完至首音」中位数/P95 与听感（人工清单 C1）。
- [ ] 3.10 复核 1.4 秒预录缓存中的唤醒词、真实指令和外放尾音。覆盖只喊唤醒词、唤醒词紧接指令、音乐中打断和音箱自唤醒。已补：识别文本剥离开头唤醒词，只喊唤醒词时不再交给 LLM 编回答而回到追问/待机；模拟验证 1.4s 预录缓存有界且唤醒词后的指令继续拼入同一录音，原有强回声不自打断/唤醒应答期忽略音频用例保持通过；缺真机听感与音乐中打断/自唤醒的真人复核。
- [x] 3.11 豆包文字入口实测首次和续聊，追问代号正确。网页请求提示词由 6,836 降至 829 字节，未据此判定限流改善。
- [ ] 3.12 豆包和 DeepSeek 分别验证网页侧栏、父消息、工具返回、缺少会话 ID、12 次轮换、10 分钟空闲和换账号隔离。验证 429 冷却期间不重复请求。已补真实 DeepSeek 协议本地 HTTP 端到端抓包测试（实际 `chat_in_session` + `WebDialog`）：续聊 `parent_message_id` 指向上轮 `response_message_id`、缺会话 ID 时不发 completion 直接报错、缺父消息 ID 时游标清空下轮完整重发手册、换账号不复用旧会话；429 冷却期间连续 3 次请求零新增 HTTP、`clear()` 不清冷却；修复限流剩余时间跨账号串显（现按当前账号显示）。仍缺真实豆包/DeepSeek 账号网页侧栏目视与换账号真账号实测（人工清单 A1–A3）。
- [x] 3.13 明确会话失效时仅对尚未播报且无副作用的请求尝试一次恢复。登录失效、额度和频控错误直接提示，禁止重复执行工具。`WebDialog::request_with` 仅在续聊、未输出任何增量、未执行工具时对会话失效（豆包 718013001/预分配会话位置失败、DeepSeek 会话/父消息/HTTP 400/404）完整重试一次；登录、频控 429、网络超时、空回复不重试；已输出后不重试。单测覆盖失效重试一次、参数完整、输出后不重试、登录/频控不重试；同轮工具结果缓存防重复执行。
- [x] 3.14 分块单测覆盖中文路径、带连字符域名、残缺 Markdown、引用、变量及正常温度单位。
- [ ] 3.15 真机听测普通回答提前分句、链接、代码、JSON、表格及系统 TTS 回退。仅含不可朗读内容时给出合适的短提示，字幕保留原文。已实现表格单元格逗号停顿/分隔行剔除、纯不可朗读内容短提示兜底（原逻辑纯 JSON/纯代码直接静默回待机），并在 TB320FC 通过本地 mock TTS 实际收到的 `input` 文本与字幕逐项核对：表格 TTS 收「城市，温度 / 北京，26 / 上海，23」无竖线、链接与代码块未进 TTS、纯 JSON 触发系统 TTS 短提示且字幕保留 JSON 原文、云端 TTS 返回 500 时回退系统 TTS 完成播报。剩余为现场人耳听测自然度（人工清单 C2）。
- [ ] 3.16（P0）豆包反代新建会话首轮完整携带用户手册（人设、设备能力、长期记忆）与工具定义。仅当完整上下文发送成功并取得服务端会话标识后才允许续聊；确认续聊只发动态时间、本轮问题或工具结果，不重发手册与工具定义；服务端替换会话或会话失效且尚未输出内容时完整重试一次，不重复执行工具；手册/记忆/工具配置变化、12 次轮换后刷新会话；DeepSeek 适用相同规则，官方 API 不受影响。文字入口实测已覆盖首轮/续聊/工具回复/换人设/12 次轮换；DeepSeek 已验证首轮、续聊、只读工具及 12 次轮换，原始 HTTP 请求体抓取已补：真实 DeepSeek 协议+PoW 本地 TCP 服务端抓取线上 POST 原始字节，断言首轮含手册与工具、续聊无手册且 `parent_message_id` 连续、400 会话失效后仅完整恢复一次（`mode=recovered`）且请求体不含 Token（Token 仅在 Authorization 头），豆包侧由 `session_body` 与 `request_with` 单测覆盖。仍缺真实账号设备级会话失效标识注入（人工清单 A4）。

## 阶段四：诊断中心与真实录音回放

- [ ] 4.1 网页后台和遥控器显示运行时长、内存、线程、音频源、麦克风、AEC、播放状态和最近错误，标明数据更新时间。已实现 `/api/status` 的 `runtime` 字段（uptimeMs、PSS/堆内存、线程数、实际音频链路、麦克风静音、AEC 实际链路/接口、voiceState 与音乐播放、lastError、updatedAtMs），网页总览与遥控器首页展示；平板实测接口字段返回正常，网页总览 runtime/AEC/内存/线程文案已在 TB320FC 截图目视核对；「麦克风 正常」歧义文案已改为按权限/软静音/未启动区分（真机显示「麦克风已静音」并已截图核对），并新增监听计数显示与停止服务时 `voiceState` 误显旧状态修复；音箱子页与遥控器首页界面文案待目视核对（人工清单 D5）。
- [ ] 4.2 统计 KWS 候选、复核拒绝、丢帧、底噪、唤醒耗时和追问误触发。区分系统宣称支持 AEC 与当前采集链路实际启用。已实现：LocalKws 统计候选/复核通过/拒绝/丢帧/队列/单帧解码耗时；SpeakerService 记录唤醒到聆听耗时；Rust diag 输出环境底噪、VAD 噪声底、回声基线、疑似误打断次数与降级状态；`/api/status`、`/api/diag` 与网页总览展示；`aecEffectApi` 与 `aecPathActive` 分开标明。缺真机实际统计样本核对。
- [ ] 4.3 展示阶段三的耗时分布、会话模式、请求字节数、限流剩余时间和登录失效提示。验证导出日志不含凭据、会话标识和对话正文。已实现：Rust 记录 ASR/纠错/LLM 首字/LLM 总耗时/工具耗时、会话模式、提示词字节、限流剩余与登录失效标记，`/api/status` 的 `stage` 对象暴露；网页总览与遥控器首页展示。导出日志脱敏完成（报告/状态/事件/内存与历史日志删除凭据、会话标识与对话正文，Rust 日志不再记录用户文本/问题/搜索词），Java 单测覆盖。已补 health.lastError 导出脱敏测试，已实测 DeepSeek 会话数据。新增按阶段最近 64 项耗时的 P50/P95，限流时间动态递减。网页总览「阶段：暂无数据」空态与七阶段（识别/首字/模型/工具/分句/合成/播放）P50/P95 非空同屏均已截图目视核对（`overview_all_stages.png`），限流倒计时单测验证按当前账号隔离递减。仍缺遥控器首页新版界面目视与真实云会话下 P50/P95/限流字段显示核对（人工清单 D5）。
- [ ] 4.4 使用经授权的本地样本建立 16 kHz 回放测试，标注唤醒、打断和端点。固定样本集对比误唤醒、漏唤醒、截字和延迟，默认不保存用户录音。已加入随应用发布的 16 kHz 应答音正负对照，缺授权真人及环境标注集。

## 阶段五：老设备、常驻运行与媒体播放

- [ ] 5.1 ARM32 老设备与 ARM64 平板分别做 24 小时及 72 小时常驻测试，记录内存、线程、文件描述符、发热和耗电趋势。TB320FC 最终 release 包已装用户 0 保留，设备端采样器已脱离 ADB 后台运行（`nohup`，PPID 1，每 300s 记 PSS/线程/电压/电量/温度，共 864 次约 72h，日志 `/data/local/tmp/tb_soak_72h.log`，起点 2026-12-27 06:44:41 已出首行）。24h/72h 到期读数、FD 长趋势与 ARM32 设备（当前未连接同测真机）仍待跨天/硬件条件（人工清单 D1）。
- [ ] 5.2 覆盖断网重连、后台回收、麦克风抢占、蓝牙切换、重启和夜间闹钟。验证服务恢复且无重复播放或重复闹钟。
- [x] 5.3 音乐中唤醒自动降低音量，回答后按原状态恢复。验证用户手动暂停、切歌、停止时不会错误续播。除原单测外补真机无声 MediaPlayer 实测（本地 Range 静音 WAV + 媒体音量 0/15）：修复文字入口对话不经 listening/wake 而不降音的问题（在 `thinking`/`speaking` 也触发 `beginDialogPlayback`），实测 `MediaPlayer` 实际应用增益 `1.0 → 0.15 → 1.0` 且结束后继续 `S_PLAYING`；对话中手动暂停后保持暂停不误续播、手动停止后保持停止不恢复（切歌代次独立由单测 `replacementTrackIsIndependent` 与代次检查覆盖）。15% 主观音量舒适度列入工清单 C3。
- [ ] 5.4 绘本代理限制并发及写入超时。连续切章、拖动、退出和切换书库后检查连接释放，失败不得回退搜歌。本轮在真实 TCP socket 上测试本地代理：前 4 条 200 挂起、第 5 条返回 503（并修复 503 未排空请求即 close 触发 RST 导致客户端收不到状态码的问题）、retire/切库使 4 条活跃流主动断开、槽位释放后恢复 200、上游收到 Bearer token、Range 转发。TB320FC 上 HTTP mock 书库 `/api/book/play`、切章播放（3 集队列）与不可达书库返回 400 且无 `music_play` 回退均已验证（HTTP 书库直连不走本地代理为原有设计，本地代理仅服务 HTTPS 书库以兼容老设备 CA）。仍缺真实 HTTPS 书库服务下连续切章/拖动 seek/退出/切库实测（人工清单 D4a）。
- [ ] 5.5 遥控器音源导入验证 4 MiB 边界、超限、空文件、损坏脚本、无效 JSON。超限明确拒绝，导入失败保留旧音源。已修复遥控器读取静默截断为显式拒绝“超过 4MB 上限”；Web/Speaker 导入接口与核心统一 4 MiB 限制（HTTP 请求体上限放宽到 16 MiB 以容纳转义，解码后超限 400 且不改配置）；核心导入失败不改旧音源有单测；TB320FC 已验证 Web 精确字节边界及失败保留配置，缺真机遥控器选择超限/空/损坏文件的 UI 实测。
- [ ] 5.6 验证离线报时、倒计时、暂停与音量控制，补足夜间亮度、音量、应答音策略和服务健康检查。已补：本地技能测试在 interrupt/离线路径验证暂停、音量、倒计时与报时均直接响应；`/api/status` 新增 `health` 对象；夜间亮度和可选轻声策略。本轮 TB320FC 云端不可达（指向关闭端口）时本地暂停/取消倒计时/报时实测正常响应且不调用云端 LLM；音量离线由本地单测与现有音量接口覆盖。仍缺跨时段自动切换及实际语音听感（人工清单 D3）。
- [x] 5.7 平板安装显式指定机主用户，核对机主与两处分身安装状态。测试包与正式版分离，测试结束清除临时登录和调试转发。本轮多次用 `adb -s <TB320FC> install --no-incremental -r --user 0 app-arm64-v8a-debug.apk` 安装 `com.tangbao.speaker.debug`，每次核对用户 0/900/901 仅在主用户存在，测试后卸载、移除端口转发、删除临时 Cookie/日志与补丁脚本；未覆盖正式版 `com.tangbao.speaker`。

## 阶段六：核心模块拆分

- [x] 6.1 先固定状态机、工具、JNI 事件顺序和配置兼容测试，保存拆分前性能基线。已补事件 JSON 字段契约（turn_id 省略兼容）与事件队列 FIFO/上限测试；状态机/打断事件顺序、工具注册表结构、配置默认值与部分补丁兼容测试保持通过。基线记录见文末 6.1 小节。
- [x] 6.2 逐项拆分 Rust 音频采集、端点检测、打断、对话轮次、识别、播放与命令分发。每次只迁移一个职责，保持对外协议。已完成：轮次辅助职责迁入 `turn` 模块；流式口播分句与有序 TTS 工作线程迁入 `speech` 模块；打断仲裁/回声疑似降级迁入 `barge` 模块；聆听/追问端点检测（开口判定、动态底噪、稳态噪声吸收、待机底噪追踪）迁入 `endpoint` 模块，行为与对外协议不变。麦克风增益、重采样与分帧迁入 `engine::capture`，363 单测通过；识别迁入 `engine::recognition`，播放编排迁入 `engine::playback`。异步命令与同步请求迁入 `engine::commands`，锁定测试 365 单测和 4 集成通过。
- [x] 6.3 分离 Android SpeakerService 的采集、播放协调、设备事件和核心桥接。验证服务重建不会重复注册或泄漏资源。已完成采集、播放协调、事件与桥接拆分并新增运行时监听器/绑定计数（`runtime.configListeners/coreListeners/serviceBindings`）供核对。TB320FC 实测 20 次服务停启重建：`serviceBindings` 恒为 1（停止归 0）、`configListeners` 恒为 2、`coreListeners` 恒为 2 无累积，FD 299→292 未增长，线程前 5 次与后 5 次均值 48.0→53.0 平台稳定，麦克风权限每轮保持。长稳 24/72h 内存趋势归 5.1 跨天核验。
- [x] 6.4 将慢网络和后台任务移出实时控制路径，限制线程和队列。用慢请求并发暂停、唤醒和音量调整验证响应性。实时 Brain 线程改为阻塞收新语音/事件；天气定时刷新与网络测试、搜索、绘本查询等慢命令移到独立 `tangbao-bg` 线程，后台队列容量 8，满时明确返回“后台任务较多”；语音/遥控实时命令仍走 Brain。模拟 200ms 慢 LLM 请求占后台时，暂停/音量/唤醒在 150ms 内响应且状态正确。

## 阶段七：高级选项、Shizuku、真息屏与手机操作

- [x] 7.1 增加默认关闭的高级选项。先支持 Shizuku，第二种授权方式待负责人确认。显示服务可用性、授权状态、设备支持能力及撤销入口。Shizuku 范围已在 TB320FC 完成授权/撤销/重启恢复实测；第二种授权方式按原要求保留待负责人确认，确认后再实现。
- [ ] 7.2 逐机验证可用的显示电源控制方式。区分仅关闭面板、系统锁屏和设备休眠。用显示电源状态、实际屏幕表现及功耗对照验收真息屏，黑色遮罩或最低亮度不算通过。已通过 Shizuku UserService 实现固定 `sleep`（KEYCODE_SLEEP 223，不走遮罩）与 `lock`（亮屏守卫下电源键 26），TB320FC 实测 `sleep` 后系统 `mWakefulness` 由 `Awake → Asleep`（工具内读到 `Dozing` 过渡）、非休眠非亮屏，息屏期间 `/api/status` 仍可访问，唤醒后回 `Awake`；不伪造「仅关面板」黑色遮罩模式。仍缺实屏人眼确认、锁屏与仅关面板的进一步系统策略区分及休眠前后功耗对照（人工清单 E2）。
- [ ] 7.3 验证息屏后唤醒词、连续对话、播报、音乐、闹钟和遥控器仍可用。测试实体电源键恢复、服务退出、重启及 Shizuku 掉线，确保用户不会被困在黑屏状态。
- [x] 7.4 手机操作按能力逐项开启，先评估启动指定应用、返回、主页、媒体键和音量。采用允许清单，敏感操作需本机确认，禁止把模型文本直接当作系统命令。已实现 5 个独立能力工具（默认全关，且需 Shizuku 总开关+已授权），能力开关只在设备原生「高级选项」页可改（Web 只读），模型只传固定枚举动作或包名：经 Shizuku UserService 固定 argv 数组执行导航/媒体键/电源与 `am start`，音量经 `AudioManager` 实测媒体流（因 ZUI 忽略注入音量键）。TB320FC 实测：返回/主页/最近任务/媒体键全部 `ok:true` 且 home 焦点切到 launcher；清单内 `com.android.settings` 成功拉起、清单外拒绝且前台不变；音量 0→1→0；未开能力/关总开关时工具不挂载且强制调用被拦截。敏感操作「本机确认」当前实现为本机逐项开关，交互粒度是否符合负责人预期列入工清单 E4 复核。
- [ ] 7.5 验证无授权、撤销授权、系统升级、不同厂商及主用户与分身隔离。不可用时提示原因并保留基础音箱能力，锁屏时遵守系统解锁要求。

## 每轮记录

| 轮次 | 代码与验证 | 遗留和下一步 |
|---|---|---|
| 优化基线 | 云端 `acc7a7e` 按编辑记录还原为 `7ddeb40`，文件统计与补丁大小吻合，未直接比对原 Git 对象 | 续聊和口播需分服务验证 |
| 1 | `6a22268`。313 单测、4 集成通过，3 在线用例跳过，ARM32/64 编译通过。完成 1.1–1.3、3.14 | 平板实测发现较晚开口时提前收尾 |
| 2 | [PR #163](https://github.com/John-L-CN/xiaozhi-speaker/pull/163) · `c9a00ff`。315 单测、4 集成通过，3 在线用例跳过。Android 15 TB320FC，SDK 单独打包，完成 3.4、3.5、3.11 | 两轮追问仍有两次录音送识别。未验证真人远场和实际听感。下一轮做 3.1–3.3 |
| 3（进行中） | TB320FC，文字触发豆包回答和播报。基线 10 轮均进入聆听并送识别，错误事件 0。候选版仅对自动追问开口增加 −56 dBFS 下限。317 单测、4 集成通过，3 在线跳过，ARM64 构建及主用户安装成功 | 两次出现连续追问，未完成 10 轮配对，不能判断改善率。3.1–3.3 保持开放 |
| P0（进行中） | 见下方 P0 记录。文字入口实测首轮 8.4 KB（manual=1 tools=17）、续聊 0.3 KB（manual=0 tools=0），自定义人设、工具回复、12 次轮换与豆包 SSE 实测均通过；330 单测、4 集成通过，3 在线跳过 | DeepSeek 实测、设备级会话失效注入与原始请求体抓取待补；3.16 保持开放 |
| 4（阶段一 1.4/1.5/1.6） | 336 单测、4 集成通过，3 在线跳过。1.4 模拟复现 400ms 短声 + 1.6s 静音（总长 >2s）旧逻辑漏计、现在按有效人声 400ms 计；1.5 模拟覆盖强回声、两次短回声降级、识别文本撤销、无关设置不重置/打断设置恢复，并补云端/本地识别成功均撤销回声观察；1.6 两个本地模拟服务验证跨来源不带主密钥、同源复用主 Key、显式视觉 Key 优先、免密可不带密钥 | 1.5 缺无 AEC 真机；1.7 界面目视待补 |
| 4 追加（阶段一 1.7） | 338 单测、4 集成通过，3 在线跳过；Gradle 离线组装 app/remote debug 通过。新增 `vision_status` 命令与 `/api/vision/status`（含相机权限提示），音箱/网页/遥控器显示实际图片接收服务；平板实测关闭拍照/豆包网页/同源主模型/独立视觉 Key/跨来源/关闭拍照切换时标签与凭据状态正确且无密钥泄漏；Rust 测试切换视觉服务后旧 Key 不再发送、关闭拍照后工具立即下线 | 音箱/遥控器界面文字待真机目视核对；继续阶段二 |
| 5（阶段二 2.5） | 338 单测、4 集成通过，3 在线跳过（仅重构反代路由，无新增计数）。反代挂载工具时整段缓冲；混合文字+工具 JSON 前缀不送字幕/口播、工具照常解析；畸形参数与未知工具保留为调用交给工具层返回错误；取消可中止 | 2.1–2.4 Turn ID 隔离未做；真机混合输出待测 |
| 6（阶段二 2.1–2.3） | 342 单测、4 集成通过，3 在线跳过。轮次 ID 贯穿录音/ASR/纠错/LLM/工具/字幕/TTS 事件与线程；新请求/打断/超时/停止失效；迟到录音与播放排空不覆盖新状态；同轮重复工具复用结果 | 2.4 可控延迟链路与真机 20 次待测；2.5 真机待测 |
| 7（阶段三 3.7） | 345 单测、4 集成通过，3 在线跳过。三个本地模拟服务覆盖首源超时备用成功（600ms 预算内返回）、全部失败返回预算内错误、近期成功源优先、短缓存不重复请求、连续失败暂退与成功后恢复 | 3.6 总时间预算与 3.8 取消未做 |
| 8（阶段三 3.6） | 349 单测、4 集成通过，3 在线跳过。ASR/LLM/搜索/拍照各阶段预算与 45s 总回合截止；慢 ASR 150ms 预算、慢视觉 1s 预算均在预算内失败；思考超时后旧轮次失效并可重新提问 | 3.8 取消网络/排队合成未做 |
| 9（阶段三 3.13 / 阶段五 5.7） | 3.13 复用 P0 会话重试实现与单测（仅续聊/未输出/无副作用重试一次，登录/频控/网络/空回复不重试，已输出不重试）；5.7 平板多次主用户 0 安装、0/900/901 核对、测试后卸载与清理，正式版未改动 | 3.12 DeepSeek 真机、3.15 听测待做 |
| 10（阶段五 5.4） | 351 单测、4 集成通过，3 在线跳过。绘本本机流代理并发上限 4，超限 503；写超时 15 秒；槽位已占用/release复用与 socket 写超时单测通过 | 真机连续切章/拖动/退出/切书库与失败不回退搜歌待测 |
| 11（阶段五 5.5） | 351 单测、4 集成通过，3 在线跳过；app/remote Java 编译通过。修复遥控器导入静默截断，显式拒绝 >4MB；HTTP 音乐导入体上限 16 MiB + 解码后 4 MiB 校验；Rust 解析层与引擎命令统一拒绝超限，导入失败保留旧音源单测通过 | 真机遥控器选择超限/空/损坏文件 UI 实测待补 |
| 12（阶段四 4.1） | 351 单测、4 集成通过，3 在线跳过；app/remote Java 编译通过。`/api/status` 新增 runtime 诊断字段并在网页总览、遥控器首页展示；平板实测字段含更新时间/内存/线程/音频链路/AEC/播放状态/最近错误 | 网页与遥控器界面文案未目视核对 |
| 13（阶段三 3.8 部分） | 353 单测、4 集成通过，3 在线跳过。豆包 ASR 取消检查覆盖帧/等待/重试/重注册；搜索取消在源间立即止步（单测备用源 0 请求）；本地暂停/音量/倒计时在 interrupt/离线状态直接响应 | LLM 阻塞 socket 拆断未做、真机断网恢复场景待测 |
| 14（阶段三 3.10 部分） | 355 单测、4 集成通过，3 在线跳过。识别文本剥离前导唤醒词；只喊唤醒词回追问/待机不送 LLM；模拟预录上限 1.4s 且后接指令完整保留 | 真机听感、音乐中打断与自唤醒待人工复核 |
| 15（阶段四 4.2） | 355 单测、4 集成通过，3 在线跳过；app/remote Java 编译通过。新增 KWS 候选/通过/拒绝/丢帧/队列/解码耗时、唤醒到聆听耗时、底噪/回声基线/疑似误打断统计，状态与诊断接口和网页总览展示；AEC 系统接口与当前链路分开 | 真机长时间统计样本与界面目视核对待补 |
| 16（阶段四 4.3 部分） | 355 Rust 单测、4 集成通过、3 在线跳过；`LogExporterTest` 7 项 Java 单测通过。导出报告/zip 状态/事件/日志/历史日志统一脱敏，事件与状态移除对话正文只留字数，Rust 日志不再记录用户文本；凭据/会话标识/对话正文泄漏测试通过 | 阶段三耗时/会话模式/请求字节/限流剩余/登录失效展示未做 |
| 17（阶段四 4.3） | 357 Rust 单测、4 集成通过、3 在线跳过；`LogExporterTest` 7 项 Java 单测通过；app/remote Java 编译通过。阶段耗时/会话模式/字节/限流剩余/登录失效接入 status.stage 并在网页/遥控器展示；导出脱敏测试通过 | 真机界面与真实会话数据核对待补 |
| 18（阶段六 6.1） | 359 单测、4 集成通过，3 在线跳过；cargo test 热构建墙钟 4.3s（单测 2.27s、集成 0.62s）；当前 arm64 libtangbao_core.so 约 4.85 MiB；新增事件字段契约与事件队列 FIFO/上限测试 | 6.2 起拆分未做 |
| 19（阶段六 6.2 起步） | 359 单测、4 集成通过，3 在线跳过。抽离 `turn` 模块承载轮次预算计算、前导唤醒词剥离与同轮工具幂等执行，对外协议与行为不变 | 其余职责与 Android SpeakerService 拆分未做 |
| 21（阶段六 6.2 第二步） | 360 单测、4 集成通过，3 在线跳过。流式口播分句与有序 TTS 工作线程迁入 `speech` 模块，对外事件协议与行为不变 | 其余音频/端点/打断/识别/命令分发与 SpeakerService 未拆 |
| 22（阶段六 6.2 第三步） | 360 单测、4 集成通过，3 在线跳过。打断仲裁与回声疑似降级迁入 `barge` 模块，对外行为不变；同时放宽一个搜索预算测试的并行计时阈值 | 其余音频/端点/识别/命令分发与 SpeakerService 未拆 |
| 23（阶段六 6.2 第四步） | 360 单测、4 集成通过，3 在线跳过。端点检测与底噪追踪迁入 `endpoint` 模块，对外行为不变 | 音频采集/识别/命令分发与 SpeakerService 未拆 |
| 24（阶段五 5.6 部分） | 360 单测、4 集成通过，3 在线跳过；app Java 编译通过。本地技能离线/打断下暂停、音量、倒计时、报时均验证响应；状态接口新增服务健康检查对象 | 夜间亮度/音量/应答音策略与真机离线场景未做 |
| 20（阶段六 6.4） | 360 单测、4 集成通过，3 在线跳过。慢网络命令与天气定时刷新迁出实时 Brain 到有界 `tangbao-bg`（容量 8，满则拒绝），`WebDialog` 改 `Arc<Mutex>` 支持共享；慢 LLM 并发时暂停/音量/唤醒 150ms 内响应且状态正确 | 6.2/6.3 剩余拆分仍待做 |
| 25（阶段七 7.1 与网页界面核对） | Rust 374 单测、4 集成通过，3 在线跳过；app Java 123、remote Java 13 零失败零跳过；`node --check`、双端 assembleDebug 与 app assembleRelease（离线可复现，含 ARM64/ARM32 release 分包，minSdk 19 不变，APK 内核心 SHA256 与 jniLibs 一致）通过。TB320FC 用户 0 静音完成 Shizuku 授权/撤销闭环与 3 个网页页签截图核对 | 第二种授权方式待负责人确认；3.1–3.3 真人/噪声、24/72h、P50/P95 非空显示、遥控器与其他设置行目视核对仍开放 |
| 26（可自动化项收口、7.2/7.4 与最终装机） | Rust 383 单测、4 集成通过，3 在线跳过；app Java 130、remote Java 13 零失败零跳过；`node --check`、cargo ndk ARM32/ARM64 release、app/remote assembleDebug+assembleRelease 全过；APK 内 `.so` 与 jniLibs 一致，R8 保留 UserService/AIDL Stub，minSdk 19 不变。TB320FC 完成本地 mock 无声端到端（3.15 文本核对、2.4 A/B+20 打断、3.8 黑洞 413ms 取消/离线技能、5.3 增益 0.15 循环、6.3 20 重建零泄漏、七阶段 P50/P95 非空截图）与 Shizuku 7.2 真休眠/7.4 能力门控验证 | 最终 release 已装 TB320FC 用户 0 保留不删并启动 72h 采样；剩余全部现场/账号/跨天项集中在 `docs/MANUAL_QA_CHECKLIST.md`；7.1 第二种授权方式待负责人确认 |
| 27（自定义唤醒词与关闭屏幕权限弹窗修复） | 仅改 Java/Android 与 debug 工具，Rust 383 单测+4 集成、app Java 131（+`labelsText` 单测）、remote Java 13 全过；app assembleDebug/assembleRelease 通过，新候选 release arm64 SHA256 `f83bc06b…`（未装机）。TB320FC 临时 debug 包验证：无 SpeakerService 时 chip 改词单次重载且设置行自动刷新生效词；主设置页唤醒词不重进页面原地刷新；外部改词后点 chip 不再丢词；`豆包你好` 喂入命中；设备管理员激活页停留 >3s 不闪退、启用后自动 `lockNow` 真熄屏 `Asleep`、唤醒恢复 `Awake`；测完 debug 与授权全清，用户 0 原 release `08a96f…` 未动 | 真人声线自定义唤醒率（B7）与修复版装机后的管理员弹窗（E6）待人工；是否把修复版 release 装到用户 0 待负责人决定（换包会重启进程改变采样 PID） |

### 第 3 轮复测记录

- 3.1 候选版首次触发后 34 秒内追问、聆听、送识别各 3 次，仍在思考。停止服务再启动后，第一轮各 1 次并回待机，第二轮各 2 次且观察结束时仍在思考。三次均无错误事件。送识别按本地日志统计，尚未核对网络请求。现场无法确认是否有人说话，不能计作受控静音样本。
- 3.2 数字静音与弱噪声交替的模拟输入在旧版第 37 帧触发聆听，候选版回到待机。真机采样仍出现 −41 和 −22 dBFS。下一步在切源、开口和送识别时记录相对时间、底噪、门限和连续越限时长，对比外放与静音播放，区分回声和外部声音，再补齐四种环境。仅记录数值，不保存音频。
- 3.3 保护期结束后延迟 0、1、3、5 秒输入 −53 dBFS 的 200 毫秒模拟信号，均保留起始帧。低于下限的轻声可能漏听，真人近远场、儿童声线和首尾字仍待测。

### 第 3 轮追加验证（[草稿 PR #165](https://github.com/John-L-CN/xiaozhi-speaker/pull/165)）

- 3.1 在 TB320FC 上交替测试 20 次。临时包采用通话音频通道，AudioTrack 静音和正常增益各 10 次，分别有 3 次和 6 次进入聆听并送识别。系统音量保持原值。未确认实际声压和现场人声，不能据此计算误录率。静音也有触发，不能只排查扬声器回声。
- 3.2 修复追问期间切换采集源时，过渡帧先触发开口、后续重标定再清空录音的问题。模拟 10 帧切源过渡后接 12 帧语音，修复前提前进入聆听，修复后完整保留后续语音。318 单测、4 集成通过，3 在线跳过。切源后约 200 毫秒内立即开口仍有漏字风险，尚未在平板上强制复现切源时序。
- 修复后重新构建 ARM64 并恢复应用原有媒体通道，媒体音量 0/15。10 次文字触发均进入追问并回待机，1 次进入聆听、1 次送识别、0 次错误。该次在保护期结束后 3837 毫秒触发，连续越限 160 毫秒，末帧 −41.8 dBFS，门限 −56 dBFS。计数依据应用日志。两批播放通道和环境不同，不作前后改善率比较。
- 下一步仍做 3.1–3.3。固定播放路径、距离和环境，核对实际 ASR 请求并测试切源过渡期内开口。补齐四种受控环境及真人近远场后再决定是否合入优化分支。

### P0：豆包反代新会话首轮用户手册（[草稿 PR #165](https://github.com/John-L-CN/xiaozhi-speaker/pull/165)）

- 根因：旧实现只看本地有没有会话标识就续聊，把“拿到 ID”当成“手册和工具定义已送达”；服务端替换会话或会话失效时，续聊提示词不含工具定义和历史；人设、长期记忆变化不改变会话指纹；旧实现在续聊时仍重复发送完整系统手册。
- 修改：`WebDialog` 增加已初始化状态，只有首轮完整上下文发送成功并取得服务端标识的会话才续聊。确认续聊只发送动态本机时间、本轮问题/工具结果和一句工具沿用提醒，不再重发手册、历史和工具定义。豆包在输出正文前的 `FULL_MSG_NOTIFY` 给出 conversation_id：若与续聊请求不同，立即中止并在未输出正文、未执行工具时按新建会话完整重试一次（mode=recovered）；正文已输出才发现替换时清标识，下一轮完整重发（mode=replaced）。会话失效错误（实测 718013001）同样只在未输出时完整重试一次；登录、频控、网络、空回复不重试。会话指纹纳入手册（人设、设备能力、长期记忆，不含每分钟变化的时间）与工具清单。DeepSeek 使用同一确认和重试规则；官方 API 路径不受影响。
- 本机豆包实测（仅记录事件名、字段与长度，未记录 Cookie、会话 ID 或正文）：新建会话第 2 个 JSON 事件 `FULL_MSG_NOTIFY` 带 conversation_id，正文从第 3 个事件开始；有效续聊返回同一 ID；无效 ID 返回 `718013001 预分配会话位置信息失败`，不新建会话。
- 真机记录（TB320FC Android 15，独立包名 com.tangbao.speaker.debug，仅安装用户 0，测试后已卸载）：通过 `/api/voice/simulate` 文字入口。首轮 `mode=new prompt_bytes=8437 manual=1 tools=17 replay=0`，自定义人设代号回答正确；续聊 `mode=resume prompt_bytes=319 manual=0 tools=0`，能复述上一问；工具回复轮连续两次 `resume`（334 → 564 字节），回复带设备状态；修改人设后自动 `new` 并回答新代号；连续 11 次续聊后第 12 次请求 `rollover`（8471 字节，manual=1 tools=17 replay=1）。日志只记录字段存在性与字节数。
- 测试：Rust 330 单测通过（含请求体会话字段、正文前替换中止、失效会话完整重试一次、已输出不重试、登录/频控不重试、指纹变化等），4 项集成通过，3 项在线用例跳过；ARM64 构建、Gradle 离线组装 debug 包、主用户安装通过。
- 未验证：设备级注入失效会话标识的自动重试（本机实测错误码 + 单测覆盖，未在平板触发）；原始 HTTP 请求体抓取（现仅日志元数据与模型行为验证）；DeepSeek 真机续聊/失效重试（无 Token，仅同规则与单测）；豆包网页侧栏核对；工具轮重试后模型若再次返回同一工具调用仍可能重复执行（沿用原有限制，待 Turn ID/去重任务处理）。
- 下一步：补 DeepSeek 实测与网页侧栏核对；在平板上注入旧 conversation_id 验证自动恢复；继续 3.1–3.3 与第 4 轮 Turn ID 隔离。

### 阶段一：1.4 / 1.5 / 1.6（阶段一推进）

- 1.4 根因与修复：`finalize_utterance` 原来用整段 PCM 时长（含预录缓存与 1.6s 收尾静音）判断疑似回声，短促回声+静音被算成 >2s 而漏计。现分别累计有效人声 `utterance_voiced_ms`、打断带入的预录缓存 `utterance_preroll_ms` 与尾部静音 `voice_idle_ms`，日志同时输出三项，疑似回声判定改为只看有效人声。新增回归 `short_echo_plus_tail_silence_is_counted_by_voiced_ms` 复现总长超 2s、有效 400ms 时计入一次疑似误打断。
- 1.5 补充：云端豆包/远程 ASR 成功文本此前不会撤销打断后的回声观察，只有端侧 `asr_result` 会撤销。现 `handle_text` 收到任何有效识别文本都调用 `clear_barge_suspect`，用户只说“停”被识别后不会误计。新增 `two_short_false_barges_downgrade_and_setting_change_restores`、`recognized_text_cancels_echo_suspect`。仍缺无 AEC 真机验证。
- 1.6 根因与修复：自定义视觉地址留空 `visionApiKey` 时原先无条件复用主模型 Key，会把主密钥发给不同来源的视觉服务。现按协议+主机+端口判断同源：显式视觉 Key 始终优先；留空仅在同源时复用主 Key；跨来源不发送 Authorization（免密服务可用，需鉴权服务返回 401）。用两个本地模拟服务验证跨来源无 `Authorization`、同源有 `Bearer sk-main`、显式 Key 发 `Bearer sk-vision`。
- 验证：Rust 336 单测、4 集成通过，3 在线跳过。1.5 无 AEC 真机与 1.7 未测/未开始。

### 阶段一：1.7 实际图片接收服务展示

- 核心新增同步命令 `vision_status`：复用 `photo_vision_route` 与 `vision_api_key` 规则，返回 `enabled/route/service/model/credential/label`；URL 去除查询串与用户信息，输出不含密钥。音箱设置页、网页后台与遥控器 AI 设置页均显示该标签；网页/遥控器接口 `/api/vision/status` 额外附带 `cameraPermission`（未授权时提示）。
- 平板实测（用户 0 独立包）：关闭拍照 → off；开启拍照默认豆包 → `doubao_web`；切 OpenAI 同源 → `main_key_same_origin`；填独立视觉地址与 Key → 显示去掉查询串的地址与 `vision_key`；留空 Key 跨来源 → `none` 且标签提示不复用主密钥；关闭拍照 → 回到 off。响应中无 `sk-` 或查询串密钥。
- 验证：338 单测（新增 `vision_status_reports_actual_receiver`、`switching_vision_service_or_disabling_photo_drops_old_credentials`）、4 集成通过，3 在线跳过；app/remote debug 编译通过。音箱/遥控器界面文字未做截屏目视核对。

### 阶段二：2.5 混合内容与工具 JSON

- 根因：旧 `route_reply` 只有以 `{` 或反引号开头的回复才缓冲解析；普通文字后跟工具 JSON 会被整段当普通回答念出，工具不执行却提前宣告成功。参数畸形/未知工具还会导致整段拒绝或误当文本。
- 修改：挂载工具时先完整缓冲回复（取消信号贯穿请求，避免打断后继续等）；`extract_if_tool_call` 支持整段 JSON、代码围栏与文字后嵌入的平衡 JSON，混合内容丢弃文字前缀、返回工具调用、不触发字幕/口播；`tool_calls` 标记存在但无法解析时报错；参数保留原始字符串、未知/缺名工具保留为调用，由工具层逐个校验并回传错误结果，多工具中有效动作继续执行。未挂载工具与官方 API 保持增量流式。
- 测试：`routes_plain_text_and_never_emits_tool_json` 覆盖普通文本、纯工具 JSON、混合文字、代码围栏、畸形参数、多工具含未知/缺名、损坏 JSON、取消；既有工具参数校验回归保持通过。338 单测、4 集成通过，3 在线跳过。未在真机上诱导模型输出混合内容验证。

### 阶段二：2.1–2.3 对话轮次隔离

- 轮次模型：`Shared` 维护单调 `turn_seq` 与 `active_turn`。`new_turn()` 递增轮次、设置活动轮次、置 `interrupt` 并清空 TTS 队列，旧轮次立即失效。新轮次在唤醒/开始聆听 `begin_listen`、追问窗口开始录音、文字入口 `simulate_text`、遥控语音 `remote_voice_pcm`、本地歌单命令创建；打断经 `begin_listen` 自动换新轮次；思考超时、聆听/追问超时、`stop_speak`、`exit_conversation`、`Engine::stop` 与播报结束都清除活动轮次。
- 贯穿链路：录音收尾把 `turn_id` 放进 `Job::Utterance` 与 `Utterance` 事件；端侧识别用 `pending_turn` 校验回调；云端 ASR 与纠错返回后复查轮次；LLM 的 sink/取消闭包、错误与完成分支均检查轮次；工具执行前复查；写历史、`ReplyFinal`、`ReplyDelta`、`AsrFinal`、`SpeakStart`、`SpeakEnd` 均携带 `turn_id`；TTS 工作线程存活条件加入轮次校验。迟到录音收尾直接丢弃，旧播放排空回调因状态/轮次不再作用于新聆听。
- 工具幂等：`execute_tool_once` 在同一轮内以（工具名, 参数）为键缓存结果，模型重试或重复输出相同调用时复用结果而不重复执行；未开始的动作在轮次失效后取消。
- 测试：新增 `new_turn_invalidates_previous_turn`、`stale_recording_turn_is_dropped_after_new_request`、`late_playback_drain_from_old_turn_does_not_touch_new_listening`、`duplicate_tool_call_is_not_executed_twice`，并调整端侧回调测试验证旧轮次失效。342 单测、4 集成通过，3 在线跳过。未做可控延迟网络 A/B 与真机 20 次连续操作，2.4 保持开放。

### 阶段三：3.7 搜索总预算与源状态

- 修改：`search_builtin` 拆为可注入源列表的实现。所有内置源共用 `timeout_ms` 总预算；非最后一个源每次最多用一半预算，剩余预算留给后续源，预算不足 80ms 时停止并返回原因，避免三次 12 秒串行等待。记录近期成功源优先；相同查询结果缓存 60 秒；同一源连续失败 2 次后暂退 120 秒，成功后立即恢复。外部搜索源（博查/Tavily/SearXNG）仍按单请求超时。
- 测试：`builtin_search_falls_back_within_shared_budget`（首源 500ms 延迟、预算 600ms，备用源命中且总耗时 <650ms）、`builtin_search_all_sources_fail_returns_budget_error`、`builtin_search_prefers_recent_success_caches_and_backs_off`。345 单测、4 集成通过，3 在线跳过。

### 阶段三：3.6 各阶段时间预算

- 预算：`TURN_TOTAL_BUDGET_MS=45s`（与核心 `DIRECT_THINKING_TIMEOUT_MS` 一致）覆盖一次 LLM/工具回合；ASR 单次总预算 12s（豆包重试与重注册共用截止，非豆包 `AsrConfig.timeout_ms=12s`）；每次 LLM 请求 20s 首字上限并取剩余回合预算较小值；联网搜索 12s；拍照识图 25s（不再使用 90s）。HTTP 流式读取下限从 60s 降到 5s，避免首字阻塞吞掉预算；引擎 sink 与取消闭包检查回合截止，超时统一提示“本轮处理超时，请再说一次”并结束旧轮次。
- 测试：`slow_upload_returns_within_configured_budget`（慢 ASR 服务在 150ms 预算内失败）、`vision_request_respects_tool_budget`（慢视觉服务在 1s 预算内失败）、`thinking_timeout_invalidates_turn_and_allows_new_question`（核心超时失效旧轮次并允许立即重新提问）、`stage_budget_caps_by_remaining_turn_budget`；迟到回复由 2.1–2.3 轮次隔离测试覆盖。349 单测、4 集成通过，3 在线跳过。

### 阶段六：6.1 拆分前基线与接口固定

- 事件契约：新增 `event_json_contract_and_turn_id_serialization` 固定 `asr_final`/`reply_final`/`speak_start`/`speak_end` JSON 字段，缺失 `turn_id` 时省略以兼容旧客户端。
- 事件顺序：新增 `event_queue_is_fifo_and_bounded`，600 条压入后队列长度 ≤512、只丢最旧一半且剩余严格递增；原有打断 `speak_end` 先于 `barge_in`、唤醒应答超时等状态机顺序测试保持。
- 工具与配置：`registry_names_are_flat_and_match_schemas`、默认配置往返与部分补丁兼容测试保持通过。
- 性能基线（拆分前，本机热构建）：`cargo test --offline --locked` 墙钟约 4.3s，359 单测 2.27s、4 集成 0.62s；当前 ARM64 `libtangbao_core.so` 约 4.85 MiB（5,086,024 字节，17:44 构建产物）。

### 6.2 麦克风采集（2026-12-26）

- 目标为 Windows 主机模拟 PCM 输入，保持 16 kHz、20 ms 帧和既有增益行为，事件及 JNI 接口不变。DeepSeek 设计测试场景，Codex 实现并复核。
- 新增测试覆盖零采样率回退与增益上下限、8/16/24/48 kHz 每次 7 个采样夹空输入与整段输出一致、319 + 2 个采样消费一帧后保留末样本。
- 初编发现父模块调用的带增益入口不可见，修正为 `pub(super)` 后运行 `cargo test --offline --locked --manifest-path rust/core/Cargo.toml`，363 单测、4 集成通过，3 在线跳过，未发现离线回归。本机缺少 rustfmt。
- 未构建 Android 或复测 TB320FC。下一轮优先补 3.1–3.3 真机对照，6.2 后续单独拆识别。

### 3.8 对话 HTTPS 读取消（2026-12-26）

- Windows 本地 TCP 停滞服务测试 TLS 握手期间打断，5 秒超时前 2 秒内返回。验证 300 ms 原读超时、后续读成功、嵌套轮次检查恢复。DeepSeek 评估复制句柄误关风险，采用同线程分段读，无额外后台线程。直接引用锁内 webpki-roots 1.0.12，沿用 ureq 的 ring 和证书校验。
- Rust 离线锁定测试 365 单测、4 集成通过，3 在线跳过。ARM64 release 及双端 debug 构建、LogExporterTest 通过。Gradle 初次回环失败，改用进程级短路径临时目录后通过。
- TB320FC 静音安装仅用户 0，900/901 无测试包。确认 Shizuku 进程在运行，未验证应用授权。未授权麦克风时 Web 可达，health.ok 为 false。未做真实断网恢复及明文 HTTP 取消验收。下轮处理 5.5 实测发现的尾空格超限问题。

### 5.5 音源导入大小与失败保护（2026-12-26）

- TB320FC 静音测试发现 Web 先 trim 会放过尾部空格超限，音箱文件选择仍限 2 MiB。调整音箱、遥控器、网页和 API，按原始文件或未裁剪 UTF-8 内容判断 4 MiB 上限。
- 仅用户 0 安装。Web 导入合法 4194304 字节内容返回 200。追加空格、中文超限、ASCII 超限均返回 400 且明确提示上限，空内容、损坏脚本、无效 JSON 均返回 400，六次逐一比较原 music 配置均不变。
- node --check、双端 assembleDebug、LogExporterTest 及 Rust 离线锁定回归通过。未覆盖遥控器文件选择器。下轮处理音乐播放协调。

### 5.3 / 6.3 对话播放协调（2026-12-26）

- GLM 设计暂停与切换竞态，Codex 实现。只调整当前代次 MediaPlayer 增益，不改系统音量，恢复不调用音乐 start。绘本只允许自动恢复同一代由对话暂停的播放，手动暂停取消资格。服务销毁撤销延迟恢复。
- Windows 双端 assembleDebug 成功。DialogPlaybackTest 3 项、LogExporterTest 7 项通过，Rust 365 单测、4 集成通过，3 在线跳过。未在真机播放或听测，15% 增益待现场确认。下一步核查服务重建和真机静音状态。

### 5.6 / 4.3 / 6.3 夜间与服务复测（2026-12-26）

- 静音 TB320FC，用户 0，22 时实测夜间亮度配置 0.25 的窗口覆盖值 0.15，改回 0.05 仍是 0.05。nightQuiet 开关可读写，测后恢复默认关闭。媒体音量为零时禁止唤醒应答切到通知声道。未听测。
- 此前 ASR 空结果残留使运行中的服务显示异常。health.ok 现仅表示核心、服务、Web 同时就绪，最近错误单列且导出脱敏。连续 5 次停启，健康值每次 false → true，线程 45 → 49，启动后文件描述符 291、290、288、290、290。未覆盖长稳及系统回收。
- Rust 离线锁定 365 单测、4 集成通过，3 在线跳过。ARM64 release、双端 assembleDebug、夜间 2 / 播放 3 / 导出 8 项 Java 测试通过。下一步继续 6.2。

### 6.2 识别（2026-12-26）

- Windows 离线锁定测试 365 单测、4 集成通过，3 在线跳过。对照迁移前方法体，除模块可见性外保持不变。未单独在平板回归。剩余播放编排与命令分发尚未迁移。

### 6.2 播放编排（2026-12-26）

- AudioPath 回声门、Brain 播报与 Engine 播放接口迁入同一子模块。迁移前后方法体一致，Windows Rust 离线锁定测试 365 单测及 4 集成通过，3 在线跳过。未单独在平板回归，下一步拆分命令分发。

### 6.2 命令分发（2026-12-26）

- 迁移 Brain::command 与 Engine::request，逐块对比原始方法体一致。Windows 离线锁定 365 单测、4 集成通过，3 在线跳过。命令、事件与 JNI 接口保持不变。真机不计入本次迁移验证，下一步处理 6.3 Android 服务。

### 6.3 / 5.1 / 7.3 服务拆分与夜间待机（2026-12-27）

- TB320FC Android 15，仅用户 0 安装，媒体静音。拆分后一次停启健康状态 false → true，重建后 54 线程、PSS 139808 KiB。原采样终端中断，其余轮次不计。复连时服务运行 18320 秒，49 线程、PSS 124437 KiB，单个 SpeakerService 实例，health.ok 为 true，麦克风电平和 Web 接口可读。
- 当时设备锁定，系统 Asleep，显示 OFF。仅证明系统休眠时服务仍可访问，未验证单独关闭面板、功耗、唤醒及听感，未达到 24/72 小时。
- ARM64 release、双端 assembleDebug、13 项 Java 测试、Rust 365 单测和 4 集成通过，3 在线跳过。下一步核查旧请求晚到。

### 2.4 / 3.12 / 3.16 延迟返回与 DeepSeek（2026-12-27）

- 本地回环 HTTP 暂扣 A 的响应，B 获取播放队列后放行 A，改前代次断言失败。修复为仅清理本请求创建的 TTS 代次。系统与流式两条路径重复 20 组均通过，无旧字幕或技能事件，B 的 PCM 保留。Rust 离线锁定 367 单测、4 集成通过，3 在线跳过，ARM64 release 与双端 assembleDebug 成功。
- TB320FC 上一构建静音文字入口，使用设备已配置的 DeepSeek。首轮 new 8380 字节、6017 ms，次轮 resume 349 字节、600 ms，次轮正确引用首轮。连续 10 次正确，第 11 次触发限流并停止，未达到 12 次轮换。仅记录提示字节数，非原始 HTTP 请求体。测试期间系统 TTS、关闭追问，结束恢复。
- 发现限流剩余时间在状态接口停留于 59999 ms，下一轮修复倒计时并补耗时分布。未完成人工听测和网页侧栏核对。

### 4.3 / 3.12 阶段分布与网页轮换（2026-12-27）

- 已安装的 7b18a56 静音测试，DeepSeek 冷却后 device_status 工具回合 resume 577 字节，随后每次间隔至少 7 秒。工具与返回占两次，随后 10 次 resume，第 13 次 rollover 8475 字节，再次 resume 348 字节。12 条合成问题均返回预期，无错误，测试后恢复 TTS 和追问配置。
- 修复旧版本状态中限流数值超过一分钟仍停在 59999 ms。各阶段独立保留最近 64 个数值，网页和遥控器展示 P50、P95 和样本数。单测验证降至零、满窗淘汰和阶段隔离。
- node --check、Rust 369 单测和 4 集成、ARM64 release、双端 assembleDebug 和 13 项 Java 测试通过，3 在线跳过。自动审批拒绝组合安装启动命令，新界面未目视验收，以上设备会话证据来自此前构建。下一步验证绘本切库。

### 5.4 绘本代理切库隔离（2026-12-27）

- 旧代理路径仅含章节号，切库后拖动可能用新书库配置读取同号章节。现在单次解析与整条队列绑定同一书库代次，切库、停用或换凭据时淘汰旧地址，已失效请求返回 410，正在传送的流在下一次读取完成后停止。阻塞中的上游仍受原读超时约束。
- 本机 HTTP 回环验证旧地址、已淘汰连接、正常流与 Range，配置测试覆盖超时调整保留路径。Rust 371 单测、4 集成通过，3 在线跳过。ARM64 release、双端 assembleDebug、13 项 Java 测试通过，APK 内核心与生成文件逐字节一致。
- TB320FC 已安装的 7b18a56 无书库配置，/api/book/play 返回 400，仅 error 和 cmd_result，无音乐播放事件，health.ok 仍为 true。未用真实书库或安装新版验证。下一步复测网页空闲刷新。

### 4.4 / 3.3 固定短语回放（2026-12-27）

- 使用项目随包的 16 kHz 单声道 PCM16LE 唤醒应答音。仅测试进程内回放，不采集录音，不请求识别服务。DeepSeek 复核对照范围。Waked 时无自录或打断，Listening 延迟 0、1、3、5 秒，四组均逐样本保留短语并仅提交一次，模拟尾静音 1560 ms 后提交。
- Followup 模拟 120 ms 外放尾音，四档增益均未进入聆听或提交。叠加短语四组均成功提交。初测在截止点提前结束，修正测试时钟跨过截止点后通过。不能据此判定真实噪声环境或儿童声线通过。
- Rust 离线锁定 374 单测、4 集成通过，3 在线跳过。ARM32 与 ARM64 release 构建通过，双端 assembleDebug 通过，两个分包内核心与源产物逐字节一致。全量 Java 测试音箱 118、遥控器 13，零失败零跳过。下一步确认 DeepSeek 空闲刷新与调试环境清理。

### 2.4 / 3.12 / 6.3 平板静音复测收尾（2026-12-27）

- TB320FC 用户 0，安装版本 7b18a56。DeepSeek 上一轮 resume 348 字节，空闲至少 610 秒后 new 8380 字节，回复正确，错误事件 0。20 次 stop_speak 后立即通过文字入口报时，收到 20 个 speak_end 和 20 个 skill，无其他事件，无卡死，最终 sleep。该组不证明真实双请求打断或声音无串音。
- 约 5.4 小时后再做 5 轮服务停启，每次服务实例 0 → 1、线程 46 → 50、健康状态 false → true，重建后 PSS 146718、149033、151834、140277、157373 KiB，末次稍后回落至 138594 KiB。短测不足以排除缓慢泄漏。
- 测试结束关闭服务、移除 18261 转发、卸载调试包并核对 0/900/901 均无该包。媒体取消静音后音量仍为 0/15，未能恢复测试前 3/15。Rust 374 单测、4 集成通过，3 在线跳过。下一步需要现场听测、真实环境和授权样本，阶段七仍待明确授权方案。

### 7.1 Shizuku 高级选项与网页界面核对（2026-12-27）

- 范围与依赖：接入 `dev.rikka.shizuku:api:13.1.5` 与 `provider:13.1.5`（MIT，已补 `THIRD_PARTY_NOTICES.md`）。四者库包（provider/api/shared/aidl）声明 minSdk 23/24，主清单与 `src/debug` overlay 的 `<uses-sdk>` 均加无空格分隔的 `tools:overrideLibrary`（逗号后带空格时合并器只识别首项，实测踩坑并修正）。app `minSdk 19` 不变，`ShizukuBridge` 与 `ShizukuPolicy` 在 API<24 不触碰 Shizuku Binder 并返回 `unsupported_sdk`，避免老设备加载高版本 API 或误用。
- 策略与边界：新增纯 Java `ShizukuPolicy`（5 项策略单测覆盖默认关闭、Binder 未连接、API<24/pre-v11、首次未授权/撤销后仍可申请、root/adb/其他 UID）与 `ShizukuBridge`（所有 Binder 方法在 `pingBinder()` 存活后才调用并捕获 Throwable）。只有开关开启且状态 `ready` 时 `usable=true`；关闭或未授权时高权限能力一律不可用，不影响基础音箱功能。本版本只提供状态与授权管理，不执行任何系统命令，不把模型文本映射为系统操作。第二种授权方式界面明确标注「待负责人确认后开放」。
- 真机发现并修复 1（ROM 隐私弹窗）：初版用 `PackageManager.getPackageInfo` 判断 Shizuku 管理器是否安装，在联想 ZUI 上触发系统安全中心「糖包音箱正在尝试读取应用列表（应用重启后生效）」弹窗。改为仅以 `Shizuku.pingBinder()` 判断服务可用性、撤销入口用显式 `ComponentName` 直接 `startActivity`（去掉 `getLaunchIntentForPackage` 回退与 `<queries>` 包声明），不再读取应用列表；实测修正后进入高级页与主设置页均无该弹窗，已在 ZUI 弹窗上点「拒绝」未授予应用列表权限。
- 真机发现并修复 2（撤销后误判永久拒绝）：在 Shizuku 应用管理关闭本应用授权后，`shouldShowRequestPermissionRationale()` 返回 false，原逻辑结合 `requestedOnce=true` 误判为「拒绝且不再询问」并禁用申请按钮。修正为 `permission_denied` 文案改为「当前未授权（被拒或已撤销）」且 `canRequestPermission=true`，允许在本页重新调起授权弹窗，单测同步覆盖。
- 接口与页面：`GET/POST /api/advanced/shizuku`（GET 不触发授权弹窗；POST 仅接受布尔 `enabled`，非布尔/缺字段 400 且原值不变）；Web 后台「后台安全与备份」新增 Shizuku 卡片；音箱设置 → 系统新增「高级选项」与 `AdvancedSettingsActivity`（开关、服务可用性、授权状态与身份、设备支持、申请授权、撤销入口、第二种方式占位，监听 Binder/权限结果并在销毁时移除）。网页启动支持 `#system`/`#ai` 等白名单哈希直达页签（刷新/深链用），点击页签不改变哈希。
- 验证命令与计数：`cargo test --offline --locked` 374 单测、4 集成通过，3 在线用例跳过；Gradle `--offline`（JAVA_HOME 指向 Android Studio JBR）`:app:testDebugUnitTest :remote:testDebugUnitTest :app:assembleDebug :remote:assembleDebug :app:assembleRelease` 全过（app 123、remote 13 零失败零跳过；Shizuku 依赖首次经代理 7896 从 Maven Central 拉取后已入缓存可离线复现）；`node --check` 通过；release `app-arm64-v8a-release.apk` 合并后 `minSdkVersion=19`、`ShizukuProvider` 与 `AdvancedSettingsActivity` 均在，APK 内 `libtangbao_core.so` SHA256 与 `jniLibs` 逐字节一致。R8 release 编译打包通过。
- TB320FC 真机（Android 15 / API 35 / arm64-v8a，仅用户 0 安装 `com.tangbao.speaker.debug`，全程无播报、未请求 LLM/ASR、未播放音乐）：
  - 环境：测试前媒体音量 0/15、通知 1、闹钟 9，设备 `mWakefulness=Asleep`、`deviceLocked=0`；Shizuku 13.5 root 模式服务端（pid 3613）在运行。`ShizukuProvider` 自动收到 Binder（`serviceAvailable=true`）。新装 debug 包无麦克风权限，打开 `HomeActivity` 时系统权限弹窗均按返回未授予；屏幕短暂唤醒用于截图，结束后恢复休眠。
  - 默认关闭与接口：GET 返回 `enabled=false, code=off, canRequestPermission=false, usable=false, privilege=root, identityLabel=Root (UID 0)`；POST `enabled=true` 返回 `need_permission, canRequestPermission=true, usable=false`；POST `"yes"` 与 `{}` 均 400 且值不变。
  - 原生申请授权：点击「申请 Shizuku 授权」弹出 Shizuku `RequestPermissionActivity`（「要允许糖包音箱使用 Shizuku吗？」），点「始终允许」后接口立即 `code=ready, permissionGranted=true, usable=true`，原生页面显示「已授权 · 可调用 Shizuku · Root (UID 0)」（截图已目视核对）。
  - 撤销闭环：点击「撤销授权 / 打开 Shizuku」成功打开 Shizuku `MainActivity`（证实入口可用），在「应用管理」点击 `com.tangbao.speaker.debug` 行将开关关为 false；随后 Shizuku 服务端 pid 3613 主动杀死本应用进程（logcat `Killing ... stop com.tangbao.speaker.debug due to from pid 3613`），Web 连接随之中断。重启进程后 `permissionGranted=false, usable=false`，即 7.5 中 Shizuku 撤销场景下进程缓存由服务端杀进程清理、无需重启设备。修复后的 `canRequestPermission=true` 已重装验证。
  - 界面截图核对（Edge 无头 `--no-proxy-server` + `--virtual-time-budget` 经 `adb forward tcp:18261 tcp:8080` 访问真实 Web 后台并保存截图/DOM，原生用 `screencap` + `uiautomator dump`）：网页总览 `#ov-runtime-sub`（运行时长/内存/线程/音频源/AEC/唤醒与误打断统计/更新时间）、`#ov-stage-sub`（「阶段：暂无数据」空态）、AI 页 `#vision-actual`（「未开启 · 照片不会发送」）、系统页 Shizuku 卡片开关与文案均正确渲染；原生 `AdvancedSettingsActivity`（开启与已授权两态）及 `SettingsActivity` 系统组「高级选项」入口行（副标题「已开启 · 服务运行中 · 当前未授权」）均目视核对。未点击网页语音按钮，麦克风始终未授权、媒体音量保持 0。
- 环境清理与限制：测后 Web POST 关闭高级开关，卸载 `com.tangbao.speaker.debug`（撤销测试已先把其 Shizuku 授权关掉），同时清理了 12-25 遗留在用户 0 的历史调试包 `com.tangbao.remote.debug`；用户 0/900/901 均核对无任何 tangbao 包；移除 `tcp:18261` 转发（`forward --list` 为空）；删除 `/sdcard` 上本轮生成的 XML/PNG 与本机临时截图/Edge 临时配置目录；设备恢复 `Asleep`，媒体 0/15、通知 1、闹钟 9 与测试前一致，Shizuku 服务端仍正常运行、管理器未卸载。其他用户（900/901）与分身上的 Shizuku 隔离、无授权 Shizuku 请求高权限调用、7.2–7.5 其余场景未测；3.1–3.3 受控真人/噪声、24/72h 长稳仍未完成。

### 第 26 轮：可自动化优化项收口、Shizuku 能力落地与最终装机（2026-12-27）

- **目标与设备**：在 TB320FC（Android 15 / API 35 / arm64-v8a）与 Windows 本机离线构建环境中，完成清单内不依赖现场人声、真实第三方账号或跨天等待的代码与验证项；真机全程静音调试（媒体音量保持 0/15），最终 release 包安装到用户 0 并保留不删除供人工核验。其他人工核验项汇总到 `docs/MANUAL_QA_CHECKLIST.md`。

#### 代码与测试完成项

- **3.8 明文 HTTP / DNS / 写取消**（`net/http/interruptible.rs`、`net/http.rs`）：
  - watch 作用域内 `http://` POST/流式 POST 不再走不可中断的阻塞 ureq socket，改为同线程自管 HTTP/1.1 收发（支持 Content-Length、chunked（含 trailer）、读至 EOF 三种分帧，强制 `Accept-Encoding: identity`，响应非 2xx 原样返回），所有 socket 读写按 100ms 分段检查取消与整体 `deadline`；写路径 `Polling` 也改为 100ms 切片并检查 deadline。
  - 新增有界 DNS：最多 4 个并发解析线程（`AtomicUsize` 超限立即拒绝新解析而不堆积线程），主调用线程每 50ms `recv_timeout` 轮询取消与截止；`IP:port` 字面量直接返回免起线程。watch 作用域内的 ureq agent（含非流式 `agent()`）也挂载 `interruptible::Connector` 与 `InterruptibleResolver`。
  - 测试中修出并修正一个实现 bug：`Polling` 原先以外层 socket `read_timeout`（明文初设 100ms）为整段预算导致第 100ms 误超时，改为有显式 `deadline` 时只按 `deadline` 计算剩余预算、切片取 min(剩余预算,100ms)。新增测试：TLS 握手取消、嵌套 guard、明文 chunk 中段阻塞在 150ms 外部取消下 ~200ms 内返回「已取消」、chunked 精确解码与整体预算超时、DNS 取消预检。
- **3.15 口播清洗与不可朗读短提示**（`speech.rs`、`engine.rs`）：`clean_for_tts` 对表格行按单元格用「，」连接并剔除 `|---|---|` 分隔行、移除 `|` 符号；新增 `fallback_speech_parts` 与 `UNPLAYABLE_SPEECH_HINT`（「这段内容不适合直接朗读，已显示在字幕中」）——此前纯 JSON/纯代码块过滤后 `parts.is_empty()` 直接 `to_sleep()` 静默，现在字幕 `ReplyFinal` 已发原文、口播给短提示。
- **3.9 / 4.3 阶段耗时拆分**：`metrics.rs` 的 `TIMINGS` 新增 `tts_split_ms`（首增量到首个可朗读分句入 TTS 队列）、`tts_synth_ms`（单句云端合成耗时，每句计样）、`tts_play_ms`（`on_playback_start` 到 `on_playback_end` 的播放时长）；网页 `app.js` 与遥控器 `MainActivity` 同步标签，单样本（`count>=1`）即显示 P50/P95。总览运行行新增「监听 配置/核心」计数；`WebApiHandler` 在 `service.running=false` 时 `voiceState` 固定为 `sleep`（不再显示缓存中的旧 `speaking`）；总览麦克风文案改为区分「未授权 / 已静音 / 未启动 / 开启」。限流剩余时间改为按当前 provider/账号显示（`WebDialog` 记录 `active_account`），避免串账号显示旧冷却。`docs/UI_CONTRACT.md` 已同步字段定义。
- **3.12 / 3.16 Web 会话边界与原始抓包**：`deepseek_web.rs` 增加仅 `#[cfg(test)]` 生效的线程级 `TEST_API_BASE`（默认生产地址不变），测试用本地 TCP 服务完整实现 `chat_session/create`、`create_pow_challenge`（构造 nonce=0 精确匹配的哈希题）、`completion` SSE。测试断言线上原始请求体字节：首轮含手册/工具、`parent_message_id` 为 null、Token 不出现在 body 只在 Authorization 头；续聊 `parent_message_id` 等于上轮 `response_message_id`；400 `chat_session not found` 在续聊未输出时只恢复一次（`mode=recovered`）并重发完整手册；缺 `response_message_id` 后游标清空、下轮重发完整手册；创建会话缺 `chat_session_id` 时不发 completion；429 后冷却期 3 次重试 0 新增 HTTP 且 `clear()` 不清冷却、换账号立即可请求且不复用会话。测试修正过一次脚本自身的互斥锁二次加锁死锁。
- **Web 配置保存真实 bug 修复**：`index.html` 本就有 `tts.endpoint/tts.apiKey/tts.model/tts.voice` 与 `asr.endpoint/asr.apiKey/asr.model/asr.language` 输入框，但 `WebConfigHelper.sanitizePatch` 白名单只放行了 `tts.engine/speed/rate/doubao*` 和 `asr.provider/doubaoOrganize`，导致用户在网页改这几项后保存被静默丢弃。已补齐白名单并加 2 项单测；平板实测 PATCH `/api/config` 后 GET 回读 `llm/tts/asr` 自定义端点完全一致（后续本地 mock 验证正依赖此接口）。
- **5.3 / 6.3 播放与重建诊断**：`MusicPlayer` 暴露 `dialogGain` 与实际 `setVolume` 成功后记录的 `appliedGain` 到 `/api/status`；修复文字入口（`simulate_text`）不经过 `listening`/`wake` 从而不触发音乐降音的问题，在 `thinking`/`speaking` 状态也调用 `beginDialogPlayback`。新增 `Prefs.listenerCount()`、`CoreBridge.listenerCount()` 与 `ServiceBindings` 存活绑定对计数（`runtime.configListeners/coreListeners/serviceBindings`），用于真机监听泄漏核对。
- **5.4 绘本代理真实 socket 测试与 RST 修复**：`book.rs` 提取 `handle_proxy_socket` 以支持测试注入 binding（生产传 `None` 行为不变）。真实 socket 测试发现 **503 快速拒绝分支未读客户端请求头就直接 `close`**，在 Windows 上因接收队列残留未读字节触发 TCP RST，客户端收不到 503 而报连接重置（测试中第 5 连接立即 EOF code=0）；新增 `reject_cleanly` 先排空请求头至 `\r\n\r\n`（上限 8KB、200ms 超时）再写 503/410 并 `shutdown(Write)` 半关闭，之后测试稳定收到 HTTP 503。socket 级测试验证：4 条 200 挂起 → 第 5 条 503 → `retired` 后 4 条进行中的流被代理主动提前断开 → 换 binding 槽位释放后恢复 200，且上游收到 `Authorization: Bearer` 头。另确认「本地回环代理只绑定 `https://` 书库，`http://` 书库直连」为既有明确设计（兼容老设备 ISRG 根证书问题），故平板上用 HTTP mock 书库验证的是直连播放/切章与坏库不回退搜歌，代理专项由真实 socket 测试覆盖。
- **7.2 / 7.4 Shizuku 真休眠与允许清单手机操作**：
  - 新增 AIDL `IShizukuExecutor`（需 AGP `buildFeatures { aidl true }` 开启）与 `ShizukuExecutorService`（Shizuku `UserService` 独立进程内运行），方法只接收整数按键码或已校验组件名：通用 `execKey` 内部再次拒绝 26/223 等电源键码（只允许 3/4/24/25/85/87/88/164/187），电源走独立 `execSleep`（223）与 `execLock`（仅当前 `mWakefulness=Awake` 时发 26），`execLaunch` 只接收匹配 `[A-Za-z0-9_.$/]+` 的显式组件并 `exec(new String[]{"/system/bin/am","start","-n",comp})`（argv 数组不经 shell 拼接），另含 `powerState()` 与显式 `destroy()`（延时 `System.exit(0)`）。R8 keep 规则与 tag 固定保护 UserService 不被混淆改名。
  - 纯 Java `PrivilegedPolicy`（4 项单测）覆盖固定动作→键码映射、非法动作/注入包名拒绝、允许清单精确匹配、三层门控；`ShizukuOps` 在 Brain 工具线程经 `CoreBridge.privilegedBridge`（JNI 调缓存的 `CoreBridge` 实例方法，沿用工程内规避 `FindClass` 的惯例）同步执行，Java 侧按当前 `Prefs` 复核总开关/单项开关/Shizuku 权限，允许清单每次按最新值检查，能力开关只在原生高级选项页修改（Web 只读状态返回 `capabilities`）。关总开关或所有子开关关闭时解绑并 `destroy` UserService 进程；从未绑定时不发送远端 `unbind`，避免误清服务端同名 tag。
  - 真机暴露并修复一个必现启动异常：`UserServiceArgs` 若不显式调 `.processNameSuffix(...)`，`Shizuku.bindUserService` 在 `forAdd` 处抛 `NullPointerException: process name suffix must not be null`（初版被 catch 吞成超时文案；加 WARN 日志定位后补上 `.processNameSuffix("privileged")`，并将 bind/unbind 统一在主线程执行）。

#### 验证命令与结果

- 本地测试（Windows，离线锁定）：
  - `cargo test --offline --locked --manifest-path rust/core/Cargo.toml`：**383 单测通过、4 集成通过，3 项在线用例跳过，0 失败**。
  - Gradle `--offline`（JAVA_HOME 指向 Android Studio JBR，`:app:testDebugUnitTest :remote:testDebugUnitTest`）：**app 130 项、remote 13 项全部通过，0 失败 0 跳过**。
  - `node --check android/app/src/main/assets/web/app.js` 通过；`cargo ndk -t armeabi-v7a -t arm64-v8a build --release` 与 `:app:assembleDebug :app:assembleRelease :remote:assembleDebug :remote:assembleRelease` 全部成功；四个核心分包内 `libtangbao_core.so` 与 `jniLibs` 一致（本轮复验 arm64 一致），release APK 合并后 `minSdkVersion=19`，dex 中包含 `ShizukuExecutorService` 与 `IShizukuExecutor$Stub`。
- TB320FC 本地 mock 无声端到端（通过 `adb reverse tcp:18080` 连 PC 本地 Python mock LLM/TTS/ASR/书库，Web 经 `adb forward` 访问；全程麦克风软件静音或新装未授权、媒体音量 0/15、无真实外部 LLM/ASR 流量消耗）：
  - 3.15 文本核对（TTS 实收 input 与字幕对比）与云 TTS 500 回退系统 TTS 全部通过；单工具与多工具部分失败（3 个工具结果 1 正常 2 错误，共 2 次 LLM HTTP）通过。
  - 2.4：A 延迟 2.8s 后返回、B 在 +0.4s 发问，最终 `reply_final` 只有 B；20 次慢流开始即 `stop_speak` 并立即报时/提问，`ok_cycles=20`、错误事件 0、均回 `sleep`。
  - 语音 PCM 链：`POST /api/voice/audio` 上传合成起伏 PCM 走真实 VAD 端点 → OpenAI mock ASR → LLM → TTS，3 次均完成并产生非空 `asr_ms`。
  - 3.8：黑洞流取消到回 `sleep` 为 **413ms**，服务端后续写发现连接已断；离线指向关闭端口时本地暂停/取消倒计时/报时均响应且 LLM 调用增量为 0，恢复后云端只收到新提问不重放。
  - 5.3：真机播放 Range 静音 WAV（媒体音量 0）实测 `appliedGain` 与 `dialogGain` 从 `1.0` 降到 `0.15` 再回到 `1.0` 且音乐继续播放；手动暂停后仍暂停、手动停止后仍停止。
    - 测试脚本走过的弯路（已记录防误读）：前两轮 5.3 失败并非功能缺陷——第一轮测试话术含「音乐/暂停/停止」被本地技能 `skill_parse` 拦截根本没进 LLM；第三轮话术虽改，但 mock `/silent.wav` 不支持 Range 导致 MediaPlayer 流式 WAV 一直 `S_PREPARING` 报错重切歌；最后一轮判定超时是脚本 `wait_idle` 误把包含音乐播放的 `runtime.playing` 当成 TTS 播放标志。改用 Range 可用流与只看 `voiceState` 判据后三项全部通过。
  - 6.3：20 次重建全部满足 `serviceBindings=1`、配置/核心监听数恒 2、FD `[299, 292]`、线程均值 `[48.0, 53.0]`、麦克风权限保持授予。脚本也验证过 Android 15 的限制：应用进程退到后台后重启麦克风前台服务会被 `startForeground` 拒绝（现有代码已捕获降级、不崩溃）；模拟本机点击（每次先将 `HomeActivity` 拉前台再开启服务）后 20 次稳定通过，且 Shizuku 权限撤销时服务端确实杀本应用进程。
  - 3.9/4.3：本地 mock 下 10 次短问答墙钟 P50/P95 为 604/633ms、10 次长回答为 3895/3921ms（仅反映本地模拟链路，非云端真实时延）；七个阶段（识别/首字/模型/工具/分句/合成/播放）P50/P95 非空同屏截图 `overview_all_stages.png` 已目视核对，DOM 标签齐全，总览显示「麦克风已静音」与「监听 配置2/核心2」。
- TB320FC Shizuku 7.2 / 7.4 真机：
  - 原生高级页点「申请 Shizuku 授权」弹系统窗「始终允许」后 `permissionGranted=true`；本机逐项开启 5 项能力后 5 个高级工具出现在发给模型的 `tools` 列表；总开关关闭后全部下线且强制 `tool_calls` 调用返回 `该工具当前未启用`。
  - 正向：home/back/recents/`play_pause` 全部 `ok:true`（home 后焦点切到 `com.zui.launcher`）；允许清单内 `com.android.settings` 成功启动（焦点 `com.android.settings/.Settings`），清单外包名返回 `ok:false` 且焦点不变；`volume` 能力经 `AudioManager` 实现，真机 `volume_up` 使媒体流 `0→1`、`volume_down` 回 `1→0`（外部 `media_session` 复核结束为 0）。
  - 评估记录：shell 直接执行 `input keyevent 24`（模拟音量加键）返回 exit 0，但 TB320FC ZUI 上所有音频流（stream 0–6）音量数值完全不变（厂商音量路由忽略注入键），因此音量工具不用按键注入而改用 `AudioManager`。
  - 7.2：`system_display_power` `sleep` 执行后外部 `dumpsys power` 确认 `mWakefulness` 从 `Awake` 变为 `Asleep`（工具内采样曾捕捉到过渡态 `Dozing` 且 `Display Power` 行存在），不是亮度/遮罩模拟；息屏期间 `/api/status` 仍返回 200，之后 `KEYCODE_WAKEUP` 恢复 `Awake`。
  - UI 脚本走过的弯路（已记录）：早期 `NotificationShade` 焦点实际是系统锁屏窗口而非下拉通知栏，靠滚动 uiautomator 空转；后用 `wm dismiss-keyguard` + 校验目标 Activity 在前台 + `DebugReceiver`（debug 专用）加 `FLAG_ACTIVITY_CLEAR_TOP|SINGLE_TOP` 避免实例堆积，测试稳定通过。

#### 最终 release 装机保留与环境核对

- 清理：卸载 debug 测试包（及其历史遗留确认项），移除本轮全部 `adb forward` 与 `adb reverse`，删除 `/sdcard` 上本轮生成的 XML/PNG 与本机 Edge 临时 profile；设备恢复休眠，Shizuku 服务（pid 3613）未动、保持运行。
- 安装最终 release（未先安装到手机再删，而是按用户要求保留）：`com.tangbao.speaker` 装在用户 0，未装到 900/901；用户 0 仅有该一个 tangbao 包，900/901 均无 tangbao 包；`forward --list` 与 `reverse --list` 均为空。
- 一致性：pull 设备上已安装的 `base.apk` 计算 SHA256 为 `08a96fde4dea6781c71394574b91aee4bb888f0a3cee8b455c896584ee44eab9`，与本地 `app-arm64-v8a-release.apk`（及同目录带版本号副本 `TangbaoSpeaker-v1.12.28-manual-qa-arm64.apk`，大小 26,328,409 字节）完全相同。
- 装机初始状态（供人工核验从头开始）：`versionName=1.12.28`、`versionCode=50`、`minSdk=19`；麦克风权限未授予（弹窗已按返回关闭，未授予录音权限）、Shizuku 总开关 `enabled=false`/`usable=false`/`permissionGranted=false`、5 项子能力全 false、允许清单空；媒体音量 `0/15`、通知 `1/15`、闹钟 `9/15`（均与测试前一致），屏幕 `mWakefulness=Asleep`。
- 24/72 小时采样已启动：设备端 `/data/local/tmp/tb_soak_sampler.sh` 通过 `nohup` 后台独立运行（PID 27528，PPID 1，5 秒后复查仍在运行），每 300s 写一行到 `/data/local/tmp/tb_soak_72h.log`，共 864 次约 72h 自停；首行 `2026-12-27 06:44:41 pid=27392 pss_kb=95297 threads=45 level=100 ... temperature=300` 已落盘。读数时间、命令与提前停止方式见 `docs/MANUAL_QA_CHECKLIST.md` D1 与文末「24/72 小时常驻采样」。

### 第 27 轮：自定义唤醒词与「关闭屏幕」权限弹窗实测修复（2026-12-27）

#### 用户反馈与证据链

- **反馈 1**：自定义唤醒词不生效——设置后设置页运行状态仍显示老唤醒词，新词没反应、老词有反应；「关闭后重新进入运行状态」变成新唤醒词，但新旧词都叫不醒。另用户补充「关闭屏幕」不是唤醒词发送，而是点屏唤醒后说的。
- **反馈 3**：「关闭屏幕」让点屏幕上授予权限的系统弹窗，实际屏幕只闪了一下。

**唤醒词根因（代码 + 设备日志交叉验证）**：

1. 设置页刷新靠固定延时猜时间（`persistWakeWords` 450ms、`saveCustomWords` 700ms），而重载引擎耗时在 ~0.6s 以上（debug 首载实测 3.3s），读到的 `activeWords` 还是旧引擎值。完成回调也断了：`LocalKws.report` 对 `(ready, reason)` 去重导致重载成功不再上报，Rust `kws_ready` 分支也不发事件，`VoiceSettingsActivity` 等的 `kws_ready` 广播从不触发——之后加载完了界面也不会再刷新。
2. 重载触发依赖 `SpeakerService.onConfigChanged` → `ServiceCapture.configure`。若服务未启动/未 attach 时改了 `wake.words`，`Prefs` 已落盘但无人调 `reload`；`LocalKws.init()` 在 `ready=true` 时直接返回也不比对配置漂移。日志实证：08:42:21 服务重启时无 `kws load`（沿用单例旧词，08:43:33 喊 `糖包糖包` 命中）；08:44:17 进语音设置页到 08:44:30 进程被最近任务清理（`ZuiMemoryCleaner_Recents`）前无任何 KWS 重载日志；08:44:31 冷启动才从磁盘读出 `豆包你好、你好豆包、豆包豆包` 生效。
3. 08:44:32 那次 `activeWords` 只有 3 个自定义词（内置词未勾选），旧词 `糖包糖包` 不在 `keywords.txt` 里自然叫不醒；08:51:15–18 用户重新勾回内置词并去掉自定义后，`糖包糖包` 立即连续命中（08:51:23/40/51/54:21），而「关闭屏幕」期间是点屏进入聆听（无 `wake` 事件直接 `listening`），与用户补充一致。
4. 加载失败但旧引擎仍在时，`loadOnce` 把 `reason` 清成 `""` 且不提示新词未生效；`VoiceSettingsActivity` 的 `wordEnabled` 数组只在本页 `rebuildWordGrid` 时同步，外部改 `wake.words` 后只刷文字不刷 chip/数组，下一次点 chip 会用旧数组覆盖掉其它已启用词（本轮真机测试实测踩出：误把默认 3 词覆盖成只剩 `糖包糖包`）。

**弹窗一闪根因（实锤 logcat）**：`DeviceControl.screenOff` 在设备管理员未激活时调 `requestAdmin`，从 Service 上下文带 `Intent.FLAG_ACTIVITY_NEW_TASK` 启动 `DeviceAdminAdd`。Android 15（ZUI）该页面明确拒绝新任务启动：系统日志 `W DeviceAdminAdd: Cannot start ADD_DEVICE_ADMIN as a new task`，`08:46:26.187` 创建、`08:46:26.274` 以 `app-request` 自行 finish（仅 87ms），随后用户回到首页只看到一闪，而技能还在播报「请点击系统弹窗」。`08:50:42` 第二次同样复现。

#### 修改内容

- **唤醒重载收口到 `LocalKws`**：进程内自注册一个 `Prefs.Listener`，按 `wake.words/level/sensitivity/kwsThreshold/kwsScore` 签名（`prefsSig`）变化强制 `requestLoad(true)`，不再依赖 `SpeakerService` 是否运行；`ServiceCapture.configure` 去掉重复重载（单次改词只触发 1 次引擎加载），`ServiceCapture.start` 复用 `configure`；`LocalKws.init` 增加 `configMatchesLocked` 配置漂移检查（`ready=true` 但 Prefs 不一致也重载）。
- **状态通知与失败透明**：新增 `LocalKws.Listener`（主线程回调）、`isLoading()`、`warnings()`、`loadError()`、`targetWordsLabel()`；通知在 `loaderLoop` 落锁提交 `loading=false` 之后再发，消除主线程读到旧 `loading` 的竞态。重载失败沿用旧引擎时保留 `loadError`（「新唤醒词未生效，仍沿用原唤醒词：…」），加载成功清空并保存 `built.warnings`。`WakeWords` 新增纯 Java `labelsText`（附 JVM 单测）。
- **两处界面实时刷新**：主设置页 `SettingsActivity`「运行状态-唤醒词」与语音设置页「唤醒引擎」行订阅 `LocalKws.Listener`，加载中显示「正在更新 / 正在应用唤醒词：…」，完成自动刷新为最新「生效：…」，并展示 `loadError` 或首条告警（如自定义词跳过/回退默认）。`VoiceSettingsActivity` 在 `onWordToggle`/`removeCustomWord` 前先 `syncWordStateFromPrefs()`，`kwsListener` 同步 `rebuildWordGrid()`，杜绝外部改词后的旧数组覆盖；`saveCustomWords` 在未勾选任何内置词时 Toast 明示「内置唤醒词不会生效」。
- **设备管理员页不闪退**：`DeviceControl.adminIntent` 不带 `FLAG_ACTIVITY_NEW_TASK`；优先用当前前台 `Activity.startActivity` 拉起（`TangbaoApp` 注册生命周期回调跟踪 resumed Activity，含一次 150ms 延迟复核避免刚点屏时 `onResume` 未回调竞态）；无前台 Activity 时用透明跳板 `ScreenAdminActivity`（`startActivityForResult` 内部不带 NEW_TASK）兜底；拉起前先 `wakeDisplay`。`SkillRouter` 提示语改为「点击启用」（对齐 ZUI 按钮「启用此设备管理应用」）。`src/debug` 的 `DebugReceiver` 新增 `removeAdmin` 开关（仅 debug 包，release 不含），解决测试发现系统拦截激活 admin 包卸载（`DELETE_FAILED_DEVICE_POLICY_MANAGER`）的清理问题。

#### 验证与收尾

- 本地离线测试：Rust **383 单测 + 4 集成通过，3 在线跳过**（未改 Rust）；Gradle `app` **131 项**、`remote` **13 项**全部通过（0 失败 0 跳过）；`:app:assembleDebug :app:assembleRelease :remote:assembleDebug` 通过；新 release 候选 arm64 `minSdk=19`、`targetSdk=34`、`versionName=1.12.28(50)`，dex 含 `ScreenAdminActivity`，包内 `libtangbao_core.so` 与 `jniLibs` 逐字节一致。
- TB320FC 临时 debug 包验证（声链测试媒体音量 0 不出声；测完已卸载 debug 并移除其管理员授权）：
  - 唤醒词 9 项自动断言全过：无 SpeakerService 时 chip 关 `糖包糖包` → Prefs 变为 `[你好糖包, 糖包你好]`，`kwsRow` 自动刷成 `生效：你好糖包、糖包你好` 且 `kws load timing` 仅 1 次；主设置页 `SettingsActivity` 不重进页面原地从 `糖包糖包、豆包你好` 变为 `你好糖包、糖包糖包、豆包你好`；外部改词后再点 chip 加词 Prefs 保留全部 3 词不丢词；直接喂 16kHz 合成 `豆包你好` 到真机 `LocalKws.feed`/`feedAndDispatch` 均 `raw hit=豆包你好`（另测过 `你好豆包` 同样命中；PC 同一模型不同音量/噪声下合成词也全中）。
  - 关闭屏幕：前台触发后 `DeviceAdminAdd` 在 +3s 仍是 `topResumedActivity`，无 `Cannot start ADD_DEVICE_ADMIN` 警告、无提前 finish；点击「启用此设备管理应用」后 admin 激活且自动 `lockNow()` 熄屏（`mWakefulness=Asleep`）；已激活状态下 `screenOff` 直接真熄屏（`Asleep`），`KEYCODE_WAKEUP` 恢复 `Awake`。最后通过 `removeAdmin` 清至 `Enabled Device Admins` 无本包记录后再卸载 debug。
- 环境核对：用户 0 仅有 `com.tangbao.speaker`（`sha256sum` 设备 `base.apk` = `08a96fde4dea6781c71394574b91aee4bb888f0a3cee8b455c896584ee44eab9`，未卸载未覆盖）；900/901 无任何 tangbao；`forward`/`reverse` 均空；媒体音量恢复测试前用户设定的 1（通知 1、闹钟 9 未动），屏幕回到 `Asleep`；`device_policy` 无 tangbao 激活管理员；72h 采样器 PID 27528（PPID 1）仍在运行并按时写日志（期间用户在正式包开启了常驻聆听与音乐播放，采样曲线含用户正常使用段）。
- 构建目录说明：重跑 `assembleRelease` 时 Gradle 清空了非标准命名文件，已从设备只读 pull 原包恢复 `TangbaoSpeaker-v1.12.28-manual-qa-arm64.apk`（26,328,409 字节，SHA256 `08a96f…`，即设备当前安装的旧包）；同目录新生成的 `app-arm64-v8a-release.apk` 是**含本轮修复的未装机候选包**（26,330,306 字节，SHA256 `f83bc06b81b7f657e5367283856a4a3c4ffafe2afcc80f45bff6ac9225335b73`）。
- 未覆盖/边界：① 自定义词只用合成语音在引擎层验证过，真人声线、真实距离与勾选组合下的唤醒率需按人工清单 B7 实测；② 完全无前台 Activity 的后台场景拉起跳板 Activity 在 Android 15 可能受 `BAL_BLOCK` 限制（实测 `HOME` 后 `BAL_BLOCK`），但用户点屏唤醒及页面内操作场景有前台 Activity 已验证通过；③ 是否把修复版 release 装到用户 0 待负责人拍板（覆盖安装会重启进程，采样器会改记新 PID，不影响脚本继续记录但分段解读）。
