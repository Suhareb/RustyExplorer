//! Archive browsing, safe extraction and ZIP creation.
//!
//! Supported: ZIP (read/write), TAR, TAR.GZ/TGZ, GZ (single file), 7z (read).
//! RAR is not supported: its decoder is a non-free C library.
//!
//! Extraction rules: entry paths are validated (no absolute paths, no `..`, no NUL),
//! files are written to a temp file then renamed, symlinks/hardlinks/devices inside archives
//! are skipped with a warning, and existing files follow the chosen conflict policy.

use std::fs::{self, File};
use std::io::{self, BufReader, BufWriter, Read, Write};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::Ordering::Relaxed;

use flate2::read::GzDecoder;

use crate::ops::{exists_nofollow, invalid, unique_path, Conflict, OpCtl};

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Format {
    Zip,
    Tar,
    TarGz,
    Gz,
    SevenZ,
}

pub fn detect(path: &Path) -> Option<Format> {
    let n = path.file_name()?.to_string_lossy().to_lowercase();
    if n.ends_with(".tar.gz") || n.ends_with(".tgz") {
        Some(Format::TarGz)
    } else if n.ends_with(".tar") {
        Some(Format::Tar)
    } else if n.ends_with(".gz") {
        Some(Format::Gz)
    } else if n.ends_with(".7z") {
        Some(Format::SevenZ)
    } else if n.ends_with(".zip") || n.ends_with(".jar") || n.ends_with(".apk") || n.ends_with(".cbz") {
        Some(Format::Zip)
    } else {
        None
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ArchiveEntry {
    pub path: String,
    pub is_dir: bool,
    pub size: u64,
    pub compressed: u64,
    pub modified_ms: i64,
}

/// Wire format: `path \t kind \t size \t compressed \t modifiedMs` per line (path escaped).
pub fn encode(entries: &[ArchiveEntry]) -> String {
    let mut s = String::new();
    for e in entries {
        s.push_str(&crate::fs::escape(&e.path));
        s.push('\t');
        s.push(if e.is_dir { 'd' } else { 'f' });
        s.push_str(&format!("\t{}\t{}\t{}\n", e.size, e.compressed, e.modified_ms));
    }
    s
}

/// True if `entry` is one of `only` or lies inside a selected folder; empty `only` selects all.
pub fn selected(entry: &str, only: &[String]) -> bool {
    if only.is_empty() {
        return true;
    }
    let e = entry.trim_end_matches('/');
    only.iter().any(|o| {
        let o = o.trim_end_matches('/');
        e == o || (e.len() > o.len() && e.starts_with(o) && e.as_bytes()[o.len()] == b'/')
    })
}

/// Joins an archive entry name onto `dest`, rejecting anything that could escape it.
pub fn safe_join(dest: &Path, name: &str) -> Option<PathBuf> {
    if name.contains('\0') {
        return None;
    }
    let name = name.replace('\\', "/");
    let mut out = dest.to_path_buf();
    let mut any = false;
    for c in Path::new(&name).components() {
        match c {
            Component::Normal(p) => {
                out.push(p);
                any = true;
            }
            Component::CurDir => {}
            _ => return None,
        }
    }
    any.then_some(out)
}

fn zip_err(e: zip::result::ZipError) -> io::Error {
    match e {
        zip::result::ZipError::Io(e) => e,
        other => io::Error::new(io::ErrorKind::InvalidData, other.to_string()),
    }
}

fn sz_err(e: sevenz_rust::Error) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, e.to_string())
}

