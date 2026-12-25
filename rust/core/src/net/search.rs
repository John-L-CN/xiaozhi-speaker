//! 直连模式联网搜索：免 Key 内置搜索（Bing 中文主源 + DuckDuckGo/中文维基回退）
//! 以及可选进阶搜索源（博查 Bocha / Tavily / 自建 SearXNG）。

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use crate::net::http;

const SEARCH_TIMEOUT_MS: u64 = 12_000;
const MAX_SNIPPET_CHARS: usize = 220;
const BROWSER_UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

#[derive(Clone, Debug)]
pub struct SearchConfig {
    /// "builtin" | "bocha" | "tavily" | "searxng"
    pub provider: String,
    pub endpoint: String,
    pub api_key: String,
    pub timeout_ms: u64,
}

impl Default for SearchConfig {
    fn default() -> Self {
        Self {
            provider: "builtin".to_string(),
            endpoint: String::new(),
            api_key: String::new(),
            timeout_ms: SEARCH_TIMEOUT_MS,
        }
    }
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
pub struct SearchHit {
    pub title: String,
    pub snippet: String,
    pub url: String,
}

fn url_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len() * 2);
    for b in s.bytes() {
        let safe = b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~');
        if safe {
            out.push(b as char);
        } else if b == b' ' {
            out.push('+');
        } else {
            out.push_str(&format!("%{:02X}", b));
        }
    }
    out
}

fn truncate_chars(s: &str, max: usize) -> String {
    let collapsed: String = s.split_whitespace().collect::<Vec<_>>().join(" ");
    let t = collapsed.trim();
    if t.chars().count() <= max {
        t.to_string()
    } else {
        let mut out: String = t.chars().take(max).collect();
        out.push('…');
        out
    }
}

/// 解码常见 HTML 实体并去除标签。
pub fn strip_html_and_decode(raw: &str) -> String {
    let mut no_tags = String::with_capacity(raw.len());
    let mut in_tag = false;
    for ch in raw.chars() {
        match ch {
            '<' => in_tag = true,
            '>' => {
                in_tag = false;
                no_tags.push(' ');
            }
            _ if !in_tag => no_tags.push(ch),
            _ => {}
        }
    }
    decode_html_entities(&no_tags)
}

