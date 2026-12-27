//! 同步请求期间的取消与总预算控制：TLS 与明文 HTTP 均在同一线程按 100ms 分段读写；
//! DNS 走最多 4 个并发解析线程并用 50ms 轮询取消，超限拒绝新解析而不堆积后台线程。
use std::cell::RefCell;
use std::io::{self, BufRead, BufReader, Read, Write};
use std::net::{SocketAddr, TcpStream, ToSocketAddrs};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{mpsc, Arc, OnceLock};
use std::time::{Duration, Instant};
use ureq::{rustls, ReadWrite, TlsConnector};

use super::{Resp, USER_AGENT};

type Check = Box<dyn Fn() -> bool>;
thread_local! {
    static CHECK: RefCell<Option<Check>> = const { RefCell::new(None) };
}

pub(crate) struct Guard(Option<Check>);

impl Drop for Guard {
    fn drop(&mut self) {
        CHECK.with(|slot| slot.replace(self.0.take()));
    }
}

pub(crate) fn watch_stream(check: impl Fn() -> bool + 'static) -> Guard {
    Guard(CHECK.with(|slot| slot.replace(Some(Box::new(check)))))
}

pub(super) fn watching() -> bool {
    CHECK.with(|slot| slot.borrow().is_some())
}

pub(super) fn cancelled() -> bool {
    CHECK.with(|slot| slot.borrow().as_ref().is_some_and(|f| f()))
}

pub(super) struct Connector;

impl TlsConnector for Connector {
    fn connect(&self, host: &str, io: Box<dyn ReadWrite>) -> Result<Box<dyn ReadWrite>, ureq::Error> {
        static CONFIG: OnceLock<Arc<rustls::ClientConfig>> = OnceLock::new();
        let config = CONFIG.get_or_init(|| {
            let roots = rustls::RootCertStore::from_iter(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
            // 与锁定的 ureq 2.12 保持相同的 ring 提供方和 WebPKI 根证书。
            #[allow(deprecated)]
            let provider = rustls::crypto::ring::default_provider();
            Arc::new(rustls::ClientConfig::builder_with_provider(provider.into())
                .with_safe_default_protocol_versions().expect("ring supports TLS 1.2 and 1.3")
                .with_root_certificates(roots)
                .with_no_client_auth())
        });
        config.connect(host, Box::new(Polling(io, None)))
    }
}

#[derive(Debug)]
struct Polling(Box<dyn ReadWrite>, Option<Instant>);

impl ReadWrite for Polling {
    fn socket(&self) -> Option<&TcpStream> {
        self.0.socket()
    }
}

impl Write for Polling {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        if self.socket().is_none() {
            return self.0.write(buf);
        }
        let original = self.socket().unwrap().write_timeout()?;
        let slice = Duration::from_millis(100);
        let started = Instant::now();
        let result = loop {
            if cancelled() {
                break Err(io::Error::new(io::ErrorKind::ConnectionAborted, "已取消"));
            }
            let cap = match self.1 {
                Some(dl) => dl.saturating_duration_since(Instant::now()),
                None => original
                    .map(|t| t.saturating_sub(started.elapsed()))
                    .unwrap_or(slice),
            };
            if cap.is_zero() {
                break Err(io::ErrorKind::TimedOut.into());
            }
            if let Err(e) = self.socket().unwrap().set_write_timeout(Some(cap.min(slice))) {
                break Err(e);
            }
            match self.0.write(buf) {
                Err(e) if matches!(e.kind(), io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock) => continue,
                other => break other,
            }
        };
        if let Some(s) = self.socket() {
            let _ = s.set_write_timeout(original);
        }
        result
    }

    fn flush(&mut self) -> io::Result<()> {
        self.0.flush()
    }
}

impl Read for Polling {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.socket().is_none() {
            return self.0.read(buf);
        }
        let original = self.socket().unwrap().read_timeout()?;
        let slice = Duration::from_millis(100);
        let started = Instant::now();
        let result = loop {
            if cancelled() {
                break Err(io::Error::new(io::ErrorKind::ConnectionAborted, "已取消"));
            }
            let cap = match self.1 {
                Some(dl) => dl.saturating_duration_since(Instant::now()),
                None => original
                    .map(|t| t.saturating_sub(started.elapsed()))
                    .unwrap_or(slice),
            };
            if cap.is_zero() {
                break Err(io::ErrorKind::TimedOut.into());
            }
            if let Err(e) = self.socket().unwrap().set_read_timeout(Some(cap.min(slice))) {
                break Err(e);
            }
            match self.0.read(buf) {
                Err(e) if matches!(e.kind(), io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock) => continue,
                other => break other,
            }
        };
        if let Some(s) = self.socket() {
            let _ = s.set_read_timeout(original);
        }
        result
    }
}

