//! 把项目的本地工具模块接到 MCP 协议层。

use std::sync::{Arc, Mutex};

use serde_json::Value;

use crate::engine::{AudioPath, Shared};
use crate::event::Event;
use crate::xiaozhi::photo::{PhotoCapture, VisionConfig};

use super::service::ToolHost;

pub(super) struct SpeakerTools<'a> {
    pub(super) shared: &'a Arc<Shared>,
    pub(super) audio: &'a Arc<Mutex<AudioPath>>,
}

impl ToolHost for SpeakerTools<'_> {
    fn allow_photo(&self) -> bool {
        self.audio.lock().unwrap().cfg.xiaozhi.allow_photo
    }

    fn tool_catalog(&self) -> Vec<Value> {
        crate::tools::mcp_tools_list(self.audio)
            .as_array()
            .cloned()
            .unwrap_or_default()
    }

    fn invoke(
        &self,
        params: &Value,
        vision: &Mutex<VisionConfig>,
        capture: Option<PhotoCapture>,
    ) -> Value {
        crate::tools::call_tool_for_mcp(self.shared, self.audio, params, vision, capture)
    }

    fn log(&self, level: &str, message: &str) {
        self.shared.push_event(Event::Log {
            level: level.to_string(),
            msg: message.to_string(),
        });
    }
}
