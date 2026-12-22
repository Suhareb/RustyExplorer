//! Directory listing and safe file copy.

use std::fs::{self, File};
use std::io::{self, BufWriter, Read, Write};
use std::path::Path;
use std::time::UNIX_EPOCH;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Kind {
    Dir,
    File,
    Symlink,
}

impl Kind {
    pub fn code(self) -> char {
        match self {
            Kind::Dir => 'd',
            Kind::File => 'f',
            Kind::Symlink => 'l',
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Entry {
    pub name: String,
    pub kind: Kind,
    pub size: u64,
    pub modified_ms: i64,
}

/// Builds an [`Entry`] from a directory item without following symlinks.
pub fn entry_from(item: &fs::DirEntry) -> Option<Entry> {
    let md = item.metadata().ok()?;
    let ft = md.file_type();
    let kind = if ft.is_symlink() {
        Kind::Symlink
    } else if ft.is_dir() {
        Kind::Dir
    } else {
        Kind::File
    };
    let modified_ms = md
        .modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0);
    Some(Entry {
        name: item.file_name().to_string_lossy().into_owned(),
        kind,
        size: if kind == Kind::File { md.len() } else { 0 },
        modified_ms,
    })
}

/// Lists a directory. Symlinks are reported as symlinks and never followed.
/// Directories sort first, then names case-insensitively.
pub fn list_dir(path: &Path) -> io::Result<Vec<Entry>> {
    let mut out = Vec::new();
    for item in fs::read_dir(path)? {
        let item = item?;
        if let Some(e) = entry_from(&item) {
            out.push(e);
        }
    }
    out.sort_by(|a, b| {
        let ad = a.kind == Kind::Dir;
        let bd = b.kind == Kind::Dir;
        bd.cmp(&ad)
            .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
            .then_with(|| a.name.cmp(&b.name))
    });
    Ok(out)
}

pub fn escape(s: &str) -> String {
    let mut o = String::with_capacity(s.len());
    for c in s.chars() {
        match c {
            '\\' => o.push_str("\\\\"),
            '\t' => o.push_str("\\t"),
            '\n' => o.push_str("\\n"),
            '\r' => o.push_str("\\r"),
            c => o.push(c),
        }
    }
    o
}

/// Reverses [`escape`].
pub fn unescape(s: &str) -> String {
    let mut o = String::with_capacity(s.len());
    let mut it = s.chars();
    while let Some(c) = it.next() {
        if c == '\\' {
            match it.next() {
                Some('t') => o.push('\t'),
                Some('n') => o.push('\n'),
                Some('r') => o.push('\r'),
                Some('\\') => o.push('\\'),
                Some(other) => {
                    o.push('\\');
                    o.push(other);
                }
                None => o.push('\\'),
            }
        } else {
            o.push(c);
        }
    }
    o
}

/// Wire format: one entry per line, `name \t kind \t size \t modifiedMs`.
/// Backslash, tab, newline and CR inside names are backslash-escaped.
pub fn encode(entries: &[Entry]) -> String {
    let mut s = String::new();
    for e in entries {
        s.push_str(&escape(&e.name));
        s.push('\t');
        s.push(e.kind.code());
        s.push('\t');
        s.push_str(&e.size.to_string());
        s.push('\t');
        s.push_str(&e.modified_ms.to_string());
        s.push('\n');
    }
    s
}

/// Copies a file without ever leaving a partial destination.
/// Data goes to a hidden temp file next to the destination, is fsynced,
/// then renamed into place. Refuses to overwrite unless `overwrite` is true.
/// Returns the number of bytes copied.
pub fn copy_file_atomic(src: &Path, dst: &Path, overwrite: bool) -> io::Result<u64> {
    copy_file_with(src, dst, overwrite, &mut |_| true)
}

/// Same as [`copy_file_atomic`], reporting each chunk's size to `progress`.
/// If `progress` returns `false` the copy is aborted, the temp file removed
/// and an `Interrupted` error ("cancelled") returned.
pub fn copy_file_with(
    src: &Path,
    dst: &Path,
    overwrite: bool,
    progress: &mut dyn FnMut(u64) -> bool,
) -> io::Result<u64> {
    let src_md = fs::metadata(src)?;
    if !src_md.is_file() {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "source is not a regular file"));
    }
    if dst.exists() {
        if !overwrite {
            return Err(io::Error::new(io::ErrorKind::AlreadyExists, "destination already exists"));
        }
        if fs::canonicalize(src)? == fs::canonicalize(dst)? {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "source and destination are the same file"));
        }
        if fs::metadata(dst)?.is_dir() {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "destination is a directory"));
        }
    }
    let parent = dst
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."));
    let file_name = dst
        .file_name()
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "destination has no file name"))?;
    let tmp = parent.join(format!(".{}.rusty-part", file_name.to_string_lossy()));

    let result = (|| -> io::Result<u64> {
        let mut reader = File::open(src)?;
        let mut writer = BufWriter::with_capacity(256 * 1024, File::create(&tmp)?);
        let mut buf = vec![0u8; 256 * 1024];
        let mut total = 0u64;
        loop {
            let n = match reader.read(&mut buf) {
                Ok(0) => break,
                Ok(n) => n,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(e),
            };
            writer.write_all(&buf[..n])?;
            total += n as u64;
            if !progress(n as u64) {
                return Err(io::Error::new(io::ErrorKind::Interrupted, "cancelled"));
            }
        }
        writer.flush()?;
        writer.get_ref().sync_all()?;
        if let Ok(m) = src_md.modified() {
            let _ = writer.get_ref().set_modified(m);
        }
        drop(writer);
        fs::rename(&tmp, dst)?;
        Ok(total)
    })();
    if result.is_err() {
        let _ = fs::remove_file(&tmp);
    }
    result
}

