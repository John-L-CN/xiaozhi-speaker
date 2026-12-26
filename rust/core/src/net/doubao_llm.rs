//! 豆包网页版 LLM（逆向）：复用豆包 TTS 的登录 Cookie。
//!
//! 独立实现，仅参考公开协议结论（不是复制第三方源码）：
//! - `Hu410/Doubao2api`（无 LICENSE，仅协议对照）：`/chat/completion` 的
//!   `client_meta` / `content_block` / SSE 事件字段；
//! - `SeiShonagon520/doubao2api`（Apache-2.0，仅协议对照）：`CHUNK_DELTA`、
//!   `patch_op`、思考块 10040 与正文块 10000 的事件形态。
//! - `Chsw-CC/dsh-connect-doubao-plus`（MIT，仅协议对照）：2026-12 桌面客户端
//!   身份参数、`SamanthaDoubao` UA 与 `chrome://doubao-chat/` Referer 约定。
//! - 社区公开协议分析（仅作字段对照，不复制源码）：新 `/chat/completion`
//!   参数与「不携带失效 X-Bogus 签名」的结论。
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
// 豆包桌面客户端当前身份参数（2026-12 对齐，避免「网页 Cookie + 过期客户端伪装」触发 710022004）。
const AID: &str = "582478";
const VERSION_CODE: &str = "20800";
const DOUBAO_VERSION: &str = "2.31.4";
const RUNTIME_VERSION: &str = "3.39.0";
const CHROMIUM_VERSION: &str = "147.0.7727.149";
const USER_AGENT: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36 SamanthaDoubao/2.31.4";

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

