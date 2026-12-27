//! 对话轮次辅助：时间预算计算、唤醒词剥离与同轮工具幂等执行。

use std::time::Instant;

/// 单轮对话总预算：LLM 首字、搜索、拍照与最终回复共用，必须与核心思考超时一致。
pub(crate) const TURN_TOTAL_BUDGET_MS: u64 = 45_000;
/// 单次 ASR（含重试/重注册）的总时间预算。
pub(crate) const ASR_BUDGET_MS: u64 = 12_000;
/// 单次 LLM 请求首字等待上限（还会被轮次剩余预算进一步收紧）。
pub(crate) const LLM_ROUND_BUDGET_MS: u64 = 20_000;

pub(crate) fn stage_budget_ms(deadline: Instant, cap_ms: u64, now: Instant) -> u64 {
    let left = deadline.saturating_duration_since(now).as_millis() as u64;
    left.min(cap_ms)
}

/// 去掉识别文本开头的唤醒词（打断场景预录缓存会带上唤醒词）。
pub(crate) fn strip_wake_words(text: &str, words: &[String]) -> String {
    let trim = |t: &str| {
        t.trim_start_matches(|c: char| c.is_whitespace() || "，。！？、,.!?".contains(c))
            .to_string()
    };
    let mut t = trim(text);
    loop {
        let before = t.clone();
        for w in words {
            let w = w.trim();
            if !w.is_empty() && t.starts_with(w) {
                t = trim(&t[w.len()..]);
            }
        }
        if t == before {
            break;
        }
    }
    t
}

/// 同一轮内相同工具+参数只执行一次，避免重试/重复模型输出产生二次副作用。
pub(crate) fn execute_tool_once(
    executed: &mut Vec<((String, String), String)>,
    name: &str,
    arguments: &str,
    run: impl FnOnce() -> String,
) -> String {
    let key = (name.to_string(), arguments.to_string());
    if let Some((_, prev)) = executed.iter().find(|(k, _)| *k == key) {
        return prev.clone();
    }
    let out = run();
    executed.push((key, out.clone()));
    out
}
