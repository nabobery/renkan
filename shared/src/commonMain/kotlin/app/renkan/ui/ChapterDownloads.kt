// Adapted from MangaScreen.kt and DownloadDropdownMenu.kt of Mihon (https://github.com/mihonapp/mihon,
// commit f0c8ccac1594433af68add8fd8ee0d02d2b1291e), licensed under the Apache License, Version 2.0.
// Renkan scopes selection to one library edition and confirms the source account before queuing.

package app.renkan.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.renkan.library.ChapterDownload
import app.renkan.library.LibraryChapter
import app.renkan.library.LibraryEdition
import app.renkan.library.downloads.ChapterChoice
import app.renkan.library.downloads.Downloads
import app.renkan.library.storage.AccountConfirmation
import app.renkan.library.storage.AccountToken
import app.renkan.library.storage.ChapterId

private const val EDITION_CHANGED = "The edition changed. Choose the chapters again."

internal class ChapterDownloads(val downloads: Downloads) {
    var currentEdition: () -> LibraryEdition? = { null }
    var editionChanged by mutableStateOf(false)
        private set
    var selecting by mutableStateOf<LibraryEdition?>(null)
        private set
    var selected by mutableStateOf(emptySet<ChapterId>())
        private set
    var choice by mutableStateOf<Pair<LibraryEdition, ChapterChoice>?>(null)

    fun select(edition: LibraryEdition?, chapter: ChapterId? = null) {
        choice = null
        editionChanged = false
        selecting = edition
        selected = setOfNotNull(chapter)
    }

    fun toggle(id: ChapterId) {
        editionChanged = false
        selected = if (id in selected) selected - id else selected + id
    }

    fun checkEdition(expected: LibraryEdition): LibraryEdition? {
        if (editionChanged) return null
        val current = currentEdition()?.takeIf { it.id == expected.id }
        if (current == null) editionChanged = true
        return current
    }

    fun askForSelected() {
        val expected = selecting ?: return
        val edition = checkEdition(expected) ?: return
        val chapters = edition.chapters.mapNotNull { it.id.takeIf(selected::contains) }
        if (chapters.isNotEmpty()) choice = edition to ChapterChoice.Selected(edition.id, chapters)
    }
}

