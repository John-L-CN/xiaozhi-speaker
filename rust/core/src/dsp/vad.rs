//! 基于帧能量的自适应 VAD（语音活动检测）。
//!
//! 算法（每 20 ms 一帧、320 采样）：
//! 1. `rms = sqrt(mean(x²))`，转 dBFS：`20*log10(rms + 1e-9)`（加 1e-9 防 `log(0) = -inf`）。
//! 2. 噪声底 `noise_db` 自适应：**只在非语音帧**按 `noise_adapt` 做一阶跟随
//!    `noise_db += α·(rms_db - noise_db)`；语音帧冻结，否则会被自己的能量抬高门限。
//! 3. 判定门限 `thr = max(noise_db + 10*log10(speech_ratio), abs_floor_db)`。
//!    功率比 `speech_ratio` 换算成 dB 就是 `10*log10(ratio)`（2.2 → +3.4 dB），
//!    再用 `abs_floor_db`（-62 dBFS）兜住「绝对安静环境里噪声底被估成 -120」的极端情况。
//! 4. 迟滞：连续 `min_speech_ms` 超过门限才算开口（滤掉敲桌子、关门这类短脉冲）；
//!    开口后若出现静音，`hangover_ms` 内仍保持 `is_speech = true`，避免把一个词
//!    中间的停顿切成两段（唤醒词「糖包糖包」中间就有停顿）。
//!
//! 调参含义：`noise_adapt` 越大噪声底跟得越快（但更容易把轻声词当噪声吃掉）；
//! `hangover_ms` 越大越不容易切断词，但状态机收到「说完」会更晚。

/// VAD 参数。默认值即契约值（16 kHz / 20 ms / α=0.05 / 比值 2.2 / 120 ms / 500 ms / -62 dBFS）。
#[derive(Clone, Copy, Debug)]
pub struct VadConfig {
    /// 采样率（麦克风固定 16000）。
    pub sample_rate: u32,
    /// 帧长毫秒（20 ms = 320 采样）。
    pub frame_ms: u32,
    /// 噪声底自适应系数（0..1，越大跟随越快）。
    pub noise_adapt: f32,
    /// 语音判定功率比：`rms_db > noise_db + 10*log10(ratio)`。
    pub speech_ratio: f32,
    /// 连续超过门限多少毫秒才算开口。
    pub min_speech_ms: u32,
    /// 静音多少毫秒才算说完（收尾迟滞）。
    pub hangover_ms: u32,
    /// 绝对噪声门限 dBFS（再安静也不会低于它判语音）。
    pub abs_floor_db: f32,
}

impl Default for VadConfig {
    fn default() -> Self {
        VadConfig {
            sample_rate: 16000,
            frame_ms: 20,
            noise_adapt: 0.05,
            speech_ratio: 2.4,
            min_speech_ms: 120,
            hangover_ms: 500,
            abs_floor_db: -56.0,
        }
    }
}

/// 单帧 VAD 结果。
#[derive(Clone, Copy, Debug)]
pub struct VadFrame {
    /// 本帧 RMS 转 dBFS。
    pub rms_db: f32,
    /// 当前噪声底 dBFS（本帧更新后）。
    pub noise_db: f32,
    /// 本帧最终判定（已含 `min_speech_ms` 起判迟滞与 hangover 收尾）。
    pub is_speech: bool,
    /// 连续语音累计毫秒（遇到静音帧清零）。
    pub speech_ms: u32,
    /// 连续静音累计毫秒（遇到语音帧清零）。
    pub silent_ms: u32,
}

/// 自适应能量 VAD。
pub struct Vad {
    cfg: VadConfig,
    /// 当前噪声底 dBFS
    noise_db: f32,
    /// 是否已用第一帧初始化噪声底
    primed: bool,
    /// 是否处于「语音中」（含 hangover）
    in_speech: bool,
    speech_ms: u32,
    silent_ms: u32,
    /// 剩余 hangover 毫秒
    hangover_left_ms: u32,
    /// 最近一帧是否「过门限」（不含迟滞），extract_template 用它剔除 hangover 尾巴
    last_over_threshold: bool,
}

impl Vad {
    /// 新建一个 VAD；噪声底在第一次 `push` 时用该帧能量初始化。
    pub fn new(cfg: VadConfig) -> Self {
        Vad {
            noise_db: -120.0,
            primed: false,
            in_speech: false,
            speech_ms: 0,
            silent_ms: 0,
            hangover_left_ms: 0,
            last_over_threshold: false,
            cfg,
        }
    }

