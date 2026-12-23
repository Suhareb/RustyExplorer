package com.suhareb.rustyexplorer.core.filesystem

import com.suhareb.rustyexplorer.core.storage.StorageEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

enum class OpKind(val code: Int) { COPY(0), MOVE(1), DELETE(2), SCAN(3), EXTRACT(4), ZIP(5) }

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

data class ArchiveItem(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val compressed: Long,
    val modifiedMillis: Long,
)

data class CategoryStat(val name: String, val files: Long, val bytes: Long)

data class AnalyzeBatch(val done: Boolean, val stats: List<CategoryStat>)

data class DupeGroup(val size: Long, val hash: String, val paths: List<String>)

data class DupeBatch(
    val done: Boolean,
    val scanned: Long,
    /** 0 = listing files, 1 = hashing candidates. */
    val phase: Int,
    val groupsFound: Long,
    val wastedBytes: Long,
    val groups: List<DupeGroup>,
)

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
        /** ZIP compression level: 0 stores, 1..9 deflates. */
        level: Int = 6,
        /** For EXTRACT: archive entries to extract; empty means everything. */
        only: List<String> = emptyList(),
    ): FileJob = withContext(Dispatchers.IO) {
        FileJob(RustEngine.startOp(kind.code, EngineCodec.joinPaths(sources), destDir, policy.code, level, EngineCodec.joinPaths(only)))
    }

    /** Streams search hits as Rust finds them; ends after the walk completes. Cancelling the collector cancels the search. */
    fun search(
        root: String,
        query: String,
        extensions: Set<String>,
        includeHidden: Boolean,
        minSize: Long = -1,
        maxSize: Long = -1,
        afterMillis: Long = -1,
        beforeMillis: Long = -1,
    ): Flow<SearchBatch> = jobFlow(
        start = {
            RustEngine.startSearch(
                root, query, extensions.joinToString(","), includeHidden, minSize, maxSize, afterMillis, beforeMillis,
            )
        },
        poll = { RustEngine.pollSearch(it) },
        parse = EngineCodec::parseSearchPoll,
        isDone = { it.done },
        intervalMs = 120,
    )

    fun dupes(roots: List<String>, minSize: Long, includeHidden: Boolean): Flow<DupeBatch> = jobFlow(
        start = { RustEngine.startDupes(EngineCodec.joinPaths(roots), minSize, includeHidden) },
        poll = { RustEngine.pollDupes(it) },
        parse = EngineCodec::parseDupePoll,
        isDone = { it.done },
        intervalMs = 250,
    )

    fun analyze(root: String): Flow<AnalyzeBatch> = jobFlow(
        start = { RustEngine.startAnalyze(root) },
        poll = { RustEngine.pollAnalyze(it) },
        parse = EngineCodec::parseAnalyzePoll,
        isDone = { it.done },
        intervalMs = 300,
    )

    private fun <T> jobFlow(
        start: () -> Long,
        poll: (Long) -> String,
        parse: (String) -> T,
        isDone: (T) -> Boolean,
        intervalMs: Long,
    ): Flow<T> = flow {
        val id = start()
        try {
            while (true) {
                val b = parse(poll(id))
                emit(b)
                if (isDone(b)) break
                delay(intervalMs)
            }
        } finally {
            runCatching { RustEngine.cancelJob(id) }
            runCatching { RustEngine.releaseJob(id) }
        }
    }.flowOn(Dispatchers.IO)

    suspend fun listArchive(path: String): Result<List<ArchiveItem>> =
        withContext(Dispatchers.IO) { runCatching { EngineCodec.parseArchiveList(RustEngine.listArchive(path)) } }

    suspend fun bulkPreview(paths: List<String>, template: String, start: Long): Result<List<String>> =
        withContext(Dispatchers.IO) {
            runCatching {
                RustEngine.bulkPreview(EngineCodec.joinPaths(paths), template, start)
                    .split('\n').map { EngineCodec.unescape(it) }
            }
        }

    suspend fun bulkRename(paths: List<String>, template: String, start: Long): Result<List<String>> =
        withContext(Dispatchers.IO) {
            runCatching {
                RustEngine.bulkRename(EngineCodec.joinPaths(paths), template, start)
                    .split('\n').map { EngineCodec.unescape(it) }
            }
        }

    suspend fun rename(path: String, newName: String): Result<String> =
        withContext(Dispatchers.IO) { runCatching { RustEngine.renamePath(path, newName) } }

    suspend fun createFolder(parent: String, name: String): Result<String> =
        withContext(Dispatchers.IO) { runCatching { RustEngine.createFolder(parent, name) } }
}
