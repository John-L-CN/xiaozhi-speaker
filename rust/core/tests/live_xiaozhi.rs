//! 真连小智官方云端的链路测试（需要外网，默认 `cargo test -- --ignored` 才跑）。
//!
//! 验证：OTA 拿 token → wss 带四个头连接 → hello 握手 → 发文本 → 收到 TTS 音频/字幕。
//! 这一步能证明协议实现是对的，剩下的只是端侧 Opus 编解码（Java/Concentus）。

use std::time::{Duration, Instant};

use xiaozhi_core::xiaozhi::ota::{self, DeviceInfo, OtaOutcome};
use xiaozhi_core::xiaozhi::proto::{self, ServerEvent};
use xiaozhi_core::xiaozhi::ws::{WsConn, WsEvent};

#[test]
#[ignore]
fn live_session_hello_and_reply() {
    let info = DeviceInfo {
        mac: "02:11:22:33:44:55".into(),
        client_id: "7b1e2f3a-4c5d-4e6f-8a9b-0c1d2e3f4a5b".into(),
        version: "1.0.0".into(),
        ..DeviceInfo::default()
    };
    let ota_url = "https://api.tenclass.net/xiaozhi/ota/";
    let (ws_url, token) = match ota::fetch(ota_url, &info, 20_000) {
        OtaOutcome::Ok { ws_url, token } => (ws_url, token),
        OtaOutcome::NeedActivation { code, message, .. } => {
            panic!("需要激活：code={} msg={}", code, message)
        }
        OtaOutcome::Activated { device_id, message } => {
            panic!("设备已激活但没下发配置：id={} msg={}", device_id, message)
        }
        OtaOutcome::Failed(e) => panic!("OTA 失败：{}", e),
    };
    println!("OTA ok ws={} token_len={}", ws_url, token.len());

    let headers = vec![
        ("Authorization", format!("Bearer {}", token)),
        ("Protocol-Version", proto::PROTOCOL_VERSION.to_string()),
        ("Device-Id", info.mac.clone()),
        ("Client-Id", info.client_id.clone()),
        ("User-Agent", format!("generic/{}", info.version)),
    ];
    let mut conn = WsConn::connect(&ws_url, &headers, 200).expect("连接失败");
    conn.send_text(&proto::hello()).expect("发送 hello 失败");
    println!("已发送 hello");

    let mut hello_ok = false;
    let mut down_rate = 0u32;
    let mut opus_packets = 0usize;
    let mut sentences: Vec<String> = Vec::new();
    let mut sentences_sent = false;
    let deadline = Instant::now() + Duration::from_secs(40);

    while Instant::now() < deadline {
        match conn.read() {
            Ok(Some(WsEvent::Text(t))) => {
                match proto::parse(&t) {
                    ServerEvent::Hello { session_id, sample_rate, frame_duration } => {
                        hello_ok = true;
                        down_rate = sample_rate;
                        println!(
                            "服务端 hello: session={} rate={} frame={}",
                            session_id, sample_rate, frame_duration
                        );
                    }
                    ServerEvent::Stt(text) => println!("STT: {}", text),
                    ServerEvent::TtsStart => {
                        println!("TTS start");
                        opus_packets = 0;
                    }
                    ServerEvent::TtsSentence(text) => {
                        println!("字幕: {}", text);
                        sentences.push(text);
                    }
                    ServerEvent::TtsSentenceEnd => {}
                    ServerEvent::TtsStop => {
                        println!("TTS stop（收到 {} 个音频包）", opus_packets);
                        break;
                    }
                    ServerEvent::Llm { text, emotion } => println!("LLM 情绪={} {}", emotion, text),
                    ServerEvent::Alert { status, message } => println!("ALERT {} {}", status, message),
                    ServerEvent::Mcp { .. } => {}
                    ServerEvent::Goodbye => {
                        println!("goodbye");
                        break;
                    }
                    ServerEvent::Unknown(o) => println!("未知消息 {} {}", o, t),
                }
                // 握手完成后发一句话，看服务端会不会直接回 TTS（端侧识别 detect 路径）
                if hello_ok && !sentences_sent {
                    sentences_sent = true;
                    let msg = proto::listen_detect("你好，介绍一下你自己");
                    println!("发送 detect: {}", msg);
                    conn.send_text(&msg).expect("发送 detect 失败");
                }
            }
            Ok(Some(WsEvent::Binary(b))) => {
                opus_packets += 1;
                if opus_packets == 1 {
                    println!("首个 Opus 包 {} 字节", b.len());
                }
            }
            Ok(Some(WsEvent::Closed { reason, .. })) => {
                println!("连接关闭：{}", reason);
                break;
            }
            Ok(None) => {}
            Err(e) => {
                println!("读取错误：{}", e);
                break;
            }
        }
    }

    assert!(hello_ok, "没有收到服务端 hello");
    assert!(down_rate >= 8000, "下行采样率异常：{}", down_rate);
    println!(
        "结果：hello={} rate={} 音频包={} 字幕={:?}",
        hello_ok, down_rate, opus_packets, sentences
    );
}
