//! Copy / move / delete / scan jobs with progress, cancellation and conflict policies.
//!
//! Safety rules enforced here:
//! * nothing is overwritten unless the caller chose [`Conflict::Replace`];
//! * a move that falls back to copy-then-delete never deletes the source unless
//!   every item was copied (no errors, no skipped symlinks);
//! * folders cannot be copied or moved into themselves;
//! * symlinks are never followed (symlinks inside copied trees are skipped with a warning).

use std::ffi::OsStr;
use std::fs;
use std::io;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering::Relaxed};
use std::sync::{Arc, Mutex};

use crate::fs::{copy_file_with, escape};

const MAX_MESSAGES: usize = 200;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum OpKind {
    Copy,
    Move,
    Delete,
    Scan,
    Extract,
    Zip,
}

impl OpKind {
    pub fn from_i32(v: i32) -> Option<Self> {
        match v {
            0 => Some(OpKind::Copy),
            1 => Some(OpKind::Move),
            2 => Some(OpKind::Delete),
            3 => Some(OpKind::Scan),
            4 => Some(OpKind::Extract),
            5 => Some(OpKind::Zip),
            _ => None,
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Conflict {
    Skip,
    Replace,
    KeepBoth,
}

impl Conflict {
    pub fn from_i32(v: i32) -> Self {
        match v {
            1 => Conflict::Replace,
            2 => Conflict::KeepBoth,
            _ => Conflict::Skip,
        }
    }
}

/// Shared state of one running job; polled by Kotlin.
#[derive(Default)]
pub struct OpCtl {
    pub(crate) cancel: AtomicBool,
    pub(crate) finished: AtomicBool,
    pub(crate) bytes_done: AtomicU64,
    pub(crate) bytes_total: AtomicU64,
    pub(crate) files: AtomicU64,
    pub(crate) dirs: AtomicU64,
    pub(crate) skipped: AtomicU64,
    current: Mutex<String>,
    errors: Mutex<Vec<String>>,
    warnings: Mutex<Vec<String>>,
}

impl OpCtl {
    pub fn new() -> Self {
        Self::default()
    }
    pub fn cancel(&self) {
        self.cancel.store(true, Relaxed);
    }
    pub fn is_cancelled(&self) -> bool {
        self.cancel.load(Relaxed)
    }
    /// Used by jobs that are not driven by [`run_ext`] (network transfers).
    pub fn mark_finished(&self) {
        self.finished.store(true, Relaxed);
    }
    pub fn is_finished(&self) -> bool {
        self.finished.load(Relaxed)
    }
    pub(crate) fn check(&self) -> io::Result<()> {
        if self.is_cancelled() {
            Err(cancelled_err())
        } else {
            Ok(())
        }
    }
    pub(crate) fn set_current(&self, p: &Path) {
        if let Ok(mut c) = self.current.lock() {
            *c = p.to_string_lossy().into_owned();
        }
    }
    pub(crate) fn err(&self, msg: String) {
        if let Ok(mut v) = self.errors.lock() {
            if v.len() < MAX_MESSAGES {
                v.push(msg);
            }
        }
    }
    pub(crate) fn warn(&self, msg: String) {
        if let Ok(mut v) = self.warnings.lock() {
            if v.len() < MAX_MESSAGES {
                v.push(msg);
            }
        }
    }
    fn problems(&self) -> usize {
        self.errors.lock().map(|v| v.len()).unwrap_or(0) + self.warnings.lock().map(|v| v.len()).unwrap_or(0)
    }
    pub fn error_count(&self) -> usize {
        self.errors.lock().map(|v| v.len()).unwrap_or(0)
    }
    pub fn files(&self) -> u64 {
        self.files.load(Relaxed)
    }
    pub fn dirs(&self) -> u64 {
        self.dirs.load(Relaxed)
    }
    pub fn bytes_done(&self) -> u64 {
        self.bytes_done.load(Relaxed)
    }
    pub fn skipped(&self) -> u64 {
        self.skipped.load(Relaxed)
    }

    /// `H\tfinished\tcancelled\tbytesDone\tbytesTotal\tfiles\tdirs\tskipped\tcurrent`, then
    /// `E\tmessage` / `W\tmessage` lines.
    pub fn encode_poll(&self) -> String {
        let current = self.current.lock().map(|c| c.clone()).unwrap_or_default();
        let mut s = format!(
            "H\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\n",
            self.finished.load(Relaxed) as u8,
            self.cancel.load(Relaxed) as u8,
            self.bytes_done.load(Relaxed),
            self.bytes_total.load(Relaxed),
            self.files.load(Relaxed),
            self.dirs.load(Relaxed),
            self.skipped.load(Relaxed),
            escape(&current)
        );
        if let Ok(v) = self.errors.lock() {
            for e in v.iter() {
                s.push_str("E\t");
                s.push_str(&escape(e));
                s.push('\n');
            }
        }
        if let Ok(v) = self.warnings.lock() {
            for w in v.iter() {
                s.push_str("W\t");
                s.push_str(&escape(w));
                s.push('\n');
            }
        }
        s
    }
}

fn cancelled_err() -> io::Error {
    io::Error::new(io::ErrorKind::Interrupted, "cancelled")
}

fn is_cancel(e: &io::Error) -> bool {
    e.kind() == io::ErrorKind::Interrupted && e.to_string() == "cancelled"
}

pub(crate) fn invalid(msg: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, msg.to_string())
}

pub(crate) fn exists_nofollow(p: &Path) -> bool {
    fs::symlink_metadata(p).is_ok()
}

/// `name (1).ext`, `name (2).ext`, ... — the first that does not exist in `dir`.
pub fn unique_path(dir: &Path, name: &OsStr, is_dir: bool) -> PathBuf {
    let p = Path::new(name);
    let (stem, ext) = if is_dir {
        (name.to_string_lossy().into_owned(), None)
    } else {
        (
            p.file_stem().unwrap_or(name).to_string_lossy().into_owned(),
            p.extension().map(|e| e.to_string_lossy().into_owned()),
        )
    };
    for n in 1u32..=10_000 {
        let cand = match &ext {
            Some(e) => format!("{stem} ({n}).{e}"),
            None => format!("{stem} ({n})"),
        };
        let path = dir.join(cand);
        if !exists_nofollow(&path) {
            return path;
        }
    }
    dir.join(format!("{stem} (copy)"))
}

fn is_inside(dir: &Path, ancestor: &Path) -> io::Result<bool> {
    Ok(fs::canonicalize(dir)?.starts_with(fs::canonicalize(ancestor)?))
}

pub(crate) fn tree_size(path: &Path, ctl: &OpCtl) -> u64 {
    let mut total = 0u64;
    let mut stack = vec![path.to_path_buf()];
    while let Some(p) = stack.pop() {
        if ctl.is_cancelled() {
            break;
        }
        let Ok(md) = fs::symlink_metadata(&p) else { continue };
        if md.is_dir() {
            if let Ok(rd) = fs::read_dir(&p) {
                for e in rd.flatten() {
                    stack.push(e.path());
                }
            }
        } else if md.is_file() {
            total += md.len();
        }
    }
    total
}

fn each_child(dir: &Path, ctl: &OpCtl, mut f: impl FnMut(&Path) -> io::Result<()>) -> io::Result<()> {
    for child in fs::read_dir(dir)? {
        ctl.check()?;
        let path = match child {
            Ok(c) => c.path(),
            Err(e) => {
                ctl.err(format!("{}: {}", dir.display(), e));
                continue;
            }
        };
        if let Err(e) = f(&path) {
            if is_cancel(&e) {
                return Err(e);
            }
            ctl.err(format!("{}: {}", path.display(), e));
        }
    }
    Ok(())
}

fn copy_one_file(src: &Path, target: &Path, overwrite: bool, ctl: &OpCtl) -> io::Result<()> {
    ctl.set_current(src);
    copy_file_with(src, target, overwrite, &mut |n| {
        ctl.bytes_done.fetch_add(n, Relaxed);
        !ctl.is_cancelled()
    })?;
    ctl.files.fetch_add(1, Relaxed);
    Ok(())
}

fn copy_item(src: &Path, dst_dir: &Path, conflict: Conflict, ctl: &OpCtl) -> io::Result<()> {
    ctl.check()?;
    let name = src.file_name().ok_or_else(|| invalid("path has no file name"))?;
    let md = fs::symlink_metadata(src)?;
    if md.file_type().is_symlink() {
        ctl.warn(format!("Skipped symbolic link: {}", src.display()));
        return Ok(());
    }
    let mut target = dst_dir.join(name);
    let existing = fs::symlink_metadata(&target).ok();

    if md.is_dir() {
        if is_inside(dst_dir, src)? {
            return Err(invalid("cannot copy a folder into itself"));
        }
        match &existing {
            Some(t) if t.is_dir() && conflict != Conflict::KeepBoth => {} // merge into existing folder
            Some(_) => match conflict {
                Conflict::KeepBoth => {
                    target = unique_path(dst_dir, name, true);
                    fs::create_dir(&target)?;
                }
                Conflict::Skip => {
                    ctl.skipped.fetch_add(1, Relaxed);
                    return Ok(());
                }
                Conflict::Replace => return Err(invalid("a file with this name already exists")),
            },
            None => fs::create_dir(&target)?,
        }
        ctl.dirs.fetch_add(1, Relaxed);
        return each_child(src, ctl, |c| copy_item(c, &target, conflict, ctl));
    }

    let mut overwrite = false;
    if let Some(t) = &existing {
        match conflict {
            Conflict::Skip => {
                ctl.skipped.fetch_add(1, Relaxed);
                return Ok(());
            }
            Conflict::KeepBoth => target = unique_path(dst_dir, name, false),
            Conflict::Replace => {
                if t.is_dir() {
                    return Err(invalid("a folder with this name already exists"));
                }
                overwrite = true;
            }
        }
    }
    copy_one_file(src, &target, overwrite, ctl)
}

fn move_by_copy(src: &Path, target: &Path, md: &fs::Metadata, ctl: &OpCtl) -> io::Result<()> {
    let before = ctl.problems();
    if md.is_dir() {
        fs::create_dir_all(target)?;
        each_child(src, ctl, |c| copy_item(c, target, Conflict::Replace, ctl))?;
    } else {
        copy_one_file(src, target, true, ctl)?;
    }
    if ctl.problems() > before {
        return Err(invalid("some items could not be copied, so the original was kept"));
    }
    if md.is_dir() {
        fs::remove_dir_all(src)
    } else {
        fs::remove_file(src)
    }
}

fn move_item(src: &Path, dst_dir: &Path, conflict: Conflict, ctl: &OpCtl) -> io::Result<()> {
    ctl.check()?;
    let name = src.file_name().ok_or_else(|| invalid("path has no file name"))?;
    let md = fs::symlink_metadata(src)?;
    if md.is_dir() && is_inside(dst_dir, src)? {
        return Err(invalid("cannot move a folder into itself"));
    }
    let mut target = dst_dir.join(name);
    if let Ok(t) = fs::symlink_metadata(&target) {
        if let (Ok(a), Ok(b)) = (fs::canonicalize(src), fs::canonicalize(&target)) {
            if a == b {
                ctl.warn(format!("{} is already in that folder", name.to_string_lossy()));
                return Ok(());
            }
        }
        match conflict {
            Conflict::Skip => {
                ctl.skipped.fetch_add(1, Relaxed);
                return Ok(());
            }
            Conflict::KeepBoth => target = unique_path(dst_dir, name, md.is_dir()),
            Conflict::Replace => {
                if md.is_dir() && t.is_dir() {
                    each_child(src, ctl, |c| move_item(c, &target, Conflict::Replace, ctl))?;
                    let _ = fs::remove_dir(src); // succeeds only once emptied
                    ctl.dirs.fetch_add(1, Relaxed);
                    return Ok(());
                }
                if md.is_dir() != t.is_dir() {
                    return Err(invalid("an item of a different type already exists"));
                }
            }
        }
    }
    ctl.set_current(src);
    match fs::rename(src, &target) {
        Ok(()) => {
            if md.is_dir() {
                ctl.dirs.fetch_add(1, Relaxed);
            } else {
                ctl.files.fetch_add(1, Relaxed);
                ctl.bytes_done.fetch_add(md.len(), Relaxed);
            }
            Ok(())
        }
        // EXDEV: different filesystem. Copy fully, then delete the source.
        Err(e) if e.raw_os_error() == Some(18) => move_by_copy(src, &target, &md, ctl),
        Err(e) => Err(e),
    }
}

fn delete_item(path: &Path, ctl: &OpCtl) -> io::Result<()> {
    ctl.check()?;
    if path.components().count() <= 1 {
        return Err(invalid("refusing to delete a root path"));
    }
    let md = fs::symlink_metadata(path)?;
    ctl.set_current(path);
    if md.is_dir() {
        each_child(path, ctl, |c| delete_item(c, ctl))?;
        fs::remove_dir(path)?;
        ctl.dirs.fetch_add(1, Relaxed);
    } else {
        fs::remove_file(path)?; // for a symlink this removes only the link
        ctl.files.fetch_add(1, Relaxed);
        ctl.bytes_done.fetch_add(md.len(), Relaxed);
    }
    Ok(())
}

fn scan_item(path: &Path, ctl: &OpCtl) -> io::Result<()> {
    ctl.check()?;
    let md = fs::symlink_metadata(path)?;
    if md.is_dir() {
        ctl.dirs.fetch_add(1, Relaxed);
        ctl.set_current(path);
        each_child(path, ctl, |c| scan_item(c, ctl))
    } else if md.is_file() {
        ctl.files.fetch_add(1, Relaxed);
        ctl.bytes_done.fetch_add(md.len(), Relaxed);
        Ok(())
    } else {
        Ok(()) // symlinks and special files are not counted
    }
}

/// Extra parameters for archive jobs.
#[derive(Default, Clone)]
pub struct OpExtra {
    /// ZIP compression level: 0 = store, 1..=9 deflate.
    pub level: i64,
    /// Archive entries to extract (empty = everything).
    pub only: Vec<String>,
}

/// Runs a whole job on the calling thread and marks it finished.
pub fn run(kind: OpKind, sources: Vec<PathBuf>, dest: PathBuf, conflict: Conflict, ctl: Arc<OpCtl>) {
    run_ext(kind, sources, dest, conflict, OpExtra::default(), ctl)
}

/// Like [`run`], with archive parameters.
/// For `Extract`, `sources[0]` is the archive and `dest` the target folder.
/// For `Zip`, `sources` are the items to add and `dest` is the full path of the `.zip` to create.
pub fn run_ext(
    kind: OpKind,
    sources: Vec<PathBuf>,
    dest: PathBuf,
    conflict: Conflict,
    extra: OpExtra,
    ctl: Arc<OpCtl>,
) {
    let outcome = catch_unwind(AssertUnwindSafe(|| {
        match kind {
            OpKind::Copy | OpKind::Move => {
                if !dest.is_dir() {
                    ctl.err(format!("{}: destination is not a folder", dest.display()));
                    return;
                }
                let total: u64 = sources.iter().map(|s| tree_size(s, &ctl)).sum();
                ctl.bytes_total.store(total, Relaxed);
            }
            OpKind::Zip => {
                let total: u64 = sources.iter().map(|s| tree_size(s, &ctl)).sum();
                ctl.bytes_total.store(total, Relaxed);
                if let Err(e) = crate::archive::create_zip(&sources, &dest, extra.level, conflict, &ctl) {
                    if !is_cancel(&e) {
                        ctl.err(format!("{}: {}", dest.display(), e));
                    }
                }
                return;
            }
            OpKind::Extract => {
                let Some(archive) = sources.first() else {
                    ctl.err("no archive given".to_string());
                    return;
                };
                if let Ok(list) = crate::archive::list(archive) {
                    let total: u64 = list
                        .iter()
                        .filter(|e| !e.is_dir && crate::archive::selected(&e.path, &extra.only))
                        .map(|e| e.size)
                        .sum();
                    ctl.bytes_total.store(total, Relaxed);
                }
                if let Err(e) = crate::archive::extract(archive, &dest, &extra.only, conflict, &ctl) {
                    if !is_cancel(&e) {
                        ctl.err(format!("{}: {}", archive.display(), e));
                    }
                }
                return;
            }
            _ => {}
        }
        for s in &sources {
            if ctl.is_cancelled() {
                break;
            }
            let r = match kind {
                OpKind::Copy => copy_item(s, &dest, conflict, &ctl),
                OpKind::Move => move_item(s, &dest, conflict, &ctl),
                OpKind::Delete => delete_item(s, &ctl),
                OpKind::Scan => scan_item(s, &ctl),
                OpKind::Extract | OpKind::Zip => Ok(()),
            };
            if let Err(e) = r {
                if is_cancel(&e) {
                    break;
                }
                ctl.err(format!("{}: {}", s.display(), e));
            }
        }
    }));
    if outcome.is_err() {
        ctl.err("internal error in the file engine".to_string());
    }
    ctl.finished.store(true, Relaxed);
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    fn run_sync(kind: OpKind, sources: &[&Path], dest: &Path, c: Conflict) -> Arc<OpCtl> {
        let ctl = Arc::new(OpCtl::new());
        run(kind, sources.iter().map(|p| p.to_path_buf()).collect(), dest.to_path_buf(), c, ctl.clone());
        assert!(ctl.is_finished());
        ctl
    }

    fn tree(root: &Path) {
        fs::create_dir_all(root.join("d/sub")).unwrap();
        fs::write(root.join("d/a.txt"), b"new-a").unwrap();
        fs::write(root.join("d/sub/b.txt"), b"new-b").unwrap();
    }

    #[test]
    fn copies_a_tree_with_progress_counts() {
        let d = tempdir().unwrap();
        let src = d.path().join("src");
        let dst = d.path().join("dst");
        fs::create_dir_all(&dst).unwrap();
        tree(&src);
        let ctl = run_sync(OpKind::Copy, &[&src.join("d")], &dst, Conflict::Skip);
        assert_eq!(ctl.error_count(), 0);
        assert_eq!(fs::read(dst.join("d/sub/b.txt")).unwrap(), b"new-b");
        assert_eq!(ctl.files(), 2);
        assert_eq!(ctl.bytes_done(), 10);
        assert!(src.join("d/a.txt").exists());
    }

    #[test]
    fn skip_keeps_existing_files_but_merges_the_rest() {
        let d = tempdir().unwrap();
        let src = d.path().join("src");
        let dst = d.path().join("dst");
        tree(&src);
        fs::create_dir_all(dst.join("d")).unwrap();
        fs::write(dst.join("d/a.txt"), b"old").unwrap();
        let ctl = run_sync(OpKind::Copy, &[&src.join("d")], &dst, Conflict::Skip);
        assert_eq!(fs::read(dst.join("d/a.txt")).unwrap(), b"old");
        assert_eq!(fs::read(dst.join("d/sub/b.txt")).unwrap(), b"new-b");
        assert_eq!(ctl.skipped(), 1);
    }

    #[test]
    fn replace_overwrites_and_keep_both_does_not() {
        let d = tempdir().unwrap();
        let src = d.path().join("src");
        let dst = d.path().join("dst");
        fs::create_dir_all(&src).unwrap();
        fs::create_dir_all(&dst).unwrap();
        fs::write(src.join("f.txt"), b"new").unwrap();
        fs::write(dst.join("f.txt"), b"old").unwrap();
        run_sync(OpKind::Copy, &[&src.join("f.txt")], &dst, Conflict::KeepBoth);
        assert_eq!(fs::read(dst.join("f.txt")).unwrap(), b"old");
        assert_eq!(fs::read(dst.join("f (1).txt")).unwrap(), b"new");
        run_sync(OpKind::Copy, &[&src.join("f.txt")], &dst, Conflict::Replace);
        assert_eq!(fs::read(dst.join("f.txt")).unwrap(), b"new");
    }

    #[test]
    fn folder_cannot_be_copied_or_moved_into_itself() {
        let d = tempdir().unwrap();
        tree(d.path());
        let inner = d.path().join("d/sub");
        let c = run_sync(OpKind::Copy, &[&d.path().join("d")], &inner, Conflict::Skip);
        assert_eq!(c.error_count(), 1);
        let m = run_sync(OpKind::Move, &[&d.path().join("d")], &inner, Conflict::Skip);
        assert_eq!(m.error_count(), 1);
        assert!(d.path().join("d/a.txt").exists());
    }

    #[test]
    fn move_renames_and_removes_the_source() {
        let d = tempdir().unwrap();
        let src = d.path().join("src");
        let dst = d.path().join("dst");
        tree(&src);
        fs::create_dir_all(&dst).unwrap();
        let ctl = run_sync(OpKind::Move, &[&src.join("d")], &dst, Conflict::Skip);
        assert_eq!(ctl.error_count(), 0);
        assert!(!src.join("d").exists());
        assert_eq!(fs::read(dst.join("d/sub/b.txt")).unwrap(), b"new-b");
    }

    #[test]
    fn move_replace_merges_folders() {
        let d = tempdir().unwrap();
        let src = d.path().join("src");
        let dst = d.path().join("dst");
        tree(&src);
        fs::create_dir_all(dst.join("d")).unwrap();
        fs::write(dst.join("d/keep.txt"), b"keep").unwrap();
        fs::write(dst.join("d/a.txt"), b"old").unwrap();
        run_sync(OpKind::Move, &[&src.join("d")], &dst, Conflict::Replace);
        assert_eq!(fs::read(dst.join("d/a.txt")).unwrap(), b"new-a");
        assert_eq!(fs::read(dst.join("d/keep.txt")).unwrap(), b"keep");
        assert!(!src.join("d").exists());
    }

    #[test]
    fn move_skip_leaves_source_untouched() {
        let d = tempdir().unwrap();
        let src = d.path().join("src");
        let dst = d.path().join("dst");
        fs::create_dir_all(&src).unwrap();
        fs::create_dir_all(&dst).unwrap();
        fs::write(src.join("f"), b"s").unwrap();
        fs::write(dst.join("f"), b"d").unwrap();
        run_sync(OpKind::Move, &[&src.join("f")], &dst, Conflict::Skip);
        assert_eq!(fs::read(src.join("f")).unwrap(), b"s");
        assert_eq!(fs::read(dst.join("f")).unwrap(), b"d");
    }

    #[test]
    fn move_onto_itself_is_a_noop() {
        let d = tempdir().unwrap();
        fs::write(d.path().join("f"), b"x").unwrap();
        let c = run_sync(OpKind::Move, &[&d.path().join("f")], d.path(), Conflict::Replace);
        assert_eq!(fs::read(d.path().join("f")).unwrap(), b"x");
        assert_eq!(c.error_count(), 0);
    }

    #[test]
    fn move_by_copy_fallback_keeps_source_until_complete() {
        let d = tempdir().unwrap();
        let src = d.path().join("src");
        tree(&src);
        let md = fs::symlink_metadata(src.join("d")).unwrap();
        let ctl = OpCtl::new();
        move_by_copy(&src.join("d"), &d.path().join("out"), &md, &ctl).unwrap();
        assert!(!src.join("d").exists());
        assert_eq!(fs::read(d.path().join("out/sub/b.txt")).unwrap(), b"new-b");
    }

    #[test]
    fn delete_removes_trees() {
        let d = tempdir().unwrap();
        tree(d.path());
        let ctl = run_sync(OpKind::Delete, &[&d.path().join("d")], Path::new(""), Conflict::Skip);
        assert_eq!(ctl.error_count(), 0);
        assert!(!d.path().join("d").exists());
    }

    #[cfg(unix)]
    #[test]
    fn deleting_a_symlink_keeps_its_target() {
        let d = tempdir().unwrap();
        fs::create_dir(d.path().join("real")).unwrap();
        fs::write(d.path().join("real/f"), b"x").unwrap();
        std::os::unix::fs::symlink(d.path().join("real"), d.path().join("link")).unwrap();
        run_sync(OpKind::Delete, &[&d.path().join("link")], Path::new(""), Conflict::Skip);
        assert!(!d.path().join("link").exists());
        assert!(d.path().join("real/f").exists());
    }

    #[cfg(unix)]
    #[test]
    fn copying_skips_symlinks_with_a_warning() {
        let d = tempdir().unwrap();
        let src = d.path().join("src");
        let dst = d.path().join("dst");
        fs::create_dir_all(&src).unwrap();
        fs::create_dir_all(&dst).unwrap();
        fs::write(src.join("f"), b"x").unwrap();
        std::os::unix::fs::symlink(src.join("f"), src.join("l")).unwrap();
        let ctl = run_sync(OpKind::Copy, &[&src], &dst, Conflict::Skip);
        assert!(dst.join("src/f").exists());
        assert!(!dst.join("src/l").exists());
        assert!(ctl.encode_poll().contains("W\tSkipped symbolic link"));
    }

    #[test]
    fn refuses_to_delete_root() {
        let ctl = run_sync(OpKind::Delete, &[Path::new("/")], Path::new(""), Conflict::Skip);
        assert_eq!(ctl.error_count(), 1);
    }

    #[test]
    fn cancelled_job_does_nothing() {
        let d = tempdir().unwrap();
        tree(d.path());
        fs::create_dir(d.path().join("out")).unwrap();
        let ctl = Arc::new(OpCtl::new());
        ctl.cancel();
        run(
            OpKind::Copy,
            vec![d.path().join("d")],
            d.path().join("out"),
            Conflict::Skip,
            ctl.clone(),
        );
        assert!(ctl.is_finished());
        assert!(!d.path().join("out/d").exists());
    }

    #[test]
    fn scan_counts_files_dirs_and_bytes() {
        let d = tempdir().unwrap();
        tree(d.path());
        let ctl = run_sync(OpKind::Scan, &[&d.path().join("d")], Path::new(""), Conflict::Skip);
        assert_eq!((ctl.files(), ctl.dirs(), ctl.bytes_done()), (2, 2, 10));
    }

    #[test]
    fn bad_destination_is_reported() {
        let d = tempdir().unwrap();
        fs::write(d.path().join("f"), b"x").unwrap();
        let ctl = run_sync(OpKind::Copy, &[&d.path().join("f")], &d.path().join("nope"), Conflict::Skip);
        assert_eq!(ctl.error_count(), 1);
    }

    #[test]
    fn unique_names() {
        let d = tempdir().unwrap();
        fs::write(d.path().join("a.tar.gz"), b"").unwrap();
        fs::create_dir(d.path().join("My.folder")).unwrap();
        assert_eq!(unique_path(d.path(), OsStr::new("a.tar.gz"), false), d.path().join("a.tar (1).gz"));
        assert_eq!(unique_path(d.path(), OsStr::new("My.folder"), true), d.path().join("My.folder (1)"));
    }
}
