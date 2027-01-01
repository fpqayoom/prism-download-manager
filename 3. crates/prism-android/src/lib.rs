
//! JNI bridge for `com.prism.engine.NativeEngine`.
//!
//! Kotlin side: an `object NativeEngine` whose functions are `@JvmStatic external`, with
//! `System.loadLibrary("prism_android")`. Errors are thrown as `RuntimeException`.
//! `pause` and `checkpoint` block on disk I/O: never call them on the main thread.

use std::collections::HashMap;
use std::sync::{Mutex, MutexGuard, OnceLock};

use jni::EnvUnowned;
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JClass, JObject, JString};
use prism_engine::{
    DownloadHandle, DownloadRequest, DownloadState, Engine, EngineConfig, ResumeState,
    remove_part_file,
};
use tokio::runtime::Runtime;

static RUNTIME: OnceLock<Runtime> = OnceLock::new();
static ENGINE: OnceLock<Engine> = OnceLock::new();
static JOBS: OnceLock<Mutex<HashMap<String, DownloadHandle>>> = OnceLock::new();

#[derive(Debug)]
struct BridgeError(String);

impl std::fmt::Display for BridgeError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for BridgeError {}

impl From<jni::errors::Error> for BridgeError {
    fn from(e: jni::errors::Error) -> Self {
        BridgeError(e.to_string())
    }
}

impl From<serde_json::Error> for BridgeError {
    fn from(e: serde_json::Error) -> Self {
        BridgeError(format!("invalid JSON: {e}"))
    }
}

impl From<std::io::Error> for BridgeError {
    fn from(e: std::io::Error) -> Self {
        BridgeError(e.to_string())
    }
}

fn runtime() -> Result<&'static Runtime, BridgeError> {
    if let Some(rt) = RUNTIME.get() {
        return Ok(rt);
    }
    let rt = Runtime::new()?;
    Ok(RUNTIME.get_or_init(|| rt))
}

fn jobs() -> MutexGuard<'static, HashMap<String, DownloadHandle>> {
    JOBS.get_or_init(Default::default)
        .lock()
        .unwrap_or_else(|e| e.into_inner())
}

fn job(id: &str) -> Result<DownloadHandle, BridgeError> {
    jobs()
        .get(id)
        .cloned()
        .ok_or_else(|| BridgeError(format!("unknown download id: {id}")))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_prism_engine_NativeEngine_init<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    context: JObject<'local>,
) {
    env.with_env(|env| -> Result<(), BridgeError> {
        #[cfg(target_os = "android")]
        rustls_platform_verifier::android::init_with_env(env, context)?;
        #[cfg(not(target_os = "android"))]
        let _ = (env, context);

        runtime()?;
        ENGINE.get_or_init(|| Engine::new(EngineConfig::default()));
        Ok(())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// `request_json`: a `DownloadRequest`. `resume_json`: a `ResumeState`, or null/empty.
/// Returns the id of the new job.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_prism_engine_NativeEngine_start<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    request_json: JString<'local>,
    resume_json: JString<'local>,
) -> JString<'local> {
    env.with_env(|env| -> Result<JString<'local>, BridgeError> {
        let engine = ENGINE
            .get()
            .ok_or_else(|| BridgeError("call init first".into()))?;
        let request: DownloadRequest = serde_json::from_str(&request_json.try_to_string(env)?)?;
        let resume: Option<ResumeState> = if resume_json.is_null() {
            None
        } else {
            let json = resume_json.try_to_string(env)?;
            if json.is_empty() {
                None
            } else {
                serde_json::from_str(&json)?
            }
        };

        // `Engine::start` spawns its job, so it must run inside the runtime.
        let _guard = runtime()?.enter();
        let handle = engine.start(request, resume, Vec::new());
        let id = handle.id().to_string();
        jobs().insert(id.clone(), handle);
        Ok(env.new_string(id)?)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Returns `{"snapshot": ProgressSnapshot, "completed": Completed|null, "error": EngineError|null}`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_prism_engine_NativeEngine_snapshot<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    id: JString<'local>,
) -> JString<'local> {
    env.with_env(|env| -> Result<JString<'local>, BridgeError> {
        let handle = job(&id.try_to_string(env)?)?;
        let (completed, error) = if handle.is_finished() {
            match runtime()?.block_on(handle.wait()) {
                Ok(done) => (Some(done), None),
                Err(e) => (None, Some(e)),
            }
        } else {
            (None, None)
        };
        let json = serde_json::json!({
            "snapshot": handle.snapshot(),
            "completed": completed,
            "error": error,
        });
        Ok(env.new_string(json.to_string())?)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Pauses, waits for the job to stop and returns its `ResumeState` JSON, or null if none.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_prism_engine_NativeEngine_pause<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    id: JString<'local>,
) -> JString<'local> {
    env.with_env(|env| -> Result<JString<'local>, BridgeError> {
        let handle = job(&id.try_to_string(env)?)?;
        match runtime()?.block_on(handle.pause()) {
            Some(state) => Ok(env.new_string(serde_json::to_string(&state)?)?),
            None => Ok(JString::default()),
        }
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Stops the job, deletes its partial file and forgets the id.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_prism_engine_NativeEngine_cancel<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    id: JString<'local>,
) {
    env.with_env(|env| -> Result<(), BridgeError> {
        let id = id.try_to_string(env)?;
        let handle = job(&id)?;
        if handle.is_finished() {
            // A stopped job ignores `cancel`, so a paused one's part file is removed here.
            if handle.state() == DownloadState::Paused
                && let Some(part) = handle.part_path()
            {
                remove_part_file(&part);
            }
        } else {
            handle.cancel(true);
        }
        jobs().remove(&id);
        Ok(())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Fsyncs the part file and returns a durable `ResumeState` JSON, or null if none.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_prism_engine_NativeEngine_checkpoint<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    id: JString<'local>,
) -> JString<'local> {
    env.with_env(|env| -> Result<JString<'local>, BridgeError> {
        let handle = job(&id.try_to_string(env)?)?;
        match runtime()?.block_on(handle.checkpoint()) {
            Some(state) => Ok(env.new_string(serde_json::to_string(&state)?)?),
            None => Ok(JString::default()),
        }
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}
