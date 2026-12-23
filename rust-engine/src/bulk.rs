//! Bulk rename with a template: `{n}` counter, `{n:3}` zero-padded counter, `{name}` original
//! name without extension, `{ext}` original extension. If the template has no `{ext}`, a file's
//! original extension is kept. Changes are applied in two phases so swaps work, and rolled back on failure.

use std::collections::HashSet;
use std::fs;
use std::io;
use std::path::{Path, PathBuf};

use crate::fs::validate_name;

fn split_name(name: &str, is_dir: bool) -> (String, String) {
    if is_dir {
        return (name.to_string(), String::new());
    }
    match name.rfind('.') {
        Some(i) if i > 0 => (name[..i].to_string(), name[i + 1..].to_string()),
        _ => (name.to_string(), String::new()),
    }
}

fn render(template: &str, stem: &str, ext: &str, n: u64) -> String {
    let mut out = String::new();
    let mut rest = template;
    while let Some(i) = rest.find('{') {
        out.push_str(&rest[..i]);
        let after = &rest[i + 1..];
        match after.find('}') {
            Some(j) => {
                let tok = &after[..j];
                match tok {
                    "n" => out.push_str(&n.to_string()),
                    "name" => out.push_str(stem),
                    "ext" => out.push_str(ext),
                    t if t.starts_with("n:") => match t[2..].parse::<usize>() {
                        Ok(w) if w <= 12 => out.push_str(&format!("{:0w$}", n, w = w)),
                        _ => {
                            out.push('{');
                            out.push_str(tok);
                            out.push('}');
                        }
                    },
                    _ => {
                        out.push('{');
                        out.push_str(tok);
                        out.push('}');
                    }
                }
                rest = &after[j + 1..];
            }
            None => {
                out.push('{');
                rest = after;
            }
        }
    }
    out.push_str(rest);
    out
}

/// New file names (not paths) in the same order as `paths`.
pub fn preview(paths: &[String], template: &str, start: u64) -> io::Result<Vec<String>> {
    if template.is_empty() {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "the name template is empty"));
    }
    let keep_ext = !template.contains("{ext}");
    let mut out = Vec::with_capacity(paths.len());
    for (i, p) in paths.iter().enumerate() {
        let path = Path::new(p);
        let name = path
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "path has no file name"))?;
        let is_dir = fs::symlink_metadata(path).map(|m| m.is_dir()).unwrap_or(false);
        let (stem, ext) = split_name(&name, is_dir);
        let mut new = render(template, &stem, &ext, start + i as u64);
        if keep_ext && !ext.is_empty() {
            new.push('.');
            new.push_str(&ext);
        }
        out.push(new);
    }
    Ok(out)
}

