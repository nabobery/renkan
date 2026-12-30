// Based on Mihon (https://github.com/mihonapp/mihon, commit f0c8ccac1594433af68add8fd8ee0d02d2b1291e)
// and Komikku (https://github.com/komikku-app/komikku, commit 1cda457c90aa92fee885c73ecf4037641ca8e107)
// app/src/main/java/eu/kanade/presentation/more/settings/screen/data/RestoreBackupScreen.kt
// Licensed under the Apache License, Version 2.0.
// Renkan changed the sections and choices for offline previews and separate import confirmation.

package app.renkan.ui

import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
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
import app.renkan.backup.DEVICE_FILES
import app.renkan.backup.GroupCount
import app.renkan.backup.LossReason
import app.renkan.backup.MergeRefusal
import app.renkan.backup.MergeStage
import app.renkan.backup.Omission
import app.renkan.backup.PreviewGroup
import app.renkan.backup.PreviewProblem
import app.renkan.backup.PreviewStep
import app.renkan.backup.RecordCount
import app.renkan.backup.RestoreActions
import app.renkan.backup.RestoreFrame
import app.renkan.backup.RestoreStatus
import app.renkan.backup.RestoreStep
import app.renkan.backup.RestoreVisit
import app.renkan.backup.RestoreWindow
import app.renkan.backup.TitlePage
import app.renkan.backup.TitleRow
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.LocalLibrary

