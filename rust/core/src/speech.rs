//! LLM 口播专用过滤器。在分句前处理跨 SSE 块的标记，保留字幕和工具参数。
use std::path::PathBuf;
use std::sync::atomic::Ordering;
use std::sync::mpsc::Receiver;
use std::sync::{Arc, Mutex};

use crate::config::Config;
use crate::dsp::resample;
use crate::engine::{AudioPath, Shared};
use crate::state::State;
use crate::event::Event;
use crate::net::{doubao_tts, tts};
use crate::state::now_ms;
use serde_json::json;


#[derive(Default)]
pub(crate) struct SpeechFilter {
    word: String,
    url: bool,
    braces: usize,
    quoted: bool,
    escape: bool,
    ticks: usize,
    code: usize,
    bracket: Option<String>,
    after_label: bool,
    link: usize,
}

fn domain(word: &str) -> bool {
    let Some((host, suffix)) = word.trim_end_matches('.').rsplit_once('.') else {
        return false;
    };
    !host.is_empty()
        && matches!(
            suffix.to_ascii_lowercase().as_str(),
            "com"
                | "cn"
                | "org"
                | "net"
                | "edu"
                | "gov"
                | "io"
                | "ai"
                | "dev"
                | "xyz"
                | "app"
                | "co"
        )
}

impl SpeechFilter {
    fn finish_label(&mut self, out: &mut String) {
        let Some(label) = self.bracket.take() else {
            return;
        };
        let label = label.trim();
        if label.starts_with("citation:")
            || label.starts_with("ref:")
            || label.chars().all(|ch| ch.is_ascii_digit() || ch == ',')
            || (label.starts_with('"')
                && serde_json::from_str::<serde_json::Value>(&format!("[{label}]")).is_ok())
        {
            return;
        }
        // 残缺标签也要经过同一层过滤，不能直接读出其中的网址或变量。
        let mut nested = Self::default();
        out.push_str(&nested.push(label));
        out.push_str(&nested.finish());
    }

    fn flush(&mut self, out: &mut String) {
        let word = self.word.as_str();
        let key = word.trim_matches(|c: char| !c.is_ascii_alphanumeric() && c != '_');
        let variable = (word.starts_with('$')
            && key.starts_with(|c: char| c.is_ascii_alphabetic() || c == '_'))
            || (key.contains('_') && key.chars().any(|c| c.is_ascii_alphabetic()))
            || matches!(word, "%s" | "%d" | "%f");
        if !variable && !self.url && !domain(word) {
            out.push_str(word);
        }
        self.word.clear();
        self.url = false;
    }

    pub fn push(&mut self, s: &str) -> String {
        let mut out = String::new();
        for c in s.chars() {
            let boundary = matches!(c, '。' | '！' | '？' | '；' | '\n' | '\r');
            if self.braces > 0 {
                if self.escape {
                    self.escape = false;
                } else if self.quoted && c == '\\' {
                    self.escape = true;
                } else if c == '"' {
                    self.quoted = !self.quoted;
                } else if !self.quoted {
                    if c == '{' {
                        self.braces += 1;
                    }
                    if c == '}' {
                        self.braces -= 1;
                    }
                }
                continue;
            }
            if self.link > 0 && boundary {
                self.link = 0;
            } else if self.link > 0 {
                match c {
                    '(' => self.link += 1,
                    ')' => self.link -= 1,
                    _ => {}
                }
                continue;
            }
            if let Some(label) = &mut self.bracket {
                if c == ']' {
                    self.finish_label(&mut out);
                    self.after_label = true;
                    continue;
                }
                if label.len() < 512 && !boundary && c != '[' {
                    label.push(c);
                    continue;
                }
                self.finish_label(&mut out);
            }
            if std::mem::take(&mut self.after_label) && c == '(' {
                self.link = 1;
                continue;
            }
            if c == '`' {
                self.flush(&mut out);
                self.ticks += 1;
                continue;
            }
            if self.ticks > 0 {
                let n = std::mem::take(&mut self.ticks);
                if self.code == 0 {
                    self.code = n;
                } else if n >= self.code {
                    self.code = 0;
                }
            }
            if self.code > 0 {
                if self.code < 3 && boundary {
                    self.code = 0;
                } else {
                    continue;
                }
            }
            if self.url {
                if !c.is_whitespace()
                    && !boundary
                    && !matches!(
                        c,
                        ')' | '>' | ']' | '"' | '，' | '、' | '：' | '）' | '】' | '”' | '》'
                    )
                {
                    continue;
                }
                self.flush(&mut out);
            }
            if c.is_ascii_alphanumeric()
                || "_.$%".contains(c)
                || (c == '-' && !self.word.is_empty())
            {
                self.word.push(c);
                if self.word.eq_ignore_ascii_case("www.") || self.word.len() > 512 {
                    self.word.clear();
                    self.url = true;
                }
                continue;
            }
            if matches!(c, '/' | '?' | '#' | ':') && domain(&self.word) {
                self.word.clear();
                self.url = true;
                continue;
            }
            if c == ':'
                && matches!(
                    self.word.to_ascii_lowercase().as_str(),
                    "http" | "https" | "ftp"
                )
            {
                self.word.clear();
                self.url = true;
                continue;
            }
            if c == '{' && matches!(self.word.as_str(), "$" | "%") {
                self.word.clear();
            }
            self.flush(&mut out);
            match c {
                '{' => self.braces = 1,
                '[' => self.bracket = Some(String::new()),
                _ => out.push(c),
            }
        }
        out
    }

