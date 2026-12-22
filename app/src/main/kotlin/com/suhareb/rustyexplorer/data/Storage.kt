package com.suhareb.rustyexplorer.data

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import androidx.core.content.ContextCompat

/** One mounted volume the app can browse by path. */
data class StorageRoot(val label: String, val path: String, val totalBytes: Long, val freeBytes: Long) {
    val usedBytes: Long get() = (totalBytes - freeBytes).coerceAtLeast(0)
    val usedFraction: Float get() = if (totalBytes > 0) usedBytes.toFloat() / totalBytes else 0f
}

object StorageRoots {
    fun detect(context: Context): List<StorageRoot> {
        val roots = context.getExternalFilesDirs(null).filterNotNull()
            .mapNotNull { d -> d.absolutePath.substringBefore("/Android/data", "").takeIf { it.isNotEmpty() } }
            .distinct()
            .ifEmpty { listOf(Environment.getExternalStorageDirectory().absolutePath) }
        return roots.mapIndexed { i, path ->
            val label = when {
                i == 0 -> "Internal storage"
                roots.size == 2 -> "SD card"
                else -> "SD card $i"
            }
            val (total, free) = runCatching { StatFs(path).let { it.totalBytes to it.availableBytes } }
                .getOrDefault(0L to 0L)
            StorageRoot(label, path, total, free)
        }
    }
}

/** "All files" access, which a file manager needs to browse and modify shared storage by path. */
object StorageAccess {
    fun hasAll(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    /** Settings screen for Android 11+. */
    fun settingsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${context.packageName}"),
        )
}
