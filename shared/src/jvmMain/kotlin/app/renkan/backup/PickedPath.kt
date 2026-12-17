package app.renkan.backup

import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** A file chosen on the desktop, which is read directly by its path. Only regular files are opened, since a pipe could wait forever. */
class PickedPath internal constructor(private val path: Path, private val pending: PendingOpens, private val open: (Path) -> SeekableByteChannel) : PickedBackup {

    constructor(path: Path) : this(path, PendingOpens.shared, ::openRegularFile)

    /** The size is that of the open file, so replacing the one at [path] meanwhile can't mix the two. */
    private class Opened(val channel: SeekableByteChannel, val size: Long) : Closeable by channel

    override suspend fun <T> read(block: suspend (stream: InputStream, size: Long?) -> T): T {
        val file = pending.open(path) {
            val channel = open(path)
            try {
                Opened(channel, channel.size())
            } catch (failure: Throwable) {
                channel.close()
                throw failure
            }
        }
        return Channels.newInputStream(file.channel).use { block(it, file.size) }
    }

    companion object {
        private fun openRegularFile(path: Path): SeekableByteChannel {
            if (!Files.isRegularFile(path)) throw NoSuchFileException(path.toString())
            return Files.newByteChannel(path)
        }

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
