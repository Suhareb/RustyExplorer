package com.suhareb.rustyexplorer.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.suhareb.rustyexplorer.core.filesystem.EngineCodec
import com.suhareb.rustyexplorer.feature.browser.SortField
import com.suhareb.rustyexplorer.feature.browser.SortSpec
import com.suhareb.rustyexplorer.feature.browser.ViewMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "settings")

data class Prefs(
    val viewMode: ViewMode = ViewMode.LIST,
    /** 0 = small, 1 = medium, 2 = large tiles. */
    val gridSize: Int = 1,
    val sort: SortSpec = SortSpec(),
    val showHidden: Boolean = false,
    val favourites: List<String> = emptyList(),
    val recents: List<String> = emptyList(),
    val autoUpdateCheck: Boolean = true,
    val lastUpdateCheck: Long = 0L,
    /** "owner/name" of the GitHub repository to update from; empty = the one this build came from. */
    val updateRepo: String = "",
)

class PrefsRepository(private val context: Context) {
    private object K {
        val viewMode = stringPreferencesKey("view_mode")
        val gridSize = intPreferencesKey("grid_size")
        val sortField = stringPreferencesKey("sort_field")
        val sortAsc = booleanPreferencesKey("sort_asc")
        val foldersFirst = booleanPreferencesKey("folders_first")
        val showHidden = booleanPreferencesKey("show_hidden")
        val favourites = stringPreferencesKey("favourites")
        val recents = stringPreferencesKey("recents")
        val autoUpdate = booleanPreferencesKey("auto_update_check")
        val lastUpdate = longPreferencesKey("last_update_check")
        val updateRepo = stringPreferencesKey("update_repo")
    }

    val flow: Flow<Prefs> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { p ->
            Prefs(
                viewMode = p[K.viewMode]?.let { runCatching { ViewMode.valueOf(it) }.getOrNull() } ?: ViewMode.LIST,
                gridSize = (p[K.gridSize] ?: 1).coerceIn(0, 2),
                sort = SortSpec(
                    field = p[K.sortField]?.let { runCatching { SortField.valueOf(it) }.getOrNull() } ?: SortField.NAME,
                    ascending = p[K.sortAsc] ?: true,
                    foldersFirst = p[K.foldersFirst] ?: true,
                ),
                showHidden = p[K.showHidden] ?: false,
                favourites = decodeList(p[K.favourites]),
                recents = decodeList(p[K.recents]),
                autoUpdateCheck = p[K.autoUpdate] ?: true,
                lastUpdateCheck = p[K.lastUpdate] ?: 0L,
                updateRepo = p[K.updateRepo] ?: "",
            )
        }

    suspend fun setViewMode(m: ViewMode) = context.dataStore.edit { it[K.viewMode] = m.name }
    suspend fun setGridSize(n: Int) = context.dataStore.edit { it[K.gridSize] = n.coerceIn(0, 2) }
    suspend fun setShowHidden(v: Boolean) = context.dataStore.edit { it[K.showHidden] = v }
    suspend fun setSort(s: SortSpec) = context.dataStore.edit {
        it[K.sortField] = s.field.name
        it[K.sortAsc] = s.ascending
        it[K.foldersFirst] = s.foldersFirst
    }

    suspend fun toggleFavourite(path: String) = context.dataStore.edit {
        val cur = decodeList(it[K.favourites])
        it[K.favourites] = encodeList(if (path in cur) cur - path else cur + path)
    }

    suspend fun addRecent(path: String) = context.dataStore.edit {
        val cur = decodeList(it[K.recents])
        it[K.recents] = encodeList((listOf(path) + cur.filter { p -> p != path }).take(MAX_RECENTS))
    }

    suspend fun setAutoUpdateCheck(v: Boolean) = context.dataStore.edit { it[K.autoUpdate] = v }
    suspend fun setLastUpdateCheck(t: Long) = context.dataStore.edit { it[K.lastUpdate] = t }
    suspend fun setUpdateRepo(r: String) = context.dataStore.edit { it[K.updateRepo] = r.trim() }

    suspend fun clearRecents() = context.dataStore.edit { it[K.recents] = "" }

    private fun decodeList(raw: String?): List<String> =
        if (raw.isNullOrEmpty()) emptyList() else raw.split('\n').map { EngineCodec.unescape(it) }

    private fun encodeList(l: List<String>): String = l.joinToString("\n") { EngineCodec.escape(it) }

    companion object {
        const val MAX_RECENTS = 50
    }
}
