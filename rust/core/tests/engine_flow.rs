//! 端到端（无设备）流水线测试：录制模板 → 唤醒 → 录音 → 收尾 → 交给识别。
//!
//! 用合成语音（三段不同频率的音节 + 包络）代替真人录音，验证：
//! 1. 噪声不误唤醒；2. 命中唤醒词后进入 listening；3. 说完话能正确收尾；
//! 4. 未配置云端服务时给出明确错误而不是卡死。

use std::path::PathBuf;
use std::thread::sleep;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use xiaozhi_core::config::Config;
use xiaozhi_core::engine::Engine;
use xiaozhi_core::event::Event;

const SR: u32 = 16000;

/// 合成一个「词」：三段音节的频率与时长不同，模拟声调变化。
fn synth_word(seed: u64) -> Vec<i16> {
    let freqs = [300.0 + (seed % 5) as f32 * 40.0, 640.0, 950.0];
    let durs = [180usize, 200, 220];
    let mut out: Vec<i16> = Vec::new();
    for (f, d) in freqs.iter().zip(durs.iter()) {
        let n = SR as usize * d / 1000;
        for i in 0..n {
            let t = i as f32 / SR as f32;
            // 5ms 淡入淡出，避免爆音影响倒谱
            let env = {
                let a = (i as f32 / (SR as f32 * 0.005)).min(1.0);
                let b = ((n - i) as f32 / (SR as f32 * 0.005)).min(1.0);
                a.min(b)
            };
            let v = (2.0 * std::f32::consts::PI * f * t).sin() * 0.28 * env;
            out.push((v * 32767.0) as i16);
        }
    }
    out
}

fn silence(ms: usize) -> Vec<i16> {
    vec![0i16; SR as usize * ms / 1000]
}

fn noise(ms: usize, amp: f32, seed: u32) -> Vec<i16> {
    let mut s = seed | 1;
    let n = SR as usize * ms / 1000;
    (0..n)
        .map(|_| {
            s ^= s << 13;
            s ^= s >> 17;
            s ^= s << 5;
            let r = (s as f32 / u32::MAX as f32) * 2.0 - 1.0;
            (r * amp * 32767.0) as i16
        })
        .collect()
}

fn push(engine: &mut Engine, pcm: &[i16]) {
    for chunk in pcm.chunks(320) {
        engine.push_pcm(chunk);
    }
}

fn drain(engine: &mut Engine) -> Vec<Event> {
    let mut out = Vec::new();
    while let Some(e) = engine.poll_event() {
        out.push(e);
    }
    out
}

fn tmp_dir() -> PathBuf {
    let n = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
    let p = std::env::temp_dir().join(format!("xiaozhi-test-{}", n));
    std::fs::create_dir_all(&p).unwrap();
    p
}

