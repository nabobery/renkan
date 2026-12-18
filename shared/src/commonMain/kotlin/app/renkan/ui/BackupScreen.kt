package app.renkan.ui

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.renkan.backup.AndroidBackupApp
import app.renkan.backup.BackupEncoding
import app.renkan.backup.BackupGroup
import app.renkan.backup.BackupLoss
import app.renkan.backup.BackupPreview
import app.renkan.backup.BackupPreviews
import app.renkan.backup.BackupState
import app.renkan.backup.BlockReason
import app.renkan.backup.CategoryConflicts
import app.renkan.backup.GroupCount
import app.renkan.backup.LossReason
import app.renkan.backup.Omission
import app.renkan.backup.PreviewGroup
import app.renkan.backup.PreviewProblem
import app.renkan.backup.PreviewStep
import app.renkan.backup.RecordCount
import app.renkan.backup.TitlePage
import app.renkan.backup.TitleRow

/** Chooses a backup file and shows what it holds. It offers no way to import it. */
@Composable
internal fun BackupScreen(backups: BackupPreviews, onBack: () -> Unit, modifier: Modifier = Modifier, isLeaving: () -> Boolean = { false }) {
    val shown = backups.state.collectAsState().value
    val state = if (isLeaving()) BackupState.Working(PreviewStep.Closing) else shown
    var focusedResult by rememberSaveable { mutableStateOf<Int?>(null) }
    LaunchedEffect(state is BackupState.Shown) { if (state !is BackupState.Shown) focusedResult = null }
    Scaffold(
        modifier = modifier,
        topBar = { RepositoryTopBar("Check a backup", "Back to library", onBack, notice = null, onDismissNotice = {}) },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding)) {
            val statusHeight = maxHeight / 3
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                // Outside the list and always there, so each change of it is announced however far the list is scrolled.
                Row(
                    Modifier.repositoryContent().heightIn(max = statusHeight).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (state is BackupState.Working) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.size(12.dp))
                    }
                    Text(state.status(), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                LazyColumn(
                    Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    item {
                        Explanation("Renkan reads the file you choose and shows what it holds. It imports nothing, and neither the file nor your library changes.")
                    }
                    item { Choices(state, backups, choose = { if (!isLeaving()) backups.choose() }) }
                    if (state is BackupState.Shown) preview(state, backups, needsFocus = { focusedResult != state.result }, onFocused = { focusedResult = state.result })
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Choices(state: BackupState, backups: BackupPreviews, choose: () -> Unit) {
    FlowRow(Modifier.repositoryContent(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (state) {
            is BackupState.Idle -> Button(onClick = choose) { Text("Choose a file") }
            is BackupState.Working -> if (state.step != PreviewStep.Closing) TextButton(onClick = backups::close) { Text("Cancel") }
            is BackupState.AppNeeded -> {
                state.choices.sorted().forEach { app -> OutlinedButton(onClick = { backups.readAs(app) }) { Text(app.label()) } }
                TextButton(onClick = backups::close) { Text("Cancel") }
            }
            is BackupState.Shown -> OutlinedButton(onClick = choose) { Text("Choose another file") }
        }
    }
}

private fun LazyListScope.preview(shown: BackupState.Shown, backups: BackupPreviews, needsFocus: () -> Boolean, onFocused: () -> Unit) {
    val preview = shown.preview
    item(key = "file") { ResultHeading("What the file holds", needsFocus, onFocused) }

    item { Heading("What to include") }
    items(preview.groups, key = { it.group.name }) { row ->
        key(shown.result, row.group) {
            GroupRow(row, row.group in preview.selection.groups) { selected -> backups.select(shown.result, row.group, selected) }
        }
    }
    if (preview.chapters.inFile > 0) item { Line("Chapters · ${preview.chapters.summary()}") }
    if (preview.assignments.inFile > 0) item { Line("Category assignments · ${preview.assignments.summary()}") }
    preview.titleFields.forEach { (reason, count) -> item { Line("Title fields left out · $count ${reason.explanation()}") } }
    preview.chapterFields.forEach { (reason, count) -> item { Line("Chapter fields left out · $count ${reason.explanation()}") } }
    if (preview.nonmembers.inFile > 0) {
        item {
            Line(
                "${counted(preview.nonmembers.inFile, "more title")} not in its library, kept only for reading progress: ${preview.nonmembers.summary()}. " +
                    "They wouldn't join your library.",
            )
        }
    }
    if (preview.blocked.isNotEmpty()) {
        item { Heading("Titles that can't be imported") }
        item { Line("A title can have more than one reason.") }
        items(preview.blocked.toList()) { (reason, count) -> Line("$count: ${reason.explanation()}") }
    }

    if (PreviewGroup.Categories in preview.selection.groups) {
        item { Heading("Your library") }
        item { Line(preview.conflicts.explanation()) }
        item { Line("Titles aren't compared yet. Renkan can't reliably tell which account or file a title came from.") }
        if (preview.clashesInFile.visible > 0) {
            item { Line("${counted(preview.clashesInFile.visible, "name")} in the file can't be told apart by Renkan: ${preview.clashesInFile.listed()}. They would need a choice from you.") }
        }
        preview.assignments.omitted[Omission.Repeated]?.let { count -> item { Line("The file names a title's category again ${counted(count, "time")}. Each title would be filed there once.") } }
        preview.assignments.omitted[Omission.NeedsChoice]?.let { count -> item { Line("Titles are filed under these names ${if (count == 1) "once" else "$count times"}. That would be left out until you choose.") } }
    }

    item { Heading("In the whole file") }
    preview.fileLines().forEach { line -> item { Line(line) } }
    if (preview.unnamedReferences > 0) {
        item { Line("${counted(preview.unnamedReferences, "source reference")} without a reliable name. Renkan uses the source ID instead.") }
    }
    if (preview.losses.isNotEmpty() || preview.unusedFields.isNotEmpty()) {
        item { Line("A warning can describe a value Renkan keeps. These warnings are separate from your selection.") }
        items(preview.losses) { Line(it.explanation()) }
        if (preview.unusedFields.isNotEmpty()) {
            item { Line("Not used by the app the file was read for: " + preview.unusedFields.joinToString { "${it.group.label()} field ${it.field} (${it.count})" } + ".") }
        }
    }
    titles(preview, backups)
}

private fun LazyListScope.titles(preview: BackupPreview, backups: BackupPreviews) {
    val page = preview.titles
    item {
        val first = page.index * TitlePage.ROWS + 1
        Heading(if (page.rows.isEmpty()) "No titles to list" else "Titles $first–${first + page.rows.size - 1} of ${page.visible}")
    }
    val unlisted = listOfNotNull(
        page.hidden.takeIf { it > 0 }?.let { "$it hidden in the other app, or that may be" },
        page.blocked.takeIf { it > 0 }?.let { "$it that can't be imported" },
        preview.unlistedSources.takeIf { it > 0 }?.let { "${counted(it, "source")} that no listed title uses" },
    )
    if (unlisted.isNotEmpty()) item { Line("Not listed: ${unlisted.joinToString()}.") }
    if (page.visible > TitlePage.ROWS) {
        item {
            Row(Modifier.repositoryContent(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { backups.showPage(page.index - 1) }, enabled = page.index > 0) { Text("Previous titles") }
                TextButton(onClick = { backups.showPage(page.index + 1) }, enabled = (page.index + 1) * TitlePage.ROWS < page.visible) { Text("Next titles") }
            }
        }
    }
    items(page.rows, key = { it.position }) { TitleLine(it) }
}

/** Takes the focus once for each result, and not again when it is scrolled back into view. */
@Composable
private fun ResultHeading(text: String, needsFocus: () -> Boolean, onFocused: () -> Unit) {
    val requester = remember { FocusRequester() }
    val isDue = needsFocus()
    Text(
        text,
        Modifier.repositoryContent().padding(top = 8.dp).focusRequester(requester).focusable().semantics { heading() },
        style = MaterialTheme.typography.titleMedium,
    )
    LaunchedEffect(isDue) {
        if (!isDue) return@LaunchedEffect
        requester.requestFocus()
        onFocused()
    }
}

@Composable
private fun Heading(text: String) {
    Text(text, Modifier.repositoryContent().padding(top = 16.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun Line(text: String) {
    Text(text, Modifier.repositoryContent(), style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun GroupRow(row: GroupCount, isSelected: Boolean, onSelect: (Boolean) -> Unit) {
    val modifier = Modifier.repositoryContent().heightIn(min = 48.dp)
    Row(
        if (row.isSupported) {
            modifier.semantics {
                onClick {
                    onSelect(!isSelected)
                    true
                }
            }.toggleable(isSelected, role = Role.Checkbox, onValueChange = onSelect)
        } else {
            modifier.semantics(mergeDescendants = true) {}
        },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (row.isSupported) {
            Checkbox(isSelected, onCheckedChange = null)
            Spacer(Modifier.size(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(row.group.label(), style = MaterialTheme.typography.bodyLarge)
            if (row.group == PreviewGroup.SavedSearches && row.isSupported && row.count.inFile > 0) {
                Text("These searches may contain private text. They stay inactive and cannot yet be viewed or used.", style = MaterialTheme.typography.bodyMedium)
            }
            Text(
                when {
                    row.count.inFile == 0 -> "None in the file"
                    row.isSupported -> row.count.summary()
                    else -> "${row.count.inFile} in the file. Renkan can't import these yet."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TitleLine(row: TitleRow) {
    Column(Modifier.repositoryContent().heightIn(min = 48.dp).semantics(mergeDescendants = true) {}) {
        Text(row.title ?: "Untitled", style = MaterialTheme.typography.bodyLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
        Text(
            listOfNotNull(row.source ?: "Files on the other device", counted(row.chapters, "chapter"), "not in its library".takeUnless { row.isMember }).joinToString(" · "),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun BackupState.status(): String = when (this) {
    is BackupState.Idle -> problem?.explanation()?.let { "$it Nothing was imported." } ?: "No backup is open."
    is BackupState.Working -> when (step) {
        PreviewStep.Choosing -> "Waiting for a file…"
        PreviewStep.Copying -> "Copying the file…"
        PreviewStep.Reading -> "Reading the backup…"
        PreviewStep.Closing -> "Closing the backup…"
    }
    is BackupState.AppNeeded -> "Apps read parts of this file differently. Choose the app that made it."
    is BackupState.Shown -> "Nothing was imported. Your choice covers " + listOf(
        counted(preview.included(PreviewGroup.Titles) + preview.nonmembers.included, "title"),
        "reading progress of ${counted(preview.included(PreviewGroup.Reading), "chapter")}",
        counted(preview.included(PreviewGroup.History), "last-read time"),
        preview.included(PreviewGroup.SavedSearches).let { if (it == 1) "1 saved search" else "$it saved searches" },
    ).joinToString() + "." + if (preview.hasFreshContent) "" else " A first import needs a title or category."
}

private fun BackupPreview.included(group: PreviewGroup): Int = groups.firstOrNull { it.group == group }?.count?.included ?: 0

private fun PreviewProblem.explanation(): String = when (this) {
    PreviewProblem.UnsupportedFormat -> "Renkan can't check this kind of backup yet."
    PreviewProblem.Unreadable -> "The file is damaged, incomplete or no backup."
    PreviewProblem.TooLarge -> "The backup is too large for Renkan to check on this device."
    PreviewProblem.NotEnoughMemory -> "There isn't enough memory to check a backup now."
    PreviewProblem.Incomplete -> "The file's size changed while Renkan copied it, or only part of it arrived. Try again."
    PreviewProblem.Unavailable -> "Renkan couldn't open or copy the file. It may have moved, or access to it may have ended."
}

private fun AndroidBackupApp.label(): String = when (this) {
    AndroidBackupApp.Mihon -> "Mihon"
    AndroidBackupApp.Komikku -> "Komikku"
}

private fun BackupPreview.fileLines(): List<String> = listOfNotNull(
    app?.let { "Read as a ${it.label()} backup." } ?: "The file doesn't say which app made it.",
    "It uses an older backup format.".takeIf { hasEarlyRecords },
    when {
        evidence.encoding == BackupEncoding.VerifiedGzip -> null
        evidence.isSizeKnown -> "Renkan copied all of it, but the file has no checksum, so it can't tell whether the backup was already incomplete."
        else -> "The file has no checksum and its size wasn't given, so Renkan can't tell whether part of it is missing."
    },
)

private fun PreviewGroup.label(): String = when (this) {
    PreviewGroup.Titles -> "Titles in its library"
    PreviewGroup.Categories -> "Categories"
    PreviewGroup.Reading -> "Read marks, bookmarks and places"
    PreviewGroup.History -> "Last-read times"
    PreviewGroup.Trackers -> "Tracker links"
    PreviewGroup.SavedSearches -> "Saved searches"
    PreviewGroup.Feeds -> "Feeds"
    PreviewGroup.MergedSeries -> "Merged titles"
    PreviewGroup.CustomDetails -> "Edited details"
}

private fun RecordCount.summary(): String = (listOf("$included of $inFile included") + omitted.map { (reason, count) -> "$count ${reason.explanation()}" }).joinToString()

private fun Omission.explanation(): String = when (this) {
    Omission.Unsupported -> "Renkan can't import yet"
    Omission.NotSelected -> "not selected"
    Omission.Unclear -> "unclear, so left out"
    Omission.NoReadingSelected -> "without selected reading progress"
    Omission.NeedsTitle -> "left out with their titles"
    Omission.NeedsCategories -> "hidden there, so they need Categories"
    Omission.NeedsMember -> "that merge a title left out"
    Omission.MissingRecord -> "of something the file doesn't hold"
    Omission.UnknownTime -> "without a known time"
    Omission.NeedsChoice -> "that need a choice between names"
    Omission.Unstorable -> "with text that cannot be kept safely"
    Omission.Repeated -> "repeated"
}

private fun BlockReason.explanation(): String = when (this) {
    BlockReason.SameSeriesKey -> "in the file more than once"
    BlockReason.MergesBlockedSeries -> "merges a title that can't be imported"
    BlockReason.AmbiguousCategory -> "filed under a category that can't be told from another"
    BlockReason.MissingCategory -> "filed under a category the file doesn't hold"
    BlockReason.InvalidIdentity -> "without a usable key or category name"
    BlockReason.SavedFilter -> "a saved filter"
    BlockReason.SameChapterKey -> "a chapter that is in the file more than once"
    BlockReason.SameHistoryKey -> "several last-read times for one chapter"
    BlockReason.AmbiguousChapter -> "a last-read time of a chapter that is in the file more than once"
    BlockReason.LibraryLocked, BlockReason.UnmatchedLock, BlockReason.LibraryLockUnknown -> "locked in the other app, or may be"
    BlockReason.HistoryLocked, BlockReason.HistoryLockUnknown -> "with a history that is locked in the other app, or may be"
}

private fun CategoryConflicts?.explanation(): String = when {
    this == null -> "Renkan couldn't compare your library's categories now."
    visible == 0 && hidden == 0 -> "Your library has no category with the same name."
    else -> buildString {
        if (visible > 0) append("Your library already has ${if (visible == 1) "this category" else "these $visible categories"}: ${listed()}.")
        if (hidden > 0) append(if (visible > 0) " $hidden more match, with a hidden category on either side." else "$hidden match, with a hidden category on either side.")
    }
}

private fun CategoryConflicts.listed(): String = names.joinToString { "“$it”" } + if (visible > names.size) " and ${visible - names.size} more" else ""

private fun BackupLoss.explanation(): String = "${group.label()}, $field: $count ${reason.explanation()}"

private fun LossReason.explanation(): String = when (this) {
    LossReason.Unrecognised -> "not recognised"
    LossReason.NotImported -> "left out on purpose"
    LossReason.MissingLabel -> "without a usable name"
    LossReason.DanglingReference -> "of something the file doesn't hold"
    LossReason.AmbiguousIdentity -> "that can't be told apart"
    LossReason.AmbiguousMeaning -> "that apps understand differently"
    LossReason.OutOfRange -> "out of range"
    LossReason.UnknownTime -> "without a known time"
    LossReason.InvalidIdentity -> "that Renkan can't store"
}

private fun BackupGroup.label(): String = when (this) {
    BackupGroup.Backup -> "Backup"
    BackupGroup.Series, BackupGroup.Manga -> "Titles"
    BackupGroup.Chapters -> "Chapters"
    BackupGroup.History -> "Last-read times"
    BackupGroup.Trackers -> "Tracker links"
    BackupGroup.Categories -> "Categories"
    BackupGroup.Sources -> "Sources"
    BackupGroup.SavedSearches -> "Saved searches"
    BackupGroup.Feeds -> "Feeds"
    BackupGroup.MergedSeries -> "Merged titles"
    BackupGroup.Settings -> "Settings"
    BackupGroup.ExtensionStores -> "Extension repositories"
    BackupGroup.Library -> "Library"
    BackupGroup.ReadingSessions -> "Reading sessions"
    BackupGroup.Updates -> "Updates"
    BackupGroup.Vocabulary -> "Vocabulary"
    BackupGroup.SourceLists -> "Source lists"
}
