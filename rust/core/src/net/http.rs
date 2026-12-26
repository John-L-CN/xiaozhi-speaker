//! HTTP 底座：ureq 同步客户端 + 中文错误文案 + 流式逐行回调。
//!
//! 契约（`docs/CORE_API.md` §7）：
//! - 所有请求统一带 `User-Agent: TangbaoSpeaker/1.0 (Android)`；
//! - **非 2xx 不算错误**：照常返回 `Resp { status, body }`，由上层决定怎么处理；
//! - 只有网络层失败（DNS / 连接 / 超时 / TLS）才 `Err(String)`，文案是可读中文。
//!
//! 超时策略（ureq 2.x 语义：`.timeout()` 会覆盖 `timeout_read`/`timeout_write`）：
//! - 普通请求：`timeout_connect(t)` + `timeout(t)`，整体不超 `t`；
//! - 流式请求：连接和写超时 t，读超时 max(t, 5s)。
//! - 对话 watch 作用域内：HTTPS 与明文 HTTP 读写均每 100ms 检查取消/截止；明文走同线程 HTTP/1.1
//!   分段收发，DNS 走有界线程池并每 50ms 检查取消。

use std::io::{BufRead, BufReader, Read};
use std::time::Duration;

/// 统一 User-Agent，方便服务端风控与日志区分设备。
pub const USER_AGENT: &str = "TangbaoSpeaker/1.0 (Android)";

/// 流式读取的最小读超时下限；实际读超时取调用方传入的 timeout_ms（默认 60s，轮次预算可收紧到数秒）。
const MIN_READ_TIMEOUT_MS: u64 = 5_000;

/// 响应体硬上限，防止异常服务端撑爆内存（TTS 音频远小于此值）。
const MAX_BODY_BYTES: usize = 16 * 1024 * 1024;

/// multipart 分隔边界；固定值便于单测断言结构。
const MULTIPART_BOUNDARY: &str = "TangbaoSpeakerBoundary7MA4YWxkTrZu0gW";

/// 一次 HTTP 响应。`status` 可能是 4xx/5xx，`body` 是原始字节，`headers` 保留全部响应头（含多个 Set-Cookie）。
#[derive(Debug, Clone)]
pub struct Resp {
    pub status: u16,
    pub body: Vec<u8>,
    pub headers: Vec<(String, String)>,
}

impl Resp {
    /// 以 UTF-8 宽容解码（非法字节替换为 `�`）。
    pub fn text(&self) -> String {
        String::from_utf8_lossy(&self.body).into_owned()
    }

    /// 解析 JSON；失败给中文错误。
    pub fn json(&self) -> Result<serde_json::Value, String> {
        serde_json::from_slice::<serde_json::Value>(&self.body)
            .map_err(|e| format!("响应不是合法 JSON：{}", e))
    }

    /// 返回全部 `Set-Cookie` 响应头值（大小写不敏感）。
    pub fn set_cookies(&self) -> Vec<String> {
        self.headers
            .iter()
            .filter(|(k, _)| k.eq_ignore_ascii_case("set-cookie"))
            .map(|(_, v)| v.clone())
            .collect()
    }

    /// 返回首个匹配名称的响应头值（大小写不敏感）。
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }
}

/// 把 endpoint 与 API 路径拼起来：已含该路径就直接用，否则去尾部斜杠再拼。
///
/// `join_api_path("https://api.x.com/v1/", "/chat/completions")`
/// → `"https://api.x.com/v1/chat/completions"`
pub fn join_api_path(endpoint: &str, path: &str) -> String {
    let base = endpoint.trim().trim_end_matches('/');
    if base.ends_with(path.trim_end_matches('/')) || base.contains(path.trim_end_matches('/')) {
        base.to_string()
    } else {
        format!("{}{}", base, path)
    }
}

// ─────────────────────────── agent 构造 ───────────────────────────

