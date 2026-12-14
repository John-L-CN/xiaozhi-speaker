//! 极简阻塞式 WebSocket 客户端（wss 走 rustls，证书用内置 webpki 根）。
//!
//! 之所以要自己包一层：小智协议的连接需要「可中断的阻塞读」——用 socket 读超时
//! 把 read 变成「最多等 N 毫秒」，上层就能在等待间隙检查退出/打断标志，
//! 不用把整个会话写成 async。

use std::net::{TcpStream, ToSocketAddrs};
use std::time::Duration;

use tungstenite::client::IntoClientRequest;
use tungstenite::stream::{MaybeTlsStream, Mode};
use tungstenite::{Message, WebSocket};

const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);

#[derive(Debug)]
pub enum WsEvent {
    Text(String),
    Binary(Vec<u8>),
    Closed { code: Option<u16>, reason: String },
}

pub struct WsConn {
    ws: WebSocket<MaybeTlsStream<TcpStream>>,
    closed: bool,
}

impl WsConn {
    pub fn connect(
        url: &str,
        headers: &[(&str, String)],
        timeout_ms: u64,
    ) -> Result<WsConn, String> {
        let mut req = url
            .into_client_request()
            .map_err(|e| format!("连接地址无效：{}", e))?;
        {
            let h = req.headers_mut();
            for (k, v) in headers {
                let name = tungstenite::http::HeaderName::try_from(*k)
                    .map_err(|e| format!("请求头 {} 非法：{}", k, e))?;
                let val = tungstenite::http::HeaderValue::try_from(v.as_str())
                    .map_err(|e| format!("请求头 {} 的值非法：{}", k, e))?;
                h.insert(name, val);
            }
        }
        let mode = tungstenite::client::uri_mode(req.uri())
            .map_err(|e| format!("连接协议无效：{}", e))?;
        let raw_host = req
            .uri()
            .host()
            .ok_or_else(|| "连接地址缺少主机名".to_string())?;
        let host = if raw_host.starts_with('[') && raw_host.ends_with(']') {
            &raw_host[1..raw_host.len() - 1]
        } else {
            raw_host
        };
        let port = req.uri().port_u16().unwrap_or(match mode {
            Mode::Plain => 80,
            Mode::Tls => 443,
        });
        let addrs: Vec<_> = (host, port)
            .to_socket_addrs()
            .map_err(|e| format!("域名解析失败：{}", e))?
            .collect();
        if addrs.is_empty() {
            return Err("域名解析无可用地址".into());
        }
        let mut tcp = None;
        let mut last_err = String::new();
        for addr in addrs {
            match TcpStream::connect_timeout(&addr, CONNECT_TIMEOUT) {
                Ok(s) => {
                    tcp = Some(s);
                    break;
                }
                Err(e) => last_err = e.to_string(),
            }
        }
        let stream = tcp.ok_or_else(|| format!("WebSocket TCP 连接超时或失败：{}", last_err))?;
        let _ = stream.set_nodelay(true);
        let _ = stream.set_read_timeout(Some(CONNECT_TIMEOUT));
        let _ = stream.set_write_timeout(Some(CONNECT_TIMEOUT));

        let (ws, _resp) = tungstenite::client_tls_with_config(req, stream, None, None)
            .map_err(|e| format!("WebSocket 握手失败：{}", e))?;
        let mut c = WsConn { ws, closed: false };
        c.set_read_timeout(timeout_ms);
        Ok(c)
    }

    /// 设置底层 TCP 读超时：read 最多阻塞这么久，超时返回 Ok(None)。
    pub fn set_read_timeout(&mut self, ms: u64) {
        let d = Some(Duration::from_millis(ms.max(1)));
        match self.ws.get_ref() {
            MaybeTlsStream::Plain(s) => {
                let _ = s.set_read_timeout(d);
            }
            MaybeTlsStream::Rustls(s) => {
                let _ = s.get_ref().set_read_timeout(d);
            }
            _ => {}
        }
    }

    pub fn send_text(&mut self, s: &str) -> Result<(), String> {
        self.ws
            .send(Message::Text(s.to_string()))
            .map_err(|e| format!("发送失败：{}", e))
    }

    pub fn send_binary(&mut self, b: &[u8]) -> Result<(), String> {
        self.ws
            .send(Message::Binary(b.to_vec()))
            .map_err(|e| format!("发送音频失败：{}", e))
    }

    pub fn send_ping(&mut self) -> Result<(), String> {
        self.ws
            .send(Message::Ping(Vec::new()))
            .map_err(|e| format!("心跳发送失败：{}", e))
    }

    /// 读一帧。超时返回 Ok(None)，对端关闭返回 Ok(Some(Closed))。
    pub fn read(&mut self) -> Result<Option<WsEvent>, String> {
        if self.closed {
            return Ok(Some(WsEvent::Closed {
                code: None,
                reason: "已关闭".into(),
            }));
        }
        loop {
            match self.ws.read() {
                Ok(Message::Text(t)) => return Ok(Some(WsEvent::Text(t.to_string()))),
                Ok(Message::Binary(b)) => return Ok(Some(WsEvent::Binary(b))),
                Ok(Message::Ping(p)) => {
                    let _ = self.ws.send(Message::Pong(p));
                }
                Ok(Message::Pong(_)) | Ok(Message::Frame(_)) => {}
                Ok(Message::Close(frame)) => {
                    self.closed = true;
                    let code = frame.as_ref().map(|f| u16::from(f.code));
                    let why = frame.map(|f| f.reason.to_string()).unwrap_or_default();
                    return Ok(Some(WsEvent::Closed {
                        code,
                        reason: if why.is_empty() {
                            "对端关闭".into()
                        } else {
                            why
                        },
                    }));
                }
                Err(tungstenite::Error::Io(e))
                    if e.kind() == std::io::ErrorKind::WouldBlock
                        || e.kind() == std::io::ErrorKind::TimedOut =>
                {
                    return Ok(None)
                }
                Err(tungstenite::Error::ConnectionClosed)
                | Err(tungstenite::Error::AlreadyClosed) => {
                    self.closed = true;
                    return Ok(Some(WsEvent::Closed {
                        code: None,
                        reason: "连接已断开".into(),
                    }));
                }
                Err(e) => {
                    self.closed = true;
                    return Err(format!("WebSocket 读取失败：{}", e));
                }
            }
        }
    }

    pub fn close(&mut self) {
        if !self.closed {
            let _ = self.ws.close(None);
            self.closed = true;
        }
    }

    pub fn is_closed(&self) -> bool {
        self.closed
    }
}
