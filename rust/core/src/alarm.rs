//! 闹钟规则引擎：一次性 / 每天 / 自定义星期 / 法定工作日 / 法定休息日 / 间隔 N 天 /
//! 每月某日 / 指定日期 / 大小周 / 倒班轮转。
//!
//! 设计要点：
//! - 规则是**多选**的，任意一条命中即响（OR），同一天取最早的时间；
//! - 「法定工作日 / 法定休息日」查 [`Holidays`]，能正确处理春节、国庆和**调休补班**；
//! - 倒班用「起始日 + 周期序列」表达（上二休二、白夜休休、四班三倒都能描述），
//!   周期里可以为白班/夜班指定不同时间；
//! - 全部是纯函数 + 单测覆盖，Java 只负责把它算出来的时间交给 AlarmManager。

use serde::{Deserialize, Serialize};

use crate::civil::{local_parts, to_ms, Date};
use crate::holiday::Holidays;

fn def_day_hour() -> u32 {
    7
}
fn def_day_minute() -> u32 {
    30
}
fn def_night_hour() -> u32 {
    19
}
fn def_night_minute() -> u32 {
    30
}
fn def_true() -> bool {
    true
}

/// 一条触发规则。
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum Rule {
    /// 仅一次，指定日期（"2026-12-25" 或 "1225"）
    Once { date: String },
    /// 每天
    Daily,
    /// 自定义星期（1=周一 … 7=周日）
    Weekdays { days: Vec<u32> },
    /// 法定工作日（含调休补班，排除法定节假日）
    LegalWorkday,
    /// 法定休息日（周末 + 法定节假日，排除调休补班）
    LegalRestDay,
    /// 从 anchor 起每隔 days 天
    Interval { days: u32, anchor: String },
    /// 每月第 day 天；day = -1 表示当月最后一天
    MonthlyDay { day: i32 },
    /// 指定日期列表（"0101"、"2026-05-01" 混用）
    SpecificDates { dates: Vec<String> },
    /// 倒班：从 anchor 起按 cycle 循环；cycle 元素 "day"/"night"/"off"
    Shift {
        anchor: String,
        cycle: Vec<String>,
        #[serde(default = "def_day_hour")]
        day_hour: u32,
        #[serde(default = "def_day_minute")]
        day_minute: u32,
        #[serde(default = "def_night_hour")]
        night_hour: u32,
        #[serde(default = "def_night_minute")]
        night_minute: u32,
    },
    /// 大小周：big=true 表示锚点那一周是「大周」（周六也上班）
    BigSmallWeek { big: bool, anchor_monday: String },
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Alarm {
    pub id: String,
    pub hour: u32,
    pub minute: u32,
    pub enabled: bool,
    pub label: String,
    /// 多规则 OR
    pub rules: Vec<Rule>,
    /// 旧字段：星期列表（1..7）。读档时若 rules 为空则自动转成 Weekdays。
    pub repeat: Vec<u32>,
    pub ringtone: String,
    pub vibrate: bool,
    pub fade_sec: u32,
    pub snooze_min: u32,
    pub speak_weather: bool,
    /// 跳过下一次
    pub skip_next: bool,
    /// 最长响铃秒数，0 = 一直响
    pub max_ring_sec: u32,
    pub next_at_ms: i64,
}

impl Default for Alarm {
    fn default() -> Self {
        Alarm {
            id: "a0".into(),
            hour: 7,
            minute: 30,
            enabled: true,
            label: "闹钟".into(),
            rules: vec![Rule::Daily],
            repeat: Vec::new(),
            ringtone: "system".into(),
            vibrate: true,
            fade_sec: 20,
            snooze_min: 9,
            speak_weather: false,
            skip_next: false,
            max_ring_sec: 300,
            next_at_ms: 0,
        }
    }
}

impl Alarm {
    /// 兼容旧数据：没有 rules 但有 repeat 时迁移。
    pub fn normalize(&mut self) {
        if self.rules.is_empty() {
            self.rules = if self.repeat.is_empty() {
                vec![Rule::Once { date: String::new() }]
            } else if self.repeat.len() == 7 {
                vec![Rule::Daily]
            } else {
                vec![Rule::Weekdays { days: self.repeat.clone() }]
            };
        }
        // 去掉无效的 Once（空日期）
        self.rules.retain(|r| !matches!(r, Rule::Once { date } if date.trim().is_empty()));
        if self.rules.is_empty() {
            self.rules.push(Rule::Daily);
        }
        if self.hour > 23 {
            self.hour = 7;
        }
        if self.minute > 59 {
            self.minute = 0;
        }
    }
}

pub struct Ctx<'a> {
    pub holidays: &'a Holidays,
    pub tz_min: i32,
}

