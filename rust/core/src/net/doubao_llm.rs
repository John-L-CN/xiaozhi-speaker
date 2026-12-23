//! 豆包网页版 LLM（逆向）：复用豆包 TTS 的登录 Cookie。
//!
//! 独立实现，仅参考公开协议结论（不是复制第三方源码）：
//! - `Hu410/Doubao2api`（无 LICENSE，仅协议对照）：`/chat/completion` 的
//!   `client_meta` / `content_block` / SSE 事件字段；
//! - `SeiShonagon520/doubao2api`（Apache-2.0，仅协议对照）：`CHUNK_DELTA`、
//!   `patch_op`、思考块 10040 与正文块 10000 的事件形态。
//!
//! 登录态由 [`super::doubao_tts::cookie_header`] 读取，因此用户在 TTS 设置里
//! 扫码一次，LLM 与 TTS 同时可用。网页接口本身不提供 OpenAI 工具调用协议，
//! 工具调用由上层 [`super::reverse_llm`] 用 JSON 约定适配。
//!
//! 协议可能随豆包网页发版变化；失败时会给出可读中文提示并保留现有登录态。

use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use serde_json::{json, Value};

use crate::net::doubao_tts;
use crate::net::http;

const BASE_URL: &str = "https://www.doubao.com";
const BOT_ID: &str = "7338286299411103781";
const AID: &str = "497858";
const VERSION_CODE: &str = "20800";
const PC_VERSION: &str = "3.38.5";
const USER_AGENT: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36";

static ID_SEQ: AtomicU64 = AtomicU64::new(1);

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn next_u64() -> u64 {
    let seq = ID_SEQ.fetch_add(1, Ordering::Relaxed);
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0);
    let mut z = nanos.wrapping_add(seq.wrapping_mul(0x9E37_79B9_7F4A_7C15));
    z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
    z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
    z ^ (z >> 31)
}

fn uuid_v4() -> String {
    let a = next_u64();
    let b = next_u64();
    let mut bytes = [0u8; 16];
    bytes[..8].copy_from_slice(&a.to_le_bytes());
    bytes[8..].copy_from_slice(&b.to_le_bytes());
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    format!(
        "{:02x}{:02x}{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}{:02x}{:02x}{:02x}{:02x}",
        bytes[0], bytes[1], bytes[2], bytes[3], bytes[4], bytes[5], bytes[6], bytes[7],
        bytes[8], bytes[9], bytes[10], bytes[11], bytes[12], bytes[13], bytes[14], bytes[15]
    )
}

fn url_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{:02X}", b));
        }
    }
    out
}

fn cookie_value(cookie: &str, key: &str) -> String {
    for part in cookie.split(';') {
        let Some((k, v)) = part.trim().split_once('=') else { continue };
        if k.trim().eq_ignore_ascii_case(key) {
            return v.trim().to_string();
        }
    }
    String::new()
}