// ─────────────────────────── 有界可取消 DNS ───────────────────────────

static DNS_IN_FLIGHT: AtomicUsize = AtomicUsize::new(0);
const DNS_MAX_CONCURRENT: usize = 4;

struct DnsSlot;
impl Drop for DnsSlot {
    fn drop(&mut self) {
        DNS_IN_FLIGHT.fetch_sub(1, Ordering::SeqCst);
    }
}

fn resolve_cancellable(netloc: &str, deadline: Instant) -> io::Result<Vec<SocketAddr>> {
    if cancelled() {
        return Err(io::Error::new(io::ErrorKind::ConnectionAborted, "已取消"));
    }
    if let Ok(addr) = netloc.parse::<SocketAddr>() {
        return Ok(vec![addr]);
    }
    if DNS_IN_FLIGHT.fetch_add(1, Ordering::SeqCst) >= DNS_MAX_CONCURRENT {
        DNS_IN_FLIGHT.fetch_sub(1, Ordering::SeqCst);
        return Err(io::Error::new(io::ErrorKind::WouldBlock, "DNS 并发查询已达上限"));
    }
    let (tx, rx) = mpsc::channel();
    let host = netloc.to_owned();
    let spawn_res = std::thread::Builder::new()
        .name("tangbao-dns".into())
        .spawn(move || {
            let _slot = DnsSlot;
            let res = host.as_str().to_socket_addrs().map(|it| it.collect::<Vec<_>>());
            let _ = tx.send(res);
        });
    if let Err(e) = spawn_res {
        DNS_IN_FLIGHT.fetch_sub(1, Ordering::SeqCst);
        return Err(e);
    }
    loop {
        if cancelled() {
            return Err(io::Error::new(io::ErrorKind::ConnectionAborted, "已取消"));
        }
        let now = Instant::now();
        if now >= deadline {
            return Err(io::Error::new(io::ErrorKind::TimedOut, "域名解析超时"));
        }
        let wait = (deadline - now).min(Duration::from_millis(50));
        match rx.recv_timeout(wait) {
            Ok(res) => return res,
            Err(mpsc::RecvTimeoutError::Timeout) => continue,
            Err(mpsc::RecvTimeoutError::Disconnected) => {
                return Err(io::Error::other("域名解析线程异常退出"));
            }
        }
    }
}

pub(super) fn resolver() -> impl ureq::Resolver {
    struct R;
    impl ureq::Resolver for R {
        fn resolve(&self, netloc: &str) -> io::Result<Vec<SocketAddr>> {
            resolve_cancellable(netloc, Instant::now() + Duration::from_secs(4))
        }
    }
    R
}

fn io_err_text(prefix: &str, e: &io::Error) -> String {
    if e.kind() == io::ErrorKind::ConnectionAborted {
        return "已取消".into();
    }
    if matches!(e.kind(), io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock) {
        return format!("请求超时：{}", prefix);
    }
    format!("{}：{}", prefix, e)
}

// ─────────────────────────── 明文 HTTP/1.1（仅在 watch 作用域内启用） ───────────────────────────

enum BodyFrame {
    Length { left: usize },
    Chunked { left: usize, crlf: bool, done: bool },
    UntilEof,
}

struct FramedBody {
    reader: BufReader<Polling>,
    frame: BodyFrame,
}

