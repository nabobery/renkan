package app.renkan.backup

import app.renkan.catalog.proto
import app.renkan.library.storage.READY_TO_BE_KILLED
import app.renkan.library.storage.awaitKill
import app.renkan.library.storage.integrityProblems
import app.renkan.library.storage.killChildWhenReady
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class RestoreProcessTest {
    @Test
    fun reopeningWithoutTheFileUsesOnlyCommittedReceipts() {
        for (phase in listOf("answer", "dirty", "stuck", "committed", "listing")) libraryTest { path ->
            withLibrary(path) {}
            val size = Files.size(Path.of(path))
            killChildWhenReady(RestoreChild::class.java, phase, path)
            if (phase == "dirty") {
                assertTrue(Files.size(Path.of(path)) > size)
                assertTrue(Files.exists(Path.of("$path-journal")))
            }
            val committed = phase == "committed" || phase == "listing"
            val fixture = RestoreFixture(path)
            try {
                withTimeout(30_000) {
                    fixture.ready()
                    fixture.controller.current().end()
                }
                assertTrue(Files.list(fixture.directory).use { it.findAny().isEmpty })
                val status = fixture.controller.status.value
                assertTrue(if (committed) status is RestoreStatus.Imported else status === RestoreStatus.Empty, "Reopened after $phase with $status")
                assertEquals(0, fixture.driver.writes)
                if (committed) {
                    fixture.probe = { null }
                    val later = fixture.window(proto { category("Next") })
                    later.choose()
                    withTimeout(10_000) { later.frame.first { it.step == RestoreStep.Refused } }
                    val stage = fixture.usage.single()
                    assertEquals(RestorePhase.Stage, stage.phase)
                    assertEquals(20_000L, stage.residentChapters)
                    assertTrue(fixture.controller.status.value is RestoreStatus.Imported)
                }
                fixture.library.openDatabase().read { reader ->
                    assertEquals(!committed, reader.imports.isFresh())
                    assertEquals(if (committed) 1 else 0, reader.imports.receipts().size)
                    if (committed) assertEquals(20_000, fixture.library.state.value.editions.single().chapters.size)
                }
            } finally {
                fixture.end()
            }
            assertEquals(emptyList(), integrityProblems(path))
        }
    }
}

object RestoreChild {
    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val (phase, path) = args
        val f = RestoreFixture(path)
        f.ready()
        val bytes = proto {
            series(7, "t") {
                if (phase == "answer") varint(106, 1)
                repeat(20_000) { chapter("c/$it") }
            }
        }
        fun stop(): Nothing {
            println(READY_TO_BE_KILLED)
            System.out.flush()
            awaitKill()
        }
        when (phase) {
            "dirty" -> f.driver.beforeCommit = { stop() }
            "stuck" -> {
                f.driver.refuseRollback = true
                f.driver.beforeCommit = { throw java.io.IOException() }
            }
            "committed" -> f.driver.afterCommit = { stop() }
            "listing" -> f.driver.beforeListing = { stop() }
        }
        val w = f.window(bytes)
        w.choose()
        if (phase == "answer") {
            w.frame.first { it.state is BackupState.AppNeeded }
            stop()
        }
        w.review().confirm()
        if (phase == "stuck") {
            w.status.first { it == RestoreStatus.Unknown }
            stop()
        }
        awaitCancellation()
    }
}
