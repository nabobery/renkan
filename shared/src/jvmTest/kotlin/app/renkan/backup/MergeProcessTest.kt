package app.renkan.backup

import app.renkan.catalog.proto
import app.renkan.library.storage.READY_TO_BE_KILLED
import app.renkan.library.storage.awaitKill
import app.renkan.library.storage.integrityProblems
import app.renkan.library.storage.killChildWhenReady
import app.renkan.library.storage.libraryRows
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.seed
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

internal val mergedBefore: Fields = {
    source(7, "Site")
    series(7, "S") { text(3, "Shown"); chapter("c") { float(9, 1f) } }
}

internal val mergedLater: Fields = {
    source(7, "Site")
    series(7, "S") { text(3, "Shown"); chapter("c") { float(9, 1f); varint(4, 1) } }
    series(7, "N") { text(3, "New") }
}

class MergeProcessTest {
    @Test
    fun reopeningWithoutTheFileReadsOnlyWhatWasCommitted() {
        for (phase in listOf("dirty", "committed", "listing")) libraryTest { path ->
            seed(path, fields = mergedBefore)
            // The earlier import has the later clock, so only the order of commits tells which is last.
            rawExecute(path, "UPDATE import_receipt SET applied_at = 4102444800000")
            val before = libraryRows(path)
            killChildWhenReady(MergeChild::class.java, phase, path)
            val committed = phase != "dirty"
            val fixture = RestoreFixture(path, available = 1L shl 30, merge = MergeProbe().policy)
            try {
                withTimeout(30_000) {
                    fixture.ready()
                    fixture.controller.current().end()
                }
                assertTrue(Files.list(fixture.directory).use { it.findAny().isEmpty })
                val status = assertIs<RestoreStatus.Imported>(fixture.controller.status.value)
                assertEquals(committed, status.isMerge, phase)
                assertTrue(status === fixture.controller.outcome.value.last)
                assertEquals(0, fixture.driver.writes)
                fixture.library.openDatabase().read { reader ->
                    assertEquals(if (committed) 2 else 1, reader.imports.receipts().size)
                }
                val titles = fixture.library.state.value.editions.map { it.seriesTitle }.toSet()
                assertEquals(if (committed) setOf("Shown", "New") else setOf("Shown"), titles)
            } finally {
                fixture.end()
            }
            if (!committed) assertEquals(before, libraryRows(path))
            assertEquals(emptyList(), integrityProblems(path))
        }
    }
}

object MergeChild {
    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val (phase, path) = args
        val f = RestoreFixture(path, available = 1L shl 30, merge = MergeProbe().policy)
        f.driver.seesMerges = true
        f.ready()
        fun stop(): Nothing {
            println(READY_TO_BE_KILLED)
            System.out.flush()
            awaitKill()
        }
        val w = f.opened(mergedLater)
        w.comparedWith()
        val confirm = w.reviewedMerge()
        when (phase) {
            "dirty" -> f.driver.beforeCommit = { stop() }
            "committed" -> f.driver.afterCommit = { stop() }
            "listing" -> f.driver.beforeListing = { stop() }
        }
        confirm.confirm()
        awaitCancellation()
    }
}
