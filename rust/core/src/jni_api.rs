//! JNI 出口。函数名必须与 Java `com.xiaozhi.speaker.core.CoreBridge` 严格对应。

use std::path::PathBuf;
use std::sync::{Mutex, OnceLock};

use jni::objects::{JByteArray, JClass, JString, JShortArray};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

use crate::config::Config;
use crate::engine::Engine;

static ENGINE: OnceLock<Mutex<Option<Engine>>> = OnceLock::new();

fn slot() -> &'static Mutex<Option<Engine>> {
    ENGINE.get_or_init(|| Mutex::new(None))
}

fn with_engine<R>(f: impl FnOnce(&mut Engine) -> R) -> Option<R> {
    let mut guard = slot().lock().ok()?;
    guard.as_mut().map(f)
}

fn jstr(env: &mut JNIEnv, s: String) -> jstring {
    env.new_string(s).map(|j| j.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_xiaozhi_speaker_core_CoreBridge_nativeInit(
    mut env: JNIEnv,
    _class: JClass,
    files_dir: JString,
    config_json: JString,
) -> jboolean {
    let dir: String = env.get_string(&files_dir).map(|s| s.into()).unwrap_or_default();
    let json: String = env.get_string(&config_json).map(|s| s.into()).unwrap_or_default();
    let cfg = Config::from_json(&json);
    let mut guard = match slot().lock() {
        Ok(g) => g,
        Err(_) => return JNI_FALSE,
    };
    match guard.as_mut() {
        Some(e) => e.set_config(cfg),
        None => {
            let path = if dir.is_empty() { PathBuf::from("/tmp/xiaozhi") } else { PathBuf::from(dir) };
            *guard = Some(Engine::new(cfg, path));
        }
    }
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_com_xiaozhi_speaker_core_CoreBridge_nativeStart(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    match with_engine(|e| e.start()) {
        Some(true) => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_xiaozhi_speaker_core_CoreBridge_nativeStop(
    _env: JNIEnv,
    _class: JClass,
) {
    let _ = with_engine(|e| e.stop());
}

#[no_mangle]
pub extern "system" fn Java_com_xiaozhi_speaker_core_CoreBridge_nativePushPcm(
    env: JNIEnv,
    _class: JClass,
    buf: JShortArray,
    len: jint,
) {
    let n = len.max(0) as usize;
    if n == 0 {
        return;
    }
    let mut tmp = vec![0i16; n];
    if env.get_short_array_region(&buf, 0, &mut tmp).is_err() {
        return;
    }
    let _ = with_engine(|e| e.push_pcm(&tmp));
}

#[no_mangle]
pub extern "system" fn Java_com_xiaozhi_speaker_core_CoreBridge_nativeSetConfig(
    mut env: JNIEnv,
    _class: JClass,
    json: JString,
) {
    let s: String = env.get_string(&json).map(|v| v.into()).unwrap_or_default();
    let _ = with_engine(|e| {
        let mut cfg = e.cfg.clone();
        cfg.apply_json(&s);
        e.set_config(cfg);
    });
}

#[no_mangle]
pub extern "system" fn Java_com_xiaozhi_speaker_core_CoreBridge_nativeRequest(
    mut env: JNIEnv,
    _class: JClass,
    cmd: JString,
) -> jstring {
    let c: String = env.get_string(&cmd).map(|v| v.into()).unwrap_or_default();
    let out = with_engine(|e| e.request(&c))
        .unwrap_or_else(|| "{\"ok\":false,\"msg\":\"core not ready\"}".to_string());
    jstr(&mut env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_xiaozhi_speaker_core_CoreBridge_nativePollEvent(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let ev = with_engine(|e| e.poll_event());
    match ev {
        Some(Some(e)) => jstr(&mut env, e.to_json()),
        _ => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_xiaozhi_speaker_core_CoreBridge_nativeTtsPcmRead(
    env: JNIEnv,
    _class: JClass,
    dst: JByteArray,
) -> jint {
    let cap = env.get_array_length(&dst).unwrap_or(0) as usize;
    if cap == 0 {
        return 0;
    }
    let mut tmp = vec![0u8; cap];
    let n = with_engine(|e| e.tts_pcm_read(&mut tmp)).unwrap_or(0);
    if n == 0 {
        return 0;
    }
    let signed: Vec<i8> = tmp[..n].iter().map(|b| *b as i8).collect();
    let _ = env.set_byte_array_region(&dst, 0, &signed);
    n as jint
}

#[no_mangle]
pub extern "system" fn Java_com_xiaozhi_speaker_core_CoreBridge_nativeTtsPcmAvailable(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    with_engine(|e| e.tts_pcm_available()).unwrap_or(0) as jint
}

#[no_mangle]
pub extern "system" fn Java_com_xiaozhi_speaker_core_CoreBridge_nativeTtsPcmClear(
    _env: JNIEnv,
    _class: JClass,
) {
    let _ = with_engine(|e| e.tts_pcm_clear());
}

/// 端侧 ASR：Java 把这一轮录音取走（16k 单声道 i16），返回采样数。
#[no_mangle]
pub extern "system" fn Java_com_xiaozhi_speaker_core_CoreBridge_nativeTakeUtterance(
    env: JNIEnv,
    _class: JClass,
    dst: JShortArray,
) -> jint {
    let cap = env.get_array_length(&dst).unwrap_or(0) as usize;
    if cap == 0 {
        return 0;
    }
    let mut tmp = vec![0i16; cap];
    let n = with_engine(|e| e.take_utterance(&mut tmp)).unwrap_or(0);
    if n == 0 {
        return 0;
    }
    let _ = env.set_short_array_region(&dst, 0, &tmp[..n]);
    n as jint
}

#[no_mangle]
pub extern "system" fn Java_com_xiaozhi_speaker_core_CoreBridge_nativeTtsOpusNext(
    env: JNIEnv,
    _class: JClass,
    dst: JByteArray,
) -> jint {
    let cap = env.get_array_length(&dst).unwrap_or(0) as usize;
    if cap == 0 {
        return 0;
    }
    let mut tmp = vec![0u8; cap];
    let n = with_engine(|e| e.tts_opus_next(&mut tmp)).unwrap_or(0);
    if n == 0 {
        return 0;
    }
    let signed: Vec<i8> = tmp[..n].iter().map(|b| *b as i8).collect();
    let _ = env.set_byte_array_region(&dst, 0, &signed);
    n as jint
}

#[no_mangle]
pub extern "system" fn Java_com_xiaozhi_speaker_core_CoreBridge_nativeTtsOpusAvailable(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    with_engine(|e| e.tts_opus_available()).unwrap_or(0) as jint
}

/// Java 把 60ms 麦克风音频编码成 Opus 后塞进来，由核心转发到小智。
#[no_mangle]
pub extern "system" fn Java_com_xiaozhi_speaker_core_CoreBridge_nativePushMicOpus(
    env: JNIEnv,
    _class: JClass,
    src: JByteArray,
    len: jint,
) {
    let n = len.max(0) as usize;
    if n == 0 {
        return;
    }
    let cap = env.get_array_length(&src).unwrap_or(0) as usize;
    let n = n.min(cap);
    let mut tmp = vec![0i8; n];
    if env.get_byte_array_region(&src, 0, &mut tmp).is_err() {
        return;
    }
    let bytes: Vec<u8> = tmp.iter().map(|b| *b as u8).collect();
    let _ = with_engine(|e| e.push_mic_opus(&bytes));
}

#[no_mangle]
pub extern "system" fn Java_com_xiaozhi_speaker_core_CoreBridge_nativeXzStatus(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let out = with_engine(|e| e.request("{\"cmd\":\"xz_status\"}"))
        .unwrap_or_else(|| "{\"ok\":false}".to_string());
    jstr(&mut env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_xiaozhi_speaker_core_CoreBridge_nativeNotifyPlayback(
    _env: JNIEnv,
    _class: JClass,
    playing: jboolean,
) {
    let _ = with_engine(|e| e.notify_playback(playing != 0));
}
