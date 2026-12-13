//! 音乐源（兼容洛雪音乐生态的 HTTP 服务）。
//!
//! 洛雪音乐本体是 Electron 客户端，音源以「自定义源脚本」形式存在；社区里把它包成 HTTP 的
//! 服务有好几种（lx-music-api-server / lx-music-request 之类），返回结构大同小异。
//! 这里**不绑定某一家**：搜索与取流地址都可配置，解析时兼容多种字段名，
//! 用户填自己的服务地址即可（也可以在设置里直接填一个音频直链）。
//!
//! 解析逻辑全部是纯函数，离线可测。

use serde::{Deserialize, Serialize};

use crate::net::http;

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct MusicConfig {
    /// 服务根地址，例如 http://192.168.1.10:3000
    pub base: String,
    /// 搜索路径模板，`{keyword}` 会被替换（URL 编码后）
    pub search_path: String,
    /// 取流路径模板，`{id}` 会被替换
    pub url_path: String,
    /// 直链模式：非空时直接播这个地址，忽略搜索
    pub direct_url: String,
    pub timeout_ms: u64,
    pub limit: u32,
}

impl Default for MusicConfig {
    fn default() -> Self {
        MusicConfig {
            base: String::new(),
            search_path: "/search?keyword={keyword}&page=1&limit={limit}".into(),
            url_path: "/url?id={id}".into(),
            direct_url: String::new(),
            timeout_ms: 15_000,
            limit: 8,
        }
    }
}

#[derive(Clone, Debug, Serialize, Deserialize, Default)]
#[serde(default, rename_all = "camelCase")]
pub struct Track {
    pub id: String,
    pub name: String,
    pub artist: String,
    pub album: String,
    pub source: String,
    /// 直链（搜索阶段通常为空，取流后才填）
    pub url: String,
}

impl Track {
    pub fn display(&self) -> String {
        if self.artist.is_empty() {
            self.name.clone()
        } else {
            format!("{} - {}", self.name, self.artist)
        }
    }
}

/// 极简 URL 编码（只处理搜索关键词会用到的字符）。
pub fn url_encode(s: &str) -> String {
    let mut out = String::new();
    for b in s.as_bytes() {
        match *b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(*b as char)
            }
            b' ' => out.push_str("%20"),
            _ => out.push_str(&format!("%{:02X}", b)),
        }
    }
    out
}

/// 从对象里取第一个非空字段（字符串或数字，数字转字符串）。
fn pick(v: &serde_json::Value, keys: &[&str]) -> Option<String> {
    for k in keys {
        if let Some(s) = v.get(*k).and_then(|x| x.as_str()) {
            if !s.is_empty() {
                return Some(s.to_string());
            }
        }
        if let Some(n) = v.get(*k).and_then(|x| x.as_i64()) {
            return Some(n.to_string());
        }
    }
    None
}

/// 从各种返回结构里抠出歌曲数组。
pub fn parse_search(json: &str) -> Result<Vec<Track>, String> {
    let v: serde_json::Value = serde_json::from_str(json).map_err(|e| format!("返回不是 JSON：{}", e))?;
    let arr = v
        .get("data")
        .and_then(|d| {
            if d.is_array() {
                Some(d.clone())
            } else {
                d.get("list").or_else(|| d.get("songs")).cloned()
            }
        })
        .or_else(|| v.get("songs").cloned())
        .or_else(|| v.get("result").and_then(|r| r.get("songs")).cloned())
        .or_else(|| v.get("list").cloned());
    let arr = match arr {
        Some(serde_json::Value::Array(a)) => a,
        _ => return Err("返回里没有歌曲列表".into()),
    };
    let mut out = Vec::new();
    for item in arr {
        let name = match pick(&item, &["name", "songname", "title", "songName"]) {
            Some(n) => n,
            None => continue,
        };
        out.push(Track {
            id: pick(&item, &["id", "songmid", "songMid", "id_str", "hash"]).unwrap_or_default(),
            name,
            artist: pick(&item, &["singer", "artist", "artists", "author"]).unwrap_or_default(),
            album: pick(&item, &["album", "albumName", "album_name"]).unwrap_or_default(),
            source: pick(&item, &["source", "platform"]).unwrap_or_default(),
            url: pick(&item, &["url", "play_url", "playUrl"]).unwrap_or_default(),
        });
    }
    if out.is_empty() {
        Err("没有搜到歌曲".into())
    } else {
        Ok(out)
    }
}

