//! LLM：OpenAI 兼容 `POST {endpoint}/chat/completions`（流式 + Function Calling + 多模态视觉）
//! 与 `GET {endpoint}/models`。
//!
//! 关键行为：
//! - `stream: true` 流式请求，逐行解析 `delta.content` 与 `delta.tool_calls`；
//! - `sink` 返回 `false`（用户打断/退出）立即停止读取并返回已累积的文本；
//! - 服务端不支持流式、直接回一整段 JSON 时，用兜底解析一次性喂给 `sink`（并提取 `message.tool_calls`）；
//! - 既无文本又无 `tool_calls` 返回 `Err("模型没有返回内容")`。

use base64::Engine as _;
use serde_json::{json, Value};
use std::path::PathBuf;

use crate::net::http;
use crate::net::reverse_llm;
use crate::net::sse;

/// 流式响应里留存的原始文本上限（兜底解析用，防内存膨胀）。
const MAX_RAW_CHARS: usize = 64 * 1024;

/// 连续未拼成 JSON 的 data 行上限，超过就丢弃（避免畸形流无限堆积）。
const MAX_PENDING: usize = 64;

/// LLM 配置（字段与 `docs/CONFIG.md` 的 `llm` 段一致）。
#[derive(Clone, Debug)]
pub struct LlmConfig {
    /// 服务商标识；`doubao_web` / `deepseek_web` 走逆向网页通道，其余走 OpenAI 兼容接口。
    pub provider: String,
    /// 应用私有目录（逆向通道读取共享豆包 Cookie 凭据）。
    pub files_dir: PathBuf,
    pub endpoint: String,
    pub api_key: String,
    pub model: String,
    pub system_prompt: String,
    pub max_tokens: u32,
    pub temperature: f32,
    /// 思考等级："default"（不传）| "none" | "low" | "medium" | "high"
    pub reasoning_effort: String,
    /// 原生联网搜索透传（如通义千问 DashScope 的 `enable_search: true`）
    pub enable_native_search: bool,
    pub timeout_ms: u64,
}

impl Default for LlmConfig {
    fn default() -> Self {
        Self {
            provider: "custom".to_string(),
            files_dir: PathBuf::new(),
            endpoint: String::new(),
            api_key: String::new(),
            model: "gpt-4o-mini".to_string(),
            system_prompt: String::new(),
            max_tokens: 300,
            temperature: 0.6,
            reasoning_effort: "default".to_string(),
            enable_native_search: false,
            timeout_ms: 60_000,
        }
    }
}

/// OpenAI 兼容函数调用记录。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ToolCall {
    pub id: String,
    pub name: String,
    pub arguments: String,
}

/// 结构化对话消息（支持 system / user / assistant + tool_calls / tool / 多模态图片）。
#[derive(Clone, Debug)]
pub struct ChatMessage {
    pub role: String,
    pub content: Value,
    pub tool_calls: Vec<ToolCall>,
    pub tool_call_id: Option<String>,
}

impl ChatMessage {
    pub fn system(text: impl Into<String>) -> Self {
        Self {
            role: "system".to_string(),
            content: Value::String(text.into()),
            tool_calls: Vec::new(),
            tool_call_id: None,
        }
    }

    pub fn user(text: impl Into<String>) -> Self {
        Self {
            role: "user".to_string(),
            content: Value::String(text.into()),
            tool_calls: Vec::new(),
            tool_call_id: None,
        }
    }

    pub fn assistant(text: impl Into<String>) -> Self {
        Self {
            role: "assistant".to_string(),
            content: Value::String(text.into()),
            tool_calls: Vec::new(),
            tool_call_id: None,
        }
    }

    pub fn assistant_tool_calls(text: impl Into<String>, tool_calls: Vec<ToolCall>) -> Self {
        let t = text.into();
        Self {
            role: "assistant".to_string(),
            content: if t.is_empty() {
                Value::Null
            } else {
                Value::String(t)
            },
            tool_calls,
            tool_call_id: None,
        }
    }

    pub fn tool_result(tool_call_id: impl Into<String>, content: impl Into<String>) -> Self {
        Self {
            role: "tool".to_string(),
            content: Value::String(content.into()),
            tool_calls: Vec::new(),
            tool_call_id: Some(tool_call_id.into()),
        }
    }

