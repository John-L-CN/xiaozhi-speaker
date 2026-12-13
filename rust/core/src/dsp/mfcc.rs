//! MFCC（梅尔频率倒谱系数）前端。
//!
//! 流水线（契约 §3 的顺序）：
//! `预加重 → 分帧(frame_len/hop) → 汉宁窗 → FFT 功率谱 → 26 通道 mel 三角滤波
//!  → log(·) → DCT-II 取前 n_ceps 维 →（可选）整段 CMVN`
//!
//! 关键实现决定：
//! - 帧长 400 不是 2 的幂，FFT 点数取 `next_pow2(frame_len*2) = 1024`（零填充）。
//!   零填充到 2 倍以上能把 bin 宽从 40 Hz 降到 15.6 Hz，80~300 Hz 的低频 mel 滤波器
//!   才不至于退化成一个 bin —— 唤醒词的能量主要就集中在这一段。
//! - mel 用 HTK 公式：`mel = 2595*log10(1 + f/700)`，反变换 `f = 700*(10^(mel/2595) - 1)`。
//! - log 下限 1e-10：静音帧的 mel 能量可能是 0，直接 log 会得到 -inf，CMVN 之后整段被污染。
//! - DCT-II 用正交归一化系数（k=0 取 `sqrt(1/N)`，其余 `sqrt(2/N)`），让倒谱各维量纲一致。
//! - CMVN 只能对**整段序列**做（需要跨帧均值/方差），所以 [`Mfcc::compute_frame`] 不做 CMVN；
//!   单帧喂进来没有统计量可言。

use super::dtw::cmvn;
use super::fft::{hann_window, Fft};

/// Hz → mel（HTK 公式）。
pub fn hz_to_mel(hz: f32) -> f32 {
    2595.0 * (1.0 + hz.max(0.0) / 700.0).log10()
}

/// mel → Hz（HTK 反变换）。
pub fn mel_to_hz(mel: f32) -> f32 {
    700.0 * (10f32.powf(mel / 2595.0) - 1.0)
}

/// MFCC 参数。默认值即契约值：16 kHz / 400 / 160 / 26 / 13 / 80 / 7600 / 0.97 / CMVN 开。
#[derive(Clone, Copy, Debug)]
pub struct MfccConfig {
    /// 采样率（Hz）
    pub sample_rate: u32,
    /// 帧长（采样点，400 = 25 ms）
    pub frame_len: usize,
    /// 帧移（采样点，160 = 10 ms）
    pub hop: usize,
    /// mel 滤波器个数
    pub n_mels: usize,
    /// 倒谱维数（取 DCT 前几维）
    pub n_ceps: usize,
    /// 最低 mel 频点（Hz）
    pub low_hz: f32,
    /// 最高 mel 频点（Hz），一般不越过 Nyquist
    pub high_hz: f32,
    /// 预加重系数（0.9~0.98，越大越强调高频）
    pub pre_emphasis: f32,
    /// 是否对整段序列做倒谱均值方差归一化
    pub use_cmvn: bool,
}

impl Default for MfccConfig {
    fn default() -> Self {
        MfccConfig {
            sample_rate: 16000,
            frame_len: 400,
            hop: 160,
            n_mels: 26,
            n_ceps: 13,
            low_hz: 80.0,
            high_hz: 7600.0,
            pre_emphasis: 0.97,
            use_cmvn: true,
        }
    }
}

/// MFCC 提取器：持有 FFT、汉宁窗、mel 滤波器组（稀疏三元组）与 DCT 矩阵，全部预计算。
pub struct Mfcc {
    cfg: MfccConfig,
    fft: Fft,
    /// 长度 frame_len 的汉宁窗
    window: Vec<f32>,
    /// n_mels 个滤波器，每个是 (bin 下标, 权重) 的稀疏列表
    bank: Vec<Vec<(usize, f32)>>,
    /// n_ceps × n_mels 的 DCT-II 矩阵
    dct: Vec<Vec<f32>>,
}

