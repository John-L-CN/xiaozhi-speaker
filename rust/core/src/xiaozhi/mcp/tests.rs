use std::io::{Read, Write};
use std::net::TcpListener;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;

use serde_json::{json, Value};

use super::{clear_vision, handle, handle_inner};
use crate::book;
use crate::config::Config;
use crate::engine::{AudioPath, Shared};
use crate::event::Event;
use crate::xiaozhi::photo::{PhotoCapture, VisionConfig};

static NEXT_CTX: AtomicU64 = AtomicU64::new(0);

fn test_ctx(cfg: Config) -> (Arc<Shared>, Arc<Mutex<AudioPath>>) {
    let shared = Arc::new(Shared::new());
    let n = NEXT_CTX.fetch_add(1, Ordering::Relaxed);
    let dir = std::env::temp_dir().join(format!("xz-mcp-test-{}-{n}", std::process::id()));
    let audio = Arc::new(Mutex::new(AudioPath::new_for_test(cfg, dir)));
    (shared, audio)
}

fn rpc(id: u64, method: &str, params: Value) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "method": method,
        "params": params
    })
}

fn rpc_call(shared: &Arc<Shared>, audio: &Arc<Mutex<AudioPath>>, message: &Value) -> Value {
    let raw = handle(shared, audio, "sess", message).expect("request should produce a reply");
    let envelope: Value = serde_json::from_str(&raw).unwrap();
    assert_eq!(envelope["type"], "mcp");
    assert_eq!(envelope["session_id"], "sess");
    assert_eq!(envelope["payload"]["jsonrpc"], "2.0");
    envelope["payload"].clone()
}

fn rpc_result(shared: &Arc<Shared>, audio: &Arc<Mutex<AudioPath>>, message: &Value) -> Value {
    let payload = rpc_call(shared, audio, message);
    assert!(payload.get("error").is_none(), "unexpected error: {payload}");
    payload["result"].clone()
}

fn tool_call(
    shared: &Arc<Shared>,
    audio: &Arc<Mutex<AudioPath>>,
    id: u64,
    name: &str,
    arguments: Value,
) -> Value {
    rpc_result(
        shared,
        audio,
        &rpc(
            id,
            "tools/call",
            json!({ "name": name, "arguments": arguments }),
        ),
    )
}

/// 接收固定数量的 HTTP 请求并依次回放 JSON 响应，返回完整请求文本供断言。
fn recording_server(bodies: Vec<&'static str>) -> (u16, thread::JoinHandle<Vec<String>>) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    let handle = thread::spawn(move || {
        let mut requests = Vec::new();
        for body in bodies {
            let (mut stream, _) = listener.accept().unwrap();
            let mut raw = Vec::new();
            let mut chunk = [0u8; 4096];
            let mut header_end = None;
            let mut content_len = 0usize;
            loop {
                let n = stream.read(&mut chunk).unwrap();
                if n == 0 {
                    break;
                }
                raw.extend_from_slice(&chunk[..n]);
                if header_end.is_none() {
                    if let Some(p) = raw.windows(4).position(|w| w == b"\r\n\r\n") {
                        header_end = Some(p + 4);
                        let headers = String::from_utf8_lossy(&raw[..p]).to_ascii_lowercase();
                        for line in headers.lines() {
                            if let Some(v) = line.strip_prefix("content-length:") {
                                content_len = v.trim().parse().unwrap_or(0);
                            }
                        }
                    }
                }
                if let Some(end) = header_end {
                    if raw.len() >= end + content_len {
                        break;
                    }
                }
            }
            requests.push(String::from_utf8_lossy(&raw).to_string());
            let response = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                body.len(),
                body
            );
            stream.write_all(response.as_bytes()).unwrap();
        }
        requests
    });
    (port, handle)
}

