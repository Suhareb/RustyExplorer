package com.suhareb.rustyexplorer.core.storage

/** One item in a directory listing, independent of how it is stored. */
data class StorageEntry(
    val name: String,
    /** Provider-specific location: a filesystem path or a SAF document URI string. */
    val id: String,
    val isDirectory: Boolean,
    val isSymlink: Boolean = false,
    val size: Long = 0L,
    val modifiedMillis: Long = 0L,
)

sealed interface Availability {
    data object Available : Availability
    data class Unavailable(val reason: String) : Availability
}

/**
 * A way of reaching files. The engine never assumes pathnames exist: SAF content URIs and
 * (later) Shizuku-mediated access are separate providers behind this interface.
 */
interface StorageProvider {
    val id: String
    val displayName: String
    fun availability(): Availability

    /** Lists the directory identified by [location] (an [StorageEntry.id] or provider root). */
    suspend fun list(location: String): Result<List<StorageEntry>>
}
