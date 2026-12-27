package app.renkan.library.offline

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.renkan.catalog.PackageFormat
import app.renkan.library.ChapterDownload
import app.renkan.library.LibraryController
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.downloads.Retention
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.OfflineCopy
import app.renkan.library.storage.OfflineCopyState
import app.renkan.library.storage.OfflineCopyStaleException
import app.renkan.library.storage.PageAnchor
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingMode
import app.renkan.library.storage.ReadingPosition
import app.renkan.library.storage.ReadingPositionUpdate
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.useThenClose
import app.renkan.library.storage.withLibrary
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.reader.ReaderView
import app.renkan.source.FakeSecrets
import app.renkan.source.SourcePage
import app.renkan.source.StreamingFakeSources
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

class RetentionTest {
    private val delay = Retention.AfterDelay(1.days)

    private fun QueueFixture.retention(open: () -> Set<ChapterId> = { emptySet() }) = RetentionPass(db, store, ReaderAdmission(open)) { now }

    private suspend fun QueueFixture.download(chapter: ChapterId): OfflineCopy {
        assertEquals(ChapterDownloadResult.Complete, ChapterDownloader(gateway, store, db).download(chapter))
        return db.read { it.offline.copyOf(chapter, it.manifestRevisions(chapter).last().id)!! }
    }

    private suspend fun QueueFixture.complete(chapter: ChapterId): OfflineCopy = download(chapter).also { copy ->
        db.write { it.markRead(chapter, copy.revisionId, 0) }
    }

    private fun QueueFixture.controller(
        offlineStore: suspend () -> OfflineStore? = { store },
        offline: OfflineChapters? = OfflineChapters(offlineStore),
        beforeReading: () -> suspend () -> Unit = { {} },
    ): LibraryController {
        val picker = object : ChapterPicker {
            override suspend fun pickArchive() = null
            override suspend fun pickFolder() = null
        }
        val pages = ArchiveStaging(root.resolveSibling("pages"), Long.MAX_VALUE)
        return LibraryController(
            path, PackageFormat.Apk, PathDocuments(), picker, NoGrants, scope, LocalChapterIndexer(), {}, open = { db },
            reading = PageReading(ReaderResources(ReaderLimits.Desktop, pages), DesktopPageImaging()),
            remoteChapters = gateway, offlineStore = offlineStore, offline = offline, beforeReading = beforeReading,
        )
    }

    @Test
    fun readingADownloadSkipsRetentionAndHoldsDeletionUntilClose() = queueTest {
        val (chapter, other) = chapters(source())
        val expired = complete(other)
        retention().run()
        val copy = download(chapter)
        requested.clear()
        val library = controller()
        try {
            library.state.first { it.loaded }
            val storage = library.downloadStorage!!
            val shown = storage.usage().copies.single { it.id == copy.id }
            library.openChapter(chapter)
            val reader = library.reader.value!!
            reader.setViewport(400, 600)
            reader.view.first { it is ReaderView.Showing && it.pages.all { page -> page.tiles.isNotEmpty() } }
            assertTrue(requested.isEmpty())
            assertEquals(setOf(copy.id), store.leasedCopies())

            val database = library.openDatabase()
            database.write {
                it.markRead(chapter, copy.revisionId, 0)
                it.offline.observeCompletion(copy.id, now)
            }
            val plan = storage.preview(delay)
            assertEquals(listOf(expired.id), plan.copies.map { it.id })
            assertEquals(plan, RetentionPass(database, store).preview(delay))
            assertTrue(storage.apply(plan))
            assertEquals(listOf(shown), storage.usage().copies)
            coroutineScope {
                val deletion = async { storage.delete(shown) }
                try {
                    withTimeout(5.seconds) {
                        while (database.read { it.offline.copy(copy.id)?.copy?.state } != OfflineCopyState.Releasing) yield()
                    }
                    assertFalse(deletion.isCompleted)
                    assertTrue(root.resolve(copy.id.value).exists())
                } finally {
                    library.closeChapter()
                }
                withTimeout(5.seconds) { deletion.await() }
            }
            assertFalse(root.resolve(copy.id.value).exists())
            assertTrue(storage.usage().copies.isEmpty())
        } finally {
            library.close()
        }
        assertTrue(store.leasedCopies().isEmpty())
    }