#[test]
fn ignores_notifications_and_malformed_messages() {
    let (s, a) = test_ctx(Config::default());
    let notification = json!({"jsonrpc": "2.0", "method": "notifications/initialized"});
    assert!(handle(&s, &a, "s1", &notification).is_none());

    let null_id = json!({"jsonrpc": "2.0", "id": null, "method": "ping"});
    assert!(handle(&s, &a, "s1", &null_id).is_none());

    let array = json!(["not", "an", "object"]);
    assert!(handle(&s, &a, "s1", &array).is_none());
}

#[test]
fn handshake_catalog_and_book_visibility() {
    let (s, a) = test_ctx(Config::default());

    let init = rpc_result(&s, &a, &rpc(1, "initialize", json!({})));
    assert_eq!(init["protocolVersion"], "2024-11-05");
    assert_eq!(init["capabilities"]["tools"], json!({}));
    assert_eq!(init["serverInfo"]["name"], "XiaoZhiSpeaker");
    assert!(init.get("resultType").is_none());

    let pong = rpc_result(&s, &a, &rpc(2, "ping", json!({})));
    assert_eq!(pong, json!({}));

    let listed = rpc_result(&s, &a, &rpc(3, "tools/list", json!({})));
    let tools = listed["tools"].as_array().unwrap();
    for expected in [
        "self.music.play",
        "self.music.search_playlists",
        "self.music.play_playlist",
        "self.music.control",
        "self.audio_speaker.set_volume",
        "self.audio_speaker.adjust_volume",
        "self.device.set_brightness",
        "self.device.adjust_brightness",
        "self.device.screen",
        "self.device.open_app",
        "self.device.close_app",
        "self.audio.play_url",
    ] {
        assert!(
            tools.iter().any(|tool| tool["name"] == expected),
            "missing tool {expected}"
        );
    }
    assert!(!tools.iter().any(|tool| tool["name"] == "self.book.play"));

    let mode = tool_call(
        &s,
        &a,
        31,
        "self.music.control",
        json!({"action": "loop_single"}),
    );
    assert_eq!(mode["isError"], false);
    match s.poll_event() {
        Some(Event::Skill { intent }) => {
            assert_eq!(intent["intent"], "musicPlayMode");
            assert_eq!(intent["mode"], "single");
        }
        other => panic!("unexpected event: {other:?}"),
    }

    a.lock().unwrap().cfg.book = book::BookConfig {
        enabled: true,
        base_url: "http://127.0.0.1:3002".into(),
        token: String::new(),
        timeout_ms: 5000,
    };
    let listed = rpc_result(&s, &a, &rpc(4, "tools/list", json!({})));
    let tools = listed["tools"].as_array().unwrap();
    assert!(tools.iter().any(|tool| tool["name"] == "self.book.play"));
    assert!(tools.iter().any(|tool| tool["name"] == "self.book.list"));
}

#[test]
fn modern_protocol_metadata_and_pagination() {
    let (s, a) = test_ctx(Config::default());

    // discover 即使不带现代版本元数据，也返回现代结果元数据。
    let discovered = rpc_result(&s, &a, &rpc(1, "server/discover", json!({})));
    assert_eq!(discovered["supportedVersions"][0], "2026-07-28");
    assert_eq!(discovered["supportedVersions"][1], "2024-11-05");
    assert_eq!(discovered["ttlMs"], 60_000);
    assert_eq!(discovered["cacheScope"], "private");
    assert_eq!(discovered["resultType"], "complete");
    assert_eq!(
        discovered["_meta"]["io.modelcontextprotocol/serverInfo"]["name"],
        "XiaoZhiSpeaker"
    );

    let meta = json!({
        "_meta": { "io.modelcontextprotocol/protocolVersion": "2026-07-28" }
    });
    let first_page = rpc_result(&s, &a, &rpc(2, "tools/list", meta.clone()));
    assert!(!first_page["tools"].as_array().unwrap().is_empty());
    assert_eq!(first_page["ttlMs"], 60_000);
    assert_eq!(first_page["cacheScope"], "private");
    assert_eq!(first_page["resultType"], "complete");

    let mut next = meta.clone();
    next["cursor"] = json!("page-2");
    let second_page = rpc_result(&s, &a, &rpc(3, "tools/list", next));
    assert_eq!(second_page["tools"], json!([]));
    assert_eq!(second_page["ttlMs"], 60_000);
    assert_eq!(second_page["resultType"], "complete");

    let legacy_page = rpc_result(&s, &a, &rpc(4, "tools/list", json!({"cursor": "page-2"})));
    assert!(!legacy_page["tools"].as_array().unwrap().is_empty());
    assert!(legacy_page.get("ttlMs").is_none());
    assert!(legacy_page.get("resultType").is_none());
}

