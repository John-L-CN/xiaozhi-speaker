//! 逆向网页 LLM 的统一适配层。
//!
//! 豆包/DeepSeek 网页端都不提供 OpenAI Function Calling；这里把工具清单和调用
//! 约定注入提示词，再把模型的 JSON 输出解析回 [`ToolCall`]。只有工具调用时
//! 才缓冲整段输出（避免把工具 JSON 念出来），普通对话仍逐字流式返回。
//!
//! 统一提示词约定是独立设计，与任何第三方项目的内部提示词无关。

use serde_json::{json, Value};

use crate::net::{deepseek_web, doubao_llm};
use crate::net::llm::{ChatMessage, ChatTurnResult, LlmConfig, ToolCall};

pub fn is_reverse_provider(provider: &str) -> bool {
    matches!(
        provider.trim().to_ascii_lowercase().as_str(),
        "doubao_web" | "deepseek_web"
    )
}

fn content_text(v: &Value) -> String {
    match v {
        Value::Null => String::new(),
        Value::String(s) => s.clone(),
        Value::Array(items) => {
            let mut out = String::new();
            for item in items {
                if let Some(s) = item.as_str() {
                    out.push_str(s);
                } else if let Some(s) = item.get("text").and_then(|x| x.as_str()) {
                    out.push_str(s);
                } else if let Some(s) = item
                    .get("text")
                    .and_then(|x| x.get("value"))
                    .and_then(|x| x.as_str())
                {
                    out.push_str(s);
                }
            }
            out
        }
        other => other.to_string(),
    }
}

fn tool_name(tool: &Value) -> String {
    tool.get("function")
        .and_then(|f| f.get("name"))
        .or_else(|| tool.get("name"))
        .and_then(|x| x.as_str())
        .unwrap_or("")
        .trim()
        .to_string()
}

fn tool_summary(tool: &Value) -> Value {
    if let Some(f) = tool.get("function") {
        json!({
            "name": f.get("name").cloned().unwrap_or(Value::Null),
            "description": f.get("description").cloned().unwrap_or(Value::Null),
            "parameters": f.get("parameters").cloned().unwrap_or(Value::Null),
        })
    } else {
        json!({
            "name": tool.get("name").cloned().unwrap_or(Value::Null),
            "description": tool.get("description").cloned().unwrap_or(Value::Null),
            "parameters": tool.get("parameters").cloned().unwrap_or(Value::Null),
        })
    }
}

fn flatten(messages: &[ChatMessage], tools: &[Value]) -> String {
    let mut parts: Vec<String> = Vec::new();
    for m in messages {
        let text = content_text(&m.content);
        let role = m.role.trim().to_ascii_lowercase();
        match role.as_str() {
            "system" => {
                if !text.trim().is_empty() {
                    parts.push(format!("【系统设定】\n{}", text.trim()));
                }
            }
            "assistant" => {
                if !m.tool_calls.is_empty() {
                    let calls: Vec<Value> = m
                        .tool_calls
                        .iter()
                        .map(|tc| json!({ "name": tc.name, "arguments": tc.arguments }))
                        .collect();
                    parts.push(format!(
                        "助手请求调用工具：{}",
                        serde_json::to_string(&calls).unwrap_or_default()
                    ));
                }
                if !text.trim().is_empty() {
                    parts.push(format!("助手：{}", text.trim()));
                }
            }
            "tool" => {
                let id = m.tool_call_id.as_deref().unwrap_or("");
                parts.push(format!(
                    "工具执行结果{}：{}",
                    if id.is_empty() { String::new() } else { format!("（{}）", id) },
                    text.trim()
                ));
            }
            _ => {
                if !text.trim().is_empty() {
                    parts.push(format!("用户：{}", text.trim()));
                }
            }
        }
    }

    if !tools.is_empty() {
        let summaries: Vec<Value> = tools.iter().map(tool_summary).collect();
        let tool_json = serde_json::to_string(&summaries).unwrap_or_else(|_| "[]".into());
        parts.push(format!(
            "【本机工具】\n以下是这台智能音箱可执行的工具，仅在用户请求需要时调用：\n{}\n\
【工具调用格式】\n\
如果需要调用一个或多个工具，助手必须只输出以下 JSON 对象，不要输出 Markdown 代码块、解释或其它文字：\n\
{{\"tool_calls\":[{{\"name\":\"工具名\",\"arguments\":{{}}}}]}}\n\
一次可调用多个工具，arguments 必须是 JSON 对象；工具名必须来自上面的清单。\n\
不需要调用工具时，直接用自然口语回答用户，不要输出任何 JSON。",
            tool_json
        ));
    }

    parts.push("请根据以上全部对话继续回复。".to_string());
    parts.join("\n\n")
}

fn strip_code_fence(s: &str) -> &str {
    let t = s.trim();
    if let Some(rest) = t.strip_prefix("```") {
        let rest = rest
            .strip_prefix("json")
            .or_else(|| rest.strip_prefix("JSON"))
            .unwrap_or(rest)
            .trim_start_matches(['\r', '\n']);
        if let Some(end) = rest.rfind("```") {
            return rest[..end].trim();
        }
        return rest.trim();
    }
    t
}

fn parse_arguments(v: Option<&Value>) -> String {
    match v {
        Some(Value::String(s)) => {
            if s.trim().is_empty() {
                "{}".to_string()
            } else {
                s.clone()
            }
        }
        Some(other) => other.to_string(),
        None => "{}".to_string(),
    }
}

