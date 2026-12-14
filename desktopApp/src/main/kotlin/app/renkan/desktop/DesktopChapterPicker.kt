package app.renkan.desktop

import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.PathDocuments
import java.awt.EventQueue
import java.awt.FileDialog
import java.awt.Frame
import java.nio.file.Path
import javax.swing.JFileChooser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The native file dialogs. The app reads chosen files directly by path, so nothing is persisted
 * beyond the path. macOS chooses folders in its own dialog; other systems use the Swing chooser,
 * because their native dialog cannot choose folders.
 */
class DesktopChapterPicker : ChapterPicker {

    /** The window the dialogs belong to. */
    @Volatile
    var owner: Frame? = null

    override suspend fun pickArchive(): LocalDocument? = choose(::chooseArchive)

    override suspend fun pickFolder(): LocalDocument? = choose(::chooseFolder)

    private suspend fun choose(dialog: () -> Path?): LocalDocument? {
        val chosen = withContext(Dispatchers.IO) {
            var path: Path? = null
            EventQueue.invokeAndWait { path = dialog() }
            path
        } ?: return null
        return withContext(Dispatchers.IO) { PathDocuments.describe(chosen) }
    }

    private fun chooseArchive(): Path? {
        val dialog = FileDialog(owner, "Choose a CBZ file", FileDialog.LOAD)
        dialog.setFilenameFilter { _, name -> name.endsWith(".cbz", ignoreCase = true) || name.endsWith(".zip", ignoreCase = true) }
        if (!isMac) dialog.file = "*.cbz;*.zip"
        dialog.isVisible = true
        return dialog.files.firstOrNull()?.toPath()
    }

    private fun chooseFolder(): Path? {
        if (!isMac) {
            val chooser = JFileChooser().apply {
                dialogTitle = "Choose a folder"
                fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            }
            return if (chooser.showOpenDialog(owner) == JFileChooser.APPROVE_OPTION) chooser.selectedFile?.toPath() else null
        }
        System.setProperty(FOLDER_DIALOG, "true")
        try {
            val dialog = FileDialog(owner, "Choose a folder", FileDialog.LOAD)
            dialog.isVisible = true
            return dialog.files.firstOrNull()?.toPath()
        } finally {
            System.clearProperty(FOLDER_DIALOG)
        }
    }

    private companion object {
        const val FOLDER_DIALOG = "apple.awt.fileDialogForDirectories"
        val isMac = System.getProperty("os.name").startsWith("Mac", ignoreCase = true)
    }
}