#[test]
fn unknown_method_and_tool_are_reported() {
    let (s, a) = test_ctx(Config::default());

    let payload = rpc_call(&s, &a, &rpc(1, "does/not/exist", json!({})));
    assert_eq!(payload["error"]["code"], -32601);
    assert!(payload["error"]["message"]
        .as_str()
        .unwrap()
        .contains("unsupported mcp method"));

    let unknown = tool_call(&s, &a, 2, "self.unknown.tool", json!({}));
    assert_eq!(unknown["isError"], true);
    assert!(unknown["content"][0]["text"]
        .as_str()
        .unwrap()
        .contains("unknown tool"));
}

#[test]
fn audio_play_url_and_book_tools_work() {
    let (port, server) = recording_server(vec![
        r#"{"books":[{"id":9,"title":"猜猜我有多爱你","description":"","chapter_count":1}],"count":1}"#,
        r#"{"status":"ok","album":{"id":9,"title":"猜猜我有多爱你"},"chapter":{"id":901,"album_id":9,"title":"第1集","index":1,"total_chapters":1}}"#,
        r#"{"album":{"id":9,"title":"猜猜我有多爱你"},"chapters":[{"id":901,"title":"第1集"}]}"#,
    ]);

    let mut cfg = Config::default();
    cfg.book = book::BookConfig {
        enabled: true,
        base_url: format!("http://127.0.0.1:{port}"),
        token: String::new(),
        timeout_ms: 5000,
    };
    let (s, a) = test_ctx(cfg);

    let bad = tool_call(&s, &a, 1, "self.audio.play_url", json!({"url": "http:"}));
    assert_eq!(bad["isError"], true);

    let good = tool_call(
        &s,
        &a,
        2,
        "self.audio.play_url",
        json!({"url": "https://example.com/book.mp3", "title": "第1集", "album": "佩奇"}),
    );
    assert_eq!(good["isError"], false);
    assert!(a.lock().unwrap().end_after_playback);
    assert!(matches!(s.poll_event(), Some(Event::MusicPlay { .. })));

    a.lock().unwrap().end_after_playback = false;
    let listed = tool_call(&s, &a, 3, "self.book.list", json!({"limit": 10}));
    assert_eq!(listed["isError"], false);

    let played = tool_call(
        &s,
        &a,
        4,
        "self.book.play",
        json!({"query": "猜猜我有多爱你"}),
    );
    assert_eq!(played["isError"], false);
    assert!(a.lock().unwrap().end_after_playback);
    assert!(matches!(s.poll_event(), Some(Event::MusicPlay { .. })));

    let requests = server.join().unwrap();
    assert_eq!(requests.len(), 3);
}

#[test]
fn calls_volume_music_control_and_play() {
    let mut cfg = Config::default();
    cfg.music.mode = "direct".into();
    cfg.music.direct_url = "https://example.com/song.mp3".into();
    let (s, a) = test_ctx(cfg);

    let volume = tool_call(
        &s,
        &a,
        10,
        "self.audio_speaker.set_volume",
        json!({"volume": 72}),
    );
    assert_eq!(volume["isError"], false);

    let play = tool_call(&s, &a, 11, "self.music.play", json!({"keyword": "晴天"}));
    assert_eq!(play["isError"], false);

    let pause = tool_call(&s, &a, 12, "self.music.control", json!({"action": "pause"}));
    assert_eq!(pause["isError"], false);

    let prev = tool_call(&s, &a, 13, "self.music.control", json!({"action": "prev"}));
    assert_eq!(prev["isError"], false);

    assert!(matches!(s.poll_event(), Some(Event::Skill { .. })));
    assert!(matches!(s.poll_event(), Some(Event::MusicCue { text }) if text.contains("晴天")));
    assert!(matches!(s.poll_event(), Some(Event::MusicPlay { .. })));
    assert!(matches!(s.poll_event(), Some(Event::Skill { .. })));
    assert!(matches!(s.poll_event(), Some(Event::Skill { .. })));
}