fn parse_calls(text: &str, allowed: &[String]) -> Option<Vec<ToolCall>> {
    let t = strip_code_fence(text);
    if !t.starts_with('{') {
        return None;
    }
    let end = t.rfind('}')?;
    let obj: Value = serde_json::from_str(&t[..=end]).ok()?;
    let mut raw: Vec<(String, String)> = Vec::new();
    if let Some(arr) = obj.get("tool_calls").and_then(|x| x.as_array()) {
        for item in arr {
            let f = item.get("function").unwrap_or(item);
            let name = f.get("name").and_then(|x| x.as_str()).unwrap_or("").trim();
            if name.is_empty() {
                continue;
            }
            raw.push((name.to_string(), parse_arguments(f.get("arguments"))));
        }
    } else {
        let f = obj.get("function").unwrap_or(&obj);
        let name = f.get("name").and_then(|x| x.as_str()).unwrap_or("").trim();
        if !name.is_empty() && f.get("arguments").is_some() {
            raw.push((name.to_string(), parse_arguments(f.get("arguments"))));
        }
    }
    if raw.is_empty() {
        return None;
    }
    if raw.iter().any(|(name, _)| !allowed.iter().any(|a| a == name)) {
        return None;
    }
    Some(
        raw.into_iter()
            .enumerate()
            .map(|(i, (name, arguments))| ToolCall {
                id: format!("call_reverse_{}", i + 1),
                name,
                arguments,
            })
            .collect(),
    )
}

pub fn stream_chat_with_tools(
    cfg: &LlmConfig,
    messages: &[ChatMessage],
    tools: &[Value],
    sink: &mut dyn FnMut(&str) -> bool,
) -> Result<ChatTurnResult, String> {
    if messages.is_empty() {
        return Err("没有要说的话".to_string());
    }
    let provider = cfg.provider.trim().to_ascii_lowercase();
    let use_tools = !tools.is_empty();
    let prompt = flatten(messages, tools);

    let mut buffered = String::new();
    let mut on_delta = |delta: &str| -> bool {
        if use_tools {
            buffered.push_str(delta);
            true
        } else {
            sink(delta)
        }
    };

    let full = match provider.as_str() {
        "doubao_web" => {
            doubao_llm::chat(&cfg.files_dir, &cfg.model, &prompt, cfg.timeout_ms, &mut on_delta)?
        }
        "deepseek_web" => {
            let effort = cfg.reasoning_effort.trim().to_ascii_lowercase();
            let thinking = matches!(effort.as_str(), "low" | "medium" | "high");
            deepseek_web::chat(
                &cfg.api_key,
                &prompt,
                thinking,
                cfg.enable_native_search,
                cfg.timeout_ms,
                &mut on_delta,
            )?
        }
        other => return Err(format!("未知的逆向 LLM 通道：{}", other)),
    };
    drop(on_delta);

    let text = if use_tools { buffered } else { full };
    if text.trim().is_empty() {
        return Err("模型没有返回内容".to_string());
    }

    if use_tools {
        let allowed: Vec<String> = tools.iter().map(tool_name).filter(|n| !n.is_empty()).collect();
        if let Some(mut calls) = parse_calls(&text, &allowed) {
            for (i, tc) in calls.iter_mut().enumerate() {
                tc.id = format!("call_reverse_{}", i + 1);
            }
            return Ok(ChatTurnResult {
                text: String::new(),
                tool_calls: calls,
            });
        }
        // 不是工具调用：把完整回复补发给 UI/TTS。
        if !sink(&text) {
            return Ok(ChatTurnResult {
                text,
                tool_calls: Vec::new(),
            });
        }
    }

    Ok(ChatTurnResult {
        text,
        tool_calls: Vec::new(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tools() -> Vec<Value> {
        vec![json!({
            "type": "function",
            "function": {
                "name": "music_play",
                "description": "播放歌曲",
                "parameters": {"type": "object", "properties": {"query": {"type": "string"}}}
            }
        })]
    }

    #[test]
    fn parses_tool_calls_and_rejects_unknown_tool() {
        let allowed = vec!["music_play".to_string()];
        let calls = parse_calls(
            r#"```json
{"tool_calls":[{"name":"music_play","arguments":{"query":"周杰伦"}}]}
```"#,
            &allowed,
        )
        .unwrap();
        assert_eq!(calls.len(), 1);
        assert_eq!(calls[0].name, "music_play");
        assert_eq!(calls[0].arguments, r#"{"query":"周杰伦"}"#);

        assert!(parse_calls(r#"{"tool_calls":[{"name":"rm_rf","arguments":{}}]}"#, &allowed).is_none());
        assert!(parse_calls("直接回答", &allowed).is_none());
    }

    #[test]
    fn flatten_contains_system_history_tools_and_tool_result() {
        let msgs = vec![
            ChatMessage::system("你是助手"),
            ChatMessage::user("放首歌"),
            ChatMessage::assistant(""),
            ChatMessage::tool_result("call_reverse_1", r#"{"ok":true}"#),
        ];
        let prompt = flatten(&msgs, &tools());
        assert!(prompt.contains("【系统设定】"));
        assert!(prompt.contains("用户：放首歌"));
        assert!(prompt.contains("【本机工具】"));
        assert!(prompt.contains("music_play"));
        assert!(prompt.contains(r#"工具执行结果（call_reverse_1）：{"ok":true}"#));
        assert!(prompt.contains("不要在调用工具时输出 Markdown") || prompt.contains("不要输出 Markdown 代码块"));
    }
}
