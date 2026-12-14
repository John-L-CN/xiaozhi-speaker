//! 对话状态机 + 打断仲裁 + 回声门。
//!
//! 关键设计（对应“无降噪麦克风会被自己打断”的痛点）：
//! 播报期间不依赖硬件 AEC，而是用**实测回声基线**做自适应门限——
//! 起播后先测若干帧的输入电平作为基线，之后输入必须超过
//! `基线 * barge_ratio` 且持续 `barge_min_ms` 才认为有人声打断。
//! 硬件 AEC 可用时基线会自然很低，门限自动收紧；没有 AEC 时基线高，
//! 门限自动放宽，不会自激。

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
            "any" => BargeMode::Any,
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

/// 播报期间的自适应回声门。
#[derive(Clone, Debug)]
pub struct EchoGate {
    pub ratio: f32,
    pub min_ms: u32,
    pub grace_ms: u32,
    /// 回声基线（dBFS），起播后快速收敛
    baseline_db: f32,
    /// 连续超阈值的时长
    above_ms: u32,
    /// 已标定的帧数（前 ~300ms 用于基线收敛）
    settled_frames: u32,
    speaking: bool,
    started_ms: u64,
}

const ABS_FLOOR_DB: f32 = -44.0;

impl EchoGate {
    pub fn new(ratio: f32, min_ms: u32, grace_ms: u32) -> Self {
        EchoGate {
            ratio: ratio.clamp(1.05, 4.0),
            min_ms: min_ms.max(80),
            grace_ms,
            baseline_db: -60.0,
            above_ms: 0,
            settled_frames: 0,
            speaking: false,
            started_ms: 0,
        }
    }

    pub fn configure(&mut self, ratio: f32, min_ms: u32, grace_ms: u32) {
        self.ratio = ratio.clamp(1.05, 4.0);
        self.min_ms = min_ms.max(80);
        self.grace_ms = grace_ms;
    }

    /// 播报开始：清空状态，进入基线标定。
    pub fn begin(&mut self, now: u64) {
        self.speaking = true;
        self.started_ms = now;
        self.above_ms = 0;
        self.settled_frames = 0;
        self.baseline_db = -60.0;
    }

    pub fn end(&mut self) {
        self.speaking = false;
        self.above_ms = 0;
    }

    pub fn is_speaking(&self) -> bool {
        self.speaking
    }

    pub fn baseline_db(&self) -> f32 {
        self.baseline_db
    }

    /// 阈值（dBFS）
    pub fn threshold_db(&self) -> f32 {
        let gain_db = 20.0 * self.ratio.log10();
        (self.baseline_db + gain_db).max(ABS_FLOOR_DB)
    }

