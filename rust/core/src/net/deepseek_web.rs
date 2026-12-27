//! DeepSeek 网页版 LLM（逆向，实验性）。
//!
//! 独立实现，协议对照来源：
//! - `yeeqen00111/DS-Direct-Proxy`（MIT）：会话创建、PoW 头、completion 请求体、
//!   JSON-Patch 风格 SSE 的 5 种形态；
//! - `shaohuahuawww/deepseek-pow`（MIT）：`DeepSeekHashV1` 算法说明与可验证哈希；
//! - `Fly143/deepseek-free-api`（无 LICENSE，仅查看字段与错误形态，未复制代码）。
//!
//! 凭证是 DeepSeek 网页 `localStorage.userToken` 的 `.value`，作为 Bearer Token
//! 使用；不依赖浏览器。PoW 每个 challenge 一次性使用，过期时间约 300 秒。
//! 该通道与官方 API Key 通道互不影响，用户可在设置里自由切换。

use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use base64::Engine as _;
use serde_json::{json, Value};

use crate::net::http;

const BASE_URL: &str = "https://chat.deepseek.com";

#[cfg(test)]
thread_local! {
    static TEST_API_BASE: std::cell::RefCell<Option<String>> = const { std::cell::RefCell::new(None) };
}

fn api_base() -> std::borrow::Cow<'static, str> {
    #[cfg(test)]
    if let Some(s) = TEST_API_BASE.with(|t| t.borrow().clone()) {
        return std::borrow::Cow::Owned(s);
    }
    std::borrow::Cow::Borrowed(BASE_URL)
}

#[cfg(test)]
pub(crate) fn set_test_api_base(url: Option<String>) {
    TEST_API_BASE.with(|t| *t.borrow_mut() = url);
}
const TARGET_PATH: &str = "/api/v0/chat/completion";
const CLIENT_VERSION: &str = "2.4.2";
const USER_AGENT: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36";
const DEEPSEEK_AUTH_INVALID: &str = "DeepSeek 登录 Token 已失效，请在设置里重新粘贴 userToken";

// ───────────────────────── DeepSeekHashV1 ─────────────────────────
// SHA3-256 变体：Keccak-f[1600] 跳过第 0 轮，只执行第 1..23 轮（共 23 轮）。
// 其余参数与 SHA3-256 相同：rate=136、domain=0x06、末位补 0x80、输出 32 字节。

const RC: [u64; 24] = [
    0x0000_0000_0000_0001, 0x0000_0000_0000_8082, 0x8000_0000_0000_808a, 0x8000_0000_8000_8000,
    0x0000_0000_0000_808b, 0x0000_0000_8000_0001, 0x8000_0000_8000_8081, 0x8000_0000_0000_8009,
    0x0000_0000_0000_008a, 0x0000_0000_0000_0088, 0x0000_0000_8000_8009, 0x0000_0000_8000_000a,
    0x0000_0000_8000_808b, 0x8000_0000_0000_008b, 0x8000_0000_0000_8089, 0x8000_0000_0000_8003,
    0x8000_0000_0000_8002, 0x8000_0000_0000_0080, 0x0000_0000_0000_800a, 0x8000_0000_8000_000a,
    0x8000_0000_8000_8081, 0x8000_0000_0000_8080, 0x0000_0000_8000_0001, 0x8000_0000_8000_8008,
];

/// 标准 Keccak rho 旋转量，下标为 x + 5*y。
const RHO: [u32; 25] = [
    0, 1, 62, 28, 27,
    36, 44, 6, 55, 20,
    3, 10, 43, 25, 39,
    41, 45, 15, 21, 8,
    18, 2, 61, 56, 14,
];

fn keccak_f23(a: &mut [u64; 25]) {
    let mut b = [0u64; 25];
    for round in 1..24 {
        let mut c = [0u64; 5];
        for x in 0..5 {
            c[x] = a[x] ^ a[x + 5] ^ a[x + 10] ^ a[x + 15] ^ a[x + 20];
        }
        let mut d = [0u64; 5];
        for x in 0..5 {
            d[x] = c[(x + 4) % 5] ^ c[(x + 1) % 5].rotate_left(1);
        }
        for y in 0..5 {
            for x in 0..5 {
                a[x + 5 * y] ^= d[x];
            }
        }
        // rho + pi：B[y, 2x+3y] = rot(A[x, y], rho[x, y])
        for y in 0..5 {
            for x in 0..5 {
                let idx = x + 5 * y;
                let nx = y;
                let ny = (2 * x + 3 * y) % 5;
                b[nx + 5 * ny] = a[idx].rotate_left(RHO[idx]);
            }
        }
        // chi
        for y in 0..5 {
            for x in 0..5 {
                a[x + 5 * y] = b[x + 5 * y]
                    ^ ((!b[(x + 1) % 5 + 5 * y]) & b[(x + 2) % 5 + 5 * y]);
            }
        }
        a[0] ^= RC[round];
    }
}

fn absorb_block(state: &mut [u64; 25], block: &[u8]) {
    for i in 0..block.len() {
        state[i / 8] ^= (block[i] as u64) << ((i % 8) * 8);
    }
}

/// DeepSeekHashV1：用于网页版 PoW 的自定义哈希。
pub fn deepseek_hash_v1(data: &[u8]) -> [u8; 32] {
    const RATE: usize = 136;
    let mut state = [0u64; 25];
    let mut chunks = data.chunks_exact(RATE);
    for block in &mut chunks {
        absorb_block(&mut state, block);
        keccak_f23(&mut state);
    }
    let rem = chunks.remainder();
    let mut buf = [0u8; RATE];
    buf[..rem.len()].copy_from_slice(rem);
    buf[rem.len()] = 0x06;
    buf[RATE - 1] |= 0x80;
    absorb_block(&mut state, &buf);
    keccak_f23(&mut state);

    let mut out = [0u8; 32];
    for i in 0..4 {
        out[i * 8..i * 8 + 8].copy_from_slice(&state[i].to_le_bytes());
    }
    out
}

fn hex_to_32(s: &str) -> Option<[u8; 32]> {
    let s = s.trim();
    if s.len() != 64 {
        return None;
    }
    let mut out = [0u8; 32];
    for i in 0..32 {
        out[i] = u8::from_str_radix(&s[i * 2..i * 2 + 2], 16).ok()?;
    }
    Some(out)
}

/// 求 nonce：`hash(prefix + decimal(nonce)) == challenge`。
fn solve_pow(challenge_hex: &str, salt: &str, expire_at: i64, difficulty: u64) -> Result<u64, String> {
    let target = hex_to_32(challenge_hex).ok_or_else(|| "DeepSeek PoW challenge 格式无效".to_string())?;
    let limit = difficulty.min(10_000_000).max(1);
    let prefix = format!("{}_{}_", salt.trim(), expire_at);
    let mut input = Vec::with_capacity(prefix.len() + 20);
    for nonce in 0..limit {
        input.clear();
        input.extend_from_slice(prefix.as_bytes());
        input.extend_from_slice(nonce.to_string().as_bytes());
        if deepseek_hash_v1(&input) == target {
            return Ok(nonce);
        }
    }
    Err("DeepSeek PoW 在限定次数内没有找到解".to_string())
}

fn pow_header(challenge: &Value, target_path: &str) -> Result<String, String> {
    let algorithm = challenge.get("algorithm").and_then(|x| x.as_str()).unwrap_or("DeepSeekHashV1");
    let challenge_hex = challenge.get("challenge").and_then(|x| x.as_str()).unwrap_or("");
    let salt = challenge.get("salt").and_then(|x| x.as_str()).unwrap_or("");
    let expire_at = challenge.get("expire_at").and_then(|x| x.as_i64()).unwrap_or(0);
    let difficulty = challenge.get("difficulty").and_then(|x| x.as_u64()).unwrap_or(0);
    let signature = challenge.get("signature").and_then(|x| x.as_str()).unwrap_or("");
    if challenge_hex.is_empty() || salt.is_empty() || expire_at == 0 {
        return Err("DeepSeek PoW challenge 缺字段（challenge/salt/expire_at）".to_string());
    }
    let answer = solve_pow(challenge_hex, salt, expire_at, difficulty)?;
    let body = json!({
        "algorithm": algorithm,
        "challenge": challenge_hex,
        "salt": salt,
        "answer": answer,
        "signature": signature,
        "target_path": target_path
    });
    Ok(base64::engine::general_purpose::STANDARD.encode(body.to_string().as_bytes()))
}

// ───────────────────────── HTTP ─────────────────────────

