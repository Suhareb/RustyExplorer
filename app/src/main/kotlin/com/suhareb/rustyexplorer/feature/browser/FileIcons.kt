package com.suhareb.rustyexplorer.feature.browser

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.annotation.DrawableRes
import androidx.core.content.FileProvider
import com.suhareb.rustyexplorer.R
import com.suhareb.rustyexplorer.core.storage.StorageEntry
import java.io.File

@DrawableRes
fun iconFor(e: StorageEntry): Int = when {
    e.isDirectory -> R.drawable.ic_folder
    e.isSymlink -> R.drawable.ic_link
    else -> when (FileCategory.of(e.name)) {
        FileCategory.IMAGES -> R.drawable.ic_image
        FileCategory.VIDEOS -> R.drawable.ic_video
        FileCategory.AUDIO -> R.drawable.ic_audio
        FileCategory.DOCUMENTS -> R.drawable.ic_doc
        FileCategory.ARCHIVES -> R.drawable.ic_archive
        null -> R.drawable.ic_file
    }
}

@DrawableRes
fun iconFor(c: FileCategory): Int = when (c) {
    FileCategory.IMAGES -> R.drawable.ic_image
    FileCategory.VIDEOS -> R.drawable.ic_video
    FileCategory.AUDIO -> R.drawable.ic_audio
    FileCategory.DOCUMENTS -> R.drawable.ic_doc
    FileCategory.ARCHIVES -> R.drawable.ic_archive
}

fun mimeOf(name: String): String =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(extensionOf(name)) ?: "*/*"

private fun uriFor(context: Context, path: String): Uri =
    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(path))

/** Opens a file in another app. Returns false if nothing can handle it. */
fun openWithOtherApp(context: Context, path: String): Boolean {
    val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uriFor(context, path), mimeOf(File(path).name))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }
}

fun shareFiles(context: Context, paths: List<String>): Boolean {
    val uris = ArrayList(paths.map { uriFor(context, it) })
    val intent = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
    }
    intent.type = if (paths.size == 1) mimeOf(File(paths[0]).name) else "*/*"
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    return try {
        context.startActivity(Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }
}
