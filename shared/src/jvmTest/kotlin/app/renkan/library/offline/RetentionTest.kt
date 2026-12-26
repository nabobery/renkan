package app.renkan.library.offline

import app.renkan.library.LibraryController
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.downloads.Retention
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.OfflineCopy
import app.renkan.library.storage.OfflineCopyState
import app.renkan.library.storage.OfflineCopyStaleException
import app.renkan.library.storage.rawExecute
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.reader.ReaderView
import app.renkan.source.StreamingFakeSources
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first

class RetentionTest {
    private val delay = Retention.AfterDelay(1.days)

    private fun QueueFixture.retention(open: () -> ChapterId? = { null }) = RetentionPass(db, store, open) { now }

    private suspend fun QueueFixture.download(chapter: ChapterId): OfflineCopy {
        assertEquals(ChapterDownloadResult.Complete, ChapterDownloader(gateway, store, db).download(chapter))
        return db.read { it.offline.copyOf(chapter, it.manifestRevisions(chapter).last().id)!! }
    }

    private suspend fun QueueFixture.complete(chapter: ChapterId): OfflineCopy = download(chapter).also { copy ->
        db.write { it.markRead(chapter, copy.revisionId, 0) }
    }

    @Test
    fun libraryMarksAndOpeningAnAlreadyReadChapterReachRetention() = queueTest {
        val chapter = chapters(source()).first()
        download(chapter)
        store.close()
        val picker = object : ChapterPicker {
            override suspend fun pickArchive() = null
            override suspend fun pickFolder() = null
        }
        val pages = ArchiveStaging(root.resolveSibling("pages"), Long.MAX_VALUE)
        fun controller() = LibraryController(
            path, PathDocuments(), picker, NoGrants, scope,
            reading = PageReading(ReaderResources(ReaderLimits.Desktop, pages), DesktopPageImaging()),
            remoteChapters = gateway, offlineRoot = root,
        )
        val library = controller()
        try {
            val shown = library.state.first { it.loaded }.editions.single().chapters.single { it.id == chapter }
            library.markRead(shown)
            library.state.first { it.editions.single().chapters.any { row -> row.id == chapter && row.read } }
        } finally {
            library.close()
        }
        assertTrue(db.read { it.offline.inventory().single().eligibleSince != null })
        val reopened = controller()
        try {
            reopened.state.first { it.loaded }
            reopened.openChapter(chapter)
            val reader = reopened.reader.value!!
            reader.setViewport(400, 600)
            reader.view.first { it is ReaderView.Showing }
        } finally {
            reopened.close()
        }
        assertTrue(db.read { it.offline.inventory().single().rereading })
        assertTrue(db.read { it.readingHistory(10, true) }.isEmpty())
    }

    @Test
    fun markReadWithoutHistoryStartsTheDelayAtFirstObservationEvenWhileOff() = queueTest {
        val copy = complete(chapters(source()).first())
        val pass = retention()
        assertTrue(db.read { it.readingHistory(10, true) }.isEmpty())
        pass.run()
        now += 2.days
        pass.run()
        assertEquals(Retention.Off, pass.usage().rule)
        val preview = pass.preview(delay)
        assertEquals(listOf(copy.id), preview.copies.map { it.id })
        assertTrue(root.resolve(copy.id.value).exists())
        assertEquals(Retention.Off, db.read { it.settings[DeviceSetting.DownloadRetention] })
        assertTrue(pass.apply(preview))
        assertEquals(delay, pass.usage().rule)
        assertFalse(root.resolve(copy.id.value).exists())
        assertEquals(0L, pass.usage().bytes)
    }

    @Test
    fun aRereadStaysUntilResetAndRecompletionStartsANewDelay() = queueTest {
        val chapter = chapters(source()).first()
        val copy = complete(chapter)
        val pass = retention()
        pass.run()
        db.write { it.offline.rereading(chapter, 0) }
        now += 3.days
        assertTrue(retention().preview(delay).copies.isEmpty())
        db.write {
            it.resetReading(chapter, 0, copy.revisionId)
            it.markRead(chapter, copy.revisionId, 1)
            it.offline.rereading(chapter, 0)
        }
        pass.run()
        assertTrue(pass.preview(delay).copies.isEmpty())
        now += 1.days
        assertEquals(listOf(copy.id), pass.preview(delay).copies.map { it.id })
    }

    @Test
    fun goingBackDoesNotMoveTheFirstObservationEarlier() = queueTest {
        val copy = complete(chapters(source()).first())
        val pass = retention()
        assertTrue(pass.apply(pass.preview(delay)))
        now -= 3.days
        pass.run()
        now += 3.days
        pass.run()
        assertEquals(listOf(copy.id), pass.usage().copies.map { it.id })
        now += 1.days
        pass.run()
        assertTrue(pass.usage().copies.isEmpty())
    }

