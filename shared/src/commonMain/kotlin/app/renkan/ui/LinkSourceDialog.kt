package app.renkan.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLinkCounts
import app.renkan.library.storage.SourceLinkRefusal
import app.renkan.source.ConfiguredSource
import app.renkan.source.SourceLinkChoice
import app.renkan.source.SourceLinkMatch
import app.renkan.source.SourceStanding

/**
 * The numbers a link would make, as [choice] says: the chapters that match, the ones the source adds
 * and the ones only the backup has. The person confirms them, also when the backup has no chapter.
 */
internal fun chapters(counts: SourceLinkCounts): String {
    fun counted(number: Int, one: String, many: String) = if (number == 1) "1 $one" else "$number $many"
    return "${counted(counts.matched, "chapter matches", "chapters match")} · " +
        "${counted(counts.added, "is new", "are new")} · " +
        "${counts.missing} the source doesn't list"
}

/**
 * What linking the title shown to [choice]'s imported title would do, and what it costs: every later
 * link of that collection's source uses the same one, a link can't be undone, and later imports leave
 * the title alone.
 */
@Composable
internal fun LinkSourceDialog(choice: SourceLinkChoice, sourceName: String, onConfirm: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Link to source?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Link “${choice.title}” to $sourceName", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                Text(
                    "Collection ${choice.collectionNumber} · first imported ${readAgoInstant(choice.firstImported)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(chapters(choice.counts), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                Text(
                    "Every later link of this collection's source will use the same one. A link can't be undone.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "Later imports of a backup will leave this title alone, also its chapters that have no file or source.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = { TextButton(modifier = LibraryActionSize, onClick = onConfirm) { Text("Link it") } },
        dismissButton = { TextButton(modifier = LibraryActionSize, onClick = onCancel) { Text("Cancel") } },
    )
}

/**
 * The imported titles Read or Add found before storing the source's edition. Each says which collection
 * it came from and when that was first imported; the person links one of them or keeps all apart.
 */
@Composable
internal fun SourceMatchDialog(
    matches: List<SourceLinkMatch>,
    onChoose: (SourceLinkMatch) -> Unit,
    onKeepApart: () -> Unit,
    onClose: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Link an imported title?") },
        text = {
            LazyColumn {
                item {
                    Text(
                        if (matches.size == 1) "This title may match one in your backup. Choose it to review the link, or keep them apart."
                        else "Choose one of the ${matches.size} possible matches to review the link, or keep them apart.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                items(matches, key = { it.editionId.value }) { match ->
                    Column(
                        Modifier.fillMaxWidth().clickable(role = Role.Button) { onChoose(match) }
                            .heightIn(min = 48.dp).padding(vertical = 12.dp),
                    ) {
                        Text(match.title, style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Collection ${match.collectionNumber} · first imported ${readAgoInstant(match.firstImported)}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(modifier = LibraryActionSize, onClick = onKeepApart) { Text("Keep them apart") } },
        dismissButton = { TextButton(modifier = LibraryActionSize, onClick = onClose) { Text("Close") } },
    )
}

/** The day [instant] names, as the library writes dates. */
internal fun readAgoInstant(instant: kotlin.time.Instant): String = instant.utcDate()

/** Says why a title that the person chose can't be linked, in the words the reason has. */
@Composable
internal fun LinkRefused(refusal: SourceLinkRefusal) {
    Text(refusal.words, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
}

/**
 * The sources the first link of a collection may choose between, since every later link of that
 * collection uses the same one and a link can't be undone. Only a source that can be asked is offered.
 */
@Composable
internal fun LinkSourceChooser(
    title: String,
    sources: List<ConfiguredSource>,
    checking: Boolean,
    onChoose: (SourceInstanceId) -> Unit,
    onCancel: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(if (checking) "Checking this collection's source…" else "Choose this collection's source") },
        text = {
            if (checking) return@AlertDialog
            val ready = sources.filter { it.standing == SourceStanding.Ready }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Text(
                        "Every later link of this collection's source will use the same one. A link can't be undone.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (ready.isEmpty()) item {
                    Text("No source can be asked now. Check them under Sources.", style = MaterialTheme.typography.bodyMedium)
                } else item {
                    Text("Find “$title” in one of them:", style = MaterialTheme.typography.bodyMedium)
                }
                items(ready, key = { it.id.value }) { source ->
                    Text(
                        source.name,
                        Modifier.fillMaxWidth()
                            .clickable(role = Role.Button, onClickLabel = "Find the title in ${source.name}") { onChoose(source.id) }
                            .heightIn(min = 48.dp)
                            .padding(vertical = 12.dp),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(modifier = LibraryActionSize, onClick = onCancel) { Text("Cancel") } },
    )
}
