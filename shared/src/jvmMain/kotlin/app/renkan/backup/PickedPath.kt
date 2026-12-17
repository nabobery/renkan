package app.renkan.backup

import app.renkan.library.index.withBlockingCalls
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** A file chosen on the desktop, which is read directly by its path. Only regular files are opened, since a pipe could wait forever. */
class PickedPath(private val path: Path) : PickedBackup {

    override suspend fun <T> read(block: suspend (stream: InputStream, size: Long?) -> T): T {
        // Kept outside the call, so a stream opened just as the caller is cancelled is still closed.
        var opened: InputStream? = null
        try {
            val size = withBlockingCalls {
                if (!Files.isRegularFile(path)) throw NoSuchFileException(path.toString())
                opened = Files.newInputStream(path)
                Files.size(path)
            }
            return block(opened!!, size)
        } finally {
            opened?.close()
        }
    }

    companion object {
        /**
         * The file a dialog was closed with: [name] in [folder], or [name] alone when it is a whole path. Null
         * when there is no name, as after cancelling. The dialog's list of files is not used, because some
         * dialogs leave a typed name out of it or go on listing an earlier selection.
         */
        fun of(folder: String?, name: String?): PickedPath? {
            if (name.isNullOrEmpty()) return null
            val file = File(name)
            return if (file.isAbsolute) PickedPath(file.toPath()) else folder?.let { PickedPath(File(it, name).toPath()) }
        }
    }
}
