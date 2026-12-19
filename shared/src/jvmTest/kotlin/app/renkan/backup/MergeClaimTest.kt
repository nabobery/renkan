package app.renkan.backup

import app.renkan.library.LibraryController
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.TestZip
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LocalChapterImport
import app.renkan.library.storage.LocalEditionImport
import app.renkan.library.storage.LocalPageImport
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.seed
import app.renkan.library.storage.withLibrary
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.reader.ReaderView
import app.renkan.reader.RealImages
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** What a merge and the changes a person asks for do to each other. */
class MergeClaimTest {
    /** With [isCounted], the library runs on a [CountingDispatcher] of its own. */
    private fun claiming(isCounted: Boolean = false, block: suspend RestoreFixture.(LibraryController.RestoreListing) -> Unit) = libraryTest { path ->
        seed(path) {
            category("Open", 1)
            series(7, "S") { text(3, "Shown"); varint(17, 1); chapter("c") { float(9, 1f) } }
        }
        withLibrary(path) { db ->
            val page = LocalPageImport("1.png", 0, "1".repeat(64))
            db.write { it.importEdition(LocalEditionImport("Local", null, null, listOf(LocalChapterImport("local/L.cbz", "1", null, listOf(page))))) }
        }
        val fixture = RestoreFixture(path, libraryDispatcher = if (isCounted) CountingDispatcher() else null)
        val gate = fixture.library.RestoreListing()
        endingAfter(
            {
                withTimeout(15_000) {
                    fixture.ready()
                    fixture.block(gate)
                }
            },
            { gate.release() },
            { fixture.end() },
        )
    }

    private fun RestoreFixture.edition(title: String) = library.state.value.editions.single { it.seriesTitle == title }
    private val RestoreFixture.open: CategoryId get() = library.state.value.categories.single { it.name == "Open" }.id
    private val RestoreFixture.version get() = library.state.value.listingVersion

    @Test
    fun aChangeThatIsNotShownYetRefusesTheClaim() {
        val changes = listOf<RestoreFixture.() -> Unit>(
            { library.setBookmark(edition("Shown").chapters.single().id, true) },
            { library.hideCategory(open) },
            { library.removeEdition(edition("Shown").id) },
        )
        for (change in changes) claiming { gate ->
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            // It waits before its transaction, so the listing is neither locked nor another one yet.
            driver.beforeBegin = {
                entered.complete(Unit)
                check(release.await(10, SECONDS))
            }
            val before = version
            change()
            entered.await()
            // A privacy change holds the listing already, so the claim can only end after it.
            val claim = scope.async { gate.claim(before, probe = {}, promote = { true }) { error("Nothing may be written.") } }
            try {
                if (library.state.value.categoriesCurrent) assertNull(claim.await())
            } finally {
                release.countDown()
                driver.beforeBegin = {}
            }
            assertNull(claim.await())
            gate.release()
            val shown = library.state.first { it.listingVersion > before && it.categoriesCurrent && it.canStartAction }
            assertTrue(shown.editions.flatMap { it.chapters }.any { it.bookmarked } || shown.categories.any { it.hidden } || shown.removed.isNotEmpty())
        }
    }

    @Test
    fun changesAskedForDuringTheClaimWaitForItAndThenAllRun() = claiming(isCounted = true) { gate ->
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val shown = edition("Shown")
        val kept = edition("Local")
        val category = open
        val tasks = checkNotNull(libraryDispatcher)
        val claim = scope.async {
            gate.claim(version, probe = {}, promote = { true }) {
                entered.complete(Unit)
                release.await()
                "written"
            }
        }
        val db = library.openDatabase()
        try {
            entered.await()
            assertFalse(library.state.value.canStartAction)
            library.addFile()
            assertNull(library.state.value.activity)
            library.setBookmark(shown.chapters.single().id, true)
            library.hideCategory(category)
            library.removeEdition(kept.id)
            // What isn't a change of the library's organization only waits for its transaction.
            withTimeout(5_000) { db.write { it.createCategory("Meanwhile") } }
            // Nothing of the library runs, so the first change waits for the claim and the others behind it.
            until { tasks.isIdle }
            db.read { reader ->
                assertFalse(reader.isBookmarked(shown.chapters.single().id))
                assertFalse(reader.categories().single { it.id == category }.hidden)
                assertNull(assertNotNull(reader.edition(kept.id)).removedAt)
            }
        } finally {
            release.complete(Unit)
        }
        assertEquals("written", claim.await())
        until { tasks.isIdle }
        assertFalse(db.read { it.isBookmarked(shown.chapters.single().id) })
        gate.release()
        val after = library.state.first { it.removed.isNotEmpty() && it.canStartAction && it.categoriesCurrent }
        assertTrue(after.editions.single().chapters.single().bookmarked)
        assertTrue(after.categories.single { it.id == category }.hidden)
        assertEquals(listOf(kept.id), after.removed.map { it.id })
        assertNotNull(db.read { it.edition(kept.id) }?.removedAt)
    }