fn headers(token: &str, extra: &[(&'static str, String)]) -> Vec<(&'static str, String)> {
    let base = api_base();
    let mut h: Vec<(&'static str, String)> = vec![
        ("Accept", "application/json".to_string()),
        ("Content-Type", "application/json".to_string()),
        ("Origin", base.to_string()),
        ("Referer", format!("{}/", base)),
        ("User-Agent", USER_AGENT.to_string()),
        ("Authorization", format!("Bearer {}", token.trim())),
        ("x-client-version", CLIENT_VERSION.to_string()),
        ("x-client-platform", "web".to_string()),
        ("x-client-locale", "zh_CN".to_string()),
        ("x-client-timezone-offset", "28800".to_string()),
        ("x-client-bundle-id", "com.deepseek.chat".to_string()),
    ];
    for (k, v) in extra {
        if let Some(pos) = h.iter().position(|(hk, _)| hk.eq_ignore_ascii_case(k)) {
            h[pos].1 = v.clone();
        } else {
            h.push((k, v.clone()));
        }
    }
    h
}

fn post_json(path: &str, token: &str, body: &Value, timeout_ms: u64) -> Result<Value, String> {
    post_json_with(path, token, body, &[], timeout_ms, true)
}

fn post_json_with(
    path: &str,
    token: &str,
    body: &Value,
    extra: &[(&'static str, String)],
    timeout_ms: u64,
    check_biz: bool,
) -> Result<Value, String> {
    let url = format!("{}{}", api_base(), path);
    let payload = serde_json::to_vec(body).map_err(|e| format!("DeepSeek 请求序列化失败：{}", e))?;
    let h = headers(token, extra);
    let resp = http::post_json(&url, &h, &payload, timeout_ms.max(15_000))?;
    let text = resp.text();
    if resp.status == 401 || resp.status == 403 {
        return Err(DEEPSEEK_AUTH_INVALID.to_string());
    }
    if !(200..300).contains(&resp.status) {
        let msg = shorten(&text);
        return Err(format!("DeepSeek HTTP {}：{}", resp.status, msg));
    }
    let v: Value = serde_json::from_str(&text).map_err(|_| format!("DeepSeek 返回非 JSON：{}", shorten(&text)))?;
    if check_biz {
        check_api_error(&v)?;
    }
    Ok(v)
}

fn check_api_error(v: &Value) -> Result<(), String> {
    let code = v.get("code").and_then(|x| x.as_i64()).unwrap_or(0);
    let data = v.get("data");
    let biz_code = data.and_then(|d| d.get("biz_code")).and_then(|x| x.as_i64()).unwrap_or(0);
    if code != 0 || biz_code != 0 {
        let msg = v
            .get("msg")
            .and_then(|x| x.as_str())
            .or_else(|| data.and_then(|d| d.get("biz_msg")).and_then(|x| x.as_str()))
            .or_else(|| v.get("message").and_then(|x| x.as_str()))
            .unwrap_or("接口错误");
        if code == 40003 || code == 401 || code == 403 || code == 40301 || biz_code == 40301 {
            return Err(DEEPSEEK_AUTH_INVALID.to_string());
        }
        return Err(format!("DeepSeek 接口错误（code={} biz_code={}）：{}", code, biz_code, msg));
    }
    Ok(())
}

fn biz_data(v: &Value) -> Option<&Value> {
    v.pointer("/data/biz_data")
}

fn new_session(token: &str, timeout_ms: u64) -> Result<String, String> {
    let v = post_json("/api/v0/chat_session/create", token, &json!({}), timeout_ms)?;
    let biz = biz_data(&v).ok_or_else(|| "DeepSeek 创建会话响应缺少 biz_data".to_string())?;
    let id = biz
        .pointer("/chat_session/id")
        .and_then(|x| x.as_str())
        .or_else(|| biz.get("id").and_then(|x| x.as_str()))
        .unwrap_or("")
        .trim();
    if id.is_empty() {
        return Err("DeepSeek 创建会话没有返回 chat_session_id".to_string());
    }
    Ok(id.to_string())
}

fn new_pow_challenge(token: &str, target_path: &str, timeout_ms: u64) -> Result<Value, String> {
    let v = post_json(
        "/api/v0/chat/create_pow_challenge",
        token,
        &json!({ "target_path": target_path }),
        timeout_ms,
    )?;
    biz_data(&v)
        .and_then(|b| b.get("challenge"))
        .cloned()
        .ok_or_else(|| "DeepSeek PoW 响应缺少 challenge".to_string())
}

// ───────────────────────── SSE 解析 ─────────────────────────

fn shorten(s: &str) -> String {
    let t = s.trim().replace(['\r', '\n'], " ");
    if t.chars().count() <= 180 {
        return t;
    }
    t.chars().take(180).collect::<String>() + "…"
}

fn at_mut<'a>(root: &'a mut Value, path: &str) -> Option<&'a mut Value> {
    let mut cur = root;
    for seg in path.split('/').filter(|s| !s.is_empty()) {
        if let Ok(raw) = seg.parse::<isize>() {
            let len = cur.as_array().map(|a| a.len()).unwrap_or(0) as isize;
            let idx = if raw < 0 { len + raw } else { raw };
            if idx < 0 {
                return None;
            }
            cur = cur.as_array_mut()?.get_mut(idx as usize)?;
        } else {
            cur = cur.as_object_mut()?.get_mut(seg)?;
        }
    }
    Some(cur)
}

/// SET / REPLACE：覆盖路径值；对象末级键不存在时补建，数组按下标替换。
fn set_value(root: &mut Value, path: &str, v: &Value) {
    let segs: Vec<&str> = path.split('/').filter(|s| !s.is_empty()).collect();
    let Some((last, parents)) = segs.split_last() else {
        *root = v.clone();
        return;
    };
    let mut cur = root;
    for seg in parents {
        if let Ok(raw) = seg.parse::<isize>() {
            let Some(arr) = cur.as_array_mut() else { return };
            let len = arr.len() as isize;
            let idx = if raw < 0 { len + raw } else { raw };
            if idx < 0 || idx as usize >= arr.len() {
                return;
            }
            cur = &mut arr[idx as usize];
        } else {
            let Some(obj) = cur.as_object_mut() else { return };
            if !obj.contains_key(*seg) {
                obj.insert((*seg).to_string(), Value::Object(serde_json::Map::new()));
            }
            let Some(next) = obj.get_mut(*seg) else { return };
            cur = next;
        }
    }
    if let Ok(raw) = last.parse::<isize>() {
        let Some(arr) = cur.as_array_mut() else { return };
        let len = arr.len() as isize;
        let idx = if raw < 0 { len + raw } else { raw };
        if idx < 0 || idx as usize >= arr.len() {
            return;
        }
        arr[idx as usize] = v.clone();
    } else if let Some(obj) = cur.as_object_mut() {
        obj.insert((*last).to_string(), v.clone());
    }
}

fn apply_append_value(target: &mut Value, v: &Value) {
    match v {
        Value::String(add) => match target {
            Value::String(s) => s.push_str(add),
            Value::Null => *target = Value::String(add.clone()),
            Value::Array(a) => a.push(Value::String(add.clone())),
            _ => {}
        },
        Value::Array(add) => match target {
            Value::Array(a) => a.extend(add.iter().cloned()),
            Value::Null => *target = Value::Array(add.clone()),
            _ => {}
        },
        other => {
            if target.is_null() {
                *target = other.clone();
            } else if let Value::Array(a) = target {
                a.push(other.clone());
            }
        }
    }
}

fn apply_patch(state: &mut Value, path: &str, op: &str, v: &Value, root_path: Option<&str>) {
    match op.to_ascii_uppercase().as_str() {
        "APPEND" => {
            if let Some(target) = at_mut(state, path) {
                apply_append_value(target, v);
            } else if path == "response/fragments" && v.is_array() {
                // 极少见：状态里还没有 fragments 数组，直接补出来。
                let arr = state
                    .as_object_mut()
                    .and_then(|o| o.get_mut("response"))
                    .and_then(|r| r.as_object_mut());
                if let Some(r) = arr {
                    r.insert("fragments".into(), v.clone());
                }
            }
        }
        "SET" | "REPLACE" => set_value(state, path, v),
        "BATCH" => {
            if let Some(items) = v.as_array() {
                // 子项路径相对于本次 patch 的 p；p 为空时退回调用方给的根路径。
                let base = if !path.is_empty() {
                    path
                } else {
                    root_path.unwrap_or("response")
                };
                for item in items {
                    let Some(p) = item.get("p").and_then(|x| x.as_str()) else { continue };
                    let Some(iv) = item.get("v") else { continue };
                    // 2026-12 实际抓包：BATCH 子项省略 o 时语义为 SET（如 fragments 整体替换、
                    // accumulated_token_usage 覆盖），按 APPEND 会丢更新。
                    let iop = item.get("o").and_then(|x| x.as_str()).unwrap_or("SET");
                    let full = if p.starts_with("response/") || p == "response" {
                        p.to_string()
                    } else {
                        format!("{}/{}", base.trim_end_matches('/'), p)
                    };
                    apply_patch(state, &full, iop, iv, root_path);
                }
            }
        }
        _ => {}
    }
}

#[derive(Default)]
struct DeepseekParser {
    response_id: Option<u64>,
    state: Value,
    has_state: bool,
    emitted: String,
    delta: String,
    legacy_answer: String,
    legacy_mode: String,
    last_path: String,
    event: String,
    error: Option<String>,
    finished: bool,
    raw: String,
}

/// 去掉 DeepSeek 联网搜索插入在正文里的 `[citation:1][citation:3]` 角标，
/// 否则流式 TTS 会把「citation 1」念出来。末尾尚未闭合的半截角标先扣住不发，
/// 等下一块补齐后再判断，避免把 `[citation:` 当成正文播出去。
fn strip_citations(s: &str) -> String {
    const TAG: &str = "[citation:";
    let mut out = String::with_capacity(s.len());
    let mut rest = s;
    while let Some(pos) = rest.find(TAG) {
        out.push_str(&rest[..pos]);
        let after = &rest[pos + TAG.len()..];
        if let Some(end) = after.find(']') {
            let inner = &after[..end];
            if !inner.is_empty()
                && inner
                    .chars()
                    .all(|c| c.is_ascii_digit() || c == ',' || c == ' ')
            {
                rest = &after[end + 1..];
                continue;
            }
        }
        out.push_str(TAG);
        rest = after;
    }
    out.push_str(rest);
    if let Some(pos) = out.rfind('[') {
        let tail = &out[pos + 1..];
        if !tail.contains(']')
            && (TAG[1..].starts_with(tail) || tail.starts_with(&TAG[1..]))
        {
            out.truncate(pos);
        }
    }
    out
}

impl DeepseekParser {
    fn current_text(&self) -> String {
        if self.has_state {
            if let Some(fragments) = self
                .state
                .pointer("/response/fragments")
                .and_then(|x| x.as_array())
            {
                let mut out = String::new();
                for f in fragments {
                    // 只把 RESPONSE 片段当正文：THINK 是思考过程，SEARCH 是「搜索到 N 个网页」
                    // 之类的状态块，都不能念给用户。
                    let ty = f.get("type").and_then(|x| x.as_str()).unwrap_or("");
                    if !ty.is_empty() && !ty.eq_ignore_ascii_case("RESPONSE") {
                        continue;
                    }
                    if let Some(c) = f.get("content").and_then(|x| x.as_str()) {
                        out.push_str(&strip_citations(c));
                    }
                }
                if !out.is_empty() {
                    return out;
                }
            }
            if let Some(c) = self
                .state
                .pointer("/response/content")
                .and_then(|x| x.as_str())
            {
                if !c.is_empty() {
                    return strip_citations(c);
                }
            }
        }
        strip_citations(&self.legacy_answer)
    }

    fn emit_if_new(&mut self) {
        let cur = self.current_text();
        if cur.is_empty() {
            return;
        }
        if let Some(suffix) = cur.strip_prefix(self.emitted.as_str()) {
            if !suffix.is_empty() {
                self.delta.push_str(suffix);
                self.emitted = cur;
            }
        } else if self.emitted.is_empty() {
            self.emitted = cur;
            self.delta.push_str(&self.emitted);
        }
    }

    fn set_error(&mut self, msg: impl Into<String>) {
        self.error = Some(msg.into());
        self.finished = true;
    }

    fn handle_state_chunk(&mut self, obj: &Value) {
        if let Some(v) = obj.get("v") {
            if v.get("response").is_some() {
                self.state = v.clone();
                self.has_state = true;
                self.emit_if_new();
                return;
            }
        }
        let path = obj.get("p").and_then(|x| x.as_str()).unwrap_or("");
        // 缺省 o 时：带 p 的块是 SET（例：{"p":"response/fragments","v":[新片段数组]}），
        // 不带 p 的裸块是续写增量（另见下方处理）。
        let op = obj.get("o").and_then(|x| x.as_str()).unwrap_or(if path.is_empty() { "" } else { "SET" });
        if !path.is_empty() {
            self.last_path = path.to_string();
        }
        let Some(v) = obj.get("v") else { return };

        // 新协议（2026-12）：正文后续增量是裸 `{"v":"..."}`，既没有 p 也没有 o，
        // 语义是追加到最后一次显式更新的正文路径（如 response/fragments/-1/content）。
        // 早期实现忽略了这类块，导致只有首块快照/首个 APPEND 能显示，回复被截断。
        if path.is_empty() && op.is_empty() {
            if v.is_string() {
                if self.has_state {
                    if !self.last_path.is_empty() && self.last_path.ends_with("/content") {
                        let last = self.last_path.clone();
                        apply_patch(&mut self.state, &last, "APPEND", v, Some("response"));
                        self.emit_if_new();
                    }
                } else if self.legacy_mode == "content" {
                    if let Some(s) = v.as_str() {
                        self.legacy_answer.push_str(s);
                        self.emit_if_new();
                    }
                }
                return;
            }
            // 搜索等阶段也会发裸数组：对上次路径做一组子 patch
            // （例 {"v":[{"p":"status","v":"FINISHED"},{"p":"content","v":"..."}]}）。
            if v.is_array() && self.has_state && !self.last_path.is_empty() {
                let last = self.last_path.clone();
                apply_patch(&mut self.state, &last, "BATCH", v, Some(&last));
                self.emit_if_new();
                return;
            }
        }

        // 旧协议：response/content 与 thinking_content；无 p 的续块归属上一次路径。
        if !self.has_state {
            if path == "response/content" || path == "response/thinking_content" {
                self.legacy_mode = if path.ends_with("thinking_content") {
                    "thinking".to_string()
                } else {
                    "content".to_string()
                };
                if self.legacy_mode == "content" {
                    if let Some(s) = v.as_str() {
                        self.legacy_answer.push_str(s);
                        self.emit_if_new();
                    }
                }
                return;
            }
            if path.is_empty() && op.eq_ignore_ascii_case("APPEND") {
                if let Some(s) = v.as_str() {
                    if self.legacy_mode == "content" {
                        self.legacy_answer.push_str(s);
                        self.emit_if_new();
                    }
                }
                return;
            }
        }

        let path = if path.is_empty() {
            self.last_path.clone()
        } else {
            path.to_string()
        };
        if !path.is_empty() {
            apply_patch(&mut self.state, &path, op, v, Some("response"));
            self.emit_if_new();
        }
    }

    fn feed(&mut self, line: &str) -> String {
        self.delta.clear();
        if line.is_empty() {
            self.event.clear();
            return String::new();
        }
        if let Some(ev) = line.strip_prefix("event:") {
            self.event = ev.trim().to_string();
            return String::new();
        }
        let Some(data) = line.strip_prefix("data:") else {
            return String::new();
        };
        let data = data.trim();
        if data.is_empty() || data == "[DONE]" {
            if data == "[DONE]" {
                self.finished = true;
            }
            return String::new();
        }
        if self.raw.len() < 4096 {
            self.raw.push_str(data);
            self.raw.push('\n');
        }
        let Ok(obj) = serde_json::from_str::<Value>(data) else {
            return String::new();
        };
        self.handle_value(&obj);
        std::mem::take(&mut self.delta)
    }

    fn handle_value(&mut self, obj: &Value) {
        if self.finished {
            return;
        }
        let ev = self.event.to_ascii_lowercase();
        if let Some(id) = obj.get("response_message_id")
            .or_else(|| obj.pointer("/v/response/message_id"))
            .and_then(|id| id.as_u64().or_else(|| id.as_str()?.parse().ok()))
            .filter(|id| *id > 0)
        {
            self.response_id = Some(id);
        }
        if ev == "toast" {
            let msg = obj
                .get("msg")
                .or_else(|| obj.get("message"))
                .and_then(|x| x.as_str())
                .unwrap_or("DeepSeek 提示");
            self.set_error(msg.to_string());
            return;
        }
        if ev == "error" {
            let msg = obj
                .get("msg")
                .or_else(|| obj.get("message"))
                .and_then(|x| x.as_str())
                .unwrap_or("DeepSeek 返回错误事件");
            self.set_error(msg.to_string());
            return;
        }
        if let Err(e) = check_api_error(obj) {
            self.set_error(e);
            return;
        }
        if obj.get("p").and_then(|x| x.as_str()) == Some("response/status")
            && obj.get("v").and_then(|x| x.as_str()) == Some("FINISHED")
        {
            self.finished = true;
        }
        if obj.get("p").and_then(|x| x.as_str()) == Some("response/quasi_status")
            && obj.get("v").and_then(|x| x.as_str()) == Some("FINISHED")
        {
            self.finished = true;
        }
        // quick/放弃状态也可能是结束。
        if obj.get("p").and_then(|x| x.as_str()) == Some("response/quasi_status")
            && obj.get("v").and_then(|x| x.as_str()) == Some("ABORTED")
        {
            self.response_id = None;
            self.finished = true;
            return;
        }
        self.handle_state_chunk(obj);
    }
}

fn stream_loop(parser: &mut DeepseekParser, line: &str, sink: &mut dyn FnMut(&str) -> bool) -> bool {
    let delta = parser.feed(line);
    if !delta.is_empty() && !sink(&delta) {
        return false;
    }
    parser.error.is_none() && !parser.finished
}

/// 规范化登录 Token：支持直接粘贴 value、整段 `{"value":"..."}` JSON、带引号字符串或 `Bearer ...`。
fn normalize_token(raw: &str) -> String {
    let mut s = raw.trim().to_string();
    if s.is_empty() {
        return String::new();
    }
    for _ in 0..3 {
        if s.starts_with('"') {
            if let Ok(Value::String(v)) = serde_json::from_str::<Value>(&s) {
                s = v.trim().to_string();
                continue;
            }
            break;
        }
        if s.starts_with('{') {
            if let Ok(v) = serde_json::from_str::<Value>(&s) {
                if let Some(val) = v.get("value").and_then(|x| x.as_str()) {
                    let val = val.trim().to_string();
                    if !val.is_empty() {
                        s = val;
                        continue;
                    }
                }
            }
            break;
        }
        break;
    }
    let s = s.trim();
    if s.len() > 7 && s.as_bytes()[..7].eq_ignore_ascii_case(b"bearer ") {
        s[7..].trim().to_string()
    } else {
        s.to_string()
    }
}

/// DeepSeek 网页版对话：`token` 为 `localStorage.userToken` 的 value。
pub fn chat(
    token: &str,
    prompt: &str,
    thinking: bool,
    search: bool,
    timeout_ms: u64,
    sink: &mut dyn FnMut(&str) -> bool,
) -> Result<String, String> {
    chat_in_session(token, prompt, thinking, search, timeout_ms, sink, &mut None)
}

pub(super) fn chat_in_session(
    token: &str,
    prompt: &str,
    thinking: bool,
    search: bool,
    timeout_ms: u64,
    sink: &mut dyn FnMut(&str) -> bool,
    cursor: &mut Option<(String, u64)>,
) -> Result<String, String> {
    let token = normalize_token(token);
    if token.is_empty() {
        return Err("未填写 DeepSeek 登录 Token：可在设置页点「DeepSeek 网页版一键登录」，或登录 chat.deepseek.com 后复制 localStorage.userToken".to_string());
    }
    if prompt.trim().is_empty() {
        return Err("没有要说的话".to_string());
    }
    let session_id = match cursor.as_ref() {
        Some((id, _)) => id.clone(),
        None => new_session(&token, timeout_ms)?,
    };
    completion_stream(
        &token,
        &session_id,
        prompt,
        thinking,
        search,
        "default",
        &[],
        timeout_ms,
        sink,
        cursor,
    )
}

fn build_completion_body(
    session_id: &str,
    parent: Option<u64>,
    prompt: &str,
    thinking: bool,
    search: bool,
    model_type: &str,
    ref_file_ids: &[String],
) -> Value {
    let refs: Vec<Value> = ref_file_ids.iter().map(|id| Value::String(id.clone())).collect();
    json!({
        "chat_session_id": session_id,
        "parent_message_id": parent,
        "model_type": model_type,
        "prompt": prompt,
        "ref_file_ids": refs,
        "thinking_enabled": thinking,
        "search_enabled": search,
        "action": null,
        "preempt": false
    })
}

#[allow(clippy::too_many_arguments)]
fn completion_stream(
    token: &str,
    session_id: &str,
    prompt: &str,
    thinking: bool,
    search: bool,
    model_type: &str,
    ref_file_ids: &[String],
    timeout_ms: u64,
    sink: &mut dyn FnMut(&str) -> bool,
    cursor: &mut Option<(String, u64)>,
) -> Result<String, String> {
    let challenge = new_pow_challenge(token, TARGET_PATH, timeout_ms)?;
    let pow = pow_header(&challenge, TARGET_PATH)?;

    let url = format!("{}{}", api_base(), TARGET_PATH);
    let parent = cursor.take().map(|(_, id)| id);
    let body = build_completion_body(session_id, parent, prompt, thinking, search, model_type, ref_file_ids);
    let payload = serde_json::to_vec(&body).map_err(|e| format!("DeepSeek 请求序列化失败：{}", e))?;
    let h = headers(
        token,
        &[
            ("Accept", "*/*".to_string()),
            ("Referer", format!("{}/a/chat/s/{}", api_base(), session_id)),
            ("x-ds-pow-response", pow),
        ],
    );
    let mut parser = DeepseekParser::default();
    let status = http::post_stream(
        &url,
        &h,
        &payload,
        timeout_ms.max(5_000),
        &mut |line| stream_loop(&mut parser, line, sink),
    )?;
    if parser.error.is_none() && status == 401 {
        parser.error = Some(DEEPSEEK_AUTH_INVALID.to_string());
    }
    if status == 429 {
        return Err("网页模型请求过于频繁（HTTP 429），请稍后再试".into());
    }
    if parser.error.is_none() && status >= 400 {
        parser.error = Some(format!("DeepSeek completion HTTP {}：{}", status, shorten(parser.raw.trim())));
    }
    if parser.error.is_none() && parser.emitted.trim().is_empty() {
        parser.error = Some(if parser.raw.trim().is_empty() {
            "DeepSeek 没有返回内容".to_string()
        } else {
            format!("DeepSeek 没有返回正文：{}", shorten(parser.raw.trim()))
        });
    }
    if let Some(e) = parser.error {
        return Err(e);
    }
    if parser.finished {
        *cursor = parser.response_id.filter(|id| Some(*id) != parent)
            .map(|id| (session_id.to_owned(), id));
    }
    Ok(parser.emitted)
}

// ───────────────────────── Vision 图片上传与识图 ─────────────────────────

const TARGET_UPLOAD_PATH: &str = "/api/v0/file/upload_file";
const TARGET_FORK_PATH: &str = "/api/v0/file/fork_file_task";
const TARGET_FETCH_FILES_PATH: &str = "/api/v0/file/fetch_files";

fn query_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{:02X}", b));
        }
    }
    out
}