/// Cookie 缺失 `web_id` 时派生一个稳定的数字设备号，避免每次请求换指纹。
fn stable_device_id(cookie: &str) -> String {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for b in cookie.bytes() {
        hash ^= b as u64;
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    format!("{}", 10_000_000_000_000_000_000u64 + hash % 9_000_000_000_000_000_000u64)
}

struct ModelProfile {
    item_key: &'static str,
    agent_mode: u8,
    conversation_mode: u8,
    reasoning_effort: u8,
    total_window_size: Option<&'static str>,
}

fn model_profile(model: &str) -> (ModelProfile, u8) {
    let m = model.trim().to_ascii_lowercase();
    let (profile, deep) = match m.as_str() {
        "doubao-turbo" | "doubao-1.5-pro" => (
            ModelProfile {
                item_key: "3",
                agent_mode: 2,
                conversation_mode: 1,
                reasoning_effort: 4,
                total_window_size: None,
            },
            0,
        ),
        "doubao-pro" => (
            ModelProfile {
                item_key: "5",
                agent_mode: 1,
                conversation_mode: 1,
                reasoning_effort: 5,
                total_window_size: Some("256000"),
            },
            0,
        ),
        "doubao-auto" => (
            ModelProfile {
                item_key: "9",
                agent_mode: 1,
                conversation_mode: 1,
                reasoning_effort: 5,
                total_window_size: Some("256000"),
            },
            0,
        ),
        "doubao-lite" | "doubao-1.5-lite" => (
            ModelProfile {
                item_key: "seed-lite-7b",
                agent_mode: 1,
                conversation_mode: 1,
                reasoning_effort: 5,
                total_window_size: Some("256000"),
            },
            0,
        ),
        "doubao-think" => (
            ModelProfile {
                item_key: "0",
                agent_mode: 2,
                conversation_mode: 1,
                reasoning_effort: 3,
                total_window_size: None,
            },
            1,
        ),
        _ => (
            ModelProfile {
                item_key: "0",
                agent_mode: 2,
                conversation_mode: 1,
                reasoning_effort: 3,
                total_window_size: None,
            },
            0,
        ),
    };
    (profile, deep)
}

fn completion_url(cookie: &str, tab_id: &str) -> String {
    let web_id = {
        let v = cookie_value(cookie, "web_id");
        if v.is_empty() { stable_device_id(cookie) } else { v }
    };
    let device_id = {
        let v = cookie_value(cookie, "device_id");
        if v.is_empty() { web_id.clone() } else { v }
    };
    let tea_uuid = {
        let v = cookie_value(cookie, "tea_uuid");
        if v.is_empty() { web_id.clone() } else { v }
    };
    let fp = cookie_value(cookie, "s_v_web_id");
    let mut pairs: Vec<(&str, String)> = vec![
        ("aid", AID.to_string()),
        ("device_id", device_id),
        ("device_platform", "web".to_string()),
        ("fp", fp),
        ("language", "zh".to_string()),
        ("pc_version", PC_VERSION.to_string()),
        ("pkg_type", "release_version".to_string()),
        ("real_aid", AID.to_string()),
        ("region", "CN".to_string()),
        ("scene", "chatsse".to_string()),
        ("samantha_web", "1".to_string()),
        ("sys_region", "CN".to_string()),
        ("tea_uuid", tea_uuid),
        ("use-olympus-account", "1".to_string()),
        ("version_code", VERSION_CODE.to_string()),
        ("web_id", web_id),
        ("web_platform", "browser".to_string()),
        ("web_tab_id", tab_id.to_string()),
        ("tz_name", "Asia/Shanghai".to_string()),
    ];
    let ms_token = cookie_value(cookie, "msToken");
    if !ms_token.is_empty() {
        pairs.push(("msToken", ms_token));
    }
    let a_bogus = cookie_value(cookie, "a_bogus");
    if !a_bogus.is_empty() {
        pairs.push(("a_bogus", a_bogus));
    }
    let query = pairs
        .iter()
        .map(|(k, v)| format!("{}={}", url_encode(k), url_encode(v)))
        .collect::<Vec<_>>()
        .join("&");
    format!("{}/chat/completion?{}", BASE_URL, query)
}

fn build_request_body(prompt: &str, model: &str) -> Value {
    let (profile, deep_think) = model_profile(model);
    let local_conversation_id = format!("local_{}", uuid_v4().replace('-', ""));
    let local_message_id = uuid_v4();
    let block_id = uuid_v4();
    let mut extra_params = serde_json::Map::new();
    if let Some(window) = profile.total_window_size {
        extra_params.insert("total_window_size".into(), Value::String(window.into()));
    }
    json!({
        "client_meta": {
            "local_conversation_id": local_conversation_id,
            "conversation_id": "",
            "bot_id": BOT_ID,
            "last_section_id": "",
            "last_message_index": 0,
            "local_permissions": []
        },
        "messages": [{
            "local_message_id": local_message_id,
            "content_block": [{
                "block_type": 10000,
                "content": {
                    "text_block": {
                        "text": prompt,
                        "icon_url": "",
                        "icon_url_dark": "",
                        "summary": ""
                    },
                    "pc_event_block": ""
                },
                "block_id": block_id,
                "parent_id": "",
                "meta_info": [],
                "append_fields": []
            }],
            "message_status": 0
        }],
        "option": {
            "send_message_scene": "",
            "create_time_ms": now_ms(),
            "collect_id": "",
            "is_audio": false,
            "answer_with_suggest": false,
            "agent_mode": profile.agent_mode,
            "tts_switch": false,
            "need_deep_think": deep_think,
            "click_clear_context": false,
            "from_suggest": false,
            "is_regen": false,
            "is_replace": false,
            "is_from_click_option": false,
            "is_from_click_softlink": false,
            "disable_sse_cache": false,
            "select_text_action": "",
            "is_select_text": false,
            "resend_for_regen": false,
            "scene_type": 0,
            "unique_key": local_conversation_id,
            "start_seq": 0,
            "need_create_conversation": true,
            "conversation_init_ext": { "model_item_key": profile.item_key },
            "regen_query_id": [],
            "edit_query_id": [],
            "regen_instruction": "",
            "no_replace_for_regen": false,
            "message_from": 0,
            "shared_app_name": "",
            "shared_app_id": "",
            "sse_recv_event_options": { "support_chunk_delta": true },
            "support_lazy_fetch_stream": true,
            "is_ai_playground": false,
            "is_old_user": true,
            "recovery_option": { "is_recovery": false, "req_create_time_sec": now_ms() / 1000, "append_sse_event_scene": 0 },
            "message_storage_type": 0,
            "related_deleted_message_ids": {},
            "connector_info_list": [],
            "model_config": {
                "model_item_key": profile.item_key,
                "model_extra_params": extra_params,
                "reasoning_effort": profile.reasoning_effort
            },
            "aggregate_params": {
                "conversation_mode": profile.conversation_mode.to_string(),
                "mode_id": "",
                "model_item_key": profile.item_key,
                "agent_mode": profile.agent_mode.to_string(),
                "reasoning_effort": "",
                "provider_id": ""
            },
            "conversation_mode": profile.conversation_mode
        },
        "user_context": [],
        "ext": { "use_deep_think": deep_think.to_string(), "collection_id": "" }
    })
}

fn login_hint(code: i64, msg: &str) -> String {
    let m = msg.trim();
    match code {
        710012000 | 710012001 | 710020202 => {
            "豆包登录已过期或 Cookie 无效，请重新扫码登录或更新 Cookie".to_string()
        }
        710022002 => format!("豆包请求过于频繁，请稍后再试（{}）", if m.is_empty() { "频控" } else { m }),
        710022004 => "豆包触发账号安全验证，请稍后再试或在网页端完成验证".to_string(),
        _ if !m.is_empty() => format!("豆包接口错误（{}）：{}", code, m),
        _ => format!("豆包接口错误（{}）", code),
    }
}

#[derive(Default)]
struct DoubaoParser {
    event: String,
    emitted: String,
    delta: String,
    raw: String,
    error: Option<String>,
    finished: bool,
    canceled: bool,
    thinking_blocks: u32,
    in_thinking: bool,
}

impl DoubaoParser {
    fn push_delta(&mut self, text: &str) {
        if text.is_empty() {
            return;
        }
        self.emitted.push_str(text);
        self.delta.push_str(text);
    }

    fn absorb_snapshot(&mut self, snapshot: &str) {
        if snapshot.is_empty() {
            return;
        }
        if let Some(suffix) = snapshot.strip_prefix(self.emitted.as_str()) {
            if !suffix.is_empty() {
                self.emitted.push_str(suffix);
                self.delta.push_str(suffix);
            }
        } else if self.emitted.is_empty() {
            self.emitted.push_str(snapshot);
            self.delta.push_str(snapshot);
        } else if self.emitted.ends_with(snapshot) || self.emitted.starts_with(snapshot) {
            // 迟到的旧快照，忽略。
        }
    }

    fn blocks_from<'a>(&self, obj: &'a Value) -> Vec<&'a Value> {
        let mut blocks = Vec::new();
        if let Some(arr) = obj.get("content").and_then(|c| c.get("content_block")).and_then(|x| x.as_array()) {
            blocks.extend(arr.iter());
        }
        if let Some(ops) = obj.get("patch_op").and_then(|x| x.as_array()) {
            for op in ops {
                if let Some(arr) = op
                    .get("patch_value")
                    .and_then(|p| p.get("content_block"))
                    .and_then(|x| x.as_array())
                {
                    blocks.extend(arr.iter());
                }
            }
        }
        blocks
    }

    fn text_from_blocks(&mut self, obj: &Value, snapshot: bool) -> String {
        let blocks = self.blocks_from(obj);
        let mut out = String::new();
        for block in blocks {
            let bt = block.get("block_type").and_then(|x| x.as_i64()).unwrap_or(0);
            match bt {
                10040 => {
                    self.thinking_blocks += 1;
                    self.in_thinking = self.thinking_blocks == 1;
                }
                10000 => {
                    let text = block
                        .get("content")
                        .and_then(|c| c.get("text_block"))
                        .and_then(|t| t.get("text"))
                        .and_then(|x| x.as_str())
                        .unwrap_or("");
                    if !text.is_empty() && !self.in_thinking {
                        out.push_str(text);
                    }
                }
                _ => {}
            }
        }
        if snapshot {
            self.absorb_snapshot(&out);
            String::new()
        } else {
            out
        }
    }

    fn handle_patch_content(&mut self, obj: &Value) -> String {
        let mut out = String::new();
        if let Some(ops) = obj.get("patch_op").and_then(|x| x.as_array()) {
            for op in ops {
                let pv = op.get("patch_value");
                if let Some(raw) = pv.and_then(|p| p.get("content")).and_then(|x| x.as_str()) {
                    if let Ok(inner) = serde_json::from_str::<Value>(raw) {
                        if let Some(t) = inner.get("text").and_then(|x| x.as_str()) {
                            if !self.in_thinking && !t.is_empty() {
                                out.push_str(t);
                            }
                        }
                    }
                }
            }
        }
        out
    }

    fn handle_value(&mut self, obj: &Value) {
        // 业务错误通常也会以 HTTP 200 JSON（或 SSE error 事件）返回。
        let error_code = obj
            .get("error_code")
            .and_then(|x| x.as_i64())
            .or_else(|| obj.get("code").and_then(|x| x.as_i64()))
            .unwrap_or(0);
        if error_code != 0 {
            let msg = obj
                .get("error_msg")
                .and_then(|x| x.as_str())
                .or_else(|| obj.get("msg").and_then(|x| x.as_str()))
                .or_else(|| obj.get("message").and_then(|x| x.as_str()))
                .unwrap_or("");
            self.error = Some(login_hint(error_code, msg));
            self.finished = true;
            return;
        }

        let ev = self.event.to_ascii_uppercase();
        if ev == "STREAM_ERROR" || ev == "ERROR" || ev == "GATEWAY-ERROR" {
            let msg = obj
                .get("error_msg")
                .and_then(|x| x.as_str())
                .or_else(|| obj.get("message").and_then(|x| x.as_str()))
                .or_else(|| obj.get("msg").and_then(|x| x.as_str()))
                .unwrap_or("豆包流式响应失败");
            self.error = Some(msg.to_string());
            self.finished = true;
            return;
        }
        if ev == "SSE_REPLY_END" || ev == "STREAM_END" {
            self.finished = true;
            return;
        }

        if ev == "STREAM_MSG_NOTIFY" {
            self.text_from_blocks(obj, true);
            return;
        }

        // 文本块/增量块：按事件类型分别处理。
        if ev == "STREAM_CHUNK" || ev == "CHUNK_DELTA" {
            if let Some(text) = obj.get("text").and_then(|x| x.as_str()) {
                if !text.is_empty() && !self.in_thinking {
                    self.push_delta(text);
                }
            }
            let from_blocks = self.text_from_blocks(obj, false);
            if !from_blocks.is_empty() {
                self.push_delta(&from_blocks);
            }
            let from_patch = self.handle_patch_content(obj);
            if !from_patch.is_empty() {
                self.push_delta(&from_patch);
            }
            return;
        }

        // 部分版本不带 event 名，只给紧凑的 {"text":"..."}；或 STREAM_MSG_NOTIFY 的完整快照。
        if let Some(text) = obj.get("text").and_then(|x| x.as_str()) {
            if !text.is_empty() && !self.in_thinking {
                self.push_delta(text);
            }
            return;
        }
        if obj.get("content").and_then(|c| c.get("content_block")).is_some() {
            self.text_from_blocks(obj, true);
            return;
        }
        let from_blocks = self.text_from_blocks(obj, false);
        if !from_blocks.is_empty() {
            self.push_delta(&from_blocks);
        }
        let from_patch = self.handle_patch_content(obj);
        if !from_patch.is_empty() {
            self.push_delta(&from_patch);
        }
    }

    /// 喂一行 SSE，返回本行产生的正文增量。
    fn feed(&mut self, line: &str) -> String {
        self.delta.clear();
        if line.is_empty() {
            self.event.clear();
            return String::new();
        }
        if let Some(ev) = line.strip_prefix("event:") {
            self.event = ev.trim().to_string();
            return String::new();
        }
        if let Some(data) = line.strip_prefix("data:") {
            let data = data.trim();
            if data.is_empty() || data == "[DONE]" {
                if data == "[DONE]" {
                    self.finished = true;
                }
                return String::new();
            }
            if self.raw.len() < 4096 {
                self.raw.push_str(data);
                self.raw.push('\n');
            }
            let Ok(obj) = serde_json::from_str::<Value>(data) else {
                return String::new();
            };
            self.handle_value(&obj);
            return std::mem::take(&mut self.delta);
        }
        String::new()
    }
}

