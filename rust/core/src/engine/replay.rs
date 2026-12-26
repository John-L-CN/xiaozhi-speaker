//! 使用随应用发布的 16 kHz 单声道 PCM16LE 应答音。仅在测试进程中回放，不接触麦克风。
use super::*;

fn ack_frames() -> Vec<[f32; FRAME]> {
    let bytes = include_bytes!("../../../../android/app/src/main/assets/audio/wake_ack.pcm");
    assert_eq!(bytes.len() % 2, 0);
    bytes.chunks(FRAME * 2).map(|chunk| {
        let mut frame = [0.0; FRAME];
        for (sample, pair) in frame.iter_mut().zip(chunk.chunks_exact(2)) {
            *sample = i16::from_le_bytes([pair[0], pair[1]]) as f32 / 32768.0;
        }
        frame
    }).collect()
}

fn fixture() -> (AudioPath, Shared, Sender<Job>, Receiver<Job>) {
    let mut cfg = Config::default();
    cfg.wake.enabled = true;
    cfg.dialog.continuous = true;
    let mut audio = AudioPath::new_for_test(cfg, std::env::temp_dir().join("unused-replay-templates"));
    let shared = Shared::new();
    let (tx, rx) = channel();
    for i in 0..30 {
        audio.on_frame(&[0.0005; FRAME], i * 20, &shared, &tx);
    }
    (audio, shared, tx, rx)
}

#[test]
fn bundled_ack_cannot_record_itself_or_barge_in_during_wake() {
    let (mut audio, shared, tx, rx) = fixture();
    audio.external_wake(&shared, "糖包糖包", 1.0);
    let frames = ack_frames();
    assert_eq!(frames.len(), 20);
    for (i, frame) in frames.iter().enumerate() {
        audio.on_frame(frame, 600 + i as u64 * 20, &shared, &tx);
        assert_eq!(audio.state, State::Waked);
    }
    assert!(audio.rec.is_empty() && rx.try_recv().is_err());
    while let Some(event) = shared.poll_event() {
        assert!(!matches!(event, Event::BargeIn { .. } | Event::Utterance { .. }));
    }
}

#[test]
fn replay_short_speech_retains_samples_and_submits_once() {
    // 同一片段作为正对照：已进入聆听时，应完整保留语音并在尾静音后提交。
    let frames = ack_frames();
    for delay_ms in [0, 1000, 3000, 5000] {
        let (mut audio, shared, tx, rx) = fixture();
        let mut now = 600;
        audio.begin_listen(&shared, now);
        for _ in 0..delay_ms / 20 {
            audio.on_frame(&[0.0005; FRAME], now, &shared, &tx);
            now += 20;
        }
        for frame in &frames {
            audio.on_frame(frame, now, &shared, &tx);
            now += 20;
        }
        let end = now;
        assert!(rx.try_recv().is_err());
        while now - end < 2400 && audio.state == State::Listening {
            audio.on_frame(&[0.0005; FRAME], now, &shared, &tx);
            now += 20;
        }
        let Job::Utterance(pcm, false, id) = rx.try_recv().expect("missing endpoint") else {
            panic!("unexpected job");
        };
        assert!(shared.is_turn(id));
        let start = delay_ms * SR as usize / 1000;
        assert!(pcm.get(start..start + frames.len() * FRAME) == Some(frames.as_flattened()),
                "speech truncated at delay {delay_ms}");
        assert!(now - end <= 2400);
        for i in 1..=30 {
            audio.on_frame(&[0.0005; FRAME], now + i * 20, &shared, &tx);
        }
        assert!(rx.try_recv().is_err());
        eprintln!("delay_ms={delay_ms} endpoint_after_ms={}", now - end);
    }
}

#[test]
fn replay_followup_distinguishes_short_echo_from_speech() {
    let frames = ack_frames();
    for speech in [false, true] {
        for delay in [0, 1000, 3000, 5000] {
            let (mut audio, shared, tx, rx) = fixture();
            audio.ambient_ready = true;
            audio.ambient_db = -66.0;
            audio.state = State::Speaking;
            audio.on_playback_end(&shared);
            let start = audio.followup_guard_until_ms - FOLLOWUP_GUARD_MS;
            let onset = audio.followup_guard_until_ms + delay;
            let mut now = start;
            let mut entered = false;
            // 模拟 120 ms 外放尾音，其中 40 ms 落在保护期外。负对照覆盖四种回声增益。
            let echo_gain = if speech { 0.25 } else {
                match delay { 0 => 0.0, 1000 => 0.1, 3000 => 0.25, _ => 0.5 }
            };
            let deadline = (audio.followup_deadline + 20).max(onset + 3000);
            while now <= deadline {
                let mut input = [0.0005; FRAME];
                if now - start < 120 {
                    let echo = &frames[5 + ((now - start) / 20) as usize];
                    for (v, sample) in input.iter_mut().zip(echo) {
                        *v += sample * echo_gain;
                    }
                }
                if speech && now >= onset {
                    if let Some(frame) = frames.get(((now - onset) / 20) as usize) {
                        for (v, sample) in input.iter_mut().zip(frame) {
                            *v += sample * 0.5;
                        }
                    }
                }
                audio.on_frame(&input, now, &shared, &tx);
                entered |= audio.state == State::Listening;
                if matches!(audio.state, State::Thinking | State::Sleep) { break; }
                now += 20;
            }
            assert_eq!(entered, speech, "delay={delay}");
            if speech {
                assert!(matches!(rx.try_recv(), Ok(Job::Utterance(_, true, _))));
            } else {
                assert_eq!(audio.state, State::Sleep);
            }
            assert!(rx.try_recv().is_err());
        }
    }
}