@Composable
internal fun ChapterDownloadMenu(edition: LibraryEdition, label: String, actions: ChapterDownloads) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }, modifier = Modifier.size(48.dp)) { Icon(DownloadArrow, contentDescription = "Download chapters of $label") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            for (count in listOf(1, 5, 10)) {
                DropdownMenuItem(
                    text = { Text(if (count == 1) "Next 1 unread chapter" else "Next $count unread chapters") },
                    onClick = {
                        expanded = false
                        actions.choice = edition to ChapterChoice.Next(edition.id, count)
                    },
                )
            }
            DropdownMenuItem(
                text = { Text("Select chapters") },
                onClick = {
                    expanded = false
                    actions.select(edition)
                },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SelectionBar(actions: ChapterDownloads) {
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(modifier = LibraryActionSize, onClick = { actions.select(null) }) { Text("Cancel") }
        Text("${actions.selected.size} selected", style = MaterialTheme.typography.labelLarge)
        TextButton(
            modifier = LibraryActionSize,
            enabled = actions.selected.isNotEmpty() && !actions.editionChanged,
            onClick = actions::askForSelected,
        ) { Text("Download selected") }
        if (actions.editionChanged && actions.choice == null) Text(EDITION_CHANGED, color = MaterialTheme.colorScheme.error)
    }
}

@Composable
internal fun ChapterDownloadIndicator(chapter: LibraryChapter, onSelect: () -> Unit) {
    val (icon, state) = when {
        chapter.downloadPagesChanged -> DownloadWarning to "New pages available"
        chapter.failedPages > 0 -> DownloadWarning to "${chapter.failedPages} can't be shown"
        chapter.download == ChapterDownload.Complete -> DownloadComplete to "Downloaded"
        chapter.download == ChapterDownload.Partial -> DownloadPartial to "Partly downloaded"
        else -> DownloadArrow to "Not downloaded"
    }
    IconButton(onClick = onSelect, modifier = Modifier.size(48.dp).semantics { stateDescription = state }) {
        Icon(
            icon, contentDescription = "Select ${chapter.title} for download",
            tint = if (icon == DownloadWarning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
    }
}

private data class ConfirmedDownload(val account: AccountToken, val count: Int)

@Composable
internal fun DownloadConfirmation(actions: ChapterDownloads) {
    val pending = actions.choice ?: return
    val (edition, choice) = pending
    val source = edition.sourceId ?: return
    var account by remember(actions, source, choice) { mutableStateOf<AccountToken?>(null) }
    var count by remember(actions, source, choice) { mutableStateOf<Int?>(null) }
    var error by remember(actions, source, choice) { mutableStateOf<String?>(null) }
    var changed by remember(actions, source, choice) { mutableStateOf<String?>(null) }
    var confirmed by remember(actions, source, choice) { mutableStateOf<ConfirmedDownload?>(null) }
    var retry by remember(actions, source, choice) { mutableIntStateOf(0) }
    val submission = confirmed
    LaunchedEffect(actions, source, choice, submission, retry) {
        if (actions.editionChanged) return@LaunchedEffect
        val latest = actions.downloads.account(source)
        if (latest == null) {
            account = null
            count = null
            changed = null
            error = "Could not check the source account. Try again."
            return@LaunchedEffect
        }
        if (account != null && account != latest) changed = "The account changed. Check it again."
        account = latest
        actions.downloads.preview(source, choice).collect { chapters ->
            if (actions.choice !== pending || confirmed !== submission) return@collect
            if (count != null && count != chapters?.size) changed = "The count changed. Check it again."
            count = chapters?.size
            error = if (chapters == null) "Could not check the chapters. Try again." else null
            if (submission != null) {
                confirmed = null
                if (actions.checkEdition(edition) != null && latest == submission.account && chapters?.size == submission.count) {
                    actions.select(null)
                    actions.downloads.start(AccountConfirmation(source, latest), choice, submission.count)
                }
            }
        }
    }
    val shown = account
    val shownCount = count
    val dismiss = {
        if (actions.editionChanged) actions.select(null) else actions.choice = null
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Download chapters?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (actions.editionChanged) {
                    Text(EDITION_CHANGED, color = MaterialTheme.colorScheme.error)
                    return@Column
                }
                changed?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Text(when (shown) {
                    null -> error ?: "Checking the source account…"
                    AccountToken.None -> "${edition.sourceName} · Signed out"
                    else -> "${edition.sourceName} · Signed in"
                })
                if (shown != null) Text(when (shownCount) {
                    null -> error ?: "Checking chapters…"
                    0 -> "No chapters to add"
                    1 -> "Adds 1 chapter"
                    else -> "Adds $shownCount chapters"
                })
                if (shownCount == 0) Text(
                    if (choice is ChapterChoice.Selected) "Already downloaded, in the queue, or no longer listed."
                    else "No listed unread chapters need downloading.",
                )
            }
        },
        confirmButton = {
            if (shown == null && error != null) TextButton(
                modifier = LibraryActionSize,
                onClick = {
                    confirmed = null
                    error = null
                    retry++
                },
            ) { Text("Retry") }
            if (shown != null && shownCount != null) TextButton(
                modifier = LibraryActionSize,
                enabled = shownCount > 0 && submission == null && !actions.editionChanged,
                onClick = {
                    if (actions.editionChanged || confirmed != null || actions.choice !== pending) return@TextButton
                    if (count == shownCount && account == shown && shownCount > 0) confirmed = ConfirmedDownload(shown, shownCount)
                },
            ) { Text(if (shown == AccountToken.None) "Download signed out" else "Download") }
        },
        dismissButton = { TextButton(modifier = LibraryActionSize, onClick = dismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun DownloadMessage(message: String, dismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = dismiss) { Text("Dismiss") }
    }
}

internal val DownloadArrow = downloadIcon("Download", "M11 3h2v10l4-4 1.5 1.5L12 17l-6.5-6.5L7 9l4 4zM4 18h16v2H4z")
private val DownloadComplete = downloadIcon("Downloaded", "M4 10l5 5 11-11 1.5 1.5L9 18 2.5 11.5zM4 20h16v2H4z")
private val DownloadPartial = downloadIcon("Partial", "M11 3h2v10l4-4 1.5 1.5L12 17l-6.5-6.5L7 9l4 4zM4 18h8v2H4zM14 18h2v2h-2zM18 18h2v2h-2z")
private val DownloadWarning = downloadIcon("Warning", "M11 3h2v10h-2zM11 15h2v2h-2zM4 19h16v2H4z")
internal val DragLines = downloadIcon("Drag lines", "M4 8h16v2H4zM4 14h16v2H4z")

private fun downloadIcon(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
    .addPath(pathData = addPathNodes(path), fill = SolidColor(Color.Black)).build()
