package app.renkan.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import app.renkan.library.LocalLibrary

/** The shared application root that each platform launcher hosts: the library, or the chapter open from it. */
@Composable
fun RenkanApp(library: LocalLibrary? = null, darkTheme: Boolean = isSystemInDarkTheme()) {
    RenkanTheme(darkTheme = darkTheme) {
        val reader = library?.reader?.collectAsState()?.value
        if (library != null && reader != null) {
            ReaderScreen(reader, onBack = library::closeChapter)
        } else {
            LibraryScreen(library)
        }
    }
}
