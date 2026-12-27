package app.renkan.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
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
        val storage = library?.downloadStorage
        val paired = backups?.takeUnless { it is RestoreWindow && !it.belongsTo(library) }
        var route by rememberSaveable(stateSaver = HomeRoute.Saver) { mutableStateOf(HomeRoute.Library) }
        val settingsOwner = remember(route) { settings.takeIf { route == HomeRoute.Settings } }
        val backupOwner = remember(route) { paired.takeIf { route == HomeRoute.Backup } }
        val backupLibrary = remember(route) { library.takeIf { route == HomeRoute.Backup } }
        val available = when (route) {
            HomeRoute.Library -> true
            HomeRoute.Downloads -> downloads != null
            HomeRoute.Storage -> storage != null
            HomeRoute.Settings -> settings != null && settings === settingsOwner
            HomeRoute.Sources, HomeRoute.Search -> sources != null
            HomeRoute.Repositories -> repositories != null
            HomeRoute.Backup -> paired != null && paired === backupOwner && library === backupLibrary
            HomeRoute.Backups -> schedule != null
            HomeRoute.Export -> schedule != null && exports != null
        }
        val shown = if (available) route else HomeRoute.Library

        var linkStarted by remember(library, sources) { mutableStateOf<PendingSourceLink?>(null) }
        var prefilled by rememberSaveable(sources) { mutableStateOf<String?>(null) }
        fun leaveSources(owner: Sources) {
            val pending = owner.state.value.link
            linkStarted?.agreement?.end()
            linkStarted = null
            if (pending != null) owner.cancelLink()
            pending?.agreement?.end()
            owner.pauseSearch()
            owner.browse(null)
        }
        val currentSources by rememberUpdatedState(sources)
        if (sources != null) DisposableEffect(library, sources) {
            onDispose {
                if (route.inSources && currentSources !== sources) {
                    leaveSources(sources)
                } else {
                    val started = linkStarted
                    if (started != null && sources.state.value.link === started) sources.cancelLink()
                    started?.agreement?.end()
                }
            }
        }

        fun switchTo(next: HomeRoute) {
            val previous = route
            if (previous.inSources && !next.inSources && sources != null) leaveSources(sources)
            route = next
            if (previous == HomeRoute.Downloads || previous == HomeRoute.Storage) library?.retryListing()
        }
        if (!available) SideEffect { switchTo(HomeRoute.Library) }

        var endingBackup by remember(library, paired) { mutableStateOf<Job?>(null) }
        val showingBackup = shown == HomeRoute.Backup || endingBackup != null
        val active = remember(
            shown, showingBackup, library, reader, sources, repositories, settings, storage, downloads, paired, schedule, exports,
        ) {
            mutableStateOf(true)
        }
        DisposableEffect(active) { onDispose { active.value = false } }
        val current = { active.value && route == shown }
        val navigate: (HomeRoute) -> Unit = { next -> if (current()) switchTo(next) }
        val back: () -> Unit = { shown.origin?.let(navigate) }
        val window = paired as? RestoreWindow
        val currentWindow by rememberUpdatedState(window)
        if (window != null) DisposableEffect(window) {
            onDispose { window.detachView(replaced = currentWindow !== window) }
        }
        var leavingBackup by remember(library, paired) { mutableStateOf(false) }
        val endings = rememberCoroutineScope()
        val published = key(library) { (library?.state as? LibraryPublications)?.publications?.collectAsState()?.value }
        val display = published?.restoreLifetime?.let { lifetime ->
            val visibility = remember(library, window, lifetime) { RestoreVisibility() }
            RestoreDisplay(published.rows, visibility)
        }
        val visit = if (showingBackup && reader == null && window != null) remember(window) { window.visit() } else null
        if (visit != null) DisposableEffect(visit) { onDispose { visit.leave() } }
        val frame = key(visit) { if (visit != null) window?.frame?.collectAsState()?.value else null }
        fun leaveBackupAfter(work: PreviewWork?) {
            back()
            if (work == null) return
            endingBackup = endings.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    work.end()
                } finally {
                    endingBackup = null
                }
            }.takeUnless { it.isCompleted }
        }
        val leaveBackup: () -> Unit = {
            if (current() && !leavingBackup && endingBackup == null) {
                if (window == null) leaveBackupAfter(paired?.current())
                else if (frame != null) visit?.back(frame)?.let { leaveBackupAfter(it.cleanup) }
            }
        }

        val takeShared by rememberUpdatedState(onSharedTaken)
        LaunchedEffect(sources, shared, library, paired) {
            if (sources == null || shared == null) return@LaunchedEffect
            visit?.leave()
            leavingBackup = true
            library?.closeChapter()
            try {
                val cleanup = endingBackup
                if (cleanup != null) cleanup.join() else paired?.current()?.end()
                ensureActive()
            } finally {
                leavingBackup = false
            }
            if (route.inSources) leaveSources(sources) else sources.browse(null)
            sources.search("")
            sources.resumeSearch()
            switchTo(HomeRoute.Search)
            // Another app sent it, so nothing is asked until the person does.
            prefilled = shared
            takeShared()
        }
        // A chapter asked for earlier can open now. It reads nothing until the backup chosen before it is gone.
        LaunchedEffect(library, paired, reader, shown) {
            if (reader != null && shown == HomeRoute.Backup) {
                if (window == null) paired?.close()
                back()
            }
        }
        val closeReader: () -> Unit = { if (current()) library?.closeChapter() }
        backHandler(reader != null, closeReader)
        if (library != null && reader != null) {
            val state = library.state.collectAsState().value
            // A chapter opened in place of another starts afresh: its view size, input and keyboard focus belong to it.
            key(reader) {
                ReaderScreen(
                    reader,
                    onBack = closeReader,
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
        } else if (storage != null && shown == HomeRoute.Storage) {
            backHandler(true, back)
            key(storage) { DownloadStorageScreen(storage, onBack = back) }
        } else if (paired != null && showingBackup) {
            key(paired, library, visit) {
                backHandler(true, leaveBackup)
                BackupScreen(
                    paired, leaveBackup,
                    isLeaving = { leavingBackup || endingBackup != null },
                    library = if (window == null) null else library,
                    visit = visit,
                )
            }
        } else if (settings != null && shown == HomeRoute.Settings) {
            backHandler(true, back)
            key(settings) { SettingsScreen(settings, onBack = back) }
        } else if (exports != null && shown == HomeRoute.Export) {
            backHandler(true, back)
            key(exports) { BackupExportScreen(exports, onBack = back) }
        } else if (schedule != null && shown == HomeRoute.Backups) {
            backHandler(true, back)
            key(schedule) {
                ScheduledBackupsScreen(schedule, onBack = back, onExport = exports?.let { { navigate(HomeRoute.Export) } })
            }
        } else if (downloads != null && shown == HomeRoute.Downloads) {
            backHandler(true, back)
            key(downloads) {
                DownloadQueueScreen(
                    downloads, onBack = back,
                    notificationStatus = notificationStatus?.collectAsState()?.value ?: NotificationStatus.NotApplicable,
                    onOpenNotificationSettings = onOpenNotificationSettings,
                )
            }
        } else if (repositories != null && shown == HomeRoute.Repositories) {
            saved.SaveableStateProvider("repositories") { Repositories(repositories, extensions, onBack = back, backHandler) }
        } else if (sources != null && shown.inSources) {
            saved.SaveableStateProvider("sources") {
                Sources(
                    sources, shown == HomeRoute.Search, prefilled, { prefilled = null },
                    isCurrent = current, navigate = navigate, onBack = back, backHandler = backHandler,
                )
            }
        } else {
            saved.SaveableStateProvider("library") {
                CompositionLocalProvider(LocalRestoreDisplay provides display) {
                    key(library, display?.visibility) {
                        LibraryScreen(
                            library,
                            downloads = downloads,
                            onDownloads = { navigate(HomeRoute.Downloads) },
                            backHandler = backHandler,
                            onRepositories = if (repositories == null) null else ({ navigate(HomeRoute.Repositories) }),
                            onSources = if (sources == null) null else ({ navigate(HomeRoute.Sources) }),
                            onLinkToSource = if (sources == null) null else ({ editionId, hiddenCategory ->
                                val listingVersion = published?.rows?.listingVersion ?: 0L
                                if (current() && listingVersion > 0) {
                                    val started = PendingSourceLink(editionId, hiddenCategory, listingVersion, Agreement())
                                    linkStarted = started
                                    navigate(HomeRoute.Sources)
                                    sources.linkToSource(started)
                                }
                            }),
                            onRefresh = sources?.let { it::refresh },
                            onCheckBackup = if (paired == null) null else ({ if (window == null || !leavingBackup) navigate(HomeRoute.Backup) }),
                            onDownloadStorage = storage?.let { { navigate(HomeRoute.Storage) } },
                            onSettings = if (settings == null) null else ({ navigate(HomeRoute.Settings) }),
                            onScheduledBackups = if (schedule == null) null else ({ navigate(HomeRoute.Backups) }),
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
    prefilled: String?,
    onPrefilledTaken: () -> Unit,
    isCurrent: () -> Boolean,
    navigate: (HomeRoute) -> Unit,
    onBack: () -> Unit,
    backHandler: @Composable (enabled: Boolean, onBack: () -> Unit) -> Unit,
) {
    val saved = rememberSaveableStateHolder()
    val state = sources.state.collectAsState().value
    val browsing = state.browsing
    val opened = browsing?.opened
    val source = browsing?.source?.value
    var browsed by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(sources, source, saved) {
        // What was typed for a source ends with browsing it, however that ended, but not with opening a title or chapter.
        if (browsed != source) browsed?.let { saved.removeState("browse:$it") }
        browsed = source
    }
    val leave: () -> Unit = {
        if (isCurrent()) when {
            // The link ends where it started, so nothing it agreed to outlives the flow.
            state.linkSourceSelection != null -> navigate(HomeRoute.Library)
            opened != null -> sources.open(null)
            browsing != null -> sources.browse(null)
            searching -> {
                sources.pauseSearch()
                onBack()
            }
            else -> onBack()
        }
    }
    backHandler(true, leave)
    when {
        opened != null -> SourceTitleScreen(opened, state, sources, leave)
        browsing != null -> saved.SaveableStateProvider("browse:${browsing.source.value}") { SourceBrowseScreen(browsing, state, sources, leave, backHandler) }
        searching -> saved.SaveableStateProvider("search") { SourceSearchScreen(sources.found.collectAsState().value, state, sources, leave, prefilled, onPrefilledTaken) }
        else -> saved.SaveableStateProvider("list") {
            SourcesScreen(state, sources, leave, onSearch = {
                if (isCurrent()) {
                    sources.resumeSearch()
                    navigate(HomeRoute.Search)
                }
            })
        }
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
            onCancel = leave,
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
