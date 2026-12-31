//! WebDAV over HTTP(S) with `ureq` (rustls + built-in root certificates) and `quick-xml` for PROPFIND answers.
//! The profile's `share` field is the server-side base path (for example `/remote.php/dav/files/me`).

use std::io::{self, Read, Write};

use quick_xml::events::Event;
use quick_xml::Reader;

use super::http::{Body, Http, Response};
use super::{norm, other, Profile, Remote, Scheme, Stat};
use crate::fs::{Entry, Kind};

pub struct WebDav {
    http: Http,
    base_path: String,
    auth: Option<String>,
    /// `scheme://host[:port]`, used to build absolute `Destination` headers.
    origin: String,
}

const PROPFIND_BODY: &str = r#"<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>"#;

fn b64(input: &[u8]) -> String {
    const T: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::new();
    for c in input.chunks(3) {
        let n = (c[0] as u32) << 16 | (*c.get(1).unwrap_or(&0) as u32) << 8 | *c.get(2).unwrap_or(&0) as u32;
        out.push(T[(n >> 18) as usize & 63] as char);
        out.push(T[(n >> 12) as usize & 63] as char);
        out.push(if c.len() > 1 { T[(n >> 6) as usize & 63] as char } else { '=' });
        out.push(if c.len() > 2 { T[n as usize & 63] as char } else { '=' });
    }
    out
}

/// Percent-encodes everything except unreserved characters and `/`.
fn encode_path(p: &str) -> String {
    let mut out = String::new();
    for b in p.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' | b'/' => out.push(b as char),
            _ => out.push_str(&format!("%{:02X}", b)),
        }
    }
    out
}

