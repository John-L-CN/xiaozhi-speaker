//! One in-memory dialogue per Brain. Never persist cookies, tokens or remote IDs.
use super::{
    deepseek_web, doubao_llm, doubao_tts,
    llm::{ChatMessage, LlmConfig},
    reverse_llm::flatten,
};
use serde_json::Value;
use std::{
    hash::{BuildHasher, RandomState},
    time::{Duration, Instant},
};

#[derive(Default)]
pub(crate) struct WebDialog {
    hash: RandomState,
    key: Option<u64>,
    last: Option<Instant>,
    count: usize,
    pub last_route: Option<(&'static str, usize)>,
    doubao: Option<String>,
    deepseek: Option<(String, u64)>,
    cooldown: [Option<(u64, Instant)>; 2],
}

impl WebDialog {
    pub fn clear(&mut self) {
        self.doubao = None;
        self.deepseek = None;
        self.key = None;
        self.count = 0;
        self.last = None;
    }

    fn prepare(&mut self, key: u64, messages: &[ChatMessage], tools: &[Value]) -> String {
        // 请求数到顶只轮换远端会话。换账号、设置改变或长时间空闲则隔离历史。
        let recent = self.key == Some(key)
            && self
                .last
                .is_some_and(|t| t.elapsed() < Duration::from_secs(600));
        let rollover = recent && self.count >= 12;
        if !recent || rollover {
            self.clear();
        }
        let resume = self.doubao.is_some() || self.deepseek.is_some();
        let prompt = dialog_prompt(messages, tools, recent, resume);
        let mode = if resume {
            "resume"
        } else if rollover {
            "rollover"
        } else if recent {
            "fallback"
        } else {
            "new"
        };
        self.last_route = Some((mode, prompt.len()));
        prompt
    }

    fn check_limit(&self, index: usize, account: u64) -> Result<(), String> {
        if let Some((id, until)) = self.cooldown[index] {
            if id == account && until > Instant::now() {
                return Err(format!(
                    "网页模型请求频繁，请在 {} 秒后再试",
                    until.saturating_duration_since(Instant::now()).as_secs() + 1
                ));
            }
        }
        Ok(())
    }

