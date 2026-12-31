package app.renkan.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.renkan.backup.BackupNotice
import app.renkan.library.Agreement
import app.renkan.library.ChapterAvailability
import app.renkan.library.ChapterDownload
import app.renkan.library.LibraryActivity
import app.renkan.library.LibraryCategory
import app.renkan.library.LibraryChapter
import app.renkan.library.LibraryEdition
import app.renkan.library.LibraryFilter
import app.renkan.library.LibraryHistoryEntry
import app.renkan.library.LibraryQuestion
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.editionsFor
import app.renkan.library.downloads.Downloads
import app.renkan.library.historyFor
import app.renkan.library.isHidden
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.CategoryImpact
import app.renkan.library.storage.ChapterGroup
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.SourceInstanceId
import app.renkan.source.SourceStanding
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

private val ExpandedWidth = 600.dp
private val TwoPaneWidth = 840.dp
private val ContentWidth = 720.dp
private val HistoryWidth = 340.dp

/** Below this height, a notice takes a single line. */
private val ShortHeight = 480.dp

/** A dialog of the library screen, one at a time. */
internal sealed interface LibraryDialog {
    data object ManageCategories : LibraryDialog

    data class EditionCategories(val editionId: EditionId) : LibraryDialog

    data object Outside : LibraryDialog

    data class ChangeCategory(val categoryId: CategoryId, val delete: Boolean) : LibraryDialog

    data object Removed : LibraryDialog
}

