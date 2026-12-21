package com.suhareb.rustyexplorer.core.filesystem

/**
 * Kotlin face of the Rust engine (`rust-engine/`). Only the Rust-side logic touches the
 * filesystem; failures surface as [java.io.IOException]. All calls block, so callers must
 * use a background dispatcher.
 */
object RustEngine {
    init {
        System.loadLibrary("rusty_engine")
    }

    /** Engine crate version. */
    external fun version(): String

    /** Raw listing in the format decoded by [EngineCodec.decode]. */
    external fun listDirectory(path: String): String

    /** Lowercase hex SHA-256 of a file, streamed. */
    external fun sha256File(path: String): String

    /** Atomic copy (temp file + fsync + rename). Returns bytes copied. */
    external fun copyFile(src: String, dst: String, overwrite: Boolean): Long
}