    /// 喂一帧（契约：320 采样 = 20 ms；传更长的帧也按实际毫秒累加）。
    ///
    /// 返回本帧的判定结果。空帧直接返回当前状态（不推进任何计时）。
    pub fn push(&mut self, frame: &[f32]) -> VadFrame {
        if frame.is_empty() {
            return self.snapshot(self.noise_db);
        }

        let sr = self.cfg.sample_rate.max(1) as u64;
        // 真实毫秒：由样本数换算，而不是硬编码 cfg.frame_ms，保证非 320 帧也正确累加。
        let ms = (((frame.len() as u64) * 1000) / sr).max(1) as u32;

        let mut acc = 0.0f64;
        for &x in frame {
            acc += (x as f64) * (x as f64);
        }
        let rms = (acc / frame.len() as f64).sqrt() as f32;
        let rms_db = 20.0 * (rms + 1e-9).log10();

        // 数字静音仍推进断句计时，但不能初始化或拉低环境噪声基准。
        let valid = rms_db > -90.0;
        if valid && !self.primed {
            // 启动初值取「首帧能量」与「绝对门限」中更小的那个：
            // 上电第一帧就有人说话时（例如刚开机就喊唤醒词），噪声底不会被
            // 说话声本身抬高，从而漏判整句话；代价是环境本来就很吵时头几秒会偏敏感。
            let init = rms_db.min(self.cfg.abs_floor_db);
            self.noise_db = init.clamp(-120.0, 0.0);
            self.primed = true;
        }

        let thr = self.threshold_db();
        let over = valid && rms_db > thr;
        self.last_over_threshold = over;

        if over {
            self.speech_ms = self.speech_ms.saturating_add(ms);
            self.silent_ms = 0;
            if self.in_speech {
                // 语音继续，刷新 hangover
                self.hangover_left_ms = self.cfg.hangover_ms;
            } else if self.speech_ms >= self.cfg.min_speech_ms {
                // 起判迟滞满足，正式开口
                self.in_speech = true;
                self.hangover_left_ms = self.cfg.hangover_ms;
            }
            // 语音帧冻结噪声底
        } else {
            self.speech_ms = 0;
            self.silent_ms = self.silent_ms.saturating_add(ms);
            if self.in_speech {
                self.hangover_left_ms = self.hangover_left_ms.saturating_sub(ms);
                if self.hangover_left_ms == 0 {
                    self.in_speech = false;
                }
            }
            if valid && !self.in_speech {
                // 仅静音时跟随噪声底（一阶低通，dB 域）
                let target = rms_db.clamp(-120.0, 0.0);
                let a = self.cfg.noise_adapt.clamp(0.0, 1.0);
                self.noise_db += a * (target - self.noise_db);
                self.noise_db = self.noise_db.clamp(-120.0, 0.0);
            }
        }

        self.snapshot(rms_db)
    }

    /// 当前噪声底 dBFS。
    pub fn noise_db(&self) -> f32 {
        self.noise_db
    }

    /// 当前门限 dBFS（= max(噪声底 + 10log10(ratio), 绝对门限)）。
    pub fn threshold_db(&self) -> f32 {
        let ratio = if self.cfg.speech_ratio > 0.0 { self.cfg.speech_ratio } else { 1.0 };
        let rel = self.noise_db + 10.0 * ratio.log10();
        rel.max(self.cfg.abs_floor_db)
    }

    /// 当前是否处于语音段（含 hangover）。
    pub fn is_speech(&self) -> bool {
        self.in_speech
    }

    /// 最近一帧是否真的过门限（剔除 hangover 尾巴用）。
    pub fn last_over_threshold(&self) -> bool {
        self.last_over_threshold
    }

    /// 清零全部状态（换会话 / 重新授权麦克风时调用）。
    pub fn reset(&mut self) {
        self.noise_db = -120.0;
        self.primed = false;
        self.clear_speech();
    }

    /// 只清语音激活/迟滞状态，保留已标定的噪声底（用于从播报进入追问或开始新一轮聆听）。
    pub fn clear_speech(&mut self) {
        self.in_speech = false;
        self.speech_ms = 0;
        self.silent_ms = 0;
        self.hangover_left_ms = 0;
        self.last_over_threshold = false;
    }

