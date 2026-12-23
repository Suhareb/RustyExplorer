package com.suhareb.rustyexplorer.shizuku

import android.os.ParcelFileDescriptor
import com.suhareb.rustyexplorer.core.filesystem.EngineCodec
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

/** Runs in Shizuku's process (shell or root). Started by [ShizukuManager] through bindUserService. */
class FileService() : IFileService.Stub() {
    private val jobs = ConcurrentHashMap<Long, ShellCtl>()
    private val nextId = AtomicLong(1)

    private fun guarded(block: () -> Any): String = try {
        "OK\t${block()}"
    } catch (e: Exception) {
        "ERR\t${e.message ?: e.javaClass.simpleName}"
    }

    override fun destroy() {
        exitProcess(0)
    }

    override fun info(): String = guarded { "uid=${android.os.Process.myUid()}" }

    override fun list(path: String): String = guarded { ShellOps.encodeList(File(path)) }

    override fun startOp(kind: Int, sources: String, destDir: String, conflict: Int): String = guarded {
        val list = sources.split('\n').filter { it.isNotEmpty() }.map { EngineCodec.unescape(it) }
        val ctl = ShellCtl()
        val id = nextId.getAndIncrement()
        jobs[id] = ctl
        Thread(null, { ShellOps.run(kind, list, destDir, conflict, ctl) }, "rusty-shell-op", 8L * 1024 * 1024).start()
        id
    }

    override fun pollOp(id: Long): String = guarded { jobs[id]?.poll() ?: throw IllegalStateException("unknown job") }

    override fun cancel(id: Long) {
        jobs[id]?.cancelled = true
    }

    override fun release(id: Long) {
        jobs.remove(id)?.cancelled = true
    }

    override fun rename(path: String, newName: String): String = guarded { ShellOps.rename(path, newName) }

    override fun createFolder(parent: String, name: String): String = guarded { ShellOps.createFolder(parent, name) }

    override fun openRead(path: String): ParcelFileDescriptor? = try {
        ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)
    } catch (e: Exception) {
        null
    }
}
