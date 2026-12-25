//! 对话状态机 + 打断仲裁 + 回声门。
//!
//! 关键设计（对应“无降噪麦克风会被自己打断”的痛点）：
//! 播报期间不依赖硬件 AEC，而是**测**回声：跟踪 TTS 外放的峰值包络，
//! 输入必须明显高于这个包络才可能触发。手机有 HAL AEC 时回声残留很低，
//! 门限自动收紧；平板没有 AEC 时回声很强，门限自动抬高并标记
//! [`EchoGate::echo_is_strong`]，由上层决定是否降级成唤醒词打断。
//!
//! v2 相比 v1 的修正是**包络只升不降、只对“非候选”帧更新**：
//! - 起播后 500ms 标定期取峰值，不再用前 300ms 的瞬时值当基线；
//! - 不在“人声候选”期间抬高包络，避免真正的人声把自己的门限顶起来；
//! - 超过 240ms 的 TTS 句间停顿后重新标定，恢复出声的 250ms 内不判定；
//! - 播放器 flush/pause 后 400ms 内不判定（AEC 参考信号突变，残留会短暂冲高）；
//! - 触发后 1200ms 冷却，同一句话不会连环触发。

use std::time::{SystemTime, UNIX_EPOCH};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum State {
    /// 待唤醒（低功耗聆听）
    Sleep,
    /// 唤醒应答中
    Waked,
    /// 正在录音识别
    Listening,
    /// 识别/思考中
    Thinking,
    /// 播报中
    Speaking,
    /// 连续对话的等待窗口
    Followup,
}

impl State {
    pub fn as_str(&self) -> &'static str {
        match self {
            State::Sleep => "sleep",
            State::Waked => "waked",
            State::Listening => "listening",
            State::Thinking => "thinking",
            State::Speaking => "speaking",
            State::Followup => "followup",
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum BargeMode {
    Off,
    Keyword,
    Any,
}

impl BargeMode {
    pub fn parse(s: &str) -> BargeMode {
        match s {
            "off" => BargeMode::Off,
            // "auto"：说话就打断，检测到强回声且链路没有 AEC 时由上层自动降级
            "any" | "auto" => BargeMode::Any,
            _ => BargeMode::Keyword,
        }
    }
    pub fn as_str(&self) -> &'static str {
        match self {
            BargeMode::Off => "off",
            BargeMode::Keyword => "keyword",
            BargeMode::Any => "any",
        }
    }
}

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// 起播后用于标定回声峰值的时长。
const SETTLE_MS: u32 = 500;
/// 判定门限至少比回声峰值高这么多（dB）。
const MIN_GAIN_DB: f32 = 9.0;
/// 单帧跳变超过这么多才当作“人声候选”；更小的跳变按回声波动跟随。
const VOICE_JUMP_DB: f32 = 10.0;
/// 回声峰值比环境底噪高这么多，视为“没有硬件 AEC / AEC 失效”。
const STRONG_ECHO_DB: f32 = 24.0;
/// 强回声设备的保守门限。
const CONSERVATIVE_GAIN_DB: f32 = 12.0;
/// 强回声设备的保守确认时长。
const CONSERVATIVE_MIN_MS: u32 = 450;
/// 绝对门限：再安静也不会低于这个值判定打断。
const ABS_FLOOR_DB: f32 = -42.0;
/// 低于回声峰值这么多，开始累计“TTS 停顿”。
const QUIET_DROP_DB: f32 = 12.0;
/// TTS 停顿达到这个时长后，恢复出声要重新标定。
const PAUSE_MS: u32 = 240;
/// 停顿恢复后的静默标定窗口。
const RESUME_GUARD_MS: u64 = 250;
/// 播放器 flush/pause 后的失配屏蔽窗口。
const FLUSH_GUARD_MS: u64 = 400;
/// 触发打断后的冷却。
const COOLDOWN_MS: u64 = 1200;
/// 回声峰值每秒衰减（dB/20ms 帧）。
const DECAY_DB_PER_FRAME: f32 = 0.1;

/// 播报期间的自适应回声门（v2）。
#[derive(Clone, Debug)]
pub struct EchoGate {
    pub ratio: f32,
    pub min_ms: u32,
    pub grace_ms: u32,
    /// 回声峰值包络（dBFS）
    echo_peak_db: f32,
    /// 播报前的环境噪声底（dBFS）
    noise_db: f32,
    /// 标定帧数
    settle_frames: u32,
    settled: bool,
    /// 回声是否明显强于环境底（通常 = 没有硬件 AEC）
    strong_echo: bool,
    /// 连续超阈值的时长
    above_ms: u32,
    /// 是否处于“人声候选”窗口
    candidate: bool,
    candidate_peak_db: f32,
    /// 连续低于回声峰值 12dB 的时长
    quiet_ms: u32,
    /// 是否处于 TTS 停顿
    paused: bool,
    resume_guard_until: u64,
    flush_guard_until: u64,
    cooldown_until: u64,
    speaking: bool,
    started_ms: u64,
}

impl EchoGate {
    pub fn new(ratio: f32, min_ms: u32, grace_ms: u32) -> Self {
        EchoGate {
            ratio: ratio.clamp(1.05, 4.0),
            min_ms: min_ms.max(80),
            grace_ms,
            echo_peak_db: -90.0,
            noise_db: -60.0,
            settle_frames: 0,
            settled: false,
            strong_echo: false,
            above_ms: 0,
            candidate: false,
            candidate_peak_db: -90.0,
            quiet_ms: 0,
            paused: false,
            resume_guard_until: 0,
            flush_guard_until: 0,
            cooldown_until: 0,
            speaking: false,
            started_ms: 0,
        }
    }