    pub fn request(
        &mut self,
        cfg: &LlmConfig,
        messages: &[ChatMessage],
        tools: &[Value],
        sink: &mut dyn FnMut(&str) -> bool,
    ) -> Result<String, String> {
        self.last_route = None;
        let provider = cfg.provider.trim().to_ascii_lowercase();
        let (index, credential) = match provider.as_str() {
            "doubao_web" => (0, doubao_tts::cookie_header(&cfg.files_dir)?),
            "deepseek_web" => (1, cfg.api_key.clone()),
            _ => return Err("未知网页通道".into()),
        };
        let account = self.hash.hash_one((&provider, &credential));
        self.check_limit(index, account)?;
        let key = self.hash.hash_one((
            account,
            &cfg.model,
            &cfg.reasoning_effort,
            cfg.enable_native_search,
            tools,
        ));
        let prompt = self.prepare(key, messages, tools);
        let mut cancelled = false;
        let mut send = |delta: &str| {
            cancelled = !sink(delta);
            !cancelled
        };
        let result = if index == 0 {
            doubao_llm::chat_in_session(
                &credential,
                &cfg.model,
                &prompt,
                cfg.timeout_ms,
                &mut send,
                &mut self.doubao,
            )
        } else {
            let effort = cfg.reasoning_effort.trim().to_ascii_lowercase();
            deepseek_web::chat_in_session(
                &credential,
                &prompt,
                matches!(effort.as_str(), "low" | "medium" | "high"),
                cfg.enable_native_search,
                cfg.timeout_ms,
                &mut send,
                &mut self.deepseek,
            )
        };
        if let Err(e) = &result {
            if limited(e) {
                self.cooldown[index] = Some((account, Instant::now() + Duration::from_secs(60)));
            }
            self.clear();
        } else if cancelled {
            self.clear();
        } else {
            self.key = Some(key);
            self.last = Some(Instant::now());
            self.count += 1;
        }
        result
    }
}

fn limited(error: &str) -> bool {
    let msg = error.to_ascii_lowercase();
    [
        "http 429",
        "过于频繁",
        "请求频繁",
        "频控",
        "rate limit",
        "too many requests",
    ]
    .iter()
    .any(|x| msg.contains(x))
}

fn dialog_prompt(messages: &[ChatMessage], tools: &[Value], active: bool, resume: bool) -> String {
    let Some(user) = messages.iter().rposition(|m| m.role == "user") else {
        return flatten(messages, tools);
    };
    // New account/expired session: only this turn. Missing routing metadata: replay
    // recent history from this dialogue, never a previous account's turns.
    let start = if resume {
        messages
            .iter()
            .rposition(|m| !m.tool_calls.is_empty())
            .filter(|i| *i > user)
            .map_or(user, |i| i + 1)
    } else if active && user + 1 == messages.len() {
        messages[..user]
            .iter()
            .rposition(|m| m.role == "user")
            .unwrap_or(user)
    } else {
        user
    };
    let mut current: Vec<_> = messages[..user]
        .iter()
        .filter(|m| m.role == "system")
        .cloned()
        .collect();
    current.extend_from_slice(&messages[start..]);
    if resume && !tools.is_empty() {
        current.push(ChatMessage::system("沿用本会话的本机工具清单，调用时仅输出 tool_calls JSON。工具结果仅供参考，已成功的操作不要重复执行。"));
    }
    flatten(&current, if resume { &[] } else { tools })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    #[test]
    fn delta_prompt_preserves_system_and_tool_results() {
        let tools = [json!({"name":"local_device"})];
        let mut msgs = vec![
            ChatMessage::system("本机时间"),
            ChatMessage::user("第一问"),
            ChatMessage::assistant("历史回答"),
            ChatMessage::user("第二问"),
        ];
        let fresh = dialog_prompt(&msgs, &tools, false, false);
        assert!(fresh.contains("local_device") && !fresh.contains("第一问"));
        let next = dialog_prompt(&msgs, &tools, true, true);
        assert!(
            next.contains("本机时间")
                && next.contains("第二问")
                && !next.contains("历史回答")
                && !next.contains("local_device")
        );
        assert!(dialog_prompt(&msgs, &tools, true, false).contains("历史回答"));
        msgs.push(ChatMessage::assistant_tool_calls(
            String::new(),
            vec![super::super::llm::ToolCall {
                id: "id".into(),
                name: "local_device".into(),
                arguments: "{}".into(),
            }],
        ));
        msgs.push(ChatMessage::tool_result("id", "音量已调整"));
        let recovery = dialog_prompt(&msgs, &tools, true, false);
        assert!(
            !recovery.contains("第一问")
                && recovery.contains("第二问")
                && recovery.contains("音量已调整")
        );
        let follow = dialog_prompt(&msgs, &tools, true, true);
        assert!(follow.contains("音量已调整") && !follow.contains("第二问"));
    }
    #[test]
    fn separates_identity_expiry_and_limits() {
        let mut d = WebDialog::default();
        d.key = Some(1);
        d.last = Some(Instant::now());
        let msgs = [
            ChatMessage::user("北京天气"),
            ChatMessage::assistant("晴"),
            ChatMessage::user("后天呢"),
        ];
        let tools = [json!({"name":"local_device"})];
        d.deepseek = Some(("session".into(), 7));
        assert!(!d.prepare(1, &msgs, &tools).contains("北京天气"));
        assert_eq!(d.last_route.unwrap().0, "resume");
        d.count = 12;
        let prompt = d.prepare(1, &msgs, &tools);
        assert!(prompt.contains("北京天气") && prompt.contains("晴") && prompt.contains("后天呢"));
        assert!(prompt.contains("local_device") && d.deepseek.is_none() && d.count == 0);
        assert_eq!(d.last_route.unwrap().0, "rollover");
        d.key = Some(1);
        d.last = Some(Instant::now());
        d.count = 12;
        assert!(!d.prepare(2, &msgs, &tools).contains("北京天气"));
        d.key = Some(1);
        d.count = 1;
        d.last = Some(Instant::now() - Duration::from_secs(601));
        assert!(!d.prepare(1, &msgs, &tools).contains("北京天气"));
        assert!(
            limited("豆包接口 HTTP 429") && limited("豆包请求过于频繁") && !limited("HTTP 401")
        );
        d.cooldown[0] = Some((1, Instant::now() + Duration::from_secs(60)));
        d.clear();
        assert!(
            d.check_limit(0, 1).is_err()
                && d.check_limit(0, 2).is_ok()
                && d.check_limit(1, 1).is_ok()
        );
    }
}
