@file:OptIn(ExperimentalMaterial3Api::class)

package com.suhareb.rustyexplorer.feature.browser

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.media.MediaPlayer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.suhareb.rustyexplorer.R
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

@Composable
fun PreviewScreen(p: PreviewState, vm: ExplorerViewModel) {
    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            ScreenTopBar(
                title = p.name,
                compact = false,
                onMenu = {},
                onBack = { vm.closeOverlay() },
            ) {
                IconAction(R.drawable.ic_share, "Share", { vm.sharePaths(listOf(p.path)) })
                TextButton(onClick = { vm.openExternal(p.path) }) { Text("Open with") }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (p.kind) {
                    PreviewKind.IMAGE -> ImagePreview(p.path)
                    PreviewKind.VIDEO -> VideoPreview(p.path)
                    PreviewKind.AUDIO -> AudioPreview(p.path)
                    PreviewKind.PDF -> PdfPreview(p.path)
                    PreviewKind.TEXT -> TextPreview(p.path)
                }
            }
        }
    }
}

@Composable
private fun ImagePreview(path: String) {
    val maxSide = with(LocalDensity.current) { 2048.coerceAtMost(LocalConfiguration.current.screenWidthDp.dp.roundToPx() * 2) }
    val bitmap by produceState<Bitmap?>(null, path) { value = withContext(Dispatchers.IO) { runCatching { Thumbnails.decode(path, maxSide) }.getOrNull() } }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val b = bitmap
    if (b == null) {
        CenterMessage("Loading…")
        return
    }
    Image(
        b.asImageBitmap(),
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, zoom, _ ->
                    scale = (scale * zoom).coerceIn(1f, 6f)
                    offset = if (scale == 1f) Offset.Zero else offset + pan
                }
            }
            .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
    )
}

private data class TextResult(val lines: List<String>, val truncated: Boolean, val message: String?)

private fun readText(path: String): TextResult = try {
    val f = File(path)
    val cap = 512 * 1024
    val buf = ByteArray(cap)
    var n = 0
    f.inputStream().use { input ->
        while (n < cap) {
            val r = input.read(buf, n, cap - n)
            if (r < 0) break
            n += r
        }
    }
    val truncated = f.length() > cap
    if ((0 until minOf(n, 8192)).any { buf[it].toInt() == 0 }) {
        TextResult(emptyList(), false, "This file looks like binary data, so it can't be shown as text.")
    } else {
        var text = String(buf, 0, n, Charsets.UTF_8)
        if (!truncated && path.lowercase().endsWith(".json")) {
            text = runCatching { JSONObject(text).toString(2) }
                .recoverCatching { JSONArray(text).toString(2) }
                .getOrDefault(text)
        }
        TextResult(text.lines(), truncated, null)
    }
} catch (e: Exception) {
    TextResult(emptyList(), false, e.message ?: e.toString())
}

