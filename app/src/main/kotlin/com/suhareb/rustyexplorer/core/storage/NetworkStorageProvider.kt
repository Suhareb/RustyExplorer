package com.suhareb.rustyexplorer.core.storage

import com.suhareb.rustyexplorer.core.filesystem.EngineCodec
import com.suhareb.rustyexplorer.core.filesystem.RustEngine
import com.suhareb.rustyexplorer.core.network.NetId
import com.suhareb.rustyexplorer.core.network.ProfileStore
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Lists folders on SMB, FTP, SFTP and WebDAV servers through the Rust engine. */
class NetworkStorageProvider : StorageProvider {
    override val id = ID
    override val displayName = "Network"
    override fun availability(): Availability = Availability.Available

    override suspend fun list(location: String): Result<List<StorageEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            val pid = NetId.profileOf(location) ?: throw IOException("Unknown connection")
            val profile = ProfileStore.find(pid) ?: throw IOException("This connection was deleted")
            EngineCodec.decode(RustEngine.netList(ProfileStore.wire(profile), NetId.pathOf(location)), location)
        }
    }

    companion object {
        const val ID = "net"
    }
}
