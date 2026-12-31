# Rusty Explorer

A native Android file manager with a Rust filesystem engine and a Kotlin / Jetpack Compose UI.
Visual direction: a compact, desktop-style file manager (neutral surfaces, one rust accent, dense rows,
breadcrumb bar) adapted for touch. License: MIT.

<p align="center"><img src="assets/icon.png" width="96" alt="Rusty Explorer icon"></p>

**Status: Phase 5 (network storage and transfers), on top of Shizuku and self-update.** Everything listed under "What works" is implemented; everything
else in the roadmap is not, and the app has no buttons for it.

## What works

- **Rust engine** (`rust-engine/`, called over JNI): directory listing, streaming SHA-256, atomic copy,
  and background jobs with progress and cancellation for copy, move, delete and folder scan.
  Search is incremental and cancellable. Nothing is overwritten unless you choose Replace; a move across
  volumes deletes the original only after every item was copied; folders can't be copied into themselves;
  symlinks are never followed.
- **Home:** storage overview per volume, Downloads, category shortcuts (images, videos, audio, documents,
  archives, found by extension with the Rust search), favourites, recent files.
- **Browse:** multiple tabs with their own folder history, breadcrumbs, list and grid layouts (three tile sizes),
  sort by name/date/size/type (ascending or descending, folders first optional), hidden-file toggle,
  long-press multi-select, copy / cut / paste, delete (permanent, with confirmation), rename, new folder,
  share, properties (folder size is counted in Rust; SHA-256 on demand), conflict dialog, progress dialog with Cancel,
  favourites, per-folder recursive search with debounce.
- **Recent:** files opened from the app.
- **Opening files:** archives open in the built-in archive browser; images, video, audio, PDFs and text/code/JSON open in
  the built-in previewer (pinch-zoom images, page-by-page PDF, play/seek audio, video controls, 512 KB text window with
  JSON pretty-printing); anything else opens in another app through a FileProvider. Image and video thumbnails appear in
  list and grid with a bounded loader and memory-capped cache.
- **Archives:** browse ZIP, TAR, TAR.GZ/TGZ, GZ and 7z with folder navigation and size/ratio info; extract everything or
  selected entries into a new folder next to the archive; create ZIP files with Store/Fast/Normal/Best compression.
  Extraction rejects absolute paths and `..`, skips links inside archives, and writes through temp files.
  RAR is not supported (its decoder is a non-free C library).
- **Search:** name, extension/type, size and modified-date filters, with the existing sort options, incremental results
  and cancellation.
- **Storage analysis:** per-volume usage plus a per-category breakdown computed in Rust; tap a category to list its files.
- **Duplicate finder:** groups by size, then a 64 KiB prefix hash, then full SHA-256. It only reports; you choose what to delete,
  and the app refuses to delete every copy of a file.
- **Bulk rename:** templates with `{n}`, `{n:3}`, `{name}`, `{ext}`, a live preview, collision checks, all-or-nothing apply.
- **Shizuku (optional):** browse and manage `Android/data` and `Android/obb` (copy, move, rename, delete, new folder, open files).
  Settings shows whether Shizuku is installed, running, authorised and connected, with setup steps and what is available.
  It uses the official Shizuku API and a user service that runs the file operations in Shizuku's process. It handles Shizuku
  stopping or the permission being revoked, and it does not offer other apps' private `/data/data` folders (those need root).
  Archives, search and hashing are not available inside restricted folders yet.
- **Self-update:** checks the latest GitHub release (automatically at most twice a day, or on demand), downloads the APK over HTTPS,
  verifies it is this app, newer, and signed with the same key, then hands it to Android's installer, which asks you to confirm.
- **Network storage:** SMB (2/3), SFTP, FTP and WebDAV (HTTP or HTTPS), all implemented in the Rust engine.
  Browse servers in tabs like local folders; make folders, rename and delete there; open files (downloaded to the cache first).
  Copy in one tab and paste in the other to **upload or download whole folders**, keeping the structure, with Replace / Keep both / Skip,
  or choose **As ZIP** to compress local items and upload one archive. A "move" deletes the originals only after the whole transfer succeeded.
  Passwords are encrypted with an Android Keystore key. SFTP checks the server's key: the first connection shows its fingerprint for you to
  approve, and a changed key is flagged as a possible attack.
- **Transfers screen:** active, queued, paused, finished and failed transfers with progress, speed, time left, pause / resume / cancel / retry.
  They run in a foreground service with a notification, at most two at a time, and survive the app being killed (interrupted ones come back Paused).
  Partial files are kept so a transfer continues where it stopped: downloads on every protocol, uploads on SFTP, SMB and FTP (WebDAV uploads restart).
- **Layout:** navigation drawer on phones, permanent sidebar from 840 dp wide.
- **Storage providers:** Direct (Rust, needs "All files access"), SAF (read-only browsing of a folder you grant) and Shizuku.

