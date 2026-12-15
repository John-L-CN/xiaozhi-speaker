//! 小智 AI 云端链路：OTA → WebSocket → 协议帧 → 会话。
//!
//! 分层：
//! - [`ota`]：拿 wss 地址/token 或激活码（纯 HTTP，可单测解析）
//! - [`proto`]：JSON 报文编解码（纯字符串，可单测）
//! - [`ws`]：可中断的阻塞 WebSocket（wss 走 rustls）
//! - [`session`]：把上面三样串成一条会话（连接/握手/上行/下行/打断/重连）

pub mod mcp;
pub mod ota;
pub mod photo;
pub mod proto;
pub mod session;
pub mod ws;