fn agent(timeout_ms: u64, headers: &[(&str, String)]) -> ureq::Agent {
    let t = Duration::from_millis(timeout_ms.max(1));
    let mut builder = ureq::AgentBuilder::new().timeout_connect(t).timeout(t);
    if interruptible::watching() {
        builder = builder
            .tls_connector(std::sync::Arc::new(interruptible::Connector))
            .resolver(interruptible::resolver());
    }
    if !has_header(headers, "user-agent") {
        builder = builder.user_agent(USER_AGENT);
    }
    builder.build()
}

mod interruptible;
pub(crate) use interruptible::watch_stream;

fn stream_agent(timeout_ms: u64, headers: &[(&str, String)]) -> ureq::Agent {
    let t = Duration::from_millis(timeout_ms.max(1));
    let read = Duration::from_millis(timeout_ms.max(MIN_READ_TIMEOUT_MS));
    let mut builder = ureq::AgentBuilder::new()
        .timeout_connect(t)
        .timeout_write(t)
        .timeout_read(read);
    if interruptible::watching() {
        builder = builder
            .tls_connector(std::sync::Arc::new(interruptible::Connector))
            .resolver(interruptible::resolver());
    }
    if !has_header(headers, "user-agent") {
        builder = builder.user_agent(USER_AGENT);
    }
    builder.build()
}

// ─────────────────────────── 错误文案 ───────────────────────────

/// 把 ureq 的传输层错误翻成可读中文。`Status` 分支不会被调用（已当成功处理）。
fn transport_err(e: &ureq::Error) -> String {
    match e {
        ureq::Error::Status(code, _) => format!("HTTP 状态码异常：{}", code),
        ureq::Error::Transport(t) => {
            let detail = t
                .message()
                .map(|m| m.to_string())
                .unwrap_or_else(|| t.to_string());
            let lower = detail.to_lowercase();
            let head = if lower.contains("timed out") || lower.contains("timeout") {
                "请求超时"
            } else if matches!(t.kind(), ureq::ErrorKind::Dns) {
                "域名解析失败"
            } else if lower.contains("ssl")
                || lower.contains("tls")
                || lower.contains("certificate")
                || lower.contains("handshake")
            {
                "TLS 握手失败"
            } else if matches!(
                t.kind(),
                ureq::ErrorKind::InvalidUrl | ureq::ErrorKind::UnknownScheme
            ) {
                "请求地址无效"
            } else {
                "网络连接失败"
            };
            format!("{}：{}", head, detail)
        }
    }
}

// ─────────────────────────── 底层收发 ───────────────────────────

fn read_resp(resp: ureq::Response) -> Resp {
    let status = resp.status();
    let mut headers = Vec::new();
    for name in resp.headers_names() {
        for val in resp.all(&name) {
            headers.push((name.clone(), val.to_string()));
        }
    }
    let mut body = Vec::new();
    let mut reader = resp.into_reader().take(MAX_BODY_BYTES as u64);
    // 读 body 失败时保留已读部分：状态码比 body 更重要。
    let _ = reader.read_to_end(&mut body);
    Resp {
        status,
        body,
        headers,
    }
}

/// 统一的「发送并保留非 2xx」收尾。
fn send_request(req: ureq::Request, body: &[u8]) -> Result<Resp, String> {
    match req.send_bytes(body) {
        Ok(resp) => Ok(read_resp(resp)),
        Err(ureq::Error::Status(_, resp)) => Ok(read_resp(resp)),
        Err(e) => Err(transport_err(&e)),
    }
}

/// 补默认 Content-Type（调用方显式给了就不覆盖，大小写不敏感比较）。
fn has_header(headers: &[(&str, String)], name: &str) -> bool {
    headers
        .iter()
        .any(|(k, _)| k.eq_ignore_ascii_case(name))
}

// ─────────────────────────── 公开 API ───────────────────────────