@Composable
internal fun BackupScreen(
    backups: BackupPreviews,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    isLeaving: () -> Boolean = { false },
    library: LocalLibrary? = null,
    visit: RestoreVisit? = null,
    backLabel: String = "Back to library",
) {
    val window = backups as? RestoreWindow
    val frame = window?.frame?.collectAsState()?.value
    // One state, so that the result and the last receipt shown are always of the same moment.
    val outcome = window?.outcome?.collectAsState()?.value
    val result = outcome?.status
    val last = outcome?.last
    val actions = remember(backups, frame, visit) { if (frame == null) backups else checkNotNull(visit).actions(frame) }
    val shown = frame?.state ?: backups.state.collectAsState().value
    val listing = library?.state?.collectAsState()?.value
    val state = when {
        isLeaving() -> BackupState.Working(PreviewStep.Closing)
        frame?.merge != null && listing == null -> BackupState.Working(PreviewStep.Reading)
        frame?.listingVersion != null && listing != null &&
            (!listing.categoriesCurrent || listing.listingVersion != frame.listingVersion) -> BackupState.Working(PreviewStep.Reading)
        else -> shown
    }
    var focusedResult by rememberSaveable { mutableStateOf<Int?>(null) }
    val merge = frame?.merge?.takeIf { state == BackupState.Merging }
    val comparison = merge?.comparison?.takeIf { merge.stage == MergeStage.Compared }
    // What is typed is private, so it is never saved.
    val names = remember(window, comparison, frame?.listingVersion) { mutableStateMapOf<Int, String>() }
    // Only the opaque number of the comparison, so that a recreated screen leaves the focus where the person moved it.
    var focusedComparison by rememberSaveable { mutableStateOf<Long?>(null) }
    val listState = rememberLazyListState()
    val previewResult = (state as? BackupState.Shown)?.result
    var readyForFocus by remember(previewResult) { mutableStateOf(false) }
    LaunchedEffect(previewResult, listState) {
        if (previewResult == null) {
            focusedResult = null
        } else if (focusedResult != previewResult) {
            listState.scrollToItem(0)
            readyForFocus = true
        }
    }
    var comparisonReady by remember(comparison) { mutableStateOf(false) }
    LaunchedEffect(comparison, listState) {
        if (comparison == null) {
            focusedComparison = null
        } else if (focusedComparison != comparison) {
            listState.scrollToItem(0)
            // The file and destination can fill a small window before the heading is composed.
            if (listState.layoutInfo.visibleItemsInfo.none { it.index == 2 }) listState.scrollToItem(2)
            comparisonReady = true
        }
    }
    var outcomeIsHistory by remember(window, result) { mutableStateOf(false) }
    if ((result is RestoreStatus.Imported || result is RestoreStatus.NotMerged) && shown !is BackupState.Idle) {
        SideEffect { outcomeIsHistory = true }
    }
    Scaffold(
        modifier = modifier,
        topBar = { key(frame) { RepositoryTopBar("Check a backup", backLabel, onBack, notice = null, onDismissNotice = {}) } },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding)) {
            val statusHeight = maxHeight / 3
            val showOutcome = (state == BackupState.Idle() && !outcomeIsHistory) ||
                result == RestoreStatus.Finishing || result == RestoreStatus.Unknown
            val receiptNotice = if (showOutcome) result?.notice() else null
            val reviewStep = if (state is BackupState.Shown) frame?.step else null
            val notice = receiptNotice ?: merge?.status() ?: reviewStep?.notice() ?: state.status()
            val showProgress = if (showOutcome) {
                result == RestoreStatus.Loading || result == RestoreStatus.Finishing
            } else {
                state is BackupState.Working || merge?.isBusy == true ||
                    reviewStep == RestoreStep.Checking || reviewStep == RestoreStep.Preparing
            }
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                // Outside the list and always there, so each change of it is announced however far the list is scrolled.
                Row(
                    Modifier.repositoryContent().heightIn(max = statusHeight)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showProgress) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.size(12.dp))
                    }
                    NoticeLine(notice, isHeading = showOutcome && result is RestoreStatus.Imported)
                }
                LazyColumn(
                    Modifier.weight(1f).fillMaxWidth(),
                    state = listState,
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    item(key = "file") {
                        Column(Modifier.repositoryContent(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (visit != null && frame != null && result != null) {
                                if (listing != null && listing.loaded && listing.writable && !listing.categoriesCurrent && !listing.updatingPrivacy &&
                                    !listing.updatingRestore && result != RestoreStatus.Finishing
                                ) {
                                    val version = listing.listingVersion
                                    BackupSection {
                                        Line("The library display is out of date. Refreshing only reads the library.")
                                        TextButton(onClick = { visit.refresh(version) }) { Text("Refresh library") }
                                    }
                                }
                                Receipt(result, last, visit, showOutcome)
                                if (result == RestoreStatus.Finishing || result == RestoreStatus.Unknown) return@Column
                            } else {
                                Explanation("Renkan reads the file you choose and shows what it holds. It imports nothing, and neither the file nor your library changes.")
                            }
                            key(frame) { Choices(state, actions, choose = { if (!isLeaving()) actions.choose() }) }
                            if (state is BackupState.Shown) {
                                if (frame != null && actions is RestoreActions) key(frame) { Review(frame, actions, state.preview) }
                                key(state.result) {
                                    ResultHeading(
                                        "What the file holds",
                                        needsFocus = { readyForFocus && focusedResult != state.result },
                                        onFocused = { focusedResult = state.result },
                                    )
                                }
                            }
                        }
                    }
                    if (result == RestoreStatus.Finishing || result == RestoreStatus.Unknown) return@LazyColumn
                    if (merge != null && actions is RestoreActions) {
                        mergeSections(merge, actions.merge, names, needsFocus = { comparisonReady && focusedComparison != comparison }, onFocused = { focusedComparison = comparison })
                    }
                    if (state is BackupState.Shown) preview(state, actions)
                }
            }
        }
    }
}

@Composable
internal fun BackupSection(title: String? = null, content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.repositoryContent(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (title != null) {
                Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            }
            content()
        }
    }
}

@Composable
private fun NoticeLine(text: String, isHeading: Boolean = false) {
    Text(
        text,
        Modifier.repositoryContent().semantics {
            liveRegion = LiveRegionMode.Polite
            if (isHeading) heading()
        },
        style = MaterialTheme.typography.bodyMedium,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Choices(state: BackupState, backups: BackupPreviews, choose: () -> Unit) {
    when (state) {
        is BackupState.Idle -> Button(onClick = choose, modifier = Modifier.repositoryContent()) { Text("Choose a file") }
        is BackupState.Working -> if (state.step != PreviewStep.Closing) {
            TextButton(onClick = backups::close) { Text("Cancel") }
        }
        is BackupState.AppNeeded -> BackupSection("Which app made the backup?") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                state.choices.sorted().forEach { app ->
                    OutlinedButton(onClick = { backups.readAs(app) }) { Text(app.label()) }
                }
                TextButton(onClick = backups::close) { Text("Cancel") }
            }
        }
        is BackupState.Shown, BackupState.Merging -> Row(Modifier.repositoryContent()) {
            OutlinedButton(onClick = choose) { Text("Choose another file") }
        }
    }
}

