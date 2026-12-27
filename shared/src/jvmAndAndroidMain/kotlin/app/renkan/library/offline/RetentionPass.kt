package app.renkan.library.offline

import app.renkan.library.downloads.DownloadStorage
import app.renkan.library.downloads.DownloadUsage
import app.renkan.library.downloads.Retention
import app.renkan.library.downloads.RetentionChapter
import app.renkan.library.downloads.RetentionCopy
import app.renkan.library.downloads.RetentionPolicy
import app.renkan.library.downloads.RetentionPreview
import app.renkan.library.downloads.RetentionTitle
import app.renkan.library.downloads.StoredDownload
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.DownloadRecord
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.OfflineCopyStaleException
import app.renkan.library.storage.OfflineCopyState
import kotlin.time.Clock
import kotlin.time.Instant

internal class RetentionPass(
    private val db: LibraryDatabase,
    private val store: OfflineStore,
    private val readers: ReaderAdmission = ReaderAdmission(),
    private val clock: () -> Instant = Clock.System::now,
) : DownloadStorage {
    override suspend fun usage() = db.read { reader ->
        DownloadUsage(reader.settings[DeviceSetting.DownloadRetention], reader.offline.inventory().map { it.download })
    }

    override suspend fun preview(rule: Retention): RetentionPreview {
        val leases = store.leasedCopies()
        return db.read { it.offline.inventory().plan(rule, leases, clock()) }
    }

    override suspend fun keep(id: OfflineCopyId, kept: Boolean) {
        db.write { it.offline.setKept(id, kept) }
        if (!kept) run()
    }

    override suspend fun delete(download: StoredDownload) = store.withDownloadStopped(download.chapter) {
        store.releaseSelected {
            db.write { writer ->
                val current = writer.offline.inventory().singleOrNull { it.download.id == download.id }?.download
                if (current == null || current != download || current.kept || current.state == OfflineCopyState.Releasing) {
                    throw OfflineCopyStaleException("The download changed.")
                }
                writer.offline.markReleasing(download.id)
                listOf(download.id)
            }
        }
    }

    override suspend fun apply(preview: RetentionPreview) = run(preview)

    private class PreviewChanged : Exception()

    suspend fun run(confirmed: RetentionPreview? = null, onReleased: suspend () -> Unit = {}): Boolean {
        var marked = false
        return try {
            store.releaseSelected { leases ->
                try {
                    mark(confirmed, leases).also { marked = it.isNotEmpty() }
                } finally {
                    readers.finishMarking()
                }
            }
            true
        } catch (_: PreviewChanged) {
            false
        } finally {
            // Marked copies are no longer readable even if deleting their files failed.
            if (marked) onReleased()
        }
    }

    private suspend fun mark(confirmed: RetentionPreview?, leases: Set<OfflineCopyId>) = db.write { writer ->
        val rule = confirmed?.rule ?: writer.settings[DeviceSetting.DownloadRetention]
        val rows = writer.offline.inventory()
        val now = clock()
        val plan = rows.plan(rule, leases, now)
        if (confirmed != null && confirmed != plan) throw PreviewChanged()
        if (confirmed != null) writer.settings[DeviceSetting.DownloadRetention] = rule
        for (row in rows) {
            val copy = row.download
            if (!copy.removed && copy.current && copy.state == OfflineCopyState.Complete &&
                row.read && !row.rereading && row.eligibleSince == null
            ) {
                writer.offline.observeCompletion(copy.id, now)
            }
        }
        val selected = plan.copies.map { copy ->
            check(writer.offline.markReleasing(copy.id))
            copy.id
        }
        if (selected.isNotEmpty() && !readers.reserve(store, plan.copies.mapTo(mutableSetOf()) { it.chapter })) {
            throw PreviewChanged()
        }
        selected
    }

    private fun List<DownloadRecord>.plan(rule: Retention, leases: Set<OfflineCopyId>, now: Instant): RetentionPreview {
        val opened = readers.open()
        val titles = groupBy { it.download.edition }.map { (edition, rows) ->
            val chapters = rows.groupBy { it.download.chapter }.map { (id, revisions) ->
                val chapter = revisions.first()
                RetentionChapter(
                    id, chapter.bookmarked, chapter.read, revisions.any { it.rereading },
                    id in opened || revisions.any { it.download.id in leases },
                    revisions.map { row ->
                        val copy = row.download
                        RetentionCopy(copy.id, copy.state, copy.current, copy.kept, row.eligibleSince)
                    },
                )
            }
            RetentionTitle(edition, rows.first().download.removed, chapters)
        }
        val release = RetentionPolicy.release(titles, rule, now).toSet()
        return RetentionPreview(rule, mapNotNull { it.download.takeIf { copy -> copy.id in release } })
    }
}
