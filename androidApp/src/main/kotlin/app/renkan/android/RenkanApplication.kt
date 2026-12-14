package app.renkan.android

import android.app.Application
import app.renkan.library.LibraryController
import app.renkan.library.access.ArchiveStaging
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Holds the library for the whole process, so imports continue across activity recreation. The
 * library and staged copies live in the app's no-backup directory, because file grants only work on
 * this device.
 */
class RenkanApplication : Application() {

    lateinit var picker: AndroidChapterPicker
        private set
    lateinit var library: LibraryController
        private set

    override fun onCreate() {
        super.onCreate()
        val data = noBackupFilesDir
        val documents = AndroidDocuments(contentResolver, ArchiveStaging(File(data, "staging").toPath(), MAX_STAGED_BYTES))
        picker = AndroidChapterPicker(contentResolver, documents)
        library = LibraryController(
            databasePath = File(data, "library.db").path,
            documents = documents,
            picker = picker,
            grants = AndroidGrants(contentResolver),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
    }

    private companion object {
        /** The most a chapter may expand to, plus room for the archive's headers and directory. */
        const val MAX_STAGED_BYTES = 2L * 1024 * 1024 * 1024 + 64L * 1024 * 1024
    }
}
