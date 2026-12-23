//! 小智会话：OTA → WebSocket → hello → 上下行 → 打断/重连。
//!
//! 一条独立线程跑阻塞 IO；与核心之间只有三样东西：
//! - [`Shared`] 的事件队列（所有状态都变成事件给 Java）
//! - `AudioPath`（只在 tts.start/stop 这种瞬间改状态时短暂加锁，网络期间绝不持锁）
//! - Opus 环形缓冲：下行包给 Java 解码播放，上行包由 Java 编码后塞进来

use std::collections::VecDeque;
use std::sync::atomic::Ordering;
use std::sync::mpsc::{channel, Receiver, RecvTimeoutError, Sender};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;

use crate::book::{self, BookPlayRequest};
use crate::config::Config;
use crate::engine::{AudioPath, Shared};
use crate::event::Event;
use crate::skills;
use crate::state::{now_ms, State};
use crate::xiaozhi::mcp;
use crate::xiaozhi::ota::{self, DeviceInfo, OtaOutcome};
use crate::xiaozhi::photo::VisionConfig;
use crate::xiaozhi::proto::{self, ServerEvent};
use crate::xiaozhi::ws::{WsConn, WsEvent};

#[derive(Debug)]
pub enum Cmd {
    Connect,
    /// 启动/重连时的静默连接：需要激活码时展示一次即返回，不阻塞等 2 分钟
    ConnectAuto,
    Disconnect,
    /// 端侧 ASR 的结果：直接 detect 给服务端
    SendText(String),
    ListenStart,
    ListenStop,
    /// 上行 Opus 包（60ms）
    SendAudio(Vec<u8>),
    /// 异步 MCP 工具执行结果，回到会话线程发送
    McpReply(String),
    Abort,
}

#[derive(Clone, Debug)]
struct CachedEndpoint {
    ota_url: String,
    mac: String,
    ws_url: String,
    token: String,
}

enum ResolveOutcome {
    Ready(String, String),
    NeedActivation,
    Failed(String),
}

enum ConnectOutcome {
    Connected(WsConn),
    NeedActivation,
    Failed(String),
}

pub struct XzSession {
    tx: Sender<Cmd>,
    pub connected: Arc<Mutex<bool>>,
    pub activation_code: Arc<Mutex<String>>,
    thread: Option<JoinHandle<()>>,
    quit: Arc<Mutex<bool>>,
}

struct Ctx {
    shared: Arc<Shared>,
    audio: Arc<Mutex<AudioPath>>,
    connected: Arc<Mutex<bool>>,
    activation: Arc<Mutex<String>>,
    quit: Arc<Mutex<bool>>,
    tx: Sender<Cmd>,
    cache: Arc<Mutex<Option<CachedEndpoint>>>,
    /// 网关下发的视觉上传配置；每次重新建连先清空。
    vision: Arc<Mutex<VisionConfig>>,
}

impl XzSession {
    pub fn spawn(shared: Arc<Shared>, audio: Arc<Mutex<AudioPath>>) -> XzSession {
        let (tx, rx) = channel();
        let connected = Arc::new(Mutex::new(false));
        let activation = Arc::new(Mutex::new(String::new()));
        let quit = Arc::new(Mutex::new(false));
        let cache = Arc::new(Mutex::new(None));
        let vision = Arc::new(Mutex::new(VisionConfig::default()));
        let ctx = Ctx {
            shared,
            audio,
            connected: connected.clone(),
            activation: activation.clone(),
            quit: quit.clone(),
            tx: tx.clone(),
            cache,
            vision,
        };
        let thread = thread::Builder::new()
            .name("xz-xiaozhi".into())
            .spawn(move || run(ctx, rx))
            .ok();
        XzSession { tx, connected, activation_code: activation, thread, quit }
    }

    pub fn send(&self, c: Cmd) {
        let _ = self.tx.send(c);
    }

    pub fn is_connected(&self) -> bool {
        *self.connected.lock().unwrap()
    }

    pub fn activation(&self) -> String {
        self.activation_code.lock().unwrap().clone()
    }
}

impl Drop for XzSession {
    fn drop(&mut self) {
        *self.quit.lock().unwrap() = true;
        let _ = self.tx.send(Cmd::Disconnect);
        if let Some(h) = self.thread.take() {
            let _ = h.join();
        }
    }
}

