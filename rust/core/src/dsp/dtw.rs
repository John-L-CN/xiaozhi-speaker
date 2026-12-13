//! DTW（动态时间规整）与序列级 CMVN。
//!
//! 唤醒词比对天然存在时长差异（同一个人重说一遍，帧数也会差 10%~20%），
//! 所以模板匹配用 DTW 做时间轴对齐，用「对齐后的平均每格距离」做相似度度量。
//!
//! 复杂度控制：Sakoe-Chiba 带（|i - j·n/m| <= band）把 O(n·m) 的搜素压到对角带内，
//! band = max(4, max(n,m)/8)，130 帧模板的代价约 4k 个格点，10 ms 一帧完全够用。
//! 用行滚动数组（两行），内存 O(m) 而不是 O(n·m)。

/// 归一化 DTW 距离：两条 MFCC 序列（维度相同），返回 `总代价 / 路径格子数`，越小越像。
///
/// 细节：
/// - 代价函数是**逐帧欧氏距离**（13 维 CMVN 后的倒谱向量，各维方差≈1，欧氏距离有物理意义）。
/// - 归一化用路径长度（实际对齐走过的格子数）而不是 `len(a)`，这样长短序列互比不会失真。
/// - 空 vs 空返回 `0.0`；一边为空返回 `f32::MAX`（不可比）。
/// - 维度不一致时按较短的一维截断比较（不 panic，防御 jar 文件里脏模板）。
/// - 一侧只有 1 帧的退化情况单独处理：把它和另一侧所有帧逐一比距离取均值，
///   否则 Sakoe-Chiba 带在极端长宽比下会把整条路径挡在带外。
pub fn dtw_distance(a: &[Vec<f32>], b: &[Vec<f32>]) -> f32 {
    let n = a.len();
    let m = b.len();
    if n == 0 && m == 0 {
        return 0.0;
    }
    if n == 0 || m == 0 {
        return f32::MAX;
    }

    let dim = a[0].len().min(b[0].len());

    // 退化：单帧对多帧
    if n == 1 || m == 1 {
        let (single, many) = if n == 1 { (&a[0], b) } else { (&b[0], a) };
        let mut sum = 0.0f32;
        for f in many {
            sum += euclid(single, f, dim);
        }
        return sum / many.len() as f32;
    }

    let band = (n.max(m) / 8).max(4) as f32;
    const INF: f32 = 1.0e30;

    let w = m + 1;
    let mut prev_c = vec![INF; w];
    let mut cur_c = vec![INF; w];
    let mut prev_l = vec![0u32; w];
    let mut cur_l = vec![0u32; w];
    prev_c[0] = 0.0; // 虚拟起点

    for i in 1..=n {
        for v in cur_c.iter_mut() {
            *v = INF;
        }
        for v in cur_l.iter_mut() {
            *v = 0;
        }

        // 该行允许的列范围：以缩放对角线为中心 ±band
        let center = (i as f32) * (m as f32) / (n as f32);
        let jlo = (center - band).floor().max(1.0) as usize;
        let jhi = ((center + band).ceil() as usize).min(m);

        for j in jlo..=jhi {
            let d = euclid(&a[i - 1], &b[j - 1], dim);

            // 三个前驱：对角线 (i-1,j-1)、上 (i-1,j)、左 (i,j-1)
            let mut best = prev_c[j - 1];
            let mut best_len = prev_l[j - 1];
            if prev_c[j] < best {
                best = prev_c[j];
                best_len = prev_l[j];
            }
            if j > 1 && cur_c[j - 1] < best {
                best = cur_c[j - 1];
                best_len = cur_l[j - 1];
            }

            if best >= INF {
                cur_c[j] = INF;
                cur_l[j] = 0;
            } else {
                cur_c[j] = best + d;
                cur_l[j] = best_len + 1;
            }
        }

        std::mem::swap(&mut prev_c, &mut cur_c);
        std::mem::swap(&mut prev_l, &mut cur_l);
    }

    let cost = prev_c[m];
    let plen = prev_l[m];
    if cost >= INF || plen == 0 {
        return f32::MAX;
    }
    cost / plen as f32
}

/// 逐帧欧氏距离（按 `dim` 截断，脏数据不 panic）。
fn euclid(a: &[f32], b: &[f32], dim: usize) -> f32 {
    let mut s = 0.0f32;
    for k in 0..dim {
        let d = a.get(k).copied().unwrap_or(0.0) - b.get(k).copied().unwrap_or(0.0);
        s += d * d;
    }
    s.sqrt()
}

