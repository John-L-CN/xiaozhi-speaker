//! 小智视觉服务：把相机拍到的 JPEG 上传到网关下发的视觉地址，换回文字描述。
//!
//! 设备侧只负责「声明能力 → 拍照 → 上传 → 取回文字」，图片不会塞进 MCP
//! `tools/call` 的结果里。`question` 作为普通表单字段提交，图片字段名固定为
//! `file`，认证 token 走 `Authorization: Bearer`。
//!
//! 相机采集通过注入的 [`PhotoCapture`] 完成（Android 侧由 JNI 回调实现），
//! 这样本模块的协议拼装、上传与响应解析都能在桌面单测里跑通。

use std::sync::OnceLock;

use serde_json::Value;

use crate::net::http;

/// 视觉网关下发的上传地址与访问 token。
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct VisionConfig {
    pub url: String,
    pub token: String,
}

impl VisionConfig {
    pub fn is_ready(&self) -> bool {
        is_http_url(&self.url) && !self.url.trim().is_empty()
    }
}

/// 拍照回调：入参是摄像头编号（0 通常后置，1 通常前置），返回 JPEG 原始字节。
pub type PhotoCapture = fn(i32) -> Result<Vec<u8>, String>;

static PHOTO_CAPTURE: OnceLock<PhotoCapture> = OnceLock::new();

/// 由 JNI 初始化时注入；重复调用只保留第一次的结果。
pub fn set_photo_capture(capture: PhotoCapture) {
    let _ = PHOTO_CAPTURE.set(capture);
}

pub(crate) fn photo_capture() -> Option<PhotoCapture> {
    PHOTO_CAPTURE.get().copied()
}

/// 视觉回复最多保留这么多字符，防止异常服务端把整页内容塞给模型。
const MAX_REPLY_CHARS: usize = 4000;
/// 一次 JPEG 上传的大小上限（正常 1280×960 约 200–500 KB）。
const MAX_JPEG_BYTES: usize = 8 * 1024 * 1024;

fn is_http_url(raw: &str) -> bool {
    let t = raw.trim();
    if t.len() <= 8 || t.chars().any(|c| c.is_whitespace()) {
        return false;
    }
    let lower = t.to_ascii_lowercase();
    lower.starts_with("http://") || lower.starts_with("https://")
}

/// 解析 `initialize.params.capabilities.vision` 或新版
/// `_meta.clientCapabilities.extensions["me.xiaozhi/vision"]` 里的配置。
///
/// URL 为空时返回 `None`；token 可以为空（部分网关只靠 Device-Id 鉴权）。
pub fn parse_vision_config(value: &Value) -> Option<VisionConfig> {
    let obj = value.as_object()?;
    let url = obj.get("url")?.as_str()?.trim();
    if url.is_empty() {
        return None;
    }
    let token = obj
        .get("token")
        .and_then(|x| x.as_str())
        .unwrap_or("")
        .trim()
        .to_string();
    Some(VisionConfig {
        url: url.to_string(),
        token,
    })
}

/// 仅通过相机回调采集 JPEG 并校验文件头与体积（供小智视觉和直连多模态 LLM 共用）。
pub fn capture_jpeg(camera: i32, capture: PhotoCapture) -> Result<Vec<u8>, String> {
    if camera < 0 {
        return Err("摄像头编号无效，请使用 0 或更大的编号".into());
    }
    let jpeg = capture(camera)?;
    if jpeg.len() < 4 || jpeg.len() > MAX_JPEG_BYTES {
        return Err("相机没有返回有效的照片".into());
    }
    if jpeg[0] != 0xFF || jpeg[1] != 0xD8 {
        return Err("相机返回的数据不是 JPEG 图片".into());
    }
    Ok(jpeg)
}

