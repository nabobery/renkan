package app.renkan.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.renkan.library.downloads.DownloadStorage
import app.renkan.library.downloads.DownloadUsage
import app.renkan.library.downloads.Retention
import app.renkan.library.downloads.RetentionPreview
import app.renkan.library.downloads.StoredDownload
import app.renkan.library.storage.OfflineCopyStaleException
import app.renkan.library.storage.OfflineCopyState
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DownloadStorageScreen(storage: DownloadStorage, readsSources: Boolean = true, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var usage by remember(storage) { mutableStateOf<DownloadUsage?>(null) }
    var preview by remember(storage) { mutableStateOf<RetentionPreview?>(null) }
    var deleting by remember(storage) { mutableStateOf<StoredDownload?>(null) }
    var message by remember(storage) { mutableStateOf<String?>(null) }
    var busy by remember(storage) { mutableStateOf(false) }

    fun change(previewRule: Retention? = null, action: suspend () -> Unit = {}) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try {
                val plan = previewRule?.let { storage.preview(it) }
                try {
                    action()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: OfflineCopyStaleException) {
                    message = "Downloads changed. Check the list and try again."
                } catch (_: Exception) {
                    message = UPDATE_FAILED
                }
                usage = storage.usage()
                preview = plan
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message = UPDATE_FAILED
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(storage) { change() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Download storage") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(BackArrow, contentDescription = "Back") } },
                actions = { TextButton(enabled = !busy, onClick = { change() }) { Text("Refresh") } },
            )
        },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            message?.let { item(key = "message") { Text(it, color = MaterialTheme.colorScheme.error) } }
            val current = usage ?: return@LazyColumn
            item(key = "header") {
                Text("Downloads · ${sizeOf(current.bytes)}", style = MaterialTheme.typography.titleLarge)
                RuleEditor(current.rule, !busy) { rule -> change(previewRule = rule) }
            }
            if (current.copies.isEmpty()) item(key = "empty") { Text(NO_DOWNLOADS) }
            current.byTitle.forEach { (edition, copies) ->
                item(key = "title-${edition.value}") {
                    HorizontalDivider()
                    val title = copies.first().let { if (it.removed) "${it.title} · Removed" else it.title }
                    Text(
                        "$title · ${sizeOf(copies.sumOf { it.bytes })}",
                        Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium,
                    )
                }
                items(copies, key = { it.id.value }) { copy ->
                    Column {
                        Text(copy.label())
                        if (copy.state == OfflineCopyState.Releasing) {
                            Text("Deleting")
                        } else {
                            Row {
                                TextButton(enabled = !busy, onClick = { change { storage.keep(copy.id, !copy.kept) } }) {
                                    Text(if (copy.kept) "Stop keeping" else "Keep")
                                }
                                if (!copy.kept) TextButton(enabled = !busy, onClick = { deleting = copy }) { Text("Delete") }
                            }
                        }
                    }
                }
            }
        }
    }

    preview?.let { plan ->
        val count = plan.copies.size
        val amount = sizeOf(plan.copies.sumOf { it.bytes })
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text("Release $count ${if (count == 1) "copy" else "copies"} now ($amount)") },
            text = {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item { Text("The rule also applies to existing downloads. A delay starts when Renkan first sees a completed copy, even while retention is off.") }
                    items(plan.copies, key = { it.id.value }) { Text("${it.title} · ${it.label()}") }
                }
            },
            confirmButton = {
                Button(enabled = !busy, onClick = {
                    preview = null
                    change {
                        if (!storage.apply(plan)) message = "Downloads changed. Preview the rule again."
                    }
                }) { Text("Apply rule") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { preview = null }) { Text("Cancel") } },
        )
    }
    deleting?.let { copy ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete this download?") },
            text = {
                val recovery = if (readsSources) "If the chapter is queued, it can download again."
                else "You can't download this chapter again on this device."
                Text("${copy.title} · ${copy.label()}\nYour reading progress will stay. $recovery")
            },
            confirmButton = {
                Button(enabled = !busy, onClick = {
                    deleting = null
                    change { storage.delete(copy) }
                }) { Text("Delete download") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

private const val UPDATE_FAILED = "Couldn’t update downloads. Check storage and try again."

private enum class RuleChoice(val label: String) { Off("Off"), After("After a delay"), Last("Keep last per title") }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RuleEditor(rule: Retention, enabled: Boolean, onPreview: (Retention) -> Unit) {
    val active = when (rule) {
        Retention.Off -> RuleChoice.Off
        is Retention.AfterDelay -> RuleChoice.After
        is Retention.LastPerTitle -> RuleChoice.Last
    }
    var selectedName by rememberSaveable(rule) { mutableStateOf(active.name) }
    val choice = RuleChoice.valueOf(selectedName)
    var days by rememberSaveable(rule) { mutableStateOf(((rule as? Retention.AfterDelay)?.delay?.inWholeDays ?: 7).toString()) }
    var count by rememberSaveable(rule) { mutableStateOf(((rule as? Retention.LastPerTitle)?.count ?: 3).toString()) }
    val after = choice == RuleChoice.After
    val value = if (after) days else count
    val positive = value.toIntOrNull()?.takeIf { it > 0 }
    val selected = when (choice) {
        RuleChoice.Off -> Retention.Off
        RuleChoice.After -> positive?.days?.takeIf { it.isFinite() }?.let(Retention::AfterDelay)
        RuleChoice.Last -> positive?.let(Retention::LastPerTitle)
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Release completed downloads", style = MaterialTheme.typography.titleMedium)
        Text("Keep protects a copy. If you stop keeping it, it may be deleted immediately. Older versions go once the new download is complete.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RuleChoice.entries.forEach { option ->
                FilterChip(choice == option, onClick = { selectedName = option.name }, label = { Text(option.label) }, enabled = enabled)
            }
        }
        if (choice != RuleChoice.Off) {
            OutlinedTextField(
                value, onValueChange = { if (after) days = it else count = it },
                modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = enabled,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                label = { Text(if (after) "Days to wait" else "Completed chapters to keep per title") },
                isError = selected == null,
            )
        }
        Button(enabled = enabled && selected != null && selected != rule, onClick = { selected?.let(onPreview) }) { Text("Preview") }
    }
}

private fun StoredDownload.label() = buildString {
    append(name)
    if (!current) append(" · Older version $revision")
    if (state == OfflineCopyState.Partial) append(" · Partial")
    append(" · ${sizeOf(bytes)}")
}

private fun sizeOf(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    var unit = 1024L
    for (label in listOf("KiB", "MiB", "GiB", "TiB")) {
        if (bytes / unit < 1024 || label == "TiB") return "${bytes / unit}.${bytes % unit * 10 / unit} $label"
        unit *= 1024
    }
    return "$bytes B"
}
