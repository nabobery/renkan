package app.renkan.ui

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.renkan.library.Agreement
import app.renkan.library.LibraryEdition
import app.renkan.library.LibraryFilter
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.editionsFor
import app.renkan.library.isHidden
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingLayout
import app.renkan.library.storage.ReadingMode
import app.renkan.library.storage.SourceInstanceId
import app.renkan.source.SourceStanding
import kotlinx.coroutines.launch

internal val LibraryState.staleListing get() = !loaded || updatingPrivacy || (!categoriesCurrent && listingVersion > 0)

class EditionSelection internal constructor(
    internal val id: EditionId,
    private val filter: LibraryFilter,
    private val revealed: Boolean,
    internal val hidden: Boolean,
) {
    internal fun resolve(
        rows: LibraryState,
        visibility: RestoreVisibility,
        current: LibraryFilter = visibility.filter.value,
        showHidden: Boolean = visibility.reveal.value,
    ): LibraryEdition? {
        if (rows.staleListing) return null
        val edition = rows.editions.firstOrNull { it.id == id && it.removedAt == null } ?: return null
        if (!hidden) return edition.takeUnless { rows.isHidden(it) }
        if (filter !is LibraryFilter.Category || current != filter || revealed != showHidden) return null
        val category = rows.categories.firstOrNull { it.id == filter.id } ?: return null
        if (category.hidden != filter.chosenHidden || category.hidden && !showHidden) return null
        return edition.takeIf { rows.isHidden(it) && it in rows.editionsFor(filter) }
    }
}

internal fun LibraryEdition.chapterCount() = if (chapters.size == 1) "1 chapter" else "${chapters.size} chapters"

