@file:OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)

package com.suhareb.rustyexplorer.feature.browser

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suhareb.rustyexplorer.R
import com.suhareb.rustyexplorer.core.network.NetId
import com.suhareb.rustyexplorer.core.storage.StorageEntry
import com.suhareb.rustyexplorer.core.storage.isRestrictedPath
import com.suhareb.rustyexplorer.data.Prefs
import java.io.File

@Composable
fun BrowseScreen(
    state: ExplorerState,
    prefs: Prefs,
    vm: ExplorerViewModel,
    compact: Boolean,
    onMenu: () -> Unit,
) {
    val tab = state.tab
    if (tab == null) {
        CenterMessage("No storage found on this device")
        return
    }
    val entries = remember(tab.listing, tab.results, tab.search, prefs.sort, prefs.showHidden) {
        visibleEntries(tab, prefs.showHidden, prefs.sort)
    }
    Column(Modifier.fillMaxSize()) {
        TabStrip(state, vm, compact, onMenu)
        Toolbar(tab, prefs, entries, vm)
        val searchSpec = tab.search
        if (searchSpec != null && tab.selection.isEmpty()) SearchFilters(searchSpec, vm)
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        if (isRestrictedPath(tab.location) && state.shizuku.ready) {
            Text(
                "Showing this folder through Shizuku (${state.shizuku.modeLabel})",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        Box(Modifier.fillMaxWidth().height(3.dp)) {
            if (tab.loading || tab.searching) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            val search = tab.search
            when {
                tab.error != null && isRestrictedPath(tab.location) && !state.shizuku.ready -> ShizukuHint(vm)
                tab.error != null -> CenterMessage(tab.error, isError = true)
                search != null && entries.isEmpty() -> CenterMessage(
                    when {
                        tab.searching -> "Searching…"
                        search.query.isBlank() && search.extensions.isEmpty() ->
                            "Type to search in ${tab.crumbs.last().label}"
                        else -> "No matches"
                    }
                )
                !tab.loading && entries.isEmpty() -> CenterMessage("This folder is empty")
                prefs.viewMode == ViewMode.GRID -> EntryGrid(entries, tab, prefs, vm)
                else -> EntryList(entries, tab, vm)
            }
        }
        if (tab.resultsCapped) {
            Text(
                "Showing the first ${ExplorerViewModel.MAX_RESULTS} results. Refine your search to narrow them.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }
        PasteBar(state.clipboard, tab, vm)
    }
}

// ---- tabs ------------------------------------------------------------------------------------

@Composable
private fun TabStrip(state: ExplorerState, vm: ExplorerViewModel, compact: Boolean, onMenu: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.statusBarsPadding().height(40.dp), verticalAlignment = Alignment.CenterVertically) {
            if (compact) IconAction(R.drawable.ic_menu, "Open navigation", onMenu)
            Row(Modifier.weight(1f).fillMaxHeight().horizontalScroll(rememberScrollState())) {
                state.tabs.forEachIndexed { i, t ->
                    val selected = i == state.activeTab
                    val closable = state.tabs.size > 1
                    Row(
                        Modifier
                            .fillMaxHeight()
                            .background(if (selected) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent)
                            .clickable { vm.selectTab(i) }
                            .padding(start = 12.dp, end = if (closable) 4.dp else 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            t.title,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 140.dp),
                            color = if (selected) MaterialTheme.colorScheme.onSurface
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (closable) {
                            IconButton(onClick = { vm.closeTab(t.id) }, modifier = Modifier.size(32.dp)) {
                                Icon(painterResource(R.drawable.ic_close), "Close tab", Modifier.size(14.dp))
                            }
                        }
                    }
                }
            }
            IconAction(R.drawable.ic_add, "New tab", vm::duplicateTab)
        }
    }
}

// ---- toolbar ---------------------------------------------------------------------------------

@Composable
private fun Toolbar(tab: TabState, prefs: Prefs, entries: List<StorageEntry>, vm: ExplorerViewModel) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            when {
                tab.selection.isNotEmpty() -> SelectionActions(tab, prefs, entries, vm)
                tab.search != null -> SearchField(tab, vm)
                else -> NormalActions(tab, prefs, vm)
            }
        }
    }
}

private fun mark(label: String, on: Boolean) = (if (on) "✓  " else "     ") + label