    pub fn configure(&mut self, ratio: f32, min_ms: u32, grace_ms: u32) {
        self.ratio = ratio.clamp(1.05, 4.0);
        self.min_ms = min_ms.max(80);
        self.grace_ms = grace_ms;
    }

    /// 播报开始：清空状态，进入峰值标定。
    ///
    /// `noise_db` 是播报前的环境噪声底（VAD 提供），用来判断回声是否强到
    /// 说明设备没有可用的硬件 AEC。
    pub fn begin(&mut self, now: u64, noise_db: f32) {
        self.speaking = true;
        self.started_ms = now;
        self.noise_db = noise_db;
        self.echo_peak_db = -90.0;
        self.settle_frames = 0;
        self.settled = false;
        self.strong_echo = false;
        self.above_ms = 0;
        self.candidate = false;
        self.candidate_peak_db = -90.0;
        self.quiet_ms = 0;
        self.paused = false;
        self.resume_guard_until = 0;
        self.flush_guard_until = 0;
        self.cooldown_until = 0;
    }

    /// 播放器 flush / pause：AEC 参考信号突变，之后 400ms 不判定。
    pub fn note_flush(&mut self, now: u64) {
        if !self.speaking {
            return;
        }
        self.flush_guard_until = now + FLUSH_GUARD_MS;
        self.above_ms = 0;
        self.candidate = false;
        self.quiet_ms = 0;
        self.paused = false;
        self.resume_guard_until = 0;
    }

    pub fn end(&mut self) {
        self.speaking = false;
        self.above_ms = 0;
        self.candidate = false;
        self.quiet_ms = 0;
        self.paused = false;
    }

    pub fn is_speaking(&self) -> bool {
        self.speaking
    }

    /// 回声峰值（dBFS）。
    pub fn baseline_db(&self) -> f32 {
        self.echo_peak_db
    }

    /// 本设备是否需要保守门限（回声强于环境底 24dB，基本可断定没有硬件 AEC）。
    pub fn echo_is_strong(&self) -> bool {
        self.settled && self.strong_echo
    }

    /// 实际门限（dBFS）。
    pub fn threshold_db(&self) -> f32 {
        let gain_db = if self.echo_is_strong() {
            CONSERVATIVE_GAIN_DB
        } else {
            (20.0 * self.ratio.log10()).max(MIN_GAIN_DB)
        };
        (self.echo_peak_db + gain_db).max(ABS_FLOOR_DB)
    }

    fn effective_min_ms(&self) -> u32 {
        if self.echo_is_strong() {
            self.min_ms.max(CONSERVATIVE_MIN_MS)
        } else {
            self.min_ms
        }
    }

