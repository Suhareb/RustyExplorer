# Rusty Explorer

A native Android file manager with a Rust filesystem engine and a Kotlin / Jetpack Compose UI.
Visual direction: a compact, desktop-style file manager (neutral surfaces, one rust accent, dense rows,
breadcrumb bar) adapted for touch. License: MIT.

**Status: Phase 1 (foundation).** Everything listed under "What works" is implemented; everything
else in the roadmap is not, and the app has no buttons for it.

## What works (Phase 1)

- Rust engine (`rust-engine/`) called from Kotlin over JNI:
  - directory listing (folders first, symlinks reported and never followed)
  - streaming SHA-256 of a file
  - atomic file copy (temp file, fsync, rename; refuses to overwrite unless told to; cleans up on failure)
- Storage abstraction (`core/storage`): `StorageProvider` with
  - **Direct** provider: real paths, handled by Rust
  - **SAF** provider: folders the user grants through the system picker (listing only for now)
  - **Shizuku** provider: placeholder that reports itself unavailable until Phase 4
- UI: dark/light theme, breadcrumb navigation, dense file list, back navigation, file details
  dialog with a Rust-computed SHA-256 (direct paths only), empty/error/loading states.
- No permissions requested. The app browses its own storage and any folder you grant.

Not yet implemented: tabs, grid view, copy/move/delete UI, search, previews, archives, analyzer,
duplicate finder, Shizuku, network storage, transfers, dynamic colour, Material 3 Expressive components.
The theme currently uses stable Material 3 APIs with restrained shapes and compact typography.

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
  feature/browser       view model and screen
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
| tempfile (Rust dev-dependency) | MIT / Apache-2.0 |
