//! 小智官方 OTA：拿 WebSocket 地址 + token，或者拿到 6 位激活码。
//!
//! 官方流程（`ota.cc`）：
//! 1. `POST {ota}` 带设备信息头与 JSON → 返回 `websocket{url,token}` 或 `activation{code,message}`
//! 2. 未绑定时轮询 `POST {ota}/activate`，**body 必须是 `{}`**（带 code 服务端会无条件回 200 假成功）
//! 3. HTTP 202 = 还在等用户输入；绑定生效后第 1 步会直接给 token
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
            if resp.status == 202 {
                // 仍在等用户输入，把上一次的激活码带回去让 UI 继续显示
                match parse(resp.text().as_str()) {
                    Some(ParsedOta::Activation { code, message, challenge }) => {
                        OtaOutcome::NeedActivation { code, message, challenge }
                    }
                    _ => OtaOutcome::NeedActivation {
                        code: String::new(),
                        message: "等待在 xiaozhi.me 输入激活码".into(),
                        challenge: String::new(),
                    },
                }
            } else {
                interpret(resp.status, &resp.text())
            }
        }
        Err(e) => OtaOutcome::Failed(format!("激活请求失败：{}", e)),
    }
}

fn interpret(status: u16, text: &str) -> OtaOutcome {
    if let Some(p) = parse(text) {
        match p {
            ParsedOta::Ws { url, token } => return OtaOutcome::Ok { ws_url: url, token },
            ParsedOta::Activation { code, message, challenge } => {
                return OtaOutcome::NeedActivation { code, message, challenge }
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
    let ws = v.get("websocket")?;
    Some(ParsedOta::Ws {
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
    })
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
            OtaOutcome::Failed(e) => panic!("OTA 失败：{}", e),
        }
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
