//! 聆听/追问端点检测：双门限开口判定、动态底噪追踪与稳态噪声吸收。

use crate::dsp::vad::VadConfig;
use crate::engine::{
    AudioPath, Shared, LISTEN_FLOOR_WINDOW, LISTEN_RMS_WINDOW, NOISE_MARGIN_DB,
    POST_SPEECH_DROP_FROM_PEAK_DB, POST_SPEECH_STEADY_RANGE_DB, QUIET_WINDOW_FRAMES,
    SPEECH_REL_DROP_DB, STEADY_NOISE_MIN_FRAMES, STEADY_NOISE_RANGE_DB,
    VOICE_CONFIRM_MS, VOICE_DEBOUNCE_MS,
};
use crate::event::Event;
use crate::state::State;

impl AudioPath {
    /// 聆听/追问单帧语音与静音判定（双门限 + 滚动 p20 底噪 + 静默占比历史）。
    pub(crate) fn eval_listen_frame(&mut self, rms_db: f32, frame_ms: u32) -> (bool, f32) {
        self.track_listen_floor(rms_db);
        let noise_thr = self.listen_ambient_db + NOISE_MARGIN_DB;
        let rel_thr = if self.had_speech && self.listen_speech_ref_db > -80.0 {
            self.listen_speech_ref_db - SPEECH_REL_DROP_DB
        } else {
            -120.0
        };
        // 通话降噪会把追问窗口的 p20 压到数字静音，残余底噪也能越过相对门限。
        // 只复用 VAD 绝对下限，避免冷启动时再加一次噪声余量而漏掉轻声。
        let thr_db = if self.state == State::Followup {
            noise_thr.max(VadConfig::default().abs_floor_db)
        } else {
            noise_thr.max(rel_thr)
        };
        let voiced = self.ambient_ready && rms_db > thr_db;
        if voiced {
            self.voice_run_ms = self.voice_run_ms.saturating_add(frame_ms);
            self.utterance_voiced_ms = self.utterance_voiced_ms.saturating_add(frame_ms);
            if self.voice_run_ms >= VOICE_CONFIRM_MS {
                self.had_speech = true;
                // 清掉开口前累计的静音，避免较晚开口时被静默占比判据立即截断。
                self.ms_since_sustained_speech = 0;
            } else {
                self.ms_since_sustained_speech = self.ms_since_sustained_speech.saturating_add(frame_ms);
            }
            if self.voice_run_ms >= 80 && rms_db > self.listen_speech_peak_db {
                self.listen_speech_peak_db = rms_db;
            }
            if self.voice_run_ms >= VOICE_CONFIRM_MS {
                if self.listen_speech_ref_db <= -80.0 {
                    self.listen_speech_ref_db = rms_db;
                } else if rms_db > self.listen_speech_ref_db {
                    // 限幅上升（<= +4dB/帧），防止单次关门/拍桌把相对门限顶高
                    let capped = rms_db.min(self.listen_speech_ref_db + 4.0);
                    self.listen_speech_ref_db += 0.25 * (capped - self.listen_speech_ref_db);
                } else {
                    self.listen_speech_ref_db += 0.02 * (rms_db - self.listen_speech_ref_db);
                }
            }
            // 防抖：说完话后偶发 < 120ms 的噪声尖峰不重置静音收尾计时
            if self.voice_run_ms >= VOICE_DEBOUNCE_MS || !self.had_speech {
                self.voice_idle_ms = 0;
            } else {
                self.voice_idle_ms = self.voice_idle_ms.saturating_add(frame_ms);
            }
        } else {
            self.voice_run_ms = 0;
            self.voice_idle_ms = self.voice_idle_ms.saturating_add(frame_ms);
            self.ms_since_sustained_speech = self.ms_since_sustained_speech.saturating_add(frame_ms);
        }
        if self.listen_voiced_hist.len() >= QUIET_WINDOW_FRAMES {
            self.listen_voiced_hist.pop_front();
        }
        self.listen_voiced_hist.push_back(voiced);
        (voiced, thr_db)
    }

    /// 用滚动 2s 窗口的第 20 百分位（p20）追踪真实底噪：
    /// 变安静时快速向下跟随；变吵时仅当 p20 仍比本轮人声低 >= 10dB 才缓慢上调，
    /// 避免连续长句把自己吞掉，同时能在嘈杂房间里自动抬高门限摆脱 60s 卡死。
    pub(crate) fn track_listen_floor(&mut self, rms_db: f32) {
        if self.listen_floor_win.len() >= LISTEN_FLOOR_WINDOW {
            self.listen_floor_win.pop_front();
        }
        self.listen_floor_win.push_back(rms_db);
        if self.listen_floor_win.len() < 40 || self.listen_floor_win.len() % 10 != 0 {
            return;
        }
        let mut sorted: Vec<f32> = self.listen_floor_win.iter().copied().collect();
        sorted.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
        let idx = sorted.len() / 5; // 20th percentile
        let p20 = sorted[idx];
        if !self.ambient_ready {
            self.listen_ambient_db = p20;
            self.ambient_db = p20;
            self.ambient_ready = true;
            return;
        }
        if p20 < self.listen_ambient_db {
            self.listen_ambient_db += 0.25 * (p20 - self.listen_ambient_db);
            self.ambient_db = self.listen_ambient_db;
        } else if self.had_speech
            && self.listen_speech_ref_db > -80.0
            && self.listen_speech_ref_db - p20 >= 10.0
        {
            self.listen_ambient_db += 0.18 * (p20 - self.listen_ambient_db);
            self.ambient_db = self.listen_ambient_db;
        }
    }

