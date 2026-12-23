//! 共享本机控制工具层：同时服务「小智 MCP (`xiaozhi/mcp.rs`)」与「直连模式 OpenAI Function Calling」。
//!
//! 包含全部 17 个 `self.*` 工具定义与执行逻辑：
//! 1. `self.get_device_status`
//! 2. `self.audio_speaker.set_volume`
//! 3. `self.audio_speaker.adjust_volume`
//! 4. `self.device.set_brightness`
//! 5. `self.device.adjust_brightness`
//! 6. `self.device.screen`
//! 7. `self.device.open_app`
//! 8. `self.device.close_app`
//! 9. `self.music.play`
//! 10. `self.music.search_playlists`
//! 11. `self.music.play_playlist`
//! 12. `self.music.control`
//! 13. `self.alarm.set`
//! 14. `self.audio.play_url`
//! 15. `self.book.play`
//! 16. `self.book.list`
//! 17. `self.camera.take_photo`（当 `allow_photo == true` 时暴露）

use std::sync::{Arc, Mutex};
use std::time::Instant;

use serde_json::{json, Value};

use crate::book::{self, BookPlayRequest};
use crate::config::LlmCfg;
use crate::engine::{AudioPath, Shared};
use crate::event::Event;
use crate::memory;
use crate::music::{self, is_valid_http_url, Track};
use crate::net::llm::{self, LlmConfig};
use crate::net::search::{self, SearchConfig};
use crate::xiaozhi::photo::{self, PhotoCapture, VisionConfig};

/// 一次工具调用的结构化结果。
#[derive(Clone, Debug)]
pub struct ToolExecResult {
    pub content: Value,
    pub is_error: bool,
    pub ends_conversation: bool,
}

impl ToolExecResult {
    fn ok(content: Value, ends_conversation: bool) -> Self {
        Self {
            content,
            is_error: false,
            ends_conversation,
        }
    }

    fn err(content: Value) -> Self {
        Self {
            content,
            is_error: true,
            ends_conversation: false,
        }
    }

    pub fn into_mcp_json(self) -> Value {
        let text = serde_json::to_string(&self.content).unwrap_or_else(|_| "{}".into());
        json!({
            "content": [{ "type": "text", "text": text }],
            "isError": self.is_error
        })
    }
}

/// 拍照工具的执行通道：小智模式走网关 `VisionConfig`，直连模式走多模态 LLM。
pub enum PhotoBackend<'a> {
    XiaozhiVision(&'a Mutex<VisionConfig>),
    DirectLlm,
}

/// OpenAI 规范名（用下划线替换 `.`）↔ 规范工具名映射表。
const CANONICAL_TOOL_NAMES: &[&str] = &[
    "self.get_device_status",
    "self.audio_speaker.set_volume",
    "self.audio_speaker.adjust_volume",
    "self.device.set_brightness",
    "self.device.adjust_brightness",
    "self.device.screen",
    "self.device.open_app",
    "self.device.close_app",
    "self.music.play",
    "self.music.search_playlists",
    "self.music.play_playlist",
    "self.music.control",
    "self.alarm.set",
    "self.audio.play_url",
    "self.book.play",
    "self.book.list",
    "self.camera.take_photo",
    "self.memory.save",
    "self.memory.delete",
    "self.web.search",
];

/// 判断直连模式是否应对大模型请求透传原生 `enable_search: true`（如通义千问 DashScope）。
pub fn should_use_native_search(llm: &LlmCfg) -> bool {
    if !llm.web_search_enabled {
        return false;
    }
    let mode = llm.web_search_mode.trim().to_ascii_lowercase();
    if mode == "native" {
        return true;
    }
    if mode == "tool" {
        return false;
    }
    // auto：通义千问 DashScope 且未单独配置第三方搜索源时走原生搜索
    let is_dashscope = llm.provider.eq_ignore_ascii_case("qwen")
        || llm.endpoint.to_ascii_lowercase().contains("dashscope");
    let custom_search_src = !llm.search_provider.trim().is_empty()
        && !llm.search_provider.eq_ignore_ascii_case("builtin");
    is_dashscope && !custom_search_src
}

/// 判断直连模式是否应挂载 `self.web.search` 搜索工具。
pub fn should_mount_search_tool(llm: &LlmCfg) -> bool {
    llm.web_search_enabled && !should_use_native_search(llm)
}

/// 把 `self.music.play` 转成 OpenAI 兼容函数名 `self_music_play`。
pub fn to_openai_tool_name(canonical: &str) -> String {
    canonical.replace('.', "_")
}

/// 把 OpenAI 函数名（如 `self_music_play`）或原始名还原为规范名（如 `self.music.play`）。
pub fn normalize_tool_name(raw: &str) -> String {
    let trimmed = raw.trim();
    if CANONICAL_TOOL_NAMES.contains(&trimmed) {
        return trimmed.to_string();
    }
    for &c in CANONICAL_TOOL_NAMES {
        if to_openai_tool_name(c) == trimmed {
            return c.to_string();
        }
    }
    trimmed.to_string()
}

/// 返回供小智 MCP `tools/list` 使用的工具描述数组。
pub fn mcp_tools_list(audio: &Arc<Mutex<AudioPath>>) -> Value {
    let (book_ready, allow_photo) = {
        let a = audio.lock().unwrap();
        (a.cfg.book.ready(), a.cfg.xiaozhi.allow_photo)
    };
    mcp_tools_list_flags(book_ready, allow_photo)
}

