//! 小智 MCP（Model Context Protocol, JSON-RPC 2.0）端侧工具处理。
//!
//! 服务端通过 `{"type":"mcp","session_id":...,"payload":{...}}` 下发 JSON-RPC 请求：
//! - `server/discover` / `initialize` / `ping`：协议握手与能力声明；
//! - `tools/list`：暴露音箱本机能力（音量、音乐搜索/播放、播放控制、闹钟、设备状态）；
//! - `tools/call`：在后台线程执行工具，向核心投递事件并返回 MCP 标准文本结果。

use std::sync::{Arc, Mutex};
use std::time::Instant;

use serde_json::{json, Value};

use crate::book::{self, BookPlayRequest};
use crate::engine::{AudioPath, Shared};
use crate::event::Event;
use crate::music::{self, is_valid_http_url, Track};
use crate::xiaozhi::photo::{self, PhotoCapture, VisionConfig};
use crate::xiaozhi::proto;

const MCP_VERSION_MODERN: &str = "2026-07-28";
const MCP_VERSION_LEGACY: &str = "2024-11-05";
const META_PROTOCOL_VERSION: &str = "io.modelcontextprotocol/protocolVersion";
const META_CLIENT_CAPABILITIES: &str = "io.modelcontextprotocol/clientCapabilities";
const META_SERVER_INFO: &str = "io.modelcontextprotocol/serverInfo";
/// 视觉扩展：设备声明后，网关才会下发视觉上传地址与 token。
const META_VISION_EXTENSION: &str = "me.xiaozhi/vision";
const SERVER_NAME: &str = "XiaoZhiSpeaker";
const CACHE_TTL_MS: u64 = 60_000;

/// 处理一条 MCP JSON-RPC 消息；若属于通知（无 id）或无 payload 则返回 None。
///
/// 不保存视觉地址的便捷入口，主要给单测和旧调用方使用；真实会话走
/// [`handle_for_session`]，视觉配置保存在会话自己的状态里。
pub fn handle(
    shared: &Arc<Shared>,
    audio: &Arc<Mutex<AudioPath>>,
    session_id: &str,
    payload: &Value,
) -> Option<String> {
    let vision = Mutex::new(VisionConfig::default());
    handle_inner(shared, audio, session_id, payload, &vision, photo::photo_capture())
}

/// 处理会话内的一条 MCP 请求，并读写该会话的视觉配置。
pub fn handle_for_session(
    shared: &Arc<Shared>,
    audio: &Arc<Mutex<AudioPath>>,
    session_id: &str,
    payload: &Value,
    vision: &Mutex<VisionConfig>,
) -> Option<String> {
    handle_inner(shared, audio, session_id, payload, vision, photo::photo_capture())
}

/// 新连接建立时清掉上一会话的视觉地址，避免拿旧 token 上传。
pub fn clear_vision(vision: &Mutex<VisionConfig>) {
    *vision.lock().unwrap() = VisionConfig::default();
}

fn handle_inner(
    shared: &Arc<Shared>,
    audio: &Arc<Mutex<AudioPath>>,
    session_id: &str,
    payload: &Value,
    vision: &Mutex<VisionConfig>,
    capture: Option<PhotoCapture>,
) -> Option<String> {
    if !payload.is_object() {
        return None;
    }
    let id = match payload.get("id") {
        Some(v) if !v.is_null() => v.clone(),
        _ => return None,
    };
    let method = payload.get("method").and_then(|x| x.as_str()).unwrap_or("");
    let params = payload.get("params").unwrap_or(&Value::Null);
    let modern = is_modern_mcp(params);

    let reply_payload = match method {
        // 新版网关先探测版本；这里连同结果元数据一起回，兼容两种版本。
        "server/discover" => {
            let result = json!({
                "supportedVersions": [MCP_VERSION_MODERN, MCP_VERSION_LEGACY],
                "capabilities": server_capabilities(audio),
                "ttlMs": CACHE_TTL_MS,
                "cacheScope": "private"
            });
            ok_json(id, with_modern_meta(result, true))
        }
        "initialize" => {
            // 旧版网关把视觉配置放在 initialize.params.capabilities.vision。
            if apply_legacy_vision(vision, params) {
                log_info(shared, "收到小智视觉服务配置（旧版 initialize 下发）");
            }
            ok_json(
                id,
                json!({
                    "protocolVersion": MCP_VERSION_LEGACY,
                    "capabilities": { "tools": {} },
                    "serverInfo": {
                        "name": SERVER_NAME,
                        "version": crate::VERSION
                    }
                }),
            )
        }
        "ping" => ok_json(id, json!({})),
        "tools/list" => {
            if audio.lock().unwrap().cfg.xiaozhi.allow_photo {
                shared.push_event(Event::Log {
                    level: "debug".into(),
                    msg: "MCP tools/list 已包含 self.camera.take_photo".into(),
                });
            }
            ok_json(
                id,
                with_modern_meta(tools_list_result(audio, params, modern), modern),
            )
        }
        "tools/call" => {
            // 新版每条 tools/call 都会带 _meta ... extensions["me.xiaozhi/vision"]。
            if modern && apply_modern_vision(vision, params) {
                log_info(shared, "收到小智视觉服务配置（新版 tools/call 下发）");
            }
            let result = call_tool(shared, audio, params, vision, capture);
            ok_json(id, with_modern_meta(result, modern))
        }
        other => err_json(id, -32601, &format!("unsupported mcp method: {}", other)),
    };

    Some(proto::mcp_envelope(session_id, reply_payload))
}

fn is_modern_mcp(params: &Value) -> bool {
    params
        .get("_meta")
        .and_then(|m| m.get(META_PROTOCOL_VERSION))
        .and_then(|x| x.as_str())
        == Some(MCP_VERSION_MODERN)
}

