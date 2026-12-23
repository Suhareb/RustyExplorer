@file:OptIn(ExperimentalMaterial3Api::class)

package com.suhareb.rustyexplorer.feature.browser

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.suhareb.rustyexplorer.BuildConfig
import com.suhareb.rustyexplorer.data.Prefs
import com.suhareb.rustyexplorer.shizuku.ShizukuState
import java.text.DateFormat
import java.util.Date

@Composable
fun SettingsScreen(state: ExplorerState, prefs: Prefs, vm: ExplorerViewModel, compact: Boolean, onMenu: () -> Unit) {
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Column(Modifier.fillMaxSize()) {
        ScreenTopBar("Settings", compact, onMenu)
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 12.dp + bottom),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { UpdatesCard(state, prefs, vm) }
            item { ShizukuCard(state.shizuku, vm) }
            item { AboutCard(state) }
        }
    }
}

@Composable
private fun Card(title: String, content: @Composable () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun Muted(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun UpdatesCard(state: ExplorerState, prefs: Prefs, vm: ExplorerViewModel) {
    val context = LocalContext.current
    val u = state.update
    val configured = prefs.updateRepo.ifBlank { BuildConfig.UPDATE_REPO }
    var repoText by remember(configured) { mutableStateOf(configured) }
    Card("Updates") {
        Text("Installed version ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(
            value = repoText,
            onValueChange = { repoText = it },
            singleLine = true,
            label = { Text("GitHub repository (owner/name)") },
            modifier = Modifier.fillMaxWidth(),
        )
        if (repoText.trim() != configured) {
            TextButton(onClick = { vm.setUpdateRepo(repoText) }) { Text("Save repository") }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Check automatically (at most twice a day)", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Switch(checked = prefs.autoUpdateCheck, onCheckedChange = vm::setAutoUpdateCheck)
        }
        when (u.phase) {
            UpdatePhase.IDLE -> Button(onClick = { vm.checkForUpdates() }) { Text("Check for updates") }
            UpdatePhase.CHECKING -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Muted("Checking GitHub…")
            }
            UpdatePhase.UP_TO_DATE -> {
                Text(u.message ?: "You have the latest version.", style = MaterialTheme.typography.bodyMedium)
                if (u.checkedAt > 0) Muted("Checked ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(u.checkedAt))}")
                OutlinedButton(onClick = { vm.checkForUpdates() }) { Text("Check again") }
            }
            UpdatePhase.AVAILABLE -> {
                val r = u.release
                if (r != null) {
                    Text("Version ${r.version} is available", style = MaterialTheme.typography.titleSmall)
                    if (r.apkSize > 0) Muted("${r.apkName} · ${formatSize(r.apkSize)}")
                    if (r.notes.isNotBlank()) {
                        Text(r.notes.trim().take(700), style = MaterialTheme.typography.bodySmall, maxLines = 12)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = vm::downloadAndInstallUpdate) { Text("Download and install") }
                        if (r.pageUrl.isNotBlank()) {
                            TextButton(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(r.pageUrl))) }) {
                                Text("View release")
                            }
                        }
                    }
                    Muted("Android will ask you to confirm the install. The download is checked against this app's signing key first.")
                }
            }
            UpdatePhase.DOWNLOADING -> {
                if (u.total > 0) {
                    LinearProgressIndicator(progress = { (u.downloaded.toFloat() / u.total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    Muted("${formatSize(u.downloaded)} of ${formatSize(u.total)}")
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Muted(formatSize(u.downloaded))
                }
                OutlinedButton(onClick = vm::cancelUpdateDownload) { Text("Cancel") }
            }
            UpdatePhase.READY -> {
                Text("Update downloaded and verified.", style = MaterialTheme.typography.bodyMedium)
                Button(onClick = vm::installUpdate) { Text("Install") }
            }
            UpdatePhase.ERROR -> {
                Text(u.message ?: "Something went wrong.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { if (u.release != null) vm.downloadAndInstallUpdate() else vm.checkForUpdates() }) { Text("Try again") }
            }
        }
        Muted("Updates are downloaded from this repository's GitHub releases over HTTPS. Debug builds from CI are signed with a different key each time and can't update in place; use the signed release.")
    }
}

@Composable
private fun ShizukuCard(s: ShizukuState, vm: ExplorerViewModel) {
    Card("Shizuku (optional)") {
        Muted(
            "Shizuku lets Rusty Explorer browse and manage Android/data and Android/obb, which Android hides from normal apps. " +
                "Everything else works without it."
        )
        StatusRow("Shizuku installed", s.installed)
        StatusRow("Shizuku running", s.running)
        StatusRow("Permission granted", s.authorized)
        StatusRow("Service connected", s.connected)
        if (s.running && s.supported) Muted("Running as: ${s.modeLabel}")

        when {
            !s.installed -> {
                Muted("1. Install Shizuku.  2. Start it (wireless debugging on Android 11+, or from a computer with adb, or with root).  3. Come back here and grant permission.")
                Button(onClick = vm::openShizukuApp) { Text("Get Shizuku") }
            }
            !s.running -> {
                Muted("Open Shizuku and start it. On Android 11+ you can start it with wireless debugging, no computer needed.")
                Button(onClick = vm::openShizukuApp) { Text("Open Shizuku") }
            }
            !s.supported -> Muted("This version of Shizuku is too old. Update it and try again.")
            !s.authorized && s.permanentlyDenied -> {
                Muted("You chose \"deny and don't ask again\". Open Shizuku, go to the authorized apps list, and allow Rusty Explorer.")
                Button(onClick = vm::openShizukuApp) { Text("Open Shizuku") }
            }
            !s.authorized -> Button(onClick = vm::requestShizukuPermission) { Text("Grant permission") }
            !s.connected -> Muted("Connecting to the Shizuku service…")
            else -> Muted("Ready.")
        }

        Muted("What is available now:")
        StatusRow("Browse Android/data and Android/obb", s.ready)
        StatusRow("Copy, move, rename, delete and create folders there", s.ready)
        Muted("Not offered: other apps' private /data/data folders (they need root). Files created through Shizuku belong to Shizuku's user, so the owning app may not be able to change them.")
        OutlinedButton(onClick = vm::refreshShizuku) { Text("Refresh status") }
    }
}

@Composable
private fun StatusRow(label: String, ok: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            if (ok) "✓" else "✗",
            color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun AboutCard(state: ExplorerState) {
    Card("About") {
        Text("Rusty Explorer ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodyMedium)
        Muted("Rust engine ${state.engineVersion ?: "…"} · MIT license")
        Muted("Network access is used only to check for and download updates from GitHub.")
    }
}
