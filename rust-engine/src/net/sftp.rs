//! SFTP through `russh` + `russh-sftp`, with trust-on-first-use host key checking.

use std::io::{self, Read, Write};
use std::sync::{Arc, Mutex};
use std::time::{Duration, UNIX_EPOCH};

use russh::client::{self, Config, Handler};
use russh::keys::{HashAlg, PublicKeyOrCertificate};
use russh_sftp::client::SftpSession;
use russh_sftp::protocol::OpenFlags;
use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt};

use super::{other, rt, Profile, Remote, Stat};
use crate::fs::{Entry, Kind};

/// Compares the server's key with the one the user trusted. An unknown or changed key is refused, and the
/// fingerprint is handed back so the app can show it to the user.
struct Verifier {
    expected: String,
    seen: Arc<Mutex<Option<String>>>,
}

impl Handler for Verifier {
    type Error = russh::Error;

    async fn check_server_key(&mut self, key: &PublicKeyOrCertificate) -> Result<bool, Self::Error> {
        let fp = match key {
            PublicKeyOrCertificate::PublicKey { key, .. } => key.fingerprint(HashAlg::Sha256).to_string(),
            PublicKeyOrCertificate::Certificate(c) => c.public_key().fingerprint(HashAlg::Sha256).to_string(),
        };
        if let Ok(mut s) = self.seen.lock() {
            *s = Some(fp.clone());
        }
        Ok(!self.expected.is_empty() && self.expected == fp)
    }
}

pub struct Sftp {
    sftp: SftpSession,
    _session: client::Handle<Verifier>,
}

fn sftp_err(e: russh_sftp::client::error::Error) -> io::Error {
    use russh_sftp::client::error::Error as E;
    let msg = e.to_string();
    match e {
        E::Status(s) if s.status_code == russh_sftp::protocol::StatusCode::NoSuchFile => {
            io::Error::new(io::ErrorKind::NotFound, msg)
        }
        _ => other(msg),
    }
}

impl Sftp {
    pub fn connect(p: &Profile) -> io::Result<Sftp> {
        let seen = Arc::new(Mutex::new(None::<String>));
        let handler = Verifier { expected: p.host_key.clone(), seen: seen.clone() };
        let (host, port, user, pass) = (p.host.clone(), p.port, p.user.clone(), p.pass.clone());
        let expected = p.host_key.clone();
        let result: io::Result<Sftp> = rt().block_on(async move {
            let mut config = Config::default();
            config.inactivity_timeout = Some(Duration::from_secs(600));
            config.keepalive_interval = Some(Duration::from_secs(30));
            let cfg = Arc::new(config);
            let connecting = tokio::time::timeout(Duration::from_secs(15), client::connect(cfg, (host.as_str(), port), handler));
            let mut session = match connecting.await {
                Err(_) => return Err(other("the connection timed out")),
                Ok(Err(e)) => {
                    let fp = seen.lock().ok().and_then(|s| s.clone());
                    return Err(match fp {
                        Some(fp) if expected.is_empty() => other(format!("HOSTKEY_UNKNOWN:{fp}")),
                        Some(fp) => other(format!("HOSTKEY_CHANGED:{fp}")),
                        None => other(format!("could not connect: {e}")),
                    });
                }
                Ok(Ok(s)) => s,
            };
            let auth = session
                .authenticate_password(user, pass)
                .await
                .map_err(|e| other(format!("login failed: {e}")))?;
            if !auth.success() {
                return Err(other("login failed: wrong user name or password"));
            }
            let channel = session.channel_open_session().await.map_err(|e| other(e.to_string()))?;
            channel.request_subsystem(true, "sftp").await.map_err(|e| other(e.to_string()))?;
            let sftp = SftpSession::new(channel.into_stream()).await.map_err(sftp_err)?;
            Ok(Sftp { sftp, _session: session })
        });
        result
    }
}

fn mtime_ms(secs: Option<u32>) -> i64 {
    secs.map(|s| s as i64 * 1000).unwrap_or(0)
}