pub fn mcp_tools_list_flags(book_ready: bool, allow_photo: bool) -> Value {
    let mut tools = vec![
        json!({
            "name": "self.get_device_status",
            "description": "获取糖包音箱当前设备状态（版本号、对话状态、界面主题、音乐源配置、绘本服务与连接模式）",
            "inputSchema": {
                "type": "object",
                "properties": {}
            }
        }),
        json!({
            "name": "self.audio_speaker.set_volume",
            "description": "设置音箱媒体播放音量（0 到 100 的整数百分比）",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "volume": {
                        "type": "integer",
                        "minimum": 0,
                        "maximum": 100,
                        "description": "目标音量百分比，0 为静音，100 为最大"
                    }
                },
                "required": ["volume"]
            }
        }),
        json!({
            "name": "self.audio_speaker.adjust_volume",
            "description": "相对调整音箱媒体音量：direction 为 up（大一点/调高）、down（小一点/调低）、mute（静音）或 unmute（取消静音）。用户要求音量调大/调小时优先调用本工具。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "direction": {
                        "type": "string",
                        "enum": ["up", "down", "mute", "unmute"],
                        "description": "调整方向"
                    }
                },
                "required": ["direction"]
            }
        }),
        json!({
            "name": "self.device.set_brightness",
            "description": "设置音箱屏幕亮度（0 到 100 的整数百分比）。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "brightness": {
                        "type": "integer",
                        "minimum": 0,
                        "maximum": 100,
                        "description": "目标亮度百分比，0 最暗，100 最亮"
                    }
                },
                "required": ["brightness"]
            }
        }),
        json!({
            "name": "self.device.adjust_brightness",
            "description": "相对调整屏幕亮度：direction 为 up（调亮一点）或 down（调暗一点）。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "direction": {
                        "type": "string",
                        "enum": ["up", "down"],
                        "description": "调整方向"
                    }
                },
                "required": ["direction"]
            }
        }),
        json!({
            "name": "self.device.screen",
            "description": "打开或关闭音箱屏幕（应用层亮屏/黑屏）。action 为 on（打开屏幕/亮屏）或 off（关闭屏幕/熄屏）。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": {
                        "type": "string",
                        "enum": ["on", "off"],
                        "description": "屏幕开关动作"
                    }
                },
                "required": ["action"]
            }
        }),
        json!({
            "name": "self.device.open_app",
            "description": "在音箱所在设备上打开一个已安装的应用（如设置、相机、浏览器、微信、哔哩哔哩等）。name 填应用中文名或包名。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "name": {
                        "type": "string",
                        "description": "应用名称（中文名或包名），例如：设置、微信、哔哩哔哩"
                    }
                },
                "required": ["name"]
            }
        }),
        json!({
            "name": "self.device.close_app",
            "description": "关闭设备上的应用并回到桌面；name 省略或为空表示回到桌面/关闭当前应用。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "name": {
                        "type": "string",
                        "description": "可选，要关闭的应用名称或包名；留空则回到桌面"
                    }
                }
            }
        }),
        json!({
            "name": "self.music.play",
            "description": "通过洛雪音乐接口搜索并播放歌曲。可传歌名、歌手名，以及 play_mode（如需单曲循环/循环播放某首歌请传 single）。拿到结果后，请简洁向用户播报「现在为你播放」及歌名和歌手。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "keyword": {
                        "type": "string",
                        "description": "要搜索播放的歌曲名或关键词，例如：晴天 周杰伦"
                    },
                    "artist": {
                        "type": "string",
                        "description": "可选歌手名"
                    },
                    "play_mode": {
                        "type": "string",
                        "enum": ["order", "single", "shuffle"],
                        "description": "播放模式：order 顺序播放，single 单曲循环（循环播放某首歌时必传），shuffle 随机播放"
                    }
                },
                "required": ["keyword"]
            }
        }),
        json!({
            "name": "self.music.search_playlists",
            "description": "按关键词模糊搜索音乐歌单（如睡前、助眠、放松、跑步、开车、学习、经典老歌等），返回最多 5 个编号歌单并缓存在音箱本地。拿到结果后，请向用户简洁播报这些歌单的编号与名称，并询问用户想播放哪一个；等用户选择后再调用 self.music.play_playlist。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "query": {
                        "type": "string",
                        "description": "歌单主题、场景、心情或关键词，支持模糊搜索，例如：睡前、助眠、开车、老歌"
                    },
                    "limit": {
                        "type": "integer",
                        "minimum": 1,
                        "maximum": 10,
                        "description": "返回歌单数量，默认 5"
                    },
                    "source": {
                        "type": "string",
                        "enum": ["all", "tx", "wy", "kw", "kg"],
                        "description": "可选指定平台，默认 all 多平台聚合模糊匹配"
                    }
                },
                "required": ["query"]
            }
        }),
        json!({
            "name": "self.music.play_playlist",
            "description": "播放指定歌单内的歌曲，支持顺序播放（order）或随机播放（shuffle）。可传 index（最近一次 search_playlists 返回的 1~5 编号）、playlist_id + source，或直接传 keyword 模糊匹配并播放。拿到结果后，请简洁向用户播报「现在为你播放歌单」及歌单名称。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "index": {
                        "type": "integer",
                        "minimum": 1,
                        "maximum": 10,
                        "description": "最近一次 search_playlists 返回的歌单序号（从 1 开始）"
                    },
                    "playlist_id": {
                        "type": "string",
                        "description": "可选歌单 ID（需搭配 source）"
                    },
                    "source": {
                        "type": "string",
                        "enum": ["tx", "wy", "kw", "kg"],
                        "description": "可选歌单所属平台"
                    },
                    "keyword": {
                        "type": "string",
                        "description": "可选歌单名称或主题模糊关键词"
                    },
                    "play_mode": {
                        "type": "string",
                        "enum": ["order", "shuffle", "single"],
                        "description": "播放模式：order 顺序播放（默认），shuffle 随机播放，single 单曲循环"
                    }
                }
            }
        }),
        json!({
            "name": "self.music.control",
            "description": "控制音箱当前音乐/歌单/绘本播放：暂停、继续、上一首/上一集、下一首/下一集、停止，或切换播放模式（loop_single 单曲循环、loop_order 顺序播放/取消循环、shuffle 随机播放）。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": {
                        "type": "string",
                        "enum": ["pause", "resume", "prev", "next", "stop", "loop_single", "loop_order", "shuffle"],
                        "description": "控制动作或播放模式"
                    }
                },
                "required": ["action"]
            }
        }),
        json!({
            "name": "self.alarm.set",
            "description": "在音箱上新建一个闹钟",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "hour": { "type": "integer", "minimum": 0, "maximum": 23, "description": "小时（24小时制）" },
                    "minute": { "type": "integer", "minimum": 0, "maximum": 59, "description": "分钟" },
                    "label": { "type": "string", "description": "闹钟备注标题" },
                    "tomorrow": { "type": "boolean", "description": "是否指定为明天" }
                },
                "required": ["hour", "minute"]
            }
        }),
        json!({
            "name": "self.audio.play_url",
            "description": "让音箱直接播放指定的 HTTP/HTTPS 音频直链 URL（例如由外部绘本、故事或播客 MCP 返回的 MP3 播放地址）。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "url": { "type": "string", "description": "完整的 http:// 或 https:// 音频流直链 URL" },
                    "title": { "type": "string", "description": "可选曲目/章节标题" },
                    "album": { "type": "string", "description": "可选专辑/绘本名称" }
                },
                "required": ["url"]
            }
        }),
    ];
    if allow_photo {
        tools.push(photo_tool_spec());
    }
    if book_ready {
        tools.push(json!({
            "name": "self.book.play",
            "description": "从家庭绘本馆直接搜索并播放绘本或故事 MP3 音频。只要用户想听绘本或故事，必须调用本工具，音箱会自动开始播放并支持连播下一集。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "query": { "type": "string", "description": "绘本或故事关键词，例如：小猪佩奇 下雪了" },
                    "album": { "type": "string", "description": "可选绘本专辑名" },
                    "chapter": { "type": "string", "description": "可选具体章节或故事名" },
                    "index": { "type": "integer", "minimum": 1, "description": "可选集数（从 1 开始）" },
                    "random": { "type": "boolean", "description": "是否随机播放一本绘本" },
                    "resume": { "type": "boolean", "description": "是否从上次进度继续播放" }
                }
            }
        }));
        tools.push(json!({
            "name": "self.book.list",
            "description": "列出家庭绘本馆已有的绘本专辑列表，可按关键词筛选。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "keyword": { "type": "string", "description": "可选筛选关键词" },
                    "limit": { "type": "integer", "minimum": 1, "maximum": 50, "description": "返回数量上限" }
                }
            }
        }));
    }
    Value::Array(tools)
}