/// 由 MAC 派生稳定的 UUID（v4 形式，位不严格但服务端只校验格式）。
fn uuid_from_mac(mac: &str) -> String {
    let hex: String = mac.chars().filter(|c| c.is_ascii_hexdigit()).collect();
    let mut h = String::new();
    for c in hex.chars() {
        h.push(c.to_ascii_lowercase());
    }
    while h.len() < 32 {
        h.push('0');
    }
    format!(
        "{}-{}-4{}-8{}-{}",
        &h[0..8],
        &h[8..12],
        &h[13..16],
        &h[17..20],
        &h[20..32]
    )
}

fn cfg_of(audio: &Arc<Mutex<AudioPath>>) -> Config {
    audio.lock().unwrap().cfg.clone()
}

pub(crate) fn device_info(c: &Config) -> DeviceInfo {
    DeviceInfo {
        mac: if c.xiaozhi.device_mac.is_empty() {
            "02:00:00:00:00:01".to_string()
        } else {
            c.xiaozhi.device_mac.clone()
        },
        client_id: if c.xiaozhi.client_id.trim().is_empty() {
            // 官方 OTA 只认 UUID 格式的 client_id（填别的会 400 Invalid client ID），
            // 这里用 MAC 派生一个稳定的 UUID，Java 侧生成后会覆盖它。
            uuid_from_mac(&c.xiaozhi.device_mac)
        } else {
            c.xiaozhi.client_id.clone()
        },
        version: crate::VERSION.to_string(),
        board: "Tangbao Speaker".into(),
        language: "zh-CN".into(),
    }
}

fn push_status(ctx: &Ctx, state: &str, msg: &str) {
    ctx.shared.push_event(Event::XiaozhiStatus {
        state: state.to_string(),
        msg: msg.to_string(),
        activation: ctx.activation.lock().unwrap().clone(),
    });
    if state == "connected" {
        *ctx.connected.lock().unwrap() = true;
    } else if state == "error" || state == "disconnected" {
        *ctx.connected.lock().unwrap() = false;
    }
}

fn run(ctx: Ctx, rx: Receiver<Cmd>) {
    loop {
        if *ctx.quit.lock().unwrap() {
            return;
        }
        let cmd = match rx.recv_timeout(Duration::from_millis(200)) {
            Ok(c) => c,
            Err(RecvTimeoutError::Timeout) => continue,
            Err(RecvTimeoutError::Disconnected) => return,
        };
        let (auto_mode, initial) = match cmd {
            // Disconnect 仅断开当前 WS，绝不退出会话线程，保证后续点击或唤醒可重新建连
            Cmd::Disconnect => {
                *ctx.connected.lock().unwrap() = false;
                ctx.shared.push_event(Event::XiaozhiUplink { on: false });
                continue;
            }
            Cmd::ListenStop | Cmd::Abort => {
                ctx.shared.push_event(Event::XiaozhiUplink { on: false });
                continue;
            }
            Cmd::Connect => (false, None),
            Cmd::ConnectAuto => (true, None),
            Cmd::ListenStart => (true, Some(Cmd::ListenStart)),
            Cmd::SendText(t) => (true, Some(Cmd::SendText(t))),
            _ => continue,
        };
        if !cfg_of(&ctx.audio).xiaozhi.enabled {
            if !auto_mode || initial.is_some() {
                push_status(&ctx, "error", "小智未启用");
                ctx.shared.push_event(Event::XiaozhiUplink { on: false });
                reset_unfinished_state(&ctx);
            }
            continue;
        }
        push_status(&ctx, "connecting", "正在连接小智服务");
        match connect(&ctx, &rx, auto_mode) {
            ConnectOutcome::Connected(conn) => {
                *ctx.connected.lock().unwrap() = true;
                push_status(&ctx, "connected", "已连接小智");
                pump(&ctx, &rx, conn, initial);
                *ctx.connected.lock().unwrap() = false;
                ctx.shared.push_event(Event::XiaozhiUplink { on: false });
                push_status(&ctx, "disconnected", "小智连接已断开");
            }
            ConnectOutcome::NeedActivation => {
                *ctx.connected.lock().unwrap() = false;
                ctx.shared.push_event(Event::XiaozhiUplink { on: false });
                if initial.is_some() {
                    ctx.shared.push_event(Event::error("xiaozhi", "请先到设置-小智AI完成设备激活"));
                    reset_unfinished_state(&ctx);
                }
            }
            ConnectOutcome::Failed(e) => {
                *ctx.connected.lock().unwrap() = false;
                ctx.shared.push_event(Event::XiaozhiUplink { on: false });
                push_status(&ctx, "error", &e);
                if !auto_mode || initial.is_some() {
                    ctx.shared.push_event(Event::error("xiaozhi", e));
                }
                if initial.is_some() {
                    reset_unfinished_state(&ctx);
                }
            }
        }
    }
}