impl Read for FramedBody {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        match &mut self.frame {
            BodyFrame::UntilEof => self.reader.read(buf),
            BodyFrame::Length { left } => {
                if *left == 0 {
                    return Ok(0);
                }
                let take = buf.len().min(*left);
                let n = self.reader.read(&mut buf[..take])?;
                *left -= n;
                Ok(n)
            }
            BodyFrame::Chunked { left, crlf, done } => {
                if *done {
                    return Ok(0);
                }
                if *left == 0 {
                    if *crlf {
                        expect_crlf(&mut self.reader)?;
                        *crlf = false;
                    }
                    let mut line = Vec::new();
                    if read_line_strip_crlf(&mut self.reader, &mut line, 8192)? == 0 {
                        return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "缺少 chunk 头"));
                    }
                    let text = String::from_utf8_lossy(&line).into_owned();
                    let hex = text.split(';').next().unwrap_or("").trim().to_string();
                    let size = usize::from_str_radix(&hex, 16)
                        .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "chunk 长度非法"))?;
                    if size == 0 {
                        loop {
                            let mut t = Vec::new();
                            if read_line_strip_crlf(&mut self.reader, &mut t, 16384)? == 0 || t.is_empty() {
                                break;
                            }
                        }
                        *done = true;
                        return Ok(0);
                    }
                    *left = size;
                }
                let take = buf.len().min(*left);
                let n = self.reader.read(&mut buf[..take])?;
                if n == 0 {
                    return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "chunk 提前结束"));
                }
                *left -= n;
                if *left == 0 {
                    *crlf = true;
                }
                Ok(n)
            }
        }
    }
}

fn read_line_strip_crlf(reader: &mut BufReader<Polling>, out: &mut Vec<u8>, max: usize) -> io::Result<usize> {
    out.clear();
    let n = reader.read_until(b'\n', out)?;
    if n == 0 {
        return Ok(0);
    }
    if out.last() == Some(&b'\n') {
        out.pop();
        if out.last() == Some(&b'\r') {
            out.pop();
        }
    }
    if out.len() > max {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "行过长"));
    }
    Ok(n)
}

fn expect_crlf(reader: &mut BufReader<Polling>) -> io::Result<()> {
    let mut two = [0u8; 2];
    reader.read_exact(&mut two)?;
    if &two != b"\r\n" {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "chunk 结束符缺失"));
    }
    Ok(())
}

fn split_host_port(authority: &str) -> Result<(String, u16), String> {
    if authority.contains('@') {
        return Err("URL authority 不支持内嵌凭据".into());
    }
    if let Some(rest) = authority.strip_prefix('[') {
        let Some(end) = rest.find(']') else {
            return Err("IPv6 地址缺少右括号".into());
        };
        let host = rest[..end].to_string();
        let tail = &rest[end + 1..];
        let port = if tail.is_empty() {
            80
        } else if let Some(p) = tail.strip_prefix(':') {
            p.parse::<u16>().map_err(|_| "端口非法".to_string())?
        } else {
            return Err("IPv6 地址后缀非法".into());
        };
        return Ok((host, port));
    }
    if let Some((h, p)) = authority.rsplit_once(':') {
        if !h.contains(':') && !p.is_empty() {
            if let Ok(port) = p.parse::<u16>() {
                return Ok((h.to_string(), port));
            }
        }
    }
    if authority.is_empty() {
        return Err("URL 缺少主机名".into());
    }
    Ok((authority.to_string(), 80))
}

