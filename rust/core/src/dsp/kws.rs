//! 唤醒词检测（KWS）：MFCC 环形缓冲 + DTW 模板匹配。
//!
//! 数据流：麦克风 PCM →（内部）每 10 ms 出一帧 MFCC 原始倒谱 → 进定长环形缓冲
//! → 每个模板取末尾固定窗口（= 模板帧数，夹到 `[min_frames, max_frames]`）
//! → 窗口内做 CMVN → 与模板跑 DTW → 距离映射成 0..1 分 → 过阈值且过冷却则报 Hit。
//!
//! 为什么窗口内 CMVN：直播流拿不到「整句话」的统计量，用与模板等长的末尾窗口
//! 现算 CMVN，等价于「假设这 N 帧就是一句话」，这样模板与实时特征处在同一个
//! 归一化坐标系里（模板也是自己的整段 CMVN）。
//!
//! CPU 预算：不滑窗扫所有长度，每个模板一个固定窗口长度，每 10 ms 只做
//! `模板数 × 一次 DTW`。130 帧 + band=16 的 DTW 约 4k 格点，单核占用很低。

use std::collections::VecDeque;

use super::dtw::{cmvn, dtw_distance};
use super::mfcc::{Mfcc, MfccConfig};
use super::vad::{Vad, VadConfig};

/// 距离 → 分数的尺度常数。
///
/// 13 维 CMVN 之后各维方差≈1，两条**无关**序列的逐帧欧氏距离平均约 `sqrt(2*13) ≈ 5.1`，
/// 所以把 5.0 当「完全不相关」的基准：`score(0)=1`、`score(5)≈0.5`，
/// 阈值 0.62 大致对应「平均逐帧误差 < 4.0」。
pub const SCORE_SCALE: f32 = 5.0;

/// 把 DTW 距离映射成 0..1 的相似度（越大越像）。
///
/// 采用平滑的平方有理形式 `1 / (1 + (d/SCORE_SCALE)²)`：
/// - `d = 0` → 1.0；`d = SCORE_SCALE` → 0.5；`d → ∞` → 0；
/// - 比线性 `1/(1+d)` 更陡，同一句重复录制（d≈1.5~2.5）能到 0.8~0.9，
///   而随机语音（d≈4~6）落到 0.4~0.6，阈值 0.62 正好切在中间；
/// - 非有限距离（`f32::MAX` / NaN）返回 0，避免 UI 上出现 NaN 百分比。
pub fn score_from_distance(dist: f32) -> f32 {
    if !dist.is_finite() {
        return 0.0;
    }
    let d = dist.max(0.0);
    let x = d / SCORE_SCALE;
    1.0 / (1.0 + x * x)
}

/// 唤醒词模板：一整套已 CMVN 的 MFCC 帧序列。
#[derive(Clone, Debug)]
pub struct Template {
    /// 唤醒词名称（命中时报给上层）
    pub name: String,
    /// MFCC 序列（已做整段 CMVN）
    pub frames: Vec<Vec<f32>>,
}

/// KWS 参数。默认值即契约值。
#[derive(Clone, Copy, Debug)]
pub struct KwsConfig {
    /// 采样率（16000）
    pub sample_rate: u32,
    /// 最短唤醒词帧数（25 帧 = 250 ms）
    pub min_frames: usize,
    /// 最长唤醒词帧数（130 帧 = 1.3 s）
    pub max_frames: usize,
    /// 命中阈值（0..1，越大越像）
    pub threshold: f32,
    /// 命中后冷却毫秒（防止一句话连续触发）
    pub cooldown_ms: u32,
}

impl Default for KwsConfig {
    fn default() -> Self {
        KwsConfig {
            sample_rate: 16000,
            min_frames: 25,
            max_frames: 130,
            threshold: 0.62,
            cooldown_ms: 1200,
        }
    }
}

/// 一次命中。
#[derive(Clone, Debug)]
pub struct Hit {
    /// 命中模板名
    pub name: String,
    /// 相似度 0..1
    pub score: f32,
}

