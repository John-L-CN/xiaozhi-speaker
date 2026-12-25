//! 豆包逆向 TTS 引擎（直连模式默认语音合成）。
//!
//! 协议契约见 `docs/DOUBAO_TTS.md`：
//! - 扫码登录（TT Account SDK 4.1.x）：
//!   1. `POST https://www.doubao.com/ttwid/register/` 注册 `ttwid`（缓存 6 小时）
//!   2. `GET https://www.doubao.com/passport/web/get_qrcode/` 获取二维码 PNG 与 `token`
//!   3. `GET https://www.doubao.com/passport/web/check_qrconnect/` 轮询状态，确认后合并
//!      `Set-Cookie`、逐跳跟随 `redirect_url` 收集 Cookie，并把 query 参数并入 Cookie jar 后落盘
//! - 手动 Cookie 导入：清洗 `Cookie:` 前缀/换行、校验关键会话键后落盘
//! - 凭据存储：`{files_dir}/doubao_credentials.json`（Unix `0600` 权限，不写入 `config_json`），
//!   豆包逆向 LLM 与 TTS 共用同一份登录 Cookie（旧文件名 `doubao_tts_credentials.json` 自动迁移）
//! - 合成：`wss://ws-samantha.doubao.com/samantha/audio/tts` 接收 ADTS AAC（兼容 MP3/WAV），
//!   使用纯 Rust `symphonia` 内存解码为 16-bit 单声道 PCM（`TtsPcm`）。

use std::collections::{BTreeMap, HashMap};
use std::fs;
use std::io::Cursor;
use std::net::{TcpStream, ToSocketAddrs};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use symphonia::core::audio::SampleBuffer;
use symphonia::core::codecs::{DecoderOptions, CODEC_TYPE_NULL};
use symphonia::core::errors::Error as SymphoniaError;
use symphonia::core::formats::FormatOptions;
use symphonia::core::io::MediaSourceStream;
use symphonia::core::meta::MetadataOptions;
use symphonia::core::probe::Hint;
use tungstenite::client::IntoClientRequest;
use tungstenite::stream::{MaybeTlsStream, Mode};
use tungstenite::Message;

use crate::net::http;
use crate::net::tts::TtsPcm;
use crate::net::wav;

// ───────────────────────── 协议常量 ─────────────────────────

pub const DEFAULT_VOICE: &str = "zh_female_wenroutaozi_uranus_bigtts";
/// 豆包登录态（网页 LLM 与 TTS 共用）。
const CRED_FILE_NAME: &str = "doubao_credentials.json";
/// 旧版只给 TTS 用的凭据文件名，读取时自动迁移到 [`CRED_FILE_NAME`]。
const LEGACY_CRED_FILE_NAME: &str = "doubao_tts_credentials.json";

const WS_URL: &str = "wss://ws-samantha.doubao.com/samantha/audio/tts";
const TTWID_URL: &str = "https://www.doubao.com/ttwid/register/";
const QR_GET_URL: &str = "https://www.doubao.com/passport/web/get_qrcode/";
const QR_CHECK_URL: &str = "https://www.doubao.com/passport/web/check_qrconnect/";

const AID: &str = "497858";
const VERSION_CODE: &str = "20800";
const PC_VERSION: &str = "2.46.3";
const QR_SDK_VER: &str = "4.1.5-beta.0";
const QR_SDK_TYPE: &str = "normal";
const QR_P_CA: &str = "4.0.17";
const QR_P_CA_REAL: &str = "1.0.0.874";

const HTTP_TIMEOUT_MS: u64 = 20_000;
const WS_CONNECT_TIMEOUT: Duration = Duration::from_secs(12);
const WS_READ_SLICE_MS: u64 = 1_500;
const MAX_SEGMENT_CHARS: usize = 400;
const MAX_RETRIES: usize = 2;

const TTWID_TTL_SECS: u64 = 6 * 3600;
const QR_DEFAULT_EXPIRY_SECS: u64 = 90;
const QR_GRACE_PERIOD_SECS: u64 = 150;

/// 豆包登录态关键 Cookie 键（至少命中其一才视为有效登录态）。
const REQUIRED_AUTH_KEYS: &[&str] = &[
    "sessionid",
    "sessionid_ss",
    "sid_tt",
    "sid_guard",
    "uid_tt",
    "uid_tt_ss",
];

