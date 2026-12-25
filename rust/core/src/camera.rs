//! 本地摄像头采集能力：只负责取 JPEG、校验体积与文件头。
//!
//! 相机由 Android 侧通过 JNI 注入回调完成；图片拿去做什么（例如直连多模态
//! 模型理解画面）由工具层决定，本模块不涉及任何网络协议。

use std::sync::OnceLock;

/// 拍照回调：入参是摄像头编号（0 通常后置，1 通常前置），返回 JPEG 原始字节。
pub type PhotoCapture = fn(i32) -> Result<Vec<u8>, String>;

static PHOTO_CAPTURE: OnceLock<PhotoCapture> = OnceLock::new();

/// 一处 JPEG 的大小上限（正常 1280×960 约 200–500 KB）。
pub const MAX_JPEG_BYTES: usize = 8 * 1024 * 1024;

/// 由 JNI 初始化时注入；重复调用只保留第一次的结果。
pub fn set_photo_capture(capture: PhotoCapture) {
    let _ = PHOTO_CAPTURE.set(capture);
}

/// 取得已注入的拍照回调。
pub fn photo_capture() -> Option<PhotoCapture> {
    PHOTO_CAPTURE.get().copied()
}

/// 通过相机回调采集一帧 JPEG，并校验摄像头编号、体积上限与 JPEG 文件头。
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn accepts_a_valid_jpeg() {
        let out = capture_jpeg(0, |cam| {
            assert_eq!(cam, 0);
            Ok(vec![0xFF, 0xD8, 0xFF, 0xD9])
        })
        .unwrap();
        assert_eq!(out, vec![0xFF, 0xD8, 0xFF, 0xD9]);
    }

    #[test]
    fn rejects_negative_camera_index() {
        let err = capture_jpeg(-1, |_| Ok(vec![0xFF, 0xD8, 0xFF, 0xD9])).unwrap_err();
        assert!(err.contains("编号无效"));
    }

    #[test]
    fn rejects_non_jpeg_and_oversized_payloads() {
        let err = capture_jpeg(0, |_| Ok(b"not jpeg".to_vec())).unwrap_err();
        assert!(err.contains("JPEG"));

        let err = capture_jpeg(0, |_| Ok(vec![0xFF, 0xD8])).unwrap_err();
        assert!(err.contains("有效"));

        fn huge_jpeg(_: i32) -> Result<Vec<u8>, String> {
            Ok(vec![0xFF; MAX_JPEG_BYTES + 1])
        }
        let err = capture_jpeg(0, huge_jpeg).unwrap_err();
        assert!(err.contains("有效"));
    }

    #[test]
    fn propagates_capture_errors() {
        let err = capture_jpeg(0, |_| Err("没有相机权限".into())).unwrap_err();
        assert_eq!(err, "没有相机权限");
    }
}
