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

    // ---- jobs (copy / move / delete / scan) ----
    /** Starts a background job in Rust. [sources] are newline-joined, escaped paths. Returns a job id. */
    external fun startOp(kind: Int, sources: String, destDir: String, conflict: Int): Long

    /** Snapshot of a job, decoded by [EngineCodec.parseOpPoll]. */
    external fun pollOp(id: Long): String

    /** Starts an incremental recursive search. [extensions] is comma separated, without dots. */
    external fun startSearch(root: String, query: String, extensions: String, includeHidden: Boolean): Long

    /** Drains new search hits, decoded by [EngineCodec.parseSearchPoll]. */
    external fun pollSearch(id: Long): String

    external fun cancelJob(id: Long)

    external fun releaseJob(id: Long)

    /** Renames within the same folder, never replacing anything. Returns the new path. */
    external fun renamePath(path: String, newName: String): String

    /** Creates one folder. Returns its path. */
    external fun createFolder(parent: String, name: String): String
}
