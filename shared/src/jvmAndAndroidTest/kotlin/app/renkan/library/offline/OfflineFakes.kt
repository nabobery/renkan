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
import java.io.IOException
import java.nio.file.Path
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

    override suspend fun keepPage(copy: OfflineCopyId, page: PageId, byteCount: Long, at: Instant): OfflineCopyState {
        calls += "keep ${page.value}"
        refuseKeep?.let { throw it }
        val stored = copies[copy]?.takeIf { it.copy.state != OfflineCopyState.Releasing } ?: throw OfflineCopyStaleException("gone")
        val ordinal = page.value.removePrefix("p").toInt()
        check(byteCount == pages[ordinal].size.toLong())
        val settled = settle(stored, stored.pages.filter { it.pageId != page } + stored(ordinal))
        copies[copy] = settled
        return settled.copy.state
    }

    override suspend fun dropPages(missing: Map<OfflineCopyId, Collection<PageId>>) {
        calls += "drop " + missing.entries.joinToString { (copy, pages) -> "${copy.value}=${pages.joinToString(",") { it.value }}" }
        for ((copy, gone) in missing) {
            val stored = copies[copy] ?: continue
            copies[copy] = settle(stored, stored.pages.filterNot { it.pageId in gone })
        }
    }

    override suspend fun markReleasing(copy: OfflineCopyId): Boolean {
        calls += "release ${copy.value}"
        val stored = copies[copy] ?: return false
        copies[copy] = OfflineCopyPages(stored.copy.copy(state = OfflineCopyState.Releasing), stored.pages)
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

    override fun create(path: Path): PartialFile {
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
    }

    override fun usableSpace(directory: Path): Long = free
}
