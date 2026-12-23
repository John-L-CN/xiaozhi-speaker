//! 中国法定节假日 / 调休补班日历。
//!
//! 数据源：[NateScarlet/holiday-cn](https://github.com/NateScarlet/holiday-cn)（CC0，
//! 每年国务院通知发布后更新），格式：
//! `{"year":2026,"days":[{"name":"元旦","date":"2026-01-01","isOffDay":true}, ...]}`
//! `isOffDay=false` 的那天是**调休补班**（周末但要上班），这是"法定工作日"闹钟必须知道的事。
//!
//! 拿不到数据时退回「周一到周五算工作日」的朴素规则，并在状态里标注 `stale`。

use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};

use crate::civil::Date;
use crate::net::http;

/// 镜像顺序：jsDelivr 在国内最稳，raw.githubusercontent 兜底。
const SOURCES: [&str; 3] = [
    "https://cdn.jsdelivr.net/gh/NateScarlet/holiday-cn@master",
    "https://fastly.jsdelivr.net/gh/NateScarlet/holiday-cn@master",
    "https://raw.githubusercontent.com/NateScarlet/holiday-cn/master",
];

#[derive(Clone, Debug)]
pub struct DayFlag {
    pub off: bool,
    pub name: String,
}

#[derive(Clone, Debug, Default)]
pub struct Year {
    /// key = 1970-01-01 起的天数
    pub days: HashMap<i64, DayFlag>,
}

pub struct Holidays {
    years: HashMap<i32, Year>,
    dir: PathBuf,
}

impl Holidays {
    pub fn new(dir: PathBuf) -> Holidays {
        let mut h = Holidays { years: HashMap::new(), dir };
        h.load_cached();
        h
    }

    fn load_cached(&mut self) {
        let _ = fs::create_dir_all(&self.dir);
        if let Ok(rd) = fs::read_dir(&self.dir) {
            for e in rd.flatten() {
                let p = e.path();
                if p.extension().map(|x| x == "json").unwrap_or(false) {
                    if let Ok(text) = fs::read_to_string(&p) {
                        if let Some((year, y)) = parse_year(&text) {
                            self.years.insert(year, y);
                        }
                    }
                }
            }
        }
    }

    pub fn has_year(&self, y: i32) -> bool {
        self.years.contains_key(&y)
    }

    pub fn years(&self) -> Vec<i32> {
        let mut v: Vec<i32> = self.years.keys().copied().collect();
        v.sort();
        v
    }

    /// `Some(true)` = 法定休息日，`Some(false)` = 调休补班，`None` = 该年无数据。
    pub fn off_flag(&self, d: Date) -> Option<bool> {
        self.years.get(&d.y).and_then(|y| y.days.get(&d.days())).map(|f| f.off)
    }

    /// 是否工作日：有数据按数据，无数据按「周一~周五」。
    pub fn is_workday(&self, d: Date) -> bool {
        match self.off_flag(d) {
            Some(off) => !off,
            None => d.weekday() <= 5,
        }
    }

    pub fn is_restday(&self, d: Date) -> bool {
        !self.is_workday(d)
    }

    pub fn holiday_name(&self, d: Date) -> Option<&str> {
        self.years
            .get(&d.y)
            .and_then(|y| y.days.get(&d.days()))
            .map(|f| f.name.as_str())
            .filter(|n| !n.is_empty())
    }

    /// 拉取并缓存若干年。返回成功的年份；全部失败时返回 Err。
    pub fn refresh(&mut self, years: &[i32], timeout_ms: u64) -> Result<Vec<i32>, String> {
        let _ = fs::create_dir_all(&self.dir);
        let mut ok = Vec::new();
        let mut last_err = String::new();
        for y in years {
            let mut body: Option<String> = None;
            for base in SOURCES.iter() {
                let url = format!("{}/{}.json", base, y);
                match http::get(&url, &[], timeout_ms) {
                    Ok(resp) if resp.status == 200 => {
                        body = Some(resp.text());
                        break;
                    }
                    Ok(resp) => last_err = format!("HTTP {}", resp.status),
                    Err(e) => last_err = e,
                }
            }
            match body.and_then(|t| parse_year(&t)) {
                Some((year, parsed)) => {
                    let _ = fs::write(self.dir.join(format!("{}.json", year)), serde_json::to_string(&to_json(&year, &parsed)).unwrap_or_default());
                    self.years.insert(year, parsed);
                    ok.push(year);
                }
                None => {
                    if last_err.is_empty() {
                        last_err = format!("{} 年数据解析失败", y);
                    }
                }
            }
        }
        if ok.is_empty() {
            Err(format!("节假日数据获取失败：{}", last_err))
        } else {
            Ok(ok)
        }
    }