    /// 跟踪回声峰值包络：上升立即跟随，下降很慢；TTS 停顿后重新标定。
    fn track_envelope(&mut self, rms_db: f32, now: u64) {
        if rms_db >= self.echo_peak_db {
            // 回声包络用慢上升（0.5dB/帧）而不是瞬间跟随：
            // 平稳变响的 TTS 能在 ~300ms 内被吸收；真人说话是连续上冲，
            // 两三个音节之内就会拉开 10dB 以上，仍然能触发打断。
            self.echo_peak_db = (self.echo_peak_db + 0.5).min(rms_db);
            self.quiet_ms = 0;
            if self.paused {
                self.paused = false;
                self.resume_guard_until = now + RESUME_GUARD_MS;
            }
            return;
        }
        let drop_db = self.echo_peak_db - rms_db;
        if drop_db >= QUIET_DROP_DB {
            self.quiet_ms = self.quiet_ms.saturating_add(20);
        } else {
            self.quiet_ms = 0;
            if self.paused {
                self.paused = false;
                self.resume_guard_until = now + RESUME_GUARD_MS;
            }
        }
        if self.paused {
            return;
        }
        if self.quiet_ms >= PAUSE_MS {
            // TTS 句间停顿：暂停包络衰减，恢复出声时重新标定
            self.paused = true;
            self.resume_guard_until = now + RESUME_GUARD_MS;
            return;
        }
        // 无停顿时的慢衰减（5 dB/s），只用于环境缓慢变化，不允许回声被“忘掉”
        self.echo_peak_db = (self.echo_peak_db - DECAY_DB_PER_FRAME).max(rms_db - 6.0);
    }

    /// 每 20ms 喂一次输入电平；返回 true 表示“检测到打断”。
    pub fn feed(&mut self, rms_db: f32, now: u64) -> bool {
        self.feed_with_aec(rms_db, now, false)
    }

    pub fn feed_with_aec(&mut self, rms_db: f32, now: u64, aec: bool) -> bool {
        if !self.speaking {
            return false;
        }
        if !self.settled {
            self.settle_frames += 1;
            if rms_db > self.echo_peak_db {
                self.echo_peak_db = rms_db;
            }
            if self.settle_frames * 20 >= SETTLE_MS {
                self.settled = true;
                self.strong_echo = self.echo_peak_db - self.noise_db > STRONG_ECHO_DB;
            }
            return false;
        }

        // flush/冷却窗口里的能量（AEC 失配残留）不能抬包络，否则门限会被顶死
        if now < self.flush_guard_until || now < self.cooldown_until {
            return false;
        }

        // 回声较弱且采集已走 AEC 时允许正常说话，保留强回声保护。
        let clean = aec && !self.echo_is_strong();
        let threshold_before = if clean {
            (self.echo_peak_db + (20.0 * self.ratio.log10()).max(5.0)).max(-50.0)
        } else {
            self.threshold_db()
        };
        if !self.candidate {
            let jump_db = rms_db - self.echo_peak_db;
            // 安静环境里突然出现比环境高 25dB 的声音：这是 TTS 刚开始外放，
            // 不是人声（人声要这么响得贴着麦克风喊）。直接判为强回声，
            // 让上层降级成唤醒词打断，避免“轻起播后第一声重音”自激。
            if !aec && rms_db - self.noise_db >= 25.0 && self.echo_peak_db - self.noise_db < 12.0 {
                self.strong_echo = true;
                self.echo_peak_db = rms_db;
                self.quiet_ms = 0;
                self.paused = false;
                return false;
            }
            if (clean || jump_db >= VOICE_JUMP_DB) && rms_db > threshold_before {
                // 突然高出回声包络 6dB 以上：人声候选。候选期间不抬包络，
                // 否则真人说话会把自己的门限顶上去，永远打不断。
                self.candidate = true;
                self.candidate_peak_db = rms_db;
            } else {
                // 小幅波动/回声跟随：立即抬高包络，再判门限
                self.track_envelope(rms_db, now);
            }
        }

        if now < self.resume_guard_until {
            return false;
        }
        if now.saturating_sub(self.started_ms) < self.grace_ms as u64 {
            return false;
        }

        // 包络跟随之后重新算门限：小幅回声跳变抬高包络后，不应该再用旧门限判成候选
        let threshold = if clean { threshold_before } else { self.threshold_db() };
        if rms_db > threshold {
            if !self.candidate {
                // 走到这里说明候选已在上面建立；这里只兜底（例如包络/门限变化）
                self.candidate = true;
                self.candidate_peak_db = rms_db;
            } else if rms_db > self.candidate_peak_db {
                self.candidate_peak_db = rms_db;
            }
            self.above_ms = self.above_ms.saturating_add(20);
            if self.above_ms >= self.effective_min_ms() {
                self.above_ms = 0;
                self.candidate = false;
                self.quiet_ms = 0;
                self.cooldown_until = now + COOLDOWN_MS;
                return true;
            }
        } else if self.candidate {
            // 回落到门限下：可能是回声脉冲。快速退候选，并把候选峰值并进包络，
            // 避免同一段回声在下一秒反复触发。
            self.above_ms = self.above_ms.saturating_sub(if clean { 10 } else { 40 });
            if self.above_ms == 0 {
                self.candidate = false;
                self.echo_peak_db = self.echo_peak_db.max(self.candidate_peak_db - 2.0);
            }
        }
        false
    }
}

/// 一轮对话的上下文。
#[derive(Clone, Debug, Default)]
pub struct Session {
    pub turns: u32,
    /// (role, content)
    pub history: Vec<(String, String)>,
}

impl Session {
    pub fn push(&mut self, role: &str, content: &str) {
        self.history.push((role.to_string(), content.to_string()));
        // 只保留最近 12 轮，控制 token
        while self.history.len() > 24 {
            self.history.remove(0);
        }
    }