// ───────────────────────── 数据结构 ─────────────────────────

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DoubaoTtsCreds {
    pub cookie: String,
    #[serde(default)]
    pub account_hint: String,
    #[serde(default)]
    pub updated_at_ms: u64,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DoubaoTtsStatus {
    pub logged_in: bool,
    pub account_hint: String,
    pub updated_at_ms: u64,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct QrStartResult {
    pub token: String,
    pub qr_url: String,
    pub qr_image: String,
    pub expires_in: u64,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct QrPollResult {
    /// "pending" | "scanned" | "confirmed" | "refreshed" | "expired" | "failed"
    pub status: String,
    pub message: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub account_hint: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub token: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub qr_image: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub qr_url: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub expires_in: Option<u64>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DoubaoVoice {
    pub id: String,
    pub style_id: String,
    pub name: String,
    pub gender: String,
    pub tags: Vec<String>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
enum SynthError {
    AuthExpired(String),
    Blocked(String),
    RateLimit(String),
    Interrupted,
    Transient(String),
    Other(String),
}

impl SynthError {
    fn into_message(self) -> String {
        match self {
            SynthError::AuthExpired(m)
            | SynthError::Blocked(m)
            | SynthError::RateLimit(m)
            | SynthError::Transient(m)
            | SynthError::Other(m) => m,
            SynthError::Interrupted => "语音合成已中断".to_string(),
        }
    }
}

// ───────────────────────── 随机与工具 ─────────────────────────

static RNG_SEQ: AtomicU64 = AtomicU64::new(1);

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn now_secs() -> u64 {
    now_ms() / 1000
}

fn next_u64() -> u64 {
    let seq = RNG_SEQ.fetch_add(1, Ordering::Relaxed);
    let t = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0);
    // SplitMix64 混淆
    let mut z = t.wrapping_add(seq.wrapping_mul(0x9E37_79B9_7F4A_7C15));
    z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
    z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
    z ^ (z >> 31)
}

fn random_hex(len: usize) -> String {
    let mut out = String::with_capacity(len);
    while out.len() < len {
        out.push_str(&format!("{:016x}", next_u64()));
    }
    out.truncate(len);
    out
}

fn random_uuid_v4() -> String {
    let a = next_u64();
    let b = next_u64();
    let mut bytes = [0u8; 16];
    bytes[..8].copy_from_slice(&a.to_le_bytes());
    bytes[8..].copy_from_slice(&b.to_le_bytes());
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    format!(
        "{:02x}{:02x}{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}{:02x}{:02x}{:02x}{:02x}",
        bytes[0], bytes[1], bytes[2], bytes[3],
        bytes[4], bytes[5],
        bytes[6], bytes[7],
        bytes[8], bytes[9],
        bytes[10], bytes[11], bytes[12], bytes[13], bytes[14], bytes[15]
    )
}

fn chrome_ua() -> String {
    let ver = 124 + (next_u64() % 16);
    format!(
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/{}.0.0.0 Safari/537.36",
        ver
    )
}

fn url_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        let safe = b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~');
        if safe {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{:02X}", b));
        }
    }
    out
}

fn build_query(pairs: &[(&str, String)]) -> String {
    pairs
        .iter()
        .map(|(k, v)| format!("{}={}", url_encode(k), url_encode(v)))
        .collect::<Vec<_>>()
        .join("&")
}

// ───────────────────────── 凭据管理 ─────────────────────────

pub fn cred_path(files_dir: &Path) -> PathBuf {
    files_dir.join(CRED_FILE_NAME)
}

/// 清洗并校验手动输入的 Cookie，返回 `(规范化 Cookie, 脱敏摘要)`。
pub fn clean_and_validate_cookie(raw: &str) -> Result<(String, String), String> {
    let mut s = raw.replace(['\r', '\n'], " ").trim().to_string();
    if s.len() >= 7 && s[..7].eq_ignore_ascii_case("cookie:") {
        s = s[7..].trim().to_string();
    }
    // 兼容把整行粘贴时带了引号
    if (s.starts_with('"') && s.ends_with('"')) || (s.starts_with('\'') && s.ends_with('\'')) {
        if s.len() >= 2 {
            s = s[1..s.len() - 1].trim().to_string();
        }
    }
    if s.is_empty() {
        return Err("Cookie 不能为空".to_string());
    }

    let mut map: BTreeMap<String, String> = BTreeMap::new();
    for part in s.split(';') {
        let p = part.trim();
        if p.is_empty() {
            continue;
        }
        let Some((k, v)) = p.split_once('=') else {
            continue;
        };
        let key = k.trim();
        let val = v.trim();
        if key.is_empty() || val.is_empty() || val.eq_ignore_ascii_case("null") {
            continue;
        }
        // 拒绝包含控制字符的非法值
        if key.bytes().any(|b| b < 0x20 || b == 0x7f) || val.bytes().any(|b| b < 0x20 || b == 0x7f) {
            continue;
        }
        map.insert(key.to_string(), val.to_string());
    }

    if map.is_empty() {
        return Err("未解析到有效的键值对，请粘贴完整的 Cookie（形如 sessionid=xxx; ttwid=yyy）".to_string());
    }

    let auth_key = REQUIRED_AUTH_KEYS
        .iter()
        .find(|&&k| map.keys().any(|mk| mk.eq_ignore_ascii_case(k)))
        .copied();
    let Some(ak) = auth_key else {
        return Err(
            "Cookie 缺少豆包登录会话字段（需包含 sessionid / sid_tt / uid_tt 之一）".to_string(),
        );
    };

    let normalized = map
        .iter()
        .map(|(k, v)| format!("{}={}", k, v))
        .collect::<Vec<_>>()
        .join("; ");

    let val_preview = map
        .iter()
        .find(|(k, _)| k.eq_ignore_ascii_case(ak))
        .map(|(_, v)| mask_tail(v))
        .unwrap_or_else(|| "****".to_string());
    let hint = format!("{}={}（共 {} 项）", ak, val_preview, map.len());

    Ok((normalized, hint))
}

fn mask_tail(val: &str) -> String {
    let chars: Vec<char> = val.chars().collect();
    if chars.len() <= 4 {
        "****".to_string()
    } else {
        let tail: String = chars[chars.len() - 4..].iter().collect();
        format!("****{}", tail)
    }
}

fn legacy_cred_path(files_dir: &Path) -> PathBuf {
    files_dir.join(LEGACY_CRED_FILE_NAME)
}

/// 读取共享豆包登录态。优先新文件；若只有旧版 `doubao_tts_credentials.json`，
/// 读出后自动写入新文件名并清理旧文件，保证 LLM 与 TTS 始终共用同一份 Cookie。
pub fn load_creds(files_dir: &Path) -> Option<DoubaoTtsCreds> {
    for (p, is_legacy) in [(cred_path(files_dir), false), (legacy_cred_path(files_dir), true)] {
        let Ok(text) = fs::read_to_string(&p) else { continue };
        let Ok(creds) = serde_json::from_str::<DoubaoTtsCreds>(&text) else { continue };
        if creds.cookie.trim().is_empty() {
            continue;
        }
        if is_legacy {
            let _ = save_creds(files_dir, &creds);
            let _ = fs::remove_file(&p);
        }
        return Some(creds);
    }
    None
}

/// 供豆包逆向 LLM 复用的 Cookie 请求头；与 TTS 共用同一份登录态。
pub fn cookie_header(files_dir: &Path) -> Result<String, String> {
    let creds = load_creds(files_dir)
        .ok_or_else(|| "豆包账号尚未登录，请先在 AI 对话设置里点「豆包网页登录」或粘贴 Cookie".to_string())?;
    clean_and_validate_cookie(&creds.cookie)
        .map(|(cookie, _)| cookie)
        .map_err(|e| format!("豆包登录态无效：{}", e))
}

pub fn save_creds(files_dir: &Path, creds: &DoubaoTtsCreds) -> Result<(), String> {
    fs::create_dir_all(files_dir).map_err(|e| format!("创建凭据目录失败：{}", e))?;
    let p = cred_path(files_dir);
    let data = serde_json::to_vec_pretty(creds).map_err(|e| format!("序列化凭据失败：{}", e))?;
    fs::write(&p, data).map_err(|e| format!("保存豆包登录凭据失败：{}", e))?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(&p, fs::Permissions::from_mode(0o600));
    }
    Ok(())
}

pub fn clear_creds(files_dir: &Path) -> Result<(), String> {
    for p in [cred_path(files_dir), legacy_cred_path(files_dir)] {
        if p.exists() {
            fs::remove_file(&p).map_err(|e| format!("删除豆包登录凭据失败：{}", e))?;
        }
    }
    Ok(())
}

pub fn set_cookie_raw(files_dir: &Path, raw: &str) -> Result<DoubaoTtsStatus, String> {
    let (normalized, hint) = clean_and_validate_cookie(raw)?;
    let creds = DoubaoTtsCreds {
        cookie: normalized,
        account_hint: hint.clone(),
        updated_at_ms: now_ms(),
    };
    save_creds(files_dir, &creds)?;
    Ok(DoubaoTtsStatus {
        logged_in: true,
        account_hint: hint,
        updated_at_ms: creds.updated_at_ms,
    })
}

pub fn status_summary(files_dir: &Path) -> DoubaoTtsStatus {
    match load_creds(files_dir) {
        Some(c) => {
            let hint = if c.account_hint.trim().is_empty() {
                clean_and_validate_cookie(&c.cookie)
                    .map(|(_, h)| h)
                    .unwrap_or_else(|_| "已保存 Cookie".to_string())
            } else {
                c.account_hint
            };
            DoubaoTtsStatus {
                logged_in: true,
                account_hint: hint,
                updated_at_ms: c.updated_at_ms,
            }
        }
        None => DoubaoTtsStatus {
            logged_in: false,
            account_hint: String::new(),
            updated_at_ms: 0,
        },
    }
}

// ───────────────────────── 扫码登录 ─────────────────────────

#[derive(Clone, Debug)]
struct QrSession {
    token: String,
    qr_url: String,
    expires_at_secs: u64,
    grace_until_secs: u64,
    cookie_jar: BTreeMap<String, String>,
    confirmed_hint: Option<String>,
}

struct QrManager {
    ttwid: String,
    ttwid_at_secs: u64,
    sessions: HashMap<String, QrSession>,
}

impl QrManager {
    fn new() -> Self {
        Self {
            ttwid: String::new(),
            ttwid_at_secs: 0,
            sessions: HashMap::new(),
        }
    }

    fn clean_expired(&mut self) {
        let now = now_secs();
        self.sessions.retain(|_, s| now <= s.grace_until_secs);
    }
}

static QR_MANAGER: OnceLock<Mutex<QrManager>> = OnceLock::new();

fn qr_manager() -> &'static Mutex<QrManager> {
    QR_MANAGER.get_or_init(|| Mutex::new(QrManager::new()))
}

fn parse_set_cookie_kv(raw: &str) -> Option<(String, String)> {
    let first = raw.split(';').next()?.trim();
    let (k, v) = first.split_once('=')?;
    let key = k.trim();
    let val = v.trim();
    if key.is_empty() || val.is_empty() || val.eq_ignore_ascii_case("null") {
        return None;
    }
    Some((key.to_string(), val.to_string()))
}

fn absorb_set_cookies(jar: &mut BTreeMap<String, String>, set_cookies: &[String]) {
    for raw in set_cookies {
        if let Some((k, v)) = parse_set_cookie_kv(raw) {
            jar.insert(k, v);
        }
    }
}

fn absorb_redirect_query(jar: &mut BTreeMap<String, String>, redirect_url: &str) {
    let Some((_, query)) = redirect_url.split_once('?') else {
        return;
    };
    let query = query.split('#').next().unwrap_or(query);
    for pair in query.split('&') {
        let Some((k, v)) = pair.split_once('=') else {
            continue;
        };
        let key = k.trim();
        let val = v.trim();
        if key.is_empty() || val.is_empty() || key.eq_ignore_ascii_case("next") {
            continue;
        }
        jar.insert(key.to_string(), val.to_string());
    }
}

