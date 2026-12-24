package app.renkan.library.offline

import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.OfflineCopyPages
import app.renkan.library.storage.OfflineCopyState
import app.renkan.library.storage.PageId
import app.renkan.library.storage.PageToKeep
import kotlin.time.Instant

/** What [OfflineStore] reads and writes of the library's rows. Each call is one transaction. */
internal interface OfflineRows {
    suspend fun all(): List<OfflineCopyPages>

    suspend fun copy(id: OfflineCopyId): OfflineCopyPages?

    suspend fun pageToKeep(copy: OfflineCopyId, page: PageId): PageToKeep?

    suspend fun keepPage(copy: OfflineCopyId, page: PageToKeep, byteCount: Long, at: Instant): OfflineCopyState

    suspend fun dropPages(missing: Map<OfflineCopyId, Collection<PageId>>)

    suspend fun markReleasing(copy: OfflineCopyId): Boolean

    suspend fun forget(copies: Collection<OfflineCopyId>)
}

internal class LibraryOfflineRows(private val library: LibraryDatabase) : OfflineRows {
    override suspend fun all() = library.read { it.offline.all() }

    override suspend fun copy(id: OfflineCopyId) = library.read { it.offline.copy(id) }

    override suspend fun pageToKeep(copy: OfflineCopyId, page: PageId) = library.read { it.offline.pageToKeep(copy, page) }

    override suspend fun keepPage(copy: OfflineCopyId, page: PageToKeep, byteCount: Long, at: Instant) =
        library.write { it.offline.keepPage(copy, page.pageId, page.sha256, byteCount, at) }

    override suspend fun dropPages(missing: Map<OfflineCopyId, Collection<PageId>>) =
        library.write { writer -> missing.forEach { (copy, pages) -> writer.offline.dropPages(copy, pages) } }

    override suspend fun markReleasing(copy: OfflineCopyId) = library.write { it.offline.markReleasing(copy) }

    override suspend fun forget(copies: Collection<OfflineCopyId>) = library.write { writer -> copies.forEach(writer.offline::forget) }
}
