//! JNI 出口。函数名必须与 Java `com.tangbao.speaker.core.CoreBridge` 严格对应。

use base64::Engine as _;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::PathBuf;
use std::sync::{Mutex, OnceLock};

use jni::objects::{GlobalRef, JByteArray, JObject, JShortArray, JString, JValue};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::{JNIEnv, JavaVM};

use crate::config::Config;
use crate::engine::Engine;

static ENGINE: OnceLock<Mutex<Option<Engine>>> = OnceLock::new();
static JVM: OnceLock<JavaVM> = OnceLock::new();
/// CoreBridge 单例的全局引用：取流时用它调实例方法（见 resolveLxScriptFromCore 注释）
static BRIDGE_OBJ: OnceLock<GlobalRef> = OnceLock::new();
static PANIC_HOOK: OnceLock<()> = OnceLock::new();

/// 装一个 panic 钩子：panic 信息打到 stderr（logcat 会收下），
/// 之后再靠各 JNI 入口的 catch_unwind 把崩溃降级成错误返回。
fn install_panic_hook() {
    let _ = PANIC_HOOK.set(());
    if PANIC_HOOK.get().is_some() {
        std::panic::set_hook(Box::new(|info| {
            let loc = info
                .location()
                .map(|l| format!("{}:{}", l.file(), l.line()))
                .unwrap_or_else(|| "?".into());
            let msg = if let Some(s) = info.payload().downcast_ref::<&str>() {
                (*s).to_string()
            } else if let Some(s) = info.payload().downcast_ref::<String>() {
                s.clone()
            } else {
                "unknown panic".to_string()
            };
            eprintln!("XZPANIC at {}: {}", loc, msg);
        }));
    }
}

/// 在 JNI 边界兜住 panic：返回 fallback，绝不让进程 abort。
fn guard<T>(fallback: T, f: impl FnOnce() -> T) -> T {
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(v) => v,
        Err(_) => {
            eprintln!("XZPANIC caught at JNI boundary, returning fallback");
            fallback
        }
    }
}


fn jni_resolve_lx_script(
    script_file: &str,
    source: &str,
    track: &crate::music::Track,
    quality: &str,
    timeout_ms: u64,
) -> Result<String, String> {
    let vm = JVM
        .get()
        .ok_or_else(|| "JVM 未初始化，无法执行 JS 音源".to_string())?;
    let mut env = vm
        .attach_current_thread()
        .map_err(|e| format!("附加 JVM 线程失败：{}", e))?;
    let j_file = env
        .new_string(script_file)
        .map_err(|e| format!("构造脚本文件名失败：{}", e))?;
    let j_src = env
        .new_string(source)
        .map_err(|e| format!("构造平台名失败：{}", e))?;
    let track_json = serde_json::to_string(track).unwrap_or_else(|_| "{}".to_string());
    let j_track = env
        .new_string(&track_json)
        .map_err(|e| format!("构造曲目信息失败：{}", e))?;
    let j_qual = env
        .new_string(quality)
        .map_err(|e| format!("构造音质参数失败：{}", e))?;
    let t_ms = timeout_ms.clamp(1_000, 60_000) as jint;

    // 取流跑在 attach 的原生线程上：这里既不能用 FindClass（会走 boot classloader，
    // 真机上 ClassNotFoundException），也不能用缓存的 jclass 去 GetStaticMethodID
    // （部分 ART 会直接 abort）。用缓存的**实例**引用调实例方法最稳。
    let bridge = BRIDGE_OBJ
        .get()
        .ok_or_else(|| "CoreBridge 实例引用未就绪，无法执行 JS 音源".to_string())?;
    let call_res = env.call_method(
        bridge.as_obj(),
        "resolveLxScriptFromCore",
        "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;I)Ljava/lang/String;",
        &[
            JValue::Object(&j_file),
            JValue::Object(&j_src),
            JValue::Object(&j_track),
            JValue::Object(&j_qual),
            JValue::Int(t_ms),
        ],
    );
    let ret = match call_res {
        Ok(v) => v,
        Err(e) => {
            // 打印 Java 侧异常栈到 logcat，再清掉，避免污染后续 JNI 调用
            let _ = env.exception_describe();
            let _ = env.exception_clear();
            return Err(format!("调用 JS 音源引擎失败：{}", e));
        }
    };
    let obj = ret.l().map_err(|e| format!("JS 引擎返回类型异常：{}", e))?;
    if obj.is_null() {
        return Err("JS 音源引擎返回空结果".into());
    }
    let jstr = JString::from(obj);
    let raw: String = env
        .get_string(&jstr)
        .map(|s| s.into())
        .map_err(|e| format!("读取 JS 引擎返回失败：{}", e))?;
    let v: serde_json::Value =
        serde_json::from_str(&raw).map_err(|e| format!("JS 引擎返回格式异常：{}", e))?;
    if v.get("ok").and_then(|x| x.as_bool()).unwrap_or(false) {
        let url = v.get("url").and_then(|x| x.as_str()).unwrap_or("").trim();
        if crate::music::is_valid_http_url(url) {
            return Ok(url.to_string());
        }
        return Err("JS 音源脚本未返回有效的音频直链".into());
    }
    let msg = v
        .get("msg")
        .and_then(|x| x.as_str())
        .unwrap_or("JS 音源脚本取流失败");
    Err(msg.to_string())
}

