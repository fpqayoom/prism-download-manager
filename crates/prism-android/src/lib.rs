//! JNI bridge for `com.prism.engine.NativeEngine`.
//!
//! Kotlin side: an `object NativeEngine` whose functions are `@JvmStatic external`, with
//! `System.loadLibrary("prism_android")`. Errors are thrown as `RuntimeException`.
//! `pause` and `checkpoint` block on disk I/O: never call them on the main thread.

use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, MutexGuard, OnceLock};

use jni::EnvUnowned;
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JClass, JObject, JString};
use prism_engine::{
    DownloadHandle, DownloadRequest, DownloadState, Engine, EngineConfig, EngineError, ProbeInfo,
    ResumeState, remove_part_file,
};
use serde_json::{Value, json};
use tokio::runtime::Runtime;
use tokio::task::AbortHandle;

static RUNTIME: OnceLock<Runtime> = OnceLock::new();
static ENGINE: OnceLock<Engine> = OnceLock::new();
static JOBS: OnceLock<Mutex<HashMap<String, Job>>> = OnceLock::new();
static NEXT_ID: AtomicU64 = AtomicU64::new(1);

#[derive(Clone)]
struct Job {
    /// `content_type`, `final_url`, `status_code` and `file_name`, once the pre-flight answered.
    meta: Value,
    stage: Stage,
}

#[derive(Clone)]
enum Stage {
    /// The pre-flight request is under way; nothing has been written.
    Probing(AbortHandle),
    Running(DownloadHandle),
    /// Refused by the pre-flight; nothing has been written.
    Rejected(EngineError),
}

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

fn jobs() -> MutexGuard<'static, HashMap<String, Job>> {
    JOBS.get_or_init(Default::default)
        .lock()
        .unwrap_or_else(|e| e.into_inner())
}

fn job(id: &str) -> Result<Job, BridgeError> {
    jobs()
        .get(id)
        .cloned()
        .ok_or_else(|| BridgeError(format!("unknown download id: {id}")))
}

fn is_web_page(mime: Option<&str>) -> bool {
    mime.is_some_and(|m| {
        let m = m.trim().to_ascii_lowercase();
        m.starts_with("text/html") || m.starts_with("application/xhtml")
    })
}

fn metadata(info: &ProbeInfo) -> Value {
    // The engine reports ranges as usable only after a 206; every other success is a 200.
    let status = matches!(info.final_url.scheme(), "http" | "https").then_some(if info.resumable {
        206
    } else {
        200
    });
    json!({
        "content_type": info.mime,
        "final_url": info.final_url,
        "status_code": status,
        "file_name": info.file_name,
    })
}

/// Registers a job. A fresh download is probed first, so that a web page is refused before
/// anything is written; a resumed one goes straight to the engine, which checks its validators.
fn launch(
    engine: &'static Engine,
    mut request: DownloadRequest,
    resume: Option<ResumeState>,
    allow_html: bool,
) -> Result<String, BridgeError> {
    // Also covers a server that answers the download differently from the pre-flight.
    request.expect_file = !allow_html;
    let id = format!("job-{}", NEXT_ID.fetch_add(1, Ordering::Relaxed));
    // `Engine::start` and `spawn` need the runtime.
    let _guard = runtime()?.enter();
    // Held until the entry is in, so the probe task cannot look for it too early.
    let mut map = jobs();
    let stage = if resume.is_some() {
        Stage::Running(engine.start(request, resume, Vec::new()))
    } else {
        let key = id.clone();
        let task = tokio::spawn(async move {
            let mut probe_request = request.clone();
            // Lets a web page through the probe, so that its metadata can be reported.
            probe_request.expect_file = false;
            // A failed probe is not final: the engine retries, and reports what stays wrong.
            let info = engine.probe(&probe_request).await.ok();
            let mut map = jobs();
            // Gone when paused or cancelled meanwhile.
            let Some(job) = map.get_mut(&key) else {
                return;
            };
            if let Some(info) = &info {
                job.meta = metadata(info);
            }
            let web_page = info.is_some_and(|i| is_web_page(i.mime.as_deref()));
            job.stage = if web_page && !allow_html {
                Stage::Rejected(EngineError::WebPage)
            } else {
                Stage::Running(engine.start(request, None, Vec::new()))
            };
        });
        Stage::Probing(task.abort_handle())
    };
    map.insert(
        id.clone(),
        Job {
            meta: Value::Null,
            stage,
        },
    );
    Ok(id)
}