/**
 * Library and History share the same listing and visibility choices. [historyOnly] shows the
 * recent chapters alone. A wide Library also shows them beside the editions.
 *
 * An edition in a hidden category is left out of All, Favorites and recent chapters. Imported
 * titles require choosing a hidden category to see them there. Show hidden categories adds the
 * chips of hidden categories and includes their editions among recent chapters.
 *
 * [onCheckBackup] opens a backup from the empty library. [backupNotice] says when the last
 * backup is getting old or failed and opens [onScheduledBackups]. [onRefresh] asks an edition's
 * source for new chapters.
 * An edition says so when its source is one of [sources] and can't be asked now.
 * [onLinkToSource] offers a title from a backup a link to its source, from the title's menu and from
 * Outside the library, on a platform that can ask a source. With [showQuestion] false, the
 * library's question is left to another window.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    library: LocalLibrary?,
    modifier: Modifier = Modifier,
    historyOnly: Boolean = false,
    onRefresh: ((EditionId) -> Unit)? = null,
    sources: Map<SourceInstanceId, SourceStanding> = emptyMap(),
    onCheckBackup: (() -> Unit)? = null,
    onLinkToSource: ((EditionId, CategoryId?) -> Unit)? = null,
    onScheduledBackups: (() -> Unit)? = null,
    backupNotice: BackupNotice? = null,
    downloads: Downloads? = null,
    onDownloads: () -> Unit = {},
    backHandler: @Composable (enabled: Boolean, onBack: () -> Unit) -> Unit = { _, _ -> },
    grid: MutableState<Boolean> = rememberSaveable { mutableStateOf(false) },
    selection: EditionSelection? = null,
    onSelection: ((EditionSelection?) -> Unit)? = null,
    showQuestion: Boolean = true,
) {
    val display = LocalRestoreDisplay.current
    val visibility = display?.visibility ?: remember(library) { RestoreVisibility() }
    val listed = display?.publication?.rows ?: key(library) { library?.state?.collectAsState()?.value ?: LibraryState(loaded = true) }
    val stale = !listed.categoriesCurrent && listed.listingVersion > 0
    val failedListing = stale && !listed.updatingPrivacy
    val state = if (!failedListing) listed else listed.copy(
        categories = emptyList(),
        editions = listed.editions.filter { it.categories.isEmpty() && it.importedFrom == null },
        removed = emptyList(),
        history = emptyList(),
    )
    var dialog by remember(library) { mutableStateOf<LibraryDialog?>(null) }
    var filter by visibility.filter
    var showHidden by visibility.reveal
    val shownFilter = state.shownFilter(filter, showHidden)
    if (state.categoriesCurrent && shownFilter != filter) SideEffect { filter = shownFilter }
    var local by remember(library, visibility, historyOnly) { mutableStateOf<EditionSelection?>(null) }
    val select = onSelection ?: { next: EditionSelection? -> local = next }
    val selected = if (onSelection == null) local else selection
    val detail = selected?.takeUnless { historyOnly }?.resolve(state, visibility, shownFilter, showHidden)
    val suspended = selected != null && state.updatingPrivacy && !historyOnly
    if (selected != null && detail == null && !suspended) SideEffect { select(null) }
    val chapters = remember(detail != null, selected, downloads, state.listingVersion, shownFilter, showHidden, state.writable, stale) {
        downloads?.takeIf { detail != null && it.canRequest && state.writable && !stale }?.let(::ChapterDownloads)
    }
    val leaveDetail: () -> Unit = {
        if (chapters?.selecting != null) chapters.select(null) else select(null)
    }
    if (detail != null) backHandler(true, leaveDetail)
    if (chapters != null) DownloadConfirmation(chapters)
    val layout = EditionLayout(grid, rememberLazyGridState(), detail?.id)
    val showBackupNotice = backupNotice != null && onScheduledBackups != null
    Scaffold(
        modifier = modifier.onPreviewKeyEvent {
            if (detail != null && it.key == Key.Escape && it.type == KeyEventType.KeyDown) {
                leaveDetail()
                true
            } else false
        },
        topBar = {
            Column {
                if (historyOnly) {
                    TopAppBar(title = { Text("Recently read", maxLines = 1, overflow = TextOverflow.Ellipsis) })
                } else BoxWithConstraints {
                    val compact = maxWidth < ExpandedWidth
                    val actions = buildList<Pair<String, LibraryDialog>> {
                        if (library != null && state.loaded && state.writable && !failedListing) {
                            if (state.editions.isNotEmpty() || state.categories.isNotEmpty()) {
                                add("Categories" to LibraryDialog.ManageCategories)
                            }
                            if (state.removed.isNotEmpty()) add("Removed (${state.removed.size})" to LibraryDialog.Removed)
                        }
                    }
                    TopAppBar(
                        title = { Text("Library") },
                        navigationIcon = {
                            if (downloads != null) IconButton(onClick = onDownloads) {
                                Icon(DownloadArrow, contentDescription = "Download queue")
                            }
                        },
                        actions = {
                            if (!compact) for ((label, target) in actions) {
                                TextButton(onClick = { dialog = target }) { Text(label) }
                            }
                            if (compact && actions.isNotEmpty()) {
                                Menu("Library menu", Unit) { _, close ->
                                    for ((label, target) in actions) {
                                        DropdownMenuItem(
                                            text = { Text(label) },
                                            onClick = {
                                                close()
                                                dialog = target
                                            },
                                        )
                                    }
                                }
                            }
                        },
                    )
                }
                if (chapters?.selecting != null) SelectionBar(chapters)
                downloads?.message?.collectAsState()?.value?.let { DownloadMessage(it, downloads::dismissMessage) }
                val showStatus = library != null && state.loaded && (state.activity != null || state.notice != null)
                val announceStatus = showStatus && state.notice != null
                val notices = if (announceStatus) {
                    Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
                } else Modifier
                Column(notices) {
                    if (showBackupNotice) BackupNoticeBar(backupNotice, onScheduledBackups, announce = !announceStatus)
                    if (showStatus) BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                        Status(
                            state,
                            library,
                            noticeLines(maxHeight),
                            Modifier
                                .widthIn(max = ContentWidth)
                                .fillMaxWidth()
                                .heightIn(max = state.statusHeight(maxHeight))
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        val contentModifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)
            .consumeWindowInsets(innerPadding)
        when {
            !state.loaded -> Box(contentModifier)
            library == null -> EmptyLibrary(contentModifier) { onCheckBackup?.let { CheckBackupButton(it) } }
            !historyOnly && !suspended && state.editions.isEmpty() && state.history.isEmpty() -> EmptyLibrary(contentModifier) {
                AddButtons(library, enabled = state.canStartAction, centered = true, onCheckBackup, rescan = state.hasLocalFiles)
                OutsideButton(state, library) { dialog = LibraryDialog.Outside }
                if (display?.publication?.restoreLifetime != null && state.categories.any { it.hidden }) {
                    HiddenChip(showHidden) { showHidden = it }
                }
            }
            else -> CompositionLocalProvider(LocalEditionLayout provides layout) {
                LibraryContent(
                    state = state,
                    library = library,
                    detail = detail,
                    selection = selected,
                    select = select,
                    filter = shownFilter,
                    onFilter = {
                        if (it != shownFilter) select(null)
                        filter = it
                    },
                    showHidden = showHidden,
                    onShowHidden = { reveal ->
                        if (reveal != showHidden) select(null)
                        showHidden = reveal
                        if (!reveal && (filter as? LibraryFilter.Category)?.chosenHidden == true) filter = LibraryFilter.All
                    },
                    onDialog = { dialog = it },
                    onRefresh = onRefresh,
                    sources = sources,
                    onCheckBackup = onCheckBackup,
                    historyOnly = historyOnly,
                    onLinkToSource = onLinkToSource,
                    chapters = chapters,
                    modifier = contentModifier,
                )
            }
        }
    }
    if (library != null) dialog?.let { open ->
        if (open is LibraryDialog.EditionCategories && suspended) return@let
        val withdrawn = open is LibraryDialog.EditionCategories && open.editionId != detail?.id
        if (withdrawn || failedListing && open != LibraryDialog.Outside) {
            SideEffect { dialog = null }
        } else {
            val actions = key(open) { dialogActions(library, listed.listingVersion) }
            LibraryDialogs(open, state, if (open == LibraryDialog.Outside) library else actions, detail, onLinkToSource, sources, onAdmitted = { dialog = it }) { next ->
                if (open == LibraryDialog.Outside || actions.current()) dialog = next
            }
        }
    }
    if (showQuestion) state.question?.let { QuestionDialog(it) }
}

/** An open category becoming hidden needs a new choice, even when hidden chips are already shown. */
internal fun LibraryState.shownFilter(filter: LibraryFilter, showHidden: Boolean): LibraryFilter {
    if (filter !is LibraryFilter.Category) return filter
    val category = categories.firstOrNull { it.id == filter.id } ?: return LibraryFilter.All
    return when {
        !category.hidden -> LibraryFilter.Category(category.id)
        filter.chosenHidden && showHidden -> filter
        else -> LibraryFilter.All
    }
}

