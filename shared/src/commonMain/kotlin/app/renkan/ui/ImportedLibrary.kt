package app.renkan.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.renkan.backup.DEVICE_FILES
import app.renkan.backup.LOCAL_FILES
import app.renkan.library.Agreement
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.CategoryImpact
import app.renkan.library.storage.ChapterGroup
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportedOrigin
import app.renkan.library.storage.ListingPage
import app.renkan.library.storage.SourceInstanceId
import app.renkan.source.SourceStanding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

/** Where a title from a backup came from, and whether a file or a source it was [linked] to gives it pages. */
@Composable
internal fun ImportedHeader(origin: ImportedOrigin, linked: Boolean) {
    val source = if (origin.sourceKey == LOCAL_FILES) DEVICE_FILES else origin.label ?: "Source ${origin.sourceKey}"
    Text("From a backup · $source", style = MaterialTheme.typography.bodyMedium)
    Text(
        if (linked) "Linked · The other app's claims stay on its chapters." else "Not connected · This backup contains no pages.",
        style = MaterialTheme.typography.bodyMedium,
    )
}

/**
 * Whether a link can be offered for a title whose collection [follows] a source: the one it follows
 * must be able to answer, and a collection that follows none yet needs any source that can, since the
 * person picks it.
 */
internal fun ImportedOrigin.canLinkToSource(follows: SourceInstanceId?, standings: Map<SourceInstanceId, SourceStanding>): Boolean =
    when {
        sourceKey == LOCAL_FILES -> false
        follows == null -> SourceStanding.Ready in standings.values
        else -> standings[follows] == SourceStanding.Ready
    }

/**
 * How a chapter of a title from a backup is linked, as the window or listing that showed it saw it:
 * [hiddenCategory] is the one hidden category it revealed, or null when it showed visible titles.
 */
internal class ChapterLink(val hiddenCategory: CategoryId?, val listingVersion: Long, val agreement: Agreement)

@Composable
internal fun OutsideButton(state: LibraryState, library: LocalLibrary, open: () -> Unit) {
    val counts = state.outside
    if (!state.categoriesCurrent && !state.updatingPrivacy && !state.updatingRestore && state.writable && state.listingVersion > 0) {
        TextButton(onClick = library::retryListing) { Text("Library out of date · Try again") }
    } else if (counts.visible + counts.hidden > 0) {
        OutlinedButton(onClick = open) { Text("Outside the library (${counts.visible} visible, ${counts.hidden} hidden)") }
    }
}

/**
 * The titles outside the library, and the chapters of the one chosen. [onLinkToSource] offers a link to
 * a configured source for the title shown, as [editionId] and the revealed [CategoryId] were seen, or
 * is null where no source can be chosen. [standings] says which sources can answer, so the entry hides
 * while the one its collection follows can't.
 */
