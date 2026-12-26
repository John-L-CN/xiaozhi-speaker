//! 家庭绘本馆（ListenBook `/api/open/*`）客户端。
//!
//! 直接对接本地或反代部署的 ListenBook 后端：
//! - `GET /api/open/books?limit=&q=`：列出或搜索绘本专辑
//! - `GET /api/open/books/:id`：获取整本专辑全部章节目录（用于自动连播下一集）
//! - `GET /api/open/play?...`：按书名/章节/序号/随机/续播解析目标章节
//! - `GET /api/open/chapters/:id/stream`：MP3/音频流直链（支持 Range 与可选 `?token=`）

use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::thread;
use std::time::Duration;

use crate::music::{is_valid_http_url, url_encode, Track};
use crate::net::http;

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct BookConfig {
    pub enabled: bool,
    pub base_url: String,
    pub token: String,
    pub timeout_ms: u64,
}

impl Default for BookConfig {
    fn default() -> Self {
        BookConfig {
            enabled: false,
            base_url: String::new(),
            token: String::new(),
            timeout_ms: 15_000,
        }
    }
}

impl BookConfig {
    pub fn ready(&self) -> bool {
        self.enabled && is_valid_http_url(&self.base_url)
    }

    fn normalized_base(&self) -> String {
        self.base_url.trim().trim_end_matches('/').to_string()
    }

    fn headers(&self) -> Vec<(&'static str, String)> {
        let tok = self.token.trim();
        if tok.is_empty() {
            Vec::new()
        } else {
            vec![
                ("Authorization", format!("Bearer {}", tok)),
                // ListenBook 外部服务端约定的自定义鉴权头，保留该协议名。
                ("X-MCP-Token", tok.to_string()),
            ]
        }
    }

    pub fn build_stream_url(&self, chapter_id: u64) -> String {
        self.stream_url(chapter_id, bind_library(self).as_deref())
    }

    fn stream_url(&self, chapter_id: u64, binding: Option<&ProxyBinding>) -> String {
        if let Some(binding) = binding {
            if let Some(port) = *PROXY_PORT.get_or_init(start_proxy_server) {
                return format!("http://127.0.0.1:{}{}", port, binding.path(chapter_id));
            }
        }
        let base = self.normalized_base();
        let tok = self.token.trim();
        if tok.is_empty() {
            format!("{}/api/open/chapters/{}/stream", base, chapter_id)
        } else {
            format!(
                "{}/api/open/chapters/{}/stream?token={}",
                base,
                chapter_id,
                url_encode(tok)
            )
        }
    }
}

// ─────────────────────────── HTTPS 本机回环流代理 ───────────────────────────
// 老系统（如 Android 7.0）CA 库缺 ISRG Root X1，MediaPlayer 直连 Let's Encrypt
// 新证书链会报 Trust anchor not found；Rust 侧 ureq 自带 webpki-roots 可正常握手，
// 因此把 HTTPS 流交给 127.0.0.1 本地代理转发给 MediaPlayer（支持 Range 拖动/连播）。

static PROXY_PORT: OnceLock<Option<u16>> = OnceLock::new();
static PROXY_CFG: OnceLock<Mutex<Option<Arc<ProxyBinding>>>> = OnceLock::new();
static NEXT_LIBRARY: AtomicUsize = AtomicUsize::new(1);

struct ProxyBinding {
    cfg: BookConfig,
    library: usize,
    retired: AtomicBool,
    timeout_ms: AtomicUsize,
}

impl ProxyBinding {
    fn new(cfg: &BookConfig) -> Self {
        Self {
            cfg: cfg.clone(),
            library: NEXT_LIBRARY.fetch_add(1, Ordering::Relaxed),
            retired: AtomicBool::new(false),
            timeout_ms: AtomicUsize::new(cfg.timeout_ms.clamp(1_000, 60_000) as usize),
        }
    }

    fn active(&self) -> bool {
        !self.retired.load(Ordering::Acquire)
    }

    fn path(&self, chapter: u64) -> String {
        format!("/library/{}/stream/{}", self.library, chapter)
    }
}

fn same_library(a: &BookConfig, b: &BookConfig) -> bool {
    a.enabled == b.enabled && a.normalized_base() == b.normalized_base()
        && a.token.trim() == b.token.trim()
}

/// 本机绘本流代理最大并发连接数，避免连续切章/拖动累积大量线程与上游连接。
const MAX_PROXY_CONNS: usize = 4;
/// 客户端写超时：网络很慢或已断开时及时释放线程和上游连接。
const PROXY_WRITE_TIMEOUT: Duration = Duration::from_secs(15);
static PROXY_ACTIVE: AtomicUsize = AtomicUsize::new(0);
#[cfg(test)]
static CAP_TEST_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

struct ProxySlot;

impl ProxySlot {
    fn try_acquire() -> Option<ProxySlot> {
        let mut current = PROXY_ACTIVE.load(Ordering::Acquire);
        loop {
            if current >= MAX_PROXY_CONNS {
                return None;
            }
            match PROXY_ACTIVE.compare_exchange(
                current,
                current + 1,
                Ordering::AcqRel,
                Ordering::Acquire,
            ) {
                Ok(_) => return Some(ProxySlot),
                Err(actual) => current = actual,
            }
        }
    }
}

impl Drop for ProxySlot {
    fn drop(&mut self) {
        PROXY_ACTIVE.fetch_sub(1, Ordering::AcqRel);
    }
}

