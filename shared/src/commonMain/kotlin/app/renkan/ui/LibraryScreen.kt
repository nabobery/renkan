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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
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
import kotlinx.coroutines.delay
import kotlin.time.Clock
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
private sealed interface LibraryDialog {
    data object ManageCategories : LibraryDialog

    data class EditionCategories(val editionId: EditionId) : LibraryDialog

    data class RenameCategory(val categoryId: CategoryId) : LibraryDialog

    data object Outside : LibraryDialog

    data class ChangeCategory(val categoryId: CategoryId, val delete: Boolean) : LibraryDialog

    data object Removed : LibraryDialog
}

/**
 * The library. Without [library], as on a platform that cannot choose files yet, it shows the empty
 * state alone, with no actions.
 *
 * A wide window shows the editions beside the chapters read most recently. A narrow one shows them
 * on two tabs. Chips choose which editions are listed: all of them, favorites, or one category.
 * An edition in a hidden category is left out of All, Favorites and the chapters read most recently.
 * Imported titles require choosing a hidden category to see them there. Show hidden categories adds the chips of hidden
 * categories and includes their editions among the chapters read most recently.
 *
 * Supplying [onSettings] adds Settings to the library's overflow menu. Below the expanded width
 * of 600 dp, it also moves Categories and Removed into that menu when those actions are available.
 *
 * [onRepositories] shows the extension repositories and [onSources] the sources set up with their
 * extensions, on a platform that has them. [onCheckBackup] looks into a backup file, and [onScheduledBackups] shows the
 * daily backup and recovery from one. [backupNotice] says under the top bar when the last backup is getting old or
 * failed. [onRefresh] asks an edition's source for new chapters.
 * An edition says so when its source is one of [sources] and can't be asked now.
 * [onLinkToSource] offers a title from a backup a link to its source, from the title's menu and from
 * Outside the library, on a platform that can ask a source.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    library: LocalLibrary?,
    modifier: Modifier = Modifier,
    onRepositories: (() -> Unit)? = null,
    onSources: (() -> Unit)? = null,
    onRefresh: ((EditionId) -> Unit)? = null,
    sources: Map<SourceInstanceId, SourceStanding> = emptyMap(),
    onCheckBackup: (() -> Unit)? = null,
    onLinkToSource: ((EditionId, CategoryId?) -> Unit)? = null,
    onScheduledBackups: (() -> Unit)? = null,
    backupNotice: BackupNotice? = null,
    onDownloadStorage: (() -> Unit)? = null,
    onSettings: (() -> Unit)? = null,
    downloads: Downloads? = null,
    onDownloads: () -> Unit = {},
    backHandler: @Composable (enabled: Boolean, onBack: () -> Unit) -> Unit = { _, _ -> },
) {
    val display = LocalRestoreDisplay.current
    val visibility = display?.visibility
    val listed = display?.rows ?: key(library) { library?.state?.collectAsState()?.value ?: LibraryState(loaded = true) }
    val stale = !listed.categoriesCurrent && listed.listingVersion > 0
    val failedListing = stale && !listed.updatingPrivacy
    val state = if (!failedListing) listed else listed.copy(
        categories = emptyList(),
        editions = listed.editions.filter { it.categories.isEmpty() && it.importedFrom == null },
        removed = emptyList(),
        history = emptyList(),
    )
    var dialog by remember(library) { mutableStateOf<LibraryDialog?>(null) }
    var filter by visibility?.filter ?: rememberSaveable(stateSaver = LibraryFilterSaver) { mutableStateOf<LibraryFilter>(LibraryFilter.All) }
    val reveal: MutableState<Boolean> = visibility?.reveal ?: rememberSaveable { mutableStateOf(false) }
    var showHidden by reveal
    val shownFilter = state.shownFilter(filter, showHidden)
    if (state.categoriesCurrent && shownFilter != filter) SideEffect { filter = shownFilter }
    val chapters = remember(downloads, state.listingVersion, shownFilter, showHidden, state.writable, stale) {
        downloads?.takeIf { it.canRequest && state.writable && !stale }?.let(::ChapterDownloads)
    }
    if (chapters != null) {
        backHandler(chapters.selecting != null) { chapters.select(null) }
        DownloadConfirmation(chapters)
    }
    Scaffold(
        modifier = modifier,
        topBar = {
            Column {
                BoxWithConstraints {
                    val compact = onSettings != null && maxWidth < ExpandedWidth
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
                            if (onScheduledBackups != null) TextButton(onClick = onScheduledBackups) { Text("Backups") }
                            if (onSources != null) TextButton(onClick = onSources) { Text("Sources") }
                            if (onRepositories != null) IconButton(onClick = onRepositories) { Icon(RepositoriesIcon, contentDescription = "Extension repositories") }
                            if (onSettings != null) {
                                Menu("Library menu", Unit) { _, close ->
                                    if (compact) for ((label, target) in actions) {
                                        DropdownMenuItem(
                                            text = { Text(label) },
                                            onClick = {
                                                close()
                                                dialog = target
                                            },
                                        )
                                    }
                                    if (onDownloadStorage != null) {
                                        DropdownMenuItem(
                                            text = { Text("Download storage") },
                                            onClick = {
                                                close()
                                                onDownloadStorage()
                                            },
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = { Text("Settings") },
                                        onClick = {
                                            close()
                                            onSettings()
                                        },
                                    )
                                }
                            }
                        },
                    )
                }
                if (chapters?.selecting != null) SelectionBar(chapters)
                downloads?.message?.collectAsState()?.value?.let { DownloadMessage(it, downloads::dismissMessage) }
                if (backupNotice != null && onScheduledBackups != null) BackupNoticeBar(backupNotice, onScheduledBackups)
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
            state.editions.isEmpty() && state.history.isEmpty() -> BoxWithConstraints(contentModifier) {
                val lines = noticeLines(maxHeight)
                val statusHeight = maxHeight / 3
                Column(Modifier.fillMaxSize()) {
                    Status(
                        state,
                        library,
                        lines,
                        Modifier
                            .align(Alignment.CenterHorizontally)
                            .widthIn(max = ContentWidth)
                            .fillMaxWidth()
                            .heightIn(max = statusHeight)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    EmptyLibrary(Modifier.weight(1f)) {
                        AddButtons(library, enabled = state.canStartAction, centered = true, onCheckBackup, onDownloadStorage, rescan = state.hasLocalFiles)
                        OutsideButton(state, library) { dialog = LibraryDialog.Outside }
                        if (visibility != null && state.categories.any { it.hidden }) {
                            HiddenChip(showHidden) { showHidden = it }
                        }
                    }
                }
            }
            else -> LibraryContent(
                state = state,
                library = library,
                filter = shownFilter,
                onFilter = { filter = it },
                showHidden = showHidden,
                onShowHidden = { reveal ->
                    showHidden = reveal
                    if (!reveal && (filter as? LibraryFilter.Category)?.chosenHidden == true) filter = LibraryFilter.All
                },
                onDialog = { dialog = it },
                onRefresh = onRefresh,
                sources = sources,
                onCheckBackup = onCheckBackup,
                onDownloadStorage = onDownloadStorage,
                onLinkToSource = onLinkToSource,
                chapters = chapters,
                modifier = contentModifier,
            )
        }
    }
    if (library != null) dialog?.let { open ->
        if (failedListing && open != LibraryDialog.Outside) {
            if (open !is LibraryDialog.EditionCategories) SideEffect { dialog = null }
        } else {
            val actions = key(open) { dialogActions(library, listed.listingVersion) }
            LibraryDialogs(open, state, if (open == LibraryDialog.Outside) library else actions, shownFilter, onLinkToSource, sources) { next ->
                if (open == LibraryDialog.Outside || actions.current()) dialog = next
            }
        }
    }
    state.question?.let { QuestionDialog(it) }
}

/** Keeps a [LibraryFilter] as a string, which every platform can save. */
private val LibraryFilterSaver = Saver<LibraryFilter, String>(
    save = { filter ->
        when (filter) {
            LibraryFilter.All -> "all"
            LibraryFilter.Favorites -> "favorites"
            is LibraryFilter.Category -> if (filter.chosenHidden) "hidden:${filter.id.value}" else "category:${filter.id.value}"
        }
    },
    restore = { saved ->
        when {
            saved == "favorites" -> LibraryFilter.Favorites
            saved.startsWith("hidden:") -> LibraryFilter.Category(CategoryId(saved.removePrefix("hidden:")), chosenHidden = true)
            saved.startsWith("category:") -> LibraryFilter.Category(CategoryId(saved.removePrefix("category:")))
            else -> LibraryFilter.All
        }
    },
)

