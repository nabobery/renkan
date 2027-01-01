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
import androidx.compose.runtime.saveable.mapSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import app.renkan.activation.Extensions
import app.renkan.backup.BackupExports
import app.renkan.backup.BackupPreviews
import app.renkan.backup.BackupState
import app.renkan.backup.BackupWindows
import app.renkan.backup.PreviewStep
import app.renkan.backup.PreviewWork
import app.renkan.backup.RestoreWindow
import app.renkan.backup.ScheduledBackups
import app.renkan.catalog.SourceRepositories
import app.renkan.library.LibraryActivity
import app.renkan.library.LibraryFilter
import app.renkan.library.LibraryPublication
import app.renkan.library.LibraryPublications
import app.renkan.library.LibraryState
import app.renkan.library.Agreement
import app.renkan.library.LocalLibrary
import app.renkan.library.NotificationStatus
import app.renkan.library.SettingsController
import app.renkan.library.SetupState
import app.renkan.library.downloads.Downloads
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.EditionId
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
    val selection = mutableStateOf<EditionSelection?>(null)

    fun validFor(rows: LibraryState): Boolean {
        if (rows.staleListing || rows.shownFilter(filter.value, reveal.value) != filter.value) return false
        val selected = selection.value ?: return true
        return selected.resolve(rows, this) != null
    }
}

private fun visibilitySaver(library: LibraryPublications, window: BackupWindows.Window) = mapSaver(
    save = { visibility: RestoreVisibility ->
        if (!visibility.validFor(library.value)) return@mapSaver emptyMap()
        val filter = when (val chosen = visibility.filter.value) {
            LibraryFilter.All -> "all"
            LibraryFilter.Favorites -> "favorites"
            is LibraryFilter.Category -> if (chosen.chosenHidden) "hidden:${chosen.id.value}" else "category:${chosen.id.value}"
        }
        buildMap {
            put("library", library.instanceId)
            put("window", window.instanceId)
            put("filter", filter)
            put("reveal", visibility.reveal.value)
            visibility.selection.value?.let {
                put("edition", it.id.value)
                put("hidden", it.hidden)
            }
        }
    },
    restore = { saved ->
        if (saved["library"] != library.instanceId || saved["window"] != window.instanceId) return@mapSaver null
        val name = saved["filter"] as? String ?: return@mapSaver null
        val filter = when {
            name == "all" -> LibraryFilter.All
            name == "favorites" -> LibraryFilter.Favorites
            name.startsWith("hidden:") -> LibraryFilter.Category(CategoryId(name.removePrefix("hidden:")), chosenHidden = true)
            name.startsWith("category:") -> LibraryFilter.Category(CategoryId(name.removePrefix("category:")))
            else -> return@mapSaver null
        }
        val reveal = saved["reveal"] as? Boolean ?: return@mapSaver null
        val visibility = RestoreVisibility()
        visibility.filter.value = filter
        visibility.reveal.value = reveal
        (saved["edition"] as? String)?.let { id ->
            val hidden = saved["hidden"] as? Boolean ?: return@mapSaver null
            visibility.selection.value = EditionSelection(EditionId(id), filter, reveal, hidden)
        }
        visibility.takeIf { it.validFor(library.value) }
    },
)

internal class RestoreDisplay(val publication: LibraryPublication?, val visibility: RestoreVisibility)
internal val LocalRestoreDisplay = compositionLocalOf<RestoreDisplay?> { null }