#[derive(Clone, Debug)]
pub struct Fire {
    pub at_ms: i64,
    pub date: Date,
    pub hour: u32,
    pub minute: u32,
    pub rule: String,
}

impl Rule {
    /// 这条规则在 `d` 这天是否触发；触发则返回 (时, 分)。
    pub fn fire_time(&self, d: Date, ctx: &Ctx, dh: u32, dm: u32) -> Option<(u32, u32)> {
        match self {
            Rule::Once { date } => {
                let target = Date::parse(date, d.y)?;
                if target == d {
                    Some((dh, dm))
                } else {
                    None
                }
            }
            Rule::Daily => Some((dh, dm)),
            Rule::Weekdays { days } => {
                if days.contains(&d.weekday()) {
                    Some((dh, dm))
                } else {
                    None
                }
            }
            Rule::LegalWorkday => {
                if ctx.holidays.is_workday(d) {
                    Some((dh, dm))
                } else {
                    None
                }
            }
            Rule::LegalRestDay => {
                if ctx.holidays.is_restday(d) {
                    Some((dh, dm))
                } else {
                    None
                }
            }
            Rule::Interval { days, anchor } => {
                let n = (*days).max(1) as i64;
                let a = Date::parse(anchor, d.y)?;
                let diff = d.days() - a.days();
                if diff >= 0 && diff % n == 0 {
                    Some((dh, dm))
                } else {
                    None
                }
            }
            Rule::MonthlyDay { day } => {
                let want = if *day < 0 { d.days_in_month() as i32 } else { *day };
                if d.d as i32 == want {
                    Some((dh, dm))
                } else {
                    None
                }
            }
            Rule::SpecificDates { dates } => {
                for s in dates {
                    if let Some(t) = Date::parse(s, d.y) {
                        // 只写 MMDD 的按每年匹配；写了年份的按完整日期匹配
                        let is_mmdd = s.trim().chars().filter(|c| c.is_ascii_digit()).count() == 4
                            && !s.contains('-') && !s.contains('/');
                        if (is_mmdd && t.m == d.m && t.d == d.d) || (!is_mmdd && t == d) {
                            return Some((dh, dm));
                        }
                    }
                }
                None
            }
            Rule::Shift { anchor, cycle, day_hour, day_minute, night_hour, night_minute } => {
                if cycle.is_empty() {
                    return None;
                }
                let a = Date::parse(anchor, d.y)?;
                let idx = (d.days() - a.days()).rem_euclid(cycle.len() as i64) as usize;
                match cycle[idx].as_str() {
                    "day" | "白班" | "白" => Some((*day_hour, *day_minute)),
                    "night" | "夜班" | "夜" => Some((*night_hour, *night_minute)),
                    _ => None, // off / 休
                }
            }
            Rule::BigSmallWeek { big, anchor_monday } => {
                let a = Date::parse(anchor_monday, d.y)?;
                let weeks = (d.days() - a.days()).div_euclid(7);
                let is_big = weeks.rem_euclid(2) == 0;
                if is_big != *big {
                    return None;
                }
                // 大周：周一~周六；小周：周一~周五
                let max_day = if is_big { 6 } else { 5 };
                if d.weekday() <= max_day {
                    Some((dh, dm))
                } else {
                    None
                }
            }
        }
    }

