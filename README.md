# Rusty Explorer

A native Android file manager with a Rust filesystem engine and a Kotlin / Jetpack Compose UI.
Visual direction: a compact, desktop-style file manager (neutral surfaces, one rust accent, dense rows,
breadcrumb bar) adapted for touch. License: MIT.

<p align="center"><img src="assets/icon.png" width="96" alt="Rusty Explorer icon"></p>

**Status: Phase 3 (advanced file management).** Everything listed under "What works" is implemented; everything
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
- **Layout:** navigation drawer on phones, permanent sidebar from 840 dp wide.
- **Storage providers:** Direct (Rust, needs "All files access") and SAF (read-only browsing of a folder you grant).
  The Shizuku provider is a placeholder until Phase 4.

Not yet implemented: dual-pane and a side preview panel on tablets, trash/undo, file operations inside SAF folders,
Shizuku, network storage, transfers, settings screen, dynamic colour, Material 3 Expressive components.

## Permissions

"All files access" (`MANAGE_EXTERNAL_STORAGE`; classic storage permissions on Android 10 and older) is requested
only when you tap **Grant access** on Home. Without it you can still browse folders you grant through the system
picker. No network permission is requested.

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

## Shizuku

Not implemented yet. Planned for Phase 4, using the official Shizuku API. It will be optional,
and it will not claim access to other apps' private `/data/data` directories.

## Third-party libraries

| Library | License |
|---|---|
| AndroidX / Jetpack Compose / Material 3 | Apache-2.0 |
| Kotlin, kotlinx.coroutines | Apache-2.0 |
| jni (Rust crate) | MIT / Apache-2.0 |
| sha2 (Rust crate) | MIT / Apache-2.0 |
| AndroidX DataStore | Apache-2.0 |
| zip, tar, flate2, sevenz-rust (Rust crates, pure Rust) | MIT / Apache-2.0 |
| tempfile (Rust dev-dependency) | MIT / Apache-2.0 |
