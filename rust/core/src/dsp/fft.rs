//! 迭代式 radix-2 Cooley-Tukey 复数 FFT 与实数功率谱。
//!
//! 为什么手写：契约禁止引入 rustfft/ndarray 等 crate，且唤醒词链路只需要定长、
//! 单线程、小规模（512~1024 点）变换，手写迭代版足够快且没有内存分配抖动。
//!
//! 设计要点：
//! - `Fft::new` 一次性预计算 bit-reversal 表（倒位序置换）与旋转因子表（n/2 个），
//!   之后每次变换只做纯粹的蝶形运算，不再调用 `sin/cos`。
//! - 蝶形循环使用标准 DIT（decimation-in-time）三层结构：
//!   `len = 2,4,...,n`，每层把旋转因子按 `n/len` 步长取样，避免重复计算角度。
//! - 旋转因子用 `f64` 计算最后转 `f32`，减少长帧下的相位累积误差。

/// 生成长度为 `n` 的汉宁窗（Hann），公式 `0.5 - 0.5*cos(2πi/(n-1))`。
///
/// 用 `n-1` 而不是 `n` 作分母，使首尾样本严格为 0（周期性汉宁窗则用 `n`），
/// 语音特征提取里更常用这种「对称型」，可以避免帧边界不连续带来的谱泄漏。
pub fn hann_window(n: usize) -> Vec<f32> {
    if n == 0 {
        return Vec::new();
    }
    if n == 1 {
        return vec![1.0];
    }
    let denom = (n - 1) as f64;
    (0..n)
        .map(|i| {
            let ang = 2.0 * std::f64::consts::PI * (i as f64) / denom;
            (0.5 - 0.5 * ang.cos()) as f32
        })
        .collect()
}

/// 定长 radix-2 复数 FFT。
///
/// 结构体内部持有长度 `n`、旋转因子表 `twiddle`、倒位序表 `bitrev` 以及一份
/// 汉宁窗（给 [`Fft::power_spectrum`] 用），构造后所有变换都是只读的，
/// 因此 `forward` 只借 `&self`，可以被多个线程共享（`Fft` 是 `Sync` 的）。
pub struct Fft {
    n: usize,
    /// 旋转因子实部 `cos(-2πk/n)`，长度 n/2
    tw_re: Vec<f32>,
    /// 旋转因子虚部 `sin(-2πk/n)`，长度 n/2
    tw_im: Vec<f32>,
    /// 倒位序置换表
    bitrev: Vec<usize>,
    /// 长度 n 的汉宁窗
    hann: Vec<f32>,
}

impl Fft {
    /// 构造 `n` 点 FFT。
    ///
    /// # Panics
    /// `n` 不是 2 的正整数次幂（或 `n < 2`）时 panic，panic 信息为中文，
    /// 便于在 Android logcat 里直接定位是哪一路配置写错了。
    pub fn new(n: usize) -> Self {
        assert!(n >= 2, "Fft::new: 点数 n 必须 >= 2，当前为 {}", n);
        assert!(
            n.is_power_of_two(),
            "Fft::new: 点数 n 必须是 2 的整数次幂（512/1024 之类），当前为 {}；\
             若原始帧长不是 2 的幂（例如 MFCC 的 400），请自行零填充到下一个 2 的幂",
            n
        );

        let half = n / 2;
        let mut tw_re = vec![0.0f32; half];
        let mut tw_im = vec![0.0f32; half];
        for (k, (re, im)) in tw_re.iter_mut().zip(tw_im.iter_mut()).enumerate() {
            let ang = -2.0 * std::f64::consts::PI * (k as f64) / (n as f64);
            *re = ang.cos() as f32;
            *im = ang.sin() as f32;
        }

        let bits = n.trailing_zeros();
        let mut bitrev = vec![0usize; n];
        for (i, slot) in bitrev.iter_mut().enumerate() {
            *slot = if bits == 0 {
                0
            } else {
                i.reverse_bits() >> (usize::BITS - bits)
            };
        }

        Fft { n, tw_re, tw_im, bitrev, hann: hann_window(n) }
    }

