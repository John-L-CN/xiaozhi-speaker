//! 流水线编排：麦克风 PCM → VAD/KWS → 状态机 → ASR/LLM/TTS → 事件队列 + PCM 环形缓冲。
//!
//! 线程模型：
//! - **音频线程**：Java 每 20ms 调一次 `push_pcm`，只做 DSP 与入队，绝不阻塞网络；
//! - **工作线程**：串行处理「识别 → 思考 → 合成」，所有网络都在这里；
//! - **播放线程**：Java 通过 `tts_pcm_read` 拉取云端 TTS 的 PCM。
//!
//! 打断仲裁在音频线程内完成（延迟最低），通过 `Shared::interrupt` 让工作线程尽快放弃。

use std::collections::VecDeque;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::{channel, sync_channel, Receiver, RecvTimeoutError, Sender, SyncSender};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use base64::Engine as _;
use serde_json::{json, Value};

use crate::alarm::{Alarm, Ctx as AlarmCtx};
use crate::book::{self, BookPlayRequest};
use crate::civil;
use crate::holiday::{self, Holidays};
use crate::config::Config;
use crate::dsp::dynamics::DynamicsProcessor;
use crate::dsp::kws::{self, Kws, KwsConfig, Template};
use crate::dsp::resample;
use crate::dsp::vad::{Vad, VadConfig};
use crate::event::Event;
use crate::memory;
use crate::music;
use crate::net::{asr, deepseek_web, doubao, doubao_tts, llm, tts, weather};
use crate::skills;
use crate::state::{now_ms, BargeMode, EchoGate, Session, State};
use crate::tools;
use crate::turn::{execute_tool_once, stage_budget_ms, strip_wake_words, ASR_BUDGET_MS, LLM_ROUND_BUDGET_MS, TURN_TOTAL_BUDGET_MS};
use crate::speech::{run_sentence_tts_worker, SentenceSplitter};

const FRAME: usize = 320; // 20ms @16k
pub(crate) const HOP: usize = 160; // 10ms @16k
pub(crate) const SR: u32 = 16000;
/// 播报排空后进入追问窗口的额外静音保护（Java 侧 OnDrained 已等过硬件缓冲，80ms 足够）。
const FOLLOWUP_GUARD_MS: u64 = 80;
/// 单轮录音的硬上限（防录音失控）：按本轮总录音长度计，超过才强制收尾。
/// 60s 给长句、思考停顿留足余量，避免用户还没说完就被从句子中间截断。
const MAX_UTTERANCE_MS: u32 = 60_000;
/// 说完判定：连续静音超过 1.6s 才收尾。
/// 1.1s 会把正常思考停顿（尤其说长句时的换气/想词）当成说完；
/// 句尾只由这里的本地 VAD 决定。
const END_SILENCE_MS: u32 = 1600;
const LISTEN_TIMEOUT_MS: u64 = 8000;
/// 聆听中稳态噪声识别：观察窗口 1s（50 帧），满 0.8s 后若整段都高于原人声门槛
/// 且波动幅度 < 4.5dB，判定为环境底噪（如切到 VOICE_COMMUNICATION 后电平整体抬高），
/// 重新标定底噪并丢弃这段噪声，避免它被当成「用户一直在说话」拖到 60s 硬上限才收尾。
pub(crate) const LISTEN_RMS_WINDOW: usize = 50;
pub(crate) const STEADY_NOISE_MIN_FRAMES: usize = 40;
pub(crate) const STEADY_NOISE_RANGE_DB: f32 = 4.5;
/// 说完话后的底噪回落识别：观察窗口内整段都比「本轮人声峰值」低 >= 10 dB 且波动 < 8 dB，
/// 判定为抬高的背景噪声（例如 AGC 尾段或切音源后的底噪），重标定底噪并保留已录语音尽快收尾。
pub(crate) const POST_SPEECH_STEADY_RANGE_DB: f32 = 8.0;
pub(crate) const POST_SPEECH_DROP_FROM_PEAK_DB: f32 = 10.0;
/// 聆听期底噪余量（dB）：比默认 6dB 略宽，减少轻微环境噪声误判为人声。
pub(crate) const NOISE_MARGIN_DB: f32 = 7.0;
/// 相对人声门限：确认开口后，比本轮平滑人声电平低 >= 14dB 的帧视为环境噪声而非继续说话。
pub(crate) const SPEECH_REL_DROP_DB: f32 = 14.0;
/// 静音收尾防抖：说话确认后，偶发 < 120ms 的噪声尖峰不重置静音计时。
pub(crate) const VOICE_DEBOUNCE_MS: u32 = 120;
/// 开口确认和静默占比计时必须使用相同的人声时长。
pub(crate) const VOICE_CONFIRM_MS: u32 = 160;
/// 滚动 2s 窗口（100 帧）用第 20 百分位（p20）追踪真实环境底噪。
pub(crate) const LISTEN_FLOOR_WINDOW: usize = 100;
/// 滚动 2.5s 静默占比兜底：若最近 2.5s 内 >= 80% 为非人声且 >= 1.6s 没有确认开口，
/// 即使中间夹杂偶发噪声尖峰也收尾结束聆听。
pub(crate) const QUIET_WINDOW_FRAMES: usize = 125;
pub(crate) const QUIET_WINDOW_RATIO: f32 = 0.80;
/// 唤醒应答「我在」期间等待 Java 回调 `wake_ack_done` 的兜底超时；
/// 正常约 0.5s 内就会收到精确的播完通知，超时仅防异常状态下永久卡在 Waked。
const WAKED_FALLBACK_MS: u64 = 2000;
const DIRECT_THINKING_TIMEOUT_MS: u64 = TURN_TOTAL_BUDGET_MS;
const ENROLL_TAKE_MAX_MS: u32 = 3000;
const ENROLL_TAKE_END_SILENCE_MS: u32 = 600;
const ENROLL_TAKES: usize = 3;

// ───────────────────────── 共享状态 ─────────────────────────

pub struct Shared {
    /// 应用私有目录（供工具层读写长期记忆等）
    files_dir: Mutex<PathBuf>,
    /// 法定节假日日历（供闹钟规则与 UI 查询）
    holidays: Mutex<Holidays>,
    events: Mutex<VecDeque<Event>>,
    tts_pcm: Mutex<VecDeque<i16>>,
    tts_rate: Mutex<u32>,
    /// TTS 流是否已结束（true 且队列空时 tts_read 返回 -1 通知播放端收口）
    tts_eos: AtomicBool,
    /// TTS 流代次：每次新流或 tts_clear 递增，防止旧合成线程延迟返回后污染新回合
    tts_gen: AtomicU64,
    /// 工作线程需要尽快放弃当前回合
    interrupt: AtomicBool,
    /// 轮次号只增不减；active_turn 指向当前仍有效的轮次（0 表示无有效轮次）
    turn_seq: AtomicU64,
    active_turn: AtomicU64,
    /// 阶段三耗时与会话诊断（ASR/模型首字/工具耗时、会话模式、字节数、限流与登录状态）
    stage_metrics: Mutex<metrics::StageMetrics>,
    pub playing: AtomicBool,
}

impl Shared {
    pub(crate) fn new() -> Shared {
        Shared {
            files_dir: Mutex::new(std::env::temp_dir().join("tangbao-files-tmp")),
            holidays: Mutex::new(Holidays::new(std::env::temp_dir().join("tangbao-holidays-tmp"))),
            events: Mutex::new(VecDeque::new()),
            tts_pcm: Mutex::new(VecDeque::new()),
            tts_rate: Mutex::new(24000),
            tts_eos: AtomicBool::new(true),
            tts_gen: AtomicU64::new(0),
            interrupt: AtomicBool::new(false),
            turn_seq: AtomicU64::new(0),
            active_turn: AtomicU64::new(0),
            stage_metrics: Mutex::default(),
            playing: AtomicBool::new(false),
        }
    }

    pub fn files_dir(&self) -> PathBuf {
        self.files_dir.lock().unwrap().clone()
    }

    /// 开启新轮次：旧轮次立即失效，同时中止旧的网络流与 TTS 队列。
    pub fn new_turn(&self) -> u64 {
        let id = self.turn_seq.fetch_add(1, Ordering::SeqCst) + 1;
        self.active_turn.store(id, Ordering::SeqCst);
        self.interrupt.store(true, Ordering::SeqCst);
        self.tts_clear();
        id
    }

    pub(crate) fn interrupted(&self) -> bool {
        self.interrupt.load(Ordering::SeqCst)
    }

    pub(crate) fn set_interrupt(&self, value: bool) {
        self.interrupt.store(value, Ordering::SeqCst);
    }

    pub(crate) fn interrupt_flag(&self) -> &std::sync::atomic::AtomicBool {
        &self.interrupt
    }

    /// 合并更新阶段三诊断字段（仅数值/状态，不含凭据或对话正文）。
    pub(crate) fn set_stage_metrics(&self, patch: Value) {
        self.stage_metrics.lock().unwrap_or_else(|e| e.into_inner())
            .update(patch, Instant::now());
    }

    pub(crate) fn stage_metrics(&self) -> Value {
        self.stage_metrics.lock().unwrap_or_else(|e| e.into_inner())
            .snapshot(Instant::now())
    }

    pub fn active_turn(&self) -> u64 {
        self.active_turn.load(Ordering::SeqCst)
    }

    pub fn is_turn(&self, id: u64) -> bool {
        id != 0 && self.active_turn.load(Ordering::SeqCst) == id
    }

    pub fn invalidate_turn(&self, id: u64) {
        if id != 0 {
            let _ = self.active_turn.compare_exchange(
                id,
                0,
                Ordering::SeqCst,
                Ordering::SeqCst,
            );
        }
    }

    pub fn invalidate_active_turn(&self) {
        self.active_turn.store(0, Ordering::SeqCst);
    }

    pub fn push_event(&self, e: Event) {
        let mut q = self.events.lock().unwrap();
        if q.len() >= 512 {
            q.drain(0..256);
        }
        q.push_back(e);
    }

    pub fn poll_event(&self) -> Option<Event> {
        self.events.lock().unwrap().pop_front()
    }

    pub fn tts_available(&self) -> usize {
        self.tts_pcm.lock().unwrap().len() * 2
    }

    /// 读取 PCM 字节：有数据返回字节数（>0）；空且流已结束返回 -1；空且流进行中返回 0。
    pub fn tts_read(&self, out: &mut [u8]) -> isize {
        let mut q = self.tts_pcm.lock().unwrap();
        let max = out.len() / 2;
        let n = max.min(q.len());
        if n == 0 {
            return if self.tts_eos.load(Ordering::Acquire) {
                -1
            } else {
                0
            };
        }
        for i in 0..n {
            let s = q[i];
            out[i * 2] = (s & 0xff) as u8;
            out[i * 2 + 1] = ((s >> 8) & 0xff) as u8;
        }
        q.drain(0..n);
        (n * 2) as isize
    }

    pub fn tts_next_gen(&self) -> u64 {
        self.tts_gen.fetch_add(1, Ordering::AcqRel) + 1
    }

    pub fn tts_current_gen(&self) -> u64 {
        self.tts_gen.load(Ordering::Acquire)
    }

    pub fn tts_begin_stream_gen(&self, gen: u64, rate: u32) -> bool {
        let mut q = self.tts_pcm.lock().unwrap();
        if gen != self.tts_gen.load(Ordering::Acquire) {
            return false;
        }
        q.clear();
        *self.tts_rate.lock().unwrap() = rate.max(8_000);
        self.tts_eos.store(false, Ordering::Release);
        true
    }

    pub fn tts_push_gen(&self, gen: u64, pcm: &[i16], rate: u32) -> bool {
        let mut q = self.tts_pcm.lock().unwrap();
        if gen != self.tts_gen.load(Ordering::Acquire) {
            return false;
        }
        *self.tts_rate.lock().unwrap() = rate;
        q.extend(pcm.iter().copied());
        let cap = (rate as usize) * 60;
        while q.len() > cap {
            q.pop_front();
        }
        true
    }

    pub fn tts_finish_stream_gen(&self, gen: u64) -> bool {
        let _q = self.tts_pcm.lock().unwrap();
        if gen != self.tts_gen.load(Ordering::Acquire) {
            return false;
        }
        self.tts_eos.store(true, Ordering::Release);
        true
    }

    pub fn tts_begin_stream(&self, rate: u32) {
        let g = self.tts_next_gen();
        let _ = self.tts_begin_stream_gen(g, rate);
    }

    pub fn tts_finish_stream(&self) {
        self.tts_eos.store(true, Ordering::Release);
    }

    fn tts_clear_generation(&self, expected: Option<u64>) {
        let Some(gen) = expected else { return };
        let mut pcm = self.tts_pcm.lock().unwrap();
        if self.tts_gen.compare_exchange(
            gen, gen.wrapping_add(1), Ordering::AcqRel, Ordering::Acquire,
        ).is_ok() {
            pcm.clear();
            self.tts_eos.store(true, Ordering::Release);
        }
    }

    pub fn tts_clear(&self) {
        self.tts_gen.fetch_add(1, Ordering::AcqRel);
        self.tts_pcm.lock().unwrap().clear();
        self.tts_eos.store(true, Ordering::Release);
    }

    fn tts_push(&self, pcm: &[i16], rate: u32) {
        *self.tts_rate.lock().unwrap() = rate;
        let mut q = self.tts_pcm.lock().unwrap();
        q.extend(pcm.iter().copied());
        // 上限 60 秒，防止异常数据撑爆内存
        let cap = (rate as usize) * 60;
        while q.len() > cap {
            q.pop_front();
        }
    }

    pub fn tts_rate(&self) -> u32 {
        *self.tts_rate.lock().unwrap()
    }

    pub fn is_playing(&self) -> bool {
        self.playing.load(Ordering::Relaxed)
    }
}

mod capture;
#[cfg(test)]
mod replay;
mod metrics;
mod commands;
mod playback;
mod recognition;
use capture::Stream;

// ───────────────────────── 音频路径状态 ─────────────────────────

pub struct AudioPath {
    pub cfg: Config,
    pub(crate) vad: Vad,
    pub(crate) kws: Kws,
    /// 远场动态范围处理器（线性域，输入 16 kHz PCM）。
    dynamics: DynamicsProcessor,
    /// 运行时自动增益开关（由配置与 Java 状态同步共同维护）。
    auto_gain_on: bool,
    stream: Stream,
    pending: Vec<f32>,
    pub rec: Vec<f32>,
    pub(crate) preroll: VecDeque<f32>,
    pub had_speech: bool,
    /// 独立于 VAD 内部噪声底的「真实环境底噪」：VAD 在持续高环境声时会把噪声底冻结在
    /// 旧值（本机增益后底噪约 -30dBFS，冷启动时 VAD 初值却是 -56），于是永久判「说话中」。
    /// 睡眠与追问保护期用本基线，聆听时用它判断人声开口 / 静音收尾。
    pub(crate) ambient_db: f32,
    pub(crate) ambient_ready: bool,
    /// 待机期环境声连续高于 ambient_db 的时长；够久（>=1.5s）才认为环境底噪真的变响了
    pub(crate) ambient_loud_ms: u32,
    pub(crate) listen_ambient_db: f32,
    /// 本轮聆听中连续低于「人声门槛」的毫秒数（替代 VAD silent_ms 做说完判定）
    pub(crate) voice_idle_ms: u32,
    /// 本轮聆听中连续高于人声门槛的毫秒数（需持续够久才置 had_speech，滤掉切音源瞬间的爆音）
    pub(crate) voice_run_ms: u32,
    /// 本轮录音中累计高于人声门槛的有效人声毫秒数（不含预录缓存与尾部静音）
    pub(crate) utterance_voiced_ms: u32,
    /// 打断时带入录音的预录缓存毫秒数
    pub(crate) utterance_preroll_ms: u32,
    /// 聆听/追问中的近期帧 RMS（dBFS），用于识别并重新标定稳态环境噪声
    pub(crate) listen_rms: VecDeque<f32>,
    /// 本轮已确认人声的峰值 RMS（dBFS），用于区分「仍在说话」和「说完后抬高的底噪」
    pub(crate) listen_speech_peak_db: f32,
    /// 本轮平滑人声电平（抗单帧爆音），用于双门限相对人声收尾判定
    pub(crate) listen_speech_ref_db: f32,
    /// 滚动 2s RMS 窗口（p20 动态底噪追踪）
    pub(crate) listen_floor_win: VecDeque<f32>,
    /// 滚动 2.5s 是否有声历史（抗周期性短噪声的静默占比兜底）
    pub(crate) listen_voiced_hist: VecDeque<bool>,
    /// 距上次确认人声的毫秒数
    pub(crate) ms_since_sustained_speech: u32,
    /// 上次打印聆听诊断日志的 elapsed_ms（每 5s 一条，便于现场排障）
    last_listen_diag_ms: u32,
    /// 上次 Java 上报的采集源名称（切换源时触发重新标定）
    last_audio_source: String,
    /// 切音源后的重标定倒计时帧数（仅在尚未确认开口时用于吸收过渡爆音和底噪跳变）
    listen_reanchor_frames: u32,
    listen_reanchor_sum_db: f32,
    listen_reanchor_count: u32,
    listen_deadline: u64,
    /// 唤醒应答「我在」兜底截止时间（0 = 未在应答中）
    waked_deadline: u64,
    pub followup_deadline: u64,
    pub(crate) followup_guard_until_ms: u64,
    /// 追问窗口内本轮录音缓存是否已初始化。
    followup_recording_started: bool,
    last_wake_ms: u64,
    pub(crate) gate: EchoGate,
    pub(crate) state: State,
    pub(crate) thinking_since_ms: u64,
    pub(crate) playback_started_ms: u64,
    /// 强回声下退回关键词打断。
    pub(crate) force_keyword_barge: bool,
    /// 实时打断后的观察窗口：窗口内没有有效识别结果就记一次「疑似回声误打断」
    pub(crate) barge_suspect_until_ms: u64,
    /// 连续疑似回声误打断次数（60s 内）
    pub(crate) false_barge_count: u32,
    pub(crate) last_false_barge_ms: u64,
    /// 实时打断后这一轮录到的有效人声时长（不含预录缓存和尾部静音；0 = 没录到人声）
    pub(crate) barge_last_utterance_ms: u32,
    pub server_ended_turn: bool,
    pub end_after_playback: bool,
    pub(crate) level_db: f32,
    pub session: Session,
    /// 端侧 ASR：本轮录音留在这里等 Java 取走识别
    pub pending_utterance: Option<(u64, Vec<f32>)>,
    /// 当前聆听/对话轮次 ID（0 = 未分配）
    pub(crate) turn_id: u64,
    /// 端侧待识别录音所属轮次 ID
    pub(crate) pending_turn: u64,
    /// 端侧 ASR 引擎是否可用（Java 上报）
    pub asr_local_ready: bool,
    /// 端侧唤醒词引擎（sherpa-onnx KWS）是否可用：可用时唤醒/唤醒词打断都由 Java 判定，
    /// Rust 这边不再跑 MFCC+DTW 模板匹配（也就不再需要录制唤醒词）。
    pub kws_external: bool,
    /// Java 实际打开的采集链路是否带 AEC（VOICE_COMMUNICATION 的 HAL 链路或效果接口）。
    /// 不能用 AcousticEchoCanceler.isAvailable() 推断：HAL 通话 AEC 不通过该接口上报。
    pub aec_path: bool,
    // 录制
    enrolling: bool,
    enroll_name: String,
    enroll_buf: Vec<f32>,
    enroll_takes: usize,
    enroll_speech: bool,
    enroll_silent_ms: u32,
    templates: Vec<Template>,
    pub(crate) wake_dir: PathBuf,
    last_weather: Option<weather::Weather>,
    /// 最近一次模糊搜索命中的歌单列表（用于「播放第二个」等多轮选播）
    pub last_playlists: Vec<music::Playlist>,
}