    pub fn to_json(&self) -> Value {
        let mut obj = serde_json::Map::new();
        obj.insert("role".into(), Value::String(self.role.clone()));
        obj.insert("content".into(), self.content.clone());
        if !self.tool_calls.is_empty() {
            let arr: Vec<Value> = self
                .tool_calls
                .iter()
                .map(|tc| {
                    json!({
                        "id": tc.id,
                        "type": "function",
                        "function": {
                            "name": tc.name,
                            "arguments": tc.arguments
                        }
                    })
                })
                .collect();
            obj.insert("tool_calls".into(), Value::Array(arr));
        }
        if let Some(id) = &self.tool_call_id {
            obj.insert("tool_call_id".into(), Value::String(id.clone()));
        }
        Value::Object(obj)
    }
}

/// 一轮 LLM 对话结果：文本正文 + 可选工具调用列表。
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct ChatTurnResult {
    pub text: String,
    pub tool_calls: Vec<ToolCall>,
}

/// `{endpoint}/chat/completions`（已含该路径则直接用）。
fn completions_url(endpoint: &str) -> String {
    http::join_api_path(endpoint, "/chat/completions")
}

/// `{endpoint}/models`（若传入了 `/chat/completions` 则先剥离再拼 `/models`）。
fn models_url(endpoint: &str) -> String {
    let base = endpoint.trim().trim_end_matches('/');
    let stripped = base
        .strip_suffix("/chat/completions")
        .unwrap_or(base);
    http::join_api_path(stripped, "/models")
}

/// 拉取 OpenAI 兼容接口的可用模型列表（`GET {endpoint}/models`），去重排序返回。
pub fn list_models(endpoint: &str, api_key: &str, timeout_ms: u64) -> Result<Vec<String>, String> {
    let ep = endpoint.trim();
    if ep.is_empty() {
        return Err("未配置大模型服务地址".to_string());
    }
    let url = models_url(ep);
    let mut headers: Vec<(&str, String)> = vec![("Accept", "application/json".to_string())];
    if !api_key.trim().is_empty() {
        headers.push(("Authorization", format!("Bearer {}", api_key.trim())));
    }
    let resp = http::get(&url, &headers, timeout_ms.max(1))?;
    if resp.status >= 400 {
        let msg = resp
            .text()
            .lines()
            .find_map(sse::chat_error)
            .unwrap_or_else(|| format!("HTTP {}", resp.status));
        return Err(format!("拉取模型列表失败：{}", msg));
    }
    parse_models_response(&resp.text())
}

