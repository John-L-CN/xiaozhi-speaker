//! 音乐源（兼容洛雪音乐生态：多源管理、自动故障切换、自定义源 JS/JSON 导入及内置搜索）。
//!
//! 支持三种工作模式：
//! - `lx_api`：聚合 HTTP 服务（如 `lx-music-api-server`），同时提供搜索与取流接口；
//! - `lx_source`：洛雪自定义源服务端（标准 `/url/{source}/{id}/{quality}` + `X-Request-Key`），
//!   搭配内置酷我 / 酷狗 / 网易云搜索，自动降级跨平台选曲；
//! - `direct`：直链模式（测试或自建静态电台流）。

use std::collections::HashMap;
use std::fs;
use std::path::Path;
use std::sync::{mpsc, Mutex};
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::net::http;

/// Java 侧洛雪 JS 脚本运行时解析回调：
/// `(script_file, source, track, quality, timeout_ms) -> Result<url, err>`
pub type ScriptResolver = fn(&str, &str, &Track, &str, u64) -> Result<String, String>;

static SCRIPT_RESOLVER: Mutex<Option<ScriptResolver>> = Mutex::new(None);

pub fn set_script_resolver(resolver: ScriptResolver) {
    if let Ok(mut g) = SCRIPT_RESOLVER.lock() {
        *g = Some(resolver);
    }
}

#[cfg(test)]
pub fn clear_script_resolver() {
    if let Ok(mut g) = SCRIPT_RESOLVER.lock() {
        *g = None;
    }
}

fn current_script_resolver() -> Option<ScriptResolver> {
    SCRIPT_RESOLVER.lock().ok().and_then(|g| *g)
}

const DEFAULT_SEARCH_PATH: &str = "/search?keyword={keyword}&source={source}&page=1&limit={limit}";
const DEFAULT_URL_PATH: &str = "/url?id={id}&source={source}&quality={quality}";

/// 校验 HTTP/HTTPS 地址是否合法（必须含有效主机名或 IP，禁止 `"http:"`、`http://${host}` 等残缺模板）。
/// 允许 RFC 3986 合法子分隔符 `$`（如酷我 CDN 直链 `?bitrate$320&format$mp3`），仅拦截 `${` / `{` / `}` 模板占位符。
pub fn is_valid_http_url(raw: &str) -> bool {
    let u = raw.trim();
    if u.is_empty() || u.contains("${") {
        return false;
    }
    if u.chars().any(|c| {
        c.is_whitespace() || matches!(c, '"' | '\'' | '`' | '{' | '}' | '<' | '>' | '\\')
    }) {
        return false;
    }
    let after = if let Some(s) = u.strip_prefix("http://") {
        s
    } else if let Some(s) = u.strip_prefix("https://") {
        s
    } else {
        return false;
    };
    let authority = after.split(&['/', '?', '#'][..]).next().unwrap_or("");
    if authority.is_empty() {
        return false;
    }
    if authority.starts_with('[') {
        let Some(end) = authority.find(']') else {
            return false;
        };
        let host = &authority[1..end];
        if host.is_empty()
            || !host.contains(':')
            || !host
                .chars()
                .all(|c| c.is_ascii_hexdigit() || c == ':' || c == '.')
        {
            return false;
        }
        let rest = &authority[end + 1..];
        if rest.is_empty() {
            return true;
        }
        let Some(port_str) = rest.strip_prefix(':') else {
            return false;
        };
        return !port_str.is_empty()
            && port_str.chars().all(|c| c.is_ascii_digit())
            && port_str.parse::<u16>().map(|p| p >= 1).unwrap_or(false);
    }

    let host = if let Some((h, port_str)) = authority.split_once(':') {
        if h.is_empty() || h.contains(':') || port_str.is_empty() {
            return false;
        }
        if !port_str.chars().all(|c| c.is_ascii_digit())
            || !port_str.parse::<u16>().map(|p| p >= 1).unwrap_or(false)
        {
            return false;
        }
        h
    } else {
        authority
    };

    if host.eq_ignore_ascii_case("localhost") {
        return true;
    }
    if host.is_empty()
        || host.starts_with('.')
        || host.ends_with('.')
        || !host.contains('.')
        || host.contains("..")
    {
        return false;
    }
    host.chars()
        .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '.')
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(default, rename_all = "camelCase")]
pub struct MusicSource {
    pub id: String,
    pub name: String,
    pub mode: String,
    pub base: String,
    pub api_key: String,
    pub search_path: String,
    pub url_path: String,
    pub direct_url: String,
    pub source: String,
    pub quality: String,
    pub enabled: bool,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub note: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub script_file: String,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub platforms: Vec<String>,
}

impl Default for MusicSource {
    fn default() -> Self {
        MusicSource {
            id: String::new(),
            name: String::new(),
            mode: "lx_source".into(),
            base: String::new(),
            api_key: String::new(),
            search_path: DEFAULT_SEARCH_PATH.into(),
            url_path: DEFAULT_URL_PATH.into(),
            direct_url: String::new(),
            source: String::new(),
            quality: String::new(),
            enabled: true,
            note: String::new(),
            script_file: String::new(),
            platforms: Vec::new(),
        }
    }
}

impl MusicSource {
    pub fn mode_norm(&self) -> &str {
        match self.mode.trim() {
            "lx_script" => "lx_script",
            "lx_source" => "lx_source",
            "direct" => "direct",
            _ => "lx_api",
        }
    }

    pub fn is_ready(&self) -> bool {
        match self.mode_norm() {
            "direct" => is_valid_http_url(&self.direct_url),
            "lx_script" => !self.script_file.trim().is_empty(),
            _ => is_valid_http_url(&self.base) || is_valid_http_url(&self.direct_url),
        }
    }

    /// 带模式后缀的显示名：`栖弦(JS脚本)` / `栖弦(自定义源)`，避免同名源分不清。
    fn display_name_with_mode(&self) -> String {
        let tag = match self.mode_norm() {
            "lx_script" => "JS脚本",
            "lx_source" => "自定义源",
            "direct" => "直链",
            _ => "聚合API",
        };
        format!("{}({})", self.display_name(), tag)
    }

    pub fn display_name(&self) -> String {
        let n = self.name.trim();
        if !n.is_empty() {
            return n.to_string();
        }
        let b = self.base.trim();
        if !b.is_empty() {
            return b.to_string();
        }
        let d = self.direct_url.trim();
        if !d.is_empty() {
            return d.to_string();
        }
        let sf = self.script_file.trim();
        if !sf.is_empty() {
            return sf.to_string();
        }
        "未命名音源".into()
    }

    fn normalize_urls(&mut self) {
        self.base = self.base.trim().trim_end_matches('/').to_string();
        self.direct_url = self.direct_url.trim().to_string();
        self.name = self.name.trim().to_string();
        self.api_key = self.api_key.trim().to_string();
        self.script_file = self.script_file.trim().to_string();
        if self.search_path.trim().is_empty() {
            self.search_path = DEFAULT_SEARCH_PATH.into();
        } else {
            self.search_path = self.search_path.trim().to_string();
        }
        if self.url_path.trim().is_empty() {
            self.url_path = DEFAULT_URL_PATH.into();
        } else {
            self.url_path = self.url_path.trim().to_string();
        }
        self.mode = self.mode_norm().into();
    }

    fn to_single_config(&self, global: &MusicConfig) -> MusicConfig {
        let gsrc = global.source_norm();
        let source = if self.mode_norm() == "lx_script" {
            if self.platforms.len() == 1 {
                self.platforms[0].clone()
            } else {
                gsrc.to_string()
            }
        } else if self.mode_norm() == "lx_source" && self.platforms.len() != 1 {
            gsrc.to_string()
        } else if self.source.trim().is_empty() {
            gsrc.to_string()
        } else {
            self.source.trim().to_string()
        };
        let gq = global.quality.trim();
        let quality = if !gq.is_empty() {
            gq.to_string()
        } else if !self.quality.trim().is_empty() {
            self.quality.trim().to_string()
        } else {
            global.quality_norm().to_string()
        };
        MusicConfig {
            mode: self.mode_norm().into(),
            source,
            quality,
            source_name: self.display_name(),
            api_key: self.api_key.clone(),
            base: self.base.trim().trim_end_matches('/').to_string(),
            search_path: if self.search_path.trim().is_empty() {
                global.search_path.clone()
            } else {
                self.search_path.clone()
            },
            url_path: if self.url_path.trim().is_empty() {
                global.url_path.clone()
            } else {
                self.url_path.clone()
            },
            direct_url: self.direct_url.trim().to_string(),
            script_file: self.script_file.trim().to_string(),
            platforms: self.platforms.clone(),
            timeout_ms: global.timeout_ms,
            limit: global.limit,
            sources: Vec::new(),
            active_source_id: self.id.clone(),
        }
    }
}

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
    /// 洛雪 JS 脚本文件名（`mode="lx_script"` 时生效，存于 `filesDir/music_scripts`）
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub script_file: String,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub platforms: Vec<String>,
    pub timeout_ms: u64,
    pub limit: u32,
    /// 多音源列表（启用中的音源按顺序参与故障切换）
    #[serde(default)]
    pub sources: Vec<MusicSource>,
    /// 当前首选音源 ID
    #[serde(default)]
    pub active_source_id: String,
}