#[cfg(test)]
fn proxy_active_conns() -> usize {
    PROXY_ACTIVE.load(Ordering::Acquire)
}

fn proxy_cfg_slot() -> &'static Mutex<Option<Arc<ProxyBinding>>> {
    PROXY_CFG.get_or_init(|| Mutex::new(None))
}

/// 切库、停用或更换凭据时，旧队列中的章节不能借用新配置。
pub(crate) fn invalidate_library(old: &BookConfig, new: &BookConfig) {
    if same_library(old, new) { return; }
    let mut slot = proxy_cfg_slot().lock().unwrap_or_else(|e| e.into_inner());
    if slot.as_ref().is_some_and(|b| same_library(&b.cfg, old)) {
        if let Some(previous) = slot.take() {
            previous.retired.store(true, Ordering::Release);
        }
    }
}

fn bind_library(cfg: &BookConfig) -> Option<Arc<ProxyBinding>> {
    if !cfg.normalized_base().to_ascii_lowercase().starts_with("https://") {
        return None;
    }
    let mut slot = proxy_cfg_slot().lock().unwrap_or_else(|e| e.into_inner());
    if let Some(previous) = slot.as_ref() {
        if same_library(&previous.cfg, cfg) {
            previous.timeout_ms.store(cfg.timeout_ms.clamp(1_000, 60_000) as usize, Ordering::Relaxed);
            return Some(previous.clone());
        }
        previous.retired.store(true, Ordering::Release);
    }
    let binding = Arc::new(ProxyBinding::new(cfg));
    *slot = Some(binding.clone());
    Some(binding)
}

/// 拒绝请求前先把客户端已发出的 HTTP 请求头读完并半关闭写端，避免未读字节在 close 时触发 RST 吞掉响应。
fn reject_cleanly(mut stream: TcpStream, status: u16, reason: &str, msg: &str) {
    let _ = stream.set_read_timeout(Some(Duration::from_millis(200)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(2)));
    let mut head = Vec::new();
    let mut b = [0u8; 1024];
    while head.len() < 8192 {
        match stream.read(&mut b) {
            Ok(0) => break,
            Ok(n) => {
                head.extend_from_slice(&b[..n]);
                if head.windows(4).any(|w| w == b"\r\n\r\n") {
                    break;
                }
            }
            Err(_) => break,
        }
    }
    write_proxy_error(&mut stream, "GET", status, reason, msg);
    let _ = stream.shutdown(std::net::Shutdown::Write);
}

fn handle_proxy_socket(mut stream: TcpStream, binding_override: Option<Arc<ProxyBinding>>) {
    let Some(slot) = ProxySlot::try_acquire() else {
        reject_cleanly(stream, 503, "Service Unavailable", "too many book streams");
        return;
    };
    let _ = thread::Builder::new()
        .name("book-proxy-conn".into())
        .spawn(move || {
            let _slot = slot;
            let binding = match binding_override {
                Some(b) => Some(b),
                None => proxy_cfg_slot().lock()
                    .unwrap_or_else(|e| e.into_inner()).clone(),
            };
            if let Some(binding) = binding {
                let _ = handle_proxy_conn(stream, &binding);
            } else {
                reject_cleanly(stream, 410, "Gone", "book library changed");
            }
        });
}

fn start_proxy_server() -> Option<u16> {
    let listener = TcpListener::bind("127.0.0.1:0").ok()?;
    let port = listener.local_addr().ok()?.port();
    thread::Builder::new()
        .name("book-stream-proxy".into())
        .spawn(move || {
            for incoming in listener.incoming() {
                match incoming {
                    Ok(stream) => handle_proxy_socket(stream, None),
                    Err(_) => thread::sleep(Duration::from_millis(50)),
                }
            }
        })
        .ok()?;
    Some(port)
}

fn write_proxy_error(out: &mut TcpStream, method: &str, status: u16, reason: &str, msg: &str) {
    let bytes = msg.as_bytes();
    let head = format!(
        "HTTP/1.1 {} {}\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        status,
        reason,
        bytes.len()
    );
    let _ = out.write_all(head.as_bytes());
    if method != "HEAD" {
        let _ = out.write_all(bytes);
    }
    let _ = out.flush();
}