fn is_doubao_host(url: &str) -> bool {
    let rest = url
        .trim()
        .split_once("://")
        .map(|(_, after)| after)
        .or_else(|| url.trim().strip_prefix("//"));
    let Some(rest) = rest else {
        return false;
    };
    let host_port = rest.split(['/', '?', '#']).next().unwrap_or("");
    let host = host_port.split('@').next_back().unwrap_or(host_port);
    let host = host.split(':').next().unwrap_or(host).to_ascii_lowercase();
    host == "doubao.com" || host.ends_with(".doubao.com")
}

/// 登录确认后逐跳跟随 `redirect_url`，把每一跳 `Set-Cookie` 合入 `jar`。
/// 只对豆包域名发送 Cookie / 吸收 Set-Cookie；最多 5 跳，失败时静默停止（保留已有 Cookie）。
fn follow_confirm_redirect(start_url: &str, ttwid: &str, jar: &mut BTreeMap<String, String>) {
    let mut cur = start_url.trim().to_string();
    for _ in 0..=5 {
        let lower = cur.to_ascii_lowercase();
        if !(lower.starts_with("https://") || lower.starts_with("http://"))
            || !is_doubao_host(&cur)
        {
            return;
        }
        let mut headers = vec![
            (
                "Accept",
                "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8".to_string(),
            ),
            (
                "Accept-Language",
                "zh-CN,zh;q=0.9,en;q=0.8".to_string(),
            ),
            ("Referer", "https://www.doubao.com/".to_string()),
            ("User-Agent", chrome_ua()),
        ];
        let doubao_host = is_doubao_host(&cur);
        if doubao_host {
            let cookie = build_cookie_header(ttwid, jar);
            if !cookie.is_empty() {
                headers.push(("Cookie", cookie));
            }
        }
        let resp = match http::get_no_redirect(&cur, &headers, HTTP_TIMEOUT_MS) {
            Ok(r) => r,
            Err(_) => return,
        };
        if doubao_host {
            absorb_set_cookies(jar, &resp.set_cookies());
        }
        if matches!(resp.status, 301 | 302 | 303 | 307 | 308) {
            let Some(loc) = resp.header("Location") else {
                return;
            };
            let next = http::resolve_redirect_url(&cur, loc);
            if next.is_empty() || next == cur || !is_doubao_host(&next) {
                return;
            }
            cur = next;
            continue;
        }
        return;
    }
}

fn build_cookie_header(ttwid: &str, jar: &BTreeMap<String, String>) -> String {
    let mut merged = jar.clone();
    if !ttwid.trim().is_empty() {
        merged
            .entry("ttwid".to_string())
            .or_insert_with(|| ttwid.trim().to_string());
    }
    merged
        .iter()
        .map(|(k, v)| format!("{}={}", k, v))
        .collect::<Vec<_>>()
        .join("; ")
}

/// 规范化二维码 PNG data URI，防止双层 `data:image/png;base64,` 前缀。
pub fn normalize_qr_image(raw: &str) -> String {
    let mut q = raw.trim().to_string();
    if q.is_empty() {
        return String::new();
    }
    loop {
        let lower = q.to_ascii_lowercase();
        if !lower.starts_with("data:image/") {
            return format!("data:image/png;base64,{}", q);
        }
        let Some(comma) = q.find(',') else {
            return String::new();
        };
        let inner = &q[comma + 1..];
        if inner.to_ascii_lowercase().starts_with("data:image/") {
            q = inner.to_string();
        } else {
            return q;
        }
    }
}

fn ensure_ttwid() -> String {
    {
        let mgr = qr_manager().lock().unwrap();
        if !mgr.ttwid.is_empty() && now_secs().saturating_sub(mgr.ttwid_at_secs) < TTWID_TTL_SECS {
            return mgr.ttwid.clone();
        }
    }

    let body = format!(
        r#"{{"aid":{},"service":"www.doubao.com","host":"","unionHost":"","union":false,"needFid":false,"fid":""}}"#,
        AID
    );
    let headers = vec![
        ("Content-Type", "application/json".to_string()),
        ("Referer", "https://www.doubao.com/".to_string()),
        ("Accept", "application/json, text/plain, */*".to_string()),
        ("User-Agent", chrome_ua()),
    ];
    if let Ok(resp) = http::post_json(TTWID_URL, &headers, body.as_bytes(), HTTP_TIMEOUT_MS) {
        for raw in resp.set_cookies() {
            if let Some((k, v)) = parse_set_cookie_kv(&raw) {
                if k == "ttwid" {
                    let mut mgr = qr_manager().lock().unwrap();
                    mgr.ttwid = v.clone();
                    mgr.ttwid_at_secs = now_secs();
                    return v;
                }
            }
        }
    }
    qr_manager().lock().unwrap().ttwid.clone()
}