    fn snapshot(&self, rms_db: f32) -> VadFrame {
        VadFrame {
            rms_db,
            noise_db: self.noise_db,
            is_speech: self.in_speech,
            speech_ms: self.speech_ms,
            silent_ms: self.silent_ms,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sine(freq: f32, amp: f32, sr: f32, n: usize) -> Vec<f32> {
        (0..n)
            .map(|i| amp * (2.0 * std::f32::consts::PI * freq * i as f32 / sr).sin())
            .collect()
    }

    fn frames(x: &[f32], flen: usize) -> Vec<&[f32]> {
        x.chunks_exact(flen).collect()
    }

    #[test]
    fn padding_preserves_noise_and_ends_speech() {
        let mut v = Vad::new(VadConfig::default());
        v.push(&[0.0; 320]);
        assert!(!v.primed);
        v.push(&[0.0003; 320]);
        let floor = v.noise_db();
        for _ in 0..20 {
            v.push(&[0.1; 320]);
        }
        assert!(v.is_speech());
        for _ in 0..100 {
            v.push(&[0.0; 320]);
        }
        assert!(!v.is_speech());
        assert_eq!(floor, v.noise_db());
    }

    #[test]
    fn silence_never_speech() {
        let mut v = Vad::new(VadConfig::default());
        // 2 秒纯静音（全 0）
        let zeros = vec![0.0f32; 320 * 100];
        let mut any = false;
        for f in frames(&zeros, 320) {
            let r = v.push(f);
            any |= r.is_speech;
            assert!(r.rms_db <= -60.0, "静音帧 rms_db={} 异常", r.rms_db);
        }
        assert!(!any, "2 秒静音不应判出语音");
        assert_eq!(v.noise_db(), v.noise_db().clamp(-120.0, 0.0));
    }

    #[test]
    fn speech_detected_then_hangover_expires() {
        let mut v = Vad::new(VadConfig::default());
        // -20 dBFS = rms 0.1
        let sp = sine(300.0, 0.1414, 16000.0, 320 * 50); // 1 s
        let mut first_speech_frame = None;
        let mut last_in_speech = None;
        for (i, f) in frames(&sp, 320).into_iter().enumerate() {
            let r = v.push(f);
            last_in_speech = Some(r);
            if r.is_speech && first_speech_frame.is_none() {
                first_speech_frame = Some(i);
            }
        }
        let first = first_speech_frame.expect("1 秒 -20dBFS 正弦必须被判定为语音");
        // 起判迟滞：120 ms / 20 ms = 6 帧，第 6 帧（下标 5）累计满 120 ms 才算开口
        assert!((5..=7).contains(&first), "起判帧 {} 不在 5~7", first);
        // 语音段内 speech_ms 按真实毫秒累加：50 帧 × 20 ms = 1000 ms
        assert_eq!(last_in_speech.map(|r| r.speech_ms), Some(1000));

        // 语音段内 speech_ms 应按真实毫秒累加
        let r = v.push(&vec![0.0f32; 320]);
        assert!(r.speech_ms == 0, "静音帧后 speech_ms 应清零，实测 {}", r.speech_ms);

        // 之后持续静音：hangover 500 ms 内保持 true，之后转 false
        let mut hangover_true = 0;
        let mut final_false_at = None;
        for i in 0..40 {
            let r = v.push(&vec![0.0f32; 320]);
            if r.is_speech {
                hangover_true += 1;
            } else if final_false_at.is_none() {
                final_false_at = Some(i);
            }
        }
        assert!(
            (23..=25).contains(&hangover_true),
            "hangover 期内 is_speech 帧数 {} 应约 25（500ms/20ms）",
            hangover_true
        );
        assert!(final_false_at.is_some(), "hangover 必须归零");
        assert!(!v.is_speech(), "hangover 结束后 is_speech 必须为 false");
    }

    #[test]
    fn noise_floor_adapts_to_quiet_room_noise() {
        // -70 dBFS 稳态噪声（低于 abs_floor_db=-62）：噪声底必须慢慢跟上去，
        // 而且全程不应开口。
        let mut v = Vad::new(VadConfig::default());
        let mut r = 12345u32;
        let mut last = v.push(&vec![0.0f32; 320]);
        let mut any_speech = false;
        for _ in 0..400 {
            let mut f = Vec::with_capacity(320);
            for _ in 0..320 {
                r = r.wrapping_mul(1664525).wrapping_add(1013904223);
                let n = ((r >> 8) as f32 / (1u32 << 24) as f32) * 2.0 - 1.0;
                f.push(n * 0.00055); // 均匀分布 rms ≈ 0.00055/√3 ≈ 3.2e-4 → 约 -70 dBFS
            }
            last = v.push(&f);
            any_speech |= last.is_speech;
        }
        assert!(
            (last.noise_db - last.rms_db).abs() < 2.0,
            "噪声底 {:.1} 应跟随实测 {:.1} dB",
            last.noise_db,
            last.rms_db
        );
        assert!(!any_speech, "-70 dBFS 稳态噪声不应判成语音");
    }

    #[test]
    fn short_burst_filtered_by_min_speech() {
        let mut v = Vad::new(VadConfig::default());
        v.push(&vec![0.0f32; 320]);
        // 只持续 60 ms（3 帧）的脉冲，不够 min_speech_ms=120
        let burst = sine(1000.0, 0.5, 16000.0, 320 * 3);
        let mut any = false;
        for f in frames(&burst, 320) {
            any |= v.push(f).is_speech;
        }
        assert!(!any, "60ms 短脉冲不应算开口");
    }

    #[test]
    fn reset_clears_state() {
        let mut v = Vad::new(VadConfig::default());
        let sp = sine(300.0, 0.5, 16000.0, 320 * 20);
        for f in frames(&sp, 320) {
            v.push(f);
        }
        assert!(v.is_speech());
        v.reset();
        assert!(!v.is_speech());
        assert_eq!(v.noise_db(), -120.0);
    }

    #[test]
    fn clear_speech_keeps_noise_floor() {
        let mut v = Vad::new(VadConfig::default());
        v.push(&vec![0.0005f32; 320]);
        let noise_before = v.noise_db();
        let sp = sine(300.0, 0.5, 16000.0, 320 * 20);
        for f in frames(&sp, 320) {
            v.push(f);
        }
        assert!(v.is_speech());
        v.clear_speech();
        assert!(!v.is_speech());
        assert_eq!(v.noise_db(), noise_before);
    }
}