fn upload_file_id(v: &Value) -> Option<String> {
    ["/data/biz_data/id", "/data/biz_data/file_id", "/data/id"]
        .iter()
        .filter_map(|p| v.pointer(p).and_then(|x| x.as_str()))
        .map(|s| s.trim())
        .find(|s| !s.is_empty())
        .map(|s| s.to_string())
}

fn upload_model_kind(v: &Value) -> String {
    v.pointer("/data/biz_data/model_kind")
        .and_then(|x| x.as_str())
        .unwrap_or("")
        .trim()
        .to_ascii_uppercase()
}

fn should_fork_to_vision(model_kind: &str) -> bool {
    !model_kind.trim().is_empty() && !model_kind.trim().eq_ignore_ascii_case("VISION")
}

/// fork 响应返回应使用的 file_id；若服务端判定 `biz_code=2 (model kind satisfied)` 则复用原 id。
fn resolve_fork_file_id(orig_id: &str, resp: &Value) -> Result<String, String> {
    let code = resp.get("code").and_then(|x| x.as_i64()).unwrap_or(0);
    let data = resp.get("data");
    let biz_code = data.and_then(|d| d.get("biz_code")).and_then(|x| x.as_i64()).unwrap_or(0);
    if biz_code == 2 {
        return Ok(orig_id.to_string());
    }
    if code != 0 || biz_code != 0 {
        check_api_error(resp)?;
    }
    let next = data
        .and_then(|d| d.get("biz_data"))
        .and_then(|b| b.get("id").or_else(|| b.get("file_id")))
        .and_then(|x| x.as_str())
        .map(|s| s.trim())
        .unwrap_or("");
    Ok(if next.is_empty() { orig_id.to_string() } else { next.to_string() })
}

