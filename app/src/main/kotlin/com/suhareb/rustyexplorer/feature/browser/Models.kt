package com.suhareb.rustyexplorer.feature.browser

import com.suhareb.rustyexplorer.core.filesystem.ConflictPolicy
import com.suhareb.rustyexplorer.core.filesystem.OpProgress
import com.suhareb.rustyexplorer.core.storage.DirectStorageProvider
import com.suhareb.rustyexplorer.core.storage.StorageEntry
import com.suhareb.rustyexplorer.data.StorageRoot

enum class Destination { HOME, BROWSE, RECENT }

enum class ViewMode { LIST, GRID }

enum class SortField(val label: String) { NAME("Name"), DATE("Date"), SIZE("Size"), TYPE("Type") }

data class SortSpec(
    val field: SortField = SortField.NAME,
    val ascending: Boolean = true,
    val foldersFirst: Boolean = true,
)

data class Crumb(val label: String, val location: String)

data class SearchSpec(
    val query: String = "",
    val extensions: Set<String> = emptySet(),
    /** Set for category searches from Home (e.g. "Images"). */
    val label: String? = null,
)

data class TabState(
    val id: Long,
    val providerId: String = DirectStorageProvider.ID,
    /** Folder history of this tab; the last crumb is the current folder. */
    val crumbs: List<Crumb>,
    val listing: List<StorageEntry> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
    val search: SearchSpec? = null,
    val results: List<StorageEntry> = emptyList(),
    val searching: Boolean = false,
    val resultsCapped: Boolean = false,
    val selection: Set<String> = emptySet(),
) {
    val location: String get() = crumbs.last().location
    val canModify: Boolean get() = providerId == DirectStorageProvider.ID
    val title: String
        get() = search?.let { it.label ?: "Search" } ?: crumbs.last().label
}

data class Clipboard(val paths: List<String>, val move: Boolean)

data class OpUi(val label: String, val progress: OpProgress)

data class UiMessage(val id: Long, val text: String)

sealed interface DialogState {
    data class Rename(val entry: StorageEntry) : DialogState
    data object NewFolder : DialogState
    data class Delete(val paths: List<String>) : DialogState
    data class Conflict(val names: List<String>) : DialogState
    data class Properties(val entry: StorageEntry, val canHash: Boolean) : DialogState
    data class Report(val title: String, val lines: List<String>) : DialogState
}

sealed interface UiEffect {
    data class OpenFile(val path: String) : UiEffect
    data class Share(val paths: List<String>) : UiEffect
}

data class ExplorerState(
    val destination: Destination = Destination.HOME,
    val roots: List<StorageRoot> = emptyList(),
    val hasAccess: Boolean = false,
    val tabs: List<TabState> = emptyList(),
    val activeTab: Int = 0,
    val clipboard: Clipboard? = null,
    val op: OpUi? = null,
    val dialog: DialogState? = null,
    val message: UiMessage? = null,
    val recents: List<StorageEntry> = emptyList(),
) {
    val tab: TabState? get() = tabs.getOrNull(activeTab)
}

/** Home-screen file groups, found by extension with the Rust search. */
enum class FileCategory(val label: String, val extensions: Set<String>) {
    IMAGES("Images", setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif", "svg", "tif", "tiff")),
    VIDEOS("Videos", setOf("mp4", "mkv", "webm", "avi", "mov", "3gp", "m4v", "flv", "wmv")),
    AUDIO("Audio", setOf("mp3", "wav", "flac", "aac", "ogg", "m4a", "opus", "wma", "amr")),
    DOCUMENTS("Documents", setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "rtf", "odt", "ods", "odp", "csv", "epub")),
    ARCHIVES("Archives", setOf("zip", "7z", "rar", "tar", "gz", "tgz", "bz2", "xz", "zst"));

    companion object {
        fun of(name: String): FileCategory? {
            val ext = extensionOf(name)
            return entries.firstOrNull { ext in it.extensions }
        }
    }
}

fun extensionOf(name: String): String =
    if ('.' in name) name.substringAfterLast('.').lowercase() else ""

fun sortEntries(list: List<StorageEntry>, spec: SortSpec): List<StorageEntry> {
    val byName = Comparator<StorageEntry> { a, b -> String.CASE_INSENSITIVE_ORDER.compare(a.name, b.name) }
    val base: Comparator<StorageEntry> = when (spec.field) {
        SortField.NAME -> byName
        SortField.DATE -> compareBy<StorageEntry> { it.modifiedMillis }.then(byName)
        SortField.SIZE -> compareBy<StorageEntry> { it.size }.then(byName)
        SortField.TYPE -> compareBy<StorageEntry> { extensionOf(it.name) }.then(byName)
    }
    val directed = if (spec.ascending) base else base.reversed()
    val dirsFirst = Comparator<StorageEntry> { a, b ->
        if (spec.foldersFirst) b.isDirectory.compareTo(a.isDirectory) else 0
    }
    return list.sortedWith(dirsFirst.then(directed))
}

fun visibleEntries(tab: TabState, showHidden: Boolean, sort: SortSpec): List<StorageEntry> {
    val base = if (tab.search != null) tab.results else tab.listing
    val filtered = if (showHidden) base else base.filterNot { it.name.startsWith(".") }
    return sortEntries(filtered, sort)
}

/** Breadcrumbs for an absolute path, rooted at the longest matching storage volume. */
fun crumbsFor(path: String, roots: List<StorageRoot>): List<Crumb> {
    val clean = path.trimEnd('/').ifEmpty { "/" }
    val root = roots
        .filter { clean == it.path.trimEnd('/') || clean.startsWith(it.path.trimEnd('/') + "/") }
        .maxByOrNull { it.path.length }
        ?: return listOf(Crumb(clean.substringAfterLast('/').ifEmpty { "/" }, clean))
    val base = root.path.trimEnd('/')
    val crumbs = mutableListOf(Crumb(root.label, base))
    var cur = base
    clean.removePrefix(base).split('/').filter { it.isNotEmpty() }.forEach { seg ->
        cur = "$cur/$seg"
        crumbs += Crumb(seg, cur)
    }
    return crumbs
}

fun conflictLabel(p: ConflictPolicy): String = when (p) {
    ConflictPolicy.SKIP -> "Skip"
    ConflictPolicy.REPLACE -> "Replace"
    ConflictPolicy.KEEP_BOTH -> "Keep both"
}
