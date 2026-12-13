//! WAV 编解码（只做 16bit PCM）。
//!
//! - `encode_wav_pcm16`：标准 44 字节头（RIFF / WAVE / `fmt ` / `data`），PCM=1；
//! - `decode_wav_pcm16`：宽容遍历 chunk（跳过 JUNK / LIST / fact …），多声道下混为单声道；
//! - `pcm16_le`：裸小端 PCM 解包，长度为奇数时丢弃尾字节。

/// WAV 头长度：RIFF(12) + fmt(8+16) + data(8)。
const WAV_HEADER_LEN: usize = 44;

/// 生成 16bit PCM 的 WAV 字节流。
///
/// `channels` 为 0 时按单声道处理；`pcm` 按交错排列（L,R,L,R…）。
pub fn encode_wav_pcm16(pcm: &[i16], sample_rate: u32, channels: u16) -> Vec<u8> {
    let ch = channels.max(1);
    let bits: u16 = 16;
    let block_align: u16 = ch.saturating_mul(bits / 8);
    let byte_rate: u32 = sample_rate.saturating_mul(block_align as u32);
    let data_len: u32 = (pcm.len() as u64 * 2).min(u32::MAX as u64) as u32;

    let mut out = Vec::with_capacity(WAV_HEADER_LEN + pcm.len() * 2);
    out.extend_from_slice(b"RIFF");
    out.extend_from_slice(&(36 + data_len).to_le_bytes());
    out.extend_from_slice(b"WAVE");

    out.extend_from_slice(b"fmt ");
    out.extend_from_slice(&16u32.to_le_bytes()); // fmt 块长度
    out.extend_from_slice(&1u16.to_le_bytes()); // audio_format = PCM
    out.extend_from_slice(&ch.to_le_bytes());
    out.extend_from_slice(&sample_rate.to_le_bytes());
    out.extend_from_slice(&byte_rate.to_le_bytes());
    out.extend_from_slice(&block_align.to_le_bytes());
    out.extend_from_slice(&bits.to_le_bytes());

    out.extend_from_slice(b"data");
    out.extend_from_slice(&data_len.to_le_bytes());
    for s in pcm {
        out.extend_from_slice(&s.to_le_bytes());
    }
    out
}

fn u16_at(b: &[u8], o: usize) -> u16 {
    u16::from_le_bytes([b[o], b[o + 1]])
}

fn u32_at(b: &[u8], o: usize) -> u32 {
    u32::from_le_bytes([b[o], b[o + 1], b[o + 2], b[o + 3]])
}