    /// 人类可读描述。
    pub fn describe(&self, _dh: u32, _dm: u32) -> String {
        match self {
            Rule::Once { date } => {
                let t = Date::parse(date, 2000);
                match t {
                    Some(d) => format!("仅 {} 月 {} 日", d.m, d.d),
                    None => "仅一次（未设日期）".into(),
                }
            }
            Rule::Daily => "每天".into(),
            Rule::Weekdays { days } => {
                if days.len() == 7 {
                    return "每天".into();
                }
                if days.len() == 5 && (1..=5).all(|d| days.contains(&d)) {
                    return "周一至周五".into();
                }
                const N: [&str; 8] = ["", "周一", "周二", "周三", "周四", "周五", "周六", "周日"];
                let mut v: Vec<&str> = days
                    .iter()
                    .filter(|d| (1..=7).contains(*d))
                    .map(|d| N[*d as usize])
                    .collect();
                v.sort();
                if v.is_empty() {
                    "未选星期".into()
                } else {
                    v.join("、")
                }
            }
            Rule::LegalWorkday => "法定工作日".into(),
            Rule::LegalRestDay => "法定休息日".into(),
            Rule::Interval { days, .. } => format!("每 {} 天", days.max(&1)),
            Rule::MonthlyDay { day } => {
                if *day < 0 {
                    "每月最后一天".into()
                } else {
                    format!("每月 {} 日", day)
                }
            }
            Rule::SpecificDates { dates } => {
                let mut v: Vec<String> = Vec::new();
                for s in dates {
                    if let Some(d) = Date::parse(s, 2000) {
                        let is_mmdd = s.trim().chars().filter(|c| c.is_ascii_digit()).count() == 4
                            && !s.contains('-') && !s.contains('/');
                        v.push(if is_mmdd {
                            format!("{}月{}日", d.m, d.d)
                        } else {
                            format!("{}-{:02}-{:02}", d.y, d.m, d.d)
                        });
                    }
                }
                if v.is_empty() {
                    "指定日期（空）".into()
                } else {
                    format!("指定 {}", v.join("、"))
                }
            }
            Rule::Shift { cycle, .. } => {
                let label = |s: &str| match s {
                    "day" | "白班" | "白" => "白",
                    "night" | "夜班" | "夜" => "夜",
                    _ => "休",
                };
                let s: Vec<&str> = cycle.iter().map(|c| label(c.as_str())).collect();
                format!("倒班 {}", s.join("-"))
            }
            Rule::BigSmallWeek { big, .. } => {
                if *big {
                    "大小周（本周大周）".into()
                } else {
                    "大小周（本周小周）".into()
                }
            }
        }
    }

    fn _touch(&self, _h: u32, _m: u32) {}
}

impl Alarm {
    /// 该闹钟在 `d` 这天是否触发，返回 (时, 分, 规则描述)。
    pub fn fires_on(&self, d: Date, ctx: &Ctx) -> Option<(u32, u32, String)> {
        if !self.enabled {
            return None;
        }
        let mut best: Option<(u32, u32, String)> = None;
        for r in &self.rules {
            if let Some((h, m)) = r.fire_time(d, ctx, self.hour, self.minute) {
                let desc = r.describe(self.hour, self.minute);
                let better = match &best {
                    None => true,
                    Some((bh, bm, _)) => (h, m) < (*bh, *bm),
                };
                if better {
                    best = Some((h, m, desc));
                }
            }
        }
        best
    }

