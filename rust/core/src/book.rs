//! 家庭绘本馆（ListenBook `/api/open/*`）客户端。
//!
//! 直接对接本地或反代部署的 ListenBook 后端：
//! - `GET /api/open/books?limit=&q=`：列出或搜索绘本专辑
//! - `GET /api/open/books/:id`：获取整本专辑全部章节目录（用于自动连播下一集）
//! - `GET /api/open/play?...`：按书名/章节/序号/随机/续播解析目标章节
//! - `GET /api/open/chapters/:id/stream`：MP3/音频流直链（支持 Range 与可选 `?token=`）

use serde::{Deserialize, Serialize};
use serde_json::Value;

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

    let stream_url = cfg.build_stream_url(chapter_id);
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
                                url: cfg.build_stream_url(cid),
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
}
