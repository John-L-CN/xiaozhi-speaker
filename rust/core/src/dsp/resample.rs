//! 采样率转换与 PCM 定点/浮点互转。
//!
//! 唤醒词链路只做两件事：`i16` PCM → `f32`（[-1,1]）；以及把设备可能给出的
//! 48k/44.1k/8k 统一搬回 16k 训练域。
//!
//! 因此这里只提供线性插值重采样与整数倍抽取，不引入 sinc/多相滤波 —— CPU 与代码量都不划算，
//! 而 KWS 的 MFCC 前端本身对少量镜像分量不敏感。

/// 线性插值重采样。
///
/// - `from_hz == to_hz`：直接返回拷贝（调用方高频调用这条路径，省一次插值）。
/// - 输出长度 `ceil(input.len() * to_hz / from_hz)`，用 u64 中间量避免 32 位溢出。
/// - 两端边界：源位置 `pos = i * from/to`，取 `i0 = floor(pos)`、`i1 = min(i0+1, len-1)`，
///   末端样本用 `i1` 夹紧，因此最后一个输出点不会越界、也不会丢掉最后一个样本；
///   当 `pos > len-1` 时同样夹紧到最后一个样本。
pub fn resample_linear(input: &[f32], from_hz: u32, to_hz: u32) -> Vec<f32> {
    if input.is_empty() || from_hz == 0 || to_hz == 0 {
        return Vec::new();
    }
    if from_hz == to_hz {
        return input.to_vec();
    }

    let len = input.len() as u64;
    let out_len = (len * to_hz as u64).div_ceil(from_hz as u64);
    let out_len = out_len.max(1) as usize;
    let ratio = from_hz as f64 / to_hz as f64;

    let last = input.len() - 1;
    let mut out = Vec::with_capacity(out_len);
    for i in 0..out_len {
        let pos = i as f64 * ratio;
        let i0 = pos.floor() as usize;
        let frac = (pos - i0 as f64) as f32;
        let a = input[i0.min(last)];
        let i1 = if i0 + 1 > last { last } else { i0 + 1 };
        let b = input[i1];
        out.push(a + (b - a) * frac);
    }
    out
}

/// 整数倍抽取：直接取每 `factor` 个样本（不做低通，仅用于快速降到 16k）。
///
/// `factor == 0` 视作 1（防御式处理，避免除零/死循环），空输入返回空。
pub fn decimate(input: &[f32], factor: usize) -> Vec<f32> {
    let f = factor.max(1);
    if f == 1 {
        return input.to_vec();
    }
    input.iter().step_by(f).copied().collect()
}

/// `i16` PCM → `f32`，按 32768 缩放，范围约 [-1, 1)。
pub fn to_f32(pcm: &[i16]) -> Vec<f32> {
    pcm.iter().map(|&s| s as f32 / 32768.0).collect()
}

/// `f32` → `i16`：四舍五入 + 饱和裁剪到 `[-32768, 32767]`。
///
/// 缩放用 32768.0 而不是 32767.0，与 [`to_f32`] 的 1/32768 严格互逆：
/// `-1.0` 落回 `-32768`、`+1.0` 饱和到 `32767`，不会出现「-32768 转一圈变成 -32767」。
pub fn to_i16(samples: &[f32]) -> Vec<i16> {
    samples
        .iter()
        .map(|&s| {
            let v = (s * 32768.0).round();
            if v >= 32767.0 {
                32767
            } else if v <= -32768.0 {
                -32768
            } else if v.is_nan() {
                0
            } else {
                v as i16
            }
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sine(freq: f32, sr: f32, n: usize) -> Vec<f32> {
        (0..n)
            .map(|i| (2.0 * std::f32::consts::PI * freq * i as f32 / sr).sin() * 0.3)
            .collect()
    }

    /// 过零计数（正穿越），用于粗估频率。
    fn zero_crossings(x: &[f32]) -> usize {
        x.windows(2).filter(|w| w[0] <= 0.0 && w[1] > 0.0).count()
    }

    #[test]
    fn same_rate_is_copy() {
        let x = vec![0.1f32, -0.2, 0.3];
        assert_eq!(resample_linear(&x, 16000, 16000), x);
    }

    #[test]
    fn output_length_is_ceil() {
        assert_eq!(resample_linear(&vec![0.0; 16000], 16000, 8000).len(), 8000);
        assert_eq!(resample_linear(&vec![0.0; 8000], 8000, 16000).len(), 16000);
        // ceil(1000 * 44100 / 16000) = ceil(2756.25) = 2757
        assert_eq!(resample_linear(&vec![0.0; 1000], 16000, 44100).len(), 2757);
        // ceil(1000 * 8000 / 48000) = ceil(166.67) = 167
        assert_eq!(resample_linear(&vec![0.0; 1000], 48000, 8000).len(), 167);
        assert!(resample_linear(&[], 16000, 8000).is_empty());
    }

    #[test]
    fn boundary_keeps_last_sample() {
        // 单样本输入在任何比例下都必须至少产出一个样本，且等于原值（边界夹紧）。
        let one = vec![0.75f32];
        let out = resample_linear(&one, 16000, 8000);
        assert_eq!(out.len(), 1);
        assert!((out[0] - 0.75).abs() < 1e-6);

        // 升采样末尾不能越界，且末点等于源末点。
        let x = vec![0.0f32, 0.25, 0.5, 0.75];
        let up = resample_linear(&x, 8000, 16000);
        assert_eq!(up.len(), 8);
        assert!((up[7] - 0.75).abs() < 1e-6);
        assert!(up.iter().all(|v| v.is_finite()));
    }

    #[test]
    fn frequency_preserved_16k_8k_16k() {
        let orig = sine(1000.0, 16000.0, 16000); // 1 s
        let down = resample_linear(&orig, 16000, 8000);
        let back = resample_linear(&down, 8000, 16000);
        assert_eq!(back.len(), 16000);

        let zc_orig = zero_crossings(&orig);
        let zc_back = zero_crossings(&back);
        // 1 kHz 在 1 s 内约 1000 次正穿越，线性插值后允许 ±3% 偏差。
        let err = (zc_back as f32 - zc_orig as f32).abs() / zc_orig.max(1) as f32;
        assert!(zc_orig > 900 && zc_orig < 1100, "原始过零 {} 异常", zc_orig);
        assert!(err < 0.03, "重采样后过零 {} vs 原始 {} 偏差 {:.3}", zc_back, zc_orig, err);
    }

    #[test]
    fn decimate_takes_every_factor() {
        let x: Vec<f32> = (0..10).map(|i| i as f32).collect();
        assert_eq!(decimate(&x, 2), vec![0.0, 2.0, 4.0, 6.0, 8.0]);
        assert_eq!(decimate(&x, 1), x);
        assert_eq!(decimate(&x, 0), x, "factor=0 视作 1");
        assert!(decimate(&[], 4).is_empty());
    }

    #[test]
    fn pcm_conversions_roundtrip_and_saturate() {
        let pcm = vec![0i16, 16384, -16384, 32767, -32768];
        let f = to_f32(&pcm);
        assert!((f[0]).abs() < 1e-9);
        assert!((f[1] - 0.5).abs() < 1e-4);
        assert!((f[4] + 1.0).abs() < 1e-9);

        let back = to_i16(&f);
        assert_eq!(back[1], 16384);
        assert_eq!(back[4], -32768);

        // 饱和裁剪 + 四舍五入
        let sat = to_i16(&[3.0, -3.0, 0.5, -0.5, f32::NAN]);
        assert_eq!(sat, vec![32767, -32768, 16384, -16384, 0]);
    }
}