/// 环形缓冲里的一帧：倒谱 + 该帧 RMS（dBFS）。
///
/// 存 RMS 是为了在打分前挡掉「整窗静音」——静音帧 CMVN 之后是零向量，
/// 与任何模板的 DTW 距离都等于模板自身的模长（约 3.6），会得到 0.66 的假高分。
#[derive(Clone, Debug)]
struct RingFrame {
    ceps: Vec<f32>,
    rms_db: f32,
}

/// 兜底静音门限（窗口内峰值 RMS 低于它就不打分，约 -60 dBFS，与 VAD 的绝对门限同量级）。
const SILENCE_PEAK_DB: f32 = -60.0;

/// 唤醒词检测器。
pub struct Kws {
    cfg: KwsConfig,
    mfcc: Mfcc,
    /// 最近 `ring_cap` 帧的**原始**（未 CMVN）MFCC
    ring: VecDeque<RingFrame>,
    ring_cap: usize,
    /// 攒够一帧 frame_len 才出特征
    pending: Vec<f32>,
    templates: Vec<Template>,
    /// 与 templates 一一对应的比对窗口长度（帧）
    windows: Vec<usize>,
    /// 内部帧时钟（毫秒），用于冷却
    now_ms: u64,
    last_hit_ms: u64,
    fired: bool,
    /// 最近一次打分的最高分（调试 / UI 显示用）
    last_score: f32,
    /// 每帧推进的毫秒数（hop 换算）
    hop_ms: u32,
}

impl Kws {
    /// 新建检测器（环形缓冲上限 = `max_frames`）。
    pub fn new(cfg: KwsConfig) -> Self {
        let mfcc_cfg = mfcc_cfg_for(&cfg);
        let hop_ms = ((mfcc_cfg.hop as u64 * 1000) / mfcc_cfg.sample_rate.max(1) as u64).max(1) as u32;
        let ring_cap = cfg.max_frames.max(1);
        Kws {
            cfg,
            mfcc: Mfcc::new(mfcc_cfg),
            ring: VecDeque::with_capacity(ring_cap + 1),
            ring_cap,
            pending: Vec::with_capacity(mfcc_cfg.frame_len * 2),
            templates: Vec::new(),
            windows: Vec::new(),
            now_ms: 0,
            last_hit_ms: 0,
            fired: false,
            last_score: 0.0,
            hop_ms,
        }
    }

    /// 装载模板（覆盖旧的）。窗口长度夹到 `[min_frames, max_frames]`。
    pub fn set_templates(&mut self, t: Vec<Template>) {
        self.windows = t
            .iter()
            .map(|x| x.frames.len().clamp(self.cfg.min_frames.max(1), self.cfg.max_frames.max(1)))
            .collect();
        self.templates = t;
    }

    /// 当前模板表。
    pub fn templates(&self) -> &[Template] {
        &self.templates
    }

    /// 增量喂入一帧（契约：160 采样 = 10 ms；任意长度都接受）。
    ///
    /// 每攒满 `frame_len` 就产出一帧 MFCC 并打分一次；返回本次调用中的首个命中。
    pub fn push(&mut self, frame: &[f32]) -> Option<Hit> {
        if frame.is_empty() {
            return None;
        }
        self.pending.extend_from_slice(frame);

        let flen = self.mfcc.cfg().frame_len;
        let hop = self.mfcc.cfg().hop.max(1);
        let mut out = None;

        while self.pending.len() >= flen {
            let window = &self.pending[..flen];
            let feats = self.mfcc.compute_frame(window);
            let rms = self.mfcc.frame_rms(window);
            let rms_db = 20.0 * (rms + 1e-9).log10();
            self.pending.drain(..hop);

            if self.ring.len() >= self.ring_cap {
                self.ring.pop_front();
            }
            self.ring.push_back(RingFrame { ceps: feats, rms_db });
            self.now_ms = self.now_ms.saturating_add(self.hop_ms as u64);

            if out.is_none() {
                out = self.evaluate();
            }
        }
        out
    }

    /// 清空缓冲与冷却状态（模板保留）。
    pub fn reset(&mut self) {
        self.ring.clear();
        self.pending.clear();
        self.now_ms = 0;
        self.last_hit_ms = 0;
        self.fired = false;
        self.last_score = 0.0;
    }

