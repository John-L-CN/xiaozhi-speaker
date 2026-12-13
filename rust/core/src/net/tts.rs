//! TTS：OpenAI 兼容 `POST {endpoint}/audio/speech`。
//!
//! 请求 `response_format: pcm` + `sample_rate: 24000`；不同实现返回的可能是
//! **裸 PCM16LE** 也可能是 **WAV**，两种都要吃下，采样率以实际为准。

use crate::net::http;
use crate::net::sse;
use crate::net::wav;
use serde_json::json;

/// 单次合成的文本上限（超过截断，防止一次请求过长）。
pub const MAX_INPUT_CHARS: usize = 800;

/// 裸 PCM 响应的默认采样率。
const RAW_PCM_SAMPLE_RATE: u32 = 24_000;

/// 请求里声明的采样率。
const REQUEST_SAMPLE_RATE: u32 = 24_000;

/// TTS 配置（字段与 `docs/CONFIG.md` 的 `tts` 段一致）。
#[derive(Clone, Debug)]
pub struct TtsConfig {
    pub endpoint: String,
    pub api_key: String,
    pub model: String,
    pub voice: String,
    pub speed: f32,
    pub timeout_ms: u64,
}

impl Default for TtsConfig {
    fn default() -> Self {
        Self {
            endpoint: String::new(),
            api_key: String::new(),
            model: "tts-1".to_string(),
            voice: "alloy".to_string(),
            speed: 1.0,
            timeout_ms: 60_000,
        }
    }
}

/// 合成结果。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TtsPcm {
    pub sample_rate: u32,
    pub pcm: Vec<i16>,
}

/// `{endpoint}/audio/speech`（已含该路径则直接用）。
fn speech_url(endpoint: &str) -> String {
    http::join_api_path(endpoint, "/audio/speech")
}

/// 截断到 [`MAX_INPUT_CHARS`] 个字符（按 `char` 边界，不会切坏中文）。
fn truncate_input(text: &str) -> String {
    let t = text.trim();
    if t.chars().count() <= MAX_INPUT_CHARS {
        return t.to_string();
    }
    t.chars().take(MAX_INPUT_CHARS).collect()
}

/// 组装请求体。
fn build_body(cfg: &TtsConfig, input: &str) -> serde_json::Value {
    let model = if cfg.model.trim().is_empty() {
        "tts-1"
    } else {
        cfg.model.trim()
    };
    let voice = if cfg.voice.trim().is_empty() {
        "alloy"
    } else {
        cfg.voice.trim()
    };
    let speed = if cfg.speed <= 0.0 { 1.0 } else { cfg.speed };
    json!({
        "model": model,
        "voice": voice,
        "input": input,
        "speed": speed,
        "response_format": "pcm",
        "sample_rate": REQUEST_SAMPLE_RATE,
    })
}

/// 按响应头字节判断是 WAV 还是裸 PCM，并解出 (采样率, pcm)。
fn decode_audio(body: &[u8]) -> Result<TtsPcm, String> {
    if body.is_empty() {
        return Err("语音合成返回空音频".to_string());
    }
    if body.len() >= 4 && &body[0..4] == b"RIFF" {
        let (rate, pcm) = wav::decode_wav_pcm16(body)?;
        if pcm.is_empty() {
            return Err("语音合成返回空音频".to_string());
        }
        return Ok(TtsPcm {
            sample_rate: if rate == 0 { RAW_PCM_SAMPLE_RATE } else { rate },
            pcm,
        });
    }
    let pcm = wav::pcm16_le(body);
    if pcm.is_empty() {
        return Err("语音合成返回空音频".to_string());
    }
    Ok(TtsPcm {
        sample_rate: RAW_PCM_SAMPLE_RATE,
        pcm,
    })
}

