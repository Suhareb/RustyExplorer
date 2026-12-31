//! Integration tests against real FTP / SFTP / WebDAV / SMB servers. They only run when RUSTY_NET_TESTS is set
//! (the servers are started by a helper script), so a plain `cargo test` stays offline.

use std::fs;
use std::path::Path;
use std::sync::Arc;

use rusty_engine::fs::Kind;
use rusty_engine::net::{self, Profile, Scheme};
use rusty_engine::ops::{Conflict, OpCtl};

fn enabled() -> bool {
    std::env::var("RUSTY_NET_TESTS").is_ok()
}

fn profile(scheme: Scheme, port: u16, share: &str) -> Profile {
    Profile {
        scheme,
        host: "127.0.0.1".into(),
        port,
        user: "user".into(),
        pass: "pass".into(),
        share: share.into(),
        host_key: String::new(),
    }
}

fn names(p: &Profile, dir: &str) -> Vec<String> {
    let mut v: Vec<String> = net::with_conn(p, |r| r.list(dir)).unwrap().into_iter().map(|e| e.name).collect();
    v.sort();
    v
}

fn make_local(root: &Path) {
    fs::create_dir_all(root.join("up/sub")).unwrap();
    fs::write(root.join("up/a.txt"), b"alpha").unwrap();
    fs::write(root.join("up/sub/b.bin"), vec![7u8; 200_000]).unwrap();
}

fn upload(p: &Profile, sources: &[&Path], dest: &str, c: Conflict) -> Arc<OpCtl> {
    let ctl = Arc::new(OpCtl::new());
    let src: Vec<_> = sources.iter().map(|s| s.to_path_buf()).collect();
    net::upload_job(p, &src, dest, c, &ctl);
    ctl
}

fn download(p: &Profile, sources: &[&str], dest: &Path, c: Conflict) -> Arc<OpCtl> {
    let ctl = Arc::new(OpCtl::new());
    let src: Vec<String> = sources.iter().map(|s| s.to_string()).collect();
    net::download_job(p, &src, dest, c, &ctl);
    ctl
}

