package app.renkan.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import app.renkan.activation.Extensions
import app.renkan.catalog.SourceRepositories
import app.renkan.library.LocalLibrary
import app.renkan.library.storage.RepositoryId

/**
 * The shared application root that each platform launcher hosts: the library, the chapter open from
 * it, or with [repositories] the extension repositories. With [extensions] their extensions can be installed.
 *
 * [backHandler] lets a platform with a system Back action run the given action while it is enabled.
 */
@Composable
fun RenkanApp(
    library: LocalLibrary? = null,
    darkTheme: Boolean = isSystemInDarkTheme(),
    repositories: SourceRepositories? = null,
    extensions: Extensions? = null,
    backHandler: @Composable (enabled: Boolean, onBack: () -> Unit) -> Unit = { _, _ -> },
) {
    RenkanTheme(darkTheme = darkTheme) {
        val reader = library?.reader?.collectAsState()?.value
        val saved = rememberSaveableStateHolder()
        var showingRepositories by rememberSaveable { mutableStateOf(false) }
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
                    ),
                )
            }
            state.question?.let { QuestionDialog(it) }
        } else if (repositories != null && showingRepositories) {
            saved.SaveableStateProvider("repositories") { Repositories(repositories, extensions, onBack = { showingRepositories = false }, backHandler) }
        } else {
            saved.SaveableStateProvider("library") {
                LibraryScreen(library, onRepositories = if (repositories == null) null else ({ showingRepositories = true }))
            }
        }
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
