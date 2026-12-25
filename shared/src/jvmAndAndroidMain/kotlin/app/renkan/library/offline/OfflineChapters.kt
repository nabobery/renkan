package app.renkan.library.offline

import app.renkan.library.index.ChapterIndexLimits
import app.renkan.library.index.ChapterPages
import app.renkan.library.storage.OfflineCopy
import app.renkan.library.storage.OfflineCopyStaleException
import app.renkan.library.storage.OfflineCopyState
import kotlinx.coroutines.CancellationException

/**
 * Reads downloaded chapters from the [store] of this device, which is null or fails to open when another process owns
 * it. A chapter that cannot be read from its download then opens as it would without one. See ADR 0032.
 */
class OfflineChapters(private val store: suspend () -> OfflineStore?, private val limits: ChapterIndexLimits = ChapterIndexLimits()) {

    /**
     * The pages of [copy], a copy of a revision with [pageCount] pages, read from its files and from [source] for the
     * pages it lacks, or null when the copy is being deleted or the store can't be used. With [wholeOnly], also null
     * unless the copy has every page once the store leased it, which may have found files missing since the rows said.
     * Closing them ends the lease.
     */
    internal suspend fun open(copy: OfflineCopy, pageCount: Int, source: (suspend () -> ChapterPages)?, wholeOnly: Boolean = false): MixedPages? {
        if (copy.state == OfflineCopyState.Releasing) return null
        val store = try {
            store()
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            null
        } ?: return null
        val lease = try {
            store.lease(copy.id)
        } catch (_: OfflineCopyStaleException) {
            return null
        }
        try {
            val stored = store.pages(lease)?.takeIf {
                it.copy.chapterId == copy.chapterId && it.copy.revisionId == copy.revisionId && (!wholeOnly || it.pages.size == pageCount)
            }
            if (stored == null) {
                lease.close()
                return null
            }
            return MixedPages(store, lease, stored, pageCount, limits, source)
        } catch (failure: Throwable) {
            lease.close()
            throw failure
        }
    }
}