private fun RestoreStep.notice(): String? = when (this) {
    RestoreStep.Preview -> null
    RestoreStep.Checking -> "Checking your selection…"
    RestoreStep.Confirm -> "Check what would be imported, then confirm the import. Nothing was imported yet."
    RestoreStep.Preparing -> "Preparing the import…"
    RestoreStep.Refused -> "Import needs a fresh library. Check the library and try again."
}

@Composable
private fun Review(frame: RestoreFrame, actions: RestoreActions, preview: BackupPreview) {
    when {
        frame.step == RestoreStep.Preparing -> TextButton(onClick = actions::close) { Text("Cancel preparation") }
        frame.step == RestoreStep.Checking -> Unit
        frame.step == RestoreStep.Confirm -> BackupSection("First import") {
            Line("Selected groups · ${preview.selection.groups.joinToString { it.label() }}")
            Line("Only the selected records shown below will be kept. Pages are not included. Titles stay disconnected and saved searches stay inactive.")
            Line("Keep the original backup. A partial import cannot be completed by merging another file.")
            Button(onClick = actions::confirm, modifier = Modifier.fillMaxWidth()) { Text("Confirm import") }
        }
        !preview.evidence.isSizeKnown && preview.evidence.encoding != BackupEncoding.VerifiedGzip ->
            Line("The file may be incomplete. Choose a fresh gzip backup to import.")
        frame.canReview -> Button(onClick = actions::review, modifier = Modifier.repositoryContent()) { Text("Review import") }
    }
}

private fun String.words() = replace(Regex("([a-z])([A-Z])"), "$1 $2").lowercase()

private fun MergeRefusal.notice(): String = when (this) {
    MergeRefusal.Stale -> "Your library changed after the review, so nothing was imported."
    MergeRefusal.TooLarge -> "Your library is now too large to compare with the file on this device, so nothing was imported."
}

private fun RestoreStatus.notice(): String? = when (this) {
    RestoreStatus.Empty -> null
    RestoreStatus.Loading -> "Checking the last import…"
    RestoreStatus.Finishing -> "Finishing import…"
    RestoreStatus.NotApplied -> "The import was not applied."
    is RestoreStatus.NotMerged -> reason.notice()
    RestoreStatus.Conflict -> "The recorded import does not match."
    RestoreStatus.Unavailable -> "The library could not be opened."
    RestoreStatus.Unknown -> "The import result could not be read, so no new import can start."
    is RestoreStatus.Imported -> "Last import · $at"
}

/** The [result] of the last import that was started, and apart from it the [last] one that the library has a receipt of. */
@Composable
private fun Receipt(result: RestoreStatus, last: RestoreStatus.Imported?, visit: RestoreVisit, showOutcome: Boolean) {
    when (result) {
        RestoreStatus.Empty, RestoreStatus.Finishing -> Unit
        RestoreStatus.Loading -> if (!showOutcome) Line("Checking the last import…")
        RestoreStatus.NotApplied -> Line("The import was not applied. Choose the file again to start over.")
        is RestoreStatus.NotMerged -> {
            if (!showOutcome) Line(result.reason.notice())
            if (result.reason == MergeRefusal.Stale) Line("Compare the file again.")
        }
        RestoreStatus.Conflict -> Line("The recorded import does not match. No further import will run.")
        RestoreStatus.Unavailable -> Line("The library could not be opened. Reopen it to check the last import.")
        RestoreStatus.Unknown -> BackupSection {
            Line("The import result could not be read. Checking again only reads the result.")
            Button(onClick = visit::checkAgain, modifier = Modifier.fillMaxWidth()) { Text("Check again") }
            Line("Until it can be read, Renkan can't tell whether the import was applied, and no new import can start. If this keeps failing, close Renkan completely and open it again, then check here.")
        }
        is RestoreStatus.Imported -> Imported(result, if (showOutcome) null else result.notice())
    }
    val earlier = last?.takeIf { it !== result && result != RestoreStatus.Finishing && result != RestoreStatus.Loading } ?: return
    if (result == RestoreStatus.Unknown) Line("This doesn't tell whether the import that was just confirmed was applied.")
    Imported(earlier, "Earlier import · ${earlier.at}")
}

