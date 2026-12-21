package com.suhareb.rustyexplorer.core.storage

import com.suhareb.rustyexplorer.core.filesystem.EngineCodec
import com.suhareb.rustyexplorer.core.filesystem.RustEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Plain filesystem paths, handled entirely by the Rust engine. */
class DirectStorageProvider : StorageProvider {
    override val id = ID
    override val displayName = "Direct storage"
    override fun availability(): Availability = Availability.Available

    override suspend fun list(location: String): Result<List<StorageEntry>> =
        withContext(Dispatchers.IO) {
            runCatching { EngineCodec.decode(RustEngine.listDirectory(location), location) }
        }

    /** SHA-256 computed in Rust. */
    suspend fun sha256(path: String): Result<String> =
        withContext(Dispatchers.IO) { runCatching { RustEngine.sha256File(path) } }

    companion object {
        const val ID = "direct"
    }
}
