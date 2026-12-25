# 糖包遥控器（独立安卓 App，桌面名「糖包遥控器」）

## 定位与设计思路

「糖包遥控器」是糖包音箱在现代手机上的**随身遥控端**，而不是一个单纯的 Cookie 工具。凭据抓取只是其中的一项内置工具，主界面是完整的音箱遥控体验：

- **音箱本体（`:app`）**：
  - 不再内置 GeckoView / Full 分版与网页登录页，本机只保留「粘贴 Cookie」「粘贴 DeepSeek Token」和接收局域网推送（以及浏览器访问的 Web 后台）；
  - 新增面向遥控器的语音直传接口 `POST /api/voice/audio` 与核心异步命令 `remote_voice_pcm`。
- **糖包遥控器（`:remote` / `android/remote`，包名 `com.tangbao.remote`）**：
  - 装在现代手机上（`minSdk 26`），直接用音箱局域网 HTTP API 连接音箱；
  - 零第三方运行库，不打包浏览器内核，Release APK 约 **100 KB 级**（含原生 UI、AudioRecord、WebView 凭据抓取与全屏网页后台）；
  - UI 直接复用音箱项目自有苹果风组件库 `ui/kit`（`Theme`、`Toolbar`、`SettingsPage`、`SettingsSection`、`SettingsRow`、`IOSSwitch`、`SegmentedControl`、`AppDialog`、`Toast2`），浅色 `#F2F2F7` / `#007AFF` 与深色双主题。

## 四大原生标签页（底部苹果风标签栏）

底部标签栏使用矢量图标 + 文字，安全抬升避开系统手势条，四个标签常驻切换不丢输入内容；底栏正中间放置一颗仅圆形凸起的 62dp 大麦克风键（下面标注「按住说话」，内容区紧贴标准底栏上沿、不额外空出一行）：

- **底栏中央大麦克风（微信式按住说话）**：在任意标签页按住圆钮即录（16kHz PCM），按下瞬间轻震反馈并微缩圆钮；屏幕中央弹出微信式深色半透明录音浮层（声波纹随手机麦克风音量实时跳动，下方提示「松开发送 / 上滑取消」与计时），不遮挡底部输入框；上滑超过 56dp 浮层图标区变红切换为叉号「松开取消」并伴随一次更轻的震动，松手丢弃录音；正常松手立即收起浮层并经 `POST /api/voice/audio` 发送给绑定音箱，弹 Toast 与状态栏反馈结果。
- **麦克风权限**：首次启动自动申请一次系统录音权限（`mic_perm_auto_asked` 防重复弹窗），授权后不再反复弹「请打开麦克风」提示；已拒绝时按麦克风直接走系统权限请求流程。
- **Cookie 与 Token 工具**：`CredentialsActivity` 已补齐 `setContentView(p)`，正常展示豆包 Cookie / DeepSeek Token 抓取与推送列表（旧版漏写导致点开全白）。

1. **遥控**
   - 顶部设备大卡：自动显示绑定的音箱型号、局域网地址、语音状态（待机/正在聆听/思考中/正在播报/追问聆听中）与正在播放的音乐。
   - 快捷控制：常驻语音服务开关、麦克风静音开关（对应 `/api/service`、`/api/mic`）、大音量滑块（对应 `/api/volume`，滑动停止自动下发）、上一首 / 播放暂停 / 下一首 / 停止（对应 `/api/music/control`）。
   - 首页可直接「导入豆包 Cookie」。对话和音乐使用底栏入口。
   - 未绑定音箱时自动扫描局域网并自动绑定第一台；右上角「换台」可随时切换其它音箱。