    pub fn status_json(&self) -> String {
        let years = self.years();
        let mut days = 0;
        let mut off = 0;
        for y in &years {
            if let Some(yy) = self.years.get(y) {
                days += yy.days.len();
                off += yy.days.values().filter(|f| f.off).count();
            }
        }
        serde_json::json!({
            "ok": true,
            "years": years,
            "days": days,
            "offDays": off,
            "stale": years.is_empty(),
        })
        .to_string()
    }
}

fn parse_year(text: &str) -> Option<(i32, Year)> {
    let v: serde_json::Value = serde_json::from_str(text).ok()?;
    let year = v.get("year")?.as_i64()? as i32;
    let mut y = Year::default();
    for item in v.get("days")?.as_array()? {
        let date = item.get("date")?.as_str()?;
        let off = item.get("isOffDay")?.as_bool()?;
        let name = item.get("name").and_then(|n| n.as_str()).unwrap_or("").to_string();
        if let Some(d) = Date::parse(date, year) {
            y.days.insert(d.days(), DayFlag { off, name });
        }
    }
    Some((year, y))
}

fn to_json(year: &i32, y: &Year) -> serde_json::Value {
    let mut days = Vec::new();
    let mut keys: Vec<&i64> = y.days.keys().collect();
    keys.sort();
    for k in keys {
        let f = &y.days[k];
        let d = Date::from_days(*k);
        days.push(serde_json::json!({
            "date": d.iso(),
            "name": f.name,
            "isOffDay": f.off,
        }));
    }
    serde_json::json!({ "year": year, "days": days })
}

/// 从 JSON 文本构造（测试、内置兜底数据用；不落盘）。
impl Holidays {
    pub fn from_json_str(text: &str) -> Option<Holidays> {
        let (year, y) = parse_year(text)?;
        let mut h = Holidays { years: HashMap::new(), dir: PathBuf::from("/tmp/tangbao-holidays") };
        h.years.insert(year, y);
        Some(h)
    }
}

/// 供测试与「无网络」场景使用：从 JSON 文本构造（不落盘）。
pub fn from_json_text(text: &str) -> Option<(i32, Year)> {
    parse_year(text)
}

pub fn dir_of(files_dir: &Path) -> PathBuf {
    files_dir.join("holidays")
}

#[cfg(test)]
mod tests {
    use super::*;

    const SAMPLE: &str = r#"{
        "year": 2026,
        "days": [
            {"name":"元旦","date":"2026-01-01","isOffDay":true},
            {"name":"元旦","date":"2026-01-02","isOffDay":true},
            {"name":"春节","date":"2026-02-17","isOffDay":true},
            {"name":"补班","date":"2026-02-14","isOffDay":false}
        ]
    }"#;

    fn holidays() -> Holidays {
        let mut h = Holidays { years: HashMap::new(), dir: PathBuf::from("/tmp/tangbao-holiday-test") };
        let (y, parsed) = from_json_text(SAMPLE).unwrap();
        h.years.insert(y, parsed);
        h
    }

    #[test]
    fn parses_days() {
        let h = holidays();
        assert!(h.has_year(2026));
        assert_eq!(h.off_flag(Date::new(2026, 1, 1)), Some(true));
        assert_eq!(h.off_flag(Date::new(2026, 2, 14)), Some(false), "补班的周六");
        assert_eq!(h.off_flag(Date::new(2026, 3, 3)), None);
    }

    #[test]
    fn workday_respects_makeup_and_holiday() {
        let h = holidays();
        // 2026-02-14 是周六，但补班 → 工作日
        assert_eq!(Date::new(2026, 2, 14).weekday(), 6);
        assert!(h.is_workday(Date::new(2026, 2, 14)));
        // 2026-02-17 是周二，但春节 → 休息
        assert!(!h.is_workday(Date::new(2026, 2, 17)));
        // 普通周三
        assert!(h.is_workday(Date::new(2026, 3, 4)));
        // 普通周日
        assert!(!h.is_workday(Date::new(2026, 3, 8)));
    }

    #[test]
    fn no_data_falls_back_to_weekday() {
        let h = Holidays { years: HashMap::new(), dir: PathBuf::from("/tmp/tangbao-holiday-test2") };
        assert!(h.is_workday(Date::new(2030, 5, 6))); // 周三
        assert!(!h.is_workday(Date::new(2030, 5, 5))); // 周日
        assert!(h.status_json().contains("\"stale\":true"));
    }
}
