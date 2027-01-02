package app.renkan.backup

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ScheduledCopyRequestTest {
    @Test
    fun absentArgumentSkipsAllWork() {
        assertNull(scheduledCopyRequest(null))
    }

    @Test
    fun acceptsOnlyExplicitModesAndBoundedSyntheticShapes() {
        assertEquals(ScheduledCopyRequest(false, 1, "RenkanTrial-A1"), scheduledCopyRequest("plain:1:RenkanTrial-A1"))
        assertEquals(ScheduledCopyRequest(true, 500, "RenkanTrial-B"), scheduledCopyRequest("encrypted:500:RenkanTrial-B"))
        for (shape in listOf("", "default:1", "plain:0", "plain:-1", "encrypted:501", "plain:99999999999", "plain:1:2")) {
            assertFailsWith<IllegalArgumentException> { scheduledCopyRequest("$shape:RenkanTrial-A") }
        }
    }

    @Test
    fun rejectsPathsAndOrdinaryFolders() {
        for (folder in listOf("", "Backups", "RenkanTrial-", "RenkanTrial-A/..", "RenkanTrial-A%2FB", "RenkanTrial-A\n")) {
            assertFailsWith<IllegalArgumentException> { scheduledCopyRequest("plain:1:$folder") }
        }
    }

    @Test
    fun allowsOnlyThisRunsNewDocuments() {
        val folder = ScheduledCopyFolder()
        folder.checkContents(emptySet())
        assertFailsWith<IllegalStateException> { folder.checkContents(setOf("existing")) }
        folder.created("first")
        assertFailsWith<IllegalStateException> { folder.created("first") }
        folder.created("second")
        folder.checkContents(setOf("second", "first"))
        assertFailsWith<IllegalStateException> { folder.checkContents(setOf("first")) }
        assertFailsWith<IllegalStateException> { folder.checkContents(setOf("first", "unknown")) }
        assertFailsWith<IllegalStateException> { folder.requireCreated("unknown") }
        assertEquals(listOf("first", "second"), folder.documents.toList())
    }

    @Test
    fun cleanupAttemptsEveryStepAndPreservesTheTrialFailure() {
        val failure = assertFailsWith<IllegalStateException> {
            withTrialCleanup({ error("write") }, { error("read") }, { error("scratch") }) { error("trial") }
        }
        assertEquals("trial", failure.message)
        assertEquals(listOf("write", "read", "scratch"), failure.suppressedExceptions.map { it.message })
        assertFailsWith<IllegalStateException> {
            withTrialCleanup({}, {}, { error("scratch") }) {}
        }
    }
}