fn mtime_ms(t: Option<std::time::SystemTime>) -> i64 {
    t.and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

pub fn list(path: &Path) -> io::Result<Vec<ArchiveEntry>> {
    let fmt = detect(path).ok_or_else(|| invalid("unsupported archive type"))?;
    let mut out = Vec::new();
    match fmt {
        Format::Zip => {
            let mut z = zip::ZipArchive::new(BufReader::new(File::open(path)?)).map_err(zip_err)?;
            for i in 0..z.len() {
                let f = z.by_index_raw(i).map_err(zip_err)?;
                #[allow(deprecated)]
                let modified_ms = f
                    .last_modified()
                    .and_then(|d| d.to_time().ok())
                    .map(|t| t.unix_timestamp() * 1000)
                    .unwrap_or(0);
                out.push(ArchiveEntry {
                    path: f.name().trim_end_matches('/').to_string(),
                    is_dir: f.is_dir(),
                    size: f.size(),
                    compressed: f.compressed_size(),
                    modified_ms,
                });
            }
        }
        Format::Tar | Format::TarGz => {
            let reader: Box<dyn Read> = if fmt == Format::TarGz {
                Box::new(GzDecoder::new(BufReader::new(File::open(path)?)))
            } else {
                Box::new(BufReader::new(File::open(path)?))
            };
            let mut ar = tar::Archive::new(reader);
            for e in ar.entries()? {
                let e = e?;
                let p = e.path()?.to_string_lossy().trim_end_matches('/').to_string();
                if p.is_empty() || p == "." {
                    continue;
                }
                out.push(ArchiveEntry {
                    path: p,
                    is_dir: e.header().entry_type().is_dir(),
                    size: e.header().size().unwrap_or(0),
                    compressed: 0,
                    modified_ms: e.header().mtime().map(|s| s as i64 * 1000).unwrap_or(0),
                });
            }
        }
        Format::Gz => {
            let stem = path.file_stem().map(|s| s.to_string_lossy().into_owned()).unwrap_or_default();
            let md = fs::metadata(path)?;
            out.push(ArchiveEntry {
                path: stem,
                is_dir: false,
                size: 0,
                compressed: md.len(),
                modified_ms: mtime_ms(md.modified().ok()),
            });
        }
        Format::SevenZ => {
            let r = sevenz_rust::SevenZReader::open(path, sevenz_rust::Password::empty()).map_err(sz_err)?;
            for f in &r.archive().files {
                out.push(ArchiveEntry {
                    path: f.name().trim_end_matches('/').to_string(),
                    is_dir: f.is_directory(),
                    size: f.size(),
                    compressed: 0,
                    modified_ms: 0,
                });
            }
        }
    }
    Ok(out)
}

fn ensure_inside(dest: &Path, target: &Path) -> io::Result<()> {
    let root = fs::canonicalize(dest)?;
    let parent = target.parent().ok_or_else(|| invalid("bad target"))?;
    if !fs::canonicalize(parent)?.starts_with(&root) {
        return Err(invalid("path escapes the destination folder"));
    }
    Ok(())
}

fn write_entry(
    reader: &mut dyn Read,
    dest: &Path,
    mut target: PathBuf,
    conflict: Conflict,
    ctl: &OpCtl,
) -> io::Result<()> {
    let parent = target.parent().ok_or_else(|| invalid("bad target"))?.to_path_buf();
    fs::create_dir_all(&parent)?;
    ensure_inside(dest, &target)?;
    if let Ok(md) = fs::symlink_metadata(&target) {
        match conflict {
            Conflict::Skip => {
                ctl.skipped.fetch_add(1, Relaxed);
                io::copy(reader, &mut io::sink())?;
                return Ok(());
            }
            Conflict::KeepBoth => {
                let name = target.file_name().map(|n| n.to_os_string()).unwrap_or_default();
                target = unique_path(&parent, &name, false);
            }
            Conflict::Replace => {
                if md.is_dir() {
                    return Err(invalid("a folder with this name already exists"));
                }
            }
        }
    }
    let name = target.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
    let tmp = parent.join(format!(".{name}.rusty-part"));
    ctl.set_current(&target);
    let r = (|| -> io::Result<()> {
        let mut w = BufWriter::with_capacity(64 * 1024, File::create(&tmp)?);
        let mut buf = vec![0u8; 64 * 1024];
        loop {
            ctl.check()?;
            let n = match reader.read(&mut buf) {
                Ok(0) => break,
                Ok(n) => n,
                Err(e) if e.kind() == io::ErrorKind::Interrupted && !ctl.is_cancelled() => continue,
                Err(e) => return Err(e),
            };
            w.write_all(&buf[..n])?;
            ctl.bytes_done.fetch_add(n as u64, Relaxed);
        }
        w.flush()?;
        drop(w);
        fs::rename(&tmp, &target)
    })();
    if r.is_err() {
        let _ = fs::remove_file(&tmp);
    } else {
        ctl.files.fetch_add(1, Relaxed);
    }
    r
}

fn make_dir(dest: &Path, name: &str, ctl: &OpCtl) {
    if name.trim_matches('/').is_empty() || name == "." {
        return; // the archive's root entry
    }
    match safe_join(dest, name) {
        Some(p) => {
            if fs::create_dir_all(&p).is_ok() && ensure_inside(dest, &p.join("x")).is_ok() {
                ctl.dirs.fetch_add(1, Relaxed);
            }
        }
        None => ctl.err(format!("Blocked unsafe path: {name}")),
    }
}

/// Extracts `only` (or everything) from `archive` into `dest` (created if needed).
pub fn extract(archive: &Path, dest: &Path, only: &[String], conflict: Conflict, ctl: &OpCtl) -> io::Result<()> {
    let fmt = detect(archive).ok_or_else(|| invalid("unsupported archive type"))?;
    fs::create_dir_all(dest)?;
    match fmt {
        Format::Zip => {
            let mut z = zip::ZipArchive::new(BufReader::new(File::open(archive)?)).map_err(zip_err)?;
            for i in 0..z.len() {
                ctl.check()?;
                let mut f = match z.by_index(i) {
                    Ok(f) => f,
                    Err(e) => {
                        ctl.err(format!("entry {i}: {}", zip_err(e)));
                        continue;
                    }
                };
                let name = f.name().to_string();
                if !selected(&name, only) {
                    continue;
                }
                if let Some(mode) = f.unix_mode() {
                    if mode & 0o170000 == 0o120000 {
                        ctl.warn(format!("Skipped symbolic link: {name}"));
                        continue;
                    }
                }
                if f.is_dir() {
                    make_dir(dest, &name, ctl);
                    continue;
                }
                let Some(target) = safe_join(dest, &name) else {
                    ctl.err(format!("Blocked unsafe path: {name}"));
                    continue;
                };
                if let Err(e) = write_entry(&mut f, dest, target, conflict, ctl) {
                    if e.kind() == io::ErrorKind::Interrupted && ctl.is_cancelled() {
                        return Err(e);
                    }
                    ctl.err(format!("{name}: {e}"));
                }
            }
        }
        Format::Tar | Format::TarGz => {
            let reader: Box<dyn Read> = if fmt == Format::TarGz {
                Box::new(GzDecoder::new(BufReader::new(File::open(archive)?)))
            } else {
                Box::new(BufReader::new(File::open(archive)?))
            };
            let mut ar = tar::Archive::new(reader);
            for e in ar.entries()? {
                ctl.check()?;
                let mut e = e?;
                let name = e.path()?.to_string_lossy().into_owned();
                if !selected(&name, only) {
                    continue;
                }
                let t = e.header().entry_type();
                if t.is_dir() {
                    make_dir(dest, &name, ctl);
                } else if t.is_file() {
                    let Some(target) = safe_join(dest, &name) else {
                        ctl.err(format!("Blocked unsafe path: {name}"));
                        continue;
                    };
                    if let Err(err) = write_entry(&mut e, dest, target, conflict, ctl) {
                        if err.kind() == io::ErrorKind::Interrupted && ctl.is_cancelled() {
                            return Err(err);
                        }
                        ctl.err(format!("{name}: {err}"));
                    }
                } else if t.is_symlink() || t.is_hard_link() {
                    ctl.warn(format!("Skipped link: {name}"));
                }
            }
        }
        Format::Gz => {
            let stem = archive.file_stem().map(|s| s.to_string_lossy().into_owned()).unwrap_or_default();
            let target = safe_join(dest, &stem).ok_or_else(|| invalid("bad file name"))?;
            let mut d = GzDecoder::new(BufReader::new(File::open(archive)?));
            write_entry(&mut d, dest, target, conflict, ctl)?;
        }
        Format::SevenZ => {
            let mut r = sevenz_rust::SevenZReader::open(archive, sevenz_rust::Password::empty()).map_err(sz_err)?;
            let dest = dest.to_path_buf();
            r.for_each_entries(|entry, reader| {
                if ctl.is_cancelled() {
                    return Ok(false);
                }
                let name = entry.name().to_string();
                if !selected(&name, only) {
                    io::copy(reader, &mut io::sink())?;
                    return Ok(true);
                }
                if entry.is_directory() {
                    make_dir(&dest, &name, ctl);
                    return Ok(true);
                }
                match safe_join(&dest, &name) {
                    Some(target) => {
                        if let Err(e) = write_entry(reader, &dest, target, conflict, ctl) {
                            if !(e.kind() == io::ErrorKind::Interrupted && ctl.is_cancelled()) {
                                ctl.err(format!("{name}: {e}"));
                            }
                        }
                    }
                    None => {
                        ctl.err(format!("Blocked unsafe path: {name}"));
                        io::copy(reader, &mut io::sink())?;
                    }
                }
                Ok(true)
            })
            .map_err(sz_err)?;
            ctl.check()?;
        }
    }
    Ok(())
}

fn add_tree<W: Write + io::Seek>(
    zw: &mut zip::ZipWriter<W>,
    path: &Path,
    name: String,
    opts: zip::write::SimpleFileOptions,
    skip: &[PathBuf],
    ctl: &OpCtl,
) -> io::Result<()> {
    ctl.check()?;
    if skip.iter().any(|s| s == path) {
        return Ok(());
    }
    let md = fs::symlink_metadata(path)?;
    if md.file_type().is_symlink() {
        ctl.warn(format!("Skipped symbolic link: {}", path.display()));
    } else if md.is_dir() {
        zw.add_directory(format!("{name}/"), opts).map_err(zip_err)?;
        ctl.dirs.fetch_add(1, Relaxed);
        let mut children: Vec<_> = fs::read_dir(path)?.flatten().map(|e| e.path()).collect();
        children.sort();
        for c in children {
            let cn = c.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
            if let Err(e) = add_tree(zw, &c, format!("{name}/{cn}"), opts, skip, ctl) {
                if e.kind() == io::ErrorKind::Interrupted && ctl.is_cancelled() {
                    return Err(e);
                }
                ctl.err(format!("{}: {}", c.display(), e));
            }
        }
    } else if md.is_file() {
        ctl.set_current(path);
        zw.start_file(name, opts.large_file(md.len() >= u32::MAX as u64)).map_err(zip_err)?;
        let mut f = File::open(path)?;
        let mut buf = vec![0u8; 64 * 1024];
        loop {
            ctl.check()?;
            let n = f.read(&mut buf)?;
            if n == 0 {
                break;
            }
            zw.write_all(&buf[..n])?;
            ctl.bytes_done.fetch_add(n as u64, Relaxed);
        }
        ctl.files.fetch_add(1, Relaxed);
    }
    Ok(())
}

/// Creates a ZIP at `dest` from `sources`. `level` 0 stores, 1..=9 deflates.
/// Written to a temp file and renamed, so a failed or cancelled run leaves nothing behind.
pub fn create_zip(sources: &[PathBuf], dest: &Path, level: i64, conflict: Conflict, ctl: &OpCtl) -> io::Result<()> {
    let parent = dest
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."))
        .to_path_buf();
    let name = dest.file_name().ok_or_else(|| invalid("bad archive name"))?.to_os_string();
    let mut target = dest.to_path_buf();
    if exists_nofollow(&target) {
        match conflict {
            Conflict::Skip => {
                ctl.skipped.fetch_add(1, Relaxed);
                return Ok(());
            }
            Conflict::KeepBoth => target = unique_path(&parent, &name, false),
            Conflict::Replace => {}
        }
    }
    let tmp = parent.join(format!(".{}.rusty-part", name.to_string_lossy()));
    let skip = vec![tmp.clone(), target.clone(), dest.to_path_buf()];
    let opts = if level <= 0 {
        zip::write::SimpleFileOptions::default().compression_method(zip::CompressionMethod::Stored)
    } else {
        zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Deflated)
            .compression_level(Some(level.clamp(1, 9)))
    };
    let r = (|| -> io::Result<()> {
        let mut zw = zip::ZipWriter::new(BufWriter::new(File::create(&tmp)?));
        for s in sources {
            let top = s.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
            if let Err(e) = add_tree(&mut zw, s, top, opts, &skip, ctl) {
                if e.kind() == io::ErrorKind::Interrupted && ctl.is_cancelled() {
                    return Err(e);
                }
                ctl.err(format!("{}: {}", s.display(), e));
            }
        }
        zw.finish().map_err(zip_err)?.flush()?;
        fs::rename(&tmp, &target)
    })();
    if r.is_err() {
        let _ = fs::remove_file(&tmp);
    }
    r
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ops::{run, run_ext, OpExtra, OpKind};
    use std::sync::Arc;
    use tempfile::tempdir;

    fn fixture(root: &Path) {
        fs::create_dir_all(root.join("pics/sub")).unwrap();
        fs::write(root.join("pics/a.txt"), b"alpha").unwrap();
        fs::write(root.join("pics/sub/b.txt"), b"bravo!").unwrap();
        fs::write(root.join("solo.txt"), b"solo").unwrap();
    }

    fn zip_it(d: &Path, level: i64) -> PathBuf {
        fixture(d);
        let out = d.join("out.zip");
        let ctl = Arc::new(OpCtl::new());
        run_ext(
            OpKind::Zip,
            vec![d.join("pics"), d.join("solo.txt")],
            out.clone(),
            Conflict::Skip,
            OpExtra { level, only: vec![] },
            ctl.clone(),
        );
        assert_eq!(ctl.error_count(), 0, "{}", ctl.encode_poll());
        out
    }

    #[test]
    fn zip_roundtrip_with_listing_and_extraction() {
        for level in [0, 6] {
            let d = tempdir().unwrap();
            let z = zip_it(d.path(), level);
            let names: Vec<String> = list(&z).unwrap().into_iter().map(|e| e.path).collect();
            assert!(names.contains(&"pics/sub/b.txt".to_string()), "{names:?}");
            assert!(names.contains(&"solo.txt".to_string()));
            let out = d.path().join("x");
            let ctl = Arc::new(OpCtl::new());
            run(OpKind::Extract, vec![z], out.clone(), Conflict::Skip, ctl.clone());
            assert_eq!(ctl.error_count(), 0);
            assert_eq!(fs::read(out.join("pics/sub/b.txt")).unwrap(), b"bravo!");
            assert_eq!(fs::read(out.join("solo.txt")).unwrap(), b"solo");
            assert!(!d.path().join(".out.zip.rusty-part").exists());
        }
    }

    #[test]
    fn extracts_only_selected_entries_and_folders() {
        let d = tempdir().unwrap();
        let z = zip_it(d.path(), 6);
        let out = d.path().join("x");
        let ctl = Arc::new(OpCtl::new());
        run_ext(
            OpKind::Extract,
            vec![z],
            out.clone(),
            Conflict::Skip,
            OpExtra { level: 0, only: vec!["pics/sub".into()] },
            ctl,
        );
        assert!(out.join("pics/sub/b.txt").exists());
        assert!(!out.join("pics/a.txt").exists());
        assert!(!out.join("solo.txt").exists());
    }

    #[test]
    fn conflict_policies_apply_when_extracting() {
        let d = tempdir().unwrap();
        let z = zip_it(d.path(), 6);
        let out = d.path().join("x");
        fs::create_dir_all(&out).unwrap();
        fs::write(out.join("solo.txt"), b"mine").unwrap();
        run(OpKind::Extract, vec![z.clone()], out.clone(), Conflict::Skip, Arc::new(OpCtl::new()));
        assert_eq!(fs::read(out.join("solo.txt")).unwrap(), b"mine");
        run(OpKind::Extract, vec![z.clone()], out.clone(), Conflict::KeepBoth, Arc::new(OpCtl::new()));
        assert_eq!(fs::read(out.join("solo (1).txt")).unwrap(), b"solo");
        run(OpKind::Extract, vec![z], out.clone(), Conflict::Replace, Arc::new(OpCtl::new()));
        assert_eq!(fs::read(out.join("solo.txt")).unwrap(), b"solo");
    }

    #[test]
    fn path_traversal_is_blocked() {
        let d = tempdir().unwrap();
        let z = d.path().join("evil.zip");
        {
            let mut w = zip::ZipWriter::new(File::create(&z).unwrap());
            let o = zip::write::SimpleFileOptions::default();
            w.start_file("../escaped.txt", o).unwrap();
            w.write_all(b"x").unwrap();
            w.start_file("/abs.txt", o).unwrap();
            w.write_all(b"x").unwrap();
            w.start_file("ok/fine.txt", o).unwrap();
            w.write_all(b"x").unwrap();
            w.finish().unwrap();
        }
        let out = d.path().join("out");
        let ctl = Arc::new(OpCtl::new());
        run(OpKind::Extract, vec![z], out.clone(), Conflict::Skip, ctl.clone());
        assert!(!d.path().join("escaped.txt").exists());
        assert!(!Path::new("/abs.txt").exists());
        assert!(out.join("ok/fine.txt").exists());
        assert_eq!(ctl.error_count(), 2);
    }

    #[test]
    fn safe_join_rules() {
        let b = Path::new("/base");
        assert_eq!(safe_join(b, "a/b.txt"), Some(PathBuf::from("/base/a/b.txt")));
        assert_eq!(safe_join(b, "./a"), Some(PathBuf::from("/base/a")));
        assert_eq!(safe_join(b, "a\\b"), Some(PathBuf::from("/base/a/b")));
        assert!(safe_join(b, "../x").is_none());
        assert!(safe_join(b, "a/../../x").is_none());
        assert!(safe_join(b, "/etc/passwd").is_none());
        assert!(safe_join(b, "").is_none());
    }

    #[test]
    fn selection_matching() {
        assert!(selected("a/b", &[]));
        assert!(selected("a/b", &["a".into()]));
        assert!(selected("a", &["a/".into()]));
        assert!(!selected("ab", &["a".into()]));
    }

    #[test]
    fn tar_gz_listing_and_extraction() {
        let d = tempdir().unwrap();
        fixture(d.path());
        let tgz = d.path().join("t.tar.gz");
        {
            let enc = flate2::write::GzEncoder::new(File::create(&tgz).unwrap(), flate2::Compression::default());
            let mut b = tar::Builder::new(enc);
            b.append_dir_all("pics", d.path().join("pics")).unwrap();
            b.finish().unwrap();
        }
        let names: Vec<String> = list(&tgz).unwrap().into_iter().map(|e| e.path).collect();
        assert!(names.contains(&"pics/a.txt".to_string()), "{names:?}");
        let out = d.path().join("o");
        let ctl = Arc::new(OpCtl::new());
        run(OpKind::Extract, vec![tgz], out.clone(), Conflict::Skip, ctl.clone());
        assert_eq!(ctl.error_count(), 0);
        assert_eq!(fs::read(out.join("pics/sub/b.txt")).unwrap(), b"bravo!");
    }

    #[test]
    fn sevenz_listing_and_extraction() {
        let d = tempdir().unwrap();
        fixture(d.path());
        let sz = d.path().join("a.7z");
        sevenz_rust::compress_to_path(d.path().join("pics"), &sz).unwrap();
        let names: Vec<String> = list(&sz).unwrap().into_iter().map(|e| e.path).collect();
        assert!(names.iter().any(|n| n.ends_with("b.txt")), "{names:?}");
        let out = d.path().join("o");
        let ctl = Arc::new(OpCtl::new());
        run(OpKind::Extract, vec![sz], out.clone(), Conflict::Skip, ctl.clone());
        assert_eq!(ctl.error_count(), 0, "{}", ctl.encode_poll());
        let found = fs::read_dir(&out).unwrap().count();
        assert!(found > 0);
        let all: Vec<_> = walk(&out);
        assert!(all.iter().any(|p| p.ends_with("b.txt") && fs::read(p).unwrap() == b"bravo!"), "{all:?}");
    }

    fn walk(p: &Path) -> Vec<PathBuf> {
        let mut v = vec![];
        for e in fs::read_dir(p).unwrap().flatten() {
            if e.path().is_dir() {
                v.extend(walk(&e.path()));
            } else {
                v.push(e.path());
            }
        }
        v
    }

    #[test]
    fn gz_single_file() {
        let d = tempdir().unwrap();
        let gz = d.path().join("note.txt.gz");
        {
            let mut e = flate2::write::GzEncoder::new(File::create(&gz).unwrap(), flate2::Compression::default());
            e.write_all(b"zipped text").unwrap();
            e.finish().unwrap();
        }
        assert_eq!(list(&gz).unwrap()[0].path, "note.txt");
        let out = d.path().join("o");
        run(OpKind::Extract, vec![gz], out.clone(), Conflict::Skip, Arc::new(OpCtl::new()));
        assert_eq!(fs::read(out.join("note.txt")).unwrap(), b"zipped text");
    }

    #[test]
    fn unsupported_and_corrupt_archives_fail_cleanly() {
        let d = tempdir().unwrap();
        fs::write(d.path().join("a.rar"), b"x").unwrap();
        assert!(list(&d.path().join("a.rar")).is_err());
        fs::write(d.path().join("bad.zip"), b"not a zip").unwrap();
        assert!(list(&d.path().join("bad.zip")).is_err());
        let ctl = Arc::new(OpCtl::new());
        run(OpKind::Extract, vec![d.path().join("bad.zip")], d.path().join("o"), Conflict::Skip, ctl.clone());
        assert_eq!(ctl.error_count(), 1);
    }

    #[test]
    fn existing_zip_is_not_overwritten_unless_asked() {
        let d = tempdir().unwrap();
        fixture(d.path());
        let out = d.path().join("out.zip");
        fs::write(&out, b"precious").unwrap();
        run_ext(OpKind::Zip, vec![d.path().join("solo.txt")], out.clone(), Conflict::Skip, OpExtra::default(), Arc::new(OpCtl::new()));
        assert_eq!(fs::read(&out).unwrap(), b"precious");
        run_ext(OpKind::Zip, vec![d.path().join("solo.txt")], out.clone(), Conflict::KeepBoth, OpExtra { level: 6, only: vec![] }, Arc::new(OpCtl::new()));
        assert!(d.path().join("out (1).zip").exists());
        assert_eq!(fs::read(&out).unwrap(), b"precious");
    }

    #[test]
    fn zip_does_not_include_itself() {
        let d = tempdir().unwrap();
        fixture(d.path());
        let out = d.path().join("pics/self.zip");
        run_ext(OpKind::Zip, vec![d.path().join("pics")], out.clone(), Conflict::Skip, OpExtra { level: 6, only: vec![] }, Arc::new(OpCtl::new()));
        let names: Vec<String> = list(&out).unwrap().into_iter().map(|e| e.path).collect();
        assert!(!names.iter().any(|n| n.contains("self.zip") || n.contains("rusty-part")), "{names:?}");
    }

    #[test]
    fn cancelled_zip_leaves_nothing() {
        let d = tempdir().unwrap();
        fixture(d.path());
        let ctl = Arc::new(OpCtl::new());
        ctl.cancel();
        let out = d.path().join("c.zip");
        run_ext(OpKind::Zip, vec![d.path().join("pics")], out.clone(), Conflict::Skip, OpExtra::default(), ctl);
        assert!(!out.exists());
        assert!(!d.path().join(".c.zip.rusty-part").exists());
    }
}
