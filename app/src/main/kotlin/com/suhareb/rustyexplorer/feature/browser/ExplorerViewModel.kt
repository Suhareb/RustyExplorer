package com.suhareb.rustyexplorer.feature.browser

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.suhareb.rustyexplorer.BuildConfig
import com.suhareb.rustyexplorer.core.filesystem.ConflictPolicy
import com.suhareb.rustyexplorer.core.filesystem.FileJob
import com.suhareb.rustyexplorer.core.filesystem.FileJobs
import com.suhareb.rustyexplorer.core.filesystem.OpKind
import com.suhareb.rustyexplorer.core.filesystem.OpProgress
import com.suhareb.rustyexplorer.core.storage.DirectStorageProvider
import com.suhareb.rustyexplorer.core.storage.SafStorageProvider
import com.suhareb.rustyexplorer.core.storage.ShizukuStorageProvider
import com.suhareb.rustyexplorer.core.storage.StorageEntry
import com.suhareb.rustyexplorer.core.filesystem.EngineCodec
import com.suhareb.rustyexplorer.core.filesystem.RustBackend
import com.suhareb.rustyexplorer.core.network.ConnectionProfile
import com.suhareb.rustyexplorer.core.network.NetId
import com.suhareb.rustyexplorer.core.network.ProfileStore
import com.suhareb.rustyexplorer.core.network.TransferItem
import com.suhareb.rustyexplorer.core.network.TransferKind
import com.suhareb.rustyexplorer.core.network.TransferManager
import com.suhareb.rustyexplorer.core.network.parseHostKeyIssue
import com.suhareb.rustyexplorer.core.storage.NetworkStorageProvider
import com.suhareb.rustyexplorer.core.storage.StorageProvider
import com.suhareb.rustyexplorer.core.storage.isRestrictedPath
import com.suhareb.rustyexplorer.core.update.UpdateManager
import com.suhareb.rustyexplorer.core.update.Versions
import com.suhareb.rustyexplorer.core.filesystem.RustEngine
import com.suhareb.rustyexplorer.shizuku.SHIZUKU_NEEDED
import com.suhareb.rustyexplorer.shizuku.ShizukuManager
import android.os.ParcelFileDescriptor
import java.io.IOException
import kotlinx.coroutines.flow.first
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
    private val network = NetworkStorageProvider()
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
    private var analysisJob: Job? = null
    private var dupeJob: Job? = null
    private var updateJob: Job? = null
    private val updater = UpdateManager(app)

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
        ShizukuManager.init(app)
        ProfileStore.init(app)
        TransferManager.init(app)
        viewModelScope.launch {
            ProfileStore.profiles.collect { list -> _state.update { it.copy(connections = list) } }
        }
        viewModelScope.launch {
            TransferManager.items.map { l -> l.count { it.isActive } }.distinctUntilChanged()
                .collect { n -> _state.update { it.copy(activeTransfers = n) } }
        }
        viewModelScope.launch {
            ShizukuManager.state.collect { sz ->
                val wasReady = _state.value.shizuku.ready
                _state.update { it.copy(shizuku = sz) }
                if (sz.ready != wasReady) {
                    // Android/data and Android/obb listings depend on Shizuku: reload them when it changes.
                    _state.value.tabs.filter { isRestrictedPath(it.location) }.forEach { loadTab(it.id) }
                }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { RustEngine.version() }.onSuccess { v -> _state.update { it.copy(engineVersion = v) } }
        }
        viewModelScope.launch {
            val p = repo.flow.first()
            val due = System.currentTimeMillis() - p.lastUpdateCheck > 12 * 3_600_000L
            if (p.autoUpdateCheck && due && updateRepoSlug(p).isNotBlank()) checkForUpdates(manual = false)
        }
    }

    // ---- lifecycle -----------------------------------------------------------------------

    /** Called when the app returns to the foreground (e.g. after the permission screen). */
    fun onResume() {
        ShizukuManager.refresh()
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

    fun setDestination(d: Destination) {
        if (d != Destination.ANALYZER) analysisJob?.cancel()
        _state.update {
            it.copy(
                destination = d,
                analysis = if (d != Destination.ANALYZER) it.analysis.copy(running = false) else it.analysis,
            )
        }
    }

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
            when {
                entry.isDirectory -> Unit
                tab.isRemote -> openRemoteFile(entry)
                isRestrictedPath(entry.id) -> openRestrictedFile(entry.id)
                else -> openAny(entry.id)
            }
        } else {
            showMessage("Opening files from granted folders isn't supported yet.")
        }
    }

    /** Archives open in the archive browser, previewable files in the previewer, the rest in another app. */
    fun openAny(path: String) {
        val name = File(path).name
        viewModelScope.launch { repo.addRecent(path) }
        val kind = previewKindOf(name)
        when {
            isArchiveName(name) -> openArchive(path)
            kind != null -> _state.update { it.copy(preview = PreviewState(path, name, kind)) }
            else -> _effects.tryEmit(UiEffect.OpenFile(path))
        }
    }

    /** Always hands the file to another app. */
    fun openExternal(path: String) {
        if (NetId.isNet(path)) {
            showMessage("Download the file first")
            return
        }
        viewModelScope.launch { repo.addRecent(path) }
        _effects.tryEmit(UiEffect.OpenFile(path))
    }

    fun sharePaths(paths: List<String>) {
        _effects.tryEmit(UiEffect.Share(paths))
    }

    /** Closes the preview or archive browser (or goes up inside the archive). Returns true if it did something. */
    fun closeOverlay(): Boolean {
        val s = _state.value
        return when {
            s.preview != null -> { _state.update { it.copy(preview = null) }; true }
            s.archive != null -> {
                if (s.archive.dir.isNotEmpty()) archiveUp() else _state.update { it.copy(archive = null) }
                true
            }
            else -> false
        }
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
        val provider = when {
            tab.isRemote -> network
            tab.providerId == DirectStorageProvider.ID && isRestrictedPath(tab.location) -> providers.getValue(ShizukuStorageProvider.ID)
            else -> providers.getValue(tab.providerId)
        }
        listJobs.remove(id)?.cancel()
        updateTab(id) { it.copy(loading = true, error = null) }
        listJobs[id] = viewModelScope.launch {
            val r = provider.list(tab.location)
            val issue = r.exceptionOrNull()?.message?.let { parseHostKeyIssue(it) }
            if (issue != null) {
                _state.update { it.copy(trust = TrustPrompt(tab.providerId.removePrefix(REMOTE_PREFIX), issue)) }
            }
            updateTab(id) { t ->
                r.fold(
                    onSuccess = { t.copy(listing = it, loading = false, error = null) },
                    onFailure = {
                        t.copy(
                            listing = emptyList(), loading = false,
                            error = if (issue != null) "Confirm the server's identity to continue." else it.message ?: it.toString(),
                        )
                    },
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
        if (t.isRemote) {
            showMessage("Search isn't available on servers yet")
            return
        }
        if (isRestrictedPath(t.location)) {
            showMessage("Search isn't available in Android/data and Android/obb yet")
            return
        }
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

    /** Changes the search type/size/date filters and re-runs the search. */
    fun updateSearch(change: (SearchSpec) -> SearchSpec) {
        val t = _state.value.tab ?: return
        updateTab(t.id) { it.copy(search = change(it.search ?: SearchSpec())) }
        runSearch(t.id, debounce = false)
    }

    private fun runSearch(id: Long, debounce: Boolean) {
        searchJobs.remove(id)?.cancel()
        val tab = _state.value.tabs.firstOrNull { it.id == id } ?: return
        val spec = tab.search ?: return
        if (!spec.hasCriteria) {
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
                val after = spec.withinDays?.let { System.currentTimeMillis() - it * 86_400_000L } ?: -1L
                FileJobs.search(
                    root, spec.query.trim(), spec.extensions, hidden,
                    minSize = spec.minSize ?: -1L, maxSize = spec.maxSize ?: -1L, afterMillis = after,
                )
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
        if (NetId.isNet(clip.paths.first()) && tab.isRemote) {
            showMessage("Copying between two servers isn't supported. Download first, then upload.")
            return
        }
        viewModelScope.launch {
            val lister: StorageProvider = when {
                tab.isRemote -> network
                isRestrictedPath(tab.location) -> providers.getValue(ShizukuStorageProvider.ID)
                else -> direct
            }
            val existing = lister.list(tab.location).getOrNull()?.map { it.name }?.toSet().orEmpty()
            val conflicts = clip.paths.map { File(it).name }.filter { it in existing }
            if (conflicts.isEmpty()) {
                performPaste(clip, tab, ConflictPolicy.SKIP)
            } else {
                _state.update { it.copy(dialog = DialogState.Conflict(conflicts)) }
            }
        }
    }

    /** Uploads local items to the open server folder as a single ZIP file. */
    fun pasteAsZip() {
        val s = _state.value
        val clip = s.clipboard ?: return
        val tab = s.tab ?: return
        if (!tab.isRemote || tab.search != null || NetId.isNet(clip.paths.first())) {
            showMessage("Open a server folder to upload into")
            return
        }
        performPaste(clip, tab, ConflictPolicy.KEEP_BOTH, zip = true)
    }

    private fun performPaste(clip: Clipboard, tab: TabState, policy: ConflictPolicy, zip: Boolean = false) {
        val fromServer = NetId.isNet(clip.paths.first())
        when {
            tab.isRemote -> enqueueUpload(clip, tab, policy, zip)
            fromServer -> enqueueDownload(clip, tab, policy)
            else -> startOp(if (clip.move) OpKind.MOVE else OpKind.COPY, clip.paths, tab.location, policy)
        }
    }

    private fun enqueueUpload(clip: Clipboard, tab: TabState, policy: ConflictPolicy, zip: Boolean) {
        val pid = tab.providerId.removePrefix(REMOTE_PREFIX)
        val profile = ProfileStore.find(pid) ?: run {
            showMessage("This connection was deleted")
            return
        }
        val zipName = if (zip) {
            (if (clip.paths.size == 1) File(clip.paths[0]).name.substringBeforeLast('.', File(clip.paths[0]).name) else "Archive") + ".zip"
        } else {
            null
        }
        val what = zipName ?: if (clip.paths.size == 1) File(clip.paths[0]).name else "${clip.paths.size} items"
        TransferManager.enqueue(
            TransferItem(
                id = 0, kind = TransferKind.UPLOAD, profileId = pid, profileName = profile.name,
                sources = clip.paths, destDir = NetId.pathOf(tab.location), label = "Upload · $what",
                policy = policy, deleteSourcesAfter = clip.move, zipName = zipName,
            )
        )
        _state.update { it.copy(clipboard = if (clip.move) null else it.clipboard) }
        showMessage("Added to Transfers")
        _effects.tryEmit(UiEffect.RequestNotifications)
    }

    private fun enqueueDownload(clip: Clipboard, tab: TabState, policy: ConflictPolicy) {
        val pid = NetId.profileOf(clip.paths.first()) ?: return
        val profile = ProfileStore.find(pid) ?: run {
            showMessage("This connection was deleted")
            return
        }
        val what = if (clip.paths.size == 1) File(clip.paths[0]).name else "${clip.paths.size} items"
        TransferManager.enqueue(
            TransferItem(
                id = 0, kind = TransferKind.DOWNLOAD, profileId = pid, profileName = profile.name,
                sources = clip.paths.map { NetId.pathOf(it) }, destDir = tab.location, label = "Download · $what",
                policy = policy, deleteSourcesAfter = clip.move,
            )
        )
        _state.update { it.copy(clipboard = if (clip.move) null else it.clipboard) }
        showMessage("Added to Transfers")
        _effects.tryEmit(UiEffect.RequestNotifications)
    }

    /** Answer to the conflict dialog; null cancels the paste. */
    fun resolveConflict(policy: ConflictPolicy?) {
        val s = _state.value
        val clip = s.clipboard
        val tab = s.tab
        dismissDialog()
        if (policy == null || clip == null || tab == null) return
        performPaste(clip, tab, policy)
    }

    fun requestDelete() {
        val paths = selectedEntries().map { it.id }
        if (paths.isNotEmpty()) _state.update { it.copy(dialog = DialogState.Delete(paths)) }
    }

    fun confirmDelete(paths: List<String>) {
        dismissDialog()
        if (paths.firstOrNull()?.let { NetId.isNet(it) } == true) {
            deleteOnServer(paths)
            return
        }
        startOp(OpKind.DELETE, paths, "", ConflictPolicy.SKIP)
    }

    private fun startOp(
        kind: OpKind,
        sources: List<String>,
        destDir: String,
        policy: ConflictPolicy,
        level: Int = 6,
        only: List<String> = emptyList(),
        label: String? = null,
    ) {
        if (_state.value.op != null) {
            showMessage("Another operation is still running")
            return
        }
        val n = sources.size
        val items = "$n item${if (n == 1) "" else "s"}"
        val title = label ?: when (kind) {
            OpKind.COPY -> "Copying $items"
            OpKind.MOVE -> "Moving $items"
            OpKind.DELETE -> "Deleting $items"
            OpKind.EXTRACT -> "Extracting"
            OpKind.ZIP -> "Creating ZIP"
            OpKind.SCAN -> "Scanning"
        }
        viewModelScope.launch {
            val job = try {
                FileJobs.start(kind, sources, destDir, policy, level, only)
            } catch (e: Exception) {
                showMessage(e.message ?: "Could not start the operation")
                return@launch
            }
            activeJob = job
            _state.update { it.copy(op = OpUi(title, OpProgress())) }
            var last = OpProgress()
            job.progress().collect { p ->
                last = p
                _state.update { it.copy(op = OpUi(title, p)) }
            }
            activeJob = null
            val clean = last.errors.isEmpty() && !last.cancelled
            _state.update {
                it.copy(op = null, clipboard = if (kind == OpKind.MOVE && clean) null else it.clipboard)
            }
            refreshAllTabs()
            refreshRoots()
            if (kind == OpKind.DELETE) pruneDupes()
            report(kind, items, last, destDir)
        }
    }

    private fun report(kind: OpKind, items: String, p: OpProgress, dest: String) {
        val skipped = if (p.skipped > 0) " · ${p.skipped} skipped" else ""
        when {
            p.cancelled -> showMessage("Cancelled")
            p.errors.isNotEmpty() || p.warnings.isNotEmpty() -> {
                val lines = p.errors.map { "✗ $it" } + p.warnings.map { "! $it" }
                val title = if (p.errors.isNotEmpty()) "Some items failed" else "Finished with notes"
                _state.update { it.copy(dialog = DialogState.Report(title, lines)) }
            }
            kind == OpKind.EXTRACT -> showMessage("Extracted ${p.files} file${if (p.files == 1L) "" else "s"} to ${File(dest).name}$skipped")
            kind == OpKind.ZIP -> showMessage("Created ${File(dest).name}$skipped")
            kind == OpKind.COPY -> showMessage("Copied $items$skipped")
            kind == OpKind.MOVE -> showMessage("Moved $items$skipped")
            kind == OpKind.DELETE -> showMessage("Deleted $items")
            else -> Unit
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
        _state.update { it.copy(dialog = DialogState.Properties(e, canHash = _state.value.tab?.canModify == true && !isRestrictedPath(e.id) && !NetId.isNet(e.id))) }
    }

    fun shareSelection() {
        val entries = selectedEntries()
        if (entries.any { NetId.isNet(it.id) }) {
            showMessage("Download files first to share them")
            return
        }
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

    // ---- archives ------------------------------------------------------------------------------

    fun openArchive(path: String) {
        _state.update { it.copy(archive = ArchiveState(path, File(path).name)) }
        viewModelScope.launch {
            val r = FileJobs.listArchive(path)
            _state.update { s ->
                val a = s.archive
                if (a == null || a.path != path) {
                    s
                } else {
                    r.fold(
                        onSuccess = { s.copy(archive = a.copy(entries = it, loading = false)) },
                        onFailure = { s.copy(archive = a.copy(loading = false, error = it.message ?: it.toString())) },
                    )
                }
            }
        }
    }

    private fun updateArchive(f: (ArchiveState) -> ArchiveState) = _state.update { s ->
        s.archive?.let { s.copy(archive = f(it)) } ?: s
    }

    fun archiveEnter(dir: String) = updateArchive { it.copy(dir = dir, selection = emptySet()) }

    fun archiveUp() = updateArchive { it.copy(dir = it.dir.substringBeforeLast('/', ""), selection = emptySet()) }

    fun archiveToggle(path: String) = updateArchive {
        it.copy(selection = if (path in it.selection) it.selection - path else it.selection + path)
    }

    private fun uniqueDir(parent: File, name: String): File {
        var d = File(parent, name)
        var i = 1
        while (d.exists()) d = File(parent, "$name ($i)").also { i++ }
        return d
    }

    /** Extracts into a new folder next to the archive, so nothing existing is touched. */
    fun extractFrom(archivePath: String, only: List<String> = emptyList()) {
        if (NetId.isNet(archivePath)) {
            showMessage("Download the archive first, then extract it")
            return
        }
        val parent = File(archivePath).parentFile ?: return
        val dest = uniqueDir(parent, archiveStem(File(archivePath).name))
        startOp(
            OpKind.EXTRACT, listOf(archivePath), dest.path, ConflictPolicy.KEEP_BOTH,
            only = only, label = "Extracting ${File(archivePath).name}",
        )
    }

    fun extractOpenArchive(onlySelected: Boolean) {
        val a = _state.value.archive ?: return
        extractFrom(a.path, if (onlySelected) a.selection.toList() else emptyList())
    }

    fun extractSelectedArchive() {
        val e = selectedEntries().singleOrNull() ?: return
        clearSelection()
        extractFrom(e.id)
    }

    fun requestZip() {
        val paths = selectedEntries().map { it.id }
        if (paths.isEmpty()) return
        if (paths.any { NetId.isNet(it) }) {
            showMessage("Compressing isn't available on servers. Download the files first.")
            return
        }
        val suggested = if (paths.size == 1) File(paths[0]).name.substringBeforeLast('.', File(paths[0]).name) else "Archive"
        _state.update { it.copy(dialog = DialogState.Zip(paths, suggested)) }
    }

    fun createZip(paths: List<String>, name: String, level: Int) {
        dismissDialog()
        val parent = File(paths.first()).parentFile ?: return
        val fileName = name.trim().let { if (it.lowercase().endsWith(".zip")) it else "$it.zip" }
        clearSelection()
        startOp(
            OpKind.ZIP, paths, File(parent, fileName).path, ConflictPolicy.KEEP_BOTH,
            level = level, label = "Creating $fileName",
        )
    }

    // ---- bulk rename ---------------------------------------------------------------------------

    fun requestBulkRename() {
        val paths = selectedEntries().map { it.id }
        if (paths.any { NetId.isNet(it) }) {
            showMessage("Renaming several items at once isn't available on servers yet")
            return
        }
        if (paths.size >= 2) _state.update { it.copy(dialog = DialogState.BulkRename(paths)) }
    }

    fun bulkRename(paths: List<String>, template: String, start: Long) {
        dismissDialog()
        viewModelScope.launch {
            FileJobs.bulkRename(paths, template, start)
                .onSuccess { showMessage("Renamed ${paths.size} items") }
                .onFailure { showMessage("Rename failed: ${it.message}") }
            refreshAllTabs()
        }
    }

    // ---- storage analysis ----------------------------------------------------------------------

    fun openAnalyzer() {
        setDestination(Destination.ANALYZER)
        val root = _state.value.analysis.rootPath.ifEmpty { _state.value.roots.firstOrNull()?.path.orEmpty() }
        if (root.isNotEmpty()) startAnalysis(root)
    }

    fun startAnalysis(rootPath: String) {
        analysisJob?.cancel()
        _state.update { it.copy(analysis = AnalysisState(rootPath, emptyList(), running = true)) }
        analysisJob = viewModelScope.launch {
            try {
                FileJobs.analyze(rootPath).collect { b ->
                    _state.update { it.copy(analysis = it.analysis.copy(stats = b.stats, running = !b.done)) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage("Analysis failed: ${e.message}")
                _state.update { it.copy(analysis = it.analysis.copy(running = false)) }
            }
        }
    }

    // ---- duplicate finder ----------------------------------------------------------------------

    fun openDuplicates(rootPath: String? = null) {
        setDestination(Destination.DUPLICATES)
        _state.update { s ->
            val root = rootPath ?: s.dupes.rootPath.ifEmpty { s.roots.firstOrNull()?.path.orEmpty() }
            if (root == s.dupes.rootPath) s else s.copy(dupes = DupeUiState(rootPath = root, minSize = s.dupes.minSize))
        }
    }

    fun setDupeRoot(path: String) = _state.update { it.copy(dupes = DupeUiState(rootPath = path, minSize = it.dupes.minSize)) }

    fun setDupeMinSize(bytes: Long) = _state.update { it.copy(dupes = it.dupes.copy(minSize = bytes)) }

    fun startDuplicateScan() {
        dupeJob?.cancel()
        val d = _state.value.dupes
        if (d.rootPath.isEmpty()) return
        _state.update { it.copy(dupes = d.copy(running = true, started = true, scanned = 0, phase = 0, groups = emptyList(), wasted = 0, selected = emptySet())) }
        dupeJob = viewModelScope.launch {
            try {
                FileJobs.dupes(listOf(d.rootPath), d.minSize, prefs.value.showHidden).collect { b ->
                    _state.update {
                        it.copy(
                            dupes = it.dupes.copy(
                                scanned = b.scanned, phase = b.phase, wasted = b.wastedBytes,
                                groups = it.dupes.groups + b.groups, running = !b.done,
                            )
                        )
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage("Scan failed: ${e.message}")
                _state.update { it.copy(dupes = it.dupes.copy(running = false)) }
            }
        }
    }

    fun stopDuplicateScan() {
        dupeJob?.cancel()
        _state.update { it.copy(dupes = it.dupes.copy(running = false)) }
    }

    fun toggleDupe(path: String) = _state.update {
        val d = it.dupes
        it.copy(dupes = d.copy(selected = if (path in d.selected) d.selected - path else d.selected + path))
    }

    /** Selects every copy except the first in each group. Nothing is deleted until you confirm. */
    fun selectDuplicateExtras() = _state.update {
        it.copy(dupes = it.dupes.copy(selected = it.dupes.groups.flatMap { g -> g.paths.drop(1) }.toSet()))
    }

    fun clearDuplicateSelection() = _state.update { it.copy(dupes = it.dupes.copy(selected = emptySet())) }

    fun requestDeleteDuplicates() {
        val d = _state.value.dupes
        if (d.selected.isEmpty()) return
        if (d.groups.any { g -> g.paths.all { it in d.selected } }) {
            showMessage("Keep at least one copy of every file")
            return
        }
        _state.update { it.copy(dialog = DialogState.Delete(d.selected.toList())) }
    }

    private suspend fun pruneDupes() {
        val d = _state.value.dupes
        if (d.groups.isEmpty()) return
        val groups = withContext(Dispatchers.IO) {
            d.groups.map { g -> g.copy(paths = g.paths.filter { File(it).exists() }) }.filter { it.paths.size > 1 }
        }
        val remaining = groups.flatMap { it.paths }.toSet()
        _state.update {
            it.copy(
                dupes = it.dupes.copy(
                    groups = groups,
                    selected = it.dupes.selected.filter { p -> p in remaining }.toSet(),
                    wasted = groups.sumOf { g -> g.size * (g.paths.size - 1) },
                )
            )
        }
    }

    // ---- Shizuku ---------------------------------------------------------------------------------

    fun refreshShizuku() = ShizukuManager.refresh()

    fun requestShizukuPermission() = ShizukuManager.requestPermission()

    fun openShizukuApp() {
        val app = getApplication<Application>()
        if (!ShizukuManager.launchShizukuApp(app)) ShizukuManager.openShizukuWebsite(app)
    }

    /** Files in Android/data can't be handed to other apps, so a copy is made in the app's cache first. */
    private fun openRestrictedFile(path: String) {
        viewModelScope.launch {
            showMessage("Copying to a temporary file…")
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val svc = ShizukuManager.service() ?: throw IOException(SHIZUKU_NEEDED)
                    val pfd = svc.openRead(path) ?: throw IOException("Could not open the file")
                    val dir = File(getApplication<Application>().cacheDir, "shizuku").apply {
                        mkdirs()
                        listFiles()?.forEach { it.delete() }
                    }
                    val out = File(dir, File(path).name)
                    ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                        out.outputStream().use { input.copyTo(it) }
                    }
                    out.path
                }
            }
            result.onSuccess { openAny(it) }.onFailure { showMessage("Could not open the file: ${it.message}") }
        }
    }

    // ---- self-update -----------------------------------------------------------------------------

    private fun updateRepoSlug(p: Prefs = prefs.value): String = p.updateRepo.ifBlank { BuildConfig.UPDATE_REPO }

    private fun setUpdate(u: UpdateUiState) = _state.update { it.copy(update = u) }

    fun checkForUpdates(manual: Boolean = true) {
        val phase = _state.value.update.phase
        if (phase == UpdatePhase.CHECKING || phase == UpdatePhase.DOWNLOADING) return
        val slug = updateRepoSlug()
        if (slug.isBlank()) {
            if (manual) setUpdate(UpdateUiState(UpdatePhase.ERROR, message = "Enter the GitHub repository (owner/name) first."))
            return
        }
        updateJob = viewModelScope.launch {
            if (manual) setUpdate(UpdateUiState(UpdatePhase.CHECKING))
            val result = updater.fetchLatest(slug)
            val now = System.currentTimeMillis()
            repo.setLastUpdateCheck(now)
            result.fold(
                onSuccess = { info ->
                    when {
                        info == null -> if (manual) {
                            setUpdate(UpdateUiState(UpdatePhase.UP_TO_DATE, message = "No release has been published yet.", checkedAt = now))
                        }
                        Versions.isNewer(info.version, BuildConfig.VERSION_NAME) ->
                            setUpdate(UpdateUiState(UpdatePhase.AVAILABLE, release = info, checkedAt = now))
                        else -> if (manual) {
                            setUpdate(UpdateUiState(UpdatePhase.UP_TO_DATE, message = "You have the latest version.", checkedAt = now))
                        }
                    }
                },
                onFailure = { if (manual) setUpdate(UpdateUiState(UpdatePhase.ERROR, message = it.message ?: it.toString())) },
            )
        }
    }

    /** Downloads the release APK, verifies it, then opens Android's install confirmation. */
    fun downloadAndInstallUpdate() {
        val info = _state.value.update.release ?: return
        if (_state.value.update.phase == UpdatePhase.DOWNLOADING) return
        setUpdate(UpdateUiState(UpdatePhase.DOWNLOADING, release = info, total = info.apkSize))
        updateJob = viewModelScope.launch {
            val r = updater.download(info) { done, total ->
                _state.update { it.copy(update = it.update.copy(downloaded = done, total = total)) }
            }
            r.fold(
                onSuccess = { file ->
                    setUpdate(UpdateUiState(UpdatePhase.READY, release = info, file = file.path))
                    installUpdate()
                },
                onFailure = {
                    if (it is kotlinx.coroutines.CancellationException) {
                        setUpdate(UpdateUiState(UpdatePhase.AVAILABLE, release = info))
                    } else {
                        setUpdate(UpdateUiState(UpdatePhase.ERROR, release = info, message = it.message ?: it.toString()))
                    }
                },
            )
        }
    }

    fun cancelUpdateDownload() {
        updateJob?.cancel()
        _state.value.update.release?.let { setUpdate(UpdateUiState(UpdatePhase.AVAILABLE, release = it)) }
    }

    fun installUpdate() {
        val u = _state.value.update
        val file = u.file?.let { File(it) } ?: return
        if (!file.exists()) {
            setUpdate(u.copy(phase = UpdatePhase.ERROR, message = "The downloaded file is gone. Download it again."))
            return
        }
        if (!updater.canInstall()) {
            _effects.tryEmit(UiEffect.RequestInstallPermission)
            showMessage("Allow installs from Rusty Explorer, then tap Install again")
            return
        }
        try {
            updater.install(file)
        } catch (e: Exception) {
            setUpdate(u.copy(phase = UpdatePhase.ERROR, message = "Could not start the install: ${e.message}"))
        }
    }

    fun setAutoUpdateCheck(v: Boolean) { viewModelScope.launch { repo.setAutoUpdateCheck(v) } }

    fun setUpdateRepo(slug: String) {
        viewModelScope.launch { repo.setUpdateRepo(slug) }
        setUpdate(UpdateUiState())
    }

    // ---- network storage -------------------------------------------------------------------------

    fun openConnection(profileId: String) {
        val p = ProfileStore.find(profileId) ?: return
        val crumbs = mutableListOf(Crumb(p.name, NetId.make(p.id, "/")))
        var path = ""
        p.startPath.split('/').filter { it.isNotEmpty() }.forEach { seg ->
            path += "/$seg"
            crumbs += Crumb(seg, NetId.make(p.id, path))
        }
        addTab(crumbs, REMOTE_PREFIX + p.id)
        setDestination(Destination.BROWSE)
    }

    fun requestConnectionDialog(profile: ConnectionProfile?) {
        _state.update { it.copy(dialog = DialogState.Connection(profile)) }
    }

    /** Saves a connection. A new one is opened straight away, which also checks that it works. */
    fun saveConnection(profile: ConnectionProfile, password: String?, openAfter: Boolean) {
        val saved = ProfileStore.save(profile, password)
        dismissDialog()
        viewModelScope.launch(Dispatchers.IO) { runCatching { RustEngine.netForget() } }
        _state.value.tabs.filter { it.providerId == REMOTE_PREFIX + saved.id }.forEach { loadTab(it.id) }
        if (openAfter) openConnection(saved.id)
    }

    fun deleteConnection(id: String) {
        _state.value.tabs.filter { it.providerId == REMOTE_PREFIX + id }.forEach { closeTab(it.id) }
        ProfileStore.delete(id)
        viewModelScope.launch(Dispatchers.IO) { runCatching { RustEngine.netForget() } }
    }

    /** The user accepted the server's key fingerprint. */
    fun trustHostKey() {
        val t = _state.value.trust ?: return
        ProfileStore.setHostKey(t.profileId, t.issue.fingerprint)
        _state.update { it.copy(trust = null) }
        viewModelScope.launch(Dispatchers.IO) { runCatching { RustEngine.netForget() } }
        _state.value.tabs.filter { it.providerId == REMOTE_PREFIX + t.profileId }.forEach { loadTab(it.id) }
    }

    fun dismissTrust() = _state.update { it.copy(trust = null) }

    fun pauseTransfer(id: Long) = TransferManager.pause(id)
    fun resumeTransfer(id: Long) = TransferManager.resume(id)
    fun cancelTransfer(id: Long) = TransferManager.cancel(id)
    fun removeTransfer(id: Long) = TransferManager.remove(id)
    fun clearFinishedTransfers() = TransferManager.clearFinished()

    /** Runs a Rust job from the network layer behind the same progress dialog as local operations. */
    private fun runRemoteJob(profileId: String, title: String, start: () -> Long, onDone: suspend (OpProgress) -> Unit) {
        if (_state.value.op != null) {
            showMessage("Another operation is still running")
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(op = OpUi(title, OpProgress())) }
            var last = OpProgress()
            try {
                val id = withContext(Dispatchers.IO) { start() }
                if (id < 0) throw IOException("Could not start the operation")
                val job = FileJob(id, RustBackend)
                activeJob = job
                job.progress().collect { p ->
                    last = p
                    _state.update { it.copy(op = OpUi(title, p)) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                last = last.copy(finished = true, errors = last.errors + (e.message ?: e.toString()))
            }
            activeJob = null
            _state.update { it.copy(op = null) }
            val issue = last.errors.firstNotNullOfOrNull { parseHostKeyIssue(it) }
            if (issue != null) {
                _state.update { it.copy(trust = TrustPrompt(profileId, issue)) }
                return@launch
            }
            onDone(last)
        }
    }

    private fun deleteOnServer(ids: List<String>) {
        val pid = NetId.profileOf(ids.first()) ?: return
        val profile = ProfileStore.find(pid) ?: run {
            showMessage("This connection was deleted")
            return
        }
        val n = ids.size
        runRemoteJob(
            pid, "Deleting $n item${if (n == 1) "" else "s"}",
            start = { RustEngine.netStartDelete(ProfileStore.wire(profile), EngineCodec.joinPaths(ids.map { NetId.pathOf(it) })) },
        ) { last ->
            refreshAllTabs()
            when {
                last.cancelled -> showMessage("Cancelled")
                last.errors.isNotEmpty() ->
                    _state.update { it.copy(dialog = DialogState.Report("Some items failed", last.errors.map { e -> "✗ $e" })) }
                else -> showMessage("Deleted $n item${if (n == 1) "" else "s"}")
            }
        }
    }

    /** Downloads a server file to the app's cache, then opens it like any local file. */
    private fun openRemoteFile(entry: StorageEntry) {
        val pid = NetId.profileOf(entry.id) ?: return
        val profile = ProfileStore.find(pid) ?: return
        val dir = File(getApplication<Application>().cacheDir, "remote").apply {
            mkdirs()
            listFiles()?.forEach { it.deleteRecursively() }
        }
        runRemoteJob(
            pid, "Downloading ${entry.name}",
            start = {
                RustEngine.netStartDownload(
                    ProfileStore.wire(profile), EngineCodec.joinPaths(listOf(NetId.pathOf(entry.id))), dir.path, ConflictPolicy.REPLACE.code,
                )
            },
        ) { last ->
            when {
                last.cancelled -> showMessage("Cancelled")
                last.errors.isNotEmpty() ->
                    _state.update { it.copy(dialog = DialogState.Report("Could not download the file", last.errors.map { e -> "✗ $e" })) }
                else -> openAny(File(dir, entry.name).path)
            }
        }
    }

    // ---- preferences ----------------------------------------------------------------------

    fun setViewMode(m: ViewMode) { viewModelScope.launch { repo.setViewMode(m) } }
    fun setGridSize(n: Int) { viewModelScope.launch { repo.setGridSize(n) } }
    fun setSort(s: SortSpec) { viewModelScope.launch { repo.setSort(s) } }
    fun setShowHidden(v: Boolean) { viewModelScope.launch { repo.setShowHidden(v) } }
    fun toggleFavourite(path: String) {
        if (NetId.isNet(path)) {
            showMessage("Favourites are for folders on this device")
            return
        }
        viewModelScope.launch { repo.toggleFavourite(path) }
    }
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
        analysisJob?.cancel()
        dupeJob?.cancel()
        updateJob?.cancel()
        super.onCleared()
    }

    companion object {
        const val MAX_RESULTS = 10_000
    }
}
