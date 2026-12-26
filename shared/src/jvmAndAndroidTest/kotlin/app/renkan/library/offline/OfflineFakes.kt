package app.renkan.library.offline

import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.OfflineCopy
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.OfflineCopyPages
import app.renkan.library.storage.OfflineCopyStaleException
import app.renkan.library.storage.OfflineCopyState
import app.renkan.library.storage.OfflinePage
import app.renkan.library.storage.PageId
import app.renkan.library.storage.PageToKeep
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlin.coroutines.cancellation.CancellationException
import java.security.MessageDigest
import kotlin.time.Instant

internal fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

/** The rows of [OfflineRows] in memory. Every copy is of a revision with [pages], given by ordinal. */
internal class FakeOfflineRows(private val pages: List<ByteArray>) : OfflineRows {
    val copies = LinkedHashMap<OfflineCopyId, OfflineCopyPages>()
    val calls = mutableListOf<String>()
    var refuseKeep: Throwable? = null
    var beforeForget: (Collection<OfflineCopyId>) -> Unit = {}
    var beforeKeep: suspend () -> Unit = {}

    /** Runs before pages are dropped. */
    var beforeDrop: suspend () -> Unit = {}

    /** Ordinals of pages whose digest no read has established yet. */
    val withoutDigest = mutableSetOf<Int>()

    /** Makes the next mark for deletion fail, before or after it is stored. */
    var failMark: Commit? = null

    /** Makes the next kept page's record fail as cancelled, before or after it is stored. */
    var cancelKeep: Commit? = null

    enum class Commit { Before, After }

    fun page(ordinal: Int) = PageId("p$ordinal")

    fun add(state: OfflineCopyState = OfflineCopyState.Partial, vararg kept: Int): OfflineCopyId {
        val id = OfflineCopyId.random()
        val copy = OfflineCopy(id, ChapterId("c${copies.size}"), ManifestRevisionId("r${copies.size}"), state, kept = false, createdAt = Instant.fromEpochSeconds(1))
        copies[id] = OfflineCopyPages(copy, kept.map(::stored))
        return id
    }

    fun pagesOf(copy: OfflineCopyId) = copies[copy]?.pages?.map { it.ordinal }

    fun stateOf(copy: OfflineCopyId) = copies[copy]?.copy?.state

    private fun stored(ordinal: Int) = OfflinePage(page(ordinal), ordinal, pages[ordinal].size.toLong(), sha256(pages[ordinal]))

    private fun settle(copy: OfflineCopyPages, kept: List<OfflinePage>): OfflineCopyPages {
        val state = when {
            copy.copy.state == OfflineCopyState.Releasing -> OfflineCopyState.Releasing
            kept.size == pages.size -> OfflineCopyState.Complete
            else -> OfflineCopyState.Partial
        }
        return OfflineCopyPages(copy.copy.copy(state = state), kept.sortedBy { it.ordinal })
    }

    override suspend fun all(): List<OfflineCopyPages> {
        calls += "all"
        return copies.values.toList()
    }

    override suspend fun copy(id: OfflineCopyId): OfflineCopyPages? = copies[id]

    override suspend fun ordinal(copy: OfflineCopyId, page: PageId): Int? {
        if (copy !in copies) return null
        return page.value.removePrefix("p").toInt().takeIf { it in pages.indices }
    }

    override suspend fun pageToKeep(copy: OfflineCopyId, page: PageId): PageToKeep? {
        if (copy !in copies) return null
        val ordinal = page.value.removePrefix("p").toInt().takeIf { it in pages.indices } ?: return null
        if (ordinal in withoutDigest) return null
        return PageToKeep(page, ordinal, sha256(pages[ordinal]))
    }

    /** Commits kept pages to these rows, with none of the checks of a source. */
    val record = PageRecord { copy, page, byteCount, at -> keepPage(copy, page, byteCount, at) }

    suspend fun keepPage(copy: OfflineCopyId, page: PageToKeep, byteCount: Long, at: Instant): OfflineCopyState {
        beforeKeep()
        calls += "keep ${page.pageId.value}"
        refuseKeep?.let { throw it }
        if (cancelKeep == Commit.Before) throw CancellationException("cancelled before the record")
        val stored = copies[copy]?.takeIf { it.copy.state != OfflineCopyState.Releasing } ?: throw OfflineCopyStaleException("gone")
        check(byteCount == pages[page.ordinal].size.toLong() && page.sha256 == sha256(pages[page.ordinal]))
        val settled = settle(stored, stored.pages.filter { it.pageId != page.pageId } + stored(page.ordinal))
        copies[copy] = settled
        if (cancelKeep == Commit.After) throw CancellationException("cancelled after the record")
        return settled.copy.state
    }

