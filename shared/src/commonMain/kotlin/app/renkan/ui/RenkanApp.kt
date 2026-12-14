package app.renkan.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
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
            ReaderScreen(
                reader,
                onBack = library::closeChapter,
                library = ReaderLibraryActions(
                    activity = state.activity,
                    enabled = state.canStartAction,
                    onRescan = library::rescan,
                    onRelink = { library.relink(reader.chapterId) },
                    onCancel = library::cancel,
                ),
            )
            state.question?.let { QuestionDialog(it) }
        } else {
            saved.SaveableStateProvider("library") { LibraryScreen(library) }
        }
    }
}