fn parse_models_response(body: &str) -> Result<Vec<String>, String> {
    let v: Value = serde_json::from_str(body)
        .map_err(|e| format!("解析模型列表响应失败：{}", e))?;
    let arr = v
        .get("data")
        .and_then(|d| d.as_array())
        .or_else(|| v.as_array())
        .ok_or_else(|| "模型列表响应缺少 data 数组".to_string())?;
    let mut ids: Vec<String> = arr
        .iter()
        .filter_map(|item| {
            item.get("id")
                .and_then(|x| x.as_str())
                .or_else(|| item.as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(|s| s.to_string())
        })
        .collect();
    ids.sort();
    ids.dedup();
    Ok(ids)
}

/// 组装旧版纯文本请求体：system + history + 当前 user。
fn build_body(cfg: &LlmConfig, history: &[(String, String)], user: &str) -> Value {
    let mut msgs: Vec<ChatMessage> = Vec::with_capacity(history.len() + 2);
    if !cfg.system_prompt.trim().is_empty() {
        msgs.push(ChatMessage::system(cfg.system_prompt.clone()));
    }
    for (role, content) in history {
        if content.trim().is_empty() {
            continue;
        }
        let r = match role.trim().to_ascii_lowercase().as_str() {
            "assistant" => "assistant",
            "system" => "system",
            _ => "user",
        };
        msgs.push(ChatMessage {
            role: r.to_string(),
            content: Value::String(content.clone()),
            tool_calls: Vec::new(),
            tool_call_id: None,
        });
    }
    msgs.push(ChatMessage::user(user));
    build_messages_body(cfg, &msgs, &[], true)
}

/// 组装带可选 tools 的标准请求体。
fn build_messages_body(
    cfg: &LlmConfig,
    messages: &[ChatMessage],
    tools: &[Value],
    stream: bool,
) -> Value {
    let model = if cfg.model.trim().is_empty() {
        "gpt-4o-mini"
    } else {
        cfg.model.trim()
    };
    let msg_vals: Vec<Value> = messages.iter().map(|m| m.to_json()).collect();
    let mut body = json!({
        "model": model,
        "messages": msg_vals,
        "stream": stream,
        "max_tokens": cfg.max_tokens,
        "temperature": cfg.temperature,
    });
    let effort = cfg.reasoning_effort.trim().to_ascii_lowercase();
    if matches!(effort.as_str(), "none" | "minimal" | "low" | "medium" | "high") {
        body["reasoning_effort"] = Value::String(effort);
    }
    if cfg.enable_native_search {
        body["enable_search"] = Value::Bool(true);
    }
    if !tools.is_empty() {
        body["tools"] = Value::Array(tools.to_vec());
        body["tool_choice"] = Value::String("auto".to_string());
    }
    body
}

#[derive(Default, Clone, Debug)]
struct PartialToolCall {
    id: String,
    name: String,
    arguments: String,
}

/// 流式响应解析器：把逐行文本拼成增量正文与增量 `tool_calls`。
#[derive(Default)]
struct ChatParser {
    acc: String,
    raw: String,
    pending: Vec<String>,
    error: Option<String>,
    tool_calls: Vec<PartialToolCall>,
}

impl ChatParser {
    fn absorb_tool_calls_from_value(&mut self, v: &Value) -> bool {
        let Some(choices) = v.get("choices").and_then(|c| c.as_array()) else {
            return false;
        };
        let mut touched = false;
        for c in choices {
            let list = c
                .get("delta")
                .and_then(|d| d.get("tool_calls"))
                .and_then(|t| t.as_array())
                .or_else(|| {
                    c.get("message")
                        .and_then(|m| m.get("tool_calls"))
                        .and_then(|t| t.as_array())
                });
            let Some(arr) = list else {
                continue;
            };
            for (pos, item) in arr.iter().enumerate() {
                let idx = item
                    .get("index")
                    .and_then(|x| x.as_u64())
                    .map(|n| n as usize)
                    .unwrap_or(pos);
                if self.tool_calls.len() <= idx {
                    self.tool_calls.resize_with(idx + 1, PartialToolCall::default);
                }
                let slot = &mut self.tool_calls[idx];
                if let Some(id) = item.get("id").and_then(|x| x.as_str()) {
                    if !id.is_empty() {
                        slot.id = id.to_string();
                    }
                }
                if let Some(func) = item.get("function") {
                    if let Some(name) = func.get("name").and_then(|x| x.as_str()) {
                        slot.name.push_str(name);
                    }
                    if let Some(args) = func.get("arguments").and_then(|x| x.as_str()) {
                        slot.arguments.push_str(args);
                    }
                }
                touched = true;
            }
        }
        touched
    }

    /// 喂一行，返回 (本行产出的正文增量, 是否应停止读取)。
    fn feed(&mut self, line: &str) -> (Option<String>, bool) {
        if self.raw.len() < MAX_RAW_CHARS {
            self.raw.push_str(line);
            self.raw.push('\n');
        }
        if sse::is_done(line) {
            return (None, true);
        }

        let Some(p) = sse::data_payload(line) else {
            return (None, false);
        };
        if p == "[DONE]" {
            return (None, true);
        }

        let json_like = p.starts_with('{') || p.starts_with('[') || p.starts_with('<');
        if !json_like && self.pending.is_empty() {
            self.acc.push_str(p);
            return (Some(p.to_string()), false);
        }

        if p.starts_with('{') && self.error.is_none() {
            if let Some(e) = sse::json_error(p) {
                self.error = Some(e);
                return (None, false);
            }
        }

        self.pending.push(p.to_string());
        let joined_nl = sse::join_data(&self.pending.iter().map(|s| s.as_str()).collect::<Vec<_>>());
        let joined = self.pending.concat();

        let parsed_val = serde_json::from_str::<Value>(&joined_nl)
            .ok()
            .or_else(|| serde_json::from_str::<Value>(&joined).ok());

        if let Some(v) = parsed_val {
            self.pending.clear();
            let _ = self.absorb_tool_calls_from_value(&v);
            if let Some(d) = sse::delta_from_payload(&joined_nl)
                .or_else(|| sse::delta_from_payload(&joined))
            {
                self.acc.push_str(&d);
                return (Some(d), false);
            }
            return (None, false);
        }

        if self.pending.len() > MAX_PENDING {
            self.pending.clear();
        }
        (None, false)
    }

    fn fallback_complete(&mut self) -> Option<String> {
        let raw = self.raw.trim();
        if let (Some(start), Some(end)) = (raw.find('{'), raw.rfind('}')) {
            if end > start {
                if let Ok(v) = serde_json::from_str::<Value>(&raw[start..=end]) {
                    self.absorb_tool_calls_from_value(&v);
                }
            }
        }
        let t = sse::complete_text(&self.raw)?;
        if t.trim().is_empty() {
            return None;
        }
        self.acc.push_str(&t);
        Some(t)
    }

    fn finish_tool_calls(&self) -> Vec<ToolCall> {
        self.tool_calls
            .iter()
            .enumerate()
            .filter(|(_, tc)| !tc.name.trim().is_empty())
            .map(|(i, tc)| ToolCall {
                id: if tc.id.trim().is_empty() {
                    format!("call_{}", i + 1)
                } else {
                    tc.id.clone()
                },
                name: tc.name.trim().to_string(),
                arguments: if tc.arguments.trim().is_empty() {
                    "{}".to_string()
                } else {
                    tc.arguments.clone()
                },
            })
            .collect()
    }
}

/// 当请求显式携带 `reasoning_effort` 且在尚未产生任何输出前收到 HTTP 400/422 参数错误时，
/// 判定是否应剥离 `reasoning_effort` 后自动重试一次（兼容不认该字段的旧模型或网关）。
fn should_retry_without_reasoning_effort(status: u16, err_text: &str) -> bool {
    if status != 400 && status != 422 {
        return false;
    }
    let low = err_text.to_ascii_lowercase();
    low.contains("reasoning_effort")
        || low.contains("reasoning effort")
        || low.contains("unrecognized request argument")
        || low.contains("unknown parameter")
        || low.contains("unknown field")
        || low.contains("extra inputs are not permitted")
        || low.contains("not supported")
        || low.contains("unsupported parameter")
        || low.contains("unsupported value")
}

/// 流式对话（支持 Function Calling）。
///
/// `sink` 收到正文增量，返回 `false` 立即取消；若模型发起工具调用，返回 `ChatTurnResult.tool_calls`。
pub fn stream_chat_with_tools(
    cfg: &LlmConfig,
    messages: &[ChatMessage],
    tools: &[Value],
    sink: &mut dyn FnMut(&str) -> bool,
) -> Result<ChatTurnResult, String> {
    if messages.is_empty() {
        return Err("没有要说的话".to_string());
    }
    if reverse_llm::is_reverse_provider(&cfg.provider) {
        return reverse_llm::stream_chat_with_tools(cfg, messages, tools, sink);
    }
    let endpoint = cfg.endpoint.trim();
    if endpoint.is_empty() {
        return Err("未配置大模型服务地址".to_string());
    }

    let url = completions_url(endpoint);
    let mut body_val = build_messages_body(cfg, messages, tools, true);

    let mut headers: Vec<(&str, String)> = vec![("Accept", "text/event-stream".to_string())];
    if !cfg.api_key.trim().is_empty() {
        headers.push(("Authorization", format!("Bearer {}", cfg.api_key.trim())));
    }

    let mut retried_without_effort = false;

    loop {
        let has_reasoning_effort = body_val.get("reasoning_effort").is_some();
        let body = serde_json::to_vec(&body_val)
            .map_err(|e| format!("请求体序列化失败：{}", e))?;

        let mut parser = ChatParser::default();
        let mut canceled = false;

        let status = http::post_stream(
            &url,
            &headers,
            &body,
            cfg.timeout_ms.max(1),
            &mut |line| {
                let (delta, stop) = parser.feed(line);
                if let Some(d) = delta {
                    if !sink(&d) {
                        canceled = true;
                        return false;
                    }
                }
                if stop {
                    return false;
                }
                true
            },
        )?;

        if canceled {
            return Ok(ChatTurnResult {
                text: parser.acc,
                tool_calls: Vec::new(),
            });
        }

        let no_output = parser.acc.trim().is_empty() && parser.finish_tool_calls().is_empty();
        if no_output && has_reasoning_effort && !retried_without_effort {
            let err_probe = match &parser.error {
                Some(e) => format!("{} {}", e, parser.raw),
                None => parser.raw.clone(),
            };
            if should_retry_without_reasoning_effort(status, &err_probe) {
                if let Some(obj) = body_val.as_object_mut() {
                    obj.remove("reasoning_effort");
                }
                retried_without_effort = true;
                continue;
            }
        }

        if let Some(e) = parser.error.clone() {
            if no_output {
                return Err(format!("大模型请求失败：{}", e));
            }
        }

        if status >= 400 {
            let msg = parser
                .raw
                .lines()
                .find_map(sse::chat_error)
                .unwrap_or_else(|| format!("HTTP {}", status));
            return Err(format!("大模型请求失败：{}", msg));
        }

        if no_output {
            if let Some(t) = parser.fallback_complete() {
                let _ = sink(&t);
            }
        }

        let tool_calls = parser.finish_tool_calls();
        if parser.acc.trim().is_empty() && tool_calls.is_empty() {
            return Err("模型没有返回内容".to_string());
        }
        return Ok(ChatTurnResult {
            text: parser.acc,
            tool_calls,
        });
    }
}

/// 流式对话（兼容旧版纯文本签名）。
pub fn stream_chat(
    cfg: &LlmConfig,
    history: &[(String, String)],
    user: &str,
    sink: &mut dyn FnMut(&str) -> bool,
) -> Result<String, String> {
    if !reverse_llm::is_reverse_provider(&cfg.provider) && cfg.endpoint.trim().is_empty() {
        return Err("未配置大模型服务地址".to_string());
    }
    if user.trim().is_empty() {
        return Err("没有要说的话".to_string());
    }
    let mut msgs: Vec<ChatMessage> = Vec::with_capacity(history.len() + 2);
    if !cfg.system_prompt.trim().is_empty() {
        msgs.push(ChatMessage::system(cfg.system_prompt.clone()));
    }
    for (role, content) in history {
        if content.trim().is_empty() {
            continue;
        }
        let r = match role.trim().to_ascii_lowercase().as_str() {
            "assistant" => "assistant",
            "system" => "system",
            _ => "user",
        };
        msgs.push(ChatMessage {
            role: r.to_string(),
            content: Value::String(content.clone()),
            tool_calls: Vec::new(),
            tool_call_id: None,
        });
    }
    msgs.push(ChatMessage::user(user));
    let res = stream_chat_with_tools(cfg, &msgs, &[], sink)?;
    Ok(res.text)
}

/// 构造 OpenAI 标准多模态视觉请求体（`data:image/jpeg;base64,...`）。
fn build_vision_body(cfg: &LlmConfig, jpeg_bytes: &[u8], question: &str) -> Value {
    let b64 = base64::engine::general_purpose::STANDARD.encode(jpeg_bytes);
    let data_url = format!("data:image/jpeg;base64,{}", b64);
    let ask = question.trim();
    let prompt = if ask.is_empty() {
        "请用简洁自然的中文描述这张画面里的主要内容。"
    } else {
        ask
    };
    let model = if cfg.model.trim().is_empty() {
        "gpt-4o-mini"
    } else {
        cfg.model.trim()
    };
    json!({
        "model": model,
        "messages": [
            {
                "role": "user",
                "content": [
                    { "type": "text", "text": prompt },
                    { "type": "image_url", "image_url": { "url": data_url } }
                ]
            }
        ],
        "stream": false,
        "max_tokens": cfg.max_tokens.max(300),
        "temperature": 0.3
    })
}

/// 直连多模态视觉描述：将 JPEG 图片发给 OpenAI 兼容多模态模型，换回文字描述。
pub fn describe_image(
    cfg: &LlmConfig,
    jpeg_bytes: &[u8],
    question: &str,
) -> Result<String, String> {
    let endpoint = cfg.endpoint.trim();
    if endpoint.is_empty() {
        return Err("未配置视觉大模型服务地址".to_string());
    }
    if jpeg_bytes.is_empty() {
        return Err("照片数据为空".to_string());
    }
    let url = completions_url(endpoint);
    let body = serde_json::to_vec(&build_vision_body(cfg, jpeg_bytes, question))
        .map_err(|e| format!("视觉请求序列化失败：{}", e))?;
    let mut headers: Vec<(&str, String)> = vec![("Accept", "application/json".to_string())];
    if !cfg.api_key.trim().is_empty() {
        headers.push(("Authorization", format!("Bearer {}", cfg.api_key.trim())));
    }
    let resp = http::post_json(&url, &headers, &body, cfg.timeout_ms.max(30_000))?;
    if resp.status >= 400 {
        let msg = resp
            .text()
            .lines()
            .find_map(sse::chat_error)
            .unwrap_or_else(|| format!("HTTP {}", resp.status));
        return Err(format!("视觉识别失败：{}", msg));
    }
    let text = sse::complete_text(&resp.text())
        .ok_or_else(|| "视觉模型没有返回画面描述".to_string())?;
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return Err("视觉模型返回了空描述".to_string());
    }
    Ok(trimmed.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cfg() -> LlmConfig {
        LlmConfig {
            endpoint: "https://api.x.com/v1".to_string(),
            api_key: "sk-test".to_string(),
            system_prompt: "你是糖包音箱".to_string(),
            ..Default::default()
        }
    }

    #[test]
    fn defaults_match_contract() {
        let c = LlmConfig::default();
        assert_eq!(c.endpoint, "");
        assert_eq!(c.api_key, "");
        assert_eq!(c.model, "gpt-4o-mini");
        assert_eq!(c.max_tokens, 300);
        assert!((c.temperature - 0.6).abs() < 1e-6);
        assert_eq!(c.timeout_ms, 60_000);
        assert_eq!(c.system_prompt, "");
    }

    #[test]
    fn url_join() {
        assert_eq!(
            completions_url("https://api.x.com/v1"),
            "https://api.x.com/v1/chat/completions"
        );
        assert_eq!(
            completions_url("https://api.x.com/v1/"),
            "https://api.x.com/v1/chat/completions"
        );
        assert_eq!(
            completions_url("https://api.x.com/v1/chat/completions"),
            "https://api.x.com/v1/chat/completions"
        );
        assert_eq!(
            models_url("https://tokenrhythm.studio/v1"),
            "https://tokenrhythm.studio/v1/models"
        );
        assert_eq!(
            models_url("https://tokenrhythm.studio/v1/chat/completions"),
            "https://tokenrhythm.studio/v1/models"
        );
    }

    #[test]
    fn parse_models_deduplicates_and_sorts() {
        let body = r#"{"data":[{"id":"gpt-4o-mini"},{"id":"deepseek-chat"},{"id":"gpt-4o-mini"},{"id":"  "}]}"#;
        let ids = parse_models_response(body).unwrap();
        assert_eq!(ids, vec!["deepseek-chat", "gpt-4o-mini"]);
    }

    #[test]
    fn body_contains_system_history_user_in_order() {
        let history = vec![
            ("user".to_string(), "今天天气".to_string()),
            ("assistant".to_string(), "晴".to_string()),
            ("unknown".to_string(), "随便".to_string()),
            ("assistant".to_string(), "  ".to_string()),
        ];
        let v = build_body(&cfg(), &history, "那明天呢");
        assert_eq!(v["model"], "gpt-4o-mini");
        assert_eq!(v["stream"], true);
        assert_eq!(v["max_tokens"], 300);
        let msgs = v["messages"].as_array().unwrap();
        assert_eq!(msgs.len(), 5);
        assert_eq!(msgs[0]["role"], "system");
        assert_eq!(msgs[0]["content"], "你是糖包音箱");
        assert_eq!(msgs[1]["role"], "user");
        assert_eq!(msgs[1]["content"], "今天天气");
        assert_eq!(msgs[2]["role"], "assistant");
        assert_eq!(msgs[3]["role"], "user");
        assert_eq!(msgs[4]["role"], "user");
        assert_eq!(msgs[4]["content"], "那明天呢");
    }

    #[test]
    fn body_has_no_system_when_prompt_empty() {
        let c = LlmConfig {
            system_prompt: "".to_string(),
            ..Default::default()
        };
        let v = build_body(&c, &[], "嗨");
        let msgs = v["messages"].as_array().unwrap();
        assert_eq!(msgs.len(), 1);
        assert_eq!(msgs[0]["content"], "嗨");
    }

    #[test]
    fn parser_accumulates_streaming_deltas() {
        let mut p = ChatParser::default();
        assert_eq!(
            p.feed(r#"data: {"choices":[{"delta":{"content":"你"}}]}"#).0.as_deref(),
            Some("你")
        );
        assert_eq!(
            p.feed(r#"data: {"choices":[{"delta":{"content":"好"}}]}"#).0.as_deref(),
            Some("好")
        );
        let (d, stop) = p.feed("data: [DONE]");
        assert_eq!(d, None);
        assert!(stop);
        assert_eq!(p.acc, "你好");
    }

    #[test]
    fn parser_assembles_fragmented_and_multi_tool_calls() {
        let mut p = ChatParser::default();
        p.feed(r#"data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","type":"function","function":{"name":"self_music_play","arguments":"{\"key"}}]}}]}"#);
        p.feed(r#"data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"word\":\"晴天\"}"}}]}}]}"#);
        p.feed(r#"data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"call_b","type":"function","function":{"name":"self_audio_speaker_set_volume","arguments":"{\"volume\":60}"}}]}}]}"#);
        p.feed("data: [DONE]");

        let calls = p.finish_tool_calls();
        assert_eq!(calls.len(), 2);
        assert_eq!(calls[0].id, "call_a");
        assert_eq!(calls[0].name, "self_music_play");
        assert_eq!(calls[0].arguments, r#"{"keyword":"晴天"}"#);
        assert_eq!(calls[1].id, "call_b");
        assert_eq!(calls[1].name, "self_audio_speaker_set_volume");
        assert_eq!(calls[1].arguments, r#"{"volume":60}"#);
    }

    #[test]
    fn parser_extracts_non_stream_tool_calls() {
        let mut p = ChatParser::default();
        p.feed(r#"{"choices":[{"message":{"content":"","tool_calls":[{"id":"c1","type":"function","function":{"name":"self_alarm_set","arguments":"{\"hour\":7,\"minute\":30}"}}]}}]}"#);
        let calls = p.finish_tool_calls();
        assert_eq!(calls.len(), 1);
        assert_eq!(calls[0].name, "self_alarm_set");
    }

    #[test]
    fn vision_body_uses_jpeg_data_url() {
        let body = build_vision_body(&cfg(), &[0xFF, 0xD8, 0xFF, 0xD9], "桌上有什么");
        assert_eq!(body["stream"], false);
        let content = body["messages"][0]["content"].as_array().unwrap();
        assert_eq!(content[0]["text"], "桌上有什么");
        let url = content[1]["image_url"]["url"].as_str().unwrap();
        assert!(url.starts_with("data:image/jpeg;base64,"));
    }

    #[test]
    fn parser_ignores_keepalive_and_role_chunk() {
        let mut p = ChatParser::default();
        assert_eq!(p.feed("").0, None);
        assert_eq!(p.feed(": ping").0, None);
        assert_eq!(
            p.feed(r#"data: {"choices":[{"delta":{"role":"assistant"}}]}"#).0,
            None
        );
        assert!(p.acc.is_empty());
    }

    #[test]
    fn parser_splits_multi_line_json() {
        let mut p = ChatParser::default();
        let (d1, _) = p.feed(r#"data: {"choices":[{"delta":{"content":"拆"#);
        assert_eq!(d1, None);
        let (d2, _) = p.feed(r#"data:  行"}}]}"#);
        assert_eq!(d2.as_deref(), Some("拆行"));
        assert_eq!(p.acc, "拆行");
    }

    #[test]
    fn parser_plain_text_delta() {
        let mut p = ChatParser::default();
        let (d, _) = p.feed("data: 直接是文本");
        assert_eq!(d.as_deref(), Some("直接是文本"));
        assert_eq!(p.acc, "直接是文本");
    }

    #[test]
    fn parser_records_error_event() {
        let mut p = ChatParser::default();
        p.feed(r#"data: {"error":{"message":"额度不足"}}"#);
        assert_eq!(p.error.as_deref(), Some("额度不足"));
    }

    #[test]
    fn parser_non_stream_single_line_json() {
        let mut p = ChatParser::default();
        let (d, _) = p.feed(r#"{"choices":[{"message":{"content":"整段回复"}}]}"#);
        assert_eq!(d.as_deref(), Some("整段回复"));
        assert_eq!(p.acc, "整段回复");
    }

    #[test]
    fn parser_fallback_parses_pretty_json() {
        let mut p = ChatParser::default();
        p.raw = "{\n  \"choices\": [{\"message\": {\"content\": \"兜底文本\"}}]\n}\n".to_string();
        assert!(p.acc.is_empty());
        assert_eq!(p.fallback_complete().as_deref(), Some("兜底文本"));
        assert_eq!(p.acc, "兜底文本");
    }

    #[test]
    fn parser_pretty_json_via_lines_also_works() {
        let mut p = ChatParser::default();
        for line in [
            "{",
            r#"  "choices": [{"message": {"content": "整段"}}]"#,
            "}",
        ] {
            p.feed(line);
        }
        assert_eq!(p.acc, "整段");
    }

    #[test]
    fn guard_clauses() {
        let c = LlmConfig::default();
        let mut sink = |_: &str| true;
        assert!(stream_chat(&c, &[], "嗨", &mut sink).unwrap_err().contains("未配置"));
        let c2 = cfg();
        assert!(stream_chat(&c2, &[], "   ", &mut sink)
            .unwrap_err()
            .contains("没有要说"));
    }

    #[test]
    fn reasoning_effort_only_sent_when_explicit() {
        let mut c = cfg();
        c.reasoning_effort = "default".into();
        let b0 = build_messages_body(&c, &[ChatMessage::user("hi")], &[], true);
        assert!(b0.get("reasoning_effort").is_none());

        for lv in ["none", "low", "medium", "high"] {
            c.reasoning_effort = lv.into();
            let b = build_messages_body(&c, &[ChatMessage::user("hi")], &[], true);
            assert_eq!(b["reasoning_effort"], lv);
        }
    }

    #[test]
    fn native_search_flag_only_sent_when_enabled() {
        let mut c = cfg();
        let b0 = build_messages_body(&c, &[ChatMessage::user("hi")], &[], true);
        assert!(b0.get("enable_search").is_none());

        c.enable_native_search = true;
        let b1 = build_messages_body(&c, &[ChatMessage::user("hi")], &[], true);
        assert_eq!(b1["enable_search"], true);
    }

    #[test]
    fn retries_without_reasoning_effort_only_on_400_or_422_param_error() {
        assert!(should_retry_without_reasoning_effort(
            400,
            r#"{"error":{"message":"Unrecognized request argument supplied: reasoning_effort"}}"#
        ));
        assert!(should_retry_without_reasoning_effort(
            400,
            r#"{"error":{"message":"Unsupported value: 'none' is not supported with this model."}}"#
        ));
        assert!(should_retry_without_reasoning_effort(
            422,
            r#"{"detail":[{"msg":"Extra inputs are not permitted"}]}"#
        ));
        // 鉴权/限流/服务端错误或无关业务错不应触发无意义重试
        assert!(!should_retry_without_reasoning_effort(401, "Invalid API key"));
        assert!(!should_retry_without_reasoning_effort(429, "Rate limit exceeded"));
        assert!(!should_retry_without_reasoning_effort(500, "reasoning_effort internal"));
        assert!(!should_retry_without_reasoning_effort(400, "Insufficient balance"));
    }
}