#[test]
fn camera_tool_only_listed_when_user_allows_photo() {
    let (s, a) = test_ctx(Config::default());

    let off = rpc_result(&s, &a, &rpc(1, "tools/list", json!({})));
    let off_tools = off["tools"].as_array().unwrap();
    assert!(!off_tools
        .iter()
        .any(|tool| tool["name"] == "self.camera.take_photo"));

    let disabled = rpc_result(&s, &a, &rpc(2, "server/discover", json!({})));
    assert!(disabled["capabilities"]["extensions"].is_null());

    a.lock().unwrap().cfg.xiaozhi.allow_photo = true;
    let on = rpc_result(&s, &a, &rpc(3, "tools/list", json!({})));
    let on_tools = on["tools"].as_array().unwrap();
    let photo = on_tools
        .iter()
        .find(|tool| tool["name"] == "self.camera.take_photo")
        .expect("allow_photo 打开后应出现拍照工具");
    assert_eq!(photo["inputSchema"]["required"][0], "question");
    assert_eq!(photo["inputSchema"]["properties"]["camera"]["type"], "integer");

    let enabled = rpc_result(&s, &a, &rpc(4, "server/discover", json!({})));
    assert!(enabled["capabilities"]["extensions"]["me.xiaozhi/vision"].is_object());
}

