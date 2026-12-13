//! 小智官方 OTA：拿 WebSocket 地址 + token，或者拿到 6 位激活码。
//!
//! 官方流程（`ota.cc`）：
//! 1. `POST {ota}` 带设备信息头与 JSON → 返回 `websocket{url,token}` 或 `activation{code,message}`
//! 2. 未绑定时轮询 `POST {ota}/activate`，**body 必须是 `{}`**（带 code 服务端会无条件回 200 假成功）
//! 3. 激活端点的三种应答都要认：
//!    - `202 {"message":"Device activation timeout"}` → 还在等用户输入激活码
//!    - `200 {"message":"Device activated","device_id":123}` → **用户已经绑定成功**，
//!      这时不该报错，接着问 OTA 拿 token 就行（旧实现把它当「无法识别」直接失败）
//!    - `200 {"websocket":{...}}` → 直接可连
//!
//! 全部阻塞，调用方要在工作线程跑。

use serde_json::{json, Value};

use crate::net::http;

#[derive(Clone, Debug)]
pub struct DeviceInfo {
    /// 设备 MAC（小智服务端用它认设备）
    pub mac: String,
    /// 客户端 UUID
    pub client_id: String,
    pub version: String,
    pub board: String,
    pub language: String,
}

impl Default for DeviceInfo {
    fn default() -> Self {
        DeviceInfo {
            mac: "00:00:00:00:00:00".into(),
            client_id: String::new(),
            version: "1.0.0".into(),
            board: "XiaoZhi Speaker".into(),
            language: "zh-CN".into(),
        }
    }
}

impl DeviceInfo {
    /// OTA 请求体：字段照官方固件打，缺了服务端也宽容。
    pub fn body(&self) -> String {
        json!({
            "version": 2,
            "language": self.language,
            "mac_address": self.mac,
            "uuid": self.client_id,
            "application": { "name": "xiaozhi", "version": self.version },
            "board": {
                "type": "generic",
                "name": self.board,
                "manufacturer": "",
                "mac": self.mac
            },
            "protocol": { "features": { "mcp": true } }
        })
        .to_string()
    }

    pub fn headers(&self) -> Vec<(&'static str, String)> {
        vec![
            ("Content-Type", "application/json".into()),
            ("Accept", "application/json".into()),
            ("Accept-Language", self.language.clone()),
            ("Device-Id", self.mac.clone()),
            ("Client-Id", self.client_id.clone()),
            ("Activation-Version", "1".into()),
            ("User-Agent", format!("generic/{}", self.version)),
        ]
    }
}

#[derive(Clone, Debug, PartialEq)]
pub enum OtaOutcome {
    Ok { ws_url: String, token: String },
    NeedActivation { code: String, message: String, challenge: String },
    /// 服务端已认这台设备（绑定成功），但这一轮还没下发可用的 websocket。
    /// 调用方应当继续问 OTA，而不是把这句话当错误弹给用户。
    Activated { device_id: String, message: String },
    Failed(String),
}

/// 问一次 OTA。
pub fn fetch(ota_url: &str, info: &DeviceInfo, timeout_ms: u64) -> OtaOutcome {
    let body = info.body();
    let hdrs = info.headers();
    match http::post_json(ota_url, &hdrs, body.as_bytes(), timeout_ms) {
        Ok(resp) => interpret(resp.status, &resp.text()),
        Err(e) => OtaOutcome::Failed(format!("OTA 请求失败：{}", e)),
    }
}

