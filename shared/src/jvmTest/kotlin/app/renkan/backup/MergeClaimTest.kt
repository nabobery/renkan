package app.renkan.backup

import app.renkan.library.LibraryController
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LocalChapterImport
import app.renkan.library.storage.LocalEditionImport
import app.renkan.library.storage.LocalPageImport
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.seed
import app.renkan.library.storage.withLibrary
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** What a merge and the changes a person asks for do to each other. */
class MergeClaimTest {
    private fun claiming(block: suspend RestoreFixture.(LibraryController.RestoreListing) -> Unit) = libraryTest { path ->
        seed(path) {
            category("Open", 1)
            series(7, "S") { text(3, "Shown"); varint(17, 1); chapter("c") { float(9, 1f) } }
        }
        withLibrary(path) { db ->
            val page = LocalPageImport("1.png", 0, "1".repeat(64))
            db.write { it.importEdition(LocalEditionImport("Local", null, null, listOf(LocalChapterImport("local/L.cbz", "1", null, listOf(page))))) }
        }
        val fixture = RestoreFixture(path)
        withTimeout(15_000) {
            try {
                fixture.ready()
                val gate = fixture.library.RestoreListing()
                try {
                    fixture.block(gate)
                } finally {
                    gate.release()
                }
            } finally {
                fixture.end()
            }
        }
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
    fun changesAskedForDuringTheClaimWaitForItAndThenAllRun() = claiming { gate ->
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val shown = edition("Shown")
        val kept = edition("Local")
        val category = open
        val claim = scope.async {
            gate.claim(version, probe = {}, promote = { true }) {
                entered.complete(Unit)
                release.await()
                "written"
            }
        }
        entered.await()
        assertFalse(library.state.value.canStartAction)
        library.addFile()
        assertNull(library.state.value.activity)
        val db = library.openDatabase()
        library.setBookmark(shown.chapters.single().id, true)
        library.hideCategory(category)
        library.removeEdition(kept.id)
        // What isn't a change of the library's organization only waits for its transaction.
        withTimeout(5_000) { db.write { it.createCategory("Meanwhile") } }
        delay(200)
        db.read { reader ->
            assertFalse(reader.isBookmarked(shown.chapters.single().id))
            assertFalse(reader.categories().single { it.id == category }.hidden)
            assertEquals(2, reader.series().size)
        }
        release.complete(Unit)
        assertEquals("written", claim.await())
        delay(100)
        assertFalse(db.read { it.isBookmarked(shown.chapters.single().id) })
        gate.release()
        val after = library.state.first { it.removed.isNotEmpty() && it.canStartAction && it.categoriesCurrent }
        assertTrue(after.editions.single().chapters.single().bookmarked)
        assertTrue(after.categories.single { it.id == category }.hidden)
        assertEquals(listOf(kept.id), after.removed.map { it.id })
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

    @Test
    fun closingTheLibraryLetsTheClaimAndThenTheWaitingChangeFinish() = libraryTest { path ->
        seed(path) { series(7, "S") { chapter("c") } }
        val fixture = RestoreFixture(path)
        val chapter = with(fixture) { ready(); library.state.value.editions.single().chapters.single().id }
        val gate = fixture.library.RestoreListing()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withTimeout(15_000) {
            val claim = fixture.scope.launch {
                try {
                    gate.claim(fixture.library.state.value.listingVersion, probe = {}, promote = { true }) {
                        entered.complete(Unit)
                        release.await()
                        fixture.library.openDatabase().write { it.createCategory("Written") }
                    }
                } finally {
                    gate.release()
                }
            }
            entered.await()
            fixture.library.setBookmark(chapter, true)
            val closing = fixture.library.closeInBackground()
            release.complete(Unit)
            claim.join()
            closing.join()
            fixture.end()
        }
        withLibrary(path) { db ->
            db.read { assertTrue(it.isBookmarked(chapter) && it.categories().size == 1) }
        }
    }

    /**
     * Runs [block] on a library of one title, and ends the fixture within its own limit however [block] ends. [stored]
     * then looks at the closed library.
     */
    private fun closing(stored: suspend (LibraryDatabase) -> Unit = {}, block: suspend RestoreFixture.() -> Unit) = libraryTest { path ->
        seed(path) { series(7, "S") { chapter("c") } }
        val fixture = RestoreFixture(path)
        try {
            withTimeout(15_000) {
                fixture.ready()
                fixture.block()
            }
        } finally {
            withContext(NonCancellable) { withTimeout(5_000) { fixture.end() } }
        }
        withLibrary(path) { db -> stored(db) }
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
        try {
            val claim = scope.async {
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
            entered.await()
            val closing = library.closeInBackground()
            // Closing that did not wait would reach the connection at once.
            assertNull(withTimeoutOrNull(1_000) { closed.await() })
            release.complete(Unit)
            claim.await()
            closing.join()
            assertFalse(closed.await())
        } finally {
            release.complete(Unit)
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
}
