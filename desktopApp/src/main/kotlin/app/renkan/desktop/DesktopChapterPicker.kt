package app.renkan.desktop

import app.renkan.backup.BackupFolderPicker
import app.renkan.backup.ExportDestinationPicker
import app.renkan.backup.FileNameDialog
import app.renkan.backup.desktopBackupPicker
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.PathChapterPicker
import java.awt.EventQueue
import java.awt.FileDialog
import java.awt.Frame
import java.nio.file.Path
import javax.swing.JFileChooser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The native file dialogs. The app reads chosen files directly by path, so nothing is persisted
 * beyond the path, and what a chapter dialog chose is read within the time a dropped path gets.
 * macOS chooses folders in its own dialog; other systems use the Swing chooser, because their
 * native dialog cannot choose folders.
 */
class DesktopChapterPicker : ChapterPicker {

    /** The window a dialog for a chapter belongs to, asked on the window thread as it opens. */
    @Volatile
    var chapterOwner: () -> Frame? = { null }

    /** The window every other dialog belongs to, such as one for a backup. */
    @Volatile
    var libraryOwner: () -> Frame? = { null }

    /** Every name can be chosen, because the content decides whether a file is a backup. */
    val backups = desktopBackupPicker(::BackupDialog)

    /** The folder scheduled copies go to or are recovered from. */
    val backupFolders = BackupFolderPicker { choose { chooseFolder(libraryOwner(), "Choose a backup folder") } }

    /** Where an exported backup is saved. The system dialog asks before it replaces a file. */
    val exportFiles = ExportDestinationPicker { suggested -> choose { chooseDestination(suggested) } }

    private val chapters = PathChapterPicker({ choose(::chooseArchive) }, { choose { chooseFolder(chapterOwner(), "Choose a folder") } })

    override suspend fun pickArchive(): LocalDocument? = chapters.pickArchive()

    override suspend fun pickFolder(): LocalDocument? = chapters.pickFolder()

    private suspend fun choose(dialog: () -> Path?): Path? = withContext(Dispatchers.IO) {
        var path: Path? = null
        EventQueue.invokeAndWait { path = dialog() }
        path
    }

    private inner class BackupDialog : FileNameDialog {
        private val dialog = FileDialog(libraryOwner(), "Choose a backup", FileDialog.LOAD)
        override val folder: String? get() = dialog.directory
        override val name: String? get() = dialog.file

        override fun show() {
            dialog.isVisible = true
        }

        override fun dispose() = dialog.dispose()
    }

    private fun chooseArchive(): Path? {
        val dialog = FileDialog(chapterOwner(), "Choose a CBZ file", FileDialog.LOAD)
        dialog.setFilenameFilter { _, name -> name.endsWith(".cbz", ignoreCase = true) || name.endsWith(".zip", ignoreCase = true) }
        if (!isMac) dialog.file = "*.cbz;*.zip"
        dialog.isVisible = true
        return dialog.files.firstOrNull()?.toPath()
    }

    private fun chooseDestination(suggested: String): Path? {
        val dialog = FileDialog(libraryOwner(), "Save the backup", FileDialog.SAVE)
        dialog.file = suggested
        dialog.isVisible = true
        return dialog.files.firstOrNull()?.toPath()
    }

    private fun chooseFolder(owner: Frame?, title: String): Path? {
        if (!isMac) {
            val chooser = JFileChooser().apply {
                dialogTitle = title
                fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            }
            return if (chooser.showOpenDialog(owner) == JFileChooser.APPROVE_OPTION) chooser.selectedFile?.toPath() else null
        }
        System.setProperty(FOLDER_DIALOG, "true")
        try {
            val dialog = FileDialog(owner, title, FileDialog.LOAD)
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
