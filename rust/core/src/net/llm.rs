//! LLM：OpenAI 兼容 `POST {endpoint}/chat/completions`（流式）。
//!
//! 关键行为：
//! - `stream: true` 流式请求，逐行解析 `chat_delta`，增量立即交给 `sink`；
//! - `sink` 返回 `false`（用户打断/退出）立即停止读取并返回已累积的文本；
//! - 服务端不支持流式、直接回一整段 JSON 时，用兜底解析一次性喂给 `sink`；
//! - 空回复返回 `Err("模型没有返回内容")`。

use crate::net::http;
use crate::net::sse;
use serde_json::{json, Value};

/// 流式响应里留存的原始文本上限（兜底解析用，防内存膨胀）。
const MAX_RAW_CHARS: usize = 64 * 1024;

/// 连续未拼成 JSON 的 data 行上限，超过就丢弃（避免畸形流无限堆积）。
const MAX_PENDING: usize = 64;

/// LLM 配置（字段与 `docs/CONFIG.md` 的 `llm` 段一致）。
#[derive(Clone, Debug)]
pub struct LlmConfig {
    pub endpoint: String,
    pub api_key: String,
    pub model: String,
    pub system_prompt: String,
    pub max_tokens: u32,
    pub temperature: f32,
    pub timeout_ms: u64,
}

impl Default for LlmConfig {
    fn default() -> Self {
        Self {
            endpoint: String::new(),
            api_key: String::new(),
            model: "gpt-4o-mini".to_string(),
            system_prompt: String::new(),
            max_tokens: 300,
            temperature: 0.6,
            timeout_ms: 60_000,
        }
    }
}

/// `{endpoint}/chat/completions`（已含该路径则直接用）。
fn completions_url(endpoint: &str) -> String {
    http::join_api_path(endpoint, "/chat/completions")
}

/// 组装请求体：system + history + 当前 user。
fn build_body(cfg: &LlmConfig, history: &[(String, String)], user: &str) -> Value {
    let model = if cfg.model.trim().is_empty() {
        "gpt-4o-mini"
    } else {
        cfg.model.trim()
    };

    let mut messages: Vec<Value> = Vec::with_capacity(history.len() + 2);
    if !cfg.system_prompt.trim().is_empty() {
        messages.push(json!({ "role": "system", "content": cfg.system_prompt }));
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
        messages.push(json!({ "role": r, "content": content }));
    }
    messages.push(json!({ "role": "user", "content": user }));

    json!({
        "model": model,
        "messages": messages,
        "stream": true,
        "max_tokens": cfg.max_tokens,
        "temperature": cfg.temperature,
    })
}

/// 流式响应解析器：把逐行文本拼成增量 / 完整文本。
///
/// 单独抽出来是为了能脱离网络做单测。
#[derive(Default)]
struct ChatParser {
    /// 累积的回复文本。
    acc: String,
    /// 原始行（兜底解析整段 JSON 用）。
    raw: String,
    /// 尚未拼成合法 JSON 的 data 载荷。
    pending: Vec<String>,
    /// 流里出现的错误（200 里塞 error 事件的情况）。
    error: Option<String>,
}

impl ChatParser {
    /// 喂一行，返回 (本行产出的增量, 是否应停止读取)。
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
            // 个别兼容层直接吐纯文本增量（注意：只有没在拼 JSON 时才走这条路）
            self.acc.push_str(p);
            return (Some(p.to_string()), false);
        }

        if p.starts_with('{') && self.error.is_none() {
            // 只认合法 JSON 错误对象；JSON 碎片留给下面的多行拼接
            if let Some(e) = sse::json_error(p) {
                self.error = Some(e);
                return (None, false);
            }
        }

        // 可能是被拆成多行 data 的单条 JSON：先缓存再尝试拼接
        self.pending.push(p.to_string());
        let joined_nl = sse::join_data(&self.pending.iter().map(|s| s.as_str()).collect::<Vec<_>>());
        let joined = self.pending.concat();
        if let Some(d) = sse::delta_from_payload(&joined_nl)
            .or_else(|| sse::delta_from_payload(&joined))
        {
            self.pending.clear();
            self.acc.push_str(&d);
            return (Some(d), false);
        }
        if self.pending.len() > MAX_PENDING {
            self.pending.clear();
        }
        (None, false)
    }

    /// 流里没拿到任何文本时，尝试把整段原始响应当单条 JSON 解析。
    fn fallback_complete(&mut self) -> Option<String> {
        let t = sse::complete_text(&self.raw)?;
        if t.trim().is_empty() {
            return None;
        }
        self.acc.push_str(&t);
        Some(t)
    }
}