/// 轮询一次激活状态（body 必须是 `{}`）。
pub fn activate(ota_url: &str, info: &DeviceInfo, timeout_ms: u64) -> OtaOutcome {
    let url = format!("{}/activate", ota_url.trim_end_matches('/'));
    let hdrs = info.headers();
    match http::post_json(&url, &hdrs, b"{}", timeout_ms) {
        Ok(resp) => {
            let text = resp.text();
            match resp.status {
                202 => {
                    // 仍在等用户输入：服务端的文案（"Device activation timeout"）翻成人话，
                    // 顺便把上一次的激活码带回去让 UI 继续显示
                    let server_msg = server_message(&text).unwrap_or_default();
                    let message = if server_msg.is_empty() {
                        "等待在 xiaozhi.me 输入激活码".to_string()
                    } else {
                        format!("等待在 xiaozhi.me 输入激活码（{}）", server_msg)
                    };
                    match parse(&text) {
                        Some(ParsedOta::Activation { code, .. }) => OtaOutcome::NeedActivation {
                            code,
                            message,
                            challenge: String::new(),
                        },
                        // 202 一律当「还没绑定」；码由上一轮 UI 保留
                        _ => OtaOutcome::NeedActivation {
                            code: String::new(),
                            message,
                            challenge: String::new(),
                        },
                    }
                }
                // 200 就是「服务端已认这台设备」：可能是 websocket，也可能是
                // {"message":"Device activated","device_id":...}——后者不是错误。
                200 => match parse(&text) {
                    Some(ParsedOta::Ws { url, token }) if usable_token(&token) => {
                        OtaOutcome::Ok { ws_url: url, token }
                    }
                    Some(ParsedOta::Activation { code, message, challenge }) => {
                        OtaOutcome::NeedActivation { code, message, challenge }
                    }
                    _ => OtaOutcome::Activated {
                        device_id: device_id_of(&text),
                        message: activated_message(&text),
                    },
                },
                other => interpret(other, &text),
            }
        }
        Err(e) => OtaOutcome::Failed(format!("激活请求失败：{}", e)),
    }
}

fn interpret(status: u16, text: &str) -> OtaOutcome {
    if let Some(p) = parse(text) {
        match p {
            ParsedOta::Ws { url, token } => {
                if usable_token(&token) {
                    return OtaOutcome::Ok { ws_url: url, token };
                }
                // 空 token / "test-token"：设备还没真正绑定，别拿它去握 WS
                return OtaOutcome::NeedActivation {
                    code: String::new(),
                    message: "设备还没绑定：请到 xiaozhi.me 添加这台设备".into(),
                    challenge: String::new(),
                };
            }
            ParsedOta::Activation { code, message, challenge } => {
                return OtaOutcome::NeedActivation { code, message, challenge }
            }
            ParsedOta::Activated { device_id, message } => {
                return OtaOutcome::Activated { device_id, message }
            }
        }
    }
    let hint = if text.trim().is_empty() {
        format!("HTTP {}", status)
    } else {
        // 服务端错误文案通常比状态码有用，截断避免把整页 HTML 塞进 UI
        let t: String = text.chars().take(120).collect();
        format!("HTTP {} {}", status, t)
    };
    OtaOutcome::Failed(format!("OTA 返回无法识别：{}", hint))
}

enum ParsedOta {
    Ws { url: String, token: String },
    Activation { code: String, message: String, challenge: String },
    Activated { device_id: String, message: String },
}

fn parse(text: &str) -> Option<ParsedOta> {
    let v: Value = serde_json::from_str(text).ok()?;
    if let Some(a) = v.get("activation") {
        return Some(ParsedOta::Activation {
            code: a.get("code").and_then(|x| x.as_str()).unwrap_or("").to_string(),
            message: a
                .get("message")
                .and_then(|x| x.as_str())
                .unwrap_or("")
                .to_string(),
            challenge: a
                .get("challenge")
                .and_then(|x| x.as_str())
                .unwrap_or("")
                .to_string(),
        });
    }
    if let Some(ws) = v.get("websocket") {
        return Some(ParsedOta::Ws {
            url: ws
                .get("url")
                .and_then(|x| x.as_str())
                .unwrap_or("")
                .to_string(),
            token: ws
                .get("token")
                .and_then(|x| x.as_str())
                .unwrap_or("")
                .to_string(),
        });
    }
    // 激活端点绑定成功的应答：{"message":"Device activated","device_id":3223992}
    let msg = v.get("message").and_then(|x| x.as_str()).unwrap_or("");
    if v.get("device_id").is_some() || is_activated_message(msg) {
        return Some(ParsedOta::Activated {
            device_id: device_id_of(text),
            message: msg.to_string(),
        });
    }
    None
}

