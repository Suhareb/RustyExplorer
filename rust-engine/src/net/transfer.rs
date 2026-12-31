//! Upload, download and delete jobs over any [`Remote`]. They report through [`OpCtl`], so the app polls
//! them exactly like local file operations (progress, cancel, errors, skipped items).

use std::fs::{self, File, OpenOptions};
use std::io::{self, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::Ordering::Relaxed;

use super::{connect, join, other, split, Profile, Remote};
use crate::fs::Kind;
use crate::ops::{tree_size, unique_path, Conflict, OpCtl};

fn cancelled() -> io::Error {
    io::Error::new(io::ErrorKind::Interrupted, "cancelled")
}

fn is_cancel(e: &io::Error, ctl: &OpCtl) -> bool {
    e.kind() == io::ErrorKind::Interrupted && ctl.is_cancelled()
}

fn progress_fn(ctl: &OpCtl) -> impl FnMut(u64) -> bool + '_ {
    move |n| {
        ctl.bytes_done.fetch_add(n, Relaxed);
        !ctl.is_cancelled()
    }
}

/// `name (1).ext`, `name (2).ext`, ... that does not yet exist on the remote side.
fn unique_remote(r: &mut dyn Remote, dir: &str, name: &str, is_dir: bool) -> io::Result<String> {
    let local = unique_name_candidates(name, is_dir);
    for cand in local {
        let p = join(dir, &cand);
        if r.stat(&p)?.is_none() {
            return Ok(p);
        }
    }
    Err(other("could not find a free name"))
}

fn unique_name_candidates(name: &str, is_dir: bool) -> Vec<String> {
    let dot = name.rfind('.');
    let (stem, ext) = match dot {
        Some(i) if i > 0 && !is_dir => (&name[..i], &name[i..]),
        _ => (name, ""),
    };
    (1..=1000).map(|n| format!("{stem} ({n}){ext}")).collect()
}

// ---- upload ----------------------------------------------------------------------------------

pub fn upload_job(p: &Profile, sources: &[PathBuf], dest_dir: &str, conflict: Conflict, ctl: &OpCtl) {
    let outcome = catch_unwind(AssertUnwindSafe(|| {
        let mut r = match connect(p) {
            Ok(r) => r,
            Err(e) => {
                ctl.err(e.to_string());
                return;
            }
        };
        let total: u64 = sources.iter().map(|s| tree_size(s, ctl)).sum();
        ctl.bytes_total.store(total, Relaxed);
        let dest = super::norm(dest_dir);
        for s in sources {
            if ctl.is_cancelled() {
                break;
            }
            if let Err(e) = upload_item(&mut *r, s, &dest, conflict, ctl) {
                if is_cancel(&e, ctl) {
                    break;
                }
                ctl.err(format!("{}: {}", s.display(), e));
            }
        }
    }));
    if outcome.is_err() {
        ctl.err("internal error in the file engine".into());
    }
    ctl.finished.store(true, Relaxed);
}

fn upload_item(r: &mut dyn Remote, src: &Path, dest_dir: &str, conflict: Conflict, ctl: &OpCtl) -> io::Result<()> {
    ctl.check()?;
    let md = fs::symlink_metadata(src)?;
    if md.file_type().is_symlink() {
        ctl.warn(format!("Skipped symbolic link: {}", src.display()));
        return Ok(());
    }
    let name = src
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .ok_or_else(|| other("path has no file name"))?;
    let mut target = join(dest_dir, &name);
    let existing = r.stat(&target)?;

    if md.is_dir() {
        match existing {
            Some(st) if st.is_dir && conflict != Conflict::KeepBoth => {} // merge into the existing folder
            Some(_) => match conflict {
                Conflict::KeepBoth => {
                    target = unique_remote(r, dest_dir, &name, true)?;
                    r.mkdir(&target)?;
                }
                Conflict::Skip => {
                    ctl.skipped.fetch_add(1, Relaxed);
                    return Ok(());
                }
                Conflict::Replace => return Err(other("a file with this name already exists")),
            },
            None => r.mkdir(&target)?,
        }
        ctl.dirs.fetch_add(1, Relaxed);
        let mut kids: Vec<PathBuf> = fs::read_dir(src)?.flatten().map(|e| e.path()).collect();
        kids.sort();
        for k in kids {
            ctl.check()?;
            if let Err(e) = upload_item(r, &k, &target, conflict, ctl) {
                if is_cancel(&e, ctl) {
                    return Err(e);
                }
                ctl.err(format!("{}: {}", k.display(), e));
            }
        }
        return Ok(());
    }

    let mut overwrite = false;
    if let Some(st) = existing {
        match conflict {
            Conflict::Skip => {
                ctl.skipped.fetch_add(1, Relaxed);
                ctl.bytes_done.fetch_add(md.len(), Relaxed);
                return Ok(());
            }
            Conflict::KeepBoth => target = unique_remote(r, dest_dir, &name, false)?,
            Conflict::Replace => {
                if st.is_dir {
                    return Err(other("a folder with this name already exists"));
                }
                overwrite = true;
            }
        }
    }
    upload_file(r, src, md.len(), &target, overwrite, ctl)
}