/**
 * The shared application root that each platform launcher hosts: the library, the chapter open from
 * it, or with [repositories] the extension repositories. With [extensions] their extensions can be
 * installed, and with [sources] read from. [shared] is text another app handed over to be searched for
 * there, until [onSharedTaken]. With [backups] a backup file can be looked into, and with [schedule] the library is
 * copied to a folder daily and recovered from one. With [exports] as well, a file for another app can be exported.
 *
 * Supplying [settings] adds Settings under More for this device's download and refresh preferences.
 * [backHandler] lets a platform with a system Back action run the given action while it is enabled.
 * With [libraryQuestions] false, the library's question shows nowhere here, because the host shows it over every screen.
 * [readerWindowOpen] says a chapter is open in a window of its own, as on the desktop, which counts as an open chapter here.
 * A launcher that provides [LocalSetupNotifications] shows the first-run welcome before the library, unless a share, an
 * open chapter, a restore or a picker comes first, as ADR 0037 describes.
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
    libraryQuestions: Boolean = true,
    readerWindowOpen: Boolean = false,
) {
    RenkanTheme(darkTheme = darkTheme) {
        val reader = key(library) { library?.reader?.collectAsState()?.value }
        val saved = rememberSaveableStateHolder()
        val libraryGrid = rememberSaveable { mutableStateOf(false) }
        val storage = library?.downloadStorage
        val paired = backups?.takeUnless { it is RestoreWindow && !it.belongsTo(library) }
        val browse = buildList {
            if (sources != null) add("Sources" to HomeRoute.Sources)
            if (repositories != null) add("Extension repositories" to HomeRoute.Repositories)
        }
        val more = buildList {
            if (settings != null) add("Settings" to HomeRoute.Settings)
            if (downloads != null) add("Download queue" to HomeRoute.Downloads)
            if (storage != null) add("Download storage" to HomeRoute.Storage)
            if (paired != null) add("Check a backup" to HomeRoute.Backup)
            if (schedule != null) add("Backups" to HomeRoute.Backups)
        }
        var route by rememberSaveable(stateSaver = HomeRoute.Saver) { mutableStateOf(HomeRoute.Library) }
        val settingsOwner = remember(route) { settings.takeIf { route == HomeRoute.Settings } }
        val backupOwner = remember(route) { paired.takeIf { route.isBackup } }
        val backupLibrary = remember(route) { library.takeIf { route.isBackup } }
        val available = when (route) {
            HomeRoute.Library -> true
            HomeRoute.History -> library != null
            HomeRoute.Browse -> browse.isNotEmpty()
            HomeRoute.More -> more.isNotEmpty()
            HomeRoute.Downloads, HomeRoute.LibraryDownloads -> downloads != null
            HomeRoute.Storage -> storage != null
            HomeRoute.Settings -> settings != null && settings === settingsOwner
            HomeRoute.Sources, HomeRoute.Search, HomeRoute.LibrarySources, HomeRoute.LibrarySearch -> sources != null
            HomeRoute.Repositories -> repositories != null
            HomeRoute.Backup, HomeRoute.LibraryBackup -> paired != null && paired === backupOwner && library === backupLibrary
            HomeRoute.Backups, HomeRoute.LibraryBackups -> schedule != null
            HomeRoute.Export, HomeRoute.LibraryExport -> schedule != null && exports != null
        }
        val shown = if (available) route else HomeRoute.Library

        var linkStarted by remember(library, sources) { mutableStateOf<PendingSourceLink?>(null) }
        var prefilled by rememberSaveable(sources) { mutableStateOf<String?>(null) }
        fun endLibraryLink(owner: Sources) {
            val started = linkStarted ?: return
            linkStarted = null
            started.agreement.end()
            if (owner.state.value.link === started) owner.cancelLink()
        }
        fun leaveSources(owner: Sources) {
            endLibraryLink(owner)
            owner.pauseSearch()
            owner.browse(null)
        }
        val currentSources by rememberUpdatedState(sources)
        if (sources != null) DisposableEffect(library, sources) {
            onDispose {
                if (route.inSources && currentSources !== sources) leaveSources(sources)
                else endLibraryLink(sources)
            }
        }

        fun switchTo(next: HomeRoute) {
            val previous = route
            if (previous.inSources && !next.inSources && sources != null) leaveSources(sources)
            route = next
            if (previous.isQueue || previous == HomeRoute.Storage) library?.retryListing()
        }
        if (!available) SideEffect { switchTo(HomeRoute.Library) }

        var endingBackup by remember(library, paired) { mutableStateOf<Job?>(null) }
        val showingBackup = shown.isBackup || endingBackup != null
        val active = remember(
            shown, showingBackup, library, reader, sources, repositories, settings, storage, downloads, paired, schedule, exports,
        ) {
            mutableStateOf(true)
        }
        DisposableEffect(active) { onDispose { active.value = false } }
        val current = { active.value && route == shown }
        val window = paired as? RestoreWindow
        var leavingBackup by remember(library, paired) { mutableStateOf(false) }
        val navigate: (HomeRoute) -> Unit = { next ->
            if (current() && !(next.isBackup && window != null && leavingBackup)) switchTo(next)
        }
        val back: () -> Unit = { shown.origin?.let(navigate) }
        val currentWindow by rememberUpdatedState(window)
        if (window != null) DisposableEffect(window) {
            onDispose { window.detachView(replaced = currentWindow !== window) }
        }
        val endings = rememberCoroutineScope()
        val publications = library?.state as? LibraryPublications
        val published = key(library) { publications?.publications?.collectAsState()?.value }
        val lifetime = published?.restoreLifetime
        val visibility = if (publications != null && paired is BackupWindows.Window && lifetime == null) {
            rememberSaveable(library, paired, saver = visibilitySaver(publications, paired)) { RestoreVisibility() }
        } else {
            remember(library, paired, lifetime) { RestoreVisibility() }
        }
        val display = RestoreDisplay(published, visibility)
        var selection by visibility.selection
        if (shown != HomeRoute.Library && selection != null) SideEffect { selection = null }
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
        LaunchedEffect(active) {
            if (reader != null && shown.isBackup) {
                if (window == null) paired?.close()
                back()
            }
        }
        val closeReader: () -> Unit = { if (current()) library?.closeChapter() }
        backHandler(reader != null, closeReader)
        val setup = LocalSetupNotifications.current?.setup
        val setupOpen = setup != null && key(setup) { setup.state.collectAsState().value } != SetupState.Bypassed
        // Setting setup aside lasts for the launch, so these are only followed until then.
        val libraryWork = if (setupOpen) key(library) { library?.state?.collectAsState()?.value } else null
        val backupWork = if (setupOpen) key(paired) { paired?.state?.collectAsState()?.value } else null
        SetupGate(
            setup,
            shared = shared.takeIf { sources != null },
            readerOpen = reader != null || readerWindowOpen,
            restoring = showingBackup || leavingBackup || libraryWork?.updatingRestore == true || libraryWork?.savingImport == true,
            picking = libraryWork?.activity in FOREGROUND_ACTIVITIES || (backupWork as? BackupState.Working)?.step == PreviewStep.Choosing,
            backHandler = backHandler,
            // A launch starts at the library, so any other screen was restored from one that already set setup aside.
            awayFromLibrary = shown != HomeRoute.Library,
        ) {
            if (library != null && reader != null) {
                val state = library.state.collectAsState().value
                selection?.let { selected ->
                    if (selected.resolve(state, visibility) == null && !state.updatingPrivacy) SideEffect { selection = null }
                }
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
                            fromSource = state.editionOf(reader.chapterId)?.fromSource == true,
                            readsSources = state.readsSources,
                            onUseNewPages = { library.useNewPages(reader.chapterId) },
                            onDownloadAgain = { library.downloadAgain(reader.chapterId) },
                            downloadingAgain = state.downloadAgain?.takeIf { it.chapterId == reader.chapterId }?.pending == true,
                            downloadAgainOutcome = state.downloadAgain?.takeIf { it.chapterId == reader.chapterId }?.outcome,
                        ),
                    )
                }
                if (libraryQuestions) state.question?.let { QuestionDialog(it) }
            } else if (library != null && storage != null && shown == HomeRoute.Storage) {
                backHandler(true, back)
                key(storage) { DownloadStorageScreen(storage, readsSources = library.state.collectAsState().value.readsSources, onBack = back) }
            } else if (paired != null && showingBackup) {
                key(paired, library, visit) {
                    backHandler(true, leaveBackup)
                    BackupScreen(
                        paired, leaveBackup,
                        isLeaving = { leavingBackup || endingBackup != null },
                        library = if (window == null) null else library,
                        visit = visit,
                        backLabel = if (shown == HomeRoute.Backup || shown == HomeRoute.More) "Back to More" else "Back to library",
                    )
                }
            } else if (settings != null && shown == HomeRoute.Settings) {
                backHandler(true, back)
                key(settings) {
                    SettingsScreen(
                        settings, onBack = back,
                        notificationStatus = notificationStatus?.collectAsState()?.value ?: NotificationStatus.NotApplicable,
                        onOpenNotificationSettings = onOpenNotificationSettings,
                    )
                }
            } else if (exports != null && (shown == HomeRoute.Export || shown == HomeRoute.LibraryExport)) {
                backHandler(true, back)
                key(exports) { BackupExportScreen(exports, onBack = back) }
            } else if (schedule != null && (shown == HomeRoute.Backups || shown == HomeRoute.LibraryBackups)) {
                backHandler(true, back)
                key(schedule) {
                    val fromLibrary = shown == HomeRoute.LibraryBackups
                    ScheduledBackupsScreen(
                        schedule, onBack = back,
                        backLabel = if (fromLibrary) "Back to library" else "Back to More",
                        onExport = exports?.let { { navigate(if (fromLibrary) HomeRoute.LibraryExport else HomeRoute.Export) } },
                    )
                }
            } else if (downloads != null && shown.isQueue) {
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
                        sources, shown, prefilled, { prefilled = null },
                        isCurrent = current, navigate = navigate, onBack = back, backHandler = backHandler,
                    )
                }
            } else {
                backHandler(shown != HomeRoute.Library, back)
                HomeScreen(shown, history = library != null, browse, more, navigate) {
                    saved.SaveableStateProvider("library") {
                        CompositionLocalProvider(LocalRestoreDisplay provides display) {
                            key(library, paired, lifetime) {
                                LibraryScreen(
                                    library,
                                    grid = libraryGrid,
                                    selection = selection,
                                    onSelection = { selection = it },
                                    downloads = downloads,
                                    onDownloads = { navigate(HomeRoute.LibraryDownloads) },
                                    historyOnly = shown == HomeRoute.History,
                                    backHandler = backHandler,
                                    onLinkToSource = if (sources == null) null else ({ editionId, hiddenCategory ->
                                        val listingVersion = published?.rows?.listingVersion ?: 0L
                                        if (current() && listingVersion > 0) {
                                            val started = PendingSourceLink(editionId, hiddenCategory, listingVersion, Agreement())
                                            linkStarted = started
                                            navigate(HomeRoute.LibrarySources)
                                            sources.linkToSource(started)
                                        }
                                    }),
                                    onRefresh = sources?.let { it::refresh },
                                    onCheckBackup = paired?.let { { navigate(HomeRoute.LibraryBackup) } },
                                    onScheduledBackups = schedule?.let { { navigate(HomeRoute.LibraryBackups) } },
                                    backupNotice = schedule?.state?.collectAsState()?.value?.notice,
                                    sources = sources?.state?.collectAsState()?.value?.sources.orEmpty().associate { it.id to it.standing },
                                    showQuestion = libraryQuestions,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Adding, relinking or linking the person started, which sets setup aside while it runs, whether or not a picker is open. */
