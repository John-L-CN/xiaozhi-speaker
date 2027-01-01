//! 天气：Open-Meteo 免费接口（无需 key）。
//!
//! - 地理编码：`geocoding-api.open-meteo.com/v1/search`；
//! - 实况与逐日预报：`api.open-meteo.com/v1/forecast`。
//!
//! 城市名是中文，URL 参数自己 percent-encode（不引第三方 crate）。

use std::time::{SystemTime, UNIX_EPOCH};

use crate::net::http;

/// 天气实况（`updated_ms` 为抓取时刻的 Unix 毫秒）。
#[derive(Clone, Debug, PartialEq)]
pub struct Weather {
    pub city: String,
    pub temp_c: f32,
    pub code: u32,
    pub high: f32,
    pub low: f32,
    pub humidity: u32,
    pub wind_kmh: f32,
    pub desc: String,
    pub updated_ms: u64,
    offset_min: i32,
    days: Vec<Day>,
}

#[derive(Clone, Debug, PartialEq)]
struct Day {
    date: String,
    desc: &'static str,
    low: f64,
    high: f64,
}

impl Weather {
    /// 用地点当地日期匹配，跨午夜后不能继续按昨天的数组下标取值。
    pub fn reply(&self, text: &str, now: u64) -> Option<String> {
        let today = crate::civil::local_parts(now as i64, self.offset_min).0;
        let mut parts = Vec::new();
        let query = text.replace("大后天", "");
        let requested = [
            query.contains("今天"),
            query.contains("明天") || query.contains("明后天"),
            query.contains("后天"),
            text.contains("大后天"),
        ];
        if !requested[1..].contains(&true) {
            if ["下周", "周末", "未来", "几天", "昨天", "下星期", "下个星期", "下个月"]
                .iter().any(|s| text.contains(s))
            {
                return Some("请指定今天、明天、后天或大后天查询天气".into());
            }
            if today == crate::civil::local_parts(self.updated_ms as i64, self.offset_min).0 {
                return Some(format!("{}今天{}，最低 {} 度，最高 {} 度",
                    self.city, self.desc, self.low.round() as i32, self.high.round() as i32));
            }
            return None;
        }
        for (i, label) in ["今天", "明天", "后天", "大后天"].iter().enumerate() {
            if !requested[i] {
                continue;
            }
            let date = today.add_days(i as i64).iso();
            let day = self.days.iter().find(|d| d.date == date)?;
            parts.push(format!("{}{}，最低 {} 度，最高 {} 度",
                label, day.desc, day.low.round() as i32, day.high.round() as i32));
        }
        Some(format!("{}{}", self.city, parts.join("。")))
    }
}

const GEOCODE_URL: &str = "https://geocoding-api.open-meteo.com/v1/search";
const FORECAST_URL: &str = "https://api.open-meteo.com/v1/forecast";
const HTTP_TIMEOUT_MS: u64 = 15_000;

// ─────────────────────── URL 编码（自己实现） ───────────────────────

fn hex_digit(n: u8) -> char {
    match n {
        0..=9 => (b'0' + n) as char,
        _ => (b'A' + (n - 10)) as char,
    }
}

/// RFC 3986 的 percent-encoding：非 unreserved 字符一律 `%XX`（大写十六进制）。
///
/// 中文按 UTF-8 字节逐个编码：`北京` → `%E5%8C%97%E4%BA%AC`。
fn url_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len() * 3);
    for b in s.as_bytes() {
        let c = *b as char;
        if c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.' | '~') {
            out.push(c);
        } else if c == ' ' {
            out.push_str("%20");
        } else {
            out.push('%');
            out.push(hex_digit(b >> 4));
            out.push(hex_digit(b & 0x0F));
        }
    }
    out
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn f32_of(v: &serde_json::Value, path: &[&str]) -> Option<f32> {
    let mut cur = v;
    for k in path {
        cur = cur.get(k)?;
    }
    cur.as_f64().map(|x| x as f32)
}

// ─────────────────────── WMO 天气代码 ───────────────────────