fn reset_unfinished_state(ctx: &Ctx) {
    let mut a = ctx.audio.lock().unwrap();
    if matches!(a.state, State::Listening | State::Thinking | State::Waked) {
        a.rec.clear();
        a.had_speech = false;
        a.clear_cloud_stt_wait();
        a.set_state(&ctx.shared, State::Sleep);
    }
}

fn connect_ws_and_hello(
    ctx: &Ctx,
    ws_url: &str,
    token: &str,
    info: &DeviceInfo,
) -> Result<WsConn, String> {
    if ws_url.trim().is_empty() {
        return Err("服务端没有返回 WebSocket 地址".into());
    }
    let hdrs = vec![
        ("Authorization", format!("Bearer {}", token)),
        ("Protocol-Version", proto::PROTOCOL_VERSION.to_string()),
        ("Device-Id", info.mac.clone()),
        ("Client-Id", info.client_id.clone()),
        ("User-Agent", format!("generic/{}", info.version)),
    ];
    push_status(ctx, "handshake", "正在握手中");
    let mut conn = WsConn::connect(ws_url.trim(), &hdrs, 120)?;
    conn.set_read_timeout(1500);
    conn.send_text(&proto::hello())?;

    // 等 hello（最多 8 秒）
    let deadline = now_ms() + 8000;
    while now_ms() < deadline {
        if *ctx.quit.lock().unwrap() {
            return Err("已取消".into());
        }
        match conn.read()? {
            Some(WsEvent::Text(t)) => match proto::parse(&t) {
                ServerEvent::Hello { session_id, sample_rate, .. } => {
                    ctx.shared.set_down_rate(sample_rate);
                    ctx.shared.push_event(Event::XiaozhiHello {
                        session_id,
                        sample_rate,
                    });
                    conn.set_read_timeout(100);
                    return Ok(conn);
                }
                ServerEvent::Alert { message, .. } => {
                    push_status(ctx, "error", &message);
                    return Err(message);
                }
                _ => {}
            },
            Some(WsEvent::Binary(_)) | Some(WsEvent::Closed { .. }) => {
                return Err("握手期间连接被关闭".into())
            }
            None => {}
        }
    }
    Err("等待服务端 hello 超时".into())
}

fn connect(ctx: &Ctx, rx: &Receiver<Cmd>, auto_mode: bool) -> ConnectOutcome {
    // 每次新建连接都丢弃上一会话的视觉地址，等待网关重新下发。
    mcp::clear_vision(&ctx.vision);
    let cfg = cfg_of(&ctx.audio);
    let x = &cfg.xiaozhi;
    if !x.enabled {
        return ConnectOutcome::Failed("小智未启用".into());
    }
    let ota_url = if x.ota_url.trim().is_empty() {
        "https://api.tenclass.net/xiaozhi/ota/".to_string()
    } else {
        x.ota_url.trim().to_string()
    };
    let info = device_info(&cfg);
    let manual_ws = x.ws_url.trim().to_string();
    let manual_token = x.token.trim().to_string();

    if !manual_ws.is_empty() && !manual_token.is_empty() {
        return match connect_ws_and_hello(ctx, &manual_ws, &manual_token, &info) {
            Ok(conn) => ConnectOutcome::Connected(conn),
            Err(e) => ConnectOutcome::Failed(e),
        };
    }

    // 优先复用当前会话缓存的 OTA 结果，省去每次唤醒重跑 OTA；失败则清缓存重新走 OTA
    let cached = { ctx.cache.lock().unwrap().clone() };
    if let Some(c) = cached {
        if c.ota_url == ota_url && c.mac == info.mac {
            if let Ok(conn) = connect_ws_and_hello(ctx, &c.ws_url, &c.token, &info) {
                return ConnectOutcome::Connected(conn);
            }
            *ctx.cache.lock().unwrap() = None;
        }
    }

    match resolve_endpoint(ctx, rx, &ota_url, &info, auto_mode) {
        ResolveOutcome::Ready(ws_url, token) => {
            *ctx.cache.lock().unwrap() = Some(CachedEndpoint {
                ota_url,
                mac: info.mac.clone(),
                ws_url: ws_url.clone(),
                token: token.clone(),
            });
            match connect_ws_and_hello(ctx, &ws_url, &token, &info) {
                Ok(conn) => ConnectOutcome::Connected(conn),
                Err(e) => ConnectOutcome::Failed(e),
            }
        }
        ResolveOutcome::NeedActivation => ConnectOutcome::NeedActivation,
        ResolveOutcome::Failed(e) => ConnectOutcome::Failed(e),
    }
}

