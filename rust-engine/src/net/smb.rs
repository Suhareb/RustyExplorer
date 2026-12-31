//! SMB2/3 file shares through the pure-Rust `smb` crate (NTLM login, signing and encryption negotiated by the crate).
//! The profile's `share` field names the share; paths are relative to it.

use std::io::{self, Read, Write};
use std::str::FromStr;
use std::sync::Arc;

use futures_util::StreamExt;
use smb::{
    Client, ClientConfig, CreateOptions, Directory, FileAccessMask, FileAttributes, FileCreateArgs,
    FileDirectoryInformation, FileDispositionInformation, FileRenameInformation, FileStandardInformation, ReadAt,
    Resource, UncPath, WriteAt,
};
use time::PrimitiveDateTime;

use super::{other, rt, Profile, Remote, Stat};
use crate::fs::{Entry, Kind};

pub struct Smb {
    client: std::mem::ManuallyDrop<Client>,
    share: UncPath,
}

impl Drop for Smb {
    fn drop(&mut self) {
        // The client's background tasks need a runtime context while they shut down.
        let _guard = rt().enter();
        unsafe { std::mem::ManuallyDrop::drop(&mut self.client) };
    }
}

fn smb_err(e: smb::Error) -> io::Error {
    let msg = e.to_string();
    let lower = msg.to_lowercase();
    if lower.contains("not found") || lower.contains("objectnamenotfound") || lower.contains("objectpathnotfound") {
        io::Error::new(io::ErrorKind::NotFound, msg)
    } else if lower.contains("logon") || lower.contains("access denied") || lower.contains("accessdenied") {
        io::Error::new(io::ErrorKind::PermissionDenied, "access denied or wrong user name or password")
    } else {
        other(msg)
    }
}

/// `/a/b` becomes `a\b`; the share root is the empty string.
fn smb_path(path: &str) -> String {
    super::norm(path).trim_start_matches('/').replace('/', "\\")
}

fn to_ms(dt: PrimitiveDateTime) -> i64 {
    dt.assume_utc().unix_timestamp() * 1000
}

impl Smb {
    pub fn connect(p: &Profile) -> io::Result<Smb> {
        if p.share.trim().is_empty() {
            return Err(other("enter the share name for this SMB connection"));
        }
        let unc = format!(r"\\{}:{}\{}", p.host, p.port, p.share.trim());
        let share = UncPath::from_str(&unc).map_err(|e| other(format!("invalid server or share name: {e}")))?;
        // Most servers answer the usual multi-protocol negotiation; a few only accept SMB2-only, so retry that way.
        let _guard = rt().enter();
        let mut last: Option<io::Error> = None;
        for smb2_only in [false, true] {
            let mut config = ClientConfig::default();
            config.connection.smb2_only_negotiate = smb2_only;
            let client = Client::new(config);
            let target = share.clone();
            let (user, pass) = (p.user.clone(), p.pass.clone());
            let attempt = rt().block_on(async {
                tokio::time::timeout(std::time::Duration::from_secs(20), client.share_connect(&target, &user, pass))
                    .await
                    .map_err(|_| other("the connection timed out"))?
                    .map_err(smb_err)
            });
            match attempt {
                Ok(()) => return Ok(Smb { client: std::mem::ManuallyDrop::new(client), share }),
                Err(e) if e.kind() == io::ErrorKind::PermissionDenied => return Err(e),
                Err(e) => last = Some(e),
            }
        }
        Err(last.unwrap_or_else(|| other("could not connect")))
    }

    fn at(&self, path: &str) -> UncPath {
        self.share.clone().with_path(&smb_path(path))
    }

    async fn open(&self, path: &str, access: FileAccessMask) -> io::Result<Resource> {
        self.client
            .create_file(&self.at(path), &FileCreateArgs::make_open_existing(access))
            .await
            .map_err(smb_err)
    }

    async fn delete_at(&self, path: &str) -> io::Result<()> {
        let res = self
            .open(path, FileAccessMask::new().with_generic_read(true).with_delete(true))
            .await?;
        let info = FileDispositionInformation { delete_pending: true.into() };
        match res {
            Resource::File(f) => {
                f.set_info(info).await.map_err(smb_err)?;
                f.close().await.map_err(smb_err)
            }
            Resource::Directory(d) => {
                d.set_info(info).await.map_err(smb_err)?;
                d.close().await.map_err(smb_err)
            }
            _ => Err(other("unsupported item type")),
        }
    }
}

impl Remote for Smb {
    fn list(&mut self, path: &str) -> io::Result<Vec<Entry>> {
        rt().block_on(async {
            let dir = self
                .client
                .create_file(&self.at(path), &FileCreateArgs::make_list_dir())
                .await
                .map_err(smb_err)?;
            let Resource::Directory(dir) = dir else {
                return Err(other("not a folder"));
            };
            let dir = Arc::new(dir);
            let mut out = Vec::new();
            {
                let mut stream = Directory::query::<FileDirectoryInformation>(&dir, "*").await.map_err(smb_err)?;
                while let Some(item) = stream.next().await {
                    let e = item.map_err(smb_err)?;
                    let name = e.file_name.to_string();
                    if name == "." || name == ".." {
                        continue;
                    }
                    let is_dir = e.file_attributes.directory();
                    out.push(Entry {
                        name,
                        kind: if is_dir { Kind::Dir } else { Kind::File },
                        size: if is_dir { 0 } else { e.end_of_file },
                        modified_ms: to_ms(e.last_write_time.into()),
                    });
                }
            }
            dir.close().await.map_err(smb_err)?;
            out.sort_by(|a, b| {
                (b.kind == Kind::Dir)
                    .cmp(&(a.kind == Kind::Dir))
                    .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
            });
            Ok(out)
        })
    }

