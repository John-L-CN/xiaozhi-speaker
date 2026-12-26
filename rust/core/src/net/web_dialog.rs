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
    /// 当前服务端会话是否已经成功收到过完整的用户手册和工具定义。
    /// 只有它为真时，会话标识才能用于省略手册与工具定义的续聊。
    primed: bool,
    pub last_route: Option<(&'static str, usize)>,
    doubao: Option<String>,
    deepseek: Option<(String, u64)>,
    cooldown: [Option<(u64, Instant)>; 2],
}

impl WebDialog {
    pub fn clear(&mut self) {
        self.clear_session();
        self.key = None;
        self.count = 0;
        self.last = None;
    }

    fn clear_session(&mut self) {
        self.doubao = None;
        self.deepseek = None;
        self.primed = false;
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
        // 会话标识本身不代表用户手册和工具定义已经发送成功，必须同时确认已初始化。
        let resume = recent
            && self.primed
            && (self.doubao.is_some() || self.deepseek.is_some());
        if !resume {
            self.clear_session();
        }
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

    /// 成功续聊或首轮通过校验后记录状态；服务端替换会话时保留指纹以便下一轮完整补发。
    fn finish_success(&mut self, key: u64, replaced: bool) {
        self.key = Some(key);
        self.last = Some(Instant::now());
        self.count += 1;
        if replaced {
            // 服务端忽略了旧会话标识并新建了会话，本次只发送了增量上下文，不能视为已初始化。
            self.clear_session();
        } else {
            self.primed = self.doubao.is_some() || self.deepseek.is_some();
        }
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
        manual: &str,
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
        // 人设、长期记忆等用户手册内容变化会改变指纹，从而刷新会话并完整重发。
        let key = route_key(&self.hash, account, cfg, manual, tools);
        let prompt = self.prepare(key, messages, tools);
        let mut cancelled = false;
        let mut send = |delta: &str| {
            cancelled = !sink(delta);
            !cancelled
        };
        let mut replaced = false;
        let result = if index == 0 {
            doubao_llm::chat_in_session(
                &credential,
                &cfg.model,
                &prompt,
                cfg.timeout_ms,
                &mut send,
                &mut self.doubao,
                &mut replaced,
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
            self.finish_success(key, replaced);
            if replaced {
                self.last_route = self.last_route.map(|(_, bytes)| ("replaced", bytes));
            }
        }
        result
    }
}

fn route_key(
    hash: &RandomState,
    account: u64,
    cfg: &LlmConfig,
    manual: &str,
    tools: &[Value],
) -> u64 {
    hash.hash_one((
        account,
        &cfg.model,
        &cfg.reasoning_effort,
        cfg.enable_native_search,
        manual,
        tools,
    ))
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
        // 只有会话标识、没有确认初始化成功时不能续聊，必须完整携带。
        let unprimed = d.prepare(1, &msgs, &tools);
        assert!(unprimed.contains("北京天气") && unprimed.contains("local_device"));
        assert!(d.deepseek.is_none() && !d.primed);
        d.deepseek = Some(("session".into(), 7));
        d.primed = true;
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

    #[test]
    fn first_turn_carries_manual_and_tools_after_every_reset() {
        let tools = [json!({"name":"local_device"})];
        let mut d = WebDialog::default();
        let msgs = [
            ChatMessage::system("你是糖包音箱，用户手册内容"),
            ChatMessage::user("第一问"),
            ChatMessage::assistant("历史回答"),
            ChatMessage::user("第二问"),
        ];
        // 首次请求：完整携带系统设定和工具定义。
        let first = d.prepare(7, &msgs, &tools);
        assert!(first.contains("用户手册内容"));
        assert!(first.contains("local_device"));
        assert!(!first.contains("第一问"));
        assert_eq!(d.last_route.unwrap().0, "new");
        // 首轮成功且拿到服务端会话标识：下一轮才允许省略。
        d.doubao = Some("conv-1".into());
        d.finish_success(7, false);
        assert!(d.primed);
        let resumed = d.prepare(7, &msgs, &tools);
        assert!(resumed.contains("用户手册内容") && resumed.contains("第二问"));
        assert!(!resumed.contains("local_device") && !resumed.contains("历史回答"));
        assert_eq!(d.last_route.unwrap().0, "resume");
        // 服务端替换成另一条会话：本次只发了增量上下文，下一轮必须完整重发。
        d.doubao = Some("conv-2".into());
        d.finish_success(7, true);
        assert!(!d.primed && d.doubao.is_none());
        let rebuilt = d.prepare(7, &msgs, &tools);
        assert!(rebuilt.contains("用户手册内容") && rebuilt.contains("local_device"));
        assert!(rebuilt.contains("第一问") && rebuilt.contains("历史回答"));
        assert_eq!(d.last_route.unwrap().0, "fallback");
    }

    #[test]
    fn tool_round_after_replaced_session_resends_full_context() {
        let tools = [json!({"name":"local_device"})];
        let mut d = WebDialog::default();
        let msgs = [
            ChatMessage::system("用户手册"),
            ChatMessage::user("把音量调到 5"),
            ChatMessage::assistant_tool_calls(
                String::new(),
                vec![super::super::llm::ToolCall {
                    id: "id".into(),
                    name: "local_device".into(),
                    arguments: "{}".into(),
                }],
            ),
            ChatMessage::tool_result("id", "音量已调整"),
        ];
        d.key = Some(9);
        d.last = Some(Instant::now());
        d.count = 1;
        // 上一轮续聊被服务端替换，当前工具轮必须带上手册、工具定义和工具调用链。
        d.finish_success(9, true);
        let prompt = d.prepare(9, &msgs, &tools);
        assert!(
            prompt.contains("用户手册")
                && prompt.contains("local_device")
                && prompt.contains("音量已调整")
                && prompt.contains("把音量调到 5")
        );
        assert_eq!(d.last_route.unwrap().0, "fallback");
        // 正常续聊的工具轮沿用同一会话，不重发工具定义。
        d.doubao = Some("conv-3".into());
        d.finish_success(9, false);
        let follow = d.prepare(9, &msgs, &tools);
        assert!(follow.contains("音量已调整") && !follow.contains("local_device"));
        assert_eq!(d.last_route.unwrap().0, "resume");
    }

    #[test]
    fn manual_change_changes_session_fingerprint() {
        let d = WebDialog::default();
        let mut cfg = LlmConfig::default();
        cfg.model = "doubao-fast".into();
        let tools = [json!({"name":"local_device"})];
        let a = route_key(&d.hash, 1, &cfg, "旧手册", &tools);
        let b = route_key(&d.hash, 1, &cfg, "新手册", &tools);
        assert_ne!(a, b);
        assert_eq!(a, route_key(&d.hash, 1, &cfg, "旧手册", &tools));
        let c = route_key(&d.hash, 1, &cfg, "旧手册", &[json!({"name":"alarm"})]);
        assert_ne!(a, c);
    }
}
