package com.suhareb.rustyexplorer.core.storage

/** Placeholder slot for Phase 4. Reports itself honestly as unavailable; nothing is faked. */
class ShizukuStorageProvider : StorageProvider {
    override val id = ID
    override val displayName = "Shizuku"
    override fun availability(): Availability =
        Availability.Unavailable("Not implemented yet (planned for Phase 4)")

    override suspend fun list(location: String): Result<List<StorageEntry>> =
        Result.failure(UnsupportedOperationException("Shizuku access is not implemented yet"))

    companion object {
        const val ID = "shizuku"
    }
}