2. **对话（文字 + 语音）**
   - **文字直传**：输入框打字点「发送」，调用 `POST /api/voice/simulate` 交给音箱处理；若音箱常驻服务未开，会自动拉起服务，确保回复从音箱喇叭播出来。
   - **微信式按住说话**：按住下方「按住 说话」开始用手机麦克风录音（16kHz / 16bit 单声道 PCM，`AudioRecord`），**松开自动发送给音箱，手指上滑（>56dp）按钮变红显示「松开 取消发送」，松手即丢弃录音**；按住不足 0.6 秒提示说话太短不发送。
   - **音箱端识别与回答**：语音 PCM 原始字节经 `POST /api/voice/audio` 发给音箱 → Java 转 base64 送入核心异步命令 `remote_voice_pcm` → 在工作线程走与唤醒词完全相同的 `Brain::utterance` 链路（豆包 ASR 含智能整理或自定义 ASR → 本地技能/LLM → 音箱端 TTS 播报）。
   - **实时聊天气泡**：iMessage 风格蓝/白圆角气泡，通过轮询 `/api/status` 的 `captions`、`partialUser`、`partialReply` 同步音箱屏幕上的用户/助手对话——在手机上发起的和对着音箱喊的内容都会实时出现在聊天记录里。
   - 顶栏「打断播报」与状态栏「唤醒聆听」分别调用 `POST /api/voice/action`（`stop_speak` / `start_listen`）。

3. **音乐**
   - 当前播放信息卡与上一首 / 播放暂停 / 下一首控制。
   - 三种模式（分段控件）：
     - **歌曲**：`POST /api/music/search` 搜歌，结果展示平台（QQ/网易云/酷我/酷狗/咪咕）、歌手与时长，点任意一首通过 `POST /api/music/play`（原样携带完整 `track` JSON 对象）在音箱播放；
     - **歌单**：`POST /api/music/playlists/search` 搜歌单，点歌单可选「顺序播放 / 随机播放」（`POST /api/music/playlists/play`）；
     - **直接点唱**：`POST /api/music/play`（传 `query`），音箱自己搜歌并直接播放，省去挑选步骤。
   - 支持音源筛选（全部聚合、QQ、网易云、酷我、酷狗、咪咕）。

4. **设置**
   - **绑定音箱**：查看当前绑定、重新扫描局域网音箱、手动输入 `IP[:端口]` 绑定。
   - **音箱原生设置（局域网实时同步音箱配置）**：直接读写音箱 `GET /api/config` 与 `POST /api/config`（局部补丁深合并、`Prefs.patch` 实时下发 Rust 核心），全部使用原生 `ui/kit` 控件并自动跟随遥控器深浅色：
     - `AI 对话服务`（`RemoteAiSettingsActivity`）：服务商切换（与音箱设置同款预设 endpoint/model）、API Key/Token、模型、思考深度、长期记忆、联网搜索、向音箱测试对话、一键把助手抓到的 Cookie/Token 推到此音箱或手动粘贴、退出豆包；
     - `语音与唤醒`（`RemoteVoiceSettingsActivity`）：唤醒开关、保守 / 标准 / 灵敏三档唤醒、连续对话、追问时长、打断方式（关闭 / 唤醒词 / 实时说话）、播报来源（豆包/自定义/系统）、在线拉取豆包声音列表选择、语速滑块、试听播报；
     - `音乐与技能`（`RemoteMusicSettingsActivity`）与 WebUI「音乐与技能」对齐：可开关绘本直连、填写/修改绘本服务地址（`book.baseUrl`）、访问 Token 与超时，测试连接、刷新书库点选播放、随机/搜索播放绘本；支持粘贴 `.js`/`.json` 内容或从手机文件导入洛雪音源、手动添加 API/直链音源，并对已导入音源执行设为首选、上移/下移、测试、启停与删除；也可切换默认音源、默认平台、优先音质以及本地技能与歌名播报；
     - `显示、天气与后台密码`（`RemoteDisplaySettingsActivity`）：字幕/24小时制/常亮开关、屏幕亮度滑块、音箱屏幕主题（light/dark）、天气城市修改与刷新天气、修改或清除音箱后台访问密码（改完遥控器自动切新密码继续连接）。
   - **账号登录与高级管理**：
     - `导入豆包 Cookie`（`CredentialsActivity`）：原 Cookie 抓取小工具完整收纳在此——系统 WebView 抓豆包 Cookie / DeepSeek Token（每次打开清空旧会话防串号）、一键复制到剪贴板、剪贴板粘贴、手动编辑、局域网多选音箱推送（默认开启自动推送，点击“WebView 登录抓取”并登录后自动发送到当前选中的音箱，扫描新增设备需手动勾选）；抓到的凭据同时存入 `RemoteSession` 供「AI 对话服务」一键推给绑定音箱。
     - `全屏网页后台`（`RemoteWebActivity`）：`Toolbar` + 100% 剩余全屏 WebView 加载 `http://音箱IP:端口/`，每次加载完自动注入 `localStorage.tangbao_web_theme` 与 `data-theme`，使网页深浅色与遥控器一致；实现 `onShowFileChooser` 调起系统文件选择器，网页里的「选择 .js / .json 文件」可直接导入音源；打开前若遥控器已保存后台密码，会先调 `/api/auth/login` 换取 `xz_session` Cookie 写入 `CookieManager`，自动免登进入后台（失败回退网页手动登录）。
   - **深浅切换**：首次启动默认浅色，各标签页共用顶栏左上角的月亮或太阳按钮，切换后记住选择。当前标签页索引（`last_tab`）持久化在 SharedPreferences，主题切换 `recreate()` 后恢复同一标签页；聊天与音乐输入草稿通过 `onSaveInstanceState` 保留。