fn with_modern_meta(mut result: Value, modern: bool) -> Value {
    if !modern {
        return result;
    }
    if let Some(obj) = result.as_object_mut() {
        obj.insert("resultType".into(), json!("complete"));
        obj.insert(
            "_meta".into(),
            json!({
                META_SERVER_INFO: {
                    "name": SERVER_NAME,
                    "version": crate::VERSION
                }
            }),
        );
    }
    result
}

fn server_capabilities(audio: &Arc<Mutex<AudioPath>>) -> Value {
    let allow_photo = audio.lock().unwrap().cfg.xiaozhi.allow_photo;
    if allow_photo {
        json!({
            "tools": {},
            "extensions": { META_VISION_EXTENSION: {} }
        })
    } else {
        json!({ "tools": {} })
    }
}

fn log_info(shared: &Arc<Shared>, msg: &str) {
    shared.push_event(Event::Log {
        level: "info".into(),
        msg: msg.to_string(),
    });
}

/// 日志里只留问题前几十个字，避免把模型的长提示词整段塞进运行日志。
fn short_text(s: &str) -> String {
    let mut out: String = s.chars().take(60).collect();
    if s.chars().count() > 60 {
        out.push('…');
    }
    out
}

/// 视觉地址/token 有变化时才更新并返回 true，避免新网关每轮 tools/call 都刷一条日志。
fn store_vision(vision: &Mutex<VisionConfig>, config: VisionConfig) -> bool {
    let mut cur = vision.lock().unwrap();
    if *cur == config {
        return false;
    }
    *cur = config;
    true
}

fn apply_legacy_vision(vision: &Mutex<VisionConfig>, params: &Value) -> bool {
    params
        .get("capabilities")
        .and_then(|c| c.get("vision"))
        .and_then(photo::parse_vision_config)
        .map(|config| store_vision(vision, config))
        .unwrap_or(false)
}

fn apply_modern_vision(vision: &Mutex<VisionConfig>, params: &Value) -> bool {
    params
        .get("_meta")
        .and_then(|m| m.get(META_CLIENT_CAPABILITIES))
        .and_then(|c| c.get("extensions"))
        .and_then(|e| e.get(META_VISION_EXTENSION))
        .and_then(photo::parse_vision_config)
        .map(|config| store_vision(vision, config))
        .unwrap_or(false)
}

fn tools_list_result(
    audio: &Arc<Mutex<AudioPath>>,
    params: &Value,
    modern: bool,
) -> Value {
    // 带 cursor 说明网关在翻页；工具目录一次给全，第二页直接空表。
    let cursor = params.get("cursor").and_then(|x| x.as_str()).unwrap_or("");
    if modern && !cursor.is_empty() {
        return json!({
            "tools": [],
            "ttlMs": CACHE_TTL_MS,
            "cacheScope": "private"
        });
    }
    let mut result = json!({ "tools": tool_specs(audio) });
    if modern {
        result["ttlMs"] = json!(CACHE_TTL_MS);
        result["cacheScope"] = json!("private");
    }
    result
}

fn ok_json(id: Value, result: Value) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "result": result
    })
}

fn err_json(id: Value, code: i32, message: &str) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "error": {
            "code": code,
            "message": message
        }
    })
}

fn tool_result(data: Value, is_error: bool) -> Value {
    let text = serde_json::to_string(&data).unwrap_or_else(|_| "{}".into());
    json!({
        "content": [{ "type": "text", "text": text }],
        "isError": is_error
    })
}