    @Test
    fun aClaimThatIsNotMadeHoldsNothing() = claiming { gate ->
        val chapter = edition("Shown").chapters.single().id
        var written = 0
        assertNull(gate.claim(version, probe = {}, promote = { false }) { written++ })
        gate.release()
        assertNull(gate.claim(version + 1, probe = {}, promote = { error("Another listing shows.") }) { written++ })
        gate.release()
        assertFailsWith<IOException> { gate.claim(version, probe = { throw IOException() }, promote = { true }) { written++ } }
        gate.release()
        val probing = CompletableDeferred<Unit>()
        val waiting = scope.launch {
            gate.claim(version, probe = { probing.complete(Unit); CompletableDeferred<Unit>().await() }, promote = { true }) { written++ }
        }
        probing.await()
        waiting.cancelAndJoin()
        gate.release()
        assertTrue(library.state.value.canStartAction)
        library.setBookmark(chapter, true)
        library.state.first { state -> state.editions.any { edition -> edition.chapters.any { it.bookmarked } } }
        assertEquals(0, written)
    }

    @Test
    fun aFailedWriteEndsTheClaimOnceItIsReleased() = claiming { gate ->
        val chapter = edition("Shown").chapters.single().id
        assertFailsWith<IOException> { gate.claim(version, probe = {}, promote = { true }) { throw IOException() } }
        library.setBookmark(chapter, true)
        assertFalse(library.state.value.canStartAction)
        gate.release()
        library.state.first { state -> state.canStartAction && state.editions.any { edition -> edition.chapters.any { it.bookmarked } } }
    }

    /** A write that makes no claim still stops actions until it ends and the listing shows it. */
    @Test
    fun anActionAskedForWhileARestoreWriteAppliesIsIgnored() = claiming { gate ->
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val write = scope.async {
            gate.write(version, probe = {}, promote = { true }) {
                entered.complete(Unit)
                release.await()
                "written"
            }
        }
        try {
            entered.await()
            library.rescan()
            assertNull(library.state.value.activity)
            // Nothing of the action runs while the write applies, so no activity shows.
            assertNull(withTimeoutOrNull(300) { library.state.first { it.activity != null } })
        } finally {
            release.complete(Unit)
        }
        assertEquals("written", write.await())
        gate.release()
        // The write ended and the listing shows it: an action starts again.
        library.rescan()
        library.state.first { state -> state.categoriesCurrent && state.notice != null }
    }

    /**
     * Runs [block] on a library of one title, and ends the fixture within its own limit however [block] ends. [stored]
     * then looks at the closed library.
     */
    private fun closing(stored: suspend (LibraryDatabase) -> Unit = {}, block: suspend RestoreFixture.() -> Unit) = libraryTest { path ->
        seed(path) { series(7, "S") { chapter("c") } }
        val fixture = RestoreFixture(path, libraryDispatcher = CountingDispatcher())
        endingAfter(
            {
                withTimeout(15_000) {
                    fixture.ready()
                    fixture.block()
                }
            },
            { fixture.end() },
        )
        withLibrary(path) { db -> stored(db) }
    }

    /**
     * Closes the library while [gate] is claimed, and returns once closing decided that no claim is made any more and
     * nothing of the library runs or waits to run. Only waiting for a claim is left then.
     */
    private suspend fun RestoreFixture.closeWhileClaimed(): Job {
        val closing = library.closeInBackground()
        val tasks = checkNotNull(libraryDispatcher)
        until { library.claimsClosed() && tasks.isIdle }
        assertFalse(closing.isCompleted)
        return closing
    }

    @Test
    fun closingTheLibraryLetsTheClaimAndThenTheWaitingChangeFinish() {
        var chapter: ChapterId? = null
        closing(stored = { db -> db.read { assertTrue(it.isBookmarked(checkNotNull(chapter)) && it.categories().size == 1) } }) {
            chapter = library.state.value.editions.single().chapters.single().id
            val gate = library.RestoreListing()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val claim = scope.launch {
                try {
                    gate.claim(library.state.value.listingVersion, probe = {}, promote = { true }) {
                        entered.complete(Unit)
                        release.await()
                        library.openDatabase().write { it.createCategory("Written") }
                    }
                } finally {
                    gate.release()
                }
            }
            try {
                entered.await()
                library.setBookmark(checkNotNull(chapter), true)
                val closing = library.closeInBackground()
                release.complete(Unit)
                claim.join()
                closing.join()
            } finally {
                release.complete(Unit)
            }
        }
    }