impl AudioPath {
    pub(crate) fn new(cfg: Config, wake_dir: PathBuf) -> AudioPath {
        let kcfg = KwsConfig { threshold: cfg.wake_threshold(), cooldown_ms: cfg.wake.cooldown_ms, ..KwsConfig::default() };
        let templates = load_templates(&wake_dir);
        let mut kws = Kws::new(kcfg);
        kws.set_templates(templates.clone());
        let gate = EchoGate::new(cfg.dialog.barge_ratio, cfg.dialog.barge_min_ms, cfg.dialog.barge_grace_ms);
        let auto_gain_on = cfg.audio.auto_gain;
        AudioPath {
            stream: Stream::new(cfg.audio.sample_rate),
            vad: Vad::new(VadConfig::default()),
            kws,
            dynamics: DynamicsProcessor::new(SR as f32),
            auto_gain_on,
            cfg,
            pending: Vec::new(),
            rec: Vec::new(),
            preroll: VecDeque::new(),
            had_speech: false,
            ambient_db: -60.0,
            ambient_ready: false,
            ambient_loud_ms: 0,
            listen_ambient_db: -60.0,
            voice_idle_ms: 0,
            voice_run_ms: 0,
            utterance_voiced_ms: 0,
            utterance_preroll_ms: 0,
            listen_rms: VecDeque::new(),
            listen_speech_peak_db: -90.0,
            listen_speech_ref_db: -90.0,
            listen_floor_win: VecDeque::new(),
            listen_voiced_hist: VecDeque::new(),
            ms_since_sustained_speech: 0,
            last_listen_diag_ms: 0,
            last_audio_source: String::new(),
            listen_reanchor_frames: 0,
            listen_reanchor_sum_db: 0.0,
            listen_reanchor_count: 0,
            listen_deadline: 0,
            waked_deadline: 0,
            followup_deadline: 0,
            followup_guard_until_ms: 0,
            followup_recording_started: false,
            last_wake_ms: 0,
            gate,
            state: State::Sleep,
            thinking_since_ms: 0,
            playback_started_ms: 0,
            force_keyword_barge: false,
            barge_suspect_until_ms: 0,
            false_barge_count: 0,
            last_false_barge_ms: 0,
            barge_last_utterance_ms: 0,
            server_ended_turn: false,
            end_after_playback: false,
            level_db: -90.0,
            session: Session::default(),
            pending_utterance: None,
            turn_id: 0,
            pending_turn: 0,
            asr_local_ready: false,
            kws_external: false,
            aec_path: false,
            enrolling: false,
            enroll_name: String::new(),
            enroll_buf: Vec::new(),
            enroll_takes: 0,
            enroll_speech: false,
            enroll_silent_ms: 0,
            templates,
            wake_dir,
            last_weather: None,
            last_playlists: Vec::new(),
        }
    }

    #[cfg(test)]
    pub(crate) fn new_for_test(cfg: Config, wake_dir: PathBuf) -> AudioPath {
        Self::new(cfg, wake_dir)
    }

    pub fn set_state(&mut self, shared: &Shared, s: State) {
        // 轮数只限制一次连续追问，独立于本地历史和网页服务端的请求计数。
        if self.state == State::Sleep && matches!(s, State::Waked | State::Listening | State::Thinking) {
            self.session.turns = 0;
        }
        if s != State::Thinking {
            self.pending_utterance = None;
        }
        if s == State::Thinking {
            self.thinking_since_ms = now_ms();
        }
        if self.state != s {
            self.state = s;
            shared.push_event(Event::State { state: s.as_str().to_string(), since_ms: now_ms() });
        }
    }

    fn apply_cfg(&mut self, cfg: Config) {
        if self.cfg.weather != cfg.weather {
            self.last_weather = None;
        }
        let kcfg = KwsConfig { threshold: cfg.wake_threshold(), cooldown_ms: cfg.wake.cooldown_ms, ..KwsConfig::default() };
        self.kws = Kws::new(kcfg);
        self.kws.set_templates(self.templates.clone());
        let barge_changed = self.cfg.dialog.barge_in != cfg.dialog.barge_in
            || (self.cfg.dialog.barge_ratio - cfg.dialog.barge_ratio).abs() > 1e-4
            || self.cfg.dialog.barge_min_ms != cfg.dialog.barge_min_ms
            || self.cfg.dialog.barge_auto_fallback != cfg.dialog.barge_auto_fallback;
        self.gate.configure(cfg.dialog.barge_ratio, cfg.dialog.barge_min_ms, cfg.dialog.barge_grace_ms);
        // 只有用户改了打断设置才重新给这台设备一次机会；音量/界面等无关配置不要清降级状态
        if barge_changed {
            self.force_keyword_barge = false;
            self.false_barge_count = 0;
            self.barge_suspect_until_ms = 0;
            self.barge_last_utterance_ms = 0;
        }
        if cfg.audio.sample_rate != self.stream.sr_in {
            self.stream = Stream::new(cfg.audio.sample_rate);
        }
        if cfg.audio.auto_gain != self.auto_gain_on {
            if !cfg.audio.auto_gain {
                self.dynamics.reset();
            }
            self.auto_gain_on = cfg.audio.auto_gain;
        }
        self.cfg = cfg;
    }

    fn on_frame(&mut self, frame: &[f32], now: u64, shared: &Shared, tx: &Sender<Job>) {
        let vf = self.vad.push(frame);
        self.level_db = vf.rms_db;

        // 只保存当前回答期间的麦克风 PCM，避免把上一轮命令拼到下一轮。
        if matches!(self.state, State::Speaking | State::Thinking) {
            self.preroll.extend(frame.iter().copied());
            let excess = self.preroll.len().saturating_sub(SR as usize * 14 / 10);
            self.preroll.drain(..excess);
        } else {
            self.preroll.clear();
        }
        self.check_barge_suspect(shared, now);

        if self.enrolling {
            // 自动分段：说完一句（600ms 静音）或单次超过 3s 就收一次样，
            // 连续收满 3 次自动完成——用户只需要按提示把唤醒词说三遍。
            self.enroll_buf.extend_from_slice(frame);
            // 用「相对噪声底 6dB」判断安静，而不是 vf.is_speech：
            // is_speech 带 500ms hangover，会把收尾拖到 1.1s 之后，导致取样窗口过长。
            let quiet = vf.rms_db < self.vad.noise_db() + 6.0;
            if !quiet {
                self.enroll_speech = true;
                self.enroll_silent_ms = 0;
            } else if self.enroll_speech {
                self.enroll_silent_ms += 20;
            }
            let too_long = self.enroll_buf.len() * 1000 / SR as usize >= ENROLL_TAKE_MAX_MS as usize;
            let ended = self.enroll_speech && self.enroll_silent_ms >= ENROLL_TAKE_END_SILENCE_MS;
            if too_long || ended {
                self.finish_take(shared);
            }
            return;
        }

        // 采集源切换后立即消耗过渡帧，不能等追问确认开口后才清除录音。
        if self.listen_reanchor_frames > 0
            && (self.state == State::Listening
                || (self.state == State::Followup && now <= self.followup_deadline))
        {
            self.listen_reanchor_frames -= 1;
            self.listen_reanchor_sum_db += vf.rms_db;
            self.listen_reanchor_count += 1;
            self.voice_run_ms = 0;
            self.voice_idle_ms = 0;
            self.rec.clear();
            self.utterance_voiced_ms = 0;
            self.utterance_preroll_ms = 0;
            if self.listen_reanchor_frames == 0 && self.listen_reanchor_count > 0 {
                let avg = self.listen_reanchor_sum_db / self.listen_reanchor_count as f32;
                self.listen_ambient_db = avg;
                self.ambient_db = avg;
                self.ambient_ready = true;
                self.listen_reanchor_sum_db = 0.0;
                self.listen_reanchor_count = 0;
                self.listen_rms.clear();
            }
            return;
        }

        match self.state {
            State::Sleep => {
                // 睡眠期标定环境底噪（独立于 VAD 内部噪声底，后者在环境声持续高于
                // 初值时会被冻结成旧值，导致 VAD 永久判语音、追问窗口自说自话）。
                // 向上只给极慢的跟随速度：唤醒词/说话不能把底噪抬上去。
                self.track_ambient_quiet(vf.rms_db, 0.08);
                if !self.cfg.wake.enabled || self.kws_external {
                    // 端侧 KWS 可用时唤醒判定在 Java（命令 wake_hit 回来），这里不再跑模板匹配
                    return;
                }
                for chunk in frame.chunks(HOP) {
                    if let Some(hit) = self.kws.push(chunk) {
                        if now.saturating_sub(self.last_wake_ms) < self.cfg.wake.cooldown_ms as u64 {
                            continue;
                        }
                        self.last_wake_ms = now;
                        shared.push_event(Event::Wake { word: hit.name, score: hit.score });
                        self.enter_waked(shared, now);
                        return;
                    }
                }
            }
            State::Waked => {
                // 等待「我在」应答音播完：丢弃期间所有帧，避免自激进 VAD/ASR；
                // 正常由 Java 的 wake_ack_done 推进到 Listening，超时则兜底进入聆听。
                self.vad.clear_speech();
                self.rec.clear();
                self.had_speech = false;
                if self.waked_deadline > 0 && now >= self.waked_deadline {
                    self.begin_listen(shared, now);
                }
                return;
            }
            State::Listening => {
                if self.absorb_steady_noise(vf.rms_db, shared) {
                    return;
                }
                self.rec.extend_from_slice(frame);
                let frame_ms = (frame.len() * 1000 / SR as usize).max(1) as u32;
                let (_voiced, thr_db) = self.eval_listen_frame(vf.rms_db, frame_ms);
                let elapsed_ms = (self.rec.len() * 1000 / SR as usize) as u32;
                let quiet_ratio = self.listen_quiet_ratio();
                if self.had_speech && elapsed_ms >= self.last_listen_diag_ms.saturating_add(5000) {
                    self.last_listen_diag_ms = elapsed_ms;
                    shared.push_event(Event::Log {
                        level: "info".into(),
                        msg: format!(
                            "聆听持续中：elapsed={}ms rms={:.1}dB ambient={:.1}dB thr={:.1}dB ref={:.1}dB idle={}ms quiet={:.0}%",
                            elapsed_ms, vf.rms_db, self.listen_ambient_db, thr_db, self.listen_speech_ref_db,
                            self.voice_idle_ms, quiet_ratio * 100.0
                        ),
                    });
                }
                let end_by_quiet_ratio = self.had_speech
                    && self.listen_voiced_hist.len() >= QUIET_WINDOW_FRAMES
                    && quiet_ratio >= QUIET_WINDOW_RATIO
                    && self.ms_since_sustained_speech >= END_SILENCE_MS;
                let end_by_silence = self.had_speech
                    && (self.voice_idle_ms >= END_SILENCE_MS || end_by_quiet_ratio)
                    && elapsed_ms > 500;
                if end_by_silence || elapsed_ms >= MAX_UTTERANCE_MS {
                    self.finalize_utterance(shared, tx, now);
                } else if !self.had_speech && now > self.listen_deadline {
                    // 唤醒后没人说话
                    shared.push_event(Event::Log {
                        level: "info".into(),
                        msg: "唤醒后未检测到语音，回到待机".into(),
                    });
                    self.rec.clear();
                    shared.invalidate_turn(self.turn_id);
                    self.set_state(shared, State::Sleep);
                }
            }
            State::Followup => {
                // 保护期只做底噪跟踪；保护期结束立刻开云端上行并开始录音缓存，
                // 不能等 VAD 检测到说话后再开始（会丢掉用户紧接着说的第一个字）。
                if now < self.followup_guard_until_ms {
                    self.track_ambient(vf.rms_db, 0.25);
                    return;
                }
                if !self.followup_recording_started {
                    self.followup_recording_started = true;
                    self.turn_id = shared.new_turn();
                    self.pending_turn = 0;
                    self.vad.clear_speech();
                    self.voice_idle_ms = 0;
                    self.voice_run_ms = 0;
                    self.rec.clear();
                    self.had_speech = false;
                    self.listen_ambient_db = if self.ambient_ready {
                        self.ambient_db
                    } else {
                        self.vad.noise_db()
                    };
                    self.listen_rms.clear();
                    self.listen_speech_peak_db = -90.0;
                    self.listen_speech_ref_db = -90.0;
                    self.listen_floor_win.clear();
                    self.listen_voiced_hist.clear();
                    self.ms_since_sustained_speech = 0;
                    self.last_listen_diag_ms = 0;
                }
                if self.absorb_steady_noise(vf.rms_db, shared) {
                    return;
                }
                self.rec.extend_from_slice(frame);
                let frame_ms = (frame.len() * 1000 / SR as usize).max(1) as u32;
                let (_voiced, thr_db) = self.eval_listen_frame(vf.rms_db, frame_ms);
                if self.had_speech {
                    shared.push_event(Event::Log {
                        level: "debug".into(),
                        msg: format!(
                            "追问开口 guard_end+{}ms rms={:.1} floor={:.1} thr={:.1} run={}ms aec={}",
                            now.saturating_sub(self.followup_guard_until_ms),
                            vf.rms_db, self.listen_ambient_db, thr_db, self.voice_run_ms, self.aec_path
                        ),
                    });
                    // 确认用户开口后切到 Listening（STT 只在该状态被接受），
                    // 录音缓存与上行都不重置，句首已经完整保留。
                    if self.state == State::Followup {
                        self.listen_deadline = now + LISTEN_TIMEOUT_MS;
                        self.set_state(shared, State::Listening);
                    }
                    let elapsed_ms = (self.rec.len() * 1000 / SR as usize) as u32;
                    let end_by_quiet_ratio = self.listen_voiced_hist.len() >= QUIET_WINDOW_FRAMES
                        && self.listen_quiet_ratio() >= QUIET_WINDOW_RATIO
                        && self.ms_since_sustained_speech >= END_SILENCE_MS;
                    let end_by_silence = (self.voice_idle_ms >= END_SILENCE_MS || end_by_quiet_ratio)
                        && elapsed_ms > 500;
                    if end_by_silence {
                        self.finalize_utterance(shared, tx, now);
                    }
                } else if now > self.followup_deadline {
                    self.rec.clear();
                    self.had_speech = false;
                    self.vad.clear_speech();
                    self.followup_recording_started = false;
                    shared.invalidate_turn(self.turn_id);
                    self.set_state(shared, State::Sleep);
                }
            }
            State::Speaking => {
                if self.handle_barge_in(frame, &vf, now, shared) {
                    return;
                }
            }
            State::Thinking => {
                // 端侧识别等太久（>10s）就放弃这一轮，别一直卡在思考中
                if let Some((id, _)) = &self.pending_utterance {
                    if now.saturating_sub(*id) > 10_000 {
                        self.pending_utterance = None;
                        shared.push_event(Event::error("asr", "端侧识别超时，请再说一次"));
                        self.set_state(shared, State::Sleep);
                    }
                } else {
                    let limit_ms = DIRECT_THINKING_TIMEOUT_MS;
                    if self.thinking_since_ms > 0
                        && now.saturating_sub(self.thinking_since_ms) > limit_ms
                    {
                        // 弱网长时间无响应：兜底恢复到待机，防止 UI/状态机卡死在思考中
                        self.thinking_since_ms = 0;
                        shared.invalidate_active_turn();
                        shared.interrupt.store(true, Ordering::SeqCst);
                        shared.tts_clear();
                        shared.playing.store(false, Ordering::SeqCst);
                        shared.push_event(Event::error("llm", "模型回复超时，请再说一次"));
                        self.set_state(shared, State::Sleep);
                    }
                }
            }
        }
    }

    /// 端侧 KWS 命中唤醒词（Java 发来的 `wake_hit`）。
    ///
    /// - 待机 / 追问窗口：正常唤醒，进入聆听；
    /// - 播报中 / 思考中：当作「唤醒词打断」（受 `dialog.bargeIn` 约束）。
    pub fn external_wake(&mut self, shared: &Shared, word: &str, score: f32) {
        let now = now_ms();
        match self.state {
            State::Sleep | State::Followup => {
                if !self.cfg.wake.enabled {
                    return;
                }
                if now.saturating_sub(self.last_wake_ms) < self.cfg.wake.cooldown_ms as u64 {
                    return;
                }
                self.last_wake_ms = now;
                shared.push_event(Event::Wake { word: word.to_string(), score });
                self.enter_waked(shared, now);
            }
            State::Speaking | State::Thinking => {
                if BargeMode::parse(&self.cfg.dialog.barge_in) == BargeMode::Off {
                    return;
                }
                shared.push_event(Event::Log {
                    level: "info".into(),
                    msg: format!("唤醒词打断：{}", word),
                });
                self.interrupt(shared, "keyword", score, now);
            }
            _ => {}
        }
    }

    fn enter_waked(&mut self, shared: &Shared, now: u64) {
        self.followup_recording_started = false;
        self.rec.clear();
        self.had_speech = false;
        self.vad.clear_speech();
        self.preroll.clear();
        self.kws.reset();
        self.listen_deadline = 0;
        self.waked_deadline = now + WAKED_FALLBACK_MS;
        self.set_state(shared, State::Waked);
    }

    pub(crate) fn begin_listen(&mut self, shared: &Shared, now: u64) {
        self.turn_id = shared.new_turn();
        self.pending_turn = 0;
        self.waked_deadline = 0;
        self.followup_recording_started = false;
        self.rec.clear();
        self.had_speech = false;
        self.voice_idle_ms = 0;
        self.voice_run_ms = 0;
        self.utterance_voiced_ms = 0;
        self.utterance_preroll_ms = 0;
        self.listen_rms.clear();
        self.listen_speech_peak_db = -90.0;
        self.listen_speech_ref_db = -90.0;
        self.listen_floor_win.clear();
        self.listen_voiced_hist.clear();
        self.ms_since_sustained_speech = 0;
        self.last_listen_diag_ms = 0;
        self.listen_reanchor_frames = 0;
        self.listen_reanchor_sum_db = 0.0;
        self.listen_reanchor_count = 0;
        self.listen_ambient_db = if self.ambient_ready { self.ambient_db } else { self.vad.noise_db() };
        self.server_ended_turn = false;
        self.end_after_playback = false;
        self.vad.clear_speech();
        self.listen_deadline = now + LISTEN_TIMEOUT_MS;
        self.barge_last_utterance_ms = 0;
        self.kws.reset();
        self.preroll.clear();
        self.set_state(shared, State::Listening);
    }

    /// 只改内部状态（状态事件由调用方自行发送，避免重复）。
    pub(crate) fn set_state_state_only(&mut self, s: State) {
        self.state = s;
    }