/// The error's own JSON (`kind` and details) plus a readable `message`.
fn error_json(error: &EngineError) -> Result<Value, BridgeError> {
    let mut value = serde_json::to_value(error)?;
    value["message"] = Value::String(error.user_message());
    Ok(value)
}

fn describe(id: &str) -> Result<Value, BridgeError> {
    let job = job(id)?;
    let mut completed = Value::Null;
    let mut error = Value::Null;
    let placeholder = |state: &str| {
        json!({
            "state": state, "downloaded": 0, "total": null, "speed": 0, "file_name": null,
        })
    };
    let snapshot = match job.stage {
        Stage::Probing(task) => {
            // Re-read the stage: finished and still probing means the task panicked.
            if task.is_finished() && matches!(self::job(id)?.stage, Stage::Probing(_)) {
                error = error_json(&EngineError::Internal {
                    message: "the pre-flight request stopped unexpectedly".into(),
                })?;
                placeholder("failed")
            } else {
                placeholder("probing")
            }
        }
        Stage::Rejected(e) => {
            error = error_json(&e)?;
            placeholder("failed")
        }
        Stage::Running(handle) => {
            if handle.is_finished() {
                match runtime()?.block_on(handle.wait()) {
                    Ok(done) => completed = serde_json::to_value(done)?,
                    Err(e) => error = error_json(&e)?,
                }
            }
            serde_json::to_value(handle.snapshot())?
        }
    };
    Ok(json!({
        "snapshot": snapshot,
        "completed": completed,
        "error": error,
        "meta": job.meta,
    }))
}

fn pause_job(id: &str) -> Result<Option<String>, BridgeError> {
    match job(id)?.stage {
        Stage::Running(handle) => match runtime()?.block_on(handle.pause()) {
            Some(state) => Ok(Some(serde_json::to_string(&state)?)),
            None => Ok(None),
        },
        // Nothing to keep: the next start probes again.
        Stage::Probing(task) => {
            task.abort();
            let mut map = jobs();
            // The probe may have finished just before the abort and started the download.
            if let Some(Job {
                stage: Stage::Running(handle),
                ..
            }) = map.remove(id)
            {
                handle.cancel(true);
            }
            Ok(None)
        }
        Stage::Rejected(_) => Ok(None),
    }
}

fn cancel_job(id: &str) -> Result<(), BridgeError> {
    let job = jobs()
        .remove(id)
        .ok_or_else(|| BridgeError(format!("unknown download id: {id}")))?;
    match job.stage {
        Stage::Probing(task) => task.abort(),
        Stage::Running(handle) => {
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
        }
        Stage::Rejected(_) => {}
    }
    Ok(())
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

/// `request_json`: a `DownloadRequest`, optionally with `"allow_html": true`.
/// `resume_json`: a `ResumeState`, or null/empty. Returns the id of the new job at once.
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
        let text = request_json.try_to_string(env)?;
        let request: DownloadRequest = serde_json::from_str(&text)?;
        let allow_html = serde_json::from_str::<Value>(&text)?["allow_html"] == true;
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

        let id = launch(engine, request, resume, allow_html)?;
        Ok(env.new_string(id)?)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Returns `{"snapshot": ProgressSnapshot, "completed": Completed|null,
/// "error": {"kind", "message", ..}|null, "meta": {"content_type", "final_url",
/// "status_code", "file_name"}|null}`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_prism_engine_NativeEngine_snapshot<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    id: JString<'local>,
) -> JString<'local> {
    env.with_env(|env| -> Result<JString<'local>, BridgeError> {
        let json = describe(&id.try_to_string(env)?)?;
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
        match pause_job(&id.try_to_string(env)?)? {
            Some(state) => Ok(env.new_string(state)?),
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
    env.with_env(|env| -> Result<(), BridgeError> { cancel_job(&id.try_to_string(env)?) })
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
        let state = match job(&id.try_to_string(env)?)?.stage {
            Stage::Running(handle) => runtime()?.block_on(handle.checkpoint()),
            _ => None,
        };
        match state {
            Some(state) => Ok(env.new_string(serde_json::to_string(&state)?)?),
            None => Ok(JString::default()),
        }
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}