pub fn decode_html_entities(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let bytes = s.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'&' {
            if let Some(rel_semi) = s[i..].find(';') {
                if rel_semi <= 12 {
                    let ent = &s[i + 1..i + rel_semi];
                    let decoded = match ent {
                        "amp" => Some("&".to_string()),
                        "lt" => Some("<".to_string()),
                        "gt" => Some(">".to_string()),
                        "quot" => Some("\"".to_string()),
                        "apos" | "#39" | "#x27" => Some("'".to_string()),
                        "nbsp" => Some(" ".to_string()),
                        _ if ent.starts_with("#x") || ent.starts_with("#X") => {
                            u32::from_str_radix(&ent[2..], 16)
                                .ok()
                                .and_then(char::from_u32)
                                .map(|c| c.to_string())
                        }
                        _ if ent.starts_with('#') => ent[1..]
                            .parse::<u32>()
                            .ok()
                            .and_then(char::from_u32)
                            .map(|c| c.to_string()),
                        _ => None,
                    };
                    if let Some(rep) = decoded {
                        out.push_str(&rep);
                        i += rel_semi + 1;
                        continue;
                    }
                }
            }
        }
        let ch = s[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// 向下取整到最近的 UTF-8 字符边界（`idx` 越界时返回 `s.len()`）。
fn floor_char_boundary(s: &str, idx: usize) -> usize {
    let mut i = idx.min(s.len());
    while i > 0 && !s.is_char_boundary(i) {
        i -= 1;
    }
    i
}

/// 向上取整到最近的 UTF-8 字符边界（`idx` 越界时返回 `s.len()`）。
fn ceil_char_boundary(s: &str, idx: usize) -> usize {
    let mut i = idx.min(s.len());
    while i < s.len() && !s.is_char_boundary(i) {
        i += 1;
    }
    i
}

/// 解析 Bing 中文网页搜索 HTML（`<li class="b_algo">` 块）。
pub fn parse_bing_html(html: &str, limit: usize) -> Vec<SearchHit> {
    let mut hits = Vec::new();
    let mut rest = html;
    while hits.len() < limit {
        let Some(pos) = rest.find("b_algo") else {
            break;
        };
        let block_start = &rest[pos..];
        let end_idx = block_start
            .find("</li>")
            .unwrap_or_else(|| floor_char_boundary(block_start, block_start.len().min(6000)));
        let block = &block_start[..end_idx];
        rest = &block_start[end_idx..];

        // 找 <h2>...<a href="...">标题</a>...</h2>
        let h2_slice = block
            .find("<h2")
            .map(|i| &block[i..])
            .unwrap_or(block);
        let Some(a_start) = h2_slice.find("<a ") else {
            continue;
        };
        let a_slice = &h2_slice[a_start..];
        let Some(a_end) = a_slice.find("</a>") else {
            continue;
        };
        let a_tag = &a_slice[..a_end];
        let url = extract_attr(a_tag, "href").unwrap_or_default();
        let title_raw = a_tag
            .find('>')
            .map(|i| &a_tag[i + 1..])
            .unwrap_or("");
        let title = truncate_chars(&strip_html_and_decode(title_raw), 100);
        if title.is_empty() || url.is_empty() {
            continue;
        }

        // 找摘要 <p>...</p>
        let snippet = if let Some(p_start) = block.find("<p") {
            let ps = &block[p_start..];
            let p_body = ps.find('>').map(|i| &ps[i + 1..]).unwrap_or("");
            let p_end = p_body
                .find("</p>")
                .unwrap_or_else(|| floor_char_boundary(p_body, p_body.len().min(1200)));
            truncate_chars(&strip_html_and_decode(&p_body[..p_end]), MAX_SNIPPET_CHARS)
        } else {
            String::new()
        };

        hits.push(SearchHit {
            title,
            snippet,
            url: decode_html_entities(&url),
        });
    }
    hits
}

/// 解析 DuckDuckGo HTML 精简版（`result__a` + `result__snippet`）。
pub fn parse_ddg_html(html: &str, limit: usize) -> Vec<SearchHit> {
    let mut hits = Vec::new();
    let mut rest = html;
    while hits.len() < limit {
        let Some(pos) = rest.find("result__a") else {
            break;
        };
        let slice = &rest[pos..];
        let tag_start = slice.find('>').unwrap_or(0);
        let after_gt = &slice[tag_start.min(slice.len())..];
        let Some(a_end) = after_gt.find("</a>") else {
            break;
        };
        let title = truncate_chars(&strip_html_and_decode(&after_gt[1.min(a_end)..a_end]), 100);

        // 往前少量字节提取 href
        let back_start = ceil_char_boundary(rest, pos.saturating_sub(260));
        let url_end = pos + tag_start.min(slice.len());
        let url = extract_attr(&rest[back_start..url_end], "href").unwrap_or_default();

        if a_end + 4 > after_gt.len() {
            break;
        }
        let chunk_end = floor_char_boundary(after_gt, after_gt.len().min(a_end + 1800));
        let next_chunk = &after_gt[a_end..chunk_end];
        let snippet = if let Some(sp) = next_chunk.find("result__snippet") {
            let ss = &next_chunk[sp..];
            let s_body = ss.find('>').map(|i| &ss[i + 1..]).unwrap_or("");
            let s_end = s_body
                .find("</a>")
                .or_else(|| s_body.find("</div>"))
                .unwrap_or_else(|| floor_char_boundary(s_body, s_body.len().min(800)));
            truncate_chars(&strip_html_and_decode(&s_body[..s_end]), MAX_SNIPPET_CHARS)
        } else {
            String::new()
        };

        rest = &after_gt[a_end + 4..];
        if !title.is_empty() {
            hits.push(SearchHit {
                title,
                snippet,
                url: decode_html_entities(&url),
            });
        }
    }
    hits
}

fn extract_attr(tag: &str, attr: &str) -> Option<String> {
    let needle = format!("{}=\"", attr);
    if let Some(i) = tag.find(&needle) {
        let rest = &tag[i + needle.len()..];
        if let Some(end) = rest.find('"') {
            return Some(rest[..end].to_string());
        }
    }
    let needle_sq = format!("{}='", attr);
    if let Some(i) = tag.find(&needle_sq) {
        let rest = &tag[i + needle_sq.len()..];
        if let Some(end) = rest.find('\'') {
            return Some(rest[..end].to_string());
        }
    }
    None
}

/// 解析博查 Bocha Web Search JSON 响应。
pub fn parse_bocha_json(body: &str, limit: usize) -> Result<Vec<SearchHit>, String> {
    let v: Value = serde_json::from_str(body).map_err(|e| format!("博查搜索响应解析失败：{}", e))?;
    let list = v
        .pointer("/data/webPages/value")
        .or_else(|| v.pointer("/webPages/value"))
        .and_then(|x| x.as_array())
        .ok_or_else(|| "博查搜索未返回结果列表".to_string())?;
    let mut hits = Vec::new();
    for item in list.iter().take(limit) {
        let title = item["name"].as_str().unwrap_or("").trim();
        let snippet = item["summary"]
            .as_str()
            .or_else(|| item["snippet"].as_str())
            .unwrap_or("")
            .trim();
        let url = item["url"].as_str().unwrap_or("").trim();
        if !title.is_empty() || !snippet.is_empty() {
            hits.push(SearchHit {
                title: truncate_chars(title, 100),
                snippet: truncate_chars(snippet, MAX_SNIPPET_CHARS),
                url: url.to_string(),
            });
        }
    }
    Ok(hits)
}

/// 解析 Tavily Search JSON 响应。
pub fn parse_tavily_json(body: &str, limit: usize) -> Result<Vec<SearchHit>, String> {
    let v: Value = serde_json::from_str(body).map_err(|e| format!("Tavily 响应解析失败：{}", e))?;
    let list = v
        .get("results")
        .and_then(|x| x.as_array())
        .ok_or_else(|| "Tavily 未返回 results 数组".to_string())?;
    let mut hits = Vec::new();
    for item in list.iter().take(limit) {
        let title = item["title"].as_str().unwrap_or("").trim();
        let snippet = item["content"].as_str().unwrap_or("").trim();
        let url = item["url"].as_str().unwrap_or("").trim();
        if !title.is_empty() || !snippet.is_empty() {
            hits.push(SearchHit {
                title: truncate_chars(title, 100),
                snippet: truncate_chars(snippet, MAX_SNIPPET_CHARS),
                url: url.to_string(),
            });
        }
    }
    Ok(hits)
}

/// 解析 SearXNG JSON 响应。
pub fn parse_searxng_json(body: &str, limit: usize) -> Result<Vec<SearchHit>, String> {
    let v: Value = serde_json::from_str(body).map_err(|e| format!("SearXNG 响应解析失败：{}", e))?;
    let list = v
        .get("results")
        .and_then(|x| x.as_array())
        .ok_or_else(|| "SearXNG 未返回 results 数组".to_string())?;
    let mut hits = Vec::new();
    for item in list.iter().take(limit) {
        let title = item["title"].as_str().unwrap_or("").trim();
        let snippet = item["content"].as_str().unwrap_or("").trim();
        let url = item["url"].as_str().unwrap_or("").trim();
        if !title.is_empty() || !snippet.is_empty() {
            hits.push(SearchHit {
                title: truncate_chars(title, 100),
                snippet: truncate_chars(snippet, MAX_SNIPPET_CHARS),
                url: url.to_string(),
            });
        }
    }
    Ok(hits)
}

fn search_builtin(query: &str, count: usize, timeout_ms: u64) -> Result<Vec<SearchHit>, String> {
    let q_enc = url_encode(query);
    let headers = vec![
        ("User-Agent", BROWSER_UA.to_string()),
        ("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8".to_string()),
        ("Accept", "text/html,application/xhtml+xml,*/*".to_string()),
    ];
    let mut reasons: Vec<String> = Vec::new();

    // 主源：Bing 中文搜索网页版（国内直连可达）
    let bing_url = format!("https://cn.bing.com/search?q={}&count={}&setlang=zh-Hans", q_enc, count + 2);
    match http::get(&bing_url, &headers, timeout_ms) {
        Ok(resp) if resp.status == 200 => {
            let hits = parse_bing_html(&resp.text(), count);
            if !hits.is_empty() {
                return Ok(hits);
            }
            reasons.push(format!("bing 200 解析 0 条（{} 字节）", resp.body.len()));
        }
        Ok(resp) => reasons.push(format!("bing HTTP {}", resp.status)),
        Err(e) => reasons.push(format!("bing {}", e)),
    }

    // 备用 1：DuckDuckGo HTML 精简版
    let ddg_url = format!("https://html.duckduckgo.com/html/?q={}", q_enc);
    match http::get(&ddg_url, &headers, timeout_ms) {
        Ok(resp) if resp.status == 200 => {
            let hits = parse_ddg_html(&resp.text(), count);
            if !hits.is_empty() {
                return Ok(hits);
            }
            reasons.push(format!("ddg 200 解析 0 条（{} 字节）", resp.body.len()));
        }
        Ok(resp) => reasons.push(format!("ddg HTTP {}", resp.status)),
        Err(e) => reasons.push(format!("ddg {}", e)),
    }

    // 备用 2：中文维基百科 OpenSearch API
    let wiki_url = format!(
        "https://zh.wikipedia.org/w/api.php?action=opensearch&search={}&limit={}&format=json",
        q_enc, count
    );
    match http::get(&wiki_url, &headers, timeout_ms) {
        Ok(resp) if resp.status == 200 => {
            if let Ok(Value::Array(arr)) = resp.json() {
                if arr.len() >= 4 {
                    let titles = arr[1].as_array();
                    let descs = arr[2].as_array();
                    let urls = arr[3].as_array();
                    if let (Some(ts), Some(ds), Some(us)) = (titles, descs, urls) {
                        let mut hits = Vec::new();
                        for i in 0..ts.len().min(count) {
                            let t = ts[i].as_str().unwrap_or("").trim();
                            let d = ds.get(i).and_then(|x| x.as_str()).unwrap_or("").trim();
                            let u = us.get(i).and_then(|x| x.as_str()).unwrap_or("").trim();
                            if !t.is_empty() {
                                hits.push(SearchHit {
                                    title: truncate_chars(t, 100),
                                    snippet: truncate_chars(d, MAX_SNIPPET_CHARS),
                                    url: u.to_string(),
                                });
                            }
                        }
                        if !hits.is_empty() {
                            return Ok(hits);
                        }
                    }
                }
            }
            reasons.push("wiki 200 0 条".to_string());
        }
        Ok(resp) => reasons.push(format!("wiki HTTP {}", resp.status)),
        Err(e) => reasons.push(format!("wiki {}", e)),
    }

    Err(format!(
        "暂时无法获取联网搜索结果，请检查网络连接或稍后再试（{}）",
        reasons.join("；")
    ))
}

/// 统一联网搜索入口。
pub fn web_search(cfg: &SearchConfig, query: &str, count: usize) -> Result<Vec<SearchHit>, String> {
    let q = query.trim();
    if q.is_empty() {
        return Err("搜索关键词不能为空".to_string());
    }
    let limit = count.clamp(1, 6);
    let timeout = cfg.timeout_ms.max(3_000);
    let prov = cfg.provider.trim().to_ascii_lowercase();

    match prov.as_str() {
        "bocha" => {
            if cfg.api_key.trim().is_empty() {
                return Err("已选择博查搜索但未填写搜索 API Key".to_string());
            }
            let url = if cfg.endpoint.trim().is_empty() {
                "https://api.bochaai.com/v1/web-search".to_string()
            } else {
                cfg.endpoint.trim().to_string()
            };
            let body = serde_json::to_vec(&json!({
                "query": q,
                "summary": true,
                "count": limit
            }))
            .map_err(|e| format!("序列化搜索请求失败：{}", e))?;
            let headers = vec![
                ("Authorization", format!("Bearer {}", cfg.api_key.trim())),
                ("Accept", "application/json".to_string()),
            ];
            let resp = http::post_json(&url, &headers, &body, timeout)?;
            if resp.status >= 400 {
                return Err(format!("博查搜索失败：HTTP {}", resp.status));
            }
            parse_bocha_json(&resp.text(), limit)
        }
        "tavily" => {
            if cfg.api_key.trim().is_empty() {
                return Err("已选择 Tavily 搜索但未填写搜索 API Key".to_string());
            }
            let url = if cfg.endpoint.trim().is_empty() {
                "https://api.tavily.com/search".to_string()
            } else {
                cfg.endpoint.trim().to_string()
            };
            let body = serde_json::to_vec(&json!({
                "api_key": cfg.api_key.trim(),
                "query": q,
                "max_results": limit,
                "search_depth": "basic"
            }))
            .map_err(|e| format!("序列化搜索请求失败：{}", e))?;
            let headers = vec![("Accept", "application/json".to_string())];
            let resp = http::post_json(&url, &headers, &body, timeout)?;
            if resp.status >= 400 {
                return Err(format!("Tavily 搜索失败：HTTP {}", resp.status));
            }
            parse_tavily_json(&resp.text(), limit)
        }
        "searxng" => {
            let ep = cfg.endpoint.trim().trim_end_matches('/');
            if ep.is_empty() {
                return Err("已选择 SearXNG 但未填写搜索服务地址".to_string());
            }
            let url = format!("{}/search?q={}&format=json", ep, url_encode(q));
            let headers = vec![("Accept", "application/json".to_string())];
            let resp = http::get(&url, &headers, timeout)?;
            if resp.status >= 400 {
                return Err(format!("SearXNG 搜索失败：HTTP {}", resp.status));
            }
            parse_searxng_json(&resp.text(), limit)
        }
        _ => search_builtin(q, limit, timeout),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decodes_html_entities_and_strips_tags() {
        let raw = "<b>今日</b> &amp; &quot;明日&quot; &#x4E2D;&#22269; &lt;ok&gt;";
        assert_eq!(strip_html_and_decode(raw), "今日 & \"明日\" 中国 <ok>");
    }

    #[test]
    fn parses_bing_and_ddg_html_results() {
        let bing = r#"
        <ol id="b_results">
          <li class="b_algo">
            <h2><a href="https://example.com/a?x=1&amp;y=2">今日科技<b>新闻</b></a></h2>
            <div class="b_caption"><p>今天发布了一款新品&quot;智能音箱&quot;。</p></div>
          </li>
        </ol>"#;
        let hits = parse_bing_html(bing, 5);
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].title, "今日科技 新闻");
        assert_eq!(hits[0].url, "https://example.com/a?x=1&y=2");
        assert!(hits[0].snippet.contains("智能音箱"));

        let ddg = r#"
        <div class="result">
          <a class="result__a" href="https://example.org/b">天气预报</a>
          <a class="result__snippet">北京明天晴转多云</a>
        </div>"#;
        let d_hits = parse_ddg_html(ddg, 5);
        assert_eq!(d_hits.len(), 1);
        assert_eq!(d_hits[0].title, "天气预报");
        assert_eq!(d_hits[0].snippet, "北京明天晴转多云");
    }

    #[test]
    fn html_slicing_on_cjk_boundaries_never_panics() {
        // 超过 6000 字节的中文且缺少 </li> / </p>：固定字节偏移截断会落在汉字中间。
        // 前缀长度循环 0..4，保证总有一种对齐方式让旧的字节切片落在多字节字符中间。
        let long_cjk = "汉".repeat(2400);
        for n in 0..4 {
            let pad = "a".repeat(n);
            let bing = format!(
                "<li class=\"b_algo\"><h2><a href=\"https://example.com/cn\">中文标题</a></h2>\
                 <p>{}{}",
                pad, long_cjk
            );
            let b_hits = parse_bing_html(&bing, 5);
            assert_eq!(b_hits.len(), 1, "bing pad={}", n);
            assert_eq!(b_hits[0].title, "中文标题");
            assert!(!b_hits[0].snippet.is_empty(), "bing snippet pad={}", n);
        }

        // 结果前有超长中文（回退起点落在汉字中）、标题后长中文、摘要缺少闭合标签。
        let front = "前".repeat(120);
        let title = "标".repeat(700);
        let snippet = "摘".repeat(1000);
        for n in 0..4 {
            let pad = "x".repeat(n);
            let ddg = format!(
                "{}{}<a class=\"result__a\" href=\"https://example.org/b\">{}</a>\
                 <a class=\"result__snippet\">{}",
                front, pad, title, snippet
            );
            let d_hits = parse_ddg_html(&ddg, 5);
            assert_eq!(d_hits.len(), 1, "ddg pad={}", n);
            assert_eq!(d_hits[0].url, "https://example.org/b");
            assert!(!d_hits[0].title.is_empty());
        }

        // 缺少 </a> 时停止解析，同样不能触发边界 panic。
        let ddg_open = format!(
            "{}<a class=\"result__a\">{}",
            "前".repeat(120),
            "标".repeat(700)
        );
        assert!(parse_ddg_html(&ddg_open, 5).is_empty());
    }

    #[test]
    fn parses_bocha_tavily_and_searxng_json() {
        let bocha = r#"{"data":{"webPages":{"value":[{"name":"标题A","summary":"摘要A","url":"https://a.com"}]}}}"#;
        let b = parse_bocha_json(bocha, 3).unwrap();
        assert_eq!(b.len(), 1);
        assert_eq!(b[0].title, "标题A");
        assert_eq!(b[0].snippet, "摘要A");

        let tavily = r#"{"results":[{"title":"标题B","content":"摘要B","url":"https://b.com"}]}"#;
        let t = parse_tavily_json(tavily, 3).unwrap();
        assert_eq!(t.len(), 1);
        assert_eq!(t[0].title, "标题B");

        let searx = r#"{"results":[{"title":"标题C","content":"摘要C","url":"https://c.com"}]}"#;
        let s = parse_searxng_json(searx, 3).unwrap();
        assert_eq!(s.len(), 1);
        assert_eq!(s[0].snippet, "摘要C");
    }

    #[test]
    fn rejects_empty_query() {
        assert!(web_search(&SearchConfig::default(), "   ", 5).is_err());
    }
}
