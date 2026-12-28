use std::sync::Arc;

use jni::JNIEnv;
use jni::objects::{JClass, JFloatArray, JString};
use jni::sys::{jboolean, jint, jlong, jstring};
use tinyasr::{Event, Models, Options, Session, Word};

struct ModelsHandle {
    models: Arc<Models>,
}

/// Drops `session` BEFORE `_models` (Rust drops fields in declaration order),
/// guaranteeing the `'static` reference held by `Session` remains valid for its entire lifetime.
struct SessionHandle {
    session: Session<'static>,
    _models: Arc<Models>,
}

fn throw_runtime(env: &mut JNIEnv, msg: &str) {
    let _ = env.throw_new("java/lang/RuntimeException", msg);
}

fn push_u64(o: &mut String, mut n: u64) {
    let mut buf = [0u8; 20];
    let mut i = 20;
    loop {
        i -= 1;
        buf[i] = b'0' + (n % 10) as u8;
        n /= 10;
        if n == 0 {
            break;
        }
    }
    for &b in &buf[i..] {
        o.push(b as char);
    }
}

fn push_fixed(o: &mut String, v: f32, dp: u32) {
    if !v.is_finite() {
        o.push_str(if dp == 3 { "0.000" } else { "0.00" });
        return;
    }
    let scale = if dp == 3 { 1000.0f64 } else { 100.0f64 };
    let mut n = v as f64 * scale;
    if n < 0.0 {
        o.push('-');
        n = -n;
    }
    let scaled = (n + 0.5) as u64;
    let div = if dp == 3 { 1000 } else { 100 };
    push_u64(o, scaled / div);
    o.push('.');
    let frac = scaled % div;
    if dp == 3 {
        o.push((b'0' + (frac / 100) as u8) as char);
        o.push((b'0' + ((frac / 10) % 10) as u8) as char);
        o.push((b'0' + (frac % 10) as u8) as char);
    } else {
        o.push((b'0' + (frac / 10) as u8) as char);
        o.push((b'0' + (frac % 10) as u8) as char);
    }
}

fn esc_json(s: &str, o: &mut String) {
    o.push('"');
    for c in s.chars() {
        match c {
            '"' => o.push_str("\\\""),
            '\\' => o.push_str("\\\\"),
            '\n' => o.push_str("\\n"),
            '\r' => o.push_str("\\r"),
            '\t' => o.push_str("\\t"),
            c if (c as u32) < 0x20 => {
                const HEX: &[u8; 16] = b"0123456789abcdef";
                let v = c as usize;
                o.push_str("\\u00");
                o.push(HEX[(v >> 4) & 15] as char);
                o.push(HEX[v & 15] as char);
            }
            c => o.push(c),
        }
    }
    o.push('"');
}

fn words_json(ws: &[Word], o: &mut String) {
    o.push('[');
    for (i, w) in ws.iter().enumerate() {
        if i > 0 {
            o.push(',');
        }
        o.push_str("{\"text\":");
        esc_json(&w.text, o);
        o.push_str(",\"start\":");
        push_fixed(o, w.start, 2);
        o.push_str(",\"end\":");
        push_fixed(o, w.end, 2);
        o.push_str(if w.join { ",\"join\":true}" } else { "}" });
    }
    o.push(']');
}

fn events_json(ev: &[Event]) -> String {
    let mut o = String::from("[");
    for (i, e) in ev.iter().enumerate() {
        if i > 0 {
            o.push(',');
        }
        match e {
            Event::Commit(w) => {
                o.push_str("{\"type\":\"commit\",\"words\":");
                words_json(w, &mut o);
                o.push('}');
            }
            Event::Replace(w) => {
                o.push_str("{\"type\":\"replace\",\"words\":");
                words_json(w, &mut o);
                o.push('}');
            }
            Event::Partial { open, tail } => {
                o.push_str("{\"type\":\"partial\",\"open\":");
                words_json(open, &mut o);
                o.push_str(",\"tail\":");
                words_json(tail, &mut o);
                o.push('}');
            }
            Event::Eou { at, p } => {
                o.push_str("{\"type\":\"eou\",\"at\":");
                push_fixed(&mut o, *at, 2);
                o.push_str(",\"p\":");
                push_fixed(&mut o, *p, 3);
                o.push('}');
            }
        }
    }
    o.push(']');
    o
}

#[cfg(any(target_os = "android", target_os = "linux"))]
fn pin_thread_to_big_cores() -> i32 {
    let mut caps = Vec::new();
    let mut max_cap = 0i32;
    for cpu in 0..64 {
        let path = format!("/sys/devices/system/cpu/cpu{cpu}/cpu_capacity");
        let Ok(txt) = std::fs::read_to_string(&path) else {
            break;
        };
        let cap = txt.trim().parse::<i32>().unwrap_or(0);
        if cap > max_cap {
            max_cap = cap;
        }
        caps.push(cap);
    }
    if max_cap <= 0 || caps.is_empty() {
        return 0;
    }

    unsafe {
        let mut set: libc::cpu_set_t = std::mem::zeroed();
        libc::CPU_ZERO(&mut set);
        let mut big = 0i32;
        for (i, &cap) in caps.iter().enumerate() {
            if cap * 10 >= max_cap * 9 {
                libc::CPU_SET(i, &mut set);
                big += 1;
            }
        }
        if big > 0 {
            libc::sched_setaffinity(0, std::mem::size_of::<libc::cpu_set_t>(), &set);
        }
        big
    }
}