    fn stat(&mut self, path: &str) -> io::Result<Option<Stat>> {
        if smb_path(path).is_empty() {
            return Ok(Some(Stat { is_dir: true, size: 0 }));
        }
        rt().block_on(async {
            let res = match self.open(path, FileAccessMask::new().with_file_read_attributes(true)).await {
                Ok(r) => r,
                Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
                Err(e) => return Err(e),
            };
            match res {
                Resource::File(f) => {
                    let info: FileStandardInformation = f.query_info().await.map_err(smb_err)?;
                    f.close().await.map_err(smb_err)?;
                    Ok(Some(Stat { is_dir: false, size: info.end_of_file }))
                }
                Resource::Directory(d) => {
                    d.close().await.map_err(smb_err)?;
                    Ok(Some(Stat { is_dir: true, size: 0 }))
                }
                _ => Ok(None),
            }
        })
    }

    fn download(
        &mut self,
        path: &str,
        offset: u64,
        sink: &mut dyn Write,
        progress: &mut dyn FnMut(u64) -> bool,
    ) -> io::Result<()> {
        rt().block_on(async {
            let Resource::File(f) = self.open(path, FileAccessMask::new().with_generic_read(true)).await? else {
                return Err(other("not a file"));
            };
            let mut pos = offset;
            let mut buf = vec![0u8; 64 * 1024];
            let result = loop {
                let n = match f.read_at(&mut buf, pos).await {
                    Ok(n) => n,
                    Err(e) => {
                        let msg = e.to_string();
                        // reading at or past the end of the file is the normal way a read ends
                        if msg.to_lowercase().contains("end of file") || msg.to_lowercase().contains("endoffile") {
                            break Ok(());
                        }
                        break Err(smb_err(e));
                    }
                };
                if n == 0 {
                    break Ok(());
                }
                if let Err(e) = sink.write_all(&buf[..n]) {
                    break Err(e);
                }
                pos += n as u64;
                if !progress(n as u64) {
                    break Err(io::Error::new(io::ErrorKind::Interrupted, "cancelled"));
                }
            };
            let _ = f.close().await;
            result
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
            let file = if offset > 0 {
                self.open(path, FileAccessMask::new().with_generic_write(true).with_generic_read(true)).await?
            } else {
                self.client
                    .create_file(
                        &self.at(path),
                        &FileCreateArgs::make_overwrite(FileAttributes::new(), CreateOptions::new()),
                    )
                    .await
                    .map_err(smb_err)?
            };
            let Resource::File(f) = file else {
                return Err(other("not a file"));
            };
            let mut pos = offset;
            let mut buf = vec![0u8; 64 * 1024];
            let result = loop {
                let n = match reader.read(&mut buf) {
                    Ok(n) => n,
                    Err(e) => break Err(e),
                };
                if n == 0 {
                    break Ok(());
                }
                if let Err(e) = f.write_at(&buf[..n], pos).await {
                    break Err(smb_err(e));
                }
                pos += n as u64;
                if !progress(n as u64) {
                    break Err(io::Error::new(io::ErrorKind::Interrupted, "cancelled"));
                }
            };
            let closed = f.close().await.map_err(smb_err);
            result.and(closed)
        })
    }

    fn mkdir(&mut self, path: &str) -> io::Result<()> {
        rt().block_on(async {
            let res = self
                .client
                .create_file(
                    &self.at(path),
                    &FileCreateArgs::make_create_new(
                        FileAttributes::new().with_directory(true),
                        CreateOptions::new().with_directory_file(true),
                    ),
                )
                .await
                .map_err(smb_err)?;
            if let Resource::Directory(d) = res {
                d.close().await.map_err(smb_err)?;
            }
            Ok(())
        })
    }

    fn rename(&mut self, from: &str, to: &str) -> io::Result<()> {
        rt().block_on(async {
            let res = self
                .open(from, FileAccessMask::new().with_generic_read(true).with_delete(true))
                .await?;
            let info = FileRenameInformation {
                replace_if_exists: false.into(),
                root_directory: 0,
                file_name: smb_path(to).into(),
            };
            match res {
                Resource::File(f) => {
                    f.set_info(info).await.map_err(smb_err)?;
                    f.close().await.map_err(smb_err)
                }
                Resource::Directory(d) => {
                    d.set_info(info).await.map_err(smb_err)?;
                    d.close().await.map_err(smb_err)
                }
                _ => Err(other("unsupported item type")),
            }
        })
    }

    fn remove_file(&mut self, path: &str) -> io::Result<()> {
        rt().block_on(self.delete_at(path))
    }

    fn remove_dir(&mut self, path: &str) -> io::Result<()> {
        rt().block_on(self.delete_at(path))
    }

    fn can_resume_upload(&self) -> bool {
        true
    }
}