/** Asks the decision the running action waits for. */
@Composable
internal fun QuestionDialog(question: LibraryQuestion) {
    AlertDialog(
        onDismissRequest = { question.answer(false) },
        modifier = Modifier.onPreviewKeyEvent {
            if (it.key != Key.Escape || it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            question.answer(false)
            true
        },
        title = { Text(question.title) },
        text = { Text(question.message) },
        confirmButton = { TextButton(onClick = { question.answer(true) }) { Text(question.confirmLabel) } },
        dismissButton = { TextButton(onClick = { question.answer(false) }) { Text(question.dismissLabel) } },
    )
}

@Composable
private fun EmptyLibrary(modifier: Modifier = Modifier, actions: @Composable () -> Unit) {
    BoxWithConstraints(modifier) {
        val expanded = maxWidth >= ExpandedWidth
        val showLogo = maxHeight / LocalDensity.current.fontScale >= 320.dp
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            if (showLogo) {
                Image(
                    painter = rememberVectorPainter(RenkanLogo),
                    contentDescription = null,
                    modifier = Modifier.size(if (expanded) 128.dp else 96.dp),
                )
                Spacer(Modifier.height(if (expanded) 32.dp else 24.dp))
            }
            Text(
                text = "Your library is empty",
                style = if (expanded) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = "Manga you add will appear here. Your library stays on this device and works offline.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .widthIn(max = 420.dp)
                    .fillMaxWidth(),
            )
            Spacer(Modifier.height(24.dp))
            actions()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddButtons(library: LocalLibrary, enabled: Boolean, centered: Boolean, onCheckBackup: (() -> Unit)?, rescan: Boolean = false) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp, if (centered) Alignment.CenterHorizontally else Alignment.Start),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(onClick = library::addFile, enabled = enabled) { Text("Add CBZ file") }
        OutlinedButton(onClick = library::addFolder, enabled = enabled) { Text("Add folder") }
        if (rescan) OutlinedButton(onClick = library::rescan, enabled = enabled) { Text("Rescan") }
        onCheckBackup?.let { CheckBackupButton(it) }
    }
}

/** Works beside any action, since it only reads. */
@Composable
private fun CheckBackupButton(onClick: () -> Unit) {
    OutlinedButton(onClick = onClick) { Text("Check a backup") }
}

/** How many lines of a notice to show in a window [height] tall, so the library keeps most of it. */
private fun noticeLines(height: Dp): Int = if (height < ShortHeight) 1 else 3

private fun LibraryState.statusHeight(height: Dp): Dp =
    if (activity != null && notice != null && height < ShortHeight) height / 2 else height / 3

/**
 * The running action with a way to stop it, and how the last action or change ended, with Undo
 * after a removal, which waits for the action. A notice longer than [noticeLines] lines ends with
 * an ellipsis and offers Show all, which shows it in full. Assistive technology reads it in full.
 * Callers bound its height and let it scroll, so the library keeps most of a short window.
 */
@Composable
private fun Status(state: LibraryState, library: LocalLibrary, noticeLines: Int, modifier: Modifier = Modifier) {
    val activity = state.activity
    val notice = state.notice
    Column(modifier) {
        if (activity != null) {
            Row(Modifier.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.size(12.dp))
                Text(activity.label(), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f, fill = false))
                Spacer(Modifier.size(4.dp))
                TextButton(onClick = library::cancel) { Text("Cancel") }
            }
        }
        if (notice != null) {
            var cut by remember(notice) { mutableStateOf(false) }
            var showingAll by remember(notice) { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = notice,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = noticeLines,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { cut = it.hasVisualOverflow },
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (cut) {
                    Spacer(Modifier.size(4.dp))
                    TextButton(onClick = { showingAll = true }) { Text("Show all") }
                }
                state.undoableRemoval?.let { removed ->
                    Spacer(Modifier.size(4.dp))
                    TextButton(onClick = { library.restoreEdition(removed) }, enabled = activity == null && state.writable) { Text("Undo") }
                }
            }
            if (showingAll) {
                AlertDialog(
                    onDismissRequest = { showingAll = false },
                    text = { Text(notice, Modifier.verticalScroll(rememberScrollState())) },
                    confirmButton = { TextButton(onClick = { showingAll = false }) { Text("Close") } },
                )
            }
        }
    }
}

@Composable
private fun LibraryContent(
    state: LibraryState,
    library: LocalLibrary,
    detail: LibraryEdition?,
    selection: EditionSelection?,
    select: (EditionSelection?) -> Unit,
    filter: LibraryFilter,
    onFilter: (LibraryFilter) -> Unit,
    showHidden: Boolean,
    onShowHidden: (Boolean) -> Unit,
    onDialog: (LibraryDialog) -> Unit,
    onRefresh: ((EditionId) -> Unit)?,
    sources: Map<SourceInstanceId, SourceStanding>,
    onCheckBackup: (() -> Unit)?,
    historyOnly: Boolean,
    onLinkToSource: ((EditionId, CategoryId?) -> Unit)?,
    chapters: ChapterDownloads?,
    modifier: Modifier = Modifier,
) {
    val history = state.historyFor(includeHidden = showHidden)
    if (historyOnly) {
        History(history, heading = false, onOpen = library::openChapter, readsSources = state.readsSources, modifier = modifier)
    } else Panes(
        state, library, history, detail, selection, select, filter, onFilter, showHidden, onShowHidden, onDialog, onRefresh, sources, onCheckBackup,
        onLinkToSource, chapters, modifier,
    )
}

