package com.suhareb.rustyexplorer.feature.browser

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.suhareb.rustyexplorer.R
import com.suhareb.rustyexplorer.core.storage.Availability
import com.suhareb.rustyexplorer.core.storage.StorageEntry

@Composable
fun BrowserScreen(vm: BrowserViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.openSafTree(uri)
    }
    BackHandler(enabled = state.crumbs.size > 1) { vm.goUp() }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopBar(
                engine = state.engineVersion,
                onAppStorage = vm::openAppStorage,
                onPickFolder = { picker.launch(null) },
            )
        },
        bottomBar = { StatusBar(state) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            Breadcrumbs(state.crumbs, onClick = vm::navigateTo)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            Box(Modifier.fillMaxSize()) {
                when {
                    state.engineError != null -> Message(state.engineError!!, isError = true)
                    state.error != null -> Message(state.error!!, isError = true)
                    !state.loading && state.entries.isEmpty() -> Message("This folder is empty")
                    else -> FileList(state.entries, onClick = vm::open)
                }
            }
        }
    }

    state.details?.let { DetailsDialog(it, onDismiss = vm::dismissDetails) }
}

@Composable
private fun TopBar(engine: String?, onAppStorage: () -> Unit, onPickFolder: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            Modifier.statusBarsPadding().heightIn(min = 52.dp).padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Rusty Explorer", style = MaterialTheme.typography.titleLarge)
                Text(
                    if (engine != null) "Rust engine v$engine" else "Rust engine…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onAppStorage) { Text("App storage") }
            IconButton(onClick = onPickFolder) {
                Icon(painterResource(R.drawable.ic_folder_outline), contentDescription = "Open a folder")
            }
        }
    }
}

@Composable
private fun Breadcrumbs(crumbs: List<Crumb>, onClick: (Int) -> Unit) {
    val scroll = rememberScrollState()
    LaunchedEffect(crumbs.size) { scroll.scrollTo(scroll.maxValue) }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        crumbs.forEachIndexed { i, c ->
            if (i > 0) {
                Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val last = i == crumbs.lastIndex
            Box(
                Modifier.clickable(enabled = !last) { onClick(i) }.heightIn(min = 44.dp).padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    c.label,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (last) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (last) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun FileList(entries: List<StorageEntry>, onClick: (StorageEntry) -> Unit) {
    LazyColumn(Modifier.fillMaxSize()) {
        items(entries, key = { it.id }) { e ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { onClick(e) }
                    .heightIn(min = 44.dp)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    painterResource(
                        when {
                            e.isDirectory -> R.drawable.ic_folder
                            e.isSymlink -> R.drawable.ic_link
                            else -> R.drawable.ic_file
                        }
                    ),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = if (e.isDirectory) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    e.name,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Column(horizontalAlignment = Alignment.End) {
                    if (!e.isDirectory && !e.isSymlink) {
                        Text(formatSize(e.size), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(formatDate(e.modifiedMillis), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun Message(text: String, isError: Boolean = false) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun StatusBar(state: BrowserUiState) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.navigationBarsPadding()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    state.providerStatus.joinToString("  ·  ") {
                        val mark = if (it.availability is Availability.Available) "✓" else "—"
                        "${it.name} $mark"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${state.entries.size} items",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DetailsDialog(details: FileDetails, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        title = { Text(details.entry.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(if (details.entry.isSymlink) "Symbolic link" else "Size: ${formatSize(details.entry.size)}")
                val date = formatDate(details.entry.modifiedMillis)
                if (date.isNotEmpty()) Text("Modified: $date")
                Text("SHA-256 (computed in Rust)", style = MaterialTheme.typography.labelMedium)
                when (val h = details.hash) {
                    HashState.Computing -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    is HashState.Done -> SelectionContainer {
                        Text(h.hex, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    }
                    is HashState.Unsupported -> Text(h.reason, style = MaterialTheme.typography.bodySmall)
                    is HashState.Failed -> Text(h.message, color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        },
    )
}