@Composable
private fun Imported(result: RestoreStatus.Imported, title: String?) {
    BackupSection(title) {
        Line("Selected groups · ${result.groups.joinToString { it.name.words() }}")
        if (result.discrepancy) Line("Recorded totals differ from the preview. These are the recorded totals.")
        if (result.isMerge) result.mergeLines().forEach { Line(it) }
        else result.counts.forEach { (record, counts) ->
            val label = record.name.words().replaceFirstChar { it.uppercase() }
            val totals = counts.entries.joinToString { (reason, count) -> "$count ${reason.name.words()}" }
            Line("$label · $totals")
        }
    }
}

internal fun RestoreStatus.Imported.mergeLines(): List<String> = buildList {
    add("Merged into your library.")
    val changes = setOf(ImportOutcome.Stored, ImportOutcome.Changed, ImportOutcome.Partial)
    if (counts.values.none { counts -> counts.keys.any { it in changes } }) add("Only source names were updated or allowed to show.")
    counts.forEach { (record, counts) ->
        add(record.label() + " · " + counts.entries.joinToString { (outcome, count) -> "$count ${outcome.explanation()}" })
    }
}

private fun LazyListScope.preview(shown: BackupState.Shown, backups: BackupPreviews) {
    val preview = shown.preview

    item(key = "groups") {
        BackupSection("What to include") {
            Column {
                preview.groups.forEachIndexed { index, row ->
                    key(shown.result, row.group, backups) {
                        if (index > 0) HorizontalDivider()
                        GroupRow(row, row.group in preview.selection.groups) { selected ->
                            backups.select(shown.result, row.group, selected)
                        }
                    }
                }
            }
        }
    }
    if (preview.chapters.inFile > 0) item(key = "chapters") { Line("Chapters · ${preview.chapters.summary()}") }
    if (preview.assignments.inFile > 0) item(key = "assignments") { Line("Category assignments · ${preview.assignments.summary()}") }
    preview.titleFields.forEach { (reason, count) -> item(key = "title field $reason") { Line("Title fields left out · $count ${reason.explanation()}") } }
    preview.chapterFields.forEach { (reason, count) -> item(key = "chapter field $reason") { Line("Chapter fields left out · $count ${reason.explanation()}") } }
    if (preview.nonmembers.inFile > 0) {
        item(key = "nonmembers") {
            val count = counted(preview.nonmembers.inFile, "more title")
            Line("$count not in its library, kept only for reading progress: ${preview.nonmembers.summary()}. They wouldn't join your library.")
        }
    }
    if (preview.blocked.isNotEmpty()) {
        item(key = "blocked") { Heading("Titles that can't be imported") }
        item(key = "blocked reasons") { Line("A title can have more than one reason.") }
        items(preview.blocked.toList(), key = { "blocked ${it.first}" }) { (reason, count) -> Line("$count: ${reason.explanation()}") }
    }

    if (PreviewGroup.Categories in preview.selection.groups) {
        item(key = "library") { Heading("Your library") }
        item(key = "conflicts") { Line(preview.conflicts.explanation()) }
        item(key = "comparison") { Line("Titles aren't compared yet. Renkan can't reliably tell which account or file a title came from.") }
        if (preview.clashesInFile.visible > 0) {
            item(key = "clashes") { Line("${counted(preview.clashesInFile.visible, "name")} in the file can't be told apart by Renkan: ${preview.clashesInFile.listed()}. They would need a choice from you.") }
        }
        preview.assignments.omitted[Omission.Repeated]?.let { count -> item(key = "repeated assignment") { Line("The file names a title's category again ${counted(count, "time")}. Each title would be filed there once.") } }
        preview.assignments.omitted[Omission.NeedsChoice]?.let { count -> item(key = "unresolved assignment") { Line("Titles are filed under these names ${if (count == 1) "once" else "$count times"}. That would be left out until you choose.") } }
    }

    item(key = "evidence") {
        BackupSection("In the whole file") {
            preview.fileLines().forEach { Line(it) }
        }
    }
    if (preview.unnamedReferences > 0) {
        item(key = "unnamed references") { Line("${counted(preview.unnamedReferences, "source reference")} without a reliable name. Renkan uses the source ID instead.") }
    }
    if (preview.losses.isNotEmpty() || preview.unusedFields.isNotEmpty()) {
        item(key = "warnings") { Line("A warning can describe a value Renkan keeps. These warnings are separate from your selection.") }
        items(preview.losses, key = { "loss ${it.group} ${it.field} ${it.reason}" }) { Line(it.explanation()) }
        if (preview.unusedFields.isNotEmpty()) {
            item(key = "unused") {
                val fields = preview.unusedFields.joinToString { "${it.group.label()} field ${it.field} (${it.count})" }
                Line("Not used by the app the file was read for: $fields.")
            }
        }
    }
    titles(shown.result, preview, backups)
}

