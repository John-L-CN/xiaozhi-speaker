//! 真连网页版逆向 LLM 的图片上传识图测试（默认 `cargo test` 不运行）。
//!
//! 用法（环境变量传凭据，勿把 Cookie / Token 写进命令参数或源码）：
//!   VISION_LIVE_JPEG=/path/to/photo.jpg \
//!   DEEPSEEK_USER_TOKEN=<userToken> \
//!     cargo test --test live_vision live_deepseek_vision -- --ignored --nocapture
//!
//!   VISION_LIVE_JPEG=/path/to/photo.jpg \
//!   DOUBAO_COOKIE_FILE=/path/to/cookie.txt \
//!     cargo test --test live_vision live_doubao_vision -- --ignored --nocapture

use tangbao_core::net::{deepseek_web, doubao_llm};

const PROMPT: &str = "图片左边、右边分别是什么颜色和形状？图片中间的文字编号是什么？请简短准确回答。";

#[test]
#[ignore]
fn live_deepseek_vision_image() {
    let jpeg_path = std::env::var("VISION_LIVE_JPEG").expect("set VISION_LIVE_JPEG");
    let token = std::env::var("DEEPSEEK_USER_TOKEN").expect("set DEEPSEEK_USER_TOKEN");
    let jpeg = std::fs::read(&jpeg_path).expect("read jpeg");
    let started = std::time::Instant::now();
    let text = deepseek_web::describe_image(&token, PROMPT, &jpeg, 90_000)
        .expect("deepseek_web describe_image failed");
    println!(
        "deepseek_web vision ({} ms): {}",
        started.elapsed().as_millis(),
        text
    );
    assert!(text.trim().chars().count() >= 4, "回复内容过短: {}", text);
}

#[test]
#[ignore]
fn live_doubao_vision_image() {
    let jpeg_path = std::env::var("VISION_LIVE_JPEG").expect("set VISION_LIVE_JPEG");
    let cookie_file = std::env::var("DOUBAO_COOKIE_FILE").expect("set DOUBAO_COOKIE_FILE");
    let cookie = std::fs::read_to_string(&cookie_file).expect("read cookie file");
    assert!(cookie.trim().contains("="), "cookie file looks invalid");

    let jpeg = std::fs::read(&jpeg_path).expect("read jpeg");
    let dir = std::env::temp_dir().join(format!("doubao-vision-live-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("create temp files_dir");
    let creds = serde_json::json!({
        "cookie": cookie.trim(),
        "accountHint": "live-test",
        "updatedAtMs": 0
    });
    std::fs::write(dir.join("doubao_credentials.json"), creds.to_string())
        .expect("write temp doubao_credentials.json");

    let started = std::time::Instant::now();
    let res = doubao_llm::describe_image(&dir, "doubao-fast", PROMPT, &jpeg, 90_000);
    let _ = std::fs::remove_dir_all(&dir);
    let text = res.expect("doubao_llm describe_image failed");
    println!(
        "doubao_web vision ({} ms): {}",
        started.elapsed().as_millis(),
        text
    );
    assert!(text.trim().chars().count() >= 4, "回复内容过短: {}", text);
}