@Composable
internal fun EditionScreen(
    edition: LibraryEdition,
    state: LibraryState,
    library: LocalLibrary,
    agreement: Agreement,
    onCategories: () -> Unit,
    onRefresh: ((EditionId) -> Unit)?,
    sources: Map<SourceInstanceId, SourceStanding>,
    onLinkToSource: ((EditionId, CategoryId?) -> Unit)?,
    revealed: CategoryId?,
    chapters: ChapterDownloads?,
    onBack: () -> Unit,
    modifier: Modifier,
) {
    val actions = chapters?.takeIf { edition.sourceId != null && edition.fromSource }
    if (actions != null) {
        val version = state.listingVersion
        val id = edition.id
        val source = edition.sourceId
        DisposableEffect(actions, library, agreement, version, id, source) {
            actions.currentEdition = {
                val rows = library.state.value
                if (!agreement.active || rows.staleListing || !rows.writable || rows.listingVersion != version) null
                else rows.editions.firstOrNull { it.id == id && it.sourceId == source && it.removedAt == null }
            }
            onDispose { actions.currentEdition = { null } }
        }
    }
    var choosingLayout by rememberSaveable(edition.id.value) { mutableStateOf(false) }
    // The layout asked for and not shown yet outlives the dialog, so a choice made after reopening it builds on it.
    val layoutWrites = rememberCoroutineScope()
    var requestedLayout by remember(edition.id) { mutableStateOf<Requested?>(null) }
    if (choosingLayout) {
        val requested = requestedLayout
        EditionLayoutDialog(
            layout = if (requested != null) requested.layout else edition.readingLayout,
            choosing = state.writable && requested == null,
            onDone = { choosingLayout = false },
        ) { layout ->
            val current = library.state.value
            val shown = agreement.active && !current.staleListing && current.writable &&
                current.editions.any { it.id == edition.id && it.removedAt == null }
            if (requestedLayout == null && shown) {
                requestedLayout = Requested(layout)
                layoutWrites.launch {
                    try {
                        library.setReadingLayout(edition.id, layout)
                    } finally {
                        requestedLayout = null
                    }
                }
            }
        }
    }
    LazyColumn(modifier, contentPadding = PaddingValues(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        item(key = "back") {
            TextButton(
                modifier = LibraryActionSize,
                onClick = { if (actions?.selecting != null) actions.select(null) else onBack() },
            ) { Text("Back to editions") }
        }
        item(key = "edition") {
            CardPart(first = true, last = false) {
                key(agreement) {
                    EditionHeader(
                        edition, state.categories, state.writable, state.activity == null && state.writable, library,
                        onCategories, { choosingLayout = true }, onRefresh, edition.sourceId?.let(sources::get), onLinkToSource, revealed,
                        sources, actions, agreement, state.listingVersion,
                    )
                }
            }
        }
        item(key = "count") {
            CardPart(first = false, last = edition.chapters.isEmpty()) {
                Text(edition.chapterCount(), Modifier.padding(16.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            }
        }
        itemsIndexed(edition.chapters, key = { _, chapter -> "chapter:${chapter.id.value}" }, contentType = { _, _ -> "chapter" }) { index, chapter ->
            CardPart(first = false, last = index == edition.chapters.lastIndex) {
                if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
                val selectable = actions?.takeIf { chapter.listedBySource }
                Chapter(
                    chapter,
                    edition.label(),
                    chapters?.selecting == null && state.canOpen(edition, chapter),
                    state.writable,
                    state.canStartAction,
                    library,
                    edition.linkFor(state.listingVersion, revealed, agreement),
                    selection = selectable?.takeIf { it.selecting != null },
                    onSelect = selectable?.let { { it.select(edition, chapter.id) } },
                )
            }
        }
    }
}

/**
 * The layout every chapter of the title opens in on this device, or the one asked for and not shown yet, which
 * [onChoose] sets, or resets with null, while [choosing]. Choosing a layout in the reader changes only the chapter
 * being read; this one comes before it whenever a chapter opens (ADR 0044).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditionLayoutDialog(layout: ReadingLayout?, choosing: Boolean, onDone: () -> Unit, onChoose: (ReadingLayout?) -> Unit) {
    fun choose(next: ReadingLayout?) {
        if (choosing) onChoose(next)
    }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Layout for this title", Modifier.semantics { heading() }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    layout?.let { "Every chapter of this title opens in ${it.described()}, on this device." }
                        ?: "No layout is chosen. The next or previous chapter keeps the layout you're reading in. Other chapters open as they were last read, or as a continuous column.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text("Layout", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val pagedDirection = layout?.direction?.takeIf { layout.mode != ReadingMode.Continuous } ?: ReadingDirection.RightToLeft
                    for ((mode, label) in ReadingModeChoices) {
                        LayoutChoice(label, selected = layout?.mode == mode, enabled = choosing) {
                            choose(ReadingLayout(mode, if (mode == ReadingMode.Continuous) ReadingDirection.TopToBottom else pagedDirection))
                        }
                    }
                }
                Text("Reading direction", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val paged = layout?.takeIf { it.mode != ReadingMode.Continuous }
                    for ((direction, label) in ReadingDirectionChoices) {
                        LayoutChoice(label, selected = layout?.direction == direction, enabled = choosing && paged != null) {
                            if (paged != null) choose(ReadingLayout(paged.mode, direction))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(modifier = LibraryActionSize, onClick = onDone) { Text("Done") } },
        dismissButton = {
            TextButton(modifier = LibraryActionSize, enabled = choosing && layout != null, onClick = { choose(null) }) { Text("Reset layout") }
        },
    )
}

/** A layout asked for and not shown yet, where null asks for none. */
private class Requested(val layout: ReadingLayout?)

private fun ReadingLayout.described(): String = when (mode) {
    ReadingMode.Continuous -> "one continuous column"
    ReadingMode.SinglePage -> "single pages, ${ReadingDirectionChoices.first { it.first == direction }.second.lowercase()}"
    ReadingMode.TwoPages -> "two pages, ${ReadingDirectionChoices.first { it.first == direction }.second.lowercase()}"
}