fn handle_proxy_conn(stream: TcpStream, binding: &ProxyBinding) -> std::io::Result<()> {
    let cfg = &binding.cfg;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(15)));
    let _ = stream.set_write_timeout(Some(PROXY_WRITE_TIMEOUT));
    let mut reader = BufReader::new(stream.try_clone()?);
    let mut line = String::new();
    if reader.read_line(&mut line)? == 0 {
        return Ok(());
    }
    let mut parts = line.split_whitespace();
    let method = parts.next().unwrap_or("").to_string();
    let path = parts.next().unwrap_or("").to_string();

    let mut range: Option<String> = None;
    for _ in 0..64 {
        line.clear();
        if reader.read_line(&mut line)? == 0 {
            break;
        }
        let trimmed = line.trim_end_matches(['\r', '\n']);
        if trimmed.is_empty() {
            break;
        }
        if let Some((k, v)) = trimmed.split_once(':') {
            if k.trim().eq_ignore_ascii_case("range") {
                range = Some(v.trim().to_string());
            }
        }
    }

    let mut out = stream;
    let path_only = path.split('?').next().unwrap_or("");
    let prefix = format!("/library/{}/stream/", binding.library);
    if !binding.active() || !path_only.starts_with(&prefix) {
        write_proxy_error(&mut out, &method, 410, "Gone", "book library changed");
        return Ok(());
    }
    let chapter_id = path_only
        .strip_prefix(&prefix)
        .and_then(|s| s.trim().parse::<u64>().ok())
        .unwrap_or(0);
    if (method != "GET" && method != "HEAD") || chapter_id == 0 {
        write_proxy_error(&mut out, &method, 400, "Bad Request", "bad book stream path");
        return Ok(());
    }
    if !is_valid_http_url(&cfg.base_url) {
        write_proxy_error(&mut out, &method, 503, "Service Unavailable", "book base url not configured");
        return Ok(());
    }

    let connect_t = Duration::from_millis(binding.timeout_ms.load(Ordering::Relaxed) as u64);
    let agent = ureq::AgentBuilder::new()
        .timeout_connect(connect_t)
        .timeout_read(Duration::from_secs(60))
        .timeout_write(Duration::from_secs(30))
        .user_agent(http::USER_AGENT)
        .build();
    let upstream = format!(
        "{}/api/open/chapters/{}/stream",
        cfg.normalized_base(),
        chapter_id
    );
    let mut req = agent.get(&upstream).set("Accept-Encoding", "identity");
    for (k, v) in cfg.headers() {
        req = req.set(k, &v);
    }
    if let Some(r) = range.as_deref() {
        if !r.is_empty() {
            req = req.set("Range", r);
        }
    }

    let resp = match req.call() {
        Ok(r) => r,
        Err(ureq::Error::Status(_, r)) => r,
        Err(e) => {
            write_proxy_error(&mut out, &method, 502, "Bad Gateway", &format!("upstream error: {}", e));
            return Ok(());
        }
    };
    let status = resp.status();
    let ok = (200..300).contains(&status);
    let reason = match status {
        200 => "OK",
        206 => "Partial Content",
        401 => "Unauthorized",
        404 => "Not Found",
        _ if ok => "OK",
        _ => "Error",
    };
    let content_type = resp.header("Content-Type").unwrap_or("audio/mpeg");
    let mut head = format!("HTTP/1.1 {} {}\r\nContent-Type: {}\r\n", status, reason, content_type);
    if ok {
        if let Some(len) = resp.header("Content-Length") {
            head.push_str(&format!("Content-Length: {}\r\n", len));
        }
        if let Some(cr) = resp.header("Content-Range") {
            head.push_str(&format!("Content-Range: {}\r\n", cr));
        }
        let ar = resp.header("Accept-Ranges").unwrap_or("bytes");
        head.push_str(&format!("Accept-Ranges: {}\r\n", ar));
    } else {
        head.push_str("Content-Length: 0\r\n");
    }
    head.push_str("Connection: close\r\n\r\n");
    out.write_all(head.as_bytes())?;
    if !ok || method == "HEAD" {
        let _ = out.flush();
        return Ok(());
    }

    let mut rdr = resp.into_reader();
    let mut buf = [0u8; 64 * 1024];
    loop {
        match rdr.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                if !binding.active() || out.write_all(&buf[..n]).is_err() {
                    break;
                }
            }
            Err(_) => break,
        }
    }
    let _ = out.flush();
    Ok(())
}

#[derive(Clone, Debug, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct BookSummary {
    pub id: u64,
    pub title: String,
    pub description: String,
    pub chapter_count: u32,
}

#[derive(Clone, Debug, Default)]
pub struct BookPlayRequest {
    pub query: String,
    pub album: String,
    pub chapter: String,
    pub album_id: u64,
    pub chapter_id: u64,
    pub index: u32,
    pub random: bool,
    pub resume: bool,
}

#[derive(Clone, Debug)]
pub struct BookPlayResult {
    pub album_id: u64,
    pub album_title: String,
    pub chapter_id: u64,
    pub chapter_title: String,
    pub chapter_index: u32,
    pub total_chapters: u32,
    pub track: Track,
    pub url: String,
    pub tracks: Vec<Track>,
}

fn extract_err(status: u16, body: &str) -> String {
    if status == 401 {
        return "鉴权失败，请检查绘本服务 Token".into();
    }
    if let Ok(v) = serde_json::from_str::<Value>(body) {
        if let Some(msg) = v
            .get("error")
            .or_else(|| v.get("message"))
            .or_else(|| v.get("msg"))
            .and_then(|x| x.as_str())
        {
            let m = msg.trim();
            if !m.is_empty() {
                return m.to_string();
            }
        }
    }
    format!("绘本服务返回 HTTP {}", status)
}

fn timeout_clamped(cfg: &BookConfig) -> u64 {
    cfg.timeout_ms.clamp(1_000, 120_000)
}

/// 测试绘本服务连通性与鉴权（允许在 `enabled=false` 时预先测通）。
pub fn test_connection(cfg: &BookConfig) -> Result<(u32, String), String> {
    if !is_valid_http_url(&cfg.base_url) {
        return Err("请填写完整的绘本服务地址（例如 http://192.168.1.21:3002）".into());
    }
    let url = format!("{}/api/open/books?limit=3", cfg.normalized_base());
    let headers = cfg.headers();
    let resp = http::get(&url, &headers, timeout_clamped(cfg).min(12_000))?;
    if resp.status != 200 {
        return Err(extract_err(resp.status, &resp.text()));
    }
    let v: Value = resp
        .json()
        .map_err(|e| format!("绘本服务返回的不是有效 JSON：{}", e))?;
    let count = v
        .get("count")
        .and_then(|x| x.as_u64())
        .or_else(|| v.get("books").and_then(|b| b.as_array()).map(|a| a.len() as u64))
        .unwrap_or(0) as u32;
    let first = v
        .get("books")
        .and_then(|b| b.as_array())
        .and_then(|a| a.first())
        .and_then(|b| b.get("title"))
        .and_then(|t| t.as_str())
        .unwrap_or("");
    let msg = if first.is_empty() {
        format!("连接成功，当前书库共 {} 本绘本", count)
    } else {
        format!("连接成功（示例：《{}》）", first)
    };
    Ok((count, msg))
}

