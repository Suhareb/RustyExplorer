package com.suhareb.rustyexplorer.feature.browser

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.suhareb.rustyexplorer.R

@Composable
fun RecentScreen(state: ExplorerState, vm: ExplorerViewModel, compact: Boolean, onMenu: () -> Unit) {
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Column(Modifier.fillMaxSize()) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
            Row(
                Modifier.statusBarsPadding().heightIn(min = 52.dp).padding(start = if (compact) 4.dp else 16.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (compact) IconAction(R.drawable.ic_menu, "Open navigation", onMenu)
                Text("Recent", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                if (state.recents.isNotEmpty()) TextButton(onClick = vm::clearRecents) { Text("Clear") }
            }
        }
        if (state.recents.isEmpty()) {
            CenterMessage("Files you open from Rusty Explorer appear here")
        } else {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 12.dp + bottom),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(state.recents, key = { it.id }) { e -> RecentRow(e) { vm.openFile(e.id) } }
            }
        }
    }
}