/// Android 侧拍照回调：在 Java 的专用相机线程拍一帧，返回 base64 JPEG。
/// 网络上传由 Rust 的视觉模块完成，这里只负责拿图。
fn jni_capture_photo(camera_index: i32) -> Result<Vec<u8>, String> {
    let vm = JVM
        .get()
        .ok_or_else(|| "JVM 未初始化，不能调用相机".to_string())?;
    let mut env = vm
        .attach_current_thread()
        .map_err(|e| format!("附加 JVM 线程失败：{}", e))?;
    let bridge = BRIDGE_OBJ
        .get()
        .ok_or_else(|| "CoreBridge 实例引用未就绪，不能调用相机".to_string())?;

    let call_res = env.call_method(
        bridge.as_obj(),
        "captureCameraPhoto",
        "(I)Ljava/lang/String;",
        &[JValue::Int(camera_index)],
    );
    let ret = match call_res {
        Ok(v) => v,
        Err(e) => {
            let _ = env.exception_describe();
            let _ = env.exception_clear();
            return Err(format!("调用相机失败：{}", e));
        }
    };
    let obj = ret.l().map_err(|e| format!("相机返回类型异常：{}", e))?;
    if obj.is_null() {
        return Err("相机没有返回结果".into());
    }
    let jstr = JString::from(obj);
    let raw: String = env
        .get_string(&jstr)
        .map(|s| s.into())
        .map_err(|e| format!("读取相机返回失败：{}", e))?;
    let v: serde_json::Value =
        serde_json::from_str(&raw).map_err(|e| format!("相机返回格式异常：{}", e))?;
    if v.get("ok").and_then(|x| x.as_bool()).unwrap_or(false) {
        let b64 = v.get("jpeg").and_then(|x| x.as_str()).unwrap_or("");
        let bytes = base64::engine::general_purpose::STANDARD
            .decode(b64)
            .map_err(|_| "相机返回的图片数据损坏".to_string())?;
        if bytes.is_empty() {
            return Err("相机没有拍到画面".into());
        }
        return Ok(bytes);
    }
    Err(v
        .get("error")
        .and_then(|x| x.as_str())
        .filter(|s| !s.trim().is_empty())
        .unwrap_or("相机不可用")
        .to_string())
}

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
pub extern "system" fn Java_com_tangbao_speaker_core_CoreBridge_nativeInit(
    mut env: JNIEnv,
    // 注意：CoreBridge 的 native 方法全是**实例方法**，所以 JNI 的第二个参数是
    // `this`（jobject），不是 jclass。1.9.0 误把它当 jclass 去 GetStaticFieldID，
    // ART 直接 abort → 打开 App 约 1 秒闪退。这里按实例处理。
    this: JObject,
    files_dir: JString,
    config_json: JString,
) -> jboolean {
    install_panic_hook();
    if let Ok(vm) = env.get_java_vm() {
        let _ = JVM.set(vm);
    }
    // 直接缓存传进来的 this（CoreBridge 单例由 Java 侧保证），供原生线程取流时调用。
    // 不要再用 GetStaticFieldID("INSTANCE")：第二个参数是实例，不是类。
    if BRIDGE_OBJ.get().is_none() {
        if let Ok(g) = env.new_global_ref(&this) {
            let _ = BRIDGE_OBJ.set(g);
        }
    }
    crate::music::set_script_resolver(jni_resolve_lx_script);
    crate::camera::set_photo_capture(jni_capture_photo);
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
            let path = if dir.is_empty() { PathBuf::from("/tmp/tangbao") } else { PathBuf::from(dir) };
            *guard = Some(Engine::new(cfg, path));
        }
    }
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_com_tangbao_speaker_core_CoreBridge_nativeStart(
    _env: JNIEnv,
    _this: JObject,
) -> jboolean {
    match with_engine(|e| e.start()) {
        Some(true) => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_tangbao_speaker_core_CoreBridge_nativeStop(
    _env: JNIEnv,
    _this: JObject,
) {
    let _ = with_engine(|e| e.stop());
}

#[no_mangle]
pub extern "system" fn Java_com_tangbao_speaker_core_CoreBridge_nativePushPcm(
    env: JNIEnv,
    _this: JObject,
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
    // 采集线程每 20ms 调一次，这里 panic 会直接打死进程 → 同样兜住
    let _ = guard(None, || with_engine(|e| e.push_pcm_pregained(&tmp)));
}

/// 单次 JNI 完成：动态增益原地处理 → 写回 Java 数组 → 送入 VAD/录音流水线。
#[no_mangle]
pub extern "system" fn Java_com_tangbao_speaker_core_CoreBridge_nativeProcessAndPushPcm(
    env: JNIEnv,
    _this: JObject,
    buf: JShortArray,
    len: jint,
) {
    let n = len.max(0) as usize;
    if n == 0 {
        return;
    }
    let cap = env.get_array_length(&buf).unwrap_or(0) as usize;
    let n = n.min(cap);
    if n == 0 {
        return;
    }
    let mut tmp = vec![0i16; n];
    if env.get_short_array_region(&buf, 0, &mut tmp).is_err() {
        return;
    }
    let processed = guard(false, || {
        with_engine(|e| {
            e.process_and_push_mic(&mut tmp);
            true
        })
        .unwrap_or(false)
    });
    if processed {
        let _ = env.set_short_array_region(&buf, 0, &tmp);
    }
}

/// Java 同步动态增益状态：dynamicsOn / frozen / resetGain。
#[no_mangle]
pub extern "system" fn Java_com_tangbao_speaker_core_CoreBridge_nativeSetMicGainState(
    _env: JNIEnv,
    _this: JObject,
    auto_gain_on: jboolean,
    frozen: jboolean,
    reset_gain: jboolean,
) {
    let _ = with_engine(|e| {
        e.set_mic_gain_state(auto_gain_on != 0, frozen != 0, reset_gain != 0)
    });
}

#[no_mangle]
pub extern "system" fn Java_com_tangbao_speaker_core_CoreBridge_nativeSetConfig(
    mut env: JNIEnv,
    _this: JObject,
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
pub extern "system" fn Java_com_tangbao_speaker_core_CoreBridge_nativeRequest(
    mut env: JNIEnv,
    _this: JObject,
    cmd: JString,
) -> jstring {
    let c: String = env.get_string(&cmd).map(|v| v.into()).unwrap_or_default();
    // 命令处理是 panic 最可能出现的地方（音源/播放/网络全在这条线上），
    // 在 JNI 边界兜住：panic 只变成一条错误返回，不再打死进程。
    let out = guard(
        "{\"ok\":false,\"msg\":\"core panic（详见 logcat 的 XZPANIC）\"}".to_string(),
        || {
            with_engine(|e| e.request(&c))
                .unwrap_or_else(|| "{\"ok\":false,\"msg\":\"core not ready\"}".to_string())
        },
    );
    jstr(&mut env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_tangbao_speaker_core_CoreBridge_nativePollEvent(
    mut env: JNIEnv,
    _this: JObject,
) -> jstring {
    let ev = guard(None, || with_engine(|e| e.poll_event()));
    match ev {
        Some(Some(e)) => jstr(&mut env, e.to_json()),
        _ => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_tangbao_speaker_core_CoreBridge_nativeTtsPcmRead(
    env: JNIEnv,
    _this: JObject,
    dst: JByteArray,
) -> jint {
    let cap = env.get_array_length(&dst).unwrap_or(0) as usize;
    if cap == 0 {
        return 0;
    }
    let mut tmp = vec![0u8; cap];
    let n = guard(-1, || with_engine(|e| e.tts_pcm_read(&mut tmp)).unwrap_or(-1));
    if n < 0 {
        return -1;
    }
    if n == 0 {
        return 0;
    }
    let count = (n as usize).min(cap);
    let signed: Vec<i8> = tmp[..count].iter().map(|b| *b as i8).collect();
    let _ = env.set_byte_array_region(&dst, 0, &signed);
    count as jint
}

#[no_mangle]
pub extern "system" fn Java_com_tangbao_speaker_core_CoreBridge_nativeTtsPcmAvailable(
    _env: JNIEnv,
    _this: JObject,
) -> jint {
    with_engine(|e| e.tts_pcm_available()).unwrap_or(0) as jint
}

#[no_mangle]
pub extern "system" fn Java_com_tangbao_speaker_core_CoreBridge_nativeTtsPcmClear(
    _env: JNIEnv,
    _this: JObject,
) {
    let _ = with_engine(|e| e.tts_pcm_clear());
}

/// 端侧 ASR：Java 把这一轮录音取走（16k 单声道 i16），返回采样数。
#[no_mangle]
pub extern "system" fn Java_com_tangbao_speaker_core_CoreBridge_nativeTakeUtterance(
    env: JNIEnv,
    _this: JObject,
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
pub extern "system" fn Java_com_tangbao_speaker_core_CoreBridge_nativeNotifyPlayback(
    _env: JNIEnv,
    _this: JObject,
    playing: jboolean,
) {
    let _ = with_engine(|e| e.notify_playback(playing != 0));
}

/// 工具线程同步调用 Java `CoreBridge.privilegedBridge(String, String)`：返回 Java 侧 JSON 结果。
/// 复用缓存的 CoreBridge 实例引用（不用 FindClass），避免原生线程类加载器与 jclass 缓存问题。
pub(crate) fn call_privileged_from_core(
    op: &str,
    value: &str,
) -> Result<serde_json::Value, String> {
    let vm = JVM
        .get()
        .ok_or_else(|| "JVM 未初始化，无法调用本机高级能力桥接".to_string())?;
    let mut env = vm
        .attach_current_thread()
        .map_err(|e| format!("附加 JVM 线程失败：{}", e))?;
    let j_op = env.new_string(op).map_err(|e| format!("构造操作参数失败：{}", e))?;
    let j_val = env.new_string(value).map_err(|e| format!("构造能力参数失败：{}", e))?;
    let bridge = BRIDGE_OBJ
        .get()
        .ok_or_else(|| "CoreBridge 实例引用未就绪，无法调用高级能力".to_string())?;
    let call_res = env.call_method(
        bridge.as_obj(),
        "privilegedBridge",
        "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
        &[JValue::Object(&j_op), JValue::Object(&j_val)],
    );
    let ret = match call_res {
        Ok(v) => v,
        Err(e) => {
            let _ = env.exception_describe();
            let _ = env.exception_clear();
            return Err(format!("调用高级能力桥接异常：{}", e));
        }
    };
    let obj = ret.l().map_err(|e| format!("高级能力返回类型异常：{}", e))?;
    if obj.is_null() {
        return Err("高级能力桥接返回空结果".into());
    }
    let jstr = JString::from(obj);
    let raw: String = env
        .get_string(&jstr)
        .map(|s| s.into())
        .map_err(|e| format!("读取高级能力结果失败：{}", e))?;
    serde_json::from_str(&raw).map_err(|e| format!("高级能力结果 JSON 解析失败：{}", e))
}
