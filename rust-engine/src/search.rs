//! Incremental recursive search. A background thread fills a result list that
//! Kotlin drains by polling, so the UI sees results as they are found.

use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering::Relaxed};
use std::sync::{Arc, Mutex};

use crate::fs::{entry_from, escape, Kind};

pub struct Hit {
    pub path: String,
    pub kind: Kind,
    pub size: u64,
    pub modified_ms: i64,
}

#[derive(Default)]
pub struct SearchCtl {
    cancel: AtomicBool,
    done: AtomicBool,
    scanned: AtomicU64,
    results: Mutex<Vec<Hit>>,
}

impl SearchCtl {
    pub fn new() -> Self {
        Self::default()
    }
    pub fn cancel(&self) {
        self.cancel.store(true, Relaxed);
    }
    pub fn is_done(&self) -> bool {
        self.done.load(Relaxed)
    }

    /// Drains new hits. Format: `H\tdone\tscanned`, then `path\tkind\tsize\tmodifiedMs` lines.
    pub fn poll(&self) -> String {
        // Read `done` first: if it is true, every hit was already pushed before it was set.
        let done = self.done.load(Relaxed);
        let hits = self.results.lock().map(|mut v| std::mem::take(&mut *v)).unwrap_or_default();
        let mut s = format!("H\t{}\t{}\n", done as u8, self.scanned.load(Relaxed));
        for h in hits {
            s.push_str(&escape(&h.path));
            s.push('\t');
            s.push(h.kind.code());
            s.push('\t');
            s.push_str(&h.size.to_string());
            s.push('\t');
            s.push_str(&h.modified_ms.to_string());
            s.push('\n');
        }
        s
    }
}

fn ext_of(name: &str) -> Option<&str> {
    name.rsplit_once('.').map(|(_, e)| e)
}

/// Walks `root`, matching names containing `query` (case-insensitive) and, when
/// `exts` is non-empty, files with one of those extensions. An empty query with no
/// extensions matches nothing. Symlinked folders are not followed; unreadable
/// folders are skipped.
pub fn run(root: PathBuf, query: String, exts: Vec<String>, hidden: bool, ctl: Arc<SearchCtl>) {
    let query = query.to_lowercase();
    let exts: Vec<String> = exts.into_iter().map(|e| e.to_lowercase()).collect();
    if !(query.is_empty() && exts.is_empty()) {
        let mut stack = vec![root];
        let mut batch: Vec<Hit> = Vec::new();
        let flush = |batch: &mut Vec<Hit>| {
            if !batch.is_empty() {
                if let Ok(mut r) = ctl.results.lock() {
                    r.append(batch);
                }
            }
        };
        'walk: while let Some(dir) = stack.pop() {
            let Ok(rd) = fs::read_dir(&dir) else { continue };
            for item in rd.flatten() {
                if ctl.cancel.load(Relaxed) {
                    break 'walk;
                }
                let Some(e) = entry_from(&item) else { continue };
                ctl.scanned.fetch_add(1, Relaxed);
                let lower = e.name.to_lowercase();
                if !hidden && lower.starts_with('.') {
                    continue;
                }
                if e.kind == Kind::Dir {
                    stack.push(item.path());
                }
                let name_ok = query.is_empty() || lower.contains(&query);
                let ext_ok = exts.is_empty()
                    || (e.kind == Kind::File
                        && ext_of(&lower).map_or(false, |x| exts.iter().any(|w| w == x)));
                if name_ok && ext_ok {
                    batch.push(Hit {
                        path: item.path().to_string_lossy().into_owned(),
                        kind: e.kind,
                        size: e.size,
                        modified_ms: e.modified_ms,
                    });
                    if batch.len() >= 64 {
                        flush(&mut batch);
                    }
                }
            }
            flush(&mut batch);
        }
        flush(&mut batch);
    }
    ctl.done.store(true, Relaxed);
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    fn search(root: &std::path::Path, q: &str, exts: &[&str], hidden: bool) -> Vec<String> {
        let ctl = Arc::new(SearchCtl::new());
        run(root.to_path_buf(), q.into(), exts.iter().map(|s| s.to_string()).collect(), hidden, ctl.clone());
        assert!(ctl.is_done());
        let out = ctl.poll();
        let mut lines = out.lines();
        assert!(lines.next().unwrap().starts_with("H\t1\t"));
        let mut names: Vec<String> = lines
            .map(|l| {
                let p = l.split('\t').next().unwrap();
                p.rsplit('/').next().unwrap().to_string()
            })
            .collect();
        names.sort();
        names
    }

    fn fixture() -> tempfile::TempDir {
        let d = tempdir().unwrap();
        fs::create_dir_all(d.path().join("a/b")).unwrap();
        fs::create_dir_all(d.path().join(".hid")).unwrap();
        fs::write(d.path().join("Report.PDF"), b"x").unwrap();
        fs::write(d.path().join("a/b/notes.txt"), b"x").unwrap();
        fs::write(d.path().join("a/report2.txt"), b"x").unwrap();
        fs::write(d.path().join(".hid/secret.txt"), b"x").unwrap();
        d
    }

    #[test]
    fn finds_by_name_case_insensitively_recursively() {
        let d = fixture();
        assert_eq!(search(d.path(), "REPORT", &[], false), ["Report.PDF", "report2.txt"]);
    }

    #[test]
    fn filters_by_extension() {
        let d = fixture();
        assert_eq!(search(d.path(), "", &["txt"], false), ["notes.txt", "report2.txt"]);
        assert_eq!(search(d.path(), "", &["pdf"], false), ["Report.PDF"]);
    }

    #[test]
    fn hidden_items_are_opt_in() {
        let d = fixture();
        assert!(search(d.path(), "secret", &[], false).is_empty());
        assert_eq!(search(d.path(), "secret", &[], true), ["secret.txt"]);
    }

    #[test]
    fn empty_query_and_no_filter_matches_nothing() {
        let d = fixture();
        assert!(search(d.path(), "", &[], true).is_empty());
    }

    #[test]
    fn cancel_stops_the_walk() {
        let d = fixture();
        let ctl = Arc::new(SearchCtl::new());
        ctl.cancel();
        run(d.path().to_path_buf(), "a".into(), vec![], false, ctl.clone());
        assert!(ctl.is_done());
        assert_eq!(ctl.poll().lines().count(), 1);
    }
}
