//! Network storage: FTP/FTPS, SFTP, SMB and WebDAV behind one [`Remote`] interface, plus the
//! upload / download / delete jobs that run on top of it.
//!
//! * Passwords are only ever held in memory for the duration of a call and are never logged or put in errors.
//! * SFTP host keys are verified trust-on-first-use: an unknown key is *refused* with `HOSTKEY_UNKNOWN:<fingerprint>`
//!   so the app can ask the user, and a changed key with `HOSTKEY_CHANGED:<fingerprint>`.
//! * Uploads and downloads go through hidden `.rusty-part` temp files that are renamed on success,
//!   which also lets an interrupted transfer resume where the protocol allows it.

pub mod ftp;
mod http;
pub mod sftp;
pub mod smb;
pub mod webdav;
mod transfer;

use std::collections::HashMap;
use std::fmt;
use std::io::{self, Read, Write};
use std::sync::{Arc, Mutex, OnceLock};

use crate::fs::{unescape, Entry};

pub use transfer::{delete_job, download_job, upload_job};

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Scheme {
    Ftp,
    Ftps,
    Sftp,
    Smb,
    Dav,
    Davs,
}

impl Scheme {
    pub fn parse(s: &str) -> Option<Self> {
        Some(match s {
            "ftp" => Scheme::Ftp,
            "ftps" => Scheme::Ftps,
            "sftp" => Scheme::Sftp,
            "smb" => Scheme::Smb,
            "dav" => Scheme::Dav,
            "davs" => Scheme::Davs,
            _ => return None,
        })
    }
}

/// A saved connection. `Debug` deliberately hides the password.
#[derive(Clone)]
pub struct Profile {
    pub scheme: Scheme,
    pub host: String,
    pub port: u16,
    pub user: String,
    pub pass: String,
    /// SMB share name (unused by the other protocols).
    pub share: String,
    /// Expected SFTP host-key fingerprint (`SHA256:...`); empty = not yet trusted.
    pub host_key: String,
}

impl fmt::Debug for Profile {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "Profile({:?}://{}@{}:{})", self.scheme, self.user, self.host, self.port)
    }
}

impl Profile {
    /// Wire format from Kotlin: `scheme \t host \t port \t user \t pass \t share \t hostKey`, each field escaped.
    pub fn parse(wire: &str) -> Result<Profile, String> {
        let f: Vec<String> = wire.split('\t').map(unescape).collect();
        if f.len() < 7 {
            return Err("invalid connection profile".into());
        }
        let scheme = Scheme::parse(&f[0]).ok_or_else(|| "unknown protocol".to_string())?;
        let port: u16 = f[2].parse().map_err(|_| "invalid port".to_string())?;
        if f[1].trim().is_empty() {
            return Err("the host name is empty".into());
        }
        Ok(Profile {
            scheme,
            host: f[1].trim().to_string(),
            port,
            user: f[3].clone(),
            pass: f[4].clone(),
            share: f[5].clone(),
            host_key: f[6].clone(),
        })
    }

    /// Identifies a server login without including the password.
    pub fn cache_key(&self) -> String {
        format!("{:?}|{}|{}|{}|{}", self.scheme, self.host, self.port, self.user, self.share)
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Stat {
    pub is_dir: bool,
    pub size: u64,
}

/// One logged-in connection to a remote file service. Paths are absolute, `/`-separated, relative to the
/// service root (for SMB: the share).
pub trait Remote: Send {
    fn list(&mut self, path: &str) -> io::Result<Vec<Entry>>;
    /// `None` if nothing exists at `path`.
    fn stat(&mut self, path: &str) -> io::Result<Option<Stat>>;
    /// Streams the file into `sink` starting at `offset`. `progress` returns false to cancel.
    fn download(
        &mut self,
        path: &str,
        offset: u64,
        sink: &mut dyn Write,
        progress: &mut dyn FnMut(u64) -> bool,
    ) -> io::Result<()>;
    /// Writes `reader` (already positioned at `offset`) to `path`. `offset == 0` creates or truncates; a larger
    /// offset continues a partial file and is only used when [`Remote::can_resume_upload`] is true.
    fn upload(
        &mut self,
        path: &str,
        offset: u64,
        reader: &mut dyn Read,
        total: u64,
        progress: &mut dyn FnMut(u64) -> bool,
    ) -> io::Result<()>;
    fn mkdir(&mut self, path: &str) -> io::Result<()>;
    fn rename(&mut self, from: &str, to: &str) -> io::Result<()>;
    fn remove_file(&mut self, path: &str) -> io::Result<()>;
    fn remove_dir(&mut self, path: &str) -> io::Result<()>;
    fn can_resume_upload(&self) -> bool {
        false
    }
    /// Whether uploads should go through a temp name and be renamed (false for WebDAV, where PUT is already atomic).
    fn uses_temp_upload(&self) -> bool {
        true
    }
}

pub(crate) fn rt() -> &'static tokio::runtime::Runtime {
    static RT: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
    RT.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .thread_name("rusty-net")
            .build()
            .expect("tokio runtime")
    })
}

