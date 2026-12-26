//! 豆包输入法 ASR（端侧直连链路，只负责「录音 → 文本」）。
//!
//! 协议来自 `John-L-CN/doubaoime-asr-reverse` 对豆包输入法 1.5.10 APK 的逆向：
//! 1. `POST log.snssdk.com/service/2/device_register/` 匿名注册 → `device_id`
//! 2. `POST is.snssdk.com/service/settings/v3/` 取 `asr_config.app_key` 当 token
//! 3. `wss://frontier-audio-ime-ws.doubao.com/ocean/api/v1/ws?aid=401734&device_id=…`
//!    Protobuf 二进制帧；`audio_info.format = "pcm"` 时直接上传 16 kHz / 单声道 /
//!    i16 PCM（20 ms 帧 = 320 采样 = 640 字节），无需额外压缩编码。
//!
//! 凭据（匿名设备 + token）存 `{files_dir}/doubao_asr_credentials.json`，不入库、不上报。

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde_json::{json, Value};

use crate::net::http;
use crate::net::ws::{WsConn, WsEvent};

// ───────────────────────── 协议常量 ─────────────────────────

const REGISTER_URL: &str = "https://log.snssdk.com/service/2/device_register/";
const SETTINGS_URL: &str = "https://is.snssdk.com/service/settings/v3/";
const WS_BASE: &str = "wss://frontier-audio-ime-ws.doubao.com/ocean/api/v1/ws";
/// 豆包输入法「智能文字整理 / 语音输入智能纠错」二次处理接口（scene=6，实测唯一可用值）。
const ORGANIZE_URL: &str = "https://ime.doubao.com/api/v2/ai/text_organization";
const ORGANIZE_SCENE: i64 = 6;
const ORGANIZE_TIMEOUT_MS: u64 = 20_000;

const AID: &str = "401734";
const APP_NAME: &str = "oime";
const CHANNEL: &str = "official";
const VERSION_CODE: &str = "100510012";
const VERSION_NAME: &str = "1.5.10";
/// 输入法客户端 UA（Cronet / TTNet），服务端看这个判断请求来源。
const USER_AGENT: &str = "com.bytedance.android.doubaoime/100510012 (Linux; U; Android 16; en_US; Pixel 7 Pro; Build/BP2A.250605.031.A2; Cronet/TTNetVersion:94cf429a 2025-11-17 QuicVersion:1f89f732 2025-05-08)";
/// 取 token 的 form body；`x-ss-stub` 是它的小写 md5 大写十六进制。
const SETTINGS_BODY: &str = "body=null";
const X_SS_STUB: &str = "46C03B52742B3F2615A3ABDF1636B754";

/// Audio `extra.app_name`：来自客户端的场景字段，实测 `com.android.chrome` 可过。
const SESSION_APP_NAME: &str = "com.android.chrome";

const CONNECT_TIMEOUT_MS: u64 = 12_000;
const SESSION_TIMEOUT_MS: u64 = 60_000;
const READ_SLICE_MS: u64 = 2_000;

/// 瞬时服务端/网络故障退避重试间隔（毫秒）：保留原凭据，不触发重注册。
const TRANSIENT_BACKOFF_MS: &[u64] = &[350, 900];

/// 采样率固定 16 kHz；20 ms 一帧。
const SAMPLE_RATE: u32 = 16_000;
const FRAME_SAMPLES: usize = 320;
const FRAME_BYTES: usize = FRAME_SAMPLES * 2;

#[derive(Clone, Debug, PartialEq, Eq)]
enum AsrError {
    /// 服务端正常结束会话，但未识别出有效语音（静音/纯环境噪音）。
    NoSpeech,
    /// 服务端瞬时故障或网络抖动（如 50700000 service discovery failure、5xx、WS 断连/超时）。
    Transient(String),
    /// 凭据/token 失效、配额或风控类错误（400xxxxx–499xxxxx、401/403 等）。
    AuthOrQuota(String),
    /// 其他不可重试错误。
    Other(String),
}

impl AsrError {
    fn into_message(self) -> String {
        match self {
            AsrError::NoSpeech => "没有识别到语音".to_string(),
            AsrError::Transient(m) | AsrError::AuthOrQuota(m) | AsrError::Other(m) => m,
        }
    }
}

fn classify_server_error(status_code: i32, status_message: &str, step: Option<&str>) -> AsrError {
    let suffix = resp_suffix(status_code, status_message);
    let msg = match step {
        Some(s) => format!("豆包{}失败：{}", s, suffix),
        None => format!("豆包语音识别失败：{}", suffix),
    };
    let lower = status_message.to_ascii_lowercase();
    if status_code >= 50_000_000
        || lower.contains("service discovery")
        || lower.contains("rpc error")
        || lower.contains("backend")
        || lower.contains("timeout")
        || lower.contains("temporarily")
        || lower.contains("unavailable")
        || lower.contains("overload")
        || lower.contains("internal")
    {
        return AsrError::Transient(msg);
    }
    if (40_000_000..50_000_000).contains(&status_code)
        || lower.contains("token")
        || lower.contains("auth")
        || lower.contains("unauthorized")
        || lower.contains("forbidden")
        || lower.contains("expired")
        || lower.contains("quota")
        || lower.contains("invalid device")
        || lower.contains("risk")
        || lower.contains("limit")
    {
        return AsrError::AuthOrQuota(msg);
    }
    AsrError::Other(msg)
}

fn classify_transport_error(err: String) -> AsrError {
    let lower = err.to_ascii_lowercase();
    if lower.contains("401")
        || lower.contains("403")
        || lower.contains("unauthorized")
        || lower.contains("forbidden")
    {
        AsrError::AuthOrQuota(err)
    } else {
        AsrError::Transient(err)
    }
}

// ───────────────────────── 凭据 ─────────────────────────