/// 在 `fetch_files` 响应里找指定文件的 `(status, 附加错误说明)`。
fn file_status_of(v: &Value, file_id: &str) -> Option<(String, String)> {
    let files = v.pointer("/data/biz_data/files").and_then(|x| x.as_array())
        .or_else(|| v.pointer("/data/files").and_then(|x| x.as_array()))?;
    let found = files
        .iter()
        .find(|f| {
            let fid = f.get("id").or_else(|| f.get("file_id")).and_then(|x| x.as_str()).unwrap_or("");
            fid == file_id
        })
        .or_else(|| files.first())?;
    let status = found.get("status").and_then(|x| x.as_str()).unwrap_or("").trim().to_ascii_uppercase();
    let detail = found
        .get("error_msg")
        .or_else(|| found.get("error_code"))
        .map(|x| if x.is_string() { x.as_str().unwrap_or("").to_string() } else { x.to_string() })
        .filter(|s| !s.trim().is_empty() && s != "null")
        .unwrap_or_default();
    Some((status, detail))
}

fn is_file_ready(status: &str) -> bool {
    matches!(status, "SUCCESS" | "COMPLETED")
}

fn is_file_failed(status: &str) -> bool {
    matches!(status, "FAILED" | "ERROR" | "PARSE_FAILED" | "CONTENT_EMPTY")
}