    /// 最近一次打分得到的最高相似度（0..1），供 UI 显示「像不像」。
    pub fn last_score(&self) -> f32 {
        self.last_score
    }

    /// 环形缓冲当前帧数（调试用）。
    pub fn buffered_frames(&self) -> usize {
        self.ring.len()
    }

    /// 对当前缓冲打分并判定是否命中。
    fn evaluate(&mut self) -> Option<Hit> {
        if self.templates.is_empty() || self.ring.is_empty() {
            return None;
        }

        // 去重后的窗口长度集合，每个长度只算一次窗口 CMVN
        let mut caches: Vec<(usize, Vec<Vec<f32>>)> = Vec::new();
        for &w in &self.windows {
            if w == 0 || self.ring.len() < w {
                continue;
            }
            if !caches.iter().any(|(cw, _)| *cw == w) {
                if let Some(win) = self.window_cmvn(w) {
                    caches.push((w, win));
                }
            }
        }

        let mut best_score = 0.0f32;
        let mut best_idx: Option<usize> = None;
        for (i, tpl) in self.templates.iter().enumerate() {
            let w = self.windows[i];
            if w == 0 || self.ring.len() < w || tpl.frames.is_empty() {
                continue;
            }
            let Some((_, win)) = caches.iter().find(|(cw, _)| *cw == w) else { continue };
            let dist = dtw_distance(win, &tpl.frames);
            let score = score_from_distance(dist);
            if score > best_score {
                best_score = score;
                best_idx = Some(i);
            }
        }
        self.last_score = best_score;

        let i = best_idx?;
        if best_score < self.cfg.threshold {
            return None;
        }
        // 冷却：命中后 cooldown_ms 内不再报
        if self.fired && self.now_ms.saturating_sub(self.last_hit_ms) < self.cfg.cooldown_ms as u64 {
            return None;
        }

        self.fired = true;
        self.last_hit_ms = self.now_ms;
        Some(Hit { name: self.templates[i].name.clone(), score: best_score })
    }

    /// 取最近 `w` 帧并做 CMVN；窗口整体太安静（峰值 RMS < -60 dBFS）返回 `None`。
    fn window_cmvn(&self, w: usize) -> Option<Vec<Vec<f32>>> {
        let n = self.ring.len();
        let start = n.saturating_sub(w);
        let sliced: Vec<&RingFrame> = self.ring.range(start..).collect();
        if sliced.is_empty() {
            return None;
        }
        let peak = sliced.iter().fold(f32::NEG_INFINITY, |m, f| m.max(f.rms_db));
        if peak < SILENCE_PEAK_DB {
            return None;
        }
        let ceps: Vec<Vec<f32>> = sliced.iter().map(|f| f.ceps.clone()).collect();
        Some(cmvn(&ceps))
    }
}

/// 由 KwsConfig 推出 MFCC 参数：25 ms 窗 / 10 ms 帧移 / 26 mel / 13 ceps，**不开 CMVN**
///（直播流按窗口现算，见模块文档）。
fn mfcc_cfg_for(cfg: &KwsConfig) -> MfccConfig {
    let sr = cfg.sample_rate.max(1000) as usize;
    MfccConfig {
        sample_rate: sr as u32,
        frame_len: (sr / 40).max(16), // 25 ms
        hop: (sr / 100).max(8),       // 10 ms
        use_cmvn: false,
        ..MfccConfig::default()
    }
}

