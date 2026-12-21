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
}
