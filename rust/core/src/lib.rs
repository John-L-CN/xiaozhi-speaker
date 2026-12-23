//! 小智音箱 Rust 核心。
//!
//! 分层：`dsp`（纯算法）→ `net`（语音/天气服务）→ `state`（对话状态机与打断仲裁）
//! → `engine`（流水线编排）→ `jni_api`（给 Android 的出口）。
//! 设计原则：所有算法模块都能在 host 上 `cargo test`，不依赖 Android。

pub mod alarm;
pub mod book;
pub mod civil;
pub mod holiday;
pub mod config;
pub mod dsp;
pub mod engine;
pub mod event;
pub mod jni_api;
pub mod memory;
pub mod music;
pub mod net;
pub mod skills;
pub mod state;
pub mod tools;
pub mod xiaozhi;

/// 版本号，Java 侧自检用。
pub const VERSION: &str = env!("CARGO_PKG_VERSION");