/// 从一段录音里抽取唤醒词模板。
///
/// 步骤：
/// 1. 用 [`Vad`]（20 ms 帧）找边界：
///    - 起点取**第一帧过门限**的位置再往前让 1 帧（不吃掉唤醒词的起音；
///      注意不能直接用 `is_speech`，它要等 `min_speech_ms` 迟滞满足，会砍掉开头 120 ms）；
///    - 终点取最后一个过门限的帧（剔除 hangover 尾巴，否则模板尾部会拖进 500 ms 静音）；
///    - 只有真的确认过语音段（出现过 `is_speech`）才采信这对边界，否则视为无语音；
/// 2. 找不到语音就用整段；
/// 3. 裁出片段取 MFCC（10 ms 帧）+ 整段 CMVN；
/// 4. 帧数不在 `[min_frames, max_frames]` 区间则返回 `None`（太短没法比、太长超出 KWS 缓冲）。
pub fn extract_template(name: &str, samples: &[f32], cfg: &KwsConfig) -> Option<Template> {
    if samples.is_empty() {
        return None;
    }
    let sr = cfg.sample_rate.max(1000);

    // 1) VAD 找边界
    let vcfg = VadConfig { sample_rate: sr, ..VadConfig::default() };
    let mut vad = Vad::new(vcfg);
    let vflen = ((sr as u64 * vcfg.frame_ms as u64) / 1000).max(1) as usize;

    let mut confirmed = false;
    let mut first_over: Option<usize> = None;
    let mut last_over: Option<usize> = None;
    for (i, fr) in samples.chunks_exact(vflen).enumerate() {
        let r = vad.push(fr);
        if r.is_speech {
            confirmed = true;
        }
        if vad.last_over_threshold() {
            if first_over.is_none() {
                first_over = Some(i);
            }
            last_over = Some(i);
        }
    }

    // 2) 边界；找不到（或没确认语音）就用整段
    let (start, end) = match (confirmed, first_over, last_over) {
        (true, Some(a), Some(b)) if b >= a => {
            let s = a.saturating_sub(1) * vflen; // 往前让一帧，保住起音
            let mut e = ((b + 1) * vflen).min(samples.len());
            e = (e + vflen / 2).min(samples.len()); // 补半帧尾巴，保住衰减
            (s, e)
        }
        _ => (0, samples.len()),
    };
    if end <= start {
        return None;
    }

    // 3) MFCC + CMVN
    let mfcc = Mfcc::new(mfcc_cfg_for(cfg));
    let raw = mfcc.compute(&samples[start..end]);
    if raw.is_empty() {
        return None;
    }

    // 4) 帧数校验
    if raw.len() < cfg.min_frames || raw.len() > cfg.max_frames {
        return None;
    }

    Some(Template { name: name.to_string(), frames: cmvn(&raw) })
}

#[cfg(test)]
mod tests {
    use super::*;

    const SR: f32 = 16000.0;

    /// 合成「类语音」信号：若干段不同基频 + 谐波 + 起落包络 + 段内轻微滑音。
    /// 目的不是像真人，而是让 MFCC 序列有稳定的「频谱形状随时间变化」的结构，
    /// 这样同一段信号重复录制可比、不同段信号不可比。
    fn synth_speech(segs: &[f32], seg_ms: u32, lead_ms: u32, tail_ms: u32) -> Vec<f32> {
        let seg_n = (SR as u32 * seg_ms / 1000) as usize;
        let lead_n = (SR as u32 * lead_ms / 1000) as usize;
        let tail_n = (SR as u32 * tail_ms / 1000) as usize;
        let mut out = vec![0.0f32; lead_n];

        for &f0 in segs {
            let mut phase = 0.0f64;
            for i in 0..seg_n {
                let t = i as f32 / seg_n as f32;
                // 段内滑音 ±8%：模拟声调起伏
                let f = f0 * (1.0 + 0.08 * (t - 0.5));
                phase += 2.0 * std::f64::consts::PI * f as f64 / SR as f64;
                let env = {
                    // 20 ms 起落（升余弦）
                    let a = (0.02 * SR / seg_n as f32).clamp(0.0, 0.5);
                    if t < a {
                        0.5 - 0.5 * (std::f32::consts::PI * (t / a)).cos()
                    } else if t > 1.0 - a {
                        0.5 - 0.5 * (std::f32::consts::PI * ((1.0 - t) / a)).cos()
                    } else {
                        1.0
                    }
                };
                let p1 = phase.sin() as f32;
                let p2 = (2.0 * phase).sin() as f32;
                let p3 = (3.0 * phase).sin() as f32;
                out.push(env * 0.22 * (p1 + 0.55 * p2 + 0.3 * p3));
            }
        }
        out.resize(out.len() + tail_n, 0.0f32);
        out
    }

