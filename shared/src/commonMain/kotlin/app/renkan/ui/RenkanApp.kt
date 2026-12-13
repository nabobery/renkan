package app.renkan.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import app.renkan.library.LocalLibrary

/** The shared application root that each platform launcher hosts. */
@Composable
fun RenkanApp(library: LocalLibrary? = null, darkTheme: Boolean = isSystemInDarkTheme()) {
    RenkanTheme(darkTheme = darkTheme) {
        LibraryScreen(library)
    }
}
