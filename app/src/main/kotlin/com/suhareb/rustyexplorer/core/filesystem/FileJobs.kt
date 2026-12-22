package com.suhareb.rustyexplorer.core.filesystem

import com.suhareb.rustyexplorer.core.storage.StorageEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

enum class OpKind(val code: Int) { COPY(0), MOVE(1), DELETE(2), SCAN(3) }

enum class ConflictPolicy(val code: Int) { SKIP(0), REPLACE(1), KEEP_BOTH(2) }

data class OpProgress(
    val finished: Boolean = false,
    val cancelled: Boolean = false,
    val bytesDone: Long = 0,
    val bytesTotal: Long = 0,
    val files: Long = 0,
    val dirs: Long = 0,
    val skipped: Long = 0,
    val current: String = "",
    val errors: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
) {
    /** 0..1 when the total is known, otherwise null (indeterminate). */
    val fraction: Float?
        get() = if (bytesTotal > 0) (bytesDone.toDouble() / bytesTotal).coerceIn(0.0, 1.0).toFloat() else null
}

data class SearchBatch(val hits: List<StorageEntry>, val done: Boolean, val scanned: Long)

/** Handle to a running Rust job. Collecting [progress] releases the job when it ends. */
class FileJob internal constructor(private val id: Long) {
    fun cancel() {
        runCatching { RustEngine.cancelJob(id) }
    }

    /** Emits snapshots about every 100 ms until the job finishes (the last one has `finished = true`). */
    fun progress(): Flow<OpProgress> = flow {
        try {
            while (true) {
                val p = EngineCodec.parseOpPoll(RustEngine.pollOp(id))
                emit(p)
                if (p.finished) break
                delay(100)
            }
        } finally {
            runCatching { RustEngine.cancelJob(id) }
            runCatching { RustEngine.releaseJob(id) }
        }
    }.flowOn(Dispatchers.IO)
}

object FileJobs {
    suspend fun start(
        kind: OpKind,
        sources: List<String>,
        destDir: String,
        policy: ConflictPolicy = ConflictPolicy.SKIP,
    ): FileJob = withContext(Dispatchers.IO) {
        FileJob(RustEngine.startOp(kind.code, EngineCodec.joinPaths(sources), destDir, policy.code))
    }

    /** Streams search hits as Rust finds them; ends after the walk completes. Cancelling the collector cancels the search. */
    fun search(root: String, query: String, extensions: Set<String>, includeHidden: Boolean): Flow<SearchBatch> = flow {
        val id = RustEngine.startSearch(root, query, extensions.joinToString(","), includeHidden)
        try {
            while (true) {
                val b = EngineCodec.parseSearchPoll(RustEngine.pollSearch(id))
                emit(b)
                if (b.done) break
                delay(120)
            }
        } finally {
            runCatching { RustEngine.cancelJob(id) }
            runCatching { RustEngine.releaseJob(id) }
        }
    }.flowOn(Dispatchers.IO)

    suspend fun rename(path: String, newName: String): Result<String> =
        withContext(Dispatchers.IO) { runCatching { RustEngine.renamePath(path, newName) } }

    suspend fun createFolder(parent: String, name: String): Result<String> =
        withContext(Dispatchers.IO) { runCatching { RustEngine.createFolder(parent, name) } }
}