@Composable
private fun Panes(
    state: LibraryState,
    library: LocalLibrary,
    history: List<LibraryHistoryEntry>,
    detail: LibraryEdition?,
    selection: EditionSelection?,
    select: (EditionSelection?) -> Unit,
    filter: LibraryFilter,
    onFilter: (LibraryFilter) -> Unit,
    showHidden: Boolean,
    onShowHidden: (Boolean) -> Unit,
    onDialog: (LibraryDialog) -> Unit,
    onRefresh: ((EditionId) -> Unit)?,
    sources: Map<SourceInstanceId, SourceStanding>,
    onCheckBackup: (() -> Unit)?,
    onLinkToSource: ((EditionId, CategoryId?) -> Unit)?,
    chapters: ChapterDownloads?,
    modifier: Modifier = Modifier,
) {
    if (state.updatingPrivacy && selection != null) return
    val visit = remember(library, selection, state.listingVersion, filter, showHidden) { Agreement() }
    DisposableEffect(visit) { onDispose { visit.end() } }
    val agreement = if (detail != null) remember(library, selection, state.listingVersion, filter, showHidden, visit) { Agreement() } else null
    if (agreement != null) DisposableEffect(agreement) { onDispose { agreement.end() } }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val wide = maxWidth >= TwoPaneWidth
        Row(Modifier.fillMaxSize()) {
            if (wide || detail == null) {
                Editions(
                    state, library, filter, onFilter, showHidden, onShowHidden, onDialog, onCheckBackup,
                    visit, select, Modifier.weight(1f).fillMaxHeight(),
                )
            }
            if (wide) VerticalDivider()
            if (detail != null && agreement != null) key(selection) {
                EditionScreen(
                    detail, state, library, agreement,
                    { onDialog(LibraryDialog.EditionCategories(detail.id)) }, onRefresh, sources, onLinkToSource,
                    (filter as? LibraryFilter.Category)?.takeIf { it.chosenHidden }?.id, chapters,
                    onBack = { select(null) }, modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            } else if (wide) {
                History(history, heading = true, onOpen = library::openChapter, readsSources = state.readsSources, modifier = Modifier.width(HistoryWidth).fillMaxHeight())
            }
        }
    }
}

private data class EditionLayout(val grid: MutableState<Boolean>, val scroll: LazyGridState, val selected: EditionId?)

private val LocalEditionLayout = compositionLocalOf<EditionLayout> { error("Missing edition layout") }

@Composable
private fun Editions(
    state: LibraryState,
    library: LocalLibrary,
    filter: LibraryFilter,
    onFilter: (LibraryFilter) -> Unit,
    showHidden: Boolean,
    onShowHidden: (Boolean) -> Unit,
    onDialog: (LibraryDialog) -> Unit,
    onCheckBackup: (() -> Unit)?,
    visit: Agreement,
    select: (EditionSelection?) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state.updatingPrivacy) {
        Box(modifier)
        return
    }
    if (state.editions.isEmpty()) {
        EmptyLibrary(modifier) {
            AddButtons(library, enabled = state.canStartAction, centered = true, onCheckBackup, rescan = state.hasLocalFiles)
            OutsideButton(state, library) { onDialog(LibraryDialog.Outside) }
            if (state.categories.any { it.hidden }) HiddenChip(showHidden, onShowHidden)
        }
        return
    }
    val shown = state.editionsFor(filter).filter { it.removedAt == null }
    val layout = LocalEditionLayout.current
    val focus = remember { FocusRequester() }
    val firstRow = remember { FocusRequester() }
    var layoutButtonFocused by remember { mutableStateOf(false) }
    BoxWithConstraints(modifier, contentAlignment = Alignment.TopCenter) {
        val tileWidth = 156.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        val gap = 12.dp
        val inset = 16.dp
        val canGrid = maxWidth >= inset * 2 + tileWidth * 2 + gap
        val grid = canGrid && layout.grid.value
        val restoreFocus = remember(canGrid) { !canGrid && layoutButtonFocused }
        if (restoreFocus) LaunchedEffect(focus, firstRow, layout.scroll) {
            val firstKey = shown.firstOrNull()?.let { "edition:${it.id.value}" }
            val firstVisible = layout.scroll.layoutInfo.visibleItemsInfo.any { it.key == firstKey }
            if (!(firstVisible && firstRow.requestFocus())) focus.requestFocus()
        }
        LazyVerticalGrid(
            columns = if (grid) GridCells.Adaptive(tileWidth) else GridCells.Fixed(1),
            state = layout.scroll,
            contentPadding = PaddingValues(inset),
            horizontalArrangement = Arrangement.spacedBy(gap),
            modifier = Modifier.widthIn(max = if (grid) maxWidth else ContentWidth + inset * 2).fillMaxSize().focusRequester(focus),
        ) {
            item(key = "add", span = { GridItemSpan(maxLineSpan) }) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        AddButtons(library, enabled = state.canStartAction, centered = false, onCheckBackup = null, rescan = state.hasLocalFiles)
                    }
                    if (canGrid) LibraryLayoutButton(
                        grid, focus, Modifier.onFocusChanged { layoutButtonFocused = it.isFocused },
                    ) { layout.grid.value = !grid }
                }
            }
            item(key = "outside", span = { GridItemSpan(maxLineSpan) }) {
                Box(contentAlignment = Alignment.Center) { OutsideButton(state, library) { onDialog(LibraryDialog.Outside) } }
            }
            item(key = "filters", span = { GridItemSpan(maxLineSpan) }) {
                Filters(state, filter, onFilter, showHidden, onShowHidden, Modifier.padding(top = 16.dp).fillMaxWidth())
            }
            if (shown.isEmpty()) {
                item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        text = state.emptyMessage(filter),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 16.dp).fillMaxWidth(),
                    )
                }
            }
            items(shown, key = { "edition:${it.id.value}" }, contentType = { "edition" }) { edition ->
                LibraryItem(
                    edition, grid, layout.selected == edition.id, enabled = !state.staleListing,
                    modifier = if (edition.id == shown.first().id) Modifier.focusRequester(firstRow) else Modifier,
                ) {
                    val current = library.state.value
                    if (visit.active && current.listingVersion == state.listingVersion &&
                        !current.staleListing && current.shownFilter(filter, showHidden) == filter &&
                        current.isHidden(edition) == state.isHidden(edition) && edition in current.editionsFor(filter)
                    ) select(EditionSelection(edition.id, filter, showHidden, state.isHidden(edition)))
                }
            }
        }
    }
}