    fn finalize_utterance(&mut self, shared: &Shared, tx: &Sender<Job>, _now: u64) {
        let pcm = std::mem::take(&mut self.rec);
        let ms = pcm.len() * 1000 / SR as usize;
        // 把总时长拆成有效人声、预录缓存和尾部静音，回声疑似判定只认有效人声，
        // 避免短促回声加上 1.6s 收尾静音后被当成「说了超过 2 秒」而漏计。
        let voiced_ms = std::mem::take(&mut self.utterance_voiced_ms);
        let preroll_ms = std::mem::take(&mut self.utterance_preroll_ms);
        let tail_ms = self.voice_idle_ms;
        let turn_id = self.turn_id;
        if turn_id == 0 || !shared.is_turn(turn_id) {
            // 旧轮次的录音在新请求/打断/停止后才收尾：直接丢弃，不覆盖新状态。
            self.had_speech = false;
            return;
        }
        if ms < 250 || !self.had_speech {
            self.set_state(shared, State::Sleep);
            return;
        }
        self.had_speech = false;
        if self.barge_suspect_until_ms > 0 {
            self.barge_last_utterance_ms = voiced_ms;
        }
        shared.interrupt.store(false, Ordering::SeqCst);
        // 端侧识别：把录音留给 Java 取走，等 asr_result 回来
        // （豆包 ASR 在 Rust 工作线程里同步识别，不走这条 sherpa 路径）
        if !self.cfg.asr.provider.eq_ignore_ascii_case("doubao")
            && self.asr_local_ready
        {
            let id = _now;
            self.pending_utterance = Some((id, pcm));
            self.pending_turn = turn_id;
            self.set_state(shared, State::Thinking);
            shared.push_event(Event::Utterance {
                id,
                samples: (ms as u64) * 16,
                sample_rate: 16_000,
                turn_id,
            });
            shared.push_event(Event::Log {
                level: "debug".into(),
                msg: format!(
                    "录音 {} ms（人声 {} ms、预录 {} ms、尾部静音 {} ms）交给端侧识别",
                    ms, voiced_ms, preroll_ms, tail_ms
                ),
            });
            return;
        }

        self.set_state(shared, State::Thinking);
        shared.push_event(Event::Log {
            level: "debug".into(),
            msg: format!(
                "录音 {} ms（人声 {} ms、预录 {} ms、尾部静音 {} ms），送去识别 followup={} idle={}ms",
                ms, voiced_ms, preroll_ms, tail_ms, self.followup_recording_started, tail_ms
            ),
        });
        let _ = tx.send(Job::Utterance(pcm, self.followup_recording_started, turn_id));
    }

    /// 本地媒体（音乐/绘本）开始播放：立即退出实时对话，回到待机。
    ///
    /// 绘本等媒体开始播放后，设备不应该再停留在聆听/追问/思考/播报态：
    /// 要中止进行中的回复并清掉连续对话的追问窗口，
    /// 否则外放的绘本语音会被 VAD 当成用户说话，反而又进入 Listening。
    pub fn exit_conversation(&mut self, shared: &Shared) {
        let prev = self.state;
        if prev == State::Sleep {
            return;
        }
        if matches!(prev, State::Thinking | State::Speaking) {
            shared.tts_clear();
            shared.playing.store(false, Ordering::SeqCst);
        }
        self.gate.end();
        self.rec.clear();
        self.had_speech = false;
        self.vad.clear_speech();
        self.server_ended_turn = false;
        self.end_after_playback = false;
        self.listen_deadline = 0;
        self.waked_deadline = 0;
        self.followup_deadline = 0;
        self.followup_recording_started = false;
        shared.invalidate_turn(self.turn_id);
        self.set_state(shared, State::Sleep);
    }

    // ── 唤醒词模板 ──

    fn enroll_start(&mut self, shared: &Shared, name: &str) {
        self.enrolling = true;
        self.enroll_name = name.to_string();
        self.enroll_buf.clear();
        self.enroll_takes = 0;
        self.enroll_speech = false;
        self.enroll_silent_ms = 0;
        shared.push_event(Event::Enroll {
            stage: "start".into(),
            ok: true,
            msg: format!("请说：{}（第 1/{} 次）", name, ENROLL_TAKES),
        });
    }

    /// 收一次样：抽模板 → 落盘 → 提示下一遍；满 3 次即完成。
    fn finish_take(&mut self, shared: &Shared) {
        let buf = std::mem::take(&mut self.enroll_buf);
        self.enroll_speech = false;
        self.enroll_silent_ms = 0;
        let kcfg = KwsConfig { threshold: self.cfg.wake_threshold(), ..KwsConfig::default() };
        match kws::extract_template(&self.enroll_name, &buf, &kcfg) {
            Some(t) => {
                self.templates.push(t);
                self.enroll_takes += 1;
                let _ = save_templates(&self.wake_dir, &self.templates);
                self.kws.set_templates(self.templates.clone());
                if self.enroll_takes >= ENROLL_TAKES {
                    self.enrolling = false;
                    shared.push_event(Event::Enroll {
                        stage: "ok".into(),
                        ok: true,
                        msg: format!("已记住「{}」，共 {} 遍", self.enroll_name, self.enroll_takes),
                    });
                } else {
                    shared.push_event(Event::Enroll {
                        stage: "sampling".into(),
                        ok: true,
                        msg: format!(
                            "第 {} 遍已记录，请再说一次（第 {}/{} 次）",
                            self.enroll_takes,
                            self.enroll_takes + 1,
                            ENROLL_TAKES
                        ),
                    });
                }
            }
            None => {
                shared.push_event(Event::Enroll {
                    stage: "fail".into(),
                    ok: false,
                    msg: "这一遍没听清，请靠近一点再说一次".into(),
                });
            }
        }
    }

    /// 用户点「完成」：把手里这一遍收掉，只要至少有一遍就成功。
    fn enroll_stop(&mut self, shared: &Shared) -> bool {
        if !self.enrolling {
            return !self.templates.is_empty();
        }
        if self.enroll_speech && !self.enroll_buf.is_empty() {
            self.finish_take(shared);
        }
        self.enrolling = false;
        let ok = self.enroll_takes > 0;
        if ok {
            shared.push_event(Event::Enroll {
                stage: "ok".into(),
                ok: true,
                msg: format!("已记住「{}」，共 {} 遍", self.enroll_name, self.enroll_takes),
            });
        } else {
            shared.push_event(Event::Enroll {
                stage: "fail".into(),
                ok: false,
                msg: "没有捕捉到清晰语音，请重试".into(),
            });
        }
        ok
    }

    fn delete_template(&mut self, name: &str) -> bool {
        let before = self.templates.len();
        self.templates.retain(|t| t.name != name);
        let removed = self.templates.len() != before;
        if removed {
            let _ = save_templates(&self.wake_dir, &self.templates);
            self.kws.set_templates(self.templates.clone());
        }
        removed
    }

    fn word_list(&self) -> Vec<String> {
        let mut v: Vec<String> = Vec::new();
        for t in &self.templates {
            if !v.contains(&t.name) {
                v.push(t.name.clone());
            }
        }
        v
    }
}

// ───────────────────────── 模板持久化 ─────────────────────────

fn safe_name(name: &str) -> String {
    let mut s = String::new();
    for b in name.as_bytes() {
        s.push_str(&format!("{:02x}", b));
    }
    if s.is_empty() {
        "word".to_string()
    } else {
        s
    }
}