fn plain_open(
    url: &str,
    headers: &[(&str, String)],
    body: &[u8],
    timeout_ms: u64,
) -> Result<(u16, Vec<(String, String)>, FramedBody), String> {
    if cancelled() {
        return Err("已取消".into());
    }
    let rest = url
        .strip_prefix("http://")
        .ok_or_else(|| "明文传输仅支持 http:// 地址".to_string())?;
    let (authority, path) = match rest.find('/') {
        Some(idx) => (&rest[..idx], &rest[idx..]),
        None => (rest, "/"),
    };
    let path = path.split('#').next().unwrap_or("/");
    let (host, port) = split_host_port(authority)?;
    let netloc = if host.contains(':') {
        format!("[{}]:{}", host, port)
    } else {
        format!("{}:{}", host, port)
    };
    let budget = Duration::from_millis(timeout_ms.max(1));
    let deadline = Instant::now() + budget;

    let addrs = resolve_cancellable(&netloc, deadline)
        .map_err(|e| io_err_text("域名解析失败", &e))?;
    if addrs.is_empty() {
        return Err("域名解析失败：没有可用地址".into());
    }

    let mut last_err = String::from("连接失败");
    let mut stream = None;
    for addr in addrs {
        if cancelled() {
            return Err("已取消".into());
        }
        let now = Instant::now();
        if now >= deadline {
            return Err("连接超时（超出本轮预算）".into());
        }
        let connect_to = (deadline - now).min(Duration::from_secs(5));
        match TcpStream::connect_timeout(&addr, connect_to) {
            Ok(s) => {
                stream = Some(s);
                break;
            }
            Err(e) => {
                last_err = io_err_text("连接失败", &e);
                continue;
            }
        }
    }
    let tcp = stream.ok_or(last_err)?;
    let _ = tcp.set_nodelay(true);
    tcp.set_read_timeout(Some(Duration::from_secs(30)))
        .map_err(|e| format!("设置读超时失败：{}", e))?;
    tcp.set_write_timeout(Some(Duration::from_secs(5)))
        .map_err(|e| format!("设置写超时失败：{}", e))?;

    let mut head = format!(
        "POST {} HTTP/1.1\r\nHost: {}\r\nAccept-Encoding: identity\r\nContent-Length: {}\r\n",
        path,
        authority,
        body.len()
    );
    for (k, v) in headers {
        if k.eq_ignore_ascii_case("host")
            || k.eq_ignore_ascii_case("content-length")
            || k.eq_ignore_ascii_case("connection")
            || k.eq_ignore_ascii_case("accept-encoding")
        {
            continue;
        }
        head.push_str(&format!("{}: {}\r\n", k, v));
    }
    if !headers.iter().any(|(k, _)| k.eq_ignore_ascii_case("user-agent")) {
        head.push_str(&format!("User-Agent: {}\r\n", USER_AGENT));
    }
    if !headers.iter().any(|(k, _)| k.eq_ignore_ascii_case("content-type")) {
        head.push_str("Content-Type: application/json\r\n");
    }
    head.push_str("Connection: close\r\n\r\n");
    let request_bytes = [head.as_bytes(), body].concat();

    let mut writer = Polling(Box::new(tcp), Some(deadline));
    writer
        .write_all(&request_bytes)
        .and_then(|_| writer.flush())
        .map_err(|e| io_err_text("发送请求失败", &e))?;
    let mut reader = BufReader::new(writer);

    loop {
        let mut line = Vec::new();
        let n = read_line_strip_crlf(&mut reader, &mut line, 65536)
            .map_err(|e| io_err_text("读取响应头失败", &e))?;
        if n == 0 {
            return Err("连接在收到响应头前关闭".into());
        }
        let text = String::from_utf8_lossy(&line).into_owned();
        let status: u16 = text
            .split_whitespace()
            .nth(1)
            .and_then(|s| s.parse().ok())
            .ok_or_else(|| "响应状态行非法".to_string())?;
        let mut headers = Vec::new();
        loop {
            let mut hl = Vec::new();
            let hn = read_line_strip_crlf(&mut reader, &mut hl, 65536)
                .map_err(|e| io_err_text("读取响应头失败", &e))?;
            if hn == 0 {
                return Err("响应头未结束连接即关闭".into());
            }
            if hl.is_empty() {
                break;
            }
            let s = String::from_utf8_lossy(&hl).into_owned();
            if let Some((k, v)) = s.split_once(':') {
                headers.push((k.trim().to_string(), v.trim().to_string()));
            }
            if headers.len() > 128 {
                return Err("响应头数量过多".into());
            }
        }
        if status == 100 {
            continue;
        }
        let header_val = |name: &str| -> Option<&str> {
            headers
                .iter()
                .find(|(k, _)| k.eq_ignore_ascii_case(name))
                .map(|(_, v)| v.as_str())
        };
        let frame = if matches!(status, 204 | 304) {
            BodyFrame::Length { left: 0 }
        } else if header_val("transfer-encoding")
            .map(|v| v.to_ascii_lowercase().contains("chunked"))
            .unwrap_or(false)
        {
            BodyFrame::Chunked { left: 0, crlf: false, done: false }
        } else if let Some(cl) = header_val("content-length") {
            BodyFrame::Length {
                left: cl.parse::<usize>().map_err(|_| "Content-Length 非法".to_string())?,
            }
        } else {
            BodyFrame::UntilEof
        };
        return Ok((status, headers, FramedBody { reader, frame }));
    }
}

