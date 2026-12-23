package com.suhareb.rustyexplorer.core.filesystem

import com.suhareb.rustyexplorer.core.storage.StorageEntry

/** Decodes the line-based listing produced by `rusty_engine::fs::encode`. */
object EngineCodec {
    /** Reverses the Rust side's backslash escaping of `\`, tab, newline and CR. */
    fun unescape(s: String): String {
        if ('\\' !in s) return s
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    '\\' -> out.append('\\')
                    't' -> out.append('\t')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    else -> out.append(c).append(s[i + 1])
                }
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    /** [parentPath] is used to build each entry's id (its full path). */
    fun decode(raw: String, parentPath: String): List<StorageEntry> {
        val base = parentPath.trimEnd('/')
        return raw.lineSequence().filter { it.isNotEmpty() }.mapNotNull { line ->
            val f = line.split('\t')
            if (f.size != 4) return@mapNotNull null
            val name = unescape(f[0])
            StorageEntry(
                name = name,
                id = "$base/$name",
                isDirectory = f[1] == "d",
                isSymlink = f[1] == "l",
                size = f[2].toLongOrNull() ?: 0L,
                modifiedMillis = f[3].toLongOrNull() ?: 0L,
            )
        }.toList()
    }

    fun escape(s: String): String {
        if (s.none { it == '\\' || it == '\t' || it == '\n' || it == '\r' }) return s
        val o = StringBuilder(s.length + 8)
        for (c in s) when (c) {
            '\\' -> o.append("\\\\")
            '\t' -> o.append("\\t")
            '\n' -> o.append("\\n")
            '\r' -> o.append("\\r")
            else -> o.append(c)
        }
        return o.toString()
    }

    fun joinPaths(paths: List<String>): String = paths.joinToString("\n") { escape(it) }

    fun parseOpPoll(raw: String): OpProgress {
        var p = OpProgress()
        val errors = ArrayList<String>()
        val warnings = ArrayList<String>()
        for (line in raw.lineSequence()) {
            when {
                line.startsWith("H\t") -> {
                    val f = line.split('\t')
                    if (f.size >= 9) {
                        p = p.copy(
                            finished = f[1] == "1",
                            cancelled = f[2] == "1",
                            bytesDone = f[3].toLongOrNull() ?: 0L,
                            bytesTotal = f[4].toLongOrNull() ?: 0L,
                            files = f[5].toLongOrNull() ?: 0L,
                            dirs = f[6].toLongOrNull() ?: 0L,
                            skipped = f[7].toLongOrNull() ?: 0L,
                            current = unescape(f[8]),
                        )
                    }
                }
                line.startsWith("E\t") -> errors += unescape(line.substring(2))
                line.startsWith("W\t") -> warnings += unescape(line.substring(2))
            }
        }
        return p.copy(errors = errors, warnings = warnings)
    }

    fun parseSearchPoll(raw: String): SearchBatch {
        var done = false
        var scanned = 0L
        val hits = ArrayList<StorageEntry>()
        for (line in raw.lineSequence()) {
            if (line.isEmpty()) continue
            val f = line.split('\t')
            if (f[0] == "H" && f.size >= 3) {
                done = f[1] == "1"
                scanned = f[2].toLongOrNull() ?: 0L
                continue
            }
            if (f.size != 4) continue
            val path = unescape(f[0])
            hits += StorageEntry(
                name = path.substringAfterLast('/'),
                id = path,
                isDirectory = f[1] == "d",
                isSymlink = f[1] == "l",
                size = f[2].toLongOrNull() ?: 0L,
                modifiedMillis = f[3].toLongOrNull() ?: 0L,
            )
        }
        return SearchBatch(hits, done, scanned)
    }

    fun parseArchiveList(raw: String): List<ArchiveItem> =
        raw.lineSequence().filter { it.isNotEmpty() }.mapNotNull { line ->
            val f = line.split('\t')
            if (f.size != 5) return@mapNotNull null
            val path = unescape(f[0])
            ArchiveItem(
                path = path,
                name = path.substringAfterLast('/'),
                isDirectory = f[1] == "d",
                size = f[2].toLongOrNull() ?: 0L,
                compressed = f[3].toLongOrNull() ?: 0L,
                modifiedMillis = f[4].toLongOrNull() ?: 0L,
            )
        }.toList()

    fun parseDupePoll(raw: String): DupeBatch {
        var done = false
        var scanned = 0L
        var phase = 0
        var found = 0L
        var wasted = 0L
        val groups = ArrayList<DupeGroup>()
        for (line in raw.lineSequence()) {
            val f = line.split('\t')
            when {
                f[0] == "H" && f.size >= 6 -> {
                    done = f[1] == "1"
                    scanned = f[2].toLongOrNull() ?: 0L
                    phase = f[3].toIntOrNull() ?: 0
                    found = f[4].toLongOrNull() ?: 0L
                    wasted = f[5].toLongOrNull() ?: 0L
                }
                f[0] == "G" && f.size >= 5 ->
                    groups += DupeGroup(f[1].toLongOrNull() ?: 0L, f[2], f.drop(3).map { unescape(it) })
            }
        }
        return DupeBatch(done, scanned, phase, found, wasted, groups)
    }

    fun parseAnalyzePoll(raw: String): AnalyzeBatch {
        var done = false
        val stats = ArrayList<CategoryStat>()
        for (line in raw.lineSequence()) {
            val f = line.split('\t')
            when {
                f[0] == "H" && f.size >= 2 -> done = f[1] == "1"
                f[0] == "C" && f.size >= 4 ->
                    stats += CategoryStat(f[1], f[2].toLongOrNull() ?: 0L, f[3].toLongOrNull() ?: 0L)
            }
        }
        return AnalyzeBatch(done, stats)
    }
}