impl Mfcc {
    /// 构造：预计算 FFT、窗、mel 滤波器组与 DCT 矩阵。
    ///
    /// # Panics
    /// `frame_len < 2`、`hop == 0`、`n_mels == 0`、`n_ceps == 0` 或
    /// `n_ceps > n_mels` 时 panic（配置错误应当在启动期暴露，而不是在音频线程里静默出错）。
    pub fn new(cfg: MfccConfig) -> Self {
        assert!(cfg.frame_len >= 2, "Mfcc::new: frame_len 必须 >= 2，当前 {}", cfg.frame_len);
        assert!(cfg.hop >= 1, "Mfcc::new: hop 必须 >= 1，当前 {}", cfg.hop);
        assert!(cfg.n_mels >= 1, "Mfcc::new: n_mels 必须 >= 1，当前 {}", cfg.n_mels);
        assert!(
            cfg.n_ceps >= 1 && cfg.n_ceps <= cfg.n_mels,
            "Mfcc::new: n_ceps 必须在 [1, n_mels] 内，当前 n_ceps={} n_mels={}",
            cfg.n_ceps,
            cfg.n_mels
        );
        assert!(cfg.sample_rate > 0, "Mfcc::new: sample_rate 必须 > 0");

        // 帧长 400 → 2 倍零填充后取 1024 点 FFT（详见模块文档）
        let fft_n = (cfg.frame_len.saturating_mul(2)).next_power_of_two().max(2);
        let fft = Fft::new(fft_n);
        let window = hann_window(cfg.frame_len);
        let bank = build_mel_bank(&cfg, fft_n);
        let dct = build_dct(cfg.n_ceps, cfg.n_mels);

        Mfcc { cfg, fft, window, bank, dct }
    }

    /// 整段音频 → 逐帧倒谱（hop 一帧，默认 10 ms 一帧）。
    ///
    /// 尾帧不足 `frame_len` 直接丢弃（契约：帧移不足时丢弃尾帧）。
    /// `cfg.use_cmvn` 为真时对整个序列做 CMVN（逐维减均值除标准差）。
    pub fn compute(&self, samples: &[f32]) -> Vec<Vec<f32>> {
        let flen = self.cfg.frame_len;
        let hop = self.cfg.hop.max(1);
        if samples.len() < flen {
            return Vec::new();
        }

        // 1) 预加重（全段，按契约先预加重再分帧）：
        //    y[0] = x[0]，y[i] = x[i] - a·x[i-1]
        let a = self.cfg.pre_emphasis;
        let mut pre = Vec::with_capacity(samples.len());
        pre.push(samples[0]);
        for i in 1..samples.len() {
            pre.push(samples[i] - a * samples[i - 1]);
        }

        // 2) 分帧 + 逐帧特征（帧内不再重复预加重）
        let mut out = Vec::new();
        let mut start = 0usize;
        while start + flen <= pre.len() {
            out.push(self.features(&pre[start..start + flen], true));
            start += hop;
        }

        // 3) 整段 CMVN
        if self.cfg.use_cmvn {
            cmvn(&out)
        } else {
            out
        }
    }

    /// 单帧（`frame_len` 采样）→ `n_ceps` 维倒谱。**不做 CMVN**（单帧没有统计量）。
    ///
    /// 帧内自行预加重（`y[0]` 取原值），与 [`Mfcc::compute`] 的区别只在每帧首样本的
    /// 边界处理：直播流里拿不到上一帧的末样本，这点差异只影响 1/400 的样本。
    pub fn compute_frame(&self, frame: &[f32]) -> Vec<f32> {
        self.features(frame, false)
    }

    /// 帧 RMS（0..1）。空帧返回 0。
    pub fn frame_rms(&self, frame: &[f32]) -> f32 {
        if frame.is_empty() {
            return 0.0;
        }
        let mut acc = 0.0f64;
        for &x in frame {
            acc += (x as f64) * (x as f64);
        }
        (acc / frame.len() as f64).sqrt() as f32
    }

