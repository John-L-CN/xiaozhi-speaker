# 糖包音箱 · Rust 核心接口契约（唯一真相）

crate 名 `tangbao_core`，产物 `libtangbao_core.so`（cdylib + rlib）。
纯 Rust 依赖只允许：`jni`、`serde`、`serde_json`、`ureq`(rustls)。**禁止**引入 tokio/async-std/onnx/fftw/ring 之外的重型依赖；FFT 必须手写。

音频约定：麦克风一律 16 kHz / 单声道 / i16；一帧 = 20 ms = 320 采样；KWS 内部 hop 10 ms = 160 采样。
所有浮点音频统一 `f32`，范围 [-1, 1]。

---

## 1. dsp/fft.rs  （Agent A）

```rust
pub struct Fft { /* n, twiddle, bitrev */ }
impl Fft {
    /// n 必须为 2 的幂，否则 panic。
    pub fn new(n: usize) -> Self;
    /// 原地复数 FFT（不归一化）。re/im 长度都必须 == n。
    pub fn forward(&self, re: &mut [f32], im: &mut [f32]);
    /// 对实数帧加汉宁窗后求功率谱，out.len() 必须 == n/2+1。
    pub fn power_spectrum(&self, frame: &[f32], out: &mut [f32]);
    pub fn size(&self) -> usize;
}
```

## 2. dsp/resample.rs  （Agent A）

```rust
/// 线性插值重采样；from_hz == to_hz 时直接返回拷贝。
pub fn resample_linear(input: &[f32], from_hz: u32, to_hz: u32) -> Vec<f32>;
/// 整数倍抽取（低通可省略，仅用于降采样到 16k 的快速路径）。
pub fn decimate(input: &[f32], factor: usize) -> Vec<f32>;
/// i16 -> f32
pub fn to_f32(pcm: &[i16]) -> Vec<f32>;
/// f32 -> i16（饱和裁剪 + 四舍五入）
pub fn to_i16(samples: &[f32]) -> Vec<i16>;
```

## 3. dsp/mfcc.rs  （Agent A）

```rust
#[derive(Clone, Copy, Debug)]
pub struct MfccConfig {
    pub sample_rate: u32,   // 16000
    pub frame_len: usize,   // 400 (25ms)
    pub hop: usize,         // 160 (10ms)
    pub n_mels: usize,      // 26
    pub n_ceps: usize,      // 13
    pub low_hz: f32,        // 80
    pub high_hz: f32,       // 7600
    pub pre_emphasis: f32,  // 0.97
    pub use_cmvn: bool,     // true
}
impl Default for MfccConfig { /* 上述值 */ }

pub struct Mfcc { /* fft + mel bank + hann */ }
impl Mfcc {
    pub fn new(cfg: MfccConfig) -> Self;
    /// 整段音频 -> 逐帧倒谱（10ms 一帧，已做 CMVN）
    pub fn compute(&self, samples: &[f32]) -> Vec<Vec<f32>>;
    /// 单帧（frame_len 采样）-> n_ceps 维
    pub fn compute_frame(&self, frame: &[f32]) -> Vec<f32>;
    /// 帧 RMS（0..1）
    pub fn frame_rms(&self, frame: &[f32]) -> f32;
    pub fn cfg(&self) -> MfccConfig;
}
```

## 4. dsp/vad.rs  （Agent A）

```rust
#[derive(Clone, Copy, Debug)]
pub struct VadConfig {
    pub sample_rate: u32,     // 16000
    pub frame_ms: u32,        // 20
    pub noise_adapt: f32,     // 0.05  噪声底自适应系数
    pub speech_ratio: f32,    // 2.2   语音判定 = 噪声底 * ratio（功率比）
    pub min_speech_ms: u32,   // 120   连续超过阈值多久算开口
    pub hangover_ms: u32,     // 500   静音多久算说完
    pub abs_floor_db: f32,    // -62.0 绝对噪声门限
}
impl Default for VadConfig { /* 上述值 */ }

#[derive(Clone, Copy, Debug)]
pub struct VadFrame {
    pub rms_db: f32,     // 本帧 dBFS
    pub noise_db: f32,   // 当前噪声底 dBFS
    pub is_speech: bool, // 已含 min_speech_ms 迟滞
    pub speech_ms: u32,  // 连续语音累计毫秒
    pub silent_ms: u32,  // 连续静音累计毫秒
}

pub struct Vad { /* ... */ }
impl Vad {
    pub fn new(cfg: VadConfig) -> Self;
    /// 每次喂一帧 320 采样（20ms）
    pub fn push(&mut self, frame: &[f32]) -> VadFrame;
    pub fn noise_db(&self) -> f32;
    pub fn reset(&mut self);
}
```

