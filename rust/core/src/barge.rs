//! 播报期间的人声打断仲裁与回声疑似降级。

use std::sync::atomic::Ordering;

use crate::engine::{AudioPath, Shared, HOP, SR};
use crate::event::Event;
use crate::state::BargeMode;

impl AudioPath {
    /// 播报期间的人声打断仲裁；返回 true 表示已触发打断。
    pub(crate) fn handle_barge_in(&mut self, frame: &[f32], vf: &crate::dsp::vad::VadFrame, now: u64, shared: &Shared) -> bool {
        let configured = BargeMode::parse(&self.cfg.dialog.barge_in);
        if configured == BargeMode::Off {
            return false;
        }
        // 已因无 AEC 降级：按唤醒词模式继续走（KWS 可用时由 Java 的 wake_hit 触发，
        // 不可用时走下面的 MFCC/DTW 关键词路径），而不是直接放弃打断。
        let mode = if self.force_keyword_barge && configured == BargeMode::Any {
            BargeMode::Keyword
        } else {
            configured
        };
        // 回声门始终在跑：既是判据，也用于标定回声基线
        let gate_hit = self.gate.feed_with_aec(vf.rms_db, now, self.aec_path);

        match mode {
            BargeMode::Any => {
                // 没有硬件 AEC 的设备：外放回声和真人说话在能量上无法可靠区分。
                // 这里自动降级成「唤醒词打断」，宁可少打断，也不要反复被自己打断。
                if !self.force_keyword_barge
                    && self.cfg.dialog.barge_auto_fallback
                    && self.gate.echo_is_strong()
                    && !self.aec_path
                {
                    self.force_keyword_barge = true;
                    let msg = format!(
                        "检测到强回声（比环境底高 {:.0}dB）且当前采集链路未启用 AEC，实时打断已自动降级为唤醒词打断",
                        self.gate.baseline_db() - self.vad.noise_db()
                    );
                    shared.push_event(Event::Log { level: "warn".into(), msg: msg.clone() });
                    shared.push_event(Event::Notice { level: "warn".into(), msg });
                    return false;
                }
                if gate_hit {
                    self.interrupt(shared, "any", 1.0, now);
                    return true;
                }
            }
            BargeMode::Keyword => {
                if self.kws_external {
                    // 唤醒词打断由 Java 的 KWS 判定（命令 wake_hit），这里只保留回声门标定
                    let _ = gate_hit;
                    return false;
                }
                // 关键词打断：既要命中唤醒词，又要明显高于回声基线，
                // 避免外放被自己的 TTS 触发（无 AEC 设备的关键防线）。
                let over_echo = vf.rms_db > self.gate.baseline_db() + 6.0;
                if over_echo {
                    for chunk in frame.chunks(HOP) {
                        if let Some(hit) = self.kws.push(chunk) {
                            self.interrupt(shared, "keyword", hit.score, now);
                            return true;
                        }
                    }
                }
                let _ = gate_hit;
            }
            BargeMode::Off => {}
        }
        false
    }

    pub(crate) fn interrupt(&mut self, shared: &Shared, mode: &str, score: f32, now: u64) {
        let baseline = self.gate.baseline_db();
        let thr = self.gate.threshold_db();
        shared.set_interrupt(true);
        shared.tts_clear();
        shared.playing.store(false, Ordering::SeqCst);
        self.gate.end();
        shared.push_event(Event::Log {
            level: "info".into(),
            msg: format!(
                "触发打断({})：level={:.1}dB baseline={:.1}dB thr={:.1}dB",
                mode, self.level_db, baseline, thr
            ),
        });
        // 先停止旧音轨，直接接续输入。关键词解码有延迟，保留较长的上下文。
        shared.push_event(Event::SpeakEnd {
            interrupted: true,
            turn_id: self.turn_id,
        });
        shared.push_event(Event::BargeIn { mode: mode.to_string(), score });
        self.pending_utterance = None;
        let mut prefix = std::mem::take(&mut self.preroll);
        if mode == "any" {
            let keep_ms = self.cfg.dialog.barge_min_ms.clamp(400, 1200) as usize + 180;
            let skip = prefix.len().saturating_sub(keep_ms * SR as usize / 1000);
            prefix.drain(..skip);
        }
        self.begin_listen(shared, now);
        self.rec.extend(prefix);
        self.utterance_preroll_ms = (self.rec.len() * 1000 / SR as usize) as u32;
        // 异步关键词解码返回时，短指令可能已经说完。让缓存也参与端点判定。
        self.had_speech = self.rec.len() >= SR as usize / 5;
        if mode == "any" {
            // 实时打断后 4.5s 内没有任何有效识别：大概率是外放回声误触发
            self.barge_suspect_until_ms = now + 4500;
        }
    }

    /// 收到有效识别结果：本次打断是真人说话，撤销「疑似回声」观察。
    pub(crate) fn clear_barge_suspect(&mut self) {
        self.barge_suspect_until_ms = 0;
        self.barge_last_utterance_ms = 0;
    }

    /// 实时打断后迟迟没有识别结果：累计误打断次数，连续两次就降级为唤醒词打断。
    pub(crate) fn check_barge_suspect(&mut self, shared: &Shared, now: u64) {
        if self.barge_suspect_until_ms == 0 || now <= self.barge_suspect_until_ms {
            return;
        }
        self.barge_suspect_until_ms = 0;
        let heard_ms = self.barge_last_utterance_ms;
        self.barge_last_utterance_ms = 0;
        // 用户只是打断让它闭嘴、并没有说话：这是正常用法，不算误触发。
        // 只有「录到一小段声音但没有识别出文字」才像外放回声。
        if heard_ms == 0 || heard_ms >= 600 {
            return;
        }
        if now.saturating_sub(self.last_false_barge_ms) > 60_000 {
            self.false_barge_count = 0;
        }
        self.false_barge_count = self.false_barge_count.saturating_add(1);
        self.last_false_barge_ms = now;
        shared.push_event(Event::Log {
            level: "warn".into(),
            msg: format!(
                "实时打断后 4.5s 内没有识别结果（第 {} 次），疑似外放回声自激",
                self.false_barge_count
            ),
        });
        if self.false_barge_count >= 2
            && !self.force_keyword_barge
            && self.cfg.dialog.barge_auto_fallback
            && !self.aec_path
        {
            self.force_keyword_barge = true;
            let msg = "连续两次打断后没有识别到人声，已自动把实时打断降级为唤醒词打断".to_string();
            shared.push_event(Event::Log { level: "warn".into(), msg: msg.clone() });
            shared.push_event(Event::Notice { level: "warn".into(), msg });
        }
    }

}