/// 解析 16bit PCM WAV（含 RIFF 头），返回 (采样率, 单声道 i16)。
///
/// 宽容点：
/// - 任意未知 chunk 直接跳过（`JUNK` / `LIST` / `fact` / `bext` …）；
/// - `data` 块声明长度超过实际字节时按实际长度截断（流式 WAV 常见）；
/// - `WAVE_FORMAT_EXTENSIBLE`(0xFFFE) 且位深 16 也接受；
/// - 多声道按算术平均下混到单声道。
pub fn decode_wav_pcm16(bytes: &[u8]) -> Result<(u32, Vec<i16>), String> {
    if bytes.len() < 12 {
        return Err("WAV 数据太短，缺少 RIFF 头".to_string());
    }
    if &bytes[0..4] != b"RIFF" {
        return Err("不是 RIFF/WAV 数据".to_string());
    }
    if &bytes[8..12] != b"WAVE" {
        return Err("WAV 头缺少 WAVE 标记".to_string());
    }

    let mut pos = 12usize;
    let mut sample_rate: Option<u32> = None;
    let mut channels: u16 = 1;
    let mut audio_format: u16 = 1;
    let mut bits: u16 = 16;
    let mut data: Option<&[u8]> = None;

    while pos + 8 <= bytes.len() {
        let id = &bytes[pos..pos + 4];
        let size = u32_at(bytes, pos + 4) as usize;
        let body_start = pos + 8;
        let avail = bytes.len().saturating_sub(body_start);
        let take = size.min(avail);
        let body = &bytes[body_start..body_start + take];

        match id {
            b"fmt " => {
                if body.len() < 16 {
                    return Err("WAV 的 fmt 块长度不足".to_string());
                }
                audio_format = u16_at(body, 0);
                channels = u16_at(body, 2).max(1);
                sample_rate = Some(u32_at(body, 4));
                bits = u16_at(body, 14);
            }
            b"data" => {
                data = Some(body);
            }
            _ => {}
        }

        if take < size {
            // 末尾 chunk 被截断（含流式写入 0xFFFFFFFF 长度）：到此为止
            break;
        }
        // chunk 按偶数字节对齐，奇数长度补 1 字节
        pos = body_start + take + (take & 1);
    }

    let rate = sample_rate.ok_or_else(|| "WAV 里找不到 fmt 块".to_string())?;
    if audio_format != 1 && audio_format != 0xFFFE {
        return Err(format!(
            "不支持的 WAV 编码格式 {}（只支持 16bit PCM）",
            audio_format
        ));
    }
    if bits != 16 {
        return Err(format!("不支持的 WAV 位深 {}（只支持 16bit）", bits));
    }
    let raw = data.ok_or_else(|| "WAV 里找不到 data 块".to_string())?;

    let ch = channels.max(1) as usize;
    if ch == 1 {
        return Ok((rate, pcm16_le(raw)));
    }

    // 多声道 → 单声道（算术平均）
    let frames = raw.len() / (2 * ch);
    let mut pcm = Vec::with_capacity(frames);
    for i in 0..frames {
        let mut sum = 0i32;
        for c in 0..ch {
            let o = (i * ch + c) * 2;
            sum += i16::from_le_bytes([raw[o], raw[o + 1]]) as i32;
        }
        pcm.push((sum / ch as i32) as i16);
    }
    Ok((rate, pcm))
}

