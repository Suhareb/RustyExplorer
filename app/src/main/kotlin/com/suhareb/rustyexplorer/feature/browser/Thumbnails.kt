package com.suhareb.rustyexplorer.feature.browser

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.suhareb.rustyexplorer.core.storage.StorageEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Bounded-concurrency, memory-capped thumbnail loader for images and videos. */
object Thumbnails {
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 1024 / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }
    private val gate = Semaphore(3)

    suspend fun load(path: String, modified: Long, px: Int, video: Boolean): Bitmap? {
        val key = "$path|$modified|$px"
        cache.get(key)?.let { return it }
        val bmp = gate.withPermit {
            withContext(Dispatchers.IO) {
                runCatching { if (video) videoFrame(path, px) else decode(path, px) }.getOrNull()
            }
        }
        if (bmp != null) cache.put(key, bmp)
        return bmp
    }

    /** Decodes an image no larger than about [maxSide] pixels, honouring EXIF rotation. */
    fun decode(path: String, maxSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxSide && bounds.outHeight / (sample * 2) >= maxSide) sample *= 2
        val bmp = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val rotation = exifRotation(path)
        return if (rotation == 0) {
            bmp
        } else {
            Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
        }
    }

    private fun exifRotation(path: String): Int = runCatching {
        when (ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    }.getOrDefault(0)

    private fun videoFrame(path: String, px: Int): Bitmap? {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(path)
            val frame = r.getFrameAtTime(0L) ?: return null
            val longest = maxOf(frame.width, frame.height)
            if (longest <= px) return frame
            val k = px.toFloat() / longest
            return Bitmap.createScaledBitmap(frame, (frame.width * k).toInt().coerceAtLeast(1), (frame.height * k).toInt().coerceAtLeast(1), true)
        } finally {
            r.release()
        }
    }
}

/** File icon that becomes a real thumbnail for local images and videos. */
@Composable
fun Thumb(e: StorageEntry, mediaSize: Dp, iconSize: Dp) {
    val category = if (e.isDirectory || e.isSymlink) null else FileCategory.of(e.name)
    val isMedia = (category == FileCategory.IMAGES || category == FileCategory.VIDEOS) && !e.id.startsWith("content:") && !e.id.startsWith("net:")
    if (isMedia) {
        val px = with(LocalDensity.current) { mediaSize.roundToPx() * 2 }
        val bitmap by produceState<Bitmap?>(null, e.id, e.modifiedMillis, px) {
            value = Thumbnails.load(e.id, e.modifiedMillis, px, category == FileCategory.VIDEOS)
        }
        val b = bitmap
        if (b != null) {
            Image(
                b.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(mediaSize).clip(RoundedCornerShape(4.dp)),
            )
            return
        }
    }
    Icon(
        painterResource(iconFor(e)),
        contentDescription = null,
        modifier = Modifier.size(iconSize),
        tint = if (e.isDirectory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