Not yet implemented: dual-pane and a side preview panel on tablets, trash/undo, file operations inside SAF folders,
FTPS (encrypted FTP), key-based SFTP login, copying directly between two servers, search/ZIP/hashing on servers, theme settings,
dynamic colour, Material 3 Expressive components. Plain FTP and HTTP WebDAV are not encrypted and the app says so when you add them.

How the network code was checked: the Rust clients are tested against real servers (pyftpdlib, an asyncssh SFTP server, WsgiDAV, and Samba) for
listing, folder upload and download, conflict policies, resume, rename, delete, cancel and wrong-password handling. HTTPS for WebDAV and SMB against Windows
servers were not exercised. Run them yourself with `RUSTY_NET_TESTS=1 cargo test` once servers are listening on the ports used in `rust-engine/tests/net_servers.rs`.

## Permissions

"All files access" (`MANAGE_EXTERNAL_STORAGE`; classic storage permissions on Android 10 and older) is requested
only when you tap **Grant access** on Home. Without it you can still browse folders you grant through the system
picker. The network permission is used only for the update check and download.

## Build

Requirements: JDK 17, Android SDK (platform 36, build-tools 36.0.0), NDK `27.2.12479018`,
Rust (stable) with targets `aarch64-linux-android armv7-linux-androideabi x86_64-linux-android`,
and `cargo install cargo-ndk`.

```
export ANDROID_HOME=/path/to/sdk
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/27.2.12479018
(cd rust-engine && cargo test)
./gradlew testDebugUnitTest assembleDebug
```

Gradle runs `cargoNdkBuild` before every build; it compiles the Rust crate for arm64-v8a, armeabi-v7a
and x86_64 into `app/build/rustJniLibs`, which is packaged into the APK as `lib/<abi>/librusty_engine.so`.

## GitHub Actions

`.github/workflows/android-build.yml` runs on every push, pull request and manually. It installs the JDK,
Android SDK + NDK, Rust + Android targets and cargo-ndk, runs `cargo test`, runs the Kotlin unit tests,
builds the debug APK, checks that all three `.so` files are inside it, and uploads
**`RustyExplorer-debug-apk`**. A signed release job runs only on manual dispatch and only if you add the secrets
`RUSTY_KEYSTORE_BASE64`, `RUSTY_KEYSTORE_PASSWORD`, `RUSTY_KEY_ALIAS`, `RUSTY_KEY_PASSWORD`.
No keystore is committed.

## Layout

```
app/                    Android app (single module for now)
  core/filesystem       RustEngine (JNI) + listing codec
  core/storage          StorageProvider, Direct, SAF, Shizuku placeholder
  data                  preferences (DataStore), storage volumes, access check
  feature/browser       view model, screens (Home, Browse, Recent), dialogs
  ui/theme              theme
rust-engine/            Rust crate (cdylib + rlib), unit-tested on the host
```

The spec's multi-module split is deferred until there is enough code to justify it.

## Releases and self-update

The in-app updater installs the latest **GitHub release**, and Android only accepts an update signed with the same key as the
installed app. So releases must be signed with one fixed key. One-time setup:

```
keytool -genkeypair -v -keystore rusty.jks -alias rusty -keyalg RSA -keysize 4096 -validity 36500
base64 -w0 rusty.jks        # copy the output
```

Add four repository secrets (Settings, Secrets and variables, Actions): `RUSTY_KEYSTORE_BASE64` (that output),
`RUSTY_KEYSTORE_PASSWORD`, `RUSTY_KEY_ALIAS` (`rusty` above) and `RUSTY_KEY_PASSWORD`. Keep `rusty.jks` somewhere safe and never commit it:
if it is lost, installed copies can no longer be updated.

After that, every push to `main` or `master` builds a signed APK and publishes release `v0.4.<run number>`; the app finds it through
the GitHub API (the repository must be public). The repository name is taken from the CI build automatically; for local builds set it in
Settings. Debug APKs from CI are signed with a throwaway key and can't update in place: install the first signed release once
(uninstall the debug build first), and updates work from then on.

## Shizuku

Optional. Install and start [Shizuku](https://shizuku.rikka.app/), then open Settings in the app and grant permission.
Files created in `Android/data` through Shizuku belong to Shizuku's user (adb shell or root), so the owning app may not be able to change them.

## Third-party libraries

| Library | License |
|---|---|
| AndroidX / Jetpack Compose / Material 3 | Apache-2.0 |
| Kotlin, kotlinx.coroutines | Apache-2.0 |
| jni (Rust crate) | MIT / Apache-2.0 |
| sha2 (Rust crate) | MIT / Apache-2.0 |
| AndroidX DataStore | Apache-2.0 |
| Shizuku API and provider | Apache-2.0 |
| zip, tar, flate2, sevenz-rust (Rust crates, pure Rust) | MIT / Apache-2.0 |
| suppaftp, russh, russh-sftp, smb, rustls, tokio, quick-xml, webpki-roots (Rust crates) | MIT / Apache-2.0 (webpki-roots: CDLA-Permissive-2.0 / MPL-2.0) |
| tempfile (Rust dev-dependency) | MIT / Apache-2.0 |
