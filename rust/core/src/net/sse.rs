//! OpenAI 兼容 SSE 的容错解析。
//!
//! 真实世界里的流式响应并不整齐，这里要能吃下的形态：
//! - `data: {...}` / `data:{...}`（空格有无都行）；
//! - `data: [DONE]` 结束标记；
//! - 心跳空行、`event: message` / `id:` / `retry:` / `: ping` 注释行；
//! - 同一条事件被拆成多行 `data:`（SSE 规范里用换行连接，个别代理会拆 JSON）；
//! - 服务端不支持流式时，直接给一整段 JSON（无 `data:` 前缀）。

use serde_json::Value;

/// 单行载荷上限，防止异常服务端把内存撑爆。
const MAX_PAYLOAD_CHARS: usize = 256 * 1024;

/// 取出该行的 data 载荷（已去掉前缀与两侧空白）。
///
/// 无 `data:` 前缀但看起来像 JSON 的行也会原样返回（兼容一次性的整段响应）。
pub(crate) fn data_payload(line: &str) -> Option<&str> {
    if line.len() > MAX_PAYLOAD_CHARS {
        return None;
    }
    let l = line.trim_end_matches(['\r', '\n']);
    if let Some(rest) = l.strip_prefix("data:") {
        let p = rest.strip_prefix(' ').unwrap_or(rest).trim();
        return if p.is_empty() { None } else { Some(p) };
    }
    let t = l.trim();
    if t.is_empty()
        || t.starts_with("event:")
        || t.starts_with("id:")
        || t.starts_with("retry:")
        || t.starts_with(':')
    {
        return None;
    }
    Some(t)
}

/// 是否结束标记 `data: [DONE]`（`[DONE]` 带不带前缀都认）。
pub fn is_done(line: &str) -> bool {
    matches!(data_payload(line), Some("[DONE]"))
}

/// 把多行 data 载荷拼成一条完整事件（SSE 规范：换行连接）。
pub fn join_data(payloads: &[&str]) -> String {
    payloads.join("\n")
}

/// `content` 既可能是字符串，也可能是分片数组（`[{type:"text",text:".."}]`）。
fn content_str(v: &Value) -> Option<String> {
    match v {
        Value::String(s) => {
            if s.is_empty() {
                None
            } else {
                Some(s.clone())
            }
        }
        Value::Array(items) => {
            let mut out = String::new();
            for it in items {
                if let Some(t) = it.get("text").and_then(|t| t.as_str()) {
                    out.push_str(t);
                } else if let Some(s) = it.as_str() {
                    out.push_str(s);
                }
            }
            if out.is_empty() {
                None
            } else {
                Some(out)
            }
        }
        _ => None,
    }
}

/// 从一条已解析的载荷里抽取增量文本。
///
/// 兼容：`choices[0].delta.content`、`choices[0].message.content`、
/// `choices[0].text`（completion 风格），以及顶层 `delta.content` / `text`。
pub(crate) fn delta_from_payload(payload: &str) -> Option<String> {
    if payload == "[DONE]" {
        return None;
    }
    let v: Value = serde_json::from_str(payload).ok()?;

    // 有些兼容层会把错误塞在 200 的流里，先排除
    if v.get("error").is_some() {
        return None;
    }

    if let Some(choices) = v.get("choices").and_then(|c| c.as_array()) {
        for c in choices {
            if let Some(t) = c
                .get("delta")
                .and_then(|d| d.get("content"))
                .and_then(content_str)
            {
                return Some(t);
            }
            if let Some(t) = c
                .get("message")
                .and_then(|m| m.get("content"))
                .and_then(content_str)
            {
                return Some(t);
            }
            if let Some(t) = c.get("text").and_then(content_str) {
                return Some(t);
            }
        }
    }

    // 顶层兼容（部分自建网关直接给 {"delta":{...}} 或 {"text":".."}）
    if let Some(t) = v
        .get("delta")
        .and_then(|d| d.get("content"))
        .and_then(content_str)
    {
        return Some(t);
    }
    v.get("text").and_then(content_str)
}

/// 解析 OpenAI 兼容 SSE 行，取增量文本。
///
/// `data: {"choices":[{"delta":{"content":"你"}}]}` → `Some("你")`；
/// 非文本事件（心跳、`[DONE]`、空 delta）→ `None`。
pub fn chat_delta(line: &str) -> Option<String> {
    let p = data_payload(line)?;
    delta_from_payload(p)
}