pub(crate) fn other(msg: impl Into<String>) -> io::Error {
    io::Error::new(io::ErrorKind::Other, msg.into())
}

/// Opens a new connection and logs in.
pub fn connect(p: &Profile) -> io::Result<Box<dyn Remote>> {
    match p.scheme {
        Scheme::Ftp | Scheme::Ftps => Ok(Box::new(ftp::Ftp::connect(p)?)),
        Scheme::Sftp => Ok(Box::new(sftp::Sftp::connect(p)?)),
        Scheme::Smb => Ok(Box::new(smb::Smb::connect(p)?)),
        Scheme::Dav | Scheme::Davs => Ok(Box::new(webdav::WebDav::connect(p)?)),
    }
}

// ---- path helpers --------------------------------------------------------------------------

/// Normalizes to an absolute path without duplicate or trailing slashes.
pub fn norm(path: &str) -> String {
    let parts: Vec<&str> = path.split('/').filter(|s| !s.is_empty() && *s != ".").collect();
    format!("/{}", parts.join("/"))
}

pub fn join(dir: &str, name: &str) -> String {
    norm(&format!("{}/{}", dir, name))
}

/// `(parent, name)`; the parent of a top-level item is `/`.
pub fn split(path: &str) -> (String, String) {
    let p = norm(path);
    match p.rfind('/') {
        Some(0) | None => ("/".to_string(), p.trim_start_matches('/').to_string()),
        Some(i) => (p[..i].to_string(), p[i + 1..].to_string()),
    }
}

// ---- connection cache for browsing ---------------------------------------------------------

type Shared = Arc<Mutex<Box<dyn Remote>>>;

fn cache() -> &'static Mutex<HashMap<String, Shared>> {
    static C: OnceLock<Mutex<HashMap<String, Shared>>> = OnceLock::new();
    C.get_or_init(|| Mutex::new(HashMap::new()))
}

/// Runs `f` on a cached connection for browsing and small operations. A stale cached connection is replaced
/// and the call retried once. Transfers use their own connections so browsing never waits for them.
pub fn with_conn<T>(p: &Profile, mut f: impl FnMut(&mut dyn Remote) -> io::Result<T>) -> io::Result<T> {
    let key = p.cache_key();
    let existing = cache().lock().ok().and_then(|c| c.get(&key).cloned());
    if let Some(conn) = existing {
        let mut guard = conn.lock().map_err(|_| other("connection poisoned"))?;
        match f(&mut **guard) {
            Ok(v) => return Ok(v),
            Err(_) => {
                drop(guard);
                forget(&key);
            }
        }
    }
    let fresh: Shared = Arc::new(Mutex::new(connect(p)?));
    let result = {
        let mut guard = fresh.lock().map_err(|_| other("connection poisoned"))?;
        f(&mut **guard)
    };
    if result.is_ok() {
        if let Ok(mut c) = cache().lock() {
            c.insert(key, fresh);
        }
    }
    result
}

pub fn forget(key: &str) {
    if let Ok(mut c) = cache().lock() {
        c.remove(key);
    }
}

/// Closes every cached connection (e.g. when a profile's password changed).
pub fn forget_all() {
    if let Ok(mut c) = cache().lock() {
        c.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn path_helpers() {
        assert_eq!(norm("a//b/"), "/a/b");
        assert_eq!(norm(""), "/");
        assert_eq!(join("/", "x"), "/x");
        assert_eq!(join("/a/b", "c d"), "/a/b/c d");
        assert_eq!(split("/a/b/c.txt"), ("/a/b".to_string(), "c.txt".to_string()));
        assert_eq!(split("/top"), ("/".to_string(), "top".to_string()));
    }

    #[test]
    fn profile_parsing_and_secrecy() {
        let p = Profile::parse("sftp\thost.example\t22\tbob\ts3\\tcret\t\tSHA256:abc").unwrap();
        assert_eq!(p.scheme, Scheme::Sftp);
        assert_eq!(p.pass, "s3\tcret");
        assert_eq!(p.host_key, "SHA256:abc");
        assert!(!format!("{:?}", p).contains("s3"));
        assert!(!p.cache_key().contains("s3"));
        assert!(Profile::parse("nope\th\t1\tu\tp\t\t").is_err());
        assert!(Profile::parse("ftp\t\t21\tu\tp\t\t").is_err());
        assert!(Profile::parse("ftp\th\tx\tu\tp\t\t").is_err());
    }
}