#[derive(Clone, Debug, Default, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct Creds {
    device_id: String,
    install_id: String,
    cdid: String,
    openudid: String,
    clientudid: String,
    token: String,
}

fn creds_path(files_dir: &Path) -> PathBuf {
    files_dir.join("doubao_asr_credentials.json")
}

fn load_creds(path: &Path) -> Option<Creds> {
    let raw = fs::read_to_string(path).ok()?;
    let c: Creds = serde_json::from_str(&raw).ok()?;
    if c.device_id.trim().is_empty() || c.token.trim().is_empty() {
        return None;
    }
    Some(c)
}

fn save_creds(path: &Path, creds: &Creds) -> Result<(), String> {
    if let Some(dir) = path.parent() {
        let _ = fs::create_dir_all(dir);
    }
    let body = serde_json::to_string_pretty(creds)
        .map_err(|e| format!("保存豆包识别凭据失败：{}", e))?;
    fs::write(path, body).map_err(|e| format!("保存豆包识别凭据失败：{}", e))?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(path, fs::Permissions::from_mode(0o600));
    }
    Ok(())
}

// ───────────────────────── 小工具 ─────────────────────────

fn url_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len() * 2);
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char)
            }
            _ => {
                out.push('%');
                out.push_str(&format!("{:02X}", b));
            }
        }
    }
    out
}

fn query_string(pairs: &[(&str, String)]) -> String {
    pairs
        .iter()
        .map(|(k, v)| format!("{}={}", url_encode(k), url_encode(v)))
        .collect::<Vec<_>>()
        .join("&")
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// 16 字节伪随机（time + 进程内计数器 + splitmix64），不引入 rand。
fn random_bytes16(salt: u64) -> [u8; 16] {
    static CTR: AtomicU64 = AtomicU64::new(0);
    let t = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0);
    let c = CTR.fetch_add(1, Ordering::Relaxed);
    let mut x = t ^ c.wrapping_mul(0x9E37_79B9_7F4A_7C15) ^ (std::process::id() as u64).rotate_left(17) ^ salt;
    let mut out = [0u8; 16];
    for chunk in out.chunks_mut(8) {
        x = x.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = x;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        z ^= z >> 31;
        chunk.copy_from_slice(&z.to_le_bytes());
    }
    out
}

fn hex_lower(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{:02x}", b)).collect()
}

fn random_uuid() -> String {
    let mut b = random_bytes16(0x00A5);
    b[6] = (b[6] & 0x0F) | 0x40;
    b[8] = (b[8] & 0x3F) | 0x80;
    format!(
        "{}-{}-{}-{}-{}",
        hex_lower(&b[0..4]),
        hex_lower(&b[4..6]),
        hex_lower(&b[6..8]),
        hex_lower(&b[8..10]),
        hex_lower(&b[10..16])
    )
}

fn random_openudid() -> String {
    hex_lower(&random_bytes16(0x00B6))
}

fn id_string(v: &Value) -> Option<String> {
    match v {
        Value::String(s) if !s.trim().is_empty() => Some(s.clone()),
        Value::Number(n) => Some(n.to_string()),
        _ => None,
    }
}

fn resp_suffix(code: i32, message: &str) -> String {
    let mut s = message.trim().to_string();
    if code != 0 {
        if s.is_empty() {
            s = format!("code {}", code);
        } else {
            s = format!("{}（code {}）", s, code);
        }
    }
    s
}

// ───────────────────────── 注册 / token ─────────────────────────

/// 匿名设备注册，再取 ASR token，成功后写回凭据文件。
fn register_and_fetch(path: &Path) -> Result<Creds, String> {
    let cdid = random_uuid();
    let openudid = random_openudid();
    let clientudid = random_uuid();

    let params = query_string(&[
        ("device_platform", "android".into()),
        ("os", "android".into()),
        ("resolution", "1080*2400".into()), // '*' 会被编码成 %2A，服务端可接受
        ("dpi", "420".into()),
        ("device_type", "Pixel 7 Pro".into()),
        ("device_brand", "google".into()),
        ("language", "zh".into()),
        ("os_api", "34".into()),
        ("os_version", "16".into()),
        ("channel", CHANNEL.into()),
        ("aid", AID.into()),
        ("app_name", APP_NAME.into()),
        ("version_code", VERSION_CODE.into()),
        ("version_name", VERSION_NAME.into()),
        ("manifest_version_code", VERSION_CODE.into()),
        ("update_version_code", VERSION_CODE.into()),
        ("ssmix", "a".into()),
        ("_rticket", now_ms().to_string()),
        ("cdid", cdid.clone()),
        ("ac", "wifi".into()),
    ]);
    let url = format!("{}?{}", REGISTER_URL, params);

    let body = json!({
        "magic_tag": "ss_app_log",
        "header": {
            "device_id": 0,
            "install_id": 0,
            "aid": AID.parse::<u64>().unwrap_or(401734),
            "app_name": APP_NAME,
            "version_code": VERSION_CODE.parse::<u64>().unwrap_or(100510012),
            "version_name": VERSION_NAME,
            "manifest_version_code": VERSION_CODE.parse::<u64>().unwrap_or(100510012),
            "update_version_code": VERSION_CODE.parse::<u64>().unwrap_or(100510012),
            "channel": CHANNEL,
            "package": "com.bytedance.android.doubaoime",
            "device_platform": "android",
            "os": "android",
            "os_api": "34",
            "os_version": "16",
            "device_type": "Pixel 7 Pro",
            "device_brand": "google",
            "device_model": "Pixel 7 Pro",
            "resolution": "1080*2400",
            "dpi": "420",
            "language": "zh",
            "timezone": 8,
            "access": "wifi",
            "rom": "UP1A.231005.007",
            "rom_version": "UP1A.231005.007",
            "cdid": cdid.clone(),
            "openudid": openudid.clone(),
            "clientudid": clientudid.clone(),
            "region": "CN",
            "tz_name": "Asia/Shanghai",
            "tz_offset": 28800,
            "sim_region": "cn",
            "carrier_region": "cn",
            "cpu_abi": "arm64-v8a",
            "build_serial": "unknown",
            "not_request_sender": 0,
            "sig_hash": "",
            "google_aid": "",
            "mc": "",
            "serial_number": ""
        },
        "_gen_time": now_ms()
    });

    let headers = vec![
        ("User-Agent", USER_AGENT.to_string()),
        ("Content-Type", "application/json".to_string()),
    ];
    let resp = http::post_json(&url, &headers, body.to_string().as_bytes(), CONNECT_TIMEOUT_MS)?;
    if resp.status >= 400 {
        return Err(format!("豆包设备注册失败：HTTP {}", resp.status));
    }
    let v = resp.json().map_err(|e| format!("豆包设备注册响应异常：{}", e))?;
    let device_id = v
        .get("device_id")
        .and_then(id_string)
        .filter(|s| s != "0")
        .ok_or_else(|| "豆包设备注册失败：没有返回 device_id".to_string())?;
    let install_id = v
        .get("install_id")
        .and_then(id_string)
        .unwrap_or_else(|| "0".to_string());

    let token = fetch_token(&device_id, &cdid)?;
    let creds = Creds {
        device_id,
        install_id,
        cdid,
        openudid,
        clientudid,
        token,
    };
    save_creds(path, &creds)?;
    Ok(creds)
}

