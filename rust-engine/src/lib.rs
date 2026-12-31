//! Rusty Explorer filesystem engine.
//!
//! Pure-Rust logic lives in [`fs`] and [`hash`] and is unit-tested on the host.
//! The [`bridge`] module exposes it to Kotlin over JNI.
//! The engine only handles real filesystem paths; content URIs and
//! file descriptors are handled by the Kotlin storage providers.

pub mod analyze;
pub mod archive;
pub mod bulk;
pub mod dupes;
pub mod fs;
pub mod hash;
pub mod jobs;
pub mod net;
pub mod ops;
pub mod search;

// Compiled on every target so host `cargo test` also type-checks the JNI bridge.
mod bridge;

/// Engine version, reported to the UI.
pub const VERSION: &str = env!("CARGO_PKG_VERSION");