    /// 原地复数 FFT（不归一化，正变换符号为 `e^{-j2πkn/N}`）。
    ///
    /// `re` / `im` 长度都必须等于 [`Fft::size`]，否则 panic（契约要求）。
    /// 逆变换可用「共轭 → 正变换 → 共轭 → 除以 N」得到，本模块用不到。
    pub fn forward(&self, re: &mut [f32], im: &mut [f32]) {
        assert!(
            re.len() == self.n && im.len() == self.n,
            "Fft::forward: re/im 长度必须都是 {}，当前 re={} im={}",
            self.n,
            re.len(),
            im.len()
        );

        // 1) 倒位序置换：把输入按 bit-reverse 顺序重排，之后蝶形无需再跨层寻址。
        for (i, &j) in self.bitrev.iter().enumerate() {
            if j > i {
                re.swap(i, j);
                im.swap(i, j);
            }
        }

        // 2) 逐层蝶形。len 是本层合并后子变换的长度，half = len/2 个蝶形。
        let mut len = 2usize;
        while len <= self.n {
            let half = len / 2;
            let step = self.n / len; // 相邻蝶形之间的旋转因子索引步长
            let mut base = 0usize;
            while base < self.n {
                for j in 0..half {
                    let k = j * step;
                    let (wr, wi) = (self.tw_re[k], self.tw_im[k]);
                    let a = base + j;
                    let b = a + half;
                    let xr = re[b] * wr - im[b] * wi;
                    let xi = re[b] * wi + im[b] * wr;
                    re[b] = re[a] - xr;
                    im[b] = im[a] - xi;
                    re[a] += xr;
                    im[a] += xi;
                }
                base += len;
            }
            len <<= 1;
        }
    }

    /// 对实数帧加汉宁窗后求单边功率谱，`out[k] = re²+im²`，`k ∈ [0, n/2]`。
    ///
    /// - 内部零填充：`frame.len() < n` 时尾部补 0（MFCC 的 400 点帧配 1024 点 FFT 就靠这个），
    ///   `frame.len() > n` 时只取前 `n` 个样本。
    /// - 窗函数长度是 `n`，即「先零填充后加窗」；若调用方已自行加窗，请直接用
    ///   [`Fft::forward`] 再自己算模平方。
    ///
    /// # Panics
    /// `out.len() != n/2+1` 时 panic（契约要求输出长度必须为 `n/2+1`）。
    pub fn power_spectrum(&self, frame: &[f32], out: &mut [f32]) {
        let bins = self.n / 2 + 1;
        assert!(
            out.len() == bins,
            "Fft::power_spectrum: 输出长度必须为 n/2+1 = {}，当前为 {}",
            bins,
            out.len()
        );

        let mut re = vec![0.0f32; self.n];
        let mut im = vec![0.0f32; self.n];
        let m = frame.len().min(self.n);
        for i in 0..m {
            re[i] = frame[i] * self.hann[i];
        }
        self.forward(&mut re, &mut im);
        for (k, slot) in out.iter_mut().enumerate().take(bins) {
            *slot = re[k] * re[k] + im[k] * im[k];
        }
    }

    /// 变换点数 `n`。
    pub fn size(&self) -> usize {
        self.n
    }