    override suspend fun dropPages(missing: Map<OfflineCopyId, Collection<PageId>>) {
        beforeDrop()
        calls += "drop " + missing.entries.joinToString { (copy, pages) -> "${copy.value}=${pages.joinToString(",") { it.value }}" }
        for ((copy, gone) in missing) {
            val stored = copies[copy] ?: continue
            copies[copy] = settle(stored, stored.pages.filterNot { it.pageId in gone })
        }
    }

    override suspend fun markReleasing(copy: OfflineCopyId): Boolean {
        calls += "release ${copy.value}"
        val failure = failMark.also { failMark = null }
        if (failure == Commit.Before) throw IllegalStateException("The mark was not stored.")
        val stored = copies[copy] ?: return false
        copies[copy] = OfflineCopyPages(stored.copy.copy(state = OfflineCopyState.Releasing), stored.pages)
        if (failure == Commit.After) throw CancellationException("cancelled after the mark")
        return true
    }

    override suspend fun forget(copies: Collection<OfflineCopyId>) {
        calls += "forget " + copies.joinToString { it.value }
        beforeForget(copies)
        for (copy in copies) {
            check(this.copies[copy]?.copy?.state != OfflineCopyState.Partial && this.copies[copy]?.copy?.state != OfflineCopyState.Complete)
            this.copies -= copy
        }
    }
}

/** The real file operations, with failures a test can turn on. */
internal class FaultyFiles : OfflineFiles {
    var free = 1_000_000L
    var freeAfterFailure: Long? = null
    var failWriteAfter: Long? = null
    var failForce = false
    var corrupt = false
    var failMove = false
    /** Runs once a page's file was moved to [it], before the page is committed. */
    var afterMove: (Path) -> Unit = {}

    /** Runs before a page's `.partial` file at [it] is made, once its response began. */
    var creating: (Path) -> Unit = {}
    val unreadable = mutableSetOf<Path>()

    /** Paths that can be inspected this many times before inspecting them fails. */
    val unreadableAfter = HashMap<Path, Int>()

    /** Kept files the device fails to open, and those it opens but fails to read, as when it runs out of file handles. */
    val failingOpens = mutableSetOf<Path>()
    val failingReads = mutableSetOf<Path>()

    /** Runs before a kept file at [it] is opened for reading. */
    var opening: (Path) -> Unit = {}

    /** Runs before the device is asked what [it] is. */
    var inspecting: (Path) -> Unit = {}

    override fun create(path: Path): PartialFile {
        creating(path)
        val real = OfflineFiles.System.create(path)
        return object : PartialFile {
            var written = 0L

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                val limit = failWriteAfter
                if (limit != null && written + length > limit) {
                    real.write(bytes, offset, (limit - written).toInt())
                    written = limit
                    freeAfterFailure?.let { free = it }
                    throw IOException("No space left on device")
                }
                val chunk = bytes.copyOfRange(offset, offset + length)
                if (corrupt) chunk[0] = (chunk[0] + 1).toByte()
                real.write(chunk, 0, length)
                written += length
            }

            override fun force() {
                if (failForce) throw IOException("The device did not take the file.")
                real.force()
            }

            override fun close() = real.close()
        }
    }

    override fun moveIntoPlace(from: Path, to: Path) {
        if (failMove) throw IOException("The file could not be moved.")
        OfflineFiles.System.moveIntoPlace(from, to)
        afterMove(to)
    }

    override fun usableSpace(directory: Path): Long = free

    override fun attributes(path: Path): BasicFileAttributes? {
        inspecting(path)
        if (path in unreadable) throw IOException("The device could not tell what the file is.")
        unreadableAfter[path]?.let { left ->
            if (left == 0) throw IOException("The device could not tell what the file is.")
            unreadableAfter[path] = left - 1
        }
        return OfflineFiles.System.attributes(path)
    }

    override fun open(path: Path): InputStream {
        opening(path)
        if (path in failingOpens) throw IOException("Too many open files")
        val real = OfflineFiles.System.open(path)
        if (path !in failingReads) return real
        return object : InputStream() {
            override fun read(): Int = throw IOException("Input/output error")

            override fun read(bytes: ByteArray, offset: Int, length: Int): Int = throw IOException("Input/output error")

            override fun close() = real.close()
        }
    }
}
