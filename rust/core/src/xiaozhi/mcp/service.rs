//! MCP 端点状态机：版本握手、工具目录、工具调用与视觉配置。
//!
//! 这里不直接依赖引擎、网络或全局相机回调；本机能力由 [`ToolHost`] 注入。

use std::sync::Mutex;

use serde_json::{json, Value};

use crate::xiaozhi::photo::{self, PhotoCapture, VisionConfig};

use super::wire::{self, Dialect, RpcRequest};

/// 协议层需要的本机能力接口。
pub(super) trait ToolHost {
    /// 当前用户是否允许 AI 拍照（决定能力声明与工具目录）。
    fn allow_photo(&self) -> bool;

    /// 当前可用的工具描述列表（每个元素是 MCP 工具对象）。
    fn tool_catalog(&self) -> Vec<Value>;

    /// 执行一次工具调用，返回 MCP `tools/call` 的 `result` 对象。
    fn invoke(
        &self,
        params: &Value,
        vision: &Mutex<VisionConfig>,
        capture: Option<PhotoCapture>,
    ) -> Value;

    /// 输出协议层日志（由宿主决定日志去向）。
    fn log(&self, level: &str, message: &str);
}

/// 一个会话的 MCP 端点。
pub(super) struct Endpoint<'a, H: ToolHost> {
    host: &'a H,
    vision: &'a Mutex<VisionConfig>,
    capture: Option<PhotoCapture>,
}

impl<'a, H: ToolHost> Endpoint<'a, H> {
    pub(super) fn new(
        host: &'a H,
        vision: &'a Mutex<VisionConfig>,
        capture: Option<PhotoCapture>,
    ) -> Self {
        Self {
            host,
            vision,
            capture,
        }
    }

    /// 处理一条 JSON-RPC 报文；通知（无 id）或无效报文返回 `None`。
    pub(super) fn respond(&self, message: &Value) -> Option<Value> {
        let request = RpcRequest::parse(message)?;
        let dialect = request.dialect();
        let id = request.id.clone();
        let reply = match request.method {
            "server/discover" => wire::success(id, self.discover()),
            "initialize" => wire::success(id, self.initialize(request.params)),
            "ping" => wire::success(id, json!({})),
            "tools/list" => wire::success(id, self.list_tools(request.params, dialect)),
            "tools/call" => wire::success(id, self.call_tool(request.params, dialect)),
            other => wire::failure(
                id,
                wire::METHOD_NOT_FOUND,
                format!("unsupported mcp method: {other}"),
            ),
        };
        Some(reply)
    }

    fn discover(&self) -> Value {
        let mut capabilities = json!({ "tools": {} });
        if self.host.allow_photo() {
            capabilities["extensions"] = json!({ wire::VISION_EXTENSION: {} });
        }
        let result = json!({
            "supportedVersions": [wire::MODERN_VERSION, wire::LEGACY_VERSION],
            "capabilities": capabilities,
            "ttlMs": wire::TTL_MS,
            "cacheScope": wire::CACHE_SCOPE
        });
        // 版本探测使用现代结果元数据，便于新旧网关都能识别服务端信息。
        wire::decorate(result, Dialect::Modern)
    }

    fn initialize(&self, params: &Value) -> Value {
        let announced = params
            .get("capabilities")
            .and_then(|capabilities| capabilities.get("vision"))
            .and_then(photo::parse_vision_config);
        self.update_vision(announced, "initialize");
        json!({
            "protocolVersion": wire::LEGACY_VERSION,
            "capabilities": { "tools": {} },
            "serverInfo": {
                "name": wire::SERVER_NAME,
                "version": crate::VERSION
            }
        })
    }

    fn list_tools(&self, params: &Value, dialect: Dialect) -> Value {
        if self.host.allow_photo() {
            self.host.log("debug", "MCP tools/list 已包含 self.camera.take_photo");
        }
        let cursor = params.get("cursor").and_then(Value::as_str).unwrap_or("");
        let mut result = if dialect.is_modern() && !cursor.is_empty() {
            // 工具目录一次全部给出，因此现代协议的第二页为空。
            json!({ "tools": [] })
        } else {
            json!({ "tools": self.host.tool_catalog() })
        };
        if dialect.is_modern() {
            result["ttlMs"] = json!(wire::TTL_MS);
            result["cacheScope"] = json!(wire::CACHE_SCOPE);
        }
        wire::decorate(result, dialect)
    }

    fn call_tool(&self, params: &Value, dialect: Dialect) -> Value {
        if dialect.is_modern() {
            let announced = params
                .get("_meta")
                .and_then(|meta| meta.get(wire::CLIENT_CAPABILITIES_KEY))
                .and_then(|capabilities| capabilities.get("extensions"))
                .and_then(|extensions| extensions.get(wire::VISION_EXTENSION))
                .and_then(photo::parse_vision_config);
            self.update_vision(announced, "tools/call");
        }
        let result = self.host.invoke(params, self.vision, self.capture);
        wire::decorate(result, dialect)
    }

    fn update_vision(&self, announced: Option<VisionConfig>, source: &str) {
        let Some(config) = announced else { return };
        let mut current = match self.vision.lock() {
            Ok(guard) => guard,
            Err(poisoned) => poisoned.into_inner(),
        };
        if *current == config {
            return;
        }
        *current = config;
        drop(current);
        self.host
            .log("info", &format!("视觉服务配置已更新（{source}）"));
    }
}