    pub fn finish(&mut self) -> String {
        let mut out = String::new();
        self.finish_label(&mut out);
        self.flush(&mut out);
        *self = Self::default();
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn arbitrary_boundaries() {
        for (input, expected) in [
            (
                "看[官网](https://a.com/foo(x)?q=1)，再试。",
                "看官网，再试。",
            ),
            ("请看example.cn/path?k=1。", "请看。"),
            (
                "请打开https://example.com/中文路径?q=1。下一句",
                "请打开。下一句",
            ),
            ("查看my-site.com/news，今天25°C。", "查看，今天25°C。"),
            (
                "你好[链接漏了。明天天气很好。",
                "你好链接漏了。明天天气很好。",
            ),
            (
                "请看[官网](https://example.com/说明。下一句",
                "请看官网。下一句",
            ),
            ("今天[天气", "今天天气"),
            ("甲`broken。后面的话", "甲。后面的话"),
            ("甲[\"苹果\",\"梨\"]乙", "甲乙"),
            ("型号X-100，温度-5°C。", "型号X-100，温度-5°C。"),
            ("见https://a.b/test?a=b&c=2。好", "见。好"),
            ("你好${user_name}{{name}}$USER[citation:2]！", "你好！"),
            ("甲```json\n{\"value\":1}\n```乙", "甲乙"),
            ("试试{\"x\":\"}\",\"b\":{}}结束", "试试结束"),
            (
                "今天25°C，3.14，AI 5G，$100，30%。",
                "今天25°C，3.14，AI 5G，$100，30%。",
            ),
        ] {
            for (i, _) in input.char_indices() {
                let mut filter = SpeechFilter::default();
                let actual =
                    filter.push(&input[..i]) + &filter.push(&input[i..]) + &filter.finish();
                assert_eq!(actual, expected, "{input} at {i}");
            }
        }
    }
}

// ───────────────────────── 流式分句器与有序 TTS 工作线程 ─────────────────────────

/// 全为符号/标点、无可朗读文字时的统一口播提示；字幕仍保留模型原文。
pub(crate) const UNPLAYABLE_SPEECH_HINT: &str = "这段内容不适合直接朗读，已显示在字幕中";

fn clean_inline_tts(body: &str) -> String {
    let mut s = String::with_capacity(body.len());
    for ch in body.chars() {
        if matches!(ch, '*' | '`' | '~' | '_' | '|') {
            continue;
        }
        s.push(ch);
    }
    s
}

/// 清洗 Markdown 符号与纯标点，避免 TTS 读出乱码字符；表格分隔行跳过，单元格之间用逗号停顿。
pub(crate) fn clean_for_tts(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for line in raw.lines() {
        let trimmed = line.trim_start();
        let body = trimmed
            .trim_start_matches('#')
            .trim_start_matches("- ")
            .trim_start_matches("* ")
            .trim_start_matches("• ")
            .trim_start();
        let is_table_sep = body.contains('|')
            && body.contains('-')
            && body.chars().all(|c| matches!(c, '|' | '-' | ':' | ' '));
        if is_table_sep {
            continue;
        }
        if body.contains('|') {
            let cells: Vec<String> = body
                .split('|')
                .map(clean_inline_tts)
                .map(|c| c.trim().to_string())
                .filter(|c| !c.is_empty())
                .collect();
            if !cells.is_empty() {
                out.push_str(&cells.join("，"));
                out.push(' ');
            }
            continue;
        }
        let cleaned = clean_inline_tts(body);
        if !body.trim().is_empty() {
            out.push_str(&cleaned);
            out.push(' ');
        }
    }
    let cleaned = out.trim().to_string();
    let has_readable = cleaned.chars().any(|c| {
        c.is_alphanumeric() || ('\u{4E00}'..='\u{9FFF}').contains(&c)
    });
    if has_readable {
        cleaned
    } else {
        String::new()
    }
}

/// 整段回退口播的分句：无可朗读文字但字幕原文非空时，返回统一短提示，避免静默或直接念符号。
pub(crate) fn fallback_speech_parts(reply: &str) -> Vec<String> {
    let mut splitter = SentenceSplitter::new();
    let mut parts = splitter.push(reply);
    parts.extend(splitter.finish());
    if parts.is_empty() && !reply.trim().is_empty() {
        vec![UNPLAYABLE_SPEECH_HINT.to_string()]
    } else {
        parts
    }
}

/// 中文流式分句器：首句在 >= 12 字遇逗号即可提前切出以压低首音延迟，后续按强标点或 60 字阈值切分。
pub(crate) struct SentenceSplitter {
    filter: crate::speech::SpeechFilter,
    buf: String,
    first_emitted: bool,
}

impl SentenceSplitter {
    pub fn new() -> Self {
        Self {
            filter: Default::default(),
            buf: String::new(),
            first_emitted: false,
        }
    }

