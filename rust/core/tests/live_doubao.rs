//! 真连豆包输入法 ASR 的链路测试（需要外网，默认 `cargo test -- --ignored` 才跑）。
//!
//! 用法：
//!   DOUBAO_LIVE_WAV=/path/to/16k-mono-pcm16.wav \
//!     cargo test -p xiaozhi_core --test live_doubao -- --ignored --nocapture
//!
//! 验证：匿名设备注册 / token → WebSocket(proto v2) → StartTask → StartSession
//! → `format=pcm` 的 20 ms 音频帧 → FinishSession → SessionFinished → 文本。

use xiaozhi_core::net::{doubao, wav};

#[test]
#[ignore]
fn live_doubao_transcribe() {
    let path = std::env::var("DOUBAO_LIVE_WAV").expect("set DOUBAO_LIVE_WAV to a 16k mono PCM16 wav");
    let bytes = std::fs::read(&path).expect("read wav");
    let (rate, pcm) = wav::decode_wav_pcm16(&bytes).expect("decode wav");
    assert_eq!(rate, 16_000, "wav must be 16 kHz");

    let dir = std::env::temp_dir().join(format!("doubao-live-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let started = std::time::Instant::now();
    let text = doubao::transcribe(&dir, &pcm).expect("doubao transcribe");
    println!(
        "doubao text = {} ({} ms, pcm {} samples)",
        text,
        started.elapsed().as_millis(),
        pcm.len()
    );
    assert!(!text.trim().is_empty());

    // 二次整理（智能纠错）：带口头语/语病的文本应被改写
    let organized = doubao::organize_text(&dir, "嗯那个就是明天早上八点开会议别忘了带那个图纸")
        .expect("doubao organize_text");
    println!("doubao organized = {}", organized);
    assert!(organized.contains("图纸"), "整理结果异常: {}", organized);
    assert!(!organized.contains("嗯那个就是"), "二次整理未生效: {}", organized);

    let _ = std::fs::remove_dir_all(&dir);
}