fn upload_file(r: &mut dyn Remote, src: &Path, size: u64, target: &str, overwrite: bool, ctl: &OpCtl) -> io::Result<()> {
    ctl.set_current(src);
    let mut file = File::open(src)?;
    if !r.uses_temp_upload() {
        r.upload(target, 0, &mut file, size, &mut progress_fn(ctl))?;
        ctl.files.fetch_add(1, Relaxed);
        return Ok(());
    }
    let (parent, name) = split(target);
    let tmp = join(&parent, &format!(".{name}.rusty-part"));
    let mut offset = 0u64;
    if r.can_resume_upload() {
        if let Some(st) = r.stat(&tmp)? {
            if !st.is_dir && st.size > 0 && st.size < size {
                offset = st.size;
            }
        }
    }
    if offset > 0 {
        file.seek(SeekFrom::Start(offset))?;
        ctl.bytes_done.fetch_add(offset, Relaxed);
    }
    if let Err(e) = r.upload(&tmp, offset, &mut file, size, &mut progress_fn(ctl)) {
        return Err(e); // the partial temp file stays so the transfer can resume
    }
    if overwrite {
        let _ = r.remove_file(target);
    }
    r.rename(&tmp, target)?;
    ctl.files.fetch_add(1, Relaxed);
    Ok(())
}

// ---- download --------------------------------------------------------------------------------

pub fn download_job(p: &Profile, sources: &[String], dest_dir: &Path, conflict: Conflict, ctl: &OpCtl) {
    let outcome = catch_unwind(AssertUnwindSafe(|| {
        if !dest_dir.is_dir() {
            ctl.err(format!("{}: destination is not a folder", dest_dir.display()));
            return;
        }
        let mut r = match connect(p) {
            Ok(r) => r,
            Err(e) => {
                ctl.err(e.to_string());
                return;
            }
        };
        for s in sources {
            if ctl.is_cancelled() {
                break;
            }
            if let Err(e) = download_item(&mut *r, &super::norm(s), dest_dir, conflict, ctl) {
                if is_cancel(&e, ctl) {
                    break;
                }
                ctl.err(format!("{}: {}", s, e));
            }
        }
    }));
    if outcome.is_err() {
        ctl.err("internal error in the file engine".into());
    }
    ctl.finished.store(true, Relaxed);
}

fn download_item(r: &mut dyn Remote, src: &str, dest_dir: &Path, conflict: Conflict, ctl: &OpCtl) -> io::Result<()> {
    ctl.check()?;
    let st = r.stat(src)?.ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "not found on the server"))?;
    let (_, name) = split(src);
    if name.is_empty() {
        return Err(other("cannot download the root folder; select its contents instead"));
    }
    let mut target = dest_dir.join(&name);
    let existing = fs::symlink_metadata(&target).ok();

    if st.is_dir {
        match &existing {
            Some(t) if t.is_dir() && conflict != Conflict::KeepBoth => {}
            Some(_) => match conflict {
                Conflict::KeepBoth => {
                    target = unique_path(dest_dir, std::ffi::OsStr::new(&name), true);
                    fs::create_dir(&target)?;
                }
                Conflict::Skip => {
                    ctl.skipped.fetch_add(1, Relaxed);
                    return Ok(());
                }
                Conflict::Replace => return Err(other("a file with this name already exists")),
            },
            None => fs::create_dir(&target)?,
        }
        ctl.dirs.fetch_add(1, Relaxed);
        for e in r.list(src)? {
            ctl.check()?;
            let child = join(src, &e.name);
            if e.kind == Kind::Symlink {
                ctl.warn(format!("Skipped symbolic link: {child}"));
                continue;
            }
            if let Err(err) = download_item(r, &child, &target, conflict, ctl) {
                if is_cancel(&err, ctl) {
                    return Err(err);
                }
                ctl.err(format!("{child}: {err}"));
            }
        }
        return Ok(());
    }

    ctl.bytes_total.fetch_add(st.size, Relaxed);
    let mut overwrite = false;
    if let Some(t) = &existing {
        match conflict {
            Conflict::Skip => {
                ctl.skipped.fetch_add(1, Relaxed);
                ctl.bytes_done.fetch_add(st.size, Relaxed);
                return Ok(());
            }
            Conflict::KeepBoth => target = unique_path(dest_dir, std::ffi::OsStr::new(&name), false),
            Conflict::Replace => {
                if t.is_dir() {
                    return Err(other("a folder with this name already exists"));
                }
                overwrite = true;
            }
        }
    }
    let _ = overwrite; // rename() below replaces an existing file
    download_file(r, src, st.size, &target, ctl)
}