/// 裸 PCM16LE → i16；长度为奇数时丢弃尾字节。
pub fn pcm16_le(bytes: &[u8]) -> Vec<i16> {
    bytes
        .chunks_exact(2)
        .map(|c| i16::from_le_bytes([c[0], c[1]]))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_pcm(n: usize) -> Vec<i16> {
        (0..n).map(|i| ((i as i32 * 7919) % 65536 - 32768) as i16).collect()
    }

    #[test]
    fn encode_header_is_standard_44_bytes() {
        let pcm = vec![0i16; 160];
        let wav = encode_wav_pcm16(&pcm, 16_000, 1);
        assert_eq!(wav.len(), WAV_HEADER_LEN + 320);

        assert_eq!(&wav[0..4], b"RIFF");
        assert_eq!(u32_at(&wav, 4), (36 + 320) as u32);
        assert_eq!(&wav[8..12], b"WAVE");
        assert_eq!(&wav[12..16], b"fmt ");
        assert_eq!(u32_at(&wav, 16), 16);
        assert_eq!(u16_at(&wav, 20), 1); // PCM
        assert_eq!(u16_at(&wav, 22), 1); // 单声道
        assert_eq!(u32_at(&wav, 24), 16_000); // 采样率
        assert_eq!(u32_at(&wav, 28), 32_000); // byte rate = 16k * 2
        assert_eq!(u16_at(&wav, 32), 2); // block align
        assert_eq!(u16_at(&wav, 34), 16); // 位深
        assert_eq!(&wav[36..40], b"data");
        assert_eq!(u32_at(&wav, 40), 320);
    }

    #[test]
    fn stereo_header_fields() {
        let pcm = vec![0i16; 100]; // 50 帧立体声
        let wav = encode_wav_pcm16(&pcm, 24_000, 2);
        assert_eq!(u16_at(&wav, 22), 2);
        assert_eq!(u32_at(&wav, 28), 96_000); // 24k * 4
        assert_eq!(u16_at(&wav, 32), 4);
        assert_eq!(u32_at(&wav, 40), 200);
    }

    #[test]
    fn roundtrip_mono() {
        let pcm = sample_pcm(1000);
        let wav = encode_wav_pcm16(&pcm, 16_000, 1);
        let (rate, out) = decode_wav_pcm16(&wav).unwrap();
        assert_eq!(rate, 16_000);
        assert_eq!(out, pcm);
    }

    #[test]
    fn roundtrip_stereo_downmix() {
        // L=1000, R=3000 → 2000
        let pcm = vec![1000, 3000, -1000, -3000];
        let wav = encode_wav_pcm16(&pcm, 24_000, 2);
        let (rate, out) = decode_wav_pcm16(&wav).unwrap();
        assert_eq!(rate, 24_000);
        assert_eq!(out, vec![2000, -2000]);
    }

    #[test]
    fn empty_pcm_gives_header_only_wav() {
        let wav = encode_wav_pcm16(&[], 16_000, 1);
        assert_eq!(wav.len(), WAV_HEADER_LEN);
        let (rate, out) = decode_wav_pcm16(&wav).unwrap();
        assert_eq!(rate, 16_000);
        assert!(out.is_empty());
    }

    /// 手工造一个带 JUNK（奇数长度，需要 pad）和 LIST chunk 的 WAV。
    #[test]
    fn decode_skips_junk_and_list_chunks() {
        let pcm: Vec<i16> = vec![1, 2, 3, -4, -5];
        let data_len = (pcm.len() * 2) as u32; // 10

        let junk = b"JUNK junk!!"; // 11 字节 → 奇数，后面必须补 1 字节 pad
        let list = b"LIST12345678"; // 12 字节（偶数，无需 pad）

        let mut out = Vec::new();
        out.extend_from_slice(b"RIFF");
        out.extend_from_slice(&0u32.to_le_bytes()); // 占位，最后回填
        out.extend_from_slice(b"WAVE");

        // fmt
        out.extend_from_slice(b"fmt ");
        out.extend_from_slice(&16u32.to_le_bytes());
        out.extend_from_slice(&1u16.to_le_bytes());
        out.extend_from_slice(&1u16.to_le_bytes());
        out.extend_from_slice(&16_000u32.to_le_bytes());
        out.extend_from_slice(&32_000u32.to_le_bytes());
        out.extend_from_slice(&2u16.to_le_bytes());
        out.extend_from_slice(&16u16.to_le_bytes());

        // JUNK（奇数长度 + pad 字节）
        out.extend_from_slice(b"JUNK");
        out.extend_from_slice(&(junk.len() as u32).to_le_bytes());
        out.extend_from_slice(junk);
        out.push(0);

        // LIST
        out.extend_from_slice(b"LIST");
        out.extend_from_slice(&(list.len() as u32).to_le_bytes());
        out.extend_from_slice(list);

        // data
        out.extend_from_slice(b"data");
        out.extend_from_slice(&data_len.to_le_bytes());
        for s in &pcm {
            out.extend_from_slice(&s.to_le_bytes());
        }

        let riff_size = (out.len() - 8) as u32;
        out[4..8].copy_from_slice(&riff_size.to_le_bytes());

        let (rate, decoded) = decode_wav_pcm16(&out).unwrap();
        assert_eq!(rate, 16_000);
        assert_eq!(decoded, pcm);
    }

    #[test]
    fn data_before_fmt_still_parses() {
        let pcm: Vec<i16> = vec![7, -7];
        let mut out = Vec::new();
        out.extend_from_slice(b"RIFF");
        out.extend_from_slice(&(4 + 8 + 4 + 8 + 16 + 8u32 - 8).to_le_bytes());
        out.extend_from_slice(b"WAVE");
        out.extend_from_slice(b"data");
        out.extend_from_slice(&4u32.to_le_bytes());
        for s in &pcm {
            out.extend_from_slice(&s.to_le_bytes());
        }
        out.extend_from_slice(b"fmt ");
        out.extend_from_slice(&16u32.to_le_bytes());
        out.extend_from_slice(&1u16.to_le_bytes());
        out.extend_from_slice(&1u16.to_le_bytes());
        out.extend_from_slice(&8_000u32.to_le_bytes());
        out.extend_from_slice(&16_000u32.to_le_bytes());
        out.extend_from_slice(&2u16.to_le_bytes());
        out.extend_from_slice(&16u16.to_le_bytes());

        let (rate, decoded) = decode_wav_pcm16(&out).unwrap();
        assert_eq!(rate, 8_000);
        assert_eq!(decoded, pcm);
    }

    #[test]
    fn truncated_data_chunk_is_clamped() {
        let pcm = vec![1i16, 2, 3];
        let mut wav = encode_wav_pcm16(&pcm, 16_000, 1);
        // 只改 data 块声明长度（位于 40..44），实际字节数仍是 6
        wav[40..44].copy_from_slice(&100u32.to_le_bytes());
        let (_, decoded) = decode_wav_pcm16(&wav).unwrap();
        assert_eq!(decoded, pcm);
    }

    #[test]
    fn missing_fmt_or_data_gives_chinese_error() {
        let mut wav = encode_wav_pcm16(&[1, 2], 16_000, 1);
        wav[12..16].copy_from_slice(b"JUNK");
        let e = decode_wav_pcm16(&wav).unwrap_err();
        assert!(e.contains("fmt"), "{}", e);

        let mut wav2 = encode_wav_pcm16(&[1, 2], 16_000, 1);
        wav2[36..40].copy_from_slice(b"JUNK");
        let e2 = decode_wav_pcm16(&wav2).unwrap_err();
        assert!(e2.contains("data"), "{}", e2);
    }

    #[test]
    fn rejects_non_wav_and_bad_header() {
        assert!(decode_wav_pcm16(b"").unwrap_err().contains("太短"));
        assert!(decode_wav_pcm16(b"RIFF1234").unwrap_err().contains("太短"));
        let mut bad = encode_wav_pcm16(&[0], 16_000, 1);
        bad[0..4].copy_from_slice(b"OggS");
        assert!(decode_wav_pcm16(&bad).unwrap_err().contains("RIFF"));
        let mut bad2 = encode_wav_pcm16(&[0], 16_000, 1);
        bad2[8..12].copy_from_slice(b"AVI ");
        assert!(decode_wav_pcm16(&bad2).unwrap_err().contains("WAVE"));
    }

    #[test]
    fn rejects_unsupported_bit_depth() {
        let mut wav = encode_wav_pcm16(&[1, 2], 16_000, 1);
        wav[34..36].copy_from_slice(&8u16.to_le_bytes());
        let e = decode_wav_pcm16(&wav).unwrap_err();
        assert!(e.contains("位深"), "{}", e);
        wav[34..36].copy_from_slice(&16u16.to_le_bytes());
        wav[20..22].copy_from_slice(&3u16.to_le_bytes()); // IEEE float
        assert!(decode_wav_pcm16(&wav).unwrap_err().contains("编码格式"));
    }

    #[test]
    fn pcm16_le_unpack_and_odd_tail() {
        let bytes = [0xFFu8, 0xFF, 0x00, 0x80, 0x34]; // -1, -32768, 余 0x34
        let pcm = pcm16_le(&bytes);
        assert_eq!(pcm, vec![-1, -32768]);
        assert!(pcm16_le(&[]).is_empty());
        assert!(pcm16_le(&[0x01]).is_empty());
    }

    #[test]
    fn pcm16_le_roundtrip_values() {
        let pcm = sample_pcm(64);
        let mut bytes = Vec::new();
        for s in &pcm {
            bytes.extend_from_slice(&s.to_le_bytes());
        }
        assert_eq!(pcm16_le(&bytes), pcm);
    }
}