    /// 加白噪到指定 SNR（把 signal 的语音段功率当基准）。
    fn add_noise(sig: &[f32], snr_db: f32, seed: u32) -> Vec<f32> {
        let sp: f32 = sig.iter().map(|v| v * v).sum::<f32>() / sig.len() as f32;
        let np = sp / 10f32.powf(snr_db / 10.0);
        // 均匀分布 rms = amp/√3
        let amp = (np * 3.0).sqrt();
        let mut s = seed | 1;
        sig.iter()
            .map(|&x| {
                s = s.wrapping_mul(1664525).wrapping_add(1013904223);
                let n = ((s >> 8) as f32 / (1u32 << 24) as f32) * 2.0 - 1.0;
                x + n * amp
            })
            .collect()
    }

    /// 喂一整段信号，返回 (是否命中, 最高分)。
    fn feed(kws: &mut Kws, sig: &[f32]) -> (bool, f32) {
        let mut hit = false;
        let mut best = 0.0f32;
        for chunk in sig.chunks(160) {
            if kws.push(chunk).is_some() {
                hit = true;
            }
            best = best.max(kws.last_score());
        }
        (hit, best)
    }

    #[test]
    fn score_mapping_is_monotonic() {
        assert!((score_from_distance(0.0) - 1.0).abs() < 1e-6);
        assert!((score_from_distance(SCORE_SCALE) - 0.5).abs() < 1e-6);
        assert!(score_from_distance(2.0) > score_from_distance(4.0));
        assert!(score_from_distance(4.0) > score_from_distance(8.0));
        assert_eq!(score_from_distance(f32::MAX), 0.0);
        assert_eq!(score_from_distance(f32::NAN), 0.0);
        assert_eq!(score_from_distance(-1.0), 1.0);
        let s: Vec<String> =
            [0.0f32, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 8.0].iter().map(|d| format!("{:.2}", score_from_distance(*d))).collect();
        println!("距离→分数: 0/1/2/3/4/5/6/8 → {}", s.join(" / "));
    }

    #[test]
    fn extract_template_respects_frame_range() {
        let cfg = KwsConfig::default();
        // 3 段 × 180 ms = 540 ms 语音，前后各 120 ms 静音
        let sig = synth_speech(&[320.0, 780.0, 1500.0], 180, 120, 120);
        let tpl = extract_template("tangbao", &sig, &cfg).expect("模板提取失败");
        println!(
            "模板帧数 {}，信号时长 {:.3}s",
            tpl.frames.len(),
            sig.len() as f32 / SR
        );
        assert!(tpl.frames.len() >= cfg.min_frames && tpl.frames.len() <= cfg.max_frames);
        assert_eq!(tpl.name, "tangbao");
        assert!(tpl.frames.iter().all(|f| f.len() == 13 && f.iter().all(|v| v.is_finite())));

        // 太短（< 250 ms 语音）应返回 None
        let too_short = synth_speech(&[320.0], 60, 100, 100);
        assert!(extract_template("x", &too_short, &cfg).is_none(), "60ms 语音不该出模板");

        // 太长（> 1.3 s）应返回 None
        let too_long = synth_speech(&[320.0, 780.0, 1500.0, 520.0, 900.0, 1700.0], 260, 60, 60);
        assert!(
            extract_template("x", &too_long, &cfg).is_none(),
            "1.5s 语音不该出模板（超 max_frames）"
        );

        // 空输入
        assert!(extract_template("x", &[], &cfg).is_none());
    }

