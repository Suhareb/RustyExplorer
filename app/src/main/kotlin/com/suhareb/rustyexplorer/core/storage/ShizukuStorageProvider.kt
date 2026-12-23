package com.suhareb.rustyexplorer.core.storage

import com.suhareb.rustyexplorer.core.filesystem.EngineCodec
import com.suhareb.rustyexplorer.shizuku.SHIZUKU_NEEDED
import com.suhareb.rustyexplorer.shizuku.ShizukuManager
import com.suhareb.rustyexplorer.shizuku.unwrapShizuku
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Lists folders through the Shizuku service. Used for Android/data and Android/obb. */
class ShizukuStorageProvider : StorageProvider {
    override val id = ID
    override val displayName = "Shizuku"

    override fun availability(): Availability {
        val s = ShizukuManager.state.value
        return when {
            s.ready -> Availability.Available
            !s.installed -> Availability.Unavailable("Shizuku is not installed")
            !s.running -> Availability.Unavailable("Shizuku is not running")
            !s.authorized -> Availability.Unavailable("Permission not granted")
            else -> Availability.Unavailable("Connecting…")
        }
    }

    override suspend fun list(location: String): Result<List<StorageEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            val svc = ShizukuManager.service() ?: throw IOException(SHIZUKU_NEEDED)
            EngineCodec.decode(unwrapShizuku(svc.list(location)), location)
        }
    }

    companion object {
        const val ID = "shizuku"
    }
}
