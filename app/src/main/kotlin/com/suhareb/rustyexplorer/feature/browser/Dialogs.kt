package com.suhareb.rustyexplorer.feature.browser

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suhareb.rustyexplorer.core.filesystem.ConflictPolicy
import com.suhareb.rustyexplorer.core.filesystem.FileJobs
import com.suhareb.rustyexplorer.core.filesystem.OpKind
import com.suhareb.rustyexplorer.core.filesystem.OpProgress
import com.suhareb.rustyexplorer.core.filesystem.RustEngine
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun DialogHost(state: ExplorerState, vm: ExplorerViewModel) {
    state.op?.let { OpDialog(it, vm::cancelOp) }
    state.trust?.let { TrustDialog(it, vm) }
    when (val d = state.dialog) {
        null -> Unit
        is DialogState.Rename -> NameDialog(
            title = "Rename",
            initial = d.entry.name,
            confirmLabel = "Rename",
            selectStem = !d.entry.isDirectory,
            onConfirm = { vm.rename(d.entry, it) },
            onDismiss = vm::dismissDialog,
        )
        DialogState.NewFolder -> NameDialog(
            title = "New folder",
            initial = "",
            confirmLabel = "Create",
            selectStem = false,
            onConfirm = vm::createFolder,
            onDismiss = vm::dismissDialog,
        )
        is DialogState.Delete -> DeleteDialog(d.paths, { vm.confirmDelete(d.paths) }, vm::dismissDialog)
        is DialogState.Conflict -> ConflictDialog(d.names, vm::resolveConflict)
        is DialogState.Properties -> PropertiesDialog(d, vm::dismissDialog)
        is DialogState.Report -> ReportDialog(d, vm::dismissDialog)
        is DialogState.Zip -> ZipDialog(d, { name, level -> vm.createZip(d.paths, name, level) }, vm::dismissDialog)
        is DialogState.BulkRename -> BulkRenameDialog(d, { t, n -> vm.bulkRename(d.paths, t, n) }, vm::dismissDialog)
        is DialogState.Connection -> ConnectionDialog(d, vm)
    }
}

