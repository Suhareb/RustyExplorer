package com.suhareb.rustyexplorer.core.filesystem

import com.suhareb.rustyexplorer.core.storage.StorageEntry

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