@Composable
private fun RowScope.SelectionActions(tab: TabState, prefs: Prefs, entries: List<StorageEntry>, vm: ExplorerViewModel) {
    var menu by remember { mutableStateOf(false) }
    IconAction(R.drawable.ic_close, "Clear selection", vm::clearSelection)
    Text(
        "${tab.selection.size} selected",
        modifier = Modifier.weight(1f),
        style = MaterialTheme.typography.titleMedium,
    )
    IconAction(R.drawable.ic_copy, "Copy", vm::copySelection)
    IconAction(R.drawable.ic_cut, "Cut", vm::cutSelection)
    IconAction(R.drawable.ic_delete, "Delete", vm::requestDelete)
    Box {
        IconAction(R.drawable.ic_more_vert, "More actions", { menu = true })
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text("Select all") },
                onClick = { menu = false; vm.selectAll(entries.map { it.id }) },
            )
            DropdownMenuItem(text = { Text("Share") }, onClick = { menu = false; vm.shareSelection() })
            DropdownMenuItem(text = { Text("Compress to ZIP…") }, onClick = { menu = false; vm.requestZip() })
            if (tab.selection.size >= 2) {
                DropdownMenuItem(text = { Text("Rename multiple…") }, onClick = { menu = false; vm.requestBulkRename() })
            }
            if (tab.selection.size == 1) {
                val only = entries.firstOrNull { it.id in tab.selection }
                if (only != null && !only.isDirectory) {
                    DropdownMenuItem(text = { Text("Open with…") }, onClick = { menu = false; vm.openExternal(only.id) })
                    if (isArchiveName(only.name)) {
                        DropdownMenuItem(text = { Text("Extract here") }, onClick = { menu = false; vm.extractSelectedArchive() })
                    }
                }
                DropdownMenuItem(text = { Text("Rename") }, onClick = { menu = false; vm.requestRename() })
                DropdownMenuItem(text = { Text("Properties") }, onClick = { menu = false; vm.requestProperties() })
                val e = entries.firstOrNull { it.id in tab.selection }
                if (e != null && e.isDirectory) {
                    val fav = e.id in prefs.favourites
                    DropdownMenuItem(
                        text = { Text(if (fav) "Remove from favourites" else "Add to favourites") },
                        onClick = { menu = false; vm.toggleFavourite(e.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun RowScope.NormalActions(tab: TabState, prefs: Prefs, vm: ExplorerViewModel) {
    var menu by remember { mutableStateOf(false) }
    if (tab.crumbs.size > 1) {
        IconAction(R.drawable.ic_arrow_back, "Up one folder", vm::goUp)
    } else {
        Spacer(Modifier.width(8.dp))
    }
    Breadcrumbs(tab.crumbs, vm::navigateToCrumb, Modifier.weight(1f))
    if (tab.canModify && !tab.isRemote) IconAction(R.drawable.ic_search, "Search", vm::openSearch)
    val grid = prefs.viewMode == ViewMode.GRID
    IconAction(
        if (grid) R.drawable.ic_view_list else R.drawable.ic_grid_view,
        if (grid) "Switch to list" else "Switch to grid",
        { vm.setViewMode(if (grid) ViewMode.LIST else ViewMode.GRID) },
    )
    Box {
        IconAction(R.drawable.ic_more_vert, "Menu", { menu = true })
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            SortField.entries.forEach { f ->
                DropdownMenuItem(
                    text = { Text(mark("Sort by ${f.label.lowercase()}", prefs.sort.field == f)) },
                    onClick = { menu = false; vm.setSort(prefs.sort.copy(field = f)) },
                )
            }
            DropdownMenuItem(
                text = { Text(mark("Descending order", !prefs.sort.ascending)) },
                onClick = { menu = false; vm.setSort(prefs.sort.copy(ascending = !prefs.sort.ascending)) },
            )
            DropdownMenuItem(
                text = { Text(mark("Folders first", prefs.sort.foldersFirst)) },
                onClick = { menu = false; vm.setSort(prefs.sort.copy(foldersFirst = !prefs.sort.foldersFirst)) },
            )
            DropdownMenuItem(
                text = { Text(mark("Show hidden files", prefs.showHidden)) },
                onClick = { menu = false; vm.setShowHidden(!prefs.showHidden) },
            )
            if (grid) {
                listOf("Small tiles", "Medium tiles", "Large tiles").forEachIndexed { i, label ->
                    DropdownMenuItem(
                        text = { Text(mark(label, prefs.gridSize == i)) },
                        onClick = { menu = false; vm.setGridSize(i) },
                    )
                }
            }
            HorizontalDivider()
            if (tab.canModify) {
                DropdownMenuItem(text = { Text("New folder") }, onClick = { menu = false; vm.requestNewFolder() })
                if (!tab.isRemote) {
                    val fav = tab.location in prefs.favourites
                    DropdownMenuItem(
                        text = { Text(if (fav) "Remove folder from favourites" else "Add folder to favourites") },
                        onClick = { menu = false; vm.toggleFavourite(tab.location) },
                    )
                }
            }
            DropdownMenuItem(text = { Text("Refresh") }, onClick = { menu = false; vm.refresh() })
        }
    }
}

@Composable
private fun RowScope.SearchField(tab: TabState, vm: ExplorerViewModel) {
    val spec = tab.search ?: return
    var text by remember { mutableStateOf(spec.query) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (spec.label == null) runCatching { focus.requestFocus() } }
    IconAction(R.drawable.ic_arrow_back, "Close search", vm::closeSearch)
    Box(Modifier.weight(1f).padding(horizontal = 4.dp), contentAlignment = Alignment.CenterStart) {
        if (text.isEmpty()) {
            Text(
                spec.label?.let { "Filter ${it.lowercase()}…" } ?: "Search in ${tab.crumbs.last().label}",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        BasicTextField(
            value = text,
            onValueChange = { text = it; vm.setQuery(it) },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
        )
    }
    if (text.isNotEmpty()) {
        IconAction(R.drawable.ic_close, "Clear search text", { text = ""; vm.setQuery("") })
    }
}

@Composable
private fun Breadcrumbs(crumbs: List<Crumb>, onClick: (Int) -> Unit, modifier: Modifier) {
    val scroll = rememberScrollState()
    LaunchedEffect(scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(modifier.horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) {
        crumbs.forEachIndexed { i, c ->
            if (i > 0) Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant)
            val last = i == crumbs.lastIndex
            Box(
                Modifier
                    .clickable(enabled = !last) { onClick(i) }
                    .heightIn(min = 44.dp)
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    c.label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (last) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                )
            }
        }
    }
}

// ---- file list & grid ------------------------------------------------------------------------

@Composable
private fun EntryList(entries: List<StorageEntry>, tab: TabState, vm: ExplorerViewModel) {
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = bottom)) {
        items(entries, key = { it.id }) { e ->
            EntryRow(e, e.id in tab.selection, tab.selection.isNotEmpty(), tab.search != null, tab.canModify, vm)
        }
    }
}

@Composable
private fun EntryRow(
    e: StorageEntry,
    selected: Boolean,
    selecting: Boolean,
    showPath: Boolean,
    canSelect: Boolean,
    vm: ExplorerViewModel,
) {
    val haptic = LocalHapticFeedback.current
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f) else Color.Transparent)
            .combinedClickable(
                onClick = { if (selecting) vm.toggleSelect(e.id) else vm.open(e) },
                onLongClick = {
                    if (canSelect) {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        vm.toggleSelect(e.id)
                    }
                },
            )
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (selecting) {
            Checkbox(checked = selected, onCheckedChange = null, modifier = Modifier.size(20.dp))
        } else {
            Thumb(e, mediaSize = 32.dp, iconSize = 20.dp)
        }
        Column(Modifier.weight(1f)) {
            Text(e.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (showPath) {
                Text(
                    File(e.id).parent.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            if (!e.isDirectory && !e.isSymlink) {
                Text(formatSize(e.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(formatDate(e.modifiedMillis), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun EntryGrid(entries: List<StorageEntry>, tab: TabState, prefs: Prefs, vm: ExplorerViewModel) {
    val minTile = when (prefs.gridSize) { 0 -> 88.dp; 1 -> 112.dp; else -> 144.dp }
    val iconSize = when (prefs.gridSize) { 0 -> 32.dp; 1 -> 40.dp; else -> 52.dp }
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val haptic = LocalHapticFeedback.current
    val selecting = tab.selection.isNotEmpty()
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minTile),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 8.dp, top = 8.dp, end = 8.dp, bottom = 8.dp + bottom),
    ) {
        items(entries, key = { it.id }) { e ->
            val selected = e.id in tab.selection
            Column(
                Modifier
                    .padding(3.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f) else Color.Transparent)
                    .combinedClickable(
                        onClick = { if (selecting) vm.toggleSelect(e.id) else vm.open(e) },
                        onLongClick = {
                            if (tab.canModify) {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                vm.toggleSelect(e.id)
                            }
                        },
                    )
                    .padding(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box {
                    Thumb(e, mediaSize = iconSize + 16.dp, iconSize = iconSize)
                    if (selecting) {
                        Checkbox(
                            checked = selected,
                            onCheckedChange = null,
                            modifier = Modifier.align(Alignment.TopStart).size(18.dp),
                        )
                    }
                }
                Text(
                    e.name,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 4.dp),
                )
                if (prefs.gridSize >= 1 && !e.isDirectory && !e.isSymlink) {
                    Text(
                        formatSize(e.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun PasteBar(clip: Clipboard?, tab: TabState, vm: ExplorerViewModel) {
    if (clip == null || !tab.canModify || tab.search != null) return
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val n = clip.paths.size
            Text(
                "$n item${if (n == 1) "" else "s"} to ${if (clip.move) "move" else "copy"}",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
            )
            val fromServer = NetId.isNet(clip.paths.first())
            TextButton(onClick = vm::pasteHere) {
                Text(if (tab.isRemote) "Upload here" else if (fromServer) "Download here" else "Paste here")
            }
            if (tab.isRemote && !fromServer && !clip.move) {
                TextButton(onClick = vm::pasteAsZip) { Text("As ZIP") }
            }
            IconAction(R.drawable.ic_close, "Clear clipboard", vm::clearClipboard)
        }
    }
}

// ---- search filters --------------------------------------------------------------------------

private const val MB = 1_048_576L

@Composable
private fun SearchFilters(spec: SearchSpec, vm: ExplorerViewModel) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val typeOptions: List<Pair<String, FileCategory?>> =
                listOf<Pair<String, FileCategory?>>("Any" to null) + FileCategory.entries.map { it.label to it }
            val typeLabel = when {
                spec.extensions.isEmpty() -> "Any"
                else -> FileCategory.entries.firstOrNull { it.extensions == spec.extensions }?.label ?: "Custom"
            }
            ChipMenu(
                label = "Type: $typeLabel",
                active = spec.extensions.isNotEmpty(),
                options = typeOptions,
            ) { cat ->
                vm.updateSearch { it.copy(extensions = cat?.extensions ?: emptySet(), label = cat?.label) }
            }
            val sizeOptions: List<Pair<String, Pair<Long?, Long?>>> = listOf(
                "Any" to (null to null),
                "Under 1 MB" to (null to MB),
                "1 – 100 MB" to (MB to 100 * MB),
                "Over 100 MB" to (100 * MB to null),
            )
            val sizeLabel = sizeOptions.firstOrNull { it.second.first == spec.minSize && it.second.second == spec.maxSize }?.first ?: "Custom"
            ChipMenu(
                label = "Size: $sizeLabel",
                active = spec.minSize != null || spec.maxSize != null,
                options = sizeOptions,
            ) { range -> vm.updateSearch { it.copy(minSize = range.first, maxSize = range.second) } }
            val dateOptions: List<Pair<String, Int?>> = listOf("Any" to null, "Last 24 hours" to 1, "Last 7 days" to 7, "Last 30 days" to 30, "Last year" to 365)
            val dateLabel = dateOptions.firstOrNull { it.second == spec.withinDays }?.first ?: "Any"
            ChipMenu(
                label = "Modified: $dateLabel",
                active = spec.withinDays != null,
                options = dateOptions,
            ) { days -> vm.updateSearch { it.copy(withinDays = days) } }
        }
    }
}

@Composable
private fun <T> ChipMenu(label: String, active: Boolean, options: List<Pair<String, T>>, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilterChip(selected = active, onClick = { open = true }, label = { Text(label) })
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (text, value) ->
                DropdownMenuItem(text = { Text(text) }, onClick = { open = false; onPick(value) })
            }
        }
    }
}

@Composable
private fun ShizukuHint(vm: ExplorerViewModel) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            "Android hides Android/data and Android/obb from normal apps.",
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Text(
            "Rusty Explorer can show and manage them through Shizuku. It's optional and only used for these folders.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        androidx.compose.material3.Button(onClick = { vm.setDestination(Destination.SETTINGS) }) { Text("Set up Shizuku") }
    }
}
