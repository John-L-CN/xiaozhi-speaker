//! 小智 MCP（Model Context Protocol, JSON-RPC 2.0）端侧工具处理。
//!
//! 服务端通过 `{"type":"mcp","session_id":...,"payload":{...}}` 下发 JSON-RPC 请求：
//! - `server/discover` / `initialize` / `ping`：协议握手与能力声明；
//! - `tools/list`：暴露音箱本机能力（音量、音乐搜索/播放、播放控制、闹钟、设备状态）；
//! - `tools/call`：在后台线程执行工具，向核心投递事件并返回 MCP 标准文本结果。

use std::sync::{Arc, Mutex};

use serde_json::{json, Value};

use crate::engine::{AudioPath, Shared};
use crate::event::Event;
use crate::music;
use crate::xiaozhi::proto;

/// 处理一条 MCP JSON-RPC 消息；若属于通知（无 id）或无 payload 则返回 None。
pub fn handle(
    shared: &Arc<Shared>,
    audio: &Arc<Mutex<AudioPath>>,
    session_id: &str,
    payload: &Value,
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

    let reply_payload = match method {
        "server/discover" => ok_json(
            id,
            json!({
                "capabilities": { "tools": {} }
            }),
        ),
        "initialize" => ok_json(
            id,
            json!({
                "protocolVersion": "2024-11-05",
                "capabilities": { "tools": {} },
                "serverInfo": {
                    "name": "XiaoZhiSpeaker",
                    "version": crate::VERSION
                }
            }),
        ),
        "ping" => ok_json(id, json!({})),
        "tools/list" => ok_json(id, json!({ "tools": tool_specs() })),
        "tools/call" => {
            let result = call_tool(shared, audio, params);
            ok_json(id, result)
        }
        other => err_json(id, -32601, &format!("unsupported mcp method: {}", other)),
    };

    Some(proto::mcp_envelope(session_id, reply_payload))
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

fn tool_specs() -> Value {
    json!([
        {
            "name": "self.get_device_status",
            "description": "获取小智音箱当前设备状态（版本号、对话状态、界面主题、音乐源配置与连接模式）",
            "inputSchema": {
                "type": "object",
                "properties": {}
            }
        },
        {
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
        },
        {
            "name": "self.music.play",
            "description": "通过洛雪音乐接口搜索并播放歌曲。可传歌名或关键词与可选歌手名",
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
                    }
                },
                "required": ["keyword"]
            }
        },
        {
            "name": "self.music.control",
            "description": "控制音箱当前音乐播放：暂停、继续、下一首或停止",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": {
                        "type": "string",
                        "enum": ["pause", "resume", "next", "stop"],
                        "description": "控制动作"
                    }
                },
                "required": ["action"]
            }
        },
        {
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
        }
    ])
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

fn call_tool(shared: &Arc<Shared>, audio: &Arc<Mutex<AudioPath>>, params: &Value) -> Value {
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
                        "ready": cfg.music.ready()
                    },
                    "xiaozhi": {
                        "enabled": cfg.xiaozhi.enabled,
                        "asrMode": cfg.xiaozhi.asr_mode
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
            match music::search_and_resolve(&music_cfg, &query) {
                Ok((track, url, tracks)) => {
                    let display = track.display();
                    let tname = track.name.clone();
                    let tartist = track.artist.clone();
                    let tsrc = track.source.clone();
                    shared.push_event(Event::MusicPlay { track, url, tracks });
                    tool_result(
                        json!({
                            "ok": true,
                            "name": tname,
                            "artist": tartist,
                            "source": tsrc,
                            "message": format!("已找到并准备播放 {}", display)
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
        "self.music.control" => {
            let action = pick_str(&args, &["action"]);
            let intent_name = match action.as_str() {
                "pause" => "musicPause",
                "resume" | "play" => "musicResume",
                "next" | "skip" => "musicNext",
                "stop" => "musicStop",
                _ => {
                    return tool_result(
                        json!({ "ok": false, "error": format!("不支持的音乐控制动作: {}", action) }),
                        true,
                    );
                }
            };
            shared.push_event(Event::Skill {
                intent: json!({ "intent": intent_name, "silent": true }),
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
        assert!(tools.iter().any(|t| t["name"] == "self.music.control"));
        assert!(tools.iter().any(|t| t["name"] == "self.audio_speaker.set_volume"));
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

        // music control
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

        // Events queued
        assert!(matches!(s.poll_event(), Some(Event::Skill { .. })));
        assert!(matches!(s.poll_event(), Some(Event::MusicPlay { .. })));
        assert!(matches!(s.poll_event(), Some(Event::Skill { .. })));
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
}