fn download_file(r: &mut dyn Remote, remote: &str, size: u64, target: &Path, ctl: &OpCtl) -> io::Result<()> {
    ctl.set_current(Path::new(remote));
    let parent = target.parent().ok_or_else(|| other("bad destination"))?;
    let name = target.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
    let tmp = parent.join(format!(".{name}.rusty-part"));
    let mut offset = 0u64;
    if let Ok(md) = fs::metadata(&tmp) {
        if md.is_file() && md.len() > 0 && md.len() < size {
            offset = md.len();
        }
    }
    let mut out = if offset > 0 {
        OpenOptions::new().append(true).open(&tmp)?
    } else {
        File::create(&tmp)?
    };
    ctl.bytes_done.fetch_add(offset, Relaxed);
    let res = r.download(remote, offset, &mut out, &mut progress_fn(ctl));
    out.flush()?;
    drop(out);
    match res {
        Ok(()) => {}
        Err(e) => return Err(e), // keep the partial file so the download can resume
    }
    let got = fs::metadata(&tmp)?.len();
    if got != size {
        let _ = fs::remove_file(&tmp);
        return Err(other(format!("incomplete download ({got} of {size} bytes)")));
    }
    fs::rename(&tmp, target)?;
    ctl.files.fetch_add(1, Relaxed);
    Ok(())
}

// ---- delete ----------------------------------------------------------------------------------

pub fn delete_job(p: &Profile, paths: &[String], ctl: &OpCtl) {
    let outcome = catch_unwind(AssertUnwindSafe(|| {
        let mut r = match connect(p) {
            Ok(r) => r,
            Err(e) => {
                ctl.err(e.to_string());
                return;
            }
        };
        for s in paths {
            if ctl.is_cancelled() {
                break;
            }
            let path = super::norm(s);
            if path == "/" {
                ctl.err("refusing to delete the root folder".into());
                continue;
            }
            if let Err(e) = delete_item(&mut *r, &path, ctl) {
                if is_cancel(&e, ctl) {
                    break;
                }
                ctl.err(format!("{s}: {e}"));
            }
        }
    }));
    if outcome.is_err() {
        ctl.err("internal error in the file engine".into());
    }
    ctl.finished.store(true, Relaxed);
}

fn delete_item(r: &mut dyn Remote, path: &str, ctl: &OpCtl) -> io::Result<()> {
    ctl.check()?;
    ctl.set_current(Path::new(path));
    let Some(st) = r.stat(path)? else {
        return Err(io::Error::new(io::ErrorKind::NotFound, "not found on the server"));
    };
    if st.is_dir {
        for e in r.list(path)? {
            ctl.check()?;
            let child = join(path, &e.name);
            let res = if e.kind == Kind::Dir {
                delete_item(r, &child, ctl)
            } else {
                r.remove_file(&child).map(|_| {
                    ctl.files.fetch_add(1, Relaxed);
                })
            };
            if let Err(err) = res {
                if is_cancel(&err, ctl) {
                    return Err(err);
                }
                ctl.err(format!("{child}: {err}"));
            }
        }
        r.remove_dir(path)?;
        ctl.dirs.fetch_add(1, Relaxed);
    } else {
        r.remove_file(path)?;
        ctl.files.fetch_add(1, Relaxed);
    }
    Ok(())
}

#[allow(dead_code)]
fn unused(_: &dyn Write, _: io::Error) -> io::Error {
    cancelled()
}