#[cfg(not(any(target_os = "android", target_os = "linux")))]
fn pin_thread_to_big_cores() -> i32 {
    0
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_urduvoice_keyboard_TinyAsrNative_version(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    tinyasr::version() as jint
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_urduvoice_keyboard_TinyAsrNative_pinToBigCores(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    pin_thread_to_big_cores()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_urduvoice_keyboard_TinyAsrNative_loadModels(
    mut env: JNIEnv,
    _class: JClass,
    asr_path: JString,
    vad_path: JString,
    threads: jint,
) -> jlong {
    let asr: String = match env.get_string(&asr_path) {
        Ok(s) => s.into(),
        Err(e) => {
            throw_runtime(&mut env, &format!("Invalid asrPath: {e}"));
            return 0;
        }
    };
    let vad: String = match env.get_string(&vad_path) {
        Ok(s) => s.into(),
        Err(e) => {
            throw_runtime(&mut env, &format!("Invalid vadPath: {e}"));
            return 0;
        }
    };

    match Models::load_file(&asr, &vad) {
        Ok(mut models) => {
            let n = if threads > 0 { threads as usize } else { 2 };
            models.set_threads(n);
            let handle = Box::new(ModelsHandle {
                models: Arc::new(models),
            });
            Box::into_raw(handle) as jlong
        }
        Err(e) => {
            throw_runtime(&mut env, &format!("TinyASR load failed: {e}"));
            0
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_urduvoice_keyboard_TinyAsrNative_freeModels(
    _env: JNIEnv,
    _class: JClass,
    models_ptr: jlong,
) {
    if models_ptr != 0 {
        unsafe {
            drop(Box::from_raw(models_ptr as *mut ModelsHandle));
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_urduvoice_keyboard_TinyAsrNative_getLanguages(
    env: JNIEnv,
    _class: JClass,
    models_ptr: jlong,
) -> jstring {
    let joined = if models_ptr == 0 {
        String::new()
    } else {
        let handle = unsafe { &*(models_ptr as *const ModelsHandle) };
        handle.models.langs().join(",")
    };
    env.new_string(joined)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_urduvoice_keyboard_TinyAsrNative_sessionNew(
    mut env: JNIEnv,
    _class: JClass,
    models_ptr: jlong,
    lang: JString,
    beam: jint,
    low_cpu: jboolean,
) -> jlong {
    if models_ptr == 0 {
        throw_runtime(&mut env, "Models not loaded");
        return 0;
    }
    let lang_str: String = match env.get_string(&lang) {
        Ok(s) => s.into(),
        Err(e) => {
            throw_runtime(&mut env, &format!("Invalid lang: {e}"));
            return 0;
        }
    };

    let models_arc = unsafe { Arc::clone(&(*(models_ptr as *const ModelsHandle)).models) };
    let models_ref: &'static Models = unsafe { &*(Arc::as_ptr(&models_arc)) };

    let opts = Options {
        beam: if beam > 0 { beam as usize } else { tinyasr::DEFAULT_BEAM },
        low_cpu: low_cpu != 0,
        ..Options::default()
    };

    match Session::new(models_ref, &lang_str, opts) {
        Ok(session) => {
            let handle = Box::new(SessionHandle {
                session,
                _models: models_arc,
            });
            Box::into_raw(handle) as jlong
        }
        Err(e) => {
            throw_runtime(&mut env, &format!("TinyASR session failed: {e}"));
            0
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_urduvoice_keyboard_TinyAsrNative_sessionPush(
    env: JNIEnv,
    _class: JClass,
    session_ptr: jlong,
    pcm: JFloatArray,
    len: jint,
) -> jstring {
    if session_ptr == 0 || len <= 0 {
        return env
            .new_string("[]")
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut());
    }
    let n = len as usize;
    let mut samples = vec![0.0f32; n];
    if env.get_float_array_region(&pcm, 0, &mut samples).is_err() {
        return env
            .new_string("[]")
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut());
    }

    let handle = unsafe { &mut *(session_ptr as *mut SessionHandle) };
    let events = handle.session.push(&samples);
    let json = events_json(&events);
    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_urduvoice_keyboard_TinyAsrNative_sessionFinish(
    env: JNIEnv,
    _class: JClass,
    session_ptr: jlong,
) -> jstring {
    if session_ptr == 0 {
        return env
            .new_string("[]")
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut());
    }
    let handle = unsafe { &mut *(session_ptr as *mut SessionHandle) };
    let events = handle.session.finish();
    let json = events_json(&events);
    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_urduvoice_keyboard_TinyAsrNative_sessionFree(
    _env: JNIEnv,
    _class: JClass,
    session_ptr: jlong,
) {
    if session_ptr != 0 {
        unsafe {
            drop(Box::from_raw(session_ptr as *mut SessionHandle));
        }
    }
}