/// 等一小会儿，同时保持响应 Disconnect / 退出。
fn idle_wait(ctx: &Ctx, rx: &Receiver<Cmd>, ms: u64) -> Result<(), String> {
    let deadline = now_ms() + ms;
    while now_ms() < deadline {
        if *ctx.quit.lock().unwrap() {
            return Err("已取消".into());
        }
        match rx.recv_timeout(Duration::from_millis(200)) {
            Ok(Cmd::Disconnect) => return Err("已取消".into()),
            Ok(_) => {}
            Err(RecvTimeoutError::Timeout) => {}
            Err(RecvTimeoutError::Disconnected) => return Err("已取消".into()),
        }
    }
    Ok(())
}

/// OTA → 激活 → OTA … 直到拿到可用的 WebSocket 地址与 token。
fn resolve_endpoint(
    ctx: &Ctx,
    rx: &Receiver<Cmd>,
    ota_url: &str,
    info: &DeviceInfo,
    auto_mode: bool,
) -> ResolveOutcome {
    let mut outcome = ota::fetch(ota_url, info, 15_000);
    let mut activation_rounds = 0u32;
    let mut activated_rounds = 0u32;
    loop {
        if *ctx.quit.lock().unwrap() {
            return ResolveOutcome::Failed("已取消".into());
        }
        match outcome {
            OtaOutcome::Ok { ws_url, token } => {
                ctx.activation.lock().unwrap().clear();
                return ResolveOutcome::Ready(ws_url, token);
            }
            OtaOutcome::Failed(e) => return ResolveOutcome::Failed(e),
            OtaOutcome::NeedActivation { code, message, challenge: _ } => {
                if !code.is_empty() {
                    *ctx.activation.lock().unwrap() = code.clone();
                }
                push_status(
                    ctx,
                    "activating",
                    if message.is_empty() {
                        "请在 xiaozhi.me 输入设备激活码"
                    } else {
                        &message
                    },
                );
                if auto_mode {
                    // 静默建连模式下不阻塞线程 2 分钟，立刻让出响应能力
                    return ResolveOutcome::NeedActivation;
                }
                activation_rounds += 1;
                if activation_rounds > 40 {
                    return ResolveOutcome::Failed(
                        "等待设备激活超时：请到 xiaozhi.me 输入激活码后再点「连接」".into(),
                    );
                }
                if let Err(e) = idle_wait(ctx, rx, 3000) {
                    return ResolveOutcome::Failed(e);
                }
                let fetched = ota::fetch(ota_url, info, 15_000);
                outcome = match fetched {
                    OtaOutcome::Ok { .. } | OtaOutcome::Activated { .. } => fetched,
                    other => {
                        let act = ota::activate(ota_url, info, 15_000);
                        match act {
                            OtaOutcome::Ok { .. } | OtaOutcome::Activated { .. } => act,
                            _ => other,
                        }
                    }
                };
            }
            OtaOutcome::Activated { device_id, message } => {
                activated_rounds += 1;
                if activated_rounds > 20 {
                    return ResolveOutcome::Failed(
                        "设备已激活，但服务端还没下发连接配置：请稍后在设置页点「连接」重试".into(),
                    );
                }
                let mut hint = String::from("设备已激活，正在等待服务端下发配置");
                if !device_id.is_empty() {
                    hint = format!("设备已激活（id {}），正在等待服务端下发配置", device_id);
                } else if !message.is_empty() {
                    hint = format!("{}，正在等待服务端下发配置", message);
                }
                ctx.activation.lock().unwrap().clear();
                push_status(ctx, "activated", &hint);
                if let Err(e) = idle_wait(ctx, rx, 1500) {
                    return ResolveOutcome::Failed(e);
                }
                outcome = ota::fetch(ota_url, info, 15_000);
            }
        }
    }
}

