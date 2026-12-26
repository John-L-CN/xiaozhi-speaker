//! 核心 → Java 的事件协议（JSON），字段名与 docs/UI_CONTRACT.md §2 对齐。

use serde::{Deserialize, Serialize};
use serde_json::Value;

fn is_zero(v: &u64) -> bool {
    *v == 0
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum Event {
    /// 状态机变化
    State { state: String, since_ms: u64 },
    /// 唤醒命中
    Wake { word: String, score: f32 },
    AsrPartial { text: String },
    AsrFinal {
        text: String,
        #[serde(default, skip_serializing_if = "is_zero")]
        turn_id: u64,
    },
    ReplyDelta {
        text: String,
        #[serde(default, skip_serializing_if = "is_zero")]
        turn_id: u64,
    },
    ReplyFinal {
        text: String,
        #[serde(default, skip_serializing_if = "is_zero")]
        turn_id: u64,
    },
    /// 播报控制：cloud → Java 拉 PCM；system → Java 调系统 TTS
    SpeakStart {
        engine: String,
        sample_rate: u32,
        #[serde(default)]
        text: String,
        #[serde(default)]
        rate: f32,
        #[serde(default, skip_serializing_if = "is_zero")]
        turn_id: u64,
    },
    /// 云端 TTS 音频流结束，等待播放器把剩余缓冲播完再发 SpeakEnd
    SpeakStreamEnd,
    SpeakEnd {
        interrupted: bool,
        #[serde(default, skip_serializing_if = "is_zero")]
        turn_id: u64,
    },
    /// 轻量本地口播提示（如「好的，现在为你搜索」）：不占用对话状态机，交由 Java SkillTts 播报
    MusicCue { text: String },
    /// 音乐搜索并取流成功，交给 Java 音乐播放器播放（可在播报完提示语后自动开播）
    MusicPlay {
        track: crate::music::Track,
        url: String,
        #[serde(default)]
        tracks: Vec<crate::music::Track>,
        #[serde(default, skip_serializing_if = "String::is_empty")]
        switched_source_id: String,
        #[serde(default, skip_serializing_if = "String::is_empty")]
        play_mode: String,
        #[serde(default, skip_serializing_if = "String::is_empty")]
        playlist_name: String,
    },
    BargeIn { mode: String, score: f32 },
    Enroll { stage: String, ok: bool, msg: String },
    Weather {
        city: String,
        temp: f32,
        code: u32,
        high: f32,
        low: f32,
        desc: String,
    },
    Error { code: String, msg: String },
    Log { level: String, msg: String },
    /// 需要让用户看到的一次性提示（主页 toast），与只进日志的 Log 区分
    Notice { level: String, msg: String },
    /// 本地技能命中（Java 执行：倒计时/音量/音乐/报时）
    Skill {
        #[serde(flatten)]
        intent: Value,
    },
    /// 音乐搜索结果
    MusicResult {
        keyword: String,
        #[serde(default)]
        tracks: Value,
    },
    /// 音乐播放地址解析结果
    MusicUrl {
        ok: bool,
        #[serde(default)]
        url: String,
        #[serde(default)]
        name: String,
        #[serde(default)]
        artist: String,
        #[serde(default)]
        msg: String,
    },
    /// 端侧识别：把这一轮录音交给 Java（Java 用 nativeTakeUtterance 取走）
    Utterance {
        #[serde(default)]
        id: u64,
        samples: u64,
        sample_rate: u32,
        #[serde(default, skip_serializing_if = "is_zero")]
        turn_id: u64,
    },
    /// 异步命令结果（test_llm / test_tts / weather_refresh …），data 字段展开到顶层
    CmdResult {
        cmd: String,
        ok: bool,
        #[serde(flatten)]
        data: Value,
    },
}

impl Event {
    pub fn to_json(&self) -> String {
        serde_json::to_string(self).unwrap_or_else(|_| "{}".to_string())
    }

    pub fn error(code: &str, msg: impl Into<String>) -> Event {
        Event::Error { code: code.to_string(), msg: msg.into() }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn event_json_contract_and_turn_id_serialization() {
        let asr = Event::AsrFinal { text: "你好".into(), turn_id: 7 }.to_json();
        let v: Value = serde_json::from_str(&asr).unwrap();
        assert_eq!(v["type"], "asr_final");
        assert_eq!(v["text"], "你好");
        assert_eq!(v["turn_id"], 7);
        // 无轮次（测试/独立命令）时省略 turn_id，保持旧客户端兼容
        let legacy = Event::ReplyFinal { text: "好".into(), turn_id: 0 }.to_json();
        assert!(!legacy.contains("turn_id"));
        let speak = Event::SpeakStart {
            engine: "cloud".into(),
            sample_rate: 24000,
            text: String::new(),
            rate: 0.0,
            turn_id: 3,
        }
        .to_json();
        let sv: Value = serde_json::from_str(&speak).unwrap();
        assert_eq!(sv["type"], "speak_start");
        assert_eq!(sv["turn_id"], 3);
        let end = Event::SpeakEnd { interrupted: false, turn_id: 3 }.to_json();
        assert!(end.contains("\"interrupted\":false") && end.contains("\"turn_id\":3"));
    }
}