pub(super) fn plain_post(
    url: &str,
    headers: &[(&str, String)],
    body: &[u8],
    timeout_ms: u64,
) -> Result<Resp, String> {
    let (status, headers, mut body_reader) = plain_open(url, headers, body, timeout_ms)?;
    let mut out = Vec::new();
    let mut buf = [0u8; 8192];
    loop {
        if cancelled() {
            return Err("已取消".into());
        }
        match body_reader.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                let room = super::MAX_BODY_BYTES.saturating_sub(out.len());
                out.extend_from_slice(&buf[..n.min(room)]);
                if out.len() >= super::MAX_BODY_BYTES {
                    break;
                }
            }
            Err(e) => {
                if cancelled() {
                    return Err("已取消".into());
                }
                // 与 ureq read_resp 一致：读 body 失败保留已读部分，优先保留状态码。
                if !out.is_empty() {
                    break;
                }
                return Err(io_err_text("读取响应体失败", &e));
            }
        }
    }
    Ok(Resp { status, body: out, headers })
}

pub(super) fn plain_post_stream(
    url: &str,
    headers: &[(&str, String)],
    body: &[u8],
    timeout_ms: u64,
    on_line: &mut dyn FnMut(&str) -> bool,
) -> Result<u16, String> {
    let (status, _headers, body_reader) = plain_open(url, headers, body, timeout_ms)?;
    let mut reader = BufReader::new(body_reader);
    let mut buf: Vec<u8> = Vec::new();
    let mut delivered = false;
    loop {
        if cancelled() {
            return Err("已取消".into());
        }
        buf.clear();
        match reader.read_until(b'\n', &mut buf) {
            Ok(0) => break,
            Ok(_) => {
                let owned = String::from_utf8_lossy(&buf).into_owned();
                let line = owned.trim_end_matches(['\r', '\n']);
                delivered = true;
                if !on_line(line) {
                    return Ok(status);
                }
            }
            Err(e) => {
                if cancelled() || e.kind() == io::ErrorKind::ConnectionAborted {
                    return Err("已取消".into());
                }
                return if delivered {
                    Ok(status)
                } else {
                    Err(io_err_text("读取响应流失败", &e))
                };
            }
        }
    }
    Ok(status)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use std::sync::atomic::AtomicBool;

    fn read_request_head_and_body(stream: &mut TcpStream) -> Vec<u8> {
        let mut all = Vec::new();
        let mut buf = [0u8; 1024];
        loop {
            let n = stream.read(&mut buf).unwrap();
            assert!(n > 0, "client closed before request headers");
            all.extend_from_slice(&buf[..n]);
            if all.windows(4).any(|w| w == b"\r\n\r\n") {
                break;
            }
        }
        let header_end = all.windows(4).position(|w| w == b"\r\n\r\n").unwrap() + 4;
        let head_text = String::from_utf8_lossy(&all[..header_end]).into_owned();
        let cl = head_text
            .lines()
            .filter_map(|l| l.split_once(':'))
            .find(|(k, _)| k.eq_ignore_ascii_case("content-length"))
            .and_then(|(_, v)| v.trim().parse::<usize>().ok())
            .unwrap_or(0);
        while all.len() < header_end + cl {
            let n = stream.read(&mut buf).unwrap();
            if n == 0 { break; }
            all.extend_from_slice(&buf[..n]);
        }
        all
    }

    #[test]
    fn stalled_tls_handshake_observes_turn_cancellation() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("https://{}/", listener.local_addr().unwrap());
        let (tx, rx) = std::sync::mpsc::channel();
        let server = std::thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            socket.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
            socket.read_exact(&mut [0; 1]).unwrap();
            tx.send(()).unwrap();
            let _ = io::copy(&mut socket, &mut io::sink());
        });
        let seen = std::cell::Cell::new(false);
        let guard = watch_stream(move || {
            seen.set(seen.get() || rx.try_recv().is_ok());
            seen.get()
        });
        let start = Instant::now();
        assert!(super::super::post_stream(&url, &[], b"{}", 5000, &mut |_| true).is_err());
        assert!(cancelled());
        assert!(start.elapsed() < Duration::from_secs(2));
        drop(guard);
        assert!(!watching());
        server.join().unwrap();
    }

    #[test]
    fn read_preserves_timeout_and_nested_guard() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let client = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        let (mut peer, _) = listener.accept().unwrap();
        let timeout = Some(Duration::from_millis(300));
        client.set_read_timeout(timeout).unwrap();
        let mut stream = Polling(Box::new(client), None);
        let _outer = watch_stream(|| true);
        {
            let _inner = watch_stream(|| false);
            assert_eq!(stream.read(&mut [0]).unwrap_err().kind(), io::ErrorKind::TimedOut);
            peer.write_all(&[7]).unwrap();
            let mut byte = [0];
            stream.read_exact(&mut byte).unwrap();
            assert_eq!(byte, [7]);
        }
        assert_eq!(stream.read(&mut [0]).unwrap_err().kind(), io::ErrorKind::ConnectionAborted);
        assert_eq!(stream.socket().unwrap().read_timeout().unwrap(), timeout);
    }

    #[test]
    fn plain_http_stalled_body_cancels_within_slice() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}/chat", listener.local_addr().unwrap());
        let server = std::thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            let req = read_request_head_and_body(&mut socket);
            assert!(String::from_utf8_lossy(&req).contains("POST /chat HTTP/1.1"));
            socket
                .write_all(b"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n")
                .unwrap();
            socket.write_all(b"a\r\ndata: ok\n\n\r\n").unwrap();
            std::thread::sleep(Duration::from_millis(1500));
        });
        let started_cancel = Arc::new(AtomicBool::new(false));
        let flag = Arc::clone(&started_cancel);
        let _guard = watch_stream(move || flag.load(Ordering::SeqCst));
        let timer_flag = Arc::clone(&started_cancel);
        std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(150));
            timer_flag.store(true, Ordering::SeqCst);
        });
        let t0 = Instant::now();
        let first_seen = Arc::new(AtomicBool::new(false));
        let fs = Arc::clone(&first_seen);
        let seen_lines = std::sync::Mutex::new(Vec::new());
        let sl = &seen_lines;
        let r = super::super::post_stream(&url, &[], b"{\"a\":1}", 8000, &mut |line| {
            sl.lock().unwrap().push(line.to_string());
            if !line.is_empty() {
                fs.store(true, Ordering::SeqCst);
            }
            true
        });
        let elapsed = t0.elapsed();
        assert!(r.is_err(), "r={:?} lines={:?} elapsed={:?}", r, seen_lines.lock().unwrap(), elapsed);
        assert_eq!(r.unwrap_err(), "已取消");
        assert!(first_seen.load(Ordering::SeqCst));
        assert!(elapsed >= Duration::from_millis(120), "elapsed={elapsed:?}");
        assert!(elapsed < Duration::from_millis(600), "elapsed={elapsed:?}");
        server.join().unwrap();
    }

    #[test]
    fn plain_http_exact_chunked_and_deadline_timeout() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}/sse", listener.local_addr().unwrap());
        let server = std::thread::spawn(move || {
            let (mut s, _) = listener.accept().unwrap();
            let _ = read_request_head_and_body(&mut s);
            let body = b"data: hello\r\n\r\nworld 1234567890";
            let p1 = String::from_utf8_lossy(&body[..6]).into_owned();
            let p2 = String::from_utf8_lossy(&body[6..]).into_owned();
            let chunked = format!(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n{:x}\r\n{}\r\n{:x}\r\n{}\r\n0\r\n\r\n",
                6, p1, body.len() - 6, p2
            );
            s.write_all(chunked.as_bytes()).unwrap();
            drop(s);

            let (mut s2, _) = listener.accept().unwrap();
            let _ = read_request_head_and_body(&mut s2);
            std::thread::sleep(Duration::from_millis(800));
        });
        let _g = watch_stream(|| false);
        let r = plain_post(&url, &[], b"{}", 3000).unwrap();
        assert_eq!(r.status, 200);
        assert_eq!(r.body, b"data: hello\r\n\r\nworld 1234567890");

        let t0 = Instant::now();
        let r2 = plain_post(&url, &[], b"{}", 250);
        assert!(r2.is_err());
        assert!(r2.unwrap_err().contains("超时"), "expected timeout");
        assert!(t0.elapsed() < Duration::from_millis(700), "elapsed={:?}", t0.elapsed());
        server.join().unwrap();
    }

    #[test]
    fn dns_cancellation_checks_before_lookup() {
        let _g = watch_stream(|| true);
        let r = resolve_cancellable("nonexistent.invalid:80", Instant::now() + Duration::from_secs(2));
        assert_eq!(r.unwrap_err().kind(), io::ErrorKind::ConnectionAborted);
    }
}