/// 从取流返回里抠出播放地址。
pub fn parse_url(json: &str) -> Result<String, String> {
    let v: serde_json::Value = serde_json::from_str(json).map_err(|e| format!("返回不是 JSON：{}", e))?;
    let cand = v
        .get("data")
        .and_then(|d| {
            if d.is_string() {
                d.as_str().map(|s| s.to_string())
            } else {
                d.get("url")
                    .or_else(|| d.get("play_url"))
                    .and_then(|u| u.as_str())
                    .map(|s| s.to_string())
            }
        })
        .or_else(|| v.get("url").and_then(|u| u.as_str()).map(|s| s.to_string()));
    match cand {
        Some(u) if u.starts_with("http") => Ok(u),
        Some(_) => Err("返回的播放地址不是 http 链接".into()),
        None => Err("返回里没有播放地址".into()),
    }
}

impl MusicConfig {
    fn search_url(&self, keyword: &str) -> String {
        let path = self
            .search_path
            .replace("{keyword}", &url_encode(keyword))
            .replace("{limit}", &self.limit.to_string());
        join(&self.base, &path)
    }

    fn url_url(&self, id: &str) -> String {
        let path = self.url_path.replace("{id}", &url_encode(id));
        join(&self.base, &path)
    }

    pub fn ready(&self) -> bool {
        !self.direct_url.is_empty() || !self.base.is_empty()
    }
}

fn join(base: &str, path: &str) -> String {
    let b = base.trim_end_matches('/');
    if path.starts_with('/') {
        format!("{}{}", b, path)
    } else {
        format!("{}/{}", b, path)
    }
}

/// 搜索（同步，调用方应在工作线程）。
pub fn search(cfg: &MusicConfig, keyword: &str) -> Result<Vec<Track>, String> {
    if cfg.base.is_empty() {
        return Err("没有配置音乐源地址".into());
    }
    let url = cfg.search_url(keyword);
    let resp = http::get(&url, &[], cfg.timeout_ms)?;
    if resp.status != 200 {
        return Err(format!("音乐源返回 HTTP {}", resp.status));
    }
    parse_search(&resp.text())
}

/// 取播放地址。
pub fn resolve(cfg: &MusicConfig, track: &Track) -> Result<String, String> {
    if !cfg.direct_url.is_empty() {
        return Ok(cfg.direct_url.clone());
    }
    if !track.url.is_empty() {
        return Ok(track.url.clone());
    }
    if cfg.base.is_empty() {
        return Err("没有配置音乐源地址".into());
    }
    if track.id.is_empty() {
        return Err("这首歌没有 id，无法取流".into());
    }
    let resp = http::get(&cfg.url_url(&track.id), &[], cfg.timeout_ms)?;
    if resp.status != 200 {
        return Err(format!("取流返回 HTTP {}", resp.status));
    }
    parse_url(&resp.text())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encodes_chinese() {
        assert_eq!(url_encode("周杰伦"), "%E5%91%A8%E6%9D%B0%E4%BC%A6");
        assert_eq!(url_encode("a b"), "a%20b");
    }

    #[test]
    fn parses_common_search_shapes() {
        let a = r#"{"data":[{"songmid":"001","name":"晴天","singer":"周杰伦","albumName":"叶惠美"}]}"#;
        let t = parse_search(a).unwrap();
        assert_eq!(t[0].id, "001");
        assert_eq!(t[0].display(), "晴天 - 周杰伦");

        let b = r#"{"data":{"list":[{"id":123,"name":"夜曲","artist":"周杰伦"}]}}"#;
        let t2 = parse_search(b).unwrap();
        assert_eq!(t2[0].id, "123");
        assert_eq!(t2[0].artist, "周杰伦");

        let c = r#"{"songs":[{"hash":"abc","title":"告白气球","author":"周杰伦"}]}"#;
        assert_eq!(parse_search(c).unwrap()[0].name, "告白气球");
    }

    #[test]
    fn rejects_empty_results() {
        assert!(parse_search(r#"{"data":[]}"#).is_err());
        assert!(parse_search("not json").is_err());
    }

    #[test]
    fn parses_url_shapes() {
        assert_eq!(parse_url(r#"{"data":"http://a/b.mp3"}"#).unwrap(), "http://a/b.mp3");
        assert_eq!(parse_url(r#"{"data":{"url":"https://x/y.mp3"}}"#).unwrap(), "https://x/y.mp3");
        assert_eq!(parse_url(r#"{"url":"http://z"}"#).unwrap(), "http://z");
        assert!(parse_url(r#"{"data":{}}"#).is_err());
    }

    #[test]
    fn builds_urls() {
        let mut cfg = MusicConfig::default();
        cfg.base = "http://192.168.1.9:3000/".into();
        assert_eq!(
            cfg.search_url("晴天"),
            "http://192.168.1.9:3000/search?keyword=%E6%99%B4%E5%A4%A9&page=1&limit=8"
        );
        assert_eq!(cfg.url_url("001"), "http://192.168.1.9:3000/url?id=001");
    }
}
