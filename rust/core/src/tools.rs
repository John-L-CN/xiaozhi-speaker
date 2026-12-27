//! 端侧直连工具层：数据驱动的设备控制与内容服务注册表。
//!
//! 所有工具使用扁平、标准的 OpenAI Function Calling 命名（动词-名词风格），
//! 由 [`TOOL_DEFS`] 统一描述并按当前配置动态决定是否挂载。

use std::sync::{Arc, Mutex};
use std::time::Instant;

use serde_json::{json, Value};

use crate::book::{self, BookPlayRequest};
use crate::camera::{self, PhotoCapture};
use crate::config::{Config, LlmCfg};
use crate::engine::{AudioPath, Shared};
use crate::event::Event;
use crate::memory;
use crate::music::{self, is_valid_http_url, Track};
use crate::net::llm::{self, LlmConfig};
use crate::net::search::{self, SearchConfig};

/// 拍照识图单次总预算（秒表/上传 + 识别），必须小于核心 45 秒思考超时。
pub const VISION_BUDGET_MS: u64 = 25_000;
/// 联网搜索总预算（多个搜索源共享）。
pub const SEARCH_BUDGET_MS: u64 = 12_000;
/// 工具默认预算（未显式传入时）。
pub const TOOL_DEFAULT_BUDGET_MS: u64 = 45_000;

/// 一次工具调用的结构化结果。
#[derive(Clone, Debug)]
pub struct ToolExecResult {
    pub content: Value,
    pub is_error: bool,
    pub ends_conversation: bool,
}

impl ToolExecResult {
    fn ok(content: Value, ends_conversation: bool) -> Self {
        Self {
            content,
            is_error: false,
            ends_conversation,
        }
    }

    fn err(content: Value) -> Self {
        Self {
            content,
            is_error: true,
            ends_conversation: false,
        }
    }
}

/// 工具挂载条件：静态注册表根据配置决定是否暴露某项能力。
#[derive(Clone, Copy, PartialEq, Eq)]
enum Mount {
    Always,
    Photo,
    Book,
    Memory,
    Search,
    Advanced,
}

/// 一条工具定义：名称、说明、参数 Schema 生成器与挂载条件。
struct ToolDef {
    name: &'static str,
    description: &'static str,
    schema: fn() -> Value,
    mount: Mount,
}

fn object_schema(properties: Value, required: &[&str]) -> Value {
    let mut schema = json!({
        "type": "object",
        "properties": properties,
    });
    if !required.is_empty() {
        schema["required"] = json!(required);
    }
    schema
}

fn schema_device_status() -> Value {
    object_schema(json!({}), &[])
}

fn schema_speaker_set_volume() -> Value {
    object_schema(
        json!({
            "volume": {
                "type": "integer",
                "minimum": 0,
                "maximum": 100,
                "description": "目标音量百分比，0 为静音，100 为最大"
            }
        }),
        &["volume"],
    )
}

fn schema_speaker_adjust_volume() -> Value {
    object_schema(
        json!({
            "direction": {
                "type": "string",
                "enum": ["up", "down", "mute", "unmute"],
                "description": "调整方向：up 调高、down 调低、mute 静音、unmute 取消静音"
            }
        }),
        &["direction"],
    )
}

fn schema_screen_set_brightness() -> Value {
    object_schema(
        json!({
            "brightness": {
                "type": "integer",
                "minimum": 0,
                "maximum": 100,
                "description": "目标亮度百分比，0 最暗，100 最亮"
            }
        }),
        &["brightness"],
    )
}

fn schema_screen_adjust_brightness() -> Value {
    object_schema(
        json!({
            "direction": {
                "type": "string",
                "enum": ["up", "down"],
                "description": "调整方向：up 调亮、down 调暗"
            }
        }),
        &["direction"],
    )
}

fn schema_screen_power() -> Value {
    object_schema(
        json!({
            "action": {
                "type": "string",
                "enum": ["on", "off"],
                "description": "屏幕开关动作：on 亮屏、off 熄屏"
            }
        }),
        &["action"],
    )
}

fn schema_app_launch() -> Value {
    object_schema(
        json!({
            "name": {
                "type": "string",
                "description": "应用名称（中文名或包名），例如：设置、相机、微信"
            }
        }),
        &["name"],
    )
}

fn schema_app_close() -> Value {
    object_schema(
        json!({
            "name": {
                "type": "string",
                "description": "可选，要关闭的应用名称或包名；留空则回到桌面"
            }
        }),
        &[],
    )
}

fn schema_music_play() -> Value {
    object_schema(
        json!({
            "keyword": {
                "type": "string",
                "description": "要搜索播放的歌曲名或关键词，例如：晴天 周杰伦"
            },
            "artist": {
                "type": "string",
                "description": "可选歌手名"
            },
            "play_mode": {
                "type": "string",
                "enum": ["order", "single", "shuffle"],
                "description": "播放模式：order 顺序播放，single 单曲循环，shuffle 随机播放"
            }
        }),
        &["keyword"],
    )
}

fn schema_music_search_playlists() -> Value {
    object_schema(
        json!({
            "query": {
                "type": "string",
                "description": "歌单主题、场景、心情或关键词，例如：睡前、助眠、开车、老歌"
            },
            "limit": {
                "type": "integer",
                "minimum": 1,
                "maximum": 10,
                "description": "返回歌单数量，默认 5"
            },
            "source": {
                "type": "string",
                "enum": ["all", "tx", "wy", "kw", "kg"],
                "description": "可选指定平台，默认 all 多平台聚合模糊匹配"
            }
        }),
        &["query"],
    )
}

fn schema_music_play_playlist() -> Value {
    object_schema(
        json!({
            "index": {
                "type": "integer",
                "minimum": 1,
                "maximum": 10,
                "description": "最近一次 music_search_playlists 返回的歌单序号（从 1 开始）"
            },
            "playlist_id": {
                "type": "string",
                "description": "可选歌单 ID（需搭配 source）"
            },
            "source": {
                "type": "string",
                "enum": ["tx", "wy", "kw", "kg"],
                "description": "可选歌单所属平台"
            },
            "keyword": {
                "type": "string",
                "description": "可选歌单名称或主题模糊关键词"
            },
            "play_mode": {
                "type": "string",
                "enum": ["order", "shuffle", "single"],
                "description": "播放模式：order 顺序播放（默认），shuffle 随机播放，single 单曲循环"
            }
        }),
        &[],
    )
}

fn schema_music_control() -> Value {
    object_schema(
        json!({
            "action": {
                "type": "string",
                "enum": ["pause", "resume", "prev", "next", "stop", "loop_single", "loop_order", "shuffle"],
                "description": "控制动作或播放模式"
            }
        }),
        &["action"],
    )
}

fn schema_audio_play_url() -> Value {
    object_schema(
        json!({
            "url": {
                "type": "string",
                "description": "完整的 http:// 或 https:// 音频流直链 URL"
            },
            "title": {
                "type": "string",
                "description": "可选曲目/章节标题"
            },
            "album": {
                "type": "string",
                "description": "可选专辑/绘本名称"
            }
        }),
        &["url"],
    )
}

fn schema_alarm_create() -> Value {
    object_schema(
        json!({
            "hour": {
                "type": "integer",
                "minimum": 0,
                "maximum": 23,
                "description": "小时（24 小时制）"
            },
            "minute": {
                "type": "integer",
                "minimum": 0,
                "maximum": 59,
                "description": "分钟"
            },
            "label": {
                "type": "string",
                "description": "闹钟备注标题"
            },
            "tomorrow": {
                "type": "boolean",
                "description": "是否指定为明天"
            }
        }),
        &["hour", "minute"],
    )
}

fn schema_book_play() -> Value {
    object_schema(
        json!({
            "query": {
                "type": "string",
                "description": "绘本或故事关键词，例如：小猪佩奇 下雪了"
            },
            "album": {
                "type": "string",
                "description": "可选绘本专辑名"
            },
            "chapter": {
                "type": "string",
                "description": "可选具体章节或故事名"
            },
            "album_id": { "type": "integer", "minimum": 1 },
            "chapter_id": { "type": "integer", "minimum": 1 },
            "index": {
                "type": "integer",
                "minimum": 1,
                "maximum": 4294967295_u32,
                "description": "可选集数（从 1 开始）"
            },
            "random": {
                "type": "boolean",
                "description": "是否随机播放一本绘本"
            },
            "resume": {
                "type": "boolean",
                "description": "是否从上次进度继续播放"
            }
        }),
        &[],
    )
}

fn schema_book_list() -> Value {
    object_schema(
        json!({
            "keyword": {
                "type": "string",
                "description": "可选筛选关键词"
            },
            "limit": {
                "type": "integer",
                "minimum": 1,
                "maximum": 50,
                "description": "返回数量上限"
            }
        }),
        &[],
    )
}

fn schema_camera_describe() -> Value {
    object_schema(
        json!({
            "question": {
                "type": "string",
                "description": "想让视觉模型回答的关于画面问题，例如「桌上有什么」「我手里拿着什么」"
            },
            "camera": {
                "type": "integer",
                "minimum": 0,
                "maximum": 2147483647,
                "description": "摄像头编号，默认 0；0 通常后置，1 通常前置"
            }
        }),
        &["question"],
    )
}

fn schema_memory_save() -> Value {
    object_schema(
        json!({
            "content": {
                "type": "string",
                "description": "要记住的简洁事实，例如：用户喜欢喝美式咖啡"
            },
            "category": {
                "type": "string",
                "enum": ["preference", "fact", "family", "habit", "other"],
                "description": "记忆分类，默认 other"
            }
        }),
        &["content"],
    )
}

fn schema_memory_delete() -> Value {
    object_schema(
        json!({
            "id": {
                "type": "string",
                "description": "可选，记忆 ID"
            },
            "keyword": {
                "type": "string",
                "description": "可选，要遗忘内容的关键词"
            }
        }),
        &[],
    )
}

fn schema_web_search() -> Value {
    object_schema(
        json!({
            "query": {
                "type": "string",
                "description": "简洁准确的中文搜索关键词"
            },
            "count": {
                "type": "integer",
                "minimum": 1,
                "maximum": 6,
                "description": "返回结果条数，默认 5"
            }
        }),
        &["query"],
    )
}

fn schema_system_display_power() -> Value {
    object_schema(
        json!({
            "action": {
                "type": "string",
                "enum": ["sleep", "lock"],
                "description": "sleep 进入设备真休眠；lock 在亮屏状态下锁屏并关闭面板"
            }
        }),
        &["action"],
    )
}

fn schema_system_nav_key() -> Value {
    object_schema(
        json!({
            "action": {
                "type": "string",
                "enum": ["back", "home", "recents"],
                "description": "系统导航：back 返回、home 回桌面、recents 最近任务"
            }
        }),
        &["action"],
    )
}