## 5. dsp/dtw.rs  （Agent A）

```rust
/// 归一化 DTW 距离：两条 MFCC 序列（维度相同），返回 距离/路径长度，越小越像。
/// 用 Sakoe-Chiba 带（band = max(4, len/8)）控制复杂度，必须 O(n*m) 内。
pub fn dtw_distance(a: &[Vec<f32>], b: &[Vec<f32>]) -> f32;

/// 序列级 CMVN（减均值除标准差），dtw 前调用一次即可。
pub fn cmvn(seq: &[Vec<f32>]) -> Vec<Vec<f32>>;
```

## 6. dsp/kws.rs  （Agent A）

```rust
#[derive(Clone, Debug)]
pub struct Template {
    pub name: String,
    pub frames: Vec<Vec<f32>>,   // MFCC 序列（已 CMVN）
}

#[derive(Clone, Copy, Debug)]
pub struct KwsConfig {
    pub sample_rate: u32,   // 16000
    pub min_frames: usize,  // 25  (250ms 最短唤醒词)
    pub max_frames: usize,  // 130 (1.3s 最长)
    pub threshold: f32,     // 0.62 命中阈值（0..1，越大越像）
    pub cooldown_ms: u32,   // 1200 命中后冷却
}
impl Default for KwsConfig { /* 上述值 */ }

#[derive(Clone, Debug)]
pub struct Hit { pub name: String, pub score: f32 }

pub struct Kws { /* 环形 MFCC 缓冲 + 模板表 */ }
impl Kws {
    pub fn new(cfg: KwsConfig) -> Self;
    pub fn set_templates(&mut self, t: Vec<Template>);
    pub fn templates(&self) -> &[Template];
    /// 增量喂入 160 采样（10ms）。返回本帧命中的唤醒词（可能为空）。
    pub fn push(&mut self, frame: &[f32]) -> Option<Hit>;
    pub fn reset(&mut self);
}

/// 从一段录音中抽取模板：VAD 裁掉首尾静音，取 MFCC 序列。
/// 若有效语音长度不在 [min_frames, max_frames]，返回 None。
pub fn extract_template(name: &str, samples: &[f32], cfg: &KwsConfig) -> Option<Template>;

/// 打分函数（0..1），供 UI 显示“相似度”
pub fn score_from_distance(dist: f32) -> f32;
```

## 7. net/http.rs  （Agent B）

```rust
pub struct Resp { pub status: u16, pub body: Vec<u8>, pub headers: Vec<(String, String)> }
impl Resp {
    pub fn text(&self) -> String;
    pub fn json(&self) -> Result<serde_json::Value, String>;
    pub fn set_cookies(&self) -> Vec<String>;
    pub fn header(&self, name: &str) -> Option<&str>;
}
```

### 直连模式新增命令与显式 EOS 契约

- `Engine::tts_pcm_read(&self, out: &mut [u8]) -> isize`（JNI `nativeTtsPcmRead`）：
  - `> 0`：拷贝的 PCM 字节数；
  - `0`：队列暂空但流尚未结束（等待下一句合成）；
  - `-1`：队列已空且 `tts_eos == true`，播放端立即收口并回调 `onSpoken("cloud")`。
- 同步命令（`Engine::request` 立即返回）：
  - `doubao_tts_status`：返回 `{ ok, loggedIn, accountHint, updatedAtMs }`
  - `doubao_tts_voices`：返回内置 29 个豆包稳定音色列表
  - `doubao_tts_set_cookie`（`cookie`）：清洗校验并保存手动 Cookie
  - `doubao_tts_logout`：清除豆包 TTS 凭据
  - `memory_list`：返回 `{ ok, items: [{ id, text, createdAtMs }] }`
  - `memory_add`（`text`）：新增或去重更新一条长期记忆
  - `memory_delete`（`id` 或 `keyword`）：按 ID 或关键词删除记忆
  - `memory_clear`：清空全部长期记忆
  - `vision_status`：返回 `{ ok, enabled, route, service, model, credential, label }`，按当前配置说明照片实际发送到的视觉服务（不含任何密钥）
