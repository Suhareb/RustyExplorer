package com.suhareb.rustyexplorer.feature.browser

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.suhareb.rustyexplorer.core.filesystem.RustEngine
import com.suhareb.rustyexplorer.core.storage.Availability
import com.suhareb.rustyexplorer.core.storage.DirectStorageProvider
import com.suhareb.rustyexplorer.core.storage.SafStorageProvider
import com.suhareb.rustyexplorer.core.storage.ShizukuStorageProvider
import com.suhareb.rustyexplorer.core.storage.StorageEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class Crumb(val label: String, val location: String)

data class ProviderStatus(val name: String, val availability: Availability)

sealed interface HashState {
    data object Computing : HashState
    data class Done(val hex: String) : HashState
    data class Unsupported(val reason: String) : HashState
    data class Failed(val message: String) : HashState
}

data class FileDetails(val entry: StorageEntry, val hash: HashState)

data class BrowserUiState(
    val providerId: String = DirectStorageProvider.ID,
    val crumbs: List<Crumb> = emptyList(),
    val entries: List<StorageEntry> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
    val engineVersion: String? = null,
    val engineError: String? = null,
    val providerStatus: List<ProviderStatus> = emptyList(),
    val details: FileDetails? = null,
)

class BrowserViewModel(app: Application) : AndroidViewModel(app) {
    private val direct = DirectStorageProvider()
    private val saf = SafStorageProvider(app)
    private val shizuku = ShizukuStorageProvider()
    private val providers = listOf(direct, saf, shizuku).associateBy { it.id }

    private val _state = MutableStateFlow(
        BrowserUiState(
            providerStatus = providers.values.map { ProviderStatus(it.displayName, it.availability()) },
        )
    )
    val state: StateFlow<BrowserUiState> = _state.asStateFlow()

    private var listJob: Job? = null
    private var hashJob: Job? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            // Proves Kotlin -> Rust works; a missing/broken native library is reported, not hidden.
            runCatching { RustEngine.version() }
                .onSuccess { v -> _state.update { it.copy(engineVersion = v) } }
                .onFailure { e -> _state.update { it.copy(engineError = "Rust engine failed to load: ${e.message}") } }
        }
        openAppStorage()
    }

    fun openAppStorage() {
        val ctx = getApplication<Application>()
        val root = (ctx.getExternalFilesDir(null) ?: ctx.filesDir).absolutePath
        load(DirectStorageProvider.ID, listOf(Crumb("App storage", root)))
    }

    fun openSafTree(uri: Uri) {
        try {
            getApplication<Application>().contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (_: SecurityException) {
            // Persisting is optional for browsing during this session.
        }
        val label = DocumentsContract.getTreeDocumentId(uri)
            .substringAfter(':').substringAfterLast('/').ifEmpty { "Storage" }
        load(SafStorageProvider.ID, listOf(Crumb(label, uri.toString())))
    }

    fun open(entry: StorageEntry) {
        if (entry.isDirectory) {
            val s = _state.value
            load(s.providerId, s.crumbs + Crumb(entry.name, entry.id))
        } else {
            showDetails(entry)
        }
    }

    fun navigateTo(index: Int) {
        val s = _state.value
        if (index in s.crumbs.indices && index != s.crumbs.lastIndex) {
            load(s.providerId, s.crumbs.take(index + 1))
        }
    }

    /** Returns true if it navigated up. */
    fun goUp(): Boolean {
        val s = _state.value
        if (s.crumbs.size <= 1) return false
        load(s.providerId, s.crumbs.dropLast(1))
        return true
    }

    fun dismissDetails() {
        hashJob?.cancel()
        _state.update { it.copy(details = null) }
    }

    private fun load(providerId: String, crumbs: List<Crumb>) {
        val provider = providers.getValue(providerId)
        listJob?.cancel()
        hashJob?.cancel()
        _state.update {
            it.copy(
                providerId = providerId, crumbs = crumbs, loading = true,
                error = null, details = null,
            )
        }
        listJob = viewModelScope.launch {
            val result = provider.list(crumbs.last().location)
            _state.update { s ->
                result.fold(
                    onSuccess = { s.copy(entries = it, loading = false, error = null) },
                    onFailure = { s.copy(entries = emptyList(), loading = false, error = it.message ?: it.toString()) },
                )
            }
        }
    }

    private fun showDetails(entry: StorageEntry) {
        hashJob?.cancel()
        if (_state.value.providerId != DirectStorageProvider.ID) {
            _state.update {
                it.copy(
                    details = FileDetails(
                        entry,
                        HashState.Unsupported("Hashing content URIs needs descriptor-based streaming (planned)."),
                    )
                )
            }
            return
        }
        _state.update { it.copy(details = FileDetails(entry, HashState.Computing)) }
        hashJob = viewModelScope.launch {
            val r = direct.sha256(entry.id)
            _state.update { s ->
                val d = s.details
                if (d == null || d.entry.id != entry.id) s
                else s.copy(
                    details = d.copy(
                        hash = r.fold(
                            onSuccess = { HashState.Done(it) },
                            onFailure = { HashState.Failed(it.message ?: it.toString()) },
                        )
                    )
                )
            }
        }
    }
}