fn load_templates(dir: &Path) -> Vec<Template> {
    let mut out = Vec::new();
    if let Ok(rd) = fs::read_dir(dir) {
        for e in rd.flatten() {
            let p = e.path();
            if p.extension().map(|x| x == "json").unwrap_or(false) {
                if let Ok(s) = fs::read_to_string(&p) {
                    if let Ok(v) = serde_json::from_str::<Value>(&s) {
                        let name = v.get("name").and_then(|x| x.as_str()).unwrap_or("唤醒词").to_string();
                        if let Some(takes) = v.get("takes").and_then(|x| x.as_array()) {
                            for tk in takes {
                                if let Ok(frames) =
                                    serde_json::from_value::<Vec<Vec<f32>>>(tk.clone())
                                {
                                    out.push(Template { name: name.clone(), frames });
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    out
}

fn save_templates(dir: &Path, all: &[Template]) -> std::io::Result<()> {
    let _ = fs::create_dir_all(dir);
    // 按名字分组
    let mut names: Vec<String> = Vec::new();
    for t in all {
        if !names.contains(&t.name) {
            names.push(t.name.clone());
        }
    }
    for n in &names {
        let takes: Vec<Value> = all
            .iter()
            .filter(|t| &t.name == n)
            .map(|t| json!(t.frames))
            .collect();
        let doc = json!({ "name": n, "takes": takes });
        let path = dir.join(format!("{}.json", safe_name(n)));
        fs::write(path, serde_json::to_string(&doc).unwrap_or_default())?;
    }
    Ok(())
}

// ───────────────────────── 工作线程 ─────────────────────────

pub enum Job {
    Utterance(Vec<f32>, bool, u64), // PCM、是否由自动追问窗口发起、轮次 ID
    /// 端侧识别或文字入口的文本、轮次 ID
    AsrText(String, u64),
    Weather { text: String, turn_id: u64, refresh: bool },
    Cmd(String, Value),
    Shutdown,
}

#[derive(Clone)]
struct Brain {
    bg_tx: SyncSender<Job>,
    web: Arc<Mutex<crate::net::web_dialog::WebDialog>>,
    shared: Arc<Shared>,
    audio: Arc<Mutex<AudioPath>>,
    /// 应用私有目录：豆包 ASR/LLM/TTS 的凭据与长期记忆写在这里
    files_dir: PathBuf,
}

impl Brain {
    fn cfg(&self) -> Config {
        self.audio.lock().unwrap().cfg.clone()
    }

    fn handle(&self, job: Job) {
        match job {
            Job::Utterance(pcm, followup, turn_id) => self.utterance(pcm, followup, turn_id),
            Job::AsrText(text, turn_id) => self.handle_text(text, turn_id),
            Job::Weather { text, turn_id, refresh } => self.answer_weather(text, turn_id, refresh),
            Job::Cmd(cmd, args) => self.command(&cmd, args),
            Job::Shutdown => {}
        }
    }

    fn apply_failover_switch(&self, switched: bool, used_id: &str, used_name: &str) {
        if !switched || used_id.trim().is_empty() {
            return;
        }
        {
            let mut a = self.audio.lock().unwrap();
            a.cfg.music.active_source_id = used_id.to_string();
            a.cfg.music.sync_legacy_from_active();
        }
        self.shared.push_event(Event::Log {
            level: "warn".into(),
            msg: format!("主音源不可用，已自动切换至「{}」", used_name),
        });
    }

    fn exec_playlist_search(
        &self,
        mcfg: &music::MusicConfig,
        query: &str,
        limit: usize,
    ) -> Result<Vec<music::Playlist>, String> {
        let list = music::search_playlists_fuzzy(mcfg, query, limit)?;
        self.audio.lock().unwrap().last_playlists = list.clone();
        Ok(list)
    }

    fn resolve_target_playlist(
        &self,
        mcfg: &music::MusicConfig,
        pid: &str,
        psrc: &str,
        pname: &str,
        index: Option<u32>,
        kw: &str,
    ) -> Result<music::Playlist, String> {
        let cache = { self.audio.lock().unwrap().last_playlists.clone() };
        if !pid.trim().is_empty() && !psrc.trim().is_empty() {
            let cached = cache
                .iter()
                .find(|p| p.id == pid.trim() && p.source.eq_ignore_ascii_case(psrc.trim()));
            return Ok(music::Playlist {
                id: pid.trim().to_string(),
                source: music::normalize_source_code(psrc)
                    .unwrap_or(psrc.trim())
                    .to_string(),
                name: if !pname.trim().is_empty() {
                    pname.trim().to_string()
                } else {
                    cached.map(|c| c.name.clone()).unwrap_or_else(|| "精选歌单".into())
                },
                author: cached.map(|c| c.author.clone()).unwrap_or_default(),
                track_count: cached.map(|c| c.track_count).unwrap_or(0),
                play_count: cached.map(|c| c.play_count).unwrap_or(0),
                desc: cached.map(|c| c.desc.clone()).unwrap_or_default(),
            });
        }
        if let Some(p) = music::match_cached_playlist(&cache, index, kw) {
            return Ok(p);
        }
        if let Some(idx) = index {
            if cache.is_empty() {
                return Err("当前还没有搜索过歌单，请先说要搜什么歌单".into());
            }
            return Err(format!("刚才只找到 {} 个歌单，没有第 {} 个", cache.len(), idx));
        }
        let clean = music::normalize_playlist_query(kw);
        if clean.is_empty() {
            return Err("请告诉我你要播放哪个歌单".into());
        }
        let found = self.exec_playlist_search(mcfg, &clean, 5)?;
        found
            .into_iter()
            .next()
            .ok_or_else(|| format!("没有找到「{}」相关歌单", clean))
    }

    fn exec_playlist_play(
        &self,
        cfg: &music::MusicConfig,
        target: &music::Playlist,
        mode: &str,
    ) -> Result<music::PlaylistPlay, String> {
        let res = music::play_playlist_with_failover(cfg, target, mode)?;
        self.apply_failover_switch(res.switched, &res.used_source_id, &res.used_source_name);
        Ok(res)
    }

    fn handle_playlist_voice(&self, cfg: &Config, intent: &skills::Intent, turn_id: u64) -> bool {
        if !self.shared.is_turn(turn_id) {
            return true;
        }
        match intent {
            skills::Intent::PlaylistSearch { query } => {
                let found = self.exec_playlist_search(&cfg.music, query, 5);
                if !self.shared.is_turn(turn_id) {
                    return true;
                }
                match found {
                    Ok(list) => {
                        let reply = format_playlist_search_speech(query, &list);
                        self.audio.lock().unwrap().end_after_playback = false;
                        self.shared.push_event(Event::ReplyFinal {
                            text: reply.clone(),
                            turn_id: self.shared.active_turn(),
                        });
                        self.speak(cfg, &reply);
                    }
                    Err(e) => {
                        let msg = format!("搜索歌单失败，{}", e);
                        self.shared.push_event(Event::error("music", &e));
                        self.speak(cfg, &msg);
                    }
                }
                true
            }
            skills::Intent::PlaylistPlay { query, index, play_mode } => {
                let kw = query.clone().unwrap_or_default();
                let mode = play_mode.as_deref().unwrap_or("order");
                let hint = if !kw.trim().is_empty() {
                    format!("好的，现在为你搜索{}歌单", kw.trim())
                } else {
                    "好的，现在为你搜索歌单".to_string()
                };
                self.shared.push_event(Event::MusicCue { text: hint });
                let resolved = self.resolve_target_playlist(&cfg.music, "", "", "", *index, &kw);
                if !self.shared.is_turn(turn_id) {
                    return true;
                }
                match resolved {
                    Ok(target) => {
                        let played = self.exec_playlist_play(&cfg.music, &target, mode);
                        if !self.shared.is_turn(turn_id) {
                            return true;
                        }
                        match played {
                        Ok(res) => {
                            let switched_source_id = if res.switched {
                                res.used_source_id.clone()
                            } else {
                                String::new()
                            };
                            self.shared.push_event(Event::MusicPlay {
                                track: res.track,
                                url: res.url,
                                tracks: res.tracks,
                                switched_source_id,
                                play_mode: res.play_mode,
                                playlist_name: res.playlist.name,
                            });
                            self.to_sleep();
                        }
                        Err(e) => {
                            let msg = format!("歌单播放失败，{}", e);
                            self.shared.push_event(Event::error("music", &e));
                            self.speak(cfg, &msg);
                        }
                        }
                    }
                    Err(e) => {
                        self.shared.push_event(Event::error("music", &e));
                        self.speak(cfg, &e);
                    }
                }
                true
            }
            _ => false,
        }
    }

    /// 已经拿到用户说的话（不管来自云端 ASR 还是端侧 ASR）：技能 → 端侧直连 LLM。
    fn handle_text(&self, text: String, turn_id: u64) {
        if turn_id == 0 || !self.shared.is_turn(turn_id) {
            return;
        }
        self.shared.interrupt.store(false, Ordering::SeqCst);
        // 任何来源的有效识别结果都说明用户确实说了话，撤销打断后的回声观察。
        self.audio.lock().unwrap().clear_barge_suspect();
        let cfg = self.cfg();
        let text = strip_wake_words(&text, &cfg.wake.words);
        if text.is_empty() {
            // 只喊了唤醒词/打断词：不再把唤醒词交给 LLM 编回答，回到等待追问/待机。
            self.after_turn(&cfg);
            return;
        }
        self.shared.push_event(Event::AsrFinal {
            text: text.clone(),
            turn_id,
        });

        // 告别语本地直接收口：不依赖大模型自觉调结束工具，短答后播完回待机、不再进追问聆听。
        if skills::is_goodbye_command(&text) {
            self.web.lock().unwrap().clear();
            let reply = if text.contains("晚安") {
                "晚安，好梦。"
            } else {
                "再见，有需要随时叫我。"
            };
            self.shared.push_event(Event::ReplyFinal {
                text: reply.to_string(),
                turn_id,
            });
            {
                let mut a = self.audio.lock().unwrap();
                a.session.push("user", &text);
                a.session.push("assistant", reply);
                a.session.turns += 1;
                // 提前置位，避免极短播报在 speak 返回前触发 on_playback_end 竞态
                a.end_after_playback = true;
            }
            self.speak(&cfg, reply);
            return;
        }

        // 本地技能优先：倒计时/音量/音乐/绘本/报时这类操作要求零延迟或直达音箱本地接口，
        // 命中就直接执行，不再走云端大模型。
        if cfg.skills.enabled {
            let has_cached_pl = !self.audio.lock().unwrap().last_playlists.is_empty();
            let intent = if has_cached_pl {
                if let Some((idx, mode)) = parse_contextual_playlist_index(&text) {
                    skills::Intent::PlaylistPlay {
                        query: None,
                        index: Some(idx),
                        play_mode: mode,
                    }
                } else {
                    skills::parse(&text)
                }
            } else {
                skills::parse(&text)
            };
            match &intent {
                skills::Intent::AskWeather => {
                    self.answer_weather(text, turn_id, false);
                    return;
                }
                skills::Intent::PlaylistSearch { .. } | skills::Intent::PlaylistPlay { .. } => {
                    if !cfg.music.ready() {
                        let msg = "还没有配置音乐源，请先在音乐设置里导入或配置音源";
                        self.shared.push_event(Event::error("music", msg));
                        self.speak(&cfg, msg);
                        return;
                    }
                    self.handle_playlist_voice(&cfg, &intent, turn_id);
                    return;
                }
                skills::Intent::BookPlay { query, random } => {
                    if !cfg.book.ready() {
                        // 家庭绘本馆没配置/没启用时，不能把「播放绘本」丢给云端：
                        // 云端没有本机绘本工具，只会凭空编一句「正在播放第 N 集」，既不播也不退出聆听。
                        // 本地直接说明原因，播完立刻回待机（不再停在追问/聆听窗口）。
                        let msg = "还没有配置家庭绘本馆服务，请先在音乐与技能设置里填写绘本服务地址";
                        self.shared.push_event(Event::error("book", "尚未配置并启用家庭绘本馆服务"));
                        self.shared.push_event(Event::Notice {
                            level: "warn".into(),
                            msg: msg.into(),
                        });
                        {
                            let mut a = self.audio.lock().unwrap();
                            a.end_after_playback = true;
                        }
                        self.speak(&cfg, msg);
                        return;
                    }
                    let req = BookPlayRequest {
                        query: query.clone().unwrap_or_default(),
                        random: *random || query.is_none(),
                        ..BookPlayRequest::default()
                    };
                    let book_res = book::resolve_play(&cfg.book, &req);
                    if !self.shared.is_turn(turn_id) {
                        return;
                    }
                    match book_res {
                        Ok(r) => {
                            self.shared.push_event(Event::MusicPlay {
                                track: r.track,
                                url: r.url,
                                tracks: r.tracks,
                                switched_source_id: String::new(),
                                play_mode: String::new(),
                                playlist_name: String::new(),
                            });
                            self.to_sleep();
                        }
                        Err(e) => {
                            let msg = format!("绘本播放失败，{}", e);
                            self.shared.push_event(Event::error("book", &e));
                            {
                                let mut a = self.audio.lock().unwrap();
                                a.end_after_playback = true;
                            }
                            self.speak(&cfg, &msg);
                        }
                    }
                    return;
                }
                _ if intent.is_local() => {
                    if !self.shared.is_turn(turn_id) {
                        return;
                    }
                    self.shared.push_event(Event::Skill {
                        intent: serde_json::to_value(&intent).unwrap_or(json!({})),
                    });
                    // 播歌/切歌/续播类意图随后即进入媒体播放，直接回待机，
                    // 避免搜歌或缓冲期间停留在追问窗口误录环境音。
                    if Self::should_sleep_after_local_skill(&intent) {
                        self.to_sleep();
                    } else {
                        // 播一句确认语由 Java 用系统 TTS 完成；这里只把状态收回到等待追问
                        self.after_turn(&cfg);
                    }
                    return;
                }
                _ => {}
            }
        }

        if !cfg.llm_is_reverse() && cfg.llm.endpoint.is_empty() {
            self.shared.push_event(Event::error(
                "config",
                "未配置对话模型，请到「AI 对话设置」里填写 LLM 地址",
            ));
            self.to_sleep();
            return;
        }

        self.handle_direct_llm(&cfg, text, turn_id);
    }

    /// 直连模式主通路：LLM Function Calling 工具循环（上限 5 轮）+ 按句并发流式 TTS 流水线。
    fn handle_direct_llm(&self, cfg: &Config, user_text: String, turn_id: u64) {
        const MAX_TOOL_ROUNDS: usize = 5;
        if !self.shared.is_turn(turn_id) {
            return;
        }
        let turn_deadline = Instant::now() + Duration::from_millis(TURN_TOTAL_BUDGET_MS);

        let history = {
            let audio = self.audio.lock().unwrap();
            let history = &audio.session.history;
            if crate::net::reverse_llm::is_reverse_provider(&cfg.llm.provider) {
                history[history.len().saturating_sub(2)..].to_vec()
            } else {
                history.clone()
            }
        };
        let tools_schema = tools::openai_tools_schema(&self.audio);

        let now_epoch_ms = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_millis() as i64)
            .unwrap_or(0);
        let (today, min_of_day) = civil::local_parts(now_epoch_ms, 480);
        let (hh, mm) = (min_of_day / 60, min_of_day % 60);
        // 用户手册：人设、设备能力与长期记忆。每分钟变化的当前时间单独拼在末尾，
        // 不计入手册指纹，避免时间变化被误判成手册修改而反复重建会话。
        let mut manual = format!(
            "{}\n如需控制音箱（音量、亮度、亮灭屏、打开/关闭应用、播歌、歌单、设闹钟、绘本、拍照等），请直接调用对应工具，完成后用简短自然的口语告知用户。",
            cfg.llm.system_prompt.trim()
        );
        manual.push_str("\n普通回复将直接朗读。用自然口语概述信息，省略网址、引用编号、代码、模板变量和内部字段名。工具调用仍严格遵循工具格式。");
        if cfg.llm.memory_enabled {
            let mem_block = memory::format_for_system_prompt(&self.files_dir);
            if !mem_block.is_empty() {
                manual.push('\n');
                manual.push_str(&mem_block);
            }
            manual.push_str("\n如果用户明确让你记住某件事，或提到重要的长期偏好、家人信息、习惯，可调用 memory_save 保存；如果让你忘掉某件事，可调用 memory_delete。");
        }
        if tools::should_mount_search_tool(&cfg.llm) {
            manual.push_str("\n遇到今天的新闻、实时价格、近期事件、赛事结果或你不确定的最新信息时，请主动调用 web_search 联网查询后再用简短口语回答。");
        }
        let dynamic = format!(
            "当前本机时间：{} {:02}:{:02}（{}）。",
            today.iso(),
            hh,
            mm,
            today.weekday_cn()
        );
        let sys_prompt = format!("{}\n{}", manual, dynamic);

        let mut messages: Vec<llm::ChatMessage> = Vec::with_capacity(history.len() + 6);
        messages.push(llm::ChatMessage::system(sys_prompt));
        for (role, content) in &history {
            if content.trim().is_empty() {
                continue;
            }
            if role.eq_ignore_ascii_case("assistant") {
                messages.push(llm::ChatMessage::assistant(content.clone()));
            } else {
                messages.push(llm::ChatMessage::user(content.clone()));
            }
        }
        messages.push(llm::ChatMessage::user(user_text.clone()));

        let mut lcfg = llm::LlmConfig {
            provider: cfg.llm.provider.clone(),
            files_dir: self.files_dir.clone(),
            endpoint: cfg.llm.endpoint.clone(),
            api_key: cfg.llm.api_key.clone(),
            model: cfg.llm.model.clone(),
            system_prompt: String::new(),
            max_tokens: cfg.llm.max_tokens,
            temperature: cfg.llm.temperature,
            reasoning_effort: cfg.llm.reasoning_effort.clone(),
            enable_native_search: tools::should_use_native_search(&cfg.llm),
            timeout_ms: LLM_ROUND_BUDGET_MS,
        };

        let use_stream_tts = cfg.tts.engine == "doubao"
            || (cfg.tts.engine == "cloud" && !cfg.tts.endpoint.is_empty());

        // 整轮对话（含多轮工具调用）共用单条有序按句 TTS 通道与唯一 stream_gen，
        // 彻底避免跨轮重复 tts_begin_stream / tts_finish_stream 冲突。
        let mut splitter = SentenceSplitter::new();
        let mut tts_tx: Option<Sender<String>> = None;
        let mut tts_handle: Option<JoinHandle<(bool, Option<String>)>> = None;
        // 失败或超时时只回收本次请求创建的流，旧请求不能清掉后来轮次的 PCM。
        let stream_gen = use_stream_tts.then(|| self.shared.tts_next_gen());
        if let Some(stream_gen) = stream_gen {
            let (stx, srx) = channel::<String>();
            let shared_c = self.shared.clone();
            let audio_c = self.audio.clone();
            let cfg_c = cfg.clone();
            let files_c = self.files_dir.clone();
            tts_handle = Some(thread::spawn(move || {
                run_sentence_tts_worker(srx, stream_gen, turn_id, shared_c, audio_c, cfg_c, files_c)
            }));
            tts_tx = Some(stx);
        }

        let mut final_reply = String::new();
        let mut any_end_conv = false;
        // 同一轮内已执行过的工具调用，重试或模型重复输出同样参数时直接复用结果，不重复产生副作用。
        let mut executed: Vec<((String, String), String)> = Vec::new();

        for round in 0..MAX_TOOL_ROUNDS {
            if !self.shared.is_turn(turn_id)
                || self.shared.interrupt.load(Ordering::SeqCst)
            {
                self.web.lock().unwrap().clear();
                drop(tts_tx);
                self.shared.tts_clear_generation(stream_gen);
                return;
            }
            let round_started = Instant::now();
            let now_i = round_started;
            let round_budget = stage_budget_ms(turn_deadline, LLM_ROUND_BUDGET_MS, now_i);
            if round_budget < 800 {
                self.web.lock().unwrap().clear();
                drop(tts_tx);
                self.shared.tts_clear_generation(stream_gen);
                if self.shared.is_turn(turn_id) {
                    self.shared.push_event(Event::error("llm", "本轮处理超时，请再说一次"));
                    self.to_sleep();
                }
                return;
            }
            lcfg.timeout_ms = round_budget;
            {
                let mut a = self.audio.lock().unwrap();
                a.thinking_since_ms = now_ms();
            }

            let shared = self.shared.clone();
            let audio_ref = self.audio.clone();
            let mut budget_hit = false;
            let mut first_delta_at: Option<Instant> = None;
            let mut split_metric_recorded = false;
            let mut sink = |delta: &str| -> bool {
                if !shared.is_turn(turn_id) || shared.interrupt.load(Ordering::SeqCst) {
                    return false;
                }
                if first_delta_at.is_none() && !delta.is_empty() {
                    first_delta_at = Some(Instant::now());
                }
                if Instant::now() >= turn_deadline {
                    budget_hit = true;
                    return false;
                }
                if let Ok(mut a) = audio_ref.try_lock() {
                    if a.state == State::Thinking {
                        a.thinking_since_ms = now_ms();
                    }
                }
                shared.push_event(Event::ReplyDelta {
                    text: delta.to_string(),
                    turn_id,
                });
                if let Some(ref tx) = tts_tx {
                    let segs = splitter.push(delta);
                    if !segs.is_empty() && !split_metric_recorded {
                        split_metric_recorded = true;
                        let split_ms = first_delta_at.map(|t| t.elapsed().as_millis() as u64).unwrap_or(0);
                        shared.set_stage_metrics(json!({ "tts_split_ms": split_ms }));
                    }
                    for seg in segs {
                        let _ = tx.send(seg);
                    }
                }
                true
            };

            let monitor = self.shared.clone();
            let stream_guard = crate::net::http::watch_stream(move || {
                !monitor.is_turn(turn_id) || monitor.interrupted() || Instant::now() >= turn_deadline
            });
            let result = if crate::net::reverse_llm::is_reverse_provider(&lcfg.provider) {
                let mut web = self.web.lock().unwrap();
                let cancel_shared = self.shared.clone();
                let cancelled = || {
                    !cancel_shared.is_turn(turn_id)
                        || cancel_shared.interrupt.load(Ordering::SeqCst)
                        || Instant::now() >= turn_deadline
                };
                let result = crate::net::reverse_llm::dialog_turn(
                    &mut web, &lcfg, &manual, &dynamic, &messages, &tools_schema, &cancelled, &mut sink,
                );
                if let Some(stats) = web.last_route {
                    self.shared.push_event(Event::Log {
                        level: "info".into(),
                        msg: format!(
                            "[WebDialog] mode={} prompt_bytes={} manual={} tools={} replay={} ok={}",
                            stats.mode,
                            stats.bytes,
                            u8::from(stats.manual),
                            stats.tools,
                            u8::from(stats.replay),
                            result.is_ok()
                        ),
                    });
                    self.shared.set_stage_metrics(json!({
                        "web_mode": stats.mode,
                        "prompt_bytes": stats.bytes,
                        "rate_limit_remaining_ms": web.cooldown_remaining_ms(),
                    }));
                }
                result
            } else {
                self.web.lock().unwrap().clear();
                llm::stream_chat_with_tools(&lcfg, &messages, &tools_schema, &mut sink)
            };
            drop(stream_guard);
            let turn = match result {
                Ok(t) => t,
                Err(e) => {
                    self.web.lock().unwrap().clear();
                    drop(tts_tx);
                    if !self.shared.is_turn(turn_id)
                        || self.shared.interrupt.load(Ordering::SeqCst)
                    {
                        self.shared.tts_clear_generation(stream_gen);
                        return;
                    }
                    let login_hint = e.contains("登录")
                        || e.to_ascii_lowercase().contains("cookie")
                        || e.to_ascii_lowercase().contains("token")
                        || e.contains("鉴权")
                        || e.contains("未授权");
                    if login_hint {
                        self.shared.set_stage_metrics(json!({ "login_invalid": true }));
                    }
                    self.shared.tts_clear_generation(stream_gen);
                    let timed_out = Instant::now() >= turn_deadline;
                    let (caption, spoken) = Self::llm_failure_feedback(&e, timed_out);
                    if timed_out {
                        self.shared
                            .push_event(Event::error("llm", "本轮处理超时，请再说一次"));
                    } else {
                        self.shared.push_event(Event::error("llm", e));
                    }
                    // 失败也必须给对话/字幕一个明确回复气泡，否则遥控器与网页看起来像消息没发出去；
                    // 用本地系统 TTS 念简短原因（不依赖可能已失效的云端语音 Cookie），说完回待机。
                    self.shared.push_event(Event::ReplyFinal {
                        text: caption,
                        turn_id,
                    });
                    {
                        let mut a = self.audio.lock().unwrap();
                        a.end_after_playback = true;
                    }
                    self.speak_system(&cfg, &spoken);
                    return;
                }
            };
            let llm_ms = round_started.elapsed().as_millis() as u64;
            let first_ms = first_delta_at
                .map(|t| t.saturating_duration_since(round_started).as_millis() as u64)
                .unwrap_or(llm_ms);
            self.shared.set_stage_metrics(json!({
                "llm_ms": llm_ms,
                "llm_first_token_ms": first_ms,
                "login_invalid": false,
            }));

            if budget_hit {
                self.web.lock().unwrap().clear();
                drop(tts_tx);
                self.shared.tts_clear_generation(stream_gen);
                if self.shared.is_turn(turn_id) {
                    self.shared
                        .push_event(Event::error("llm", "本轮处理超时，请再说一次"));
                    self.to_sleep();
                }
                return;
            }
            if !self.shared.is_turn(turn_id)
                || self.shared.interrupt.load(Ordering::SeqCst)
            {
                self.web.lock().unwrap().clear();
                drop(tts_tx);
                self.shared.tts_clear_generation(stream_gen);
                return;
            }

            // 本轮结束先把残余半句送入同一条 TTS 通道（不关闭通道，等待后续工具回复轮次复用）
            if let Some(ref tx) = tts_tx {
                if let Some(tail) = splitter.finish() {
                    let _ = tx.send(tail);
                }
            }

            if !turn.text.trim().is_empty() {
                if !final_reply.is_empty() {
                    final_reply.push(' ');
                }
                final_reply.push_str(turn.text.trim());
            }

            if turn.tool_calls.is_empty() {
                break;
            }

            // 执行本轮工具调用
            messages.push(llm::ChatMessage::assistant_tool_calls(
                turn.text.clone(),
                turn.tool_calls.clone(),
            ));
            let capture = crate::camera::photo_capture();
            for tc in &turn.tool_calls {
                // 工具执行前复查轮次：被新请求/打断/超时/停止取代的轮次不再执行动作。
                if !self.shared.is_turn(turn_id)
                    || self.shared.interrupt.load(Ordering::SeqCst)
                {
                    self.web.lock().unwrap().clear();
                    drop(tts_tx);
                    self.shared.tts_clear_generation(stream_gen);
                    return;
                }
                {
                    let mut a = self.audio.lock().unwrap();
                    a.thinking_since_ms = now_ms();
                }
                let tool_left = turn_deadline
                    .saturating_duration_since(Instant::now())
                    .as_millis() as u64;
                if tool_left < 800 {
                    self.web.lock().unwrap().clear();
                    drop(tts_tx);
                    self.shared.tts_clear_generation(stream_gen);
                    if self.shared.is_turn(turn_id) {
                        self.shared.push_event(Event::error("tool", "本轮处理超时，动作已取消"));
                        self.to_sleep();
                    }
                    return;
                }
                let tool_started = Instant::now();
                let mut end_conv = false;
                let result_str = execute_tool_once(
                    &mut executed,
                    &tc.name,
                    &tc.arguments,
                    || {
                        let exec = tools::call_tool_for_direct_budget(
                            &self.shared,
                            &self.audio,
                            &tc.name,
                            &tc.arguments,
                            capture,
                            tool_left.max(1_000),
                        );
                        if exec.ends_conversation {
                            end_conv = true;
                        }
                        serde_json::to_string(&exec.content).unwrap_or_else(|_| "{}".into())
                    },
                );
                if end_conv {
                    any_end_conv = true;
                    // 提前写入 end_after_playback，避免极短语音在 join 返回前就触发 on_playback_end 竞态
                    self.audio.lock().unwrap().end_after_playback = true;
                }
                self.shared.set_stage_metrics(json!({
                    "tool_ms": tool_started.elapsed().as_millis() as u64,
                }));
                messages.push(llm::ChatMessage::tool_result(tc.id.clone(), result_str));
            }

            if round + 1 >= MAX_TOOL_ROUNDS {
                break;
            }
        }

        // 关闭唯一 TTS 通道；若已被打断，立即清缓冲并返回，绝不 join 阻塞 Brain 线程
        drop(tts_tx);
        if !self.shared.is_turn(turn_id)
            || self.shared.interrupt.load(Ordering::SeqCst)
        {
            self.web.lock().unwrap().clear();
            self.shared.tts_clear_generation(stream_gen);
            return;
        }

        let mut streamed_started = false;
        let mut stream_fallback_err: Option<String> = None;
        if let Some(h) = tts_handle {
            if let Ok((started, err)) = h.join() {
                streamed_started = started;
                stream_fallback_err = err;
            }
        }

        if !self.shared.is_turn(turn_id)
            || self.shared.interrupt.load(Ordering::SeqCst)
        {
            self.web.lock().unwrap().clear();
            self.shared.tts_clear_generation(stream_gen);
            return;
        }

        let reply = final_reply.trim().to_string();
        if any_end_conv || reply.is_empty() {
            self.web.lock().unwrap().clear();
        }
        if reply.is_empty() {
            if any_end_conv {
                self.to_sleep();
            } else {
                self.shared.push_event(Event::error("llm", "模型没有返回内容"));
                self.to_sleep();
            }
            return;
        }

        // 写历史与字幕前再查一次轮次，延迟返回的旧回答不能覆盖新对话。
        if !self.shared.is_turn(turn_id) {
            self.web.lock().unwrap().clear();
            self.shared.tts_clear_generation(stream_gen);
            return;
        }
        self.shared.push_event(Event::ReplyFinal {
            text: reply.clone(),
            turn_id,
        });

        {
            let mut a = self.audio.lock().unwrap();
            if !self.shared.is_turn(turn_id) {
                return;
            }
            a.session.push("user", &user_text);
            a.session.push("assistant", &reply);
            a.session.turns += 1;
            if any_end_conv {
                a.end_after_playback = true;
            }
        }

        if streamed_started {
            // 流式 TTS 已正常推流并标记 EOS，等待播放端 onSpoken 回调即可
            return;
        }

        if let Some(err) = stream_fallback_err {
            self.shared.push_event(Event::Notice {
                level: "warn".into(),
                msg: format!("{}，已回退系统语音播报", err),
            });
            self.shared.push_event(Event::error("tts", err));
        }

        let parts = crate::speech::fallback_speech_parts(&reply);
        if parts.is_empty() {
            self.to_sleep();
        } else {
            self.speak_system(cfg, &parts.join(" "));
        }
    }

/// 本地技能执行后是否应直接回待机（不进入连续对话追问窗口）。
/// 播歌/续播/切歌类意图随后会进入搜索或音频播放；屏幕开关是一次性指令，尤其熄屏后
/// 停在追问态会在黑屏下继续开麦误录环境声并触发后续动作，都应直接回待机。
fn should_sleep_after_local_skill(intent: &skills::Intent) -> bool {
    matches!(
        intent,
        skills::Intent::MusicPlay { .. }
            | skills::Intent::MusicResume
            | skills::Intent::MusicPrev
            | skills::Intent::MusicNext
            | skills::Intent::ScreenOn
            | skills::Intent::ScreenOff
            | skills::Intent::Stop
    )
}

    /// 一轮结束：连续对话开着就进 Followup 窗口，否则回 Sleep。
    /// LLM 失败时给字幕/对话列表看的文案与系统 TTS 口播短句（不含凭据原文，口播不念技术长串）。
    pub(crate) fn llm_failure_feedback(err: &str, timed_out: bool) -> (String, String) {
        let lower = err.to_ascii_lowercase();
        if timed_out || lower.contains("timeout") || lower.contains("timed out") || err.contains("超时") {
            return ("模型响应超时，请稍后再试".into(), "模型响应超时，请稍后再试".into());
        }
        if err.contains("DeepSeek") && (err.contains("Token") || err.contains("登录") || err.contains("鉴权")) {
            return (
                "DeepSeek 登录 Token 已失效，请在设置里重新粘贴 userToken".into(),
                "DeepSeek 登录已失效，请重新粘贴令牌".into(),
            );
        }
        if err.contains("没有返回内容") || err.contains("没有返回正文") {
            return (
                "模型未返回正文：可能是豆包登录 Cookie 失效，请重新登录豆包后再试".into(),
                "模型没有返回内容，可能是豆包登录过期，请重新登录后再试".into(),
            );
        }
        if err.contains("登录") || err.contains("Cookie") || err.contains("Token") || err.contains("鉴权") || err.contains("未授权") {
            let cap = if err.trim().is_empty() { "模型登录已失效，请重新登录或更新凭据".to_string() } else { err.trim().to_string() };
            return (cap, "模型登录已失效，请重新登录或更新凭据".into());
        }
        if err.contains("频繁") || err.contains("429") {
            return ("模型请求过于频繁，请稍后再试".into(), "模型请求太频繁了，请稍后再试".into());
        }
        let clean: String = err.split_whitespace().collect::<Vec<_>>().join(" ").chars().take(120).collect();
        let caption = if clean.is_empty() { "模型请求失败，请稍后再试".to_string() } else { format!("模型请求失败：{}", clean) };
        (caption, "模型这次没有回复，请稍后再试".into())
    }

    fn after_turn(&self, cfg: &Config) {
        self.shared.invalidate_active_turn();
        let mut a = self.audio.lock().unwrap();
        a.rec.clear();
        a.had_speech = false;
        let shared = self.shared.clone();
        if cfg.dialog.continuous && a.session.turns < cfg.dialog.max_turns.max(1) {
            let now = now_ms();
            a.followup_guard_until_ms = now;
            a.listen_reanchor_frames = 0;
            a.followup_deadline = now + cfg.dialog.followup_ms as u64;
            a.followup_recording_started = false;
            a.set_state(&shared, State::Followup);
        } else {
            a.set_state(&shared, State::Sleep);
        }
    }

    fn to_sleep(&self) {
        self.shared.invalidate_active_turn();
        let mut a = self.audio.lock().unwrap();
        a.rec.clear();
        a.had_speech = false;
        let shared = self.shared.clone();
        a.set_state(&shared, State::Sleep);
    }

    /// 天气和对话共用用户选定的声音。冷启动缺少预报时只在后台刷新一次。
    fn answer_weather(&self, text: String, turn_id: u64, refresh: bool) {
        if !self.shared.is_turn(turn_id) {
            return;
        }
        if !refresh {
            self.shared.set_interrupt(false);
        }
        let cached = || self.audio.lock().unwrap().last_weather.as_ref()
            .and_then(|w| w.reply(&text, now_ms()));
        let reply = if let Some(reply) = cached() {
            reply
        } else if refresh {
            self.weather_refresh(true);
            cached().unwrap_or_else(|| "暂时没有查到这天的天气，请检查天气设置里的位置或稍后重试。".into())
        } else {
            let job = Job::Weather { text, turn_id, refresh: true };
            if self.bg_tx.try_send(job).is_ok() {
                return;
            }
            "正在处理其他请求，请稍后再问天气。".into()
        };
        if !self.shared.is_turn(turn_id) || self.shared.interrupted() {
            return;
        }
        self.shared.push_event(Event::ReplyFinal { text: reply.clone(), turn_id });
        self.speak_for_turn(&self.cfg(), &reply, turn_id);
    }

    fn weather_locate(&self, args: Value) {
        let previous = self.cfg().weather;
        let mut lat = args.get("lat").and_then(|x| x.as_f64()).unwrap_or(0.0);
        let mut lon = args.get("lon").and_then(|x| x.as_f64()).unwrap_or(0.0);
        let mut city = args
            .get("city")
            .and_then(|x| x.as_str())
            .unwrap_or("")
            .trim()
            .to_string();

        if lat.abs() < 0.01 && lon.abs() < 0.01 {
            match weather::ip_locate() {
                Ok((a, b, c)) => {
                    lat = a;
                    lon = b;
                    if city.is_empty() {
                        city = c;
                    }
                }
                Err(e) => {
                    self.shared.push_event(Event::error("weather", &e));
                    self.shared.push_event(Event::CmdResult {
                        cmd: "weather_locate".into(),
                        ok: false,
                        data: json!({ "msg": e }),
                    });
                    return;
                }
            }
        } else if city.is_empty() {
            city = weather::reverse_geocode(lat, lon).unwrap_or_else(|| "当前位置".into());
        }

        match weather::fetch(lat, lon, &city) {
            Ok(w) => {
                {
                    let mut a = self.audio.lock().unwrap();
                    if a.cfg.weather != previous {
                        drop(a);
                        self.shared.push_event(Event::CmdResult {
                            cmd: "weather_locate".into(),
                            ok: false,
                            data: json!({"msg":"天气设置已更改，已忽略先前的定位结果"}),
                        });
                        return;
                    }
                    a.cfg.weather.city = w.city.clone();
                    a.cfg.weather.lat = lat;
                    a.cfg.weather.lon = lon;
                    a.last_weather = Some(w.clone());
                }
                self.shared.push_event(Event::Weather {
                    city: w.city.clone(),
                    temp: w.temp_c,
                    code: w.code,
                    high: w.high,
                    low: w.low,
                    desc: w.desc.clone(),
                });
                self.shared.push_event(Event::CmdResult {
                    cmd: "weather_locate".into(),
                    ok: true,
                    data: json!({
                        "city": w.city,
                        "lat": lat,
                        "lon": lon,
                        "temp": w.temp_c,
                        "desc": w.desc
                    }),
                });
            }
            Err(e) => {
                self.shared.push_event(Event::error("weather", &e));
                self.shared.push_event(Event::CmdResult {
                    cmd: "weather_locate".into(),
                    ok: false,
                    data: json!({ "msg": e }),
                });
            }
        }
    }

    fn weather_refresh(&self, force: bool) {
        let cfg = self.cfg();
        let due = force || self.audio.lock().unwrap().last_weather.as_ref().is_none_or(|w| {
            now_ms().saturating_sub(w.updated_ms) > (cfg.weather.refresh_min.max(5) as u64) * 60_000
        });
        if !due {
            return;
        }
        let (mut lat, mut lon, mut city) = (cfg.weather.lat, cfg.weather.lon, cfg.weather.city.clone());
        if lat.abs() < 0.01 && lon.abs() < 0.01 {
            match weather::geocode(&cfg.weather.city) {
                Ok((a, b, n)) => {
                    lat = a;
                    lon = b;
                    city = n;
                }
                Err(e) => {
                    self.shared.push_event(Event::error("weather", e));
                    return;
                }
            }
        }
        match weather::fetch(lat, lon, &city) {
            Ok(w) => {
                // 地理编码和查询期间可能已切换城市，丢弃旧位置迟到的结果。
                let mut a = self.audio.lock().unwrap();
                if a.cfg.weather != cfg.weather {
                    return;
                }
                a.last_weather = Some(w.clone());
                drop(a);
                self.shared.push_event(Event::Weather {
                    city: w.city,
                    temp: w.temp_c,
                    code: w.code,
                    high: w.high,
                    low: w.low,
                    desc: w.desc,
                });
            }
            Err(e) => self.shared.push_event(Event::error("weather", e)),
        }
    }
}

fn worker_loop(rx: Receiver<Job>, brain: Brain) {
    loop {
        match rx.recv() {
            Ok(Job::Shutdown) => break,
            Ok(job) => brain.handle(job),
            Err(_) => break,
        }
    }
}

/// 后台慢任务线程：天气定时刷新与网络测试/搜索等不阻塞实时语音工作线程。
fn bg_worker_loop(rx: Receiver<Job>, brain: Brain) {
    loop {
        match rx.recv_timeout(Duration::from_secs(30)) {
            Ok(Job::Shutdown) => break,
            Ok(job) => brain.handle(job),
            Err(RecvTimeoutError::Timeout) => {
                brain.weather_refresh(false);
            }
            Err(RecvTimeoutError::Disconnected) => break,
        }
    }
}

fn format_playlist_search_speech(query: &str, list: &[music::Playlist]) -> String {
    let mut parts = Vec::with_capacity(list.len().min(5));
    for (i, p) in list.iter().take(5).enumerate() {
        parts.push(format!("第{}个，{}", i + 1, p.name));
    }
    let clean_q = music::normalize_playlist_query(query);
    format!(
        "为你找到{}个和{}相关的歌单：{}。你想播放哪一个？",
        list.len().min(5),
        if clean_q.is_empty() { "你要求" } else { &clean_q },
        parts.join("；")
    )
}

fn parse_contextual_playlist_index(text: &str) -> Option<(u32, Option<String>)> {
    let t = text
        .trim()
        .trim_matches(|c: char| c.is_whitespace() || "，。！？、,.!?".contains(c));
    if t.is_empty() || t.chars().count() > 14 {
        return None;
    }
    let mode = if t.contains("随机") {
        Some("shuffle".into())
    } else if t.contains("顺序") {
        Some("order".into())
    } else {
        None
    };
    if let Some(n) = skills::parse_ordinal_index(t) {
        return Some((n, mode));
    }
    let mut cleaned = t.to_string();
    for w in ["随机", "顺序", "播放", "选", "听", "放", "就", "第", "个", "号"] {
        cleaned = cleaned.replace(w, "");
    }
    if let Some(n) = skills::parse_number(cleaned.trim()) {
        if (1..=10).contains(&n) {
            return Some((n, mode));
        }
    }
    None
}

// ───────────────────────── Engine ─────────────────────────

pub struct Engine {
    shared: Arc<Shared>,
    audio: Arc<Mutex<AudioPath>>,
    tx: Sender<Job>,
    worker: Option<JoinHandle<()>>,
    /// 慢网络/后台命令的有界队列（不阻塞实时语音工作线程）
    bg_tx: SyncSender<Job>,
    bg_worker: Option<JoinHandle<()>>,
    running: bool,
    pub cfg: Config,
    files_dir: PathBuf,
}

/// 后台慢命令队列容量：满时直接拒绝新命令，避免无限排队。
const BG_QUEUE_CAP: usize = 8;

impl Engine {
    pub fn new(cfg: Config, files_dir: PathBuf) -> Engine {
        let wake_dir = files_dir.join("wake");
        let _ = fs::create_dir_all(&wake_dir);
        let shared = Arc::new(Shared::new());
        *shared.files_dir.lock().unwrap() = files_dir.clone();
        *shared.holidays.lock().unwrap() = Holidays::new(holiday::dir_of(&files_dir));
        let audio = Arc::new(Mutex::new(AudioPath::new(cfg.clone(), wake_dir)));
        let (tx, rx) = channel();
        let (bg_tx, bg_rx) = sync_channel::<Job>(BG_QUEUE_CAP);
        let brain = Brain {
            bg_tx: bg_tx.clone(),
            web: Arc::new(Mutex::new(Default::default())),
            shared: shared.clone(),
            audio: audio.clone(),
            files_dir: files_dir.clone(),
        };
        let bg_brain = brain.clone();
        let worker = thread::Builder::new()
            .name("tangbao-brain".into())
            .spawn(move || worker_loop(rx, brain))
            .ok();
        let bg_worker = thread::Builder::new()
            .name("tangbao-bg".into())
            .spawn(move || bg_worker_loop(bg_rx, bg_brain))
            .ok();
        Engine {
            shared,
            audio,
            tx,
            worker,
            bg_tx,
            bg_worker,
            running: false,
            cfg,
            files_dir,
        }
    }

    pub fn start(&mut self) -> bool {
        if self.running {
            return true;
        }
        self.running = true;
        let shared = self.shared.clone();
        let mut a = self.audio.lock().unwrap();
        a.set_state(&shared, State::Sleep);
        drop(a);
        self.shared.push_event(Event::Log {
            level: "info".into(),
            msg: format!("核心已启动 v{}", crate::VERSION),
        });
        true
    }

    pub fn stop(&mut self) {
        self.running = false;
        self.shared.interrupt.store(true, Ordering::SeqCst);
        self.shared.invalidate_active_turn();
        self.shared.tts_clear();
        let shared = self.shared.clone();
        let mut a = self.audio.lock().unwrap();
        a.set_state(&shared, State::Sleep);
    }

    pub fn set_config(&mut self, cfg: Config) {
        book::invalidate_library(&self.cfg.book, &cfg.book);
        self.cfg = cfg.clone();
        self.audio.lock().unwrap().apply_cfg(cfg);
    }

    pub fn push_pcm(&mut self, pcm: &[i16]) {
        if !self.running {
            return;
        }
        let mut a = self.audio.lock().unwrap();
        a.pcm_in(pcm, &self.shared, &self.tx);
    }

    /// 供 Java `AudioInput` 调用：原地应用动态增益后立即送入语音流水线。
    ///
    /// 处理后的 PCM 会写回调用方数组，Java 随后喂给端侧 KWS，保证两者吃同一帧。
    pub fn process_and_push_mic(&mut self, pcm: &mut [i16]) {
        if !self.running {
            return;
        }
        let shared = self.shared.clone();
        let tx = self.tx.clone();
        let mut a = self.audio.lock().unwrap();
        a.process_mic_frame(pcm, &shared, &tx);
    }

    /// Java 在播报/背景音乐切换时同步动态增益的开关、冻结与清零。
    pub fn set_mic_gain_state(&mut self, auto_gain_on: bool, frozen: bool, reset_gain: bool) {
        self.audio
            .lock()
            .unwrap()
            .set_gain_state(auto_gain_on, frozen, reset_gain);
    }

    /// 供已由 Java `AudioInput` 施加过前端增益的 PCM 路径调用，避免 Java + Rust 双重乘法削波。
    pub fn push_pcm_pregained(&mut self, pcm: &[i16]) {
        if !self.running {
            return;
        }
        let mut a = self.audio.lock().unwrap();
        a.pcm_in_with_gain(pcm, 1.0, &self.shared, &self.tx);
    }

    pub fn poll_event(&self) -> Option<Event> {
        self.shared.poll_event()
    }

    pub fn level_db(&self) -> f32 {
        self.audio.lock().unwrap().level_db
    }

    pub fn files_dir(&self) -> &Path {
        &self.files_dir
    }
}

impl Drop for Engine {
    fn drop(&mut self) {
        let _ = self.tx.send(Job::Shutdown);
        // 后台队列可能已满：阻塞投递 Shutdown，保证后台线程最终退出，不会漏掉关闭信号。
        let _ = self.bg_tx.send(Job::Shutdown);
        if let Some(h) = self.worker.take() {
            let _ = h.join();
        }
        if let Some(h) = self.bg_worker.take() {
            let _ = h.join();
        }
    }
}

#[cfg(test)]
mod barge_tests {
    use super::*;
    use std::sync::mpsc::channel;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn amp(db: f32) -> f32 {
        10f32.powf(db / 20.0)
    }

    fn frame(db: f32) -> Vec<f32> {
        vec![amp(db); FRAME]
    }

    fn collect(shared: &Shared) -> Vec<Event> {
        let mut out = Vec::new();
        while let Some(e) = shared.poll_event() {
            out.push(e);
        }
        out
    }

    #[test]
    fn tablet_echo_downgrades_instead_of_barging_in() {
        let mut cfg = Config::default();
        cfg.dialog.barge_in = "any".to_string();
        cfg.wake.enabled = false;
        let n = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        let dir = std::env::temp_dir().join(format!("tangbao-barge-test-{}", n));
        std::fs::create_dir_all(&dir).unwrap();
        let mut a = AudioPath::new_for_test(cfg, dir.clone());
        let shared = Shared::new();
        let (tx, _rx) = channel();
        let mut now = 0u64;

        // 先说 600ms 环境底噪，让 VAD 的 noise_db 落下来
        for _ in 0..30 {
            a.on_frame(&frame(-55.0), now, &shared, &tx);
            now += 20;
        }
        // 进入播报：外放回声 -25dB，比环境高 30dB（平板无 AEC 的典型值）
        a.state = State::Speaking;
        a.gate.begin(now, a.vad.noise_db());
        for _ in 0..150 {
            a.on_frame(&frame(-25.0), now, &shared, &tx);
            now += 20;
        }
        let ev = collect(&shared);
        let has_barge = ev.iter().any(|e| matches!(e, Event::BargeIn { .. }));
        assert!(!has_barge, "平板强回声不应触发打断: {:?}", ev.iter().map(|e| e.to_json()).collect::<Vec<_>>());
        let has_fallback = ev.iter().any(|e| matches!(e, Event::Notice { .. }));
        assert!(has_fallback, "应提示已自动降级为唤醒词打断");
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn actual_aec_path_prevents_false_no_aec_downgrade() {
        let mut cfg = Config::default();
        cfg.dialog.barge_in = "any".to_string();
        cfg.wake.enabled = false;
        let n = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        let dir = std::env::temp_dir().join(format!("tangbao-barge-aec-test-{}", n));
        std::fs::create_dir_all(&dir).unwrap();
        let mut a = AudioPath::new_for_test(cfg, dir.clone());
        // Java 上报：实际已走 VOICE_COMMUNICATION 的 HAL AEC（isAvailable() 可能是 false）
        a.aec_path = true;
        let shared = Shared::new();
        let (tx, _rx) = channel();
        let mut now = 0u64;
        for _ in 0..30 {
            a.on_frame(&frame(-55.0), now, &shared, &tx);
            now += 20;
        }
        a.state = State::Speaking;
        a.gate.begin(now, a.vad.noise_db());
        for _ in 0..150 {
            a.on_frame(&frame(-25.0), now, &shared, &tx);
            now += 20;
        }
        let ev = collect(&shared);
        let has_fallback = ev.iter().any(|e| matches!(e, Event::Notice { .. }));
        assert!(!has_fallback, "已有 AEC 链路时不应提示没有硬件 AEC");
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn playback_started_exits_conversation_to_sleep() {
        let mut cfg = Config::default();
        cfg.wake.enabled = false;
        let n = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        let dir = std::env::temp_dir().join(format!("tangbao-exit-test-{}", n));
        std::fs::create_dir_all(&dir).unwrap();
        let mut a = AudioPath::new_for_test(cfg, dir.clone());
        let shared = Shared::new();

        // 连续对话追问窗口：绘本一开始播放就应退出，不再等追问
        a.set_state(&shared, State::Followup);
        let _ = collect(&shared);
        a.exit_conversation(&shared);
        assert_eq!(a.state, State::Sleep);
        let ev = collect(&shared);
        assert!(
            ev.iter().any(|e| matches!(e, Event::State { state, .. } if state == "sleep")),
            "应广播 sleep 状态"
        );

        // 仍在聆听时开始播放：立刻回到待机
        a.set_state(&shared, State::Listening);
        let _ = collect(&shared);
        a.exit_conversation(&shared);
        assert_eq!(a.state, State::Sleep);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn music_playback_skills_sleep_instead_of_followup() {
        assert!(Brain::should_sleep_after_local_skill(&skills::Intent::MusicPlay {
            query: Some("周杰伦".into()),
            play_mode: None,
        }));
        assert!(Brain::should_sleep_after_local_skill(&skills::Intent::MusicResume));
        assert!(Brain::should_sleep_after_local_skill(&skills::Intent::MusicNext));
        assert!(Brain::should_sleep_after_local_skill(&skills::Intent::MusicPrev));
        assert!(!Brain::should_sleep_after_local_skill(&skills::Intent::VolumeUp));
        assert!(!Brain::should_sleep_after_local_skill(&skills::Intent::AskTime));
    }

    #[test]
    fn screen_power_skills_sleep_instead_of_followup() {
        assert!(Brain::should_sleep_after_local_skill(&skills::Intent::ScreenOn));
        assert!(Brain::should_sleep_after_local_skill(&skills::Intent::ScreenOff));
        assert!(Brain::should_sleep_after_local_skill(&skills::Intent::Stop));
    }

    #[test]
    fn goodbye_command_speaks_farewell_and_sleeps_after_playback() {
        let mut cfg = Config::default();
        cfg.wake.enabled = false;
        cfg.dialog.continuous = true;
        cfg.dialog.max_turns = 12;
        cfg.tts.engine = "system".into();
        cfg.llm.endpoint = String::new();
        cfg.skills.enabled = true;
        let dir = std::env::temp_dir().join(format!("tangbao-goodbye-test-{}", now_ms()));
        std::fs::create_dir_all(&dir).unwrap();
        let mut e = Engine::new(cfg, dir.clone());
        e.start();

        for text in ["再见", "拜拜！", "晚安"] {
            let tid = {
                let shared = e.shared.clone();
                let mut a = e.audio.lock().unwrap();
                let tid = shared.new_turn();
                a.turn_id = tid;
                a.set_state(&shared, State::Listening);
                tid
            };
            e.tx.send(Job::AsrText(text.to_string(), tid)).unwrap();

            let deadline = Instant::now() + Duration::from_secs(3);
            while Instant::now() < deadline {
                let st = e.audio.lock().unwrap().state;
                if st == State::Speaking {
                    break;
                }
                std::thread::sleep(Duration::from_millis(10));
            }
            assert_eq!(e.audio.lock().unwrap().state, State::Speaking, "{text} 应进入告别语播报");
            assert!(e.audio.lock().unwrap().end_after_playback);

            e.notify_playback(false);
            assert_eq!(e.audio.lock().unwrap().state, State::Sleep, "{text} 播完应回 sleep 而非 followup");
            let mut saw_reply = false;
            while let Some(ev) = e.shared.poll_event() {
                if let Event::ReplyFinal { text: r, .. } = ev {
                    assert!(r.contains("再见") || r.contains("晚安"));
                    saw_reply = true;
                }
            }
            assert!(saw_reply, "{text} 应输出告别字幕 ReplyFinal");
        }

        // 「停止」类本地技能（Stop）同样直接回待机，不进追问窗口
        {
            let shared = e.shared.clone();
            let mut a = e.audio.lock().unwrap();
            let tid = shared.new_turn();
            a.turn_id = tid;
            a.set_state(&shared, State::Followup);
            e.tx.send(Job::AsrText("停止".to_string(), tid)).unwrap();
        }
        let deadline = Instant::now() + Duration::from_secs(3);
        while Instant::now() < deadline {
            let st = e.audio.lock().unwrap().state;
            if st == State::Sleep {
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        assert_eq!(e.audio.lock().unwrap().state, State::Sleep);

        drop(e);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn llm_failure_feedback_always_gives_actionable_caption_and_short_speech() {
        let (c1, s1) = Brain::llm_failure_feedback("DeepSeek 登录 Token 已失效，请在设置里重新粘贴 userToken", false);
        assert!(c1.contains("DeepSeek") && !s1.contains("userToken"));
        let (c2, s2) = Brain::llm_failure_feedback("豆包没有返回内容", false);
        assert!(c2.contains("Cookie") && s2.contains("豆包"));
        let (c3, s3) = Brain::llm_failure_feedback("read timed out after 30000ms", false);
        assert!(c3.contains("超时") && s3.contains("超时"));
        let (c4, s4) = Brain::llm_failure_feedback("connection refused\n\nstack line", false);
        assert!(!c4.contains('\n') && !s4.is_empty());
    }

    #[test]
    fn followup_keeps_audio_from_first_syllable() {
        let mut cfg = Config::default();
        cfg.wake.enabled = false;
        cfg.dialog.continuous = true;
        cfg.dialog.max_turns = 5;
        let n = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        let dir = std::env::temp_dir().join(format!("tangbao-followup-test-{}", n));
        std::fs::create_dir_all(&dir).unwrap();
        let mut a = AudioPath::new_for_test(cfg, dir.clone());
        let shared = Shared::new();
        let (tx, _rx) = channel();
        let mut now = 1000u64;
        // 先标定环境底噪
        for _ in 0..40 {
            a.on_frame(&frame(-55.0), now, &shared, &tx);
            now += 20;
        }
        a.state = State::Speaking;
        a.on_playback_end(&shared);
        assert_eq!(a.state, State::Followup);
        let mut now = a.followup_guard_until_ms + 1;
        // 紧接播报结束后立刻说话：200ms 强语音应全部进入录音缓存，不能被 VAD 检测门槛吞掉句首
        for _ in 0..10 {
            a.on_frame(&frame(-20.0), now, &shared, &tx);
            now += 20;
        }
        assert_eq!(a.state, State::Listening, "确认开口后应切换到 Listening");
        assert!(a.had_speech, "应判定为真人说话");
        assert!(
            a.rec.len() >= 10 * FRAME,
            "句首 200ms 应完整保留在录音缓存中，实际 {} 采样",
            a.rec.len()
        );
        let _ = std::fs::remove_dir_all(dir);
    }

    fn endpoint_audio_path(name: &str) -> AudioPath {
        let mut cfg = Config::default();
        cfg.wake.enabled = false;
        cfg.dialog.continuous = true;
        let n = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        let dir = std::env::temp_dir().join(format!("tangbao-{}-{}", name, n));
        std::fs::create_dir_all(&dir).unwrap();
        AudioPath::new_for_test(cfg, dir)
    }

    fn speech_frame(i: usize) -> Vec<f32> {
        // 带音节起伏的模拟语音（6dB 动态范围），避免被稳态噪声检测当成环境噪声
        let db = if i % 4 == 0 || i % 4 == 3 { -20.0 } else { -26.0 };
        frame(db)
    }

    #[test]
    fn short_pause_does_not_end_utterance() {
        let mut a = endpoint_audio_path("endpoint-pause");
        let shared = Shared::new();
        let (tx, _rx) = channel();
        let mut now = 1000u64;
        // 待机标定环境底噪
        for _ in 0..40 {
            a.on_frame(&frame(-55.0), now, &shared, &tx);
            now += 20;
        }
        a.begin_listen(&shared, now);
        now += 20;
        // 说 400ms
        for _ in 0..20 {
            a.on_frame(&frame(-20.0), now, &shared, &tx);
            now += 20;
        }
        assert!(a.had_speech, "应确认开口");
        assert_eq!(a.state, State::Listening);
        // 句中停顿 1.2s（旧的 1.1s 阈值会在这里提前收尾）
        for _ in 0..60 {
            a.on_frame(&frame(-55.0), now, &shared, &tx);
            now += 20;
        }
        assert_eq!(a.state, State::Listening, "1.2s 停顿不应判为说完");
        // 用户接着说 300ms，再停顿 1.2s 仍不应收尾
        for _ in 0..15 {
            a.on_frame(&frame(-20.0), now, &shared, &tx);
            now += 20;
        }
        for _ in 0..60 {
            a.on_frame(&frame(-55.0), now, &shared, &tx);
            now += 20;
        }
        assert_eq!(a.state, State::Listening, "恢复说话后应重新计静音");
        // 真正说完：静音超过 END_SILENCE_MS 才收尾
        for _ in 0..(END_SILENCE_MS / 20 + 2) {
            a.on_frame(&frame(-55.0), now, &shared, &tx);
            now += 20;
        }
        assert_eq!(a.state, State::Thinking, "静音超过阈值应进入识别/思考");
    }

    #[test]
    fn long_utterance_not_cut_mid_sentence() {
        let mut a = endpoint_audio_path("endpoint-long");
        let shared = Shared::new();
        let (tx, _rx) = channel();
        let mut now = 1000u64;
        for _ in 0..40 {
            a.on_frame(&frame(-55.0), now, &shared, &tx);
            now += 20;
        }
        a.begin_listen(&shared, now);
        now += 20;
        // 连续说 59s（旧的 12s/30s 上限都会从句子中间截断）
        for i in 0..2950 {
            a.on_frame(&speech_frame(i), now, &shared, &tx);
            now += 20;
        }
        assert_eq!(a.state, State::Listening, "59s 长句不应被截断");
        for _ in 0..(END_SILENCE_MS / 20 + 2) {
            a.on_frame(&frame(-55.0), now, &shared, &tx);
            now += 20;
        }
        assert_eq!(a.state, State::Thinking, "正常说完后再收尾");
    }

    #[test]
    fn steady_noise_does_not_hold_listening_until_max() {
        let mut a = endpoint_audio_path("endpoint-noise");
        let shared = Shared::new();
        let (tx, rx) = channel();
        let mut now = 1000u64;
        // 待机环境：-55dBFS
        for _ in 0..40 {
            a.on_frame(&frame(-55.0), now, &shared, &tx);
            now += 20;
        }
        a.begin_listen(&shared, now);
        now += 20;
        // 唤醒后切到 VOICE_COMMUNICATION，环境底噪整体抬高到 -45dBFS（稳态 +10dB）
        for _ in 0..450 {
            a.on_frame(&frame(-45.0), now, &shared, &tx);
            now += 20;
            if now > 1000 + 9000 {
                break;
            }
        }
        assert_eq!(a.state, State::Sleep, "稳态噪声不应一直被当成用户说话拖到 60s");
        assert!(!a.had_speech, "稳态噪声不应确认为人声");
        assert!(
            rx.try_recv().is_err(),
            "稳态噪声不应被送去识别"
        );
    }

    #[test]
    fn short_echo_plus_tail_silence_is_counted_by_voiced_ms() {
        let mut a = endpoint_audio_path("barge-suspect-voiced");
        let shared = Shared::new();
        let (tx, rx) = channel();
        a.ambient_ready = true;
        a.ambient_db = -60.0;
        a.begin_listen(&shared, 1000);
        a.barge_suspect_until_ms = 5500;
        let mut now = 1020u64;
        // 400ms 短促回声（带起伏，避免被判为稳态噪声）
        for i in 0..20 {
            let db = if i % 2 == 0 { -24.0 } else { -29.0 };
            a.on_frame(&frame(db), now, &shared, &tx);
            now += 20;
        }
        // 1.6s 尾部静音：总录音超过 2s，但有效人声只有 400ms
        for _ in 0..85 {
            a.on_frame(&frame(-78.0), now, &shared, &tx);
            now += 20;
        }
        assert!(matches!(rx.try_recv(), Ok(Job::Utterance(..))));
        assert_eq!(a.barge_last_utterance_ms, 400);
        let log = collect(&shared).into_iter().find_map(|e| match e {
            Event::Log { msg, .. } if msg.contains("人声 400 ms") && msg.contains("尾部静音") => Some(msg),
            _ => None,
        });
        assert!(log.is_some(), "收尾日志应分别记录人声、预录与尾部静音");
        // 观察窗过后没有识别结果：短回声应累计一次疑似误打断，不能因总时长超过 2s 被跳过
        a.state = State::Sleep;
        a.on_frame(&frame(-80.0), 5520, &shared, &tx);
        assert_eq!(a.false_barge_count, 1);
    }

    #[test]
    fn event_queue_is_fifo_and_bounded() {
        let shared = Shared::new();
        for i in 0..600u32 {
            shared.push_event(Event::Log { level: "debug".into(), msg: format!("n{i}") });
        }
        let mut msgs = Vec::new();
        while let Some(ev) = shared.poll_event() {
            if let Event::Log { msg, .. } = ev {
                msgs.push(msg);
            }
        }
        assert!(!msgs.is_empty() && msgs.len() <= 512, "len={}", msgs.len());
        // 队列只丢弃最旧的一半，剩余顺序必须递增
        let nums: Vec<u32> = msgs
            .iter()
            .map(|m| m.trim_start_matches('n').parse::<u32>().unwrap())
            .collect();
        assert!(nums.windows(2).all(|w| w[0] < w[1]), "顺序被打乱");
        assert_eq!(*nums.last().unwrap(), 599);
    }

    #[test]
    fn stage_metrics_merge_and_overwrite() {
        let shared = Shared::new();
        shared.set_stage_metrics(json!({"asr_ms": 120, "web_mode": "new"}));
        shared.set_stage_metrics(json!({"llm_ms": 800, "web_mode": "resume"}));
        let m = shared.stage_metrics();
        assert_eq!(m["asr_ms"], 120);
        assert_eq!(m["llm_ms"], 800);
        assert_eq!(m["web_mode"], "resume");
    }

    #[test]
    fn slow_background_command_does_not_block_local_controls() {
        use std::io::{Read, Write};
        use std::net::TcpListener;
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        listener.set_nonblocking(true).unwrap();
        let srv = std::thread::spawn(move || {
            let deadline = Instant::now() + Duration::from_millis(2500);
            while Instant::now() < deadline {
                let (mut s, _) = match listener.accept() {
                    Ok(v) => v,
                    Err(_) => {
                        std::thread::sleep(Duration::from_millis(10));
                        continue;
                    }
                };
                std::thread::sleep(Duration::from_millis(200));
                let _ = s.set_read_timeout(Some(Duration::from_millis(20)));
                let mut buf = [0u8; 512];
                let _ = s.read(&mut buf);
                let body = r#"{"choices":[{"message":{"content":"ok"}}]}"#;
                let resp = format!(
                    "HTTP/1.1 200 OK
Content-Type: application/json
Content-Length: {}
Connection: close

{}",
                    body.len(), body
                );
                let _ = s.write_all(resp.as_bytes());
            }
        });
        let mut cfg = Config::default();
        cfg.llm.provider = "custom".into();
        cfg.llm.endpoint = format!("http://{}/v1", addr);
        cfg.llm.api_key = "k".into();
        let dir = std::env::temp_dir().join(format!("tangbao-bg-isolation-{}", now_ms()));
        std::fs::create_dir_all(&dir).unwrap();
        let mut e = Engine::new(cfg, dir.clone());
        let r = e.request(r#"{"cmd":"test_llm"}"#);
        assert!(r.contains("\"queued\":true"), "{}", r);
        // 慢请求占用后台线程时，实时本地控制必须立刻响应
        let t0 = Instant::now();
        let local = e.request(r#"{"cmd":"simulate_text","text":"暂停播放"}"#);
        assert!(local.contains("\"local\":true"), "{}", local);
        let vol = e.request(r#"{"cmd":"simulate_text","text":"音量调到 30"}"#);
        assert!(vol.contains("\"local\":true"), "{}", vol);
        let wake = e.request(r#"{"cmd":"wake_hit","word":"糖包糖包","score":1.0}"#);
        assert!(wake.contains("\"ok\":true"), "{}", wake);
        let diag = e.request(r#"{"cmd":"diag"}"#);
        assert!(diag.contains("\"state\":\"waked\""), "{}", diag);
        assert!(t0.elapsed() < Duration::from_millis(150), "realtime controls took {:?}", t0.elapsed());
        // 有界队列：后台忙时继续塞满后应明确拒绝
        let mut rejected = 0;
        for _ in 0..10 {
            let r = e.request(r#"{"cmd":"test_llm"}"#);
            if r.contains("\"ok\":false") {
                rejected += 1;
            }
        }
        assert!(rejected >= 1, "队列应有上限并在满时拒绝");
        drop(e);
        let _ = srv.join();
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn new_turn_invalidates_previous_turn() {
        let shared = Shared::new();
        let a = shared.new_turn();
        assert!(shared.is_turn(a));
        let b = shared.new_turn();
        assert!(!shared.is_turn(a) && shared.is_turn(b));
        assert!(shared.interrupt.load(Ordering::SeqCst));
        shared.invalidate_turn(b);
        assert!(!shared.is_turn(b));
        shared.invalidate_active_turn();
        assert_eq!(shared.active_turn(), 0);
    }

    #[test]
    fn stale_recording_turn_is_dropped_after_new_request() {
        let mut a = endpoint_audio_path("stale-turn");
        let shared = Shared::new();
        let (tx, rx) = channel();
        a.ambient_ready = true;
        a.ambient_db = -60.0;
        a.begin_listen(&shared, 1000);
        let mut now = 1020u64;
        for i in 0..20 {
            let db = if i % 2 == 0 { -24.0 } else { -29.0 };
            a.on_frame(&frame(db), now, &shared, &tx);
            now += 20;
        }
        // 新请求开启新轮次，旧的录音收尾不得提交识别
        let _new = shared.new_turn();
        for _ in 0..90 {
            a.on_frame(&frame(-78.0), now, &shared, &tx);
            now += 20;
        }
        assert!(rx.try_recv().is_err(), "旧轮次录音不应再送去识别");
    }

    #[test]
    fn failed_stream_only_clears_its_own_generation() {
        let shared = Shared::new();
        let old = shared.tts_next_gen();
        let current = shared.tts_next_gen();
        assert!(shared.tts_begin_stream_gen(current, 16000));
        assert!(shared.tts_push_gen(current, &[1, 2], 16000));
        shared.tts_clear_generation(Some(old));
        assert_eq!(shared.tts_current_gen(), current);
        assert!(!shared.tts_eos.load(Ordering::Acquire));
        shared.tts_clear_generation(Some(current));
        assert!(shared.tts_eos.load(Ordering::Acquire));
        assert_eq!(shared.tts_available(), 0);
        assert!(!shared.tts_push_gen(current, &[3], 16000));
    }

    #[test]
    fn late_llm_response_cannot_clear_new_turn_audio() {
        for engine in ["system", "doubao"] {
            check_late_response(engine);
        }
    }

    fn check_late_response(engine: &str) {
        use std::io::{BufRead, BufReader, Read, Write};
        use std::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let mut cfg = Config::default();
        cfg.llm.provider = "openai".into();
        cfg.llm.endpoint = format!("http://{}", listener.local_addr().unwrap());
        cfg.tts.engine = engine.into();
        let dir = std::env::temp_dir().join(format!("tangbao-late-llm-{}-{}", engine, now_ms()));
        let shared = Arc::new(Shared::new());
        let brain = Brain {
            bg_tx: sync_channel(1).0,
            shared: shared.clone(),
            audio: Arc::new(Mutex::new(AudioPath::new_for_test(cfg.clone(), dir.clone()))),
            files_dir: dir.clone(),
            web: Arc::new(Mutex::new(Default::default())),
        };
        let a = shared.new_turn();
        shared.set_interrupt(false);
        let worker = thread::spawn(move || brain.handle_direct_llm(&cfg, "A".into(), a));
        listener.set_nonblocking(true).unwrap();
        let deadline = Instant::now() + Duration::from_secs(5);
        let mut socket = loop {
            match listener.accept() {
                Ok((s, _)) => break s,
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                    assert!(!worker.is_finished() && Instant::now() < deadline);
                    thread::sleep(Duration::from_millis(5));
                }
                Err(e) => panic!("{e}"),
            }
        };
        socket.set_nonblocking(false).unwrap();
        socket.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
        let mut reader = BufReader::new(&socket);
        let mut length = 0;
        for line in reader.by_ref().lines() {
            let line = line.unwrap();
            if line.is_empty() { break; }
            if let Some(value) = line.to_ascii_lowercase().strip_prefix("content-length:") {
                length = value.trim().parse::<usize>().unwrap();
            }
        }
        assert!(length > 0);
        reader.read_exact(&mut vec![0; length]).unwrap();

        // A 已经发出请求。B 先拥有播放队列，再允许 A 返回。
        let b = shared.new_turn();
        shared.set_interrupt(false);
        let gen = shared.tts_next_gen();
        assert!(shared.tts_begin_stream_gen(gen, 16000));
        assert!(shared.tts_push_gen(gen, &[11, 22], 16000));
        let body = "data: {\"choices\":[{\"delta\":{\"content\":\"late\"}}]}\n\ndata: [DONE]\n\n";
        let _ = write!(socket, "HTTP/1.1 200 OK\r\nContent-Length: {}\r\n\r\n{}", body.len(), body);
        drop(socket);
        worker.join().unwrap();
        assert!(shared.is_turn(b));
        assert_eq!(shared.tts_current_gen(), gen);
        assert_eq!(shared.tts_pcm.lock().unwrap().iter().copied().collect::<Vec<_>>(), [11, 22]);
        assert!(!collect(&shared).iter().any(|e| matches!(e,
            Event::ReplyDelta { .. } | Event::ReplyFinal { .. } | Event::Skill { .. }
        )));
        if dir.exists() { std::fs::remove_dir_all(dir).unwrap(); }
    }

    #[test]
    fn late_playback_drain_from_old_turn_does_not_touch_new_listening() {
        let mut a = endpoint_audio_path("late-drain");
        let shared = Shared::new();
        a.state = State::Speaking;
        a.turn_id = shared.new_turn();
        a.begin_listen(&shared, 1000);
        let new_turn = a.turn_id;
        assert!(shared.is_turn(new_turn));
        a.on_playback_end(&shared);
        assert_eq!(a.state, State::Listening);
        assert!(shared.is_turn(new_turn));
    }

    #[test]
    fn duplicate_tool_call_is_not_executed_twice() {
        let mut executed = Vec::new();
        let mut runs = 0usize;
        let first = crate::turn::execute_tool_once(
            &mut executed,
            "speaker_set_volume",
            r#"{"volume":30}"#,
            || {
                runs += 1;
                r#"{"ok":true}"#.to_string()
            },
        );
        let second = crate::turn::execute_tool_once(
            &mut executed,
            "speaker_set_volume",
            r#"{"volume":30}"#,
            || {
                runs += 1;
                r#"{"ok":true,"second":true}"#.to_string()
            },
        );
        assert_eq!(runs, 1, "重试不能重复执行同一工具");
        assert_eq!(first, second);
        let other = crate::turn::execute_tool_once(
            &mut executed,
            "speaker_set_volume",
            r#"{"volume":40}"#,
            || {
                runs += 1;
                r#"{"ok":true}"#.to_string()
            },
        );
        assert_eq!(runs, 2);
        assert_eq!(other, r#"{"ok":true}"#);
    }

    #[test]
    fn stage_budget_caps_by_remaining_turn_budget() {
        let now = Instant::now();
        let deadline = now + Duration::from_secs(5);
        let left = stage_budget_ms(deadline, 20_000, now).max(1);
        assert!((4_900..=5_000).contains(&left), "left={left}");
        assert_eq!(stage_budget_ms(deadline, 2_000, now), 2_000);
        let past = now - Duration::from_secs(1);
        assert_eq!(stage_budget_ms(past, 20_000, now), 0);
    }

    #[test]
    fn thinking_timeout_invalidates_turn_and_allows_new_question() {
        let mut a = endpoint_audio_path("turn-timeout");
        let shared = Shared::new();
        let (tx, _rx) = channel();
        let old_turn = shared.new_turn();
        a.turn_id = old_turn;
        a.state = State::Thinking;
        a.thinking_since_ms = 1_000;
        a.on_frame(&frame(-70.0), 1_000 + DIRECT_THINKING_TIMEOUT_MS + 20, &shared, &tx);
        assert_eq!(a.state, State::Sleep);
        assert!(!shared.is_turn(old_turn), "超时后旧轮次应失效");
        let err = collect(&shared)
            .into_iter()
            .any(|e| matches!(e, Event::Error { code, .. } if code == "llm"));
        assert!(err, "应提示模型回复超时");
        // 超时后可立即重新提问，获得新轮次
        a.begin_listen(&shared, 50_000);
        let new_turn = a.turn_id;
        assert!(new_turn != old_turn && shared.is_turn(new_turn));
    }

    #[test]
    fn two_short_false_barges_downgrade_and_setting_change_restores() {
        let mut a = endpoint_audio_path("barge-fallback");
        let shared = Shared::new();
        let (tx, _rx) = channel();
        a.ambient_ready = true;
        a.ambient_db = -60.0;
        let mut start = 1000u64;
        for round in 1..=2 {
            a.begin_listen(&shared, start);
            a.barge_suspect_until_ms = start + 4500;
            let mut now = start + 20;
            for i in 0..20 {
                let db = if i % 2 == 0 { -24.0 } else { -29.0 };
                a.on_frame(&frame(db), now, &shared, &tx);
                now += 20;
            }
            for _ in 0..85 {
                a.on_frame(&frame(-78.0), now, &shared, &tx);
                now += 20;
            }
            a.state = State::Sleep;
            a.on_frame(&frame(-80.0), start + 4600, &shared, &tx);
            assert_eq!(a.false_barge_count, round);
            start += 8000;
        }
        assert!(a.force_keyword_barge, "连续两次短回声后应降级为唤醒词打断");
        let notice = collect(&shared)
            .into_iter()
            .any(|e| matches!(e, Event::Notice { .. }));
        assert!(notice, "降级时应提示用户");

        // 修改无关设置不能清掉降级状态
        let mut cfg = a.cfg.clone();
        cfg.dialog.followup_ms = cfg.dialog.followup_ms.saturating_add(100);
        a.apply_cfg(cfg);
        assert!(a.force_keyword_barge && a.false_barge_count == 2);

        // 修改打断设置后恢复实时打断
        let mut cfg = a.cfg.clone();
        cfg.dialog.barge_auto_fallback = !cfg.dialog.barge_auto_fallback;
        a.apply_cfg(cfg);
        assert!(!a.force_keyword_barge && a.false_barge_count == 0);
    }

    #[test]
    fn recognized_text_cancels_echo_suspect() {
        let mut a = endpoint_audio_path("barge-recognized");
        let shared = Shared::new();
        let (tx, _rx) = channel();
        a.ambient_ready = true;
        a.ambient_db = -60.0;
        a.begin_listen(&shared, 1000);
        a.barge_suspect_until_ms = 5500;
        a.barge_last_utterance_ms = 300;
        // 用户只说“停”且被识别：撤销观察，不再计为误打断
        a.clear_barge_suspect();
        a.state = State::Sleep;
        a.on_frame(&frame(-80.0), 5520, &shared, &tx);
        assert_eq!(a.false_barge_count, 0);
        assert!(!a.force_keyword_barge);
        assert!(!collect(&shared)
            .into_iter()
            .any(|e| matches!(e, Event::Notice { .. })));
    }

    #[test]
    fn followup_source_switch_does_not_erase_confirmed_audio() {
        let mut a = endpoint_audio_path("followup-source-switch");
        let shared = Shared::new();
        let (tx, rx) = channel();
        a.ambient_ready = true;
        a.ambient_db = -85.0;
        a.state = State::Speaking;
        a.on_playback_end(&shared);
        let mut now = a.followup_guard_until_ms;
        a.listen_reanchor_frames = 10;
        for _ in 0..10 {
            a.on_frame(&frame(-47.0), now, &shared, &tx);
            now += 20;
        }
        assert_eq!(a.state, State::Followup);
        assert_eq!(a.listen_reanchor_frames, 0);
        let onset = frame(-30.0);
        for _ in 0..12 {
            a.on_frame(&onset, now, &shared, &tx);
            now += 20;
        }
        assert_eq!(a.state, State::Listening);
        assert!(a.rec.ends_with(&onset.repeat(12)));
        assert!(rx.try_recv().is_err());
    }

    #[test]
    fn followup_digital_silence_and_noise_bursts_never_submit() {
        let mut a = endpoint_audio_path("followup-silence");
        let shared = Shared::new();
        let (tx, rx) = channel();
        a.ambient_ready = true;
        a.ambient_db = -100.0;
        a.state = State::Speaking;
        a.on_playback_end(&shared);
        let start = a.followup_guard_until_ms;
        for i in 0..=(a.followup_deadline - start) / 20 + 1 {
            let db = match i % 60 {
                0..=29 => -120.0,
                30..=44 => -78.0,
                45..=47 => -41.0,
                _ => -94.0,
            };
            a.on_frame(&frame(db), start + i * 20, &shared, &tx);
            assert_ne!(a.state, State::Listening, "frame {i}");
        }
        assert_eq!(a.state, State::Sleep);
        assert!(rx.try_recv().is_err());
    }

    #[test]
    fn quiet_followup_keeps_first_syllable_at_different_delays() {
        let shared = Shared::new();
        let (tx, rx) = channel();
        for delay in [0, 1000, 3000, 5000] {
            let mut a = endpoint_audio_path("followup-quiet");
            a.ambient_ready = true;
            a.ambient_db = -82.0;
            a.state = State::Speaking;
            a.on_playback_end(&shared);
            let start = a.followup_guard_until_ms;
            for i in 0..delay / 20 {
                a.on_frame(&frame(-85.0), start + i * 20, &shared, &tx);
            }
            let onset = frame(-53.0);
            for i in 0..10 {
                a.on_frame(&onset, start + delay + i * 20, &shared, &tx);
            }
            assert_eq!(a.state, State::Listening);
            assert!(a.rec.ends_with(&onset.repeat(10)));
            assert!(rx.try_recv().is_err());
        }
    }

    #[test]
    fn late_speech_does_not_finish_on_its_first_confirmed_frame() {
        for followup in [false, true] {
            let mut a = endpoint_audio_path("late-onset");
            let shared = Shared::new();
            let (tx, rx) = channel();
            a.ambient_ready = true;
            a.ambient_db = -60.0;
            let mut now = now_ms();
            if followup {
                a.state = State::Speaking;
                a.on_playback_end(&shared);
                now = a.followup_guard_until_ms;
            } else {
                a.begin_listen(&shared, now);
            }
            for _ in 0..150 {
                a.on_frame(&frame(-60.0), now, &shared, &tx);
                now += 20;
            }
            for i in 0..35 {
                a.on_frame(&speech_frame(i), now, &shared, &tx);
                now += 20;
                assert!(rx.try_recv().is_err(), "followup={followup}, frame={i}");
            }
            assert_eq!(a.state, State::Listening);
            for _ in 0..(END_SILENCE_MS / 20 + 1) {
                a.on_frame(&frame(-60.0), now, &shared, &tx);
                now += 20;
            }
            assert!(matches!(rx.try_recv(), Ok(Job::Utterance(_, auto, _)) if auto == followup));
            assert!(rx.try_recv().is_err());
        }
    }

    #[test]
    fn fresh_wake_restores_followup_without_erasing_history() {
        let shared = Shared::new();
        let mut a = endpoint_audio_path("fresh-wake");
        a.cfg.wake.enabled = true;
        a.session.push("user", "北京天气");
        a.session.turns = a.cfg.dialog.max_turns;
        a.state = State::Speaking;
        a.on_playback_end(&shared);
        assert_eq!(a.state, State::Sleep);
        a.external_wake(&shared, "糖包糖包", 1.0);
        assert_eq!(a.state, State::Waked);
        assert_eq!(a.session.turns, 0);
        assert_eq!(a.session.history.len(), 1);
        a.session.turns = 1;
        a.state = State::Speaking;
        a.on_playback_end(&shared);
        assert_eq!(a.state, State::Followup);
        a.begin_listen(&shared, now_ms());
        assert_eq!(a.session.turns, 1);
        a.set_state(&shared, State::Sleep);
        a.begin_listen(&shared, now_ms());
        assert_eq!(a.session.turns, 0);
    }

    fn weather_fixture() -> weather::Weather {
        let today = civil::local_parts(now_ms() as i64, 480).0;
        let v = json!({
            "utc_offset_seconds":28800,
            "current":{"temperature_2m":8,"wind_speed_10m":2,"weather_code":0},
            "daily":{
                "time":[today.iso(),today.add_days(1).iso(),today.add_days(2).iso()],
                "weather_code":[0,61,3],
                "temperature_2m_max":[10,9,8],"temperature_2m_min":[5,4,3]
            }
        });
        weather::parse_forecast(&v, "龙口市").unwrap()
    }

    #[test]
    fn weather_text_request_speaks_once_and_drops_cache_on_location_change() {
        let dir = std::env::temp_dir().join(format!("tangbao-weather-{}", now_ms()));
        let mut cfg = Config::default();
        cfg.tts.engine = "system".into();
        cfg.dialog.continuous = true;
        let mut e = Engine::new(cfg, dir.clone());
        e.audio.lock().unwrap().last_weather = Some(weather_fixture());
        for (text, expected) in [("明天天气怎么样", "龙口市明天小雨"), ("后天天气", "龙口市后天阴")] {
            let res = e.request(&json!({"cmd":"simulate_text","text":text}).to_string());
            assert_eq!(serde_json::from_str::<Value>(&res).unwrap()["local"], true);
            let deadline = Instant::now() + Duration::from_secs(3);
            while e.audio.lock().unwrap().state != State::Speaking {
                assert!(Instant::now() < deadline);
                thread::sleep(Duration::from_millis(5));
            }
            let tid = e.shared.active_turn();
            let events = collect(&e.shared);
            assert!(!events.iter().any(|ev| matches!(ev, Event::Skill { .. })));
            assert_eq!(events.iter().filter(|ev| matches!(ev, Event::SpeakStart { .. })).count(), 1);
            assert!(events.iter().any(|ev| matches!(ev, Event::ReplyFinal { text, turn_id }
                if *turn_id == tid && text.starts_with(expected))));
            assert!(events.iter().any(|ev| matches!(ev, Event::SpeakStart { text, engine, turn_id, .. }
                if *turn_id == tid && engine == "system" && text.starts_with(expected))));
            e.notify_playback(false);
            assert_eq!(e.audio.lock().unwrap().state, State::Followup);
        }
        let mut cfg = e.cfg.clone();
        cfg.weather.lat += 0.1;
        e.set_config(cfg);
        assert!(e.audio.lock().unwrap().last_weather.is_none());
        drop(e);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn weather_voice_uses_configured_tts_and_discards_late_audio() {
        use std::io::{BufRead, BufReader, Read, Write};
        use std::net::TcpListener;

        for mode in ["pcm", "interrupted", "unavailable"] {
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            let mut cfg = Config::default();
            cfg.skills.enabled = true;
            cfg.tts.engine = "cloud".into();
            cfg.tts.endpoint = format!("http://{}", listener.local_addr().unwrap());
            let shared = Arc::new(Shared::new());
            let tid = shared.new_turn();
            let mut audio = AudioPath::new_for_test(cfg, PathBuf::new());
            audio.turn_id = tid;
            audio.last_weather = Some(weather_fixture());
            let brain = Brain {
                bg_tx: sync_channel(1).0,
                web: Arc::new(Mutex::new(Default::default())),
                shared: shared.clone(),
                audio: Arc::new(Mutex::new(audio)),
                files_dir: PathBuf::new(),
            };
            let worker = thread::spawn(move || brain.handle_text("明天天气怎么样".into(), tid));
            listener.set_nonblocking(true).unwrap();
            let deadline = Instant::now() + Duration::from_secs(3);
            let mut stream = loop {
                if let Ok((s, _)) = listener.accept() { break s; }
                assert!(!worker.is_finished() && Instant::now() < deadline);
                thread::sleep(Duration::from_millis(5));
            };
            stream.set_nonblocking(false).unwrap();
            stream.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
            let mut reader = BufReader::new(&stream);
            let mut len = 0;
            for line in reader.by_ref().lines() {
                let line = line.unwrap();
                if line.is_empty() { break; }
                if let Some(value) = line.to_ascii_lowercase().strip_prefix("content-length:") {
                    len = value.trim().parse().unwrap();
                }
            }
            let mut body = vec![0; len];
            reader.read_exact(&mut body).unwrap();
            let body: Value = serde_json::from_slice(&body).unwrap();
            let input = body["input"].as_str().unwrap();
            assert!(input.starts_with("龙口市明天小雨"));
            if mode == "interrupted" {
                shared.new_turn();
                shared.set_interrupt(false);
            }
            let status = if mode == "unavailable" { "503 Unavailable" } else { "200 OK" };
            write!(stream, "HTTP/1.1 {status}\r\nContent-Length: 4\r\nConnection: close\r\n\r\n").unwrap();
            stream.write_all(&[1, 0, 2, 0]).unwrap();
            drop(stream);
            worker.join().unwrap();
            let events = collect(&shared);
            assert!(events.iter().any(|e| matches!(e, Event::ReplyFinal { text, .. } if text == input)));
            let starts: Vec<_> = events.iter().filter_map(|ev| match ev {
                Event::SpeakStart { engine, .. } => Some(engine.as_str()),
                _ => None,
            }).collect();
            match mode {
                "pcm" => {
                    assert_eq!(starts, ["cloud"]);
                    assert_eq!(shared.tts_pcm.lock().unwrap().iter().copied().collect::<Vec<_>>(), [1, 2]);
                }
                "interrupted" => {
                    assert!(starts.is_empty());
                    assert_eq!(shared.tts_available(), 0);
                }
                _ => assert_eq!(starts, ["system"]),
            }
        }
    }

    #[test]
    fn local_controls_still_respond_while_interrupted_and_offline() {
        let dir = std::env::temp_dir().join(format!("tangbao-offline-local-{}", now_ms()));
        let mut e = Engine::new(Config::default(), dir.clone());
        e.shared.interrupt.store(true, Ordering::SeqCst);
        collect(&e.shared);
        for text in ["暂停播放", "音量调到 30", "倒计时5分钟", "现在几点了"] {
            let reply = e.request(&json!({"cmd":"simulate_text","text":text}).to_string());
            let v: Value = serde_json::from_str(&reply).unwrap();
            assert_eq!(v["ok"], true, "text={}", text);
            assert_eq!(v["local"], true, "本地技能应无需网络即可响应: {}", text);
        }
        let skills = collect(&e.shared)
            .into_iter()
            .filter(|ev| matches!(ev, Event::Skill { .. }))
            .count();
        assert_eq!(skills, 4, "暂停/音量/倒计时/报时应直接命中本地技能");
        drop(e);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn wake_words_are_stripped_from_recognized_text() {
        let words = vec!["糖包糖包".to_string(), "小智小智".to_string()];
        assert_eq!(crate::turn::strip_wake_words("糖包糖包 放首歌", &words), "放首歌");
        assert_eq!(crate::turn::strip_wake_words("糖包糖包，音量调到30", &words), "音量调到30");
        assert_eq!(crate::turn::strip_wake_words("小智小智", &words), "");
        assert_eq!(crate::turn::strip_wake_words("糖包糖包！糖包糖包 暂停", &words), "暂停");
        assert_eq!(crate::turn::strip_wake_words("今天天气", &words), "今天天气");
    }

    #[test]
    fn keyword_barge_preroll_is_bounded_and_keeps_following_command() {
        let mut a = endpoint_audio_path("preroll-command");
        let shared = Shared::new();
        let (tx, rx) = channel();
        a.state = State::Speaking;
        // 1.4s 以上的外放/唤醒词缓存，只应保留最近 1.4s
        for i in 0..90 {
            a.on_frame(&frame(-34.0), i * 20, &shared, &tx);
        }
        assert_eq!(a.preroll.len(), SR as usize * 14 / 10);
        a.external_wake(&shared, "糖包糖包", 1.0);
        let preroll_ms = a.utterance_preroll_ms;
        assert!(preroll_ms <= 1400 && preroll_ms >= 1200, "preroll_ms={preroll_ms}");
        // 唤醒词之后紧接的真实指令继续追加到同一录音
        let mut now = 90 * 20 + 20;
        for _ in 0..15 {
            a.on_frame(&speech_frame(0), now, &shared, &tx);
            now += 20;
        }
        for _ in 0..85 {
            a.on_frame(&frame(-78.0), now, &shared, &tx);
            now += 20;
        }
        let job = rx.try_recv().expect("应按端点提交录音");
        match job {
            Job::Utterance(pcm, _, _) => {
                let total_ms = pcm.len() * 1000 / SR as usize;
                let voiced_ms = a.utterance_voiced_ms;
                assert!(total_ms > preroll_ms as usize, "应包含后续指令");
                let _ = voiced_ms;
            }
            _ => panic!("unexpected job"),
        }
    }

    #[test]
    fn only_current_asr_callback_can_consume_recording() {
        let dir = std::env::temp_dir().join(format!("tangbao-asr-{}", now_ms()));
        let mut e = Engine::new(Config::default(), dir.clone());
        let turn_a = e.shared.new_turn();
        {
            let mut a = e.audio.lock().unwrap();
            a.state = State::Thinking;
            a.pending_utterance = Some((222, vec![0.5]));
            a.pending_turn = turn_a;
        }
        collect(&e.shared);
        for cmd in ["asr_failed", "asr_result"] {
            for id in [json!(111), json!(0), Value::Null, json!(-1)] {
                let reply = e.request(&json!({"cmd": cmd, "id": id, "text":"旧指令"}).to_string());
                assert_eq!(serde_json::from_str::<Value>(&reply).unwrap()["ok"], false);
                let a = e.audio.lock().unwrap();
                assert_eq!(a.pending_utterance.as_ref().unwrap().0, 222);
                assert_eq!(a.state, State::Thinking);
            }
        }
        assert!(collect(&e.shared).is_empty());
        let failed = r#"{"cmd":"asr_failed","id":222}"#;
        assert!(e.request(failed).contains("\"ok\":true"));
        assert_eq!(e.audio.lock().unwrap().state, State::Sleep);
        assert!(e.request(failed).contains("\"ok\":false"));
        let turn_b = e.shared.new_turn();
        {
            let mut a = e.audio.lock().unwrap();
            a.state = State::Thinking;
            a.pending_utterance = Some((333, vec![0.5]));
            a.pending_turn = turn_b;
        }
        e.request(r#"{"cmd":"start_listen"}"#);
        e.request(r#"{"cmd":"asr_failed","id":333}"#);
        assert_eq!(e.audio.lock().unwrap().state, State::Listening);
        drop(e);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn playback_started_command_wired() {
        let mut cfg = Config::default();
        cfg.wake.enabled = false;
        let n = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        let dir = std::env::temp_dir().join(format!("tangbao-exit-cmd-test-{}", n));
        std::fs::create_dir_all(&dir).unwrap();
        let mut e = Engine::new(cfg, dir.clone());
        e.start();
        {
            let shared = e.shared.clone();
            let mut a = e.audio.lock().unwrap();
            a.set_state(&shared, State::Followup);
        }
        let r = e.request(r#"{"cmd":"playback_started"}"#);
        assert!(r.contains("\"ok\":true") && r.contains("\"state\":\"sleep\""), "reply: {}", r);
        assert_eq!(e.audio.lock().unwrap().state, State::Sleep);
        e.stop();
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn doubao_asr_routes_through_local_worker() {
        let mut cfg = Config::default();
        cfg.wake.enabled = false;
        // 旧配置即使残留云端字段，也固定走本地豆包识别。
        cfg.asr.provider = "doubao".to_string();

        let n = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        let dir = std::env::temp_dir().join(format!("tangbao-doubao-route-test-{}", n));
        std::fs::create_dir_all(&dir).unwrap();
        let mut a = AudioPath::new_for_test(cfg, dir.clone());
        let shared = Shared::new();
        let (tx, rx) = channel();
        a.turn_id = shared.new_turn();
        a.rec = vec![0.0f32; 16_000 * 2]; // 2 s 录音
        a.had_speech = true;
        a.finalize_utterance(&shared, &tx, 5000);
        assert!(
            matches!(rx.try_recv(), Ok(Job::Utterance(_, _, _))),
            "直连模式应交给 Rust 识别线程走豆包 ASR"
        );
        assert!(a.pending_utterance.is_none(), "不应走 sherpa 端侧回调路径");
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn post_speech_elevated_noise_finishes_utterance_without_clearing() {
        let mut a = endpoint_audio_path("post-speech-noise");
        let shared = Shared::new();
        let (tx, rx) = channel();
        let mut now = 1000u64;
        // 待机底噪 -55 dBFS
        for _ in 0..40 {
            a.on_frame(&frame(-55.0), now, &shared, &tx);
            now += 20;
        }
        a.begin_listen(&shared, now);
        now += 20;
        // 用户正常说话 600ms（峰值 -20 dBFS）
        for i in 0..30 {
            a.on_frame(&speech_frame(i), now, &shared, &tx);
            now += 20;
        }
        assert!(a.had_speech);
        // 说完话后底噪整体抬高到 -42..-37 dBFS（旧算法会认为一直 > -49 而卡死到 60s）
        for i in 0..120 {
            let db = if i % 3 == 0 { -37.0 } else { -42.0 };
            a.on_frame(&frame(db), now, &shared, &tx);
            now += 20;
            if a.state == State::Thinking {
                break;
            }
        }
        assert_eq!(a.state, State::Thinking, "说完话后的抬高底噪应在数秒内收尾，不应卡死到 60s");
        assert!(
            matches!(rx.try_recv(), Ok(Job::Utterance(pcm, _, _)) if pcm.len() >= 30 * FRAME),
            "必须保留用户刚才说的话并送去识别"
        );
    }

    #[test]
    fn brief_noise_spike_does_not_reset_end_silence() {
        let mut a = endpoint_audio_path("spike-debounce");
        let shared = Shared::new();
        let (tx, _rx) = channel();
        let mut now = 1000u64;
        for _ in 0..40 {
            a.on_frame(&frame(-55.0), now, &shared, &tx);
            now += 20;
        }
        a.begin_listen(&shared, now);
        now += 20;
        for _ in 0..20 {
            a.on_frame(&frame(-20.0), now, &shared, &tx);
            now += 20;
        }
        assert!(a.had_speech);
        // 静音中每隔 0.5s 夹杂 40ms（2 帧）短暂噪声尖峰，不应重置静音收尾计时
        for i in 0..85 {
            let db = if i == 25 || i == 26 || i == 50 || i == 51 { -30.0 } else { -55.0 };
            a.on_frame(&frame(db), now, &shared, &tx);
            now += 20;
            if a.state == State::Thinking {
                break;
            }
        }
        assert_eq!(a.state, State::Thinking, "偶发 40ms 噪声尖峰不应阻止静音收尾");
    }

    #[test]
    fn audio_source_switch_recalibrates_ambient_without_60s_hang() {
        let mut cfg = Config::default();
        cfg.wake.enabled = false;
        let n = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        let dir = std::env::temp_dir().join(format!("tangbao-src-switch-test-{}", n));
        std::fs::create_dir_all(&dir).unwrap();
        let mut e = Engine::new(cfg, dir.clone());
        e.start();
        let _ = e.request(r#"{"cmd":"audio_path","aec":false,"source":"VOICE_RECOGNITION"}"#);
        let shared = e.shared.clone();
        let (tx, _rx) = channel();
        let mut now = 1000u64;
        {
            let mut a = e.audio.lock().unwrap();
            for _ in 0..30 {
                a.on_frame(&frame(-58.0), now, &shared, &tx);
                now += 20;
            }
            a.begin_listen(&shared, now);
        }
        // 切换到 VOICE_COMMUNICATION，底噪跳到 -40 dBFS
        let _ = e.request(r#"{"cmd":"audio_path","aec":true,"source":"VOICE_COMMUNICATION"}"#);
        {
            let mut a = e.audio.lock().unwrap();
            for _ in 0..15 {
                a.on_frame(&frame(-40.0), now, &shared, &tx);
                now += 20;
            }
            assert!(!a.had_speech, "切源过渡期不应误判为开口");
        assert!(
            (a.listen_ambient_db - (-40.0)).abs() < 1.5,
            "应已重标定到新源底噪 -40 dBFS，实测={}",
            a.listen_ambient_db
        );
        }
        e.stop();
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn noisy_room_fluctuating_after_speech_finishes_utterance() {
        let mut a = endpoint_audio_path("noisy-fluct");
        let shared = Shared::new();
        let (tx, rx) = channel();
        let mut now = 1000u64;
        // 待机略微安静的瞬间：-48 dBFS
        for _ in 0..40 {
            a.on_frame(&frame(-48.0), now, &shared, &tx);
            now += 20;
        }
        a.begin_listen(&shared, now);
        now += 20;
        // 用户正常说话 800ms（-20..-26 dBFS）
        for i in 0..40 {
            a.on_frame(&speech_frame(i), now, &shared, &tx);
            now += 20;
        }
        assert!(a.had_speech);
        // 说完话后房间有明显波动噪音（-44..-34 dBFS，波动 10dB），旧算法会一直卡到 60s
        let pattern = [-44.0, -42.0, -39.0, -36.0, -34.0, -38.0, -41.0, -43.0];
        for i in 0..250 {
            let db = pattern[i % pattern.len()];
            a.on_frame(&frame(db), now, &shared, &tx);
            now += 20;
            if a.state == State::Thinking {
                break;
            }
        }
        assert_eq!(a.state, State::Thinking, "波动环境噪声下说完话也应在数秒内收尾");
        assert!(
            matches!(rx.try_recv(), Ok(Job::Utterance(pcm, _, _)) if pcm.len() >= 40 * FRAME),
            "必须保留用户语音并送去识别"
        );
    }

    #[test]
    fn noisy_room_with_periodic_100ms_spikes_finishes_utterance() {
        let mut a = endpoint_audio_path("noisy-spikes");
        let shared = Shared::new();
        let (tx, _rx) = channel();
        let mut now = 1000u64;
        for _ in 0..40 {
            a.on_frame(&frame(-50.0), now, &shared, &tx);
            now += 20;
        }
        a.begin_listen(&shared, now);
        now += 20;
        for i in 0..30 {
            a.on_frame(&speech_frame(i), now, &shared, &tx);
            now += 20;
        }
        assert!(a.had_speech);
        // 每 1.0s（50 帧）出现一次 100ms（5 帧）突发噪声到 -30 dBFS（足以击败旧 80ms 防抖）
        for i in 0..200 {
            let db = if (i % 50) >= 20 && (i % 50) < 25 { -30.0 } else { -45.0 };
            a.on_frame(&frame(db), now, &shared, &tx);
            now += 20;
            if a.state == State::Thinking {
                break;
            }
        }
        assert_eq!(a.state, State::Thinking, "周期性 100ms 噪声尖峰不应无限拖住聆听");
    }

    #[test]
    fn wake_enters_waked_ignores_audio_and_waits_for_ack_done() {
        let mut a = endpoint_audio_path("wake-ack-wait");
        a.cfg.wake.enabled = true;
        let shared = Shared::new();
        let (tx, _rx) = channel();
        let now = 1000u64;
        a.external_wake(&shared, "糖包糖包", 1.0);
        assert_eq!(a.state, State::Waked, "唤醒后应先进入 Waked 播报「我在」");
        assert!(a.waked_deadline > 0);
        // 播报「我在」期间的大声帧不应被当成用户说话
        for i in 0..10 {
            a.on_frame(&speech_frame(i), now + i as u64 * 20, &shared, &tx);
        }
        assert_eq!(a.state, State::Waked);
        assert!(a.rec.is_empty());
        assert!(!a.had_speech);
        // Java 回报「我在」播完，进入聆听并清掉兜底计时
        a.waked_deadline = 0;
        a.begin_listen(&shared, now + 500);
        assert_eq!(a.state, State::Listening);
        assert_eq!(a.waked_deadline, 0);
        assert_eq!(a.listen_deadline, now + 500 + LISTEN_TIMEOUT_MS);
    }

    #[test]
    fn waked_fallback_timeout_enters_listening() {
        let mut a = endpoint_audio_path("wake-ack-fallback");
        a.cfg.wake.enabled = true;
        let shared = Shared::new();
        let (tx, _rx) = channel();
        a.external_wake(&shared, "糖包糖包", 1.0);
        assert_eq!(a.state, State::Waked);
        let deadline = a.waked_deadline;
        a.on_frame(&frame(-50.0), deadline - 1, &shared, &tx);
        assert_eq!(a.state, State::Waked);
        a.on_frame(&frame(-50.0), deadline, &shared, &tx);
        assert_eq!(a.state, State::Listening, "未收到 wake_ack_done 超时后应兜底进入 Listening");
    }

    #[test]
    fn aec_short_interruption_preserves_onset_and_tail() {
        let mut a = endpoint_audio_path("aec-prefix");
        a.cfg.dialog.barge_in = "auto".into();
        a.aec_path = true;
        let shared = Shared::new();
        let (tx, _rx) = channel();
        a.state = State::Speaking;
        a.gate.begin(0, -60.0);
        for i in 0..30 {
            a.on_frame(&frame(-52.0), i * 20, &shared, &tx);
        }
        for i in 30..40 {
            a.on_frame(&frame(-33.0), i * 20, &shared, &tx);
        }
        assert_eq!(a.state, State::Listening);
        assert!(a.rec.ends_with(&frame(-33.0).repeat(10)));
        let n = a.rec.len();
        a.on_playback_end(&shared);
        a.on_frame(&frame(-37.0), 800, &shared, &tx);
        assert_eq!(a.rec.len(), n + FRAME);
        assert!(a.had_speech);
    }

    #[test]
    fn delayed_keyword_keeps_bounded_pcm_even_when_command_has_ended() {
        let mut a = endpoint_audio_path("keyword-prefix");
        let shared = Shared::new();
        let (tx, _rx) = channel();
        a.state = State::Speaking;
        for i in 0..90 {
            a.on_frame(&frame(-34.0), i * 20, &shared, &tx);
        }
        a.external_wake(&shared, "糖包糖包", 1.0);
        assert_eq!(a.rec, frame(-34.0).repeat(70));
        assert!(a.had_speech);
        assert!(a.preroll.is_empty());
    }

    #[test]
    fn keyword_barge_in_stops_then_listens_without_ack() {
        let mut a = endpoint_audio_path("wake-barge-waked");
        let shared = Shared::new();
        a.set_state(&shared, State::Speaking);
        // Drain state event
        while shared.poll_event().is_some() {}
        a.external_wake(&shared, "糖包糖包", 1.0);
        assert_eq!(a.state, State::Listening);
        let mut types = Vec::new();
        while let Some(e) = shared.poll_event() {
            let v: Value = serde_json::from_str(&e.to_json()).unwrap();
            if let Some(t) = v.get("type").and_then(|x| x.as_str()) {
                types.push(t.to_string());
            }
        }
        let end_idx = types.iter().position(|t| t == "speak_end").expect("missing speak_end");
        let barge_idx = types.iter().position(|t| t == "barge_in").expect("missing barge_in");
        assert!(end_idx < barge_idx, "speak_end 应先于 barge_in 发出: {:?}", types);
    }

    #[test]
    fn long_url_never_reaches_a_sentence_even_when_split_per_character() {
        let mut sp = SentenceSplitter::new();
        let mut parts = Vec::new();
        let input = format!("今天的结果可以在这里查看https://a.cn/{}?q=secret。气温25度！", "x".repeat(200));
        for ch in input.chars() { parts.extend(sp.push(&ch.to_string())); }
        parts.extend(sp.finish());
        assert_eq!(parts.concat(), "今天的结果可以在这里查看。气温25度！");
    }

    #[test]
    fn sentence_splitter_cuts_first_clause_and_strips_markdown() {
        let mut sp = SentenceSplitter::new();
        let s1 = sp.push("今天北京天气非常不错，");
        assert_eq!(s1.len(), 0);
        let s2 = sp.push("适合出去散步，");
        assert_eq!(s2.len(), 1);
        assert!(s2[0].contains("今天北京天气非常不错"));

        let s3 = sp.push("**重点提示**：记得带水！\n");
        assert!(s3.iter().any(|x| x.contains("重点提示") && !x.contains('*')));

        let s4 = sp.push("   ***   ");
        assert!(s4.is_empty());
        assert_eq!(sp.finish(), None);
    }

    #[test]
    fn shared_tts_eos_returns_zero_while_streaming_and_neg_one_after_finish() {
        let shared = Shared::new();
        let mut buf = [0u8; 64];
        // 初始 tts_eos = true，空队列返回 -1
        assert_eq!(shared.tts_read(&mut buf), -1);

        // 开始流式推流：空队列返回 0（等待下一句）
        shared.tts_begin_stream(24_000);
        assert_eq!(shared.tts_read(&mut buf), 0);

        // 推入 2 个采样点 → 读出 4 字节，读完后仍返回 0
        shared.tts_push(&[100, -100], 24_000);
        assert_eq!(shared.tts_read(&mut buf), 4);
        assert_eq!(shared.tts_read(&mut buf), 0);

        // 标记结束 → 返回 -1
        shared.tts_finish_stream();
        assert_eq!(shared.tts_read(&mut buf), -1);
    }

    #[test]
    fn shared_tts_gen_isolates_stale_worker_after_clear() {
        let shared = Shared::new();
        let g1 = shared.tts_next_gen();
        assert!(shared.tts_begin_stream_gen(g1, 24_000));
        assert!(shared.tts_push_gen(g1, &[10, 20], 24_000));

        // 打断清空：递增 tts_gen，旧代次失效
        shared.tts_clear();
        let g2 = shared.tts_next_gen();
        assert!(g2 > g1);
        assert!(shared.tts_begin_stream_gen(g2, 24_000));

        // 旧代次迟到写入与收口全部被拒绝，不能污染新回合
        assert!(!shared.tts_push_gen(g1, &[99, 99], 24_000));
        assert!(!shared.tts_finish_stream_gen(g1));

        let mut buf = [0u8; 32];
        assert_eq!(shared.tts_read(&mut buf), 0, "旧代次不能提前置位新回合的 tts_eos");
        assert!(shared.tts_push_gen(g2, &[42], 24_000));
        assert_eq!(shared.tts_read(&mut buf), 2);
        assert!(shared.tts_finish_stream_gen(g2));
        assert_eq!(shared.tts_read(&mut buf), -1);
    }
}
