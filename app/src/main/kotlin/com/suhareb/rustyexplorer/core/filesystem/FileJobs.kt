package com.suhareb.rustyexplorer.core.filesystem

import com.suhareb.rustyexplorer.core.network.NetId
import com.suhareb.rustyexplorer.core.network.ProfileStore
import com.suhareb.rustyexplorer.core.storage.isRestrictedPath
import com.suhareb.rustyexplorer.shizuku.IFileService
import com.suhareb.rustyexplorer.shizuku.SHIZUKU_NEEDED
import com.suhareb.rustyexplorer.shizuku.ShizukuManager
import com.suhareb.rustyexplorer.shizuku.unwrapShizuku
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/** Where file operations run: the Rust engine, or Shizuku's privileged process for restricted folders. */
interface FileBackend {
    fun startOp(kind: Int, sources: String, destDir: String, conflict: Int, level: Int, only: String): Long
    fun pollOp(id: Long): String
    fun cancelJob(id: Long)
    fun releaseJob(id: Long)
    fun renamePath(path: String, newName: String): String
    fun createFolder(parent: String, name: String): String
}

object RustBackend : FileBackend {
    override fun startOp(kind: Int, sources: String, destDir: String, conflict: Int, level: Int, only: String) =
        RustEngine.startOp(kind, sources, destDir, conflict, level, only)

    override fun pollOp(id: Long) = RustEngine.pollOp(id)
    override fun cancelJob(id: Long) = RustEngine.cancelJob(id)
    override fun releaseJob(id: Long) = RustEngine.releaseJob(id)
    override fun renamePath(path: String, newName: String) = RustEngine.renamePath(path, newName)
    override fun createFolder(parent: String, name: String) = RustEngine.createFolder(parent, name)
}

class ShizukuBackend(private val svc: IFileService) : FileBackend {
    override fun startOp(kind: Int, sources: String, destDir: String, conflict: Int, level: Int, only: String): Long =
        unwrapShizuku(svc.startOp(kind, sources, destDir, conflict)).trim().toLong()

    override fun pollOp(id: Long): String = unwrapShizuku(svc.pollOp(id))
    override fun cancelJob(id: Long) = svc.cancel(id)
    override fun releaseJob(id: Long) = svc.release(id)
    override fun renamePath(path: String, newName: String): String = unwrapShizuku(svc.rename(path, newName))
    override fun createFolder(parent: String, name: String): String = unwrapShizuku(svc.createFolder(parent, name))
}

/** Rename and new-folder on network servers; copying and deleting there go through the transfer jobs instead. */
object NetBackend : FileBackend {
    private fun wire(id: String): String {
        val pid = NetId.profileOf(id) ?: throw IOException("Unknown connection")
        val profile = ProfileStore.find(pid) ?: throw IOException("This connection was deleted")
        return ProfileStore.wire(profile)
    }

    override fun startOp(kind: Int, sources: String, destDir: String, conflict: Int, level: Int, only: String): Long =
        throw IOException("This operation isn't available on network locations")

    override fun pollOp(id: Long): String = throw IOException("Unknown job")
    override fun cancelJob(id: Long) = Unit
    override fun releaseJob(id: Long) = Unit

    override fun renamePath(path: String, newName: String): String {
        val parent = NetId.parentOf(path)
        val target = NetId.child(parent, newName)
        RustEngine.netRename(wire(path), NetId.pathOf(path), NetId.pathOf(target))
        return target
    }

    override fun createFolder(parent: String, name: String): String {
        RustEngine.netMkdir(wire(parent), NetId.pathOf(NetId.child(parent, name)))
        return NetId.child(parent, name)
    }
}

/** Rust for normal paths; Shizuku for Android/data and Android/obb, or an error explaining why not. */
fun backendFor(paths: List<String>): FileBackend {
    if (paths.any { NetId.isNet(it) }) return NetBackend
    if (paths.none { it.isNotBlank() && isRestrictedPath(it) }) return RustBackend
    val svc = ShizukuManager.service() ?: throw IOException(SHIZUKU_NEEDED)
    return ShizukuBackend(svc)
}

/** Handle to a running job. Collecting [progress] releases the job when it ends. */
class FileJob internal constructor(private val id: Long, private val backend: FileBackend) {
    fun cancel() {
        runCatching { backend.cancelJob(id) }
    }

    /** Emits snapshots about every 100 ms until the job finishes (the last one has `finished = true`). */
    fun progress(): Flow<OpProgress> = flow {
        try {
            while (true) {
                val p = EngineCodec.parseOpPoll(backend.pollOp(id))
                emit(p)
                if (p.finished) break
                delay(100)
            }
        } finally {
            runCatching { backend.cancelJob(id) }
            runCatching { backend.releaseJob(id) }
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
        val backend = backendFor(sources + destDir)
        FileJob(
            backend.startOp(kind.code, EngineCodec.joinPaths(sources), destDir, policy.code, level, EngineCodec.joinPaths(only)),
            backend,
        )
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
        withContext(Dispatchers.IO) { runCatching { backendFor(listOf(path)).renamePath(path, newName) } }

    suspend fun createFolder(parent: String, name: String): Result<String> =
        withContext(Dispatchers.IO) { runCatching { backendFor(listOf(parent)).createFolder(parent, name) } }
}