/// Renames every path; returns the new full paths. Either all succeed or nothing changes.
pub fn apply(paths: &[String], template: &str, start: u64) -> io::Result<Vec<String>> {
    let names = preview(paths, template, start)?;
    let mut finals: Vec<PathBuf> = Vec::new();
    let mut seen = HashSet::new();
    let olds: HashSet<PathBuf> = paths.iter().map(PathBuf::from).collect();
    for (p, new) in paths.iter().zip(&names) {
        validate_name(new)?;
        let parent = Path::new(p)
            .parent()
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "path has no parent"))?;
        let target = parent.join(new);
        if !seen.insert(target.clone()) {
            return Err(io::Error::new(io::ErrorKind::AlreadyExists, format!("two items would be named {new}")));
        }
        if fs::symlink_metadata(&target).is_ok() && !olds.contains(&target) {
            return Err(io::Error::new(io::ErrorKind::AlreadyExists, format!("{new} already exists")));
        }
        finals.push(target);
    }
    let mut temps: Vec<(PathBuf, PathBuf, PathBuf)> = Vec::new(); // (original, temp, final)
    let rollback = |done: &[(PathBuf, PathBuf, PathBuf)]| {
        for (orig, tmp, _) in done.iter().rev() {
            let _ = fs::rename(tmp, orig);
        }
    };
    for (i, (p, target)) in paths.iter().zip(&finals).enumerate() {
        let orig = PathBuf::from(p);
        if &orig == target {
            continue;
        }
        let tmp = orig.with_file_name(format!(".rusty-bulk-{}-{}", std::process::id(), i));
        if let Err(e) = fs::rename(&orig, &tmp) {
            rollback(&temps);
            return Err(e);
        }
        temps.push((orig, tmp, target.clone()));
    }
    let mut placed: Vec<(PathBuf, PathBuf, PathBuf)> = Vec::new();
    for (orig, tmp, target) in &temps {
        if let Err(e) = fs::rename(tmp, target) {
            // undo placed ones back to temp, then everything to the originals
            for (_, t, f) in placed.iter().rev() {
                let _ = fs::rename(f, t);
            }
            rollback(&temps);
            return Err(e);
        }
        placed.push((orig.clone(), tmp.clone(), target.clone()));
    }
    Ok(finals.iter().map(|p| p.to_string_lossy().into_owned()).collect())
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    fn mk(d: &Path, names: &[&str]) -> Vec<String> {
        names
            .iter()
            .map(|n| {
                fs::write(d.join(n), n.as_bytes()).unwrap();
                d.join(n).to_string_lossy().into_owned()
            })
            .collect()
    }

    #[test]
    fn template_tokens() {
        assert_eq!(render("Trip {n:3}", "x", "jpg", 7), "Trip 007");
        assert_eq!(render("{name}-{n}.{ext}", "pic", "png", 2), "pic-2.png");
        assert_eq!(render("{bogus} {n:99} {", "a", "b", 1), "{bogus} {n:99} {");
    }

    #[test]
    fn preview_keeps_extensions_unless_ext_token_used() {
        let d = tempdir().unwrap();
        let p = mk(d.path(), &["a.jpg", "b.png", "noext"]);
        assert_eq!(preview(&p, "Img {n:2}", 1).unwrap(), ["Img 01.jpg", "Img 02.png", "Img 03"]);
        assert_eq!(preview(&p, "{name}.{ext}", 1).unwrap(), ["a.jpg", "b.png", "noext."]);
        assert!(preview(&p, "", 1).is_err());
    }

    #[test]
    fn applies_and_returns_new_paths() {
        let d = tempdir().unwrap();
        let p = mk(d.path(), &["a.txt", "b.txt"]);
        let out = apply(&p, "doc{n}", 1).unwrap();
        assert!(out[0].ends_with("doc1.txt") && out[1].ends_with("doc2.txt"));
        assert_eq!(fs::read(d.path().join("doc1.txt")).unwrap(), b"a.txt");
        assert!(!d.path().join("a.txt").exists());
    }

    #[test]
    fn swaps_work() {
        let d = tempdir().unwrap();
        let p = mk(d.path(), &["1.txt", "2.txt"]);
        apply(&[p[1].clone(), p[0].clone()], "{n}", 1).unwrap();
        assert_eq!(fs::read(d.path().join("1.txt")).unwrap(), b"2.txt");
        assert_eq!(fs::read(d.path().join("2.txt")).unwrap(), b"1.txt");
    }

    #[test]
    fn refuses_collisions_and_changes_nothing() {
        let d = tempdir().unwrap();
        let p = mk(d.path(), &["a.txt", "b.txt", "keep1.txt"]);
        assert!(apply(&p[..2], "same", 1).is_err()); // both would be "same.txt"? no: counter absent
        assert!(d.path().join("a.txt").exists() && d.path().join("b.txt").exists());
        assert!(apply(&p[..2], "keep{n}", 1).is_err()); // keep1.txt exists and is not being renamed
        assert!(d.path().join("a.txt").exists() && d.path().join("b.txt").exists());
    }

    #[test]
    fn rejects_invalid_names() {
        let d = tempdir().unwrap();
        let p = mk(d.path(), &["a.txt"]);
        assert!(apply(&p, "x/y", 1).is_err());
        assert!(d.path().join("a.txt").exists());
    }
}
