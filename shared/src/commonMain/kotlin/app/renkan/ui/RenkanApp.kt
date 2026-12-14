package app.renkan.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import app.renkan.library.LocalLibrary

/** The shared application root that each platform launcher hosts: the library, or the chapter open from it. */
@Composable
fun RenkanApp(library: LocalLibrary? = null, darkTheme: Boolean = isSystemInDarkTheme()) {
    RenkanTheme(darkTheme = darkTheme) {
        val reader = library?.reader?.collectAsState()?.value
        val saved = rememberSaveableStateHolder()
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
        } else {
            saved.SaveableStateProvider("library") { LibraryScreen(library) }
        }
    }
}