fn pump(ctx: &Ctx, rx: &Receiver<Cmd>, mut conn: WsConn, initial: Option<Cmd>) {
    let mut buffered: Vec<Cmd> = Vec::new();
    if let Some(c) = initial {
        buffered.push(c);
    }
    let mut last_ping_ms = now_ms();
    loop {
        if *ctx.quit.lock().unwrap() {
            conn.close();
            return;
        }
        // 1) 处理命令（限流：一次最多 20 条，避免饿死读取）
        for _ in 0..20 {
            match rx.try_recv() {
                Ok(Cmd::Disconnect) => {
                    conn.close();
                    return;
                }
                Ok(c) => buffered.push(c),
                Err(_) => break,
            }
        }
        for c in buffered.drain(..) {
            if let Err(e) = handle_cmd(ctx, &mut conn, c) {
                push_status(ctx, "error", &e);
                ctx.shared.push_event(Event::error("xiaozhi", e));
                conn.close();
                *ctx.connected.lock().unwrap() = false;
                return;
            }
        }
        // 25s 保活心跳，避免 NAT/移动路由器静默切断空闲 WS 连接
        let now = now_ms();
        if now.saturating_sub(last_ping_ms) >= 25_000 {
            last_ping_ms = now;
            if let Err(e) = conn.send_ping() {
                push_status(ctx, "error", &e);
                conn.close();
                return;
            }
        }
        // 2) 读一帧（最多 100ms）
        match conn.read() {
            Ok(Some(WsEvent::Binary(b))) => {
                if ctx.shared.is_playing() {
                    ctx.shared.push_tts_opus(b);
                }
            }
            Ok(Some(WsEvent::Text(t))) => {
                if !handle_text(ctx, &t) {
                    conn.close();
                    return;
                }
            }
            Ok(Some(WsEvent::Closed { code: _, reason })) => {
                push_status(ctx, "disconnected", &reason);
                ctx.audio.lock().unwrap().on_server_session_end(&ctx.shared);
                return;
            }
            Ok(None) => {}
            Err(e) => {
                push_status(ctx, "error", &e);
                return;
            }
        }
    }
}

fn handle_cmd(ctx: &Ctx, conn: &mut WsConn, c: Cmd) -> Result<(), String> {
    match c {
        Cmd::Connect | Cmd::ConnectAuto | Cmd::Disconnect => {}
        Cmd::SendText(text) => {
            conn.send_text(&proto::listen_detect(&text))?;
            ctx.shared.push_event(Event::XiaozhiUplink { on: false });
        }
        Cmd::ListenStart => {
            let mode = cfg_of(&ctx.audio).xiaozhi.listen_mode();
            conn.send_text(&proto::listen_start(mode))?;
            ctx.shared.push_event(Event::XiaozhiUplink { on: true });
        }
        Cmd::ListenStop => {
            conn.send_text(&proto::listen_stop())?;
            ctx.shared.push_event(Event::XiaozhiUplink { on: false });
        }
        Cmd::SendAudio(b) => {
            conn.send_binary(&b)?;
        }
        Cmd::McpReply(raw) => {
            conn.send_text(&raw)?;
        }
        Cmd::Abort => {
            let _ = conn.send_text(&proto::abort(proto::ABORT_WAKE_WORD));
            ctx.shared.clear_tts_opus();
            ctx.shared.push_event(Event::XiaozhiUplink { on: false });
        }
    }
    Ok(())
}

