//! 麦克风增益、流式重采样和 20 ms 分帧。
use super::{now_ms, AudioPath, Job, Shared, FRAME, SR};
use std::sync::mpsc::Sender;

// ───────────────────────── 重采样（带状态） ─────────────────────────

pub(super) struct Stream {
    pub(super) sr_in: u32,
    pos: f32,
    prev: f32,
}

impl Stream {
    pub(super) fn new(sr_in: u32) -> Stream {
        Stream { sr_in: if sr_in == 0 { SR } else { sr_in }, pos: 0.0, prev: 0.0 }
    }

    fn push(&mut self, pcm: &[i16], gain: f32) -> Vec<f32> {
        let g = gain.clamp(0.1, 4.0);
        let mut buf: Vec<f32> = Vec::with_capacity(pcm.len() + 1);
        buf.push(self.prev);
        for s in pcm {
            buf.push((*s as f32 / 32768.0) * g);
        }
        if self.sr_in == SR {
            self.prev = *buf.last().unwrap();
            return buf[1..].to_vec();
        }
        let step = self.sr_in as f32 / SR as f32;
        let mut out = Vec::with_capacity((buf.len() as f32 / step) as usize + 2);
        let mut pos = self.pos;
        while (pos as usize) + 1 < buf.len() {
            let i = pos as usize;
            let frac = pos - i as f32;
            out.push(buf[i] * (1.0 - frac) + buf[i + 1] * frac);
            pos += step;
        }
        self.pos = (pos - (buf.len() - 1) as f32).max(0.0);
        self.prev = *buf.last().unwrap();
        out
    }
}

impl AudioPath {
    /// 同步 Java 侧采集状态的动态增益开关/冻结/清零请求。
    pub fn set_gain_state(&mut self, auto_gain_on: bool, frozen: bool, reset_gain: bool) {
        if self.auto_gain_on != auto_gain_on {
            if !auto_gain_on {
                self.dynamics.reset();
            }
            self.auto_gain_on = auto_gain_on;
        }
        self.dynamics.set_frozen(frozen);
        if reset_gain {
            self.dynamics.reset_gain();
        }
    }

    /// 原地处理一帧麦克风 PCM 后送入 VAD/KWS/录音流水线。
    pub fn process_mic_frame(&mut self, pcm: &mut [i16], shared: &Shared, tx: &Sender<Job>) {
        if self.auto_gain_on {
            self.dynamics.process(pcm);
        }
        self.pcm_in_with_gain(pcm, 1.0, shared, tx);
    }

    pub(super) fn pcm_in(&mut self, pcm: &[i16], shared: &Shared, tx: &Sender<Job>) {
        let gain = self.cfg.audio.input_gain;
        self.pcm_in_with_gain(pcm, gain, shared, tx);
    }

    pub(super) fn pcm_in_with_gain(&mut self, pcm: &[i16], gain: f32, shared: &Shared, tx: &Sender<Job>) {
        let samples = self.stream.push(pcm, gain);
        self.pending.extend_from_slice(&samples);
        let now = now_ms();
        while self.pending.len() >= FRAME {
            let frame: Vec<f32> = self.pending.drain(0..FRAME).collect();
            self.on_frame(&frame, now, shared, tx);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn native_rate_preserves_pcm_scale_and_clamps_gain() {
        let mut stream = Stream::new(0);
        assert_eq!(stream.push(&[i16::MIN, 0, 16384], 1.0), [-1.0, 0.0, 0.5]);
        assert_eq!(stream.push(&[4096], 5.0), [0.5]);
        assert_eq!(stream.push(&[16384], 0.0), [0.05]);
    }

    #[test]
    fn resampling_survives_irregular_chunks_and_empty_reads() {
        for rate in [8000, SR, 24000, 48000] {
            let pcm: Vec<i16> = (0..(rate / 50) as i16).map(|i| i * 31).collect();
            let expected = Stream::new(rate).push(&pcm, 1.0);
            assert_eq!(expected.len(), FRAME);
            let mut stream = Stream::new(rate);
            let mut actual = Vec::new();
            for chunk in pcm.chunks(7) {
                actual.extend(stream.push(chunk, 1.0));
                assert!(stream.push(&[], 1.0).is_empty());
            }
            assert_eq!(actual, expected, "rate={rate}");
        }
    }

    #[test]
    fn partial_frame_is_retained_until_next_push() {
        let mut cfg = super::super::Config::default();
        cfg.audio.sample_rate = SR;
        cfg.wake.enabled = false;
        let mut audio = AudioPath::new_for_test(cfg, std::env::temp_dir().join("unused-capture-test"));
        let shared = Shared::new();
        let (tx, _rx) = std::sync::mpsc::channel();
        audio.pcm_in_with_gain(&[0; FRAME - 1], 1.0, &shared, &tx);
        assert_eq!(audio.pending.len(), FRAME - 1);
        audio.pcm_in_with_gain(&[0, 8192], 2.0, &shared, &tx);
        assert_eq!(audio.pending, [0.5]);
    }
}