    /// 当前参数（Kws / extract_template 需要据此对齐帧长与帧移）。
    pub fn cfg(&self) -> MfccConfig {
        self.cfg
    }

    /// 内部单帧通路：`pre_emphasized = false` 时先做帧内预加重。
    fn features(&self, win: &[f32], pre_emphasized: bool) -> Vec<f32> {
        let flen = self.cfg.frame_len;
        let a = self.cfg.pre_emphasis;

        let mut re = vec![0.0f32; self.fft.size()];
        let mut im = vec![0.0f32; self.fft.size()];
        let m = win.len().min(flen);
        if m > 0 {
            let mut prev = win[0];
            for i in 0..m {
                let v = if pre_emphasized || i == 0 { win[i] } else { win[i] - a * prev };
                prev = win[i];
                re[i] = v * self.window[i];
            }
        }
        self.fft.forward(&mut re, &mut im);

        // mel 三角滤波器组能量（稀疏点积）
        let mut log_mel = vec![0.0f32; self.cfg.n_mels];
        for (mi, filt) in self.bank.iter().enumerate() {
            let mut e = 0.0f32;
            for &(bin, w) in filt {
                e += w * (re[bin] * re[bin] + im[bin] * im[bin]);
            }
            log_mel[mi] = e.max(1e-10).ln();
        }

        // DCT-II 取前 n_ceps 维
        let mut out = vec![0.0f32; self.cfg.n_ceps];
        for (k, row) in self.dct.iter().enumerate() {
            let mut s = 0.0f32;
            for (mi, w) in row.iter().enumerate() {
                s += w * log_mel[mi];
            }
            out[k] = s;
        }
        out
    }
}

/// 构造 mel 三角滤波器组（稀疏：只保留权重 > 0 的 bin）。
fn build_mel_bank(cfg: &MfccConfig, fft_n: usize) -> Vec<Vec<(usize, f32)>> {
    let bins = fft_n / 2 + 1;
    let sr = cfg.sample_rate as f32;
    let nyq = sr / 2.0;
    let low = cfg.low_hz.max(0.0).min(nyq);
    let high = cfg.high_hz.max(low + 1.0).min(nyq);

    let mel_lo = hz_to_mel(low);
    let mel_hi = hz_to_mel(high);
    let n = cfg.n_mels;

    // n_mels+2 个等 mel 间隔的边界点
    let mut edges = Vec::with_capacity(n + 2);
    for i in 0..(n + 2) {
        let mel = mel_lo + (mel_hi - mel_lo) * (i as f32) / ((n + 1) as f32);
        edges.push(mel_to_hz(mel));
    }

    let bin_hz = sr / fft_n as f32;
    let mut bank = Vec::with_capacity(n);
    for m in 0..n {
        let (lo, mid, hi_e) = (edges[m], edges[m + 1], edges[m + 2]);
        let mut filt = Vec::new();
        for b in 0..bins {
            let f = b as f32 * bin_hz;
            let w = if f >= lo && f <= mid {
                if mid > lo {
                    (f - lo) / (mid - lo)
                } else {
                    0.0
                }
            } else if f > mid && f <= hi_e {
                if hi_e > mid {
                    (hi_e - f) / (hi_e - mid)
                } else {
                    0.0
                }
            } else {
                0.0
            };
            if w > 1e-6 {
                filt.push((b, w));
            }
        }
        bank.push(filt);
    }
    bank
}

