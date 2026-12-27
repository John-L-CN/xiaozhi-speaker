//! 前馈动态范围处理器（线性域）：功率包络检波 → 底噪门区 → 向上压缩
//! → 独立增益平滑 → 三次多项式软限幅。
//!
//! 与阈值分段、固定 dB 步进的旧式 AGC 不同，本实现直接在 PCM 样本域工作：
//! - 功率包络用快攻/慢释双时间常数 IIR 跟踪；
//! - 慢速泄漏最小值追踪底噪基准，静音/稳态底噪不抬升；
//! - 语音区按参考响度平滑计算目标线性增益，并受峰值天花板约束；
//! - 增益压低快攻、抬升缓起、静音释放缓慢回落；
//! - 输出经三次软限幅后饱和到 i16。
//!
//! 采样率固定按输入流声明的 16 kHz 计算时间常数。

const SUB_BLOCK: usize = 8;
const TAU_ATTACK_S: f32 = 0.012;
const TAU_RELEASE_S: f32 = 0.260;
const FLOOR_RISE_TAU_S: f32 = 3.0;
const FLOOR_FALL_TAU_S: f32 = 0.150;
const GATE_RATIO_LO: f32 = 2.6;
const GATE_RATIO_HI: f32 = 6.0;
const MIN_ACTIVE_ENV: f32 = 0.0025;
const ACTIVE_FULL_ENV: f32 = 0.006;
const REFERENCE_RMS: f32 = 0.11;
const MAX_LINEAR_GAIN: f32 = 10.0;
const NOISE_LIMIT: f32 = 0.01; // -40 dBFS RMS，仅限制额外放大
const PEAK_CEILING: f32 = 0.78;
const LIMIT_KNEE: f32 = 0.82;
const LIMIT_CEILING: f32 = 0.985;
const GAIN_FAST_DOWN_S: f32 = 0.004;
const GAIN_SLOW_UP_S: f32 = 0.045;
const GAIN_RELEASE_S: f32 = 0.350;

