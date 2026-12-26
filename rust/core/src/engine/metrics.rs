//! 每个阶段只保存最近 64 个耗时样本，冷却时间使用单调时钟。
use serde_json::{json, Value};
use std::collections::{BTreeMap, VecDeque};
use std::time::{Duration, Instant};

const WINDOW: usize = 64;
const TIMINGS: &[&str] = &[
    "asr_ms", "organize_ms", "llm_first_token_ms", "llm_ms", "tool_ms",
    "tts_split_ms", "tts_synth_ms", "tts_play_ms",
];

#[derive(Default)]
pub(super) struct StageMetrics {
    latest: serde_json::Map<String, Value>,
    samples: BTreeMap<String, VecDeque<u64>>,
    cooldown: Option<Instant>,
}

impl StageMetrics {
    pub(super) fn update(&mut self, patch: Value, now: Instant) {
        let Value::Object(fields) = patch else { return };
        for (name, value) in fields {
            if name == "rate_limit_remaining_ms" {
                self.cooldown = value.as_u64().and_then(|ms| now.checked_add(Duration::from_millis(ms)));
                continue;
            }
            if TIMINGS.contains(&name.as_str()) {
                let Some(ms) = value.as_u64() else { continue };
                let q = self.samples.entry(name.clone()).or_default();
                if q.len() == WINDOW {
                    q.pop_front();
                }
                q.push_back(ms);
            }
            self.latest.insert(name, value);
        }
    }

    pub(super) fn snapshot(&self, now: Instant) -> Value {
        let mut result = Value::Object(self.latest.clone());
        if let Some(until) = self.cooldown {
            result["rate_limit_remaining_ms"] = json!(until.saturating_duration_since(now).as_millis() as u64);
        }
        for (name, samples) in &self.samples {
            let mut sorted: Vec<_> = samples.iter().copied().collect();
            sorted.sort_unstable();
            let n = sorted.len();
            // 最近秩法，P95 在小样本中可能等于最大值。
            let percentile = |p: usize| sorted[(n * p - 1) / 100];
            result["timings"][name] = json!({
                "count": n, "p50": percentile(50), "p95": percentile(95),
            });
        }
        result
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cooldown_decreases_without_network_activity() {
        let mut metrics = StageMetrics::default();
        let now = Instant::now();
        metrics.update(json!({"rate_limit_remaining_ms": 60000}), now);
        let later = now + Duration::from_secs(7);
        metrics.update(json!({"asr_ms": 15}), later);
        assert_eq!(metrics.snapshot(later)["rate_limit_remaining_ms"], 53000);
        assert_eq!(metrics.snapshot(now + Duration::from_secs(61))["rate_limit_remaining_ms"], 0);
    }

    #[test]
    fn windows_are_bounded_and_independent() {
        let mut metrics = StageMetrics::default();
        let now = Instant::now();
        for ms in (1..=100).rev() {
            metrics.update(json!({"llm_ms": ms}), now);
        }
        metrics.update(json!({"asr_ms": 9, "prompt_bytes": 120, "tool_ms": null}), now);
        let snapshot = metrics.snapshot(now);
        assert_eq!(snapshot["timings"]["llm_ms"], json!({"count":64, "p50":32, "p95":61}));
        assert_eq!(snapshot["timings"]["asr_ms"]["p95"], 9);
        assert_eq!(snapshot["timings"].as_object().unwrap().len(), 2);
        assert_eq!(snapshot["llm_ms"], 1);

        metrics.update(json!({"tts_split_ms": 30, "tts_synth_ms": 80, "tts_play_ms": 1200}), now);
        let s2 = metrics.snapshot(now);
        for k in ["tts_split_ms", "tts_synth_ms", "tts_play_ms"] {
            assert_eq!(s2["timings"][k]["count"], 1);
            assert_eq!(s2["timings"][k]["p50"], s2["timings"][k]["p95"]);
        }
    }
}
