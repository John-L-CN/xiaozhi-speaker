//! 本地技能：把一句中文变成一条可执行指令（倒计时、闹钟、音乐、音量、报时、天气）。
//!
//! 为什么放在本地而不是全交给云端：倒计时/音量/暂停这类操作**要求零延迟且断网可用**，
//! 而云端大模型往返要 1~3 秒。这里的解析只做「高置信度」匹配，匹配不上就原样交给小智，
//! 不会把「倒计时」误判成闲聊。
//!
//! 全部纯函数 + 单测，Java 只负责执行（起定时器、调 MediaPlayer、改音量）。

use serde::{Deserialize, Serialize};

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(tag = "intent", rename_all = "camelCase")]
pub enum Intent {
    /// 倒计时/计时
    Timer { ms: u64, label: String },
    /// 取消倒计时
    TimerCancel,
    /// 设闹钟（"明天七点叫我"）
    Alarm { hour: u32, minute: u32, tomorrow: bool, weekday: Option<Vec<u32>>, label: String },
    /// 放音乐
    MusicPlay { query: Option<String> },
    MusicPause,
    MusicResume,
    MusicNext,
    MusicStop,
    /// 播放绘本/故事（ListenBook）
    BookPlay { query: Option<String>, random: bool },
    /// 音量
    VolumeUp,
    VolumeDown,
    VolumeSet { percent: u32 },
    Mute { on: bool },
    /// 查询
    AskTime,
    AskWeather,
    AskDate,
    AskWebUrl,
    /// 停止当前播报/对话
    Stop,
    /// 交给小智（云端）
    Chat { text: String },
}

impl Intent {
    pub fn to_json(&self) -> String {
        serde_json::to_string(self).unwrap_or_else(|_| "{\"intent\":\"chat\",\"text\":\"\"}".into())
    }

    /// 是否是「本地能直接干完」的技能（不需要云端）。
    pub fn is_local(&self) -> bool {
        !matches!(self, Intent::Chat { .. })
    }
}

// ───────────────────────── 中文数字 ─────────────────────────

fn cn_digit(c: char) -> Option<u32> {
    Some(match c {
        '零' | '〇' => 0,
        '一' | '壹' => 1,
        '二' | '两' | '贰' => 2,
        '三' | '叁' => 3,
        '四' | '肆' => 4,
        '五' | '伍' => 5,
        '六' | '陆' => 6,
        '七' | '柒' => 7,
        '八' | '捌' => 8,
        '九' | '玖' => 9,
        _ => return None,
    })
}

/// 解析「十五」「二十」「一百二十」「3」「两」这类数字。
pub fn parse_number(s: &str) -> Option<u32> {
    let s = s.trim();
    if s.is_empty() {
        return None;
    }
    if let Ok(v) = s.parse::<u32>() {
        return Some(v);
    }
    let mut total = 0u32;
    let mut section = 0u32;
    let mut num = 0u32;
    let mut seen = false;
    for c in s.chars() {
        if let Some(d) = cn_digit(c) {
            num = d;
            seen = true;
        } else if c == '十' {
            section += if num == 0 { 1 } else { num } * 10;
            num = 0;
            seen = true;
        } else if c == '百' {
            section += if num == 0 { 1 } else { num } * 100;
            num = 0;
            seen = true;
        } else if c == '千' {
            section += if num == 0 { 1 } else { num } * 1000;
            num = 0;
            seen = true;
        } else if c == '万' {
            total += (section + num) * 10_000;
            section = 0;
            num = 0;
        } else if c.is_whitespace() {
            continue;
        } else {
            return None;
        }
    }
    if !seen {
        return None;
    }
    Some(total + section + num)
}

