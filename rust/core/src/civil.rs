//! 公历日期运算（无外部依赖）。
//!
//! 闹钟规则要在「本地日期」上判断（星期、节假日、倒班周期），而 Rust 标准库没有日期类型。
//! 这里实现 Howard Hinnant 的 `days_from_civil` / `civil_from_days`，覆盖 1970±几百年，
//! 足够闹钟用，且能保证跨时区/闰年/闰日的正确性（有单测）。

/// 本地日期（年月日），月份 1..12。
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct Date {
    pub y: i32,
    pub m: u32,
    pub d: u32,
}

/// 1970-01-01 起的天数（可为负）。
pub fn days_from_civil(y: i32, m: u32, d: u32) -> i64 {
    let y = if m <= 2 { y - 1 } else { y } as i64;
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400; // [0, 399]
    let mp = ((m as i64) + 9) % 12; // 3..=14 映射成 0..=11（3 月为 0）
    let doy = (153 * mp + 2) / 5 + (d as i64) - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

/// 天数 → 日期。
pub fn civil_from_days(z: i64) -> Date {
    let z = z + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    Date { y: (if m <= 2 { y + 1 } else { y }) as i32, m, d }
}

impl Date {
    pub fn new(y: i32, m: u32, d: u32) -> Date {
        Date { y, m, d }
    }

    pub fn days(&self) -> i64 {
        days_from_civil(self.y, self.m, self.d)
    }

    pub fn from_days(z: i64) -> Date {
        civil_from_days(z)
    }

    pub fn add_days(&self, n: i64) -> Date {
        civil_from_days(self.days() + n)
    }

    /// 1=周一 … 7=周日（ISO-8601）。
    pub fn weekday(&self) -> u32 {
        // 1970-01-01 是周四(4)：((z + 3) mod 7) + 1
        (((self.days() + 3).rem_euclid(7)) + 1) as u32
    }

    pub fn is_weekend(&self) -> bool {
        self.weekday() >= 6
    }

    /// 该月天数。
    pub fn days_in_month(&self) -> u32 {
        match self.m {
            1 | 3 | 5 | 7 | 8 | 10 | 12 => 31,
            4 | 6 | 9 | 11 => 30,
            2 => {
                let y = self.y;
                if (y % 4 == 0 && y % 100 != 0) || y % 400 == 0 {
                    29
                } else {
                    28
                }
            }
            _ => 30,
        }
    }

    /// "2026-12-14"
    pub fn iso(&self) -> String {
        format!("{:04}-{:02}-{:02}", self.y, self.m, self.d)
    }

    /// "1214"
    pub fn mmdd(&self) -> String {
        format!("{:02}{:02}", self.m, self.d)
    }

    /// 解析 "2026-12-14" / "2026/12/14" / "1214"（当年）。
    pub fn parse(s: &str, default_year: i32) -> Option<Date> {
        let t = s.trim().replace('/', "-").replace('.', "-");
        if t.is_empty() {
            return None;
        }
        let parts: Vec<&str> = t.split('-').filter(|x| !x.is_empty()).collect();
        match parts.len() {
            1 => {
                // MMDD
                let digits: String = parts[0].chars().filter(|c| c.is_ascii_digit()).collect();
                if digits.len() != 4 {
                    return None;
                }
                let m: u32 = digits[0..2].parse().ok()?;
                let d: u32 = digits[2..4].parse().ok()?;
                if !(1..=12).contains(&m) || !(1..=31).contains(&d) {
                    return None;
                }
                Some(Date::new(default_year, m, d))
            }
            2 => {
                let m: u32 = parts[0].parse().ok()?;
                let d: u32 = parts[1].parse().ok()?;
                Some(Date::new(default_year, m, d))
            }
            _ => {
                let y: i32 = parts[0].parse().ok()?;
                let m: u32 = parts[1].parse().ok()?;
                let d: u32 = parts[2].parse().ok()?;
                if !(1..=12).contains(&m) || !(1..=31).contains(&d) {
                    return None;
                }
                Some(Date::new(y, m, d))
            }
        }
    }

    /// 中文星期
    pub fn weekday_cn(&self) -> &'static str {
        const N: [&str; 8] = ["", "周一", "周二", "周三", "周四", "周五", "周六", "周日"];
        N[self.weekday() as usize]
    }
}

/// 本地时间（毫秒时间戳 + 时区偏移）→ 本地日期与「当天第几分钟」。
pub fn local_parts(now_ms: i64, tz_min: i32) -> (Date, u32) {
    let local_ms = now_ms + (tz_min as i64) * 60_000;
    let days = local_ms.div_euclid(86_400_000);
    let rem = local_ms.rem_euclid(86_400_000);
    (civil_from_days(days), (rem / 60_000) as u32)
}

/// 本地日期 + 时分 → 毫秒时间戳。
pub fn to_ms(date: Date, hour: u32, minute: u32, tz_min: i32) -> i64 {
    date.days() * 86_400_000 + (hour as i64) * 3_600_000 + (minute as i64) * 60_000
        - (tz_min as i64) * 60_000
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn epoch_and_weekday() {
        let d = Date::new(1970, 1, 1);
        assert_eq!(d.days(), 0);
        assert_eq!(d.weekday(), 4, "1970-01-01 是周四");
        assert_eq!(Date::new(2026, 12, 14).weekday(), 1, "2026-12-14 是周一");
    }

    #[test]
    fn roundtrip_many_days() {
        for z in [-20_000i64, -1, 0, 1, 365, 12_345, 20_000] {
            let d = Date::from_days(z);
            assert_eq!(d.days(), z, "{:?}", d);
        }
    }

    #[test]
    fn leap_year() {
        assert_eq!(Date::new(2024, 2, 1).days_in_month(), 29);
        assert_eq!(Date::new(2026, 2, 1).days_in_month(), 28);
        assert_eq!(Date::new(2000, 2, 1).days_in_month(), 29);
        assert_eq!(Date::new(1900, 2, 1).days_in_month(), 28);
    }

    #[test]
    fn parse_forms() {
        assert_eq!(Date::parse("2026-12-14", 2026), Some(Date::new(2026, 12, 14)));
        assert_eq!(Date::parse("1214", 2026), Some(Date::new(2026, 12, 14)));
        assert_eq!(Date::parse("12-14", 2026), Some(Date::new(2026, 12, 14)));
        assert_eq!(Date::parse("2026/1/5", 2026), Some(Date::new(2026, 1, 5)));
        assert_eq!(Date::parse("", 2026), None);
        assert_eq!(Date::parse("abc", 2026), None);
    }

    #[test]
    fn local_parts_respects_timezone() {
        // 2026-12-14T00:30+08:00 = 2026-12-13T16:30Z
        let ms = to_ms(Date::new(2026, 12, 14), 0, 30, 480);
        let (d, mins) = local_parts(ms, 480);
        assert_eq!(d, Date::new(2026, 12, 14));
        assert_eq!(mins, 30);
        let (d_utc, _) = local_parts(ms, 0);
        assert_eq!(d_utc, Date::new(2026, 12, 13), "UTC 下还是前一天");
    }
}