/// Rejects names that are empty, `.`/`..`, contain `/` or NUL, or exceed 255 bytes.
pub fn validate_name(name: &str) -> io::Result<()> {
    let bad = name.is_empty()
        || name == "."
        || name == ".."
        || name.contains('/')
        || name.contains('\0')
        || name.len() > 255;
    if bad {
        Err(io::Error::new(io::ErrorKind::InvalidInput, "invalid file name"))
    } else {
        Ok(())
    }
}

/// Renames within the same folder. Never replaces an existing different item.
/// Returns the new full path.
pub fn rename_path(path: &Path, new_name: &str) -> io::Result<String> {
    validate_name(new_name)?;
    let parent = path
        .parent()
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "path has no parent"))?;
    let target = parent.join(new_name);
    if fs::symlink_metadata(&target).is_ok() {
        let same = match (fs::canonicalize(path), fs::canonicalize(&target)) {
            (Ok(a), Ok(b)) => a == b,
            _ => false,
        };
        if !same {
            return Err(io::Error::new(io::ErrorKind::AlreadyExists, "an item with that name already exists"));
        }
    }
    fs::rename(path, &target)?;
    Ok(target.to_string_lossy().into_owned())
}

/// Creates one new folder inside `parent`. Fails if the name is taken.
pub fn create_folder(parent: &Path, name: &str) -> io::Result<String> {
    validate_name(name)?;
    let target = parent.join(name);
    fs::create_dir(&target)?;
    Ok(target.to_string_lossy().into_owned())
}

