package app.renkan.library.offline

import app.renkan.library.offline.PartialFileSink.Companion.toHex
import app.renkan.library.storage.OfflineCopy
import app.renkan.library.storage.OfflinePage
import app.renkan.library.storage.PageId
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest

/**
 * The kept pages of one copy, read from its files only. Valid while the lease it was opened under is held.
 * Every read checks the page's size and digest.
 */
class StoredPages internal constructor(private val folder: Path, val copy: OfflineCopy, val pages: List<OfflinePage>) {

    private val byId = pages.associateBy { it.pageId }

    /**
     * Streams the bytes of [page]. A file that is missing, is a link, or holds other bytes than were kept fails with
     * [StoredPageException], at the latest when the stream ends and before it reports the end.
     *
     * @throws IllegalArgumentException when the copy does not have [page].
     */
    fun open(page: PageId): InputStream {
        val stored = requireNotNull(byId[page]) { "The copy does not have this page." }
        val input = try {
            if (Files.isSymbolicLink(folder)) throw IOException("The copy's folder is a link.")
            Files.newInputStream(folder.resolve(stored.ordinal.toString()), NOFOLLOW_LINKS)
        } catch (failure: IOException) {
            throw StoredPageException(failure)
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
                throw StoredPageException(failure)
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

/** A page of a downloaded chapter that is not in its files, and whose source cannot be asked for it. */
class PageNotDownloadedException : IOException("The page wasn't downloaded.")

/** A chapter its source no longer lists has a download, which can't be read now. */
class DownloadUnavailableException : IOException("The download can't be read now.")
