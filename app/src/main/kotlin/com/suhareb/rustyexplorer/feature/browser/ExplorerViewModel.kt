package com.suhareb.rustyexplorer.feature.browser

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.suhareb.rustyexplorer.core.filesystem.ConflictPolicy
import com.suhareb.rustyexplorer.core.filesystem.FileJob
import com.suhareb.rustyexplorer.core.filesystem.FileJobs
import com.suhareb.rustyexplorer.core.filesystem.OpKind
import com.suhareb.rustyexplorer.core.filesystem.OpProgress
import com.suhareb.rustyexplorer.core.storage.DirectStorageProvider
import com.suhareb.rustyexplorer.core.storage.SafStorageProvider
import com.suhareb.rustyexplorer.core.storage.ShizukuStorageProvider
import com.suhareb.rustyexplorer.core.storage.StorageEntry
import com.suhareb.rustyexplorer.core.storage.StorageProvider
import com.suhareb.rustyexplorer.data.Prefs
import com.suhareb.rustyexplorer.data.PrefsRepository
import com.suhareb.rustyexplorer.data.StorageAccess
import com.suhareb.rustyexplorer.data.StorageRoots
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ExplorerViewModel(app: Application) : AndroidViewModel(app) {
    private val direct = DirectStorageProvider()
    private val providers: Map<String, StorageProvider> =
        listOf(direct, SafStorageProvider(app), ShizukuStorageProvider()).associateBy { it.id }
    private val repo = PrefsRepository(app)

    val prefs: StateFlow<Prefs> = repo.flow.stateIn(viewModelScope, SharingStarted.Eagerly, Prefs())

    private val _state = MutableStateFlow(ExplorerState())
    val state: StateFlow<ExplorerState> = _state.asStateFlow()

    private val _effects = MutableSharedFlow<UiEffect>(extraBufferCapacity = 8)
    val effects: SharedFlow<UiEffect> = _effects.asSharedFlow()

    private var nextTabId = 1L
    private var nextMessageId = 1L
    private val listJobs = HashMap<Long, Job>()
    private val searchJobs = HashMap<Long, Job>()
    private var activeJob: FileJob? = null

    init {
        val roots = StorageRoots.detect(app)
        val firstTab = roots.firstOrNull()?.let { TabState(id = nextTabId++, crumbs = crumbsFor(it.path, roots)) }
        _state.value = ExplorerState(
            roots = roots,
            hasAccess = StorageAccess.hasAll(app),
            tabs = listOfNotNull(firstTab),
        )
        firstTab?.let { loadTab(it.id) }
        viewModelScope.launch {
            prefs.map { it.recents }.distinctUntilChanged().collect { refreshRecents(it) }
        }
    }

    // ---- lifecycle -----------------------------------------------------------------------

    /** Called when the app returns to the foreground (e.g. after the permission screen). */
    fun onResume() {
        val has = StorageAccess.hasAll(getApplication<Application>())
        val changed = has != _state.value.hasAccess
        _state.update { it.copy(hasAccess = has) }
        refreshRoots()
        if (changed) _state.value.tabs.forEach { loadTab(it.id) }
    }

    private fun refreshRoots() {
        viewModelScope.launch {
            val roots = withContext(Dispatchers.IO) { StorageRoots.detect(getApplication<Application>()) }
            _state.update { it.copy(roots = roots) }
        }
    }

    private fun refreshRecents(paths: List<String>) {
        viewModelScope.launch {
            val entries = withContext(Dispatchers.IO) {
                paths.mapNotNull { p ->
                    val f = File(p)
                    if (f.isFile) StorageEntry(f.name, p, false, false, f.length(), f.lastModified()) else null
                }
            }
            _state.update { it.copy(recents = entries) }
        }
    }

    // ---- navigation ----------------------------------------------------------------------

    fun setDestination(d: Destination) = _state.update { it.copy(destination = d) }

    /** Back press: returns true if it consumed the event. */
    fun back(): Boolean {
        val s = _state.value
        if (s.destination == Destination.HOME) return false
        val tab = s.tab
        if (s.destination == Destination.BROWSE && tab != null) {
            when {
                tab.selection.isNotEmpty() -> clearSelection()
                tab.search != null -> closeSearch()
                tab.crumbs.size > 1 -> navigate(tab.id, tab.crumbs.dropLast(1))
                else -> setDestination(Destination.HOME)
            }
            return true
        }
        setDestination(Destination.HOME)
        return true
    }

    fun goUp() {
        val t = _state.value.tab ?: return
        if (t.crumbs.size > 1) navigate(t.id, t.crumbs.dropLast(1))
    }

    fun navigateToCrumb(index: Int) {
        val t = _state.value.tab ?: return
        if (index in 0 until t.crumbs.lastIndex) navigate(t.id, t.crumbs.take(index + 1))
    }

    /** Opens [path] (a folder) in the active tab and switches to Browse. */
    fun openPath(path: String) {
        val s = _state.value
        val crumbs = crumbsFor(path, s.roots)
        val tab = s.tab
        if (tab == null) {
            addTab(crumbs)
        } else {
            navigate(tab.id, crumbs, DirectStorageProvider.ID)
        }
        setDestination(Destination.BROWSE)
    }

    fun openCategory(category: FileCategory, rootPath: String) {
        val tab = addTab(crumbsFor(rootPath, _state.value.roots))
        updateTab(tab.id) { it.copy(search = SearchSpec("", category.extensions, category.label)) }
        setDestination(Destination.BROWSE)
        runSearch(tab.id, debounce = false)
    }

    fun openSaf(uri: Uri) {
        try {
            getApplication<Application>().contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (_: SecurityException) {
            // Persisting is optional for this session.
        }
        val label = DocumentsContract.getTreeDocumentId(uri)
            .substringAfter(':').substringAfterLast('/').ifEmpty { "Storage" }
        addTab(listOf(Crumb(label, uri.toString())), SafStorageProvider.ID)
        setDestination(Destination.BROWSE)
    }

    fun open(entry: StorageEntry) {
        val tab = _state.value.tab ?: return
        if (entry.isDirectory) {
            val crumbs = if (tab.search != null && tab.canModify) {
                crumbsFor(entry.id, _state.value.roots)
            } else {
                tab.crumbs + Crumb(entry.name, entry.id)
            }
            navigate(tab.id, crumbs)
        } else if (tab.canModify) {
            openFile(entry.id)
        } else {
            showMessage("Opening files from granted folders isn't supported yet.")
        }
    }

    fun openFile(path: String) {
        viewModelScope.launch { repo.addRecent(path) }
        _effects.tryEmit(UiEffect.OpenFile(path))
    }

    // ---- tabs ----------------------------------------------------------------------------

    private fun addTab(crumbs: List<Crumb>, providerId: String = DirectStorageProvider.ID): TabState {
        val tab = TabState(id = nextTabId++, providerId = providerId, crumbs = crumbs)
        _state.update { it.copy(tabs = it.tabs + tab, activeTab = it.tabs.size) }
        loadTab(tab.id)
        return tab
    }

    /** New tab showing the same folder as the current one. */
    fun duplicateTab() {
        val t = _state.value.tab ?: return
        addTab(t.crumbs, t.providerId)
    }

    fun selectTab(index: Int) = _state.update { if (index in it.tabs.indices) it.copy(activeTab = index) else it }

    fun closeTab(id: Long) {
        listJobs.remove(id)?.cancel()
        searchJobs.remove(id)?.cancel()
        _state.update { s ->
            if (s.tabs.size <= 1) return@update s
            val idx = s.tabs.indexOfFirst { it.id == id }
            if (idx < 0) return@update s
            val tabs = s.tabs.filterNot { it.id == id }
            val active = when {
                idx < s.activeTab -> s.activeTab - 1
                idx == s.activeTab -> minOf(idx, tabs.lastIndex)
                else -> s.activeTab
            }
            s.copy(tabs = tabs, activeTab = active)
        }
    }

    private fun updateTab(id: Long, f: (TabState) -> TabState) = _state.update { s ->
        s.copy(tabs = s.tabs.map { if (it.id == id) f(it) else it })
    }

    private fun navigate(id: Long, crumbs: List<Crumb>, providerId: String? = null) {
        searchJobs.remove(id)?.cancel()
        updateTab(id) {
            it.copy(
                crumbs = crumbs,
                providerId = providerId ?: it.providerId,
                search = null, results = emptyList(), searching = false, resultsCapped = false,
                selection = emptySet(),
            )
        }
        loadTab(id)
    }

    private fun loadTab(id: Long) {
        val tab = _state.value.tabs.firstOrNull { it.id == id } ?: return
        val provider = providers.getValue(tab.providerId)
        listJobs.remove(id)?.cancel()
        updateTab(id) { it.copy(loading = true, error = null) }
        listJobs[id] = viewModelScope.launch {
            val r = provider.list(tab.location)
            updateTab(id) { t ->
                r.fold(
                    onSuccess = { t.copy(listing = it, loading = false, error = null) },
                    onFailure = { t.copy(listing = emptyList(), loading = false, error = it.message ?: it.toString()) },
                )
            }
        }
    }

    fun refresh() {
        _state.value.tab?.let { loadTab(it.id) }
    }

    private fun refreshAllTabs() = _state.value.tabs.forEach { t ->
        updateTab(t.id) { it.copy(selection = emptySet()) }
        loadTab(t.id)
    }

    // ---- selection -----------------------------------------------------------------------

    fun toggleSelect(id: String) {
        val t = _state.value.tab ?: return
        if (!t.canModify) return
        updateTab(t.id) { it.copy(selection = if (id in it.selection) it.selection - id else it.selection + id) }
    }

    fun selectAll(ids: List<String>) {
        val t = _state.value.tab ?: return
        updateTab(t.id) { it.copy(selection = ids.toSet()) }
    }

    fun clearSelection() {
        val t = _state.value.tab ?: return
        updateTab(t.id) { it.copy(selection = emptySet()) }
    }

    private fun selectedEntries(): List<StorageEntry> {
        val t = _state.value.tab ?: return emptyList()
        val all = if (t.search != null) t.results else t.listing
        return all.filter { it.id in t.selection }
    }

    // ---- search --------------------------------------------------------------------------

    fun openSearch() {
        val t = _state.value.tab ?: return
        if (!t.canModify) return
        updateTab(t.id) { it.copy(search = SearchSpec(), results = emptyList(), selection = emptySet()) }
    }

    fun closeSearch() {
        val t = _state.value.tab ?: return
        searchJobs.remove(t.id)?.cancel()
        updateTab(t.id) {
            it.copy(search = null, results = emptyList(), searching = false, resultsCapped = false, selection = emptySet())
        }
    }

    fun setQuery(text: String) {
        val t = _state.value.tab ?: return
        updateTab(t.id) { it.copy(search = (it.search ?: SearchSpec()).copy(query = text)) }
        runSearch(t.id, debounce = true)
    }

    private fun runSearch(id: Long, debounce: Boolean) {
        searchJobs.remove(id)?.cancel()
        val tab = _state.value.tabs.firstOrNull { it.id == id } ?: return
        val spec = tab.search ?: return
        if (spec.query.isBlank() && spec.extensions.isEmpty()) {
            updateTab(id) { it.copy(results = emptyList(), searching = false, resultsCapped = false) }
            return
        }
        val hidden = prefs.value.showHidden
        val root = tab.location
        searchJobs[id] = viewModelScope.launch {
            if (debounce) delay(250)
            updateTab(id) { it.copy(results = emptyList(), searching = true, resultsCapped = false) }
            var count = 0
            try {
                FileJobs.search(root, spec.query.trim(), spec.extensions, hidden)
                    .takeWhile { count < MAX_RESULTS }
                    .collect { batch ->
                        count += batch.hits.size
                        updateTab(id) { it.copy(results = it.results + batch.hits) }
                    }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                updateTab(id) { it.copy(error = e.message ?: e.toString()) }
            }
            updateTab(id) { it.copy(searching = false, resultsCapped = count >= MAX_RESULTS) }
        }
    }

    // ---- clipboard & operations -----------------------------------------------------------

    fun copySelection() = setClipboard(move = false)

    fun cutSelection() = setClipboard(move = true)

    private fun setClipboard(move: Boolean) {
        val paths = selectedEntries().map { it.id }
        if (paths.isEmpty()) return
        _state.update { it.copy(clipboard = Clipboard(paths, move)) }
        clearSelection()
        showMessage("${paths.size} item${if (paths.size == 1) "" else "s"} ready to ${if (move) "move" else "copy"}")
    }

    fun clearClipboard() = _state.update { it.copy(clipboard = null) }

    fun pasteHere() {
        val s = _state.value
        val clip = s.clipboard ?: return
        val tab = s.tab ?: return
        if (!tab.canModify || tab.search != null) {
            showMessage("Open a folder to paste into")
            return
        }
        viewModelScope.launch {
            val existing = direct.list(tab.location).getOrNull()?.map { it.name }?.toSet().orEmpty()
            val conflicts = clip.paths.map { File(it).name }.filter { it in existing }
            if (conflicts.isEmpty()) {
                startOp(if (clip.move) OpKind.MOVE else OpKind.COPY, clip.paths, tab.location, ConflictPolicy.SKIP)
            } else {
                _state.update { it.copy(dialog = DialogState.Conflict(conflicts)) }
            }
        }
    }

    /** Answer to the conflict dialog; null cancels the paste. */
    fun resolveConflict(policy: ConflictPolicy?) {
        val s = _state.value
        val clip = s.clipboard
        val tab = s.tab
        dismissDialog()
        if (policy == null || clip == null || tab == null) return
        startOp(if (clip.move) OpKind.MOVE else OpKind.COPY, clip.paths, tab.location, policy)
    }

    fun requestDelete() {
        val paths = selectedEntries().map { it.id }
        if (paths.isNotEmpty()) _state.update { it.copy(dialog = DialogState.Delete(paths)) }
    }

    fun confirmDelete(paths: List<String>) {
        dismissDialog()
        startOp(OpKind.DELETE, paths, "", ConflictPolicy.SKIP)
    }

    private fun startOp(kind: OpKind, sources: List<String>, destDir: String, policy: ConflictPolicy) {
        if (_state.value.op != null) {
            showMessage("Another operation is still running")
            return
        }
        val n = sources.size
        val items = "$n item${if (n == 1) "" else "s"}"
        val label = when (kind) {
            OpKind.COPY -> "Copying $items"
            OpKind.MOVE -> "Moving $items"
            OpKind.DELETE -> "Deleting $items"
            OpKind.SCAN -> "Scanning"
        }
        viewModelScope.launch {
            val job = try {
                FileJobs.start(kind, sources, destDir, policy)
            } catch (e: Exception) {
                showMessage(e.message ?: "Could not start the operation")
                return@launch
            }
            activeJob = job
            _state.update { it.copy(op = OpUi(label, OpProgress())) }
            var last = OpProgress()
            job.progress().collect { p ->
                last = p
                _state.update { it.copy(op = OpUi(label, p)) }
            }
            activeJob = null
            val clean = last.errors.isEmpty() && !last.cancelled
            _state.update {
                it.copy(op = null, clipboard = if (kind == OpKind.MOVE && clean) null else it.clipboard)
            }
            refreshAllTabs()
            refreshRoots()
            report(kind, items, last)
        }
    }

    private fun report(kind: OpKind, items: String, p: OpProgress) {
        val verb = when (kind) {
            OpKind.COPY -> "Copied"
            OpKind.MOVE -> "Moved"
            OpKind.DELETE -> "Deleted"
            OpKind.SCAN -> ""
        }
        val skipped = if (p.skipped > 0) " · ${p.skipped} skipped" else ""
        when {
            p.cancelled -> showMessage("Cancelled")
            p.errors.isNotEmpty() || p.warnings.isNotEmpty() -> {
                val lines = p.errors.map { "✗ $it" } + p.warnings.map { "! $it" }
                val title = if (p.errors.isNotEmpty()) "Some items failed" else "Finished with notes"
                _state.update { it.copy(dialog = DialogState.Report(title, lines)) }
            }
            else -> showMessage("$verb $items$skipped")
        }
    }

    fun cancelOp() {
        activeJob?.cancel()
    }

    // ---- single-item actions --------------------------------------------------------------

    fun requestRename() {
        val e = selectedEntries().singleOrNull() ?: return
        _state.update { it.copy(dialog = DialogState.Rename(e)) }
    }

    fun rename(entry: StorageEntry, newName: String) {
        dismissDialog()
        viewModelScope.launch {
            FileJobs.rename(entry.id, newName.trim()).onFailure { showMessage("Rename failed: ${it.message}") }
            refreshAllTabs()
        }
    }

    fun requestNewFolder() {
        val t = _state.value.tab ?: return
        if (t.canModify && t.search == null) _state.update { it.copy(dialog = DialogState.NewFolder) }
    }

    fun createFolder(name: String) {
        val t = _state.value.tab ?: return
        dismissDialog()
        viewModelScope.launch {
            FileJobs.createFolder(t.location, name.trim()).onFailure { showMessage("Could not create folder: ${it.message}") }
            refreshAllTabs()
        }
    }

    fun requestProperties() {
        val e = selectedEntries().singleOrNull() ?: return
        _state.update { it.copy(dialog = DialogState.Properties(e, canHash = _state.value.tab?.canModify == true)) }
    }

    fun shareSelection() {
        val entries = selectedEntries()
        val files = entries.filter { !it.isDirectory }.map { it.id }
        if (files.isEmpty()) {
            showMessage("Select files to share; folders can't be shared")
            return
        }
        if (files.size < entries.size) showMessage("Folders were left out of the share")
        _effects.tryEmit(UiEffect.Share(files))
        clearSelection()
    }

    fun dismissDialog() = _state.update { it.copy(dialog = null) }

    // ---- preferences ----------------------------------------------------------------------

    fun setViewMode(m: ViewMode) { viewModelScope.launch { repo.setViewMode(m) } }
    fun setGridSize(n: Int) { viewModelScope.launch { repo.setGridSize(n) } }
    fun setSort(s: SortSpec) { viewModelScope.launch { repo.setSort(s) } }
    fun setShowHidden(v: Boolean) { viewModelScope.launch { repo.setShowHidden(v) } }
    fun toggleFavourite(path: String) { viewModelScope.launch { repo.toggleFavourite(path) } }
    fun clearRecents() { viewModelScope.launch { repo.clearRecents() } }

    // ---- messages -------------------------------------------------------------------------

    fun showMessage(text: String) {
        _state.update { it.copy(message = UiMessage(nextMessageId++, text)) }
    }

    fun consumeMessage(id: Long) = _state.update {
        if (it.message?.id == id) it.copy(message = null) else it
    }

    override fun onCleared() {
        activeJob?.cancel()
        super.onCleared()
    }

    companion object {
        const val MAX_RESULTS = 10_000
    }
}