fn fnv1a(data: &[u8]) -> u64 {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for b in data {
        hash ^= *b as u64;
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

/// Cookie 缺失 `web_id` 时派生稳定的 19 位网页 ID。
fn stable_web_id(cookie: &str) -> String {
    format!("{}", 7_000_000_000_000_000_000u64 + fnv1a(format!("web:{}", cookie).as_bytes()) % 2_000_000_000_000_000_000u64)
}

/// Cookie 缺失 `device_id` 时派生稳定的 16 位设备 ID（与 web_id 分开，不共用同一个值）。
fn stable_device_id(cookie: &str) -> String {
    format!("{}", 7_000_000_000_000_000u64 + fnv1a(format!("device:{}", cookie).as_bytes()) % 2_000_000_000_000_000u64)
}

struct ModelProfile {
    item_key: &'static str,
    deep_think: u8,
}

fn model_profile(model: &str) -> ModelProfile {
    let m = model.trim().to_ascii_lowercase();
    match m.as_str() {
        "doubao-turbo" | "doubao-1.5-pro" => ModelProfile { item_key: "3", deep_think: 0 },
        "doubao-pro" => ModelProfile { item_key: "5", deep_think: 0 },
        "doubao-auto" => ModelProfile { item_key: "9", deep_think: 0 },
        "doubao-lite" | "doubao-1.5-lite" => ModelProfile { item_key: "seed-lite-7b", deep_think: 0 },
        "doubao-think" => ModelProfile { item_key: "0", deep_think: 1 },
        _ => ModelProfile { item_key: "0", deep_think: 0 },
    }
}

fn completion_url(cookie: &str, tab_id: &str) -> String {
    format!("{}/chat/completion?{}", BASE_URL, desktop_query(cookie, tab_id))
}

fn desktop_query(cookie: &str, tab_id: &str) -> String {
    let web_id = {
        let v = cookie_value(cookie, "web_id");
        if v.is_empty() { stable_web_id(cookie) } else { v }
    };
    let device_id = {
        let v = cookie_value(cookie, "device_id");
        if v.is_empty() { stable_device_id(cookie) } else { v }
    };
    let tea_uuid = {
        let v = cookie_value(cookie, "tea_uuid");
        if v.is_empty() { device_id.clone() } else { v }
    };
    let fp = {
        let v = cookie_value(cookie, "s_v_web_id");
        if v.is_empty() { format!("verify_{}", device_id) } else { v }
    };
    let mut pairs: Vec<(&str, String)> = vec![
        ("aid", AID.to_string()),
        ("real_aid", AID.to_string()),
        ("version_code", VERSION_CODE.to_string()),
        ("pkg_type", "release_version".to_string()),
        ("pc_version", DOUBAO_VERSION.to_string()),
        ("chromium_version", CHROMIUM_VERSION.to_string()),
        ("runtime_version", RUNTIME_VERSION.to_string()),
        ("client_platform", "pc_client".to_string()),
        ("device_platform", "web".to_string()),
        ("doubao_device_platform", "desktop".to_string()),
        ("web_platform", "desktop".to_string()),
        ("channel", "win".to_string()),
        ("language", "zh".to_string()),
        ("region", "CN".to_string()),
        ("sys_region", "CN".to_string()),
        ("tz_name", "Asia/Shanghai".to_string()),
        ("samantha_web", "1".to_string()),
        ("use-olympus-account", "1".to_string()),
        ("device_id", device_id),
        ("tea_uuid", tea_uuid),
        ("web_id", web_id),
        ("fp", fp),
        ("web_tab_id", tab_id.to_string()),
    ];
    let ms_token = cookie_value(cookie, "msToken");
    if !ms_token.is_empty() {
        pairs.push(("msToken", ms_token));
    }
    pairs
        .iter()
        .map(|(k, v)| format!("{}={}", url_encode(k), url_encode(v)))
        .collect::<Vec<_>>()
        .join("&")
}

fn build_request_body(prompt: &str, model: &str) -> Value {
    let profile = model_profile(model);
    let deep_think = profile.deep_think;
    let effort_num = if deep_think > 0 { 3 } else { 0 };
    let effort_str = effort_num.to_string();
    let local_conversation_id = format!("local_{}", uuid_v4());
    let unique_key = uuid_v4();
    let local_message_id = uuid_v4();
    let block_id = uuid_v4();
    let conversation_init_option = json!({ "need_ack_conversation": true });
    let general_task_param = json!({ "server_do_compare": true });
    json!({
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
            "agent_mode": 2,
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
            "unique_key": unique_key,
            "start_seq": 0,
            "need_create_conversation": true,
            "conversation_init_option": conversation_init_option,
            "conversation_init_ext": {
                "model_item_key": profile.item_key,
                "reasoning_effort": effort_str,
                "mode_id": "1"
            },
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
            "general_task_param": general_task_param,
            "recovery_option": { "is_recovery": false, "req_create_time_sec": now_ms() / 1000, "append_sse_event_scene": 0 },
            "message_storage_type": 0,
            "related_deleted_message_ids": {},
            "connector_info_list": [],
            "model_config": {
                "model_item_key": profile.item_key,
                "model_extra_params": {},
                "reasoning_effort": effort_num
            },
            "aggregate_params": {
                "mention_skill_list": "[]",
                "mention_plugin_list": "[]",
                "mention_ext": "[{}]",
                "conversation_mode": if deep_think > 0 { "1" } else { "" },
                "mode_id": "1",
                "model_item_key": profile.item_key,
                "agent_mode": "2",
                "reasoning_effort": effort_str,
                "provider_id": ""
            }
        },
        "client_meta": {
            "local_conversation_id": local_conversation_id,
            "conversation_id": "",
            "bot_id": BOT_ID,
            "last_section_id": "",
            "last_message_index": null,
            "local_permissions": [
                { "permission_name": "ACCESS_COARSE_LOCATION", "status": 1 },
                { "permission_name": "ACCESS_FINE_LOCATION", "status": 1 },
                { "permission_name": "ACCESS_BACKGROUND_LOCATION", "status": 1 }
            ]
        },
        "user_context": [],
        "ext": {
            "agent_mode": "2",
            "use_deep_think": deep_think.to_string(),
            "sub_conv_firstmet_type": "1",
            "general_task_param": general_task_param.clone().to_string(),
            "collection_id": "",
            "is_finish": "1",
            "conversation_init_option": conversation_init_option.clone().to_string(),
            "commerce_credit_config_enable": "0"
        }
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
    conversation: Option<String>,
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
        for path in ["/conversation_id", "/conversation/conversation_id",
                     "/message/conversation_id", "/content/conversation_id",
                     "/conversation_info/conversation_id"] {
            if let Some(id) = obj.pointer(path).and_then(|v| v.as_str())
                .filter(|id| !id.is_empty() && !id.starts_with("local_") && *id != "0") {
                self.conversation = Some(id.to_owned());
                break;
            }
        }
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

fn desktop_headers(cookie: &str, accept: &str) -> Vec<(&'static str, String)> {
    let flow_trace = format!(
        "{}{}-01",
        uuid_v4().replace('-', ""),
        uuid_v4().replace('-', "")
    );
    vec![
        ("Accept", accept.to_string()),
        ("Accept-Language", "zh-CN,zh;q=0.9".to_string()),
        ("Content-Type", "application/json".to_string()),
        ("Cache-Control", "no-cache".to_string()),
        // 当前豆包桌面客户端使用 chrome:// 方案作为 Referer，且不发送 https Origin；
        // UA 必须带 SamanthaDoubao/<版本> 后缀，否则容易被判定为过期客户端。
        ("Referer", "chrome://doubao-chat/".to_string()),
        ("User-Agent", USER_AGENT.to_string()),
        ("sec-ch-ua", "\"Chromium\";v=\"147\", \"Not.A/Brand\";v=\"8\"".to_string()),
        ("sec-ch-ua-mobile", "?0".to_string()),
        ("sec-ch-ua-platform", "\"Windows\"".to_string()),
        ("sec-fetch-dest", "empty".to_string()),
        ("sec-fetch-mode", "cors".to_string()),
        ("sec-fetch-site", "same-origin".to_string()),
        ("agw-js-conv", "str".to_string()),
        ("x-flow-trace", flow_trace),
        ("last-event-id", "undefined".to_string()),
        ("Cookie", cookie.to_string()),
    ]
}

fn post_completion_sse(
    url: &str,
    headers: &[(&'static str, String)],
    body: &Value,
    timeout_ms: u64,
    sink: &mut dyn FnMut(&str) -> bool,
    cursor: &mut Option<String>,
    requested: Option<&str>,
) -> Result<(String, bool), String> {
    let payload = serde_json::to_vec(body)
        .map_err(|e| format!("豆包请求体序列化失败：{}", e))?;
    let mut parser = DoubaoParser::default();
    // 续聊时服务端若在返回正文前就给出另一条 conversation_id，说明旧会话已失效并新建了会话：
    // 立即中止流，交给上层按新建会话完整重发（此时尚未输出正文，也未执行任何工具）。
    let mut replaced_early = false;
    let status = http::post_stream(
        url,
        headers,
        &payload,
        timeout_ms.max(60_000),
        &mut |line| {
            if !main_loop(&mut parser, line, sink) {
                return false;
            }
            if early_replacement(
                requested,
                parser.conversation.as_deref(),
                &parser.emitted,
                parser.canceled,
            ) {
                replaced_early = true;
                return false;
            }
            true
        },
    )?;
    if status == 429 {
        return Err("网页模型请求过于频繁（HTTP 429），请稍后再试".into());
    }
    if parser.error.is_none() && status >= 400 {
        parser.error = Some(if status == 401 || status == 403 {
            "豆包登录已过期或 Cookie 无效，请重新扫码登录或更新 Cookie".to_string()
        } else {
            format!("豆包接口 HTTP {}", status)
        });
    }
    if parser.error.is_none() && parser.emitted.trim().is_empty() && !replaced_early {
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
    if parser.canceled || replaced_early || !parser.finished {
        *cursor = None;
    } else if parser.conversation.is_some() {
        *cursor = parser.conversation.clone();
    }
    Ok((parser.emitted, replaced_early))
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
    chat_in_session(&cookie, model, prompt, timeout_ms, sink, &mut None, &mut false)
}

fn session_body(prompt: &str, model: &str, cursor: Option<&str>) -> Value {
    let mut body = build_request_body(prompt, model);
    if let Some(id) = cursor {
        body["option"]["need_create_conversation"] = json!(false);
        body["client_meta"]["conversation_id"] = json!(id);
        body["client_meta"]["local_conversation_id"] = json!("");
    }
    body
}

pub(super) fn chat_in_session(
    cookie: &str,
    model: &str,
    prompt: &str,
    timeout_ms: u64,
    sink: &mut dyn FnMut(&str) -> bool,
    cursor: &mut Option<String>,
    replaced: &mut bool,
) -> Result<String, String> {
    let tab_id = uuid_v4();
    let url = completion_url(&cookie, &tab_id);
    let headers = desktop_headers(&cookie, "text/event-stream");
    let requested = cursor.clone();
    let body = session_body(prompt, model, cursor.as_deref());
    let (text, replaced_early) = post_completion_sse(
        &url,
        &headers,
        &body,
        timeout_ms,
        sink,
        cursor,
        requested.as_deref(),
    )?;
    if replaced_early {
        *cursor = None;
        *replaced = true;
    } else {
        *replaced = server_replaced_session(&requested, cursor);
    }
    Ok(text)
}

/// 续聊请求发出旧会话标识，服务端却返回了另一条会话 ID。
/// 此时新会话收到的只是增量提示词，用户手册和工具定义并未送达。
fn server_replaced_session(requested: &Option<String>, cursor: &mut Option<String>) -> bool {
    match (requested.as_deref(), cursor.as_deref()) {
        (Some(old), Some(new)) if old != new => {
            *cursor = None;
            true
        }
        _ => false,
    }
}

/// 续聊流在输出任何正文前就返回另一条会话 ID：可安全中止并按新建会话完整重发。
fn early_replacement(
    requested: Option<&str>,
    conversation: Option<&str>,
    emitted: &str,
    canceled: bool,
) -> bool {
    matches!((requested, conversation), (Some(old), Some(new)) if old != new)
        && emitted.is_empty()
        && !canceled
}

// ───────────────────────── 图片上传与识图 ─────────────────────────

const UPLOAD_IMAGE_PATH: &str = "/samantha/pages/upload_image";
const GET_FILE_URL_PATH: &str = "/alice/message/get_file_url";

fn check_doubao_json(status: u16, text: &str, label: &str) -> Result<Value, String> {
    if status == 401 || status == 403 {
        return Err("豆包登录已过期或 Cookie 无效，请重新扫码登录或更新 Cookie".to_string());
    }
    if status >= 400 {
        return Err(format!("{} HTTP {}", label, status));
    }
    let v: Value = serde_json::from_str(text)
        .map_err(|_| format!("{}返回非 JSON：{}", label, text.chars().take(120).collect::<String>()))?;
    let code = v.get("code").and_then(|x| x.as_i64()).unwrap_or(0);
    if code != 0 {
        let msg = v.get("msg").and_then(|x| x.as_str())
            .or_else(|| v.get("error_msg").and_then(|x| x.as_str())).unwrap_or("");
        return Err(login_hint(code, msg));
    }
    Ok(v)
}

/// 读取 JPEG SOF 段的 (width, height)，非 JPEG 或无有效 SOF 时返回 None。
fn jpeg_dimensions(data: &[u8]) -> Option<(u32, u32)> {
    if data.len() < 4 || data[0] != 0xFF || data[1] != 0xD8 {
        return None;
    }
    let mut i = 2usize;
    while i + 3 < data.len() {
        if data[i] != 0xFF {
            i += 1;
            continue;
        }
        while i < data.len() && data[i] == 0xFF {
            i += 1;
        }
        if i >= data.len() {
            break;
        }
        let marker = data[i];
        i += 1;
        if marker == 0xD8 || (0xD0..=0xD7).contains(&marker) || marker == 0x01 {
            continue;
        }
        if marker == 0xD9 || marker == 0xDA {
            break;
        }
        if i + 2 > data.len() {
            break;
        }
        let seg_len = u16::from_be_bytes([data[i], data[i + 1]]) as usize;
        if seg_len < 2 || i + seg_len > data.len() {
            break;
        }
        let is_sof = matches!(
            marker,
            0xC0 | 0xC1 | 0xC2 | 0xC3 | 0xC5 | 0xC6 | 0xC7
                | 0xC9 | 0xCA | 0xCB | 0xCD | 0xCE | 0xCF
        );
        if is_sof && seg_len >= 7 {
            let h = u16::from_be_bytes([data[i + 3], data[i + 4]]) as u32;
            let w = u16::from_be_bytes([data[i + 5], data[i + 6]]) as u32;
            if w > 0 && h > 0 {
                return Some((w, h));
            }
        }
        i += seg_len;
    }
    None
}

fn build_request_body_with_image(
    prompt: &str,
    model: &str,
    uri: &str,
    cdn_url: &str,
    width: u32,
    height: u32,
) -> Value {
    let mut body = build_request_body(prompt, model);
    let cid = uuid_v4();
    body["option"]["collect_id"] = Value::String(cid.clone());
    body["ext"]["collection_id"] = Value::String(cid);
    let att_block = json!({
        "block_type": 10052,
        "content": {
            "attachment_block": {
                "attachments": [{
                    "type": 1,
                    "identifier": uuid_v4(),
                    "image": {
                        "name": "photo.jpg",
                        "uri": uri,
                        "image_ori": {
                            "url": cdn_url,
                            "width": width,
                            "height": height,
                            "format": "jpg",
                            "url_formats": {}
                        }
                    },
                    "parse_state": 1,
                    "review_state": 1,
                    "upload_status": 1,
                    "progress": 100,
                    "src": ""
                }]
            },
            "pc_event_block": ""
        },
        "block_id": uuid_v4(),
        "parent_id": "",
        "meta_info": [],
        "append_fields": []
    });
    if let Some(blocks) = body["messages"][0]["content_block"].as_array_mut() {
        blocks.insert(0, att_block);
    }
    body
}

fn upload_image_bytes(cookie: &str, tab_id: &str, jpeg: &[u8], timeout_ms: u64) -> Result<(String, String), String> {
    let base_qs = desktop_query(cookie, tab_id);
    let upload_url = format!("{}{}?{}", BASE_URL, UPLOAD_IMAGE_PATH, base_qs);
    let mut up_headers = desktop_headers(cookie, "*/*");
    let csrf = {
        let c1 = cookie_value(cookie, "passport_csrf_token");
        if c1.is_empty() { cookie_value(cookie, "passport_csrf_token_default") } else { c1 }
    };
    if !csrf.is_empty() {
        up_headers.push(("x-tt-passport-csrf-token", csrf));
    }
    let fields = vec![("file_type", "jpg".to_string())];
    let resp = http::post_multipart(
        &upload_url,
        &up_headers,
        &fields,
        Some(("data", "photo.jpg", jpeg)),
        timeout_ms.max(60_000),
    )?;
    let up_text = resp.text();
    let up_obj = check_doubao_json(resp.status, &up_text, "豆包图片上传")?;
    let raw_uri = up_obj.pointer("/data/uri").and_then(|x| x.as_str()).unwrap_or("").trim();
    if raw_uri.is_empty() {
        return Err("豆包图片上传未返回 uri".to_string());
    }

    let g_url = format!("{}{}?{}", BASE_URL, GET_FILE_URL_PATH, desktop_query(cookie, tab_id));
    let g_body = json!({
        "uris": [raw_uri],
        "type": "image",
        "format": "jpg",
        "expire_second": 3600
    });
    let g_payload = serde_json::to_vec(&g_body).map_err(|e| format!("豆包换链参数序列化失败：{}", e))?;
    let g_headers = desktop_headers(cookie, "*/*");
    let g_resp = http::post_json(&g_url, &g_headers, &g_payload, timeout_ms.max(30_000))?;
    let g_obj = check_doubao_json(g_resp.status, &g_resp.text(), "豆包图片换取链接")?;
    let info = g_obj.pointer("/data/file_urls/0");
    let uri = info
        .and_then(|f| f.get("uri")).and_then(|x| x.as_str())
        .filter(|s| !s.trim().is_empty()).unwrap_or(raw_uri).to_string();
    let cdn_url = info
        .and_then(|f| f.get("main_url").or_else(|| f.get("url"))).and_then(|x| x.as_str())
        .filter(|s| !s.trim().is_empty())
        .or_else(|| up_obj.pointer("/data/url").and_then(|x| x.as_str()))
        .unwrap_or("")
        .to_string();
    Ok((uri, cdn_url))
}

/// 豆包网页版识图：两步上传图片拿到 uri 与 CDN URL，再随 `10052` 图片块发送 `/chat/completion`。
pub fn describe_image(
    files_dir: &Path,
    model: &str,
    question: &str,
    jpeg: &[u8],
    timeout_ms: u64,
) -> Result<String, String> {
    if jpeg.is_empty() {
        return Err("照片数据为空".to_string());
    }
    let prompt = if question.trim().is_empty() {
        "请用简洁自然的中文描述这张画面里的主要内容。"
    } else {
        question.trim()
    };
    let cookie = doubao_tts::cookie_header(files_dir)?;
    let tab_id = uuid_v4();
    let (uri, cdn_url) = upload_image_bytes(&cookie, &tab_id, jpeg, timeout_ms)?;
    let (w, h) = jpeg_dimensions(jpeg).unwrap_or((1024, 1024));
    let url = completion_url(&cookie, &tab_id);
    let headers = desktop_headers(&cookie, "text/event-stream");
    let body = build_request_body_with_image(prompt, model, &uri, &cdn_url, w, h);
    let (text, _) = post_completion_sse(&url, &headers, &body, timeout_ms, &mut |_| true, &mut None, None)?;
    Ok(text)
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
    fn jpeg_dimensions_reads_sof0_and_sof2() {
        let mut jpg = vec![0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x04, 0x00, 0x00,
            0xFF, 0xC0, 0x00, 0x11, 0x08, 0x01, 0x2C, 0x03, 0x84];
        jpg.resize(10 + 17, 0);
        assert_eq!(jpeg_dimensions(&jpg), Some((900, 300)));

        let mut prog = vec![0xFF, 0xD8, 0xFF, 0xC2, 0x00, 0x11, 0x08, 0x02, 0x58, 0x05, 0x00];
        prog.resize(4 + 17, 0);
        assert_eq!(jpeg_dimensions(&prog), Some((1280, 600)));
        assert_eq!(jpeg_dimensions(b"not jpeg"), None);
        assert_eq!(jpeg_dimensions(&[0xFF, 0xD8]), None);
    }

    #[test]
    fn image_body_prepends_10052_attachment_and_sets_collect_id() {
        let body = build_request_body_with_image(
            "看看桌上有什么", "doubao-fast", "tos-uri-1", "https://cdn.example.com/x.jpg", 1280, 960,
        );
        assert_eq!(body["option"]["collect_id"], body["ext"]["collection_id"]);
        assert!(body["option"]["collect_id"].as_str().unwrap().len() >= 32);
        assert_eq!(body["messages"].as_array().unwrap().len(), 1);
        let blocks = body["messages"][0]["content_block"].as_array().unwrap();
        assert_eq!(blocks.len(), 2);
        assert_eq!(blocks[0]["block_type"], 10052);
        let att = &blocks[0]["content"]["attachment_block"]["attachments"][0];
        assert_eq!(att["type"], 1);
        assert_eq!(att["image"]["uri"], "tos-uri-1");
        assert_eq!(att["image"]["image_ori"]["url"], "https://cdn.example.com/x.jpg");
        assert_eq!(att["image"]["image_ori"]["width"], 1280);
        assert_eq!(att["image"]["image_ori"]["height"], 960);
        assert_eq!(blocks[1]["block_type"], 10000);
        assert_eq!(blocks[1]["content"]["text_block"]["text"], "看看桌上有什么");
    }

    #[test]
    fn cookie_values_are_parsed_case_insensitively() {
        let c = "ttwid=abc; SessionId=secret; web_id=123";
        assert_eq!(cookie_value(c, "sessionid"), "secret");
        assert_eq!(cookie_value(c, "WEB_ID"), "123");
        assert_eq!(cookie_value(c, "missing"), "");
    }
}

#[test]
fn only_server_conversation_ids_can_resume() {
    let mut p = DoubaoParser::default();
    p.feed(r#"data: {"conversation_id":"local_123"}"#);
    assert!(p.conversation.is_none());
    assert_eq!(session_body("你好", "", None)["option"]["need_create_conversation"], true);
    p.feed(r#"data: {"conversation":{"conversation_id":"789"}}"#);
    let b = session_body("继续", "", p.conversation.as_deref());
    assert_eq!(b["client_meta"]["conversation_id"], "789");
    assert_eq!(b["option"]["need_create_conversation"], false);
}

#[test]
fn server_replacement_drops_cursor_so_next_turn_is_complete() {
    let mut cursor = Some("new".to_string());
    assert!(server_replaced_session(&Some("old".to_string()), &mut cursor));
    assert!(cursor.is_none());
    let mut same = Some("old".to_string());
    assert!(!server_replaced_session(&Some("old".to_string()), &mut same));
    assert_eq!(same.as_deref(), Some("old"));
    let mut fresh = Some("new".to_string());
    assert!(!server_replaced_session(&None, &mut fresh));
    assert_eq!(fresh.as_deref(), Some("new"));
}

#[test]
fn request_body_carries_prompt_and_session_fields() {
    let prompt = "【系统设定】\n用户手册 MANUAL_MARKER\n【本机工具】\n[]";
    let fresh = session_body(prompt, "doubao-fast", None);
    assert_eq!(
        fresh["messages"][0]["content_block"][0]["content"]["text_block"]["text"],
        prompt
    );
    assert_eq!(fresh["option"]["need_create_conversation"], true);
    assert_eq!(fresh["client_meta"]["conversation_id"], "");
    assert!(fresh["client_meta"]["local_conversation_id"]
        .as_str()
        .unwrap()
        .starts_with("local_"));
    let resume = session_body(prompt, "doubao-fast", Some("conv-123"));
    assert_eq!(resume["option"]["need_create_conversation"], false);
    assert_eq!(resume["client_meta"]["conversation_id"], "conv-123");
    assert_eq!(resume["client_meta"]["local_conversation_id"], "");
    assert_eq!(
        resume["messages"][0]["content_block"][0]["content"]["text_block"]["text"],
        prompt
    );
}

#[test]
fn early_replacement_aborts_only_before_any_text() {
    let mut p = DoubaoParser::default();
    p.feed("event: FULL_MSG_NOTIFY");
    p.feed(r#"data: {"conversation_id":"conv-new"}"#);
    assert!(early_replacement(Some("conv-old"), p.conversation.as_deref(), &p.emitted, p.canceled));
    assert!(!early_replacement(Some("conv-new"), p.conversation.as_deref(), &p.emitted, p.canceled));
    assert!(!early_replacement(None, p.conversation.as_deref(), &p.emitted, p.canceled));
    // 已经输出过正文的晚到替换不能再中止，避免同一轮重复朗读。
    p.feed("event: STREAM_CHUNK");
    p.feed(r#"data: {"text":"你好"}"#);
    assert!(!p.emitted.is_empty());
    assert!(!early_replacement(Some("conv-old"), p.conversation.as_deref(), &p.emitted, p.canceled));
}
