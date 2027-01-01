use super::*;

use serde_json::json;

impl AudioPath {
    pub(crate) fn on_playback_start(&mut self) {
        self.playback_started_ms = now_ms();
        // 用播报前的环境噪声底判断这台设备有没有可用的硬件 AEC
        self.gate.begin(now_ms(), self.vad.noise_db());
    }

    pub(super) fn on_playback_end(&mut self, shared: &Shared) {
        self.gate.end();
        let stop_now = self.server_ended_turn || self.end_after_playback;
        self.server_ended_turn = false;
        self.end_after_playback = false;
        if self.state != State::Speaking {
            return;
        }
        let play_ms = now_ms().saturating_sub(self.playback_started_ms);
        if play_ms > 0 {
            shared.set_stage_metrics(json!({ "tts_play_ms": play_ms }));
        }
        shared.playing.store(false, Ordering::SeqCst);
        shared.push_event(Event::SpeakEnd {
            interrupted: false,
            turn_id: self.turn_id,
        });
        shared.invalidate_turn(self.turn_id);
        let continuous =
            !stop_now && self.cfg.dialog.continuous && self.session.turns < self.cfg.dialog.max_turns.max(1);
        if continuous {
            let now = now_ms();
            self.vad.clear_speech();
            self.followup_guard_until_ms = now + FOLLOWUP_GUARD_MS;
            self.listen_reanchor_frames = 0;
            self.followup_deadline = now + FOLLOWUP_GUARD_MS + self.cfg.dialog.followup_ms as u64;
            self.followup_recording_started = false;
            self.rec.clear();
            self.had_speech = false;
            self.set_state(shared, State::Followup);
        } else {
            self.rec.clear();
            self.had_speech = false;
            self.vad.clear_speech();
            self.set_state(shared, State::Sleep);
        }
    }
}

impl Brain {
    pub(super) fn speak_system(&self, cfg: &Config, text: &str) {
        self.shared.push_event(Event::SpeakStart {
            engine: "system".into(),
            sample_rate: 0,
            text: text.to_string(),
            rate: cfg.tts.rate,
            turn_id: self.shared.active_turn(),
        });
        {
            let mut a = self.audio.lock().unwrap();
            a.set_state_state_only(State::Speaking);
            a.on_playback_start();
        }
        self.shared.playing.store(true, Ordering::SeqCst);
        self.shared.push_event(Event::State {
            state: State::Speaking.as_str().to_string(),
            since_ms: now_ms(),
        });
    }

    /// 播报（整段）：豆包 TTS / 云端 TTS 直接推 PCM 并标记 EOS；失败或系统引擎走 Android 系统 TTS。
    pub(super) fn speak(&self, cfg: &Config, text: &str) {
        self.speak_for_turn(cfg, text, 0);
    }

    pub(super) fn speak_for_turn(&self, cfg: &Config, text: &str, turn_id: u64) {
        let cancelled = || turn_id != 0 && (!self.shared.is_turn(turn_id) || self.shared.interrupted());
        if cancelled() {
            return;
        }
        let mut cloud_ok = false;
        let synth_res = if cfg.tts.engine == "doubao" {
            Some(doubao_tts::synthesize(
                &self.files_dir,
                &cfg.tts.doubao_voice,
                cfg.tts.doubao_speed,
                text,
                Some(&self.shared.interrupt),
            ))
        } else if cfg.tts.engine == "cloud" && !cfg.tts.endpoint.is_empty() {
            Some(tts::synthesize(
                &tts::TtsConfig {
                    endpoint: cfg.tts.endpoint.clone(),
                    api_key: cfg.tts.api_key.clone(),
                    model: cfg.tts.model.clone(),
                    voice: cfg.tts.voice.clone(),
                    speed: cfg.tts.speed,
                    timeout_ms: 60_000,
                },
                text,
            ))
        } else {
            None
        };

        // 查询或合成期间用户可能开始了新一轮，旧预报不能抢占新音频或回退朗读。
        if cancelled() {
            return;
        }
        if let Some(res) = synth_res {
            match res {
                Ok(out) if !out.pcm.is_empty() => {
                    self.shared.tts_begin_stream(out.sample_rate);
                    self.shared.tts_push(&out.pcm, out.sample_rate);
                    self.shared.tts_finish_stream();
                    cloud_ok = true;
                    self.shared.push_event(Event::SpeakStart {
                        engine: "cloud".into(),
                        sample_rate: out.sample_rate,
                        text: String::new(),
                        rate: 0.0,
                        turn_id: self.shared.active_turn(),
                    });
                    self.shared.push_event(Event::SpeakStreamEnd);
                }
                Ok(_) => {
                    self.shared.push_event(Event::error("tts", "语音合成返回空音频，改用系统语音"));
                }
                Err(e) => {
                    self.shared.push_event(Event::Notice {
                        level: "warn".into(),
                        msg: format!("{}，改用系统语音", e),
                    });
                    self.shared.push_event(Event::error("tts", format!("语音合成失败（{}），改用系统语音", e)));
                }
            }
        }
        if !cloud_ok {
            self.speak_system(cfg, text);
            return;
        }
        {
            let mut a = self.audio.lock().unwrap();
            a.set_state_state_only(State::Speaking);
            a.on_playback_start();
        }
        self.shared.playing.store(true, Ordering::SeqCst);
        self.shared.push_event(Event::State {
            state: State::Speaking.as_str().to_string(),
            since_ms: now_ms(),
        });
    }
}

impl Engine {
    pub fn tts_pcm_available(&self) -> usize {
        self.shared.tts_available()
    }

    pub fn tts_pcm_read(&self, out: &mut [u8]) -> isize {
        self.shared.tts_read(out)
    }

    /// Java 取走端侧识别的录音（i16）。返回实际采样数。
    pub fn take_utterance(&mut self, dst: &mut [i16]) -> usize {
        let a = self.audio.lock().unwrap();
        match &a.pending_utterance {
            Some((_, pcm)) => {
                let n = pcm.len().min(dst.len());
                for i in 0..n {
                    let v = (pcm[i] * 32767.0).clamp(-32768.0, 32767.0) as i32;
                    dst[i] = v as i16;
                }
                n
            }
            None => 0,
        }
    }

    pub fn tts_pcm_clear(&self) {
        self.shared.tts_clear();
    }

    /// Java 通知播放开始/结束。结束即视为一轮播报完成。
    pub fn notify_playback(&mut self, playing: bool) {
        if playing {
            self.shared.playing.store(true, Ordering::SeqCst);
            self.audio.lock().unwrap().on_playback_start();
        } else {
            self.shared.playing.store(false, Ordering::SeqCst);
            let shared = self.shared.clone();
            let mut a = self.audio.lock().unwrap();
            a.on_playback_end(&shared);
        }
    }
}