fn exercise(p: Profile, can_resume: bool) {
    let tmp = tempfile::tempdir().unwrap();
    let t = tmp.path();

    // listing and reading
    let root = names(&p, "/");
    assert!(root.contains(&"docs".to_string()), "root listing: {root:?}");
    let docs = net::with_conn(&p, |r| r.list("/docs")).unwrap();
    let hello = docs.iter().find(|e| e.name == "hello.txt").expect("hello.txt");
    assert_eq!(hello.kind, Kind::File);
    assert!(hello.size > 5);
    let st = net::with_conn(&p, |r| r.stat("/docs/hello.txt")).unwrap().unwrap();
    assert!(!st.is_dir);
    assert!(net::with_conn(&p, |r| r.stat("/docs/nope")).unwrap().is_none());
    assert!(net::with_conn(&p, |r| r.stat("/docs")).unwrap().unwrap().is_dir);

    // folder upload keeps the structure
    make_local(t);
    let ctl = upload(&p, &[&t.join("up")], "/", Conflict::Skip);
    assert_eq!(ctl.error_count(), 0, "{}", ctl.encode_poll());
    assert_eq!(names(&p, "/up"), ["a.txt", "sub"]);
    assert_eq!(names(&p, "/up/sub"), ["b.bin"]);
    assert_eq!(ctl.files(), 2);
    assert_eq!(ctl.bytes_done(), 200_005);

    // folder download round-trips byte for byte
    let dl = t.join("dl");
    fs::create_dir(&dl).unwrap();
    let ctl = download(&p, &["/up"], &dl, Conflict::Skip);
    assert_eq!(ctl.error_count(), 0, "{}", ctl.encode_poll());
    assert_eq!(fs::read(dl.join("up/a.txt")).unwrap(), b"alpha");
    assert_eq!(fs::read(dl.join("up/sub/b.bin")).unwrap(), vec![7u8; 200_000]);
    assert!(!dl.join("up/.a.txt.rusty-part").exists());

    // conflicts are never silent
    fs::write(t.join("up/a.txt"), b"CHANGED").unwrap();
    let ctl = upload(&p, &[&t.join("up/a.txt")], "/up", Conflict::Skip);
    assert_eq!(ctl.skipped(), 1);
    let d2 = t.join("d2");
    fs::create_dir(&d2).unwrap();
    download(&p, &["/up/a.txt"], &d2, Conflict::Skip);
    assert_eq!(fs::read(d2.join("a.txt")).unwrap(), b"alpha", "skip must keep the remote file");
    upload(&p, &[&t.join("up/a.txt")], "/up", Conflict::KeepBoth);
    assert!(names(&p, "/up").contains(&"a (1).txt".to_string()), "{:?}", names(&p, "/up"));
    upload(&p, &[&t.join("up/a.txt")], "/up", Conflict::Replace);
    let d3 = t.join("d3");
    fs::create_dir(&d3).unwrap();
    download(&p, &["/up/a.txt"], &d3, Conflict::Skip);
    assert_eq!(fs::read(d3.join("a.txt")).unwrap(), b"CHANGED");

    // mkdir, rename, delete
    net::with_conn(&p, |r| r.mkdir("/made")).unwrap();
    net::with_conn(&p, |r| r.rename("/made", "/renamed")).unwrap();
    assert!(names(&p, "/").contains(&"renamed".to_string()));
    net::with_conn(&p, |r| r.remove_dir("/renamed")).unwrap();
    let ctl = Arc::new(OpCtl::new());
    net::delete_job(&p, &["/up".to_string()], &ctl);
    assert_eq!(ctl.error_count(), 0, "{}", ctl.encode_poll());
    assert!(!names(&p, "/").contains(&"up".to_string()));

    // resume: a partial temp file on the receiving side is continued, not restarted
    let big: Vec<u8> = (0..3_000_000u32).map(|i| (i % 251) as u8).collect();
    fs::write(t.join("big.bin"), &big).unwrap();
    if can_resume {
        net::with_conn(&p, |r| {
            let mut head = std::io::Cursor::new(big[..1_000_000].to_vec());
            r.upload("/.big.bin.rusty-part", 0, &mut head, 3_000_000, &mut |_| true)
        })
        .unwrap();
    }
    let ctl = upload(&p, &[&t.join("big.bin")], "/", Conflict::Replace);
    assert_eq!(ctl.error_count(), 0, "{}", ctl.encode_poll());
    let d4 = t.join("d4");
    fs::create_dir(&d4).unwrap();
    fs::write(d4.join(".big.bin.rusty-part"), &big[..1_500_000]).unwrap();
    let ctl = download(&p, &["/big.bin"], &d4, Conflict::Replace);
    assert_eq!(ctl.error_count(), 0, "{}", ctl.encode_poll());
    assert_eq!(fs::read(d4.join("big.bin")).unwrap(), big, "resumed download must match");
    assert_eq!(ctl.bytes_done(), 3_000_000);
    let ctl = Arc::new(OpCtl::new());
    net::delete_job(&p, &["/big.bin".to_string()], &ctl);
    assert_eq!(ctl.error_count(), 0);

    // a cancelled job transfers nothing
    let ctl = Arc::new(OpCtl::new());
    ctl.cancel();
    net::upload_job(&p, &[t.join("big.bin")], "/", Conflict::Replace, &ctl);
    assert!(!names(&p, "/").contains(&"big.bin".to_string()));

    // wrong password is a clean error that does not leak the password
    let mut bad = p.clone();
    bad.pass = "wrong-secret-xyz".into();
    net::forget_all();
    let err = match net::connect(&bad) {
        Ok(_) => panic!("login with a wrong password must fail"),
        Err(e) => e.to_string(),
    };
    assert!(!err.contains("wrong-secret-xyz"), "error leaked the password: {err}");
}

#[test]
fn ftp() {
    if !enabled() {
        return;
    }
    exercise(profile(Scheme::Ftp, 2121, ""), true);
}

#[test]
fn sftp() {
    if !enabled() {
        return;
    }
    let mut p = profile(Scheme::Sftp, 2222, "");
    // First contact: the key is refused and its fingerprint reported, so the app can ask the user.
    let fp = match net::connect(&p) {
        Ok(_) => panic!("an unknown host key must be refused"),
        Err(e) => e.to_string(),
    };
    assert!(fp.starts_with("HOSTKEY_UNKNOWN:SHA256:"), "{fp}");
    let fp = fp.trim_start_matches("HOSTKEY_UNKNOWN:").to_string();
    // A different key than the trusted one is reported as changed.
    p.host_key = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA".into();
    let changed = net::connect(&p).err().map(|e| e.to_string()).unwrap_or_default();
    assert!(changed.starts_with("HOSTKEY_CHANGED:"), "{changed}");
    // Once trusted, everything works.
    p.host_key = fp;
    exercise(p, true);
}

#[test]
fn webdav() {
    if !enabled() {
        return;
    }
    exercise(profile(Scheme::Dav, 8080, ""), false);
}

#[test]
fn smb() {
    if !enabled() {
        return;
    }
    let mut p = profile(Scheme::Smb, 4455, "share");
    p.user = "smbuser".into(); // a real Samba server, with a real account
    exercise(p, true);
}
