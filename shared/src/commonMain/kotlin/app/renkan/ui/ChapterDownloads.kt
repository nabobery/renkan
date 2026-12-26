// Adapted from MangaScreen.kt and DownloadDropdownMenu.kt of Mihon (https://github.com/mihonapp/mihon,
// commit f0c8ccac1594433af68add8fd8ee0d02d2b1291e), licensed under the Apache License, Version 2.0.
// Renkan scopes selection to one library edition and confirms the source account before queuing.

package app.renkan.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.renkan.library.LibraryChapter
import app.renkan.library.LibraryEdition
import app.renkan.library.downloads.ChapterChoice
import app.renkan.library.downloads.Downloads
import app.renkan.library.storage.AccountConfirmation
import app.renkan.library.storage.AccountToken
import app.renkan.library.storage.ChapterId

internal class ChapterDownloads(val downloads: Downloads) {
    var selecting by mutableStateOf<LibraryEdition?>(null)
        private set
    var selected by mutableStateOf(emptySet<ChapterId>())
        private set
    var choice by mutableStateOf<Pair<LibraryEdition, ChapterChoice>?>(null)

    fun select(edition: LibraryEdition?, chapter: ChapterId? = null) {
        selecting = edition
        selected = setOfNotNull(chapter)
    }

    fun toggle(id: ChapterId) {
        selected = if (id in selected) selected - id else selected + id
    }

    fun askForSelected() {
        val edition = selecting ?: return
        val chapters = edition.chapters.mapNotNull { it.id.takeIf(selected::contains) }
        if (chapters.isNotEmpty()) choice = edition to ChapterChoice.Selected(edition.id, chapters)
    }
}

@Composable
internal fun ChapterDownloadMenu(edition: LibraryEdition, label: String, actions: ChapterDownloads) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) { Icon(DownloadArrow, contentDescription = "Download chapters of $label") }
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

@Composable
internal fun SelectionBar(actions: ChapterDownloads) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { actions.select(null) }) { Text("Cancel") }
        Text("${actions.selected.size} selected", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
        TextButton(enabled = actions.selected.isNotEmpty(), onClick = actions::askForSelected) { Text("Download selected") }
    }
}

@Composable
internal fun SelectableChapter(chapter: LibraryChapter, actions: ChapterDownloads) {
    val checked = chapter.id in actions.selected
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox) { actions.toggle(chapter.id) }.padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked, onCheckedChange = null)
        val translation = chapter.translation?.takeIf(String::isNotBlank)
        Text(listOfNotNull(chapter.title, translation).joinToString(" · "), Modifier.padding(start = 12.dp))
    }
}

@Composable
internal fun DownloadConfirmation(actions: ChapterDownloads) {
    val pending = actions.choice ?: return
    val (edition, choice) = pending
    val source = edition.sourceId ?: return
    var account by remember(actions, source, choice) { mutableStateOf<AccountToken?>(null) }
    var count by remember(actions, source, choice) { mutableStateOf<Int?>(null) }
    var error by remember(actions, source, choice) { mutableStateOf<String?>(null) }
    LaunchedEffect(actions, source, choice) {
        account = actions.downloads.account(source)
        if (account == null) {
            error = "Could not check the source account. Try again."
            return@LaunchedEffect
        }
        actions.downloads.preview(source, choice).collect { chapters ->
            count = chapters?.size
            error = if (chapters == null) "Could not check the chapters. Try again." else null
        }
    }
    val shown = account
    val shownCount = count
    val dismiss = { actions.choice = null }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Download chapters?") },
        text = {
            Column {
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
            }
        },
        confirmButton = {
            if (shown != null && shownCount != null) TextButton(enabled = shownCount > 0, onClick = {
                if (actions.choice !== pending) return@TextButton
                dismiss()
                actions.select(null)
                actions.downloads.start(AccountConfirmation(source, shown), choice, shownCount)
            }) { Text("Download") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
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
internal val DragLines = downloadIcon("Drag lines", "M4 8h16v2H4zM4 14h16v2H4z")

private fun downloadIcon(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
    .addPath(pathData = addPathNodes(path), fill = SolidColor(Color.Black)).build()