    @Test
    fun existingCopiesAreCountedPerTitleAndConfirmationRejectsANewVictim() = queueTest {
        val first = chapters(source())
        val second = chapters(source(1))
        val a = complete(first[0])
        val b = complete(first[1])
        complete(second[0])
        val pass = retention()
        val bytes = QueueFixture.IMAGES.sumOf { it.size.toLong() }
        assertEquals(3 * bytes, pass.usage().bytes)
        assertEquals(listOf(bytes, 2 * bytes), pass.usage().byTitle.values.map { copies -> copies.sumOf { it.bytes } }.sorted())
        val preview = pass.preview(Retention.LastPerTitle(1))
        assertEquals(listOf(a.id), preview.copies.map { it.id })
        complete(first[2])
        assertFalse(pass.apply(preview))
        assertEquals(Retention.Off, pass.usage().rule)
        assertEquals(4 * bytes, pass.usage().bytes)
        pass.keep(b.id, true)
        assertTrue(pass.apply(pass.preview(Retention.LastPerTitle(1))))
        assertEquals(3 * bytes, pass.usage().bytes)
        assertTrue(pass.usage().copies.single { it.id == b.id }.kept)
    }

    @Test
    fun aKeptOldRevisionSurvivesNewPagesUntilReleased() = queueTest {
        val source = source()
        val chapter = chapters(source).first()
        val old = download(chapter)
        val pass = retention()
        pass.keep(old.id, true)
        db.write { it.remote.storePages(it.remote.sourceTicket(source), chapter, old.revisionId, QueueFixture.IMAGES.size) }
        pass.run()
        assertTrue(root.resolve(old.id.value).exists())
        val replacement = download(chapter)
        pass.run()
        assertEquals(2, pass.usage().copies.size)
        pass.keep(old.id, false)
        pass.run()
        assertEquals(listOf(replacement.id), pass.usage().copies.map { it.id })
        assertFalse(root.resolve(old.id.value).exists())
    }

    @Test
    fun anOpenChapterAndALeasedCopyAreSkippedAndManualDeletionWaitsForTheLease() = queueTest {
        val chapter = chapters(source()).first()
        val copy = complete(chapter)
        val pass = retention()
        pass.run()
        now += 1.days
        assertTrue(retention { chapter }.preview(delay).copies.isEmpty())
        coroutineScope {
            val lease = store.lease(copy.id)
            try {
                assertTrue(pass.apply(pass.preview(delay)))
                assertEquals(OfflineCopyState.Complete, db.read { it.offline.copy(copy.id)!!.copy.state })
                val shown = pass.usage().copies.single()
                val deletion = async { pass.delete(shown) }
                withTimeout(5.seconds) {
                    while (db.read { it.offline.copy(copy.id)?.copy?.state } != OfflineCopyState.Releasing) yield()
                }
                assertTrue(root.resolve(copy.id.value).exists())
                assertFalse(deletion.isCompleted)
            } finally {
                lease.close()
            }
        }
        assertFalse(root.resolve(copy.id.value).exists())
    }

    @Test
    fun deletionStopsAnActiveDownloadBeforeWaitingForItsLease() = queueTest {
        val chapter = chapters(source()).first()
        val body = stalled(1)
        respond = { _, index ->
            val image = QueueFixture.IMAGES[index]
            if (index == 1) body.image(image.size.toLong()) else StreamingFakeSources.whole(image)
        }
        enqueue(chapter)
        start()
        body.stalled.await()
        val pass = retention()
        val shown = pass.usage().copies.single()
        withTimeout(5.seconds) { pass.delete(shown) }
        assertFalse(root.resolve(shown.id.value).exists())
    }

    @Test
    fun aStaleDeleteCannotUndoKeepAndExplicitDeletionPreservesProgress() = queueTest {
        val copy = complete(chapters(source()).first())
        val pass = retention()
        val shown = pass.usage().copies.single()
        pass.keep(copy.id, true)
        assertFailsWith<OfflineCopyStaleException> { pass.delete(shown) }
        assertTrue(root.resolve(copy.id.value).exists())
        pass.keep(copy.id, false)
        pass.delete(pass.usage().copies.single())
        assertTrue(pass.usage().copies.isEmpty())
        assertFalse(root.resolve(copy.id.value).exists())
        assertTrue(db.read { it.readingProgress(copy.chapterId).completed })
    }

    @Test
    fun malformedRulesStayOffAndRemovedOrBookmarkedCopiesStayOnDisk() = queueTest {
        val (edition, chapters) = edition(source())
        val a = complete(chapters[0])
        val b = complete(chapters[1])
        val pass = retention()
        pass.run()
        now += 1.days
        rawExecute(path, "INSERT INTO device_setting VALUES ('download_retention', 'last:0')")
        assertEquals(Retention.Off, pass.usage().rule)
        db.write { it.setBookmark(a.chapterId, true) }
        assertEquals(listOf(b.id), pass.preview(delay).copies.map { it.id })
        db.write { it.removeEdition(edition, now) }
        assertTrue(pass.apply(pass.preview(delay)))
        assertEquals(2, pass.usage().copies.size)
    }
}