    @Test
    fun anUnavailableStoreStillLetsTheReaderUseTheSource() = queueTest {
        val chapter = chapters(source()).first()
        download(chapter)
        requested.clear()
        val library = controller(offlineStore = { null })
        try {
            library.state.first { it.loaded }
            library.openChapter(chapter)
            val reader = library.reader.value!!
            reader.setViewport(400, 600)
            reader.view.first { it is ReaderView.Showing && it.pages.all { page -> page.tiles.isNotEmpty() } }
            assertTrue(requested.isNotEmpty())
        } finally {
            library.close()
        }
    }

    @Test
    fun retryRecordsARereadWhenItsFirstWriteFailed() = queueTest {
        val chapter = chapters(source()).first()
        val copy = complete(chapter)
        retention().run()
        val library = controller()
        try {
            library.state.first { it.loaded }
            val storage = library.downloadStorage!!
            assertEquals(listOf(copy.id), storage.preview(delay).copies.map { it.id })
            rawExecute(
                path,
                """
                CREATE TRIGGER refuse_reread BEFORE UPDATE OF rereading ON chapter_completion
                WHEN NEW.rereading = 1
                BEGIN SELECT RAISE(ABORT, 'refused'); END
                """,
            )
            library.openChapter(chapter)
            val reader = library.reader.value!!
            reader.setViewport(400, 600)
            reader.view.first { it is ReaderView.Failed }
            assertFalse(db.read { it.offline.inventory().single().rereading })
            rawExecute(path, "DROP TRIGGER refuse_reread")
            reader.retry()
            reader.view.first { it is ReaderView.Showing }
        } finally {
            library.close()
        }
        withLibrary(path) { reopened -> assertTrue(reopened.read { it.offline.inventory().single().rereading }) }
    }

