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
