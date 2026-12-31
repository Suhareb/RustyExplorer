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
    external fun startOp(
        kind: Int,
        sources: String,
        destDir: String,
        conflict: Int,
        level: Int,
        only: String,
    ): Long

    /** Snapshot of a job, decoded by [EngineCodec.parseOpPoll]. */
    external fun pollOp(id: Long): String

    /** Starts an incremental recursive search. [extensions] is comma separated, without dots. */
    external fun startSearch(
        root: String,
        query: String,
        extensions: String,
        includeHidden: Boolean,
        minSize: Long,
        maxSize: Long,
        afterMillis: Long,
        beforeMillis: Long,
    ): Long

    /** Drains new search hits, decoded by [EngineCodec.parseSearchPoll]. */
    external fun pollSearch(id: Long): String

    external fun cancelJob(id: Long)

    external fun releaseJob(id: Long)

    /** Renames within the same folder, never replacing anything. Returns the new path. */
    external fun renamePath(path: String, newName: String): String

    /** Creates one folder. Returns its path. */
    external fun createFolder(parent: String, name: String): String

    // ---- archives, duplicates, analyzer, bulk rename ----
    /** Entries of an archive, decoded by [EngineCodec.parseArchiveList]. */
    external fun listArchive(path: String): String

    external fun startDupes(roots: String, minSize: Long, includeHidden: Boolean): Long

    external fun pollDupes(id: Long): String

    external fun startAnalyze(root: String): Long

    external fun pollAnalyze(id: Long): String

    /** New names (escaped, newline separated) for [paths] under [template]. */
    external fun bulkPreview(paths: String, template: String, start: Long): String

    /** Renames all or none. Returns the new paths (escaped, newline separated). */
    external fun bulkRename(paths: String, template: String, start: Long): String

    // ---- network storage (profile = escaped, tab-separated connection string) ----
    external fun netList(profile: String, path: String): String

    external fun netMkdir(profile: String, path: String)

    external fun netRename(profile: String, from: String, to: String)

    /** Closes cached browsing connections (call after a password or host key changes). */
    external fun netForget()

    /** Starts a background upload; poll it with [pollOp]. Returns -1 if it could not start. */
    external fun netStartUpload(profile: String, sources: String, destDir: String, conflict: Int): Long

    external fun netStartDownload(profile: String, sources: String, destDir: String, conflict: Int): Long

    external fun netStartDelete(profile: String, paths: String): Long
}
