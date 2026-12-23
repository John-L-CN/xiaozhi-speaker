//! MCP 线协议基础：JSON-RPC 2.0 封包、协议版本识别与结果元数据。
//!
//! 本模块只处理 `serde_json::Value`，不访问引擎状态、网络或相机。

use serde_json::{json, Value};

pub(super) const MODERN_VERSION: &str = "2026-07-28";
pub(super) const LEGACY_VERSION: &str = "2024-11-05";
pub(super) const TTL_MS: u64 = 60_000;
pub(super) const CACHE_SCOPE: &str = "private";
pub(super) const VISION_EXTENSION: &str = "me.xiaozhi/vision";
pub(super) const SERVER_NAME: &str = "XiaoZhiSpeaker";
pub(super) const CLIENT_CAPABILITIES_KEY: &str = "io.modelcontextprotocol/clientCapabilities";
pub(super) const METHOD_NOT_FOUND: i32 = -32601;

const PROTOCOL_VERSION_KEY: &str = "io.modelcontextprotocol/protocolVersion";
const SERVER_INFO_KEY: &str = "io.modelcontextprotocol/serverInfo";

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(super) enum Dialect {
    Legacy,
    Modern,
}

impl Dialect {
    pub(super) fn is_modern(self) -> bool {
        matches!(self, Self::Modern)
    }
}

/// 一条带 id 的 JSON-RPC 请求；通知和无效报文不会被解析。
pub(super) struct RpcRequest<'a> {
    pub(super) id: Value,
    pub(super) method: &'a str,
    pub(super) params: &'a Value,
}

impl<'a> RpcRequest<'a> {
    pub(super) fn parse(message: &'a Value) -> Option<Self> {
        let fields = message.as_object()?;
        let id = fields.get("id").filter(|value| !value.is_null())?.clone();
        let method = fields.get("method").and_then(Value::as_str).unwrap_or("");
        let params = fields.get("params").unwrap_or(&Value::Null);
        Some(Self { id, method, params })
    }

    pub(super) fn dialect(&self) -> Dialect {
        let declared = self
            .params
            .get("_meta")
            .and_then(|meta| meta.get(PROTOCOL_VERSION_KEY))
            .and_then(Value::as_str);
        if declared == Some(MODERN_VERSION) {
            Dialect::Modern
        } else {
            Dialect::Legacy
        }
    }
}

pub(super) fn success(id: Value, result: Value) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "result": result
    })
}

pub(super) fn failure(id: Value, code: i32, message: impl AsRef<str>) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "error": {
            "code": code,
            "message": message.as_ref()
        }
    })
}

/// 现代协议在结果上附带完成状态与服务端信息；旧协议保持结果原样。
pub(super) fn decorate(result: Value, dialect: Dialect) -> Value {
    if !dialect.is_modern() {
        return result;
    }
    match result {
        Value::Object(mut fields) => {
            fields.insert("resultType".into(), Value::String("complete".into()));
            fields.insert(
                "_meta".into(),
                json!({
                    SERVER_INFO_KEY: {
                        "name": SERVER_NAME,
                        "version": crate::VERSION
                    }
                }),
            );
            Value::Object(fields)
        }
        other => other,
    }
}
