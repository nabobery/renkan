package app.renkan.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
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
import app.renkan.library.storage.SourceInstanceId
import app.renkan.source.SourceStanding

internal val LibraryState.staleListing get() = !loaded || updatingPrivacy || (!categoriesCurrent && listingVersion > 0)

class EditionSelection internal constructor(
    private val id: EditionId,
    private val filter: LibraryFilter,
    private val revealed: Boolean,
    private val hidden: Boolean,
) {
    private var awaitingPrivacy by mutableStateOf(false)

    @Composable
    internal fun resolve(
        rows: LibraryState,
        visibility: RestoreVisibility?,
        current: LibraryFilter = visibility?.filter?.value ?: filter,
        showHidden: Boolean = visibility?.reveal?.value ?: revealed,
    ): LibraryEdition? {
        if (rows.updatingPrivacy) {
            SideEffect { awaitingPrivacy = true }
            return null
        }
        if (rows.staleListing) return null
        val edition = rows.editions.firstOrNull { it.id == id && it.removedAt == null } ?: return null
        if (awaitingPrivacy) {
            if (current != filter || showHidden != revealed || edition !in rows.editionsFor(current)) return null
            SideEffect { awaitingPrivacy = false }
        }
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
    LazyColumn(modifier, contentPadding = PaddingValues(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        item(key = "back") {
            TextButton(onClick = onBack) { Text("Back to editions") }
        }
        item(key = "edition") {
            CardPart(first = true, last = false) {
                key(agreement) {
                    EditionHeader(
                        edition, state.categories, state.writable, state.activity == null && state.writable, library,
                        onCategories, onRefresh, edition.sourceId?.let(sources::get), onLinkToSource, revealed,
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
                if (selectable?.selecting != null) SelectableChapter(chapter, selectable)
                else Chapter(
                    chapter,
                    edition.label(),
                    chapters?.selecting == null && state.canOpen(edition, chapter),
                    state.writable,
                    state.canStartAction,
                    library,
                    edition.linkFor(state.listingVersion, revealed, agreement),
                    onSelect = selectable?.let { { it.select(edition, chapter.id) } },
                )
            }
        }
    }
}
