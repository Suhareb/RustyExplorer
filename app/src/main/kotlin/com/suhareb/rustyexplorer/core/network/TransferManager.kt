package com.suhareb.rustyexplorer.core.network

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.suhareb.rustyexplorer.core.filesystem.ConflictPolicy
import com.suhareb.rustyexplorer.core.filesystem.EngineCodec
import com.suhareb.rustyexplorer.core.filesystem.FileJob
import com.suhareb.rustyexplorer.core.filesystem.FileJobs
import com.suhareb.rustyexplorer.core.filesystem.OpKind
import com.suhareb.rustyexplorer.core.filesystem.OpProgress
import com.suhareb.rustyexplorer.core.filesystem.RustBackend
import com.suhareb.rustyexplorer.core.filesystem.RustEngine
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Queue of uploads and downloads. At most two run at once. The queue is saved to disk; after the app is killed,
 * unfinished transfers come back as Paused and continue from their partial files when resumed (where the
 * protocol supports it).
 */
object TransferManager {
    private enum class Action { PAUSE, CANCEL }

    private lateinit var appContext: Context
    private lateinit var file: File
    private var started = false
    private var nextId = 1L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val gate = Semaphore(2)
    private val running = ConcurrentHashMap<Long, FileJob>()
    private val requested = ConcurrentHashMap<Long, Action>()
    private var lastPersist = 0L

    private val _items = MutableStateFlow<List<TransferItem>>(emptyList())
    val items: StateFlow<List<TransferItem>> = _items.asStateFlow()

    fun init(context: Context) {
        if (started) return
        started = true
        appContext = context.applicationContext
        file = File(appContext.filesDir, "transfers.json")
        _items.value = load()
        nextId = (_items.value.maxOfOrNull { it.id } ?: 0L) + 1
    }

    // ---- commands ------------------------------------------------------------------------

    fun enqueue(item: TransferItem): Long {
        val id = nextId++
        _items.update { it + item.copy(id = id, state = TransferState.QUEUED) }
        persist(force = true)
        launchRun(id)
        return id
    }

    fun pause(id: Long) {
        val item = get(id) ?: return
        when (item.state) {
            TransferState.RUNNING -> {
                requested[id] = Action.PAUSE
                running[id]?.cancel()
            }
            TransferState.QUEUED -> set(id) { it.copy(state = TransferState.PAUSED, message = "Paused") }
            else -> Unit
        }
        persist(force = true)
    }

    fun resume(id: Long) {
        val item = get(id) ?: return
        if (item.state == TransferState.PAUSED || item.state == TransferState.FAILED || item.state == TransferState.CANCELLED) {
            set(id) { it.copy(state = TransferState.QUEUED, message = null, errors = emptyList()) }
            persist(force = true)
            launchRun(id)
        }
    }

    fun cancel(id: Long) {
        val item = get(id) ?: return
        when (item.state) {
            TransferState.RUNNING -> {
                requested[id] = Action.CANCEL
                running[id]?.cancel()
            }
            TransferState.QUEUED, TransferState.PAUSED -> set(id) { it.copy(state = TransferState.CANCELLED, message = "Cancelled") }
            else -> Unit
        }
        persist(force = true)
    }

    fun remove(id: Long) {
        if (get(id)?.isActive == true) return
        _items.update { l -> l.filterNot { it.id == id } }
        persist(force = true)
    }

    fun clearFinished() {
        _items.update { l -> l.filterNot { it.isFinished } }
        persist(force = true)
    }

    // ---- running -------------------------------------------------------------------------

    private fun get(id: Long) = _items.value.firstOrNull { it.id == id }

    private fun set(id: Long, f: (TransferItem) -> TransferItem) {
        _items.update { l -> l.map { if (it.id == id) f(it) else it } }
    }

    private fun launchRun(id: Long) {
        scope.launch { gate.withPermit { runItem(id) } }
    }

