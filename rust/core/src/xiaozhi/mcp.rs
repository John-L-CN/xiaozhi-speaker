//! 小智网关 MCP 端点：入站 JSON-RPC 解析、协议响应与本机工具转发。
//!
//! 网关下行帧为 `{"type":"mcp","session_id":...,"payload":{...}}`，本模块按同一外壳回包。
//! 协议状态机（`service`）与线格式（`wire`）只依赖 JSON-RPC 2.0 / MCP 公开协议常量；
//! 本机能力经 `service::ToolHost` 注入，由 `host::SpeakerTools` 对接项目的工具层。
//! 视觉上传配置属于单次会话，由调用方持有的 [`VisionConfig`] 保存。

mod host;
mod service;
#[cfg(test)]
mod tests;
mod wire;

use std::sync::{Arc, Mutex};

use serde_json::{json, Value};

use crate::engine::{AudioPath, Shared};
use crate::xiaozhi::photo::{self, PhotoCapture, VisionConfig};

/// 处理一条 MCP 报文；通知（无 id）或无效报文返回 `None`。
///
/// 该入口为没有跨连接视觉状态的一次性调用方保留，每次都会创建新的视觉配置。
/// 真实会话请使用 [`handle_for_session`] 传入会话自己的视觉配置。
pub fn handle(
    shared: &Arc<Shared>,
    audio: &Arc<Mutex<AudioPath>>,
    session_id: &str,
    payload: &Value,
) -> Option<String> {
    let vision = Mutex::new(VisionConfig::default());
    handle_inner(
        shared,
        audio,
        session_id,
        payload,
        &vision,
        photo::photo_capture(),
    )
}

/// 处理会话内的 MCP 报文，并读写该会话的视觉配置。
pub fn handle_for_session(
    shared: &Arc<Shared>,
    audio: &Arc<Mutex<AudioPath>>,
    session_id: &str,
    payload: &Value,
    vision: &Mutex<VisionConfig>,
) -> Option<String> {
    handle_inner(
        shared,
        audio,
        session_id,
        payload,
        vision,
        photo::photo_capture(),
    )
}

/// 新连接建立时重置视觉配置，避免沿用上一会话的地址与 token。
pub fn clear_vision(vision: &Mutex<VisionConfig>) {
    let mut current = match vision.lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };
    *current = VisionConfig::default();
}

fn handle_inner(
    shared: &Arc<Shared>,
    audio: &Arc<Mutex<AudioPath>>,
    session_id: &str,
    payload: &Value,
    vision: &Mutex<VisionConfig>,
    capture: Option<PhotoCapture>,
) -> Option<String> {
    let host = host::SpeakerTools { shared, audio };
    let endpoint = service::Endpoint::new(&host, vision, capture);
    let reply = endpoint.respond(payload)?;
    Some(envelope(session_id, reply))
}

/// 编码小智 WebSocket 的 MCP 外壳；不依赖 `proto` 模块，保持 MCP 实现自包含。
fn envelope(session_id: &str, payload: Value) -> String {
    json!({
        "type": "mcp",
        "session_id": session_id,
        "payload": payload
    })
    .to_string()
}