/// 同步 GET。
pub fn get(url: &str, headers: &[(&str, String)], timeout_ms: u64) -> Result<Resp, String> {
    let ag = agent(timeout_ms, headers);
    let mut req = ag.get(url);
    for (k, v) in headers {
        req = req.set(k, v.as_str());
    }
    match req.call() {
        Ok(resp) => Ok(read_resp(resp)),
        Err(ureq::Error::Status(_, resp)) => Ok(read_resp(resp)),
        Err(e) => Err(transport_err(&e)),
    }
}

/// 同步 GET，不跟随重定向。返回的 3xx 响应保留 `Location` 与 `Set-Cookie`，
/// 便于登录流程逐跳收集 Cookie。
pub fn get_no_redirect(
    url: &str,
    headers: &[(&str, String)],
    timeout_ms: u64,
) -> Result<Resp, String> {
    let t = Duration::from_millis(timeout_ms.max(1));
    let mut builder = ureq::AgentBuilder::new()
        .timeout_connect(t)
        .timeout(t)
        .redirects(0);
    if !has_header(headers, "user-agent") {
        builder = builder.user_agent(USER_AGENT);
    }
    let ag = builder.build();
    let mut req = ag.get(url);
    for (k, v) in headers {
        req = req.set(k, v.as_str());
    }
    match req.call() {
        Ok(resp) => Ok(read_resp(resp)),
        Err(ureq::Error::Status(_, resp)) => Ok(read_resp(resp)),
        Err(e) => Err(transport_err(&e)),
    }
}

pub(crate) fn resolve_redirect_url(base: &str, loc: &str) -> String {
    let l = loc.trim();
    if l.starts_with("http://") || l.starts_with("https://") {
        return l.to_string();
    }
    let scheme_end = base.find("://").map(|i| i + 3).unwrap_or(0);
    let scheme = &base[..scheme_end];
    if l.starts_with("//") {
        return format!("{}{}", &scheme[..scheme.len().saturating_sub(2)], l);
    }
    let after_scheme = &base[scheme_end..];
    let origin_end = after_scheme
        .find('/')
        .map(|i| scheme_end + i)
        .unwrap_or(base.len());
    let origin = &base[..origin_end];
    if l.starts_with('/') {
        return format!("{}{}", origin, l);
    }
    let dir_end = base
        .rfind('/')
        .filter(|&i| i >= scheme_end)
        .map(|i| i + 1)
        .unwrap_or(base.len());
    format!("{}{}", &base[..dir_end], l)
}

/// 探测音频流 URL（跟踪最多 5 次含跨协议在内的重定向，仅拉 0..1 字节），
/// 返回 `(http_status, lowercase_content_type, final_direct_url)`。
pub fn probe_audio_url(url: &str, timeout_ms: u64) -> Result<(u16, String, String), String> {
    let t = Duration::from_millis(timeout_ms.max(500));
    let ag = ureq::AgentBuilder::new()
        .timeout_connect(t)
        .timeout(t)
        .redirects(0)
        .user_agent(
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        )
        .build();
    let mut cur = url.trim().to_string();
    for _ in 0..=5 {
        let req = ag.get(&cur).set("Range", "bytes=0-1");
        let resp = match req.call() {
            Ok(r) => r,
            Err(ureq::Error::Status(_, r)) => r,
            Err(e) => return Err(transport_err(&e)),
        };
        let status = resp.status();
        if matches!(status, 301 | 302 | 303 | 307 | 308) {
            let Some(loc) = resp.header("Location") else {
                return Err(format!("重定向 HTTP {} 缺少 Location", status));
            };
            let next = resolve_redirect_url(&cur, loc);
            if next.is_empty() || next == cur {
                return Err("重定向地址无效".into());
            }
            cur = next;
            continue;
        }
        let ctype = resp
            .header("Content-Type")
            .unwrap_or("")
            .trim()
            .to_ascii_lowercase();
        let mut tiny = [0u8; 64];
        let _ = resp.into_reader().take(64).read(&mut tiny);
        return Ok((status, ctype, cur));
    }
    Err("音频地址重定向次数过多".into())
}