/// 从 settings 接口取 `asr_config.app_key`（即 ASR token）。
fn fetch_token(device_id: &str, cdid: &str) -> Result<String, String> {
    let params = query_string(&[
        ("device_platform", "android".into()),
        ("os", "android".into()),
        ("ssmix", "a".into()),
        ("_rticket", now_ms().to_string()),
        ("cdid", cdid.to_string()),
        ("channel", CHANNEL.into()),
        ("aid", AID.into()),
        ("app_name", APP_NAME.into()),
        ("version_code", VERSION_CODE.into()),
        ("version_name", VERSION_NAME.into()),
        ("device_id", device_id.to_string()),
    ]);
    let url = format!("{}?{}", SETTINGS_URL, params);
    let headers = vec![
        ("User-Agent", USER_AGENT.to_string()),
        ("Content-Type", "application/x-www-form-urlencoded".to_string()),
        ("x-ss-stub", X_SS_STUB.to_string()),
    ];
    let resp = http::post_json(&url, &headers, SETTINGS_BODY.as_bytes(), CONNECT_TIMEOUT_MS)?;
    if resp.status >= 400 {
        return Err(format!("豆包 ASR token 获取失败：HTTP {}", resp.status));
    }
    let v = resp
        .json()
        .map_err(|e| format!("豆包 ASR token 响应异常：{}", e))?;
    v.pointer("/data/settings/asr_config/app_key")
        .and_then(|x| x.as_str())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "豆包 ASR token 获取失败：响应里没有 app_key".to_string())
}

// ───────────────────────── 二次整理（智能纠错） ─────────────────────────

/// 解析 `text_organization` 的 JSON 响应。
/// 约定：`code != 0` 报错；`no_rewrite=true` 或 `content` 为空时沿用原文；否则返回整理后的文本。
fn parse_organize_response(v: &Value, original: &str) -> Result<String, String> {
    let code = v.get("code").and_then(|c| c.as_i64()).unwrap_or(-1);
    if code != 0 {
        let msg = v.get("msg").and_then(|m| m.as_str()).unwrap_or("");
        return Err(format!("豆包智能整理失败：{}（code {}）", msg, code));
    }
    let data = v.get("data");
    let no_rewrite = data
        .and_then(|d| d.get("no_rewrite"))
        .and_then(|x| x.as_bool())
        .unwrap_or(false);
    let content = data
        .and_then(|d| d.get("content"))
        .and_then(|x| x.as_str())
        .unwrap_or("")
        .trim()
        .to_string();
    if no_rewrite || content.is_empty() {
        return Ok(original.to_string());
    }
    Ok(content)
}

fn organize_request(text: &str, device_id: &str) -> Result<String, String> {
    let url = format!(
        "{}?aid={}&device_id={}",
        ORGANIZE_URL,
        AID,
        url_encode(device_id)
    );
    let headers = vec![
        ("User-Agent", USER_AGENT.to_string()),
        ("Content-Type", "application/json".to_string()),
        ("x-tt-e-k", format!("{}+W", device_id)),
        ("x-tt-e-b", "1".to_string()),
        ("x-metasec-bp-body-compress", "1".to_string()),
    ];
    let body = json!({
        "scene": ORGANIZE_SCENE,
        "query": text,
        "space_at_cn_en_nb": 0,
        "space_at_newline": 0,
        "stream": false
    });
    let resp = http::post_json(
        &url,
        &headers,
        body.to_string().as_bytes(),
        ORGANIZE_TIMEOUT_MS,
    )?;
    if resp.status >= 400 {
        return Err(format!("豆包智能整理失败：HTTP {}", resp.status));
    }
    let v = resp
        .json()
        .map_err(|e| format!("豆包智能整理响应异常：{}", e))?;
    parse_organize_response(&v, text.trim())
}

/// 豆包输入法的「智能文字整理 / 智能纠错」：把 ASR 文本再交给豆包大模型做二次纠错与整理。
///
/// 这是与 ASR 流内的 `enable_asr_twopass/threepass` 不同的**后处理**步骤：
/// 输入法在语音识别定稿后调用 `/api/v2/ai/text_organization`（scene=6）。
/// `no_rewrite=true` 或返回空内容时原样返回输入文本；调用失败时返回 `Err`，由上层决定沿用原文。
pub fn organize_text(files_dir: &Path, text: &str) -> Result<String, String> {
    let original = text.trim();
    if original.is_empty() {
        return Ok(String::new());
    }
    let creds = load_creds(&creds_path(files_dir))
        .ok_or_else(|| "豆包设备凭据未就绪，无法做二次整理".to_string())?;
    organize_request(original, &creds.device_id)
}