    pub(crate) fn listen_quiet_ratio(&self) -> f32 {
        if self.listen_voiced_hist.is_empty() {
            return 0.0;
        }
        let quiet = self.listen_voiced_hist.iter().filter(|&&v| !v).count();
        quiet as f32 / self.listen_voiced_hist.len() as f32
    }

    /// 聆听/追问时识别「稳态抬高的环境噪声」并重新标定底噪。
    ///
    /// AudioRecord 从 MIC 切到 VOICE_COMMUNICATION、HAL AGC 抬升或房间噪声变响时，
    /// 环境电平可能整体高出旧 listen_ambient_db 6dB 以上；这种信号几乎没有语音的
    /// 音节起伏（1s 窗口内波动 < 4.5dB）。若照旧按人声处理，voice_idle_ms 永远归零，
    /// 只能等 MAX_UTTERANCE_MS(60s) 强制收尾，把一整段噪声送给云端。
    /// 返回 true 表示本帧已判为噪声，调用方应跳过本帧的录音/开口判定。
    pub(crate) fn absorb_steady_noise(&mut self, rms_db: f32, shared: &Shared) -> bool {
        if self.listen_rms.len() >= LISTEN_RMS_WINDOW {
            self.listen_rms.pop_front();
        }
        self.listen_rms.push_back(rms_db);
        if self.listen_rms.len() < STEADY_NOISE_MIN_FRAMES {
            return false;
        }
        let mut min = f32::INFINITY;
        let mut max = f32::NEG_INFINITY;
        let mut sum = 0.0f32;
        for &v in &self.listen_rms {
            if v < min {
                min = v;
            }
            if v > max {
                max = v;
            }
            sum += v;
        }
        let mean = sum / self.listen_rms.len() as f32;
        if min <= self.listen_ambient_db + 6.0 {
            return false;
        }
        let range = max - min;
        // 情况 1：整段窗口波动极小（< 4.5dB）且从开口到现在从未出现明显高出当前噪声底的人声峰值
        // （含「尚未开口」及「刚切源就被稳态噪声误触发 had_speech」）→ 判定为纯稳态环境噪声，
        // 重标定底噪并丢弃这段噪声。
        let no_real_speech_peak = !self.had_speech
            || (self.listen_speech_peak_db - mean < 6.0);
        if range < STEADY_NOISE_RANGE_DB && no_real_speech_peak {
            self.listen_ambient_db = mean;
            self.ambient_db = mean;
            self.ambient_ready = true;
            self.ambient_loud_ms = 0;
            self.voice_run_ms = 0;
            self.voice_idle_ms = 0;
            self.had_speech = false;
            self.listen_speech_peak_db = -90.0;
            self.rec.clear();
            self.utterance_voiced_ms = 0;
            self.utterance_preroll_ms = 0;
            self.listen_rms.clear();
            shared.push_event(Event::Log {
                level: "debug".into(),
                msg: format!("聆听中检测到稳态环境噪声（{:.1} dBFS），已重新标定底噪", mean),
            });
            return true;
        }
        // 情况 2：已确认说过话后，观察窗口明显低于本轮人声峰值（>= 10dB）且波动平缓（< 8dB），
        // 说明用户已经说完，只是底噪被 AGC 或切音源抬高了。此时只重标定底噪并保留录音，
        // 绝不清空 self.rec / self.had_speech，让静音计时正常收尾上传。
        if self.had_speech
            && range < POST_SPEECH_STEADY_RANGE_DB
            && self.listen_speech_peak_db - max >= POST_SPEECH_DROP_FROM_PEAK_DB
        {
            let window_ms = (self.listen_rms.len() as u32) * 20;
            self.listen_ambient_db = mean;
            self.ambient_db = mean;
            self.ambient_ready = true;
            self.ambient_loud_ms = 0;
            self.voice_run_ms = 0;
            self.voice_idle_ms = self.voice_idle_ms.max(window_ms);
            self.listen_rms.clear();
            shared.push_event(Event::Log {
                level: "debug".into(),
                msg: format!(
                    "说完后检测到抬高底噪（{:.1} dBFS，较人声峰值 {:.1} dBFS 低），已重标定底噪并保留录音收尾",
                    mean, self.listen_speech_peak_db
                ),
            });
        }
        false
    }

    pub(crate) fn track_ambient(&mut self, rms_db: f32, alpha: f32) {
        if !self.ambient_ready {
            self.ambient_db = rms_db;
            self.ambient_ready = true;
        } else {
            self.ambient_db += alpha * (rms_db - self.ambient_db);
        }
    }

    /// 睡眠/待机用：环境变安静时快速跟随；变吵时先观察 1.5s（短于此的唤醒词/偶发声
    /// 不抬高底噪），确认是持续环境噪声后才快速跟随。这样冷启动时开机环境很安静、
    /// 随后房间变吵（风扇/电视）也不会让底噪长期停在旧值，导致聆听把噪声误判成人声。
    pub(crate) fn track_ambient_quiet(&mut self, rms_db: f32, alpha_down: f32) {
        if !self.ambient_ready {
            self.ambient_db = rms_db;
            self.ambient_ready = true;
            self.ambient_loud_ms = 0;
        } else if rms_db <= self.ambient_db {
            self.ambient_db += alpha_down * (rms_db - self.ambient_db);
            self.ambient_loud_ms = 0;
        } else {
            self.ambient_loud_ms = self.ambient_loud_ms.saturating_add(20);
            if self.ambient_loud_ms >= 1_500 {
                self.ambient_db += 0.12 * (rms_db - self.ambient_db);
            }
        }
    }

}