@Composable
private fun TextPreview(path: String) {
    val result by produceState<TextResult?>(null, path) { value = withContext(Dispatchers.IO) { readText(path) } }
    val r = result
    when {
        r == null -> CenterMessage("Loading…")
        r.message != null -> CenterMessage(r.message, isError = true)
        else -> Column(Modifier.fillMaxSize()) {
            if (r.truncated) {
                Text(
                    "Showing the first 512 KB",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
            Box(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                    items(r.lines.size) { i ->
                        Text(
                            r.lines[i].ifEmpty { " " },
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PdfPreview(path: String) {
    val mutex = remember(path) { Mutex() }
    val pages = remember(path) { LruCache<Int, Bitmap>(6) }
    val opened = remember(path) {
        runCatching {
            val fd = ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)
            try {
                PdfRenderer(fd)
            } catch (e: Exception) {
                fd.close()
                throw e
            }
        }
    }
    val renderer = opened.getOrNull()
    DisposableEffect(renderer) { onDispose { runCatching { renderer?.close() } } }
    if (renderer == null) {
        CenterMessage("Can't open this PDF: ${opened.exceptionOrNull()?.message ?: "it may be protected or damaged"}", isError = true)
        return
    }
    val widthPx = with(LocalDensity.current) { LocalConfiguration.current.screenWidthDp.dp.roundToPx() }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(renderer.pageCount) { index ->
            val page by produceState<Bitmap?>(pages.get(index), index) {
                if (value == null) {
                    value = withContext(Dispatchers.IO) {
                        mutex.withLock {
                            runCatching {
                                renderer.openPage(index).let { pg ->
                                    try {
                                        val h = (widthPx.toFloat() * pg.height / pg.width).toInt().coerceAtLeast(1)
                                        val bmp = Bitmap.createBitmap(widthPx, h, Bitmap.Config.ARGB_8888)
                                        bmp.eraseColor(AndroidColor.WHITE)
                                        pg.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                        bmp
                                    } finally {
                                        pg.close()
                                    }
                                }
                            }.getOrNull()?.also { pages.put(index, it) }
                        }
                    }
                }
            }
            val b = page
            if (b != null) {
                Image(b.asImageBitmap(), contentDescription = "Page ${index + 1}", modifier = Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth)
            } else {
                Box(Modifier.fillMaxWidth().padding(vertical = 80.dp), contentAlignment = Alignment.Center) { Text("Page ${index + 1}…") }
            }
        }
    }
}

@Composable
private fun AudioPreview(path: String) {
    val player = remember(path) { MediaPlayer() }
    var ready by remember(path) { mutableStateOf(false) }
    var error by remember(path) { mutableStateOf<String?>(null) }
    var playing by remember(path) { mutableStateOf(false) }
    var position by remember(path) { mutableIntStateOf(0) }
    var duration by remember(path) { mutableIntStateOf(0) }
    var dragging by remember(path) { mutableStateOf(false) }

    LaunchedEffect(player) {
        try {
            withContext(Dispatchers.IO) {
                player.setDataSource(path)
                player.prepare()
            }
            duration = player.duration
            player.setOnCompletionListener { playing = false; position = 0 }
            ready = true
        } catch (e: Exception) {
            error = e.message ?: "Can't play this file"
        }
    }
    DisposableEffect(player) { onDispose { runCatching { player.release() } } }
    LaunchedEffect(playing) {
        while (playing) {
            if (!dragging) position = runCatching { player.currentPosition }.getOrDefault(0)
            delay(250)
        }
    }

    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(painterResource(R.drawable.ic_audio), null, Modifier.size(72.dp), tint = MaterialTheme.colorScheme.primary)
        if (error != null) {
            Text(error.orEmpty(), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 16.dp))
        } else {
            Slider(
                value = position.toFloat(),
                onValueChange = { dragging = true; position = it.toInt() },
                onValueChangeFinished = {
                    runCatching { player.seekTo(position) }
                    dragging = false
                },
                valueRange = 0f..duration.coerceAtLeast(1).toFloat(),
                enabled = ready,
                modifier = Modifier.padding(top = 24.dp),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(formatClock(position), style = MaterialTheme.typography.bodySmall)
                Text(formatClock(duration), style = MaterialTheme.typography.bodySmall)
            }
            IconButton(
                enabled = ready,
                onClick = {
                    if (playing) player.pause() else player.start()
                    playing = !playing
                },
                modifier = Modifier.padding(top = 8.dp).size(64.dp),
            ) {
                Icon(painterResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play), if (playing) "Pause" else "Play", Modifier.size(40.dp))
            }
        }
    }
}

private fun formatClock(ms: Int): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}

@Composable
private fun VideoPreview(path: String) {
    var failed by remember(path) { mutableStateOf(false) }
    val view = remember { arrayOfNulls<VideoView>(1) }
    DisposableEffect(path) { onDispose { runCatching { view[0]?.stopPlayback() } } }
    if (failed) {
        CenterMessage("This video can't be played here. Try \"Open with\".", isError = true)
        return
    }
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            VideoView(ctx).also { v ->
                view[0] = v
                val controller = MediaController(ctx)
                controller.setAnchorView(v)
                v.setMediaController(controller)
                v.setOnPreparedListener { it.start() }
                v.setOnErrorListener { _, _, _ -> failed = true; true }
                v.setVideoPath(path)
            }
        },
    )
}
