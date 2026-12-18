package app.renkan.backup

import java.io.InputStream

/** Lets the person choose a backup file. Choosing one gives no lasting access to it and leaves access to other files as it is. */
fun interface BackupFiles {
    /** The chosen file, or null when nothing was chosen. */
    suspend fun pick(): PickedBackup?
}

interface PickedBackup {
    /**
     * Opens the file once and runs [block] with its stream and the size its provider gives, or null when
     * there is none. Closes the stream on every path. Cancelling ends an opening or a read that is stuck.
     */
    suspend fun <T> read(block: suspend (stream: InputStream, size: Long?) -> T): T
}