fn photo_tool_spec() -> Value {
    json!({
        "name": "self.camera.take_photo",
        "description": "用本机摄像头拍一张当前画面，并返回画面的文字描述。用户问「你看到了什么」「我手上拿的是什么」「前面有人吗」这类需要看画面的问题时调用。把具体问题放进 question；camera 默认 0（通常后置），用户说「看看我」时可试 1（通常前置）。每次只拍一张，不要用这个工具拍视频或反复连拍。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "question": {
                    "type": "string",
                    "description": "想让视觉服务回答的关于画面问题，例如「桌上有什么」「我手里拿着什么」"
                },
                "camera": {
                    "type": "integer",
                    "minimum": 0,
                    "description": "摄像头编号，默认 0；0 通常后置，1 通常前置"
                }
            },
            "required": ["question"]
        }
    })
}

/// 返回供 OpenAI Function Calling 使用的 `tools` 数组（函数名中的 `.` 已替换为 `_`）。
/// 直连模式按开关额外挂载长期记忆与联网搜索工具（不暴露给小智官方 MCP）。
pub fn openai_tools_schema(audio: &Arc<Mutex<AudioPath>>) -> Vec<Value> {
    let llm_cfg = { audio.lock().unwrap().cfg.llm.clone() };
    let list = mcp_tools_list(audio);
    let mut specs: Vec<Value> = list.as_array().cloned().unwrap_or_default();

    if llm_cfg.memory_enabled {
        specs.push(json!({
            "name": "self.memory.save",
            "description": "保存一条关于用户的长期记忆（例如喜好、家庭成员、日常习惯、重要事实），以后跨对话都会记住。内容请写成简洁的一句陈述。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "content": { "type": "string", "description": "要记住的简洁事实，例如：用户喜欢喝美式咖啡" },
                    "category": { "type": "string", "enum": ["preference", "fact", "family", "habit", "other"], "description": "记忆分类，默认 other" }
                },
                "required": ["content"]
            }
        }));
        specs.push(json!({
            "name": "self.memory.delete",
            "description": "删除/遗忘一条之前记住的长期记忆。当用户说「忘掉某件事」或信息已过时时调用。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "id": { "type": "string", "description": "可选，记忆 ID" },
                    "keyword": { "type": "string", "description": "可选，要遗忘内容的关键词" }
                }
            }
        }));
    }

    if should_mount_search_tool(&llm_cfg) {
        specs.push(json!({
            "name": "self.web.search",
            "description": "联网搜索最新信息（新闻、实时价格、赛事结果、近期事件、百科事实等）。遇到不确定或需要实时数据时主动调用。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "query": { "type": "string", "description": "简洁准确的中文搜索关键词" },
                    "count": { "type": "integer", "minimum": 1, "maximum": 6, "description": "返回结果条数，默认 5" }
                },
                "required": ["query"]
            }
        }));
    }

    specs
        .iter()
        .filter_map(|item| {
            let name = item.get("name")?.as_str()?;
            let desc = item.get("description").and_then(|d| d.as_str()).unwrap_or("");
            let schema = item
                .get("inputSchema")
                .cloned()
                .unwrap_or_else(|| json!({ "type": "object", "properties": {} }));
            Some(json!({
                "type": "function",
                "function": {
                    "name": to_openai_tool_name(name),
                    "description": desc,
                    "parameters": schema
                }
            }))
        })
        .collect()
}

fn log_info(shared: &Arc<Shared>, msg: &str) {
    shared.push_event(Event::Log {
        level: "info".into(),
        msg: msg.into(),
    });
}

fn short_text(s: &str) -> String {
    let t = s.trim();
    if t.chars().count() <= 40 {
        return t.to_string();
    }
    format!("{}…", t.chars().take(40).collect::<String>())
}

fn pick_str(v: &Value, keys: &[&str]) -> String {
    for k in keys {
        if let Some(s) = v.get(*k).and_then(|x| x.as_str()) {
            let trimmed = s.trim();
            if !trimmed.is_empty() {
                return trimmed.to_string();
            }
        }
    }
    String::new()
}

fn pick_i32(v: &Value, keys: &[&str], default: i32) -> i32 {
    for k in keys {
        if let Some(n) = v.get(*k).and_then(|x| x.as_i64()) {
            return n.clamp(i32::MIN as i64, i32::MAX as i64) as i32;
        }
        if let Some(n) = v
            .get(*k)
            .and_then(|x| x.as_str())
            .and_then(|s| s.trim().parse::<i32>().ok())
        {
            return n;
        }
    }
    default
}

fn parse_args_from_params(params: &Value) -> Value {
    match params.get("arguments") {
        Some(Value::String(s)) => serde_json::from_str(s).unwrap_or_else(|_| json!({})),
        Some(v) if v.is_object() => v.clone(),
        _ => json!({}),
    }
}

/// 供小智 MCP 委托调用的入口。
pub fn call_tool_for_mcp(
    shared: &Arc<Shared>,
    audio: &Arc<Mutex<AudioPath>>,
    params: &Value,
    vision: &Mutex<VisionConfig>,
    capture: Option<PhotoCapture>,
) -> Value {
    let name = params
        .get("name")
        .and_then(|x| x.as_str())
        .unwrap_or("")
        .trim();
    let args = parse_args_from_params(params);
    execute_tool(
        shared,
        audio,
        name,
        &args,
        PhotoBackend::XiaozhiVision(vision),
        capture,
    )
    .into_mcp_json()
}

/// 供直连模式 LLM Function Calling 调用的入口。
pub fn call_tool_for_direct(
    shared: &Arc<Shared>,
    audio: &Arc<Mutex<AudioPath>>,
    raw_name: &str,
    raw_arguments: &str,
    capture: Option<PhotoCapture>,
) -> ToolExecResult {
    let canonical = normalize_tool_name(raw_name);
    let args: Value = serde_json::from_str(raw_arguments).unwrap_or_else(|_| json!({}));
    execute_tool(
        shared,
        audio,
        &canonical,
        &args,
        PhotoBackend::DirectLlm,
        capture,
    )
}