/// 解析时长："十分钟"、"1小时30分"、"半小时"、"90秒"、"一分半"
pub fn parse_duration(s: &str) -> Option<u64> {
    let t = s.replace(' ', "");
    let mut total_ms: u64 = 0;
    let mut matched = false;
    let chars: Vec<char> = t.chars().collect();
    let mut i = 0;
    while i < chars.len() {
        // 取一段数字（阿拉伯或中文）
        let start = i;
        while i < chars.len()
            && (chars[i].is_ascii_digit()
                || cn_digit(chars[i]).is_some()
                || chars[i] == '十'
                || chars[i] == '百')
        {
            i += 1;
        }
        if start == i {
            i += 1;
            continue;
        }
        let num_str: String = chars[start..i].iter().collect();
        let n = parse_number(&num_str).unwrap_or(0) as u64;
        // 单位
        if i < chars.len() {
            let unit: String = chars[i..(i + 2).min(chars.len())].iter().collect();
            if unit.starts_with("小时") || unit.starts_with("钟头") {
                total_ms += n * 3_600_000;
                matched = true;
                i += 2;
                continue;
            }
            if unit.starts_with("分钟") || unit.starts_with('分') {
                total_ms += n * 60_000;
                matched = true;
                i += if unit.starts_with("分钟") { 2 } else { 1 };
                // "一分半"
                if i < chars.len() && chars[i] == '半' {
                    total_ms += 30_000;
                    i += 1;
                }
                continue;
            }
            if unit.starts_with("秒钟") || unit.starts_with('秒') {
                total_ms += n * 1_000;
                matched = true;
                i += if unit.starts_with("秒钟") { 2 } else { 1 };
                continue;
            }
            if unit.starts_with('个') && i + 2 < chars.len() {
                let u2: String = chars[i + 1..(i + 3).min(chars.len())].iter().collect();
                if u2.starts_with("小时") {
                    total_ms += n * 3_600_000;
                    matched = true;
                    i += 3;
                    continue;
                }
            }
        }
        // 没有单位：按分钟理解（"倒计时10" → 10 分钟）
        if n > 0 {
            total_ms += n * 60_000;
            matched = true;
        }
    }
    // "半小时"
    if t.contains("半") && t.contains("小时") && !matched {
        return Some(30 * 60_000);
    }
    if matched && total_ms > 0 {
        Some(total_ms)
    } else {
        None
    }
}

/// 解析钟点："七点"、"七点半"、"19:30"、"晚上八点"
fn parse_clock(s: &str) -> Option<(u32, u32)> {
    let t = s.replace(' ', "");
    // 19:30 / 7：30
    for sep in [':', '：'] {
        if let Some(idx) = t.find(sep) {
            let h: u32 = t[..idx].chars().filter(|c| c.is_ascii_digit()).collect::<String>().parse().ok()?;
            let m: u32 = t[idx + 1..].chars().filter(|c| c.is_ascii_digit()).collect::<String>().parse().ok()?;
            if h <= 23 && m <= 59 {
                return Some((h, m));
            }
        }
    }
    let idx = t.find('点')?;
    let hour_part = &t[..idx];
    let after = &t[idx + '点'.len_utf8()..];
    let mut hour = 0u32;
    let mut got = false;
    // 取 hour_part 末尾的数字
    let digits: String = hour_part
        .chars()
        .rev()
        .take_while(|c| c.is_ascii_digit() || cn_digit(*c).is_some() || *c == '十')
        .collect::<String>()
        .chars()
        .rev()
        .collect();
    if !digits.is_empty() {
        hour = parse_number(&digits)?;
        got = true;
    }
    if !got {
        return None;
    }
    let mut minute = 0u32;
    if after.starts_with("半") {
        minute = 30;
    } else if after.starts_with("一刻") {
        minute = 15;
    } else if after.starts_with("三刻") {
        minute = 45;
    } else {
        let md: String = after
            .chars()
            .take_while(|c| c.is_ascii_digit() || cn_digit(*c).is_some() || *c == '十')
            .collect();
        if !md.is_empty() {
            minute = parse_number(&md).unwrap_or(0);
        }
    }
    if minute > 59 {
        return None;
    }
    // 下午/晚上/傍晚 +12
    if (t.contains("下午") || t.contains("晚上") || t.contains("傍晚") || t.contains("夜里"))
        && hour < 12
    {
        hour += 12;
    }
    if (t.contains("凌晨") || t.contains("早上") || t.contains("上午")) && hour == 12 {
        hour = 0;
    }
    if hour > 23 {
        return None;
    }
    Some((hour, minute))
}

// ───────────────────────── 意图解析 ─────────────────────────

const STOP_WORDS: [&str; 10] = [
    "停止", "别说了", "闭嘴", "安静", "不用了", "结束", "退下", "别唱了", "暂停播放", "取消播放",
];

/// 判断云端 STT 文本是否属于让音箱退下/结束对话的指令。
pub fn is_goodbye_command(text: &str) -> bool {
    let clean: String = text
        .trim()
        .chars()
        .filter(|c| !c.is_whitespace() && !"，。！？、,.!?~～".contains(*c))
        .collect();
    if clean.is_empty() {
        return false;
    }
    if clean.contains("退下") && !clean.contains("别退下") && !clean.contains("不要退下") {
        return true;
    }
    if clean.chars().count() > 16
        || clean.contains("怎么")
        || clean.contains("为什么")
        || clean.contains("什么")
        || clean.contains('啥')
    {
        return false;
    }
    const GOODBYE_WORDS: [&str; 11] = [
        "再见",
        "拜拜",
        "晚安",
        "结束对话",
        "关闭对话",
        "退出对话",
        "不用了",
        "没事了",
        "别听",
        "休息吧",
        "回待机",
    ];
    GOODBYE_WORDS.iter().any(|w| clean.contains(w))
}