fn qr_headers(cookie: &str, csrf: Option<&str>) -> Vec<(&'static str, String)> {
    let mut h = vec![
        ("Accept", "application/json, text/plain, */*".to_string()),
        ("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8".to_string()),
        ("Referer", "https://www.doubao.com/chat/".to_string()),
        ("User-Agent", chrome_ua()),
        (
            "Sec-Ch-Ua",
            r#""Chromium";v="136", "Google Chrome";v="136""#.to_string(),
        ),
        ("Sec-Ch-Ua-Mobile", "?0".to_string()),
        ("Sec-Ch-Ua-Platform", r#""Windows""#.to_string()),
        ("Sec-Fetch-Dest", "empty".to_string()),
        ("Sec-Fetch-Mode", "cors".to_string()),
        ("Sec-Fetch-Site", "same-origin".to_string()),
    ];
    if !cookie.is_empty() {
        h.push(("Cookie", cookie.to_string()));
    }
    if let Some(c) = csrf {
        if !c.is_empty() {
            h.push(("X-Tt-Passport-Csrf-Token", c.to_string()));
        }
    }
    h
}

fn seed_login_cookies(ttwid: &str) -> BTreeMap<String, String> {
    let mut jar = BTreeMap::new();
    let mut headers = vec![
        (
            "Accept",
            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8".to_string(),
        ),
        (
            "Accept-Language",
            "zh-CN,zh;q=0.9,en;q=0.8".to_string(),
        ),
        ("User-Agent", chrome_ua()),
    ];
    let cookie = build_cookie_header(ttwid, &jar);
    if !cookie.is_empty() {
        headers.push(("Cookie", cookie));
    }
    if let Ok(resp) = http::get("https://www.doubao.com/", &headers, HTTP_TIMEOUT_MS) {
        absorb_set_cookies(&mut jar, &resp.set_cookies());
    }
    if !jar.contains_key("passport_csrf_token") {
        headers.retain(|(k, _)| !k.eq_ignore_ascii_case("cookie"));
        let cookie = build_cookie_header(ttwid, &jar);
        if !cookie.is_empty() {
            headers.push(("Cookie", cookie));
        }
        if let Ok(resp) = http::get(
            "https://www.doubao.com/passport/safe/csrf_token/?aid=497858",
            &headers,
            HTTP_TIMEOUT_MS,
        ) {
            absorb_set_cookies(&mut jar, &resp.set_cookies());
        }
    }
    jar
}

pub fn qr_start(_files_dir: &Path) -> Result<QrStartResult, String> {
    let ttwid = ensure_ttwid();
    let mut jar = seed_login_cookies(&ttwid);
    let ts = now_secs().to_string();
    let query = build_query(&[
        ("next", "https://www.doubao.com".to_string()),
        ("passport_jssdk_version", QR_SDK_VER.to_string()),
        ("passport_jssdk_type", QR_SDK_TYPE.to_string()),
        ("is_from_ttaccountsdk", "1".to_string()),
        ("aid", AID.to_string()),
        ("language", "zh".to_string()),
        ("account_app_language", "zh-CN".to_string()),
        ("ts", ts),
        ("multi_login", "1".to_string()),
        ("account_sdk_source", "web".to_string()),
    ]);
    let url = format!("{}?{}", QR_GET_URL, query);
    let cookie = build_cookie_header(&ttwid, &jar);
    let csrf = jar.get("passport_csrf_token").map(|s| s.as_str());
    let headers = qr_headers(&cookie, csrf);
    let resp = http::get(&url, &headers, HTTP_TIMEOUT_MS)?;
    if resp.status != 200 {
        return Err(format!("获取豆包二维码失败：HTTP {}", resp.status));
    }
    let val = resp.json()?;
    let data = &val["data"];
    let err_code = data["error_code"].as_i64().unwrap_or(0);
    if err_code != 0 {
        let desc = data["description"]
            .as_str()
            .or_else(|| val["message"].as_str())
            .unwrap_or("未知错误");
        return Err(format!("获取豆包二维码失败：{} (code={})", desc, err_code));
    }
    let token = data["token"].as_str().unwrap_or("").trim().to_string();
    let raw_qr = data["qrcode"].as_str().unwrap_or("").trim();
    let qr_url = data["qrcode_index_url"]
        .as_str()
        .unwrap_or("")
        .trim()
        .to_string();
    if token.is_empty() || raw_qr.is_empty() {
        return Err("获取豆包二维码失败：响应缺少 token 或 qrcode".to_string());
    }
    let qr_image = normalize_qr_image(raw_qr);
    let now = now_secs();
    let expire_time = data["expire_time"].as_u64().unwrap_or(0);
    let expires_at = if expire_time > now {
        expire_time
    } else {
        now + QR_DEFAULT_EXPIRY_SECS
    };
    let expires_in = expires_at.saturating_sub(now).max(10);

    absorb_set_cookies(&mut jar, &resp.set_cookies());

    let session = QrSession {
        token: token.clone(),
        qr_url: qr_url.clone(),
        expires_at_secs: expires_at,
        grace_until_secs: expires_at + QR_GRACE_PERIOD_SECS,
        cookie_jar: jar,
        confirmed_hint: None,
    };

    let mut mgr = qr_manager().lock().unwrap();
    mgr.clean_expired();
    mgr.sessions.insert(token.clone(), session);

    Ok(QrStartResult {
        token,
        qr_url,
        qr_image,
        expires_in,
    })
}

pub fn qr_poll(files_dir: &Path, token: &str) -> Result<QrPollResult, String> {
    let tok = token.trim();
    if tok.is_empty() {
        return Err("缺少扫码 token".to_string());
    }

    let (ttwid, session_snap) = {
        let mut mgr = qr_manager().lock().unwrap();
        let Some(s) = mgr.sessions.get(tok) else {
            return Ok(QrPollResult {
                status: "expired".to_string(),
                message: "二维码会话不存在或已过期，请重新获取".to_string(),
                account_hint: None,
                token: None,
                qr_image: None,
                qr_url: None,
                expires_in: None,
            });
        };
        if let Some(hint) = &s.confirmed_hint {
            return Ok(QrPollResult {
                status: "confirmed".to_string(),
                message: "豆包登录成功".to_string(),
                account_hint: Some(hint.clone()),
                token: None,
                qr_image: None,
                qr_url: None,
                expires_in: None,
            });
        }
        if now_secs() > s.grace_until_secs {
            mgr.sessions.remove(tok);
            return Ok(QrPollResult {
                status: "expired".to_string(),
                message: "二维码已过期，请重新获取".to_string(),
                account_hint: None,
                token: None,
                qr_image: None,
                qr_url: None,
                expires_in: None,
            });
        }
        (mgr.ttwid.clone(), s.clone())
    };

    let ts = now_secs().to_string();
    let query = build_query(&[
        ("next", "https://www.doubao.com".to_string()),
        ("token", session_snap.token.clone()),
        ("passport_jssdk_version", QR_SDK_VER.to_string()),
        ("passport_jssdk_type", QR_SDK_TYPE.to_string()),
        ("is_from_ttaccountsdk", "1".to_string()),
        ("aid", AID.to_string()),
        ("language", "zh".to_string()),
        ("account_app_language", "zh-CN".to_string()),
        ("ts", ts),
        ("p_ca", QR_P_CA.to_string()),
        ("p_ca_real", QR_P_CA_REAL.to_string()),
        ("multi_login", "1".to_string()),
        ("account_sdk_source", "web".to_string()),
    ]);
    let url = format!("{}?{}", QR_CHECK_URL, query);
    let cookie_hdr = build_cookie_header(&ttwid, &session_snap.cookie_jar);
    let csrf = session_snap
        .cookie_jar
        .get("passport_csrf_token")
        .map(|s| s.as_str());
    let headers = qr_headers(&cookie_hdr, csrf);

    let resp = http::get(&url, &headers, HTTP_TIMEOUT_MS)?;
    if resp.status != 200 {
        return Err(format!("轮询扫码状态失败：HTTP {}", resp.status));
    }
    let val = resp.json()?;
    let data = &val["data"];
    let err_code = data["error_code"].as_i64().unwrap_or(0);
    if err_code != 0 {
        if err_code == 2046 {
            qr_manager().lock().unwrap().sessions.remove(tok);
            return Ok(QrPollResult {
                status: "failed".to_string(),
                message: "豆包触发账号安全二次认证（2046），请改用设置页「豆包网页登录」在官方页面完成验证，或粘贴 Cookie".to_string(),
                account_hint: None,
                token: None,
                qr_image: None,
                qr_url: None,
                expires_in: None,
            });
        }
        if now_secs() > session_snap.expires_at_secs {
            qr_manager().lock().unwrap().sessions.remove(tok);
            return Ok(QrPollResult {
                status: "expired".to_string(),
                message: "二维码已过期，请重新获取".to_string(),
                account_hint: None,
                token: None,
                qr_image: None,
                qr_url: None,
                expires_in: None,
            });
        }
        let desc = data["description"]
            .as_str()
            .or_else(|| val["message"].as_str())
            .unwrap_or("扫码检查失败");
        return Ok(QrPollResult {
            status: "failed".to_string(),
            message: format!("{} (code={})", desc, err_code),
            account_hint: None,
            token: None,
            qr_image: None,
            qr_url: None,
            expires_in: None,
        });
    }

    let mut jar = session_snap.cookie_jar.clone();
    absorb_set_cookies(&mut jar, &resp.set_cookies());
    let raw_status = data["status"].as_str().unwrap_or("").trim();

    match raw_status {
        "confirm" | "confirmed" => {
            if let Some(redir) = data["redirect_url"].as_str() {
                absorb_redirect_query(&mut jar, redir);
                follow_confirm_redirect(redir, &ttwid, &mut jar);
            }
            let full_cookie = build_cookie_header(&ttwid, &jar);
            let status = set_cookie_raw(files_dir, &full_cookie)?;
            let mut mgr = qr_manager().lock().unwrap();
            if let Some(s) = mgr.sessions.get_mut(tok) {
                s.cookie_jar = jar;
                s.confirmed_hint = Some(status.account_hint.clone());
            }
            Ok(QrPollResult {
                status: "confirmed".to_string(),
                message: "豆包登录成功，凭据已保存".to_string(),
                account_hint: Some(status.account_hint),
                token: None,
                qr_image: None,
                qr_url: None,
                expires_in: None,
            })
        }
        "scanned" => {
            let mut mgr = qr_manager().lock().unwrap();
            if let Some(s) = mgr.sessions.get_mut(tok) {
                s.cookie_jar = jar;
            }
            Ok(QrPollResult {
                status: "scanned".to_string(),
                message: "已扫码，请在手机豆包/抖音 App 上确认登录".to_string(),
                account_hint: None,
                token: None,
                qr_image: None,
                qr_url: None,
                expires_in: None,
            })
        }
        "expired" => {
            let new_qr = data["qrcode"].as_str().unwrap_or("").trim();
            let new_tok = data["token"].as_str().unwrap_or("").trim();
            if !new_qr.is_empty() && !new_tok.is_empty() {
                let now = now_secs();
                let exp = data["expire_time"].as_u64().unwrap_or(0);
                let expires_at = if exp > now {
                    exp
                } else {
                    now + QR_DEFAULT_EXPIRY_SECS
                };
                let expires_in = expires_at.saturating_sub(now).max(10);
                let qr_img = normalize_qr_image(new_qr);
                let qr_u = data["qrcode_index_url"]
                    .as_str()
                    .unwrap_or(&session_snap.qr_url)
                    .to_string();
                let updated = QrSession {
                    token: new_tok.to_string(),
                    qr_url: qr_u.clone(),
                    expires_at_secs: expires_at,
                    grace_until_secs: expires_at + QR_GRACE_PERIOD_SECS,
                    cookie_jar: jar,
                    confirmed_hint: None,
                };
                let mut mgr = qr_manager().lock().unwrap();
                mgr.sessions.remove(tok);
                mgr.sessions.insert(new_tok.to_string(), updated);
                return Ok(QrPollResult {
                    status: "refreshed".to_string(),
                    message: "二维码已自动刷新，请重新扫码".to_string(),
                    account_hint: None,
                    token: Some(new_tok.to_string()),
                    qr_image: Some(qr_img),
                    qr_url: Some(qr_u),
                    expires_in: Some(expires_in),
                });
            }
            qr_manager().lock().unwrap().sessions.remove(tok);
            Ok(QrPollResult {
                status: "expired".to_string(),
                message: "二维码已过期，请重新获取".to_string(),
                account_hint: None,
                token: None,
                qr_image: None,
                qr_url: None,
                expires_in: None,
            })
        }
        _ => {
            let mut mgr = qr_manager().lock().unwrap();
            if let Some(s) = mgr.sessions.get_mut(tok) {
                s.cookie_jar = jar;
            }
            Ok(QrPollResult {
                status: "pending".to_string(),
                message: "等待扫码…".to_string(),
                account_hint: None,
                token: None,
                qr_image: None,
                qr_url: None,
                expires_in: None,
            })
        }
    }
}

// ───────────────────────── 音色列表 ─────────────────────────

pub fn list_voices() -> Vec<DoubaoVoice> {
    let raw: &[(&str, &str, &str, &str, &[&str])] = &[
        ("104", "zh_female_wenroutaozi_uranus_bigtts", "温柔桃子（升级版）", "女", &["温柔", "推荐"]),
        ("92865679864322", "zh_male_nuanxinshizhe_mars_bigtts", "磁性俊宇（升级版）", "男", &["帅气", "推荐"]),
        ("5238154621186", "zh_female_xiaohe_conversation_wvae_bigtts", "阳光甜妹（升级版）", "女", &["甜美"]),
        ("29798555618523394", "zh_female_wenroutaozi_v2_mars_bigtts", "温柔桃子（经典版）", "女", &["温柔"]),
        ("2", "zh_female_f261_conversation_wvae_bigtts", "邻家女孩", "女", &["耐心"]),
        ("28", "zh_female_sophie_conversation_wvae_bigtts", "魅力苏菲", "女", &["温柔"]),
        ("18770280826114", "zh_female_yuanqinvyou_wvae_bigtts", "撒娇学妹", "女", &["俏皮"]),
        ("76", "zh_male_linjiananhai_moon_bigtts", "邻家男孩", "男", &["自信"]),
        ("31", "zh_male_M100_conversation_wvae_bigtts", "悠悠君子", "男", &["谦虚"]),
        ("2341563809026", "zh_male_ahu_conversation_wvae_bigtts", "温暖阿虎", "男", &["阳光"]),
        ("2339979394818", "zh_male_m286_conversation_wvae_bigtts", "少年梓辛", "男", &["温柔"]),
        ("92790090331138", "zh_male_qingyiyuxuan_mars_bigtts", "阳光阿辰", "男", &["阳光"]),
        ("3971344832695810", "ICL_c021bc19bf92", "腹黑霸总", "男", &["磁性"]),
        ("3091791067128578", "ICL_e0b9b93ee322", "冷酷霸总", "男", &["磁性"]),
        ("15811456332290", "zh_male_aojiaobazong_wvae_bigtts", "傲娇霸总", "男", &["深情"]),
        ("18633266128130", "ICL_d4d40acd33dd", "霸道总裁", "男", &["霸道"]),
        ("20644528308581890", "zh_male_cheng_mars_bigtts", "温柔子言", "男", &["温柔"]),
        ("20633949137530626", "zh_male_litiebanzi_mars_bigtts", "率性阿哲", "男", &["直率"]),
        ("4305611392398338", "ICL_df4fc4d1ce4b", "温柔陆辰", "男", &["温柔"]),
        ("15998292245506", "zh_male_shenyeboke_wvae_bigtts", "深夜播客", "男", &["播客"]),
        ("3092232558775554", "ICL_6acf86286e24", "甜美小雪", "女", &["可爱"]),
        ("3092321416028418", "ICL_16cd9a58768e", "清冷阿梦", "女", &["成熟"]),
        ("1704007725058", "zh_male_dongfanghaoran_moon_bigtts", "东方浩然", "男", &["坚定"]),
        ("3092232804622850", "ICL_72afa6c5dc07", "病娇少爷", "男", &["戏剧"]),
        ("92617757524738", "zh_male_junlangxize_mars_bigtts", "清爽男大", "男", &["温柔"]),
        ("1551728731854082", "ICL_9b3bc6941076", "清朗宇澄", "男", &["帅气"]),
        ("1615285353850626", "ICL_932b3f52bf3d", "奶音俊少", "男", &["可爱"]),
        ("870127902216450", "ICL_5a413fbc14fc", "沉稳皓轩", "男", &["磁性"]),
        ("1551957662395650", "ICL_0ce6ef379e73", "温柔俊彦", "男", &["善良"]),
    ];
    raw.iter()
        .map(|(id, style_id, name, gender, tags)| DoubaoVoice {
            id: (*id).to_string(),
            style_id: (*style_id).to_string(),
            name: (*name).to_string(),
            gender: (*gender).to_string(),
            tags: tags.iter().map(|t| (*t).to_string()).collect(),
        })
        .collect()
}

fn resolve_style_id(voice: &str) -> String {
    let v = voice.trim();
    if v.is_empty() {
        return DEFAULT_VOICE.to_string();
    }
    for item in list_voices() {
        if item.style_id == v || item.id == v {
            return item.style_id;
        }
    }
    v.to_string()
}

// ───────────────────────── WebSocket 合成 ─────────────────────────

fn build_ws_url(speaker: &str, speed: f32, device_id: &str, web_id: &str) -> String {
    let clamped = speed.clamp(0.5, 2.0);
    let speech_rate = ((clamped - 1.0) * 100.0).round() as i32;
    let query = build_query(&[
        ("speaker", speaker.to_string()),
        ("format", "aac".to_string()),
        ("speech_rate", speech_rate.to_string()),
        ("pitch", "0".to_string()),
        ("version_code", VERSION_CODE.to_string()),
        ("language", "zh".to_string()),
        ("device_platform", "web".to_string()),
        ("aid", AID.to_string()),
        ("real_aid", AID.to_string()),
        ("pkg_type", "release_version".to_string()),
        ("pc_version", PC_VERSION.to_string()),
        ("samantha_web", "1".to_string()),
        ("use-olympus-account", "1".to_string()),
        ("region", "CN".to_string()),
        ("sys_region", "CN".to_string()),
        ("device_id", device_id.to_string()),
        ("web_id", web_id.to_string()),
        ("tea_uuid", web_id.to_string()),
        ("web_tab_id", random_uuid_v4()),
    ]);
    format!("{}?{}", WS_URL, query)
}

fn split_text_segments(text: &str, max_chars: usize) -> Vec<String> {
    let clean = text.trim();
    if clean.is_empty() {
        return Vec::new();
    }
    if clean.chars().count() <= max_chars {
        return vec![clean.to_string()];
    }
    let mut out = Vec::new();
    let mut buf = String::new();
    let mut buf_len = 0usize;
    let mut last_punct_byte: Option<usize> = None;

    for ch in clean.chars() {
        buf.push(ch);
        buf_len += 1;
        if matches!(ch, '。' | '！' | '？' | '!' | '?' | '；' | ';' | '\n') {
            last_punct_byte = Some(buf.len());
        }
        if buf_len >= max_chars {
            if let Some(cut) = last_punct_byte {
                let head = buf[..cut].trim().to_string();
                let tail = buf[cut..].trim().to_string();
                if !head.is_empty() {
                    out.push(head);
                }
                buf = tail;
                buf_len = buf.chars().count();
                last_punct_byte = None;
            } else {
                let head = buf.trim().to_string();
                if !head.is_empty() {
                    out.push(head);
                }
                buf.clear();
                buf_len = 0;
                last_punct_byte = None;
            }
        }
    }
    let rem = buf.trim();
    if !rem.is_empty() {
        out.push(rem.to_string());
    }
    out
}

fn is_interrupted(flag: Option<&AtomicBool>) -> bool {
    flag.map(|f| f.load(Ordering::Acquire)).unwrap_or(false)
}

fn classify_handshake_http_error(status: u16, body: &str) -> SynthError {
    if body.contains("710012001")
        || body.to_ascii_lowercase().contains("login invalid")
        || status == 401
        || status == 403
    {
        return SynthError::AuthExpired(
            "豆包语音登录已过期，请在设置页重新扫码或更新 Cookie".to_string(),
        );
    }
    if body.contains("710020202") {
        return SynthError::AuthExpired(
            "豆包 Cookie 无效或与当前网络不匹配（710020202），请重新登录".to_string(),
        );
    }
    let preview: String = body.chars().take(120).collect();
    SynthError::Transient(format!(
        "豆包 TTS 握手失败（HTTP {}）：{}",
        status,
        if preview.is_empty() { "无响应体" } else { &preview }
    ))
}

fn synthesize_segment_once(
    cookie: &str,
    speaker: &str,
    speed: f32,
    text: &str,
    device_id: &str,
    web_id: &str,
    interrupt: Option<&AtomicBool>,
) -> Result<Vec<u8>, SynthError> {
    if is_interrupted(interrupt) {
        return Err(SynthError::Interrupted);
    }

    let ws_url = build_ws_url(speaker, speed, device_id, web_id);
    let mut req = ws_url
        .into_client_request()
        .map_err(|e| SynthError::Other(format!("构造豆包 TTS 地址失败：{}", e)))?;
    {
        let h = req.headers_mut();
        let headers = [
            ("Origin", "https://www.doubao.com".to_string()),
            ("Referer", "https://www.doubao.com/".to_string()),
            ("Accept-Language", "zh,zh-CN;q=0.9".to_string()),
            ("Cache-Control", "no-cache".to_string()),
            ("User-Agent", chrome_ua()),
            ("Cookie", cookie.to_string()),
        ];
        for (k, v) in headers {
            let name = tungstenite::http::HeaderName::try_from(k)
                .map_err(|e| SynthError::Other(format!("请求头 {} 非法：{}", k, e)))?;
            let val = tungstenite::http::HeaderValue::try_from(v.as_str())
                .map_err(|e| SynthError::Other(format!("请求头 {} 值非法：{}", k, e)))?;
            h.insert(name, val);
        }
    }

    let mode = tungstenite::client::uri_mode(req.uri())
        .map_err(|e| SynthError::Other(format!("WebSocket 协议无效：{}", e)))?;
    let host = req
        .uri()
        .host()
        .ok_or_else(|| SynthError::Other("豆包 TTS 地址缺少主机名".to_string()))?;
    let port = req.uri().port_u16().unwrap_or(match mode {
        Mode::Plain => 80,
        Mode::Tls => 443,
    });
    let addrs: Vec<_> = (host, port)
        .to_socket_addrs()
        .map_err(|e| SynthError::Transient(format!("豆包 TTS 域名解析失败：{}", e)))?
        .collect();
    if addrs.is_empty() {
        return Err(SynthError::Transient("豆包 TTS 域名解析无结果".to_string()));
    }

    let mut tcp = None;
    let mut last_err = String::new();
    for addr in addrs {
        if is_interrupted(interrupt) {
            return Err(SynthError::Interrupted);
        }
        match TcpStream::connect_timeout(&addr, WS_CONNECT_TIMEOUT) {
            Ok(s) => {
                tcp = Some(s);
                break;
            }
            Err(e) => last_err = e.to_string(),
        }
    }
    let stream = tcp
        .ok_or_else(|| SynthError::Transient(format!("连接豆包 TTS 失败：{}", last_err)))?;
    let _ = stream.set_nodelay(true);
    let _ = stream.set_read_timeout(Some(WS_CONNECT_TIMEOUT));
    let _ = stream.set_write_timeout(Some(WS_CONNECT_TIMEOUT));

    let (mut ws, _resp) = match tungstenite::client_tls_with_config(req, stream, None, None) {
        Ok(pair) => pair,
        Err(tungstenite::HandshakeError::Failure(tungstenite::Error::Http(resp))) => {
            let status = resp.status().as_u16();
            let body = resp
                .body()
                .as_deref()
                .map(|b| String::from_utf8_lossy(b).into_owned())
                .unwrap_or_default();
            return Err(classify_handshake_http_error(status, &body));
        }
        Err(e) => {
            return Err(SynthError::Transient(format!("豆包 TTS 握手失败：{}", e)));
        }
    };

    // 切到短读超时以便轮询 interrupt 标志
    let slice = Some(Duration::from_millis(WS_READ_SLICE_MS));
    match ws.get_ref() {
        MaybeTlsStream::Plain(s) => {
            let _ = s.set_read_timeout(slice);
        }
        MaybeTlsStream::Rustls(s) => {
            let _ = s.get_ref().set_read_timeout(slice);
        }
        _ => {}
    }

    let text_msg = json!({ "event": "text", "text": text }).to_string();
    let finish_msg = json!({ "event": "finish" }).to_string();
    ws.send(Message::Text(text_msg))
        .map_err(|e| SynthError::Transient(format!("发送 TTS 文本失败：{}", e)))?;
    ws.send(Message::Text(finish_msg))
        .map_err(|e| SynthError::Transient(format!("发送 TTS 结束帧失败：{}", e)))?;

    let timeout_ms = 25_000u64 + (text.chars().count() as u64) * 120;
    let deadline = Instant::now() + Duration::from_millis(timeout_ms);
    let mut raw_audio: Vec<u8> = Vec::new();

    loop {
        if is_interrupted(interrupt) {
            let _ = ws.close(None);
            return Err(SynthError::Interrupted);
        }
        if Instant::now() >= deadline {
            let _ = ws.close(None);
            if !raw_audio.is_empty() {
                break;
            }
            return Err(SynthError::Transient("豆包 TTS 合成超时".to_string()));
        }

        match ws.read() {
            Ok(Message::Text(txt)) => {
                if let Some(err) = handle_ws_event(&txt)? {
                    if err {
                        break;
                    }
                }
            }
            Ok(Message::Binary(bin)) => {
                if bin.first() == Some(&b'{') {
                    if let Ok(txt) = std::str::from_utf8(&bin) {
                        if let Ok(v) = serde_json::from_str::<Value>(txt) {
                            if v.get("event").and_then(|e| e.as_str()).is_some() {
                                if let Some(done) = handle_ws_event(txt)? {
                                    if done {
                                        break;
                                    }
                                }
                                continue;
                            }
                        }
                    }
                }
                raw_audio.extend_from_slice(&bin);
            }
            Ok(Message::Ping(p)) => {
                let _ = ws.send(Message::Pong(p));
            }
            Ok(Message::Pong(_)) => {}
            Ok(Message::Close(_)) => break,
            Ok(Message::Frame(_)) => {}
            Err(tungstenite::Error::Io(ref e))
                if matches!(
                    e.kind(),
                    std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
                ) =>
            {
                continue;
            }
            Err(tungstenite::Error::ConnectionClosed)
            | Err(tungstenite::Error::AlreadyClosed) => break,
            Err(e) => {
                if !raw_audio.is_empty() {
                    break;
                }
                return Err(SynthError::Transient(format!("读取豆包 TTS 响应失败：{}", e)));
            }
        }
    }

    let _ = ws.close(None);
    if raw_audio.is_empty() {
        return Err(SynthError::Transient("豆包 TTS 未返回音频数据".to_string()));
    }
    Ok(raw_audio)
}

/// 解析服务端 JSON 事件；返回 `Ok(Some(true))` 表示 `finish` 正常结束。
fn handle_ws_event(txt: &str) -> Result<Option<bool>, SynthError> {
    let Ok(v) = serde_json::from_str::<Value>(txt) else {
        return Ok(None);
    };
    let ev = v["event"].as_str().unwrap_or("");
    match ev {
        "open_success" | "sentence_start" | "sentence_end" | "synthesis_started" => Ok(None),
        "finish" => Ok(Some(true)),
        _ => {
            let code = v["code"].as_i64().unwrap_or(0);
            let msg = v["error"]
                .as_str()
                .or_else(|| v["message"].as_str())
                .or_else(|| v["msg"].as_str())
                .unwrap_or("");
            if ev == "error" || (code != 0 && code != 200) {
                let lower = msg.to_ascii_lowercase();
                if code == 710012001 || lower.contains("login invalid") {
                    return Err(SynthError::AuthExpired(
                        "豆包语音登录已过期，请重新扫码或更新 Cookie".to_string(),
                    ));
                }
                if code == 4001 || lower.contains("block") {
                    return Err(SynthError::Blocked(format!(
                        "豆包语音触发频控（{}）：{}",
                        code, msg
                    )));
                }
                if code == 429 || lower.contains("rate") || lower.contains("limit") {
                    return Err(SynthError::RateLimit(format!(
                        "豆包语音请求过于频繁（{}）：{}",
                        code, msg
                    )));
                }
                return Err(SynthError::Transient(format!(
                    "豆包语音合成错误（{}）：{}",
                    code, msg
                )));
            }
            Ok(None)
        }
    }
}

// ───────────────────────── 音频解码（AAC / MP3 / WAV → PCM16） ─────────────────────────

fn detect_extension_hint(data: &[u8]) -> &'static str {
    if data.len() >= 4 && &data[..4] == b"RIFF" {
        return "wav";
    }
    if data.len() >= 3 && &data[..3] == b"ID3" {
        return "mp3";
    }
    if data.len() >= 2 && data[0] == 0xFF {
        if (data[1] & 0xF6) == 0xF0 {
            return "aac";
        }
        if (data[1] & 0xE0) == 0xE0 {
            return "mp3";
        }
    }
    if data.len() >= 8 && &data[4..8] == b"ftyp" {
        return "m4a";
    }
    "aac"
}

