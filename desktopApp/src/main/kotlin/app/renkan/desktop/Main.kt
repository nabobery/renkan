package app.renkan.desktop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import app.renkan.library.LibraryController
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.ui.RenkanApp
import app.renkan.ui.RenkanLogo
import java.awt.Dimension
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

fun main() {
    val data = Files.createDirectories(dataDirectory())
    val picker = DesktopChapterPicker()
    val library = LibraryController(
        databasePath = data.resolve("library.db").toString(),
        documents = PathDocuments(),
        picker = picker,
        grants = NoGrants,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )
    application {
        Window(
            onCloseRequest = ::exitApplication,
            state = rememberWindowState(size = DpSize(960.dp, 720.dp)),
            title = "Renkan",
            icon = rememberVectorPainter(RenkanLogo),
        ) {
            LaunchedEffect(window) {
                window.minimumSize = Dimension(360, 480)
                picker.owner = window
            }
            RenkanApp(library)
        }
    }
}

/** Where this user's library lives: the platform's per-user application data directory. */
private fun dataDirectory(): Path {
    val home = Path.of(System.getProperty("user.home"))
    val os = System.getProperty("os.name")
    return when {
        os.startsWith("Mac", ignoreCase = true) -> home.resolve("Library/Application Support/Renkan")
        os.startsWith("Windows", ignoreCase = true) ->
            (System.getenv("LOCALAPPDATA")?.let(Path::of) ?: home.resolve("AppData/Local")).resolve("Renkan")
        else -> (System.getenv("XDG_DATA_HOME")?.let(Path::of) ?: home.resolve(".local/share")).resolve("renkan")
    }
}