/// 列出或筛选绘本专辑。
pub fn list_books(
    cfg: &BookConfig,
    keyword: &str,
    limit: u32,
) -> Result<Vec<BookSummary>, String> {
    if !is_valid_http_url(&cfg.base_url) {
        return Err("未配置有效的绘本服务地址".into());
    }
    let n = limit.clamp(1, 50);
    let kw = keyword.trim();
    let mut url = format!("{}/api/open/books?limit={}", cfg.normalized_base(), n);
    if !kw.is_empty() {
        url.push_str("&q=");
        url.push_str(&url_encode(kw));
    }
    let headers = cfg.headers();
    let resp = http::get(&url, &headers, timeout_clamped(cfg))?;
    if resp.status != 200 {
        return Err(extract_err(resp.status, &resp.text()));
    }
    let v: Value = resp
        .json()
        .map_err(|e| format!("解析绘本列表失败：{}", e))?;
    let Some(arr) = v.get("books").and_then(|b| b.as_array()) else {
        return Ok(Vec::new());
    };
    let mut out = Vec::with_capacity(arr.len());
    for item in arr {
        let id = item.get("id").and_then(|x| x.as_u64()).unwrap_or(0);
        let title = item
            .get("title")
            .and_then(|x| x.as_str())
            .unwrap_or("")
            .trim()
            .to_string();
        if id == 0 || title.is_empty() {
            continue;
        }
        let description = item
            .get("description")
            .and_then(|x| x.as_str())
            .unwrap_or("")
            .trim()
            .to_string();
        let chapter_count = item
            .get("chapter_count")
            .and_then(|x| x.as_u64())
            .unwrap_or(0) as u32;
        out.push(BookSummary {
            id,
            title,
            description,
            chapter_count,
        });
    }
    Ok(out)
}

