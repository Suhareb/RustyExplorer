package com.suhareb.rustyexplorer.core.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Storage Access Framework provider. Works only inside folders the user explicitly granted
 * through the system picker; it never claims access beyond that.
 */
class SafStorageProvider(private val context: Context) : StorageProvider {
    override val id = ID
    override val displayName = "Storage Access Framework"
    override fun availability(): Availability = Availability.Available

    override suspend fun list(location: String): Result<List<StorageEntry>> =
        withContext(Dispatchers.IO) { runCatching { query(Uri.parse(location)) } }

    private fun query(dir: Uri): List<StorageEntry> {
        val docId = if (DocumentsContract.isDocumentUri(context, dir)) {
            DocumentsContract.getDocumentId(dir)
        } else {
            DocumentsContract.getTreeDocumentId(dir)
        }
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(dir, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val out = ArrayList<StorageEntry>()
        val cursor = context.contentResolver.query(children, projection, null, null, null)
            ?: error("The provider returned no listing")
        cursor.use { c ->
            while (c.moveToNext()) {
                val childId = c.getString(0) ?: continue
                out += StorageEntry(
                    name = c.getString(1) ?: childId,
                    id = DocumentsContract.buildDocumentUriUsingTree(dir, childId).toString(),
                    isDirectory = c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
                    size = if (c.isNull(3)) 0L else c.getLong(3),
                    modifiedMillis = if (c.isNull(4)) 0L else c.getLong(4),
                )
            }
        }
        return out.sortedWith(
            compareByDescending<StorageEntry> { it.isDirectory }.thenBy { it.name.lowercase() }
        )
    }

    companion object {
        const val ID = "saf"
    }
}
