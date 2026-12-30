use jni::{
    objects::{JClass, JObject, JString},
    sys::{jboolean, jstring, JNI_FALSE, JNI_TRUE},
    JNIEnv,
};
use prism_engine::{DownloadHandle, DownloadRequest, Engine, ResumeState, Url};
use std::{
    collections::HashMap,
    path::PathBuf,
    sync::{Mutex, OnceLock},
};
use tokio::runtime::{Builder, Runtime};

static RUNTIME: OnceLock<Runtime> = OnceLock::new();
static ENGINE: OnceLock<Engine> = OnceLock::new();
static JOBS: OnceLock<Mutex<HashMap<String, DownloadHandle>>> = OnceLock::new();

fn runtime() -> &'static Runtime {
    RUNTIME.get_or_init(|| Builder::new_multi_thread().enable_all().thread_name("xylen-prism").build().expect("Tokio runtime"))
}
fn engine() -> &'static Engine { ENGINE.get_or_init(Engine::default) }
fn jobs() -> &'static Mutex<HashMap<String, DownloadHandle>> { JOBS.get_or_init(|| Mutex::new(HashMap::new())) }

fn string(env: &mut JNIEnv, value: JString) -> Result<String, String> {
    env.get_string(&value).map(|s| s.into()).map_err(|e| e.to_string())
}
fn output(env: &mut JNIEnv, value: String) -> jstring {
    env.new_string(value).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}
fn error(value: impl ToString) -> String { format!("ERR:{}", value) }

#[no_mangle]
pub extern "system" fn Java_ir_myplayer_PrismNative_nativeInit(
    mut env: JNIEnv, _class: JClass, context: JObject,
) -> jboolean {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        rustls_platform_verifier::android::init_with_env(&mut env, context)
            .map_err(|e| e.to_string())
    }));
    match result {
        Ok(Ok(())) => { let _ = runtime(); let _ = engine(); let _ = jobs(); JNI_TRUE }
        Ok(Err(_)) | Err(_) => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_myplayer_PrismNative_nativeStart(
    mut env: JNIEnv, _class: JClass, url: JString, directory: JString,
) -> jstring {
    let result = (|| -> Result<String, String> {
        let raw = string(&mut env, url)?;
        let dir = PathBuf::from(string(&mut env, directory)?);
        let parsed = Url::parse(&raw).map_err(|e| e.to_string())?;
        if !matches!(parsed.scheme(), "http" | "https" | "ftp" | "ftps") {
            return Err("Unsupported URL scheme".into());
        }
        let request = DownloadRequest::new(parsed, dir);
        let handle = runtime().block_on(async { engine().start(request, None, vec![]) });
        let id = handle.id().to_string();
        jobs().lock().map_err(|e| e.to_string())?.insert(id.clone(), handle);
        Ok(id)
    })();
    output(&mut env, result.unwrap_or_else(error))
}

#[no_mangle]
pub extern "system" fn Java_ir_myplayer_PrismNative_nativeProgress(
    mut env: JNIEnv, _class: JClass, id: JString,
) -> jstring {
    let result = (|| -> Result<String, String> {
        let id = string(&mut env, id)?;
        let map = jobs().lock().map_err(|e| e.to_string())?;
        let handle = map.get(&id).ok_or("Download not found")?;
        serde_json::to_string(&handle.snapshot()).map_err(|e| e.to_string())
    })();
    output(&mut env, result.unwrap_or_else(|e| format!("{{\"error\":{}}}", serde_json::to_string(&e).unwrap_or_default())))
}

#[no_mangle]
pub extern "system" fn Java_ir_myplayer_PrismNative_nativePause(
    mut env: JNIEnv, _class: JClass, id: JString,
) -> jstring {
    let result = (|| -> Result<String, String> {
        let id = string(&mut env, id)?;
        let handle = jobs().lock().map_err(|e| e.to_string())?.get(&id).cloned().ok_or("Download not found")?;
        let state = runtime().block_on(handle.pause()).ok_or("No resumable state was produced")?;
        jobs().lock().map_err(|e| e.to_string())?.remove(&id);
        Ok(state.to_json())
    })();
    output(&mut env, result.unwrap_or_else(error))
}

#[no_mangle]
pub extern "system" fn Java_ir_myplayer_PrismNative_nativeResume(
    mut env: JNIEnv, _class: JClass, url: JString, directory: JString, resume_json: JString,
) -> jstring {
    let result = (|| -> Result<String, String> {
        let raw = string(&mut env, url)?;
        let dir = PathBuf::from(string(&mut env, directory)?);
        let saved_text = string(&mut env, resume_json)?;
        let saved = if saved_text.trim().is_empty() {
            None
        } else {
            Some(ResumeState::from_json(&saved_text).map_err(|e| e.to_string())?)
        };
        let parsed = Url::parse(&raw).map_err(|e| e.to_string())?;
        let request = DownloadRequest::new(parsed, dir);
        let handle = runtime().block_on(async { engine().start(request, saved, vec![]) });
        let id = handle.id().to_string();
        jobs().lock().map_err(|e| e.to_string())?.insert(id.clone(), handle);
        Ok(id)
    })();
    output(&mut env, result.unwrap_or_else(error))
}


#[no_mangle]
pub extern "system" fn Java_ir_myplayer_PrismNative_nativeCheckpoint(
    mut env: JNIEnv, _class: JClass, id: JString,
) -> jstring {
    let result = (|| -> Result<String, String> {
        let id = string(&mut env, id)?;
        let handle = jobs().lock().map_err(|e| e.to_string())?.get(&id).cloned().ok_or("Download not found")?;
        let state = runtime().block_on(handle.checkpoint());
        Ok(state.map(|s| s.to_json()).unwrap_or_default())
    })();
    output(&mut env, result.unwrap_or_else(error))
}

#[no_mangle]
pub extern "system" fn Java_ir_myplayer_PrismNative_nativeCancel(
    mut env: JNIEnv, _class: JClass, id: JString, delete_file: jboolean,
) -> jboolean {
    let result = (|| -> Result<(), String> {
        let id = string(&mut env, id)?;
        let handle = jobs().lock().map_err(|e| e.to_string())?.remove(&id).ok_or("Download not found")?;
        handle.cancel(delete_file == JNI_TRUE);
        Ok(())
    })();
    if result.is_ok() { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_ir_myplayer_PrismNative_nativeSetConnections(
    mut env: JNIEnv, _class: JClass, id: JString, count: i32,
) -> jboolean {
    let result = (|| -> Result<(), String> {
        let id = string(&mut env, id)?;
        let map = jobs().lock().map_err(|e| e.to_string())?;
        let handle = map.get(&id).ok_or("Download not found")?;
        handle.set_connections(count.clamp(1, 64) as u8);
        Ok(())
    })();
    if result.is_ok() { JNI_TRUE } else { JNI_FALSE }
}