/// 同步 POST（原样发送字节，默认 `application/json`）。
pub fn post_json(
    url: &str,
    headers: &[(&str, String)],
    body: &[u8],
    timeout_ms: u64,
) -> Result<Resp, String> {
    if interruptible::watching() && url.starts_with("http://") {
        return interruptible::plain_post(url, headers, body, timeout_ms);
    }
    let ag = agent(timeout_ms, headers);
    let mut req = ag.post(url);
    for (k, v) in headers {
        req = req.set(k, v.as_str());
    }
    if !has_header(headers, "content-type") {
        req = req.set("Content-Type", "application/json");
    }
    send_request(req, body)
}

/// multipart/form-data 上传；`file` 为 (字段名, 文件名, 内容)。
pub fn post_multipart(
    url: &str,
    headers: &[(&str, String)],
    fields: &[(&str, String)],
    file: Option<(&str, &str, &[u8])>,
    timeout_ms: u64,
) -> Result<Resp, String> {
    let (boundary, body) = build_multipart_body(fields, file);
    if interruptible::watching() && url.starts_with("http://") {
        let mut mh: Vec<(&str, String)> = headers.to_vec();
        mh.push(("Content-Type", format!("multipart/form-data; boundary={}", boundary)));
        return interruptible::plain_post(url, &mh, &body, timeout_ms);
    }
    let ag = agent(timeout_ms, headers);
    let mut req = ag.post(url);
    for (k, v) in headers {
        req = req.set(k, v.as_str());
    }
    req = req.set(
        "Content-Type",
        &format!("multipart/form-data; boundary={}", boundary),
    );
    send_request(req, &body)
}

/// 流式 POST：逐行回调（含 `data: ...` 行），回调返回 `false` 立即中断并返回当前状态码。
pub fn post_stream(
    url: &str,
    headers: &[(&str, String)],
    body: &[u8],
    timeout_ms: u64,
    on_line: &mut dyn FnMut(&str) -> bool,
) -> Result<u16, String> {
    if interruptible::cancelled() {
        return Err("已取消".into());
    }
    if interruptible::watching() && url.starts_with("http://") {
        return interruptible::plain_post_stream(url, headers, body, timeout_ms, on_line);
    }
    let ag = stream_agent(timeout_ms, headers);
    let mut req = ag.post(url);
    for (k, v) in headers {
        req = req.set(k, v.as_str());
    }
    if !has_header(headers, "content-type") {
        req = req.set("Content-Type", "application/json");
    }
    let resp = match req.send_bytes(body) {
        Ok(r) => r,
        Err(ureq::Error::Status(_, r)) => r,
        Err(e) => return Err(transport_err(&e)),
    };

    let status = resp.status();
    let mut reader = BufReader::new(resp.into_reader());
    let mut buf: Vec<u8> = Vec::new();
    let mut delivered = false;

    loop {
        buf.clear();
        let result = reader.read_until(b'\n', &mut buf);
        if interruptible::cancelled() {
            return Err("已取消".into());
        }
        match result {
            Ok(0) => break,
            Ok(_) => {
                // 用 lossy 解码：不因个别坏字节掐断整条流。
                let owned = String::from_utf8_lossy(&buf).into_owned();
                let line = owned.trim_end_matches(['\r', '\n']);
                delivered = true;
                if !on_line(line) {
                    return Ok(status);
                }
            }
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(e) => {
                // 已交付过内容就当作正常结束（流被截断也比丢掉已收文本好）。
                return if delivered {
                    Ok(status)
                } else {
                    Err(format!("读取响应流失败：{}", e))
                };
            }
        }
    }
    Ok(status)
}

// ─────────────────────── multipart 拼装 ───────────────────────