/// 截断过长的错误体，避免把整页 HTML 塞进 UI。
fn truncate(s: &str, max: usize) -> String {
    let mut out: String = s.chars().take(max).collect();
    if s.chars().count() > max {
        out.push('…');
    }
    out
}

/// 只认「合法 JSON 里的错误字段」；不合法 JSON / 正常数据块一律 `None`。
///
/// 流式解析必须用这个而不是 [`error_from_payload`]，否则被拆行的 JSON 碎片会被误判成错误。
pub(crate) fn json_error(payload: &str) -> Option<String> {
    if payload == "[DONE]" {
        return None;
    }
    let v: Value = serde_json::from_str(payload).ok()?;
    if let Some(err) = v.get("error") {
        if let Some(m) = err.get("message").and_then(|m| m.as_str()) {
            return Some(m.to_string());
        }
        if let Some(m) = err.as_str() {
            return Some(m.to_string());
        }
        if err.is_object() || err.is_array() {
            return Some(truncate(&err.to_string(), 300));
        }
    }
    if let Some(m) = v.get("message").and_then(|m| m.as_str()) {
        return Some(m.to_string());
    }
    if let Some(m) = v.get("detail").and_then(|m| m.as_str()) {
        return Some(m.to_string());
    }
    // 正常的数据块 / 非错误对象
    None
}

/// 从载荷里提取错误信息（含非 JSON 的 HTTP 错误体）。
pub(crate) fn error_from_payload(payload: &str) -> Option<String> {
    if payload == "[DONE]" {
        return None;
    }
    if let Some(e) = json_error(payload) {
        return Some(e);
    }
    if serde_json::from_str::<Value>(payload).is_ok() {
        // 合法 JSON 但不是错误结构
        return None;
    }
    // 非 JSON 的错误体（"Bad Gateway"、HTML 错误页……）
    let t = payload.trim();
    if t.is_empty() {
        return None;
    }
    if t.starts_with('<') {
        return Some("服务端返回了 HTML 错误页（非 JSON）".to_string());
    }
    Some(truncate(t, 300))
}

/// 解析错误：`data: {"error":{"message":"..."}}`、`{"error":"..."}`、
/// `{"message":"..."}`，或 HTTP 错误体（纯文本 / HTML）→ `Some(msg)`。
pub fn chat_error(line: &str) -> Option<String> {
    let p = data_payload(line)?;
    error_from_payload(p)
}

