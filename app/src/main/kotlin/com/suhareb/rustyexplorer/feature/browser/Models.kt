package com.suhareb.rustyexplorer.feature.browser

import com.suhareb.rustyexplorer.core.filesystem.ArchiveItem
import com.suhareb.rustyexplorer.core.filesystem.CategoryStat
import com.suhareb.rustyexplorer.core.filesystem.ConflictPolicy
import com.suhareb.rustyexplorer.core.filesystem.DupeGroup
import com.suhareb.rustyexplorer.core.filesystem.OpProgress
import com.suhareb.rustyexplorer.core.storage.DirectStorageProvider
import com.suhareb.rustyexplorer.core.storage.StorageEntry
import com.suhareb.rustyexplorer.core.network.ConnectionProfile
import com.suhareb.rustyexplorer.core.network.HostKeyIssue
import com.suhareb.rustyexplorer.core.update.ReleaseInfo
import com.suhareb.rustyexplorer.data.StorageRoot
import com.suhareb.rustyexplorer.shizuku.ShizukuState

enum class Destination { HOME, BROWSE, RECENT, ANALYZER, DUPLICATES, NETWORK, TRANSFERS, SETTINGS }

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
    val minSize: Long? = null,
    val maxSize: Long? = null,
    /** Only items modified within this many days. */
    val withinDays: Int? = null,
) {
    val hasCriteria: Boolean
        get() = query.isNotBlank() || extensions.isNotEmpty() || minSize != null || maxSize != null || withinDays != null
}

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
    /** Browsing a server (SMB, FTP, SFTP, WebDAV) instead of local storage. */
    val isRemote: Boolean get() = providerId.startsWith(REMOTE_PREFIX)
    val canModify: Boolean get() = providerId == DirectStorageProvider.ID || isRemote
    val title: String
        get() = search?.let { it.label ?: "Search" } ?: crumbs.last().label
}

/** Remote tabs use the provider id `net:<profileId>`. */
const val REMOTE_PREFIX = "net:"

data class TrustPrompt(val profileId: String, val issue: HostKeyIssue)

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
    data class Zip(val paths: List<String>, val suggestedName: String) : DialogState
    data class BulkRename(val paths: List<String>) : DialogState
    /** Add (null) or edit a saved server connection. */
    data class Connection(val profile: ConnectionProfile?) : DialogState
}

sealed interface UiEffect {
    data class OpenFile(val path: String) : UiEffect
    data class Share(val paths: List<String>) : UiEffect
    data object RequestInstallPermission : UiEffect
    data object RequestNotifications : UiEffect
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
    val preview: PreviewState? = null,
    val archive: ArchiveState? = null,
    val analysis: AnalysisState = AnalysisState(),
    val dupes: DupeUiState = DupeUiState(),
    val shizuku: ShizukuState = ShizukuState(),
    val update: UpdateUiState = UpdateUiState(),
    val engineVersion: String? = null,
    val connections: List<ConnectionProfile> = emptyList(),
    val activeTransfers: Int = 0,
    val trust: TrustPrompt? = null,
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

// ---- previews ------------------------------------------------------------------------------

enum class PreviewKind { IMAGE, VIDEO, AUDIO, PDF, TEXT }

data class PreviewState(val path: String, val name: String, val kind: PreviewKind)

private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif")
private val VIDEO_EXT = setOf("mp4", "mkv", "webm", "3gp", "m4v", "mov")
private val AUDIO_EXT = setOf("mp3", "wav", "flac", "aac", "ogg", "m4a", "opus")
private val TEXT_EXT = setOf(
    "txt", "md", "json", "xml", "html", "htm", "css", "js", "ts", "kt", "kts", "java", "py", "rs", "go", "c", "cpp",
    "h", "hpp", "cs", "sh", "yml", "yaml", "toml", "ini", "csv", "log", "conf", "properties", "gradle", "sql",
    "swift", "rb", "php", "lua", "bat", "gitignore",
)

/** Which built-in previewer handles [name], or null if it should open in another app. */
fun previewKindOf(name: String): PreviewKind? {
    val ext = extensionOf(name)
    return when {
        ext in IMAGE_EXT -> PreviewKind.IMAGE
        ext in VIDEO_EXT -> PreviewKind.VIDEO
        ext in AUDIO_EXT -> PreviewKind.AUDIO
        ext == "pdf" -> PreviewKind.PDF
        ext in TEXT_EXT -> PreviewKind.TEXT
        else -> null
    }
}

// ---- archives ------------------------------------------------------------------------------

private val ARCHIVE_SUFFIXES = listOf(".tar.gz", ".tgz", ".tar", ".gz", ".7z", ".zip", ".jar", ".apk", ".cbz")

fun isArchiveName(name: String): Boolean = name.lowercase().let { n -> ARCHIVE_SUFFIXES.any { n.endsWith(it) } }

/** Folder name used when extracting: the archive name without its extension. */
fun archiveStem(name: String): String {
    val l = name.lowercase()
    for (s in listOf(".tar.gz", ".tgz")) if (l.endsWith(s)) return name.dropLast(s.length)
    return name.substringBeforeLast('.', name)
}

data class ArchiveState(
    val path: String,
    val name: String,
    val entries: List<ArchiveItem> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
    /** Folder inside the archive currently shown ("" = top level). */
    val dir: String = "",
    val selection: Set<String> = emptySet(),
)

/** Immediate children of [dir]; folders are synthesized from deeper paths and sorted first. */
fun archiveChildren(entries: List<ArchiveItem>, dir: String): List<ArchiveItem> {
    val prefix = if (dir.isEmpty()) "" else "$dir/"
    val folders = LinkedHashMap<String, Long>()
    val files = ArrayList<ArchiveItem>()
    for (e in entries) {
        if (!e.path.startsWith(prefix) || e.path == dir) continue
        val rel = e.path.removePrefix(prefix)
        if (rel.isEmpty()) continue
        val slash = rel.indexOf('/')
        when {
            slash >= 0 -> {
                val p = prefix + rel.substring(0, slash)
                folders[p] = (folders[p] ?: 0L) + if (e.isDirectory) 0L else e.size
            }
            e.isDirectory -> if (e.path !in folders) folders[e.path] = 0L
            else -> files += e
        }
    }
    val dirs = folders.map { (p, size) -> ArchiveItem(p, p.substringAfterLast('/'), true, size, 0L, 0L) }
        .sortedBy { it.name.lowercase() }
    return dirs + files.sortedBy { it.name.lowercase() }
}

// ---- analyzer & duplicates -----------------------------------------------------------------

data class AnalysisState(
    val rootPath: String = "",
    val stats: List<CategoryStat> = emptyList(),
    val running: Boolean = false,
)

data class DupeUiState(
    val rootPath: String = "",
    val minSize: Long = 1024L,
    val running: Boolean = false,
    val started: Boolean = false,
    val scanned: Long = 0,
    val phase: Int = 0,
    val groups: List<DupeGroup> = emptyList(),
    val wasted: Long = 0,
    val selected: Set<String> = emptySet(),
)

// ---- self-update ---------------------------------------------------------------------------

enum class UpdatePhase { IDLE, CHECKING, UP_TO_DATE, AVAILABLE, DOWNLOADING, READY, ERROR }

data class UpdateUiState(
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val release: ReleaseInfo? = null,
    val downloaded: Long = 0,
    val total: Long = -1,
    val file: String? = null,
    val message: String? = null,
    val checkedAt: Long = 0,
)
