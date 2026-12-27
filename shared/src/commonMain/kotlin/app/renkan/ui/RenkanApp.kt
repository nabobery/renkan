package app.renkan.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import app.renkan.activation.Extensions
import app.renkan.backup.BackupExports
import app.renkan.backup.BackupPreviews
import app.renkan.backup.PreviewWork
import app.renkan.backup.RestoreWindow
import app.renkan.backup.ScheduledBackups
import app.renkan.catalog.SourceRepositories
import app.renkan.library.LibraryFilter
import app.renkan.library.LibraryPublications
import app.renkan.library.Agreement
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.NotificationStatus
import app.renkan.library.SettingsController
import app.renkan.library.downloads.Downloads
import app.renkan.library.storage.RepositoryId
import app.renkan.source.LinkSourceSelection
import app.renkan.source.PendingSourceLink
import app.renkan.source.Sources
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal class RestoreVisibility {
    val filter = mutableStateOf<LibraryFilter>(LibraryFilter.All)
    val reveal = mutableStateOf(false)
}

internal class RestoreDisplay(val rows: LibraryState, val visibility: RestoreVisibility)
internal val LocalRestoreDisplay = compositionLocalOf<RestoreDisplay?> { null }

/**
 * The shared application root that each platform launcher hosts: the library, the chapter open from
 * it, or with [repositories] the extension repositories. With [extensions] their extensions can be
 * installed, and with [sources] read from. [shared] is text another app handed over to be searched for
 * there, until [onSharedTaken]. With [backups] a backup file can be looked into, and with [schedule] the library is
 * copied to a folder daily and recovered from one. With [exports] as well, a file for another app can be exported.
 *
 * Supplying [settings] adds Settings to the library menu for this device's download and refresh preferences.
 * [backHandler] lets a platform with a system Back action run the given action while it is enabled.
 */