fn upload_vision_image(token: &str, session_id: &str, jpeg: &[u8], timeout_ms: u64) -> Result<String, String> {
    let challenge = new_pow_challenge(token, TARGET_UPLOAD_PATH, timeout_ms)?;
    let pow = pow_header(&challenge, TARGET_UPLOAD_PATH)?;
    let h = headers(
        token,
        &[
            ("Referer", format!("{}/a/chat/s/{}", BASE_URL, session_id)),
            ("x-ds-pow-response", pow),
        ],
    );
    let url = format!("{}{}", BASE_URL, TARGET_UPLOAD_PATH);
    let fields: Vec<(&str, String)> = Vec::new();
    let resp = http::post_multipart(&url, &h, &fields, Some(("file", "photo.jpg", jpeg)), timeout_ms.max(60_000))?;
    let text = resp.text();
    if resp.status == 401 || resp.status == 403 {
        return Err(DEEPSEEK_AUTH_INVALID.to_string());
    }
    if resp.status >= 400 {
        return Err(format!("DeepSeek 图片上传 HTTP {}：{}", resp.status, shorten(&text)));
    }
    let v: Value = serde_json::from_str(&text).map_err(|_| format!("DeepSeek 图片上传返回非 JSON：{}", shorten(&text)))?;
    check_api_error(&v)?;
    let file_id = upload_file_id(&v).ok_or_else(|| format!("DeepSeek 图片上传响应缺少 file_id：{}", shorten(&text)))?;

    if !should_fork_to_vision(&upload_model_kind(&v)) {
        return Ok(file_id);
    }
    let session_ref = format!("{}/a/chat/s/{}", BASE_URL, session_id);
    let forked: Value = post_json_with(
        TARGET_FORK_PATH,
        token,
        &json!({ "file_id": file_id, "to_model_type": "vision" }),
        &[("Referer", session_ref)],
        timeout_ms,
        false,
    )?;
    resolve_fork_file_id(&file_id, &forked)
}

fn wait_vision_file_ready(token: &str, session_id: &str, file_id: &str, timeout_ms: u64) -> Result<(), String> {
    let deadline = std::time::Instant::now()
        + std::time::Duration::from_millis(timeout_ms.clamp(15_000, 45_000));
    let url = format!(
        "{}{}?file_ids={}",
        BASE_URL,
        TARGET_FETCH_FILES_PATH,
        query_encode(file_id)
    );
    let h = headers(token, &[("Referer", format!("{}/a/chat/s/{}", BASE_URL, session_id))]);
    loop {
        let resp = http::get(&url, &h, 15_000)?;
        let text = resp.text();
        if resp.status == 401 || resp.status == 403 {
            return Err(DEEPSEEK_AUTH_INVALID.to_string());
        }
        if resp.status >= 400 {
            return Err(format!("DeepSeek 查询图片解析状态 HTTP {}：{}", resp.status, shorten(&text)));
        }
        let v: Value = serde_json::from_str(&text).map_err(|_| format!("DeepSeek 解析状态返回非 JSON：{}", shorten(&text)))?;
        check_api_error(&v)?;
        if let Some((status, detail)) = file_status_of(&v, file_id) {
            if is_file_ready(&status) {
                return Ok(());
            }
            if is_file_failed(&status) {
                return Err(if detail.is_empty() {
                    format!("DeepSeek 图片解析失败（{}）", status)
                } else {
                    format!("DeepSeek 图片解析失败（{}）：{}", status, detail)
                });
            }
        }
        if std::time::Instant::now() >= deadline {
            return Err("DeepSeek 图片解析超时，请稍后重试".to_string());
        }
        std::thread::sleep(std::time::Duration::from_millis(500));
    }
}

/// DeepSeek 网页 Vision 识图：上传 JPEG（自动带上传 PoW）→ 等待解析 → `model_type="vision"` 对话。
/// 与网页版一致：图片上传后服务端直接标为 `model_kind=VISION`，无需额外 fork。
pub fn describe_image(
    token: &str,
    question: &str,
    jpeg: &[u8],
    timeout_ms: u64,
) -> Result<String, String> {
    let token = normalize_token(token);
    if token.is_empty() {
        return Err("未填写 DeepSeek 登录 Token，请先粘贴 userToken".to_string());
    }
    if jpeg.is_empty() {
        return Err("照片数据为空".to_string());
    }
    let prompt = if question.trim().is_empty() {
        "请用简洁自然的中文描述这张画面里的主要内容。"
    } else {
        question.trim()
    };
    let session_id = new_session(&token, timeout_ms)?;
    let file_id = upload_vision_image(&token, &session_id, jpeg, timeout_ms)?;
    wait_vision_file_ready(&token, &session_id, &file_id, timeout_ms)?;
    completion_stream(
        &token,
        &session_id,
        prompt,
        false,
        false,
        "vision",
        std::slice::from_ref(&file_id),
        timeout_ms,
        &mut |_| true,
        &mut None,
    )
}

// ───────────────────────── 原生密码登录（实验） ─────────────────────────

const LOGIN_PATH: &str = "/api/v0/users/login";
const SMS_SEND_PATH: &str = "/api/v0/users/create_sms_verification_code";
const SMS_LOGIN_PATH: &str = "/api/v0/users/login_by_mobile_sms";
const GUEST_CHALLENGE_PATH: &str = "/api/v0/users/create_guest_challenge";

static RANDOM_STATE: AtomicU64 = AtomicU64::new(0x9e37_79b9_7f4a_7c15);

/// 用时间/进程号/计数器生成 32 字节设备标识（仅用于登录指纹，不是密钥）。
fn pseudo_random_bytes(len: usize) -> Vec<u8> {
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(1);
    let mut x = now
        ^ ((std::process::id() as u64) << 17)
        ^ RANDOM_STATE.fetch_add(0x9e37_79b9_7f4a_7c15, Ordering::Relaxed);
    if x == 0 {
        x = 1;
    }
    let mut out = Vec::with_capacity(len);
    while out.len() < len {
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        for b in x.to_le_bytes() {
            if out.len() == len {
                break;
            }
            out.push(b);
        }
    }
    out
}

fn new_device_id() -> String {
    base64::engine::general_purpose::STANDARD.encode(pseudo_random_bytes(32))
}

fn new_rangers_id() -> String {
    let bytes = pseudo_random_bytes(8);
    let mut arr = [0u8; 8];
    arr.copy_from_slice(&bytes);
    let v = u64::from_le_bytes(arr);
    (1_000_000_000_000_000_000u64 + (v % 9_000_000_000_000_000_000u64)).to_string()
}

fn login_payload(email: &str, mobile: &str, area_code: &str, password: &str, device_id: &str) -> Value {
    json!({
        "email": email.trim(),
        "mobile": mobile.trim(),
        "area_code": area_code.trim(),
        "password": password,
        "device_id": device_id,
        "os": "ios"
    })
}