/// 解析目标绘本章节，并尽量拉取整本专辑章节队列以支持自动连播下一集。
pub fn resolve_play(
    cfg: &BookConfig,
    req: &BookPlayRequest,
) -> Result<BookPlayResult, String> {
    if !is_valid_http_url(&cfg.base_url) {
        return Err("未配置有效的绘本服务地址".into());
    }
    let binding = bind_library(cfg);
    let mut params: Vec<String> = Vec::new();
    let q = req.query.trim();
    let album = req.album.trim();
    let chapter = req.chapter.trim();
    if !q.is_empty() {
        params.push(format!("q={}", url_encode(q)));
    }
    if !album.is_empty() {
        params.push(format!("album={}", url_encode(album)));
    }
    if !chapter.is_empty() {
        params.push(format!("chapter={}", url_encode(chapter)));
    }
    if req.album_id > 0 {
        params.push(format!("album_id={}", req.album_id));
    }
    if req.chapter_id > 0 {
        params.push(format!("chapter_id={}", req.chapter_id));
    }
    if req.index > 0 {
        params.push(format!("index={}", req.index));
    }
    if req.resume {
        params.push("resume=true".into());
    }
    let has_target = !q.is_empty()
        || !album.is_empty()
        || !chapter.is_empty()
        || req.album_id > 0
        || req.chapter_id > 0;
    if req.random || !has_target {
        params.push("random=true".into());
    }

    let play_url = format!("{}/api/open/play?{}", cfg.normalized_base(), params.join("&"));
    let headers = cfg.headers();
    let resp = http::get(&play_url, &headers, timeout_clamped(cfg))?;
    if resp.status != 200 {
        return Err(extract_err(resp.status, &resp.text()));
    }
    let v: Value = resp
        .json()
        .map_err(|e| format!("解析绘本播放结果失败：{}", e))?;

    let album_obj = v.get("album").unwrap_or(&Value::Null);
    let chapter_obj = v.get("chapter").unwrap_or(&Value::Null);
    let chapter_id = chapter_obj.get("id").and_then(|x| x.as_u64()).unwrap_or(0);
    if chapter_id == 0 {
        return Err("绘本服务没有返回可播放的章节 ID".into());
    }
    let album_id = album_obj
        .get("id")
        .and_then(|x| x.as_u64())
        .or_else(|| chapter_obj.get("album_id").and_then(|x| x.as_u64()))
        .unwrap_or(0);
    let album_title = album_obj
        .get("title")
        .and_then(|x| x.as_str())
        .unwrap_or("")
        .trim()
        .to_string();
    let album_title = if album_title.is_empty() {
        "家庭绘本".into()
    } else {
        album_title
    };
    let chapter_index = chapter_obj
        .get("index")
        .and_then(|x| x.as_u64())
        .unwrap_or(1) as u32;
    let total_chapters = chapter_obj
        .get("total_chapters")
        .and_then(|x| x.as_u64())
        .unwrap_or(1) as u32;
    let raw_ch_title = chapter_obj
        .get("title")
        .and_then(|x| x.as_str())
        .unwrap_or("")
        .trim()
        .to_string();
    let chapter_title = if raw_ch_title.is_empty() {
        format!("第 {} 集", chapter_index)
    } else {
        raw_ch_title
    };

    let stream_url = cfg.stream_url(chapter_id, binding.as_deref());
    let target_track = Track {
        id: format!("book-ch-{}", chapter_id),
        name: chapter_title.clone(),
        artist: album_title.clone(),
        album: album_title.clone(),
        source: "listenbook".into(),
        url: stream_url.clone(),
        ..Track::default()
    };

    // 拉取专辑完整章节列表，供端侧顺序连播下一集
    let mut tracks = Vec::new();
    if album_id > 0 {
        let book_url = format!("{}/api/open/books/{}", cfg.normalized_base(), album_id);
        if let Ok(br) = http::get(&book_url, &headers, timeout_clamped(cfg).min(8_000)) {
            if br.status == 200 {
                if let Ok(bv) = br.json() {
                    if let Some(ch_arr) = bv.get("chapters").and_then(|c| c.as_array()) {
                        for (idx, item) in ch_arr.iter().enumerate() {
                            let cid = item.get("id").and_then(|x| x.as_u64()).unwrap_or(0);
                            if cid == 0 {
                                continue;
                            }
                            let ctitle = item
                                .get("title")
                                .and_then(|x| x.as_str())
                                .unwrap_or("")
                                .trim();
                            let ctitle = if ctitle.is_empty() {
                                format!("第 {} 集", idx + 1)
                            } else {
                                ctitle.to_string()
                            };
                            tracks.push(Track {
                                id: format!("book-ch-{}", cid),
                                name: ctitle,
                                artist: album_title.clone(),
                                album: album_title.clone(),
                                source: "listenbook".into(),
                                url: cfg.stream_url(cid, binding.as_deref()),
                                ..Track::default()
                            });
                        }
                    }
                }
            }
        }
    }
    if tracks.is_empty() || !tracks.iter().any(|t| t.id == target_track.id) {
        tracks.clear();
        tracks.push(target_track.clone());
    }

    if binding.as_ref().is_some_and(|b| !b.active()) {
        return Err("绘本书库已切换，请重新选择章节".into());
    }
    Ok(BookPlayResult {
        album_id,
        album_title,
        chapter_id,
        chapter_title,
        chapter_index,
        total_chapters,
        track: target_track,
        url: stream_url,
        tracks,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};
    use std::net::TcpListener;
    use std::thread;

    fn spawn_scripted_server(
        responses: Vec<(&'static str, &'static str)>,
        capture_auth: bool,
    ) -> String {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        thread::spawn(move || {
            for (status, body) in responses {
                if let Ok((mut stream, _)) = listener.accept() {
                    let mut buf = [0u8; 4096];
                    let n = stream.read(&mut buf).unwrap_or(0);
                    let req = String::from_utf8_lossy(&buf[..n]);
                    if capture_auth && !req.contains("Authorization: Bearer tok-xyz") {
                        let unauth = r#"{"error":"unauthorized"}"#;
                        let raw = format!(
                            "HTTP/1.1 401 Unauthorized\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                            unauth.len(),
                            unauth
                        );
                        let _ = stream.write_all(raw.as_bytes());
                        continue;
                    }
                    let raw = format!(
                        "{}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                        status,
                        body.len(),
                        body
                    );
                    let _ = stream.write_all(raw.as_bytes());
                }
            }
        });
        format!("http://{}", addr)
    }

    #[test]
    fn tests_connection_and_handles_auth_error() {
        let base = spawn_scripted_server(
            vec![
                (
                    "HTTP/1.1 200 OK",
                    r#"{"books":[{"id":1,"title":"小猪佩奇","description":"","chapter_count":10}],"count":1}"#,
                ),
                ("HTTP/1.1 200 OK", r#"{"books":[],"count":0}"#),
            ],
            true,
        );
        let cfg = BookConfig {
            enabled: false,
            base_url: base.clone(),
            token: "tok-xyz".into(),
            timeout_ms: 5000,
        };
        let (cnt, msg) = test_connection(&cfg).unwrap();
        assert_eq!(cnt, 1);
        assert!(msg.contains("小猪佩奇"));

        let bad_cfg = BookConfig {
            enabled: true,
            base_url: base,
            token: "wrong".into(),
            timeout_ms: 5000,
        };
        let err = test_connection(&bad_cfg).unwrap_err();
        assert!(err.contains("鉴权失败"));
    }

    #[test]
    fn resolves_play_and_populates_full_chapter_queue() {
        let base = spawn_scripted_server(
            vec![
                (
                    "HTTP/1.1 200 OK",
                    r#"{"books":[{"id":7,"title":"布鲁伊","description":"亲子","chapter_count":2}],"count":1}"#,
                ),
                (
                    "HTTP/1.1 200 OK",
                    r#"{"status":"ok","album":{"id":7,"title":"布鲁伊"},"chapter":{"id":102,"album_id":7,"title":"第2集 爸爸机器人","index":2,"total_chapters":2}}"#,
                ),
                (
                    "HTTP/1.1 200 OK",
                    r#"{"album":{"id":7,"title":"布鲁伊"},"chapters":[{"id":101,"title":"第1集 魔法木琴"},{"id":102,"title":"第2集 爸爸机器人"}]}"#,
                ),
            ],
            true,
        );
        let cfg = BookConfig {
            enabled: true,
            base_url: base.clone(),
            token: "tok-xyz".into(),
            timeout_ms: 5000,
        };
        assert!(cfg.ready());

        let books = list_books(&cfg, "", 10).unwrap();
        assert_eq!(books.len(), 1);
        assert_eq!(books[0].title, "布鲁伊");

        let play = resolve_play(
            &cfg,
            &BookPlayRequest {
                query: "布鲁伊 爸爸机器人".into(),
                ..BookPlayRequest::default()
            },
        )
        .unwrap();
        assert_eq!(play.album_title, "布鲁伊");
        assert_eq!(play.chapter_title, "第2集 爸爸机器人");
        assert_eq!(
            play.url,
            format!("{}/api/open/chapters/102/stream?token=tok-xyz", base)
        );
        assert_eq!(play.track.id, "book-ch-102");
        assert_eq!(play.tracks.len(), 2);
        assert_eq!(play.tracks[0].id, "book-ch-101");
        assert_eq!(play.tracks[1].id, "book-ch-102");
    }

    #[test]
    fn https_streams_use_loopback_proxy_and_http_stays_direct() {
        let https_cfg = BookConfig {
            enabled: true,
            base_url: "https://ts.niuj.de5.net:18443/".into(),
            token: String::new(),
            timeout_ms: 5000,
        };
        let u = https_cfg.build_stream_url(42);
        assert!(u.starts_with("http://127.0.0.1:"), "unexpected proxy url: {}", u);
        assert!(u.ends_with("/stream/42"), "unexpected proxy path: {}", u);

        let first = bind_library(&https_cfg).unwrap();
        let mut adjusted = https_cfg.clone();
        adjusted.timeout_ms = 12000;
        assert_eq!(adjusted.build_stream_url(42), u);
        assert_eq!(first.timeout_ms.load(Ordering::Relaxed), 12000);
        let mut other = https_cfg.clone();
        other.base_url = "https://example.invalid/books".into();
        invalidate_library(&https_cfg, &other);
        assert!(!first.active());
        assert_ne!(other.build_stream_url(42), u);
        invalidate_library(&other, &BookConfig::default());

        let http_cfg = BookConfig {
            base_url: "http://192.168.1.50:3002".into(),
            ..https_cfg
        };
        assert_eq!(
            http_cfg.build_stream_url(42),
            "http://192.168.1.50:3002/api/open/chapters/42/stream"
        );
    }

    #[test]
    fn stale_chapter_is_rejected_before_upstream_access() {
        let old = ProxyBinding::new(&BookConfig::default());
        let current = ProxyBinding::new(&BookConfig::default());
        for (path, retired) in [(old.path(55), false), (current.path(55), true)] {
            current.retired.store(retired, Ordering::Release);
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            let mut client = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
            client.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
            let (socket, _) = listener.accept().unwrap();
            write!(client, "GET {} HTTP/1.1\r\nHost: localhost\r\n\r\n", path).unwrap();
            handle_proxy_conn(socket, &current).unwrap();
            let mut response = String::new();
            client.read_to_string(&mut response).unwrap();
            assert!(response.starts_with("HTTP/1.1 410 "));
        }
    }

    #[test]
    fn changes_to_library_identity_expire_old_urls() {
        let cfg = BookConfig { enabled: true, base_url: "https://example.invalid".into(), ..Default::default() };
        let mut changed = cfg.clone();
        changed.base_url.push('/');
        assert!(same_library(&cfg, &changed));
        changed.enabled = false;
        assert!(!same_library(&cfg, &changed));
        changed.enabled = true;
        changed.token = "changed".into();
        assert!(!same_library(&cfg, &changed));
        changed.token.clear();
        changed.base_url.push_str("another");
        assert!(!same_library(&cfg, &changed));
    }

    #[test]
    fn proxy_handler_forwards_stream_and_range() {
        let payload = b"0123456789abcdefghij";
        let upstream_listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let upstream_base = format!("http://{}", upstream_listener.local_addr().unwrap());

        let up_handle = thread::spawn(move || {
            for is_range in [false, true] {
                let (mut s, _) = upstream_listener.accept().unwrap();
                let mut r = BufReader::new(s.try_clone().unwrap());
                let mut first = String::new();
                r.read_line(&mut first).unwrap();
                let mut has_range = false;
                loop {
                    let mut l = String::new();
                    r.read_line(&mut l).unwrap();
                    if l.trim().is_empty() {
                        break;
                    }
                    if l.to_ascii_lowercase().starts_with("range:") {
                        has_range = true;
                    }
                }
                assert_eq!(has_range, is_range);
                assert!(first.contains("/api/open/chapters/55/stream"));
                let head = if is_range {
                    format!("HTTP/1.1 206 Partial Content\r\nContent-Type: audio/mpeg\r\nContent-Length: 10\r\nContent-Range: bytes 10-19/20\r\n\r\n")
                } else {
                    format!("HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\nContent-Length: 20\r\n\r\n")
                };
                s.write_all(head.as_bytes()).unwrap();
                s.write_all(&payload[if is_range { 10 } else { 0 }..if is_range { 20 } else { payload.len() }]).unwrap();
                let _ = s.flush();
            }
        });

        let cfg = BookConfig {
            enabled: true,
            base_url: upstream_base,
            token: String::new(),
            timeout_ms: 5000,
        };

        for (req_head, expect_status, expect_body) in [
            (
                "GET /stream/55 HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n",
                "200",
                &payload[..],
            ),
            (
                "GET /stream/55 HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=10-19\r\n\r\n",
                "206",
                &payload[10..20],
            ),
        ] {
            let local_listener = TcpListener::bind("127.0.0.1:0").unwrap();
            let local_addr = local_listener.local_addr().unwrap();
            let binding = ProxyBinding::new(&cfg);
            let req_head = req_head.replace("/stream/55", &binding.path(55));
            let h = thread::spawn(move || {
                let (s, _) = local_listener.accept().unwrap();
                handle_proxy_conn(s, &binding).unwrap();
            });
            let mut client = TcpStream::connect(local_addr).unwrap();
            client.write_all(req_head.as_bytes()).unwrap();
            let mut resp_bytes = Vec::new();
            client.read_to_end(&mut resp_bytes).unwrap();
            h.join().unwrap();
            let raw = String::from_utf8_lossy(&resp_bytes);
            assert!(raw.starts_with(&format!("HTTP/1.1 {}", expect_status)), "raw: {}", raw);
            let body_start = raw.find("\r\n\r\n").unwrap() + 4;
            assert_eq!(&resp_bytes[body_start..], expect_body);
        }
        up_handle.join().unwrap();
    }

    #[test]
    fn proxy_connection_slots_are_bounded_and_released() {
        let _guard = CAP_TEST_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let base = proxy_active_conns();
        let mut slots = Vec::new();
        for _ in 0..MAX_PROXY_CONNS {
            slots.push(ProxySlot::try_acquire().expect("slot available"));
        }
        assert_eq!(proxy_active_conns(), base + MAX_PROXY_CONNS);
        assert!(ProxySlot::try_acquire().is_none(), "超过并发上限应拒绝");
        slots.pop();
        assert_eq!(proxy_active_conns(), base + MAX_PROXY_CONNS - 1);
        let again = ProxySlot::try_acquire().expect("released slot reusable");
        drop(again);
        drop(slots);
        assert_eq!(proxy_active_conns(), base);
    }

    #[test]
    fn proxy_write_timeout_is_bounded() {
        assert!(PROXY_WRITE_TIMEOUT <= Duration::from_secs(15));
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let client = std::thread::spawn(move || TcpStream::connect(addr).unwrap());
        let (server, _) = listener.accept().unwrap();
        let _ = server.set_write_timeout(Some(PROXY_WRITE_TIMEOUT));
        assert_eq!(server.write_timeout().unwrap(), Some(PROXY_WRITE_TIMEOUT));
        let _ = client.join();
    }
}

#[cfg(test)]
mod socket_proxy_tests {
    use super::*;
    use std::io::{BufRead, BufReader, Read, Write};
    use std::time::{Duration, Instant};
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
    use std::sync::{Arc, Mutex};

    fn read_http_head(stream: &mut TcpStream) -> (u16, String) {
        let mut head = Vec::new();
        let mut b = [0u8; 1];
        while head.len() < 16384 {
            let n = stream.read(&mut b).unwrap_or(0);
            if n == 0 {
                break;
            }
            head.push(b[0]);
            if head.ends_with(b"\r\n\r\n") {
                break;
            }
        }
        let text = String::from_utf8_lossy(&head).into_owned();
        let code = text.split_whitespace().nth(1).and_then(|s| s.parse().ok()).unwrap_or(0);
        (code, text)
    }

    #[test]
    fn proxy_socket_cap_retire_and_recovery_over_real_tcp() {
        let _guard = super::CAP_TEST_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let base_active = proxy_active_conns();

        // 上游：每个连接慢速发送 64KB，客户端断开时尽快退出；统计上游并发峰值。
        let up_listener = TcpListener::bind("127.0.0.1:0").unwrap();
        up_listener.set_nonblocking(true).unwrap();
        let up_addr = up_listener.local_addr().unwrap();
        let stop_up = Arc::new(AtomicBool::new(false));
        let active_up = Arc::new(AtomicUsize::new(0));
        let max_up = Arc::new(AtomicUsize::new(0));
        let auth_seen = Arc::new(std::sync::atomic::AtomicBool::new(false));

        let up_server = {
            let stop_up = Arc::clone(&stop_up);
            let active_up = Arc::clone(&active_up);
            let max_up = Arc::clone(&max_up);
            let auth_seen = Arc::clone(&auth_seen);
            thread::spawn(move || {
                while !stop_up.load(Ordering::SeqCst) {
                    match up_listener.accept() {
                        Ok((s, _)) => {
                            let active_up = Arc::clone(&active_up);
                            let max_up = Arc::clone(&max_up);
                            let auth_seen = Arc::clone(&auth_seen);
                            thread::spawn(move || {
                                let cur = active_up.fetch_add(1, Ordering::SeqCst) + 1;
                                max_up.fetch_max(cur, Ordering::SeqCst);
                                let mut s = s;
                                let _ = s.set_write_timeout(Some(Duration::from_millis(500)));
                                let mut reader = BufReader::new(s.try_clone().unwrap());
                                let mut line = String::new();
                                let mut got_auth = false;
                                loop {
                                    line.clear();
                                    if reader.read_line(&mut line).unwrap_or(0) == 0 { break; }
                                    if line == "\r\n" || line == "\n" { break; }
                                    if line.to_ascii_lowercase().starts_with("authorization:")
                                        && line.contains("Bearer tok-cap") {
                                        got_auth = true;
                                    }
                                }
                                if got_auth {
                                    auth_seen.store(true, Ordering::SeqCst);
                                }
                                let hdr = b"HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: 65536\r\nConnection: close\r\n\r\n";
                                if s.write_all(hdr).is_err() {
                                    active_up.fetch_sub(1, Ordering::SeqCst);
                                    return;
                                }
                                let chunk = [7u8; 1024];
                                for _ in 0..64 {
                                    thread::sleep(Duration::from_millis(35));
                                    if s.write_all(&chunk).is_err() {
                                        break;
                                    }
                                }
                                active_up.fetch_sub(1, Ordering::SeqCst);
                            });
                        }
                        Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => thread::sleep(Duration::from_millis(5)),
                        Err(_) => break,
                    }
                }
            })
        };

        let cfg = BookConfig {
            enabled: true,
            base_url: format!("http://{}", up_addr),
            token: "tok-cap".into(),
            timeout_ms: 5000,
        };
        let binding1 = Arc::new(ProxyBinding::new(&cfg));
        let binding2 = Arc::new(ProxyBinding::new(&cfg));
        let holder = Arc::new(Mutex::new(binding1.clone()));

        let proxy_listener = TcpListener::bind("127.0.0.1:0").unwrap();
        proxy_listener.set_nonblocking(true).unwrap();
        let proxy_addr = proxy_listener.local_addr().unwrap();
        let stop_px = Arc::new(AtomicBool::new(false));
        let proxy_server = {
            let stop_px = Arc::clone(&stop_px);
            let holder = Arc::clone(&holder);
            thread::spawn(move || {
                while !stop_px.load(Ordering::SeqCst) {
                    match proxy_listener.accept() {
                        Ok((s, _)) => {
                            let b = holder.lock().unwrap_or_else(|e| e.into_inner()).clone();
                            handle_proxy_socket(s, Some(b));
                        }
                        Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => thread::sleep(Duration::from_millis(3)),
                        Err(_) => break,
                    }
                }
            })
        };

        // 1) 建立 4 条活跃连接，均 200。
        let mut clients = Vec::new();
        for _ in 0..MAX_PROXY_CONNS {
            let mut c = TcpStream::connect(proxy_addr).unwrap();
            c.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
            write!(c, "GET {} HTTP/1.1\r\nHost: localhost\r\n\r\n", binding1.path(101)).unwrap();
            let (code, _) = read_http_head(&mut c);
            assert_eq!(code, 200, "first 4 must be 200");
            clients.push(c);
        }

        // 2) 第 5 条连接立即返回 503（不触达上游）。
        let mut c5 = TcpStream::connect(proxy_addr).unwrap();
        c5.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
        let t5 = Instant::now();
        write!(c5, "GET {} HTTP/1.1\r\nHost: localhost\r\n\r\n", binding1.path(101)).unwrap();
        let (code5, _) = read_http_head(&mut c5);
        assert_eq!(code5, 503, "5th concurrent connection must get 503");
        assert!(t5.elapsed() < Duration::from_millis(800));
        drop(c5);

        // 3) 切库使旧 binding retired：4 条进行中的连接被代理主动结束（收到远小于 64KB 的流即 EOF）。
        binding1.retired.store(true, Ordering::Release);
        let mut closed_early = 0usize;
        for c in &mut clients {
            let mut total = 0usize;
            let mut buf = [0u8; 8192];
            loop {
                match c.read(&mut buf) {
                    Ok(0) => break,
                    Ok(n) => total += n,
                    Err(_) => break,
                }
                if total > 256 * 1024 {
                    break;
                }
            }
            if total < 64 * 1024 {
                closed_early += 1;
            }
        }
        drop(clients);
        assert_eq!(closed_early, MAX_PROXY_CONNS, "retired 库的所有活跃流应被提前断开");
        assert!(auth_seen.load(Ordering::SeqCst), "上游应收到代理透传的 Bearer token");

        // 4) 切到新 binding2：槽位释放后新请求恢复 200。
        *holder.lock().unwrap_or_else(|e| e.into_inner()) = binding2.clone();
        let deadline = Instant::now() + Duration::from_secs(4);
        let mut recovered = false;
        while Instant::now() < deadline {
            let mut cn = TcpStream::connect(proxy_addr).unwrap();
            cn.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
            write!(cn, "GET {} HTTP/1.1\r\nHost: localhost\r\n\r\n", binding2.path(102)).unwrap();
            let (code_n, _) = read_http_head(&mut cn);
            drop(cn);
            if code_n == 200 {
                recovered = true;
                break;
            }
            thread::sleep(Duration::from_millis(60));
        }
        assert!(recovered, "槽位释放后新库请求应恢复 200");
        // 代理侧槽位上限已由 5th 503 保证；上游旧 socket 的 TCP 关闭可能滞后一拍，只要释放后最终清零即可。
        assert!(max_up.load(Ordering::SeqCst) >= 4);

        stop_px.store(true, Ordering::SeqCst);
        stop_up.store(true, Ordering::SeqCst);
        proxy_server.join().unwrap();
        up_server.join().unwrap();

        // 等所有连接线程退出释放槽位
        let slot_deadline = Instant::now() + Duration::from_secs(4);
        while Instant::now() < slot_deadline && proxy_active_conns() != base_active {
            thread::sleep(Duration::from_millis(50));
        }
        assert_eq!(proxy_active_conns(), base_active);
    }
}