@OptIn(ExperimentalLayoutApi::class)
private fun LazyListScope.titles(result: Int, preview: BackupPreview, backups: BackupPreviews) {
    val page = preview.titles
    item(key = "title pages") {
        val first = page.index * TitlePage.ROWS + 1
        val title = if (page.rows.isEmpty()) "No titles to list" else "Titles $first–${first + page.rows.size - 1} of ${page.visible}"
        BackupSection(title) {
            val unlisted = listOfNotNull(
                page.hidden.takeIf { it > 0 }?.let { "$it hidden in the other app, or that may be" },
                page.blocked.takeIf { it > 0 }?.let { "$it that can't be imported" },
                preview.unlistedSources.takeIf { it > 0 }?.let { "${counted(it, "source")} that no listed title uses" },
            )
            if (unlisted.isNotEmpty()) Line("Not listed: ${unlisted.joinToString()}.")
            if (page.visible > TitlePage.ROWS) {
                // Not by the actions, which each page replaces, so the button pressed keeps the keyboard focus.
                key(result) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { backups.showPage(page.index - 1) }, enabled = page.index > 0) { Text("Previous titles") }
                        TextButton(onClick = { backups.showPage(page.index + 1) }, enabled = (page.index + 1) * TitlePage.ROWS < page.visible) { Text("Next titles") }
                    }
                }
            }
        }
    }
    items(page.rows, key = { it.position }) { TitleLine(it) }
}

/** Takes the focus once for each result, and not again when it is scrolled back into view. */
@Composable
internal fun ResultHeading(text: String, needsFocus: () -> Boolean, onFocused: () -> Unit) {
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
internal fun Heading(text: String) {
    Text(text, Modifier.repositoryContent().padding(top = 16.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
internal fun Line(text: String) {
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
        Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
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
            listOfNotNull(row.source ?: DEVICE_FILES, counted(row.chapters, "chapter"), "not in its library".takeUnless { row.isMember }).joinToString(" · "),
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
    BackupState.Merging -> "Nothing was imported."
    is BackupState.Shown -> listOf(
        counted(preview.included(PreviewGroup.Titles) + preview.nonmembers.included, "title"),
        "reading progress of ${counted(preview.included(PreviewGroup.Reading), "chapter")}",
        counted(preview.included(PreviewGroup.History), "last-read time"),
        preview.included(PreviewGroup.SavedSearches).let { if (it == 1) "1 saved search" else "$it saved searches" },
    ).joinToString().let { totals ->
        val summary = "Nothing was imported. Your choice covers $totals."
        if (preview.hasFreshContent) summary else "$summary A first import needs a title or category."
    }
}

private fun BackupPreview.included(group: PreviewGroup): Int = groups.firstOrNull { it.group == group }?.count?.included ?: 0

internal const val NOT_ENOUGH_SPACE = "There isn't enough free space on the disk that holds your library, or Renkan couldn't check it. Free some space and try again."

private fun PreviewProblem.explanation(): String = when (this) {
    PreviewProblem.UnsupportedFormat -> "Renkan can't check this kind of backup yet."
    PreviewProblem.Unreadable -> "The file is damaged, incomplete or no backup."
    PreviewProblem.TooLarge -> "The backup is too large for Renkan to check on this device."
    PreviewProblem.NotEnoughMemory -> "There isn't enough memory to check a backup now."
    PreviewProblem.NotEnoughSpace -> NOT_ENOUGH_SPACE
    PreviewProblem.Incomplete -> "The file's size changed while Renkan copied it, or only part of it arrived. Try again."
    PreviewProblem.Unavailable -> "Renkan couldn't open or copy the file. It may have moved, or access to it may have ended."
    PreviewProblem.LibraryChanged -> "The library changed after you reviewed this backup. Choose the file again to review it."
    PreviewProblem.ReadersOpen -> "Close the open chapters, then choose the file again."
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

internal fun PreviewGroup.label(): String = when (this) {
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