/// 序列级 CMVN：逐维 `(x - mean) / std`，`std < 1e-6` 时按 `1e-6` 处理。
///
/// 作用：抹掉录音增益、麦克风频响、说话人平均音色这些「与内容无关」的偏置，
/// 让 DTW 只看频谱随时间的**变化形状**。空序列/空维度原样返回。
pub fn cmvn(seq: &[Vec<f32>]) -> Vec<Vec<f32>> {
    if seq.is_empty() {
        return Vec::new();
    }
    let dim = seq[0].len();
    if dim == 0 {
        return seq.to_vec();
    }

    let n = seq.len() as f32;
    let mut mean = vec![0.0f32; dim];
    for f in seq {
        for (d, slot) in mean.iter_mut().enumerate() {
            *slot += f.get(d).copied().unwrap_or(0.0);
        }
    }
    for slot in mean.iter_mut() {
        *slot /= n;
    }

    let mut var = vec![0.0f32; dim];
    for f in seq {
        for (d, slot) in var.iter_mut().enumerate() {
            let v = f.get(d).copied().unwrap_or(0.0) - mean[d];
            *slot += v * v;
        }
    }
    let mut std = vec![0.0f32; dim];
    for d in 0..dim {
        std[d] = (var[d] / n).sqrt().max(1e-6);
    }

    seq.iter()
        .map(|f| {
            (0..dim)
                .map(|d| (f.get(d).copied().unwrap_or(0.0) - mean[d]) / std[d])
                .collect::<Vec<f32>>()
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn lcg(seed: u32) -> impl FnMut() -> f32 {
        let mut s = seed | 1;
        move || {
            s = s.wrapping_mul(1664525).wrapping_add(1013904223);
            ((s >> 8) as f32 / (1u32 << 24) as f32) * 2.0 - 1.0
        }
    }

    fn seq(n: usize, dim: usize, seed: u32) -> Vec<Vec<f32>> {
        let mut r = lcg(seed);
        (0..n).map(|_| (0..dim).map(|_| r()).collect()).collect()
    }

    #[test]
    fn identical_sequences_distance_is_zero() {
        let a = seq(40, 13, 7);
        let d = dtw_distance(&a, &a);
        assert!(d < 1e-4, "同序列距离 {:.6} 应为 0", d);
    }

    #[test]
    fn empty_cases() {
        assert_eq!(dtw_distance(&[], &[]), 0.0);
        assert_eq!(dtw_distance(&[], &seq(10, 13, 1)), f32::MAX);
        assert_eq!(dtw_distance(&seq(10, 13, 1), &[]), f32::MAX);
    }

    #[test]
    fn shifted_is_closer_than_random() {
        let base = seq(50, 13, 11);
        // 中间重复两帧 + 末尾补两帧：模拟语速变慢的同一句话
        let mut shifted = Vec::new();
        shifted.extend_from_slice(&base[..20]);
        shifted.push(base[20].clone());
        shifted.push(base[20].clone());
        shifted.extend_from_slice(&base[20..]);
        shifted.push(base[49].clone());
        shifted.push(base[49].clone());

        let rand = seq(54, 13, 999);
        let d_shift = dtw_distance(&base, &shifted);
        let d_rand = dtw_distance(&base, &rand);
        assert!(
            d_shift < d_rand * 0.5,
            "平移序列距离 {:.4} 应明显小于随机序列距离 {:.4}",
            d_shift,
            d_rand
        );
        assert!(d_rand.is_finite());
    }

    #[test]
    fn single_frame_degenerate() {
        let a = vec![vec![0.0f32; 4]];
        let b = vec![vec![3.0f32, 0.0, 0.0, 0.0], vec![3.0, 0.0, 0.0, 0.0]];
        let d = dtw_distance(&a, &b);
        assert!((d - 3.0).abs() < 1e-4, "单帧退化距离应为 3.0，实测 {}", d);
    }

    #[test]
    fn cmvn_normalizes_per_dimension() {
        let s = seq(30, 5, 42);
        let out = cmvn(&s);
        assert_eq!(out.len(), 30);
        assert_eq!(out[0].len(), 5);
        for d in 0..5 {
            let mean: f32 = out.iter().map(|f| f[d]).sum::<f32>() / 30.0;
            let var: f32 = out.iter().map(|f| (f[d] - mean).powi(2)).sum::<f32>() / 30.0;
            assert!(mean.abs() < 1e-4, "维度 {} 均值 {:.6} 应为 0", d, mean);
            assert!((var.sqrt() - 1.0).abs() < 1e-3, "维度 {} 标准差 {:.4} 应为 1", d, var.sqrt());
        }
    }

    #[test]
    fn cmvn_constant_sequence_no_nan() {
        let s = vec![vec![2.0f32; 3]; 10];
        let out = cmvn(&s);
        for f in &out {
            for v in f {
                assert!(v.is_finite(), "常量序列 CMVN 不应产生 NaN/INF");
                assert!(v.abs() < 1e-3);
            }
        }
    }

    #[test]
    fn band_keeps_runtime_bounded() {
        // 130 帧的两条序列（KWS 上限规模）必须很快算完：这里只是冒烟，
        // 真正确认 O(n·m) 内由 band 结构保证。
        let a = seq(130, 13, 3);
        let b = seq(120, 13, 4);
        let d = dtw_distance(&a, &b);
        assert!(d.is_finite() && d > 0.0, "长序列距离异常: {}", d);
    }
}