// ───────────────────────── Protobuf（最小手写） ─────────────────────────

fn pb_varint(buf: &mut Vec<u8>, mut v: u64) {
    loop {
        let mut b = (v & 0x7f) as u8;
        v >>= 7;
        if v != 0 {
            b |= 0x80;
        }
        buf.push(b);
        if v == 0 {
            break;
        }
    }
}

fn pb_string(buf: &mut Vec<u8>, field: u32, s: &str) {
    pb_bytes(buf, field, s.as_bytes());
}

fn pb_bytes(buf: &mut Vec<u8>, field: u32, data: &[u8]) {
    pb_varint(buf, ((field as u64) << 3) | 2);
    pb_varint(buf, data.len() as u64);
    buf.extend_from_slice(data);
}

fn pb_uint(buf: &mut Vec<u8>, field: u32, v: u64) {
    pb_varint(buf, ((field as u64) << 3) | 0);
    pb_varint(buf, v);
}

/// `asr.AsrRequest`：
/// token=2, service_name=3, method_name=5, payload=6, audio_data=7, request_id=8, frame_state=9
fn encode_request(
    token: &str,
    method: &str,
    payload: Option<&str>,
    audio: Option<&[u8]>,
    request_id: &str,
    frame_state: Option<u32>,
) -> Vec<u8> {
    let mut b = Vec::with_capacity(64 + audio.map_or(0, |a| a.len()));
    if !token.is_empty() {
        pb_string(&mut b, 2, token);
    }
    pb_string(&mut b, 3, "ASR");
    pb_string(&mut b, 5, method);
    if let Some(p) = payload {
        pb_string(&mut b, 6, p);
    }
    if let Some(a) = audio {
        pb_bytes(&mut b, 7, a);
    }
    pb_string(&mut b, 8, request_id);
    if let Some(fs) = frame_state {
        pb_uint(&mut b, 9, fs as u64);
    }
    b
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
struct AsrResp {
    request_id: String,
    task_id: String,
    service_name: String,
    message_type: String,
    status_code: i32,
    status_message: String,
    result_json: String,
}

fn read_varint(data: &[u8], pos: &mut usize) -> Result<u64, String> {
    let mut v: u64 = 0;
    let mut shift = 0u32;
    loop {
        let b = *data
            .get(*pos)
            .ok_or_else(|| "豆包 ASR 响应被截断".to_string())?;
        *pos += 1;
        if shift >= 64 {
            return Err("豆包 ASR 响应里的 varint 过长".into());
        }
        v |= ((b & 0x7f) as u64) << shift;
        if b & 0x80 == 0 {
            return Ok(v);
        }
        shift += 7;
    }
}

fn take_bytes<'a>(data: &'a [u8], pos: &mut usize, len: usize) -> Result<&'a [u8], String> {
    let end = pos
        .checked_add(len)
        .ok_or_else(|| "豆包 ASR 响应长度溢出".to_string())?;
    let s = data
        .get(*pos..end)
        .ok_or_else(|| "豆包 ASR 响应被截断".to_string())?;
    *pos = end;
    Ok(s)
}

/// `asr.AsrResponse`：request_id=1, task_id=2, service_name=3, message_type=4,
/// status_code=5, status_message=6, result_json=7, unknown_field_9=9
fn decode_response(data: &[u8]) -> Result<AsrResp, String> {
    let mut r = AsrResp::default();
    let mut pos = 0usize;
    while pos < data.len() {
        let key = read_varint(data, &mut pos)?;
        let field = (key >> 3) as u32;
        let wire = (key & 7) as u8;
        match wire {
            0 => {
                let v = read_varint(data, &mut pos)?;
                if field == 5 {
                    r.status_code = v as i32;
                }
            }
            1 => {
                take_bytes(data, &mut pos, 8)?;
            }
            2 => {
                let len = read_varint(data, &mut pos)? as usize;
                let bytes = take_bytes(data, &mut pos, len)?;
                let s = String::from_utf8_lossy(bytes).into_owned();
                match field {
                    1 => r.request_id = s,
                    2 => r.task_id = s,
                    3 => r.service_name = s,
                    4 => r.message_type = s,
                    6 => r.status_message = s,
                    7 => r.result_json = s,
                    _ => {}
                }
            }
            5 => {
                take_bytes(data, &mut pos, 4)?;
            }
            _ => return Err(format!("豆包 ASR 响应含未知 wire type {}", wire)),
        }
    }
    Ok(r)
}

// ───────────────────────── 结果解析 ─────────────────────────

/// 从 `result_json` 取最新全文与「是否终态」。
/// 终态：`!is_interim && is_vad_finished`，或任一结果带 `extra.nonstream_result=true`。
fn parse_result_json(raw: &str) -> Option<(String, bool)> {
    let v: Value = serde_json::from_str(raw).ok()?;
    let results = v.get("results")?.as_array()?;
    if results.is_empty() {
        return Some((String::new(), false));
    }
    let mut text = String::new();
    let mut is_interim = true;
    let mut vad_finished = false;
    let mut nonstream = false;
    for item in results {
        if let Some(t) = item.get("text").and_then(|x| x.as_str()) {
            if !t.is_empty() {
                text = t.to_string();
            }
        }
        if item.get("is_interim").and_then(|x| x.as_bool()) == Some(false) {
            is_interim = false;
        }
        if item
            .get("is_vad_finished")
            .and_then(|x| x.as_bool())
            .unwrap_or(false)
        {
            vad_finished = true;
        }
        if item
            .pointer("/extra/nonstream_result")
            .and_then(|x| x.as_bool())
            .unwrap_or(false)
        {
            nonstream = true;
        }
    }
    Some((text, nonstream || (!is_interim && vad_finished)))
}

