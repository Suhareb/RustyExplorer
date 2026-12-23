package com.suhareb.rustyexplorer.shizuku

import com.suhareb.rustyexplorer.core.filesystem.EngineCodec
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong

/**
 * File operations that run inside the Shizuku user-service process (shell or root identity).
 * Same rules as the Rust engine: nothing is overwritten unless asked, folders can't go into themselves,
 * symlinks are never followed, copies go through a temp file, and a move that falls back to
 * copy-then-delete keeps the source unless every item was copied.
 * It speaks the same poll format, so the app decodes it with the same code.
 */
class ShellCtl {
    @Volatile var cancelled = false
    @Volatile var finished = false
    @Volatile var current = ""
    val bytesDone = AtomicLong()
    val bytesTotal = AtomicLong()
    val files = AtomicLong()
    val dirs = AtomicLong()
    val skipped = AtomicLong()
    private val errors = ArrayList<String>()
    private val warnings = ArrayList<String>()

    fun err(m: String) = synchronized(errors) { if (errors.size < 200) errors += m }
    fun warn(m: String) = synchronized(warnings) { if (warnings.size < 200) warnings += m }
    fun problems(): Int = synchronized(errors) { errors.size } + synchronized(warnings) { warnings.size }
    fun errorCount(): Int = synchronized(errors) { errors.size }
    fun check() {
        if (cancelled) throw CancelledException()
    }

    fun poll(): String {
        val sb = StringBuilder()
        sb.append("H\t").append(if (finished) 1 else 0).append('\t').append(if (cancelled) 1 else 0).append('\t')
            .append(bytesDone.get()).append('\t').append(bytesTotal.get()).append('\t').append(files.get()).append('\t')
            .append(dirs.get()).append('\t').append(skipped.get()).append('\t').append(EngineCodec.escape(current)).append('\n')
        synchronized(errors) { errors.forEach { sb.append("E\t").append(EngineCodec.escape(it)).append('\n') } }
        synchronized(warnings) { warnings.forEach { sb.append("W\t").append(EngineCodec.escape(it)).append('\n') } }
        return sb.toString()
    }
}

class CancelledException : IOException("cancelled")

object ShellOps {
    const val SKIP = 0
    const val REPLACE = 1
    const val KEEP_BOTH = 2
    const val COPY = 0
    const val MOVE = 1
    const val DELETE = 2
    const val SCAN = 3

    private val NOFOLLOW = arrayOf(LinkOption.NOFOLLOW_LINKS)

    private fun isLink(f: File) = Files.isSymbolicLink(f.toPath())
    private fun existsNoFollow(f: File) = Files.exists(f.toPath(), *NOFOLLOW)
    private fun isRealDir(f: File) = f.isDirectory && !isLink(f)