/// 拍照并上传，返回视觉服务给出的文字描述。
///
/// 任何一步失败都返回可直接展示给用户的中文错误，不包含上传地址或 token。
pub fn take_photo(
    question: &str,
    camera: i32,
    vision: &VisionConfig,
    device_id: &str,
    client_id: &str,
    capture: PhotoCapture,
) -> Result<String, String> {
    if !vision.is_ready() {
        return Err("视觉服务尚未就绪：网关还没有下发可用的视觉地址".into());
    }
    let jpeg = capture_jpeg(camera, capture)?;

    let ask = question.trim();
    let question = if ask.is_empty() { "请描述这张图片里的内容" } else { ask };

    let mut headers: Vec<(&str, String)> = Vec::new();
    if !vision.token.trim().is_empty() {
        headers.push(("Authorization", format!("Bearer {}", vision.token.trim())));
    }
    if !device_id.trim().is_empty() {
        headers.push(("Device-Id", device_id.trim().to_string()));
    }
    if !client_id.trim().is_empty() {
        headers.push(("Client-Id", client_id.trim().to_string()));
    }

    let resp = http::post_multipart(
        vision.url.trim(),
        &headers,
        &[("question", question.to_string())],
        Some(("file", "camera.jpg", &jpeg)),
        30_000,
    )
    .map_err(|e| format!("照片上传失败：{}", e))?;

    if !(200..300).contains(&resp.status) {
        let body = shorten(resp.text().trim());
        return if body.is_empty() {
            Err(format!("视觉服务返回 HTTP {}", resp.status))
        } else {
            Err(format!("视觉服务返回 HTTP {}：{}", resp.status, body))
        };
    }
    parse_reply(&resp.text())
}

