@file:OptIn(ExperimentalMaterial3Api::class)

package com.suhareb.rustyexplorer.feature.browser

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File

private val CategoryColors = listOf(
    Color(0xFFD2693F), Color(0xFF7E57C2), Color(0xFF26A69A), Color(0xFF42A5F5), Color(0xFFFFB300), Color(0xFF8D8D93),
)

@Composable
fun AnalyzerScreen(state: ExplorerState, vm: ExplorerViewModel, compact: Boolean, onMenu: () -> Unit) {
    val a = state.analysis
    val root = state.roots.firstOrNull { it.path == a.rootPath }
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val total = a.stats.sumOf { it.bytes }
    Column(Modifier.fillMaxSize()) {
        ScreenTopBar("Storage analysis", compact, onMenu)
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 12.dp + bottom),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.roots.forEach { r ->
                        FilterChip(selected = r.path == a.rootPath, onClick = { vm.startAnalysis(r.path) }, label = { Text(r.label) })
                    }
                }
            }
            if (root != null) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "${formatSize(root.usedBytes)} used of ${formatSize(root.totalBytes)} · ${formatSize(root.freeBytes)} free",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        LinearProgressIndicator(progress = { root.usedFraction }, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
            if (a.running) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(
                            "Scanning… ${a.stats.sumOf { it.files }} files so far",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (total > 0) {
                item {
                    Row(Modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(7.dp))) {
                        a.stats.forEachIndexed { i, s ->
                            if (s.bytes > 0) {
                                Box(
                                    Modifier
                                        .weight(s.bytes.toFloat() / total)
                                        .fillMaxHeight()
                                        .background(CategoryColors[i % CategoryColors.size])
                                )
                            }
                        }
                    }
                }
            }
            items(a.stats.size) { i ->
                val s = a.stats[i]
                val cat = FileCategory.entries.firstOrNull { it.label == s.name }
                Surface(
                    onClick = { if (cat != null && a.rootPath.isNotEmpty()) vm.openCategory(cat, a.rootPath) },
                    enabled = cat != null,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(Modifier.size(12.dp).clip(RoundedCornerShape(3.dp)).background(CategoryColors[i % CategoryColors.size]))
                        Column(Modifier.weight(1f)) {
                            Text(s.name, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "${s.files} file${if (s.files == 1L) "" else "s"}" +
                                    if (cat != null) " · tap to list them" else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(formatSize(s.bytes), style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
    }
}

private val MinSizes = listOf("1 KB" to 1024L, "100 KB" to 102_400L, "1 MB" to 1_048_576L, "10 MB" to 10_485_760L)

@Composable
fun DuplicatesScreen(state: ExplorerState, vm: ExplorerViewModel, compact: Boolean, onMenu: () -> Unit) {
    val d = state.dupes
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var sizeMenu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        ScreenTopBar("Duplicate finder", compact, onMenu)
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                state.roots.forEach { r ->
                    FilterChip(selected = r.path == d.rootPath, onClick = { vm.setDupeRoot(r.path) }, label = { Text(r.label) })
                }
                Box {
                    FilterChip(
                        selected = false,
                        onClick = { sizeMenu = true },
                        label = { Text("Min size: ${MinSizes.firstOrNull { it.second == d.minSize }?.first ?: "${d.minSize} B"}") },
                    )
                    DropdownMenu(expanded = sizeMenu, onDismissRequest = { sizeMenu = false }) {
                        MinSizes.forEach { (label, bytes) ->
                            DropdownMenuItem(text = { Text(label) }, onClick = { sizeMenu = false; vm.setDupeMinSize(bytes) })
                        }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (d.running) {
                    OutlinedButton(onClick = vm::stopDuplicateScan) { Text("Stop") }
                } else {
                    Button(onClick = vm::startDuplicateScan, enabled = d.rootPath.isNotEmpty()) {
                        Text(if (d.started) "Scan again" else "Start scan")
                    }
                }
                Text(
                    when {
                        d.running && d.phase == 0 -> "Listing files… ${d.scanned}"
                        d.running -> "Comparing files… ${d.groups.size} group${if (d.groups.size == 1) "" else "s"} so far"
                        d.started -> "${d.groups.size} group${if (d.groups.size == 1) "" else "s"} · ${formatSize(d.wasted)} could be freed"
                        else -> "Finds files with identical content. Nothing is deleted without your confirmation."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
            }
            if (d.running) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        if (d.started && !d.running && d.groups.isEmpty()) {
            Box(Modifier.weight(1f)) { CenterMessage("No duplicates found") }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                d.groups.forEachIndexed { gi, g ->
                    item(key = "h$gi") {
                        Text(
                            "${g.paths.size} copies · ${formatSize(g.size)} each",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow).padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                    }
                    items(g.paths, key = { "$gi|$it" }) { p ->
                        Row(
                            Modifier.fillMaxWidth().clickable { vm.toggleDupe(p) }.heightIn(min = 52.dp).padding(start = 8.dp, end = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = p in d.selected, onCheckedChange = { vm.toggleDupe(p) })
                            Column(Modifier.weight(1f)) {
                                Text(File(p).name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    File(p).parent.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
        if (d.groups.isNotEmpty()) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Row(
                    Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = vm::selectDuplicateExtras) { Text("Select extras") }
                    TextButton(onClick = vm::clearDuplicateSelection, enabled = d.selected.isNotEmpty()) { Text("Clear") }
                    Box(Modifier.weight(1f))
                    Button(onClick = vm::requestDeleteDuplicates, enabled = d.selected.isNotEmpty()) {
                        Text("Delete ${d.selected.size}")
                    }
                }
            }
        } else {
            Box(Modifier.padding(bottom = bottom))
        }
    }
}
