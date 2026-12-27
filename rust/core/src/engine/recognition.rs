use super::*;

impl Brain {
    pub(super) fn utterance(&self, pcm: Vec<f32>, followup: bool, turn_id: u64) {
        if !self.shared.is_turn(turn_id) {
            return;
        }
        let cfg = self.cfg();
        self.shared.interrupt.store(false, Ordering::SeqCst);

        let doubao = cfg.asr.provider.eq_ignore_ascii_case("doubao");
        if !doubao && cfg.asr.endpoint.is_empty() {
            self.shared.push_event(Event::error(
                "config",
                "未配置语音识别服务，请到「语音服务」里填写 ASR 地址",
            ));
            self.to_sleep();
            return;
        }

        let asr_started = Instant::now();
        let pcm16 = resample::to_i16(&pcm);
        let result = if doubao {
            let cs = self.shared.clone();
            let cancelled = || !cs.is_turn(turn_id) || cs.interrupt.load(Ordering::SeqCst);
            crate::net::doubao::transcribe_turn_with_budget(
                &self.files_dir,
                &pcm16,
                followup,
                ASR_BUDGET_MS,
                &cancelled,
            )
        } else {
            asr::transcribe(
                &asr::AsrConfig {
                    endpoint: cfg.asr.endpoint.clone(),
                    api_key: cfg.asr.api_key.clone(),
                    model: cfg.asr.model.clone(),
                    language: cfg.asr.language.clone(),
                    timeout_ms: ASR_BUDGET_MS,
                },
                &pcm16,
                SR,
            )
        };
        self.shared.set_stage_metrics(json!({
            "asr_ms": asr_started.elapsed().as_millis() as u64,
        }));
        if !self.shared.is_turn(turn_id) {
            return;
        }
        let text = match result {
            Ok(t) => t.trim().to_string(),
            Err(e) => {
                if !self.shared.is_turn(turn_id) {
                    return;
                }
                self.shared.push_event(Event::error("asr", e));
                self.to_sleep();
                return;
            }
        };
        // 豆包输入法的「智能文字整理 / 智能纠错」：ASR 定稿后的二次处理。
        // 失败不影响识别结果，沿用原始文本继续对话。
        let organize_started = Instant::now();
        let text = if doubao && cfg.asr.doubao_organize && !text.is_empty() {
            match crate::net::doubao::organize_text(&self.files_dir, &text) {
                Ok(t2) if !t2.trim().is_empty() => t2,
                Ok(_) => text,
                Err(e) => {
                    self.shared.push_event(Event::Log {
                        level: "warn".into(),
                        msg: format!("豆包智能整理失败，沿用原始识别：{}", e),
                    });
                    text
                }
            }
        } else {
            text
        };
        if doubao && cfg.asr.doubao_organize {
            self.shared.set_stage_metrics(json!({
                "organize_ms": organize_started.elapsed().as_millis() as u64,
            }));
        }
        if !self.shared.is_turn(turn_id) {
            return;
        }

        if text.is_empty() {
            if followup && doubao {
                let mut a = self.audio.lock().unwrap();
                if a.state == State::Thinking && self.shared.is_turn(turn_id) {
                    a.set_state(&self.shared, State::Sleep);
                }
                return;
            }
            self.shared.push_event(Event::error("asr", "没听清，请再说一次"));
            self.to_sleep();
            return;
        }
        self.handle_text(text, turn_id);
    }
}