/// 协议字段参考 khs0927/deepseek-free-api（MIT）的密码登录流程，仅记录字段、未复制实现代码。
fn login_headers() -> Vec<(&'static str, String)> {
    vec![
        ("Accept", "application/json".to_string()),
        ("Content-Type", "application/json".to_string()),
        (
            "User-Agent",
            "DeepSeek/2 CFNetwork/1568.100.1 Darwin/24.0.0".to_string(),
        ),
        ("x-client-bundle-id", "com.deepseek.chat".to_string()),
        ("x-client-locale", "zh_CN".to_string()),
        ("x-client-platform", "ios".to_string()),
        ("x-client-timezone-offset", "28800".to_string()),
        ("x-client-version", "2.0.4".to_string()),
        ("x-rangers-id", new_rangers_id()),
    ]
}

fn web_auth_headers() -> Vec<(&'static str, String)> {
    vec![
        ("Accept", "application/json".to_string()),
        ("Content-Type", "application/json".to_string()),
        ("Origin", BASE_URL.to_string()),
        ("Referer", format!("{}/sign_in", BASE_URL)),
        ("User-Agent", USER_AGENT.to_string()),
        ("x-client-version", CLIENT_VERSION.to_string()),
        ("x-client-platform", "web".to_string()),
        ("x-client-locale", "zh_CN".to_string()),
        ("x-client-timezone-offset", "28800".to_string()),
        ("x-client-bundle-id", "com.deepseek.chat".to_string()),
    ]
}

fn guest_pow_value(salt: &str, answer: u64) -> String {
    let payload = json!({"salt": salt, "answer": answer});
    base64::engine::general_purpose::STANDARD.encode(payload.to_string().as_bytes())
}

/// 请求 guest challenge 并求解，返回 `X-DS-Guest-PoW-Response` 请求头。
fn guest_pow_header(target_path: &str) -> Result<(&'static str, String), String> {
    let url = format!("{}{}", BASE_URL, GUEST_CHALLENGE_PATH);
    let body = serde_json::to_vec(&json!({"target_path": target_path}))
        .map_err(|e| format!("DeepSeek guest challenge 请求序列化失败：{}", e))?;
    let headers = web_auth_headers();
    let resp = http::post_json(&url, &headers, &body, 30_000)?;
    if resp.status != 200 {
        return Err(format!("DeepSeek guest challenge HTTP {}", resp.status));
    }
    let value = resp.json()?;
    let challenge = value
        .pointer("/data/biz_data/guest_challenge")
        .ok_or_else(|| "DeepSeek guest challenge 响应缺 guest_challenge".to_string())?;
    let challenge_hex = challenge
        .get("challenge")
        .and_then(|x| x.as_str())
        .unwrap_or("");
    let salt = challenge.get("salt").and_then(|x| x.as_str()).unwrap_or("");
    let expire_at = challenge
        .get("expire_at")
        .and_then(|x| x.as_i64())
        .unwrap_or(0);
    let difficulty = challenge
        .get("difficulty")
        .and_then(|x| x.as_u64())
        .unwrap_or(0);
    if challenge_hex.is_empty() || salt.is_empty() || expire_at == 0 {
        return Err("DeepSeek guest challenge 缺字段（challenge/salt/expire_at）".to_string());
    }
    let answer = solve_pow(challenge_hex, salt, expire_at, difficulty)?;
    Ok(("X-DS-Guest-PoW-Response", guest_pow_value(salt, answer)))
}

fn parse_auth_biz(status: u16, body: &[u8]) -> Result<Value, String> {
    if status == 202 {
        return Err("DeepSeek 登录被 WAF 拦截，请改用内置登录页".to_string());
    }
    let value: Value = serde_json::from_slice(body)
        .map_err(|e| format!("DeepSeek 登录响应不是合法 JSON：{}", e))?;
    let code = value.get("code").and_then(|x| x.as_i64()).unwrap_or(0);
    let data = value.get("data");
    let biz_code = data
        .and_then(|d| d.get("biz_code"))
        .and_then(|x| x.as_i64())
        .unwrap_or(0);
    let biz_msg = data
        .and_then(|d| d.get("biz_msg"))
        .and_then(|x| x.as_str())
        .unwrap_or("");
    let msg = value.get("msg").and_then(|x| x.as_str()).unwrap_or("");
    if status != 200 || code != 0 || biz_code != 0 {
        let detail = if !biz_msg.is_empty() {
            biz_msg
        } else if !msg.is_empty() {
            msg
        } else {
            "DeepSeek 登录失败"
        };
        let friendly = match biz_code {
            7 => "DeepSeek 验证码已过期，请重新发送",
            8 => "DeepSeek 验证码错误",
            9 => "DeepSeek 验证码尝试次数过多，请稍后再试",
            11 => "DeepSeek 触发设备风控，需要二次验证（MFA）",
            13 | 14 => "DeepSeek 需要二次验证（MFA）",
            98 => "DeepSeek 当前登录渠道暂不可用，请改用官方网页登录",
            _ if detail.contains("CAPTCHA") || detail.contains("RECAPTCHA") => {
                "DeepSeek 需要人机验证（reCAPTCHA），请改用官方网页登录"
            }
            _ => detail,
        };
        let shown = if friendly == detail {
            detail.to_string()
        } else {
            format!("{}：{}", friendly, detail)
        };
        return Err(format!(
            "{} (HTTP {}/code={}/biz_code={})",
            shown, status, code, biz_code
        ));
    }
    Ok(data.cloned().unwrap_or_else(|| json!({})))
}

/// 发送手机号验证码（官方验证码登录第一步）。返回冷却秒数（服务端给定时）。
pub fn send_sms_verification_code(mobile: &str) -> Result<u64, String> {
    let mobile = mobile.trim();
    if mobile.is_empty() {
        return Err("请填写 DeepSeek 手机号".to_string());
    }
    let device_id = new_device_id();
    let body = json!({
        "locale": "zh_CN",
        "device_id": device_id,
        "scenario": "login",
        "mobile_number": mobile
    });
    let pow = guest_pow_header(SMS_SEND_PATH)?;
    let mut headers = web_auth_headers();
    headers.push(pow);
    let url = format!("{}{}", BASE_URL, SMS_SEND_PATH);
    let payload = serde_json::to_vec(&body)
        .map_err(|e| format!("DeepSeek 验证码请求序列化失败：{}", e))?;
    let resp = http::post_json(&url, &headers, &payload, 30_000)?;
    let data = parse_auth_biz(resp.status, &resp.body)?;
    Ok(data
        .pointer("/biz_data/send_window_secs")
        .and_then(|x| x.as_u64())
        .unwrap_or(60))
}

/// 手机号 + 短信验证码换 `userToken`（官方验证码登录第二步）。
pub fn login_with_mobile_sms(
    mobile: &str,
    area_code: &str,
    sms_code: &str,
) -> Result<String, String> {
    let mobile = mobile.trim();
    let code = sms_code.trim();
    if mobile.is_empty() || code.is_empty() {
        return Err("请填写 DeepSeek 手机号和验证码".to_string());
    }
    let area_code = if area_code.trim().is_empty() {
        "+86"
    } else {
        area_code.trim()
    };
    let device_id = new_device_id();
    let body = json!({
        "region": "",
        "locale": "zh_CN",
        "mobile_number": mobile,
        "area_code": area_code,
        "sms_verification_code": code,
        "device_id": device_id,
        "os": "web"
    });
    let pow = guest_pow_header(SMS_LOGIN_PATH)?;
    let mut headers = web_auth_headers();
    headers.push(pow);
    let url = format!("{}{}", BASE_URL, SMS_LOGIN_PATH);
    let payload = serde_json::to_vec(&body)
        .map_err(|e| format!("DeepSeek 验证码登录请求序列化失败：{}", e))?;
    let resp = http::post_json(&url, &headers, &payload, 30_000)?;
    let data = parse_auth_biz(resp.status, &resp.body)?;
    let token = data
        .pointer("/biz_data/user/token")
        .and_then(|x| x.as_str())
        .unwrap_or("")
        .trim()
        .to_string();
    if token.is_empty() {
        return Err("DeepSeek 验证码登录响应缺少 token（可能要求二次验证）".to_string());
    }
    Ok(token)
}