/// 将豆包返回的 ADTS AAC / MP3 / M4A / WAV 字节解码为 16-bit 单声道 PCM。
pub fn decode_audio_to_pcm(data: &[u8]) -> Result<TtsPcm, String> {
    if data.is_empty() {
        return Err("豆包 TTS 返回空音频".to_string());
    }
    if data.len() >= 4 && &data[..4] == b"RIFF" {
        let (rate, pcm) = wav::decode_wav_pcm16(data)?;
        if pcm.is_empty() {
            return Err("豆包 TTS WAV 音频为空".to_string());
        }
        return Ok(TtsPcm {
            sample_rate: if rate == 0 { 24_000 } else { rate },
            pcm,
        });
    }

    let ext = detect_extension_hint(data);
    let cursor = Cursor::new(data.to_vec());
    let mss = MediaSourceStream::new(Box::new(cursor), Default::default());
    let mut hint = Hint::new();
    hint.with_extension(ext);

    let probed = symphonia::default::get_probe()
        .format(
            &hint,
            mss,
            &FormatOptions::default(),
            &MetadataOptions::default(),
        )
        .map_err(|e| format!("解码豆包音频容器失败（{}）：{}", ext, e))?;

    let mut format = probed.format;
    let track = format
        .tracks()
        .iter()
        .find(|t| t.codec_params.codec != CODEC_TYPE_NULL)
        .ok_or_else(|| "豆包音频流未找到有效音轨".to_string())?;
    let track_id = track.id;
    let codec_params = track.codec_params.clone();
    let mut sample_rate = codec_params.sample_rate.unwrap_or(24_000);

    let mut decoder = symphonia::default::get_codecs()
        .make(&codec_params, &DecoderOptions::default())
        .map_err(|e| format!("初始化豆包音频解码器失败：{}", e))?;

    let mut pcm_mono: Vec<i16> = Vec::new();
    let mut sample_buf: Option<SampleBuffer<i16>> = None;

    loop {
        let packet = match format.next_packet() {
            Ok(p) => p,
            Err(SymphoniaError::IoError(ref e))
                if e.kind() == std::io::ErrorKind::UnexpectedEof =>
            {
                break;
            }
            Err(SymphoniaError::ResetRequired) => break,
            Err(_) => break,
        };
        if packet.track_id() != track_id {
            continue;
        }
        match decoder.decode(&packet) {
            Ok(decoded) => {
                let spec = *decoded.spec();
                if spec.rate > 0 {
                    sample_rate = spec.rate;
                }
                let channels = spec.channels.count().max(1);
                let needed = decoded.capacity() as u64;
                let sbuf = match &mut sample_buf {
                    Some(b) if b.capacity() >= decoded.capacity() * channels => b,
                    slot => {
                        *slot = Some(SampleBuffer::<i16>::new(needed, spec));
                        slot.as_mut().unwrap()
                    }
                };
                sbuf.copy_interleaved_ref(decoded);
                let interleaved = sbuf.samples();
                if channels == 1 {
                    pcm_mono.extend_from_slice(interleaved);
                } else {
                    for frame in interleaved.chunks(channels) {
                        let sum: i32 = frame.iter().map(|&s| s as i32).sum();
                        pcm_mono.push((sum / channels as i32).clamp(i16::MIN as i32, i16::MAX as i32) as i16);
                    }
                }
            }
            Err(SymphoniaError::DecodeError(_)) => continue,
            Err(_) => break,
        }
    }

    if pcm_mono.is_empty() {
        return Err("豆包音频解码结果为空".to_string());
    }
    Ok(TtsPcm {
        sample_rate,
        pcm: pcm_mono,
    })
}