/// 把一句话解析成意图。匹配不到就返回 `Chat`（交给小智）。
pub fn parse(text: &str) -> Intent {
    let raw = text.trim();
    let t = raw
        .trim_matches(|c: char| c.is_whitespace() || "，。！？、,.!?".contains(c))
        .to_string();
    if t.is_empty() {
        return Intent::Chat { text: raw.to_string() };
    }
    let low = t.to_lowercase();

    // 1) 停止类（优先级最高，避免"停止播放音乐"被当成放音乐）
    for w in STOP_WORDS {
        if t.contains(w) {
            if t.contains("音乐") || t.contains("播放") || t.contains("歌") {
                return Intent::MusicStop;
            }
            return Intent::Stop;
        }
    }
    if t.contains("取消") && (t.contains("倒计时") || t.contains("计时") || t.contains("闹钟")) {
        return Intent::TimerCancel;
    }

    // 2) 音量 / 静音
    if t.contains("静音") || t.contains("别出声") || t.contains("关掉声音") {
        let on = !(t.contains("取消静音") || t.contains("解除静音"));
        return Intent::Mute { on };
    }
    if t.contains("音量") || t.contains("声音") || t.contains("大声") || t.contains("小声") {
        if let Some(p) = t.find("调到").or_else(|| t.find("设为")).or_else(|| t.find("到")) {
            let tail = &t[p..];
            let num: String = tail
                .chars()
                .filter(|c| c.is_ascii_digit() || cn_digit(*c).is_some() || *c == '十' || *c == '百')
                .collect();
            if let Some(v) = parse_number(&num) {
                let v = if v <= 10 { v * 10 } else { v };
                return Intent::VolumeSet { percent: v.min(100) };
            }
        }
        if t.contains("大") || t.contains("高") || t.contains("响") {
            return Intent::VolumeUp;
        }
        if t.contains("小") || t.contains("低") || t.contains("轻") {
            return Intent::VolumeDown;
        }
        return Intent::VolumeUp;
    }

    // 3) 倒计时 / 计时
    if t.contains("倒计时") || t.contains("计时") || t.contains("定时") || t.contains("提醒我") {
        if let Some(ms) = parse_duration(&t) {
            let label = extract_timer_label(&t);
            return Intent::Timer { ms, label };
        }
    }

    // 4) 闹钟
    if t.contains("闹钟") || t.contains("叫我") || t.contains("喊我") || t.contains("叫醒") {
        if let Some((h, m)) = parse_clock(&t) {
            let tomorrow = t.contains("明天") || t.contains("明早");
            let weekday = if t.contains("工作日") {
                Some(vec![1, 2, 3, 4, 5])
            } else if t.contains("每天") {
                None
            } else {
                None
            };
            return Intent::Alarm { hour: h, minute: m, tomorrow, weekday, label: "闹钟".into() };
        }
    }

    // 5) 音乐 / 绘本播放控制
    if t.contains("暂停") {
        return Intent::MusicPause;
    }
    if t.contains("继续") && (t.contains("播") || t.contains("放") || t.contains("听")) {
        return Intent::MusicResume;
    }
    if t.contains("下一首") || t.contains("换一首") || t.contains("切歌") || t.contains("下一集") {
        return Intent::MusicNext;
    }

    // 绘本 / 故事直达（需排在音乐关键字“播放/放”之前）
    let is_book = t.contains("绘本")
        || ((t.contains("故事") || t.contains("有声书"))
            && (t.contains("听")
                || t.contains("放")
                || t.contains("播")
                || t.contains("讲")
                || t.contains("来")));
    if is_book {
        let random = t.contains("随便") || t.contains("随机") || t.contains("任意");
        let query = extract_book_query(&t);
        let final_random = random || query.is_none();
        return Intent::BookPlay { query, random: final_random };
    }

    if t.contains("放") && (t.contains("歌") || t.contains("音乐") || t.contains("曲"))
        || t.contains("来一首")
        || t.contains("来点音乐")
        || t.contains("听歌")
        || t.contains("播放")
    {
        let q = extract_music_query(&t);
        return Intent::MusicPlay { query: q };
    }

    // 6) 查询
    if t.contains("几点") || t.contains("现在时间") || t.contains("报时") {
        return Intent::AskTime;
    }
    if t.contains("几号") || t.contains("星期几") || t.contains("周几") || t.contains("今天日期") {
        return Intent::AskDate;
    }
    if t.contains("天气") {
        return Intent::AskWeather;
    }
    if is_web_url_query(&low) {
        return Intent::AskWebUrl;
    }

    Intent::Chat { text: raw.to_string() }
}