@Composable
private fun OpDialog(op: OpUi, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text(op.label) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val f = op.progress.fraction
                if (f != null) {
                    LinearProgressIndicator(progress = { f }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                Text(
                    File(op.progress.current).name,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (op.progress.bytesTotal > 0) {
                    Text(
                        "${formatSize(op.progress.bytesDone)} of ${formatSize(op.progress.bytesTotal)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onCancel, enabled = !op.progress.cancelled) {
                Text(if (op.progress.cancelled) "Cancelling…" else "Cancel")
            }
        },
    )
}

@Composable
private fun NameDialog(
    title: String,
    initial: String,
    confirmLabel: String,
    selectStem: Boolean,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val dot = initial.lastIndexOf('.')
    var value by remember {
        mutableStateOf(
            TextFieldValue(initial, if (selectStem && dot > 0) TextRange(0, dot) else TextRange(initial.length))
        )
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val name = value.text.trim()
    val invalid = name.isEmpty() || name == "." || name == ".." || '/' in name
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                singleLine = true,
                isError = value.text.isNotEmpty() && invalid,
                modifier = Modifier.focusRequester(focus),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name) }, enabled = !invalid && name != initial) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun DeleteDialog(paths: List<String>, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val n = paths.size
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete $n item${if (n == 1) "" else "s"}?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("This permanently deletes ${if (n == 1) "it" else "them"}, including everything inside folders. It cannot be undone.")
                paths.take(5).forEach {
                    Text(File(it).name, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (n > 5) Text("…and ${n - 5} more", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("Delete", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ConflictDialog(names: List<String>, onResolve: (ConflictPolicy?) -> Unit) {
    AlertDialog(
        onDismissRequest = { onResolve(null) },
        title = { Text("Already exists") },
        text = {
            Column {
                val shown = names.take(4).joinToString(", ")
                val more = if (names.size > 4) " and ${names.size - 4} more" else ""
                Text("$shown$more already ${if (names.size == 1) "exists" else "exist"} in this folder. Nothing is overwritten unless you choose Replace.")
                TextButton(onClick = { onResolve(ConflictPolicy.KEEP_BOTH) }) { Text("Keep both") }
                TextButton(onClick = { onResolve(ConflictPolicy.SKIP) }) { Text("Skip existing") }
                TextButton(onClick = { onResolve(ConflictPolicy.REPLACE) }) {
                    Text("Replace", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = { onResolve(null) }) { Text("Cancel") } },
    )
}

@Composable
private fun ReportDialog(d: DialogState.Report, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(d.title) },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                d.lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun PropertiesDialog(d: DialogState.Properties, onDismiss: () -> Unit) {
    val e = d.entry
    var scan by remember { mutableStateOf<OpProgress?>(null) }
    var hash by remember { mutableStateOf<String?>(null) }
    var hashing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(e.id) {
        if (e.isDirectory && d.canHash) {
            FileJobs.start(OpKind.SCAN, listOf(e.id), "", ConflictPolicy.SKIP)
                .progress()
                .collect { scan = it }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(e.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (d.canHash) Prop("Location", File(e.id).parent.orEmpty())
                Prop(
                    "Type",
                    when {
                        e.isDirectory -> "Folder"
                        e.isSymlink -> "Symbolic link"
                        else -> mimeOf(e.name).takeIf { it != "*/*" } ?: "File"
                    },
                )
                if (e.isDirectory) {
                    val s = scan
                    if (s != null) {
                        val folders = (s.dirs - 1).coerceAtLeast(0)
                        Prop(
                            "Contents",
                            "${s.files} file${if (s.files == 1L) "" else "s"}, $folders folder${if (folders == 1L) "" else "s"}" +
                                " · ${formatSize(s.bytesDone)}" + if (s.finished) "" else " (counting…)",
                        )
                    } else if (!d.canHash) {
                        Prop("Contents", "Not available for granted folders yet")
                    }
                } else if (!e.isSymlink) {
                    Prop("Size", "${formatSize(e.size)} (${e.size} bytes)")
                }
                val modified = formatDateTime(e.modifiedMillis)
                if (modified.isNotEmpty()) Prop("Modified", modified)
                if (d.canHash && !e.isDirectory) {
                    when {
                        hash != null -> {
                            Text("SHA-256", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            SelectionContainer {
                                Text(hash.orEmpty(), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        hashing -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        else -> TextButton(onClick = {
                            hashing = true
                            scope.launch {
                                hash = withContext(Dispatchers.IO) {
                                    runCatching { RustEngine.sha256File(e.id) }.getOrElse { "Failed: ${it.message}" }
                                }
                                hashing = false
                            }
                        }) { Text("Compute SHA-256") }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun Prop(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ZipDialog(d: DialogState.Zip, onConfirm: (String, Int) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(d.suggestedName) }
    var level by remember { mutableIntStateOf(6) }
    val trimmed = name.trim()
    val invalid = trimmed.isEmpty() || '/' in trimmed || trimmed == "." || trimmed == ".."
    val n = d.paths.size
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Compress $n item${if (n == 1) "" else "s"} to ZIP") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    isError = name.isNotEmpty() && invalid,
                    label = { Text("Archive name") },
                    suffix = { Text(".zip") },
                )
                Text("Compression", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 8.dp))
                listOf("Store (no compression)" to 0, "Fast" to 1, "Normal" to 6, "Best (slowest)" to 9).forEach { (label, v) ->
                    Row(
                        Modifier.fillMaxWidth().clickable { level = v },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = level == v, onClick = { level = v })
                        Text(label)
                    }
                }
                Text(
                    "If a file with that name exists, the new archive gets a numbered name instead.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(trimmed, level) }, enabled = !invalid) { Text("Create") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun BulkRenameDialog(d: DialogState.BulkRename, onConfirm: (String, Long) -> Unit, onDismiss: () -> Unit) {
    var template by remember { mutableStateOf("{name} {n:2}") }
    var start by remember { mutableStateOf("1") }
    var preview by remember { mutableStateOf<Result<List<String>>?>(null) }
    val first = start.toLongOrNull()
    LaunchedEffect(template, start) {
        preview = FileJobs.bulkPreview(d.paths, template, first ?: 1L)
    }
    val names = preview?.getOrNull()
    val error = preview?.exceptionOrNull()?.message
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename ${d.paths.size} items") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = template, onValueChange = { template = it }, singleLine = true, label = { Text("Name template") })
                OutlinedTextField(
                    value = start,
                    onValueChange = { start = it.filter(Char::isDigit).take(9) },
                    singleLine = true,
                    label = { Text("First number") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                Text(
                    "{n} counter · {n:3} padded counter · {name} original name · {ext} extension. Extensions are kept unless you use {ext}.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (error != null) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                if (names != null) {
                    names.take(5).forEachIndexed { i, new ->
                        Text("${File(d.paths[i]).name}  →  $new", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (names.size > 5) Text("…and ${names.size - 5} more", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(template, first ?: 1L) }, enabled = names != null && first != null) { Text("Rename") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