private fun LibraryState.emptyMessage(filter: LibraryFilter): String = when (filter) {
    LibraryFilter.All -> "Every edition is in a hidden category. Choose Show hidden categories to find them."
    LibraryFilter.Favorites -> "No favorites here yet. Add one from an edition's menu."
    is LibraryFilter.Category -> "No editions in “${categories.firstOrNull { it.id == filter.id }?.name}” yet. Add one from an edition's menu."
}

/** Chips that choose which editions are listed. Hidden categories appear only after Show hidden categories. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Filters(
    state: LibraryState,
    filter: LibraryFilter,
    onFilter: (LibraryFilter) -> Unit,
    showHidden: Boolean,
    onShowHidden: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = filter == LibraryFilter.All, onClick = { onFilter(LibraryFilter.All) }, label = { Text("All") })
        FilterChip(selected = filter == LibraryFilter.Favorites, onClick = { onFilter(LibraryFilter.Favorites) }, label = { Text("Favorites") })
        state.categories.filterNot { it.hidden }.forEach { CategoryChip(it, filter, onFilter) }
        if (state.categories.any { it.hidden }) {
            HiddenChip(showHidden, onShowHidden)
            if (showHidden) state.categories.filter { it.hidden }.forEach { CategoryChip(it, filter, onFilter) }
        }
    }
}

@Composable
private fun HiddenChip(showHidden: Boolean, onShowHidden: (Boolean) -> Unit) {
    FilterChip(selected = showHidden, onClick = { onShowHidden(!showHidden) }, label = { Text("Show hidden categories") })
}

@Composable
private fun CategoryChip(category: LibraryCategory, filter: LibraryFilter, onFilter: (LibraryFilter) -> Unit) {
    val chosen = LibraryFilter.Category(category.id, category.hidden)
    FilterChip(selected = filter == chosen, onClick = { onFilter(chosen) }, label = { Text(category.name) })
}

/** One list item of a card that consists of several, rounded where the card starts and ends. */
@Composable
internal fun CardPart(first: Boolean, last: Boolean, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val whole = MaterialTheme.shapes.large
    val square = CornerSize(0.dp)
    Surface(
        modifier.widthIn(max = ContentWidth).fillMaxWidth(),
        shape = whole.copy(
            topStart = if (first) whole.topStart else square,
            topEnd = if (first) whole.topEnd else square,
            bottomStart = if (last) whole.bottomStart else square,
            bottomEnd = if (last) whole.bottomEnd else square,
        ),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(Modifier.padding(top = if (first) 8.dp else 0.dp, bottom = if (last) 8.dp else 0.dp), content = content)
    }
}