    /// 下一次触发（严格晚于 `now_ms`）。`skip_next=true` 时再往后跳一次。
    pub fn next_trigger(&self, now_ms: i64, ctx: &Ctx) -> Option<Fire> {
        if !self.enabled {
            return None;
        }
        let (today, _) = local_parts(now_ms, ctx.tz_min);
        let mut need_skip = self.skip_next;
        for i in 0..=400i64 {
            let d = today.add_days(i);
            if let Some((h, m, rule)) = self.fires_on(d, ctx) {
                let at = to_ms(d, h, m, ctx.tz_min);
                if at <= now_ms {
                    continue;
                }
                if need_skip {
                    need_skip = false;
                    continue;
                }
                return Some(Fire { at_ms: at, date: d, hour: h, minute: m, rule });
            }
        }
        None
    }

    /// 卡片副标题："每天 07:30 · 法定工作日"
    pub fn describe(&self) -> String {
        let mut parts: Vec<String> = Vec::new();
        for r in &self.rules {
            parts.push(r.describe(self.hour, self.minute));
        }
        if parts.is_empty() {
            "未设置规则".into()
        } else {
            parts.join(" · ")
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::holiday::Holidays;

    const CAL: &str = r#"{"year":2026,"days":[
        {"name":"元旦","date":"2026-01-01","isOffDay":true},
        {"name":"春节","date":"2026-02-16","isOffDay":true},
        {"name":"春节","date":"2026-02-17","isOffDay":true},
        {"name":"春节补班","date":"2026-02-14","isOffDay":false},
        {"name":"国庆","date":"2026-10-01","isOffDay":true},
        {"name":"国庆补班","date":"2026-09-27","isOffDay":false}
    ]}"#;

    fn holidays() -> Holidays {
        Holidays::from_json_str(CAL).expect("示例日历")
    }

    fn alarm(rules: Vec<Rule>, h: u32, m: u32) -> Alarm {
        Alarm { hour: h, minute: m, rules, ..Alarm::default() }
    }

    /// 2026-12-14 00:00 +08:00
    fn now_at(y: i32, mo: u32, d: u32, h: u32, mi: u32) -> i64 {
        to_ms(Date::new(y, mo, d), h, mi, 480)
    }

    #[test]
    fn daily_next_today_or_tomorrow() {
        let h = holidays();
        let c = Ctx { holidays: &h, tz_min: 480 };
        let a = alarm(vec![Rule::Daily], 7, 30);
        let f = a.next_trigger(now_at(2026, 12, 14, 6, 0), &c).unwrap();
        assert_eq!(f.date, Date::new(2026, 12, 14));
        assert_eq!((f.hour, f.minute), (7, 30));
        let f2 = a.next_trigger(now_at(2026, 12, 14, 8, 0), &c).unwrap();
        assert_eq!(f2.date, Date::new(2026, 12, 15));
    }

    #[test]
    fn weekdays_only_selected() {
        let h = holidays();
        let c = Ctx { holidays: &h, tz_min: 480 };
        // 2026-12-14 是周一
        let a = alarm(vec![Rule::Weekdays { days: vec![3] }], 7, 0);
        let f = a.next_trigger(now_at(2026, 12, 14, 6, 0), &c).unwrap();
        assert_eq!(f.date, Date::new(2026, 12, 16), "周三");
    }

    #[test]
    fn legal_workday_skips_holiday_and_includes_makeup() {
        let h = holidays();
        let c = Ctx { holidays: &h, tz_min: 480 };
        let a = alarm(vec![Rule::LegalWorkday], 7, 0);
        // 2026-02-16 周一，但春节假期 → 下一工作日是 2026-02-18（周三）
        let f = a.next_trigger(now_at(2026, 2, 16, 6, 0), &c).unwrap();
        assert_eq!(f.date, Date::new(2026, 2, 18));
        // 2026-02-13 周五 → 下一工作日是 2026-02-14（周六补班）
        let f2 = a.next_trigger(now_at(2026, 2, 13, 8, 0), &c).unwrap();
        assert_eq!(f2.date, Date::new(2026, 2, 14), "调休补班的周六要响");
    }