    @Test
    fun closingTheLibraryWaitsForTheClaimWithNoChangeAskedFor() = closing(
        stored = { db -> db.read { assertEquals(listOf("Written"), it.categories().map { category -> category.name }) } },
    ) {
        val gate = library.RestoreListing()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        // Whether the claim was still held when the library closed its connection.
        val closed = CompletableDeferred<Boolean>()
        driver.beforeClose = { closed.complete(library.state.value.savingImport) }
        // The claim runs on the test's own thread, so only closing runs on the library's dispatcher.
        coroutineScope {
            val claim = async {
                try {
                    gate.claim(library.state.value.listingVersion, probe = {}, promote = { true }) {
                        entered.complete(Unit)
                        release.await()
                        library.openDatabase().write { it.createCategory("Written") }
                    }
                } finally {
                    gate.release()
                }
            }
            try {
                entered.await()
                val closing = closeWhileClaimed()
                library.openDatabase().read { }
                assertFalse(closed.isCompleted)
                // What closing does next, once the claim ends: whether the connection was closed and the claim held then.
                val resumed = CompletableDeferred<Pair<Boolean, Boolean>>()
                checkNotNull(libraryDispatcher).onDispatch = { resumed.complete(closed.isCompleted to library.state.value.savingImport) }
                release.complete(Unit)
                claim.await()
                closing.join()
                assertTrue(resumed.isCompleted)
                assertEquals(false to false, resumed.await())
                assertFalse(closed.await())
            } finally {
                release.complete(Unit)
            }
        }
    }

    @Test
    fun aClaimOnceClosingStartedIsRefused() = closing {
        val gate = library.RestoreListing()
        val version = library.state.value.listingVersion
        library.closeInBackground().join()
        var promoted = false
        try {
            assertNull(gate.claim(version, probe = {}, promote = { promoted = true; true }) { "written" })
        } finally {
            gate.release()
        }
        assertFalse(promoted)
    }

    /**
     * Closes the library while the open chapter's last settled place waits for its transaction, before closing shows the
     * closed chapter, and asks for a claim meanwhile. The listing is still the one the claim asks for, and nothing else
     * holds the library.
     */
    @Test
    fun aClaimWhileClosingWaitsForTheOpenChapterIsRefused() = libraryTest { path ->
        seed(path) { series(7, "S") { chapter("c") } }
        val root = Files.createTempDirectory("renkan-merge-claim").toRealPath()
        try {
            val file = root.resolve("L.cbz")
            Files.write(file, TestZip.archive((1..3).map { TestZip.Entry("$it.png", RealImages.stripedPng(800, 1200, band = 1200, first = it), TestZip.DEFLATED) }))
            val resources = ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE))
            val fixture = RestoreFixture(path, reading = PageReading(resources, DesktopPageImaging()))
            fixture.pickArchive = { PathDocuments.describe(file) }
            val release = CountDownLatch(1)
            endingAfter(
                {
                    withTimeout(30_000) {
                        with(fixture) {
                            ready()
                            library.addFile()
                            val chapter = library.state.first { state -> state.activity == null && state.editions.any { it.importedFrom == null } }
                                .editions.single { it.importedFrom == null }.chapters.single()
                            library.openChapter(chapter.id)
                            val reader = assertNotNull(library.reader.value)
                            reader.setViewport(400, 600)
                            reader.view.first { it is ReaderView.Showing }
                            val gate = library.RestoreListing()
                            // Only the save of the settled place is held, so closing the chapter waits for it.
                            val entered = CompletableDeferred<Unit>()
                            driver.beforeBegin = {
                                driver.beforeBegin = {}
                                entered.complete(Unit)
                                check(release.await(20, SECONDS))
                            }
                            reader.scrollBy(900f)
                            reader.settle()
                            entered.await()
                            val before = version
                            val closing = library.closeInBackground()
                            // Closing took the chapter off, and now waits for it to close.
                            until { library.reader.value == null }
                            var promoted = false
                            try {
                                assertNull(gate.claim(before, probe = {}, promote = { promoted = true; true }) { error("Nothing may be written.") })
                                assertEquals(before, version)
                            } finally {
                                gate.release()
                                release.countDown()
                            }
                            assertFalse(promoted)
                            closing.join()
                        }
                    }
                },
                { release.countDown() },
                { fixture.end() },
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