@Composable
internal fun EditionHeader(
    edition: LibraryEdition,
    state: LibraryState,
    library: LocalLibrary,
    onCategories: () -> Unit,
    onLayout: () -> Unit,
    onRefresh: ((EditionId) -> Unit)?,
    standing: SourceStanding?,
    onLinkToSource: ((EditionId, CategoryId?) -> Unit)?,
    revealed: CategoryId?,
    sources: Map<SourceInstanceId, SourceStanding>,
    downloads: ChapterDownloads?,
    agreement: Agreement,
) {
    Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(
                text = edition.seriesTitle,
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.semantics { heading() },
            )
            edition.editionName?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            edition.importedFrom?.let { ImportedHeader(it, linked = edition.fromSource || edition.hasFile) }
            edition.sourceName?.let {
                Text("From $it", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            edition.sourceName?.let { standing?.noteInLibrary(it) }?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            SourceAvailability(state.readsSources, edition.fromSource, edition.importedFrom)
            edition.tags(state.categories)?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (downloads != null && downloads.selecting == null && edition.chapters.any { it.listedBySource }) ChapterDownloadMenu(edition, edition.label(), downloads)
        val canLink = !edition.fromSource && edition.removedAt == null && !edition.hasFile &&
            edition.importedFrom?.canLinkToSource(edition.importedSource, sources) == true
        Menu("More actions for ${edition.label()}", edition) { edition, close ->
            fun act(action: () -> Unit) {
                close()
                val current = library.state.value
                if (agreement.active && !current.staleListing && current.listingVersion == state.listingVersion &&
                    edition in current.editions
                ) action()
            }

            if (onLinkToSource != null && canLink) {
                DropdownMenuItem(
                    text = { Text("Link to its source") },
                    enabled = state.writable,
                    onClick = { act { onLinkToSource(edition.id, revealed) } },
                )
            }
            if (edition.fromSource && onRefresh != null) {
                DropdownMenuItem(
                    text = { Text("Check for new chapters") },
                    enabled = state.writable,
                    onClick = { act { onRefresh(edition.id) } },
                )
            }
            DropdownMenuItem(
                text = { Text(if (edition.favorite) "Remove from favorites" else "Add to favorites") },
                enabled = state.writable,
                onClick = { act { library.setFavorite(edition.id, !edition.favorite) } },
            )
            DropdownMenuItem(
                text = { Text("Categories…") },
                enabled = state.writable,
                onClick = { act(onCategories) },
            )
            DropdownMenuItem(
                text = { Text("Layout for this title…") },
                enabled = state.writable,
                onClick = { act(onLayout) },
            )
            DropdownMenuItem(
                text = { Text("Remove from library") },
                enabled = state.activity == null && state.writable,
                onClick = { act { library.removeEdition(edition.id) } },
            )
        }
    }
}

/** Whether the edition is a favorite and which categories hold it, or null when neither. */
private fun LibraryEdition.tags(categories: List<LibraryCategory>): String? {
    val names = categories.filter { it.id in this.categories }.map { it.name }
    return listOfNotNull("Favorite".takeIf { favorite }, names.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = "In ")).takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/**
 * A chapter that opens for reading when chosen if it [canOpen], with a way to relink it when its file cannot be
 * used, a way to give a chapter of a title from a backup a file when [link] is given, and a menu to mark it and
 * bookmark it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Chapter(
    chapter: LibraryChapter,
    editionLabel: String,
    canOpen: Boolean,
    state: LibraryState,
    library: LocalLibrary,
    link: ChapterLink? = null,
    selection: ChapterDownloads? = null,
    onSelect: (() -> Unit)? = null,
) {
    val checked = selection != null && chapter.id in selection.selected
    val read = { library.openChapter(chapter.id) }
    val interaction = when {
        selection != null -> Modifier.toggleable(checked, role = Role.Checkbox) { selection.toggle(chapter.id) }
        canOpen && onSelect != null -> Modifier.combinedClickable(
            role = Role.Button, onClickLabel = "Read", onClick = read,
            onLongClickLabel = "Select chapter", onLongClick = onSelect,
        )
        canOpen -> Modifier.clickable(role = Role.Button, onClickLabel = "Read", onClick = read)
        else -> Modifier.semantics(mergeDescendants = true) {}
    }
    Row(
        Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).clip(MaterialTheme.shapes.small).then(interaction)
                .heightIn(min = 48.dp).padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selection != null) Checkbox(checked, onCheckedChange = null, modifier = Modifier.padding(end = 12.dp))
            Column {
                val hasClaimDetails = chapter.availability == ChapterAvailability.Disconnected ||
                    chapter.availability == ChapterAvailability.Unresolved && chapter.imported
                val translation = chapter.translation?.takeIf { it.isNotBlank() && !hasClaimDetails }
                val needsAttention = chapter.availability == ChapterAvailability.Unavailable || chapter.availability == ChapterAvailability.Changed
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    val title = if (selection != null && translation != null) "${chapter.title} · $translation" else chapter.title
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    if (!chapter.read && !chapter.started) {
                        Text("Unread", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    val style = MaterialTheme.typography.bodyMedium
                    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
                    if (selection == null && translation != null) Text(translation, style = style, color = secondary)
                    Text(
                        chapter.detail(LocalUtcOffset.current, state.readsSources), style = style,
                        color = if (needsAttention || chapter.failedPages > 0) MaterialTheme.colorScheme.error else secondary,
                    )
                    if (needsAttention) {
                        if (chapter.read) Text("Read", style = style) else if (chapter.started) Text("In progress", style = style)
                        if (chapter.bookmarked) Text("Bookmarked", style = style)
                    }
                    if (!hasClaimDetails && chapter.claim != null) {
                        val claim = chapter.copy(number = null, translation = null, bookmarked = false).claimDetails(LocalUtcOffset.current)
                        if (claim.isNotEmpty()) Text(claim.joinToString(" · "), style = style, color = secondary)
                    }
                    when {
                        chapter.group == ChapterGroup.FromImportOnly -> Text("Only in the backup", style = style, color = secondary)
                        chapter.unlisted || chapter.group == ChapterGroup.NoLongerListed -> Text("No longer listed", style = style, color = secondary)
                        chapter.listedBySource && chapter.downloadDetail(state.readsSources) == null -> Text("Not downloaded", style = style, color = secondary)
                    }
                }
            }
        }
        if (selection != null) return@Row
        if (onSelect != null) ChapterDownloadIndicator(chapter, onSelect)
        if (chapter.availability == ChapterAvailability.Unavailable || chapter.availability == ChapterAvailability.Changed) {
            Spacer(Modifier.size(8.dp))
            OutlinedButton(
                onClick = { library.relink(chapter.id) },
                enabled = state.canStartAction,
                modifier = LibraryActionSize.semantics { contentDescription = "Relink ${chapter.title}" },
            ) { Text("Relink") }
        }
        Menu("More actions for ${chapter.title} in $editionLabel", chapter to link) { (chapter, link), close ->
            if (link != null && chapter.group == null && chapter.revision == null) {
                DropdownMenuItem(
                    text = { Text("Link a file…") },
                    enabled = state.canStartAction,
                    onClick = {
                        close()
                        library.linkFile(chapter, link.hiddenCategory, link.listingVersion, link.agreement)
                    },
                )
                DropdownMenuItem(
                    text = { Text("Link a folder…") },
                    enabled = state.canStartAction,
                    onClick = {
                        close()
                        library.linkFolder(chapter, link.hiddenCategory, link.listingVersion, link.agreement)
                    },
                )
            }
            // Clear imported reading is for a claim without pages; with pages the claim is what Mark as unread clears.
            if (chapter.claim != null && chapter.revision == null) {
                DropdownMenuItem(
                    text = { Text("Clear imported reading") },
                    enabled = state.writable,
                    onClick = {
                        close()
                        library.clearImportedReading(chapter)
                    },
                )
            }
            if (!chapter.read && chapter.revision != null) {
                DropdownMenuItem(
                    text = { Text("Mark as read") },
                    enabled = state.writable,
                    onClick = {
                        close()
                        if (link == null) library.markRead(chapter) else library.markRead(chapter, link.hiddenCategory, link.agreement)
                    },
                )
            }
            if (chapter.read || chapter.started || (chapter.claim != null && chapter.revision != null)) {
                DropdownMenuItem(
                    text = { Text("Mark as unread") },
                    enabled = state.writable,
                    onClick = {
                        close()
                        if (link == null) library.markUnread(chapter) else library.markUnread(chapter, link.hiddenCategory, link.agreement)
                    },
                )
            }
            if (state.readsSources && chapter.offersNewDownloadPages()) {
                DropdownMenuItem(
                    text = { Text("Use new pages") },
                    enabled = state.writable,
                    onClick = {
                        close()
                        library.useNewDownloadPages(chapter.id)
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(if (chapter.bookmarked) "Remove bookmark" else "Bookmark") },
                enabled = state.writable,
                onClick = {
                    close()
                    library.setBookmark(chapter.id, !chapter.bookmarked)
                },
            )
        }
    }
}

/**
 * A button labelled [description] that opens a menu of [items] for [subject]. The items receive
 * [subject] as it was when the menu opened, so a refresh while it is open never changes what they
 * act on, and a way to close the menu.
 */
@Composable
private fun <T> Menu(description: String, subject: T, items: @Composable (opened: T, close: () -> Unit) -> Unit) {
    var opened by remember { mutableStateOf<Opened<T>?>(null) }
    Box {
        IconButton(onClick = { opened = Opened(subject) }) { Icon(MoreActions, contentDescription = description) }
        DropdownMenu(expanded = opened != null, onDismissRequest = { opened = null }) {
            opened?.let { items(it.subject) { opened = null } }
        }
    }
}

private class Opened<T>(val subject: T)

/** What the other app said about an imported chapter, and its bookmark here, in the order the details list them. */
private fun LibraryChapter.claimDetails(offsetAt: (Instant) -> Duration): List<String> = buildList {
    number?.takeIf { it.isNotBlank() }?.let { add("Chapter $it") }
    translation?.takeIf { it.isNotBlank() }?.let { add(it) }
    if (claim?.isRead == true) add("Read in the other app")
    claim?.lastPage?.takeIf { it > 0 }?.let {
        add(if (it == Long.MAX_VALUE) "Page index $it in the other app (from 0)" else "Page ${it + 1} in the other app")
    }
    if (bookmarked) add("Bookmarked")
    importedDate?.let {
        val offset = offsetAt(it)
        val date = if (it > Clock.System.now()) it.futureDate(offset) else it.localDate(offset)
        add("Last read in the other app · $date")
    }
}

private fun LibraryChapter.detail(offsetAt: (Instant) -> Duration, readsSources: Boolean): String = when (availability) {
    ChapterAvailability.Disconnected -> (listOf("Not connected") + claimDetails(offsetAt)).joinToString(" · ")
    ChapterAvailability.Unavailable -> "Can't open the file"
    ChapterAvailability.Changed -> "Pages changed. Rescan to update."
    ChapterAvailability.Unresolved ->
        if (imported) (listOf("Pages not loaded") + claimDetails(offsetAt)).joinToString(" · ")
        else if (bookmarked) "Pages not loaded · Bookmarked" else "Pages not loaded"
    ChapterAvailability.Ready, ChapterAvailability.Unchecked, ChapterAvailability.Unverified -> buildString {
        append(if (pageCount == 1) "1 page" else "$pageCount pages")
        if (failedPages > 0) append(" · $failedPages can't be shown")
        if (availability == ChapterAvailability.Unverified) append(" · Not fully checked")
        if (read) append(" · Read") else if (started) append(" · In progress")
        if (bookmarked) append(" · Bookmarked")
        downloadDetail(readsSources)?.let { append(" · $it") }
    }
}

/** Whether [LocalLibrary.useNewDownloadPages] is offered, which only a source that still lists the chapter can answer. */
private fun LibraryChapter.offersNewDownloadPages(): Boolean = downloadPagesChanged && !unlisted && group != ChapterGroup.NoLongerListed

private fun LibraryChapter.downloadDetail(readsSources: Boolean): String? = when {
    readsSources && offersNewDownloadPages() -> "Its source has new pages to download"
    download == ChapterDownload.Complete -> "Downloaded"
    download == ChapterDownload.Partial -> "Partly downloaded"
    else -> null
}

/**
 * The link a chapter of this edition is offered, or null when the edition cannot be linked: only a title
 * that came from a backup, without a source and not removed, is linked chapter by chapter.
 */
internal fun LibraryEdition.linkFor(listingVersion: Long, hiddenCategory: CategoryId?, agreement: Agreement): ChapterLink? =
    if (importedFrom == null || fromSource || removedAt != null) null else ChapterLink(hiddenCategory, listingVersion, agreement)

private fun Instant.futureDate(offset: Duration): String = "Future date · ${localDate(offset)}"

/** How long before [now] something was read, in words. */
internal fun readAgo(readAt: Instant, now: Instant, offsetAt: (Instant) -> Duration, useYesterday: Boolean = true): String {
    if (readAt > now) return readAt.futureDate(offsetAt(readAt))
    val elapsed = now - readAt
    return when {
        elapsed < 1.minutes -> "Just now"
        elapsed < 1.hours -> elapsed.inWholeMinutes.let { if (it == 1L) "1 minute ago" else "$it minutes ago" }
        elapsed < 1.days -> elapsed.inWholeHours.let { if (it == 1L) "1 hour ago" else "$it hours ago" }
        useYesterday && readAt.localDate(offsetAt(readAt)) == now.previousLocalDate(offsetAt(now)) -> "Yesterday"
        elapsed < 2.days -> "1 day ago"
        else -> "${elapsed.inWholeDays} days ago"
    }
}

@Composable
internal fun dialogActions(library: LocalLibrary, version: Long): DialogActions {
    val actions = remember(library, version) { DialogActions(library, version) }
    DisposableEffect(actions) { onDispose { actions.closed = true } }
    return actions
}

internal class DialogActions(private val library: LocalLibrary, private val version: Long) : LocalLibrary by library {
    var closed = false
    fun current(): Boolean {
        val snapshot = state.value
        return !closed && snapshot.listingVersion == version && !snapshot.updatingPrivacy
    }

    /**
     * Goes on with [next] and confirms the change [impact] shows, both under the one check of [current], so a listing
     * published meanwhile lets neither happen without the other. It goes on first, as the change can make the listing
     * stale before it returns, and admits nothing more afterwards.
     */
    fun confirmCategoryChange(impact: CategoryImpact, delete: Boolean, next: () -> Unit) {
        if (!current()) return
        closed = true
        next()
        library.confirmCategoryChange(impact, delete)
    }

    /** Adds a category, or renames the one [categoryId] names, when [current] admits it; says whether it did. */
    fun saveCategory(categoryId: CategoryId?, name: String): Boolean {
        if (!current()) return false
        if (categoryId == null) library.createCategory(name) else library.renameCategory(categoryId, name)
        return true
    }

    override fun clearImportedReading(chapter: LibraryChapter) {
        if (current()) library.clearImportedReading(chapter)
    }

    override fun setBookmark(chapterId: ChapterId, bookmarked: Boolean) {
        if (current()) library.setBookmark(chapterId, bookmarked)
    }

    override fun createCategory(name: String) {
        if (current()) library.createCategory(name)
    }

    override fun hideCategory(categoryId: CategoryId) {
        if (current()) library.hideCategory(categoryId)
    }

    override fun renameCategory(categoryId: CategoryId, name: String) {
        if (current()) library.renameCategory(categoryId, name)
    }

    override fun setCategoryMember(editionId: EditionId, categoryId: CategoryId, member: Boolean) {
        if (current()) library.setCategoryMember(editionId, categoryId, member)
    }

    override fun confirmCategoryChange(impact: CategoryImpact, delete: Boolean) {
        if (current()) library.confirmCategoryChange(impact, delete)
    }

    override fun restoreEdition(editionId: EditionId) {
        if (current()) library.restoreEdition(editionId)
    }

    /** The title is added under the listing this dialog agreed to, which [current] checks and [agreement] confirms when it writes. */
    override fun addToLibrary(editionId: EditionId, hiddenCategory: CategoryId?, listingVersion: Long, agreement: Agreement) {
        if (current()) library.addToLibrary(editionId, hiddenCategory, version, agreement)
    }
}

@Composable
private fun LibraryDialogs(
    dialog: LibraryDialog,
    state: LibraryState,
    library: LocalLibrary,
    detail: LibraryEdition?,
    onLinkToSource: ((EditionId, CategoryId?) -> Unit)?,
    standings: Map<SourceInstanceId, SourceStanding>,
    onAdmitted: (LibraryDialog?) -> Unit,
    onDialog: (LibraryDialog?) -> Unit,
) {
    val idle = state.activity == null && state.writable
    when (dialog) {
        LibraryDialog.ManageCategories -> ManageCategoriesDialog(state.categories, library, onDialog)
        is LibraryDialog.EditionCategories -> {
            if (detail != null) EditionCategoriesDialog(detail, state.categories, library) { onDialog(null) }
        }
        is LibraryDialog.ChangeCategory -> CategoryChangeDialog(
            dialog.categoryId,
            dialog.delete,
            library,
            confirmed = { onAdmitted(LibraryDialog.ManageCategories) },
        ) { onDialog(LibraryDialog.ManageCategories) }
        LibraryDialog.Outside -> OutsideDialog(state, library, onLinkToSource, standings) { onDialog(null) }
        LibraryDialog.Removed -> RemovedDialog(state, enabled = idle, library) { onDialog(null) }
    }
}

internal fun LibraryEdition.label(): String = editionName?.let { "$seriesTitle ($it)" } ?: seriesTitle

internal fun LibraryActivity.label(): String = when (this) {
    LibraryActivity.Adding -> "Adding…"
    LibraryActivity.Checking -> "Checking files…"
    LibraryActivity.Relinking -> "Relinking…"
    LibraryActivity.Linking -> "Linking…"
}

/** Three dots, for a button that opens more actions. */
internal val MoreActions: ImageVector by lazy {
    ImageVector.Builder(name = "MoreActions", defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
        .addPath(
            pathData = addPathNodes(
                "M12 4.25a1.75 1.75 0 1 0 0 3.5a1.75 1.75 0 1 0 0 -3.5Z" +
                    "M12 10.25a1.75 1.75 0 1 0 0 3.5a1.75 1.75 0 1 0 0 -3.5Z" +
                    "M12 16.25a1.75 1.75 0 1 0 0 3.5a1.75 1.75 0 1 0 0 -3.5Z",
            ),
            fill = SolidColor(Color.Black),
        )
        .build()
}