fn parse_login_response(status: u16, waf_blocked: bool, body: &[u8]) -> Result<String, String> {
    if waf_blocked || status == 202 {
        return Err("DeepSeek 登录被 WAF 拦截，请改用内置登录页".to_string());
    }
    let value: Value = serde_json::from_slice(body)
        .map_err(|e| format!("DeepSeek 登录响应不是合法 JSON：{}", e))?;
    let code = value.get("code").and_then(|x| x.as_i64()).unwrap_or(0);
    let data = value.get("data");
    let biz_code = data
        .and_then(|d| d.get("biz_code"))
        .and_then(|x| x.as_i64())
        .unwrap_or(0);
    let biz_msg = data
        .and_then(|d| d.get("biz_msg"))
        .and_then(|x| x.as_str())
        .unwrap_or("");
    let msg = value.get("msg").and_then(|x| x.as_str()).unwrap_or("");
    if status != 200 || code != 0 || biz_code != 0 {
        let detail = if !biz_msg.is_empty() {
            biz_msg
        } else if !msg.is_empty() {
            msg
        } else {
            "DeepSeek 登录失败"
        };
        return Err(format!(
            "{} (HTTP {}/code={}/biz_code={})",
            detail, status, code, biz_code
        ));
    }
    let token = data
        .and_then(|d| d.get("biz_data"))
        .and_then(|b| b.get("user"))
        .and_then(|u| u.get("token"))
        .and_then(|t| t.as_str())
        .unwrap_or("")
        .trim()
        .to_string();
    if token.is_empty() {
        return Err("DeepSeek 登录响应缺少 token".to_string());
    }
    Ok(token)
}

