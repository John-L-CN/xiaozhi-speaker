//! 配置模型：与 Java `SharedPreferences("xiaozhi")/config_json` 完全同构。
//! 字段语义见 docs/CONFIG.md。

use serde::{Deserialize, Serialize};

use crate::book::BookConfig;
use crate::music::MusicConfig;

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Config {
    pub wake: WakeCfg,
    pub dialog: DialogCfg,
    pub audio: AudioCfg,
    pub asr: AsrCfg,
    pub llm: LlmCfg,
    pub tts: TtsCfg,
    pub weather: WeatherCfg,
    pub ui: UiCfg,
    pub album: AlbumCfg,
    pub music: MusicConfig,
    pub book: BookConfig,
    pub skills: SkillsCfg,
    pub xiaozhi: XiaozhiCfg,
    /// Android 端自动更新开关（由 Java UpdateManager 读取；Rust 只负责保留字段）
    pub update: UpdateCfg,
    pub web: WebCfg,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct UpdateCfg {
    pub enabled: bool,
}

/// 内置局域网 Web 后台管理配置。
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct WebCfg {
    pub enabled: bool,
    pub port: u16,
    pub pin: String,
    pub show_hint: bool,
}

/// 小智 AI 云端（官方 OTA + WebSocket 协议）。
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct XiaozhiCfg {
    pub enabled: bool,
    pub ota_url: String,
    pub ws_url: String,
    pub token: String,
    pub device_mac: String,
    pub client_id: String,
    /// auto / manual / realtime（`listen_mode()` 决定实际下发行的值）
    pub mode: String,
    /// "local"（端侧 ASR 出文本后 detect）| "cloud"（上行 Opus 由云端识别）
    pub asr_mode: String,
    /// 是否允许小智调用本机相机拍照并把照片上传到视觉服务（默认关闭）
    pub allow_photo: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct SkillsCfg {
    /// 本地技能（倒计时/音量/音乐/报时）总开关
    pub enabled: bool,
    /// 播放前是否先播报歌名
    pub announce_track: bool,
}

/// 唤醒灵敏度档位（用户唯一可见的唤醒灵敏度旋钮）。
///
/// 一个档位同时决定灵敏度 → DTW 兜底阈值，Android 侧的 sherpa KWS 门限也从这张
/// 表换算；两套引擎因此对「标准 / 更灵敏 / 更保守」有完全一致的含义。
/// 表必须与 `android/.../service/WakeWords.java` 的 `LEVEL_*` 保持一致。
pub const WAKE_LEVEL_CONSERVATIVE: &str = "conservative";
pub const WAKE_LEVEL_STANDARD: &str = "standard";
pub const WAKE_LEVEL_SENSITIVE: &str = "sensitive";

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct WakeCfg {
    pub enabled: bool,
    pub threshold: f32,
    pub sensitivity: f32,
    /// 统一灵敏度档位：`conservative` / `standard` / `sensitive`。
    /// 空串 = 旧配置（沿用 sensitivity / kwsThreshold / kwsScore 原始映射）。
    pub level: String,
    pub cooldown_ms: u32,
    /// 端侧 sherpa KWS 触发门限（keywords.txt 的 `#`，0 = 按灵敏度自动换算）。
    /// 仅在没有设置 `level` 的旧配置里生效；设置了档位时由 `level` 统一换算。
    pub kws_threshold: f32,
    /// 端侧 sherpa KWS 关键词加权（keywords.txt 的 `:`，越大越容易叫醒）。
    /// 仅在没有设置 `level` 的旧配置里生效；设置了档位时固定为 2.5。
    pub kws_score: f32,
    pub words: Vec<String>,
}

impl WakeCfg {
    /// 档位字符串归一化（大小写不敏感）；未知值返回 None，等价于旧配置。
    pub fn normalize_level(level: &str) -> Option<&'static str> {
        match level.trim().to_ascii_lowercase().as_str() {
            WAKE_LEVEL_CONSERVATIVE => Some(WAKE_LEVEL_CONSERVATIVE),
            WAKE_LEVEL_STANDARD => Some(WAKE_LEVEL_STANDARD),
            WAKE_LEVEL_SENSITIVE => Some(WAKE_LEVEL_SENSITIVE),
            _ => None,
        }
    }

    /// 档位 → 灵敏度 0..1（与 Android `WakeWords.levelSensitivity` 一致）。
    pub fn level_sensitivity(level: &str) -> Option<f32> {
        match Self::normalize_level(level) {
            Some(WAKE_LEVEL_CONSERVATIVE) => Some(0.30),
            Some(WAKE_LEVEL_STANDARD) => Some(0.62),
            Some(WAKE_LEVEL_SENSITIVE) => Some(0.85),
            _ => None,
        }
    }

    /// 实际生效的灵敏度：设置了合法档位时以档位为准，否则沿用旧字段。
    pub fn effective_sensitivity(&self) -> f32 {
        Self::level_sensitivity(&self.level).unwrap_or_else(|| self.sensitivity.clamp(0.0, 1.0))
    }

    /// 端侧 KWS 实际生效的门限（与 Android WakeWords.kwsThresholdForLevel 一致）。
    /// 旧配置返回 `kws_threshold`（0 = 跟随灵敏度）。
    pub fn effective_kws_threshold(&self) -> f32 {
        match Self::normalize_level(&self.level) {
            Some(WAKE_LEVEL_CONSERVATIVE) => 0.20,
            Some(WAKE_LEVEL_STANDARD) => 0.15,
            Some(WAKE_LEVEL_SENSITIVE) => 0.12,
            _ => self.kws_threshold,
        }
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct DialogCfg {
    pub continuous: bool,
    pub followup_ms: u32,
    pub max_turns: u32,
    /// "off" | "keyword" | "any"
    pub barge_in: String,
    pub barge_ratio: f32,
    pub barge_min_ms: u32,
    pub barge_grace_ms: u32,
    /// 检测到本机没有硬件 AEC（回声远高于环境底）时，自动把「任意人声打断」
    /// 降级为「唤醒词打断」，避免平板/廉价音箱反复被自己的外放打断。
    pub barge_auto_fallback: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct AudioCfg {
    pub input_gain: f32,
    pub auto_gain: bool,
    pub aec: bool,
    pub sample_rate: u32,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct AsrCfg {
    /// "doubao"（默认，豆包输入法 ASR，内置免配置）| "openai"（OpenAI 兼容端点）
    pub provider: String,
    /// 豆包 ASR 定稿后再调「智能文字整理 / 智能纠错」做二次处理（失败沿用原始识别文本）
    pub doubao_organize: bool,
    pub endpoint: String,
    pub api_key: String,
    pub model: String,
    pub language: String,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct LlmCfg {
    /// 服务商标识："deepseek_web"（默认，逆向 DeepSeek 网页）| "doubao_web"（逆向豆包网页，Cookie 与 TTS 共用）
    /// | "tokenrhythm" | "deepseek" | "qwen" | "siliconflow" | "ark" | "openai" | "custom"
    pub provider: String,
    pub endpoint: String,
    pub api_key: String,
    pub model: String,
    pub system_prompt: String,
    pub max_tokens: u32,
    pub temperature: f32,
    /// 思考等级（OpenAI 兼容 `reasoning_effort`）：默认 "none"（关闭思考）；"default"（不传，按模型默认）| "minimal" | "low" | "medium" | "high"
    pub reasoning_effort: String,
    /// 可选多模态视觉模型配置（任一项留空时对应回退主 LLM）
    pub vision_endpoint: String,
    pub vision_api_key: String,
    pub vision_model: String,
    /// 直连模式端侧长期记忆开关（默认开启）
    pub memory_enabled: bool,
    /// 直连模式联网搜索总开关（默认开启）
    pub web_search_enabled: bool,
    /// 联网搜索轨道："auto"（默认，通义千问走原生，其余走内置工具）| "native" | "tool"
    pub web_search_mode: String,
    /// 搜索工具后端："builtin"（默认免 Key）| "bocha" | "tavily" | "searxng"
    pub search_provider: String,
    /// 自定义搜索接口地址（bocha/tavily 可留空用官方地址，searxng 必填）
    pub search_endpoint: String,
    /// 博查 / Tavily 搜索 API Key（builtin/searxng 不需要）
    pub search_api_key: String,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct TtsCfg {
    /// "doubao"（直连模式默认，逆向豆包 TTS）| "cloud"（自定义 OpenAI 兼容）| "system"（Android 系统 TTS）
    pub engine: String,
    pub endpoint: String,
    pub api_key: String,
    pub model: String,
    pub voice: String,
    pub speed: f32,
    pub rate: f32,
    /// 豆包 TTS 音色 StyleID
    pub doubao_voice: String,
    /// 豆包 TTS 语速（0.5 ~ 2.0，默认 1.0）
    pub doubao_speed: f32,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct WeatherCfg {
    pub city: String,
    pub lat: f64,
    pub lon: f64,
    pub refresh_min: u32,
    pub unit: String,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct UiCfg {
    pub subtitles: bool,
    pub caption_lines: u32,
    pub clock24h: bool,
    pub brightness: f32,
    pub night_dim: bool,
    pub keep_screen_on: bool,
    pub screen_off_min: u32,
    pub clock_style: String,
    pub theme: String,
    pub siri_effects: bool,
    /// 是否在首页显示底部歌词
    pub lyrics: bool,
    /// 歌词位置：`bottom`（默认）/ `top`
    pub lyric_position: String,
    /// 歌词对齐：`left` / `center`（默认）/ `right`
    pub lyric_align: String,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct AlbumCfg {
    pub enabled: bool,
    pub mode: String,
    pub html_source: String,
    pub video_source: String,
    pub folder: String,
    pub scale_mode: String,
    pub transition: String,
    pub motion: String,
    pub interval_sec: u32,
    pub shuffle: bool,
    pub ken_burns: bool,
    pub dim: f32,
}

impl XiaozhiCfg {
    /// 实际发给服务端的 `listen` mode。
    ///
    /// 设备端始终自己跑 VAD 并在收尾时发 `listen stop`：`auto` 会让服务端用它的 VAD
    /// 在用户句间停顿时提前出 STT（表现为「话还没说完、稍微一停顿助手就抢答」），
    /// 所以 `auto`/空值统一按 `manual` 下发；显式 `realtime` 原样透传（需服务端支持）。
    pub fn listen_mode(&self) -> &'static str {
        if self.mode.trim() == "realtime" {
            "realtime"
        } else {
            "manual"
        }
    }
}

impl Default for XiaozhiCfg {
    fn default() -> Self {
        XiaozhiCfg {
            // 小智 AI 官方云端通道已下线，仅保留字段兼容旧配置的读取。
            enabled: false,
            ota_url: "https://api.tenclass.net/xiaozhi/ota/".into(),
            ws_url: String::new(),
            token: String::new(),
            device_mac: String::new(),
            client_id: String::new(),
            // 默认 manual：本地 VAD 决定句尾，服务端不在停顿处抢先断句
            mode: "manual".into(),
            // 默认小智云端识别（上行 Opus）；端侧引擎负责内置 4 组唤醒词与自定义词
            asr_mode: "cloud".into(),
            allow_photo: false,
        }
    }
}

impl Default for SkillsCfg {
    fn default() -> Self {
        SkillsCfg {
            enabled: false,
            announce_track: true,
        }
    }
}

impl Default for UpdateCfg {
    fn default() -> Self {
        UpdateCfg { enabled: true }
    }
}

impl Default for WebCfg {
    fn default() -> Self {
        WebCfg {
            enabled: true,
            port: 8080,
            pin: String::new(),
            show_hint: true,
        }
    }
}

impl Default for Config {
    fn default() -> Self {
        Config {
            wake: WakeCfg::default(),
            dialog: DialogCfg::default(),
            audio: AudioCfg::default(),
            asr: AsrCfg::default(),
            llm: LlmCfg::default(),
            tts: TtsCfg::default(),
            weather: WeatherCfg::default(),
            ui: UiCfg::default(),
            album: AlbumCfg::default(),
            music: MusicConfig::default(),
            book: BookConfig::default(),
            skills: SkillsCfg::default(),
            xiaozhi: XiaozhiCfg::default(),
            update: UpdateCfg::default(),
            web: WebCfg::default(),
        }
    }
}

impl Default for WakeCfg {
    fn default() -> Self {
        WakeCfg {
            enabled: true,
            threshold: 0.604,
            sensitivity: 0.62,
            level: String::new(),
            cooldown_ms: 1200,
            kws_threshold: 0.15,
            kws_score: 2.5,
            words: vec![
                "糖包糖包".to_string(),
                "你好糖包".to_string(),
                "糖包你好".to_string(),
            ],
        }
    }
}

impl Default for DialogCfg {
    fn default() -> Self {
        DialogCfg {
            continuous: true,
            followup_ms: 6000,
            max_turns: 12,
            barge_in: "keyword".to_string(),
            barge_ratio: 1.55,
            barge_min_ms: 200,
            barge_grace_ms: 350,
            barge_auto_fallback: true,
        }
    }
}

impl Default for AudioCfg {
    fn default() -> Self {
        AudioCfg {
            input_gain: 2.2,
            auto_gain: true,
            aec: true,
            sample_rate: 16000,
        }
    }
}

impl Default for AsrCfg {
    fn default() -> Self {
        AsrCfg {
            provider: "doubao".to_string(),
            doubao_organize: true,
            endpoint: String::new(),
            api_key: String::new(),
            model: "whisper-1".to_string(),
            language: "zh".to_string(),
        }
    }
}

impl Default for LlmCfg {
    fn default() -> Self {
        LlmCfg {
            // 默认走逆向 DeepSeek 网页通道（无需 API Key / endpoint）；
            // 官方 DeepSeek、豆包网页等其余 provider 全部保留，可在设置里切换。
            provider: "deepseek_web".to_string(),
            endpoint: String::new(),
            api_key: String::new(),
            model: "deepseek-web".to_string(),
            system_prompt:
                "你是这台智能音箱的语音助手。回答口语化、简洁，控制在两句以内，不要使用 Markdown。"
                    .to_string(),
            max_tokens: 300,
            temperature: 0.6,
            reasoning_effort: "none".to_string(),
            vision_endpoint: String::new(),
            vision_api_key: String::new(),
            vision_model: String::new(),
            memory_enabled: true,
            web_search_enabled: true,
            web_search_mode: "auto".to_string(),
            search_provider: "builtin".to_string(),
            search_endpoint: String::new(),
            search_api_key: String::new(),
        }
    }
}

impl Default for TtsCfg {
    fn default() -> Self {
        TtsCfg {
            engine: "doubao".to_string(),
            endpoint: String::new(),
            api_key: String::new(),
            model: "tts-1".to_string(),
            voice: "alloy".to_string(),
            speed: 1.0,
            rate: 0.5,
            doubao_voice: "zh_female_wenroutaozi_uranus_bigtts".to_string(),
            doubao_speed: 1.0,
        }
    }
}

impl Default for WeatherCfg {
    fn default() -> Self {
        WeatherCfg {
            city: "北京".to_string(),
            lat: 39.9042,
            lon: 116.4074,
            refresh_min: 30,
            unit: "c".to_string(),
        }
    }
}

impl Default for UiCfg {
    fn default() -> Self {
        UiCfg {
            subtitles: true,
            caption_lines: 6,
            clock24h: true,
            brightness: 0.85,
            night_dim: true,
            keep_screen_on: true,
            screen_off_min: 0,
            clock_style: "hero".to_string(),
            theme: "light".to_string(),
            siri_effects: true,
            lyrics: true,
            lyric_position: "bottom".to_string(),
            lyric_align: "center".to_string(),
        }
    }
}

impl Default for AlbumCfg {
    fn default() -> Self {
        AlbumCfg {
            enabled: true,
            mode: "html".to_string(),
            html_source: "builtin://starry_night".to_string(),
            video_source: String::new(),
            folder: String::new(),
            scale_mode: "cover".to_string(),
            transition: "fade".to_string(),
            motion: "ken_burns".to_string(),
            interval_sec: 20,
            shuffle: true,
            ken_burns: true,
            dim: 0.22,
        }
    }
}

impl Config {
    /// 解析 JSON；任何字段缺失都用默认值补齐（前向/后向兼容）。
    pub fn from_json(json: &str) -> Config {
        serde_json::from_str(json).unwrap_or_default()
    }

    pub fn to_json(&self) -> String {
        serde_json::to_string(self).unwrap_or_else(|_| "{}".to_string())
    }

    /// 只覆盖 JSON 里出现的字段（Java 侧改一个开关时不必回传整份）。
    pub fn apply_json(&mut self, json: &str) {
        if let Ok(v) = serde_json::from_str::<serde_json::Value>(json) {
            let mut base = serde_json::to_value(&*self).unwrap_or(serde_json::Value::Null);
            merge(&mut base, v);
            if let Ok(c) = serde_json::from_value::<Config>(base) {
                *self = c;
            }
        }
    }

    /// 唤醒灵敏度 → 阈值：设置了统一档位时由档位换算，否则沿用旧 sensitivity。
    pub fn wake_threshold(&self) -> f32 {
        (0.74 - 0.22 * self.wake.effective_sensitivity()).clamp(0.35, 0.95)
    }

    /// 是否具备对话链路：逆向网页 provider 不需要 endpoint，其余 OpenAI 兼容 provider 需填地址。
    pub fn cloud_ready(&self) -> bool {
        let asr_ready = self.asr.provider.eq_ignore_ascii_case("doubao") || !self.asr.endpoint.is_empty();
        let llm_ready = self.llm_is_reverse() || !self.llm.endpoint.is_empty();
        asr_ready && llm_ready
    }

    /// 当前 LLM 是否为逆向网页通道（豆包 / DeepSeek 共用本地登录态）。
    pub fn llm_is_reverse(&self) -> bool {
        matches!(
            self.llm.provider.trim().to_ascii_lowercase().as_str(),
            "doubao_web" | "deepseek_web"
        )
    }
}

fn merge(base: &mut serde_json::Value, patch: serde_json::Value) {
    match (base, patch) {
        (serde_json::Value::Object(b), serde_json::Value::Object(p)) => {
            for (k, v) in p {
                merge(b.entry(k).or_insert(serde_json::Value::Null), v);
            }
        }
        (b, p) => *b = p,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn defaults_roundtrip() {
        let c = Config::default();
        let j = c.to_json();
        let c2 = Config::from_json(&j);
        assert_eq!(c2.dialog.barge_in, "keyword");
        assert!((c2.dialog.barge_ratio - 1.55).abs() < 1e-4);
        assert_eq!(c2.dialog.barge_min_ms, 200);
        assert_eq!(c2.dialog.barge_grace_ms, 350);
        assert!(c2.dialog.barge_auto_fallback);
        assert!((c2.audio.input_gain - 2.2).abs() < 1e-4);
        assert!(c2.audio.auto_gain);
        assert_eq!(c2.ui.caption_lines, 6);
        assert!(c2.ui.siri_effects);
        assert!(c2.ui.keep_screen_on);
        assert!(c2.album.enabled);
        assert_eq!(c2.album.mode, "html");
        assert_eq!(c2.album.html_source, "builtin://starry_night");
        assert_eq!(c2.album.scale_mode, "cover");
        assert_eq!(c2.album.transition, "fade");
        assert_eq!(c2.album.motion, "ken_burns");
        assert_eq!(c2.wake.words.len(), 3);
        assert!(c2.web.enabled);
        assert_eq!(c2.web.port, 8080);
        assert!(c2.web.pin.is_empty());
        assert!(c2.web.show_hint);
        assert!(c2.update.enabled);
    }

    #[test]
    fn partial_patch_keeps_other_fields() {
        let mut c = Config::default();
        c.apply_json(r#"{"dialog":{"bargeIn":"any"},"web":{"port":9090,"pin":"1234"}}"#);
        assert_eq!(c.dialog.barge_in, "any");
        assert!(c.dialog.continuous);
        assert_eq!(c.weather.city, "北京");
        assert_eq!(c.ui.theme, "light");
        assert_eq!(c.web.port, 9090);
        assert_eq!(c.web.pin, "1234");
        assert!(c.web.enabled);
    }

    #[test]
    fn wake_kws_tuning_round_trip() {
        let mut c = Config::default();
        assert!((c.wake.kws_threshold - 0.15).abs() < 1e-6);
        assert!((c.wake.kws_score - 2.5).abs() < 1e-6);
        c.apply_json(r#"{"wake":{"kwsThreshold":0.12,"kwsScore":3.0}}"#);
        assert!((c.wake.kws_threshold - 0.12).abs() < 1e-6);
        assert!((c.wake.kws_score - 3.0).abs() < 1e-6);
        // 老配置没有这两个字段时不能被清成 0
        c.apply_json(r#"{"wake":{"enabled":false}}"#);
        assert!((c.wake.kws_threshold - 0.12).abs() < 1e-6);
    }

    #[test]
    fn xiaozhi_listen_mode_is_manual() {
        let mut x = XiaozhiCfg::default();
        assert_eq!(x.mode, "manual");
        assert_eq!(x.listen_mode(), "manual");
        // 老配置里仍是 auto：实际下发强制 manual，避免服务端 VAD 抢答
        x.mode = "auto".into();
        assert_eq!(x.listen_mode(), "manual");
        x.mode = String::new();
        assert_eq!(x.listen_mode(), "manual");
        x.mode = "realtime".into();
        assert_eq!(x.listen_mode(), "realtime");
    }

    #[test]
    fn asr_provider_defaults_and_doubao_needs_no_endpoint() {
        let mut c = Config::default();
        assert_eq!(c.asr.provider, "doubao");
        assert!(!c.skills.enabled);
        assert!(c.asr.doubao_organize);
        // 默认 LLM 是逆向 DeepSeek 网页通道：无需 endpoint/API Key 即视为就绪
        assert!(c.llm.endpoint.is_empty());
        assert!(c.llm_is_reverse());
        assert!(c.cloud_ready());
        // 默认豆包 ASR 不需要 asr.endpoint
        c.llm.endpoint = "https://api.x/v1".into();
        c.llm.provider = "custom".into();
        assert!(c.cloud_ready());
        // 清空 openAI 兼容 endpoint 后不再就绪
        c.llm.endpoint.clear();
        assert!(!c.cloud_ready());
        c.llm.endpoint = "https://api.x/v1".into();
        assert!(c.cloud_ready());
        // 老配置无 provider 字段 → 默认豆包识别
        let c2 = Config::from_json(r#"{"asr":{"endpoint":"https://api.x/v1"}}"#);
        assert_eq!(c2.asr.provider, "doubao");
        // 切到 openai 需要 asr.endpoint
        c.apply_json(r#"{"asr":{"provider":"openai"}}"#);
        assert_eq!(c.asr.provider, "openai");
        assert!(!c.cloud_ready());
        c.asr.endpoint = "https://api.x/v1".into();
        assert!(c.cloud_ready());
        // 切回 doubao 不丢 endpoint
        c.apply_json(r#"{"asr":{"provider":"doubao"}}"#);
        assert_eq!(c.asr.provider, "doubao");
        assert_eq!(c.asr.endpoint, "https://api.x/v1");
    }

    #[test]
    fn sensitivity_maps_to_threshold() {
        let mut c = Config::default();
        c.wake.sensitivity = 0.0;
        let hi = c.wake_threshold();
        c.wake.sensitivity = 1.0;
        let lo = c.wake_threshold();
        assert!(hi > lo, "sensitivity 越大阈值越低: {} {}", hi, lo);
    }

    #[test]
    fn wake_level_unifies_dtw_and_kws_thresholds() {
        let mut c = Config::default();
        c.wake.level = "sensitive".into();
        assert!((c.wake.effective_sensitivity() - 0.85).abs() < 1e-6);
        assert!((c.wake_threshold() - 0.553).abs() < 1e-3);
        assert!((c.wake.effective_kws_threshold() - 0.12).abs() < 1e-6);

        c.wake.level = "standard".into();
        assert!((c.wake.effective_sensitivity() - 0.62).abs() < 1e-6);
        assert!((c.wake_threshold() - 0.604).abs() < 1e-3);
        assert!((c.wake.effective_kws_threshold() - 0.15).abs() < 1e-6);

        c.wake.level = "CONSERVATIVE".into();
        assert!((c.wake.effective_sensitivity() - 0.30).abs() < 1e-6);
        assert!((c.wake_threshold() - 0.674).abs() < 1e-3);
        assert!((c.wake.effective_kws_threshold() - 0.20).abs() < 1e-6);

        // 未知档位等价于旧配置：沿用 sensitivity / kwsThreshold
        c.wake.level = "bogus".into();
        c.wake.sensitivity = 0.5;
        c.wake.kws_threshold = 0.11;
        assert!((c.wake.effective_sensitivity() - 0.5).abs() < 1e-6);
        assert!((c.wake.effective_kws_threshold() - 0.11).abs() < 1e-6);
    }

    #[test]
    fn legacy_config_without_level_keeps_old_mapping() {
        let c = Config::from_json(
            r#"{"wake":{"sensitivity":0.85,"kwsThreshold":0.10,"kwsScore":3.0}}"#,
        );
        assert!(c.wake.level.is_empty());
        assert!((c.wake_threshold() - 0.553).abs() < 1e-3);
        assert!((c.wake.effective_kws_threshold() - 0.10).abs() < 1e-6);
        // 旧的手调加权同样保留（档位为空时由 Android 侧沿用 kwsScore）
        assert!((c.wake.kws_score - 3.0).abs() < 1e-6);
    }

    #[test]
    fn direct_mode_llm_and_tts_fields_roundtrip() {
        let mut c = Config::default();
        assert_eq!(c.llm.provider, "deepseek_web");
        assert!(c.llm.endpoint.is_empty());
        assert_eq!(c.llm.model, "deepseek-web");
        assert_eq!(c.llm.reasoning_effort, "none");
        assert_eq!(c.tts.engine, "doubao");
        assert!(!c.xiaozhi.enabled);
        assert!(c.llm.memory_enabled);
        assert!(c.llm.web_search_enabled);
        assert_eq!(c.llm.web_search_mode, "auto");
        assert_eq!(c.llm.search_provider, "builtin");
        assert!(c.llm.vision_endpoint.is_empty());
        assert!(c.llm.vision_api_key.is_empty());
        assert!(c.llm.vision_model.is_empty());
        assert_eq!(c.tts.doubao_voice, "zh_female_wenroutaozi_uranus_bigtts");
        assert!((c.tts.doubao_speed - 1.0).abs() < 1e-6);

        c.apply_json(
            r#"{
                "xiaozhi":{"enabled":false},
                "asr":{"provider":"doubao"},
                "llm":{
                    "provider":"tokenrhythm",
                    "endpoint":"https://tokenrhythm.studio/v1",
                    "model":"gpt-4o-mini",
                    "visionModel":"gpt-4o"
                },
                "tts":{
                    "engine":"doubao",
                    "doubaoVoice":"zh_male_nuanxinshizhe_mars_bigtts",
                    "doubaoSpeed":1.2
                }
            }"#,
        );
        assert!(!c.xiaozhi.enabled);
        assert!(c.cloud_ready());
        assert_eq!(c.llm.provider, "tokenrhythm");
        assert_eq!(c.llm.vision_model, "gpt-4o");
        assert_eq!(c.tts.engine, "doubao");
        assert_eq!(c.tts.doubao_voice, "zh_male_nuanxinshizhe_mars_bigtts");
        assert!((c.tts.doubao_speed - 1.2).abs() < 1e-6);
    }
}