## 音箱侧新增接口与核心命令

- `POST /api/voice/audio`（需密码时带 `X-Admin-Pin`）：
  - 请求体：16kHz 单声道 16bit 小端 PCM **原始字节**（`Content-Type: application/octet-stream`），或 JSON `{"pcmB64":"..."}`；
  - 长度限制：3.2KB（0.1s）至 1.9MB（受 HTTP 默认 2MB 上限约束），必须为偶数字节；不符返回 400 明确文案；
  - 行为：初始化核心并确保事件泵运行，若常驻语音服务未运行且有麦克风权限则自动启动，随后发送 `remote_voice_pcm` 命令并立即返回 `{"ok":true,"bytes":N,"msg":"..."}`（不阻塞 HTTP 线程）。
- Rust 核心异步命令 `remote_voice_pcm`（参数 `pcmB64`）：
  - 走 `Job::Cmd` 入队到 `Brain` 工作线程执行，解码 base64 PCM16 LE 为 `Vec<f32>` 后调用与唤醒词一致的 `self.utterance(pcm)`（ASR → 智能整理 → `handle_text` 技能/LLM/TTS）；
  - 核心原有 `simulate_text` 文字模拟命令继续复用。

## 构建与交付命名

```bash
cd android
gradle --no-daemon :remote:testDebugUnitTest :remote:assembleRelease
gradle :app:assembleRelease   # 需先用 cargo ndk 重编 libtangbao_core.so（含 remote_voice_pcm）
```

构建产物：
- 遥控器：`android/remote/build/outputs/apk/release/remote-release.apk`（约 100 KB，debug 签名方便自装，上架请换正式 keystore）
- 音箱：`android/app/build/outputs/apk/release/app-<abi>-release.apk`

对外交付/发布前按规范改成带版本号的文件名（版本号唯一来源 git tag）：

```
tangbao-remote-v1.0.1.apk
tangbao-speaker-vX.Y.Z-armeabi-v7a.apk
```

## 常见排查

- **语音发送返回「没有识别到语音」**：说明手机录音已传到音箱、豆包 ASR 也已正常返回，只是录音环境太安静或没人说话；靠近麦克风 1–3 秒清晰说话即可。
- **音箱响铃/音乐源**：音乐搜索依赖音箱「音乐设置」里已配置/导入的洛雪音源；未配置音源时搜索返回空列表属正常，可在遥控器「设置 → 音乐与技能」直接导入（粘贴或选文件），或使用全屏网页后台导入（已支持文件选择）。
- **后台密码**：音箱设了 Web 后台密码时遥控器首次访问会弹窗要求输入密码，或在「设置 → 后台端口与密码 / 修改音箱后台访问密码」里维护。
