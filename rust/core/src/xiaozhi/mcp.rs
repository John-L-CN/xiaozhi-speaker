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

fn tool_specs(audio: &Arc<Mutex<AudioPath>>) -> Value {
    crate::tools::mcp_tools_list(audio)
}

fn call_tool(
    shared: &Arc<Shared>,
    audio: &Arc<Mutex<AudioPath>>,
    params: &Value,
    vision: &Mutex<VisionConfig>,
    capture: Option<PhotoCapture>,
) -> Value {
    crate::tools::call_tool_for_mcp(shared, audio, params, vision, capture)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::book;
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