/// 视觉服务通常返回 `{"success":true,"response":"..."}`；也兼容纯文本与
/// `{"message":"..."}`。`success:false` 时按错误处理。
pub fn parse_reply(body: &str) -> Result<String, String> {
    let raw = body.trim();
    if raw.is_empty() {
        return Err("视觉服务返回了空内容".into());
    }

    if let Ok(v) = serde_json::from_str::<Value>(raw) {
        if let Some(obj) = v.as_object() {
            let success = obj.get("success").and_then(|x| x.as_bool());
            let response = obj
                .get("response")
                .and_then(|x| x.as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .or_else(|| {
                    obj.get("text")
                        .and_then(|x| x.as_str())
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                });
            if let Some(text) = response {
                if success == Some(false) {
                    return Err(format!("视觉服务返回失败：{}", shorten(text)));
                }
                return Ok(shorten(text));
            }

            let fallback = obj
                .get("message")
                .and_then(|x| x.as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty());
            if success == Some(false) {
                return Err(format!(
                    "视觉服务返回失败：{}",
                    shorten(fallback.unwrap_or(raw))
                ));
            }
            if let Some(text) = fallback {
                return Ok(shorten(text));
            }
            return Err("视觉服务没有返回画面描述".into());
        }
    }

    Ok(shorten(raw))
}

fn shorten(text: &str) -> String {
    let t = text.trim();
    if t.chars().count() <= MAX_REPLY_CHARS {
        return t.to_string();
    }
    let mut out: String = t.chars().take(MAX_REPLY_CHARS).collect();
    out.push('…');
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_vision_config_and_rejects_empty_url() {
        let cfg = parse_vision_config(&serde_json::json!({
            "url": "https://vision.example/upload",
            "token": "abc"
        }))
        .unwrap();
        assert_eq!(cfg.url, "https://vision.example/upload");
        assert_eq!(cfg.token, "abc");
        assert!(cfg.is_ready());

        assert!(parse_vision_config(&serde_json::json!({"url": "  "})).is_none());
        assert!(parse_vision_config(&serde_json::json!({"token": "abc"})).is_none());
    }

    #[test]
    fn parses_official_and_plain_replies() {
        assert_eq!(
            parse_reply(r#"{"success":true,"response":"桌上有一只杯子"}"#).unwrap(),
            "桌上有一只杯子"
        );
        assert_eq!(parse_reply(r#"{"message":"一只猫"}"#).unwrap(), "一只猫");
        assert_eq!(parse_reply(" 纯文本描述 ").unwrap(), "纯文本描述");
        assert!(parse_reply("").is_err());
        assert!(parse_reply(r#"{"success":false,"response":"图片太小"}"#).is_err());
        assert!(parse_reply(r#"{"success":true}"#).is_err());
    }

    #[test]
    fn rejects_bad_camera_bytes_before_uploading() {
        let cfg = VisionConfig {
            url: "http://127.0.0.1:1/vision".into(),
            token: String::new(),
        };
        let err = take_photo("这是什么", -1, &cfg, "", "", |_| Ok(vec![0xFF, 0xD8])).unwrap_err();
        assert!(err.contains("编号无效"));

        let err = take_photo("这是什么", 0, &cfg, "", "", |_| Ok(b"not jpeg".to_vec())).unwrap_err();
        assert!(err.contains("JPEG"));

        let err = take_photo("这是什么", 0, &cfg, "", "", |_| Err("没有相机权限".into())).unwrap_err();
        assert!(err.contains("没有相机权限"));
    }

    #[test]
    fn uploads_multipart_with_auth_and_reads_description() {
        use std::io::{Read, Write};
        use std::net::TcpListener;
        use std::thread;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let server = thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut head = Vec::new();
            let mut buf = [0u8; 1024];
            // 读到 multipart 正文开头（请求头结束后由 Content-Length 确定正文）
            let header_end;
            loop {
                let n = stream.read(&mut buf).unwrap();
                assert!(n > 0);
                head.extend_from_slice(&buf[..n]);
                if let Some(pos) = head.windows(4).position(|w| w == b"\r\n\r\n") {
                    header_end = pos + 4;
                    break;
                }
            }
            let header_text = String::from_utf8_lossy(&head[..header_end]).to_string();
            let len = header_text
                .lines()
                .find_map(|l| {
                    let lower = l.to_ascii_lowercase();
                    lower
                        .strip_prefix("content-length:")
                        .and_then(|v| v.trim().parse::<usize>().ok())
                })
                .unwrap();
            let mut body = head[header_end..].to_vec();
            while body.len() < len {
                let n = stream.read(&mut buf).unwrap();
                if n == 0 {
                    break;
                }
                body.extend_from_slice(&buf[..n]);
            }
            let raw = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                r#"{"success":true,"response":"一只橘猫"}"#.len(),
                r#"{"success":true,"response":"一只橘猫"}"#
            );
            stream.write_all(raw.as_bytes()).unwrap();
            (header_text, body)
        });

        let cfg = VisionConfig {
            url: format!("http://{}/vision", addr),
            token: "vision-token".into(),
        };
        let desc = take_photo(
            "你看到了什么",
            1,
            &cfg,
            "02:11:22:33:44:55",
            "client-uuid",
            |cam| {
                assert_eq!(cam, 1);
                Ok(vec![0xFF, 0xD8, 0xFF, 0xD9])
            },
        )
        .unwrap();
        assert_eq!(desc, "一只橘猫");

        let (headers, body) = server.join().unwrap();
        let lower = headers.to_ascii_lowercase();
        assert!(lower.starts_with("post /vision http/1.1"));
        assert!(lower.contains("authorization: bearer vision-token"));
        assert!(lower.contains("device-id: 02:11:22:33:44:55"));
        assert!(lower.contains("client-id: client-uuid"));
        assert!(lower.contains("content-type: multipart/form-data; boundary="));
        let question_part = "name=\"question\"\r\n\r\n你看到了什么\r\n".as_bytes();
        assert!(body.windows(question_part.len()).any(|w| w == question_part));
        assert!(body.windows(b"name=\"file\"; filename=\"camera.jpg\"".len())
            .any(|w| w == b"name=\"file\"; filename=\"camera.jpg\""));
        assert!(body.windows(b"Content-Type: image/jpeg".len())
            .any(|w| w == b"Content-Type: image/jpeg"));
        assert!(body
            .windows(b"\r\n\r\n\xFF\xD8\xFF\xD9\r\n".len())
            .any(|w| w == b"\r\n\r\n\xFF\xD8\xFF\xD9\r\n"));
    }
}