/** An open category becoming hidden needs a new choice, even when hidden chips are already shown. */
private fun LibraryState.shownFilter(filter: LibraryFilter, showHidden: Boolean): LibraryFilter {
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
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Image(
                painter = rememberVectorPainter(RenkanLogo),
                contentDescription = null,
                modifier = Modifier.size(if (expanded) 128.dp else 96.dp),
            )
            Spacer(Modifier.height(if (expanded) 32.dp else 24.dp))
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
private fun AddButtons(library: LocalLibrary, enabled: Boolean, centered: Boolean, onCheckBackup: (() -> Unit)?, onDownloadStorage: (() -> Unit)?, rescan: Boolean = false) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp, if (centered) Alignment.CenterHorizontally else Alignment.Start),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(onClick = library::addFile, enabled = enabled) { Text("Add CBZ file") }
        OutlinedButton(onClick = library::addFolder, enabled = enabled) { Text("Add folder") }
        if (rescan) OutlinedButton(onClick = library::rescan, enabled = enabled) { Text("Rescan") }
        onCheckBackup?.let { CheckBackupButton(it) }
        if (onDownloadStorage != null) OutlinedButton(onClick = onDownloadStorage) { Text("Download storage") }
    }
}

/** Works beside any action, since it only reads. */
@Composable
private fun CheckBackupButton(onClick: () -> Unit) {
    OutlinedButton(onClick = onClick) { Text("Check a backup") }
}

