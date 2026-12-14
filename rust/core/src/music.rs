//! 音乐源（兼容洛雪音乐生态：聚合 HTTP API、洛雪自定义源及内置平台搜索）。
//!
//! 支持三种工作模式：
//! - `lx_api`：聚合 HTTP 服务（如 `lx-music-api-server`），同时提供搜索与取流接口；
//! - `lx_source`：洛雪自定义源服务端（标准 `/url/{source}/{id}/{quality}` + `X-Request-Key`），
//!   搭配内置酷我 / 酷狗 / 网易云搜索，自动降级跨平台选曲；
//! - `direct`：直链模式（测试或自建静态电台流）。

use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::net::http;

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct MusicConfig {
    /// 工作模式：`lx_api` / `lx_source` / `direct`
    pub mode: String,
    /// 默认平台：`kw`（酷我）/ `wy`（网易云）/ `tx`（QQ）/ `kg`（酷狗）/ `mg`（咪咕）
    pub source: String,
    /// 期望音质：`128k` / `320k` / `flac` / `flac24bit`
    pub quality: String,
    /// 导入音源显示名（例如 "ikun 音源"）
    pub source_name: String,
    /// 洛雪自定义源 `X-Request-Key` 鉴权密钥
    pub api_key: String,
    /// 服务根地址，例如 `http://192.168.1.10:3000`
    pub base: String,
    /// 搜索路径模板（支持 `{keyword}` / `{source}` / `{limit}`）
    pub search_path: String,
    /// 取流路径模板（支持 `{id}` / `{source}` / `{quality}`）
    pub url_path: String,
    /// 直链地址（`mode="direct"` 或未填 `base` 时生效）
    pub direct_url: String,
    pub timeout_ms: u64,
    pub limit: u32,
}

