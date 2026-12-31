//! A small HTTP/1.1 client (plain or TLS) that speaks arbitrary methods such as PROPFIND, MKCOL and MOVE,
//! which general-purpose clients refuse. One connection per request (`Connection: close`); bodies are streamed
//! in both directions; chunked responses and `Range` requests are supported. Redirects are not followed.

use std::io::{self, BufRead, BufReader, Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::sync::Arc;
use std::time::Duration;

use super::other;

trait Stream: Read + Write + Send {}
impl<T: Read + Write + Send> Stream for T {}

pub struct Http {
    host: String,
    port: u16,
    tls: Option<Arc<rustls::ClientConfig>>,
}

pub enum Body<'a> {
    Empty,
    Bytes(&'a [u8]),
    /// A reader of exactly `len` bytes.
    Reader(&'a mut dyn Read, u64),
}

enum Framing {
    Length(u64),
    Chunked { left: u64, finished: bool },
    UntilClose,
}

pub struct Response {
    pub status: u16,
    #[allow(dead_code)]
    headers: Vec<(String, String)>,
    stream: BufReader<Box<dyn Stream>>,
    framing: Framing,
}

impl Http {
    pub fn new(host: &str, port: u16, https: bool) -> io::Result<Http> {
        let tls = if https {
            let mut roots = rustls::RootCertStore::empty();
            roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
            #[allow(deprecated)]
            let provider = Arc::new(rustls::crypto::ring::default_provider());
            let cfg = rustls::ClientConfig::builder_with_provider(provider)
                .with_safe_default_protocol_versions()
                .map_err(|e| other(e.to_string()))?
                .with_root_certificates(roots)
                .with_no_client_auth();
            Some(Arc::new(cfg))
        } else {
            None
        };
        Ok(Http { host: host.to_string(), port, tls })
    }

    fn open(&self) -> io::Result<Box<dyn Stream>> {
        let addr = (self.host.as_str(), self.port)
            .to_socket_addrs()?
            .next()
            .ok_or_else(|| other("could not resolve the host name"))?;
        let tcp = TcpStream::connect_timeout(&addr, Duration::from_secs(15))
            .map_err(|e| other(format!("could not connect: {e}")))?;
        tcp.set_read_timeout(Some(Duration::from_secs(60)))?;
        tcp.set_write_timeout(Some(Duration::from_secs(60)))?;
        tcp.set_nodelay(true).ok();
        match &self.tls {
            None => Ok(Box::new(tcp)),
            Some(cfg) => {
                let name = rustls::pki_types::ServerName::try_from(self.host.clone())
                    .map_err(|_| other("invalid host name for TLS"))?;
                let conn = rustls::ClientConnection::new(cfg.clone(), name).map_err(|e| other(e.to_string()))?;
                Ok(Box::new(rustls::StreamOwned::new(conn, tcp)))
            }
        }
    }

    /// Sends one request and reads the response head. `path` must already be percent-encoded.
    pub fn request(&self, method: &str, path: &str, headers: &[(&str, String)], body: Body<'_>) -> io::Result<Response> {
        let mut stream = self.open()?;
        let host_header = if (self.tls.is_some() && self.port == 443) || (self.tls.is_none() && self.port == 80) {
            self.host.clone()
        } else {
            format!("{}:{}", self.host, self.port)
        };
        let mut head = format!(
            "{method} {path} HTTP/1.1\r\nHost: {host_header}\r\nUser-Agent: RustyExplorer\r\nConnection: close\r\nAccept-Encoding: identity\r\n"
        );
        for (k, v) in headers {
            head.push_str(&format!("{k}: {v}\r\n"));
        }
        match &body {
            Body::Empty => {
                if matches!(method, "PUT" | "POST" | "PROPFIND") {
                    head.push_str("Content-Length: 0\r\n");
                }
            }
            Body::Bytes(b) => head.push_str(&format!("Content-Length: {}\r\n", b.len())),
            Body::Reader(_, len) => head.push_str(&format!("Content-Length: {len}\r\n")),
        }
        head.push_str("\r\n");
        stream.write_all(head.as_bytes())?;
        match body {
            Body::Empty => {}
            Body::Bytes(b) => stream.write_all(b)?,
            Body::Reader(r, len) => {
                let mut buf = vec![0u8; 64 * 1024];
                let mut sent = 0u64;
                while sent < len {
                    let want = buf.len().min((len - sent) as usize);
                    let n = r.read(&mut buf[..want])?;
                    if n == 0 {
                        return Err(other("the file ended before its expected size"));
                    }
                    stream.write_all(&buf[..n])?;
                    sent += n as u64;
                }
            }
        }
        stream.flush()?;
        Self::read_head(method, stream)
    }

    fn read_head(method: &str, stream: Box<dyn Stream>) -> io::Result<Response> {
        let mut reader = BufReader::with_capacity(64 * 1024, stream);
        loop {
            let mut line = String::new();
            if reader.read_line(&mut line)? == 0 {
                return Err(other("the server closed the connection without answering"));
            }
            let status: u16 = line
                .split_whitespace()
                .nth(1)
                .and_then(|s| s.parse().ok())
                .ok_or_else(|| other("the server sent an invalid answer"))?;
            let mut headers = Vec::new();
            loop {
                let mut h = String::new();
                if reader.read_line(&mut h)? == 0 {
                    return Err(other("the server closed the connection early"));
                }
                let h = h.trim_end();
                if h.is_empty() {
                    break;
                }
                if let Some((k, v)) = h.split_once(':') {
                    headers.push((k.trim().to_lowercase(), v.trim().to_string()));
                }
            }
            if (100..200).contains(&status) {
                continue; // informational, e.g. 100 Continue
            }
            let find = |name: &str| headers.iter().find(|(k, _)| k == name).map(|(_, v)| v.clone());
            let framing = if method == "HEAD" || status == 204 || status == 304 {
                Framing::Length(0)
            } else if find("transfer-encoding").map_or(false, |v| v.to_lowercase().contains("chunked")) {
                Framing::Chunked { left: 0, finished: false }
            } else if let Some(len) = find("content-length").and_then(|v| v.parse::<u64>().ok()) {
                Framing::Length(len)
            } else {
                Framing::UntilClose
            };
            return Ok(Response { status, headers, stream: reader, framing });
        }
    }
}

impl Response {
    #[allow(dead_code)]
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers.iter().find(|(k, _)| k == name).map(|(_, v)| v.as_str())
    }

    /// Reads the whole body as text, at most `limit` bytes.
    pub fn text(mut self, limit: u64) -> io::Result<String> {
        let mut out = Vec::new();
        (&mut self).take(limit).read_to_end(&mut out)?;
        Ok(String::from_utf8_lossy(&out).into_owned())
    }
}

impl Read for Response {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        match &mut self.framing {
            Framing::Length(left) => {
                if *left == 0 {
                    return Ok(0);
                }
                let want = buf.len().min(*left as usize);
                let n = self.stream.read(&mut buf[..want])?;
                if n == 0 {
                    return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "the connection dropped mid-transfer"));
                }
                *left -= n as u64;
                Ok(n)
            }
            Framing::UntilClose => self.stream.read(buf),
            Framing::Chunked { left, finished } => {
                if *finished {
                    return Ok(0);
                }
                if *left == 0 {
                    let mut line = String::new();
                    self.stream.read_line(&mut line)?;
                    let size = line.trim().split(';').next().unwrap_or("");
                    let size = u64::from_str_radix(size, 16).map_err(|_| other("invalid chunk from the server"))?;
                    if size == 0 {
                        // trailers until the blank line
                        loop {
                            let mut t = String::new();
                            if self.stream.read_line(&mut t)? == 0 || t.trim().is_empty() {
                                break;
                            }
                        }
                        *finished = true;
                        return Ok(0);
                    }
                    *left = size;
                }
                let want = buf.len().min(*left as usize);
                let n = self.stream.read(&mut buf[..want])?;
                if n == 0 {
                    return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "the connection dropped mid-transfer"));
                }
                *left -= n as u64;
                if *left == 0 {
                    let mut crlf = [0u8; 2];
                    self.stream.read_exact(&mut crlf)?;
                }
                Ok(n)
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use std::thread;

    /// Serves one canned response and returns what the client sent.
    fn serve(response: &'static [u8]) -> (u16, thread::JoinHandle<String>) {
        let l = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = l.local_addr().unwrap().port();
        let h = thread::spawn(move || {
            let (mut s, _) = l.accept().unwrap();
            let mut seen = Vec::new();
            let mut buf = [0u8; 4096];
            loop {
                let n = s.read(&mut buf).unwrap();
                seen.extend_from_slice(&buf[..n]);
                if seen.windows(4).any(|w| w == b"\r\n\r\n") {
                    // read declared body too
                    let text = String::from_utf8_lossy(&seen).to_string();
                    let head_end = text.find("\r\n\r\n").unwrap() + 4;
                    let len = text
                        .lines()
                        .find_map(|l| l.to_lowercase().strip_prefix("content-length:").map(|v| v.trim().parse::<usize>().unwrap()))
                        .unwrap_or(0);
                    if seen.len() >= head_end + len {
                        break;
                    }
                }
            }
            s.write_all(response).unwrap();
            String::from_utf8_lossy(&seen).into_owned()
        });
        (port, h)
    }

    #[test]
    fn custom_methods_and_chunked_bodies() {
        let (port, srv) = serve(b"HTTP/1.1 207 Multi-Status\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n6;ext=1\r\n world\r\n0\r\n\r\n");
        let http = Http::new("127.0.0.1", port, false).unwrap();
        let r = http
            .request("PROPFIND", "/a%20b", &[("Depth", "1".to_string())], Body::Bytes(b"<x/>"))
            .unwrap();
        assert_eq!(r.status, 207);
        assert_eq!(r.text(1024).unwrap(), "hello world");
        let sent = srv.join().unwrap();
        assert!(sent.starts_with("PROPFIND /a%20b HTTP/1.1\r\n"), "{sent}");
        assert!(sent.contains("Depth: 1\r\n") && sent.contains("Content-Length: 4\r\n") && sent.ends_with("<x/>"));
    }

    #[test]
    fn content_length_and_streamed_upload() {
        let (port, srv) = serve(b"HTTP/1.1 201 Created\r\nContent-Length: 0\r\n\r\n");
        let http = Http::new("127.0.0.1", port, false).unwrap();
        let mut data = io::Cursor::new(vec![1u8; 100_000]);
        let r = http.request("PUT", "/f", &[], Body::Reader(&mut data, 100_000)).unwrap();
        assert_eq!(r.status, 201);
        assert!(r.text(10).unwrap().is_empty());
        assert!(srv.join().unwrap().contains("Content-Length: 100000\r\n"));
    }

    #[test]
    fn short_bodies_are_reported_not_hidden() {
        let (port, _srv) = serve(b"HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nabc");
        let http = Http::new("127.0.0.1", port, false).unwrap();
        let r = http.request("GET", "/", &[], Body::Empty).unwrap();
        assert!(r.text(100).is_err());
    }
}