    #[test]
    fn legal_rest_day_fires_on_holiday_not_on_makeup() {
        let h = holidays();
        let c = Ctx { holidays: &h, tz_min: 480 };
        let a = alarm(vec![Rule::LegalRestDay], 9, 0);
        // 2026-09-26 周六 → 9/27 补班（要上班），所以下一休息日是 10/01 国庆
        let f = a.next_trigger(now_at(2026, 9, 26, 10, 0), &c).unwrap();
        assert_eq!(f.date, Date::new(2026, 10, 1));
    }

    #[test]
    fn once_in_past_returns_none() {
        let h = holidays();
        let c = Ctx { holidays: &h, tz_min: 480 };
        let a = alarm(vec![Rule::Once { date: "2026-12-01".into() }], 7, 0);
        assert!(a.next_trigger(now_at(2026, 12, 14, 6, 0), &c).is_none());
    }

    #[test]
    fn interval_every_three_days() {
        let h = holidays();
        let c = Ctx { holidays: &h, tz_min: 480 };
        let a = alarm(vec![Rule::Interval { days: 3, anchor: "2026-12-01".into() }], 7, 0);
        let f = a.next_trigger(now_at(2026, 12, 14, 6, 0), &c).unwrap();
        assert_eq!(f.date, Date::new(2026, 12, 16), "12-01 起每 3 天：…12-13、12-16");
    }

    #[test]
    fn monthly_day_and_last_day() {
        let h = holidays();
        let c = Ctx { holidays: &h, tz_min: 480 };
        let a = alarm(vec![Rule::MonthlyDay { day: 31 }], 7, 0);
        let f = a.next_trigger(now_at(2026, 2, 1, 0, 0), &c).unwrap();
        assert_eq!(f.date, Date::new(2026, 3, 31), "2 月没有 31 号");

        let b = alarm(vec![Rule::MonthlyDay { day: -1 }], 7, 0);
        let f2 = b.next_trigger(now_at(2026, 2, 1, 0, 0), &c).unwrap();
        assert_eq!(f2.date, Date::new(2026, 2, 28));
    }

    #[test]
    fn specific_dates_mmdd_and_full() {
        let h = holidays();
        let c = Ctx { holidays: &h, tz_min: 480 };
        let a = alarm(
            vec![Rule::SpecificDates { dates: vec!["1225".into(), "2027-01-02".into()] }],
            7,
            0,
        );
        let f = a.next_trigger(now_at(2026, 12, 14, 6, 0), &c).unwrap();
        assert_eq!(f.date, Date::new(2026, 12, 25));
        let f2 = a.next_trigger(now_at(2026, 12, 26, 6, 0), &c).unwrap();
        assert_eq!(f2.date, Date::new(2027, 1, 2));
    }

    #[test]
    fn shift_cycle_day_night_off_off() {
        let h = holidays();
        let c = Ctx { holidays: &h, tz_min: 480 };
        let a = alarm(
            vec![Rule::Shift {
                anchor: "2026-12-14".into(),
                cycle: vec!["day".into(), "night".into(), "off".into(), "off".into()],
                day_hour: 7,
                day_minute: 30,
                night_hour: 19,
                night_minute: 30,
            }],
            7,
            30,
        );
        let f1 = a.next_trigger(now_at(2026, 12, 14, 6, 0), &c).unwrap();
        assert_eq!((f1.date, f1.hour, f1.minute), (Date::new(2026, 12, 14), 7, 30));
        let f2 = a.next_trigger(now_at(2026, 12, 14, 8, 0), &c).unwrap();
        assert_eq!((f2.date, f2.hour, f2.minute), (Date::new(2026, 12, 15), 19, 30), "第二天夜班");
        let f3 = a.next_trigger(now_at(2026, 12, 15, 20, 0), &c).unwrap();
        assert_eq!(f3.date, Date::new(2026, 12, 18), "休两天后回到白班");
        assert_eq!((f3.hour, f3.minute), (7, 30));
    }