fn schema_system_media_key() -> Value {
    object_schema(
        json!({
            "action": {
                "type": "string",
                "enum": ["play_pause", "next", "prev"],
                "description": "媒体按键：play_pause 播放/暂停、next 下一首、prev 上一首"
            }
        }),
        &["action"],
    )
}

fn schema_system_volume_key() -> Value {
    object_schema(
        json!({
            "action": {
                "type": "string",
                "enum": ["volume_up", "volume_down", "volume_mute"],
                "description": "系统媒体音量按键：volume_up 加、volume_down 减、volume_mute 静音切换"
            }
        }),
        &["action"],
    )
}

fn schema_system_open_allowed_app() -> Value {
    object_schema(
        json!({
            "package": {
                "type": "string",
                "description": "本机允许清单内应用的完整包名（必须在设备端高级选项允许清单中）"
            }
        }),
        &["package"],
    )
}

/// 工具注册表：顺序即暴露给模型的顺序。
const TOOL_DEFS: &[ToolDef] = &[
    ToolDef {
        name: "device_status",
        description: "获取糖包音箱当前设备状态（版本号、对话状态、界面主题、音乐源配置、绘本服务、摄像头与连接模式）",
        schema: schema_device_status,
        mount: Mount::Always,
    },
    ToolDef {
        name: "speaker_set_volume",
        description: "设置音箱媒体播放音量（0 到 100 的整数百分比）",
        schema: schema_speaker_set_volume,
        mount: Mount::Always,
    },
    ToolDef {
        name: "speaker_adjust_volume",
        description: "相对调整音箱媒体音量：up 调高、down 调低、mute 静音、unmute 取消静音",
        schema: schema_speaker_adjust_volume,
        mount: Mount::Always,
    },
    ToolDef {
        name: "screen_set_brightness",
        description: "设置音箱屏幕亮度（0 到 100 的整数百分比）",
        schema: schema_screen_set_brightness,
        mount: Mount::Always,
    },
    ToolDef {
        name: "screen_adjust_brightness",
        description: "相对调整屏幕亮度：up 调亮一点，down 调暗一点",
        schema: schema_screen_adjust_brightness,
        mount: Mount::Always,
    },
    ToolDef {
        name: "screen_power",
        description: "打开或关闭音箱屏幕（应用层亮屏/熄屏）",
        schema: schema_screen_power,
        mount: Mount::Always,
    },
    ToolDef {
        name: "app_launch",
        description: "在音箱所在设备上打开一个已安装的应用（如设置、相机、浏览器、微信等），name 填应用中文名或包名",
        schema: schema_app_launch,
        mount: Mount::Always,
    },
    ToolDef {
        name: "app_close",
        description: "关闭设备上的应用并回到桌面；name 省略或为空表示回到桌面/关闭当前应用",
        schema: schema_app_close,
        mount: Mount::Always,
    },
    ToolDef {
        name: "music_play",
        description: "通过洛雪音乐接口搜索并播放歌曲。可传歌名、歌手名与播放模式；拿到结果后请简洁播报歌名和歌手",
        schema: schema_music_play,
        mount: Mount::Always,
    },
    ToolDef {
        name: "music_search_playlists",
        description: "按关键词模糊搜索音乐歌单，返回最多 5 个编号歌单并缓存在本地；请播报编号与名称并询问想播放哪一个",
        schema: schema_music_search_playlists,
        mount: Mount::Always,
    },
    ToolDef {
        name: "music_play_playlist",
        description: "播放指定歌单内的歌曲，支持 index、playlist_id + source 或 keyword 模糊匹配",
        schema: schema_music_play_playlist,
        mount: Mount::Always,
    },
    ToolDef {
        name: "music_control",
        description: "控制当前音乐/歌单/绘本播放：暂停、继续、上一首、下一首、停止，或切换播放模式",
        schema: schema_music_control,
        mount: Mount::Always,
    },
    ToolDef {
        name: "audio_play_url",
        description: "让音箱直接播放指定的 HTTP/HTTPS 音频直链 URL（例如绘本、故事或播客音频）",
        schema: schema_audio_play_url,
        mount: Mount::Always,
    },
    ToolDef {
        name: "alarm_create",
        description: "在音箱上新建一个闹钟",
        schema: schema_alarm_create,
        mount: Mount::Always,
    },
    ToolDef {
        name: "book_play",
        description: "从家庭绘本馆直接搜索并播放绘本或故事 MP3 音频，支持连播下一集",
        schema: schema_book_play,
        mount: Mount::Book,
    },
    ToolDef {
        name: "book_list",
        description: "列出家庭绘本馆已有的绘本专辑列表，可按关键词筛选",
        schema: schema_book_list,
        mount: Mount::Book,
    },
    ToolDef {
        name: "camera_describe",
        description: "用本机摄像头拍一张当前画面并返回画面的文字描述；适合回答「你看到了什么」「我手上拿的是什么」这类问题",
        schema: schema_camera_describe,
        mount: Mount::Photo,
    },
    ToolDef {
        name: "memory_save",
        description: "保存一条关于用户的长期记忆（喜好、家庭成员、日常习惯、重要事实），以后跨对话都会记住",
        schema: schema_memory_save,
        mount: Mount::Memory,
    },
    ToolDef {
        name: "memory_delete",
        description: "删除/遗忘一条之前记住的长期记忆；用户说「忘掉某件事」或信息已过时时调用",
        schema: schema_memory_delete,
        mount: Mount::Memory,
    },
    ToolDef {
        name: "web_search",
        description: "联网搜索最新信息（新闻、实时价格、赛事结果、近期事件、百科事实等）",
        schema: schema_web_search,
        mount: Mount::Search,
    },
    ToolDef {
        name: "system_display_power",
        description: "控制设备显示电源（真休眠或锁屏关屏）；需本机开启对应高级能力并经 Shizuku 授权",
        schema: schema_system_display_power,
        mount: Mount::Advanced,
    },
    ToolDef {
        name: "system_nav_key",
        description: "模拟系统导航键：返回、回桌面、最近任务；需本机开启导航高级能力",
        schema: schema_system_nav_key,
        mount: Mount::Advanced,
    },
    ToolDef {
        name: "system_media_key",
        description: "模拟系统媒体按键：播放/暂停、下一首、上一首；需本机开启媒体按键高级能力",
        schema: schema_system_media_key,
        mount: Mount::Advanced,
    },
    ToolDef {
        name: "system_volume_key",
        description: "调整媒体音量：volume_up 加、volume_down 减、volume_mute 静音切换（走系统音量接口并回读数值）；需本机开启音量高级能力",
        schema: schema_system_volume_key,
        mount: Mount::Advanced,
    },
    ToolDef {
        name: "system_open_allowed_app",
        description: "启动设备端高级选项允许清单内的指定应用（按完整包名）；不在清单内一律拒绝",
        schema: schema_system_open_allowed_app,
        mount: Mount::Advanced,
    },
];

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum PhotoVisionRoute {
    DeepseekWeb,
    DoubaoWeb,
    OpenAiCompatible,
}

impl PhotoVisionRoute {
    fn label(self) -> &'static str {
        match self {
            Self::DeepseekWeb => "deepseek_web",
            Self::DoubaoWeb => "doubao_web",
            Self::OpenAiCompatible => "openai_compatible",
        }
    }
}

fn default_port(scheme: &str) -> Option<u16> {
    match scheme {
        "http" => Some(80),
        "https" => Some(443),
        _ => None,
    }
}

/// 解析 URL 的 (协议, 主机, 端口)，忽略路径与查询串；只接受 http/https。
fn url_origin(raw: &str) -> Option<(String, String, u16)> {
    let (scheme, rest) = raw.trim().split_once("://")?;
    let scheme = scheme.to_ascii_lowercase();
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    if authority.is_empty() {
        return None;
    }
    let host_port = authority.rsplit('@').next().unwrap_or(authority);
    if let Some(v6) = host_port.strip_prefix('[') {
        let end = v6.find(']')?;
        let host = format!("[{}]", v6[..end].to_ascii_lowercase());
        let after = &v6[end + 1..];
        let port = if after.is_empty() {
            default_port(&scheme)?
        } else {
            after.strip_prefix(':')?.parse::<u16>().ok()?
        };
        Some((scheme, host, port))
    } else if let Some((host, port)) = host_port.rsplit_once(':') {
        if host.is_empty() {
            return None;
        }
        Some((
            scheme,
            host.to_ascii_lowercase(),
            port.parse::<u16>().ok()?,
        ))
    } else {
        let port = default_port(&scheme)?;
        Some((scheme, host_port.to_ascii_lowercase(), port))
    }
}

fn same_origin(a: &str, b: &str) -> bool {
    matches!((url_origin(a), url_origin(b)), (Some(x), Some(y)) if x == y)
}

/// 独立视觉接口的凭据：
/// - 显式填写 `vision_api_key` 时始终只用它；
/// - 留空且视觉地址与主模型同源（协议 + 主机 + 端口一致）时才复用主密钥；
/// - 跨来源时不携带主密钥，免密视觉服务可以正常调用，需要鉴权的服务直接返回 401。
fn vision_api_key(llm: &LlmCfg, vision_endpoint: &str) -> String {
    if !llm.vision_api_key.trim().is_empty() {
        return llm.vision_api_key.trim().to_string();
    }
    let target = if vision_endpoint.trim().is_empty() {
        llm.endpoint.as_str()
    } else {
        vision_endpoint
    };
    if !llm.api_key.trim().is_empty() && same_origin(target, &llm.endpoint) {
        llm.api_key.trim().to_string()
    } else {
        String::new()
    }
}

/// 显式配置了独立视觉地址时优先走自定义 OpenAI 兼容视觉；否则逆向通道走各自网页原生识图。
fn photo_vision_route(provider: &str, vision_endpoint: &str) -> PhotoVisionRoute {
    if !vision_endpoint.trim().is_empty() {
        return PhotoVisionRoute::OpenAiCompatible;
    }
    match provider.trim().to_ascii_lowercase().as_str() {
        "deepseek_web" => PhotoVisionRoute::DeepseekWeb,
        "doubao_web" => PhotoVisionRoute::DoubaoWeb,
        _ => PhotoVisionRoute::OpenAiCompatible,
    }
}

/// 去掉 URL 中的查询串与用户信息，只保留展示用的协议、主机、端口与路径。
fn sanitize_endpoint(raw: &str) -> String {
    let text = raw.trim();
    let Some((scheme, rest)) = text.split_once("://") else {
        return text.split(['?', '#']).next().unwrap_or("").to_string();
    };
    let clean = rest.split(['?', '#']).next().unwrap_or("");
    let (authority, path) = match clean.find('/') {
        Some(i) => (&clean[..i], &clean[i..]),
        None => (clean, ""),
    };
    let host_port = authority.rsplit('@').next().unwrap_or(authority);
    format!("{}://{}{}", scheme, host_port, path)
}

