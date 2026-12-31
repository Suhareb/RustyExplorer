package com.suhareb.rustyexplorer.core.network

import com.suhareb.rustyexplorer.core.filesystem.ConflictPolicy

enum class TransferKind { UPLOAD, DOWNLOAD }

enum class TransferState { QUEUED, RUNNING, PAUSED, DONE, FAILED, CANCELLED }

data class TransferItem(
    val id: Long,
    val kind: TransferKind,
    val profileId: String,
    val profileName: String,
    /** Local paths for uploads, `net://` ids for downloads. */
    val sources: List<String>,
    /** Remote server path for uploads, local folder for downloads. */
    val destDir: String,
    val label: String,
    val policy: ConflictPolicy,
    /** After a successful transfer, delete the sources (a "move"). */
    val deleteSourcesAfter: Boolean = false,
    /** Upload only: compress the sources into this ZIP first and upload the ZIP. */
    val zipName: String? = null,
    val state: TransferState = TransferState.QUEUED,
    val bytesDone: Long = 0,
    val bytesTotal: Long = 0,
    val bytesPerSecond: Long = 0,
    val etaSeconds: Long = -1,
    val current: String = "",
    val message: String? = null,
    val errors: List<String> = emptyList(),
    val skipped: Long = 0,
) {
    val fraction: Float? get() = if (bytesTotal > 0) (bytesDone.toDouble() / bytesTotal).coerceIn(0.0, 1.0).toFloat() else null
    val isActive: Boolean get() = state == TransferState.QUEUED || state == TransferState.RUNNING
    val isFinished: Boolean get() = state == TransferState.DONE || state == TransferState.FAILED || state == TransferState.CANCELLED
}

/** "1.5 MB/s" style, for the Transfers screen. */
fun formatSpeed(bytesPerSecond: Long): String {
    if (bytesPerSecond <= 0) return ""
    val units = arrayOf("B/s", "KB/s", "MB/s", "GB/s")
    var v = bytesPerSecond.toDouble()
    var u = 0
    while (v >= 1024 && u < units.lastIndex) {
        v /= 1024
        u++
    }
    return if (u == 0) "${v.toLong()} ${units[u]}" else String.format(java.util.Locale.US, "%.1f %s", v, units[u])
}

fun formatEta(seconds: Long): String = when {
    seconds < 0 -> ""
    seconds < 60 -> "${seconds}s left"
    seconds < 3600 -> "${seconds / 60}m ${seconds % 60}s left"
    else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m left"
}