    fun validateName(name: String) {
        if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\u0000' in name || name.toByteArray().size > 255) {
            throw IOException("invalid file name")
        }
    }

    /** `name \t kind \t size \t modifiedMs` per line, names escaped (same format as the Rust engine). */
    fun encodeList(dir: File): String {
        val kids = dir.listFiles() ?: throw IOException("Cannot read ${dir.path}")
        val sb = StringBuilder()
        for (k in kids) {
            val kind = when {
                isLink(k) -> 'l'
                k.isDirectory -> 'd'
                else -> 'f'
            }
            sb.append(EngineCodec.escape(k.name)).append('\t').append(kind).append('\t')
                .append(if (kind == 'f') k.length() else 0L).append('\t').append(k.lastModified()).append('\n')
        }
        return sb.toString()
    }

    fun rename(path: String, newName: String): String {
        validateName(newName)
        val src = File(path)
        val parent = src.parentFile ?: throw IOException("path has no parent")
        val target = File(parent, newName)
        if (existsNoFollow(target) && target.canonicalPath != src.canonicalPath) {
            throw IOException("an item with that name already exists")
        }
        Files.move(src.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return target.path
    }

    fun createFolder(parent: String, name: String): String {
        validateName(name)
        val t = File(parent, name)
        if (existsNoFollow(t)) throw IOException("an item with that name already exists")
        if (!t.mkdir()) throw IOException("could not create the folder")
        return t.path
    }

    fun uniqueFile(dir: File, name: String, isDir: Boolean): File {
        val dot = name.lastIndexOf('.')
        val hasExt = !isDir && dot > 0
        val stem = if (hasExt) name.substring(0, dot) else name
        val ext = if (hasExt) name.substring(dot) else ""
        for (n in 1..10_000) {
            val f = File(dir, "$stem ($n)$ext")
            if (!existsNoFollow(f)) return f
        }
        return File(dir, "$stem (copy)$ext")
    }

    private fun isInside(dir: File, ancestor: File): Boolean =
        dir.canonicalFile.toPath().startsWith(ancestor.canonicalFile.toPath())

    private fun sameFile(a: File, b: File) = runCatching { a.canonicalPath == b.canonicalPath }.getOrDefault(false)

    private fun eachChild(dir: File, ctl: ShellCtl, f: (File) -> Unit) {
        val kids = dir.listFiles() ?: throw IOException("Cannot read ${dir.path}")
        for (k in kids) {
            ctl.check()
            try {
                f(k)
            } catch (e: CancelledException) {
                throw e
            } catch (e: Exception) {
                ctl.err("${k.path}: ${e.message}")
            }
        }
    }

    private fun treeSize(root: File, ctl: ShellCtl): Long {
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.add(root)
        while (stack.isNotEmpty() && !ctl.cancelled) {
            val f = stack.removeLast()
            if (isLink(f)) continue
            if (f.isDirectory) f.listFiles()?.let { stack.addAll(it) } else if (f.isFile) total += f.length()
        }
        return total
    }

    private fun copyFile(src: File, target: File, overwrite: Boolean, ctl: ShellCtl) {
        if (existsNoFollow(target)) {
            if (!overwrite) throw IOException("destination already exists")
            if (sameFile(src, target)) throw IOException("source and destination are the same file")
            if (target.isDirectory) throw IOException("destination is a directory")
        }
        val parent = target.parentFile ?: throw IOException("bad destination")
        val tmp = File(parent, ".${target.name}.rusty-part")
        ctl.current = src.path
        try {
            src.inputStream().use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        ctl.check()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        ctl.bytesDone.addAndGet(n.toLong())
                    }
                }
            }
            tmp.setLastModified(src.lastModified())
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            ctl.files.incrementAndGet()
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun copyItem(src: File, dstDir: File, conflict: Int, ctl: ShellCtl) {
        ctl.check()
        if (isLink(src)) {
            ctl.warn("Skipped symbolic link: ${src.path}")
            return
        }
        var target = File(dstDir, src.name)
        val exists = existsNoFollow(target)
        if (src.isDirectory) {
            if (isInside(dstDir, src)) throw IOException("cannot copy a folder into itself")
            if (exists) {
                if (isRealDir(target) && conflict != KEEP_BOTH) {
                    // merge into the existing folder
                } else when (conflict) {
                    KEEP_BOTH -> {
                        target = uniqueFile(dstDir, src.name, true)
                        if (!target.mkdir()) throw IOException("could not create ${target.name}")
                    }
                    SKIP -> {
                        ctl.skipped.incrementAndGet()
                        return
                    }
                    else -> throw IOException("a file with this name already exists")
                }
            } else if (!target.mkdir()) {
                throw IOException("could not create ${target.name}")
            }
            ctl.dirs.incrementAndGet()
            val t = target
            eachChild(src, ctl) { copyItem(it, t, conflict, ctl) }
            return
        }
        var overwrite = false
        if (exists) {
            when (conflict) {
                SKIP -> {
                    ctl.skipped.incrementAndGet()
                    return
                }
                KEEP_BOTH -> target = uniqueFile(dstDir, src.name, false)
                else -> {
                    if (target.isDirectory) throw IOException("a folder with this name already exists")
                    overwrite = true
                }
            }
        }
        copyFile(src, target, overwrite, ctl)
    }

    private fun deleteQuiet(f: File) {
        if (isRealDir(f)) f.listFiles()?.forEach { deleteQuiet(it) }
        f.delete()
    }

    private fun moveByCopy(src: File, target: File, ctl: ShellCtl) {
        val before = ctl.problems()
        if (isRealDir(src)) {
            if (!target.exists() && !target.mkdirs()) throw IOException("could not create ${target.name}")
            eachChild(src, ctl) { copyItem(it, target, REPLACE, ctl) }
        } else {
            copyFile(src, target, true, ctl)
        }
        if (ctl.problems() > before) throw IOException("some items could not be copied, so the original was kept")
        deleteQuiet(src)
    }

    private fun moveItem(src: File, dstDir: File, conflict: Int, ctl: ShellCtl) {
        ctl.check()
        val srcIsDir = isRealDir(src)
        if (srcIsDir && isInside(dstDir, src)) throw IOException("cannot move a folder into itself")
        var target = File(dstDir, src.name)
        if (existsNoFollow(target)) {
            if (sameFile(src, target)) {
                ctl.warn("${src.name} is already in that folder")
                return
            }
            when (conflict) {
                SKIP -> {
                    ctl.skipped.incrementAndGet()
                    return
                }
                KEEP_BOTH -> target = uniqueFile(dstDir, src.name, srcIsDir)
                else -> {
                    val targetIsDir = isRealDir(target)
                    if (srcIsDir && targetIsDir) {
                        val t = target
                        eachChild(src, ctl) { moveItem(it, t, REPLACE, ctl) }
                        src.delete()
                        ctl.dirs.incrementAndGet()
                        return
                    }
                    if (srcIsDir != targetIsDir) throw IOException("an item of a different type already exists")
                }
            }
        }
        ctl.current = src.path
        val size = if (srcIsDir) 0L else src.length()
        try {
            Files.move(src.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            moveByCopy(src, target, ctl)
            return
        }
        if (srcIsDir) {
            ctl.dirs.incrementAndGet()
        } else {
            ctl.files.incrementAndGet()
            ctl.bytesDone.addAndGet(size)
        }
    }

    private fun deleteItem(f: File, ctl: ShellCtl) {
        ctl.check()
        if (f.absoluteFile.toPath().nameCount < 2) throw IOException("refusing to delete a root path")
        ctl.current = f.path
        if (isRealDir(f)) {
            eachChild(f, ctl) { deleteItem(it, ctl) }
            Files.delete(f.toPath())
            ctl.dirs.incrementAndGet()
        } else {
            val len = if (isLink(f)) 0L else f.length()
            Files.delete(f.toPath()) // for a symlink this removes only the link
            ctl.files.incrementAndGet()
            ctl.bytesDone.addAndGet(len)
        }
    }

    private fun scanItem(f: File, ctl: ShellCtl) {
        ctl.check()
        if (isLink(f)) return
        if (f.isDirectory) {
            ctl.dirs.incrementAndGet()
            ctl.current = f.path
            eachChild(f, ctl) { scanItem(it, ctl) }
        } else if (f.isFile) {
            ctl.files.incrementAndGet()
            ctl.bytesDone.addAndGet(f.length())
        }
    }

    /** Runs a whole job on the calling thread and marks it finished. */
    fun run(kind: Int, sources: List<String>, dest: String, conflict: Int, ctl: ShellCtl) {
        try {
            if (kind == COPY || kind == MOVE) {
                if (!File(dest).isDirectory) {
                    ctl.err("$dest: destination is not a folder")
                    return
                }
                ctl.bytesTotal.set(sources.sumOf { treeSize(File(it), ctl) })
            } else if (kind != DELETE && kind != SCAN) {
                ctl.err("This operation isn't available in restricted folders yet")
                return
            }
            for (s in sources) {
                if (ctl.cancelled) break
                val f = File(s)
                try {
                    when (kind) {
                        COPY -> copyItem(f, File(dest), conflict, ctl)
                        MOVE -> moveItem(f, File(dest), conflict, ctl)
                        DELETE -> deleteItem(f, ctl)
                        SCAN -> scanItem(f, ctl)
                    }
                } catch (e: CancelledException) {
                    break
                } catch (e: Exception) {
                    ctl.err("$s: ${e.message}")
                }
            }
        } catch (t: Throwable) {
            ctl.err("internal error: ${t.message}")
        } finally {
            ctl.finished = true
        }
    }
}