// ───────────────────────── WebSocket 会话 ─────────────────────────

struct RecvState {
    last_text: String,
    final_text: String,
    finished: bool,
}

impl RecvState {
    fn new() -> Self {
        Self {
            last_text: String::new(),
            final_text: String::new(),
            finished: false,
        }
    }

    fn absorb(&mut self, r: &AsrResp) -> Result<(), AsrError> {
        match r.message_type.as_str() {
            "TaskFailed" | "SessionFailed" => {
                return Err(classify_server_error(r.status_code, &r.status_message, None));
            }
            "SessionFinished" => {
                self.finished = true;
                return Ok(());
            }
            _ => {}
        }
        if !r.result_json.is_empty() {
            if let Some((text, is_final)) = parse_result_json(&r.result_json) {
                if is_final && !text.is_empty() {
                    self.final_text = text.clone();
                }
                if !text.is_empty() {
                    self.last_text = text;
                }
            }
        }
        Ok(())
    }

    fn text(&self) -> String {
        if !self.final_text.trim().is_empty() {
            self.final_text.trim().to_string()
        } else {
            self.last_text.trim().to_string()
        }
    }
}

fn read_resp(ws: &mut WsConn, deadline: Instant) -> Result<AsrResp, AsrError> {
    loop {
        if Instant::now() >= deadline {
            return Err(AsrError::Transient("豆包语音识别超时".into()));
        }
        match ws.read() {
            Ok(Some(WsEvent::Binary(b))) => return decode_response(&b).map_err(AsrError::Other),
            Ok(Some(WsEvent::Text(t))) => {
                if let Ok(r) = decode_response(t.as_bytes()) {
                    return Ok(r);
                }
            }
            Ok(Some(WsEvent::Closed { code, reason })) => {
                return Err(AsrError::Transient(format!(
                    "豆包语音连接已关闭：{}",
                    resp_suffix(code.map(|c| c as i32).unwrap_or(0), &reason)
                )));
            }
            Ok(None) => continue, // 读超时：回到循环顶部检查总截止时间
            Err(e) => return Err(classify_transport_error(e)),
        }
    }
}

fn wait_for(ws: &mut WsConn, deadline: Instant, want: &str, step: &str) -> Result<(), AsrError> {
    loop {
        let r = read_resp(ws, deadline)?;
        match r.message_type.as_str() {
            t if t == want => return Ok(()),
            "TaskFailed" | "SessionFailed" => {
                return Err(classify_server_error(
                    r.status_code,
                    &r.status_message,
                    Some(step),
                ));
            }
            _ => {}
        }
    }
}

/// 非阻塞地读掉当前已经到达的响应（按 1ms 读超时），防止音频连续发送时接收缓冲堆满。
fn drain_available(ws: &mut WsConn, st: &mut RecvState) -> Result<(), AsrError> {
    ws.set_read_timeout(1);
    let res = loop {
        match ws.read() {
            Ok(Some(WsEvent::Binary(b))) => {
                if let Ok(r) = decode_response(&b) {
                    if let Err(e) = st.absorb(&r) {
                        break Err(e);
                    }
                    if st.finished {
                        break Ok(());
                    }
                }
            }
            Ok(Some(_)) | Ok(None) => break Ok(()),
            Err(e) => break Err(classify_transport_error(e)),
        }
    };
    ws.set_read_timeout(READ_SLICE_MS);
    res
}