fn smoothstep(edge0: f32, edge1: f32, x: f32) -> f32 {
    if edge1 <= edge0 {
        return if x >= edge1 { 1.0 } else { 0.0 };
    }
    let t = ((x - edge0) / (edge1 - edge0)).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

/// 三次曲线软限幅：膝部内保持线性，超过膝部后按 `u - u³/3` 平滑压到上限。
pub fn soft_limit(x: f32) -> f32 {
    let sign = if x < 0.0 { -1.0 } else { 1.0 };
    let a = x.abs();
    if a <= LIMIT_KNEE {
        return x;
    }
    let span = LIMIT_CEILING - LIMIT_KNEE;
    let u = ((a - LIMIT_KNEE) / span).clamp(0.0, 1.0);
    let curved = (u - u * u * u / 3.0) / (2.0 / 3.0);
    sign * (LIMIT_KNEE + span * curved)
}

/// 线性域前馈动态范围处理器，可原地处理 `i16` 帧。
#[derive(Clone, Debug)]
pub struct DynamicsProcessor {
    fs: f32,
    env_power: f32,
    floor_env: f32,
    floor_initialized: bool,
    gain: f32,
    frozen: bool,
}

impl DynamicsProcessor {
    pub fn new(fs: f32) -> Self {
        Self {
            fs: fs.max(8000.0),
            env_power: 0.0,
            floor_env: 0.0,
            floor_initialized: false,
            gain: 1.0,
            frozen: false,
        }
    }

    /// 冻结/解冻包络与增益更新；冻结期间仍按当前增益输出并做限幅。
    pub fn set_frozen(&mut self, frozen: bool) {
        self.frozen = frozen;
    }

    pub fn is_frozen(&self) -> bool {
        self.frozen
    }

    /// 复位全部状态（含底噪基准、包络与增益）。
    pub fn reset(&mut self) {
        self.env_power = 0.0;
        self.floor_env = 0.0;
        self.floor_initialized = false;
        self.gain = 1.0;
    }

    /// 只把残留增益归 1.0，保留已收敛的包络与底噪基准。
    pub fn reset_gain(&mut self) {
        self.gain = 1.0;
    }

    pub fn gain(&self) -> f32 {
        self.gain
    }

    pub fn floor_env(&self) -> f32 {
        self.floor_env
    }

    pub fn envelope(&self) -> f32 {
        (self.env_power + 1e-12).sqrt()
    }

    /// 原地处理一段 PCM。按 8 样本子块更新包络/增益，逐样本应用增益与软限幅。
    pub fn process(&mut self, pcm: &mut [i16]) {
        for frame in pcm.chunks_mut(320) {
            self.process_frame(frame);
        }
    }

    fn process_frame(&mut self, pcm: &mut [i16]) {
        // 用原始帧识别 -90 dBFS 以下的填零，避免包络拖尾干扰判定。
        let power = pcm.iter().map(|&s| (s as f32 / 32768.0).powi(2)).sum::<f32>()
            / pcm.len() as f32;
        let valid = power > 1e-9;
        if valid && !self.frozen && !self.floor_initialized {
            // 首帧按最多 20 ms 的实际能量初始化，避免快攻包络起步偏低。
            self.env_power = power;
            self.floor_env = self.envelope().max(1e-4);
            self.floor_initialized = true;
        }
        for chunk in pcm.chunks_mut(SUB_BLOCK) {
            let block_dt = chunk.len() as f32 / self.fs;
            let mut sum_sq = 0.0f32;
            let mut peak = 0.0f32;
            for &s in chunk.iter() {
                let x = s as f32 / 32768.0;
                sum_sq += x * x;
                peak = peak.max(x.abs());
            }
            let mean_sq = sum_sq / chunk.len() as f32;

            let mut applied_gain = self.gain;
            if !self.frozen {
                let alpha_atk = (-block_dt / TAU_ATTACK_S).exp();
                let alpha_rel = (-block_dt / TAU_RELEASE_S).exp();
                self.env_power = if mean_sq > self.env_power {
                    alpha_atk * self.env_power + (1.0 - alpha_atk) * mean_sq
                } else {
                    alpha_rel * self.env_power + (1.0 - alpha_rel) * mean_sq
                };
                let env = (self.env_power + 1e-12).sqrt();

                if valid {
                    let tau = if env < self.floor_env {
                        FLOOR_FALL_TAU_S
                    } else {
                        FLOOR_RISE_TAU_S
                    };
                    let alpha_floor = (-block_dt / tau).exp();
                    self.floor_env =
                        alpha_floor * self.floor_env + (1.0 - alpha_floor) * env;
                }
                let floor = self.floor_env.max(1e-4);

                // 相对底噪与绝对能量双门限：只有明显高于底噪且达到最小有效电平时才进入提升区。
                let ratio_weight = smoothstep(GATE_RATIO_LO, GATE_RATIO_HI, env / floor);
                let energy_weight = smoothstep(MIN_ACTIVE_ENV, ACTIVE_FULL_ENV, env);
                let weight = ratio_weight * energy_weight;

                let mut target_gain = 1.0f32;
                if valid && weight > 0.0 {
                    let desired = (REFERENCE_RMS / env.max(1e-6))
                        .clamp(1.0, MAX_LINEAR_GAIN);
                    target_gain = 1.0 + (desired - 1.0) * weight;
                    // 近场峰值保护：瞬时增益不得超过 ceiling / peak。
                    let peak_cap = PEAK_CEILING / peak.max(1e-4);
                    target_gain = target_gain.min(peak_cap);
                }

                let in_gate = !valid || weight <= 1e-4 || env < MIN_ACTIVE_ENV;
                let tau_gain = if in_gate && self.gain > 1.0 {
                    GAIN_RELEASE_S
                } else if target_gain < self.gain {
                    GAIN_FAST_DOWN_S
                } else {
                    GAIN_SLOW_UP_S
                };
                let alpha_gain = (-block_dt / tau_gain).exp();
                self.gain =
                    alpha_gain * self.gain + (1.0 - alpha_gain) * target_gain;
                // 平滑后再约束，避免慢释放期间残留的高增益放大底噪。
                self.gain = self.gain.min((NOISE_LIMIT / floor).max(1.0));
                applied_gain = self.gain.min(PEAK_CEILING / peak.max(1e-4));
            }

            for s in chunk.iter_mut() {
                let x = *s as f32 / 32768.0;
                let y = soft_limit(x * applied_gain);
                let out = (y * 32767.0).round().clamp(-32768.0, 32767.0) as i16;
                *s = out;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::f32::consts::PI;

    fn tone(amp: f32, ms: usize) -> Vec<i16> {
        let n = 16_000 * ms / 1000;
        (0..n)
            .map(|i| {
                let v = (2.0 * PI * 440.0 * i as f32 / 16_000.0).sin() * amp;
                v.clamp(-1.0, 1.0).mul_add(32767.0, 0.0) as i16
            })
            .collect()
    }

    fn rms(pcm: &[i16]) -> f32 {
        let sum: f64 = pcm.iter().map(|&s| {
            let v = s as f64 / 32768.0;
            v * v
        }).sum();
        (sum / pcm.len().max(1) as f64).sqrt() as f32
    }

    fn peak(pcm: &[i16]) -> f32 {
        pcm.iter().map(|&s| (s as f32 / 32768.0).abs()).fold(0.0, f32::max)
    }

    #[test]
    fn padding_does_not_boost_returning_room_noise() {
        let mut d = DynamicsProcessor::new(16_000.0);
        d.process(&mut [1; 320]);
        assert!(!d.floor_initialized);
        let mut seed = 123u32;
        for i in 0..400 {
            let mut frame = [0; 320];
            if !(200..300).contains(&i) {
                for s in &mut frame {
                    seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                    *s = ((seed >> 16) % 641) as i16 - 320;
                }
            }
            d.process(&mut frame);
            assert!(d.gain() <= 1.01, "frame={i} gain={}", d.gain());
        }
    }

    #[test]
    fn estimated_noise_limits_boost() {
        let mut d = DynamicsProcessor::new(16_000.0);
        d.process(&mut [164; 320]);
        d.process(&mut [1200; 3200]);
        assert!(d.gain() > 1.0);
        assert!(d.gain() * d.floor_env() <= NOISE_LIMIT + 1e-6);
    }

    #[test]
    fn quiet_noise_keeps_unity_gain() {
        let mut d = DynamicsProcessor::new(16_000.0);
        // -65 dBFS 稳态底噪（约 0.00056）
        let mut pcm = tone(0.00056, 1500);
        d.process(&mut pcm);
        assert!(
            (d.gain() - 1.0).abs() < 0.08,
            "静音/低噪下不应抬升底噪，gain={}",
            d.gain()
        );
        assert!(d.floor_env() > 0.0 && d.floor_env() < 0.005);
    }

    #[test]
    fn soft_far_field_voice_is_lifted_without_clipping() {
        let mut d = DynamicsProcessor::new(16_000.0);
        // 先让底噪基准落在 -65 dBFS 附近
        let mut noise = tone(0.00056, 800);
        d.process(&mut noise);
        // -46 dBFS 轻声（振幅 0.005）
        let mut pcm = tone(0.005, 500);
        d.process(&mut pcm);
        assert!(d.gain() > 3.0, "远场轻声应明显提升，gain={}", d.gain());
        assert!(d.gain() <= MAX_LINEAR_GAIN + 1e-3);
        let out_rms = rms(&pcm[pcm.len() - 3200..]);
        let in_rms = rms(&tone(0.005, 200));
        assert!(out_rms > in_rms * 2.0, "输出响度应被抬升 in={} out={}", in_rms, out_rms);
        assert!(peak(&pcm) <= LIMIT_CEILING + 1e-3);
    }

    #[test]
    fn loud_near_field_is_not_boosted_and_stays_below_ceiling() {
        let mut d = DynamicsProcessor::new(16_000.0);
        let mut pcm = tone(0.95, 400);
        d.process(&mut pcm);
        assert!(d.gain() <= 1.01, "近场大声不应被放大，gain={}", d.gain());
        assert!(
            peak(&pcm) <= LIMIT_CEILING + 1e-3,
            "峰值不应超过限幅天花板，peak={}",
            peak(&pcm)
        );
        assert!(peak(&pcm) <= PEAK_CEILING + 0.01, "peak={}", peak(&pcm));
    }

    #[test]
    fn frozen_mode_does_not_drift_state() {
        let mut d = DynamicsProcessor::new(16_000.0);
        let mut warm = tone(0.005, 300);
        d.process(&mut warm);
        let g = d.gain();
        let floor = d.floor_env();
        let env = d.envelope();
        d.set_frozen(true);
        let mut pcm = tone(0.005, 400);
        d.process(&mut pcm);
        assert_eq!(d.gain(), g);
        assert_eq!(d.floor_env(), floor);
        assert_eq!(d.envelope(), env);
    }

    #[test]
    fn silence_releases_gain_smoothly_to_unity() {
        let mut d = DynamicsProcessor::new(16_000.0);
        let mut warm = tone(0.00056, 400);
        d.process(&mut warm);
        let mut speech = tone(0.005, 500);
        d.process(&mut speech);
        assert!(d.gain() > 3.0);
        let mut silence = vec![0i16; 16_000 * 2];
        d.process(&mut silence);
        assert!(
            (d.gain() - 1.0).abs() < 0.08,
            "持续静音应平滑回到 1.0，gain={}",
            d.gain()
        );
        assert!(d.gain() >= 1.0 - 1e-4);
    }

    #[test]
    fn reset_gain_keeps_converged_floor() {
        let mut d = DynamicsProcessor::new(16_000.0);
        // 先建立安静房间的基准，再用轻声触发增益。
        d.process(&mut tone(0.00056, 400));
        let mut warm = tone(0.005, 500);
        d.process(&mut warm);
        let floor = d.floor_env();
        assert!(d.gain() > 1.5);
        d.reset_gain();
        assert_eq!(d.gain(), 1.0);
        assert_eq!(d.floor_env(), floor);
    }

    #[test]
    fn soft_limiter_is_bounded_and_continuous_at_knee() {
        assert!((soft_limit(LIMIT_KNEE) - LIMIT_KNEE).abs() < 1e-6);
        assert!(soft_limit(1.6) <= LIMIT_CEILING + 1e-6);
        assert!(soft_limit(-1.6) >= -LIMIT_CEILING - 1e-6);
        assert!(soft_limit(0.5) == 0.5);
        // 单调性
        let mut prev = -1.0;
        for i in 0..200 {
            let x = -1.5 + i as f32 * 0.015;
            let y = soft_limit(x);
            assert!(y >= prev - 1e-5, "not monotonic at {}", x);
            prev = y;
        }
    }
}