impl Default for MusicConfig {
    fn default() -> Self {
        MusicConfig {
            mode: "lx_api".into(),
            source: "all".into(),
            quality: "320k".into(),
            source_name: String::new(),
            api_key: String::new(),
            base: String::new(),
            search_path: DEFAULT_SEARCH_PATH.into(),
            url_path: DEFAULT_URL_PATH.into(),
            direct_url: String::new(),
            script_file: String::new(),
            platforms: Vec::new(),
            timeout_ms: 15_000,
            limit: 8,
            sources: Vec::new(),
            active_source_id: String::new(),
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
    /// 时长（`mm:ss`，供洛雪 JS 脚本跨平台时长校验使用）
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub interval: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub songmid: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub song_id: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub hash: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub copyright_id: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub str_media_mid: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub album_id: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub album_mid: String,
    #[serde(default, skip_serializing_if = "std::collections::BTreeMap::is_empty")]
    pub quality_hashes: std::collections::BTreeMap<String, String>,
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

#[derive(Clone, Debug)]
pub struct FailoverPlay {
    pub track: Track,
    pub url: String,
    pub tracks: Vec<Track>,
    pub used_source_id: String,
    pub used_source_name: String,
    pub switched: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize, Default, PartialEq)]
#[serde(default, rename_all = "camelCase")]
pub struct Playlist {
    pub id: String,
    pub name: String,
    pub author: String,
    pub source: String,
    pub track_count: u32,
    pub play_count: u64,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub desc: String,
}

#[derive(Clone, Debug)]
pub struct PlaylistPlay {
    pub playlist: Playlist,
    pub track: Track,
    pub url: String,
    pub tracks: Vec<Track>,
    pub play_mode: String,
    pub used_source_id: String,
    pub used_source_name: String,
    pub switched: bool,
}

pub fn normalize_play_mode(raw: &str) -> Option<&'static str> {
    match raw.trim().to_ascii_lowercase().as_str() {
        "single" | "one" | "loop" | "loop_one" | "loop_single" | "repeat_one" | "repeat-one"
        | "单曲" | "单曲循环" => Some("single"),
        "shuffle" | "random" | "rand" | "随机" | "随机播放" => Some("shuffle"),
        "order" | "list" | "seq" | "sequential" | "all" | "loop_all" | "loop_order"
        | "顺序" | "顺序播放" | "列表循环" => Some("order"),
        _ => None,
    }
}

fn fnv1a64(s: &str) -> u64 {
    let mut h: u64 = 0xcbf29ce484222325;
    for b in s.as_bytes() {
        h ^= *b as u64;
        h = h.wrapping_mul(0x100000001b3);
    }
    h
}

fn make_source_id(base: &str, direct_url: &str, name: &str, existing: &[MusicSource]) -> String {
    let seed = format!("{}|{}|{}", base.trim(), direct_url.trim(), name.trim());
    let base_id = format!("src-{:08x}", (fnv1a64(&seed) & 0xffff_ffff) as u32);
    if existing.iter().all(|s| s.id != base_id) {
        return base_id;
    }
    for idx in 1..1000 {
        let cand = format!("{}-{}", base_id, idx);
        if existing.iter().all(|s| s.id != cand) {
            return cand;
        }
    }
    format!("{}-x", base_id)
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
    s.replace("<em>", "")
        .replace("</em>", "")
        .replace("<EM>", "")
        .replace("</EM>", "")
        .replace("\\u0026", "&")
        .replace(" u0026 ", " & ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&apos;", "'")
        .replace("&#39;", "'")
        .replace("&#46;", ".")
        .replace("&#58;", ":")
        .replace("&quot;", "\"")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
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
    if let Some(s) = pick(
        item,
        &[
            "artist",
            "singer",
            "SingerName",
            "singername",
            "author",
            "ARTIST",
        ],
    ) {
        return s;
    }
    for key in [
        "artists",
        "ar",
        "authors",
        "singer",
        "Singers",
        "singers",
        "singerList",
    ] {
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
    if let Some(s) = pick(
        item,
        &[
            "album",
            "AlbumName",
            "albumName",
            "album_name",
            "albumname",
            "ALBUM",
        ],
    ) {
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
    if let Some(arr) = item.get("albums").and_then(|x| x.as_array()) {
        if let Some(first) = arr.first() {
            if let Some(name) = pick(first, &["name", "title"]) {
                return name;
            }
        }
    }
    String::new()
}

fn format_mmss(sec: u64) -> String {
    format!("{:02}:{:02}", sec / 60, sec % 60)
}

fn pick_interval(item: &Value) -> String {
    if let Some(s) = pick(item, &["interval"]) {
        if s.contains(':') {
            return s;
        }
        if let Ok(n) = s.parse::<u64>() {
            if n > 0 {
                return format_mmss(if n > 10_000 { n / 1000 } else { n });
            }
        }
    }
    for key in ["interval", "DURATION", "Duration", "duration"] {
        if let Some(n) = item
            .get(key)
            .and_then(|x| x.as_u64().or_else(|| x.as_str().and_then(|s| s.trim().parse().ok())))
        {
            if n > 0 {
                return format_mmss(if n > 10_000 { n / 1000 } else { n });
            }
        }
    }
    if let Some(ms) = item.get("dt").and_then(|x| x.as_u64()) {
        if ms > 0 {
            return format_mmss(ms / 1000);
        }
    }
    String::new()
}

fn strip_jsonp(raw: &str) -> &str {
    let t = raw.trim();
    if t.starts_with('{') || t.starts_with('[') {
        return t;
    }
    if let Some(open) = t.find('(') {
        let prefix = t[..open].trim();
        if !prefix.is_empty()
            && prefix
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '$')
        {
            let rest = t[open + 1..].trim_end();
            let inner = rest
                .strip_suffix(");")
                .or_else(|| rest.strip_suffix(')'))
                .unwrap_or(rest)
                .trim();
            if inner.starts_with('{') || inner.starts_with('[') {
                return inner;
            }
        }
    }
    t
}

fn extract_songs_array(v: &Value) -> Option<&Vec<Value>> {
    if let Some(a) = v
        .get("music.search.SearchCgiService")
        .and_then(|m| m.get("data"))
        .and_then(|d| d.get("body"))
        .and_then(|b| b.get("song"))
        .and_then(|s| s.get("list"))
        .and_then(|x| x.as_array())
    {
        return Some(a);
    }
    if let Some(d) = v.get("data") {
        if let Some(a) = d.as_array() {
            return Some(a);
        }
        if let Some(a) = d
            .get("song")
            .and_then(|s| s.get("list"))
            .and_then(|x| x.as_array())
        {
            return Some(a);
        }
        for key in ["lists", "list", "songs", "info"] {
            if let Some(a) = d.get(key).and_then(|x| x.as_array()) {
                return Some(a);
            }
        }
    }
    if let Some(a) = v
        .get("songResultData")
        .and_then(|s| s.get("result"))
        .and_then(|x| x.as_array())
    {
        return Some(a);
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

fn is_nonzero_hash(h: &str) -> bool {
    !h.is_empty() && h.chars().any(|c| c != '0')
}

/// 从各种返回结构里抠出歌曲数组，并给缺省平台条目填上 `default_source`。
pub fn parse_search_with_source(json: &str, default_source: &str) -> Result<Vec<Track>, String> {
    let clean = strip_jsonp(json);
    let v: Value = serde_json::from_str(clean).map_err(|e| format!("返回不是 JSON：{}", e))?;
    let arr = extract_songs_array(&v).ok_or_else(|| "返回里没有歌曲列表".to_string())?;
    let mut out = Vec::new();
    for item in arr {
        let name = if let Some(ori) = pick(item, &["OriSongName"]) {
            if let Some(suf) = pick(item, &["Suffix"]) {
                format!("{} {}", ori, suf)
            } else {
                ori
            }
        } else {
            let Some(n) = pick(
                item,
                &[
                    "name",
                    "songname",
                    "title",
                    "songName",
                    "SONGNAME",
                    "SongName",
                    "songname_original",
                ],
            ) else {
                continue;
            };
            n
        };
        let id = pick(
            item,
            &[
                "copyrightId",
                "songmid",
                "DC_TARGETID",
                "FileHash",
                "hash",
                "mid",
                "id",
                "rid",
                "MUSICRID",
            ],
        )
        .map(normalize_id)
        .unwrap_or_default();
        let source = pick(item, &["source", "platform"]).unwrap_or_else(|| default_source.into());
        let src_low = source.trim().to_ascii_lowercase();

        let mut songmid = String::new();
        let mut song_id = String::new();
        let mut hash = String::new();
        let mut copyright_id = String::new();
        let mut str_media_mid = String::new();
        let mut album_id = String::new();
        let mut album_mid = String::new();
        let mut quality_hashes: std::collections::BTreeMap<String, String> =
            std::collections::BTreeMap::new();

        match src_low.as_str() {
            "tx" => {
                songmid = pick(item, &["songmid", "mid"]).unwrap_or_else(|| id.clone());
                song_id = pick(item, &["songId", "songid", "id"]).unwrap_or_else(|| id.clone());
                str_media_mid = item
                    .get("file")
                    .and_then(|f| pick(f, &["media_mid"]))
                    .or_else(|| pick(item, &["strMediaMid"]))
                    .unwrap_or_else(|| songmid.clone());
                album_mid = item
                    .get("album")
                    .and_then(|a| pick(a, &["mid"]))
                    .or_else(|| pick(item, &["albummid", "albumMid"]))
                    .unwrap_or_default();
                album_id = item
                    .get("album")
                    .and_then(|a| pick(a, &["id"]))
                    .or_else(|| pick(item, &["albumid", "albumId"]))
                    .unwrap_or_default();
            }
            "kg" => {
                hash = pick(item, &["FileHash", "hash"]).unwrap_or_else(|| id.clone());
                songmid = pick(item, &["Audioid", "AudioId", "audio_id", "MixSongID", "songmid"])
                    .filter(|s| s != "0")
                    .unwrap_or_else(|| hash.clone());
                album_id = pick(item, &["AlbumID", "album_id", "albumId"]).unwrap_or_default();
                for (q, keys) in [
                    ("128k", &["FileHash", "hash"][..]),
                    ("320k", &["HQFileHash", "320hash"][..]),
                    ("flac", &["SQFileHash", "sqhash"][..]),
                    ("flac24bit", &["ResFileHash", "res_hash"][..]),
                ] {
                    if let Some(qh) = pick(item, keys) {
                        if is_nonzero_hash(&qh) {
                            quality_hashes.insert(q.to_string(), qh);
                        }
                    }
                }
            }
            "mg" => {
                copyright_id = pick(item, &["copyrightId"]).unwrap_or_else(|| id.clone());
                song_id = pick(item, &["songId", "id"]).unwrap_or_else(|| id.clone());
                songmid = song_id.clone();
                album_id = item
                    .get("albums")
                    .and_then(|a| a.as_array())
                    .and_then(|arr| arr.first())
                    .and_then(|a| pick(a, &["id"]))
                    .or_else(|| pick(item, &["albumId"]))
                    .unwrap_or_default();
            }
            "kw" => {
                songmid = id.clone();
                song_id = id.clone();
                album_id = pick(item, &["ALBUMID", "albumId", "albumid"]).unwrap_or_default();
            }
            "wy" => {
                songmid = id.clone();
                song_id = id.clone();
                album_id = item
                    .get("al")
                    .or_else(|| item.get("album"))
                    .and_then(|a| pick(a, &["id"]))
                    .unwrap_or_default();
            }
            _ => {
                songmid = pick(item, &["songmid", "mid"]).unwrap_or_else(|| id.clone());
                hash = pick(item, &["FileHash", "hash"]).unwrap_or_default();
                copyright_id = pick(item, &["copyrightId"]).unwrap_or_default();
            }
        }

        out.push(Track {
            id,
            name,
            artist: pick_artist(item),
            album: pick_album(item),
            source,
            url: pick(item, &["url", "play_url", "playUrl"]).unwrap_or_default(),
            interval: pick_interval(item),
            songmid,
            song_id,
            hash,
            copyright_id,
            str_media_mid,
            album_id,
            album_mid,
            quality_hashes,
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
        Some(u) if is_valid_http_url(&u) => Ok(u.trim().to_string()),
        Some(u) if !u.trim().is_empty() => Err("返回的播放地址不是有效的 http 链接".into()),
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
            "lx_script" => "lx_script",
            "lx_source" => "lx_source",
            "direct" => "direct",
            _ => "lx_api",
        }
    }

    fn source_norm(&self) -> &str {
        let s = self.source.trim();
        if s.is_empty() {
            return "all";
        }
        normalize_source_code(s).unwrap_or("all")
    }

    fn concrete_source_norm(&self) -> &str {
        let s = self.source_norm();
        if s == "all" {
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
            .replace("{source}", &url_encode(self.concrete_source_norm()))
            .replace("{limit}", &limit);
        join(&self.base, &path)
    }

    fn url_url(&self, id: &str, track_source: &str) -> String {
        let src = if track_source.is_empty() {
            self.concrete_source_norm()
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

    fn legacy_as_source(&self) -> Option<MusicSource> {
        let src = MusicSource {
            id: "legacy".into(),
            name: self.source_name.trim().to_string(),
            mode: self.mode_norm().into(),
            base: self.base.trim().trim_end_matches('/').to_string(),
            api_key: self.api_key.clone(),
            search_path: self.search_path.clone(),
            url_path: self.url_path.clone(),
            direct_url: self.direct_url.trim().to_string(),
            script_file: self.script_file.trim().to_string(),
            platforms: Vec::new(),
            source: self.source.clone(),
            quality: self.quality.clone(),
            enabled: true,
            note: String::new(),
        };
        if src.is_ready() {
            Some(src)
        } else {
            None
        }
    }

    /// 按故障切换顺序返回所有可用的音源列表（首选音源排最前）。
    pub fn effective_sources(&self) -> Vec<MusicSource> {
        if !self.sources.is_empty() {
            let mut out = Vec::new();
            let active = self.active_source_id.trim();
            if !active.is_empty() {
                if let Some(s) = self
                    .sources
                    .iter()
                    .find(|s| s.id == active && s.enabled && s.is_ready())
                {
                    out.push(s.clone());
                }
            }
            for s in &self.sources {
                if s.enabled && s.is_ready() && (active.is_empty() || s.id != active) {
                    out.push(s.clone());
                }
            }
            return out;
        }
        self.legacy_as_source().into_iter().collect()
    }

    pub fn ready(&self) -> bool {
        !self.effective_sources().is_empty()
    }

    /// 把当前首选音源的字段镜像回顶层兼容字段。
    pub fn sync_legacy_from_active(&mut self) {
        if self.sources.is_empty() {
            self.active_source_id.clear();
            self.source_name.clear();
            self.base.clear();
            self.api_key.clear();
            self.direct_url.clear();
            self.script_file.clear();
            return;
        }
        let idx = self
            .sources
            .iter()
            .position(|s| s.id == self.active_source_id && s.enabled && s.is_ready())
            .or_else(|| {
                self.sources
                    .iter()
                    .position(|s| s.id == self.active_source_id)
            })
            .or_else(|| {
                self.sources
                    .iter()
                    .position(|s| s.enabled && s.is_ready())
            })
            .unwrap_or(0);
        let s = self.sources[idx].clone();
        self.active_source_id = s.id.clone();
        self.mode = s.mode_norm().into();
        self.source_name = s.name.clone();
        self.base = s.base.trim().trim_end_matches('/').to_string();
        self.api_key = s.api_key.clone();
        if !s.search_path.trim().is_empty() {
            self.search_path = s.search_path.clone();
        }
        if !s.url_path.trim().is_empty() {
            self.url_path = s.url_path.clone();
        }
        self.direct_url = s.direct_url.trim().to_string();
        self.script_file = s.script_file.trim().to_string();
        if !s.source.trim().is_empty() {
            self.source = s.source.clone();
        }
        if !s.quality.trim().is_empty() {
            self.quality = s.quality.clone();
        }
    }

    /// 批量合入导入的音源（去重并设为首选），返回导入条数。
    pub fn upsert_sources(&mut self, incoming: Vec<MusicSource>) -> usize {
        if self.sources.is_empty() {
            if let Some(mut legacy) = self.legacy_as_source() {
                legacy.id = make_source_id(&legacy.base, &legacy.direct_url, &legacy.name, &[]);
                self.sources.push(legacy);
            }
        }
        let mut first_id: Option<String> = None;
        let mut count = 0usize;
        for mut src in incoming {
            src.normalize_urls();
            src.enabled = true;
            if !src.is_ready() {
                continue;
            }
            let norm_in = norm_source_name(&src.name);
            let matched = if !src.id.trim().is_empty() {
                self.sources.iter().position(|s| s.id == src.id)
            } else {
                None
            }
            .or_else(|| {
                if src.mode_norm() == "lx_script" && !src.script_file.trim().is_empty() {
                    self.sources
                        .iter()
                        .position(|s| {
                            s.mode_norm() == "lx_script"
                                && s.script_file.trim() == src.script_file.trim()
                        })
                        .or_else(|| {
                            if norm_in.is_empty() {
                                None
                            } else {
                                // 若之前旧版本误将同名脚本存成 lx_source/lx_api，重导 .js 时自动原地升级替换
                                self.sources.iter().position(|s| {
                                    matches!(s.mode_norm(), "lx_source" | "lx_api" | "lx_script")
                                        && norm_source_name(&s.name) == norm_in
                                })
                            }
                        })
                } else if src.id.trim().is_empty() {
                    self.sources.iter().position(|s| {
                        s.mode_norm() == src.mode_norm()
                            && s.base.trim().trim_end_matches('/') == src.base
                            && s.direct_url.trim() == src.direct_url
                            && s.url_path.trim() == src.url_path
                    })
                } else {
                    None
                }
            });
            let assigned_id = if let Some(idx) = matched {
                let keep_id = self.sources[idx].id.clone();
                if src.name.is_empty() {
                    src.name = self.sources[idx].name.clone();
                }
                src.id = keep_id.clone();
                self.sources[idx] = src;
                keep_id
            } else {
                if src.id.trim().is_empty() {
                    src.id = make_source_id(&src.base, &src.direct_url, &src.name, &self.sources);
                }
                let id = src.id.clone();
                self.sources.push(src);
                id
            };
            if first_id.is_none() {
                first_id = Some(assigned_id);
            }
            count += 1;
        }
        if let Some(fid) = first_id {
            self.active_source_id = fid;
        }
        self.sync_legacy_from_active();
        count
    }

    pub fn select_source(&mut self, id: &str) -> Result<(), String> {
        let Some(pos) = self.sources.iter().position(|s| s.id == id) else {
            return Err("未找到指定的音源".into());
        };
        self.sources[pos].enabled = true;
        self.active_source_id = id.to_string();
        self.sync_legacy_from_active();
        Ok(())
    }

    pub fn delete_source(&mut self, id: &str) -> Result<(), String> {
        let Some(pos) = self.sources.iter().position(|s| s.id == id) else {
            return Err("未找到指定的音源".into());
        };
        self.sources.remove(pos);
        if self.active_source_id == id {
            self.active_source_id.clear();
        }
        self.sync_legacy_from_active();
        Ok(())
    }

    pub fn toggle_source(&mut self, id: &str, enabled: Option<bool>) -> Result<bool, String> {
        let Some(s) = self.sources.iter_mut().find(|s| s.id == id) else {
            return Err("未找到指定的音源".into());
        };
        let next = enabled.unwrap_or(!s.enabled);
        s.enabled = next;
        self.sync_legacy_from_active();
        Ok(next)
    }

    pub fn move_source(&mut self, id: &str, delta: i32) -> Result<(), String> {
        let Some(pos) = self.sources.iter().position(|s| s.id == id) else {
            return Err("未找到指定的音源".into());
        };
        if delta == 0 || self.sources.len() <= 1 {
            return Ok(());
        }
        let target = if delta < 0 {
            pos.saturating_sub(delta.unsigned_abs() as usize)
        } else {
            (pos + delta as usize).min(self.sources.len() - 1)
        };
        if target != pos {
            let item = self.sources.remove(pos);
            self.sources.insert(target, item);
            self.sync_legacy_from_active();
        }
        Ok(())
    }

    pub fn save_source(&mut self, mut src: MusicSource) -> Result<MusicSource, String> {
        if self.sources.is_empty() {
            if let Some(mut legacy) = self.legacy_as_source() {
                legacy.id = make_source_id(&legacy.base, &legacy.direct_url, &legacy.name, &[]);
                self.sources.push(legacy);
            }
        }
        src.normalize_urls();
        if src.mode_norm() == "direct" {
            if !is_valid_http_url(&src.direct_url) {
                return Err("直链地址无效，请填写完整的 http:// 或 https:// 音频地址".into());
            }
        } else if src.mode_norm() == "lx_script" {
            if src.script_file.trim().is_empty() {
                return Err("JS 脚本源缺少 scriptFile".into());
            }
        } else if !is_valid_http_url(&src.base) {
            return Err("音乐源地址无效，请填写完整的 http:// 或 https:// 服务地址".into());
        }
        if !src.source.trim().is_empty() {
            if let Some(code) = normalize_source_code(&src.source) {
                src.source = code.into();
            }
        }
        if !src.quality.trim().is_empty() {
            if let Some(q) = normalize_quality_code(&src.quality) {
                src.quality = q.into();
            }
        }
        if !src.id.trim().is_empty() {
            if let Some(pos) = self.sources.iter().position(|s| s.id == src.id) {
                // 防止手动保存参数把现有的 JS 脚本源覆写成 HTTP 自定义源 / 聚合 API
                if self.sources[pos].mode_norm() == "lx_script" && src.mode_norm() != "lx_script" {
                    src.id.clear();
                } else {
                    self.sources[pos] = src.clone();
                    if self.active_source_id.is_empty() {
                        self.active_source_id = src.id.clone();
                    }
                    self.sync_legacy_from_active();
                    return Ok(src);
                }
            }
        }
        src.id = make_source_id(&src.base, &src.direct_url, &src.name, &self.sources);
        self.sources.push(src.clone());
        self.active_source_id = src.id.clone();
        self.sync_legacy_from_active();
        Ok(src)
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

const CHROME_UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

fn sha1_digest(data: &[u8]) -> [u8; 20] {
    let mut padded = data.to_vec();
    let bit_len = (data.len() as u64).wrapping_mul(8);
    padded.push(0x80);
    while padded.len() % 64 != 56 {
        padded.push(0);
    }
    padded.extend_from_slice(&bit_len.to_be_bytes());

    let mut h0: u32 = 0x6745_2301;
    let mut h1: u32 = 0xEFCD_AB89;
    let mut h2: u32 = 0x98BA_DCFE;
    let mut h3: u32 = 0x1032_5476;
    let mut h4: u32 = 0xC3D2_E1F0;

    for chunk in padded.chunks_exact(64) {
        let mut w = [0u32; 80];
        for i in 0..16 {
            let b = i * 4;
            w[i] = u32::from_be_bytes([chunk[b], chunk[b + 1], chunk[b + 2], chunk[b + 3]]);
        }
        for t in 16..80 {
            w[t] = (w[t - 3] ^ w[t - 8] ^ w[t - 14] ^ w[t - 16]).rotate_left(1);
        }

        let (mut a, mut b, mut c, mut d, mut e) = (h0, h1, h2, h3, h4);
        for t in 0..80 {
            let (f, k) = match t {
                0..=19 => ((b & c) | ((!b) & d), 0x5A82_7999u32),
                20..=39 => (b ^ c ^ d, 0x6ED9_EBA1u32),
                40..=59 => ((b & c) | (b & d) | (c & d), 0x8F1B_BCDCu32),
                _ => (b ^ c ^ d, 0xCA62_C1D6u32),
            };
            let temp = a
                .rotate_left(5)
                .wrapping_add(f)
                .wrapping_add(e)
                .wrapping_add(k)
                .wrapping_add(w[t]);
            e = d;
            d = c;
            c = b.rotate_left(30);
            b = a;
            a = temp;
        }
        h0 = h0.wrapping_add(a);
        h1 = h1.wrapping_add(b);
        h2 = h2.wrapping_add(c);
        h3 = h3.wrapping_add(d);
        h4 = h4.wrapping_add(e);
    }

    let mut out = [0u8; 20];
    for (i, word) in [h0, h1, h2, h3, h4].into_iter().enumerate() {
        out[i * 4..i * 4 + 4].copy_from_slice(&word.to_be_bytes());
    }
    out
}

fn base64_encode_strip_urlsafe(bytes: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity((bytes.len() + 2) / 3 * 4);
    for chunk in bytes.chunks(3) {
        let b0 = chunk[0] as usize;
        let b1 = if chunk.len() > 1 { chunk[1] as usize } else { 0 };
        let b2 = if chunk.len() > 2 { chunk[2] as usize } else { 0 };
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[(n >> 18) & 0x3F] as char);
        out.push(TABLE[(n >> 12) & 0x3F] as char);
        if chunk.len() > 1 {
            out.push(TABLE[(n >> 6) & 0x3F] as char);
        }
        if chunk.len() > 2 {
            out.push(TABLE[n & 0x3F] as char);
        }
    }
    out.retain(|c| !matches!(c, '/' | '+' | '='));
    out
}

/// 复刻洛雪音乐 QQ 音乐 `zzcSign` 算法：SHA-1 混洗置换 + Base64（无 `url`/`+`/`/`）。
pub fn zzc_sign(text: &str) -> String {
    const PART_1_INDEXES: [usize; 8] = [23, 14, 6, 36, 16, 40, 7, 19];
    const PART_2_INDEXES: [usize; 8] = [16, 1, 32, 12, 19, 27, 8, 5];
    const SCRAMBLE_VALUES: [u8; 20] = [
        89, 39, 179, 150, 218, 82, 58, 252, 177, 52, 186, 123, 120, 64, 242, 133, 143, 161, 121, 179,
    ];

    let digest = sha1_digest(text.as_bytes());
    let mut hex = String::with_capacity(40);
    for b in digest {
        hex.push_str(&format!("{:02x}", b));
    }
    let hex_bytes = hex.as_bytes();
    let pick_hex = |indexes: &[usize]| -> String {
        let mut s = String::with_capacity(indexes.len());
        for &idx in indexes {
            if let Some(&ch) = hex_bytes.get(idx) {
                s.push(ch as char);
            }
        }
        s
    };

    let part1 = pick_hex(&PART_1_INDEXES);
    let part2 = pick_hex(&PART_2_INDEXES);
    let mut xored = [0u8; 20];
    for i in 0..20 {
        xored[i] = SCRAMBLE_VALUES[i] ^ digest[i];
    }
    let b64 = base64_encode_strip_urlsafe(&xored);
    format!("zzc{}{}{}", part1, b64, part2).to_ascii_lowercase()
}

fn search_tx_qq_signed(keyword: &str, limit: u32, timeout_ms: u64) -> Result<Vec<Track>, String> {
    let n = limit.clamp(1, 30);
    let ms = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(1700000000000);
    let search_id = format!("{:032X}{:05}", ms, (ms % 100_000));
    let payload = serde_json::json!({
        "comm": {
            "ct": "11",
            "cv": "14090508",
            "v": "14090508",
            "tmeAppID": "qqmusic",
            "phonetype": "EBG-AN10",
            "deviceScore": "553.47",
            "devicelevel": "50",
            "newdevicelevel": "20",
            "ram": "5192",
            "rom": "62040",
            "os_ver": "12",
            "userip": ""
        },
        "music.search.SearchCgiService": {
            "module": "music.search.SearchCgiService",
            "method": "DoSearchForQQMusicDesktop",
            "param": {
                "grp": 1,
                "num_per_page": n,
                "page_num": 1,
                "query": keyword,
                "remoteplace": "txt.newclient.top",
                "search_type": 0,
                "searchid": search_id
            }
        }
    });
    let body_str = serde_json::to_string(&payload).map_err(|e| format!("序列化失败：{}", e))?;
    let sign = zzc_sign(&body_str);
    let url = format!("https://u.y.qq.com/cgi-bin/musics.fcg?sign={}", sign);
    let headers = vec![
        ("User-Agent", "QQMusic 14090508(android 12)".to_string()),
        ("Referer", "https://y.qq.com/".to_string()),
        ("Content-Type", "application/json".to_string()),
    ];
    let resp = http::post_json(&url, &headers, body_str.as_bytes(), timeout_ms)
        .map_err(|e| format!("tx 搜索失败：{}", e))?;
    if resp.status != 200 {
        return Err(format!("tx 搜索返回 HTTP {}", resp.status));
    }
    parse_search_with_source(&resp.text(), "tx")
        .map_err(|e| format!("tx 搜索未命中：{}", e))
}

fn search_kw_builtin(keyword: &str, limit: u32, timeout_ms: u64) -> Result<Vec<Track>, String> {
    let q = url_encode(keyword);
    let n = limit.clamp(1, 20);
    let url = format!(
        "http://search.kuwo.cn/r.s?client=kt&all={}&pn=0&rn={}&uid=794762570&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1&newver=1&ft=music&cluster=0&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1&issubtitle=1",
        q, n
    );
    let headers = vec![
        ("Referer", "http://kuwo.cn/".to_string()),
        ("User-Agent", CHROME_UA.to_string()),
    ];
    let mut last_err = "kw 搜索失败".to_string();
    for _ in 0..3 {
        match http::get(&url, &headers, timeout_ms) {
            Ok(resp) if resp.status == 200 => {
                let text = resp.text();
                if let Ok(v) = serde_json::from_str::<Value>(strip_jsonp(&text)) {
                    let total_nonzero = v
                        .get("TOTAL")
                        .and_then(|x| x.as_str())
                        .map(|s| s != "0")
                        .unwrap_or(false);
                    let show_zero = v.get("SHOW").and_then(|x| x.as_str()) == Some("0");
                    if total_nonzero && show_zero {
                        last_err = "kw 搜索结果受限重试".into();
                        continue;
                    }
                }
                match parse_search_with_source(&text, "kw") {
                    Ok(tracks) => return Ok(tracks),
                    Err(e) => last_err = format!("kw 搜索未命中：{}", e),
                }
            }
            Ok(resp) => last_err = format!("kw 搜索返回 HTTP {}", resp.status),
            Err(e) => last_err = format!("kw 搜索失败：{}", e),
        }
    }
    Err(last_err)
}

fn search_builtin_for_platform(
    src: &str,
    keyword: &str,
    limit: u32,
    timeout_ms: u64,
) -> Result<Vec<Track>, String> {
    let q = url_encode(keyword);
    let n = limit.clamp(1, 20);
    match src {
        "kw" => search_kw_builtin(keyword, limit, timeout_ms),
        "tx" => match search_tx_qq_signed(keyword, n, timeout_ms) {
            Ok(tracks) => Ok(tracks),
            Err(primary_err) => {
                let fb_url = format!(
                    "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?n={}&w={}&format=json",
                    n, q
                );
                let headers = vec![
                    ("Referer", "https://y.qq.com/".to_string()),
                    ("User-Agent", CHROME_UA.to_string()),
                ];
                let resp = http::get(&fb_url, &headers, timeout_ms).map_err(|_| primary_err.clone())?;
                if resp.status != 200 {
                    return Err(primary_err);
                }
                parse_search_with_source(&resp.text(), "tx").map_err(|_| primary_err)
            }
        },
        "kg" => {
            let v2_url = format!(
                "http://songsearch.kugou.com/song_search_v2?platform=AndroidFilter&iscorrection=1&keyword={}&hifiquality=0&pagesize={}&PrivilegeFilter=0&page=1",
                q, n
            );
            let headers = vec![
                ("Referer", "https://www.kugou.com/".to_string()),
                ("User-Agent", CHROME_UA.to_string()),
            ];
            if let Ok(resp) = http::get(&v2_url, &headers, timeout_ms) {
                if resp.status == 200 {
                    if let Ok(tracks) = parse_search_with_source(&resp.text(), "kg") {
                        return Ok(tracks);
                    }
                }
            }
            let fb_url = format!(
                "http://mobilecdn.kugou.com/api/v3/search/song?format=json&keyword={}&page=1&pagesize={}&showtype=1",
                q, n
            );
            let resp = http::get(&fb_url, &headers, timeout_ms)
                .map_err(|e| format!("kg 搜索失败：{}", e))?;
            if resp.status != 200 {
                return Err(format!("kg 搜索返回 HTTP {}", resp.status));
            }
            parse_search_with_source(&resp.text(), "kg").map_err(|e| format!("kg 搜索未命中：{}", e))
        }
        "mg" => {
            let url = format!(
                "https://app.c.nf.migu.cn/MIGUM3.0/v1.0/content/search_all.do?text={}&pageNo=1&pageSize={}&isCopyright=1&sort=1&searchSwitch=%7B%22song%22%3A1%2C%22album%22%3A0%2C%22singer%22%3A0%2C%22tagSong%22%3A1%2C%22mvSong%22%3A0%2C%22bestShow%22%3A1%7D",
                q, n
            );
            let headers = vec![
                ("Referer", "https://m.music.migu.cn/v3/".to_string()),
                ("channel", "0140210".to_string()),
                ("User-Agent", CHROME_UA.to_string()),
            ];
            let resp = http::get(&url, &headers, timeout_ms)
                .map_err(|e| format!("mg 搜索失败：{}", e))?;
            if resp.status != 200 {
                return Err(format!("mg 搜索返回 HTTP {}", resp.status));
            }
            parse_search_with_source(&resp.text(), "mg").map_err(|e| format!("mg 搜索未命中：{}", e))
        }
        "wy" => {
            let headers = vec![
                ("Referer", "https://music.163.com/".to_string()),
                ("User-Agent", CHROME_UA.to_string()),
            ];
            let primary_url = format!(
                "https://music.163.com/api/cloudsearch/pc?type=1&s={}&limit={}&offset=0",
                q, n
            );
            if let Ok(resp) = http::get(&primary_url, &headers, timeout_ms) {
                if resp.status == 200 {
                    if let Ok(tracks) = parse_search_with_source(&resp.text(), "wy") {
                        return Ok(tracks);
                    }
                }
            }
            let fb_url = format!(
                "https://music.163.com/api/search/get/web?type=1&s={}&limit={}&offset=0",
                q, n
            );
            let resp = http::get(&fb_url, &headers, timeout_ms)
                .map_err(|e| format!("wy 搜索失败：{}", e))?;
            if resp.status != 200 {
                return Err(format!("wy 搜索返回 HTTP {}", resp.status));
            }
            parse_search_with_source(&resp.text(), "wy").map_err(|e| format!("wy 搜索未命中：{}", e))
        }
        _ => Err(format!("不支持内置搜索平台：{}", src)),
    }
}

fn builtin_platform_order(cfg: &MusicConfig) -> Vec<&'static str> {
    const ALL: [&str; 5] = ["kw", "tx", "wy", "kg", "mg"];
    let allow = |p: &str| cfg.platforms.is_empty() || cfg.platforms.iter().any(|x| x == p);
    let mut order: Vec<&'static str> = Vec::with_capacity(5);
    let preferred = cfg.source_norm();
    for p in ALL {
        if p == preferred && allow(p) {
            order.push(p);
        }
    }
    for p in ALL {
        if !order.contains(&p) && allow(p) {
            order.push(p);
        }
    }
    if order.is_empty() {
        order.extend_from_slice(&ALL);
    }
    order
}

fn norm_source_name(s: &str) -> String {
    s.chars()
        .filter(|c| !c.is_whitespace())
        .flat_map(|c| c.to_lowercase())
        .collect()
}

/// 移植自洛雪音乐 `similar(a, b)`：基于 Unicode 字符级 Levenshtein 距离计算 `[0.0, 1.0]` 相似度。
pub fn similar_str(a: &str, b: &str) -> f64 {
    let mut ca: Vec<char> = a.trim().chars().flat_map(|c| c.to_lowercase()).collect();
    let mut cb: Vec<char> = b.trim().chars().flat_map(|c| c.to_lowercase()).collect();
    if ca.is_empty() || cb.is_empty() {
        return 0.0;
    }
    if ca.len() > cb.len() {
        std::mem::swap(&mut ca, &mut cb);
    }
    let al = ca.len();
    let bl = cb.len();
    let mut dp: Vec<usize> = (0..=bl).collect();
    for i in 1..=al {
        let ai = ca[i - 1];
        let mut lt = dp[0];
        dp[0] = i;
        for j in 1..=bl {
            let cost = if ai == cb[j - 1] { 0 } else { 1 };
            let tmp = (dp[j] + 1).min(dp[j - 1] + 1).min(lt + cost);
            lt = dp[j];
            dp[j] = tmp;
        }
    }
    1.0 - (dp[bl] as f64 / bl as f64)
}

/// 洛雪风格聚合合并：按「平台+曲目ID」去重保留各平台版本，并按关键词相似度排序。
fn aggregate_merge(mut batches: Vec<(usize, Vec<Track>)>, keyword: &str, cap: usize) -> Vec<Track> {
    batches.sort_by_key(|(idx, _)| *idx);
    let cap = cap.max(1);
    let kw = keyword.trim();
    let mut seen: std::collections::HashSet<String> = std::collections::HashSet::new();
    let mut scored: Vec<(i64, usize, usize, Track)> = Vec::new();
    for (plat_idx, tracks) in batches {
        for (rank_idx, t) in tracks.into_iter().enumerate() {
            let key = format!(
                "{}|{}",
                t.source.trim().to_ascii_lowercase(),
                t.id.trim()
            );
            if !t.id.trim().is_empty() && !seen.insert(key) {
                continue;
            }
            let na = format!("{} {}", t.name.trim(), t.artist.trim());
            let an = format!("{} {}", t.artist.trim(), t.name.trim());
            let best = similar_str(kw, na.trim())
                .max(similar_str(kw, an.trim()))
                .max(similar_str(kw, t.name.trim()) * 0.95);
            let qscore = (best * 10000.0).round() as i64;
            scored.push((qscore, rank_idx, plat_idx, t));
        }
    }
    scored.sort_by(|a, b| {
        b.0.cmp(&a.0)
            .then_with(|| a.1.cmp(&b.1))
            .then_with(|| a.2.cmp(&b.2))
    });
    scored.into_iter().take(cap).map(|x| x.3).collect()
}

/// 内置搜索：
/// - `source == "all"`：并发聚合搜索所有可用平台，按洛雪关键词相似度合并排序；
/// - 指定单平台（`kw`/`tx`/`wy`/`kg`/`mg`）：仅搜索该平台。
fn search_builtin(cfg: &MusicConfig, keyword: &str) -> Result<Vec<Track>, String> {
    let pref = cfg.source_norm();
    if pref != "all" {
        let per_limit = cfg.limit.clamp(10, 30);
        let timeout = cfg.timeout_ms.clamp(3_000, 10_000);
        let mut tracks = search_builtin_for_platform(pref, keyword, per_limit, timeout)?;
        tracks.truncate(per_limit as usize);
        return Ok(tracks);
    }

    let order = builtin_platform_order(cfg);
    if order.is_empty() {
        return Err("没有可用的内置搜索平台".into());
    }
    let limit = cfg.limit.max(1);
    let per_timeout = cfg.timeout_ms.clamp(2_000, 8_000);
    let total_timeout = per_timeout.saturating_add(1_200);

    let (tx, rx) = mpsc::channel();
    for (idx, plat) in order.iter().enumerate() {
        let tx = tx.clone();
        let kw = keyword.to_string();
        let plat = plat.to_string();
        std::thread::spawn(move || {
            let r = search_builtin_for_platform(&plat, &kw, limit, per_timeout);
            let _ = tx.send((idx, plat, r));
        });
    }
    drop(tx);

    let deadline = Instant::now() + Duration::from_millis(total_timeout as u64);
    let mut batches: Vec<(usize, Vec<Track>)> = Vec::new();
    let mut errors: Vec<String> = Vec::new();
    for _ in 0..order.len() {
        let now = Instant::now();
        if now >= deadline {
            break;
        }
        match rx.recv_timeout(deadline - now) {
            Ok((idx, _plat, Ok(tracks))) => {
                if !tracks.is_empty() {
                    let mut tracks = tracks;
                    tracks.truncate(limit as usize);
                    batches.push((idx, tracks));
                }
            }
            Ok((_, plat, Err(e))) => errors.push(format!("{}：{}", plat, e)),
            Err(_) => break,
        }
    }

    let cap = (limit as usize).saturating_mul(order.len()).clamp(15, 30);
    let merged = aggregate_merge(batches, keyword, cap);
    if merged.is_empty() {
        if errors.is_empty() {
            return Err("聚合搜索超时：没有平台在限时内返回结果".into());
        }
        return Err(format!("全部平台搜索失败（{}）", errors.join("；")));
    }
    Ok(merged)
}

fn search_single(cfg: &MusicConfig, kw: &str) -> Result<Vec<Track>, String> {
    if cfg.mode_norm() == "direct" {
        if !is_valid_http_url(&cfg.direct_url) {
            return Err("直链模式下请填写有效的音频直链".into());
        }
        return Ok(vec![Track {
            id: "direct".into(),
            name: kw.to_string(),
            source: "direct".into(),
            url: cfg.direct_url.trim().to_string(),
            ..Track::default()
        }]);
    }
    if cfg.mode_norm() == "lx_script" {
        if cfg.script_file.trim().is_empty() {
            return Err("JS 脚本音源未配置脚本文件".into());
        }
        return search_builtin(cfg, kw);
    }
    if cfg.mode_norm() == "lx_source" {
        if !is_valid_http_url(&cfg.base) {
            return Err("自定义源服务地址无效".into());
        }
        return search_builtin(cfg, kw);
    }
    if !is_valid_http_url(&cfg.base) {
        return Err("没有配置有效的音乐源地址".into());
    }
    let url = cfg.search_url(kw);
    let headers = cfg.headers();
    let resp = http::get(&url, &headers, cfg.timeout_ms)?;
    if resp.status != 200 {
        return Err(format!("音乐源返回 HTTP {}", resp.status));
    }
    parse_search_with_source(&resp.text(), cfg.concrete_source_norm())
}

fn quality_candidates(preferred: &str) -> Vec<&'static str> {
    let pref = match normalize_quality_code(preferred) {
        Some(q) => q,
        None => "320k",
    };
    let mut out = vec![pref];
    for fallback in ["320k", "128k"] {
        if !out.contains(&fallback) {
            out.push(fallback);
        }
    }
    out
}

fn is_mock_example_host(url: &str) -> bool {
    let host = url_host(url).to_ascii_lowercase();
    host == "example.com" || host.ends_with(".example.com")
}

/// 校验并跟踪跳转，确认链接返回真实音频而非失效链接/HTML/501。
///
/// 只用来挡「假直链」（HTML/JSON 页面、明确的 4xx/5xx），**不能**因为探测慢就把
/// 能播的链接判死：手机网络 + 跨省 CDN 常见 3~6s，旧实现 2.8s 超时会把可播链接
/// 误判成「无法播放」。探测超时/连不上 → 视为未验证，交给播放器判定。
fn verify_audio_url_if_needed(url: &str) -> Result<String, String> {
    let u = url.trim();
    if !is_valid_http_url(u) {
        return Err("返回的播放地址不是有效的 http 链接".into());
    }
    if cfg!(test) && is_mock_example_host(u) {
        return Ok(u.to_string());
    }
    let (status, ctype, final_url) = match http::probe_audio_url(u, 6000) {
        Ok(v) => v,
        Err(_) => return Ok(u.to_string()),
    };
    if status == 404 || status == 410 || status == 403 || status >= 500 {
        return Err(format!("音频直链返回 HTTP {}", status));
    }
    if ctype.starts_with("text/html")
        || ctype.starts_with("application/json")
        || ctype.starts_with("text/plain")
        || ctype.starts_with("application/xml")
    {
        return Err(format!("音频直链返回非音频内容（{}）", ctype));
    }
    Ok(final_url)
}

fn resolve_single(cfg: &MusicConfig, track: &Track) -> Result<String, String> {
    // 已自带有效播放直链（如家庭绘本馆 / 支持搜索返直链的服务）直接返回
    if !track.url.trim().is_empty() && is_valid_http_url(&track.url) {
        return Ok(track.url.trim().to_string());
    }
    if cfg.mode_norm() == "lx_script" {
        if cfg.script_file.trim().is_empty() {
            return Err("JS 脚本音源未配置脚本文件".into());
        }
        let Some(resolver) = current_script_resolver() else {
            return Err("JS 音源运行时引擎尚未就绪".into());
        };
        let src = if track.source.trim().is_empty() {
            cfg.concrete_source_norm()
        } else {
            track.source.trim()
        };
        let mut last_err = "JS 脚本未返回可播地址".to_string();
        for q in quality_candidates(cfg.quality_norm()) {
            match resolver(cfg.script_file.trim(), src, track, q, cfg.timeout_ms) {
                Ok(raw_url) => match verify_audio_url_if_needed(&raw_url) {
                    Ok(valid) => return Ok(valid),
                    Err(ve) => last_err = ve,
                },
                Err(e) => {
                    let stop = is_script_non_retryable_err(&e);
                    last_err = e;
                    if stop {
                        break;
                    }
                }
            }
        }
        return Err(last_err);
    }
    if cfg.mode_norm() == "direct"
        || (cfg.base.trim().is_empty() && !cfg.direct_url.trim().is_empty())
    {
        let u = cfg.direct_url.trim();
        return if is_valid_http_url(u) {
            Ok(u.to_string())
        } else {
            Err("直链模式下请填写有效的音频直链".into())
        };
    }
    if !is_valid_http_url(&cfg.base) {
        return Err("没有配置有效的音乐源地址".into());
    }
    if track.id.is_empty() {
        return Err("这首歌没有 id，无法取流".into());
    }
    let headers = cfg.headers();
    let qualities = quality_candidates(cfg.quality_norm());
    let mut last_err = "取流失败".to_string();
    for (qi, q) in qualities.iter().enumerate() {
        let mut q_cfg = cfg.clone();
        q_cfg.quality = (*q).to_string();
        let resp = http::get(&q_cfg.url_url(&track.id, &track.source), &headers, cfg.timeout_ms)?;
        if resp.status != 200 {
            last_err = format!("取流返回 HTTP {}", resp.status);
            // 遇到 501 / 404 时继续降级音质（例如 flac 降 320k / 128k），其余错误直接交由上层换源
            if (resp.status == 501 || resp.status == 404 || resp.status == 400)
                && qi + 1 < qualities.len()
            {
                continue;
            }
            return Err(last_err);
        }
        match parse_url(&resp.text()) {
            Ok(raw_url) => match verify_audio_url_if_needed(&raw_url) {
                Ok(valid) => return Ok(valid),
                Err(ve) => {
                    last_err = ve;
                    if qi + 1 < qualities.len() {
                        continue;
                    }
                    return Err(last_err);
                }
            },
            Err(e) => {
                last_err = e;
                let low = last_err.to_ascii_lowercase();
                if (low.contains("501") || low.contains("音质") || low.contains("quality"))
                    && qi + 1 < qualities.len()
                {
                    continue;
                }
                return Err(last_err);
            }
        }
    }
    Err(last_err)
}

fn is_script_non_retryable_err(err: &str) -> bool {
    err.contains("授权")
        || err.contains("需更新")
        || err.contains("APP_UPGRADE_REQUIRED")
        || err.contains("AUTH_CREDENTIALS_REJECTED")
        || err.contains("未通过 lx.on")
        || err.contains("未找到有效")
        || err.contains("超时")
        || err.contains("尚未就绪")
        || err.contains("未配置脚本")
        || err.contains("HTTP 401")
        || err.contains("HTTP 403")
}

fn is_source_fatal_err(err: &str) -> bool {
    err.contains("HTTP 401")
        || err.contains("授权")
        || err.contains("需更新")
        || err.contains("APP_UPGRADE_REQUIRED")
        || err.contains("AUTH_CREDENTIALS_REJECTED")
        || err.contains("没有配置有效")
        || err.contains("服务地址无效")
        || err.contains("运行时引擎尚未就绪")
        || err.contains("未配置脚本文件")
}

fn norm_match_token(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut in_paren = false;
    for ch in s.chars() {
        if matches!(ch, '(' | '（' | '[' | '【') {
            in_paren = true;
            continue;
        }
        if matches!(ch, ')' | '）' | ']' | '】') {
            in_paren = false;
            continue;
        }
        if in_paren {
            continue;
        }
        if ch.is_alphanumeric() || !ch.is_ascii() {
            for lc in ch.to_lowercase() {
                out.push(lc);
            }
        }
    }
    out
}

/// 计算跨平台换源候选曲目的相似度分数（> 0 表示可替代，`>= 60` 认为可靠匹配）。
pub fn score_alt_track(orig: &Track, cand: &Track) -> i32 {
    let on = norm_match_token(&orig.name);
    let cn = norm_match_token(&cand.name);
    if on.is_empty() || cn.is_empty() {
        return -100;
    }
    let mut score = if on == cn {
        100
    } else if cn.contains(&on) || on.contains(&cn) {
        55
    } else {
        return -100;
    };

    let oa = norm_match_token(&orig.artist);
    let ca = norm_match_token(&cand.artist);
    if !oa.is_empty() && !ca.is_empty() {
        if oa == ca {
            score += 40;
        } else if ca.contains(&oa) || oa.contains(&ca) {
            score += 25;
        } else {
            let first_oa = orig
                .artist
                .split(&['/', '、', ','][..])
                .next()
                .map(norm_match_token)
                .unwrap_or_default();
            if !first_oa.is_empty() && ca.contains(&first_oa) {
                score += 20;
            } else {
                score -= 45;
            }
        }
    }
    score
}

fn resolve_alt_platform(
    sources: &[MusicSource],
    cfg: &MusicConfig,
    orig: &Track,
) -> Option<(String, String, String)> {
    let kw = format!("{} {}", orig.name.trim(), orig.artist.trim())
        .trim()
        .to_string();
    if kw.is_empty() {
        return None;
    }
    let timeout_ms = cfg.timeout_ms.min(6000);
    for plat in ["kw", "tx", "wy", "mg", "kg"] {
        if !orig.source.trim().is_empty() && orig.source.trim().eq_ignore_ascii_case(plat) {
            continue;
        }
        if !cfg.platforms.is_empty() && !cfg.platforms.iter().any(|p| p == plat) {
            continue;
        }
        let Ok(cands) = search_builtin_for_platform(plat, &kw, 5, timeout_ms) else {
            continue;
        };
        let mut ranked: Vec<(i32, Track)> = cands
            .into_iter()
            .map(|t| (score_alt_track(orig, &t), t))
            .filter(|(sc, _)| *sc >= 60)
            .collect();
        ranked.sort_by(|a, b| b.0.cmp(&a.0));
        for (_, cand) in ranked.into_iter().take(2) {
            for src in sources {
                if !src.platforms.is_empty() && !src.platforms.iter().any(|p| p == plat) {
                    continue;
                }
                let sc = src.to_single_config(cfg);
                if let Ok(url) = resolve_single(&sc, &cand) {
                    return Some((url, src.id.clone(), src.display_name()));
                }
            }
        }
    }
    None
}

fn search_and_resolve_single(
    cfg: &MusicConfig,
    kw: &str,
) -> Result<(Track, String, Vec<Track>), String> {
    if cfg.mode_norm() == "lx_script" {
        let tracks = search_builtin(cfg, kw)?;
        let mut last_err = "没有可播放的歌曲链接".to_string();
        for track in tracks.iter().take(6) {
            match resolve_single(cfg, track) {
                Ok(url) => {
                    let mut resolved = track.clone();
                    resolved.url = url.clone();
                    return Ok((resolved, url, tracks));
                }
                Err(e) => {
                    let fatal = is_source_fatal_err(&e);
                    last_err = e;
                    if fatal {
                        return Err(last_err);
                    }
                }
            }
        }
        return Err(last_err);
    }
    let tracks = search_single(cfg, kw)?;
    let mut last_err = "没有可播放的歌曲链接".to_string();
    for track in tracks.iter().take(5) {
        match resolve_single(cfg, track) {
            Ok(url) => {
                let mut resolved = track.clone();
                resolved.url = url.clone();
                return Ok((resolved, url, tracks));
            }
            Err(e) => {
                let fatal = is_source_fatal_err(&e);
                last_err = e;
                if fatal {
                    break;
                }
            }
        }
    }
    Err(last_err)
}

/// 搜索（启用多源故障切换，返回 `(tracks, used_source_id, used_source_name, switched)`）。
pub fn search_with_failover(
    cfg: &MusicConfig,
    keyword: &str,
) -> Result<(Vec<Track>, String, String, bool), String> {
    let kw = keyword.trim();
    if kw.is_empty() {
        return Err("搜索关键词为空".into());
    }
    let sources = cfg.effective_sources();
    if sources.is_empty() {
        return Err("没有可用的音乐源，请先导入或配置音源地址".into());
    }
    let mut errors = Vec::new();
    for (idx, src) in sources.iter().enumerate() {
        let sc = src.to_single_config(cfg);
        match search_single(&sc, kw) {
            Ok(tracks) => return Ok((tracks, src.id.clone(), src.display_name(), idx > 0)),
            Err(e) => errors.push(format!("{}：{}", src.display_name_with_mode(), e)),
        }
    }
    Err(format!("全部 {} 个音源均失败（{}）", sources.len(), errors.join("；")))
}

/// 取流（启用多源故障切换，返回 `(url, used_source_id, used_source_name, switched)`）。
pub fn resolve_with_failover(
    cfg: &MusicConfig,
    track: &Track,
) -> Result<(String, String, String, bool), String> {
    if !track.url.trim().is_empty() && is_valid_http_url(&track.url) {
        return Ok((
            track.url.trim().to_string(),
            cfg.active_source_id.clone(),
            cfg.source_name.clone(),
            false,
        ));
    }
    let sources = cfg.effective_sources();
    if sources.is_empty() {
        return Err("没有可用的音乐源，请先导入或配置音源地址".into());
    }
    let mut errors = Vec::new();
    let mut retryable_sources = Vec::new();
    for (idx, src) in sources.iter().enumerate() {
        let sc = src.to_single_config(cfg);
        match resolve_single(&sc, track) {
            Ok(url) => return Ok((url, src.id.clone(), src.display_name(), idx > 0)),
            Err(e) => {
                if !is_source_fatal_err(&e) {
                    retryable_sources.push(src.clone());
                }
                errors.push(format!("{}：{}", src.display_name_with_mode(), e));
            }
        }
    }
    // 洛雪 findMusic 风格：仅对非致命错误音源跨平台重试，避免对已过期/未授权脚本重复空等
    if !retryable_sources.is_empty() {
        if let Some((url, used_id, used_name)) = resolve_alt_platform(&retryable_sources, cfg, track) {
            return Ok((url, used_id, used_name, true));
        }
    }
    Err(format!("全部 {} 个音源取流失败（{}）", sources.len(), errors.join("；")))
}

/// 搜索并取流（启用多源自动切换）。
pub fn search_and_resolve_with_failover(
    cfg: &MusicConfig,
    keyword: &str,
) -> Result<FailoverPlay, String> {
    let kw = keyword.trim();
    if kw.is_empty() {
        return Err("搜索关键词为空".into());
    }
    let sources = cfg.effective_sources();
    if sources.is_empty() {
        return Err("没有可用的音乐源，请先导入或配置音源地址".into());
    }
    let mut errors = Vec::new();
    for (idx, src) in sources.iter().enumerate() {
        let sc = src.to_single_config(cfg);
        match search_and_resolve_single(&sc, kw) {
            Ok((track, url, tracks)) => {
                return Ok(FailoverPlay {
                    track,
                    url,
                    tracks,
                    used_source_id: src.id.clone(),
                    used_source_name: src.display_name(),
                    switched: idx > 0,
                });
            }
            Err(e) => errors.push(format!("{}：{}", src.display_name_with_mode(), e)),
        }
    }
    Err(format!("全部 {} 个音源均失败（{}）", sources.len(), errors.join("；")))
}

/// 测试单个音源连通性与取流是否可用。
pub fn test_source(cfg: &MusicConfig, source_id: &str) -> Result<String, String> {
    let target = if !source_id.trim().is_empty() {
        cfg.sources
            .iter()
            .find(|s| s.id == source_id.trim())
            .cloned()
            .ok_or_else(|| "未找到要测试的音源".to_string())?
    } else if !cfg.sources.is_empty() {
        cfg.sources
            .iter()
            .find(|s| s.id == cfg.active_source_id)
            .cloned()
            .unwrap_or_else(|| cfg.sources[0].clone())
    } else {
        cfg.legacy_as_source()
            .ok_or_else(|| "当前没有已配置的音源".to_string())?
    };

    if !target.is_ready() {
        return Err(format!("音源「{}」的地址无效", target.display_name()));
    }
    let started = Instant::now();
    let mut sc = target.to_single_config(cfg);
    sc.timeout_ms = sc.timeout_ms.min(10_000);
    if sc.mode_norm() == "direct" {
        let resp = http::get(&sc.direct_url, &[], sc.timeout_ms)?;
        let ms = started.elapsed().as_millis();
        if resp.status >= 400 {
            return Err(format!("直链返回 HTTP {}", resp.status));
        }
        return Ok(format!("{} 直链连通正常（HTTP {}，{} ms）", target.display_name(), resp.status, ms));
    }
    let (track, _url, _tracks) = search_and_resolve_single(&sc, "晴天")?;
    let ms = started.elapsed().as_millis();
    Ok(format!("{} 可用（{} ms，试取《{}》成功）", target.display_name(), ms, track.display()))
}

/// 搜索（同步，调用方应在工作线程；自动走多源故障切换）。
pub fn search(cfg: &MusicConfig, keyword: &str) -> Result<Vec<Track>, String> {
    search_with_failover(cfg, keyword).map(|(tracks, _, _, _)| tracks)
}

/// 取播放地址（自动走多源故障切换）。
pub fn resolve(cfg: &MusicConfig, track: &Track) -> Result<String, String> {
    resolve_with_failover(cfg, track).map(|(url, _, _, _)| url)
}

/// 搜索并自动尝试解析前 5 首可用歌曲，同时在多音源间自动故障切换。
pub fn search_and_resolve(
    cfg: &MusicConfig,
    keyword: &str,
) -> Result<(Track, String, Vec<Track>), String> {
    search_and_resolve_with_failover(cfg, keyword).map(|r| (r.track, r.url, r.tracks))
}

fn pick_u64(v: &Value, keys: &[&str]) -> u64 {
    for k in keys {
        if let Some(x) = v.get(*k) {
            if let Some(n) = x.as_u64() {
                return n;
            }
            if let Some(n) = x.as_i64() {
                if n >= 0 {
                    return n as u64;
                }
            }
            if let Some(s) = x.as_str() {
                if let Ok(n) = s.trim().parse::<u64>() {
                    return n;
                }
            }
        }
    }
    0
}

/// 将酷我搜索返回的单引号伪 JSON 转为合法双引号 JSON。
pub fn normalize_kw_loose_json(raw: &str) -> String {
    let trimmed = strip_jsonp(raw);
    let mut out = String::with_capacity(trimmed.len() + 16);
    let mut chars = trimmed.chars().peekable();
    let mut in_single = false;
    let mut in_double = false;
    while let Some(c) = chars.next() {
        if in_single {
            if c == '\\' {
                if let Some(&nc) = chars.peek() {
                    chars.next();
                    if nc == '\'' {
                        out.push('\'');
                    } else if nc == '"' {
                        out.push_str("\\\"");
                    } else {
                        out.push('\\');
                        out.push(nc);
                    }
                } else {
                    out.push_str("\\\\");
                }
            } else if c == '\'' {
                in_single = false;
                out.push('"');
            } else if c == '"' {
                out.push_str("\\\"");
            } else {
                out.push(c);
            }
        } else if in_double {
            out.push(c);
            if c == '\\' {
                if let Some(nc) = chars.next() {
                    out.push(nc);
                }
            } else if c == '"' {
                in_double = false;
            }
        } else if c == '\'' {
            in_single = true;
            out.push('"');
        } else if c == '"' {
            in_double = true;
            out.push('"');
        } else {
            out.push(c);
        }
    }
    out
}

/// 清洗模糊歌单搜索词（去掉口语寒暄与"关于/适合/歌单"等虚词，保留核心主题）。
pub fn normalize_playlist_query(raw: &str) -> String {
    let trim_punct = |s: &str| {
        s.trim()
            .trim_matches(|c: char| {
                c.is_whitespace()
                    || matches!(
                        c,
                        '？' | '?' | '。' | '！' | '!' | '，' | ',' | '、' | '"' | '\'' | '“'
                            | '”' | '‘' | '’' | '《' | '》' | '：' | ':'
                    )
            })
            .trim()
            .to_string()
    };
    let mut s = trim_punct(raw);
    if s.is_empty() {
        return String::new();
    }
    let prefixes = [
        "你能帮我", "可以帮我", "能不能", "你可以", "请帮我", "帮我", "请你", "给我",
        "我想", "我要", "我要搜", "搜一下", "搜一个", "搜几个", "搜一搜", "搜索", "找一下",
        "找一个", "找几个", "查找", "推荐几个", "推荐一个", "推荐", "有没有", "有没有关于",
        "随机播放", "顺序播放", "列表循环", "单曲循环", "随机", "顺序",
        "来一个", "来几个", "来个", "放一个", "放个", "播放一个", "播放", "听一下", "想听",
        "关于", "有关", "适合", "一个", "几个", "一些", "一张", "一份", "的",
        "搜", "找", "查", "请", "听", "放",
    ];
    let suffixes = [
        "的播放列表", "的音乐列表", "的歌单", "播放列表", "音乐列表", "歌单", "曲单",
        "时候听的", "的音乐", "的歌曲", "的歌", "吧", "呢", "吗", "啊", "呀", "的",
    ];
    loop {
        let before = s.clone();
        s = trim_punct(&s);
        for p in prefixes {
            if let Some(rest) = s.strip_prefix(p) {
                let r = trim_punct(rest);
                if !r.is_empty() {
                    s = r;
                    break;
                }
            }
        }
        for sf in suffixes {
            if let Some(rest) = s.strip_suffix(sf) {
                let r = trim_punct(rest);
                if !r.is_empty() {
                    s = r;
                    break;
                }
            }
        }
        s = trim_punct(&s);
        if s == before {
            break;
        }
    }
    // 去掉中间残留的结构虚词，如 "睡前 关于 适合"
    for noise in ["关于", "适合", "的时候听", "时候听", "的时候", "歌单", "播放列表"] {
        let replaced = s.replace(noise, " ");
        let compacted: String = replaced.split_whitespace().collect::<Vec<_>>().join(" ");
        if !compacted.is_empty() {
            s = compacted;
        }
    }
    let final_s = trim_punct(&s);
    if final_s.is_empty() {
        trim_punct(raw)
    } else {
        final_s
    }
}

/// 基于场景/情绪同义词与分词，生成歌单模糊搜索候选词列表（主关键词优先）。
pub fn expand_playlist_keywords(clean_kw: &str) -> Vec<String> {
    let base = clean_kw.trim().to_string();
    if base.is_empty() {
        return Vec::new();
    }
    let mut out: Vec<String> = vec![base.clone()];
    let push_unique = |list: &mut Vec<String>, item: &str| {
        let t = item.trim();
        if !t.is_empty() && !list.iter().any(|x| x.eq_ignore_ascii_case(t)) {
            list.push(t.to_string());
        }
    };

    const GROUPS: [(&[&str], &[&str]); 10] = [
        (&["睡前", "睡觉", "入睡", "失眠", "助眠", "催眠", "晚安", "哄睡"], &["睡前", "助眠", "轻音乐", "晚安"]),
        (&["学习", "自习", "看书", "读书", "作业", "背书", "考研", "复习"], &["学习", "专注", "纯音乐", "轻音乐"]),
        (&["工作", "办公", "敲代码", "编程", "写代码", "上班", "提神"], &["办公", "专注", "轻音乐", "提神"]),
        (&["运动", "跑步", "健身", "锻炼", "燃脂", "有氧", "骑行"], &["跑步", "健身", "动感", "运动"]),
        (&["开车", "自驾", "车载", "高速", "兜风", "路上"], &["车载", "开车", "兜风", "经典"]),
        (&["放松", "解压", "减压", "舒缓", "治愈", "休息", "下午茶", "咖啡"], &["治愈", "减压", "舒缓", "轻音乐"]),
        (&["伤感", "难过", "失恋", "深夜", "emo", "悲伤", "孤独"], &["伤感", "深夜", "治愈", "怀旧"]),
        (&["开心", "快乐", "欢快", "派对", "聚会", "兴奋"], &["快乐", "欢快", "热歌", "节奏"]),
        (&["宝宝", "儿童", "儿歌", "胎教", "摇篮曲", "小朋友", "童话"], &["儿歌", "宝宝", "哄睡", "摇篮曲"]),
        (&["怀旧", "老歌", "经典", "80后", "90后", "粤语", "港乐"], &["经典老歌", "怀旧", "粤语经典"]),
    ];

    let low = base.to_ascii_lowercase();
    for (triggers, syns) in GROUPS {
        if triggers.iter().any(|t| low.contains(&t.to_ascii_lowercase())) {
            for s in syns {
                push_unique(&mut out, s);
            }
        }
    }
    for tok in base.split_whitespace() {
        if tok.chars().count() >= 2 {
            push_unique(&mut out, tok);
        }
    }
    out
}

fn playlist_platform_order(cfg: &MusicConfig) -> Vec<&'static str> {
    const ALL: [&str; 4] = ["tx", "wy", "kw", "kg"];
    let allow = |p: &str| cfg.platforms.is_empty() || cfg.platforms.iter().any(|x| x == p);
    let pref = cfg.source_norm();
    let mut order = Vec::with_capacity(4);
    for p in ALL {
        if p == pref && allow(p) {
            order.push(p);
        }
    }
    for p in ALL {
        if !order.contains(&p) && allow(p) {
            order.push(p);
        }
    }
    if order.is_empty() {
        order.extend_from_slice(&ALL);
    }
    order
}

fn search_playlists_platform(
    src: &str,
    keyword: &str,
    limit: u32,
    timeout_ms: u64,
) -> Result<Vec<Playlist>, String> {
    let q = url_encode(keyword);
    let n = limit.clamp(1, 20);
    match src {
        "tx" => {
            let url = format!(
                "http://c.y.qq.com/soso/fcgi-bin/client_music_search_songlist?page_no=0&num_per_page={}&format=json&query={}&remoteplace=txt.yqq.playlist&inCharset=utf8&outCharset=utf-8",
                n, q
            );
            let headers = vec![
                ("Referer", "http://y.qq.com/portal/search.html".to_string()),
                ("User-Agent", CHROME_UA.to_string()),
            ];
            let resp = http::get(&url, &headers, timeout_ms)
                .map_err(|e| format!("tx 歌单搜索失败：{}", e))?;
            if resp.status != 200 {
                return Err(format!("tx 歌单搜索返回 HTTP {}", resp.status));
            }
            let text = resp.text();
            let v: Value = serde_json::from_str(strip_jsonp(&text))
                .map_err(|e| format!("tx 歌单解析失败：{}", e))?;
            let arr = v
                .get("data")
                .and_then(|d| d.get("list"))
                .and_then(|x| x.as_array())
                .ok_or_else(|| "tx 没有返回歌单列表".to_string())?;
            let mut out = Vec::new();
            for item in arr {
                let Some(id) = pick(item, &["dissid", "tid"]) else {
                    continue;
                };
                let Some(name) = pick(item, &["dissname", "name", "title"]) else {
                    continue;
                };
                let author = item
                    .get("creator")
                    .and_then(|c| pick(c, &["name", "nickname"]))
                    .unwrap_or_default();
                let track_count = pick_u64(item, &["song_count", "songnum", "total"]) as u32;
                let play_count = pick_u64(item, &["listennum", "playcount"]);
                let desc = pick(item, &["introduction", "intro", "desc"]).unwrap_or_default();
                if track_count == 0 {
                    continue;
                }
                out.push(Playlist {
                    id,
                    name,
                    author,
                    source: "tx".into(),
                    track_count,
                    play_count,
                    desc,
                });
            }
            Ok(out)
        }
        "wy" => {
            let url = format!(
                "https://music.163.com/api/search/get/web?s={}&type=1000&limit={}&offset=0",
                q, n
            );
            let headers = vec![
                ("Referer", "https://music.163.com/".to_string()),
                ("User-Agent", CHROME_UA.to_string()),
            ];
            let resp = http::get(&url, &headers, timeout_ms)
                .map_err(|e| format!("wy 歌单搜索失败：{}", e))?;
            if resp.status != 200 {
                return Err(format!("wy 歌单搜索返回 HTTP {}", resp.status));
            }
            let text = resp.text();
            let v: Value = serde_json::from_str(strip_jsonp(&text))
                .map_err(|e| format!("wy 歌单解析失败：{}", e))?;
            let arr = v
                .get("result")
                .and_then(|r| r.get("playlists"))
                .and_then(|x| x.as_array())
                .ok_or_else(|| "wy 没有返回歌单列表".to_string())?;
            let mut out = Vec::new();
            for item in arr {
                let Some(id) = pick(item, &["id"]) else {
                    continue;
                };
                let Some(name) = pick(item, &["name"]) else {
                    continue;
                };
                let author = item
                    .get("creator")
                    .and_then(|c| pick(c, &["nickname", "name"]))
                    .unwrap_or_default();
                let track_count = pick_u64(item, &["trackCount"]) as u32;
                let play_count = pick_u64(item, &["playCount"]);
                let desc = pick(item, &["description"]).unwrap_or_default();
                if track_count == 0 {
                    continue;
                }
                out.push(Playlist {
                    id,
                    name,
                    author,
                    source: "wy".into(),
                    track_count,
                    play_count,
                    desc,
                });
            }
            Ok(out)
        }
        "kw" => {
            let url = format!(
                "http://search.kuwo.cn/r.s?all={}&pn=0&rn={}&rformat=json&encoding=utf8&ver=mbox&vipver=MUSIC_8.7.7.0_BCS37&plat=pc&devid=28156413&ft=playlist&pay=0&needliveshow=0",
                q, n
            );
            let headers = vec![
                ("Referer", "http://kuwo.cn/".to_string()),
                ("User-Agent", CHROME_UA.to_string()),
            ];
            let resp = http::get(&url, &headers, timeout_ms)
                .map_err(|e| format!("kw 歌单搜索失败：{}", e))?;
            if resp.status != 200 {
                return Err(format!("kw 歌单搜索返回 HTTP {}", resp.status));
            }
            let normalized = normalize_kw_loose_json(&resp.text());
            let v: Value = serde_json::from_str(&normalized)
                .map_err(|e| format!("kw 歌单解析失败：{}", e))?;
            let arr = v
                .get("abslist")
                .and_then(|x| x.as_array())
                .ok_or_else(|| "kw 没有返回歌单列表".to_string())?;
            let mut out = Vec::new();
            for item in arr {
                let Some(id) = pick(item, &["playlistid", "DC_TARGETID"]) else {
                    continue;
                };
                let Some(name) = pick(item, &["name"]) else {
                    continue;
                };
                let author = pick(item, &["nickname"]).unwrap_or_default();
                let track_count = pick_u64(item, &["songnum"]) as u32;
                let play_count = pick_u64(item, &["playcnt"]);
                let desc = pick(item, &["intro"]).unwrap_or_default();
                if track_count == 0 {
                    continue;
                }
                out.push(Playlist {
                    id,
                    name,
                    author,
                    source: "kw".into(),
                    track_count,
                    play_count,
                    desc,
                });
            }
            Ok(out)
        }
        "kg" => {
            let url = format!(
                "http://mobilecdnbj.kugou.com/api/v3/search/special?keyword={}&page=1&pagesize={}&showtype=1",
                q, n
            );
            let headers = vec![
                ("Referer", "https://www.kugou.com/".to_string()),
                ("User-Agent", CHROME_UA.to_string()),
            ];
            let resp = http::get(&url, &headers, timeout_ms)
                .map_err(|e| format!("kg 歌单搜索失败：{}", e))?;
            if resp.status != 200 {
                return Err(format!("kg 歌单搜索返回 HTTP {}", resp.status));
            }
            let v: Value = serde_json::from_str(strip_jsonp(&resp.text()))
                .map_err(|e| format!("kg 歌单解析失败：{}", e))?;
            let arr = v
                .get("data")
                .and_then(|d| d.get("info"))
                .and_then(|x| x.as_array())
                .ok_or_else(|| "kg 没有返回歌单列表".to_string())?;
            let mut out = Vec::new();
            for item in arr {
                let Some(id) = pick(item, &["specialid"]) else {
                    continue;
                };
                let Some(name) = pick(item, &["specialname", "name"]) else {
                    continue;
                };
                let author = pick(item, &["nickname", "singername"]).unwrap_or_default();
                let track_count = pick_u64(item, &["songcount"]) as u32;
                let play_count = pick_u64(item, &["playcount"]);
                let desc = pick(item, &["intro"]).unwrap_or_default();
                if track_count == 0 {
                    continue;
                }
                out.push(Playlist {
                    id,
                    name,
                    author,
                    source: "kg".into(),
                    track_count,
                    play_count,
                    desc,
                });
            }
            Ok(out)
        }
        _ => Err(format!("不支持歌单搜索的平台：{}", src)),
    }
}

fn char_overlap_ratio(query: &str, text: &str) -> f64 {
    let q_chars: Vec<char> = norm_match_token(query).chars().collect();
    if q_chars.is_empty() {
        return 0.0;
    }
    let t_norm = norm_match_token(text);
    let hits = q_chars.iter().filter(|c| t_norm.contains(**c)).count();
    hits as f64 / q_chars.len() as f64
}

/// 合并、去重并按关键词模糊相关性 + 热度排序歌单结果。
pub fn merge_rank_playlists(items: Vec<Playlist>, query: &str, limit: usize) -> Vec<Playlist> {
    let cap = limit.clamp(1, 20);
    let clean_q = normalize_playlist_query(query);
    let q_norm = norm_match_token(&clean_q);
    let mut best_by_key: HashMap<String, Playlist> = HashMap::new();
    let mut key_order: Vec<String> = Vec::new();
    for p in items {
        if p.id.trim().is_empty() || p.name.trim().is_empty() || p.track_count == 0 {
            continue;
        }
        let title_norm = norm_match_token(&p.name);
        let dedup_key = if title_norm.is_empty() {
            format!("{}|{}", p.source.trim().to_ascii_lowercase(), p.id.trim())
        } else {
            title_norm
        };
        if let Some(existing) = best_by_key.get_mut(&dedup_key) {
            if p.play_count > existing.play_count
                || (p.play_count == existing.play_count && p.track_count > existing.track_count)
            {
                *existing = p;
            }
        } else {
            key_order.push(dedup_key.clone());
            best_by_key.insert(dedup_key, p);
        }
    }

    let mut scored: Vec<(i64, u64, usize, Playlist)> = Vec::new();
    for (order_idx, key) in key_order.into_iter().enumerate() {
        let Some(p) = best_by_key.remove(&key) else {
            continue;
        };
        let n_norm = norm_match_token(&p.name);
        let d_norm = norm_match_token(&p.desc);
        let mut sc = 0.0f64;
        if !q_norm.is_empty() {
            if n_norm.contains(&q_norm) {
                sc += 65.0;
            } else if d_norm.contains(&q_norm) {
                sc += 30.0;
            } else {
                let overlap = char_overlap_ratio(&clean_q, &p.name)
                    .max(char_overlap_ratio(&clean_q, &p.desc) * 0.7);
                let sim = similar_str(&clean_q, &p.name);
                sc += overlap * 35.0 + sim * 25.0;
            }
        }
        if p.track_count >= 5 {
            sc += 15.0;
        }
        if p.play_count > 0 {
            sc += ((p.play_count as f64 + 1.0).log10() * 4.5).min(30.0);
        }
        scored.push(((sc * 100.0).round() as i64, p.play_count, order_idx, p));
    }
    scored.sort_by(|a, b| {
        b.0.cmp(&a.0)
            .then_with(|| b.1.cmp(&a.1))
            .then_with(|| a.2.cmp(&b.2))
    });
    scored.into_iter().take(cap).map(|x| x.3).collect()
}

fn search_playlists_concurrent(
    platforms: &[&'static str],
    keyword: &str,
    per_limit: u32,
    timeout_ms: u64,
) -> (Vec<Playlist>, Vec<String>) {
    if platforms.is_empty() {
        return (Vec::new(), Vec::new());
    }
    let per_timeout = timeout_ms.clamp(2_500, 7_000);
    let total_timeout = per_timeout.saturating_add(1_200);
    let (tx, rx) = mpsc::channel();
    for &plat in platforms {
        let tx = tx.clone();
        let kw = keyword.to_string();
        std::thread::spawn(move || {
            let res = search_playlists_platform(plat, &kw, per_limit, per_timeout);
            let _ = tx.send((plat, res));
        });
    }
    drop(tx);

    let deadline = Instant::now() + Duration::from_millis(total_timeout);
    let mut items = Vec::new();
    let mut errors = Vec::new();
    for _ in 0..platforms.len() {
        let now = Instant::now();
        if now >= deadline {
            break;
        }
        match rx.recv_timeout(deadline - now) {
            Ok((_plat, Ok(list))) => items.extend(list),
            Ok((plat, Err(e))) => errors.push(format!("{}：{}", plat, e)),
            Err(_) => break,
        }
    }
    (items, errors)
}

/// 并发模糊搜索多平台歌单（自动清洗口语词并在结果不足时按场景同义词扩展）。
pub fn search_playlists_fuzzy(
    cfg: &MusicConfig,
    raw_query: &str,
    limit: usize,
) -> Result<Vec<Playlist>, String> {
    let cap = limit.clamp(1, 10);
    let cleaned = normalize_playlist_query(raw_query);
    if cleaned.is_empty() {
        return Err("请说出想搜索的歌单关键词，比如睡前、助眠、跑步或经典老歌".into());
    }
    let platforms = playlist_platform_order(cfg);
    let expanded = expand_playlist_keywords(&cleaned);
    let primary = &expanded[0];
    let (mut collected, mut errors) =
        search_playlists_concurrent(&platforms, primary, (cap as u32).max(5), cfg.timeout_ms);

    let mut ranked = merge_rank_playlists(collected.clone(), &cleaned, cap);
    if ranked.len() < cap && expanded.len() > 1 {
        let fb_plats: Vec<&'static str> = platforms.iter().copied().take(3).collect();
        for fb_kw in expanded.iter().skip(1).take(2) {
            let (more, errs) =
                search_playlists_concurrent(&fb_plats, fb_kw, (cap as u32).max(5), cfg.timeout_ms);
            collected.extend(more);
            errors.extend(errs);
            ranked = merge_rank_playlists(collected.clone(), &cleaned, cap);
            if ranked.len() >= cap {
                break;
            }
        }
    }

    if ranked.is_empty() {
        if errors.is_empty() {
            return Err(format!("没有找到和「{}」相关的歌单", cleaned));
        }
        return Err(format!("歌单搜索失败（{}）", errors.join("；")));
    }
    Ok(ranked)
}

fn parse_kg_special_tracks(body: &str, limit: usize) -> Result<Vec<Track>, String> {
    let v: Value = serde_json::from_str(strip_jsonp(body))
        .map_err(|e| format!("kg 歌单详情解析失败：{}", e))?;
    let arr = v
        .get("data")
        .and_then(|d| d.get("info"))
        .and_then(|x| x.as_array())
        .ok_or_else(|| "kg 歌单里没有歌曲".to_string())?;
    let mut out = Vec::new();
    for item in arr.iter().take(limit) {
        let hash = pick(item, &["hash", "FileHash"]).unwrap_or_default();
        if hash.is_empty() {
            continue;
        }
        let raw_title = pick(item, &["filename", "songname", "name"]).unwrap_or_default();
        let (artist, name) = if let Some((a, n)) = raw_title.split_once(" - ") {
            (clean_text(a), clean_text(n))
        } else {
            (pick_artist(item), clean_text(&raw_title))
        };
        if name.is_empty() {
            continue;
        }
        let mut quality_hashes = std::collections::BTreeMap::new();
        for (q, keys) in [
            ("128k", &["hash", "FileHash"][..]),
            ("320k", &["320hash", "HQFileHash"][..]),
            ("flac", &["sqhash", "SQFileHash"][..]),
        ] {
            if let Some(qh) = pick(item, keys) {
                if is_nonzero_hash(&qh) {
                    quality_hashes.insert(q.to_string(), qh);
                }
            }
        }
        out.push(Track {
            id: hash.clone(),
            name,
            artist,
            album: pick(item, &["remark", "album_name"]).unwrap_or_default(),
            source: "kg".into(),
            url: String::new(),
            interval: pick_interval(item),
            songmid: hash.clone(),
            song_id: hash.clone(),
            hash,
            copyright_id: String::new(),
            str_media_mid: String::new(),
            album_id: pick(item, &["album_id", "AlbumID"]).unwrap_or_default(),
            album_mid: String::new(),
            quality_hashes,
        });
    }
    if out.is_empty() {
        Err("kg 歌单没有有效曲目".into())
    } else {
        Ok(out)
    }
}

/// 按平台与歌单 ID 拉取歌单内歌曲列表（最多 `limit` 首）。
pub fn fetch_playlist_tracks(
    source: &str,
    playlist_id: &str,
    limit: u32,
    timeout_ms: u64,
) -> Result<Vec<Track>, String> {
    let pid = playlist_id.trim();
    if pid.is_empty() {
        return Err("歌单 ID 不能为空".into());
    }
    let lim = limit.clamp(1, 50) as usize;
    let src = normalize_source_code(source).unwrap_or(source);
    let timeout = timeout_ms.clamp(3_000, 12_000);
    match src {
        "tx" => {
            let url = format!(
                "https://c.y.qq.com/qzone/fcg-bin/fcg_ucc_getcdinfo_byids_cp.fcg?type=1&json=1&utf8=1&onlysong=0&new_format=1&disstid={}&loginUin=0&hostUin=0&format=json&inCharset=utf8&outCharset=utf-8&notice=0&platform=yqq.json&needNewCode=0",
                url_encode(pid)
            );
            let headers = vec![
                ("Referer", format!("https://y.qq.com/n/yqq/playsquare/{}.html", pid)),
                ("User-Agent", CHROME_UA.to_string()),
            ];
            if let Ok(resp) = http::get(&url, &headers, timeout) {
                if resp.status == 200 {
                    if let Ok(v) = serde_json::from_str::<Value>(strip_jsonp(&resp.text())) {
                        if let Some(arr) = v
                            .get("cdlist")
                            .and_then(|c| c.as_array())
                            .and_then(|c| c.first())
                            .and_then(|d| d.get("songlist"))
                            .and_then(|s| s.as_array())
                        {
                            let wrapped = serde_json::json!({ "songs": arr }).to_string();
                            if let Ok(mut tracks) = parse_search_with_source(&wrapped, "tx") {
                                tracks.truncate(lim);
                                if !tracks.is_empty() {
                                    return Ok(tracks);
                                }
                            }
                        }
                    }
                }
            }
            // 回落 QQ musicu 接口
            let disstid_num: u64 = pid
                .parse()
                .map_err(|_| "tx 歌单详情拉取失败".to_string())?;
            let body = serde_json::json!({
                "comm": { "cv": 4747474, "ct": 24, "format": "json", "inCharset": "utf-8", "outCharset": "utf-8", "uin": 0 },
                "req_0": {
                    "module": "music.srfDissInfo.aiDissInfo",
                    "method": "uniform_get_Dissinfo",
                    "param": { "disstid": disstid_num, "userinfo": 1, "tag": 1, "song_begin": 0, "song_num": lim }
                }
            });
            let body_bytes = serde_json::to_vec(&body).unwrap_or_default();
            let post_headers = vec![
                ("Referer", "https://y.qq.com/".to_string()),
                ("Content-Type", "application/json".to_string()),
                ("User-Agent", CHROME_UA.to_string()),
            ];
            let resp = http::post_json("https://u.y.qq.com/cgi-bin/musicu.fcg", &post_headers, &body_bytes, timeout)
                .map_err(|e| format!("tx 歌单详情失败：{}", e))?;
            let v: Value = serde_json::from_str(&resp.text())
                .map_err(|e| format!("tx 歌单详情解析失败：{}", e))?;
            let arr = v
                .get("req_0")
                .and_then(|r| r.get("data"))
                .and_then(|d| d.get("songlist"))
                .and_then(|s| s.as_array())
                .ok_or_else(|| "tx 歌单里没有歌曲".to_string())?;
            let wrapped = serde_json::json!({ "songs": arr }).to_string();
            let mut tracks = parse_search_with_source(&wrapped, "tx")?;
            tracks.truncate(lim);
            Ok(tracks)
        }
        "wy" => {
            let url = format!(
                "https://music.163.com/api/v6/playlist/detail?id={}&n={}",
                url_encode(pid),
                lim
            );
            let headers = vec![
                ("Referer", "https://music.163.com/".to_string()),
                ("User-Agent", CHROME_UA.to_string()),
            ];
            let resp = http::get(&url, &headers, timeout)
                .map_err(|e| format!("wy 歌单详情失败：{}", e))?;
            if resp.status != 200 {
                return Err(format!("wy 歌单详情返回 HTTP {}", resp.status));
            }
            let v: Value = serde_json::from_str(strip_jsonp(&resp.text()))
                .map_err(|e| format!("wy 歌单详情解析失败：{}", e))?;
            let arr = v
                .get("playlist")
                .and_then(|p| p.get("tracks"))
                .and_then(|s| s.as_array())
                .ok_or_else(|| "wy 歌单里没有歌曲".to_string())?;
            let wrapped = serde_json::json!({ "songs": arr }).to_string();
            let mut tracks = parse_search_with_source(&wrapped, "wy")?;
            tracks.truncate(lim);
            Ok(tracks)
        }
        "kw" => {
            let url = format!(
                "http://nplserver.kuwo.cn/pl.svc?op=getlistinfo&pid={}&pn=0&rn={}&encode=utf8&keyset=pl2012&identity=kuwo&pcmp4=1&vipver=MUSIC_9.0.5.0_W1&newver=1",
                url_encode(pid),
                lim
            );
            let headers = vec![
                ("Referer", "http://kuwo.cn/".to_string()),
                ("User-Agent", CHROME_UA.to_string()),
            ];
            let resp = http::get(&url, &headers, timeout)
                .map_err(|e| format!("kw 歌单详情失败：{}", e))?;
            if resp.status != 200 {
                return Err(format!("kw 歌单详情返回 HTTP {}", resp.status));
            }
            let v: Value = serde_json::from_str(strip_jsonp(&resp.text()))
                .map_err(|e| format!("kw 歌单详情解析失败：{}", e))?;
            let arr = v
                .get("musiclist")
                .and_then(|s| s.as_array())
                .ok_or_else(|| "kw 歌单里没有歌曲".to_string())?;
            let wrapped = serde_json::json!({ "songs": arr }).to_string();
            let mut tracks = parse_search_with_source(&wrapped, "kw")?;
            tracks.truncate(lim);
            Ok(tracks)
        }
        "kg" => {
            let url = format!(
                "http://mobilecdnbj.kugou.com/api/v3/special/song?specialid={}&page=1&pagesize={}&plat=2&version=9108",
                url_encode(pid),
                lim
            );
            let headers = vec![
                ("Referer", "https://www.kugou.com/".to_string()),
                ("User-Agent", CHROME_UA.to_string()),
            ];
            let resp = http::get(&url, &headers, timeout)
                .map_err(|e| format!("kg 歌单详情失败：{}", e))?;
            if resp.status != 200 {
                return Err(format!("kg 歌单详情返回 HTTP {}", resp.status));
            }
            parse_kg_special_tracks(&resp.text(), lim)
        }
        _ => Err(format!("不支持读取该平台歌单：{}", src)),
    }
}

/// 从缓存歌单列表按编号（1 起）或名称模糊匹配选中目标歌单。
pub fn match_cached_playlist(
    cache: &[Playlist],
    index: Option<u32>,
    query: &str,
) -> Option<Playlist> {
    if let Some(idx) = index {
        if idx >= 1 && (idx as usize) <= cache.len() {
            return Some(cache[(idx - 1) as usize].clone());
        }
    }
    let clean_q = normalize_playlist_query(query);
    let q_norm = norm_match_token(&clean_q);
    if q_norm.is_empty() || cache.is_empty() {
        return None;
    }
    let mut best: Option<(f64, &Playlist)> = None;
    for p in cache {
        let n_norm = norm_match_token(&p.name);
        let score = if n_norm == q_norm {
            1.5
        } else if n_norm.contains(&q_norm) || q_norm.contains(&n_norm) {
            1.1
        } else {
            similar_str(&clean_q, &p.name)
                .max(char_overlap_ratio(&clean_q, &p.name) * 0.85)
        };
        if score >= 0.45 && best.map(|(b, _)| score > b).unwrap_or(true) {
            best = Some((score, p));
        }
    }
    best.map(|(_, p)| p.clone())
}

/// 拉取歌单曲目并用现有多音源取流首播第一首可播歌曲（随机模式会随机挑起始曲目）。
pub fn play_playlist_with_failover(
    cfg: &MusicConfig,
    playlist: &Playlist,
    play_mode: &str,
) -> Result<PlaylistPlay, String> {
    let mode = normalize_play_mode(play_mode).unwrap_or("order").to_string();
    let mut tracks = fetch_playlist_tracks(&playlist.source, &playlist.id, 50, cfg.timeout_ms)?;
    if tracks.is_empty() {
        return Err(format!("歌单「{}」里没有可播放歌曲", playlist.name));
    }
    let n = tracks.len();
    let start = if mode == "shuffle" && n > 1 {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(1);
        (nanos as usize) % n
    } else {
        0
    };

    let tries = n.min(8);
    let mut last_err = "歌单内歌曲均无法解析播放地址".to_string();
    for offset in 0..tries {
        let idx = (start + offset) % n;
        match resolve_with_failover(cfg, &tracks[idx]) {
            Ok((url, used_id, used_name, switched)) => {
                tracks[idx].url = url.clone();
                let first = tracks[idx].clone();
                return Ok(PlaylistPlay {
                    playlist: playlist.clone(),
                    track: first,
                    url,
                    tracks,
                    play_mode: mode,
                    used_source_id: used_id,
                    used_source_name: used_name,
                    switched,
                });
            }
            Err(e) => {
                let fatal = is_source_fatal_err(&e);
                last_err = e;
                if fatal {
                    return Err(last_err);
                }
            }
        }
    }
    Err(last_err)
}

pub fn normalize_source_code(raw: &str) -> Option<&'static str> {
    match raw.trim().to_ascii_lowercase().as_str() {
        "all" | "聚合" | "全部" | "auto" => Some("all"),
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

fn source_from_json_obj(
    obj: &Value,
    root: &Value,
    defaults: &MusicConfig,
) -> Result<MusicSource, String> {
    let mut src = MusicSource::default();
    src.source = defaults.source_norm().to_string();
    src.quality = defaults.quality_norm().to_string();

    if let Some(id) = pick(obj, &["id"]) {
        src.id = id;
    }
    if let Some(name) = pick(obj, &["sourceName", "name", "title", "author", "description"])
        .or_else(|| pick(root, &["sourceName", "name", "title"]))
    {
        src.name = name;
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
        src.api_key = key;
    }
    if let Some(en) = obj.get("enabled").and_then(|x| x.as_bool()) {
        src.enabled = en;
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
        if !is_valid_http_url(d) {
            return Err("直链地址必须为有效的 http:// 或 https:// 链接".into());
        }
        src.direct_url = d.clone();
    }
    if let Some(ep) = &endpoint {
        if explicit_mode.as_deref() == Some("direct")
            || (explicit_direct.is_none() && is_direct_audio_url(ep))
        {
            if !is_valid_http_url(ep) {
                return Err("音频直链必须为有效的 http:// 或 https:// 链接".into());
            }
            src.direct_url = ep.clone();
            src.mode = "direct".into();
        } else {
            let (base, sp, up) = split_endpoint_url(ep);
            if !is_valid_http_url(&base) {
                return Err(format!("音乐源地址无效（{}），必须包含完整的协议与域名/IP", base));
            }
            src.base = base;
            if let Some(s) = sp {
                src.search_path = s;
            }
            if let Some(u) = up {
                src.url_path = u;
            }
        }
    }
    if let Some(sp) = explicit_search {
        src.search_path = sp;
    }
    if let Some(up) = explicit_url {
        src.url_path = up;
    }
    if let Some(s) = pick(obj, &["source", "platform", "defaultSource"])
        .and_then(|s| normalize_source_code(&s).map(|x| x.to_string()))
    {
        src.source = s;
    } else if let Some(srcs) = obj.get("sources") {
        if let Some(map) = srcs.as_object() {
            if let Some(k) = ["kw", "wy", "tx", "kg", "mg"]
                .iter()
                .find(|k| map.contains_key(**k))
            {
                src.source = (*k).to_string();
            }
        } else if let Some(arr) = srcs.as_array() {
            if let Some(found) = arr
                .iter()
                .filter_map(|x| x.as_str())
                .find_map(normalize_source_code)
            {
                src.source = found.to_string();
            }
        }
    }
    if let Some(q) = pick(obj, &["quality", "br", "bitrate"])
        .and_then(|x| normalize_quality_code(&x).map(|s| s.to_string()))
    {
        src.quality = q;
    }

    if let Some(m) = explicit_mode {
        src.mode = match m.trim().to_ascii_lowercase().as_str() {
            "direct" => "direct".into(),
            "lx_api" | "api" => "lx_api".into(),
            _ => "lx_source".into(),
        };
    } else if !src.direct_url.trim().is_empty() && src.base.trim().is_empty() {
        src.mode = "direct".into();
    } else if obj.get("searchPath").is_some()
        || obj.get("search_path").is_some()
        || obj.get("searchUrl").is_some()
        || !src.search_path.starts_with(DEFAULT_SEARCH_PATH)
    {
        src.mode = "lx_api".into();
    } else if !src.base.trim().is_empty() {
        src.mode = "lx_source".into();
    }

    if !src.is_ready() {
        return Err("JSON 中未包含有效接口地址（如 apiUrl / base / url）".into());
    }
    Ok(src)
}

fn collect_json_source_objs<'a>(root: &'a Value) -> Vec<&'a Value> {
    if let Some(arr) = root.as_array() {
        return arr.iter().filter(|x| x.is_object()).collect();
    }
    if root.is_object() {
        if let Some(arr) = root.get("sources").and_then(|x| x.as_array()) {
            let objs: Vec<&Value> = arr.iter().filter(|x| x.is_object()).collect();
            if !objs.is_empty() {
                return objs;
            }
        }
        for wrap in ["music", "config", "data"] {
            if let Some(sub) = root.get(wrap) {
                if let Some(arr) = sub.as_array() {
                    let objs: Vec<&Value> = arr.iter().filter(|x| x.is_object()).collect();
                    if !objs.is_empty() {
                        return objs;
                    }
                }
                if let Some(arr) = sub.get("sources").and_then(|x| x.as_array()) {
                    let objs: Vec<&Value> = arr.iter().filter(|x| x.is_object()).collect();
                    if !objs.is_empty() {
                        return objs;
                    }
                }
                if sub.is_object() {
                    let endpoint_keys = [
                        "base", "baseUrl", "base_url", "api", "apiUrl", "api_url", "server", "host",
                        "endpoint", "url", "directUrl", "direct_url",
                    ];
                    if pick(sub, &endpoint_keys).is_some() {
                        return vec![sub];
                    }
                }
            }
        }
        return vec![root];
    }
    Vec::new()
}

fn extract_jsdoc_tag(raw: &str, tag: &str) -> Option<String> {
    let needle = format!("@{}", tag);
    for line in raw.lines() {
        let Some(pos) = line.find(&needle) else {
            continue;
        };
        let after = &line[pos + needle.len()..];
        let trimmed = after
            .trim_start_matches(|c: char| c.is_whitespace() || c == ':' || c == '：')
            .trim_end_matches("*/")
            .trim();
        if !trimmed.is_empty() {
            return Some(trimmed.to_string());
        }
    }
    None
}

fn strip_js_comments(raw: &str) -> String {
    let chars: Vec<char> = raw.chars().collect();
    let mut out = String::with_capacity(raw.len());
    let mut i = 0;
    let n = chars.len();
    #[derive(Copy, Clone, PartialEq)]
    enum Mode {
        Normal,
        Single,
        Double,
        Backtick,
        LineComment,
        BlockComment,
    }
    let mut mode = Mode::Normal;
    while i < n {
        let c = chars[i];
        let next = if i + 1 < n { Some(chars[i + 1]) } else { None };
        match mode {
            Mode::Normal => {
                if c == '/' && next == Some('/') {
                    mode = Mode::LineComment;
                    i += 2;
                    continue;
                }
                if c == '/' && next == Some('*') {
                    mode = Mode::BlockComment;
                    i += 2;
                    continue;
                }
                match c {
                    '\'' => mode = Mode::Single,
                    '"' => mode = Mode::Double,
                    '`' => mode = Mode::Backtick,
                    _ => {}
                }
                out.push(c);
            }
            Mode::Single => {
                out.push(c);
                if c == '\\' && next.is_some() {
                    out.push(next.unwrap());
                    i += 2;
                    continue;
                }
                if c == '\'' || c == '\n' {
                    mode = Mode::Normal;
                }
            }
            Mode::Double => {
                out.push(c);
                if c == '\\' && next.is_some() {
                    out.push(next.unwrap());
                    i += 2;
                    continue;
                }
                if c == '"' || c == '\n' {
                    mode = Mode::Normal;
                }
            }
            Mode::Backtick => {
                out.push(c);
                if c == '\\' && next.is_some() {
                    out.push(next.unwrap());
                    i += 2;
                    continue;
                }
                if c == '`' {
                    mode = Mode::Normal;
                }
            }
            Mode::LineComment => {
                if c == '\n' {
                    out.push('\n');
                    mode = Mode::Normal;
                }
            }
            Mode::BlockComment => {
                if c == '\n' {
                    out.push('\n');
                }
                if c == '*' && next == Some('/') {
                    mode = Mode::Normal;
                    i += 2;
                    continue;
                }
            }
        }
        i += 1;
    }
    out
}

fn unquote_js_str(expr: &str) -> Option<String> {
    let e = expr.trim();
    if e.len() < 2 {
        return None;
    }
    let first = e.chars().next()?;
    let last = e.chars().last()?;
    if matches!(first, '\'' | '"' | '`') && first == last {
        let inner = &e[1..e.len() - 1];
        if first == '`' && inner.contains("${") {
            return None;
        }
        return Some(inner.trim().to_string());
    }
    None
}

fn is_js_ident(s: &str) -> bool {
    let mut chars = s.chars();
    let Some(first) = chars.next() else {
        return false;
    };
    (first.is_ascii_alphabetic() || first == '_' || first == '$')
        && chars.all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '$')
}

fn resolve_js_expr(expr: &str, vars: &HashMap<String, String>) -> Option<String> {
    let mut e = expr.trim().trim_end_matches(&[';', ','][..]).trim();
    // 去掉行尾注释或逗号后空格
    if let Some(s) = unquote_js_str(e) {
        return Some(s);
    }
    if is_js_ident(e) {
        return vars.get(e).cloned();
    }
    // 简单拼接：A + 'literal' + B
    if e.contains('+') {
        let mut combined = String::new();
        for part in e.split('+') {
            let p = part.trim();
            if let Some(s) = unquote_js_str(p) {
                combined.push_str(&s);
            } else if is_js_ident(p) {
                combined.push_str(vars.get(p)?);
            } else {
                return None;
            }
        }
        return Some(combined);
    }
    e = e.trim();
    let _ = e;
    None
}

fn collect_js_vars(code: &str) -> (Vec<(String, String)>, HashMap<String, String>) {
    let mut list = Vec::new();
    let mut map = HashMap::new();
    for line in code.lines() {
        let t = line.trim().trim_end_matches(';').trim_end_matches(',');
        if t.is_empty() {
            continue;
        }
        // const/let/var NAME = expr
        for kw in ["const ", "let ", "var ", "export const ", "export let "] {
            if let Some(rest) = t.strip_prefix(kw) {
                if let Some((lhs, rhs)) = rest.split_once('=') {
                    let name = lhs.trim();
                    if is_js_ident(name) {
                        if let Some(val) = resolve_js_expr(rhs, &map) {
                            map.insert(name.to_string(), val.clone());
                            list.push((name.to_string(), val));
                        }
                    }
                }
            }
        }
        // key: 'val' / 'X-Request-Key': KEY
        if let Some((lhs, rhs)) = t.split_once(':') {
            let lhs_trim = lhs.trim();
            let clean_key = lhs_trim
                .strip_prefix('[')
                .and_then(|s| s.strip_suffix(']'))
                .unwrap_or(lhs_trim)
                .trim_matches(&['\'', '"'][..]);
            if !clean_key.is_empty() && !clean_key.contains(' ') && !rhs.contains('?') {
                if let Some(val) = resolve_js_expr(rhs, &map) {
                    map.entry(clean_key.to_string()).or_insert_with(|| val.clone());
                    list.push((clean_key.to_string(), val));
                }
            }
        }
    }
    (list, map)
}

fn subst_template_literal(tpl: &str, vars: &HashMap<String, String>) -> String {
    let mut cur = tpl.to_string();
    for _ in 0..3 {
        let mut next = String::with_capacity(cur.len());
        let mut rest = cur.as_str();
        let mut changed = false;
        while let Some(start) = rest.find("${") {
            next.push_str(&rest[..start]);
            let after = &rest[start + 2..];
            let Some(end) = after.find('}') else {
                next.push_str(&rest[start..]);
                rest = "";
                break;
            };
            let expr = after[..end].trim();
            let norm = expr
                .split('.')
                .last()
                .unwrap_or(expr)
                .trim();
            if let Some(val) = vars.get(expr) {
                next.push_str(val);
                changed = true;
            } else if matches!(norm, "source" | "type" | "s" | "platform") {
                next.push_str("{source}");
            } else if matches!(
                norm,
                "id" | "musicId" | "music_id" | "songId" | "song_id" | "songmid" | "hash" | "rid" | "mid"
            ) {
                next.push_str("{id}");
            } else if matches!(norm, "quality" | "br" | "q" | "level") {
                next.push_str("{quality}");
            } else if matches!(norm, "keyword" | "kw" | "key" | "qWord") {
                next.push_str("{keyword}");
            } else {
                next.push_str(&rest[start..start + 2 + end + 1]);
            }
            rest = &after[end + 1..];
        }
        next.push_str(rest);
        cur = next;
        if !changed {
            break;
        }
    }
    cur
}

fn url_host(url: &str) -> &str {
    let after = url
        .strip_prefix("https://")
        .or_else(|| url.strip_prefix("http://"))
        .unwrap_or("");
    let auth = after.split(&['/', '?', '#'][..]).next().unwrap_or("");
    if auth.starts_with('[') {
        auth
    } else {
        auth.split(':').next().unwrap_or("")
    }
}

fn is_ignored_non_api_url(url: &str) -> bool {
    let host = url_host(url).to_ascii_lowercase();
    if host.is_empty() {
        return true;
    }
    const BLOCKED_DOMAINS: [&str; 14] = [
        "github.com",
        "raw.githubusercontent.com",
        "gitee.com",
        "music.163.com",
        "y.qq.com",
        "kuwo.cn",
        "kugou.com",
        "migu.cn",
        "qq.com",
        "w3.org",
        "mozilla.org",
        "jsdelivr.net",
        "unpkg.com",
        "cdnjs.cloudflare.com",
    ];
    if BLOCKED_DOMAINS
        .iter()
        .any(|d| host == *d || host.ends_with(&format!(".{}", d)))
    {
        return true;
    }
    host.contains("lxmusic") || host.contains("folltoshe")
}

fn extract_backtick_literals(code: &str) -> Vec<String> {
    let mut out = Vec::new();
    let chars: Vec<char> = code.chars().collect();
    let mut i = 0;
    while i < chars.len() {
        if chars[i] == '`' {
            let mut j = i + 1;
            let mut s = String::new();
            while j < chars.len() {
                if chars[j] == '\\' && j + 1 < chars.len() {
                    s.push(chars[j + 1]);
                    j += 2;
                    continue;
                }
                if chars[j] == '`' {
                    out.push(s);
                    break;
                }
                s.push(chars[j]);
                j += 1;
            }
            i = j + 1;
        } else {
            i += 1;
        }
    }
    out
}

fn detect_js_platform(code: &str) -> Option<&'static str> {
    if let Some(pos) = code.find("sources") {
        let tail = &code[pos..code.len().min(pos + 600)];
        for code_id in ["kw", "wy", "tx", "kg", "mg"] {
            let pat_sq = format!("'{}'", code_id);
            let pat_dq = format!("\"{}\"", code_id);
            let pat_key = format!("{}:", code_id);
            if tail.contains(&pat_sq) || tail.contains(&pat_dq) || tail.contains(&pat_key) {
                return Some(code_id);
            }
        }
    }
    None
}

fn try_candidate_endpoint(cand: &str, name: &str, api_key: &str, platform: &str, defaults: &MusicConfig) -> Option<MusicSource> {
    let c = cand.trim();
    if is_ignored_non_api_url(c) {
        return None;
    }
    if is_direct_audio_url(c) && is_valid_http_url(c) {
        return Some(MusicSource {
            name: if name.is_empty() { "导入音频直链".into() } else { name.into() },
            mode: "direct".into(),
            direct_url: c.to_string(),
            source: platform.into(),
            quality: defaults.quality_norm().into(),
            enabled: true,
            ..MusicSource::default()
        });
    }
    let (base, sp, up) = split_endpoint_url(c);
    if !is_valid_http_url(&base) {
        return None;
    }
    let mode = if sp.is_some() { "lx_api" } else { "lx_source" };
    Some(MusicSource {
        name: if name.is_empty() { "导入脚本音源".into() } else { name.into() },
        mode: mode.into(),
        base,
        api_key: api_key.to_string(),
        search_path: sp.unwrap_or_else(|| DEFAULT_SEARCH_PATH.into()),
        url_path: up.unwrap_or_else(|| DEFAULT_URL_PATH.into()),
        source: platform.into(),
        quality: defaults.quality_norm().into(),
        enabled: true,
        ..MusicSource::default()
    })
}

fn looks_obfuscated_js(raw: &str) -> bool {
    raw.contains("_0x")
        || raw.contains("eval(")
        || raw.contains("Function(")
        || raw.contains("fromCharCode")
        || raw.lines().any(|l| l.len() > 2000)
}

fn parse_js_script(raw: &str, defaults: &MusicConfig) -> Result<Vec<MusicSource>, String> {
    let name = extract_jsdoc_tag(raw, "name")
        .or_else(|| extract_jsdoc_tag(raw, "description"))
        .or_else(|| extract_jsdoc_tag(raw, "author"))
        .unwrap_or_default();
    let code = strip_js_comments(raw);
    let (var_list, vars) = collect_js_vars(&code);

    let mut api_key = String::new();
    for (k, v) in &var_list {
        let low = k.to_ascii_lowercase();
        if matches!(
            low.as_str(),
            "api_key"
                | "apikey"
                | "secret_key"
                | "secretkey"
                | "request_key"
                | "requestkey"
                | "x-request-key"
                | "x_request_key"
                | "auth_key"
                | "authkey"
                | "key"
                | "token"
        ) && !v.is_empty()
        {
            api_key = v.clone();
            break;
        }
    }

    let platform = detect_js_platform(&code).unwrap_or(defaults.concrete_source_norm());

    // 1. 模板字面量（包含 /url/ 或 /search? 或可完整替换变量的 URL）
    for tpl in extract_backtick_literals(&code) {
        let resolved = subst_template_literal(&tpl, &vars);
        if (resolved.contains("/url/") || resolved.contains("/url?") || resolved.contains("/search?"))
            || is_valid_http_url(&resolved)
        {
            if let Some(src) = try_candidate_endpoint(&resolved, &name, &api_key, platform, defaults) {
                return Ok(vec![src]);
            }
        }
    }

    // 2. 拼接表达式 `VAR + '/url/...'` 等
    for line in code.lines() {
        if !line.contains('+') {
            continue;
        }
        let expr = line
            .split_once('=')
            .map(|(_, r)| r)
            .or_else(|| line.split_once('(').map(|(_, r)| r.split(')').next().unwrap_or(r)))
            .unwrap_or(line);
        if let Some(val) = resolve_js_expr(expr, &vars) {
            if let Some(src) = try_candidate_endpoint(&val, &name, &api_key, platform, defaults) {
                return Ok(vec![src]);
            }
        }
    }

    // 3. 命名 endpoint 变量
    for (k, v) in &var_list {
        let low = k.to_ascii_lowercase();
        if matches!(
            low.as_str(),
            "api_url"
                | "apiurl"
                | "base_url"
                | "baseurl"
                | "server_url"
                | "serverurl"
                | "music_api"
                | "musicapi"
                | "endpoint"
                | "api"
                | "base"
                | "server"
                | "host"
                | "url"
        ) {
            if let Some(src) = try_candidate_endpoint(v, &name, &api_key, platform, defaults) {
                return Ok(vec![src]);
            }
        }
    }

    // 4. 一般引号字符串（跳过 metadata/header 行和非 API 域名，严格校验 is_valid_http_url）
    for line in code.lines() {
        let low = line.to_ascii_lowercase();
        if low.contains("homepage")
            || low.contains("update")
            || low.contains("referer")
            || low.contains("origin")
            || low.contains("user-agent")
            || low.contains("favicon")
        {
            continue;
        }
        for quote in ['"', '\''] {
            let mut rest = line;
            while let Some(start) = rest.find(quote) {
                let after = &rest[start + 1..];
                let Some(end) = after.find(quote) else {
                    break;
                };
                let cand = after[..end].trim();
                if cand.starts_with("http://") || cand.starts_with("https://") {
                    if let Some(src) = try_candidate_endpoint(cand, &name, &api_key, platform, defaults) {
                        return Ok(vec![src]);
                    }
                }
                rest = &after[end + 1..];
            }
        }
    }

    if looks_obfuscated_js(raw) {
        Err("该 JS 音源脚本经过混淆加密或运行时动态拼接地址，无法静态提取真实网址。请改用明文脚本、JSON 配置，或查看脚本地址后手动添加。".into())
    } else {
        Err("未在脚本/文本中找到有效的 http(s) 接口地址（如 API_URL 或 /url 接口），请改用 JSON 配置或手动填写地址。".into())
    }
}

/// 判断导入文本是否为完整洛雪自定义源 `.js` 脚本（需在内置 JS 运行时中执行）。
pub fn is_lx_js_script(raw: &str) -> bool {
    let t = raw.trim().trim_start_matches('\u{feff}').trim();
    if t.is_empty() || t.starts_with('{') || t.starts_with('[') {
        return false;
    }
    if t.contains("globalThis.lx")
        || t.contains("globalThis['lx']")
        || t.contains("globalThis[\"lx\"]")
        || t.contains("window.lx")
        || t.contains("window['lx']")
        || t.contains("window[\"lx\"]")
        || t.contains("EVENT_NAMES.request")
        || t.contains("lx.on(")
        || t.contains("lx['on']")
        || t.contains("lx[\"on\"]")
    {
        return true;
    }
    if t.contains("@name")
        && (t.contains("@update_url") || t.contains("@version") || t.contains("@description"))
        && (t.contains("globalThis") || t.contains("EVENT_NAMES") || t.contains("musicUrl"))
    {
        return true;
    }
    (t.contains("@name") || t.contains("sourceConfig") || t.contains("EVENT_NAMES"))
        && t.contains("request")
        && (t.contains("function") || t.contains("=>"))
}

fn detect_js_platforms_all(raw: &str) -> Vec<String> {
    let mut out = Vec::new();
    let code = strip_js_comments(raw);
    let mut hay = String::new();
    for marker in ["sourceConfig", "sources"] {
        if let Some(pos) = code.find(marker) {
            let end = code.len().min(pos + 2500);
            hay.push_str(&code[pos..end]);
            hay.push('\n');
        }
    }
    if hay.is_empty() {
        hay = code;
    }
    for code_id in ["tx", "wy", "kg", "kw", "mg"] {
        let pat_sq = format!("'{}'", code_id);
        let pat_dq = format!("\"{}\"", code_id);
        let pat_key = format!("{}:", code_id);
        if hay.contains(&pat_sq) || hay.contains(&pat_dq) || hay.contains(&pat_key) {
            out.push(code_id.to_string());
        }
    }
    out
}

/// 导入完整洛雪 `.js` 自定义源脚本并落盘到 `scripts_dir`，返回可序列化的 {@link MusicSource}。
/// 音源导入内容上限（与遥控器 / Web 后台一致）。
pub const MUSIC_IMPORT_MAX_BYTES: usize = 4 * 1024 * 1024;

pub fn import_lx_script(
    raw: &str,
    scripts_dir: &Path,
    defaults: &MusicConfig,
) -> Result<MusicSource, String> {
    if raw.len() > MUSIC_IMPORT_MAX_BYTES {
        return Err("导入文件超过 4MB 上限".into());
    }
    let trimmed = raw.trim().trim_start_matches('\u{feff}').trim();
    if trimmed.is_empty() {
        return Err("导入的 JS 脚本内容为空".into());
    }
    let name = extract_jsdoc_tag(trimmed, "name")
        .or_else(|| extract_jsdoc_tag(trimmed, "description"))
        .unwrap_or_else(|| "洛雪自定义 JS 音源".into());
    let desc = extract_jsdoc_tag(trimmed, "description").unwrap_or_default();
    let ver = extract_jsdoc_tag(trimmed, "version").unwrap_or_default();
    let note = match (desc.is_empty(), ver.is_empty()) {
        (false, false) => format!("{} · {}", desc, ver),
        (false, true) => desc,
        (true, false) => ver,
        (true, true) => String::new(),
    };
    let platforms = detect_js_platforms_all(trimmed);
    let id_seed = format!("js|{}|{}", name, platforms.join(","));
    let id = format!("src-js-{:08x}", (fnv1a64(&id_seed) & 0xffff_ffff) as u32);
    let script_file = format!("{}.js", id);

    fs::create_dir_all(scripts_dir)
        .map_err(|e| format!("创建音源脚本目录失败：{}", e))?;
    let target = scripts_dir.join(&script_file);
    fs::write(&target, trimmed).map_err(|e| format!("保存音源脚本失败：{}", e))?;

    // 多平台脚本保留空 source 字段，从而自动跟随全局「默认平台」偏好
    let pinned_source = if platforms.len() == 1 {
        platforms[0].clone()
    } else {
        String::new()
    };

    Ok(MusicSource {
        id,
        name,
        mode: "lx_script".into(),
        base: String::new(),
        api_key: String::new(),
        search_path: DEFAULT_SEARCH_PATH.into(),
        url_path: DEFAULT_URL_PATH.into(),
        direct_url: String::new(),
        source: pinned_source,
        quality: defaults.quality_norm().into(),
        enabled: true,
        note,
        script_file,
        platforms,
    })
}

/// 删除源后按安全规则清理不再被引用的本地 `.js` 脚本文件。
pub fn remove_script_if_unused(scripts_dir: &Path, script_file: &str, remaining: &[MusicSource]) {
    let sf = script_file.trim();
    if sf.is_empty()
        || !sf.ends_with(".js")
        || sf.contains('/')
        || sf.contains('\\')
        || sf.contains("..")
    {
        return;
    }
    if remaining.iter().any(|s| s.script_file.trim() == sf) {
        return;
    }
    let _ = fs::remove_file(scripts_dir.join(sf));
}

/// 从导入的 JSON 或洛雪 `.js` 自定义源脚本文本解析出一条或多条 {@link MusicSource}。
pub fn parse_import_sources(
    raw: &str,
    defaults: &MusicConfig,
) -> Result<Vec<MusicSource>, String> {
    if raw.len() > MUSIC_IMPORT_MAX_BYTES {
        return Err("导入文件超过 4MB 上限".into());
    }
    let trimmed = raw.trim().trim_start_matches('\u{feff}').trim();
    if trimmed.is_empty() {
        return Err("导入的文件内容为空".into());
    }
    match serde_json::from_str::<Value>(trimmed) {
        Ok(root) => {
            let objs = collect_json_source_objs(&root);
            if objs.is_empty() {
                return Err("JSON 中未找到音乐源对象".into());
            }
            let mut out = Vec::new();
            let mut first_err: Option<String> = None;
            for obj in objs {
                match source_from_json_obj(obj, &root, defaults) {
                    Ok(s) => out.push(s),
                    Err(e) => {
                        if first_err.is_none() {
                            first_err = Some(e);
                        }
                    }
                }
            }
            if out.is_empty() {
                Err(first_err.unwrap_or_else(|| "JSON 中未包含有效接口地址".into()))
            } else {
                Ok(out)
            }
        }
        Err(_) => parse_js_script(trimmed, defaults),
    }
}

/// 从导入的 JSON 文件或自定义源脚本文本解析并合入 {@link MusicConfig}。
pub fn parse_import_config(raw: &str, current: &MusicConfig) -> Result<MusicConfig, String> {
    let sources = parse_import_sources(raw, current)?;
    let mut cfg = current.clone();
    let added = cfg.upsert_sources(sources);
    if added == 0 {
        return Err("未解析出有效的音乐源".into());
    }
    Ok(cfg)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};
    use std::net::TcpListener;
    use std::thread;

    #[test]
    fn aggregate_merge_sorts_by_relevance_and_keeps_multiplatform_versions() {
        fn tk(id: &str, name: &str, artist: &str, src: &str) -> Track {
            Track {
                id: id.into(),
                name: name.into(),
                artist: artist.into(),
                source: src.into(),
                ..Track::default()
            }
        }
        let batches = vec![
            (
                1usize,
                vec![
                    tk("tx2", "晴天(Live)", "路人甲", "tx"),
                    tk("tx1", "晴天", "周杰伦", "tx"),
                ],
            ),
            (
                0usize,
                vec![
                    tk("kw1", "晴天", "周杰伦", "kw"),
                    tk("kw2", "稻香", "周杰伦", "kw"),
                ],
            ),
        ];
        let out = aggregate_merge(batches, "晴天 周杰伦", 10);
        assert_eq!(out.len(), 4, "应保留各平台同名版本供试听与容错切换");
        assert_eq!(out[0].id, "kw1");
        assert_eq!(out[1].id, "tx1");

        let more = vec![(
            0usize,
            vec![tk("a", "A", "x", "kw"), tk("b", "B", "x", "kw"), tk("c", "C", "x", "kw")],
        )];
        let capped = aggregate_merge(more, "A", 2);
        assert_eq!(capped.len(), 2);
    }

    #[test]
    fn encodes_chinese() {
        assert_eq!(url_encode("周杰伦"), "%E5%91%A8%E6%9D%B0%E4%BC%A6");
        assert_eq!(url_encode("a b"), "a%20b");
    }

    #[test]
    fn validates_http_urls_strictly() {
        assert!(is_valid_http_url("http://192.168.1.21:3002"));
        assert!(is_valid_http_url("https://ts.niuj.de5.net:18443/api/lx"));
        assert!(is_valid_http_url("http://localhost:8080/test"));
        assert!(is_valid_http_url("http://[::1]:3000/url"));
        // 酷我 CDN 直链在查询参数里用 `$` 做键值分隔符（RFC 3986 合法 sub-delim）
        assert!(is_valid_http_url(
            "http://car-lw.kuwo.cn/4af11b04/6b292c43/resource/30106/trackmedia/M800002QE4Dt4Gkrgd.mp3?bitrate$320&format$mp3&user$0"
        ));

        assert!(!is_valid_http_url(""));
        assert!(!is_valid_http_url("http:"));
        assert!(!is_valid_http_url("http://"));
        assert!(!is_valid_http_url("https://"));
        assert!(!is_valid_http_url("http:///url"));
        assert!(!is_valid_http_url("http://${host}/url"));
        assert!(!is_valid_http_url("https://lx.example.com/url/{source}"));
        assert!(!is_valid_http_url("http://example.com:0"));
        assert!(!is_valid_http_url("http://example.com:99999"));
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

        let kw = r#"{"abslist":[{"MUSICRID":"MUSIC_228908","SONGNAME":"晴天","ARTIST":"周杰伦&amp;好友","ALBUM":"叶惠美","DURATION":"269"}]}"#;
        let kw_t = parse_search_with_source(kw, "kw").unwrap();
        assert_eq!(kw_t[0].id, "228908");
        assert_eq!(kw_t[0].artist, "周杰伦&好友");
        assert_eq!(kw_t[0].interval, "04:29");

        let kg = r#"{"status":1,"data":{"info":[{"hash":"abc123","songname":"告白气球","singername":"周杰伦","album_name":"床边故事","duration":215}]}}"#;
        let kg_t = parse_search_with_source(kg, "kg").unwrap();
        assert_eq!(kg_t[0].id, "abc123");
        assert_eq!(kg_t[0].source, "kg");
        assert_eq!(kg_t[0].interval, "03:35");

        let wy = r#"{"result":{"songs":[{"id":186016,"name":"晴天","ar":[{"name":"周杰伦"}],"al":{"name":"叶惠美"},"dt":269000}]}}"#;
        let wy_t = parse_search_with_source(wy, "wy").unwrap();
        assert_eq!(wy_t[0].id, "186016");
        assert_eq!(wy_t[0].artist, "周杰伦");
        assert_eq!(wy_t[0].album, "叶惠美");
        assert_eq!(wy_t[0].interval, "04:29");

        let tx_jsonp = r#"callback({"code":0,"data":{"song":{"list":[{"songmid":"0039MnYb0qxYhV","songname":"晴天","singer":[{"name":"周杰伦"}],"albumname":"叶惠美","interval":269}]}}});"#;
        let tx_t = parse_search_with_source(tx_jsonp, "tx").unwrap();
        assert_eq!(tx_t[0].id, "0039MnYb0qxYhV");
        assert_eq!(tx_t[0].artist, "周杰伦");
        assert_eq!(tx_t[0].album, "叶惠美");
        assert_eq!(tx_t[0].source, "tx");
        assert_eq!(tx_t[0].interval, "04:29");
    }

    #[test]
    fn imports_lx_script_to_disk_and_resolves_via_runtime() {
        let dir = std::env::temp_dir().join("tangbao-music-script-test");
        let _ = fs::remove_dir_all(&dir);
        let js = r#"
        /*!
         * @name 多源测试脚本
         * @description 全平台聚合
         * @version v1.0
         */
        const { EVENT_NAMES, request, on, send } = globalThis.lx;
        const sourceConfig = {
          tx: { name: 'QQ' },
          wy: { name: '网易' },
          kw: { name: '酷我' },
        };
        on(EVENT_NAMES.request, async () => 'https://cdn.example.com/ok.mp3');
        send(EVENT_NAMES.inited, { sources: sourceConfig });
        "#;
        assert!(is_lx_js_script(js));
        assert!(!is_lx_js_script(r#"{"name":"json"}"#));

        let cur = MusicConfig::default();
        let src = import_lx_script(js, &dir, &cur).unwrap();
        assert_eq!(src.mode, "lx_script");
        assert_eq!(src.name, "多源测试脚本");
        assert!(src.is_ready());
        assert_eq!(src.platforms, vec!["tx", "wy", "kw"]);
        assert!(dir.join(&src.script_file).is_file());

        let mut cfg = cur.clone();
        assert_eq!(cfg.upsert_sources(vec![src.clone()]), 1);
        assert_eq!(cfg.mode, "lx_script");
        assert_eq!(cfg.script_file, src.script_file);

        fn mock_resolver(
            sf: &str,
            source: &str,
            track: &Track,
            quality: &str,
            _timeout: u64,
        ) -> Result<String, String> {
            assert!(sf.ends_with(".js"));
            assert_eq!(source, "tx");
            assert_eq!(track.id, "0039MnYb0qxYhV");
            assert_eq!(quality, "320k");
            Ok("https://stream.example.com/qingtian.mp3".into())
        }
        set_script_resolver(mock_resolver);
        let tr = Track {
            id: "0039MnYb0qxYhV".into(),
            name: "晴天".into(),
            artist: "周杰伦".into(),
            source: "tx".into(),
            ..Track::default()
        };
        let url = resolve(&cfg, &tr).unwrap();
        assert_eq!(url, "https://stream.example.com/qingtian.mp3");
        clear_script_resolver();

        let sf = src.script_file.clone();
        cfg.delete_source(&src.id).unwrap();
        remove_script_if_unused(&dir, &sf, &cfg.sources);
        assert!(!dir.join(&sf).exists());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn rejects_empty_results() {
        assert!(parse_search(r#"{"data":[]}"#).is_err());
        assert!(parse_search("not json").is_err());
    }

    #[test]
    fn parses_url_shapes_and_server_errors() {
        assert_eq!(parse_url(r#"{"data":"http://a.b/b.mp3"}"#).unwrap(), "http://a.b/b.mp3");
        assert_eq!(parse_url(r#"{"data":{"url":"https://x.y/y.mp3"}}"#).unwrap(), "https://x.y/y.mp3");
        assert_eq!(parse_url(r#"{"code":0,"url":"http://z.z/a.flac"}"#).unwrap(), "http://z.z/a.flac");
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
        assert_eq!(c1.sources.len(), 1);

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

    #[test]
    fn rejects_invalid_and_obfuscated_urls() {
        let cur = MusicConfig::default();
        assert!(parse_import_config(r#"{"name":"坏源","base":"http:"}"#, &cur).is_err());
        assert!(parse_import_config(r#"{"name":"坏源2","base":"http://"}"#, &cur).is_err());
        assert!(parse_import_config(r#"if (u.startsWith("http://")) { return false; }"#, &cur).is_err());
        let before = cur.sources.len();
        let huge = "x".repeat(MUSIC_IMPORT_MAX_BYTES + 1);
        assert!(parse_import_config(&huge, &cur).is_err());
        assert_eq!(cur.sources.len(), before, "导入失败不得改动旧音源");

        let obf = "/* @name 混淆源 */\nvar _0x1234 = ['http://']; eval(function(p,a,c,k){});";
        let err = parse_import_config(obf, &cur).unwrap_err();
        assert!(err.contains("混淆") || err.contains("静态提取"));
    }

    #[test]
    fn imports_lx_js_script_with_jsdoc_and_template_literal() {
        let cur = MusicConfig::default();
        let js = r#"
        /*!
         * @name 六音测试源
         * @description 家庭测试脚本
         * @homepage https://github.com/someone/repo
         */
        const { request, on, EVENT_NAMES } = globalThis.lx
        if (!url.startsWith('http://')) {}
        const API_URL = 'https://api.example.com'
        const API_KEY = 'k123'
        const headers = {
          'Referer': 'https://music.163.com/',
          'X-Request-Key': API_KEY
        }
        const handleGetMusicUrl = (source, musicInfo, quality) => {
          const songId = musicInfo.songmid
          return httpFetch(`${API_URL}/url/${source}/${songId}/${quality}`, { headers })
        }
        register({
          sources: { kw: {}, wy: {} }
        })
        "#;
        let out = parse_import_config(js, &cur).unwrap();
        assert_eq!(out.source_name, "六音测试源");
        assert_eq!(out.base, "https://api.example.com");
        assert_eq!(out.url_path, "/url/{source}/{id}/{quality}");
        assert_eq!(out.api_key, "k123");
        assert_eq!(out.mode, "lx_source");
    }

    #[test]
    fn imports_multiple_sources_and_manages_lifecycle() {
        let mut cfg = MusicConfig::default();
        cfg = parse_import_config(
            r#"{"name":"源A","apiUrl":"https://a.example.com/url/{source}/{id}/{quality}"}"#,
            &cfg,
        )
        .unwrap();
        cfg = parse_import_config(
            r#"{"name":"源B","apiUrl":"https://b.example.com/url/{source}/{id}/{quality}"}"#,
            &cfg,
        )
        .unwrap();
        assert_eq!(cfg.sources.len(), 2);
        let id_a = cfg.sources[0].id.clone();
        let id_b = cfg.sources[1].id.clone();
        assert_eq!(cfg.active_source_id, id_b);
        assert_eq!(cfg.base, "https://b.example.com");

        // 重复导入源 A 不会新建第 3 条，而是切为当前源
        cfg = parse_import_config(
            r#"{"name":"源A更新","apiUrl":"https://a.example.com/url/{source}/{id}/{quality}"}"#,
            &cfg,
        )
        .unwrap();
        assert_eq!(cfg.sources.len(), 2);
        assert_eq!(cfg.active_source_id, id_a);
        assert_eq!(cfg.source_name, "源A更新");

        // 上移源 B、禁用、删除
        cfg.move_source(&id_b, -1).unwrap();
        assert_eq!(cfg.sources[0].id, id_b);
        assert!(!cfg.toggle_source(&id_a, Some(false)).unwrap());
        assert_eq!(cfg.effective_sources().len(), 1);
        cfg.select_source(&id_b).unwrap();
        assert_eq!(cfg.base, "https://b.example.com");
        cfg.delete_source(&id_b).unwrap();
        assert_eq!(cfg.sources.len(), 1);
    }

    fn spawn_mock_http(
        responses: Vec<(&'static str, &'static str, &'static str)>,
    ) -> String {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        thread::spawn(move || {
            for (path_prefix, status_line, body) in responses {
                if let Ok((mut stream, _)) = listener.accept() {
                    let mut buf = [0u8; 2048];
                    let _ = stream.read(&mut buf);
                    let req = String::from_utf8_lossy(&buf);
                    let resp_body = if path_prefix.is_empty() || req.contains(path_prefix) {
                        body
                    } else {
                        r#"{"error":"unexpected path"}"#
                    };
                    let raw = format!(
                        "{}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                        status_line,
                        resp_body.len(),
                        resp_body
                    );
                    let _ = stream.write_all(raw.as_bytes());
                }
            }
        });
        format!("http://{}", addr)
    }

    #[test]
    fn failover_switches_to_second_source_on_failure() {
        let bad_base = spawn_mock_http(vec![(
            "/search",
            "HTTP/1.1 500 Internal Server Error",
            r#"{"msg":"server down"}"#,
        )]);
        let good_base = spawn_mock_http(vec![
            (
                "/search",
                "HTTP/1.1 200 OK",
                r#"{"data":[{"id":"999","name":"晴天","artist":"周杰伦"}]}"#,
            ),
            (
                "/url",
                "HTTP/1.1 200 OK",
                r#"{"code":0,"data":"https://cdn.example.com/999.mp3"}"#,
            ),
        ]);

        let mut cfg = MusicConfig::default();
        cfg.sources = vec![
            MusicSource {
                id: "src-bad".into(),
                name: "坏源".into(),
                mode: "lx_api".into(),
                base: bad_base,
                enabled: true,
                ..MusicSource::default()
            },
            MusicSource {
                id: "src-good".into(),
                name: "备用源".into(),
                mode: "lx_api".into(),
                base: good_base,
                enabled: true,
                ..MusicSource::default()
            },
        ];
        cfg.active_source_id = "src-bad".into();
        cfg.sync_legacy_from_active();

        let res = search_and_resolve_with_failover(&cfg, "晴天").unwrap();
        assert!(res.switched);
        assert_eq!(res.used_source_id, "src-good");
        assert_eq!(res.used_source_name, "备用源");
        assert_eq!(res.url, "https://cdn.example.com/999.mp3");
        assert_eq!(res.track.id, "999");
    }

    #[test]
    fn zzc_sign_matches_lx_desktop_reference() {
        assert_eq!(zzc_sign("hello"), "zzcfa14dde89n1iwax0l5rimr0qwjexceiov4daaee8d6");
        assert_eq!(
            zzc_sign(r#"{"comm":{"ct":"11"},"query":"晴天"}"#),
            "zzc30a4e70ruyjmacauvxdvgjyxtw0houpyue7f80c70"
        );
    }

    #[test]
    fn parses_qq_v2_kugou_v2_and_migu_shapes() {
        let tx_v2 = r#"{"code":0,"music.search.SearchCgiService":{"code":0,"data":{"body":{"song":{"list":[{"id":97773,"mid":"0039MnYb0qxYhV","title":"晴天","singer":[{"name":"周杰伦"}],"album":{"name":"叶惠美"},"interval":269}]}}}}}"#;
        let tx = parse_search_with_source(tx_v2, "tx").unwrap();
        assert_eq!(tx[0].id, "0039MnYb0qxYhV");
        assert_eq!(tx[0].name, "晴天");
        assert_eq!(tx[0].artist, "周杰伦");
        assert_eq!(tx[0].album, "叶惠美");
        assert_eq!(tx[0].interval, "04:29");

        let kg_v2 = r#"{"error_code":0,"data":{"lists":[{"FileHash":"deadbeef01","OriSongName":"<em>晴天</em>","Suffix":"(Live)","Singers":[{"name":"周杰伦"}],"AlbumName":"魔天伦","Duration":275}]}}"#;
        let kg = parse_search_with_source(kg_v2, "kg").unwrap();
        assert_eq!(kg[0].id, "deadbeef01");
        assert_eq!(kg[0].name, "晴天 (Live)");
        assert_eq!(kg[0].artist, "周杰伦");
        assert_eq!(kg[0].album, "魔天伦");
        assert_eq!(kg[0].interval, "04:35");

        let mg_v1 = r#"{"code":"000000","songResultData":{"result":[{"id":"112","copyrightId":"60054701923","name":"晴天","singers":[{"name":"周杰伦"}],"albums":[{"name":"叶惠美"}]}]}}"#;
        let mg = parse_search_with_source(mg_v1, "mg").unwrap();
        assert_eq!(mg[0].id, "60054701923");
        assert_eq!(mg[0].artist, "周杰伦");
        assert_eq!(mg[0].album, "叶惠美");
    }

    #[test]
    fn to_single_config_respects_global_quality_and_multiplatform_source() {
        let mut cfg = MusicConfig::default();
        cfg.source = "wy".into();
        cfg.quality = "flac".into();
        let src = MusicSource {
            id: "js-1".into(),
            mode: "lx_script".into(),
            script_file: "test.js".into(),
            platforms: vec!["kw".into(), "tx".into(), "wy".into()],
            source: "kw".into(),
            quality: "128k".into(),
            enabled: true,
            ..MusicSource::default()
        };
        let sc = src.to_single_config(&cfg);
        assert_eq!(sc.source, "wy");
        assert_eq!(sc.quality, "flac");
    }

    #[test]
    fn scores_alt_platform_candidates() {
        let orig = Track {
            id: "1".into(),
            name: "晴天".into(),
            artist: "周杰伦".into(),
            source: "wy".into(),
            ..Track::default()
        };
        let good = Track {
            id: "2".into(),
            name: "晴天 (Live)".into(),
            artist: "周杰伦 / Jay Chou".into(),
            source: "tx".into(),
            ..Track::default()
        };
        let wrong_artist = Track {
            id: "3".into(),
            name: "晴天".into(),
            artist: "翻唱甲".into(),
            source: "kw".into(),
            ..Track::default()
        };
        let wrong_song = Track {
            id: "4".into(),
            name: "七里香".into(),
            artist: "周杰伦".into(),
            source: "kw".into(),
            ..Track::default()
        };
        assert!(score_alt_track(&orig, &good) >= 60);
        assert!(score_alt_track(&orig, &wrong_artist) < 60);
        assert!(score_alt_track(&orig, &wrong_song) < 0);
    }

    #[test]
    fn resolve_downgrades_quality_on_501_and_follows_redirect_probe() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let base = format!("http://{}", addr);
        let redir_target = format!("{}/stream.mp3", base);
        let redir_target_clone = redir_target.clone();

        thread::spawn(move || {
            for _ in 0..4 {
                let Ok((mut stream, _)) = listener.accept() else {
                    break;
                };
                let mut buf = [0u8; 2048];
                let n = stream.read(&mut buf).unwrap_or(0);
                let req = String::from_utf8_lossy(&buf[..n]);
                let raw = if req.contains("/flac") {
                    let body = r#"{"code":501,"msg":"flac unsupported"}"#;
                    format!(
                        "HTTP/1.1 501 Not Implemented\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                        body.len(),
                        body
                    )
                } else if req.contains("/320k") {
                    let body = format!(r#"{{"code":0,"data":"{}/redir"}}"#, base);
                    format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                        body.len(),
                        body
                    )
                } else if req.starts_with("GET /redir ") {
                    format!(
                        "HTTP/1.1 302 Found\r\nLocation: {}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                        redir_target_clone
                    )
                } else {
                    "HTTP/1.1 206 Partial Content\r\nContent-Type: audio/mpeg\r\nContent-Length: 2\r\nConnection: close\r\n\r\nID".to_string()
                };
                let _ = stream.write_all(raw.as_bytes());
            }
        });

        let mut cfg = MusicConfig::default();
        cfg.mode = "lx_source".into();
        cfg.base = format!("http://{}", addr);
        cfg.source = "kw".into();
        cfg.quality = "flac".into();
        let tr = Track {
            id: "228908".into(),
            name: "晴天".into(),
            artist: "周杰伦".into(),
            source: "kw".into(),
            ..Track::default()
        };
        let resolved = resolve_single(&cfg, &tr).unwrap();
        assert_eq!(resolved, redir_target);
    }

    #[test]
    fn similar_str_matches_lx_levenshtein() {
        assert!((similar_str("晴天 周杰伦", "晴天 周杰伦") - 1.0).abs() < 1e-6);
        assert!(similar_str("晴天 周杰伦", "晴天 翻唱") < 0.7);
        assert_eq!(similar_str("", "晴天"), 0.0);
    }

    #[test]
    fn detects_obfuscated_lx_script_bracket_notation() {
        assert!(is_lx_js_script("globalThis['lx']['on']('request', function(){})"));
        assert!(is_lx_js_script("window[\"lx\"].on('request', ()=>{})"));
        assert!(is_lx_js_script("/* @name 测试\n * @version 1.2.0\n * @update_url https://a.b/u.json */\nconst g = globalThis;"));
    }

    #[test]
    fn upsert_lx_script_upgrades_same_name_legacy_lx_source_and_save_source_protects_script() {
        let mut cfg = MusicConfig::default();
        cfg.sources.push(MusicSource {
            id: "src-old".into(),
            name: "栖弦 Dev1.1.2蛊".into(),
            mode: "lx_source".into(),
            base: "https://broken.example.com".into(),
            enabled: true,
            ..MusicSource::default()
        });
        cfg.active_source_id = "src-old".into();

        let dir = std::env::temp_dir().join("tangbao-music-upgrade-test");
        let _ = fs::remove_dir_all(&dir);
        let js = "/*!\n * @name 栖弦 Dev1.1.2蛊\n * @version 1.1.2\n */\nglobalThis.lx.on('request', async () => '');";
        let imported = import_lx_script(js, &dir, &cfg).unwrap();
        assert_eq!(cfg.upsert_sources(vec![imported]), 1);
        assert_eq!(cfg.sources.len(), 1, "同名旧 lx_source 应被原地升级替换而不是留两份");
        assert_eq!(cfg.sources[0].mode, "lx_script");
        assert_eq!(cfg.mode, "lx_script");
        assert_eq!(cfg.active_source_id, "src-old");

        // 手动保存传入相同 id 但改为 lx_source 时，不应破坏已有 lx_script，而是新建条目
        let manual = MusicSource {
            id: "src-old".into(),
            name: "手动备用".into(),
            mode: "lx_source".into(),
            base: "https://manual.example.com".into(),
            enabled: true,
            ..MusicSource::default()
        };
        let saved = cfg.save_source(manual).unwrap();
        assert_ne!(saved.id, "src-old");
        assert_eq!(cfg.sources.len(), 2);
        assert_eq!(cfg.sources[0].mode, "lx_script");
        assert_eq!(cfg.sources[1].mode, "lx_source");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn parses_platform_specific_lx_metadata_fields() {
        let tx_json = r#"{"music.search.SearchCgiService":{"data":{"body":{"song":{"list":[{"id":97773,"mid":"0039MnYb0qxYhV","title":"晴天","singer":[{"name":"周杰伦"}],"album":{"id":8220,"mid":"000MkMni19ClKG","name":"叶惠美"},"file":{"media_mid":"0039MnYb0qxYhV_m"},"interval":269}]}}}}}"#;
        let tx = parse_search_with_source(tx_json, "tx").unwrap();
        assert_eq!(tx[0].songmid, "0039MnYb0qxYhV");
        assert_eq!(tx[0].song_id, "97773");
        assert_eq!(tx[0].str_media_mid, "0039MnYb0qxYhV_m");
        assert_eq!(tx[0].album_mid, "000MkMni19ClKG");

        let kg_json = r#"{"data":{"lists":[{"FileHash":"hash128","HQFileHash":"hash320","SQFileHash":"hashflac","ResFileHash":"0000000000000000","Audioid":555,"AlbumID":666,"OriSongName":"晴天","Singers":[{"name":"周杰伦"}],"Duration":269}]}}"#;
        let kg = parse_search_with_source(kg_json, "kg").unwrap();
        assert_eq!(kg[0].hash, "hash128");
        assert_eq!(kg[0].songmid, "555");
        assert_eq!(kg[0].quality_hashes.get("128k").map(|s| s.as_str()), Some("hash128"));
        assert_eq!(kg[0].quality_hashes.get("320k").map(|s| s.as_str()), Some("hash320"));
        assert_eq!(kg[0].quality_hashes.get("flac").map(|s| s.as_str()), Some("hashflac"));
        assert!(!kg[0].quality_hashes.contains_key("flac24bit"));

        let mg_json = r#"{"songResultData":{"result":[{"id":"3790007","copyrightId":"60054701923","name":"晴天","singers":[{"name":"周杰伦"}],"albums":[{"id":"99","name":"叶惠美"}]}]}}"#;
        let mg = parse_search_with_source(mg_json, "mg").unwrap();
        assert_eq!(mg[0].id, "60054701923");
        assert_eq!(mg[0].copyright_id, "60054701923");
        assert_eq!(mg[0].song_id, "3790007");
        assert_eq!(mg[0].songmid, "3790007");
    }

    #[test]
    fn normalizes_play_mode_and_kw_loose_json() {
        assert_eq!(normalize_play_mode("单曲循环"), Some("single"));
        assert_eq!(normalize_play_mode("loop_single"), Some("single"));
        assert_eq!(normalize_play_mode("随机播放"), Some("shuffle"));
        assert_eq!(normalize_play_mode("顺序播放"), Some("order"));
        assert_eq!(normalize_play_mode("invalid"), None);

        let kw = r#"{'abslist':[{'playlistid':'123','name':'Don\'t "Sleep" Night','nickname':'小强','songnum':'12','playcnt':'888'}]}"#;
        let norm = normalize_kw_loose_json(kw);
        let v: Value = serde_json::from_str(&norm).unwrap();
        assert_eq!(v["abslist"][0]["playlistid"], "123");
        assert_eq!(v["abslist"][0]["name"], r#"Don't "Sleep" Night"#);
        assert_eq!(v["abslist"][0]["songnum"], "12");
    }

    #[test]
    fn fuzzy_playlist_query_cleaning_expansion_and_ranking() {
        assert_eq!(normalize_playlist_query("我要搜一个关于睡前的歌单"), "睡前");
        assert_eq!(normalize_playlist_query("帮我找几个适合开车时候听的歌单吧！"), "开车");
        let kws = expand_playlist_keywords("失眠睡前");
        assert_eq!(kws[0], "失眠睡前");
        assert!(kws.iter().any(|k| k == "助眠"));
        assert!(kws.iter().any(|k| k == "晚安"));

        let items = vec![
            Playlist {
                id: "1".into(),
                name: "轻音助眠：睡前解压，一觉天明".into(),
                author: "QQ".into(),
                source: "tx".into(),
                track_count: 30,
                play_count: 500_000,
                desc: "睡前轻音乐".into(),
            },
            Playlist {
                id: "2".into(),
                name: "摇滚现场精选".into(),
                author: "NE".into(),
                source: "wy".into(),
                track_count: 25,
                play_count: 900_000,
                desc: "嗨爆全场".into(),
            },
            Playlist {
                id: "3".into(),
                name: "轻音助眠：睡前解压，一觉天明".into(),
                author: "Dup".into(),
                source: "kw".into(),
                track_count: 20,
                play_count: 1000,
                desc: "".into(),
            },
        ];
        let ranked = merge_rank_playlists(items, "睡前", 5);
        assert_eq!(ranked.len(), 2, "同名歌单应合并去重");
        assert_eq!(ranked[0].id, "1", "相关性更高的睡前歌单应排最前");
        assert_eq!(match_cached_playlist(&ranked, Some(2), "").unwrap().id, "2");
        assert_eq!(match_cached_playlist(&ranked, None, "那个助眠睡前").unwrap().id, "1");
    }

    #[test]
    fn parses_kugou_playlist_tracks() {
        let body = r#"{"data":{"info":[{"hash":"AAAA1111","320hash":"BBBB2222","sqhash":"000000","album_id":"99","filename":"周杰伦 - 晴天","duration":269}]}}"#;
        let tracks = parse_kg_special_tracks(body, 10).unwrap();
        assert_eq!(tracks.len(), 1);
        assert_eq!(tracks[0].artist, "周杰伦");
        assert_eq!(tracks[0].name, "晴天");
        assert_eq!(tracks[0].interval, "04:29");
        assert_eq!(tracks[0].quality_hashes.get("320k").map(|s| s.as_str()), Some("BBBB2222"));
        assert!(!tracks[0].quality_hashes.contains_key("flac"));
    }
}