/// 展示“实际图片接收服务”：与拍照调用使用同一套路由与凭据规则，返回可读标签和元数据。
/// 不包含任何密钥或 Cookie 内容。
pub fn vision_status_json(cfg: &Config) -> Value {
    let llm = &cfg.llm;
    if !cfg.camera.allow_photo {
        return json!({
            "ok": true,
            "enabled": false,
            "route": "off",
            "service": "",
            "model": "",
            "credential": "none",
            "label": "未开启 · 照片不会发送",
        });
    }
    match photo_vision_route(&llm.provider, &llm.vision_endpoint) {
        PhotoVisionRoute::DoubaoWeb => json!({
            "ok": true,
            "enabled": true,
            "route": "doubao_web",
            "service": "www.doubao.com",
            "model": llm.model,
            "credential": "cookie",
            "label": "豆包网页版原生识图（www.doubao.com，使用豆包登录 Cookie）",
        }),
        PhotoVisionRoute::DeepseekWeb => json!({
            "ok": true,
            "enabled": true,
            "route": "deepseek_web",
            "service": "chat.deepseek.com",
            "model": "deepseek-web",
            "credential": "token",
            "label": "DeepSeek 网页版原生识图（chat.deepseek.com，使用 DeepSeek 登录 Token）",
        }),
        PhotoVisionRoute::OpenAiCompatible => {
            let target = if llm.vision_endpoint.trim().is_empty() {
                llm.endpoint.trim().to_string()
            } else {
                llm.vision_endpoint.trim().to_string()
            };
            if target.is_empty() {
                return json!({
                    "ok": true,
                    "enabled": true,
                    "route": "unconfigured",
                    "service": "",
                    "model": "",
                    "credential": "none",
                    "label": "已开启拍照但未配置视觉服务地址（无法识图）",
                });
            }
            let model = if llm.vision_model.trim().is_empty() {
                llm.model.trim().to_string()
            } else {
                llm.vision_model.trim().to_string()
            };
            let (credential, cred_label) = if !llm.vision_api_key.trim().is_empty() {
                ("vision_key", "使用独立视觉密钥")
            } else if same_origin(&target, &llm.endpoint) {
                if llm.api_key.trim().is_empty() {
                    ("none", "未携带密钥（免密）")
                } else {
                    ("main_key_same_origin", "与主模型同源，复用主密钥")
                }
            } else if llm.api_key.trim().is_empty() {
                ("none", "未携带密钥（免密）")
            } else {
                ("none", "跨来源不复用主密钥，不携带密钥")
            };
            let shown = sanitize_endpoint(&target);
            json!({
                "ok": true,
                "enabled": true,
                "route": "openai_compatible",
                "service": shown,
                "model": model,
                "credential": credential,
                "label": format!("自定义视觉服务（{}，模型 {}，{}）", shown, if model.is_empty() { "未指定" } else { &model }, cred_label),
            })
        }
    }
}

fn mount_enabled(mount: Mount, name: &str, cfg: &Config) -> bool {
    match mount {
        Mount::Always => true,
        Mount::Photo => cfg.camera.allow_photo,
        Mount::Book => cfg.book.ready(),
        Mount::Memory => cfg.llm.memory_enabled,
        Mount::Search => should_mount_search_tool(&cfg.llm),
        Mount::Advanced => advanced_tool_enabled(name, cfg),
    }
}

fn advanced_tool_enabled(name: &str, cfg: &Config) -> bool {
    let adv = &cfg.advanced;
    if !adv.shizuku.enabled {
        return false;
    }
    match name {
        "system_display_power" => adv.caps.power,
        "system_nav_key" => adv.caps.nav,
        "system_media_key" => adv.caps.media,
        "system_volume_key" => adv.caps.volume,
        "system_open_allowed_app" => adv.caps.app_launch,
        _ => false,
    }
}

fn pkg_in_allowlist_csv(pkg: &str, csv: &str) -> bool {
    !pkg.is_empty() && csv.split(',').any(|item| item.trim() == pkg)
}

fn execute_advanced_tool(audio: &Arc<Mutex<AudioPath>>, name: &str, args: &Value) -> ToolExecResult {
    let (op, value): (&str, String) = match name {
        "system_display_power" => (
            "power",
            args.get("action").and_then(|v| v.as_str()).unwrap_or("").trim().to_string(),
        ),
        "system_nav_key" => (
            "key_nav",
            args.get("action").and_then(|v| v.as_str()).unwrap_or("").trim().to_string(),
        ),
        "system_media_key" => (
            "key_media",
            args.get("action").and_then(|v| v.as_str()).unwrap_or("").trim().to_string(),
        ),
        "system_volume_key" => (
            "key_vol",
            args.get("action").and_then(|v| v.as_str()).unwrap_or("").trim().to_string(),
        ),
        "system_open_allowed_app" => (
            "launch",
            args.get("package").and_then(|v| v.as_str()).unwrap_or("").trim().to_string(),
        ),
        _ => return ToolExecResult::err(json!({ "ok": false, "error": "未知高级能力工具" })),
    };
    {
        let cfg = audio.lock().unwrap().cfg.clone();
        if !advanced_tool_enabled(name, &cfg) {
            return ToolExecResult::err(json!({ "ok": false, "error": "该高级能力未在设备上开启" }));
        }
        if op == "launch" && !pkg_in_allowlist_csv(&value, &cfg.advanced.app_allowlist) {
            return ToolExecResult::err(json!({ "ok": false, "error": "应用不在本机允许清单内" }));
        }
    }
    match crate::jni_api::call_privileged_from_core(op, &value) {
        Ok(v) => ToolExecResult::ok(v, false),
        Err(e) => ToolExecResult::err(json!({ "ok": false, "error": e })),
    }
}

/// 判断直连模式是否应对大模型请求透传原生联网搜索：
/// - 通义千问 DashScope 走原生 `enable_search: true`；
/// - 逆向豆包 / 逆向 DeepSeek 网页端自带联网不稳定（豆包请求体没有联网开关，DeepSeek 仅在
///   模型自行决定时搜索），auto 模式统一挂载本地 `web_search` 工具，只有用户显式选
///   `native` 时才透传原生联网（DeepSeek `search_enabled=true`）。
pub fn should_use_native_search(llm: &LlmCfg) -> bool {
    if !llm.web_search_enabled {
        return false;
    }
    let mode = llm.web_search_mode.trim().to_ascii_lowercase();
    if mode == "native" {
        return true;
    }
    if mode == "tool" {
        return false;
    }
    let provider = llm.provider.trim();
    // auto：通义千问 DashScope 且未单独配置第三方搜索源时走原生搜索
    let is_dashscope = provider.eq_ignore_ascii_case("qwen")
        || llm.endpoint.to_ascii_lowercase().contains("dashscope");
    let custom_search_src = !llm.search_provider.trim().is_empty()
        && !llm.search_provider.eq_ignore_ascii_case("builtin");
    is_dashscope && !custom_search_src
}

/// 判断直连模式是否应挂载 `web_search` 搜索工具。
pub fn should_mount_search_tool(llm: &LlmCfg) -> bool {
    llm.web_search_enabled && !should_use_native_search(llm)
}

/// 返回供 OpenAI Function Calling 使用的 `tools` 数组。
pub fn openai_tools_schema(audio: &Arc<Mutex<AudioPath>>) -> Vec<Value> {
    let cfg = audio.lock().unwrap().cfg.clone();
    TOOL_DEFS
        .iter()
        .filter(|def| mount_enabled(def.mount, def.name, &cfg))
        .map(|def| {
            json!({
                "type": "function",
                "function": {
                    "name": def.name,
                    "description": def.description,
                    "parameters": (def.schema)(),
                }
            })
        })
        .collect()
}

fn log_info(shared: &Arc<Shared>, msg: &str) {
    shared.push_event(Event::Log {
        level: "info".into(),
        msg: msg.into(),
    });
}

fn short_text(s: &str) -> String {
    let t = s.trim();
    if t.chars().count() <= 40 {
        return t.to_string();
    }
    format!("{}…", t.chars().take(40).collect::<String>())
}

fn pick_str(v: &Value, keys: &[&str]) -> String {
    for k in keys {
        if let Some(s) = v.get(*k).and_then(|x| x.as_str()) {
            let trimmed = s.trim();
            if !trimmed.is_empty() {
                return trimmed.to_string();
            }
        }
    }
    String::new()
}

fn pick_i32(v: &Value, keys: &[&str], default: i32) -> i32 {
    for k in keys {
        if let Some(n) = v.get(*k).and_then(|x| x.as_i64()) {
            return n.clamp(i32::MIN as i64, i32::MAX as i64) as i32;
        }
        if let Some(n) = v
            .get(*k)
            .and_then(|x| x.as_str())
            .and_then(|s| s.trim().parse::<i32>().ok())
        {
            return n;
        }
    }
    default
}

// 用实际下发的工具定义校验，避免模型漏传字段时执行默认动作。
fn validate_arguments(def: &ToolDef, args: &Value) -> Result<(), String> {
    let fields = args.as_object().ok_or("工具参数必须是 JSON 对象")?;
    let schema = (def.schema)();
    if let Some(required) = schema["required"].as_array() {
        for key in required.iter().filter_map(Value::as_str) {
            if !fields.contains_key(key) || fields[key].as_str().is_some_and(|v| v.trim().is_empty()) {
                return Err(format!("缺少必填参数 {key}"));
            }
        }
    }
    for (key, value) in fields {
        let rule = &schema["properties"][key];
        let valid = match rule["type"].as_str() {
            Some("integer") => value.as_i64().is_some_and(|n| {
                n >= rule["minimum"].as_i64().unwrap_or(i64::MIN)
                    && n <= rule["maximum"].as_i64().unwrap_or(i64::MAX)
            }),
            Some("boolean") => value.is_boolean(),
            Some("string") => value.is_string(),
            _ => return Err(format!("未定义的工具参数 {key}")),
        };
        if !valid || rule["enum"].as_array().is_some_and(|values| !values.contains(value)) {
            return Err(format!("参数 {key} 类型或取值不符合工具定义"));
        }
    }
    Ok(())
}

/// 供直连模式 LLM Function Calling 调用的入口。
pub fn call_tool_for_direct(
    shared: &Arc<Shared>,
    audio: &Arc<Mutex<AudioPath>>,
    raw_name: &str,
    raw_arguments: &str,
    capture: Option<PhotoCapture>,
) -> ToolExecResult {
    let name = raw_name.trim();
    let Ok(args) = serde_json::from_str::<Value>(raw_arguments) else {
        return ToolExecResult::err(json!({ "ok": false, "error": "工具参数不是有效 JSON" }));
    };
    execute_tool(shared, audio, name, &args, capture, TOOL_DEFAULT_BUDGET_MS)
}