@Composable
fun RenkanApp(
    library: LocalLibrary? = null,
    darkTheme: Boolean = isSystemInDarkTheme(),
    repositories: SourceRepositories? = null,
    extensions: Extensions? = null,
    sources: Sources? = null,
    shared: String? = null,
    onSharedTaken: () -> Unit = {},
    backups: BackupPreviews? = null,
    schedule: ScheduledBackups? = null,
    exports: BackupExports? = null,
    settings: SettingsController? = null,
    downloads: Downloads? = null,
    notificationStatus: StateFlow<NotificationStatus>? = null,
    onOpenNotificationSettings: () -> Unit = {},
    backHandler: @Composable (enabled: Boolean, onBack: () -> Unit) -> Unit = { _, _ -> },
) {
    RenkanTheme(darkTheme = darkTheme) {
        val reader = key(library) { library?.reader?.collectAsState()?.value }
        val saved = rememberSaveableStateHolder()
        var showingDownloads by rememberSaveable { mutableStateOf(false) }
        var showingRepositories by rememberSaveable { mutableStateOf(false) }
        var showingSources by rememberSaveable { mutableStateOf(false) }
        val storage = library?.downloadStorage
        var showingStorage by rememberSaveable { mutableStateOf(false) }
        var showingSettings by rememberSaveable(settings) { mutableStateOf(false) }
        var showingSchedule by rememberSaveable { mutableStateOf(false) }
        var showingExport by rememberSaveable { mutableStateOf(false) }
        val paired = backups?.takeUnless { it is RestoreWindow && !it.belongsTo(library) }
        val window = paired as? RestoreWindow
        val currentWindow by rememberUpdatedState(window)
        if (window != null) DisposableEffect(window) {
            onDispose { window.detachView(replaced = currentWindow !== window) }
        }
        var checkingBackup by rememberSaveable(library, paired) { mutableStateOf(false) }
        var leavingBackup by remember(library, paired) { mutableStateOf(false) }
        var endingBackup by remember(library, paired) { mutableStateOf(false) }
        val endings = rememberCoroutineScope()
        val showingBackup = checkingBackup || endingBackup
        val published = key(library) { (library?.state as? LibraryPublications)?.publications?.collectAsState()?.value }
        val display = published?.restoreLifetime?.let { lifetime ->
            val visibility = remember(library, window, lifetime) { RestoreVisibility() }
            RestoreDisplay(published.rows, visibility)
        }
        val visit = if (showingBackup && reader == null && window != null) remember(window) { window.visit() } else null
        if (visit != null) DisposableEffect(visit) { onDispose { visit.leave() } }
        val frame = key(visit) { if (visit != null) window?.frame?.collectAsState()?.value else null }
        fun leaveBackupAfter(work: PreviewWork?) {
            checkingBackup = false
            if (work == null) return
            endingBackup = true
            // Undispatched, so the work is told to end before this returns and leaving is immediate when none is left.
            endings.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    work.end()
                } finally {
                    endingBackup = false
                }
            }
        }
        val leaveBackup = {
            if (window == null) {
                if (!endingBackup) leaveBackupAfter(paired?.current())
            } else if (frame != null) {
                visit?.back(frame)?.let { leaveBackupAfter(it.cleanup) }
            }
        }
        // The link being set up, which ends when the person cancels or leaves the flow.
        var linkStarted by remember(library) { mutableStateOf<PendingSourceLink?>(null) }
        DisposableEffect(sources, linkStarted) {
            val started = linkStarted
            onDispose {
                if (started != null && sources != null && sources.state.value.link === started) sources.cancelLink()
                started?.agreement?.end()
            }
        }
        var searching by rememberSaveable { mutableStateOf(false) }
        var prefilled by rememberSaveable { mutableStateOf<String?>(null) }
        LaunchedEffect(sources, shared, library, paired) {
            if (sources == null || shared == null) return@LaunchedEffect
            visit?.leave()
            leavingBackup = true
            library?.closeChapter()
            try {
                paired?.current()?.end()
            } finally {
                leavingBackup = false
            }
            checkingBackup = false
            sources.browse(null)
            sources.search("")
            sources.resumeSearch()
            showingDownloads = false
            showingStorage = false
            showingRepositories = false
            showingSettings = false
            showingSchedule = false
            showingExport = false
            showingSources = true
            searching = true
            // Another app sent it, so nothing is asked until the person does.
            prefilled = shared
            onSharedTaken()
        }
        // A chapter asked for earlier can open now. It reads nothing until the backup chosen before it is gone.
        LaunchedEffect(library, paired, reader != null) {
            if (reader != null && checkingBackup) {
                if (window == null) paired?.close()
                checkingBackup = false
            }
        }
        backHandler(reader != null) { library?.closeChapter() }
        if (library != null && reader != null) {
            val state = library.state.collectAsState().value
            // A chapter opened in place of another starts afresh: its view size, input and keyboard focus belong to it.
            key(reader) {
                ReaderScreen(
                    reader,
                    onBack = library::closeChapter,
                    library = ReaderLibraryActions(
                        activity = state.activity,
                        enabled = state.canStartAction,
                        onRescan = library::rescan,
                        onRelink = { library.relink(reader.chapterId) },
                        onCancel = library::cancel,
                        onPreviousChapter = state.adjacentChapter(reader.chapterId, forward = false)?.let { { library.openAdjacentChapter(reader.chapterId, forward = false) } },
                        onNextChapter = state.adjacentChapter(reader.chapterId, forward = true)?.let { { library.openAdjacentChapter(reader.chapterId, forward = true) } },
                        questionOpen = state.question != null,
                        onUseNewPages = { library.useNewPages(reader.chapterId) },
                        onDownloadAgain = { library.downloadAgain(reader.chapterId) },
                        downloadingAgain = state.downloadAgain?.takeIf { it.chapterId == reader.chapterId }?.pending == true,
                        downloadAgainOutcome = state.downloadAgain?.takeIf { it.chapterId == reader.chapterId }?.outcome,
                    ),
                )
            }
            state.question?.let { QuestionDialog(it) }
        } else if (storage != null && showingStorage) {
            val leaveStorage: () -> Unit = {
                showingStorage = false
                library.retryListing()
            }
            backHandler(true, leaveStorage)
            key(storage) { DownloadStorageScreen(storage, onBack = leaveStorage) }
        } else if (paired != null && showingBackup) {
            key(paired, library, visit) {
                backHandler(true, leaveBackup)
                BackupScreen(
                    paired, leaveBackup,
                    isLeaving = { leavingBackup || endingBackup },
                    library = if (window == null) null else library,
                    visit = visit,
                )
            }
        } else if (settings != null && showingSettings) {
            backHandler(true) { showingSettings = false }
            key(settings) { SettingsScreen(settings, onBack = { showingSettings = false }) }
        } else if (schedule != null && showingSchedule && exports != null && showingExport) {
            backHandler(true) { showingExport = false }
            BackupExportScreen(exports, onBack = { showingExport = false })
        } else if (schedule != null && showingSchedule) {
            backHandler(true) { showingSchedule = false }
            ScheduledBackupsScreen(schedule, onBack = { showingSchedule = false }, onExport = exports?.let { { showingExport = true } })
        } else if (downloads != null && showingDownloads) {
            val leaveDownloads: () -> Unit = {
                showingDownloads = false
                library?.retryListing()
            }
            backHandler(true, leaveDownloads)
            key(downloads) {
                DownloadQueueScreen(
                    downloads, onBack = leaveDownloads,
                    notificationStatus = notificationStatus?.collectAsState()?.value ?: NotificationStatus.NotApplicable,
                    onOpenNotificationSettings = onOpenNotificationSettings,
                )
            }
        } else if (repositories != null && showingRepositories) {
            saved.SaveableStateProvider("repositories") { Repositories(repositories, extensions, onBack = { showingRepositories = false }, backHandler) }
        } else if (sources != null && showingSources) {
            saved.SaveableStateProvider("sources") {
                Sources(
                    sources, searching, { searching = it }, prefilled, { prefilled = null },
                    onBack = {
                        if (sources.state.value.link != null) sources.cancelLink()
                        showingSources = false
                        linkStarted = null
                    },
                    backHandler,
                )
            }
        } else {
            saved.SaveableStateProvider("library") {
                CompositionLocalProvider(LocalRestoreDisplay provides display) {
                    key(library, display?.visibility) {
                        LibraryScreen(
                            library,
                            downloads = downloads,
                            onDownloads = { showingDownloads = true },
                            backHandler = backHandler,
                            onRepositories = if (repositories == null) null else ({ showingRepositories = true }),
                            onSources = if (sources == null) null else ({ showingSources = true }),
                            onLinkToSource = if (sources == null) null else ({ editionId, hiddenCategory ->
                                val listingVersion = published?.rows?.listingVersion ?: 0L
                                if (listingVersion > 0) {
                                    val started = PendingSourceLink(editionId, hiddenCategory, listingVersion, Agreement())
                                    linkStarted = started
                                    showingSources = true
                                    sources.linkToSource(started)
                                }
                            }),
                            onRefresh = sources?.let { it::refresh },
                            onCheckBackup = if (paired == null) null else ({ if (window == null || !leavingBackup) checkingBackup = true }),
                            onDownloadStorage = storage?.let { { showingStorage = true } },
                            onSettings = if (settings == null) null else ({ showingSettings = true }),
                            onScheduledBackups = if (schedule == null) null else ({ showingSchedule = true }),
                            backupNotice = schedule?.state?.collectAsState()?.value?.notice,
                            sources = sources?.state?.collectAsState()?.value?.sources.orEmpty().associate { it.id to it.standing },
                        )
                    }
                }
            }
        }
    }
}