    pub fn push(&mut self, delta: &str) -> Vec<String> {
        let mut emitted = Vec::new();
        for ch in self.filter.push(delta).chars() {
            self.buf.push(ch);
            let strong = matches!(ch, '。' | '！' | '？' | '!' | '?' | '；' | ';' | '\n');
            let soft = matches!(ch, '，' | ',' | '、' | '：' | ':');
            let count = self.buf.chars().count();

            let should_cut = if strong {
                true
            } else if !self.first_emitted && soft && count >= 12 {
                true
            } else {
                count >= 60 && (soft || count >= 72)
            };

            if should_cut {
                let piece = std::mem::take(&mut self.buf);
                let cleaned = clean_for_tts(&piece);
                if !cleaned.is_empty() {
                    self.first_emitted = true;
                    emitted.push(cleaned);
                }
            }
        }
        emitted
    }

    pub fn finish(&mut self) -> Option<String> {
        self.buf.push_str(&self.filter.finish());
        let piece = std::mem::take(&mut self.buf);
        let cleaned = clean_for_tts(&piece);
        if cleaned.is_empty() {
            None
        } else {
            self.first_emitted = true;
            Some(cleaned)
        }
    }
}

/// 有序流式 TTS 工作线程：逐句合成并推入 `Shared::tts_pcm`，首句到达即发 `SpeakStart`，
/// 全部完成后置 `tts_finish_stream()` 与 `Event::SpeakStreamEnd`。
/// 返回 `(是否已通过流式 TTS 开始播报, 首句失败时的错误原因)`。
pub(crate) fn run_sentence_tts_worker(
    rx: Receiver<String>,
    gen: u64,
    turn_id: u64,
    shared: Arc<Shared>,
    audio: Arc<Mutex<AudioPath>>,
    cfg: Config,
    files_dir: PathBuf,
) -> (bool, Option<String>) {
    let mut started = false;
    let mut base_rate: u32 = 24_000;
    let mut first_err: Option<String> = None;

    let is_alive = || {
        gen == shared.tts_current_gen()
            && shared.is_turn(turn_id)
            && !shared.interrupted()
    };

    for sentence in rx {
        if !is_alive() {
            break;
        }
        let s = sentence.trim();
        if s.is_empty() {
            continue;
        }
        let synth_started = std::time::Instant::now();
        let synth = if cfg.tts.engine == "doubao" {
            doubao_tts::synthesize(
                &files_dir,
                &cfg.tts.doubao_voice,
                cfg.tts.doubao_speed,
                s,
                Some(shared.interrupt_flag()),
            )
        } else {
            tts::synthesize(
                &tts::TtsConfig {
                    endpoint: cfg.tts.endpoint.clone(),
                    api_key: cfg.tts.api_key.clone(),
                    model: cfg.tts.model.clone(),
                    voice: cfg.tts.voice.clone(),
                    speed: cfg.tts.speed,
                    timeout_ms: 45_000,
                },
                s,
            )
        };

        if !is_alive() {
            break;
        }

        match synth {
            Ok(out) if !out.pcm.is_empty() => {
                shared.set_stage_metrics(json!({
                    "tts_synth_ms": synth_started.elapsed().as_millis() as u64,
                }));
                if !started {
                    base_rate = out.sample_rate.max(8_000);
                    if !shared.tts_begin_stream_gen(gen, base_rate) {
                        break;
                    }
                    if !shared.tts_push_gen(gen, &out.pcm, base_rate) {
                        break;
                    }
                    if !is_alive() {
                        break;
                    }
                    shared.push_event(Event::SpeakStart {
                        engine: "cloud".into(),
                        sample_rate: base_rate,
                        text: String::new(),
                        rate: 0.0,
                        turn_id,
                    });
                    {
                        let mut a = audio.lock().unwrap();
                        a.set_state_state_only(State::Speaking);
                        a.on_playback_start();
                    }
                    shared.playing.store(true, Ordering::SeqCst);
                    shared.push_event(Event::State {
                        state: State::Speaking.as_str().to_string(),
                        since_ms: now_ms(),
                    });
                    started = true;
                } else if out.sample_rate == base_rate {
                    if !shared.tts_push_gen(gen, &out.pcm, base_rate) {
                        break;
                    }
                } else {
                    let f = resample::to_f32(&out.pcm);
                    let r = resample::resample_linear(&f, out.sample_rate, base_rate);
                    let aligned = resample::to_i16(&r);
                    if !shared.tts_push_gen(gen, &aligned, base_rate) {
                        break;
                    }
                }
            }
            Ok(_) => {}
            Err(e) => {
                if !started {
                    first_err = Some(e);
                    break;
                } else if is_alive() {
                    shared.push_event(Event::error("tts", format!("后续分句合成失败：{}", e)));
                }
            }
        }
    }

    if started && is_alive() && shared.tts_finish_stream_gen(gen) {
        shared.push_event(Event::SpeakStreamEnd);
    }
    (started, first_err)
}


#[cfg(test)]
mod playback_speech_tests {
    use super::*;

    #[test]
    fn markdown_table_reads_cells_with_pause_and_skips_separator() {
        let raw = "| 城市 | 温度 |\n| --- | :---: |\n| 北京 | 26° |";
        let cleaned = clean_for_tts(raw);
        assert!(cleaned.contains("城市，温度"), "cleaned={cleaned}");
        assert!(cleaned.contains("北京，26"), "cleaned={cleaned}");
        assert!(!cleaned.contains('|') && !cleaned.contains("---"), "cleaned={cleaned}");
    }

    #[test]
    fn unplayable_only_reply_gets_short_hint_instead_of_silence() {
        for raw in [
            "{\"temperature\":26,\"ok\":true}",
            "```rust\nfn main() {}\n```",
            "|---|---|\n|   |   |",
            "=== *** ===",
        ] {
            let parts = fallback_speech_parts(raw);
            assert_eq!(parts, vec![UNPLAYABLE_SPEECH_HINT.to_string()], "raw={raw}");
        }
        let normal = fallback_speech_parts("今天北京晴，最高二十六度。适合出门。");
        assert!(normal.join(" ").contains("今天北京晴"), "normal={normal:?}");
        assert!(!normal.contains(&UNPLAYABLE_SPEECH_HINT.to_string()));
    }
}
