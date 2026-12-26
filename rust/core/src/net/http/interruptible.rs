//! 同步 ureq 在调用线程上执行握手和读流。只在当前 LLM 调用期间轮询取消。
use std::cell::RefCell;
use std::io::{self, Read, Write};
use std::net::TcpStream;
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant};
use ureq::{rustls, ReadWrite, TlsConnector};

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
        config.connect(host, Box::new(Polling(io)))
    }
}

#[derive(Debug)]
struct Polling(Box<dyn ReadWrite>);

impl ReadWrite for Polling {
    fn socket(&self) -> Option<&TcpStream> {
        self.0.socket()
    }
}

impl Write for Polling {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.0.write(buf)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.0.flush()
    }
}

impl Read for Polling {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let Some(socket) = self.socket() else { return self.0.read(buf) };
        let original = socket.read_timeout()?;
        let slice = Duration::from_millis(100);
        let started = Instant::now();
        let result = loop {
            if cancelled() {
                break Err(io::Error::new(io::ErrorKind::ConnectionAborted, "已取消"));
            }
            let remaining = original.map(|t| t.saturating_sub(started.elapsed())).unwrap_or(slice);
            if remaining.is_zero() {
                break Err(io::ErrorKind::TimedOut.into());
            }
            if let Err(e) = self.socket().unwrap().set_read_timeout(Some(remaining.min(slice))) {
                break Err(e);
            }
            match self.0.read(buf) {
                Err(e) if matches!(e.kind(), io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock) => continue,
                other => break other,
            }
        };
        self.socket().unwrap().set_read_timeout(original)?;
        result
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;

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
        let mut stream = Polling(Box::new(client));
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
}