/** The sources, a search of all of them, what the one being browsed lists, or the chapters of a title chosen there. */
@Composable
private fun Sources(
    sources: Sources,
    searching: Boolean,
    onSearching: (Boolean) -> Unit,
    prefilled: String?,
    onPrefilledTaken: () -> Unit,
    onBack: () -> Unit,
    backHandler: @Composable (enabled: Boolean, onBack: () -> Unit) -> Unit,
) {
    val saved = rememberSaveableStateHolder()
    val state = sources.state.collectAsState().value
    val browsing = state.browsing
    val opened = browsing?.opened
    val source = browsing?.source?.value
    var browsed by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(source) {
        // What was typed for a source ends with browsing it, however that ended, but not with opening a title or chapter.
        if (browsed != source) browsed?.let { saved.removeState("browse:$it") }
        browsed = source
    }
    val leave = {
        when {
            // The link ends where it started, so nothing it agreed to outlives the flow.
            state.linkSourceSelection != null -> onBack()
            opened != null -> sources.open(null)
            browsing != null -> sources.browse(null)
            searching -> {
                sources.pauseSearch()
                onSearching(false)
            }
            else -> onBack()
        }
    }
    backHandler(true, leave)
    when {
        opened != null -> SourceTitleScreen(opened, state, sources, leave)
        browsing != null -> saved.SaveableStateProvider("browse:${browsing.source.value}") { SourceBrowseScreen(browsing, state, sources, leave, backHandler) }
        searching -> saved.SaveableStateProvider("search") { SourceSearchScreen(sources.found.collectAsState().value, state, sources, leave, prefilled, onPrefilledTaken) }
        else -> saved.SaveableStateProvider("list") { SourcesScreen(state, sources, leave, onSearch = { sources.resumeSearch(); onSearching(true) }) }
    }
    val link = state.link
    if (link != null && state.linkSourceSelection != null) {
        val title = state.browsing?.opened?.let { it.title.title.ifBlank { it.title.key } }
        // The collection's first link picks its source; every later link uses the same one.
        LinkSourceChooser(
            title ?: "this title",
            state.sources,
            checking = state.linkSourceSelection == LinkSourceSelection.Checking,
            onChoose = sources::chooseLinkSource,
            onCancel = onBack,
        )
    }
}

/** The repositories, or the catalog of the one chosen from them until it is removed. */
@Composable
private fun Repositories(
    repositories: SourceRepositories,
    extensions: Extensions?,
    onBack: () -> Unit,
    backHandler: @Composable (enabled: Boolean, onBack: () -> Unit) -> Unit,
) {
    val saved = rememberSaveableStateHolder()
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val state = repositories.state.collectAsState().value
    val open = chosen?.let(::RepositoryId)?.takeIf { id -> !state.loaded || state.repositories.any { it.id == id } }
    LaunchedEffect(repositories, open) { repositories.open(open) }
    backHandler(true) { if (open != null) chosen = null else onBack() }
    if (open != null) {
        saved.SaveableStateProvider(open.value) { RepositoryCatalogScreen(open, repositories, onBack = { chosen = null }, extensions = extensions) }
    } else {
        saved.SaveableStateProvider("list") { RepositoriesScreen(repositories, onBack, onOpen = { chosen = it.value }, extensions = extensions) }
    }
}