/// 合成语音（自动加载本地凭据、按段合成、失败轮换设备参数重试、纯 Rust 解码 PCM）。
pub fn synthesize(
    files_dir: &Path,
    voice: &str,
    speed: f32,
    text: &str,
    interrupt: Option<&AtomicBool>,
) -> Result<TtsPcm, String> {
    let creds = load_creds(files_dir)
        .ok_or_else(|| "豆包语音尚未登录，请先点「豆包网页登录」或手动输入 Cookie".to_string())?;
    let segments = split_text_segments(text, MAX_SEGMENT_CHARS);
    if segments.is_empty() {
        return Err("没有要合成的文本".to_string());
    }
    let speaker = resolve_style_id(voice);
    let mut combined_rate: Option<u32> = None;
    let mut combined_pcm: Vec<i16> = Vec::new();

    for seg in segments {
        if is_interrupted(interrupt) {
            return Err("语音合成已中断".to_string());
        }
        let mut last_err = SynthError::Other("未知错误".to_string());
        let mut got_raw: Option<Vec<u8>> = None;

        for attempt in 0..=MAX_RETRIES {
            if is_interrupted(interrupt) {
                return Err("语音合成已中断".to_string());
            }
            let device_id = random_hex(32);
            let web_id = random_hex(32);
            match synthesize_segment_once(
                &creds.cookie,
                &speaker,
                speed,
                &seg,
                &device_id,
                &web_id,
                interrupt,
            ) {
                Ok(raw) => {
                    got_raw = Some(raw);
                    break;
                }
                Err(e) => {
                    let retryable = matches!(
                        e,
                        SynthError::Blocked(_) | SynthError::RateLimit(_) | SynthError::Transient(_)
                    );
                    let wait_ms = match &e {
                        SynthError::RateLimit(_) => 1200 * (attempt as u64 + 1),
                        _ => 400 * (attempt as u64 + 1),
                    };
                    last_err = e;
                    if !retryable || attempt >= MAX_RETRIES {
                        break;
                    }
                    // 分片等待，打断时及时退出
                    let mut slept = 0u64;
                    while slept < wait_ms {
                        if is_interrupted(interrupt) {
                            return Err("语音合成已中断".to_string());
                        }
                        let step = (wait_ms - slept).min(100);
                        std::thread::sleep(Duration::from_millis(step));
                        slept += step;
                    }
                }
            }
        }

        let raw = got_raw.ok_or_else(|| last_err.into_message())?;
        let decoded = decode_audio_to_pcm(&raw)?;
        match combined_rate {
            None => {
                combined_rate = Some(decoded.sample_rate);
                combined_pcm.extend_from_slice(&decoded.pcm);
            }
            Some(base_rate) if base_rate == decoded.sample_rate => {
                combined_pcm.extend_from_slice(&decoded.pcm);
            }
            Some(base_rate) => {
                let f = crate::dsp::resample::to_f32(&decoded.pcm);
                let r = crate::dsp::resample::resample_linear(&f, decoded.sample_rate, base_rate);
                combined_pcm.extend_from_slice(&crate::dsp::resample::to_i16(&r));
            }
        }
    }

    Ok(TtsPcm {
        sample_rate: combined_rate.unwrap_or(24_000),
        pcm: combined_pcm,
    })
}