    /// 核心验收：同一句「话」+ 10 dB SNR 噪声必须命中；纯白噪与另一句不得命中。
    #[test]
    fn end_to_end_hit_and_reject() {
        let cfg = KwsConfig::default();
        let clean = synth_speech(&[320.0, 780.0, 1500.0], 180, 120, 120);
        let tpl = extract_template("tangbao", &clean, &cfg).expect("模板提取失败");
        let tpl_frames = tpl.frames.len();

        // 1) 同信号 + SNR 10 dB 噪声
        let mut kws = Kws::new(cfg);
        kws.set_templates(vec![tpl]);
        let noisy = add_noise(&clean, 10.0, 20240607);
        let (hit, best) = feed(&mut kws, &noisy);
        println!("[能命中] 模板 {} 帧，同信号+10dB 噪声：hit={} 最高分 {:.3}", tpl_frames, hit, best);
        assert!(best >= cfg.threshold, "同信号+噪声最高分 {:.3} 低于阈值 {:.2}", best, cfg.threshold);
        assert!(hit, "同信号+噪声必须命中");

        // 2) 纯白噪
        let mut kws2 = Kws::new(cfg);
        let clean_tpl = extract_template("tangbao", &clean, &cfg).expect("模板提取失败");
        kws2.set_templates(vec![clean_tpl]);
        let white: Vec<f32> = {
            let mut s = 99u32 | 1;
            (0..clean.len())
                .map(|_| {
                    s = s.wrapping_mul(1664525).wrapping_add(1013904223);
                    (((s >> 8) as f32 / (1u32 << 24) as f32) * 2.0 - 1.0) * 0.12
                })
                .collect()
        };
        let (hit_w, best_w) = feed(&mut kws2, &white);
        println!("纯白噪：hit={} 最高分 {:.3}", hit_w, best_w);
        assert!(!hit_w, "纯白噪不得命中（最高分 {:.3}）", best_w);
        assert!(best_w < cfg.threshold, "纯白噪分数 {:.3} 应低于阈值", best_w);

        // 3) 另一句（段顺序与频率都不同）
        let mut kws3 = Kws::new(cfg);
        let tpl3 = extract_template("tangbao", &clean, &cfg).expect("模板提取失败");
        kws3.set_templates(vec![tpl3]);
        let other = synth_speech(&[1500.0, 320.0, 2600.0], 170, 120, 120);
        let (hit_o, best_o) = feed(&mut kws3, &other);
        println!("另一句（频率/顺序不同）：hit={} 最高分 {:.3}", hit_o, best_o);
        assert!(!hit_o, "另一句话不得命中（最高分 {:.3}）", best_o);
        assert!(best_o < cfg.threshold, "另一句话分数 {:.3} 应低于阈值", best_o);

        println!(
            "分离度: 正样本 {:.3} vs 负样本(白噪) {:.3} / 负样本(别句) {:.3}，阈值 {:.2}",
            best, best_w, best_o, cfg.threshold
        );
        assert!(best - best_w > 0.1, "正负样本分数差距过小");
    }

    #[test]
    fn cooldown_suppresses_repeat_hits() {
        let cfg = KwsConfig::default();
        let clean = synth_speech(&[320.0, 780.0, 1500.0], 180, 120, 120);
        let tpl = extract_template("tangbao", &clean, &cfg).expect("模板提取失败");
        let mut kws = Kws::new(cfg);
        kws.set_templates(vec![tpl]);

        // 连续喂两遍同一句话（中间留 100 ms 静音，短于 cooldown 1200 ms）
        let mut stream = clean.clone();
        stream.resize(stream.len() + 1600, 0.0f32);
        stream.extend_from_slice(&clean);
        let mut hits = 0;
        for chunk in stream.chunks(160) {
            if kws.push(chunk).is_some() {
                hits += 1;
            }
        }
        println!("连续两遍同句话（间隔 100ms）命中次数 {}", hits);
        assert_eq!(hits, 1, "cooldown 内不应重复命中");
    }

    #[test]
    fn silence_and_quiet_floor_reject() {
        let cfg = KwsConfig::default();
        let clean = synth_speech(&[320.0, 780.0, 1500.0], 180, 120, 120);
        let tpl = extract_template("tangbao", &clean, &cfg).expect("模板提取失败");
        let mut kws = Kws::new(cfg);
        kws.set_templates(vec![tpl]);

        // 纯静音：静音窗 CMVN 后是零向量，必须被静音门限挡掉（否则会拿到约 0.66 的假高分）
        let silence = vec![0.0f32; clean.len()];
        let (hit_s, best_s) = feed(&mut kws, &silence);
        println!("纯静音：hit={} 最高分 {:.3}", hit_s, best_s);
        assert!(!hit_s, "纯静音不得命中（最高分 {:.3}）", best_s);
        assert!(best_s < cfg.threshold, "纯静音分数 {:.3} 应低于阈值", best_s);

        // -70 dBFS 底噪同样不得命中
        let mut kws2 = Kws::new(cfg);
        let tpl2 = extract_template("tangbao", &clean, &cfg).expect("模板提取失败");
        kws2.set_templates(vec![tpl2]);
        let mut s = 4242u32 | 1;
        let quiet: Vec<f32> = (0..clean.len())
            .map(|_| {
                s = s.wrapping_mul(1664525).wrapping_add(1013904223);
                (((s >> 8) as f32 / (1u32 << 24) as f32) * 2.0 - 1.0) * 0.0005
            })
            .collect();
        let (hit_q, best_q) = feed(&mut kws2, &quiet);
        println!("-70 dBFS 底噪：hit={} 最高分 {:.3}", hit_q, best_q);
        assert!(!hit_q, "-70 dBFS 底噪不得命中（最高分 {:.3}）", best_q);
    }