    pub fn reset(&mut self) {
        self.turns = 0;
        self.history.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn settle(g: &mut EchoGate, db: f32, start_ms: u64) {
        for i in 0..(SETTLE_MS / 20) {
            g.feed(db, start_ms + (i as u64) * 20);
        }
    }

    #[test]
    fn echo_gate_ignores_quiet_start_then_loud_echo() {
        // 平板实机场景：起播第一句很轻（-55dB），第二句正常音量（-25dB）。
        // v1 用前 300ms 当基线 → 门限 -51dB，第二句直接自激；
        // v2 的峰值包络在第二句起音那一帧就跟到 -25dB，门限同步抬高。
        let mut g = EchoGate::new(1.55, 200, 350);
        g.begin(0, -60.0);
        settle(&mut g, -55.0, 0);
        let mut hit = false;
        let mut t = SETTLE_MS as u64;
        for _ in 0..150 {
            hit |= g.feed(-25.0, t);
            t += 20;
        }
        assert!(
            !hit,
            "轻起播后的正常回声不应被当成打断，peak={}",
            g.baseline_db()
        );
    }

    #[test]
    fn echo_gate_ignores_tts_syllable_pauses() {
        let mut g = EchoGate::new(1.55, 200, 350);
        g.begin(0, -60.0);
        settle(&mut g, -24.0, 0);
        // 句间停顿 400ms
        let mut t = SETTLE_MS as u64;
        for _ in 0..20 {
            assert!(!g.feed(-60.0, t));
            t += 20;
        }
        // 下一句继续按 -24dB 播报：停顿恢复后 250ms 内不判定
        let mut hit = false;
        for _ in 0..80 {
            hit |= g.feed(-24.0, t);
            t += 20;
        }
        assert!(!hit, "TTS 停顿后继续播报不应自激打断");
    }

    #[test]
    fn echo_gate_triggers_on_two_step_voice_rise() {
        // 真人开口常有两段上冲：-50 → -43 → -36。第二段必须能拉开差距
        let mut g = EchoGate::new(1.55, 200, 350);
        g.begin(0, -60.0);
        settle(&mut g, -50.0, 0);
        let mut t = SETTLE_MS as u64;
        for _ in 0..5 {
            g.feed(-43.0, t);
            t += 20;
        }
        let mut hit = false;
        for _ in 0..25 {
            hit |= g.feed(-36.0, t);
            t += 20;
        }
        assert!(hit, "两段式人声上冲应触发打断，peak={} thr={}", g.baseline_db(), g.threshold_db());
    }

    #[test]
    fn echo_gate_follows_slowly_rising_tts_volume() {
        // TTS 一句比一句响：每次只涨 7dB（低于 VOICE_JUMP_DB），应该被包络跟随吸收
        let mut g = EchoGate::new(1.55, 200, 350);
        g.begin(0, -60.0);
        settle(&mut g, -40.0, 0);
        let mut hit = false;
        let mut t = SETTLE_MS as u64;
        for db in [-33.0f32, -26.0, -20.0, -14.0] {
            for _ in 0..25 {
                hit |= g.feed(db, t);
                t += 20;
            }
        }
        assert!(!hit, "缓慢变响的 TTS 不应被当成打断，peak={}", g.baseline_db());
    }

    #[test]
    fn echo_gate_triggers_on_louder_voice() {
        let mut g = EchoGate::new(1.55, 200, 350);
        g.begin(0, -60.0);
        settle(&mut g, -40.0, 0);
        let mut hit = false;
        let mut t = SETTLE_MS as u64;
        for _ in 0..30 {
            hit |= g.feed(-16.0, t);
            t += 20;
        }
        assert!(
            hit,
            "比回声高 24dB 的人声应触发打断，thr={}",
            g.threshold_db()
        );
    }

    #[test]
    fn echo_gate_works_with_low_aec_residual() {
        let mut g = EchoGate::new(1.55, 200, 350);
        g.begin(0, -60.0);
        let mut t = 0u64;
        for i in 0..60 {
            assert!(!g.feed(if i % 5 == 0 { -45.0 } else { -58.0 }, t));
            t += 20;
        }
        // 真人近距离说话（-24 dBFS 持续 400ms）必须能打断
        let mut hit = false;
        for _ in 0..22 {
            hit |= g.feed(-24.0, t);
            t += 20;
        }
        assert!(hit, "开启 AEC 后真人说话应正常触发打断");
    }

    #[test]
    fn echo_gate_does_not_trigger_during_flush_guard() {
        let mut g = EchoGate::new(1.55, 200, 350);
        g.begin(0, -60.0);
        settle(&mut g, -25.0, 0);
        // 播放器 pause/flush：AEC 失配，残留冲到 -5dB
        let flush_at = SETTLE_MS as u64 + 500;
        g.note_flush(flush_at);
        let mut hit = false;
        for i in 0..20 {
            hit |= g.feed(-5.0, flush_at + i * 20);
        }
        assert!(!hit, "flush 后的 AEC 失配不应触发打断");
        // 之后真人说话仍然要能打断（强回声设备确认时长 450ms）
        let mut t = flush_at + 400;
        for _ in 0..26 {
            hit |= g.feed(-10.0, t);
            t += 20;
        }
        assert!(hit, "屏蔽窗口结束后真人说话应正常触发");
    }

    #[test]
    fn strong_echo_marks_no_aec_device() {
        let mut g = EchoGate::new(1.55, 200, 350);
        g.begin(0, -55.0);
        settle(&mut g, -22.0, 0);
        assert!(g.echo_is_strong(), "回声比环境底高 33dB，应判定为无 AEC");
        assert!(g.threshold_db() >= -22.0 + CONSERVATIVE_GAIN_DB - 0.01);
    }

    #[test]
    fn echo_gate_respects_grace() {
        let mut g = EchoGate::new(1.2, 100, 500);
        g.begin(0, -60.0);
        // 仍在 grace 内，即便很响也不触发
        let mut hit = false;
        for i in 0..20 {
            hit |= g.feed(-5.0, i * 20);
        }
        assert!(!hit);
    }

    #[test]
    fn barge_mode_parse() {
        assert_eq!(BargeMode::parse("any"), BargeMode::Any);
        assert_eq!(BargeMode::parse("auto"), BargeMode::Any);
        assert_eq!(BargeMode::parse("off"), BargeMode::Off);
        assert_eq!(BargeMode::parse("whatever"), BargeMode::Keyword);
    }

    #[test]
    fn session_trims_history() {
        let mut s = Session::default();
        for i in 0..40 {
            s.push("user", &i.to_string());
        }
        assert!(s.history.len() <= 24);
    }
}