fn is_web_url_query(low: &str) -> bool {
    if low.chars().count() > 28
        || low.contains("百度")
        || low.contains("搜索")
        || low.contains("查一下")
    {
        return false;
    }
    const PATTERNS: [&str; 8] = [
        "后台地址", "管理地址", "网页后台", "管理后台",
        "网页地址", "管理页面", "ip地址", "ip 地址",
    ];
    PATTERNS.iter().any(|p| low.contains(p))
}

/// "10分钟后提醒我关火" → "关火"
fn extract_timer_label(t: &str) -> String {
    if let Some(p) = t.find("提醒我") {
        let tail = t[p + "提醒我".len()..].trim().to_string();
        if !tail.is_empty() {
            return tail;
        }
    }
    if let Some(p) = t.find("叫我") {
        let tail = t[p + "叫我".len()..].trim().to_string();
        if !tail.is_empty() {
            return tail;
        }
    }
    "倒计时".into()
}

/// "播放小猪佩奇下雪了绘本" → Some("小猪佩奇下雪了")；"随便放一本绘本" → None
fn extract_book_query(t: &str) -> Option<String> {
    let mut s = t.to_string();
    for w in [
        "帮我", "请", "我想", "我要", "给我", "播放", "放一本", "放个", "放", "讲一本", "讲个", "讲",
        "听一本", "听个", "听", "来一本", "来个", "来点", "随便", "随机", "任意", "一本", "一个",
        "绘本", "有声书", "故事", "好吗", "吧", "。",
    ] {
        s = s.replace(w, "");
    }
    let s = s.trim_matches(|c: char| c.is_whitespace() || c == '的').trim().to_string();
    if s.is_empty() {
        None
    } else {
        Some(s)
    }
}

