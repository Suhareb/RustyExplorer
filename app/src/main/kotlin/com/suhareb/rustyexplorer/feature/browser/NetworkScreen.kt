@file:OptIn(ExperimentalMaterial3Api::class)

package com.suhareb.rustyexplorer.feature.browser

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.suhareb.rustyexplorer.core.network.ConnectionProfile
import com.suhareb.rustyexplorer.core.network.HostKeyIssue
import com.suhareb.rustyexplorer.core.network.Protocol
import com.suhareb.rustyexplorer.core.network.ProfileStore

@Composable
fun NetworkScreen(state: ExplorerState, vm: ExplorerViewModel, compact: Boolean, onMenu: () -> Unit) {
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var toDelete by remember { mutableStateOf<ConnectionProfile?>(null) }
    Column(Modifier.fillMaxSize()) {
        ScreenTopBar("Network", compact, onMenu) {
            TextButton(onClick = { vm.requestConnectionDialog(null) }) { Text("Add connection") }
        }
        if (state.connections.isEmpty()) {
            Column(
                Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("No connections yet", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Connect to an SMB share, an SFTP or FTP server, or a WebDAV folder to browse it, copy files to and from it, and upload folders.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = { vm.requestConnectionDialog(null) }) { Text("Add connection") }
            }
        } else {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 12.dp + bottom),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(state.connections, key = { it.id }) { c ->
                    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.medium) {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(c.name, style = MaterialTheme.typography.titleMedium)
                            Text(
                                "${c.protocol.label} · ${if (c.user.isNotEmpty()) c.user + "@" else ""}${c.host}:${c.port}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (!c.protocol.encrypted) {
                                Text(
                                    "Not encrypted: the password and files travel in the clear.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Button(onClick = { vm.openConnection(c.id) }) { Text("Open") }
                                TextButton(onClick = { vm.requestConnectionDialog(c) }) { Text("Edit") }
                                TextButton(onClick = { toDelete = c }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                            }
                        }
                    }
                }
            }
        }
    }
    toDelete?.let { c ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Delete \"${c.name}\"?") },
            text = { Text("This removes the saved connection and its password from this device. Files on the server are not touched.") },
            confirmButton = {
                TextButton(onClick = { vm.deleteConnection(c.id); toDelete = null }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancel") } },
        )
    }
}

@Composable
fun ConnectionDialog(d: DialogState.Connection, vm: ExplorerViewModel) {
    val editing = d.profile
    var name by remember { mutableStateOf(editing?.name.orEmpty()) }
    var protocol by remember { mutableStateOf(editing?.protocol ?: Protocol.SFTP) }
    var host by remember { mutableStateOf(editing?.host.orEmpty()) }
    var port by remember { mutableStateOf((editing?.port ?: Protocol.SFTP.defaultPort).toString()) }
    var user by remember { mutableStateOf(editing?.user.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var share by remember { mutableStateOf(editing?.share.orEmpty()) }
    var startPath by remember { mutableStateOf(editing?.startPath ?: "/") }

    val candidate = ConnectionProfile(
        id = editing?.id ?: "",
        name = name.trim(),
        protocol = protocol,
        host = host.trim(),
        port = port.toIntOrNull() ?: 0,
        user = user.trim(),
        share = share.trim(),
        startPath = startPath.ifBlank { "/" },
        hostKey = editing?.hostKey.orEmpty(),
    )
    val problem = candidate.validationError()

    AlertDialog(
        onDismissRequest = vm::dismissDialog,
        title = { Text(if (editing == null) "Add connection" else "Edit connection") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("Name") }, modifier = Modifier.fillMaxWidth())
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Protocol.entries.forEach { p ->
                        FilterChip(
                            selected = protocol == p,
                            onClick = {
                                if (port == protocol.defaultPort.toString()) port = p.defaultPort.toString()
                                protocol = p
                            },
                            label = { Text(p.label) },
                        )
                    }
                }
                if (!protocol.encrypted) {
                    Text(
                        "This protocol is not encrypted. Your password and files can be read by anyone on the network. Prefer SFTP, SMB or WebDAV over HTTPS.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                OutlinedTextField(host, { host = it }, singleLine = true, label = { Text("Server address") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    port, { port = it.filter(Char::isDigit).take(5) }, singleLine = true, label = { Text("Port") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(user, { user = it }, singleLine = true, label = { Text("User name") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    password, { password = it }, singleLine = true,
                    label = { Text(if (editing != null) "Password (leave empty to keep)" else "Password") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                protocol.shareLabel?.let { label ->
                    OutlinedTextField(share, { share = it }, singleLine = true, label = { Text(label) }, modifier = Modifier.fillMaxWidth())
                }
                OutlinedTextField(startPath, { startPath = it }, singleLine = true, label = { Text("Start folder") }, modifier = Modifier.fillMaxWidth())
                if (problem != null && name.isNotEmpty()) {
                    Text(problem, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Text(
                    "The password is stored encrypted with a key kept in the Android Keystore.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = problem == null,
                onClick = {
                    val id = editing?.id ?: ProfileStore.newId()
                    vm.saveConnection(candidate.copy(id = id), password.takeIf { editing == null || it.isNotEmpty() }, openAfter = editing == null)
                },
            ) { Text(if (editing == null) "Save and open" else "Save") }
        },
        dismissButton = { TextButton(onClick = vm::dismissDialog) { Text("Cancel") } },
    )
}

@Composable
fun TrustDialog(t: TrustPrompt, vm: ExplorerViewModel) {
    val changed = t.issue is HostKeyIssue.Changed
    AlertDialog(
        onDismissRequest = vm::dismissTrust,
        title = { Text(if (changed) "Server key changed" else "Trust this server?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (changed) {
                        "The server's identity is different from the one you trusted before. This can happen after a reinstall, " +
                            "but it can also mean someone is intercepting the connection. Only continue if you expected this."
                    } else {
                        "This is the first time you connect to this server. Check that the fingerprint below matches what the server's administrator gave you."
                    }
                )
                Text(t.issue.fingerprint, style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
            }
        },
        confirmButton = {
            TextButton(onClick = vm::trustHostKey) {
                Text(if (changed) "Trust the new key" else "Trust and connect", color = if (changed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            }
        },
        dismissButton = { TextButton(onClick = vm::dismissTrust) { Text("Cancel") } },
    )
}
