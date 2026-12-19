//! 小智官方 WebSocket 协议（Protocol-Version: 1）的 JSON 编解码。
//!
//! 只做字符串进出，不碰网络与线程，方便单测。所有解析都用 `opt*` 兜底，
//! 服务端字段变化时最多丢一条消息，不会把会话搞崩。

use serde_json::{json, Value};

pub const PROTOCOL_VERSION: u32 = 1;
/// 上行采样率：协议要求 16k 单声道，60ms 一帧（960 采样）。
pub const UPLOAD_SAMPLE_RATE: u32 = 16_000;
pub const FRAME_DURATION_MS: u32 = 60;
pub const UPLOAD_FRAME_SAMPLES: u32 = UPLOAD_SAMPLE_RATE * FRAME_DURATION_MS / 1000;
/// 下行默认采样率（服务端 hello 会再确认一次）。
pub const DEFAULT_DOWN_SAMPLE_RATE: u32 = 24_000;
pub const ABORT_WAKE_WORD: &str = "wake_word_detected";

fn quote(s: &str) -> String {
    serde_json::to_string(s).unwrap_or_else(|_| "\"\"".into())
}

pub fn hello() -> String {
    json!({
        "type": "hello",
        "version": PROTOCOL_VERSION,
        "transport": "websocket",
        "audio_params": {
            "format": "opus",
            "sample_rate": UPLOAD_SAMPLE_RATE,
            "channels": 1,
            "frame_duration": FRAME_DURATION_MS
        },
        "features": { "mcp": true, "mcp_20260728": true }
    })
    .to_string()
}

pub fn listen_start(mode: &str) -> String {
    let mode = if mode.is_empty() { "manual" } else { mode };
    format!(
        "{{\"session_id\":\"\",\"type\":\"listen\",\"state\":\"start\",\"mode\":{}}}",
        quote(mode)
    )
}

pub fn listen_stop() -> String {
    "{\"session_id\":\"\",\"type\":\"listen\",\"state\":\"stop\"}".to_string()
}

/// 端侧已识别出文本时，用 detect 告诉服务端（省掉云端 ASR）。
pub fn listen_detect(text: &str) -> String {
    format!(
        "{{\"session_id\":\"\",\"type\":\"listen\",\"state\":\"detect\",\"text\":{}}}",
        quote(text)
    )
}

pub fn abort(reason: &str) -> String {
    let reason = if reason.is_empty() { ABORT_WAKE_WORD } else { reason };
    format!("{{\"type\":\"abort\",\"reason\":{}}}", quote(reason))
}

pub fn mcp_envelope(session_id: &str, payload: Value) -> String {
    json!({
        "session_id": session_id,
        "type": "mcp",
        "payload": payload,
    })
    .to_string()
}

#[derive(Clone, Debug, PartialEq)]
pub enum ServerEvent {
    Hello {
        session_id: String,
        sample_rate: u32,
        frame_duration: u32,
    },
    Stt(String),
    TtsStart,
    TtsStop,
    TtsSentence(String),
    /// 一句话播报结束（服务端新增的事件，用于字幕换行/时间轴）
    TtsSentenceEnd,
    Llm {
        text: String,
        emotion: String,
    },
    Alert {
        status: String,
        message: String,
    },
    Mcp {
        session_id: String,
        payload: Value,
    },
    Goodbye,
    Unknown(String),
}