/// WMO 4677 代码 → 中文描述；未知返回 `"未知"`。
pub fn describe_code(code: u32) -> &'static str {
    match code {
        0 => "晴",
        1 => "大部晴朗",
        2 => "多云",
        3 => "阴",
        45 => "雾",
        48 => "雾凇",
        51 => "小毛毛雨",
        53 => "中毛毛雨",
        55 => "大毛毛雨",
        56 => "冻毛毛雨",
        57 => "强冻毛毛雨",
        61 => "小雨",
        63 => "中雨",
        65 => "大雨",
        66 => "冻雨",
        67 => "强冻雨",
        71 => "小雪",
        73 => "中雪",
        75 => "大雪",
        77 => "米雪",
        80 => "小阵雨",
        81 => "中阵雨",
        82 => "大阵雨",
        85 => "小阵雪",
        86 => "大阵雪",
        95 => "雷阵雨",
        96 => "雷阵雨伴冰雹",
        99 => "雷阵雨伴冰雹",
        _ => "未知",
    }
}

// ─────────────────────── 响应解析（可离线单测） ───────────────────────

fn short_city(city: &str) -> Option<&str> {
    city.strip_suffix(['市', '县', '区']).filter(|s| s.chars().count() >= 2)
}

fn parse_geocode(v: &serde_json::Value, city: &str) -> Result<(f64, f64, String), String> {
    let results = v
        .get("results")
        .and_then(|r| r.as_array())
        .ok_or_else(|| format!("找不到城市：{}", city))?;
    let exact = results.iter().find(|r| r["name"].as_str() == Some(city));
    let first = if let Some(short) = short_city(city) {
        // 去掉后缀后可能只查到外省的同名村镇，不把这些结果冒充为指定市县。
        let mut seats = results.iter().filter(|r| {
            r["name"].as_str() == Some(short)
                && matches!(r["feature_code"].as_str(), Some("PPLC" | "PPLA" | "PPLA2" | "PPLA3"))
        });
        exact.or_else(|| {
            let seat = seats.next()?;
            seats.next().is_none().then_some(seat)
        })
    } else {
        exact.or_else(|| results.first())
    }.ok_or_else(|| format!("无法确定{}的位置，请手动填写经纬度", city))?;

    let lat = first
        .get("latitude")
        .and_then(|x| x.as_f64())
        .ok_or_else(|| "地理编码结果缺少纬度".to_string())?;
    let lon = first
        .get("longitude")
        .and_then(|x| x.as_f64())
        .ok_or_else(|| "地理编码结果缺少经度".to_string())?;
    let name = first
        .get("name")
        .and_then(|n| n.as_str())
        .filter(|n| !n.trim().is_empty())
        .unwrap_or(city)
        .to_string();
    Ok((lat, lon, if short_city(city).is_some() { city.to_owned() } else { name }))
}

pub(crate) fn parse_forecast(v: &serde_json::Value, city: &str) -> Result<Weather, String> {
    let current = v
        .get("current")
        .ok_or_else(|| "天气数据缺少 current 段".to_string())?;

    let temp_c = f32_of(current, &["temperature_2m"])
        .ok_or_else(|| "天气数据缺少当前温度".to_string())?;
    let code = current
        .get("weather_code")
        .and_then(|c| c.as_u64())
        .unwrap_or(0) as u32;
    let humidity = current
        .get("relative_humidity_2m")
        .and_then(|h| h.as_u64())
        .unwrap_or(0) as u32;
    let wind_kmh =
        f32_of(current, &["wind_speed_10m"]).ok_or_else(|| "天气数据缺少风速".to_string())?;

    let daily = v
        .get("daily")
        .ok_or_else(|| "天气数据缺少 daily 段".to_string())?;
    let high = daily
        .get("temperature_2m_max")
        .and_then(|a| a.as_array())
        .and_then(|a| a.first())
        .and_then(|x| x.as_f64())
        .ok_or_else(|| "天气数据缺少当日最高温".to_string())? as f32;
    let low = daily
        .get("temperature_2m_min")
        .and_then(|a| a.as_array())
        .and_then(|a| a.first())
        .and_then(|x| x.as_f64())
        .ok_or_else(|| "天气数据缺少当日最低温".to_string())? as f32;

    let days = (0..4).filter_map(|i| {
        let desc = describe_code(daily.get("weather_code")?.get(i)?.as_u64()? as u32);
        if desc == "未知" {
            return None;
        }
        Some(Day {
            date: daily.get("time")?.get(i)?.as_str()?.to_owned(),
            desc,
            low: daily.get("temperature_2m_min")?.get(i)?.as_f64()?,
            high: daily.get("temperature_2m_max")?.get(i)?.as_f64()?,
        })
    }).collect();
    Ok(Weather {
        city: city.to_string(),
        temp_c,
        code,
        high,
        low,
        humidity,
        wind_kmh,
        desc: describe_code(code).to_string(),
        updated_ms: now_ms(),
        offset_min: (v["utc_offset_seconds"].as_i64().unwrap_or(0) / 60) as i32,
        days,
    })
}