/// 兜底：把整段响应体当 JSON 解析出完整文本（服务端不支持流式时）。
pub(crate) fn complete_text(body: &str) -> Option<String> {
    let body = body.trim();
    if body.is_empty() {
        return None;
    }
    if let Some(t) = delta_from_payload(body) {
        return Some(t);
    }
    // 花括号定位：忽略前后杂质/多行 pretty JSON
    let start = body.find('{')?;
    let end = body.rfind('}')?;
    if end <= start {
        return None;
    }
    delta_from_payload(&body[start..=end])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn delta_openai_stream_chunk() {
        let line = r#"data: {"id":"x","choices":[{"delta":{"content":"你"}}]}"#;
        assert_eq!(chat_delta(line).as_deref(), Some("你"));
    }

    #[test]
    fn delta_without_space_after_colon() {
        assert_eq!(
            chat_delta(r#"data:{"choices":[{"delta":{"content":"好"}}]}"#).as_deref(),
            Some("好")
        );
    }

    #[test]
    fn delta_empty_content_is_none() {
        assert_eq!(
            chat_delta(r#"data: {"choices":[{"delta":{"content":""}}]}"#),
            None
        );
        assert_eq!(
            chat_delta(r#"data: {"choices":[{"delta":{"role":"assistant"}}]}"#),
            None
        );
        assert_eq!(chat_delta(r#"data: {"choices":[{"delta":{"content":null}}]}"#), None);
    }

    #[test]
    fn delta_message_and_text_styles() {
        assert_eq!(
            chat_delta(r#"data: {"choices":[{"message":{"content":"整段回复"}}]}"#).as_deref(),
            Some("整段回复")
        );
        assert_eq!(
            chat_delta(r#"data: {"choices":[{"text":"completion"}]}"#).as_deref(),
            Some("completion")
        );
        assert_eq!(
            chat_delta(r#"{"choices":[{"message":{"content":"裸 JSON 行"}}]}"#).as_deref(),
            Some("裸 JSON 行")
        );
    }

    #[test]
    fn delta_content_array_parts() {
        let line = r#"data: {"choices":[{"delta":{"content":[{"type":"text","text":"分段"},{"type":"text","text":"文本"}]}}]}"#;
        assert_eq!(chat_delta(line).as_deref(), Some("分段文本"));
    }

    #[test]
    fn delta_ignores_noise_lines() {
        assert_eq!(chat_delta(""), None);
        assert_eq!(chat_delta("   "), None);
        assert_eq!(chat_delta("event: message"), None);
        assert_eq!(chat_delta("id: 42"), None);
        assert_eq!(chat_delta(": ping"), None);
        assert_eq!(chat_delta("[DONE]"), None);
        assert_eq!(chat_delta("data: [DONE]"), None);
        assert_eq!(chat_delta("data:"), None);
        assert_eq!(chat_delta("data: not-json-at-all"), None);
    }

    #[test]
    fn done_marker_variants() {
        assert!(is_done("data: [DONE]"));
        assert!(is_done("data:[DONE]"));
        assert!(is_done("data: [DONE]\r"));
        assert!(is_done("[DONE]"));
        assert!(!is_done(r#"data: {"choices":[]}"#));
        assert!(!is_done(""));
    }

    #[test]
    fn multi_line_data_joined() {
        // 换行落在 JSON 结构空白处：拼起来仍合法
        let ok = [r#"{"choices":[{"delta":{"content":"你""#, r#"}}]}"#];
        assert_eq!(
            chat_delta(&format!("data: {}", join_data(&ok))).as_deref(),
            Some("你")
        );

        // 换行落在字符串内部：带换行不合法，去掉换行才还原
        let split = [r#"{"choices":[{"delta":{"content":"拆"#, r#"行"}}]}"#];
        assert_eq!(chat_delta(&format!("data: {}", join_data(&split))), None);
        assert_eq!(
            chat_delta(&format!("data: {}", split.concat())).as_deref(),
            Some("拆行")
        );

        assert_eq!(join_data(&["a", "b"]), "a\nb");
    }

    #[test]
    fn error_shapes() {
        assert_eq!(
            chat_error(r#"data: {"error":{"message":"额度不足"}}"#).as_deref(),
            Some("额度不足")
        );
        assert_eq!(
            chat_error(r#"data: {"error":"模型不存在"}"#).as_deref(),
            Some("模型不存在")
        );
        assert_eq!(
            chat_error(r#"{"message":"参数错误"}"#).as_deref(),
            Some("参数错误")
        );
        assert_eq!(
            chat_error(r#"data: {"detail":"Not Found"}"#).as_deref(),
            Some("Not Found")
        );
        // HTTP 错误体
        assert_eq!(chat_error("Bad Gateway").as_deref(), Some("Bad Gateway"));
        assert!(chat_error("<html><body>500</body></html>")
            .unwrap()
            .contains("HTML"));
        // 正常块不应被当成错误
        assert_eq!(chat_error(r#"data: {"choices":[{"delta":{"content":"嗨"}}]}"#), None);
        assert_eq!(chat_error("data: [DONE]"), None);
        assert_eq!(chat_error("event: message"), None);
    }

    #[test]
    fn complete_text_fallback() {
        assert_eq!(
            complete_text(r#"{"choices":[{"message":{"content":"一次性回复"}}]}"#).as_deref(),
            Some("一次性回复")
        );
        assert_eq!(
            complete_text(
                "{\n  \"choices\": [\n    { \"message\": { \"content\": \"pretty\" } }\n  ]\n}"
            )
            .as_deref(),
            Some("pretty")
        );
        assert_eq!(complete_text("not json"), None);
        assert_eq!(complete_text(""), None);
    }

    #[test]
    fn huge_line_is_ignored() {
        let huge = format!("data: {{\"x\":\"{}\"}}", "a".repeat(MAX_PAYLOAD_CHARS));
        assert_eq!(chat_delta(&huge), None);
    }
}
