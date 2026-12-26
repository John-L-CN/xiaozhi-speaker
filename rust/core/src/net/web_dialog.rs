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

#[derive(Clone, Copy, Default)]
pub(crate) struct PromptStats {
    pub mode: &'static str,
    pub bytes: usize,
    /// 本次提示词是否包含完整用户手册（人设、设备能力、长期记忆）。
    pub manual: bool,
    /// 本次提示词实际携带的工具定义数量。
    pub tools: usize,
    /// 本次提示词是否补发了上一轮问答。
    pub replay: bool,
}

#[derive(Default)]
pub(crate) struct WebDialog {
    hash: RandomState,
    key: Option<u64>,
    last: Option<Instant>,
    count: usize,
    /// 当前服务端会话是否已经成功收到过完整的用户手册和工具定义。
    /// 只有它为真时，会话标识才能用于省略手册与工具定义的续聊。
    primed: bool,
    pub last_route: Option<PromptStats>,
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

    fn prepare(
        &mut self,
        key: u64,
        messages: &[ChatMessage],
        tools: &[Value],
        dynamic: &str,
    ) -> (String, bool) {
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
        let prompt = dialog_prompt(messages, tools, recent, resume, dynamic);
        let mode = if resume {
            "resume"
        } else if rollover {
            "rollover"
        } else if recent {
            "fallback"
        } else {
            "new"
        };
        self.last_route = Some(PromptStats {
            mode,
            bytes: prompt.text.len(),
            manual: prompt.manual,
            tools: prompt.tools,
            replay: prompt.replay,
        });
        (prompt.text, resume)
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

    pub fn cooldown_remaining_ms(&self) -> u64 {
        let now = Instant::now();
        self.cooldown
            .iter()
            .filter_map(|c| c.and_then(|(_, until)| until.checked_duration_since(now)))
            .map(|d| d.as_millis() as u64)
            .max()
            .unwrap_or(0)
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
        dynamic: &str,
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
        let effort = cfg.reasoning_effort.trim().to_ascii_lowercase();
        let thinking = matches!(effort.as_str(), "low" | "medium" | "high");
        let timeout_ms = cfg.timeout_ms;
        let model = cfg.model.clone();
        let native_search = cfg.enable_native_search;
        let mut call = |prompt: &str,
                        send: &mut dyn FnMut(&str) -> bool,
                        doubao: &mut Option<String>,
                        deepseek: &mut Option<(String, u64)>,
                        replaced: &mut bool|
         -> Result<String, String> {
            if index == 0 {
                doubao_llm::chat_in_session(
                    &credential, &model, prompt, timeout_ms, send, doubao, replaced,
                )
            } else {
                deepseek_web::chat_in_session(
                    &credential,
                    prompt,
                    thinking,
                    native_search,
                    timeout_ms,
                    send,
                    deepseek,
                )
            }
        };
        let result =
            self.request_with(key, index, &mut call, dynamic, messages, tools, sink);
        if let Err(e) = &result {
            if limited(e) {
                self.cooldown[index] = Some((account, Instant::now() + Duration::from_secs(60)));
            }
        }
        result
    }

    #[allow(clippy::too_many_arguments)]
    fn request_with(
        &mut self,
        key: u64,
        index: usize,
        call: &mut dyn FnMut(
            &str,
            &mut dyn FnMut(&str) -> bool,
            &mut Option<String>,
            &mut Option<(String, u64)>,
            &mut bool,
        ) -> Result<String, String>,
        dynamic: &str,
        messages: &[ChatMessage],
        tools: &[Value],
        sink: &mut dyn FnMut(&str) -> bool,
    ) -> Result<String, String> {
        let (mut prompt, mut resume) = self.prepare(key, messages, tools, dynamic);
        let mut retried = false;
        loop {
            let mut emitted = false;
            let mut cancelled = false;
            let mut replaced = false;
            let result = {
                let mut send = |delta: &str| {
                    if !delta.is_empty() {
                        emitted = true;
                    }
                    cancelled = !sink(delta);
                    !cancelled
                };
                call(
                    &prompt,
                    &mut send,
                    &mut self.doubao,
                    &mut self.deepseek,
                    &mut replaced,
                )
            };
            // 续聊会话已失效或被服务端替换，且本次尚未输出任何内容、未执行任何工具：
            // 按新建会话完整重发一次用户手册与工具定义。
            let recover = resume
                && !retried
                && !emitted
                && !cancelled
                && (replaced
                    || result
                        .as_ref()
                        .err()
                        .is_some_and(|e| retryable_session_error(e, index == 0)));
            if recover {
                retried = true;
                self.clear_session();
                let (next_prompt, next_resume) = self.prepare(key, messages, tools, dynamic);
                prompt = next_prompt;
                resume = next_resume;
                continue;
            }
            if retried {
                if let Some(stats) = self.last_route.as_mut() {
                    stats.mode = "recovered";
                }
            }
            if let Err(_) = &result {
                self.clear();
            } else if cancelled {
                self.clear();
            } else {
                self.finish_success(key, replaced);
                if replaced {
                    // 迟到发现会话被替换时本次已有输出，不能重试；下一轮按新建会话完整重发。
                    if let Some(stats) = self.last_route.as_mut() {
                        stats.mode = "replaced";
                    }
                }
            }
            return result;
        }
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

/// 续聊失败且尚未输出任何内容时，只有会话已失效才值得按新建会话完整重试一次。
/// 登录失效、频控、网络故障和空回复直接返回给用户，不重复请求。
fn retryable_session_error(error: &str, doubao: bool) -> bool {
    let text = error.to_ascii_lowercase();
    if ([
        "http 429",
        "过于频繁",
        "请求频繁",
        "频控",
        "rate limit",
        "too many requests",
        "登录",
        "cookie",
        "token",
        "鉴权",
        "未授权",
        "http 401",
        "http 403",
        "超时",
        "timeout",
        "网络",
        "域名解析",
        "tls",
        "连接",
        "没有返回",
        "流式响应失败",
        "风控",
        "验证",
    ])
    .iter()
    .any(|x| text.contains(x))
    {
        return false;
    }
    if doubao {
        error.contains("718013001")
            || error.contains("预分配会话位置信息失败")
            || error.contains("会话")
    } else {
        error.contains("会话")
            || text.contains("session")
            || text.contains("parent")
            || text.contains("http 400")
            || text.contains("http 404")
    }
}

struct DialogPrompt {
    text: String,
    manual: bool,
    tools: usize,
    replay: bool,
}

fn dialog_prompt(
    messages: &[ChatMessage],
    tools: &[Value],
    active: bool,
    resume: bool,
    dynamic: &str,
) -> DialogPrompt {
    let Some(user) = messages.iter().rposition(|m| m.role == "user") else {
        return DialogPrompt {
            text: flatten(messages, tools),
            manual: messages.iter().any(|m| m.role == "system"),
            tools: tools.len(),
            replay: false,
        };
    };
    // New account/expired session: replay at most the previous turn from this dialogue.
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
    let mut current: Vec<ChatMessage> = Vec::new();
    if resume {
        // 已确认初始化成功的会话：用户手册和工具定义已在首轮送达，只追加本轮问题或工具结果。
        // 仅保留每分钟变化的本机时间，避免长会话使用过期时间。
        if !dynamic.trim().is_empty() {
            current.push(ChatMessage::system(dynamic));
        }
        current.extend_from_slice(&messages[start..]);
        if !tools.is_empty() {
            current.push(ChatMessage::system("沿用本会话的本机工具清单，调用时仅输出 tool_calls JSON。工具结果仅供参考，已成功的操作不要重复执行。"));
        }
    } else {
        current.extend(
            messages[..user]
                .iter()
                .filter(|m| m.role == "system")
                .cloned(),
        );
        current.extend_from_slice(&messages[start..]);
    }
    let text = flatten(&current, if resume { &[] } else { tools });
    DialogPrompt {
        text,
        manual: !resume && messages[..user].iter().any(|m| m.role == "system"),
        tools: if resume { 0 } else { tools.len() },
        replay: !resume && start < user,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    const DYNAMIC: &str = "当前本机时间：2026-12-26 15:00（周六）。";

    #[test]
    fn delta_prompt_preserves_system_and_tool_results() {
        let tools = [json!({"name":"local_device"})];
        let mut msgs = vec![
            ChatMessage::system("用户手册"),
            ChatMessage::user("第一问"),
            ChatMessage::assistant("历史回答"),
            ChatMessage::user("第二问"),
        ];
        let fresh = dialog_prompt(&msgs, &tools, false, false, DYNAMIC);
        assert!(fresh.text.contains("用户手册") && fresh.text.contains("local_device"));
        assert!(!fresh.text.contains("第一问") && fresh.manual && fresh.tools == 1);
        let next = dialog_prompt(&msgs, &tools, true, true, DYNAMIC);
        assert!(
            next.text.contains("第二问")
                && next.text.contains("当前本机时间")
                && !next.text.contains("用户手册")
                && !next.text.contains("历史回答")
                && !next.text.contains("local_device")
        );
        assert!(!next.manual && next.tools == 0);
        assert!(
            dialog_prompt(&msgs, &tools, true, false, DYNAMIC)
                .text
                .contains("历史回答")
        );
        msgs.push(ChatMessage::assistant_tool_calls(
            String::new(),
            vec![super::super::llm::ToolCall {
                id: "id".into(),
                name: "local_device".into(),
                arguments: "{}".into(),
            }],
        ));
        msgs.push(ChatMessage::tool_result("id", "音量已调整"));
        let recovery = dialog_prompt(&msgs, &tools, true, false, DYNAMIC);
        assert!(
            recovery.text.contains("用户手册")
                && recovery.text.contains("local_device")
                && !recovery.text.contains("第一问")
                && recovery.text.contains("第二问")
                && recovery.text.contains("音量已调整")
        );
        let follow = dialog_prompt(&msgs, &tools, true, true, DYNAMIC);
        assert!(
            follow.text.contains("音量已调整")
                && follow.text.contains("当前本机时间")
                && !follow.text.contains("第二问")
                && !follow.text.contains("用户手册")
                && !follow.text.contains("local_device")
        );
    }

    #[test]
    fn separates_identity_expiry_and_limits() {
        let mut d = WebDialog::default();
        d.key = Some(1);
        d.last = Some(Instant::now());
        let msgs = [
            ChatMessage::system("用户手册"),
            ChatMessage::user("北京天气"),
            ChatMessage::assistant("晴"),
            ChatMessage::user("后天呢"),
        ];
        let tools = [json!({"name":"local_device"})];
        d.deepseek = Some(("session".into(), 7));
        // 只有会话标识、没有确认初始化成功时不能续聊，必须完整携带。
        let (unprimed, resume) = d.prepare(1, &msgs, &tools, DYNAMIC);
        assert!(!resume);
        assert!(unprimed.contains("用户手册") && unprimed.contains("local_device"));
        assert!(d.deepseek.is_none() && !d.primed);
        d.deepseek = Some(("session".into(), 7));
        d.primed = true;
        let (resumed, resume) = d.prepare(1, &msgs, &tools, DYNAMIC);
        assert!(resume);
        assert!(
            resumed.contains("后天呢")
                && !resumed.contains("北京天气")
                && !resumed.contains("用户手册")
        );
        let stats = d.last_route.unwrap();
        assert_eq!((stats.mode, stats.manual, stats.tools), ("resume", false, 0));
        d.count = 12;
        let (prompt, _) = d.prepare(1, &msgs, &tools, DYNAMIC);
        assert!(prompt.contains("北京天气") && prompt.contains("晴") && prompt.contains("后天呢"));
        assert!(prompt.contains("用户手册") && prompt.contains("local_device"));
        assert!(d.deepseek.is_none() && d.count == 0);
        assert_eq!(d.last_route.unwrap().mode, "rollover");
        d.key = Some(1);
        d.last = Some(Instant::now());
        d.count = 12;
        assert!(!d.prepare(2, &msgs, &tools, DYNAMIC).0.contains("北京天气"));
        d.key = Some(1);
        d.count = 1;
        d.last = Some(Instant::now() - Duration::from_secs(601));
        assert!(!d.prepare(1, &msgs, &tools, DYNAMIC).0.contains("北京天气"));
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
        let (first, resume) = d.prepare(7, &msgs, &tools, DYNAMIC);
        assert!(!resume && first.contains("用户手册内容") && first.contains("local_device"));
        assert!(!first.contains("第一问"));
        let stats = d.last_route.unwrap();
        assert_eq!(stats.mode, "new");
        assert!(stats.manual && stats.tools == 1 && !stats.replay);
        // 首轮成功且拿到服务端会话标识：下一轮才允许省略。
        d.doubao = Some("conv-1".into());
        d.finish_success(7, false);
        assert!(d.primed);
        let (resumed, resume) = d.prepare(7, &msgs, &tools, DYNAMIC);
        assert!(resume);
        assert!(resumed.contains("第二问") && resumed.contains("当前本机时间"));
        assert!(
            !resumed.contains("用户手册内容")
                && !resumed.contains("local_device")
                && !resumed.contains("历史回答")
        );
        assert!(resumed.len() < first.len() / 2);
        let stats = d.last_route.unwrap();
        assert_eq!(stats.mode, "resume");
        assert!(!stats.manual && stats.tools == 0);
        // 服务端替换成另一条会话：本次只发了增量上下文，下一轮必须完整重发。
        d.doubao = Some("conv-2".into());
        d.finish_success(7, true);
        assert!(!d.primed && d.doubao.is_none());
        let (rebuilt, resume) = d.prepare(7, &msgs, &tools, DYNAMIC);
        assert!(!resume);
        assert!(rebuilt.contains("用户手册内容") && rebuilt.contains("local_device"));
        assert!(rebuilt.contains("第一问") && rebuilt.contains("历史回答"));
        let stats = d.last_route.unwrap();
        assert_eq!(stats.mode, "fallback");
        assert!(stats.manual && stats.tools == 1 && stats.replay);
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
        let (prompt, resume) = d.prepare(9, &msgs, &tools, DYNAMIC);
        assert!(!resume);
        assert!(
            prompt.contains("用户手册")
                && prompt.contains("local_device")
                && prompt.contains("音量已调整")
                && prompt.contains("把音量调到 5")
        );
        assert_eq!(d.last_route.unwrap().mode, "fallback");
        // 正常续聊的工具轮沿用同一会话，只发工具结果。
        d.doubao = Some("conv-3".into());
        d.finish_success(9, false);
        let (follow, resume) = d.prepare(9, &msgs, &tools, DYNAMIC);
        assert!(resume);
        assert!(
            follow.contains("音量已调整")
                && !follow.contains("用户手册")
                && !follow.contains("local_device")
                && !follow.contains("把音量调到 5")
        );
        assert_eq!(d.last_route.unwrap().mode, "resume");
    }

    #[test]
    fn cooldown_remaining_reports_active_limit() {
        let mut d = WebDialog::default();
        assert_eq!(d.cooldown_remaining_ms(), 0);
        d.cooldown[0] = Some((1, Instant::now() + Duration::from_secs(60)));
        let left = d.cooldown_remaining_ms();
        assert!(left > 55_000 && left <= 60_000, "left={left}");
        d.cooldown[0] = Some((1, Instant::now() - Duration::from_secs(1)));
        assert_eq!(d.cooldown_remaining_ms(), 0);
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

    #[test]
    fn only_session_errors_are_retried_with_full_context() {
        assert!(retryable_session_error(
            "豆包接口错误（718013001）：预分配会话位置信息失败",
            true
        ));
        assert!(!retryable_session_error(
            "豆包登录已过期或 Cookie 无效，请重新扫码登录或更新 Cookie",
            true
        ));
        assert!(!retryable_session_error("网页模型请求过于频繁（HTTP 429）", true));
        assert!(!retryable_session_error("请求超时：timed out", true));
        assert!(!retryable_session_error("豆包没有返回内容", true));
        assert!(retryable_session_error("DeepSeek 会话不存在", false));
        assert!(retryable_session_error("DeepSeek completion HTTP 400", false));
        assert!(!retryable_session_error("DeepSeek 登录已失效", false));
    }

    fn primed_dialog() -> WebDialog {
        let mut d = WebDialog::default();
        d.key = Some(7);
        d.last = Some(Instant::now());
        d.count = 1;
        d.doubao = Some("conv-1".into());
        d.primed = true;
        d
    }

    fn resume_messages() -> Vec<ChatMessage> {
        vec![
            ChatMessage::system("用户手册"),
            ChatMessage::user("旧问题"),
            ChatMessage::assistant("旧回答"),
            ChatMessage::user("新问题"),
        ]
    }

    #[test]
    fn stale_session_retries_once_with_manual_and_tools() {
        let tools = [json!({"name":"local_device"})];
        let msgs = resume_messages();
        let mut d = primed_dialog();
        let mut calls = 0usize;
        let mut seen: Vec<String> = Vec::new();
        let mut call = |prompt: &str,
                        send: &mut dyn FnMut(&str) -> bool,
                        doubao: &mut Option<String>,
                        _deepseek: &mut Option<(String, u64)>,
                        _replaced: &mut bool|
         -> Result<String, String> {
            calls += 1;
            seen.push(prompt.to_string());
            if calls == 1 {
                assert!(prompt.contains("新问题") && !prompt.contains("用户手册"));
                assert!(!prompt.contains("local_device"));
                return Err("豆包接口错误（718013001）：预分配会话位置信息失败".into());
            }
            assert!(prompt.contains("用户手册") && prompt.contains("local_device"));
            assert!(prompt.contains("旧问题") && prompt.contains("新问题"));
            *doubao = Some("conv-2".into());
            assert!(send("恢复成功"));
            Ok("恢复成功".into())
        };
        let mut out = String::new();
        let res = d.request_with(
            7,
            0,
            &mut call,
            DYNAMIC,
            &msgs,
            &tools,
            &mut |s| {
                out.push_str(s);
                true
            },
        );
        assert_eq!(res.as_deref(), Ok("恢复成功"));
        assert_eq!(calls, 2);
        assert_eq!(out, "恢复成功");
        assert_eq!(seen.len(), 2);
        let stats = d.last_route.unwrap();
        assert_eq!(stats.mode, "recovered");
        assert!(stats.manual && stats.tools == 1 && stats.replay);
        assert!(d.primed);
        assert_eq!(d.doubao.as_deref(), Some("conv-2"));
    }

    #[test]
    fn early_replacement_retries_before_any_output() {
        let tools = [json!({"name":"local_device"})];
        let msgs = resume_messages();
        let mut d = primed_dialog();
        let mut calls = 0usize;
        let mut call = |prompt: &str,
                        send: &mut dyn FnMut(&str) -> bool,
                        doubao: &mut Option<String>,
                        _deepseek: &mut Option<(String, u64)>,
                        replaced: &mut bool|
         -> Result<String, String> {
            calls += 1;
            if calls == 1 {
                assert!(prompt.contains("新问题") && !prompt.contains("local_device"));
                *doubao = None;
                *replaced = true;
                return Ok(String::new());
            }
            assert!(prompt.contains("用户手册") && prompt.contains("local_device"));
            *doubao = Some("conv-3".into());
            assert!(send("好的"));
            Ok("好的".into())
        };
        let mut out: Vec<String> = Vec::new();
        let res = d.request_with(
            7,
            0,
            &mut call,
            DYNAMIC,
            &msgs,
            &tools,
            &mut |s| {
                out.push(s.to_string());
                true
            },
        );
        assert_eq!(res.as_deref(), Ok("好的"));
        assert_eq!(calls, 2);
        assert_eq!(out, ["好的"]);
        assert_eq!(d.last_route.unwrap().mode, "recovered");
        assert_eq!(d.doubao.as_deref(), Some("conv-3"));
    }

    #[test]
    fn session_failure_after_output_never_retries() {
        let tools = [json!({"name":"local_device"})];
        let msgs = resume_messages();
        let mut d = primed_dialog();
        let mut calls = 0usize;
        let mut call = |_prompt: &str,
                        send: &mut dyn FnMut(&str) -> bool,
                        _doubao: &mut Option<String>,
                        _deepseek: &mut Option<(String, u64)>,
                        _replaced: &mut bool|
         -> Result<String, String> {
            calls += 1;
            assert!(send("已经说过的话"));
            Err("豆包接口错误（718013001）：预分配会话位置信息失败".into())
        };
        let res = d.request_with(
            7,
            0,
            &mut call,
            DYNAMIC,
            &msgs,
            &tools,
            &mut |_| true,
        );
        assert!(res.is_err());
        assert_eq!(calls, 1);
        assert!(d.doubao.is_none() && !d.primed);
        assert_eq!(d.last_route.unwrap().mode, "resume");
    }

    #[test]
    fn auth_and_limit_errors_do_not_retry() {
        let tools = [json!({"name":"local_device"})];
        let msgs = resume_messages();
        for err in [
            "豆包登录已过期或 Cookie 无效，请重新扫码登录或更新 Cookie",
            "网页模型请求过于频繁（HTTP 429），请稍后再试",
        ] {
            let mut d = primed_dialog();
            let mut calls = 0usize;
            let res = {
                let mut call = |_prompt: &str,
                                _send: &mut dyn FnMut(&str) -> bool,
                                _doubao: &mut Option<String>,
                                _deepseek: &mut Option<(String, u64)>,
                                _replaced: &mut bool|
                 -> Result<String, String> {
                    calls += 1;
                    Err(err.to_string())
                };
                d.request_with(
                    7,
                    0,
                    &mut call,
                    DYNAMIC,
                    &msgs,
                    &tools,
                    &mut |_| true,
                )
            };
            assert!(res.is_err());
            assert_eq!(calls, 1, "{err}");
        }
    }

    #[test]
    fn late_replacement_marks_session_unprimed_for_next_turn() {
        let tools = [json!({"name":"local_device"})];
        let msgs = resume_messages();
        let mut d = primed_dialog();
        let mut calls = 0usize;
        let mut call = |prompt: &str,
                        send: &mut dyn FnMut(&str) -> bool,
                        doubao: &mut Option<String>,
                        _deepseek: &mut Option<(String, u64)>,
                        replaced: &mut bool|
         -> Result<String, String> {
            calls += 1;
            if calls == 1 {
                assert!(!prompt.contains("local_device"));
                *doubao = None;
                *replaced = true;
                assert!(send("迟到的回答"));
                return Ok("迟到的回答".into());
            }
            assert!(prompt.contains("用户手册") && prompt.contains("local_device"));
            *doubao = Some("conv-4".into());
            Ok("新一轮".into())
        };
        let res = d.request_with(
            7,
            0,
            &mut call,
            DYNAMIC,
            &msgs,
            &tools,
            &mut |_| true,
        );
        assert_eq!(res.as_deref(), Ok("迟到的回答"));
        assert_eq!(d.last_route.unwrap().mode, "replaced");
        assert!(!d.primed && d.doubao.is_none());
        let res2 = d.request_with(
            7,
            0,
            &mut call,
            DYNAMIC,
            &msgs,
            &tools,
            &mut |_| true,
        );
        assert_eq!(res2.as_deref(), Ok("新一轮"));
        assert_eq!(calls, 2);
        assert_eq!(d.last_route.unwrap().mode, "fallback");
        assert!(d.last_route.unwrap().manual);
        assert!(d.primed);
    }
}