@Composable
internal fun OutsideDialog(
    state: LibraryState,
    library: LocalLibrary,
    onLinkToSource: ((EditionId, CategoryId?) -> Unit)? = null,
    standings: Map<SourceInstanceId, SourceStanding> = emptyMap(),
    close: () -> Unit,
) {
    var reveal by remember(library) { mutableStateOf(false) }
    var category by remember(library) { mutableStateOf<CategoryId?>(null) }
    var titlePage by remember(library) { mutableIntStateOf(0) }
    var selected by remember(library) { mutableStateOf<EditionId?>(null) }
    var chapterPage by remember(library) { mutableIntStateOf(0) }
    // Held above the details page, because adding a title leaves that page while the window stays open.
    val agreement = remember(library, reveal, category) { Agreement() }
    DisposableEffect(agreement) { onDispose { agreement.end() } }
    val chosen = selected
    val back = { if (chosen != null) selected = null else close() }
    AlertDialog(
        onDismissRequest = back,
        title = { Text("Outside the library") },
        text = {
            when {
                state.updatingPrivacy || state.updatingRestore -> Text("Loading…")
                !state.categoriesCurrent -> TextButton(onClick = library::retryListing) { Text("Library out of date · Try again") }
                category != null && state.categories.none { it.hidden && it.id == category } -> SideEffect {
                    selected = null
                    category = null
                    titlePage = 0
                }
                else -> key(library, state.listingVersion, category, titlePage, chosen, chapterPage) {
                    if (chosen == null) {
                        Page(
                            page = titlePage,
                            change = { titlePage = it },
                            load = { library.outsideTitles(category, titlePage) },
                            rows = { it },
                            id = { it.editionId.value },
                            header = {
                                if (state.outside.hidden > 0 || reveal) {
                                    Text("${state.outside.hidden} hidden")
                                    FilterChip(selected = reveal, onClick = {
                                        reveal = !reveal
                                        category = null
                                        titlePage = 0
                                    }, label = { Text("Show hidden categories") })
                                }
                            },
                            filters = {
                                if (reveal) state.categories.filter { it.hidden }.forEach { hidden ->
                                    item(key = "category:${hidden.id.value}") {
                                        FilterChip(selected = hidden.id == category, onClick = {
                                            category = hidden.id.takeUnless { it == category }
                                            titlePage = 0
                                        }, label = { Text(hidden.name) })
                                    }
                                }
                            },
                        ) { _, row ->
                            Text(row.seriesTitle, Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable {
                                selected = row.editionId
                                chapterPage = 0
                            }.padding(vertical = 12.dp))
                        }
                    } else {
                        val actions = dialogActions(library, state.listingVersion)
                        Page(
                            page = chapterPage,
                            change = { chapterPage = it },
                            load = { library.outsideDetails(chosen, category, chapterPage) },
                            onMissing = { selected = null },
                            rows = { it.chapters },
                            id = { it.id.value },
                            header = { details ->
                                Text(details.title.seriesTitle, style = MaterialTheme.typography.titleLarge)
                                ImportedHeader(details.title.origin, linked = details.title.linked || details.title.hasFile)
                                TextButton(
                                    onClick = {
                                        actions.addToLibrary(chosen, category, state.listingVersion, agreement)
                                        selected = null
                                    },
                                    enabled = state.writable && state.canStartAction,
                                ) { Text("Add to library") }
                                if (onLinkToSource != null && !details.title.linked && !details.title.hasFile &&
                                    details.title.origin.canLinkToSource(details.title.follows, standings)
                                ) {
                                    TextButton(
                                        onClick = { onLinkToSource(chosen, category) },
                                        enabled = state.writable && state.canStartAction,
                                    ) { Text("Link to its source") }
                                }
                            },
                        ) { details, chapter ->
                            Chapter(
                                chapter,
                                details.title.seriesTitle,
                                // A chapter the source lists opens without pages; one it dropped or never listed does not.
                                canOpen = when (chapter.group) {
                                    ChapterGroup.NoLongerListed, ChapterGroup.FromImportOnly -> false
                                    // The title is linked, since only a linked one has groups, so its source can be asked.
                                    ChapterGroup.Listed -> state.readsSources
                                    null -> chapter.revision != null
                                },
                                writable = state.writable,
                                canRelink = state.canStartAction,
                                library = actions,
                                link = ChapterLink(category, state.listingVersion, agreement),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = back) { Text(if (chosen == null) "Close" else "Back") } },
    )
}

/**
 * One page of [load]'s rows, which [rows] takes from what it returned, with [header] describing that
 * reply. A reply that no longer lists the title it was asked for leaves through [onMissing].
 */
@Composable
private fun <T, R> Page(
    page: Int,
    change: (Int) -> Unit,
    load: suspend () -> R?,
    rows: (R) -> ListingPage<T>,
    id: (T) -> String,
    header: @Composable (R) -> Unit,
    filters: LazyListScope.() -> Unit = {},
    onMissing: () -> Unit = {},
    row: @Composable (R, T) -> Unit,
) {
    var result by remember { mutableStateOf<R?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(retry) {
        failed = false
        val loaded = try {
            load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
            return@LaunchedEffect
        }
        ensureActive()
        when {
            loaded == null -> onMissing()
            page > 0 && rows(loaded).rows.isEmpty() -> change(0)
            else -> result = loaded
        }
    }
    val current = result
    when {
        failed -> TextButton(onClick = { retry++ }) { Text("Unavailable · Try again") }
        current == null -> Text("Loading…")
        else -> LazyColumn {
            item { Column { header(current) } }
            filters()
            val listed = rows(current)
            if (page > 0) item { TextButton(onClick = { change(page - 1) }) { Text("Previous page") } }
            if (listed.rows.isEmpty()) item { Text("Nothing here.") }
            items(listed.rows, key = id) { row(current, it) }
            if (listed.hasNext) item { TextButton(onClick = { change(page + 1) }) { Text("Next page") } }
        }
    }
}

@Composable
internal fun CategoryChangeDialog(id: CategoryId, delete: Boolean, library: LocalLibrary, done: () -> Unit) {
    var impact by remember(id, delete, library) { mutableStateOf<CategoryImpact?>(null) }
    var failed by remember(id, delete, library) { mutableStateOf(false) }
    LaunchedEffect(id, delete, library) {
        impact = try {
            library.categoryImpact(id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        failed = impact == null
    }
    val current = impact
    val action = if (delete) "Delete" else "Unhide"
    AlertDialog(
        onDismissRequest = done,
        title = { Text(current?.let { "$action “${it.category.name}”?" } ?: action, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                when {
                    failed -> Text("Couldn’t check the category. Close and try again.")
                    current == null -> Text("Checking…")
                    else -> {
                        if (delete) {
                            Text("Assignments removed · ${current.assignments}")
                            Text("Titles stay in or outside your library as before.")
                        }
                        if (current.category.hidden) {
                            Text("Titles that will become visible")
                            Text("Library · ${current.revealed}   Outside the library · ${current.outside}   Removed · ${current.removed}")
                            Text("Recent reading may reappear. Other hidden categories still protect their titles.")
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (current != null && (delete || current.category.hidden)) TextButton(onClick = {
                library.confirmCategoryChange(current, delete)
                done()
            }) { Text(action) }
        },
        dismissButton = { TextButton(onClick = done) { Text("Cancel") } },
    )
}