/// 构造正交归一化的 DCT-II 矩阵：`dct[k][m] = c_k * cos(πk(m+0.5)/N)`。
fn build_dct(n_ceps: usize, n_mels: usize) -> Vec<Vec<f32>> {
    let n = n_mels as f32;
    (0..n_ceps)
        .map(|k| {
            let scale = if k == 0 { (1.0 / n).sqrt() } else { (2.0 / n).sqrt() };
            (0..n_mels)
                .map(|m| {
                    let ang = std::f64::consts::PI * (k as f64) * (m as f64 + 0.5) / (n_mels as f64);
                    (scale as f64 * ang.cos()) as f32
                })
                .collect()
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sine(freq: f32, amp: f32, sr: f32, n: usize) -> Vec<f32> {
        (0..n)
            .map(|i| amp * (2.0 * std::f32::consts::PI * freq * i as f32 / sr).sin())
            .collect()
    }

    fn white_noise(n: usize, amp: f32, seed: u32) -> Vec<f32> {
        let mut s = seed | 1;
        (0..n)
            .map(|_| {
                s = s.wrapping_mul(1664525).wrapping_add(1013904223);
                (((s >> 8) as f32 / (1u32 << 24) as f32) * 2.0 - 1.0) * amp
            })
            .collect()
    }

    fn cosine_dist(a: &[f32], b: &[f32]) -> f32 {
        let d = a.len().min(b.len());
        let mut dot = 0.0f32;
        let mut na = 0.0f32;
        let mut nb = 0.0f32;
        for i in 0..d {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        if na <= 1e-12 || nb <= 1e-12 {
            return 1.0; // 零向量：视为完全不同
        }
        1.0 - dot / (na.sqrt() * nb.sqrt())
    }

    #[test]
    fn mel_roundtrip() {
        for hz in [0.0f32, 80.0, 300.0, 1000.0, 4000.0, 7600.0] {
            let back = mel_to_hz(hz_to_mel(hz));
            assert!((back - hz).abs() < 0.5, "mel 往返 {} → {}", hz, back);
        }
        // HTK 参考点：1000 Hz = 999.99 mel 附近
        assert!((hz_to_mel(1000.0) - 999.99).abs() < 1.0);
    }

    #[test]
    fn shapes_are_right() {
        let mf = Mfcc::new(MfccConfig::default());
        let x = sine(440.0, 0.3, 16000.0, 16000); // 1 s
        let feats = mf.compute(&x);
        // (16000-400)/160 + 1 = 98 帧
        assert_eq!(feats.len(), 98, "帧数应为 98，实测 {}", feats.len());
        assert!(feats.iter().all(|f| f.len() == 13));

        let frame = mf.compute_frame(&x[..400]);
        assert_eq!(frame.len(), 13);
        assert!(frame.iter().all(|v| v.is_finite()));

        // 断帧：不足一帧返回空
        assert!(mf.compute(&x[..399]).is_empty());
    }

    #[test]
    fn cmvn_makes_mean_zero_std_one() {
        let mf = Mfcc::new(MfccConfig::default());
        let x = sine(500.0, 0.3, 16000.0, 8000);
        let feats = mf.compute(&x);
        for d in 0..13 {
            let mean: f32 = feats.iter().map(|f| f[d]).sum::<f32>() / feats.len() as f32;
            let var: f32 =
                feats.iter().map(|f| (f[d] - mean).powi(2)).sum::<f32>() / feats.len() as f32;
            assert!(mean.abs() < 1e-3, "维 {} 均值 {}", d, mean);
            assert!((var.sqrt() - 1.0).abs() < 1e-2, "维 {} 标准差 {}", d, var.sqrt());
        }

        // use_cmvn = false 时不做归一化，c0（能量项）应当是明显非零的常数级
        let raw = Mfcc::new(MfccConfig { use_cmvn: false, ..MfccConfig::default() }).compute(&x);
        let raw_mean: f32 = raw.iter().map(|f| f[0]).sum::<f32>() / raw.len() as f32;
        assert!(raw_mean.abs() > 1.0, "未归一化时 c0 均值应明显非零，实测 {}", raw_mean);
    }

    #[test]
    fn silence_vs_tone_vs_noise_are_separable() {
        let mf = Mfcc::new(MfccConfig::default());
        let tone = sine(700.0, 0.3, 16000.0, 4000);
        let noise = white_noise(4000, 0.3, 2024);
        let silence = vec![0.0f32; 4000];

        let f_tone = mf.compute_frame(&tone[..400]);
        let f_noise = mf.compute_frame(&noise[..400]);
        let f_sil = mf.compute_frame(&silence[..400]);

        // c0 是能量项（log mel 总和的 DCT-0），频谱「形状」看 1..n_ceps 维
        let d_tn = cosine_dist(&f_tone[1..], &f_noise[1..]);
        let d_ts = cosine_dist(&f_tone[1..], &f_sil[1..]);
        let d_ns = cosine_dist(&f_noise[1..], &f_sil[1..]);
        println!(
            "cosine 形状距离: 正弦↔白噪 {:.3}, 正弦↔静音 {:.3}, 白噪↔静音 {:.3}",
            d_tn, d_ts, d_ns
        );
        println!("c0: 正弦 {:.2}, 白噪 {:.2}, 静音 {:.2}", f_tone[0], f_noise[0], f_sil[0]);

        assert!(d_tn > 0.2, "正弦与白噪的形状不可分: {:.3}", d_tn);
        // 静音帧没有频谱形状（1..13 维全 0），与任何有内容的帧都必须判为不同
        assert!(d_ts > 0.5, "正弦与静音不可分: {:.3}", d_ts);
        assert!(d_ns > 0.5, "白噪与静音不可分: {:.3}", d_ns);
        // 静音的能量项必须远低于白噪（否则整段 CMVN 会被静音帧主导）
        assert!(f_sil[0] < f_noise[0] - 20.0, "静音 c0 未显著低于白噪");

        // 静音帧不能出现 -inf / NaN（log 下限生效）
        assert!(f_sil.iter().all(|v| v.is_finite()), "静音帧出现非有限值: {:?}", f_sil);
    }

    #[test]
    fn frame_rms_matches_definition() {
        let mf = Mfcc::new(MfccConfig::default());
        let x = sine(1000.0, 0.5, 16000.0, 320);
        // 正弦 rms = amp/√2
        let r = mf.frame_rms(&x[..320]);
        assert!((r - 0.5 / 2f32.sqrt()).abs() < 0.01, "rms {} 应约 0.3536", r);
        assert_eq!(mf.frame_rms(&[]), 0.0);
    }

    #[test]
    fn different_tones_give_different_cepstra() {
        let mf = Mfcc::new(MfccConfig::default());
        let a = mf.compute_frame(&sine(300.0, 0.3, 16000.0, 400));
        let b = mf.compute_frame(&sine(3000.0, 0.3, 16000.0, 400));
        // 形状维（1..）必须明显不同；c0 都是能量项，会掩盖形状差异
        let d = cosine_dist(&a[1..], &b[1..]);
        assert!(d > 0.2, "300Hz 与 3kHz 的倒谱形状应当明显不同，实测 {:.3}", d);
    }

    #[test]
    fn mel_bank_covers_requested_band() {
        let cfg = MfccConfig::default();
        let bank = build_mel_bank(&cfg, 1024);
        assert_eq!(bank.len(), 26);
        assert!(bank.iter().all(|f| !f.is_empty()), "每个 mel 滤波器至少应覆盖一个 bin");
        // 最低滤波器的重心应落在 80~200 Hz
        let bin_hz = cfg.sample_rate as f32 / 1024.0;
        let f0 = &bank[0];
        let tw: f32 = f0.iter().map(|&(_, w)| w).sum();
        let c: f32 = f0.iter().map(|&(b, w)| b as f32 * bin_hz * w).sum::<f32>() / tw;
        assert!(c > 80.0 && c < 220.0, "最低 mel 滤波器重心 {:.1} Hz 异常", c);
    }
}
