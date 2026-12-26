//! ASR：OpenAI 兼容 `POST {endpoint}/audio/transcriptions`（multipart）。
//!
//! 输入固定是 16 kHz / 单声道 / i16，直接封 WAV 上传，不需要 base64、不需要 multipart 库。

use crate::net::http;
use crate::net::sse;
use crate::net::wav;

/// ASR 服务配置（字段与 `docs/CONFIG.md` 的 `asr` 段一致）。
#[derive(Clone, Debug)]
pub struct AsrConfig {
    pub endpoint: String,
    pub api_key: String,
    pub model: String,
    pub language: String,
    pub timeout_ms: u64,
}

impl Default for AsrConfig {
    fn default() -> Self {
        Self {
            endpoint: String::new(),
            api_key: String::new(),
            model: "whisper-1".to_string(),
            language: "zh".to_string(),
            timeout_ms: 60_000,
        }
    }
}

/// 完整转写接口地址：endpoint 已含该路径就直接用，否则拼接（容忍尾部斜杠）。
fn transcriptions_url(endpoint: &str) -> String {
    http::join_api_path(endpoint, "/audio/transcriptions")
}

/// 上传的 WAV 文件名（服务端靠扩展名判类型）。
const UPLOAD_FILENAME: &str = "audio.wav";

/// 把 16k 单声道 PCM 交给 ASR，返回识别文本。
pub fn transcribe(cfg: &AsrConfig, pcm: &[i16], sample_rate: u32) -> Result<String, String> {
    let endpoint = cfg.endpoint.trim();
    if endpoint.is_empty() {
        return Err("未配置语音识别服务地址".to_string());
    }
    if pcm.is_empty() {
        return Err("没有识别到语音".to_string());
    }

    let url = transcriptions_url(endpoint);
    let rate = if sample_rate == 0 { 16_000 } else { sample_rate };
    let wav_bytes = wav::encode_wav_pcm16(pcm, rate, 1);

    let model = if cfg.model.trim().is_empty() {
        "whisper-1"
    } else {
        cfg.model.trim()
    };
    let mut fields: Vec<(&str, String)> = vec![
        ("model", model.to_string()),
        ("response_format", "json".to_string()),
    ];
    let language = cfg.language.trim();
    if !language.is_empty() {
        fields.push(("language", language.to_string()));
    }

    let mut headers: Vec<(&str, String)> = Vec::new();
    if !cfg.api_key.trim().is_empty() {
        headers.push((
            "Authorization",
            format!("Bearer {}", cfg.api_key.trim()),
        ));
    }

    let resp = http::post_multipart(
        &url,
        &headers,
        &fields,
        Some(("file", UPLOAD_FILENAME, &wav_bytes)),
        cfg.timeout_ms.max(1),
    )?;

    if resp.status >= 400 {
        let msg = resp
            .text()
            .lines()
            .find_map(sse::chat_error)
            .unwrap_or_else(|| format!("HTTP {}", resp.status));
        return Err(format!("语音识别失败：{}", msg));
    }

    let json = resp.json().map_err(|e| format!("语音识别失败：{}", e))?;
    let text = extract_text(&json)
        .ok_or_else(|| "没有识别到语音".to_string())?
        .trim()
        .to_string();

    if text.is_empty() {
        return Err("没有识别到语音".to_string());
    }
    Ok(text)
}

/// 优先取顶层 `text`，兼容 `{"results":[{"text":...}]}` 与 `{"transcript":...}`。
fn extract_text(v: &serde_json::Value) -> Option<String> {
    if let Some(t) = v.get("text").and_then(|t| t.as_str()) {
        return Some(t.to_string());
    }
    if let Some(t) = v.get("transcript").and_then(|t| t.as_str()) {
        return Some(t.to_string());
    }
    v.get("results")
        .and_then(|r| r.as_array())
        .and_then(|a| a.first())
        .and_then(|first| first.get("text"))
        .and_then(|t| t.as_str())
        .map(|t| t.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn defaults_match_config_contract() {
        let c = AsrConfig::default();
        assert_eq!(c.endpoint, "");
        assert_eq!(c.api_key, "");
        assert_eq!(c.model, "whisper-1");
        assert_eq!(c.language, "zh");
        assert_eq!(c.timeout_ms, 60_000);
    }

    #[test]
    fn url_join_handles_trailing_slash_and_existing_path() {
        assert_eq!(
            transcriptions_url("https://api.x.com/v1"),
            "https://api.x.com/v1/audio/transcriptions"
        );
        assert_eq!(
            transcriptions_url("https://api.x.com/v1/"),
            "https://api.x.com/v1/audio/transcriptions"
        );
        assert_eq!(
            transcriptions_url("https://api.x.com/v1/audio/transcriptions"),
            "https://api.x.com/v1/audio/transcriptions"
        );
        assert_eq!(
            transcriptions_url("https://api.x.com/v1/audio/transcriptions/"),
            "https://api.x.com/v1/audio/transcriptions"
        );
    }

    #[test]
    fn extract_text_prefers_top_level() {
        let v: serde_json::Value = serde_json::from_str(r#"{"text":"你好"}"#).unwrap();
        assert_eq!(extract_text(&v).as_deref(), Some("你好"));
        let v2: serde_json::Value =
            serde_json::from_str(r#"{"results":[{"text":"嵌套文本"}]}"#).unwrap();
        assert_eq!(extract_text(&v2).as_deref(), Some("嵌套文本"));
        let v3: serde_json::Value = serde_json::from_str(r#"{"results":[]}"#).unwrap();
        assert_eq!(extract_text(&v3), None);
    }

    #[test]
    fn empty_audio_is_rejected_before_network() {
        let cfg = AsrConfig {
            endpoint: "https://api.x.com/v1".to_string(),
            ..Default::default()
        };
        // pcm 为空：不发请求，直接中文错误
        assert_eq!(
            transcribe(&cfg, &[], 16_000).unwrap_err(),
            "没有识别到语音"
        );
    }

    #[test]
    fn missing_endpoint_is_rejected() {
        let cfg = AsrConfig::default();
        assert!(transcribe(&cfg, &[0i16; 160], 16_000)
            .unwrap_err()
            .contains("未配置"));
    }

    #[test]
    fn slow_upload_returns_within_configured_budget() {
        use std::io::Write;
        use std::net::TcpListener;
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let srv = std::thread::spawn(move || {
            if let Ok((mut s, _)) = listener.accept() {
                std::thread::sleep(std::time::Duration::from_millis(1200));
                let _ = s.write_all(b"HTTP/1.1 200 OK
Content-Type: application/json
Content-Length: 12
Connection: close

{\"text\":\"\"}");
            }
        });
        let cfg = AsrConfig {
            endpoint: format!("http://{}/v1", addr),
            timeout_ms: 150,
            ..AsrConfig::default()
        };
        let started = std::time::Instant::now();
        let res = transcribe(&cfg, &[0i16; 1600], 16_000);
        assert!(res.is_err(), "慢上传应在预算内失败");
        assert!(started.elapsed() < std::time::Duration::from_millis(900));
        let _ = srv.join();
    }
}