- 端侧直连工具（由 `tools.rs` 的数据驱动注册表按配置挂载）：
  - `self_memory_save` / `self_memory_delete`：模型在对话中按需记住或忘掉用户偏好
  - `self_web_search`：联网搜索（支持内置免 Key Bing/DDG/Wiki 及博查/Tavily/SearXNG）；通义千问在 `auto` 模式下优先走原生 `enable_search: true` 透传
- 异步命令（排入工作线程，完成推 `Event::CmdResult`）：
  - `doubao_tts_qr_start`：获取豆包登录二维码（`token`、`qrImage`、`qrUrl`、`expiresIn`）
  - `doubao_tts_qr_poll`（`token`）：轮询扫码状态（`pending` / `scanned` / `confirmed` / `refreshed` / `expired` / `failed`）
  - `list_llm_models`（可选 `endpoint`、`apiKey`）：调用 `GET /models` 返回排序后的模型列表
  - `test_asr`：校验当前 ASR 连通性
  - `test_tts`：支持测试 `"doubao"` / `"cloud"` / `"system"` 引擎并实际播报

/// 同步 GET；timeout_ms 建议 15000。网络失败/超时返回 Err(可读中文错误)。
pub fn get(url: &str, headers: &[(&str, String)], timeout_ms: u64) -> Result<Resp, String>;

/// 同步 POST JSON。
pub fn post_json(url: &str, headers: &[(&str, String)], body: &[u8], timeout_ms: u64) -> Result<Resp, String>;

/// multipart/form-data；file 为 (字段名, 文件名, 内容)。
pub fn post_multipart(
    url: &str,
    headers: &[(&str, String)],
    fields: &[(&str, String)],
    file: Option<(&str, &str, &[u8])>,
    timeout_ms: u64,
) -> Result<Resp, String>;

/// 流式 POST：逐行回调（含 "data: ..." 行），回调返回 false 立即中断。
pub fn post_stream(
    url: &str,
    headers: &[(&str, String)],
    body: &[u8],
    timeout_ms: u64,
    on_line: &mut dyn FnMut(&str) -> bool,
) -> Result<u16, String>;
```

## 8. net/sse.rs  （Agent B）

```rust
/// 解析 OpenAI 兼容 SSE 行：`data: {"choices":[{"delta":{"content":"你"}}]}` -> Some("你")
pub fn chat_delta(line: &str) -> Option<String>;
/// 解析错误：`data: {"error":{"message":"..."}}` 或 HTTP 错误体 -> Some(msg)
pub fn chat_error(line: &str) -> Option<String>;
/// 是否结束标记 `data: [DONE]`
pub fn is_done(line: &str) -> bool;
```

## 9. net/wav.rs  （Agent B）

```rust
pub fn encode_wav_pcm16(pcm: &[i16], sample_rate: u32, channels: u16) -> Vec<u8>;
/// 解析 16bit PCM WAV（含 RIFF 头），返回 (采样率, 单声道 i16)
pub fn decode_wav_pcm16(bytes: &[u8]) -> Result<(u32, Vec<i16>), String>;
pub fn pcm16_le(bytes: &[u8]) -> Vec<i16>;
```

## 10. net/asr.rs / llm.rs / tts.rs / weather.rs  （Agent B）

```rust
pub struct AsrConfig { pub endpoint: String, pub api_key: String, pub model: String, pub language: String, pub timeout_ms: u64 }
impl Default for AsrConfig { endpoint:"", api_key:"", model:"whisper-1", language:"zh", timeout_ms:60000 }
/// OpenAI 兼容 /audio/transcriptions（multipart: file=wav, model, language）→ 文本
pub fn transcribe(cfg: &AsrConfig, pcm: &[i16], sample_rate: u32) -> Result<String, String>;

