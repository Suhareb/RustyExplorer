//! Storage analysis: bytes and file counts per category under a root.

use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering::Relaxed};
use std::sync::Arc;

pub const CATEGORIES: [&str; 6] = ["Images", "Videos", "Audio", "Documents", "Archives", "Other"];

const IMAGES: &[&str] = &["jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif", "svg", "tif", "tiff"];
const VIDEOS: &[&str] = &["mp4", "mkv", "webm", "avi", "mov", "3gp", "m4v", "flv", "wmv"];
const AUDIO: &[&str] = &["mp3", "wav", "flac", "aac", "ogg", "m4a", "opus", "wma", "amr"];
const DOCS: &[&str] = &[
    "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "rtf", "odt", "ods", "odp", "csv", "epub",
];
const ARCHIVES: &[&str] = &["zip", "7z", "rar", "tar", "gz", "tgz", "bz2", "xz", "zst"];

pub fn category_of(name: &str) -> usize {
    let lower = name.to_lowercase();
    let Some((_, ext)) = lower.rsplit_once('.') else { return 5 };
    [IMAGES, VIDEOS, AUDIO, DOCS, ARCHIVES]
        .iter()
        .position(|set| set.contains(&ext))
        .unwrap_or(5)
}

#[derive(Default)]
pub struct AnalyzeCtl {
    cancel: AtomicBool,
    done: AtomicBool,
    files: [AtomicU64; 6],
    bytes: [AtomicU64; 6],
}

impl AnalyzeCtl {
    pub fn new() -> Self {
        Self::default()
    }
    pub fn cancel(&self) {
        self.cancel.store(true, Relaxed);
    }
    pub fn is_done(&self) -> bool {
        self.done.load(Relaxed)
    }

    /// Running totals (not drained): `H\tdone`, then `C\tname\tfiles\tbytes` for each category.
    pub fn poll(&self) -> String {
        let mut s = format!("H\t{}\n", self.done.load(Relaxed) as u8);
        for (i, name) in CATEGORIES.iter().enumerate() {
            s.push_str(&format!("C\t{}\t{}\t{}\n", name, self.files[i].load(Relaxed), self.bytes[i].load(Relaxed)));
        }
        s
    }
}

pub fn run(root: PathBuf, ctl: Arc<AnalyzeCtl>) {
    let mut stack = vec![root];
    'walk: while let Some(dir) = stack.pop() {
        let Ok(rd) = fs::read_dir(&dir) else { continue };
        for item in rd.flatten() {
            if ctl.cancel.load(Relaxed) {
                break 'walk;
            }
            let Ok(md) = item.metadata() else { continue };
            let ft = md.file_type();
            if ft.is_symlink() {
                continue;
            }
            if ft.is_dir() {
                stack.push(item.path());
            } else if ft.is_file() {
                let c = category_of(&item.file_name().to_string_lossy());
                ctl.files[c].fetch_add(1, Relaxed);
                ctl.bytes[c].fetch_add(md.len(), Relaxed);
            }
        }
    }
    ctl.done.store(true, Relaxed);
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    #[test]
    fn classifies_by_extension() {
        assert_eq!(category_of("a.JPG"), 0);
        assert_eq!(category_of("a.mkv"), 1);
        assert_eq!(category_of("a.flac"), 2);
        assert_eq!(category_of("a.pdf"), 3);
        assert_eq!(category_of("a.zip"), 4);
        assert_eq!(category_of("a.apk"), 5);
        assert_eq!(category_of("README"), 5);
    }

    #[test]
    fn totals_per_category() {
        let d = tempdir().unwrap();
        fs::create_dir(d.path().join("s")).unwrap();
        fs::write(d.path().join("a.png"), vec![0u8; 100]).unwrap();
        fs::write(d.path().join("s/b.png"), vec![0u8; 50]).unwrap();
        fs::write(d.path().join("c.mp3"), vec![0u8; 10]).unwrap();
        fs::write(d.path().join("z"), vec![0u8; 5]).unwrap();
        let ctl = Arc::new(AnalyzeCtl::new());
        run(d.path().to_path_buf(), ctl.clone());
        let out = ctl.poll();
        assert!(out.contains("H\t1"));
        assert!(out.contains("C\tImages\t2\t150"));
        assert!(out.contains("C\tAudio\t1\t10"));
        assert!(out.contains("C\tOther\t1\t5"));
    }
}