    private suspend fun runItem(id: Long) {
        val item = get(id) ?: return
        if (item.state != TransferState.QUEUED) return
        set(id) { it.copy(state = TransferState.RUNNING, message = null, errors = emptyList(), bytesPerSecond = 0, etaSeconds = -1) }
        ensureService()
        var tempZip: File? = null
        try {
            val profile = ProfileStore.find(item.profileId) ?: throw IOException("This connection was deleted")
            val wire = ProfileStore.wire(profile)
            var sources = item.sources

            if (item.kind == TransferKind.UPLOAD && item.zipName != null) {
                set(id) { it.copy(message = "Compressing…") }
                val dir = File(appContext.cacheDir, "upload").apply { mkdirs() }
                val zip = File(dir, item.zipName)
                tempZip = zip
                val zipJob = FileJobs.start(OpKind.ZIP, item.sources, zip.path, ConflictPolicy.REPLACE, level = 6)
                running[id] = zipJob
                var zipResult = OpProgress()
                zipJob.progress().collect { p ->
                    zipResult = p
                    set(id) { it.copy(bytesDone = p.bytesDone, bytesTotal = p.bytesTotal, current = p.current) }
                }
                running.remove(id)
                if (requested.containsKey(id) || zipResult.cancelled) {
                    finishRequested(id)
                    return
                }
                if (zipResult.errors.isNotEmpty()) throw IOException(zipResult.errors.first())
                sources = listOf(zip.path)
                set(id) { it.copy(message = null, bytesDone = 0, bytesTotal = 0) }
            }

            val joined = EngineCodec.joinPaths(sources)
            val jobId = withContext(Dispatchers.IO) {
                when (item.kind) {
                    TransferKind.UPLOAD -> RustEngine.netStartUpload(wire, joined, item.destDir, item.policy.code)
                    TransferKind.DOWNLOAD -> RustEngine.netStartDownload(wire, joined, item.destDir, item.policy.code)
                }
            }
            if (jobId < 0) throw IOException("Could not start the transfer")
            val job = FileJob(jobId, RustBackend)
            running[id] = job

            var last = OpProgress()
            var tickAt = System.currentTimeMillis()
            var tickBytes = 0L
            var speed = 0.0
            job.progress().collect { p ->
                last = p
                val now = System.currentTimeMillis()
                if (now - tickAt >= 1000) {
                    val inst = (p.bytesDone - tickBytes) * 1000.0 / (now - tickAt)
                    speed = if (speed == 0.0) inst else speed * 0.6 + inst * 0.4
                    tickAt = now
                    tickBytes = p.bytesDone
                }
                val remaining = p.bytesTotal - p.bytesDone
                val eta = if (speed > 1 && remaining > 0) (remaining / speed).toLong() else -1L
                set(id) {
                    it.copy(
                        bytesDone = p.bytesDone, bytesTotal = p.bytesTotal, bytesPerSecond = speed.toLong(),
                        etaSeconds = eta, current = p.current, skipped = p.skipped,
                    )
                }
                persist(force = false)
            }
            running.remove(id)

            when {
                requested.containsKey(id) || last.cancelled -> finishRequested(id)
                last.errors.isNotEmpty() -> set(id) {
                    it.copy(state = TransferState.FAILED, errors = last.errors, message = last.errors.first(), bytesPerSecond = 0, etaSeconds = -1)
                }
                else -> {
                    set(id) { it.copy(state = TransferState.DONE, bytesPerSecond = 0, etaSeconds = -1, message = null) }
                    if (item.deleteSourcesAfter) deleteSources(item, wire)
                }
            }
        } catch (e: CancellationException) {
            running.remove(id)
            throw e
        } catch (e: Exception) {
            running.remove(id)
            set(id) { it.copy(state = TransferState.FAILED, message = e.message ?: e.toString(), bytesPerSecond = 0, etaSeconds = -1) }
        } finally {
            requested.remove(id)
            tempZip?.delete()
            persist(force = true)
        }
    }

    private fun finishRequested(id: Long) {
        when (requested.remove(id)) {
            Action.CANCEL -> set(id) { it.copy(state = TransferState.CANCELLED, message = "Cancelled", bytesPerSecond = 0, etaSeconds = -1) }
            else -> set(id) { it.copy(state = TransferState.PAUSED, message = "Paused", bytesPerSecond = 0, etaSeconds = -1) }
        }
    }

    /** For a "move": remove the originals only after the whole transfer succeeded. */
    private suspend fun deleteSources(item: TransferItem, wire: String) {
        try {
            val job = if (item.kind == TransferKind.UPLOAD) {
                FileJobs.start(OpKind.DELETE, item.sources, "", ConflictPolicy.SKIP)
            } else {
                val id = withContext(Dispatchers.IO) { RustEngine.netStartDelete(wire, EngineCodec.joinPaths(item.sources)) }
                if (id < 0) throw IOException("Could not start deleting the originals")
                FileJob(id, RustBackend)
            }
            var last = OpProgress()
            job.progress().collect { last = it }
            if (last.errors.isNotEmpty()) {
                set(item.id) { it.copy(message = "Transferred, but the originals could not be deleted: ${last.errors.first()}") }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            set(item.id) { it.copy(message = "Transferred, but the originals could not be deleted: ${e.message}") }
        }
    }

    private fun ensureService() {
        runCatching {
            ContextCompat.startForegroundService(appContext, Intent(appContext, TransferService::class.java))
        }
    }

    // ---- persistence ---------------------------------------------------------------------

    private fun persist(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastPersist < 3000) return
        lastPersist = now
        val arr = JSONArray()
        for (t in _items.value) {
            arr.put(
                JSONObject()
                    .put("id", t.id).put("kind", t.kind.name).put("profileId", t.profileId).put("profileName", t.profileName)
                    .put("sources", JSONArray(t.sources)).put("destDir", t.destDir).put("label", t.label)
                    .put("policy", t.policy.name).put("deleteAfter", t.deleteSourcesAfter).put("zipName", t.zipName ?: "")
                    .put("state", t.state.name).put("done", t.bytesDone).put("total", t.bytesTotal)
                    .put("message", t.message ?: "").put("errors", JSONArray(t.errors.take(20)))
            )
        }
        runCatching {
            val tmp = File(file.parentFile, "transfers.json.tmp")
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(file)) file.writeText(arr.toString())
        }
    }

    private fun load(): List<TransferItem> = runCatching {
        if (!file.exists()) return emptyList()
        val arr = JSONArray(file.readText())
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val saved = TransferState.valueOf(o.getString("state"))
            val state = if (saved == TransferState.RUNNING || saved == TransferState.QUEUED) TransferState.PAUSED else saved
            val sources = o.getJSONArray("sources").let { a -> (0 until a.length()).map { a.getString(it) } }
            val errors = o.optJSONArray("errors")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
            TransferItem(
                id = o.getLong("id"),
                kind = TransferKind.valueOf(o.getString("kind")),
                profileId = o.getString("profileId"),
                profileName = o.optString("profileName"),
                sources = sources,
                destDir = o.getString("destDir"),
                label = o.optString("label"),
                policy = ConflictPolicy.valueOf(o.optString("policy", "SKIP")),
                deleteSourcesAfter = o.optBoolean("deleteAfter"),
                zipName = o.optString("zipName").ifEmpty { null },
                state = state,
                bytesDone = o.optLong("done"),
                bytesTotal = o.optLong("total"),
                message = if (saved != state) "Interrupted. Resume to continue." else o.optString("message").ifEmpty { null },
                errors = errors,
            )
        }
    }.getOrDefault(emptyList())
}
