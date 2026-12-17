package app.renkan.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import app.renkan.activation.Extensions
import app.renkan.backup.BackupPreviews
import app.renkan.catalog.SourceRepositories
import app.renkan.library.LocalLibrary
import app.renkan.library.storage.RepositoryId
import app.renkan.source.Sources

/**
 * The shared application root that each platform launcher hosts: the library, the chapter open from
 * it, or with [repositories] the extension repositories. With [extensions] their extensions can be
 * installed, and with [sources] read from. [shared] is text another app handed over to be searched for
 * there, until [onSharedTaken]. With [backups] a backup file can be looked into.
 *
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
    backHandler: @Composable (enabled: Boolean, onBack: () -> Unit) -> Unit = { _, _ -> },
) {
    RenkanTheme(darkTheme = darkTheme) {
        val reader = library?.reader?.collectAsState()?.value
        val saved = rememberSaveableStateHolder()
        var showingRepositories by rememberSaveable { mutableStateOf(false) }
        var showingSources by rememberSaveable { mutableStateOf(false) }
        var checkingBackup by rememberSaveable { mutableStateOf(false) }
        var leavingBackup by remember { mutableStateOf(false) }
        val leaveBackup = {
            backups?.close()
            checkingBackup = false
        }
        var searching by rememberSaveable { mutableStateOf(false) }
        var prefilled by rememberSaveable { mutableStateOf<String?>(null) }
        LaunchedEffect(sources, shared) {
            if (sources == null || shared == null) return@LaunchedEffect
            library?.closeChapter()
            leavingBackup = true
            try {
                backups?.current()?.end()
            } finally {
                leavingBackup = false
            }
            checkingBackup = false
            sources.browse(null)
            sources.search("")
            sources.resumeSearch()
            showingRepositories = false
            showingSources = true
            searching = true
            // Another app sent it, so nothing is asked until the person does.
            prefilled = shared
            onSharedTaken()
        }
        // A chapter asked for earlier can open now. It reads nothing until the backup chosen before it is gone.
        LaunchedEffect(reader != null) { if (reader != null && checkingBackup) leaveBackup() }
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
                    ),
                )
            }
            state.question?.let { QuestionDialog(it) }
        } else if (backups != null && checkingBackup) {
            backHandler(true, leaveBackup)
            BackupScreen(backups, leaveBackup, isLeaving = { leavingBackup })
        } else if (repositories != null && showingRepositories) {
            saved.SaveableStateProvider("repositories") { Repositories(repositories, extensions, onBack = { showingRepositories = false }, backHandler) }
        } else if (sources != null && showingSources) {
            saved.SaveableStateProvider("sources") { Sources(sources, searching, { searching = it }, prefilled, { prefilled = null }, onBack = { showingSources = false }, backHandler) }
        } else {
            saved.SaveableStateProvider("library") {
                LibraryScreen(
                    library,
                    onRepositories = if (repositories == null) null else ({ showingRepositories = true }),
                    onSources = if (sources == null) null else ({ showingSources = true }),
                    onRefresh = sources?.let { it::refresh },
                    onCheckBackup = if (backups == null) null else ({ checkingBackup = true }),
                    sources = sources?.state?.collectAsState()?.value?.sources.orEmpty().associate { it.id to it.standing },
                )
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
