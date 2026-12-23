//! Duplicate finder: group by size, then by a 64 KiB prefix hash, then by full SHA-256.
//! It only reports; nothing is ever deleted here.

use std::collections::HashMap;
use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering::Relaxed};
use std::sync::{Arc, Mutex};

use crate::fs::escape;
use crate::hash::{sha256_file, sha256_prefix};

const PREFIX: usize = 64 * 1024;

pub struct Group {
    pub size: u64,
    pub hash: String,
    pub paths: Vec<String>,
}

#[derive(Default)]
pub struct DupeCtl {
    cancel: AtomicBool,
    done: AtomicBool,
    scanned: AtomicU64,
    /// 0 = listing files, 1 = hashing candidates
    phase: AtomicU64,
    groups_found: AtomicU64,
    wasted: AtomicU64,
    groups: Mutex<Vec<Group>>,
}

impl DupeCtl {
    pub fn new() -> Self {
        Self::default()
    }
    pub fn cancel(&self) {
        self.cancel.store(true, Relaxed);
    }
    pub fn is_done(&self) -> bool {
        self.done.load(Relaxed)
    }

    /// `H\tdone\tscanned\tphase\tgroups\twastedBytes`, then `G\tsize\thash\tpath\tpath...` per new group.
    pub fn poll(&self) -> String {
        let done = self.done.load(Relaxed);
        let groups = self.groups.lock().map(|mut g| std::mem::take(&mut *g)).unwrap_or_default();
        let mut s = format!(
            "H\t{}\t{}\t{}\t{}\t{}\n",
            done as u8,
            self.scanned.load(Relaxed),
            self.phase.load(Relaxed),
            self.groups_found.load(Relaxed),
            self.wasted.load(Relaxed)
        );
        for g in groups {
            s.push_str(&format!("G\t{}\t{}", g.size, g.hash));
            for p in g.paths {
                s.push('\t');
                s.push_str(&escape(&p));
            }
            s.push('\n');
        }
        s
    }
}