impl Default for MusicConfig {
    fn default() -> Self {
        MusicConfig {
            mode: "lx_api".into(),
            source: "kw".into(),
            quality: "320k".into(),
            source_name: String::new(),
            api_key: String::new(),
            base: String::new(),
            search_path: "/search?keyword={keyword}&source={source}&page=1&limit={limit}".into(),
            url_path: "/url?id={id}&source={source}&quality={quality}".into(),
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

/// 极简 URL 编码（对搜索关键词、id 做 UTF-8 百分号编码）。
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

fn clean_text(s: &str) -> String {
    s.replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&apos;", "'")
        .replace("&quot;", "\"")
        .trim()
        .to_string()
}

/// 从对象里取第一个非空字段（字符串或数字，数字转字符串）。
fn pick(v: &Value, keys: &[&str]) -> Option<String> {
    for k in keys {
        if let Some(s) = v.get(*k).and_then(|x| x.as_str()) {
            let trimmed = clean_text(s);
            if !trimmed.is_empty() {
                return Some(trimmed);
            }
        }
        if let Some(n) = v.get(*k).and_then(|x| x.as_i64()) {
            return Some(n.to_string());
        }
    }
    None
}

fn pick_artist(item: &Value) -> String {
    if let Some(s) = pick(item, &["artist", "singer", "singername", "author", "ARTIST"]) {
        return s;
    }
    for key in ["artists", "ar", "authors"] {
        if let Some(arr) = item.get(key).and_then(|x| x.as_array()) {
            let names: Vec<String> = arr
                .iter()
                .filter_map(|a| pick(a, &["name", "author_name", "singername"]))
                .collect();
            if !names.is_empty() {
                return names.join(" / ");
            }
        }
    }
    String::new()
}

fn pick_album(item: &Value) -> String {
    if let Some(s) = pick(item, &["album", "albumName", "album_name", "ALBUM"]) {
        return s;
    }
    for key in ["album", "al"] {
        if let Some(obj) = item.get(key).and_then(|x| x.as_object()) {
            let v = Value::Object(obj.clone());
            if let Some(name) = pick(&v, &["name", "title"]) {
                return name;
            }
        }
    }
    String::new()
}

fn extract_songs_array(v: &Value) -> Option<&Vec<Value>> {
    if let Some(d) = v.get("data") {
        if let Some(a) = d.as_array() {
            return Some(a);
        }
        for key in ["list", "songs", "info"] {
            if let Some(a) = d.get(key).and_then(|x| x.as_array()) {
                return Some(a);
            }
        }
    }
    v.get("abslist")
        .and_then(|x| x.as_array())
        .or_else(|| v.get("songs").and_then(|x| x.as_array()))
        .or_else(|| {
            v.get("result")
                .and_then(|r| r.get("songs"))
                .and_then(|x| x.as_array())
        })
        .or_else(|| v.get("list").and_then(|x| x.as_array()))
}

fn normalize_id(raw: String) -> String {
    raw.strip_prefix("MUSIC_").unwrap_or(&raw).to_string()
}

/// 从各种返回结构里抠出歌曲数组（向后兼容旧签名，默认平台为空）。
pub fn parse_search(json: &str) -> Result<Vec<Track>, String> {
    parse_search_with_source(json, "")
}

/// 从各种返回结构里抠出歌曲数组，并给缺省平台条目填上 `default_source`。
pub fn parse_search_with_source(json: &str, default_source: &str) -> Result<Vec<Track>, String> {
    let v: Value = serde_json::from_str(json).map_err(|e| format!("返回不是 JSON：{}", e))?;
    let arr = extract_songs_array(&v).ok_or_else(|| "返回里没有歌曲列表".to_string())?;
    let mut out = Vec::new();
    for item in arr {
        let Some(name) = pick(
            item,
            &["name", "songname", "title", "songName", "SONGNAME", "songname_original"],
        ) else {
            continue;
        };
        let id = pick(
            item,
            &["songmid", "DC_TARGETID", "hash", "id", "rid", "mid", "MUSICRID"],
        )
        .map(normalize_id)
        .unwrap_or_default();
        let source = pick(item, &["source", "platform"]).unwrap_or_else(|| default_source.into());
        out.push(Track {
            id,
            name,
            artist: pick_artist(item),
            album: pick_album(item),
            source,
            url: pick(item, &["url", "play_url", "playUrl"]).unwrap_or_default(),
        });
    }
    if out.is_empty() {
        Err("没有搜到歌曲".into())
    } else {
        Ok(out)
    }
}

/// 从取流返回里抠出播放地址，并尽可能透传服务端错误文案。
pub fn parse_url(json: &str) -> Result<String, String> {
    let v: Value = serde_json::from_str(json).map_err(|e| format!("返回不是 JSON：{}", e))?;
    let cand = v
        .get("data")
        .and_then(|d| {
            if let Some(s) = d.as_str() {
                Some(s.to_string())
            } else {
                d.get("url")
                    .or_else(|| d.get("play_url"))
                    .or_else(|| d.get("playUrl"))
                    .and_then(|u| u.as_str())
                    .map(|s| s.to_string())
            }
        })
        .or_else(|| {
            v.get("url")
                .or_else(|| v.get("play_url"))
                .and_then(|u| u.as_str())
                .map(|s| s.to_string())
        });
    match cand {
        Some(u) if u.starts_with("http://") || u.starts_with("https://") => Ok(u),
        Some(u) if !u.is_empty() => Err("返回的播放地址不是 http 链接".into()),
        _ => {
            let server_msg = pick(&v, &["msg", "message", "error"]);
            match server_msg {
                Some(m) => Err(format!("取流失败：{}", m)),
                None => Err("返回里没有播放地址".into()),
            }
        }
    }
}

impl MusicConfig {
    fn mode_norm(&self) -> &str {
        match self.mode.trim() {
            "lx_source" => "lx_source",
            "direct" => "direct",
            _ => "lx_api",
        }
    }

    fn source_norm(&self) -> &str {
        let s = self.source.trim();
        if s.is_empty() {
            "kw"
        } else {
            s
        }
    }

    fn quality_norm(&self) -> &str {
        let q = self.quality.trim();
        if q.is_empty() {
            "320k"
        } else {
            q
        }
    }

    fn search_url(&self, keyword: &str) -> String {
        let limit = self.limit.max(1).to_string();
        let path = self
            .search_path
            .replace("{keyword}", &url_encode(keyword))
            .replace("{source}", &url_encode(self.source_norm()))
            .replace("{limit}", &limit);
        join(&self.base, &path)
    }

    fn url_url(&self, id: &str, track_source: &str) -> String {
        let src = if track_source.is_empty() {
            self.source_norm()
        } else {
            track_source
        };
        let quality = self.quality_norm();
        // 自定义源模式下，如果路径还是默认的 query 模板，则自动采用标准 REST 路径 `/url/{source}/{id}/{quality}`
        let use_rest = self.mode_norm() == "lx_source"
            && !self.url_path.contains("/{source}")
            && (self.url_path.trim().is_empty() || self.url_path.trim().starts_with("/url?"));
        let path = if use_rest {
            format!(
                "/url/{}/{}/{}",
                url_encode(src),
                url_encode(id),
                url_encode(quality)
            )
        } else {
            self.url_path
                .replace("{id}", &url_encode(id))
                .replace("{source}", &url_encode(src))
                .replace("{quality}", &url_encode(quality))
        };
        join(&self.base, &path)
    }

    pub fn ready(&self) -> bool {
        if self.mode_norm() == "direct" {
            return !self.direct_url.trim().is_empty();
        }
        !self.direct_url.trim().is_empty() || !self.base.trim().is_empty()
    }

    fn headers(&self) -> Vec<(&'static str, String)> {
        let key = self.api_key.trim();
        if key.is_empty() {
            Vec::new()
        } else {
            vec![("X-Request-Key", key.to_string())]
        }
    }
}

fn join(base: &str, path: &str) -> String {
    let b = base.trim().trim_end_matches('/');
    if path.starts_with('/') {
        format!("{}{}", b, path)
    } else {
        format!("{}/{}", b, path)
    }
}

fn builtin_search_url(source: &str, keyword: &str, limit: u32) -> Option<(&'static str, String)> {
    let q = url_encode(keyword);
    let n = limit.clamp(1, 20);
    match source {
        "kw" => Some((
            "kw",
            format!(
                "http://search.kuwo.cn/r.s?client=kt&all={}&pn=0&rn={}&uid=794762570&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1&newver=1&ft=music&cluster=0&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1",
                q, n
            ),
        )),
        "kg" => Some((
            "kg",
            format!(
                "http://mobilecdn.kugou.com/api/v3/search/song?format=json&keyword={}&page=1&pagesize={}&showtype=1",
                q, n
            ),
        )),
        "wy" => Some((
            "wy",
            format!(
                "https://music.163.com/api/search/get/web?type=1&s={}&limit={}&offset=0",
                q, n
            ),
        )),
        _ => None,
    }
}

fn search_builtin(cfg: &MusicConfig, keyword: &str) -> Result<Vec<Track>, String> {
    let preferred = cfg.source_norm();
    let mut order: Vec<&str> = Vec::with_capacity(3);
    if matches!(preferred, "kw" | "kg" | "wy") {
        order.push(preferred);
    }
    for fallback in ["kw", "kg", "wy"] {
        if !order.contains(&fallback) {
            order.push(fallback);
        }
    }

    let mut last_err = "内置搜索无结果".to_string();
    for src in order {
        let Some((src_id, url)) = builtin_search_url(src, keyword, cfg.limit) else {
            continue;
        };
        let extra = if src_id == "wy" {
            vec![("Referer", "https://music.163.com/".to_string())]
        } else {
            Vec::new()
        };
        match http::get(&url, &extra, cfg.timeout_ms) {
            Ok(resp) if resp.status == 200 => match parse_search_with_source(&resp.text(), src_id) {
                Ok(tracks) => return Ok(tracks),
                Err(e) => last_err = format!("{} 搜索未命中：{}", src_id, e),
            },
            Ok(resp) => last_err = format!("{} 搜索返回 HTTP {}", src_id, resp.status),
            Err(e) => last_err = format!("{} 搜索失败：{}", src_id, e),
        }
    }
    Err(last_err)
}

/// 搜索（同步，调用方应在工作线程）。
pub fn search(cfg: &MusicConfig, keyword: &str) -> Result<Vec<Track>, String> {
    let kw = keyword.trim();
    if kw.is_empty() {
        return Err("搜索关键词为空".into());
    }
    if cfg.mode_norm() == "direct" {
        if cfg.direct_url.trim().is_empty() {
            return Err("直链模式下请填写音频直链".into());
        }
        return Ok(vec![Track {
            id: "direct".into(),
            name: kw.to_string(),
            source: "direct".into(),
            url: cfg.direct_url.trim().to_string(),
            ..Track::default()
        }]);
    }
    if cfg.mode_norm() == "lx_source" {
        return search_builtin(cfg, kw);
    }
    if cfg.base.trim().is_empty() {
        return Err("没有配置音乐源地址".into());
    }
    let url = cfg.search_url(kw);
    let headers = cfg.headers();
    let resp = http::get(&url, &headers, cfg.timeout_ms)?;
    if resp.status != 200 {
        return Err(format!("音乐源返回 HTTP {}", resp.status));
    }
    parse_search_with_source(&resp.text(), cfg.source_norm())
}

/// 取播放地址。
pub fn resolve(cfg: &MusicConfig, track: &Track) -> Result<String, String> {
    if cfg.mode_norm() == "direct" || (cfg.base.trim().is_empty() && !cfg.direct_url.trim().is_empty()) {
        let u = cfg.direct_url.trim();
        return if u.is_empty() {
            Err("直链模式下请填写音频直链".into())
        } else {
            Ok(u.to_string())
        };
    }
    if !track.url.is_empty() {
        return Ok(track.url.clone());
    }
    if cfg.base.trim().is_empty() {
        return Err("没有配置音乐源地址".into());
    }
    if track.id.is_empty() {
        return Err("这首歌没有 id，无法取流".into());
    }
    let headers = cfg.headers();
    let resp = http::get(&cfg.url_url(&track.id, &track.source), &headers, cfg.timeout_ms)?;
    if resp.status != 200 {
        return Err(format!("取流返回 HTTP {}", resp.status));
    }
    parse_url(&resp.text())
}

/// 搜索并自动尝试解析前 5 首可用歌曲，跳过 VIP / 无版权 / 空链接曲目。
pub fn search_and_resolve(
    cfg: &MusicConfig,
    keyword: &str,
) -> Result<(Track, String, Vec<Track>), String> {
    let tracks = search(cfg, keyword)?;
    let mut last_err = "没有可播放的歌曲链接".to_string();
    for track in tracks.iter().take(5) {
        match resolve(cfg, track) {
            Ok(url) => {
                let mut resolved = track.clone();
                resolved.url = url.clone();
                return Ok((resolved, url, tracks));
            }
            Err(e) => last_err = e,
        }
    }
    Err(last_err)
}

fn normalize_source_code(raw: &str) -> Option<&'static str> {
    match raw.trim().to_ascii_lowercase().as_str() {
        "kw" | "kuwo" | "酷我" => Some("kw"),
        "wy" | "wyy" | "netease" | "163" | "网易云" => Some("wy"),
        "tx" | "qq" | "tencent" => Some("tx"),
        "kg" | "kugou" | "酷狗" => Some("kg"),
        "mg" | "migu" | "咪咕" => Some("mg"),
        _ => None,
    }
}

fn normalize_quality_code(raw: &str) -> Option<&'static str> {
    match raw.trim().to_ascii_lowercase().as_str() {
        "128" | "128k" => Some("128k"),
        "320" | "320k" => Some("320k"),
        "flac" | "flac24bit" | "lossless" => Some("flac"),
        _ => None,
    }
}

fn is_direct_audio_url(u: &str) -> bool {
    let path = u.split('?').next().unwrap_or(u).to_ascii_lowercase();
    [".mp3", ".flac", ".m4a", ".wav", ".aac", ".ogg"]
        .iter()
        .any(|ext| path.ends_with(ext))
}

fn split_endpoint_url(raw_url: &str) -> (String, Option<String>, Option<String>) {
    let u = raw_url.trim().trim_end_matches('/');
    if let Some(pos) = u.find("/url/{") {
        let base = u[..pos].trim_end_matches('/').to_string();
        return (base, None, Some(u[pos..].to_string()));
    }
    if let Some(pos) = u.find("/url?") {
        let base = u[..pos].trim_end_matches('/').to_string();
        return (base, None, Some(u[pos..].to_string()));
    }
    if let Some(pos) = u.find("/search?") {
        let base = u[..pos].trim_end_matches('/').to_string();
        return (base, Some(u[pos..].to_string()), None);
    }
    (u.to_string(), None, None)
}

fn pick_import_obj(v: &Value) -> Option<&Value> {
    let endpoint_keys = ["base", "baseUrl", "base_url", "api", "apiUrl", "api_url", "server", "host", "endpoint", "url", "directUrl", "direct_url"];
    if let Some(arr) = v.as_array() {
        return arr.iter().find(|item| {
            item.is_object() && pick(item, &endpoint_keys).is_some()
        }).or_else(|| arr.iter().find(|item| item.is_object()));
    }
    if v.is_object() {
        for wrap in ["music", "config", "data"] {
            if let Some(sub) = v.get(wrap) {
                if sub.is_object() && pick(sub, &endpoint_keys).is_some() {
                    return Some(sub);
                }
            }
        }
        return Some(v);
    }
    None
}

fn pick_quoted_http(text: &str) -> Option<String> {
    for quote in ['"', '\'', '`'] {
        let mut rest = text;
        while let Some(start) = rest.find(quote) {
            let after = &rest[start + 1..];
            if let Some(end) = after.find(quote) {
                let cand = after[..end].trim();
                if (cand.starts_with("http://") || cand.starts_with("https://"))
                    && !cand.contains("github.com")
                    && !cand.contains("lxmusic")
                {
                    return Some(cand.to_string());
                }
                rest = &after[end + 1..];
            } else {
                break;
            }
        }
    }
    None
}

/// 从导入的 JSON 文件（或自定义源脚本文本）解析出 {@link MusicConfig}。
pub fn parse_import_config(raw: &str, current: &MusicConfig) -> Result<MusicConfig, String> {
    let trimmed = raw.trim().trim_start_matches('\u{feff}').trim();
    if trimmed.is_empty() {
        return Err("导入的文件内容为空".into());
    }
    let mut cfg = current.clone();
    match serde_json::from_str::<Value>(trimmed) {
        Ok(root) => {
            let obj = pick_import_obj(&root)
                .ok_or_else(|| "JSON 中未找到音乐源对象".to_string())?;
            if let Some(name) = pick(obj, &["sourceName", "name", "title", "author", "description"])
                .or_else(|| pick(&root, &["sourceName", "name", "title"]))
            {
                cfg.source_name = name;
            }
            if let Some(key) = pick(
                obj,
                &[
                    "apiKey",
                    "api_key",
                    "key",
                    "requestKey",
                    "request_key",
                    "X-Request-Key",
                    "x-request-key",
                    "secretKey",
                    "token",
                    "authKey",
                ],
            )
            .or_else(|| {
                obj.get("headers")
                    .and_then(|h| pick(h, &["X-Request-Key", "x-request-key", "Authorization"]))
            }) {
                cfg.api_key = key;
            }

            let explicit_mode = pick(obj, &["mode", "type"]);
            let explicit_search = pick(obj, &["searchPath", "search_path", "searchUrl", "search_url"]);
            let explicit_url = pick(obj, &["urlPath", "url_path", "playPath", "play_path"]);
            let explicit_direct = pick(obj, &["directUrl", "direct_url", "streamUrl"]);
            let endpoint = pick(
                obj,
                &[
                    "base",
                    "baseUrl",
                    "base_url",
                    "api",
                    "apiUrl",
                    "api_url",
                    "server",
                    "host",
                    "endpoint",
                    "url",
                ],
            );

            if let Some(d) = &explicit_direct {
                cfg.direct_url = d.clone();
            }
            if let Some(ep) = &endpoint {
                if !ep.starts_with("http://") && !ep.starts_with("https://") {
                    return Err("音乐源地址必须以 http:// 或 https:// 开头".into());
                }
                if explicit_mode.as_deref() == Some("direct")
                    || (explicit_direct.is_none() && is_direct_audio_url(ep))
                {
                    cfg.direct_url = ep.clone();
                    cfg.mode = "direct".into();
                } else {
                    let (base, sp, up) = split_endpoint_url(ep);
                    cfg.base = base;
                    if let Some(s) = sp {
                        cfg.search_path = s;
                    }
                    if let Some(u) = up {
                        cfg.url_path = u;
                    }
                }
            }
            if let Some(sp) = explicit_search {
                cfg.search_path = sp;
            }
            if let Some(up) = explicit_url {
                cfg.url_path = up;
            }
            if let Some(src) = pick(obj, &["source", "platform", "defaultSource"])
                .and_then(|s| normalize_source_code(&s).map(|x| x.to_string()))
            {
                cfg.source = src;
            } else if let Some(srcs) = obj.get("sources") {
                if let Some(map) = srcs.as_object() {
                    if let Some(k) = ["kw", "wy", "tx", "kg", "mg"].iter().find(|k| map.contains_key(**k)) {
                        cfg.source = (*k).to_string();
                    }
                } else if let Some(arr) = srcs.as_array() {
                    if let Some(found) = arr
                        .iter()
                        .filter_map(|x| x.as_str())
                        .find_map(normalize_source_code)
                    {
                        cfg.source = found.to_string();
                    }
                }
            }
            if let Some(q) = pick(obj, &["quality", "br", "bitrate"])
                .and_then(|x| normalize_quality_code(&x).map(|s| s.to_string()))
            {
                cfg.quality = q;
            }
            if let Some(ms) = obj.get("timeoutMs").and_then(|x| x.as_u64()) {
                cfg.timeout_ms = ms.clamp(1_000, 120_000);
            }

            if let Some(m) = explicit_mode {
                cfg.mode = match m.trim().to_ascii_lowercase().as_str() {
                    "direct" => "direct".into(),
                    "lx_api" | "api" => "lx_api".into(),
                    _ => "lx_source".into(),
                };
            } else if !cfg.direct_url.trim().is_empty() && cfg.base.trim().is_empty() {
                cfg.mode = "direct".into();
            } else if obj.get("searchPath").is_some()
                || obj.get("search_path").is_some()
                || obj.get("searchUrl").is_some()
            {
                cfg.mode = "lx_api".into();
            } else if !cfg.base.trim().is_empty() {
                // 没有自带搜索接口的 JSON 默认走 lx_source（搭配内置搜歌即导即用）
                cfg.mode = "lx_source".into();
            }

            if !cfg.ready() {
                return Err("JSON 中未包含有效接口地址（如 apiUrl / base / url）".into());
            }
            Ok(cfg)
        }
        Err(_) => {
            // 兼容常见文本/自定义源配置里直接含 API URL 与 key
            if let Some(url) = pick_quoted_http(trimmed) {
                let (base, sp, up) = split_endpoint_url(&url);
                cfg.base = base;
                if let Some(s) = sp {
                    cfg.search_path = s;
                }
                if let Some(u) = up {
                    cfg.url_path = u;
                }
                cfg.mode = if is_direct_audio_url(&url) {
                    cfg.direct_url = url;
                    "direct".into()
                } else {
                    "lx_source".into()
                };
                if cfg.source_name.is_empty() {
                    cfg.source_name = "导入脚本音源".into();
                }
                return Ok(cfg);
            }
            Err("文件不是有效的 JSON 音源配置".into())
        }
    }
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
    fn parses_common_and_builtin_search_shapes() {
        let a = r#"{"data":[{"songmid":"001","name":"晴天","singer":"周杰伦","albumName":"叶惠美"}]}"#;
        let t = parse_search_with_source(a, "tx").unwrap();
        assert_eq!(t[0].id, "001");
        assert_eq!(t[0].source, "tx");
        assert_eq!(t[0].display(), "晴天 - 周杰伦");

        let b = r#"{"data":{"list":[{"id":123,"name":"夜曲","artist":"周杰伦"}]}}"#;
        let t2 = parse_search(b).unwrap();
        assert_eq!(t2[0].id, "123");
        assert_eq!(t2[0].artist, "周杰伦");

        let kw = r#"{"abslist":[{"MUSICRID":"MUSIC_228908","SONGNAME":"晴天","ARTIST":"周杰伦&amp;好友","ALBUM":"叶惠美"}]}"#;
        let kw_t = parse_search_with_source(kw, "kw").unwrap();
        assert_eq!(kw_t[0].id, "228908");
        assert_eq!(kw_t[0].artist, "周杰伦&好友");

        let kg = r#"{"status":1,"data":{"info":[{"hash":"abc123","songname":"告白气球","singername":"周杰伦","album_name":"床边故事"}]}}"#;
        let kg_t = parse_search_with_source(kg, "kg").unwrap();
        assert_eq!(kg_t[0].id, "abc123");
        assert_eq!(kg_t[0].source, "kg");

        let wy = r#"{"result":{"songs":[{"id":186016,"name":"晴天","artists":[{"name":"周杰伦"}],"album":{"name":"叶惠美"}}]}}"#;
        let wy_t = parse_search_with_source(wy, "wy").unwrap();
        assert_eq!(wy_t[0].id, "186016");
        assert_eq!(wy_t[0].artist, "周杰伦");
        assert_eq!(wy_t[0].album, "叶惠美");
    }

    #[test]
    fn rejects_empty_results() {
        assert!(parse_search(r#"{"data":[]}"#).is_err());
        assert!(parse_search("not json").is_err());
    }

    #[test]
    fn parses_url_shapes_and_server_errors() {
        assert_eq!(parse_url(r#"{"data":"http://a/b.mp3"}"#).unwrap(), "http://a/b.mp3");
        assert_eq!(parse_url(r#"{"data":{"url":"https://x/y.mp3"}}"#).unwrap(), "https://x/y.mp3");
        assert_eq!(parse_url(r#"{"code":0,"url":"http://z/a.flac"}"#).unwrap(), "http://z/a.flac");
        let err = parse_url(r#"{"code":500,"msg":"无效的请求源"}"#).unwrap_err();
        assert!(err.contains("无效的请求源"));
    }

    #[test]
    fn builds_lx_api_and_lx_source_urls() {
        let mut cfg = MusicConfig::default();
        cfg.base = "http://192.168.1.9:3000/".into();
        cfg.source = "wy".into();
        cfg.quality = "flac".into();
        assert_eq!(
            cfg.search_url("晴天"),
            "http://192.168.1.9:3000/search?keyword=%E6%99%B4%E5%A4%A9&source=wy&page=1&limit=8"
        );
        assert_eq!(
            cfg.url_url("186016", ""),
            "http://192.168.1.9:3000/url?id=186016&source=wy&quality=flac"
        );

        cfg.mode = "lx_source".into();
        assert_eq!(
            cfg.url_url("228908", "kw"),
            "http://192.168.1.9:3000/url/kw/228908/flac"
        );
        cfg.url_path = "/custom/{source}/{id}?q={quality}".into();
        assert_eq!(
            cfg.url_url("228908", "kw"),
            "http://192.168.1.9:3000/custom/kw/228908?q=flac"
        );
    }

    #[test]
    fn direct_mode_resolves_without_network() {
        let mut cfg = MusicConfig::default();
        cfg.mode = "direct".into();
        cfg.direct_url = "https://example.com/stream.mp3".into();
        assert!(cfg.ready());
        let (tr, url, list) = search_and_resolve(&cfg, "晴天").unwrap();
        assert_eq!(url, "https://example.com/stream.mp3");
        assert_eq!(tr.name, "晴天");
        assert_eq!(list.len(), 1);
    }

    #[test]
    fn imports_various_json_and_lx_source_formats() {
        let cur = MusicConfig::default();

        // 1) 标准洛雪自定义源 JSON（无 searchPath -> 自动设为 lx_source）
        let j1 = r#"{
            "name": "测试洛雪源",
            "apiUrl": "https://lx.example.com/url/{source}/{id}/{quality}",
            "X-Request-Key": "secret-123",
            "sources": ["wy", "kw"],
            "quality": "flac"
        }"#;
        let c1 = parse_import_config(j1, &cur).unwrap();
        assert_eq!(c1.source_name, "测试洛雪源");
        assert_eq!(c1.base, "https://lx.example.com");
        assert_eq!(c1.url_path, "/url/{source}/{id}/{quality}");
        assert_eq!(c1.api_key, "secret-123");
        assert_eq!(c1.source, "wy");
        assert_eq!(c1.quality, "flac");
        assert_eq!(c1.mode, "lx_source");

        // 2) 聚合 API 包装格式 & JSON 数组
        let j2 = r#"[{"title":"聚合服务","base":"http://192.168.1.9:3000/","searchPath":"/search?keyword={keyword}&source={source}"}]"#;
        let c2 = parse_import_config(j2, &cur).unwrap();
        assert_eq!(c2.mode, "lx_api");
        assert_eq!(c2.base, "http://192.168.1.9:3000");

        // 3) 音频直链
        let j3 = r#"{"name":"电台","url":"https://stream.example.com/live.mp3"}"#;
        let c3 = parse_import_config(j3, &cur).unwrap();
        assert_eq!(c3.mode, "direct");
        assert_eq!(c3.direct_url, "https://stream.example.com/live.mp3");

        // 4) 空串/无效报错
        assert!(parse_import_config("not valid", &cur).is_err());
    }
}
