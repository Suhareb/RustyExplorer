@file:OptIn(ExperimentalMaterial3Api::class)

package com.suhareb.rustyexplorer.feature.browser

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suhareb.rustyexplorer.R
import com.suhareb.rustyexplorer.core.storage.StorageEntry
import com.suhareb.rustyexplorer.data.Prefs
import com.suhareb.rustyexplorer.data.StorageRoot
import java.io.File

@Composable
fun HomeScreen(
    state: ExplorerState,
    prefs: Prefs,
    vm: ExplorerViewModel,
    compact: Boolean,
    onMenu: () -> Unit,
    onRequestAccess: () -> Unit,
) {
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Column(Modifier.fillMaxSize()) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
            Row(
                Modifier.statusBarsPadding().heightIn(min = 52.dp).padding(start = if (compact) 4.dp else 16.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (compact) IconAction(R.drawable.ic_menu, "Open navigation", onMenu)
                Text("Rusty Explorer", style = MaterialTheme.typography.titleLarge)
            }
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 12.dp + bottom),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state.update.phase == UpdatePhase.AVAILABLE && state.update.release != null) {
                item {
                    UpdateBanner(state.update.release.version) { vm.setDestination(Destination.SETTINGS) }
                }
            }
            if (!state.hasAccess) item { AccessCard(onRequestAccess) }
            item { SectionTitle("Storage") }
            items(state.roots, key = { it.path }) { r -> StorageCard(r) { vm.openPath(r.path) } }
            item { SectionTitle("Quick access") }
            item { QuickAccess(state, vm) }
            item { SectionTitle("Tools") }
            item {
                PathRow(
                    icon = R.drawable.ic_analytics,
                    title = "Storage analysis",
                    subtitle = "See what takes up space",
                    onClick = { vm.openAnalyzer() },
                )
            }
            item {
                PathRow(
                    icon = R.drawable.ic_cloud,
                    title = "Network storage",
                    subtitle = "SMB, SFTP, FTP and WebDAV servers",
                    onClick = { vm.setDestination(Destination.NETWORK) },
                )
            }
            item {
                PathRow(
                    icon = R.drawable.ic_swap,
                    title = "Transfers",
                    subtitle = if (state.activeTransfers > 0) "${state.activeTransfers} in progress" else "Uploads and downloads",
                    onClick = { vm.setDestination(Destination.TRANSFERS) },
                )
            }
            item {
                PathRow(
                    icon = R.drawable.ic_copy,
                    title = "Duplicate finder",
                    subtitle = "Find identical files and choose what to remove",
                    onClick = { vm.openDuplicates() },
                )
            }
            if (prefs.favourites.isNotEmpty()) {
                item { SectionTitle("Favourites") }
                items(prefs.favourites, key = { it }) { path ->
                    PathRow(
                        icon = R.drawable.ic_folder,
                        title = File(path).name.ifEmpty { path },
                        subtitle = path,
                        trailingIcon = R.drawable.ic_star,
                        trailingDescription = "Remove from favourites",
                        onTrailing = { vm.toggleFavourite(path) },
                        onClick = { vm.openPath(path) },
                    )
                }
            }
            if (state.recents.isNotEmpty()) {
                item {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { SectionTitle("Recent files") }
                        TextButton(onClick = { vm.setDestination(Destination.RECENT) }) { Text("See all") }
                    }
                }
                items(state.recents.take(5), key = { it.id }) { e -> RecentRow(e) { vm.openAny(e.id) } }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 6.dp),
    )
}

@Composable
private fun UpdateBanner(version: String, onOpen: () -> Unit) {
    Surface(onClick = onOpen, color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.medium) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Update available", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
                Text("Version $version is ready to download", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            TextButton(onClick = onOpen) { Text("View") }
        }
    }
}

@Composable
private fun AccessCard(onRequestAccess: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("All files access is off", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
            Text(
                "A file manager needs this permission to browse and change files on shared storage. " +
                    "It is used only for actions you start. Without it you can still open folders through \"Open granted folder\".",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Button(onClick = onRequestAccess) { Text("Grant access") }
        }
    }
}

@Composable
private fun StorageCard(root: StorageRoot, onClick: () -> Unit) {
    Surface(onClick = onClick, color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(painterResource(R.drawable.ic_folder), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                Text(root.label, style = MaterialTheme.typography.titleMedium)
            }
            if (root.totalBytes > 0) {
                LinearProgressIndicator(progress = { root.usedFraction }, modifier = Modifier.fillMaxWidth())
                Text(
                    "${formatSize(root.freeBytes)} free of ${formatSize(root.totalBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(root.path, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private data class Tile(@DrawableRes val icon: Int, val label: String, val onClick: () -> Unit)

@Composable
private fun QuickAccess(state: ExplorerState, vm: ExplorerViewModel) {
    val primary = state.roots.firstOrNull()?.path
    val tiles = buildList {
        if (primary != null) add(Tile(R.drawable.ic_download, "Downloads") { vm.openPath("$primary/Download") })
        if (primary != null) {
            FileCategory.entries.forEach { c -> add(Tile(iconFor(c), c.label) { vm.openCategory(c, primary) }) }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        tiles.chunked(3).forEach { rowTiles ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                rowTiles.forEach { t ->
                    Surface(
                        onClick = t.onClick,
                        modifier = Modifier.weight(1f),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(vertical = 12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(painterResource(t.icon), null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
                            Text(t.label, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                        }
                    }
                }
                repeat(3 - rowTiles.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
fun PathRow(
    @DrawableRes icon: Int,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    @DrawableRes trailingIcon: Int? = null,
    trailingDescription: String = "",
    onTrailing: () -> Unit = {},
) {
    Surface(onClick = onClick, color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.medium) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = 14.dp, end = if (trailingIcon != null) 0.dp else 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(painterResource(icon), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (trailingIcon != null) IconAction(trailingIcon, trailingDescription, onTrailing)
        }
    }
}

@Composable
fun RecentRow(e: StorageEntry, onClick: () -> Unit) {
    PathRow(
        icon = iconFor(e),
        title = e.name,
        subtitle = File(e.id).parent.orEmpty(),
        onClick = onClick,
    )
}