/// 服务端下发的 token 能不能真的拿去握 WS。
fn usable_token(token: &str) -> bool {
    let t = token.trim();
    !t.is_empty() && !t.eq_ignore_ascii_case("test-token")
}

/// 「已激活」的多种文案（官方英文 + 中文部署）。
fn is_activated_message(msg: &str) -> bool {
    if msg.trim().is_empty() {
        return false;
    }
    let lower = msg.to_ascii_lowercase();
    if lower.contains("activation timeout")
        || lower.contains("not activated")
        || msg.contains("未激活")
        || msg.contains("等待激活")
    {
        return false;
    }
    lower.contains("activated") || msg.contains("已激活") || msg.contains("激活成功")
}

fn device_id_of(text: &str) -> String {
    serde_json::from_str::<Value>(text)
        .ok()
        .and_then(|v| v.get("device_id").map(|id| match id {
            Value::String(s) => s.clone(),
            Value::Number(n) => n.to_string(),
            _ => String::new(),
        }))
        .unwrap_or_default()
}

fn activated_message(text: &str) -> String {
    serde_json::from_str::<Value>(text)
        .ok()
        .and_then(|v| v.get("message").and_then(|x| x.as_str()).map(|s| s.to_string()))
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| "设备已激活".to_string())
}

/// 服务端的 `message` / `error` 文案（比 "HTTP 404" 有用得多）。
fn server_message(text: &str) -> Option<String> {
    let v: Value = serde_json::from_str(text).ok()?;
    for key in ["error", "message"] {
        if let Some(s) = v.get(key).and_then(|x| x.as_str()) {
            if !s.trim().is_empty() {
                return Some(s.trim().to_string());
            }
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn body_has_expected_fields() {
        let info = DeviceInfo {
            mac: "aa:bb:cc:dd:ee:ff".into(),
            client_id: "uuid-1".into(),
            ..DeviceInfo::default()
        };
        let v: Value = serde_json::from_str(&info.body()).unwrap();
        assert_eq!(v["version"], 2);
        assert_eq!(v["language"], "zh-CN");
        assert_eq!(v["mac_address"], "aa:bb:cc:dd:ee:ff");
        assert_eq!(v["uuid"], "uuid-1");
        assert_eq!(v["board"]["mac"], "aa:bb:cc:dd:ee:ff");
        assert_eq!(v["protocol"]["features"]["mcp"], true);
        let h = info.headers();
        assert!(h.iter().any(|(k, v)| *k == "Device-Id" && v == "aa:bb:cc:dd:ee:ff"));
        assert!(h.iter().any(|(k, v)| *k == "User-Agent" && v.starts_with("generic/")));
    }

    #[test]
    fn interpret_websocket() {
        let o = interpret(
            200,
            r#"{"websocket":{"url":"wss://api.tenclass.net/xiaozhi/v1/","token":"abc"}}"#,
        );
        assert_eq!(
            o,
            OtaOutcome::Ok {
                ws_url: "wss://api.tenclass.net/xiaozhi/v1/".into(),
                token: "abc".into()
            }
        );
    }

    #[test]
    fn interpret_activation() {
        let o = interpret(
            200,
            r#"{"activation":{"code":"123456","message":"请输入","challenge":"c"}}"#,
        );
        assert_eq!(
            o,
            OtaOutcome::NeedActivation {
                code: "123456".into(),
                message: "请输入".into(),
                challenge: "c".into()
            }
        );
    }

    /// 线上真实应答：用户在小智网页绑定成功后，`/activate` 回 200 这段 JSON。
    /// 旧实现把它当「OTA 返回无法识别」直接失败，用户看到红色报错。
    #[test]
    fn interpret_device_activated_is_not_error() {
        let o = interpret(200, r#"{"message":"Device activated","device_id":3223992}"#);
        match o {
            OtaOutcome::Activated { device_id, message } => {
                assert_eq!(device_id, "3223992");
                assert_eq!(message, "Device activated");
            }
            other => panic!("应识别为已激活：{:?}", other),
        }
    }

    #[test]
    fn interpret_device_activated_string_id() {
        let o = interpret(200, r#"{"message":"Device activated","device_id":"abc-1"}"#);
        assert!(matches!(o, OtaOutcome::Activated { device_id, .. } if device_id == "abc-1"));
    }

    #[test]
    fn interpret_activation_timeout_is_not_activated() {
        let o = interpret(202, r#"{"message":"Device activation timeout"}"#);
        match o {
            OtaOutcome::Failed(m) => assert!(m.contains("202") && m.contains("activation timeout")),
            other => panic!("{:?}", other),
        }
    }

    #[test]
    fn interpret_test_token_falls_back_to_activation() {
        let o = interpret(
            200,
            r#"{"websocket":{"url":"wss://x/xiaozhi/v1/","token":"test-token"}}"#,
        );
        assert!(matches!(o, OtaOutcome::NeedActivation { .. }), "{:?}", o);
    }

    #[test]
    fn interpret_error_keeps_hint() {
        match interpret(404, "not found") {
            OtaOutcome::Failed(m) => assert!(m.contains("404") && m.contains("not found")),
            other => panic!("{:?}", other),
        }
        match interpret(500, "") {
            OtaOutcome::Failed(m) => assert!(m.contains("500")),
            other => panic!("{:?}", other),
        }
    }

    #[test]
    fn usable_token_rejects_blank_and_test_token() {
        assert!(usable_token("e532f399-1221"));
        assert!(!usable_token("  "));
        assert!(!usable_token("test-token"));
        assert!(!usable_token("TEST-TOKEN"));
    }

    #[test]
    fn activated_message_matching() {
        assert!(is_activated_message("Device activated"));
        assert!(is_activated_message("设备已激活"));
        assert!(!is_activated_message("Device activation timeout"));
        assert!(!is_activated_message(""));
    }

    /// 真连官方 OTA（需要外网，默认 ignore）：
    /// 未绑定的设备应该拿到 activation 段（6 位激活码），而不是 websocket。
    #[test]
    #[ignore]
    fn live_ota_returns_activation_or_token() {
        let info = DeviceInfo {
            mac: "02:11:22:33:44:55".into(),
            client_id: "7b1e2f3a-4c5d-4e6f-8a9b-0c1d2e3f4a5b".into(),
            ..DeviceInfo::default()
        };
        let o = fetch("https://api.tenclass.net/xiaozhi/ota/", &info, 20000);
        match &o {
            OtaOutcome::NeedActivation { code, message, .. } => {
                println!("激活码={} 提示={}", code, message);
                assert_eq!(code.len(), 6, "激活码应为 6 位：{:?}", o);
            }
            OtaOutcome::Ok { ws_url, token } => {
                println!("直接给了地址 {} token_len={}", ws_url, token.len());
                assert!(ws_url.starts_with("ws"));
            }
            OtaOutcome::Activated { device_id, message } => {
                println!("已激活 id={} {}", device_id, message);
            }
            OtaOutcome::Failed(e) => panic!("OTA 失败：{}", e),
        }
    }

    /// 真连 `/activate`（默认 ignore）：新设备应当是 202 + "Device activation timeout"。
    #[test]
    #[ignore]
    fn live_activate_reports_pending() {
        let info = DeviceInfo {
            mac: "02:11:22:33:44:66".into(),
            client_id: "0c1d2e3f-4a5b-4c5d-8e6f-7a8b9c0d1e2f".into(),
            ..DeviceInfo::default()
        };
        let o = activate("https://api.tenclass.net/xiaozhi/ota/", &info, 20000);
        println!("activate => {:?}", o);
        assert!(matches!(o, OtaOutcome::NeedActivation { .. }), "{:?}", o);
    }

    #[test]
    fn activation_wins_over_websocket() {
        // 服务端同时给两段时以 activation 为准（官方固件也是先看它）
        let o = interpret(
            200,
            r#"{"activation":{"code":"1"},"websocket":{"url":"wss://x","token":"t"}}"#,
        );
        assert!(matches!(o, OtaOutcome::NeedActivation { .. }));
    }
}