fn tool_specs(audio: &Arc<Mutex<AudioPath>>) -> Value {
    let (book_ready, allow_photo) = {
        let a = audio.lock().unwrap();
        (a.cfg.book.ready(), a.cfg.xiaozhi.allow_photo)
    };
    let mut tools = vec![
        json!({
            "name": "self.get_device_status",
            "description": "获取小智音箱当前设备状态（版本号、对话状态、界面主题、音乐源配置、绘本服务与连接模式）",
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

fn parse_args(params: &Value) -> Value {
    match params.get("arguments") {
        Some(Value::String(s)) => serde_json::from_str(s).unwrap_or_else(|_| json!({})),
        Some(v) if v.is_object() => v.clone(),
        _ => json!({}),
    }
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

fn call_tool(
    shared: &Arc<Shared>,
    audio: &Arc<Mutex<AudioPath>>,
    params: &Value,
    vision: &Mutex<VisionConfig>,
    capture: Option<PhotoCapture>,
) -> Value {
    let name = params.get("name").and_then(|x| x.as_str()).unwrap_or("").trim();
    let args = parse_args(params);

    match name {
        "self.get_device_status" => {
            let (cfg, state_str) = {
                let a = audio.lock().unwrap();
                (a.cfg.clone(), a.state.as_str())
            };
            tool_result(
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
            let dir = pick_str(&args, &["direction", "action", "how"]).to_lowercase();
            let intent = match dir.as_str() {
                "up" | "raise" | "increase" | "higher" | "调高" | "大" | "大一点" => "volumeUp",
                "down" | "lower" | "decrease" | "smaller" | "调低" | "小" | "小一点" => "volumeDown",
                "mute" | "静音" => {
                    audio.lock().unwrap().end_after_playback = true;
                    shared.push_event(Event::Skill {
                        intent: json!({ "intent": "mute", "on": true, "silent": true }),
                    });
                    return tool_result(json!({ "ok": true, "direction": "mute" }), false);
                }
                "unmute" | "取消静音" | "解除静音" => {
                    audio.lock().unwrap().end_after_playback = true;
                    shared.push_event(Event::Skill {
                        intent: json!({ "intent": "mute", "on": false, "silent": true }),
                    });
                    return tool_result(json!({ "ok": true, "direction": "unmute" }), false);
                }
                _ => {
                    return tool_result(
                        json!({ "ok": false, "error": format!("不支持的音量调整方向: {}", dir) }),
                        true,
                    );
                }
            };
            audio.lock().unwrap().end_after_playback = true;
            shared.push_event(Event::Skill {
                intent: json!({ "intent": intent, "silent": true }),
            });
            tool_result(json!({
                "ok": true,
                "direction": dir,
                "message": "已调整音量"
            }), false)
        }
        "self.device.set_brightness" => {
            let raw = args
                .get("brightness")
                .or_else(|| args.get("percent"))
                .and_then(|x| x.as_i64())
                .unwrap_or(-1);
            if !(0..=100).contains(&raw) {
                return tool_result(
                    json!({ "ok": false, "error": "亮度需为 0 到 100 的整数" }),
                    true,
                );
            }
            shared.push_event(Event::Skill {
                intent: json!({ "intent": "brightnessSet", "percent": raw, "silent": true }),
            });
            tool_result(json!({
                "ok": true,
                "brightness": raw,
                "message": format!("已将亮度调到 {}%", raw)
            }), false)
        }
        "self.device.adjust_brightness" => {
            let dir = pick_str(&args, &["direction", "action", "how"]).to_lowercase();
            let intent = match dir.as_str() {
                "up" | "raise" | "increase" | "brighter" | "调亮" | "亮" => "brightnessUp",
                "down" | "lower" | "decrease" | "dimmer" | "调暗" | "暗" => "brightnessDown",
                _ => {
                    return tool_result(
                        json!({ "ok": false, "error": format!("不支持的亮度调整方向: {}", dir) }),
                        true,
                    );
                }
            };
            shared.push_event(Event::Skill {
                intent: json!({ "intent": intent, "silent": true }),
            });
            tool_result(json!({
                "ok": true,
                "direction": dir,
                "message": if intent == "brightnessUp" { "已调亮屏幕" } else { "已调暗屏幕" }
            }), false)
        }
        "self.device.screen" => {
            let action = pick_str(&args, &["action", "state", "on"]).to_lowercase();
            let intent = match action.as_str() {
                "on" | "open" | "wake" | "true" | "打开" | "亮屏" => "screenOn",
                "off" | "close" | "sleep" | "false" | "关闭" | "熄屏" => "screenOff",
                _ => {
                    return tool_result(
                        json!({ "ok": false, "error": format!("不支持的屏幕动作: {}", action) }),
                        true,
                    );
                }
            };
            shared.push_event(Event::Skill {
                intent: json!({ "intent": intent, "silent": true }),
            });
            tool_result(json!({
                "ok": true,
                "action": action,
                "message": if intent == "screenOn" { "已打开屏幕" } else { "已关闭屏幕" }
            }), false)
        }
        "self.device.open_app" => {
            let name = pick_str(&args, &["name", "app", "package", "package_name", "label"]);
            if name.is_empty() {
                return tool_result(
                    json!({ "ok": false, "error": "请提供要打开的应用名称" }),
                    true,
                );
            }
            shared.push_event(Event::Skill {
                intent: json!({ "intent": "appOpen", "name": name, "silent": true }),
            });
            tool_result(json!({
                "ok": true,
                "name": name,
                "message": format!("已请求打开「{}」", name)
            }), false)
        }
        "self.device.close_app" => {
            let name = pick_str(&args, &["name", "app", "package", "package_name", "label"]);
            shared.push_event(Event::Skill {
                intent: json!({ "intent": "appClose", "name": name, "silent": true }),
            });
            tool_result(json!({
                "ok": true,
                "name": name,
                "message": if name.is_empty() {
                    "已回到桌面".to_string()
                } else {
                    format!("已请求关闭「{}」并回到桌面", name)
                }
            }), false)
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
            tool_result(json!({ "ok": true, "volume": raw_vol }), false)
        }
        "self.music.play" => {
            let kw = pick_str(&args, &["keyword", "song", "song_name", "query", "name", "title"]);
            let artist = pick_str(&args, &["artist", "singer"]);
            let query = if kw.is_empty() {
                artist.clone()
            } else if !artist.is_empty() && !kw.contains(&artist) {
                format!("{} {}", kw, artist)
            } else {
                kw
            };
            let req_mode = {
                let raw_m = pick_str(&args, &["play_mode", "playMode", "mode", "loop_mode"]);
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
                return tool_result(
                    json!({
                        "ok": false,
                        "error": "还没有配置洛雪音乐源地址，请先到设置中的音乐源里填写服务地址或直链"
                    }),
                    true,
                );
            }
            if query.trim().is_empty() {
                return tool_result(
                    json!({ "ok": false, "error": "请提供想要播放的歌曲名称" }),
                    true,
                );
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
                    tool_result(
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
                        false,
                    )
                }
                Err(e) => {
                    shared.push_event(Event::error("music", &e));
                    tool_result(json!({ "ok": false, "error": e }), true)
                }
            }
        }
        "self.music.search_playlists" => {
            let query = pick_str(&args, &["query", "keyword", "q", "tag", "topic"]);
            let limit = args.get("limit").and_then(|x| x.as_u64()).unwrap_or(5).clamp(1, 10) as usize;
            let mut music_cfg = { audio.lock().unwrap().cfg.music.clone() };
            let req_src = pick_str(&args, &["source"]);
            if let Some(norm) = music::normalize_source_code(&req_src) {
                music_cfg.source = norm.to_string();
            }
            if query.is_empty() {
                return tool_result(
                    json!({ "ok": false, "error": "请提供歌单搜索关键词，如睡前、助眠、跑步或老歌" }),
                    true,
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
                    tool_result(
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
                    tool_result(json!({ "ok": false, "error": e }), true)
                }
            }
        }
        "self.music.play_playlist" => {
            let (music_cfg, cache) = {
                let a = audio.lock().unwrap();
                (a.cfg.music.clone(), a.last_playlists.clone())
            };
            if !music_cfg.ready() {
                return tool_result(
                    json!({ "ok": false, "error": "音箱尚未配置可用的音乐源" }),
                    true,
                );
            }
            let pid = pick_str(&args, &["playlist_id", "playlistId", "id"]);
            let psrc = pick_str(&args, &["source"]);
            let kw = pick_str(&args, &["keyword", "query", "name", "q"]);
            let idx = args.get("index").and_then(|x| x.as_u64()).map(|n| n as u32);
            let raw_mode = pick_str(&args, &["play_mode", "playMode", "mode"]);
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
                Err(e) => return tool_result(json!({ "ok": false, "error": e }), true),
            };
            let __playlist_t0 = Instant::now();
            match music::play_playlist_with_failover(&music_cfg, &playlist, &mode) {
                Ok(res) => {
                    let __playlist_ms = __playlist_t0.elapsed().as_millis();
                    shared.push_event(Event::Log {
                        level: "info".into(),
                        msg: format!("music playlist resolved in {}ms", __playlist_ms),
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
                    tool_result(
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
                        false,
                    )
                }
                Err(e) => {
                    shared.push_event(Event::Log {
                        level: "warn".into(),
                        msg: format!("music playlist resolve failed in {}ms: {}",
                            __playlist_t0.elapsed().as_millis(), e),
                    });
                    shared.push_event(Event::error("music", &e));
                    tool_result(json!({ "ok": false, "error": e }), true)
                }
            }
        }
        "self.camera.take_photo" => {
            let cfg = { audio.lock().unwrap().cfg.clone() };
            if !cfg.xiaozhi.allow_photo {
                let msg = "用户还没有开启「允许 AI 拍照」，请先到设置-小智 AI 打开";
                shared.push_event(Event::error("xiaozhi", msg));
                return tool_result(json!({ "ok": false, "error": msg }), true);
            }
            let capture = match capture {
                Some(f) => f,
                None => {
                    let msg = "当前设备没有可用的相机接口";
                    shared.push_event(Event::error("xiaozhi", msg));
                    return tool_result(json!({ "ok": false, "error": msg }), true);
                }
            };
            let target = vision.lock().unwrap().clone();
            if !target.is_ready() {
                let msg = "视觉服务尚未就绪：小智网关还没有下发视觉上传地址";
                shared.push_event(Event::error("xiaozhi", msg));
                return tool_result(json!({ "ok": false, "error": msg }), true);
            }
            let question = pick_str(&args, &["question", "query", "prompt"]);
            let camera = pick_i32(&args, &["camera", "camera_index", "cameraId"], 0);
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
                Ok(description) => tool_result(
                    json!({
                        "ok": true,
                        "description": description
                    }),
                    false,
                ),
                Err(e) => {
                    shared.push_event(Event::error("xiaozhi", &e));
                    tool_result(json!({ "ok": false, "error": e }), true)
                }
            }
        }
        "self.audio.play_url" => {
            let url = pick_str(&args, &["url", "play_url", "audio_url", "stream_url"]);
            if !is_valid_http_url(&url) {
                return tool_result(
                    json!({ "ok": false, "error": "请提供有效的 http:// 或 https:// 音频链接" }),
                    true,
                );
            }
            let title = pick_str(&args, &["title", "name", "chapter"]);
            let album = pick_str(&args, &["album", "book", "artist"]);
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
            tool_result(
                json!({
                    "ok": true,
                    "title": display,
                    "album": album,
                    "message": format!("已准备好播放 {}", display)
                }),
                false,
            )
        }
        "self.book.play" => {
            let book_cfg = { audio.lock().unwrap().cfg.book.clone() };
            if !book_cfg.ready() {
                shared.push_event(Event::error("book", "尚未配置并启用家庭绘本馆服务"));
                return tool_result(
                    json!({ "ok": false, "error": "音箱尚未配置或启用家庭绘本馆服务" }),
                    true,
                );
            }
            let req = BookPlayRequest {
                query: pick_str(&args, &["query", "keyword", "q", "title", "book"]),
                album: pick_str(&args, &["album", "album_title", "book_name"]),
                chapter: pick_str(&args, &["chapter", "chapter_title"]),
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
                    tool_result(
                        json!({
                            "ok": true,
                            "album": r.album_title,
                            "chapter": r.chapter_title,
                            "index": r.chapter_index,
                            "totalChapters": r.total_chapters,
                            "message": format!("即将播放《{}》- {}", r.album_title, r.chapter_title)
                        }),
                        false,
                    )
                }
                Err(e) => {
                    shared.push_event(Event::error("book", &e));
                    tool_result(json!({ "ok": false, "error": e }), true)
                }
            }
        }
        "self.book.list" => {
            let book_cfg = { audio.lock().unwrap().cfg.book.clone() };
            if !book_cfg.ready() {
                return tool_result(
                    json!({ "ok": false, "error": "音箱尚未配置或启用家庭绘本馆服务" }),
                    true,
                );
            }
            let kw = pick_str(&args, &["keyword", "q", "query"]);
            let limit = args.get("limit").and_then(|x| x.as_u64()).unwrap_or(20) as u32;
            match book::list_books(&book_cfg, &kw, limit) {
                Ok(books) => tool_result(
                    json!({
                        "ok": true,
                        "count": books.len(),
                        "books": books
                    }),
                    false,
                ),
                Err(e) => tool_result(json!({ "ok": false, "error": e }), true),
            }
        }
        "self.music.control" => {
            let action = pick_str(&args, &["action"]);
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
                    return tool_result(
                        json!({ "ok": false, "error": format!("不支持的音乐控制动作: {}", action) }),
                        true,
                    );
                }
            };
            shared.push_event(Event::Skill {
                intent: skill_payload,
            });
            tool_result(json!({ "ok": true, "action": action }), false)
        }
        "self.alarm.set" => {
            let hour = args.get("hour").and_then(|x| x.as_i64()).unwrap_or(-1);
            let minute = args.get("minute").and_then(|x| x.as_i64()).unwrap_or(0);
            if !(0..=23).contains(&hour) || !(0..=59).contains(&minute) {
                return tool_result(
                    json!({ "ok": false, "error": "闹钟时间无效，请提供 0-23 点和 0-59 分" }),
                    true,
                );
            }
            let label = pick_str(&args, &["label"]);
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
            tool_result(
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
        other => tool_result(
            json!({ "ok": false, "error": format!("unknown tool: {}", other) }),
            true,
        ),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::Config;

    fn test_ctx(cfg: Config) -> (Arc<Shared>, Arc<Mutex<AudioPath>>) {
        let shared = Arc::new(Shared::new());
        let dir = std::env::temp_dir().join("xz-mcp-test");
        let audio = Arc::new(Mutex::new(AudioPath::new_for_test(cfg, dir)));
        (shared, audio)
    }

    #[test]
    fn notification_without_id_returns_none() {
        let (s, a) = test_ctx(Config::default());
        let p = json!({"jsonrpc": "2.0", "method": "notifications/initialized"});
        assert!(handle(&s, &a, "s1", &p).is_none());
    }

    #[test]
    fn initialize_ping_and_tools_list() {
        let (s, a) = test_ctx(Config::default());
        let init = handle(&s, &a, "sess-1", &json!({"jsonrpc": "2.0", "id": 1, "method": "initialize"})).unwrap();
        let v: Value = serde_json::from_str(&init).unwrap();
        assert_eq!(v["type"], "mcp");
        assert_eq!(v["session_id"], "sess-1");
        assert_eq!(v["payload"]["result"]["protocolVersion"], "2024-11-05");

        let ping = handle(&s, &a, "sess-1", &json!({"jsonrpc": "2.0", "id": 2, "method": "ping"})).unwrap();
        let vp: Value = serde_json::from_str(&ping).unwrap();
        assert_eq!(vp["payload"]["id"], 2);

        let list = handle(&s, &a, "sess-1", &json!({"jsonrpc": "2.0", "id": 3, "method": "tools/list"})).unwrap();
        let vl: Value = serde_json::from_str(&list).unwrap();
        let tools = vl["payload"]["result"]["tools"].as_array().unwrap();
        assert!(tools.iter().any(|t| t["name"] == "self.music.play"));
        assert!(tools.iter().any(|t| t["name"] == "self.music.search_playlists"));
        assert!(tools.iter().any(|t| t["name"] == "self.music.play_playlist"));
        assert!(tools.iter().any(|t| t["name"] == "self.music.control"));
        assert!(tools.iter().any(|t| t["name"] == "self.audio_speaker.set_volume"));
        assert!(tools.iter().any(|t| t["name"] == "self.audio_speaker.adjust_volume"));
        assert!(tools.iter().any(|t| t["name"] == "self.device.set_brightness"));
        assert!(tools.iter().any(|t| t["name"] == "self.device.adjust_brightness"));
        assert!(tools.iter().any(|t| t["name"] == "self.device.screen"));
        assert!(tools.iter().any(|t| t["name"] == "self.device.open_app"));
        assert!(tools.iter().any(|t| t["name"] == "self.device.close_app"));
        assert!(tools.iter().any(|t| t["name"] == "self.audio.play_url"));
        assert!(!tools.iter().any(|t| t["name"] == "self.book.play"));

        let ctrl_loop = handle(
            &s,
            &a,
            "sess-1",
            &json!({"jsonrpc":"2.0","id":31,"method":"tools/call","params":{"name":"self.music.control","arguments":{"action":"loop_single"}}}),
        )
        .unwrap();
        assert_eq!(serde_json::from_str::<Value>(&ctrl_loop).unwrap()["payload"]["result"]["isError"], false);
        match s.poll_event() {
            Some(Event::Skill { intent }) => {
                assert_eq!(intent["intent"], "musicPlayMode");
                assert_eq!(intent["mode"], "single");
            }
            other => panic!("unexpected event: {:?}", other),
        }

        a.lock().unwrap().cfg.book = book::BookConfig {
            enabled: true,
            base_url: "http://127.0.0.1:3002".into(),
            token: String::new(),
            timeout_ms: 5000,
        };
        let list2 = handle(&s, &a, "sess-1", &json!({"jsonrpc": "2.0", "id": 4, "method": "tools/list"})).unwrap();
        let vl2: Value = serde_json::from_str(&list2).unwrap();
        let tools2 = vl2["payload"]["result"]["tools"].as_array().unwrap();
        assert!(tools2.iter().any(|t| t["name"] == "self.book.play"));
        assert!(tools2.iter().any(|t| t["name"] == "self.book.list"));
    }

    #[test]
    fn audio_play_url_and_book_tools_work() {
        use std::io::{Read, Write};
        use std::net::TcpListener;
        use std::thread;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        thread::spawn(move || {
            for body in [
                r#"{"books":[{"id":9,"title":"猜猜我有多爱你","description":"","chapter_count":1}],"count":1}"#,
                r#"{"status":"ok","album":{"id":9,"title":"猜猜我有多爱你"},"chapter":{"id":901,"album_id":9,"title":"第1集","index":1,"total_chapters":1}}"#,
                r#"{"album":{"id":9,"title":"猜猜我有多爱你"},"chapters":[{"id":901,"title":"第1集"}]}"#,
            ] {
                if let Ok((mut st, _)) = listener.accept() {
                    let mut buf = [0u8; 1024];
                    let _ = st.read(&mut buf);
                    let raw = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                        body.len(),
                        body
                    );
                    let _ = st.write_all(raw.as_bytes());
                }
            }
        });

        let mut cfg = Config::default();
        cfg.book = book::BookConfig {
            enabled: true,
            base_url: format!("http://{}", addr),
            token: String::new(),
            timeout_ms: 5000,
        };
        let (s, a) = test_ctx(cfg);

        // self.audio.play_url
        let bad = handle(
            &s,
            &a,
            "s",
            &json!({"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"self.audio.play_url","arguments":{"url":"http:"}}}),
        )
        .unwrap();
        assert_eq!(serde_json::from_str::<Value>(&bad).unwrap()["payload"]["result"]["isError"], true);

        let good = handle(
            &s,
            &a,
            "s",
            &json!({"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"self.audio.play_url","arguments":{"url":"https://example.com/book.mp3","title":"第1集","album":"佩奇"}}}),
        )
        .unwrap();
        assert_eq!(serde_json::from_str::<Value>(&good).unwrap()["payload"]["result"]["isError"], false);
        assert!(a.lock().unwrap().end_after_playback);
        assert!(matches!(s.poll_event(), Some(Event::MusicPlay { .. })));

        // self.book.list
        a.lock().unwrap().end_after_playback = false;
        let blist = handle(
            &s,
            &a,
            "s",
            &json!({"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"self.book.list","arguments":{"limit":10}}}),
        )
        .unwrap();
        assert_eq!(serde_json::from_str::<Value>(&blist).unwrap()["payload"]["result"]["isError"], false);

        // self.book.play
        let bplay = handle(
            &s,
            &a,
            "s",
            &json!({"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"self.book.play","arguments":{"query":"猜猜我有多爱你"}}}),
        )
        .unwrap();
        assert_eq!(serde_json::from_str::<Value>(&bplay).unwrap()["payload"]["result"]["isError"], false);
        assert!(a.lock().unwrap().end_after_playback);
        assert!(matches!(s.poll_event(), Some(Event::MusicPlay { .. })));
    }

    #[test]
    fn calls_volume_music_control_and_play() {
        let mut cfg = Config::default();
        cfg.music.mode = "direct".into();
        cfg.music.direct_url = "https://example.com/song.mp3".into();
        let (s, a) = test_ctx(cfg);

        // volume
        let r1 = handle(
            &s,
            &a,
            "s",
            &json!({
                "jsonrpc": "2.0",
                "id": 10,
                "method": "tools/call",
                "params": { "name": "self.audio_speaker.set_volume", "arguments": { "volume": 72 } }
            }),
        )
        .unwrap();
        let v1: Value = serde_json::from_str(&r1).unwrap();
        assert_eq!(v1["payload"]["result"]["isError"], false);

        // music play (direct mode)
        let r2 = handle(
            &s,
            &a,
            "s",
            &json!({
                "jsonrpc": "2.0",
                "id": 11,
                "method": "tools/call",
                "params": { "name": "self.music.play", "arguments": { "keyword": "晴天" } }
            }),
        )
        .unwrap();
        let v2: Value = serde_json::from_str(&r2).unwrap();
        assert_eq!(v2["payload"]["result"]["isError"], false);

        // music control (pause + prev)
        let r3 = handle(
            &s,
            &a,
            "s",
            &json!({
                "jsonrpc": "2.0",
                "id": 12,
                "method": "tools/call",
                "params": { "name": "self.music.control", "arguments": { "action": "pause" } }
            }),
        )
        .unwrap();
        let v3: Value = serde_json::from_str(&r3).unwrap();
        assert_eq!(v3["payload"]["result"]["isError"], false);

        let r4 = handle(
            &s,
            &a,
            "s",
            &json!({
                "jsonrpc": "2.0",
                "id": 13,
                "method": "tools/call",
                "params": { "name": "self.music.control", "arguments": { "action": "prev" } }
            }),
        )
        .unwrap();
        let v4: Value = serde_json::from_str(&r4).unwrap();
        assert_eq!(v4["payload"]["result"]["isError"], false);

        // Events queued
        assert!(matches!(s.poll_event(), Some(Event::Skill { .. })));
        assert!(matches!(s.poll_event(), Some(Event::MusicCue { text }) if text.contains("晴天")));
        assert!(matches!(s.poll_event(), Some(Event::MusicPlay { .. })));
        assert!(matches!(s.poll_event(), Some(Event::Skill { .. })));
        assert!(matches!(s.poll_event(), Some(Event::Skill { .. })));
    }

    #[test]
    fn camera_tool_only_listed_when_user_allows_photo() {
        let (s, a) = test_ctx(Config::default());
        let off = handle(&s, &a, "s", &json!({"jsonrpc":"2.0","id":1,"method":"tools/list"})).unwrap();
        let off_tools = serde_json::from_str::<Value>(&off).unwrap()["payload"]["result"]["tools"]
            .as_array()
            .unwrap()
            .clone();
        assert!(!off_tools.iter().any(|t| t["name"] == "self.camera.take_photo"));
        let discover_off =
            handle(&s, &a, "s", &json!({"jsonrpc":"2.0","id":2,"method":"server/discover"})).unwrap();
        let dv: Value = serde_json::from_str(&discover_off).unwrap();
        assert!(dv["payload"]["result"]["capabilities"]["extensions"].is_null());

        a.lock().unwrap().cfg.xiaozhi.allow_photo = true;
        let on = handle(&s, &a, "s", &json!({"jsonrpc":"2.0","id":3,"method":"tools/list"})).unwrap();
        let on_tools = serde_json::from_str::<Value>(&on).unwrap()["payload"]["result"]["tools"]
            .as_array()
            .unwrap()
            .clone();
        let photo = on_tools
            .iter()
            .find(|t| t["name"] == "self.camera.take_photo")
            .expect("allow_photo 打开后应出现拍照工具");
        assert_eq!(photo["inputSchema"]["required"][0], "question");
        assert_eq!(photo["inputSchema"]["properties"]["camera"]["type"], "integer");

        let discover_on =
            handle(&s, &a, "s", &json!({"jsonrpc":"2.0","id":4,"method":"server/discover"})).unwrap();
        let dv: Value = serde_json::from_str(&discover_on).unwrap();
        assert!(dv["payload"]["result"]["capabilities"]["extensions"]["me.xiaozhi/vision"].is_object());
        assert_eq!(dv["payload"]["result"]["supportedVersions"][0], "2026-07-28");
    }

    #[test]
    fn camera_tool_reports_missing_vision_before_touching_camera() {
        let mut cfg = Config::default();
        cfg.xiaozhi.allow_photo = true;
        let (s, a) = test_ctx(cfg);
        let vision = Mutex::new(VisionConfig::default());
        fn should_not_touch(_: i32) -> Result<Vec<u8>, String> {
            panic!("没有视觉地址时不应调用相机");
        }
        let capture: PhotoCapture = should_not_touch;
        let raw = handle_inner(
            &s,
            &a,
            "s",
            &json!({
                "jsonrpc":"2.0","id":7,"method":"tools/call",
                "params":{"name":"self.camera.take_photo","arguments":{"question":"这是什么"}}
            }),
            &vision,
            Some(capture),
        )
        .unwrap();
        let v: Value = serde_json::from_str(&raw).unwrap();
        assert_eq!(v["payload"]["result"]["isError"], true);
        let text = v["payload"]["result"]["content"][0]["text"].as_str().unwrap();
        assert!(text.contains("视觉服务尚未就绪"), "{}", text);
    }

    fn vision_server(reply: &'static str, count: usize) -> (u16, std::thread::JoinHandle<Vec<String>>) {
        use std::io::{Read, Write};
        use std::net::TcpListener;
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let handle = std::thread::spawn(move || {
            let mut seen = Vec::new();
            for _ in 0..count {
                let (mut st, _) = listener.accept().unwrap();
                let mut head = Vec::new();
                let mut buf = [0u8; 4096];
                let mut header_end = None;
                let mut content_len = 0usize;
                loop {
                    let n = st.read(&mut buf).unwrap();
                    if n == 0 {
                        break;
                    }
                    head.extend_from_slice(&buf[..n]);
                    if header_end.is_none() {
                        if let Some(p) = head.windows(4).position(|w| w == b"\r\n\r\n") {
                            header_end = Some(p + 4);
                            let hs = String::from_utf8_lossy(&head[..p]).to_ascii_lowercase();
                            for line in hs.lines() {
                                if let Some(v) = line.strip_prefix("content-length:") {
                                    content_len = v.trim().parse().unwrap_or(0);
                                }
                            }
                        }
                    }
                    if let Some(he) = header_end {
                        if head.len() >= he + content_len {
                            break;
                        }
                    }
                }
                seen.push(String::from_utf8_lossy(&head).to_string());
                let raw = format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                    reply.len(),
                    reply
                );
                let _ = st.write_all(raw.as_bytes());
            }
            seen
        });
        (port, handle)
    }

    #[test]
    fn camera_tool_uploads_photo_with_legacy_vision_config() {
        let mut cfg = Config::default();
        cfg.xiaozhi.allow_photo = true;
        let (s, a) = test_ctx(cfg);
        let vision = Mutex::new(VisionConfig::default());
        let capture: PhotoCapture = |cam| {
            assert_eq!(cam, 0);
            Ok(vec![0xFF, 0xD8, 0xFF, 0xD9])
        };
        let (port, server) = vision_server(r#"{"success":true,"response":"桌上有一只杯子"}"#, 1);

        let init = json!({
            "jsonrpc":"2.0","id":1,"method":"initialize",
            "params":{"capabilities":{"vision":{
                "url": format!("http://127.0.0.1:{}/vision", port),
                "token":"legacy-tok"
            }}}
        });
        handle_inner(&s, &a, "sess", &init, &vision, Some(capture)).unwrap();
        assert!(vision.lock().unwrap().is_ready());

        let call = json!({
            "jsonrpc":"2.0","id":2,"method":"tools/call",
            "params":{"name":"self.camera.take_photo","arguments":{"question":"桌上有什么","camera":0}}
        });
        let raw = handle_inner(&s, &a, "sess", &call, &vision, Some(capture)).unwrap();
        let v: Value = serde_json::from_str(&raw).unwrap();
        assert_eq!(v["payload"]["result"]["isError"], false, "{}", v);
        let text = v["payload"]["result"]["content"][0]["text"].as_str().unwrap();
        let inner: Value = serde_json::from_str(text).unwrap();
        assert_eq!(inner["ok"], true);
        assert_eq!(inner["description"], "桌上有一只杯子");

        let seen = server.join().unwrap();
        let req = &seen[0];
        assert!(req.to_ascii_lowercase().contains("authorization: bearer legacy-tok"), "{}", req);
        assert!(req.contains("name=\"question\"\r\n\r\n桌上有什么\r\n"));
        assert!(req.contains("filename=\"camera.jpg\""));
        assert!(req.contains("Content-Type: image/jpeg"));

        // 断开重连：视觉地址必须清空，下一次拍照在拿到新下发前直接报错
        clear_vision(&vision);
        let again = handle_inner(&s, &a, "sess", &call, &vision, Some(capture)).unwrap();
        let v: Value = serde_json::from_str(&again).unwrap();
        assert_eq!(v["payload"]["result"]["isError"], true);
        let text = v["payload"]["result"]["content"][0]["text"].as_str().unwrap();
        assert!(text.contains("视觉服务尚未就绪"), "{}", text);
    }

    #[test]
    fn camera_tool_uses_modern_meta_vision_config() {
        let mut cfg = Config::default();
        cfg.xiaozhi.allow_photo = true;
        let (s, a) = test_ctx(cfg);
        let vision = Mutex::new(VisionConfig::default());
        let capture: PhotoCapture = |cam| {
            assert_eq!(cam, 1);
            Ok(vec![0xFF, 0xD8, 0xFF, 0xD9])
        };
        let (port, server) = vision_server(r#"{"success":true,"response":"前面有一只猫"}"#, 1);

        let call = json!({
            "jsonrpc":"2.0","id":9,"method":"tools/call",
            "params":{
                "_meta": {
                    "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                    "io.modelcontextprotocol/clientCapabilities": {
                        "extensions": {
                            "me.xiaozhi/vision": {
                                "url": format!("http://127.0.0.1:{}/vision", port),
                                "token": "modern-tok"
                            }
                        }
                    }
                },
                "name":"self.camera.take_photo",
                "arguments":{"question":"前面有人吗","camera":1}
            }
        });
        let raw = handle_inner(&s, &a, "sess", &call, &vision, Some(capture)).unwrap();
        let v: Value = serde_json::from_str(&raw).unwrap();
        assert_eq!(v["payload"]["result"]["resultType"], "complete");
        assert!(v["payload"]["result"]["_meta"]["io.modelcontextprotocol/serverInfo"]["name"].is_string());
        assert_eq!(v["payload"]["result"]["isError"], false, "{}", v);
        let text = v["payload"]["result"]["content"][0]["text"].as_str().unwrap();
        let inner: Value = serde_json::from_str(text).unwrap();
        assert_eq!(inner["description"], "前面有一只猫");

        let seen = server.join().unwrap();
        assert!(seen[0].to_ascii_lowercase().contains("authorization: bearer modern-tok"));
    }

    #[test]
    fn camera_tool_rejected_when_switch_off() {
        let (s, a) = test_ctx(Config::default());
        let vision = Mutex::new(VisionConfig {
            url: "http://127.0.0.1:1/vision".into(),
            token: String::new(),
        });
        let capture: PhotoCapture = |_| panic!("开关关闭时不应调用相机");
        let raw = handle_inner(
            &s,
            &a,
            "s",
            &json!({
                "jsonrpc":"2.0","id":3,"method":"tools/call",
                "params":{"name":"self.camera.take_photo","arguments":{"question":"这是什么"}}
            }),
            &vision,
            Some(capture),
        )
        .unwrap();
        let v: Value = serde_json::from_str(&raw).unwrap();
        assert_eq!(v["payload"]["result"]["isError"], true);
        let text = v["payload"]["result"]["content"][0]["text"].as_str().unwrap();
        assert!(text.contains("允许 AI 拍照"), "{}", text);
    }

    #[test]
    fn music_play_reports_error_when_unconfigured() {
        let (s, a) = test_ctx(Config::default());
        let r = handle(
            &s,
            &a,
            "s",
            &json!({
                "jsonrpc": "2.0",
                "id": 20,
                "method": "tools/call",
                "params": { "name": "self.music.play", "arguments": { "keyword": "晴天" } }
            }),
        )
        .unwrap();
        let v: Value = serde_json::from_str(&r).unwrap();
        assert_eq!(v["payload"]["result"]["isError"], true);
    }
    #[test]
    fn calls_device_control_tools() {
        let (s, a) = test_ctx(Config::default());
        let cases = [
            ("self.audio_speaker.adjust_volume", json!({"direction":"up"}), "volumeUp"),
            ("self.device.set_brightness", json!({"brightness":42}), "brightnessSet"),
            ("self.device.adjust_brightness", json!({"direction":"down"}), "brightnessDown"),
            ("self.device.screen", json!({"action":"off"}), "screenOff"),
            ("self.device.open_app", json!({"name":"设置"}), "appOpen"),
            ("self.device.close_app", json!({}), "appClose"),
        ];
        for (i, (tool, args, intent)) in cases.iter().enumerate() {
            let r = handle(
                &s,
                &a,
                "s",
                &json!({
                    "jsonrpc": "2.0",
                    "id": 100 + i,
                    "method": "tools/call",
                    "params": { "name": tool, "arguments": args }
                }),
            )
            .unwrap();
            let v: Value = serde_json::from_str(&r).unwrap();
            assert_eq!(v["payload"]["result"]["isError"], false, "{}", tool);
            match s.poll_event() {
                Some(Event::Skill { intent: got }) => assert_eq!(got["intent"], *intent, "{}", tool),
                other => panic!("{} unexpected event: {:?}", tool, other),
            }
        }
        // 缺少应用名应报错
        let bad = handle(
            &s,
            &a,
            "s",
            &json!({"jsonrpc":"2.0","id":200,"method":"tools/call","params":{"name":"self.device.open_app","arguments":{}}}),
        )
        .unwrap();
        let bv: Value = serde_json::from_str(&bad).unwrap();
        assert_eq!(bv["payload"]["result"]["isError"], true);
    }

}