impl Remote for Sftp {
    fn list(&mut self, path: &str) -> io::Result<Vec<Entry>> {
        let rd = rt().block_on(self.sftp.read_dir(path)).map_err(sftp_err)?;
        let mut out: Vec<Entry> = rd
            .map(|e| {
                let ft = e.file_type();
                let md = e.metadata();
                let kind = if ft.is_symlink() {
                    Kind::Symlink
                } else if ft.is_dir() {
                    Kind::Dir
                } else {
                    Kind::File
                };
                Entry {
                    name: e.file_name(),
                    kind,
                    size: if kind == Kind::File { md.size.unwrap_or(0) } else { 0 },
                    modified_ms: mtime_ms(md.mtime),
                }
            })
            .collect();
        out.sort_by(|a, b| {
            (b.kind == Kind::Dir)
                .cmp(&(a.kind == Kind::Dir))
                .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
        });
        Ok(out)
    }

    fn stat(&mut self, path: &str) -> io::Result<Option<Stat>> {
        match rt().block_on(self.sftp.metadata(path)) {
            Ok(md) => Ok(Some(Stat { is_dir: md.file_type().is_dir(), size: md.size.unwrap_or(0) })),
            Err(e) => {
                let e = sftp_err(e);
                if e.kind() == io::ErrorKind::NotFound {
                    Ok(None)
                } else {
                    Err(e)
                }
            }
        }
    }

    fn download(
        &mut self,
        path: &str,
        offset: u64,
        sink: &mut dyn Write,
        progress: &mut dyn FnMut(u64) -> bool,
    ) -> io::Result<()> {
        rt().block_on(async {
            let mut f = self.sftp.open(path).await.map_err(sftp_err)?;
            if offset > 0 {
                f.seek(io::SeekFrom::Start(offset)).await?;
            }
            let mut buf = vec![0u8; 64 * 1024];
            loop {
                let n = f.read(&mut buf).await?;
                if n == 0 {
                    return Ok(());
                }
                sink.write_all(&buf[..n])?;
                if !progress(n as u64) {
                    return Err(io::Error::new(io::ErrorKind::Interrupted, "cancelled"));
                }
            }
        })
    }

    fn upload(
        &mut self,
        path: &str,
        offset: u64,
        reader: &mut dyn Read,
        _total: u64,
        progress: &mut dyn FnMut(u64) -> bool,
    ) -> io::Result<()> {
        rt().block_on(async {
            let mut f = if offset > 0 {
                let mut f = self
                    .sftp
                    .open_with_flags(path, OpenFlags::WRITE | OpenFlags::CREATE)
                    .await
                    .map_err(sftp_err)?;
                f.seek(io::SeekFrom::Start(offset)).await?;
                f
            } else {
                self.sftp.create(path).await.map_err(sftp_err)?
            };
            let mut buf = vec![0u8; 64 * 1024];
            loop {
                let n = reader.read(&mut buf)?;
                if n == 0 {
                    break;
                }
                f.write_all(&buf[..n]).await?;
                if !progress(n as u64) {
                    let _ = f.shutdown().await;
                    return Err(io::Error::new(io::ErrorKind::Interrupted, "cancelled"));
                }
            }
            f.shutdown().await?;
            Ok(())
        })
    }

    fn mkdir(&mut self, path: &str) -> io::Result<()> {
        rt().block_on(self.sftp.create_dir(path)).map_err(sftp_err)
    }

    fn rename(&mut self, from: &str, to: &str) -> io::Result<()> {
        rt().block_on(self.sftp.rename(from, to)).map_err(sftp_err)
    }

    fn remove_file(&mut self, path: &str) -> io::Result<()> {
        rt().block_on(self.sftp.remove_file(path)).map_err(sftp_err)
    }

    fn remove_dir(&mut self, path: &str) -> io::Result<()> {
        rt().block_on(self.sftp.remove_dir(path)).map_err(sftp_err)
    }

    fn can_resume_upload(&self) -> bool {
        true
    }
}

#[allow(dead_code)]
fn _silence(_: std::time::SystemTime) -> std::time::SystemTime {
    UNIX_EPOCH
}