/// 流式对话。`history`: (role, content)，role ∈ user/assistant。
///
/// `sink` 收到增量文本，返回 `false` 取消（用户打断/退出）。
/// 成功返回完整回复；网络错误返回中文 `Err`。
pub fn stream_chat(
    cfg: &LlmConfig,
    history: &[(String, String)],
    user: &str,
    sink: &mut dyn FnMut(&str) -> bool,
) -> Result<String, String> {
    let endpoint = cfg.endpoint.trim();
    if endpoint.is_empty() {
        return Err("未配置大模型服务地址".to_string());
    }
    if user.trim().is_empty() {
        return Err("没有要说的话".to_string());
    }

    let url = completions_url(endpoint);
    let body = serde_json::to_vec(&build_body(cfg, history, user))
        .map_err(|e| format!("请求体序列化失败：{}", e))?;

    let mut headers: Vec<(&str, String)> = vec![("Accept", "text/event-stream".to_string())];
    if !cfg.api_key.trim().is_empty() {
        headers.push((
            "Authorization",
            format!("Bearer {}", cfg.api_key.trim()),
        ));
    }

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
        // 用户打断：多少说多少，不当作错误
        return Ok(parser.acc);
    }

    if let Some(e) = parser.error.clone() {
        if parser.acc.trim().is_empty() {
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

    if parser.acc.trim().is_empty() {
        if let Some(t) = parser.fallback_complete() {
            let _ = sink(&t);
        }
    }

    if parser.acc.trim().is_empty() {
        return Err("模型没有返回内容".to_string());
    }
    Ok(parser.acc)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cfg() -> LlmConfig {
        LlmConfig {
            endpoint: "https://api.x.com/v1".to_string(),
            api_key: "sk-test".to_string(),
            system_prompt: "你是小智".to_string(),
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
    }

    #[test]
    fn body_contains_system_history_user_in_order() {
        let history = vec![
            ("user".to_string(), "今天天气".to_string()),
            ("assistant".to_string(), "晴".to_string()),
            ("unknown".to_string(), "随便".to_string()),
            ("assistant".to_string(), "  ".to_string()), // 空内容被丢弃
        ];
        let v = build_body(&cfg(), &history, "那明天呢");
        assert_eq!(v["model"], "gpt-4o-mini");
        assert_eq!(v["stream"], true);
        assert_eq!(v["max_tokens"], 300);
        let msgs = v["messages"].as_array().unwrap();
        assert_eq!(msgs.len(), 5);
        assert_eq!(msgs[0]["role"], "system");
        assert_eq!(msgs[0]["content"], "你是小智");
        assert_eq!(msgs[1]["role"], "user");
        assert_eq!(msgs[1]["content"], "今天天气");
        assert_eq!(msgs[2]["role"], "assistant");
        assert_eq!(msgs[3]["role"], "user"); // 未知 role 归一化为 user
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
        // 直接构造原始缓冲：模拟服务端返回 pretty JSON 且没有任何 data: 行
        let mut p = ChatParser::default();
        p.raw = "{\n  \"choices\": [{\"message\": {\"content\": \"兜底文本\"}}]\n}\n".to_string();
        assert!(p.acc.is_empty());
        assert_eq!(p.fallback_complete().as_deref(), Some("兜底文本"));
        assert_eq!(p.acc, "兜底文本");
    }

    #[test]
    fn parser_pretty_json_via_lines_also_works() {
        // 逐行喂 pretty JSON：跨行拼接后也能还原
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
}
