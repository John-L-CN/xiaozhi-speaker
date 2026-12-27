//! LLM 口播专用过滤器。在分句前处理跨 SSE 块的标记，保留字幕和工具参数。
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