/// Reads up to `buf.len()` bytes, retrying on interruption. Helper for tests.
#[allow(dead_code)]
fn read_full<R: Read>(r: &mut R, buf: &mut [u8]) -> io::Result<usize> {
    let mut n = 0;
    while n < buf.len() {
        match r.read(&mut buf[n..]) {
            Ok(0) => break,
            Ok(k) => n += k,
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e),
        }
    }
    Ok(n)
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    #[test]
    fn lists_folders_first_then_sorted() {
        let d = tempdir().unwrap();
        fs::write(d.path().join("b.txt"), b"hello").unwrap();
        fs::write(d.path().join("A.txt"), b"x").unwrap();
        fs::create_dir(d.path().join("zdir")).unwrap();
        let v = list_dir(d.path()).unwrap();
        let names: Vec<_> = v.iter().map(|e| e.name.as_str()).collect();
        assert_eq!(names, ["zdir", "A.txt", "b.txt"]);
        assert_eq!(v[0].kind, Kind::Dir);
        assert_eq!(v[2].size, 5);
    }

    #[test]
    fn invalid_path_is_an_error() {
        assert!(list_dir(Path::new("/definitely/not/here")).is_err());
    }

    #[test]
    fn encode_escapes_special_characters() {
        let e = vec![Entry { name: "a\tb\\c\nd".into(), kind: Kind::File, size: 3, modified_ms: 7 }];
        assert_eq!(encode(&e), "a\\tb\\\\c\\nd\tf\t3\t7\n");
    }

    #[cfg(unix)]
    #[test]
    fn symlinks_are_not_followed() {
        let d = tempdir().unwrap();
        fs::create_dir(d.path().join("real")).unwrap();
        std::os::unix::fs::symlink(d.path().join("real"), d.path().join("link")).unwrap();
        let v = list_dir(d.path()).unwrap();
        let link = v.iter().find(|e| e.name == "link").unwrap();
        assert_eq!(link.kind, Kind::Symlink);
    }

    #[test]
    fn copy_works_and_leaves_no_temp_file() {
        let d = tempdir().unwrap();
        let src = d.path().join("s.bin");
        let dst = d.path().join("d.bin");
        let data = vec![7u8; 1_000_000];
        fs::write(&src, &data).unwrap();
        assert_eq!(copy_file_atomic(&src, &dst, false).unwrap(), 1_000_000);
        assert_eq!(fs::read(&dst).unwrap(), data);
        assert!(!d.path().join(".d.bin.rusty-part").exists());
    }

    #[test]
    fn copy_refuses_to_overwrite_by_default() {
        let d = tempdir().unwrap();
        let src = d.path().join("s");
        let dst = d.path().join("d");
        fs::write(&src, b"new").unwrap();
        fs::write(&dst, b"old").unwrap();
        let e = copy_file_atomic(&src, &dst, false).unwrap_err();
        assert_eq!(e.kind(), io::ErrorKind::AlreadyExists);
        assert_eq!(fs::read(&dst).unwrap(), b"old");
        copy_file_atomic(&src, &dst, true).unwrap();
        assert_eq!(fs::read(&dst).unwrap(), b"new");
    }

    #[test]
    fn copy_onto_itself_is_rejected() {
        let d = tempdir().unwrap();
        let f = d.path().join("f");
        fs::write(&f, b"keep").unwrap();
        assert!(copy_file_atomic(&f, &f, true).is_err());
        assert_eq!(fs::read(&f).unwrap(), b"keep");
    }

    #[test]
    fn failed_copy_cleans_up() {
        let d = tempdir().unwrap();
        let dst = d.path().join("no_such_dir").join("d");
        let src = d.path().join("s");
        fs::write(&src, b"x").unwrap();
        assert!(copy_file_atomic(&src, &dst, false).is_err());
        assert!(!d.path().join(".d.rusty-part").exists());
    }

    #[test]
    fn copy_rejects_directory_source() {
        let d = tempdir().unwrap();
        assert!(copy_file_atomic(d.path(), &d.path().join("x"), false).is_err());
    }

    #[test]
    fn rename_validates_and_never_clobbers() {
        let d = tempdir().unwrap();
        fs::write(d.path().join("a"), b"1").unwrap();
        fs::write(d.path().join("b"), b"2").unwrap();
        assert!(rename_path(&d.path().join("a"), "b").is_err());
        assert!(rename_path(&d.path().join("a"), "x/y").is_err());
        assert!(rename_path(&d.path().join("a"), "..").is_err());
        assert!(rename_path(&d.path().join("a"), "").is_err());
        let n = rename_path(&d.path().join("a"), "c").unwrap();
        assert!(n.ends_with("/c"));
        assert_eq!(fs::read(d.path().join("b")).unwrap(), b"2");
    }

    #[test]
    fn create_folder_fails_when_taken() {
        let d = tempdir().unwrap();
        create_folder(d.path(), "new").unwrap();
        assert!(create_folder(d.path(), "new").is_err());
        assert!(create_folder(d.path(), "a/b").is_err());
    }

    #[test]
    fn cancelled_copy_leaves_nothing() {
        let d = tempdir().unwrap();
        let src = d.path().join("s");
        fs::write(&src, vec![1u8; 2_000_000]).unwrap();
        let dst = d.path().join("d");
        let e = copy_file_with(&src, &dst, false, &mut |_| false).unwrap_err();
        assert_eq!(e.kind(), io::ErrorKind::Interrupted);
        assert!(!dst.exists());
        assert!(!d.path().join(".d.rusty-part").exists());
    }

    #[test]
    fn escape_roundtrip() {
        let s = "a\tb\\c\nd\te";
        assert_eq!(unescape(&escape(s)), s);
    }

    #[test]
    fn read_full_reads_everything() {
        let mut r: &[u8] = b"abcdef";
        let mut b = [0u8; 4];
        assert_eq!(read_full(&mut r, &mut b).unwrap(), 4);
    }
}
