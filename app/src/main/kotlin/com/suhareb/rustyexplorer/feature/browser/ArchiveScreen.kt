package com.suhareb.rustyexplorer.feature.browser

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suhareb.rustyexplorer.R
import com.suhareb.rustyexplorer.core.filesystem.ArchiveItem
import java.io.File

@Composable
fun ArchiveScreen(a: ArchiveState, vm: ExplorerViewModel) {
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val children = remember(a.entries, a.dir) { archiveChildren(a.entries, a.dir) }
    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            ScreenTopBar(
                title = a.name,
                compact = false,
                onMenu = {},
                onBack = { vm.closeOverlay() },
            ) {
                if (!a.loading && a.error == null) {
                    if (a.selection.isNotEmpty()) {
                        TextButton(onClick = { vm.extractOpenArchive(true) }) { Text("Extract ${a.selection.size}") }
                    } else {
                        TextButton(onClick = { vm.extractOpenArchive(false) }) { Text("Extract all") }
                    }
                }
            }
            if (a.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (!a.loading && a.error == null) ArchiveInfo(a)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            when {
                a.error != null -> CenterMessage(a.error, isError = true)
                !a.loading && children.isEmpty() -> CenterMessage("This archive is empty")
                else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = bottom)) {
                    items(children, key = { it.path }) { e -> ArchiveRow(e, e.path in a.selection, vm) }
                }
            }
        }
    }
}

@Composable
private fun ArchiveInfo(a: ArchiveState) {
    val files = a.entries.filter { !it.isDirectory }
    val unpacked = files.sumOf { it.size }
    val archiveSize = File(a.path).length()
    val where = if (a.dir.isEmpty()) "top level" else a.dir
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            "${files.size} file${if (files.size == 1) "" else "s"} · ${formatSize(unpacked)} unpacked · ${formatSize(archiveSize)} archive" +
                if (unpacked > 0 && archiveSize > 0) " (${(archiveSize * 100 / unpacked).coerceAtMost(999)}%)" else "",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "Showing: $where. Extraction goes to a new folder next to the archive; nothing existing is overwritten.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ArchiveRow(e: ArchiveItem, selected: Boolean, vm: ExplorerViewModel) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { if (e.isDirectory) vm.archiveEnter(e.path) else vm.archiveToggle(e.path) }
            .heightIn(min = 48.dp)
            .padding(start = 16.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            painterResource(if (e.isDirectory) R.drawable.ic_folder else R.drawable.ic_file),
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = if (e.isDirectory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(Modifier.weight(1f)) {
            Text(e.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val date = formatDate(e.modifiedMillis)
            if (date.isNotEmpty()) {
                Text(date, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Text(formatSize(e.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Checkbox(checked = selected, onCheckedChange = { vm.archiveToggle(e.path) })
    }
}