    #[test]
    fn shift_two_on_two_off() {
        let h = holidays();
        let c = Ctx { holidays: &h, tz_min: 480 };
        let a = alarm(
            vec![Rule::Shift {
                anchor: "2026-12-01".into(),
                cycle: vec!["day".into(), "day".into(), "off".into(), "off".into()],
                day_hour: 8,
                day_minute: 0,
                night_hour: 20,
                night_minute: 0,
            }],
            8,
            0,
        );
        // 12-01 白、12-02 白、12-03 休、12-04 休、12-05 白 …
        let f = a.next_trigger(now_at(2026, 12, 2, 9, 0), &c).unwrap();
        assert_eq!(f.date, Date::new(2026, 12, 5));
    }

    #[test]
    fn big_small_week() {
        let h = holidays();
        let c = Ctx { holidays: &h, tz_min: 480 };
        // 2026-12-07 是周一，设为大周锚点
        let big = alarm(
            vec![Rule::BigSmallWeek { big: true, anchor_monday: "2026-12-07".into() }],
            9,
            0,
        );
        let f = big.next_trigger(now_at(2026, 12, 11, 10, 0), &c).unwrap();
        assert_eq!(f.date, Date::new(2026, 12, 12), "大周的周六要响");
        let f2 = big.next_trigger(now_at(2026, 12, 18, 10, 0), &c).unwrap();
        assert_eq!(f2.date, Date::new(2026, 12, 21), "小周周六不响");
    }

    #[test]
    fn skip_next_jumps_one_occurrence() {
        let h = holidays();
        let c = Ctx { holidays: &h, tz_min: 480 };
        let mut a = alarm(vec![Rule::Daily], 7, 0);
        a.skip_next = true;
        let f = a.next_trigger(now_at(2026, 12, 14, 6, 0), &c).unwrap();
        assert_eq!(f.date, Date::new(2026, 12, 15), "跳过明天");
    }

    #[test]
    fn disabled_never_fires() {
        let h = holidays();
        let c = Ctx { holidays: &h, tz_min: 480 };
        let mut a = alarm(vec![Rule::Daily], 7, 0);
        a.enabled = false;
        assert!(a.next_trigger(now_at(2026, 12, 14, 6, 0), &c).is_none());
    }

    #[test]
    fn multiple_rules_earliest_wins() {
        let h = holidays();
        let c = Ctx { holidays: &h, tz_min: 480 };
        let a = alarm(
            vec![Rule::Weekdays { days: vec![1] }, Rule::LegalWorkday],
            7,
            30,
        );
        let f = a.next_trigger(now_at(2026, 12, 14, 6, 0), &c).unwrap();
        assert_eq!(f.date, Date::new(2026, 12, 14));
    }

    #[test]
    fn describe_reads_naturally() {
        let a = alarm(vec![Rule::Weekdays { days: vec![1, 3, 5] }], 7, 30);
        assert_eq!(a.describe(), "周一、周三、周五");
        let b = alarm(
            vec![Rule::Shift {
                anchor: "2026-12-14".into(),
                cycle: vec!["day".into(), "night".into(), "off".into(), "off".into()],
                day_hour: 7,
                day_minute: 30,
                night_hour: 19,
                night_minute: 30,
            }],
            7,
            30,
        );
        assert_eq!(b.describe(), "倒班 白-夜-休-休");
    }

    #[test]
    fn legacy_repeat_migrates() {
        let mut a = Alarm { rules: vec![], repeat: vec![1, 2, 3, 4, 5], ..Alarm::default() };
        a.normalize();
        assert_eq!(a.rules, vec![Rule::Weekdays { days: vec![1, 2, 3, 4, 5] }]);
        let mut b = Alarm { rules: vec![], repeat: vec![], ..Alarm::default() };
        b.normalize();
        assert!(!b.rules.is_empty());
    }
}