/// 带剩余轮次预算的工具调用入口：网络类工具不得超过剩余预算。
pub fn call_tool_for_direct_budget(
    shared: &Arc<Shared>,
    audio: &Arc<Mutex<AudioPath>>,
    raw_name: &str,
    raw_arguments: &str,
    capture: Option<PhotoCapture>,
    budget_ms: u64,
) -> ToolExecResult {
    let name = raw_name.trim();
    let Ok(args) = serde_json::from_str::<Value>(raw_arguments) else {
        return ToolExecResult::err(json!({ "ok": false, "error": "工具参数不是有效 JSON" }));
    };
    execute_tool(shared, audio, name, &args, capture, budget_ms)
}

/// 统一工具执行内核。
pub fn execute_tool(
    shared: &Arc<Shared>,
    audio: &Arc<Mutex<AudioPath>>,
    name: &str,
    args: &Value,
    capture: Option<PhotoCapture>,
    budget_ms: u64,
) -> ToolExecResult {
    let Some(def) = TOOL_DEFS.iter().find(|def| def.name == name) else {
        return ToolExecResult::err(json!({ "ok": false, "error": "未知工具" }));
    };
    {
        let a = audio.lock().unwrap();
        let cfg = &a.cfg;
        if !mount_enabled(def.mount, def.name, cfg) {
            return ToolExecResult::err(json!({ "ok": false, "error": "该工具当前未启用" }));
        }
    }
    if let Err(reason) = validate_arguments(def, args) {
        return ToolExecResult::err(json!({ "ok": false, "error": reason }));
    }
    match name {
        "system_display_power"
        | "system_nav_key"
        | "system_media_key"
        | "system_volume_key"
        | "system_open_allowed_app" => execute_advanced_tool(audio, name, args),
        "device_status" => {
            let (cfg, state_str) = {
                let a = audio.lock().unwrap();
                (a.cfg.clone(), a.state.as_str())
            };
            ToolExecResult::ok(
                json!({
                    "ok": true,
                    "version": crate::VERSION,
                    "state": state_str,
                    "theme": cfg.ui.theme,
                    "music": {
                        "mode": cfg.music.mode,
                        "source": cfg.music.source,
                        "quality": cfg.music.quality,
                        "ready": cfg.music.ready(),
                        "sourceCount": cfg.music.sources.len(),
                        "activeSourceId": cfg.music.active_source_id
                    },
                    "book": {
                        "enabled": cfg.book.enabled,
                        "ready": cfg.book.ready()
                    },
                    "camera": {
                        "allowPhoto": cfg.camera.allow_photo
                    }
                }),
                false,
            )
        }
        "speaker_adjust_volume" => {
            let dir = pick_str(args, &["direction", "action", "how"]).to_lowercase();
            let intent = match dir.as_str() {
                "up" | "raise" | "increase" | "higher" | "调高" | "大" | "大一点" => "volumeUp",
                "down" | "lower" | "decrease" | "smaller" | "调低" | "小" | "小一点" => "volumeDown",
                "mute" | "静音" => {
                    audio.lock().unwrap().end_after_playback = true;
                    shared.push_event(Event::Skill {
                        intent: json!({ "intent": "mute", "on": true, "silent": true }),
                    });
                    return ToolExecResult::ok(json!({ "ok": true, "direction": "mute" }), true);
                }
                "unmute" | "取消静音" | "解除静音" => {
                    audio.lock().unwrap().end_after_playback = true;
                    shared.push_event(Event::Skill {
                        intent: json!({ "intent": "mute", "on": false, "silent": true }),
                    });
                    return ToolExecResult::ok(json!({ "ok": true, "direction": "unmute" }), true);
                }
                _ => {
                    return ToolExecResult::err(
                        json!({ "ok": false, "error": format!("不支持的音量调整方向: {}", dir) }),
                    );
                }
            };
            audio.lock().unwrap().end_after_playback = true;
            shared.push_event(Event::Skill {
                intent: json!({ "intent": intent, "silent": true }),
            });
            ToolExecResult::ok(
                json!({
                    "ok": true,
                    "direction": dir,
                    "message": "已调整音量"
                }),
                true,
            )
        }
        "screen_set_brightness" => {
            let raw = args
                .get("brightness")
                .or_else(|| args.get("percent"))
                .and_then(|x| x.as_i64())
                .unwrap_or(-1);
            if !(0..=100).contains(&raw) {
                return ToolExecResult::err(
                    json!({ "ok": false, "error": "亮度需为 0 到 100 的整数" }),
                );
            }
            shared.push_event(Event::Skill {
                intent: json!({ "intent": "brightnessSet", "percent": raw, "silent": true }),
            });
            ToolExecResult::ok(
                json!({
                    "ok": true,
                    "brightness": raw,
                    "message": format!("已将亮度调到 {}%", raw)
                }),
                false,
            )
        }
        "screen_adjust_brightness" => {
            let dir = pick_str(args, &["direction", "action", "how"]).to_lowercase();
            let intent = match dir.as_str() {
                "up" | "raise" | "increase" | "brighter" | "调亮" | "亮" => "brightnessUp",
                "down" | "lower" | "decrease" | "dimmer" | "调暗" | "暗" => "brightnessDown",
                _ => {
                    return ToolExecResult::err(
                        json!({ "ok": false, "error": format!("不支持的亮度调整方向: {}", dir) }),
                    );
                }
            };
            shared.push_event(Event::Skill {
                intent: json!({ "intent": intent, "silent": true }),
            });
            ToolExecResult::ok(
                json!({
                    "ok": true,
                    "direction": dir,
                    "message": if intent == "brightnessUp" { "已调亮屏幕" } else { "已调暗屏幕" }
                }),
                false,
            )
        }
        "screen_power" => {
            let action = pick_str(args, &["action", "state", "on"]).to_lowercase();
            let intent = match action.as_str() {
                "on" | "open" | "wake" | "true" | "打开" | "亮屏" => "screenOn",
                "off" | "close" | "sleep" | "false" | "关闭" | "熄屏" => "screenOff",
                _ => {
                    return ToolExecResult::err(
                        json!({ "ok": false, "error": format!("不支持的屏幕动作: {}", action) }),
                    );
                }
            };
            shared.push_event(Event::Skill {
                intent: json!({ "intent": intent, "silent": true }),
            });
            ToolExecResult::ok(
                json!({
                    "ok": true,
                    "action": action,
                    "message": if intent == "screenOn" { "已打开屏幕" } else { "已关闭屏幕" }
                }),
                false,
            )
        }
        "app_launch" => {
            let name = pick_str(args, &["name", "app", "package", "package_name", "label"]);
            if name.is_empty() {
                return ToolExecResult::err(json!({ "ok": false, "error": "请提供要打开的应用名称" }));
            }
            shared.push_event(Event::Skill {
                intent: json!({ "intent": "appOpen", "name": name, "silent": true }),
            });
            ToolExecResult::ok(
                json!({
                    "ok": true,
                    "name": name,
                    "message": format!("已请求打开「{}」", name)
                }),
                false,
            )
        }
        "app_close" => {
            let name = pick_str(args, &["name", "app", "package", "package_name", "label"]);
            shared.push_event(Event::Skill {
                intent: json!({ "intent": "appClose", "name": name, "silent": true }),
            });
            ToolExecResult::ok(
                json!({
                    "ok": true,
                    "name": name,
                    "message": if name.is_empty() {
                        "已回到桌面".to_string()
                    } else {
                        format!("已请求关闭「{}」并回到桌面", name)
                    }
                }),
                false,
            )
        }
        "speaker_set_volume" => {
            let Some(raw_vol) = args["volume"].as_i64() else {
                return ToolExecResult::err(json!({"ok": false, "error": "缺少有效音量"}));
            };
            audio.lock().unwrap().end_after_playback = true;
            shared.push_event(Event::Skill {
                intent: json!({
                    "intent": "volumeSet",
                    "percent": raw_vol,
                    "silent": true
                }),
            });
            ToolExecResult::ok(json!({ "ok": true, "volume": raw_vol }), true)
        }
        "music_play" => {
            let kw = pick_str(args, &["keyword", "song", "song_name", "query", "name", "title"]);
            let artist = pick_str(args, &["artist", "singer"]);
            let query = if kw.is_empty() {
                artist.clone()
            } else if !artist.is_empty() && !kw.contains(&artist) {
                format!("{} {}", kw, artist)
            } else {
                kw
            };
            let req_mode = {
                let raw_m = pick_str(args, &["play_mode", "playMode", "mode", "loop_mode"]);
                if let Some(m) = music::normalize_play_mode(&raw_m) {
                    m.to_string()
                } else if args.get("loop").and_then(|x| x.as_bool()) == Some(true)
                    || args.get("single_loop").and_then(|x| x.as_bool()) == Some(true)
                {
                    "single".to_string()
                } else {
                    String::new()
                }
            };
            let music_cfg = { audio.lock().unwrap().cfg.music.clone() };
            if !music_cfg.ready() {
                shared.push_event(Event::error(
                    "music",
                    "还没有配置洛雪音乐源地址，请在音箱设置-音乐源里配置",
                ));
                return ToolExecResult::err(json!({
                    "ok": false,
                    "error": "还没有配置洛雪音乐源地址，请先到设置中的音乐源里填写服务地址或直链"
                }));
            }
            if query.trim().is_empty() {
                return ToolExecResult::err(json!({ "ok": false, "error": "请提供想要播放的歌曲名称" }));
            }
            if !shared.is_playing() {
                shared.push_event(Event::MusicCue {
                    text: format!("好的，现在为你搜索{}", query),
                });
            }
            match music::search_and_resolve_with_failover(&music_cfg, &query) {
                Ok(res) => {
                    let display = res.track.display();
                    let tname = res.track.name.clone();
                    let tartist = res.track.artist.clone();
                    let tsrc = res.track.source.clone();
                    let switched_id = if res.switched {
                        res.used_source_id.clone()
                    } else {
                        String::new()
                    };
                    {
                        let mut a = audio.lock().unwrap();
                        if res.switched {
                            a.cfg.music.active_source_id = res.used_source_id.clone();
                            a.cfg.music.sync_legacy_from_active();
                        }
                        a.end_after_playback = true;
                    }
                    if res.switched {
                        shared.push_event(Event::Log {
                            level: "warn".into(),
                            msg: format!("主音源不可用，已自动切换至「{}」", res.used_source_name),
                        });
                    }
                    shared.push_event(Event::MusicPlay {
                        track: res.track,
                        url: res.url,
                        tracks: res.tracks,
                        switched_source_id: switched_id,
                        play_mode: req_mode.clone(),
                        playlist_name: String::new(),
                    });
                    ToolExecResult::ok(
                        json!({
                            "ok": true,
                            "name": tname,
                            "artist": tartist,
                            "source": tsrc,
                            "play_mode": if req_mode.is_empty() { "order" } else { &req_mode },
                            "sourceName": res.used_source_name,
                            "message": if req_mode == "single" {
                                format!("已找到并准备单曲循环播放 {}", display)
                            } else {
                                format!("已找到并准备播放 {}", display)
                            }
                        }),
                        true,
                    )
                }
                Err(e) => {
                    shared.push_event(Event::error("music", &e));
                    ToolExecResult::err(json!({ "ok": false, "error": e }))
                }
            }
        }
        "music_search_playlists" => {
            let query = pick_str(args, &["query", "keyword", "q", "tag", "topic"]);
            let limit = args.get("limit").and_then(|x| x.as_u64()).unwrap_or(5).clamp(1, 10) as usize;
            let mut music_cfg = { audio.lock().unwrap().cfg.music.clone() };
            let req_src = pick_str(args, &["source"]);
            if let Some(norm) = music::normalize_source_code(&req_src) {
                music_cfg.source = norm.to_string();
            }
            if query.is_empty() {
                return ToolExecResult::err(
                    json!({ "ok": false, "error": "请提供歌单搜索关键词，如睡前、助眠、跑步或老歌" }),
                );
            }
            match music::search_playlists_fuzzy(&music_cfg, &query, limit) {
                Ok(list) => {
                    audio.lock().unwrap().last_playlists = list.clone();
                    let numbered: Vec<Value> = list
                        .iter()
                        .enumerate()
                        .map(|(i, p)| {
                            json!({
                                "index": i + 1,
                                "id": p.id,
                                "source": p.source,
                                "name": p.name,
                                "author": p.author,
                                "trackCount": p.track_count,
                                "playCount": p.play_count,
                                "desc": p.desc
                            })
                        })
                        .collect();
                    ToolExecResult::ok(
                        json!({
                            "ok": true,
                            "query": query,
                            "count": numbered.len(),
                            "playlists": numbered,
                            "hint": "请向用户简洁播报以上歌单的编号（第1个到第N个）和名称，并询问想播放哪一个，等用户回答后调用 music_play_playlist"
                        }),
                        false,
                    )
                }
                Err(e) => {
                    shared.push_event(Event::error("music", &e));
                    ToolExecResult::err(json!({ "ok": false, "error": e }))
                }
            }
        }
        "music_play_playlist" => {
            let (music_cfg, cache) = {
                let a = audio.lock().unwrap();
                (a.cfg.music.clone(), a.last_playlists.clone())
            };
            if !music_cfg.ready() {
                return ToolExecResult::err(json!({ "ok": false, "error": "音箱尚未配置可用的音乐源" }));
            }
            let pid = pick_str(args, &["playlist_id", "playlistId", "id"]);
            let psrc = pick_str(args, &["source"]);
            let kw = pick_str(args, &["keyword", "query", "name", "q"]);
            let idx = args.get("index").and_then(|x| x.as_u64()).map(|n| n as u32);
            let raw_mode = pick_str(args, &["play_mode", "playMode", "mode"]);
            let mode = music::normalize_play_mode(&raw_mode).unwrap_or("order").to_string();

            if !shared.is_playing() {
                let hint = if !kw.is_empty() {
                    format!("好的，现在为你搜索{}歌单", kw)
                } else {
                    "好的，现在为你搜索歌单".to_string()
                };
                shared.push_event(Event::MusicCue { text: hint });
            }

            let target = if !pid.is_empty() && !psrc.is_empty() {
                let cached = cache
                    .iter()
                    .find(|p| p.id == pid && p.source.eq_ignore_ascii_case(&psrc));
                Ok(music::Playlist {
                    id: pid,
                    source: music::normalize_source_code(&psrc).unwrap_or(&psrc).to_string(),
                    name: cached.map(|c| c.name.clone()).unwrap_or_else(|| {
                        if kw.is_empty() { "精选歌单".into() } else { kw.clone() }
                    }),
                    author: cached.map(|c| c.author.clone()).unwrap_or_default(),
                    track_count: cached.map(|c| c.track_count).unwrap_or(0),
                    play_count: cached.map(|c| c.play_count).unwrap_or(0),
                    desc: cached.map(|c| c.desc.clone()).unwrap_or_default(),
                })
            } else if let Some(found) = music::match_cached_playlist(&cache, idx, &kw) {
                Ok(found)
            } else if let Some(n) = idx {
                Err(if cache.is_empty() {
                    "当前还没有搜索过歌单，请先调用 music_search_playlists 搜索歌单".into()
                } else {
                    format!("上次搜索共 {} 个歌单，没有第 {} 个", cache.len(), n)
                })
            } else if !kw.is_empty() {
                match music::search_playlists_fuzzy(&music_cfg, &kw, 5) {
                    Ok(list) => {
                        audio.lock().unwrap().last_playlists = list.clone();
                        list.into_iter()
                            .next()
                            .ok_or_else(|| format!("未找到「{}」相关歌单", kw))
                    }
                    Err(e) => Err(e),
                }
            } else {
                Err("请提供歌单序号 index、playlist_id 或关键词 keyword".into())
            };

            let playlist = match target {
                Ok(p) => p,
                Err(e) => return ToolExecResult::err(json!({ "ok": false, "error": e })),
            };
            let t0 = Instant::now();
            match music::play_playlist_with_failover(&music_cfg, &playlist, &mode) {
                Ok(res) => {
                    shared.push_event(Event::Log {
                        level: "info".into(),
                        msg: format!("music playlist resolved in {}ms", t0.elapsed().as_millis()),
                    });
                    let switched_id = if res.switched {
                        res.used_source_id.clone()
                    } else {
                        String::new()
                    };
                    {
                        let mut a = audio.lock().unwrap();
                        if res.switched {
                            a.cfg.music.active_source_id = res.used_source_id.clone();
                            a.cfg.music.sync_legacy_from_active();
                        }
                        a.end_after_playback = true;
                    }
                    let first_display = res.track.display();
                    let first_name = res.track.name.clone();
                    let first_artist = res.track.artist.clone();
                    let pl_name = res.playlist.name.clone();
                    let total = res.tracks.len();
                    shared.push_event(Event::MusicPlay {
                        track: res.track,
                        url: res.url,
                        tracks: res.tracks,
                        switched_source_id: switched_id,
                        play_mode: res.play_mode.clone(),
                        playlist_name: pl_name.clone(),
                    });
                    ToolExecResult::ok(
                        json!({
                            "ok": true,
                            "playlistName": pl_name,
                            "playMode": res.play_mode,
                            "totalTracks": total,
                            "firstTrack": first_name,
                            "artist": first_artist,
                            "message": format!("即将{}歌单《{}》（共 {} 首），首播 {}",
                                if res.play_mode == "shuffle" { "随机播放" } else if res.play_mode == "single" { "单曲循环" } else { "顺序播放" },
                                pl_name, total, first_display)
                        }),
                        true,
                    )
                }
                Err(e) => {
                    shared.push_event(Event::Log {
                        level: "warn".into(),
                        msg: format!("music playlist resolve failed in {}ms: {}", t0.elapsed().as_millis(), e),
                    });
                    shared.push_event(Event::error("music", &e));
                    ToolExecResult::err(json!({ "ok": false, "error": e }))
                }
            }
        }
        "camera_describe" => {
            let cfg = { audio.lock().unwrap().cfg.clone() };
            if !cfg.camera.allow_photo {
                let msg = "用户还没有开启「允许 AI 拍照」，请先到设置中打开";
                shared.push_event(Event::error("camera", msg));
                return ToolExecResult::err(json!({ "ok": false, "error": msg }));
            }
            let capture = match capture {
                Some(f) => f,
                None => {
                    let msg = "当前设备没有可用的相机接口";
                    shared.push_event(Event::error("camera", msg));
                    return ToolExecResult::err(json!({ "ok": false, "error": msg }));
                }
            };
            let question = pick_str(args, &["question", "query", "prompt"]);
            let camera = pick_i32(args, &["camera", "camera_index", "cameraId"], 0);
            let route = photo_vision_route(&cfg.llm.provider, &cfg.llm.vision_endpoint);
            log_info(
                shared,
                &format!(
                    "直连模式调用拍照工具：camera={} question_len={} vision={}",
                    camera,
                    question.chars().count(),
                    route.label()
                ),
            );
            let jpeg = match camera::capture_jpeg(camera, capture) {
                Ok(b) => b,
                Err(e) => {
                    shared.push_event(Event::error("camera", &e));
                    return ToolExecResult::err(json!({ "ok": false, "error": e }));
                }
            };
            let vision_budget = budget_ms.min(VISION_BUDGET_MS).max(1_000);
            let vision_res = match route {
                PhotoVisionRoute::DeepseekWeb => crate::net::deepseek_web::describe_image(
                    &cfg.llm.api_key,
                    &question,
                    &jpeg,
                    vision_budget,
                ),
                PhotoVisionRoute::DoubaoWeb => crate::net::doubao_llm::describe_image(
                    &shared.files_dir(),
                    &cfg.llm.model,
                    &question,
                    &jpeg,
                    vision_budget,
                ),
                PhotoVisionRoute::OpenAiCompatible => {
                    let v_ep = if cfg.llm.vision_endpoint.trim().is_empty() {
                        cfg.llm.endpoint.clone()
                    } else {
                        cfg.llm.vision_endpoint.clone()
                    };
                    if v_ep.trim().is_empty() {
                        let msg = "未配置多模态视觉模型地址，请在直连设置中填写自定义视觉模型，或切换到逆向 DeepSeek / 逆向豆包";
                        shared.push_event(Event::error("camera", msg));
                        return ToolExecResult::err(json!({ "ok": false, "error": msg }));
                    }
                    let v_key = vision_api_key(&cfg.llm, &v_ep);
                    let v_model = if cfg.llm.vision_model.trim().is_empty() {
                        cfg.llm.model.clone()
                    } else {
                        cfg.llm.vision_model.clone()
                    };
                    let v_cfg = LlmConfig {
                        provider: "custom".to_string(),
                        files_dir: std::path::PathBuf::new(),
                        endpoint: v_ep,
                        api_key: v_key,
                        model: v_model,
                        system_prompt: String::new(),
                        max_tokens: cfg.llm.max_tokens.max(300),
                        temperature: 0.3,
                        reasoning_effort: "default".to_string(),
                        enable_native_search: false,
                        timeout_ms: vision_budget,
                    };
                    llm::describe_image(&v_cfg, &jpeg, &question)
                }
            };
            match vision_res {
                Ok(description) => ToolExecResult::ok(
                    json!({ "ok": true, "description": description, "visionSource": route.label() }),
                    false,
                ),
                Err(e) => {
                    shared.push_event(Event::error("camera", &e));
                    ToolExecResult::err(json!({ "ok": false, "error": e }))
                }
            }
        }
        "audio_play_url" => {
            let url = pick_str(args, &["url", "play_url", "audio_url", "stream_url"]);
            if !is_valid_http_url(&url) {
                return ToolExecResult::err(
                    json!({ "ok": false, "error": "请提供有效的 http:// 或 https:// 音频链接" }),
                );
            }
            let title = pick_str(args, &["title", "name", "chapter"]);
            let album = pick_str(args, &["album", "book", "artist"]);
            let track = Track {
                id: "url".into(),
                name: if title.is_empty() { "在线音频".into() } else { title.clone() },
                artist: album.clone(),
                album: album.clone(),
                source: "direct_url".into(),
                url: url.clone(),
                ..Track::default()
            };
            let display = track.display();
            audio.lock().unwrap().end_after_playback = true;
            shared.push_event(Event::MusicPlay {
                track: track.clone(),
                url,
                tracks: vec![track],
                switched_source_id: String::new(),
                play_mode: String::new(),
                playlist_name: String::new(),
            });
            ToolExecResult::ok(
                json!({
                    "ok": true,
                    "title": display,
                    "album": album,
                    "message": format!("已准备好播放 {}", display)
                }),
                true,
            )
        }
        "book_play" => {
            let book_cfg = { audio.lock().unwrap().cfg.book.clone() };
            if !book_cfg.ready() {
                shared.push_event(Event::error("book", "尚未配置并启用家庭绘本馆服务"));
                return ToolExecResult::err(
                    json!({ "ok": false, "error": "音箱尚未配置或启用家庭绘本馆服务" }),
                );
            }
            let req = BookPlayRequest {
                query: pick_str(args, &["query", "keyword", "q", "title", "book"]),
                album: pick_str(args, &["album", "album_title", "book_name"]),
                chapter: pick_str(args, &["chapter", "chapter_title"]),
                album_id: args
                    .get("album_id")
                    .or_else(|| args.get("albumId"))
                    .and_then(|x| x.as_u64())
                    .unwrap_or(0),
                chapter_id: args
                    .get("chapter_id")
                    .or_else(|| args.get("chapterId"))
                    .and_then(|x| x.as_u64())
                    .unwrap_or(0),
                index: args.get("index").and_then(|x| x.as_u64()).unwrap_or(0) as u32,
                random: args.get("random").and_then(|x| x.as_bool()).unwrap_or(false),
                resume: args.get("resume").and_then(|x| x.as_bool()).unwrap_or(false),
            };
            match book::resolve_play(&book_cfg, &req) {
                Ok(r) => {
                    audio.lock().unwrap().end_after_playback = true;
                    shared.push_event(Event::MusicPlay {
                        track: r.track,
                        url: r.url,
                        tracks: r.tracks,
                        switched_source_id: String::new(),
                        play_mode: String::new(),
                        playlist_name: String::new(),
                    });
                    ToolExecResult::ok(
                        json!({
                            "ok": true,
                            "album": r.album_title,
                            "chapter": r.chapter_title,
                            "index": r.chapter_index,
                            "totalChapters": r.total_chapters,
                            "message": format!("即将播放《{}》- {}", r.album_title, r.chapter_title)
                        }),
                        true,
                    )
                }
                Err(e) => {
                    shared.push_event(Event::error("book", &e));
                    ToolExecResult::err(json!({ "ok": false, "error": e }))
                }
            }
        }
        "book_list" => {
            let book_cfg = { audio.lock().unwrap().cfg.book.clone() };
            if !book_cfg.ready() {
                return ToolExecResult::err(
                    json!({ "ok": false, "error": "音箱尚未配置或启用家庭绘本馆服务" }),
                );
            }
            let kw = pick_str(args, &["keyword", "q", "query"]);
            let limit = args.get("limit").and_then(|x| x.as_u64()).unwrap_or(20) as u32;
            match book::list_books(&book_cfg, &kw, limit) {
                Ok(books) => ToolExecResult::ok(
                    json!({
                        "ok": true,
                        "count": books.len(),
                        "books": books
                    }),
                    false,
                ),
                Err(e) => ToolExecResult::err(json!({ "ok": false, "error": e })),
            }
        }
        "music_control" => {
            let action = pick_str(args, &["action"]);
            let skill_payload = match action.as_str() {
                "pause" => json!({ "intent": "musicPause", "silent": true }),
                "resume" | "play" => json!({ "intent": "musicResume", "silent": true }),
                "prev" | "previous" => json!({ "intent": "musicPrev", "silent": true }),
                "next" | "skip" => json!({ "intent": "musicNext", "silent": true }),
                "stop" => json!({ "intent": "musicStop", "silent": true }),
                "loop_single" | "single" | "repeat_one" => {
                    json!({ "intent": "musicPlayMode", "mode": "single", "silent": true })
                }
                "loop_order" | "order" | "repeat_all" => {
                    json!({ "intent": "musicPlayMode", "mode": "order", "silent": true })
                }
                "shuffle" | "random" => {
                    json!({ "intent": "musicPlayMode", "mode": "shuffle", "silent": true })
                }
                _ => {
                    return ToolExecResult::err(
                        json!({ "ok": false, "error": format!("不支持的音乐控制动作: {}", action) }),
                    );
                }
            };
            shared.push_event(Event::Skill {
                intent: skill_payload,
            });
            ToolExecResult::ok(json!({ "ok": true, "action": action }), false)
        }
        "alarm_create" => {
            let hour = args.get("hour").and_then(|x| x.as_i64()).unwrap_or(-1);
            let minute = args.get("minute").and_then(|x| x.as_i64()).unwrap_or(0);
            if !(0..=23).contains(&hour) || !(0..=59).contains(&minute) {
                return ToolExecResult::err(
                    json!({ "ok": false, "error": "闹钟时间无效，请提供 0-23 点和 0-59 分" }),
                );
            }
            let label = pick_str(args, &["label"]);
            let tomorrow = args.get("tomorrow").and_then(|x| x.as_bool()).unwrap_or(false);
            shared.push_event(Event::Skill {
                intent: json!({
                    "intent": "alarm",
                    "hour": hour,
                    "minute": minute,
                    "tomorrow": tomorrow,
                    "label": if label.is_empty() { "闹钟" } else { &label },
                    "silent": true
                }),
            });
            ToolExecResult::ok(
                json!({
                    "ok": true,
                    "hour": hour,
                    "minute": minute,
                    "tomorrow": tomorrow,
                    "label": label
                }),
                false,
            )
        }
        "memory_save" => {
            let content = pick_str(args, &["content", "memory", "text", "fact"]);
            let category = pick_str(args, &["category", "type"]);
            let dir = shared.files_dir();
            match memory::save(&dir, &content, &category) {
                Ok(item) => ToolExecResult::ok(
                    json!({
                        "ok": true,
                        "id": item.id,
                        "content": item.content,
                        "category": item.category,
                        "message": format!("已记住：{}", item.content)
                    }),
                    false,
                ),
                Err(e) => ToolExecResult::err(json!({ "ok": false, "error": e })),
            }
        }
        "memory_delete" => {
            let key = pick_str(args, &["id", "keyword", "content", "query"]);
            let dir = shared.files_dir();
            match memory::delete(&dir, &key) {
                Ok(n) => ToolExecResult::ok(
                    json!({
                        "ok": true,
                        "deleted": n,
                        "message": if n > 0 { format!("已删除 {} 条相关记忆", n) } else { "未找到匹配的记忆".to_string() }
                    }),
                    false,
                ),
                Err(e) => ToolExecResult::err(json!({ "ok": false, "error": e })),
            }
        }
        "web_search" => {
            let query = pick_str(args, &["query", "q", "keyword"]);
            let count = args.get("count").and_then(|x| x.as_u64()).unwrap_or(5).clamp(1, 6) as usize;
            let llm_cfg = { audio.lock().unwrap().cfg.llm.clone() };
            let search_budget = budget_ms.min(SEARCH_BUDGET_MS).max(1_000);
            let scfg = SearchConfig {
                provider: llm_cfg.search_provider,
                endpoint: llm_cfg.search_endpoint,
                api_key: llm_cfg.search_api_key,
                timeout_ms: search_budget,
            };
            log_info(
                shared,
                &format!("直连模式联网搜索：{} 字", query.chars().count()),
            );
            let search_started = std::time::Instant::now();
            let res = search::web_search_cancellable(&scfg, &query, count, &|| shared.interrupted());
            let elapsed_ms = search_started.elapsed().as_millis();
            match res {
                Ok(hits) => {
                    log_info(shared, &format!("联网搜索完成：{} 条，用时 {}ms", hits.len(), elapsed_ms));
                    ToolExecResult::ok(
                        json!({
                            "ok": true,
                            "query": query,
                            "count": hits.len(),
                            "results": hits
                        }),
                        false,
                    )
                }
                Err(e) => {
                    log_info(shared, &format!("联网搜索失败（{}ms）：{}", elapsed_ms, short_text(&e)));
                    ToolExecResult::err(json!({ "ok": false, "error": e }))
                }
            }
        }
        other => ToolExecResult::err(json!({ "ok": false, "error": format!("unknown tool: {}", other) })),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::Config;

    fn test_ctx(cfg: Config) -> (Arc<Shared>, Arc<Mutex<AudioPath>>) {
        let shared = Arc::new(Shared::new());
        let dir = std::env::temp_dir().join("tangbao-tools-test");
        let audio = Arc::new(Mutex::new(AudioPath::new_for_test(cfg, dir)));
        (shared, audio)
    }

    #[test]
    fn registry_names_are_flat_and_match_schemas() {
        let expected = [
            "device_status",
            "speaker_set_volume",
            "speaker_adjust_volume",
            "screen_set_brightness",
            "screen_adjust_brightness",
            "screen_power",
            "app_launch",
            "app_close",
            "music_play",
            "music_search_playlists",
            "music_play_playlist",
            "music_control",
            "audio_play_url",
            "alarm_create",
            "book_play",
            "book_list",
            "camera_describe",
            "memory_save",
            "memory_delete",
            "web_search",
            "system_display_power",
            "system_nav_key",
            "system_media_key",
            "system_volume_key",
            "system_open_allowed_app",
        ];
        assert_eq!(TOOL_DEFS.len(), expected.len());
        for (def, name) in TOOL_DEFS.iter().zip(expected) {
            assert_eq!(def.name, name);
            assert!(!def.name.contains('.'));
            let schema = (def.schema)();
            assert_eq!(schema["type"], "object");
            assert!(schema.get("properties").is_some());
            assert!(!def.description.is_empty());
        }
    }

    #[test]
    fn advanced_tools_default_off_and_capability_and_allowlist_gated() {
        let (_shared, audio_default) = test_ctx(Config::default());
        let default_names: Vec<String> = openai_tools_schema(&audio_default).iter()
            .filter_map(|t| t["function"]["name"].as_str().map(String::from)).collect();
        assert!(!default_names.iter().any(|n| n.starts_with("system_display_power") || n.starts_with("system_nav_key")));
        for (name, args) in [
            ("system_display_power", r#"{"action":"sleep"}"#),
            ("system_nav_key", r#"{"action":"back"}"#),
            ("system_media_key", r#"{"action":"play_pause"}"#),
            ("system_volume_key", r#"{"action":"volume_up"}"#),
            ("system_open_allowed_app", r#"{"package":"com.android.settings"}"#),
        ] {
            let res = execute_tool(&_shared, &audio_default, name, &serde_json::from_str(args).unwrap(), None, 5000);
            let text = serde_json::to_string(&res.content).unwrap_or_default();
            assert!(text.contains("未启用") || text.contains("error"), "default must reject {name}: {text}");
        }

        // 只开总开关不开单项能力仍不挂载；开单项能力但未配置清单仍拒绝越权包名。
        let mut cfg = Config::default();
        cfg.advanced.shizuku.enabled = true;
        cfg.advanced.caps.nav = true;
        cfg.advanced.caps.app_launch = true;
        cfg.advanced.app_allowlist = "com.android.settings".into();
        let (_s2, a2) = test_ctx(cfg);
        let names: Vec<String> = openai_tools_schema(&a2).iter()
            .filter_map(|t| t["function"]["name"].as_str().map(String::from)).collect();
        assert!(names.iter().any(|n| n == "system_nav_key"));
        assert!(!names.iter().any(|n| n == "system_display_power"));

        // 非法枚举参数在 JNI 之前被 schema 拒绝。
        let bad_enum = execute_tool(&_s2, &a2, "system_nav_key", &json!({"action":"shell"}), None, 5000);
        assert_eq!(bad_enum.content["ok"], json!(false));

        // 不在允许清单内的包名在 JNI 前拒绝。
        let bad_pkg = execute_tool(&_s2, &a2, "system_open_allowed_app", &json!({"package":"com.other.app"}), None, 5000);
        let bad_text = serde_json::to_string(&bad_pkg.content).unwrap();
        assert!(bad_text.contains("允许清单"), "got={bad_text}");
        assert!(pkg_in_allowlist_csv("com.android.settings", "com.android.settings, com.a.b"));
        assert!(!pkg_in_allowlist_csv("com.a", "com.a.b, com.c"));

        let parsed = Config::from_json(
            r#"{"advanced":{"shizuku":{"enabled":true},"caps":{"power":true},"appAllowlist":"com.android.settings"}}"#,
        );
        assert!(parsed.advanced.shizuku.enabled && parsed.advanced.caps.power);
        assert_eq!(parsed.advanced.app_allowlist, "com.android.settings");
    }

    #[test]
    fn openai_schema_respects_mount_gates() {
        let mut cfg = Config::default();
        cfg.camera.allow_photo = true;
        cfg.book.enabled = true;
        cfg.book.base_url = "http://127.0.0.1:3002".into();
        let (_shared, audio) = test_ctx(cfg);

        let tools = openai_tools_schema(&audio);
        let names: Vec<&str> = tools
            .iter()
            .filter_map(|t| t["function"]["name"].as_str())
            .collect();
        // 默认（逆向豆包网页版）auto 走本地 web_search 工具：
        // 14 个基础工具 + 绘本 2 + 拍照 1 + 记忆 2 + 联网搜索 1 = 20
        assert_eq!(tools.len(), 20, "names={:?}", names);
        assert!(names.contains(&"web_search"), "reverse provider must mount local search in auto mode");
        for name in [
            "music_play",
            "camera_describe",
            "book_play",
            "memory_save",
            "memory_delete",
        ] {
            assert!(names.contains(&name), "missing {} in {:?}", name, names);
        }

        // 逆向豆包 / 逆向 DeepSeek：auto 挂本地 web_search；只有显式 native 才走原生联网
        for prov in ["doubao_web", "deepseek_web"] {
            let mut c = Config::default().llm;
            c.provider = prov.into();
            assert!(!should_use_native_search(&c), "{} auto should mount local search", prov);
            assert!(should_mount_search_tool(&c));
            c.web_search_mode = "native".into();
            assert!(should_use_native_search(&c));
            assert!(!should_mount_search_tool(&c));
            c.web_search_mode = "tool".into();
            assert!(!should_use_native_search(&c));
            assert!(should_mount_search_tool(&c));
            c.web_search_mode = "auto".into();
            c.web_search_enabled = false;
            assert!(!should_use_native_search(&c));
            assert!(!should_mount_search_tool(&c));
        }
        assert!(tools.iter().all(|t| t["type"] == "function"));

        // 通义千问 auto 走原生搜索，不挂 web_search 工具
        {
            let mut a = audio.lock().unwrap();
            a.cfg.llm.provider = "qwen".into();
            a.cfg.llm.endpoint = "https://dashscope.aliyuncs.com/compatible-mode/v1".into();
        }
        assert!(should_use_native_search(&audio.lock().unwrap().cfg.llm));
        assert!(!should_mount_search_tool(&audio.lock().unwrap().cfg.llm));
        let names: Vec<String> = openai_tools_schema(&audio)
            .iter()
            .filter_map(|t| t["function"]["name"].as_str().map(str::to_string))
            .collect();
        assert!(!names.iter().any(|n| n == "web_search"));

        // 关闭摄像头/绘本/记忆后对应工具全部下线
        {
            let mut a = audio.lock().unwrap();
            a.cfg.camera.allow_photo = false;
            a.cfg.book.enabled = false;
            a.cfg.llm.memory_enabled = false;
            a.cfg.llm.web_search_enabled = false;
        }
        let names: Vec<String> = openai_tools_schema(&audio)
            .iter()
            .filter_map(|t| t["function"]["name"].as_str().map(str::to_string))
            .collect();
        assert_eq!(names.len(), 14, "names={:?}", names);
        assert!(!names.iter().any(|n| n == "camera_describe"));
    }

    #[test]
    fn invalid_tool_arguments_never_dispatch_device_actions() {
        let (shared, audio) = test_ctx(Config::default());
        for (name, args) in [
            ("speaker_set_volume", "{}"),
            ("speaker_set_volume", r#"{"volume":"20"}"#),
            ("speaker_set_volume", r#"{"volume":101}"#),
            ("screen_power", r#"{"action":"toggle"}"#),
            ("app_launch", r#"{"name":" "}"#),
            ("alarm_create", r#"{"hour":7}"#),
            ("alarm_create", r#"{"hour":7,"minute":0,"tomorrow":1}"#),
            ("app_close", "{"),
            ("app_close", "[]"),
            ("app_close", r#"{"nam":"应用"}"#),
            ("camera_describe", r#"{"question":"看看"}"#),
        ] {
            let r = call_tool_for_direct(&shared, &audio, name, args, None);
            assert!(r.is_error && !r.ends_conversation, "{name} {args}");
        }
        assert!(shared.poll_event().is_none());
        assert!(!audio.lock().unwrap().end_after_playback);
        for volume in [0, 100] {
            let args = json!({"volume":volume}).to_string();
            let r = call_tool_for_direct(&shared, &audio, "speaker_set_volume", &args, None);
            assert_eq!(r.content["volume"], volume);
        }
    }

    #[test]
    fn direct_tool_call_dispatches_device_and_alarm() {
        let (shared, audio) = test_ctx(Config::default());
        let r1 = call_tool_for_direct(&shared, &audio, "speaker_set_volume", r#"{"volume":70}"#, None);
        assert!(!r1.is_error);
        assert!(r1.ends_conversation);
        assert_eq!(r1.content["volume"], 70);

        let r2 = call_tool_for_direct(&shared, &audio, "alarm_create", r#"{"hour":7,"minute":30,"label":"起床"}"#, None);
        assert!(!r2.is_error);
        assert_eq!(r2.content["hour"], 7);

        let bad = call_tool_for_direct(&shared, &audio, "no_such_tool", "{}", None);
        assert!(bad.is_error);
    }

    #[test]
    fn direct_photo_calls_multimodal_llm_endpoint() {
        use std::io::{Read, Write};
        use std::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let srv = std::thread::spawn(move || {
            let (mut s, _) = listener.accept().unwrap();
            let _ = s.set_read_timeout(Some(std::time::Duration::from_millis(200)));
            let mut buf = [0u8; 4096];
            let mut req = Vec::new();
            while let Ok(n) = s.read(&mut buf) {
                if n == 0 {
                    break;
                }
                req.extend_from_slice(&buf[..n]);
                if req.windows(4).any(|w| w == b"\r\n\r\n") && req.len() > 200 {
                    break;
                }
            }
            let body = r#"{"choices":[{"message":{"content":"画面里有一台智能音箱"}}]}"#;
            let resp = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                body.len(),
                body
            );
            let _ = s.write_all(resp.as_bytes());
            let _ = s.flush();
            let _ = s.shutdown(std::net::Shutdown::Write);
            std::thread::sleep(std::time::Duration::from_millis(50));
        });

        let mut cfg = Config::default();
        cfg.camera.allow_photo = true;
        cfg.llm.vision_endpoint = format!("http://{}/v1", addr);
        cfg.llm.model = "gpt-4o-mini".into();
        let (shared, audio) = test_ctx(cfg);

        let res = call_tool_for_direct(
            &shared,
            &audio,
            "camera_describe",
            r#"{"question":"看到了什么","camera":0}"#,
            Some(|_| Ok(vec![0xFF, 0xD8, 0xFF, 0xD9])),
        );
        let _ = srv.join();
        assert!(!res.is_error, "unexpected error: {:?}", res.content);
        assert_eq!(res.content["description"], "画面里有一台智能音箱");
        assert_eq!(res.content["visionSource"], "openai_compatible");
    }

    #[test]
    fn camera_vision_route_prefers_custom_then_reverse_native() {
        assert_eq!(
            photo_vision_route("deepseek_web", ""),
            PhotoVisionRoute::DeepseekWeb
        );
        assert_eq!(
            photo_vision_route(" DouBao_Web ", "  "),
            PhotoVisionRoute::DoubaoWeb
        );
        assert_eq!(
            photo_vision_route("deepseek_web", "https://vision.example.com/v1"),
            PhotoVisionRoute::OpenAiCompatible
        );
        assert_eq!(
            photo_vision_route("doubao_web", "https://vision.example.com/v1"),
            PhotoVisionRoute::OpenAiCompatible
        );
        assert_eq!(
            photo_vision_route("custom", ""),
            PhotoVisionRoute::OpenAiCompatible
        );
    }

    fn mock_vision_server(body: &'static str) -> (String, std::thread::JoinHandle<String>) {
        use std::io::{Read, Write};
        use std::net::TcpListener;
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let handle = std::thread::spawn(move || {
            let (mut s, _) = listener.accept().unwrap();
            let _ = s.set_read_timeout(Some(std::time::Duration::from_millis(300)));
            let mut buf = [0u8; 4096];
            let mut req = Vec::new();
            loop {
                match s.read(&mut buf) {
                    Ok(0) => break,
                    Ok(n) => {
                        req.extend_from_slice(&buf[..n]);
                        if req.windows(4).any(|w| w == b"

") {
                            break;
                        }
                    }
                    Err(_) => break,
                }
            }
            let resp = format!(
                "HTTP/1.1 200 OK
Content-Type: application/json
Content-Length: {}
Connection: close

{}",
                body.len(),
                body
            );
            let _ = s.write_all(resp.as_bytes());
            let _ = s.flush();
            String::from_utf8_lossy(&req).to_string()
        });
        (format!("http://{}/v1", addr), handle)
    }

    fn request_header(req: &str, name: &str) -> Option<String> {
        req.lines().find_map(|line| {
            let (k, v) = line.split_once(':')?;
            k.trim()
                .eq_ignore_ascii_case(name)
                .then(|| v.trim().to_string())
        })
    }

    #[test]
    fn vision_origin_rules_separate_keys() {
        assert!(same_origin(
            "https://api.x.com/v1",
            "https://API.x.com:443/vision/v1"
        ));
        assert!(!same_origin(
            "https://api.x.com/v1",
            "http://api.x.com/v1"
        ));
        assert!(!same_origin(
            "https://api.x.com/v1",
            "https://api.x.com:8443/v1"
        ));
        assert!(!same_origin(
            "https://api.x.com/v1",
            "https://vision.x.com/v1"
        ));
        assert!(same_origin("http://[::1]:8080/a", "http://[::1]:8080/b"));
    }

    #[test]
    fn cross_origin_vision_does_not_send_main_key() {
        let (vision_url, srv) = mock_vision_server(
            r#"{"choices":[{"message":{"content":"画面里有一台智能音箱"}}]}"#,
        );
        let mut cfg = Config::default();
        cfg.camera.allow_photo = true;
        cfg.llm.endpoint = "http://127.0.0.1:9/v1".into();
        cfg.llm.api_key = "sk-main-secret".into();
        cfg.llm.vision_endpoint = vision_url;
        cfg.llm.vision_api_key = String::new();
        cfg.llm.model = "gpt-4o-mini".into();
        let (shared, audio) = test_ctx(cfg);
        let res = call_tool_for_direct(
            &shared,
            &audio,
            "camera_describe",
            r#"{"question":"看到了什么","camera":0}"#,
            Some(|_| Ok(vec![0xFF, 0xD8, 0xFF, 0xD9])),
        );
        let req = srv.join().unwrap();
        assert!(!res.is_error, "unexpected error: {:?}", res.content);
        assert!(
            request_header(&req, "authorization").is_none(),
            "跨来源不应把主密钥发给视觉服务: {}",
            req
        );
    }

    #[test]
    fn same_origin_vision_reuses_main_key_and_explicit_key_wins() {
        let (vision_url, srv) = mock_vision_server(
            r#"{"choices":[{"message":{"content":"同源复用"}}]}"#,
        );
        let mut cfg = Config::default();
        cfg.camera.allow_photo = true;
        cfg.llm.endpoint = vision_url.clone();
        cfg.llm.api_key = "sk-main".into();
        cfg.llm.vision_endpoint = format!("{}/vision", vision_url.trim_end_matches("/v1"));
        cfg.llm.model = "gpt-4o-mini".into();
        let (shared, audio) = test_ctx(cfg);
        let res = call_tool_for_direct(
            &shared,
            &audio,
            "camera_describe",
            r#"{"question":"看到了什么","camera":0}"#,
            Some(|_| Ok(vec![0xFF, 0xD8, 0xFF, 0xD9])),
        );
        let req = srv.join().unwrap();
        assert!(!res.is_error, "unexpected error: {:?}", res.content);
        assert_eq!(
            request_header(&req, "authorization").as_deref(),
            Some("Bearer sk-main")
        );

        let (vision_url, srv2) = mock_vision_server(
            r#"{"choices":[{"message":{"content":"独立密钥"}}]}"#,
        );
        let mut cfg = Config::default();
        cfg.camera.allow_photo = true;
        cfg.llm.endpoint = "http://127.0.0.1:9/v1".into();
        cfg.llm.api_key = "sk-main".into();
        cfg.llm.vision_endpoint = vision_url;
        cfg.llm.vision_api_key = "sk-vision".into();
        cfg.llm.model = "gpt-4o-mini".into();
        let (shared, audio) = test_ctx(cfg);
        let res = call_tool_for_direct(
            &shared,
            &audio,
            "camera_describe",
            r#"{"question":"看到了什么","camera":0}"#,
            Some(|_| Ok(vec![0xFF, 0xD8, 0xFF, 0xD9])),
        );
        let req = srv2.join().unwrap();
        assert!(!res.is_error, "unexpected error: {:?}", res.content);
        assert_eq!(
            request_header(&req, "authorization").as_deref(),
            Some("Bearer sk-vision")
        );
    }

    #[test]
    fn vision_status_reports_actual_receiver() {
        let mut cfg = Config::default();
        assert_eq!(vision_status_json(&cfg)["route"], "off");
        cfg.camera.allow_photo = true;
        cfg.llm.provider = "doubao_web".into();
        let v = vision_status_json(&cfg);
        assert_eq!(v["route"], "doubao_web");
        assert!(v["label"].as_str().unwrap().contains("www.doubao.com"));
        cfg.llm.provider = "deepseek_web".into();
        assert_eq!(vision_status_json(&cfg)["route"], "deepseek_web");
        cfg.llm.provider = "openai".into();
        cfg.llm.endpoint = "https://api.openai.com/v1".into();
        cfg.llm.api_key = "sk-main".into();
        cfg.llm.model = "gpt-4o-mini".into();
        let v = vision_status_json(&cfg);
        assert_eq!(v["route"], "openai_compatible");
        assert_eq!(v["service"], "https://api.openai.com/v1");
        assert_eq!(v["credential"], "main_key_same_origin");
        assert!(!serde_json::to_string(&v).unwrap().contains("sk-main"));
        cfg.llm.vision_endpoint = "https://vision.example.com/v1?key=secret".into();
        let v = vision_status_json(&cfg);
        assert_eq!(v["service"], "https://vision.example.com/v1");
        assert_eq!(v["credential"], "none");
        assert!(v["label"].as_str().unwrap().contains("跨来源"));
        assert!(!serde_json::to_string(&v).unwrap().contains("secret"));
        cfg.llm.vision_api_key = "sk-vision".into();
        assert_eq!(vision_status_json(&cfg)["credential"], "vision_key");
        cfg.llm.vision_endpoint = String::new();
        cfg.llm.endpoint = String::new();
        assert_eq!(vision_status_json(&cfg)["route"], "unconfigured");
    }

    #[test]
    fn switching_vision_service_or_disabling_photo_drops_old_credentials() {
        let (url_a, srv_a) =
            mock_vision_server(r#"{"choices":[{"message":{"content":"A"}}]}"#);
        let (url_b, srv_b) =
            mock_vision_server(r#"{"choices":[{"message":{"content":"B"}}]}"#);
        let mut cfg = Config::default();
        cfg.camera.allow_photo = true;
        cfg.llm.endpoint = "http://127.0.0.1:9/v1".into();
        cfg.llm.model = "gpt-4o-mini".into();
        cfg.llm.vision_endpoint = url_a;
        cfg.llm.vision_api_key = "key-a".into();
        let (shared, audio) = test_ctx(cfg);
        let r1 = call_tool_for_direct(
            &shared,
            &audio,
            "camera_describe",
            r#"{"question":"看"}"#,
            Some(|_| Ok(vec![0xFF, 0xD8, 0xFF, 0xD9])),
        );
        let req_a = srv_a.join().unwrap();
        assert!(!r1.is_error);
        assert_eq!(
            request_header(&req_a, "authorization").as_deref(),
            Some("Bearer key-a")
        );

        {
            let mut a = audio.lock().unwrap();
            a.cfg.llm.vision_endpoint = url_b;
            a.cfg.llm.vision_api_key = "key-b".into();
        }
        let r2 = call_tool_for_direct(
            &shared,
            &audio,
            "camera_describe",
            r#"{"question":"看"}"#,
            Some(|_| Ok(vec![0xFF, 0xD8, 0xFF, 0xD9])),
        );
        let req_b = srv_b.join().unwrap();
        assert!(!r2.is_error);
        assert_eq!(
            request_header(&req_b, "authorization").as_deref(),
            Some("Bearer key-b")
        );
        assert!(!req_b.contains("key-a"));

        {
            let mut a = audio.lock().unwrap();
            a.cfg.camera.allow_photo = false;
        }
        let r3 = call_tool_for_direct(
            &shared,
            &audio,
            "camera_describe",
            r#"{"question":"看"}"#,
            Some(|_| Ok(vec![0xFF, 0xD8, 0xFF, 0xD9])),
        );
        assert!(r3.is_error);
        let names: Vec<String> = openai_tools_schema(&audio)
            .iter()
            .filter_map(|t| t["function"]["name"].as_str().map(str::to_string))
            .collect();
        assert!(!names.iter().any(|n| n == "camera_describe"));
    }

    #[test]
    fn vision_request_respects_tool_budget() {
        use std::io::Write;
        use std::net::TcpListener;
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let srv = std::thread::spawn(move || {
            if let Ok((mut s, _)) = listener.accept() {
                std::thread::sleep(std::time::Duration::from_millis(1800));
                let _ = s.write_all(
                    b"HTTP/1.1 200 OK
Content-Type: application/json
Content-Length: 2
Connection: close

{}",
                );
            }
        });
        let mut cfg = Config::default();
        cfg.camera.allow_photo = true;
        cfg.llm.vision_endpoint = format!("http://{}/v1", addr);
        cfg.llm.model = "gpt-4o-mini".into();
        let (shared, audio) = test_ctx(cfg);
        let started = std::time::Instant::now();
        let res = call_tool_for_direct_budget(
            &shared,
            &audio,
            "camera_describe",
            r#"{"question":"看"}"#,
            Some(|_| Ok(vec![0xFF, 0xD8, 0xFF, 0xD9])),
            150,
        );
        let elapsed = started.elapsed();
        assert!(res.is_error, "慢视觉服务应在预算内失败: {:?}", res.content);
        assert!(
            elapsed < std::time::Duration::from_millis(1400),
            "elapsed={:?}",
            elapsed
        );
        let _ = srv.join();
    }
}