    /// 功率谱长度 `n/2+1`（单边谱）。
    pub fn bins(&self) -> usize {
        self.n / 2 + 1
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 确定性伪随机（线性同余），避免引入随机数 crate。
    fn lcg_noise(n: usize, seed: u32) -> Vec<f32> {
        let mut s = seed | 1;
        (0..n)
            .map(|_| {
                s = s.wrapping_mul(1664525).wrapping_add(1013904223);
                ((s >> 8) as f32 / (1u32 << 24) as f32) * 2.0 - 1.0
            })
            .collect()
    }

    /// 朴素 O(n²) DFT，只用于测试对照。
    fn naive_dft(re: &[f32], im: &[f32]) -> (Vec<f32>, Vec<f32>) {
        let n = re.len();
        let mut or = vec![0.0f32; n];
        let mut oi = vec![0.0f32; n];
        for k in 0..n {
            let mut sr = 0.0f64;
            let mut si = 0.0f64;
            for t in 0..n {
                let ang = -2.0 * std::f64::consts::PI * (k as f64) * (t as f64) / (n as f64);
                let (c, s) = (ang.cos(), ang.sin());
                sr += re[t] as f64 * c - im[t] as f64 * s;
                si += re[t] as f64 * s + im[t] as f64 * c;
            }
            or[k] = sr as f32;
            oi[k] = si as f32;
        }
        (or, oi)
    }

    #[test]
    fn new_rejects_non_power_of_two() {
        let ok = std::panic::catch_unwind(|| Fft::new(400));
        assert!(ok.is_err(), "400 不是 2 的幂，必须 panic");
        assert!(std::panic::catch_unwind(|| Fft::new(1)).is_err());
        assert_eq!(Fft::new(512).size(), 512);
        assert_eq!(Fft::new(512).bins(), 257);
    }

    #[test]
    fn forward_matches_naive_dft() {
        let n = 64;
        let fft = Fft::new(n);
        let src = lcg_noise(n, 12345);
        let (nr, ni) = naive_dft(&src, &vec![0.0; n]);

        let mut re = src.clone();
        let mut im = vec![0.0f32; n];
        fft.forward(&mut re, &mut im);

        let mut max_err = 0.0f32;
        for k in 0..n {
            max_err = max_err.max((re[k] - nr[k]).abs());
            max_err = max_err.max((im[k] - ni[k]).abs());
        }
        assert!(max_err < 1e-3, "FFT 与朴素 DFT 最大误差 {:.6} 超过 1e-3", max_err);
    }

    #[test]
    fn forward_single_bin_impulse() {
        // 单点冲激 x[0]=1 的频谱应当处处为 1（幅度谱）。
        let fft = Fft::new(64);
        let mut re = vec![0.0f32; 64];
        let mut im = vec![0.0f32; 64];
        re[0] = 1.0;
        fft.forward(&mut re, &mut im);
        for k in 0..64 {
            let mag = (re[k] * re[k] + im[k] * im[k]).sqrt();
            assert!((mag - 1.0).abs() < 1e-5, "bin {} 幅度 {} != 1", k, mag);
        }
    }

    #[test]
    fn power_spectrum_peak_bin_for_1khz() {
        // 16 kHz 采样、1024 点 FFT，bin 宽 15.625 Hz → 1 kHz 落在 bin 64。
        // （需求里写的 25 是按 400 点算的，但 400 不是 2 的幂，契约要求 n 为 2 的幂，
        //  故取 n=1024 对照；n=512 时同一频率落在 bin 32。）
        let sr = 16000.0f32;
        let n = 1024usize;
        let fft = Fft::new(n);
        let mut frame = vec![0.0f32; n];
        for (i, s) in frame.iter_mut().enumerate() {
            *s = (2.0 * std::f32::consts::PI * 1000.0 * i as f32 / sr).sin();
        }
        let mut spec = vec![0.0f32; n / 2 + 1];
        fft.power_spectrum(&frame, &mut spec);

        let mut peak = 0usize;
        for k in 1..spec.len() {
            if spec[k] > spec[peak] {
                peak = k;
            }
        }
        assert_eq!(peak, 64, "1 kHz@16k/1024 点峰值 bin 应为 64，实测 {}", peak);
        // 峰值必须显著高于相邻 bin（汉宁窗主瓣 4 bin 宽）。
        assert!(spec[peak] > 10.0 * spec[peak + 4], "峰值与旁瓣对比不足");
    }

    #[test]
    fn hann_window_endpoints_and_center() {
        let w = hann_window(400);
        assert!((w[0]).abs() < 1e-6);
        assert!((w[399]).abs() < 1e-6);
        assert!((w[199] - 1.0).abs() < 1e-3);
    }

    #[test]
    fn power_spectrum_rejects_bad_out_len() {
        let fft = Fft::new(64);
        let frame = vec![0.0f32; 64];
        let mut bad = vec![0.0f32; 10];
        assert!(std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            fft.power_spectrum(&frame, &mut bad)
        }))
        .is_err());
    }
}