/// 组装 multipart body，返回 (boundary, bytes)。
///
/// 每个 part：`--BOUNDARY\r\n` + `Content-Disposition: ...\r\n` + 可选
/// `Content-Type: ...\r\n` + `\r\n` + 内容 + `\r\n`；结尾 `--BOUNDARY--\r\n`。
fn build_multipart_body(
    fields: &[(&str, String)],
    file: Option<(&str, &str, &[u8])>,
) -> (String, Vec<u8>) {
    let b = MULTIPART_BOUNDARY;
    let mut out: Vec<u8> = Vec::new();

    for (name, value) in fields {
        out.extend_from_slice(format!("--{}\r\n", b).as_bytes());
        out.extend_from_slice(
            format!("Content-Disposition: form-data; name=\"{}\"\r\n\r\n", name).as_bytes(),
        );
        out.extend_from_slice(value.as_bytes());
        out.extend_from_slice(b"\r\n");
    }

    if let Some((name, filename, data)) = file {
        let ctype = content_type_for(filename);
        out.extend_from_slice(format!("--{}\r\n", b).as_bytes());
        out.extend_from_slice(
            format!(
                "Content-Disposition: form-data; name=\"{}\"; filename=\"{}\"\r\n",
                name, filename
            )
            .as_bytes(),
        );
        out.extend_from_slice(format!("Content-Type: {}\r\n\r\n", ctype).as_bytes());
        out.extend_from_slice(data);
        out.extend_from_slice(b"\r\n");
    }

    out.extend_from_slice(format!("--{}--\r\n", b).as_bytes());
    (b.to_string(), out)
}