/// 手机号/邮箱 + 密码直接换 `userToken`（不依赖 WebView）。
/// 失败时由调用方回退到内置登录页。
pub fn login_password(
    mobile: &str,
    area_code: &str,
    email: &str,
    password: &str,
) -> Result<String, String> {
    let mobile = mobile.trim();
    let email = email.trim();
    if password.is_empty() {
        return Err("请填写 DeepSeek 登录密码".to_string());
    }
    if mobile.is_empty() && email.is_empty() {
        return Err("请填写手机号或邮箱".to_string());
    }
    let area_code = if area_code.trim().is_empty() {
        "+86"
    } else {
        area_code.trim()
    };
    let device_id = new_device_id();
    let body = login_payload(email, mobile, area_code, password, &device_id);
    let url = format!("{}{}", BASE_URL, LOGIN_PATH);
    let headers = login_headers();
    let payload = serde_json::to_vec(&body)
        .map_err(|e| format!("DeepSeek 登录请求序列化失败：{}", e))?;
    let resp = http::post_json(&url, &headers, &payload, 30_000)?;
    let waf = resp.status == 202 && resp.header("x-amzn-waf-action").is_some();
    parse_login_response(resp.status, waf, &resp.body)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn deepseek_hash_v1_matches_known_vectors() {
        assert_eq!(
            deepseek_hash_v1(b"abc"),
            hex_to_32("f841106c601ce9be9bc38525e90d4178d47f21dd8eb9f238fc55ffaa4ca94506").unwrap()
        );
        assert_eq!(
            deepseek_hash_v1(b"hello deepseek"),
            hex_to_32("c5a9877fee809af8e713d4ad0d23337af6dbf46cf1bbe65336ef8ad38d3a1d29").unwrap()
        );
    }

    #[test]
    fn solves_known_pow_vectors() {
        // 用 MIT 许可的 DeepSeekHashV1 参考实现生成本项目的自建测试向量。
        let answer = solve_pow(
            "54f0db7a246fef09c672274bc52951a8b8d87bf03f7bc3952ee824a5bdb0ecd0",
            "zhi-audio-test-salt",
            1785000000123,
            500,
        )
        .unwrap();
        assert_eq!(answer, 317);
        let answer2 = solve_pow(
            "e65728cd2ba01f6149ff6e158c62e3e34a7745ae9e6cc1f33317465924d762d9",
            "zhi-audio-pow-vector",
            1785000000999,
            800,
        )
        .unwrap();
        assert_eq!(answer2, 713);
    }

    #[test]
    fn parses_fragment_snapshots_and_skips_thinking() {
        let mut p = DeepseekParser::default();
        assert_eq!(
            p.feed(r#"data: {"v":{"response":{"fragments":[{"type":"THINK","content":"思考"},{"type":"RESPONSE","content":"答案"}]}}}"#),
            "答案"
        );
        // 追加到最后一个 response fragment
        assert_eq!(
            p.feed(r#"data: {"p":"response/fragments/-1/content","o":"APPEND","v":"继续"}"#),
            "继续"
        );
        assert_eq!(p.emitted, "答案继续");
        p.feed(r#"data: {"p":"response/status","o":"SET","v":"FINISHED"}"#);
        assert!(p.finished);
    }

    #[test]
    fn parses_bare_delta_chunks_as_append_to_last_content_path() {
        let mut p = DeepseekParser::default();
        assert_eq!(
            p.feed(r#"data: {"v":{"response":{"fragments":[{"type":"RESPONSE","content":"你好"}]}}}"#),
            "你好"
        );
        assert_eq!(
            p.feed(r#"data: {"p":"response/fragments/-1/content","o":"APPEND","v":"！"}"#),
            "！"
        );
        // 2026-12 实际协议：后续正文增量是裸 {"v":"..."}（无 p / 无 o）
        assert_eq!(p.feed(r#"data: {"v":"我是"}"#), "我是");
        assert_eq!(p.feed(r#"data: {"v":" DeepSeek"}"#), " DeepSeek");
        assert_eq!(p.emitted, "你好！我是 DeepSeek");
        p.feed(r#"data: {"p":"response/status","o":"SET","v":"FINISHED"}"#);
        assert!(p.finished);
    }

    #[test]
    fn strips_search_citation_markers_from_streamed_text() {
        assert_eq!(strip_citations("金价约782元[citation:1][citation:3]。"), "金价约782元。");
        assert_eq!(strip_citations("保留[citation:abc]原文"), "保留[citation:abc]原文");
        assert_eq!(strip_citations("没有角标"), "没有角标");

        let mut p = DeepseekParser::default();
        let mut out = String::new();
        out.push_str(&p.feed(r#"data: {"v":{"response":{"fragments":[{"type":"RESPONSE","content":"今天金价[citation:1]"}]}}}"#));
        out.push_str(&p.feed(r#"data: {"p":"response/fragments/-1/content","o":"APPEND","v":"，约782元[citation:2]"}"#));
        out.push_str(&p.feed(r#"data: {"v":"[citation:3]。"}"#));
        assert_eq!(out, "今天金价，约782元。");
        assert_eq!(p.emitted, "今天金价，约782元。");

        // 角标被拆在两个流式块之间时，也不能把半截 `[citation:` 播出去
        let mut q = DeepseekParser::default();
        let a = q.feed(r#"data: {"v":{"response":{"fragments":[{"type":"RESPONSE","content":"金价[cita"}]}}}"#);
        assert_eq!(a, "金价");
        let b = q.feed(r#"data: {"p":"response/fragments/-1/content","o":"APPEND","v":"tion:1]企稳"}"#);
        assert_eq!(b, "企稳");
        assert_eq!(q.emitted, "金价企稳");
    }

    #[test]
    fn fragment_array_without_op_replaces_fragments_and_skips_non_response() {
        let mut p = DeepseekParser::default();
        p.feed(r#"data: {"v":{"response":{"fragments":[{"type":"THINK","content":"想"}]}}}"#);
        assert_eq!(p.emitted, "");
        // 思考结束切到正文：fragments 整体替换，无 o 视为 SET
        assert_eq!(
            p.feed(r#"data: {"p":"response/fragments","v":[{"type":"THINK","content":"想完了"},{"type":"RESPONSE","content":"答案"}]}"#),
            "答案"
        );
        assert_eq!(p.emitted, "答案");

        // SEARCH 状态块（「搜索到 N 个网页」）不能混进正文
        let mut q = DeepseekParser::default();
        assert_eq!(
            q.feed(r#"data: {"v":{"response":{"fragments":[{"type":"SEARCH","content":"搜索到 6 个网页"}]}}}"#),
            ""
        );
        assert_eq!(
            q.feed(r#"data: {"p":"response/fragments","o":"APPEND","v":[{"type":"SEARCH","content":"搜索到 6 个网页"},{"type":"RESPONSE","content":"北京"}]}"#),
            "北京"
        );
        assert_eq!(q.emitted, "北京");
    }

    #[test]
    fn bare_array_patch_updates_last_fragment_and_batch_defaults_to_set() {
        let mut p = DeepseekParser::default();
        p.feed(r#"data: {"v":{"response":{"fragments":[{"type":"RESPONSE","content":"正文"}]}}}"#);
        p.feed(r#"data: {"p":"response/fragments/-1","o":"BATCH","v":[{"p":"status","v":"FINISHED"}]}"#);
        // 裸数组是对上次路径的一组子 patch
        assert_eq!(p.feed(r#"data: {"v":[{"p":"content","v":"正文更新"}]}"#), "更新");
        assert_eq!(p.state["response"]["fragments"][0]["status"], "FINISHED");
        p.feed(r#"data: {"p":"response","o":"BATCH","v":[{"p":"quasi_status","v":"FINISHED"}]}"#);
        assert_eq!(p.state["response"]["quasi_status"], "FINISHED");
    }

    #[test]
    fn parses_legacy_and_new_fragment_append() {
        let mut p = DeepseekParser::default();
        p.feed(r#"data: {"v":{"response":{"fragments":[]}}}"#);
        assert_eq!(
            p.feed(r#"data: {"p":"response/fragments","o":"APPEND","v":[{"type":"RESPONSE","content":"第一段"}]}"#),
            "第一段"
        );
        assert_eq!(
            p.feed(r#"data: {"p":"response/fragments/-1/content","o":"APPEND","v":"第二句"}"#),
            "第二句"
        );
        assert_eq!(p.emitted, "第一段第二句");
    }

    #[test]
    fn parses_old_content_protocol() {
        let mut p = DeepseekParser::default();
        assert_eq!(p.feed(r#"data: {"p":"response/thinking_content","v":"想一想"}"#), "");
        assert_eq!(p.feed(r#"data: {"p":"response/content","o":"APPEND","v":"你好"}"#), "你好");
        assert_eq!(p.feed(r#"data: {"o":"APPEND","v":"呀"}"#), "呀");
        assert_eq!(p.emitted, "你好呀");
    }

    #[test]
    fn vision_body_and_fork_decision_match_protocol() {
        let refs = vec!["file-abc".to_string()];
        let vb = build_completion_body("s1", None, "看图", false, false, "vision", &refs);
        assert_eq!(vb["model_type"], "vision");
        assert_eq!(vb["ref_file_ids"], json!(["file-abc"]));
        assert_eq!(vb["thinking_enabled"], false);
        assert_eq!(vb["search_enabled"], false);

        let tb = build_completion_body("s1", None, "纯文字", true, true, "default", &[]);
        assert_eq!(tb["model_type"], "default");
        assert_eq!(tb["ref_file_ids"], json!([]));

        assert!(!should_fork_to_vision("VISION"));
        assert!(!should_fork_to_vision("vision"));
        assert!(!should_fork_to_vision(""));
        assert!(should_fork_to_vision("DOCUMENT"));

        assert_eq!(
            resolve_fork_file_id("file-orig", &json!({
                "code": 0, "data": {"biz_code": 2, "biz_msg": "model kind satisfied", "biz_data": null}
            })).unwrap(),
            "file-orig"
        );
        assert_eq!(
            resolve_fork_file_id("file-orig", &json!({
                "code": 0, "data": {"biz_code": 0, "biz_data": {"id": "file-forked"}}
            })).unwrap(),
            "file-forked"
        );
        assert!(resolve_fork_file_id("file-orig", &json!({
            "code": 0, "data": {"biz_code": 9, "biz_msg": "denied"}
        })).is_err());
    }

    #[test]
    fn vision_upload_id_and_fetch_status_parse_real_shapes() {
        let up = json!({
            "code": 0,
            "data": {"biz_code": 0, "biz_data": {"id": "file-66593a4d", "model_kind": "VISION", "status": "PENDING"}}
        });
        assert_eq!(upload_file_id(&up).as_deref(), Some("file-66593a4d"));
        assert_eq!(upload_model_kind(&up), "VISION");
        assert!(upload_file_id(&json!({"data":{"biz_data":{}}})).is_none());

        let poll = json!({
            "code": 0,
            "data": {"biz_code": 0, "biz_data": {"files": [
                {"id": "file-other", "status": "PARSING"},
                {"id": "file-66593a4d", "status": "SUCCESS", "width": 640, "height": 400}
            ]}}
        });
        let (st, _) = file_status_of(&poll, "file-66593a4d").unwrap();
        assert_eq!(st, "SUCCESS");
        assert!(is_file_ready(&st));
        assert!(!is_file_failed(&st));
        assert!(is_file_failed("PARSE_FAILED"));
        assert_eq!(query_encode("file-abc 1"), "file-abc%201");
    }

    #[test]
    fn maps_auth_error() {
        let mut p = DeepseekParser::default();
        p.feed(r#"data: {"code":401,"msg":"unauthorized"}"#);
        assert!(p.error.unwrap().contains("重新粘贴 userToken"));
    }

    #[test]
    fn normalizes_token_inputs() {
        assert_eq!(normalize_token("  abc.def  "), "abc.def");
        assert_eq!(normalize_token(r#"{"value":"tok123","__version":"0"}"#), "tok123");
        assert_eq!(normalize_token(r#""tok123""#), "tok123");
        assert_eq!(normalize_token("Bearer tok123"), "tok123");
        assert_eq!(normalize_token("bearer  tok123 "), "tok123");
        assert_eq!(normalize_token("   "), "");
    }

    #[test]
    fn login_payload_keeps_mobile_and_email_fields() {
        let p = login_payload("a@b.com", "13800138000", "+86", "pw", "dev");
        assert_eq!(p["email"], "a@b.com");
        assert_eq!(p["mobile"], "13800138000");
        assert_eq!(p["area_code"], "+86");
        assert_eq!(p["password"], "pw");
        assert_eq!(p["device_id"], "dev");
        assert_eq!(p["os"], "ios");
    }

    #[test]
    fn parse_login_response_extracts_token() {
        let body = br#"{"code":0,"msg":"","data":{"biz_code":0,"biz_msg":"","biz_data":{"user":{"token":"tok.abc"}}}}"#;
        assert_eq!(parse_login_response(200, false, body).unwrap(), "tok.abc");
    }

    #[test]
    fn parse_login_response_reports_biz_error() {
        let body = br#"{"code":0,"msg":"","data":{"biz_code":1,"biz_msg":"PASSWORD_INVALID"}}"#;
        let err = parse_login_response(200, false, body).unwrap_err();
        assert!(err.contains("PASSWORD_INVALID"));
    }

    #[test]
    fn parse_login_response_detects_waf_and_missing_token() {
        let waf = parse_login_response(202, true, b"{}").unwrap_err();
        assert!(waf.contains("WAF"));
        let no_token = parse_login_response(200, false, br#"{"code":0,"data":{"biz_code":0,"biz_data":{}}}"#).unwrap_err();
        assert!(no_token.contains("token"));
    }

    #[test]
    fn device_id_is_base64_of_32_bytes() {
        let id = new_device_id();
        let bytes = base64::engine::general_purpose::STANDARD.decode(id).unwrap();
        assert_eq!(bytes.len(), 32);
        let rangers = new_rangers_id();
        assert_eq!(rangers.len(), 19);
        assert!(rangers.chars().all(|c| c.is_ascii_digit()));
    }

    #[test]
    fn guest_pow_value_encodes_salt_and_answer() {
        let v = guest_pow_value("salt-1", 42);
        let raw = base64::engine::general_purpose::STANDARD.decode(v).unwrap();
        let parsed: Value = serde_json::from_slice(&raw).unwrap();
        assert_eq!(parsed["salt"], "salt-1");
        assert_eq!(parsed["answer"], 42);
        assert!(parsed.get("challenge").is_none());
    }

    #[test]
    fn auth_biz_parser_accepts_ok_and_reports_errors() {
        let ok = br#"{"code":0,"data":{"biz_code":0,"biz_msg":"","biz_data":{"send_window_secs":60}}}"#;
        let data = parse_auth_biz(200, ok).unwrap();
        assert_eq!(data["biz_data"]["send_window_secs"], 60);
        let err = parse_auth_biz(
            200,
            br#"{"code":0,"data":{"biz_code":8,"biz_msg":"SMS_VERIFY_FAILED"}}"#,
        )
        .unwrap_err();
        assert!(err.contains("SMS_VERIFY_FAILED"));
        let captcha = parse_auth_biz(
            200,
            br#"{"code":0,"data":{"biz_code":2,"biz_msg":"RECAPTCHA_VERIFY_FAILED"}}"#,
        )
        .unwrap_err();
        assert!(captcha.contains("人机验证"));
        assert!(captcha.contains("RECAPTCHA_VERIFY_FAILED"));
    }
}

#[test]
fn session_cursor_reads_server_response_not_request() {
    let mut p = DeepseekParser::default();
    p.feed("event: ready");
    p.feed(r#"data: {"request_message_id":3,"response_message_id":"4"}"#);
    assert_eq!(p.response_id, Some(4));
    p.feed(r#"data: {"v":{"response":{"message_id":6}}}"#);
    assert_eq!(p.response_id, Some(6));
    let next = build_completion_body("same", p.response_id, "继续", false, false, "default", &[]);
    assert_eq!(next["parent_message_id"], 6);
    assert_eq!(next["chat_session_id"], "same");
}
