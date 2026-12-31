@file:OptIn(ExperimentalMaterial3Api::class)

package com.suhareb.rustyexplorer.feature.browser

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suhareb.rustyexplorer.R
import com.suhareb.rustyexplorer.core.network.TransferItem
import com.suhareb.rustyexplorer.core.network.TransferKind
import com.suhareb.rustyexplorer.core.network.TransferManager
import com.suhareb.rustyexplorer.core.network.TransferState
import com.suhareb.rustyexplorer.core.network.formatEta
import com.suhareb.rustyexplorer.core.network.formatSpeed
import com.suhareb.rustyexplorer.core.network.parseHostKeyIssue

@Composable
fun TransfersScreen(vm: ExplorerViewModel, compact: Boolean, onMenu: () -> Unit) {
    val all by TransferManager.items.collectAsStateWithLifecycle()
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val ordered = all.sortedWith(compareBy<TransferItem> { it.isFinished }.thenByDescending { it.id })
    Column(Modifier.fillMaxSize()) {
        ScreenTopBar("Transfers", compact, onMenu) {
            if (all.any { it.isFinished }) TextButton(onClick = vm::clearFinishedTransfers) { Text("Clear finished") }
        }
        if (all.isEmpty()) {
            CenterMessage("No transfers yet. Copy files in one tab and paste them into a server folder in another (or the other way round).")
        } else {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 12.dp + bottom),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(ordered, key = { it.id }) { t -> TransferRow(t, vm) }
            }
        }
    }
}

private fun stateText(t: TransferItem): String = when (t.state) {
    TransferState.QUEUED -> "Waiting"
    TransferState.RUNNING -> "Transferring"
    TransferState.PAUSED -> "Paused"
    TransferState.DONE -> "Finished"
    TransferState.FAILED -> "Failed"
    TransferState.CANCELLED -> "Cancelled"
}

@Composable
private fun TransferRow(t: TransferItem, vm: ExplorerViewModel) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(
                    painterResource(if (t.kind == TransferKind.UPLOAD) R.drawable.ic_upload else R.drawable.ic_download),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Column(Modifier.weight(1f)) {
                    Text(t.label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${t.profileName} · ${stateText(t)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (t.state == TransferState.RUNNING || t.state == TransferState.PAUSED) {
                val f = t.fraction
                if (f != null) {
                    LinearProgressIndicator(progress = { f }, modifier = Modifier.fillMaxWidth())
                } else if (t.state == TransferState.RUNNING) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                val parts = buildList {
                    if (t.bytesTotal > 0) add("${formatSize(t.bytesDone)} of ${formatSize(t.bytesTotal)}")
                    else if (t.bytesDone > 0) add(formatSize(t.bytesDone))
                    if (t.state == TransferState.RUNNING) {
                        formatSpeed(t.bytesPerSecond).takeIf { it.isNotEmpty() }?.let { add(it) }
                        formatEta(t.etaSeconds).takeIf { it.isNotEmpty() }?.let { add(it) }
                    }
                }
                if (parts.isNotEmpty()) {
                    Text(parts.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (t.state == TransferState.RUNNING && t.current.isNotEmpty()) {
                    Text(
                        t.current.substringAfterLast('/'),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (t.skipped > 0 && t.isFinished) {
                Text("${t.skipped} skipped because they already existed", style = MaterialTheme.typography.bodySmall)
            }
            val message = t.message
            if (message != null && t.state != TransferState.RUNNING) {
                val text = if (parseHostKeyIssue(message) != null) {
                    "The server's identity isn't confirmed yet. Open the connection, trust it, then resume."
                } else {
                    message
                }
                Text(
                    text,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (t.state == TransferState.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (t.state == TransferState.FAILED && t.errors.size > 1) {
                Text(
                    t.errors.drop(1).take(3).joinToString("\n") + if (t.errors.size > 4) "\n…and ${t.errors.size - 4} more" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                when (t.state) {
                    TransferState.RUNNING, TransferState.QUEUED -> {
                        TextButton(onClick = { vm.pauseTransfer(t.id) }) { Text("Pause") }
                        TextButton(onClick = { vm.cancelTransfer(t.id) }) { Text("Cancel") }
                    }
                    TransferState.PAUSED -> {
                        TextButton(onClick = { vm.resumeTransfer(t.id) }) { Text("Resume") }
                        TextButton(onClick = { vm.cancelTransfer(t.id) }) { Text("Cancel") }
                    }
                    TransferState.FAILED -> {
                        TextButton(onClick = { vm.resumeTransfer(t.id) }) { Text("Retry") }
                        TextButton(onClick = { vm.removeTransfer(t.id) }) { Text("Remove") }
                    }
                    TransferState.CANCELLED -> {
                        TextButton(onClick = { vm.resumeTransfer(t.id) }) { Text("Start again") }
                        TextButton(onClick = { vm.removeTransfer(t.id) }) { Text("Remove") }
                    }
                    TransferState.DONE -> TextButton(onClick = { vm.removeTransfer(t.id) }) { Text("Remove") }
                }
            }
        }
    }
}