fn content_type_for(filename: &str) -> &'static str {
    let lower = filename.to_ascii_lowercase();
    if lower.ends_with(".wav") {
        "audio/wav"
    } else if lower.ends_with(".mp3") {
        "audio/mpeg"
    } else if lower.ends_with(".m4a") || lower.ends_with(".mp4") {
        "audio/mp4"
    } else if lower.ends_with(".ogg") {
        "audio/ogg"
    } else if lower.ends_with(".jpg") || lower.ends_with(".jpeg") {
        "image/jpeg"
    } else if lower.ends_with(".png") {
        "image/png"
    } else {
        "application/octet-stream"
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn find(hay: &[u8], needle: &[u8]) -> Option<usize> {
        hay.windows(needle.len()).position(|w| w == needle)
    }

    #[test]
    fn user_agent_is_fixed_contract_value() {
        assert_eq!(USER_AGENT, "TangbaoSpeaker/1.0 (Android)");
    }

    #[test]
    fn multipart_structure_has_crlf_and_boundaries() {
        let fields = [
            ("model", "whisper-1".to_string()),
            ("language", "zh".to_string()),
        ];
        let (boundary, body) = build_multipart_body(&fields, Some(("file", "audio.wav", b"RIFFxx")));
        assert_eq!(boundary, MULTIPART_BOUNDARY);

        let text = String::from_utf8_lossy(&body).into_owned();
        assert!(text.starts_with(&format!("--{}\r\n", boundary)));
        assert!(text.ends_with(&format!("--{}--\r\n", boundary)));
        assert!(text.contains(
            "Content-Disposition: form-data; name=\"model\"\r\n\r\nwhisper-1\r\n"
        ));
        assert!(text.contains("Content-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\nContent-Type: audio/wav\r\n\r\n"));

        // 音频二进制原样嵌入
        assert!(find(&body, b"RIFFxx").is_some());
        // boundary 出现次数 = 2 个字段 + 1 个文件 + 1 个收尾
        let parts = text.matches(&format!("--{}", boundary)).count();
        assert_eq!(parts, 4, "2 字段 + 1 文件 + 收尾 = 4 处 boundary");
        // 结构完整：任何 LF 都必须紧跟 CR，不能出现裸 LF
        for (i, b) in body.iter().enumerate() {
            if *b == b'\n' {
                assert!(i > 0 && body[i - 1] == b'\r', "第 {} 字节出现裸 LF", i);
            }
        }
    }

    #[test]
    fn multipart_without_file_ends_cleanly() {
        let (boundary, body) = build_multipart_body(&[("a", "1".to_string())], None);
        let text = String::from_utf8_lossy(&body).into_owned();
        assert_eq!(
            text,
            format!(
                "--{0}\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\n1\r\n--{0}--\r\n",
                boundary
            )
        );
    }

    #[test]
    fn content_type_by_extension() {
        assert_eq!(content_type_for("audio.wav"), "audio/wav");
        assert_eq!(content_type_for("A.MP3"), "audio/mpeg");
        assert_eq!(content_type_for("x.m4a"), "audio/mp4");
        assert_eq!(content_type_for("x.bin"), "application/octet-stream");
    }

    #[test]
    fn resp_text_and_json() {
        let ok = Resp {
            status: 200,
            body: br#"{"a":1}"#.to_vec(),
            headers: vec![
                ("Content-Type".into(), "application/json".into()),
                ("Set-Cookie".into(), "ttwid=abc; Path=/".into()),
                ("set-cookie".into(), "sessionid=xyz; HttpOnly".into()),
            ],
        };
        assert_eq!(ok.text(), r#"{"a":1}"#);
        assert_eq!(ok.json().unwrap()["a"], 1);
        assert_eq!(ok.header("content-type"), Some("application/json"));
        assert_eq!(ok.set_cookies().len(), 2);

        let bad = Resp {
            status: 500,
            body: b"oops".to_vec(),
            headers: vec![],
        };
        assert!(bad.json().unwrap_err().starts_with("响应不是合法 JSON"));
    }

    #[test]
    fn join_api_path_handles_slashes_and_existing_path() {
        assert_eq!(
            join_api_path("https://api.x.com/v1", "/chat/completions"),
            "https://api.x.com/v1/chat/completions"
        );
        assert_eq!(
            join_api_path("https://api.x.com/v1/", "/chat/completions"),
            "https://api.x.com/v1/chat/completions"
        );
        assert_eq!(
            join_api_path("https://api.x.com/v1/chat/completions", "/chat/completions"),
            "https://api.x.com/v1/chat/completions"
        );
        assert_eq!(
            join_api_path("  https://api.x.com/v1  ", "/audio/speech"),
            "https://api.x.com/v1/audio/speech"
        );
    }

    #[test]
    fn has_header_is_case_insensitive() {
        let hs = [("Content-Type", "application/json".to_string())];
        assert!(has_header(&hs, "content-type"));
        assert!(!has_header(&[], "content-type"));
    }

    #[test]
    fn resolve_redirect_url_handles_absolute_root_and_relative() {
        assert_eq!(
            resolve_redirect_url("https://a.example/x/y", "https://b.example/z"),
            "https://b.example/z"
        );
        assert_eq!(
            resolve_redirect_url("https://a.example/x/y", "/z?q=1"),
            "https://a.example/z?q=1"
        );
        assert_eq!(
            resolve_redirect_url("https://a.example/x/y", "z?q=1"),
            "https://a.example/x/z?q=1"
        );
        assert_eq!(
            resolve_redirect_url("https://a.example/x/y", "//b.example/z"),
            "https://b.example/z"
        );
    }

    #[test]
    fn get_no_redirect_preserves_redirect_headers() {
        use std::io::{Read, Write};
        use std::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let handle = std::thread::spawn(move || {
            if let Ok((mut stream, _)) = listener.accept() {
                let mut buf = [0u8; 1024];
                let _ = stream.read(&mut buf);
                let _ = stream.write_all(
                    b"HTTP/1.1 302 Found\r\nLocation: /next\r\nSet-Cookie: a=b; Path=/\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                );
            }
        });
        let url = format!("http://{}/start", addr);
        let resp = get_no_redirect(&url, &[], 5000).unwrap();
        handle.join().unwrap();
        assert_eq!(resp.status, 302);
        assert_eq!(resp.header("location"), Some("/next"));
        assert_eq!(resp.set_cookies(), vec!["a=b; Path=/".to_string()]);
    }
}