// ─────────────────────── 网络入口 ───────────────────────

// Open-Meteo 将烟台龙口的县级驻地收录为「东莱」。不可取同名村镇或搜索首项。
fn longkou_alias(city: &str) -> bool {
    let name = city.strip_suffix('市').unwrap_or(city);
    let name = name.strip_prefix("山东省").or_else(|| name.strip_prefix("山东")).unwrap_or(name);
    let name = name.strip_prefix("烟台市").or_else(|| name.strip_prefix("烟台")).unwrap_or(name);
    name == "龙口"
}

fn parse_longkou(v: &serde_json::Value) -> Result<(f64, f64, String), String> {
    let seat = v["results"].as_array().and_then(|rows| rows.iter().find(|r| {
        r["name"] == "东莱" && r["country_code"] == "CN" && r["feature_code"] == "PPLA3"
            && matches!(r["admin1"].as_str(), Some("山东" | "山东省"))
            && matches!(r["admin2"].as_str(), Some("烟台" | "烟台市"))
    })).ok_or_else(|| "未找到山东烟台龙口市，请手动填写经纬度".to_string())?;
    let lat = seat["latitude"].as_f64().ok_or("龙口市缺少纬度")?;
    let lon = seat["longitude"].as_f64().ok_or("龙口市缺少经度")?;
    Ok((lat, lon, "龙口市".to_owned()))
}

/// Open-Meteo 地理编码 → (lat, lon, 规范化城市名)。
pub fn geocode(city: &str) -> Result<(f64, f64, String), String> {
    let city = city.trim();
    if city.is_empty() {
        return Err("城市名为空".to_string());
    }
    if longkou_alias(city) {
        return parse_longkou(&search_city("东莱")?);
    }
    let results = search_city(city)?;
    if let Some(short) = short_city(city) {
        if !results["results"].as_array().is_some_and(|rows| {
            rows.iter().any(|r| r["name"].as_str() == Some(city))
        }) {
            return parse_geocode(&search_city(short)?, city);
        }
    }
    parse_geocode(&results, city)
}

fn search_city(city: &str) -> Result<serde_json::Value, String> {
    let url = format!(
        "{}?name={}&count=10&language=zh&format=json",
        GEOCODE_URL,
        url_encode(city)
    );
    let resp = http::get(&url, &[], HTTP_TIMEOUT_MS)?;
    if resp.status >= 400 {
        return Err(format!("城市查询失败（HTTP {}）", resp.status));
    }
    resp.json()
}

/// 当前天气和今天至大后天的当地预报。
pub fn fetch(lat: f64, lon: f64, city: &str) -> Result<Weather, String> {
    let url = format!(
        "{}?latitude={}&longitude={}&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m&daily=weather_code,temperature_2m_max,temperature_2m_min&timezone=auto&forecast_days=4",
        FORECAST_URL, lat, lon
    );
    let resp = http::get(&url, &[], HTTP_TIMEOUT_MS)?;
    if resp.status >= 400 {
        return Err(format!("天气查询失败（HTTP {}）", resp.status));
    }
    let json = resp.json()?;
    parse_forecast(&json, city)
}

/// 解析 IP 定位 JSON（兼容 ip-api.com 与 ipwho.is）。
pub fn parse_ip_locate(v: &serde_json::Value) -> Result<(f64, f64, String), String> {
    if v.get("status").and_then(|s| s.as_str()) == Some("fail")
        || v.get("success").and_then(|s| s.as_bool()) == Some(false)
    {
        let msg = v
            .get("message")
            .and_then(|x| x.as_str())
            .unwrap_or("定位服务返回失败");
        return Err(msg.to_string());
    }
    let lat = v
        .get("lat")
        .or_else(|| v.get("latitude"))
        .and_then(|x| x.as_f64())
        .ok_or_else(|| "定位结果缺少纬度".to_string())?;
    let lon = v
        .get("lon")
        .or_else(|| v.get("longitude"))
        .and_then(|x| x.as_f64())
        .ok_or_else(|| "定位结果缺少经度".to_string())?;
    if lat.abs() > 90.0 || lon.abs() > 180.0 || (lat.abs() < 0.01 && lon.abs() < 0.01) {
        return Err("定位结果坐标无效".into());
    }
    let city = ["city", "regionName", "region", "country"]
        .iter()
        .find_map(|k| v.get(*k).and_then(|x| x.as_str()).map(|s| s.trim()).filter(|s| !s.is_empty()))
        .unwrap_or("当前位置")
        .to_string();
    Ok((lat, lon, city))
}

