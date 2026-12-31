//! FTP (optionally with explicit TLS) through `suppaftp`.

use std::io::{self, Read, Write};
use std::net::ToSocketAddrs;
use std::time::{Duration, UNIX_EPOCH};

use suppaftp::list::{File as FtpFile, ListParser};
use suppaftp::types::FileType;
use suppaftp::{FtpError, FtpStream};

use super::{other, split, Profile, Remote, Stat};
use crate::fs::{Entry, Kind};

pub struct Ftp {
    s: FtpStream,
}

fn ftp_err(e: FtpError) -> io::Error {
    match e {
        FtpError::ConnectionError(e) => e,
        other_err => other(other_err.to_string()),
    }
}

impl Ftp {
    pub fn connect(p: &Profile) -> io::Result<Ftp> {
        let addr = (p.host.as_str(), p.port)
            .to_socket_addrs()?
            .next()
            .ok_or_else(|| other("could not resolve the host name"))?;
        let mut s = FtpStream::connect_timeout(addr, Duration::from_secs(15)).map_err(ftp_err)?;
        let user = if p.user.is_empty() { "anonymous" } else { p.user.as_str() };
        let pass = if p.pass.is_empty() && p.user.is_empty() { "anonymous@" } else { p.pass.as_str() };
        s.login(user, pass).map_err(|e| match e {
            FtpError::UnexpectedResponse(_) => other("login failed: wrong user name or password"),
            e => ftp_err(e),
        })?;
        s.transfer_type(FileType::Binary).map_err(ftp_err)?;
        Ok(Ftp { s })
    }

    fn to_entry(f: &FtpFile) -> Entry {
        let kind = if f.is_symlink() {
            Kind::Symlink
        } else if f.is_directory() {
            Kind::Dir
        } else {
            Kind::File
        };
        Entry {
            name: f.name().to_string(),
            kind,
            size: if kind == Kind::File { f.size() as u64 } else { 0 },
            modified_ms: f
                .modified()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_millis() as i64)
                .unwrap_or(0),
        }
    }
}

struct CountingReader<'a> {
    inner: &'a mut dyn Read,
    progress: &'a mut dyn FnMut(u64) -> bool,
}

impl Read for CountingReader<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        if n > 0 && !(self.progress)(n as u64) {
            return Err(io::Error::new(io::ErrorKind::Interrupted, "cancelled"));
        }
        Ok(n)
    }
}

impl Remote for Ftp {
    fn list(&mut self, path: &str) -> io::Result<Vec<Entry>> {
        let lines = match self.s.mlsd(Some(path)) {
            Ok(l) => l.iter().filter_map(|l| ListParser::parse_mlsd(l).ok()).collect::<Vec<_>>(),
            Err(_) => {
                let lines = self.s.list(Some(path)).map_err(ftp_err)?;
                lines
                    .iter()
                    .filter_map(|l| ListParser::parse_posix(l).or_else(|_| ListParser::parse_dos(l)).ok())
                    .collect()
            }
        };
        let mut out: Vec<Entry> = lines
            .iter()
            .filter(|f| f.name() != "." && f.name() != "..")
            .map(Self::to_entry)
            .collect();
        out.sort_by(|a, b| {
            (b.kind == Kind::Dir)
                .cmp(&(a.kind == Kind::Dir))
                .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
        });
        Ok(out)
    }

    fn stat(&mut self, path: &str) -> io::Result<Option<Stat>> {
        let (parent, name) = split(path);
        if name.is_empty() {
            return Ok(Some(Stat { is_dir: true, size: 0 }));
        }
        let entries = match self.list(&parent) {
            Ok(e) => e,
            Err(_) => return Ok(None),
        };
        Ok(entries
            .into_iter()
            .find(|e| e.name == name)
            .map(|e| Stat { is_dir: e.kind == Kind::Dir, size: e.size }))
    }

    fn download(
        &mut self,
        path: &str,
        offset: u64,
        sink: &mut dyn Write,
        progress: &mut dyn FnMut(u64) -> bool,
    ) -> io::Result<()> {
        if offset > 0 {
            self.s.resume_transfer(offset as usize).map_err(ftp_err)?;
        }
        self.s
            .retr(path, |r| {
                let mut buf = vec![0u8; 64 * 1024];
                loop {
                    let n = r.read(&mut buf).map_err(FtpError::ConnectionError)?;
                    if n == 0 {
                        return Ok(());
                    }
                    sink.write_all(&buf[..n]).map_err(FtpError::ConnectionError)?;
                    if !progress(n as u64) {
                        return Err(FtpError::ConnectionError(io::Error::new(io::ErrorKind::Interrupted, "cancelled")));
                    }
                }
            })
            .map_err(ftp_err)
    }

    fn upload(
        &mut self,
        path: &str,
        offset: u64,
        reader: &mut dyn Read,
        _total: u64,
        progress: &mut dyn FnMut(u64) -> bool,
    ) -> io::Result<()> {
        if offset > 0 {
            self.s.resume_transfer(offset as usize).map_err(ftp_err)?;
        }
        let mut counting = CountingReader { inner: reader, progress };
        self.s.put_file(path, &mut counting).map(|_| ()).map_err(ftp_err)
    }

    fn mkdir(&mut self, path: &str) -> io::Result<()> {
        self.s.mkdir(path).map_err(ftp_err)
    }

    fn rename(&mut self, from: &str, to: &str) -> io::Result<()> {
        self.s.rename(from, to).map_err(ftp_err)
    }

    fn remove_file(&mut self, path: &str) -> io::Result<()> {
        self.s.rm(path).map_err(ftp_err)
    }

    fn remove_dir(&mut self, path: &str) -> io::Result<()> {
        self.s.rmdir(path).map_err(ftp_err)
    }

    fn can_resume_upload(&self) -> bool {
        true
    }
}