/// 解析一条文本帧。空串/坏 JSON 返回 Unknown。
pub fn parse(text: &str) -> ServerEvent {
    let v: Value = match serde_json::from_str(text) {
        Ok(v) => v,
        Err(_) => return ServerEvent::Unknown(String::new()),
    };
    let ty = v.get("type").and_then(|x| x.as_str()).unwrap_or("");
    match ty {
        "hello" => ServerEvent::Hello {
            session_id: v
                .get("session_id")
                .and_then(|x| x.as_str())
                .unwrap_or("")
                .to_string(),
            sample_rate: v
                .get("audio_params")
                .and_then(|a| a.get("sample_rate"))
                .and_then(|x| x.as_u64())
                .map(|x| x as u32)
                .filter(|x| *x >= 8000)
                .unwrap_or(DEFAULT_DOWN_SAMPLE_RATE),
            frame_duration: v
                .get("audio_params")
                .and_then(|a| a.get("frame_duration"))
                .and_then(|x| x.as_u64())
                .map(|x| x as u32)
                .unwrap_or(FRAME_DURATION_MS),
        },
        "stt" => ServerEvent::Stt(
            v.get("text").and_then(|x| x.as_str()).unwrap_or("").to_string(),
        ),
        "tts" => {
            let state = v.get("state").and_then(|x| x.as_str()).unwrap_or("");
            let text = v.get("text").and_then(|x| x.as_str()).unwrap_or("").to_string();
            match state {
                "start" => ServerEvent::TtsStart,
                "stop" => ServerEvent::TtsStop,
                "sentence_start" => ServerEvent::TtsSentence(text),
                "sentence_end" => ServerEvent::TtsSentenceEnd,
                _ => ServerEvent::Unknown(format!("tts:{}", state)),
            }
        }
        "llm" => ServerEvent::Llm {
            text: v.get("text").and_then(|x| x.as_str()).unwrap_or("").to_string(),
            emotion: v
                .get("emotion")
                .and_then(|x| x.as_str())
                .unwrap_or("")
                .to_string(),
        },
        "alert" => ServerEvent::Alert {
            status: v.get("status").and_then(|x| x.as_str()).unwrap_or("").to_string(),
            message: v.get("message").and_then(|x| x.as_str()).unwrap_or("").to_string(),
        },
        "mcp" => ServerEvent::Mcp {
            session_id: v
                .get("session_id")
                .and_then(|x| x.as_str())
                .unwrap_or("")
                .to_string(),
            payload: v.get("payload").cloned().unwrap_or(Value::Null),
        },
        "goodbye" => ServerEvent::Goodbye,
        other => ServerEvent::Unknown(other.to_string()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hello_has_required_fields() {
        let v: Value = serde_json::from_str(&hello()).unwrap();
        assert_eq!(v["type"], "hello");
        assert_eq!(v["version"], 1);
        assert_eq!(v["transport"], "websocket");
        assert_eq!(v["audio_params"]["format"], "opus");
        assert_eq!(v["audio_params"]["sample_rate"], 16000);
        assert_eq!(v["audio_params"]["frame_duration"], 60);
    }

    #[test]
    fn detect_escapes_text() {
        let s = listen_detect("你好\"小智\"\n");
        let v: Value = serde_json::from_str(&s).unwrap();
        assert_eq!(v["type"], "listen");
        assert_eq!(v["state"], "detect");
        assert_eq!(v["text"], "你好\"小智\"\n");
    }

    #[test]
    fn listen_and_abort() {
        let v: Value = serde_json::from_str(&listen_start("auto")).unwrap();
        assert_eq!(v["state"], "start");
        assert_eq!(v["mode"], "auto");
        let v2: Value = serde_json::from_str(&listen_start("")).unwrap();
        assert_eq!(v2["mode"], "manual");
        let v3: Value = serde_json::from_str(&listen_stop()).unwrap();
        assert_eq!(v3["state"], "stop");
        let v4: Value = serde_json::from_str(&abort("")).unwrap();
        assert_eq!(v4["reason"], "wake_word_detected");
    }

    #[test]
    fn parses_server_events() {
        assert!(matches!(
            parse(r#"{"type":"hello","session_id":"s1","transport":"websocket","audio_params":{"sample_rate":24000,"frame_duration":60}}"#),
            ServerEvent::Hello { sample_rate: 24000, .. }
        ));
        assert_eq!(parse(r#"{"type":"stt","text":"今天天气"}"#), ServerEvent::Stt("今天天气".into()));
        assert_eq!(parse(r#"{"type":"tts","state":"start"}"#), ServerEvent::TtsStart);
        assert_eq!(parse(r#"{"type":"tts","state":"stop"}"#), ServerEvent::TtsStop);
        assert_eq!(
            parse(r#"{"type":"tts","state":"sentence_start","text":"北京晴"}"#),
            ServerEvent::TtsSentence("北京晴".into())
        );
        assert_eq!(
            parse(r#"{"type":"tts","state":"sentence_end","text":"北京晴。"}"#),
            ServerEvent::TtsSentenceEnd
        );
        assert_eq!(
            parse(r#"{"type":"llm","emotion":"happy","text":"😊"}"#),
            ServerEvent::Llm { text: "😊".into(), emotion: "happy".into() }
        );
        assert_eq!(parse(r#"{"type":"goodbye"}"#), ServerEvent::Goodbye);
        assert!(matches!(parse(r#"{"type":"mcp","session_id":"s1","payload":{"jsonrpc":"2.0"}}"#), ServerEvent::Mcp { .. }));
    }

    #[test]
    fn hello_defaults_sample_rate() {
        assert!(matches!(
            parse(r#"{"type":"hello"}"#),
            ServerEvent::Hello { sample_rate: 24000, .. }
        ));
    }

    #[test]
    fn bad_json_is_unknown() {
        assert!(matches!(parse("not json"), ServerEvent::Unknown(_)));
        assert!(matches!(parse(""), ServerEvent::Unknown(_)));
        assert!(matches!(parse(r#"{"type":"whatever"}"#), ServerEvent::Unknown(ref s) if s == "whatever"));
    }
}