fn handle_text(ctx: &Ctx, raw: &str) -> bool {
    match proto::parse(raw) {
        ServerEvent::Stt(text) => {
            // 只在聆听/追问中（兼容服务端自行断句），或本地发完 listen stop 后的
            // Thinking 等待本轮结果时接受 stt；打断后迟到的上一轮 stt 仍会被忽略，
            // 不会把状态又拽回思考中或污染新一轮。
            let accepted = ctx.audio.lock().unwrap().accept_cloud_stt();
            if !accepted {
                ctx.shared.push_event(Event::Log {
                    level: "debug".into(),
                    msg: "忽略迟到的 stt（当前不在本轮聆听/等待结果）".into(),
                });
                return true;
            }
            // 云端识别模式下音频由小智云端做 ASR + LLM + TTS，本机技能解析默认不参与；
            // 但绘本点播必须走本机家庭绘本馆。未配置时云端会凭空编造「正在播放第 N 集」，
            // 配置了云端也不会驱动本机播放器。因此拿到云端 stt 文本后立刻短路绘本意图：
            // 中止云端本轮回复 → 退出聆听 → 本机解析/播报或给出未配置提示。
            let cfg = cfg_of(&ctx.audio);
            if cfg.skills.enabled {
                if let skills::Intent::BookPlay { query, random } = skills::parse(&text) {
                    let _ = ctx.tx.send(Cmd::Abort);
                    ctx.shared.clear_tts_opus();
                    ctx.shared.tts_clear();
                    ctx.shared.playing.store(false, Ordering::SeqCst);
                    ctx.shared.push_event(Event::XiaozhiUplink { on: false });
                    ctx.shared.push_event(Event::AsrFinal { text: text.clone() });
                    // 清掉本轮录音并把状态收回 Sleep；顺带排队 ListenStop 给占用中的云会话
                    ctx.audio.lock().unwrap().exit_conversation(&ctx.shared);
                    if !cfg.book.ready() {
                        let msg = "还没有配置家庭绘本馆服务，请先在音乐与技能设置里填写绘本服务地址";
                        ctx.shared.push_event(Event::error("book", "尚未配置并启用家庭绘本馆服务"));
                        ctx.shared.push_event(Event::Notice {
                            level: "warn".into(),
                            msg: msg.into(),
                        });
                        return true;
                    }
                    // 已配置：后台线程解析章节，解析期间不阻塞 WebSocket 心跳/读循环
                    let shared = ctx.shared.clone();
                    let book_cfg = cfg.book.clone();
                    let q = query.unwrap_or_default();
                    let rand_pick = random || q.trim().is_empty();
                    let _ = thread::Builder::new()
                        .name("xz-book-voice".into())
                        .spawn(move || {
                            let req = BookPlayRequest {
                                query: q,
                                random: rand_pick,
                                ..BookPlayRequest::default()
                            };
                            match book::resolve_play(&book_cfg, &req) {
                                Ok(r) => {
                                    shared.push_event(Event::MusicPlay {
                                        track: r.track,
                                        url: r.url,
                                        tracks: r.tracks,
                                        switched_source_id: String::new(),
                                        play_mode: String::new(),
                                        playlist_name: String::new(),
                                    });
                                }
                                Err(e) => {
                                    shared.push_event(Event::error("book", &e));
                                    shared.push_event(Event::Notice {
                                        level: "warn".into(),
                                        msg: format!("绘本播放失败，{}", e),
                                    });
                                }
                            }
                        });
                    return true;
                }
            }
            let is_bye = crate::skills::is_goodbye_command(&text);
            if !text.trim().is_empty() {
                ctx.shared.push_event(Event::AsrFinal { text });
            }
            ctx.shared.push_event(Event::XiaozhiUplink { on: false });
            let mut a = ctx.audio.lock().unwrap();
            a.clear_barge_suspect();
            if is_bye {
                a.end_after_playback = true;
            }
            a.rec.clear();
            a.had_speech = false;
            a.set_state(&ctx.shared, State::Thinking);
        }
        ServerEvent::TtsStart => {
            // 打断后服务端可能还会把旧一轮的 tts.start 发过来；只有思考中/播报中才接受，
            // 否则会重新打开播放器，用户会觉得「明明打断了它又说起来」。
            let st = { ctx.audio.lock().unwrap().state };
            if !matches!(st, State::Thinking | State::Speaking) {
                ctx.shared.push_event(Event::Log {
                    level: "debug".into(),
                    msg: "忽略迟到的 tts.start（打断后的旧回复）".into(),
                });
                return true;
            }
            ctx.shared.clear_tts_opus();
            ctx.shared.playing.store(true, Ordering::SeqCst);
            let rate = ctx.shared.down_rate();
            ctx.shared.push_event(Event::SpeakStart {
                engine: "opus".into(),
                sample_rate: rate,
                text: String::new(),
                rate: 0.0,
            });
            let mut a = ctx.audio.lock().unwrap();
            a.server_ended_turn = false;
            a.set_state(&ctx.shared, State::Speaking);
        }
        ServerEvent::TtsSentence(text) => {
            let st = { ctx.audio.lock().unwrap().state };
            if !matches!(st, State::Thinking | State::Speaking) {
                return true;
            }
            if !text.is_empty() {
                if text.trim_start().starts_with("% ") {
                    ctx.shared.push_event(Event::Log {
                        level: "debug".into(),
                        msg: text,
                    });
                } else {
                    ctx.shared.push_event(Event::ReplyFinal { text });
                }
            }
        }
        ServerEvent::TtsSentenceEnd => {
            ctx.shared.push_event(Event::Log {
                level: "debug".into(),
                msg: "一句话播报结束".into(),
            });
        }
        ServerEvent::TtsStop => {
            let is_speaking = { ctx.audio.lock().unwrap().state == State::Speaking };
            if is_speaking {
                // 只发流结束信号：Java 端 XiaozhiAudio 把已收到的 Opus 全部播完后再回调 notifyPlayback(false) → SpeakEnd，
                // 避免服务端提前 TtsStop 把尾音 flush 截断；非 Speaking 时忽略迟到的 tts stop，以免误关新打断后的上行。
                ctx.shared.push_event(Event::XiaozhiUplink { on: false });
                ctx.shared.push_event(Event::SpeakStreamEnd);
            }
        }
        ServerEvent::Llm { text, emotion } => {
            if !text.is_empty() || !emotion.is_empty() {
                ctx.shared.push_event(Event::Log {
                    level: "info".into(),
                    msg: format!("小智情绪 {} {}", emotion, text),
                });
            }
        }
        ServerEvent::Alert { status, message } => {
            if status == "error" || !message.is_empty() {
                push_status(ctx, "error", &message);
                ctx.shared.push_event(Event::error("xiaozhi", message));
                // 服务端报错（如协议拒收）时立刻结束未完成的聆听/思考态，避免干等 10 秒回复超时
                reset_unfinished_state(ctx);
            }
        }
        ServerEvent::Mcp { session_id, payload } => {
            let shared = ctx.shared.clone();
            let audio = ctx.audio.clone();
            let vision = ctx.vision.clone();
            let tx = ctx.tx.clone();
            let _ = thread::Builder::new()
                .name("xz-mcp".into())
                .spawn(move || {
                    if let Some(reply) = mcp::handle_for_session(
                        &shared,
                        &audio,
                        &session_id,
                        &payload,
                        &vision,
                    ) {
                        let _ = tx.send(Cmd::McpReply(reply));
                    }
                });
        }
        ServerEvent::Goodbye => {
            ctx.shared.push_event(Event::XiaozhiUplink { on: false });
            ctx.shared.push_event(Event::Log {
                level: "info".into(),
                msg: "服务端结束会话".into(),
            });
            ctx.audio.lock().unwrap().on_server_session_end(&ctx.shared);
            return false;
        }
        ServerEvent::Hello { .. } | ServerEvent::Unknown(_) => {}
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn uuid_from_mac_is_uuid_shaped() {
        let u = uuid_from_mac("02:11:22:33:44:55");
        assert_eq!(u.len(), 36, "{}", u);
        assert_eq!(u.chars().filter(|c| *c == '-').count(), 4);
        assert!(u.chars().all(|c| c.is_ascii_hexdigit() || c == '-'));
        // 稳定：同样输入同样输出
        assert_eq!(u, uuid_from_mac("02:11:22:33:44:55"));
    }

    #[test]
    fn uuid_from_empty_mac_still_valid() {
        let u = uuid_from_mac("");
        assert_eq!(u.len(), 36, "{}", u);
    }

    #[test]
    fn disconnect_keeps_session_thread_alive() {
        let shared = Arc::new(Shared::new());
        let mut cfg = Config::default();
        cfg.xiaozhi.enabled = false;
        let audio = Arc::new(Mutex::new(AudioPath::new_for_test(
            cfg,
            std::env::temp_dir().join("xz-sess-test"),
        )));
        let sess = XzSession::spawn(shared.clone(), audio);
        sess.send(Cmd::Disconnect);
        std::thread::sleep(Duration::from_millis(80));
        // 若 Disconnect 错误地退出了 run()，rx 被 drop，这里 sends 与后续 Connect 会失败
        assert!(sess.tx.send(Cmd::Connect).is_ok());
        std::thread::sleep(Duration::from_millis(80));
    }
}

#[allow(dead_code)]
fn desc_state(s: State) -> &'static str {
    s.as_str()
}

#[allow(dead_code)]
fn drain(q: &Mutex<VecDeque<Vec<u8>>>) -> usize {
    q.lock().unwrap().len()
}