pub fn run(roots: Vec<PathBuf>, min_size: u64, hidden: bool, ctl: Arc<DupeCtl>) {
    let min = min_size.max(1);
    let mut by_size: HashMap<u64, Vec<PathBuf>> = HashMap::new();
    let mut stack = roots;
    'walk: while let Some(dir) = stack.pop() {
        let Ok(rd) = fs::read_dir(&dir) else { continue };
        for item in rd.flatten() {
            if ctl.cancel.load(Relaxed) {
                break 'walk;
            }
            let Ok(md) = item.metadata() else { continue };
            if !hidden && item.file_name().to_string_lossy().starts_with('.') {
                continue;
            }
            let ft = md.file_type();
            if ft.is_symlink() {
                continue;
            }
            if ft.is_dir() {
                stack.push(item.path());
            } else if ft.is_file() {
                ctl.scanned.fetch_add(1, Relaxed);
                if md.len() >= min {
                    by_size.entry(md.len()).or_default().push(item.path());
                }
            }
        }
    }
    ctl.phase.store(1, Relaxed);
    let mut sizes: Vec<u64> = by_size.iter().filter(|(_, v)| v.len() > 1).map(|(k, _)| *k).collect();
    sizes.sort_unstable_by(|a, b| b.cmp(a)); // largest first: most space at stake
    'sizes: for size in sizes {
        let files = by_size.remove(&size).unwrap_or_default();
        let mut by_prefix: HashMap<String, Vec<PathBuf>> = HashMap::new();
        for f in files {
            if ctl.cancel.load(Relaxed) {
                break 'sizes;
            }
            if let Ok(h) = sha256_prefix(&f, PREFIX) {
                by_prefix.entry(h).or_default().push(f);
            }
        }
        for (prefix_hash, cands) in by_prefix {
            if cands.len() < 2 {
                continue;
            }
            let mut by_full: HashMap<String, Vec<PathBuf>> = HashMap::new();
            if size as usize <= PREFIX {
                by_full.insert(prefix_hash, cands);
            } else {
                for f in cands {
                    if ctl.cancel.load(Relaxed) {
                        break 'sizes;
                    }
                    if let Ok(h) = sha256_file(&f) {
                        by_full.entry(h).or_default().push(f);
                    }
                }
            }
            for (hash, mut paths) in by_full {
                if paths.len() < 2 {
                    continue;
                }
                paths.sort();
                ctl.groups_found.fetch_add(1, Relaxed);
                ctl.wasted.fetch_add(size * (paths.len() as u64 - 1), Relaxed);
                if let Ok(mut g) = ctl.groups.lock() {
                    g.push(Group {
                        size,
                        hash,
                        paths: paths.iter().map(|p| p.to_string_lossy().into_owned()).collect(),
                    });
                }
            }
        }
    }
    ctl.done.store(true, Relaxed);
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    fn scan(roots: Vec<PathBuf>, min: u64, hidden: bool) -> (Vec<Vec<String>>, Arc<DupeCtl>) {
        let ctl = Arc::new(DupeCtl::new());
        run(roots, min, hidden, ctl.clone());
        assert!(ctl.is_done());
        let out = ctl.poll();
        let mut groups: Vec<Vec<String>> = out
            .lines()
            .filter(|l| l.starts_with("G\t"))
            .map(|l| {
                let mut v: Vec<String> = l.split('\t').skip(3).map(|p| p.rsplit('/').next().unwrap().to_string()).collect();
                v.sort();
                v
            })
            .collect();
        groups.sort();
        (groups, ctl)
    }

    #[test]
    fn finds_true_duplicates_only() {
        let d = tempdir().unwrap();
        fs::create_dir(d.path().join("sub")).unwrap();
        fs::write(d.path().join("a.txt"), b"same content").unwrap();
        fs::write(d.path().join("sub/b.txt"), b"same content").unwrap();
        fs::write(d.path().join("c.txt"), b"diff content").unwrap(); // same size, different bytes
        fs::write(d.path().join("d.txt"), b"unique").unwrap();
        let (g, ctl) = scan(vec![d.path().to_path_buf()], 1, false);
        assert_eq!(g, vec![vec!["a.txt".to_string(), "b.txt".to_string()]]);
        assert_eq!(ctl.wasted.load(Relaxed), 12);
    }

    #[test]
    fn large_files_differing_after_the_prefix_are_not_duplicates() {
        let d = tempdir().unwrap();
        let mut a = vec![1u8; 200_000];
        let mut b = a.clone();
        b[150_000] = 9;
        fs::write(d.path().join("a.bin"), &a).unwrap();
        fs::write(d.path().join("b.bin"), &b).unwrap();
        a[10] = 1;
        fs::write(d.path().join("c.bin"), &a).unwrap();
        let (g, _) = scan(vec![d.path().to_path_buf()], 1, false);
        assert_eq!(g, vec![vec!["a.bin".to_string(), "c.bin".to_string()]]);
    }

    #[test]
    fn min_size_and_hidden_rules() {
        let d = tempdir().unwrap();
        fs::write(d.path().join("a"), b"xx").unwrap();
        fs::write(d.path().join(".b"), b"xx").unwrap();
        assert!(scan(vec![d.path().to_path_buf()], 1, false).0.is_empty());
        assert_eq!(scan(vec![d.path().to_path_buf()], 1, true).0.len(), 1);
        assert!(scan(vec![d.path().to_path_buf()], 10, true).0.is_empty());
    }

    #[test]
    fn nothing_is_modified() {
        let d = tempdir().unwrap();
        fs::write(d.path().join("a"), b"xx").unwrap();
        fs::write(d.path().join("b"), b"xx").unwrap();
        scan(vec![d.path().to_path_buf()], 1, true);
        assert!(d.path().join("a").exists() && d.path().join("b").exists());
    }
}