/// 根据出口 IP 定位经纬度与中文城市名（无需权限或 API Key，作 GPS/无定位服务设备兜底）。
pub fn ip_locate() -> Result<(f64, f64, String), String> {
    let endpoints = [
        "http://ip-api.com/json/?lang=zh-CN",
        "https://ipwho.is/?lang=zh-CN",
    ];
    let mut last_err = "网络定位不可用".to_string();
    for url in endpoints {
        match http::get(url, &[], 8_000) {
            Ok(resp) if resp.status < 400 => match resp.json().and_then(|v| parse_ip_locate(&v)) {
                Ok(res) => return Ok(res),
                Err(e) => last_err = e,
            },
            Ok(resp) => last_err = format!("定位服务返回 HTTP {}", resp.status),
            Err(e) => last_err = e,
        }
    }
    Err(last_err)
}

/// 解析 Nominatim 逆地理编码 JSON 提取城市名。
pub fn parse_reverse_geocode(v: &serde_json::Value) -> Option<String> {
    let addr = v.get("address")?;
    for k in ["county", "city", "town", "municipality", "state", "province"] {
        if let Some(s) = addr.get(k).and_then(|x| x.as_str()) {
            let t = s.trim();
            if !t.is_empty() {
                return Some(t.to_string());
            }
        }
    }
    None
}