    /// 每 20ms 喂一次输入电平；返回 true 表示“检测到打断”。
    /// `now` 为毫秒时间戳。
    pub fn feed(&mut self, rms_db: f32, now: u64) -> bool {
        if !self.speaking {
            return false;
        }
        // 前 15 帧（约 300ms 真实出声期）只用于标定峰值回声基线，不判定
        if self.settled_frames < 15 {
            self.settled_frames += 1;
            if self.baseline_db <= -59.0 {
                self.baseline_db = rms_db;
            } else {
                // 取较大值：回声只会把电平抬高，词间停顿不该压低基线
                self.baseline_db = self.baseline_db.max(rms_db);
            }
            return false;
        }
        // 基线慢降快升：TTS 词间停顿 200-400ms 时基线缓慢回落，恢复播报时能快速跟回，防止停顿后自激打断
        if rms_db < self.baseline_db {
            self.baseline_db += 0.015 * (rms_db - self.baseline_db);
        } else {
            self.baseline_db += 0.04 * (rms_db - self.baseline_db);
        }

        if now.saturating_sub(self.started_ms) < self.grace_ms as u64 {
            return false;
        }
        if rms_db > self.threshold_db() {
            self.above_ms += 20;
            if self.above_ms >= self.min_ms {
                self.above_ms = 0;
                return true;
            }
        } else {
            self.above_ms = self.above_ms.saturating_sub(20);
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

    #[test]
    fn echo_gate_ignores_steady_echo() {
        let mut g = EchoGate::new(1.85, 320, 500);
        g.begin(0);
        // 起播：稳定回声 -22 dBFS
        for i in 0..60 {
            g.feed(-22.0, i * 20);
        }
        // 之后即便回声有 ±3dB 抖动也不该触发
        let mut hit = false;
        for i in 60..200 {
            let db = -22.0 + ((i % 3) as f32 - 1.0) * 3.0;
            hit |= g.feed(db, i * 20);
        }
        assert!(!hit, "稳定回声不应触发打断，基线={}", g.baseline_db());
    }

    #[test]
    fn echo_gate_triggers_on_louder_voice() {
        let mut g = EchoGate::new(1.85, 320, 500);
        g.begin(0);
        for i in 0..40 {
            g.feed(-30.0, i * 20);
        }
        let mut hit = false;
        let mut t = 40u64;
        for _ in 0..30 {
            hit |= g.feed(-16.0, t * 20);
            t += 1;
        }
        assert!(hit, "比回声高 14dB 的人声应触发打断");
    }

    #[test]
    fn echo_gate_ignores_tts_syllable_pauses() {
        let mut g = EchoGate::new(1.85, 320, 500);
        g.begin(0);
        // 前 400ms 播报回声 -24 dBFS
        for i in 0..20 {
            assert!(!g.feed(-24.0, i * 20));
        }
        // 句间停顿 400ms（-60 dBFS）
        for i in 20..40 {
            assert!(!g.feed(-60.0, i * 20));
        }
        // 下一句继续按 -24 dBFS 播报，不应该把自己当成打断
        let mut hit = false;
        for i in 40..80 {
            hit |= g.feed(-24.0, i * 20);
        }
        assert!(!hit, "TTS 停顿后继续播报不应自激打断，基线={}", g.baseline_db());
    }

    #[test]
    fn echo_gate_works_with_low_aec_residual() {
        let mut g = EchoGate::new(1.85, 320, 500);
        g.begin(0);
        // 硬件 AEC 开启时回声残留很低（-58 dBFS），偶发抖动到 -45 dBFS 也不该触发
        for i in 0..60 {
            assert!(!g.feed(if i % 5 == 0 { -45.0 } else { -58.0 }, i * 20));
        }
        // 真人近距离说话（-24 dBFS 持续 400ms）必须能打断
        let mut hit = false;
        for i in 60..85 {
            hit |= g.feed(-24.0, i * 20);
        }
        assert!(hit, "开启 AEC 后真人说话应正常触发打断");
    }

    #[test]
    fn echo_gate_triggers_on_normal_speech_with_aec() {
        let mut g = EchoGate::new(1.55, 200, 350);
        g.begin(0);
        // 实机开 HAL AEC 时回声残留在 -57 dB 左右，偶发抖动到 -47 dB 不该误触发
        for i in 0..40 {
            let db = if i % 6 == 0 { -47.0 } else { -57.0 };
            assert!(!g.feed(db, i * 20));
        }
        // 正常音量的说话声（-35 dB，约 +22 dB 高于基线且高于 -44 dB 门限）持续 240 ms 必须触发
        let mut hit = false;
        for i in 40..52 {
            hit |= g.feed(-35.0, i * 20);
        }
        assert!(hit, "AEC 下正常语音 -35 dB 应轻松触发打断，当前 thr={}", g.threshold_db());
    }

    #[test]
    fn echo_gate_respects_grace() {
        let mut g = EchoGate::new(1.2, 100, 500);
        g.begin(0);
        for i in 0..10 {
            g.feed(-40.0, i * 20);
        }
        // 仍在 grace 内，即便很响也不触发
        let mut hit = false;
        for i in 10..20 {
            hit |= g.feed(-5.0, i * 20);
        }
        assert!(!hit);
    }

    #[test]
    fn barge_mode_parse() {
        assert_eq!(BargeMode::parse("any"), BargeMode::Any);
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