/// "播放周杰伦的晴天" → Some("周杰伦的晴天")
fn extract_music_query(t: &str) -> Option<String> {
    let mut s = t.to_string();
    for w in ["播放", "放一首", "放首", "放", "来一首", "来点", "听", "歌曲", "音乐", "歌", "吧", "好吗", "。"].iter() {
        s = s.replace(w, "");
    }
    let s = s.trim().to_string();
    if s.is_empty() || s == "点" {
        None
    } else {
        Some(s)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn numbers() {
        assert_eq!(parse_number("十"), Some(10));
        assert_eq!(parse_number("十五"), Some(15));
        assert_eq!(parse_number("二十"), Some(20));
        assert_eq!(parse_number("二十五"), Some(25));
        assert_eq!(parse_number("一百"), Some(100));
        assert_eq!(parse_number("两"), Some(2));
        assert_eq!(parse_number("42"), Some(42));
        assert_eq!(parse_number("abc"), None);
    }

    #[test]
    fn durations() {
        assert_eq!(parse_duration("十分钟"), Some(600_000));
        assert_eq!(parse_duration("10分钟"), Some(600_000));
        assert_eq!(parse_duration("1小时30分"), Some(5_400_000));
        assert_eq!(parse_duration("半小时"), Some(1_800_000));
        assert_eq!(parse_duration("90秒"), Some(90_000));
        assert_eq!(parse_duration("一分半"), Some(90_000));
        assert_eq!(parse_duration("倒计时10分钟"), Some(600_000));
        assert_eq!(parse_duration("没有时间"), None);
    }

    #[test]
    fn clocks() {
        assert_eq!(parse_clock("七点"), Some((7, 0)));
        assert_eq!(parse_clock("七点半"), Some((7, 30)));
        assert_eq!(parse_clock("晚上八点"), Some((20, 0)));
        assert_eq!(parse_clock("19:30"), Some((19, 30)));
        assert_eq!(parse_clock("早上七点一刻"), Some((7, 15)));
        assert_eq!(parse_clock("下午三点"), Some((15, 0)));
    }

    #[test]
    fn timer_intent() {
        match parse("倒计时十分钟") {
            Intent::Timer { ms, .. } => assert_eq!(ms, 600_000),
            other => panic!("{:?}", other),
        }
        match parse("十分钟后提醒我关火") {
            Intent::Timer { ms, label } => {
                assert_eq!(ms, 600_000);
                assert_eq!(label, "关火");
            }
            other => panic!("{:?}", other),
        }
        match parse("帮我定个 25 分钟的计时") {
            Intent::Timer { ms, .. } => assert_eq!(ms, 1_500_000),
            other => panic!("{:?}", other),
        }
    }

    #[test]
    fn timer_cancel() {
        assert_eq!(parse("取消倒计时"), Intent::TimerCancel);
    }

    #[test]
    fn alarm_intent() {
        match parse("明天七点叫我起床") {
            Intent::Alarm { hour, minute, tomorrow, .. } => {
                assert_eq!((hour, minute, tomorrow), (7, 0, true));
            }
            other => panic!("{:?}", other),
        }
        match parse("工作日七点半闹钟") {
            Intent::Alarm { weekday, .. } => assert_eq!(weekday, Some(vec![1, 2, 3, 4, 5])),
            other => panic!("{:?}", other),
        }
    }

    #[test]
    fn music_intents() {
        assert_eq!(parse("播放周杰伦的晴天"), Intent::MusicPlay { query: Some("周杰伦的晴天".into()) });
        assert_eq!(parse("来点音乐"), Intent::MusicPlay { query: None });
        assert_eq!(parse("放首歌吧"), Intent::MusicPlay { query: None });
        assert_eq!(parse("暂停"), Intent::MusicPause);
        assert_eq!(parse("下一首"), Intent::MusicNext);
        assert_eq!(parse("停止播放"), Intent::MusicStop);
    }

    #[test]
    fn volume_intents() {
        assert_eq!(parse("音量大一点"), Intent::VolumeUp);
        assert_eq!(parse("声音小一点"), Intent::VolumeDown);
        assert_eq!(parse("音量调到 50"), Intent::VolumeSet { percent: 50 });
        assert_eq!(parse("音量调到 8"), Intent::VolumeSet { percent: 80 });
        assert_eq!(parse("静音"), Intent::Mute { on: true });
        assert_eq!(parse("取消静音"), Intent::Mute { on: false });
    }

    #[test]
    fn queries() {
        assert_eq!(parse("现在几点"), Intent::AskTime);
        assert_eq!(parse("今天星期几"), Intent::AskDate);
        assert_eq!(parse("今天天气怎么样"), Intent::AskWeather);
        assert_eq!(parse("后台地址是什么"), Intent::AskWebUrl);
        assert_eq!(parse("管理地址"), Intent::AskWebUrl);
        assert_eq!(parse("查看IP地址"), Intent::AskWebUrl);
        assert!(matches!(parse("你好小智"), Intent::Chat { .. }));
        assert!(matches!(parse("帮我在百度搜索后台地址怎么写"), Intent::Chat { .. }));
    }

    #[test]
    fn falls_back_to_chat() {
        match parse("给我讲个笑话") {
            Intent::Chat { text } => assert_eq!(text, "给我讲个笑话"),
            other => panic!("{:?}", other),
        }
        assert!(!parse("给我讲个笑话").is_local());
        assert!(parse("倒计时十分钟").is_local());
    }

    #[test]
    fn book_intents() {
        assert_eq!(
            parse("播放小猪佩奇下雪了绘本"),
            Intent::BookPlay { query: Some("小猪佩奇下雪了".into()), random: false }
        );
        assert_eq!(
            parse("随便放一本绘本"),
            Intent::BookPlay { query: None, random: true }
        );
        assert_eq!(
            parse("听故事小熊维尼"),
            Intent::BookPlay { query: Some("小熊维尼".into()), random: false }
        );
        assert_eq!(
            parse("讲个故事"),
            Intent::BookPlay { query: None, random: true }
        );
        assert!(matches!(parse("给我讲个笑话"), Intent::Chat { .. }));
        assert_eq!(
            parse("播放晴天"),
            Intent::MusicPlay { query: Some("晴天".into()) }
        );
    }

    #[test]
    fn detects_goodbye_commands() {
        assert!(is_goodbye_command("退下吧。"));
        assert!(is_goodbye_command("让你退下了，你怎么还在聆听？"));
        assert!(is_goodbye_command("再见"));
        assert!(is_goodbye_command("拜拜！"));
        assert!(is_goodbye_command("没事了，休息吧"));
        assert!(!is_goodbye_command("为什么还不说再见呢请问"));
        assert!(!is_goodbye_command("播放周杰伦的晴天"));
    }
}