/// 合成语音。返回的 PCM 是 16bit 单声道，采样率见 `TtsPcm::sample_rate`。
pub fn synthesize(cfg: &TtsConfig, text: &str) -> Result<TtsPcm, String> {
    let endpoint = cfg.endpoint.trim();
    if endpoint.is_empty() {
        return Err("未配置语音合成服务地址".to_string());
    }
    let input = truncate_input(text);
    if input.is_empty() {
        return Err("没有要合成的文本".to_string());
    }

    let url = speech_url(endpoint);
    let body = serde_json::to_vec(&build_body(cfg, &input))
        .map_err(|e| format!("请求体序列化失败：{}", e))?;

    let mut headers: Vec<(&str, String)> = vec![("Accept", "audio/pcm".to_string())];
    if !cfg.api_key.trim().is_empty() {
        headers.push((
            "Authorization",
            format!("Bearer {}", cfg.api_key.trim()),
        ));
    }

    let resp = http::post_json(&url, &headers, &body, cfg.timeout_ms.max(1))?;

    if resp.status >= 400 {
        let msg = resp
            .text()
            .lines()
            .find_map(sse::chat_error)
            .unwrap_or_else(|| format!("HTTP {}", resp.status));
        return Err(format!("语音合成失败：{}", msg));
    }

    decode_audio(&resp.body)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cfg() -> TtsConfig {
        TtsConfig {
            endpoint: "https://api.x.com/v1".to_string(),
            api_key: "sk-test".to_string(),
            ..Default::default()
        }
    }

    #[test]
    fn defaults_match_contract() {
        let c = TtsConfig::default();
        assert_eq!(c.endpoint, "");
        assert_eq!(c.api_key, "");
        assert_eq!(c.model, "tts-1");
        assert_eq!(c.voice, "alloy");
        assert!((c.speed - 1.0).abs() < 1e-6);
        assert_eq!(c.timeout_ms, 60_000);
    }

    #[test]
    fn url_join() {
        assert_eq!(
            speech_url("https://api.x.com/v1"),
            "https://api.x.com/v1/audio/speech"
        );
        assert_eq!(
            speech_url("https://api.x.com/v1/"),
            "https://api.x.com/v1/audio/speech"
        );
        assert_eq!(
            speech_url("https://api.x.com/v1/audio/speech"),
            "https://api.x.com/v1/audio/speech"
        );
    }

    #[test]
    fn body_shape() {
        let v = build_body(&cfg(), "你好");
        assert_eq!(v["model"], "tts-1");
        assert_eq!(v["voice"], "alloy");
        assert_eq!(v["input"], "你好");
        assert_eq!(v["speed"], 1.0);
        assert_eq!(v["response_format"], "pcm");
        assert_eq!(v["sample_rate"], 24000);
    }

    #[test]
    fn body_falls_back_for_empty_fields() {
        let c = TtsConfig {
            model: " ".to_string(),
            voice: "".to_string(),
            speed: 0.0,
            ..Default::default()
        };
        let v = build_body(&c, "x");
        assert_eq!(v["model"], "tts-1");
        assert_eq!(v["voice"], "alloy");
        assert_eq!(v["speed"], 1.0);
    }

    #[test]
    fn truncation_is_char_based_and_caps_at_800() {
        let long: String = "汉".repeat(1000);
        let t = truncate_input(&long);
        assert_eq!(t.chars().count(), MAX_INPUT_CHARS);
        assert_eq!(t.chars().next().unwrap(), '汉');

        let short = truncate_input("  短句  ");
        assert_eq!(short, "短句");

        // 恰好 800 不截断
        let exact: String = "a".repeat(800);
        assert_eq!(truncate_input(&exact).len(), 800);
    }

    #[test]
    fn raw_pcm_is_decoded_at_24k() {
        let bytes = [0x01u8, 0x00, 0xFF, 0xFF]; // 1, -1
        let got = decode_audio(&bytes).unwrap();
        assert_eq!(got.sample_rate, 24_000);
        assert_eq!(got.pcm, vec![1, -1]);
    }

    #[test]
    fn wav_response_keeps_its_sample_rate() {
        let pcm = vec![10i16, -20, 30];
        let wav_bytes = wav::encode_wav_pcm16(&pcm, 44_100, 1);
        let got = decode_audio(&wav_bytes).unwrap();
        assert_eq!(got.sample_rate, 44_100);
        assert_eq!(got.pcm, pcm);
    }

    #[test]
    fn empty_audio_is_error() {
        assert!(decode_audio(&[]).unwrap_err().contains("空音频"));
        // 只有一个字节：解不出采样点
        assert!(decode_audio(&[0x00]).unwrap_err().contains("空音频"));
    }

    #[test]
    fn guard_clauses_before_network() {
        let c = TtsConfig::default();
        assert!(synthesize(&c, "你好").unwrap_err().contains("未配置"));
        let c2 = cfg();
        assert!(synthesize(&c2, "   ").unwrap_err().contains("没有要合成"));
    }
}