    /// 标定证据：同一句话（清录 / 加噪）与其它词的分数分布，用于确认
    /// `SCORE_SCALE = 5.0` + 阈值 0.62 的组合确实把两类分开。
    #[test]
    fn calibration_positive_negative_separated() {
        let cfg = KwsConfig::default();
        let clean = synth_speech(&[320.0, 780.0, 1500.0], 180, 120, 120);
        let tpl = extract_template("tangbao", &clean, &cfg).expect("模板提取失败");

        // 正样本：清录重复 → 必须几乎满分
        let mut k = Kws::new(cfg);
        k.set_templates(vec![tpl.clone()]);
        let (h, b) = feed(&mut k, &clean);
        println!("标定 · 清录重复: hit={} score={:.3}", h, b);
        assert!(h && b > 0.95, "清录重复分数 {:.3} 应接近 1.0", b);

        // 正样本：20 / 10 / 5 dB SNR 都要过阈值
        for snr in [20.0f32, 10.0, 5.0] {
            let noisy = add_noise(&clean, snr, 7777);
            let mut k2 = Kws::new(cfg);
            k2.set_templates(vec![tpl.clone()]);
            let (h2, b2) = feed(&mut k2, &noisy);
            println!("标定 · SNR {:.0} dB: hit={} score={:.3}", snr, h2, b2);
            assert!(b2 >= cfg.threshold, "SNR {:.0} dB 分数 {:.3} 未过阈值 {:.2}", snr, b2, cfg.threshold);
        }

        // 负样本：换词（段序反转 / 不同频率 / 单音重复）都必须低于阈值
        let negatives: [[f32; 3]; 3] = [
            [1500.0, 320.0, 2600.0],
            [500.0, 1100.0, 2200.0],
            [800.0, 800.0, 800.0],
        ];
        for segs in negatives {
            let other = synth_speech(&segs, 180, 120, 120);
            let mut k3 = Kws::new(cfg);
            k3.set_templates(vec![tpl.clone()]);
            let (h3, b3) = feed(&mut k3, &other);
            println!("标定 · 别词 {:?}: hit={} score={:.3}", segs, h3, b3);
            assert!(!h3, "别词 {:?} 不得命中（score={:.3}）", segs, b3);
            assert!(b3 < cfg.threshold, "别词 {:?} 分数 {:.3} 未低于阈值", segs, b3);
        }
    }

    #[test]
    fn no_templates_no_hit() {
        let mut kws = Kws::new(KwsConfig::default());
        let sig = synth_speech(&[320.0, 780.0, 1500.0], 180, 60, 60);
        let (hit, best) = feed(&mut kws, &sig);
        assert!(!hit);
        assert_eq!(best, 0.0);
        assert!(kws.templates().is_empty());
    }

    #[test]
    fn buffer_is_bounded_and_reset_clears() {
        let cfg = KwsConfig::default();
        let mut kws = Kws::new(cfg);
        let sig = synth_speech(&[400.0, 900.0, 1600.0], 200, 200, 200);
        for chunk in sig.chunks(160) {
            kws.push(chunk);
        }
        assert!(kws.buffered_frames() <= cfg.max_frames, "环形缓冲必须受限");
        kws.reset();
        assert_eq!(kws.buffered_frames(), 0);
        assert_eq!(kws.last_score(), 0.0);
    }
}