/// 统一工具执行内核。
pub fn execute_tool(
    shared: &Arc<Shared>,
    audio: &Arc<Mutex<AudioPath>>,
    name: &str,
    args: &Value,
    photo_backend: PhotoBackend<'_>,
    capture: Option<PhotoCapture>,
) -> ToolExecResult {
    match name {
        "self.get_device_status" => {
            let (cfg, state_str) = {
                let a = audio.lock().unwrap();
                (a.cfg.clone(), a.state.as_str())
            };
            ToolExecResult::ok(
                json!({
                    "ok": true,
                    "version": crate::VERSION,
                    "state": state_str,
                    "theme": cfg.ui.theme,
                    "music": {
                        "mode": cfg.music.mode,
                        "source": cfg.music.source,
                        "quality": cfg.music.quality,
                        "ready": cfg.music.ready(),
                        "sourceCount": cfg.music.sources.len(),
                        "activeSourceId": cfg.music.active_source_id
                    },
                    "book": {
                        "enabled": cfg.book.enabled,
                        "ready": cfg.book.ready()
                    },
                    "xiaozhi": {
                        "enabled": cfg.xiaozhi.enabled,
                        "asrMode": cfg.xiaozhi.asr_mode
                    }
                }),
                false,
            )
        }
        "self.audio_speaker.adjust_volume" => {
            let dir = pick_str(args, &["direction", "action", "how"]).to_lowercase();
            let intent = match dir.as_str() {
                "up" | "raise" | "increase" | "higher" | "调高" | "大" | "大一点" => "volumeUp",
                "down" | "lower" | "decrease" | "smaller" | "调低" | "小" | "小一点" => "volumeDown",
                "mute" | "静音" => {
                    audio.lock().unwrap().end_after_playback = true;
                    shared.push_event(Event::Skill {
                        intent: json!({ "intent": "mute", "on": true, "silent": true }),
                    });
                    return ToolExecResult::ok(json!({ "ok": true, "direction": "mute" }), true);
                }
                "unmute" | "取消静音" | "解除静音" => {
                    audio.lock().unwrap().end_after_playback = true;
                    shared.push_event(Event::Skill {
                        intent: json!({ "intent": "mute", "on": false, "silent": true }),
                    });
                    return ToolExecResult::ok(json!({ "ok": true, "direction": "unmute" }), true);
                }
                _ => {
                    return ToolExecResult::err(
                        json!({ "ok": false, "error": format!("不支持的音量调整方向: {}", dir) }),
                    );
                }
            };
            audio.lock().unwrap().end_after_playback = true;
            shared.push_event(Event::Skill {
                intent: json!({ "intent": intent, "silent": true }),
            });
            ToolExecResult::ok(
                json!({
                    "ok": true,
                    "direction": dir,
                    "message": "已调整音量"
                }),
                true,
            )
        }
        "self.device.set_brightness" => {
            let raw = args
                .get("brightness")
                .or_else(|| args.get("percent"))
                .and_then(|x| x.as_i64())
                .unwrap_or(-1);
            if !(0..=100).contains(&raw) {
                return ToolExecResult::err(
                    json!({ "ok": false, "error": "亮度需为 0 到 100 的整数" }),
                );
            }
            shared.push_event(Event::Skill {
                intent: json!({ "intent": "brightnessSet", "percent": raw, "silent": true }),
            });
            ToolExecResult::ok(
                json!({
                    "ok": true,
                    "brightness": raw,
                    "message": format!("已将亮度调到 {}%", raw)
                }),
                false,
            )
        }
        "self.device.adjust_brightness" => {
            let dir = pick_str(args, &["direction", "action", "how"]).to_lowercase();
            let intent = match dir.as_str() {
                "up" | "raise" | "increase" | "brighter" | "调亮" | "亮" => "brightnessUp",
                "down" | "lower" | "decrease" | "dimmer" | "调暗" | "暗" => "brightnessDown",
                _ => {
                    return ToolExecResult::err(
                        json!({ "ok": false, "error": format!("不支持的亮度调整方向: {}", dir) }),
                    );
                }
            };
            shared.push_event(Event::Skill {
                intent: json!({ "intent": intent, "silent": true }),
            });
            ToolExecResult::ok(
                json!({
                    "ok": true,
                    "direction": dir,
                    "message": if intent == "brightnessUp" { "已调亮屏幕" } else { "已调暗屏幕" }
                }),
                false,
            )
        }
        "self.device.screen" => {
            let action = pick_str(args, &["action", "state", "on"]).to_lowercase();
            let intent = match action.as_str() {
                "on" | "open" | "wake" | "true" | "打开" | "亮屏" => "screenOn",
                "off" | "close" | "sleep" | "false" | "关闭" | "熄屏" => "screenOff",
                _ => {
                    return ToolExecResult::err(
                        json!({ "ok": false, "error": format!("不支持的屏幕动作: {}", action) }),
                    );
                }
            };
            shared.push_event(Event::Skill {
                intent: json!({ "intent": intent, "silent": true }),
            });
            ToolExecResult::ok(
                json!({
                    "ok": true,
                    "action": action,
                    "message": if intent == "screenOn" { "已打开屏幕" } else { "已关闭屏幕" }
                }),
                false,
            )
        }
        "self.device.open_app" => {
            let name = pick_str(args, &["name", "app", "package", "package_name", "label"]);
            if name.is_empty() {
                return ToolExecResult::err(json!({ "ok": false, "error": "请提供要打开的应用名称" }));
            }
            shared.push_event(Event::Skill {
                intent: json!({ "intent": "appOpen", "name": name, "silent": true }),
            });
            ToolExecResult::ok(
                json!({
                    "ok": true,
                    "name": name,
                    "message": format!("已请求打开「{}」", name)
                }),
                false,
            )
        }
        "self.device.close_app" => {
            let name = pick_str(args, &["name", "app", "package", "package_name", "label"]);
            shared.push_event(Event::Skill {
                intent: json!({ "intent": "appClose", "name": name, "silent": true }),
            });
            ToolExecResult::ok(
                json!({
                    "ok": true,
                    "name": name,
                    "message": if name.is_empty() {
                        "已回到桌面".to_string()
                    } else {
                        format!("已请求关闭「{}」并回到桌面", name)
                    }
                }),
                false,
            )
        }
        "self.audio_speaker.set_volume" => {
            let raw_vol = args
                .get("volume")
                .and_then(|x| x.as_i64())
                .unwrap_or(50)
                .clamp(0, 100);
            audio.lock().unwrap().end_after_playback = true;
            shared.push_event(Event::Skill {
                intent: json!({
                    "intent": "volumeSet",
                    "percent": raw_vol,
                    "silent": true
                }),
            });
            ToolExecResult::ok(json!({ "ok": true, "volume": raw_vol }), true)
        }
        "self.music.play" => {
            let kw = pick_str(args, &["keyword", "song", "song_name", "query", "name", "title"]);
            let artist = pick_str(args, &["artist", "singer"]);
            let query = if kw.is_empty() {
                artist.clone()
            } else if !artist.is_empty() && !kw.contains(&artist) {
                format!("{} {}", kw, artist)
            } else {
                kw
            };
            let req_mode = {
                let raw_m = pick_str(args, &["play_mode", "playMode", "mode", "loop_mode"]);
                if let Some(m) = music::normalize_play_mode(&raw_m) {
                    m.to_string()
                } else if args.get("loop").and_then(|x| x.as_bool()) == Some(true)
                    || args.get("single_loop").and_then(|x| x.as_bool()) == Some(true)
                {
                    "single".to_string()
                } else {
                    String::new()
                }
            };
            let music_cfg = { audio.lock().unwrap().cfg.music.clone() };
            if !music_cfg.ready() {
                shared.push_event(Event::error(
                    "music",
                    "还没有配置洛雪音乐源地址，请在音箱设置-音乐源里配置",
                ));
                return ToolExecResult::err(json!({
                    "ok": false,
                    "error": "还没有配置洛雪音乐源地址，请先到设置中的音乐源里填写服务地址或直链"
                }));
            }
            if query.trim().is_empty() {
                return ToolExecResult::err(json!({ "ok": false, "error": "请提供想要播放的歌曲名称" }));
            }
            if !shared.is_playing() {
                shared.push_event(Event::MusicCue {
                    text: format!("好的，现在为你搜索{}", query),
                });
            }
            match music::search_and_resolve_with_failover(&music_cfg, &query) {
                Ok(res) => {
                    let display = res.track.display();
                    let tname = res.track.name.clone();
                    let tartist = res.track.artist.clone();
                    let tsrc = res.track.source.clone();
                    let switched_id = if res.switched {
                        res.used_source_id.clone()
                    } else {
                        String::new()
                    };
                    {
                        let mut a = audio.lock().unwrap();
                        if res.switched {
                            a.cfg.music.active_source_id = res.used_source_id.clone();
                            a.cfg.music.sync_legacy_from_active();
                        }
                        a.end_after_playback = true;
                    }
                    if res.switched {
                        shared.push_event(Event::Log {
                            level: "warn".into(),
                            msg: format!("主音源不可用，已自动切换至「{}」", res.used_source_name),
                        });
                    }
                    shared.push_event(Event::MusicPlay {
                        track: res.track,
                        url: res.url,
                        tracks: res.tracks,
                        switched_source_id: switched_id,
                        play_mode: req_mode.clone(),
                        playlist_name: String::new(),
                    });
                    ToolExecResult::ok(
                        json!({
                            "ok": true,
                            "name": tname,
                            "artist": tartist,
                            "source": tsrc,
                            "play_mode": if req_mode.is_empty() { "order" } else { &req_mode },
                            "sourceName": res.used_source_name,
                            "message": if req_mode == "single" {
                                format!("已找到并准备单曲循环播放 {}", display)
                            } else {
                                format!("已找到并准备播放 {}", display)
                            }
                        }),
                        true,
                    )
                }
                Err(e) => {
                    shared.push_event(Event::error("music", &e));
                    ToolExecResult::err(json!({ "ok": false, "error": e }))
                }
            }
        }
        "self.music.search_playlists" => {
            let query = pick_str(args, &["query", "keyword", "q", "tag", "topic"]);
            let limit = args.get("limit").and_then(|x| x.as_u64()).unwrap_or(5).clamp(1, 10) as usize;
            let mut music_cfg = { audio.lock().unwrap().cfg.music.clone() };
            let req_src = pick_str(args, &["source"]);
            if let Some(norm) = music::normalize_source_code(&req_src) {
                music_cfg.source = norm.to_string();
            }
            if query.is_empty() {
                return ToolExecResult::err(
                    json!({ "ok": false, "error": "请提供歌单搜索关键词，如睡前、助眠、跑步或老歌" }),
                );
            }
            match music::search_playlists_fuzzy(&music_cfg, &query, limit) {
                Ok(list) => {
                    audio.lock().unwrap().last_playlists = list.clone();
                    let numbered: Vec<Value> = list
                        .iter()
                        .enumerate()
                        .map(|(i, p)| {
                            json!({
                                "index": i + 1,
                                "id": p.id,
                                "source": p.source,
                                "name": p.name,
                                "author": p.author,
                                "trackCount": p.track_count,
                                "playCount": p.play_count,
                                "desc": p.desc
                            })
                        })
                        .collect();
                    ToolExecResult::ok(
                        json!({
                            "ok": true,
                            "query": query,
                            "count": numbered.len(),
                            "playlists": numbered,
                            "hint": "请向用户简洁播报以上歌单的编号（第1个到第N个）和名称，并询问想播放哪一个，等用户回答后调用 self.music.play_playlist"
                        }),
                        false,
                    )
                }
                Err(e) => {
                    shared.push_event(Event::error("music", &e));
                    ToolExecResult::err(json!({ "ok": false, "error": e }))
                }
            }
        }
        "self.music.play_playlist" => {
            let (music_cfg, cache) = {
                let a = audio.lock().unwrap();
                (a.cfg.music.clone(), a.last_playlists.clone())
            };
            if !music_cfg.ready() {
                return ToolExecResult::err(json!({ "ok": false, "error": "音箱尚未配置可用的音乐源" }));
            }
            let pid = pick_str(args, &["playlist_id", "playlistId", "id"]);
            let psrc = pick_str(args, &["source"]);
            let kw = pick_str(args, &["keyword", "query", "name", "q"]);
            let idx = args.get("index").and_then(|x| x.as_u64()).map(|n| n as u32);
            let raw_mode = pick_str(args, &["play_mode", "playMode", "mode"]);
            let mode = music::normalize_play_mode(&raw_mode).unwrap_or("order").to_string();

            if !shared.is_playing() {
                let hint = if !kw.is_empty() {
                    format!("好的，现在为你搜索{}歌单", kw)
                } else {
                    "好的，现在为你搜索歌单".to_string()
                };
                shared.push_event(Event::MusicCue { text: hint });
            }

            let target = if !pid.is_empty() && !psrc.is_empty() {
                let cached = cache
                    .iter()
                    .find(|p| p.id == pid && p.source.eq_ignore_ascii_case(&psrc));
                Ok(music::Playlist {
                    id: pid,
                    source: music::normalize_source_code(&psrc).unwrap_or(&psrc).to_string(),
                    name: cached.map(|c| c.name.clone()).unwrap_or_else(|| {
                        if kw.is_empty() { "精选歌单".into() } else { kw.clone() }
                    }),
                    author: cached.map(|c| c.author.clone()).unwrap_or_default(),
                    track_count: cached.map(|c| c.track_count).unwrap_or(0),
                    play_count: cached.map(|c| c.play_count).unwrap_or(0),
                    desc: cached.map(|c| c.desc.clone()).unwrap_or_default(),
                })
            } else if let Some(found) = music::match_cached_playlist(&cache, idx, &kw) {
                Ok(found)
            } else if let Some(n) = idx {
                Err(if cache.is_empty() {
                    "当前还没有搜索过歌单，请先调用 self.music.search_playlists 搜索歌单".into()
                } else {
                    format!("上次搜索共 {} 个歌单，没有第 {} 个", cache.len(), n)
                })
            } else if !kw.is_empty() {
                match music::search_playlists_fuzzy(&music_cfg, &kw, 5) {
                    Ok(list) => {
                        audio.lock().unwrap().last_playlists = list.clone();
                        list.into_iter()
                            .next()
                            .ok_or_else(|| format!("未找到「{}」相关歌单", kw))
                    }
                    Err(e) => Err(e),
                }
            } else {
                Err("请提供歌单序号 index、playlist_id 或关键词 keyword".into())
            };

            let playlist = match target {
                Ok(p) => p,
                Err(e) => return ToolExecResult::err(json!({ "ok": false, "error": e })),
            };
            let t0 = Instant::now();
            match music::play_playlist_with_failover(&music_cfg, &playlist, &mode) {
                Ok(res) => {
                    shared.push_event(Event::Log {
                        level: "info".into(),
                        msg: format!("music playlist resolved in {}ms", t0.elapsed().as_millis()),
                    });
                    let switched_id = if res.switched {
                        res.used_source_id.clone()
                    } else {
                        String::new()
                    };
                    {
                        let mut a = audio.lock().unwrap();
                        if res.switched {
                            a.cfg.music.active_source_id = res.used_source_id.clone();
                            a.cfg.music.sync_legacy_from_active();
                        }
                        a.end_after_playback = true;
                    }
                    let first_display = res.track.display();
                    let first_name = res.track.name.clone();
                    let first_artist = res.track.artist.clone();
                    let pl_name = res.playlist.name.clone();
                    let total = res.tracks.len();
                    shared.push_event(Event::MusicPlay {
                        track: res.track,
                        url: res.url,
                        tracks: res.tracks,
                        switched_source_id: switched_id,
                        play_mode: res.play_mode.clone(),
                        playlist_name: pl_name.clone(),
                    });
                    ToolExecResult::ok(
                        json!({
                            "ok": true,
                            "playlistName": pl_name,
                            "playMode": res.play_mode,
                            "totalTracks": total,
                            "firstTrack": first_name,
                            "artist": first_artist,
                            "message": format!("即将{}歌单《{}》（共 {} 首），首播 {}",
                                if res.play_mode == "shuffle" { "随机播放" } else if res.play_mode == "single" { "单曲循环" } else { "顺序播放" },
                                pl_name, total, first_display)
                        }),
                        true,
                    )
                }
                Err(e) => {
                    shared.push_event(Event::Log {
                        level: "warn".into(),
                        msg: format!("music playlist resolve failed in {}ms: {}", t0.elapsed().as_millis(), e),
                    });
                    shared.push_event(Event::error("music", &e));
                    ToolExecResult::err(json!({ "ok": false, "error": e }))
                }
            }
        }
        "self.camera.take_photo" => {
            let cfg = { audio.lock().unwrap().cfg.clone() };
            if !cfg.xiaozhi.allow_photo {
                let msg = "用户还没有开启「允许 AI 拍照」，请先到设置中打开";
                shared.push_event(Event::error("camera", msg));
                return ToolExecResult::err(json!({ "ok": false, "error": msg }));
            }
            let capture = match capture {
                Some(f) => f,
                None => {
                    let msg = "当前设备没有可用的相机接口";
                    shared.push_event(Event::error("camera", msg));
                    return ToolExecResult::err(json!({ "ok": false, "error": msg }));
                }
            };
            let question = pick_str(args, &["question", "query", "prompt"]);
            let camera = pick_i32(args, &["camera", "camera_index", "cameraId"], 0);

            match photo_backend {
                PhotoBackend::XiaozhiVision(vision) => {
                    let target = vision.lock().unwrap().clone();
                    if !target.is_ready() {
                        let msg = "视觉服务尚未就绪：小智网关还没有下发视觉上传地址";
                        shared.push_event(Event::error("xiaozhi", msg));
                        return ToolExecResult::err(json!({ "ok": false, "error": msg }));
                    }
                    log_info(
                        shared,
                        &format!("小智调用拍照工具：camera={} question={}", camera, short_text(&question)),
                    );
                    let info = crate::xiaozhi::session::device_info(&cfg);
                    match photo::take_photo(
                        &question,
                        camera,
                        &target,
                        &info.mac,
                        &info.client_id,
                        capture,
                    ) {
                        Ok(description) => ToolExecResult::ok(
                            json!({ "ok": true, "description": description }),
                            false,
                        ),
                        Err(e) => {
                            shared.push_event(Event::error("xiaozhi", &e));
                            ToolExecResult::err(json!({ "ok": false, "error": e }))
                        }
                    }
                }
                PhotoBackend::DirectLlm => {
                    let v_ep = if cfg.llm.vision_endpoint.trim().is_empty() {
                        cfg.llm.endpoint.clone()
                    } else {
                        cfg.llm.vision_endpoint.clone()
                    };
                    let v_key = if cfg.llm.vision_api_key.trim().is_empty() {
                        cfg.llm.api_key.clone()
                    } else {
                        cfg.llm.vision_api_key.clone()
                    };
                    let v_model = if cfg.llm.vision_model.trim().is_empty() {
                        cfg.llm.model.clone()
                    } else {
                        cfg.llm.vision_model.clone()
                    };
                    if v_ep.trim().is_empty() {
                        let msg = "未配置多模态视觉模型地址，请在直连设置中填写 LLM 或视觉模型地址";
                        shared.push_event(Event::error("camera", msg));
                        return ToolExecResult::err(json!({ "ok": false, "error": msg }));
                    }
                    log_info(
                        shared,
                        &format!("直连模式调用拍照工具：camera={} question={}", camera, short_text(&question)),
                    );
                    let jpeg = match photo::capture_jpeg(camera, capture) {
                        Ok(b) => b,
                        Err(e) => {
                            shared.push_event(Event::error("camera", &e));
                            return ToolExecResult::err(json!({ "ok": false, "error": e }));
                        }
                    };
                    let v_cfg = LlmConfig {
                        provider: "custom".to_string(),
                        files_dir: std::path::PathBuf::new(),
                        endpoint: v_ep,
                        api_key: v_key,
                        model: v_model,
                        system_prompt: String::new(),
                        max_tokens: cfg.llm.max_tokens.max(300),
                        temperature: 0.3,
                        reasoning_effort: "default".to_string(),
                        enable_native_search: false,
                        timeout_ms: 45_000,
                    };
                    match llm::describe_image(&v_cfg, &jpeg, &question) {
                        Ok(description) => ToolExecResult::ok(
                            json!({ "ok": true, "description": description }),
                            false,
                        ),
                        Err(e) => {
                            shared.push_event(Event::error("camera", &e));
                            ToolExecResult::err(json!({ "ok": false, "error": e }))
                        }
                    }
                }
            }
        }
        "self.audio.play_url" => {
            let url = pick_str(args, &["url", "play_url", "audio_url", "stream_url"]);
            if !is_valid_http_url(&url) {
                return ToolExecResult::err(
                    json!({ "ok": false, "error": "请提供有效的 http:// 或 https:// 音频链接" }),
                );
            }
            let title = pick_str(args, &["title", "name", "chapter"]);
            let album = pick_str(args, &["album", "book", "artist"]);
            let track = Track {
                id: "url".into(),
                name: if title.is_empty() { "在线音频".into() } else { title.clone() },
                artist: album.clone(),
                album: album.clone(),
                source: "direct_url".into(),
                url: url.clone(),
                ..Track::default()
            };
            let display = track.display();
            audio.lock().unwrap().end_after_playback = true;
            shared.push_event(Event::MusicPlay {
                track: track.clone(),
                url,
                tracks: vec![track],
                switched_source_id: String::new(),
                play_mode: String::new(),
                playlist_name: String::new(),
            });
            ToolExecResult::ok(
                json!({
                    "ok": true,
                    "title": display,
                    "album": album,
                    "message": format!("已准备好播放 {}", display)
                }),
                true,
            )
        }
        "self.book.play" => {
            let book_cfg = { audio.lock().unwrap().cfg.book.clone() };
            if !book_cfg.ready() {
                shared.push_event(Event::error("book", "尚未配置并启用家庭绘本馆服务"));
                return ToolExecResult::err(
                    json!({ "ok": false, "error": "音箱尚未配置或启用家庭绘本馆服务" }),
                );
            }
            let req = BookPlayRequest {
                query: pick_str(args, &["query", "keyword", "q", "title", "book"]),
                album: pick_str(args, &["album", "album_title", "book_name"]),
                chapter: pick_str(args, &["chapter", "chapter_title"]),
                album_id: args
                    .get("album_id")
                    .or_else(|| args.get("albumId"))
                    .and_then(|x| x.as_u64())
                    .unwrap_or(0),
                chapter_id: args
                    .get("chapter_id")
                    .or_else(|| args.get("chapterId"))
                    .and_then(|x| x.as_u64())
                    .unwrap_or(0),
                index: args.get("index").and_then(|x| x.as_u64()).unwrap_or(0) as u32,
                random: args.get("random").and_then(|x| x.as_bool()).unwrap_or(false),
                resume: args.get("resume").and_then(|x| x.as_bool()).unwrap_or(false),
            };
            match book::resolve_play(&book_cfg, &req) {
                Ok(r) => {
                    audio.lock().unwrap().end_after_playback = true;
                    shared.push_event(Event::MusicPlay {
                        track: r.track,
                        url: r.url,
                        tracks: r.tracks,
                        switched_source_id: String::new(),
                        play_mode: String::new(),
                        playlist_name: String::new(),
                    });
                    ToolExecResult::ok(
                        json!({
                            "ok": true,
                            "album": r.album_title,
                            "chapter": r.chapter_title,
                            "index": r.chapter_index,
                            "totalChapters": r.total_chapters,
                            "message": format!("即将播放《{}》- {}", r.album_title, r.chapter_title)
                        }),
                        true,
                    )
                }
                Err(e) => {
                    shared.push_event(Event::error("book", &e));
                    ToolExecResult::err(json!({ "ok": false, "error": e }))
                }
            }
        }
        "self.book.list" => {
            let book_cfg = { audio.lock().unwrap().cfg.book.clone() };
            if !book_cfg.ready() {
                return ToolExecResult::err(
                    json!({ "ok": false, "error": "音箱尚未配置或启用家庭绘本馆服务" }),
                );
            }
            let kw = pick_str(args, &["keyword", "q", "query"]);
            let limit = args.get("limit").and_then(|x| x.as_u64()).unwrap_or(20) as u32;
            match book::list_books(&book_cfg, &kw, limit) {
                Ok(books) => ToolExecResult::ok(
                    json!({
                        "ok": true,
                        "count": books.len(),
                        "books": books
                    }),
                    false,
                ),
                Err(e) => ToolExecResult::err(json!({ "ok": false, "error": e })),
            }
        }
        "self.music.control" => {
            let action = pick_str(args, &["action"]);
            let skill_payload = match action.as_str() {
                "pause" => json!({ "intent": "musicPause", "silent": true }),
                "resume" | "play" => json!({ "intent": "musicResume", "silent": true }),
                "prev" | "previous" => json!({ "intent": "musicPrev", "silent": true }),
                "next" | "skip" => json!({ "intent": "musicNext", "silent": true }),
                "stop" => json!({ "intent": "musicStop", "silent": true }),
                "loop_single" | "single" | "repeat_one" => {
                    json!({ "intent": "musicPlayMode", "mode": "single", "silent": true })
                }
                "loop_order" | "order" | "repeat_all" => {
                    json!({ "intent": "musicPlayMode", "mode": "order", "silent": true })
                }
                "shuffle" | "random" => {
                    json!({ "intent": "musicPlayMode", "mode": "shuffle", "silent": true })
                }
                _ => {
                    return ToolExecResult::err(
                        json!({ "ok": false, "error": format!("不支持的音乐控制动作: {}", action) }),
                    );
                }
            };
            shared.push_event(Event::Skill {
                intent: skill_payload,
            });
            ToolExecResult::ok(json!({ "ok": true, "action": action }), false)
        }
        "self.alarm.set" => {
            let hour = args.get("hour").and_then(|x| x.as_i64()).unwrap_or(-1);
            let minute = args.get("minute").and_then(|x| x.as_i64()).unwrap_or(0);
            if !(0..=23).contains(&hour) || !(0..=59).contains(&minute) {
                return ToolExecResult::err(
                    json!({ "ok": false, "error": "闹钟时间无效，请提供 0-23 点和 0-59 分" }),
                );
            }
            let label = pick_str(args, &["label"]);
            let tomorrow = args.get("tomorrow").and_then(|x| x.as_bool()).unwrap_or(false);
            shared.push_event(Event::Skill {
                intent: json!({
                    "intent": "alarm",
                    "hour": hour,
                    "minute": minute,
                    "tomorrow": tomorrow,
                    "label": if label.is_empty() { "闹钟" } else { &label },
                    "silent": true
                }),
            });
            ToolExecResult::ok(
                json!({
                    "ok": true,
                    "hour": hour,
                    "minute": minute,
                    "tomorrow": tomorrow,
                    "label": label
                }),
                false,
            )
        }
        "self.memory.save" => {
            let content = pick_str(args, &["content", "memory", "text", "fact"]);
            let category = pick_str(args, &["category", "type"]);
            let dir = shared.files_dir();
            match memory::save(&dir, &content, &category) {
                Ok(item) => ToolExecResult::ok(
                    json!({
                        "ok": true,
                        "id": item.id,
                        "content": item.content,
                        "category": item.category,
                        "message": format!("已记住：{}", item.content)
                    }),
                    false,
                ),
                Err(e) => ToolExecResult::err(json!({ "ok": false, "error": e })),
            }
        }
        "self.memory.delete" => {
            let key = pick_str(args, &["id", "keyword", "content", "query"]);
            let dir = shared.files_dir();
            match memory::delete(&dir, &key) {
                Ok(n) => ToolExecResult::ok(
                    json!({
                        "ok": true,
                        "deleted": n,
                        "message": if n > 0 { format!("已删除 {} 条相关记忆", n) } else { "未找到匹配的记忆".to_string() }
                    }),
                    false,
                ),
                Err(e) => ToolExecResult::err(json!({ "ok": false, "error": e })),
            }
        }
        "self.web.search" => {
            let query = pick_str(args, &["query", "q", "keyword"]);
            let count = args.get("count").and_then(|x| x.as_u64()).unwrap_or(5).clamp(1, 6) as usize;
            let llm_cfg = { audio.lock().unwrap().cfg.llm.clone() };
            let scfg = SearchConfig {
                provider: llm_cfg.search_provider,
                endpoint: llm_cfg.search_endpoint,
                api_key: llm_cfg.search_api_key,
                timeout_ms: 12_000,
            };
            log_info(shared, &format!("直连模式联网搜索：{}", short_text(&query)));
            match search::web_search(&scfg, &query, count) {
                Ok(hits) => ToolExecResult::ok(
                    json!({
                        "ok": true,
                        "query": query,
                        "count": hits.len(),
                        "results": hits
                    }),
                    false,
                ),
                Err(e) => ToolExecResult::err(json!({ "ok": false, "error": e })),
            }
        }
        other => ToolExecResult::err(json!({ "ok": false, "error": format!("unknown tool: {}", other) })),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::Config;

    fn test_ctx(cfg: Config) -> (Arc<Shared>, Arc<Mutex<AudioPath>>) {
        let shared = Arc::new(Shared::new());
        let dir = std::env::temp_dir().join("xz-tools-test");
        let audio = Arc::new(Mutex::new(AudioPath::new_for_test(cfg, dir)));
        (shared, audio)
    }

    #[test]
    fn name_mapping_roundtrips_all_17_tools() {
        assert_eq!(CANONICAL_TOOL_NAMES.len(), 20);
        for &name in CANONICAL_TOOL_NAMES {
            let oa = to_openai_tool_name(name);
            assert!(!oa.contains('.'), "OpenAI tool name should not contain dot: {}", oa);
            assert_eq!(normalize_tool_name(&oa), name);
            assert_eq!(normalize_tool_name(name), name);
        }
    }

    #[test]
    fn openai_schema_exposes_expected_tools() {
        let mut cfg = Config::default();
        cfg.xiaozhi.allow_photo = true;
        cfg.book.enabled = true;
        cfg.book.base_url = "http://127.0.0.1:3002".into();
        let (_shared, audio) = test_ctx(cfg);
        // 小智 MCP 工具列表保持 17 项，不含直连专属的记忆与搜索工具
        let mcp = mcp_tools_list(&audio);
        assert_eq!(mcp.as_array().unwrap().len(), 17);

        // 直连模式（默认 DeepSeek + 开启记忆与搜索）：17 + 2 记忆 + 1 搜索 = 20 项
        let tools = openai_tools_schema(&audio);
        assert_eq!(tools.len(), 20);
        let names: Vec<&str> = tools
            .iter()
            .filter_map(|t| t["function"]["name"].as_str())
            .collect();
        assert!(names.contains(&"self_music_play"));
        assert!(names.contains(&"self_camera_take_photo"));
        assert!(names.contains(&"self_book_play"));
        assert!(names.contains(&"self_memory_save"));
        assert!(names.contains(&"self_memory_delete"));
        assert!(names.contains(&"self_web_search"));

        // 通义千问 auto 走原生搜索，不挂 self_web_search 工具
        {
            let mut a = audio.lock().unwrap();
            a.cfg.llm.provider = "qwen".into();
            a.cfg.llm.endpoint = "https://dashscope.aliyuncs.com/compatible-mode/v1".into();
        }
        assert!(should_use_native_search(&audio.lock().unwrap().cfg.llm));
        assert!(!should_mount_search_tool(&audio.lock().unwrap().cfg.llm));
    }

    #[test]
    fn direct_tool_call_dispatches_device_and_alarm() {
        let (shared, audio) = test_ctx(Config::default());
        let r1 = call_tool_for_direct(&shared, &audio, "self_audio_speaker_set_volume", r#"{"volume":70}"#, None);
        assert!(!r1.is_error);
        assert!(r1.ends_conversation);
        assert_eq!(r1.content["volume"], 70);

        let r2 = call_tool_for_direct(&shared, &audio, "self_alarm_set", r#"{"hour":7,"minute":30,"label":"起床"}"#, None);
        assert!(!r2.is_error);
        assert_eq!(r2.content["hour"], 7);
    }

    #[test]
    fn direct_photo_calls_multimodal_llm_endpoint() {
        use std::io::{Read, Write};
        use std::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let srv = std::thread::spawn(move || {
            let (mut s, _) = listener.accept().unwrap();
            let _ = s.set_read_timeout(Some(std::time::Duration::from_millis(200)));
            let mut buf = [0u8; 4096];
            let mut req = Vec::new();
            while let Ok(n) = s.read(&mut buf) {
                if n == 0 {
                    break;
                }
                req.extend_from_slice(&buf[..n]);
                if req.windows(4).any(|w| w == b"\r\n\r\n") && req.len() > 200 {
                    break;
                }
            }
            let body = r#"{"choices":[{"message":{"content":"画面里有一台智能音箱"}}]}"#;
            let resp = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                body.len(),
                body
            );
            let _ = s.write_all(resp.as_bytes());
            let _ = s.flush();
            let _ = s.shutdown(std::net::Shutdown::Write);
            std::thread::sleep(std::time::Duration::from_millis(50));
        });

        let mut cfg = Config::default();
        cfg.xiaozhi.allow_photo = true;
        cfg.llm.endpoint = format!("http://{}/v1", addr);
        cfg.llm.model = "gpt-4o-mini".into();
        let (shared, audio) = test_ctx(cfg);

        let res = call_tool_for_direct(
            &shared,
            &audio,
            "self_camera_take_photo",
            r#"{"question":"看到了什么","camera":0}"#,
            Some(|_| Ok(vec![0xFF, 0xD8, 0xFF, 0xD9])),
        );
        let _ = srv.join();
        assert!(!res.is_error, "unexpected error: {:?}", res.content);
        assert_eq!(res.content["description"], "画面里有一台智能音箱");
    }
}