/// 一次完整的「PCM → 文本」：注册/取 token → StartTask → StartSession →
/// TaskRequest 连续帧（`format: "pcm"`）→ FinishSession → 收 SessionFinished。
fn transcribe_once(
    creds: &Creds,
    pcm: &[i16],
    timeout_ms: u64,
    cancelled: &dyn Fn() -> bool,
) -> Result<String, AsrError> {
    let url = format!("{}?aid={}&device_id={}", WS_BASE, AID, creds.device_id);
    let headers = vec![
        ("User-Agent", USER_AGENT.to_string()),
        ("proto-version", "v2".to_string()),
        ("x-custom-keepalive", "true".to_string()),
    ];
    let mut ws = WsConn::connect(&url, &headers, READ_SLICE_MS).map_err(classify_transport_error)?;
    if cancelled() {
        return Err(AsrError::Other("语音识别已取消".into()));
    }
    let deadline = Instant::now() + Duration::from_millis(timeout_ms.max(3_000));
    let request_id = random_uuid();
    let token = creds.token.as_str();

    // 1) StartTask
    ws.send_binary(&encode_request(token, "StartTask", None, None, &request_id, None))
        .map_err(classify_transport_error)?;
    wait_for(&mut ws, deadline, "TaskStarted", "任务启动")?;
    if cancelled() {
        return Err(AsrError::Other("语音识别已取消".into()));
    }

    // 2) StartSession：audio_info.format=pcm，直接上传 16k/mono/i16 PCM
    let session = json!({
        "audio_info": {"channel": 1, "format": "pcm", "sample_rate": SAMPLE_RATE},
        "enable_punctuation": true,
        "enable_speech_rejection": false,
        "extra": {
            "app_name": SESSION_APP_NAME,
            "cell_compress_rate": 8,
            "did": creds.device_id,
            "enable_asr_twopass": true,
            "enable_asr_threepass": true,
            "use_twopass_retry": true,
            "input_mode": "tool"
        }
    });
    ws.send_binary(&encode_request(
        token,
        "StartSession",
        Some(&session.to_string()),
        None,
        &request_id,
        None,
    ))
    .map_err(classify_transport_error)?;
    wait_for(&mut ws, deadline, "SessionStarted", "会话启动")?;
    if cancelled() {
        return Err(AsrError::Other("语音识别已取消".into()));
    }

    // 3) 音频帧：16k 单声道 i16，每帧 20ms（640 字节）；首帧 1、中间 3、末帧 9。
    let mut pcm_bytes = Vec::with_capacity(pcm.len() * 2);
    for s in pcm {
        pcm_bytes.extend_from_slice(&s.to_le_bytes());
    }
    let frames = ((pcm_bytes.len() + FRAME_BYTES - 1) / FRAME_BYTES).max(1);
    let mut padded = vec![0u8; FRAME_BYTES];
    let base_ts = now_ms();
    let mut recv = RecvState::new();
    for i in 0..frames {
        if cancelled() {
            ws.close();
            return Err(AsrError::Other("语音识别已取消".into()));
        }
        let start = i * FRAME_BYTES;
        let end = (start + FRAME_BYTES).min(pcm_bytes.len());
        padded.fill(0);
        if start < pcm_bytes.len() {
            padded[..(end - start)].copy_from_slice(&pcm_bytes[start..end]);
        }
        let state = if i == 0 {
            1u32 // FRAME_STATE_FIRST
        } else if i == frames - 1 {
            9u32 // FRAME_STATE_LAST
        } else {
            3u32 // FRAME_STATE_MIDDLE
        };
        let payload = json!({
            "extra": {},
            "timestamp_ms": base_ts + (i as u64) * 20
        })
        .to_string();
        let msg = encode_request(
            token,
            "TaskRequest",
            Some(&payload),
            Some(&padded),
            &request_id,
            Some(state),
        );
        ws.send_binary(&msg).map_err(classify_transport_error)?;
        if i % 4 == 3 {
            drain_available(&mut ws, &mut recv)?;
            if recv.finished {
                break;
            }
        }
        if Instant::now() >= deadline {
            return Err(AsrError::Transient("豆包语音识别超时".into()));
        }
    }

    // 4) FinishSession，然后读到 SessionFinished / 失败。
    if !recv.finished {
        ws.send_binary(&encode_request(token, "FinishSession", None, None, &request_id, None))
            .map_err(classify_transport_error)?;
        loop {
            if cancelled() {
                ws.close();
                return Err(AsrError::Other("语音识别已取消".into()));
            }
            let r = read_resp(&mut ws, deadline)?;
            recv.absorb(&r)?;
            if recv.finished {
                break;
            }
        }
    }
    // 再尝试把缓冲里最后的结果读掉（不阻塞）
    let _ = drain_available(&mut ws, &mut recv);
    ws.close();

    let text = recv.text();
    if text.is_empty() {
        return Err(AsrError::NoSpeech);
    }
    Ok(text)
}

/// 分级重试状态机（纯逻辑，便于单测）：
/// - `NoSpeech`：服务端正常结束且无语音，直接返回，不重试也不重注册；
/// - `Transient`：5xx / RPC 抖动 / 断连超时，沿用原凭据按退避表重试；
/// - `AuthOrQuota`：缓存凭据遇 4xx 鉴权/风控时重注册一次再试；
/// - `Other`：直接返回。
fn run_with_retry<FAttempt, FReg, FSleep>(
    mut creds: Creds,
    from_cache: bool,
    mut attempt: FAttempt,
    mut reregister: FReg,
    mut sleep_ms: FSleep,
) -> Result<String, String>
where
    FAttempt: FnMut(&Creds) -> Result<String, AsrError>,
    FReg: FnMut() -> Result<Creds, String>,
    FSleep: FnMut(u64),
{
    let mut transient_retries = 0usize;
    let mut reregistered = false;
    let mut auth_first_err: Option<String> = None;

    loop {
        match attempt(&creds) {
            Ok(text) => return Ok(text),
            Err(AsrError::NoSpeech) => return Err(AsrError::NoSpeech.into_message()),
            Err(AsrError::Transient(msg)) => {
                if transient_retries < TRANSIENT_BACKOFF_MS.len() {
                    sleep_ms(TRANSIENT_BACKOFF_MS[transient_retries]);
                    transient_retries += 1;
                    continue;
                }
                return Err(match auth_first_err {
                    Some(first) => format!("{}；重新注册后仍失败：{}", first, msg),
                    None => msg,
                });
            }
            Err(AsrError::AuthOrQuota(msg)) => {
                if from_cache && !reregistered {
                    reregistered = true;
                    auth_first_err = Some(msg);
                    creds = reregister()?;
                    continue;
                }
                return Err(match auth_first_err {
                    Some(first) => format!("{}；重新注册后仍失败：{}", first, msg),
                    None => msg,
                });
            }
            Err(AsrError::Other(msg)) => {
                return Err(match auth_first_err {
                    Some(first) => format!("{}；重新注册后仍失败：{}", first, msg),
                    None => msg,
                });
            }
        }
    }
}

// ───────────────────────── 对外入口 ─────────────────────────

/// 把 16 kHz 单声道 i16 PCM 交给豆包输入法 ASR，返回识别文本。
///
/// 首次调用会匿名注册设备并缓存凭据；之后直接用缓存。
/// - 服务端瞬时故障（如 50700000 service discovery failure）：保留原凭据退避重试；
/// - 缓存凭据遇鉴权/配额/风控错误：重新注册一次再试；
/// - 服务端正常结束但无语音：直接返回，不重试也不重注册。
pub fn transcribe(files_dir: &Path, pcm: &[i16]) -> Result<String, String> {
    transcribe_turn(files_dir, pcm, false)
}

fn normalize_followup(result: Result<String, AsrError>, followup: bool) -> Result<String, AsrError> {
    match result {
        Err(AsrError::NoSpeech) if followup => Ok(String::new()),
        other => other,
    }
}

