package app.renkan.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.renkan.backup.BackupExports
import app.renkan.backup.EXPORT_CATEGORIES_NOTE
import app.renkan.backup.EXPORT_NOTES_WARNING
import app.renkan.backup.EXPORT_PATHS_WARNING
import app.renkan.backup.EXPORT_SEARCHES_WARNING
import app.renkan.backup.ExportProblem
import app.renkan.backup.ExportRequest
import app.renkan.backup.ExportReview
import app.renkan.backup.ExportSource
import app.renkan.backup.ExportStep
import app.renkan.backup.ExportTarget

internal const val EXPORT_STATUS_TAG = "export-status"

/**
 * Chooses what a file for another app holds, shows what was read for those choices, and saves exactly that. Every
 * agreement starts off and is given again for each export.
 */
@Composable
internal fun BackupExportScreen(exports: BackupExports, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val state = exports.state.collectAsState().value
    LaunchedEffect(exports) { exports.findSources() }
    Scaffold(
        modifier = modifier,
        topBar = { RepositoryTopBar("Export a backup", "Back to backups", onBack, notice = null, onDismissNotice = {}) },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        Column(
            Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding).verticalScroll(rememberScrollState()).padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Explanation(
                "Saves a file that ${ExportTarget.apps} can restore. It holds titles, chapters, reading " +
                    "and categories, but no chapter files, covers, trackers or settings. The file isn't encrypted.",
            )
            if (!state.loaded) Line("Looking for collections…") else Choices(state.sources, state.step, exports)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Choices(sources: List<ExportSource>, step: ExportStep, exports: BackupExports) {
    var source by remember(sources) { mutableStateOf(sources.firstOrNull() ?: ExportSource.Library) }
    var target by remember { mutableStateOf<ExportTarget>(ExportTarget.Mihon) }
    var categories by remember { mutableStateOf(true) }
    var paths by remember { mutableStateOf(false) }
    var notes by remember { mutableStateOf(false) }
    var searches by remember { mutableStateOf(false) }
    var acknowledged by remember(target) { mutableStateOf(false) }
    val busy = step == ExportStep.Reading || step is ExportStep.Saving
    // Agreements are given for one export, so a saved file asks for them again.
    LaunchedEffect(step is ExportStep.Saved) {
        if (step is ExportStep.Saved) {
            paths = false
            notes = false
            searches = false
            acknowledged = false
        }
    }

    Heading("Export from")
    Column(Modifier.repositoryContent().selectableGroup()) {
        sources.forEach { option -> Option(option.label(), option == source, enabled = !busy) { source = option } }
    }
    Heading("For")
    Column(Modifier.repositoryContent().selectableGroup()) {
        ExportTarget.all.forEach { option -> Option(option.app, option == target, enabled = !busy) { target = option } }
    }
    Line("A file for ${target.app} holds up to ${grouped(exports.chapterLimit(target))} chapters. A larger library is refused before anything is written.")
    Heading("What the file holds")
    Choice("Include categories", categories, enabled = !busy) { categories = it }
    if (categories) Explanation(EXPORT_CATEGORIES_NOTE)
    Warning(EXPORT_PATHS_WARNING)
    Choice("Include title and chapter paths", paths, enabled = !busy) { paths = it }
    if (target.savesNotes) {
        Warning(EXPORT_NOTES_WARNING)
        Choice("Include notes", notes, enabled = !busy) { notes = it }
    }
    if (target.savesSearches) {
        Warning(EXPORT_SEARCHES_WARNING)
        Choice("Include saved searches", searches, enabled = !busy) { searches = it }
    }
    target.warning?.let { warning ->
        Warning(warning)
        Choice("I understand", acknowledged, enabled = !busy) { acknowledged = it }
    }

    val request = ExportRequest(
        source, target, categories, paths,
        notes = notes && target.savesNotes,
        searches = searches && target.savesSearches,
        acknowledged = acknowledged && target.warning != null,
    )
    val ready = paths && (target.warning == null || acknowledged)
    // A saved file is described as it was saved, after its agreements were cleared for the next export.
    val current = when (step) {
        is ExportStep.Reviewed -> step.review.takeIf { it.request == request }
        is ExportStep.Saving -> step.review.takeIf { it.request == request }
        is ExportStep.Saved -> step.review
        else -> null
    }
    if (!paths && step !is ExportStep.Saved) Line("A file can't hold any title without its paths.")
    Status(step, current)
    current?.let { Summary(it) }
    FlowRow(Modifier.repositoryContent(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (step is ExportStep.Reviewed && current != null) {
            Button(onClick = exports::save) { Text("Save the file…") }
        } else if (!busy) {
            Button(onClick = { if (ready) exports.review(request) }, enabled = ready) { Text("Review the export") }
        }
        if (busy) OutlinedButton(onClick = exports::cancel) { Text("Cancel") }
        if (!busy && step != ExportStep.Idle) TextButton(onClick = exports::dismiss) { Text("Dismiss") }
    }
}

@Composable
private fun Status(step: ExportStep, current: ExportReview?) {
    val text = when (step) {
        ExportStep.Idle -> null
        ExportStep.Reading -> "Reading the library…"
        is ExportStep.Reviewed -> if (current == null) "The choices changed after the review. Review the export again." else "Check what the file holds, then save it."
        is ExportStep.Saving -> "Saving and checking the file…"
        is ExportStep.Saved -> "The file was saved and checked."
        is ExportStep.Refused -> step.problem.text()
    } ?: return
    Text(
        text,
        Modifier.repositoryContent().testTag(EXPORT_STATUS_TAG).semantics { liveRegion = LiveRegionMode.Polite },
        color = if (step is ExportStep.Refused) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun Summary(review: ExportReview) {
    Line("${count(review.titles, "title")} with ${count(review.chapters, "chapter")}.")
    if (review.titlesLeftOut > 0) {
        Line("${count(review.titlesLeftOut, "title")} left out: removed, hidden, or not safe to write for ${review.request.target.app}.")
    }
    if (review.request.searches) {
        Line("${count(review.searches, "saved search", "saved searches")}.")
        if (review.searchesLeftOut > 0) Line("${count(review.searchesLeftOut, "saved search", "saved searches")} left out.")
    }
    if (review.datesAtRisk > 0) Line("Restoring the file can change the add dates of ${count(review.datesAtRisk, "title")}.")
}

@Composable
private fun Warning(text: String) {
    Text(text, Modifier.repositoryContent(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun Option(label: String, chosen: Boolean, enabled: Boolean, onChoose: () -> Unit) {
    Row(
        Modifier.selectable(chosen, enabled, role = Role.RadioButton, onClick = onChoose).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(chosen, onClick = null, enabled = enabled)
        Text(label, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

private fun ExportSource.label() = when (this) {
    ExportSource.Library -> "Titles added from sources"
    is ExportSource.Collection -> "Collection $number, first imported ${firstImported.text}"
}

private fun count(value: Int, one: String, many: String = "${one}s") = "${grouped(value)} ${if (value == 1) one else many}"

internal fun ExportProblem.text() = when (this) {
    ExportProblem.NeedsPathAgreement -> "Agree to include title and chapter paths first."
    ExportProblem.NeedsAcknowledgement -> "Confirm that you've read the warning first."
    ExportProblem.NothingToExport -> "No title can be written with these choices."
    ExportProblem.TooLarge -> "The library is larger than an export can hold on this device. Nothing was written."
    ExportProblem.CapacityUnavailable -> "Other work is using the memory an export needs. Try again when it ends."
    ExportProblem.Changed -> "The library changed after the review, or other work started. Nothing was written. Review the export again."
    ExportProblem.LostAccess -> "Renkan can't save a file there. Any earlier file of that name was left alone."
    ExportProblem.NotABackup -> "Renkan replaces only an earlier backup of this kind. The file you chose was left alone. Choose another name."
    ExportProblem.Invalid -> "The file didn't read back as written, so it wasn't saved."
    ExportProblem.Failed -> "The file could not be saved. Any earlier file of that name was left alone."
}
