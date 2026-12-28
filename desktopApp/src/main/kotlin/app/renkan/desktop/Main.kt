package app.renkan.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import app.renkan.backup.DesktopBackupExports
import app.renkan.backup.DesktopRestores
import app.renkan.backup.DesktopScheduledBackups
import app.renkan.catalog.PackageFormat
import app.renkan.library.LibraryController
import app.renkan.library.SettingsController
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterDrops
import app.renkan.library.access.DropPicker
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.downloads.DesktopNetworkPolicy
import app.renkan.library.offline.DesktopDownloadSource
import app.renkan.library.offline.DownloadRuntime
import app.renkan.library.offline.LazyOfflineStore
import app.renkan.library.offline.OfflineStore
import app.renkan.library.quitDesktopLibrary
import app.renkan.library.runDesktopLibrary
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.ui.ChapterDropTarget
import app.renkan.ui.RenkanApp
import app.renkan.ui.RenkanLogo
import java.awt.Desktop
import java.awt.Dimension
import java.awt.EventQueue
import java.awt.GraphicsEnvironment
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.nio.file.Path
import javax.swing.JOptionPane
import kotlin.system.exitProcess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

fun main() {
    runDesktopLibrary(dataDirectory(), ::showStartupMessage, ::openLibrary)
    exitProcess(0)
}

private fun showStartupMessage(message: String) {
    if (GraphicsEnvironment.isHeadless()) {
        System.err.println(message)
        return
    }
    EventQueue.invokeAndWait {
        JOptionPane.showMessageDialog(null, message, "Renkan", JOptionPane.PLAIN_MESSAGE)
    }
}

private fun openLibrary(data: Path) {
    val picker = DesktopChapterPicker()
    val chapterPicker = DropPicker(picker)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var backups: DesktopRestores
    lateinit var library: LibraryController
    val shown = MutableStateFlow(false)
    val libraryReady = CompletableDeferred<LibraryController>()
    val offlineStore = LazyOfflineStore {
        val owner = libraryReady.await()
        OfflineStore.open(data.resolve("offline"), owner.openDatabase(), onCompleted = owner::downloadCompleted)
    }
    val store = offlineStore::get
    val downloads = DownloadRuntime(
        { library.openDatabase() }, store, DesktopDownloadSource, shown, DesktopNetworkPolicy(), scope, canRequest = false,
    )
    library = LibraryController(
        databasePath = data.resolve("library.db").toString(),
        packageFormat = PackageFormat.Jar,
        documents = PathDocuments(),
        picker = chapterPicker,
        grants = NoGrants,
        scope = scope,
        reading = PageReading(
            ReaderResources(ReaderLimits.Desktop, ArchiveStaging(data.resolve("pages"), MAX_PAGE_COPY_BYTES)),
            DesktopPageImaging(),
        ),
        onEditionRemoved = { downloads.queue?.editionRemoved(it) },
        beforeReading = { backups.current()::end },
        downloads = downloads.readerRequests,
        offlineStore = store,
    )
    libraryReady.complete(library)
    val drops = ChapterDrops(library, chapterPicker, scope)
    val available = Runtime.getRuntime().maxMemory() - ReaderLimits.Desktop.run { inputBytes + tileBytes } - OTHER_HEAP_BYTES
    backups = DesktopRestores(library, data.resolve("backups"), available, scope)
    val backupWindow = backups.openWindow(picker.backups)
    val settings = SettingsController(
        library::openDatabase, scope, pauseOnly = true, onDownloadSettingsChanged = downloads::settingsChanged,
    )
    val schedule = DesktopScheduledBackups(library, data, backups, scope, picker.backupFolders)
    val exports = DesktopBackupExports(library, backups, scope, picker.exportFiles)
    application(exitProcessOnExit = false) {
        val interfaceScope = rememberCoroutineScope()
        var quitting by remember { mutableStateOf(false) }
        // Quitting closes the library first, so the last settled place is saved, without blocking the window.
        val quit = {
            if (!quitting) {
                quitting = true
                interfaceScope.launch {
                    quitDesktopLibrary(
                        settings::close,
                        downloads::close,
                        schedule::close,
                        exports::close,
                        backups::end,
                        library::close,
                        offlineStore::close,
                        exit = { exitApplication() },
                    )
                }
            }
        }
        DisposableEffect(Unit) {
            val desktop = if (Desktop.isDesktopSupported()) Desktop.getDesktop().takeIf { it.isSupported(Desktop.Action.APP_QUIT_HANDLER) } else null
            desktop?.setQuitHandler { _, response ->
                response.cancelQuit()
                quit()
            }
            onDispose { desktop?.setQuitHandler(null) }
        }
        val windowState = rememberWindowState(size = DpSize(960.dp, 720.dp))
        Window(
            onCloseRequest = quit,
            state = windowState,
            title = "Renkan",
            icon = rememberVectorPainter(RenkanLogo),
        ) {
            LaunchedEffect(windowState.isMinimized) {
                shown.value = !windowState.isMinimized
                if (shown.value) downloads.shown()
            }
            LaunchedEffect(window) {
                window.minimumSize = Dimension(360, 480)
                picker.owner = window
                // Coming to the front makes one catch-up copy, however many days were missed while the computer slept.
                window.addWindowFocusListener(object : WindowAdapter() {
                    override fun windowGainedFocus(e: WindowEvent) = schedule.foreground()
                })
            }
            // A drop leaves the window behind the app it came from, so the library takes focus back for the keyboard.
            ChapterDropTarget(drops, onDropped = { window.toFront(); window.requestFocus() }) {
                RenkanApp(
                    library,
                    settings = settings,
                    backups = backupWindow,
                    schedule = schedule,
                    exports = exports,
                    downloads = downloads.controller.collectAsState().value,
                )
            }
        }
    }
}

/** What the app takes beside an open chapter and a backup. */
private const val OTHER_HEAP_BYTES = 64L * 1024 * 1024

/** The most a page kept in a private file for reading may hold, which the page checks bound further. */
private const val MAX_PAGE_COPY_BYTES = 2L * 1024 * 1024 * 1024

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