/// 坐标反查城市中文名（OpenStreetMap Nominatim 免费接口）。
pub fn reverse_geocode(lat: f64, lon: f64) -> Option<String> {
    let url = format!(
        "https://nominatim.openstreetmap.org/reverse?format=jsonv2&lat={}&lon={}&zoom=10&accept-language=zh-CN",
        lat, lon
    );
    let resp = http::get(&url, &[], 8_000).ok()?;
    if resp.status >= 400 {
        return None;
    }
    let v = resp.json().ok()?;
    parse_reverse_geocode(&v)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn url_encode_chinese() {
        assert_eq!(url_encode("北京"), "%E5%8C%97%E4%BA%AC");
        assert_eq!(url_encode("上海"), "%E4%B8%8A%E6%B5%B7");
        assert_eq!(url_encode("乌鲁木齐"), "%E4%B9%8C%E9%B2%81%E6%9C%A8%E9%BD%90");
    }

    #[test]
    fn url_encode_ascii_and_specials() {
        assert_eq!(url_encode("abcXYZ019-_.~"), "abcXYZ019-_.~");
        assert_eq!(url_encode("New York"), "New%20York");
        assert_eq!(url_encode("a b&c=d?e/f"), "a%20b%26c%3Dd%3Fe%2Ff");
        assert_eq!(url_encode("100%"), "100%25");
        assert_eq!(url_encode(""), "");
    }

    #[test]
    fn describe_code_covers_wmo_table() {
        assert_eq!(describe_code(0), "晴");
        assert_eq!(describe_code(1), "大部晴朗");
        assert_eq!(describe_code(2), "多云");
        assert_eq!(describe_code(3), "阴");
        assert_eq!(describe_code(45), "雾");
        assert_eq!(describe_code(48), "雾凇");
        assert_eq!(describe_code(51), "小毛毛雨");
        assert_eq!(describe_code(53), "中毛毛雨");
        assert_eq!(describe_code(55), "大毛毛雨");
        assert_eq!(describe_code(56), "冻毛毛雨");
        assert_eq!(describe_code(57), "强冻毛毛雨");
        assert_eq!(describe_code(61), "小雨");
        assert_eq!(describe_code(63), "中雨");
        assert_eq!(describe_code(65), "大雨");
        assert_eq!(describe_code(66), "冻雨");
        assert_eq!(describe_code(67), "强冻雨");
        assert_eq!(describe_code(71), "小雪");
        assert_eq!(describe_code(73), "中雪");
        assert_eq!(describe_code(75), "大雪");
        assert_eq!(describe_code(77), "米雪");
        assert_eq!(describe_code(80), "小阵雨");
        assert_eq!(describe_code(81), "中阵雨");
        assert_eq!(describe_code(82), "大阵雨");
        assert_eq!(describe_code(85), "小阵雪");
        assert_eq!(describe_code(86), "大阵雪");
        assert_eq!(describe_code(95), "雷阵雨");
        assert_eq!(describe_code(96), "雷阵雨伴冰雹");
        assert_eq!(describe_code(99), "雷阵雨伴冰雹");
        assert_eq!(describe_code(7), "未知");
        assert_eq!(describe_code(1234), "未知");
    }

    #[test]
    fn parse_geocode_fixture() {
        let v = json!({
            "results": [{
                "id": 1816670,
                "name": "北京市",
                "latitude": 39.9075,
                "longitude": 116.39723,
                "country": "中国"
            }]
        });
        let (lat, lon, name) = parse_geocode(&v, "北京").unwrap();
        assert!((lat - 39.9075).abs() < 1e-9);
        assert!((lon - 116.39723).abs() < 1e-9);
        assert_eq!(name, "北京市");
    }

    #[test]
    fn county_name_beats_fuzzy_match_and_prefecture() {
        let v = json!({"results": [
            {"name":"义乌镇","latitude":31.0,"longitude":121.0},
            {"name":"义乌市","latitude":29.31,"longitude":120.07}
        ]});
        assert_eq!(parse_geocode(&v, "义乌市").unwrap(), (29.31, 120.07, "义乌市".into()));
        let rev = json!({"address":{"city":"金华市","county":"义乌市"}});
        assert_eq!(parse_reverse_geocode(&rev).as_deref(), Some("义乌市"));
    }

    #[test]
    fn longkou_uses_shandong_county_seat_only() {
        for city in ["龙口", "龙口市", "烟台市龙口市", "山东龙口", "山东省烟台市龙口市"] {
            assert!(longkou_alias(city));
        }
        for city in ["龙口镇", "湖北龙口", "龙口村", "东莱"] {
            assert!(!longkou_alias(city));
        }
        let mut v = json!({"results":[
            {"name":"东莱","feature_code":"PPL","admin1":"黑龙江","admin2":"哈尔滨市",
             "country_code":"CN","latitude":45.72,"longitude":127.98},
            {"name":"东莱","feature_code":"PPLA3","admin1":"山东","admin2":"烟台市",
             "country_code":"CN","latitude":37.65,"longitude":120.52}
        ]});
        assert_eq!(parse_longkou(&v).unwrap(), (37.65, 120.52, "龙口市".into()));
        v["results"][1]["admin2"] = json!("济南市");
        assert!(parse_longkou(&v).is_err());
        assert!(parse_ip_locate(&json!({"lat":0,"lon":0})).is_err());
        assert!(parse_ip_locate(&json!({"lat":95,"lon":120})).is_err());
    }

    #[test]
    fn county_suffix_fallback_requires_a_unique_administrative_seat() {
        assert_eq!(short_city("义乌市"), Some("义乌"));
        assert_eq!(short_city("沙县"), None);
        let mut v = json!({"results":[
            {"name":"义乌","feature_code":"PPL","latitude":31.0,"longitude":121.0},
            {"name":"义乌","feature_code":"PPLA3","latitude":29.32,"longitude":120.08}
        ]});
        assert_eq!(parse_geocode(&v, "义乌市").unwrap(), (29.32, 120.08, "义乌市".into()));
        v["results"][0]["feature_code"] = json!("PPLA2");
        assert!(parse_geocode(&v, "义乌市").is_err());
        v["results"][0]["feature_code"] = json!("PPL");
        v["results"][1]["feature_code"] = json!("PPLA4");
        assert!(parse_geocode(&v, "义乌市").is_err());
    }

    #[test]
    fn forecast_by_local_date_never_substitutes_current_or_skips_missing_days() {
        let v = json!({
            "utc_offset_seconds": 28800,
            "current":{"temperature_2m":4,"wind_speed_10m":8,"weather_code":0},
            "daily":{
                "time":["2026-12-31","2027-01-01","2027-01-02","2027-01-03"],
                "weather_code":[2,61,73,45],
                "temperature_2m_max":[7,5,2,3],
                "temperature_2m_min":[2,1,-3,-1]
            }
        });
        let now = crate::civil::to_ms(crate::civil::Date::new(2026, 12, 31), 23, 59, 480) as u64;
        let mut w = parse_forecast(&v, "义乌市").unwrap();
        w.updated_ms = now;
        assert_eq!(w.reply("今天天气", now).unwrap(), "义乌市今天晴，最低 2 度，最高 7 度");
        assert_eq!(w.reply("明天天气", now).unwrap(), "义乌市明天小雨，最低 1 度，最高 5 度");
        assert_eq!(w.reply("后天天气", now).unwrap(), "义乌市后天中雪，最低 -3 度，最高 2 度");
        assert_eq!(w.reply("大后天天气", now).unwrap(), "义乌市大后天雾，最低 -1 度，最高 3 度");
        for text in ["明后天天气", "明天后天的天气"] {
            let both = w.reply(text, now).unwrap();
            assert!(both.contains("明天小雨") && both.contains("后天中雪"));
        }
        assert!(w.reply("明天天气", now + 60_000).unwrap().contains("明天中雪"));
        assert!(w.reply("大后天天气", now + 60_000).is_none());
        let mut incomplete = v;
        incomplete["daily"]["weather_code"][1] = json!(null);
        let w = parse_forecast(&incomplete, "义乌市").unwrap();
        assert!(w.reply("明天天气", now).is_none());
        assert!(w.reply("后天天气", now).unwrap().contains("后天中雪"));
    }

    #[test]
    fn parse_geocode_missing_results() {
        let v = json!({});
        let e = parse_geocode(&v, "火星").unwrap_err();
        assert!(e.contains("找不到城市"), "{}", e);
    }

    #[test]
    fn parse_forecast_fixture() {
        let v = json!({
            "latitude": 39.875,
            "longitude": 116.375,
            "timezone": "Asia/Shanghai",
            "current": {
                "time": "2026-12-14T00:30",
                "temperature_2m": -2.4,
                "relative_humidity_2m": 43,
                "weather_code": 3,
                "wind_speed_10m": 7.2
            },
            "daily": {
                "temperature_2m_max": [4.1],
                "temperature_2m_min": [-8.3]
            }
        });
        let before = now_ms();
        let w = parse_forecast(&v, "北京").unwrap();
        assert_eq!(w.city, "北京");
        assert!((w.temp_c + 2.4).abs() < 1e-5);
        assert_eq!(w.code, 3);
        assert_eq!(w.desc, "阴");
        assert!((w.high - 4.1).abs() < 1e-5);
        assert!((w.low + 8.3).abs() < 1e-5);
        assert_eq!(w.humidity, 43);
        assert!((w.wind_kmh - 7.2).abs() < 1e-5);
        assert!(w.updated_ms >= before, "updated_ms 应是当前毫秒时间戳");
    }

    #[test]
    fn parse_forecast_missing_fields_gives_chinese_error() {
        assert!(parse_forecast(&json!({}), "北京")
            .unwrap_err()
            .contains("current"));
        let no_daily = json!({ "current": { "temperature_2m": 1.0, "wind_speed_10m": 2.0 } });
        assert!(parse_forecast(&no_daily, "北京")
            .unwrap_err()
            .contains("daily"));
        let no_temp = json!({
            "current": { "wind_speed_10m": 2.0 },
            "daily": { "temperature_2m_max": [1.0], "temperature_2m_min": [0.0] }
        });
        assert!(parse_forecast(&no_temp, "北京")
            .unwrap_err()
            .contains("温度"));
    }

    #[test]
    fn geocode_rejects_empty_city_without_network() {
        assert!(geocode("   ").unwrap_err().contains("城市名为空"));
    }

    #[test]
    fn parses_ip_locate_variants_and_reverse_geocode() {
        let a = json!({"status":"success","lat":31.23,"lon":121.47,"city":"上海","regionName":"上海市"});
        let (lat, lon, c) = parse_ip_locate(&a).unwrap();
        assert!((lat - 31.23).abs() < 1e-6);
        assert!((lon - 121.47).abs() < 1e-6);
        assert_eq!(c, "上海");

        let b = json!({"success":true,"latitude":22.54,"longitude":114.06,"city":"深圳"});
        let (lat2, lon2, c2) = parse_ip_locate(&b).unwrap();
        assert!((lat2 - 22.54).abs() < 1e-6);
        assert!((lon2 - 114.06).abs() < 1e-6);
        assert_eq!(c2, "深圳");

        let rev = json!({"address":{"suburb":"黄浦区","city":"上海市","country":"中国"}});
        assert_eq!(parse_reverse_geocode(&rev).as_deref(), Some("上海市"));
    }
}