fn decode_path(p: &str) -> String {
    let b = p.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' && i + 2 < b.len() + 0 && i + 2 <= b.len() - 1 {
            if let Ok(v) = u8::from_str_radix(&p[i + 1..i + 3], 16) {
                out.push(v);
                i += 3;
                continue;
            }
        }
        out.push(b[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// RFC 1123 date such as `Tue, 15 Nov 1994 08:12:31 GMT` to milliseconds since the epoch.
fn parse_http_date(s: &str) -> i64 {
    let parts: Vec<&str> = s.split_whitespace().collect();
    if parts.len() < 5 {
        return 0;
    }
    let day: i64 = parts[1].parse().unwrap_or(1);
    let month = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"]
        .iter()
        .position(|m| m.eq_ignore_ascii_case(parts[2]))
        .map(|i| i as i64 + 1)
        .unwrap_or(1);
    let year: i64 = parts[3].parse().unwrap_or(1970);
    let hms: Vec<i64> = parts[4].split(':').map(|x| x.parse().unwrap_or(0)).collect();
    if hms.len() < 3 {
        return 0;
    }
    // days from civil (Howard Hinnant's algorithm)
    let y = if month <= 2 { year - 1 } else { year };
    let era = y.div_euclid(400);
    let yoe = y - era * 400;
    let mp = (month + 9) % 12;
    let doy = (153 * mp + 2) / 5 + day - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    let days = era * 146097 + doe - 719468;
    ((days * 24 + hms[0]) * 60 + hms[1]) * 60_000 + hms[2] * 1000
}

#[derive(Default, Debug, PartialEq)]
struct Item {
    href: String,
    is_dir: bool,
    size: u64,
    modified_ms: i64,
}

fn resolve_ref(r: &str) -> String {
    match r {
        "amp" => "&".into(),
        "lt" => "<".into(),
        "gt" => ">".into(),
        "quot" => "\"".into(),
        "apos" => "'".into(),
        n if n.starts_with("#x") => u32::from_str_radix(&n[2..], 16).ok().and_then(char::from_u32).map(String::from).unwrap_or_default(),
        n if n.starts_with('#') => n[1..].parse::<u32>().ok().and_then(char::from_u32).map(String::from).unwrap_or_default(),
        _ => String::new(),
    }
}

fn lname(e: &quick_xml::events::BytesStart<'_>) -> String {
    let local = e.local_name();
    let n: &str = local.as_ref();
    n.to_lowercase()
}

fn parse_multistatus(xml: &str) -> io::Result<Vec<Item>> {
    let mut reader = Reader::from_str(xml);
    let mut items = Vec::new();
    let mut cur: Option<Item> = None;
    let mut field = String::new();
    let mut text = String::new();
    loop {
        match reader.read_event().map_err(|e| other(format!("bad server answer: {e}")))? {
            Event::Start(e) => {
                let name = lname(&e);
                text.clear();
                match name.as_str() {
                    "response" => cur = Some(Item::default()),
                    "collection" => {
                        if let Some(c) = cur.as_mut() {
                            c.is_dir = true;
                        }
                    }
                    _ => field = name,
                }
            }
            Event::Empty(e) => {
                if lname(&e) == "collection" {
                    if let Some(c) = cur.as_mut() {
                        c.is_dir = true;
                    }
                }
            }
            Event::Text(t) => text.push_str(&t.xml10_content()),
            Event::GeneralRef(r) => text.push_str(&resolve_ref(&r.into_inner())),
            Event::End(e) => {
                let local = e.local_name();
                let name = AsRef::<str>::as_ref(&local).to_lowercase();
                let value = text.trim().to_string();
                if let (Some(c), false) = (cur.as_mut(), value.is_empty()) {
                    match field.as_str() {
                        "href" if name == "href" => c.href = value,
                        "getcontentlength" if name == "getcontentlength" => c.size = value.parse().unwrap_or(0),
                        "getlastmodified" if name == "getlastmodified" => c.modified_ms = parse_http_date(&value),
                        _ => {}
                    }
                }
                if name == "response" {
                    if let Some(c) = cur.take() {
                        items.push(c);
                    }
                }
                text.clear();
                field.clear();
            }
            Event::Eof => break,
            _ => {}
        }
    }
    Ok(items)
}

impl WebDav {
    pub fn connect(p: &Profile) -> io::Result<WebDav> {
        let https = p.scheme == Scheme::Davs;
        let auth = if p.user.is_empty() && p.pass.is_empty() {
            None
        } else {
            Some(format!("Basic {}", b64(format!("{}:{}", p.user, p.pass).as_bytes())))
        };
        let base_path = {
            let b = norm(&p.share);
            if b == "/" { String::new() } else { b }
        };
        let mut d = WebDav {
            http: Http::new(&p.host, p.port, https)?,
            base_path,
            auth,
            origin: format!("{}://{}:{}", if https { "https" } else { "http" }, p.host, p.port),
        };
        // Log in now so a wrong password is reported at connect time, not on the first listing.
        let (status, _) = d.propfind_raw("/", 0)?;
        match status {
            200..=299 => Ok(d),
            401 | 403 => Err(other("login failed: wrong user name or password")),
            404 => Err(other("the server has no such WebDAV folder; check the base path")),
            s => Err(other(format!("the server answered with status {s}"))),
        }
    }

    fn enc(&self, path: &str) -> String {
        encode_path(&format!("{}{}", self.base_path, norm(path)))
    }

    fn send(&self, method: &str, path: &str, extra: &[(&str, String)], body: Body<'_>) -> io::Result<Response> {
        let mut headers: Vec<(&str, String)> = extra.to_vec();
        if let Some(a) = &self.auth {
            headers.push(("Authorization", a.clone()));
        }
        self.http.request(method, &self.enc(path), &headers, body)
    }

    fn status_err(status: u16, what: &str) -> io::Error {
        match status {
            401 | 403 => io::Error::new(io::ErrorKind::PermissionDenied, format!("{what}: permission denied")),
            404 => io::Error::new(io::ErrorKind::NotFound, format!("{what}: not found")),
            405 | 409 | 412 => other(format!("{what}: refused by the server (status {status})")),
            507 => other(format!("{what}: the server is out of space")),
            s => other(format!("{what}: the server answered with status {s}")),
        }
    }

    fn propfind_raw(&mut self, path: &str, depth: u8) -> io::Result<(u16, String)> {
        let resp = self.send(
            "PROPFIND",
            path,
            &[("Depth", depth.to_string()), ("Content-Type", "application/xml".to_string())],
            Body::Bytes(PROPFIND_BODY.as_bytes()),
        )?;
        let status = resp.status;
        Ok((status, resp.text(64 * 1024 * 1024)?))
    }

    fn items(&mut self, path: &str, depth: u8) -> io::Result<Option<Vec<Item>>> {
        let (status, body) = self.propfind_raw(path, depth)?;
        match status {
            207 | 200 => Ok(Some(parse_multistatus(&body)?)),
            404 => Ok(None),
            s => Err(Self::status_err(s, path)),
        }
    }

    /// Path of an `href` relative to the base path, decoded and normalized.
    fn rel(&self, href: &str) -> String {
        let path = match href.find("://") {
            Some(i) => href[i + 3..].find('/').map(|j| &href[i + 3 + j..]).unwrap_or("/"),
            None => href,
        };
        let decoded = norm(&decode_path(path));
        match decoded.strip_prefix(self.base_path.as_str()) {
            Some(r) if !self.base_path.is_empty() => norm(r),
            _ => decoded,
        }
    }

    fn delete(&mut self, path: &str) -> io::Result<()> {
        let resp = self.send("DELETE", path, &[], Body::Empty)?;
        match resp.status {
            200 | 202 | 204 => Ok(()),
            s => Err(Self::status_err(s, path)),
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

impl Remote for WebDav {
    fn list(&mut self, path: &str) -> io::Result<Vec<Entry>> {
        let me = norm(path);
        let items = self
            .items(path, 1)?
            .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "folder not found"))?;
        let mut out: Vec<Entry> = items
            .into_iter()
            .filter_map(|it| {
                let rel = self.rel(&it.href);
                if rel == me {
                    return None;
                }
                let name = rel.rsplit('/').next().unwrap_or("").to_string();
                if name.is_empty() {
                    return None;
                }
                Some(Entry {
                    name,
                    kind: if it.is_dir { Kind::Dir } else { Kind::File },
                    size: if it.is_dir { 0 } else { it.size },
                    modified_ms: it.modified_ms,
                })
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
        Ok(self
            .items(path, 0)?
            .and_then(|v| v.into_iter().next())
            .map(|it| Stat { is_dir: it.is_dir, size: if it.is_dir { 0 } else { it.size } }))
    }

    fn download(
        &mut self,
        path: &str,
        offset: u64,
        sink: &mut dyn Write,
        progress: &mut dyn FnMut(u64) -> bool,
    ) -> io::Result<()> {
        let mut extra = Vec::new();
        if offset > 0 {
            extra.push(("Range", format!("bytes={offset}-")));
        }
        let mut resp = self.send("GET", path, &extra, Body::Empty)?;
        if !(resp.status == 200 || resp.status == 206) {
            return Err(Self::status_err(resp.status, path));
        }
        if offset > 0 && resp.status == 200 {
            // The server ignored the Range header: skip what we already have.
            io::copy(&mut (&mut resp).take(offset), &mut io::sink())?;
        }
        let mut buf = vec![0u8; 64 * 1024];
        loop {
            let n = resp.read(&mut buf)?;
            if n == 0 {
                return Ok(());
            }
            sink.write_all(&buf[..n])?;
            if !progress(n as u64) {
                return Err(io::Error::new(io::ErrorKind::Interrupted, "cancelled"));
            }
        }
    }

    fn upload(
        &mut self,
        path: &str,
        _offset: u64,
        reader: &mut dyn Read,
        total: u64,
        progress: &mut dyn FnMut(u64) -> bool,
    ) -> io::Result<()> {
        let mut counting = CountingReader { inner: reader, progress };
        let resp = self.send("PUT", path, &[], Body::Reader(&mut counting, total))?;
        match resp.status {
            200 | 201 | 204 => Ok(()),
            s => Err(Self::status_err(s, path)),
        }
    }

    fn mkdir(&mut self, path: &str) -> io::Result<()> {
        let resp = self.send("MKCOL", path, &[], Body::Empty)?;
        match resp.status {
            200 | 201 => Ok(()),
            405 => Err(other(format!("{path}: already exists"))),
            s => Err(Self::status_err(s, path)),
        }
    }

    fn rename(&mut self, from: &str, to: &str) -> io::Result<()> {
        let dest = format!("{}{}", self.origin, self.enc(to));
        let resp = self.send("MOVE", from, &[("Destination", dest), ("Overwrite", "F".to_string())], Body::Empty)?;
        match resp.status {
            200 | 201 | 204 => Ok(()),
            412 => Err(other(format!("{to}: already exists"))),
            s => Err(Self::status_err(s, from)),
        }
    }

    fn remove_file(&mut self, path: &str) -> io::Result<()> {
        self.delete(path)
    }

    fn remove_dir(&mut self, path: &str) -> io::Result<()> {
        self.delete(path)
    }

    fn uses_temp_upload(&self) -> bool {
        false
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn base64_matches_known_vectors() {
        assert_eq!(b64(b"user:pass"), "dXNlcjpwYXNz");
        assert_eq!(b64(b"a"), "YQ==");
        assert_eq!(b64(b"ab"), "YWI=");
        assert_eq!(b64(b""), "");
    }

    #[test]
    fn path_encoding_roundtrip() {
        assert_eq!(encode_path("/a b/ü.txt"), "/a%20b/%C3%BC.txt");
        assert_eq!(decode_path("/a%20b/%C3%BC.txt"), "/a b/ü.txt");
        assert_eq!(decode_path("100%"), "100%");
    }

    #[test]
    fn http_dates() {
        assert_eq!(parse_http_date("Tue, 15 Nov 1994 08:12:31 GMT"), 784887151000);
        assert_eq!(parse_http_date("Thu, 01 Jan 1970 00:00:00 GMT"), 0);
        assert_eq!(parse_http_date("garbage"), 0);
    }

    #[test]
    fn multistatus_parsing() {
        let xml = r#"<?xml version="1.0"?><D:multistatus xmlns:D="DAV:">
          <D:response><D:href>/dav/</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat></D:response>
          <D:response><D:href>/dav/a%20b&amp;c.txt</D:href><D:propstat><D:prop><D:resourcetype/><D:getcontentlength>42</D:getcontentlength>
            <D:getlastmodified>Thu, 01 Jan 1970 00:00:10 GMT</D:getlastmodified></D:prop></D:propstat></D:response></D:multistatus>"#;
        let items = parse_multistatus(xml).unwrap();
        assert_eq!(items.len(), 2);
        assert!(items[0].is_dir);
        assert_eq!(items[1].href, "/dav/a%20b&c.txt");
        assert_eq!((items[1].size, items[1].modified_ms, items[1].is_dir), (42, 10_000, false));
    }
}