#[test]
fn camera_tool_reports_missing_vision_before_touching_camera() {
    let mut cfg = Config::default();
    cfg.xiaozhi.allow_photo = true;
    let (s, a) = test_ctx(cfg);
    let vision = Mutex::new(VisionConfig::default());
    let capture: PhotoCapture = |_| panic!("没有视觉地址时不应调用相机");

    let raw = handle_inner(
        &s,
        &a,
        "s",
        &rpc(
            7,
            "tools/call",
            json!({"name": "self.camera.take_photo", "arguments": {"question": "这是什么"}}),
        ),
        &vision,
        Some(capture),
    )
    .unwrap();
    let envelope: Value = serde_json::from_str(&raw).unwrap();
    let result = &envelope["payload"]["result"];
    assert_eq!(result["isError"], true);
    let text = result["content"][0]["text"].as_str().unwrap();
    assert!(text.contains("视觉服务尚未就绪"), "{text}");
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
    let (port, server) = recording_server(vec![
        r#"{"success":true,"response":"桌上有一只杯子"}"#,
    ]);

    let init = rpc(
        1,
        "initialize",
        json!({"capabilities": {"vision": {
            "url": format!("http://127.0.0.1:{port}/vision"),
            "token": "legacy-tok"
        }}}),
    );
    handle_inner(&s, &a, "sess", &init, &vision, Some(capture)).unwrap();
    assert!(vision.lock().unwrap().is_ready());

    let call = rpc(
        2,
        "tools/call",
        json!({
            "name": "self.camera.take_photo",
            "arguments": {"question": "桌上有什么", "camera": 0}
        }),
    );
    let raw = handle_inner(&s, &a, "sess", &call, &vision, Some(capture)).unwrap();
    let envelope: Value = serde_json::from_str(&raw).unwrap();
    let result = &envelope["payload"]["result"];
    assert_eq!(result["isError"], false, "{envelope}");
    let text = result["content"][0]["text"].as_str().unwrap();
    let inner: Value = serde_json::from_str(text).unwrap();
    assert_eq!(inner["ok"], true);
    assert_eq!(inner["description"], "桌上有一只杯子");

    let requests = server.join().unwrap();
    let request = &requests[0];
    assert!(request
        .to_ascii_lowercase()
        .contains("authorization: bearer legacy-tok"));
    assert!(request.contains("name=\"question\"\r\n\r\n桌上有什么\r\n"));
    assert!(request.contains("filename=\"camera.jpg\""));
    assert!(request.contains("Content-Type: image/jpeg"));

    clear_vision(&vision);
    let raw = handle_inner(&s, &a, "sess", &call, &vision, Some(capture)).unwrap();
    let envelope: Value = serde_json::from_str(&raw).unwrap();
    let result = &envelope["payload"]["result"];
    assert_eq!(result["isError"], true);
    let text = result["content"][0]["text"].as_str().unwrap();
    assert!(text.contains("视觉服务尚未就绪"), "{text}");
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
    let (port, server) = recording_server(vec![
        r#"{"success":true,"response":"前面有一只猫"}"#,
    ]);

    let call = rpc(
        9,
        "tools/call",
        json!({
            "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {
                    "extensions": {
                        "me.xiaozhi/vision": {
                            "url": format!("http://127.0.0.1:{port}/vision"),
                            "token": "modern-tok"
                        }
                    }
                }
            },
            "name": "self.camera.take_photo",
            "arguments": {"question": "前面有人吗", "camera": 1}
        }),
    );
    let raw = handle_inner(&s, &a, "sess", &call, &vision, Some(capture)).unwrap();
    let envelope: Value = serde_json::from_str(&raw).unwrap();
    let result = &envelope["payload"]["result"];
    assert_eq!(result["resultType"], "complete");
    assert!(result["_meta"]["io.modelcontextprotocol/serverInfo"]["name"].is_string());
    assert_eq!(result["isError"], false, "{envelope}");
    let text = result["content"][0]["text"].as_str().unwrap();
    let inner: Value = serde_json::from_str(text).unwrap();
    assert_eq!(inner["description"], "前面有一只猫");

    let requests = server.join().unwrap();
    assert!(requests[0]
        .to_ascii_lowercase()
        .contains("authorization: bearer modern-tok"));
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
        &rpc(
            3,
            "tools/call",
            json!({"name": "self.camera.take_photo", "arguments": {"question": "这是什么"}}),
        ),
        &vision,
        Some(capture),
    )
    .unwrap();
    let envelope: Value = serde_json::from_str(&raw).unwrap();
    let result = &envelope["payload"]["result"];
    assert_eq!(result["isError"], true);
    let text = result["content"][0]["text"].as_str().unwrap();
    assert!(text.contains("允许 AI 拍照"), "{text}");
}

#[test]
fn music_play_reports_error_when_unconfigured() {
    let (s, a) = test_ctx(Config::default());
    let result = tool_call(&s, &a, 20, "self.music.play", json!({"keyword": "晴天"}));
    assert_eq!(result["isError"], true);
}

#[test]
fn calls_device_control_tools() {
    let (s, a) = test_ctx(Config::default());
    let cases = [
        (
            "self.audio_speaker.adjust_volume",
            json!({"direction": "up"}),
            "volumeUp",
        ),
        (
            "self.device.set_brightness",
            json!({"brightness": 42}),
            "brightnessSet",
        ),
        (
            "self.device.adjust_brightness",
            json!({"direction": "down"}),
            "brightnessDown",
        ),
        ("self.device.screen", json!({"action": "off"}), "screenOff"),
        ("self.device.open_app", json!({"name": "设置"}), "appOpen"),
        ("self.device.close_app", json!({}), "appClose"),
    ];

    for (index, (tool, arguments, intent)) in cases.iter().enumerate() {
        let result = tool_call(&s, &a, 100 + index as u64, tool, arguments.clone());
        assert_eq!(result["isError"], false, "{tool}: {result}");
        match s.poll_event() {
            Some(Event::Skill { intent: got }) => assert_eq!(got["intent"], *intent, "{tool}"),
            other => panic!("{tool} unexpected event: {other:?}"),
        }
    }

    let bad = tool_call(&s, &a, 200, "self.device.open_app", json!({}));
    assert_eq!(bad["isError"], true);
}
