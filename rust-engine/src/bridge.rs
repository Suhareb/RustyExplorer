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
    level: jni::sys::jint,
    only: JString<'l>,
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
        let extra = ops::OpExtra {
            level: level as i64,
            only: read_str(env, &only)?
                .split('\n')
                .filter(|s| !s.is_empty())
                .map(crate::fs::unescape)
                .collect(),
        };
        let ctl = Arc::new(OpCtl::new());
        let id = jobs::register(Job::Op(ctl.clone()));
        let worker = ctl.clone();
        if let Err(e) = spawn_named("rusty-op", move || ops::run_ext(kind, sources, dest, policy, extra, worker)) {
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
    min_size: jlong,
    max_size: jlong,
    after_ms: jlong,
    before_ms: jlong,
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
            let opt = |v: jlong| if v < 0 { None } else { Some(v) };
            let filters = search::Filters {
                min_size: opt(min_size).map(|v| v as u64),
                max_size: opt(max_size).map(|v| v as u64),
                after_ms: opt(after_ms),
                before_ms: opt(before_ms),
            };
            search::run_with(root, query, exts, include_hidden != 0, filters, worker)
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

// ---- Phase 3: archives, duplicates, analyzer, bulk rename ---------------------------------

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_listArchive<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    path: JString<'l>,
) -> jstring {
    let out = run(&mut env, |env| {
        let p = read_str(env, &path)?;
        let entries = crate::archive::list(Path::new(&p)).map_err(|e| format!("{p}: {e}"))?;
        Ok(crate::archive::encode(&entries))
    });
    match out {
        Some(s) => to_jstring(&mut env, s),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_startDupes<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    roots: JString<'l>,
    min_size: jlong,
    include_hidden: jboolean,
) -> jlong {
    run(&mut env, |env| {
        let roots: Vec<PathBuf> = read_str(env, &roots)?
            .split('\n')
            .filter(|s| !s.is_empty())
            .map(|s| PathBuf::from(crate::fs::unescape(s)))
            .collect();
        let ctl = Arc::new(crate::dupes::DupeCtl::new());
        let id = jobs::register(Job::Dupes(ctl.clone()));
        let worker = ctl.clone();
        let min = min_size.max(0) as u64;
        if let Err(e) = spawn_named("rusty-dupes", move || {
            crate::dupes::run(roots, min, include_hidden != 0, worker)
        }) {
            jobs::release(id);
            return Err(e);
        }
        Ok(id as jlong)
    })
    .unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_pollDupes<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    id: jlong,
) -> jstring {
    let out = run(&mut env, |_| match jobs::get(id as i64) {
        Some(Job::Dupes(c)) => Ok(c.poll()),
        _ => Err("unknown job".to_string()),
    });
    match out {
        Some(s) => to_jstring(&mut env, s),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_startAnalyze<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    root: JString<'l>,
) -> jlong {
    run(&mut env, |env| {
        let root = PathBuf::from(read_str(env, &root)?);
        let ctl = Arc::new(crate::analyze::AnalyzeCtl::new());
        let id = jobs::register(Job::Analyze(ctl.clone()));
        let worker = ctl.clone();
        if let Err(e) = spawn_named("rusty-analyze", move || crate::analyze::run(root, worker)) {
            jobs::release(id);
            return Err(e);
        }
        Ok(id as jlong)
    })
    .unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_pollAnalyze<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    id: jlong,
) -> jstring {
    let out = run(&mut env, |_| match jobs::get(id as i64) {
        Some(Job::Analyze(c)) => Ok(c.poll()),
        _ => Err("unknown job".to_string()),
    });
    match out {
        Some(s) => to_jstring(&mut env, s),
        None => std::ptr::null_mut(),
    }
}

fn split_paths(raw: &str) -> Vec<String> {
    raw.split('\n').filter(|s| !s.is_empty()).map(crate::fs::unescape).collect()
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_bulkPreview<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    paths: JString<'l>,
    template: JString<'l>,
    start: jlong,
) -> jstring {
    let out = run(&mut env, |env| {
        let paths = split_paths(&read_str(env, &paths)?);
        let template = read_str(env, &template)?;
        let names = crate::bulk::preview(&paths, &template, start.max(0) as u64).map_err(|e| e.to_string())?;
        Ok(names.iter().map(|n| crate::fs::escape(n)).collect::<Vec<_>>().join("\n"))
    });
    match out {
        Some(s) => to_jstring(&mut env, s),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_bulkRename<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    paths: JString<'l>,
    template: JString<'l>,
    start: jlong,
) -> jstring {
    let out = run(&mut env, |env| {
        let paths = split_paths(&read_str(env, &paths)?);
        let template = read_str(env, &template)?;
        let new = crate::bulk::apply(&paths, &template, start.max(0) as u64).map_err(|e| e.to_string())?;
        Ok(new.iter().map(|n| crate::fs::escape(n)).collect::<Vec<_>>().join("\n"))
    });
    match out {
        Some(s) => to_jstring(&mut env, s),
        None => std::ptr::null_mut(),
    }
}

// ---- Phase 5: network storage ---------------------------------------------------------------

fn parse_profile(env: &mut JNIEnv, s: &JString) -> Result<crate::net::Profile, String> {
    let wire = read_str(env, s)?;
    crate::net::Profile::parse(&wire)
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_netList<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    profile: JString<'l>,
    path: JString<'l>,
) -> jstring {
    let out = run(&mut env, |env| {
        let p = parse_profile(env, &profile)?;
        let path = read_str(env, &path)?;
        let entries = crate::net::with_conn(&p, |r| r.list(&crate::net::norm(&path))).map_err(|e| e.to_string())?;
        Ok(crate::fs::encode(&entries))
    });
    match out {
        Some(s) => to_jstring(&mut env, s),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_netMkdir<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    profile: JString<'l>,
    path: JString<'l>,
) {
    let _ = run(&mut env, |env| {
        let p = parse_profile(env, &profile)?;
        let path = read_str(env, &path)?;
        crate::net::with_conn(&p, |r| r.mkdir(&crate::net::norm(&path))).map_err(|e| e.to_string())
    });
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_netRename<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    profile: JString<'l>,
    from: JString<'l>,
    to: JString<'l>,
) {
    let _ = run(&mut env, |env| {
        let p = parse_profile(env, &profile)?;
        let from = crate::net::norm(&read_str(env, &from)?);
        let to = crate::net::norm(&read_str(env, &to)?);
        crate::net::with_conn(&p, |r| {
            if r.stat(&to)?.is_some() {
                return Err(std::io::Error::new(std::io::ErrorKind::AlreadyExists, "an item with that name already exists"));
            }
            r.rename(&from, &to)
        })
        .map_err(|e| e.to_string())
    });
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_netForget<'l>(
    _env: JNIEnv<'l>,
    _this: JObject<'l>,
) {
    crate::net::forget_all();
}

fn start_net_job<F>(env: &mut JNIEnv, name: &str, work: F) -> jlong
where
    F: FnOnce(Arc<OpCtl>) + Send + 'static,
{
    let _ = env;
    let ctl = Arc::new(OpCtl::new());
    let id = jobs::register(Job::Op(ctl.clone()));
    let worker = ctl.clone();
    let finisher = ctl.clone();
    if let Err(e) = spawn_named(name, move || {
        work(worker);
        finisher.mark_finished();
    }) {
        jobs::release(id);
        let _ = e;
        return -1;
    }
    id as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_netStartUpload<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    profile: JString<'l>,
    sources: JString<'l>,
    dest_dir: JString<'l>,
    conflict: jni::sys::jint,
) -> jlong {
    run(&mut env, |env| {
        let p = parse_profile(env, &profile)?;
        let srcs: Vec<PathBuf> = split_paths(&read_str(env, &sources)?).into_iter().map(PathBuf::from).collect();
        let dest = read_str(env, &dest_dir)?;
        let policy = Conflict::from_i32(conflict);
        let id = start_net_job(env, "rusty-net-up", move |ctl| crate::net::upload_job(&p, &srcs, &dest, policy, &ctl));
        if id < 0 { Err("could not start the transfer".to_string()) } else { Ok(id) }
    })
    .unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_netStartDownload<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    profile: JString<'l>,
    sources: JString<'l>,
    dest_dir: JString<'l>,
    conflict: jni::sys::jint,
) -> jlong {
    run(&mut env, |env| {
        let p = parse_profile(env, &profile)?;
        let srcs = split_paths(&read_str(env, &sources)?);
        let dest = PathBuf::from(read_str(env, &dest_dir)?);
        let policy = Conflict::from_i32(conflict);
        let id = start_net_job(env, "rusty-net-down", move |ctl| crate::net::download_job(&p, &srcs, &dest, policy, &ctl));
        if id < 0 { Err("could not start the transfer".to_string()) } else { Ok(id) }
    })
    .unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_com_suhareb_rustyexplorer_core_filesystem_RustEngine_netStartDelete<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    profile: JString<'l>,
    paths: JString<'l>,
) -> jlong {
    run(&mut env, |env| {
        let p = parse_profile(env, &profile)?;
        let list = split_paths(&read_str(env, &paths)?);
        let id = start_net_job(env, "rusty-net-del", move |ctl| crate::net::delete_job(&p, &list, &ctl));
        if id < 0 { Err("could not start the operation".to_string()) } else { Ok(id) }
    })
    .unwrap_or(-1)
}
