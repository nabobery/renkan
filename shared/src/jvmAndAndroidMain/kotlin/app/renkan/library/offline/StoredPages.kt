package app.renkan.library.offline

import app.renkan.library.offline.PartialFileSink.Companion.toHex
import app.renkan.library.storage.OfflineCopy
import app.renkan.library.storage.OfflinePage
import app.renkan.library.storage.PageId
import java.io.IOException
import java.io.InputStream
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.MessageDigest

/**
 * The kept pages of one copy, read from its files only. Valid while the lease it was opened under is held.
 * Every read checks the page's size and digest.
 */
class StoredPages internal constructor(
    private val folder: Path,
    val copy: OfflineCopy,
    val pages: List<OfflinePage>,
    private val files: OfflineFiles = OfflineFiles.System,
) {

    private val byId = pages.associateBy { it.pageId }

    /**
     * Streams the bytes of [page]. A file that is missing, is a link, or holds other bytes than were kept fails with
     * [StoredPageException], at the latest when the stream ends and before it reports the end. When the device fails to
     * tell what the file is, to open it or to read it, it fails with [StoredPageUnreadableException] instead.
     *
     * @throws IllegalArgumentException when the copy does not have [page].
     */
    fun open(page: PageId): InputStream {
        val stored = requireNotNull(byId[page]) { "The copy does not have this page." }
        val file = folder.resolve(stored.ordinal.toString())
        val input = try {
            val folderIs = files.attributes(folder) ?: throw StoredPageException(null)
            if (folderIs.isSymbolicLink) throw StoredPageException(IOException("The copy's folder is a link."))
            val fileIs = files.attributes(file) ?: throw StoredPageException(null)
            if (!fileIs.isRegularFile) throw StoredPageException(IOException("The page is not a file."))
            files.open(file)
        } catch (failure: StoredPageException) {
            throw failure
        } catch (failure: NoSuchFileException) {
            throw StoredPageException(failure)
        } catch (failure: IOException) {
            throw StoredPageUnreadableException(failure)
        }
        return CheckedInput(input, stored)
    }

    private class CheckedInput(private val input: InputStream, private val page: OfflinePage) : InputStream() {
        private val digest = MessageDigest.getInstance("SHA-256")
        private var count = 0L
        private var ended = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (ended) return -1
            if (length == 0) return 0
            val read = try {
                input.read(bytes, offset, minOf(length.toLong(), page.byteCount + 1 - count).toInt())
            } catch (failure: IOException) {
                throw StoredPageUnreadableException(failure)
            }
            if (read < 0) {
                if (count != page.byteCount || digest.digest().toHex() != page.sha256) throw StoredPageException(null)
                ended = true
                return -1
            }
            count += read
            if (count > page.byteCount) throw StoredPageException(null)
            digest.update(bytes, offset, read)
            return read
        }

        override fun close() = input.close()
    }
}

/** A kept page is missing or no longer holds the bytes that were kept. Download it again. */
class StoredPageException(cause: IOException?) : IOException("The downloaded page is damaged.", cause)

/** The device failed to open or read a kept page, so whether its file still holds what was kept can't be told. */
class StoredPageUnreadableException(cause: IOException) : IOException("The device couldn't read the downloaded page.", cause)

/** A page of a downloaded chapter that is not in its files, and whose source cannot be asked for it. */
class PageNotDownloadedException : IOException("The page wasn't downloaded.")

/** No whole download can be read and the source is unavailable here or no longer lists the chapter. */
class DownloadUnavailableException(val listed: Boolean) : IOException("The download can't be read now.")