#[test]
fn enroll_wake_and_finish_utterance() {
    let dir = tmp_dir();
    let mut cfg = Config::default();
    cfg.wake.enabled = true;
    cfg.wake.sensitivity = 0.5;
    cfg.asr.endpoint = String::new(); // 故意不配置，验证错误路径
    cfg.xiaozhi.enabled = false;       // 关掉小智，走本地 ASR 分支才能验证「未配置」提示
    let mut engine = Engine::new(cfg, dir.clone());
    assert!(engine.start());

    // 1) 录制模板（模拟设置页的 3 次录制里的第 1 次）
    let word = synth_word(7);
    let r = engine.request(r#"{"cmd":"enroll_start","name":"小智小智"}"#);
    assert!(r.contains("\"ok\":true"), "enroll_start: {}", r);
    push(&mut engine, &word);
    let r = engine.request(r#"{"cmd":"enroll_stop"}"#);
    assert!(r.contains("\"saved\":true"), "enroll_stop: {}", r);
    let r = engine.request(r#"{"cmd":"templates"}"#);
    assert!(r.contains("小智小智"), "templates: {}", r);
    sleep(Duration::from_millis(50));
    drain(&mut engine);

    // 2) 噪声不该唤醒
    push(&mut engine, &noise(1500, 0.06, 12345));
    sleep(Duration::from_millis(50));
    let ev = drain(&mut engine);
    assert!(
        !ev.iter().any(|e| matches!(e, Event::Wake { .. })),
        "白噪不应触发唤醒: {:?}",
        ev.iter().map(|e| e.to_json()).collect::<Vec<_>>()
    );

    // 3) 说唤醒词 → 应该命中并先进入 waked（「我在」播完后再进入 listening）
    push(&mut engine, &word);
    sleep(Duration::from_millis(50));
    let ev = drain(&mut engine);
    assert!(
        ev.iter().any(|e| matches!(e, Event::Wake { .. })),
        "合成唤醒词应命中: {:?}",
        ev.iter().map(|e| e.to_json()).collect::<Vec<_>>()
    );
    assert!(
        ev.iter().any(|e| matches!(e, Event::State { state, .. } if state == "waked")),
        "唤醒后应先进入 waked 播报「我在」"
    );
    assert!(
        !ev.iter().any(|e| matches!(e, Event::State { state, .. } if state == "listening")),
        "未收到 wake_ack_done 前不应提前进入 listening"
    );
    let r = engine.request(r#"{"cmd":"wake_ack_done"}"#);
    assert!(r.contains("\"state\":\"listening\""), "wake_ack_done: {}", r);
    sleep(Duration::from_millis(50));
    let ev = drain(&mut engine);
    assert!(
        ev.iter().any(|e| matches!(e, Event::State { state, .. } if state == "listening")),
        "「我在」播完后应进入 listening"
    );

    // 4) 说一句话再静音 → 应进入 thinking 并因未配置 ASR 报错
    push(&mut engine, &synth_word(3));
    push(&mut engine, &silence(1800));
    sleep(Duration::from_millis(300));
    let ev = drain(&mut engine);
    let texts: Vec<String> = ev.iter().map(|e| e.to_json()).collect();
    assert!(
        ev.iter().any(|e| matches!(e, Event::State { state, .. } if state == "thinking")),
        "说完话应进入 thinking: {:?}",
        texts
    );
    assert!(
        ev.iter().any(|e| matches!(e, Event::Error { code, .. } if code == "config")),
        "未配置 ASR 应报 config 错误: {:?}",
        texts
    );

    // 5) diag 可用
    let d = engine.request(r#"{"cmd":"diag"}"#);
    assert!(d.contains("\"ok\":true") && d.contains("version"), "diag: {}", d);

    let _ = std::fs::remove_dir_all(dir);
}

#[test]
fn wake_disabled_never_wakes() {
    let dir = tmp_dir();
    let mut cfg = Config::default();
    cfg.wake.enabled = false;
    let mut engine = Engine::new(cfg, dir.clone());
    engine.start();
    push(&mut engine, &synth_word(7));
    sleep(Duration::from_millis(80));
    let ev = drain(&mut engine);
    assert!(!ev.iter().any(|e| matches!(e, Event::Wake { .. })));
    let _ = std::fs::remove_dir_all(dir);
}

#[test]
fn config_patch_reaches_engine() {
    let dir = tmp_dir();
    let mut engine = Engine::new(Config::default(), dir.clone());
    engine.start();
    let r = engine.request(r#"{"cmd":"set_config","json":{"dialog":{"bargeIn":"any"}}}"#);
    assert!(r.contains("\"ok\":true"), "set_config: {}", r);
    // request("set_config") 内部应已应用补丁
    assert_eq!(engine.cfg.dialog.barge_in, "any");
    // 直接 set_config 也要生效（Java 走的是这条路径）
    let mut c = engine.cfg.clone();
    c.apply_json(r#"{"dialog":{"bargeIn":"off"}}"#);
    engine.set_config(c);
    assert_eq!(engine.cfg.dialog.barge_in, "off");
    let _ = std::fs::remove_dir_all(dir);
}

/// 录制唤醒词的自动三段取样：说三遍 → sampling, sampling, ok。
#[test]
fn enroll_three_takes_auto_finishes() {
    let dir = tmp_dir();
    let mut engine = Engine::new(Config::default(), dir.clone());
    engine.start();
    let word = synth_word(11);
    assert!(engine.request(r#"{"cmd":"enroll_start","name":"你好小智"}"#).contains("\"ok\":true"));

    let mut stages: Vec<String> = Vec::new();
    for _ in 0..3 {
        push(&mut engine, &word);
        push(&mut engine, &silence(800));
        sleep(Duration::from_millis(30));
        for e in drain(&mut engine) {
            if let Event::Enroll { stage, .. } = e {
                if stage != "start" {
                    stages.push(stage);
                }
            }
        }
    }
    assert_eq!(stages, vec!["sampling".to_string(), "sampling".to_string(), "ok".to_string()], "实际: {:?}", stages);

    // 三遍都要落成模板，且同名
    let t = engine.request(r#"{"cmd":"templates"}"#);
    assert!(t.contains("你好小智"), "templates: {}", t);
    assert!(t.contains("\"ready\":true"));

    // enroll_stop 在完成后不应再报 fail
    let r = engine.request(r#"{"cmd":"enroll_stop"}"#);
    assert!(r.contains("\"saved\":true"), "enroll_stop: {}", r);
    let _ = std::fs::remove_dir_all(dir);
}
