use jni::{
    errors::ThrowRuntimeExAndDefault,
    objects::{JObject, JString},
    sys::{jboolean, jstring, JNI_FALSE, JNI_TRUE},
    Env, EnvUnowned,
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
    RUNTIME.get_or_init(|| {
        Builder::new_multi_thread()
            .enable_all()
            .thread_name("xylen-prism")
            .build()
            .expect("Tokio runtime")
    })
}

fn engine() -> &'static Engine {
    ENGINE.get_or_init(Engine::default)
}

fn jobs() -> &'static Mutex<HashMap<String, DownloadHandle>> {
    JOBS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn read_string(env: &mut Env<'_>, value: &JString<'_>) -> Result<String, String> {
    value.try_to_string(env).map_err(|e| e.to_string())
}

fn write_string(env: &mut Env<'_>, value: String) -> jni::errors::Result<jstring> {
    Ok(env.new_string(value)?.into_raw())
}

fn error(value: impl ToString) -> String {
    format!("ERR:{}", value)
}

#[no_mangle]
pub extern "system" fn Java_ir_myplayer_PrismNative_nativeInit<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    context: JObject<'local>,
) -> jboolean {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jboolean> {
            let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                rustls_platform_verifier::android::init_with_env(env, context)
            }));
            match result {
                Ok(Ok(())) => {
                    let _ = runtime();
                    let _ = engine();
                    let _ = jobs();
                    Ok(JNI_TRUE)
                }
                Ok(Err(e)) => {
                    let _ = env.throw_new("java/lang/IllegalStateException", e.to_string());
                    Ok(JNI_FALSE)
                }
                Err(_) => {
                    let _ = env.throw_new("java/lang/IllegalStateException", "Prism TLS initialization panicked");
                    Ok(JNI_FALSE)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_ir_myplayer_PrismNative_nativeStart<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    url: JString<'local>,
    directory: JString<'local>,
) -> jstring {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jstring> {
            let result = (|| -> Result<String, String> {
                let raw = read_string(env, &url)?;
                let dir = PathBuf::from(read_string(env, &directory)?);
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
            write_string(env, result.unwrap_or_else(error))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_ir_myplayer_PrismNative_nativeProgress<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    id: JString<'local>,
) -> jstring {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jstring> {
            let result = (|| -> Result<String, String> {
                let id = read_string(env, &id)?;
                let map = jobs().lock().map_err(|e| e.to_string())?;
                let handle = map.get(&id).ok_or("Download not found")?;
                serde_json::to_string(&handle.snapshot()).map_err(|e| e.to_string())
            })();
            let json = result.unwrap_or_else(|e| {
                format!("{{\"error\":{}}}", serde_json::to_string(&e).unwrap_or_default())
            });
            write_string(env, json)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_ir_myplayer_PrismNative_nativePause<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    id: JString<'local>,
) -> jstring {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jstring> {
            let result = (|| -> Result<String, String> {
                let id = read_string(env, &id)?;
                let mut map = jobs().lock().map_err(|e| e.to_string())?;
                let handle = map.get(&id).ok_or("Download not found")?;
                let state = runtime().block_on(handle.pause());
                map.remove(&id);
                Ok(state.map(|s| s.to_json()).unwrap_or_default())
            })();
            write_string(env, result.unwrap_or_else(error))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_ir_myplayer_PrismNative_nativeResume<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    url: JString<'local>,
    directory: JString<'local>,
    resume_json: JString<'local>,
) -> jstring {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jstring> {
            let result = (|| -> Result<String, String> {
                let raw = read_string(env, &url)?;
                let dir = PathBuf::from(read_string(env, &directory)?);
                let saved_text = read_string(env, &resume_json)?;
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
            write_string(env, result.unwrap_or_else(error))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_ir_myplayer_PrismNative_nativeCheckpoint<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    id: JString<'local>,
) -> jstring {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jstring> {
            let result = (|| -> Result<String, String> {
                let id = read_string(env, &id)?;
                let map = jobs().lock().map_err(|e| e.to_string())?;
                let handle = map.get(&id).ok_or("Download not found")?;
                let state = runtime().block_on(handle.checkpoint());
                Ok(state.map(|s| s.to_json()).unwrap_or_default())
            })();
            write_string(env, result.unwrap_or_else(error))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_ir_myplayer_PrismNative_nativeCancel<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    id: JString<'local>,
    delete_file: jboolean,
) -> jboolean {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jboolean> {
            let result = (|| -> Result<(), String> {
                let id = read_string(env, &id)?;
                let handle = jobs().lock().map_err(|e| e.to_string())?.remove(&id).ok_or("Download not found")?;
                handle.cancel(delete_file == JNI_TRUE);
                Ok(())
            })();
            Ok(if result.is_ok() { JNI_TRUE } else { JNI_FALSE })
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_ir_myplayer_PrismNative_nativeSetConnections<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    id: JString<'local>,
    count: i32,
) -> jboolean {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jboolean> {
            let result = (|| -> Result<(), String> {
                let id = read_string(env, &id)?;
                let map = jobs().lock().map_err(|e| e.to_string())?;
                let handle = map.get(&id).ok_or("Download not found")?;
                handle.set_connections(count.clamp(1, 64) as u8);
                Ok(())
            })();
            Ok(if result.is_ok() { JNI_TRUE } else { JNI_FALSE })
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}
