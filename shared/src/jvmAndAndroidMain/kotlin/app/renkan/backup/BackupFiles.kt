package app.renkan.backup

import java.io.InputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/** Lets the person choose a backup file. Choosing one gives no lasting access to it and leaves access to other files as it is. */
fun interface BackupFiles {
    /** The chosen file, or null when nothing was chosen. */
    suspend fun pick(): PickedBackup?
}

/** Claim once on the UI thread immediately before launch. The check must not block on I/O. */
fun interface PickerEntry {
    fun claim(): Boolean
}

/** An adapter must carry [PickerEntry] through any queue and discard results from a refused launch. */
fun interface RestorePicker : BackupFiles {
    suspend fun pick(entry: PickerEntry): PickedBackup?

    /** A preview has no restore window. It can launch while its own choice is still active. */
    override suspend fun pick(): PickedBackup? {
        val choice = currentCoroutineContext()
        return pick { choice.isActive }
    }
}

interface PickedBackup {
    /**
     * Opens the file once and runs [block] with its stream and the size its provider gives, or null when
     * there is none. Closes the stream on every path. Cancelling ends an opening or a read that is stuck.
     */
    suspend fun <T> read(block: suspend (stream: InputStream, size: Long?) -> T): T
}