    @Test
    fun attachedAndClosingChaptersStayProtectedUntilTheirSessionsFinishClosing() = queueTest {
        val (chapter, next) = chapters(source())
        val copies = listOf(complete(chapter).id, complete(next).id)
        retention().run()
        val entered = CompletableDeferred<Unit>()
        val closing = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val library = controller {
            {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        closing.complete(Unit)
                        finish.await()
                    }
                }
            }
        }
        try {
            library.state.first { it.loaded }
            val storage = library.downloadStorage!!
            assertEquals(copies, storage.preview(delay).copies.map { it.id })
            library.openChapter(chapter)
            entered.await()
            library.openAdjacentChapter(chapter, forward = true)
            assertEquals(next, library.reader.value?.chapterId)
            closing.await()
            assertTrue(storage.apply(storage.preview(delay)))
            assertEquals(copies, storage.usage().copies.map { it.id })
            library.closeChapter()
            assertTrue(storage.preview(delay).copies.isEmpty())
        } finally {
            finish.complete(Unit)
            library.close()
        }
        for (id in copies) assertFalse(root.resolve(id.value).exists())
    }

    @Test
    fun attachingAfterPlanningKeepsTheReaderOffline() = attachWhileReleasing(confirm = false)

    @Test
    fun attachingAfterPlanningInvalidatesConfirmation() = attachWhileReleasing(confirm = true)

    @Test
    fun aReleaseAlreadyCommittingDefersAttachment() = attachWhileReleasing(confirm = true, atCommit = true)

    private fun attachWhileReleasing(confirm: Boolean, atCommit: Boolean = false) = libraryTest { path ->
        val reached = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        val driver = object : SQLiteDriver {
            override fun open(fileName: String): SQLiteConnection {
                val connection = BundledSQLiteDriver().open(fileName)
                return object : SQLiteConnection by connection {
                    private var marking = false

                    override fun prepare(sql: String): SQLiteStatement {
                        if (sql.startsWith("UPDATE offline_copy SET state = ? WHERE id = ?")) marking = true
                        if (marking && (!atCommit || sql == "COMMIT") && reached.complete(Unit)) {
                            check(resume.await(10, TimeUnit.SECONDS))
                        }
                        return connection.prepare(sql)
                    }
                }
            }
        }
        LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
            queueFixture(db, path) {
                val chapter = chapters(source()).first()
                val copy = complete(chapter)
                retention().run()
                requested.clear()
                val startup = CompletableDeferred<Unit>()
                val library = controller(offlineStore = { startup.complete(Unit); store })
                try {
                    library.state.first { it.loaded }
                    startup.await()
                    val storage = library.downloadStorage!!
                    val preview = storage.preview(delay)
                    assertEquals(listOf(copy.id), preview.copies.map { it.id })
                    val result = if (confirm) {
                        scope.async { storage.apply(preview) }
                    } else {
                        db.write { it.settings[DeviceSetting.DownloadRetention] = delay }
                        library.downloadCompleted()
                        null
                    }
                    withTimeout(5.seconds) { reached.await() }
                    library.openChapter(chapter)
                    if (atCommit) {
                        assertNull(library.reader.value)
                        resume.countDown()
                        assertTrue(result!!.await())
                        library.reader.first { it != null }
                    } else {
                        val reader = assertNotNull(library.reader.value)
                        reader.setViewport(400, 600)
                        resume.countDown()
                        if (confirm) assertFalse(result!!.await())
                        assertEquals(if (confirm) Retention.Off else delay, storage.usage().rule)
                        assertEquals(OfflineCopyState.Complete, db.read { it.offline.copy(copy.id)?.copy?.state })
                        reader.view.first { it is ReaderView.Showing && it.pages.all { page -> page.tiles.isNotEmpty() } }
                        assertTrue(requested.isEmpty())
                        assertEquals(setOf(copy.id), store.leasedCopies())
                    }
                } finally {
                    resume.countDown()
                    library.close()
                }
            }
        }
    }

    @Test
    fun openingBetweenPlanningAndMarkingProtectsTheCopy() = queueTest {
        val copy = complete(chapters(source()).first())
        val pass = retention()
        assertTrue(pass.apply(pass.preview(delay)))
        now += 1.days
        var checks = 0
        retention { if (++checks == 1) emptySet() else setOf(copy.chapterId) }.run()
        assertEquals(listOf(copy.id), pass.usage().copies.map { it.id })
        pass.run()
        assertTrue(pass.usage().copies.isEmpty())
    }

    @Test
    fun openingDuringConfirmationRollsBackTheRuleAndEarlierMarks() = queueTest {
        val chapters = chapters(source())
        val first = complete(chapters[0])
        val second = complete(chapters[1])
        val pass = retention()
        pass.run()
        now += 1.days
        val plan = pass.preview(delay)
        assertEquals(listOf(first.id, second.id), plan.copies.map { it.id })
        var checks = 0
        val opening = retention { if (++checks == 1) emptySet() else setOf(second.chapterId) }
        assertFalse(opening.apply(plan))
        assertEquals(Retention.Off, pass.usage().rule)
        assertEquals(plan.copies, pass.usage().copies)
        assertTrue(pass.apply(plan))
        assertTrue(pass.usage().copies.isEmpty())
    }

    @Test
    fun settlingOnTheFinalPageSchedulesRetentionWhileTheReaderIsOpen() = readerCompletion(mark = false)

    @Test
    fun markingSkippedPagesReadSchedulesRetentionWhileTheReaderIsOpen() = readerCompletion(mark = true)

    private fun readerCompletion(mark: Boolean) = queueTest {
        val (chapter, later) = chapters(source())
        val last = complete(later)
        if (mark) {
            server.pages = { book -> List(12) { SourcePage(it, "https://library.example${book.key}/p$it", null) } }
            respond = { _, _ -> StreamingFakeSources.whole(QueueFixture.IMAGES.first()) }
        }
        val copy = download(chapter)
        db.write { it.settings[DeviceSetting.DownloadRetention] = Retention.LastPerTitle(1) }
        // Only a source opening offers a read mark when the download has every skipped page.
        val library = if (mark) controller(offline = null) else controller()
        try {
            library.state.first { it.loaded }
            val database = library.openDatabase()
            suspend fun record(id: ChapterId) = database.read { it.offline.inventory().single { row -> row.download.chapter == id } }

            // The later chapter's timestamp proves the startup pass ran before this reader completed.
            withTimeout(5.seconds) { while (record(later).eligibleSince == null) yield() }
            assertNull(record(chapter).eligibleSince)
            library.openChapter(chapter)
            val reader = library.reader.value!!
            reader.setViewport(400, 600)
            suspend fun awaitTiles() {
                reader.view.first { it is ReaderView.Showing && it.pages.all { page -> page.tiles.isNotEmpty() } }
            }
            awaitTiles()
            if (mark) {
                reader.scrollBy(100_000f)
                reader.settle()
                reader.view.first { it is ReaderView.Showing && it.offersReadMark }
                reader.markRead()
            } else {
                while (reader.scrollBy(400f) > 0f) awaitTiles()
                reader.settle()
            }
            withTimeout(10.seconds) {
                while (!record(chapter).read) {
                    if (!mark) (reader.view.value as? ReaderView.Showing)?.let { reader.drawn(it.frame) }
                    yield()
                }
            }
            val observed = withTimeoutOrNull(5.seconds) {
                while (record(chapter).eligibleSince == null) yield()
                record(chapter).eligibleSince
            }
            assertNotNull(observed, "The reader completed the chapter but retention did not observe it.")
            assertEquals(chapter, library.reader.value?.chapterId)
            assertEquals(listOf(copy.id, last.id), library.downloadStorage!!.usage().copies.map { it.id })
        } finally {
            library.close()
        }
        withLibrary(path) { reopened ->
            assertEquals(listOf(last.id), reopened.read { it.offline.inventory().map { row -> row.download.id } })
        }
    }

    @Test
    fun automaticReleaseAfterMarkReadUpdatesTheLibraryAndHistory() = queueTest {
        val (first, next) = chapters(source())
        download(first)
        download(next)
        db.write {
            val revision = it.manifestRevisions(first).single()
            val anchor = PageAnchor(revision.pages.last().id, 0.5)
            val position = ReadingPosition(anchor, ReadingMode.Continuous, ReadingDirection.TopToBottom)
            it.saveReadingPosition(ReadingPositionUpdate(first, 0, revision.id, position, completed = true, readAt = now))
            it.settings[DeviceSetting.DownloadRetention] = Retention.LastPerTitle(1)
        }
        val startup = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val library = controller(offlineStore = {
            if (!startup.complete(Unit)) proceed.await()
            store
        })
        try {
            val shown = library.state.first { it.loaded }
            withTimeout(5.seconds) {
                while (db.read { it.offline.inventory().first().eligibleSince } == null) yield()
            }
            library.markRead(shown.editions.single().chapters.single { it.id == next })
            val marked = library.state.first { state -> state.editions.single().chapters.single { it.id == next }.read }
            assertEquals(ChapterDownload.Complete, marked.editions.single().chapters.single { it.id == first }.download)
            assertTrue(marked.history.single { it.chapterId == first }.downloaded)

            proceed.complete(Unit)
            withTimeout(5.seconds) { store.changes.first { it > 0 } }
            val updated = withTimeoutOrNull(5.seconds) {
                library.state.first { state -> state.editions.single().chapters.single { it.id == first }.download == null }
            }
            assertNotNull(updated, "The released chapter is still shown as downloaded.")
            assertFalse(updated.history.single { it.chapterId == first }.downloaded)
            assertEquals(ChapterDownload.Complete, updated.editions.single().chapters.single { it.id == next }.download)
        } finally {
            proceed.complete(Unit)
            library.close()
        }
    }

    @Test
    fun markingUnreadInTheLibraryClearsTheObservedCompletion() = queueTest {
        val chapter = chapters(source()).first()
        complete(chapter)
        retention().run()
        val library = controller()
        try {
            val shown = library.state.first { it.loaded }.editions.single().chapters.single { it.id == chapter }
            assertTrue(shown.read)
            assertNotNull(db.read { it.offline.inventory().single().eligibleSince })
            library.markUnread(shown)
            library.state.first { it.editions.single().chapters.any { row -> row.id == chapter && !row.read } }
            assertNull(db.read { it.offline.inventory().single().eligibleSince })
        } finally {
            library.close()
        }
    }

    @Test
    fun libraryMarksAndOpeningAnAlreadyReadChapterReachRetention() = libraryTest { path ->
        val secrets = FakeSecrets()
        suspend fun <T> start(action: suspend QueueFixture.() -> T) =
            withLibrary(path) { db -> queueFixture(db, path, secrets, action) }

        val chapter = start {
            val id = chapters(source()).first()
            download(id)
            val library = controller()
            try {
                val shown = library.state.first { it.loaded }.editions.single().chapters.single { it.id == id }
                library.markRead(shown)
                library.state.first { it.editions.single().chapters.any { row -> row.id == id && row.read } }
            } finally {
                library.close()
            }
            id
        }
        start {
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
        }
        withLibrary(path) { db ->
            assertTrue(db.read { it.offline.inventory().single().rereading })
            assertTrue(db.read { it.readingHistory(10, true) }.isEmpty())
        }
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
    fun aDownloadBegunDuringARereadSurvivesUntilReset() = downloadDuringOrAfterReread(during = true)

    @Test
    fun aDownloadBegunAfterARereadSurvivesUntilReset() = downloadDuringOrAfterReread(during = false)

    private fun downloadDuringOrAfterReread(during: Boolean) = queueTest {
        val (chapter, later) = chapters(source())
        gateway.open(chapter).close()
        db.write { it.markRead(chapter, it.manifestRevisions(chapter).single().id, 0) }
        val library = controller()
        try {
            library.state.first { it.loaded }
            library.openChapter(chapter)
            val reader = assertNotNull(library.reader.value)
            reader.setViewport(400, 600)
            reader.view.first { it is ReaderView.Showing }
            assertTrue(db.read { it.offline.inventory().isEmpty() })
            if (during) download(chapter)
            val version = library.state.value.listingVersion
            library.closeChapter()
            library.state.first { it.listingVersion > version }
            if (!during) download(chapter)
            val copy = db.read { it.offline.all().single().copy }
            val last = complete(later)
            val pass = retention()
            pass.run()
            now += 2.days
            val count = Retention.LastPerTitle(1)
            assertTrue(pass.apply(pass.preview(count)))
            assertEquals(listOf(copy.id, last.id), pass.usage().copies.map { it.id })
            assertEquals(listOf(last.id), pass.preview(delay).copies.map { it.id })
            db.write {
                it.resetReading(chapter, 0, copy.revisionId)
                it.markRead(chapter, copy.revisionId, 1)
                it.settings[DeviceSetting.DownloadRetention] = Retention.Off
            }
            pass.run()
            assertEquals(listOf(copy.id), pass.preview(count).copies.map { it.id })
            assertEquals(listOf(last.id), pass.preview(delay).copies.map { it.id })
            now += 1.days
            assertEquals(listOf(copy.id, last.id), pass.preview(delay).copies.map { it.id })
        } finally {
            library.close()
        }
    }

    @Test
    fun aRereadStaysUntilResetAndRecompletionStartsANewDelay() = queueTest {
        val chapter = chapters(source()).first()
        val copy = complete(chapter)
        val pass = retention()
        pass.run()
        now += 3.days
        assertEquals(listOf(copy.id), pass.preview(delay).copies.map { it.id })
        db.write { it.offline.rereading(chapter, 0) }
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
        assertEquals(listOf(copy.id), pass.preview(delay).copies.map { it.id })
        assertTrue(retention { setOf(chapter) }.preview(delay).copies.isEmpty())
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
        rawExecute(path, "INSERT INTO device_setting VALUES ('download_retention', 'last:0')")
        assertEquals(Retention.Off, pass.usage().rule)
        pass.run()
        assertEquals(listOf(a.id, b.id), pass.usage().copies.map { it.id })
        assertEquals(listOf(now, now), db.read { it.offline.inventory().map { row -> row.eligibleSince } })
        now += 1.days
        assertEquals(listOf(a.id, b.id), pass.preview(delay).copies.map { it.id })
        db.write { it.setBookmark(a.chapterId, true) }
        assertEquals(listOf(b.id), pass.preview(delay).copies.map { it.id })
        db.write { it.removeEdition(edition, now) }
        assertTrue(pass.apply(pass.preview(delay)))
        assertEquals(2, pass.usage().copies.size)
    }

    @Test
    fun resetWithoutRecompletionClearsTheTimerAndProtectsTheCopy() = queueTest {
        val copy = complete(chapters(source()).first())
        val pass = retention()
        pass.run()
        now += 1.days
        assertEquals(listOf(copy.id), pass.preview(delay).copies.map { it.id })
        db.write { it.resetReading(copy.chapterId, 0, copy.revisionId) }
        now += 2.days
        assertTrue(pass.apply(pass.preview(delay)))
        val record = db.read { it.offline.inventory().single() }
        assertEquals(copy.id, record.download.id)
        assertFalse(record.read)
        assertEquals(null, record.eligibleSince)
    }

    @Test
    fun aCompletionFirstSeenWhileRemovedStartsItsDelayOnRestore() = queueTest {
        val (edition, chapters) = edition(source())
        val copy = complete(chapters.first())
        db.write { it.removeEdition(edition, now) }
        val pass = retention()
        assertTrue(pass.apply(pass.preview(delay)))
        now += 2.days
        assertTrue(pass.usage().copies.single().removed)
        assertEquals(null, db.read { it.offline.inventory().single().eligibleSince })
        db.write { it.restoreEdition(edition) }
        pass.run()
        assertFalse(pass.usage().copies.single().removed)
        assertEquals(now, db.read { it.offline.inventory().single().eligibleSince })
        assertEquals(listOf(copy.id), pass.usage().copies.map { it.id })
        now += 1.days
        pass.run()
        assertTrue(pass.usage().copies.isEmpty())
    }

    @Test
    fun hiddenNamesStayPrivateInInventoryUsageAndConfirmation() = queueTest {
        val (edition, chapters) = edition(source())
        val copy = complete(chapters.first())
        val pass = retention()
        pass.run()
        now += 1.days
        val visible = pass.preview(delay).copies.single()
        assertEquals(copy.id, visible.id)
        assertTrue(visible.title.contains("Seed"))
        assertEquals("1", visible.name)
        db.write {
            val category = it.createCategory("Private")
            it.setCategoryMembership(edition, category, true)
            it.setCategoryHidden(category, true)
        }
        val hidden = visible.copy(title = "Hidden title", name = "Hidden chapter")
        assertEquals(hidden, db.read { it.offline.inventory().single().download })
        assertEquals(hidden, pass.usage().copies.single())
        assertEquals(hidden, pass.preview(delay).copies.single())
    }
}