private val FOREGROUND_ACTIVITIES = setOf(LibraryActivity.Adding, LibraryActivity.Relinking, LibraryActivity.Linking)

/** The sources, a search of all of them, what the one being browsed lists, or the chapters of a title chosen there. */
@Composable
private fun Sources(
    sources: Sources,
    route: HomeRoute,
    prefilled: String?,
    onPrefilledTaken: () -> Unit,
    isCurrent: () -> Boolean,
    navigate: (HomeRoute) -> Unit,
    onBack: () -> Unit,
    backHandler: @Composable (enabled: Boolean, onBack: () -> Unit) -> Unit,
) {
    val saved = rememberSaveableStateHolder()
    val searching = route == HomeRoute.Search || route == HomeRoute.LibrarySearch
    val fromLibrary = route == HomeRoute.LibrarySources || route == HomeRoute.LibrarySearch
    val state = key(sources) { sources.state.collectAsState().value }
    val browsing = state.browsing
    val opened = browsing?.opened
    // A visit that ends, also when its source asks as another account, takes what was typed and scrolled with it.
    val visit = browsing?.let { "browse:${it.source.value}:${it.visit}" }
    var browsed by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(sources, visit, saved) {
        // What was typed for a source ends with browsing it, however that ended, but not with opening a title or chapter.
        if (browsed != visit) browsed?.let { saved.removeState(it) }
        browsed = visit
    }
    val leave: () -> Unit = {
        if (isCurrent()) when {
            // The link ends where it started, so nothing it agreed to outlives the flow.
            state.linkSourceSelection != null -> navigate(HomeRoute.Library)
            opened != null -> sources.open(null, checkNotNull(browsing).visit)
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
        browsing != null -> saved.SaveableStateProvider(checkNotNull(visit)) { SourceBrowseScreen(browsing, state, sources, leave, backHandler) }
        searching -> saved.SaveableStateProvider("search") { SourceSearchScreen(sources.found.collectAsState().value, state, sources, leave, prefilled, onPrefilledTaken) }
        else -> saved.SaveableStateProvider("list") {
            SourcesScreen(
                state, sources, leave,
                backLabel = if (fromLibrary) "Back to library" else "Back to Browse",
                onSearch = {
                    if (isCurrent()) {
                        sources.resumeSearch()
                        navigate(if (fromLibrary) HomeRoute.LibrarySearch else HomeRoute.Search)
                    }
                },
            )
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
    val state = key(repositories) { repositories.state.collectAsState().value }
    val open = chosen?.let(::RepositoryId)?.takeIf { id -> !state.loaded || state.repositories.any { it.id == id } }
    LaunchedEffect(repositories, open) { repositories.open(open) }
    backHandler(true) { if (open != null) chosen = null else onBack() }
    if (open != null) {
        saved.SaveableStateProvider(open.value) { RepositoryCatalogScreen(open, repositories, onBack = { chosen = null }, extensions = extensions) }
    } else {
        saved.SaveableStateProvider("list") { RepositoriesScreen(repositories, onBack, onOpen = { chosen = it.value }, extensions = extensions) }
    }
}
