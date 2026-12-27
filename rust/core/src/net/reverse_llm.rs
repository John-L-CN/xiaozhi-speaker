//! 逆向网页 LLM 的统一适配层。
//!
//! 豆包/DeepSeek 网页端都不提供 OpenAI Function Calling；这里把工具清单和调用
//! 约定注入提示词，再把模型的 JSON 输出解析回 [`ToolCall`]。
//! 挂载工具时先完整缓冲回复再决定是工具调用还是普通回答，避免“普通文字后跟
//! 工具 JSON”时提前播报成功；未挂载工具时仍按增量流式返回。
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

pub(super) fn flatten(messages: &[ChatMessage], tools: &[Value]) -> String {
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

/// 从一段文本里找出平衡的 JSON 对象（跳过字符串与转义），返回对象切片。
fn json_object_at(text: &str, start: usize) -> Option<(usize, Value)> {
    let bytes = text.as_bytes();
    let mut depth = 0i32;
    let mut in_string = false;
    let mut escaped = false;
    for i in start..bytes.len() {
        let b = bytes[i];
        if in_string {
            if escaped {
                escaped = false;
            } else if b == b'\\' {
                escaped = true;
            } else if b == b'"' {
                in_string = false;
            }
            continue;
        }
        match b {
            b'"' => in_string = true,
            b'{' => depth += 1,
            b'}' => {
                depth -= 1;
                if depth == 0 {
                    let raw = &text[start..=i];
                    let v: Value = serde_json::from_str(raw).ok()?;
                    return Some((i + 1, v));
                }
            }
            _ => {}
        }
    }
    None
}

/// 找出回复中的工具调用 JSON：整段 JSON、代码围栏，或普通文字后跟的工具 JSON。
/// 返回 `Ok(Some(calls))` 表示是工具调用；`Ok(None)` 表示普通文本；
/// `Err(())` 表示出现了 tool_calls 标记但解析失败。
fn extract_if_tool_call(text: &str) -> Result<Option<Vec<ToolCall>>, ()> {
    let trimmed = text.trim();
    let stripped = strip_code_fence(trimmed);
    let mut candidates: Vec<Value> = Vec::new();
    if stripped.starts_with('{') {
        if let Ok(v) = serde_json::from_str::<Value>(stripped) {
            if v.get("tool_calls").is_some() {
                candidates.push(v);
            } else {
                return Ok(None);
            }
        }
    }
    if candidates.is_empty() && text.contains("\"tool_calls\"") {
        let mut offset = 0usize;
        while let Some(rel) = text[offset..].find('{') {
            let start = offset + rel;
            if let Some((next, v)) = json_object_at(text, start) {
                if v.get("tool_calls").is_some() {
                    candidates.push(v);
                }
                offset = next;
            } else {
                offset = start + 1;
            }
            if offset >= text.len() {
                break;
            }
        }
        if candidates.is_empty() {
            return Err(());
        }
    }
    let Some(obj) = candidates.last() else {
        return Ok(None);
    };
    let arr = obj.get("tool_calls").and_then(|x| x.as_array()).ok_or(())?;
    if arr.is_empty() {
        return Err(());
    }
    let mut calls = Vec::with_capacity(arr.len());
    for (i, item) in arr.iter().enumerate() {
        let f = item.get("function").unwrap_or(item);
        let name = f
            .get("name")
            .and_then(|x| x.as_str())
            .unwrap_or("")
            .trim()
            .to_string();
        let arguments = parse_arguments(f.get("arguments"));
        calls.push(ToolCall {
            id: format!("call_reverse_{}", i + 1),
            name,
            arguments,
        });
    }
    Ok(Some(calls))
}

#[cfg(test)]
fn parse_calls(text: &str, allowed: &[String]) -> Option<Vec<ToolCall>> {
    let calls = extract_if_tool_call(text).ok().flatten()?;
    if calls.iter().any(|c| !allowed.iter().any(|a| a == &c.name)) {
        return None;
    }
    Some(calls)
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
    let prompt = flatten(messages, tools);

    route_reply(tools, sink, &|| false, |forward| match provider.as_str() {
        "doubao_web" => doubao_llm::chat(&cfg.files_dir, &cfg.model, &prompt, cfg.timeout_ms, forward),
        "deepseek_web" => {
            let effort = cfg.reasoning_effort.trim().to_ascii_lowercase();
            deepseek_web::chat(&cfg.api_key, &prompt, matches!(effort.as_str(), "low" | "medium" | "high"),
                cfg.enable_native_search, cfg.timeout_ms, forward)
        }
        other => Err(format!("未知的逆向 LLM 通道：{}", other)),
    })
}

pub(crate) fn dialog_turn(
    dialog: &mut super::web_dialog::WebDialog,
    cfg: &LlmConfig,
    manual: &str,
    dynamic: &str,
    messages: &[ChatMessage],
    tools: &[Value],
    cancelled: &dyn Fn() -> bool,
    sink: &mut dyn FnMut(&str) -> bool,
) -> Result<ChatTurnResult, String> {
    route_reply(tools, sink, cancelled, |forward| {
        dialog.request(cfg, manual, dynamic, messages, tools, forward)
    })
}

// 挂载工具时不提前把普通文字送往口播/字幕：先完整解析，确认不是工具调用再一次性送出。
// 这样“普通文字 + 工具 JSON”不会先把“已处理”念出来，也不会漏执行工具。
// 未挂载工具时仍逐增量流式送出。
fn route_reply(
    tools: &[Value],
    sink: &mut dyn FnMut(&str) -> bool,
    cancelled: &dyn Fn() -> bool,
    request: impl FnOnce(&mut dyn FnMut(&str) -> bool) -> Result<String, String>,
) -> Result<ChatTurnResult, String> {
    if tools.is_empty() {
        let text = request(&mut |delta| sink(delta))?;
        if text.trim().is_empty() {
            return Err("模型没有返回内容".to_string());
        }
        return Ok(ChatTurnResult {
            text,
            tool_calls: Vec::new(),
        });
    }

    let text = request(&mut |_| !cancelled())?;
    if cancelled() {
        return Err("已取消".to_string());
    }
    if text.trim().is_empty() {
        return Err("模型没有返回内容".to_string());
    }
    match extract_if_tool_call(&text) {
        Ok(Some(tool_calls)) => Ok(ChatTurnResult {
            text: String::new(),
            tool_calls,
        }),
        Ok(None) => {
            if !sink(&text) {
                return Err("已取消".to_string());
            }
            Ok(ChatTurnResult {
                text,
                tool_calls: Vec::new(),
            })
        }
        Err(()) => Err("模型返回了无法执行的工具指令".into()),
    }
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

#[test]
fn routes_plain_text_and_never_emits_tool_json() {
    let tools = [json!({"name":"alarm"})];
    let chunks = std::cell::RefCell::new(Vec::new());
    let mut sink = |s: &str| {
        chunks.borrow_mut().push(s.to_owned());
        true
    };
    let plain = route_reply(&tools, &mut sink, &|| false, |send: &mut dyn FnMut(&str) -> bool| {
        send("你好");
        send("世界");
        Ok("你好世界".into())
    })
    .unwrap();
    assert_eq!(plain.text, "你好世界");
    assert!(plain.tool_calls.is_empty());
    assert_eq!(*chunks.borrow(), ["你好世界"]);

    let result = route_reply(&tools, &mut sink, &|| false, |send: &mut dyn FnMut(&str) -> bool| {
        let data = r#"{"tool_calls":[{"name":"alarm","arguments":{}}]}"#;
        send(" ");
        send(&data[..1]);
        send(&data[1..]);
        Ok(data.into())
    })
    .unwrap();
    assert_eq!(result.tool_calls.len(), 1);
    assert!(result.text.is_empty());
    // 工具指令内容不进入口播/字幕
    assert_eq!(*chunks.borrow(), ["你好世界"]);

    // 混合内容：普通文字后跟工具 JSON 时，不把前缀提前送给口播，并且仍然执行工具。
    let mixed = "好的，我马上帮你处理。
{\"tool_calls\":[{\"name\":\"alarm\",\"arguments\":{}}]}";
    let result = route_reply(&tools, &mut sink, &|| false, |send: &mut dyn FnMut(&str) -> bool| {
        for ch in mixed.chars() {
            send(&ch.to_string());
        }
        Ok(mixed.to_string())
    })
    .unwrap();
    assert_eq!(result.tool_calls.len(), 1);
    assert!(result.text.is_empty());
    assert_eq!(*chunks.borrow(), ["你好世界"]);

    // 普通文字后跟代码围栏工具 JSON 同样处理
    let fenced = "马上执行
```json
{\"tool_calls\":[{\"name\":\"alarm\",\"arguments\":{}}]}
```";
    let result = route_reply(&tools, &mut sink, &|| false, |send: &mut dyn FnMut(&str) -> bool| {
        send(fenced);
        Ok(fenced.to_string())
    })
    .unwrap();
    assert_eq!(result.tool_calls.len(), 1);
    assert_eq!(*chunks.borrow(), ["你好世界"]);

    // 参数畸形：保留原始参数交给工具层校验失败并回传模型，不再整段当普通文本念出来
    let result = route_reply(&tools, &mut sink, &|| false, |send: &mut dyn FnMut(&str) -> bool| {
        let data = r#"{"tool_calls":[{"name":"alarm","arguments":"broken"}]}"#;
        send(data);
        Ok(data.into())
    })
    .unwrap();
    assert_eq!(result.tool_calls.len(), 1);
    assert_eq!(result.tool_calls[0].arguments, "broken");
    assert!(result.text.is_empty());

    // 多工具混合：未知工具和缺失名称交给工具层返回错误结果，不影响其他调用
    let multi = r#"{"tool_calls":[{"name":"alarm","arguments":{}},{"name":"rm_rf","arguments":{}},{"arguments":{}}]}"#;
    let result = route_reply(&tools, &mut sink, &|| false, |send: &mut dyn FnMut(&str) -> bool| {
        send(multi);
        Ok(multi.into())
    })
    .unwrap();
    assert_eq!(result.tool_calls.len(), 3);
    assert_eq!(result.tool_calls[0].name, "alarm");
    assert_eq!(result.tool_calls[1].name, "rm_rf");
    assert_eq!(result.tool_calls[2].name, "");

    // tool_calls 标记存在但 JSON 无法解析：报错，不能把普通文字当最终答案播报
    let broken = "好的，已处理 {\"tool_calls\":[";
    let mut spoken = String::new();
    let err = route_reply(&tools, &mut |s| {
        spoken.push_str(s);
        true
    }, &|| false, |send: &mut dyn FnMut(&str) -> bool| {
        send(broken);
        Ok(broken.to_string())
    });
    assert!(err.is_err());
    assert!(spoken.is_empty());

    // 取消时中止请求并返回错误
    let mut calls = 0usize;
    let res = route_reply(&tools, &mut sink, &|| true, |send: &mut dyn FnMut(&str) -> bool| {
        calls += 1;
        assert!(!send("x"));
        Ok("不应采用".into())
    });
    assert!(res.is_err());
    assert_eq!(calls, 1);
}
