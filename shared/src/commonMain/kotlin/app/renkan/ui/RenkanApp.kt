package app.renkan.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable

/** The shared application root that each platform launcher hosts. */
@Composable
fun RenkanApp(darkTheme: Boolean = isSystemInDarkTheme()) {
    RenkanTheme(darkTheme = darkTheme) {
        LibraryScreen()
    }
}