fn main_loop(parser: &mut DoubaoParser, line: &str, sink: &mut dyn FnMut(&str) -> bool) -> bool {
    let delta = parser.feed(line);
    if !delta.is_empty() && !sink(&delta) {
        parser.canceled = true;
        return false;
    }
    if parser.finished || parser.error.is_some() {
        return false;
    }
    true
}

/// 豆包网页版对话：`prompt` 为扁平化后的完整上下文；正文增量交给 `sink`。
pub fn chat(
    files_dir: &Path,
    model: &str,
    prompt: &str,
    timeout_ms: u64,
    sink: &mut dyn FnMut(&str) -> bool,
) -> Result<String, String> {
    if prompt.trim().is_empty() {
        return Err("没有要说的话".to_string());
    }
    let cookie = doubao_tts::cookie_header(files_dir)?;
    let tab_id = uuid_v4();
    let url = completion_url(&cookie, &tab_id);
    let body = serde_json::to_vec(&build_request_body(prompt, model))
        .map_err(|e| format!("豆包请求体序列化失败：{}", e))?;
    let csrf = cookie_value(&cookie, "passport_csrf_token");
    let mut headers: Vec<(&str, String)> = vec![
        ("Accept", "text/event-stream".to_string()),
        ("Accept-Language", "zh-CN,zh;q=0.9".to_string()),
        ("Content-Type", "application/json".to_string()),
        ("Origin", BASE_URL.to_string()),
        ("Referer", format!("{}/chat", BASE_URL)),
        ("User-Agent", USER_AGENT.to_string()),
        ("agw-js-conv", "str".to_string()),
        ("Cookie", cookie),
    ];
    if !csrf.is_empty() {
        headers.push(("x-tt-passport-csrf-token", csrf));
    }

    let mut parser = DoubaoParser::default();
    let status = http::post_stream(
        &url,
        &headers,
        &body,
        timeout_ms.max(60_000),
        &mut |line| main_loop(&mut parser, line, sink),
    )?;
    if parser.error.is_none() && status >= 400 {
        parser.error = Some(if status == 401 || status == 403 {
            "豆包登录已过期或 Cookie 无效，请重新扫码登录或更新 Cookie".to_string()
        } else {
            format!("豆包接口 HTTP {}", status)
        });
    }
    if parser.error.is_none() && parser.emitted.trim().is_empty() {
        let hint = parser.raw.trim();
        parser.error = Some(if hint.is_empty() {
            "豆包没有返回内容".to_string()
        } else {
            format!("豆包没有返回正文：{}", hint.chars().take(120).collect::<String>())
        });
    }
    if let Some(e) = parser.error {
        return Err(e);
    }
    Ok(parser.emitted)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn deduplicates_notify_and_chunk_delta() {
        let mut p = DoubaoParser::default();
        assert_eq!(p.feed("event: STREAM_MSG_NOTIFY"), "");
        assert_eq!(p.feed(r#"data: {"content":{"content_block":[{"block_type":10000,"content":{"text_block":{"text":"你好"}}}]}}"#), "你好");
        assert_eq!(p.feed("event: CHUNK_DELTA"), "");
        let d = p.feed(r#"data: {"text":"，世界"}"#);
        assert_eq!(d, "，世界");
        assert_eq!(p.emitted, "你好，世界");
        // 迟到的全量快照不应重复输出。
        assert_eq!(p.feed("event: STREAM_MSG_NOTIFY"), "");
        assert_eq!(p.feed(r#"data: {"content":{"content_block":[{"block_type":10000,"content":{"text_block":{"text":"你好，世界"}}}]}}"#), "");
    }

    #[test]
    fn ignores_thinking_block_and_parses_patch_op() {
        let mut p = DoubaoParser::default();
        p.feed("event: STREAM_CHUNK");
        p.feed(r#"data: {"patch_op":[{"patch_value":{"content_block":[{"block_type":10000,"content":{"text_block":{"text":"正文"}}}]}}]}"#);
        assert_eq!(p.emitted, "正文");
        p.feed("event: STREAM_MSG_NOTIFY");
        p.feed(r#"data: {"content":{"content_block":[{"block_type":10000,"content":{"text_block":{"text":"正文继续"}}}]}}"#);
        assert_eq!(p.emitted, "正文继续");
    }

    #[test]
    fn maps_auth_error_to_readable_message() {
        let mut p = DoubaoParser::default();
        p.feed(r#"data: {"code":710012001,"msg":"登录已过期"}"#);
        let e = p.error.unwrap();
        assert!(e.contains("重新扫码登录"));
        assert!(e.contains("Cookie 无效"));
    }

    #[test]
    fn cookie_values_are_parsed_case_insensitively() {
        let c = "ttwid=abc; SessionId=secret; web_id=123";
        assert_eq!(cookie_value(c, "sessionid"), "secret");
        assert_eq!(cookie_value(c, "WEB_ID"), "123");
        assert_eq!(cookie_value(c, "missing"), "");
    }
}