/** How many lines of a notice to show in a window [height] tall, so the library keeps most of it. */
private fun noticeLines(height: Dp): Int = if (height < ShortHeight) 1 else 3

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
    if (activity == null && notice == null) return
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
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .semantics { liveRegion = LiveRegionMode.Polite },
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

/**
 * The editions, or that there are none yet, and the chapters read most recently beside them or on
 * their own tab, below the running action or the last notice, which stay in view however far the
 * list is scrolled.
 */
@Composable
private fun LibraryContent(
    state: LibraryState,
    library: LocalLibrary,
    filter: LibraryFilter,
    onFilter: (LibraryFilter) -> Unit,
    showHidden: Boolean,
    onShowHidden: (Boolean) -> Unit,
    onDialog: (LibraryDialog) -> Unit,
    onRefresh: ((EditionId) -> Unit)?,
    sources: Map<SourceInstanceId, SourceStanding>,
    onCheckBackup: (() -> Unit)?,
    onDownloadStorage: (() -> Unit)?,
    onLinkToSource: ((EditionId, CategoryId?) -> Unit)?,
    chapters: ChapterDownloads?,
    modifier: Modifier = Modifier,
) {
    val history = state.historyFor(includeHidden = showHidden)
    // A hidden category is revealed by the filter that chose it. Another listing, filter or reveal ends
    // what was agreed here, and crossing the two panes keeps it.
    val revealed = (filter as? LibraryFilter.Category)?.takeIf { it.chosenHidden }?.id
    val agreement = remember(library, state.listingVersion, filter, showHidden) { Agreement() }
    DisposableEffect(agreement) { onDispose { agreement.end() } }
    BoxWithConstraints(modifier) {
        val lines = noticeLines(maxHeight)
        val statusHeight = maxHeight / 3
        Column(Modifier.fillMaxSize()) {
            Status(
                state,
                library,
                lines,
                Modifier
                    .align(Alignment.CenterHorizontally)
                    .widthIn(max = ContentWidth)
                    .fillMaxWidth()
                    .heightIn(max = statusHeight)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            )
            Panes(
                state, library, history, filter, onFilter, showHidden, onShowHidden, onDialog, onRefresh, sources, onCheckBackup, onDownloadStorage,
                revealed, agreement, onLinkToSource, chapters, Modifier.weight(1f),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Panes(
    state: LibraryState,
    library: LocalLibrary,
    history: List<LibraryHistoryEntry>,
    filter: LibraryFilter,
    onFilter: (LibraryFilter) -> Unit,
    showHidden: Boolean,
    onShowHidden: (Boolean) -> Unit,
    onDialog: (LibraryDialog) -> Unit,
    onRefresh: ((EditionId) -> Unit)?,
    sources: Map<SourceInstanceId, SourceStanding>,
    onCheckBackup: (() -> Unit)?,
    onDownloadStorage: (() -> Unit)?,
    revealed: CategoryId?,
    agreement: Agreement,
    onLinkToSource: ((EditionId, CategoryId?) -> Unit)?,
    chapters: ChapterDownloads?,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        if (maxWidth >= TwoPaneWidth) {
            Row(Modifier.fillMaxSize()) {
                Editions(
                    state, library, filter, onFilter, showHidden, onShowHidden, onDialog, onRefresh, sources, onCheckBackup, onDownloadStorage,
                    revealed, agreement, onLinkToSource, chapters, Modifier.weight(1f).fillMaxHeight(),
                )
                VerticalDivider()
                History(history, heading = true, onOpen = library::openChapter, modifier = Modifier.width(HistoryWidth).fillMaxHeight())
            }
        } else {
            var tab by rememberSaveable { mutableIntStateOf(0) }
            Column(Modifier.fillMaxSize()) {
                // One line each, so large text leaves the list room in a short window. The full label is still read out.
                PrimaryTabRow(selectedTabIndex = tab) {
                    Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Library", maxLines = 1, overflow = TextOverflow.Ellipsis) })
                    Tab(
                        selected = tab == 1,
                        onClick = {
                            chapters?.select(null)
                            tab = 1
                        },
                        text = { Text("Recently read", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                }
                if (tab == 0) {
                    Editions(
                        state, library, filter, onFilter, showHidden, onShowHidden, onDialog, onRefresh, sources, onCheckBackup, onDownloadStorage,
                        revealed, agreement, onLinkToSource, chapters, Modifier.weight(1f),
                    )
                } else {
                    History(history, heading = false, onOpen = library::openChapter, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun Editions(
    state: LibraryState,
    library: LocalLibrary,
    filter: LibraryFilter,
    onFilter: (LibraryFilter) -> Unit,
    showHidden: Boolean,
    onShowHidden: (Boolean) -> Unit,
    onDialog: (LibraryDialog) -> Unit,
    onRefresh: ((EditionId) -> Unit)?,
    sources: Map<SourceInstanceId, SourceStanding>,
    onCheckBackup: (() -> Unit)?,
    onDownloadStorage: (() -> Unit)?,
    revealed: CategoryId?,
    agreement: Agreement,
    onLinkToSource: ((EditionId, CategoryId?) -> Unit)?,
    chapters: ChapterDownloads?,
    modifier: Modifier = Modifier,
) {
    if (state.editions.isEmpty()) {
        EmptyLibrary(modifier) {
            AddButtons(library, enabled = state.canStartAction, centered = true, onCheckBackup, onDownloadStorage, rescan = state.hasLocalFiles)
            OutsideButton(state, library) { onDialog(LibraryDialog.Outside) }
            if (state.categories.any { it.hidden }) HiddenChip(showHidden, onShowHidden)
        }
        return
    }
    val idle = state.activity == null && state.writable
    val shown = state.editionsFor(filter)
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item {
            Box(Modifier.widthIn(max = ContentWidth).fillMaxWidth()) {
                AddButtons(library, enabled = state.canStartAction, centered = false, onCheckBackup, onDownloadStorage, rescan = state.hasLocalFiles)
            }
        }
        item { OutsideButton(state, library) { onDialog(LibraryDialog.Outside) } }
        item {
            Filters(state, filter, onFilter, showHidden, onShowHidden, Modifier.padding(top = 16.dp).widthIn(max = ContentWidth).fillMaxWidth())
        }
        if (shown.isEmpty()) {
            item {
                Text(
                    text = state.emptyMessage(filter),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 16.dp).widthIn(max = ContentWidth).fillMaxWidth(),
                )
            }
        }
        for (edition in shown) {
            val actions = chapters?.takeIf { edition.sourceId != null && edition.fromSource && (it.selecting == null || it.selecting?.id == edition.id) }
            // A source can list thousands of chapters, so each is an item of its own in the edition's card.
            item(key = "edition:${edition.id.value}", contentType = "edition") {
                CardPart(first = true, last = edition.chapters.isEmpty(), Modifier.padding(top = 16.dp)) {
                    EditionHeader(
                        edition, state.categories, state.writable, idle, library, onDialog, onRefresh,
                        edition.sourceId?.let(sources::get), onLinkToSource, revealed, sources, actions,
                    )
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
private fun CardPart(first: Boolean, last: Boolean, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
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
private fun EditionHeader(
    edition: LibraryEdition,
    categories: List<LibraryCategory>,
    writable: Boolean,
    idle: Boolean,
    library: LocalLibrary,
    onDialog: (LibraryDialog) -> Unit,
    onRefresh: ((EditionId) -> Unit)?,
    standing: SourceStanding?,
    onLinkToSource: ((EditionId, CategoryId?) -> Unit)?,
    revealed: CategoryId?,
    sources: Map<SourceInstanceId, SourceStanding>,
    downloads: ChapterDownloads?,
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
            edition.tags(categories)?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (downloads != null && downloads.selecting == null && edition.chapters.any { it.listedBySource }) ChapterDownloadMenu(edition, edition.label(), downloads)
        val canLink = !edition.fromSource && edition.removedAt == null && !edition.hasFile &&
            edition.importedFrom?.canLinkToSource(edition.importedSource, sources) == true
        Menu("More actions for ${edition.label()}", edition) { edition, close ->
            if (onLinkToSource != null && canLink) {
                DropdownMenuItem(
                    text = { Text("Link to its source") },
                    enabled = writable,
                    onClick = {
                        close()
                        onLinkToSource(edition.id, revealed)
                    },
                )
            }
            if (edition.fromSource && onRefresh != null) {
                DropdownMenuItem(
                    text = { Text("Check for new chapters") },
                    enabled = writable,
                    onClick = {
                        close()
                        onRefresh(edition.id)
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(if (edition.favorite) "Remove from favorites" else "Add to favorites") },
                enabled = writable,
                onClick = {
                    close()
                    library.setFavorite(edition.id, !edition.favorite)
                },
            )
            DropdownMenuItem(
                text = { Text("Categories…") },
                enabled = writable,
                onClick = {
                    close()
                    onDialog(LibraryDialog.EditionCategories(edition.id))
                },
            )
            DropdownMenuItem(
                text = { Text("Remove from library") },
                enabled = idle,
                onClick = {
                    close()
                    library.removeEdition(edition.id)
                },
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
@Composable
internal fun Chapter(
    chapter: LibraryChapter,
    editionLabel: String,
    canOpen: Boolean,
    writable: Boolean,
    canRelink: Boolean,
    library: LocalLibrary,
    link: ChapterLink? = null,
    onSelect: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            Modifier
                .weight(1f)
                .clip(MaterialTheme.shapes.small)
                .then(
                    if (canOpen && onSelect != null) {
                        Modifier.combinedClickable(
                            onClickLabel = "Read", onClick = { library.openChapter(chapter.id) },
                            onLongClickLabel = "Select chapter", onLongClick = onSelect,
                        )
                    } else if (canOpen) {
                        Modifier.clickable(onClickLabel = "Read") { library.openChapter(chapter.id) }
                    } else {
                        Modifier.semantics(mergeDescendants = true) {}
                    },
                )
                .padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            Text(chapter.title, style = MaterialTheme.typography.bodyLarge)
            val needsAttention = chapter.availability == ChapterAvailability.Unavailable || chapter.availability == ChapterAvailability.Changed
            Text(
                text = chapter.detail(),
                style = MaterialTheme.typography.bodyMedium,
                color = if (needsAttention) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (chapter.availability == ChapterAvailability.Unavailable || chapter.availability == ChapterAvailability.Changed) {
            Spacer(Modifier.size(8.dp))
            OutlinedButton(
                onClick = { library.relink(chapter.id) },
                enabled = canRelink,
                modifier = Modifier.semantics { contentDescription = "Relink ${chapter.title}" },
            ) { Text("Relink") }
        }
        Menu("More actions for ${chapter.title} in $editionLabel", chapter to link) { (chapter, link), close ->
            if (link != null && chapter.revision == null) {
                DropdownMenuItem(
                    text = { Text("Link a file…") },
                    enabled = canRelink,
                    onClick = {
                        close()
                        library.linkFile(chapter, link.hiddenCategory, link.listingVersion, link.agreement)
                    },
                )
                DropdownMenuItem(
                    text = { Text("Link a folder…") },
                    enabled = canRelink,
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
                    enabled = writable,
                    onClick = {
                        close()
                        library.clearImportedReading(chapter)
                    },
                )
            }
            if (!chapter.read && chapter.revision != null) {
                DropdownMenuItem(
                    text = { Text("Mark as read") },
                    enabled = writable,
                    onClick = {
                        close()
                        if (link == null) library.markRead(chapter) else library.markRead(chapter, link.hiddenCategory, link.agreement)
                    },
                )
            }
            if (chapter.read || chapter.started || (chapter.claim != null && chapter.revision != null)) {
                DropdownMenuItem(
                    text = { Text("Mark as unread") },
                    enabled = writable,
                    onClick = {
                        close()
                        if (link == null) library.markUnread(chapter) else library.markUnread(chapter, link.hiddenCategory, link.agreement)
                    },
                )
            }
            if (chapter.offersNewDownloadPages()) {
                DropdownMenuItem(
                    text = { Text("Use new pages") },
                    enabled = writable,
                    onClick = {
                        close()
                        library.useNewDownloadPages(chapter.id)
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(if (chapter.bookmarked) "Remove bookmark" else "Bookmark") },
                enabled = writable,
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

/** What stays after these editions were removed. Only editions added from files have any on this device. */
private fun List<LibraryEdition>.whatIsKept(): String = when {
    any { it.importedFrom != null } ->
        "Renkan keeps the chapters and reading data. Imported titles have no pages here. Any local files and source connections stay as they are."
    none { it.fromSource } ->
        "Files stay on this device. Renkan keeps access to them and their reading data, so you can restore these editions."
    all { it.fromSource } -> "Renkan keeps their reading data, so you can restore these editions. Nothing changes at their sources."
    else -> "Files you added stay on this device, and Renkan keeps access to them. Nothing changes at the source of other editions. " +
        "Renkan keeps the reading data of all of them, so you can restore these editions."
}

/** What the other app said about an imported chapter, and its bookmark here, in the order the details list them. */
private fun LibraryChapter.claimDetails(): List<String> = buildList {
    number?.takeIf { it.isNotBlank() }?.let { add("Chapter $it") }
    translation?.takeIf { it.isNotBlank() }?.let { add(it) }
    if (claim?.isRead == true) add("Read in the other app")
    claim?.lastPage?.takeIf { it > 0 }?.let {
        add(if (it == Long.MAX_VALUE) "Page index $it in the other app (from 0)" else "Page ${it + 1} in the other app")
    }
    if (bookmarked) add("Bookmarked")
    importedDate?.let {
        val date = if (it > Clock.System.now()) it.futureDate() else it.utcDate()
        add("Last read in the other app · $date")
    }
}

private fun LibraryChapter.detail(): String = when (availability) {
    ChapterAvailability.Disconnected -> (listOf("Not connected") + claimDetails()).joinToString(" · ")
    ChapterAvailability.Unavailable -> "Can't open the file"
    ChapterAvailability.Changed -> "Pages changed. Rescan to update."
    ChapterAvailability.Unresolved ->
        if (imported) (listOf("Pages not loaded") + claimDetails()).joinToString(" · ")
        else if (bookmarked) "Pages not loaded · Bookmarked" else "Pages not loaded"
    ChapterAvailability.Ready, ChapterAvailability.Unchecked, ChapterAvailability.Unverified -> buildString {
        append(if (pageCount == 1) "1 page" else "$pageCount pages")
        if (failedPages > 0) append(" · $failedPages can't be shown")
        if (availability == ChapterAvailability.Unverified) append(" · Not fully checked")
        if (read) append(" · Read") else if (started) append(" · In progress")
        if (bookmarked) append(" · Bookmarked")
        downloadDetail()?.let { append(" · $it") }
    }
}

/** Whether [LocalLibrary.useNewDownloadPages] is offered, which only a source that still lists the chapter can answer. */
private fun LibraryChapter.offersNewDownloadPages(): Boolean = downloadPagesChanged && !unlisted && group != ChapterGroup.NoLongerListed

private fun LibraryChapter.downloadDetail(): String? = when {
    offersNewDownloadPages() -> "Its source has new pages to download"
    download == ChapterDownload.Complete -> "Downloaded"
    download == ChapterDownload.Partial -> "Partly downloaded"
    else -> null
}

/**
 * The chapters read most recently, each opening for reading when chosen, with how long ago by
 * [clock], kept up to date every minute.
 */
@Composable
internal fun History(
    entries: List<LibraryHistoryEntry>,
    heading: Boolean,
    onOpen: (ChapterId) -> Unit,
    modifier: Modifier = Modifier,
    clock: Clock = Clock.System,
) {
    var now by remember { mutableStateOf(clock.now()) }
    LaunchedEffect(entries, clock) {
        while (true) {
            now = clock.now()
            delay(1.minutes)
        }
    }
    LazyColumn(modifier, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (heading) {
            item {
                Text(
                    text = "Recently read",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp).semantics { heading() },
                )
            }
        }
        if (entries.isEmpty()) {
            item {
                Text(
                    text = "Chapters you read appear here.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }
        }
        items(entries, key = { it.chapterId.value }) { entry ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.small)
                    .then(
                        if ((entry.disconnected || entry.unlisted) && !entry.downloaded) Modifier.semantics(mergeDescendants = true) {}
                        else Modifier.clickable(onClickLabel = "Read") { onOpen(entry.chapterId) },
                    )
                    .padding(horizontal = 8.dp, vertical = 8.dp),
            ) {
                Text(entry.chapterTitle, style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = buildString {
                        append("${entry.editionLabel()} · ${readAgo(entry.readAt, now)}")
                        if (entry.fromBackup) append(" · In the other app")
                        if (entry.disconnected) append(if (entry.downloaded) " · Downloaded" else " · Not connected")
                        else if (entry.unlisted) append(if (entry.downloaded) " · Downloaded" else " · No longer listed")
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * The link a chapter of this edition is offered, or null when the edition cannot be linked: only a title
 * that came from a backup, without a source and not removed, is linked chapter by chapter.
 */
private fun LibraryEdition.linkFor(listingVersion: Long, hiddenCategory: CategoryId?, agreement: Agreement): ChapterLink? =
    if (importedFrom == null || fromSource || removedAt != null) null else ChapterLink(hiddenCategory, listingVersion, agreement)

internal fun Instant.utcDate(): String = "${toString().substringBefore('T')} UTC"

private fun Instant.futureDate(): String = "Future date · ${utcDate()}"

/** How long before [now] something was read, in words. */
internal fun readAgo(readAt: Instant, now: Instant): String {
    if (readAt > now) return readAt.futureDate()
    val elapsed = now - readAt
    return when {
        elapsed < 1.minutes -> "Just now"
        elapsed < 1.hours -> elapsed.inWholeMinutes.let { if (it == 1L) "1 minute ago" else "$it minutes ago" }
        elapsed < 1.days -> elapsed.inWholeHours.let { if (it == 1L) "1 hour ago" else "$it hours ago" }
        elapsed < 2.days -> "Yesterday"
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
    fun current() = !closed && state.value.listingVersion == version && !state.value.updatingPrivacy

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
    filter: LibraryFilter,
    onLinkToSource: ((EditionId, CategoryId?) -> Unit)?,
    standings: Map<SourceInstanceId, SourceStanding>,
    onDialog: (LibraryDialog?) -> Unit,
) {
    val idle = state.activity == null && state.writable
    when (dialog) {
        LibraryDialog.ManageCategories -> ManageCategoriesDialog(state.categories, library, onDialog)
        is LibraryDialog.EditionCategories -> {
            val edition = state.editions.firstOrNull { it.id == dialog.editionId }
                ?.takeIf { it.importedFrom == null || it in state.editionsFor(filter) }
            if (edition != null) {
                EditionCategoriesDialog(edition, state.categories, library) { onDialog(null) }
            } else if (state.categoriesCurrent) {
                SideEffect { onDialog(null) }
            }
        }
        is LibraryDialog.RenameCategory -> {
            val category = state.categories.firstOrNull { it.id == dialog.categoryId }
            if (category == null) SideEffect { onDialog(LibraryDialog.ManageCategories) } else RenameCategoryDialog(category, state.categories, library) { onDialog(LibraryDialog.ManageCategories) }
        }
        is LibraryDialog.ChangeCategory -> CategoryChangeDialog(dialog.categoryId, dialog.delete, library) {
            onDialog(LibraryDialog.ManageCategories)
        }
        LibraryDialog.Outside -> OutsideDialog(state, library, onLinkToSource, standings) { onDialog(null) }
        LibraryDialog.Removed -> RemovedDialog(state, enabled = idle, library) { onDialog(null) }
    }
}

/** Creates categories, and renames, hides, shows and deletes them. */
@Composable
private fun ManageCategoriesDialog(categories: List<LibraryCategory>, library: LocalLibrary, onDialog: (LibraryDialog?) -> Unit) {
    var name by remember { mutableStateOf("") }
    val taken = categories.nameTaken(name)
    val add = {
        if (name.isNotBlank() && !taken) {
            library.createCategory(name)
            name = ""
        }
    }
    AlertDialog(
        onDismissRequest = { onDialog(null) },
        title = { Text("Categories") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Group editions into categories. Editions in a hidden category are left out of All, Favorites and " +
                        "Recently read. Choose a hidden category to see imported titles there. Show hidden categories " +
                        "includes hidden titles in Recently read.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                categories.forEach { category ->
                    CategoryRow(category, library, onDialog)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("New category") },
                        isError = taken,
                        supportingText = if (taken) ({ Text(NAME_TAKEN) }) else null,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { add() }),
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.size(8.dp))
                    TextButton(onClick = add, enabled = name.isNotBlank() && !taken) { Text("Add") }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onDialog(null) }) { Text("Done") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CategoryRow(category: LibraryCategory, library: LocalLibrary, onDialog: (LibraryDialog?) -> Unit) {
    Column {
        Text(category.name, style = MaterialTheme.typography.titleSmall)
        FlowRow(verticalArrangement = Arrangement.Center) {
            Row(
                Modifier
                    .heightIn(min = 48.dp)
                    .toggleable(value = category.hidden, role = Role.Checkbox) { hidden ->
                        if (hidden) library.hideCategory(category.id) else onDialog(LibraryDialog.ChangeCategory(category.id, delete = false))
                    }
                    .semantics { contentDescription = "Hide ${category.name}" }
                    .padding(end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = category.hidden, onCheckedChange = null)
                Spacer(Modifier.size(4.dp))
                Text("Hidden")
            }
            TextButton(
                onClick = { onDialog(LibraryDialog.RenameCategory(category.id)) },
                modifier = Modifier.semantics { contentDescription = "Rename ${category.name}" },
            ) { Text("Rename") }
            TextButton(
                onClick = { onDialog(LibraryDialog.ChangeCategory(category.id, delete = true)) },
                modifier = Modifier.semantics { contentDescription = "Delete ${category.name}" },
            ) { Text("Delete") }
        }
    }
}

@Composable
private fun RenameCategoryDialog(category: LibraryCategory, categories: List<LibraryCategory>, library: LocalLibrary, onDone: () -> Unit) {
    var name by remember(category.id) { mutableStateOf(category.name) }
    val taken = categories.nameTaken(name, except = category.id)
    val focus = remember { FocusRequester() }
    val rename = {
        if (name.isNotBlank() && !taken) {
            library.renameCategory(category.id, name)
            onDone()
        }
    }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Rename category") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Name") },
                isError = taken,
                supportingText = if (taken) ({ Text(NAME_TAKEN) }) else null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { rename() }),
                modifier = Modifier.focusRequester(focus),
            )
            LaunchedEffect(focus) { focus.requestFocus() }
        },
        confirmButton = { TextButton(onClick = rename, enabled = name.isNotBlank() && !taken) { Text("Rename") } },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
    )
}

/** A dialog title that names an edition or category, cut short so a long name leaves room for the dialog. */
@Composable
private fun NamingTitle(text: String) {
    Text(text, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

/** The categories [edition] belongs to, each switched on or off at once. */
@Composable
private fun EditionCategoriesDialog(edition: LibraryEdition, categories: List<LibraryCategory>, library: LocalLibrary, onDone: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDone,
        title = { NamingTitle("Categories for ${edition.label()}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (categories.isEmpty()) {
                    Text(
                        "No categories yet. To create one, open Categories from the Library menu or the top of the library.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                categories.forEach { category ->
                    val member = category.id in edition.categories
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .toggleable(value = member, role = Role.Checkbox) { library.setCategoryMember(edition.id, category.id, it) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = member, onCheckedChange = null)
                        Spacer(Modifier.size(8.dp))
                        Text(if (category.hidden) "${category.name} (hidden)" else category.name)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text("Done") } },
    )
}

/** Editions taken out of the library, which keep their files, access and reading data until restored. */
@Composable
private fun RemovedDialog(state: LibraryState, enabled: Boolean, library: LocalLibrary, onDone: () -> Unit) {
    var reveal by remember { mutableStateOf(false) }
    val visible = state.removed.filterNot { it.importedFrom != null && state.isHidden(it) }
    val removed = if (reveal) state.removed else visible
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Removed from library") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    state.removed.whatIsKept(),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (visible.size != state.removed.size) {
                    Text("${state.removed.size - visible.size} hidden")
                    TextButton(onClick = { reveal = !reveal }) { Text(if (reveal) "Hide titles" else "Show hidden titles") }
                }
                if (state.removed.isEmpty()) Text("Nothing is removed.", style = MaterialTheme.typography.bodyMedium)
                removed.forEach { edition ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(edition.label(), style = MaterialTheme.typography.bodyLarge)
                            Text(
                                if (edition.chapters.size == 1) "1 chapter" else "${edition.chapters.size} chapters",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(
                            onClick = { library.restoreEdition(edition.id) },
                            enabled = enabled,
                            modifier = Modifier.semantics { contentDescription = "Restore ${edition.label()}" },
                        ) { Text("Restore") }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text("Close") } },
    )
}

private const val NAME_TAKEN = "A category with this name already exists."

/**
 * Whether another category than [except] already has [name], ignoring surrounding spaces and the
 * case of ASCII letters, as the library compares names.
 */
private fun List<LibraryCategory>.nameTaken(name: String, except: CategoryId? = null): Boolean {
    val wanted = name.trim().asciiFolded()
    return wanted.isNotEmpty() && any { it.id != except && it.name.asciiFolded() == wanted }
}

private fun String.asciiFolded(): String = map { if (it in 'A'..'Z') it + 32 else it }.joinToString("")

private fun LibraryEdition.label(): String = editionName?.let { "$seriesTitle ($it)" } ?: seriesTitle

private fun LibraryHistoryEntry.editionLabel(): String = editionName?.let { "$seriesTitle ($it)" } ?: seriesTitle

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

private val RepositoriesIcon = ImageVector.Builder("Repositories", 24.dp, 24.dp, 24f, 24f).addPath(
    addPathNodes("M4 5h16v3H4zM4 10.5h16v3H4zM4 16h10v3H4zM17 15h2v2h2v2h-2v2h-2v-2h-2v-2h2z"),
    fill = SolidColor(Color.Black),
).build()
