//! JNI bridge. Kotlin class: `com.suhareb.rustyexplorer.core.filesystem.RustEngine`
//! (a Kotlin `object`, so native methods receive the instance as `JObject`).
//! Failures are thrown as `java.io.IOException`; panics never cross the FFI boundary.

use jni::objects::{JObject, JString};
use jni::sys::{jboolean, jlong, jstring};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;

fn run<T>(env: &mut JNIEnv, f: impl FnOnce(&mut JNIEnv) -> Result<T, String>) -> Option<T> {
    match catch_unwind(AssertUnwindSafe(|| f(env))) {
        Ok(Ok(v)) => Some(v),
        Ok(Err(msg)) => {
            let _ = env.throw_new("java/io/IOException", msg);
            None
        }
        Err(_) => {
            let _ = env.throw_new("java/lang/IllegalStateException", "native engine panicked");
            None
        }
    }
}

fn read_str(env: &mut JNIEnv, s: &JString) -> Result<String, String> {
    env.get_string(s).map(String::from).map_err(|e| e.to_string())
}

fn to_jstring(env: &mut JNIEnv, s: String) -> jstring {
    env.new_string(s).map(|j| j.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_version<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
) -> jstring {
    to_jstring(&mut env, crate::VERSION.to_string())
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_listDirectory<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    path: JString<'l>,
) -> jstring {
    let out = run(&mut env, |env| {
        let p = read_str(env, &path)?;
        let entries = crate::fs::list_dir(Path::new(&p)).map_err(|e| format!("{p}: {e}"))?;
        Ok(crate::fs::encode(&entries))
    });
    match out {
        Some(s) => to_jstring(&mut env, s),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_sha256File<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    path: JString<'l>,
) -> jstring {
    let out = run(&mut env, |env| {
        let p = read_str(env, &path)?;
        crate::hash::sha256_file(Path::new(&p)).map_err(|e| format!("{p}: {e}"))
    });
    match out {
        Some(s) => to_jstring(&mut env, s),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_copyFile<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    src: JString<'l>,
    dst: JString<'l>,
    overwrite: jboolean,
) -> jlong {
    run(&mut env, |env| {
        let s = read_str(env, &src)?;
        let d = read_str(env, &dst)?;
        crate::fs::copy_file_atomic(Path::new(&s), Path::new(&d), overwrite != 0)
            .map(|n| n as jlong)
            .map_err(|e| format!("{d}: {e}"))
    })
    .unwrap_or(-1)
}

// ---- Phase 2: jobs, search, rename, new folder --------------------------------------------

use crate::jobs::{self, Job};
use crate::ops::{self, Conflict, OpCtl, OpKind};
use crate::search::{self, SearchCtl};
use std::path::PathBuf;
use std::sync::Arc;

fn spawn_named(name: &str, f: impl FnOnce() + Send + 'static) -> Result<(), String> {
    std::thread::Builder::new()
        .name(name.to_string())
        .stack_size(8 * 1024 * 1024)
        .spawn(f)
        .map(|_| ())
        .map_err(|e| format!("could not start worker thread: {e}"))
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_startOp<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    kind: jni::sys::jint,
    sources: JString<'l>,
    dest_dir: JString<'l>,
    conflict: jni::sys::jint,
) -> jlong {
    run(&mut env, |env| {
        let kind = OpKind::from_i32(kind).ok_or_else(|| "unknown operation".to_string())?;
        let sources: Vec<PathBuf> = read_str(env, &sources)?
            .split('\n')
            .filter(|s| !s.is_empty())
            .map(|s| PathBuf::from(crate::fs::unescape(s)))
            .collect();
        let dest = PathBuf::from(read_str(env, &dest_dir)?);
        let policy = Conflict::from_i32(conflict);
        let ctl = Arc::new(OpCtl::new());
        let id = jobs::register(Job::Op(ctl.clone()));
        let worker = ctl.clone();
        if let Err(e) = spawn_named("rusty-op", move || ops::run(kind, sources, dest, policy, worker)) {
            jobs::release(id);
            return Err(e);
        }
        Ok(id as jlong)
    })
    .unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_pollOp<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    id: jlong,
) -> jstring {
    let out = run(&mut env, |_| match jobs::get(id as i64) {
        Some(Job::Op(c)) => Ok(c.encode_poll()),
        _ => Err("unknown job".to_string()),
    });
    match out {
        Some(s) => to_jstring(&mut env, s),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_startSearch<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    root: JString<'l>,
    query: JString<'l>,
    extensions: JString<'l>,
    include_hidden: jboolean,
) -> jlong {
    run(&mut env, |env| {
        let root = PathBuf::from(read_str(env, &root)?);
        let query = read_str(env, &query)?;
        let exts: Vec<String> = read_str(env, &extensions)?
            .split(',')
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .collect();
        let ctl = Arc::new(SearchCtl::new());
        let id = jobs::register(Job::Search(ctl.clone()));
        let worker = ctl.clone();
        if let Err(e) = spawn_named("rusty-search", move || {
            search::run(root, query, exts, include_hidden != 0, worker)
        }) {
            jobs::release(id);
            return Err(e);
        }
        Ok(id as jlong)
    })
    .unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_pollSearch<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    id: jlong,
) -> jstring {
    let out = run(&mut env, |_| match jobs::get(id as i64) {
        Some(Job::Search(c)) => Ok(c.poll()),
        _ => Err("unknown job".to_string()),
    });
    match out {
        Some(s) => to_jstring(&mut env, s),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_cancelJob<'l>(
    _env: JNIEnv<'l>,
    _this: JObject<'l>,
    id: jlong,
) {
    jobs::cancel(id as i64);
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_releaseJob<'l>(
    _env: JNIEnv<'l>,
    _this: JObject<'l>,
    id: jlong,
) {
    jobs::release(id as i64);
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_renamePath<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    path: JString<'l>,
    new_name: JString<'l>,
) -> jstring {
    let out = run(&mut env, |env| {
        let p = read_str(env, &path)?;
        let n = read_str(env, &new_name)?;
        crate::fs::rename_path(Path::new(&p), &n).map_err(|e| e.to_string())
    });
    match out {
        Some(s) => to_jstring(&mut env, s),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_createFolder<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    parent: JString<'l>,
    name: JString<'l>,
) -> jstring {
    let out = run(&mut env, |env| {
        let p = read_str(env, &parent)?;
        let n = read_str(env, &name)?;
        crate::fs::create_folder(Path::new(&p), &n).map_err(|e| e.to_string())
    });
    match out {
        Some(s) => to_jstring(&mut env, s),
        None => std::ptr::null_mut(),
    }
}