pub(crate) fn transcribe_turn(files_dir: &Path, pcm: &[i16], followup: bool) -> Result<String, String> {
    transcribe_turn_with_budget(files_dir, pcm, followup, SESSION_TIMEOUT_MS, &|| false)
}

/// 带总时间预算与取消判定的云端 ASR：重试与重注册共用同一个截止时间，
/// 打断或新轮次开始时立即放弃当前识别与后续重试。
pub(crate) fn transcribe_turn_with_budget(
    files_dir: &Path,
    pcm: &[i16],
    followup: bool,
    budget_ms: u64,
    cancelled: &dyn Fn() -> bool,
) -> Result<String, String> {
    if pcm.is_empty() {
        return Err("没有识别到语音".to_string());
    }
    let path = creds_path(files_dir);
    let cached = load_creds(&path);
    let from_cache = cached.is_some();
    let creds = match cached {
        Some(c) => c,
        None => register_and_fetch(&path)?,
    };
    let deadline = Instant::now() + Duration::from_millis(budget_ms.max(3_000));
    run_with_retry(
        creds,
        from_cache,
        |c| {
            if cancelled() {
                return Err(AsrError::Other("语音识别已取消".to_string()));
            }
            let left = deadline.saturating_duration_since(Instant::now()).as_millis() as u64;
            if left < 500 {
                return Err(AsrError::Transient("语音识别超时".to_string()));
            }
            normalize_followup(transcribe_once(c, pcm, left, cancelled), followup)
        },
        || register_and_fetch(&path),
        |ms| std::thread::sleep(Duration::from_millis(ms)),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn url_encode_keeps_unreserved_and_escapes_space() {
        assert_eq!(url_encode("Pixel 7 Pro"), "Pixel%207%20Pro");
        assert_eq!(url_encode("1080*2400"), "1080%2A2400");
        assert_eq!(url_encode("zh"), "zh");
    }

    #[test]
    fn pb_roundtrip_request_fields() {
        let msg = encode_request("tok", "StartSession", Some("{\"a\":1}"), Some(&[1, 2]), "rid", Some(3));
        // 0x12 02 "tok" ...
        assert_eq!(msg[0], 0x12);
        assert_eq!(msg[1], 3);
        assert_eq!(&msg[2..5], b"tok");
        // 尾部 frame_state=3 → field 9 wire 0 → 0x48 0x03
        assert_eq!(&msg[msg.len() - 2..], &[0x48, 0x03]);
    }

    fn pb_embed(field: u32, s: &str) -> Vec<u8> {
        let mut b = vec![0u8; 0];
        pb_string(&mut b, field, s);
        b
    }

    #[test]
    fn decode_response_reads_all_fields() {
        let mut b = Vec::new();
        b.extend(pb_embed(4, "SessionStarted"));
        b.extend(pb_embed(2, "task-1"));
        b.extend(pb_embed(6, "ok"));
        b.extend(pb_embed(7, "{\"results\":[]}"));
        // status_code=0 (field 5 varint)
        pb_uint(&mut b, 5, 0);
        let r = decode_response(&b).unwrap();
        assert_eq!(r.message_type, "SessionStarted");
        assert_eq!(r.task_id, "task-1");
        assert_eq!(r.result_json, "{\"results\":[]}");
        assert_eq!(r.status_code, 0);
    }

    #[test]
    fn decode_response_rejects_truncation() {
        assert!(decode_response(&[0x22, 0x10, b'a']).is_err());
        assert!(decode_response(&[0x4a]).is_err()); // key 说还有 varint，但没数据
    }

    #[test]
    fn parse_result_interim_and_final() {
        let (text, fin) = parse_result_json(
            r#"{"results":[{"text":"你好","is_interim":true,"is_vad_finished":false}]}"#,
        )
        .unwrap();
        assert_eq!(text, "你好");
        assert!(!fin);
        let (text, fin) = parse_result_json(
            r#"{"results":[{"text":"你好。","is_interim":false,"is_vad_finished":true}]}"#,
        )
        .unwrap();
        assert_eq!(text, "你好。");
        assert!(fin);
        let (_, fin) = parse_result_json(
            r#"{"results":[{"text":"x","is_interim":true,"extra":{"nonstream_result":true}}]}"#,
        )
        .unwrap();
        assert!(fin);
    }

    #[test]
    fn recv_state_prefers_final_text() {
        let mut st = RecvState::new();
        st.absorb(&AsrResp {
            result_json: r#"{"results":[{"text":"中间","is_interim":true}]}"#.into(),
            ..Default::default()
        })
        .unwrap();
        assert_eq!(st.text(), "中间");
        st.absorb(&AsrResp {
            result_json: r#"{"results":[{"text":"中间结果。","is_interim":false,"is_vad_finished":true}]}"#
                .into(),
            ..Default::default()
        })
        .unwrap();
        st.absorb(&AsrResp {
            result_json: r#"{"results":[]}"#.into(),
            ..Default::default()
        })
        .unwrap();
        assert_eq!(st.text(), "中间结果。");
        let err = st
            .absorb(&AsrResp {
                message_type: "SessionFailed".into(),
                status_code: 40200011,
                status_message: "quota".into(),
                ..Default::default()
            })
            .unwrap_err();
        assert!(matches!(err, AsrError::AuthOrQuota(ref m) if m.contains("40200011")));
    }

    #[test]
    fn classify_server_error_splits_transient_and_auth() {
        let e507 = classify_server_error(
            50700000,
            "read backend response: rpc error: code = 2 desc = service discovery failure",
            None,
        );
        assert!(matches!(e507, AsrError::Transient(ref m) if m.contains("50700000")));

        let e402 = classify_server_error(40200011, "quota exceeded", None);
        assert!(matches!(e402, AsrError::AuthOrQuota(ref m) if m.contains("40200011")));

        let e_other = classify_server_error(10001, "bad request", Some("会话启动"));
        assert!(matches!(e_other, AsrError::Other(ref m) if m.contains("会话启动")));
    }

    fn fake_creds(id: &str) -> Creds {
        Creds {
            device_id: id.into(),
            token: format!("tok-{}", id),
            ..Default::default()
        }
    }

    #[test]
    fn retry_transient_keeps_creds_and_backs_off() {
        let mut calls = Vec::new();
        let mut sleeps = Vec::new();
        let mut rereg = 0usize;
        let out = run_with_retry(
            fake_creds("d1"),
            true,
            |c| {
                calls.push(c.device_id.clone());
                if calls.len() < 3 {
                    Err(AsrError::Transient("50700000".into()))
                } else {
                    Ok("播放周杰伦的歌".into())
                }
            },
            || {
                rereg += 1;
                Ok(fake_creds("d2"))
            },
            |ms| sleeps.push(ms),
        );
        assert_eq!(out.unwrap(), "播放周杰伦的歌");
        assert_eq!(calls, vec!["d1", "d1", "d1"]);
        assert_eq!(rereg, 0);
        assert_eq!(sleeps, vec![350, 900]);
    }

    #[test]
    fn only_automatic_followup_allows_no_speech() {
        assert_eq!(normalize_followup(Err(AsrError::NoSpeech), true).unwrap(), "");
        assert!(normalize_followup(Err(AsrError::NoSpeech), false).is_err());
        assert!(normalize_followup(Err(AsrError::Transient("网络错误".into())), true).is_err());
        assert_eq!(normalize_followup(Ok("下一首".into()), true).unwrap(), "下一首");
    }

    #[test]
    fn retry_no_speech_never_retries_or_reregisters() {
        let mut calls = 0usize;
        let mut rereg = 0usize;
        let mut sleeps = Vec::new();
        let err = run_with_retry(
            fake_creds("d1"),
            true,
            |_| {
                calls += 1;
                Err(AsrError::NoSpeech)
            },
            || {
                rereg += 1;
                Ok(fake_creds("d2"))
            },
            |ms| sleeps.push(ms),
        )
        .unwrap_err();
        assert_eq!(err, "没有识别到语音");
        assert_eq!(calls, 1);
        assert_eq!(rereg, 0);
        assert!(sleeps.is_empty());
    }

    #[test]
    fn retry_transient_then_no_speech_returns_clean_no_speech() {
        let mut calls = 0usize;
        let mut rereg = 0usize;
        let err = run_with_retry(
            fake_creds("d1"),
            true,
            |_| {
                calls += 1;
                if calls == 1 {
                    Err(AsrError::Transient("50700000".into()))
                } else {
                    Err(AsrError::NoSpeech)
                }
            },
            || {
                rereg += 1;
                Ok(fake_creds("d2"))
            },
            |_| {},
        )
        .unwrap_err();
        assert_eq!(err, "没有识别到语音");
        assert_eq!(calls, 2);
        assert_eq!(rereg, 0);
    }

    #[test]
    fn retry_auth_error_reregisters_once() {
        let mut calls = Vec::new();
        let mut rereg = 0usize;
        let out = run_with_retry(
            fake_creds("d1"),
            true,
            |c| {
                calls.push(c.device_id.clone());
                if c.device_id == "d1" {
                    Err(AsrError::AuthOrQuota("40200011".into()))
                } else {
                    Ok("你好".into())
                }
            },
            || {
                rereg += 1;
                Ok(fake_creds("d2"))
            },
            |_| {},
        );
        assert_eq!(out.unwrap(), "你好");
        assert_eq!(calls, vec!["d1", "d2"]);
        assert_eq!(rereg, 1);
    }

    #[test]
    fn id_string_handles_number_and_string() {
        assert_eq!(id_string(&json!(123456789012345_i64)).as_deref(), Some("123456789012345"));
        assert_eq!(id_string(&json!("123")).as_deref(), Some("123"));
        assert_eq!(id_string(&json!(0_i64)).as_deref(), Some("0"));
        assert_eq!(id_string(&json!("")), None);
    }

    #[test]
    fn random_uuid_is_uuid_shaped_and_unique() {
        let a = random_uuid();
        let b = random_uuid();
        assert_ne!(a, b);
        assert_eq!(a.len(), 36);
        assert_eq!(a.as_bytes()[14], b'4');
        let v = a.as_bytes()[19];
        assert!(v == b'8' || v == b'9' || v == b'a' || v == b'b');
    }

    #[test]
    fn organize_response_parses_rewrite_no_rewrite_and_error() {
        let v = json!({"code": 0, "data": {"content": "明天早上八点开会，别忘了带图纸。", "no_rewrite": false}});
        assert_eq!(
            parse_organize_response(&v, "嗯那个...").unwrap(),
            "明天早上八点开会，别忘了带图纸。"
        );
        // no_rewrite → 沿用原文
        let v = json!({"code": 0, "data": {"content": "改过的文本", "no_rewrite": true}});
        assert_eq!(parse_organize_response(&v, "原文").unwrap(), "原文");
        // 空内容（短文本不改写）→ 沿用原文
        let v = json!({"code": 0, "data": {"content": "", "no_rewrite": false}});
        assert_eq!(parse_organize_response(&v, "你好").unwrap(), "你好");
        // 服务端错误
        let v = json!({"code": 400, "msg": "scene仅支持文字整理"});
        let e = parse_organize_response(&v, "原文").unwrap_err();
        assert!(e.contains("400") && e.contains("scene仅支持文字整理"));
        // 缺字段按失败处理
        let v = json!({});
        assert!(parse_organize_response(&v, "原文").is_err());
    }
}