pub struct LlmConfig { pub endpoint: String, pub api_key: String, pub model: String, pub system_prompt: String, pub max_tokens: u32, pub temperature: f32, pub timeout_ms: u64 }
impl Default for LlmConfig { /* endpoint/api_key 空, model "gpt-4o-mini", max_tokens 300, temperature 0.6, timeout_ms 60000, system_prompt 由上层填 */ }
/// 流式对话。history: (role, content)，role ∈ user/assistant。sink 收到增量文本，返回 false 取消。
/// 成功返回完整回复；网络错误返回 Err。
pub fn stream_chat(cfg: &LlmConfig, history: &[(String, String)], user: &str, sink: &mut dyn FnMut(&str) -> bool) -> Result<String, String>;

pub struct TtsConfig { pub endpoint: String, pub api_key: String, pub model: String, pub voice: String, pub speed: f32, pub timeout_ms: u64 }
impl Default for TtsConfig { /* endpoint/api_key 空, model "tts-1", voice "alloy", speed 1.0, timeout_ms 60000 */ }
pub struct TtsPcm { pub sample_rate: u32, pub pcm: Vec<i16> }
/// POST /audio/speech，body: {model, voice, input, speed, response_format:"pcm", sample_rate:24000}
/// 响应可能是裸 PCM 或 WAV，二者都要支持。
pub fn synthesize(cfg: &TtsConfig, text: &str) -> Result<TtsPcm, String>;

pub struct Weather { pub city: String, pub temp_c: f32, pub code: u32, pub high: f32, pub low: f32, pub humidity: u32, pub wind_kmh: f32, pub desc: String, pub updated_ms: u64 }
/// Open-Meteo 地理编码（无需 key）→ (lat, lon, 规范化城市名)
pub fn geocode(city: &str) -> Result<(f64, f64, String), String>;
/// Open-Meteo 当前天气 + 当日最高最低
pub fn fetch(lat: f64, lon: f64, city: &str) -> Result<Weather, String>;
/// WMO code → 中文描述（如 0→晴, 3→多云, 61→小雨 …）
pub fn describe_code(code: u32) -> &'static str;
```

---

## 11. 由 Lead 实现的模块（Agent 不要改）

- `config.rs`：`Config` 结构体 + `load/save/to_json/apply_json`（字段见 CONFIG.md）
- `state.rs`：对话状态机 + 打断仲裁 + 回声门（barge-in gate）
- `engine.rs`：把上面所有东西串成一条流水线，`Engine` 提供 `start/stop/push_pcm/set_config/request/poll_event`
- `jni_api.rs`：JNI 导出（见 §13）
- `alarm.rs`：闹钟下次触发时间计算

## 12. 构建

`scripts/build-rust.sh` 用 cargo-ndk 交叉编译 4 个 ABI，产物拷到
`android/app/src/main/jniLibs/<abi>/libtangbao_core.so`。
host 端单测：`cd rust/core && cargo test`（不依赖 Android）。

## 13. JNI 导出（供 Java `CoreBridge` 调用）

```
nativeInit(String filesDir, String configJson) -> boolean
nativeStart() -> boolean
nativeStop()
nativePushPcm(short[] buf, int len)          // 兼容入口：直接送入识别流水线
nativeProcessAndPushPcm(short[] buf, int len) // 原地动态增益 + 送入 VAD/回声门/录音
nativeSetMicGainState(boolean dynamicsOn, boolean frozen, boolean resetGain)
nativeSetConfig(String json)
nativeRequest(String json) -> String         // 同步命令，返回 JSON
nativePollEvent() -> String                  // 无事件返回 null
nativeTakeUtterance(short[] dst) -> int      // 取走端侧识别录音
nativeTtsPcmRead(byte[] dst) -> int          // 播放线程拉取 TTS PCM
nativeTtsPcmAvailable() -> int
nativeTtsPcmClear()
nativeNotifyPlayback(boolean playing)        // 本地 TTS 播报开始/结束（回声门标定）
```

音频动态增益（`rust/core/src/dsp/dynamics.rs`）的 `DynamicsProcessor` 在 `nativeProcessAndPushPcm` 内原地处理 PCM 并写回 Java 帧，再由 Java 交给端侧 KWS；播报/背景音乐切换通过 `nativeSetMicGainState` 同步冻结与清零请求。