// ───────────────────────── 单元测试 ─────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_dir(tag: &str) -> PathBuf {
        let p = std::env::temp_dir().join(format!(
            "tangbao_doubao_tts_test_{}_{}",
            tag,
            next_u64()
        ));
        let _ = fs::create_dir_all(&p);
        p
    }

    #[test]
    fn clean_cookie_strips_prefix_newlines_and_deduplicates() {
        let raw = "  Cookie: ttwid=abc123;\r\nsessionid=secret9999; ttwid=abc456; badpair  ";
        let (norm, hint) = clean_and_validate_cookie(raw).unwrap();
        assert!(norm.contains("sessionid=secret9999"));
        assert!(norm.contains("ttwid=abc456"));
        assert!(!norm.contains("abc123"));
        assert!(hint.contains("****9999"));
        assert!(!hint.contains("secret9999"));
    }

    #[test]
    fn clean_cookie_rejects_missing_auth_keys() {
        let err = clean_and_validate_cookie("ttwid=only_ttwid; foo=bar").unwrap_err();
        assert!(err.contains("sessionid"));
        assert!(clean_and_validate_cookie("   ").is_err());
    }

    #[test]
    fn creds_save_load_status_and_clear_roundtrip() {
        let dir = temp_dir("creds");
        assert!(!status_summary(&dir).logged_in);

        let st = set_cookie_raw(&dir, "Cookie: sid_tt=my_token_8888; ttwid=123").unwrap();
        assert!(st.logged_in);
        assert!(st.account_hint.contains("****8888"));
        assert!(st.updated_at_ms > 0);

        let st2 = status_summary(&dir);
        assert!(st2.logged_in);
        assert_eq!(st2.account_hint, st.account_hint);

        let loaded = load_creds(&dir).unwrap();
        assert!(loaded.cookie.contains("sid_tt=my_token_8888"));

        clear_creds(&dir).unwrap();
        assert!(!status_summary(&dir).logged_in);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn migrates_legacy_tts_credentials_to_shared_file_for_llm_and_tts() {
        let dir = temp_dir("legacy_creds");
        let legacy = legacy_cred_path(&dir);
        fs::write(
            &legacy,
            r#"{"cookie":"sessionid=legacy-shared-token; ttwid=123","accountHint":"legacy","updatedAtMs":1}"#,
        )
        .unwrap();
        assert!(!cred_path(&dir).exists());
        let cookie = cookie_header(&dir).unwrap();
        assert!(cookie.contains("sessionid=legacy-shared-token"));
        assert!(cred_path(&dir).exists(), "读取旧文件后应写入共享新文件");
        assert!(!legacy.exists(), "迁移完成后旧文件应被清理");
        assert!(load_creds(&dir).is_some());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn doubao_host_guard_matches_only_doubao_domains() {
        assert!(is_doubao_host("https://www.doubao.com/passport/x?y=1"));
        assert!(is_doubao_host("https://doubao.com"));
        assert!(is_doubao_host("http://www.doubao.com:443/a"));
        assert!(!is_doubao_host("https://doubao.com.evil.example/"));
        assert!(!is_doubao_host("https://evil.example/?doubao.com"));
        assert!(!is_doubao_host("//notdoubao.example/x"));
        assert!(!is_doubao_host(""));
        assert!(!is_doubao_host("/relative"));
    }

    #[test]
    fn qr_headers_include_cookie_and_csrf_token() {
        let headers = qr_headers("ttwid=abc; passport_csrf_token=csrf123", Some("csrf123"));
        assert!(headers
            .iter()
            .any(|(k, v)| *k == "Cookie" && v.contains("ttwid=abc")));
        assert!(headers
            .iter()
            .any(|(k, v)| *k == "X-Tt-Passport-Csrf-Token" && v == "csrf123"));
    }

    #[test]
    fn redirect_query_params_merge_into_cookie_jar_except_next() {        let mut jar = BTreeMap::new();
        jar.insert("keep".to_string(), "1".to_string());
        absorb_redirect_query(
            &mut jar,
            "https://www.doubao.com/passport/redirect?next=https%3A%2F%2Fwww.doubao.com&sessionid=abc&sid_tt=def#frag",
        );
        assert_eq!(jar.get("sessionid").map(String::as_str), Some("abc"));
        assert_eq!(jar.get("sid_tt").map(String::as_str), Some("def"));
        assert!(!jar.contains_key("next"));
        assert_eq!(jar.get("keep").map(String::as_str), Some("1"));
    }

    #[test]
    fn normalize_qr_image_handles_raw_and_double_prefix() {
        assert_eq!(
            normalize_qr_image("iVBORw0KGgo="),
            "data:image/png;base64,iVBORw0KGgo="
        );
        assert_eq!(
            normalize_qr_image("data:image/png;base64,iVBORw0KGgo="),
            "data:image/png;base64,iVBORw0KGgo="
        );
        assert_eq!(
            normalize_qr_image("data:image/png;base64,data:image/png;base64,iVBORw0KGgo="),
            "data:image/png;base64,iVBORw0KGgo="
        );
    }

    #[test]
    fn ws_url_contains_required_sdk_params_and_speed_mapping() {
        let url = build_ws_url(DEFAULT_VOICE, 1.25, "dev123", "web456");
        assert!(url.starts_with(WS_URL));
        assert!(url.contains("format=aac"));
        assert!(url.contains("speech_rate=25"));
        assert!(url.contains("aid=497858"));
        assert!(url.contains("real_aid=497858"));
        assert!(url.contains("use-olympus-account=1"));
        assert!(url.contains("tea_uuid=web456"));
    }

    #[test]
    fn handshake_and_event_error_classification() {
        let e1 = classify_handshake_http_error(200, r#"{"code":710012001,"msg":"登录已过期"}"#);
        assert!(matches!(e1, SynthError::AuthExpired(_)));

        let e2 = classify_handshake_http_error(200, r#"{"code":710020202,"msg":"系统错误"}"#);
        assert!(matches!(e2, SynthError::AuthExpired(_)));

        assert_eq!(handle_ws_event(r#"{"event":"open_success"}"#).unwrap(), None);
        assert_eq!(handle_ws_event(r#"{"event":"finish"}"#).unwrap(), Some(true));
        assert!(matches!(
            handle_ws_event(r#"{"event":"error","code":4001,"message":"blocked"}"#),
            Err(SynthError::Blocked(_))
        ));
        assert!(matches!(
            handle_ws_event(r#"{"event":"error","code":429,"message":"rate limit"}"#),
            Err(SynthError::RateLimit(_))
        ));
    }

    #[test]
    fn decode_wav_and_detect_hints() {
        let wav_bytes = wav::encode_wav_pcm16(&[100, -200, 300], 24_000, 1);
        let pcm = decode_audio_to_pcm(&wav_bytes).unwrap();
        assert_eq!(pcm.sample_rate, 24_000);
        assert_eq!(pcm.pcm, vec![100, -200, 300]);

        assert_eq!(detect_extension_hint(&[0xFF, 0xF1, 0x50, 0x80]), "aac");
        assert_eq!(detect_extension_hint(b"ID3\x03\x00"), "mp3");
        assert_eq!(detect_extension_hint(b"RIFF\x00\x00\x00\x00"), "wav");
    }

    #[test]
    fn split_segments_prefers_sentence_boundaries() {
        let text = "第一句话说完啦。第二句话也很长很长！第三句收尾。";
        let segs = split_text_segments(text, 12);
        assert!(segs.len() >= 2);
        assert!(segs[0].ends_with('。'));
        assert_eq!(segs.join(""), text);
    }

    #[test]
    fn voices_list_includes_default() {
        let vs = list_voices();
        assert!(vs.len() >= 20);
        assert_eq!(vs[0].style_id, DEFAULT_VOICE);
        assert_eq!(resolve_style_id("104"), DEFAULT_VOICE);
        assert_eq!(resolve_style_id(""), DEFAULT_VOICE);
    }
}
